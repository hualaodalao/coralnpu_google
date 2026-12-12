# Hive DSA（Queen + WorkerBee + ForagerBee）集成到 SCore 的实施计划

- 工作仓库：`/Users/wangliutailong/Qoder_Proj/coralnpu_google`
- 工作分支：`feat/hive-dsa-integration`（自 `main` 建出，已快进到 `upstream/main` = `2b04f449`；`upstream` 指向 `https://github.com/google-coral/coralnpu.git`）
- 源侧仓库：`/Users/wangliutailong/Qoder_Proj/Chisel_Learn`（`src/queen`、`src/workerbee`、`src/foragerbee`）
- 源侧契约文档：`src/queen/doc/queenHarewareInterface.md`（第 3/5/8/10/13 章）、`src/queen/doc/queenISA.md`、`src/hive/doc/arch.md`
- 状态：S1–S9 完成。S9 冒烟测试在本机原生 Verilator 模型上通过（见 S9 执行记录）；容器内 `bazel test`、VC Static lint 与既有冒烟回归未执行。Queen 重写后按 S10 重新集成，验证状态见 S10

## 1. 目标与不变量

1. 在 CoralNPU 核上新增一个额外的 DSA 设备 **Hive = Queen + WorkerBee + ForagerBee**，按 RVV 的接入方式挂到 SCore：指令从派发口发出，操作数次拍送入，QRD 结果异步写回 GPR，非法指令精确 trap。
2. **RVV 原样保留**。RVV 的指令通道、寄存器读写、trap、ROB 写回、访存口、CSR 全部不改；Hive 是与它并列的第二路，两者互不经过对方。
3. Hive / WorkerBee / ForagerBee 的访存全部走各自的 TL-UL host master 口，不经过标量 LSU（`Lsu.scala` / `io.tlul_lsu`）。
4. 不带 `--enableHive` 的配置，产物逐字节不变。

### 1.1 名称对应

| Hive 架构文档（`arch.md` 1.3 / 3.2） | 本计划中的实现 |
| :--- | :--- |
| local CPU | CoralNPU 的 SCore + RVV |
| VPU | RVV（`RvvCore`），由 CPU 直接控制，不经 scheduler |
| 硬件 scheduler | Queen（`QueenTop`） |
| GEMM | WorkerBee（`Wb_WorkerBee`） |
| DMA | ForagerBee（`Fb_ForagerBee`） |
| NPU core 控制部分 | 本计划新增的 `HiveCore` |

`src/hive` 下目前只有文档，没有 RTL，所以 `HiveCore` 的装配需要在本仓库写（见 S2）。

## 2. 已核实的事实

### 2.1 Queen 的 CPU 侧接口

| 通路 | 形状 | 约束 |
| :--- | :--- | :--- |
| `inst` | `Vec(L, Decoupled(QueenIssue{pc, inst}))` | opcode custom-0（`0x0B`），合法性全由 Queen 判 |
| `regRead` | `Vec(2L, Valid(UInt(32.W)))` | 交织单向量 `regRead(2i)=rs1`、`regRead(2i+1)=rs2`；fire 次拍返回，只有 valid 没有 ready |
| `trap` | `Valid(QueenTrap{pc, inst, cause})` | 无 ready，只由前端驱动；只报程序序最早的非法 lane |
| `asyncRd` | `Decoupled(QueenAsyncRd{addr, data})` | 仅 QRD；严格按请求序，每拍至多一条 |
| `idle` / `irq` | `Output(Bool)` | `irq = faultIrq`，电平敏感 |
| `flushReq/Ack` | sys 级四相握手 | v1 悬空，flush 由 SCHED `RECOVER` / `QCTRL FLUSH` 触发；Queen 另有 `flushing` 状态输出，`HiveCore` 未引出 |
| `memAxi` | AXI4 master，地址 32 位、数据 256 位、id 4 位 | Queen 的唯一内存口：POLL_EQ / ATOMIC_RMW（4 字节，id 0）与 GEMM/DMA 命令环的写入和取指（32 字节包，id 9）；单拍 burst（`len=0`） |
| `eventApb` | APB3 从口 | 事件窗口的调试口；`HiveCore` 内 PSEL/PENABLE 接 0 |

- QWR/QCTRL 在 `inst.fire` 即退休；Queen 不提供退休端口（`queenHarewareInterface.md:227`）。
- `inst.fire` 不可撤销，V2 不支持投机接收（`queenHarewareInterface.md:782-794`）。
- Queen flush 期间 QRD 回 `0xdeadbeef` 而不是不回（`queenHarewareInterface.md:519`），所以等 QRD 的一方不会挂死。
- QueenTop 还有一个 `vpuCompletion` 输入；本次不把 VPU 接入 Queen，悬空处理（`QueenTop.scala:23`）。
- Queen 前端支持多 lane 同拍接收：lane 编号即程序序，不要求连续前缀，任一 lane 可在其它 lane 阻塞时单独 fire；同拍 fire 的 lane 合并成一个包（`queenHarewareInterface.md:80-106`）。所以 Hive 指令不进 `forceSlot0Only`，也不限制每周期条数，上限由 CPU 的 `instructionLanes` 决定。
- Queen 按目标 endpoint 独立给 ready：GEMM/DMA 看命令 ring 余量，SCHED 看 1 级暂存，QRD 另看顺序表余量。CPU 侧不需要替它做容量预估，直接握手即可。
- GEMM/DMA 指令不再由 Queen 直接派给设备，而是先写进内存里的命令环，遇到 RUN/QRD 边界才提交、取指、派发。环由软件用 SCHED 的 QWR1 打开：`0x70/0x71` Q_BASE_GEMM/DMA、`0x72/0x73` Q_CAP_GEMM/DMA（单位 32 字节包，范围 6..32）。复位后容量为 0，GEMM/DMA lane 的 ready 恒为 0，所以**程序里第一条 GEMM/DMA 指令之前必须先配置队列**。
- QRD 读错误时 Queen 以 `0xdeadbeef` 写回并报 kind=4 fault；QRD 的 rd=x0 不写回。SCHED 的 `IDLE`（`0x6C`）寄存器已删除，读它报 kind=4 fault。

### 2.2 DSA 侧访存接口（均为自定义 valid/ready 流，无 ID）

| 来源 | 通道 | 方向 | 请求字段 | 响应字段 | 数据位宽 | 顺序要求 |
| :--- | :--- | :--- | :--- | :--- | ---: | :--- |
| WorkerBee | `dmaA`、`dmaB` | 读 | `addr` | `data, err` | 256 | 按请求序返回 |
| WorkerBee | `dmaScaleA`、`dmaScaleB` | 读 | `addr` | `data, err` | 32 | 按请求序返回 |
| WorkerBee | `dmaC` | 写 | `addr, data, strb` | `err` | 256 | 按地址序提交 |
| WorkerBee | `dmaCScale` | 写 | `addr, data, strb` | `err` | 8 | 按地址序提交 |
| ForagerBee | 每端口 `rd` | 读 | `addr(40), len` | `data, sof, eof, err` | 256 | 一次一笔在途 |
| ForagerBee | 每端口 `wr` | 写 | `addr(40), len, data, strb, sof, eof` | `err` | 256 | `writeOutstandingDepth=1` |
| Queen | `memAxi` | 读 + 写 | `aw/ar{addr(32), id(4), len(8), size(3), burst(2)}`、`w{data(256), strb(32), last}` | `r{data, id, last, resp}`、`b{id, resp}` | 256 / 32 | 每通道最多 8 笔在途，各通道按地址拍顺序应答；ATOMIC_RMW 由 Queen 自己发读、写两笔，不依赖总线原子性 |

- WorkerBee 读写通道来自 `WorkerBeeDmaRdOnly` / `WorkerBeeDmaWrOnly`，位宽由 `WorkerBeeConfig` 决定（`aExtW=bExtW=256`，`cDmaExtW=256`）。
- ForagerBee 取 `ForagerBeeElaborate.scala:31-44` 的基线配置 `cfg`：`numPorts=2`、`queueDepth=4`、`tileSize=16`、`maxBurstLen=64`、`dataWidth=256`、`addressWidth=40`（case class 默认值）、`writeOutstandingDepth=1`。`ForagerBeeConfig` 的 case class 默认 `dataWidth=128` 不是基线。4KB 跨界是软件/桥的责任（`foragerbee/doc/spec.md:856`）。
- WorkerBee 的地址宽度是 32，且 `WorkerBeeConfig` 要求 `addrWidth <= 32`（`WorkerBeeConfig.scala:197`）。接到 40 位的 Hive 口时高位补零。
- 两个 DSA 都内嵌 `QueenDsaRegIf`，对 Queen 呈现 `cmd` / `resp` / `wrErr` / `completion` / `deviceIdle` / `flushReq/Ack`。
- DSA 访存与 CPU 访存之间没有硬件顺序保证，由软件 fence 保证。

### 2.3 CoralNPU 侧：RVV 现有的接入位置（只作参照，RVV 保持不变）

Hive 的接法是“照 RVV 的样子再并一路”，下表是 RVV 当前接入的位置，用来确定 Hive 对应的代码落点。**这些位置本身不为 RVV 做任何修改**；Hive 的改动一律是同文件内的并列新增，并用 `if (p.enableHive)` 包住（见 4.2）。

