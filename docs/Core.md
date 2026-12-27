# 处理器顶层

`ZirconCore` 是处理器集成顶层，例化 `Frontend`、`Middleend`、`Backend`、
`Commit` 与 `L2AXI4Bridge`；`system` 配置例化 `L2Cache` 和 `PageTableWalker`，`performance` 配置例化 `L2Bypass` 直通外部总线。顶层负责连接模块接口、
中断输入、地址翻译控制和 AXI 主接口，不在顶层实现指令执行或缓存状态机。

## 静态配置

`system` 配置提供 RV32IMAF、M/S/U 特权状态、Sv32 地址翻译和 Linux 运行环境。
`performance` 配置提供 RV32IMF、Zicsr、Zicntr 与 Zve32f，VLEN 为 256 bit、ELEN 为
32 bit。它使用直接物理寻址，面向裸机整数和 FP32 数组计算。

两种配置复用前端、三宽标量重命名与派发、ROB、标量执行和 Cache 模块。
性能配置增加独立 SIMD8 后端，在 RTL 展开时裁剪特权 CSR、TLB/PTW、中断与原子单元。
向量重命名和寄存器堆分别复用参数化的 `Rename` 与 `Regfile`，完整设计见
[SIMD8 性能核心](PerformanceCore.md)。

### System 配置整核架构

![System 配置整核架构](figures/system/01_overview.svg)

### Performance 配置整核架构

![Performance 配置整核架构](figures/performance/01_overview.svg)

## 外部接口

系统配置通过一个 64 位数据宽度的 AXI4 主接口访问外部存储器；64 B cache line 事务分为 8 个
8 字节 beat 传输，PMA 可合并写窗口中的连续 Store 也通过同一接口形成最长 8 beat 的 INCR
burst。中断输入包括机器软件中断、机器定时器中断、
机器外部中断和监管态外部中断。仿真配置额外导出三路退休信息、ROB 头状态和性能计数器；
综合配置不例化这些观测逻辑。

性能配置的 AXI4 数据宽度为 256 bit，一条 Cache Line 使用两个 beat 传输；设备访问保留
原始访问尺寸和字节 strobe。该配置没有中断输入，仿真接口增加向量退休、配置和目的寄存器观测。

## 控制连接

系统配置的 `Commit` 保存当前特权级和 CSR 状态。顶层从 `satp`、当前特权级、`mstatus.MXR` 与
`mstatus.SUM` 生成统一的 `AddressTranslationControl`，送入 ITLB、DTLB 和 PTW。
`SFENCE.VMA` 触发 TLB 与 PTW 清空；`FENCE.I` 等待存储系统排空后请求 DCache 写回和
ICache 失效。

分支恢复和异常恢复由 `Commit` 广播到前端、中端和后端。前端使用恢复 PC 重新取指，
中端恢复映射状态，后端清除年轻指令和推测唤醒状态。

性能配置保留分支恢复与基础 `FENCE`。向量指令携带配置快照，完成后在 ROB 按序退休，
退休更新向量映射、配置和运算标志。`PerformanceCSR` 提供浮点、向量和非特权计数器状态；
`time` 与 `cycle` 使用核心时钟作为时基。

## 默认参数配置

| 参数 | `system` 默认值 | `performance` 默认值 |
| --- | --- | --- |
| 取指宽度 | 4 条/拍（16 B/拍） | 4 条/拍（16 B/拍） |
| 译码 / 重命名 / 派发 / 退休宽度 | 3 条/拍 | 3 条/拍 |
| 标量执行发射宽度（峰值） | 6 路（2×Arith + Mix + LS0 + LS1 + StData） | 5 路（1×Arith + Mix + LS0 + LS1 + StData） |
| 向量宽度与算力 | 无 | VLEN=256 / ELEN=32 / 8 lane（16 FLOP/拍） |
| ROB / Store Queue / Store Buffer | 36 项 / 12 项 / 4 项 | 36 项 / 12 项 / 4 项 |
| 物理寄存器堆（INT / FP / VEC） | 64 / 64 / 无（512 B） | 64 / 64 / 64（2.5 KiB） |
| L1 ICache / L1 DCache / L2 Cache | 4 KiB / 2 KiB / 8 KiB（共 14 KiB） | 8 KiB / 16 KiB / 无（共 24 KiB） |
| ITLB / DTLB | 各 16 + 4 项 | 无 |
| 外部总线宽度 | 64-bit AXI4 | 256-bit AXI4 + 256-bit 原生 SRAM |
