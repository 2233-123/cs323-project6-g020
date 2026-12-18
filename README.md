# CS323 Project 6 · G020

这里保存小组的 SPL → LLVM IR 编译器、测试程序、测量数据和答辩笔记。**线上 AC 版在 [balanced](balanced/)，后续实验与它分目录保存。** 截止时间见[课程任务书](project6%28Chinese%29.pdf)。OJ 以最后一次成功的完整提交为准，全组共用提交额度。

**最新进展**　先读 [Relay40 实测与答辩](relay40/实测与答辩.md)。[最终 43 题复测](relay40/final.csv)中，固定 29 题的几何平均相对 Stream40 提高 5.64%，相对 Fusion40 提高 2.61%。原先队友优势最大的六题仍落后 8.03%。B04 三道近似程序保持之前的表现。21:24 线上暂估 30/50，40+ 有待验证。

[队友 Fusion40 分支复核](evaluation/fusion_review/README.md)包含同轮四版计时、两个复现程序和一个独立的试验补丁。原包与补丁版分开验证，未修改队友分支。

## 从哪里开始

| 版本 | 用途 | 资料 |
| --- | --- | --- |
| [balanced](balanced/) | 已通过 50/50 的基线，1,832 行 | [提交归档](measurements/balanced-1832-oj-20261218-1513.zip) · [答辩导读](balanced/答辩导读.md) |
| [relay40](relay40/) | 最新候选，1,981 行，未交 OJ | [源码包](relay40/submission.zip) · [答辩](relay40/实测与答辩.md) · [复测](复测说明.md#relay40) |
| [stream40](stream40/) | 本轮基线，1,978 行，未交 OJ | [源码包](stream40/submission.zip) · [答辩](stream40/实测与答辩.md) · [复测](复测说明.md#stream40) |
| [branch40](branch40/) | 中间候选，保留单侧耗尽时的回退 | [实验记录](branch40/实测与答辩.md) · [复测](复测说明.md#branch40) |
| [guard40](guard40/) | 上轮候选，1,984 行，未交 OJ | [源码包](guard40/submission.zip) · [答辩](guard40/实测与答辩.md) · [复测](复测说明.md#guard40) |
| [flow40](flow40/) | 首轮实验，1,980 行，未交 OJ | [源码包](flow40/submission.zip) · [回退和复测](flow40/实测与答辩.md) · [命令](复测说明.md#flow40) |
| [aligned40](aligned40/) | 直接对照，1,911 行，未交 OJ | [源码包](aligned40/submission.zip) · [答辩](aligned40/实测与答辩.md) · [复测](复测说明.md#aligned40) |
| [adaptive40](adaptive40/) | 在新增 10 题之前冻结的第一版，1,903 行 | [独立测试](measurements/adaptive-transfer.json) · [前缀回退及修正对照](measurements/aligned-prefix.json) |
| [zen40](zen40/) | 面向 x86 的候选，1,873 行 | [同机三版对照](zen40/硬件优化与答辩.md) |
| [shape40](shape40/) | 识别等价加法、步长与复制求和，1,866 行 | [推断、反证和复测](G020评测题型推断.md) |
| [goal40](goal40/) | 多变量选值、循环展开 | [实测](goal40/答辩与实测.md) |
| [peer](peer/) | 交接版源码与原题库 | [与历史版本的对照](队友版对比.md) |
| [combined](combined/) · [defense](defense/) | 高性能版及精简版，用于比较和入门 | [项目流程](项目流程.md) |

行数统计包括语法和提交范围内的 Java，有效行排除空行、纯注释。根目录 `submission.zip` 是早期历史包。**请按目录核对版本，勿直接提交根目录压缩包。**

## 在课程 Linux 环境复测

需要 JDK 17+、ANTLR 4.13.2 complete、LLVM 19（含 clang-19 和 opt-19）、Python 3.10+、Make 和 Bash。将 ANTLR_JAR 指向本机的 complete JAR，在仓库根目录执行。

```bash
export ANTLR_JAR=/usr/local/share/antlr/antlr.jar
python3 build.py balanced stream40 relay40 --test
python3 evaluation/verify_relay.py build/audit
python3 evaluation/compare_identical.py build/fixed29.json build/stream40.jar build/relay40.jar --suite all --only $(python3 evaluation/fixed29.py) --rounds 10
```

构建脚本从当前源码打包，使用临时框架，不动任何已归档的 ZIP。产物在 `build/`。如果机器不能使用逻辑核 3，给评测命令加 `--core` 指定可用核心。更多用例、目录说明和复现限制见[复测说明](复测说明.md)。

## 小组协作

开始前运行 `git pull --ff-only`，按改动开分支，保留 AC 与历史候选原样。新实验记录对照版本、题组、输入、硬件、计时轮数与错误。提交前检查 `git diff --cached`，不要推送本机配置、账户凭据、个人密钥和编译缓存。更改若影响原有样例，也要保留回退数据。

[题型对照交互图](G020评测题型对照.html)可下载后用浏览器打开。公开榜单不提供隐藏源码，B01–B05 的算法身份均未证实。