| 要照的事 | RVV 现在的位置 | Hive 对应新增 |
| :--- | :--- | :--- |
| 与 SCore 并列例化 | `hdl/chisel/src/coralnpu/Core.scala:52-55` | 同处并列例化 `HiveCore` |
| IO bundle | `rvv/RvvInterface.scala:88-130` | 新文件 `hive/HiveInterface.scala` |
| BlackBox 与 `addResource` | `rvv/RvvCore.scala:704-707`、`:798-975` | 新文件 `hive/HiveCore.scala` |
| SCore 送指令、rs、rob_tag | `scalar/SCore.scala:497-509` | `io.hive`（并列于 `io.rvvcore`） |
| 异步写 GPR 口的仲裁入口 | `scalar/SCore.scala:460` | `asyncRd` 加入同一仲裁器的输入列表 |
| trap 注入 FaultManager | `scalar/SCore.scala:177-186`、`scalar/FaultManager.scala:46` | 新增 `hive_fault` 入口 |
| 写回进 ROB | `scalar/SCore.scala:77-95`、`RetirementBuffer.scala:537`、`:626` | 新增 `writeDataHive` 端口 |
| opcode 分类与 undef 判定 | `scalar/Decode.scala:1479-1486` | `d.hive.valid` 并入 `decodedSignals` |
| 每拍可派的条数与 lane | 各 lane 独立握手（`Decode.scala:1104`） | Hive 逐 lane 接 `Dispatch.io.hive(i)`，不进 `forceSlot0Only` |
| CSR 等 ROB 空才派发 | `scalar/Decode.scala:775` | `hiveInterlock`（同形） |
| 派发互锁汇总 | `scalar/Decode.scala:760-780` | 互锁列表加一项 |
| 顶层 TL-UL host 口 | `Core.scala:44-46`，`tlParams` 在 `Parameters.scala:196-214` | `tlul_hive` |
| Bazel 生成目标与 flags | `hdl/chisel/src/coralnpu/BUILD:697-770`、`flags.bzl` | `HIVE_CORE_*` flags 与新目标 |
| SV 三处注册 | `hdl/verilog/rvv/design/BUILD:17`、`hdl/chisel/src/coralnpu/BUILD:126`、`RvvCore.scala:798` | `hdl/verilog/hive/BUILD`、`coralnpu_hive`、`HiveCore.scala` |

- custom-0 / custom-1 / custom-2（`0x0B` / `0x2B` / `0x5B`）目前均未占用，会落到 `undef`。RVV 用的是 `0x07` / `0x27` / `0x57` / `0x77`，与 custom-0 不重叠。
- RVV 的访存经过标量 `Lsu.scala` 的单口；Hive 不走这条路。

### 2.4 构建环境差异

| | Chisel_Learn | coralnpu_google |
| :--- | :--- | :--- |
| 构建 | sbt 1.10.1 | Bazel（rules_scala） |
| Chisel | 7.13.0 | 7.0.0-RC1 |
| 依赖 | WorkerBee/ForagerBee 使用 `src/utils/Stream` | 无 |

- `src/foragerbee/verilog*/Fb_ForagerBee.sv` 早于当前 `ForagerBee.scala`，缺少 `io_cmd_bits_*`、`io_completion`、`io_irq`、`io_flushReq`，接入前必须重新 elaborate。

### 2.5 测试环境与 ISS 比对

- 仓库有两套仿真测试入口：`tests/cocotb`（Verilator 驱动，含 `vme_test`、`dma` 等）和 `tests/uvm`。
- ISS 比对只在 UVM 环境里：`tests/uvm/common/cosim/` 下有一个 RVVI agent 把 RTL 的退休流水（pc、指令、rd 写值、访存）取出来，交给参考模型逐步比对。参考模型有两个：spike（带 `third_party/spike/0001`–`0010` 补丁，经 `//sw/coralnpu_sim:spike_cosim_dpi` 进程内调用）和 MPACT（`@coralnpu_mpact//sim/cosim`）。
- 参考模型不认识的指令会导致比对分叉。Zvt 的做法是给 spike 打补丁让它认识 `vtfmm` 等（`0009`、`0010`）。
- cocotb 测试不接 ISS 比对，所以 Hive 的冒烟测试放在 cocotb，不需要先改 spike。
- CoralNPU 的 TL-UL / AXI 地址宽度是 `axi2AddrBits = xlen = 32`（`Parameters.scala:190`），Hive 的 40 位地址需要单独一组参数（见 4.1）。

## 3. 决策记录

| # | 决策 | 结论 | 理由 |
| :--- | :--- | :--- | :--- |
| D1 | RTL 落地方式 | Chisel_Learn 用 sbt 出 SV，在 coralnpu_google 里做 BlackBox | 与 RVV 的接法一致；避开 Chisel 版本差和 `utils/Stream` 依赖 |
| D2 | GEMM master 口 | WorkerBee 每个流通道独占一个 TL-UL host 口，口间不复用 | 满带宽，按序性由「一通道一口」天然保证 |
| D3 | DMA / SCHED 口 | 同样每通道独占一口，SCHED 单独一口 | 与 D2 统一；polling/atomic 的按序与原子性不与数据流混用 |
| D4 | ATOMIC_RMW | 口上只出 Get 与 PutPartialData；**Core 顶层不做原子转换，按不支持处理**（S8 不转、不测） | Queen 的 `extAtomic=false`，ATOMIC_RMW 由它自己读后再写，总线上没有原子操作；软件不发相关命令就不会触发 |
| D5 | 派发约束（v2） | 非投机：Hive 指令不等 ROB 空，可在任意 lane 发出、同拍 4 条；发出后进 `HiveCmdQueue`（深 8），只有它之前的 ROB 条目全部退休才出队给 Queen；同拍最多 4 条 QRD 在途 | `inst.fire` 不可撤销，但 Queen 只需要在它成为最老指令时才看到它；ROB 空才派发会把每条 Hive 指令都变成全流水停顿 |
| D6 | VPU 与 Queen | 不接入；`vpuCompletion` 接常 invalid，`flushReq` 接常 0；`eventApb` 与两个设备的 APB 调试口接常量（PSEL=0 等） | 本次范围外，RVV 现状不变 |
| D7 | RVV 的地位 | 保留，作为与 Hive 并列的第一路；不为 Hive 修改 RVV 的任何行为 | Hive 架构中 VPU 由 CPU 直接控制，不经 scheduler |
| D8 | ForagerBee 位宽与地址 | 取 `ForagerBeeElaborate` 的基线配置：256 位数据、40 位地址 | 与 `arch.md:580`、`:588` 的批准基线一致 |
| D9 | 静态非法的 Hive 指令 | Decode 用 `coralnpu/hive/HiveEncoding.illegal` 复刻 `QueenDsaDecoder.trapCause` 里不依赖状态的规则，在 slot 0 产生 decode fault（mcause=2），不进 `HiveCmdQueue`；依赖状态的 emptyRun 仍由 Queen 报 | 指令进了队列后 Queen 要等它成为最老指令才看到它，此时后面的指令已经写了寄存器，trap 不再精确 |
| D10 | RUN 串行化 | RUN（funct3=3, cmd=9）只从 slot 0 单独发出；它在 ROB/队列期间（`hiveRunActive`）停住所有 lane | Queen 对 RUN 的回答可能是 trap，同上需要精确 |

## 4. 结构

```
                                   Core.scala
  ┌──────────┐    rvvcore    ┌──────────────────┐
  │  SCore   │──────────────▶│  RvvCore（不变）  │── rvv2lsu ──▶ Lsu.scala ──▶ tlul_lsu
  │          │               └──────────────────┘
  │  ROB/RF  │    hive       ┌────────────────────────── Core 外，新增 ─────────────────┐
  │          │──────────────▶│ HiveCore                                                  │
  └──────────┘◀──────────────│  ├─ Queen_QueenTop ─ gemm ──▶ Wb_WorkerBee                 │
                              │  │                ─ dma  ──▶ Fb_ForagerBee                │
                              │  └─ memAxi ── HiveAxiTlulBridge ──▶ tlul_hive[10]           │
                              └───────┬────────────────────────────────────────────────────┘
                                      │ 每通道一个 HiveTlulStreamBridge，口间不复用
                              ┌───────┴────────────────────────────────────────────────────┐
                              │ tlul_hive[0..10]  （11 个独立 TL-UL host master）           │
                              └────────────────────────────────────────────────────────────┘
```

### 4.1 master 口分配

顶层用 `tlul_hive: Vec(11, TLULHost2Device[NoUser, NoUser](p.hiveTlParams))`，下标固定：

| 下标 | 名称 | 方向 | DSA 侧位宽 | 来源 |
| :--- | :--- | :--- | ---: | :--- |
| 0 | `gemm_a` | 读 | 256 | WorkerBee `dmaA` |
| 1 | `gemm_b` | 读 | 256 | WorkerBee `dmaB` |
| 2 | `gemm_scale_a` | 读 | 32 | WorkerBee `dmaScaleA` |
| 3 | `gemm_scale_b` | 读 | 32 | WorkerBee `dmaScaleB` |
| 4 | `gemm_c` | 写 | 256 | WorkerBee `dmaC` |
| 5 | `gemm_c_scale` | 写 | 8 | WorkerBee `dmaCScale` |
| 6 | `dma0_rd` | 读 | 256 | ForagerBee port0 `rd` |
| 7 | `dma0_wr` | 写 | 256 | ForagerBee port0 `wr` |
| 8 | `dma1_rd` | 读 | 256 | ForagerBee port1 `rd` |
| 9 | `dma1_wr` | 写 | 256 | ForagerBee port1 `wr` |
| 10 | `mem` | 读 + 写 | 256 / 32 | Queen `memAxi`，经 `HiveAxiTlulBridge` |

- Hive 口的参数单独定义：`hiveTlParams = TLULParameters(dataBits = axi2DataBits, addrBits = 40, idBits = axi2IdBits)`，不改 `tlParams`。数据位宽沿用核的总线宽度（Queen 配置下 128），地址 40 位。
- 地址：ForagerBee 直接给 40 位；WorkerBee 的 32 位和 Queen 的 32 位在桥里高位补零。40 位地址空间里哪些范围有效由 SoC 译码决定，本计划不定义。
- 数据位宽适配：DSA 侧 256 在 128 位总线上拆成 2 拍；32 / 8 用 `PutPartialData` 的 mask 与对应 `size` 的 `Get`。Queen 内存口的 32 字节包同理拆拍，4 字节的轮询/原子访问是 `size=2` 的单笔。
- 每个口各自经一个 `TLUL2Axi` 转成独立 AXI master（地址 40 位），不进 `ExtArbiter`，不占其 source ID 位。
- 与 `arch.md` 的对应：0–5 是 GEMM 的本地读写口，6–9 是 DMA 的读/写两侧（按地址路由到 local 还是 system，`arch.md:550-562`），10 对应同步空间的原子访问。本计划只负责把这些口引到 Core 顶层；local interconnect、local SRAM 和路由表不在本次范围。

### 4.2 共享文件的改动清单与对 RVV 的影响

