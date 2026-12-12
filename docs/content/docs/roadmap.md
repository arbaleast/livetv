---
title: "ROADMAP — 当前进行中与待实现规划"
linkTitle: "路线图"
description: "已完成里程碑的历史压缩记录，已解除的历史阻断，以及仍未实现能力的规划区"
weight: 120
aliases: ["/docs/dev/roadmap"]
---

> **读者与前提**：本文回答"做到哪了、接下来做什么"。已完成能力只作历史里程碑压缩记录，权威现状见[概览]({{< relref "/docs/overview" >}})与[架构与数据流]({{< relref "/docs/architecture" >}})；规划区只列当前 `main` 上**真正未实现**的能力，不把规划写成已实现。现行测试基线为 66 个测试类 / 508 个用例（见[测试策略]({{< relref "/docs/testing" >}})）。

## 1. 已完成里程碑（历史）

> 以下均为**历史记录**，只作演进脉络参考，不代表当前待办。现行能力边界以架构文档与源码为准。

| 阶段 | 历史交付（摘要） |
|---|---|
| 阶段一~三 | 建立 L1 单测链路；完成数据层解析与播放器层策略（重试 / 状态归约 / 错误映射 / 频道导航 + 纯度约束）；播放页文案本地化。 |
| 阶段四~五 | M3U 解析、多源聚合与请求头缓存（**该管线已随代码移除**）。 |
| 阶段 5.5~七 | 真机实测（D1–D5 缺陷修复）；新增设备判定、网格列数、手机徽章/筛选/抽屉、TV 焦点恢复用例。 |
| 阶段八 | 三级兜底与 401/403/429 快速失败（**订阅/订阅 UI 已移除，快速失败用例保留**）。 |
| 阶段九 | MGTV 签名还原与真实流跑通、HLS 识别、播放会话刷新、Host 请求头隔离、MGTV 白盒筛选与签名黄金向量（`data/mgtv/MgtvSignerTest`、`MgtvSourceSelectorTest`）。 |
| P1 目录与双端 | CCTV 静态目录接入（`data/cctv/`）；双端独立入口（`MainActivity.kt` 分流 Leanback / 触控网格）；CCTV WebView 播放管线落地（`webplayer/`）。 |
| 后续整合 | MGTV 手机与 TV 双端均接入；Anime4K 超分三档合入主线。 |
| 技术债修复 | #29：302 逐跳清空重过滤，已修（`media/ScopedHeaderDataSourceFactory.kt`）；#31：手机与 TV 均已接入 MGTV。 |

> **已移除的历史管线**：M3U / 内置 / 远程订阅及其 UI、相关测试类于 2026-11-21 一并移除，只保留在历史描述中，不作为现行功能或待实现项。现行目录仅 CCTV 静态元数据 + MGTV 公开目录两源（见[媒体管线]({{< relref "/docs/media-pipeline" >}})）。

## 2. 已解除的历史阻断（标注）

以下是历史阻断/门禁，现已解除，只作背景保留：

- ~~MGTV 播放源 No-Go~~：播放源接口已跑通，本地签名 `MgtvSigner`、真实 HTTP 流解析均已实现；历史四项阻断已逐一解除。详见归档 [MGTV 接入报告]({{< relref "/docs/archive/mgtv-gap-report" >}})。
- ~~门禁「无 `MgtvCredentialProvider` 不请求 sign」~~：旧的凭据门禁**已删除**，改用本地签名，**不再有此要求**。
- ~~`isp2p==0` 过滤要求~~：选源层**已取消**该过滤，`cameraId=221 isp2p=1` 仍放行；仅过滤非 Drm / 非 m3u8 / HDCP / 非 https 源（`data/mgtv/MgtvSourceSelectorTest`）。
- ~~TV 端未接入 MGTV~~：**TV 浏览页已展示 MGTV 分段并进入播放页**，手机与 TV 双端均已接入。

## 3. 当前待实现规划

> 下列为**仍未实现**的能力。开始前先读对应分片与源码，遵守 [AGENTS 路由]({{< relref "/docs" >}})与[分层红线]({{< relref "/docs/architecture" >}})。

### 3.1 播放与画质

| # | 能力 | 说明 | 边界 |
|---|---|---|---|
| P1-8 | 多码率 / 清晰度选择 UI | Media3 轨道选择能力已具备，但**无清晰度切换 UI**；MGTV 清晰度当前固定 | 不换播放引擎 |
| P1-9 | 沉浸式全屏现代化 | `systemUiVisibility` → `WindowInsetsController`（API 30+） | 改播放页须真机回归 |
| P2-1 | EPG 节目单 | 依赖外部 EPG 源格式与时区处理；CCTV 目录当前只有静态元数据 | 不硬编码 EPG 数据 |

### 3.2 双端 UI 与交互

| # | 能力 | 说明 |
|---|---|---|
| P1-11 | 浏览页焦点兜底与刷新后焦点恢复完善 | 播放页上下键切台已完成；TV 浏览页仍有边界场景 |
| P2-2 | 搜索（频道名 / 拼音） | 手机首页已有实时搜索，TV 端 Leanback 搜索待做 |
| P2-5 | 频道 Logo 绑定展示 | `Channel.logo` 字段已预留，待 Presenter 绑定图片 |
| P2-6 | 多语言 | 现有资源仅中文 |

### 3.3 工程化

| # | 能力 | 说明 | 边界 |
|---|---|---|---|
| P2-7 | 仪器测试 / UI 自动化（L2） | 当前**无** `app/src/androidTest` 源集与 `androidx.test` 依赖，见[测试策略]({{< relref "/docs/testing" >}}) | 属新增依赖，需单独论证 |
| P2-8 | Release 流程 | 签名配置、混淆规则、产物归档；与 CI 的 PR 检查分离 | 不改 CI 检查链 |
| — | 稳定性长测 | MGTV 播放地址刷新的长时间稳定性、断网恢复真机实测尚未覆盖 | 验证缺口，非实现缺陷 |

## 4. 明确不做（范围边界）

- 不引入 Hilt/Dagger/Room 等 DI / 存储框架；不拆多模块；依赖注入用手动构造。
- 不替换 Leanback / Media3 / WebView 播放栈。
- 不硬编码频道 / EPG / URL 等业务数据；频道只来自 MGTV 目录接口或 CCTV 静态元数据 assets。
- 登录、云同步、设置页当前不在范围。

更完整的历史演进、目标架构与技术债编号见归档 [ROADMAP_PROPOSAL]({{< relref "/docs/archive/audit/ROADMAP_PROPOSAL" >}})、[TECH_DEBT]({{< relref "/docs/archive/audit/TECH_DEBT" >}})。

## 前置阅读

- [概览]({{< relref "/docs/overview" >}})
- [测试策略与边界]({{< relref "/docs/testing" >}})
- [架构与数据流]({{< relref "/docs/architecture" >}})

## 下一步

- [环境、构建与调试]({{< relref "/docs/development" >}})
- [媒体管线]({{< relref "/docs/media-pipeline" >}})
- [归档]({{< relref "/docs/archive" >}})
