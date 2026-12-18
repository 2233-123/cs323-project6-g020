package impl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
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

    /** Lanes per vector (configurable via SPL_VW: 4 = 1x SSE2, 8 = 2x SSE2 legalized). */
    private static final int W = envInt("SPL_VW", 8);
    private static final Ty V_I32 = Ty.vector(W, Ty.I32);
    private static final Ty V_I64 = Ty.vector(W, Ty.I64);
    private static final Ty V_I1 = Ty.vector(W, Ty.I1);
    private static final Const V_ZERO = Const.splat(V_I32, 0);
    private static final Const V_ZERO64 = Const.splat(V_I64, 0);

    /** A/B switches used while tuning; both default to the tuned behaviour. */
    private static final boolean NO_GLOBAL = System.getenv("SPL_NO_GVEC") != null;
    private static final boolean NO_REDVEC = System.getenv("SPL_NO_REDVEC") != null;

    /**
     * Iterations a vector loop needs before it beats the scalar one it replaced.
     */
    private static final int minTrip = envInt("SPL_VMIN", Math.max(8, 2 * W));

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

    /** Runs step-2 paired-element reduction SIMD before IvSr walks the loop. */
    boolean runPaired() {
        boolean any = false;
        for (int guard = 0; guard < 16; guard++) {
            Dom dom = new Dom(fn);
            boolean did = false;
            for (Dom.Loop loop : dom.loops()) {
                if (hasVector(loop.header)) {
                    continue;
                }
                if (tryPairedLoop(dom, loop)) {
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

    boolean run() {
        boolean any = false;
        for (int guard = 0; guard < 16; guard++) {
            Dom dom = new Dom(fn);
            boolean did = false;
            for (Dom.Loop loop : dom.loops()) {
                if (hasVector(loop.header)) {
                    continue;
                }
                if (tryLoop(dom, loop) || tryPairedLoop(dom, loop) || tryReverseLoop(dom, loop)) {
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
                if (i.ty != Ty.I32 && i.ty != Ty.I64) {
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
            if (a.ty != Ty.I32) {
                return false;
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
        Map<Object, List<Instr>> basePtrs = new LinkedHashMap<>();
        Set<Object> shiftedBases = new HashSet<>();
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
            // A third pointer may align with the first but conflict with the
            // second. Track all sibling pointers sharing a base for lag checks.
            basePtrs.computeIfAbsent(base, k -> new ArrayList<>()).add(p);
            Instr owner = baseOwner.get(base);
            if (owner == null) {
                baseOwner.put(base, p);
            } else if (!sameAlignedRowStart(init.get(owner), ini)) {
                shiftedBases.add(base);
            }
            init.put(p, ini);
            updateGep.put(p, (Instr) lat);
        }
        dbg("  ptr ok");

        // Optional stride-2 loads: a[2*iv + c] de-interleaved via two <W x i32>
        // loads and one shufflevector (e.g. even-index subsampling).
        Map<Instr, Stride2Load> stride2Loads = new IdentityHashMap<>();
        Set<Instr> stride2Helpers = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Instr i : body.ins) {
            if (i.op == Op.LOAD && i.ty == Ty.I32 && phiOf(i.arg(0), ptrPhis) == null) {
                Stride2Load s2 = matchStride2Load(i, iv, loop, body);
                if (s2 != null) {
                    stride2Loads.put(i, s2);
                    stride2Helpers.addAll(s2.helpers);
                }
            }
        }

        // Body: straight-line, only array traffic through the pointer phis
        // (plus optional read-only stride-2 loads).
        Set<Instr> addrGeps = new HashSet<>(updateGep.values());
        Set<Instr> redAdds = new HashSet<>(accAdd.values());
        Map<Instr, Set<Integer>> loads = new IdentityHashMap<>();
        Map<Instr, Set<Integer>> stores = new IdentityHashMap<>();
        for (Instr i : body.ins) {
            if (i == bt || i == add || addrGeps.contains(i) || stride2Helpers.contains(i)) {
                continue;
            }
            if (redAdds.contains(i)) {
                for (Value a : i.args) {
                    if (!accPhis.contains(a) && a != iv && !isVectorableOperand(a, h, body)) {
                        return no("reduction operand " + a);
                    }
                }
                continue;
            }
            switch (i.op) {
                case LOAD: {
                    if (stride2Loads.containsKey(i)) {
                        break;
                    }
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
                        if (!isVectorableOperand(a, h, body) && !accOperand && a != iv) {
                            return false;
                        }
                        if (accPhis.contains(a) && !redCond.contains(i)) {
                            return false;
                        }
                    }
            }
        }
        // Forward lag-distance dependence check for stores sharing an array with shifted reads:
        // allow `a[i] = f(a[i], a[i - gap])` when `wPtr` is the sole writer (offset 0) and
        // every other pointer `rPtr` on the same array is a read-only offset-0 pointer with
        // runtime-guarded lag `sext(idxW) - sext(idxR) >= W`.
        List<Value[]> lagGuards = new ArrayList<>();
        for (Object base : shiftedBases) {
            List<Instr> sibs = basePtrs.get(base);
            if (sibs == null) {
                continue;
            }
            Instr wPtr = null;
            int wCount = 0;
            for (Instr p : sibs) {
                if (stores.containsKey(p)) {
                    wPtr = p;
                    wCount++;
                }
            }
            if (wCount == 0) {
                continue; // read-only shared array: always safe
            }
            if (wCount > 1) {
                return no("multiple shifted writers to shared array");
            }
            Set<Integer> wOffs = stores.get(wPtr);
            if (wOffs.size() != 1 || !wOffs.contains(0)) {
                return no("shifted store not at offset 0");
            }
            Instr wInit = asArrayElemGep(init.get(wPtr));
            if (wInit == null) {
                return no("non-indexed shifted writer init");
            }
            Value wIdx = wInit.arg(2);
            for (Instr rPtr : sibs) {
                if (rPtr == wPtr) {
                    continue;
                }
                Set<Integer> rOffs = loads.get(rPtr);
                if (rOffs != null && (rOffs.size() != 1 || !rOffs.contains(0))) {
                    return no("shifted read not at offset 0");
                }
                Instr rInit = asArrayElemGep(init.get(rPtr));
                if (rInit == null || rInit.arg(0) != wInit.arg(0) || !wInit.aux.equals(rInit.aux)) {
                    return no("mismatched shifted read init");
                }
                Value rIdx = rInit.arg(2);
                if (wIdx instanceof Const && rIdx instanceof Const) {
                    long diff = (long) ((Const) wIdx).i32() - (long) ((Const) rIdx).i32();
                    if (diff < W) {
                        return no("static lag distance " + diff + " < " + W);
                    }
                } else {
                    lagGuards.add(new Value[]{wIdx, rIdx});
                }
            }
        }
        if (!lagGuards.isEmpty() && argFor(iv, pre) == null) {
            return no("lag guard requires known iv start");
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
            Object wBase = baseSlot(init.get(e.getKey()));
            for (Stride2Load s2 : stride2Loads.values()) {
                if (wBase == null || Gvn.mayAliasBase(wBase, s2.baseObj)) {
                    return no("stride-2 load aliases store");
                }
            }
        }
        // Ensure stride-2 address helpers are only consumed by their own stride-2 loads.
        for (Instr i : body.ins) {
            if (stride2Loads.containsKey(i) || stride2Helpers.contains(i)) {
                continue;
            }
            for (Value a : i.args) {
                if (a instanceof Instr && stride2Helpers.contains(a)) {
                    return no("stride-2 helper escapes");
                }
            }
        }
        dbg("  body ok, rewriting " + h.label);

        // Chosen before the CFG is touched: a body the clone loop cannot express
        // past that point would leave a block without a terminator behind, and a
        // malformed function costs the whole program its optimisation level.
        for (Instr i : body.ins) {
            if (i.isTerminator() || i == add || addrGeps.contains(i) || stride2Helpers.contains(i)) {
                continue;
            }
            if (i.op == Op.MUL || i.op == Op.LOAD || i.op == Op.STORE) {
                continue;
            }
            if (i.ty != Ty.I32 && i.ty != Ty.I1) {
                boolean ok64 = i.ty == Ty.I64 && (redAdds.contains(i)
                        || (i.op == Op.SEXT && i.args.size() == 1 && i.arg(0).ty == Ty.I32)
                        || i.op == Op.SELECT);
                if (!ok64) {
                    return no("no vector form: " + i.op);
                }
            }
        }

        // A pure reduction costs exactly one horizontal add for the whole loop
        // (the lanes accumulate independently, see rewrite), so it is worth
        // vectorising just like a store-carrying loop.
        if (NO_REDVEC && !accPhis.isEmpty() && stores.isEmpty()) {
            return no("reduction only");
        }

        if (rewrite(h, body, pre, bound, le, iv, add, ptrPhis, accPhis, accAdd, accKind, init, updateGep, addrGeps,
                stride2Loads, stride2Helpers, lagGuards)) {
            done.add(h);
            return true;
        }
        return false;
    }

    private static final class Stride2Load {
        final Value base;
        final Ty arrTy;
        final int offset;
        final Object baseObj;
        final List<Instr> helpers;

        Stride2Load(Value base, Ty arrTy, int offset, Object baseObj, List<Instr> helpers) {
            this.base = base;
            this.arrTy = arrTy;
            this.offset = offset;
            this.baseObj = baseObj;
            this.helpers = helpers;
        }
    }

    /** Matches {@code load (gep base, 0, 2*iv + c)} for read-only stride-2 loads. */
    private static Stride2Load matchStride2Load(Instr ld, Instr iv, Dom.Loop loop, Block body) {
        if (!(ld.arg(0) instanceof Instr)) {
            return null;
        }
        Instr g = (Instr) ld.arg(0);
        if (g.op != Op.GEP || g.bb != body || g.args.size() != 3) {
            return null;
        }
        if (g.aux == null || g.aux.kind != Ir.TK.ARRAY || g.aux.elem != Ty.I32) {
            return null;
        }
        Const z = g.constArg(1);
        if (z == null || z.i32() != 0) {
            return null;
        }
        Value base = g.arg(0);
        if (base instanceof Instr && ((Instr) base).bb != null && loop.body.contains(((Instr) base).bb)) {
            return null;
        }
        Object bo = baseSlot(base);
        if (bo == null) {
            return null;
        }
        List<Instr> helpers = new ArrayList<>();
        helpers.add(g);
        Value idx = g.arg(2);
        int off = 0;
        if (idx instanceof Instr && ((Instr) idx).op == Op.ADD && ((Instr) idx).bb == body
                && ((Instr) idx).args.size() == 2) {
            Instr add = (Instr) idx;
            Const c0 = add.constArg(0);
            Const c1 = add.constArg(1);
            if (c1 != null) {
                off = c1.i32();
                helpers.add(add);
                idx = add.arg(0);
            } else if (c0 != null) {
                off = c0.i32();
                helpers.add(add);
                idx = add.arg(1);
            } else {
                return null;
            }
        }
        if (!(idx instanceof Instr)) {
            return null;
        }
        Instr scale = (Instr) idx;
        if (scale.bb != body || scale.args.size() != 2) {
            return null;
        }
        boolean is2Iv = (scale.op == Op.SHL && scale.arg(0) == iv && scale.constArg(1) != null
                && scale.constArg(1).i32() == 1)
                || (scale.op == Op.MUL && ((scale.arg(0) == iv && scale.constArg(1) != null
                        && scale.constArg(1).i32() == 2)
                        || (scale.arg(1) == iv && scale.constArg(0) != null
                                && scale.constArg(0).i32() == 2)));
        if (!is2Iv) {
            return null;
        }
        helpers.add(scale);
        return new Stride2Load(base, g.aux, off, bo, helpers);
    }

    /* ------------------------------------------------------------------ */
    /* Step-2 paired-element reduction SIMD (e.g. a[i] & a[i+1], i += 2)  */
    /* ------------------------------------------------------------------ */

    private static final class PairedArray {
        final Value base;
        final Ty arrTy;
        boolean needEven;
        boolean needOdd;
        Instr ptrPhi;
        Value evenVec;
        Value oddVec;

        PairedArray(Value base, Ty arrTy) {
            this.base = base;
            this.arrTy = arrTy;
        }
    }

    private static final class PairedLoad {
        final PairedArray arr;
        final int parity; // 0 = a[i], 1 = a[i+1]

        PairedLoad(PairedArray arr, int parity) {
            this.arr = arr;
            this.parity = parity;
        }
    }

    /**
     * Vectorises read-only step-2 paired-element reduction loops:
     * <pre>
     *   while (i + 1 &lt; n) {        // or i &lt; n - 1, i &lt;= n - 2
     *       ... a[i] ... a[i + 1] ...
     *       i = i + 2;
     *   }
     * </pre>
     * Loads {@code 2 * W} contiguous {@code i32} elements via two {@code <W x i32>}
     * loads and de-interleaves even/odd lanes via {@code shufflevector}.
     */
    private boolean tryPairedLoop(Dom dom, Dom.Loop loop) {
        if (NO_REDVEC) {
            return false;
        }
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
        Instr bt = body.term();
        if (bt == null || bt.op != Op.BR || bt.blocks.size() != 1 || bt.blocks.get(0) != h) {
            return false;
        }
        if (!(ht.arg(0) instanceof Instr)) {
            return false;
        }
        Instr cmp = (Instr) ht.arg(0);
        if (cmp.op != Op.ICMP || cmp.ty != Ty.I1 || cmp.bb != h) {
            return false;
        }
        String cpred = cmp.pred;
        Value lhs = cmp.arg(0);
        Value bound = cmp.arg(1);
        if ("sgt".equals(cpred) || "sge".equals(cpred)) {
            Value tmp = lhs;
            lhs = bound;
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
        if (bound.ty != Ty.I32) {
            return false;
        }
        if (bound instanceof Instr && ((Instr) bound).bb != null && loop.body.contains(((Instr) bound).bb)) {
            return false;
        }
        if (!(bound instanceof Instr) && !(bound instanceof Const) && !(bound instanceof Ir.Param)) {
            return false;
        }

        // Parse lhs as `iv` (cmpOff=0) or `iv + 1` (cmpOff=1).
        Instr iv = null;
        Instr hPlus1 = null;
        int cmpOff = 0;
        if (lhs instanceof Instr && ((Instr) lhs).op == Op.PHI && ((Instr) lhs).bb == h) {
            iv = (Instr) lhs;
        } else if (lhs instanceof Instr && ((Instr) lhs).op == Op.ADD && ((Instr) lhs).bb == h
                && ((Instr) lhs).args.size() == 2) {
            Instr la = (Instr) lhs;
            if (la.arg(0) instanceof Instr && ((Instr) la.arg(0)).op == Op.PHI && ((Instr) la.arg(0)).bb == h
                    && la.constArg(1) != null && la.constArg(1).i32() == 1) {
                iv = (Instr) la.arg(0);
                hPlus1 = la;
                cmpOff = 1;
            } else if (la.arg(1) instanceof Instr && ((Instr) la.arg(1)).op == Op.PHI && ((Instr) la.arg(1)).bb == h
                    && la.constArg(0) != null && la.constArg(0).i32() == 1) {
                iv = (Instr) la.arg(1);
                hPlus1 = la;
                cmpOff = 1;
            }
        }
        if (iv == null || iv.ty != Ty.I32) {
            return false;
        }
        // Header may only contain PHIs, optional `iv + 1`, `cmp`, and `ht`.
        List<Instr> accPhis = new ArrayList<>();
        for (Instr i : h.ins) {
            if (i.op == Op.PHI) {
                if (i != iv) {
                    if (i.ty != Ty.I32 && i.ty != Ty.I64) {
                        return false;
                    }
                    accPhis.add(i);
                }
            } else if (i != cmp && i != hPlus1 && i != ht) {
                return false;
            }
        }
        if (accPhis.isEmpty()) {
            return false;
        }

        // Verify iv updates by +2 in body.
        Value ivUpdVal = argFor(iv, body);
        if (!(ivUpdVal instanceof Instr)) {
            return false;
        }
        Instr ivUpd = (Instr) ivUpdVal;
        if (ivUpd.op != Op.ADD || ivUpd.bb != body || ivUpd.args.size() != 2) {
            return false;
        }
        Const stepC = ivUpd.arg(0) == iv ? ivUpd.constArg(1) : (ivUpd.arg(1) == iv ? ivUpd.constArg(0) : null);
        if (stepC == null || stepC.i32() != 2) {
            return false;
        }

        // Classify reduction accumulators (sum i32/i64 or min/max i32).
        Map<Instr, Instr> accAdd = new LinkedHashMap<>();
        Map<Instr, Integer> accKind = new LinkedHashMap<>();
        Set<Instr> redCond = new HashSet<>();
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
                if ((op.arg(0) != a && op.arg(1) != a) || op.arg(0) == op.arg(1)) {
                    return false;
                }
                accAdd.put(a, op);
                accKind.put(a, 0);
                continue;
            }
            if (a.ty != Ty.I32) {
                return false;
            }
            int kind = classifyMinMax(op, a);
            if (kind == 0) {
                return false;
            }
            accAdd.put(a, op);
            accKind.put(a, kind);
            redCond.add((Instr) op.arg(0));
        }

        // Match read-only paired loads `a[iv]` and `a[iv + 1]`.
        List<PairedArray> arrays = new ArrayList<>();
        Map<Instr, PairedLoad> pairedLoads = new IdentityHashMap<>();
        Set<Instr> addrHelpers = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Instr> redAdds = new HashSet<>(accAdd.values());
        for (Instr i : body.ins) {
            if (i.op == Op.STORE || i.op == Op.CALL || i.op == Op.ALLOCA || i.op == Op.PHI) {
                return false;
            }
            if (i.op != Op.LOAD) {
                continue;
            }
            if (i.ty != Ty.I32) {
                return false;
            }
            Instr g = asArrayElemGep(i.arg(0));
            if (g == null || g.bb != body) {
                return false;
            }
            Value base = g.arg(0);
            if (base instanceof Instr && ((Instr) base).bb != null && loop.body.contains(((Instr) base).bb)) {
                return false;
            }
            Value idx = g.arg(2);
            int parity = -1;
            Instr idxPlus1 = null;
            if (idx == iv) {
                parity = 0;
            } else if (idx == hPlus1 && hPlus1 != null) {
                parity = 1;
            } else if (idx instanceof Instr && ((Instr) idx).op == Op.ADD && ((Instr) idx).bb == body
                    && ((Instr) idx).args.size() == 2) {
                Instr ia = (Instr) idx;
                Const oc = ia.arg(0) == iv ? ia.constArg(1) : (ia.arg(1) == iv ? ia.constArg(0) : null);
                if (oc != null && oc.i32() == 1) {
                    parity = 1;
                    idxPlus1 = ia;
                }
            }
            if (parity < 0) {
                return false;
            }
            PairedArray arr = null;
            for (PairedArray cand : arrays) {
                if (cand.base == base && cand.arrTy.equals(g.aux)) {
                    arr = cand;
                    break;
                }
            }
            if (arr == null) {
                arr = new PairedArray(base, g.aux);
                arrays.add(arr);
            }
            if (parity == 0) {
                arr.needEven = true;
            } else {
                arr.needOdd = true;
            }
            pairedLoads.put(i, new PairedLoad(arr, parity));
            addrHelpers.add(g);
            if (idxPlus1 != null) {
                addrHelpers.add(idxPlus1);
            }
        }
        if (pairedLoads.isEmpty()) {
            return false;
        }
        // Ensure all remaining body instructions are vectorizable and don't misuse iv/helpers.
        for (Instr i : body.ins) {
            if (i == bt || i == ivUpd || pairedLoads.containsKey(i) || addrHelpers.contains(i)) {
                continue;
            }
            if (i.op == Op.GEP || !i.op.isSpeculatable()) {
                return false;
            }
            if (i.ty != Ty.I32 && i.ty != Ty.I1) {
                boolean ok64 = i.ty == Ty.I64 && (redAdds.contains(i)
                        || (i.op == Op.SEXT && i.args.size() == 1 && i.arg(0).ty == Ty.I32)
                        || i.op == Op.SELECT);
                if (!ok64) {
                    return false;
                }
            }
            for (Value a : i.args) {
                if (a == iv || a == hPlus1 || a == ivUpd || addrHelpers.contains(a)) {
                    return false;
                }
                boolean accOp = accPhis.contains(a) && (redAdds.contains(i) || redCond.contains(i));
                if (!accOp && !isVectorableOperand(a, h, body)) {
                    return false;
                }
                if (accPhis.contains(a) && !redAdds.contains(i) && !redCond.contains(i)) {
                    return false;
                }
            }
        }
        // Committed: ensure dedicated BR preheader.
        Block pre = Opt.preheader(fn, dom, loop, this::unique);
        if (pre == null) {
            return false;
        }
        Instr preTerm = pre.term();
        if (preTerm == null || preTerm.op != Op.BR || preTerm.blocks.size() != 1 || preTerm.blocks.get(0) != h) {
            return false;
        }
        Value start = argFor(iv, pre);
        if (start == null) {
            return false;
        }

        // ---- Rewrite into step-(2*W) SIMD loop + scalar tail ----
        splats.clear();
        Block vpre = new Block(fn, unique("pvpre"));
        Block vh = new Block(fn, unique("pvhead"));
        Block vb = new Block(fn, unique("pvbody"));
        Block vred = new Block(fn, unique("pvred"));
        int at = fn.blocks.indexOf(pre);
        fn.blocks.add(at + 1, vpre);
        fn.blocks.add(at + 2, vh);
        fn.blocks.add(at + 3, vb);
        fn.blocks.add(at + 4, vred);
        Instr vpreBr = new Instr(Op.BR);
        vpreBr.bb = vpre;
        vpreBr.blocks.add(vh);
        vpre.ins.add(vpreBr);

        // Preheader overflow-safe 64-bit trip guard: start + 2*(W-1) + cmpOff <(/<=) bound.
        long margin = 2L * (W - 1) + cmpOff;
        Value start64 = start instanceof Const ? Const.i64(((Const) start).i32()) : Instr.of(Op.SEXT, Ty.I64, start);
        Value bound64 = bound instanceof Const ? Const.i64(((Const) bound).i32()) : Instr.of(Op.SEXT, Ty.I64, bound);
        int insAt = pre.ins.indexOf(preTerm);
        pre.ins.remove(insAt);
        if (start64 instanceof Instr) {
            ((Instr) start64).bb = pre;
            pre.ins.add(insAt++, (Instr) start64);
        }
        if (bound64 instanceof Instr) {
            ((Instr) bound64).bb = pre;
            pre.ins.add(insAt++, (Instr) bound64);
        }
        Instr last0 = Instr.of(Op.ADD, Ty.I64, start64, Const.i64(margin));
        last0.bb = pre;
        pre.ins.add(insAt++, last0);
        Instr enough = new Instr(Op.ICMP);
        enough.ty = Ty.I1;
        enough.pred = le ? "sle" : "slt";
        enough.bb = pre;
        enough.args.add(last0);
        enough.args.add(bound64);
        pre.ins.add(insAt++, enough);
        Instr pcbr = new Instr(Op.CBR);
        pcbr.bb = pre;
        pcbr.args.add(enough);
        pcbr.blocks.add(vpre);
        pcbr.blocks.add(h);
        pre.ins.add(pcbr);

        // `vh` PHIs: ivVec, accPhis, and walking ptr per unique array.
        Map<Value, Value> map = new IdentityHashMap<>();
        Instr ivVec = new Instr(Op.PHI);
        ivVec.ty = Ty.I32;
        ivVec.bb = vh;
        ivVec.args.add(start);
        ivVec.blocks.add(vpre);
        ivVec.args.add(null);
        ivVec.blocks.add(vb);
        vh.ins.add(ivVec);
        map.put(iv, ivVec);

        Map<Instr, Instr> accVecPhi = new LinkedHashMap<>();
        for (Instr a : accPhis) {
            boolean is64 = a.ty == Ty.I64;
            int kind = accKind.get(a);
            Instr np = new Instr(Op.PHI);
            np.ty = is64 ? V_I64 : V_I32;
            np.bb = vh;
            np.args.add(kind == 0 ? (is64 ? V_ZERO64 : V_ZERO) : splat(argFor(a, pre), vpre));
            np.blocks.add(vpre);
            np.args.add(null);
            np.blocks.add(vb);
            vh.ins.add(np);
            map.put(a, np);
            accVecPhi.put(a, np);
        }
        for (PairedArray arr : arrays) {
            Instr initGep = new Instr(Op.GEP);
            initGep.ty = Ty.PTR;
            initGep.pred = "inbounds";
            initGep.aux = arr.arrTy;
            initGep.bb = vpre;
            initGep.args.add(arr.base);
            initGep.args.add(Const.i32(0));
            initGep.args.add(start);
            vpre.insertBefore(vpre.term(), initGep);

            Instr pp = new Instr(Op.PHI);
            pp.ty = Ty.PTR;
            pp.bb = vh;
            pp.args.add(initGep);
            pp.blocks.add(vpre);
            pp.args.add(null);
            pp.blocks.add(vb);
            vh.ins.add(pp);
            arr.ptrPhi = pp;
        }

        // Compute overflow-safe 32-bit loop limit in `vpre`: limit32 = trunc(bound64 - margin).
        // Because `enough` guarantees `start64 + margin <= bound64` (and `start64 >= INT_MIN`),
        // `bound64 - margin` is strictly within signed i32 range `[INT_MIN, INT_MAX - margin]`.
        Instr lim64 = Instr.of(Op.SUB, Ty.I64, bound64, Const.i64(margin));
        lim64.bb = vpre;
        vpre.insertBefore(vpre.term(), lim64);
        Instr lim32 = Instr.of(Op.TRUNC, Ty.I32, lim64);
        lim32.bb = vpre;
        vpre.insertBefore(vpre.term(), lim32);

        // `vh` loop test in 32-bit: `ivVec <(/<=) limit32` (enables secondary vector unrolling).
        Instr vtest = new Instr(Op.ICMP);
        vtest.ty = Ty.I1;
        vtest.pred = le ? "sle" : "slt";
        vtest.bb = vh;
        vtest.args.add(ivVec);
        vtest.args.add(lim32);
        vh.ins.add(vtest);
        Instr vbr = new Instr(Op.CBR);
        vbr.bb = vh;
        vbr.args.add(vtest);
        vbr.blocks.add(vb);
        vbr.blocks.add(vred);
        vh.ins.add(vbr);

        // `vb`: load 2*W elements per array and deinterleave even/odd lanes.
        for (PairedArray arr : arrays) {
            Instr lo = new Instr(Op.LOAD);
            lo.ty = V_I32;
            lo.aux = V_I32;
            lo.bb = vb;
            lo.args.add(arr.ptrPhi);
            vb.ins.add(lo);

            Instr pHi = new Instr(Op.GEP);
            pHi.ty = Ty.PTR;
            pHi.pred = "inbounds";
            pHi.aux = arr.arrTy;
            pHi.bb = vb;
            pHi.args.add(arr.ptrPhi);
            pHi.args.add(Const.i32(0));
            pHi.args.add(Const.i32(W));
            vb.ins.add(pHi);

            Instr hi = new Instr(Op.LOAD);
            hi.ty = V_I32;
            hi.aux = V_I32;
            hi.bb = vb;
            hi.args.add(pHi);
            vb.ins.add(hi);

            if (arr.needEven) {
                Instr ev = new Instr(Op.SHUFFLEVECTOR);
                ev.ty = V_I32;
                ev.pred = evenShuffleMask(W);
                ev.bb = vb;
                ev.args.add(lo);
                ev.args.add(hi);
                vb.ins.add(ev);
                arr.evenVec = ev;
            }
            if (arr.needOdd) {
                Instr od = new Instr(Op.SHUFFLEVECTOR);
                od.ty = V_I32;
                od.pred = oddShuffleMask(W);
                od.bb = vb;
                od.args.add(lo);
                od.args.add(hi);
                vb.ins.add(od);
                arr.oddVec = od;
            }
        }

        // Clone body arithmetic.
        for (Instr i : body.ins) {
            if (i == bt || i == ivUpd || addrHelpers.contains(i)) {
                continue;
            }
            PairedLoad pl = pairedLoads.get(i);
            if (pl != null) {
                map.put(i, pl.parity == 0 ? pl.arr.evenVec : pl.arr.oddVec);
                continue;
            }
            if (i.op == Op.MUL && i.ty == Ty.I32) {
                Const lc = i.constArg(0);
                Const rc = i.constArg(1);
                Const k = lc != null ? lc : rc;
                if (k != null) {
                    Value x = value(lc != null ? i.arg(1) : i.arg(0), map, vpre);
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
            n.ty = i.ty == null ? null : vecType(i.ty);
            n.aux = i.aux;
            for (Value a : i.args) {
                n.args.add(value(a, map, vpre));
            }
            vb.ins.add(n);
            map.put(i, n);
        }

        // Advance ivVec and walking pointers by 2*W.
        Instr bump = Instr.of(Op.ADD, Ty.I32, ivVec, Const.i32(2 * W));
        bump.bb = vb;
        vb.ins.add(bump);
        ivVec.setArg(1, bump);
        for (PairedArray arr : arrays) {
            Instr nextP = new Instr(Op.GEP);
            nextP.ty = Ty.PTR;
            nextP.pred = "inbounds";
            nextP.aux = arr.arrTy;
            nextP.bb = vb;
            nextP.args.add(arr.ptrPhi);
            nextP.args.add(Const.i32(0));
            nextP.args.add(Const.i32(2 * W));
            vb.ins.add(nextP);
            arr.ptrPhi.setArg(1, nextP);
        }
        for (Instr a : accPhis) {
            accVecPhi.get(a).setArg(1, map.get(accAdd.get(a)));
        }
        Instr vback = new Instr(Op.BR);
        vback.bb = vb;
        vback.blocks.add(vh);
        vb.ins.add(vback);

        // `vred`: log2 horizontal reductions.
        Map<Instr, Value> reduce = new LinkedHashMap<>();
        for (Instr a : accPhis) {
            Value vec = accVecPhi.get(a);
            int kind = accKind.get(a);
            boolean is64 = a.ty == Ty.I64;
            Ty sTy = is64 ? Ty.I64 : Ty.I32;
            Ty vTy = is64 ? V_I64 : V_I32;
            Const vZero = is64 ? V_ZERO64 : V_ZERO;
            for (int step = W / 2; step >= 1; step >>= 1) {
                Instr shuf = new Instr(Op.SHUFFLEVECTOR);
                shuf.ty = vTy;
                shuf.pred = shiftShuffleMask(W, step);
                shuf.bb = vred;
                shuf.args.add(vec);
                shuf.args.add(vZero);
                vred.ins.add(shuf);
                if (kind == 0) {
                    Instr s = Instr.of(Op.ADD, vTy, vec, shuf);
                    s.bb = vred;
                    vred.ins.add(s);
                    vec = s;
                } else {
                    Instr c = new Instr(Op.ICMP);
                    c.ty = V_I1;
                    c.pred = kind == 1 ? "sgt" : "slt";
                    c.bb = vred;
                    c.args.add(vec);
                    c.args.add(shuf);
                    vred.ins.add(c);
                    Instr s = Instr.of(Op.SELECT, vTy, c, vec, shuf);
                    s.bb = vred;
                    vred.ins.add(s);
                    vec = s;
                }
            }
            Instr ex = new Instr(Op.EXTRACTELEMENT);
            ex.ty = sTy;
            ex.bb = vred;
            ex.args.add(vec);
            ex.args.add(Const.i32(0));
            vred.ins.add(ex);
            Value sum = ex;
            if (kind == 0) {
                Instr s = Instr.of(Op.ADD, sTy, argFor(a, pre), ex);
                s.bb = vred;
                vred.ins.add(s);
                sum = s;
            }
            reduce.put(a, sum);
        }
        Instr rbr = new Instr(Op.BR);
        rbr.bb = vred;
        rbr.blocks.add(h);
        vred.ins.add(rbr);

        // Rewire scalar header `h` PHIs to accept both `pre` (bypass) and `vred` (post-SIMD).
        iv.blocks.add(vred);
        iv.args.add(ivVec);
        for (Instr a : accPhis) {
            a.blocks.add(vred);
            a.args.add(reduce.get(a));
        }
        done.add(h);
        return true;
    }

    /* ------------------------------------------------------------------ */
    /* Reverse-order SIMD with runtime dependence-distance guard           */
    /* ------------------------------------------------------------------ */

    /**
     * Vectorises reverse-counted loops ({@code while (j >= bound) { ... j--; }})
     * such as 0-1 knapsack DP:
     * <pre>
     *   dp[j] = max(dp[j], dp[j - wi] + vi)
     * </pre>
     *
     * <p>Writing the {@code W} contiguous elements {@code [j - W + 1 .. j]} in
     * parallel is bit-identical to updating them from {@code j} down to
     * {@code j - W + 1} whenever every shifted read {@code dp[j - dist]} has
     * {@code dist >= W}, because the read window {@code [j - dist - W + 1 .. j - dist]}
     * is strictly disjoint from the write window {@code [j - W + 1 .. j]}.
     * A lightweight runtime guard ({@code dist >= W}) selects the SIMD path when
     * safe and falls back cleanly to the original scalar loop otherwise.</p>
     */
    private boolean tryReverseLoop(Dom dom, Dom.Loop loop) {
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
        if (!(ht.arg(0) instanceof Instr)) {
            return false;
        }
        Instr cmp = (Instr) ht.arg(0);
        if (cmp.op != Op.ICMP || cmp.ty != Ty.I1 || cmp.bb != h) {
            return false;
        }
        boolean ge;
        if ("sge".equals(cmp.pred)) {
            ge = true;
        } else if ("sgt".equals(cmp.pred)) {
            ge = false;
        } else {
            return false;
        }
        if (!(cmp.arg(0) instanceof Instr)) {
            return false;
        }
        Instr iv = (Instr) cmp.arg(0);
        Value bound = cmp.arg(1);
        if (iv.op != Op.PHI || iv.bb != h || iv.ty != Ty.I32) {
            return false;
        }
        if (bound instanceof Instr && ((Instr) bound).bb != null && loop.body.contains(((Instr) bound).bb)) {
            return false;
        }
        Instr bt = body.term();
        if (bt == null || bt.op != Op.BR || bt.blocks.size() != 1 || bt.blocks.get(0) != h) {
            return false;
        }
        Block pre = preheader(dom, loop);
        if (pre == null) {
            return false;
        }

        // Collect header phis: `iv` plus optional reverse-walking pointer phis (step -1).
        List<Instr> ptrPhis = new ArrayList<>();
        for (Instr i : h.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            if (i == iv) {
                continue;
            }
            if (i.ty == Ty.PTR) {
                ptrPhis.add(i);
            } else {
                return false;
            }
        }
        // Check `iv` decrements by 1 on the back edge.
        Value ivLat = argFor(iv, body);
        if (!(ivLat instanceof Instr)) {
            return false;
        }
        Instr ivUpd = (Instr) ivLat;
        if (ivUpd.bb != body || !isMinusOne(ivUpd, iv)) {
            return false;
        }
        Map<Instr, Instr> ptrUpd = new IdentityHashMap<>();
        Map<Instr, Value> ptrInit = new IdentityHashMap<>();
        Value firstIndex = argFor(iv, pre);
        for (Instr p : ptrPhis) {
            Value lat = argFor(p, body);
            Value ini = argFor(p, pre);
            if (!(lat instanceof Instr) || ini == null
                    || !isStepGep((Instr) lat, p, -1)
                    || (ini instanceof Instr && loop.body.contains(((Instr) ini).bb))) {
                return false;
            }
            // A stride of -1 alone does not prove that the address is a[iv].
            // A shifted read must go through the guarded index path below.
            if (!(ini instanceof Instr start) || start.op != Op.GEP || start.args.size() != 3
                    || start.constArg(1) == null || start.constArg(1).i32() != 0
                    || start.arg(2) != firstIndex) {
                return false;
            }
            ptrUpd.put(p, (Instr) lat);
            ptrInit.put(p, ini);
        }
        Set<Instr> stepGeps = new HashSet<>(ptrUpd.values());

        // Classify every memory access and body instruction.
        // AddrSpec: either a reverse-walking ptrPhi (dist == null, same lane as iv)
        // or `gep base, 0, iv` / `gep base, 0, sub(iv, invDist)`.
        class AddrSpec {
            final Instr ptrPhi; // non-null if form 1
            final Value base;   // non-null if form 2
            final Ty arrTy;     // non-null if form 2
            final Value dist;   // null => offset 0 (i.e. a[iv]); non-null => a[iv - dist]
            final Instr idxSub; // sub(iv, dist) if present
            final Object baseObj;

            AddrSpec(Instr ptrPhi, Object baseObj) {
                this.ptrPhi = ptrPhi;
                this.base = null;
                this.arrTy = null;
                this.dist = null;
                this.idxSub = null;
                this.baseObj = baseObj;
            }

            AddrSpec(Value base, Ty arrTy, Value dist, Instr idxSub, Object baseObj) {
                this.ptrPhi = null;
                this.base = base;
                this.arrTy = arrTy;
                this.dist = dist;
                this.idxSub = idxSub;
                this.baseObj = baseObj;
            }
        }

        Map<Instr, AddrSpec> memSpecs = new IdentityHashMap<>();
        Set<Instr> addrHelperIns = Collections.newSetFromMap(new IdentityHashMap<>());
        List<AddrSpec> readSpecs = new ArrayList<>();
        List<AddrSpec> writeSpecs = new ArrayList<>();

        for (Instr i : body.ins) {
            if (i == bt || i == ivUpd || stepGeps.contains(i)) {
                continue;
            }
            if (i.op == Op.LOAD || i.op == Op.STORE) {
                Value addr = i.op == Op.LOAD ? i.arg(0) : i.arg(1);
                Ty valTy = i.op == Op.LOAD ? i.ty : i.arg(0).ty;
                if (valTy != Ty.I32) {
                    return false;
                }
                AddrSpec spec = null;
                if (addr instanceof Instr && ptrPhis.contains(addr)) {
                    Object bo = Gvn.baseObject(ptrInit.get(addr));
                    if (bo == null) {
                        return false;
                    }
                    spec = new AddrSpec((Instr) addr, bo);
                } else if (addr instanceof Instr && ((Instr) addr).op == Op.GEP) {
                    Instr g = (Instr) addr;
                    if (g.args.size() != 3 || g.aux == null || g.aux.kind != Ir.TK.ARRAY || g.aux.elem != Ty.I32
                            || g.constArg(1) == null || g.constArg(1).i32() != 0) {
                        return false;
                    }
                    Value basePtr = g.arg(0);
                    if (basePtr instanceof Instr && loop.body.contains(((Instr) basePtr).bb)) {
                        return false;
                    }
                    Object bo = Gvn.baseObject(basePtr);
                    if (bo == null) {
                        return false;
                    }
                    Value idx = g.arg(2);
                    if (idx == iv) {
                        spec = new AddrSpec(basePtr, g.aux, null, null, bo);
                        addrHelperIns.add(g);
                    } else if (idx instanceof Instr && ((Instr) idx).op == Op.SUB && ((Instr) idx).args.size() == 2
                            && ((Instr) idx).arg(0) == iv) {
                        Value d = ((Instr) idx).arg(1);
                        if (d instanceof Instr && loop.body.contains(((Instr) d).bb)) {
                            return false;
                        }
                        spec = new AddrSpec(basePtr, g.aux, d, (Instr) idx, bo);
                        addrHelperIns.add(g);
                        addrHelperIns.add((Instr) idx);
                    } else {
                        return false;
                    }
                } else {
                    return false;
                }
                memSpecs.put(i, spec);
                if (i.op == Op.LOAD) {
                    readSpecs.add(spec);
                } else {
                    if (spec.dist != null) {
                        return false; // require stores to write directly at `iv`
                    }
                    writeSpecs.add(spec);
                }
            }
        }
        if (writeSpecs.isEmpty()) {
            return false;
        }
        // Validate every remaining instruction in body is vectorisable and doesn't misuse addr helpers.
        for (Instr i : body.ins) {
            if (i == bt || i == ivUpd || stepGeps.contains(i) || memSpecs.containsKey(i) || addrHelperIns.contains(i)) {
                continue;
            }
            if (i.op == Op.ALLOCA || i.op == Op.CALL || i.op == Op.PHI || i.op == Op.GEP) {
                return false;
            }
            if (!i.op.isSpeculatable() || (i.ty != Ty.I32 && i.ty != Ty.I1)) {
                return false;
            }
            for (Value a : i.args) {
                if (a == iv || !isVectorableOperand(a, h, body)) {
                    return false;
                }
            }
        }
        // Dependence analysis: any read that may alias a write must either share offset 0
        // (same element) or be a positive-distance shifted read `iv - dist` guarded by `dist >= W`.
        List<Value> guardDists = new ArrayList<>();
        for (AddrSpec w : writeSpecs) {
            for (AddrSpec r : readSpecs) {
                if (!Gvn.mayAliasBase(w.baseObj, r.baseObj)) {
                    continue;
                }
                if (r.dist == null) {
                    // Same element (e.g. dp[j] read & written): lane-independent!
                    continue;
                }
                if (!guardDists.contains(r.dist)) {
                    guardDists.add(r.dist);
                }
            }
        }
        // Multiple writes to same base at different offsets are already ruled out (all w.dist == null).

        // ---- Rewrite into guarded reverse SIMD loop + scalar remainder ----
        splats.clear();
        Block vh = new Block(fn, unique("rvhead"));
        Block vb = new Block(fn, unique("rvbody"));
        Block guard = new Block(fn, unique("rvguard"));
        int at = fn.blocks.indexOf(pre);
        fn.blocks.add(at + 1, guard);
        fn.blocks.add(at + 2, vh);
        fn.blocks.add(at + 3, vb);

        Map<Value, Value> map = new IdentityHashMap<>();
        Map<Instr, Value> entryVal = new IdentityHashMap<>();
        List<Instr> vhPhis = new ArrayList<>();
        for (Instr i : h.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            Value ini = argFor(i, pre);
            entryVal.put(i, ini);
            Instr np = new Instr(Op.PHI);
            np.ty = i.ty;
            np.bb = vh;
            np.args.add(ini);
            np.blocks.add(pre);
            np.args.add(null);
            np.blocks.add(vb);
            vh.ins.add(np);
            map.put(i, np);
            vhPhis.add(np);
        }

        Value ivVec = map.get(iv);
        // Header test: `ivVec - (W - 1) >= bound` (or `>`).
        Instr low = Instr.of(Op.SUB, Ty.I32, ivVec, Const.i32(W - 1));
        low.bb = vh;
        vh.ins.add(low);
        Instr test = new Instr(Op.ICMP);
        test.ty = Ty.I1;
        test.pred = ge ? "sge" : "sgt";
        test.bb = vh;
        test.args.add(low);
        test.args.add(bound);
        vh.ins.add(test);
        Instr vbr = new Instr(Op.CBR);
        vbr.bb = vh;
        vbr.args.add(test);
        vbr.blocks.add(vb);
        vbr.blocks.add(h);
        vh.ins.add(vbr);

        // Build vector body.
        Map<Instr, Value> vecPtrCache = new IdentityHashMap<>();
        for (Instr i : body.ins) {
            if (i == bt || i == ivUpd || stepGeps.contains(i) || addrHelperIns.contains(i)) {
                continue;
            }
            if (i.op == Op.LOAD || i.op == Op.STORE) {
                AddrSpec spec = memSpecs.get(i);
                Value vAddr;
                if (spec.ptrPhi != null) {
                    vAddr = vecPtrCache.get(spec.ptrPhi);
                    if (vAddr == null) {
                        Instr g = new Instr(Op.GEP);
                        g.ty = Ty.PTR;
                        g.pred = "inbounds";
                        g.aux = ptrUpd.get(spec.ptrPhi).aux;
                        g.bb = vb;
                        g.args.add(map.get(spec.ptrPhi));
                        g.args.add(Const.i32(0));
                        g.args.add(Const.i32(-(W - 1)));
                        vb.ins.add(g);
                        vAddr = g;
                        vecPtrCache.put(spec.ptrPhi, g);
                    }
                } else {
                    Value idxLow = low;
                    if (spec.dist != null) {
                        Instr dSub = Instr.of(Op.SUB, Ty.I32, low, spec.dist);
                        dSub.bb = vb;
                        vb.ins.add(dSub);
                        idxLow = dSub;
                    }
                    Instr g = new Instr(Op.GEP);
                    g.ty = Ty.PTR;
                    g.pred = "inbounds";
                    g.aux = spec.arrTy;
                    g.bb = vb;
                    g.args.add(spec.base);
                    g.args.add(Const.i32(0));
                    g.args.add(idxLow);
                    vb.ins.add(g);
                    vAddr = g;
                }
                if (i.op == Op.LOAD) {
                    Instr ld = new Instr(Op.LOAD);
                    ld.ty = V_I32;
                    ld.aux = V_I32;
                    ld.bb = vb;
                    ld.args.add(vAddr);
                    vb.ins.add(ld);
                    map.put(i, ld);
                } else {
                    Instr st = new Instr(Op.STORE);
                    st.bb = vb;
                    st.args.add(value(i.arg(0), map, pre));
                    st.args.add(vAddr);
                    vb.ins.add(st);
                }
                continue;
            }
            Instr n = new Instr(i.op);
            n.bb = vb;
            n.pred = i.pred;
            n.ty = vecType(i.ty);
            n.aux = i.aux;
            for (Value a : i.args) {
                n.args.add(value(a, map, pre));
            }
            vb.ins.add(n);
            map.put(i, n);
        }

        // Step induction variable and reverse pointer phis by -W.
        Instr ivNext = Instr.of(Op.SUB, Ty.I32, ivVec, Const.i32(W));
        ivNext.bb = vb;
        vb.ins.add(ivNext);
        Map<Instr, Instr> ptrNextMap = new IdentityHashMap<>();
        for (Instr p : ptrPhis) {
            Instr pg = new Instr(Op.GEP);
            pg.ty = Ty.PTR;
            pg.pred = "inbounds";
            pg.aux = ptrUpd.get(p).aux;
            pg.bb = vb;
            pg.args.add(map.get(p));
            pg.args.add(Const.i32(0));
            pg.args.add(Const.i32(-W));
            vb.ins.add(pg);
            ptrNextMap.put(p, pg);
        }
        Instr vbBr = new Instr(Op.BR);
        vbBr.bb = vb;
        vbBr.blocks.add(vh);
        vb.ins.add(vbBr);

        // Patch vh phi back edges.
        int k = 0;
        for (Instr i : h.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            Instr np = vhPhis.get(k++);
            np.setArg(1, i == iv ? ivNext : ptrNextMap.get(i));
        }

        // Guard block passes original entry values straight to scalar header `h`.
        Instr gbr = new Instr(Op.BR);
        gbr.bb = guard;
        gbr.blocks.add(h);
        guard.ins.add(gbr);

        // Rewire scalar header phis: `pre` -> `vh` (vector tail), plus `guard` (scalar bypass).
        for (Instr i : h.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            int idx = i.blocks.indexOf(pre);
            i.blocks.set(idx, vh);
            i.args.set(idx, map.get(i));
            i.blocks.add(guard);
            i.args.add(entryVal.get(i));
        }

        // Emit runtime guard in `pre`: `(start - bound [+ 1] >= minTrip) && (dist >= W ...)`.
        Instr oldTerm = pre.term();
        Value start = entryVal.get(iv);
        Instr span = Instr.of(Op.SUB, Ty.I32, start, bound);
        pre.insertBefore(oldTerm, span);
        Value trips = span;
        if (ge) {
            Instr plus1 = Instr.of(Op.ADD, Ty.I32, span, Const.i32(1));
            pre.insertBefore(oldTerm, plus1);
            trips = plus1;
        }
        Instr cond = Instr.of(Op.ICMP, Ty.I1, trips, Const.i32(minTrip));
        cond.pred = "sge";
        pre.insertBefore(oldTerm, cond);
        Value fullCond = cond;
        for (Value d : guardDists) {
            Instr dc = Instr.of(Op.ICMP, Ty.I1, d, Const.i32(W));
            dc.pred = "sge";
            pre.insertBefore(oldTerm, dc);
            Instr and = Instr.of(Op.AND, Ty.I1, fullCond, dc);
            pre.insertBefore(oldTerm, and);
            fullCond = and;
        }
        pre.ins.remove(oldTerm);
        Instr pcbr = new Instr(Op.CBR);
        pcbr.args.add(fullCond);
        pcbr.blocks.add(vh);
        pcbr.blocks.add(guard);
        pre.add(pcbr);

        done.add(h);
        return true;
    }

    private static boolean isMinusOne(Instr i, Instr iv) {
        if (i.args.size() != 2) {
            return false;
        }
        if (i.op == Op.SUB && i.arg(0) == iv && i.constArg(1) != null && i.constArg(1).i32() == 1) {
            return true;
        }
        if (i.op == Op.ADD) {
            Const c = i.arg(0) == iv ? i.constArg(1) : (i.arg(1) == iv ? i.constArg(0) : null);
            return c != null && c.i32() == -1;
        }
        return false;
    }

    private static boolean isStepGep(Instr gep, Instr phi, int stepVal) {
        if (gep.op != Op.GEP || gep.ty != Ty.PTR || gep.args.size() != 3 || gep.arg(0) != phi) {
            return false;
        }
        if (gep.aux == null || gep.aux.kind != Ir.TK.ARRAY || gep.aux.elem != Ty.I32) {
            return false;
        }
        Const zero = gep.constArg(1);
        Const step = gep.constArg(2);
        return zero != null && zero.i32() == 0 && step != null && step.i32() == stepVal;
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

    /** Operands a vector copy can consume directly or broadcast (including outer-loop PHIs). */
    private static boolean isVectorableOperand(Value a, Block header, Block body) {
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
        return ai.bb != header && (ai.ty == Ty.I32 || ai.ty == Ty.I1 || ai.ty == Ty.I64);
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

    /**
     * True when two walking pointers start at the exact same column index of
     * rows within the same 2D array (e.g. {@code dist[i][0]} and {@code dist[k][0]}).
     * Even if the two rows coincide ({@code i == k}), lane {@code j} only ever
     * touches element {@code j}, so there is zero cross-lane dependence.
     */
    private static boolean sameAlignedRowStart(Value a, Value b) {
        if (!(a instanceof Instr) || !(b instanceof Instr)) {
            return false;
        }
        Instr ga = (Instr) a;
        Instr gb = (Instr) b;
        if (ga.op != Op.GEP || gb.op != Op.GEP || ga.args.size() != 3 || gb.args.size() != 3) {
            return false;
        }
        if (ga.aux == null || !ga.aux.equals(gb.aux) || ga.aux.kind != Ir.TK.ARRAY || ga.aux.elem != Ty.I32) {
            return false;
        }
        Const a1 = ga.constArg(1), b1 = gb.constArg(1);
        Const a2 = ga.constArg(2), b2 = gb.constArg(2);
        return a1 != null && b1 != null && a1.i32() == 0 && b1.i32() == 0
                && a2 != null && b2 != null && a2.i32() == b2.i32();
    }

    /** Identity of the object a walking pointer points into: alloca or global symbol. */
    private static Object baseSlot(Value v) {
        Object base = Gvn.baseObject(v);
        if (base instanceof String) {
            return NO_GLOBAL ? null : base;
        }
        if (base instanceof Instr && ((Instr) base).op == Op.ALLOCA) {
            return base;
        }
        return null;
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
                            Map<Instr, Instr> updateGep, Set<Instr> addrGeps,
                            Map<Instr, Stride2Load> stride2Loads, Set<Instr> stride2Helpers,
                            List<Value[]> lagGuards) {
        splats.clear();
        Block vpre = new Block(fn, unique("vpre"));
        Block vh = new Block(fn, unique("vhead"));
        Block vb = new Block(fn, unique("vbody"));
        Block vred = new Block(fn, unique("vred"));
        int at = fn.blocks.indexOf(pre);
        fn.blocks.add(at + 1, vpre);
        fn.blocks.add(at + 2, vh);
        fn.blocks.add(at + 3, vb);
        fn.blocks.add(at + 4, vred);
        Instr vpreBr = new Instr(Op.BR);
        vpreBr.bb = vpre;
        vpreBr.blocks.add(vh);
        vpre.ins.add(vpreBr);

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
                boolean is64 = i.ty == Ty.I64;
                np.ty = is64 ? V_I64 : V_I32;
                // A summing accumulator starts at zero and the incoming scalar
                // is added back once in vred, so the lanes never see it W
                // times. A min/max starts with the incoming scalar in every
                // lane instead: there is no identity that can be added back.
                boolean acc = accPhis.contains(i);
                int kind = acc ? accKind.get(i) : 0;
                np.args.add(acc && kind == 0 ? (is64 ? V_ZERO64 : V_ZERO) : splat(argFor(i, pre), vpre));
            }
            np.blocks.add(vpre);
            np.blocks.add(vb);
            np.args.add(null);
            vh.ins.add(np);
            map.put(i, np);
            vhPhis.add(np);
        }

        // Walking pointer phis for read-only stride-2 loads (step = 2*W elements).
        Map<Instr, Instr> s2PhiMap = new IdentityHashMap<>();
        List<Instr> s2Phis = new ArrayList<>();
        List<Stride2Load> s2Specs = new ArrayList<>();
        if (!stride2Loads.isEmpty()) {
            Value startIv = argFor(iv, pre);
            for (Map.Entry<Instr, Stride2Load> e : stride2Loads.entrySet()) {
                Stride2Load spec = e.getValue();
                Value idxInit;
                if (startIv instanceof Const && startIv.ty == Ty.I32) {
                    idxInit = Const.i32(((Const) startIv).i32() * 2 + spec.offset);
                } else {
                    Instr dbl = Instr.of(Op.SHL, Ty.I32, startIv, Const.i32(1));
                    dbl.bb = vpre;
                    vpre.insertBefore(vpre.term(), dbl);
                    idxInit = dbl;
                    if (spec.offset != 0) {
                        Instr offAdd = Instr.of(Op.ADD, Ty.I32, dbl, Const.i32(spec.offset));
                        offAdd.bb = vpre;
                        vpre.insertBefore(vpre.term(), offAdd);
                        idxInit = offAdd;
                    }
                }
                Instr initGep = new Instr(Op.GEP);
                initGep.ty = Ty.PTR;
                initGep.pred = "inbounds";
                initGep.aux = spec.arrTy;
                initGep.bb = vpre;
                initGep.args.add(spec.base);
                initGep.args.add(Const.i32(0));
                initGep.args.add(idxInit);
                vpre.insertBefore(vpre.term(), initGep);

                Instr sp = new Instr(Op.PHI);
                sp.ty = Ty.PTR;
                sp.bb = vh;
                sp.args.add(initGep);
                sp.blocks.add(vpre);
                sp.args.add(null);
                sp.blocks.add(vb);
                vh.ins.add(sp);
                s2PhiMap.put(e.getKey(), sp);
                s2Phis.add(sp);
                s2Specs.add(spec);
            }
        }

        Value ivVec = map.get(iv);
        // Lane values of the induction variable, so a body may use i itself
        // (a[i] = i, b[i] = a[i] + i * k): <i, i+1, i+2, i+3>, bumped by <4,...>.
        boolean ivUsed = false;
        for (Instr i : body.ins) {
            if (i != ivUpd && !stride2Helpers.contains(i)
                    && (i.args.contains(iv) || i.args.contains(ivUpd))) {
                ivUsed = true;
                break;
            }
        }
        Instr ivp = null;
        if (ivUsed) {
            Value startScalar = argFor(iv, pre);
            Value startVec = splat(startScalar, vpre);
            Value offs = V_ZERO;
            for (int lane = 1; lane < W; lane++) {
                Instr ins = new Instr(Op.INSERTELEMENT);
                ins.ty = V_I32;
                ins.bb = vpre;
                ins.args.add(offs);
                ins.args.add(Const.i32(lane));
                ins.args.add(Const.i32(lane));
                vpre.insertBefore(vpre.term(), ins);
                offs = ins;
            }
            Instr ivInit = Instr.of(Op.ADD, V_I32, startVec, offs);
            ivInit.bb = vpre;
            vpre.insertBefore(vpre.term(), ivInit);
            ivp = new Instr(Op.PHI);
            ivp.ty = V_I32;
            ivp.bb = vh;
            ivp.args.add(ivInit);
            ivp.blocks.add(vpre);
            ivp.args.add(null);
            ivp.blocks.add(vb);
            vh.ins.add(vhPhis.size() + s2Phis.size(), ivp);
            map.put(iv, ivp);
        }
        // Stride-2 loads read up to element 2*iv + 2*W - 1, so leaving 1 tail
        // iteration (iv + W < bound) guarantees 2*iv + 2*W - 1 < 2*(bound - 1).
        int guardMargin = stride2Loads.isEmpty() ? (W - 1) : W;
        Instr last = Instr.of(Op.ADD, Ty.I32, ivVec, Const.i32(guardMargin));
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
            // A common subexpression can be both the scalar counter update
            // and data used by a store. Emit its lane values inside the body.
            if (i.isTerminator() || (i == ivUpd && !ivUsed) || addrGeps.contains(i) || stride2Helpers.contains(i)) {
                continue;
            }
            if (i.op == Op.LOAD && stride2Loads.containsKey(i)) {
                Stride2Load spec = stride2Loads.get(i);
                Instr sp = s2PhiMap.get(i);
                Instr lo = new Instr(Op.LOAD);
                lo.ty = V_I32;
                lo.aux = V_I32;
                lo.bb = vb;
                lo.args.add(sp);
                vb.ins.add(lo);

                Instr pHi = new Instr(Op.GEP);
                pHi.ty = Ty.PTR;
                pHi.pred = "inbounds";
                pHi.aux = spec.arrTy;
                pHi.bb = vb;
                pHi.args.add(sp);
                pHi.args.add(Const.i32(0));
                pHi.args.add(Const.i32(W));
                vb.ins.add(pHi);

                Instr hi = new Instr(Op.LOAD);
                hi.ty = V_I32;
                hi.aux = V_I32;
                hi.bb = vb;
                hi.args.add(pHi);
                vb.ins.add(hi);

                Instr deint = new Instr(Op.SHUFFLEVECTOR);
                deint.ty = V_I32;
                deint.pred = evenShuffleMask(W);
                deint.bb = vb;
                deint.args.add(lo);
                deint.args.add(hi);
                vb.ins.add(deint);
                map.put(i, deint);
                continue;
            }
            if (i.op == Op.MUL && i.ty == Ty.I32) {
                Const lc = i.constArg(0);
                Const rc = i.constArg(1);
                Const k = lc != null ? lc : rc;
                if (k != null) {
                    Value x = value(lc != null ? i.arg(1) : i.arg(0), map, vpre);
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
                n.ty = V_I32;
                n.aux = V_I32;
                n.args.add(addr(i.arg(0), map, vpre));
            } else if (i.op == Op.STORE) {
                n.args.add(value(i.arg(0), map, vpre));
                n.args.add(addr(i.arg(1), map, vpre));
            } else {
                n.ty = i.ty == null ? null : vecType(i.ty);
                if (n.ty == null) {
                    return false;
                }
                n.aux = i.aux;
                for (Value a : i.args) {
                    n.args.add(value(a, map, vpre));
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
        for (int si = 0; si < s2Phis.size(); si++) {
            Instr sp = s2Phis.get(si);
            Instr g = new Instr(Op.GEP);
            g.ty = Ty.PTR;
            g.pred = "inbounds";
            g.aux = s2Specs.get(si).arrTy;
            g.bb = vb;
            g.args.add(sp);
            g.args.add(Const.i32(0));
            g.args.add(Const.i32(2 * W));
            vb.insertBefore(br, g);
            sp.setArg(1, g);
        }
        Instr bump = Instr.of(Op.ADD, Ty.I32, ivVec, Const.i32(W));
        bump.bb = vb;
        vb.insertBefore(br, bump);
        if (ivp != null) {
            Instr ivBump = Instr.of(Op.ADD, V_I32, ivp, Const.splat(V_I32, W));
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
            Value vec = map.get(a);
            int kind = accKind.get(a);
            boolean is64 = a.ty == Ty.I64;
            Ty sTy = is64 ? Ty.I64 : Ty.I32;
            Ty vTy = is64 ? V_I64 : V_I32;
            Const vZero = is64 ? V_ZERO64 : V_ZERO;
            // Log-2 tree horizontal reduction via shufflevector: W/2, W/4, ..., 1.
            for (int step = W / 2; step >= 1; step >>= 1) {
                Instr shuf = new Instr(Op.SHUFFLEVECTOR);
                shuf.ty = vTy;
                shuf.pred = shiftShuffleMask(W, step);
                shuf.bb = vred;
                shuf.args.add(vec);
                shuf.args.add(vZero);
                vred.ins.add(shuf);
                if (kind == 0) {
                    Instr s = Instr.of(Op.ADD, vTy, vec, shuf);
                    s.bb = vred;
                    vred.ins.add(s);
                    vec = s;
                } else {
                    Instr c = new Instr(Op.ICMP);
                    c.ty = V_I1;
                    c.pred = kind == 1 ? "sgt" : "slt";
                    c.bb = vred;
                    c.args.add(vec);
                    c.args.add(shuf);
                    vred.ins.add(c);
                    Instr s = Instr.of(Op.SELECT, vTy, c, vec, shuf);
                    s.bb = vred;
                    vred.ins.add(s);
                    vec = s;
                }
            }
            Instr ex = new Instr(Op.EXTRACTELEMENT);
            ex.ty = sTy;
            ex.bb = vred;
            ex.args.add(vec);
            ex.args.add(Const.i32(0));
            vred.ins.add(ex);
            Value sum = ex;
            if (kind == 0) {
                Instr s = Instr.of(Op.ADD, sTy, argFor(a, pre), ex);
                s.bb = vred;
                vred.ins.add(s);
                sum = s;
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

        // Versioning: place all vector setup (splats, stride-2 pointer init) in
        // `vpre` AFTER the trip-count guard so short-trip loops pay zero SIMD
        // setup overhead and jump directly from `pre` to the scalar header `h`.
        Value start = entryVal.get(iv);
        Value trip = bound;
        if (start == null) {
            pre.term().blocks.set(0, vpre);
            return true;
        }
        for (Instr i : h.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            i.blocks.add(pre);
            i.args.add(entryVal.get(i));
        }
        Value trip64 = trip instanceof Const ? Const.i64(((Const) trip).i32()) : Instr.of(Op.SEXT, Ty.I64, trip);
        Value start64 = start instanceof Const ? Const.i64(((Const) start).i32()) : Instr.of(Op.SEXT, Ty.I64, start);
        Instr room = Instr.of(Op.SUB, Ty.I64, trip64, start64);
        room.bb = pre;
        Value span = room;
        if (le) {
            Instr one = Instr.of(Op.ADD, Ty.I64, room, Const.i64(1));
            one.bb = pre;
            span = one;
        }
        Instr enough = new Instr(Op.ICMP);
        enough.ty = Ty.I1;
        enough.bb = pre;
        enough.pred = "sge";
        enough.args.add(span);
        enough.args.add(Const.i64(minTrip));
        Instr old = pre.term();
        int at2 = pre.ins.indexOf(old);
        pre.ins.remove(at2);
        if (trip64 instanceof Instr) {
            ((Instr) trip64).bb = pre;
            pre.ins.add(at2++, (Instr) trip64);
        }
        if (start64 instanceof Instr) {
            ((Instr) start64).bb = pre;
            pre.ins.add(at2++, (Instr) start64);
        }
        pre.ins.add(at2++, room);
        if (le) {
            pre.ins.add(at2++, (Instr) span);
        }
        pre.ins.add(at2++, enough);
        Value guardCond = enough;
        for (Value[] pair : lagGuards) {
            Value wIdx = pair[0];
            Value rIdx = pair[1];
            Value w64 = wIdx instanceof Const ? Const.i64(((Const) wIdx).i32()) : Instr.of(Op.SEXT, Ty.I64, wIdx);
            if (w64 instanceof Instr) {
                ((Instr) w64).bb = pre;
                pre.ins.add(at2++, (Instr) w64);
            }
            Value r64 = rIdx instanceof Const ? Const.i64(((Const) rIdx).i32()) : Instr.of(Op.SEXT, Ty.I64, rIdx);
            if (r64 instanceof Instr) {
                ((Instr) r64).bb = pre;
                pre.ins.add(at2++, (Instr) r64);
            }
            Instr diff64 = Instr.of(Op.SUB, Ty.I64, w64, r64);
            diff64.bb = pre;
            pre.ins.add(at2++, diff64);
            Instr lagOk = new Instr(Op.ICMP);
            lagOk.ty = Ty.I1;
            lagOk.pred = "sge";
            lagOk.bb = pre;
            lagOk.args.add(diff64);
            lagOk.args.add(Const.i64(W));
            pre.ins.add(at2++, lagOk);
            Instr both = Instr.of(Op.AND, Ty.I1, guardCond, lagOk);
            both.bb = pre;
            pre.ins.add(at2++, both);
            guardCond = both;
        }
        Instr pcbr = new Instr(Op.CBR);
        pcbr.bb = pre;
        pcbr.args.add(guardCond);
        pcbr.blocks.add(vpre);
        pcbr.blocks.add(h);
        pre.ins.add(pcbr);
        return true;
    }

    private static Instr asArrayElemGep(Value v) {
        if (!(v instanceof Instr)) {
            return null;
        }
        Instr g = (Instr) v;
        if (g.op != Op.GEP || g.args.size() != 3 || g.aux == null
                || g.aux.kind != Ir.TK.ARRAY || g.aux.elem != Ty.I32
                || g.constArg(1) == null || g.constArg(1).i32() != 0
                || g.arg(2).ty != Ty.I32) {
            return null;
        }
        return g;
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
            return V_ZERO;
        }
        if (c == 1) {
            return x;
        }
        if (c == -1) {
            Instr neg = Instr.of(Op.SUB, V_I32, V_ZERO, x);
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
            Instr op = Instr.of(terms.get(k)[1] < 0 ? Op.SUB : Op.ADD, V_I32, acc, v);
            op.bb = vb;
            vb.ins.add(op);
            acc = op;
        }
        if (c < 0) {
            Instr neg = Instr.of(Op.SUB, V_I32, V_ZERO, acc);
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
        Instr sh = Instr.of(Op.SHL, V_I32, x, Const.splat(V_I32, term[0]));
        sh.bb = vb;
        vb.ins.add(sh);
        return sh;
    }

    private static Ty vecType(Ty t) {
        if (t == Ty.I32) {
            return V_I32;
        }
        if (t == Ty.I64) {
            return V_I64;
        }
        if (t == Ty.I1) {
            return V_I1;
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

    /** Broadcasts a scalar into all lanes via insertelement + shufflevector (constant splats are free). */
    private Value splat(Value scalar, Block pre) {
        Ty vectorTy = scalar.ty == Ty.I1 ? V_I1 : (scalar.ty == Ty.I64 ? V_I64 : V_I32);
        if (scalar instanceof Const c) {
            return Const.splat(vectorTy, c.raw);
        }
        Const zero = Const.splat(vectorTy, 0);
        Instr ins = new Instr(Op.INSERTELEMENT);
        ins.ty = vectorTy;
        ins.bb = pre;
        ins.args.add(zero);
        ins.args.add(scalar);
        ins.args.add(Const.i32(0));
        pre.insertBefore(pre.term(), ins);
        Instr shuf = new Instr(Op.SHUFFLEVECTOR);
        shuf.ty = vectorTy;
        shuf.pred = "<" + W + " x i32> zeroinitializer";
        shuf.bb = pre;
        shuf.args.add(ins);
        shuf.args.add(zero);
        pre.insertBefore(pre.term(), shuf);
        return shuf;
    }

    /** Shuffle mask selecting even lanes {@code 0, 2, 4, ..., 2*(w-1)} across two W-lane vectors. */
    private static String evenShuffleMask(int w) {
        StringBuilder sb = new StringBuilder("<").append(w).append(" x i32> <");
        for (int k = 0; k < w; k++) {
            sb.append(k == 0 ? "" : ", ").append("i32 ").append(2 * k);
        }
        return sb.append('>').toString();
    }

    /** Shuffle mask selecting odd lanes {@code 1, 3, 5, ..., 2*w-1} across two W-lane vectors. */
    private static String oddShuffleMask(int w) {
        StringBuilder sb = new StringBuilder("<").append(w).append(" x i32> <");
        for (int k = 0; k < w; k++) {
            sb.append(k == 0 ? "" : ", ").append("i32 ").append(2 * k + 1);
        }
        return sb.append('>').toString();
    }

    /** Shuffle mask shifting lanes down by {@code step} for log2 horizontal reduction. */
    private static String shiftShuffleMask(int w, int step) {
        StringBuilder sb = new StringBuilder("<").append(w).append(" x i32> <");
        for (int k = 0; k < w; k++) {
            int lane = (k + step < w) ? (k + step) : 0;
            sb.append(k == 0 ? "" : ", ").append("i32 ").append(lane);
        }
        return sb.append('>').toString();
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
