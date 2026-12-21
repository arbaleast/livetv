---
title: VOD P1 接入协议
linkTitle: VOD P1 接入协议
description: 冻结 Meiju VOD 方案 B 的 P1 接入协议，定义通用领域接口、播放器对接边界、线路切换与重解析状态机、错误映射与纯 JVM 单测矩阵
weight: 34
---

本页冻结[Meiju VOD 正式接入设计]({{< relref "/docs/design/meiju-vod-integration-design" >}})中的 P1 接入协议。P1 只定通用接口与纯策略，不改 `app/` 源码。所有类型示例与单测数据均为脱敏合成值，不引用真实站点或抓包内容。

> [!IMPORTANT] 门禁状态
> 本页是待人工评审的协议冻结稿。审核冻结后仅进入 P2 内容模型与数据流设计，仍不改 `app/` 源码，不改直播路由与目录双槽，不接真实内容。P2 编码、直播逻辑改动与生产内容接入暂不批准，各自单独过审。

## 1. 只读核查结论

### 1.1 核查范围

核查了 `app/src/main/java/com/livetv/android/player/PlayerManager.kt`、`player/RetryPolicy.kt`、`player/PlaybackError.kt`、`player/PlaybackErrorMapper.kt`、`player/PlayerAction.kt`、`domain/stream/{StreamResolver,ResolvedStream,StreamResolveResult,StreamRefreshCoordinator,HeaderHostPolicy,RoutingStreamResolver,SessionGenerationGate,VodAutoAdvancePolicy}.kt`、`domain/model/Channel.kt`、`media/{ScopedHeaderDataSourceFactory,NoRetryOnClientErrorPolicy}.kt` 与测试 `PlayerLayerPurityTest.kt`。

核查得出的既有约束：

- `PlayerManager` 的播放入口 `start(Channel?)` 与 `switchChannel(Channel)` 全部绑定 `Channel`；`currentChannel`、`retryState`、`activeSession` 与 `generationGate` 是唯一调度状态。
- `StreamResolver.resolve` 与 `StaticStreamResolver.resolve` 以 `Channel` 为入参；`RoutingStreamResolver.isDynamicChannel` 只认 `mgtv:` 前缀与 `cctv1` 至 `cctv17`。
- `StreamRefreshCoordinator.onPlaybackHttpError` 以频道标识为缓存键，`403` 最多重解析一次，`429` 直接快速失败。
- `RetryPolicy` 的退避阶梯与每条源的重试次数上限见[参数唯一权威表]({{< relref "/docs/reference/parameters" >}})；`FAST_FAIL_HTTP_STATUSES` 为 `setOf(401, 403, 429)`。
- `PlayerManager` 全库没有 `seekTo`、`currentPositionMs` 与 `isCurrentMediaItemSeekable` 调用；`PlayerAction` 没有 Seek 意图。进度恢复能力需要新增。
- `PlayerLayerPurityTest` 要求 `player/` 目录恰好等于纯策略文件白名单加 `PlayerManager.kt`，并要求 `domain/stream/` 零 `android.*`、`androidx.*`、`org.json` 依赖。

### 1.2 Media3 错误层映射核查

补查 `app/src/main/java/com/livetv/android/media/NoRetryOnClientErrorPolicy.kt` 与 `app/src/main/java/com/livetv/android/player/PlaybackErrorMapper.kt`。

| 状态码 | `PlaybackErrorMapper.map` 结果 | `RetryPolicy.isFastFailHttpStatus` | `NoRetryOnClientErrorPolicy` 底层行为 |
|---|---|---|---|
| 401 | `PlaybackError.HttpStatus(401)` | 是 | 返回 `C.TIME_UNSET`，Media3 不再重试 |
| 403 | `PlaybackError.HttpStatus(403)` | 是 | 返回 `C.TIME_UNSET`，Media3 不再重试 |
| 404 | `PlaybackError.HttpStatus(404)` | 否 | 直播默认集合走退避重试；VOD 注入集合纳入快速失败，首次即刻上抛 |
| 410 | `PlaybackError.HttpStatus(410)` | 否 | 走 `DefaultLoadErrorHandlingPolicy` 默认退避重试 |
| 429 | `PlaybackError.HttpStatus(429)` | 是 | 返回 `C.TIME_UNSET`，Media3 不再重试 |

