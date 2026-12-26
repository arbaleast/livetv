---
title: 代码地图与分层架构
linkTitle: 代码地图与架构
description: LiveTV 单模块包结构、四层文档分类与七个源码包的真实映射、应用级与 VOD 子系统装配边界、单向依赖红线
weight: 20
aliases: ["/docs/architecture", "/docs/dev/architecture"]
params:
  doc_status: implemented
---

LiveTV 保持**极简工程形态**：整个仓库只有一个 `app` 模块，没有引入 Hilt / Dagger 依赖注入，没有引入 Room 数据库，也没有引入 Retrofit / OkHttp 或协程框架。对象装配采用应用级装配与 VOD 子系统装配并存：`LiveTvApplication.kt` 创建直播目录、流解析、EPG 与应用更新等全局对象，`ui/vod/VodHostWiring.kt` 独立持有 VOD 站点注册表、缓存、存储与候选准备器的进程级实例。文档中的四层是阅读与职责分类，不等同于七个源码包之间的严格隔离。

## 1. 启动到出画链路

从桌面图标点开到选定频道出画，启动链路分三步接力：

```mermaid
flowchart TD
    Start["点开桌面图标、再点频道"] --> Step1["入口分流 · MainActivity 判设备形态"]

    Step1 -->|电视 / 遥控器| TvHome["留在当前页 · MainBrowseFragment（Leanback 横向行）"]
    Step1 -->|手机 / 平板触控| MobileHome["启动 MobileMainActivity 并结束自身（触控频道墙）"]

    TvHome --> Step2
    MobileHome --> Step2

    Step2["双源拉目录 · CompositeCatalogCoordinator"] --> Static["静态随包 · CctvCatalogCoordinator 读 assets 名录（仅元数据，无播放链接）"]
    Step2 --> Online["在线接口 · MgtvCatalogCoordinator 拉取并解析公开目录"]

    Static --> Merge["双槽位独立写入 → 合并去重"]
    Online --> Merge
    Merge --> Snapshot["写入进程内存快照 ChannelCatalogStore"]

    Snapshot --> Step3["按频道前缀选播放引擎"]
    Step3 -->|mgtv:| MgtvPlay["原生播放页 · 签名选源 → Media3 硬解"]
    Step3 -->|cctv:| CctvPlay["CCTV 1–17 原生播放页 · 本地鉴权 + 分片解密 → Media3"]
    Step3 -->|cctv:cctv4k| Cctv4k["手机隔离 WebView 播放 4K 轮播；电视端显示不支持"]
    CctvPlay -->|原生失效| Fallback["手机 CctvWebPlayerActivity 兜底；电视 1–17 不降级"]
```

首页视图就绪后还有一条独立的后台支线：`AppUpdateFlowController` 非阻塞触发 `AppUpdateCoordinator` 检查更新，按候选源拉取更新清单，做版本号比对和下载校验。自动检查受偏好开关、会话去重与冷却窗口约束；Debug 构建跳过自动检查，手机设置页与电视设置卡片的手动检查仍会执行并绕过这些自动检查闸门。清单走自有主源与 GitHub Release 镜像，安装包优先走加速源，裸 GitHub 直连垫底；有新版本时由宿主注入的弹窗回调在电视端展示 `TvUpdateDialog`、在手机端展示 `MobileUpdateDialog`，安装回流与未知来源授权统一由编排器托管。

## 2. 源码包结构地图

所有业务源码位于 `app/src/main/java/com/livetv/android/` 下，按职责划分为七个顶层包：

