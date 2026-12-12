---
title: "双源媒体管线：目录合并与双播放引擎"
linkTitle: "媒体管线"
description: "当前 main 的双源目录合并（CompositeCatalogCoordinator）、MGTV/Media3 播放链路与 CCTV/WebView 播放链路的实际实现"
weight: 80
aliases: ["/docs/dev/media-pipeline"]
---

> **读者与前提**：本文面向需要理解或改动播放链路的开发者，假设你已读过 [架构与数据流]({{< relref "/docs/architecture" >}}) 的鸟瞰。本文只讲两条具体链路的实现细节；"为什么选 Media3 / WebView"的取舍见 [设计决策与取舍]({{< relref "/docs/design" >}})。源码路径以 `app/src/main/java/com/livetv/android/` 为前缀（下文简写为包内路径）。

本文只讲**当前 `main` 已实现**的媒体管线：两路目录如何合并、两路频道如何播放。原生 VDN+Media3 的 CCTV 早期方案、签名还原与 No-Go 论证属于历史研究，见归档 [CCTV 媒体管线]({{< relref "/docs/archive/cctv-media-pipeline" >}})与 [MGTV 接入报告]({{< relref "/docs/archive/mgtv-gap-report" >}})。源码路径以 `app/src/main/java/com/livetv/android/` 为前缀（下文简写为包内路径）。

## 1. 双源目录合并

**产品需求**：TV 与手机首页展示一份统一频道目录，来源为 CCTV 静态元数据与 MGTV 公开目录，任一来源不可用不能拖垮另一来源。

**设计方案**：两源各自异步加载、分槽持有快照，全部完成后合并一次写入统一 store。

**实际实现**（对应 B4 / B5）：
- 协调器：`domain/repository/CompositeCatalogCoordinator.kt:21`（**不是** `data/catalog/`）。
  - 双槽加载入口 `refreshCctv(callback)`（`:37`）与 `refreshMgtv(callback)`（`:42`）；`refresh(callback)`（`:47-65`）并发触发两源，用完成计数 `onSourceDone` 保证**只在两源都完成后回调一次**，且回调时 `store.update(merged)` 已执行。
  - 合并动作 `applySource(isCctv, categories)`（`:58`）落到槽位，齐备时 `ChannelCatalogMerger.merge(latestCctv, latestMgtv)`（`:63`）→ `store.update(merged)`（`:64`）。合并规则：CCTV 在前、MGTV 在后，同分类 id 合并、按 `channel.id` 去重、单侧为空保留另一侧。
- CCTV 源：`data/cctv/CctvCatalogCoordinator.kt` 读 `assets/cctv_channels.json`（仅静态元数据，`cctv:` 频道 `streamUrl` 恒空）。
- MGTV 源：`data/mgtv/MgtvCatalogCoordinator.kt` 走公开目录接口拉取解析。
- **UI 侧加载入口的真实方法名**（不要再写成 `reloadMgtvCatalog()` / `ensureMgtvCatalogLoaded()`）：
  - TV：`ui/MainBrowseFragment.kt:312` `reloadCatalogs(preserveFocus)`；
  - 手机首页：`ui/mobile/MobileMainActivity.kt:589` `reloadCatalogs(silent)`、`:841` `loadChannels()`；
  - 播放页宿主：`ui/player/NativePlayerHostActivity.kt:338` `ensureCatalogLoaded()`；
  - 手机播放页：`ui/mobile/MobileNativePlayerActivity.kt`（视频信息面板 `:792`）。

**验证方式**：`CompositeCatalogCoordinatorTest`（乱序到达、单源失败保留另一槽、回调仅一次且此时 store 已更新）、`ChannelCatalogMergerTest`、`CctvChannelCatalogTest`、`CctvCatalogSourceGuardTest`。

## 2. MGTV 播放引擎（Media3）

**产品需求**：点选 MGTV 频道能真实出画，签名不落源码，播放地址可刷新，请求头不泄漏。

**设计方案**：纯 Kotlin 数据层做签名/选源/解析，Media3 ExoPlayer 负责解码，Host 请求头按白名单隔离。