`NoRetryOnClientErrorPolicy.getRetryDelayMsFor` 通过 `findHttpStatus` 沿异常链找 `HttpDataSource.InvalidResponseCodeException`，再调用 `RetryPolicy.isFastFailHttpStatus` 判定。`PlaybackErrorMapper.map` 对 `CauseKind.HTTP_STATUS` 一律生成 `PlaybackError.HttpStatus(code)`，没有 401 或 410 的分支。

结论：401、403、429 在应用层与 Media3 底层都已是快速失败，P3 无需补齐。410 与 404 不在直播快失败集合，Media3 底层仍会退避重试，需要在 VOD 侧单独处理。P3 给 `NoRetryOnClientErrorPolicy` 注入一份按会话选择的快失败集合，直播继续用默认集合，VOD 用含 404 与 410 的集合；`PlaybackErrorMapper` 不改。VOD 底层须禁止 Media3 对静态点播资源 404 做退避重试，首次 404 即刻上抛到播放协调层，按第 4 节标记线路失败并切换备用线路。直播播放分支的 404 保持 Media3 退避重试能力，以恢复直播 HLS 边缘的瞬时 404。404 与 410 的触发语义交给 VOD 会话控制器，见第 4 节。

## 2. 最小领域协议

### 2.1 通用领域模型

放 `domain/vod/`，纯 Kotlin，零 Android 与 Media3 依赖。只保留通用字段，不写入任何特定站模板的私有字段。

```kotlin
enum class UrlSafetyState { VALIDATED_HTTPS, REJECTED }

data class VodEpisodeRef(
    val siteKey: String,
    val workId: String,
    val sourceId: String,
    val episodeId: String,
    val playPageUrl: String,
)

data class VodLineCandidate(
    val url: String,
    val priority: Int,
    val headers: Map<String, String> = emptyMap(),
    val allowedHeaderHosts: Set<String> = emptySet(),
    val mimeType: String? = null,
    val urlSafety: UrlSafetyState,
)

data class VodResolvedSession(
    val episodeRef: VodEpisodeRef,
    val candidates: List<VodLineCandidate>,
    val expiresAtMs: Long? = null,
    val resolvedAtMs: Long,
)

sealed interface VodResolveResult {
    data class Success(val session: VodResolvedSession) : VodResolveResult
    data class Failure(
        val error: StreamResolveError,
        val message: String = "",
    ) : VodResolveResult
}

interface VodSourceAdapter {
    val siteKey: String
    fun resolve(ref: VodEpisodeRef): VodResolveResult
}

fun interface VodSourceResolver {
    fun resolve(
        ref: VodEpisodeRef,
        forceRefresh: Boolean = false,
    ): VodResolveResult
}
```

`VodEpisodeRef` 不携带聚合 ID。聚合 ID 的提取、清洗取舍与线路字段映射属于特定适配器的内部实现，不进入通用接口。

### 2.2 线路选择纯策略

`priority` 数值越大优先级越高；同优先级保持输入顺序，即稳定排序。

```kotlin
object VodLineSelectionPolicy {
    fun ordered(candidates: List<VodLineCandidate>): List<VodLineCandidate> =
        candidates
            .filter { it.urlSafety == UrlSafetyState.VALIDATED_HTTPS }
            .sortedByDescending { it.priority }

    fun addressOf(candidate: VodLineCandidate): String? =
        candidate.url.takeIf { it.isNotBlank() && candidate.urlSafety == UrlSafetyState.VALIDATED_HTTPS }
}
```

经 `ordered` 过滤后候选列表为空时（输入为空或全部标为 `REJECTED`），直接按 `StreamResolveError.UNSUPPORTED_SOURCE` 快速失败，不进入播放会话。

特定适配器的参数提取与选址规则写成该适配器内部的纯 Kotlin 函数，例如把原始地址、清洗地址与跳过清洗标记合成为候选地址。这些函数同样跑 JVM 单测，不污染 `domain/vod/`。

## 3. 播放器对接边界

### 3.1 VOD 入口

