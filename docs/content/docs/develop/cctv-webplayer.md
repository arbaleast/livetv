---
title: CCTV 网页播放与跨引擎切换
linkTitle: CCTV 网页与跨引擎
description: 手机端隔离 WebView 容器如何通过资源拦截、内存 LRU 缓存、1-Slot 相邻台预热、2 秒回切保活与尾帧交接实现秒切体验
weight: 50
---

在手机与平板端，央视频道（`cctv:` 前缀，涵盖 CCTV 1–17 直播及 CCTV-4K 轮播池）的 `streamUrl` 恒为空字符串——它的视频流由官方网页内的 JavaScript 与 WebAssembly（WASM）动态鉴权驱动，无法直接把一条静态链接塞给 Media3。

如果只是简单拿一个裸 `WebView` 打开官网页面，用户会看到满屏外围导航栏、每次切台长达数秒的白屏加载，以及切到 MGTV 原生频道时的黑屏闪烁甚至双音轨叠音。`webplayer/` 包正是为了把这套网页容器打磨到接近原生播放器的手感。

## 四层加速与隔离机制

```text
点选 cctv: 频道（仅手机与平板端）
  └→ CctvWebPlayerActivity 驱动 CctvWebEngine
       ├─ 1. 隔离与聚焦：CctvWebNavigationPolicy 限制域名 + CctvWebResourceBlocker 屏蔽外围埋点/非播放资源
       │                 + CctvWebViewportFocusScript 两阶段把视频画面铺满纯净视口
       ├─ 2. 核心脚本缓存：CctvWebStaticResourceCache 在进程内存中 LRU 缓存官方核心 .js / .wasm / .css（上限 16 MB）
       ├─ 3. 相邻台预热：当前台稳定播放 1.8 秒后，后台静音加载 1 个相邻高频频道（warmSlot）
       └─ 4. 上一台保活：切走后的旧 WebView 静音隐藏保留 2 秒（previousSlot），按错了立刻回切零等待
```

### 1. 导航白名单、外围拦截与纯净视口

- **严格限制跳转范围（`CctvWebNavigationPolicy`）**：只允许加载央视官方直播与点播白名单域名，拦截一切跳往外部推广页或非播放子站的导航请求。
- **黑名单裁剪外围负担（`CctvWebResourceBlocker`）**：精确拦截页面外围统计埋点、P2P 探测与无关装饰资源，只放行播放器核心脚本与流媒体分片。
- **视口聚焦（`CctvWebViewportFocusScript`）**：页面加载后分两阶段注入轻量脚本，隐藏网页周边的顶栏、推荐列表与页脚，把视频容器全屏居中放大，配合 `CctvWebGestureController` 接管手机端的亮度、音量与浮层显隐手势。
- **4K 轮播专辑池（`Cctv4kVodPool`）**：针对 `CCTV-4K` 频道，从随包 `assets/cctv_4k_vod_pool.json` 中读取官方超高清点播列表（校验仅放行官方域名），播完或切入时自动轮换并避开刚播过的同一期节目。

### 2. 进程内静态资源 LRU 缓存（`CctvWebStaticResourceCache`）

每次打开或切换央视频道都要加载体积较大的播放器核心 `.js` 与 `.wasm` 解码脚本。`CctvWebStaticResourceCache` 在**进程内存**（`LinkedHashMap`，按最近访问排序）中开辟了一块 **16 MB 总上限、单文件上限 4 MB、有效期 15 分钟** 的高速缓存：

- 空闲预热（`CctvWebWarmup` + `prefetchAsync`）在后台线程池提前建立官方域名连接并把核心脚本拉进内存；
- 当 `WebView` 的拦截回调命中已缓存资源时直接从内存字节数组返回，未命中时**不阻塞拦截线程**，直接交回 Chromium 原生 HTTP/2 网络栈并行下载。

### 3. [1-Slot 预热]({{< relref "/docs/glossary#term-warmup" >}}) 与 [2 秒回切保活]({{< relref "/docs/glossary#term-keep-alive" >}})

为了在不撑爆手机内存的前提下消除切台等待，`CctvWebEngine` 严格控制最多同时存在「当前台 + 1 个后台槽位」：