| 文件 | 改动 | 是否碰 RVV 逻辑 |
| :--- | :--- | :--- |
| `Parameters.scala` | 新增 `enableHive`、`hiveMasterPorts` | 否 |
| `Core.scala` | 新增 `--enableHive` 解析；`enableHive` 时例化 `HiveCore` + `HiveBusTop`；IO 新增 `tlul_hive`、`hive_irq` | 否 |
| `CoreTlul.scala`、`CoreAxi.scala` | `enableHive` 时透传 `tlul_hive`，每口一个 `TLUL2Axi` | 否 |
| `scalar/Decode.scala` | `DecodedInstruction.hive`、`hiveInterlock`、`hiveFault`、`undef` 的 `decodedSignals` 加项、`io.hive` 输出 | 只在 `decodedSignals` 追加一项，RVV 项不动；不进 `forceSlot0Only` |
| `scalar/SCore.scala` | `io.hive` 逐 lane 接线；QRD 的 `rob_tag` 先进先出表；`asyncRd` 加入 `mluDvuInputs` | `mluDvuInputs` 多一个输入，会改变仲裁器输入个数 |
| `scalar/FaultManager.scala` | per-lane fault bundle 新增 `hive` 项 | 否 |
| `RetirementBuffer.scala` | 新增 `isHiveQrd`、`writeDataHive` | 否 |
| `flags.bzl`、`BUILD` | 新增 Hive flags 与目标 | 否 |

- `mluDvuInputs` 的输入个数在 `enableHive` 时 +1；不带 `enableHive` 时长度不变，所以 RVV 配置的产物不变。
- 每个共享文件的改动完成后，以「不带 `--enableHive` 的 core / rvv / vme 三个 gen target 产物哈希不变」作为验收。

### 4.3 复用什么 / 自己写什么

| 部分 | 做法 |
| :--- | :--- |
| RVV 全部（`RvvCore`、`rvv/`、`hdl/verilog/rvv`） | 原样复用，不改 |
| Queen、WorkerBee、ForagerBee RTL | 复用，重新 elaborate 后以 SV 资源引入 |
| DSA 寄存器接口、completion、flush | 复用（已内嵌在两个 DSA 内） |
| BlackBox 写法、`addResource`、Bazel 注册 | 照 `RvvCore.scala` 与 `BUILD` 的 RVV 段落复用 |
| trap 注入、异步 GPR 写口仲裁 | 复用 FaultManager / SCore 现有机制，新增一个入口 |
| `HiveCoreIO`、`HiveCore` 装配 | 自己写 |
| `HiveTlulStreamBridge`、ForagerBee burst 拆并、SCHED 原子口 | 自己写 |
| SCore 派发互锁、QRD 的 ROB 写回 | 自己写 |
| 测试程序 | 自己写 |

## 5. Story

### S1 基线与 RTL 落位
- blockedBy：无
- covers：目标 4
- 任务：
  1. 在 Chisel_Learn 运行 `QueenElaborate` / `WorkerBeeElaborate` / `ForagerBeeElaborate`；ForagerBee 取 `ForagerBeeElaborate` 的基线配置 `cfg`（256 位数据、40 位地址，`verilog/` 目录）。
  2. 确认 `Fb_ForagerBee.sv` 含 `io_cmd_bits_*`、`io_completion`、`io_irq`、`io_flushReq`，且总线端口的 `addr` 为 40 位、`data` 为 256 位。
  3. 新建 `hdl/verilog/hive/{queen,workerbee,foragerbee}`，放入顶层及子模块 SV。
  4. 新建 `hdl/verilog/hive/BUILD`，`exports_files` 三个目录的 `*.sv`。
  5. `Parameters.scala` 增加嵌套的 `HiveParameters`（`p.hive.enable` 默认 false、`masterPorts=11`、`addrBits=40`）与 `def hiveTlParams`；`Core.scala` 参数解析增加 `--enableHive`。Hive 开关放在嵌套对象里而不是顶层 `var`，是因为 `EmitParametersHeader` 用反射遍历 `Parameters` 的 Int/Bool 字段，顶层 `var` 会让所有目标的 `*_parameters.h` 多一行 `KP_` 宏。
  6. `flags.bzl` 增加 `HIVE_CORE_MINI_AXI_COMMON_GEN_FLAGS` / `HIVE_CORE_MINI_AXI_VOPTS`。
  7. 验证不带 `--enableHive` 的既有 gen target（core / rvv / vme）产物哈希不变（SV 与 `*_parameters.h` 都比）。
- 验收边界：Bazel 能构建到新增 SV 资源；既有产物逐字节不变。
- 说明：不改任何 RTL 行为；`enableHive` 不依赖 `enableRvv`。
- 执行记录（已完成）：
  - 任务 5–6 之外，`CoreTlulCSR.scala` 三处集合初始化改用 `toSeq.map`：`Parameters` 新增 `HiveParameters` 字段后，`Array.tabulate` 的反射调用导致 Chisel 7 的产物不确定，改成 Seq 后恢复确定性。
  - 任务 7 的容器内 Bazel 构建与产物哈希比对尚未执行（本机 Docker 未运行）；本机 `bazel query` 能解析 `//hdl/verilog/hive:*` 的 73 个标签。

### S2 HiveCoreIO 与 HiveCore 装配
- blockedBy：S1
- covers：目标 1、2
- 任务：
  1. 新建 `hive/HiveInterface.scala`：`HiveIssue`、`HiveTrap`、`HiveAsyncRd`、`HiveCoreIO`（`inst`、`regRead`、`trap`、`asyncRd`、`idle`、`irq`、`flushReq/Ack`）。
  2. 新建 `hive/HiveCore.scala`：`Queen_QueenTop` / `Wb_WorkerBee` / `Fb_ForagerBee` 三个 `HasBlackBoxResource` BlackBox，按 gemm / dma 端口连线。
  3. 对外暴露 10 路流通道与 SCHED `memReq/memResp` 原始 bundle。
  4. `addResource` 按依赖顺序注册全部 SV。
  5. `vpuCompletion` 接常 invalid，`flushReq` 接常 0。
  6. 写装配测试：stub 接 cmd / resp，验证 QWR → QRD → `asyncRd` 与非法指令 trap。
- 验收边界：`HiveCore` 单独 elaborate 通过、lint 干净、装配测试通过。
- 说明：`QueenConfig.instructionLanes = 4`（与源侧默认一致）；SCore 驱动前 `p.instructionLanes` 个 lane，其余 lane 的 `valid` 与 `regRead.valid` 置 0。
- 执行记录（已完成，验证在 scratch 环境 Chisel 7.13.0 / firtool 1.149.0 下完成，不是仓库工具链版本）：
  - 三个黑盒列出 SV 模块的全部端口（Queen 221、WorkerBee 122、ForagerBee 96），与 SV 头逐项核对名称与方向一致。trace / events / timelines / faultIrq、设备 `io_irq` / status / perf / respForTracing 这些观测口不进 `HiveCoreIO`，在 `HiveCore` 内悬空；不省略的原因是 svsim 下 Verilator 把 `PINMISSING` 当错误。
  - `flushReq` 是 `HiveCore` 的输入端口（不是常 0），由 S8 的顶层接入；只有 `vpuCompletion` 接常 invalid。
  - SCHED 以 `Decoupled` 的 `sched.req` / `sched.rsp` 暴露，`req` 为 Queen 输出方向。
  - 流通道用 `HiveChan`（`valid` / `ready` / `payload`），与 SV 端口名 `io_dmaA_req_payload_addr` 对齐；`Decoupled` 会多一层 `bits_`。
  - `HiveCoreSpec` 三条用例通过：GEMM / DMA 端点 QWR1→QRD 回读、非法指令 trap 且端点状态不变、flush 被两个设备 ack 并释放。Verilator `-Wall` 0 错误，剩余告警全部位于 Chisel_Learn 生成的 SV 内。
  - `BUILD` 新增 `coralnpu_hive`（`chisel_library`，73 个 `resources`，顺序同 `addResource`）与 `coralnpu_hive_tests`（`chisel_test`）；本机 `bazel query` 可解析两者及全部 73 个资源标签。容器内构建与 VC Static lint 尚未执行。

### S3 HiveTlulStreamBridge（单通道）
- blockedBy：S1
- covers：目标 3
- 任务：
  1. 新建 `hive/HiveTlulStreamBridge.scala`：读（`addr → data, err`）与写（`addr, data, strb → err`）握手。
  2. 位宽适配：DSA 侧 8 / 32 / 256 对总线 128 / 256；地址入参 32 或 40，出参 40 位。
  3. 在途跟踪：每通道一口，`a_source` 取在途序号，D 通道按请求序出队。
  4. 错误映射：`d_error` → `err`；地址未对齐不发事务，直接回 `err`。
  5. 单元测试覆盖位宽矩阵、多在途按序、`strb`、error。
  6. 登记到 `BUILD`：`coralnpu_hive` 与 `coralnpu_hive_tests`。
