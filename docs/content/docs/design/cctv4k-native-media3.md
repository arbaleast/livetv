---
title: CCTV-4K 迁原生 Media3 播放设计
linkTitle: 4K 迁原生设计
description: 把 cctv4k 点播轮播从 WebView 迁到原生 Media3/ExoPlayer 并解锁 TV 端的设计提案，锁定分层守卫、纯 HTTP 解析、点播续播、前后台、双端路由与测试边界
weight: 26
---

> [!NOTE] 状态：本设计已编码落地（提交 `04e3c75`），4K 点播轮播现走原生 Media3
> Go/No-Go 拍板为 Go：接受无登录态纯 HTTP 最高 1080P，用 `hls_h5e_url`（优先）与 `hls_enc_url`（次之）双 CDN 自适应通道；`hls_url` 因 Media3 默认相对路径拼接会触发 CDN 重写 404，不作兜底；双通道均不可用时按单期失败推进洗牌袋，不追真 4K 签名逆向。落地后真机发现 type24 私有加密导致花屏，补解密的后续设计见[CCTV-4K 点播流本地解密设计]({{< relref "/docs/design/cctv4k-vod-decrypt" >}})。本页保留原生化落地时的设计事实，现行解密现状以该后续设计与现行解密页为准。

本页给出把 `cctv4k` 从常驻 WebView 迁到原生 Media3/ExoPlayer 的可执行设计，并同步解锁 Android TV 端播放。改动只碰播放与路由链路，维持单 `app` 模块、无新重型依赖、无频道或播放 URL 硬编码的架构红线。现状事实见[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})与[代码地图与分层架构]({{< relref "/docs/develop/architecture" >}})。

## 补验：HLS 通道原始 URL 与 Media3 路径解析

Go 拍板前对样本 #1《味道》保山篇（`guid = 7b0cbb881b6640f1b2c0d7fa8b4e6215`）做过只读补验，结论如下，探针产物仅存 `/tmp`，未改仓库。

**三条通道原始 URL（原文，均为 `https://`，此处仅作证据留存，取流只用后两条）**

```text
hls_url      = https://newcntv.qcloudcdn.com/asp/hls/main/0303000a/3/default/7b0cbb881b6640f1b2c0d7fa8b4e6215/main.m3u8?maxbr=2048
hls_enc_url  = https://dhls.cntv.lxdns.com/asp/enc/hls/main/0303000a/3/default/7b0cbb881b6640f1b2c0d7fa8b4e6215/main.m3u8?contentid=18120319242338
hls_h5e_url  = https://dh5ws01.v.cntv.cn/asp/h5e/hls/main/0303000a/3/default/7b0cbb881b6640f1b2c0d7fa8b4e6215/main.m3u8?contentid=15120519184043
```

`HEAD` 不跟随检查：`enc` 与 `h5e` 均 `HTTP/1.1 200 OK`、`REDIRECTS=0`、`FINAL=200`，无 3xx 跳转。三条均为 `https://`，不触发 Android cleartext 限制，`HeaderHostPolicy` 对 https 放行。

**master `.m3u8` 原文**

`hls_enc_url` master（`hls_h5e_url` 仅路径前缀由 `enc` 换成 `h5e`，档位结构相同）：

```text
#EXTM3U
#EXT-X-STREAM-INF:PROGRAM-ID=1, BANDWIDTH=2048000, RESOLUTION=1280x720
/asp/enc/hls/2000/0303000a/3/default/7b0cbb881b6640f1b2c0d7fa8b4e6215/2000.m3u8
#EXT-X-STREAM-INF:PROGRAM-ID=1, BANDWIDTH=4096000, RESOLUTION=1920x1080
/asp/enc/hls/4000/0303000a/3/default/7b0cbb881b6640f1b2c0d7fa8b4e6215/4000.m3u8
```

