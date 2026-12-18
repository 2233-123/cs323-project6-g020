package impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import impl.Ir.Block;
import impl.Ir.Func;
import impl.Ir.Instr;
import impl.Ir.Op;
import impl.Ir.Param;
import impl.Ir.Value;

/** CFG, dominator tree, dominance frontiers and natural loops. */
final class Dom {

    final Func fn;
    final Map<Block, List<Block>> preds = new LinkedHashMap<>();
    final Map<Block, List<Block>> succs = new LinkedHashMap<>();
    final Map<Block, Block> idom = new LinkedHashMap<>();
    final Map<Block, List<Block>> children = new LinkedHashMap<>();
    final Map<Block, Set<Block>> frontier = new LinkedHashMap<>();
    final List<Block> order = new ArrayList<>();
    final Map<Block, Integer> rpo = new HashMap<>();

    Dom(Func fn) {
        this.fn = fn;
        for (Block b : fn.blocks) {
            preds.put(b, new ArrayList<>());
            succs.put(b, new ArrayList<>());
            children.put(b, new ArrayList<>());
            frontier.put(b, new LinkedHashSet<>());
        }
        for (Block b : fn.blocks) {
            Instr t = b.term();
            if (t == null) {
                throw new IllegalStateException("block " + b + " has no terminator");
            }
            for (Block s : t.blocks) {
                succs.get(b).add(s);
                preds.get(s).add(b);
            }
        }
        computeOrder();
        computeIdom();
        computeFrontier();
    }

    private void computeOrder() {
        Set<Block> seen = new HashSet<>();
        List<Block> post = new ArrayList<>();
        // Iterative DFS post-order.
        List<Block> stack = new ArrayList<>();
        List<Integer> index = new ArrayList<>();
        Block entry = fn.entry();
        stack.add(entry);
        index.add(0);
        seen.add(entry);
        while (!stack.isEmpty()) {
            int top = stack.size() - 1;
            Block b = stack.get(top);
            int i = index.get(top);
            List<Block> ss = succs.get(b);
            if (i < ss.size()) {
                index.set(top, i + 1);
                Block s = ss.get(i);
                if (seen.add(s)) {
                    stack.add(s);
                    index.add(0);
                }
            } else {
                post.add(b);
                stack.remove(top);
                index.remove(top);
            }
        }
        for (int i = post.size() - 1; i >= 0; i--) {
            order.add(post.get(i));
        }
        for (int i = 0; i < order.size(); i++) {
            rpo.put(order.get(i), i);
        }
    }

    private void computeIdom() {
        Block entry = fn.entry();
        idom.put(entry, entry);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Block b : order) {
                if (b == entry) {
                    continue;
                }
                Block candidate = null;
                for (Block p : preds.get(b)) {
                    if (!idom.containsKey(p)) {
                        continue;
                    }
                    candidate = candidate == null ? p : intersect(p, candidate);
                }
                if (candidate != null && idom.get(b) != candidate) {
                    idom.put(b, candidate);
                    changed = true;
                }
            }
        }
        for (Block b : order) {
            if (b != entry) {
                children.get(idom.get(b)).add(b);
            }
        }
    }

    private Block intersect(Block a, Block b) {
        while (a != b) {
            while (rpo.get(a) > rpo.get(b)) {
                a = idom.get(a);
            }
            while (rpo.get(b) > rpo.get(a)) {
                b = idom.get(b);
            }
        }
        return a;
    }

    private void computeFrontier() {
        for (Block b : order) {
            List<Block> ps = preds.get(b);
            if (ps.size() < 2) {
                continue;
            }
            for (Block p : ps) {
                Block runner = p;
                while (runner != null && runner != idom.get(b)) {
                    frontier.get(runner).add(b);
                    if (runner == idom.get(runner)) {
                        break;
                    }
                    runner = idom.get(runner);
                }
            }
        }
    }

    boolean dominates(Block a, Block b) {
        Block x = b;
        while (x != null) {
            if (x == a) {
                return true;
            }
            Block next = idom.get(x);
            if (next == x) {
                return false;
            }
            x = next;
        }
        return false;
    }

    /* ------------------------------------------------------------------ */
    /* Natural loops                                                       */
    /* ------------------------------------------------------------------ */

    static final class Loop {
        final Block header;
        final Set<Block> body = new LinkedHashSet<>();
        final List<Block> blocks = new ArrayList<>();

        Loop(Block header) {
            this.header = header;
        }
    }

    List<Loop> loops() {
        Map<Block, Loop> byHeader = new LinkedHashMap<>();
        for (Block b : order) {
            for (Block s : succs.get(b)) {
                if (!dominates(s, b)) {
                    continue;
                }
                Loop loop = byHeader.computeIfAbsent(s, Loop::new);
                if (!loop.body.contains(s)) {
                    loop.body.add(s);
                }
                List<Block> work = new ArrayList<>();
                if (!loop.body.contains(b)) {
                    loop.body.add(b);
                }
                work.add(b);
                while (!work.isEmpty()) {
                    Block x = work.remove(work.size() - 1);
                    for (Block p : preds.get(x)) {
                        if (loop.body.add(p)) {
                            work.add(p);
                        }
                    }
                }
            }
        }
        List<Loop> out = new ArrayList<>();
        for (Loop loop : byHeader.values()) {
            for (Block b : order) {
                if (loop.body.contains(b)) {
                    loop.blocks.add(b);
                }
            }
            out.add(loop);
        }
        out.sort((x, y) -> Integer.compare(x.blocks.size(), y.blocks.size()));
        return out;
    }

    /* ------------------------------------------------------------------ */
    /* Editing helpers                                                     */
    /* ------------------------------------------------------------------ */

    /** Redirects every edge {@code from -> oldTarget} to {@code newTarget}. */
    void redirect(Block from, Block oldTarget, Block newTarget) {
        Instr t = from.term();
        for (int i = 0; i < t.blocks.size(); i++) {
            if (t.blocks.get(i) == oldTarget) {
                t.blocks.set(i, newTarget);
            }
        }
    }

    /** Removes the edge {@code from -> to} and the matching phi inputs. */
    void dropEdge(Block from, Block to) {
        Instr t = to.term();
        for (Instr phi : to.ins) {
            if (phi.op != Op.PHI) {
                break;
            }
            int at = phi.blocks.indexOf(from);
            if (at >= 0) {
                phi.blocks.remove(at);
                phi.args.remove(at);
            }
        }
        if (t != null) {
            // nothing else to update: the successor list is rebuilt on demand
        }
    }

    /* ------------------------------------------------------------------ */
    /* Static utilities                                                    */
    /* ------------------------------------------------------------------ */

    static void replaceAllUses(Func fn, Value from, Value to) {
        for (Block b : fn.blocks) {
            for (Instr i : b.ins) {
                for (int k = 0; k < i.args.size(); k++) {
                    if (i.args.get(k) == from) {
                        i.args.set(k, to);
                    }
                }
            }
        }
    }

    /** Number of instruction operands that refer to each value. */
    static Map<Value, Integer> useCounts(Func fn) {
        Map<Value, Integer> uses = new HashMap<>();
        for (Block b : fn.blocks) {
            for (Instr i : b.ins) {
                for (Value v : i.args) {
                    uses.merge(v, 1, Integer::sum);
                }
            }
        }
        return uses;
    }

    static List<Block> allBlocks(Func fn) {
        return fn.blocks;
    }

    static boolean isParam(Value v) {
        return v instanceof Param;
    }
}
