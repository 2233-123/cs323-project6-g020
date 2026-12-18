package impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import impl.Ir.Block;
import impl.Ir.Const;
import impl.Ir.Func;
import impl.Ir.Instr;
import impl.Ir.Op;
import impl.Ir.Param;
import impl.Ir.Symbol;
import impl.Ir.Ty;
import impl.Ir.Value;

/**
 * Induction-variable strength reduction for array addressing.
 *
 * <p>A loop such as {@code while (i < n) { s = s + a[i]; i = i + 1; }} computes
 * {@code a + 4*i} from scratch every iteration. This pass recognises affine
 * index expressions {@code c*i + k} over an induction phi and rewrites them into
 * a pointer phi that is simply incremented in the latch, which removes the
 * multiply and the address add from the loop body.</p>
 */
final class IvSr {

    private static final Ty I64 = Ty.I64;

    private final Func fn;
    private int labels;
    private boolean cfgChanged;

    IvSr(Func fn, int labelSeed) {
        this.fn = fn;
        this.labels = labelSeed;
    }

    /** {@code coef * induction + offset + extra} where {@code extra} is loop invariant. */
    private static final class Aff {
        final long coef;
        final long offset;
        final Value extra;

        Aff(long coef, long offset, Value extra) {
            this.coef = coef;
            this.offset = offset;
            this.extra = extra;
        }
    }

    boolean run(Dom dom, Dom.Loop loop) {
        for (Block b : loop.blocks) {
            if (Vectorize.hasVector(b)) {
                return false;
            }
        }
        List<Block> outside = new ArrayList<>();
        for (Block p : dom.preds.get(loop.header)) {
            if (!loop.body.contains(p)) {
                outside.add(p);
            }
        }
        if (outside.size() != 1) {
            return false;
        }
        Block pre = Opt.preheader(fn, dom, loop, this::unique);
        if (pre == null) {
            return false;
        }
        if (!dom.preds.containsKey(pre)) {
            cfgChanged = true;
        }
        List<Block> latches = new ArrayList<>();
        for (Block b : loop.blocks) {
            for (Block s : b.term().blocks) {
                if (s == loop.header) {
                    latches.add(b);
                }
            }
        }
        if (latches.size() != 1) {
            return false;
        }
        Block latch = latches.get(0);

        boolean any = false;
        Map<Key, Instr> done = new HashMap<>();
        for (Block b : loop.blocks) {
            for (Instr gep : new ArrayList<>(b.ins)) {
                if (gep.op != Op.GEP || gep.args.size() != 3) {
                    continue;
                }
                if (!invariant(gep.arg(0), loop)) {
                    continue;
                }
                if (!onlyUsedInside(gep, loop)) {
                    continue;
                }
                for (Instr phi : loop.header.ins) {
                    if (phi.op != Op.PHI) {
                        break;
                    }
                    long step = step(phi, latch, loop);
                    if (step == 0) {
                        continue;
                    }
                    Aff aff = affine(gep.arg(2), phi, loop);
                    if (aff == null || aff.coef == 0) {
                        continue;
                    }
                    if (aff.coef * step == 0) {
                        continue;
                    }
                    Key key = new Key(gep.arg(0), gep.aux, aff.coef, aff.offset, step, aff.extra);
                    Instr shared = done.get(key);
                    if (shared != null) {
                        Dom.replaceAllUses(fn, gep, shared);
                        gep.bb.ins.remove(gep);
                    } else {
                        done.put(key, rewrite(gep, phi, aff, step, pre, latch, loop));
                    }
                    any = true;
                    break;
                }
            }
        }
        return any;
    }

