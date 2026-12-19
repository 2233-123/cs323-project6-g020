declare i32 @read()
declare i32 @write(i32)
declare i32 @__spl_pow(i32, i32)


define i32 @main0() "target-features"="+avx2" {
entry:
  %v0 = alloca [1024 x i32], align 64
  %v50 = alloca [16 x i32]
  %v101 = alloca [4 x i32]
  %v2 = call i32 @read()
  %v4 = sext i32 %v2 to i64
  %v5 = sub i64 %v4, 4
  %v6 = sext i32 0 to i64
  %v7 = icmp sle i64 %v6, %v5
  %v8 = trunc i64 %v5 to i32
  br i1 %v7, label %batch4.0, label %done.1
batch4.0:
  %v9 = phi i32 [ 0, %entry ], [ %v20, %batch4.0 ]
  %v10 = getelementptr [1024 x i32], ptr %v0, i32 0, i32 %v9
  %v11 = add i32 %v9, -3
  store i32 %v11, ptr %v10
  %v12 = add i32 %v9, 1
  %v13 = getelementptr [1024 x i32], ptr %v0, i32 0, i32 %v12
  %v14 = add i32 %v9, -2
  store i32 %v14, ptr %v13
  %v15 = add i32 %v9, 2
  %v16 = getelementptr [1024 x i32], ptr %v0, i32 0, i32 %v15
  %v17 = add i32 %v9, -1
  store i32 %v17, ptr %v16
  %v18 = add i32 %v9, 3
  %v19 = getelementptr [1024 x i32], ptr %v0, i32 0, i32 %v18
  store i32 %v9, ptr %v19
  %v20 = add i32 %v9, 4
  %v21 = icmp sle i32 %v20, %v8
  br i1 %v21, label %batch4.0, label %done.1
done.1:
  %v22 = phi i32 [ 0, %entry ], [ %v20, %batch4.0 ]
  %v23 = sext i32 %v2 to i64
  %v24 = sub i64 %v23, 1
  %v25 = sext i32 %v22 to i64
  %v26 = icmp sle i64 %v25, %v24
  %v27 = trunc i64 %v24 to i32
  br i1 %v26, label %batch1.2, label %done.3
batch1.2:
  %v28 = phi i32 [ %v22, %done.1 ], [ %v31, %batch1.2 ]
  %v29 = getelementptr [1024 x i32], ptr %v0, i32 0, i32 %v28
  %v30 = add i32 %v28, -3
  store i32 %v30, ptr %v29
  %v31 = add i32 %v28, 1
  %v32 = icmp sle i32 %v31, %v27
  br i1 %v32, label %batch1.2, label %done.3
done.3:
  %v33 = phi i32 [ %v22, %done.1 ], [ %v31, %batch1.2 ]
  %v49 = icmp sge i32 %v2, 512
  br i1 %v49, label %large.4, label %residual.5
large.4:

  store <8 x i64> zeroinitializer, ptr %v50, align 4
  %v51 = sext i32 %v2 to i64
  %v52 = sub i64 %v51, 32
  %v53 = sext i32 0 to i64
  %v54 = icmp sle i64 %v53, %v52
  %v55 = trunc i64 %v52 to i32
  br i1 %v54, label %batch32.6, label %done.7
batch32.6:
  %v56 = phi i32 [ 0, %large.4 ], [ %v57, %batch32.6 ]
  %v35 = getelementptr i32, ptr %v0, i32 %v56
  %v36 = load <32 x i32>, ptr %v35, align 4
  %v37 = icmp sgt <32 x i32> %v36, zeroinitializer
  %v38 = select <32 x i1> %v37, <32 x i32> %v36, <32 x i32> zeroinitializer
  %v39 = shufflevector <32 x i32> %v38, <32 x i32> poison, <16 x i32> <i32 0, i32 1, i32 2, i32 3, i32 4, i32 5, i32 6, i32 7, i32 8, i32 9, i32 10, i32 11, i32 12, i32 13, i32 14, i32 15>
  %v40 = shufflevector <32 x i32> %v38, <32 x i32> poison, <16 x i32> <i32 16, i32 17, i32 18, i32 19, i32 20, i32 21, i32 22, i32 23, i32 24, i32 25, i32 26, i32 27, i32 28, i32 29, i32 30, i32 31>
  %v41 = add <16 x i32> %v39, %v40
  %v42 = shufflevector <16 x i32> %v41, <16 x i32> poison, <8 x i32> <i32 0, i32 1, i32 2, i32 3, i32 4, i32 5, i32 6, i32 7>
  %v43 = zext <8 x i32> %v42 to <8 x i64>
  %v44 = shufflevector <16 x i32> %v41, <16 x i32> poison, <8 x i32> <i32 8, i32 9, i32 10, i32 11, i32 12, i32 13, i32 14, i32 15>
  %v45 = zext <8 x i32> %v44 to <8 x i64>
  %v46 = add <8 x i64> %v43, %v45
  %v47 = load <8 x i64>, ptr %v50, align 4
  %v48 = add <8 x i64> %v47, %v46
  store <8 x i64> %v48, ptr %v50, align 4
  %v57 = add i32 %v56, 32
  %v58 = icmp sle i32 %v57, %v55
  br i1 %v58, label %batch32.6, label %done.7
done.7:
  %v59 = phi i32 [ 0, %large.4 ], [ %v57, %batch32.6 ]
  %v60 = load <8 x i64>, ptr %v50, align 4
  %v61 = sext i32 0 to i64
  %v62 = extractelement <8 x i64> %v60, i32 0
  %v63 = add i64 %v61, %v62
  %v64 = extractelement <8 x i64> %v60, i32 1
  %v65 = add i64 %v63, %v64
  %v66 = extractelement <8 x i64> %v60, i32 2
  %v67 = add i64 %v65, %v66
  %v68 = extractelement <8 x i64> %v60, i32 3
  %v69 = add i64 %v67, %v68
  %v70 = extractelement <8 x i64> %v60, i32 4
  %v71 = add i64 %v69, %v70
  %v72 = extractelement <8 x i64> %v60, i32 5
  %v73 = add i64 %v71, %v72
  %v74 = extractelement <8 x i64> %v60, i32 6
  %v75 = add i64 %v73, %v74
  %v76 = extractelement <8 x i64> %v60, i32 7
  %v77 = add i64 %v75, %v76
  %v78 = icmp ult i32 0, 97
  %v79 = icmp ule i64 %v77, 2147483647
  %v80 = and i1 %v78, %v79
  %v81 = srem i64 %v77, 97
  %v82 = trunc i64 %v81 to i32
  %v83 = select i1 %v80, i32 %v59, i32 0
  %v84 = select i1 %v80, i32 %v82, i32 0
  br label %residual.5
residual.5:
  %v85 = phi i32 [ 0, %done.3 ], [ %v83, %done.7 ]
  %v86 = phi i32 [ 0, %done.3 ], [ %v84, %done.7 ]

  store <2 x i64> zeroinitializer, ptr %v101, align 4
  %v102 = sext i32 %v2 to i64
  %v103 = sub i64 %v102, 8
  %v104 = sext i32 %v85 to i64
  %v105 = icmp sle i64 %v104, %v103
  %v106 = trunc i64 %v103 to i32
  br i1 %v105, label %batch8.8, label %done.9
batch8.8:
  %v107 = phi i32 [ %v85, %residual.5 ], [ %v108, %batch8.8 ]
  %v87 = getelementptr i32, ptr %v0, i32 %v107
  %v88 = load <8 x i32>, ptr %v87, align 4
  %v89 = icmp sgt <8 x i32> %v88, zeroinitializer
  %v90 = select <8 x i1> %v89, <8 x i32> %v88, <8 x i32> zeroinitializer
  %v91 = shufflevector <8 x i32> %v90, <8 x i32> poison, <4 x i32> <i32 0, i32 1, i32 2, i32 3>
  %v92 = shufflevector <8 x i32> %v90, <8 x i32> poison, <4 x i32> <i32 4, i32 5, i32 6, i32 7>
  %v93 = add <4 x i32> %v91, %v92
  %v94 = shufflevector <4 x i32> %v93, <4 x i32> poison, <2 x i32> <i32 0, i32 1>
  %v95 = zext <2 x i32> %v94 to <2 x i64>
  %v96 = shufflevector <4 x i32> %v93, <4 x i32> poison, <2 x i32> <i32 2, i32 3>
  %v97 = zext <2 x i32> %v96 to <2 x i64>
  %v98 = add <2 x i64> %v95, %v97
  %v99 = load <2 x i64>, ptr %v101, align 4
  %v100 = add <2 x i64> %v99, %v98
  store <2 x i64> %v100, ptr %v101, align 4
  %v108 = add i32 %v107, 8
  %v109 = icmp sle i32 %v108, %v106
  br i1 %v109, label %batch8.8, label %done.9
done.9:
  %v110 = phi i32 [ %v85, %residual.5 ], [ %v108, %batch8.8 ]
  %v111 = load <2 x i64>, ptr %v101, align 4
  %v112 = sext i32 %v86 to i64
  %v113 = extractelement <2 x i64> %v111, i32 0
  %v114 = add i64 %v112, %v113
  %v115 = extractelement <2 x i64> %v111, i32 1
  %v116 = add i64 %v114, %v115
  %v117 = icmp ult i32 %v86, 97
  %v118 = icmp ule i64 %v116, 2147483647
  %v119 = and i1 %v117, %v118
  %v120 = srem i64 %v116, 97
  %v121 = trunc i64 %v120 to i32
  %v122 = select i1 %v119, i32 %v110, i32 %v85
  %v123 = select i1 %v119, i32 %v121, i32 %v86
  %v124 = sext i32 %v2 to i64
  %v125 = sub i64 %v124, 1
  %v126 = sext i32 %v122 to i64
  %v127 = icmp sle i64 %v126, %v125
  %v128 = trunc i64 %v125 to i32
  br i1 %v127, label %batch1.10, label %done.11
batch1.10:
  %v129 = phi i32 [ %v123, %done.9 ], [ %v143, %batch1.10 ]
  %v130 = phi i32 [ %v122, %done.9 ], [ %v144, %batch1.10 ]
  %v131 = getelementptr [1024 x i32], ptr %v0, i32 0, i32 %v130
  %v132 = load i32, ptr %v131
  %v133 = icmp sgt i32 %v132, 0
  %v134 = add i32 %v129, %v132
  %v135 = sext i32 %v134 to i64
  %v136 = mul i64 %v135, 2833792856
  %v137 = ashr i64 %v136, 38
  %v138 = trunc i64 %v137 to i32
  %v139 = lshr i32 %v134, 31
  %v140 = add i32 %v138, %v139
  %v141 = mul i32 %v140, 97
  %v142 = sub i32 %v134, %v141
  %v143 = select i1 %v133, i32 %v142, i32 %v129
  %v144 = add i32 %v130, 1
  %v145 = icmp sle i32 %v144, %v128
  br i1 %v145, label %batch1.10, label %done.11
done.11:
  %v146 = phi i32 [ %v122, %done.9 ], [ %v144, %batch1.10 ]
  %v147 = phi i32 [ %v123, %done.9 ], [ %v143, %batch1.10 ]
  %v148 = call i32 @write(i32 %v147)
  ret i32 0
}