```filetree
app/src/main/java/com/livetv/android/
├── LiveTvApplication.kt          # 全局手工装配中心：持有目录快照、双源协调器、流解析器与日志汇
├── MainActivity.kt               # 唯一启动入口：调用 DeviceUtils 判定设备形态并分流到双端首页
├── domain/                       # 纯 Kotlin（零 Android 依赖）：频道与点播模型、分槽目录合并、流刷新协调、脱敏日志接口
│   ├── vod/                      # 点播纯领域：作品、外部身份、季集索引、元数据归约、请求安全与会话控制器
│   └── vod/ui/                   # 点播纯界面归约与门控策略：发现 / 搜索 / 详情 / 播放归约、入口可见性、返回栈与交互策略
├── data/                         # 数据获取与解析层
│   ├── cctv/                     # 读取随包 assets/cctv_channels.json 静态名录、本地 MD5 鉴权选源与央视 EPG 节目单抓取缓存
│   ├── mgtv/                     # MGTV 在线目录抓取、本地 MD5 签名、白盒选源与流地址解析
│   ├── vod/                      # 点播元数据发现、后台提供者解析、候选准备与会话缓存
│   └── update/                   # 应用内更新清单解析、多源降级下载、响应守卫与策略判定
├── player/                       # 播放管理与策略：PlayerManager.kt 是 Android / Media3 运行时桥接入口，其余为纯 Kotlin 状态与策略（重试、切台、错误归约、广告静音状态机）
├── media/                        # 多链路共享的 Media3 扩展：ScopedHeaderDataSourceFactory、CCTV wasm 分片解密 DataSource、Anime4K GLSL 超分特效、sherpa-onnx 广告语音检测与客户端错误快速失败数据源钩子
├── webplayer/                    # 手机端 CCTV WebView 功能包：CctvWebPlayerActivity 宿主、WebView 引擎与资源管理、切台策略、与原生 Media3 的跨引擎交接
├── util/                         # 当前源码组织方式下的无状态策略与薄门面：设备形态判定、按键映射、切台防抖、屏幕方向与超分档位策略
└── ui/                           # 界面与交互壳层
    ├── MainBrowseFragment.kt     # Android TV 首页（Leanback 焦点记忆与卡片绑定）
    ├── player/                   # 原生播放页共享宿主 NativePlayerHostActivity（只管生命周期与切台，不判设备形态）
    ├── tv/                       # 电视端原生播放页 TvPlayerActivity 与更新弹窗
    ├── mobile/                   # 手机端首页（ViewPager2 单宿主分页）、原生播放页、触控浮层控制器与加载文案遮罩
    ├── vod/                      # 点播纵向切片：独立三级宿主、VodHostWiring 进程级装配与 VodPlaybackCoordinator，直接消费 data/vod/ 实现
    └── shared/                   # 跨端偏好与画中画策略 + 手机端跨引擎转场辅助件；update/ 下为应用更新流程编排器
```

随包静态资源位于 `app/src/main/assets/`，只存放四类只读资产：央视 18 路频道名录 `cctv_channels.json`、央视 4K 轮播专辑池 `cctv_4k_vod_pool.json`、Anime4K 超分着色器 `shaders/*.passes`，以及端侧广告关键词检测模型 `ad_kws/`。

### 2.1 四层文档分类与七个源码包的语义映射

开发文档按四个语义层组织阅读顺序，源码实际包含 `domain/`、`data/`、`player/`、`media/`、`webplayer/`、`ui/`、`util/` 七个顶层业务包；两者不是一一对应，下表只作语义映射，不是新的依赖许可表。包之间的依赖仍按 §3 的当前事实与守卫测试判断。

| 文档语义分类 | 对应源码组件 | 实际定位 |
|---|---|---|
| 架构骨架 | `LiveTvApplication`、`MainActivity` | 应用入口与直播侧全局装配 |
| 数据与领域 | `domain/`、`data/` | 领域规则、界面归约、数据访问与存储实现 |
| 播放内核 | `player/`、`media/` | 播放管理与 Media3 运行时桥接、共享媒体扩展 |
| 播放功能包 | `webplayer/` | WebView 引擎、Activity 宿主与跨引擎切换 |
| 交互与界面 | `ui/`（含 `ui/vod/`） | 页面、交互控制器及 VOD 纵向切片宿主与装配 |
| 横切策略 | `util/` 及明确标注的纯策略类 | 跨功能复用的无状态策略与薄门面，不构成独立业务层 |

