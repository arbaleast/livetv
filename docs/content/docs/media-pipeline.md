---
title: "双源媒体管线：目录合并与双播放引擎"
linkTitle: "媒体管线"
description: "当前 main 的双源目录合并（CompositeCatalogCoordinator）、MGTV/Media3 播放链路、CCTV/WebView 播放链路与跨引擎切换的实际实现"
weight: 80
aliases: ["/docs/dev/media-pipeline"]
---

本文面向需要理解或改动播放链路的开发者，讲清当前 `main` 已实现的两条具体链路：两路目录如何合并、两路频道如何播放、手机端如何从 WebView 无缝切到原生播放器。鸟瞰见[架构与数据流]({{< relref "/docs/architecture" >}})，"为什么选 Media3 / WebView"见[设计决策与取舍]({{< relref "/docs/design" >}})，普通用户操作见[电视端操作]({{< relref "/docs/tv" >}})与[手机/平板操作]({{< relref "/docs/mobile" >}})。源码路径以 `app/src/main/java/com/livetv/android/` 为前缀（下文简写为包内路径）。原生 VDN+Media3 的 CCTV 早期方案与 No-Go 论证属于历史研究，见[早期 CCTV 媒体管线研究]({{< relref "/docs/archive/cctv-media-pipeline" >}})与[MGTV 接入历史报告]({{< relref "/docs/archive/mgtv-gap-report" >}})。

## 1. 双源目录合并

**产品需求**：TV 与手机首页展示一份统一频道目录，来源为 CCTV 静态元数据与 MGTV 公开目录，任一来源不可用不能拖垮另一来源。

**设计方案**：两源各自异步加载、分槽持有快照，全部完成后合并一次写入统一 store。

**实际实现**：
- 协调器是纯 Kotlin 的 `domain/repository/CompositeCatalogCoordinator.kt`。
  - 双槽加载入口 `refreshCctv(callback)` 与 `refreshMgtv(callback)`；`refresh(callback)` 并发触发两源，用完成计数保证**只在两源都完成后回调一次**，且回调时 `store.update(merged)` 已执行。
  - 合并动作 `applySource(isCctv, categories)` 落到槽位，齐备时 `ChannelCatalogMerger.merge(latestCctv, latestMgtv)` → `store.update(merged)`。合并规则：CCTV 在前、MGTV 在后，同分类 id 合并、按 `channel.id` 去重、单侧为空保留另一侧。合并器本体是 `domain/repository/ChannelCatalogMerger.kt`。
  - CCTV 源：`data/cctv/CctvCatalogCoordinator.kt` 读 `assets/cctv_channels.json`（仅静态元数据，`cctv:` 频道 `streamUrl` 恒空）。
  - MGTV 源：`data/mgtv/MgtvCatalogCoordinator.kt` 走公开目录接口拉取解析。
- UI 侧加载入口：
  - TV：`ui/MainBrowseFragment.kt` 的 `reloadCatalogs(preserveFocus)`；
  - 手机首页：`ui/mobile/MobileMainActivity.kt` 的 `reloadCatalogs(silent)`、`loadChannels()`；
  - 播放页宿主：`ui/player/NativePlayerHostActivity.kt` 的 `ensureCatalogLoaded()`。

**验证方式**：`CompositeCatalogCoordinatorTest`（乱序到达、单源失败保留另一槽、回调仅一次且此时 store 已更新）、`ChannelCatalogMergerTest`、`CctvChannelCatalogTest`、`CctvCatalogSourceGuardTest`。

## 2. MGTV 播放引擎（Media3）

**产品需求**：点选 MGTV 频道能真实出画，签名不落源码，播放地址可刷新，请求头不泄漏。

**设计方案**：纯 Kotlin 数据层做签名/选源/解析，Media3 ExoPlayer 负责解码，Host 请求头按白名单隔离。

