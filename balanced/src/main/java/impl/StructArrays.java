package impl;

import generated.Splc;
import generated.SplcBaseVisitor;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static impl.Types.*;

/** 把 Point a[N] 拆成 x[N]、y[N]，让同一字段的八个元素在内存中连续。 */
final class StructArrays {
    private final Translation gen;
    private final Map<Operand, Map<String, Operand>> columns = new HashMap<>();
    private final Set<String> splitNames = new HashSet<>();

    StructArrays(Translation gen) {
        this.gen = gen;
    }

    // 如果一个名字只声明一次，并且每次出现都是 a[i].字段，就允许拆分布局。
    // 整个结构体被复制、数组被传给函数或出现同名变量时，都保留原布局。
    void analyze(Splc.ProgramContext program) {
        Set<String> seen = new HashSet<>();
        Set<String> reject = new HashSet<>();
        new SplcBaseVisitor<Void>() {
            public Void visitVariableDecl(Splc.VariableDeclContext d) {
                String name = d.Identifier().getText();
                if (!seen.add(name)) {
                    reject.add(name);
                }
                if (d.arrayDimension().size() == 1 && d.type().INT() == null) {
                    splitNames.add(name);
                }
                return null;
            }
            public Void visitVariable(Splc.VariableContext v) {
                if (!(v.getParent() instanceof Splc.SubscriptContext sub)
                        || sub.expression(0) != v || !(sub.getParent() instanceof Splc.MemberContext)) {
                    reject.add(v.getText());
                }
                return null;
            }
        }.visit(program);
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
        if (global == null) {
            return gen.body.declare(type, name);
        }
        gen.module.append(global).append(" = internal global ").append(type.ir())
              .append(" zeroinitializer\n");
        return new Operand(type, global, Kind.ADDRESS);
    }

    Operand column(Splc.MemberContext member) {
        if (member.expression() instanceof Splc.SubscriptContext sub
                && sub.expression(0) instanceof Splc.VariableContext v) {
            var fields = columns.get(gen.lookup(v.getText()));
            if (fields != null) {
                return fields.get(member.Identifier().getText());
            }
        }
        return null;
    }
}
