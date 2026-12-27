# 存储系统

Zircon-2026 的存储系统包含独立 ICache 与 DCache，以及连接外部 AXI4 主接口的 `L2AXI4Bridge`。
系统配置包含 ITLB、DTLB、共享 Sv32 PTW 与偏非包含式 L2 Cache，物理地址宽度为 34 位；
性能配置使用 32 位直接物理地址，不例化 TLB、PTW 与私有 L2，经 `L2Bypass` 直连总线桥。L1 与 L2 均使用 64 B Cache Line。

| 配置 | ICache | DCache | L2 | AXI4 数据宽度 |
| --- | ---: | ---: | ---: | ---: |
| `system` | 4 KiB | 2 KiB | 8 KiB | 64 bit |
| `performance` | 8 KiB | 16 KiB | 无（`L2Bypass`） | 256 bit |

两种配置使用相同 Cache 模块与 64 B Line。性能配置扩展 DCache 的宽数据请求和响应，
使向量 Load/Store 复用已有 RAM 端口与 miss 单元；标量访问按字节寻址。

## 架构图

### System 配置

![System 配置存储系统架构](figures/system/06_memory.svg)

### Performance 配置

![Performance 配置存储系统架构](figures/performance/06_memory.svg)

## L1 Cache

ICache 和 DCache 均为 2 路组相连、64 B line：`system` 配置为 32 set ICache（4 KiB）与 16 set DCache（2 KiB），
`performance` 配置为 64 set ICache（8 KiB）与 128 set DCache（16 KiB）。ICache 提供四条指令的
块读取；DCache 提供两个固定 Load 端口和一个已提交 Store 端口。两者都使用三级命中流水，
并将 miss 状态保存在独立寄存器中，使状态机只读取末级请求。

DCache 的 Load 请求首先以虚拟地址索引 Tag/Data RAM，并把请求信息写入 lookup 寄存器。下一拍
RAM 数据返回时，DTLB 使用 lookup 中的虚拟地址产生物理地址，物理 Tag 与 RAM Tag 直接比较；
命中信息和翻译结果随后写入 execute 寄存器。末级完成 SQ/Store Buffer 转发合并、Load 响应和
miss 分配。DTLB miss、权限异常和对齐异常沿相同寄存边界返回，不会访问下级存储器。

两路 Load 与 Store Address 使用独立的 DTLB 查询口，可在同一拍完成地址翻译。若 LS1 Load 与
Store Address 同时发生 TLB miss，共享的缺页请求通道先服务 Load；Store Address 保持在流水
寄存器中等待后续处理。

DCache 采用 write-back、write-allocate。Store hit 在 L1 更新并置脏；Store miss 先取得整行
再合并字节 mask。DCache 使用单项 miss 单元，支持无冲突命中的 hit-under-miss；同一资源冲突
的 Load 返回 retry，由原发射队列表项重发。

性能配置的普通 Store 直接以普通通路的接收条件生成 RAM 查询使能；可合并 Store
仍使用写合并队列的接收条件。普通查询不经过该队列的地址连续性比较，握手与查询周期相同。

性能配置在命中时每拍可处理一个 256 bit 向量访问。对齐、未屏蔽的完整寄存器组按 64 B
Line 发起请求，返回行通过四项响应缓冲分两拍写入相邻的 256 bit 寄存器；每个在途请求
预约一个响应槽，空缓冲可直接将返回数据送入写回寄存器。其他访问按元素、寄存器组和
Cache Line 拆分。Load 在请求前等待更老 Store
排空，避免宽读取遗漏尚未写入 Cache 的数据。被恢复取消的请求保留所有权直到返回，
返回值不写入向量 RF。

向量 Store 的数据与字节 mask 保存在独立宽缓冲中，程序顺序仍由原 SQ 和 Store Buffer
管理。退休后，Store Buffer 授权宽缓冲访问 DCache；最后一个请求完成后交还写口。
stride、indexed 和 segment Store 展开为有序元素任务，保持地址重叠时的程序顺序。

原子操作只允许对可缓存、自然对齐的 32 位字执行。原子执行单元在提交授权后独占 LS1 Load
端口和 DCache Store 端口，以先读后写方式完成 AMO；不满足 PMA 或对齐要求的请求产生访存异常。

## 地址翻译

ITLB 有一个查询口，DTLB 有三个查询口。每个 TLB 的 4 KiB 页表项采用 4 set x 4 way 组织，
另有 4 项全相连的 4 MiB superpage 表。表项保存 VPN、PPN、权限、页大小、PMA 属性和当前
ASID 范围结果；查询路径使用 `VPN + inScope` 匹配。