- **上一台 2 秒热保活（`previousSlot`）**：当你从 CCTV-1 切到 CCTV-5 时，旧的 CCTV-1 `WebView` 不会立刻销毁，而是被静音、移出可见层并放入 `previousSlot` 保留 **2 秒**（`PREVIOUS_SLOT_TTL_MS`）。如果你发现切错了、2 秒内立刻切回 CCTV-1，引擎直接把现成的 `previousSlot` 提回前台解除静音，实现瞬时回切；满 2 秒未回切则彻底销毁回收内存。
- **相邻台静音预热（`warmSlot`）**：待 `previousSlot` 释放且当前台稳定播放 **1.8 秒**后，引擎按 `CctvWebWarmPoolPolicy` 选出你最可能切去的下一个央视频道，在后台 `warmSlot` 中提前加载网页并屏蔽其媒体出声。等你真点到这个台时，`promoteWarmSlot` 直接把它切换为前台主视图，并由 **1.5 秒**看门狗兜底起播状态。
- **[代次防抖]({{< relref "/docs/glossary#term-generation" >}})（`CctvWebSwitchGeneration`）**：用户快速连点多个频道时，每次切台都会递增全局 `generation` 序号；旧频道迟到的异步脚本回调发现自己的代次已过期，会自动丢弃结果，绝不会把旧台的加载遮罩或错误状态盖到新台上。

## 跨播放引擎无缝切换（WebView ↔ Media3 原生）

当用户在央视播放页打开侧边选台抽屉，直接点选了一个 MGTV 频道时，应用必须从 `CctvWebPlayerActivity` 切到 `MobileNativePlayerActivity`（反之亦然）。如果直接 `finish()` 旧页再开新页，屏幕会黑屏闪一下，极端情况下旧 WebView 还没销毁完就会和刚起播的 ExoPlayer **同时出声（双音轨）**。

整个跨引擎交接由 `CctvWebSwitchPolicy`、`CrossEngineSwitchCoordinator` 与 `ui/shared/PlayerTransitionHelper` 三方接力完成：

```text
在 CCTV 抽屉点选 MGTV 频道
  └→ CctvWebSwitchPolicy.decide() ──→ 返回 SwitchToNativePlayer(targetChannel)
  └→ CrossEngineSwitchCoordinator.start()
       ├─ 1. 递增代次、收起浮层与预热槽，等待 2 个 Vsync 渲染节拍确保画面干净
       ├─ 2. 调用系统 PixelCopy.request 抓取当前窗口最后一帧画面，并做非纯黑像素校验
       ├─ 3. PlayerTransitionHelper.stashCrossEngineLastFrame() 将尾帧 Bitmap 暂存到进程内存
       ├─ 4. 彻底销毁当前与后台全部 WebView（engine.destroyWebView → view.destroy）
       └─ 5. 屏蔽系统转场动画、透传当前横竖屏方向，拉起 MobileNativePlayerActivity 并 finish 自身
  └→ MobileNativePlayerActivity 启动
       └─ consumeCrossEngineLastFrame() 取出尾帧铺在加载遮罩底层，直到 ExoPlayer 首帧出画后撤幕并回收 Bitmap
```

反向从 MGTV 原生播放页切往央视频道时，`PlayerTransitionAndPipPolicy.evaluateMgtvToCctvSwitch` 会先做前置校验：确认目标属于受支持的 18 路央视频道后才停掉 ExoPlayer 并跳转；若点到不受支持的条目则直接提示，不会白停当前播放。同时 `PlayerTransitionHelper` 维护全局唯一活跃播放页弱引用，新引擎启动前强制关闭悬浮小窗中的另一引擎实例，从根源杜绝双音轨。

## 改代码前须知与必跑测试

改动 `webplayer/` 下的路由、缓存、预热策略或资源拦截规则后，运行对应的 13 个纯 JVM 单测类：

```bash
./gradlew testDebugUnitTest --tests "com.livetv.android.webplayer.*" --console=plain --no-daemon
```

> [!WARNING] 网页销毁与尾帧交接必须真机实测
> 任何触及 `CctvWebEngine` 槽位生命周期或 `CrossEngineSwitchCoordinator` 抓帧时序的修改，都必须在手机真机上连续执行「CCTV 内连切 → 2 秒内回切 → 切到 MGTV → 切回 CCTV → 按小窗后再从首页点另一引擎频道」，确认无黑屏闪烁、无双音轨叠音、退出后无残留 WebView 音频。

下一篇我们来看电视遥控器与手机触控是如何在界面层分流与共享宿主的——[双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui-routing" >}})。
