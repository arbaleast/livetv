---
title: "LiveTV 架构与数据流"
linkTitle: "架构与数据流"
description: "当前 main 分支的工程形态、包结构、双源目录数据流与缓存边界——鸟瞰视角"
weight: 70
aliases: ["/docs/dev", "/docs/dev/architecture"]
---

> **读者与前提**：本文面向参与 LiveTV 开发的工程师，假设你已了解 Android/Kotlin 基础，并已按 [环境搭建]({{< relref "/docs/development" >}}) 配好构建环境。本文只给**鸟瞰**：工程形态、包结构、目录数据流与缓存边界。具体播放管线的两条链路见 [双源媒体管线]({{< relref "/docs/media-pipeline" >}})，双端入口与按键路由见 [UI 与双端路由]({{< relref "/docs/ui-routing" >}})。所有"为什么这样设计"的取舍见 [设计决策与取舍]({{< relref "/docs/design" >}})。

本文只描述**当前 `main` 分支已实现**的架构。历史研究（原生 VDN 路线、M3U/订阅管线、早期审计与目标架构）已归入 archive，不作为现行说明。源码路径均以 `app/src/main/java/com/livetv/android/` 为前缀（下文简写为包内路径）。

## 1. 工程形态与边界

**实际实现**：
- 单 `app` 模块、不拆多模块、不引入 DI 框架；同一份 APK 同时支持 Android TV（遥控器）与手机/平板（触控），无服务端、无登录、无云同步。分层取舍的理由见 [设计决策与取舍]({{< relref "/docs/design" >}})。
- 依赖见 `app/build.gradle.kts`：Media3 `exoplayer` / `ui` / `exoplayer-hls` / `media3-effect` 均为 **1.4.1**（`app/build.gradle.kts:95-98`，其中 `media3-effect:1.4.1` 是画质增强的运行时依赖）。
- 应用级共享对象在 `LiveTvApplication`：`catalogStore`（`ChannelCatalogStore`，`LiveTvApplication.kt:53`）与各目录协调器（`LiveTvApplication.kt:68-74`）。

**验证方式**：`player/PlayerLayerPurityTest`（架构约束）、`./gradlew lintDebug`。

### 分层依赖红线（强制）

下表是当前源码与测试共同约束的分层边界，新增文件前必读；越界改动会在 review 与测试中被拦截。设计动机见 [设计决策与取舍]({{< relref "/docs/design" >}})。

| 目录 | 允许依赖 | 禁止 |
|---|---|---|
| `player/`（除 `PlayerManager.kt`） | 纯 Kotlin | `android.*`、`androidx.media3.*`（由 `player/PlayerLayerPurityTest` 源码扫描强制） |
| `player/PlayerManager.kt` | Android + Media3 | 把重试 / 切台逻辑写进这里（应放 `player/RetryPolicy.kt` / `player/ChannelNavigator.kt`） |
| `domain/` | 纯 Kotlin | 依赖 `data/` 或 `android.*` |
| `data/` | `domain/` + 纯 Kotlin | 直接依赖 UI 层 |
| `util/` | 纯 Kotlin（判定逻辑）+ 框架门面 | 在 `util/` 里塞业务逻辑 |
| `ui/` | `domain/` + 必要的 `data/` 实现类 | 硬编码业务数据；自行拼装 `ChannelDataSource` |
| `ui/player/`（`NativePlayerHostActivity.kt`） | `domain/` + Android View + `PlayerManager` | 设备形态判断（分端交互由 `ui/tv/`、`ui/mobile/` 子类承接）；业务数据硬编码 |
| `ui/tv/`（`TvPlayerActivity.kt`） | `domain/` + Android View（Leanback 按键 / 焦点 / 控制条） | 触控专用控件与手势；绕过 `PlayerManager` 直接驱动 Media3 |
| `ui/mobile/`（除 `MobileChannelList.kt`） | `domain/` + Android View | 改动 `ui/player/NativePlayerHostActivity`、`player/PlayerManager.kt` 与 `ui/shared/`；引入图片加载库等重型依赖 |
| `ui/shared/`（`PlayerTransitionHelper` / `PlayerUiPreferences` / `PlayerTransitionAndPipPolicy` / `ChannelDrawerModel` / `ChannelDrawerAdapter` / `ChannelCategoryPolicy`） | `domain/` + 框架门面（Activity / SharedPreferences / 纯策略） | 直接依赖 `ui/mobile/` 或 `ui/tv/`——内含**跨端共用件**（`PlayerUiPreferences` / `PlayerTransitionAndPipPolicy` / `ChannelDrawerModel` / `ChannelDrawerAdapter`）与**手机 / `webplayer/` 专用件**（`PlayerTransitionHelper` / `ChannelCategoryPolicy`），勿假设所有条目两端通用 |

