package impl;

import java.util.List;

/** 沿用 Project 5 的类型和函数签名。数组作参数时传地址，结构体按值传递。 */
final class Types {
    // SPL 的 int、数组和结构体，各自知道怎样写成 LLVM 类型。
    interface Type {
        String ir();
    }

    enum IntType implements Type {
        INT;

        @Override
        public String ir() {
            return "i32";
        }
    }

    static final Type INT = IntType.INT;

    record ArrayType(int length, Type element) implements Type {
        @Override
        public String ir() {
            return "[" + length + " x " + element.ir() + "]";
        }
    }

    record StructType(String name) implements Type {
        @Override
        public String ir() {
            return "%struct." + name;
        }
    }

    record Field(Type type, int index) {}

    // VALUE 是已算出的值，LOCAL 是局部整数的身份，ADDRESS 是真正的内存地址。
    enum Kind { VALUE, LOCAL, ADDRESS }

    record Operand(Type type, String ir, Kind kind) {
        boolean address() {
            return kind == Kind.ADDRESS;
        }

        String typed() {
            return (address() ? "ptr" : type.ir()) + " " + ir;
        }
    }

    record Parameter(String name, Type type) {
        String irType() {
            return type instanceof ArrayType ? "ptr" : type.ir();
        }
    }

    record Signature(String irName, Type returnType, List<Parameter> parameters) {}
}
