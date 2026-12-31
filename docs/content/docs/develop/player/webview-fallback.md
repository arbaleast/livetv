---
title: 央视网页兜底与跨引擎切换
linkTitle: CCTV 网页与跨引擎
description: 央视频道原生优先、失败才降级的手机端 WebView 兜底通道——隔离容器如何通过资源拦截、内存 LRU 缓存、1-Slot 相邻台预热、2 秒回切保活与尾帧交接实现秒切体验，以及兜底内切台如何回流原生
weight: 50
params:
  doc_status: implemented
---

本篇按“问题 → 解法”展开，全貌如下：

```text
路由总原则：原生优先，WebView 兜底
  ├─ cctv1–17 / mgtv / iptv → 原生 Media3（首选，手机与电视）
  ├─ cctv4k 点播轮播 → 手机 WebView 兜底，电视端显示不支持
  ├─ 原生失败 → 降级到本容器
  └─ 兜底内切到原生可播频道 → 回流原生

裸网页的三个问题 → 对应解法
  ├─ 外围内容干扰 ──────→ 域名白名单 + 外围拦截 + 视口聚焦
  ├─ 切台加载慢 ────────→ 进程内 16 MB 脚本 LRU 缓存
  └─ 切台等待 / 连点错乱 → previousSlot 回切 + warmSlot 预热 + 代次防抖

跨引擎交接不干净 → 尾帧交接（截图垫场 → 彻底清场 → 首帧撤幕）
```

## 1. 隔离容器的定位与接管时机

CCTV 1–17 直播（`cctv:` 前缀）双端默认走原生 Media3 播放，由 `data/cctv/` 在本地复现鉴权、拿到流地址并解密（机制见 [CCTV 直播鉴权机制与原生直连]({{< relref "/docs/develop/data/cctv-auth" >}})与 [CCTV 直播流本地解密方案]({{< relref "/docs/develop/player/stream-decrypt" >}})）；原生解析或起播持续失败时由本容器接管，待下次切台或重试仍会再次优先尝试原生。4K 点播轮播（`cctv:cctv4k`）因原生 wasm 解密 trap 未闭合，手机端直接由隔离 WebView 容器播放，电视端显示不支持；原生解析器与洗牌袋代码保留但不进入生产路由，见 [CCTV-4K 原生 Media3 适配]({{< relref "/docs/develop/player/cctv4k-native-media3" >}})。

> [!IMPORTANT]+ 原生优先原则
> 凡是 `cctv1`–`cctv17` 直播，无论从首页点选、原生播放器切台，还是在兜底网页的选台抽屉里切换，都优先进入原生 Media3；只有原生解析或起播失败后才降级到本容器。`cctv4k` 点播轮播不走原生，手机端直接由本容器播放，下一次切台仍会给其他原生可播频道重新尝试原生的机会。

电视端不带此容器，直播与 4K 点播始终走原生播放。因此这是**手机与平板端专用**的一条失效补充通道。

## 2. 裸 WebView 的三个痛点

容器虽然只是兜底，但如果拿一个裸 `WebView` 直接打开官网页面，会立刻暴露三个体验问题，后续所有机制都围绕它们展开：

| 问题 | 用户看到的现象 |
|---|---|
| 页面外围内容干扰 | 满屏导航栏、推荐位、页脚，视频画面反而挤在中间 |
| 每次切台重新加载 | 核心脚本体积大，切台要等数秒白屏 |
| 引擎间交接不干净 | 切回原生频道时黑屏闪烁，极端情况旧网页与 ExoPlayer 同时出声（双音轨） |

`webplayer/` 是带独立播放引擎的功能包：`CctvWebPlayerActivity` 承担 Activity 宿主与资源生命周期，画中画准入、参数刷新与进出小窗编排由 `ui/mobile/` 下的 `CctvWebPipController` 承担，`CctvWebEngine` 管理 WebView 加载、内存 LRU 缓存与预热保活，`CctvWebSwitchPolicy` 等承担切台策略，`CrossEngineSwitchCoordinator` 与 `ui/mobile/`、`ui/shared/` 协作完成原生 Media3 与 WebView 的跨引擎交接。

