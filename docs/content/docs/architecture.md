---
title: "LiveTV 架构与数据流"
linkTitle: "架构与数据流"
description: "当前 main 分支的工程形态、分层边界、双源数据流与缓存边界——鸟瞰视角"
weight: 70
aliases: ["/docs/dev", "/docs/dev/architecture"]
---

> **前置阅读**：先读 [设计决策与取舍]({{< relref "/docs/design" >}})（为什么这样设计）与 [环境搭建]({{< relref "/docs/development" >}})（把构建环境配好），再来读本文。

> **读者与前提**：本文面向刚接触 LiveTV 代码的 Android / Kotlin 开发者，只给**鸟瞰**——工程形态、包结构、目录数据流与缓存边界。播放管线的两条链路见 [双源媒体管线]({{< relref "/docs/media-pipeline" >}})，双端入口与按键路由见 [UI 与双端路由]({{< relref "/docs/ui-routing" >}})。所有"为什么这样设计"的取舍见 [设计决策与取舍]({{< relref "/docs/design" >}})。

本文只描述**当前 `main` 分支已实现**的架构。历史研究（原生 VDN 路线、M3U/订阅管线、早期审计与目标架构）已归入 archive，不作为现行说明。源码路径均以 `app/src/main/java/com/livetv/android/` 为前缀（下文简写为包内路径）。

## 30 秒运行地图

先用一分钟看懂 LiveTV 怎么跑起来，再进细节。四个要点：

- **一个 APK**：没有服务端、没有登录。
- **按设备形态分流**：遥控器设备（Android TV）留在入口页加载 Leanback 浏览界面；触屏设备（手机/平板）转到触控首页。
- **一份频道目录**：CCTV 静态元数据与 MGTV 在线目录两路各自异步拉取，在内存合并成一份快照；任一源失败都不拖垮另一个。
- **按频道 id 前缀分流播放**：`mgtv:` 走 Media3 原生播放（可叠加 Anime4K 超分）；`cctv:` 因播放依赖站点脚本而走隔离 WebView。两个引擎互不污染。

```mermaid
flowchart TD
    A[单个 APK 启动] --> B{设备形态判定}
    B -->|TV/遥控器| C[Leanback 浏览首页]
    B -->|手机/平板触控| D[触控首页]
    C --> E[统一频道目录]
    D --> E
    F[CCTV 静态元数据] --> E
    G[MGTV 在线目录] --> E
    E --> H{频道 id 前缀路由}
    H -->|mgtv:| I[Media3 播放引擎]
    H -->|cctv:| J[隔离 WebView 播放引擎]
    I --> K[可叠加 Anime4K 超分]
    J --> L[仅触控端, TV 不展示 CCTV]
```

下面各节把这张图拆开讲。每套机制在全站只有一个权威落点；本文讲清"是什么、边界在哪"，具体实现与取舍分别跳到相邻文档。

## 1. 工程形态与关键术语

**实际实现**：

- 单 `app` 模块，不拆多模块、不引入 DI 框架；一份 APK 同时支持 Android TV（遥控器）与手机/平板（触控），无服务端、无登录、无云同步。
- 核心依赖见 `app/build.gradle.kts`：Media3 `exoplayer` / `ui` / `exoplayer-hls` / `media3-effect` 均为 **1.4.1**（`app/build.gradle.kts:95-98`，其中 `media3-effect:1.4.1` 是画质增强的运行时依赖）。
- 应用级共享对象在 `LiveTvApplication`：目录快照 `catalogStore`（`LiveTvApplication.kt:53`）与各目录协调器（`LiveTvApplication.kt:68-74`）。

**关键术语（大白话）**：

