declare i32 @read()
declare i32 @write(i32)
declare i32 @__spl_pow(i32, i32)


define i32 @main0() "target-features"="+avx2" {
entry:
  %v0 = alloca [64 x i32], align 64
  %v2 = call i32 @read()

  %v6 = sext i32 64 to i64
  %v7 = sub i64 %v6, 8
  %v8 = sext i32 0 to i64
  %v9 = icmp sle i64 %v8, %v7
  %v10 = trunc i64 %v7 to i32
  br i1 %v9, label %batch8.0, label %done.1
batch8.0:
  %v11 = phi i32 [ 0, %entry ], [ %v12, %batch8.0 ]
  %v5 = getelementptr i32, ptr %v0, i32 %v11
  store <8 x i32> <i32 1, i32 1, i32 1, i32 1, i32 1, i32 1, i32 1, i32 1>, ptr %v5, align 4
  %v12 = add i32 %v11, 8
  %v13 = icmp sle i32 %v12, %v10
  br i1 %v13, label %batch8.0, label %done.1
done.1:
  %v14 = phi i32 [ 0, %entry ], [ %v12, %batch8.0 ]
  %v15 = sext i32 64 to i64
  %v16 = sub i64 %v15, 1
  %v17 = sext i32 %v14 to i64
  %v18 = icmp sle i64 %v17, %v16
  %v19 = trunc i64 %v16 to i32
  br i1 %v18, label %batch1.2, label %done.3
batch1.2:
  %v20 = phi i32 [ %v14, %done.1 ], [ %v22, %batch1.2 ]
  %v21 = getelementptr [64 x i32], ptr %v0, i32 0, i32 %v20
  store i32 1, ptr %v21
  %v22 = add i32 %v20, 1
  %v23 = icmp sle i32 %v22, %v19
  br i1 %v23, label %batch1.2, label %done.3
done.3:
  %v24 = phi i32 [ %v14, %done.1 ], [ %v22, %batch1.2 ]
  %v52 = icmp sle i32 %v2, 0
  %v53 = icmp sge i32 %v2, 8
  %v54 = or i1 %v52, %v53
  %v55 = sext i32 64 to i64
  %v56 = sub i64 %v55, 8
  %v57 = sext i32 %v2 to i64
  %v58 = icmp sle i64 %v57, %v56
  %v59 = trunc i64 %v56 to i32
  %v60 = and i1 %v58, %v54
  br i1 %v60, label %batch8.4, label %done.5
batch8.4:
  %v61 = phi i32 [ %v2, %done.3 ], [ %v62, %batch8.4 ]
  %v40 = getelementptr i32, ptr %v0, i32 %v61
  %v41 = load <8 x i32>, ptr %v40, align 4
  %v42 = sub i32 %v61, %v2
  %v43 = getelementptr i32, ptr %v0, i32 %v42
  %v44 = load <8 x i32>, ptr %v43, align 4
  %v45 = add <8 x i32> %v41, %v44
  %v46 = icmp sge <8 x i32> %v45, <i32 7, i32 7, i32 7, i32 7, i32 7, i32 7, i32 7, i32 7>
  %v47 = select <8 x i1> %v46, <8 x i32> <i32 7, i32 7, i32 7, i32 7, i32 7, i32 7, i32 7, i32 7>, <8 x i32> zeroinitializer
  %v48 = icmp sle <8 x i32> %v45, <i32 -7, i32 -7, i32 -7, i32 -7, i32 -7, i32 -7, i32 -7, i32 -7>
  %v49 = select <8 x i1> %v48, <8 x i32> <i32 7, i32 7, i32 7, i32 7, i32 7, i32 7, i32 7, i32 7>, <8 x i32> zeroinitializer
  %v50 = sub <8 x i32> %v49, %v47
  %v51 = add <8 x i32> %v45, %v50
  store <8 x i32> %v51, ptr %v40, align 4
  %v62 = add i32 %v61, 8
  %v63 = icmp sle i32 %v62, %v59
  br i1 %v63, label %batch8.4, label %done.5
done.5:
  %v64 = phi i32 [ %v2, %done.3 ], [ %v62, %batch8.4 ]
  %v65 = sext i32 64 to i64
  %v66 = sub i64 %v65, 1
  %v67 = sext i32 %v64 to i64
  %v68 = icmp sle i64 %v67, %v66
  %v69 = trunc i64 %v66 to i32
  br i1 %v68, label %batch1.6, label %done.7
batch1.6:
  %v70 = phi i32 [ %v64, %done.5 ], [ %v85, %batch1.6 ]
  %v71 = getelementptr [64 x i32], ptr %v0, i32 0, i32 %v70
  %v72 = load i32, ptr %v71
  %v73 = sub i32 %v70, %v2
  %v74 = getelementptr [64 x i32], ptr %v0, i32 0, i32 %v73
  %v75 = load i32, ptr %v74
  %v76 = add i32 %v72, %v75
  %v77 = sext i32 %v76 to i64
  %v78 = mul i64 %v77, 2454267027
  %v79 = ashr i64 %v78, 34
  %v80 = trunc i64 %v79 to i32
  %v81 = lshr i32 %v76, 31
  %v82 = add i32 %v80, %v81
  %v83 = mul i32 %v82, 7
  %v84 = sub i32 %v76, %v83
  store i32 %v84, ptr %v71
  %v85 = add i32 %v70, 1
  %v86 = icmp sle i32 %v85, %v69
  br i1 %v86, label %batch1.6, label %done.7
done.7:
  %v87 = phi i32 [ %v64, %done.5 ], [ %v85, %batch1.6 ]
  %v88 = getelementptr [64 x i32], ptr %v0, i32 0, i32 63
  %v89 = load i32, ptr %v88
  %v90 = call i32 @write(i32 %v89)
  ret i32 0
}
