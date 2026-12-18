package impl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import impl.Ir.Block;
import impl.Ir.Const;
import impl.Ir.Func;
import impl.Ir.Instr;
import impl.Ir.Op;
import impl.Ir.Param;
import impl.Ir.Symbol;
import impl.Ir.Value;

/**
 * Dominator-tree Global Value Numbering (GVN) with memory forwarding.
 *
 * <p>Performs a scoped preorder walk over the dominator tree:</p>
 * <ul>
 *   <li>Pure instructions are keyed by normalized (op, pred, ty, aux, operands),
 *       canonicalizing commutative operations so {@code a + b} and {@code b + a}
 *       share the same value number across dominated blocks.</li>
 *   <li>Memory accesses ({@code LOAD} and {@code STORE}) track known values per
 *       structural address key within each basic block, and also propagate across
 *       dominated single-entry regions when no intervening store or call may
 *       alias the base object. This eliminates redundant loads across {@code if}
 *       guards (e.g. {@code if (a[i] > 0) s += a[i];}) and struct field accesses
 *       (e.g. {@code bodies[i].x}) as well as forwarding store-to-load pairs and
 *       removing locally dead overwritten stores.</li>
 * </ul>
 */
final class Gvn {

    private Gvn() {
    }

    /** Identifies the underlying base memory object (alloca, global, or param), or null. */
    static Object baseObject(Value ptr) {
        Set<Value> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Value> work = new ArrayDeque<>();
        work.add(ptr);
        Object base = null;
        while (!work.isEmpty()) {
            Value v = work.poll();
            if (v instanceof Symbol) {
                String sym = ((Symbol) v).text;
                if (base != null && !base.equals(sym)) {
                    return null;
                }
                base = sym;
            } else if (v instanceof Param) {
                if (base != null && base != v) {
                    return null;
                }
                base = v;
            } else if (v instanceof Instr) {
                Instr i = (Instr) v;
                if (i.op == Op.ALLOCA) {
                    if (base != null && base != i) {
                        return null;
                    }
                    base = i;
                } else if (i.op == Op.GEP && !i.args.isEmpty()) {
                    work.add(i.arg(0));
                } else if (i.op == Op.PHI) {
                    if (seen.add(i)) {
                        for (Value a : i.args) {
                            work.add(a);
                        }
                    }
                } else {
                    return null;
                }
            } else {
                return null;
            }
        }
        return base;
    }

    /**
     * Conservative alias query between two base objects returned by {@link #baseObject}.
     * Two distinct allocas, two distinct globals, or an alloca vs a global/param never alias.
     * Two Params or a Param vs a global may alias (SPL passes arrays as pointers).
     */
    static boolean mayAliasBase(Object a, Object b) {
        if (a == null || b == null) {
            return true;
        }
        if (a.equals(b)) {
            return true;
        }
        boolean aAlloca = a instanceof Instr && ((Instr) a).op == Op.ALLOCA;
        boolean bAlloca = b instanceof Instr && ((Instr) b).op == Op.ALLOCA;
        if (aAlloca || bAlloca) {
            return false;
        }
        boolean aGlobal = a instanceof String;
        boolean bGlobal = b instanceof String;
        if (aGlobal && bGlobal) {
            return false;
        }
        // Remaining cases involve at least one Param and another Param or Global.
        return true;
    }

    static boolean run(Func f) {
        if (f.blocks.isEmpty()) {
            return false;
        }
        Dom dom = new Dom(f);
        State st = new State(f, dom);
        st.visit(f.entry(), new HashMap<>());
        return st.changed;
    }

    private static final class MemEntry {
        final Value val;
        final Object base;
        final String addrKey;
        final Ir.Ty ty;

        MemEntry(Value val, Object base, String addrKey, Ir.Ty ty) {
            this.val = val;
            this.base = base;
            this.addrKey = addrKey;
            this.ty = ty;
        }
    }

    private static final class State {
        final Func fn;
        final Dom dom;
        final Map<List<Object>, Value> exprs = new HashMap<>();
        boolean changed;

        State(Func fn, Dom dom) {
            this.fn = fn;
            this.dom = dom;
        }

