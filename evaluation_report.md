# CS323 Project 6 编译器性能评估与本地评测体系报告

> 评测环境：WSL2 Ubuntu 24.04 (`x86_64`) · OpenJDK 21 · LLVM 19.1.1 (`opt-19` / `clang-19`) · ANTLR 4.13.2 · 单核绑定 `taskset -c 0` · 1 轮热身 + 10 轮交替执行 · `os.wait4` 精确子进程 CPU 时间（与官方 OJ 协议完全对齐）。

---

## 1. 本地完备评估体系（`bench/`）

为解决官方 5 个 Benchmark 隐藏、且原有 `testfile/shapes/` 过度偏向单函数局部一维数组微基准的问题，已在项目根目录下独立构建了不污染提交包的本地评估系统（完全隔离于 `testfile/src/main/java/impl/` 与 `make handin`）：

| 组件 | 路径 | 作用 |
| :--- | :--- | :--- |
| **OJ 同构主评估器** | [eval.py](peer/bench/eval.py) | 自动 `make build` → `Main --emit-ir` → `opt-19 -passes=verify` → `clang-19 -O0`；多输入正确性门控；单核 10 轮交替 `wait4` CPU 计时；捕获 `[P6-OPT]` 降级诊断；静态 IR 特征统计；可选 `clang -O2` 参考天花板；支持 `--save` 快照与 `--compare` 回归对比 |
| **Pass 消融分析器** | [ablation.py](peer/bench/ablation.py) | 通过环境变量开关逐一关闭 8 个核心 Pass，量化各优化在真实算法上的 ROI 与负优化 |
| **套件清单** | [manifest.json](peer/bench/manifest.json) | 统一管理 3 大测试层（30 个程序、80+ 组输入） |
| **Windows 快捷入口** | [run_eval.ps1](peer/bench/run_eval.ps1) | 在 PowerShell 下直接转发至 WSL Ubuntu 运行评测 |
| **基线数据快照** | [baseline.json](peer/bench/results/baseline.json) | 当前编译器的 10 轮完整基线，供后续优化逐次 `--compare` |

### 三层测试集结构
1. **Correctness 正确性红线层（6 题）**：[bench/suites/correctness/](peer/bench/suites/correctness) — 覆盖带符号取模外提、循环内调用含全局状态函数、循环携带数组别名依赖、短路逻辑副作用与越界保护、除模/幂/非 4 倍数尾循环边界、结构体按值传递语义。
2. **Macro 隐藏 Benchmark 代理层（12 题）**：[bench/suites/macro/](peer/bench/suites/macro) — 覆盖 12 类经典算法工作负载（`ijk`/`ikj` 矩阵乘、2D 卷积、递归快排、0-1 背包 DP、埃氏筛+数论+幂、Floyd-Warshall 图论、结构体粒子物理、数组参数 DSP 滤波、串行 LCG 哈希、递归归并排序、复杂分支状态机）。每题含多组小规模边界输入 + 校准至 `~80–240ms` 的低噪声性能输入（`CV` 基本在 `0.8%–2.7%`）。
3. **Shapes 既有微基准层（12 题）**：集成 [testfile/shapes/](testfile/shapes) 中全部带 C 参考的微基准，同时补全小规模 `n=17` 边界输入以防单输入掩盖 Bug。

### 常用命令
```powershell
# 全量评估（含 clang -O2 参考上限）并保存快照
.\bench\run_eval.ps1 --suite all --rounds 10 --with-o2 --save bench/results/current.json

# 与基线快照做逐项回归对比（Δ%）
.\bench\run_eval.ps1 --suite macro --rounds 10 --compare bench/results/baseline.json

# 仅跑正确性红线（修改代码后秒级验收）
.\bench\run_eval.ps1 --suite correctness --rounds 1

# Pass 级消融分析
wsl -d Ubuntu -- bash -lc "cd /mnt/d/Sustech/Compilers/Project6 && python3 bench/ablation.py --suite macro --rounds 3"
```

