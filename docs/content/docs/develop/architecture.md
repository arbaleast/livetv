---
title: 代码地图与分层架构
linkTitle: 代码地图与架构
description: LiveTV 单模块包结构、单向依赖红线、启动到出画的数据流向与全局装配方式
weight: 20
aliases: ["/docs/architecture", "/docs/dev/architecture"]
---

LiveTV 刻意保持**极简工程形态**：整个仓库只有一个 `app` 模块，没有引入 Hilt / Dagger 依赖注入，没有引入 Room 数据库，也没有引入 Retrofit / OkHttp 或协程框架。所有全局对象的创建与组装都在 `LiveTvApplication.kt` 里手写完成，依赖关系集中在这一处。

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
    Step3 -->|mgtv:| MgtvPlay["原生播放页 · 签名选源 → Media3 硬解（手机可叠加 Anime4K）"]
    Step3 -->|cctv:| CctvPlay["原生播放页 · 本地鉴权 + 分片解密 → Media3"]
    CctvPlay --> Fallback["手机 4K 轮播 / 原生失效 → CctvWebPlayerActivity 兜底（电视 1–17 始终原生）"]
```

除此之外，首页启动后还有一条独立的后台支线：`AppUpdateCoordinator` 按候选源拉取更新清单，做版本号比对和下载校验。清单走自有主源与 GitHub Release 镜像，安装包优先走加速源，裸 GitHub 直连垫底；有新版本时在电视端弹出 `TvUpdateDialog`、在手机端弹出 `MobileUpdateDialog`。

## 2. 源码包结构地图

所有业务源码位于 `app/src/main/java/com/livetv/android/` 下，按职责划分为七个顶层包：

```filetree
app/src/main/java/com/livetv/android/
├── LiveTvApplication.kt          # 全局手工装配中心：持有目录快照、双源协调器、流解析器与日志汇
├── MainActivity.kt               # 唯一启动入口：调用 DeviceUtils 判定设备形态并分流到双端首页
├── domain/                       # 纯 Kotlin 领域层（零 Android 依赖）：频道模型、分槽目录合并、流刷新协调、脱敏日志接口
│   ├── vod/                      # 点播纯领域：作品、外部身份、季集索引、元数据归约、请求安全与会话控制器
│   └── vod/ui/                   # 点播纯界面归约与门控策略：发现 / 搜索 / 详情 / 播放归约、入口可见性、返回栈与交互策略
├── data/                         # 数据获取与解析层
│   ├── cctv/                     # 读取随包 assets/cctv_channels.json 静态名录、本地 MD5 鉴权选源与央视 EPG 节目单抓取缓存
│   ├── mgtv/                     # MGTV 在线目录抓取、本地 MD5 签名、白盒选源与流地址解析
│   ├── vod/                      # 点播元数据发现、后台提供者解析、候选准备与会话缓存
│   └── update/                   # 应用内更新清单解析、多源降级下载、响应守卫与策略判定
├── player/                       # 播放状态机与策略层：除 PlayerManager.kt 外全部为纯 Kotlin（重试、切台、错误归约、广告静音状态机），含点播会话播放入口
├── media/                        # Media3 扩展与端侧模型：ScopedHeaderDataSourceFactory、CCTV wasm 分片解密 DataSource、Anime4K GLSL 超分特效、sherpa-onnx 广告语音检测，含点播会话的客户端错误快速失败数据源钩子
├── webplayer/                    # 手机端 CCTV 隔离 WebView 引擎：资源拦截、内存 LRU 缓存、1-Slot 预热、2 秒保活与跨引擎尾帧抓拍
├── util/                         # 跨层无状态策略与薄门面：设备形态判定、按键映射、切台防抖、屏幕方向与超分档位策略
└── ui/                           # 界面与交互壳层
    ├── MainBrowseFragment.kt     # Android TV 首页（Leanback 焦点记忆与卡片绑定）
    ├── player/                   # 原生播放页共享宿主 NativePlayerHostActivity（只管生命周期与切台，不判设备形态）
    ├── tv/                       # 电视端原生播放页 TvPlayerActivity 与更新弹窗
    ├── mobile/                   # 手机端首页 MobileMainActivity、原生播放页、触控浮层控制器与加载文案遮罩
    ├── vod/                      # 点播独立三级宿主：发现、详情、播放页与海报加载、导航持有者
    └── shared/                   # 跨端偏好与画中画策略 + 手机端跨引擎转场辅助件