`PlayerManager` 新增独立入口，接收剧集引用、受控解析委托与可选起播位置：

```kotlin
fun playVod(
    ref: VodEpisodeRef,
    resolver: VodSourceResolver,
    startPositionMs: Long? = null,
)
```

首次起播调用解析委托时传 `forceRefresh = false`，读取现有解析缓存。播放期遇 401、403、410 触发单次重解析时传 `forceRefresh = true`，由解析层主动失效并覆盖对应缓存键，避免命中刚失败的旧缓存。两种情形都走现有 `resolutionExecutor` 加世代校验链路，不在界面层或解析层各自发起请求。入口把 `VodResolvedSession` 映射为内部播放会话，复用 `applySessionResolution` 至 `buildMediaSource` 的管线。

直播入口 `start(Channel?)`、`switchChannel(Channel)`、`RoutingStreamResolver` 与 `CompositeCatalogCoordinator` 不改。方案 B 的最小切层固定为「`PlayerManager` 独立 VOD 入口加 `domain/vod/` 纯协议」，不修改 `StreamResolver` 泛型。

### 3.2 阶段改造边界

| 阶段 | 范围 | 门禁 |
|---|---|---|
| P1 | 通用接口与纯策略冻结，接口草案评审 | 本页审核通过 |
| P2 | 第一版必需实体的内容模型、数据流与存储边界（不预设一次性落地六层模型） | 与数据层现状文档双向核对 |
| P3 | VOD 播放入口、重解析闭环、会话模式、位置恢复、快失败集合注入 | 播放器纯度守卫通过，直播双端回归 |
| P4 | 多影片与故障注入真机验证 | 双端各跑一轮 |
| P5 | 进度条拖动、Seek 意图与界面 | 单独过审，晚于直播界面评审 |

## 4. 线路切换、进度恢复与世代隔离

### 4.1 会话控制器状态

`VodSessionController` 是纯 Kotlin 类，每个 `playVod` 建一个实例。它维护本会话的 `failedUrls: Set<String>`、有序候选列表、当前游标 `candidateIndex`、单次重解析预算与 `resumePositionMs`。预算默认 1，播放成功时复位，与 `StreamRefreshCoordinator.onPlaybackRecovered` 的语义一致。

游标与终态职责单轨切分：`RetryPolicy` 只负责同一线路的退避阶梯与单线重试次数上限；`VodSessionController` 唯一负责候选列表的 `candidateIndex`、`failedUrls` 去重以及切线与终态裁决。两者不重复管理游标。

世代分两级：

- 会话世代：切集或 `stop()` 时递增，销毁旧 `VodSessionController`，丢弃该会话全部异步解析、重试与切线回调。
- 加载世代：同一集内切线或重解析时递增，取消旧加载回调，保留当前控制器的 `failedUrls` 与 `resumePositionMs`。

### 4.2 故障处理优先级

- 401、403、410：把当前地址记入 `failedUrls`，以 `forceRefresh = true` 发起一次受控重解析，由解析层失效并覆盖对应缓存键。预算未耗尽时执行；回包后过滤 `failedUrls`，有新地址就切入并恢复位置。重解析失败或新地址全部命中 `failedUrls` 时，沿游标尝试下一条未试候选。只有全部候选耗尽才返回 `Fatal`，不在重解析返回同一地址时提前失败。
- 429：直接快速失败，不重解析，不切线。
- 网络抖动、超时与 5xx：同一线路先按 `RetryPolicy` 的退避阶梯重试，次数上限见[参数唯一权威表]({{< relref "/docs/reference/parameters" >}})。同线重试耗尽，或遇到 `SourceParsing` 等不可重试的单线失败时：把当前地址记入 `failedUrls`，游标前移切入下一条未试候选线路并按 `resumePositionMs` 恢复播放；仅当全部候选线路均耗尽时返回 `Fatal`。本分支的游标推进与终态裁决只由 `VodSessionController` 负责，`RetryPolicy` 不管理 VOD 候选游标。
- HTTP 404：静态点播资源的 404 在 VOD 播放底层加载策略中直接纳入快速失败集合。首次 404 即刻上抛到会话控制器，不在 Media3 底层做退避重试；控制器收到后按上一项把当前地址记入 `failedUrls`，游标前移切入下一条未试候选线路。该快速失败只作用于 VOD 播放分支，直播播放分支的 404 仍按退避重试处理，以恢复直播 HLS 边缘的瞬时 404。
- 正常播完：见 4.3 节，不触发任何重试或切线。