**证据**：`player/PlayerLayerPurityTest.kt` 扫描 `player/` 下 14 个纯策略文件（含 `RetryPolicy.kt`、`ChannelNavigator.kt`），断言不得 `import android.` / `import androidx.media3.`，并断言 `player/` 目录恰好等于「纯策略文件 + `PlayerManager.kt`」；表中所有目录与类均可在 `app/src/main/java/com/livetv/android/` 下逐一核对（`webplayer/` 包存在，支撑 `ui/shared/` 专用件表述）。

## 2. 目录结构：CCTV + MGTV 双源

**实际实现**：
- 聚合协调器是纯 Kotlin 的 `domain/repository/CompositeCatalogCoordinator.kt:21`，**不在** `data/catalog/`。
  - 按来源分槽：`refreshCctv` / `refreshMgtv`（`:37` / `:42`）；`applySource` 以 `isCctv` 区分槽位（`:58`），两槽齐备时调用 `ChannelCatalogMerger.merge(latestCctv, latestMgtv)`（`:63`）并 `store.update(merged)`（`:64`）。
  - `refresh(callback)` 的回调只在两侧完成后触发一次，且此时快照已写入（`:47-65`）；某源本次无新数据时保留上次有效槽位，两槽都为空才判定为空目录。
- 合并规则在 `domain/repository/ChannelCatalogMerger.kt`：CCTV 分段在前、MGTV 分段在后；空分类丢弃；同分类 id 合并频道并按 `channel.id` 去重；单侧为空保留另一侧。
- 快照语义在 `domain/repository/ChannelCatalogStore.kt`：以分类 id 去重、整体替换，顺序保持稳定。
- 两源加载器：
  - CCTV：`data/cctv/CctvCatalogCoordinator.kt`，读取随包静态元数据 `assets/cctv_channels.json`；`cctv:` 频道的 `streamUrl` 恒为空（仅元数据，无播放地址）。
  - MGTV：`data/mgtv/MgtvCatalogCoordinator.kt`，经 `MgtvCatalogFetcher.fetchCatalog()` 从公开目录接口在线拉取并解析。
- **随包 assets 只有** `assets/cctv_channels.json` 与 `assets/cctv_4k_vod_pool.json`（另有着色器目录 `assets/shaders/`、`assets/ad_kws/`）。历史上曾出现的 `channels.json` / `sample.m3u` 及其订阅管线**已全部移除**，不再存在。

**验证方式**：`CctvChannelCatalogTest`、`ChannelCatalogMergerTest`、`CompositeCatalogCoordinatorTest`、`CctvCatalogSourceGuardTest`（守卫 CCTV 目录源码与 assets 不含播放地址/签名/凭据）。

## 3. 缓存与持久化边界

**实际实现**：
- **频道目录 + 播放地址只存内存**：`ChannelCatalogStore`（`LiveTvApplication.kt:53` 单例）与各协调器快照（`CompositeCatalogCoordinator.kt:33-34`）、`StreamRefreshCoordinator`（`:30-32` 内存缓存带时间戳）均为进程内对象，进程结束即失效。
- **SharedPreferences 只存持久偏好**：`PlayerUiPreferences`（画质档位、UI 开关）、设备 UUID、收藏频道 id 等。
- **磁盘缓存是两类**：加载文案资源（由 `LiveTvApplication.kt:125` 装载）与 CCTV WebView 静态资源（`webplayer/CctvWebStaticResourceCache.kt:84`，JS/CSS/WASM 等，LRU 策略，上限 16MB / 单条 4MB / TTL 15 分钟，见 `:71-73`）。二者都不是"频道目录缓存"。

