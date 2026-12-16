---
title: 代码地图与分层架构
linkTitle: 代码地图与架构
description: 一页看清 LiveTV 单模块包结构、单向依赖红线、启动到出画的数据流向与全局装配方式
weight: 20
aliases: ["/docs/architecture", "/docs/dev/architecture"]
---

LiveTV 刻意保持**极简工程形态**：整个仓库只有一个 `app` 模块，没有引入 Hilt / Dagger 依赖注入，没有引入 Room 数据库，也没有引入 Retrofit / OkHttp 或协程框架。所有全局对象的创建与组装都在 `LiveTvApplication.kt` 里手写完成，打开一个文件就能看清全部依赖关系。

## 一分钟走完“从启动到出画面”

当你点开桌面图标、再点开一个频道时，代码里只发生三步接力：

```text
1. 入口分流（MainActivity）
   ├─ 识别为电视 / 遥控器设备 ──→ 留在当前页加载 MainBrowseFragment（Leanback 横向行）
   └─ 识别为手机 / 平板触控设备 ─→ 启动 MobileMainActivity（响应式触控频道墙）并结束自身

2. 双源拉目录（CompositeCatalogCoordinator → ChannelCatalogStore）
   ├─ 随包静态读取：CctvCatalogCoordinator 读取 assets/cctv_channels.json（18 路元数据，无播放链接）
   └─ 在线接口拉取：MgtvCatalogCoordinator 请求公开目录并解析为标准频道模型
   └─ 两路各自放入独立槽位，合并去重后写入进程内存快照 ChannelCatalogStore

3. 按频道前缀选播放引擎
   ├─ mgtv: 前缀 ──→ 原生播放页（TvPlayerActivity / MobileNativePlayerActivity）
   │                 经 MgtvStreamResolver 签名选源 → Media3 ExoPlayer 硬解（手机端可叠加 Anime4K 超分）
   └─ cctv: 前缀 ──→ 同样进入原生播放页，经 CctvDnStreamResolver 本地鉴权 + CctvDecryptDataSource 分片解密 → Media3 ExoPlayer
                     手机端 CCTV-4K 轮播或原生失效时切 CctvWebPlayerActivity（隔离 WebView 兜底），电视端 1–17 始终原生播放
```

除此之外，首页启动后还有一条独立的后台支线：`AppUpdateCoordinator` 拉取更新清单做版本号比对，有新版本时在电视端弹出 `TvUpdateDialog`、在手机端弹出 `MobileUpdateDialog`。

## 源码包结构地图

所有业务源码位于 `app/src/main/java/com/livetv/android/` 下，按职责划分为七个顶层包：

```filetree
app/src/main/java/com/livetv/android/
├── LiveTvApplication.kt          # 全局手工装配中心：持有目录快照、双源协调器、流解析器与日志汇
├── MainActivity.kt               # 唯一启动入口：调用 DeviceUtils 判定设备形态并分流到双端首页
├── domain/                       # 纯 Kotlin 领域层（零 Android 依赖）：频道模型、分槽目录合并、流刷新协调、脱敏日志接口
├── data/                         # 数据获取与解析层
│   ├── cctv/                     # 读取随包 assets/cctv_channels.json 静态名录、本地 MD5 鉴权选源与央视 EPG 节目单抓取缓存
│   ├── mgtv/                     # MGTV 在线目录抓取、本地 MD5 签名、白盒选源与流地址解析
│   └── update/                   # 应用内更新清单解析、镜像回退下载与策略判定
├── player/                       # 播放状态机与策略层：除 PlayerManager.kt 外全部为纯 Kotlin（重试、切台、错误归约、广告静音状态机）
├── media/                        # Media3 扩展与端侧模型：ScopedHeaderDataSourceFactory、CCTV wasm 分片解密 DataSource、Anime4K GLSL 超分特效、sherpa-onnx 广告语音检测
├── webplayer/                    # 手机端 CCTV 隔离 WebView 引擎：资源拦截、内存 LRU 缓存、1-Slot 预热、2 秒保活与跨引擎尾帧抓拍
├── util/                         # 跨层无状态策略与薄门面：设备形态判定、按键映射、切台防抖、屏幕方向与超分档位策略
└── ui/                           # 界面与交互壳层
    ├── MainBrowseFragment.kt     # Android TV 首页（Leanback 焦点记忆与卡片绑定）
    ├── player/                   # 原生播放页共享宿主 NativePlayerHostActivity（只管生命周期与切台，不判设备形态）
    ├── tv/                       # 电视端原生播放页 TvPlayerActivity 与更新弹窗
    ├── mobile/                   # 手机端首页 MobileMainActivity、原生播放页、触控浮层控制器与加载文案遮罩
    └── shared/                   # 跨端偏好与画中画策略 + 手机端跨引擎转场辅助件
```

