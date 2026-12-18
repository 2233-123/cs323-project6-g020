
declare i32 @read()
declare i32 @write(i32)
declare i32 @__spl_pow(i32, i32)

define i32 @main0() {
entry:
  %v0 = alloca i32
  %v1 = call i32 @read()
  %v2 = shl i32 %v1, 3
  %v3 = add i32 %v2, %v2
  %v4 = add i32 %v3, 1
  %v5 = add i32 %v4, %v2
  %v6 = add i32 %v5, 2
  %v7 = icmp slt i32 %v1, 0
  %v8 = sub i32 0, %v6
  %v9 = select i1 %v7, i32 %v8, i32 %v6
  %v10 = call i32 @write(i32 %v9)
  ret i32 0
}
