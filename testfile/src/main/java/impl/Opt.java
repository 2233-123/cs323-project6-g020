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
    private static final int ifConvMaxCost = envInt("SPL_IFCONV_MAX", 8);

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
            java.util.Arrays.asList("vectorize", "unroll", "ifConvert", "modIv", "strengthDiv",
                    "hoistModAcc", "ivsr", "licm"));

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
        // One call site can run many times. Only the runtime entry is known
        // to run once, and only if the program itself never calls it.
        for (Func f : mod.funcs) {
            for (Block b : f.blocks) {
                for (Instr i : b.ins) {
                    if (i.op == Op.CALL && "@main0".equals(i.pred)) {
                        return;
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
            if (!"@main0".equals(owner.symbol)) {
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
        vec = vectorEnabled ? new Vectorize(f, labelSeed++) : null;
        for (int round = 0; round < 8; round++) {
            boolean changed = false;
            changed |= step("promote", () -> promote(f));
            changed |= step("simplifyCfg", () -> simplifyCfg(f));
            if (round < 2 && ifConvEnabled) {
                changed |= step("ifConvert", () -> ifConvert(f));
                changed |= step("simplifyCfg", () -> simplifyCfg(f));
            }
            changed |= step("licm", () -> licm(f));
            changed |= step("gvn", () -> gvn(f));
            if (round < 2 && System.getenv("SPL_NO_IVSR") == null) {
                changed |= step("ivsr", () -> ivsr(f));
            }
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
            changed |= step("unroll", () -> unroll(f));
            changed |= step("simplifyCfg", () -> simplifyCfg(f));
            changed |= step("fold", () -> foldAll(f));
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

    boolean promote(Func f) {
        List<Instr> candidates = new ArrayList<>();
        for (Instr i : f.entry().ins) {
            if (i.op == Op.ALLOCA && i.aux.isInt()) {
                candidates.add(i);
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
        boolean any = false;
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

    private Value fold(Instr i) {
        switch (i.op) {
            case ADD: case SUB: case MUL: case SDIV: case SREM:
            case UDIV: case UREM: case AND: case OR: case XOR:
            case SHL: case LSHR: case ASHR: {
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
                        return bZero ? x : aZero ? y : null;
                    case SUB:
                        return bZero ? x : (x == y ? Const.i32(0) : null);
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
                    boolean xFalse = cx != null && !cx.bool();
                    boolean yFalse = cy != null && !cy.bool();
                    boolean xTrue = cx != null && cx.bool();
                    boolean yTrue = cy != null && cy.bool();
                    if (xFalse || yFalse) {
                        i.op = Op.AND;
                        i.setArg(1, yFalse ? x : y);
                        i.args.remove(2);
                        return null;
                    }
                    if (xTrue || yTrue) {
                        i.op = Op.OR;
                        i.setArg(1, yTrue ? x : y);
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
            case PHI: {
                Value first = i.arg(0);
                for (Value v : i.args) {
                    if (v != first) {
                        return null;
                    }
                }
                return first == i ? null : first;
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

    boolean gvn(Func f) {
        boolean any = false;
        for (Block b : f.blocks) {
            Map<List<Object>, Value> table = new HashMap<>();
            for (int k = 0; k < b.ins.size(); ) {
                Instr i = b.ins.get(k);
                if (i.op == Op.STORE || i.op == Op.CALL) {
                    table.keySet().removeIf(key -> key.get(0) == Op.LOAD);
                    k++;
                    continue;
                }
                boolean cse = i.op.isPure() || i.op == Op.LOAD;
                if (!cse) {
                    k++;
                    continue;
                }
                List<Object> key = new ArrayList<>();
                key.add(i.op);
                key.add(i.pred);
                key.add(i.ty);
                key.add(i.aux);
                key.addAll(i.args);
                Value previous = table.get(key);
                if (previous != null) {
                    Dom.replaceAllUses(f, i, previous);
                    b.ins.remove(k);
                    any = true;
                } else {
                    table.put(key, i);
                    k++;
                }
            }
        }
        return any;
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

    private static boolean hasBoundedTripCount(Dom.Loop loop) {
        Block header = loop.header;
        Instr branch = header.term();
        if (branch == null || branch.op != Op.CBR || !loop.body.contains(branch.blocks.get(0))
                || !(branch.arg(0) instanceof Instr cmp) || cmp.op != Op.ICMP || !"slt".equals(cmp.pred)
                || !(cmp.arg(0) instanceof Instr counter) || counter.op != Op.PHI
                || counter.bb != header || counter.ty != Ty.I32 || counter.args.size() != 2) {
            return false;
        }
        int back = loop.body.contains(counter.blocks.get(0)) ? 0 : 1;
        return loop.body.contains(counter.blocks.get(back)) && !loop.body.contains(counter.blocks.get(1 - back))
                && isPlusOne(counter.arg(back), counter);
    }

    /**
     * Lifts the modulus off a loop-carried accumulator.
     *
     * <p>Signed remainder follows the dividend. For instance (6 % 5 - 2) % 5
     * gives -1 while (6 - 2) % 5 gives 4. Require an already reduced initial
     * value (zero trips) and increments that preserve its sign. An increasing
     * i32 counter with a strict upper bound limits the sum to i64.</p>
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
            if (!hasBoundedTripCount(loop)) {
                continue;
            }
            for (Instr p : new ArrayList<>(h.ins)) {
                if (p.op != Op.PHI || p.ty != Ty.I32) {
                    break;
                }
                if (p.args.size() != 2) {
                    continue;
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
                    // if (c) { s = (s + t) % m; } kept as a branch: the merge is a
                    // phi taking the reduced value on one side and s on the other
                    Instr j = (Instr) uv;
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
                long minChange = step.op == Op.ADD ? tR[0] : -tR[1];
                long maxChange = step.op == Op.ADD ? tR[1] : -tR[0];
                boolean sameSign = (iR[0] >= 0 && minChange >= 0) || (iR[1] <= 0 && maxChange <= 0);
                if (!sameSign || head >= am || (am - 1) + tail > Integer.MAX_VALUE) {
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
                fresh.clear();
                Value simple = xr == null ? null : narrowRemainder(b, i, x, d, ad, xr, fresh);
                if (simple == null && i.op == Op.SDIV && ad > 1 && Integer.bitCount(ad) == 1) {
                    simple = shiftQuotient(x, d, xr != null && xr[0] >= 0, fresh);
                }
                if (simple != null) {
                    for (Instr emitted : fresh) {
                        emitted.bb = b;
                    }
                    b.ins.addAll(k, fresh);
                    k += fresh.size();
                    Dom.replaceAllUses(f, i, simple);
                    b.ins.remove(k);
                    k--;
                    any = true;
                    continue;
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
                    Instr mq = Instr.of(Op.MUL, Ty.I64, quot, Const.i64(d));
                    mq.bb = b;
                    fresh.add(mq);
                    Instr rr = Instr.of(Op.SUB, Ty.I64, sext(b, x, fresh), mq);
                    rr.bb = b;
                    fresh.add(rr);
                    Instr tr = Instr.of(Op.TRUNC, Ty.I32, rr);
                    tr.bb = b;
                    fresh.add(tr);
                    out = tr;
                    if (range(x) != null && range(x)[0] >= 0) {
                        // a remainder of a non-negative dividend keeps the sign of
                        // the dividend, so this replacement is known to be in
                        // [0, |d|-1] and the next remainder in the same loop can
                        // use the cheap unsigned magic too
                        fixedRanges.put(tr, new long[] { 0, ad - 1 });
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

    /** For a negative dividend add (2^k - 1) before shifting to round toward zero. */
    private Value shiftQuotient(Value dividend, int divisor, boolean nonnegative, List<Instr> fresh) {
        int shift = Integer.numberOfTrailingZeros(divisor);
        Value adjusted = dividend;
        if (!nonnegative) {
            Value sign = dividend;
            if (shift > 1) {
                Instr mask = Instr.of(Op.ASHR, Ty.I32, dividend, Const.i32(31));
                fresh.add(mask);
                sign = mask;
            }
            Instr bias = Instr.of(Op.LSHR, Ty.I32, sign, Const.i32(32 - shift));
            Instr sum = Instr.of(Op.ADD, Ty.I32, dividend, bias);
            fresh.add(bias);
            fresh.add(sum);
            adjusted = sum;
        }
        Instr quotient = Instr.of(Op.ASHR, Ty.I32, adjusted, Const.i32(shift));
        fresh.add(quotient);
        if (divisor < 0) {
            quotient = Instr.of(Op.SUB, Ty.I32, Const.i32(0), quotient);
            fresh.add(quotient);
        }
        return quotient;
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
        if (d <= 0 || xr[0] < 0 || xr[1] >= 2L * ad) {
            return null;
        }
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
        Instr sign = Instr.of(Op.ASHR, Ty.I64, sx, Const.i64(63));
        sign.bb = b;
        fresh.add(sign);
        Instr one = Instr.of(Op.SUB, Ty.I64, Const.i64(0), sign);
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
                    // Avoid updating a second counter on iterations that skip
                    // a conditional remainder entirely.
                    if (!dom.dominates(srem.bb, latch)) {
                        continue;
                    }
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
                for (Value v : e.getKey().args) {
                    long[] r = range(v);
                    if (r == null || r[0] < box[0] || r[1] > box[1]) {
                        bad.add(e.getKey());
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
        // Only a fixed point proves every input edge. Drop any unverified guesses.
        assumed.clear();
        rangeMemo.clear();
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
            if (c.ty == Ty.I32) {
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
            if (c == null || a == null || a[0] < 0) {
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
            return new long[] { a[0] >> sh, a[1] >> sh };
        }
        if (i.op == Op.SELECT && i.args.size() == 3) {
            long[] x = range(i.arg(1));
            long[] y = range(i.arg(2));
            if (x == null || y == null) {
                return null;
            }
            return new long[] { Math.min(x[0], y[0]), Math.max(x[1], y[1]) };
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

    /** Include the initial value and the final update observed on the loop exit. */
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
        if (term == null || term.op != Op.CBR || term.args.size() != 1
                || !(term.arg(0) instanceof Instr)) {
            return unionOf(p);
        }
        Instr cmp = (Instr) term.arg(0);
        if (cmp.op != Op.ICMP || cmp.args.size() != 2 || cmp.arg(0) != p) {
            return unionOf(p);
        }
        boolean up = "slt".equals(cmp.pred) && step > 0;
        boolean down = "sgt".equals(cmp.pred) && step < 0;
        if (!up && !down) {
            return unionOf(p);
        }
        long[] bound = range(cmp.arg(1));
        if (up) {
            if (init < 0) {
                return unionOf(p);
            }
            long hi = bound == null ? Integer.MAX_VALUE : Math.max(init, bound[1] - 1 + step);
            return narrow2(init, hi);
        }
        if (bound == null) {
            return unionOf(p);
        }
        return narrow2(Math.min(init, bound[0] + 1 + step), init);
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

    /** Trace observable operations backwards. A dead phi and its pointer
     * increment reference each other, so counting uses cannot remove them. */
    boolean dce(Func f) {
        Set<Instr> live = new HashSet<>();
        Deque<Instr> work = new ArrayDeque<>();
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                if (i.hasSideEffect()) {
                    live.add(i);
                    work.add(i);
                }
            }
        }
        while (!work.isEmpty()) {
            for (Value operand : work.removeFirst().args) {
                if (operand instanceof Instr dependency && live.add(dependency)) {
                    work.add(dependency);
                }
            }
        }
        boolean changed = false;
        for (Block b : f.blocks) {
            changed |= b.ins.removeIf(i -> !live.contains(i));
        }
        return changed;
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
                // Same index the pointer starts from: the element the loop touches
                // in iteration k is exactly element iv of that object.
                if (start.arg(2) != iv && start.arg(2) != ivStart(iv)) {
                    continue;
                }
                if (!(start.arg(0) instanceof Instr) || ((Instr) start.arg(0)).op != Op.ALLOCA) {
                    if (!(start.arg(0) instanceof Ir.Symbol)) {
                        continue;
                    }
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
                                if (!loop.contains(b)) {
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
                Instr g = new Instr(Op.GEP);
                g.ty = Ty.PTR;
                g.aux = start.aux;
                g.bb = h;
                g.args.add(start.arg(0));
                g.args.add(Const.i32(0));
                g.args.add(iv);
                h.ins.add(h.ins.size() - 1, g);
                for (Instr u : users) {
                    for (int k = 0; k < u.args.size(); k++) {
                        if (u.arg(k) == p) {
                            u.setArg(k, g);
                        }
                    }
                }
                // The phi and the stepping geps fall out with the dead code pass.
                any = true;
            }
        }
        return any;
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
        for (Block b : new ArrayList<>(f.blocks)) {
            if (!f.blocks.contains(b) || !convertDiamond(f, b)) {
                continue;
            }
            any = true;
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
        Instr st = trailingStore(at);
        Instr se = trailingStore(ae);
        if ((st == null) != (se == null)) {
            return false;
        }
        if (st != null && (!addrKey(st.arg(1)).equals(addrKey(se.arg(1)))
                || st.arg(0).ty != se.arg(0).ty)) {
            return false;
        }
        Set<String> lt = loadKeys(at);
        Set<String> le = loadKeys(ae);
        if (!pureArm(at, st, le) || !pureArm(ae, se, lt)) {
            return false;
        }
        if (armCost(at, st) + armCost(ae, se) > ifConvMaxCost) {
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
    private boolean convertShortCircuit(Func f, Block b, Instr t) {
        Block bt = t.blocks.get(0);
        Block join = t.blocks.get(1);
        if (bt == join || !f.blocks.contains(bt) || !f.blocks.contains(join)) {
            return false;
        }
        Map<Block, List<Block>> preds = predsOf(f);
        if (!singlePredFrom(preds, bt, b)) {
            return false;
        }
        Instr tt = bt.term();
        if (tt == null || tt.op != Op.BR || tt.blocks.size() != 1 || tt.blocks.get(0) != join) {
            return false;
        }
        List<Block> pj = preds.get(join);
        if (pj == null || pj.size() != 2 || !pj.contains(bt) || !pj.contains(b)) {
            return false;
        }
        List<Instr> at = arm(bt);
        if (at.isEmpty()) {
            return false;
        }
        Instr st = trailingStore(at);
        Set<String> before = loadKeys(arm(b));
        if (!pureArm(at, st, before)) {
            return false;
        }
        if (armCost(at, st) > ifConvMaxCost) {
            return false;
        }
        if (st != null && !readableAddr(st.arg(1))) {
            return false;
        }
        List<Instr> phis = new ArrayList<>();
        List<Value> fromArm = new ArrayList<>();
        List<Value> fromB = new ArrayList<>();
        for (Instr p : join.ins) {
            if (p.op != Op.PHI) {
                break;
            }
            Value va = argFrom(p, bt);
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
            Instr old = Instr.of(Op.LOAD, ty, st.arg(1));
            old.aux = ty;
            old.bb = b;
            b.ins.add(old);
            Instr sel = Instr.of(Op.SELECT, ty, cond, st.arg(0), old);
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
            Instr sel = Instr.of(Op.SELECT, phis.get(k).ty, cond, fromArm.get(k), fromB.get(k));
            sel.bb = b;
            b.ins.add(sel);
            sels.add(sel);
        }
        Instr br = new Instr(Op.BR);
        br.bb = b;
        br.blocks.add(join);
        b.ins.add(br);
        f.blocks.remove(bt);
        for (int k = 0; k < phis.size(); k++) {
            Instr p = phis.get(k);
            Dom.replaceAllUses(f, p, sels.get(k));
            join.ins.remove(p);
        }
        return true;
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

    private static Instr trailingStore(List<Instr> arm) {
        if (arm.isEmpty()) {
            return null;
        }
        Instr last = arm.get(arm.size() - 1);
        return last.op == Op.STORE ? last : null;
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
        Dom dom = new Dom(f);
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
                    if (!i.isTerminator()) {
                        size++;
                    }
                }
            }
            int factor = size <= 6 ? 8 : size <= 18 ? 4 : size <= 40 ? 2 : 0;
            if (factor == 0) {
                continue;
            }
            Unroll pass = new Unroll(f, labelSeed++);
            if (pass.run(dom, loop, factor)) {
                unrolled.add(loop.header);
                return true;
            }
        }
        return false;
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
        boolean writes = false;
        for (Block b : loop.blocks) {
            for (Instr i : b.ins) {
                if (i.op == Op.STORE || i.op == Op.CALL) {
                    writes = true;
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
                    boolean eligible = i.op.isSpeculatable() || (i.op == Op.LOAD && !writes);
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