**实际实现**：
- **本地签名**：`data/mgtv/MgtvSigner.kt`（`sign()` 按参数名排序拼接、前后加 `SALT`、MD5 转 32 位大写十六进制）；`HttpMgtvSourceFetcher.kt` 带 sign 与设备 id 发请求。旧的 `MgtvCredentialProvider` 门禁已删除。
- **选源**（对应 B2）：`data/mgtv/MgtvSourceSelector.kt:15-18` 不再按 `isp2p==0` 过滤——`cameraId=221 isp2p=1` 仍放行；`:30-39` 仅过滤非 Drm、非 m3u8、`hdcp!=0`、非 https 的源，清晰度优先匹配、未命中按分辨率确定性回退、无合规源返回 null。
- **解析与会话刷新**：`data/mgtv/MgtvStreamResolver.kt` 把播放源解析为可播放流（含过期时间）；`domain/stream/StreamRefreshCoordinator.kt` 做临期刷新、403 单次重解析、第二次快速失败、429 立即快速失败；`domain/stream/RoutingStreamResolver.kt` 按 `mgtv:` 前缀路由。
- **请求头隔离与 302**（对应 B13/B14）：`media/ScopedHeaderDataSourceFactory.kt` 逐跳清空旧请求头重过滤（`:83-88`）、Host 白名单强制（`:101-102`）、跳转目标接受 http/https（`:113-118`）、最大 `MAX_REDIRECTS` 限制（`:75`）。明文只对 `*.qing.mgtv.com` 放行（`res/xml/network_security_config.xml`）。技术债 #29 已修复。
- **画质增强**：`player/PlayerManager.kt` 经 `media3-effect:1.4.1` 挂 `media/Anime4kCnnGlEffect.kt`（assets/shaders 下 4 个 `.passes`），`util/VideoEnhancePolicy.kt` 三档策略；超分已合入主线。

**验证方式**：`MgtvSignerTest`（黄金向量）、`MgtvSourceSelectorTest`、`MgtvJsonParserTest`、`MgtvStreamResolverTest`、`HttpMgtvSourceFetcherTest`、`MgtvHttpClientTest`、`MgtvEndpointsTest`（源码守卫）、`MgtvProviderTest`、`MgtvFailClosedHardeningTest`、`StreamRefreshCoordinatorTest`、`RoutingStreamResolverTest`、`HeaderHostPolicyTest`、`VideoEnhancePolicyTest`。

## 3. CCTV 播放引擎（WebView）

**产品需求**：把仅元数据的 `cctv:` 频道变成可播放直播，并与 Media3 播放链路隔离（原生 VDN+Media3 方案 No-Go 结论见归档）。

**设计方案**：用隔离的 WebView 承载频道页，静音相邻台预热 + 旧槽位短 TTL 保活以支持快速回切。

**实际实现**：
- 引擎 `webplayer/CctvWebEngine.kt`：使用 `android.webkit.WebView`（`:27`）；注释 `:56` 明确三条机制——1-Slot 预热池、`previousSlot` 2s TTL 热恢复、`promoteWarmSlot` 同步代次。
- **1-Slot 预热**：`warmSlot`（`:225`）持有预热 WebView，`warmPoolPrepareRunnable` / `warmPoolPollRunnable`（`:235-236`）准备与轮询；`warmPromoteWatchdogRunnable`（`:237-242`）做代次看门狗；预加载期间屏蔽媒体播放由 `CctvWebWarmPoolPolicy.shouldBlockMediaDuringPreload` 判定（`:417`）。
- **2s TTL 保活**：`previousSlot`（`:226`）保留上一频道；`previousSlotExpireRunnable`（`:244-246`）到点销毁并重新排预热；`PREVIOUS_SLOT_TTL_MS = 2_000L`（`:1747`），日志 `:1655-1656`。
- **静态资源 LRU 缓存**：`webplayer/CctvWebStaticResourceCache.kt:84` 缓存 JS/CSS/WASM，策略在 `CctvWebStaticCachePolicy.kt`（缓存 `.js`/`.wasm`）；另有 `CctvWebResourceBlocker` 控制资源加载。
- **切台与路由**：`webplayer/CctvWebSwitchAction.kt` + `CctvWebSwitchGeneration.kt` 处理切台代次防抖；`util/TvChannelRoutePolicy.kt:26-31` 把 `cctv:` 路由到 WebView、`mgtv:` 路由到 ExoPlayer。TV 浏览页不展示 CCTV 分段。
- 目录池：`webplayer/Cctv4kVodPoolTest` / `assets/cctv_4k_vod_pool.json` 对应 4K 点播池资源。

**验证方式**：`CctvWebWarmupTest`、`CctvWebWarmPoolPolicyTest`、`CctvWebStaticResourceCacheTest`、`CctvWebSwitchGenerationTest`、`CctvWebSwitchActionTest`、`CctvWebResourceBlockerTest`、`CctvWebNavigationPolicyTest`、`CctvWebGestureControllerTest`、`CctvWebChannelTest`、`CctvWebPrototypeGuardTest`、`TvChannelRoutePolicyTest`。

## 4. 双引擎对照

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

> 上表是**现行实现**对照。历史 No-Go 判断、四项阻断与"TV 未接入 MGTV"等旧结论均已解除，见归档 [MGTV 接入报告]({{< relref "/docs/archive/mgtv-gap-report" >}})。

## 前置阅读 / 下一步

- **前置阅读**：[架构与数据流]({{< relref "/docs/architecture" >}})（鸟瞰）、[设计决策与取舍]({{< relref "/docs/design" >}})（双引擎取舍）
- **下一步**：[UI 与双端路由]({{< relref "/docs/ui-routing" >}})（双端入口与按键拦截）、[测试策略]({{< relref "/docs/testing" >}})（真机回归清单）