- 验收边界：单元测试全绿，每通道响应序等于请求序。
- 说明：纯 Chisel，可与 S2 并行；burst 不在本 story。
- 执行记录：
  - `HiveTlulStreamBridge[RQ, RP](reqGen, rspGen, dsaAddrBits, dsaDataBits, tlP, isWrite, depth = 4)`，工厂 `read` / `write`；`desiredName` 为 `HiveTlulRdBridge` / `HiveTlulWrBridge`。
  - 每通道 `depth` 个 slot 按到达顺序排成环形队列，`source` 即 slot 下标，响应固定从队头 slot 出，因此总线 D 乱序不影响响应序。`depth` 须为 2 的幂且不超过 `1 << tlP.o`。
  - 宽度关系：DSA 字节数 ≥ 总线字节数时拆成连续 `beats` 个单拍事务（一拍一发，前一拍 D 返回后才发下一拍）；否则单个窄事务，`size = log2(dsaBytes)`，`mask` / `data` 按地址 lane 移位。读侧拼回 DSA 宽度。
  - 窄传输只能落在 dsaBytes 对齐的 lane 上（`laneOffset` 取值保证），未对齐到 dsaBytes 的请求不发事务，立即回 `err`；`err` 为各拍 `d_error` 的或。
  - 测试台 `Device` 为字节粒度模型，随机延迟 1–4 拍、可 D 乱序（LIFO）、可注入 error，并校验 A 通道协议（opcode、地址对齐、mask 范围、Get 的 mask 全 1）与事务数。
  - `HiveTlulStreamBridgeSpec` 五条用例通过：读宽度矩阵 6 组、写只改 `strb` 选中的字节 6 组、D 乱序仍按序、error / 未对齐只影响自身响应、slot 满即停收（深度 2、总线静默 6 拍）。与 `HiveCoreSpec` 合跑三轮均 8/8。
  - 测试发现并修掉桥内一处真实缺陷：宽写第二拍起 `mask` 曾恒为全 1，丢失 `strb`；现为 `strb >> (beat << beatOffset)`。
  - 测试台自身修掉两处：PutPartial 的 mask 第 i 位对应 beat 内 lane i（不是 `addr + i`）；`memory` 枚举的占位符写法把 `byteAt` 卷进 lambda。
  - `BUILD`：`coralnpu_hive` 加入 `HiveTlulStreamBridge.scala`，`coralnpu_hive_tests` 加入 `HiveTlulStreamBridgeSpec.scala`。
  - 验证均在 `/tmp/hive_diff_check`（Chisel 7.13.0 / firtool 1.149.0）完成，与仓库工具链（7.0.0-RC1 / 2.0.0）版本不同；七个变体 firtool 通过、Verilator `-Wall` 0 错误（仅 UNUSEDSIGNAL）。容器内 Bazel 构建与 VC Static lint 尚未执行。

### S4 ForagerBee burst 拆并与 master 口扇出
- blockedBy：S2、S3
- covers：目标 3、D2、D3
- 任务：
  1. 新建 `FbBurstSplitter`：`wr` 按 `len+1` 拆成逐拍写并带 `strb`；`rd` 按 `len` 发起并在 `rdData` 上回 `sof/eof`。
  2. 新建 `HiveBusTop`：10 路流通道各接一个 `HiveTlulStreamBridge`，按 4.1 的下表接到 `tlul_hive[0..9]`。
  3. 任何一路都不连到 `Lsu.scala` / `io.tlul_lsu` / `ExtArbiter`。
  4. 集成测试：多拍 burst、`len=0`、`maxBurstLen=64`、`sof/eof` 位置、40 位地址透传、256 位通道在 128 与 256 位总线上。
- 验收边界：10 个口各自独立出事务，口间无仲裁。
- 说明：本 story 留下标 10 给 S5。
- 执行记录（已完成，验证在 scratch 环境 Chisel 7.13.0 / firtool 1.149.0 下完成，不是仓库工具链版本）：
  - `FbBurstSplitter(addrBits, dataBits, tlP, depth)`：内含一个读桥和一个写桥，各占一个 TL-UL host 口。
    - 读：`req` 被接走时锁存 `addr` / `len+1`，按 `rdBase + i * 32` 逐拍送入读桥，在途不超过 `depth`；`rdData` 回包时按取走序号标 `sof` / `eof`，`data` / `err` 来自读桥。burst 进行中 `req.ready` 为低（一次只收一个）。
    - 写：每拍按 `strb` 原样送入写桥，桥与一个 eof 标记队列同步进出；eof 那拍的桥响应回来后拉起 `wrResp`，`err` 为本 burst 各拍的或，被取走后清零。`respPend` 期间不收下一拍，满足 `writeOutstandingDepth = 1`。
    - 写地址只在 `sof` 拍有效：拆分器在 `sof` 锁存基址并数拍，后续各拍地址为基址 + 拍序号 × 32，不使用 `payload.addr` / `len`。
  - `HiveBusTop(p)`：`tlul` 为 10 个 `TLULHost2Device`（`p.hiveTlParams`），口序常量在伴生对象里（`gemmAPort=0 … gemmCScalePort=5`，`dmaRdPort(i) = 6 + 2i`，`dmaWrPort(i) = 7 + 2i`）。GEMM 五路单通道各接一个桥（模块名带流名，如 `HiveTlulRdBridge_gemmA`），两路 DMA 各接一个 `FbBurstSplitter`。口间无仲裁、无共享，未触及 `Lsu` / `tlul_lsu` / `ExtArbiter`。
  - 每拍是单个 TL-UL 事务（≤ 32 字节），自然不跨 4 KiB，软件侧无需再拆。
  - S3 的测试台设备模型抽成 `HiveTlulDeviceModel`（测试源集），两个 spec 共用。
  - `HiveBusTopSpec` 两条用例：两路 DMA 各跑 `len` = 0/1/3/63/7/15/31 的读写 burst（含 40 位高地址、128 与 256 位总线、随机 strb、随机 valid/ready 间隔），并在各自口的一个 4 KiB 窗口注入总线 error，核对逐拍 `sof` / `eof` / `data` / `err`、每口事务数、写入内存；另一条让 10 个口同时各发一笔，核对事务只出现在自己的口上。
  - 测试发现并修掉拆分器一处真实缺陷：写路径原先把每拍的 `payload.addr` 直接透传给桥，导致整个 burst 都写到首拍地址上（总线 error 因此也报不出来）。现按协议由 `sof` 锁存基址。测试主机在非 `sof` 拍给出无意义地址以防回归。
  - 三个 spec 合跑三轮均 10/10（`HiveBusTopSpec` 2、`HiveTlulStreamBridgeSpec` 5、`HiveCoreSpec` 3）。`Split128/256`、`BusTop128/256` firtool 通过，Verilator `-Wall` 0 错误，告警均为 UNUSEDSIGNAL（未用的 TL-UL D 通道字段、写通道的 `len`、读口的写数据）。
  - `BUILD`：`coralnpu_hive` 加入 `FbBurstSplitter.scala`、`HiveBusTop.scala`，`coralnpu_hive_tests` 加入 `HiveBusTopSpec.scala`、`HiveTlulDeviceModel.scala`。
  - 容器内 Bazel 构建与 VC Static lint 尚未执行。

### S5 SCHED polling/atomic 口（Queen 重写后由 S10 取代，文件已删除）
- blockedBy：S4
- covers：目标 3、D4
- 任务：
  1. `QueenMemOp` 到 TL-UL 的映射：`READ` → Get，`ATOMIC_ADD/CLR/SET` → Arithmetic ADD / Logical AND / Logical OR；32 位地址高位补零到 40 位。
  2. 在途深度 8，无 ID：同一 `a_source` 发出，按 A 序消费 D。
  3. `memResp.ready` 恒 1；`d_error` → `error`。
  4. 非对齐地址不发起事务（由 Queen 侧先报 fault，桥只做兜底）。
  5. 集成测试：8 在途按序、三种原子操作、错误透传。
- 验收边界：`tlul_hive[10]` 独立出事务；不发原子命令时口上只有 Get。
- 说明：桥内的原子映射保留；Core 顶层不为 `tlul_hive[10]` 做原子转换，S8 / S9 不转换、不测试，平台上 `ATOMIC_RMW` 视为不支持（2026-11-26 用户决定）。
- 执行记录（已完成，验证在 scratch 环境 Chisel 7.13.0 / firtool 1.149.0 下完成，不是仓库工具链版本）：
  - 新增 `hive/HiveSchedTlulBridge.scala`：`HiveSchedMem` → 一个 `TLULHost2Device`。深度 8 的 `Queue` 保存 `op/address/operand/bad`，队列加总线上那笔合计不超过 8。
  - **一次只在总线上放一笔**（`busy` 寄存器，单一 `a_source=0`），比计划里的“同一 source 按 A 序消费 D”更严：不依赖器件保序，前一笔 ATOMIC 的 D 回来之后才发后一笔 POLL。
  - 操作码：Read → Get(4)；AtomicAdd → Arithmetic(2) param min(4)；AtomicSet → Logical(3) param OR(1)；AtomicClr → Logical(3) param AND(2)，操作数取反。Arithmetic/Logical 是 TileLink 编码，本仓库 `TLULOpcodesA` 没有这两个值，常量写在桥内。
  - 地址 32 位零扩展到 40 位；`size=2`，`mask`/`data` 按地址在 16/32 字节 beat 内的字节道移位；响应按 `a.fire` 时锁存的偏移取回 32 位。
  - 非对齐地址不发起事务，就地回 `error=1, data=0`；`d.error` 直通到 `rsp.error`。
  - `HiveBusTop` 增加 `io.sched`，接到 `tlul_hive[10]`，端口总数 11。
  - 本轮测试查出的 **RTL 缺陷（已修）**：
    1. `HiveSchedTlulBridge`：“有余量”只加在 `req.ready` 上，没加在 `enq.valid` 上。主机按握手语义保持 valid 等 ready，队列却只要不满就收，同一请求被入队两次、发出两笔 A。Queen 的 `QueenMemMaster` 正是保持 valid 到 ready，线上必现。现改为 `enq.valid := req.valid && room`。
    2. `FbBurstSplitter` 写通路同类隐患：`wrBridge.io.req.valid` 没带 `eofQ.io.enq.ready && !respPend`，桥的 `fire` 与 `wrBeat.ready` 不一致。ForagerBee 正常流程（等响应再发下一 burst）不会触发，现一并门控。此路径没有定向用例覆盖。
  - 测试侧修正（`HiveTlulDeviceModel` / spec）：
    - 设备模型原来按“循环开头 peek `d.ready`”判断 D 是否被取走，这个 peek 看到的是下一拍的队列头，D 会被多保持一拍。现在约定：先 `drive`（驱动 D），主机再 peek / poke，最后 `capture`（采样 A 和 D 握手），再 `clock.step()`。`HiveBusTopSpec` 与 `HiveSchedTlulBridgeSpec` 的循环都按此顺序。
    - 设备模型新增原子操作：操作数按地址所在字节道从整拍 `data` 中取出，响应的老值放回同一字节道。
  - `HiveSchedTlulBridgeSpec` 四条用例（128/256 位总线）：读与三种原子混合、总线停顿期间最多 8 笔在途且按序应答；只轮询时口上只有 Get；总线错误只出现在自己那笔响应上；非对齐地址不出事务。另校验器件内存与主机参考模型逐字一致。
  - 回归：`HiveSchedTlulBridgeSpec` 4 + `HiveBusTopSpec` 2 + `HiveTlulStreamBridgeSpec` 5 + `HiveCoreSpec` 3 = 14/14。
  - firtool 通过：`Sched128/256`、`BusTop128/256`、`Split128/256`。Verilator `-Wall` 0 错误，仅 UNUSEDSIGNAL。
  - `hdl/chisel/src/coralnpu/BUILD`：`coralnpu_hive.srcs` 加 `hive/HiveSchedTlulBridge.scala`，`coralnpu_hive_tests.srcs` 加 `hive/HiveSchedTlulBridgeSpec.scala`。
  - 容器内 Bazel 构建与 VC Static lint 尚未执行。

