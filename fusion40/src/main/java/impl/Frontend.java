package impl;

import generated.Splc;
import generated.SplcBaseVisitor;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import impl.Ir.Block;
import impl.Ir.Const;
import impl.Ir.Field;
import impl.Ir.Func;
import impl.Ir.Global;
import impl.Ir.Instr;
import impl.Ir.Module;
import impl.Ir.Op;
import impl.Ir.Param;
import impl.Ir.Symbol;
import impl.Ir.Ty;
import impl.Ir.Value;

/**
 * SPL AST to SSA IR. Scalars are first given stack slots; {@link Mem2Reg} later
 * promotes them to SSA values. Keeping the front end simple lets the optimiser
 * own all the machinery that decides how good the generated code is.
 */
final class Frontend extends SplcBaseVisitor<Val> {

    private static final Ty I1 = Ty.I1;
    private static final Ty I32 = Ty.I32;
    private static final Ty PTR = Ty.PTR;

    /** A resolved function signature. */
    static final class Sig {
        final String symbol;
        final Ty ret;
        final List<Ty> params = new ArrayList<>();

        Sig(String symbol, Ty ret) {
            this.symbol = symbol;
            this.ret = ret;
        }
    }

    /** A lexical binding. */
    private record Slot(Ty ty, Value addr) {
    }

    private final Module mod = new Module();
    private final Map<String, Sig> sigs = new LinkedHashMap<>();
    private final Map<String, Global> globals = new LinkedHashMap<>();
    private final Deque<Map<String, Slot>> scopes = new ArrayDeque<>();
    private final List<Instr> frameSlots = new ArrayList<>();

    private Func fn;
    private Block cur;
    private Block entry;
    private int labels;

    /* ------------------------------------------------------------------ */
    /* Driver                                                              */
    /* ------------------------------------------------------------------ */

    Module build(Splc.ProgramContext program) {
        declareRuntime();
        for (Splc.GlobalDefContext def : program.globalDef()) {
            if (def.structDef() != null) {
                declareStruct(def.structDef());
            }
        }
        for (Splc.GlobalDefContext def : program.globalDef()) {
            if (def.globalVarDef() != null) {
                declareGlobal(def.globalVarDef());
            } else if (def.functionDef() != null) {
                declareFunction(def.functionDef());
            }
        }
        for (Splc.GlobalDefContext def : program.globalDef()) {
            if (def.functionDef() != null) {
                generate(def.functionDef());
            }
        }
        return mod;
    }

    private void declareRuntime() {
        external("read", "@read", I32);
        external("write", "@write", I32, I32);
        external("__spl_pow", "@__spl_pow", I32, I32, I32);
    }

    private void external(String name, String symbol, Ty ret, Ty... params) {
        Func f = new Func();
        f.symbol = symbol;
        f.ret = ret;
        f.external = true;
        for (Ty t : params) {
            f.params.add(new Param(t));
        }
        mod.funcs.add(f);
        Sig sig = new Sig(symbol, ret);
        sig.params.addAll(List.of(params));
        sigs.put(name, sig);
    }

    /* ------------------------------------------------------------------ */
    /* Declarations                                                        */
    /* ------------------------------------------------------------------ */

    private Ty typeOf(Splc.TypeContext type) {
        return type.INT() != null ? I32 : Ty.struct(type.Identifier().getText());
    }

    private Ty typeOf(Splc.VariableDeclContext decl) {
        Ty ty = typeOf(decl.type());
        List<Splc.ArrayDimensionContext> dims = decl.arrayDimension();
        for (int i = dims.size() - 1; i >= 0; i--) {
            ty = Ty.array(Integer.parseInt(dims.get(i).Number().getText()), ty);
        }
        return ty;
    }

    private void declareStruct(Splc.StructDefContext ctx) {
        String name = ctx.Identifier().getText();
        List<Field> fields = new ArrayList<>();
        for (Splc.FieldDefContext field : ctx.fieldDef()) {
            Splc.VariableDeclContext decl = field.variableDecl();
            fields.add(new Field(decl.Identifier().getText(), typeOf(decl)));
        }
        mod.structs.put(name, fields);
    }

    private void declareGlobal(Splc.GlobalVarDefContext ctx) {
        Splc.VariableDeclContext decl = ctx.variableDecl();
        String name = decl.Identifier().getText();
        Global g = new Global("@spl.global." + name, typeOf(decl));
        globals.put(name, g);
        mod.globals.add(g);
    }