TLB miss 进入共享两级 Sv32 `PageTableWalker`。PTW 在 I/D miss 之间仲裁，并分别复用 L2 的
I 侧和 D 侧查询通道。PTE 的 A/D 位必须已由软件设置，当前 PTW 不执行内存中的 A/D 位更新。

## L2 Cache

L2 默认 4 路、32 set、64 B line，总容量 8 KiB。I 侧和 D 侧各有独立的 S1、S2、S3 命中
流水；ICache 与 ITLB PTW 共享只读端口，DCache 与 DTLB PTW 共享读写端口。L1 请求具有首次
优先级，deferred 标志保证持续 Cache 流量不会饿死 PTW。

每侧的 victim line 数据保存在独立旁路寄存器中，直到快速命中将其转入后台缓冲，或维护引擎
接管该行。同侧下一条携带 victim 的请求在此前等待；普通查询和 PTW 请求仍可经过命中流水。

L2 主要保存 L1 替换出的 victim。L1 与 L2 同时 miss 时，外部填充直接返回 L1；只有 L1 victim
进入 L2。L2 命中后通常将数据所有权交给请求方并使条目失效。ICache 读取 dirty 数据时，L2
保留唯一 dirty 所有权。

Victim 安装优先选择可用的 invalid way，因此 I/D 两侧均可使用 set 中的空闲容量。set 已满时，
指令请求在指令占用达到 `maxInstructionWays` 后优先替换指令 line，数据请求优先替换数据 line；
候选集合使用 tree-PLRU 选择。这一规则是替换偏置，不对 way 进行静态划分。维护引擎还会排除
当前请求命中的 way，以及另一通道尚未消费的同 set 命中 way。后者包括已经在 S3 等待的
命中，也包括本拍从 S2 进入 S3、需要等待维护引擎的命中，避免其捕获的 way 在下一拍被覆盖。

I/D 普通命中可以并行返回。Miss、victim 查询、dirty writeback、uncached 访问和安装操作共享
一个维护引擎及外部存储接口。L2 没有多项 MSHR；同一时刻只允许一个下级事务在途。

## PMA 与非缓存写合并

PMA 根据物理地址产生 cacheable、uncached memory 或 device 属性。TLB refill 时把静态 PMA
属性写入表项；地址翻译关闭时，PMA 与直接映射路径并行计算。Device 和普通 uncached 请求
绕过 Cache line 分配，以单个 32 位访问放在 64 位 AXI 数据 beat 的对应 lane 中送入下级接口；
Cache line refill/writeback 在系统配置中按 64 位 beat 传输，在性能配置中按 256 位 beat 传输。
可合并写在两种总线宽度下均使用 8 字节 AXI transfer，设备请求保持原始访问尺寸。

`0xa2000000` 至 `0xa2ffffff` 是面向设备描述符和连续控制数据的可合并写窗口。已提交的
32 位 Store 在 DCache 中进入 8 beat 写合并队列；同一 64 位 beat 的两个字按字节 mask 合并，
相邻 beat 组成 AXI4 INCR burst。队列不会跨越 4 KiB 边界，满 8 beat、短暂空闲或后续强顺序
访问都会结束当前 burst。普通 device、原子操作、Cache refill 与 writeback 不进入该队列。

```mermaid
flowchart LR
    SQ[Store Queue] --> SB[Store Buffer]
    SB --> PMA{PMA 属性}
    PMA -->|cacheable| DC[DCache line]
    PMA -->|device| ORD[强顺序单次事务]
    PMA -->|write-combine| WC[8 beat WriteCombineQueue]
    WC --> L2[L2 维护通路]
    ORD --> L2
    DC --> L2
    L2 --> AXI[AXI4 主接口]
```

写合并队列在一个 burst 内维护基地址、最后 beat 地址、下一 beat 地址、beat 数量，以及每个
beat 的 64 位数据和 8 位字节 strobe。当前与下一 beat 位置使用独热状态驱动数据写使能，避免
在宽数据寄存器输入前加入二进制索引译码。

| 队列状态 | 接收与输出行为 |
| --- | --- |
| 空 | 接收第一条可合并 Store，以 8 字节边界建立 burst 基地址 |
| 开放 | 合并当前 beat，或把紧邻的下一 beat 追加到 burst |
| 封口 | 停止接收新 Store，向 L2 发送已有 burst |
| 在途 | 保持数据和事务所有权，等待唯一的下级写响应 |