---

## 2. 当前编译器综合性能评估（10 轮单核实测）

> [!CAUTION]
> **当前版本存在 4 个已实测复现的严重正确性/验证 Bug（3 个 WA + 1 个 LLVM Verifier CE）**。由于 OJ 要求 **50/50 组正确性全过**才计性能分，**当前代码直接提交面临极高 0 分风险**，必须先修复再冲击性能排名。

### 2.1 三大套件总览

| 套件 | 通过率 | Geomean Speedup | Arith Mean | Min / Max | 模拟 OJ 基础分 | 备注 |
| :--- | :---: | :---: | :---: | :---: | :---: | :--- |
| **Correctness**（红线） | **4 / 6** | — | — | — | — | `c01`(WA), `c02`(WA) 失败 |
| **Macro**（隐藏代理） | **10 / 12** | **1.394x** | 1.447x | 0.967x / 2.332x | 32 / 40 (通过项) | `b05`(WA), `b12`(CE-VERIFY) 失败 |
| **Shapes**（既有微基准） | **11 / 12** | **2.179x** | 3.431x | 0.985x / 14.288x | 34 / 44 (通过项) | `n1_dot` 在 `n=17` 时 WA |

**关键对比结论**：在原有 `shapes` 微基准上看似高达 `2.18x`（均值 `3.43x`），但在贴近真实算法的多样化 `macro` 代理集上，真实泛化性能仅为 **`1.394x` 几何平均**，且存在 `< 1.0x`（0 分风险）的长尾题型（`b06_sieve_nt`: `0.967x`）。这直接印证了建立隐藏代理评估集的必要性。

### 2.2 Macro 隐藏代理集明细（10 轮交替，`taskset -c 0`）

| Benchmark | 工作负载类型 | 状态 | Mean Speedup | Base → Student | CV | OJ 基础分 | `clang -O2` 参考 | IR 诊断（`vec` / `div` / `ins`） |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: | :---: | :--- |
| `b02_matmul_ikj` | 2D 行流式矩阵乘 | PASS | **2.332x** | 237.1 → 101.7 ms | 0.8% | 4/4 | 8.58x | `vec=9 div=0 ins=302` |
| `b08_struct_physics` | 结构体数组+内联 | PASS | **1.727x** | 157.1 → 91.0 ms | 2.7% | 4/4 | 3.35x | `vec=0 div=2 ins=325` |
| `b10_lcg_hash_mix` | 串行除模哈希依赖 | PASS | **1.689x** | 150.8 → 89.3 ms | 5.5% | 4/4 | 2.67x | `vec=0 div=0 ins=89` |
| `b01_matmul_ijk` | 2D 跨步矩阵乘 | PASS | **1.652x** | 137.1 → 83.0 ms | 2.5% | 4/4 | 3.83x | `vec=0 div=0 ins=259` |
| `b03_conv2d` | 2D 3×3 全局卷积 | PASS | **1.549x** | 107.6 → 69.5 ms | 2.5% | 4/4 | 9.17x | `vec=0 div=0 ins=302` |
| `b04_quicksort` | 递归快排+数组传参 | PASS | **1.235x** | 125.6 → 101.8 ms | 3.7% | 4/4 | 1.59x | `vec=0 div=0 ins=159` |
| `b09_param_array_dsp` | 数组传参 5-tap DSP | PASS | **1.226x** | 149.6 → 122.1 ms | 1.4% | 4/4 | 1.75x | `vec=0 div=0 ins=360` |
| `b07_floyd_graph` | Floyd 图论三重 DP | PASS | **1.072x** | 130.3 → 121.5 ms | 2.1% | 2/4 | 2.49x | `vec=0 div=0 ins=329` |
| `b11_mergesort_rec` | 递归归并+全局数组 | PASS | **1.018x** | 128.1 → 125.8 ms | 1.8% | 2/4 | 1.95x | `vec=25 div=0 ins=346` |
| `b06_sieve_nt` | 埃氏筛+数论+`^`幂 | PASS | **0.967x** | 90.7 → 93.8 ms | 8.2% | **0/4** | 2.42x | `vec=5 div=0 ins=109` |
| `b05_dp_knapsack` | 0-1 背包倒序 DP | **WA** | — | — | — | 0/4 | — | `IvSr` 负号丢失（关闭 `IvSr` 后 `1.080x` PASS） |
| `b12_branch_fsm` | 状态机+短路+内联 | **CE** | — | — | — | 0/4 | — | `opt-19` 报错：PHI 前驱不匹配 |