| 术语 | 一句话解释 |
|---|---|
| Leanback | Android 官方给电视做的界面组件库，一切围绕遥控器方向键焦点和确认键，不是触摸。 |
| Media3 / ExoPlayer | Android 官方播放引擎，负责把网络视频流解码出画面；MGTV 频道由它播放。 |
| 隔离 WebView | 嵌在应用里的浏览器视图，但限定了能加载哪些资源、能跳转到哪里，用来安全承载依赖站点脚本的 CCTV 频道页。 |
| 内存快照 | 一份只存在进程内存里的目录数据，进程结束即消失；它不是数据库、也不写磁盘。 |

为什么选"双引擎"而不是全用 Media3？这是设计取舍，见 [设计决策与取舍]({{< relref "/docs/design" >}})。

## 2. 分层与依赖边界

先用白话说明各层各自负责什么：**`domain/`** 是与 Android 无关的业务模型和规则（频道、目录快照、流解析策略）；**`data/`** 负责从网络或 assets 取数并解析成 domain 模型；**`player/`** 是播放状态机与纯策略（重试、切台、状态归约），要能脱离 Android 单测；**`media/`** 放与 Media3 绑定的适配与特效；**`util/`** 放纯判定逻辑与框架门面；**`ui/`** 是界面与交互，按 TV / 触控 / 共用宿主再细分。

为什么要这样切：核心目的是让**业务规则可被 JVM 单测直接覆盖**（不依赖模拟器），并防止播放流程里的重试/切台逻辑渗进界面或反向污染数据层。下面的红线表是当前源码与测试共同约束的边界，新增文件前必读；越界改动会在 review 与测试中被拦截。

| 目录 | 允许依赖 | 禁止 | 原因 |
|---|---|---|---|
| `player/`（除 `PlayerManager.kt`） | 纯 Kotlin | `android.*`、`androidx.media3.*` | 这些策略必须能在 JVM 上单测，一旦依赖 Android/Media3 就失去该能力 |
| `player/PlayerManager.kt` | Android + Media3 | 把重试 / 切台逻辑写进这里 | 重试/切台属可测策略，应放 `RetryPolicy.kt` / `ChannelNavigator.kt` |
| `domain/` | 纯 Kotlin | 依赖 `data/` 或 `android.*` | 业务模型不能反向依赖具体实现或平台框架 |
| `data/` | `domain/` + 纯 Kotlin | 直接依赖 UI 层 | 取数层与界面解耦，便于替换数据源 |
| `util/` | 纯 Kotlin（判定逻辑）+ 框架门面 | 在 `util/` 里塞业务逻辑 | 业务规则归 `domain/`，util 只做判定与门面 |
| `ui/` | `domain/` + 必要的 `data/` 实现类 | 硬编码业务数据；自行拼装 `ChannelDataSource` | 频道数据只能来自目录源，写死会让数据层形同虚设 |
| `ui/player/`（`NativePlayerHostActivity.kt`） | `domain/` + Android View + `PlayerManager` | 设备形态判断；业务数据硬编码 | 宿主两端共用，形态判断交给 `ui/tv/`、`ui/mobile/` 子类 |
| `ui/tv/`（`TvPlayerActivity.kt`） | `domain/` + Android View（Leanback 按键 / 焦点 / 控制条） | 触控专用控件与手势；绕过 `PlayerManager` 直接驱动 Media3 | 电视端只走遥控器路径，播放统一经 `PlayerManager`，避免两套播放状态 |
| `ui/mobile/`（除 `MobileChannelList.kt`） | `domain/` + Android View | 改动 `ui/player/NativePlayerHostActivity`、`player/PlayerManager.kt` 与 `ui/shared/`；引入图片加载库等重型依赖 | 手机端是独立分支，不能反向修改共用宿主与策略 |
| `ui/shared/`（`PlayerTransitionHelper` / `PlayerUiPreferences` / `PlayerTransitionAndPipPolicy` / `ChannelDrawerModel` / `ChannelDrawerAdapter` / `ChannelCategoryPolicy`） | `domain/` + 框架门面（Activity / SharedPreferences / 纯策略） | 直接依赖 `ui/mobile/` 或 `ui/tv/` | 内含**跨端共用件**（`PlayerUiPreferences` / `PlayerTransitionAndPipPolicy` / `ChannelDrawerModel` / `ChannelDrawerAdapter`）与**手机 / `webplayer/` 专用件**（`PlayerTransitionHelper` / `ChannelCategoryPolicy`），不能假设每条两端通用 |

