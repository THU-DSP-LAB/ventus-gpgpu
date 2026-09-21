# Ventus GPGPU verilator simulation environment

## Prerequisites

Required:
- [Verilator](https://verilator.org/guide/latest/install.html) version 5.034 recommended. (You may want to install [mold](https://github.com/rui314/mold) first)
- [spdlog](https://github.com/gabime/spdlog): `libVentusRTL.so` use this for logging
- [fmt](https://github.com/fmtlib/fmt) depended by `spdlog`

optional
- [mold](https://github.com/rui314/mold) for accelerating (verilated model) linking. If you want to use mold, install it before compiling verilator.
- [ccache](https://ccache.dev/)

```bash
sudo apt install verilator # check if version >=5.026
sudo apt install ccache mold libspdlog-dev libfmt-dev
```

## Usage - 中文
Jump to [English](#usage---english) version

### RTcore 仿真 PMU

设置 `VENTUS_RT_PMU_JSON=/绝对路径/rt-pmu.json` 后运行 with-cache Verilator，结束时写出
每个 SM 的 RTcore 计数；未设置时仅在日志中打印简要汇总。PMU 只在 C++ 仿真器中累计，
不向 RTL 添加寄存器，也不进入 DC 综合。`cycles` 的分母是复位结束后模拟器执行的正沿数，
`begin_time`/`end_time` 是 Verilator 时间单位；未运行 workload 的空闲周期也在分母内。

Node 的 0–4 桶按输入 scene 的四个 child ref 中有效项数分类；Primitive 数组顺序为
Triangle、Procedural、Other。`accept`/`result` 只在实际接收时加一；Primitive 输入读取
Verilator 父模块的握手线，输出由 Output→Idle 状态转移计数，避免读取被优化掉的子模块端口副本。
`*_credit_wait_cycles`
只在 Operand Fetch 有待发项且计算 Unit 均不 ready 时逐周期加一；
`*_output_held_cycles` 是结果有效但下游未接受的周期。不同原因的周期可能重叠，不应相加为
总停顿。`triangle_wait_all_procedural_cycles` 专门表示有 Triangle 待发且所有 Primitive
Unit 均被 Procedural 占用。计数器饱和于 64 位最大值，JSON 中的 `overflow` 标记溢出。

同一 JSON 还记录 Operand Fetch 的 request/response 按角色的握手和反压、等待 response 的
周期、统一 Memory 入口的请求握手、Result Commit 八种 offer 来源的握手/反压、Control
写入与完成数，以及 publication 的写请求、response、ACK 握手和等待。memory role 数组的
顺序为 RayState、Scene、Auxiliary、ResumeS3、ResumeS6、Other；Commit 来源数组顺序由
JSON 顶层 `commit_offer_order` 给出。`fetch_response_wait_cycles_by_role` 和
`publication_response_wait_cycles` 是该拍开始仍有未回包请求的周期数，不是延迟总和；
`*_outstanding_at_end`、`*_peak` 与 unmatched-response 数用于检查观测窗口和计数完整性。
候选 slab-pool 尚未实现，因此其逐来源竞争计数暂不适用于当前 RTL。

Schema 3 额外观察 RT memory 的地址局部性与延迟。`scene_read_requests`、
`scene_unique_lines` 和 `scene_reuse_distance_histogram` 只统计 Scene 角色的 Global read；
reuse distance 是同一 128 B cache line 两次引用之间隔了多少个 Scene 请求，并不是 LRU
stack distance。`scene_shadow_hits/misses` 用相同请求流离线维护 1/2/4/8/16/32 KiB 的候选
RT-only cache，配置由顶层 `scene_shadow_cache_configs` 给出。它是用于 DSE 的理想 LRU 模型，
不表示当前 RTL 已实现专用 RT cache。

`rt_l1d_*_by_role` 来自当前真实 `DataCachev2` 的 request classification；其中
`physical_requests` 是进入共享 L1D 的 RT 请求，`classification_events` 包含 replay，
`first_classification*` 标明每个 transaction 第一次被 cache pipeline 分类时是否已经是
replay/uncached。read/write hit/miss 保持与原生 L1D PMU 一致，只统计非 replay、cached
分类，因此计算命中率时应使用 hit+miss 自身作为分母，而不是直接使用 logical request 数。
`shared_shadow_*` 则在合流后的 RT+LSU 物理请求流上运行一个与当前 L1D 容量和相联度一致的
软件 LRU，用于估计两类流量相互驱逐的方向。两者必须分开解读：前者是 RTL 实际 hit/miss，
后者是替换策略简化后的分析结果。`logical_to_backend_latency_*` 测量 RTcore 请求被 Memory
Unit 接收到被后端接受的等待，`backend_response_latency_*` 测量后端接受到 response，
`end_to_end_response_latency_*` 测量两者总和；均按 memory role 给出 count/total/min/max 和
直方图。三个 mismatch 计数、`logical_request_queue_at_end` 与
`backend_observer_outstanding_at_end` 应在正常结束时为零，否则不能把延迟结果视为完整样本。

Schema 4 增加“只建目录、复用现有 operand slot 数据”的反事实模型，不给 RTL 增加独立
data array。目录覆盖 Scene 与 Auxiliary 两类只读 BVH 流量，并同时计算两种生命周期策略：
`active_only` 在 operand 被 Unit 接收时失效；`retain_until_overwrite` 继续使用寄存器中未被
覆盖的残留数据。命中必须由同一个物理 slot location 覆盖所需的全部 32 B sector，不能把
多个位置的零散 sector 拼成一笔命中；staged tail 因当前没有独立可寻址存储位置而不驻留。

模型假定一次本地 slot-to-slot copy 需要 3 拍且全 RTcore 共享 1 个复制端口，真实 memory
response 优先。`scene_directory_avoidable_memory_requests/bytes` 表示查目录时发现的候选命中，
其中源数据也可能在复制完成前被 issue 或 overwrite；因此评估无需额外反压即可实现的收益时，
应以 `scene_directory_local_copy_completed(_bytes)` 为保守值，并结合
`scene_directory_local_copy_canceled(_bytes)`、response conflict、queue peak 与
source-pin conflict 判断是否值得增加端口或 pin/stall。模型是 open-loop（顶层
`trace_feedback=false`）：它不会取消真实 RTL 访存，也不能直接给出加速比，只用于从同一条
执行 trace 估计可消除流量和新增本地端口压力。字节比例应以按真实 sector mask 累计的
`scene_directory_requested_memory_bytes` 为分母。Schema 3 的 ideal shadow cache 仍只统计
Scene，因此不能拿它的命中率直接与这个 Scene+Auxiliary 目录分母比较。

变更 C++ 统计公式或 `rt_pmu.hpp` 只会增量重编 C++；改变 `rt_pmu.vlt` 的观测信号集合需要
重新 Verilate 一次，但不会修改 Chisel/RTL，也不进入 DC 综合。之后只改运行时统计公式仍可
增量编译。`g++ -std=c++20 tests/test_rt_pmu.cpp -o /tmp/test-rt-pmu && /tmp/test-rt-pmu`
可运行分类、饱和计数、shadow cache、reuse 与精确 transaction 延迟测试。

长时 workload 可另设 `VENTUS_RT_PMU_SAMPLES_JSONL=/绝对路径/samples.jsonl` 和
`VENTUS_RT_PMU_INTERVAL_CYCLES=100000`。仿真器从复位后的 PMU 观测窗口开始，每达到
指定周期数就追加并立即刷盘一条 JSON 行；正常结束时还写最后一条不足整周期的快照。
每行是累计计数和当前 outstanding，不是该区间的增量；相邻两行相减可得到吞吐与停顿。
`workgroups_dispatched`/`workgroups_finished`、`shader_issued`、`l1d_requests`、各 Unit
accept/result、fetch request/response、Memory/Commit/publication 计数可帮助区分持续
推进和等待。外部 `timeout` 强制结束进程时，最后一个采样点之后的不足一个间隔可能丢失，
但已刷盘的 JSONL 保留；原有 `VENTUS_RT_PMU_JSON` 仍只在正常析构时生成。
两项环境变量缺一或间隔为零时不开启周期采样。快照只在 C++ 仿真器中实现，不进入综合。

此文件夹下的代码可分为三部分：

1. 生成`libVentusRTL.so`动态库，是对chisel硬件、物理内存、内核函数拆分模块（将内核函数拆分为线程块后提供给硬件）三部分的建模，可视为一个GPU板卡的仿真模型。
   对外暴露了一些C API供上层驱动调用（详见`ventus_rtlsim.h`）。
2. 一个驱动`libVentusRTL.so`的示例性质的迷你driver，通过读取`.metadata`与`.data`两种文件来生成测试用例，具有一个简陋的命令行接口。可通过`-f ventus_args.txt`来读取预定义的命令行参数，从而获悉测试用例配置。
3. `testcase/`文件夹给出了少量测试用例，包括相应的`ventus_args.txt`配置。   
   注意：`ventus_args.txt`本体必须与对应的`.metadata`、`.data`文件处于同一路径下，但可以软链接（`ln -s`）到其它位置。

注意：`.metadata`+`.data`文件作为测例的方式目前仅做兼容性保留，更加推荐使用完整的工具链驱动`libVentusRTL.so`来运行仿真，详见[ventus-env](https://github.com/THU-DSP-LAB/ventus-env)

代码构建：
1. `verilate.mk`用于构建`libVentusRTL.so`动态库，可独立工作
2. `Makefile`用于构建迷你driver可执行文件，它include了`verilate.mk`，从而可在需要时自动构建所需要的`libVentusRTL.so`
3. 两者都支持Debug（默认，`-O0 -g`）编译与Release（`-O2`）编译模式

```bash
# 构建libVentusRTL.so与mini driver，可直接运行仿真
# Debug构建与仿真，输出位于build/***/debug中
make -j run
# Release构建与仿真，输出位于build/***/release中
make RELEASE=1 -j run
# 查看所支持的命令行参数
./build/driver_example/release/sim-VentusRTL --help
# 手动启动仿真
./build/driver_example/release/sim-VentusRTL -f ventus_args.txt

# 仅构建libVentusRTL.so动态库，到build/libVentusRTL/***/libVentusRTL.so
make -f verilate.mk 
make -f verilate.mk RELEASE=1
```

迷你driver `sim-VentusRTL` 支持的命令行参数可用`--help`参数查看，常用的如下：
* `-f ventus_args.txt`读入写在指定文件中的命令行选项，与直接将文件内容作为命令行选项传递给可执行文件等价
* `--waveform`开启波形导出功能，导出的FST波形在`logs`目录下，可用gtkwave查看
* `--dump-mem 0x90001000,0x90001020`会在仿真结束后导出物理地址0x90001000 ≤ addr ≤ 0x90001020范围内的数据，每4字节一行，帮助验证执行结果的正确性
* 在`ventus_args.txt`中通常还会使用`--kernel`, `--sim-time-max`, `--dump-mem`等参数，参见仓库中已有的示例修改即可

如何新生成`.metadata`和`.data`测例文件：使用[完整工具链](https://github.com/THU-DSP-LAB/ventus-env)运行OpenCL程序时，POCL会自动导出此两文件。如果程序会运行kernel多次，则会导出一系列配对的`.metadata`和`.data`文件，需要按照正确的顺序编写ventus_args.txt。再次提示，推荐使用完整工具链运行新测例。

## Usage - English
跳转到[中文](#usage---中文)版本

The code in this folder is organized into three parts:

1. **`libVentusRTL.so` dynamic library**  
   This models three components: the Chisel hardware, physical memory, and kernel function decomposition (splitting kernel functions into thread blocks for hardware execution).
   It can be viewed as a simulation model of a GPU board.
   A set of C APIs is exposed for use by upper-level drivers (see `ventus_rtlsim.h`).

2. **Example driver for `libVentusRTL.so`** (mini driver)  
   A simple driver that loads `.metadata` and `.data` files to generate test cases.
   It has a basic command-line interface and can read predefined cmd arguments from file using `-f ventus_args.txt`.

3. **`testcase/` folder**  
   Contains a few sample test cases along with their corresponding `ventus_args.txt` configurations.
   Note: The `ventus_args.txt` file must be in the same directory as its `.metadata` and `.data` files (though symbolic links created with `ln -s` are allowed).

⚠️ **Important**: Using `.metadata` + `.data` files for test cases is only kept for compatibility. It is strongly recommended to use the full toolchain to drive `libVentusRTL.so` for simulation instead. See [ventus-env](https://github.com/THU-DSP-LAB/ventus-env).


### Build Instructions

1. `verilate.mk` builds the `libVentusRTL.so` library (can be used independently).
2. `Makefile` builds the mini driver executable. It includes `verilate.mk`, so the required `libVentusRTL.so` will be built automatically if missing.
3. Both support **Debug** (default, `-O0 -g`) and **Release** (`-O2`) build modes.

```bash
# Build libVentusRTL.so and the mini driver, then run simulation
# Debug build (outputs in build/***/debug)
make -j run

# Release build (outputs in build/***/release)
make RELEASE=1 -j run

# View supported command-line options
./build/driver_example/release/sim-VentusRTL --help

# Manually run simulation with arguments
./build/driver_example/release/sim-VentusRTL -f ventus_args.txt

# Build only libVentusRTL.so (output at build/libVentusRTL/***/libVentusRTL.so)
make -f verilate.mk
make -f verilate.mk RELEASE=1
```

### Mini Driver (`sim-VentusRTL`) Options

Run with `--help` to view all options. Commonly used ones include:

* `-f ventus_args.txt`
  Loads command-line options from the specified file (equivalent to passing the file contents directly as arguments).
* `--waveform`
  Enables waveform export. Generated FST files are placed in the `logs` directory and can be viewed with **gtkwave**.
* `--dump-mem 0x90001000,0x90001020`
  Dumps memory contents in the specified range (`0x90001000 ≤ addr ≤ 0x90001020`) after simulation. Data is printed in 4-byte lines to help verify correctness.

In `ventus_args.txt`, parameters such as `--kernel`, `--sim-time-max`, and `--dump-mem` are commonly used. Refer to existing examples in the repository for guidance.

### Generating New `.metadata` and `.data` Files

When running OpenCL programs with the [full toolchain](https://github.com/THU-DSP-LAB/ventus-env), POCL automatically exports `.metadata` and `.data` files.

* If a program launches multiple kernels, a series of `.metadata` and `.data` file pairs will be generated.
* These must be referenced in the correct order in `ventus_args.txt`.

🔑 Reminder: It is recommended to use the **full toolchain** to run new test cases instead of relying on `.metadata`/`.data` directly.
