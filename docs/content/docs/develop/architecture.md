---
title: 架构图
linkTitle: 架构图
description: LiveTV 单模块分层依赖图、直播与点播核心业务链路、七个顶层包边界及双端承载矩阵
weight: 20
aliases: ["/docs/architecture", "/docs/dev/architecture"]
params:
  doc_status: implemented
---

LiveTV 采用单 `app` 模块工程形态，以包级边界替代多 Gradle 模块。业务层未直接引入 Hilt、Dagger、Room、Retrofit 或 OkHttp 作为依赖注入、持久化或网络框架；底层抓取与播控以 Java `ExecutorService`、`Handler` 与世代号（`generation`）取消模型为主，仅部分点播界面使用 `lifecycleScope` 协程调度，不以协程作为全仓主要异步模型。

对象装配分为根包 `LiveTvApplication`（直播目录、流解析、节目单、应用更新与跨层回调）与 `ui/vod/VodHostWiring`（点播站点插件、缓存与会话解析）。核心架构约束如下：

- 纯 Kotlin 领域层：`domain/` 零 Android 依赖，集中承载模型、规则与纯界面归约。
- 直播与点播隔离：两条业务拥有独立的目录、解析、会话与播放入口，互不复用状态机。
- 原生与 WebView 引擎隔离：`media/` 原生播放扩展与 `webplayer/` 隔离 WebView 引擎不共享底层生命周期。
- 端侧交互隔离：`ui/tv/` 与 `ui/mobile/` 共享业务数据与播控能力，各自隔离遥控器焦点、触控手势与界面生命周期。

## 1. 系统分层与包依赖

```mermaid
flowchart TB
    App["LiveTvApplication / MainActivity<br/>入口分流与装配"]

    subgraph UI["ui/（界面与交互层）"]
        UiTv["ui/tv/<br/>TV 遥控器端"]
        UiMob["ui/mobile/<br/>手机 / 平板端"]
        UiVod["ui/vod/<br/>点播界面与会话协调"]
        UiPlayer["ui/player/<br/>原生播放宿主基类"]
        UiShared["ui/shared/<br/>双端共享组件与浮层"]
        UiTv --> UiShared
        UiMob --> UiShared
        UiTv --> UiPlayer
        UiMob --> UiPlayer
        UiVod --> UiShared
        UiVod -.->|"现行复用触控 Chrome 与弹窗"| UiMob
    end

    Player["player/<br/>PlayerManager + 纯 Kotlin 播控状态机"]
    Data["data/<br/>抓取解析 · 插件装配 · 缓存 · 设置 · 更新"]

    subgraph Infra["并行播放基础设施（不共享底层生命周期）"]
        Media["media/<br/>Media3 原生扩展"]
        Web["webplayer/<br/>手机端 CCTV 隔离 WebView"]
    end

    Domain["domain/<br/>纯 Kotlin 领域模型 · 策略 · 纯 UI 归约"]

    App --> UI

    UI --> Player
    UI --> Data
    UI --> Media
    UI --> Web
    UI --> Domain

    Player --> Media
    Player --> Domain
    Media --> Domain

    Data --> Domain
    Web -.->|"既有跨层耦合"| Data
    Web -.->|"既有跨层耦合"| Player
    Web -.->|"既有跨层耦合"| UI
    Web --> Domain
```

> [!NOTE] 装配与通用工具层说明
> `LiveTvApplication.onCreate` 负责装配 `data/`、`media/`、`domain/` 等基础组件与跨层委托，图 1 仅保留 `App --> UI` 主入口连线以避免中心放射网；`util/` 作为无业务归属的通用工具层供各层按需调用，不构成独立业务层级，故不在主依赖图中连线。

## 2. 核心业务链路（直播与点播）