### 2.3 Shapes 既有微基准明细

| Shape | 模式 | 状态 | Mean Speedup | Base → Student | `clang -O2` | IR 诊断 |
| :--- | :--- | :---: | :---: | :---: | :---: | :--- |
| `m1_clamp` | 条件夹逼向量化 | PASS | **14.288x** | 192.4 → 13.5 ms | 71.13x | `vec=29` |
| `m5_condadd` | 条件取模外提 | PASS | **8.864x** | 184.1 → 20.8 ms | 1.74x | `vec=0`（胜过 `-O2`） |
| `n5_select` | 常量乘向量化 | PASS | **3.073x** | 35.5 → 11.6 ms | 8.64x | `vec=29` |
| `m0_control` | 流式加 1 向量化 | PASS | **2.052x** | 24.6 → 12.0 ms | 6.25x | `vec=19` |
| `m3_shift` | 滑动窗口向量化 | PASS | **2.020x** | 28.7 → 14.2 ms | 7.13x | `vec=20` |
| `n2_matmul` | 64×64 矩阵乘 | PASS | **1.600x** | 8.2 → 5.1 ms | 3.06x | `vec=0` |
| `m2_maxred` | 最大值向量规约 | PASS | **1.430x** | 19.0 → 13.3 ms | 3.66x | `vec=25` |
| `n4_hash` | 串行 LCG 哈希 | PASS | **1.398x** | 44.4 → 31.8 ms | 1.16x | `vec=0`（胜过 `-O2`） |
| `r2_short` | 短内循环 (m=4) | PASS | **1.044x** | 2.0 → 1.9 ms | 1.32x | `vec=0`（版本保护生效） |
| `m4_stride` | 步长 2 拷贝 | PASS | **0.992x** | 26.3 → 26.5 ms | 6.30x | `vec=0` |
| `r1_short` | 短内循环 (m=4) | PASS | **0.985x** | 1.6 → 1.7 ms | 0.92x | `vec=0` |
| `n1_dot` | 点积取模 | **WA** | — | — | — | `n=17` 时差值 `1000003` |

---

## 3. 已实测复现的 4 个严重 Bug 根因

