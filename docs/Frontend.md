# 前端

`Frontend` 负责下一取指地址选择、分支预测、指令缓存访问、预译码和 Fetch Queue 入队。
默认每个取指块包含四条 32 位指令，复位地址为 `0x80000000`。

## 架构图

### System 配置

![System 配置前端架构](figures/system/02_frontend.svg)

### Performance 配置

![Performance 配置前端架构](figures/performance/02_frontend.svg)

## 流水

前端使用 PF、IF1、IF2 和 PD 四个逻辑阶段。PF 的 `NPC` 在顺序地址、预测地址、预译码修正
和提交恢复地址之间选择请求 PC。IF1 保存取指身份并执行早期方向预测。IF2 接收同步 BTB、
ICache 和预测表结果。PD 对返回指令执行预译码，校验控制流边界，并将有效指令写入
`FetchQueue`。

每一级都使用有效位和接受条件保存请求。下游反压时，当前级保持载荷；提交恢复会取消所有
年轻请求。阻塞式 ICache 按顺序返回请求，前端由 IF1/IF2 有效位保持响应归属。

## 分支预测

`Predict` 包含基础 PHT、带标签历史表、小 BTB、两路同步主 BTB、RAS 和推测历史。
系统配置使用 6 张 256 项历史表、256 项 PHT 与 16 项 RAS；性能配置使用 3 张 64 项历史表
（历史长度为 4、16、64 个取指块）、64 项 PHT 与 8 项 RAS。
IF1 使用 PHT 和小 BTB 产生早期方向与目标；IF2 使用 TAGE 方向和主 BTB 目标形成最终预测，
返回指令的目标由 RAS 提供。PD 发现预测范围或目标错误时产生局部修正；提交阶段通过 FTQ
提供最终训练信息。

小 BTB 的目标载荷在 PF 接受请求时从同步 SRAM 读取，IF1 使用该读数与寄存器中的 tag、valid
完成早期预测；训练按指令槽独立写入。Vivado 将载荷实现为 BRAM，Nangate45 使用 BSG SRAM 模型。

PHT 和带标签历史表通过 `PredictorTableRam` 实现。每张表提供一个预测读口和一个流水化训练
读改写通路；Vivado 配置可推断 BRAM，Nangate45 配置绑定对应深度和宽度的 BSG Fakeram。

## ICache 与 ITLB

ICache 为 2 路、16 set、64 B line，总容量 2 KiB。虚拟地址在 IF1 查询 ITLB；命中后使用
34 位物理地址完成 Tag 比较。TLB miss 交给共享 `PageTableWalker`，Cache miss 通过 I 侧 L2
接口处理。`FENCE.I` 维护请求会失效 ICache 内容。

## 队列与恢复

`FetchQueue` 默认保存 8 个四指令取指块的容量。入队时移除无效槽，出队时直接提供全局最老的
三条指令，因此一个三宽组可以跨越相邻 fetch packet。FTQ 位于 `Commit`，默认 16 项；
`packetStart` 和 `packetEnd` 标记确保每个 packet 只分配一个 FTQ 表项。提交重定向优先于 PD
修正，并同时清空前端流水和 Fetch Queue。FQ 每条只保存操作数的有效位与整数/浮点类型；
寄存器编号和直接分支位移由保存的指令位在出口直接还原，间接跳转目标取自 packet 的预测下一 PC。
性能配置在同一预译码器中完成向量指令的标量操作数分类，FQ 保存这些有效位和寄存器类型；
Rename 直接使用队列输出，不重复执行操作数分类。

## 默认参数配置

| 参数 | `system` 默认值 | `performance` 默认值 |
| --- | --- | --- |
| 取指宽度 | 4 条/拍（16 B/拍） | 4 条/拍（16 B/拍） |
| Fast BTB | 32 sets × 1 way（32 项） | 16 sets × 1 way（16 项） |
| Main BTB | 64 sets × 2 ways（128 项） | 16 sets × 2 ways（32 项） |
| PHT | 256 sets × 4 ranks × 2 bit（256 B） | 64 sets × 4 ranks × 2 bit（64 B） |
| TAGE | 6 表 × 256 sets（1,536 项） | 3 表 × 64 sets（192 项） |
| RAS | 16 项 | 8 项 |
| Fetch Queue（FQ） | 8 块 × 4 条（32 条） | 8 块 × 4 条（32 条） |
| FTQ | 16 项 | 16 项 |
| L1 ICache | 32 sets × 2 ways × 64 B（4 KiB） | 64 sets × 2 ways × 64 B（8 KiB） |
| ITLB | 4 sets × 4 ways + 4 大页（20 项） | 无 |
