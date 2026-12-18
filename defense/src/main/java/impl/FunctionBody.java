package impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import static impl.Types.*;

/** 只管一个函数。局部 int 直接记录当前值，数组、结构体和全局量仍走内存。 */
final class FunctionBody {
    private final StringBuilder allocations = new StringBuilder();
    private final List<StringBuilder> blocks = new ArrayList<>();
    private StringBuilder code = new StringBuilder();
    private int nextRegister;
    private int nextLabel;
    String currentBlock = "entry";
    boolean terminated;

    // 每条跳转边都带着出发时的变量值。同名但不同作用域的变量有各自的编号。
    private record Edge(String from, Map<Operand, String> values) {}
    private final Map<String, List<Edge>> incoming = new HashMap<>();
    private final Map<Operand, String> locals = new LinkedHashMap<>();
    private final Map<String, String> expressions = new HashMap<>();

    FunctionBody() {
        blocks.add(code);
    }

    String label(String name) {
        return name + "." + nextLabel++;
    }

    private String register() {
        return "%v" + nextRegister++;
    }

    void emit(String instruction) {
        code.append("  ").append(instruction).append('\n');
    }

    String assign(String instruction) {
        String result = register();
        emit(result + " = " + instruction);
        return result;
    }

    // 同一基本块中，两次计算的操作和 SSA 操作数完全相同，就复用结果。
    // 此处只接收纯计算。读取内存和函数调用都可能返回新值。
    String pure(String instruction) {
        return expressions.computeIfAbsent(instruction, this::assign);
    }

    Operand declare(Type type, String name) {
        if (type == INT) {
            Operand variable = new Operand(INT, name + "." + nextRegister++, Kind.LOCAL);
            locals.put(variable, "0");
            return variable;
        }
        return allocate(type);
    }

    Operand allocate(Type type) {
        String address = register();
        allocations.append("  ").append(address).append(" = alloca ").append(type.ir()).append('\n');
        return new Operand(type, address, Kind.ADDRESS);
    }

    void leaveScope(Map<String, Operand> scope) {
        scope.values().forEach(locals::remove);
    }

    Operand read(Operand operand) {
        return switch (operand.kind()) {
            case VALUE -> operand;
            case LOCAL -> new Operand(INT, locals.get(operand), Kind.VALUE);
            case ADDRESS -> new Operand(operand.type(),
                    assign("load " + operand.type().ir() + ", " + operand.typed()), Kind.VALUE);
        };
    }

    void store(Operand value, Operand destination) {
        if (destination.kind() == Kind.LOCAL) {
            locals.put(destination, value.ir());
        } else {
            emit("store " + value.typed() + ", " + destination.typed());
        }
    }

    void terminate(String instruction) {
        emit(instruction);
        terminated = true;
    }

    private void connect(String target) {
        Edge edge = new Edge(currentBlock, new LinkedHashMap<>(locals));
        incoming.computeIfAbsent(target, key -> new ArrayList<>()).add(edge);
    }

    void jump(String target) {
        connect(target);
        terminate("br label %" + target);
    }

    void branch(String test, String yes, String no) {
        connect(yes);
        connect(no);
        terminate("br i1 " + test + ", label %" + yes + ", label %" + no);
    }

    // if 的汇合点：两个分支都给 x 赋 3 时沿用 3，分别赋 3 和 5 时才需要 phi。
    void startBlock(String label) {
        currentBlock = label;
        terminated = false;
        expressions.clear();
        code = new StringBuilder(label + ":\n");
        blocks.add(code);
        List<Edge> edges = incoming.remove(label);
        locals.clear();
        locals.putAll(edges.get(0).values());
        if (edges.size() > 1) {
            locals.replaceAll((variable, first) -> {
                for (Edge edge : edges) {
                    if (!first.equals(edge.values().get(variable))) {
                        return assign(phi(variable, edges));
                    }
                }
                return first;
            });
        }
    }

    private String phi(Operand variable, List<Edge> edges) {
        StringJoiner choices = new StringJoiner(", ", "phi i32 ", "");
        for (Edge edge : edges) {
            choices.add("[ " + edge.values().get(variable) + ", %" + edge.from() + " ]");
        }
        return choices.toString();
    }

    // while 的特殊之处：生成循环头时，下一轮的值还没有算出来。
    // 先给会改变的变量分配名字，等循环体生成完，再把 phi 填在循环头。
    record Loop(String header, Edge first, StringBuilder phis, Map<Operand, String> names) {}

    Loop beginLoop(List<Operand> modified) {
        String header = label("while.cond");
        jump(header);
        Edge first = incoming.get(header).get(0);
        startBlock(header);
        StringBuilder phis = code;
        code = new StringBuilder();
        blocks.add(code);
        Map<Operand, String> names = new LinkedHashMap<>();
        for (Operand variable : modified) {
            String result = register();
            names.put(variable, result);
            locals.put(variable, result);
        }
        return new Loop(header, first, phis, names);
    }

    void endLoop(Loop loop) {
        List<Edge> edges = new ArrayList<>();
        edges.add(loop.first());
        if (!terminated) {
            jump(loop.header());
            edges.addAll(incoming.remove(loop.header()));
        }
        loop.names().forEach((variable, result) ->
                loop.phis().append("  ").append(result).append(" = ")
                        .append(phi(variable, edges)).append('\n'));
    }

    String render() {
        StringBuilder result = new StringBuilder("entry:\n").append(allocations);
        blocks.forEach(result::append);
        return result.toString();
    }
}
