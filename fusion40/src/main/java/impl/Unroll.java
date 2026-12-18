package impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Set;

import impl.Ir.Block;
import impl.Ir.Const;
import impl.Ir.Func;
import impl.Ir.Instr;
import impl.Ir.Op;
import impl.Ir.Value;

/**
 * Loop unrolling for {@code while} loops with a single latch and no early exit.
 *
 * <p>At {@code -O0} clang keeps every SSA value in a stack slot, so each
 * iteration pays one store plus one load per phi and a full copy of the loop
 * test and back edge. Replicating the body {@code k} times amortises both. The
 * original loop is kept as a remainder loop:</p>
 * <pre>
 *   pre -&gt; HU -&gt; C1 -&gt; C2 -&gt; ... -&gt; Ck -&gt; HU
 *            \ -&gt; H (original header) -&gt; B -&gt; H
 * </pre>
 */
final class Unroll {

    private final Func fn;
    private int labels;
    private boolean cfgChanged;

    Unroll(Func fn, int labelSeed) {
        this.fn = fn;
        this.labels = labelSeed;
    }

    boolean cfgChanged() {
        return cfgChanged;
    }

    boolean run(Dom dom, Dom.Loop loop, int factor) {
        return run(dom, loop, factor, null);
    }

    boolean run(Dom dom, Dom.Loop loop, int factor, java.util.function.Function<Value, long[]> rangeFn) {
        if (factor < 2) {
            return false;
        }
        // A vector loop already handles multiple elements per trip; excessive
        // secondary unrolling spills vector lanes at -O0. Keep vector unroll conservative.
        boolean vectorLoop = false;
        int vectorStores = 0;
        for (Block b : loop.blocks) {
            if (Vectorize.hasVector(b)) {
                vectorLoop = true;
                for (Instr i : b.ins) {
                    if (i.op == Op.STORE) {
                        vectorStores++;
                    }
                }
            }
        }
        if (vectorLoop) {
            if (System.getenv("SPL_NO_VUNROLL") != null) {
                return false;
            }
            if (vectorStores > 1) {
                return false;
            }
            int vecBodySize = 0;
            for (Block b : loop.blocks) {
                if (b != loop.header) {
                    vecBodySize += b.ins.size();
                }
            }
            // Tiny vector loops (<= 11 body instrs: copy/add/clamp/maxred/stride2)
            // gain strongly from 4x unrolling (32 elems/trip); medium vector loops
            // (<= 14 instrs) cap at 2x; larger bodies stay 1x to avoid -O0 spills.
            int cap = vecBodySize <= 12 ? 4 : (vecBodySize <= 16 ? 2 : 1);
            String vuf = System.getenv("SPL_VUF");
            if (vuf != null) {
                try {
                    cap = Integer.parseInt(vuf);
                } catch (NumberFormatException e) {
                    cap = 2;
                }
            }
            factor = Math.min(factor, cap);
            if (factor < 2) {
                return false;
            }
        }
        Block header = loop.header;
        Instr term = header.term();
        if (term == null || term.op != Op.CBR || term.args.size() != 1) {
            return false;
        }
        Value cond = term.arg(0);
        if (!(cond instanceof Instr)) {
            return false;
        }
        Instr cmp = (Instr) cond;
        if (cmp.op != Op.ICMP || cmp.args.size() != 2 || !cmp.ty.equals(Ir.Ty.I1)) {
            return false;
        }
        int step;
        if ("slt".equals(cmp.pred) || "sle".equals(cmp.pred)) {
            step = 1;
        } else if ("sgt".equals(cmp.pred) || "sge".equals(cmp.pred)) {
            step = -1;
        } else {
            return false;
        }
        Value iv = cmp.arg(0);
        Value bound = cmp.arg(1);
        // A vectorised loop tests the last lane of the trip, {@code iv + W - 1},
        // instead of the induction variable itself. Folding that constant into
        // the bound keeps the head test below exact for both shapes.
        long boundOff = 0;
        if (!(iv instanceof Instr) || ((Instr) iv).op != Op.PHI || ((Instr) iv).bb != header) {
            Const off = null;
            Value base = null;
            if (iv instanceof Instr && ((Instr) iv).op == Op.ADD) {
                Instr ad = (Instr) iv;
                if (ad.arg(0) instanceof Instr && ((Instr) ad.arg(0)).op == Op.PHI) {
                    base = ad.arg(0);
                    off = ad.constArg(1);
                } else if (ad.arg(1) instanceof Instr && ((Instr) ad.arg(1)).op == Op.PHI) {
                    base = ad.arg(1);
                    off = ad.constArg(0);
                }
            }
            if (base == null || off == null || ((Instr) base).bb != header
                    || off.i32() < 0 || step < 0) {
                return false;
            }
            boundOff = off.i32();
            iv = base;
        }
        if (!invariant(bound, loop)) {
            return false;
        }

        Block entry = null;
        for (Block s : term.blocks) {
            if (loop.body.contains(s) && s != header) {
                if (entry != null) {
                    return false;
                }
                entry = s;
            }
        }
        if (entry == null || term.blocks.get(0) != entry) {
            return false;
        }
        // Each cloned lane skips the header. Observable work must remain
        // inside the original loop, even for a constant trip count.
        for (Instr i : header.ins) {
            if (i != term && i.hasSideEffect()) {
                return false;
            }
        }

        List<Block> body = new ArrayList<>(dfsOrder(entry, loop));
        if (body.isEmpty()) {
            return false;
        }
        Block exit = term.blocks.get(1);
        boolean earlyExit = false;
        int size = 0;
        for (Block b : body) {
            Instr t = b.term();
            if (t == null) {
                return false;
            }
            for (Block s : t.blocks) {
                if (s == exit) {
                    earlyExit = true;
                } else if (!loop.body.contains(s)) {
                    return false;
                }
            }
            for (Instr i : b.ins) {
                if (i.op == Op.ALLOCA) {
                    return false;
                }
                if (!i.isTerminator()) {
                    size++;
                }
            }
        }
        if (size == 0 || size > 80) {
            return false;
        }
        if (size > 24) {
            factor = Math.min(factor, 2);
        }

        List<Block> latches = new ArrayList<>();
        for (Block b : body) {
            for (Block s : b.term().blocks) {
                if (s == header) {
                    latches.add(b);
                }
            }
        }
        if (latches.size() != 1) {
            return false;
        }
        Block latch = latches.get(0);

        Block pre = Opt.preheader(fn, dom, loop, this::unique);
        if (pre == null) {
            return false;
        }
        Instr preTerm = pre.term();
        if (preTerm == null || preTerm.op != Op.BR || preTerm.blocks.size() != 1
                || preTerm.blocks.get(0) != header) {
            return false;
        }

        List<Instr> phis = new ArrayList<>();
        for (Instr i : header.ins) {
            if (i.op != Op.PHI) {
                break;
            }
            phis.add(i);
        }
        if (phis.isEmpty() || !phis.contains(iv)) {
            return false;
        }
        Map<Instr, Value> init = new LinkedHashMap<>();
        Map<Instr, Value> update = new LinkedHashMap<>();
        for (Instr p : phis) {
            if (p.blocks.size() != 2) {
                return false;
            }
            int preAt = p.blocks.indexOf(pre);
            int latchAt = p.blocks.indexOf(latch);
            if (preAt < 0 || latchAt < 0) {
                return false;
            }
            init.put(p, p.args.get(preAt));
            update.put(p, p.args.get(latchAt));
        }
        Value updIv = update.get(iv);
        if (!(updIv instanceof Instr)) {
            return false;
        }
        Instr ivOp = (Instr) updIv;
        Integer constDelta = null;
        Value varDelta = null;
        if (ivOp.op == Op.ADD && ivOp.args.size() == 2) {
            Const c = ivOp.arg(0) == iv ? ivOp.constArg(1) : (ivOp.arg(1) == iv ? ivOp.constArg(0) : null);
            if (c != null) {
                constDelta = c.i32();
            } else if (step > 0 && boundOff == 0 && !vectorLoop && size <= 10) {
                Value other = ivOp.arg(0) == iv ? ivOp.arg(1) : (ivOp.arg(1) == iv ? ivOp.arg(0) : null);
                if (other != null && invariant(other, loop) && other.ty == Ir.Ty.I32 && rangeFn != null) {
                    long[] dr = rangeFn.apply(other);
                    if (dr != null && dr[0] >= 1) {
                        varDelta = other;
                    }
                }
            }
        } else if (ivOp.op == Op.SUB && ivOp.args.size() == 2 && ivOp.arg(0) == iv && ivOp.constArg(1) != null) {
            constDelta = -ivOp.constArg(1).i32();
        }
        if (constDelta != null) {
            if (Integer.signum(constDelta) != step) {
                return false;
            }
        } else if (varDelta == null) {
            return false;
        }

        // Every header phi must be recomputed inside the body: a latch value that
        // is neither body-local nor loop-invariant (typically the phi itself, or
        // another header phi) cannot be replayed for the unrolled copies.
        for (Instr p : phis) {
            Value u = update.get(p);
            if (!(u instanceof Instr)) {
                continue;
            }
            Instr ui = (Instr) u;
            boolean inBody = ui.bb != null && ui.bb != header && loop.body.contains(ui.bb);
            if (!inBody && !invariant(ui, loop)) {
                return false;
            }
        }

        // Body phis may only be fed from inside the body; replumbing them across
        // the unrolled copies is not worth the extra complexity.
        for (Block b : body) {
            for (Instr i : b.ins) {
                if (i.op != Op.PHI) {
                    continue;
                }
                for (Block src : i.blocks) {
                    if (src == header || !loop.body.contains(src)) {
                        return false;
                    }
                }
            }
        }

        int trips = fixedTrips(init.get(iv), bound, constDelta, cmp.pred, boundOff);
        boolean complete = trips > 0 && trips * size <= 160 && !vectorLoop;
        // A bounded search may stop before its last iteration. Route each
        // failed test through the header with that copy's incoming state.
        if (earlyExit && (!complete || latch.term().op != Op.BR
                || exit.ins.get(0).op == Op.PHI || header.ins.size() != phis.size() + 2)) {
            return false;
        }
        if (complete) {
            factor = trips;
        }
        // For exact trips, enter the first copy directly. Its last latch
        // returns the final values to the original header for the exit edge.
        Block hu = header;
        Map<Instr, Instr> unrolled = new LinkedHashMap<>();
        if (!complete) {
            hu = new Block(fn, unique("unroll"));
            fn.blocks.add(hu);
            for (Instr p : phis) {
                Instr np = Instr.of(Op.PHI, p.ty, init.get(p));
                np.blocks.add(pre);
                hu.add(np);
                unrolled.put(p, np);
            }
        }

        // ---- replicate the body -------------------------------------------
        Map<Value, Value> subst = new HashMap<>();
        subst.putAll(complete ? init : unrolled);
        List<Map<Block, Block>> stages = new ArrayList<>();
        for (int j = 0; j < factor; j++) {
            Map<Block, Block> blockMap = new LinkedHashMap<>();
            for (Block b : body) {
                Block c = new Block(fn, unique("un"));
                fn.blocks.add(c);
                blockMap.put(b, c);
            }
            stages.add(blockMap);
            Map<Instr, Instr> instrMap = new HashMap<>();
            for (Block b : body) {
                Block c = blockMap.get(b);
                for (Instr i : b.ins) {
                    if (i.isTerminator()) {
                        continue;
                    }
                    Instr ni = new Instr(i.op);
                    ni.ty = i.ty;
                    ni.pred = i.pred;
                    ni.aux = i.aux;
                    ni.bb = c;
                    c.ins.add(ni);
                    instrMap.put(i, ni);
                }
            }
            for (Block b : body) {
                for (Instr i : b.ins) {
                    if (i.isTerminator()) {
                        continue;
                    }
                    Instr ni = instrMap.get(i);
                    for (Value a : i.args) {
                        ni.args.add(argValue(a, phis, subst, instrMap));
                    }
                    if (i.op == Op.PHI) {
                        for (Block src : i.blocks) {
                            ni.blocks.add(blockMap.get(src));
                        }
                    }
                }
            }
            for (Block b : body) {
                Block c = blockMap.get(b);
                Instr t = b.term();
                Instr nt = new Instr(t.op);
                nt.ty = t.ty;
                nt.pred = t.pred;
                nt.bb = c;
                if (t.op == Op.CBR) {
                    nt.args.add(argValue(t.arg(0), phis, subst, instrMap));
                }
                for (Block s : t.blocks) {
                    if (s == exit) {
                        nt.blocks.add(header);
                        for (Instr p : phis) {
                            p.blocks.add(c);
                            p.args.add(subst.get(p));
                        }
                    } else {
                        nt.blocks.add(s == header ? null : blockMap.get(s));
                    }
                }
                c.ins.add(nt);
            }
            for (Instr p : phis) {
                Value u = update.get(p);
                subst.put(p, u instanceof Instr && instrMap.containsKey(u) ? instrMap.get(u) : u);
            }
        }

        // ---- wire the stages: stage j's back edges continue with stage j+1 --
        for (int j = 0; j < stages.size(); j++) {
            Map<Block, Block> blockMap = stages.get(j);
            for (Block b : body) {
                Instr nt = blockMap.get(b).term();
                ListIterator<Block> it = nt.blocks.listIterator();
                while (it.hasNext()) {
                    if (it.next() == null) {
                        it.set(j == stages.size() - 1 ? hu : stages.get(j + 1).get(entry));
                    }
                }
            }
        }

        // ---- phi rewiring --------------------------------------------------
        Block lastLatch = stages.get(stages.size() - 1).get(latch);
        for (Instr p : phis) {
            int at = p.blocks.indexOf(pre);
            p.blocks.set(at, complete ? lastLatch : hu);
            p.args.set(at, complete ? subst.get(p) : unrolled.get(p));
        }
        if (complete) {
            preTerm.blocks.set(0, stages.get(0).get(entry));
            term.setArg(0, Const.FALSE);
            cfgChanged = true;
            return true;
        }
        for (Instr p : phis) {
            Instr np = unrolled.get(p);
            np.blocks.add(lastLatch);
            np.args.add(subst.get(p));
        }

        // ---- test at the head of the unrolled loop --------------------------
        // "k more iterations still satisfy the test": iv + delta*(k-1) <pred> bound.
        // For loop-invariant variable positive step, compute the shifted bound in i64
        // so bound - delta*(k-1) can never overflow 32-bit signed arithmetic.
        Instr test = new Instr(Op.ICMP);
        test.ty = Ir.Ty.I1;
        test.pred = cmp.pred;
        test.bb = hu;
        if (constDelta != null) {
            long span = (long) constDelta * (factor - 1) + boundOff;
            if (bound instanceof Const) {
                long shifted = (long) ((Const) bound).i32() - span;
                if (shifted >= Integer.MIN_VALUE && shifted <= Integer.MAX_VALUE) {
                    test.args.add(unrolled.get(iv));
                    test.args.add(Const.i32((int) shifted));
                } else {
                    Instr iv64 = Instr.of(Op.SEXT, Ir.Ty.I64, unrolled.get(iv));
                    iv64.bb = hu;
                    hu.ins.add(iv64);
                    test.args.add(iv64);
                    test.args.add(Const.i64(shifted));
                }
            } else {
                // Compute shifted bound in i64 so bound = INT_MIN / INT_MAX can never wrap.
                Instr b64 = Instr.of(Op.SEXT, Ir.Ty.I64, bound);
                b64.bb = pre;
                Instr lim64 = new Instr(span >= 0 ? Op.SUB : Op.ADD);
                lim64.ty = Ir.Ty.I64;
                lim64.bb = pre;
                lim64.args.add(b64);
                lim64.args.add(Const.i64(Math.abs(span)));
                pre.insertBefore(preTerm, b64);
                pre.insertBefore(preTerm, lim64);
                Instr iv64 = Instr.of(Op.SEXT, Ir.Ty.I64, unrolled.get(iv));
                iv64.bb = hu;
                hu.ins.add(iv64);
                test.args.add(iv64);
                test.args.add(lim64);
            }
        } else {
            Instr b64 = Instr.of(Op.SEXT, Ir.Ty.I64, bound);
            b64.bb = pre;
            Instr d64 = Instr.of(Op.SEXT, Ir.Ty.I64, varDelta);
            d64.bb = pre;
            Instr span64 = Instr.of(Op.MUL, Ir.Ty.I64, d64, Const.i64(factor - 1));
            span64.bb = pre;
            Instr lim64 = Instr.of(Op.SUB, Ir.Ty.I64, b64, span64);
            lim64.bb = pre;
            pre.insertBefore(preTerm, b64);
            pre.insertBefore(preTerm, d64);
            pre.insertBefore(preTerm, span64);
            pre.insertBefore(preTerm, lim64);
            Instr iv64 = Instr.of(Op.SEXT, Ir.Ty.I64, unrolled.get(iv));
            iv64.bb = hu;
            hu.ins.add(iv64);
            test.args.add(iv64);
            test.args.add(lim64);
        }
        hu.ins.add(test);
        Instr hbr = new Instr(Op.CBR);
        hbr.bb = hu;
        hbr.args.add(test);
        hbr.blocks.add(stages.get(0).get(entry));
        hbr.blocks.add(header);
        hu.ins.add(hbr);

        preTerm.blocks.set(0, hu);
        cfgChanged = true;
        return true;
    }

