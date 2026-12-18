package impl;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Set;

import impl.Ir.Block;
import impl.Ir.Func;
import impl.Ir.Instr;
import impl.Ir.Op;
import impl.Ir.Value;

/**
 * Mark-and-sweep Dead Code Elimination (DCE).
 *
 * <p>Unlike simple use-count DCE, mark-sweep starts from instructions with
 * observable effects (stores, calls, terminators) and traces operand
 * definitions backward. Any instruction not reachable from these roots is
 * removed — including dead cycles such as unused induction phis paired with
 * their stepping {@code add} or {@code getelementptr} updates.</p>
 */
final class Dce {

    private Dce() {
    }

    static boolean run(Func f) {
        Set<Instr> live = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Instr> work = new ArrayDeque<>();

        // 1. Seed worklist with all side-effecting and control-flow instructions.
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                if (isRoot(i) && live.add(i)) {
                    work.add(i);
                }
            }
        }

        // 2. Backward closure over SSA value definitions.
        while (!work.isEmpty()) {
            Instr cur = work.poll();
            for (Value arg : cur.args) {
                if (arg instanceof Instr) {
                    Instr def = (Instr) arg;
                    if (live.add(def)) {
                        work.add(def);
                    }
                }
            }
        }

        // 3. Sweep every unmarked instruction.
        boolean changed = false;
        for (Block b : f.blocks) {
            for (int k = 0; k < b.ins.size(); ) {
                Instr i = b.ins.get(k);
                if (!live.contains(i)) {
                    b.ins.remove(k);
                    changed = true;
                } else {
                    k++;
                }
            }
        }
        return changed;
    }

    private static boolean isRoot(Instr i) {
        if (i.hasSideEffect() || i.isTerminator()) {
            return true;
        }
        if (i.op == Op.SDIV || i.op == Op.SREM || i.op == Op.UDIV || i.op == Op.UREM) {
            Ir.Const dc = i.args.size() >= 2 ? i.constArg(1) : null;
            return dc == null || dc.raw == 0;
        }
        return false;
    }
}