### S6 SCore 派发通道
- blockedBy：S2
- covers：目标 1、D5、D7
- 任务：
  1. `DecodedInstruction` 增加 `hive`，按 `b0001011` 分类；`hive.valid` 并入 `decodedSignals`。不加入 `forceSlot0Only`，不加入 `isJump`。
  2. 新增 `hiveInterlock`：`retirement_buffer_empty`、QRD 的 `rob_tag` 表未满；逐 lane 生成，同拍多 lane 可同时通过。
  3. `Dispatch` 输出 `io.hive`（`Vec(lanes, Decoupled)`）；SCore 逐 lane 接到 `hive.inst(i)`；`regRead(2i)`/`regRead(2i+1)` 接 `regfile.io.readData(i)` 的 rs1/rs2，未驱动 lane 置无效。
  4. Queen 的 `trap` 是与派发同拍的前端报告：按 `trap.bits.pc` 匹配到对应 lane，生成 `dispatch.io.hiveFault(i)`，经 `fault_manager.io.in.fault(i).hive` 注入（与 RVV 的 per-lane `rvv` fault 同路）。非法 lane 自身不 fire，其后的 lane 被 Queen 挡住。
  5. 让 Queen 的 lane ready 直接作为 `Dispatch.io.hive(i).ready`，不在 SCore 侧重做 ring / QRD 容量预估。
  6. 新建 `DispatchHiveInterlockTest`：ROB 非空不出队；两 lane 同拍各发一条 Hive 指令；QRD 表满时只有 QRD 被挡、QWR 仍可发；非法指令在对应 lane 报 fault。
- 验收边界：非法 Hive 指令在对应 ROB 项上精确 trap；合法 QWR 在 ROB 空时被发出；既有 `DispatchRvvInterlockTest` 与 `DispatchTest` 不回归。
- 说明：可与 S3/S4/S5 并行。
- 执行记录（已完成，验证在 scratch 环境 Chisel 7.13.0 / firtool 1.149.0 下完成，不是仓库工具链版本）：
  - 改动文件：`scalar/Decode.scala`、`scalar/FaultManager.scala`、`scalar/SCore.scala`、`scalar/DispatchTestUtils.scala`、`hive/HiveInterface.scala`、新建 `scalar/DispatchHiveInterlockTest.scala`、`BUILD`。
  - 译码（`Decode.scala`，全部在 `p.hive.enable` 内）：`DecodedInstruction.hive` 是一个 `Bool`，opcode `b0001011` 置位，并并入 `decodedSignals`，所以 custom-0 不再是 undef；`isHive()`；`readsRs1()` / `readsRs2()` 对 Hive 恒真（rs1、rs2 的含义由 Queen 解释），记分板因此覆盖 Hive 对前面指令的 RAW；`writesRd` 排除 Hive。不进 `forceSlot0Only`，不进 `isJump`。
  - 互锁：逐 lane 的 `hiveInterlock(i) = !isHive(i) || retirement_buffer_empty`，并入 `canDispatch(i)`，同拍各 lane 互不阻挡。**QRD 的 `rob_tag` 表满这一条本 story 没做**（任务 2、4 的后半）：在 Dispatch 层它就是 Queen 的 lane ready，表本身随 S7 一起做。
  - 接口：`Dispatch` 增加 `io.hive`（`Vec(lanes, Decoupled(HiveIssue))`）、`io.hiveTrap`（输入）、`io.hiveFault`（逐 lane 输出）。`HiveInterface.scala` 把 CPU 侧信号拆成 `HiveCpuIO`（`inst` / `regRead` / `trap` / `asyncRd`），`HiveCoreIO extends HiveCpuIO`，`HiveCore` 端口名不变。
  - SCore 接线：`io.hive`（`Flipped(HiveCpuIO)`）逐 lane 接 `dispatch.io.hive`；`regRead(2i)` / `regRead(2i+1)` 接 `regfile.io.readData(2i)` / `(2i+1)` 的 `valid` / `data`。时序依据：Regfile 的 `readData` 是寄存器输出，在 `rsRead.valid` 的下一拍有效，Queen 正是在 `inst.fire` 的下一拍采样。`io.hive.asyncRd` 本 story 不接（S7）。
  - 非法指令：`hiveFault(i) = io.hive(i).valid && trap.valid && trap.bits.pc === inst(i).addr[31:0]`，经 `fault_manager.io.in.fault(i).hive` 注入，mcause 2、mtval 取该 lane 的 inst、`decode = 1`。`trap.bits.inst` / `cause` 在 SCore 内不使用。Queen 的 trap 不并入 `dispatch.io.interlock`：trap 只在该 lane 被呈现期间有效，挂到 interlock 上会把这条指令永久挡住。
  - ROB：QWR / QCTRL 没有 rd，其 ROB 项是 `nonWritingInstr`，派发后即离开，与“QWR / QCTRL 在 `inst.fire` 时生效”一致。
  - elaborate 抓到并修掉一个接线错误：`regfile.io.readData` 是 `{valid, data}`，`regRead` 是 `Valid`（`{valid, bits}`），整包 `:=` 无法连接，改为逐字段赋值。Dispatch 级测试不例化 SCore，这类错误只有 SCore 级 elaborate 能发现。
  - 测试 `DispatchHiveInterlockSpec` 7 条：ROB 非空时 Hive 不出队、标量不受影响；两 lane 同拍各发一条、各带两个操作数；Queen 挡住的后 lane 不影响前 lane（用 `ready=0` 模拟 QRD 表满）；Hive 等同拍前 lane 写的寄存器；非法指令在呈现它的 lane 上报 fault；custom-0 在 Hive 开时属于 Hive、关时是 undef；FaultManager 把报告变成 mcause 2 的 trap（mepc 为该 lane 的 pc）。
  - 回归：`Dispatch*` 各 spec + `DecodeInstructionSpec` 19/19，Hive 套件 14/14。
  - D7（非 Hive 配置不变）：10 个配置（5 个 scalar、4 个 rvv、1 个 vme）base / head 各 elaborate 一遍，firtool 降到 HW IR 后逐模块比对，去掉 `sv.namehint` 与断言里的源码行号。结果：模块集合相同；除 `CoreTlulCSR`（dma 配置另有 `DmaCsr`）外全部逐行一致；这两个模块的差异只是同一组比较和或项的枚举顺序（操作数排序后逐条相等），来自 `CoreTlulCSR.scala` 里集合的枚举顺序，base 自己两次 elaborate 也会不同。
    - 逐行的 CHIRRTL 文本比对不能用：除了上面的枚举顺序，`!isHive()` 留下的 `eq(0,0)` 节点会让 `_T` 编号整体偏移，CHIRRTL 不折叠常量。
    - rvv / vme 配置在 scratch 的 firtool 下导不出 Verilog（`registers.svh`、`Aligner.sv` 重名），所以只比到 HW IR；`core_mini_axi` 另比了 Verilog，123 个文件里 122 个逐字一致，剩下的就是 `CoreTlulCSR.sv`。
  - Hive 开启时的 lint：`DispatchV2` 与 `SCore`（`SCore` 仅在 scratch 的 FIR 副本里把 `io.hive.asyncRd.ready` 接 0 后）firtool 通过，Verilator `-Wall` 0 错误，只有 UNUSEDSIGNAL / PINCONNECTEMPTY / EOFNEWLINE。
  - 未做 / 未验证：
    - `SCore.io.hive.asyncRd.ready` 未驱动，firtool 的初始化检查会报错，S7 接上写回后消除。
    - SCore 级的功能仿真：现有 harness 都不直接例化 SCore，SCore 里的接线（regRead 时序、fault 注入）要到 S9 的 cocotb 冒烟测试才有功能覆盖。
    - 容器内 Bazel 构建与 VC Static lint 尚未执行。

### S7 QRD 写回与退休
- blockedBy：S6
- covers：目标 1
- 任务：
  1. `RetirementBuffer` 增加 `isHiveQrd` 与 `writeDataHive`（`valid/w_valid/w_index/rob_tag/data`）。
  2. SCore：每条发出的 `rd != x0` QRD 把自己的 `rob_tag` 按程序序压入一张 4 深表（深度等于 Queen lane 数）；`asyncRd.fire` 时弹出队头 `rob_tag` 写 ROB，并把 `asyncRd` 加入 `mluDvuInputs` 仲裁进 regfile。
  3. `rdMark` 在 QRD 发出时置位，由 regfile 写口清除。
  4. 表满时 `hiveInterlock` 挡住新的 QRD，QWR/QCTRL 不受影响。
  5. `RetirementBufferSpec` 增加用例：QRD 项等 `writeDataHive` 才 ready、`rob_tag` 匹配才写对寄存器、同拍 4 条 QRD 按序写回。
  6. Dispatch 记分板测试：QRD 后读 `rd` 的指令被挡到写回。