子播放列表路径是**根相对路径**（以 `/` 开头），Media3 默认以 master 的 scheme+host 解析：`https://dhls.cntv.lxdns.com` + `/asp/enc/hls/2000/.../2000.m3u8`。实测该解析结果（不带 `contentid`）直接 `HTTP=200 size=4553`，首行 `#EXTM3U`；带 `contentid` 同样 200。分片 `0.ts` 按 media playlist 目录相对解析（`https://dhls.cntv.lxdns.com/asp/enc/hls/2000/.../0.ts`）`HTTP=200 size=1021592`，同步字节 `47 40 11 10`。

**CDN 路径重写坑与通道取舍**：`hls_url`（`newcntv.qcloudcdn.com`）的 `/asp/hls/2000/...` 相对路径在 Media3 默认拼接下被 CDN 重写成 `asp/hls/450/.../450.m3u8`，返回 OSS `NoSuchKey` 404；改绝对路径拼接的假兜底既不可靠也无必要，因此 `hls_url` 不纳入取流通道，仅作证据留存。`enc` / `h5e` 通道无此问题，两者均提供 720P（2048000）与 1080P（4096000）自适应 master，根相对路径解析实测 200。设计固定：`hls_h5e_url` 优先、`hls_enc_url` 次之，二者任一可用即取其 master；二者均缺失、非 `https://` 或拉取无效，直接按单期失败计次并推进洗牌袋跳过下一期。

档位结论：`maxbr` 从空到 `99999` 始终只有单 720P 档；`enc` / `h5e` master 给出 720P（2048000）与 1080P（4096000）两档，无 3840×2160。PMT 与 SPS 实证为 H.264/AVC High + AAC（`is_protected=0`、无 `#EXT-X-KEY`），无 HEVC/AVS2/AVS3 私有编码、无 HDR 标记。`contentid` 为固定内容 ID 而非时效 token，分片名 `0.ts`–`174.ts` 无 token，尾部分片在约 29 分钟处无 Cookie 仍 200，长播无中途掉权风险。

## 模块与包归属

洗牌袋纯逻辑与共享池资产加载分别落在 `domain/stream/` 与 `data/cctv/`，官方域白名单校验抽为 `domain` 纯 Kotlin 规则，`player/` 零新增文件。原生解析器与 WebView 兜底对池数据的访问统一经 `domain/stream/Cctv4kVodPoolProvider` 读接口，`data/cctv` 实现该接口并在 `LiveTvApplication` 装配后注入两侧。依赖方向严格单向：`player`、`data`、`webplayer` 都可依赖 `domain`，`domain` 不依赖任何上层；`data/cctv` 与 `webplayer` 平行、互不依赖，`player` / `data` / `webplayer` 三者之间零反向依赖。

```mermaid
flowchart TD
    A["domain/stream:VodShuffleBag Cctv4kVodItem VodShuffleState VodPickResult pickNextWithBag swapHeadIfLast 纯Kotlin"]
    B["domain/stream:VodShuffleCoordinator 进程级 AtomicReference VodShuffleState CAS"]
    W["domain/stream:CctvVodUrlPolicy 官方tv.cctv.com域白名单纯Kotlin校验"]
    Q["domain/stream:Cctv4kVodPoolProvider loadPool 纯Kotlin读接口"]
    C["data/cctv:Cctv4kVodPoolLoader 实现Q 资产org.json加载 经W白名单校验"]
    D["data/cctv:CctvVod4kResolver 注入Q取池 guid抽取 VDN换流 产ResolvedStream"]
    P["domain/stream:VodAutoAdvancePolicy 续播判定与连续短结束保护纯Kotlin"]
    E["player:PlayerManager 调domain续播策略 暴露当期vodPageUrl 不新增文件"]
    F["ui:MobileMainActivity MobileNativePlayerActivity 手机路由"]
    G["ui:TvChannelRoutePolicy TV路由"]
    H["webplayer:CctvWebPlayerActivity 手机原生失败兜底 注入Q取池"]

    C --> W
    C --> A
    C --> Q
    Q --> D
    Q --> H
    D --> A
    D --> B
    E --> P
    F --> E
    G --> E
    F -.->|失败兜底| H
    H --> B
```

