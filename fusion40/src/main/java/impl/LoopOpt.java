package impl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import impl.Ir.Block;
import impl.Ir.Const;
import impl.Ir.Func;
import impl.Ir.Instr;
import impl.Ir.Op;
import impl.Ir.Param;
import impl.Ir.Ty;
import impl.Ir.Value;

/**
 * High-impact, textbook loop and recursion transformations tailored for both
 * memory locality and {@code clang -O0} code generation:
 *
 * <ul>
 *   <li><b>Tail Recursion Elimination ({@link #tailRecElim})</b>: turns direct
 *       tail calls into jumps back to a function-level loop header, cutting
 *       recursive frame overhead in half (e.g. Quicksort).</li>
 *   <li><b>Reduction Loop Interchange ({@link #interchangeReduction})</b>:
 *       interchanges strided {@code j-k} inner-product nests into streaming
 *       {@code k-j} nests ({@code C[i][j] += A[i][k] * B[k][j]}), unlocking
 *       both spatial cache locality and SIMD vectorisation.</li>
 *   <li><b>Pure Latch Folding ({@link #foldPureLatches})</b>: merges trivial
 *       pure latch blocks (e.g. {@code while (a[i] < pivot) i++}) directly into
 *       the loop header to form a single-block self-loop.</li>
 *   <li><b>Loop Rotation ({@link #rotateLoops})</b>: converts two-block
 *       {@code while (cond) body} loops into guarded single-block
 *       {@code do-while} self-loops, eliminating one branch and one full round
 *       of {@code -O0} cross-block register reloads per iteration.</li>
 *   <li><b>Walking Pointer PHI Coalescing ({@link #coalesceWalkingPtrs})</b>:
 *       merges sibling walking pointer PHIs sharing a base array and step
 *       (e.g. stencil/FIR windows) into one base pointer PHI plus constant-
 *       offset GEPs that fold into x86-64 addressing displacements.</li>
 * </ul>
 */
final class LoopOpt {

    private static int labelSeed = 1;

    private LoopOpt() {
    }

    /* ------------------------------------------------------------------ */
    /* 1. Tail Recursion Elimination                                       */
    /* ------------------------------------------------------------------ */

    static boolean tailRecElim(Func f) {
        if (f.external || f.blocks.isEmpty()) {
            return false;
        }
        // Check if every return in the function returns the exact same constant
        // (common for void-like SPL functions that return 0).
        Const uniformRet = null;
        boolean allSameConst = true;
        for (Block b : f.blocks) {
            Instr t = b.term();
            if (t != null && t.op == Op.RET && !t.args.isEmpty()) {
                if (t.arg(0) instanceof Const) {
                    Const c = (Const) t.arg(0);
                    if (uniformRet == null) {
                        uniformRet = c;
                    } else if (uniformRet.raw != c.raw || !uniformRet.ty.equals(c.ty)) {
                        allSameConst = false;
                    }
                } else {
                    allSameConst = false;
                }
            }
        }

        // Locate tail-recursive call sites.
        List<Block> tailBlocks = new ArrayList<>();
        List<Instr> tailCalls = new ArrayList<>();
        for (Block b : f.blocks) {
            Instr t = b.term();
            if (t == null || b.ins.size() < 2) {
                continue;
            }
            Instr prev = b.ins.get(b.ins.size() - 2);
            if (prev.op != Op.CALL || !f.symbol.equals(prev.pred)
                    || prev.args.size() != f.params.size()) {
                continue;
            }
            boolean isTail = false;
            if (t.op == Op.RET) {
                if (!t.args.isEmpty() && t.arg(0) == prev) {
                    isTail = true;
                } else if (allSameConst && uniformRet != null && !t.args.isEmpty()
                        && t.arg(0) instanceof Const && ((Const) t.arg(0)).raw == uniformRet.raw) {
                    isTail = true;
                }
            } else if (t.op == Op.BR && t.blocks.size() == 1 && allSameConst && uniformRet != null) {
                Block succ = t.blocks.get(0);
                // Successor is a pure `ret <uniformRet>` exit block.
                if (succ.ins.size() == 1 && succ.ins.get(0).op == Op.RET
                        && !succ.ins.get(0).args.isEmpty()
                        && succ.ins.get(0).arg(0) instanceof Const
                        && ((Const) succ.ins.get(0).arg(0)).raw == uniformRet.raw) {
                    isTail = true;
                }
            }
            if (isTail) {
                tailBlocks.add(b);
                tailCalls.add(prev);
            }
        }
        if (tailBlocks.isEmpty()) {
            return false;
        }

        // Split entry block so all ALLOCA slots stay in the one-time entry block,
        // and everything else starts in the loop header `treHead`.
        Block entry = f.entry();
        Block treHead = new Block(f, unique(f, "tre.loop"));
        f.blocks.add(1, treHead);

        List<Instr> keepAllocas = new ArrayList<>();
        for (Instr i : entry.ins) {
            if (i.op == Op.ALLOCA) {
                keepAllocas.add(i);
            } else {
                i.bb = treHead;
                treHead.ins.add(i);
            }
        }
        entry.ins.clear();
        entry.ins.addAll(keepAllocas);
        Instr entryBr = new Instr(Op.BR);
        entryBr.bb = entry;
        entryBr.blocks.add(treHead);
        entry.ins.add(entryBr);

        // Update any successor phis that previously referenced `entry` as predecessor.
        Instr headTerm = treHead.term();
        if (headTerm != null) {
            for (Block s : headTerm.blocks) {
                for (Instr phi : s.ins) {
                    if (phi.op != Op.PHI) {
                        break;
                    }
                    for (int k = 0; k < phi.blocks.size(); k++) {
                        if (phi.blocks.get(k) == entry) {
                            phi.blocks.set(k, treHead);
                        }
                    }
                }
            }
        }

        // If any tailBlock happened to be `entry`, it moved into `treHead`.
        for (int k = 0; k < tailBlocks.size(); k++) {
            if (tailBlocks.get(k) == entry) {
                tailBlocks.set(k, treHead);
            }
        }

        // Create parameter phis at the top of `treHead` and replace uses of params.
        List<Instr> paramPhis = new ArrayList<>();
        for (int p = 0; p < f.params.size(); p++) {
            Param param = f.params.get(p);
            Instr phi = new Instr(Op.PHI);
            phi.ty = param.ty;
            phi.bb = treHead;
            phi.args.add(param);
            phi.blocks.add(entry);
            Dom.replaceAllUses(f, param, phi);
            // Restore entry edge input (replaceAllUses just rewrote it to phi).
            phi.setArg(0, param);
            paramPhis.add(phi);
        }
        for (int p = paramPhis.size() - 1; p >= 0; p--) {
            treHead.ins.add(0, paramPhis.get(p));
        }

        // Rewire each tail-recursive block to branch back to `treHead`.
        for (int t = 0; t < tailBlocks.size(); t++) {
            Block tb = tailBlocks.get(t);
            Instr call = tailCalls.get(t);
            for (int p = 0; p < f.params.size(); p++) {
                paramPhis.get(p).args.add(call.arg(p));
                paramPhis.get(p).blocks.add(tb);
            }
            // Drop old terminator and call, then emit `br treHead`.
            tb.ins.remove(tb.ins.size() - 1);
            tb.ins.remove(tb.ins.size() - 1);
            Instr back = new Instr(Op.BR);
            back.bb = tb;
            back.blocks.add(treHead);
            tb.ins.add(back);
        }
        return true;
    }

    /* ------------------------------------------------------------------ */
    /* 2. Reduction Loop Interchange (j-k -> k-j for 2D matrix products)  */
    /* ------------------------------------------------------------------ */

    /**
     * Interchanges a 2D reduction nest of the canonical shape:
     * <pre>
     *   for j = 0 .. N-1:
     *     s = 0
     *     for k = 0 .. M-1:
     *       s = s + expr(k) * B[k][j]
     *     C_row[j] = s (+ invBias)
     * </pre>
     * into:
     * <pre>
     *   for j = 0 .. N-1:
     *     C_row[j] = invBias (or 0)
     *   for k = 0 .. M-1:
     *     a = expr(k)
     *     for j = 0 .. N-1:
     *       C_row[j] = C_row[j] + a * B[k][j]
     * </pre>
     * Modular 32-bit integer addition is strictly associative and commutative,
     * so the final matrix elements are bit-identical while inner accesses become
     * unit-stride streaming loads/stores suitable for SIMD vectorisation.
     */
    static boolean interchangeReduction(Func f) {
        if (f.blocks.size() < 4) {
            return false;
        }
        Dom dom = new Dom(f);
        List<Dom.Loop> loops = dom.loops();
        for (Dom.Loop inner : loops) {
            if (inner.body.size() != 2) {
                continue;
            }
            // Find immediate enclosing outer loop.
            Dom.Loop outer = null;
            for (Dom.Loop cand : loops) {
                if (cand != inner && cand.body.contains(inner.header)) {
                    if (outer == null || cand.body.size() < outer.body.size()) {
                        outer = cand;
                    }
                }
            }
            if (outer == null) {
                continue;
            }
            if (tryInterchange(f, dom, outer, inner)) {
                return true;
            }
        }
        return false;
    }