1. **`Inliner.inline()` 拆分基本块后未修复后继块 PHI 前驱标签 → LLVM Verifier CE**
   - **复现用例**：`b12_branch_fsm`（任何基本块内“小函数调用 + 短路 `&&`/`||`”组合均必现）。
   - **位置**：[Inliner.java](testfile/src/main/java/impl/Inliner.java#L159-L166)。
   - **根因**：将原块 `block` 在 `call` 处拆为 `block` + `cont`，但原 `block` 末尾终结指令移入 `cont` 后，**未将所有后继块 PHI 中的 `block` 替换为 `cont`**。而且因 `Inliner` 在 `level=0` 也会执行，导致 `IRGenerator` 全部降级失效并最终直接输出非法 IR。

2. **`IvSr.add()` 处理减法 `j - extra` 时丢失负号 → 静默 WA**
   - **复现用例**：`b05_dp_knapsack`（`expected 333, got 189`，关闭 `IvSr` 后立即 PASS）。
   - **位置**：[IvSr.java](testfile/src/main/java/impl/IvSr.java#L205-L223)。
   - **根因**：`add(left, right, -1)` 合并 `Aff` 时直接取 `left.extra != null ? left.extra : right.extra`，丢弃了 `sign = -1`，将 `dp[j - wi]` 错误改写为 `dp[j + wi]`。

3. **`Opt.hoistModAcc` 对带符号截断取余跨零变号不等价 → 静默 WA**
   - **复现用例**：`c01_signed_mod_hoist`（`expected 6, got -7`，差模数 `13`）及原有微基准 `n1_dot`（`n=17` 时 `expected 168640, got -831363`，差模数 `1000003`）。
   - **位置**：[Opt.java](testfile/src/main/java/impl/Opt.java#L783-L927)。
   - **根因**：截断取余 `srem` 仅在累计值与增量**始终同号（如均 ≥ 0 或均 ≤ 0）**时满足 `((s + t1) % m + t2) % m == (s + t1 + t2) % m`；正负交替跨零时结果会相差 `±m`。

4. **`Opt.localizeGlobals` 仅按静态调用次数 ≤ 1 局部化全局变量 → 静默 WA**
   - **复现用例**：`c02_global_in_loop_call`（`n=5` 时 `expected 39059/9664, got 38258/8137`）。
   - **位置**：[Opt.java](testfile/src/main/java/impl/Opt.java#L218-L238)。
   - **根因**：未检查非 `@main0` 函数的唯一静态调用点是否处于循环内或被多次执行的路径上；在循环中重复调用时，被局部化的全局变量每次调用都会被重置为 `0`。

---

## 4. Pass 级消融实验（Macro 套件 ROI 拆解）

通过 [ablation.py](peer/bench/ablation.py) 在 `macro` 套件（3 轮单核）上逐一禁用单个 Pass：

| Profile | 通过数 | Geomean (10 公共通过项) | 相对 `full` 变化 | 受影响最大的用例 |
| :--- | :---: | :---: | :---: | :--- |
| `full` | 10/12 | **1.381x** | +0.0% | 基准 |
| `no_ivsr` | **11/12** | **1.484x** | **+7.4%（当前为严重负优化！）** | `b07_floyd`: **+43%**, `b03_conv2d`: **+36%**, `b11_mergesort`: **+13%**, `b01`: -11% |
| `no_vunroll` | 10/12 | **1.407x** | **+1.8%** | `b06_sieve`: +6%, `b08`: +5%, `b10`: +5% |
| `no_hoist` | 10/12 | 1.387x | +0.4% | （在非密集取模负载下影响小） |
| `no_localg` | 10/12 | 1.377x | -0.3% | — |
| `no_ifconv` | 10/12 | 1.369x | -0.9% | `b06`: -7%, `b09`: -6%, `b07`: +6% |
| `no_vec` | 10/12 | 1.338x | **-3.2%** | `b02_matmul_ikj`: -14%, `b06_sieve`: -12% |
| `no_div` | 10/12 | 1.294x | **-6.3%** | `b10_lcg`: -31%, `b09_dsp`: -22%, **`b08_struct`: +11%** |
| `no_unroll` | 10/12 | 1.126x | **-18.5%（当前第一大主力）** | `b02`: -54%, `b01`: -52%, `b07`: -18%, `b03`: -13% |

---

## 5. 核心性能瓶颈诊断与优化优先级建议

### P0：立刻修复 4 个正确性/CE Bug（50/50 正确性生死线）
1. 修复 [Inliner.java](testfile/src/main/java/impl/Inliner.java) 拆块后的后继 PHI 前驱替换。
2. 修复 [IvSr.java](testfile/src/main/java/impl/IvSr.java) `add()` 对 `sign == -1` 时 `extra` 符号的处理（不支持负 `extra` 直接返回 `null` 或生成 `SUB`）。
3. 收紧 [Opt.java](testfile/src/main/java/impl/Opt.java) `hoistModAcc` 判定条件：要求初始值与每次增量 `t` **同号**（同非负或同非正），否则不做取模外提。
4. 收紧 [Opt.java](testfile/src/main/java/impl/Opt.java) `localizeGlobals`：仅允许在 `@main0` 中局部化，或验证唯一调用点不在任何循环内且调用链从 `@main0` 唯一无环到达。

### P1：立刻可收获 `+10% ~ +40%` 泛化提速的高 ROI 改进
1. **解决 `IvSr` / `unwalkPointers` 的 `-O0` 严重负优化（消融已证明立涨 `+7.4%` Geomean，单题最高 `+43%`）**
   - 根因：`IvSr` 改写了许多无法被 `Vectorize` 消费的指针（二维数组行指针、带偏移 `j-1/j+1` 指针、多偏移卷积指针），而 `unwalkPointers` 覆盖面太窄，导致残留大量步进 `phi ptr`，在 `clang -O0` 下每轮多出大量栈槽读写。
   - 方案：要么只在 `Vectorize` 内部/前驱按需生成步进指针（或让 `Vectorize` 直接识别索引 GEP），对标量循环不盲目保留 `phi ptr`；要么大幅增强 `unwalkPointers` 覆盖二维/偏移 GEP。
2. **2 的幂次常量除法/取模专项优化（修复 `b08_struct_physics` `-11%` 退化，并加速 `b03_conv2d` `v / 16`、`b04_quicksort` `(hi-lo)/2`、`b11_mergesort`）**
   - 当前 `strengthDiv` 对 `x / 2`、`x / 16`、`x / 64` 仍套用 64 位魔数乘法链（~9 条指令），而 x86-64 下有符号除 `2^k` 仅需 `ashr` + `lshr` + `add` + `ashr`（非负时仅 1 条 `lshr`/`ashr`！），代价低数倍。
3. **常数指数幂 `@__spl_pow(x, c)` 折叠/展开（修复 `b06_sieve_nt` `0.967x` 垫底问题）**
   - `b06_sieve_nt` 中 `(i % 7) ^ 3` 每次迭代都在调外部 C 函数 `@__spl_pow`，将小常量正整数指数直接展开为乘法链（`x*x*x`）可彻底消除调用开销。

### P2：突破中高端排名的核心能力扩展（追近 `clang -O2` 的 `2.5x–9x` 空间）
1. **扩大向量化覆盖率（当前 `macro` 仅 3/12 触发）**：
   - 支持**函数数组参数（`Param`）**与运行时 alias 检查（解锁 `b09_param_array_dsp` 等函数化代码）；
   - 支持**2D 滑动窗口多偏移读取**（解锁 `b03_conv2d`，`O2` 高达 `9.17x`）；
   - 支持**`if (a < b) dst[j] = a` 条件更新 + `min`/`max` 写回**（解锁 `b07_floyd_graph`）。
2. **跨基本块值编号（Dominator-tree GVN）+ 基于基址别名的 LICM & Load/Store 转发**：
   - 消除 `b08_struct_physics` 中同一 `bodies[i]` 重复计算基址与反复 Load/Store 字段（对结构体数组和 2D 数组在 `-O0` 下收益极大）。
   - 允许 LICM 外提对只读数组的不变量 Load（如矩阵乘、卷积中的外层索引元素）。
3. **调优循环展开与 `vunroll` 策略**：
   - 消融显示关闭 `vunroll`（`SPL_NO_VUNROLL=1`）整体反而提升 `+1.8%`，说明对向量循环继续 4x 展开在 `-O0` 下容易导致向量栈槽溢出，应将 `vunroll` 改为更保守（1x 或 2x）。
   - 支持倒序循环（`j >= wi; j = j - 1`）的 `Unroll`（当前 `Unroll` 只认 `slt`/`sgt`，不认 `sle`/`sge`，漏掉了 `b05_dp_knapsack` 和 `b06_sieve_nt` 的内层循环）。
