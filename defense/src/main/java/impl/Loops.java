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

    Loops(Splc.WhileStatementContext loop) {
        inspect(loop);
    }

    // 条件也能赋值，例如 while ((i = i + 1) < n)。
    private void inspect(ParseTree node) {
        nodes++;
        if (node instanceof Splc.WhileStatementContext) {
            loopCount++;
        }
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

    // 只接受 i < 常量，且最后一条语句是唯一的 i = i + 1。
    // 返回 -1 表示证据不足，调用方仍按普通 while 翻译。
    int trips(Splc.WhileStatementContext loop, Function<String, Operand> lookup, FunctionBody body) {
        if (loopCount != 1 || !(loop.expression() instanceof Splc.ComparisonContext test)
                || test.op.getType() != Splc.LT
                || !(test.expression(0) instanceof Splc.VariableContext counter)
                || !(test.expression(1) instanceof Splc.IntegerLiteralContext limit)) {
            return -1;
        }
        String name = counter.getText();
        Operand variable = lookup.apply(name);
        if (variable.kind() != Kind.LOCAL || declared.contains(name)
                || writes.getOrDefault(name, 0) != 1 || !endsWithIncrement(loop.block(), name)) {
            return -1;
        }
        String start = body.read(variable).ir();
        if (start.startsWith("%")) {
            return -1;
        }
        long end = new java.math.BigInteger(limit.getText()).intValue();
        long count = Math.max(0, end - Integer.parseInt(start));
        // 限制代码膨胀，也避免多层循环反复复制。
        return count <= 8 && count * nodes <= 1600 ? (int) count : -1;
    }

    private boolean endsWithIncrement(Splc.BlockContext block, String name) {
        List<Splc.StatementContext> statements = block.statement();
        if (statements.isEmpty()) {
            return false;
        }
        var last = statements.get(statements.size() - 1).expressionStatement();
        if (last == null || !(last.expression() instanceof Splc.AssignmentContext update)) {
            return false;
        }
        return name.equals(update.expression(0).getText())
                && update.expression(1) instanceof Splc.ArithmeticContext add
                && add.op.getType() == Splc.PLUS
                && name.equals(add.expression(0).getText())
                && "1".equals(add.expression(1).getText());
    }
}
