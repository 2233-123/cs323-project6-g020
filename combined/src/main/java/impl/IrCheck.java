package impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import impl.Ir.Block;
import impl.Ir.Func;
import impl.Ir.Instr;
import impl.Ir.Module;
import impl.Ir.Op;
import impl.Ir.Param;
import impl.Ir.Value;

/** Development-time verifier: SSA dominance and well formed terminators. */
final class IrCheck {

    private IrCheck() {
    }

    static void verify(Module mod) {
        for (Func f : mod.funcs) {
            if (f.external) {
                continue;
            }
            verify(f);
        }
    }

    private static void verify(Func f) {
        for (Block b : f.blocks) {
            Instr term = b.term();
            if (term == null) {
                throw new IllegalStateException("[" + f.symbol + "] block " + b.label + " is not terminated");
            }
            boolean seenNonPhi = false;
            for (Instr i : b.ins) {
                if (i.op == Op.PHI) {
                    if (seenNonPhi) {
                        throw new IllegalStateException("[" + f.symbol + "] phi after non-phi in " + b.label);
                    }
                    if (i.bb != b) {
                        throw new IllegalStateException("[" + f.symbol + "] phi with wrong owner");
                    }
                } else {
                    seenNonPhi = true;
                }
                if (i == term && i != b.ins.get(b.ins.size() - 1)) {
                    throw new IllegalStateException("[" + f.symbol + "] terminator not last in " + b.label);
                }
            }
        }
        Map<Block, List<Block>> preds = new LinkedHashMap<>();
        for (Block b : f.blocks) {
            preds.put(b, new ArrayList<>());
        }
        for (Block b : f.blocks) {
            for (Block s : b.term().blocks) {
                if (!preds.containsKey(s)) {
                    throw new IllegalStateException("[" + f.symbol + "] edge to unknown block");
                }
                preds.get(s).add(b);
            }
        }
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                if (i.op != Op.PHI) {
                    break;
                }
                // A terminator may carry two edges to the same successor (legal in
                // LLVM, e.g. br i1 %c, %x, %x). The phi then lists that block once
                // per edge, which is exactly what the encoding allows, so compare
                // edge multisets rather than sets: rejecting the duplicate used to
                // throw away the whole optimised pipeline for such a function.
                Map<Block, Integer> need = new LinkedHashMap<>();
                for (Block p : preds.get(b)) {
                    need.merge(p, 1, Integer::sum);
                }
                Map<Block, Integer> got = new LinkedHashMap<>();
                for (Block p : i.blocks) {
                    got.merge(p, 1, Integer::sum);
                }
                if (!got.equals(need)) {
                    throw new IllegalStateException("[" + f.symbol + "] phi inputs " + i.blocks
                            + " do not match predecessors " + preds.get(b) + " in " + b.label);
                }
                if (i.args.size() != i.blocks.size()) {
                    throw new IllegalStateException("[" + f.symbol + "] phi arity mismatch");
                }
            }
        }
        Dom dom = new Dom(f);
        Map<Value, Block> home = new HashMap<>();
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                home.put(i, b);
            }
        }
        for (Param p : f.params) {
            home.put(p, f.entry());
        }
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                for (int k = 0; k < i.args.size(); k++) {
                    Value v = i.args.get(k);
                    Block def = home.get(v);
                    if (def == null) {
                        continue; // constant, symbol or undefined
                    }
                    if (i.op == Op.PHI) {
                        Block edge = i.blocks.get(k);
                        if (!dom.dominates(def, edge)) {
                            throw new IllegalStateException("[" + f.symbol + "] phi input " + v
                                    + " not dominated on edge from " + edge + " in " + b.label);
                        }
                    } else if (!dom.dominates(def, b)) {
                        throw new IllegalStateException("[" + f.symbol + "] operand " + v
                                + " defined in " + def + " does not dominate " + b.label);
                    }
                }
            }
        }
    }
}
