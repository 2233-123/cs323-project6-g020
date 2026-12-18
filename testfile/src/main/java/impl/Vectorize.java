package impl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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
import impl.Ir.Symbol;
import impl.Ir.Ty;
import impl.Ir.Value;

/**
 * Element-wise SIMD vectorisation of the innermost counted loops.
 *
 * <p>A loop of the shape</p>
 * <pre>
 *   H:  iv = phi [start, pre], [iv+1, B]
 *       p  = phi [base, pre], [gep(p,1), B]        (one phi per array)
 *       c  = icmp slt iv, bound
 *       br c, B, exit
 *   B:  v  = load p ; ... ; store v, q ; br H
 * </pre>
 * <p>is split into a four-lane vector loop plus the original scalar loop, which
 * then handles the tail:</p>
 * <pre>
 *   pre -&gt; VH -&gt; VB -&gt; VH
 *            \-&gt; H -&gt; B -&gt; H
 * </pre>
 * <p>Only loops whose memory traffic reduces to {@code <4 x i32>} loads and
 * stores over disjoint alloca-backed arrays, with no cross-iteration
 * dependence, are touched. Everything else is left alone.</p>
 */
final class Vectorize {

    /** Lanes per vector. SSE2 is part of the x86-64 baseline, so no CPU test is needed. */
    private static final int W = 4;

    /** A/B switches used while tuning; both default to the tuned behaviour. */
    private static final boolean NO_GLOBAL = System.getenv("SPL_NO_GVEC") != null;
    private static final boolean NO_REDVEC = System.getenv("SPL_NO_REDVEC") != null;

    /**
     * Iterations a vector loop needs before it beats the scalar one it replaced.
     * The preheader, the exit test and the horizontal epilogue cost roughly two
     * vectors of work, so below three the loop is left to the scalar path.
     */
    private static final int minTrip = envInt("SPL_VMIN", 3 * W);

    private static int envInt(String key, int dflt) {
        try {
            String v = System.getenv(key);
            return v == null ? dflt : Integer.parseInt(v.trim());
        } catch (RuntimeException e) {
            return dflt;
        }
    }

    private final Func fn;
    private int labels;
    private final Map<Value, Value> splats = new IdentityHashMap<>();
    private final java.util.Set<Block> done = new java.util.HashSet<>();

    Vectorize(Func fn, int seed) {
        this.fn = fn;
        this.labels = seed;
    }

    /** True when the block already contains vector-typed values. */
    static boolean hasVector(Block b) {
        for (Instr i : b.ins) {
            if (i.ty != null && i.ty.isVector()) {
                return true;
            }
            if (i.aux != null && i.aux.isVector()) {
                return true;
            }
        }
        return false;
    }

