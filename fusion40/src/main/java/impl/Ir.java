package impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Minimal SSA intermediate representation for the SPL back end.
 *
 * <p>Everything the optimiser works on lives here: types, values (constants,
 * parameters, instructions), basic blocks, functions, globals and the module.
 * The class also owns the textual LLVM printer, which runs after all passes
 * have finished.</p>
 */
public final class Ir {
    private Ir() {
    }

    /* ------------------------------------------------------------------ */
    /* Types                                                               */
    /* ------------------------------------------------------------------ */

    public enum TK { I1, I32, I64, BITS, PTR, ARRAY, STRUCT, VEC }

    public static final class Ty {
        public final TK kind;
        public final Ty elem;
        public final int len;
        private final String text;

        private Ty(TK kind, Ty elem, int len, String text) {
            this.kind = kind;
            this.elem = elem;
            this.len = len;
            this.text = text;
        }

        public static final Ty I1 = new Ty(TK.I1, null, 0, "i1");
        public static final Ty I32 = new Ty(TK.I32, null, 0, "i32");
        public static final Ty I64 = new Ty(TK.I64, null, 0, "i64");
        public static final Ty PTR = new Ty(TK.PTR, null, 0, "ptr");

        private static final Map<String, Ty> CACHE = new HashMap<>();

        public static Ty array(int len, Ty elem) {
            return CACHE.computeIfAbsent("[" + len + " x " + elem + "]",
                    k -> new Ty(TK.ARRAY, elem, len, k));
        }

        public static Ty struct(String name) {
            return CACHE.computeIfAbsent("%struct." + name,
                    k -> new Ty(TK.STRUCT, null, 0, k));
        }

        /** Arbitrary narrow integer width (e.g. {@code i2}, {@code i4}, {@code i8}) for vector bitcasts. */
        public static Ty intBits(int bits) {
            if (bits == 1) {
                return I1;
            }
            if (bits == 32) {
                return I32;
            }
            if (bits == 64) {
                return I64;
            }
            return CACHE.computeIfAbsent("i" + bits,
                    k -> new Ty(TK.BITS, null, bits, k));
        }

        /** Fixed-width integer or predicate vector, e.g. {@code <4 x i32>}. */
        public static Ty vector(int len, Ty elem) {
            return CACHE.computeIfAbsent("<" + len + " x " + elem + ">",
                    k -> new Ty(TK.VEC, elem, len, k));
        }

        public static final Ty V4I32 = vector(4, I32);
        public static final Ty V4I1 = vector(4, I1);
        public static final Ty V8I32 = vector(8, I32);
        public static final Ty V8I1 = vector(8, I1);

        public boolean isVector() {
            return kind == TK.VEC;
        }

        public int lanes() {
            return kind == TK.VEC ? len : 1;
        }

        public Ty lane() {
            return kind == TK.VEC ? elem : this;
        }

        public String structName() {
            return text.substring("%struct.".length());
        }

        public boolean isInt() {
            return kind == TK.I1 || kind == TK.I32 || kind == TK.I64;
        }

        public boolean isAggregate() {
            return kind == TK.ARRAY || kind == TK.STRUCT;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Ty && ((Ty) o).text.equals(text);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(text);
        }

        @Override
        public String toString() {
            return text;
        }
    }

    /* ------------------------------------------------------------------ */
    /* Values                                                              */
    /* ------------------------------------------------------------------ */

    public enum Op {
        ADD, SUB, MUL, SDIV, SREM, UDIV, UREM, AND, OR, XOR,
        SHL, LSHR, ASHR, ICMP, SELECT, ZEXT, SEXT, TRUNC, BITCAST, FREEZE,
        EXTRACTVALUE, EXTRACTELEMENT, INSERTELEMENT, SHUFFLEVECTOR,
        CALL, LOAD, STORE, GEP, ALLOCA, PHI, BR, CBR, RET;

        public boolean isBinary() {
            switch (this) {
                case ADD: case SUB: case MUL: case SDIV: case SREM: case UDIV: case UREM:
                case AND: case OR: case XOR: case SHL: case LSHR: case ASHR:
                    return true;
                default:
                    return false;
            }
        }

        /** Instructions whose execution can be observed (or that redirect control flow). */
        public boolean hasSideEffect() {
            return this == STORE || this == CALL || this == BR || this == CBR || this == RET;
        }