```mermaid
flowchart LR
    Launch["MainActivity<br/>设备形态分流"]

    subgraph Entry["端侧入口"]
        TvHome["TV 端<br/>MainBrowseFragment"]
        MobHome["手机 / 平板端<br/>MobileMainActivity"]
    end

    subgraph LivePath["直播主链路"]
        LiveCat["CompositeCatalogCoordinator<br/>CCTV 静态名录 + MGTV 在线目录"]
        LiveRoute["RoutingStreamResolver<br/>业务源路由"]
        MgtvRes["mgtv: MgtvStreamResolver<br/>签名选源"]
        CctvRes["cctv: CctvDnStreamResolver<br/>本地鉴权"]
    end

    subgraph VodPath["VOD 独立会话链路"]
        VodUi["VodCatalogPaneController<br/>VodSearchActivity / VodDetailActivity"]
        VodCoord["VodPlaybackCoordinator<br/>独立会话与故障转移"]
        VodPlugin["VodSitePluginAssembly<br/>ikanbot → ncat22 → xingfan → xifang → jisuzhuiju"]
    end

    subgraph Engine["播放引擎层"]
        NativeEngine["media/ 原生引擎<br/>Media3 · 解密 · 超分 · 广告检测 · 缓存"]
        WebEngine["webplayer/ 手机端兜底引擎<br/>CctvWebPlayerActivity（仅手机端）"]
    end

    Launch -->|"TV"| TvHome
    Launch -->|"Mobile"| MobHome

    TvHome --> LiveCat
    MobHome --> LiveCat
    LiveCat --> LiveRoute
    LiveRoute -->|"mgtv:"| MgtvRes
    LiveRoute -->|"cctv:"| CctvRes

    MgtvRes --> NativeEngine
    CctvRes --> NativeEngine
    CctvRes -.->|"手机原生失效 / CCTV 4K 轮播"| WebEngine

    MobHome --> VodUi
    VodUi --> VodCoord
    VodCoord --> VodPlugin
    VodPlugin --> NativeEngine
```

应用更新链路（`data/update/` 与 `ui/shared/` 更新弹窗）作为独立后台支线运行，不接入直播或点播主播放链路。

## 3. 七个顶层包职责与准入边界

| 顶层包 | 核心职责 | 准入边界 |
|---|---|---|
| `domain/` | 频道、流、节目单、点播领域模型、匹配与切台策略；其中 `domain/vod/ui/` 承接零 Android 依赖的纯 Kotlin 界面状态归约与展示规约（如 `VodPlaybackUiReducer`） | 仅允许纯 Kotlin 代码；禁止任何 `android.*`、`androidx.*` 与上层包引用 |
| `data/` | 数据访问与外部站点 / 服务适配（CCTV / MGTV / VOD 单站解析、HTTP 控制、榜单与目录加载、站点插件装配、节目单、缓存协调、设置备份与应用更新） | 允许网络、存储与系统 `Context`；严禁反向引用 `ui/` 与 `media/` |
| `player/` | `PlayerManager`（Media3 宿主桥接）与纯 Kotlin 重试、切台、自动静音状态机 | 除 `PlayerManager` 桥接外保持零 Android 依赖；严禁引用 `data/` 与 `ui/` |
| `media/` | Media3 原生播放扩展，内部分为四类逻辑分组：`source`（自定义 `DataSource`、防盗链头隔离、HLS 广告切片过滤、点播媒体缓存与预取）、`transform`（CCTV 原生分片解密）、`video effect`（Anime4K 与 CAS 着色器超分）、`audio analysis`（广告音频采样与语音检测） | 仅放 Media3 管线扩展，不拆包、不新增模块；严禁引用 `data/`、`ui/` 与 `player/` |
| `webplayer/` | 手机端 CCTV 隔离 WebView 引擎、预热保活与跨引擎切换 | 仅承载手机端网页兜底闭环；不与 `media/` 共享底层生命周期 |
| `ui/` | 承接页面宿主（Activity）、UI 控制器与局部会话协调（如 `ui/vod/` 中的 `VodPlaybackCoordinator`）三类角色，涵盖双端入口首页（`ui/tv/`、`ui/mobile/`）、原生播放宿主基类（`ui/player/`）、点播页面切片（`ui/vod/`）与双端共享组件（`ui/shared/`） | `ui/tv/` 与 `ui/mobile/` 严禁互引；端侧交互与手势各自收口 |
| `util/` | 仅保留纯通用、无业务语义的轻量工具与系统门面 | 收紧准入：领域规则归 `domain/`，播放策略归 `player/`，设备与媒体能力归对应基础设施 |

## 4. TV 与 Mobile 端侧边界矩阵

| 能力维度 | 共享范围（业务与状态协调） | TV 端现状（`ui/tv/`） | Mobile 端现状（`ui/mobile/` 与 `ui/vod/`） |
|---|---|---|---|
| 入口分流 | `MainActivity` 按设备形态路由 | `MainBrowseFragment`（Leanback 焦点首页） | `MobileMainActivity`（ViewPager2 首页 + 悬浮底栏） |
| 直播播放 | `CompositeCatalogCoordinator`、`RoutingStreamResolver`、`PlayerManager`、`NativePlayerHostActivity` | `TvPlayerActivity`（遥控器按键与 D-Pad 焦点交互） | `MobilePlayerActivity`（触控手势与浮层控制条） |
| CCTV 网页兜底与 4K 轮播 | 无跨端共享 | 暂不支持（TV 端无 WebView 兜底） | `CctvWebPlayerActivity`（仅手机端，承接原生失效兜底与 4K 轮播） |
| VOD 点播 | `domain/vod/`、`data/vod/`、`VodPlaybackCoordinator`、`PlayerManager` 点播能力 | 暂未接入入口（`ui/tv/` 无点播页面跳转） | `VodCatalogPaneController`、`VodSearchActivity`、`VodDetailActivity`、`VodPlayerActivity`（现行复用 `MobilePlayerChromeController` 与 `MobileAppDialogs`） |
| 画面增强与广告静音 | `media/` 与 `player/` 策略共享 | 支持超分与直播广告自动静音 | 支持超分与直播广告自动静音 |

