---
title: "双源媒体管线"
linkTitle: "媒体管线"
description: "从目录合并到双引擎播放与跨引擎切换的完整链路"
weight: 80
aliases: ["/docs/dev/media-pipeline"]
---

这篇文档回答一个问题：从应用启动拿到频道表，到你点开一个频道出画面、再切到另一个频道、最后退出释放，画面和声音在系统里到底是怎么一步步走通的。整体分层见[架构与数据流]({{< relref "/docs/architecture" >}})，为什么选这两套引擎见[设计决策与取舍]({{< relref "/docs/design" >}})。

## 从点击到出画面：主线全貌

先把主干摆出来，一眼看清一帧画面是怎么从零走到屏幕上的。

```
启动 App
 └→ 两路目录异步加载、分槽持有
     ├─ CCTV 静态元数据
     └─ MGTV 公开目录接口
 └→ 两路返回后合并一次，写入统一目录
 └→ 点频道，按 id 前缀分流
     ├─ mgtv: → Media3 原生播放（本地签名 → 选源 → 解析 → 出画，手机可开超分）
     └─ cctv: → 仅手机/平板，隔离 WebView 播放（相邻台预热 + 旧槽保活）
手机端跨引擎切台（WebView → 原生）
 └→ 抓旧页尾帧 → 交接位图 → 启原生 → 销毁 WebView（全程单活跃引擎）
```

打开应用时，系统分两路去拿节目单，一路是随包带的固定名单，一路是网上的公开名单，两路各自装进自己的格子；两路都返回（无论成功还是失败）后合并一次，单路失败或返回空时保留另一路和旧槽数据，完整目录随后摆到首页。你点一个台，系统先看台号前缀决定用哪套播放引擎：芒果台交给原生播放器解码，央视台交给一个隔离的网页去跑它自己的脚本。切台时不会把旧画面直接扔掉，而是后台预加载一个相邻频道、又把刚离开的台短暂停着，所以回切几乎不用等。手机上从央视台跳到芒果台时，系统先把旧画面最后一帧抓下来交给新引擎，再关掉旧引擎，于是你看不到黑屏，也不会两套引擎一起出声。

## 分步拆解

顺着主干，把每一段拆开讲清楚。先说清双端覆盖：芒果频道手机与电视都接入，央视频道只在手机与平板播放、电视端不展示。

### 双源目录：两路各自加载，合成一份

**做什么**：首页那份统一目录来自两处——CCTV 随包静态元数据和 MGTV 公开目录接口。两路各自异步拉取、各占一个槽（分槽持有，指每一路的快照单独存放、互不覆盖），全部完成后合并一次写入统一目录。

**为什么这样设计**：任一来源不可用都不能拖垮另一来源。只有两路都结束才回调一次，保证回调那一刻目录已经是合并后的完整结果，界面不会先显示半份再补。

**核心实现**：

- 协调与合并：纯 Kotlin 协调器 `CompositeCatalogCoordinator` 提供 `refreshCctv` / `refreshMgtv` 两个双槽入口，`refresh` 并发触发两源并用完成计数保证只回调一次，`applySource` 把结果落到槽位；齐备时经 `ChannelCatalogMerger` 的 `merge` 合并再 `store.update`。合并规则是 CCTV 在前、MGTV 在后，同分类 id 合并、按频道 id 去重、单侧为空保留另一侧。
- 两路来源：CCTV 由 `CctvCatalogCoordinator` 读 `assets/cctv_channels.json`（仅静态元数据，`cctv:` 频道播放地址恒空）；MGTV 由 `MgtvCatalogCoordinator` 走公开接口拉取解析。
- 界面入口：电视 `MainBrowseFragment.reloadCatalogs`、手机首页 `MobileMainActivity.reloadCatalogs` 与 `loadChannels`、播放页宿主 `NativePlayerHostActivity.ensureCatalogLoaded`。

### MGTV 播放：本地签名、选源与原生解码