    boolean run() {
        boolean any = false;
        for (int guard = 0; guard < 16; guard++) {
            Dom dom = new Dom(fn);
            boolean did = false;
            for (Dom.Loop loop : dom.loops()) {
                if (hasVector(loop.header)) {
                    continue;
                }
                if (tryLoop(dom, loop)) {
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

    /** True when the value transitively reads the induction variable or its update. */
    private static boolean dependsOnIv(Value v, Instr iv, Instr ivUpd) {
        Set<Value> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Value> work = new ArrayDeque<>();
        work.add(v);
        while (!work.isEmpty()) {
            Value cur = work.poll();
            if (cur == iv || cur == ivUpd) {
                return true;
            }
            if (!seen.add(cur) || !(cur instanceof Instr)) {
                continue;
            }
            for (Value a : ((Instr) cur).args) {
                if (a != null) {
                    work.add(a);
                }
            }
        }
        return false;
    }

    private static boolean no(String why) {
        if (System.getenv("SPL_DEBUG") != null) {
            System.err.println("[vec] reject: " + why);
        }
        return false;
    }

    private static void dbg(String msg) {
        if (System.getenv("SPL_DEBUG") != null) {
            System.err.println("[vec] " + msg);
        }
    }

    /* ------------------------------------------------------------------ */
    /* Pattern matching                                                    */
    /* ------------------------------------------------------------------ */

    private boolean tryLoop(Dom dom, Dom.Loop loop) {
        Block h = loop.header;
        if (done.contains(h) || loop.body.size() != 2) {
            return false;
        }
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
        if (ht == null || ht.op != Op.CBR || ht.blocks.size() != 2 || ht.blocks.get(0) != body) {
            return false;
        }
        Value cond = ht.arg(0);
        if (!(cond instanceof Instr)) {
            return false;
        }
        Instr cmp = (Instr) cond;
        if (cmp.op != Op.ICMP || cmp.ty != Ty.I1 || !cmp.bb.equals(h)) {
            return false;
        }
        String cpred = cmp.pred;
        Value ivVal = cmp.arg(0);
        Value bound = cmp.arg(1);
        if ("sgt".equals(cpred) || "sge".equals(cpred)) {
            Value tmp = ivVal;
            ivVal = bound;
            bound = tmp;
            cpred = "sgt".equals(cpred) ? "slt" : "sle";
        }
        boolean le;
        if ("slt".equals(cpred)) {
            le = false;
        } else if ("sle".equals(cpred)) {
            le = true;
        } else {
            return false;
        }
        if (!(ivVal instanceof Instr)) {
            return false;
        }
        Instr iv = (Instr) ivVal;
        if (iv.op != Op.PHI || iv.bb != h || iv.ty != Ty.I32) {
            return false;
        }
        if (bound instanceof Instr) {
            Instr b = (Instr) bound;
            if (b.bb != null && loop.body.contains(b.bb)) {
                return false;
            }
        } else if (!(bound instanceof Const)) {
            return false;
        }
        Instr bt = body.term();
        if (bt == null || bt.op != Op.BR || bt.blocks.size() != 1 || bt.blocks.get(0) != h) {
            return false;
        }

        List<Instr> phis = new ArrayList<>();
        List<Instr> ptrPhis = new ArrayList<>();
        List<Instr> accPhis = new ArrayList<>();
        for (Instr i : h.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            phis.add(i);
            if (i.ty == Ty.PTR) {
                ptrPhis.add(i);
            } else if (i != iv) {
                if (i.ty != Ty.I32) {
                    return false;
                }
                accPhis.add(i);
            }
        }
        if (ptrPhis.isEmpty()) {
            return false;
        }
        dbg("header " + h.label + " phis=" + phis.size() + " ptr=" + ptrPhis.size() + " acc=" + accPhis.size());

        // Reduction accumulators. Either one add that also produces the phi's
        // next value, or a min/max: a select whose condition compares the new
        // element against the accumulator itself.
        Map<Instr, Instr> accAdd = new LinkedHashMap<>();
        Map<Instr, Integer> accKind = new LinkedHashMap<>();
        java.util.Set<Instr> redCond = new java.util.HashSet<>();
        for (Instr a : accPhis) {
            Value lat = argFor(a, body);
            if (!(lat instanceof Instr)) {
                return false;
            }
            Instr op = (Instr) lat;
            if (op.bb != body) {
                return false;
            }
            if (op.op == Op.ADD) {
                if (op.arg(0) != a && op.arg(1) != a) {
                    return false;
                }
                if (op.arg(0) == op.arg(1)) {
                    return false;
                }
                accAdd.put(a, op);
                accKind.put(a, 0);
                continue;
            }
            int kind = classifyMinMax(op, a);
            if (kind == 0) {
                return false;
            }
            accAdd.put(a, op);
            accKind.put(a, kind);
            redCond.add((Instr) op.arg(0));
        }
        dbg("  acc ok");

        Value upd = argFor(iv, body);
        if (!(upd instanceof Instr)) {
            return false;
        }
        Instr add = (Instr) upd;
        if (add.op != Op.ADD || add.bb != body) {
            return false;
        }
        Const step = add.arg(0) == iv ? add.constArg(1)
                : (add.arg(1) == iv ? add.constArg(0) : null);
        if (step == null || step.i32() != 1) {
            return false;
        }
        dbg("  iv ok");

        Block pre = preheader(dom, loop);
        if (pre == null) {
            return false;
        }
        dbg("  pre=" + pre.label);

        // A loop that runs a handful of times cannot pay for the vector preheader
        // and the horizontal reduction that closes it. A four-trip inner loop, of
        // the shape a[i][j] with j < 4 has, is the common case. The bound alone
        // decides it: a later round sees the counter already restarted at a
        // non-constant value, so the trip count itself is not always computable.
        if (bound instanceof Const && (long) ((Const) bound).i32() + (le ? 1 : 0) < 8) {
            return no("short bound " + ((Const) bound).i32());
        }

        Map<Instr, Value> init = new LinkedHashMap<>();
        Map<Instr, Instr> updateGep = new LinkedHashMap<>();
        Map<Object, Instr> baseOwner = new LinkedHashMap<>();
        Set<Instr> sharedWriter = new HashSet<>();
        for (Instr p : ptrPhis) {
            Value lat = argFor(p, body);
            if (!(lat instanceof Instr) || ((Instr) lat).op != Op.GEP || !isSingleStep((Instr) lat, p)) {
                return false;
            }
            Value ini = argFor(p, pre);
            if (ini == null) {
                return false;
            }
            if (ini instanceof Instr && ((Instr) ini).bb != null && loop.body.contains(((Instr) ini).bb)) {
                return false;
            }
            Object base = baseSlot(ini);
            if (base == null && ptrPhis.size() == 1) {
                // A loop-carried row pointer (three-level nest) hides the object
                // behind a pointer cycle. With a single walking pointer there is
                // nothing to alias against, so its identity does not matter.
                base = new Object();
            }
            if (base == null) {
                return false;
            }
            // Two windows over one array are fine as long as nothing writes
            // through either of them: a[i] and a[i+1] read the same four-element
            // window slid by one, and the loads stay independent per lane. A
            // store into a shared array would make the lanes race with each
            // other, so such loops keep their scalar form.
            Instr owner = baseOwner.get(base);
            if (owner == null) {
                baseOwner.put(base, p);
            } else {
                sharedWriter.add(p);
                sharedWriter.add(owner);
            }
            init.put(p, ini);
            updateGep.put(p, (Instr) lat);
        }
        dbg("  ptr ok");

        // Body: straight-line, only array traffic through the pointer phis.
        Set<Instr> addrGeps = new HashSet<>(updateGep.values());
        Set<Instr> redAdds = new HashSet<>(accAdd.values());
        Map<Instr, Set<Integer>> loads = new IdentityHashMap<>();
        Map<Instr, Set<Integer>> stores = new IdentityHashMap<>();
        for (Instr i : body.ins) {
            if (i == bt || i == add || addrGeps.contains(i)) {
                continue;
            }
            if (redAdds.contains(i)) {
                for (Value a : i.args) {
                    if (!accPhis.contains(a) && a != iv && !isVectorableOperand(a, body)) {
                        return no("reduction operand " + a);
                    }
                }
                continue;
            }
            switch (i.op) {
                case LOAD: {
                    Instr base = phiOf(i.arg(0), ptrPhis);
                    if (base == null || i.ty != Ty.I32) {
                        return no("load " + i);
                    }
                    loads.computeIfAbsent(base, k -> new HashSet<>()).add(offsetOf(i.arg(0)));
                    break;
                }
                case STORE: {
                    Instr base = phiOf(i.arg(1), ptrPhis);
                    if (base == null || i.arg(0).ty != Ty.I32) {
                        return false;
                    }
                    if (sharedWriter.contains(base)) {
                        return no("store through a shared array window");
                    }
                    if (i.arg(1) instanceof Instr && ((Instr) i.arg(1)).op == Op.GEP
                            && !addrGeps.contains(i.arg(1))) {
                        return false;
                    }
                    Value sv = i.arg(0);
                    if (accPhis.contains(sv)) {
                        return false;
                    }
                    if (sv instanceof Instr && ((Instr) sv).op == Op.GEP) {
                        return false;
                    }
                    stores.computeIfAbsent(base, k -> new HashSet<>()).add(offsetOf(i.arg(1)));
                    break;
                }
                case GEP:
                    if (!addrGeps.contains(i)) {
                        return false;
                    }
                    break;
                case ALLOCA:
                case CALL:
                case PHI:
                    return false;
                default:
                    if (i.ty != null && !i.op.isSpeculatable()) {
                        return false;
                    }
                    // Scalars used by vector ops must be loop invariant; the
                    // induction variable itself has no vector counterpart.
                    for (Value a : i.args) {
                        boolean accOperand = accPhis.contains(a) && redCond.contains(i);
                        if (!isVectorableOperand(a, body) && !accOperand && a != iv) {
                            return false;
                        }
                        if (accPhis.contains(a) && !redCond.contains(i)) {
                            return false;
                        }
                    }
            }
        }
        for (Map.Entry<Instr, Set<Integer>> e : loads.entrySet()) {
            Set<Integer> s = stores.get(e.getKey());
            if (s != null && !s.equals(e.getValue())) {
                return false;
            }
        }
        for (Map.Entry<Instr, Set<Integer>> e : stores.entrySet()) {
            Set<Integer> l = loads.get(e.getKey());
            if (l != null && !l.equals(e.getValue())) {
                return false;
            }
        }
        dbg("  body ok, rewriting " + h.label);

        // Chosen before the CFG is touched: a body the clone loop cannot express
        // past that point would leave a block without a terminator behind, and a
        // malformed function costs the whole program its optimisation level.
        for (Instr i : body.ins) {
            if (i.isTerminator() || i == add || addrGeps.contains(i)) {
                continue;
            }
            if (i.op == Op.MUL || i.op == Op.LOAD || i.op == Op.STORE) {
                continue;
            }
            if (i.ty != Ty.I32 && i.ty != Ty.I1) {
                return no("no vector form: " + i.op);
            }
        }

        // A pure reduction costs exactly one horizontal add for the whole loop
        // (the lanes accumulate independently, see rewrite), so it is worth
        // vectorising just like a store-carrying loop.
        if (NO_REDVEC && !accPhis.isEmpty() && stores.isEmpty()) {
            return no("reduction only");
        }

        if (rewrite(h, body, pre, bound, le, iv, add, ptrPhis, accPhis, accAdd, accKind, init, updateGep, addrGeps)) {
            done.add(h);
            return true;
        }
        return false;
    }

    /**
     * Recognises {@code select (icmp p, x, m), a, b} as a min or max of the
     * accumulator {@code m} with the new element {@code x}: 1 for max, 2 for
     * min, 0 for anything else. Both arm orders and all four signed predicates
     * appear once the frontend and if-conversion have had a turn.
     */
    private static int classifyMinMax(Instr op, Instr acc) {
        if (op.op != Op.SELECT || op.args.size() != 3 || op.ty != Ty.I32) {
            return 0;
        }
        if (!(op.arg(0) instanceof Instr)) {
            return 0;
        }
        Instr cmp = (Instr) op.arg(0);
        if (cmp.op != Op.ICMP || cmp.ty != Ty.I1 || cmp.args.size() != 2) {
            return 0;
        }
        Value t = op.arg(1);
        Value f = op.arg(2);
        Value p = cmp.arg(0);
        Value q = cmp.arg(1);
        boolean gt = "sgt".equals(cmp.pred) || "sge".equals(cmp.pred);
        boolean lt = "slt".equals(cmp.pred) || "sle".equals(cmp.pred);
        if (!gt && !lt) {
            return 0;
        }
        Value other = t == acc ? f : t;
        if (other == acc) {
            return 0;
        }
        boolean pIsNew = p == other;
        if (!pIsNew && q != other) {
            return 0;
        }
        boolean max = t == acc ? (gt != pIsNew) : (gt == pIsNew);
        return max ? 1 : 2;
    }

    private static Value argFor(Instr phi, Block from) {
        int at = phi.blocks.indexOf(from);
        return at < 0 ? null : phi.args.get(at);
    }

    /** Operands a four-lane copy can consume directly or broadcast. */
    private static boolean isVectorableOperand(Value a, Block body) {
        if (!(a instanceof Instr)) {
            return true;
        }
        Instr ai = (Instr) a;
        if (ai.ty == Ty.PTR) {
            return false;
        }
        if (ai.bb == body) {
            switch (ai.op) {
                case GEP: case PHI: case ALLOCA: case CALL:
                    return false;
                default:
                    return !ai.isTerminator();
            }
        }
        return ai.op != Op.PHI;
    }

    /** {@code gep p, 0, 1} over the same pointer phi, inside an i32 array. */
    private static boolean isSingleStep(Instr gep, Instr phi) {
        if (gep.ty != Ty.PTR || gep.args.size() != 3 || gep.arg(0) != phi) {
            return false;
        }
        if (gep.aux == null || gep.aux.kind != Ir.TK.ARRAY || gep.aux.elem != Ty.I32) {
            return false;
        }
        Const zero = gep.constArg(1);
        Const one = gep.constArg(2);
        return zero != null && zero.i32() == 0 && one != null && one.i32() == 1;
    }

    private static Instr phiOf(Value addr, List<Instr> ptrPhis) {
        if (!(addr instanceof Instr)) {
            return null;
        }
        Instr a = (Instr) addr;
        if (a.op == Op.PHI) {
            return ptrPhis.contains(a) ? a : null;
        }
        if (a.op == Op.GEP && a.args.size() == 3 && a.constArg(1) != null
                && a.constArg(1).i32() == 0 && a.constArg(2) != null && a.arg(0) instanceof Instr) {
            if (a.aux == null || a.aux.kind != Ir.TK.ARRAY || a.aux.elem != Ty.I32) {
                return null;
            }
            Instr base = (Instr) a.arg(0);
            return base.op == Op.PHI && ptrPhis.contains(base) ? base : null;
        }
        return null;
    }

    private static int offsetOf(Value addr) {
        Instr a = (Instr) addr;
        if (a.op != Op.GEP) {
            return 0;
        }
        return a.constArg(2).i32();
    }

    /** The alloca an initial pointer of a loop phi points into. */
    /** Identity of the object a walking pointer points into: alloca or global symbol. */
    private static Object baseSlot(Value v) {
        return baseOf(v, new HashSet<Value>());
    }

    /**
     * Base object behind an initial pointer, looking through geps and phis.
     *
     * <p>A pointer into {@code a[i*n+j]} is built by walking an enclosing loop's
     * row pointer, so the inner loop's initial pointer can be a gep of a gep or
     * a phi that merges both arms of the address computation. Every incoming
     * edge has to agree on the object; otherwise the identity is unknown and the
     * loop is left alone.</p>
     */
    private static Object baseOf(Value v, Set<Value> seen) {
        if (v instanceof Symbol) {
            return NO_GLOBAL ? null : ((Symbol) v).text;
        }
        if (!(v instanceof Instr)) {
            return null;
        }
        Instr i = (Instr) v;
        if (i.op == Op.ALLOCA) {
            return i;
        }
        if (!seen.add(i)) {
            return null;
        }
        if (i.op == Op.GEP && !i.args.isEmpty()) {
            return baseOf(i.arg(0), seen);
        }
        if (i.op != Op.PHI) {
            return null;
        }
        Object result = null;
        for (Value a : i.args) {
            Object one = baseOf(a, seen);
            if (one == null || (result != null && !result.equals(one))) {
                return null;
            }
            result = one;
        }
        return result;
    }

    private Block preheader(Dom dom, Dom.Loop loop) {
        List<Block> outside = new ArrayList<>();
        for (Block p : dom.preds.get(loop.header)) {
            if (!loop.body.contains(p)) {
                outside.add(p);
            }
        }
        if (outside.size() != 1) {
            return null;
        }
        Block pre = outside.get(0);
        Instr t = pre.term();
        if (t == null || t.op != Op.BR || t.blocks.size() != 1 || t.blocks.get(0) != loop.header) {
            return null;
        }
        return pre;
    }

    /* ------------------------------------------------------------------ */
    /* Rewrite                                                             */
    /* ------------------------------------------------------------------ */

    private boolean rewrite(Block h, Block body, Block pre, Value bound, boolean le, Instr iv, Instr ivUpd,
                            List<Instr> ptrPhis, List<Instr> accPhis, Map<Instr, Instr> accAdd,
                            Map<Instr, Integer> accKind,
                            Map<Instr, Value> init,
                            Map<Instr, Instr> updateGep, Set<Instr> addrGeps) {
        splats.clear();
        Block vh = new Block(fn, unique("vhead"));
        Block vb = new Block(fn, unique("vbody"));
        Block vred = new Block(fn, unique("vred"));
        int at = fn.blocks.indexOf(pre);
        fn.blocks.add(at + 1, vh);
        fn.blocks.add(at + 2, vb);
        fn.blocks.add(at + 3, vred);

        Map<Value, Value> map = new IdentityHashMap<>();
        List<Instr> vhPhis = new ArrayList<>();
        for (Instr i : h.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            Instr np = new Instr(Op.PHI);
            np.bb = vh;
            if (i == iv) {
                np.ty = Ty.I32;
                np.args.add(argFor(iv, pre));
            } else if (i.ty == Ty.PTR) {
                np.ty = Ty.PTR;
                np.args.add(init.get(i));
            } else {
                np.ty = Ty.V4I32;
                // A summing accumulator starts at zero and the incoming scalar
                // is added back once in vred, so the lanes never see it four
                // times. A min/max starts with the incoming scalar in every
                // lane instead: there is no identity that can be added back.
                boolean acc = accPhis.contains(i);
                int kind = acc ? accKind.get(i) : 0;
                np.args.add(acc && kind == 0 ? Const.ZERO_V4I32 : splat(argFor(i, pre), pre));
            }
            np.blocks.add(pre);
            np.blocks.add(vb);
            np.args.add(null);
            vh.ins.add(np);
            map.put(i, np);
            vhPhis.add(np);
        }

        Value ivVec = map.get(iv);
        // Lane values of the induction variable, so a body may use i itself
        // (a[i] = i, b[i] = a[i] + i * k): <i, i+1, i+2, i+3>, bumped by <4,...>.
        boolean ivUsed = false;
        for (Instr i : body.ins) {
            if (i != ivUpd && i.args.contains(iv)) {
                ivUsed = true;
                break;
            }
        }
        Instr ivp = null;
        if (ivUsed) {
            Value startScalar = argFor(iv, pre);
            Value startVec = splat(startScalar, pre);
            Value offs = Const.ZERO_V4I32;
            for (int lane = 1; lane < W; lane++) {
                Instr ins = new Instr(Op.INSERTELEMENT);
                ins.ty = Ty.V4I32;
                ins.bb = pre;
                ins.args.add(offs);
                ins.args.add(Const.i32(lane));
                ins.args.add(Const.i32(lane));
                pre.insertBefore(pre.term(), ins);
                offs = ins;
            }
            Instr ivInit = Instr.of(Op.ADD, Ty.V4I32, startVec, offs);
            ivInit.bb = pre;
            pre.insertBefore(pre.term(), ivInit);
            ivp = new Instr(Op.PHI);
            ivp.ty = Ty.V4I32;
            ivp.bb = vh;
            ivp.args.add(ivInit);
            ivp.blocks.add(pre);
            ivp.args.add(null);
            ivp.blocks.add(vb);
            vh.ins.add(vhPhis.size(), ivp);
            map.put(iv, ivp);
        }
        Instr last = Instr.of(Op.ADD, Ty.I32, ivVec, Const.i32(W - 1));
        last.bb = vh;
        vh.ins.add(last);
        Instr test = new Instr(Op.ICMP);
        test.ty = Ty.I1;
        test.pred = le ? "sle" : "slt";
        test.bb = vh;
        test.args.add(last);
        test.args.add(bound);
        vh.ins.add(test);
        Instr vbr = new Instr(Op.CBR);
        vbr.bb = vh;
        vbr.args.add(test);
        vbr.blocks.add(vb);
        vbr.blocks.add(vred);
        vh.ins.add(vbr);

        // Cloned body.
        for (Instr i : body.ins) {
            if (i.isTerminator() || i == ivUpd || addrGeps.contains(i)) {
                continue;
            }
            if (i.op == Op.MUL && i.ty == Ty.I32) {
                Const lc = i.constArg(0);
                Const rc = i.constArg(1);
                Const k = lc != null ? lc : rc;
                if (k != null) {
                    Value x = value(lc != null ? i.arg(1) : i.arg(0), map, pre);
                    Value r = mulConst(vb, x, k.i32());
                    if (r != null) {
                        map.put(i, r);
                        continue;
                    }
                }
            }
            Instr n = new Instr(i.op);
            n.bb = vb;
            n.pred = i.pred;
            if (i.op == Op.LOAD) {
                n.ty = Ty.V4I32;
                n.aux = Ty.V4I32;
                n.args.add(addr(i.arg(0), map, pre));
            } else if (i.op == Op.STORE) {
                n.args.add(value(i.arg(0), map, pre));
                n.args.add(addr(i.arg(1), map, pre));
            } else {
                n.ty = i.ty == null ? null : vecType(i.ty);
                if (n.ty == null) {
                    return false;
                }
                n.aux = i.aux;
                for (Value a : i.args) {
                    n.args.add(value(a, map, pre));
                }
            }
            vb.ins.add(n);
            map.put(i, n);
        }

        Instr br = new Instr(Op.BR);
        br.bb = vb;
        br.blocks.add(vh);
        vb.ins.add(br);

        for (Instr p : ptrPhis) {
            Instr g = new Instr(Op.GEP);
            g.ty = Ty.PTR;
            g.pred = "inbounds";
            g.aux = updateGep.get(p).aux;
            g.bb = vb;
            g.args.add(map.get(p));
            g.args.add(Const.i32(0));
            g.args.add(Const.i32(W));
            vb.insertBefore(br, g);
        }
        Instr bump = Instr.of(Op.ADD, Ty.I32, ivVec, Const.i32(W));
        bump.bb = vb;
        vb.insertBefore(br, bump);
        if (ivp != null) {
            Instr ivBump = Instr.of(Op.ADD, Ty.V4I32, ivp, Const.splat(Ty.V4I32, W));
            ivBump.bb = vb;
            vb.insertBefore(br, ivBump);
            ivp.setArg(1, ivBump);
        }

        int k = 0;
        for (Instr i : h.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            Instr np = vhPhis.get(k++);
            if (i == iv) {
                np.setArg(1, bump);
            } else if (i.ty == Ty.PTR) {
                Instr g = null;
                for (Instr gi : vb.ins) {
                    if (gi.op == Op.GEP && gi.arg(0) == np) {
                        g = gi;
                        break;
                    }
                }
                np.setArg(1, g);
            } else {
                np.setArg(1, map.get(accAdd.get(i)));
            }
        }

        Map<Instr, Value> reduce = new LinkedHashMap<>();
        for (Instr a : accPhis) {
            Value acc = map.get(a);
            int kind = accKind.get(a);
            Value sum = kind == 0 ? argFor(a, pre) : null;
            for (int lane = 0; lane < W; lane++) {
                Instr ex = new Instr(Op.EXTRACTELEMENT);
                ex.ty = Ty.I32;
                ex.bb = vred;
                ex.args.add(acc);
                ex.args.add(Const.i32(lane));
                vred.ins.add(ex);
                if (sum == null) {
                    sum = ex;
                } else if (kind == 0) {
                    Instr s = Instr.of(Op.ADD, Ty.I32, sum, ex);
                    s.bb = vred;
                    vred.ins.add(s);
                    sum = s;
                } else {
                    Instr c = new Instr(Op.ICMP);
                    c.ty = Ty.I1;
                    c.pred = kind == 1 ? "sgt" : "slt";
                    c.bb = vred;
                    c.args.add(sum);
                    c.args.add(ex);
                    vred.ins.add(c);
                    Instr s = Instr.of(Op.SELECT, Ty.I32, c, sum, ex);
                    s.bb = vred;
                    vred.ins.add(s);
                    sum = s;
                }
            }
            reduce.put(a, sum);
        }
        Instr rbr = new Instr(Op.BR);
        rbr.bb = vred;
        rbr.blocks.add(h);
        vred.ins.add(rbr);

        Map<Instr, Value> entryVal = new IdentityHashMap<>();
        for (Instr i : h.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            entryVal.put(i, argFor(i, pre));
        }
        for (Instr i : h.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            int idx = i.blocks.indexOf(pre);
            Value inVal = i == iv ? ivVec : map.get(i);
            i.blocks.set(idx, vred);
            i.args.set(idx, reduce.containsKey(i) ? reduce.get(i) : inVal);
        }

        // Versioning: the preheader and the horizontal epilogue cost more than
        // four elements of work, so a short trip count — the four-wide row of a
        // two-dimensional array, a three-point stencil — runs slower than the
        // scalar loop it replaced. The vector path is therefore guarded by the
        // remaining iteration count; below the threshold the loop jumps straight
        // to the scalar header through a fresh block, which keeps the header's
        // phi edges well defined.
        Value start = entryVal.get(iv);
        Value trip = bound;
        if (start == null) {
            pre.term().blocks.set(0, vh);
            return true;
        }
        Block guard = new Block(fn, unique("vguard"));
        fn.blocks.add(fn.blocks.indexOf(pre) + 1, guard);
        Instr gbr = new Instr(Op.BR);
        gbr.bb = guard;
        gbr.blocks.add(h);
        guard.ins.add(gbr);
        for (Instr i : h.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            i.blocks.add(guard);
            i.args.add(entryVal.get(i));
        }
        Instr room = Instr.of(Op.SUB, Ty.I32, trip, start);
        room.bb = pre;
        Value span = room;
        if (le) {
            Instr one = Instr.of(Op.ADD, Ty.I32, room, Const.i32(1));
            one.bb = pre;
            span = one;
        }
        Instr enough = new Instr(Op.ICMP);
        enough.ty = Ty.I1;
        enough.bb = pre;
        enough.pred = "sge";
        enough.args.add(span);
        enough.args.add(Const.i32(minTrip));
        Instr old = pre.term();
        int at2 = pre.ins.indexOf(old);
        pre.ins.remove(at2);
        pre.ins.add(at2, room);
        if (le) {
            pre.ins.add(at2 + 1, (Instr) span);
        }
        pre.ins.add(at2 + (le ? 2 : 1), enough);
        Instr pcbr = new Instr(Op.CBR);
        pcbr.bb = pre;
        pcbr.args.add(enough);
        pcbr.blocks.add(vh);
        pcbr.blocks.add(guard);
        pre.ins.add(pcbr);
        return true;
    }

    /**
     * Emits {@code x * c} for a constant multiplier as shifts and adds.
     *
     * <p>Baseline x86-64 only guarantees SSE2, which has no vector integer
     * multiply: a single {@code mul <4 x i32>} becomes a pmuludq/pshufd/
     * punpckldq sequence of eight instructions. Shifts and adds are one
     * instruction each, and recoding the multiplier in non-adjacent form keeps
     * any short sum of signed powers of two within four operations. The
     * arithmetic is identical modulo 2^32, so the result wraps exactly like the
     * multiply it replaces. Returns {@code null} when the multiplier does not
     * decompose that cheaply.</p>
     */
    private Value mulConst(Block vb, Value x, int c) {
        if (c == 0) {
            return Const.ZERO_V4I32;
        }
        if (c == 1) {
            return x;
        }
        if (c == -1) {
            Instr neg = Instr.of(Op.SUB, Ty.V4I32, Const.ZERO_V4I32, x);
            neg.bb = vb;
            vb.ins.add(neg);
            return neg;
        }
        if (c == Integer.MIN_VALUE) {
            return null;
        }
        int n = Math.abs(c);
        List<int[]> terms = new ArrayList<>();
        int shift = 0;
        while (n > 0) {
            if ((n & 1) != 0) {
                int d = (n & 3) == 3 ? -1 : 1;
                terms.add(new int[]{shift, d});
                n -= d;
                if (terms.size() > 4) {
                    return null;
                }
            }
            n >>= 1;
            shift++;
        }
        int cost = terms.size() - 1;
        for (int[] t : terms) {
            if (t[0] > 0) {
                cost++;
            }
        }
        if (c < 0) {
            cost++;
        }
        if (cost > 4) {
            return null;
        }
        int first = 0;
        for (int k = 0; k < terms.size(); k++) {
            if (terms.get(k)[1] > 0) {
                first = k;
            }
        }
        Value acc = termValue(vb, x, terms.get(first));
        for (int k = 0; k < terms.size(); k++) {
            if (k == first) {
                continue;
            }
            Value v = termValue(vb, x, terms.get(k));
            Instr op = Instr.of(terms.get(k)[1] < 0 ? Op.SUB : Op.ADD, Ty.V4I32, acc, v);
            op.bb = vb;
            vb.ins.add(op);
            acc = op;
        }
        if (c < 0) {
            Instr neg = Instr.of(Op.SUB, Ty.V4I32, Const.ZERO_V4I32, acc);
            neg.bb = vb;
            vb.ins.add(neg);
            acc = neg;
        }
        return acc;
    }

    /** One signed power-of-two term of a constant multiplier. */
    private Value termValue(Block vb, Value x, int[] term) {
        if (term[0] == 0) {
            return x;
        }
        Instr sh = Instr.of(Op.SHL, Ty.V4I32, x, Const.splat(Ty.V4I32, term[0]));
        sh.bb = vb;
        vb.ins.add(sh);
        return sh;
    }

    private static Ty vecType(Ty t) {        if (t == Ty.I32) {
            return Ty.V4I32;
        }
        if (t == Ty.I1) {
            return Ty.V4I1;
        }
        return null;
    }

    private Value addr(Value v, Map<Value, Value> map, Block pre) {
        if (v instanceof Instr) {
            Instr i = (Instr) v;
            Value m = map.get(i);
            if (m != null) {
                return m;
            }
            if (i.op == Op.GEP && i.args.size() == 3 && i.constArg(1) != null
                    && i.constArg(1).i32() == 0 && i.arg(0) instanceof Instr) {
                Value base = map.get(i.arg(0));
                if (base != null) {
                    Instr g = new Instr(Op.GEP);
                    g.ty = Ty.PTR;
                    g.pred = i.pred;
                    g.aux = i.aux;
                    g.bb = pre;
                    g.args.add(base);
                    g.args.add(i.arg(1));
                    g.args.add(i.arg(2));
                    pre.insertBefore(pre.term(), g);
                    return g;
                }
            }
        }
        return v;
    }

    private Value value(Value v, Map<Value, Value> map, Block pre) {
        Value m = map.get(v);
        if (m != null) {
            return m;
        }
        if (v instanceof Instr && ((Instr) v).ty != null && ((Instr) v).ty.isVector()) {
            return v;
        }
        Value cached = splats.get(v);
        if (cached != null) {
            return cached;
        }
        Value s = splat(v, pre);
        splats.put(v, s);
        return s;
    }

    /** Broadcasts a scalar into all lanes with a chain of insertelement instructions. */
    private Value splat(Value scalar, Block pre) {
        Value acc = Const.ZERO_V4I32;
        for (int k = 0; k < W; k++) {
            Instr ins = new Instr(Op.INSERTELEMENT);
            ins.ty = Ty.V4I32;
            ins.bb = pre;
            ins.args.add(acc);
            ins.args.add(scalar);
            ins.args.add(Const.i32(k));
            pre.insertBefore(pre.term(), ins);
            acc = ins;
        }
        return acc;
    }

    private String unique(String base) {
        while (true) {
            String candidate = base + "." + (labels++);
            boolean taken = false;
            for (Block b : fn.blocks) {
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
