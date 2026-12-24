---
title: CCTV-4K 点播原生 Media3 链路与回退边界
linkTitle: 4K 点播原生链路
description: CCTV-4K 点播原生解析、会话复用、失败回退与当前 WebView 兜底边界，覆盖纯 HTTP 双通道、续播与双端路由守卫
weight: 26
params:
  doc_status: partial
---

> [!WARNING] 部分实现
>
> 原生解析与续播接线仍在代码中保留，但当前路由已回退 WebView 兜底、电视端返回不支持提示；wasm 解密 trap 与原生路由启用尚未完成。

> [!IMPORTANT] 当前路由
> `cctv:cctv4k` 在手机端和电视端均不进入原生 Media3 播放。原生 wasm 解密 trap 未闭合，`RoutingStreamResolver.isCctvNativePlayable` 只将 `cctv1`–`cctv17` 直播判为原生可播；手机端由 `isCctvWebViewFallback` 交给 `CctvWebPlayerActivity`，电视端由 `TvChannelRoutePolicy` 返回 `UnsupportedCctv`。原生解析器、洗牌袋与续播参数仍保留接线，但当前路由不会选中它们。

本页记录 `cctv:cctv4k` 原生 Media3 链路的现行契约与恢复条件。启用原生前须先闭合 wasm 解密 trap，并同步 `isCctvNativePlayable`、`TvChannelRoutePolicy` 与路由测试。当前兜底入口见[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})，本地解密边界见[CCTV-4K 点播流本地解密]({{< relref "/docs/develop/player/cctv4k-vod-decrypt" >}})。

## 1. 频道标识与现行路由

`cctv:cctv4k` 是点播轮播频道，不携带静态 `/live/` 地址，也不是 `cctv1`–`cctv17` 的 VDN 直播。`CctvWebChannel` 将 `cctv4k` 识别为 `VOD_4K_POOL` 且不要求桌面 UA；频道配置中的裸 `cctv4k` 由上层补 `cctv:` 前缀，统一标识保持 `cctv:cctv4k`。

`RoutingStreamResolver` 的路由顺序为 `mgtv:` → 满足条件的 `cctv:cctv4k` 原生解析器 → 原生可播 `cctv:` 直播 → 静态 fallback。4K 分支同时要求注入 `CctvVod4kResolver` 且 `isCctvNativePlayable(channel.id)` 为真；后者当前只接受 `cctv1`–`cctv17`，因此 4K 命中 `isCctvWebViewFallback`，不会进入 `CctvVod4kResolver`，也不会误入负责直播的 `CctvDnStreamResolver`。

| 端 | 当前行为 | 现行边界 |
|---|---|---|
| 手机端 | `isCctvWebViewFallback` 成立时打开 `CctvWebPlayerActivity` | 原生失败或原生路由不具备该频道能力时保留 WebView 兜底；4K 不落入直播解析器 |
| 电视端 | `TvChannelRoutePolicy.decide` 对 `cctv:cctv4k` 返回 `UnsupportedCctv` | TV 没有 WebView 容器，当前给出不支持提示 |
| 原生解析器 | `LiveTvApplication` 仍注入 `CctvVod4kResolver`，路由层当前不可达 | 恢复原生时由 `isCctvNativePlayable`、`TvChannelRoutePolicy` 与对应单测一起放行，不能只改其中一处 |

## 2. 原生点播解析契约

原生解析器 `CctvVod4kResolver` 走无登录、无 Cookie 的纯 HTTP 链路，从进程级洗牌袋取当前期，不依赖 WebView 会话。解析顺序与失败规则如下：

1. 从洗牌袋取一期点播页地址，发起页面 HTTP GET。
2. 从 HTML 抽取 `guid = "32位hex"`；抽取失败则视为该期失败并推进下一期。
3. 请求 `https://vdn.apps.cntv.cn/api/getHttpVideoInfo.do?pid=<guid>`，仅校验 `ack=yes`，不校验 `play_channel`。
4. 依次尝试 `hls_h5e_url` 与 `hls_enc_url`，取首个 `https://` 地址；`hls_url` 因 Media3 相对路径拼接触发 CDN 重写 404，不作为兜底通道。
5. 生成 `ResolvedStream`：HLS MIME、1080P 标签、`requiresDecrypt=true`、`autoAdvanceOnEnd=true`，并记录 `vodPageUrl` 供同一播放实例恢复。

同一期页面失败时推进洗牌袋跳过该期，单次解析最多推进 `MAX_SKIP_PER_RESOLVE` 次；仍失败则返回解析错误交上层错误 UI。页面抓取、VDN 换流和逐期尝试之间检查取消与世代，快速切台后旧任务不再继续写结果。

### 2.1 页面复用的边界

`resolveWithOptions` 的 `reusePageUrl` 非空时直接解析该页面且不推进洗牌袋；该页面解析失败后回到逐期推进路径，并受同一跳过上限约束。`null` 或空白走常规取期。`StreamResolver` 对 `reusePageUrl` 提供默认参数，既有解析器不需强制感知该能力。