| 归属 | 内容 | 依赖约束 |
|---|---|---|
| `domain/stream/` | 新增 `VodShuffleBag.kt`（`Cctv4kVodItem`、`VodShuffleState`、`VodPickResult`、`pickNextWithBag`、`swapHeadIfLast`）、`VodShuffleCoordinator.kt`（进程级 `AtomicReference<VodShuffleState>` + CAS）、`CctvVodUrlPolicy.kt`（官方 `tv.cctv.com` 域白名单纯 Kotlin 校验）、`Cctv4kVodPoolProvider.kt`（纯 Kotlin 读接口 `fun loadPool(): List<Cctv4kVodItem>`）、`VodAutoAdvancePolicy.kt`（续播判定与连续短结束计数/清零状态机） | 零 `android.*`、零 `org.json`、零 `androidx.media3.*`；只用 Kotlin 标准库与 `java.util.concurrent.atomic` |
| `data/cctv/` | 新增 `Cctv4kVodPoolLoader`（实现 `Cctv4kVodPoolProvider`，`org.json` 读取 `assets/cctv_4k_vod_pool.json`，经 `CctvVodUrlPolicy` 校验）、`CctvVod4kResolver`（纯 HTTP 点播解析，依赖注入的 `Cctv4kVodPoolProvider` 取池，产出带点播标记的 `ResolvedStream`） | 网络栈复用 JDK `HttpURLConnection`；不依赖 `webplayer`；白名单只经 `domain` 的 `CctvVodUrlPolicy`，不 import `CctvWebNavigationPolicy` |
| `webplayer/` | `CctvWebPlayerActivity` 作为手机原生失败兜底保留；原 `Cctv4kVodPool` 若兼容保留，仅作薄委托并随本次落地迁出本包。取池改由 `LiveTvApplication` 注入的 `Cctv4kVodPoolProvider` 提供 | 不 import `data/cctv` 类型、不再持有 `org.json` 加载、白名单规则与进程级 `AtomicReference` 私有副本；`cctv_4k_vod_pool.json` 结构原样；与 `data/cctv` 平行、零反向依赖 |
| `player/` | 只改 `PlayerManager.kt`：识别点播续播标记、`STATE_ENDED` 分支、调用 `domain/stream/VodAutoAdvancePolicy` 做短结束保护，并向 `NativePlayerHostActivity` 暴露当前活跃会话的 `vodPageUrl`；续播判定与计数状态机本身放 `domain/stream/` | **严禁新增任何 `.kt`**，`PlayerLayerPurityTest` 的目录白名单被钉死为固定集合；`PlayerManager` 强绑 Media3，纯逻辑不落本层 |
| `ui/` | 改 `MobileMainActivity`、`MobileNativePlayerActivity`、`NativePlayerHostActivity`、`TvChannelRoutePolicy` 的路由判定 | 只改判定分支，不新增 Activity；`CctvWebPlayerActivity` 兜底路径保留不删 |
| `LiveTvApplication` | 构造 `Cctv4kVodPoolLoader` 为 `Cctv4kVodPoolProvider`，分别注入 `CctvVod4kResolver` 与 `CctvWebEngine`（`CctvWebPlayerActivity`） | 复用现有 `by lazy` 装配风格，不改启动期行为；两侧只拿到接口类型，互相无引用 |

进程级只有一个洗牌袋实例，由 `domain/stream/VodShuffleCoordinator` 持有；原生解析器与 WebView 兜底共用同一份池数据（经 `Cctv4kVodPoolProvider`）与同一个袋子，避免兜底撞回刚失败的节目。`player`、`data`、`webplayer` 对彼此的依赖为零，只依赖 `domain`，守卫测试新增此断言。`Cctv4kVodPool` 兼容壳的迁出在本期完成，不留双份池数据。

## 点播解析链路与 ResolvedStream 扩展