    private static boolean tryInterchange(Func f, Dom dom, Dom.Loop outer, Dom.Loop inner) {
        Block outH = outer.header;
        Block inH = inner.header;
        Block inB = null;
        for (Block b : inner.body) {
            if (b != inH) {
                inB = b;
            }
        }
        if (inB == null) {
            return false;
        }

        // ---- Check outer loop shape: single IV `j` from 0 to N (slt), step +1 ----
        List<Block> outOutside = outsidePreds(dom, outer);
        if (outOutside.size() != 1) {
            return false;
        }
        Block outPre = outOutside.get(0);
        Instr outTerm = outH.term();
        if (outTerm == null || outTerm.op != Op.CBR || outTerm.blocks.size() != 2) {
            return false;
        }
        Block outBodyEntry = outTerm.blocks.get(0);
        Block outExit = outTerm.blocks.get(1);
        if (!outer.body.contains(outBodyEntry) || outer.body.contains(outExit)) {
            return false;
        }
        // Only allow outer header to jump directly to inner header (or through one empty preheader).
        if (outBodyEntry != inH) {
            Instr bt = outBodyEntry.term();
            if (bt == null || bt.op != Op.BR || bt.blocks.get(0) != inH || outBodyEntry.ins.size() != 1) {
                return false;
            }
        }
        // Check outer header condition: `j < N`
        if (!(outTerm.arg(0) instanceof Instr)) {
            return false;
        }
        Instr outCmp = (Instr) outTerm.arg(0);
        if (outCmp.op != Op.ICMP || !"slt".equals(outCmp.pred) || !(outCmp.arg(0) instanceof Instr)) {
            return false;
        }
        Instr jPhi = (Instr) outCmp.arg(0);
        Value nBound = outCmp.arg(1);
        if (jPhi.op != Op.PHI || jPhi.bb != outH || jPhi.blocks.size() != 2 || !isInv(nBound, outer)) {
            return false;
        }
        // Outer header must only have `jPhi` as its phi.
        int outPhiCount = 0;
        for (Instr i : outH.ins) {
            if (i.op == Op.PHI) {
                outPhiCount++;
            } else {
                break;
            }
        }
        if (outPhiCount != 1) {
            return false;
        }
        Value jInit = argFor(jPhi, outPre);
        if (!(jInit instanceof Const) || ((Const) jInit).i32() != 0) {
            return false;
        }

        // ---- Check inner loop shape: `k` from 0 to M (slt) + accumulator `s` from 0 ----
        Instr inTerm = inH.term();
        if (inTerm == null || inTerm.op != Op.CBR || inTerm.blocks.size() != 2
                || inTerm.blocks.get(0) != inB) {
            return false;
        }
        Block outLatch = inTerm.blocks.get(1);
        if (!outer.body.contains(outLatch) || inner.body.contains(outLatch)) {
            return false;
        }
        Instr inBterm = inB.term();
        if (inBterm == null || inBterm.op != Op.BR || inBterm.blocks.get(0) != inH) {
            return false;
        }
        if (!(inTerm.arg(0) instanceof Instr)) {
            return false;
        }
        Instr inCmp = (Instr) inTerm.arg(0);
        if (inCmp.op != Op.ICMP || !"slt".equals(inCmp.pred) || !(inCmp.arg(0) instanceof Instr)) {
            return false;
        }
        Instr kPhi = (Instr) inCmp.arg(0);
        Value mBound = inCmp.arg(1);
        if (kPhi.op != Op.PHI || kPhi.bb != inH || kPhi.blocks.size() != 2 || !isInv(mBound, outer)) {
            return false;
        }
        List<Instr> inPhis = new ArrayList<>();
        for (Instr i : inH.ins) {
            if (i.op == Op.PHI) {
                inPhis.add(i);
            } else {
                break;
            }
        }
        if (inPhis.size() != 2) {
            return false;
        }
        Instr sPhi = inPhis.get(0) == kPhi ? inPhis.get(1) : inPhis.get(0);
        if (sPhi.ty != Ty.I32 || sPhi.blocks.size() != 2) {
            return false;
        }
        Block inPre = kPhi.blocks.get(0) == inB ? kPhi.blocks.get(1) : kPhi.blocks.get(0);
        Value kInit = argFor(kPhi, inPre);
        Value sInit = argFor(sPhi, inPre);
        if (!(kInit instanceof Const) || ((Const) kInit).i32() != 0
                || !(sInit instanceof Const) || ((Const) sInit).i32() != 0) {
            return false;
        }
        if (!isPlusOne(argFor(kPhi, inB), kPhi)) {
            return false;
        }

        // ---- Check outer latch: `C_row[j] = s (+ bias); j = j + 1; br outH` ----
        Instr olTerm = outLatch.term();
        if (olTerm == null || olTerm.op != Op.BR || olTerm.blocks.get(0) != outH) {
            return false;
        }
        if (!isPlusOne(argFor(jPhi, outLatch), jPhi)) {
            return false;
        }
        Instr storeC = null;
        for (Instr i : outLatch.ins) {
            if (i.op == Op.CALL || i.op == Op.PHI) {
                return false;
            }
            if (i.op == Op.STORE) {
                if (storeC != null) {
                    return false;
                }
                storeC = i;
            }
        }
        if (storeC == null || storeC.arg(0).ty != Ty.I32) {
            return false;
        }
        // Store address must be `gep C_row, 0, jPhi` where C_row is outer-invariant.
        if (!(storeC.arg(1) instanceof Instr)) {
            return false;
        }
        Instr cGep = (Instr) storeC.arg(1);
        if (cGep.op != Op.GEP || cGep.args.size() != 3 || cGep.aux == null
                || cGep.aux.kind != Ir.TK.ARRAY || cGep.aux.elem != Ty.I32
                || cGep.constArg(1) == null || cGep.constArg(1).i32() != 0
                || cGep.arg(2) != jPhi || !isInv(cGep.arg(0), outer)) {
            return false;
        }
        Value cRow = cGep.arg(0);
        Ty cRowTy = cGep.aux;
        // Store value must be `sPhi` or `sPhi + bias` (outer-invariant bias).
        Value initStoreVal = Const.i32(0);
        Value sv = storeC.arg(0);
        if (sv == sPhi) {
            initStoreVal = Const.i32(0);
        } else if (sv instanceof Instr && ((Instr) sv).op == Op.ADD && ((Instr) sv).args.size() == 2) {
            Instr sa = (Instr) sv;
            if (sa.arg(0) == sPhi && isInv(sa.arg(1), outer)) {
                initStoreVal = sa.arg(1);
            } else if (sa.arg(1) == sPhi && isInv(sa.arg(0), outer)) {
                initStoreVal = sa.arg(0);
            } else {
                return false;
            }
        } else {
            return false;
        }
        // Make sure outer body has no extra blocks besides {outH, (outBodyEntry), inH, inB, outLatch}.
        int expectedBlocks = (outBodyEntry == inH) ? 4 : 5;
        if (outer.body.size() != expectedBlocks) {
            return false;
        }

        // ---- Analyze inner body: `s = s + (aExpr(k) * B[k][j])` ----
        Value sUpdVal = argFor(sPhi, inB);
        if (!(sUpdVal instanceof Instr)) {
            return false;
        }
        Instr sAdd = (Instr) sUpdVal;
        if (sAdd.op != Op.ADD || sAdd.bb != inB || sAdd.args.size() != 2) {
            return false;
        }
        Value termVal = sAdd.arg(0) == sPhi ? sAdd.arg(1) : (sAdd.arg(1) == sPhi ? sAdd.arg(0) : null);
        if (!(termVal instanceof Instr)) {
            return false;
        }
        Instr mul = (Instr) termVal;
        if (mul.op != Op.MUL || mul.bb != inB || mul.args.size() != 2) {
            return false;
        }

        // One operand of `mul` must be `load (gep (gep B, 0, kPhi), 0, jPhi)` (strided B[k][j]);
        // the other operand must depend only on `k` and outer-invariant values (independent of `j`).
        Instr loadB = null;
        Instr bElemGep = null;
        Instr bRowGep = null;
        Value aExpr = null;
        for (int side = 0; side < 2; side++) {
            Value cand = mul.arg(side);
            if (cand instanceof Instr && ((Instr) cand).op == Op.LOAD && ((Instr) cand).bb == inB) {
                Instr ld = (Instr) cand;
                if (ld.arg(0) instanceof Instr) {
                    Instr eg = (Instr) ld.arg(0);
                    if (eg.op == Op.GEP && eg.args.size() == 3 && eg.aux != null
                            && eg.aux.kind == Ir.TK.ARRAY && eg.aux.elem == Ty.I32
                            && eg.constArg(1) != null && eg.constArg(1).i32() == 0
                            && eg.arg(2) == jPhi && eg.arg(0) instanceof Instr) {
                        Instr rg = (Instr) eg.arg(0);
                        if (rg.op == Op.GEP && rg.args.size() == 3
                                && rg.constArg(1) != null && rg.constArg(1).i32() == 0
                                && rg.arg(2) == kPhi && isInv(rg.arg(0), outer)) {
                            loadB = ld;
                            bElemGep = eg;
                            bRowGep = rg;
                            aExpr = mul.arg(1 - side);
                            break;
                        }
                    }
                }
            }
        }
        if (loadB == null || aExpr == null) {
            return false;
        }

        // Verify all instructions in `inB` have no side effects and only `bElemGep`/`loadB` touch `jPhi`.
        Object cBase = Gvn.baseObject(cRow);
        if (cBase == null) {
            return false;
        }
        List<Instr> kOnlyIns = new ArrayList<>();
        Set<Instr> jDependent = Collections.newSetFromMap(new IdentityHashMap<>());
        jDependent.add(jPhi);
        jDependent.add(bElemGep);
        jDependent.add(loadB);
        jDependent.add(mul);
        jDependent.add(sAdd);
        for (Instr i : inB.ins) {
            if (i.isTerminator() || i == argFor(kPhi, inB) || i == bElemGep
                    || i == loadB || i == mul || i == sAdd) {
                continue;
            }
            if (i.hasSideEffect() || i.op == Op.PHI || i.op == Op.ALLOCA) {
                return false;
            }
            if (i.op == Op.LOAD) {
                Object lb = Gvn.baseObject(i.arg(0));
                if (Gvn.mayAliasBase(lb, cBase)) {
                    return false;
                }
            }
            // Must not depend on jPhi or sPhi.
            for (Value a : i.args) {
                if (a == sPhi || jDependent.contains(a)) {
                    return false;
                }
            }
            kOnlyIns.add(i);
        }
        // Check B does not alias C.
        if (Gvn.mayAliasBase(Gvn.baseObject(bRowGep.arg(0)), cBase)) {
            return false;
        }
        // Ensure no value defined inside `outer` is used outside `outer`.
        for (Block b : f.blocks) {
            if (outer.body.contains(b)) {
                continue;
            }
            for (Instr i : b.ins) {
                for (Value a : i.args) {
                    if (a instanceof Instr && outer.body.contains(((Instr) a).bb)) {
                        return false;
                    }
                }
            }
        }

        // ---- Build interchanged k-j nest ----
        int insertAt = f.blocks.indexOf(outH);
        Block zHead = new Block(f, unique(f, "ic.zh"));
        Block zBody = new Block(f, unique(f, "ic.zb"));
        Block kHead = new Block(f, unique(f, "ic.kh"));
        Block kBody = new Block(f, unique(f, "ic.kb"));
        Block jHead = new Block(f, unique(f, "ic.jh"));
        Block jBody = new Block(f, unique(f, "ic.jb"));
        Block kLatch = new Block(f, unique(f, "ic.kl"));
        f.blocks.add(insertAt, zHead);
        f.blocks.add(insertAt + 1, zBody);
        f.blocks.add(insertAt + 2, kHead);
        f.blocks.add(insertAt + 3, kBody);
        f.blocks.add(insertAt + 4, jHead);
        f.blocks.add(insertAt + 5, jBody);
        f.blocks.add(insertAt + 6, kLatch);

        // 1. Initialization loop: for j = 0 .. N-1: C_row[j] = initStoreVal
        Instr zj = new Instr(Op.PHI);
        zj.ty = Ty.I32;
        zj.bb = zHead;
        zj.args.add(Const.i32(0));
        zj.blocks.add(outPre);
        zj.args.add(null);
        zj.blocks.add(zBody);
        zHead.ins.add(zj);
        Instr zCmp = Instr.of(Op.ICMP, Ty.I1, zj, nBound);
        zCmp.pred = "slt";
        zHead.add(zCmp);
        Instr zBr = new Instr(Op.CBR);
        zBr.args.add(zCmp);
        zBr.blocks.add(zBody);
        zBr.blocks.add(kHead);
        zHead.add(zBr);

        Instr zGep = new Instr(Op.GEP);
        zGep.ty = Ty.PTR;
        zGep.aux = cRowTy;
        zGep.pred = "inbounds";
        zGep.args.add(cRow);
        zGep.args.add(Const.i32(0));
        zGep.args.add(zj);
        zBody.add(zGep);
        Instr zSt = new Instr(Op.STORE);
        zSt.args.add(initStoreVal);
        zSt.args.add(zGep);
        zBody.add(zSt);
        Instr zj1 = Instr.of(Op.ADD, Ty.I32, zj, Const.i32(1));
        zBody.add(zj1);
        zj.setArg(1, zj1);
        Instr zbBr = new Instr(Op.BR);
        zbBr.blocks.add(zHead);
        zBody.add(zbBr);

        // 2. Outer k loop: for k = 0 .. M-1
        Instr nk = new Instr(Op.PHI);
        nk.ty = Ty.I32;
        nk.bb = kHead;
        nk.args.add(Const.i32(0));
        nk.blocks.add(zHead);
        nk.args.add(null);
        nk.blocks.add(kLatch);
        kHead.ins.add(nk);
        Instr kCmp = Instr.of(Op.ICMP, Ty.I1, nk, mBound);
        kCmp.pred = "slt";
        kHead.add(kCmp);
        Instr kBr = new Instr(Op.CBR);
        kBr.args.add(kCmp);
        kBr.blocks.add(kBody);
        kBr.blocks.add(outExit);
        kHead.add(kBr);

        // Clone k-only instructions (including aExpr and bRowGep) into kBody.
        Map<Value, Value> kMap = new IdentityHashMap<>();
        kMap.put(kPhi, nk);
        for (Instr orig : kOnlyIns) {
            Instr cp = new Instr(orig.op);
            cp.ty = orig.ty;
            cp.pred = orig.pred;
            cp.aux = orig.aux;
            for (Value a : orig.args) {
                cp.args.add(kMap.getOrDefault(a, a));
            }
            kBody.add(cp);
            kMap.put(orig, cp);
        }
        Value newA = kMap.getOrDefault(aExpr, aExpr);
        Value newBRow = kMap.get(bRowGep);
        if (newBRow == null) {
            // bRowGep wasn't in kOnlyIns (unlikely, defensive fallback).
            Instr brg = new Instr(Op.GEP);
            brg.ty = Ty.PTR;
            brg.aux = bRowGep.aux;
            brg.pred = "inbounds";
            brg.args.add(bRowGep.arg(0));
            brg.args.add(Const.i32(0));
            brg.args.add(nk);
            kBody.add(brg);
            newBRow = brg;
        }
        Instr kbBr = new Instr(Op.BR);
        kbBr.blocks.add(jHead);
        kBody.add(kbBr);

        // 3. Inner streaming j loop: for j = 0 .. N-1: C_row[j] += newA * newBRow[j]
        Instr nj = new Instr(Op.PHI);
        nj.ty = Ty.I32;
        nj.bb = jHead;
        nj.args.add(Const.i32(0));
        nj.blocks.add(kBody);
        nj.args.add(null);
        nj.blocks.add(jBody);
        jHead.ins.add(nj);
        Instr jCmp = Instr.of(Op.ICMP, Ty.I1, nj, nBound);
        jCmp.pred = "slt";
        jHead.add(jCmp);
        Instr jBr = new Instr(Op.CBR);
        jBr.args.add(jCmp);
        jBr.blocks.add(jBody);
        jBr.blocks.add(kLatch);
        jHead.add(jBr);

        Instr jbPtr = new Instr(Op.GEP);
        jbPtr.ty = Ty.PTR;
        jbPtr.aux = bElemGep.aux;
        jbPtr.pred = "inbounds";
        jbPtr.args.add(newBRow);
        jbPtr.args.add(Const.i32(0));
        jbPtr.args.add(nj);
        jBody.add(jbPtr);
        Instr jbVal = Instr.of(Op.LOAD, Ty.I32, jbPtr);
        jbVal.aux = Ty.I32;
        jBody.add(jbVal);
        Instr jcPtr = new Instr(Op.GEP);
        jcPtr.ty = Ty.PTR;
        jcPtr.aux = cRowTy;
        jcPtr.pred = "inbounds";
        jcPtr.args.add(cRow);
        jcPtr.args.add(Const.i32(0));
        jcPtr.args.add(nj);
        jBody.add(jcPtr);
        Instr jcVal = Instr.of(Op.LOAD, Ty.I32, jcPtr);
        jcVal.aux = Ty.I32;
        jBody.add(jcVal);
        Instr jMul = Instr.of(Op.MUL, Ty.I32, newA, jbVal);
        jBody.add(jMul);
        Instr jAdd = Instr.of(Op.ADD, Ty.I32, jcVal, jMul);
        jBody.add(jAdd);
        Instr jSt = new Instr(Op.STORE);
        jSt.args.add(jAdd);
        jSt.args.add(jcPtr);
        jBody.add(jSt);
        Instr nj1 = Instr.of(Op.ADD, Ty.I32, nj, Const.i32(1));
        jBody.add(nj1);
        nj.setArg(1, nj1);
        Instr jbBr = new Instr(Op.BR);
        jbBr.blocks.add(jHead);
        jBody.add(jbBr);

        // 4. kLatch: k = k + 1; br kHead
        Instr nk1 = Instr.of(Op.ADD, Ty.I32, nk, Const.i32(1));
        kLatch.add(nk1);
        nk.setArg(1, nk1);
        Instr klBr = new Instr(Op.BR);
        klBr.blocks.add(kHead);
        kLatch.add(klBr);

        // Redirect outPre -> zHead and update outExit phis (outH -> kHead).
        Instr pt = outPre.term();
        for (int idx = 0; idx < pt.blocks.size(); idx++) {
            if (pt.blocks.get(idx) == outH) {
                pt.blocks.set(idx, zHead);
            }
        }
        for (Instr phi : outExit.ins) {
            if (phi.op != Op.PHI) {
                break;
            }
            for (int idx = 0; idx < phi.blocks.size(); idx++) {
                if (phi.blocks.get(idx) == outH) {
                    phi.blocks.set(idx, kHead);
                }
            }
        }
        // Remove old outer loop blocks.
        f.blocks.removeAll(outer.body);
        return true;
    }