VOD 与 WebView 均按功能纵向切片跨越多个包：VOD 从 `domain/vod/`、`data/vod/` 一直延伸到 `ui/vod/` 的宿主与装配，WebView 从 `webplayer/` 直接连到 `ui/mobile/`、`ui/shared/` 与 `data/cctv/`。把它们描述成只依赖单一纯技术层与源码不符。

## 3. 分层单向依赖红线

将状态流转、重试、选源、点播内容归约与按键策略收敛到纯 Kotlin 类，使这些逻辑可在本地 JVM 上快速跑完大量单元测试，不必等模拟器启动；测试规模与基线的唯一权威见[测试体系与真机回归]({{< relref "/docs/develop/testing" >}})。下表记录当前源码实际存在的依赖方向与守卫约束，不把目标边界写成现状。

新增或修改类时，必须遵守下表的依赖边界：

| 所在包 / 类 | 允许依赖什么 | 严禁依赖或塞入什么 |
|---|---|---|
| `domain/` | 纯 Kotlin 标准库 | 严禁依赖 `data/`、`ui/` 或任何 `android.*`、`androidx.media3.*` 类；`domain/vod/` 保存点播领域模型与业务策略，`domain/vod/ui/` 保存纯 Kotlin 界面事件、状态归约与交互策略，后者不依赖 Android 不代表属于领域核心模型；两者同受 [守卫测试]({{< relref "/docs/appendix/glossary#term-guard-test" >}}) `PlayerLayerPurityTest` 递归扫描拦截 |
| `player/`（除 `PlayerManager.kt`） | 纯 Kotlin、`domain/` | 严禁 `import android.*` 或 `androidx.media3.*`（由 [守卫测试]({{< relref "/docs/appendix/glossary#term-guard-test" >}}) `PlayerLayerPurityTest` 自动扫描拦截） |
| `player/PlayerManager.kt` | Android、Media3、`domain/`、`media/`、`util/` | 播放管理与 Media3 运行时桥接入口，不是纯 Kotlin 策略类；只做 ExoPlayer 宿主桥接、通用重试执行与点播会话播放入口，严禁把选源算法直接写死在里面 |
| `media/` | Android、Media3、`domain/`、`player/`、`util/` 与 native 层 | 承载 DataSource、解密、音频旁路与 GLSL 超分等媒体扩展；`ScopedHeaderDataSourceFactory` 等组件由直播、MGTV、CCTV 与 VOD 多条链路共享，不归属单一来源 |
| `data/`（含 `data/vod/`） | 纯 Kotlin、`domain/`、`org.json` | 严禁反向引用 `ui/`，严禁硬编码真实 Cookie、Token 或抓包签名串；点播站点画像走版本化配置并经校验器登记，不写死域名与线路 |
| `ui/player/NativePlayerHostActivity` | `domain/`、`PlayerManager`、基础 View | 作为双端共用直播播放宿主，严禁在宿主内写“如果是电视 / 如果是手机”的分支判断，也不承接点播内容 |
| `ui/tv/` 与 `ui/mobile/` | 各自承接遥控器或触控专属交互 | 电视端严禁混入触控手势视图；手机端改动不得破坏共用宿主与 `PlayerManager` 契约 |
| `ui/vod/` | `domain/`、`data/vod/`、`PlayerManager`、基础 View | 点播纵向切片宿主：`VodHostWiring` 直接装配站点画像、加载器、缓存与 `VodLocalLibraryStore` 等 `data/vod/` 实现，`VodPlaybackCoordinator`、`VodCatalogActivity`、`VodDetailActivity`、`VodSearchActivity` 直接使用 `VodPreparationOutcome`、`VodDiscoveryEntryState`、`VodDiscoveryDetail`、`VodDiscoveryResult` 与 `VodSearchHistoryStore`；与直播的隔离体现在独立入口开关、线程池与不触碰直播目录 / `PlayerManager` 直播入口，而非严格包依赖隔离；严禁复用直播切台序列与双槽目录 |
| `webplayer/` | Android Activity、`data/cctv/`、`domain/`、`ui/mobile/`、`ui/shared/`、`player/`、`util/` | 同时承担 WebView 播放引擎、Activity 宿主、切台策略与原生 Media3 跨引擎交接，不是与 UI 隔离的纯基础设施 |
| `ui/shared/` | `domain/`、轻量系统门面 | 严禁反向 import `ui/tv/`、`ui/mobile/` 或 `ui/vod/` 下的具体 Activity |
| `util/` | `domain/` 及少量 Android 系统门面 | 仅为当前源码组织方式，不构成严格独立的架构层；`PlayerKeyPolicy`、`TvZapDebouncePolicy`、`MobileEpgGuidePolicy`、`TvEpgGuidePolicy`、`VideoEnhancePolicy`、`PlayerOrientationPolicy` 等按业务归属分布在此，可被 `ui/`、`player/`、`media/`、`webplayer/` 复用；新增策略优先归入明确所属的功能包，避免 `util/` 成为无边界收容目录 |