**做什么**：点选 MGTV 频道要能真实出画，签名不写死在源码里，播放地址过期能刷新，请求头不泄漏。纯 Kotlin 数据层负责签名、选源、解析，原生播放器 Media3 ExoPlayer 负责解码。

**为什么这样设计**：签名凭据和请求头都是安全敏感物，放在纯 Kotlin 层可单测、可白盒验证，解码交给系统播放器则不必自己实现缓冲与渲染。

**核心实现**：

- 本地签名：`MgtvSigner` 的 `sign()` 按参数名排序拼接、前后加盐值（SALT，一段固定密钥串）、MD5 转 32 位大写十六进制；签名在内存中完成，不落盘任何凭据文件。`HttpMgtvSourceFetcher` 带签名与设备 id 发请求。
- 选源：`MgtvSourceSelector` 选源时不按 `isp2p`（一个互动标记）过滤，带 `isp2p=1` 的 `cameraId=221` 源正常放行；只保留非 Drm、`.m3u8`、HDCP 保护位为零（`effectiveHdcp == 0`）、合法 https 且 host 非空的源，清晰度优先匹配、未命中按分辨率确定性回退、无合规源返回空。
- 解析与会话刷新：`MgtvStreamResolver.resolve` 把播放源解析成可播放流并附带过期时间；`StreamRefreshCoordinator` 做临期刷新（`prepareForPlayback`）、403 单次重解析、第二次快速失败、429 立即快速失败（`onPlaybackHttpError`）；`RoutingStreamResolver.isMgtvChannel` 按 `mgtv:` 前缀路由。播放状态机的切台与重试分别由 `ChannelNavigator` 与 `RetryPolicy` 承担。
- 请求头隔离与跳转跟随：`ScopedHeaderDataSourceFactory` 在每次跳转后逐跳清空旧请求头、再按目标地址重新过滤（`setHttpRequestHeaders` 传空表、`filterHeadersForUrl` 按新目标重算）；Host 白名单（只允许把请求头带给指定域名的策略）由 `HeaderHostPolicy.isHostAllowed` 强制、此处不要求 https（`requireHttps=false`），白名单之外一律不传，这种宁可少带也不误传的策略叫 fail-closed。跟随跳转时同时接受 http 与 https（明文回源），最大跳数 5；明文只对 `*.qing.mgtv.com` 放行，配置在 `res/xml/network_security_config.xml`。
- 画质增强：`PlayerManager` 经 Media3 的 effect 依赖挂上 `Anime4kCnnGlEffect`（一种超分后处理），它继承 `VideoEnhanceEffect`、含 4 个着色器通道（passes，放在 assets/shaders），`VideoEnhancePolicy` 提供三档策略；构建依赖版本见[日常开发]({{< relref "/docs/development" >}})。

### CCTV 播放：隔离网页、预热保活与资源缓存

**做什么**：把只有元数据的 `cctv:` 频道变成可播放直播，并与原生播放链路隔离。引擎 `CctvWebEngine` 用系统 WebView 承载频道页，靠三种机制把等待藏起来。

**为什么这样设计**：央视频道页的播放依赖页面自身脚本，交给隔离网页就不必改造原生播放器；预热和保活则用来消除切台黑屏。

**核心实现**：

