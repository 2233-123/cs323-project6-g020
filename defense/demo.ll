declare i32 @read()
declare i32 @write(i32)
declare i32 @__spl_pow(i32, i32)


define i32 @main0() {
entry:
  %v1 = call i32 @read()
  %v4 = shl i32 %v1, 3
  %v5 = add i32 %v4, %v4
  %v6 = add i32 %v5, 1
  %v7 = add i32 %v6, %v4
  %v8 = add i32 %v7, 2
  %v9 = icmp slt i32 %v1, 0
  br i1 %v9, label %if.then.0, label %if.end.1
if.then.0:
  %v10 = sub i32 0, %v8
  br label %if.end.1
if.end.1:
  %v11 = phi i32 [ %v8, %entry ], [ %v10, %if.then.0 ]
  %v12 = call i32 @write(i32 %v11)
  ret i32 0
}
