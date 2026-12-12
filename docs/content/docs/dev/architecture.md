---
title: "LiveTV 现状架构与数据流"
linkTitle: "架构与数据流"
description: "当前 main 分支的模块结构、双源目录数据流、播放管线、画质增强、双端入口与已知技术债"
weight: 20
---

本文只描述**当前 `main` 分支已实现**的架构。历史研究（原生 VDN 路线、M3U/订阅管线、最早的审计与目标架构）已归入 archive，不再作为现行说明。源码路径均以 `app/src/main/java/com/livetv/android/` 为前缀（下文简写为包内路径）。

## 1. 工程形态与边界

**产品需求**：单一 Android TV 直播客户端原型，同一份 APK 同时支持 Android TV（遥控器）与手机/平板（触控），无服务端、无登录、无云同步。

**设计方案**：单 `app` 模块、不拆多模块、不引入 DI 框架，用纯 Kotlin 策略层 + 少量 Android 门面分层。

**实际实现**：
- 单模块，依赖见 `app/build.gradle.kts`：Media3 `exoplayer` / `ui` / `exoplayer-hls` / `media3-effect` 均为 **1.4.1**（`app/build.gradle.kts:95-98`，其中 `media3-effect:1.4.1` 是画质增强的运行时依赖）。
- 分层红线由测试与包结构共同约束：
  - `player/` 除 `PlayerManager.kt` 外为纯 Kotlin 策略层，禁止引用 `android.*` / `androidx.media3.*`，由 `player/PlayerLayerPurityTest` 源码扫描强制；
  - `domain/` 为纯 Kotlin，不依赖 `data/` 或 Android；
  - `data/` 依赖 `domain/`，不反向依赖 UI；
  - `ui/` 依赖 `domain/` 与必要的 `data/` 实现类，不自行拼装数据源、不硬编码业务数据。
- 应用级共享对象在 `LiveTvApplication`：`catalogStore`（`ChannelCatalogStore`，`LiveTvApplication.kt:53`）与各目录协调器（`LiveTvApplication.kt:68-74`）。

**验证方式**：`player/PlayerLayerPurityTest`（架构约束）、`./gradlew lintDebug`。

## 2. 目录结构：CCTV + MGTV 双源

**产品需求**：首页展示可用频道列表。频道来自两路公开来源，合并成一份统一目录；手机端另需 CCTV 静态目录，TV 端不展示 CCTV。

**设计方案**：两源各自独立加载、分槽持有最新快照，任一源失败不影响另一源；两侧都就绪后合并一次并写入 `catalogStore`，再通知 UI。

**实际实现**（对应 B1 / B4 / B23）：
- 聚合协调器是纯 Kotlin 的 `domain/repository/CompositeCatalogCoordinator.kt:21`，**不在** `data/catalog/`。
  - 按来源分槽：`refreshCctv` / `refreshMgtv`（`:37` / `:42`）；`applySource` 以 `isCctv` 区分槽位（`:58`），两槽齐备时调用 `ChannelCatalogMerger.merge(latestCctv, latestMgtv)`（`:63`）并 `store.update(merged)`（`:64`）。
  - `refresh(callback)` 的回调只在两侧完成后触发一次，且此时快照已写入（`:47-65`）。
- 合并规则在 `domain/repository/ChannelCatalogMerger.kt`：CCTV 分段在前、MGTV 分段在后；空分类丢弃；同分类 id 合并频道并按 `channel.id` 去重；单侧为空保留另一侧。
- 快照语义在 `domain/repository/ChannelCatalogStore.kt`：以分类 id 去重、整体替换，顺序保持稳定。
- 两源加载器：
  - CCTV：`data/cctv/CctvCatalogCoordinator.kt`，读取随包静态元数据 `assets/cctv_channels.json`；`cctv:` 频道的 `streamUrl` 恒为空（仅元数据，无播放地址）。
  - MGTV：`data/mgtv/MgtvCatalogCoordinator.kt`，经公开目录接口拉取并解析。