- 验收边界：同拍 4 条 QRD 的读回值按序各进自己的 GPR，ROB 项随后退休；QRD 之前的 trap 不被越过。
- 执行记录：
  - 改动文件：新建 `hive/HiveQrdWriteback.scala`、新建 `hive/HiveQrdWritebackSpec.scala`、`scalar/Decode.scala`、`scalar/SCore.scala`、`scalar/DispatchTestUtils.scala`、`scalar/DispatchHiveInterlockTest.scala`、`hive/HiveInterface.scala`。**`RetirementBuffer.scala` 没有改**：没有 `isHiveQrd` / `writeDataHive`，也没有 `rob_tag` 表。
  - 为什么不加 `rob_tag` 表：Hive 指令只在 ROB 空时出队，未应答的 QRD 至多一组（4 条），且 WAW 被记分板挡住，所以一个 ROB 项在其生命周期内对应唯一的 QRD。这样 ROB 项不需要额外信息：rd 为 x0 的 QRD 是 `nonWritingInstr`，其余 QRD 的 ROB 项 `idx = rd`，在写回口上 `addr === idx` 时完成，与 DMU、FPU 的异步写回走同一条路（`mluDvuInputs` 多一路 `hiveQrd.io.rd`）。
  - `HiveQrdWriteback`：4 个表项，第 i 项给 lane i。QRD 出队时按 rd 登记；Queen 的 `asyncRd.addr` 就是它要写的寄存器号，与之相同的未应答项收下数据，随后经寄存器堆写口写出一次。
  - 读出错时 Queen 不给任何应答（见下），所以 **Queen 空闲（`idle`）时仍未应答的 QRD 就是被丢的那条，写 0 并完成 ROB 项**。读正确的 QRD 数据都原样写回，核不会挂死。
  - trap 之后（`trapRetired`）：表项清空；`stale` 记下还欠的应答数（未应答的 QRD，加上 trap 同拍刚发出的 QRD，Queen 那时可能已经收下）。`stale` 期间 Dispatch 不出 Hive 指令，`asyncRd` 到一条减一，减到 0 或 Queen 空闲时清除。否则这些迟到的写会清掉 trap 之后新指令设的记分板位。
  - `idle` 从 `HiveCoreIO` 挪进 `HiveCpuIO`（SCore 需要它，访存侧不需要）。
  - Decode：`hiveWritesRd()`（funct3 == 2 且 rd ≠ x0）并入记分板的 `writesRd`，所以 QRD 之后的读、写 `rd` 的指令被挡到写回。`rdMark` 在 QRD 出队那拍置位（`io.hiveQrd(i)`），由写口清除。Hive 出队条件增加 `!io.hiveStale`。
  - 验证（scratch 环境，Chisel 7.13.0 / firtool 1.149.0）：
    - `HiveQrdWritebackSpec` 4 条：每个应答变成一次写、写口有反压时等、Queen 不应答的读在 Queen 空闲后写 0、trap 后丢弃并吞掉还在路上的应答。其中反压那条抓到一个真 bug：表项原先按 `rd.valid` 而不是 `rd.fire` 释放，写口反压时数据会丢。
    - `DispatchHiveInterlockTest` 新增 2 条（QRD 置记分板位并挡住后续读写、`stale` 挡住 Hive 指令），`Dispatch*` + `DecodeInstructionSpec` 21/21；Hive 套件 18/18。
    - D7：同 S6 的 10 个配置，模块集合相同，只有 `CoreTlulCSR`（dma 配置另有 `DmaCsr`）因枚举顺序不同。`core_mini_axi` 的 Verilog 171 个文件里只有 `CoreTlulCSR.sv` 与 `SCore_Verification_Assert.sv` 不同，后者只是 `$error` 消息里的源码行号。
    - Hive 开启：`SCore` firtool 通过，Verilator `-Wall` 0 错误。
  - 限制与后续：
    - 出错的 QRD 要等 Queen 空闲（各设备都空）才完成，这期间核的退休停住。QueenTop 内部有 `rdError` 脉冲（每条出错的 QRD 一拍），但没有引到顶层；后续在 Chisel_Learn 侧把它引出，或给 `asyncRd` 加出错标志，就能立即完成，`stale` 计数也可以去掉。
    - trap 之后 Hive 指令要等迟到的应答被吞完（或 Queen 空闲）。
    - SCore 级功能仿真要到 S9 才有；容器内 Bazel 与 VC Static lint 未执行。

### S8 Core 顶层集成与 master 口引出
- blockedBy：S5、S7
- covers：目标 1–4
- 任务：
  1. `Core.scala` 在 RVV 旁边例化 `HiveCore` + `HiveBusTop`，接 `score.io.hive`；IO 增加 `tlul_hive`（Vec 11，`hiveTlParams`）与 `hive_irq`。
  2. `CoreTlul.scala`：`tlul_hive` 透传为独立于 `tl_host` 的 `tl_host_hive`；`CoreAxi.scala`：每口一个 `TLUL2Axi(hiveTlParams, …, addrBits=40, …)` 转成独立 AXI master（`AxiMasterIO` 地址 40 位）。
  3. SCore 的 `hive` IO 只含 CPU 侧四条通路，访存口全部在 Core 层接 `HiveBusTop`。
  4. `BUILD`：新增 `coralnpu_hive`（srcs + resources）、`hive_core_mini_axi_cc_library` 与 lint 目标。
  5. 核对 SV 三处注册齐全。
  6. 验证 emit 产物含 `Queen_QueenTop`、`Wb_WorkerBee`、`Fb_ForagerBee`，且 `RvvCore` 相关模块与端口不变；lint 干净；非 Hive 配置产物哈希不变。
- 验收边界：`bazel build` Hive 配置的 core 通过，lint 无错误。
- 说明：`enableRvv` 与 `enableHive` 可任意组合。
- 执行记录（S8）：
  - 改动文件：`Core.scala`、`CoreAxi.scala`、`CoreTlul.scala`、`src/coralnpu/BUILD`（新增 `hive_core_mini_tlul_cc_library`、`hive_core_mini_axi_cc_library`、`hive_core_mini_tlul_verilog`、`hive_core_mini_axi_cc_library_lint`）。生成参数 `HIVE_CORE_MINI_AXI_COMMON_GEN_FLAGS` / `HIVE_CORE_MINI_AXI_VOPTS` 在 `flags.bzl`（S1 已加），等于 RVV 的参数加 `--enableHive=True`。
  - `Core`：在 RVV 旁例化 `HiveCore` + `HiveBusTop`；IO 增加 `tlul_hive`（Vec 11）、`hive_irq`、`hive_busy`（= `!hive.io.idle`）。`hive.io.fault` 不接，软件通过 SCHED 寄存器读错误状态。
  - **计划外新增**：`CoreAxi` 的时钟门控 `cg.io.enable` 增加 `hive_busy`。Hive 与 LSU 一样跑在门控后的 core clock 上，不加这一项则 WFI + `csr.cg` 会在 Hive 还在跑时把时钟关掉，Hive 永远停住。
  - `hive.io.flushReq` 恒 0：系统级 flush（软复位、haltreq）不通知 Hive，留给后续。
  - AXI 版：每口一个 `CoreDomainTlulBridge(hiveTlP, maxOutstanding = p.tlul2AxiMaxReadTx)` + `TLUL2Axi(hiveTlP, axi2DataBits, p.hive.addrBits, …)`，输出 `io.axi_hive_master[i]`（`AxiMasterIO(addrBits=40, dataBits=axi2DataBits)`），经 `GateDecoupled(axiEnable)` 后直接出顶层，不进 `ExtArbiter`，只访问外部存储器。
  - TL-UL 版：`CoreTlul` 内部仍是 `CoreAxi`，11 个 AXI master 各自经 `Axi2TLUL(hiveTlParams, …)` 转回 `io.tl_host_hive[i]`（与 `tl_host` 相同的往返方式）。
  - `TLUL2Axi` 只处理 Get/Put：Core 顶层不做 atomic 转换，`tlul_hive[10]`（SCHED）上的 ATOMIC 不会被执行；`HiveSchedTlulBridge` 保留 Arithmetic/Logical opcode 映射，软件只发 POLL。
  - 位宽：Hive 配置下 Core 侧数据通路为 128 位（`axi2DataBits`），ForagerBee 256 位 DSA beat 由 `FbBurstSplitter` 拆成 2 拍；地址 40 位。
  - `hive_irq` 只到 `Core` 层，`CoreAxi`/`CoreTlul` 顶层未引出（RVV 的 irq 同样未引出）。
  - 验证（均在 `/tmp/hive_diff_check` 的 sbt 环境下，Chisel 7.13 / firtool 1.149）：
    - 三个配置 elaborate 并降到 Verilog：`HiveCoreMiniAxi`（RVV+Hive，366 个文件）、`HiveCoreMiniTlul`（382）、`CoreMiniAxi`（scalar+Hive，234）。
    - 顶层端口：`HiveCoreMiniAxi` 有 11 组 `io_axi_hive_master_*`（地址 40 位、数据 128 位）与 `io_hive_busy`；`HiveCoreMiniTlul` 有 11 组 `io_tl_host_hive_*`。
    - Verilator 5.050 lint（生成文件 + `hdl/verilog/hive` + SRAM/ClockGate/RstSync，RVV 内部文件不展开）：三个配置均 0 错误；新模块（`HiveCore`、`HiveBusTop`、`HiveQrdWriteback`、`HiveSchedTlulBridge`、`FbBurstSplitter`、`HiveTlulRd/WrBridge`、`CoreDomainTlulBridge`）无告警。剩余告警来自 FPnew/RVV 源文件或 WorkerBee 自身（例如 `Wb_WbWorker.sv` 的 `pes_10_0.reset` 同时被当同步/异步复位）。
    - D7：10 个非 Hive 配置与基线逐模块比较，只有 `CoreTlulCSR`（dma 配置另有 `DmaCsr`）不同，均为 S1/S3 的改动。
    - Hive 配置 vs 纯 RVV 配置：RVV 相关模块逐模块一致；有差异的只有 `DispatchV2`、`FRegfile`、`FaultManager`、`RvvCoreShim`、`SCore` 与新增的 Hive 模块。
    - SV 三处注册：73 个 Hive SV 文件在 `hdl/verilog/hive/BUILD`、chisel `BUILD` resources、`HiveCore.scala` 的 `addResource` 三处一致。
  - 未验证：容器内 Bazel build 与 VC Static lint 未执行；lint 没有覆盖 RVV 内部文件；系统级 flush 行为、WFI 时钟门控的时序都只做了代码审查，没有仿真。