```

随包静态资源位于 `app/src/main/assets/`，只存放四类只读资产：央视 18 路频道名录 `cctv_channels.json`、央视 4K 轮播专辑池 `cctv_4k_vod_pool.json`、Anime4K 超分着色器 `shaders/*.passes`，以及端侧广告关键词检测模型 `ad_kws/`。

## 3. 分层单向依赖红线

分层让状态流转、重试、选源、点播内容归约与按键策略脱离 Android 框架，因此这些逻辑可在本地 JVM 上快速跑完大量单元测试，不必等模拟器启动；测试规模与基线的唯一权威见[测试体系与真机回归]({{< relref "/docs/develop/testing" >}})。

新增或修改类时，必须遵守下表的依赖边界：

| 所在包 / 类 | 允许依赖什么 | 严禁依赖或塞入什么 |
|---|---|---|
| `domain/`（含 `domain/vod/` 与 `domain/vod/ui/`） | 纯 Kotlin 标准库 | 严禁依赖 `data/`、`ui/` 或任何 `android.*`、`androidx.media3.*` 类；点播领域与归约策略同受 [守卫测试]({{< relref "/docs/appendix/glossary#term-guard-test" >}}) `PlayerLayerPurityTest` 递归扫描拦截 |
| `player/`（除 `PlayerManager.kt`） | 纯 Kotlin、`domain/` | 严禁 `import android.*` 或 `androidx.media3.*`（由 [守卫测试]({{< relref "/docs/appendix/glossary#term-guard-test" >}}) `PlayerLayerPurityTest` 自动扫描拦截） |
| `player/PlayerManager.kt` | Android、Media3、`domain/`、`media/` | 只做 ExoPlayer 宿主桥接与点播会话播放入口，严禁把重试退避、上下切台或选线算法直接写死在里面 |
| `data/`（含 `data/vod/`） | 纯 Kotlin、`domain/`、`org.json` | 严禁反向引用 `ui/`，严禁硬编码真实 Cookie、Token 或抓包签名串；点播站点画像走版本化配置并经校验器登记，不写死域名与线路 |
| `ui/player/NativePlayerHostActivity` | `domain/`、`PlayerManager`、基础 View | 作为双端共用直播播放宿主，严禁在宿主内写“如果是电视 / 如果是手机”的分支判断，也不承接点播内容 |
| `ui/tv/` 与 `ui/mobile/` | 各自承接遥控器或触控专属交互 | 电视端严禁混入触控手势视图；手机端改动不得破坏共用宿主与 `PlayerManager` 契约 |
| `ui/vod/` | `domain/`、`PlayerManager`、基础 View 与应用装配层注入的接口 | 点播独立三级宿主，依赖由 `LiveTvApplication` 或应用装配层注入；消费领域层接口与状态，不直接耦合 `data/vod/` 的具体抓取与存储实现，严禁复用直播切台序列与双槽目录；入口显隐由元数据服务配置与本地缓存状态决定 |
| `ui/shared/` | `domain/`、轻量系统门面 | 严禁反向 import `ui/tv/`、`ui/mobile/` 或 `ui/vod/` 下的具体 Activity |

> [!TIP] `ui/shared/` 里并非所有类都两端通用
> `PlayerUiPreferences`、`PlayerTransitionAndPipPolicy`、`ChannelDrawerModel`、`ChannelDrawerAdapter` 是电视与手机两端共用的；而 `PlayerTransitionHelper`（跨引擎尾帧暂存与防双音轨）和 `ChannelCategoryPolicy` 仅服务于手机触控端与 `webplayer/`。

点播宿主的依赖装配统一由 `LiveTvApplication` 或应用装配层完成；`ui/vod/` 只消费 `domain/` 接口与状态，不直接依赖 `data/vod/` 的抓取与存储实现。

## 4. 内存与磁盘边界

业务数据默认只活在进程内存，冷启动重拉；落盘的仅少量偏好与私有文件。逐类的内存态、磁盘落点、归属类与“进程重启后是否保留”见[数据架构的存储边界总表]({{< relref "/docs/develop/data#storage-boundary-table" >}})，纯数值阈值与版本见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

CCTV-4K 轮播的选集状态是一个进程级例外：它由 `CctvWebEngine` companion object 的持有者 `vodShuffleState`（`AtomicReference<VodShuffleState>`）保管，同样只驻留进程内存，不落盘、不进 DataStore、不写偏好，进程结束即丢失，冷启动从新袋开始。所有入口经主线程的 `mainHandler` 进入，选集经 `pickNextVodWithBag` 以 CAS 原子发布新快照；`AtomicReference` 只为跨入口并发与生命周期回调交错提供兜底，不引入锁竞争或协程切换。切台世代仍由 `CctvWebSwitchGeneration` 把关，选集状态不参与世代判定。选集算法与五入口生命周期契约见[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})。

## 5. 改动架构层时的必跑检查

- 新增或移动了 `player/` 下的文件：运行 `./gradlew testDebugUnitTest --tests "*PlayerLayerPurityTest" --console=plain --no-daemon`，确认未违反零 Android 依赖契约。
- 修改了包结构或全局装配：运行交付前全量命令 `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon`。

理解全局骨架后，继续阅读数据入口：[数据架构：结构、处理与存储]({{< relref "/docs/develop/data" >}})。
