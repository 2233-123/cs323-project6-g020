package impl;

import java.util.*;
import static impl.Types.*;

/** 只管一个函数。局部 int 直接记录当前值，数组、结构体和全局量仍走内存。 */
final class FunctionBody {
    private final StringBuilder allocations = new StringBuilder();
    private final List<StringBuilder> blocks = new ArrayList<>();
    private StringBuilder code = new StringBuilder();
    private int nextRegister, nextLabel;
    String currentBlock = "entry";
    boolean terminated, usesVectors;
    // 每条跳转边都带着出发时的变量值。同名但不同作用域的变量有各自的编号。
    private record Edge(String from, Map<Operand, String> values) {}
    private final Map<String, List<Edge>> incoming = new HashMap<>();
    private final Map<Operand, String> locals = new LinkedHashMap<>();
    private final Map<String, String> expressions = new HashMap<>();
    private final Map<Operand, Operand> loaded = new HashMap<>();
    // 用数组或结构体的原始对象区分别名。形参可能和任何数组重叠，一律失效。
    private final Map<Operand, Operand> roots = new HashMap<>();
    // 多维下标和成员访问都继承最外层对象。只有能证明是不同对象才沿用旧值。
    Operand element(Operand base, Operand item) {
        roots.put(item, roots.getOrDefault(base, base));
        return item;
    }
    // 两边只改局部 int。在同一份初值上分别求出结果，只合并发生变化的变量。
    void choose(String mask, Runnable yes, Runnable no) {
        var before = new LinkedHashMap<>(locals);
        yes.run();
        var taken = new LinkedHashMap<>(locals);
        locals.putAll(before);
        no.run();
        locals.replaceAll((v, other) -> taken.get(v).equals(other) ? other :
                assign("select i1 " + mask + ", i32 " + taken.get(v) + ", i32 " + other));
    }
    FunctionBody() { blocks.add(code); }
    String label(String name) { return name + "." + nextLabel++; }
    String register() { return "%v" + nextRegister++; }
    void emit(String instruction) { code.append("  ").append(instruction).append('\n'); }
    String assign(String instruction) {
        String result = register();
        emit(result + " = " + instruction);
        return result;
    }
    // 同一基本块中，两次计算的操作和 SSA 操作数完全相同，就复用结果。
    // 此处只接收纯计算。读内存的结果单独记录，写入时清理可能重叠的项，调用时全部清空。
    String pure(String instruction) { return expressions.computeIfAbsent(instruction, this::assign); }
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
        // 至少 64 个元素的局部数组按 64 字节对齐。偏移后的加载仍只要求 4 字节。
        allocations.append("  ").append(address).append(" = alloca ").append(type.ir())
                .append(type instanceof ArrayType a && a.length() >= 64 ? ", align 64\n" : "\n");
        return new Operand(type, address, Kind.ADDRESS);
    }
    void leaveScope(Map<String, Operand> scope) { scope.values().forEach(locals::remove); }
    Operand read(Operand operand) {
        return switch (operand.kind()) {
            case VALUE -> operand;
            case LOCAL -> new Operand(INT, locals.get(operand), Kind.VALUE);
            case ADDRESS -> loaded.computeIfAbsent(operand, ptr -> new Operand(ptr.type(),
                    assign("load " + ptr.type().ir() + ", " + ptr.typed()), Kind.VALUE));
        };
    }
    void store(Operand value, Operand destination) {
        if (destination.kind() == Kind.LOCAL) {
            locals.put(destination, value.ir());
        } else {
            Operand root = roots.getOrDefault(destination, destination);
            loaded.keySet().removeIf(k -> {
                Operand other = roots.getOrDefault(k, k);
                return root.equals(other) || root.ir().startsWith("%arg") || other.ir().startsWith("%arg");
            });
            emit("store " + value.typed() + ", " + destination.typed());
            loaded.put(destination, value);
        }
    }
    String call(String instruction) {
        loaded.clear();
        return assign(instruction);
    }
    void terminate(String instruction) {
        emit(instruction);
        terminated = true;
    }
    private void connect(String target) {
        Edge edge = new Edge(currentBlock, new LinkedHashMap<>(locals));
        incoming.computeIfAbsent(target, key -> new ArrayList<>()).add(edge);
    }
    void join(String label) { jump(label); startBlock(label); }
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
    void startBlock(String label) { startBlock(label, false); }
    void startBlock(String label, boolean reuse) {
        // 仅当唯一入口就是刚求值的条件块时，读取结果才对整条进入路径都有效。
        var edges = incoming.remove(label);
        boolean fall = reuse && edges.size() == 1 && edges.get(0).from().equals(currentBlock);
        currentBlock = label;
        terminated = false;
        if (!fall) { expressions.clear(); loaded.clear(); }
        code = new StringBuilder(label + ":\n");
        blocks.add(code);
        locals.clear();
        locals.putAll(edges.get(0).values());
        if (edges.size() > 1) {
            locals.replaceAll((variable, first) -> {
                boolean same = edges.stream().allMatch(e -> first.equals(e.values().get(variable)));
                return same ? first : assign(phi(variable, edges));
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
        return enterLoop(header, modified);
    }
    Loop enterLoop(String header, List<Operand> modified) {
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
        if (!terminated) { jump(loop.header()); }
        fillPhis(loop);
    }
    void fillPhis(Loop loop) {
        List<Edge> edges = new ArrayList<>();
        edges.add(loop.first());
        if (incoming.containsKey(loop.header())) edges.addAll(incoming.remove(loop.header()));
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