## 3. 消除页面干扰：先隔离，再聚焦

针对“网页自带一堆与播放无关的内容和跳转”，解法分三步，逐步把页面收敛成纯净视频视口：

- **限制外跳**（`CctvWebNavigationPolicy`）：只允许加载央视官方直播与点播白名单域名，拦截一切跳往外部推广页或非播放子站的导航请求。
- **裁掉外围负担**（`CctvWebResourceBlocker`）：精确拦截页面外围统计埋点、P2P 探测与无关装饰资源，只放行播放器核心脚本与流媒体分片。
- **铺满画面**（`CctvWebViewportFocusScript`）：页面加载后分两阶段注入轻量脚本，隐藏顶栏、推荐列表与页脚，把视频容器全屏居中放大；再由 `CctvWebGestureController` 接管手机端的亮度、音量与浮层显隐手势。

## 4. 4K 轮播选集：洗牌袋与跨轮避重

`cctv4k` 是常驻本容器的点播轮播频道（VDN 鉴权与本地解密都不支持，见前文接管时机）。`Cctv4kVodPool` 从随包 `assets/cctv_4k_vod_pool.json` 读取官方超高清点播列表，解析时仅放行官方域名并按 URL 去重。选集用**洗牌袋（Shuffle Bag）**推进：一个周期内每个节目只出现一次，周期用尽才重填；跨轮边界随机换槽，避免上一期固定排在新轮第 2 位。

状态由两个不可变值承载：`VodShuffleState(remainingUrls, lastUrl)` 保存当前周期尚未抽取的 URL 顺序与最近一次抽取的 URL；`Cctv4kVodPool.pickNextWithBag(items, state, avoidLast, random)` 接收旧快照、返回 `VodPickResult(item, state)`（选中条目 + 新快照），不修改入参。`Cctv4kVodPool.pickNext` 保留为无状态便捷入口。进程级持有者与并发约束见[架构图]({{< relref "/docs/develop/architecture" >}})。

一次抽取按下列顺序推进：

```mermaid
flowchart TD
    A["入口携带 avoidLast"] --> B["remainingUrls 与当前有效池求交集<br/>按池顺序剔除失效或变更条目"]
    B --> C{"袋内是否为空"}
    C -->|是| D["用当前有效池重填并均匀洗牌<br/>Random 由外部注入"]
    D --> E{"池大于 1 且 avoidLast<br/>且新袋首条等于 lastUrl"}
    E -->|是| F["Random 在 1 至 size-1 取下标与 0 交换"]
    E -->|否| G["保持新袋顺序"]
    F --> H["取袋首 URL 并移出袋"]
    G --> H
    C -->|否| H
    H --> I["生成新快照 remainingUrls 与 lastUrl<br/>返回选中 URL"]
```

关键规则：

1. **先求交集再抽取**：每次入口把 `remainingUrls` 与当前有效池 URL 求交，按池顺序剔除已失效或变更的条目，池变化后旧袋中不在新池的 URL 永不返回。
2. **袋空才重填**：仅当交集为空时用当前有效池重填并均匀洗牌，`Random` 由外部注入，测试可注入固定种子复现。
3. **跨轮首尾避重**：重填后若池条数大于 1、`avoidLast = true` 且新袋首条等于 `lastUrl`，用注入的 `Random` 在 `[1, size-1]` 随机选下标与 `0` 交换；不固定与下标 `1` 交换，避免上一期固定排在新轮第 2 位形成近距离回弹。`swapHeadIfLast` 实现这条规则。
4. **取首并推进**：取袋首 URL、从 `remainingUrls` 移出，写为新快照 `lastUrl`，返回选中 URL；正常延续时袋内已不含 `lastUrl`，逐条避重只依赖重填时的交换。
5. **避重开关只作用于跨轮**：`avoidLast = false` 时跳过交换，仍照常消耗袋子、推进快照，映射现有 `avoidUrl = null` 时从全池随机的语义。