    /* ------------------------------------------------------------------ */
    /* 3. Pure Latch Folding (H -> L(pure) -> H  ==>  H self-loop)         */
    /* ------------------------------------------------------------------ */

    /**
     * Folds a trivial pure latch block {@code L} (containing only speculatable
     * updates such as {@code i = i + 1; br H}) back into its header {@code H}.
     *
     * <p>Ideal for search loops whose header executes a load (e.g. Quicksort's
     * {@code while (a[i] < pivot) i++;}): folding {@code L} turns a two-block
     * loop into a single-block self-loop without speculating any load.</p>
     */
    static boolean foldPureLatches(Func f) {
        if (f.blocks.size() < 2) {
            return false;
        }
        boolean any = false;
        for (int guard = 0; guard < 16; guard++) {
            Dom dom = new Dom(f);
            boolean did = false;
            for (Dom.Loop loop : dom.loops()) {
                if (loop.body.size() != 2) {
                    continue;
                }
                Block h = loop.header;
                Block l = null;
                for (Block b : loop.body) {
                    if (b != h) {
                        l = b;
                    }
                }
                if (l == null) {
                    continue;
                }
                Instr ht = h.term();
                Instr lt = l.term();
                if (ht == null || ht.op != Op.CBR || ht.blocks.size() != 2) {
                    continue;
                }
                if (lt == null || lt.op != Op.BR || lt.blocks.size() != 1 || lt.blocks.get(0) != h) {
                    continue;
                }
                if (dom.preds.get(l).size() != 1 || dom.preds.get(l).get(0) != h) {
                    continue;
                }
                // `l` must have only a few purely speculatable non-phi instructions.
                int pureCount = 0;
                boolean pure = true;
                for (Instr i : l.ins) {
                    if (i == lt) {
                        continue;
                    }
                    if (i.op == Op.PHI || i.op == Op.ALLOCA || !i.op.isSpeculatable()) {
                        pure = false;
                        break;
                    }
                    pureCount++;
                }
                if (!pure || pureCount == 0 || pureCount > 4) {
                    continue;
                }
                // Do not fold if `h` already has a self-edge to `h` (would duplicate PHI pred).
                if (dom.preds.get(h).contains(h)) {
                    continue;
                }
                // Check none of `l`'s instructions are used outside `h`'s phis.
                Set<Instr> lSet = Collections.newSetFromMap(new IdentityHashMap<>());
                for (Instr i : l.ins) {
                    if (i != lt) {
                        lSet.add(i);
                    }
                }
                boolean onlyHeaderPhis = true;
                for (Block b : f.blocks) {
                    if (b == l) {
                        continue;
                    }
                    for (Instr i : b.ins) {
                        if (b == h && i.op == Op.PHI) {
                            continue;
                        }
                        for (Value a : i.args) {
                            if (lSet.contains(a)) {
                                onlyHeaderPhis = false;
                                break;
                            }
                        }
                    }
                }
                if (!onlyHeaderPhis) {
                    continue;
                }

                // Move `l`'s pure instructions right before `h`'s terminator.
                for (Instr i : l.ins) {
                    if (i != lt) {
                        i.bb = h;
                        h.ins.add(h.ins.size() - 1, i);
                    }
                }
                // Redirect `h`'s edge `h -> l` to `h -> h`.
                for (int k = 0; k < ht.blocks.size(); k++) {
                    if (ht.blocks.get(k) == l) {
                        ht.blocks.set(k, h);
                    }
                }
                // Update `h`'s phis: incoming block `l` becomes `h`.
                for (Instr phi : h.ins) {
                    if (phi.op != Op.PHI) {
                        break;
                    }
                    for (int k = 0; k < phi.blocks.size(); k++) {
                        if (phi.blocks.get(k) == l) {
                            phi.blocks.set(k, h);
                        }
                    }
                }
                f.blocks.remove(l);
                did = true;
                any = true;
                break;
            }
            if (!did) {
                break;
            }
        }
        return any;
    }

    /* ------------------------------------------------------------------ */
    /* 4. Loop Rotation (header + body -> guarded single-block self-loop)  */
    /* ------------------------------------------------------------------ */

    /**
     * Rotates two-block innermost {@code while} loops into guarded single-block
     * {@code do-while} self-loops. Eliminates one unconditional branch and one
     * full round of {@code clang -O0} cross-block register spills per iteration.
     */
    static boolean rotateLoops(Func f) {
        if (f.blocks.size() < 3) {
            return false;
        }
        boolean any = false;
        for (int guard = 0; guard < 32; guard++) {
            Dom dom = new Dom(f);
            boolean did = false;
            for (Dom.Loop loop : dom.loops()) {
                if (tryRotate(f, dom, loop)) {
                    did = true;
                    any = true;
                    break;
                }
            }
            if (!did) {
                break;
            }
        }
        return any;
    }