- **随包 assets 只有** `assets/cctv_channels.json` 与 `assets/cctv_4k_vod_pool.json`（另有着色器目录 `assets/shaders/`、`assets/ad_kws/`）。历史上曾出现的 `channels.json` / `sample.m3u` 及其订阅管线**已全部移除**，不再存在。

**验证方式**：`CctvChannelCatalogTest`、`ChannelCatalogMergerTest`、`CompositeCatalogCoordinatorTest`、`CctvCatalogSourceGuardTest`（守卫 CCTV 目录源码与 assets 不含播放地址/签名/凭据）。

## 3. 缓存与持久化边界

**产品需求**：目录要能在多次进入播放页/浏览页时复用，但不能把临时播放态写到磁盘。

**设计方案**：区分"内存中的目录快照"与"磁盘上的持久偏好/静态资源"。

**实际实现**（对应 B6）：
- **频道目录 + 播放地址只存内存**：`ChannelCatalogStore`（`LiveTvApplication.kt:53` 单例）与各协调器快照（`CompositeCatalogCoordinator.kt:33-34`）、`StreamRefreshCoordinator`（`:30-32` 内存缓存带时间戳）均为进程内对象，进程结束即失效。
- **SharedPreferences 只存持久偏好**：`PlayerUiPreferences`（画质档位、UI 开关）、设备 UUID、收藏频道 id 等。
- **磁盘缓存是两类**：加载文案资源（由 `LiveTvApplication.kt:125` 装载）与 CCTV WebView 静态资源（`webplayer/CctvWebStaticResourceCache.kt:84`，JS/CSS/WASM 等，LRU 策略）。二者都不是"频道目录缓存"。

**验证方式**：`StreamRefreshCoordinatorTest`（缓存复用、临期刷新）、`ChannelCatalogStoreTest`（快照语义）、`webplayer/CctvWebStaticResourceCacheTest`。

## 4. 播放引擎与管线

### 4.1 MGTV 播放链路（Media3 + 本地签名）

**产品需求**：从 MGTV 目录点选频道能真实出画，签名凭据不落源码。

**设计方案**：纯 Kotlin 数据层完成签名与选源，UI 层经 Media3 ExoPlayer 播放，Host 请求头按白名单隔离。

**实际实现**（对应 B2 / B13 / B14）：
- 本地签名：`data/mgtv/MgtvSigner.kt:30` 生成 32 位大写十六进制 sign；`HttpMgtvSourceFetcher.kt` 在请求中带上 sign 与设备 id。旧的 `MgtvCredentialProvider` 门禁已删除，源码中不存真实 Cookie/Token。
- 选源：`data/mgtv/MgtvSourceSelector.kt:15-18` **不再按 `isp2p==0` 过滤**（`cameraId=221 isp2p=1` 仍放行）；`:30-39` 仅过滤非 Drm、非 m3u8、`hdcp!=0`、非 https 的源，按清晰度优先匹配、未命中按分辨率确定性回退。
- 会话刷新：`domain/stream/StreamRefreshCoordinator.kt` 对播放地址做临期刷新，403 单次重解析、第二次快速失败、429 立即快速失败。
- 请求头隔离与 302 跟随：`media/ScopedHeaderDataSourceFactory.kt`
  - 302 **逐跳重新过滤**：跟随跳转时用干净 DataSpec 重发、清空旧请求头（`:83-88`），Host 白名单始终强制（`:101-102`）；
  - 跳转目标**接受 `http://` 与 `https://`**（`:113-118`），因为芒果 CDN 边缘节点会把 https 播放请求 302 到明文 `http://*.qing.mgtv.com`（同签名路径），换 https 跟随会得到 403；明文仅对 `*.qing.mgtv.com` 放行（`res/xml/network_security_config.xml`），其余域名仍禁止明文；
  - 最大跳转数受 `MAX_REDIRECTS` 限制（`:75`）。
- 技术债 #29（"302 沿用请求头"）**已修复**：逐跳清空并重过滤即为证据。