    private void declareFunction(Splc.FunctionDefContext ctx) {
        String name = ctx.Identifier().getText();
        boolean entryFn = name.equals("main0");
        Sig sig = new Sig(entryFn ? "@main0" : "@spl.fn." + name, typeOf(ctx.type()));
        if (ctx.parameterList() != null) {
            for (Splc.ParameterContext p : ctx.parameterList().parameter()) {
                Ty ty = typeOf(p.variableDecl());
                sig.params.add(ty.kind == Ir.TK.ARRAY ? PTR : ty);
            }
        }
        sigs.put(name, sig);
    }

    /* ------------------------------------------------------------------ */
    /* Function bodies                                                     */
    /* ------------------------------------------------------------------ */

    private void generate(Splc.FunctionDefContext ctx) {
        String name = ctx.Identifier().getText();
        Sig sig = sigs.get(name);
        fn = new Func();
        fn.symbol = sig.symbol;
        fn.ret = sig.ret;
        fn.internal = !name.equals("main0");
        for (Ty t : sig.params) {
            fn.params.add(new Param(t));
        }
        mod.funcs.add(fn);

        entry = fn.newBlock("entry");
        cur = entry;
        scopes.push(new HashMap<>());
        frameSlots.clear();
        labels = 0;

        List<Splc.ParameterContext> declared = ctx.parameterList() == null
                ? List.of() : ctx.parameterList().parameter();
        for (int i = 0; i < declared.size(); i++) {
            Splc.VariableDeclContext decl = declared.get(i).variableDecl();
            Ty ty = typeOf(decl);
            String paramName = decl.Identifier().getText();
            Value arg = fn.params.get(i);
            if (ty.kind == Ir.TK.ARRAY) {
                scopes.peek().put(paramName, new Slot(ty, arg));
            } else {
                Instr slot = alloca(ty);
                store(arg, slot);
                scopes.peek().put(paramName, new Slot(ty, slot));
            }
        }

        statements(ctx.block());
        if (cur.term() == null) {
            emitReturn(fn.ret == I32 ? Const.i32(0) : null);
        }
        scopes.pop();
        entry.ins.addAll(0, frameSlots);
        frameSlots.clear();
        fn = null;
        cur = null;
        entry = null;
    }

    private void emitReturn(Value v) {
        Instr ret = new Instr(Op.RET);
        ret.ty = fn.ret;
        if (v != null) {
            ret.args.add(v);
        }
        emit(ret);
    }

    private void statements(Splc.BlockContext block) {
        for (Splc.StatementContext statement : block.statement()) {
            if (cur.term() != null) {
                return;
            }
            visit(statement);
        }
    }

    /* ------------------------------------------------------------------ */
    /* Statements                                                          */
    /* ------------------------------------------------------------------ */

    @Override
    public Val visitBlock(Splc.BlockContext ctx) {
        scopes.push(new HashMap<>());
        statements(ctx);
        scopes.pop();
        return null;
    }

    @Override
    public Val visitLocalVarDef(Splc.LocalVarDefContext ctx) {
        Splc.VariableDeclContext decl = ctx.variableDecl();
        Ty ty = typeOf(decl);
        Instr slot = alloca(ty);
        scopes.peek().put(decl.Identifier().getText(), new Slot(ty, slot));
        if (ctx.expression() != null) {
            store(coerce(valueOf(expr(ctx.expression())), ty), slot);
        }
        return null;
    }

    @Override
    public Val visitIfStatement(Splc.IfStatementContext ctx) {
        Block thenBlock = newBlock("if.then");
        Block endBlock = newBlock("if.end");
        Block elseBlock = ctx.ELSE() != null ? newBlock("if.else") : endBlock;
        // Scalar-only tests remain available to if-conversion. Branch to
        // guarded array loads so they only execute on the required path.
        if (hasSubscript(ctx.expression())) {
            branchOn(ctx.expression(), thenBlock, elseBlock);
        } else {
            branch(condition(expr(ctx.expression())), thenBlock, elseBlock);
        }

        cur = thenBlock;
        visit(ctx.block(0));
        boolean thenFalls = cur.term() == null;
        if (thenFalls) {
            jump(endBlock);
        }
        if (ctx.ELSE() != null) {
            cur = elseBlock;
            visit(ctx.block(1));
            if (cur.term() == null) {
                jump(endBlock);
            }
        }
        cur = endBlock;
        return null;
    }

