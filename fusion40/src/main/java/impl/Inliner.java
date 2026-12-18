package impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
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
import impl.Ir.Ty;
import impl.Ir.Value;

/**
 * Inlines small SPL functions. Every SPL value is already in SSA form, so a
 * call replacement is a pure substitution: parameters are bound to the argument
 * values and the single exit point collects the returned values in a phi.
 */
final class Inliner {

    private static final int SIZE_LIMIT = 90;
    private static final int SINGLE_SITE_LIMIT = 240;
    private static final int CALLER_GROWTH_LIMIT = 4000;
    private static final int SITES_PER_FUNCTION = 60;

    private final Module mod;
    private int labelSeed;

    Inliner(Module mod) {
        this.mod = mod;
    }

    void run() {
        Set<Func> recursive = recursiveFunctions();
        for (int round = 0; round < 4; round++) {
            Map<String, Integer> callCounts = countCallSites();
            boolean changed = false;
            for (Func caller : mod.funcs) {
                if (caller.external) {
                    continue;
                }
                changed |= inlineInto(caller, recursive, callCounts);
            }
            if (!changed) {
                break;
            }
        }
    }

    private Map<String, Integer> countCallSites() {
        Map<String, Integer> counts = new HashMap<>();
        for (Func f : mod.funcs) {
            if (f.external) {
                continue;
            }
            for (Block b : f.blocks) {
                for (Instr i : b.ins) {
                    if (i.op == Op.CALL && i.pred != null) {
                        counts.merge(i.pred, 1, Integer::sum);
                    }
                }
            }
        }
        return counts;
    }

    /* ------------------------------------------------------------------ */
    /* Recursion analysis                                                  */
    /* ------------------------------------------------------------------ */

    private Set<Func> recursiveFunctions() {
        Map<Func, Set<Func>> graph = new IdentityHashMap<>();
        for (Func f : mod.funcs) {
            if (f.external) {
                continue;
            }
            Set<Func> edges = new LinkedHashSet<>();
            for (Block b : f.blocks) {
                for (Instr i : b.ins) {
                    if (i.op == Op.CALL) {
                        Func callee = mod.func(i.pred);
                        if (callee != null) {
                            edges.add(callee);
                        }
                    }
                }
            }
            graph.put(f, edges);
        }
        Set<Func> recursive = new LinkedHashSet<>();
        for (Func f : graph.keySet()) {
            Set<Func> seen = new LinkedHashSet<>();
            List<Func> work = new ArrayList<>(graph.get(f));
            while (!work.isEmpty()) {
                Func next = work.remove(work.size() - 1);
                if (next == f) {
                    recursive.add(f);
                    break;
                }
                if (!seen.add(next)) {
                    continue;
                }
                Set<Func> edges = graph.get(next);
                if (edges != null) {
                    work.addAll(edges);
                }
            }
        }
        return recursive;
    }

    /* ------------------------------------------------------------------ */
    /* Inlining                                                            */
    /* ------------------------------------------------------------------ */

    private boolean inlineInto(Func caller, Set<Func> recursive, Map<String, Integer> callCounts) {
        boolean any = false;
        int sites = 0;
        for (Block block : new ArrayList<>(caller.blocks)) {
            for (Instr call : new ArrayList<>(block.ins)) {
                if (call.op != Op.CALL) {
                    continue;
                }
                if (block.ins.indexOf(call) < 0) {
                    continue;
                }
                Func callee = mod.func(call.pred);
                if (callee == null || callee.external || callee == caller
                        || recursive.contains(callee)
                        || !eligible(callee, callCounts.getOrDefault(callee.symbol, 2))
                        || count(caller) > CALLER_GROWTH_LIMIT
                        || sites >= SITES_PER_FUNCTION) {
                    continue;
                }
                if (call.args.size() != callee.params.size()) {
                    continue;
                }
                inline(caller, block, call, callee);
                sites++;
                any = true;
            }
        }
        return any;
    }

    private static boolean eligible(Func callee, int callSites) {
        if (callee.ret != null && callee.ret.isAggregate()) {
            return false;
        }
        for (Param p : callee.params) {
            if (p.ty.isAggregate()) {
                return false;
            }
        }
        int limit = callSites <= 1 ? SINGLE_SITE_LIMIT : SIZE_LIMIT;
        return count(callee) <= limit;
    }

    private static int count(Func f) {
        int n = 0;
        for (Block b : f.blocks) {
            n += b.ins.size();
        }
        return n;
    }

