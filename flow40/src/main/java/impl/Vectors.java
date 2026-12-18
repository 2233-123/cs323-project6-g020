package impl;

import generated.Splc;
import java.math.BigInteger;
import java.util.*;
import static impl.Types.*;
import static impl.VectorIR.INDEX;

/** 选择一次处理 8 或 32 项的 SIMD 循环。只处理能证明互不干扰的迭代。 */
final class Vectors {
    private final Translation gen;
    private final Loops.Counter counter;
    private final VectorIR ir;
    private final Map<String, String> locals = new HashMap<>();
    private final Map<Access, String> loaded = new HashMap<>();
    private final Set<Operand> inputs = new HashSet<>();
    private final Set<Operand> outputs = new HashSet<>();
    private final Set<Operand> strided = new HashSet<>();
    private final Set<Operand> shifted = new HashSet<>();
    private final List<Access> reads = new ArrayList<>();
    private final Set<String> fixedColumns = new HashSet<>();
    private final Set<String> uniformReads = new HashSet<>();
    private String temporary, innerIndex;
    private Operand reduction;
    private String extreme;
    private int groupSize;
    private boolean followsWide;
    private int modulus;
    private String signedTerms;
    private String validRemainders, delayedStore;
    private Map<String, String> parameters;
    private boolean conditional;
    private record Access(Operand array, String pointer, String offset, int sign) {}
    private Vectors(Translation gen, Loops.Counter counter) { this(gen, counter, 8); }
    private Vectors(Translation gen, Loops.Counter counter, int width) {
        this.gen = gen;
        this.counter = counter;
        this.ir = new VectorIR(gen.body, width);
        groupSize = width;
    }
    // 外层逐列写结果，内层只做一次累加。让八列共用一个内层循环，
    // 每列的累加顺序完全保留。输入和输出必须能证明是不同数组。
    static boolean tryColumns(Translation gen, Splc.BlockContext block, Loops.Counter column) {
        if (column.step() != 1 || block.statement().size() != 5) { return false; }
        try {
            Vectors inner = new Vectors(gen, column);
            Vectors finish = new Vectors(gen, column);
            var sum = block.statement(0).localVarDef();
            require(sum != null && sum.expression() != null && sum.expression().getText().equals("0"));
            String name = sum.variableDecl().Identifier().getText();
            require(gen.lookup(name) == null);
            var loop = block.statement(2).whileStatement();
            require(loop != null && loop.block().statement().size() == 2
                    && loop.expression() instanceof Splc.ComparisonContext);
            var test = (Splc.ComparisonContext) loop.expression();
            require(test.op.getType() == Splc.LT && test.expression(0) instanceof Splc.VariableContext);
            String k = test.expression(0).getText();
            require(!k.equals(name) && !k.equals(column.name()));
            Operand existing = gen.lookup(k);
            var declaration = block.statement(1).localVarDef();
            if (declaration != null) {
                require(existing == null && declaration.variableDecl().Identifier().getText().equals(k)
                        && declaration.expression() != null && declaration.expression().getText().equals("0"));
            } else {
                var init = assignment(block.statement(1));
                require(existing != null && existing.kind() == Kind.LOCAL
                        && init.expression(0).getText().equals(k) && init.expression(1).getText().equals("0"));
            }
            require(Loops.increment(loop.block(), k) == 1);
            inner.innerIndex = k;
            finish.innerIndex = k;
            String limit = inner.uniform(test.expression(1));
            var update = assignment(loop.block().statement(0));
            require(update.expression(0).getText().equals(name)
                    && update.expression(1) instanceof Splc.ArithmeticContext);
            var add = (Splc.ArithmeticContext) update.expression(1);
            require(add.op.getType() == Splc.PLUS && add.expression(0).getText().equals(name));
            String term = inner.value(add.expression(1));
            inner.ir.store(inner.ir.binary("add", inner.ir.load("$sum"), term), "$sum");
            finish.locals.put(name, finish.ir.load("$sum"));
            finish.assign(assignment(block.statement(3)), null, null);
            require(finish.outputs.size() == 1 && finish.reads.isEmpty());
            Operand output = finish.outputs.iterator().next();
            require(!output.ir().startsWith("%arg") && !inner.inputs.contains(output));
            require(inner.inputs.stream().noneMatch(input -> input.ir().startsWith("%arg")));
            inner.emitColumns(finish, existing, limit);
            return true;
        } catch (ScalarOnly unsupported) {
            return false;
        }
    }
    private static Splc.AssignmentContext assignment(Splc.StatementContext statement) {
        var expr = statement.expressionStatement();
        require(expr != null && expr.expression() instanceof Splc.AssignmentContext);
        return (Splc.AssignmentContext) expr.expression();
    }
    private void emitColumns(Vectors finish, Operand existing, String limit) {
        FunctionBody body = gen.body;
        Operand j = counter.variable();
        Operand sums = body.allocate(new ArrayType(ir.width, INT));
        ir.emitSetup();
        finish.ir.emitSetup();
        Loops.batch(body, counter, List.of(j), ir.width, null, end -> {
            String first = body.read(j).ir();
            body.emit("store " + ir.vector + " zeroinitializer, ptr " + sums.ir() + ", align 4");
            Operand k = existing == null ? body.declare(INT, innerIndex) : existing;
            body.store(new Operand(INT, "0", Kind.VALUE), k);
            var rows = new Loops.Counter(innerIndex, k, limit, 1, false);
            Loops.batch(body, rows, List.of(k), 1, null, done -> {
                String row = body.read(k).ir();
                ir.emitKernel(first, sums, row);
                String next = body.assign("add i32 " + row + ", 1");
                body.store(new Operand(INT, next, Kind.VALUE), k);
            });
            finish.ir.emitKernel(first, sums, body.read(k).ir());
            if (existing == null) { body.leaveScope(Map.of(innerIndex, k)); }
            String next = body.assign("add i32 " + first + ", " + ir.width);
            body.store(new Operand(INT, next, Kind.VALUE), j);
        });
    }
    // 检查失败属于正常分支，调用方继续生成标量循环。
    private static final class ScalarOnly extends RuntimeException {}
    private static void require(boolean supported) {
        if (!supported) { throw new ScalarOnly(); }
    }
    static boolean tryLoop(Translation gen, Splc.BlockContext block, Loops.Counter counter) {
        // 先发出大组，再用 8 项和标量处理余下的数据。两个循环共用当前位置。
        boolean wide = tryWidth(gen, block, counter, 32, false);
        boolean tail = tryWidth(gen, block, counter, 8, wide);
        return wide || tail;
    }
    // 先检查较宽的组。依赖距离、数组大小或访问形状不合适时重新检查八路方案。
    private static boolean tryWidth(Translation gen, Splc.BlockContext block, Loops.Counter counter,
                                    int width, boolean tail) {
        Vectors plan = new Vectors(gen, counter, width);
        plan.followsWide = tail;
        String guard;
        try {
            // 最后一条是计数器更新，由整组步长替代。
            if (!plan.reductionLoop(block)) {
                require(counter.step() != 2);
                for (int i = 0; i < block.statement().size() - 1; i++) {
                    plan.statement(block.statement(i));
                }
                require(!plan.outputs.isEmpty());
            }
            guard = plan.checkDependencies();
            if (plan.validRemainders != null) require(plan.delayedStore != null
                    && plan.fixedColumns.isEmpty() && plan.temporary == null);
            if (width > 8) {
                // 从头扫、反向扫或成对扫且数组较长时才尝试扩组。只看形状，不猜实际循环次数。
                require(counter.step() != 1 || gen.body.read(counter.variable()).ir().equals("0"));
                for (Operand a : plan.inputs) {
                    require(a.type() instanceof ArrayType t && t.element() == INT && t.length() >= 1024);
                }
                require(!plan.inputs.isEmpty() && plan.inputs.size() <= 3);
            }
        } catch (ScalarOnly unsupported) {
            return false;
        }
        // 一两组就算完的短数组，建立并合并部分和的代价偏高，改走顺序展开。
        if (width == 8 && plan.reduction != null && !plan.inputs.isEmpty()
                && plan.inputs.stream().allMatch(x -> x.type() instanceof ArrayType t && t.element() == INT && t.length() <= 32))
            return false;
        // 正向大组规约必须从零起步。上界不到 512 时跳过大组小计的初始化与合并。
        if (width == 32 && counter.step() > 0 && plan.reduction != null) {
            FunctionBody b = gen.body;
            String bulk = b.label("large");
            String next = b.label("residual");
            b.branch(b.pure("icmp sge i32 " + counter.bound() + ", 512"), bulk, next);
            b.startBlock(bulk);
            plan.emit(guard, block);
            b.jump(next);
            b.startBlock(next);
        } else plan.emit(guard, block);
        return true;
    }
    private void emit(String guard, Splc.BlockContext block) {
        FunctionBody body = gen.body;
        Operand index = counter.variable();
        if (signedTerms != null) {
            emitSignedSum(body, index);
            return;
        }
        // 求和的小计从零开始。求最值时，各路都从原来的最值开始。
        String seed = extreme == null ? "zeroinitializer" : ir.broadcast(body.read(reduction).ir());
        ir.emitSetup();
        String start = body.read(index).ir();
        String lanesType = modulus == 0 ? ir.vector : ir.wideType;
        int words = modulus == 0 ? ir.width : ir.width * 2;
        Operand buffer = reduction == null ? null : body.allocate(new ArrayType(words, INT));
        if (buffer != null) {
            body.emit("store " + lanesType + " " + seed + ", ptr " + buffer.ir() + ", align 4");
        }
        // 步长 2 需要多读一个位置。留出一次标量迭代，避免最后一次读取越界。
        int required = strided.isEmpty() ? groupSize : ir.width + 1;
        Loops.batch(body, counter, List.of(index), required, guard, end -> {
            String i = body.read(index).ir();
            // 反向迭代从本组最低地址开始加载，寄存器内仍按地址升序排列。
            String first = counter.step() > 0 ? i : body.pure("sub i32 " + i + ", " + (ir.width - 1));
            // 例如 a[i][j] 的计算读 a[i][k]。若 k 在当前组内，
            // 先按原程序走一步，以免用旧的 a[i][k] 算完整组。
            String join = null;
            if (!fixedColumns.isEmpty()) {
                String scalar = body.label("overlap");
                String vector = body.label("parallel");
                join = body.label("continue");
                body.branch(overlaps(first), scalar, vector);
                body.startBlock(scalar);
                gen.visit(block);
                body.jump(join);
                body.startBlock(vector);
            }
            ir.emitKernel(first, buffer, null);
            // 所有通道都可用一次加减求余，才执行这一组唯一的写入。越界时原地回退。
            if (validRemainders != null) {
                String store = body.label("reduced");
                body.branch(validRemainders, store, end);
                body.startBlock(store);
                body.emit(delayedStore);
            }
            // 外层声明的临时变量可能在循环后被读取。保留最后执行的那一轮。
            if (temporary != null) {
                int lane = counter.step() == 1 ? ir.width - 1 : 0;
                String last = body.assign("extractelement " + ir.vector + " " + locals.get(temporary) + ", i32 " + lane);
                body.store(new Operand(INT, last, Kind.VALUE), gen.lookup(temporary));
            }
            String next = body.assign("add i32 " + i + ", " + (counter.step() * groupSize));
            body.store(new Operand(INT, next, Kind.VALUE), index);
            if (join != null) {
                body.jump(join);
                body.startBlock(join);
            }
        });
        if (buffer != null) {
            String sum = body.read(reduction).ir();
            String lanes = body.assign("load " + lanesType + ", ptr " + buffer.ir() + ", align 4");
            if (modulus != 0) {
                finishModularSum(body, start, sum, lanes);
                return;
            }
            for (int i = 0; i < ir.width; i++) {
                String part = body.assign("extractelement " + ir.vector + " " + lanes + ", i32 " + i);
                if (extreme == null) {
                    sum = body.assign("add i32 " + sum + ", " + part);
                } else {
                    String better = body.assign("icmp " + extreme + " i32 " + part + ", " + sum);
                    sum = body.assign("select i1 " + better + ", i32 " + part + ", i32 " + sum);
                }
            }
            body.store(new Operand(INT, sum, Kind.VALUE), reduction);
        }
    }
    private String overlaps(String first) {
        String result = "false";
        for (String column : fixedColumns) {
            String delta = gen.body.pure("sub i32 " + column + ", " + first);
            String inside = gen.body.pure("icmp ult i32 " + delta + ", " + ir.width);
            result = gen.body.pure("or i1 " + result + ", " + inside);
        }
        return result;
    }
    // 先找出累加量及另一项，只在表达式通过无副作用检查后才并行计算。
    private boolean reductionLoop(Splc.BlockContext block) {
        int last = block.statement().size() - 2;
        if (last < 0) return false;
        var end = block.statement(last);
        var branch = end.ifStatement();
        if (branch != null && extremeLoop(branch, block, last)) return true;
        var stmt = end.expressionStatement();
        var expr = branch != null ? Translation.singleAssignment(branch.block(0))
                : stmt == null ? null : stmt.expression();
        if (!(expr instanceof Splc.AssignmentContext update)
                || !(update.expression(0) instanceof Splc.VariableContext dest)) return false;
        var rhs = update.expression(1);
        boolean modular = rhs instanceof Splc.ArithmeticContext a && a.op.getType() == Splc.MOD;
        if (modular) rhs = ((Splc.ArithmeticContext) rhs).expression(0);
        while (rhs instanceof Splc.ParenthesizedContext p) rhs = p.expression();
        if (!(rhs instanceof Splc.ArithmeticContext add) || add.op.getType() != Splc.PLUS) return false;
        int side = dest.getText().equals(add.expression(0).getText()) ? 0 : 1;
        if (!dest.getText().equals(add.expression(side).getText())) return false;
        var term = add.expression(1 - side);
        reduction = gen.lookup(dest.getText());
        if (reduction == null) return false;
        require(reduction.kind() == Kind.LOCAL);
        if (branch != null) {
            require(modular && branch.ELSE() == null && branch.expression() instanceof Splc.ComparisonContext);
            var test = (Splc.ComparisonContext) branch.expression();
            int op = test.op.getType(), positive = Loops.reversed(op) ? 0 : 1;
            // 对整数，v>0、0<v、v>=1 和 1<=v 具有相同的真值。
            require(op != Splc.EQ && op != Splc.NEQ && test.expression(positive).getText().equals(term.getText())
                    && test.expression(1 - positive).getText().equals(Loops.inclusive(op) ? "1" : "0"));
        }
        // 复制并求和时只接受同一个读取，输入输出必须可分离。形参仍走运行时别名检查。
        if (!modular && last == 1 && block.statement(0).expressionStatement() != null
                && block.statement(0).expressionStatement().expression() instanceof Splc.AssignmentContext copy
                && copy.expression(0) instanceof Splc.SubscriptContext && term instanceof Splc.SubscriptContext
                && term.getText().equals(copy.expression(1).getText())) {
            require(counter.step() == 1);
            statement(block.statement(0));
            require(outputs.size() == 1 && reads.size() == 1 && !outputs.contains(reads.get(0).array()));
        } else {
            readLocals(block, last);
        }
        String x = value(term);
        if (!modular) {
            require(!inputs.isEmpty());
            ir.store(ir.binary("add", ir.load("$sum"), x), "$sum");
            return true;
        }
        var divisor = ((Splc.ArithmeticContext) update.expression(1)).expression(1);
        require(divisor instanceof Splc.IntegerLiteralContext);
        modulus = Integer.parseInt(uniform(divisor));
        require(modulus > 0);
        if (branch == null) {
            // m <= 2^30 时，(m-1) + m 仍在 i32 范围内。
            require(!inputs.isEmpty() && counter.step() == 1 && strided.isEmpty() && modulus <= (1 << 30));
            signedTerms = x;
            return true;
        }
        String positive = ir.binary("icmp sgt", x, "zeroinitializer");
        String selected = ir.select(positive, x, "zeroinitializer");
        String wide = ir.op("zext " + ir.vector + " " + selected + " to " + ir.wideType);
        String partial = ir.op("load " + ir.wideType + ", ptr $sum, align 4");
        ir.storeWide(ir.op("add " + ir.wideType + " " + partial + ", " + wide));
        return true;
    }
    // 正负混合时必须按顺序取余。若 |s| < m 且 |x| <= m，一次加减就够了。
    private void emitSignedSum(FunctionBody body, Operand index) {
        int m = modulus;
        String start = body.read(reduction).ir();
        // 把 [-m+1, m-1] 平移到 [0, 2m-2]，无符号比较一次就能检查两侧边界。
        String biased = body.assign("add i32 " + start + ", " + (m - 1));
        String valid = body.assign("icmp ult i32 " + biased + ", " + (2 * m - 1));
        body.store(new Operand(INT, biased, Kind.VALUE), reduction);
        String shiftedTerms = ir.binary("add", signedTerms, ir.constant(m));
        String ok = ir.binary("icmp ule", shiftedTerms, ir.constant(2 * m));
        // 跨过上界只能是正项，跨过下界只能是负项。提前并行算好越界时的增量。
        String negative = ir.binary("icmp slt", signedTerms, "zeroinitializer");
        String adjust = ir.select(negative, ir.constant(m), ir.constant(-m));
        String corrected = ir.binary("add", signedTerms, adjust);
        ir.emitSetup();
        Loops.batch(body, counter, List.of(index, reduction), ir.width, valid, end -> {
            String i = body.read(index).ir();
            ir.emitKernel(i, null, null);
            String bits = body.assign("bitcast " + ir.maskType + " " + ok + " to i" + ir.width);
            String fast = body.label("small");
            body.branch(body.assign("icmp eq i" + ir.width + " " + bits + ", -1"), fast, end);
            body.startBlock(fast);
            String s = body.read(reduction).ir();
            for (int j = 0; j < ir.width; j++) {
                String x = body.assign("extractelement " + ir.vector + " " + signedTerms + ", i32 " + j);
                String y = body.assign("extractelement " + ir.vector + " " + corrected + ", i32 " + j);
                String sum = body.assign("add i32 " + s + ", " + x);
                String fixed = body.assign("add i32 " + s + ", " + y);
                String inside = body.assign("icmp ult i32 " + sum + ", " + (2 * m - 1));
                s = body.assign("select i1 " + inside + ", i32 " + sum + ", i32 " + fixed);
            }
            body.store(new Operand(INT, s, Kind.VALUE), reduction);
            String next = body.assign("add i32 " + i + ", " + ir.width);
            body.store(new Operand(INT, next, Kind.VALUE), index);
        });
        // 尾部不足一组，或有一项超出范围，都从未处理的第一项恢复原来的标量算法。
        String result = body.assign("sub i32 " + body.read(reduction).ir() + ", " + (m - 1));
        body.store(new Operand(INT, result, Kind.VALUE), reduction);
    }
    // 初值已归约、未取模总和不超过 INT_MAX，才能证明原循环每一步也不会溢出。
    // 如果证明失败，同时恢复计数器和原值，后面的标量循环会重算全部元素。
    private void finishModularSum(FunctionBody body, String start, String old, String lanes) {
        String total = body.assign("sext i32 " + old + " to i64");
        for (int i = 0; i < ir.width; i++) {
            String part = body.assign("extractelement " + ir.wideType + " " + lanes + ", i32 " + i);
            total = body.assign("add i64 " + total + ", " + part);
        }
        String reduced = body.assign("icmp ult i32 " + old + ", " + modulus);
        String fits = body.assign("icmp ule i64 " + total + ", 2147483647");
        String safe = body.assign("and i1 " + reduced + ", " + fits);
        String rem = body.assign("srem i64 " + total + ", " + modulus);
        String result = body.assign("trunc i64 " + rem + " to i32");
        Operand index = counter.variable();
        String next = body.assign("select i1 " + safe + ", " + body.read(index).typed() + ", i32 " + start);
        String sum = body.assign("select i1 " + safe + ", i32 " + result + ", i32 " + old);
        body.store(new Operand(INT, next, Kind.VALUE), index);
        body.store(new Operand(INT, sum, Kind.VALUE), reduction);
    }
    // if (x > best) best = x 的各个分组分别保留一个最大值，最小值同理。
    private boolean extremeLoop(Splc.IfStatementContext branch, Splc.BlockContext block, int last) {
        var update = Translation.singleAssignment(branch.block(0));
        if (branch.ELSE() != null || update == null
                || !(branch.expression() instanceof Splc.ComparisonContext cmp)
                || !(cmp.expression(1) instanceof Splc.VariableContext dest)
                || !update.expression(0).getText().equals(dest.getText())
                || !update.expression(1).getText().equals(cmp.expression(0).getText())) {
            return false;
        }
        extreme = Translation.predicate(cmp);
        require(extreme.equals("sgt") || extreme.equals("slt"));
        reduction = gen.lookup(dest.getText());
        require(reduction != null && reduction.kind() == Kind.LOCAL);
        // 允许先计算局部候选值，再与迄今的最值比较。
        readLocals(block, last);
        String candidate = value(cmp.expression(0));
        if (last == 0 && counter.step() == 1 && cmp.expression(0) instanceof Splc.SubscriptContext sub
                && sub.expression(1).getText().equals(counter.name()) && reads.size() == 1) {
            // 从零开始的简单最值扫描合并四组。小组接手尾部时仍沿用这条规则。
            groupSize = followsWide || gen.body.read(counter.variable()).ir().equals("0") ? 4 * ir.width : ir.width;
            for (int lane = ir.width; lane < groupSize; lane += ir.width) {
                String ptr = ir.op("getelementptr i32, ptr " + reads.get(0).pointer() + ", i32 " + lane);
                String x = ir.load(ptr);
                candidate = ir.select(ir.binary("icmp " + extreme, candidate, x), candidate, x);
            }
        }
        String old = ir.load("$sum");
        String mask = ir.binary("icmp " + extreme, candidate, old);
        ir.store(ir.select(mask, candidate, old), "$sum");
        return true;
    }
    private void readLocals(Splc.BlockContext block, int last) {
        for (int i = 0; i < last; i++) statement(block.statement(i));
        require(outputs.isEmpty());
    }
    private String checkDependencies() {
        String guard = null;
        // 不同形参也可能指向同一数组。只有两块区间确实不相交时才并行。
        for (Operand dest : outputs) {
            require(!strided.contains(dest));
            for (Operand other : inputs) {
                if (!dest.equals(other) && (dest.ir().startsWith("%arg") || other.ir().startsWith("%arg"))) {
                    String left = endsBefore(dest, other);
                    String right = endsBefore(other, dest);
                    String separate = ir.before("or i1 " + left + ", " + right);
                    guard = and(guard, separate);
                }
            }
        }
        for (Access read : reads) {
            if (!outputs.contains(read.array())) { continue; }
            require(!shifted.contains(read.array()));
            if (read.sign() == 0) {
                fixedColumns.add(read.offset());
                continue;
            }
            // 向前写 a[i] 时能先读 a[i+1]，却不能提前读 a[i-1]。
            // 向后遍历则相反。较远的偏移如果至少相隔一整组也安全。
            int direction = counter.step() * read.sign();
            if (!read.offset().startsWith("%")) {
                long distance = (long) direction * Integer.parseInt(read.offset());
                require(distance >= 0 || distance <= -ir.width);
            } else {
                String comparison = direction == 1 ? "sge" : "sle";
                String ok = ir.before("icmp " + comparison + " i32 " + read.offset() + ", 0");
                // 读取已更新的数据时，间距至少一整组才安全。
                String far = ir.before("icmp " + (direction == 1 ? "sle" : "sge") + " i32 "
                        + read.offset() + ", " + (-direction * ir.width));
                guard = and(guard, ir.before("or i1 " + ok + ", " + far));
            }
        }
        return guard;
    }
    private String and(String previous, String condition) {
        return previous == null ? condition : ir.before("and i1 " + previous + ", " + condition);
    }
    private String endsBefore(Operand a, Operand b) {
        String end = ir.before("getelementptr " + a.type().ir() + ", ptr " + a.ir() + ", i32 1");
        return ir.before("icmp ule ptr " + end + ", " + b.ir());
    }
    private void statement(Splc.StatementContext s) {
        if (s.localVarDef() != null) {
            var d = s.localVarDef();
            String name = d.variableDecl().Identifier().getText();
            require(d.expression() != null && d.variableDecl().type().INT() != null
                    && d.variableDecl().arrayDimension().isEmpty() && gen.lookup(name) == null);
            locals.put(name, value(d.expression()));
        } else if (s.ifStatement() != null) {
            var branch = s.ifStatement();
            var yes = Translation.singleAssignment(branch.block(0));
            require(yes != null);
            String mask = condition(branch.expression());
            conditional = true;
            var no = branch.ELSE() == null ? null : Translation.singleAssignment(branch.block(1));
            // 两条路径都写同一位置，先选值，再统一写一次。
            require(branch.ELSE() == null || no != null
                    && yes.expression(0).getText().equals(no.expression(0).getText()));
            assign(yes, mask, no);
            conditional = false;
        } else {
            require(s.expressionStatement() != null
                    && s.expressionStatement().expression() instanceof Splc.AssignmentContext);
            assign((Splc.AssignmentContext) s.expressionStatement().expression(), null, null);
        }
    }
    private void assign(Splc.AssignmentContext assignment, String mask, Splc.AssignmentContext other) {
        var dest = assignment.expression(0);
        String result = value(assignment.expression(1));
        if (other != null) {
            result = ir.select(mask, result, value(other.expression(1)));
            mask = null;
        }
        if (dest instanceof Splc.VariableContext v) {
            String name = v.getText();
            // 先写后读的局部整数没有跨轮依赖。若先读了旧值，退回标量。
            if (!locals.containsKey(name)) {
                require(mask == null && temporary == null && reduction == null
                        && !uniformReads.contains(name) && !counter.name().equals(name)
                        && gen.lookup(name) != null && gen.lookup(name).kind() == Kind.LOCAL);
                temporary = name;
            }
            String old = locals.get(name);
            locals.put(name, mask == null ? result : ir.select(mask, result, old));
            return;
        }
        Access a = address(dest);
        require(a.sign() != 0 && a.offset().equals("0"));
        if (mask != null) {
            String old = loaded.get(a);
            require(old != null);
            result = ir.select(mask, result, old);
        }
        require(!shifted.contains(a.array()) || !outputs.contains(a.array()));
        outputs.add(a.array());
        // 有范围检查的循环最多允许一次数组写入，先记下指令，验证整组后再执行。
        if (validRemainders == null) ir.store(result, a.pointer());
        else {
            require(delayedStore == null);
            delayedStore = "store " + ir.vector + " " + result + ", ptr " + a.pointer() + ", align 4";
        }
        loaded.keySet().removeIf(read -> read.array().equals(a.array()));
        loaded.put(a, result);
    }
    // 只接受常量、循环不变的局部整数，或它们的加减乘组合。
    private String uniform(Splc.ExpressionContext x) {
        if (x instanceof Splc.ParenthesizedContext p) { return uniform(p.expression()); }
        if (x instanceof Splc.IntegerLiteralContext) {
            return Integer.toString(new BigInteger(x.getText()).intValue());
        }
        if (x instanceof Splc.VariableContext v) {
            String name = v.getText();
            require(!name.equals(counter.name()) && !name.equals(innerIndex) && !locals.containsKey(name));
            Operand var = gen.lookup(name);
            require(var != null && var.kind() == Kind.LOCAL && !var.equals(reduction));
            uniformReads.add(name);
            return gen.body.read(var).ir();
        }
        if (x instanceof Splc.ArithmeticContext a) {
            String operation = switch (a.op.getType()) {
                case Splc.PLUS -> "add";
                case Splc.MINUS -> "sub";
                case Splc.MUL -> "mul";
                default -> throw new ScalarOnly();
            };
            return ir.before(operation + " i32 " + uniform(a.expression(0)) + ", " + uniform(a.expression(1)));
        }
        throw new ScalarOnly();
    }
    // a[i]、a[i+1]、a[row][i] 和拆分后的结构体字段共用同一条寻址规则。
    private Access address(Splc.ExpressionContext x) {
        Operand array;
        Splc.SubscriptContext sub;
        if (x instanceof Splc.MemberContext member) {
            array = gen.layout.column(member);
            require(array != null);
            sub = (Splc.SubscriptContext) member.expression();
        } else {
            require(x instanceof Splc.SubscriptContext);
            sub = (Splc.SubscriptContext) x;
            var base = sub.expression(0);
            if (base instanceof Splc.SubscriptContext row) { base = row.expression(0); }
            require(base instanceof Splc.VariableContext);
            array = gen.lookup(base.getText());
        }
        require(array != null && array.type() instanceof ArrayType);
        String base = array.ir();
        Type element = ((ArrayType) array.type()).element();
        if (sub.expression(0) instanceof Splc.SubscriptContext row) {
            require(element instanceof ArrayType);
            String rowPtr = "getelementptr " + array.type().ir() + ", ptr " + base + ", i32 0, i32 ";
            if (row.expression(1).getText().equals(innerIndex)) {
                base = ir.op(rowPtr + "$inner");
            } else {
                base = ir.before(rowPtr + uniform(row.expression(1)));
            }
            element = ((ArrayType) element).element();
        }
        require(element == INT);
        inputs.add(array);
        var index = sub.expression(1);
        if (index.getText().equals(innerIndex)) {
            String ptr = ir.op("getelementptr i32, ptr " + base + ", i32 $inner");
            return new Access(array, ptr, "0", 0);
        }
        String offset = "0";
        int sign = 1;
        String position = INDEX;
        String loop = counter.name();
        if (index instanceof Splc.ArithmeticContext a && a.expression(0).getText().equals(loop)) {
            require(a.op.getType() == Splc.PLUS || a.op.getType() == Splc.MINUS);
            sign = a.op.getType() == Splc.PLUS ? 1 : -1;
            offset = uniform(a.expression(1));
            if (!offset.equals("0")) {
                position = ir.op((sign == 1 ? "add" : "sub") + " i32 " + INDEX + ", " + offset);
            }
        } else if (index instanceof Splc.ArithmeticContext a && a.op.getType() == Splc.PLUS
                && a.expression(1).getText().equals(loop)) {
            // a[base + j] 也是连续的。偏移只算一次，偏移数组不得同时读写。
            shifted.add(array);
            position = ir.op("add i32 " + INDEX + ", " + uniform(a.expression(0)));
        } else if (!index.getText().equals(loop)) {
            String column = uniform(index);
            String address = "getelementptr i32, ptr " + base + ", i32 " + column;
            String ptr = innerIndex == null ? ir.before(address) : ir.op(address);
            return new Access(array, ptr, column, 0);
        }
        String ptr = ir.op("getelementptr i32, ptr " + base + ", i32 " + position);
        return new Access(array, ptr, offset, sign);
    }
    private String load(Splc.ExpressionContext expr) {
        require(parameters == null);
        if (counter.step() == 2) {
            require(!conditional && expr instanceof Splc.SubscriptContext);
            var sub = (Splc.SubscriptContext) expr;
            String n = counter.name();
            String index = sub.expression(1).getText();
            require(index.equals(n) || index.equals(n + "+1") || index.equals("1+" + n));
            return alternate(sub, INDEX, !index.equals(n));
        }
        // i+i、2*i、i*2 共用相同的边界与别名检查。
        if (expr instanceof Splc.SubscriptContext sub && sub.expression(1) instanceof Splc.ArithmeticContext a) {
            String i = counter.name(), left = a.expression(0).getText(), right = a.expression(1).getText();
            if (a.op.getType() == Splc.PLUS && left.equals(i) && right.equals(i)
                    || a.op.getType() == Splc.MUL && (left.equals(i) && right.equals("2")
                    || left.equals("2") && right.equals(i))) {
                require(!conditional && counter.step() == 1 && innerIndex == null);
                return alternate(sub, ir.op("shl i32 " + INDEX + ", 1"), false);
            }
        }
        if (reduction != null && expr instanceof Splc.SubscriptContext cell
                && cell.expression(0) instanceof Splc.SubscriptContext row) {
            var at = row.expression(1);
            if (at.getText().equals(counter.name())) { return column(row, cell, INDEX); }
            if (at instanceof Splc.ArithmeticContext a && a.op.getType() == Splc.PLUS
                    && a.expression(0).getText().equals(counter.name())) {
                return column(row, cell, ir.op("add i32 " + INDEX + ", " + uniform(a.expression(1))));
            }
        }
        Access a = address(expr);
        String old = loaded.get(a);
        if (old != null) { return old; }
        // 不能把条件保护的读取移到条件外，也不跨越同一数组的写入。
        require(!conditional && !outputs.contains(a.array()));
        reads.add(a);
        String data = a.sign() == 0 ? ir.repeatLoad(a.pointer()) : ir.load(a.pointer());
        loaded.put(a, data);
        return data;
    }
    // 只读规约中，从首行起每次跨过一整行，收集同一列的八个数。
    private String column(Splc.SubscriptContext row, Splc.SubscriptContext cell, String first) {
        require(!conditional && row.expression(0) instanceof Splc.VariableContext);
        Operand matrix = gen.lookup(row.expression(0).getText());
        if (matrix == null || !(matrix.type() instanceof ArrayType t)
                || !(t.element() instanceof ArrayType r) || r.element() != INT) {
            throw new ScalarOnly();
        }
        inputs.add(matrix);
        String ptr = ir.op("getelementptr " + t.ir() + ", ptr " + matrix.ir()
                + ", i32 0, i32 " + first + ", i32 " + uniform(cell.expression(1)));
        String vector = "poison";
        for (int i = 0; i < ir.width; i++) {
            String p = ir.op("getelementptr i32, ptr " + ptr + ", i64 " + ((long) i * r.length()));
            String elem = ir.op("load i32, ptr " + p);
            vector = ir.op("insertelement " + ir.vector + " " + vector + ", i32 " + elem + ", i32 " + i);
        }
        return vector;
    }
    // 连续读取两组，偶数位置对应 i，奇数位置对应 i+1。
    private String alternate(Splc.SubscriptContext sub, String start, boolean odd) {
        require(sub.expression(0) instanceof Splc.VariableContext);
        Operand array = gen.lookup(sub.expression(0).getText());
        require(array != null && array.type() instanceof ArrayType type && type.element() == INT);
        inputs.add(array);
        strided.add(array);
        String base = ir.op("getelementptr i32, ptr " + array.ir() + ", i32 " + start);
        String next = ir.op("getelementptr i32, ptr " + base + ", i32 " + ir.width);
        var mask = new StringJoiner(", ", "<", ">");
        for (int i = 0; i < ir.width; i++) mask.add("i32 " + (2 * i + (odd ? 1 : 0)));
        return ir.op("shufflevector " + ir.vector + " " + ir.load(base) + ", " + ir.vector + " " + ir.load(next) + ", " + ir.vector + " " + mask);
    }
    private String value(Splc.ExpressionContext x) {
        if (x instanceof Splc.ParenthesizedContext p) { return value(p.expression()); }
        if (x instanceof Splc.VariableContext v) {
            String name = v.getText();
            if (parameters != null) {
                require(parameters.containsKey(name));
                return parameters.get(name);
            }
            if (locals.containsKey(name)) { return locals.get(name); }
            return ir.broadcast(uniform(v));
        }
        if (x instanceof Splc.IntegerLiteralContext) { return ir.broadcast(uniform(x)); }
        if (x instanceof Splc.SubscriptContext || x instanceof Splc.MemberContext) return load(x);
        if (x instanceof Splc.UnaryContext u && u.op.getType() == Splc.MINUS) {
            return ir.binary("sub", "zeroinitializer", value(u.expression()));
        }
        if (x instanceof Splc.FunctionCallContext call) { return inlineChoice(call); }
        if (!(x instanceof Splc.ArithmeticContext a)) { throw new ScalarOnly(); }
        String left = value(a.expression(0));
        if (a.op.getType() == Splc.MOD && a.expression(1) instanceof Splc.IntegerLiteralContext) {
            require(reduction == null && innerIndex == null && !conditional && parameters == null
                    && validRemainders == null && outputs.isEmpty());
            int m = Integer.parseInt(uniform(a.expression(1)));
            require(m > 0 && m <= (1 << 30));
            // 将 (-2m,2m) 平移到 [0,4m-2]，做一次无符号范围判断。
            String biased = ir.binary("add", left, ir.constant(2 * m - 1));
            String ok = ir.binary("icmp ult", biased, ir.constant(4 * m - 1));
            String bits = ir.op("bitcast " + ir.maskType + " " + ok + " to i" + ir.width);
            validRemainders = ir.op("icmp eq i" + ir.width + " " + bits + ", -1");
            String d = ir.constant(m);
            String pos = ir.select(ir.binary("icmp sge", left, d), ir.binary("sub", left, d), left);
            return ir.select(ir.binary("icmp sle", left, ir.constant(-m)), ir.binary("add", left, d), pos);
        }
        if (a.op.getType() == Splc.DIV && a.expression(1) instanceof Splc.IntegerLiteralContext) {
            int divisor = Integer.parseInt(uniform(a.expression(1)));
            require(divisor > 0 && Integer.bitCount(divisor) == 1);
            return ir.divide(left, divisor);
        }
        String operation = switch (a.op.getType()) {
            case Splc.PLUS -> "add";
            case Splc.MINUS -> "sub";
            case Splc.MUL -> "mul";
            default -> throw new ScalarOnly();
        };
        return ir.binary(operation, left, value(a.expression(1)));
    }
    private String condition(Splc.ExpressionContext x) {
        if (x instanceof Splc.LogicalOrContext or) {
            String left = condition(or.expression(0));
            boolean previous = conditional;
            conditional = true;
            String right = condition(or.expression(1));
            conditional = previous;
            return ir.op("or " + ir.maskType + " " + left + ", " + right);
        }
        if (!(x instanceof Splc.ComparisonContext test)) { throw new ScalarOnly(); }
        return ir.binary("icmp " + Translation.predicate(test), value(test.expression(0)), value(test.expression(1)));
    }
    // 形如 if (条件) return x; return y; 的小函数可直接生成向量 select。
    private String inlineChoice(Splc.FunctionCallContext call) {
        var def = gen.definitions.get(call.Identifier().getText());
        require(parameters == null && def != null && def.parameterList() != null && call.argumentList() != null);
        var statements = def.block().statement();
        require(!statements.isEmpty() && statements.size() <= 4);
        var other = statements.get(statements.size() - 1).returnStatement();
        require(other != null);
        Map<String, String> args = new HashMap<>();
        for (int i = 0; i < def.parameterList().parameter().size(); i++) {
            var decl = def.parameterList().parameter(i).variableDecl();
            require(decl.type().INT() != null && decl.arrayDimension().isEmpty());
            args.put(decl.Identifier().getText(), value(call.argumentList().expression(i)));
        }
        parameters = args;
        // 从最后一个 return 往前合并，先出现的条件优先。
        String result = value(other.expression());
        for (int i = statements.size() - 2; i >= 0; i--) {
            var branch = statements.get(i).ifStatement();
            require(branch != null && branch.ELSE() == null && branch.block(0).statement().size() == 1);
            var yes = branch.block(0).statement(0).returnStatement();
            require(yes != null);
            result = ir.select(condition(branch.expression()), value(yes.expression()), result);
        }
        parameters = null;
        return result;
    }
    // 同机编译运行，只有 JVM 确认主机支持时才启用 AVX2。
    static String target() {
        if (System.getenv("SPL_NO_AVX2") != null || !"amd64".equals(System.getProperty("os.arch"))) return "";
        try {
            var vm = java.lang.management.ManagementFactory.getPlatformMXBean(
                    com.sun.management.HotSpotDiagnosticMXBean.class);
            if (vm != null && Integer.parseInt(vm.getVMOption("UseAVX").getValue()) >= 2) {
                return " \"target-features\"=\"+avx2\"";
            }
        } catch (RuntimeException | LinkageError unavailable) {
            return "";
        }
        return "";
    }
}