**验证方式**：`MgtvSignerTest`（签名黄金向量）、`MgtvSourceSelectorTest`（白盒过滤，含 isp2p=1 放行）、`HttpMgtvSourceFetcherTest`、`MgtvStreamResolverTest`、`StreamRefreshCoordinatorTest`、`HeaderHostPolicyTest`、`StreamHardeningRegressionTest`。

### 4.2 CCTV 播放链路（WebView 预热/切换）

**产品需求**：CCTV 频道给出真实直播播放能力，且不与 Media3 原生管线互相污染。

**设计方案**：采用隔离的 WebView 播放管线（原生 VDN+Media3 路线的 No-Go 结论见 archive），手机端可切换频道、TV 端不展示 CCTV。

**实际实现**：
- 引擎 `webplayer/CctvWebEngine.kt`：WebView（`:27` 使用 `android.webkit.WebView`）承载频道页，支持 JS/WASM 静态资源。
- 预热/切换：1-Slot 预热池（`CctvWebWarmPoolPolicy` / `CctvWebWarmupTest`），切台后旧槽位按 `PREVIOUS_SLOT_TTL_MS = 2_000L`（`:1747`）保活 2 秒后回收（`:1655-1656`），便于快速回切；切换含 generation 防抖（`CctvWebSwitchGeneration`）。
- 静态资源 LRU 缓存：`webplayer/CctvWebStaticResourceCache.kt`（`:84`），配合 `CctvWebStaticCachePolicy` 缓存 `.js`/`.wasm`。
- 路由：`util/TvChannelRoutePolicy.kt:26-31` 将 `cctv:` 频道路由到 WebView 播放、`mgtv:` 路由到 ExoPlayer；TV 浏览页只展示 MGTV 分段。

**验证方式**：`CctvWebWarmupTest`、`CctvWebWarmPoolPolicyTest`、`CctvWebStaticResourceCacheTest`、`CctvWebSwitchGenerationTest`、`CctvWebResourceBlockerTest`、`TvChannelRoutePolicyTest`。

### 4.3 画质增强 / Anime4K（已合入主线，对应 B8 / B9）

**产品需求**：播放页可切换画质增强档位（含超分）。

**设计方案**：用 Media3 `media3-effect` 的 `GlEffectsFrameProcessor` 挂 GL 着色器，档位策略为纯 Kotlin。

**实际实现**：
- 依赖 `androidx.media3:media3-effect:1.4.1`（`app/build.gradle.kts:98`）。
- 效果实现 `media/Anime4kCnnGlEffect.kt:9-11`，加载 `assets/shaders/` 下 4 个 `.passes` 着色器（`a4k_standard` / `a4k_standard_4x` / `a4k_strong` / `a4k_strong_4x`）。
- 档位策略 `util/VideoEnhancePolicy.kt`（关 / 标准 / 强 三档，`:10`、`:16`）。
- 接入点 `player/PlayerManager.kt`：导入效果（`:35`）、起播时 `applyEffectsToPlayer`（`:301-302`）、`setVideoEnhanceMode`（`:480-483`、`145-146`）；状态栏 HUD 在手机播放页统计 FPS/耗时（`ui/mobile/MobileNativePlayerActivity.kt:792-869`）。
- **Anime4K 超分已经合入主线并可用**，不是规划项。

**验证方式**：`VideoEnhancePolicyTest`（档位策略）、真机目视（HUD 与超分效果）。

## 5. 播放状态机、重试与切台

**实际实现**：
- `player/PlaybackReducer.kt`：合法状态路径、非法转换保持原状态、Error 态忽略后续回调。
- `player/RetryPolicy.kt`：候选源生成与协议过滤、主源退避（1500/3000ms）、Failover 到备用源、全部耗尽后进 Fatal；401/403/429 快速失败（不重试当前源、立即切源、无备用源即 Fatal），500/503 仍走退避。
- `player/ChannelNavigator.kt`：id/streamUrl 定位、上下切台、首尾循环、单频道/空列表、分类扁平化。
- `player/PlaybackErrorMapper.kt`：HTTP 状态码（含 code=0 边界）、超时、网络、源解析、未知原因分类。
- 按键拦截在 TV 端 `ui/tv/TvPlayerActivity.dispatchKeyEvent`、触控端 `ui/mobile/MobileNativePlayerActivity.dispatchKeyEvent`，均早于 `onKeyDown`（Media3 `PlayerView` 会抢先消费方向键）。双端分流与旋转策略见 [UI 路由]({{< relref "/docs/dev/ui-routing" >}})。

