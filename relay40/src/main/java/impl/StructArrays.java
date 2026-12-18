package impl;

import generated.Splc;
import generated.SplcBaseVisitor;
import java.util.*;
import static impl.Types.*;

/** 把 Point a[N] 拆成 x[N]、y[N]，让同一字段的八个元素在内存中连续。 */
final class StructArrays {
    private final Translation gen;
    private final Map<Operand, Map<String, Operand>> columns = new HashMap<>();
    // 所有写入的绝对值上界。只保留名字唯一的局部整数或未逃逸的一维数组。
    final Map<String, Long> magnitude = new HashMap<>();
    private final Set<String> splitNames = new HashSet<>();
    StructArrays(Translation gen) { this.gen = gen; }
    private void record(String name, Splc.ExpressionContext x) {
        if (x == null) return;
        long bound = 1L << 31; // 必须覆盖 abs(INT_MIN)
        if (x instanceof Splc.IntegerLiteralContext n) bound = Math.abs((long) new java.math.BigInteger(n.getText()).intValue());
        if (x instanceof Splc.ArithmeticContext a && a.op.getType() == Splc.MOD
                && a.expression(1) instanceof Splc.IntegerLiteralContext d)
            bound = Math.abs((long) new java.math.BigInteger(d.getText()).intValue()) - 1;
        magnitude.merge(name, bound < 0 ? 1L << 31 : bound, Math::max);
    }
    // 如果一个名字只声明一次，并且每次出现都是 a[i].字段，就允许拆分布局。
    // 整个结构体被复制、数组被传给函数或出现同名变量时，都保留原布局。
    void analyze(Splc.ProgramContext program) {
        Set<String> seen = new HashSet<>(), unknown = new HashSet<>();
        Set<String> reject = new HashSet<>(), arrayNames = new HashSet<>();
        new SplcBaseVisitor<Void>() {
            public Void visitVariableDecl(Splc.VariableDeclContext d) {
                String name = d.Identifier().getText();
                if (d.arrayDimension().size() == 1) arrayNames.add(name);
                if (!seen.add(name)) { reject.add(name); unknown.add(name); }
                if (d.getParent() instanceof Splc.LocalVarDefContext local) record(name, local.expression());
                else if (d.getParent() instanceof Splc.ParameterContext) unknown.add(name);
                if (d.arrayDimension().size() == 1 && d.type().INT() == null) splitNames.add(name);
                return null;
            }
            public Void visitVariable(Splc.VariableContext v) {
                String name = v.getText();
                Splc.ExpressionContext x = v;
                if (v.getParent() instanceof Splc.SubscriptContext s && s.expression(0) == v) x = s;
                else if (!seen.contains(name) || arrayNames.contains(name)) unknown.add(name);
                if (x.getParent() instanceof Splc.ParenthesizedContext) unknown.add(name);
                if (x.getParent() instanceof Splc.AssignmentContext a && a.expression(0) == x) record(name, a.expression(1));
                if (x == v || !(x.getParent() instanceof Splc.MemberContext)) reject.add(name);
                return null;
            }
        }.visit(program);
        magnitude.keySet().removeAll(unknown);
        magnitude.values().removeIf(v -> v >= 1L << 31);
        splitNames.removeAll(reject);
    }
    Operand declare(String name, Type type, String global) {
        if (splitNames.contains(name) && type instanceof ArrayType array
                && array.element() instanceof StructType record) {
            var fields = gen.structures.get(record.name());
            if (fields != null && fields.values().stream().allMatch(f -> f.type() == INT)) {
                Operand key = new Operand(type, name, Kind.ADDRESS);
                Map<String, Operand> parts = new HashMap<>();
                for (String field : fields.keySet()) {
                    Type column = new ArrayType(array.length(), INT);
                    String symbol = global == null ? null : global + "." + field;
                    parts.put(field, storage(name, column, symbol));
                }
                columns.put(key, parts);
                return key;
            }
        }
        return storage(name, type, global);
    }
    private Operand storage(String name, Type type, String global) {
        if (global == null) { return gen.body.declare(type, name); }
        gen.module.append(global).append(" = internal global ").append(type.ir())
              .append(" zeroinitializer\n");
        return new Operand(type, global, Kind.ADDRESS);
    }
    Operand column(Splc.MemberContext member) {
        if (member.expression() instanceof Splc.SubscriptContext sub
                && sub.expression(0) instanceof Splc.VariableContext v) {
            var fields = columns.get(gen.lookup(v.getText()));
            if (fields != null) { return fields.get(member.Identifier().getText()); }
        }
        return null;
    }
}