    /** Bounded simulation includes the last update and rejects signed wraparound. */
    private static int fixedTrips(Value initial, Value bound, Integer delta, String pred, long offset) {
        if (!(initial instanceof Const start) || !(bound instanceof Const end)
                || delta == null || offset != 0) {
            return -1;
        }
        long value = start.i32();
        for (int count = 0; count <= 8; count++) {
            if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                return -1;
            }
            boolean enter = switch (pred) {
                case "slt" -> value < end.i32();
                case "sle" -> value <= end.i32();
                case "sgt" -> value > end.i32();
                case "sge" -> value >= end.i32();
                default -> throw new IllegalArgumentException(pred);
            };
            if (!enter) {
                return count;
            }
            value += delta;
        }
        return -1;
    }

    private static List<Block> dfsOrder(Block entry, Dom.Loop loop) {
        List<Block> order = new ArrayList<>();
        Set<Block> seen = new LinkedHashSet<>();
        dfs(entry, loop, order, seen);
        return order;
    }

    private static void dfs(Block b, Dom.Loop loop, List<Block> order, Set<Block> seen) {
        if (!seen.add(b)) {
            return;
        }
        order.add(b);
        for (Block s : b.term().blocks) {
            if (s != loop.header && loop.body.contains(s)) {
                dfs(s, loop, order, seen);
            }
        }
    }

    private static Value argValue(Value a, List<Instr> phis, Map<Value, Value> subst,
                                  Map<Instr, Instr> instrMap) {
        if (!(a instanceof Instr)) {
            return a;
        }
        Instr d = (Instr) a;
        if (phis.contains(d)) {
            return subst.get(d);
        }
        Instr mapped = instrMap.get(d);
        return mapped != null ? mapped : d;
    }

    private static boolean invariant(Value v, Dom.Loop loop) {
        if (v instanceof Instr) {
            Block b = ((Instr) v).bb;
            return b == null || !loop.body.contains(b);
        }
        return true;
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
