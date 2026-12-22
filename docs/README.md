# Zircon-2026 文档

本目录描述当前 RTL 的架构、模块边界、关键状态、流水线数据流和可复现验证。配置数值以
`src/main/scala/Config` 的默认参数为准。

## 推荐阅读顺序

1. 从仓库 [README](../README.md#架构概览) 了解整核目标、默认配置和主数据流。
2. 阅读 [处理器顶层](Core.md)，再按数据流进入前端、中端、后端和提交模块。
3. 阅读 [存储系统](Memory.md) 了解 Cache、地址翻译、PMA、非缓存写合并和 RAM 后端。
4. 使用 Linux 与 TACLeBench 文档运行系统启动和控制负载。

## 模块设计

- [处理器顶层](Core.md)：整核连接、外部接口、恢复与维护控制
- [SIMD8 性能核心](PerformanceCore.md)：双配置、非特权运行环境、向量执行与程序测量
- [前端](Frontend.md)：取指流水、分支预测、ICache、ITLB 与 Fetch Queue
- [中端](Middleend.md)：Decode、Rename、ReadyBoard 与 Dispatch
- [后端](Backend.md)：Issue Queue、执行流水线、PRF、旁路与唤醒
- [提交与恢复](Commit.md)：ROB、FTQ、SQ、Store Buffer、CSR 与异常恢复
- [存储系统](Memory.md)：L1、L2、TLB、PTW、PMA、非缓存写合并与 RAM 后端

## 架构结构图

两套静态配置（`system` 与 `performance`）各自提供六张完整微架构图（整核、前端、中端、后端、提交、存储系统），均已嵌入对应模块文档中，并保留可编辑的 draw.io 多页工作簿：

- **System 配置**：[`figures/system/`](figures/system/)（多页合集：[`Zircon-2026-System.drawio`](figures/system/Zircon-2026-System.drawio)）
- **Performance 配置**：[`figures/performance/`](figures/performance/)（多页合集：[`Zircon-2026-Performance.drawio`](figures/performance/Zircon-2026-Performance.drawio)）

## 复现与验证

- [Linux 启动与复现](Linux-Bringup.md)：软件镜像、PGO 仿真、Spike 差分、检查点与交互终端
- [TACLeBench](../RV-Software/taclebench/README.md)：54 个嵌入式基准与 lift 控制负载

文档中的类名、接口名和流水级名称与源码保持一致，便于从设计说明直接定位实现。仓库 README
提供项目入口和常用任务，本目录说明模块职责与验证方法。

## 贡献与维护

- [Git 消息标签](git-msg-tags.md)：提交与拉取请求的改动分类