## 5. 依赖红线与存储原则

### 5.1 依赖红线与守卫现状

| 禁止依赖项 | 说明 | 当前守卫方式 |
|---|---|---|
| `domain/` → Android / 任意上层包 | 保证领域模型与状态机可纯 JVM 毫秒级单测 | 自动化测试守卫（`ArchitecturePackageBoundaryTest`） |
| `data/` / `player/` / `media/` → `ui/` | 防止下层基础设施反向耦合界面层 | 自动化测试守卫（`ArchitecturePackageBoundaryTest`） |
| `player/` / `media/` → `data/` | 播控内核与媒体扩展不直接依赖抓取与存储实现 | 自动化测试守卫（`ArchitecturePackageBoundaryTest`） |
| `ui/tv/` ↔ `ui/mobile/` | 电视端与手机端界面代码与资源严格隔离 | 自动化测试守卫（`ArchitecturePackageBoundaryTest`、`TvThemeGuardTest`） |
| `player/` 混入 Android 业务实现 | 除 `PlayerManager` 桥接外保持纯 Kotlin | 自动化测试守卫（`PlayerLayerPurityTest`） |
| `data/` → `media/`、`media/` → `player/` | 数据层不直连媒体扩展，媒体扩展通过 `domain/` 契约解耦播控层 | 自动化测试守卫（`ArchitecturePackageBoundaryTest`） |
| `ui/shared/` → `ui/tv/` / `ui/mobile/` | 共享组件通过回调与状态契约通信，不直连端侧页面 | 自动化测试守卫（`ArchitecturePackageBoundaryTest`） |
| VOD 复用直播切台序列 | 点播使用独立会话与故障转移，不介入直播切台状态机 | 自动化测试守卫（`ArchitecturePackageBoundaryTest`） |

> [!NOTE] 受控存量跨层耦合
> 图 1 中 `webplayer/` 引向 `data/`、`player/`、`ui/` 以及 `ui/vod/` 引向 `ui/mobile/` 属于**受控存量跨层耦合（非推荐依赖方向）**：`webplayer/` 当前仅服务手机端垂直兜底（复用手机壳层与台表、回切 `MobileNativePlayerActivity`），`ui/vod/` 复用手机端触控 Chrome 与弹窗。在未向 TV 端开放网页兜底或点播前维持现状，不在无跨端需求时提前抽象多余中间层。

### 5.2 生命周期与存储原则

全仓状态按生命周期分为三类，互不越界写入：

- **进程内存快照**：如目录快照、点播跨页导航令牌、运行期负缓存与轮播状态，随进程销毁自动释放。
- **播放会话态**：以单次播放 `generation` 为边界，切台、换集或页面退出时立即取消在途任务并失效旧回调。
- **本地持久化**：设置项、观看历史、收藏与媒体磁盘缓存按业务域隔离存储，敏感鉴权与临时直链不落盘。

具体缓存落点、键名与重启保留策略以[数据架构：结构、处理与存储]({{< relref "/docs/develop/data#storage-boundary-table" >}})的「存储边界总表」为唯一权威；直播网页兜底与轮播状态见[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})，Media3 播控管线见[Media3 播控管线与容错]({{< relref "/docs/develop/player/media3-pipeline" >}})。

## 6. 架构变更检查

改动跨包依赖或顶层包结构后，执行架构守卫测试：

```bash
./gradlew testDebugUnitTest --tests "*ArchitecturePackageBoundaryTest" --tests "*PlayerLayerPurityTest" --console=plain --no-daemon
```

交付前执行全量验证并同步更新本文档与受影响专题页：

```bash
./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon
node docs/scripts/check_docs.js --self-test && node docs/scripts/check_docs.js
```

## 相关文档

- [数据架构：结构、处理与存储]({{< relref "/docs/develop/data" >}})
- [Media3 播控管线与容错]({{< relref "/docs/develop/player/media3-pipeline" >}})
- [央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})
- [双端分流与交互输入]({{< relref "/docs/develop/ui/routing-and-input" >}})
- [测试体系与真机回归]({{< relref "/docs/develop/testing" >}})
