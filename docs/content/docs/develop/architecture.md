---
title: 代码地图与分层架构
linkTitle: 代码地图与架构
description: LiveTV 单模块包结构、真实依赖边界守卫、LIVE 与 VOD 双主链路数据流及双端 UI 路由协作
weight: 20
aliases: ["/docs/architecture", "/docs/dev/architecture"]
params:
  doc_status: implemented
---

LiveTV 采用**单 `app` 模块极简工程形态**：不引入 Hilt / Dagger / Room / Retrofit / OkHttp；对象装配分为根包 `LiveTvApplication`（直播目录、流解析、EPG、更新与跨层回调注入）与 `ui/vod/VodHostWiring`（VOD 站点插件装配、缓存与会话解析器包装）。并发模型分层清晰：UI 侧（如 `VodSearchActivity`、`VodDetailActivity`）使用 `lifecycleScope` 协程调度，底层解析与播放控制面采用 Java `ExecutorService` / `Handler` + `VodControlCancellation.Scope` 与世代号（`generation`）取消。

## 1. 源码包职责与依赖守卫

| 源码包 | 核心职责 | 依赖特征与守卫 |
|---|---|---|
| `domain/` | 频道、流、VOD 领域模型、策略与纯 UI 归约（`domain/vod/ui/`） | **纯 Kotlin**，零 `android.*` / `androidx.*` 及上层依赖（`ArchitecturePackageBoundaryTest` + `PlayerLayerPurityTest` 守卫） |
| `data/` | CCTV / MGTV / VOD 抓取解析、插件装配（`VodSitePluginAssembly`）、更新、设置备份与缓存协调 | 含部分 `SharedPreferences` / `Context` 存储实现；**严禁反向依赖 `ui/`** |
| `player/` | `PlayerManager`（Media3 宿主桥接）与纯 Kotlin 重试/切台/广告静音状态机 | 除 `PlayerManager` 外零 Android 依赖；**严禁依赖 `data/` 与 `ui/`** |
| `media/` | `ScopedHeaderDataSourceFactory`、CCTV wasm 解密、Anime4K 超分、sherpa-onnx 广告语音检测、VOD 媒体缓存与预取 | 多链路共享 Media3 扩展；**严禁依赖 `data/` 与 `ui/`** |
| `webplayer/` | 手机端 CCTV 隔离 WebView 引擎、宿主与跨引擎切换 | 保留既有与 `ui/mobile/`、`ui/shared/`、`data/cctv/` 的耦合（后续独立收拢） |
| `ui/` | 双端首页、原生播放宿主、`ui/vod/` 纵向切片与 `ui/shared/` | `ui/tv/` 与 `ui/mobile/` **严禁互相引用**（已纳入守卫单测） |
| `util/` | 设备形态、按键映射、超分档位等无状态横切策略与轻量系统门面 | 按需复用，不构成独立业务层 |

## 2. 系统全景分层与真实依赖图

> 已通过 `ArchitecturePackageBoundaryTest` 静态锁死 `data → ui`、`media → ui`、`player → data`、`media → data`、`ui/tv ↔ ui/mobile` 及 `domain → 任意上层/Android` 全部为 **0 违规**。

```mermaid
flowchart TB
    App["LiveTvApplication / MainActivity（根包装配与入口分流）"]
    UI["ui/（ui/tv ⟂ ui/mobile · ui/player · ui/vod · ui/shared）"]
    Web["webplayer/（手机端 CCTV 隔离 WebView）"]
    Data["data/（cctv · mgtv · vod 插件装配 · cache · settings · update）"]
    Player["player/（PlayerManager + 纯 Kotlin 状态机）"]
    Media["media/（DataSource · 解密 · 超分 · 广告检测 · VodMediaCache）"]
    Domain["domain/（纯 Kotlin 领域模型 · 策略 · 纯 UI 归约）"]
    Util["util/（横切策略与轻量门面）"]

    App --> UI
    App --> Data
    App --> Media
    App --> Domain

    UI --> Data
    UI --> Player
    UI --> Media
    UI --> Domain
    UI --> Util
    UI -.-> Web

    Data --> Domain
    Data --> Util
    Player --> Domain
    Player --> Util
    Media --> Domain
    Media --> Util

    Player -.-> Media
    Media -.-> Player
    Web -.-> UI
    Web -.-> Data
    Web -.-> Player
    Web -.-> Domain
```