**验证方式**：`RetryPolicyTest`、`PlaybackReducerTest`、`ChannelNavigatorTest`、`PlaybackErrorMapperTest`；改按键/控制器可见性后须真机回归（见 [测试策略]({{< relref "/docs/dev/testing" >}})）。

## 6. 双端入口与目录呈现

**实际实现**（对应 B15 / B17 / B20）：
- `MainActivity.kt:27-38` 按 `DeviceUtils.isTvDevice` 分流：TV 设备加载 Leanback `MainBrowseFragment`；手机/平板转交 `MobileMainActivity`（RecyclerView 触控网格）。
- 播放页共享宿主 `ui/player/NativePlayerHostActivity.kt`（只依赖 domain + Android View + `PlayerManager`，不做设备形态判断、不硬编码业务数据），TV 端 `TvPlayerActivity`、触控端 `MobileNativePlayerActivity` 各自承接专属交互。
- `ui/shared/` 是**跨端共用件 + 手机/webplayer 专用件**的集合，而非"全部两端共用"：
  - 跨端共用：`PlayerUiPreferences`、`PlayerTransitionAndPipPolicy`、`ChannelDrawerModel`、`ChannelDrawerAdapter`；
  - 手机/WebView 专用：`PlayerTransitionHelper`（仅手机触控/WebView）、`ChannelCategoryPolicy`（手机端分类策略，明确不触碰 TV）。

**验证方式**：`DeviceUtilsTest`、`MobileHomeLayoutGuardTest`、`PlayerTransitionAndPipPolicyTest`、`ChannelCategoryPolicyTest`，以及双端真机回归。

## 7. 明文放行与安全边界

**实际实现**：`res/xml/network_security_config.xml` 仅对 `*.qing.mgtv.com` 放行明文 HTTP（MGTV CDN 边缘回源需要），其余域名默认禁止明文。`media/ScopedHeaderDataSourceFactory.kt` 与 `domain/stream/HeaderHostPolicy.kt` 强制 Host 白名单，防止把源专用请求头带到第三方域名。数据层源码守卫测试断言 `data/mgtv/` 下不出现 32 位 sign 字面量、IP、`ftc=`/`sftc=`/Cookie。

**验证方式**：`HeaderHostPolicyTest`、`MgtvEndpointsTest`（源码守卫）、`MgtvFailClosedHardeningTest`。

## 8. 已知技术债（当前状态）

| # | 条目 | 当前状态 | 证据 |
|---|---|---|---|
| #29 | 302 跟随沿用原请求头 | **已修复**：逐跳清空重过滤、Host 白名单强制 | `media/ScopedHeaderDataSourceFactory.kt:83-88` |
| #31 | 手机端独立分组/双端接入 | **手机与 TV 均已接入**：TV 浏览页展示 MGTV 分段并可进播放页 | `util/TvChannelRoutePolicy.kt`、`MainBrowseFragment` |
| L2 | 仪器测试（`androidTest`） | 未建立：无 `androidTest` 源集、无 `androidx.test` 依赖 | [测试策略]({{< relref "/docs/dev/testing" >}}) |
| — | CCTV/订阅历史管线 | 已移除，相关内容归档于 archive | 随包 assets 仅见 §2 |

更完整的历史技术债编号与目标架构设计见归档 [ARCHITECTURE_REVIEW]({{< relref "/docs/archive/audit/ARCHITECTURE_REVIEW" >}})、[TECH_DEBT]({{< relref "/docs/archive/audit/TECH_DEBT" >}})。
