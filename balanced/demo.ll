declare i32 @read()
declare i32 @write(i32)
declare i32 @__spl_pow(i32, i32)


define i32 @main0() "target-features"="+avx2" {
entry:
  %v0 = alloca [10 x i32]
  %v2 = sext i32 10 to i64
  %v3 = sub i64 %v2, 1
  %v4 = sext i32 0 to i64
  %v5 = icmp sle i64 %v4, %v3
  br i1 %v5, label %batch1.0, label %done.1
batch1.0:
  %v6 = phi i32 [ 0, %entry ], [ %v9, %batch1.0 ]
  %v7 = getelementptr [10 x i32], ptr %v0, i32 0, i32 %v6
  %v8 = call i32 @read()
  store i32 %v8, ptr %v7
  %v9 = add i32 %v6, 1
  %v10 = sext i32 %v9 to i64
  %v11 = icmp sle i64 %v10, %v3
  br i1 %v11, label %batch1.0, label %done.1
done.1:
  %v12 = phi i32 [ 0, %entry ], [ %v9, %batch1.0 ]
  
  %v17 = sext i32 10 to i64
  %v18 = sub i64 %v17, 8
  %v19 = sext i32 0 to i64
  %v20 = icmp sle i64 %v19, %v18
  br i1 %v20, label %batch8.2, label %done.3
batch8.2:
  %v21 = phi i32 [ 0, %done.1 ], [ %v22, %batch8.2 ]
  %v13 = getelementptr i32, ptr %v0, i32 %v21
  %v14 = load <8 x i32>, ptr %v13, align 4
  %v15 = mul <8 x i32> %v14, <i32 8, i32 8, i32 8, i32 8, i32 8, i32 8, i32 8, i32 8>
  %v16 = add <8 x i32> %v15, <i32 1, i32 1, i32 1, i32 1, i32 1, i32 1, i32 1, i32 1>
  store <8 x i32> %v16, ptr %v13, align 4
  %v22 = add i32 %v21, 8
  %v23 = sext i32 %v22 to i64
  %v24 = icmp sle i64 %v23, %v18
  br i1 %v24, label %batch8.2, label %done.3
done.3:
  %v25 = phi i32 [ 0, %done.1 ], [ %v22, %batch8.2 ]
  %v26 = sext i32 10 to i64
  %v27 = sub i64 %v26, 1
  %v28 = sext i32 %v25 to i64
  %v29 = icmp sle i64 %v28, %v27
  br i1 %v29, label %batch1.4, label %done.5
batch1.4:
  %v30 = phi i32 [ %v25, %done.3 ], [ %v35, %batch1.4 ]
  %v31 = getelementptr [10 x i32], ptr %v0, i32 0, i32 %v30
  %v32 = load i32, ptr %v31
  %v33 = shl i32 %v32, 3
  %v34 = add i32 %v33, 1
  store i32 %v34, ptr %v31
  %v35 = add i32 %v30, 1
  %v36 = sext i32 %v35 to i64
  %v37 = icmp sle i64 %v36, %v27
  br i1 %v37, label %batch1.4, label %done.5
done.5:
  %v38 = phi i32 [ %v25, %done.3 ], [ %v35, %batch1.4 ]
  %v39 = getelementptr [10 x i32], ptr %v0, i32 0, i32 0
  %v40 = load i32, ptr %v39
  %v41 = call i32 @write(i32 %v40)
  %v42 = getelementptr [10 x i32], ptr %v0, i32 0, i32 7
  %v43 = load i32, ptr %v42
  %v44 = call i32 @write(i32 %v43)
  %v45 = getelementptr [10 x i32], ptr %v0, i32 0, i32 9
  %v46 = load i32, ptr %v45
  %v47 = call i32 @write(i32 %v46)
  ret i32 0
}
