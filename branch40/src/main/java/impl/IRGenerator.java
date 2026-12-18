package impl;

import generated.Splc;
import generated.SplcBaseVisitor;
import java.math.BigInteger;
import java.util.*;
import static impl.Types.*;

/** 沿用 Project 5 的访问器。先收集声明，再按语句生成优化后的 LLVM IR。 */
public class IRGenerator {
    public String generate(Splc.ProgramContext program) { return new Translation().translate(program); }
}

// 每个源程序都有自己的符号表。先看 visitWhileStatement 和 visitArithmetic。
final class Translation extends SplcBaseVisitor<Operand> {
    final StringBuilder module = new StringBuilder();
    final Map<String, Map<String, Field>> structures = new HashMap<>();
    private final Map<String, Operand> globals = new HashMap<>();
    private final Map<String, Signature> functions = new HashMap<>();
    private final Deque<Map<String, Operand>> scopes = new ArrayDeque<>();
    FunctionBody body;
    final Map<String, Splc.FunctionDefContext> definitions = new HashMap<>();
    final StructArrays layout = new StructArrays(this);
    private IntMath math;
    Map<Splc.ArithmeticContext, Operand> early = new HashMap<>();
    // 只有已展开的短循环才额外考虑把多条局部赋值变成 select。
    private boolean singleUpdate;
    void shortBody(Splc.BlockContext block) {
        // 同一轮有多次分支修正时，全部改为选值会拉长依赖链。
        boolean outer = singleUpdate;
        singleUpdate = block.statement().stream().filter(s -> s.ifStatement() != null).count() == 1;
        visit(block);
        singleUpdate = outer;
    }
    String translate(Splc.ProgramContext program) {
        layout.analyze(program);
        functions.put("read", new Signature("@read", INT, List.of()));
        functions.put("write", new Signature("@write", INT, List.of(new Parameter("x", INT))));
        module.append("declare i32 @read()\n")
              .append("declare i32 @write(i32)\n")
              .append("declare i32 @__spl_pow(i32, i32)\n\n");
        // 先收集声明，保证函数可以递归、互相调用。
        for (var d : program.globalDef()) {
            if (d.structDef() != null) visit(d.structDef());
            else if (d.globalVarDef() != null) visit(d.globalVarDef());
            else declareFunction(d.functionDef());
        }
        for (var d : program.globalDef()) if (d.functionDef() != null) visit(d.functionDef());
        return module.toString();
    }
    private Type typeOf(Splc.TypeContext type) {
        return type.INT() != null ? INT : new StructType(type.Identifier().getText());
    }
    private Type typeOf(Splc.VariableDeclContext declaration) {
        Type type = typeOf(declaration.type());
        List<Splc.ArrayDimensionContext> dimensions = declaration.arrayDimension();
        for (int i = dimensions.size() - 1; i >= 0; i--) {
            int length = Integer.parseInt(dimensions.get(i).Number().getText());
            type = new ArrayType(length, type);
        }
        return type;
    }
    @Override public Operand visitStructDef(Splc.StructDefContext ctx) {
        String name = ctx.Identifier().getText();
        Map<String, Field> fields = new LinkedHashMap<>();
        StringJoiner layout = new StringJoiner(", ", "{ ", " }");
        for (Splc.FieldDefContext field : ctx.fieldDef()) {
            Splc.VariableDeclContext declaration = field.variableDecl();
            Type type = typeOf(declaration);
            fields.put(declaration.Identifier().getText(), new Field(type, fields.size()));
            layout.add(type.ir());
        }
        structures.put(name, fields);
        module.append(new StructType(name).ir()).append(" = type ").append(layout).append('\n');
        return null;
    }
    @Override public Operand visitGlobalVarDef(Splc.GlobalVarDefContext ctx) {
        Splc.VariableDeclContext declaration = ctx.variableDecl();
        String name = declaration.Identifier().getText();
        Type type = typeOf(declaration);
        String symbol = "@spl.global." + name;
        globals.put(name, layout.declare(name, type, symbol));
        return null;
    }
    private void declareFunction(Splc.FunctionDefContext ctx) {
        String name = ctx.Identifier().getText();
        boolean entry = name.equals("main0");
        String symbol = entry ? "@main0" : "@spl.fn." + name;
        List<Parameter> parameters = new ArrayList<>();
        if (ctx.parameterList() != null) for (var parameter : ctx.parameterList().parameter()) {
            var d = parameter.variableDecl();
            parameters.add(new Parameter(d.Identifier().getText(), typeOf(d)));
        }
        functions.put(name, new Signature(symbol, typeOf(ctx.type()), parameters));
        definitions.put(name, ctx);
    }
    @Override public Operand visitFunctionDef(Splc.FunctionDefContext ctx) {
        String name = ctx.Identifier().getText();
        Signature function = functions.get(name);
        Type returnType = function.returnType();
        List<Parameter> parameters = function.parameters();
        boolean entry = name.equals("main0");
        body = new FunctionBody();
        math = new IntMath(body);
        scopes.push(new HashMap<>());
        StringJoiner formalArguments = new StringJoiner(", ");
        for (int i = 0; i < parameters.size(); i++) {
            Parameter parameter = parameters.get(i);
            String argument = "%arg" + i;
            formalArguments.add(parameter.irType() + " " + argument);
            Operand storage;
            if (parameter.type() instanceof ArrayType) {
                storage = new Operand(parameter.type(), argument, Kind.ADDRESS);
            } else {
                storage = body.declare(parameter.type(), parameter.name());
                body.store(new Operand(parameter.type(), argument, Kind.VALUE), storage);
            }
            scopes.peek().put(parameter.name(), storage);
        }
        translateStatements(ctx.block());
        if (!body.terminated) { body.terminate("ret " + returnType.ir() + " zeroinitializer"); }
        scopes.pop();
        module.append("\ndefine ").append(entry ? "" : "internal ").append(returnType.ir())
              .append(' ').append(function.irName()).append('(').append(formalArguments).append(')')
              .append(body.usesVectors ? Vectors.target() : "").append(" {\n")
              .append(body.render()).append("}\n");
        return null;
    }
    @Override public Operand visitBlock(Splc.BlockContext ctx) {
        scopes.push(new HashMap<>());
        translateStatements(ctx);
        body.leaveScope(scopes.pop());
        return null;
    }
    private void translateStatements(Splc.BlockContext ctx) {
        for (Splc.StatementContext statement : ctx.statement()) {
            if (body.terminated) { break; }
            visit(statement);
        }
    }
    @Override public Operand visitLocalVarDef(Splc.LocalVarDefContext ctx) {
        Splc.VariableDeclContext declaration = ctx.variableDecl();
        Operand storage = layout.declare(declaration.Identifier().getText(), typeOf(declaration), null);
        scopes.peek().put(declaration.Identifier().getText(), storage);
        if (ctx.expression() != null) body.store(valueOf(visit(ctx.expression())), storage);
        return null;
    }
    // select 会计算两边。这里只允许纯表达式，数组读取必须已由条件执行。
    private boolean safe(Splc.ExpressionContext x, List<String> available) {
        if (x instanceof Splc.IntegerLiteralContext || x instanceof Splc.VariableContext) return true;
        if (x instanceof Splc.ParenthesizedContext p) return safe(p.expression(), available);
        if (x instanceof Splc.SubscriptContext || x instanceof Splc.MemberContext) {
            return available.contains(x.getText());
        }
        if (x instanceof Splc.ArithmeticContext a) {
            if (a.op.getType() == Splc.DIV || a.op.getType() == Splc.MOD) {
                // 只提前执行除数已知为正的整数除模，避免把除零带到另一条分支。
                if (!(a.expression(1) instanceof Splc.IntegerLiteralContext number)
                        || new BigInteger(number.getText()).intValue() <= 0) return false;
            }
            return safe(a.expression(0), available) && safe(a.expression(1), available);
        }
        if (x instanceof Splc.UnaryContext u) { return safe(u.expression(), available); }
        return false;
    }
    static Splc.AssignmentContext singleAssignment(Splc.BlockContext block) {
        if (block.statement().size() != 1) { return null; }
        var statement = block.statement(0).expressionStatement();
        return statement != null && statement.expression() instanceof Splc.AssignmentContext a ? a : null;
    }
    // 两条路径都必须只写局部整数，不能额外读数组、调用函数或冒除零风险。
    private boolean localBlock(Splc.BlockContext block) {
        for (var s : block.statement()) {
            var e = s.expressionStatement();
            var nested = s.ifStatement();
            if (nested != null && nested.expression() instanceof Splc.ComparisonContext cmp
                    && safe(cmp.expression(0), List.of()) && safe(cmp.expression(1), List.of())
                    && nested.block().stream().allMatch(this::localBlock)) continue;
            if (e == null || !(e.expression() instanceof Splc.AssignmentContext a)
                    || !(a.expression(0) instanceof Splc.VariableContext v)
                    || lookup(v.getText()).kind() != Kind.LOCAL
                    || !safe(a.expression(1), List.of())) return false;
        }
        return true;
    }
    // 若两个分支把比较的两端分别写到同一位置，再各自推进下标，就只需一次写回。
    private boolean pickSource(Splc.IfStatementContext ctx) {
        if (ctx.ELSE() == null) return false;
        var test = ctx.expression();
        var or = test instanceof Splc.LogicalOrContext x ? x : null;
        if (or != null) test = or.expression(1);
        while (test instanceof Splc.ParenthesizedContext p) test = p.expression();
        var and = test instanceof Splc.LogicalAndContext x ? x : null;
        if (or != null) {
            if (and == null || !localTest(or.expression(0)) || !localTest(and.expression(0))) return false;
            test = and.expression(1);
        }
        if (!(test instanceof Splc.ComparisonContext cmp)) return false;
        Splc.ExpressionContext dst = null;
        for (int k = 0; k < 2; k++) {
            var block = ctx.block(k);
            if (block.statement().size() != 2) return false;
            var first = block.statement(0).expressionStatement();
            if (first == null || !(first.expression() instanceof Splc.AssignmentContext put)
                    || !(put.expression(0) instanceof Splc.SubscriptContext out) || !readOnly(out)
                    || dst != null && !dst.getText().equals(out.getText())
                    || !(cmp.expression(k) instanceof Splc.SubscriptContext src)
                    || !src.getText().equals(put.expression(1).getText())
                    || !(src.expression(0) instanceof Splc.VariableContext base)
                    || !(lookup(base.getText()).type() instanceof ArrayType arr) || arr.element() != INT
                    || !(src.expression(1) instanceof Splc.VariableContext i)
                    || lookup(i.getText()).kind() != Kind.LOCAL || Loops.increment(block, i.getText()) != 1) return false;
            dst = out;
        }
        // 此处只计算地址（普通 GEP），下标和基址都没有副作用。
        var a = visit(cmp.expression(0));
        var b = visit(cmp.expression(1));
        String end = body.label("picked");
        if (or != null) {
            // x || (y && 比较)：x 为真或 y 为假时，只能读取被选中的地址。
            String edge = body.label("edge"), both = body.label("both");
            String x = condition(visit(or.expression(0))), y = condition(visit(and.expression(0)));
            String denied = body.pure("xor i1 " + y + ", true");
            body.branch(body.pure("or i1 " + x + ", " + denied), edge, both);
            body.startBlock(edge);
            String ptr = body.assign("select i1 " + x + ", " + a.typed() + ", " + b.typed());
            body.store(integer("load i32, ptr " + ptr), visit(dst));
            body.choose(x, () -> visit(ctx.block(0).statement(1)), () -> visit(ctx.block(1).statement(1)));
            body.jump(end);
            body.startBlock(both);
        }
        // 两侧都有效时复用比较的两个值。后续迭代仍按原顺序进行。
        Operand l = valueOf(a), r = valueOf(b);
        String bit = body.pure("icmp " + predicate(cmp) + " " + l.typed() + ", " + r.ir());
        body.store(integer("select i1 " + bit + ", " + l.typed() + ", " + r.typed()), visit(dst));
        body.choose(bit, () -> visit(ctx.block(0).statement(1)), () -> visit(ctx.block(1).statement(1)));
        if (or != null) body.join(end);
        return true;
    }
    private boolean trySelect(Splc.IfStatementContext ctx) {
        // 比较两个变量后，允许用同一个条件选择多个局部结果。对常量阈值仍保留稀疏更新。
        boolean skipUpdates = !singleUpdate && ctx.ELSE() == null && ctx.block(0).statement().size() > 1
                && ctx.expression() instanceof Splc.ComparisonContext test
                && test.op.getType() != Splc.EQ && test.op.getType() != Splc.NEQ
                && !(test.expression(0) instanceof Splc.VariableContext && test.expression(1) instanceof Splc.VariableContext);
        boolean keepGuard = ctx.expression() instanceof Splc.LogicalAndContext and
                && (ctx.ELSE() != null || !localTest(and.expression(1)));
        if (!skipUpdates && !keepGuard && ctx.block().stream().allMatch(this::localBlock)) {
            String mask = ctx.expression() instanceof Splc.ComparisonContext c
                    ? compare(c) : condition(visit(ctx.expression()));
            body.choose(mask, () -> translateStatements(ctx.block(0)), () -> {
                if (ctx.ELSE() != null) translateStatements(ctx.block(1));
            });
            return true;
        }
        if (!(ctx.expression() instanceof Splc.ComparisonContext test)) { return false; }
        var yes = singleAssignment(ctx.block(0));
        var no = ctx.ELSE() == null ? null : singleAssignment(ctx.block(1));
        if (yes == null || (ctx.ELSE() != null && no == null)) { return false; }
        var target = yes.expression(0);
        List<String> available = List.of(test.expression(0).getText(), test.expression(1).getText());
        if (!safe(yes.expression(1), available) || !safe(target, available)
                || no != null && (!target.getText().equals(no.expression(0).getText())
                                 || !safe(no.expression(1), available))) {
            return false;
        }
        if (!(target instanceof Splc.VariableContext || target instanceof Splc.SubscriptContext
                || target instanceof Splc.MemberContext) || !readOnly(test)) {
            return false;
        }
        // 只改写 int 赋值。结构体的值仍由普通分支处理。
        if (target instanceof Splc.VariableContext v && lookup(v.getText()).type() != INT) return false;
        String testBit = compare(test);
        Operand dest = visit(target);
        Operand a = valueOf(visit(yes.expression(1)));
        Operand b = no == null ? body.read(dest) : valueOf(visit(no.expression(1)));
        body.store(integer("select i1 " + testBit + ", " + a.typed() + ", " + b.typed()), dest);
        return true;
    }
    private boolean readOnly(org.antlr.v4.runtime.tree.ParseTree node) {
        if (node instanceof Splc.AssignmentContext || node instanceof Splc.FunctionCallContext) return false;
        for (int i = 0; i < node.getChildCount(); i++) if (!readOnly(node.getChild(i))) return false;
        return true;
    }
    // 两个分支独立生成。返回的分支不会向 if.end 传值。
    @Override public Operand visitIfStatement(Splc.IfStatementContext ctx) {
        if (pickSource(ctx) || trySelect(ctx)) { return null; }
        String thenLabel = body.label("if.then");
        String endLabel = body.label("if.end");
        boolean hasElse = ctx.ELSE() != null;
        // 较长的 && 链先汇合失败路径，避免每条失败边都重复保存变量。
        boolean chain = ctx.expression() instanceof Splc.LogicalAndContext and
                && and.expression(0) instanceof Splc.LogicalAndContext;
        String elseLabel = hasElse || chain ? body.label("if.else") : endLabel;
        branchOn(ctx.expression(), thenLabel, elseLabel);
        body.startBlock(thenLabel);
        visit(ctx.block(0));
        boolean thenFallsThrough = !body.terminated;
        if (thenFallsThrough) { body.jump(endLabel); }
        if (!elseLabel.equals(endLabel)) {
            body.startBlock(elseLabel);
            if (hasElse) visit(ctx.block(1));
            if (body.terminated && !thenFallsThrough) { return null; }
            if (!body.terminated) { body.jump(endLabel); }
        }
        body.startBlock(endLabel);
        return null;
    }
    @Override public Operand visitWhileStatement(Splc.WhileStatementContext ctx) {
        Loops analysis = new Loops(ctx);
        var saved = early;
        early = new HashMap<>(saved);
        analysis.hoist(this);
        if (!analysis.optimize(ctx, this)) plainLoop(ctx, analysis);
        early = saved;
        return null;
    }
    Operand plainLoop(Splc.WhileStatementContext ctx, Loops analysis) {
        // 顺向扫描先检查一次，回边直接判断。仍先检查上界，再访问元素。
        boolean outerScan = ctx.expression() instanceof Splc.ComparisonContext c && c.op.getType() == Splc.LT
                && c.expression(0) instanceof Splc.VariableContext && c.expression(1) instanceof Splc.VariableContext
                && analysis.scans();
        if (outerScan || ctx.expression() instanceof Splc.LogicalAndContext and
                && and.expression(0) instanceof Splc.ComparisonContext bound && bound.op.getType() == Splc.LT
                && and.expression(1) instanceof Splc.ComparisonContext) {
            String head = body.label("repeat");
            String exit = body.label("exit");
            branchOn(ctx.expression(), head, exit);
            var loop = body.enterLoop(head, analysis.modified(this::lookup));
            visit(ctx.block());
            if (!body.terminated) branchOn(ctx.expression(), head, exit);
            body.fillPhis(loop);
            body.startBlock(exit);
            return null;
        }
        // 次数未知时保留循环。beginLoop 预留 phi，endLoop 补上回边。
        var loop = body.beginLoop(analysis.modified(this::lookup));
        String bodyLabel = body.label("while.body");
        String endLabel = body.label("while.end");
        branchOn(ctx.expression(), bodyLabel, endLabel);
        body.startBlock(bodyLabel, analysis.readsAgain() && ctx.expression() instanceof Splc.LogicalAndContext);
        visit(ctx.block());
        body.endLoop(loop);
        body.startBlock(endLabel);
        return null;
    }
    @Override public Operand visitReturnStatement(Splc.ReturnStatementContext ctx) {
        Operand result = valueOf(visit(ctx.expression()));
        body.terminate("ret " + result.typed());
        return null;
    }
    @Override public Operand visitIntegerLiteral(Splc.IntegerLiteralContext ctx) {
        int number = new BigInteger(ctx.Number().getText()).intValue();
        return new Operand(INT, Integer.toString(number), Kind.VALUE);
    }
    @Override public Operand visitVariable(Splc.VariableContext ctx) {
        return Objects.requireNonNull(lookup(ctx.getText()), ctx.getText());
    }
    Operand lookup(String name) {
        for (var scope : scopes) if (scope.containsKey(name)) return scope.get(name);
        return globals.get(name);
    }
    @Override public Operand visitParenthesized(Splc.ParenthesizedContext ctx) { return visit(ctx.expression()); }
    @Override public Operand visitAssignment(Splc.AssignmentContext ctx) {
        Operand destination = visit(ctx.expression(0));
        Operand value = valueOf(visit(ctx.expression(1)));
        body.store(value, destination);
        return value;
    }
    @Override public Operand visitSubscript(Splc.SubscriptContext ctx) {
        Operand array = addressOf(visit(ctx.expression(0)));
        return element(array, valueOf(visit(ctx.expression(1))));
    }
    private Operand element(Operand array, Operand index) {
        Type element = ((ArrayType) array.type()).element();
        String address = body.pure("getelementptr " + array.type().ir() + ", " + array.typed()
                                     + ", i32 0, " + index.typed());
        return body.element(array, new Operand(element, address, Kind.ADDRESS));
    }
    @Override public Operand visitMember(Splc.MemberContext ctx) {
        Operand fieldArray = layout.column(ctx);
        if (fieldArray != null) {
            var sub = (Splc.SubscriptContext) ctx.expression();
            return element(fieldArray, valueOf(visit(sub.expression(1))));
        }
        Operand structure = visit(ctx.expression());
        StructType type = (StructType) structure.type();
        Field field = structures.get(type.name()).get(ctx.Identifier().getText());
        if (structure.address()) {
            String address = body.pure("getelementptr " + type.ir() + ", " + structure.typed()
                                         + ", i32 0, i32 " + field.index());
            return body.element(structure, new Operand(field.type(), address, Kind.ADDRESS));
        }
        String value = body.assign("extractvalue " + structure.typed() + ", " + field.index());
        return new Operand(field.type(), value, Kind.VALUE);
    }
    @Override public Operand visitFunctionCall(Splc.FunctionCallContext ctx) {
        String name = ctx.Identifier().getText();
        Signature function = functions.get(name);
        if (function == null) throw new IllegalArgumentException("Unknown SPL function: " + name);
        StringJoiner arguments = new StringJoiner(", ");
        List<Operand> actual = new ArrayList<>();
        if (ctx.argumentList() != null) for (var expr : ctx.argumentList().expression()) {
            Operand raw = visit(expr);
            Type type = function.parameters().get(actual.size()).type();
            Operand arg = type instanceof ArrayType ? addressOf(raw) : valueOf(raw);
            actual.add(arg);
            arguments.add(arg.typed());
        }
        Type type = function.returnType();
        Operand inlined = definitions.containsKey(name) ? inline(name, actual) : null;
        if (inlined != null) return inlined;
        String result = body.call("call " + type.ir() + " " + function.irName() + "(" + arguments + ")");
        return new Operand(type, result, Kind.VALUE);
    }
    // 小函数只内联一层。先求实参，再用形参绑定这些值，避免重复执行实参。
    private Operand inline(String name, List<Operand> actual) {
        var statements = definitions.get(name).block().statement();
        if (statements.isEmpty() || statements.size() > 2 || functions.get(name).returnType() != INT) return null;
        var last = statements.get(statements.size() - 1).returnStatement();
        if (last == null || !readOnly(last.expression())) { return null; }
        var choice = statements.get(0).ifStatement();
        // 两个返回值将同时求出，因此限制为不会读数组、不会除零的纯表达式。
        if (statements.size() == 2 && (!safe(last.expression(), List.of())
                || choice == null || choice.ELSE() != null
                || choice.block(0).statement().size() != 1
                || choice.block(0).statement(0).returnStatement() == null
                || !safe(choice.block(0).statement(0).returnStatement().expression(), List.of())
                || !readOnly(choice.expression()))) {
            return null;
        }
        Map<String, Operand> params = new HashMap<>(globals);
        for (int i = 0; i < actual.size(); i++) params.put(functions.get(name).parameters().get(i).name(), actual.get(i));
        scopes.push(params);
        Operand result = valueOf(visit(last.expression()));
        if (choice != null) {
            String bit = choice.expression() instanceof Splc.ComparisonContext test
                    ? compare(test) : condition(visit(choice.expression()));
            Operand yes = valueOf(visit(choice.block(0).statement(0).returnStatement().expression()));
            result = integer("select i1 " + bit + ", " + yes.typed() + ", " + result.typed());
        }
        scopes.pop();
        return result;
    }
    @Override public Operand visitPower(Splc.PowerContext ctx) {
        Operand base = valueOf(visit(ctx.expression(0)));
        Operand exponent = valueOf(visit(ctx.expression(1)));
        return new Operand(INT, math.power(base.ir(), exponent.ir()), Kind.VALUE);
    }
    @Override public Operand visitUnary(Splc.UnaryContext ctx) {
        Operand operand = valueOf(visit(ctx.expression()));
        return switch (ctx.op.getType()) {
            case Splc.PLUS -> operand;
            case Splc.MINUS -> new Operand(INT, math.binary("sub", "0", operand.ir()), Kind.VALUE);
            case Splc.NOT -> booleanValue(body.assign("icmp eq " + operand.typed() + ", 0"));
            default -> throw new IllegalArgumentException("Unknown unary operator: " + ctx.op.getText());
        };
    }
    @Override public Operand visitArithmetic(Splc.ArithmeticContext ctx) {
        if (early.containsKey(ctx)) return early.get(ctx);
        String operation = ARITH.get(ctx.op.getType());
        Operand left = valueOf(visit(ctx.expression(0)));
        Operand right = valueOf(visit(ctx.expression(1)));
        // 先按顺序求值，保留 read() 等副作用，再简化纯算术。
        return new Operand(INT, math.binary(operation, left.ir(), right.ir()), Kind.VALUE);
    }
    @Override public Operand visitComparison(Splc.ComparisonContext ctx) { return booleanValue(compare(ctx)); }
    // 标量与向量翻译共用一份 LLVM 操作码表。
    static final Map<Integer,String> ARITH = Map.of(Splc.PLUS, "add", Splc.MINUS, "sub", Splc.MUL, "mul",
            Splc.DIV, "sdiv", Splc.MOD, "srem");
    private static final Map<Integer,String> CMP = Map.of(Splc.LT, "slt", Splc.LE, "sle", Splc.GT, "sgt",
            Splc.GE, "sge", Splc.EQ, "eq", Splc.NEQ, "ne");
    static String predicate(Splc.ComparisonContext ctx) { return CMP.get(ctx.op.getType()); }
    private String compare(Splc.ComparisonContext ctx) {
        Operand left = valueOf(visit(ctx.expression(0)));
        Operand right = valueOf(visit(ctx.expression(1)));
        return body.pure("icmp " + predicate(ctx) + " " + left.typed() + ", " + right.ir());
    }
    // 0 <= x && x < n 等价于把 x 当作无符号数，再与 max(n,0) 比一次。
    private String inRange(Splc.LogicalAndContext and) {
        if (!(and.expression(0) instanceof Splc.ComparisonContext lo) || lo.op.getType() != Splc.GE
                || !(lo.expression(0) instanceof Splc.VariableContext v) || !lo.expression(1).getText().equals("0")
                || !(and.expression(1) instanceof Splc.ComparisonContext hi) || hi.op.getType() != Splc.LT
                || !hi.expression(0).getText().equals(v.getText())
                || !(hi.expression(1) instanceof Splc.VariableContext
                     || hi.expression(1) instanceof Splc.IntegerLiteralContext)) return null;
        String x = valueOf(visit(v)).ir();
        String limit = valueOf(visit(hi.expression(1))).ir();
        if (limit.startsWith("%")) {
            String pos = body.pure("icmp sgt i32 " + limit + ", 0");
            limit = body.pure("select i1 " + pos + ", i32 " + limit + ", i32 0");
        } else if (Integer.parseInt(limit) < 0) limit = "0";
        return body.pure("icmp ult i32 " + x + ", " + limit);
    }
    @Override public Operand visitLogicalAnd(Splc.LogicalAndContext ctx) {
        String bit = inRange(ctx);
        if (bit != null) return booleanValue(bit);
        return shortCircuit(ctx.expression(0), ctx.expression(1), true);
    }
    @Override public Operand visitLogicalOr(Splc.LogicalOrContext ctx) {
        return shortCircuit(ctx.expression(0), ctx.expression(1), false);
    }
    // 只有右侧完全由局部整数、常量和比较组成时，才允许直接求值。
    private boolean localTest(Splc.ExpressionContext x) {
        if (x instanceof Splc.IntegerLiteralContext) return true;
        if (x instanceof Splc.VariableContext v) return lookup(v.getText()).kind() == Kind.LOCAL;
        if (x instanceof Splc.ParenthesizedContext p) return localTest(p.expression());
        if (x instanceof Splc.ComparisonContext c) return localTest(c.expression(0)) && localTest(c.expression(1));
        if (x instanceof Splc.LogicalAndContext a) return localTest(a.expression(0)) && localTest(a.expression(1));
        if (x instanceof Splc.LogicalOrContext o) return localTest(o.expression(0)) && localTest(o.expression(1));
        return false;
    }
    private Operand shortCircuit(Splc.ExpressionContext left, Splc.ExpressionContext right,
                                 boolean conjunction) {
        String leftTest = condition(visit(left));
        if (localTest(right)) {
            String rightTest = condition(visit(right));
            return booleanValue(body.assign((conjunction ? "and" : "or") + " i1 " + leftTest + ", " + rightTest));
        }
        String leftBlock = body.currentBlock;
        String rightLabel = body.label("logic.rhs");
        String endLabel = body.label("logic.end");
        body.branch(leftTest, conjunction ? rightLabel : endLabel, conjunction ? endLabel : rightLabel);
        body.startBlock(rightLabel);
        String rightTest = condition(visit(right));
        String rightBlock = body.currentBlock;
        body.jump(endLabel);
        body.startBlock(endLabel);
        String merged = body.assign("phi i1 [ " + !conjunction + ", %" + leftBlock
                                    + " ], [ " + rightTest + ", %" + rightBlock + " ]");
        return booleanValue(merged);
    }
    // if 和 while 只需要跳向正确的分支。左边为假时，&& 不计算右边。
    void branchOn(Splc.ExpressionContext expr, String yes, String no) {
        if (expr instanceof Splc.ParenthesizedContext group) {
            branchOn(group.expression(), yes, no);
        } else if (expr instanceof Splc.LogicalAndContext and) {
            // 后面还要访问数组时，先合并保护条件。独立的两路跳转保留原布局。
            String bit = and.getParent() instanceof Splc.LogicalAndContext ? inRange(and) : null;
            if (bit != null) { body.branch(bit, yes, no); return; }
            String rhs = body.label("and.rhs");
            branchOn(and.expression(0), rhs, no);
            body.startBlock(rhs);
            branchOn(and.expression(1), yes, no);
        } else if (expr instanceof Splc.LogicalOrContext or) {
            String rhs = body.label("or.rhs");
            branchOn(or.expression(0), yes, rhs);
            body.startBlock(rhs);
            branchOn(or.expression(1), yes, no);
        } else if (expr instanceof Splc.ComparisonContext comparison) {
            body.branch(compare(comparison), yes, no);
        } else {
            body.branch(condition(visit(expr)), yes, no);
        }
    }
    private Operand valueOf(Operand operand) { return body.read(operand); }
    private Operand addressOf(Operand operand) {
        if (operand.address()) { return operand; }
        Operand storage = body.allocate(operand.type());
        body.store(valueOf(operand), storage);
        return storage;
    }
    private Operand integer(String instruction) { return new Operand(INT, body.assign(instruction), Kind.VALUE); }
    private String condition(Operand operand) { return body.assign("icmp ne " + valueOf(operand).typed() + ", 0"); }
    private Operand booleanValue(String bit) { return integer("zext i1 " + bit + " to i32"); }
}
