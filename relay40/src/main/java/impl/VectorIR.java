package impl;

import java.util.*;

/** 一个 IR 向量可以拆成多条硬件向量指令。循环外的广播只需执行一次。 */
final class VectorIR {
    final int width;
    final String vector, maskType, wideType;
    static final String INDEX = "$index";
    private final FunctionBody body;
    private final StringBuilder setup = new StringBuilder();
    private final StringBuilder kernel = new StringBuilder();
    private final Map<String, String> pure = new HashMap<>();
    VectorIR(FunctionBody body, int width) {
        this.body = body;
        this.width = width;
        vector = "<" + width + " x i32>";
        maskType = "<" + width + " x i1>";
        wideType = "<" + (width / 4) + " x i64>";
    }
    // 先暂存，整段检查通过后才加入函数。失败时只需丢弃这两个缓冲区。
    private String assign(StringBuilder part, String instruction) {
        String result = body.register();
        part.append("  ").append(result).append(" = ").append(instruction).append('\n');
        return result;
    }
    String before(String text) { return pure.computeIfAbsent(text, key -> assign(setup, key)); }
    String op(String text) { return pure.computeIfAbsent(text, key -> assign(kernel, key)); }
    String load(String ptr) { return assign(kernel, "load " + vector + ", ptr " + ptr + ", align 4"); }
    // 列号固定并不意味着数值固定。每一组都要重新读取，再复制到整组。
    String repeatLoad(String address) {
        String x = assign(kernel, "load i32, ptr " + address);
        String first = op("insertelement " + vector + " zeroinitializer, i32 " + x + ", i32 0");
        return op("shufflevector " + vector + " " + first + ", " + vector + " poison, " + vector + " zeroinitializer");
    }
    void store(String value, String address) {
        kernel.append("  store ").append(vector).append(' ').append(value)
              .append(", ptr ").append(address).append(", align 4\n");
    }
    private String slice(String x, int n, int offset) {
        StringJoiner mask = new StringJoiner(", ", "<", ">");
        for (int i = 0; i < n; i++) mask.add("i32 " + (i + offset));
        String type = "<" + (2 * n) + " x i32> ";
        return op("shufflevector " + type + x + ", " + type + "poison, <" + n + " x i32> " + mask);
    }
    // 非负 i32 两两相加不会超过 2^32-2。先按无符号数合并，再扩到 i64。
    String addFour(String x) {
        int n = width / 2;
        String pair = op("add <" + n + " x i32> " + slice(x, n, 0) + ", " + slice(x, n, n));
        int m = n / 2;
        String low = op("zext <" + m + " x i32> " + slice(pair, m, 0) + " to " + wideType);
        String high = op("zext <" + m + " x i32> " + slice(pair, m, m) + " to " + wideType);
        return op("add " + wideType + " " + low + ", " + high);
    }
    void storeWide(String value) { kernel.append("  store " + wideType + " " + value + ", ptr $sum, align 4\n"); }
    String constant(int x) { return broadcast(Integer.toString(x)); }
    String broadcast(String x) {
        if (x.equals("0")) { return "zeroinitializer"; }
        if (!x.startsWith("%")) return "<" + String.join(", ", Collections.nCopies(width, "i32 " + x)) + ">";
        String first = before("insertelement " + vector + " zeroinitializer, i32 " + x + ", i32 0");
        return before("shufflevector " + vector + " " + first + ", " + vector + " poison, " + vector + " zeroinitializer");
    }
    String binary(String operation, String x, String y) { return op(operation + " " + vector + " " + x + ", " + y); }
    String select(String mask, String yes, String no) {
        return op("select " + maskType + " " + mask + ", " + vector + " " + yes + ", " + vector + " " + no);
    }
    String divide(String x, int divisor) {
        String negative = binary("icmp slt", x, "zeroinitializer");
        String bias = select(negative, broadcast(Integer.toString(divisor - 1)), "zeroinitializer");
        int bits = Integer.numberOfTrailingZeros(divisor);
        return binary("ashr", binary("add", x, bias), broadcast(Integer.toString(bits)));
    }
    void emitSetup() {
        body.usesVectors = true;
        body.emit(setup.toString().strip());
    }
    void emitKernel(String index, Types.Operand buffer, String inner) {
        String lines = kernel.toString().strip().replace(INDEX, index);
        if (inner != null) { lines = lines.replace("$inner", inner); }
        body.emit(buffer == null ? lines : lines.replace("$sum", buffer.ir()));
    }
}