## 3. LIVE 与 VOD 双主链路运行时数据流

```mermaid
flowchart LR
    subgraph LIVE["LIVE 直播主链路"]
        LiveHome["TV / 手机首页"] --> CompCat["CompositeCatalogCoordinator"]
        CompCat --> CctvCat["CctvCatalogCoordinator（assets 静态名录）"]
        CompCat --> MgtvCat["MgtvCatalogCoordinator（在线公开目录）"]
        CctvCat --> Store["ChannelCatalogStore"]
        MgtvCat --> Store
        Store --> Route["RoutingStreamResolver"]
        Route -->|"mgtv:"| MgtvRes["MgtvStreamResolver（签名选源）"]
        Route -->|"cctv:"| CctvRes["CctvDnStreamResolver（本地鉴权 + wasm 解密）"]
        MgtvRes --> LivePM["PlayerManager + AdAudioDetector（广告静音仅 LIVE 注入）"]
        CctvRes --> LivePM
        LivePM --> LiveM3["Media3 硬解 + ScopedHeaderDataSourceFactory"]
        CctvRes -.->|"手机原生失效兜底 / cctv4k 轮播"| WebFB["CctvWebPlayerActivity（cctv4k 仅走 Mobile WebView）"]
    end

    subgraph VOD["VOD 点播主链路"]
        VodSearch["VodSearchActivity（L1.5 仅调 TMDB 元数据）"] --> VodDetail["VodDetailActivity（TMDB 详情 + 后台整季可用性检查）"]
        VodDetail --> VodCoord["VodPlaybackCoordinator（L3 渐进式起播与故障转移）"]
        VodDetail --> WorkRes["VodWorkCandidateResolver"]
        VodCoord --> WorkRes
        WorkRes --> Assembly["VodSitePluginAssembly（单飞懒加载：ikanbot → ncat22 → xingfan；pomo 默认关闭）"]
        VodCoord --> VodPM["PlayerManager.playVod + VodSessionController"]
        VodPM --> Assembly
        VodPM --> VodM3["Media3 + ScopedHeaderDataSourceFactory + VodMediaCache"]
    end
```

## 4. 双端 UI 路由与宿主协作图

```mermaid
flowchart LR
    Launch["MainActivity（DeviceUtils 判设备形态）"] -->|"TV / 遥控器"| TvHome["MainBrowseFragment（Leanback 首页）"]
    Launch -->|"手机 / 平板"| MobHome["MobileMainActivity（ViewPager2 首页）"]

    TvHome -->|"直播频道"| TvPlay["TvPlayerActivity（继承 NativePlayerHostActivity · TV 无 WebView 兜底）"]
    MobHome -->|"直播频道"| MobPlay["MobilePlayerActivity（继承 NativePlayerHostActivity）"]
    MobPlay -->|"CCTV 4K 或原生失效"| MobWeb["CctvWebPlayerActivity（仅手机端）"]

    TvHome -->|"点播入口"| VodCat["VodCatalogActivity（双端共享）"]
    MobHome -->|"点播入口"| VodCat
    VodCat --> VodSearchPage["VodSearchActivity（双端共享）"]
    VodCat --> VodDet["VodDetailActivity（双端共享）"]
    VodSearchPage --> VodDet
    VodDet -->|"VodNavigationHolder 内存令牌"| VodPlay["VodPlayerActivity（双端共享）"]
```

## 5. 改动架构层时的必跑检查

- 改动任意跨包依赖或 `player/` / `domain/` / `data/` / `media/` / `ui/` 结构后，必跑：
  `./gradlew testDebugUnitTest --tests "*ArchitecturePackageBoundaryTest" --tests "*PlayerLayerPurityTest" --console=plain --no-daemon`
- 交付前运行全量门禁：`./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon`

理解全局骨架后，继续阅读数据入口：[数据架构：结构、处理与存储]({{< relref "/docs/develop/data" >}})。
