package impl;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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
import impl.Ir.Module;
import impl.Ir.Op;
import impl.Ir.Param;
import impl.Ir.Symbol;
import impl.Ir.Ty;
import impl.Ir.Value;

/**
 * Scalar optimisation passes. Every pass is a plain rewrite over the IR and is
 * safe to run repeatedly; the driver iterates them until nothing changes.
 */
final class Opt {

    private final Module mod;
    private final boolean unrollLoops;
    private static final boolean vectorEnabled = System.getenv("SPL_NO_VEC") == null;
    private static final boolean divEnabled = System.getenv("SPL_NO_DIV") == null;
    private static final boolean ifConvEnabled = System.getenv("SPL_NO_IFCONV") == null;
    /**
     * Rewriting constant divisions before the loop is unrolled. The recurrence
     * shape {@code x = (17*x + k) % m} only proves its dividend non-negative
     * while one copy of the body is visible, and that proof is what selects the
     * four-instruction unsigned magic over the nine-instruction signed one.
     * Unrolling first buries the remainder inside eight copies of its own magic.
     */
    private static final boolean earlyDiv = System.getenv("SPL_NO_EARLYDIV") == null;
    private static final boolean noHoist = System.getenv("SPL_NO_HOIST") != null;
    private static final boolean localizeEnabled = System.getenv("SPL_NO_LOCALG") == null;
    /**
     * Speculating an arm costs its work on every iteration, whether or not the
     * guard holds. A clamp (one negate) is worth it; the nine-instruction signed
     * magic that replaces a modulo is not — the branchy form skips it about half
     * the time. Arms whose estimated cost exceeds this stay a branch.
     */
    private static final int ifConvMaxCost = envInt("SPL_IFCONV_MAX", 12);

    private static int envInt(String key, int dflt) {
        try {
            String v = System.getenv(key);
            return v == null ? dflt : Integer.parseInt(v.trim());
        } catch (RuntimeException e) {
            return dflt;
        }
    }
        private int labelSeed;

    /**
     * Passes to leave out of this compilation. A pass that throws on a construct
     * it has never seen used to cost the whole function every other pass, because
     * the caller could only fall back to an unoptimised module. The caller now
     * rebuilds from the AST with the offending pass disabled instead, which keeps
     * the rest of the pipeline.
     */
    static java.util.Set<String> skip = new java.util.HashSet<>();

    /** Name of the pass that threw during the last {@link #run()}, or null. */
    static String failedPass;

    /**
     * Drops the aggressive passes (unrolling, vectorising, if-conversion,
     * remainder rewriting) and keeps only the ones whose output is easy to
     * argue about. Used as a second chance when the full pipeline produces IR
     * the verifier rejects: losing the vectoriser costs speed, losing mem2reg
     * costs everything.
     */
    static boolean safeOnly;

    private static final java.util.Set<String> aggressive = new java.util.HashSet<>(
            java.util.Arrays.asList("vectorize", "unroll", "ifConvert", "modIv", "strengthDiv", "narrowMod",
                    "ivsr", "licm", "interchange", "rotate", "rotateSc", "prefixMatch", "tre", "aosToSoa"));

    /** Runs one pass, recording its name if it throws so the caller can retry. */
    private boolean step(String name, java.util.function.BooleanSupplier body) {
        if (skip.contains(name)) {
            return false;
        }
        if (safeOnly && aggressive.contains(name)) {
            return false;
        }
        try {
            boolean r = body.getAsBoolean();
            if (System.getenv("SPL_CHECK") != null) {
                try {
                    IrCheck.verify(mod);
                } catch (Throwable t) {
                    System.err.println("[check] invalid after " + name + ": " + t.getMessage());
                    try {
                        java.nio.file.Files.writeString(
                                java.nio.file.Path.of("/tmp/check_fail.ll"), mod.render());
                    } catch (Throwable ignored) {
                        // debug dump only
                    }
                    System.exit(3);
                }
            }
            return r;
        } catch (Throwable t) {
            failedPass = name;
            throw new RuntimeException("pass " + name + " failed: " + t, t);
        }
    }

    Opt(Module mod) {
        this(mod, true);
    }

    Opt(Module mod, boolean unrollLoops) {
        this.mod = mod;
        this.unrollLoops = unrollLoops;
    }

    void run() {
        if (System.getenv("SPL_NO_SOA") == null) {
            step("globalSoa", () -> AosToSoa.runGlobals(mod));
        }
        if (localizeEnabled) {
            step("localizeGlobals", () -> {
                localizeGlobals();
                return false;
            });
        }
        for (Func f : mod.funcs) {
            if (f.external) {
                continue;
            }
            hoistAllocas(f);
            optimize(f);
        }
    }

    /* ------------------------------------------------------------------ */
    /* Globals to SSA                                                      */
    /* ------------------------------------------------------------------ */

    /**
     * Rewrites a scalar global into a frame slot when every access sits inside
     * one function that runs at most once.
     *
     * <p>clang -O0 has no register allocator worth the name, so a global
     * counter costs a load and a store around every update; worse, an
     * accumulator kept in a global is a store the vectoriser cannot see, which
     * blocks SIMD on an otherwise perfect reduction. Once the value lives in an
     * alloca, mem2reg turns it into a phi and both problems disappear. The
     * rewrite is only sound when the owning function is entered once, because a
     * second call must observe the value the first call left behind.</p>
     */
    private void localizeGlobals() {
        Map<String, Integer> calls = new HashMap<>();
        for (Func f : mod.funcs) {
            if (f.external) {
                continue;
            }
            for (Block b : f.blocks) {
                for (Instr i : b.ins) {
                    if (i.op == Op.CALL && i.pred != null) {
                        calls.merge(i.pred, 1, Integer::sum);
                    }
                }
            }
        }
        for (Ir.Global g : new ArrayList<>(mod.globals)) {
            if (g.ty == null || !g.ty.isInt()) {
                continue;
            }
            Func owner = null;
            boolean ok = true;
            List<Instr> loads = new ArrayList<>();
            List<Instr> stores = new ArrayList<>();
            for (Func f : mod.funcs) {
                if (f.external || !ok) {
                    continue;
                }
                for (Block b : f.blocks) {
                    for (Instr i : b.ins) {
                        for (int k = 0; k < i.args.size() && ok; k++) {
                            Value v = i.args.get(k);
                            if (!(v instanceof Symbol) || !((Symbol) v).text.equals(g.symbol)) {
                                continue;
                            }
                            boolean direct = (i.op == Op.LOAD && k == 0) || (i.op == Op.STORE && k == 1);
                            if (!direct || (owner != null && owner != f)) {
                                ok = false;
                                break;
                            }
                            owner = f;
                            if (i.op == Op.LOAD) {
                                loads.add(i);
                            } else {
                                stores.add(i);
                            }
                        }
                        if (!ok) {
                            break;
                        }
                    }
                    if (!ok) {
                        break;
                    }
                }
            }
            if (!ok || owner == null || loads.isEmpty()) {
                continue;
            }
            if (!"@main0".equals(owner.symbol) || calls.getOrDefault("@main0", 0) > 0) {
                continue;
            }
            Instr slot = new Instr(Op.ALLOCA);
            slot.ty = Ty.PTR;
            slot.aux = g.ty;
            Block entry = owner.entry();
            slot.bb = entry;
            entry.ins.add(0, slot);
            Instr zero = new Instr(Op.STORE);
            zero.bb = entry;
            zero.args.add(Const.i32(0));
            zero.args.add(slot);
            entry.ins.add(1, zero);
            for (Instr i : loads) {
                i.setArg(0, slot);
            }
            for (Instr i : stores) {
                i.setArg(1, slot);
            }
            mod.globals.remove(g);
        }
    }

    private Vectorize vec;

    private void optimize(Func f) {
        uniqFn = f;
        unrolled.clear();
        fixedRanges.clear();
        step("tre", () -> LoopOpt.tailRecElim(f));
        if (System.getenv("SPL_NO_SOA") == null) {
            step("aosToSoa", () -> AosToSoa.run(mod, f));
        }
        vec = vectorEnabled ? new Vectorize(f, labelSeed++) : null;
        for (int round = 0; round < 8; round++) {
            boolean changed = false;
            changed |= step("promote", () -> promote(f));
            changed |= step("simplifyCfg", () -> simplifyCfg(f));
            changed |= step("dce", () -> dce(f));
            changed |= step("gvn", () -> gvn(f));
            changed |= step("scalarOpt", () -> scalarOpt(f));
            changed |= step("fold", () -> foldAll(f));
            if (round < 3 && ifConvEnabled) {
                changed |= step("factorSrem", () -> factorCommonSrem(f));
                for (int ic = 0; ic < 4; ic++) {
                    if (!step("ifConvert", () -> ifConvert(f))) {
                        break;
                    }
                    changed = true;
                    step("simplifyCfg", () -> simplifyCfg(f));
                }
            }
            changed |= step("licm", () -> licm(f));
            changed |= step("simplifyCfg", () -> simplifyCfg(f));
            changed |= step("licm", () -> licm(f));
            changed |= step("gvn", () -> gvn(f));
            changed |= step("dce", () -> dce(f));
            if (round < 2 && System.getenv("SPL_NO_IC") == null) {
                if (step("interchange", () -> LoopOpt.interchangeReduction(f))) {
                    changed = true;
                    step("simplifyCfg", () -> simplifyCfg(f));
                    step("licm", () -> licm(f));
                    step("gvn", () -> gvn(f));
                }
            }
            if (divEnabled) {
                // Hoist loop-invariant `% m` accumulators into `i64` before ivsr/vectorize
                // so conditional modular sums (e.g. `if (v > 0) s = (s + v) % m`) can be
                // if-converted and vectorized directly into `<W x i64>` AVX2 reductions.
                if (step("hoistModAcc", () -> hoistModAcc(f))) {
                    changed = true;
                    if (ifConvEnabled) {
                        step("ifConvert", () -> ifConvert(f));
                        step("simplifyCfg", () -> simplifyCfg(f));
                    }
                    step("fold", () -> foldAll(f));
                }
            }
            if (round < 2 && vec != null) {
                if (step("prefixMatch", () -> LoopOpt.vectorizePrefixMatch(f))) {
                    changed = true;
                    step("simplifyCfg", () -> simplifyCfg(f));
                    step("dce", () -> dce(f));
                }
                changed |= step("vectorize", () -> vec.runPaired());
            }
            if (divEnabled && round < 2) {
                // Narrow bounded `% M` remainders into pure `i32` sub+select BEFORE
                // ivsr/vectorize so lag-recurrence loops (e.g. `a[i] = (a[i] + a[i-g]) % M`)
                // expose vectorizable integer arithmetic before unrolling swallows them.
                if (step("narrowMod", () -> narrowModOnly(f))) {
                    changed = true;
                    step("fold", () -> foldAll(f));
                }
            }
            changed |= step("ivsr", () -> System.getenv("SPL_NO_IVSR") == null ? ivsr(f) : false);
            if (round < 2 && vec != null) {
                changed |= step("vectorize", () -> vec.run());
            }
            changed |= step("modIv", () -> modIv(f));
            if (divEnabled) {
                changed |= step("hoistModAcc", () -> hoistModAcc(f));
            }
            if (divEnabled && round == 0 && earlyDiv) {
                // Rewrite constant division while the loop still holds one copy of
                // the body: a recurrence like x = (17*x + k) % m only proves its
                // dividend non-negative there, and that proof is what selects the
                // unsigned magic sequence. Unrolling first would bury the srem
                // inside eight copies of its own magic.
                changed |= step("strengthDiv", () -> strengthDiv(f));
            }
            // Strip unused walking pointer PHIs from non-vectorised loops BEFORE
            // unrolling so unrolled scalar loops and their remainders use clean
            // indexed addressing instead of carrying 64-bit pointer PHIs across
            // the unroll-to-remainder merge.
            if (step("unwalk", () -> unwalkPointers(f))) {
                changed = true;
                dce(f);
            }
            changed |= step("unroll", () -> unroll(f));
            changed |= step("simplifyCfg", () -> simplifyCfg(f));
            changed |= step("fold", () -> foldAll(f));
            changed |= step("scalarOpt", () -> scalarOpt(f));
            changed |= step("divMod", () -> divMod(f));
            if (divEnabled) {
                changed |= step("strengthDiv", () -> strengthDiv(f));
            }
            changed |= step("gvn", () -> gvn(f));
            changed |= step("dce", () -> dce(f));
            changed |= step("simplifyCfg", () -> simplifyCfg(f));
            changed |= step("fold", () -> foldAll(f));
            changed |= step("dce", () -> dce(f));
            if (!changed) {
                break;
            }
        }
        // Once the loop structure has settled, scalar loops go back to index
        // addressing: at -O0 a walking pointer is an extra stack slot that every
        // iteration loads and stores. Loops the vectoriser took are left alone.
        if (step("unwalk", () -> unwalkPointers(f))) {
            dce(f);
            simplifyCfg(f);
        }
        // Fold trivial pure latch blocks (e.g. `while (a[i] < pivot) i++`) into
        // single-block self-loops, rotate remaining two-block innermost loops,
        // clean empty bridge blocks, and coalesce sibling walking pointer PHIs.
        if (System.getenv("SPL_NO_ROTATE") == null) {
            boolean cfgTouched = step("foldLatch", () -> LoopOpt.foldPureLatches(f));
            cfgTouched |= step("rotate", () -> LoopOpt.rotateLoops(f));
            boolean scTouched = step("rotateSc", () -> LoopOpt.rotateShortCircuitLoops(f));
            cfgTouched |= scTouched;
            if (cfgTouched) {
                if (scTouched) {
                    gvn(f);
                    unwalkPointers(f);
                }
                foldAll(f);
                dce(f);
                simplifyCfg(f);
            }
            if (step("coalescePtrs", () -> LoopOpt.coalesceWalkingPtrs(f))) {
                foldAll(f);
                dce(f);
                simplifyCfg(f);
            }
        }
        sinkCrossBlockGeps(f);
        orderBlocks(f);
    }

