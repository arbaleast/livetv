---
title: "历史路线图与已完成里程碑（归档）"
linkTitle: "历史路线图（归档）"
description: "原路线图移出的已完成里程碑与内部规划编号，仅作演进脉络参考"
weight: 25
params:
  doc_status: archived
---

> [!NOTE] 已归档
> 本文为历史档案，记录当时的研究与审计结论，**不作为现行实现说明**。现行能力请以[使用指南]({{< relref "/docs/introduction" >}})与[开发与架构]({{< relref "/docs/develop/architecture" >}})为准。

> 本文归档原路线图移出的已完成里程碑与内部规划编号，仅作演进脉络参考。现行阶段与方向见[路线图]({{< relref "/docs/develop/roadmap" >}})。

## 1. 已完成里程碑（历史）

| 阶段 | 历史交付（摘要） |
|---|---|
| 阶段一~三 | 建立 L1 单测链路；完成数据层解析与播放器层策略（重试 / 状态归约 / 错误映射 / 频道导航 + 纯度约束）；播放页文案本地化。 |
| 阶段四~五 | M3U 解析、多源聚合与请求头缓存（**该管线已随代码移除**）。 |
| 阶段 5.5~七 | 真机实测（D1–D5 缺陷修复）；新增设备判定、网格列数、手机徽章 / 筛选 / 抽屉、TV 焦点恢复用例。 |
| 阶段八 | 三级兜底与 401/403/429 快速失败（**订阅 / 订阅 UI 已移除，快速失败用例保留**）。 |
| 阶段九 | MGTV 签名还原与真实流跑通、HLS 识别、播放会话刷新、Host 请求头隔离、MGTV 白盒筛选与签名黄金向量。 |
| P1 目录与双端 | CCTV 静态目录接入；双端独立入口分流 Leanback / 触控网格；CCTV WebView 播放管线落地。 |
| 后续整合 | MGTV 手机与 TV 双端均接入；Anime4K 超分三档合入主线。 |

## 2. 历史规划编号对照

> 以下为当时的内部规划编号与说明，仅作追溯，**不代表当前待办**。

| 编号 | 规划项 | 历史说明 |
|---|---|---|
| P1-8 | 多码率 / 清晰度选择 UI | 轨道选择已具备，当时缺切换 UI |
| P1-9 | 沉浸式全屏现代化 | 系统 UI 可见性 API 迁移 |
| P1-11 | 浏览页焦点兜底与刷新后焦点恢复 | TV 浏览页边界场景 |
| P2-1 | EPG 节目单 | 依赖外部 EPG 源 |
| P2-2 | 搜索（频道名 / 拼音） | 手机已有实时搜索，TV 当时待做 |
| P2-5 | 频道 Logo 绑定展示 | 字段预留，待 Presenter 绑定 |
| P2-6 | 多语言 | 当时仅中文资源 |
| P2-7 | 仪器测试 / UI 自动化（L2） | 当时无 `androidTest` 源集 |
| P2-8 | Release 流程 | 签名、混淆与产物归档 |

## 3. 历史技术债与真机缺陷编号

| 编号 | 历史结论 | 现状 |
|---|---|---|
| #29 | 302 沿用请求头 | 已修复（逐跳清空重过滤） |
| #31 | 手机与 TV 均接入 MGTV | 已接入 |
| D1–D5 | 阶段 5.5 真机实测发现的缺陷 | 已修复 |

## 4. 已解除的历史阻断（索引）

> MGTV 播放源 No-Go、四项阻断（主线程解析 / Media3 底层重试 / MGTV 未进 UI / HTTP 302 报错）、`MgtvCredentialProvider` 门禁、`isp2p==0` 过滤要求、TV 端未接入 MGTV 等结论均已解除或修复，完整证据见[MGTV 接入报告]({{< relref "/docs/archive/mgtv-gap-report" >}})，此处不重复。

## 5. 已移除的历史管线

> M3U 解析 / 内置与远程订阅及其 UI 曾于阶段四~八实现，后随代码一并移除；留痕见[技术债清单]({{< relref "/docs/archive/audit/tech-debt" >}})与[项目审计]({{< relref "/docs/archive/audit/project-audit" >}})。现行目录仅 CCTV 静态元数据 + MGTV 公开目录两源，见[媒体管线]({{< relref "/docs/develop/player/media3-pipeline" >}})。

## 已关闭方案

- [M3U 本地导入与远程订阅管线]({{< relref "/docs/archive/audit/tech-debt" >}})
- [早期“原生 VDN + Media3 播 CCTV 不可行”判断]({{< relref "/docs/archive/cctv-media-pipeline" >}})
- [早期“MGTV 无法接入”判断]({{< relref "/docs/archive/mgtv-gap-report" >}})
- [多模块拆分与 Hilt / Room 引入提案]({{< relref "/docs/archive/audit/architecture-review" >}})
- [4K 轮播选集的马尔可夫链与 Recent-K 方案]({{< relref "/docs/archive/cctv4k-vod-shuffle-bag" >}})