        /** Values that may be speculated (may be recomputed, duplicated or moved). */
        public boolean isPure() {
            switch (this) {
                case ADD: case SUB: case MUL: case AND: case OR: case XOR:
                case SHL: case LSHR: case ASHR: case ICMP: case SELECT:
                case ZEXT: case SEXT: case TRUNC: case BITCAST: case FREEZE:
                case GEP: case EXTRACTVALUE:
                case EXTRACTELEMENT: case INSERTELEMENT: case SHUFFLEVECTOR:
                case SDIV: case SREM: case UDIV: case UREM:
                    return true;
                default:
                    return false;
            }
        }

        /** Pure values with no traps: safe to delete, duplicate and hoist. */
        public boolean isSpeculatable() {
            switch (this) {
                case ADD: case SUB: case MUL: case AND: case OR: case XOR:
                case SHL: case LSHR: case ASHR: case ICMP: case SELECT:
                case ZEXT: case SEXT: case TRUNC: case BITCAST: case FREEZE:
                case GEP: case EXTRACTVALUE:
                case EXTRACTELEMENT: case INSERTELEMENT: case SHUFFLEVECTOR:
                    return true;
                default:
                    return false;
            }
        }

        public boolean isTerminator() {
            return this == BR || this == CBR || this == RET;
        }

        public String text() {
            switch (this) {
                case ADD: return "add";
                case SUB: return "sub";
                case MUL: return "mul";
                case SDIV: return "sdiv";
                case SREM: return "srem";
                case UDIV: return "udiv";
                case UREM: return "urem";
                case AND: return "and";
                case OR: return "or";
                case XOR: return "xor";
                case SHL: return "shl";
                case LSHR: return "lshr";
                case ASHR: return "ashr";
                case ICMP: return "icmp";
                case SELECT: return "select";
                case ZEXT: return "zext";
                case SEXT: return "sext";
                case TRUNC: return "trunc";
                case EXTRACTVALUE: return "extractvalue";
                case EXTRACTELEMENT: return "extractelement";
                case INSERTELEMENT: return "insertelement";
                case SHUFFLEVECTOR: return "shufflevector";
                case CALL: return "call";
                case LOAD: return "load";
                case STORE: return "store";
                case GEP: return "getelementptr";
                case ALLOCA: return "alloca";
                case PHI: return "phi";
                case BR: return "br";
                case CBR: return "br";
                case RET: return "ret";
                default: return name().toLowerCase();
            }
        }
    }

    public static abstract class Value {
        public Ty ty;

        /** Assigned by the printer (or by name-sensitive passes). */
        public String name;

        public boolean isConst() {
            return this instanceof Const;
        }
    }

    public static final class Const extends Value {
        public final long raw;

        private Const(Ty ty, long raw) {
            this.ty = ty;
            this.raw = raw;
        }

        public static final Const TRUE = new Const(Ty.I1, 1);
        public static final Const FALSE = new Const(Ty.I1, 0);
        public static final Const ZERO_V4I32 = new Const(Ty.V4I32, 0);

        /** A vector whose every lane holds {@code v}. */
        public static Const splat(Ty vec, long v) {
            return new Const(vec, v);
        }

        private static final Map<Integer, Const> SMALL = new HashMap<>();

        public static Const bool(boolean b) {
            return b ? TRUE : FALSE;
        }

        public static Const i32(int v) {
            Integer key = v;
            Const c = SMALL.get(key);
            if (c == null) {
                c = new Const(Ty.I32, v);
                SMALL.put(key, c);
            }
            return c;
        }

        public static Const i64(long v) {
            return new Const(Ty.I64, v);
        }

        public int i32() {
            return (int) raw;
        }

        public boolean bool() {
            return raw != 0;
        }

        @Override
        public String toString() {
            if (ty != null && ty.isVector()) {
                if (raw == 0) {
                    return "zeroinitializer";
                }
                StringBuilder sb = new StringBuilder("<");
                Ty lane = ty.lane();
                for (int k = 0; k < ty.lanes(); k++) {
                    sb.append(k == 0 ? "" : ", ").append(lane).append(' ').append(raw);
                }
                return sb.append('>').toString();
            }
            return Long.toString(raw);
        }
    }

    /** A function parameter. */
    public static final class Param extends Value {
        public Param(Ty ty) {
            this.ty = ty;
        }
    }

    /** An address of a named symbol (global variable). */
    public static final class Symbol extends Value {
        public final String text;

        public Symbol(String text) {
            this.ty = Ty.PTR;
            this.text = text;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Symbol && text.equals(((Symbol) o).text);
        }

        @Override
        public int hashCode() {
            return text.hashCode();
        }

        @Override
        public String toString() {
            return text;
        }
    }