**实际实现**：
- **本地签名**：`data/mgtv/MgtvSigner.kt`（object），`sign()` 按参数名排序拼接、前后加 `SALT`、MD5 转 32 位大写十六进制；签名在内存中完成，不落盘任何凭据文件。`HttpMgtvSourceFetcher.kt` 带 sign 与设备 id 发请求。
- **选源**：`data/mgtv/MgtvSourceSelector.kt` 不以 `isp2p` 作为过滤条件，`cameraId=221`（`isp2p=1`）的源仍可放行；仅保留非 Drm、`.m3u8`、`effectiveHdcp == 0`、合法 `https://` 且 host 非空的源，清晰度优先匹配、未命中按分辨率确定性回退、无合规源返回 null。
- **解析与会话刷新**：`data/mgtv/MgtvStreamResolver.kt`（class）的 `resolve` 把播放源解析为可播放流（含过期时间）；`domain/stream/StreamRefreshCoordinator.kt` 做临期刷新（`prepareForPlayback`）、403 单次重解析、第二次快速失败、429 立即快速失败（`onPlaybackHttpError`）；`domain/stream/RoutingStreamResolver.kt` 的 `isMgtvChannel` 按 `mgtv:` 前缀路由。
- **请求头隔离与 302 跟随**：`media/ScopedHeaderDataSourceFactory.kt` 跳转后逐跳清空旧请求头再按目标 URL 重新过滤（`setHttpRequestHeaders(emptyMap())`、`filterHeadersForUrl`）；Host 白名单由 `HeaderHostPolicy.isHostAllowed(..., requireHttps=false)` 强制；跳转目标**同时接受 http/https**（明文回源），最大 `MAX_REDIRECTS = 5`。明文只对 `*.qing.mgtv.com` 放行（`res/xml/network_security_config.xml`）。
- **画质增强**：`player/PlayerManager.kt` 经 `media3-effect:1.4.1` 挂 `media/Anime4kCnnGlEffect.kt`（`Anime4kCnnGlEffect : VideoEnhanceEffect`，4 个 `.passes` 在 assets/shaders），`util/VideoEnhancePolicy.kt` 三档策略；超分已合入主线。

**验证方式**：`MgtvSignerTest`（黄金向量）、`MgtvSourceSelectorTest`、`MgtvJsonParserTest`、`MgtvStreamResolverTest`、`HttpMgtvSourceFetcherTest`、`MgtvHttpClientTest`、`MgtvEndpointsTest`（源码守卫）、`MgtvProviderTest`、`MgtvFailClosedHardeningTest`、`StreamRefreshCoordinatorTest`、`RoutingStreamResolverTest`、`HeaderHostPolicyTest`、`VideoEnhancePolicyTest`。

## 3. CCTV 播放引擎（WebView）

**产品需求**：把仅元数据的 `cctv:` 频道变成可播放直播，并与 Media3 播放链路隔离（原生 VDN+Media3 方案 No-Go 结论见历史档案）。

**设计方案**：用隔离的 WebView 承载频道页，静音相邻台预热 + 旧槽位短 TTL 保活以支持快速回切。

**实际实现**：
- 引擎 `webplayer/CctvWebEngine.kt` 使用 `android.webkit.WebView`；三条机制在类注释中明确——1-Slot 预热池、`previousSlot` 2s TTL 热恢复、`promoteWarmSlot` 同步代次。
- **1-Slot 预热**：`warmSlot` 持有预热 WebView，`warmPoolPrepareRunnable` / `warmPoolPollRunnable` 准备与轮询，`warmPromoteWatchdogRunnable` 做代次看门狗；预热常量 `WARM_POOL_PREPARE_DELAY_MS = 1800L`、`WARM_POLL_MS = 300L`、`WARM_PROMOTE_WATCHDOG_MS = 1500L`；预热期间屏蔽媒体播放由 `webplayer/CctvWebWarmPoolPolicy.kt` 判定。
- **2s TTL 保活**：`previousSlot` 保留上一频道，`previousSlotExpireRunnable` 到点销毁并重新排预热，`PREVIOUS_SLOT_TTL_MS = 2_000L`，旧槽静音+隐藏保活逻辑在 `keepAsPreviousSlot`，销毁入口 `destroyPreviousSlot`。
- **静态资源 LRU 缓存**：`webplayer/CctvWebStaticResourceCache.kt` 是**进程内内存** LRU（`LinkedHashMap`，accessOrder=true），缓存 `.js`/`.wasm`/`.css`，上限 16MB / 单条 4MB / TTL 15 分钟；准入策略 `CctvWebStaticCachePolicy` 的 `isCacheableStaticAsset`、`mimeTypeForPath` 定义在同一文件；资源拦截由 `CctvWebResourceBlocker` 控制。该缓存是进程内内存缓存，重启即清空。
- **切台与路由**：切台动作 sealed interface `CctvWebSwitchAction` 定义在 `webplayer/CctvWebSwitchPolicy.kt`，配合 `CctvWebSwitchGeneration.kt` 做代次防抖；`util/TvChannelRoutePolicy.kt` 把 `cctv:` 路由到 WebView、`mgtv:` 路由到 ExoPlayer。TV 端对 CCTV 的拦截见[UI 与双端路由]({{< relref "/docs/ui-routing" >}})。
- **4K 点播池**：生产实现 `webplayer/Cctv4kVodPool.kt`（object），资源文件 `assets/cctv_4k_vod_pool.json`（文件名常量 `ASSET_FILE_NAME`）。