    private static boolean tryRotate(Func f, Dom dom, Dom.Loop loop) {
        if (loop.body.size() != 2) {
            return false;
        }
        Block h = loop.header;
        Block body = null;
        for (Block b : loop.body) {
            if (b != h) {
                body = b;
            }
        }
        if (body == null) {
            return false;
        }
        Instr ht = h.term();
        if (ht == null || ht.op != Op.CBR || ht.blocks.size() != 2) {
            return false;
        }
        boolean bodyIsTrue = ht.blocks.get(0) == body;
        Block exit = ht.blocks.get(bodyIsTrue ? 1 : 0);
        if (ht.blocks.get(bodyIsTrue ? 0 : 1) != body || loop.body.contains(exit)) {
            return false;
        }
        Instr bt = body.term();
        if (bt == null || bt.op != Op.BR || bt.blocks.size() != 1 || bt.blocks.get(0) != h) {
            return false;
        }
        List<Block> outPreds = outsidePreds(dom, loop);
        if (outPreds.size() != 1) {
            return false;
        }
        // Check header phis & test instructions BEFORE creating a preheader so we never
        // mutate the CFG if this loop is not rotatable.
        if (!body.ins.isEmpty() && body.ins.get(0).op == Op.PHI) {
            return false;
        }
        Block rawPre = outPreds.get(0);
        // Separate header into leading phis and pure test instructions.
        List<Instr> phis = new ArrayList<>();
        List<Instr> tests = new ArrayList<>();
        for (Instr i : h.ins) {
            if (i == ht) {
                continue;
            }
            if (i.op == Op.PHI) {
                if (i.blocks.size() != 2 || !i.blocks.contains(rawPre) || !i.blocks.contains(body)) {
                    return false;
                }
                phis.add(i);
            } else {
                if (!i.op.isSpeculatable() || i.op == Op.ALLOCA) {
                    return false;
                }
                tests.add(i);
            }
        }
        if (tests.size() > 6) {
            return false;
        }
        // Header non-phi instructions must not be used outside `h` (only feed `ht`).
        Set<Instr> testSet = Collections.newSetFromMap(new IdentityHashMap<>());
        testSet.addAll(tests);
        for (Block b : f.blocks) {
            if (b == h) {
                continue;
            }
            for (Instr i : b.ins) {
                for (Value a : i.args) {
                    if (testSet.contains(a)) {
                        return false;
                    }
                }
            }
        }
        // Check which header phis are live outside the loop (outside exit phis).
        List<Block> exitPreds = dom.preds.get(exit);
        Set<Instr> liveOutPhis = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Instr> phiSet = Collections.newSetFromMap(new IdentityHashMap<>());
        phiSet.addAll(phis);
        boolean singleExitPred = exitPreds != null && exitPreds.size() == 1;
        for (Block b : f.blocks) {
            if (loop.body.contains(b)) {
                continue;
            }
            for (Instr i : b.ins) {
                if (b == exit && i.op == Op.PHI) {
                    continue;
                }
                for (Value a : i.args) {
                    if (phiSet.contains(a)) {
                        if (!singleExitPred) {
                            return false;
                        }
                        liveOutPhis.add((Instr) a);
                    }
                }
            }
        }
        // Avoid duplicating edges into `exit` if `rawPre` (when BR) or `body` already branches to `exit`.
        Instr rawTerm = rawPre.term();
        if (rawTerm == null) {
            return false;
        }
        if (exitPreds != null && exitPreds.contains(body)) {
            return false;
        }
        if (rawTerm.op == Op.BR && rawTerm.blocks.size() == 1 && exitPreds != null && exitPreds.contains(rawPre)) {
            return false;
        }

        // Check if any header `test` instruction is referenced as a header PHI back-edge
        // (e.g. GVN CSE'd `iv + W` in the body with `iv + W` in the header guard).
        // We materialize those instructions at the end of `body` before cloning the exit test.
        Set<Instr> backEdgeTests = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Instr p : phis) {
            Value bv = argFor(p, body);
            if (bv instanceof Instr && testSet.contains(bv)) {
                backEdgeTests.add((Instr) bv);
            }
        }
        // Now committed to rotate: ensure a dedicated BR preheader (splits CBR edge if needed).
        Block pre = Opt.preheader(f, dom, loop, base -> unique(f, base));
        if (pre == null) {
            return false;
        }
        Instr preTerm = pre.term();
        if (preTerm == null || preTerm.op != Op.BR || preTerm.blocks.size() != 1 || preTerm.blocks.get(0) != h) {
            return false;
        }
        // Every phi update on the `body` edge must be available at the end of `body`.
        Map<Instr, Value> initVal = new IdentityHashMap<>();
        Map<Instr, Value> nextVal = new IdentityHashMap<>();
        for (Instr p : phis) {
            initVal.put(p, argFor(p, pre));
            nextVal.put(p, argFor(p, body));
        }

        // 1. Emit guard test in `pre` using `initVal`.
        Map<Value, Value> preMap = new IdentityHashMap<>(initVal);
        pre.ins.remove(pre.ins.size() - 1);
        for (Instr ti : tests) {
            Instr cp = cloneWith(ti, preMap);
            pre.add(cp);
            preMap.put(ti, cp);
        }
        Instr guardBr = new Instr(Op.CBR);
        guardBr.args.add(preMap.getOrDefault(ht.arg(0), ht.arg(0)));
        guardBr.blocks.add(bodyIsTrue ? body : exit);
        guardBr.blocks.add(bodyIsTrue ? exit : body);
        pre.add(guardBr);

        // 2. Move header phis to the top of `body` (predecessors are now [pre, body]).
        for (int k = phis.size() - 1; k >= 0; k--) {
            Instr p = phis.get(k);
            p.bb = body;
            body.ins.add(0, p);
        }

        // 3. Emit bottom test in `body` using `nextVal`, turning `body` into a self-loop.
        body.ins.remove(body.ins.size() - 1);
        if (!backEdgeTests.isEmpty()) {
            Map<Value, Value> curMap = new IdentityHashMap<>();
            for (Instr ti : tests) {
                if (backEdgeTests.contains(ti)) {
                    Instr cp = cloneWith(ti, curMap);
                    body.add(cp);
                    curMap.put(ti, cp);
                }
            }
            for (Instr p : phis) {
                Value nv = nextVal.get(p);
                if (nv instanceof Instr && curMap.containsKey(nv)) {
                    Value rep = curMap.get(nv);
                    nextVal.put(p, rep);
                    int idx = p.blocks.indexOf(body);
                    if (idx >= 0) {
                        p.setArg(idx, rep);
                    }
                }
            }
        }
        Map<Value, Value> botMap = new IdentityHashMap<>(nextVal);
        for (Instr ti : tests) {
            Instr cp = cloneWith(ti, botMap);
            body.add(cp);
            botMap.put(ti, cp);
        }
        Instr botBr = new Instr(Op.CBR);
        botBr.args.add(botMap.getOrDefault(ht.arg(0), ht.arg(0)));
        botBr.blocks.add(bodyIsTrue ? body : exit);
        botBr.blocks.add(bodyIsTrue ? exit : body);
        body.add(botBr);

        // 4. Split `h` edge in `exit` phis into `pre` (initVal) and `body` (nextVal).
        for (Instr ep : exit.ins) {
            if (ep.op != Op.PHI) {
                break;
            }
            int at = ep.blocks.indexOf(h);
            if (at >= 0) {
                Value oldV = ep.args.get(at);
                Value fromPre = (oldV instanceof Instr && initVal.containsKey(oldV)) ? initVal.get(oldV) : oldV;
                Value fromBody = (oldV instanceof Instr && nextVal.containsKey(oldV)) ? nextVal.get(oldV) : oldV;
                ep.blocks.set(at, pre);
                ep.args.set(at, fromPre);
                ep.blocks.add(body);
                ep.args.add(fromBody);
            }
        }
        // Materialize LCSSA exit phis for any header phis used directly after the loop.
        for (Instr p : liveOutPhis) {
            Instr ep = new Instr(Op.PHI);
            ep.ty = p.ty;
            ep.bb = exit;
            ep.blocks.add(pre);
            ep.args.add(initVal.get(p));
            ep.blocks.add(body);
            ep.args.add(nextVal.get(p));
            exit.ins.add(0, ep);
            for (Block b : f.blocks) {
                if (loop.body.contains(b)) {
                    continue;
                }
                for (Instr i : b.ins) {
                    // Incoming values on the body edge must stay defined in
                    // the body, even when two header phis exchange values.
                    if (b == exit && i.op == Op.PHI) {
                        continue;
                    }
                    for (int k = 0; k < i.args.size(); k++) {
                        if (i.arg(k) == p) {
                            i.setArg(k, ep);
                        }
                    }
                }
            }
        }

