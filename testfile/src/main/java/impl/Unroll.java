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
        if (factor < 2) {
            return false;
        }
        // A vector loop already handles four elements per trip, so widening it
        // again only pays for the per-trip scalar overhead (three phi copies plus
        // the induction update): eight elements per trip halves that cost per
        // element, sixteen does not halve it again. Two vector stores per trip
        // are a different story: doubling those doubles the live set and
        // {@code -O0} spills it, which lost 21% on a loop that both reads and
        // writes two arrays.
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
            int cap = 4;
            String vuf = System.getenv("SPL_VUF");
            if (vuf != null) {
                try {
                    cap = Integer.parseInt(vuf);
                } catch (NumberFormatException e) {
                    cap = 2;
                }
            }
            factor = Math.min(factor, cap);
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
        if ("slt".equals(cmp.pred)) {
            step = 1;
        } else if ("sgt".equals(cmp.pred)) {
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
        if (entry == null) {
            return false;
        }

        List<Block> body = new ArrayList<>(dfsOrder(entry, loop));
        if (body.isEmpty()) {
            return false;
        }
        int size = 0;
        for (Block b : body) {
            Instr t = b.term();
            if (t == null) {
                return false;
            }
            for (Block s : t.blocks) {
                if (!loop.body.contains(s)) {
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

        List<Block> outside = new ArrayList<>();
        for (Block p : dom.preds.get(header)) {
            if (!loop.body.contains(p)) {
                outside.add(p);
            }
        }
        if (outside.size() != 1) {
            return false;
        }
        Block pre = outside.get(0);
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
        if (!(updIv instanceof Instr) || ((Instr) updIv).op != Op.ADD) {
            return false;
        }
        Instr add = (Instr) updIv;
        Const delta = add.arg(0) == iv ? add.constArg(1) : (add.arg(1) == iv ? add.constArg(0) : null);
        if (delta == null || Integer.signum(delta.i32()) != step) {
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

        // ---- unrolled header ---------------------------------------------
        Block hu = new Block(fn, unique("unroll"));
        fn.blocks.add(hu);
        Map<Instr, Instr> unrolled = new LinkedHashMap<>();
        List<Instr> huPhis = new ArrayList<>();
        for (Instr p : phis) {
            Instr np = new Instr(Op.PHI);
            np.ty = p.ty;
            np.bb = hu;
            np.args.add(init.get(p));
            np.args.add(Const.i32(0));
            np.blocks.add(pre);
            np.blocks.add(latch);
            hu.ins.add(np);
            unrolled.put(p, np);
            huPhis.add(np);
        }

        // ---- replicate the body -------------------------------------------
        Map<Value, Value> subst = new HashMap<>();
        for (Instr p : phis) {
            subst.put(p, unrolled.get(p));
        }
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
                    nt.blocks.add(s == header ? null : blockMap.get(s));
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
            p.blocks.set(at, hu);
            p.args.set(at, unrolled.get(p));
        }
        for (int j = 0; j < phis.size(); j++) {
            Instr np = huPhis.get(j);
            np.blocks.set(1, lastLatch);
            np.setArg(1, subst.get(phis.get(j)));
        }

        // ---- test at the head of the unrolled loop --------------------------
        // "k more iterations still satisfy the test": iv + delta*(k-1) <pred> bound
        long span = (long) delta.i32() * (factor - 1) + boundOff;
        Instr shift = new Instr(span >= 0 ? Op.SUB : Op.ADD);
        shift.ty = Ir.Ty.I32;
        shift.bb = pre;
        shift.args.add(bound);
        shift.args.add(Const.i32((int) Math.abs(span)));
        pre.insertBefore(preTerm, shift);
        Instr test = new Instr(Op.ICMP);
        test.ty = Ir.Ty.I1;
        test.pred = cmp.pred;
        test.bb = hu;
        test.args.add(unrolled.get(iv));
        test.args.add(shift);
        hu.ins.add(test);
        Instr hbr = new Instr(Op.CBR);
        hbr.bb = hu;
        hbr.args.add(test);
        boolean bodyFirst = term.blocks.get(0) == entry;
        hbr.blocks.add(bodyFirst ? stages.get(0).get(entry) : header);
        hbr.blocks.add(bodyFirst ? header : stages.get(0).get(entry));
        hu.ins.add(hbr);

        preTerm.blocks.set(0, hu);
        cfgChanged = true;
        return true;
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