### 解析链路与失败跳过

链路：`domain/stream` 洗牌袋取页 → HTTP GET 点播页抽 `guid`（`guid = "32位hex"`）→ HTTP GET `vdn.apps.cntv.cn/api/getHttpVideoInfo.do?pid=<guid>` → 校验 `ack=yes`（不校验 `play_channel`）→ 优先选 `hls_h5e_url`，次之 `hls_enc_url`，二者均不可用时按单期失败推进袋 → 校验 URL 为 `https://` → 产出 `ResolvedStream`。若本次为后台恢复且上层传入 `reusePageUrl`，则直接用该页面 URL 解析，跳过洗牌袋取页与推进。

```mermaid
flowchart TD
    S["洗牌袋 pickNextWithBag 取下一期页面URL"]
    U["上层 reusePageUrl 非空 直接复用当期URL"]
    G["HTTP GET 点播页 正则抽 guid"]
    V["HTTP GET VDN getHttpVideoInfo.do 校验 ack yes"]
    P["通道选择 hls_h5e_url 优先 hls_enc_url 次之"]
    H["协议校验 强制 https 拒绝 http"]
    R["产 ResolvedStream 标记 autoAdvanceOnEnd true 记录 vodPageUrl"]
    E["任一步失败 推进洗牌袋取下一期"]
    L{"连续跳过计数 >= 上限 3"}
    F["本次解析失败 交上层错误重试UI"]

    U --> G
    S --> G
    G --> V
    V --> P
    P --> H
    H --> R
    G -.->|抽不到| E
    V -.->|非 ack yes| E
    P -.->|双通道均无效| E
    H -.->|非 https| E
    E --> L
    L -->|否| S
    L -->|是| F
```

单期失败自动跳过：页面抓取失败、正则抽不到 `guid`、VDN 返回非 `ack=yes`、`hls_h5e_url` 与 `hls_enc_url` 均缺失或拉取无效、通道非 `https://` 任一命中，都推进洗牌袋尝试下一条，不把单条失效放大成整路失败。`play_channel` 不在校验范围：样本出现 `CCTV-4K超高清` 与 `CCTV-4K` 两种写法且未全量验证，校验它只会引入多余 fail-closed 风险；18 条源链接已来自随包精选池，可信度由池保证。设置单次解析最大跳过上限 3 条（常量收敛到 `reference/parameters.md`），达到上限仍失败则返回解析失败，交上层错误/重试 UI，避免死循环刷接口。每次推进都走进程级 CAS，原生与 WebView 兜底看到同一序列；复用 `reusePageUrl` 的解析失败同样按此跳过链推进。

网络栈沿用现有 JDK `HttpURLConnection`（对齐 `MgtvHttpClient` / `CctvDnEndpoints` 的连接超时、读取超时、响应体大小上限、不跟随 3xx 的重定向安全边界），不引入 OkHttp 等第三方库，不注入 Cookie。补验已证 `enc` / `h5e` 通道与分片裸 GET（无 UA / Referer / Cookie）均 200，无需附加请求头。

### ResolvedStream 字段扩展

现有 `ResolvedStream`（`domain/stream/ResolvedStream.kt`）字段为 `url`、`headers`、`expiresAtMs`、`mimeType`、`allowedHeaderHosts`、`definitionLabel`、`requiresDecrypt`。本期新增两个带默认值的字段，零波及既有调用方：

| 字段 | 类型 | 默认值 | 含义 |
|---|---|---|---|
| `autoAdvanceOnEnd` | `Boolean` | `false` | 点播轮播标记。仅 `true` 时 `PlayerManager` 在 `Player.STATE_ENDED` 触发下一期解析；直播、MGTV、静态源保持 `false`，沿用原逻辑 |
| `vodPageUrl` | `String?` | `null` | 当期 `tv.cctv.com/.../VIDE*.shtml` 页面地址，与 `.m3u8` 播放 `url` 区分。由 `PlayerManager` 暴露给 `NativePlayerHostActivity.onStop` 保存，供后台恢复复用；非点播源保持 `null` |