    public static final class Instr extends Value {
        public Op op;
        /** ICMP predicate, CALL callee, EXTRACTVALUE member index. */
        public String pred;
        /** Pointee / element type for LOAD, GEP and ALLOCA. */
        public Ty aux;
        public final List<Value> args = new ArrayList<>();
        public final List<Block> blocks = new ArrayList<>();
        public Block bb;

        public Instr(Op op) {
            this.op = op;
        }

        public static Instr of(Op op, Ty ty, Value... operands) {
            Instr i = new Instr(op);
            i.ty = ty;
            for (Value v : operands) {
                i.args.add(v);
            }
            return i;
        }

        public Value arg(int k) {
            return args.get(k);
        }

        public void setArg(int k, Value v) {
            args.set(k, v);
        }

        public Const constArg(int k) {
            Value v = args.get(k);
            return v instanceof Const ? (Const) v : null;
        }

        public boolean isTerminator() {
            return op.isTerminator();
        }

        public boolean hasSideEffect() {
            return op.hasSideEffect();
        }

        /** Instructions that may be removed when nobody reads their result. */
        public boolean removable() {
            return op.isPure() || op == Op.ALLOCA;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder(name == null ? "(unnamed)" : name);
            sb.append(" = ").append(op.text());
            for (Value v : args) {
                sb.append(' ').append(v instanceof Instr ? String.valueOf(v.name) : String.valueOf(v));
            }
            for (Block b : blocks) {
                sb.append(" [").append(b.label).append(']');
            }
            return sb.toString();
        }
    }

    /* ------------------------------------------------------------------ */
    /* Structure                                                           */
    /* ------------------------------------------------------------------ */

    public static final class Block {
        public final Func fn;
        public String label;
        public final List<Instr> ins = new ArrayList<>();

        public Block(Func fn, String label) {
            this.fn = fn;
            this.label = label;
        }

        public Instr term() {
            if (ins.isEmpty()) {
                return null;
            }
            Instr last = ins.get(ins.size() - 1);
            return last.isTerminator() ? last : null;
        }

        public void add(Instr i) {
            i.bb = this;
            ins.add(i);
        }

        public void insertBefore(Instr before, Instr i) {
            int at = ins.indexOf(before);
            i.bb = this;
            ins.add(at < 0 ? ins.size() : at, i);
        }

        public void insertFirst(Instr i) {
            i.bb = this;
            ins.add(0, i);
        }

        @Override
        public String toString() {
            return label;
        }
    }

    public static final class Func {
        public String symbol;
        public Ty ret;
        public final List<Param> params = new ArrayList<>();
        public final List<Block> blocks = new ArrayList<>();
        public boolean external;
        public boolean internal;

        public Block entry() {
            return blocks.isEmpty() ? null : blocks.get(0);
        }

        public Block newBlock(String label) {
            Block b = new Block(this, label);
            blocks.add(b);
            return b;
        }
    }

    public static final class Field {
        public final String name;
        public final Ty ty;

        public Field(String name, Ty ty) {
            this.name = name;
            this.ty = ty;
        }
    }

    public static final class Global {
        public final String symbol;
        public final Ty ty;

        public Global(String symbol, Ty ty) {
            this.symbol = symbol;
            this.ty = ty;
        }
    }

    /* ------------------------------------------------------------------ */
    /* Module + printer                                                    */
    /* ------------------------------------------------------------------ */

    public static final class Module {
        // The course driver builds and executes native code on the same host.
        // Only select 256-bit integer instructions on a supporting x86 JVM.
        private static final boolean AVX2 = supportsAvx2();

        private static boolean supportsAvx2() {
            if (System.getenv("SPL_NO_AVX2") != null || !"amd64".equals(System.getProperty("os.arch"))) {
                return false;
            }
            try {
                var vm = java.lang.management.ManagementFactory.getPlatformMXBean(
                        com.sun.management.HotSpotDiagnosticMXBean.class);
                return vm != null && Integer.parseInt(vm.getVMOption("UseAVX").getValue()) >= 2;
            } catch (RuntimeException | LinkageError unavailable) {
                return false;
            }
        }

        public final List<Global> globals = new ArrayList<>();
        public final List<Func> funcs = new ArrayList<>();
        public final LinkedHashMap<String, List<Field>> structs = new LinkedHashMap<>();
        public final LinkedHashMap<Func, Map<String, Integer>> fieldIndex = new LinkedHashMap<>();

        public Func func(String symbol) {
            for (Func f : funcs) {
                if (f.symbol.equals(symbol)) {
                    return f;
                }
            }
            return null;
        }