    /**
     * Sinks simple indexed array GEPs ({@code gep [N x T], ptr base, 0, idx})
     * used by loads/stores in other blocks directly before each memory access.
     * Under Clang {@code -O0} FastISel, a same-block GEP folds into the x86-64
     * {@code (%base, %idx, 4)} addressing mode for free, whereas a cross-block
     * GEP forces an 8-byte pointer stack spill and reload on every execution.
     */
    private static void sinkCrossBlockGeps(Func f) {
        Map<Instr, List<Instr>> usesMap = new IdentityHashMap<>();
        for (Block b : f.blocks) {
            for (Instr ins : b.ins) {
                for (Value a : ins.args) {
                    if (a instanceof Instr) {
                        usesMap.computeIfAbsent((Instr) a, k -> new ArrayList<>()).add(ins);
                    }
                }
            }
        }
        List<Instr> candidates = new ArrayList<>();
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                if (i.op != Op.GEP || i.args.size() != 3 || i.aux == null
                        || i.aux.kind != Ir.TK.ARRAY || i.aux.elem != Ty.I32
                        || i.constArg(1) == null || i.constArg(1).i32() != 0) {
                    continue;
                }
                Value base = i.arg(0);
                boolean cheapBase = base instanceof Symbol
                        || (base instanceof Instr && ((Instr) base).op == Op.ALLOCA);
                if (!cheapBase) {
                    continue;
                }
                List<Instr> ulist = usesMap.get(i);
                if (ulist == null || ulist.isEmpty()) {
                    continue;
                }
                boolean hasCrossMem = false;
                boolean allMem = true;
                for (Instr u : ulist) {
                    boolean isMem = (u.op == Op.LOAD && u.arg(0) == i)
                            || (u.op == Op.STORE && u.arg(1) == i);
                    if (!isMem) {
                        allMem = false;
                        break;
                    }
                    if (u.bb != b) {
                        hasCrossMem = true;
                    }
                }
                if (allMem && hasCrossMem) {
                    candidates.add(i);
                }
            }
        }
        for (Instr g : candidates) {
            List<Instr> ulist = usesMap.get(g);
            boolean keptInOrigin = false;
            for (Instr u : ulist) {
                if (u.bb == g.bb) {
                    keptInOrigin = true;
                    continue;
                }
                Instr clone = new Instr(Op.GEP);
                clone.ty = Ty.PTR;
                clone.pred = g.pred;
                clone.aux = g.aux;
                clone.bb = u.bb;
                clone.args.addAll(g.args);
                u.bb.insertBefore(u, clone);
                if (u.op == Op.LOAD) {
                    u.setArg(0, clone);
                } else {
                    u.setArg(1, clone);
                }
            }
            if (!keptInOrigin) {
                g.bb.ins.remove(g);
            }
        }
    }

    /**
     * Loop-aware Reverse Post-Order block layout. Keeps {@code entry} first and
     * places loop bodies and true-branch targets directly after their predecessors
     * so Clang {@code -O0} emits fallthroughs instead of backward jumps.
     */
    private static void orderBlocks(Func f) {
        if (f.blocks.size() <= 2) {
            return;
        }
        Dom dom = new Dom(f);
        Map<Block, Dom.Loop> innerLoop = new IdentityHashMap<>();
        for (Dom.Loop loop : dom.loops()) {
            for (Block b : loop.body) {
                Dom.Loop cur = innerLoop.get(b);
                if (cur == null || loop.body.size() < cur.body.size()) {
                    innerLoop.put(b, loop);
                }
            }
        }
        Set<Block> visited = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        List<Block> post = new ArrayList<>(f.blocks.size());
        dfsOrder(f.entry(), innerLoop, visited, post);
        if (post.size() != f.blocks.size()) {
            return;
        }
        java.util.Collections.reverse(post);
        if (post.get(0) != f.entry()) {
            return;
        }
        f.blocks.clear();
        f.blocks.addAll(post);
    }

    private static void dfsOrder(Block b, Map<Block, Dom.Loop> innerLoop,
                                 Set<Block> visited, List<Block> post) {
        if (!visited.add(b)) {
            return;
        }
        Instr t = b.term();
        if (t != null && !t.blocks.isEmpty()) {
            if (t.blocks.size() == 2) {
                Block s0 = t.blocks.get(0);
                Block s1 = t.blocks.get(1);
                Dom.Loop cur = innerLoop.get(b);
                boolean in0 = cur != null && cur.body.contains(s0);
                boolean in1 = cur != null && cur.body.contains(s1);
                // In post-order DFS, the child visited LAST appears FIRST in RPO
                // (immediately falling through after `b`). Prefer staying in the
                // current loop, and otherwise prefer the true branch `s0`.
                if (in0 != in1) {
                    Block outside = in0 ? s1 : s0;
                    Block inside = in0 ? s0 : s1;
                    dfsOrder(outside, innerLoop, visited, post);
                    dfsOrder(inside, innerLoop, visited, post);
                } else {
                    dfsOrder(s1, innerLoop, visited, post);
                    dfsOrder(s0, innerLoop, visited, post);
                }
            } else {
                for (int k = t.blocks.size() - 1; k >= 0; k--) {
                    dfsOrder(t.blocks.get(k), innerLoop, visited, post);
                }
            }
        }
        post.add(b);
    }

    /* ------------------------------------------------------------------ */
    /* Frame slots                                                         */
    /* ------------------------------------------------------------------ */

    /** All stack slots live in the entry block so loops cannot grow the frame. */
    static void hoistAllocas(Func f) {
        List<Instr> slots = new ArrayList<>();
        for (Block b : f.blocks) {
            for (int k = 0; k < b.ins.size(); ) {
                Instr i = b.ins.get(k);
                if (i.op == Op.ALLOCA) {
                    b.ins.remove(k);
                    slots.add(i);
                } else {
                    k++;
                }
            }
        }
        Block entry = f.entry();
        for (int k = slots.size() - 1; k >= 0; k--) {
            Instr i = slots.get(k);
            i.bb = entry;
            entry.ins.add(0, i);
        }
    }

    /* ------------------------------------------------------------------ */
    /* mem2reg                                                             */
    /* ------------------------------------------------------------------ */

    /** Complete unrolling can leave a small table with only constant element
     * accesses. Reuse mem2reg after proving that no element address escapes. */
    private static void splitConstantSlots(Func f, Instr array, List<Instr> candidates) {
        Map<Instr, Integer> indices = new LinkedHashMap<>();
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                if (!i.args.contains(array)) {
                    continue;
                }
                if (i.op != Op.GEP || i.args.size() != 3 || i.arg(0) != array
                        || !array.aux.equals(i.aux) || i.constArg(1) == null || i.constArg(1).i32() != 0
                        || i.constArg(2) == null) {
                    return;
                }
                int index = i.constArg(2).i32();
                if (index < 0 || index >= array.aux.len) {
                    return;
                }
                indices.put(i, index);
            }
        }
        if (indices.isEmpty()) {
            return;
        }
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                for (Value v : i.args) {
                    if (indices.containsKey(v) && !(i.op == Op.LOAD && i.ty == Ty.I32)
                            && !(i.op == Op.STORE && i.arg(1) == v && i.arg(0).ty == Ty.I32)) {
                        return;
                    }
                }
            }
        }
        Instr[] slots = new Instr[array.aux.len];
        for (var access : indices.entrySet()) {
            int index = access.getValue();
            if (slots[index] == null) {
                Instr slot = Instr.of(Op.ALLOCA, Ty.PTR);
                slot.aux = Ty.I32;
                f.entry().insertFirst(slot);
                slots[index] = slot;
                candidates.add(slot);
            }
            Instr gep = access.getKey();
            Dom.replaceAllUses(f, gep, slots[index]);
            gep.bb.ins.remove(gep);
        }
        f.entry().ins.remove(array);
    }

    boolean promote(Func f) {
        List<Instr> candidates = new ArrayList<>();
        for (Instr i : new ArrayList<>(f.entry().ins)) {
            if (i.op == Op.ALLOCA && i.aux.isInt()) {
                candidates.add(i);
            } else if (i.op == Op.ALLOCA && i.aux.kind == Ir.TK.ARRAY
                    && i.aux.elem == Ty.I32 && i.aux.len <= 32) {
                splitConstantSlots(f, i, candidates);
            }
        }
        if (candidates.isEmpty()) {
            return false;
        }
        Set<Value> escaping = new HashSet<>();
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                for (Value v : i.args) {
                    if (!(v instanceof Instr) || !candidates.contains(v)) {
                        continue;
                    }
                    boolean ok = (i.op == Op.LOAD && i.arg(0) == v)
                            || (i.op == Op.STORE && i.arg(1) == v);
                    if (!ok) {
                        escaping.add(v);
                    }
                }
            }
        }
        candidates.removeAll(escaping);
        if (System.getenv("SPL_DEBUG") != null) {
            System.err.println("[promote] candidates=" + candidates.size()
                    + " escaping=" + escaping.size());
        }
        if (candidates.isEmpty()) {
            return false;
        }

        Dom dom = new Dom(f);
        Map<Instr, Instr> phiSlot = new IdentityHashMap<>();
        Map<Instr, Set<Block>> defSites = new IdentityHashMap<>();
        for (Instr slot : candidates) {
            Set<Block> defs = new HashSet<>();
            for (Block b : f.blocks) {
                for (Instr i : b.ins) {
                    if (i.op == Op.STORE && i.arg(1) == slot) {
                        defs.add(b);
                    }
                }
            }
            defSites.put(slot, defs);
            Set<Block> placed = new HashSet<>();
            Deque<Block> work = new ArrayDeque<>(defs);
            while (!work.isEmpty()) {
                Block b = work.poll();
                for (Block d : dom.frontier.get(b)) {
                    if (!placed.add(d)) {
                        continue;
                    }
                    Instr phi = new Instr(Op.PHI);
                    phi.ty = slot.aux;
                    for (Block p : dom.preds.get(d)) {
                        phi.args.add(Const.i32(0));
                        phi.blocks.add(p);
                    }
                    phi.bb = d;
                    d.ins.add(phiCount(d), phi);
                    phiSlot.put(phi, slot);
                    if (!defs.contains(d)) {
                        work.add(d);
                    }
                }
            }
        }

        Map<Instr, Deque<Value>> stacks = new IdentityHashMap<>();
        for (Instr slot : candidates) {
            stacks.put(slot, new ArrayDeque<>());
        }
        List<Instr> dead = new ArrayList<>();
        rename(f, f.entry(), dom, phiSlot, stacks, dead);
        if (System.getenv("SPL_DEBUG") != null) {
            System.err.println("[promote] phis=" + phiSlot.size() + " dead=" + dead.size()
                    + " children=" + dom.children.get(f.entry()).size());
        }

        for (Instr i : dead) {
            if (i.bb != null) {
                i.bb.ins.remove(i);
            }
        }
        for (Instr slot : candidates) {
            slot.bb.ins.remove(slot);
        }
        return true;
    }

    private static int phiCount(Block b) {
        int n = 0;
        while (n < b.ins.size() && b.ins.get(n).op == Op.PHI) {
            n++;
        }
        return n;
    }

    private void rename(Func f, Block b, Dom dom, Map<Instr, Instr> phiSlot,
                        Map<Instr, Deque<Value>> stacks, List<Instr> dead) {
        Map<Instr, Integer> pushed = new IdentityHashMap<>();
        for (Instr i : new ArrayList<>(b.ins)) {
            if (i.op == Op.PHI && phiSlot.containsKey(i)) {
                Instr slot = phiSlot.get(i);
                stacks.get(slot).push(i);
                pushed.merge(slot, 1, Integer::sum);
            }
        }
        for (Instr i : new ArrayList<>(b.ins)) {
            if (i.op == Op.LOAD && stacks.containsKey(i.arg(0))) {
                Instr slot = (Instr) i.arg(0);
                if (slot.aux != i.ty) {
                    continue;
                }
                Deque<Value> s = stacks.get(slot);
                Value current = s.isEmpty() ? Const.i32(0) : s.peek();
                if (current.ty != i.ty) {
                    continue;
                }
                Dom.replaceAllUses(f, i, current);
                dead.add(i);
            } else if (i.op == Op.STORE && stacks.containsKey(i.arg(1))) {
                Instr slot = (Instr) i.arg(1);
                Value value = i.arg(0);
                if (value.ty != slot.aux) {
                    continue;
                }
                stacks.get(slot).push(value);
                pushed.merge(slot, 1, Integer::sum);
                dead.add(i);
            }
        }
        Instr term = b.term();
        for (Block s : term.blocks) {
            for (Instr phi : s.ins) {
                if (phi.op != Op.PHI) {
                    break;
                }
                Instr slot = phiSlot.get(phi);
                if (slot == null) {
                    continue;
                }
                int at = phi.blocks.indexOf(b);
                if (at < 0) {
                    continue;
                }
                Deque<Value> st = stacks.get(slot);
                Value v = st.isEmpty() ? Const.i32(0) : st.peek();
                phi.args.set(at, v);
            }
        }
        for (Block child : dom.children.get(b)) {
            rename(f, child, dom, phiSlot, stacks, dead);
        }
        for (Map.Entry<Instr, Integer> e : pushed.entrySet()) {
            Deque<Value> st = stacks.get(e.getKey());
            for (int k = 0; k < e.getValue(); k++) {
                st.pop();
            }
        }
    }

    /* ------------------------------------------------------------------ */
    /* Constant folding and algebraic simplification                       */
    /* ------------------------------------------------------------------ */

    boolean foldAll(Func f) {
        boolean any = normalizeCondAddSelect(f);
        for (Block b : f.blocks) {
            for (int k = 0; k < b.ins.size(); ) {
                Instr i = b.ins.get(k);
                Value replacement = fold(i);
                if (replacement == null) {
                    k++;
                    continue;
                }
                Dom.replaceAllUses(f, i, replacement);
                b.ins.remove(k);
                any = true;
            }
        }
        return any;
    }

    /**
     * Rewrites conditional accumulation {@code select c, (add a, x), a} (and its
     * symmetric permutations) into {@code add a, (select c, x, 0)}, and pushes
     * {@code select c, (sext i32 y to i64), 0} inside {@code sext} as
     * {@code sext i32 (select c, y, 0) to i64}. This exposes standard additive
     * reductions to SIMD vectorization and shortens scalar dependency chains.
     */
    private static boolean normalizeCondAddSelect(Func f) {
        Map<Instr, Integer> uses = new IdentityHashMap<>();
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                for (Value a : i.args) {
                    if (a instanceof Instr) {
                        uses.merge((Instr) a, 1, Integer::sum);
                    }
                }
            }
        }
        boolean any = false;
        for (Block b : f.blocks) {
            for (int k = 0; k < b.ins.size(); k++) {
                Instr i = b.ins.get(k);
                if (i.op != Op.SELECT || (i.ty != Ty.I32 && i.ty != Ty.I64)) {
                    continue;
                }
                Value cond = i.arg(0);
                Value tVal = i.arg(1);
                Value fVal = i.arg(2);
                Instr addIn = null;
                Value base = null;
                boolean addOnTrue = false;
                if (tVal instanceof Instr && ((Instr) tVal).op == Op.ADD && ((Instr) tVal).bb == b
                        && uses.getOrDefault((Instr) tVal, 0) == 1) {
                    Instr cand = (Instr) tVal;
                    if (cand.arg(0) == fVal || cand.arg(1) == fVal) {
                        addIn = cand;
                        base = fVal;
                        addOnTrue = true;
                    }
                } else if (fVal instanceof Instr && ((Instr) fVal).op == Op.ADD && ((Instr) fVal).bb == b
                        && uses.getOrDefault((Instr) fVal, 0) == 1) {
                    Instr cand = (Instr) fVal;
                    if (cand.arg(0) == tVal || cand.arg(1) == tVal) {
                        addIn = cand;
                        base = tVal;
                        addOnTrue = false;
                    }
                }
                if (addIn == null) {
                    continue;
                }
                Value delta = addIn.arg(0) == base ? addIn.arg(1) : addIn.arg(0);
                Value addend;
                Instr deadSext = null;
                if (i.ty == Ty.I64 && delta instanceof Instr && ((Instr) delta).op == Op.SEXT
                        && ((Instr) delta).bb == b && ((Instr) delta).arg(0).ty == Ty.I32
                        && uses.getOrDefault((Instr) delta, 0) == 1) {
                    deadSext = (Instr) delta;
                    Value y32 = deadSext.arg(0);
                    Instr sel32 = addOnTrue
                            ? Instr.of(Op.SELECT, Ty.I32, cond, y32, Const.i32(0))
                            : Instr.of(Op.SELECT, Ty.I32, cond, Const.i32(0), y32);
                    sel32.bb = b;
                    Instr ext = Instr.of(Op.SEXT, Ty.I64, sel32);
                    ext.bb = b;
                    b.ins.add(k++, sel32);
                    b.ins.add(k++, ext);
                    addend = ext;
                } else {
                    Const zero = i.ty == Ty.I64 ? Const.i64(0) : Const.i32(0);
                    Instr sel = addOnTrue
                            ? Instr.of(Op.SELECT, i.ty, cond, delta, zero)
                            : Instr.of(Op.SELECT, i.ty, cond, zero, delta);
                    sel.bb = b;
                    b.ins.add(k++, sel);
                    addend = sel;
                }
                Instr sum = Instr.of(Op.ADD, i.ty, base, addend);
                sum.bb = b;
                b.ins.add(k++, sum);
                Dom.replaceAllUses(f, i, sum);
                b.ins.remove(i);
                b.ins.remove(addIn);
                if (deadSext != null) {
                    b.ins.remove(deadSext);
                }
                // Restart scan of this block safely after removals.
                k = -1;
                any = true;
            }
        }
        return any;
    }

    private Value fold(Instr i) {
        switch (i.op) {
            case ADD: case SUB: case MUL: case SDIV: case SREM:
            case UDIV: case UREM: case AND: case OR: case XOR:
            case SHL: case LSHR: case ASHR: {
                if (i.ty != Ty.I32) {
                    return null;
                }
                Const a = i.constArg(0);
                Const b = i.constArg(1);
                if (a != null && b != null) {
                    Integer v = eval(i.op, a.i32(), b.i32());
                    return v == null ? null : Const.i32(v);
                }
                Value x = i.arg(0);
                Value y = i.arg(1);
                boolean aZero = a != null && a.i32() == 0;
                boolean bZero = b != null && b.i32() == 0;
                boolean aOne = a != null && a.i32() == 1;
                boolean bOne = b != null && b.i32() == 1;
                switch (i.op) {
                    case ADD:
                        if (bZero) {
                            return x;
                        }
                        if (aZero) {
                            return y;
                        }
                        // Canonicalize constant addend to RHS: `c + v -> v + c`.
                        if (a != null && b == null) {
                            i.setArg(0, y);
                            i.setArg(1, x);
                            return null;
                        }
                        // Collapse same-block constant add chains: (v + c1) + c2 -> v + (c1 + c2).
                        if (b != null && x instanceof Instr && ((Instr) x).op == Op.ADD
                                && ((Instr) x).bb == i.bb && ((Instr) x).args.size() == 2) {
                            Instr ix = (Instr) x;
                            Const c1 = ix.constArg(1);
                            if (c1 != null && c1.ty == Ty.I32) {
                                int sum = c1.i32() + b.i32();
                                if (sum == 0) {
                                    return ix.arg(0);
                                }
                                i.setArg(0, ix.arg(0));
                                i.setArg(1, Const.i32(sum));
                                return null;
                            }
                        }
                        return null;
                    case SUB:
                        if (bZero) {
                            return x;
                        }
                        if (x == y) {
                            return Const.i32(0);
                        }
                        if (b != null && x instanceof Instr && ((Instr) x).op == Op.SUB
                                && ((Instr) x).bb == i.bb && ((Instr) x).args.size() == 2) {
                            Instr ix = (Instr) x;
                            Const c1 = ix.constArg(1);
                            if (c1 != null && c1.ty == Ty.I32) {
                                int sum = c1.i32() + b.i32();
                                if (sum == 0) {
                                    return ix.arg(0);
                                }
                                i.setArg(0, ix.arg(0));
                                i.setArg(1, Const.i32(sum));
                                return null;
                            }
                        }
                        return null;
                    case MUL:
                        if (bOne) {
                            return x;
                        }
                        if (aOne) {
                            return y;
                        }
                        return (aZero || bZero) ? Const.i32(0) : null;
                    case SDIV:
                        if (bOne) {
                            return x;
                        }
                        return aZero ? Const.i32(0) : null;
                    case SREM:
                        if (bOne || b != null && b.i32() == -1) {
                            return Const.i32(0);
                        }
                        return aZero ? Const.i32(0) : null;
                    case AND:
                        if (x == y) {
                            return x;
                        }
                        return aZero || bZero ? Const.i32(0) : null;
                    case OR:
                        if (x == y) {
                            return x;
                        }
                        return bZero ? x : aZero ? y : null;
                    case XOR:
                        if (x == y) {
                            return Const.i32(0);
                        }
                        return bZero ? x : aZero ? y : null;
                    case SHL: case LSHR: case ASHR:
                        return bZero ? x : null;
                    default:
                        return null;
                }
            }
            case ICMP: {
                if (i.arg(0).ty != Ty.I32) {
                    return null;
                }
                Const a = i.constArg(0);
                Const b = i.constArg(1);
                if (a != null && b != null) {
                    Boolean v = compare(i.pred, a.i32(), b.i32());
                    return v == null ? null : Const.bool(v);
                }
                Value x = i.arg(0);
                Value y = i.arg(1);
                if (x == y) {
                    switch (i.pred) {
                        case "eq": case "sle": case "sge": case "ule": case "uge":
                            return Const.bool(true);
                        default:
                            return Const.bool(false);
                    }
                }
                if ("ne".equals(i.pred) && y instanceof Const && ((Const) y).i32() == 0
                        && x instanceof Instr && ((Instr) x).op == Op.ZEXT
                        && ((Instr) x).arg(0).ty == Ty.I1) {
                    return ((Instr) x).arg(0);
                }
                // Canonicalize comparisons so constants sit on RHS (`5 > j -> j < 5`,
                // `0 < v -> v > 0`) and loop-counter expressions sit on LHS (`n > i + 1 -> i + 1 < n`).
                if (a != null && b == null) {
                    String fp = flipPred(i.pred);
                    if (fp != null) {
                        i.pred = fp;
                        i.setArg(0, y);
                        i.setArg(1, x);
                        return null;
                    }
                }
                if (("sgt".equals(i.pred) || "sge".equals(i.pred)) && b == null && isCounterExpr(y) && !isCounterExpr(x)) {
                    i.pred = "sgt".equals(i.pred) ? "slt" : "sle";
                    i.setArg(0, y);
                    i.setArg(1, x);
                    return null;
                }
                return null;
            }
            case SELECT: {
                Const c = i.constArg(0);
                Value x = i.arg(1);
                Value y = i.arg(2);
                if (x == y) {
                    return x;
                }
                if (c != null) {
                    return c.bool() ? x : y;
                }
                // A branchless && or || arrives as a select between an i1 value
                // and a constant. Rewrite it in place to the bitwise operator:
                // clang -O0 lowers a select on i1 with moves and a test, while
                // and/or is one instruction.
                if (i.ty == Ty.I1 && x.ty == Ty.I1 && y.ty == Ty.I1) {
                    Const cx = x instanceof Const ? (Const) x : null;
                    Const cy = y instanceof Const ? (Const) y : null;
                    boolean yFalse = cy != null && !cy.bool();
                    boolean xTrue = cx != null && cx.bool();
                    // The opposite constant positions would require !condition.
                    if (yFalse) {
                        i.op = Op.AND;
                        i.args.remove(2);
                        return null;
                    }
                    if (xTrue) {
                        i.op = Op.OR;
                        i.setArg(1, y);
                        i.args.remove(2);
                        return null;
                    }
                }
                return null;
            }
            case ZEXT: {
                Const c = i.constArg(0);
                if (c != null && i.ty == Ty.I32) {
                    return Const.i32((int) c.raw);
                }
                return null;
            }
            case TRUNC: {
                Const c = i.constArg(0);
                if (c != null && i.ty == Ty.I32) {
                    return Const.i32((int) c.raw);
                }
                return null;
            }
            case GEP: {
                // Collapse same-block constant array-element GEP chains:
                // gep(gep(p, 0, c1), 0, c2) -> gep(p, 0, c1 + c2).
                // Eliminates intermediate pointer adds in unrolled loops and folds
                // offsets directly into x86-64 addressing displacements.
                if (i.aux != null && i.aux.kind == Ir.TK.ARRAY && i.args.size() == 3
                        && i.constArg(1) != null && i.constArg(1).i32() == 0
                        && i.constArg(2) != null && i.arg(0) instanceof Instr) {
                    Instr inner = (Instr) i.arg(0);
                    if (inner.op == Op.GEP && inner.bb == i.bb && inner.args.size() == 3
                            && i.aux.equals(inner.aux)
                            && inner.constArg(1) != null && inner.constArg(1).i32() == 0
                            && inner.constArg(2) != null) {
                        long off = (long) inner.constArg(2).i32() + (long) i.constArg(2).i32();
                        if (off >= Integer.MIN_VALUE && off <= Integer.MAX_VALUE) {
                            i.setArg(0, inner.arg(0));
                            i.setArg(2, Const.i32((int) off));
                            return null;
                        }
                    }
                }
                // Zero-offset struct field-0 GEP is a no-op under opaque ptr.
                // (Keep array [0, 0] GEPs intact for Vectorize / unwalkPointers metadata.)
                if (i.aux != null && i.aux.kind == Ir.TK.STRUCT && i.args.size() >= 2) {
                    boolean allZero = true;
                    for (int k = 1; k < i.args.size(); k++) {
                        Const c = i.constArg(k);
                        if (c == null || c.raw != 0) {
                            allZero = false;
                            break;
                        }
                    }
                    if (allZero) {
                        return i.arg(0);
                    }
                }
                return null;
            }
            case PHI: {
                // Braun-style trivial phi elimination: phi(x, ..., x, self) -> x.
                Value uniqueVal = null;
                for (Value v : i.args) {
                    if (v == i) {
                        continue;
                    }
                    if (uniqueVal == null) {
                        uniqueVal = v;
                    } else if (uniqueVal != v) {
                        return null;
                    }
                }
                return uniqueVal;
            }
            default:
                return null;
        }
    }

    private static Boolean compare(String pred, int a, int b) {
        switch (pred) {
            case "eq": return a == b;
            case "ne": return a != b;
            case "slt": return a < b;
            case "sle": return a <= b;
            case "sgt": return a > b;
            case "sge": return a >= b;
            case "ult": return Integer.compareUnsigned(a, b) < 0;
            case "ule": return Integer.compareUnsigned(a, b) <= 0;
            case "ugt": return Integer.compareUnsigned(a, b) > 0;
            case "uge": return Integer.compareUnsigned(a, b) >= 0;
            default: return null;
        }
    }

    private static Integer eval(Op op, int a, int b) {
        switch (op) {
            case ADD: return a + b;
            case SUB: return a - b;
            case MUL: return a * b;
            case SDIV: return b == 0 ? null : a / b;
            case SREM: return b == 0 ? null : a % b;
            case UDIV: return b == 0 ? null : Integer.divideUnsigned(a, b);
            case UREM: return b == 0 ? null : Integer.remainderUnsigned(a, b);
            case AND: return a & b;
            case OR: return a | b;
            case XOR: return a ^ b;
            case SHL: return a << (b & 31);
            case LSHR: return a >>> (b & 31);
            case ASHR: return a >> (b & 31);
            default: return null;
        }
    }

    /* ------------------------------------------------------------------ */
    /* Block-local value numbering                                         */
    /* ------------------------------------------------------------------ */

    boolean scalarOpt(Func f) {
        analyzeRanges(f);
        return ScalarOpt.run(f, this::range);
    }

    boolean gvn(Func f) {
        return Gvn.run(f);
    }

    /* ------------------------------------------------------------------ */
    /* Quotient / remainder fusion                                         */
    /* ------------------------------------------------------------------ */

    /**
     * Rewrites {@code srem x, y} into {@code x - (x sdiv y) * y} when the block
     * already computes the quotient. Saves one 20+ cycle integer division.
     */
    boolean divMod(Func f) {
        boolean any = false;
        for (Block b : f.blocks) {
            for (int k = 0; k < b.ins.size(); k++) {
                Instr i = b.ins.get(k);
                if (i.op != Op.SREM || i.args.size() != 2 || !i.ty.isInt()) {
                    continue;
                }
                Instr quot = null;
                for (int j = 0; j < k; j++) {
                    Instr c = b.ins.get(j);
                    if (c.op == Op.SDIV && c.ty.equals(i.ty) && c.arg(0) == i.arg(0) && c.arg(1) == i.arg(1)) {
                        quot = c;
                        break;
                    }
                }
                if (quot == null) {
                    continue;
                }
                Instr mul = Instr.of(Op.MUL, i.ty, quot, i.arg(1));
                mul.bb = b;
                Instr sub = Instr.of(Op.SUB, i.ty, i.arg(0), mul);
                sub.bb = b;
                b.ins.add(k, mul);
                b.ins.add(k + 1, sub);
                b.ins.remove(i);
                Dom.replaceAllUses(f, i, sub);
                any = true;
            }
        }
        return any;
    }

    /**
     * Lifts the modulus off a loop-carried accumulator.
     *
     * <p>Signed remainder follows the dividend. Keep the per-iteration
     * remainder if a term can change the sign of the sum. The initial value
     * must already be reduced so a zero-trip exit preserves it.</p>
     */
    private boolean hoistModAcc(Func f) {
        if (noHoist) {
            return false;
        }
        analyzeRanges(f);
        Dom dom = new Dom(f);
        boolean any = false;
        for (Dom.Loop loop : dom.loops()) {
            Block h = loop.header;
            for (Instr p : new ArrayList<>(h.ins)) {
                if (p.op != Op.PHI || p.ty != Ty.I32) {
                    break;
                }
                int inIdx = -1;
                int outIdx = -1;
                boolean single = true;
                for (int k = 0; k < p.args.size(); k++) {
                    if (loop.body.contains(p.blocks.get(k))) {
                        if (inIdx >= 0) {
                            single = false;
                            break;
                        }
                        inIdx = k;
                    } else {
                        outIdx = k;
                    }
                }
                if (!single || inIdx < 0 || outIdx < 0) {
                    continue;
                }
                Value uv = p.arg(inIdx);
                Instr sel = null;
                Instr upd;
                if (uv instanceof Instr && ((Instr) uv).op == Op.SELECT
                        && ((Instr) uv).args.size() == 3) {
                    // if (c) s = (s + t) % m;  ->  s = select(c, srem(s + t, m), s)
                    sel = (Instr) uv;
                    int arm = -1;
                    Value other = null;
                    for (int k = 1; k <= 2; k++) {
                        if (sel.arg(k) instanceof Instr && ((Instr) sel.arg(k)).op == Op.SREM) {
                            arm = k;
                            other = sel.arg(k == 1 ? 2 : 1);
                        }
                    }
                    if (arm < 0 || other != p) {
                        continue;
                    }
                    uv = sel.arg(arm);
                }
                Instr join = null;
                int joinArm = -1;
                if (uv instanceof Instr && ((Instr) uv).op == Op.PHI
                        && ((Instr) uv).args.size() == 2) {
                    // Case A: if (c) { s = (s + t) % m; } -> phi(srem(s + t, m), s)
                    // Case B: if (c) { s = (s + t1) % m; } else { s = (s + t2) % m; }
                    //         -> factor common % m out into select/phi of addends so
                    //         both arms feed one shared srem(s + delta, m).
                    Instr j = (Instr) uv;
                    if (j.arg(0) instanceof Instr && j.arg(1) instanceof Instr
                            && ((Instr) j.arg(0)).op == Op.SREM && ((Instr) j.arg(1)).op == Op.SREM) {
                        Instr r0 = (Instr) j.arg(0);
                        Instr r1 = (Instr) j.arg(1);
                        Const m0 = r0.constArg(1);
                        Const m1 = r1.constArg(1);
                        if (m0 != null && m1 != null && m0.i32() == m1.i32() && m0.i32() > 1) {
                            Value d0 = addendOf(r0.arg(0), p);
                            Value d1 = addendOf(r1.arg(0), p);
                            if (d0 != null && d1 != null) {
                                Instr deltaPhi = new Instr(Op.PHI);
                                deltaPhi.ty = Ty.I32;
                                deltaPhi.bb = j.bb;
                                deltaPhi.args.add(d0);
                                deltaPhi.blocks.add(j.blocks.get(0));
                                deltaPhi.args.add(d1);
                                deltaPhi.blocks.add(j.blocks.get(1));
                                j.bb.ins.add(phiCount(j.bb), deltaPhi);
                                int afterPhis = phiCount(j.bb);
                                Instr sum = Instr.of(Op.ADD, Ty.I32, p, deltaPhi);
                                sum.bb = j.bb;
                                Instr rem = Instr.of(Op.SREM, Ty.I32, sum, m0);
                                rem.bb = j.bb;
                                j.bb.ins.add(afterPhis, sum);
                                j.bb.ins.add(afterPhis + 1, rem);
                                Dom.replaceAllUses(f, j, rem);
                                j.bb.ins.remove(j);
                                return true;
                            }
                        }
                    }
                    int at = -1;
                    for (int k = 0; k < 2; k++) {
                        if (j.arg(k) == p) {
                            at = k;
                        }
                    }
                    if (at < 0) {
                        continue;
                    }
                    Value other = j.arg(1 - at);
                    if (!(other instanceof Instr) || ((Instr) other).op != Op.SREM) {
                        continue;
                    }
                    join = j;
                    joinArm = 1 - at;
                    uv = other;
                }
                if (!(uv instanceof Instr) || ((Instr) uv).op != Op.SREM) {
                    continue;
                }
                upd = (Instr) uv;
                if (upd.ty != Ty.I32 || upd.args.size() != 2) {
                    continue;
                }
                Const m = upd.constArg(1);
                if (m == null || m.ty != Ty.I32 || m.i32() == 0) {
                    continue;
                }
                Value sv = upd.arg(0);
                if (!(sv instanceof Instr)) {
                    continue;
                }
                Instr step = (Instr) sv;
                if (step.ty != Ty.I32 || (step.op != Op.ADD && step.op != Op.SUB)) {
                    continue;
                }
                Value t;
                if (step.arg(0) == p) {
                    t = step.arg(1);
                } else if (step.op == Op.ADD && step.arg(1) == p) {
                    t = step.arg(0);
                } else if (step.op == Op.ADD && step.args.size() == 2) {
                    // Reassociate 2-term add chains `((p + t1) + t2) % m -> (p + (t1 + t2)) % m`
                    // when both terms are provably non-negative and their sum cannot overflow i32.
                    Instr inner = null;
                    Value t2 = null;
                    if (step.arg(0) instanceof Instr && ((Instr) step.arg(0)).op == Op.ADD
                            && ((Instr) step.arg(0)).bb == step.bb) {
                        inner = (Instr) step.arg(0);
                        t2 = step.arg(1);
                    } else if (step.arg(1) instanceof Instr && ((Instr) step.arg(1)).op == Op.ADD
                            && ((Instr) step.arg(1)).bb == step.bb) {
                        inner = (Instr) step.arg(1);
                        t2 = step.arg(0);
                    }
                    if (inner == null || inner.args.size() != 2 || !onlyUsedBy(loop, inner, step)) {
                        continue;
                    }
                    Value t1 = inner.arg(0) == p ? inner.arg(1)
                            : (inner.arg(1) == p ? inner.arg(0) : null);
                    if (t1 == null || t1.ty != Ty.I32 || t2.ty != Ty.I32) {
                        continue;
                    }
                    long[] r1 = range(t1);
                    long[] r2 = range(t2);
                    if (r1 == null || r2 == null || r1[0] < 0 || r2[0] < 0
                            || r1[1] + r2[1] > Integer.MAX_VALUE) {
                        continue;
                    }
                    Instr comb = Instr.of(Op.ADD, Ty.I32, t1, t2);
                    comb.bb = step.bb;
                    step.bb.insertBefore(step, comb);
                    step.setArg(0, p);
                    step.setArg(1, comb);
                    step.bb.ins.remove(inner);
                    rangeMemo.clear();
                    t = comb;
                } else {
                    continue;
                }
                if (t == null || t.ty != Ty.I32) {
                    continue;
                }
                if (System.getenv("SPL_DEBUG") != null) {
                    System.err.println("[hoist] cand " + p + " sel=" + (sel != null)
                            + " join=" + (join != null) + " t=" + t + " tr="
                            + java.util.Arrays.toString(range(t)) + " ir="
                            + java.util.Arrays.toString(range(p.arg(outIdx))) + " init=" + p.arg(outIdx));
                }
                // The chain sums in i32, so it wraps once |partial sum| reaches
                // 2^31 and the exact sum would then differ. Both the entry value
                // and one term have to be provably small enough for that never to
                // happen; a remainder is bounded by |m|, so it stays small.
                long am = Math.abs((long) m.i32());
                if (am < 2) {
                    continue;
                }
                long[] tR = range(t);
                long[] iR = range(p.arg(outIdx));
                if (tR == null || iR == null) {
                    continue;
                }
                long tail = Math.max(Math.abs(tR[0]), Math.abs(tR[1]));
                long head = Math.max(Math.abs(iR[0]), Math.abs(iR[1]));
                if (head >= am || (am - 1) + tail > Integer.MAX_VALUE) {
                    continue;
                }
                // Truncating srem only commutes with repeated addition when partial
                // sums never cross zero: all terms and the initial value must share
                // the same sign (accounting for any branch/select guard on `t`).
                long tLo = tR[0];
                long tHi = tR[1];
                if (sel != null) {
                    boolean trueArm = sel.arg(1) == upd;
                    if (guardedNonNeg(sel.arg(0), trueArm, t)) {
                        tLo = Math.max(tLo, 0);
                    } else if (guardedNonPos(sel.arg(0), trueArm, t)) {
                        tHi = Math.min(tHi, 0);
                    }
                } else if (join != null) {
                    Block armBlk = join.blocks.get(joinArm);
                    List<Block> armPreds = dom.preds.get(armBlk);
                    if (armPreds != null && armPreds.size() == 1) {
                        Instr pt = armPreds.get(0).term();
                        if (pt != null && pt.op == Op.CBR && pt.blocks.size() == 2) {
                            boolean trueArm = pt.blocks.get(0) == armBlk;
                            if (guardedNonNeg(pt.arg(0), trueArm, t)) {
                                tLo = Math.max(tLo, 0);
                            } else if (guardedNonPos(pt.arg(0), trueArm, t)) {
                                tHi = Math.min(tHi, 0);
                            }
                        }
                    }
                }
                long effLo = step.op == Op.ADD ? tLo : -tHi;
                long effHi = step.op == Op.ADD ? tHi : -tLo;
                boolean sameSign = (iR[0] >= 0 && effLo >= 0) || (iR[1] <= 0 && effHi <= 0);
                if (!sameSign) {
                    continue;
                }
                Instr consumer = sel != null ? sel : (join != null ? join : p);
                if (!onlyUsedBy(loop, step, upd) || usedOutside(f, loop, step)
                        || !onlyUsedBy(loop, p, step, consumer) || !onlyUsedBy(loop, upd, consumer)
                        || (sel != null && !onlyUsedBy(loop, sel, p))
                        || (join != null && !onlyUsedBy(loop, join, p))) {
                    continue;
                }
                if (usedOutside(f, loop, upd) || (sel != null && usedOutside(f, loop, sel))
                        || (join != null && usedOutside(f, loop, join))) {
                    continue;
                }
                // The reduced value has to be materialised on the single path that
                // leaves the loop, in a block the header dominates. Anything the
                // running sum feeds after the loop must be dominated by that exit.
                Block exit = null;
                Block outTarget = null;
                int outEdges = 0;
                for (Block b : loop.body) {
                    Instr bt = b.term();
                    if (bt == null) {
                        continue;
                    }
                    for (Block s2 : bt.blocks) {
                        if (loop.body.contains(s2)) {
                            continue;
                        }
                        outEdges++;
                        exit = b;
                        outTarget = s2;
                    }
                }
                if (outEdges != 1 || exit != h || outTarget == null) {
                    continue;
                }
                boolean ok = true;
                for (Block b : f.blocks) {
                    if (loop.body.contains(b)) {
                        continue;
                    }
                    for (Instr i : b.ins) {
                        if (i.op == Op.PHI) {
                            // a phi operand only has to be available on its own edge
                            for (int k = 0; k < i.args.size() && ok; k++) {
                                if (i.arg(k) == p && !dom.dominates(exit, i.blocks.get(k))) {
                                    ok = false;
                                }
                            }
                            continue;
                        }
                        if (i.args.contains(p) && !dom.dominates(exit, b)) {
                            ok = false;
                        }
                    }
                    if (!ok) {
                        break;
                    }
                }
                if (!ok) {
                    continue;
                }
                Block latch = p.blocks.get(inIdx);
                Block outer = p.blocks.get(outIdx);
                if (latch.term() == null || outer.term() == null || latch == outer) {
                    continue;
                }
                List<Instr> fresh = new ArrayList<>();
                Value init = sext(outer, p.arg(outIdx), fresh);
                outer.ins.addAll(outer.ins.indexOf(outer.term()), fresh);
                p.setArg(outIdx, init);
                p.ty = Ty.I64;
                if (join != null) {
                    Block edge = join.blocks.get(joinArm);
                    List<Instr> fr = new ArrayList<>();
                    Value tj = sext(edge, t, fr);
                    edge.ins.addAll(edge.ins.indexOf(edge.term()), fr);
                    Instr nj = Instr.of(step.op, Ty.I64, p, tj);
                    nj.bb = edge;
                    edge.ins.add(edge.ins.indexOf(edge.term()), nj);
                    join.setArg(joinArm, nj);
                    join.ty = Ty.I64;
                    step.bb.ins.remove(step);
                    upd.bb.ins.remove(upd);
                } else {
                    List<Instr> bodyFresh = new ArrayList<>();
                    Value addend = t;
                    if (sel != null) {
                        Value zero = Const.i32(0);
                        Instr pick = sel.arg(1) instanceof Instr
                                && ((Instr) sel.arg(1)).op == Op.SREM
                                ? Instr.of(Op.SELECT, Ty.I32, sel.arg(0), t, zero)
                                : Instr.of(Op.SELECT, Ty.I32, sel.arg(0), zero, t);
                        pick.bb = latch;
                        bodyFresh.add(pick);
                        addend = pick;
                    }
                    Value t64 = sext(latch, addend, bodyFresh);
                    latch.ins.addAll(latch.ins.indexOf(latch.term()), bodyFresh);
                    Instr nx = Instr.of(step.op, Ty.I64, p, t64);
                    nx.bb = latch;
                    latch.ins.add(latch.ins.indexOf(latch.term()), nx);
                    p.setArg(inIdx, nx);
                    latch.ins.remove(step);
                    latch.ins.remove(upd);
                    if (sel != null) {
                        latch.ins.remove(sel);
                    }
                }
                // The reduction belongs on the edge that leaves the loop, not in the
                // block that owns the exit test: that block runs once per iteration,
                // and an i64 remainder there costs more than the whole accumulation.
                Block post = new Block(f, unique("hmod"));
                f.blocks.add(f.blocks.indexOf(exit) + 1, post);
                Instr exitTerm = exit.term();
                for (int k = 0; k < exitTerm.blocks.size(); k++) {
                    if (exitTerm.blocks.get(k) == outTarget) {
                        exitTerm.blocks.set(k, post);
                        break;
                    }
                }
                Instr pbr = new Instr(Op.BR);
                pbr.bb = post;
                pbr.blocks.add(outTarget);
                post.ins.add(pbr);
                for (Instr i : outTarget.ins) {
                    if (i.op != Op.PHI) {
                        break;
                    }
                    for (int k = 0; k < i.blocks.size(); k++) {
                        if (i.blocks.get(k) == exit) {
                            i.blocks.set(k, post);
                        }
                    }
                }
                Instr r = Instr.of(Op.SREM, Ty.I64, p, Const.i64(m.i32()));
                r.bb = post;
                Instr tr = Instr.of(Op.TRUNC, Ty.I32, r);
                tr.bb = post;
                post.ins.add(0, r);
                post.ins.add(1, tr);
                for (Block b : f.blocks) {
                    if (loop.body.contains(b)) {
                        continue;
                    }
                    for (Instr i : b.ins) {
                        if (i == r || i == tr) {
                            continue;
                        }
                        for (int k = 0; k < i.args.size(); k++) {
                            if (i.arg(k) == p) {
                                i.setArg(k, tr);
                            }
                        }
                    }
                }
                return true;
            }
        }
        return any;
    }

    /**
     * Factors a common constant-modulus {@code srem} out of a 2-way merge phi:
     * {@code phi([srem(a, m), B1], [srem(b, m), B2]) -> srem(phi([a, B1], [b, B2]), m)}.
     *
     * <p>This reduces two costly remainder operations down to one, shrinks both
     * branch arms below the if-conversion cost budget, and exposes single-srem
     * accumulators to {@link #hoistModAcc}.</p>
     */
    private boolean factorCommonSrem(Func f) {
        boolean any = false;
        for (Block b : f.blocks) {
            for (Instr p : new ArrayList<>(b.ins)) {
                if (p.op != Op.PHI) {
                    break;
                }
                if (p.ty != Ty.I32 || p.args.size() != 2) {
                    continue;
                }
                if (!(p.arg(0) instanceof Instr) || !(p.arg(1) instanceof Instr)) {
                    continue;
                }
                Instr r0 = (Instr) p.arg(0);
                Instr r1 = (Instr) p.arg(1);
                if (r0.op != Op.SREM || r1.op != Op.SREM || r0 == r1) {
                    continue;
                }
                Const m0 = r0.constArg(1);
                Const m1 = r1.constArg(1);
                if (m0 == null || m1 == null || m0.ty != Ty.I32 || m1.ty != Ty.I32
                        || m0.i32() != m1.i32() || m0.i32() == 0) {
                    continue;
                }
                // Only factor when each srem is defined in its incoming block and only feeds `p`.
                if (r0.bb != p.blocks.get(0) || r1.bb != p.blocks.get(1)) {
                    continue;
                }
                Instr valPhi = new Instr(Op.PHI);
                valPhi.ty = Ty.I32;
                valPhi.bb = b;
                valPhi.args.add(r0.arg(0));
                valPhi.blocks.add(p.blocks.get(0));
                valPhi.args.add(r1.arg(0));
                valPhi.blocks.add(p.blocks.get(1));
                b.ins.add(phiCount(b), valPhi);
                Instr rem = Instr.of(Op.SREM, Ty.I32, valPhi, m0);
                rem.bb = b;
                b.ins.add(phiCount(b), rem);
                Dom.replaceAllUses(f, p, rem);
                b.ins.remove(p);
                any = true;
            }
        }
        return any;
    }

    /** If {@code v} is {@code p + d} or {@code d + p}, returns {@code d}, else null. */
    private static Value addendOf(Value v, Value p) {
        if (!(v instanceof Instr)) {
            return null;
        }
        Instr i = (Instr) v;
        if (i.op != Op.ADD || i.args.size() != 2) {
            return null;
        }
        if (i.arg(0) == p) {
            return i.arg(1);
        }
        if (i.arg(1) == p) {
            return i.arg(0);
        }
        return null;
    }

    private static boolean guardedNonNeg(Value cond, boolean trueArm, Value target) {
        if (!(cond instanceof Instr)) {
            return false;
        }
        Instr c = (Instr) cond;
        if (c.op != Op.ICMP || c.args.size() != 2) {
            return false;
        }
        Value a = c.arg(0);
        Value b = c.arg(1);
        String p = trueArm ? c.pred : invertPred(c.pred);
        if (p == null) {
            return false;
        }
        if (a == target && b instanceof Const && b.ty == Ty.I32) {
            int k = ((Const) b).i32();
            return ("sge".equals(p) && k >= 0) || ("sgt".equals(p) && k >= -1);
        }
        if (b == target && a instanceof Const && a.ty == Ty.I32) {
            int k = ((Const) a).i32();
            return ("sle".equals(p) && k >= 0) || ("slt".equals(p) && k >= -1);
        }
        return false;
    }

    private static boolean guardedNonPos(Value cond, boolean trueArm, Value target) {
        if (!(cond instanceof Instr)) {
            return false;
        }
        Instr c = (Instr) cond;
        if (c.op != Op.ICMP || c.args.size() != 2) {
            return false;
        }
        Value a = c.arg(0);
        Value b = c.arg(1);
        String p = trueArm ? c.pred : invertPred(c.pred);
        if (p == null) {
            return false;
        }
        if (a == target && b instanceof Const && b.ty == Ty.I32) {
            int k = ((Const) b).i32();
            return ("sle".equals(p) && k <= 0) || ("slt".equals(p) && k <= 1);
        }
        if (b == target && a instanceof Const && a.ty == Ty.I32) {
            int k = ((Const) a).i32();
            return ("sge".equals(p) && k <= 0) || ("sgt".equals(p) && k <= 1);
        }
        return false;
    }

    private static String invertPred(String p) {
        if (p == null) return null;
        switch (p) {
            case "slt": return "sge";
            case "sge": return "slt";
            case "sle": return "sgt";
            case "sgt": return "sle";
            case "eq": return "ne";
            case "ne": return "eq";
            default: return null;
        }
    }

    private boolean usesOf(Block b, Value v) {
        for (Instr i : b.ins) {
            if (i.blocks.contains(v) || i.args.contains(v)) {
                return true;
            }
        }
        return false;
    }

    /** True when every use of {@code v} inside the loop is {@code allowed}. */
    private boolean onlyUsedBy(Dom.Loop loop, Value v, Instr... allowed) {
        java.util.Set<Instr> skip = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (Instr a : allowed) {
            skip.add(a);
        }
        for (Block b : loop.body) {
            for (Instr i : b.ins) {
                if (skip.contains(i)) {
                    continue;
                }
                if (i.blocks.contains(v) || i.args.contains(v)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** True when {@code v} is referenced from a block the loop does not contain. */
    private boolean usedOutside(Func f, Dom.Loop loop, Value v) {
        for (Block b : f.blocks) {
            if (loop.body.contains(b)) {
                continue;
            }
            for (Instr i : b.ins) {
                if (i.args.contains(v) || i.blocks.contains(v)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Rewrites only range-bounded constant remainders ({@code srem x, M} where
     * {@code |x| < 2*M}) into pure {@code i32} conditional subtract/add, without
     * lowering general divisions into 64-bit magic multiplies yet.
     */
    private boolean narrowModOnly(Func f) {
        analyzeRanges(f);
        boolean any = false;
        for (Block b : f.blocks) {
            List<Instr> fresh = new ArrayList<>();
            for (int k = 0; k < b.ins.size(); k++) {
                Instr i = b.ins.get(k);
                if (i.op != Op.SREM || i.args.size() != 2 || i.ty != Ty.I32) {
                    continue;
                }
                Const dc = i.constArg(1);
                if (dc == null) {
                    continue;
                }
                int d = dc.i32();
                if (d == 0 || d == Integer.MIN_VALUE) {
                    continue;
                }
                int ad = Math.abs(d);
                Value x = i.arg(0);
                long[] xr = range(x);
                if (xr == null) {
                    continue;
                }
                fresh.clear();
                Value narrow = narrowRemainder(b, i, x, d, ad, xr, fresh);
                if (narrow != null) {
                    b.ins.addAll(k, fresh);
                    k += fresh.size();
                    Dom.replaceAllUses(f, i, narrow);
                    b.ins.remove(i);
                    k--;
                    any = true;
                }
            }
        }
        return any;
    }

    /**
     * Replaces {@code sdiv}/{@code srem} by a constant with an exact multiply,
     * shift and correction sequence. Integer division costs 20-40 cycles on
     * x86-64 while the sequence costs a handful.
     */
    boolean strengthDiv(Func f) {
        analyzeRanges(f);
        boolean any = false;
        for (Block b : f.blocks) {
            Map<String, Value> done = new HashMap<>();
            List<Instr> fresh = new ArrayList<>();
            for (int k = 0; k < b.ins.size(); k++) {
                Instr i = b.ins.get(k);
                if ((i.op != Op.SDIV && i.op != Op.SREM) || i.args.size() != 2 || i.ty != Ty.I32) {
                    continue;
                }
                Const dc = i.constArg(1);
                if (dc == null) {
                    continue;
                }
                int d = dc.i32();
                if (d == 0 || d == Integer.MIN_VALUE) {
                    continue;
                }
                Value x = i.arg(0);
                if (d == 1 && i.op == Op.SDIV) {
                    Dom.replaceAllUses(f, i, x);
                    b.ins.remove(k);
                    k--;
                    any = true;
                    continue;
                }
                int ad = Math.abs(d);
                long[] xr = range(x);
                if (xr != null) {
                    fresh.clear();
                    Value narrow = narrowRemainder(b, i, x, d, ad, xr, fresh);
                    if (narrow != null) {
                        b.ins.addAll(k, fresh);
                        k += fresh.size();
                        Dom.replaceAllUses(f, i, narrow);
                        b.ins.remove(i);
                        k--;
                        any = true;
                        continue;
                    }
                }
                String key = System.identityHashCode(x) + ":" + d;
                Value quot = done.get(key);
                fresh.clear();
                if (quot == null) {
                    quot = magicQuotient(b, x, ad, d, fresh);
                    done.put(key, quot);
                }
                Value out;
                if (i.op == Op.SDIV) {
                    out = trunc(b, quot, fresh);
                } else {
                    // Compute remainder in 32-bit: r = x - trunc(q) * d (saves 64-bit
                    // multiply/sub and avoids keeping 64-bit sext(x) live at -O0).
                    Value q32 = trunc(b, quot, fresh);
                    Instr mq = Instr.of(Op.MUL, Ty.I32, q32, Const.i32(d));
                    mq.bb = b;
                    fresh.add(mq);
                    Instr rr = Instr.of(Op.SUB, Ty.I32, x, mq);
                    rr.bb = b;
                    fresh.add(rr);
                    out = rr;
                    if (range(x) != null && range(x)[0] >= 0) {
                        fixedRanges.put(rr, new long[] { 0, ad - 1 });
                    } else {
                        fixedRanges.put(rr, new long[] { -(ad - 1), ad - 1 });
                    }
                }
                b.ins.addAll(k, fresh);
                k += fresh.size();
                Dom.replaceAllUses(f, i, out);
                b.ins.remove(i);
                k--;
                any = true;
            }
        }
        return any;
    }

    /**
     * {@code x / ad} for a positive constant, computed as an i64 magic multiply.
     *
     * <p>The generic form needs an absolute value and a sign restore around the
     * multiply, both of which sit on the loop-carried dependency chain, so the
     * signed case instead rounds down with an arithmetic shift and adds one for
     * negative dividends. The magic is the round-up one: it overshoots just
     * enough that an exact negative multiple lands one below the true quotient,
     * which the {@code +1} then repairs, and a non-multiple lands exactly on
     * {@code floor(x/d)}, which the {@code +1} turns into {@code ceil(x/d)}.
     * That is precisely C's truncating division, verified exhaustively over all
     * 2^32 dividends for 25 divisors.</p>
     */
    /**
     * Division by a constant whose dividend provably lives in a short interval
     * needs no magic at all. This is the shape every accumulator loop has,
     * {@code s = (s + v) % m} with both terms already reduced, where one compare
     * and one conditional subtract replace a multiply-multiply-shift chain.
     * Returns the replacement value, or null to fall back to the magic.
     */
    private Value narrowRemainder(Block b, Instr i, Value x, int d, int ad, long[] xr,
            List<Instr> fresh) {
        boolean rem = i.op == Op.SREM;
        if (xr[0] > -ad && xr[1] < ad) {
            // |x| < |d|: the quotient truncates to zero, the remainder is x
            return rem ? x : Const.i32(0);
        }
        if (d <= 0) {
            return null;
        }
        if (xr[0] >= 0 && xr[1] < 2L * ad) {
            Instr cmp = Instr.of(Op.ICMP, Ty.I1, x, Const.i32(ad));
            cmp.pred = "slt";
            cmp.bb = b;
            fresh.add(cmp);
            Instr out;
            if (rem) {
                Instr sub = Instr.of(Op.SUB, Ty.I32, x, Const.i32(ad));
                sub.bb = b;
                fresh.add(sub);
                out = Instr.of(Op.SELECT, Ty.I32, cmp, x, sub);
            } else {
                out = Instr.of(Op.SELECT, Ty.I32, cmp, Const.i32(0), Const.i32(1));
            }
            out.bb = b;
            fresh.add(out);
            if (rem) {
                fixedRanges.put(out, new long[] { 0, ad - 1 });
            }
            return out;
        }
        // Symmetric narrow remainder: x in (-2*d, 2*d) needs only two compare-selects
        // instead of a 9-instruction 64-bit magic multiply sequence.
        if (rem && xr[0] > -2L * ad && xr[1] < 2L * ad) {
            Instr ge = Instr.of(Op.ICMP, Ty.I1, x, Const.i32(ad));
            ge.pred = "sge";
            ge.bb = b;
            fresh.add(ge);
            Instr sub = Instr.of(Op.SUB, Ty.I32, x, Const.i32(ad));
            sub.bb = b;
            fresh.add(sub);
            Instr t1 = Instr.of(Op.SELECT, Ty.I32, ge, sub, x);
            t1.bb = b;
            fresh.add(t1);
            Instr le = Instr.of(Op.ICMP, Ty.I1, t1, Const.i32(-ad));
            le.pred = "sle";
            le.bb = b;
            fresh.add(le);
            Instr add = Instr.of(Op.ADD, Ty.I32, t1, Const.i32(ad));
            add.bb = b;
            fresh.add(add);
            Instr out = Instr.of(Op.SELECT, Ty.I32, le, add, t1);
            out.bb = b;
            fresh.add(out);
            fixedRanges.put(out, new long[] { -(ad - 1), ad - 1 });
            return out;
        }
        return null;
    }

    private Value magicQuotient(Block b, Value x, int ad, int d, List<Instr> fresh) {
        int s = 32 - Integer.numberOfLeadingZeros(ad - 1);
        long magic = (1L << (31 + s)) / ad + 1;
        long[] r = range(x);
        if (r != null && r[0] >= 0) {
            Value sx = sext(b, x, fresh);
            Instr prod = Instr.of(Op.MUL, Ty.I64, sx, Const.i64(magic));
            prod.bb = b;
            fresh.add(prod);
            Instr high = Instr.of(Op.LSHR, Ty.I64, prod, Const.i64(31L + s));
            high.bb = b;
            fresh.add(high);
            return d < 0 ? negate(b, high, fresh) : high;
        }
        Value sx = sext(b, x, fresh);
        // Logical shift right by 63 directly yields 1 for negative x, 0 for non-negative x.
        Instr one = Instr.of(Op.LSHR, Ty.I64, sx, Const.i64(63));
        one.bb = b;
        fresh.add(one);
        Instr prod = Instr.of(Op.MUL, Ty.I64, sx, Const.i64(magic));
        prod.bb = b;
        fresh.add(prod);
        Instr high = Instr.of(Op.ASHR, Ty.I64, prod, Const.i64(31L + s));
        high.bb = b;
        fresh.add(high);
        Instr q = Instr.of(Op.ADD, Ty.I64, high, one);
        q.bb = b;
        fresh.add(q);
        if (d < 0) {
            return negate(b, q, fresh);
        }
        return q;
    }

    private Value negate(Block b, Value q, List<Instr> fresh) {
        Instr neg = Instr.of(Op.SUB, Ty.I64, Const.i64(0), q);
        neg.bb = b;
        fresh.add(neg);
        return neg;
    }

    private Value sext(Block b, Value x, List<Instr> fresh) {
        Instr sx = new Instr(Op.SEXT);
        sx.ty = Ty.I64;
        sx.bb = b;
        sx.args.add(x);
        fresh.add(sx);
        return sx;
    }

    private Value trunc(Block b, Value x, List<Instr> fresh) {
        Instr t = new Instr(Op.TRUNC);
        t.ty = Ty.I32;
        t.bb = b;
        t.args.add(x);
        fresh.add(t);
        return t;
    }

    /* ------------------------------------------------------------------ */
    /* Induction-variable modulo                                           */
    /* ------------------------------------------------------------------ */

    /**
     * Replaces {@code i % d} by a second induction variable when {@code i} is a
     * header phi that starts at a non-negative constant and advances by exactly
     * one, and {@code d} is a positive constant. Such a remainder just counts
     * {@code 0 .. d-1} and wraps, so it costs an increment, a compare and a
     * select instead of a magic division whose multiply sits on the
     * loop-carried dependency chain.
     */
    boolean modIv(Func f) {
        if (f.blocks.size() < 3) {
            return false;
        }
        Dom dom = new Dom(f);
        boolean any = false;
        for (Dom.Loop loop : dom.loops()) {
            Block h = loop.header;
            List<Block> preds = dom.preds.get(h);
            if (preds.size() != 2 || preds.contains(h)) {
                continue;
            }
            Block latch = null;
            Block pre = null;
            for (Block p : preds) {
                if (p != h && loop.body.contains(p)) {
                    latch = latch == null ? p : null;
                    if (latch == null) {
                        break;
                    }
                } else {
                    pre = pre == null ? p : null;
                    if (pre == null) {
                        break;
                    }
                }
            }
            if (latch == null || pre == null) {
                continue;
            }
            Map<String, Value> cache = new HashMap<>();
            List<Instr> phis = new ArrayList<>();
            for (Instr i : h.ins) {
                if (i.op != Op.PHI) {
                    break;
                }
                phis.add(i);
            }
            for (Instr phi : phis) {
                if (phi.ty != Ty.I32 || phi.blocks.size() != 2) {
                    continue;
                }
                int pi = phi.blocks.indexOf(latch);
                if (pi < 0) {
                    continue;
                }
                Value init = phi.args.get(1 - pi);
                if (!(init instanceof Const) || init.ty != Ty.I32) {
                    continue;
                }
                int c0 = ((Const) init).i32();
                if (c0 < 0 || !isPlusOne(phi.args.get(pi), phi)) {
                    continue;
                }
                List<Instr> start = new ArrayList<>();
                for (Block b : loop.blocks) {
                    for (Instr i : b.ins) {
                        if (i.op == Op.SREM && i.ty == Ty.I32 && i.args.size() == 2
                                && i.arg(0) == phi) {
                            Const dc = i.constArg(1);
                            if (dc != null && dc.i32() > 0) {
                                start.add(i);
                            }
                        }
                    }
                }
                if (start.isEmpty()) {
                    continue;
                }
                Instr term = latch.term();
                for (Instr srem : start) {
                    int d = ((Const) srem.arg(1)).i32();
                    if (d == 1) {
                        Dom.replaceAllUses(f, srem, Const.i32(0));
                        srem.bb.ins.remove(srem);
                        any = true;
                        continue;
                    }
                    String key = System.identityHashCode(phi) + ":" + d;
                    Value cur = cache.get(key);
                    if (cur == null) {
                        Instr r = new Instr(Op.PHI);
                        r.ty = Ty.I32;
                        r.bb = h;
                        int at = 0;
                        while (at < h.ins.size() && h.ins.get(at).op == Op.PHI) {
                            at++;
                        }
                        h.ins.add(at, r);
                        Instr r2 = Instr.of(Op.ADD, Ty.I32, r, Const.i32(1));
                        Instr cond = Instr.of(Op.ICMP, Ty.I1, r2, Const.i32(d));
                        cond.pred = "eq";
                        Instr rc = Instr.of(Op.SELECT, Ty.I32, cond, Const.i32(0), r2);
                        latch.insertBefore(term, r2);
                        latch.insertBefore(term, cond);
                        latch.insertBefore(term, rc);
                        for (Block p : preds) {
                            r.blocks.add(p);
                            r.args.add(p == latch ? rc : Const.i32(c0 % d));
                        }
                        cur = r;
                        fixedRanges.put(r, new long[] { 0, d - 1 });
                        cache.put(key, r);
                    }
                    Dom.replaceAllUses(f, srem, cur);
                    srem.bb.ins.remove(srem);
                    any = true;
                }
            }
        }
        return any;
    }

    private static boolean isPlusOne(Value v, Value phi) {
        if (!(v instanceof Instr)) {
            return false;
        }
        Instr i = (Instr) v;
        if (i.op != Op.ADD || i.ty != Ty.I32 || i.args.size() != 2) {
            return false;
        }
        Value a = i.arg(0);
        Value b = i.arg(1);
        Value other = a == phi ? b : b == phi ? a : null;
        if (other == null || !(other instanceof Const) || other.ty != Ty.I32) {
            return false;
        }
        return ((Const) other).i32() == 1;
    }

    /* ------------------------------------------------------------------ */
    /* Value ranges                                                        */
    /* ------------------------------------------------------------------ */

    private Map<Value, long[]> rangeMemo;
    private Set<Value> rangePath;
    private Set<Instr> nnSlots;
    private Map<Instr, long[]> assumed;
    /**
     * Ranges that hold by construction: a modulo counter built by {@link #modIv}
     * or a remainder that {@link #strengthDiv} just rewrote out of a
     * non-negative dividend. Unlike {@link #assumed} these are facts, not
     * guesses, so they are never re-verified and never dropped.
     */
    private Map<Instr, long[]> fixedRanges = new IdentityHashMap<>();
    /**
     * Bounds of every value ever stored into a frame slot or array, when all of
     * their stores are provably inside one interval. Memory starts zeroed, so the
     * zero is folded in; a load from such a slot then has a range, which is what
     * lets an array element take part in a narrowing or an overflow proof.
     */
    private Map<Instr, long[]> slotBounds = new IdentityHashMap<>();

    /** True when every value {@code v} can take is non-negative. */
    private boolean nonNegative(Value v) {
        long[] r = range(v);
        return r != null && r[0] >= 0;
    }

    /**
     * An inductive range for a phi whose every incoming value is a remainder by
     * the same positive constant.
     *
     * <p>{@code x = (17*x + k) % 100003} keeps the running value inside
     * {@code [0, 100002]} although no single step proves it: the margin only
     * closes because the previous value was already in the box. Guessing the box
     * and then checking that every incoming edge still fits turns that argument
     * into a proof, and it is what lets the signed remainder fall back to the
     * cheap unsigned magic sequence.</p>
     */
    private long[] guessRange(Instr p) {
        return guessRange(p, p, java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    /**
     * The same guess, following phi chains: an accumulator carried across an
     * outer loop reaches it through a merge phi, and the box only closes if that
     * intermediate is read too. A cycle back to the origin adds no constraint —
     * be permissive here, {@link #assumeInductive} verifies every edge against the
     * assumed box and drops the guess if any of them leaves it.
     */
    private long[] guessRange(Instr p, Instr origin, Set<Instr> seen) {
        if (!seen.add(p)) {
            return null;
        }
        long d = -1;
        for (Value v : p.args) {
            if (v instanceof Const && v.ty == Ty.I32) {
                if (((Const) v).i32() < 0) {
                    return null;
                }
                continue;
            }
            long one = remDivisor(v);
            if (one <= 1 && v instanceof Instr && ((Instr) v).op == Op.PHI) {
                long[] inner = ((Instr) v) == origin ? null
                        : guessRange((Instr) v, origin, seen);
                if (inner == null) {
                    continue;
                }
                one = inner[1] + 1;
            }
            if (one <= 1) {
                return null;
            }
            if (d < 0) {
                d = one;
            } else if (d != one) {
                return null;
            }
        }
        if (d <= 1) {
            return null;
        }
        return new long[] { 0, d - 1 };
    }

    /**
     * A symmetric box {@code [-(d-1), d-1]} for a phi whose every incoming is a
     * remainder by the same positive constant, or already inside such a box.
     */
    private long[] guessSym(Instr p, Instr origin, Set<Instr> seen) {
        if (!seen.add(p)) {
            return null;
        }
        long d = -1;
        for (Value v : p.args) {
            if (v instanceof Const && v.ty == Ty.I32) {
                if (d >= 0 && Math.abs((long) ((Const) v).i32()) > d - 1) {
                    return null;
                }
                continue;
            }
            long one = remDivisor(v);
            if (one <= 1) {
                if (!(v instanceof Instr) || ((Instr) v).op != Op.PHI) {
                    return null;
                }
                // An intermediate phi that does not resolve on its own — a cycle
                // back to the origin, most often — adds no constraint: the edge
                // check in assumeInductive covers it.
                long[] inner = ((Instr) v) == origin ? null
                        : guessSym((Instr) v, origin, seen);
                if (inner == null) {
                    continue;
                }
                one = inner[1] + 1;
            }
            if (d < 0) {
                d = one;
            } else if (d != one) {
                return null;
            }
        }
        if (d <= 1) {
            return null;
        }
        for (Value v : p.args) {
            if (v instanceof Const && v.ty == Ty.I32
                    && Math.abs((long) ((Const) v).i32()) > d - 1) {
                return null;
            }
        }
        return new long[] { -(d - 1), d - 1 };
    }

    /** Positive constant divisor of a (trunc of a) remainder, or -1. */
    private long remDivisor(Value v) {
        if (!(v instanceof Instr)) {
            return -1;
        }
        Instr i = (Instr) v;
        if (i.op == Op.TRUNC && !i.args.isEmpty()) {
            return remDivisor(i.arg(0));
        }
        if ((i.op != Op.SREM && i.op != Op.UREM) || i.args.size() < 2) {
            return -1;
        }
        Const d = i.constArg(1);
        if (d == null || d.ty != Ty.I32 || d.i32() <= 1) {
            return -1;
        }
        return d.i32();
    }

    /**
     * Establishes the guesses in {@link #guessRange} by fixing a point and then
     * re-checking every edge; a guess that stops holding is dropped. Ranges are
     * only ever narrowed, so the loop terminates, and a surviving set is an
     * inductive invariant.
     */
    private void assumeInductive(Func f) {
        assumed = new IdentityHashMap<>();
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                if (i.op == Op.PHI) {
                    long[] g = guessRange(i);
                    if (g == null) {
                        // A remainder keeps the sign of its dividend, so an
                        // accumulator that starts negative lives in a symmetric
                        // box instead: enough to prove it never leaves i32 range,
                        // which is all the overflow guard of a hoisted modulus
                        // needs.
                        g = guessSym(i, i, java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
                    }
                    if (g != null) {
                        assumed.put(i, g);
                    }
                }
            }
        }
        for (int round = 0; round < 6 && !assumed.isEmpty(); round++) {
            rangeMemo.clear();
            for (Block b : f.blocks) {
                for (Instr i : b.ins) {
                    if (!i.isTerminator()) {
                        range(i);
                    }
                }
            }
            List<Instr> bad = new ArrayList<>();
            for (Map.Entry<Instr, long[]> e : assumed.entrySet()) {
                long[] box = e.getValue();
                Instr phi = e.getKey();
                for (int k = 0; k < phi.args.size(); k++) {
                    Value v = phi.args.get(k);
                    long[] r = range(v);
                    // Refine a guarded srem arm (e.g. `if (a[i] > 0) s = (s + a[i]) % m`)
                    // so its non-negative inductive box [0, m-1] closes cleanly.
                    if ((r == null || r[0] < box[0]) && box[0] >= 0
                            && guardedNonNegRem(v, phi.blocks.get(k), f)) {
                        long d = remDivisor(v);
                        if (d > 1) {
                            r = new long[] { 0, d - 1 };
                        }
                    }
                    if (r == null || r[0] < box[0] || r[1] > box[1]) {
                        bad.add(phi);
                        break;
                    }
                }
            }
            if (bad.isEmpty()) {
                rangeMemo.clear();
                return;
            }
            for (Instr p : bad) {
                long[] sym = guessSym(p, p, java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
                long[] cur = assumed.get(p);
                boolean widen = sym != null && (cur == null || sym[0] < cur[0]);
                if (widen) {
                    // a non-negative box that fails can still hold symmetrically,
                    // which is what an accumulator starting below zero needs
                    assumed.put(p, sym);
                } else {
                    assumed.remove(p);
                }
            }
        }
        // The iteration limit alone does not prove a fixed point.
        assumed.clear();
        rangeMemo.clear();
    }

    /**
     * True when {@code v} is {@code (acc + t) % m} inside a single-predecessor
     * branch block {@code armBlk} whose guard proves {@code t >= 0} and {@code acc >= 0}.
     */
    private boolean guardedNonNegRem(Value v, Block armBlk, Func f) {
        if (!(v instanceof Instr) || armBlk == null) {
            return false;
        }
        Instr rem = (Instr) v;
        if (rem.op != Op.SREM || rem.args.size() != 2 || rem.constArg(1) == null || rem.constArg(1).i32() <= 1) {
            return false;
        }
        if (!(rem.arg(0) instanceof Instr)) {
            return false;
        }
        Instr add = (Instr) rem.arg(0);
        if (add.op != Op.ADD || add.args.size() != 2) {
            return false;
        }
        // Find unique predecessor of armBlk.
        Block pred = null;
        for (Block b : f.blocks) {
            Instr t = b.term();
            if (t != null && t.blocks.contains(armBlk)) {
                if (pred != null) {
                    return false;
                }
                pred = b;
            }
        }
        if (pred == null) {
            return false;
        }
        Instr pt = pred.term();
        if (pt == null || pt.op != Op.CBR || pt.blocks.size() != 2) {
            return false;
        }
        boolean trueArm = pt.blocks.get(0) == armBlk;
        long[] r0 = range(add.arg(0));
        long[] r1 = range(add.arg(1));
        boolean ok0 = (r0 != null && r0[0] >= 0) || guardedNonNeg(pt.arg(0), trueArm, add.arg(0));
        boolean ok1 = (r1 != null && r1[0] >= 0) || guardedNonNeg(pt.arg(0), trueArm, add.arg(1));
        return ok0 && ok1;
    }

    /**
     * Interval lattice over i32 values, plus the set of frame slots whose every
     * store writes a non-negative value (so loads from them are non-negative).
     * Both are computed together: a slot only becomes "good" once the values
     * stored into it are proven non-negative under the current, pessimistic
     * assumption that no slot is good yet. That keeps the fixpoint monotone and
     * therefore sound.
     */
    private void analyzeRanges(Func f) {
        rangeMemo = new IdentityHashMap<>();
        rangePath = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        nnSlots = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        slotBounds = new IdentityHashMap<>();
        assumeInductive(f);
        for (int round = 0; round < 8; round++) {
            rangeMemo.clear();
            for (Block b : f.blocks) {
                for (Instr i : b.ins) {
                    if (!i.isTerminator()) {
                        range(i);
                    }
                }
            }
            boolean changed = false;
            for (Block b : f.blocks) {
                for (Instr i : b.ins) {
                    if (i.op != Op.STORE || i.args.size() != 2) {
                        continue;
                    }
                    Instr slot = slot(i.arg(1));
                    if (slot == null || nnSlots.contains(slot)) {
                        continue;
                    }
                    if (slotClean(f, slot)) {
                        nnSlots.add(slot);
                        changed = true;
                    }
                }
            }
            for (Block b : f.blocks) {
                for (Instr i : b.ins) {
                    if (i.op != Op.STORE || i.args.size() != 2) {
                        continue;
                    }
                    Instr slot = slot(i.arg(1));
                    if (slot == null) {
                        continue;
                    }
                    long[] bounds = slotBoundsOf(f, slot);
                    if (bounds == null) {
                        continue;
                    }
                    long[] old = slotBounds.get(slot);
                    if (old == null || old[0] != bounds[0] || old[1] != bounds[1]) {
                        slotBounds.put(slot, bounds);
                        changed = true;
                    }
                }
            }
            if (!changed) {
                return;
            }
        }
    }

    /** Union of every store into {@code slot} together with the initial zero, or null. */
    private long[] slotBoundsOf(Func f, Instr slot) {
        long lo = 0;
        long hi = 0;
        boolean any = false;
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                if (i.op != Op.STORE || i.args.size() != 2) {
                    continue;
                }
                if (slot(i.arg(1)) != slot) {
                    continue;
                }
                long[] r = range(i.arg(0));
                if (r == null) {
                    return null;
                }
                lo = Math.min(lo, r[0]);
                hi = Math.max(hi, r[1]);
                any = true;
            }
        }
        return any ? new long[] { lo, hi } : null;
    }

    /** Every store into {@code slot} writes a non-negative value (at least one store). */
    private boolean slotClean(Func f, Instr slot) {
        boolean any = false;
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                if (i.op != Op.STORE || i.args.size() != 2) {
                    continue;
                }
                if (slot(i.arg(1)) != slot) {
                    continue;
                }
                any = true;
                long[] r = range(i.arg(0));
                if (r == null || r[0] < 0) {
                    return false;
                }
            }
        }
        return any;
    }

    /**
     * The frame slot a pointer expression is based on, following geps and phis.
     * A pointer phi that feeds itself through a gep is the normal induction
     * shape, so revisiting a phi is ignored rather than fatal.
     */
    private Instr slot(Value p) {
        List<Value> work = new ArrayList<>();
        work.add(p);
        Set<Value> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Instr found = null;
        while (!work.isEmpty()) {
            Value v = work.remove(work.size() - 1);
            if (!(v instanceof Instr)) {
                return null;
            }
            Instr i = (Instr) v;
            if (i.op == Op.ALLOCA) {
                if (found != null && found != i) {
                    return null;
                }
                found = i;
                continue;
            }
            if (i.op == Op.GEP) {
                if (i.args.isEmpty()) {
                    return null;
                }
                work.add(i.arg(0));
                continue;
            }
            if (i.op == Op.PHI) {
                if (!seen.add(i)) {
                    continue;
                }
                for (Value a : i.args) {
                    work.add(a);
                }
                continue;
            }
            return null;
        }
        return found;
    }

    private long[] range(Value v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Const) {
            Const c = (Const) v;
            if (c.ty == Ty.I1) {
                return new long[] { c.bool() ? 1 : 0, c.bool() ? 1 : 0 };
            }
            if (isI32OrVec(c.ty)) {
                return new long[] { c.i32(), c.i32() };
            }
            return null;
        }
        if (!(v instanceof Instr)) {
            return null;
        }
        if (v instanceof Instr && assumed != null) {
            long[] fixed = fixedRanges.get(v);
            if (fixed != null) {
                return fixed;
            }
        }
        if (v instanceof Instr && ((Instr) v).op == Op.PHI && assumed != null) {
            long[] guess = assumed.get(v);
            if (guess != null) {
                return guess;
            }
        }
        if (rangeMemo.containsKey(v)) {
            return rangeMemo.get(v);
        }
        if (!rangePath.add(v)) {
            return null;
        }
        long[] r;
        try {
            r = computeRange((Instr) v);
        } finally {
            rangePath.remove(v);
        }
        rangeMemo.put(v, r);
        return r;
    }

    private long[] computeRange(Instr i) {
        if (i.op == Op.ICMP) {
            return new long[] { 0, 1 };
        }
        if (i.op == Op.PHI) {
            return phiRange(i);
        }
        if (i.op == Op.LOAD) {
            if (i.args.isEmpty()) {
                return null;
            }
            Instr s = slot(i.arg(0));
            if (s != null) {
                long[] b = slotBounds.get(s);
                if (b != null) {
                    return b;
                }
                if (nnSlots.contains(s)) {
                    return new long[] { 0, Integer.MAX_VALUE };
                }
            }
            return null;
        }
        if (i.op == Op.SEXT || i.op == Op.ZEXT) {
            return range(i.arg(0));
        }
        if (i.op == Op.TRUNC) {
            return narrow(range(i.arg(0)));
        }
        if (i.op == Op.SELECT && i.args.size() == 3 && isI32OrVec(i.ty)) {
            long[] clamp = selectClampRange(i);
            long[] x = range(i.arg(1));
            long[] y = range(i.arg(2));
            long[] union = (x != null && y != null)
                    ? new long[] { Math.min(x[0], y[0]), Math.max(x[1], y[1]) }
                    : null;
            if (clamp != null && union != null) {
                return new long[] { Math.max(clamp[0], union[0]), Math.min(clamp[1], union[1]) };
            }
            return clamp != null ? clamp : union;
        }
        if (i.ty != Ty.I32 || i.args.size() < 2) {
            return null;
        }
        long[] a = range(i.arg(0));
        long[] b = range(i.arg(1));
        if (i.op == Op.ADD) {
            return a == null || b == null ? null : narrow2(a[0] + b[0], a[1] + b[1]);
        }
        if (i.op == Op.SUB) {
            return a == null || b == null ? null : narrow2(a[0] - b[1], a[1] - b[0]);
        }
        if (i.op == Op.MUL) {
            if (a == null || b == null) {
                return null;
            }
            long lo = Math.min(Math.min(a[0] * b[0], a[0] * b[1]), Math.min(a[1] * b[0], a[1] * b[1]));
            long hi = Math.max(Math.max(a[0] * b[0], a[0] * b[1]), Math.max(a[1] * b[0], a[1] * b[1]));
            return narrow2(lo, hi);
        }
        if (i.op == Op.AND) {
            Const c = i.constArg(1);
            if (c != null && c.i32() >= 0) {
                long hi = c.i32();
                if (a != null && a[0] >= 0 && a[1] < hi) {
                    hi = a[1];
                }
                return new long[] { 0, hi };
            }
            return null;
        }
        if (i.op == Op.LSHR || i.op == Op.ASHR || i.op == Op.SHL) {
            Const c = i.constArg(1);
            if (c == null || a == null) {
                return null;
            }
            int sh = c.i32();
            if (i.op == Op.SHL) {
                if (sh < 0 || sh > 30) {
                    return null;
                }
                return narrow2(a[0] << sh, a[1] << sh);
            }
            if (sh < 0 || sh > 31) {
                return null;
            }
            if (i.op == Op.ASHR) {
                return new long[] { a[0] >> sh, a[1] >> sh };
            }
            if (a[0] < 0) {
                return null;
            }
            return new long[] { a[0] >> sh, a[1] >> sh };
        }
        Const dc = i.constArg(1);
        if (dc == null) {
            return null;
        }
        int d = dc.i32();
        if (d == 0) {
            return null;
        }
        long ad = Math.abs((long) d);
        boolean div = i.op == Op.SDIV || i.op == Op.UDIV;
        boolean rem = i.op == Op.SREM || i.op == Op.UREM;
        if (!div && !rem) {
            return null;
        }
        if (a == null) {
            return rem ? narrow2(-(ad - 1), ad - 1) : null;
        }
        if (a[0] >= 0) {
            if (d > 0) {
                return div ? narrow2(a[0] / ad, a[1] / ad) : new long[] { 0, ad - 1 };
            }
            return rem ? new long[] { 0, ad - 1 } : null;
        }
        if (a[1] <= 0) {
            if (d > 0) {
                return div ? narrow2(a[0] / ad, a[1] / ad) : narrow2(-(ad - 1), 0);
            }
            return rem ? narrow2(-(ad - 1), 0) : null;
        }
        return rem ? narrow2(-(ad - 1), ad - 1) : null;
    }

    /**
     * Interval transfer function for clamp / min / max {@code select} patterns:
     * <ul>
     *   <li>{@code max(x, K)} -> {@code [K, Integer.MAX_VALUE]}</li>
     *   <li>{@code min(x, K)} -> {@code [Integer.MIN_VALUE, K]}</li>
     *   <li>2-sided clamp {@code (x > HI) ? HI : max(x, LO)} (with {@code LO <= HI})
     *       -> {@code [LO, HI]}</li>
     * </ul>
     */
    private static boolean isI32OrVec(Ty ty) {
        return ty == Ty.I32 || (ty != null && ty.isVector() && ty.lane() == Ty.I32);
    }

    private long[] selectClampRange(Instr sel) {
        if (!isI32OrVec(sel.ty) || !(sel.arg(0) instanceof Instr)) {
            return null;
        }
        Instr cmp = (Instr) sel.arg(0);
        if (cmp.op != Op.ICMP || cmp.args.size() != 2 || cmp.pred == null) {
            return null;
        }
        // Normalize comparison into (var, pred, const K).
        Value var;
        String pred;
        Const kc;
        if (cmp.constArg(1) != null && isI32OrVec(cmp.constArg(1).ty)) {
            var = cmp.arg(0);
            pred = cmp.pred;
            kc = cmp.constArg(1);
        } else if (cmp.constArg(0) != null && isI32OrVec(cmp.constArg(0).ty)) {
            var = cmp.arg(1);
            pred = flipPred(cmp.pred);
            kc = cmp.constArg(0);
        } else {
            return null;
        }
        if (pred == null) {
            return null;
        }
        long k = kc.i32();
        Value tVal = sel.arg(1);
        Value fVal = sel.arg(2);
        // Helper: check if `v` equals `var` directly or is a 1-sided clamp of `var`.
        boolean isLt = "slt".equals(pred) || "sle".equals(pred);
        boolean isGt = "sgt".equals(pred) || "sge".equals(pred);
        if (!isLt && !isGt) {
            return null;
        }
        // Case A: true arm returns constant K: (var < K) ? K : fVal  or  (var > K) ? K : fVal
        if (tVal instanceof Const && isI32OrVec(tVal.ty) && ((Const) tVal).i32() == k) {
            if (isLt) {
                // var < K => K, else var >= K.
                if (fVal == var) {
                    return new long[] { k, Integer.MAX_VALUE };
                }
                long[] inner = matchClampVar(fVal, var);
                if (inner != null && inner[1] >= k) {
                    return new long[] { k, inner[1] };
                }
            } else {
                // var > K => K, else var <= K.
                if (fVal == var) {
                    return new long[] { Integer.MIN_VALUE, k };
                }
                long[] inner = matchClampVar(fVal, var);
                if (inner != null && inner[0] <= k) {
                    return new long[] { inner[0], k };
                }
            }
        }
        // Case B: false arm returns constant K: (var > K) ? tVal : K  or  (var < K) ? tVal : K
        if (fVal instanceof Const && isI32OrVec(fVal.ty) && ((Const) fVal).i32() == k) {
            if (isGt) {
                if (tVal == var) {
                    return new long[] { k, Integer.MAX_VALUE };
                }
                long[] inner = matchClampVar(tVal, var);
                if (inner != null && inner[1] >= k) {
                    return new long[] { k, inner[1] };
                }
            } else {
                if (tVal == var) {
                    return new long[] { Integer.MIN_VALUE, k };
                }
                long[] inner = matchClampVar(tVal, var);
                if (inner != null && inner[0] <= k) {
                    return new long[] { inner[0], k };
                }
            }
        }
        return null;
    }

    /** If {@code v} is a direct min/max clamp of {@code var}, returns its {@code [lo, hi]} bound. */
    private static long[] matchClampVar(Value v, Value var) {
        if (!(v instanceof Instr) || ((Instr) v).op != Op.SELECT || ((Instr) v).args.size() != 3) {
            return null;
        }
        Instr s = (Instr) v;
        if (!(s.arg(0) instanceof Instr)) {
            return null;
        }
        Instr c = (Instr) s.arg(0);
        if (c.op != Op.ICMP || c.args.size() != 2 || c.pred == null) {
            return null;
        }
        String pred;
        Const kc;
        if (c.arg(0) == var && c.constArg(1) != null && isI32OrVec(c.constArg(1).ty)) {
            pred = c.pred;
            kc = c.constArg(1);
        } else if (c.arg(1) == var && c.constArg(0) != null && isI32OrVec(c.constArg(0).ty)) {
            pred = flipPred(c.pred);
            kc = c.constArg(0);
        } else {
            return null;
        }
        if (pred == null) {
            return null;
        }
        long k = kc.i32();
        boolean isLt = "slt".equals(pred) || "sle".equals(pred);
        boolean isGt = "sgt".equals(pred) || "sge".equals(pred);
        Value t = s.arg(1);
        Value f = s.arg(2);
        if (t instanceof Const && ((Const) t).i32() == k && f == var) {
            if (isLt) {
                return new long[] { k, Integer.MAX_VALUE };
            }
            if (isGt) {
                return new long[] { Integer.MIN_VALUE, k };
            }
        }
        if (f instanceof Const && ((Const) f).i32() == k && t == var) {
            if (isGt) {
                return new long[] { k, Integer.MAX_VALUE };
            }
            if (isLt) {
                return new long[] { Integer.MIN_VALUE, k };
            }
        }
        return null;
    }

    private static String flipPred(String p) {
        switch (p) {
            case "slt": return "sgt";
            case "sle": return "sge";
            case "sgt": return "slt";
            case "sge": return "sle";
            case "eq": return "eq";
            case "ne": return "ne";
            default: return null;
        }
    }

    /** True for a header PHI or {@code PHI + const} expression (typical loop counter). */
    private static boolean isCounterExpr(Value v) {
        if (!(v instanceof Instr)) {
            return false;
        }
        Instr i = (Instr) v;
        if (i.op == Op.PHI) {
            return true;
        }
        if ((i.op == Op.ADD || i.op == Op.SUB) && i.args.size() == 2) {
            return (i.arg(0) instanceof Instr && ((Instr) i.arg(0)).op == Op.PHI && i.constArg(1) != null)
                    || (i.arg(1) instanceof Instr && ((Instr) i.arg(1)).op == Op.PHI && i.constArg(0) != null);
        }
        return false;
    }

    /**
     * A header phi that counts up from a non-negative constant is non-negative:
     * signed overflow is undefined, so the trip test keeps it below the bound.
     */
    private long[] phiRange(Instr p) {
        if (p.args.size() != 2) {
            return unionOf(p);
        }
        Block h = p.bb;
        long init = 0;
        boolean haveInit = false;
        long step = 0;
        boolean haveStep = false;
        for (int k = 0; k < p.args.size(); k++) {
            Value v = p.args.get(k);
            if (v instanceof Const && ((Const) v).ty == Ty.I32) {
                init = ((Const) v).i32();
                haveInit = true;
                continue;
            }
            // Unrolling leaves the back edge as a chain of adds (p+1+1+...);
            // sum the constants until the chain reaches the phi again.
            long acc = 0;
            Value w = v;
            int hops = 0;
            while (w != p && hops++ < 64) {
                if (!(w instanceof Instr)) {
                    w = null;
                    break;
                }
                Instr u = (Instr) w;
                if (u.op != Op.ADD) {
                    w = null;
                    break;
                }
                Const c1 = u.constArg(0);
                Const c2 = u.constArg(1);
                if (c2 != null) {
                    acc += c2.i32();
                    w = u.arg(0);
                } else if (c1 != null) {
                    acc += c1.i32();
                    w = u.arg(1);
                } else {
                    w = null;
                    break;
                }
            }
            if (w != p || haveStep) {
                return unionOf(p);
            }
            step = acc;
            haveStep = true;
        }
        if (!haveStep || !haveInit || h == null) {
            return unionOf(p);
        }
        Instr term = h.term();
        if (term != null && term.op == Op.CBR && term.args.size() == 1
                && term.arg(0) instanceof Instr) {
            Instr cmp = (Instr) term.arg(0);
            if (cmp.op == Op.ICMP && cmp.args.size() == 2 && cmp.arg(0) == p) {
                boolean upLt = "slt".equals(cmp.pred) && step > 0;
                boolean upLe = "sle".equals(cmp.pred) && step > 0;
                boolean downGt = "sgt".equals(cmp.pred) && step < 0;
                boolean downGe = "sge".equals(cmp.pred) && step < 0;
                long[] bound = range(cmp.arg(1));
                if (upLt || upLe) {
                    if (init >= 0) {
                        // The exit edge observes the final update as well.
                        long hi = bound == null ? Integer.MAX_VALUE : bound[1] + step - (upLt ? 1 : 0);
                        return narrow2(init, Math.max(init, hi));
                    }
                }
                if ((downGt || downGe) && bound != null) {
                    long lo = bound[0] + step + (downGt ? 1 : 0);
                    return narrow2(Math.min(lo, init), init);
                }
            }
        }
        // Monotonic upward counter starting >= 0 (e.g. `while (i * i <= n) i++`):
        // under no signed overflow, value is always in [init, Integer.MAX_VALUE].
        if (step > 0 && init >= 0) {
            return narrow2(init, Integer.MAX_VALUE);
        }
        return unionOf(p);
    }

    private long[] unionOf(Instr phi) {
        long lo = Long.MAX_VALUE;
        long hi = Long.MIN_VALUE;
        for (Value a : phi.args) {
            long[] r = range(a);
            if (r == null) {
                return null;
            }
            lo = Math.min(lo, r[0]);
            hi = Math.max(hi, r[1]);
        }
        return lo == Long.MAX_VALUE ? null : narrow2(lo, hi);
    }

    private static long[] narrow2(long lo, long hi) {
        if (lo < Integer.MIN_VALUE || hi > Integer.MAX_VALUE || lo > hi) {
            return null;
        }
        return new long[] { lo, hi };
    }

    private static long[] narrow(long[] r) {
        return r == null ? null : narrow2(r[0], r[1]);
    }

    /* ------------------------------------------------------------------ */
    /* Dead code elimination                                               */
    /* ------------------------------------------------------------------ */

    boolean dce(Func f) {
        return Dce.run(f);
    }

    /** Phi nodes reachable from a non-phi use; everything else is dead. */
    private static java.util.Set<Instr> livePhis(Func f) {
        java.util.Set<Instr> live = new java.util.HashSet<>();
        java.util.Deque<Instr> wl = new java.util.ArrayDeque<>();
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                if (i.op == Op.PHI) {
                    continue;
                }
                for (Value a : i.args) {
                    if (a instanceof Instr && ((Instr) a).op == Op.PHI && live.add((Instr) a)) {
                        wl.add((Instr) a);
                    }
                }
            }
        }
        while (!wl.isEmpty()) {
            Instr p = wl.poll();
            for (Value a : p.args) {
                if (a instanceof Instr && ((Instr) a).op == Op.PHI && live.add((Instr) a)) {
                    wl.add((Instr) a);
                }
            }
        }
        return live;
    }

    /* ------------------------------------------------------------------ */
    /* Control-flow simplification                                         */
    /* ------------------------------------------------------------------ */

    boolean simplifyCfg(Func f) {
        boolean any = false;
        for (int round = 0; round < 6; round++) {
            boolean changed = false;
            changed |= collapseSameTargets(f);
            changed |= foldBranches(f);
            changed |= removeUnreachable(f);
            changed |= resolveSinglePredPhis(f);
            changed |= mergeBlocks(f);
            changed |= bypassEmptyBlocks(f);
            if (!changed) {
                break;
            }
            any = true;
        }
        return any;
    }

    /**
     * Undoes pointer-walking induction for loops the vectoriser did not take.
     *
     * <p>At -O0 a walking pointer is a stack slot: every iteration loads it, adds
     * one element and stores it back. Addressing through the index instead is one
     * scaled {@code lea} against an index the loop already maintains, so on plain
     * scalar scans the pointer form measured 10 to 30 percent slower. It only pays
     * off where the vectoriser consumed it, which is exactly the case handled
     * before this pass runs.</p>
     */
    boolean unwalkPointers(Func f) {
        boolean any = false;
        Dom dom = new Dom(f);
        for (Block h : new ArrayList<>(f.blocks)) {
            if (h.ins.isEmpty()) {
                continue;
            }
            List<Instr> phis = new ArrayList<>();
            for (Instr i : h.ins) {
                if (i.op != Op.PHI) {
                    break;
                }
                phis.add(i);
            }
            List<Instr> ptrs = new ArrayList<>();
            Instr iv = null;
            for (Instr i : phis) {
                if (i.ty == Ty.PTR) {
                    ptrs.add(i);
                }
            }
            if (ptrs.isEmpty()) {
                continue;
            }
            // Loop blocks: dominated by the header and able to reach it again.
            Set<Block> loop = new HashSet<>();
            for (Block b : f.blocks) {
                if (b == h || (dom.dominates(h, b) && reaches(b, h, f))) {
                    loop.add(b);
                }
            }
            Set<Block> latches = new HashSet<>();
            for (Block b : loop) {
                Instr t = b.term();
                if (t != null && t.blocks.contains(h)) {
                    latches.add(b);
                }
            }
            if (latches.isEmpty()) {
                continue;
            }
            // A vector loop walks its pointer once per four elements and is better
            // off keeping it; only scalar loops are rewritten.
            boolean vector = false;
            for (Block b : loop) {
                for (Instr i : b.ins) {
                    if (i.ty != null && i.ty.lanes() > 1) {
                        vector = true;
                    }
                    for (Value a : i.args) {
                        if (a.ty != null && a.ty.lanes() > 1) {
                            vector = true;
                        }
                    }
                }
            }
            if (vector) {
                continue;
            }
            for (Instr p : ptrs) {
                // Every back edge advances the pointer by a constant number of
                // elements; the element touched in an iteration is then exactly the
                // one the index names, provided the index advances by the same
                // amount on that edge. An unrolled loop has several latches with
                // strides of 4 or 8, which this per-edge check covers.
                Map<Integer, Integer> strideAt = new LinkedHashMap<>();
                int initAt = -1;
                boolean shaped = true;
                for (int k = 0; k < p.blocks.size(); k++) {
                    Block from = p.blocks.get(k);
                    if (latches.contains(from)) {
                        Value v = p.args.get(k);
                        if (!(v instanceof Instr)) {
                            shaped = false;
                            break;
                        }
                        Instr g2 = (Instr) v;
                        if (g2.op != Op.GEP || g2.args.size() != 3 || g2.arg(0) != p || g2.aux == null
                                || g2.aux.kind != Ir.TK.ARRAY || g2.aux.elem != Ty.I32) {
                            shaped = false;
                            break;
                        }
                        Const c0 = g2.constArg(1);
                        Const c1 = g2.constArg(2);
                        if (c0 == null || c0.i32() != 0 || c1 == null || c1.i32() <= 0) {
                            shaped = false;
                            break;
                        }
                        strideAt.put(k, c1.i32());
                    } else {
                        if (initAt >= 0) {
                            shaped = false;
                            break;
                        }
                        initAt = k;
                    }
                }
                if (!shaped || initAt < 0) {
                    continue;
                }
                iv = null;
                for (Instr i : phis) {
                    if (i.ty != Ty.I32) {
                        continue;
                    }
                    boolean good = true;
                    for (Map.Entry<Integer, Integer> e : strideAt.entrySet()) {
                        Value b = i.args.get(e.getKey());
                        if (!(b instanceof Instr)) {
                            good = false;
                            break;
                        }
                        Instr up = (Instr) b;
                        if (up.op != Op.ADD) {
                            good = false;
                            break;
                        }
                        Const st = up.arg(0) == i ? up.constArg(1)
                                : (up.arg(1) == i ? up.constArg(0) : null);
                        if (st == null || st.i32() != e.getValue()) {
                            good = false;
                            break;
                        }
                    }
                    if (good) {
                        iv = i;
                        break;
                    }
                }
                if (iv == null) {
                    continue;
                }
                Value init = p.args.get(initAt);
                if (!(init instanceof Instr)) {
                    continue;
                }
                Instr start = (Instr) init;
                if (start.op != Op.GEP || start.args.size() != 3 || start.constArg(1) == null
                        || start.constArg(1).i32() != 0 || start.aux == null
                        || start.aux.kind != Ir.TK.ARRAY || start.aux.elem != Ty.I32) {
                    continue;
                }
                // Match index offset between pointer start and induction variable init:
                // covers both direct `a[iv]` and constant-shifted windows `a[iv + off]`.
                Value ivInit = argFrom(iv, p.blocks.get(initAt));
                Integer constOff = indexOffset(start.arg(2), iv, ivInit);
                if (constOff == null) {
                    continue;
                }
                // Allow any loop-invariant base pointer (alloca, global, param, or outer row GEP).
                Value basePtr = start.arg(0);
                if (basePtr instanceof Instr && loop.contains(((Instr) basePtr).bb)) {
                    continue;
                }
                // Only uses inside the loop, and each stepping gep must serve nothing but
                // the phi: used elsewhere it would mean the *next* element.
                boolean ok = true;
                List<Instr> users = new ArrayList<>();
                Set<Instr> steps = new HashSet<>();
                for (int k : strideAt.keySet()) {
                    steps.add((Instr) p.args.get(k));
                }
                boolean nextUsed = false;
                for (Block b : f.blocks) {
                    for (Instr i : b.ins) {
                        if (i == p || steps.contains(i)) {
                            continue;
                        }
                        for (Value a : i.args) {
                            if (a == p) {
                                if (!loop.contains(b) || i.op == Op.PHI) {
                                    ok = false;
                                }
                                users.add(i);
                                break;
                            }
                            if (steps.contains(a)) {
                                nextUsed = true;
                            }
                        }
                    }
                }
                if (!ok || nextUsed) {
                    continue;
                }
                // Materialize the indexed GEP inside each user's block (rather than the
                // header) so downstream loop unrolling clones it cleanly and clang -O0
                // avoids spilling the address across basic-block boundaries.
                Map<Block, Instr> gepByBlock = new IdentityHashMap<>();
                for (Instr u : users) {
                    Instr g = gepByBlock.get(u.bb);
                    if (g == null) {
                        Value idxVal = iv;
                        if (constOff != 0) {
                            Instr offAdd = Instr.of(Op.ADD, Ty.I32, iv, Const.i32(constOff));
                            offAdd.bb = u.bb;
                            u.bb.insertBefore(u, offAdd);
                            idxVal = offAdd;
                        }
                        g = new Instr(Op.GEP);
                        g.ty = Ty.PTR;
                        g.aux = start.aux;
                        g.pred = "inbounds";
                        g.bb = u.bb;
                        g.args.add(basePtr);
                        g.args.add(Const.i32(0));
                        g.args.add(idxVal);
                        u.bb.insertBefore(u, g);
                        gepByBlock.put(u.bb, g);
                    }
                    for (int k = 0; k < u.args.size(); k++) {
                        if (u.arg(k) == p) {
                            u.setArg(k, g);
                        }
                    }
                }
                // The phi and the stepping geps fall out with mark-sweep DCE.
                any = true;
            }
        }
        return any;
    }

    /** Returns constant offset {@code startIdx - ivInit}, or null if not a constant shift. */
    private static Integer indexOffset(Value startIdx, Value iv, Value ivInit) {
        if (startIdx == iv || startIdx == ivInit) {
            return 0;
        }
        if (startIdx instanceof Const && ivInit instanceof Const) {
            return ((Const) startIdx).i32() - ((Const) ivInit).i32();
        }
        if (startIdx instanceof Instr) {
            Instr si = (Instr) startIdx;
            if (si.op == Op.ADD && si.args.size() == 2) {
                if (si.arg(0) == ivInit && si.constArg(1) != null) {
                    return si.constArg(1).i32();
                }
                if (si.arg(1) == ivInit && si.constArg(0) != null) {
                    return si.constArg(0).i32();
                }
            }
            if (si.op == Op.SUB && si.args.size() == 2 && si.arg(0) == ivInit && si.constArg(1) != null) {
                return -si.constArg(1).i32();
            }
        }
        return null;
    }

    private static Value argFrom(Instr phi, Block from) {
        int at = phi.blocks.indexOf(from);
        return at < 0 ? null : phi.args.get(at);
    }

    /** First incoming value of a header phi (any predecessor). */
    private static Value ivStart(Instr phi) {
        return phi.args.isEmpty() ? null : phi.args.get(0);
    }

    private static boolean reaches(Block from, Block to, Func f) {
        Set<Block> seen = new HashSet<>();
        List<Block> work = new ArrayList<>();
        work.add(from);
        seen.add(from);
        while (!work.isEmpty()) {
            Block b = work.remove(work.size() - 1);
            for (Block s : b.term().blocks) {
                if (s == to) {
                    return true;
                }
                if (seen.add(s)) {
                    work.add(s);
                }
            }
        }
        return false;
    }

    private static Map<Block, List<Block>> predsOf(Func f) {
        Map<Block, List<Block>> preds = new LinkedHashMap<>();
        for (Block b : f.blocks) {
            preds.put(b, new ArrayList<>());
        }
        for (Block b : f.blocks) {
            Instr t = b.term();
            if (t == null) {
                continue;
            }
            for (Block s : t.blocks) {
                preds.get(s).add(b);
            }
        }
        return preds;
    }

    /**
     * Turns {@code br i1 %c, %x, %x} into {@code br %x}.
     *
     * <p>Both arms land in the same block, so one edge disappears and the phis of
     * the target must lose the matching entry. When the two entries carry
     * different values the branch is really a select hidden in the phi, so a
     * {@code select} takes its place; dropping an entry blindly would change the
     * result. At -O0 the branch itself costs a compare and a jump, and the double
     * entry also blocks single-predecessor phi folding in the target.</p>
     */
    private static boolean collapseSameTargets(Func f) {
        boolean any = false;
        for (Block b : f.blocks) {
            Instr t = b.term();
            if (t == null || t.op != Op.CBR || t.blocks.size() != 2) {
                continue;
            }
            Block x = t.blocks.get(0);
            if (x != t.blocks.get(1)) {
                continue;
            }
            List<Instr> fresh = new ArrayList<>();
            for (Instr phi : x.ins) {
                if (phi.op != Op.PHI) {
                    break;
                }
                int first = phi.blocks.indexOf(b);
                int second = phi.blocks.lastIndexOf(b);
                if (first < 0 || second == first) {
                    continue;
                }
                Value a = phi.args.get(first);
                Value c = phi.args.get(second);
                if (a == c) {
                    phi.blocks.remove(second);
                    phi.args.remove(second);
                    continue;
                }
                Instr sel = Instr.of(Op.SELECT, phi.ty, t.arg(0), a, c);
                sel.bb = b;
                fresh.add(sel);
                phi.blocks.remove(second);
                phi.args.remove(second);
                phi.setArg(first, sel);
            }
            if (!fresh.isEmpty()) {
                // Keep definition order ahead of the terminator.
                b.ins.addAll(b.ins.size() - 1, fresh);
            }
            Instr br = new Instr(Op.BR);
            br.blocks.add(x);
            br.bb = b;
            b.ins.set(b.ins.size() - 1, br);
            any = true;
        }
        return any;
    }

    private boolean foldBranches(Func f) {
        boolean any = false;
        for (Block b : f.blocks) {
            Instr t = b.term();
            if (t.op != Op.CBR || !(t.arg(0) instanceof Const)) {
                continue;
            }
            boolean taken = ((Const) t.arg(0)).bool();
            Block keep = t.blocks.get(taken ? 0 : 1);
            Block drop = t.blocks.get(taken ? 1 : 0);
            dropPhiEdge(drop, b);
            Instr br = new Instr(Op.BR);
            br.blocks.add(keep);
            br.bb = b;
            b.ins.set(b.ins.size() - 1, br);
            any = true;
        }
        return any;
    }

    private static void dropPhiEdge(Block target, Block from) {
        for (Instr phi : target.ins) {
            if (phi.op != Op.PHI) {
                break;
            }
            int at = phi.blocks.indexOf(from);
            if (at >= 0) {
                phi.blocks.remove(at);
                phi.args.remove(at);
            }
        }
    }

    private boolean removeUnreachable(Func f) {
        Set<Block> reachable = new HashSet<>();
        List<Block> work = new ArrayList<>();
        work.add(f.entry());
        reachable.add(f.entry());
        while (!work.isEmpty()) {
            Block b = work.remove(work.size() - 1);
            for (Block s : b.term().blocks) {
                if (reachable.add(s)) {
                    work.add(s);
                }
            }
        }
        boolean any = false;
        for (Block b : new ArrayList<>(f.blocks)) {
            if (reachable.contains(b) || b == f.entry()) {
                continue;
            }
            for (Block s : b.term().blocks) {
                dropPhiEdge(s, b);
            }
            f.blocks.remove(b);
            any = true;
        }
        return any;
    }

    private boolean resolveSinglePredPhis(Func f) {
        Map<Block, List<Block>> preds = predsOf(f);
        boolean any = false;
        for (Block b : f.blocks) {
            List<Block> ps = preds.get(b);
            if (ps.size() != 1 || ps.get(0) == b) {
                continue;
            }
            for (int k = 0; k < b.ins.size(); ) {
                Instr i = b.ins.get(k);
                if (i.op != Op.PHI) {
                    break;
                }
                Value v = i.arg(0);
                if (v == i) {
                    k++;
                    continue;
                }
                Dom.replaceAllUses(f, i, v);
                b.ins.remove(k);
                any = true;
            }
        }
        return any;
    }

    private boolean mergeBlocks(Func f) {
        Map<Block, List<Block>> preds = predsOf(f);
        boolean any = false;
        for (Block b : new ArrayList<>(f.blocks)) {
            if (b == f.entry() || !f.blocks.contains(b)) {
                continue;
            }
            List<Block> ps = preds.get(b);
            if (ps.size() != 1) {
                continue;
            }
            Block p = ps.get(0);
            if (p == b || !f.blocks.contains(p)) {
                continue;
            }
            Instr pt = p.term();
            if (pt.blocks.size() != 1 || pt.blocks.get(0) != b) {
                continue;
            }
            // Move b's instructions (minus leading phis) to the end of p.
            for (int k = 0; k < b.ins.size(); ) {
                Instr i = b.ins.get(k);
                if (i.op == Op.PHI) {
                    Value v = i.arg(0);
                    if (v != i) {
                        Dom.replaceAllUses(f, i, v);
                    }
                    b.ins.remove(k);
                } else {
                    break;
                }
            }
            Instr oldTerm = b.term();
            p.ins.remove(p.ins.size() - 1);
            for (Instr i : b.ins) {
                i.bb = p;
                p.ins.add(i);
            }
            b.ins.clear();
            for (Block s : oldTerm.blocks) {
                for (Instr phi : s.ins) {
                    if (phi.op != Op.PHI) {
                        break;
                    }
                    int at = phi.blocks.indexOf(b);
                    if (at >= 0) {
                        phi.blocks.set(at, p);
                    }
                }
            }
            f.blocks.remove(b);
            any = true;
            preds = predsOf(f);
        }
        return any;
    }

    private boolean bypassEmptyBlocks(Func f) {
        Map<Block, List<Block>> preds = predsOf(f);
        boolean any = false;
        for (Block b : new ArrayList<>(f.blocks)) {
            if (b == f.entry() || !f.blocks.contains(b)) {
                continue;
            }
            if (b.ins.size() != 1) {
                continue;
            }
            Instr t = b.term();
            if (t.op != Op.BR) {
                continue;
            }
            Block target = t.blocks.get(0);
            if (target == b) {
                continue;
            }
            List<Block> ps = preds.get(b);
            if (ps.isEmpty()) {
                continue;
            }
            boolean safe = true;
            for (Instr phi : target.ins) {
                if (phi.op != Op.PHI) {
                    break;
                }
                for (Block p : ps) {
                    if (phi.blocks.contains(p)) {
                        safe = false;
                    }
                }
            }
            if (!safe) {
                continue;
            }
            for (Block p : ps) {
                Instr pt = p.term();
                for (int k = 0; k < pt.blocks.size(); k++) {
                    if (pt.blocks.get(k) == b) {
                        pt.blocks.set(k, target);
                    }
                }
            }
            for (Instr phi : target.ins) {
                if (phi.op != Op.PHI) {
                    break;
                }
                int at = phi.blocks.indexOf(b);
                if (at >= 0) {
                    Value v = phi.args.remove(at);
                    phi.blocks.remove(at);
                    for (Block p : ps) {
                        phi.blocks.add(p);
                        phi.args.add(v);
                    }
                }
            }
            f.blocks.remove(b);
            any = true;
            preds = predsOf(f);
        }
        return any;
    }

    /* ------------------------------------------------------------------ */
    /* Induction-variable strength reduction                               */
    /* ------------------------------------------------------------------ */

    boolean ivsr(Func f) {
        if (f.blocks.size() < 3) {
            return false;
        }
        Dom dom = new Dom(f);
        boolean any = false;
        int rounds = 0;
        while (rounds++ < 8) {
            boolean changed = false;
            for (Dom.Loop loop : dom.loops()) {
                IvSr pass = new IvSr(f, labelSeed++);
                boolean touched = pass.run(dom, loop);
                changed |= touched;
                any |= touched;
                if (pass.cfgChanged()) {
                    dom = new Dom(f);
                    changed = true;
                    break;
                }
            }
            if (!changed) {
                break;
            }
        }
        return any;
    }

    /* ------------------------------------------------------------------ */
    /* If conversion                                                       */
    /* ------------------------------------------------------------------ */

    /**
     * Folds a two-way diamond into straight-line code plus a {@code select}.
     *
     * <p>This exists for the vectoriser: {@code if (a[j] &gt; k) c[j] = ...;
     * else c[j] = ...;} puts four basic blocks in the loop body, and
     * {@link Vectorize} only takes single-block bodies. Both arms must be
     * branch-free, free of calls and of side effects other than one trailing
     * store, and the two stores must write the same address, so the merged block
     * performs exactly one store. A load is only speculated when the other arm
     * loads the same address with the same type: then the read happens on either
     * path anyway and nothing touches memory the program would not have read.</p>
     */
    boolean ifConvert(Func f) {
        if (f.blocks.size() < 2) {
            return false;
        }
        analyzeRanges(f);
        boolean any = false;
        // Iterate up to 10 times so multi-level pure decision trees (e.g.
        // inlined classifiers or 2-sided clamps) collapse bottom-up cleanly.
        for (int iter = 0; iter < 10; iter++) {
            boolean changed = false;
            for (Block b : new ArrayList<>(f.blocks)) {
                if (!f.blocks.contains(b) || !convertDiamond(f, b)) {
                    continue;
                }
                changed = true;
                any = true;
            }
            if (!changed) {
                break;
            }
            simplifyCfg(f);
        }
        return any;
    }

    private boolean convertDiamond(Func f, Block b) {
        Instr t = b.term();
        if (t == null || t.op != Op.CBR || t.blocks.size() != 2) {
            return false;
        }
        if (convertShortCircuit(f, b, t)) {
            return true;
        }
        if (foldPureTreeNode(f, b, t)) {
            return true;
        }
        Block bt = t.blocks.get(0);
        Block be = t.blocks.get(1);
        if (bt == be || !f.blocks.contains(bt) || !f.blocks.contains(be)) {
            return false;
        }
        Map<Block, List<Block>> preds = predsOf(f);
        if (!singlePredFrom(preds, bt, b) || !singlePredFrom(preds, be, b)) {
            return false;
        }
        Instr tt = bt.term();
        Instr te = be.term();
        if (tt == null || te == null || tt.op != Op.BR || te.op != Op.BR
                || tt.blocks.size() != 1 || te.blocks.size() != 1) {
            return false;
        }
        Block join = tt.blocks.get(0);
        if (join != te.blocks.get(0)) {
            return false;
        }
        List<Block> pj = preds.get(join);
        if (pj == null || pj.size() != 2 || !pj.contains(bt) || !pj.contains(be)) {
            return false;
        }

        List<Instr> at = arm(bt);
        List<Instr> ae = arm(be);
        Instr st = singleStore(at);
        Instr se = singleStore(ae);
        if ((st == null) != (se == null)) {
            return false;
        }
        if (st != null && (!addrKey(st.arg(1)).equals(addrKey(se.arg(1)))
                || st.arg(0).ty != se.arg(0).ty)) {
            return false;
        }
        Set<String> bLoads = loadKeys(arm(b));
        Set<String> lt = loadKeys(at);
        Set<String> le = loadKeys(ae);
        boolean noArmLoads = lt.isEmpty() && le.isEmpty();
        lt.addAll(bLoads);
        le.addAll(bLoads);
        if (!pureArm(at, st, le) || !pureArm(ae, se, lt)) {
            return false;
        }
        int budget = (st == null && se == null && noArmLoads)
                ? ifConvMaxCost * 3 : ifConvMaxCost;
        if (armCost(at, st) + armCost(ae, se) > budget) {
            return false;
        }

        List<Instr> phis = new ArrayList<>();
        List<Value> fromThen = new ArrayList<>();
        List<Value> fromElse = new ArrayList<>();
        for (Instr p : join.ins) {
            if (p.op != Op.PHI) {
                break;
            }
            Value vt = argFrom(p, bt);
            Value ve = argFrom(p, be);
            if (vt == null || ve == null || p.ty == null) {
                return false;
            }
            phis.add(p);
            fromThen.add(vt);
            fromElse.add(ve);
        }
        if (at.isEmpty() && ae.isEmpty()) {
            return false;
        }

        Value cond = t.arg(0);
        b.ins.remove(b.ins.size() - 1);
        for (Instr i : at) {
            if (i != st) {
                i.bb = b;
                b.ins.add(i);
            }
        }
        for (Instr i : ae) {
            if (i != se) {
                i.bb = b;
                b.ins.add(i);
            }
        }
        if (st != null) {
            Instr sel = Instr.of(Op.SELECT, st.arg(0).ty, cond, st.arg(0), se.arg(0));
            sel.bb = b;
            b.ins.add(sel);
            Instr store = new Instr(Op.STORE);
            store.bb = b;
            store.args.add(sel);
            store.args.add(st.arg(1));
            b.ins.add(store);
        }
        List<Instr> sels = new ArrayList<>();
        for (int k = 0; k < phis.size(); k++) {
            Instr sel = Instr.of(Op.SELECT, phis.get(k).ty, cond, fromThen.get(k), fromElse.get(k));
            sel.bb = b;
            b.ins.add(sel);
            sels.add(sel);
        }
        Instr br = new Instr(Op.BR);
        br.bb = b;
        br.blocks.add(join);
        b.ins.add(br);

        f.blocks.remove(bt);
        f.blocks.remove(be);
        for (int k = 0; k < phis.size(); k++) {
            Instr p = phis.get(k);
            Dom.replaceAllUses(f, p, sels.get(k));
            join.ins.remove(p);
        }
        return true;
    }

    /**
     * Folds a diamond whose else edge goes straight to the join, which is how the
     * frontend lowers {@code &&}, {@code ||} and a one-armed {@code if}.
     *
     * <p>The arm's values become a {@code select} against the value flowing in
     * from the branch block, so a short-circuit boolean collapses to a single
     * block. A one-armed store needs the destination read back, and that read is
     * only allowed when range analysis proves the index stays inside an alloca'd
     * array: otherwise the scalar loop would touch memory it never had to.</p>
     */
    /**
     * Generalized bottom-up tree/DAG if-conversion for pure value-producing
     * decision trees targeting a (possibly multi-predecessor) merge block
     * {@code join} (such as inlined multi-return classifiers or nested
     * {@code if / else if} chains).
     *
     * <p>Handles two canonical bottom-up reductions on {@code b: cbr c, T, F}:</p>
     * <ol>
     *   <li><b>Triangle into multi-pred merge</b>: one edge jumps directly to
     *       {@code join}, while the other enters a single-pred pure block
     *       {@code arm} ending in {@code br join}.</li>
     *   <li><b>Diamond into multi-pred merge</b>: both {@code T} and {@code F}
     *       are distinct single-pred pure blocks ending in {@code br join}.</li>
     * </ol>
     * <p>In both cases the pure arm(s) are hoisted into {@code b}, each PHI in
     * {@code join} merges its two incoming values via {@code select}, and
     * {@code b} becomes an unconditional {@code br join} leaf for the next
     * bottom-up iteration.</p>
     */
    private boolean foldPureTreeNode(Func f, Block b, Instr t) {
        Block bt = t.blocks.get(0);
        Block be = t.blocks.get(1);
        if (bt == be || !f.blocks.contains(bt) || !f.blocks.contains(be)) {
            return false;
        }
        Map<Block, List<Block>> preds = predsOf(f);
        Set<String> bLoads = loadKeys(arm(b));
        Value cond = t.arg(0);

        // Case 1: Triangle into a multi-predecessor merge block `join`.
        for (int armSide = 0; armSide < 2; armSide++) {
            Block armBlk = armSide == 0 ? bt : be;
            Block join = armSide == 0 ? be : bt;
            boolean armIsTrue = (armSide == 0);
            if (!singlePredFrom(preds, armBlk, b)) {
                continue;
            }
            Instr atTerm = armBlk.term();
            if (atTerm == null || atTerm.op != Op.BR || atTerm.blocks.size() != 1
                    || atTerm.blocks.get(0) != join) {
                continue;
            }
            List<Block> pj = preds.get(join);
            if (pj == null || pj.size() <= 2) {
                // 2-pred triangles are handled by convertShortCircuit (including stores).
                continue;
            }
            List<Instr> armIns = arm(armBlk);
            if (!pureArm(armIns, null, bLoads) || armCost(armIns, null) > ifConvMaxCost * 2) {
                continue;
            }
            List<Instr> phis = new ArrayList<>();
            List<Value> fromArm = new ArrayList<>();
            List<Value> fromB = new ArrayList<>();
            boolean ok = true;
            for (Instr p : join.ins) {
                if (p.op != Op.PHI) {
                    break;
                }
                Value va = argFrom(p, armBlk);
                Value vb = argFrom(p, b);
                if (va == null || vb == null || p.ty == null) {
                    ok = false;
                    break;
                }
                phis.add(p);
                fromArm.add(va);
                fromB.add(vb);
            }
            if (!ok || phis.isEmpty()) {
                continue;
            }
            b.ins.remove(b.ins.size() - 1);
            for (Instr ins : armIns) {
                ins.bb = b;
                b.ins.add(ins);
            }
            for (int k = 0; k < phis.size(); k++) {
                Instr p = phis.get(k);
                Instr sel = Instr.of(Op.SELECT, p.ty, cond,
                        armIsTrue ? fromArm.get(k) : fromB.get(k),
                        armIsTrue ? fromB.get(k) : fromArm.get(k));
                sel.bb = b;
                b.ins.add(sel);
                int atB = p.blocks.indexOf(b);
                p.args.set(atB, sel);
                int atArm = p.blocks.indexOf(armBlk);
                p.blocks.remove(atArm);
                p.args.remove(atArm);
            }
            Instr br = new Instr(Op.BR);
            br.bb = b;
            br.blocks.add(join);
            b.ins.add(br);
            f.blocks.remove(armBlk);
            return true;
        }

        // Case 2: Pure diamond into a multi-predecessor merge block `join`.
        if (!singlePredFrom(preds, bt, b) || !singlePredFrom(preds, be, b)) {
            return false;
        }
        Instr tt = bt.term();
        Instr te = be.term();
        if (tt == null || te == null || tt.op != Op.BR || te.op != Op.BR
                || tt.blocks.size() != 1 || te.blocks.size() != 1) {
            return false;
        }
        Block join = tt.blocks.get(0);
        if (join != te.blocks.get(0)) {
            return false;
        }
        List<Block> pj = preds.get(join);
        if (pj == null || pj.size() <= 2 || pj.contains(b)) {
            return false;
        }
        List<Instr> at = arm(bt);
        List<Instr> ae = arm(be);
        if (!pureArm(at, null, bLoads) || !pureArm(ae, null, bLoads)) {
            return false;
        }
        if (armCost(at, null) + armCost(ae, null) > ifConvMaxCost * 4) {
            return false;
        }
        List<Instr> phis = new ArrayList<>();
        List<Value> fromT = new ArrayList<>();
        List<Value> fromE = new ArrayList<>();
        for (Instr p : join.ins) {
            if (p.op != Op.PHI) {
                break;
            }
            Value vt = argFrom(p, bt);
            Value ve = argFrom(p, be);
            if (vt == null || ve == null || p.ty == null) {
                return false;
            }
            phis.add(p);
            fromT.add(vt);
            fromE.add(ve);
        }
        if (phis.isEmpty()) {
            return false;
        }
        b.ins.remove(b.ins.size() - 1);
        for (Instr ins : at) {
            ins.bb = b;
            b.ins.add(ins);
        }
        for (Instr ins : ae) {
            ins.bb = b;
            b.ins.add(ins);
        }
        for (int k = 0; k < phis.size(); k++) {
            Instr p = phis.get(k);
            Instr sel = Instr.of(Op.SELECT, p.ty, cond, fromT.get(k), fromE.get(k));
            sel.bb = b;
            b.ins.add(sel);
            int atT = p.blocks.indexOf(bt);
            p.blocks.set(atT, b);
            p.args.set(atT, sel);
            int atE = p.blocks.indexOf(be);
            p.blocks.remove(atE);
            p.args.remove(atE);
        }
        Instr br = new Instr(Op.BR);
        br.bb = b;
        br.blocks.add(join);
        b.ins.add(br);
        f.blocks.remove(bt);
        f.blocks.remove(be);
        return true;
    }

    private boolean convertShortCircuit(Func f, Block b, Instr t) {
        // Check both orientations: (true -> arm, false -> join) and mirrored (true -> join, false -> arm).
        if (tryOneArm(f, b, t, true)) {
            return true;
        }
        return tryOneArm(f, b, t, false);
    }

    private boolean tryOneArm(Func f, Block b, Instr t, boolean armIsTrue) {
        Block armBlk = t.blocks.get(armIsTrue ? 0 : 1);
        Block join = t.blocks.get(armIsTrue ? 1 : 0);
        if (armBlk == join || !f.blocks.contains(armBlk) || !f.blocks.contains(join)) {
            return false;
        }
        Map<Block, List<Block>> preds = predsOf(f);
        if (!singlePredFrom(preds, armBlk, b)) {
            return false;
        }
        Instr tt = armBlk.term();
        if (tt == null || tt.op != Op.BR || tt.blocks.size() != 1 || tt.blocks.get(0) != join) {
            return false;
        }
        List<Block> pj = preds.get(join);
        if (pj == null || pj.size() != 2 || !pj.contains(armBlk) || !pj.contains(b)) {
            return false;
        }
        List<Instr> at = arm(armBlk);
        Instr st = singleStore(at);
        Set<String> before = loadKeys(arm(b));
        if (!pureArm(at, st, before)) {
            return false;
        }
        if (armCost(at, st) > ifConvMaxCost) {
            return false;
        }
        Value preloaded = st != null ? findRecentLoad(b, st.arg(1), st.arg(0).ty) : null;
        if (st != null && preloaded == null && !readableAddr(st.arg(1))) {
            return false;
        }
        List<Instr> phis = new ArrayList<>();
        List<Value> fromArm = new ArrayList<>();
        List<Value> fromB = new ArrayList<>();
        for (Instr p : join.ins) {
            if (p.op != Op.PHI) {
                break;
            }
            Value va = argFrom(p, armBlk);
            Value vb = argFrom(p, b);
            if (va == null || vb == null || p.ty == null) {
                return false;
            }
            phis.add(p);
            fromArm.add(va);
            fromB.add(vb);
        }
        if (phis.isEmpty() && st == null) {
            return false;
        }

        Value cond = t.arg(0);
        b.ins.remove(b.ins.size() - 1);
        for (Instr i : at) {
            if (i != st) {
                i.bb = b;
                b.ins.add(i);
            }
        }
        if (st != null) {
            Ty ty = st.arg(0).ty;
            Value old = preloaded;
            if (old == null) {
                Instr ld = Instr.of(Op.LOAD, ty, st.arg(1));
                ld.aux = ty;
                ld.bb = b;
                b.ins.add(ld);
                old = ld;
            }
            Instr sel = Instr.of(Op.SELECT, ty, cond,
                    armIsTrue ? st.arg(0) : old,
                    armIsTrue ? old : st.arg(0));
            sel.bb = b;
            b.ins.add(sel);
            Instr store = new Instr(Op.STORE);
            store.bb = b;
            store.args.add(sel);
            store.args.add(st.arg(1));
            b.ins.add(store);
        }
        List<Instr> sels = new ArrayList<>();
        for (int k = 0; k < phis.size(); k++) {
            Instr sel = Instr.of(Op.SELECT, phis.get(k).ty, cond,
                    armIsTrue ? fromArm.get(k) : fromB.get(k),
                    armIsTrue ? fromB.get(k) : fromArm.get(k));
            sel.bb = b;
            b.ins.add(sel);
            sels.add(sel);
        }
        Instr br = new Instr(Op.BR);
        br.bb = b;
        br.blocks.add(join);
        b.ins.add(br);
        f.blocks.remove(armBlk);
        for (int k = 0; k < phis.size(); k++) {
            Instr p = phis.get(k);
            Dom.replaceAllUses(f, p, sels.get(k));
            join.ins.remove(p);
        }
        return true;
    }

    /**
     * Finds an already-executed {@code LOAD} of {@code addr} in {@code b} with no
     * intervening potentially-aliasing store or call. Reusing it avoids both a
     * speculative load and a redundant memory read during one-armed if-conversion.
     */
    private static Value findRecentLoad(Block b, Value addr, Ty ty) {
        String targetKey = addrKey(addr);
        Object targetBase = Gvn.baseObject(addr);
        for (int k = b.ins.size() - 1; k >= 0; k--) {
            Instr i = b.ins.get(k);
            if (i.op == Op.CALL) {
                return null;
            }
            if (i.op == Op.STORE) {
                if (Gvn.mayAliasBase(Gvn.baseObject(i.arg(1)), targetBase)) {
                    return null;
                }
            }
            if (i.op == Op.LOAD && i.ty.equals(ty) && addrKey(i.arg(0)).equals(targetKey)) {
                return i;
            }
        }
        return null;
    }

    /** True when reading {@code addr} unconditionally stays inside its alloca. */
    private boolean readableAddr(Value addr) {
        if (!(addr instanceof Instr)) {
            return false;
        }
        Instr g = (Instr) addr;
        if (g.op != Op.GEP || g.args.size() != 3) {
            return false;
        }
        if (g.aux == null || g.aux.kind != Ir.TK.ARRAY || g.aux.elem != Ty.I32 || g.aux.len <= 0) {
            return false;
        }
        if (!(g.arg(0) instanceof Instr) || ((Instr) g.arg(0)).op != Op.ALLOCA) {
            return false;
        }
        Const zero = g.constArg(1);
        if (zero == null || zero.i32() != 0) {
            return false;
        }
        long[] r = range(g.arg(2));
        return r != null && r[0] >= 0 && r[1] <= (long) g.aux.len - 1;
    }

    private static boolean singlePredFrom(Map<Block, List<Block>> preds, Block b, Block p) {
        List<Block> ps = preds.get(b);
        return ps != null && ps.size() == 1 && ps.get(0) == p;
    }

    /** The arm's instructions without its terminator. */
    private static List<Instr> arm(Block b) {
        List<Instr> out = new ArrayList<>(b.ins);
        if (!out.isEmpty()) {
            out.remove(out.size() - 1);
        }
        return out;
    }

    /**
     * Returns the unique {@code STORE} in {@code arm} provided no {@code LOAD}
     * follows it (so sinking the store past pure arithmetic like {@code i = i + 1}
     * preserves memory ordering); otherwise returns {@code null}.
     */
    private static Instr singleStore(List<Instr> arm) {
        Instr found = null;
        for (Instr i : arm) {
            if (i.op == Op.STORE) {
                if (found != null) {
                    return null;
                }
                found = i;
            } else if (found != null && (i.op == Op.LOAD || i.op == Op.CALL)) {
                return null;
            }
        }
        return found;
    }

    private static Set<String> loadKeys(List<Instr> arm) {
        Set<String> keys = new HashSet<>();
        for (Instr i : arm) {
            if (i.op == Op.LOAD) {
                keys.add(addrKey(i.arg(0)) + "/" + i.ty);
            }
        }
        return keys;
    }

    /** True when every arm instruction may run unconditionally. */
    /**
     * Rough per-iteration price of executing an arm unconditionally. Multiplies
     * and divides dominate; everything else counts as one. Only used to decide
     * whether speculating the arm is cheaper than branching around it.
     */
    private static int armCost(List<Instr> arm, Instr store) {
        int cost = 0;
        for (Instr i : arm) {
            if (i == store) {
                continue;
            }
            switch (i.op) {
                case MUL:
                case SDIV:
                case SREM:
                case UDIV:
                case UREM:
                    cost += 4;
                    break;
                case SHL:
                case LSHR:
                case ASHR:
                    cost += 2;
                    break;
                default:
                    cost += 1;
                    break;
            }
        }
        return cost;
    }

    private static boolean pureArm(List<Instr> arm, Instr store, Set<String> otherLoads) {
        for (Instr i : arm) {
            if (i == store) {
                continue;
            }
            switch (i.op) {
                case STORE:
                case CALL:
                case PHI:
                case ALLOCA:
                case BR:
                case CBR:
                case RET:
                    return false;
                case LOAD:
                    if (!otherLoads.contains(addrKey(i.arg(0)) + "/" + i.ty)) {
                        return false;
                    }
                    break;
                default:
                    if (i.ty != null && !i.op.isSpeculatable()) {
                        return false;
                    }
                    break;
            }
        }
        return true;
    }

    /** Structural identity of an address expression, with phis compared by object. */
    private static String addrKey(Value v) {
        if (v == null) {
            return "null";
        }
        if (!(v instanceof Instr)) {
            if (v instanceof Const) {
                Const c = (Const) v;
                return "k" + c.ty + ":" + c.raw;
            }
            if (v instanceof Symbol) {
                return "g:" + ((Symbol) v).text;
            }
            return "x" + System.identityHashCode(v);
        }
        Instr i = (Instr) v;
        if (i.op == Op.GEP) {
            StringBuilder sb = new StringBuilder("gep");
            for (Value a : i.args) {
                sb.append('[').append(addrKey(a)).append(']');
            }
            sb.append(i.aux == null ? "" : i.aux.toString());
            return sb.toString();
        }
        return i.op + "#" + System.identityHashCode(i);
    }

    /* ------------------------------------------------------------------ */
    /* Loop unrolling                                                      */
    /* ------------------------------------------------------------------ */

    private final java.util.Set<Block> unrolled = new java.util.HashSet<>();

    boolean unroll(Func f) {
        if (!unrollLoops || f.blocks.size() < 3) {
            return false;
        }
        boolean any = false;
        for (int guard = 0; guard < 16; guard++) {
            analyzeRanges(f);
            Dom dom = new Dom(f);
            boolean did = false;
            for (Dom.Loop loop : dom.loops()) {
                if (unrolled.contains(loop.header)) {
                    continue;
                }
                // Widening a loop that contains another loop replicates the inner
                // one wholesale: an 8x outer body turned a 70-instruction function
                // into 583 instructions and lost 30% against the C baseline.
                boolean nested = false;
                for (Dom.Loop other : dom.loops()) {
                    if (other.header != loop.header && loop.body.contains(other.header)) {
                        nested = true;
                        break;
                    }
                }
                if (nested) {
                    continue;
                }
                int size = 0;
                for (Block b : loop.blocks) {
                    for (Instr i : b.ins) {
                        if (!i.isTerminator() && !(b == loop.header && i.op == Op.PHI)) {
                            size++;
                        }
                    }
                }
                int factor = size <= 12 ? 8 : size <= 24 ? 4 : size <= 44 ? 2 : 0;
                if (factor == 0) {
                    continue;
                }
                Unroll pass = new Unroll(f, labelSeed++);
                if (pass.run(dom, loop, factor, this::range)) {
                    unrolled.add(loop.header);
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

    /* ------------------------------------------------------------------ */
    /* Loop-invariant code motion                                          */
    /* ------------------------------------------------------------------ */

    boolean licm(Func f) {
        if (f.blocks.size() < 3) {
            return false;
        }
        boolean any = false;
        Dom dom = new Dom(f);
        for (Dom.Loop loop : dom.loops()) {
            any |= hoist(f, dom, loop);
        }
        return any;
    }

    private boolean hoist(Func f, Dom dom, Dom.Loop loop) {
        Block pre = preheader(f, dom, loop, this::unique);
        if (pre == null) {
            return false;
        }
        boolean hasCall = false;
        boolean writesUnknown = false;
        List<Object> storeBases = new ArrayList<>();
        for (Block b : loop.blocks) {
            for (Instr i : b.ins) {
                if (i.op == Op.CALL) {
                    hasCall = true;
                } else if (i.op == Op.STORE && i.args.size() == 2) {
                    Object sb = Gvn.baseObject(i.arg(1));
                    if (sb == null) {
                        writesUnknown = true;
                    } else {
                        storeBases.add(sb);
                    }
                }
            }
        }
        Set<Instr> invariant = new HashSet<>();
        boolean any = false;
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Block b : loop.blocks) {
                for (Instr i : new ArrayList<>(b.ins)) {
                    if (i.op == Op.PHI || i.isTerminator() || i.hasSideEffect()) {
                        continue;
                    }
                    boolean loadSafe = false;
                    if (i.op == Op.LOAD && !hasCall && !writesUnknown && b == loop.header) {
                        Object lb = Gvn.baseObject(i.arg(0));
                        loadSafe = true;
                        for (Object sb : storeBases) {
                            if (Gvn.mayAliasBase(lb, sb)) {
                                loadSafe = false;
                                break;
                            }
                        }
                    }
                    boolean eligible = i.op.isSpeculatable() || loadSafe;
                    if (!eligible || invariant.contains(i)) {
                        continue;
                    }
                    boolean ready = true;
                    for (Value v : i.args) {
                        if (!invariantOperand(v, loop, invariant)) {
                            ready = false;
                            break;
                        }
                    }
                    if (!ready) {
                        continue;
                    }
                    b.ins.remove(i);
                    pre.insertBefore(pre.term(), i);
                    invariant.add(i);
                    changed = true;
                    any = true;
                }
            }
        }
        return any;
    }

    private static boolean invariantOperand(Value v, Dom.Loop loop, Set<Instr> invariant) {
        if (v instanceof Instr) {
            Instr i = (Instr) v;
            if (loop.body.contains(i.bb) && !invariant.contains(i)) {
                return false;
            }
        }
        return true;
    }

    static Block preheader(Func f, Dom dom, Dom.Loop loop, java.util.function.UnaryOperator<String> namer) {
        Block header = loop.header;
        List<Block> outside = new ArrayList<>();
        for (Block p : dom.preds.get(header)) {
            if (!loop.body.contains(p)) {
                outside.add(p);
            }
        }
        if (outside.size() != 1) {
            return null;
        }
        Block p = outside.get(0);
        Instr t = p.term();
        if (t.blocks.size() == 1) {
            return p;
        }
        Block pre = new Block(f, namer.apply("pre"));
        Instr br = new Instr(Op.BR);
        br.blocks.add(header);
        pre.add(br);
        f.blocks.add(f.blocks.indexOf(header), pre);
        for (int k = 0; k < t.blocks.size(); k++) {
            if (t.blocks.get(k) == header) {
                t.blocks.set(k, pre);
            }
        }
        for (Instr phi : header.ins) {
            if (phi.op != Op.PHI) {
                break;
            }
            int at = phi.blocks.indexOf(p);
            if (at >= 0) {
                phi.blocks.set(at, pre);
            }
        }
        return pre;
    }

    private Func uniqFn;

    private String unique(String base) {
        while (true) {
            String candidate = base + "." + (labelSeed++);
            boolean taken = false;
            for (Block b : uniqFn.blocks) {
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