点播解析产物字段取值：`url` 取 `hls_h5e_url` 或 `hls_enc_url` 的 master（`hls_url` 不参与）、`headers = emptyMap()`（裸 GET 可播）、`allowedHeaderHosts = emptySet()`、`mimeType = "application/x-mpegURL"`（HLS，补 `.m3u8` 后缀缺失场景）、`expiresAtMs = null`（`contentid` 固定、非时效 token）、`definitionLabel` 固定 `1080P`（`hls_h5e_url` / `hls_enc_url` 均为 1080P 自适应 master，无 720P 兜底档）、`requiresDecrypt = false`（H.264 无私有加密）、`autoAdvanceOnEnd = true`、`vodPageUrl` 为本期点播页地址。协议安全：通道 URL 必须 `https://`，`http://` 直接判无效并推进洗牌袋。

分集标题如需在状态或日志体现，只在 `definitionLabel` 之外加一个只读展示字段（如 `contentTitle`），默认空串、不参与解析与路由判定，遵守最小侵入并在验收项单独核对。

## 完整状态机与生命周期

点播轮播是一段独立于直播的播放状态机，`PlayerManager` 只在 `autoAdvanceOnEnd = true` 的会话上启用续播分支；其余会话状态机原样不动。

```mermaid
stateDiagram-v2
    [*] --> Resolving: 首次进台 手动刷新
    Resolving --> Playing: ResolvedStream 就绪起播
    Resolving --> Failed: 连续跳过达上限
    Playing --> Resolving: STATE_ENDED 且 autoAdvanceOnEnd
    Playing --> Retrying: 可恢复错误
    Playing --> Failed: 不可恢复错误
    Retrying --> Playing: 重试成功
    Retrying --> Failed: 重试耗尽
    Playing --> Released: 退后台 onStop
    Released --> Resuming: 回前台 onStart 同实例复用当期URL
    Released --> Resolving: 新实例进台 退出重进 切台回切
    Resuming --> Playing: 复用解析成功
    Resuming --> Resolving: 复用解析失败 推进袋
    Failed --> Resolving: 用户点重试
    Failed --> Fallback: 手机端不可恢复错误
    Fallback --> [*]
```

快速连续结束保护：畸形空流可能在毫秒级反复触发 `STATE_ENDED`，若每次都推进洗牌袋会刷爆接口。该保护的状态机抽为纯 Kotlin 的 `domain/stream/VodAutoAdvancePolicy`（`autoAdvanceOnEnd` 判定、连续短结束计数、达上限转降级、正常时长后清零），由 `PlayerManager` 在 `Player.STATE_ENDED` 回调里调用；这样 L1 纯 JVM 单测无须 mock Media3 即可完整覆盖。短结束时长以**进入 `Player.STATE_READY` 起算的有效播放时长**为基准，由调用方传入已播时长或注入可替换时钟，L1 单测用固定时钟推进、零 `sleep`。阈值（结束间隔判定阈值、保护上限）收敛到 `reference/parameters.md`。该保护只作用于 `autoAdvanceOnEnd = true` 的会话，直播 `STATE_ENDED` 仍走原有 `handlePlaybackError("Live stream ended unexpectedly")`。