选集的唯一调用点是 `CctvWebEngine.resolveTargetUrl`（内部经 `pickNextVodWithBag` 调 `pickNextWithBag`），其入口与生命周期契约如下。`avoidLast` 由 `avoidCurrentVod` 映射而来：

| 入口 | `avoidCurrentVod` → `avoidLast` | 行为 | 袋子状态 |
|---|---|---|---|
| 页面首次创建 `onCreate` | `true` → `true` | 求交集后抽袋，跨轮避 `lastUrl` | 首轮重填；进程已有袋则延续 |
| 同页切台 `onNewIntent` | `true` → `true` | 同上 | 延续同轮袋 |
| 抽屉选题 `handleChannelPicked` | `true` → `true` | 同上 | 延续同轮袋 |
| 播完续播 `retryCurrentChannel`（`pollVodEndedState` 在 `STATE_ENDED` 触发） | `true` → `true` | 同上 | 延续同轮袋，袋空则换轮 |
| 退后台回前台 `onHostStart` | `false` → `false` | 照常抽袋并推进快照，但不避 `lastUrl`；重新 `reloadChannel` | 延续同轮袋，可能抽到刚看的那期 |
| 切到非 4K 频道 | 不调用选集 | 清空实例字段 `currentVodUrl`/`currentVodTitle` | 不清进程级袋子，切回 4K 延续 |
| 预热槽提升 `promoteWarmSlot` | 不调用选集 | 清空实例字段 `currentVodUrl`/`currentVodTitle` | 不清进程级袋子 |

`onHostStart` 之前 `CctvWebEngine.suspendWebViewInBackground` 会挂起页面（`loadUrl(ABOUT_BLANK)`、`switchGeneration.nextGeneration()`、`setRendererPriorityPolicy(WAIVED, true)`），但不清 `currentVodUrl` 与快照；回前台用新解析出的 URL `reloadChannel`，不复用当前期、也不避 `lastUrl`。

边界约定：

| 场景 | 约定 |
|---|---|
| 空池 | 返回 `null`，快照不变，调用方按现有失败路径处理 |
| 单条池 | 返回唯一 URL，`size = 1` 不触发避重交换 |
| 2 条池 | 严格交替 A→B→A→B，重填交换下标区间为 `[1, 1]` |
| 池内容变更（新增 / 下架 / URL 改写） | 交集剔除失效条目；全部失效视为袋空并重填 |
| 重复 URL | 按 `url` 去重，沿用 `parse` 的官方域名白名单，不改 JSON 结构、不解析标题 |
| `avoidLast = false` | 跳过跨轮交换，照常抽袋推进快照，允许抽到 `lastUrl`，不复用当前期 |
| 无有效 `Random` | 由调用方注入，逻辑本身不创建随机源 |

选集纯函数位于 `webplayer` 包、零 `android.*` 依赖，由源码守卫与纯 JVM 单测共同保证纯度；单测用例与真机回归口径见[测试分层与真机回归]({{< relref "/docs/develop/testing" >}})。

## 5. 消除加载等待：进程内缓存核心脚本

针对“每次打开或切换都要重新下载体积较大的播放器核心 `.js` 与 `.wasm`”，解法是把这些资源留在内存里复用。

`CctvWebStaticResourceCache` 在**进程内存**用 `LinkedHashMap` 按最近访问排序开辟高速缓存，总上限 **16 MB**、单文件上限 **4 MB**、有效期 **15 分钟**。它靠两条路径减少等待：

- **提前备货**：空闲预热（`CctvWebWarmup` + `prefetchAsync`）在后台线程池提前建立官方域名连接，把核心脚本拉进内存。
- **命中即返、未命中不堵**：拦截回调命中缓存时直接从内存字节数组返回；未命中时不阻塞拦截线程，交回 Chromium 原生 HTTP/2 网络栈并行下载。

