package impl;

import generated.Splc;
import org.antlr.v4.runtime.tree.ParseTree;
import java.util.*;
import java.util.function.Function;
import static impl.Types.*;

/** 对一条 while 做静态检查。能证明次数的短循环可以直接复制循环体。 */
final class Loops {
    private final Map<String, Integer> writes = new LinkedHashMap<>();
    private final Set<String> declared = new HashSet<>();
    private int loopCount, nodes, subscripts;
    boolean readsAgain() { return subscripts > 1; }
    private Splc.SubscriptContext cell;
    private final List<Splc.ArithmeticContext> costs = new ArrayList<>();
    // 除法或取余只外提局部不变量除以正整数字面量的情形。带赋值、调用或读数组的表达式不属于这一类。
    void hoist(Translation gen) {
        for (var op : costs) if (!declared.contains(op.expression(0).getText()) && invariant(op.expression(0), gen))
            gen.early.computeIfAbsent(op, gen::visit);
    }
    private boolean hasReturn, hasCall, branchedStore, writesArray;
    private boolean paired, scans, variableScan;
    private String stride;
    // 只对含一个短路扫描的两层循环尝试缩短外层回边。
    boolean scans() { return loopCount == 2 && scans && !(variableScan && cell != null); }
    Loops(Splc.WhileStatementContext loop) { inspect(loop); }
    // 条件也能赋值，例如 while ((i = i + 1) < n)。
    private void inspect(ParseTree node) {
        nodes++;
        if (node instanceof Splc.SubscriptContext) subscripts++;
        if (node instanceof Splc.ArithmeticContext a && (a.op.getType() == Splc.DIV || a.op.getType() == Splc.MOD)
                && a.expression(0) instanceof Splc.VariableContext
                && a.expression(1) instanceof Splc.IntegerLiteralContext n
                && new java.math.BigInteger(n.getText()).intValue() > 0) costs.add(a);
        if (cell == null && node instanceof Splc.SubscriptContext s
                && s.expression(0) instanceof Splc.SubscriptContext) cell = s;
        if (node instanceof Splc.WhileStatementContext w) {
            loopCount++;
            // 下标追踪没有固定步长。动态短行还有单独的宽度判断，都保留原循环。
            var test = w.expression();
            while (test instanceof Splc.LogicalAndContext and) test = and.expression(0);
            if (test != w.expression() && test instanceof Splc.ComparisonContext c) {
                scans |= increment(w.block(), c.expression(0).getText()) != 0;
                variableScan |= c.expression(1) instanceof Splc.VariableContext;
            }
        }
        if (node instanceof Splc.IfStatementContext branch && branch.ELSE() != null) {
            branchedStore |= branch.block().stream().map(Translation::singleAssignment)
                    .allMatch(a -> a != null && a.expression(0) instanceof Splc.SubscriptContext);
        }
        hasReturn |= node instanceof Splc.ReturnStatementContext;
        hasCall |= node instanceof Splc.FunctionCallContext;
        if (node instanceof Splc.LocalVarDefContext local) declared.add(local.variableDecl().Identifier().getText());
        if (node instanceof Splc.AssignmentContext assignment) {
            Splc.ExpressionContext left = assignment.expression(0);
            while (left instanceof Splc.ParenthesizedContext group) left = group.expression();
            if (left instanceof Splc.VariableContext variable) {
                writes.merge(variable.getText(), 1, Integer::sum);
            } else writesArray = true;
        }
        for (int i = 0; i < node.getChildCount(); i++) inspect(node.getChild(i));
    }
    // 只为进入循环前已经存在、且循环内可能修改的局部整数生成 phi。
    List<Operand> modified(Function<String, Operand> lookup) {
        return writes.keySet().stream().map(lookup)
                .filter(x -> x != null && x.kind() == Kind.LOCAL).toList();
    }
    // 只接受无副作用且循环期间不会变化的边界，如 n、n-1。
    private boolean invariant(Splc.ExpressionContext expr, Translation gen) {
        if (expr instanceof Splc.IntegerLiteralContext) return true;
        // 稀疏行的结束位置可在入口读取一次，前提是没有任何可能修改内存的操作。
        if (expr instanceof Splc.SubscriptContext s && !hasCall && !writesArray
                && s.expression(0) instanceof Splc.VariableContext && invariant(s.expression(1), gen)
                && writes.keySet().stream().allMatch(n -> gen.lookup(n) == null || gen.lookup(n).kind() == Kind.LOCAL))
            return true;
        if (expr instanceof Splc.VariableContext v)
            return !writes.containsKey(v.getText()) && gen.lookup(v.getText()).kind() == Kind.LOCAL;
        return expr instanceof Splc.ArithmeticContext a
                && (a.op.getType() == Splc.PLUS || a.op.getType() == Splc.MINUS)
                && invariant(a.expression(0), gen) && invariant(a.expression(1), gen);
    }
    // 只匹配变量和常量，允许 i+d 与 d+i，不交换减法。
    private static Splc.ArithmeticContext updateOf(Splc.BlockContext block, String name) {
        var list = block.statement();
        if (list.isEmpty()) return null;
        var last = list.get(list.size() - 1).expressionStatement();
        if (last == null || !(last.expression() instanceof Splc.AssignmentContext update)
                || !name.equals(update.expression(0).getText())
                || !(update.expression(1) instanceof Splc.ArithmeticContext a)) return null;
        return a;
    }
    static int increment(Splc.BlockContext block, String name) {
        var a = updateOf(block, name);
        if (a == null) return 0;
        int side = name.equals(a.expression(0).getText()) ? 0 : 1;
        if (!name.equals(a.expression(side).getText())
                || !(a.expression(1 - side) instanceof Splc.IntegerLiteralContext num)) return 0;
        int d = new java.math.BigInteger(num.getText()).intValue();
        if (a.op.getType() == Splc.PLUS) return d;
        return a.op.getType() == Splc.MINUS && side == 0 ? -d : 0;
    }
    static boolean reversed(int op) { return op == Splc.GT || op == Splc.GE; }
    static boolean inclusive(int op) { return op == Splc.LE || op == Splc.GE; }
    record Counter(String name, Operand variable, String bound, int step, boolean inclusive) {}
    private Counter analyze(Splc.WhileStatementContext loop, Splc.ExpressionContext condition, Translation gen) {
        if (!(condition instanceof Splc.ComparisonContext test)) return null;
        int op = test.op.getType();
        if (op == Splc.EQ || op == Splc.NEQ) return null;
        // 让变化的下标位于左侧，边界只允许无副作用的不变量。
        int side = invariant(test.expression(1), gen) ? 0 : 1;
        var limit = test.expression(1 - side);
        if (side == 1 && !invariant(limit, gen)) return null;
        int step = reversed(op) == (side == 1) ? 1 : -1;
        var index = test.expression(side);
        if (step == 1 && !inclusive(op) && index instanceof Splc.ArithmeticContext a
                && a.op.getType() == Splc.PLUS) {
            int one = a.expression(0).getText().equals("1") ? 0 : 1;
            if (!a.expression(one).getText().equals("1")) return null;
            index = a.expression(1-one);
            paired = true;
        }
        if (!(index instanceof Splc.VariableContext)) { return null; }
        String name = index.getText();
        Operand variable = gen.lookup(name);
        int delta = increment(loop.block(), name);
        // 运行时步长必须来自循环外且不被修改。范围检测和原循环共用同一个值。
        var update = updateOf(loop.block(), name);
        if (delta == 0 && step == 1 && inclusive(op) && !hasReturn && !hasCall && loopCount == 1 && nodes <= 65
                && update != null && update.op.getType() == Splc.PLUS && update.expression(0).getText().equals(name)
                && update.expression(1) instanceof Splc.VariableContext p && !declared.contains(p.getText())
                && invariant(p, gen)) {
            stride = gen.body.read(gen.visit(p)).ir();
            delta = 1;
        }
        if (Integer.signum(delta) != step || variable.kind() != Kind.LOCAL
                || declared.contains(name) || writes.getOrDefault(name, 0) != 1) return null;
        if (paired && (delta != 2 || !gen.body.read(variable).ir().equals("0"))) return null;
        String bound = gen.body.read(gen.visit(limit)).ir();
        return new Counter(name, variable, bound, delta, inclusive(op));
    }
    // i 从零开始。短的等长前缀先并行比较，在差异掩码中找首个 1。
    private boolean prefix(Splc.WhileStatementContext loop, Splc.LogicalAndContext and, Translation gen) {
        if (!(and.expression(0) instanceof Splc.ComparisonContext bound)) return false;
        int op = bound.op.getType(), side = reversed(op) ? 1 : 0;
        if (op == Splc.EQ || op == Splc.NEQ || !(bound.expression(side) instanceof Splc.VariableContext i)
                || !invariant(bound.expression(1 - side), gen)
                || !(and.expression(1) instanceof Splc.ComparisonContext test) || test.op.getType() != Splc.EQ
                || loop.block().statement().size() != 1 || increment(loop.block(), i.getText()) != 1) return false;
        String upper = gen.body.read(gen.visit(bound.expression(1 - side))).ir();
        if (upper.startsWith("%")) return false;
        int size = Integer.parseInt(upper) + (inclusive(op) ? 1 : 0);
        Operand index = gen.lookup(i.getText());
        if (size < 2 || size > 8 || index.kind() != Kind.LOCAL || !gen.body.read(index).ir().equals("0")
                || java.nio.ByteOrder.nativeOrder() != java.nio.ByteOrder.LITTLE_ENDIAN) return false;
        for (var x : test.expression()) {
            if (!(x instanceof Splc.SubscriptContext sub) || !sub.expression(1).getText().equals(i.getText())) return false;
            var base = sub.expression(0);
            boolean rowAccess = base instanceof Splc.SubscriptContext;
            if (base instanceof Splc.SubscriptContext row) {
                if (!invariant(row.expression(1), gen)) return false;
                base = row.expression(0);
            }
            if (!(base instanceof Splc.VariableContext)) return false;
            Operand root = gen.lookup(base.getText());
            if (root.ir().startsWith("%arg") || !(root.type() instanceof ArrayType t)) return false;
            Type type = rowAccess ? t.element() : t;
            if (!(type instanceof ArrayType a) || a.element() != INT || a.length() < size) return false;
        }
        if (gen.module.indexOf("@llvm.cttz.") < 0) gen.module.append("declare i32 @llvm.cttz.i32(i32, i1 immarg)\n");
        String vec = "<" + size + " x i32>";
        FunctionBody body = gen.body;
        String left = body.assign("load " + vec + ", " + gen.visit(test.expression(0)).typed() + ", align 4");
        String right = body.assign("load " + vec + ", " + gen.visit(test.expression(1)).typed() + ", align 4");
        // 只读取行内元素。把比较宽度补到 2、4 或 8，多出的位在哨兵之后，不影响结果。
        int width = Integer.highestOneBit(size - 1) * 2;
        if (width != size) {
            StringJoiner lanes = new StringJoiner(", ", "<", ">");
            for (int k = 0; k < width; k++) lanes.add("i32 " + k);
            String pad = ", " + vec + " poison, <" + width + " x i32> " + lanes;
            left = body.assign("shufflevector " + vec + " " + left + pad);
            right = body.assign("shufflevector " + vec + " " + right + pad);
        }
        String ne = body.assign("icmp ne <" + width + " x i32> " + left + ", " + right);
        String mask = body.assign("freeze <" + width + " x i1> " + ne);
        String bits = body.assign("bitcast <" + width + " x i1> " + mask + " to i" + width);
        String packed = body.assign("zext i" + width + " " + bits + " to i32");
        // 第 size 位是哨兵。全部相等时返回 size，cttz 永远不会遇到零。
        String stop = body.assign("or i32 " + packed + ", " + (1 << size));
        String count = body.assign("call i32 @llvm.cttz.i32(i32 " + stop + ", i1 true)");
        body.store(new Operand(INT, count, Kind.VALUE), index);
        body.usesVectors = true;
        return true;
    }
    // 短行有两种处理方式。只读时逐列判断，带写入或前缀比较时只特化满行。
    private boolean shortRow(Splc.WhileStatementContext loop, Translation gen) {
        if (cell == null || loopCount != 1 || hasCall || hasReturn || nodes > 190) return false;
        var cond = loop.expression() instanceof Splc.LogicalAndContext a ? a.expression(0) : loop.expression();
        if (!(cond instanceof Splc.ComparisonContext test) || test.op.getType() != Splc.LT
                || !(test.expression(1) instanceof Splc.VariableContext v) || !invariant(v, gen)
                || !(test.expression(0) instanceof Splc.VariableContext i) || increment(loop.block(), i.getText()) != 1
                || !i.getText().equals(cell.expression(1).getText())) return false;
        var row = (Splc.SubscriptContext) cell.expression(0);
        Operand arr = gen.lookup(row.expression(0).getText()), limit = gen.lookup(v.getText());
        if (arr == null || !(arr.type() instanceof ArrayType t) || !(t.element() instanceof ArrayType vec)
                || vec.length() < 2 || vec.length() > 8 || !gen.body.read(limit).ir().startsWith("%")) return false;
        FunctionBody b = gen.body;
        // 只有局部更新时，逐列保留退出检查；数组写入仍用一次宽度判断。
        if (!writesArray && loop.expression() == cond && gen.lookup(i.getText()).kind() == Kind.LOCAL
                && b.read(gen.lookup(i.getText())).ir().equals("0") && !declared.contains(i.getText())
                && writes.getOrDefault(i.getText(), 0) == 1) {
            return checkedCopies(loop, gen, vec.length(), null, cond, true);
        }
        String yes = b.label("fullrow"), no = b.label("partial"), end = b.label("merge");
        String n = Integer.toString(vec.length());
        b.branch(b.assign("icmp eq i32 " + b.read(limit).ir() + ", " + n), yes, no);
        b.startBlock(yes);
        b.store(new Operand(INT, n, Kind.VALUE), limit);
        // 该分支中的上界已是常量，再次访问时不会递归生成特化分支。
        gen.visit(loop);
        b.jump(end);
        b.startBlock(no);
        gen.plainLoop(loop, this);
        b.join(end);
        return true;
    }
    // 已知至多执行 K 次。依次检查真正的退出条件，首次失败就直接跳到末尾。
    private boolean bounded(Splc.WhileStatementContext loop, Splc.LogicalAndContext and, Translation gen) {
        var guard = and;
        if (guard.expression(0) instanceof Splc.LogicalAndContext left) guard = left;
        if (hasCall || hasReturn || !(guard.expression(0) instanceof Splc.ComparisonContext limit)
                || !(limit.expression(0) instanceof Splc.VariableContext)
                || !(limit.expression(1) instanceof Splc.IntegerLiteralContext)) return false;
        Counter c = analyze(loop, limit, gen);
        if (c == null || c.inclusive() || c.step() != 1 && c.step() != -1) return false;
        String start = gen.body.read(c.variable()).ir();
        if (start.startsWith("%")) return false;
        long count = ((long) Integer.parseInt(c.bound()) - Integer.parseInt(start)) * c.step();
        if (count > 8 || count * nodes > 1200) return false;
        return count <= 0 || checkedCopies(loop, gen, (int) count, guard == and ? null : guard.expression(1),
                and.expression(1), false);
    }
    // 不提前读取下一列。上限不能从源码证明时，展开部分走完后从当前下标继续原循环。
    private boolean checkedCopies(Splc.WhileStatementContext loop, Translation gen, int count,
                                  Splc.ExpressionContext first, Splc.ExpressionContext last, boolean resume) {
        FunctionBody b = gen.body;
        String exit = b.label("stop");
        for (int j = 0; j < count; j++) {
            String next = b.label("check");
            if (first != null) {
                String more = b.label("more");
                gen.branchOn(first, more, exit);
                b.startBlock(more);
            }
            gen.branchOn(last, next, exit);
            b.startBlock(next);
            gen.shortBody(loop.block());
        }
        if (resume) gen.plainLoop(loop, this);
        b.join(exit);
        return true;
    }
    boolean optimize(Splc.WhileStatementContext loop, Translation gen) {
        if (shortRow(loop, gen)) return true;
        if (loopCount > 2 || loopCount == 2 && (hasCall || hasReturn || nodes > 400)) return false;
        if (loop.expression() instanceof Splc.LogicalAndContext and)
            return prefix(loop, and, gen) || loopCount == 1 && bounded(loop, and, gen);
        Counter counter = analyze(loop, loop.expression(), gen);
        if (counter == null) return false;
        FunctionBody body = gen.body;
        String start = body.read(counter.variable()).ir(), bound = counter.bound();
        // 只有步长为正，且 i + 7*d <= n 时才连做八步。用 i64 计算，剩余部分交回原循环。
        if (stride != null) {
            String d = body.pure("sext i32 " + stride + " to i64"), n = body.pure("sext i32 " + bound + " to i64");
            String limit = body.pure("sub i64 " + n + ", " + body.pure("mul i64 " + d + ", 7"));
            String fits = body.pure("icmp sge i64 " + limit + ", -2147483648");
            String positive = body.pure("icmp sgt i32 " + stride + ", 0");
            var bulk = new Counter(counter.name(), counter.variable(), body.pure("trunc i64 " + limit + " to i32"), 1, true);
            batch(body, bulk, modified(gen::lookup), 1, body.pure("and i1 " + positive + ", " + fits), end -> {
                for (int i = 0; i < 8; i++) gen.visit(loop.block());
            });
            gen.plainLoop(loop, this);
            return true;
        }
        if (!start.startsWith("%") && !bound.startsWith("%")) {
            // 以访问跨度除以步长并向上取整。例如 1、3、5、7 恰好执行四轮。
            long step = counter.step();
            long distance = ((long) Integer.parseInt(bound) - Integer.parseInt(start)) * Long.signum(step);
            long span = distance + (counter.inclusive() ? 1 : 0) - (paired ? 1 : 0);
            long trips = Math.max(0, (span + Math.abs(step) - 1) / Math.abs(step));
            long after = Integer.parseInt(start) + trips * counter.step();
            if (trips <= 8 && nodes * trips <= 1600 && after == (int) after) {
                for (int i = 0; i < trips && !body.terminated; i++) gen.shortBody(loop.block());
                return true;
            }
        }
        if (loopCount == 2) {
            if (!Vectors.tryColumns(gen, loop.block(), counter)) { return false; }
            // 不足八列时回到原来的逐列循环。
            batch(body, counter, modified(gen::lookup), 1, null, end -> gen.visit(loop.block()));
            return true;
        }
        if (!paired && Math.abs(counter.step()) != 1) { return false; }
        if (hasReturn || nodes > 400) { return false; }
        List<Operand> changed = modified(gen::lookup);
        // 优先打包连续元素。存在跨轮依赖时，按原顺序展开标量循环。
        // 带分支的数组写入容易放大标量代码，保留单次循环体。
        boolean rowEnd = loop.expression() instanceof Splc.ComparisonContext c
                && c.expression().stream().anyMatch(x -> x instanceof Splc.SubscriptContext);
        int width = hasCall || branchedStore || rowEnd ? 1 : cell != null ? 8 : (nodes < 75 ? 4 : 2);
        boolean packed = Vectors.tryLoop(gen, loop.block(), counter);
        if (!packed && width > 1) {
            batch(body, counter, changed, width, null, end -> {
                for (int i = 0; i < width; i++) gen.visit(loop.block());
            });
        }
        // 剩下不足一组的元素，仍按原来的顺序逐个处理。
        batch(body, counter, changed, 1, null, end -> gen.visit(loop.block()));
        return true;
    }
    // 先判断能否做一整组，之后在每组末尾判断下一组，少一次无条件跳转。
    static void batch(FunctionBody body, Counter c, List<Operand> changed, int width,
                      String guard, java.util.function.Consumer<String> work) {
        String head = body.label("batch" + width), end = body.label("done");
        // i < n 每组做 4 次时必须 i <= n-4。用 i64 计算，避免 n 接近 INT_MIN 时回绕。
        String bound = body.pure("sext i32 " + c.bound() + " to i64");
        int offset = (width - (c.inclusive() ? 1 : 0)) * c.step();
        String limit = body.pure("sub i64 " + bound + ", " + offset);
        String pred = c.step() > 0 ? "sle" : "sge";
        String first = body.pure("sext i32 " + body.read(c.variable()).ir() + " to i64");
        String enter = body.pure("icmp " + pred + " i64 " + first + ", " + limit);
        // 若能通过入口检查，limit 一定可表示为 i32。回边直接比较 32 位索引。
        String last = body.pure("trunc i64 " + limit + " to i32");
        if (guard != null) { enter = body.pure("and i1 " + enter + ", " + guard); }
        body.branch(enter, head, end);
        var loop = body.enterLoop(head, changed);
        work.accept(end);
        String index = body.read(c.variable()).ir();
        body.branch(body.pure("icmp " + pred + " i32 " + index + ", " + last), head, end);
        body.fillPhis(loop);
        body.startBlock(end);
    }
}