    /** Constant step of an induction phi, or 0 when the phi is not an induction. */
    private static long step(Instr phi, Block latch, Dom.Loop loop) {
        if (phi.args.size() != 2) {
            return 0;
        }
        for (int k = 0; k < 2; k++) {
            if (phi.blocks.get(k) != latch) {
                continue;
            }
            Value incoming = phi.arg(k);
            if (!(incoming instanceof Instr)) {
                return 0;
            }
            Instr update = (Instr) incoming;
            if (update.bb != latch || update.args.size() != 2) {
                return 0;
            }
            if (update.op == Op.ADD && update.arg(0) == phi && update.constArg(1) != null) {
                return update.constArg(1).i32();
            }
            if (update.op == Op.ADD && update.arg(1) == phi && update.constArg(0) != null) {
                return update.constArg(0).i32();
            }
            if (update.op == Op.SUB && update.arg(0) == phi && update.constArg(1) != null) {
                return -update.constArg(1).i32();
            }
            return 0;
        }
        return 0;
    }

    private Aff affine(Value v, Instr induction, Dom.Loop loop) {
        if (v == induction) {
            return new Aff(1, 0, null);
        }
        if (v instanceof Const) {
            return new Aff(0, ((Const) v).i32(), null);
        }
        if (v instanceof Param || v instanceof Symbol) {
            return new Aff(0, 0, v);
        }
        if (!(v instanceof Instr)) {
            return null;
        }
        Instr i = (Instr) v;
        if (!loop.body.contains(i.bb)) {
            return new Aff(0, 0, v);
        }
        if (i.op == Op.MUL && i.args.size() == 2) {
            Aff left = affine(i.arg(0), induction, loop);
            Aff right = affine(i.arg(1), induction, loop);
            if (left == null || right == null) {
                return null;
            }
            if (left.coef == 0 && right.coef == 0) {
                if (left.extra == null && right.extra == null) {
                    return new Aff(0, left.offset * right.offset, null);
                }
                return null;
            }
            if (left.coef == 0 && left.extra == null && (right.extra == null || left.offset == 1)) {
                return new Aff(right.coef * left.offset, right.offset * left.offset, right.extra);
            }
            if (right.coef == 0 && right.extra == null && (left.extra == null || right.offset == 1)) {
                return new Aff(left.coef * right.offset, left.offset * right.offset, left.extra);
            }
            return null;
        }
        if (i.op == Op.ADD && i.args.size() == 2) {
            Aff left = affine(i.arg(0), induction, loop);
            Aff right = affine(i.arg(1), induction, loop);
            return add(left, right, 1);
        }
        if (i.op == Op.SUB && i.args.size() == 2) {
            Aff left = affine(i.arg(0), induction, loop);
            Aff right = affine(i.arg(1), induction, loop);
            return add(left, right, -1);
        }
        // `i` is defined inside `loop.body` and is not an affine combination of `induction`;
        // it cannot be treated as a loop-invariant `extra` offset in the preheader.
        return null;
    }

    private static Aff add(Aff left, Aff right, int sign) {
        if (left == null || right == null) {
            return null;
        }
        if (left.extra != null && right.extra != null) {
            return null;
        }
        // Aff only represents (+extra); subtracting a loop-invariant extra would drop its sign.
        if (sign < 0 && right.extra != null) {
            return null;
        }
        return new Aff(left.coef + sign * right.coef,
                left.offset + sign * right.offset,
                left.extra != null ? left.extra : right.extra);
    }

    private static boolean invariant(Value v, Dom.Loop loop) {
        if (v instanceof Instr) {
            return !loop.body.contains(((Instr) v).bb);
        }
        return true;
    }