**自动化守卫**：`player/PlayerLayerPurityTest.kt` 用源码扫描强制执行上表第一行——它的 `pureFiles` 列出 **13 个**纯策略文件（含 `RetryPolicy.kt`、`ChannelNavigator.kt`，见 `PlayerLayerPurityTest.kt:20-35`），断言这些文件不得 `import android.` / `import androidx.media3.`；并断言 `player/` 目录恰好等于「这 13 个纯策略文件 + `PlayerManager.kt`」（共 14 个文件，`PlayerLayerPurityTest.kt:71-80`）。表中所有目录与类均可在 `app/src/main/java/com/livetv/android/` 下逐一核对。

## 3. 双源数据流鸟瞰

数据流形状一句话：**两源各自异步拉取 → 按来源分槽保存 → 两槽齐备时合并一次写入单 store**。

```mermaid
flowchart LR
    A["CCTV 源<br/>assets/cctv_channels.json"] -->|按来源分槽| C["CompositeCatalogCoordinator<br/>两槽持有快照"]
    B["MGTV 源<br/>在线目录接口"] -->|按来源分槽| C
    C -->|两槽齐备时合并一次| D["ChannelCatalogMerger.merge"]
    D --> E["store.update<br/>单 store 快照"]
```

**源码坐标**（聚合协调器是纯 Kotlin 的 `domain/repository/CompositeCatalogCoordinator.kt:21`，**不是** `data/catalog/`）：

| 环节 | 位置 | 行为 |
|---|---|---|
| 分槽 | `CompositeCatalogCoordinator.applySource`（`:58`） | 按 `isCctv` 落到对应槽位 |
| 合并 | `ChannelCatalogMerger.merge`（`:63`） | 两槽齐备时触发 |
| 写入 | `store.update`（`:64`） | 合并结果一次写入单 store |
| 空目录判定 | 同文件 | 某源本次无数据保留上次槽位，两槽都空才判为空 |

**两源入口**：CCTV 读随包静态元数据 `assets/cctv_channels.json`（`cctv:` 频道 `streamUrl` 恒为空）；MGTV 经 `data/mgtv/MgtvCatalogCoordinator.kt` 在线拉取并解析。

随包 assets 只有 `assets/cctv_channels.json`、`assets/cctv_4k_vod_pool.json`（另有着色器目录 `assets/shaders/`、`assets/ad_kws/`）；历史上的 `channels.json` / `sample.m3u` 及订阅管线已全部移除。

**更新检测**是一条独立于目录/播放的支线，也已接入：应用升级检查由 `data/update/AppUpdateCoordinator.kt:61` 的 `checkForUpdates` 驱动，策略在 `AppUpdatePolicy.kt`、清单解析在 `AppUpdateManifest.kt`、下载在 `AppUpdateHttpClient.kt`；TV 与触控首页分别在 `ui/MainBrowseFragment.kt:335` 与 `ui/mobile/MobileMainActivity.kt:437` 触发，命中后弹 `TvUpdateDialog` / `MobileUpdateDialog`。它与用户手动下载安装（见 [安装与首次启动]({{< relref "/docs/install" >}})）互补。

合并规则、快照语义、各加载器真实方法名与相关测试属于管线细节，见 [双源媒体管线]({{< relref "/docs/media-pipeline" >}}) §1。

## 4. 缓存与持久化对照表