        // 5. Remove dead header block `h`.
        f.blocks.remove(h);
        return true;
    }

    /* ------------------------------------------------------------------ */
    /* 4b. Short-Circuit While-Loop Rotation (H -> R -> B -> H)            */
    /* ------------------------------------------------------------------ */

    /**
     * Rotates 3-block short-circuit loops ({@code while (c1 && c2) body}, i.e.
     * {@code H -> R -> B -> H}) into guarded 2-block loops ({@code R <-> B}),
     * and when {@code B} is pure and small, collapses {@code R <-> B} into a
     * single-block self-loop ({@code R -> R}) with a tiny post-loop select
     * bridge. Eliminates 2 basic-block boundaries and 2 full rounds of
     * {@code clang -O0} register spills per iteration (e.g. {@code tokenizer},
     * {@code rle_runs}, {@code interval_union}, {@code match_dynamic}).
     */
    static boolean rotateShortCircuitLoops(Func f) {
        if (f.blocks.size() < 4) {
            return false;
        }
        boolean any = false;
        for (int guard = 0; guard < 32; guard++) {
            Dom dom = new Dom(f);
            boolean did = false;
            for (Dom.Loop loop : dom.loops()) {
                if (tryRotateShortCircuit(f, dom, loop)) {
                    did = true;
                    any = true;
                    break;
                }
            }
            if (!did) {
                break;
            }
        }
        return any;
    }

    private static boolean tryRotateShortCircuit(Func f, Dom dom, Dom.Loop loop) {
        if (loop.body.size() != 3) {
            return false;
        }
        Block h = loop.header;
        Instr ht = h.term();
        if (ht == null || ht.op != Op.CBR || ht.blocks.size() != 2) {
            return false;
        }
        Block h0 = ht.blocks.get(0);
        Block h1 = ht.blocks.get(1);
        boolean rIsTrue;
        Block r, exit;
        if (loop.body.contains(h0) && !loop.body.contains(h1)) {
            rIsTrue = true;
            r = h0;
            exit = h1;
        } else if (loop.body.contains(h1) && !loop.body.contains(h0)) {
            rIsTrue = false;
            r = h1;
            exit = h0;
        } else {
            return false;
        }
        if (r == h) {
            return false;
        }
        Block b = null;
        for (Block cand : loop.body) {
            if (cand != h && cand != r) {
                b = cand;
            }
        }
        if (b == null) {
            return false;
        }
        // Check CFG shape: h -> (r, exit), r -> (b, exit), b -> h.
        List<Block> rPreds = dom.preds.get(r);
        List<Block> bPreds = dom.preds.get(b);
        if (rPreds == null || rPreds.size() != 1 || rPreds.get(0) != h) {
            return false;
        }
        if (bPreds == null || bPreds.size() != 1 || bPreds.get(0) != r) {
            return false;
        }
        if ((!r.ins.isEmpty() && r.ins.get(0).op == Op.PHI)
                || (!b.ins.isEmpty() && b.ins.get(0).op == Op.PHI)) {
            return false;
        }
        Instr rt = r.term();
        if (rt == null || rt.op != Op.CBR || rt.blocks.size() != 2) {
            return false;
        }
        boolean bIsTrue;
        if (rt.blocks.get(0) == b && rt.blocks.get(1) == exit) {
            bIsTrue = true;
        } else if (rt.blocks.get(1) == b && rt.blocks.get(0) == exit) {
            bIsTrue = false;
        } else {
            return false;
        }
        Instr bt = b.term();
        if (bt == null || bt.op != Op.BR || bt.blocks.size() != 1 || bt.blocks.get(0) != h) {
            return false;
        }
        List<Block> outPreds = outsidePreds(dom, loop);
        if (outPreds.size() != 1) {
            return false;
        }
        Block rawPre = outPreds.get(0);
        Instr rawTerm = rawPre.term();
        if (rawTerm == null) {
            return false;
        }
        List<Block> exitPreds = dom.preds.get(exit);
        if (exitPreds == null || exitPreds.contains(b)) {
            return false;
        }
        if (rawTerm.op == Op.BR && rawTerm.blocks.size() == 1 && exitPreds.contains(rawPre)) {
            return false;
        }
        boolean exitOnlyHR = exitPreds.size() == 2 && exitPreds.contains(h) && exitPreds.contains(r);

        // Split header `h` into phis and pure test instructions.
        List<Instr> phis = new ArrayList<>();
        List<Instr> hTests = new ArrayList<>();
        for (Instr i : h.ins) {
            if (i == ht) {
                continue;
            }
            if (i.op == Op.PHI) {
                if (i.blocks.size() != 2 || !i.blocks.contains(rawPre) || !i.blocks.contains(b)) {
                    return false;
                }
                phis.add(i);
            } else {
                if (!i.op.isSpeculatable() || i.op == Op.ALLOCA) {
                    return false;
                }
                hTests.add(i);
            }
        }
        if (hTests.size() > 4) {
            return false;
        }
        Set<Instr> testSet = Collections.newSetFromMap(new IdentityHashMap<>());
        testSet.addAll(hTests);
        Set<Instr> phiSet = Collections.newSetFromMap(new IdentityHashMap<>());
        phiSet.addAll(phis);
        // Ensure no back-edge references a header test directly, and check outside uses.
        for (Instr p : phis) {
            if (testSet.contains(argFor(p, b))) {
                return false;
            }
        }
        Value c1Val = ht.arg(0);
        boolean c1UsedOut = false;
        Set<Instr> liveOutPhis = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Block blk : f.blocks) {
            if (blk == h) {
                continue;
            }
            for (Instr ins : blk.ins) {
                if (blk == exit && ins.op == Op.PHI) {
                    // An exit PHI reading a header test other than c1 is rejected.
                    for (Value a : ins.args) {
                        if (testSet.contains(a)) {
                            return false;
                        }
                    }
                    continue;
                }
                for (Value a : ins.args) {
                    if (testSet.contains(a)) {
                        if (a == c1Val && !loop.body.contains(blk) && exitOnlyHR) {
                            c1UsedOut = true;
                        } else {
                            return false;
                        }
                    }
                    if (!loop.body.contains(blk) && phiSet.contains(a)) {
                        if (!exitOnlyHR) {
                            return false;
                        }
                        liveOutPhis.add((Instr) a);
                    }
                }
            }
        }

        // Committed: ensure dedicated BR preheader `pre`.
        Block pre = Opt.preheader(f, dom, loop, base -> unique(f, base));
        if (pre == null) {
            return false;
        }
        Instr preTerm = pre.term();
        if (preTerm == null || preTerm.op != Op.BR || preTerm.blocks.size() != 1 || preTerm.blocks.get(0) != h) {
            return false;
        }
        Map<Instr, Value> initVal = new IdentityHashMap<>();
        Map<Instr, Value> nextVal = new IdentityHashMap<>();
        for (Instr p : phis) {
            initVal.put(p, argFor(p, pre));
            nextVal.put(p, argFor(p, b));
        }

        // Check if we can peel the first RHS check `r0` so the 0-trip fast path
        // bypasses all loop PHIs (`pre -> r0 -> exit`) and `r0` dominates `b <-> r`
        // (enabling GVN to eliminate invariant loads in `r` automatically).
        boolean canPeelR = r.ins.size() <= 9;
        Set<Instr> rInsSet = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int k = 0; canPeelR && k < r.ins.size() - 1; k++) {
            Instr ri = r.ins.get(k);
            if (ri.op == Op.PHI || ri.op == Op.STORE || ri.op == Op.CALL || ri.op == Op.ALLOCA) {
                canPeelR = false;
            }
            rInsSet.add(ri);
        }
        List<Instr> rUsedInB = new ArrayList<>();
        if (canPeelR) {
            Set<Instr> rUsedInBSet = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Block blk : f.blocks) {
                if (blk == r) {
                    continue;
                }
                for (Instr ins : blk.ins) {
                    if (blk == exit && ins.op == Op.PHI) {
                        continue;
                    }
                    for (Value a : ins.args) {
                        if (rInsSet.contains(a)) {
                            if (blk == b) {
                                if (rUsedInBSet.add((Instr) a)) {
                                    rUsedInB.add((Instr) a);
                                }
                            } else {
                                canPeelR = false;
                                break;
                            }
                        }
                    }
                    if (!canPeelR) {
                        break;
                    }
                }
                if (!canPeelR) {
                    break;
                }
            }
        }

        if (canPeelR) {
            // Peeled 2-block rotation: pre -> r0 -> b <-> r -> exit
            Block r0 = new Block(f, unique(f, "sc.rhs0"));
            f.blocks.add(f.blocks.indexOf(pre) + 1, r0);

            // 1. Guard test in `pre`: c1(initVal) ? r0 : exit.
            Map<Value, Value> preMap = new IdentityHashMap<>(initVal);
            pre.ins.remove(pre.ins.size() - 1);
            for (Instr ti : hTests) {
                Instr cp = cloneWith(ti, preMap);
                pre.add(cp);
                preMap.put(ti, cp);
            }
            Instr guardBr = new Instr(Op.CBR);
            guardBr.args.add(preMap.getOrDefault(c1Val, c1Val));
            guardBr.blocks.add(rIsTrue ? r0 : exit);
            guardBr.blocks.add(rIsTrue ? exit : r0);
            pre.add(guardBr);

            // 2. Populate `r0` as clone of `r` with `initVal`.
            Map<Value, Value> r0Map = new IdentityHashMap<>(initVal);
            for (int k = 0; k < r.ins.size() - 1; k++) {
                Instr ri = r.ins.get(k);
                Instr cp = cloneWith(ri, r0Map);
                r0.add(cp);
                r0Map.put(ri, cp);
            }
            Instr r0Br = new Instr(Op.CBR);
            r0Br.args.add(r0Map.getOrDefault(rt.arg(0), rt.arg(0)));
            r0Br.blocks.add(bIsTrue ? b : exit);
            r0Br.blocks.add(bIsTrue ? exit : b);
            r0.add(r0Br);

            // 3. Move header PHIs to top of `b` with edges [r0: initVal, r: nextVal],
            //    and add PHIs in `b` for any `r`-defined values consumed by `b`.
            Map<Instr, Instr> rToPhi = new IdentityHashMap<>();
            for (Instr ri : rUsedInB) {
                Instr rp = new Instr(Op.PHI);
                rp.ty = ri.ty;
                rp.bb = b;
                rp.blocks.add(r0);
                rp.args.add(r0Map.get(ri));
                rp.blocks.add(r);
                rp.args.add(ri);
                rToPhi.put(ri, rp);
            }
            // Rewrite uses of `r`-defined values inside `b` to their new PHIs.
            if (!rToPhi.isEmpty()) {
                for (Instr ins : b.ins) {
                    for (int k = 0; k < ins.args.size(); k++) {
                        Value a = ins.arg(k);
                        if (a instanceof Instr && rToPhi.containsKey(a)) {
                            ins.setArg(k, rToPhi.get(a));
                        }
                    }
                }
            }
            for (int k = rUsedInB.size() - 1; k >= 0; k--) {
                b.ins.add(0, rToPhi.get(rUsedInB.get(k)));
            }
            for (int k = phis.size() - 1; k >= 0; k--) {
                Instr p = phis.get(k);
                p.bb = b;
                p.blocks.clear();
                p.args.clear();
                p.blocks.add(r0);
                p.args.add(initVal.get(p));
                p.blocks.add(r);
                p.args.add(nextVal.get(p));
                b.ins.add(0, p);
            }

            // 4. Emit bottom test in `b`: c1(nextVal) ? r : exit.
            Map<Value, Value> botMap = new IdentityHashMap<>(nextVal);
            b.ins.remove(b.ins.size() - 1);
            for (Instr ti : hTests) {
                Instr cp = cloneWith(ti, botMap);
                b.add(cp);
                botMap.put(ti, cp);
            }
            Instr botBr = new Instr(Op.CBR);
            botBr.args.add(botMap.getOrDefault(c1Val, c1Val));
            botBr.blocks.add(rIsTrue ? r : exit);
            botBr.blocks.add(rIsTrue ? exit : r);
            b.add(botBr);

            // 5. Rewrite uses of header PHIs inside `r` to `nextVal` (since `b` dominates `r`).
            for (Instr ins : r.ins) {
                for (int k = 0; k < ins.args.size(); k++) {
                    Value a = ins.arg(k);
                    if (a instanceof Instr && nextVal.containsKey(a)) {
                        ins.setArg(k, nextVal.get(a));
                    }
                }
            }

            // 6. Patch `exit` PHIs: split `(h, v)` into `(pre, init)` + `(b, next)`,
            //    and split `(r, v)` into `(r0, r0Map(v))` + `(r, nextMap(v))`.
            for (Instr ep : exit.ins) {
                if (ep.op != Op.PHI) {
                    break;
                }
                int atH = ep.blocks.indexOf(h);
                if (atH >= 0) {
                    Value oldV = ep.args.get(atH);
                    Value fromPre = (oldV instanceof Instr && initVal.containsKey(oldV)) ? initVal.get(oldV) : oldV;
                    Value fromB = (oldV instanceof Instr && nextVal.containsKey(oldV)) ? nextVal.get(oldV) : oldV;
                    ep.blocks.set(atH, pre);
                    ep.args.set(atH, fromPre);
                    ep.blocks.add(b);
                    ep.args.add(fromB);
                }
                int atR = ep.blocks.indexOf(r);
                if (atR >= 0) {
                    Value oldV = ep.args.get(atR);
                    Value fromR0 = r0Map.getOrDefault(oldV, oldV);
                    Value fromR = (oldV instanceof Instr && nextVal.containsKey(oldV)) ? nextVal.get(oldV) : oldV;
                    ep.args.set(atR, fromR);
                    ep.blocks.add(r0);
                    ep.args.add(fromR0);
                }
            }
            for (Instr p : liveOutPhis) {
                Instr ep = new Instr(Op.PHI);
                ep.ty = p.ty;
                ep.bb = exit;
                ep.blocks.add(pre);
                ep.args.add(initVal.get(p));
                ep.blocks.add(r0);
                ep.args.add(initVal.get(p));
                ep.blocks.add(b);
                ep.args.add(nextVal.get(p));
                ep.blocks.add(r);
                ep.args.add(nextVal.get(p));
                exit.ins.add(0, ep);
                for (Block blk : f.blocks) {
                    if (loop.body.contains(blk) || blk == r0) {
                        continue;
                    }
                    for (Instr ins : blk.ins) {
                        if (ins == ep) {
                            continue;
                        }
                        for (int k = 0; k < ins.args.size(); k++) {
                            if (ins.arg(k) == p) {
                                ins.setArg(k, ep);
                            }
                        }
                    }
                }
            }
            if (c1UsedOut && c1Val instanceof Instr) {
                Instr c1Phi = new Instr(Op.PHI);
                c1Phi.ty = Ty.I1;
                c1Phi.bb = exit;
                c1Phi.blocks.add(pre);
                c1Phi.args.add(Const.bool(!rIsTrue));
                c1Phi.blocks.add(r0);
                c1Phi.args.add(Const.bool(rIsTrue));
                c1Phi.blocks.add(b);
                c1Phi.args.add(Const.bool(!rIsTrue));
                c1Phi.blocks.add(r);
                c1Phi.args.add(Const.bool(rIsTrue));
                exit.ins.add(0, c1Phi);
                for (Block blk : f.blocks) {
                    if (loop.body.contains(blk) || blk == r0) {
                        continue;
                    }
                    for (Instr ins : blk.ins) {
                        if (ins == c1Phi) {
                            continue;
                        }
                        for (int k = 0; k < ins.args.size(); k++) {
                            if (ins.arg(k) == c1Val) {
                                ins.setArg(k, c1Phi);
                            }
                        }
                    }
                }
            }
            f.blocks.remove(h);
            return true;
        }

        // Fallback (non-peeled 2-block rotation: pre -> r <-> b -> exit).
        // 1. Emit guard test in `pre`: c1(initVal) ? r : exit.
        Map<Value, Value> preMap = new IdentityHashMap<>(initVal);
        pre.ins.remove(pre.ins.size() - 1);
        for (Instr ti : hTests) {
            Instr cp = cloneWith(ti, preMap);
            pre.add(cp);
            preMap.put(ti, cp);
        }
        Instr guardBr = new Instr(Op.CBR);
        guardBr.args.add(preMap.getOrDefault(c1Val, c1Val));
        guardBr.blocks.add(rIsTrue ? r : exit);
        guardBr.blocks.add(rIsTrue ? exit : r);
        pre.add(guardBr);

        // 2. Move header PHIs to the top of `r` (preds are [pre, b]).
        for (int k = phis.size() - 1; k >= 0; k--) {
            Instr p = phis.get(k);
            p.bb = r;
            r.ins.add(0, p);
        }

        // 3. Emit bottom test in `b`: c1(nextVal) ? r : exit.
        Map<Value, Value> botMap = new IdentityHashMap<>(nextVal);
        b.ins.remove(b.ins.size() - 1);
        for (Instr ti : hTests) {
            Instr cp = cloneWith(ti, botMap);
            b.add(cp);
            botMap.put(ti, cp);
        }
        Value c1Next = botMap.getOrDefault(c1Val, c1Val);
        Instr botBr = new Instr(Op.CBR);
        botBr.args.add(c1Next);
        botBr.blocks.add(rIsTrue ? r : exit);
        botBr.blocks.add(rIsTrue ? exit : r);
        b.add(botBr);

        // 4. Patch `exit` PHIs: split `(h, oldV)` into `(pre, init)` and `(b, next)`.
        for (Instr ep : exit.ins) {
            if (ep.op != Op.PHI) {
                break;
            }
            int at = ep.blocks.indexOf(h);
            if (at >= 0) {
                Value oldV = ep.args.get(at);
                Value fromPre = (oldV instanceof Instr && initVal.containsKey(oldV)) ? initVal.get(oldV) : oldV;
                Value fromB = (oldV instanceof Instr && nextVal.containsKey(oldV)) ? nextVal.get(oldV) : oldV;
                ep.blocks.set(at, pre);
                ep.args.set(at, fromPre);
                ep.blocks.add(b);
                ep.args.add(fromB);
            }
        }
        // Materialize LCSSA exit PHIs for live-out header PHIs and `c1`.
        for (Instr p : liveOutPhis) {
            Instr ep = new Instr(Op.PHI);
            ep.ty = p.ty;
            ep.bb = exit;
            ep.blocks.add(pre);
            ep.args.add(initVal.get(p));
            ep.blocks.add(r);
            ep.args.add(p);
            ep.blocks.add(b);
            ep.args.add(nextVal.get(p));
            exit.ins.add(0, ep);
            for (Block blk : f.blocks) {
                if (loop.body.contains(blk)) {
                    continue;
                }
                for (Instr ins : blk.ins) {
                    if (ins == ep) {
                        continue;
                    }
                    for (int k = 0; k < ins.args.size(); k++) {
                        if (ins.arg(k) == p) {
                            ins.setArg(k, ep);
                        }
                    }
                }
            }
        }
        if (c1UsedOut && c1Val instanceof Instr) {
            Instr c1Phi = new Instr(Op.PHI);
            c1Phi.ty = Ty.I1;
            c1Phi.bb = exit;
            c1Phi.blocks.add(pre);
            c1Phi.args.add(Const.bool(!rIsTrue));
            c1Phi.blocks.add(r);
            c1Phi.args.add(Const.bool(rIsTrue));
            c1Phi.blocks.add(b);
            c1Phi.args.add(Const.bool(!rIsTrue));
            exit.ins.add(0, c1Phi);
            for (Block blk : f.blocks) {
                if (loop.body.contains(blk)) {
                    continue;
                }
                for (Instr ins : blk.ins) {
                    if (ins == c1Phi) {
                        continue;
                    }
                    for (int k = 0; k < ins.args.size(); k++) {
                        if (ins.arg(k) == c1Val) {
                            ins.setArg(k, c1Phi);
                        }
                    }
                }
            }
        }

        // 5. Remove dead header `h`.
        f.blocks.remove(h);
        return true;
    }

    /* ------------------------------------------------------------------ */
    /* 4b. Fixed-Width Branchless Vector Prefix-Match                      */
    /* ------------------------------------------------------------------ */

    /**
     * Converts a fixed-bound contiguous element-equality prefix-match loop:
     * <pre>
     *   while (k &lt; C &amp;&amp; A[k] == B[k]) k = k + 1;
     * </pre>
     * (for constant {@code 2 <= C <= 8}, where {@code A} and {@code B} point to
     * {@code [len x i32]} arrays with {@code len >= C}) into branchless SIMD
     * vector comparisons plus {@code @llvm.cttz.i32}. Because all {@code C}
     * elements lie within the same {@code [len x i32]} row object, loading them
     * via power-of-two chunks summing to {@code C} never over-reads past row end.
     */
    static boolean vectorizePrefixMatch(Func f) {
        if (System.getenv("SPL_NO_VEC") != null || f.blocks.size() < 3) {
            return false;
        }
        boolean any = false;
        for (int guard = 0; guard < 16; guard++) {
            Dom dom = new Dom(f);
            boolean did = false;
            for (Dom.Loop loop : dom.loops()) {
                if (tryVectorizePrefixMatch(f, dom, loop)) {
                    did = true;
                    any = true;
                    break;
                }
            }
            if (!did) {
                break;
            }
        }
        return any;
    }

    private static boolean tryVectorizePrefixMatch(Func f, Dom dom, Dom.Loop loop) {
        if (loop.body.size() != 3) {
            return false;
        }
        Block h = loop.header;
        Instr ht = h.term();
        if (ht == null || ht.op != Op.CBR || ht.blocks.size() != 2) {
            return false;
        }
        Block t0 = ht.blocks.get(0);
        Block t1 = ht.blocks.get(1);
        boolean rIsTrue;
        Block r, exit;
        if (loop.body.contains(t0) && t0 != h && !loop.body.contains(t1)) {
            rIsTrue = true;
            r = t0;
            exit = t1;
        } else if (loop.body.contains(t1) && t1 != h && !loop.body.contains(t0)) {
            rIsTrue = false;
            r = t1;
            exit = t0;
        } else {
            return false;
        }
        if (!rIsTrue) {
            return false;
        }
        Block b = null;
        for (Block cand : loop.body) {
            if (cand != h && cand != r) {
                b = cand;
            }
        }
        if (b == null) {
            return false;
        }
        if (dom.preds.get(r).size() != 1 || dom.preds.get(b).size() != 1) {
            return false;
        }
        Instr rt = r.term();
        if (rt == null || rt.op != Op.CBR || rt.blocks.size() != 2) {
            return false;
        }
        boolean eqToB;
        if (rt.blocks.get(0) == b && rt.blocks.get(1) == exit) {
            eqToB = true;
        } else if (rt.blocks.get(1) == b && rt.blocks.get(0) == exit) {
            eqToB = false;
        } else {
            return false;
        }
        Instr bt = b.term();
        if (bt == null || bt.op != Op.BR || bt.blocks.size() != 1 || bt.blocks.get(0) != h) {
            return false;
        }

        // Header must have exactly one i32 PHI `k`, initialized to 0 on all outside edges.
        Instr kPhi = null;
        List<Instr> hOther = new ArrayList<>();
        for (Instr i : h.ins) {
            if (i == ht) {
                continue;
            }
            if (i.op == Op.PHI) {
                if (kPhi != null || i.ty != Ty.I32) {
                    return false;
                }
                kPhi = i;
            } else {
                hOther.add(i);
            }
        }
        if (kPhi == null) {
            return false;
        }
        Value kBack = null;
        for (int idx = 0; idx < kPhi.blocks.size(); idx++) {
            Block src = kPhi.blocks.get(idx);
            Value v = kPhi.args.get(idx);
            if (src == b) {
                kBack = v;
            } else if (!(v instanceof Const) || ((Const) v).i32() != 0) {
                return false;
            }
        }
        if (kBack == null || !isPlusOne(kBack, kPhi)) {
            return false;
        }
        // Body `b` must only compute `k + 1` and jump back to `h`.
        if (b.ins.size() != 2 || b.ins.get(0) != kBack) {
            return false;
        }

        // Parse header upper-bound comparison: k < C, k <= C-1, k + off < C, k + off <= C-1.
        if (!(ht.arg(0) instanceof Instr)) {
            return false;
        }
        Instr hCmp = (Instr) ht.arg(0);
        if (hCmp.op != Op.ICMP || hCmp.bb != h || hCmp.args.size() != 2) {
            return false;
        }
        String pred = hCmp.pred;
        Value lhs = hCmp.arg(0);
        Value rhs = hCmp.arg(1);
        if ("sgt".equals(pred) || "sge".equals(pred)) {
            Value tmp = lhs;
            lhs = rhs;
            rhs = tmp;
            pred = "sgt".equals(pred) ? "slt" : "sle";
        }
        if (!"slt".equals(pred) && !"sle".equals(pred)) {
            return false;
        }
        if (!(rhs instanceof Const)) {
            return false;
        }
        long cBound = ((Const) rhs).i32();
        long lhsOff = 0;
        if (lhs == kPhi) {
            lhsOff = 0;
        } else if (lhs instanceof Instr && ((Instr) lhs).op == Op.ADD && ((Instr) lhs).bb == h) {
            Instr la = (Instr) lhs;
            Const oc = la.arg(0) == kPhi ? la.constArg(1) : (la.arg(1) == kPhi ? la.constArg(0) : null);
            if (oc == null || oc.i32() < 0) {
                return false;
            }
            lhsOff = oc.i32();
        } else {
            return false;
        }
        long limitLong = ("sle".equals(pred) ? cBound + 1L : cBound) - lhsOff;
        if (limitLong < 2 || limitLong > 8) {
            return false;
        }
        int limit = (int) limitLong;

        // Check `r`: `A[k] == B[k]` (or `!=` when !eqToB).
        if (!(rt.arg(0) instanceof Instr)) {
            return false;
        }
        Instr rCmp = (Instr) rt.arg(0);
        if (rCmp.op != Op.ICMP || rCmp.bb != r || rCmp.args.size() != 2) {
            return false;
        }
        boolean wantEq = eqToB ? "eq".equals(rCmp.pred) : "ne".equals(rCmp.pred);
        if (!wantEq) {
            return false;
        }
        if (!(rCmp.arg(0) instanceof Instr) || !(rCmp.arg(1) instanceof Instr)) {
            return false;
        }
        Instr loadA = (Instr) rCmp.arg(0);
        Instr loadB = (Instr) rCmp.arg(1);
        if (loadA.op != Op.LOAD || loadB.op != Op.LOAD || loadA.ty != Ty.I32 || loadB.ty != Ty.I32
                || loadA.bb != r || loadB.bb != r) {
            return false;
        }
        if (!(loadA.arg(0) instanceof Instr) || !(loadB.arg(0) instanceof Instr)) {
            return false;
        }
        Instr gepA = (Instr) loadA.arg(0);
        Instr gepB = (Instr) loadB.arg(0);
        if (gepA.op != Op.GEP || gepB.op != Op.GEP || gepA.bb != r || gepB.bb != r
                || gepA.args.size() != 3 || gepB.args.size() != 3
                || gepA.constArg(1) == null || gepA.constArg(1).i32() != 0
                || gepB.constArg(1) == null || gepB.constArg(1).i32() != 0
                || gepA.arg(2) != kPhi || gepB.arg(2) != kPhi) {
            return false;
        }
        if (gepA.aux == null || gepA.aux.kind != Ir.TK.ARRAY || gepA.aux.elem != Ty.I32 || gepA.aux.len < limit
                || gepB.aux == null || gepB.aux.kind != Ir.TK.ARRAY || gepB.aux.elem != Ty.I32 || gepB.aux.len < limit) {
            return false;
        }
        // Any remaining instructions in `r` must be speculatable loop-invariant helpers (e.g. row GEP).
        Set<Instr> rCore = Collections.newSetFromMap(new IdentityHashMap<>());
        rCore.add(gepA);
        rCore.add(gepB);
        rCore.add(loadA);
        rCore.add(loadB);
        rCore.add(rCmp);
        rCore.add(rt);
        List<Instr> rInvHelpers = new ArrayList<>();
        Set<Instr> rInvSet = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Instr ri : r.ins) {
            if (rCore.contains(ri)) {
                continue;
            }
            if (!ri.op.isSpeculatable() || ri.op == Op.ALLOCA || ri.op == Op.PHI) {
                return false;
            }
            for (Value a : ri.args) {
                if (a instanceof Instr && loop.body.contains(((Instr) a).bb) && !rInvSet.contains(a)) {
                    return false;
                }
            }
            rInvHelpers.add(ri);
            rInvSet.add(ri);
        }
        Value baseA = gepA.arg(0);
        Value baseB = gepB.arg(0);
        if ((baseA instanceof Instr && loop.body.contains(((Instr) baseA).bb) && !rInvSet.contains(baseA))
                || (baseB instanceof Instr && loop.body.contains(((Instr) baseB).bb) && !rInvSet.contains(baseB))) {
            return false;
        }

        // Verify no value defined inside `loop.body` escapes except `kPhi` (and rInvHelpers used nowhere outside).
        for (Block blk : f.blocks) {
            if (loop.body.contains(blk)) {
                continue;
            }
            for (Instr ins : blk.ins) {
                for (Value a : ins.args) {
                    if (a instanceof Instr && loop.body.contains(((Instr) a).bb) && a != kPhi) {
                        return false;
                    }
                }
            }
        }
        // Check `exit` PHIs: incoming values from `h` and `r` must agree so merging edges is valid.
        for (Instr ep : exit.ins) {
            if (ep.op != Op.PHI) {
                break;
            }
            int atH = ep.blocks.indexOf(h);
            int atR = ep.blocks.indexOf(r);
            if (atH >= 0 && atR >= 0 && ep.args.get(atH) != ep.args.get(atR)) {
                return false;
            }
        }

        // ---- Committed: rewrite `h` into branchless vector prefix-match -> `exit` ----
        h.ins.clear();
        for (Instr helper : rInvHelpers) {
            helper.bb = h;
            h.ins.add(helper);
        }
        Value mask = null;
        int off = 0;
        while (off < limit) {
            int rem = limit - off;
            int w = rem >= 8 ? 8 : (rem >= 4 ? 4 : (rem >= 2 ? 2 : 1));
            Instr pa = new Instr(Op.GEP);
            pa.ty = Ty.PTR;
            pa.pred = "inbounds";
            pa.aux = gepA.aux;
            pa.bb = h;
            pa.args.add(baseA);
            pa.args.add(Const.i32(0));
            pa.args.add(Const.i32(off));
            h.ins.add(pa);

            Instr pb = new Instr(Op.GEP);
            pb.ty = Ty.PTR;
            pb.pred = "inbounds";
            pb.aux = gepB.aux;
            pb.bb = h;
            pb.args.add(baseB);
            pb.args.add(Const.i32(0));
            pb.args.add(Const.i32(off));
            h.ins.add(pb);

            Value chunkMask;
            if (w == 1) {
                Instr la = new Instr(Op.LOAD);
                la.ty = Ty.I32;
                la.aux = Ty.I32;
                la.bb = h;
                la.args.add(pa);
                h.ins.add(la);
                Instr lb = new Instr(Op.LOAD);
                lb.ty = Ty.I32;
                lb.aux = Ty.I32;
                lb.bb = h;
                lb.args.add(pb);
                h.ins.add(lb);
                Instr ne = new Instr(Op.ICMP);
                ne.ty = Ty.I1;
                ne.pred = "ne";
                ne.bb = h;
                ne.args.add(la);
                ne.args.add(lb);
                h.ins.add(ne);
                Instr zx = Instr.of(Op.ZEXT, Ty.I32, ne);
                zx.bb = h;
                h.ins.add(zx);
                chunkMask = zx;
            } else {
                Ty v32 = Ty.vector(w, Ty.I32);
                Ty v1 = Ty.vector(w, Ty.I1);
                Ty iW = Ty.intBits(w);
                Instr va = new Instr(Op.LOAD);
                va.ty = v32;
                va.aux = v32;
                va.bb = h;
                va.args.add(pa);
                h.ins.add(va);
                Instr vb = new Instr(Op.LOAD);
                vb.ty = v32;
                vb.aux = v32;
                vb.bb = h;
                vb.args.add(pb);
                h.ins.add(vb);
                Instr ne = new Instr(Op.ICMP);
                ne.ty = v1;
                ne.pred = "ne";
                ne.bb = h;
                ne.args.add(va);
                ne.args.add(vb);
                h.ins.add(ne);
                Instr fr = Instr.of(Op.FREEZE, v1, ne);
                fr.bb = h;
                h.ins.add(fr);
                Instr bc = Instr.of(Op.BITCAST, iW, fr);
                bc.bb = h;
                h.ins.add(bc);
                Instr zx = Instr.of(Op.ZEXT, Ty.I32, bc);
                zx.bb = h;
                h.ins.add(zx);
                chunkMask = zx;
            }
            if (off > 0) {
                Instr sh = Instr.of(Op.SHL, Ty.I32, chunkMask, Const.i32(off));
                sh.bb = h;
                h.ins.add(sh);
                chunkMask = sh;
            }
            if (mask == null) {
                mask = chunkMask;
            } else {
                Instr orM = Instr.of(Op.OR, Ty.I32, mask, chunkMask);
                orM.bb = h;
                h.ins.add(orM);
                mask = orM;
            }
            off += w;
        }

        Instr sent = Instr.of(Op.OR, Ty.I32, mask, Const.i32(1 << limit));
        sent.bb = h;
        h.ins.add(sent);

        Instr cttz = new Instr(Op.CALL);
        cttz.ty = Ty.I32;
        cttz.pred = "@llvm.cttz.i32";
        cttz.bb = h;
        cttz.args.add(sent);
        cttz.args.add(Const.TRUE);
        h.ins.add(cttz);

        Instr jump = new Instr(Op.BR);
        jump.bb = h;
        jump.blocks.add(exit);
        h.ins.add(jump);

        // Patch `exit` PHIs and replace all outside uses of `kPhi` with `cttz`.
        for (Instr ep : exit.ins) {
            if (ep.op != Op.PHI) {
                break;
            }
            int atR = ep.blocks.indexOf(r);
            if (atR >= 0) {
                ep.blocks.remove(atR);
                ep.args.remove(atR);
            }
        }
        Dom.replaceAllUses(f, kPhi, cttz);
        f.blocks.remove(r);
        f.blocks.remove(b);
        return true;
    }

    /* ------------------------------------------------------------------ */
    /* 5. Walking Pointer PHI Coalescing                                   */
    /* ------------------------------------------------------------------ */

    /**
     * Coalesces sibling walking pointer PHIs in the same loop that share a
     * common base pointer, array element type, and constant step, differing
     * only by a constant element offset (e.g. stencil/FIR windows
     * {@code a[i-2], a[i-1], a[i], a[i+1], a[i+2]}).
     *
     * <p>Under {@code clang -O0} FastRegAlloc, each pointer PHI costs a stack
     * spill/reload on every iteration plus a pointer increment. Replacing
     * {@code k} sibling pointer PHIs with one base pointer PHI and constant-
     * offset GEPs ({@code gep base, 0, delta}) eliminates {@code k-1} PHIs and
     * lets x86-64 fold the byte offset directly into load/store addressing.</p>
     */
    static boolean coalesceWalkingPtrs(Func f) {
        boolean any = false;
        Dom dom = new Dom(f);
        for (Dom.Loop loop : dom.loops()) {
            if (coalesceLoopPtrs(f, dom, loop)) {
                any = true;
            }
        }
        return any;
    }

    private static final class WalkPtr {
        final Instr phi;
        final Instr stepGep;
        final Block latch;
        final Value root;
        final Ty arrTy;
        final int initOff;
        final int step;

        WalkPtr(Instr phi, Instr stepGep, Block latch, Value root, Ty arrTy, int initOff, int step) {
            this.phi = phi;
            this.stepGep = stepGep;
            this.latch = latch;
            this.root = root;
            this.arrTy = arrTy;
            this.initOff = initOff;
            this.step = step;
        }
    }

    private static boolean coalesceLoopPtrs(Func f, Dom dom, Dom.Loop loop) {
        Block h = loop.header;
        // Require a single back-edge latch so all coalesced pointers step identically.
        Block latch = null;
        Block pre = null;
        for (Block p : dom.preds.get(h)) {
            if (loop.body.contains(p)) {
                if (latch != null) {
                    return false;
                }
                latch = p;
            } else {
                if (pre != null) {
                    return false;
                }
                pre = p;
            }
        }
        if (latch == null || pre == null) {
            return false;
        }

        List<WalkPtr> ptrs = new ArrayList<>();
        for (Instr i : h.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            if (i.ty != Ty.PTR || i.blocks.size() != 2) {
                continue;
            }
            Value init = argFor(i, pre);
            Value next = argFor(i, latch);
            if (!(next instanceof Instr)) {
                continue;
            }
            Instr stepGep = (Instr) next;
            if (stepGep.op != Op.GEP || stepGep.args.size() != 3 || stepGep.arg(0) != i
                    || stepGep.aux == null || stepGep.aux.kind != Ir.TK.ARRAY || stepGep.aux.elem != Ty.I32
                    || stepGep.constArg(1) == null || stepGep.constArg(1).i32() != 0
                    || stepGep.constArg(2) == null) {
                continue;
            }
            int step = stepGep.constArg(2).i32();
            Value root = init;
            int initOff = 0;
            if (init instanceof Instr) {
                Instr ig = (Instr) init;
                if (ig.op == Op.GEP && ig.args.size() == 3 && stepGep.aux.equals(ig.aux)
                        && ig.constArg(1) != null && ig.constArg(1).i32() == 0
                        && ig.constArg(2) != null) {
                    root = ig.arg(0);
                    initOff = ig.constArg(2).i32();
                }
            }
            // Only coalesce if `phi` is never used outside the loop directly.
            if (usedOutsideLoop(f, loop, i)) {
                continue;
            }
            ptrs.add(new WalkPtr(i, stepGep, latch, root, stepGep.aux, initOff, step));
        }
        if (ptrs.size() < 2) {
            return false;
        }

        // Group walking pointers by (root, arrTy, step).
        List<List<WalkPtr>> groups = new ArrayList<>();
        for (WalkPtr wp : ptrs) {
            List<WalkPtr> bucket = null;
            for (List<WalkPtr> g : groups) {
                WalkPtr rep = g.get(0);
                if (rep.root.equals(wp.root) && rep.arrTy.equals(wp.arrTy) && rep.step == wp.step) {
                    bucket = g;
                    break;
                }
            }
            if (bucket == null) {
                bucket = new ArrayList<>();
                groups.add(bucket);
            }
            bucket.add(wp);
        }

        boolean any = false;
        Block exitSplit = null;
        Block exitTarget = null;
        for (List<WalkPtr> g : groups) {
            if (g.size() < 2) {
                continue;
            }
            // Choose leader with minimum initOffset so deltas are small non-negative constants.
            WalkPtr leader = g.get(0);
            for (WalkPtr wp : g) {
                if (wp.initOff < leader.initOff) {
                    leader = wp;
                }
            }
            for (WalkPtr wp : g) {
                if (wp == leader) {
                    continue;
                }
                int delta = wp.initOff - leader.initOff;
                // Check if wp.stepGep is used outside the loop (e.g. feeding a scalar tail phi).
                boolean stepUsedOut = usedOutsideLoop(f, loop, wp.stepGep);
                if (stepUsedOut) {
                    // Only split if latch has a single non-loop exit target and all outside
                    // uses of wp.stepGep are PHI operands on that exit edge (SSA dominance).
                    Instr lt = latch.term();
                    if (lt == null || lt.op != Op.CBR || lt.blocks.size() != 2) {
                        continue;
                    }
                    Block t0 = lt.blocks.get(0);
                    Block t1 = lt.blocks.get(1);
                    Block candTarget = exitTarget;
                    int exitIdx = -1;
                    if (exitSplit == null) {
                        exitIdx = loop.body.contains(t0) && !loop.body.contains(t1) ? 1
                                : (loop.body.contains(t1) && !loop.body.contains(t0) ? 0 : -1);
                        if (exitIdx < 0) {
                            continue;
                        }
                        candTarget = lt.blocks.get(exitIdx);
                    }
                    boolean safeOut = true;
                    for (Block b : f.blocks) {
                        if (loop.body.contains(b) || b == exitSplit) {
                            continue;
                        }
                        for (Instr ins : b.ins) {
                            if (!ins.args.contains(wp.stepGep)) {
                                continue;
                            }
                            if (b == candTarget && ins.op == Op.PHI) {
                                for (int k = 0; k < ins.args.size(); k++) {
                                    if (ins.arg(k) == wp.stepGep
                                            && ins.blocks.get(k) != latch
                                            && ins.blocks.get(k) != exitSplit) {
                                        safeOut = false;
                                    }
                                }
                            } else {
                                safeOut = false;
                            }
                        }
                    }
                    if (!safeOut) {
                        continue;
                    }
                    if (exitSplit == null) {
                        exitTarget = candTarget;
                        exitSplit = new Block(f, unique(f, "ptr.exit"));
                        f.blocks.add(f.blocks.indexOf(latch) + 1, exitSplit);
                        lt.blocks.set(exitIdx, exitSplit);
                        Instr ebr = new Instr(Op.BR);
                        ebr.bb = exitSplit;
                        ebr.blocks.add(exitTarget);
                        exitSplit.ins.add(ebr);
                        // Redirect exitTarget phis from `latch` to `exitSplit`.
                        for (Instr ep : exitTarget.ins) {
                            if (ep.op != Op.PHI) {
                                break;
                            }
                            for (int k = 0; k < ep.blocks.size(); k++) {
                                if (ep.blocks.get(k) == latch) {
                                    ep.blocks.set(k, exitSplit);
                                }
                            }
                        }
                    }
                    // Materialize post-loop pointer in exitSplit: `gep leader.stepGep, 0, delta`.
                    Value exitPtr = leader.stepGep;
                    if (delta != 0) {
                        Instr eg = new Instr(Op.GEP);
                        eg.ty = Ty.PTR;
                        eg.pred = "inbounds";
                        eg.aux = wp.arrTy;
                        eg.bb = exitSplit;
                        eg.args.add(leader.stepGep);
                        eg.args.add(Const.i32(0));
                        eg.args.add(Const.i32(delta));
                        exitSplit.insertBefore(exitSplit.term(), eg);
                        exitPtr = eg;
                    }
                    replaceUsesOutsideLoop(f, loop, wp.stepGep, exitPtr);
                }

                // Replace every in-loop use of `wp.phi` (except wp.stepGep) with `gep leader.phi, 0, delta`.
                Value repl = leader.phi;
                if (delta != 0) {
                    Instr offGep = new Instr(Op.GEP);
                    offGep.ty = Ty.PTR;
                    offGep.pred = "inbounds";
                    offGep.aux = wp.arrTy;
                    offGep.bb = h;
                    offGep.args.add(leader.phi);
                    offGep.args.add(Const.i32(0));
                    offGep.args.add(Const.i32(delta));
                    // Place right after all phis in `h`.
                    int insertAt = 0;
                    while (insertAt < h.ins.size() && h.ins.get(insertAt).op == Op.PHI) {
                        insertAt++;
                    }
                    h.ins.add(insertAt, offGep);
                    repl = offGep;
                }
                for (Block b : loop.body) {
                    for (Instr ins : b.ins) {
                        if (ins == wp.stepGep || ins == repl) {
                            continue;
                        }
                        for (int k = 0; k < ins.args.size(); k++) {
                            if (ins.arg(k) == wp.phi) {
                                ins.setArg(k, repl);
                            }
                        }
                    }
                }
                // Remove dead `wp.stepGep` (if no remaining uses inside loop) and `wp.phi`.
                if (!usedInLoop(loop, wp.stepGep, wp.phi)) {
                    wp.stepGep.bb.ins.remove(wp.stepGep);
                }
                h.ins.remove(wp.phi);
                any = true;
            }
        }
        return any;
    }

    private static boolean usedOutsideLoop(Func f, Dom.Loop loop, Instr v) {
        for (Block b : f.blocks) {
            if (loop.body.contains(b)) {
                continue;
            }
            for (Instr i : b.ins) {
                if (i.args.contains(v)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean usedInLoop(Dom.Loop loop, Instr v, Instr ignore) {
        for (Block b : loop.body) {
            for (Instr i : b.ins) {
                if (i == ignore) {
                    continue;
                }
                if (i.args.contains(v)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void replaceUsesOutsideLoop(Func f, Dom.Loop loop, Instr oldV, Value newV) {
        for (Block b : f.blocks) {
            if (loop.body.contains(b)) {
                continue;
            }
            for (Instr i : b.ins) {
                if (i == newV) {
                    continue;
                }
                for (int k = 0; k < i.args.size(); k++) {
                    if (i.arg(k) == oldV) {
                        i.setArg(k, newV);
                    }
                }
            }
        }
    }

    private static Instr cloneWith(Instr orig, Map<Value, Value> subst) {
        Instr cp = new Instr(orig.op);
        cp.ty = orig.ty;
        cp.pred = orig.pred;
        cp.aux = orig.aux;
        for (Value a : orig.args) {
            cp.args.add(subst.getOrDefault(a, a));
        }
        return cp;
    }

    /* ------------------------------------------------------------------ */
    /* Shared helpers                                                      */
    /* ------------------------------------------------------------------ */

    private static List<Block> outsidePreds(Dom dom, Dom.Loop loop) {
        List<Block> out = new ArrayList<>();
        for (Block p : dom.preds.get(loop.header)) {
            if (!loop.body.contains(p)) {
                out.add(p);
            }
        }
        return out;
    }

    private static Value argFor(Instr phi, Block from) {
        int at = phi.blocks.indexOf(from);
        return at < 0 ? null : phi.args.get(at);
    }

    private static boolean isInv(Value v, Dom.Loop loop) {
        return !(v instanceof Instr) || !loop.body.contains(((Instr) v).bb);
    }

    private static boolean isPlusOne(Value v, Value phi) {
        if (!(v instanceof Instr)) {
            return false;
        }
        Instr i = (Instr) v;
        if (i.op != Op.ADD || i.args.size() != 2) {
            return false;
        }
        Const c = i.arg(0) == phi ? i.constArg(1) : (i.arg(1) == phi ? i.constArg(0) : null);
        return c != null && c.i32() == 1;
    }

    private static String unique(Func f, String base) {
        while (true) {
            String candidate = base + "." + (labelSeed++);
            boolean taken = false;
            for (Block b : f.blocks) {
                if (b.label.equals(candidate)) {
                    taken = true;
                    break;
                }
            }
            if (!taken) {
                return candidate;
            }
        }
    }
}
