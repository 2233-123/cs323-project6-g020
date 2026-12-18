package impl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import impl.Ir.Block;
import impl.Ir.Const;
import impl.Ir.Field;
import impl.Ir.Func;
import impl.Ir.Instr;
import impl.Ir.Module;
import impl.Ir.Op;
import impl.Ir.Ty;
import impl.Ir.Value;

/**
 * Array-of-Structs to Struct-of-Arrays (AoS -> SoA) memory layout transform.
 *
 * <p>When a local array of flat integer structs (e.g. {@code struct Body a[8192]})
 * never escapes — every access strictly indexes an element {@code a[i]} and then
 * immediately selects a constant {@code i32} field {@code .f} for a scalar load
 * or store — splitting {@code a} into one contiguous {@code [N x i32]} array per
 * field removes strided struct addressing, improves cache-line utilization, and
 * makes loops over struct fields directly eligible for SIMD vectorisation.</p>
 */
final class AosToSoa {

    private AosToSoa() {
    }

    static boolean run(Module mod, Func f) {
        if (f.external || f.blocks.isEmpty()) {
            return false;
        }
        Block entry = f.entry();
        List<Instr> candidates = new ArrayList<>();
        for (Instr i : entry.ins) {
            if (i.op == Op.ALLOCA && i.aux != null && i.aux.kind == Ir.TK.ARRAY
                    && i.aux.elem != null && i.aux.elem.kind == Ir.TK.STRUCT && i.aux.len > 0) {
                candidates.add(i);
            }
        }
        if (candidates.isEmpty()) {
            return false;
        }

        // Build use lists once for the function.
        Map<Value, List<Instr>> uses = new IdentityHashMap<>();
        for (Block b : f.blocks) {
            for (Instr i : b.ins) {
                for (Value a : i.args) {
                    if (a instanceof Instr) {
                        uses.computeIfAbsent(a, k -> new ArrayList<>()).add(i);
                    }
                }
            }
        }

        boolean any = false;
        for (Instr arr : candidates) {
            String structName = arr.aux.elem.structName();
            List<Field> fields = mod.structs.get(structName);
            if (fields == null || fields.size() < 2) {
                continue;
            }
            boolean allInt32 = true;
            for (Field fld : fields) {
                if (fld.ty != Ty.I32) {
                    allInt32 = false;
                    break;
                }
            }
            if (!allInt32) {
                continue;
            }

            // Validate every use chain: arr -> elemGep(0, idx) -> fieldGep(0, constF) -> load/store.
            List<Instr> elemGeps = uses.getOrDefault(arr, Collections.emptyList());
            if (elemGeps.isEmpty()) {
                continue;
            }
            boolean safe = true;
            List<Rewrite> rewrites = new ArrayList<>();
            for (Instr eg : elemGeps) {
                if (eg.op != Op.GEP || eg.args.size() != 3 || eg.arg(0) != arr
                        || eg.constArg(1) == null || eg.constArg(1).i32() != 0
                        || eg.aux == null || !eg.aux.equals(arr.aux)) {
                    safe = false;
                    break;
                }
                Value idx = eg.arg(2);
                List<Instr> egUses = uses.getOrDefault(eg, Collections.emptyList());
                for (Instr u : egUses) {
                    // Direct field-0 access after zero-offset GEP folding (or explicit field GEP).
                    if (u.op == Op.GEP && u.args.size() == 3 && u.arg(0) == eg
                            && u.aux != null && u.aux.equals(arr.aux.elem)
                            && u.constArg(1) != null && u.constArg(1).i32() == 0
                            && u.constArg(2) != null) {
                        int fieldIdx = u.constArg(2).i32();
                        if (fieldIdx < 0 || fieldIdx >= fields.size()) {
                            safe = false;
                            break;
                        }
                        if (!onlyScalarMemUses(u, uses)) {
                            safe = false;
                            break;
                        }
                        rewrites.add(new Rewrite(u, idx, fieldIdx));
                    } else if ((u.op == Op.LOAD && u.arg(0) == eg && u.ty == Ty.I32)
                            || (u.op == Op.STORE && u.arg(1) == eg && u.arg(0).ty == Ty.I32)) {
                        // Already folded field-0 load/store directly on elemGep.
                        rewrites.add(new Rewrite(eg, idx, 0));
                    } else {
                        safe = false;
                        break;
                    }
                }
                if (!safe) {
                    break;
                }
            }
            if (!safe || rewrites.isEmpty()) {
                continue;
            }

            // Create one [N x i32] alloca per struct field in entry block.
            int len = arr.aux.len;
            Ty fieldArrTy = Ty.array(len, Ty.I32);
            Instr[] fieldSlots = new Instr[fields.size()];
            for (int fi = 0; fi < fields.size(); fi++) {
                Instr slot = new Instr(Op.ALLOCA);
                slot.ty = Ty.PTR;
                slot.aux = fieldArrTy;
                slot.bb = entry;
                entry.ins.add(0, slot);
                fieldSlots[fi] = slot;
            }

            // Rewrite each field pointer GEP (or direct field-0 elemGep) to index the SoA array.
            Set<Instr> rewritten = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Rewrite rw : rewrites) {
                if (!rewritten.add(rw.gep)) {
                    continue;
                }
                Instr fg = rw.gep;
                fg.aux = fieldArrTy;
                fg.pred = "inbounds";
                fg.args.clear();
                fg.args.add(fieldSlots[rw.fieldIdx]);
                fg.args.add(Const.i32(0));
                fg.args.add(rw.index);
            }
            any = true;
        }
        return any;
    }

    private static boolean onlyScalarMemUses(Instr ptr, Map<Value, List<Instr>> uses) {
        for (Instr u : uses.getOrDefault(ptr, Collections.emptyList())) {
            boolean ok = (u.op == Op.LOAD && u.arg(0) == ptr && u.ty == Ty.I32)
                    || (u.op == Op.STORE && u.arg(1) == ptr && u.arg(0).ty == Ty.I32);
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static final class Rewrite {
        final Instr gep;
        final Value index;
        final int fieldIdx;

        Rewrite(Instr gep, Value index, int fieldIdx) {
            this.gep = gep;
            this.index = index;
            this.fieldIdx = fieldIdx;
        }
    }
}