    @Override
    public Val visitWhileStatement(Splc.WhileStatementContext ctx) {
        Block condBlock = newBlock("while.cond");
        Block bodyBlock = newBlock("while.body");
        Block endBlock = newBlock("while.end");
        jump(condBlock);

        cur = condBlock;
        branchOn(ctx.expression(), bodyBlock, endBlock);

        cur = bodyBlock;
        visit(ctx.block());
        if (cur.term() == null) {
            jump(condBlock);
        }
        cur = endBlock;
        return null;
    }

    @Override
    public Val visitReturnStatement(Splc.ReturnStatementContext ctx) {
        emitReturn(coerce(valueOf(expr(ctx.expression())), fn.ret));
        return null;
    }

    @Override
    public Val visitExpressionStatement(Splc.ExpressionStatementContext ctx) {
        expr(ctx.expression());
        return null;
    }

    /* ------------------------------------------------------------------ */
    /* Expressions                                                         */
    /* ------------------------------------------------------------------ */

    private Val expr(Splc.ExpressionContext ctx) {
        Val v = visit(ctx);
        if (v == null) {
            throw new IllegalStateException("expression without value: " + ctx.getText());
        }
        return v;
    }

    @Override
    public Val visitIntegerLiteral(Splc.IntegerLiteralContext ctx) {
        return new Val(Const.i32(new BigInteger(ctx.Number().getText()).intValue()), I32, false);
    }

    @Override
    public Val visitParenthesized(Splc.ParenthesizedContext ctx) {
        return expr(ctx.expression());
    }

    @Override
    public Val visitVariable(Splc.VariableContext ctx) {
        String name = ctx.Identifier().getText();
        for (Map<String, Slot> scope : scopes) {
            Slot slot = scope.get(name);
            if (slot != null) {
                return new Val(slot.addr(), slot.ty(), true);
            }
        }
        Global g = globals.get(name);
        if (g == null) {
            throw new IllegalArgumentException("Unknown SPL variable: " + name);
        }
        return new Val(new Symbol(g.symbol), g.ty, true);
    }

    @Override
    public Val visitAssignment(Splc.AssignmentContext ctx) {
        Val target = expr(ctx.expression(0));
        if (!target.addr) {
            throw new IllegalStateException("assignment to a non-lvalue");
        }
        Value value = coerce(valueOf(expr(ctx.expression(1))), target.ty);
        store(value, target.v);
        return new Val(value, target.ty, false);
    }

    @Override
    public Val visitSubscript(Splc.SubscriptContext ctx) {
        Val array = expr(ctx.expression(0));
        if (!array.addr) {
            throw new IllegalStateException("subscript of a non-lvalue");
        }
        Value index = asInt32(valueOf(expr(ctx.expression(1))));
        Ty element = array.ty.elem;
        Instr gep = new Instr(Op.GEP);
        gep.ty = PTR;
        gep.aux = array.ty;
        gep.pred = "inbounds";
        gep.args.add(array.v);
        gep.args.add(Const.i32(0));
        gep.args.add(index);
        emit(gep);
        return new Val(gep, element, true);
    }

    @Override
    public Val visitMember(Splc.MemberContext ctx) {
        Val base = expr(ctx.expression());
        String struct = base.ty.structName();
        int index = mod.indexOf(struct, ctx.Identifier().getText());
        Ty fieldTy = mod.structs.get(struct).get(index).ty;
        if (base.addr) {
            Instr gep = new Instr(Op.GEP);
            gep.ty = PTR;
            gep.aux = base.ty;
            gep.pred = "inbounds";
            gep.args.add(base.v);
            gep.args.add(Const.i32(0));
            gep.args.add(Const.i32(index));
            emit(gep);
            return new Val(gep, fieldTy, true);
        }
        Instr extract = new Instr(Op.EXTRACTVALUE);
        extract.ty = fieldTy;
        extract.pred = Integer.toString(index);
        extract.args.add(base.v);
        emit(extract);
        return new Val(extract, fieldTy, false);
    }

    @Override
    public Val visitFunctionCall(Splc.FunctionCallContext ctx) {
        String name = ctx.Identifier().getText();
        Sig sig = sigs.get(name);
        if (sig == null) {
            throw new IllegalArgumentException("Unknown SPL function: " + name);
        }
        Instr call = new Instr(Op.CALL);
        call.ty = sig.ret;
        call.pred = sig.symbol;
        if (ctx.argumentList() != null) {
            List<Splc.ExpressionContext> args = ctx.argumentList().expression();
            for (int i = 0; i < args.size(); i++) {
                Val argument = expr(args.get(i));
                Ty want = sig.params.get(i);
                if (want == PTR) {
                    call.args.add(argument.addr ? argument.v : addressOf(argument));
                } else if (want.isAggregate() || argument.ty.isAggregate()) {
                    call.args.add(valueOf(argument));
                } else {
                    call.args.add(asInt32(valueOf(argument)));
                }
            }
        }
        emit(call);
        return new Val(call, sig.ret, false);
    }