## 6. 消除切台等待与连点错乱：一前一后双槽位

针对“切台等待”以及“快速连点多个频道时旧频道迟到的异步回调盖到新频道上”，`CctvWebEngine` 用一个统一策略化解：**最多同时保留“当前台 + 1 个后台槽位”**，既消除等待又不撑爆内存。

一前一后两个槽位各管一种场景：

- **回切靠上一台**（`previousSlot`）：从 CCTV-1 切到 CCTV-5 时，旧的 CCTV-1 `WebView` 不立刻销毁，而是静音、移出可见层，在 `previousSlot` 里保留 **2 秒**（`PREVIOUS_SLOT_TTL_MS`）。若发现切错并在 2 秒内切回，引擎直接把现成的槽位提回前台解除静音，瞬时回切；满 2 秒未回切则销毁回收内存。
- **预热靠下一台**（`warmSlot`）：待 `previousSlot` 释放、当前台稳定播放 **1.8 秒**后，引擎按 `CctvWebWarmPoolPolicy` 选出最可能切去的下一个频道，在 `warmSlot` 中提前加载网页并屏蔽媒体出声。真正点到时 `promoteWarmSlot` 直接把它切为前台主视图，并由 **1.5 秒**看门狗兜底起播。

[代次防抖]({{< relref "/docs/appendix/glossary#term-generation" >}})（`CctvWebSwitchGeneration`）负责管住连点错乱：每次切台递增全局 `generation`，旧频道迟到的异步回调发现自己的代次已过期就自动丢弃，不会把旧台的加载遮罩或错误状态盖到新台上。

- **渲染进程死亡与 PiP 守卫**：`CctvWebEngine.onRenderProcessGone` 先判定崩溃 WebView 属于主槽、`warmSlot` 还是 `previousSlot`；只有主 WebView 崩溃才递增 `switchGeneration` 并清理全局 Cookie/WebStorage，预热槽或旧槽崩溃只回收自身槽位，不影响主画面 Cookie。主 WebView 崩溃后的 `pollState`、`onPageCommitVisible` 与 `onPageFinished` 均以 `loadFailed` 早退，避免迟到页面回调覆盖失败态；`onHostStop` 的后台休眠调度和 `suspendWebViewInBackground` 执行均要求 `!host.isHostInPipMode()`，PiP 小窗不因 `onStop` 在 5 秒后切换到 `about:blank`。

一前一后两个槽位的并发交接时序如下：

```mermaid
sequenceDiagram
    participant U as 用户
    participant E as CctvWebEngine
    participant P as previousSlot
    participant W as warmSlot

    U->>E: 切到 CCTV-5
    E->>P: 旧 CCTV-1 静音并移出可见层
    Note over E,P: previousSlot 限时保留，支持瞬时回切
    E->>E: 当前台稳定后选出下一台
    E->>W: 预热最可能切去的频道并屏蔽出声
    Note over E,W: warmSlot 提前加载，看门狗兜底起播
    U->>E: 限时内切回 CCTV-1
    E->>P: 提回前台、解除静音瞬时回切
    U->>E: 点到已预热频道
    E->>W: promoteWarmSlot 切为前台主视图
    Note over E: 每次切台递增 generation，迟到回调代次过期即丢弃
```

> [!NOTE]+ 两种预热的术语
> 相邻台预热与 2 秒回切保活的术语定义见[预热]({{< relref "/docs/appendix/glossary#term-warmup" >}})与[回切保活]({{< relref "/docs/appendix/glossary#term-keep-alive" >}})。

## 7. 消除跨引擎黑屏与双音轨：尾帧交接