> [!TIP] `ui/shared/` 里并非所有类都两端通用
> `PlayerUiPreferences`、`PlayerTransitionAndPipPolicy`、`ChannelDrawerModel`、`ChannelDrawerAdapter` 是电视与手机两端共用的；而 `PlayerTransitionHelper`（跨引擎尾帧暂存与防双音轨）和 `ChannelCategoryPolicy` 仅服务于手机触控端与 `webplayer/`。

应用级装配与 VOD 子系统装配并存：`LiveTvApplication` 负责目录快照、双源协调器、流解析器、EPG 仓库与应用更新协调器；`ui/vod/VodHostWiring` 独立维护 VOD 站点注册表、目录加载器、元数据缓存、本地收藏 / 历史存储与候选准备器的进程级实例，`VodPlaybackCoordinator` 经该装配取得存储与相关服务。未来若要将 VOD 收敛为只消费领域接口的严格分层，属于独立规划，不写作当前架构事实。

## 4. 内存与磁盘边界

业务数据默认只活在进程内存，冷启动重拉；落盘的仅少量偏好与私有文件。逐类的内存态、磁盘落点、归属类与“进程重启后是否保留”见[数据架构的存储边界总表]({{< relref "/docs/develop/data#storage-boundary-table" >}})，纯数值阈值与版本见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

CCTV-4K 轮播的选集状态是一个进程级例外：它由 `CctvWebEngine` companion object 的持有者 `vodShuffleState`（`AtomicReference<VodShuffleState>`）保管，同样只驻留进程内存，不落盘、不进 DataStore、不写偏好，进程结束即丢失，冷启动从新袋开始。所有入口经主线程的 `mainHandler` 进入，选集经 `pickNextVodWithBag` 以 CAS 原子发布新快照；`AtomicReference` 只为跨入口并发与生命周期回调交错提供兜底，不引入锁竞争或协程切换。切台世代仍由 `CctvWebSwitchGeneration` 把关，选集状态不参与世代判定。选集算法与五入口生命周期契约见[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})。

## 5. 改动架构层时的必跑检查

- 新增或移动了 `player/` 下的文件：运行 `./gradlew testDebugUnitTest --tests "*PlayerLayerPurityTest" --console=plain --no-daemon`，确认未违反零 Android 依赖契约。
- 修改了包结构或应用级 / VOD 子系统装配：运行交付前全量命令 `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon`。

理解全局骨架后，继续阅读数据入口：[数据架构：结构、处理与存储]({{< relref "/docs/develop/data" >}})。
