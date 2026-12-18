package impl;

import generated.Splc;
import org.antlr.v4.runtime.tree.ParseTree;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static impl.Types.*;

/** 对一条 while 做静态检查。能证明次数的短循环可以直接复制循环体。 */
final class Loops {
    private final Map<String, Integer> writes = new LinkedHashMap<>();
    private final Set<String> declared = new HashSet<>();
    private int loopCount;
    private int nodes;
    private boolean hasReturn;
    private boolean hasCall;

    Loops(Splc.WhileStatementContext loop) {
        inspect(loop);
    }

    // 条件也能赋值，例如 while ((i = i + 1) < n)。
    private void inspect(ParseTree node) {
        nodes++;
        if (node instanceof Splc.WhileStatementContext) {
            loopCount++;
        }
        hasReturn |= node instanceof Splc.ReturnStatementContext;
        hasCall |= node instanceof Splc.FunctionCallContext;
        if (node instanceof Splc.LocalVarDefContext local) {
            declared.add(local.variableDecl().Identifier().getText());
        }
        if (node instanceof Splc.AssignmentContext assignment) {
            Splc.ExpressionContext left = assignment.expression(0);
            while (left instanceof Splc.ParenthesizedContext group) {
                left = group.expression();
            }
            if (left instanceof Splc.VariableContext variable) {
                writes.merge(variable.getText(), 1, Integer::sum);
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            inspect(node.getChild(i));
        }
    }

    // 只为进入循环前已经存在、且循环内可能修改的局部整数生成 phi。
    List<Operand> modified(Function<String, Operand> lookup) {
        List<Operand> result = new ArrayList<>();
        for (String name : writes.keySet()) {
            Operand variable = lookup.apply(name);
            if (variable != null && variable.kind() == Kind.LOCAL) {
                result.add(variable);
            }
        }
        return result;
    }

    // 只接受无副作用且循环期间不会变化的边界，如 n、n-1。
    private boolean invariant(Splc.ExpressionContext expr, Translation gen) {
        if (expr instanceof Splc.IntegerLiteralContext) { return true; }
        if (expr instanceof Splc.VariableContext v) {
            return !writes.containsKey(v.getText()) && gen.lookup(v.getText()).kind() == Kind.LOCAL;
        }
        return expr instanceof Splc.ArithmeticContext a
                && (a.op.getType() == Splc.PLUS || a.op.getType() == Splc.MINUS)
                && invariant(a.expression(0), gen) && invariant(a.expression(1), gen);
    }

    static boolean endsWithStep(Splc.BlockContext block, String name, int step) {
        var statements = block.statement();
        if (statements.isEmpty()) { return false; }
        var last = statements.get(statements.size() - 1).expressionStatement();
        if (last == null || !(last.expression() instanceof Splc.AssignmentContext update)) {
            return false;
        }
        return name.equals(update.expression(0).getText())
                && update.expression(1) instanceof Splc.ArithmeticContext add
                && add.op.getType() == (step > 0 ? Splc.PLUS : Splc.MINUS)
                && name.equals(add.expression(0).getText())
                && Integer.toString(Math.abs(step)).equals(add.expression(1).getText());
    }

    record Counter(String name, Operand variable, String bound, int step, boolean inclusive) {}

    private Counter analyze(Splc.WhileStatementContext loop, Translation gen) {
        if (!(loop.expression() instanceof Splc.ComparisonContext test)
                || !invariant(test.expression(1), gen)) {
            return null;
        }
        int op = test.op.getType();
        int step = switch (op) {
            case Splc.LT, Splc.LE -> 1;
            case Splc.GT, Splc.GE -> -1;
            default -> 0;
        };
        // 也识别成对访问 i+1 < n、i = i+2。仅从 0 开始，且不走连续向量路径。
        var index = test.expression(0);
        if (op == Splc.LT && index instanceof Splc.ArithmeticContext last
                && last.op.getType() == Splc.PLUS && "1".equals(last.expression(1).getText())) {
            index = last.expression(0);
            step = 2;
        }
        if (!(index instanceof Splc.VariableContext)) { return null; }
        String name = index.getText();
        Operand variable = gen.lookup(name);
        if (step == 0 || variable.kind() != Kind.LOCAL || declared.contains(name)
                || writes.getOrDefault(name, 0) != 1 || !endsWithStep(loop.block(), name, step)) {
            return null;
        }
        if (step == 2 && !gen.body.read(variable).ir().equals("0")) { return null; }
        String bound = gen.body.read(gen.visit(test.expression(1))).ir();
        return new Counter(name, variable, bound, step, op == Splc.LE || op == Splc.GE);
    }

    boolean optimize(Splc.WhileStatementContext loop, Translation gen) {
        if (loopCount > 2 || loopCount == 2 && (hasCall || hasReturn || nodes > 400)) {
            return false;
        }
        Counter counter = analyze(loop, gen);
        if (counter == null) { return false; }
        FunctionBody body = gen.body;
        if (loopCount == 2) {
            if (!Vectors.tryColumns(gen, loop.block(), counter)) { return false; }
            // 不足八列时回到原来的逐列循环。
            batch(body, counter, modified(gen::lookup), 1, null, end -> gen.visit(loop.block()));
            return true;
        }
        String start = body.read(counter.variable()).ir();
        String bound = counter.bound();
        if (!start.startsWith("%") && !bound.startsWith("%")) {
            long distance = ((long) Integer.parseInt(bound) - Integer.parseInt(start)) / counter.step();
            long trips = Math.max(0, distance + (counter.inclusive() ? 1 : 0));
            long after = Integer.parseInt(start) + trips * counter.step();
            if (trips <= 8 && nodes * trips <= 1600 && after == (int) after) {
                for (int i = 0; i < trips && !body.terminated; i++) {
                    gen.visit(loop.block());
                }
                return true;
            }
        }
        if (hasReturn || nodes > 400) { return false; }
        List<Operand> changed = modified(gen::lookup);
        // 优先打包连续元素。存在跨轮依赖时，按原顺序展开标量循环。
        int width = hasCall ? 1 : (nodes < 75 ? 4 : 2);
        boolean packed = Math.abs(counter.step()) == 1 && Vectors.tryLoop(gen, loop.block(), counter);
        if (!packed && width > 1) {
            batch(body, counter, changed, width, null, end -> {
                for (int i = 0; i < width; i++) {
                    gen.visit(loop.block());
                }
            });
        }
        // 剩下不足一组的元素，仍按原来的顺序逐个处理。
        batch(body, counter, changed, 1, null, end -> gen.visit(loop.block()));
        return true;
    }

    // 先判断能否做一整组，之后在每组末尾判断下一组，少一次无条件跳转。
    static void batch(FunctionBody body, Counter c, List<Operand> changed, int width,
                      String guard, java.util.function.Consumer<String> work) {
        String head = body.label("batch" + width);
        String end = body.label("done");
        // i < n 每组做 4 次时必须 i <= n-4。用 i64 计算，避免 n 接近 INT_MIN 时回绕。
        String bound = body.pure("sext i32 " + c.bound() + " to i64");
        int offset = (width - (c.inclusive() ? 1 : 0)) * c.step();
        String limit = body.pure("sub i64 " + bound + ", " + offset);
        String enter = fits(body, c, limit);
        if (guard != null) {
            enter = body.pure("and i1 " + enter + ", " + guard);
        }
        body.branch(enter, head, end);
        var loop = body.enterLoop(head, changed);
        work.accept(end);
        body.branch(fits(body, c, limit), head, end);
        body.fillPhis(loop);
        body.startBlock(end);
    }

    private static String fits(FunctionBody body, Counter c, String limit) {
        String index = body.pure("sext i32 " + body.read(c.variable()).ir() + " to i64");
        String predicate = c.step() > 0 ? "sle" : "sge";
        return body.pure("icmp " + predicate + " i64 " + index + ", " + limit);
    }
}