随包静态资源位于 `app/src/main/assets/`，只存放四类只读资产：央视 18 路频道名录 `cctv_channels.json`、央视 4K 轮播专辑池 `cctv_4k_vod_pool.json`、Anime4K 超分着色器 `shaders/*.passes`，以及端侧广告关键词检测模型 `ad_kws/`。

## 分层单向依赖红线

细化分层的核心目的只有一个：**让复杂的状态流转、重试、选源与按键策略全部脱离 Android 框架，在本地 JVM 上数秒跑完 600 多个单元测试，不用等模拟器启动。**

新增或修改类时，必须遵守下表的依赖边界：

| 所在包 / 类 | 允许依赖什么 | 严禁依赖或塞入什么 |
|---|---|---|
| `domain/` | 纯 Kotlin 标准库 | 严禁依赖 `data/`、`ui/` 或任何 `android.*` 类 |
| `player/`（除 `PlayerManager.kt`） | 纯 Kotlin、`domain/` | 严禁 `import android.*` 或 `androidx.media3.*`（由 [守卫测试]({{< relref "/docs/appendix/glossary#term-guard-test" >}}) `PlayerLayerPurityTest` 自动扫描拦截） |
| `player/PlayerManager.kt` | Android、Media3、`domain/`、`media/` | 只做 ExoPlayer 宿主桥接，严禁把重试退避或上下切台算法直接写死在里面 |
| `data/` | 纯 Kotlin、`domain/`、`org.json` | 严禁反向引用 `ui/`，严禁硬编码真实 Cookie、Token 或抓包签名串 |
| `ui/player/NativePlayerHostActivity` | `domain/`、`PlayerManager`、基础 View | 作为双端共用播放宿主，严禁在宿主内写“如果是电视 / 如果是手机”的分支判断 |
| `ui/tv/` 与 `ui/mobile/` | 各自承接遥控器或触控专属交互 | 电视端严禁混入触控手势视图；手机端改动不得破坏共用宿主与 `PlayerManager` 契约 |
| `ui/shared/` | `domain/`、轻量系统门面 | 严禁反向 import `ui/tv/` 或 `ui/mobile/` 下的具体 Activity |

> [!TIP] `ui/shared/` 里并非所有类都两端通用
> `PlayerUiPreferences`、`PlayerTransitionAndPipPolicy`、`ChannelDrawerModel`、`ChannelDrawerAdapter` 是电视与手机两端共用的；而 `PlayerTransitionHelper`（跨引擎尾帧暂存与防双音轨）和 `ChannelCategoryPolicy` 仅服务于手机触控端与 `webplayer/`。

## 内存与磁盘边界：哪些数据会持久化

阅读源码时请记住一条铁律：**频道目录、节目单缓存与直播流地址只活在进程内存里，从不写磁盘数据库或缓存文件。** 系统回收进程后，下次冷启动会自动重新拉取最新目录与流地址。

唯一会写入设备存储的只有三小块轻量数据：`SharedPreferences` 里的用户偏好（本地收藏频道 ID、超分档位、设备匿名 UUID）、远程刷新的加载提示短文案，以及系统 WebView 自身的常规浏览器目录（注意 CCTV 核心脚本的 16 MB LRU 缓存同样是**进程内内存缓存**，详见[版本基线、运行参数与存储边界]({{< relref "/docs/reference/parameters" >}})）。

## 改动架构层时的必跑检查

- 新增或移动了 `player/` 下的文件：运行 `./gradlew testDebugUnitTest --tests "*PlayerLayerPurityTest" --console=plain --no-daemon`，确认未违反零 Android 依赖契约。
- 修改了包结构或全局装配：运行交付前全量命令 `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon`。

理解全局骨架后，继续阅读数据入口：[双源频道目录与合并]({{< relref "/docs/develop/catalog" >}})。