以上解析逻辑属于原生链路的现行代码契约；在 `isCctvNativePlayable` 排除 `cctv4k` 期间，它不会被生产路由调用。

## 3. 模块边界与共享资产

| 模块 | 职责 | 边界 |
|---|---|---|
| `domain/stream` | `VodShuffleBag` 洗牌袋、`VodShuffleCoordinator` 进程级状态、`Cctv4kVodPoolProvider` 读接口、`CctvVodUrlPolicy` 官方域校验、`VodAutoAdvancePolicy` 自动续播判定 | 纯 Kotlin，零 `android.*`、零 `org.json`、零 Media3 依赖 |
| `data/cctv` | `CctvVod4kResolver` 纯 HTTP 解析、`Cctv4kVodPoolLoader` 读资产池并校验官方域 | 只依赖 `domain` 接口，不依赖 `webplayer`；不复制池与袋状态 |
| `webplayer` | 手机端 `CctvWebPlayerActivity` 兜底；共享池数据经 `Cctv4kVodPoolProvider` 注入 | 与 `data/cctv` 平行，不持有第二份池数据和洗牌状态 |
| `player` | `PlayerManager` 透传解析、维护会话、处理播完推进；向宿主暴露 `vodPageUrl` | 播放目录文件集合由 `PlayerLayerPurityTest` 固定，不新增层级或反向依赖 |
| `ui` | 手机与电视入口按纯策略选择原生、WebView 或错误提示；原生宿主记录实例内恢复页面 | 只改入口判定和 Lifecycle 传递，不把播控逻辑下沉到界面层 |

`Cctv4kVodPoolProvider` 由 `LiveTvApplication` 装配后同时提供给原生解析器与 WebView 兜底的共享资产链路，洗牌袋进程内只有一份，避免两侧各自取一期而重复撞回刚失败的内容。

## 4. 原生播放与实例内恢复

`NativePlayerHostActivity` 只承载原生 Media3 会话。后台停播时，宿主在 `onStop` 前从当前活跃会话读取 `vodPageUrl` 存入实例字段 `resumePageUrlOnStart`，再停止播放；同一 Activity 实例回到 `onStart` 时将该页作为 `reusePageUrl` 传入 `PlayerManager.start`，消费后清空字段，解析器直接复用当期且不推进洗牌袋。

| 触发 | 取期行为 | 说明 |
|---|---|---|
| 同一实例从后台回到前台 | 复用保存的当期页面 | 解析不推进洗牌袋，消费后清空；适用于短时熄屏或切出后返回 |
| 首次进入频道、退出后重进、切台后返回、播完 `STATE_ENDED`、刷新或重试 | 通过洗牌袋取下一期 | 不读取进程袋 `lastUrl` 作为起始期，避免退出重进卡回同一期 |
| 前端解析失败 | 按失败跳过策略推进，达到上限交错误 UI | 恢复期解析失败同样回到推进路径并计数 |

自动续播由 `VodAutoAdvancePolicy` 与 `PlayerManager` 处理：仅带 `autoAdvanceOnEnd` 等点播标记的会话在自然结束后推进下一期；连续短结束达到保护条件时停止自动推进，避免异常短视频陷入循环。用户手动切台、刷新或重试时不得误用恢复页面。恢复页面只在同一原生实例内有效，不跨端、不跨实例持久化，也不替代点播清单或历史记录。

## 5. 失败降级、守卫与验收边界

- 手机端当前入口统一走 WebView 兜底；原生路由恢复后，如果原生解析或播控失败，仍由宿主切到 `CctvWebPlayerActivity`，不删除兜底 Activity。
- 电视端没有 WebView 兜底，当前对 4K 返回不支持提示；若原生恢复，失败时走统一错误 UI，不能隐式切到手机容器。
- 共享洗牌袋与池数据的行为由 `VodShuffleBag`、`Cctv4kVodPoolLoader`、`CctvVodUrlPolicy` 与 `CctvVod4kResolver` 的纯 JVM 测试覆盖；路由判定分别由 `RoutingStreamResolverTest`、`TvChannelRoutePolicyTest`、`CctvWebChannelTest`、`PlayerTransitionAndPipPolicyTest` 守护。
- `PlayerLayerPurityTest` 校验播放目录不新增文件、纯策略不引入 Android 或 Media3、`data` / `player` / `webplayer` 不反向依赖；`VodAutoAdvancePolicy` 覆盖短结束保护与状态机。

启用原生链路的前置条件包括：闭合 4K wasm 解密 trap，确认原生解密与出画验收通过，同步更新两端路由判定及对应测试，再更新[页面回退说明]({{< relref "/docs/develop/player/webview-fallback" >}})与本文的现状口径。运行阈值统一查[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，本地解密封装与验收记录见[CCTV-4K 点播流本地解密]({{< relref "/docs/develop/player/cctv4k-vod-decrypt" >}})及[4K 点播解密审计档案]({{< relref "/docs/archive/cctv4k-vod-decrypt-audit" >}})。