        public int indexOf(String struct, String field) {
            List<Field> fields = structs.get(struct);
            for (int i = 0; i < fields.size(); i++) {
                if (fields.get(i).name.equals(field)) {
                    return i;
                }
            }
            throw new IllegalStateException("Unknown field " + struct + "." + field);
        }

        public String render() {
            StringBuilder out = new StringBuilder();
            for (Map.Entry<String, List<Field>> e : structs.entrySet()) {
                StringBuilder layout = new StringBuilder();
                for (Field f : e.getValue()) {
                    if (layout.length() > 0) {
                        layout.append(", ");
                    }
                    layout.append(f.ty);
                }
                out.append(Ty.struct(e.getKey())).append(" = type { ").append(layout).append(" }\n");
            }
            for (Global g : globals) {
                out.append(g.symbol).append(" = internal global ").append(g.ty)
                   .append(" zeroinitializer\n");
            }
            boolean anyDeclare = false;
            for (Func f : funcs) {
                if (f.external) {
                    if (!anyDeclare) {
                        out.append('\n');
                        anyDeclare = true;
                    }
                    out.append("declare ").append(f.ret).append(' ').append(f.symbol).append('(');
                    for (int i = 0; i < f.params.size(); i++) {
                        if (i > 0) {
                            out.append(", ");
                        }
                        out.append(f.params.get(i).ty);
                    }
                    out.append(")\n");
                }
            }
            boolean needCttz = false;
            for (Func f : funcs) {
                if (f.external) {
                    continue;
                }
                for (Block b : f.blocks) {
                    for (Instr i : b.ins) {
                        if (i.op == Op.CALL && "@llvm.cttz.i32".equals(i.pred)) {
                            needCttz = true;
                        }
                    }
                }
            }
            if (needCttz) {
                if (!anyDeclare) {
                    out.append('\n');
                    anyDeclare = true;
                }
                out.append("declare i32 @llvm.cttz.i32(i32, i1)\n");
            }
            for (Func f : funcs) {
                if (!f.external) {
                    out.append('\n');
                    render(f, out);
                }
            }
            return out.toString();
        }

        private void render(Func f, StringBuilder out) {
            int counter = 0;
            for (Block b : f.blocks) {
                for (Instr i : b.ins) {
                    if (produces(i)) {
                        i.name = "%v" + counter++;
                    }
                }
            }
            out.append("define ").append(f.internal ? "internal " : "").append(f.ret)
               .append(' ').append(f.symbol).append('(');
            for (int i = 0; i < f.params.size(); i++) {
                Param p = f.params.get(i);
                p.name = "%arg" + i;
                if (i > 0) {
                    out.append(", ");
                }
                out.append(p.ty).append(' ').append(p.name);
            }
            out.append(')');
            if (AVX2 && f.blocks.stream().anyMatch(Vectorize::hasVector)) {
                out.append(" \"target-features\"=\"+avx2\"");
            }
            out.append(" {\n");
            for (Block b : f.blocks) {
                out.append(b.label).append(":\n");
                for (Instr i : b.ins) {
                    out.append("  ");
                    print(i, out);
                    out.append('\n');
                }
            }
            out.append("}\n");
        }

        private static String label(Block b) {
            return "%" + b.label;
        }

        /** True when the instruction defines a value that needs an SSA name. */
        private static boolean produces(Instr i) {
            return i.op != Op.STORE && !i.op.isTerminator() && i.ty != null;
        }

        /** Textual form of one operand. */
        private static String n(Value v) {
            return (v instanceof Instr || v instanceof Param) ? v.name : v.toString();
        }

