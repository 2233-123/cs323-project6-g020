# Fusion40 分支独立复核

**建议把 Fusion40 作为 B01、B03 和间接访存的技术对照，当前不建议直接提交原包。** 版本取自 [feat/fusion40 的 7da1c6a](https://github.com/2233-123/cs323-project6-g020/tree/7da1c6ab1fba4b8bf6729e16f46c7e2a5764b164/fusion40)，对照为 combined、Guard40、Stream40。没有改动该分支。原包的 17 个源码文件与 Git 提交逐字节相同，ZIP SHA-256 为 `6e4e34305604309a0baa13efbbb30e7e7578830ef08d67ce8a508ce89569307d`。

[逐题表](comparison.csv) · [分组摘要](summary.json) · [原始四版数据](../../measurements/fusion-g020.json) · [分支原报告](https://github.com/2233-123/cs323-project6-g020/blob/7da1c6ab1fba4b8bf6729e16f46c7e2a5764b164/fusion40/融合说明与实测.md)

## 进步有多大

按仓库的行数口径，Fusion40 共 12,348 行有效代码，combined 为 10,399 行，相差 1,949 行。Stream40 为 1,978 行。Fusion40 改动了 combined 中的 Ir、IvSr、LoopOpt、Opt、Unroll、Vectorize 六个文件。它是独立的 SSA 实现。直接合并整套实现会超过答辩的两千行预算。

分支从 85ba61a 分出。原报告 3.4305× 使用 90 道原有性能题、5 道 general40、2 道 patterns、25 份等价写法，比较对象包含 Shape40。文中提到的两份四版计时 JSON 并未随该提交入库。为避免混合机器、时间和版本，下面各列全部来自独立复测。

| 程序集合 | 题数 | combined | Guard40 | Stream40 | Fusion40 | Fusion40 相对 Stream40 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 原报告对应集合 | 122 | 2.524× | 3.382× | 3.425× | 3.299× | −3.66% |
| 其中原有性能题 | 90 | 2.519× | 2.958× | 2.988× | 2.805× | −6.14% |
| 其中 25 份等价写法 | 25 | 2.580× | 5.421× | 5.511× | 5.999× | +8.85% |
| 固定低速题 | 40 | 1.353× | 1.381× | 1.412× | 1.399× | −0.90% |
| 上轮未变化的题 | 29 | 1.352× | 1.309× | 1.340× | 1.365× | +1.86% |
| B04 先前的近似题 | 3 | 1.204× | 1.263× | 1.537× | 1.099× | −28.53% |
| 全部可共同计时的程序 | 161 | 2.294× | 3.093× | 3.155× | 2.953× | −6.40% |

同轮 122 题中，Fusion40 相对自己的起点提高约 30.7%，在 59 题快于 Stream40。固定 29 题中有 15 题快于 Stream40。程序集合互相重叠。主测在课程虚拟机 Intel i7-14700HX 上重建，用 Clang 19.1.7 的 `-O0`，先验所有输入，末组预热后固定逻辑核 3，共 6 轮正反序交替，同题共享 C，完全相同的 IR 共用计时。部分时段其他核有编译或正确性检查。原报告的轮数和机器条件不同，不能把 3.4305× 与这里的 3.299× 相减当作性能回退。服务器为另一种处理器，以上均非 OJ 分数。

## 可以吸收的部分

- **优先借鉴对有界余数的处理。** [Opt.java](https://github.com/2233-123/cs323-project6-g020/blob/7da1c6ab1fba4b8bf6729e16f46c7e2a5764b164/fusion40/src/main/java/impl/Opt.java#L292) 在向量化前做取余简化和归约外提。[Vectorize.java](https://github.com/2233-123/cs323-project6-g020/blob/7da1c6ab1fba4b8bf6729e16f46c7e2a5764b164/fusion40/src/main/java/impl/Vectorize.java#L2335) 用 64 位索引差保护滞后依赖。五种 lag 写法的几何平均从 Stream40 的 5.509× 到 7.779×。零钱组合从 4.550× 到 8.928×。我们的实现已有动态范围保护，可优先研究仅对能静态证明上下界的表达式免除每批检查，其他情况继续走原有检查。尚未移植。
- **条件求和和等价表达式。** 五种 signal 写法为 25.293× 对 30.890×，lookup 为 1.732× 对 1.985×。独立[开关实验](../../measurements/fusion-probes.json)中，Fusion40 的 signal_flipped 为 33.073×，关闭向量化为 9.544×，关闭展开为 18.544×。先把条件改写成选值再累加值得参考，但必须排除中间累加值被后续语句读取的情形。
- **原 29 题里的新线索。** window_product 为 1.559× 对 2.730×、堆排序 1.232× 对 1.925×、筛法 1.004× 对 1.374×、距离场 1.369× 对 1.694×。均为 Stream40 在前，Fusion40 在后。这些程序可以优先做后续单项对照，目前还无法归因到某一个优化。
- **保留现有 B04 路径。** 预算分段 1.457× 对 1.309×，归并排序 1.985× 对 1.175×，移位匹配 1.256× 对 0.862×。移位匹配关闭 Fusion40 的指针步进变换后从 0.827× 回到 1.191×，零钱组合却会从 8.350× 降到 1.673×。这些开关会改变后续优化机会，不宜全局打开或关闭。短行插入排序、矩阵链和有符号点积也仍是 Stream40 占优。

## 两个可复现的正确性问题

[原包专项](../../measurements/fusion-functional.json) · [简化用例结果](../../measurements/fusion-repro.json) · [试验补丁](safety.patch) · [补丁全量](../../measurements/fusion-patched.json) · [补丁专项](../../measurements/fusion-patched-functional.json)

1. **中间累加值参与数组写入。** [prefix.spl](prefix.spl) 输入 16。C 和 Stream40 输出 51、96。combined 和 Fusion40 输出 51、27。第一项应为 `abs(123 + (−27)) = 96`。编译器把需要每一步结果的前缀计算当成了只在循环末尾读取总和的归约。最终总和正确仍不能保证每一项正确。关闭向量化后此例通过。试验补丁让 Vectorize 拒绝这一类归约。
2. **同一基本块先使用后定义。** [order.spl](order.spl) 输入 16、2、3，期望输出 6。combined 和 Fusion40 均先生成对 %v5 的比较，随后才定义 %v5 的加法。`opt-19 -passes=verify` 拒绝此 IR。关闭向量化仍会出错。主测 merge_limits、merge_reverse、merge_nested 都触发了同类错误。试验补丁在 IrCheck 中检查非 phi 指令的块内顺序，让已有的保守编译路径接管。**尚未修复最初生成错误顺序的变换。**

两个最小反例在基线 combined 均可复现，不能直接归因于这次分支新增代码。原包在 183 份主程序中有 3 份编译失败。161 份可公平计时，其余为 16 道只验正确性的题和 3 道 C 端触发 UBSan 的历史程序。独立功能检查中，默认与关闭 AVX2 两种模式都通过 14,541/14,548 组，失败全部来自历史 temp_dependent 的 7 组输入。

[两套原脚本](../../measurements/fusion-markers.json)在这台 VM 上还分别停于 signed、dot_1 的 IR 形式断言。脚本 SHA 与分支一致。两条断言要求 32 路类型或特定基本块标记，不能直接当作错答计数。因此另用相同测试源、输入和 UBSan 参考验证输出，功能核对不强制编译器采用特定 IR 形状。

在单独副本应用补丁后，183 份程序与本机参考输出相符，默认和关闭 AVX2 均为 14,548/14,548。和原包相比有 3 道程序的 IR 由无法通过 LLVM 验证变成保守路径，其他 180 份 IR 哈希相同。没有把补丁版的正确性和原包的性能拼成新版本成绩，尚未单独测量补丁后的性能。补丁只用于协助排查，未改写分支、未提交 OJ。

## 复现

在 Linux 下从小组 main 的干净副本运行，设置好 ANTLR_JAR。请确保本地尚无 fusion40 和 fusionTest 这两个路径。命令先独立打包两个版本，再用同一框架编译。若新克隆未带远端分支，先执行 `git fetch origin feat/fusion40`。复核归档结果只需要 `python3 evaluation/verify_fusion.py build/fusion-audit`。

```bash
set -e
test ! -e fusion40 && test ! -e fusionTest || exit 1
mkdir -p build
git archive 7da1c6ab1fba4b8bf6729e16f46c7e2a5764b164 fusion40 | tar -x
python3 build.py combined guard40 stream40 fusion40 --test
python3 testfile/scripts/install_submission.py fusion40/submission.zip fusionTest
git apply --ignore-space-change -p2 --directory=fusionTest evaluation/fusion_review/safety.patch
python3 build.py fusionTest --test
suites="all general40 patterns team variants transfer40 fresh40 flowtests b04"
python3 evaluation/compare_identical.py build/four.json build/combined.jar build/guard40.jar build/stream40.jar build/fusion40.jar --suite $suites --rounds 6 --keep-going
python3 evaluation/compare_identical.py build/patched.json build/fusionTest.jar --suite $suites --check --keep-going
python3 evaluation/functional_checks.py build/fusion40.jar build/unpatched-tests.json
python3 evaluation/functional_checks.py build/fusionTest.jar build/patched-tests.json
python3 evaluation/reproduce_fusion.py build/repro.json build/combined.jar build/fusion40.jar build/stream40.jar build/fusionTest.jar
python3 evaluation/fusion_probe.py build/fusion40.jar build/probes.json
```
