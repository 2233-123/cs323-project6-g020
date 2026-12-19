declare i32 @read()
declare i32 @write(i32)
declare i32 @__spl_pow(i32, i32)


define i32 @main0() {
entry:
  %v1 = call i32 @read()
  %v4 = sext i32 %v1 to i64
  %v5 = sub i64 %v4, 4
  %v6 = sext i32 0 to i64
  %v7 = icmp sle i64 %v6, %v5
  %v8 = trunc i64 %v5 to i32
  br i1 %v7, label %batch4.0, label %done.1
batch4.0:
  %v9 = phi i32 [ 0, %entry ], [ %v17, %batch4.0 ]
  %v10 = phi i32 [ 0, %entry ], [ %v18, %batch4.0 ]
  %v11 = add i32 %v9, %v10
  %v12 = add i32 %v10, 1
  %v13 = add i32 %v11, %v12
  %v14 = add i32 %v10, 2
  %v15 = add i32 %v13, %v14
  %v16 = add i32 %v10, 3
  %v17 = add i32 %v15, %v16
  %v18 = add i32 %v10, 4
  %v19 = icmp sle i32 %v18, %v8
  br i1 %v19, label %batch4.0, label %done.1
done.1:
  %v20 = phi i32 [ 0, %entry ], [ %v17, %batch4.0 ]
  %v21 = phi i32 [ 0, %entry ], [ %v18, %batch4.0 ]
  %v22 = sext i32 %v1 to i64
  %v23 = sub i64 %v22, 1
  %v24 = sext i32 %v21 to i64
  %v25 = icmp sle i64 %v24, %v23
  %v26 = trunc i64 %v23 to i32
  br i1 %v25, label %batch1.2, label %done.3
batch1.2:
  %v27 = phi i32 [ %v20, %done.1 ], [ %v29, %batch1.2 ]
  %v28 = phi i32 [ %v21, %done.1 ], [ %v30, %batch1.2 ]
  %v29 = add i32 %v27, %v28
  %v30 = add i32 %v28, 1
  %v31 = icmp sle i32 %v30, %v26
  br i1 %v31, label %batch1.2, label %done.3
done.3:
  %v32 = phi i32 [ %v20, %done.1 ], [ %v29, %batch1.2 ]
  %v33 = phi i32 [ %v21, %done.1 ], [ %v30, %batch1.2 ]
  %v34 = call i32 @write(i32 %v32)
  ret i32 0
}