### 4.3 播放结束与位置恢复契约

P3 在 `PlayerManager` 用显式会话模式区分 `LIVE` 与 `VOD`。VOD 正常 `STATE_ENDED` 不重试、不切线，严禁复用 `autoAdvanceOnEnd`，后者是 cctv4k 轮播的洗牌袋语义。

P1 冻结位置恢复契约：支持可选起播位置 `startPositionMs`；切线与重解析前采样 `currentPositionMs` 到 `resumePositionMs`。优先用 Media3 的 `setMediaSource(source, startPositionMs)` 恢复。目标流时长为 `C.TIME_UNSET` 时不做减法；只有时长已知且有效才做越界保护。

UI 进度条拖动、`PlayerAction.Seek` 与跨进程重启续播持久化留到 P3 与 P5 单独评审，不纳入 P1。

## 5. 错误映射与缓存失效

### 5.1 映射表

| 情形 | 领域错误 | 播放层结果 |
|---|---|---|
| HTTP 401（解析期与播放期） | `StreamResolveError.HTTP_FORBIDDEN` | `PlaybackError.HttpStatus(401)`，单次重解析 |
| HTTP 403 | `StreamResolveError.HTTP_FORBIDDEN` | `PlaybackError.HttpStatus(403)`，单次重解析 |
| HTTP 410 | 播放期专用 | `PlaybackError.HttpStatus(410)`，单次重解析 |
| HTTP 429 | `StreamResolveError.HTTP_RATE_LIMITED` | `PlaybackError.HttpStatus(429)`，快速失败 |
| HTTP 404 | `StreamResolveError.HTTP_NOT_FOUND` | `PlaybackError.HttpStatus(404)`，VOD 首次即快速失败并切线 |
| 超时 | `StreamResolveError.NETWORK_ERROR` | `PlaybackError.Timeout` |
| 空线路或格式错误 | `StreamResolveError.UNSUPPORTED_SOURCE` 或 `PARSE_ERROR` | `PlaybackError.SourceParsing` |
| 非法协议或地址 | `StreamResolveError.UNSUPPORTED_SOURCE`，标记 `REJECTED` | `PlaybackError.SourceParsing` |
| 合规阻断 | `StreamResolveError.AUTH_UNAVAILABLE` | `PlaybackError.Unknown`，No-Go 阻断 |

`HttpStatus(401)` 与 `HttpStatus(403)` 的领域归类同为 `HTTP_FORBIDDEN`，两者都进入单次重解析流程。解析错误统一沿用七类 `StreamResolveError`，不另建枚举。

### 5.2 缓存失效

内存解析结果以 `VodEpisodeRef` 的稳定字段组合为键。`expiresAtMs` 由服务端真实字段给出时优先；没有显式字段时按实测窗口在[参数唯一权威表]({{< relref "/docs/reference/parameters" >}})登记保守短 TTL，本页不写数值。

首次起播传 `forceRefresh = false`，读取现有缓存。播放期遇 401、403、410 触发重解析时传 `forceRefresh = true`，解析层主动失效并覆盖对应缓存键，保证重解析拿到新结果而非刚失败的旧缓存。单次会话的重解析预算标记只存在于 `VodSessionController`，播放成功后复位。

## 6. 两套 Host 策略

### 6.1 URL 安全校验