| 存储介质 | 存放内容 | 生命周期 | 重启后是否保留 |
|---|---|---|---|
| 进程内存 | 频道目录快照 `ChannelCatalogStore`（`LiveTvApplication.kt:53`）、双源最新槽（`CompositeCatalogCoordinator.kt:33-34`）、流地址缓存 `StreamRefreshCoordinator`（`:30-32`，带时间戳） | 进程存活期 | 否，进程结束即失效 |
| SharedPreferences | 画质档位与 UI 开关（`PlayerUiPreferences`）、设备 UUID、收藏频道 id | 跟着应用安装长期存在 | 是 |
| 进程内内存 LRU 缓存（CCTV WebView 静态资源） | JS / CSS / WASM 等，`webplayer/CctvWebStaticResourceCache.kt:84`（`LinkedHashMap` 内存 LRU），上限 16MB / 单条 4MB / TTL 15 分钟（`:71-73`） | 进程存活期，受 LRU 与 TTL 约束 | 否，重启即清空 |
| 磁盘（加载文案资源） | 加载提示文案，由 `LiveTvApplication.kt:125` 装载 | 随资源更新 | 是 |

要点：**频道目录、播放地址与 CCTV 静态资源缓存都只在内存**，重启后重新拉取或预热；唯一的磁盘项是加载文案资源，它不是"频道目录缓存"。CCTV WebView 静态资源缓存的实现细节见 [双源媒体管线]({{< relref "/docs/media-pipeline" >}}) §3。

## 5. 播放引擎与双端入口鸟瞰

**唯一分流点**：`MainActivity.kt:27-28` 用 `DeviceUtils.isTvDevice` 判定设备形态——TV 留在入口页加载 Leanback `MainBrowseFragment`，手机/平板转交 `ui/mobile/MobileMainActivity`。播放页共享宿主 `ui/player/NativePlayerHostActivity.kt`（只依赖 domain + Android View + `PlayerManager`，不做设备形态判断、不硬编码业务数据），TV 端 `TvPlayerActivity`、触控端 `MobileNativePlayerActivity` 各自承接专属交互。

**路由规则**：纯策略 `util/TvChannelRoutePolicy.kt:26-31` 按前缀分发——`cctv:` 路由到隔离 WebView，`mgtv:` 或有 `streamUrl` 的路由到原生播放；TV 浏览页不展示 CCTV 分段。

两条播放链路的内部实现（签名、选源、302 处理、Anime4K 超分、1-Slot 预热、2s TTL 保活等）见 [双源媒体管线]({{< relref "/docs/media-pipeline" >}})；按键拦截、焦点记忆与按端旋转策略见 [UI 与双端路由]({{< relref "/docs/ui-routing" >}})。

## 6. 已知技术债（当前状态）

| # | 条目 | 当前状态 | 证据 |
|---|---|---|---|
| #29 | 302 跟随沿用原请求头 | **已修复**：逐跳清空重过滤、Host 白名单强制 | `media/ScopedHeaderDataSourceFactory.kt:83-88` |
| #31 | 手机端独立分组 / 双端接入 | **手机与 TV 均已接入**：TV 浏览页展示 MGTV 分段并可进播放页 | `util/TvChannelRoutePolicy.kt`、`MainBrowseFragment` |
| L2 | 仪器测试（`androidTest`） | 未建立：无 `androidTest` 源集、无 `androidx.test` 依赖 | [测试策略]({{< relref "/docs/testing" >}}) |
| — | CCTV / 订阅历史管线 | 已移除，相关内容归档于 archive | 随包 assets 仅见 §3 |

更完整的历史技术债编号与目标架构设计见归档 [ARCHITECTURE_REVIEW]({{< relref "/docs/archive/audit/ARCHITECTURE_REVIEW" >}})、[TECH_DEBT]({{< relref "/docs/archive/audit/TECH_DEBT" >}})。

## 前置阅读 / 下一步

- **前置阅读**：[设计决策与取舍]({{< relref "/docs/design" >}})、[环境搭建]({{< relref "/docs/development" >}})
- **下一步**：[双源媒体管线]({{< relref "/docs/media-pipeline" >}})（两条播放链路的细节）、[UI 与双端路由]({{< relref "/docs/ui-routing" >}})（双端入口与按键）、[测试策略]({{< relref "/docs/testing" >}})