    private boolean onlyUsedInside(Instr gep, Dom.Loop loop) {
        if (gep.bb == null) {
            return false;
        }
        for (Block b : fn.blocks) {
            for (Instr i : b.ins) {
                for (Value a : i.args) {
                    if (a == gep && !loop.body.contains(b)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** Identity of an affine address expression inside one loop. */
    private static final class Key {
        private final String base;
        private final String elem;
        private final long coef;
        private final long offset;
        private final long step;
        private final String extra;

        Key(Value base, Ty elem, long coef, long offset, long step, Value extra) {
            this.base = tag(base);
            this.elem = String.valueOf(elem);
            this.coef = coef;
            this.offset = offset;
            this.step = step;
            this.extra = tag(extra);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Key)) {
                return false;
            }
            Key k = (Key) o;
            return base.equals(k.base) && elem.equals(k.elem) && coef == k.coef && offset == k.offset
                    && step == k.step && extra.equals(k.extra);
        }

        @Override
        public int hashCode() {
            return base.hashCode() * 31 + elem.hashCode() + (int) (coef * 17 + offset * 7 + step);
        }
    }

    /** Stable, non-recursive identity for a value used inside a key. */
    private static String tag(Value v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof Symbol) {
            return "g:" + ((Symbol) v).text;
        }
        if (v instanceof Const) {
            return "c:" + ((Const) v).i32();
        }
        if (v instanceof Param) {
            return "p:" + System.identityHashCode(v);
        }
        return "i:" + System.identityHashCode(v);
    }

    private Instr rewrite(Instr gep, Instr phi, Aff aff, long step, Block pre,
                         Block latch, Dom.Loop loop) {
        Ty elem = gep.aux;
        Value initial = phi.args.get(phi.blocks.get(0) == latch ? 1 : 0);

        // Initial index in the preheader: coef * init + offset (+ extra).
        Instr at = pre.term();
        Insert ins = new Insert(pre, pre.ins.indexOf(at));
        Value index = initial;
        if (index instanceof Const) {
            long folded = aff.coef * ((Const) index).i32() + aff.offset;
            index = Const.i32((int) folded);
        } else {
            if (aff.coef != 1) {
                index = ins.add(Instr.of(Op.MUL, Ty.I32, index, Const.i32((int) aff.coef)));
            }
            if (aff.offset != 0) {
                index = ins.add(Instr.of(Op.ADD, Ty.I32, index, Const.i32((int) aff.offset)));
            }
        }
        if (aff.extra != null) {
            index = index instanceof Const && ((Const) index).i32() == 0 ? aff.extra
                    : ins.add(Instr.of(Op.ADD, Ty.I32, index, aff.extra));
        }
        Instr start = new Instr(Op.GEP);
        start.ty = Ty.PTR;
        start.aux = elem;
        start.pred = "inbounds";
        start.args.add(gep.arg(0));
        start.args.add(Const.i32(0));
        start.args.add(index);
        ins.add(start);

        // Pointer phi in the header plus its update in the latch.
        Instr pointer = new Instr(Op.PHI);
        pointer.ty = Ty.PTR;
        pointer.bb = loop.header;
        pointer.args.add(start);
        pointer.blocks.add(pre);
        pointer.args.add(Const.i32(0)); // placeholder, patched below
        pointer.blocks.add(latch);
        loop.header.ins.add(phiIndex(loop.header), pointer);

        Instr update = new Instr(Op.GEP);
        update.ty = Ty.PTR;
        update.aux = elem;
        update.pred = "inbounds";
        update.args.add(pointer);
        update.args.add(Const.i32(0));
        update.args.add(Const.i32((int) (aff.coef * step)));
        Instr latchTerm = latch.term();
        update.bb = latch;
        latch.ins.add(latch.ins.indexOf(latchTerm), update);
        pointer.setArg(1, update);

        Dom.replaceAllUses(fn, gep, pointer);
        // The phi lists the preheader whose edge value we just built.
        gep.bb.ins.remove(gep);
        return pointer;
    }

    private static int phiIndex(Block b) {
        int n = 0;
        while (n < b.ins.size() && b.ins.get(n).op == Op.PHI) {
            n++;
        }
        return n;
    }

    private static final class Insert {
        private final Block block;
        private int at;

        Insert(Block block, int at) {
            this.block = block;
            this.at = at;
        }

        Instr add(Instr i) {
            i.bb = block;
            block.ins.add(at++, i);
            return i;
        }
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

    boolean cfgChanged() {
        return cfgChanged;
    }

    static int seed(Func f) {
        return f.blocks.size() * 7 + 3;
    }

    static Map<String, Integer> empty() {
        return new HashMap<>();
    }
}