### S9 端到端冒烟测试
- blockedBy：S8
- covers：目标 1–4
- 任务：
  1. QWR 配置 → QRD 读回校验 → ForagerBee memcpy RUN → 轮询设备 STATUS → 比较内存（SCHED IDLE 经 QRD 读恒为 0，见 S9 记录 H-1）。
  2. WorkerBee 小尺寸 INT8 GEMM，与 C 参考模型比对。
  3. 非法 Hive 指令触发 illegal-instruction trap；QRD 读非法地址触发 fault/irq。
  4. 确认 DSA 事务只出现在 `tlul_hive[*]`，`tlul_lsu` 上没有。
  5. 在同时开 RVV + Hive 的配置上跑一条向量指令序列与一条 Hive 序列，确认两路互不影响。
  6. 跑既有 rvv / vme 冒烟测试确认无回归。
- 验收边界：上述用例通过，既有冒烟不回归。
- 说明：本 story 用 cocotb（`tests/cocotb`），不经过 ISS 比对。若以后要把用例放进 UVM 环境，需要先给 spike 打 custom-0 的补丁或在该用例上关 cosim（见 2.5）。
- 执行记录（2026-11-27，本机原生 Verilator 5.050 模型 + cocotb 2.1.0，冒烟通过）：
  - 新增 `tests/cocotb/hive/hive_isa.h`：QWR1/QWR2/QRD/QCTRL 的 `.word` 宏（操作数走 t0/t1）、端点与 SCHED/设备寄存器槽位常量、记录 mcause/mepc 的 trap handler（mepc+4 后 mret，trap 不会藏在测试循环里）。寄存器地址是指令立即数，宏参数必须是编译期常量，常量不带 `u` 后缀。
  - 新增 `tests/cocotb/hive/hive_smoke_test.cc`，一次运行覆盖任务 1–5，结果写进 `.data` 段的 `hive_results`：
    1. SCHED IDLE/FAULT_VALID 复位值；QWR1/QWR2 写 + QRD 回读。
    2. ForagerBee 512 字节 copy，轮询 DMA STATUS 等 idle。
    3. 三条非法编码（funct3=4、对 SCHED 发 RUN、QWR2 regBase=63），期望 mcause=2。
    4. QRD 读保留槽 0x100，期望 fault kind=4 / endpoint=DMA；写 FAULT_CLEAR 恢复。
    5. 故障恢复后第二次 copy（256 字节），用 QCTRL FENCE 等完成。
    6. WorkerBee INT8×INT8→INT32 GEMM 8×16×32（B 以转置形式给）。
    7. 同一程序里跑 RVV `vle8/vadd.vv/vse8`。
  - 新增 `tests/cocotb/hive/hive_smoke_test.py`：11 个 `io_axi_hive_master_*` 各挂一个 AXI slave 模型，直接读写 testbench 的外部内存；预填源数据并与 numpy GEMM 参考比对；断言 copy/GEMM 结果、trap 计数、fault 寄存器、RVV 结果，以及**程序运行期间 core master 口上 AR/AW 握手数为 0**、Hive master 口上有读写流量且无越界（任务 4）。
  - 新增 `tests/cocotb/hive/BUILD`：`hive_smoke_test`（`coralnpu_v2_binary`）、`hive_core_mini_axi_model`（`HiveCoreMiniAxi` 的 Verilator 模型）、`hive_smoke_cocotb_test`（`coralflow_test`，仅 `verilator` target；`HiveCoreMiniAxi` 不在 `_TOPLEVEL_MODELS` 里，所以显式传 `verilator_model`）。
  - 仿真环境（scratch，不在仓库内）：模型由 `/tmp/hive_sim/build_model.sh` 按 `rules/coco_tb.bzl` 的方式原生编出，SV 取自 `/tmp/hive_diff_check/sv8`（`HiveCoreMiniAxi`），ELF 由 `/tmp/hive_sim/build_elf.sh` 用仓库链接脚本与 CRT 编出；运行脚本 `/tmp/hive_sim/run_smoke.sh`。与仓库标准的差异：
    - 本机 venv 是 cocotb 2.1.0（仓库钉 2.0.0），`coralnpu_test_utils.core_mini_axi_interface` 里的 `set_x` 在 2.1 下对 `PackedObject` 报类型错，用 `/tmp/hive_sim/sitecustomize.py` 在进程内打补丁绕过，仓库工具未改。
    - 本机 gcc 没有 newlib，`build_elf.sh` 用 `rv32imf_zve32x_zicsr_zifencei` 多库并跳过 `coralnpu_gloss.cc`；仓库 `BUILD` 里的标准目标没有跑过。
    - 之前记录的终端安全软件 SIGKILL 阻塞已不再出现，同样的模型与脚本可以直接运行；没有做任何绕过。
  - 结果（912 周期，`hive_smoke_test` PASS，日志 `/tmp/hive_sim/run10.log`）：
    1. QRD 回读 QWR1/QWR2 的 shadow 寄存器正确（shape=0x200、src=0x20001000、dst=0x20002000、ctrl=0xCC8）。
    2. ForagerBee 512 字节 copy：轮询 STATUS 6 次回到 idle，目的数据逐字节一致，len 之后仍为 0xEE，源未被改写。
    3. 三条非法编码都同步 trap，mcause=2，trap 计数恰为 3。
    4. QRD 读保留槽 0x100：不写回、异步上报 fault valid=1 / kind=4 / endpoint=DMA；写 FAULT_CLEAR 后清零。
    5. 故障恢复后第二次 copy（256 字节）用 QCTRL FENCE 等完成，数据一致。
    6. WorkerBee INT8×INT8→INT32 GEMM 8×16×32 与 numpy 参考逐元素一致，err=0。
    7. 同一程序里的 RVV `vle8/vadd.vv/vse8` 结果正确（sum=1720）。
    8. DSA 流量只走 Hive master：程序运行期间 core master 口 AR/AW 握手数为 0；Hive master 上读 96 beat、写 80 beat（DMA 768 字节 + GEMM 512 字节），无越界。
  - 调试过程中改掉的都是用例侧问题（RTL 未改）：
    - `hive_isa.h` 的 QWR/QCTRL 宏把操作数编码在 x10/x11，而数值放在 t0/t1，Queen 读到全 0；改为 rs1=t0/rs2=t1。
    - `HiveMasterMemory` 的 R/B 通道没有回 id，所有 TL-UL D 响应 source 都是 0，`HiveTlulStreamBridge` 只有 slot 0 能清 `pending`，第 2 个 slot 起读请求永远不返回；改为回显 AR/AW 的 id。
    - 同一模型把 16 位 WSTRB（每字节 1 bit）按 16 字节解析，只有 2 个字节落盘；改为按 bit 取 lane。
  - **记录的 Hive 内部问题（Chisel_Learn 侧，未修改）**：
    - H-1 `QueenSchedCtrl`：经 QRD 读 SCHED IDLE（0x6C）恒为 0。`io.idle := !active` 把正在执行的那条 QRD 自身算作 active，所以任何时刻读到的都是 0；其参考模型（`QueenSchedCtrlSpec.scala:135`）算法相同，单元测试对齐但功能上不可用。软件不能靠 QRD 轮询 IDLE，只能用设备 STATUS 或 QCTRL FENCE。冒烟测试保留这几条 SCHED 读（只验证不触发 fault），改用 `HiveCore.io_idle` 断言空闲。Queen 重写后 `IDLE` 寄存器已删除（S10），冒烟测试不再读它。
  - 集成侧已知未接线项：`Core.scala` 没有消费 `HiveCore.io.fault`（fault 的 kind/endpoint/code），fault 目前只能通过 SCHED 寄存器读取；`hive.io.flushReq` 固定为 0。是否引到 SoC 属于新增设计，待定。
  - 未验证：
    - 任务 6（既有 rvv / vme 冒烟回归）没有跑：本机没有 Bazel，既有用例的 ELF 没有原生构建路径；只由第 7 步在 Hive 模型上覆盖了一条 RVV 序列。
    - 容器内 `bazel test //tests/cocotb/hive:hive_smoke_cocotb_test`、VC Static lint 没有跑。
    - 只有 `verilator` target 跑过；`HiveCoreMini`（TL-UL 顶层）没有仿真。

### S10 Queen 重写后的重新集成
- blockedBy：S9
- covers：目标 1、3，D3、D4、D9
- 任务：
  1. SV 产物：`hdl/verilog/hive/{queen,workerbee,foragerbee}` 换成 Chisel_Learn 当前版本，`hdl/verilog/hive/BUILD` 与 `QueenTopBox` 的资源列表按 `filelist.f` 的依赖顺序重排。
  2. 接口：`HiveCoreIO.sched`（`memReq/memResp`）换成 `memAxi`（`HiveMemAxi`）；`HiveCore`、`HiveBusTop`、`Core.scala` 同步。
  3. `HiveSchedTlulBridge` 换成 `HiveAxiTlulBridge`：读写各 8 个 slot，slot 下标即 TL source；每通道按地址拍顺序应答；32 字节包拆成连续 beat，4 字节访问落在自己的字节道上；总线错误只反映在该请求自己的响应上（`resp=2`）。
  4. APB：Queen 的 `eventApb` 与两个设备的 `io_apb_*` 调试口在 `HiveCore` 内接常量。
  5. `HiveEncoding.illegal` 同步新解码器：`schedOnly = cmd==10`，`gemmDmaOnly = cmd ∈ {0,6,8,9}`；`HiveQrdWriteback` 的说明改为当前行为。
  6. 测试：`HiveAxiTlulBridgeSpec`（新）、`HiveBusTopSpec`、`HiveCoreSpec`（加内存模型、队列配置、未配置不接收）；`hive_isa.h` 增加队列寄存器与 `hive_open_queues`，冒烟与 qwr4 测试先开队列，冒烟测试去掉 SCHED `IDLE` 读，改查队列寄存器回读与读错误哨兵 `0xDEADBEEF`。