        private static void print(Instr i, StringBuilder out) {
            String result = produces(i) ? i.name + " = " : "";
            switch (i.op) {
                case ADD: case SUB: case MUL: case SDIV: case SREM: case UDIV: case UREM:
                case AND: case OR: case XOR: case SHL: case LSHR: case ASHR: {
                    out.append(result).append(i.op.text()).append(' ').append(i.ty).append(' ')
                       .append(n(i.arg(0))).append(", ").append(n(i.arg(1)));
                    break;
                }
                case ICMP: {
                    Value a = i.arg(0);
                    out.append(result).append("icmp ").append(i.pred).append(' ')
                       .append(a.ty).append(' ').append(n(a))
                       .append(", ").append(n(i.arg(1)));
                    break;
                }
                case SELECT:
                    out.append(result).append("select ").append(i.arg(0).ty).append(' ')
                       .append(n(i.arg(0))).append(", ")
                       .append(i.ty).append(' ').append(n(i.arg(1))).append(", ")
                       .append(i.ty).append(' ').append(n(i.arg(2)));
                    break;
                case ZEXT:
                    out.append(result).append("zext ").append(i.arg(0).ty).append(' ')
                       .append(n(i.arg(0))).append(" to ").append(i.ty);
                    break;
                case SEXT:
                    out.append(result).append("sext ").append(i.arg(0).ty).append(' ')
                       .append(n(i.arg(0))).append(" to ").append(i.ty);
                    break;
                case TRUNC:
                    out.append(result).append("trunc ").append(i.arg(0).ty).append(' ')
                       .append(n(i.arg(0))).append(" to ").append(i.ty);
                    break;
                case BITCAST:
                    out.append(result).append("bitcast ").append(i.arg(0).ty).append(' ')
                       .append(n(i.arg(0))).append(" to ").append(i.ty);
                    break;
                case FREEZE:
                    out.append(result).append("freeze ").append(i.ty).append(' ')
                       .append(n(i.arg(0)));
                    break;
                case EXTRACTVALUE:
                    out.append(result).append("extractvalue ").append(i.arg(0).ty).append(' ')
                       .append(n(i.arg(0))).append(", ").append(i.pred);
                    break;
                case EXTRACTELEMENT:
                    out.append(result).append("extractelement ").append(i.arg(0).ty).append(' ')
                       .append(n(i.arg(0))).append(", ").append(i.arg(1).ty).append(' ')
                       .append(n(i.arg(1)));
                    break;
                case INSERTELEMENT:
                    out.append(result).append("insertelement ").append(i.ty).append(' ')
                       .append(n(i.arg(0))).append(", ").append(i.arg(1).ty).append(' ')
                       .append(n(i.arg(1))).append(", ").append(i.arg(2).ty).append(' ')
                       .append(n(i.arg(2)));
                    break;
                case SHUFFLEVECTOR:
                    out.append(result).append("shufflevector ").append(i.arg(0).ty).append(' ')
                       .append(n(i.arg(0))).append(", ").append(i.arg(1).ty).append(' ')
                       .append(n(i.arg(1))).append(", ").append(i.pred);
                    break;
                case CALL:
                    out.append(result).append("call ").append(i.ty == null ? "void" : i.ty.toString())
                       .append(' ').append(i.pred).append('(');
                    for (int k = 0; k < i.args.size(); k++) {
                        Value a = i.args.get(k);
                        if (k > 0) {
                            out.append(", ");
                        }
                        out.append(a.ty).append(' ').append(n(a));
                    }
                    out.append(')');
                    break;
                case LOAD:
                    out.append(result).append("load ").append(i.aux).append(", ptr ")
                       .append(n(i.arg(0)));
                    if (i.aux != null && i.aux.isVector()) {
                        out.append(", align ").append(4);
                    }
                    break;
                case STORE:
                    out.append("store ").append(i.arg(0).ty).append(' ').append(n(i.arg(0)))
                       .append(", ptr ").append(n(i.arg(1)));
                    if (i.arg(0).ty != null && i.arg(0).ty.isVector()) {
                        out.append(", align ").append(4);
                    }
                    break;
                case GEP: {
                    out.append(result).append("getelementptr ");
                    if (i.pred != null) {
                        out.append(i.pred).append(' ');
                    }
                    out.append(i.aux).append(", ptr ").append(n(i.arg(0)));
                    for (int k = 1; k < i.args.size(); k++) {
                        Value idx = i.args.get(k);
                        out.append(", ").append(idx.ty).append(' ').append(n(idx));
                    }
                    break;
                }
                case ALLOCA:
                    out.append(result).append("alloca ").append(i.aux);
                    if (i.aux != null && i.aux.kind == TK.ARRAY && i.aux.len >= 64) {
                        out.append(", align 64");
                    }
                    break;
                case PHI:
                    out.append(result).append("phi ").append(i.ty);
                    for (int k = 0; k < i.args.size(); k++) {
                        Value a = i.args.get(k);
                        out.append(k == 0 ? " " : ", ").append("[ ").append(n(a)).append(", ")
                           .append(label(i.blocks.get(k))).append(" ]");
                    }
                    break;
                case BR:
                    out.append("br label ").append(label(i.blocks.get(0)));
                    break;
                case CBR:
                    out.append("br i1 ").append(n(i.arg(0))).append(", label ")
                       .append(label(i.blocks.get(0))).append(", label ")
                       .append(label(i.blocks.get(1)));
                    break;
                case RET:
                    if (i.args.isEmpty()) {
                        out.append("ret void");
                    } else {
                        out.append("ret ").append(i.ty).append(' ').append(n(i.arg(0)));
                    }
                    break;
                default:
                    throw new IllegalStateException("cannot print " + i.op);
            }
        }
    }
}