跨引擎切换发生在央视兜底网页选台抽屉点选原生可播频道（`cctv1`–`cctv17`、MGTV、IPTV）时：应用要从 `CctvWebPlayerActivity` 切回 `MobileNativePlayerActivity`（反向则由原生降级进兜底）。无论哪个方向，直接 `finish()` 旧页再开新页都会黑屏闪一下，极端情况旧 WebView 还没销毁完就和刚起播的 ExoPlayer 同时出声。

交接由 `CctvWebSwitchPolicy`、`CrossEngineSwitchCoordinator` 与 `ui/shared/PlayerTransitionHelper` 三方接力，核心思路是**先用一张旧画面的截图垫场，再彻底清场，最后新画面就绪才撤幕**：

```mermaid
flowchart TD
    Pick["在 CCTV 抽屉点选原生可播频道"] --> Decide["CctvWebSwitchPolicy.decide<br/>返回 SwitchToNativePlayer"]
    Decide -->|cctv1–17 直播| Back["从兜底回流原生（原生优先）"]
    Decide -->|MGTV / IPTV| Cross["跨源切回原生"]
    Back --> Coord
    Cross --> Coord
    Coord["CrossEngineSwitchCoordinator.start"] --> S1["1. 递增代次、收浮层与预热槽，等 2 个 Vsync"]
    S1 --> S2["2. PixelCopy.request 抓最后一帧并校验非纯黑"]
    S2 --> S3["3. PlayerTransitionHelper 暂存尾帧 Bitmap 到进程内存"]
    S3 --> S4["4. 彻底销毁当前与后台全部 WebView"]
    S4 --> S5["5. 屏蔽转场动画、透传方向，拉起原生并 finish 自身"]
    S5 --> Consume["原生页 consumeCrossEngineLastFrame<br/>尾帧铺遮罩底层，首帧出画后撤幕并回收"]
```

`CctvWebSwitchPolicy.decide()` 的回流判定按目标频道分三类：

| 抽屉里点选的目标 | 动作 | 说明 |
|---|---|---|
| `cctv1`–`cctv17` 直播 | `SwitchToNativePlayer` | 从兜底回流原生，兑现原生优先 |
| MGTV / 普通 IPTV | `SwitchToNativePlayer` | 跨源切回原生 |
| `cctv4k` | `ReloadInPlace` | 手机端入口直接走兜底容器，容器内切换按节目池重载；电视端显示不支持 |
| 8K 或不支持的 CCTV | `UnsupportedToast` | 提示暂不支持 |

反向从原生切往兜底网页时，`PlayerTransitionAndPipPolicy.evaluateMgtvToCctvSwitch` 确认目标确需兜底，才停 ExoPlayer 并跳转；点原生可播条目则留在原生，不会白停当前播放。同时 `PlayerTransitionHelper` 维护全局唯一活跃播放页弱引用，新引擎启动前强制关闭小窗中的另一引擎实例，从根源杜绝双音轨。

注意 `cctv1`–`cctv17` 默认走原生，只有原生失败降级才进兜底网页；一旦进入兜底，在抽屉里选任意 `cctv1`–`cctv17` 都会通过上表第一条回流原生，不会把该频道长期留在 WebView。

## 8. 验证与真机回归

改动 `webplayer/` 下的路由、缓存、预热策略或资源拦截规则后，运行对应的 13 个纯 JVM 单测类：

```bash
./gradlew testDebugUnitTest --tests "com.livetv.android.webplayer.*" --console=plain --no-daemon
```

> [!WARNING] 网页销毁与尾帧交接必须真机实测
> 凡触及 `CctvWebEngine` 槽位生命周期或 `CrossEngineSwitchCoordinator` 抓帧时序的修改，都必须在手机真机上连续执行“CCTV 内连切 → 2 秒内回切 → 切到 MGTV → 切回 CCTV → 按小窗后再从首页点另一引擎频道”，确认无黑屏闪烁、无双音轨叠音、退出后无残留 WebView 音频。

理清这条兜底链路后，可继续看[双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}})，了解电视遥控器与手机触控如何在界面层分流与共享宿主。
