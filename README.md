# CS323 Project 6 · G020

**最终提交为 [Relay40](relay40/)。** [查看 8 份 Java 源码](relay40/src/main/java/impl/) · [语法文件](relay40/Splc.g4) · [下载原始提交包](relay40/submission.zip) · [课程任务书](project6%28Chinese%29.pdf)

我们把 SPL 编译成 LLVM IR。读代码时先跟一个具体例子走完编译过程，再看编译器怎样决定哪些计算可以提前做、哪些必须保持原来的顺序。

## 第一次读代码

| 时间 | 看什么 | 看完能回答什么 |
| --- | --- | --- |
| 5 分钟 | [从绝对值开始](docs/代码导读.md#例一) | 一条 `if` 怎么变成 `icmp` 和 `select`？ |
| 10 分钟 | [跟踪一个循环](docs/代码导读.md#例二) | 为什么有两个 `phi`？输入 6 为什么要跑两种循环？ |
| 10 分钟 | [短路与数组边界](docs/代码导读.md#例三) | 下标走到 3 时，哪条指令阻止了越界读？ |
| 15 分钟 | [条件求和](docs/代码导读.md#例四)和[间隔递推](docs/代码导读.md#例五) | 什么时候能并行？证明失败时怎么恢复？ |

**准备上台**　打开[答辩提纲与追问](docs/答辩.md)。里面有 5 分钟讲解顺序、现场改输入的演示，以及实测数据的适用范围。

## 找到负责这件事的文件

| 文件 | 职责 | 建议先读 |
| --- | --- | --- |
| [IRGenerator.java](relay40/src/main/java/impl/IRGenerator.java) | 遍历语法树，连接各个优化 | [translate](relay40/src/main/java/impl/IRGenerator.java#L35)、[visitWhileStatement](relay40/src/main/java/impl/IRGenerator.java#L301) |
| [Types.java](relay40/src/main/java/impl/Types.java) | 表示整数、数组、结构体，以及值和地址 | [Operand](relay40/src/main/java/impl/Types.java#L17) |
| [FunctionBody.java](relay40/src/main/java/impl/FunctionBody.java) | 管理基本块、局部变量和分支汇合 | [choose](relay40/src/main/java/impl/FunctionBody.java#L27)、[enterLoop](relay40/src/main/java/impl/FunctionBody.java#L134) |
| [IntMath.java](relay40/src/main/java/impl/IntMath.java) | 常量计算、除法、取余、提取公因式 | [binary](relay40/src/main/java/impl/IntMath.java#L13) |
| [Loops.java](relay40/src/main/java/impl/Loops.java) | 分析计数器、展开循环、处理尾部 | [optimize](relay40/src/main/java/impl/Loops.java#L263)、[batch](relay40/src/main/java/impl/Loops.java#L322) |
| [Vectors.java](relay40/src/main/java/impl/Vectors.java) | 判断是否能向量化，处理依赖和规约 | [tryWidth](relay40/src/main/java/impl/Vectors.java#L122)、[checkDependencies](relay40/src/main/java/impl/Vectors.java#L393) |
| [VectorIR.java](relay40/src/main/java/impl/VectorIR.java) | 生成向量加载、重排和计算指令 | [addFour](relay40/src/main/java/impl/VectorIR.java#L47) |
| [StructArrays.java](relay40/src/main/java/impl/StructArrays.java) | 分析数组布局，记录写入值的范围 | [record 与 analyze](relay40/src/main/java/impl/StructArrays.java#L16) |

## 动手验证

在仓库根目录运行。只想看效果时可以直接打开 [SPL 示例](examples/) 和[实际生成的 IR](examples/ir/)，无需安装环境。

```bash
python3 build.py --check
```

此命令仅需要 Python 3.10+，核对原包哈希及全部 9 个提交文件。Windows 可用 `python` 替代 `python3`。

有 JDK 17+ 和 ANTLR 4.13.2 complete 时，可重新生成 5 份 IR。将路径改为本机的 JAR 位置。

```bash
export ANTLR_JAR=/usr/local/share/antlr/antlr.jar
python3 build.py --demo
```

Windows PowerShell 可执行以下两行。

```powershell
$env:ANTLR_JAR = 'C:\path\to\antlr-4.13.2-complete.jar'
python build.py --demo
```

课程 Linux 上另需 Bash、Make、clang-19 和 opt-19。以下命令使用临时目录安装当前源码，执行公开样例并核对 5 个演示的输出。

```bash
python3 build.py --test
```

[framework](framework/) 只保留课程驱动、词法、运行库和构建测试文件。构建从 [relay40](relay40/) 取语法和实现。生成的 JAR、ZIP 和 IR 写到 `build/`，不会覆盖归档包。提交范围共 **1,981 行有效代码**，去掉纯注释、保留空行共 1,997 行。

原始 ZIP 的 SHA-256 为 `c0ab2ea2e57d94365a65e772c1ce999008b1e1f9e4a27ce97fbf58849b4c7902`。重新打包可能改变时间戳，用 `--check` 核对原件。