**验证方式**：`StreamRefreshCoordinatorTest`（缓存复用、临期刷新）、`ChannelCatalogStoreTest`（快照语义）、`webplayer/CctvWebStaticResourceCacheTest`。

## 4. 播放引擎鸟瞰

两类频道走两条互不污染的链路，细节见 [双源媒体管线]({{< relref "/docs/media-pipeline" >}})：

- **MGTV**（`mgtv:`）：纯 Kotlin 数据层完成本地签名与选源，UI 层经 Media3 ExoPlayer 播放；画质增强 Anime4K 已合入主线。
- **CCTV**（`cctv:`）：`streamUrl` 恒为空，手机/平板端由隔离 WebView 承载播放并支持切台；TV 端不展示 CCTV。

路由由纯策略 `util/TvChannelRoutePolicy.kt` 决定（`:26-31`：`cctv:` → 不支持/隔离 WebView，`mgtv:` 或有 `streamUrl` → 原生播放）。

**验证方式**：`TvChannelRoutePolicyTest`，以及两条链路各自的测试（见 [双源媒体管线]({{< relref "/docs/media-pipeline" >}})）。

## 5. 双端入口鸟瞰

`MainActivity.kt:27-28` 按 `DeviceUtils.isTvDevice` 分流：TV 设备加载 Leanback `MainBrowseFragment`，手机/平板转交 `MobileMainActivity`（RecyclerView 触控网格）。播放页共享宿主 `ui/player/NativePlayerHostActivity.kt`（只依赖 domain + Android View + `PlayerManager`，不做设备形态判断、不硬编码业务数据），TV 端 `TvPlayerActivity`、触控端 `MobileNativePlayerActivity` 各自承接专属交互。按键拦截、焦点策略、旋转策略的细节见 [UI 与双端路由]({{< relref "/docs/ui-routing" >}})。

**验证方式**：`DeviceUtilsTest`、`MobileHomeLayoutGuardTest`、双端真机回归（见 [测试策略]({{< relref "/docs/testing" >}})）。

## 6. 已知技术债（当前状态）

| # | 条目 | 当前状态 | 证据 |
|---|---|---|---|
| #29 | 302 跟随沿用原请求头 | **已修复**：逐跳清空重过滤、Host 白名单强制 | `media/ScopedHeaderDataSourceFactory.kt:83-88` |
| #31 | 手机端独立分组/双端接入 | **手机与 TV 均已接入**：TV 浏览页展示 MGTV 分段并可进播放页 | `util/TvChannelRoutePolicy.kt`、`MainBrowseFragment` |
| L2 | 仪器测试（`androidTest`） | 未建立：无 `androidTest` 源集、无 `androidx.test` 依赖 | [测试策略]({{< relref "/docs/testing" >}}) |
| — | CCTV/订阅历史管线 | 已移除，相关内容归档于 archive | 随包 assets 仅见 §2 |

更完整的历史技术债编号与目标架构设计见归档 [ARCHITECTURE_REVIEW]({{< relref "/docs/archive/audit/ARCHITECTURE_REVIEW" >}})、[TECH_DEBT]({{< relref "/docs/archive/audit/TECH_DEBT" >}})。

## 前置阅读 / 下一步

- **前置阅读**：[设计决策与取舍]({{< relref "/docs/design" >}})、[环境搭建]({{< relref "/docs/development" >}})
- **下一步**：[双源媒体管线]({{< relref "/docs/media-pipeline" >}})（两条播放链路的细节）、[UI 与双端路由]({{< relref "/docs/ui-routing" >}})（双端入口与按键）