- 1-Slot 预热（提前在后台把一个相邻频道准备好、点台时直接拿现成的）：`CctvWebEngine` 持有一个预热用的 WebView 槽位，`promoteWarmSlot` 同步代次；预热期间是否屏蔽媒体播放由 `CctvWebWarmPoolPolicy` 判定。
- 保活与回切：`previousSlot` 保留上一频道，旧槽静音加隐藏的保活逻辑在 `keepAsPreviousSlot`，到期后由 `destroyPreviousSlot` 销毁并重新排预热。这里的短 TTL（保活时长，指旧槽能活多久）默认 2 秒，到期即回收。
- 静态资源缓存：`CctvWebStaticResourceCache` 是进程内内存 LRU（最近最少使用淘汰策略）缓存，用 `LinkedHashMap` 按访问顺序排列，缓存脚本、WASM 与样式文件；准入策略 `CctvWebStaticCachePolicy` 的 `isCacheableStaticAsset` 与 `mimeTypeForPath` 定义在同一文件，资源拦截由 `CctvWebResourceBlocker` 控制。它是进程内缓存，重启即清空。
- 切台与路由：切台动作是一个密封接口 `CctvWebSwitchAction`（定义在 `CctvWebSwitchPolicy`），配合 `CctvWebSwitchGeneration` 做代次防抖（每次切台递增代次号，旧代次的延迟结果作废，避免竞态）。两端分流不同：手机端由 `MobileMainActivity` 按频道 id 前缀把 `cctv:` 交给 `CctvWebPlayerActivity`（隔离 WebView）、把 `mgtv:` 交给原生播放器；电视端由 `TvChannelRoutePolicy` 放行 `mgtv:` 并拦截 `cctv:`（提示暂不支持）。细节见[UI 与双端路由]({{< relref "/docs/ui-routing" >}})。
- 4K 点播池：`Cctv4kVodPool` 读取随包的 CCTV-4K 官方专辑列表，只放行官方地址、丢弃损坏或非法条目，轮播下一期时自动避开当前正在播放的那一期。

### 跨引擎切换：抓尾帧交接，不留黑屏

**做什么**：手机端从央视网页频道跳到芒果原生频道时，画面无缝衔接、不留黑屏、不出现双音轨。做法是先把旧网页最后一帧抓下来（尾帧），启动原生播放器并交接位图，再彻底销毁网页；全程只保留一个活跃引擎。

**为什么这样设计**：直接销毁旧网页会露出一帧黑屏，两个引擎同时出声则是灾难，所以先交接画面再关旧引擎、并强制单活跃实例。

**核心实现**：

- 编排与抓帧：`CrossEngineSwitchCoordinator` 的 `start` 发起，抓尾帧 `captureCrossEngineLastFrameAndFinish` 经系统图像拷贝接口（`PixelCopy.request`）加非黑校验、跨两个垂直同步信号（Vsync，屏幕刷新节拍）后提交位图，`completeCrossEngineSwitchToNativePlayer` 完成切换，`cancelPendingCapture` 取消。
- 接力与单活跃：`PlayerTransitionHelper` 用 `stashCrossEngineLastFrame` 存入、`consumeCrossEngineLastFrame` 取出、`startSeamlessCrossEngineSwitch` 无缝启动，并以 `dismissOtherEngineBeforeLaunch` 与 `registerActiveMobilePlayer` 保证全程只有一个活跃引擎。
- 释放：旧网页经 `destroyWebView` 逐层销毁，调用点分布在 `CctvWebPlayerActivity`、`MobileNativePlayerActivity` 与 `MobileMainActivity`。时序与像素交接依赖真机验证，纯 JVM 单测只覆盖其中的纯策略部分。

## 关键参数与阈值

下表是这些参数在全站的唯一权威落点。构建环境类常量（如 Media3 依赖版本）不在此重复，见[日常开发]({{< relref "/docs/development" >}})。

| 参数名 | 数值 / 规则 | 作用 | 归属类 |
|---|---|---|---|
| 播放错误恢复 | 403 单次重解析、第二次快速失败；429 立即快速失败 | 收敛地址过期重试 | `StreamRefreshCoordinator` |
| `MAX_REDIRECTS` | 5 跳；逐跳清空旧头再按目标重过滤，http / https 均可 | 防请求头泄漏、支持明文回源 | `ScopedHeaderDataSourceFactory` |
| 明文放行域 | 仅 `*.qing.mgtv.com` | 限定明文范围 | `network_security_config.xml` |
| 画质增强 | 三档超分、4 个着色器通道 | 提升画面清晰度 | `Anime4kCnnGlEffect` / `VideoEnhancePolicy` |
| `WARM_POOL_PREPARE_DELAY_MS` | 1800 毫秒 | 相邻台预热起步时机 | `CctvWebEngine` |
| `WARM_POLL_MS` | 300 毫秒 | 预热状态轮询节拍 | `CctvWebEngine` |
| `WARM_PROMOTE_WATCHDOG_MS` | 1500 毫秒 | 代次看门狗超时 | `CctvWebEngine` |
| `PREVIOUS_SLOT_TTL_MS` | 2 秒 | 回切时复用旧网页、消除黑屏 | `CctvWebEngine` |
| 静态资源缓存上限 | 进程内内存 LRU，16 MB / 单条 4 MB / TTL 15 分钟，重启清空 | 加速频道页加载 | `CctvWebStaticResourceCache` |
| 跨引擎尾帧交接 | 非黑校验 + 跨 2 个 Vsync 提交位图 | 无缝切换、防黑屏 | `CrossEngineSwitchCoordinator` |

