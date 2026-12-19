declare i32 @read()
declare i32 @write(i32)
declare i32 @__spl_pow(i32, i32)


define i32 @main0() {
entry:
  %v0 = alloca [3 x i32]
  %v1 = getelementptr [3 x i32], ptr %v0, i32 0, i32 0
  store i32 4, ptr %v1
  %v2 = getelementptr [3 x i32], ptr %v0, i32 0, i32 1
  store i32 2, ptr %v2
  %v3 = getelementptr [3 x i32], ptr %v0, i32 0, i32 2
  store i32 9, ptr %v3
  %v5 = call i32 @read()
  %v7 = icmp slt i32 0, %v5
  br i1 %v7, label %and.rhs.2, label %exit.1
and.rhs.2:
  %v8 = getelementptr [3 x i32], ptr %v0, i32 0, i32 0
  %v9 = load i32, ptr %v8
  %v10 = icmp sgt i32 %v9, 0
  br i1 %v10, label %repeat.0, label %exit.1
repeat.0:
  %v11 = phi i32 [ 0, %and.rhs.2 ], [ %v12, %and.rhs.3 ]
  %v12 = add i32 %v11, 1
  %v13 = icmp slt i32 %v12, %v5
  br i1 %v13, label %and.rhs.3, label %exit.1
and.rhs.3:
  %v14 = getelementptr [3 x i32], ptr %v0, i32 0, i32 %v12
  %v15 = load i32, ptr %v14
  %v16 = icmp sgt i32 %v15, 0
  br i1 %v16, label %repeat.0, label %exit.1
exit.1:
  %v17 = phi i32 [ 0, %entry ], [ 0, %and.rhs.2 ], [ %v12, %repeat.0 ], [ %v12, %and.rhs.3 ]
  %v18 = call i32 @write(i32 %v17)
  ret i32 0
}