- 执行记录：
  - 代码改动已完成，均未提交。
  - 验证（2026-12-12，scratch 环境 Chisel 7.13.0，不是仓库工具链版本）：
    - `HiveCoreSpec` 4、`HiveBusTopSpec` 2、`HiveAxiTlulBridgeSpec` 2、`HiveTlulStreamBridgeSpec` 4、`HiveQrdWritebackSpec` 4，共 17 个通过。
    - `DispatchHiveInterlockSpec` / `HiveCmdQueueSpec` 共 18 个通过。其中 “the custom-0 opcode belongs to Hive” 的期望按新规则改正：`0x0C00300B`（GEMM 上的 SIGNAL_TIMELINE）合法，sched-only 的反例改用 `0x2800300B`（FLUSH）。
    - 新 Spec 查出并修掉 `HiveAxiTlulBridge` 的四处缺陷：`a.bits.source` 位宽越界；子总线宽度读（轮询的 4 字节读）的字节道掩码按位而不是按字节算，只保留低 4 位；写数据拍的 slot 下标随并发出队错位，改为独立的 `wHead` 指针；slot 控制寄存器没有复位值。
    - `HiveCoreSpec` 的内存模型必须回显 ARID/AWID：Queen 的 `QueenMemArbiter` 用 `id == 9`（`queueAxiId`）区分命令环的响应和轮询响应，id 不对的响应会被交给轮询通道，命令环取回的包永远到不了解析器。AXI4→TL-UL 桥按 slot 下标还原原 id，`HiveAxiTlulBridgeSpec` 已覆盖 id 0..15。
  - 验证（2026-12-12，本机原生 Verilator 5.050 模型 + cocotb 2.1.0；Core Verilog 用仓库钉住的 Chisel 7.0.0-RC1 + firtool 1.114.0 在本机重新生成，日志 `/tmp/hive_sim/run_smoke.log`、`/tmp/hive_sim/run_qwr4.log`）：
    - `hive_smoke_test` PASS（1388 周期）：QWR1/QWR2 寄存器回读正确；ForagerBee 512 字节 copy 轮询 2 次回到 idle，数据一致；3 条非法编码同步 trap（mcause=2）；QRD 读错误哨兵 `0xDEADBEEF` 保留，fault valid=1 / kind=4 / endpoint=DMA，写 FAULT_CLEAR 后清零；故障恢复后第二次 copy 完成；WorkerBee GEMM 与参考一致（err=0）；RVV 序列 sum=0x6B8；程序运行期间 core master 口 AR/AW 握手数为 0，Hive master 口无越界；copy 的 4 条 QWR 在 Queen 入口同一拍收齐。
    - `hive_qwr4_test` PASS（修复后）：功能结果全部正确（三组寄存器写入回读一致、trap 0、fault 0、ret 0、Hive 空闲），三组 QWR 在 dispatch 和 Queen 入口都是同一拍 4 lane。
    - `hive_qwr4_test` 原先 FAIL 的原因和处理（只改了测试 `tests/cocotb/hive/hive_qwr4_test.cc`，RTL 未改）：
      - 失败的是 dispatch 级断言：g2 组第 4 条比前 3 条晚一拍入队。该拍 `io_retirement_buffer_nSpace=3`，`lane < nSpace` 对第 4 条不成立；命令队列的 ready 为 1，Queen 重写没有参与。
      - ROB 之所以只剩 3 个空位：组前一条 store 等待 QRD 结果时派发停了约 77 拍，ROB 清空；恢复后连续 4 个窗口满宽派发而退休跟不上，第 5 个窗口（正好是 g2）时 ROB 几乎占满。这是标量核持续 4 宽发射下正常的 ROB 反压，g1、g3 通过只是时序碰巧。
      - 修复：每组的四条 QWR 之前放一条只读的 `csrr x0, mscratch`，再接一条跳到分组起点的 `j`。CSR 要等 ROB 为空才派发，所以分组所在窗口 ROB 至少有 12 个空位，操作数寄存器也都已写回；跳转让取指从分组重新开始，四条 QWR 一定作为一个完整窗口到达。三组实测该窗口 `nSpace=15`。只加 CSR 不加跳转不行：窗口是滑动的，CSR 前一拍被挡住后分组会被切成 2+2。
      - 这个修法不依赖编译器怎么排布组前的指令，但容器内工具链生成的 ELF 上没有验证。
    - 与仓库标准流程的差异（以下各项的 scratch 均在 `/tmp/hive_sim`；仓库文件只改了 `tests/cocotb/hive/hive_qwr4_test.cc`）：
      - 没有 Bazel，模型、ELF、运行脚本按 `rules/coco_tb.bzl`、`coralnpu_v2_binary` 的参数手工构建；本机 Bazel 8.6.0 不满足仓库要求的 9.1.0。
      - firtool 1.114.0 只有 x86_64 版本，经 Rosetta 运行；`ScmInfo` 用 scratch stub 代替 `utils/scm_info.py` 的产物。
      - 本机没有 newlib：ELF 跳过 `coralnpu_gloss.cc`、`cxx_guards.cc`，用最小的 `stdint.h` 和 `__cxa_finalize` 桩；`sram_backdoor.cc` 需要的 `elf.h` 是 scratch 最小版本。
      - cocotb 2.1.0（仓库钉 2.0.0），`set_x` 用 `sitecustomize.py` 在进程内打补丁。
      - 仓库的 `coralnpu_test_utils/dispatch.vlt.tpl` 只暴露 `DispatchV2` 的 `io_*`。两个测试还读 `score.hiveCmdQueue.io_deq_*` 和 `core.hiveCore.io_idle`，scratch 的 `.vlt` 多加了两行 `public` 才能读到；按仓库模板生成的模型上这两个测试会读不到信号。
  - 未验证：
    - 容器内 `bazel test`（含 `hive_smoke_cocotb_test`、`hive_qwr4_cocotb_test`）、VC Static lint、既有 rvv / vme 冒烟回归没有跑。
    - `HiveCoreMini`（TL-UL 顶层）没有仿真。
  - Queen 内部问题：本轮没有发现新的。

### 依赖图

```
S1 ─┬─▶ S2 ──────▶ S6 ──▶ S7 ──┐
    └─▶ S3 ──▶ S4 ──▶ S5 ──────┴─▶ S8 ──▶ S9
```

## 6. 风险

| 风险 | 影响 | 对策 |
| :--- | :--- | :--- |
| 共享文件改动波及 RVV | RVV 行为变化 | 全部改动放在 `if (p.enableHive)` 内；每个 story 结束比对 RVV 配置产物哈希 |
| ForagerBee SV 产物陈旧 | 端口对不上 | S1 强制重新 elaborate 并核对端口名 |
| ForagerBee `deviceIdle` 不计在途总线事务（`ForagerBee.scala:175`） | flush ack 早于总线排空 | S4 的桥在测试里覆盖「响应迟到」；如需修在 Chisel_Learn 侧改 |
| ForagerBee flush 会复位 RegIf（`ForagerBee.scala:51`） | 配置丢失 | 软件在 flush 后重写配置；本次不改 |
| ATOMIC_RMW 在平台上不生效 | SCHED 的 ATOMIC 命令结果无定义 | 已决定不支持：Core 顶层不做原子转换；软件不得发 ATOMIC，只用 POLL（Queen 现在自己读后写，但该功能未验证） |
| 软件忘记配置 Queen 命令环 | 第一条 GEMM/DMA 指令永远不被接收，核挂死 | `HiveCoreSpec` 覆盖“未配置不接收”；`hive_isa.h` 提供 `hive_open_queues`，冒烟与 qwr4 测试开头调用 |
| 11 个 AXI master 的管脚与 ID | SoC 侧集成成本 | 口数由 `hiveMasterPorts` 统一管理，必要时在 SoC 侧合并 |
| Hive 口是 40 位地址，核其余口是 32 位 | SoC 需要为 `tl_host_hive` 单独做地址译码 | 只给 Hive 口用 `hiveTlParams`，不动 `tlParams`；地址图由 SoC 决定 |
| Hive 指令与标量访存无硬件顺序 | 依赖数据未就绪 | 软件 fence，文档已约定 |
| Hive 指令的合法性在两处定义（Queen、`coralnpu/hive/HiveEncoding.scala`） | Queen ISA 变更后 Score 漏跟，非法指令重新变成不精确的队列期 trap | 改 Queen 编码规则时同步改 `HiveEncoding` 与 `DispatchHiveInterlockSpec` 的用例；更长远的做法是给 Queen 加预判口，见 O4 |
| spike / MPACT 不认识 custom-0 | UVM 环境的 ISS 比对分叉 | 冒烟测试走 cocotb；需要进 UVM 时再给参考模型打补丁 |

## 7. 待定项

| # | 问题 | 当前取值 | 备选 |
| :--- | :--- | :--- | :--- |
| O1 | origin 是 fork | 已解决：加 `upstream` 并把工作分支快进到 `google-coral/coralnpu` 的 `2b04f449`（hdl 侧只动了 `float/FloatCoreInterface.scala` 与 `scalar/DecodeTest.scala`） | — |
| O2 | Hive 指令等 ROB 空才派发 | 已改为按 ROB 提交释放：`HiveCmdQueue` 在所有更老的 ROB 条目退休后才把指令给 Queen（D5） | 若以后要进一步放宽，需要先给 Queen 加 epoch/kill 口 |
| O3 | 单步 / mpause 的 `coreIdle` 不等 Hive | 保留：Hive 的 RUN 在核停下后继续跑，与核内 DMA 的处理一致 | 把 `io.hive.idle` 并入 `coreIdle`（需先确认 Queen 的 idle 语义） |
| O4 | Queen 的 trap 口在 Score 路径上只为 emptyRun 服务，静态规则与 `HiveEncoding` 重复 | 保留：RUN 串行化保证 emptyRun 精确，静态规则两处同步 | 给 Queen 加一个组合的预判口（指令进、`legal` 出，不入队），Score 在派发前问一次，`HiveEncoding` 和 RUN 串行化都可以去掉；要改 Hive，且 Decode→Queen→canDispatch 是一条长组合路径 |

## 8. 不在本次范围

- VPU 接入 Queen（`vpuCompletion`、endpoint=2 的指令直发 VPU）。
- sys 级 `flushReq` 广播。
- SCHED `ATOMIC_RMW`：Core 顶层的原子转换及其测试（按不支持处理）。
- local interconnect、local SRAM、DMA 两侧地址路由表、peer SRAM 口。
- trace 输出、SoC 侧中断控制器接入、spike 对 custom-0 的支持。
- 文档更新（测试通过后另行安排）。