| 场景 | 触发 | 动作 | 袋子策略 |
|---|---|---|---|
| 首次进台 | 选中 `cctv:cctv4k` | 原生解析并起播 | 取袋首，推进 CAS 快照 |
| 播完续播 | `Player.STATE_ENDED` 且 `autoAdvanceOnEnd = true` | 重新解析并播放下一期 | 推进洗牌袋下一期 |
| 连续短结束保护 | 短时长 `STATE_ENDED` 计数达上限 | 停止推进，转 `handlePlaybackError` / `applyRetryPolicy` | 不再推进 |
| 手动刷新 / 重试 | 用户主动刷新或点重试 | 重新解析 | 推进洗牌袋，避免撞回刚失败的节目；同时清零实例的 `resumePageUrlOnStart` |
| 解析连续跳过上限 | 单期失败累计 3 条 | 返回解析失败 | 已推进 3 次，交上层错误 UI |
| 退后台 | `NativePlayerHostActivity.onStop` | 保存当前会话 `vodPageUrl` 到实例字段，`playerManager.stop()` 释放 ExoPlayer | 不推进、不清袋 |
| 回前台（同实例） | `onStop` → `onStart` 且未被销毁 | 用保存的 `vodPageUrl` 作为 `reusePageUrl` 重新解析起播，消费后清零字段 | 复用当期，不取袋（详见「修正版方案 A」） |
| 手动切台 | 用户选其他频道 | 清空实例 `resumePageUrlOnStart`，切台后按新频道处理 | 目标为 4K 时取袋下一期，绝不复用上一台当期 |
| 退出重进 / 切台回切 | 新 Activity 实例 | 重新解析 | 推进袋取下一期，绝不复用 |
| 手机原生失败兜底 | 原生连续跳过上限失败或不可恢复播放错误 | 回落 `CctvWebPlayerActivity` | 共享同一 `domain` 袋，已推进过的期不再出现 |
| TV 失败 | 解析或播放彻底失败 | 走现有原生错误与重试 UI | 推进袋子，用户重试换一期 |

### 修正版方案 A：后台恢复仅复用当前实例当期

现网 WebView 的准确行为：`CctvWebEngine.onHostStop` 延迟 5 秒挂起（置 `suspendedInBackground` 并 `loadUrl(ABOUT_BLANK)`）；只有在这 5 秒内未挂起就回前台，才续播当前页。超过 5 秒挂起后回前台，`onHostStart` 走 `resolveTargetUrl(currentChannelId, avoidCurrentVod = false)` 并 `reloadChannel`，实际是推进洗牌袋换一期，并非复用 `lastUrl`。原生方案不照搬这个边界，而按下列已拍板口径实现。

已拍板「修正版方案 A」：复用只发生在**当前播放页实例从后台 `onStop` 恢复到 `onStart`** 这一条路径，目的是避免短息屏或切出去回消息导致刚看的那期一闪而过。首次进台、退出页面重进、切台再切回、播完 `STATE_ENDED`、手动刷新/重试，一律推进进程级洗牌袋换下一期。**绝不在 `onStart` 无条件读取进程级 `VodShuffleCoordinator.lastUrl`**——那样会让退出重进或切台回切卡死在同一期。进程袋的 `lastUrl` 只用于跨轮首尾避重，不作为 `onStart` 的取期依据。

完整透传链路（基于已核对的接口现状）：

- 现状：`NativePlayerHostActivity.onStart` 调 `playerManager.start(currentChannel)`，`onStop` 调 `playerManager.stop()`；`PlayerManager.stop` 释放 ExoPlayer 并清空 `currentChannel` / `activeSession`，回前台本就重建播放器并重新解析。因此复用只需影响「解析取哪一期」，不必保活播放器。
- **保存**：`NativePlayerHostActivity` 新增实例字段 `resumePageUrlOnStart: String?`。`onStop` 前经 `PlayerManager` 暴露的当前活跃会话 `vodPageUrl`（对齐现有 `currentUrl()` 的暴露方式）读取并保存当期页面 URL，再调 `playerManager.stop()`。
- **传参链**：`onStart` 把该字段作为 `reusePageUrl` 传入 `PlayerManager.start(channel, reusePageUrl: String? = null)`；`PlayerManager` 透传到 `RoutingStreamResolver` / `StreamResolver` 的 `resolveWithOptions(..., reusePageUrl = ...)`（在接口默认参数中新增，默认 `null` 不波及任何既有调用方）；`CctvVod4kResolver` 拿到非空 `reusePageUrl` 时直接以该 URL 解析，不调用 `pickNextWithBag`、不推进袋。
- **消费与清理点**：`onStart` 解析发起后立刻清零 `resumePageUrlOnStart`，保证只复用一次；此外**手动切台、手动刷新**时也立即清零该字段，避免残留值在后续 `onStart` 误触发复用。
- **作用域隔离**：退出页面重进、切台再切回都会新建实例或显式清空字段，故不会复用；复用期间袋状态停在下一期。
- **回退规则**：若复用 `reusePageUrl` 解析失败（页面失效、抽不到 `guid`、VDN 不可用或双通道无效），不原地卡住、不回退读 `lastUrl`，直接推进进程袋取下一期解析；连续失败沿用跳过上限与短结束保护。