    private void inline(Func caller, Block block, Instr call, Func callee) {
        Map<Value, Value> subst = new IdentityHashMap<>();
        for (int i = 0; i < callee.params.size(); i++) {
            subst.put(callee.params.get(i), call.args.get(i));
        }

        Block cont = new Block(caller, unique(caller, "inl.cont"));
        caller.blocks.add(cont);
        int at = block.ins.indexOf(call);
        while (block.ins.size() > at + 1) {
            Instr moved = block.ins.remove(at + 1);
            cont.add(moved);
        }
        block.ins.remove(at);
        // Any successor of the split block now arrives from `cont`, not `block`.
        Instr contTerm = cont.term();
        if (contTerm != null) {
            for (Block succ : contTerm.blocks) {
                for (Instr phi : succ.ins) {
                    if (phi.op != Op.PHI) {
                        break;
                    }
                    for (int k = 0; k < phi.blocks.size(); k++) {
                        if (phi.blocks.get(k) == block) {
                            phi.blocks.set(k, cont);
                        }
                    }
                }
            }
        }

        Map<Block, Block> blockMap = new IdentityHashMap<>();
        for (Block b : callee.blocks) {
            Block clone = new Block(caller, unique(caller, "inl"));
            caller.blocks.add(caller.blocks.indexOf(cont), clone);
            blockMap.put(b, clone);
        }

        Map<Instr, Instr> cloneMap = new IdentityHashMap<>();
        for (Block b : callee.blocks) {
            Block clone = blockMap.get(b);
            for (Instr i : b.ins) {
                Instr c = new Instr(i.op);
                c.ty = i.ty;
                c.pred = i.pred;
                c.aux = i.aux;
                clone.add(c);
                cloneMap.put(i, c);
            }
        }

        List<Block> returnBlocks = new ArrayList<>();
        List<Value> returnValues = new ArrayList<>();
        for (Block b : callee.blocks) {
            Block clone = blockMap.get(b);
            for (int k = 0; k < b.ins.size(); k++) {
                Instr original = b.ins.get(k);
                Instr copy = clone.ins.get(k);
                if (original.op == Op.RET) {
                    Value value = original.args.isEmpty() ? null
                            : map(original.arg(0), subst, cloneMap);
                    Instr br = new Instr(Op.BR);
                    br.blocks.add(cont);
                    clone.ins.set(k, br);
                    br.bb = clone;
                    returnBlocks.add(clone);
                    returnValues.add(value);
                    continue;
                }
                for (Value a : original.args) {
                    copy.args.add(map(a, subst, cloneMap));
                }
                if (original.op == Op.PHI) {
                    for (Block pb : original.blocks) {
                        copy.blocks.add(blockMap.get(pb));
                    }
                } else {
                    for (Block tb : original.blocks) {
                        copy.blocks.add(blockMap.get(tb));
                    }
                }
            }
        }

        Instr br = new Instr(Op.BR);
        br.blocks.add(blockMap.get(callee.entry()));
        block.add(br);

        boolean returnsValue = callee.ret != null && !returnValues.isEmpty()
                && returnValues.get(0) != null;
        if (returnsValue) {
            Instr phi = new Instr(Op.PHI);
            phi.ty = callee.ret;
            phi.bb = cont;
            for (int i = 0; i < returnBlocks.size(); i++) {
                phi.args.add(returnValues.get(i));
                phi.blocks.add(returnBlocks.get(i));
            }
            cont.ins.add(0, phi);
            Dom.replaceAllUses(caller, call, phi);
        }
    }

    private static Value map(Value v, Map<Value, Value> subst, Map<Instr, Instr> cloneMap) {
        Value replaced = subst.get(v);
        if (replaced != null) {
            return replaced;
        }
        Value cloned = cloneMap.get(v);
        if (cloned != null) {
            return cloned;
        }
        return v;
    }

    private String unique(Func f, String base) {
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

    /* ------------------------------------------------------------------ */
    /* Unused function removal                                             */
    /* ------------------------------------------------------------------ */

    static void dropUnused(Module mod) {
        Set<String> used = new LinkedHashSet<>();
        used.add("@main0");
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Func f : mod.funcs) {
                if (f.external || !used.contains(f.symbol)) {
                    continue;
                }
                for (Block b : f.blocks) {
                    for (Instr i : b.ins) {
                        if (i.op == Op.CALL && used.add(i.pred)) {
                            changed = true;
                        }
                    }
                }
            }
        }
        List<Func> keep = new ArrayList<>();
        for (Func f : mod.funcs) {
            if (f.external || used.contains(f.symbol)) {
                keep.add(f);
            }
        }
        mod.funcs.clear();
        mod.funcs.addAll(keep);
    }
}