**验证方式**：`CctvWebWarmupTest`、`CctvWebWarmPoolPolicyTest`、`CctvWebStaticResourceCacheTest`、`CctvWebSwitchGenerationTest`、`CctvWebSwitchActionTest`、`CctvWebResourceBlockerTest`、`CctvWebNavigationPolicyTest`、`CctvWebGestureControllerTest`、`CctvWebChannelTest`、`CctvWebPrototypeGuardTest`、`Cctv4kVodPoolTest`、`TvChannelRoutePolicyTest`。

## 4. 跨引擎切换（手机端 WebView → 原生播放器）

**产品需求**：手机端从 CCTV WebView 频道跳到 MGTV 频道时，画面无缝衔接、不留黑屏、不出现双音轨。

**设计方案**：先抓取旧 WebView 的最后一帧，再启动原生播放器并交接位图，最后彻底销毁 WebView；全程只保留一个活跃播放引擎。

```
用户从 CCTV WebView 切到 MGTV
  └→ 抓取旧 WebView 最后一帧（captureCrossEngineLastFrameAndFinish）
      └─ 经 PixelCopy + 非黑校验 + 2 Vsync → 位图交接
          └→ stash → consume → startSeamless
              └→ 启动原生播放器并销毁 WebView（destroyWebView → view.destroy）
                  └→ 仅一个活跃播放引擎（防双音轨）
```

**实际实现坐标**：

| 环节 | 文件与位置 | 关键方法 / 行为 |
|---|---|---|
| 协调器 | `webplayer/CrossEngineSwitchCoordinator.kt`（internal class） | `start`、抓尾帧 `captureCrossEngineLastFrameAndFinish`（`PixelCopy.request`、非黑校验）、完成切换 `completeCrossEngineSwitchToNativePlayer`、取消 `cancelPendingCapture`；尾帧经 2 个 Vsync 提交 |
| 位图交接 | `ui/shared/PlayerTransitionHelper.kt`（internal object） | `stashCrossEngineLastFrame` → `consumeCrossEngineLastFrame` → `startSeamlessCrossEngineSwitch` |
| WebView 销毁 | `CrossEngineSwitchCoordinator.kt` → `CctvWebPlayerActivity.kt` → `CctvWebEngine.kt` | `engine.destroyWebView()` → `destroyWebView` → `destroySingleWebView` → `view.destroy()` |
| 防双音轨 | `PlayerTransitionHelper.kt` | `dismissOtherEngineBeforeLaunch` 与 `registerActiveMobilePlayer` 保证单活跃实例；调用点 `CctvWebPlayerActivity.kt`、`MobileNativePlayerActivity.kt`、`MobileMainActivity.kt` |

**验证方式**：切换时序与像素交接依赖真机（见[测试策略]({{< relref "/docs/testing" >}})的真机回归清单），纯 JVM 单测只覆盖其中的纯策略部分。

## 5. 双引擎对照

| 维度 | MGTV | CCTV |
|---|---|---|
| 目录来源 | 公开目录接口（`data/mgtv/`） | 随包静态元数据（`assets/cctv_channels.json`） |
| `streamUrl` | 接口解析后可得 | 恒为空（仅元数据） |
| 播放引擎 | Media3 ExoPlayer（`player/` + `media3-effect`） | 隔离 WebView（`webplayer/`） |
| 签名/鉴权 | 本地 `MgtvSigner`，无落盘凭据 | 无签名，频道页内 JS/WASM |
| 画质增强 | Anime4K 超分三档（已合入） | 由频道页自身决定 |
| 明文放行 | 仅 `*.qing.mgtv.com`（302 回源） | 由 WebView 资源策略约束 |
| 双端覆盖 | 手机 + TV 均接入 | 仅手机/平板，TV 不展示 |
| 切台机制 | `ChannelNavigator` + `RetryPolicy` | 1-Slot 预热 + 2s TTL 保活 + generation 防抖 |

继续深入可看[UI 与双端路由]({{< relref "/docs/ui-routing" >}})与[测试策略]({{< relref "/docs/testing" >}})。