不做后台保活 ExoPlayer：`onStop` 释放、`onStart` 重建并解析的既有生命周期不变，不做续播位置恢复。

## 双端路由与配置变更清单

| 位置 | 现状 | 变更 |
|---|---|---|
| `cctv_channels.json` | `cctv4k` 为裸 id、`uhd` 分类、无 `streamUrl` | 不改配置与 id 形态，保持裸 id 输入；上层解析补前缀的既有机制不动 |
| `RoutingStreamResolver` | `cctv:` 前缀 + `isCctvNativePlayable` 判定，`cctv4k` 落 fallback | 注入新增的 `CctvVod4kResolver` 与对应判定。路由顺序固定为 `mgtv:` → `cctv:cctv4k`（`CctvVod4kResolver`，优先命中）→ `cctv:` 且 `cctv1–17`（`CctvDnStreamResolver`）→ fallback；`cctv:cctv4k` 必须优先路由至 `CctvVod4kResolver`，不得落入负责直播的 `CctvDnStreamResolver`。「是否原生可播（`cctv1–17` 与 `cctv4k`）」由路由层（`RoutingStreamResolver` 或独立 `domain` 判定）统一对外回答，**不改** `CctvDnStreamResolver.isNativePlayable` 对 `cctv4k` 的返回值（它只负责直播） |
| `MobileMainActivity` | `cctv:` 且非原生可播 → 前置跳 `CctvWebPlayerActivity` | 移除 `cctv4k` 的强制跳 WebView，默认直走原生 |
| `MobileNativePlayerActivity` | `shouldUseCctvWebView` 命中 4K → 切 WebView | 4K 不再强制切 WebView；含 `cctv4k` 在内的频道在原生连续跳过上限失败或不可恢复播放错误时，统一回落 `CctvWebPlayerActivity` |
| `NativePlayerHostActivity` | `switchToCctvWebPlayer` 跨引擎切 WebView | 保留为手机端兜底入口；4K 原生解析/播放失败时经此回落，并实现「修正版方案 A」的实例内透传字段及三处清理点 |
| `TvChannelRoutePolicy` | `cctv4k` → `UnsupportedCctv` 拦截 | 解除拦截，放行原生 ExoPlayer；TV 无 WebView 兜底，失败走现有原生错误与重试 UI |
| `CctvWebPlayerActivity` | 4K 常驻 WebView 兜底路径 | 保留不删，改从注入的 `Cctv4kVodPoolProvider` 取期（经 `domain` 袋），与原生共享袋 |
| `CctvWebSwitchPolicy` | 兜底页选台：`cctv4k` → `ReloadInPlace`、`cctv1–17` → `SwitchToNativePlayer`、同台 → `NoOp` | 既有决策保持不变；手机端 4K 原生失败进入 `CctvWebPlayerActivity` 后，选台抽屉仍按此策略决策，兜底只接管播放源、不改选台行为 |
| `PlayerManager` | `STATE_ENDED` 一律当直播错误处理 | 仅在 `autoAdvanceOnEnd = true` 分支启用续播与短结束保护，策略调用 `domain/stream/VodAutoAdvancePolicy`；`start` 增可选 `reusePageUrl`、暴露当前会话 `vodPageUrl`，其余原样 |
| `PlayerLayerPurityTest` | `player/` 目录白名单钉死 | 不新增 `player/` 文件，白名单不变；新增 `data` / `player` / `webplayer` 互不反向依赖的断言 |
| `reference/parameters.md` | 未记录点播阈值 | 编码阶段收敛单次跳过上限、短结束判定阈值、短结束保护上限与档位带宽常量，本页只写机制与符号名 |