    @Override
    public Val visitPower(Splc.PowerContext ctx) {
        Value base = asInt32(valueOf(expr(ctx.expression(0))));
        Value exp = asInt32(valueOf(expr(ctx.expression(1))));
        Instr call = new Instr(Op.CALL);
        call.ty = I32;
        call.pred = "@__spl_pow";
        call.args.add(base);
        call.args.add(exp);
        emit(call);
        return new Val(call, I32, false);
    }

    @Override
    public Val visitUnary(Splc.UnaryContext ctx) {
        Val operand = expr(ctx.expression());
        Value value = valueOf(operand);
        switch (ctx.op.getType()) {
            case Splc.PLUS:
                return new Val(value, value.ty, false);
            case Splc.MINUS:
                return new Val(binary(Op.SUB, Const.i32(0), asInt32(value)), I32, false);
            case Splc.NOT:
                return new Val(value.ty == I1
                        ? icmp("eq", value, Const.bool(false))
                        : icmp("eq", value, Const.i32(0)), I1, false);
            default:
                throw new IllegalArgumentException("unknown unary " + ctx.op.getText());
        }
    }

    @Override
    public Val visitArithmetic(Splc.ArithmeticContext ctx) {
        Op op = switch (ctx.op.getType()) {
            case Splc.PLUS -> Op.ADD;
            case Splc.MINUS -> Op.SUB;
            case Splc.MUL -> Op.MUL;
            case Splc.DIV -> Op.SDIV;
            case Splc.MOD -> Op.SREM;
            default -> throw new IllegalArgumentException("bad operator " + ctx.op.getText());
        };
        Value left = asInt32(valueOf(expr(ctx.expression(0))));
        Value right = asInt32(valueOf(expr(ctx.expression(1))));
        return new Val(binary(op, left, right), I32, false);
    }

    @Override
    public Val visitComparison(Splc.ComparisonContext ctx) {
        String pred = switch (ctx.op.getType()) {
            case Splc.LT -> "slt";
            case Splc.LE -> "sle";
            case Splc.GT -> "sgt";
            case Splc.GE -> "sge";
            case Splc.EQ -> "eq";
            case Splc.NEQ -> "ne";
            default -> throw new IllegalArgumentException("bad comparison " + ctx.op.getText());
        };
        Value left = asInt32(valueOf(expr(ctx.expression(0))));
        Value right = asInt32(valueOf(expr(ctx.expression(1))));
        return new Val(icmp(pred, left, right), I1, false);
    }

    @Override
    public Val visitLogicalAnd(Splc.LogicalAndContext ctx) {
        return logic(ctx.expression(0), ctx.expression(1), true);
    }

    @Override
    public Val visitLogicalOr(Splc.LogicalOrContext ctx) {
        return logic(ctx.expression(0), ctx.expression(1), false);
    }

    private boolean hasSubscript(Splc.ExpressionContext test) {
        if (test instanceof Splc.SubscriptContext) {
            return true;
        }
        for (int i = 0; i < test.getChildCount(); i++) {
            if (test.getChild(i) instanceof Splc.ExpressionContext child && hasSubscript(child)) {
                return true;
            }
        }
        return false;
    }

    /** A condition can jump directly to its destinations without materialising a boolean. */
    private void branchOn(Splc.ExpressionContext test, Block yes, Block no) {
        if (test instanceof Splc.ParenthesizedContext group) {
            branchOn(group.expression(), yes, no);
        } else if (test instanceof Splc.LogicalAndContext and) {
            if (branchOnRange(and, yes, no)) {
                return;
            }
            Block rhs = newBlock("and.rhs");
            branchOn(and.expression(0), rhs, no);
            cur = rhs;
            branchOn(and.expression(1), yes, no);
        } else if (test instanceof Splc.LogicalOrContext or) {
            Block rhs = newBlock("or.rhs");
            branchOn(or.expression(0), yes, rhs);
            cur = rhs;
            branchOn(or.expression(1), yes, no);
        } else {
            branch(condition(expr(test)), yes, no);
        }
    }

