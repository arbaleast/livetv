---
title: 设计决策与取舍
linkTitle: 设计决策
description: 六项核心架构决策的问题、候选、理由与代价
weight: 60
---

## 读者与前提

本文面向想理解**为什么这样设计**的开发者：它记录取舍，不重复现行能力的技术实现。每一项按固定结构展开——**问题 → 候选方案 → 选择理由 → 代价与限制 → 当前状态**。

两个前提需要先说清：

- **事实以当前 `main` 源码为准**。文中每条"已实现"陈述都附源码路径或测试类名；现行机制的细节请用 `{{< relref "/docs/architecture" >}}`、`{{< relref "/docs/media-pipeline" >}}`、`{{< relref "/docs/ui-routing" >}}` 查阅，本文不展开。
- **历史结论只在 archive 中保留**。被放弃的路线用 `{{< relref "/docs/archive/cctv-media-pipeline" >}}` 等链接指向档案，档案不作现行说明。源码路径均以 `app/src/main/java/com/livetv/android/` 为前缀（下文简写为包内路径）。

## 决策一：目标与非目标

**问题。** 这是一个什么定位的项目？边界划到哪里，才能既不失控又不空转？

**候选方案。** 一是「客户端 + 自建服务端」：由服务端提供 EPG、账号体系和源中转；二是「纯客户端原型」：直连公开目录，免自备源、免服务端、免登录，一份 APK 覆盖 TV 与触控双端。

**选择理由。** 项目是直播客户端原型（`{{< relref "/docs/architecture" >}}` §1），验证目标是双端可用性与播放链路，而非运营体系。免自备源、免服务端、免登录能最快跑通闭环，把有限成本压在「能不能看」上。

**代价与限制。** 明确不做三件事：不做 EPG、不做账号体系、不做多模块 / DI。没有服务端中转，源稳定性受公开目录与网络状况影响；没有账号，就没有云同步与个性化。这些是取舍，不是待办。

**当前状态。** 已落地：单 `app` 模块、无登录、双端同一份应用（`{{< relref "/docs/overview" >}}`、`{{< relref "/docs/architecture" >}}` §1）。

## 决策二：单 APK 双端

**问题。** 遥控器（TV）与触控（手机 / 平板）是两套交互，用一份还是两份产物承载？

**候选方案。** 一是拆成两个 APK / 多 module，各端独立维护；二是单 APK，在运行时按设备形态分流。前者被否决：两套产物会重复持有频道目录与播放资产，还要同步演进。

**选择理由。** 选单 APK 运行时分流。入口 `MainActivity.kt` 在 `MainActivity.kt:27` 调用 `DeviceUtils.isTvDevice`（纯判定在 `util/DeviceUtils.kt:66`）：TV 端加载 Leanback `MainBrowseFragment` 并锁横屏，触控端 `startActivity` 转到 `ui/mobile/MobileMainActivity` 后自行 `finish`。两端共用底层资产——数据来自 `LiveTvApplication.catalogStore`（`LiveTvApplication.kt:53`），播放页共享 `ui/player/NativePlayerHostActivity` 宿主，分端交互由 `ui/tv/TvPlayerActivity` 与 `ui/mobile/MobileNativePlayerActivity` 各自承接。

**代价与限制。** 全应用只有一个分流点，改动入口或触控布局必须两端真机回归——纯 JVM 单测在结构上发现不了按键与焦点问题；单 APK 同时打包两套 UI，体积略大。

**当前状态。** 已落地，分流与按键拦截细节见 `{{< relref "/docs/ui-routing" >}}`、`{{< relref "/docs/architecture" >}}` §7。

## 决策三：双源统一目录

**问题。** 首页要展示一份统一频道目录，但频道来自两个独立异步加载的来源，各自直接写同一份快照会互相覆盖。

**候选方案。** 一是各源加载完直接 `store.update()`（后者覆盖前者，否决）；二是按来源分槽持有最新快照，合并后统一写入。

**选择理由。** 选分槽合并。CCTV 提供静态元数据（`assets/cctv_channels.json`，24 个频道、无播放链接，`data/cctv/CctvChannelCatalog.kt:14` 明确 `streamUrl` 恒为空），MGTV 走公开目录在线拉取（`data/mgtv/`）。`domain/repository/CompositeCatalogCoordinator.kt:21` 以 `applySource`（`:58`）按 `isCctv` 分槽保存 `latestCctv` / `latestMgtv`，两槽齐备时用 `ChannelCatalogMerger.merge` 合并并一次写入 `ChannelCatalogStore`（`:63-64`）。关键的容错约定是：**空列表视为"本次没有新数据"，保留该来源上一次的有效槽位**，因此单源失败不会清空另一源；两槽都为空时目录才为空。

**代价与限制。** 静态 CCTV 目录要随包更新才能反映频道变化；单源失败时展示的是上一次快照，可能略旧——这是用时效性换稳定性。

**当前状态。** 已落地，合并规则与快照语义见 `{{< relref "/docs/architecture" >}}` §2。

## 决策四：双播放引擎取舍

**问题。** 两个源的播放形态不同：MGTV 目录能给出标准 HLS 地址；CCTV 频道的 `streamUrl` 恒为空，播放依赖站点自己的 JS / WASM 逻辑，无法直接交给原生播放器。

**候选方案。** 一是全源统一用 Media3 ExoPlayer——代价是 CCTV 必须先做原生 VDN 地址解析（该路线已放弃，见 `{{< relref "/docs/archive/cctv-media-pipeline" >}}`）；二是按源选引擎：MGTV 走原生、CCTV 走隔离 WebView。