        void visit(Block b, Map<String, MemEntry> incomingMem) {
            List<List<Object>> addedExprs = new ArrayList<>();
            // If block has multiple predecessors (e.g. loop header or merge), clear memory
            // knowledge from the dominator unless every predecessor path is known clean.
            // Inheriting memory only across single-predecessor edges is trivially sound!
            List<Block> ps = dom.preds.get(b);
            Map<String, MemEntry> mem = (ps != null && ps.size() == 1)
                    ? new HashMap<>(incomingMem)
                    : new HashMap<>();

            // Track local unread stores in this block for block-local DSE.
            Map<String, Instr> unreadStore = new HashMap<>();

            for (int k = 0; k < b.ins.size(); ) {
                Instr i = b.ins.get(k);
                if (i.op == Op.CALL) {
                    mem.clear();
                    unreadStore.clear();
                    k++;
                    continue;
                }
                if (i.op == Op.STORE && i.args.size() == 2) {
                    Value val = i.arg(0);
                    Value ptr = i.arg(1);
                    String akey = addrKey(ptr);
                    Object base = baseObject(ptr);
                    String fullKey = akey + "/" + val.ty;

                    // Dead store elimination: same exact address overwritten before any read.
                    Instr prevStore = unreadStore.get(fullKey);
                    if (prevStore != null) {
                        int prevIdx = b.ins.indexOf(prevStore);
                        if (prevIdx >= 0 && prevIdx < k) {
                            b.ins.remove(prevIdx);
                            k--;
                            changed = true;
                        }
                    }

                    // Invalidate any cached memory entries that might alias this store.
                    invalidateAliased(mem, base, akey);
                    invalidateUnreadAliased(unreadStore, base, akey);

                    // Record the stored value for subsequent loads from the same address.
                    mem.put(fullKey, new MemEntry(val, base, akey, val.ty));
                    unreadStore.put(fullKey, i);
                    k++;
                    continue;
                }
                if (i.op == Op.LOAD && i.args.size() == 1) {
                    Value ptr = i.arg(0);
                    String akey = addrKey(ptr);
                    Object base = baseObject(ptr);
                    String fullKey = akey + "/" + i.ty;

                    // Any aliased unread store is now observed.
                    invalidateUnreadAliased(unreadStore, base, akey);

                    MemEntry hit = mem.get(fullKey);
                    if (hit != null && hit.ty.equals(i.ty)) {
                        Dom.replaceAllUses(fn, i, hit.val);
                        b.ins.remove(k);
                        changed = true;
                        continue;
                    }
                    mem.put(fullKey, new MemEntry(i, base, akey, i.ty));
                    k++;
                    continue;
                }
                if (i.op.isPure() && i.op != Op.PHI) {
                    List<Object> key = exprKey(i);
                    Value prev = exprs.get(key);
                    if (prev != null) {
                        Dom.replaceAllUses(fn, i, prev);
                        b.ins.remove(k);
                        changed = true;
                        continue;
                    }
                    exprs.put(key, i);
                    addedExprs.add(key);
                }
                k++;
            }

            // Recurse into dominator-tree children.
            for (Block child : dom.children.get(b)) {
                visit(child, mem);
            }

            // Pop expression bindings added in this block.
            for (List<Object> key : addedExprs) {
                exprs.remove(key);
            }
        }

        private static void invalidateAliased(Map<String, MemEntry> mem, Object storeBase, String storeKey) {
            if (mem.isEmpty()) {
                return;
            }
            mem.entrySet().removeIf(e -> {
                MemEntry m = e.getValue();
                if (m.addrKey.equals(storeKey)) {
                    return true;
                }
                if (!mayAliasBase(m.base, storeBase)) {
                    return false;
                }
                // Even within the same base object, distinct constant GEP offsets
                // on the same parent pointer (e.g. struct fields or a[0] vs a[1]) cannot alias.
                return !knownDistinctStaticOffsets(m.addrKey, storeKey);
            });
        }

        private static void invalidateUnreadAliased(Map<String, Instr> unread, Object base, String key) {
            if (unread.isEmpty()) {
                return;
            }
            unread.entrySet().removeIf(e -> {
                Instr st = e.getValue();
                Object sb = baseObject(st.arg(1));
                String sk = addrKey(st.arg(1));
                if (sk.equals(key)) {
                    return true;
                }
                if (!mayAliasBase(sb, base)) {
                    return false;
                }
                return !knownDistinctStaticOffsets(sk, key);
            });
        }

        /**
         * Fast check: two GEP keys with identical prefix and last index both constant
         * integers that differ (e.g., struct fields {@code p[i].x} vs {@code p[i].y})
         * cannot alias each other.
         */
        private static boolean knownDistinctStaticOffsets(String k1, String k2) {
            if (!k1.startsWith("gep[") || !k2.startsWith("gep[")) {
                return false;
            }
            int s1 = k1.lastIndexOf("[k");
            int s2 = k2.lastIndexOf("[k");
            if (s1 < 0 || s1 != s2) {
                return false;
            }
            if (!k1.regionMatches(0, k2, 0, s1)) {
                return false;
            }
            int e1 = k1.indexOf(']', s1);
            int e2 = k2.indexOf(']', s2);
            if (e1 < 0 || e2 < 0) {
                return false;
            }
            // Suffix (type) must match so element sizes match.
            if (!k1.substring(e1).equals(k2.substring(e2))) {
                return false;
            }
            return !k1.substring(s1, e1).equals(k2.substring(s2, e2));
        }

        private static List<Object> exprKey(Instr i) {
            List<Object> key = new ArrayList<>(4 + i.args.size());
            key.add(i.op);
            key.add(i.pred);
            key.add(i.ty);
            key.add(i.aux);
            if (isCommutative(i) && i.args.size() == 2) {
                Value a = i.arg(0);
                Value b = i.arg(1);
                if (orderKey(a) > orderKey(b)) {
                    key.add(b);
                    key.add(a);
                } else {
                    key.add(a);
                    key.add(b);
                }
            } else {
                for (Value a : i.args) {
                    key.add(a instanceof Const ? constKey((Const) a) : a);
                }
            }
            return key;
        }

        private static Object constKey(Const c) {
            return "C:" + c.ty + ":" + c.raw;
        }

        private static boolean isCommutative(Instr i) {
            switch (i.op) {
                case ADD: case MUL: case AND: case OR: case XOR:
                    return true;
                case ICMP:
                    return "eq".equals(i.pred) || "ne".equals(i.pred);
                default:
                    return false;
            }
        }

        private static long orderKey(Value v) {
            if (v instanceof Const) {
                return Long.MIN_VALUE + ((Const) v).raw;
            }
            return System.identityHashCode(v);
        }

        private static String addrKey(Value v) {
            if (v == null) {
                return "null";
            }
            if (v instanceof Const) {
                Const c = (Const) v;
                return "k" + c.ty + ":" + c.raw;
            }
            if (v instanceof Symbol) {
                return "g:" + ((Symbol) v).text;
            }
            if (v instanceof Param) {
                return "p#" + System.identityHashCode(v);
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
    }
}