`cctv4k` 完整标识为 `cctv:cctv4k`（配置里裸 id `cctv4k` 由上层补 `cctv:` 前缀），标识形态保持不变，既有单测以此形态断言（`RoutingStreamResolverTest`、`CctvWebChannelTest`、`TvChannelRoutePolicyTest`、`PlayerTransitionAndPipPolicyTest`）。原预期 `cctv4k` 为 `UnsupportedCctv` / `fallback` 的路由断言须同步更新为原生放行，其余断言语义不变。降级矩阵：手机端"原生优先、失败回落 WebView"，TV 端"仅原生、失败走错误 UI"，二者共享同一洗牌袋但不共享播放器实例；`onStart` 复用当前期仅限原生实例内的透传字段，不跨越双端。

## 分层测试与验收计划

| 层 | 测试 | 覆盖 |
|---|---|---|
| L1 纯 JVM 单测 | `VodShuffleBagTest`（`domain/stream`，原 `Cctv4kVodPoolTest` 口径迁入） | 空池、单条、2 条交替避重、重填换槽、交集剔除、`avoidLast = false`、不可变快照 |
| L1 纯 JVM 单测 | `CctvVod4kResolverTest`（`data/cctv`） | `guid` 正则抽取、`VDN ack` 校验（不校验 `play_channel`）、`hls_h5e_url` 优先 / `hls_enc_url` 次之的通道选择与均失效跳过、非 `https` 拒绝、连续跳过上限 3 条；**传入 `reusePageUrl` 时直接解析且不推进洗牌袋**、**`reusePageUrl` 解析失败时自动回退推进洗牌袋跳过下一期** |
| L1 纯 JVM 单测 | `VodAutoAdvancePolicyTest`（`domain/stream`，纯 Kotlin） | `autoAdvanceOnEnd = true` 才续播、直播 `false` 走原错误、连续短结束达上限转降级、正常时长后计数清零；用可注入时钟按 `STATE_READY` 起算时长推进，全程零 `sleep`、无须 mock Media3 |
| 守卫测试 | `PlayerLayerPurityTest` | `player/` 目录文件集合不变（零新增）、纯策略层无 `android.*` / `androidx.media3.*` / `Handler` / `Looper`、`domain/stream` 新增文件零 `android.*` / `org.json` |
| 守卫测试 | `CctvWebPrototypeGuardTest` | `data` / `player` / `webplayer` 不 import 彼此类型（零反向依赖，取池统一经 `domain/stream/Cctv4kVodPoolProvider`）；官方域白名单校验位于 `domain/stream/CctvVodUrlPolicy`；`cctv_4k_vod_pool.json` 结构未变 |
| L3 手机真机回归 | PKG110 等 | 首次进台出画且档位 1080P、播完自动换下一期、连续短空流不刷接口、短息屏回前台复用当期且退出重进/切台回切/手动切台/手动刷新均换期、原生失败回落 WebView 不撞回失败节目、收藏/选台/画中画不回归 |
| L3 TV 真机回归 | Android TV 设备 | `cctv4k` 放行出画、遥控器选台与播完续播、失败走原生错误与重试 UI、双音轨与黑屏无回归 |

交付前门禁：`PlayerLayerPurityTest` 与 `CctvWebPrototypeGuardTest` 必须绿；全量 `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon` 通过；`check_docs.js` 全绿；涉及播放页续播与双端入口分流，L3 真机项须实测通过并在交付说明标注。阈值（跳过上限、短结束判定阈值、保护上限、档位带宽常量）统一写入 `reference/parameters.md`，本页只写机制与符号名，避免数值漂移。