**选择理由。** 选按源选引擎。MGTV 用 Media3 `ExoPlayer`（`player/PlayerManager.kt:297` 持有并复用同一实例）叠加 Anime4K 实时超分（`media/Anime4kCnnGlEffect.kt:25`，三档 OFF / STANDARD / STRONG 见 `util/VideoEnhancePolicy.kt:10`）。CCTV 因需执行站点脚本，改用隔离 WebView：`webplayer/CctvWebPlayerActivity.kt` 与 `webplayer/CctvWebEngine.kt` 承载，配套 1-Slot 相邻台预热池（`webplayer/CctvWebWarmPoolPolicy.kt`）、`previousSlot` 2 秒 TTL 热恢复（`CctvWebEngine.kt:1747` 的 `PREVIOUS_SLOT_TTL_MS = 2_000L`）、静态资源进程内 LRU 内存缓存（16MB 总量上限 / 单条 4MB / 15 分钟 TTL，`webplayer/CctvWebStaticResourceCache.kt:71-73`）。

**代价与限制。** 两套引擎并存带来跨引擎切换与代次同步复杂度（`webplayer/CrossEngineSwitchCoordinator.kt`）；WebView 预热与缓存占用额外内存；CCTV 仅触控端支持，TV 端暂不承载。

**当前状态。** 已落地，播放管线细节见 `{{< relref "/docs/media-pipeline" >}}`；被放弃的原生 VDN 路线见 `{{< relref "/docs/archive/cctv-media-pipeline" >}}`。

## 决策五：单模块极简约束

**问题。** 如何控制分层与依赖成本，让原型保持可测、可维护，又不引入重型工程负担？

**候选方案。** 一是多模块 + Hilt / Dagger / Room + 协程或 RxJava；二是单模块 + 纯 Kotlin 策略层 + JDK 自带并发原语。前者被否决：对一个原型而言，框架引入的装配与构建成本高于收益。

**选择理由。** 选极简约束。工程保持单 `app` 模块，不拆多模块、不引入 Hilt / Dagger / Room；异步只用 JDK `HttpURLConnection` / `ExecutorService` / `Handler`。分层靠包结构与测试固化：`player/` 中除 `PlayerManager.kt` 外是纯 Kotlin 策略层（`RetryPolicy` / `ChannelNavigator` / `PlaybackReducer` 等），`app/src/test/java/com/livetv/android/player/PlayerLayerPurityTest.kt` 用源码扫描强制这些文件不得引用 `android.*` / `androidx.media3.*`，仅 `player/PlayerManager.kt` 例外可依赖 Media3。

**代价与限制。** 没有 DI，就要在 `LiveTvApplication.kt` 手工装配共享对象；没有 Room，就没有结构化持久化；只用 JDK 并发原语，异步样板代码比协程多。

**当前状态。** 已落地，分层红线与验证方式见 `{{< relref "/docs/architecture" >}}` §1；架构反例见 `{{< relref "/docs/archive/audit/ARCHITECTURE_REVIEW" >}}`。

## 决策六：已放弃方案

**问题。** 记录走过又被推翻的路线，避免后来者重复踩坑——并明确哪些历史结论已经失效。

**候选方案与结论。** 以下四条均不进入现行实现，逐条标注状态：

| 已放弃方案 | 结论 | 历史证据 |
|---|---|---|
| M3U 订阅 / 本地缓存管线 | 已移除，不再是现行能力 | `{{< relref "/docs/archive/audit/TECH_DEBT" >}}`、`{{< relref "/docs/archive/audit/ROADMAP_PROPOSAL" >}}` |
| 原生 VDN + Media3 播放 CCTV | 不可行：CCTV `streamUrl` 为空、播放依赖站点 JS / WASM，改走隔离 WebView | `{{< relref "/docs/archive/cctv-media-pipeline" >}}` |
| MGTV 历史 No-Go 结论 | 已解除：本地签名已实现（`data/mgtv/MgtvSigner.kt:22`、`:33`），且 `isp2p` 已不再作为过滤条件（`data/mgtv/MgtvSourceSelector.kt:15`） | `{{< relref "/docs/archive/mgtv-gap-report" >}}` |
| 多模块 / DI 框架 | 已否决：维持单 `app` 模块 + 纯 Kotlin 策略层 | `{{< relref "/docs/archive/audit/ARCHITECTURE_REVIEW" >}}` |

**选择理由。** 现行判断一律回到当前 `main` 源码：MGTV 早已跑通真实 HTTP HLS 流，原 No-Go 的前提（签名密钥不可得）不成立，因此那三条残留结论只作为验证 / UI 缺口留存；原生 VDN 与 M3U 管线则被现实约束否决。

**代价与限制。** archive 只记录当时研究与审计结论，不作为现行说明；其中"已解除"的判断以源码为准，不能照抄档案旧结论。

**当前状态。** 四项分别处于已移除 / 不可行 / 已解除 / 已否决状态；现状以 `{{< relref "/docs/architecture" >}}`、`{{< relref "/docs/media-pipeline" >}}` 为准。

## 前置阅读

- `{{< relref "/docs/overview" >}}`——先了解产品是什么、支持哪些设备。
- `{{< relref "/docs/architecture" >}}`——现行模块结构、双源数据流与分层红线。

## 下一步

- `{{< relref "/docs/media-pipeline" >}}`——MGTV / CCTV 双引擎播放管线的实现细节。
- `{{< relref "/docs/ui-routing" >}}`——双端入口分流与播放页按键 / 焦点处理。