    /** A nonnegative upper bound lets one unsigned comparison reject negative indices. */
    private boolean branchOnRange(Splc.LogicalAndContext and, Block yes, Block no) {
        if (!(and.expression(0) instanceof Splc.ComparisonContext lower)
                || !(and.expression(1) instanceof Splc.ComparisonContext upper)
                || lower.op.getType() != Splc.GE || upper.op.getType() != Splc.LT
                || !(lower.expression(0) instanceof Splc.VariableContext index)
                || !(lower.expression(1) instanceof Splc.IntegerLiteralContext zero)
                || !zero.getText().equals("0") || !index.getText().equals(upper.expression(0).getText())
                || !(upper.expression(1) instanceof Splc.VariableContext
                    || upper.expression(1) instanceof Splc.IntegerLiteralContext)) {
            return false;
        }
        Value x = asInt32(valueOf(expr(index)));
        Value limit = asInt32(valueOf(expr(upper.expression(1))));
        Value positive = icmp("sgt", limit, Const.i32(0));
        Value bound = emit(Instr.of(Op.SELECT, I32, positive, limit, Const.i32(0)));
        branch(icmp("ult", x, bound), yes, no);
        return true;
    }

    /** Short-circuit {@code &&} / {@code ||} producing an {@code i1} phi. */
    private Val logic(Splc.ExpressionContext left, Splc.ExpressionContext right, boolean and) {
        Value leftValue = condition(expr(left));
        Block leftBlock = cur;
        Block rhsBlock = newBlock("logic.rhs");
        Block endBlock = newBlock("logic.end");
        if (and) {
            branch(leftValue, rhsBlock, endBlock);
        } else {
            branch(leftValue, endBlock, rhsBlock);
        }
        cur = rhsBlock;
        Value rightValue = condition(expr(right));
        Block rightBlock = cur;
        jump(endBlock);

        cur = endBlock;
        Instr phi = new Instr(Op.PHI);
        phi.ty = I1;
        phi.args.add(Const.bool(!and));
        phi.blocks.add(leftBlock);
        phi.args.add(rightValue);
        phi.blocks.add(rightBlock);
        emit(phi);
        return new Val(phi, I1, false);
    }

    /* ------------------------------------------------------------------ */
    /* Helpers                                                             */
    /* ------------------------------------------------------------------ */

    private Block newBlock(String base) {
        return fn.newBlock(base + "." + (labels++));
    }

    private Instr emit(Instr i) {
        cur.add(i);
        return i;
    }

    private Instr alloca(Ty ty) {
        Instr i = new Instr(Op.ALLOCA);
        i.ty = PTR;
        i.aux = ty;
        i.bb = entry;
        frameSlots.add(i);
        return i;
    }

    private Value valueOf(Val v) {
        if (!v.addr) {
            return v.v;
        }
        Instr load = new Instr(Op.LOAD);
        load.ty = v.ty;
        load.aux = v.ty;
        load.args.add(v.v);
        emit(load);
        return load;
    }

    private Value addressOf(Val v) {
        if (v.addr) {
            return v.v;
        }
        Instr slot = alloca(v.ty);
        store(v.v, slot);
        return slot;
    }

    private void store(Value value, Value address) {
        Instr store = new Instr(Op.STORE);
        store.args.add(value);
        store.args.add(address);
        emit(store);
    }

    private Value binary(Op op, Value a, Value b) {
        Instr i = Instr.of(op, a.ty, a, b);
        emit(i);
        return i;
    }

    private Value icmp(String pred, Value a, Value b) {
        Instr i = Instr.of(Op.ICMP, I1, a, b);
        i.pred = pred;
        emit(i);
        return i;
    }

    /** Widens an {@code i1} to {@code i32} when SPL arithmetic needs an int. */
    private Value asInt32(Value v) {
        if (v.ty == I1) {
            Instr z = Instr.of(Op.ZEXT, I32, v);
            emit(z);
            return z;
        }
        return v;
    }

    /** Adapts a value to the type of its destination slot. */
    private Value coerce(Value v, Ty want) {
        if (want == I32 && v.ty == I1) {
            return asInt32(v);
        }
        if (want == I1 && v.ty == I32) {
            return icmp("ne", v, Const.i32(0));
        }
        return v;
    }

    private Value condition(Val v) {
        Value value = valueOf(v);
        if (value.ty == I1) {
            return value;
        }
        return icmp("ne", value, Const.i32(0));
    }

    private void jump(Block target) {
        Instr br = new Instr(Op.BR);
        br.blocks.add(target);
        emit(br);
    }

    private void branch(Value test, Block yes, Block no) {
        Instr br = new Instr(Op.CBR);
        br.args.add(test);
        br.blocks.add(yes);
        br.blocks.add(no);
        emit(br);
    }
}