`VodUrlSafetyPolicy` 是领域纯函数，强制 HTTPS，拒绝非 `http(s)` 协议，拒绝 `userinfo@`，拒绝回环、内网、链路本地与未指定地址。IPv4 拒绝网段为 `0.0.0.0/8`、`10.0.0.0/8`、`127.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`169.254.0.0/16`；主机名拒绝 `localhost` 与以 `.local` 结尾的名称；IPv6 拒绝回环 `::1`、唯一本地地址 `fc00::/7` 与链路本地地址 `fe80::/10`。候选产出时校验一次，3xx 重定向落点再校验一次。合成测试用上述保留网段占位，不引用真实地址。

### 6.2 请求头隔离

`HeaderHostPolicy` 与 `ScopedHeaderDataSourceFactory` 只控制允许附带 `Referer`、`Origin` 与 `Cookie` 的窄 Host 集合。动态媒体 CDN 域名不写进静态播放主机白名单。

即使 VOD 请求头与 `allowedHeaderHosts` 都为空，也必须经过逐跳重定向校验的 DataSource，不能直接走 `DefaultHttpDataSource`。P3 扩展 `ScopedHeaderDataSourceFactory`，支持按请求开启 `requireHttps = true` 并挂载 `VodUrlSafetyPolicy` 回调；该选项只用于 VOD，不放宽现有 MGTV 的明文回源例外。

## 7. JVM 单测矩阵

全部用脱敏合成夹具，原始抓包与完整 HTML 不入仓库。

| 序号 | 用例 | 断言 |
|---|---|---|
| 1 | 优先级降序选线 | 高 `priority` 在前，同优先级保持输入顺序，`REJECTED` 被过滤 |
| 2 | 同线重试耗尽后切线 | 同线重试耗尽后由 `VodSessionController` 把当前地址记入 `failedUrls` 并推进 `candidateIndex` 切下一候选，`RetryPolicy` 不管理 VOD 游标 |
| 3 | 全线耗尽返回 `Fatal` | 最后一条候选失败后返回 `Fatal`，无后续重试 |
| 4 | 401、403、410 失效缓存与单次重解析 | 以 `forceRefresh = true` 发起重解析并覆盖旧缓存；返回同一失败地址或失败时沿游标切下一未试候选，不提前 `Fatal` |
| 5 | 429 直接快速失败 | 不发起重解析，不切线，立即进入失败态 |
| 6 | 两级世代隔离 | 切集递增会话世代并丢弃旧回调；同集切线递增加载世代并保留 `failedUrls` 与 `resumePositionMs` |
| 7 | 位置恢复越界保护与 `TIME_UNSET` 处理 | 已知时长时位置被夹到合法区间；未知时长时不减法 |
| 8 | VOD 模式 `STATE_ENDED` | 不触发重试、不切线、不进入自动连播 |
| 9 | `VodUrlSafetyPolicy` 拒绝规则 | 非 HTTPS、`userinfo`，IPv4 的 `0.0.0.0/8`、`10.0.0.0/8`、`127.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`169.254.0.0/16`，`localhost` 与 `.local`，IPv6 的 `::1`、`fc00::/7`、`fe80::/10` 全部拒绝；空 Header 路径 3xx 后仍触发二次校验 |
| 10 | 空候选快速失败 | 输入为空或全部 `REJECTED` 时按 `UNSUPPORTED_SOURCE` 快速失败，不进入播放会话 |
| 11 | `HeaderHostPolicy` 跨 Host 302 裁剪 | 跳转目标不在窄集合时请求头被清空 |
| 12 | 纯度守卫 | `PlayerLayerPurityTest` 的依赖与目录白名单断言全部通过 |

## 8. 冻结裁决与待闭合门禁

本页审核冻结后仅进入 P2 内容模型与数据流设计，仍不改 `app/` 源码，不接真实内容。

### 8.1 已冻结裁决

- 最小切层：独立 VOD 入口加 `domain/vod/` 纯协议，不修改 `StreamResolver` 泛型，不侵入直播路由与目录双槽。
- 进度恢复边界：位置恢复契约冻结在 P1，界面拖动与持久化留到 P3 与 P5。
- P3 限定改动面：会话模式、404 与 410 快失败集合注入、位置恢复，且纯度守卫与直播双端回归必须通过。

### 8.2 待闭合门禁

- P2 准入：本页人工审核签收通过后才进入 P2 内容模型与数据流设计，进入前不改 `app/` 源码。
- Hugo 构建校验：文档静态门禁 `node docs/scripts/check_docs.js --self-test && node docs/scripts/check_docs.js` 已通过，但它只查静态规则；Hugo 未安装，补装后运行 `--check-public` 验证 relref、页面生成与公开构建，列为待补门禁，通过前不视为文档校验完成。