非连续地址、跨 4 KiB 边界和超过 8 beat 的请求不会加入当前 burst。非可合并 Store 到达时会
先封口并排空已有 burst，随后沿强顺序通路执行。L2 与 AXI Bridge 传递实际 beat 数、逐 beat
strobe 和连续数据；AXI `AWLEN` 等于 beat 数减一，所有合并写固定使用 8 字节传输宽度。

每条可合并 Store 在进入队列后向提交侧返回完成，队列继续负责下级 AXI 响应。后续强顺序
Store 只有在当前 burst 完成后才能进入 DCache，因此“写入描述符，再写门铃”的程序顺序无需
额外软件协议；`FENCE` 可用于明确标记描述符提交边界。

实现入口包括 [PMA.scala](../src/main/scala/Memory/PMA.scala)、
[WriteCombineQueue.scala](../src/main/scala/Backend/Memory/WriteCombineQueue.scala)、
[DCache.scala](../src/main/scala/Backend/Memory/DCache.scala) 和
[L2AXI4Bridge.scala](../src/main/scala/Memory/L2AXI4Bridge.scala)。合并、封口和 4 KiB 边界由
[WriteCombineQueueSpec.scala](../src/test/scala/Backend/Memory/WriteCombineQueueSpec.scala) 验证；
控制负载入口见 [TACLeBench lift](../RV-Software/taclebench/README.md#可合并写控制负载)。

## RAM 后端

Cache RAM 通过统一封装选择寄存器、Vivado 双口 BRAM 或 ASIC `1RW+1R` 接口。Vivado 配置
保留两个可读写物理端口；ASIC 分析配置将 I 侧绑定到只读端口，将 D 侧和安装写绑定到读写端口。

寄存器后端以带独立掩码写口的 `Mem` 保存数据。两个端口分别在使能边沿保存地址，
输出读取已保存地址的当前内容；端口停用期间保持地址，另一端口对该字的写入仍在输出可见。
同一地址可写入不同字节通道，两个端口同时写同一通道属于非法访问。

带复位值的 Boolean `AsyncRegRam` 将元数据位打包保存，分别生成各写口的位掩码。
同址写入按端口编号从低到高覆盖，编号较大的使能端口取得该位；其他数据类型按原接口执行行写入。

Chisel 与 Verilator 仿真使用同周期的行为模型。Nangate45 纯逻辑综合把 Cache 和 Predictor
SRAM 统一绑定到 BSG Fakeram：原生 `1RW` 数组直接
拆分到对应深度的 BSG 宏，`1RW+1R` 接口使用由匹配深度 BSG 宏时序派生的双读口抽象。两个读口
都是上升沿 clock-to-Q。Vivado 后端使用独立的 Verilog BRAM 模板。

向量 Store 元素地址表使用独立的
[ZirconSram1W1R](../src/main/scala/Utils/ZirconSram1W1R.scala) 叶模块，默认资源为
[Xilinx 风格模板](../src/main/resources/memory/ZirconSram1W1R.sv)。它提供同钟的一个写口和一个
同步读口：读使能在上升沿采样，停读时输出保持，数据无复位。同字读写的读结果未定义；
当前调用端保证读写不重叠。工艺集成只替换该叶模块，保留端口、深宽与上述契约，
无需让业务逻辑依赖工艺宏名。

## 默认参数配置

| 参数 | `system` 默认值 | `performance` 默认值 |
| --- | --- | --- |
| Cache Line 大小 | 64 B | 64 B |
| L1 ICache | 32 sets × 2 ways × 64 B（4 KiB） | 64 sets × 2 ways × 64 B（8 KiB） |
| L1 DCache | 16 sets × 2 ways × 64 B（2 KiB，2 端口） | 128 sets × 2 ways × 64 B（16 KiB，2 端口） |
| L2 Cache | 32 sets × 4 ways × 64 B（8 KiB） | 无（`L2Bypass` 直通） |
| ITLB | 4 sets × 4 ways + 4 大页（20 项，1 查询口） | 无 |
| DTLB | 4 sets × 4 ways + 4 大页（20 项，3 查询口） | 无 |
| WriteCombineQueue | 8 × 64 bit（64 B） | 8 × 64 bit（64 B） |
| 外部 AXI4 数据宽度 | 64 bit | 256 bit |
| 原生 SRAM 直通口宽度 | 无 | 256 bit |
