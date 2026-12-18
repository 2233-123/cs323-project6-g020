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
        wideType = "<" + width + " x i64>";
    }
    // 先暂存，整段检查通过后才加入函数。失败时只需丢弃这两个缓冲区。
    private String assign(StringBuilder part, String instruction) {
        String result = body.register();
        part.append("  ").append(result).append(" = ").append(instruction).append('\n');
        return result;
    }

    String before(String instruction) {
        return pure.computeIfAbsent(instruction, key -> assign(setup, key));
    }

    String op(String instruction) {
        return pure.computeIfAbsent(instruction, key -> assign(kernel, key));
    }

    String load(String address) {
        return assign(kernel, "load " + vector + ", ptr " + address + ", align 4");
    }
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

    void storeWide(String value) {
        kernel.append("  store ").append(wideType).append(" ").append(value).append(", ptr $sum, align 4\n");
    }

    String broadcast(String x) {
        if (x.equals("0")) { return "zeroinitializer"; }
        if (!x.startsWith("%")) return "<" + String.join(", ", Collections.nCopies(width, "i32 " + x)) + ">";
        String first = before("insertelement " + vector + " zeroinitializer, i32 " + x + ", i32 0");
        return before("shufflevector " + vector + " " + first + ", " + vector + " poison, " + vector + " zeroinitializer");
    }

    String binary(String operation, String x, String y) {
        return op(operation + " " + vector + " " + x + ", " + y);
    }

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