## 改代码前须知与必跑测试

动这条链路前，先记住几条硬约束——它们都是真实踩过的坑。

**容易踩的坑**

- 跨引擎切换必须全程只有一个活跃播放引擎；旧网页销毁前要先完成位图交接，否则会黑屏或双音轨。
- 单源本次拉到空列表时不能覆盖另一源已合并的旧缓存，否则一次网络抖动就把整份目录清空。
- Host 白名单是 fail-closed：白名单之外的请求头一律不传，跳转后要先清空旧头再按新目标重过滤，别把头带到域外。
- 画质增强只对原生播放链路生效，央视网页频道由页面自身决定清晰度，不要给它套超分。
- 播放错误恢复要收敛：403 只重解析一次、第二次快速失败，429 立即失败，避免弱网下无限重试。
- 预热、保活与缓存都是进程内资源，销毁与释放路径必须完整，异常态也要走到释放，避免泄漏 WebView。

**必跑验证矩阵**

| 改动范围 | 必跑单元测试 | 是否需要真机验证与关注点 |
|---|---|---|
| 双源目录合并 | `CompositeCatalogCoordinatorTest`、`ChannelCatalogMergerTest`、`CctvChannelCatalogTest`、`CctvCatalogSourceGuardTest` | 否，纯 JVM 覆盖乱序到达、单源失败保留另一槽、回调时目录已更新 |
| MGTV 签名 / 选源 / 解析 | `MgtvSignerTest`（黄金向量）、`MgtvSourceSelectorTest`、`MgtvJsonParserTest`、`MgtvStreamResolverTest`、`HttpMgtvSourceFetcherTest`、`MgtvHttpClientTest`、`MgtvEndpointsTest`、`MgtvProviderTest`、`MgtvFailClosedHardeningTest` | 否，黄金向量是预先算好的输入输出对，用来锁死签名算法不被改动 |
| 会话刷新 / 路由 / 请求头 | `StreamRefreshCoordinatorTest`、`RoutingStreamResolverTest`、`HeaderHostPolicyTest` | 建议真机验弱网下的 403 / 429 反馈 |
| 画质增强 | `VideoEnhancePolicyTest` | 是，超分档位切换的实际观感 |
| CCTV 预热 / 保活 / 缓存 / 切台 | `CctvWebWarmupTest`、`CctvWebWarmPoolPolicyTest`、`CctvWebStaticResourceCacheTest`、`CctvWebSwitchGenerationTest`、`CctvWebSwitchActionTest`、`CctvWebResourceBlockerTest`、`CctvWebNavigationPolicyTest`、`CctvWebGestureControllerTest`、`CctvWebChannelTest`、`CctvWebPrototypeGuardTest`、`Cctv4kVodPoolTest`、`TvChannelRoutePolicyTest` | 是，切台回切是否无黑屏、频道页是否正常出画 |
| 跨引擎切换 | 纯 JVM 仅覆盖纯策略部分 | 是，尾帧交接、单活跃引擎、退出释放必须真机验 |

继续深入可看[架构与数据流]({{< relref "/docs/architecture" >}})、[UI 与双端路由]({{< relref "/docs/ui-routing" >}})、[设计决策与取舍]({{< relref "/docs/design" >}})与[测试策略]({{< relref "/docs/testing" >}})。
