declare i32 @read()
declare i32 @write(i32)
declare i32 @__spl_pow(i32, i32)


define i32 @main0() {
entry:
  %v1 = call i32 @read()
  %v2 = icmp slt i32 %v1, 0
  %v3 = sub i32 0, %v1
  %v4 = select i1 %v2, i32 %v3, i32 %v1
  %v5 = call i32 @write(i32 %v4)
  ret i32 0
}
