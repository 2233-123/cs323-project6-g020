package impl;

/** 输入、输出都是 i32 的操作数，可以是常量（"8"）或寄存器（"%v3"）。 */
final class IntMath {
    private final FunctionBody body;
    private record Offset(String base, int amount) {}
    private final java.util.Map<String, Offset> offsets = new java.util.HashMap<>();

    IntMath(FunctionBody body) {
        this.body = body;
    }

    String binary(String op, String left, String right) {
        boolean leftConstant = !left.startsWith("%");
        boolean rightConstant = !right.startsWith("%");

        // 1. 两边都是常量，直接在编译时计算。除数为 0 的表达式可能被短路跳过。
        if (leftConstant && rightConstant && !right.equals("0")) {
            int a = Integer.parseInt(left);
            int b = Integer.parseInt(right);
            int value = switch (op) {
                case "add" -> a + b;
                case "sub" -> a - b;
                case "mul" -> a * b;
                case "sdiv" -> a / b;
                case "srem" -> a % b;
                default -> throw new IllegalArgumentException(op);
            };
            return Integer.toString(value);
        }

        // 2. 统一让乘法、加法中的常量在右边，再消去恒等运算。
        if (leftConstant && !rightConstant && (op.equals("mul") || op.equals("add"))) {
            return binary(op, right, left);
        }
        if (right.equals("0")) {
            if (op.equals("add") || op.equals("sub")) { return left; }
            if (op.equals("mul")) { return "0"; }
        }
        if (right.equals("1")) {
            if (op.equals("mul") || op.equals("sdiv")) { return left; }
            if (op.equals("srem")) { return "0"; }
        }

        // 3. 乘以 2 的幂可以左移。除法要额外处理负数向零截断。
        if (rightConstant) {
            int factor = Integer.parseInt(right);
            // 展开后经常出现 (i - 1) + 1。合并偏移可以复用同一个数组地址。
            if (op.equals("add") || op.equals("sub")) {
                Offset old = offsets.getOrDefault(left, new Offset(left, 0));
                int amount = old.amount() + (op.equals("add") ? factor : -factor);
                if (amount == 0) {
                    return old.base();
                }
                String result = body.pure("add i32 " + old.base() + ", " + amount);
                offsets.put(result, new Offset(old.base(), amount));
                return result;
            }
            if (factor > 1 && Integer.bitCount(factor) == 1) {
                int bits = Integer.numberOfTrailingZeros(factor);
                if (op.equals("mul")) {
                    return body.pure("shl i32 " + left + ", " + bits);
                }
                if (op.equals("sdiv") || op.equals("srem")) {
                    return dividePowerOfTwo(op, left, factor, bits);
                }
            }
            if (factor > 1 && (op.equals("sdiv") || op.equals("srem"))) {
                return divideConstant(op, left, factor);
            }
        }
        return body.pure(op + " i32 " + left + ", " + right);
    }

    // 例如 x / 10，先在编译时把 1/10 放大 2^35 倍并向上取整。
    // 运行时乘这个整数再右移。非 2 的幂才走这里，误差 < 1/d，
    // 正数不会跨过下一个整数；负数右移向下取整，多减的 1 要加回来。
    private String divideConstant(String op, String x, int d) {
        int shift = 32 + (31 - Integer.numberOfLeadingZeros(d));
        long multiplier = (1L << shift) / d + 1;
        String wide = body.pure("sext i32 " + x + " to i64");
        String product = body.pure("mul i64 " + wide + ", " + multiplier);
        String high = body.pure("ashr i64 " + product + ", " + shift);
        String low = body.pure("trunc i64 " + high + " to i32");
        String correction = body.pure("lshr i32 " + x + ", 31");
        String quotient = body.pure("add i32 " + low + ", " + correction);
        if (op.equals("sdiv")) {
            return quotient;
        }
        String multiple = body.pure("mul i32 " + quotient + ", " + d);
        return body.pure("sub i32 " + x + ", " + multiple);
    }

    private String dividePowerOfTwo(String op, String x, int factor, int bits) {
        // -9 / 8 应得 -1，直接右移会得到 -2。负数先加 7，正数加 0。
        String sign = body.pure("ashr i32 " + x + ", 31");
        String bias = body.pure("and i32 " + sign + ", " + (factor - 1));
        String biased = body.pure("add i32 " + x + ", " + bias);
        String quotient = body.pure("ashr i32 " + biased + ", " + bits);
        if (op.equals("sdiv")) {
            return quotient;
        }
        String product = body.pure("shl i32 " + quotient + ", " + bits);
        return body.pure("sub i32 " + x + ", " + product);
    }

    String power(String base, String exponent) {
        // 两个实参都已经求值，所以即使指数是 0，底数中的函数调用也得到保留。
        return switch (exponent) {
            case "0" -> "1";
            case "1" -> base;
            case "2" -> binary("mul", base, base);
            case "3" -> binary("mul", binary("mul", base, base), base);
            default -> body.assign("call i32 @__spl_pow(i32 " + base + ", i32 " + exponent + ")");
        };
    }
}
