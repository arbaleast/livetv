---
title: VOD 播控会话与故障转移
linkTitle: VOD 播控与故障转移
description: PlayerManager VOD 独立入口、Media3 快失败错误策略、播放会话状态管理、one-shot 交接、TTFF 观测与跨源时间轴续播规则
weight: 70
---

本页说明 VOD 播放内核层的实现，包括 `PlayerManager` VOD 接入、Media3 底层错误策略、会话状态管理、one-shot 清单交接、播放器事件与 TTFF 观测以及播放期故障转移。站点注册、内容模型、静态选源排序与缓存边界见[VOD 多站架构与缓存]({{< relref "/docs/develop/data/vod-architecture-and-cache" >}})，三源优先级与失效源治理见[VOD 多源治理与站点接入]({{< relref "/docs/develop/data/vod-sources-and-governance" >}})，双端播放页控件与手势交互见[VOD 双端界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})，运行期超时、重试与冷却阈值以[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})为准。

> [!NOTE] 包边界
> 本文位于 `develop/player/`，说明播放内核；`domain/vod/` 保持纯 Kotlin 包结构与零 Android / Media3 依赖。直播入口 `start(Channel?)`、`switchChannel(Channel)`、`RoutingStreamResolver` 与 `CompositeCatalogCoordinator` 不受 VOD 改动影响。

## 1. 状态所有权与组件边界

VOD 播控由五个组件协作完成，每类状态只由一个组件维护，不保留第二份候选游标或预算：

| 组件 | 所属包与定位 | 主要职责 | 明确不负责 |
|---|---|---|---|
| `VodAutoSourceSelector` | `domain/vod/`（数据与领域层） | 初始自动选源的硬门禁过滤、严格字典序排序与 500 ms 有界升级决策 | 不接管运行中播放会话，不操作 ExoPlayer，不发起网络请求 |
| `VodSessionController` | `domain/vod/`（播放会话内核） | **统一维护播放会话状态**：持有当前候选游标、会话内 `failedUrls`、单次重解析预算与 `resumePositionMs` | 不执行 HTTP 抓取，不维护跨会话持久健康分 |
| `VodPlaybackFailoverController` | `domain/vod/`（通过 `VodPlaybackSurface` 对接 `PlayerManager`） | 将播放器事件转为会话动作并协调 Media3 同源重取与跨源切换；采集 TTFF 与实际视频规格 | 不维护第二份候选游标或重解析预算，不因纸面画质在稳定播放期切源 |
| `VodLineNegativeCache` | `domain/vod/`（跨请求健康记忆） | 在进程内记录跨请求的失效线路（`siteKey + lineId` 与有效期），用于跳过已确认失效的线路 | 不等同于当前会话 `failedUrls`；无网、本地 DNS 故障、瞬时超时与用户取消不写入 |
| `VodCandidatePreparationCoordinator` | `data/vod/`（控制面准备编排） | 受限并发候选准备（默认 2 路，必要时第 3 路）、全局截止时间、取消旧请求与 `VodOneShotManifestHandoff` 内存交接 | 不创建第二个真实播放器实例，不替代匹配器准入 |

## 2. `PlayerManager` VOD 接入与 Media3 错误策略

### 2.1 独立播控入口与请求隔离

`PlayerManager` 提供独立于直播的点播入口：

```kotlin
fun playVod(
    ref: VodEpisodeRef,
    resolver: VodSourceResolver,
    startPositionMs: Long? = null,
)
```

- **解析与缓存刷新**：首次起播传 `forceRefresh = false` 读取进程内会话缓存；播放期触发单次重解析时传 `forceRefresh = true`，由 `VodSessionCacheResolver` 主动失效并覆盖对应键。两种路径共用解析执行器，并校验响应是否仍属于当前请求，不在界面层各自发起请求。
- **切集与重解析隔离**：切集、退出播放页与 `stop()` 会销毁旧控制器并使其未完成请求失效；同集切线或重解析保留会话内 `failedUrls` 与 `resumePositionMs`，只接受当前请求的结果。旧请求的解析回包、播放器状态、错误与首帧回调一律静默丢弃。
- **模式隔离**：播放模式明确区分 `LIVE` 与 `VOD`。VOD 正常 `STATE_ENDED` 不触发断流重试、不自动切线，也不复用 4K 轮播的自动连播标记。

### 2.2 Media3 底层快失败策略

Media3 底层错误策略按会话模式注入：

- 直播保持默认快失败集合（不含 404 / 410，沿用既定退避重试）。
- VOD 注入包含 `404` 与 `410` 的快失败集合：`401`、`403`、`429` 在应用层与底层均快失败；VOD 命中 `404` 首次即刻上抛给 `VodSessionController` 切线，避免在无效分片上空耗退避时间。
- `PlaybackErrorMapper` 将 HTTP 错误统一映射为 `PlaybackError.HttpStatus(code)`，再由播控层转换为脱敏领域错误，不透传原始上游文本。

## 3. 会话故障裁决与 one-shot 清单交接

`PlayerManager.playVod()` 从逻辑引用进入解析和 Media3 起播；播放失败事件由 `VodPlaybackFailoverController` 翻译并上报，由 `VodSessionController` 统一维护的会话状态裁决同线路退避、候选线路切换、单次预算内强制重解析或终态。具体错误到动作的映射以下方 3.1 矩阵为准。

```mermaid
flowchart TD
  ref["VodEpisodeRef"] --> pm["PlayerManager.playVod()"]
  pm --> resolver["VodSourceResolver"]
  resolver --> resolved["VodResolvedSession"]
  resolved --> media["Media3 播放"]
  media -->|"播放失败事件"| failover["VodPlaybackFailoverController<br/>事件翻译与 Media3 切换协调"]
  failover -->|"上报会话事件"| controller["VodSessionController<br/>会话状态统一维护"]
  controller -->|"同线路退避重试"| failover
  failover -->|"协调重试或切换媒体源"| media
  controller -->|"切换候选线路"| resolved
  controller -->|"单次预算内强制重解析"| resolver
  controller -->|"候选耗尽"| terminal["终态错误与人工重试入口"]
```

### 3.1 `VodSessionController` 故障动作矩阵

每次 `playVod` 建立独立 `VodSessionController` 实例。`RetryPolicy` 仅负责单条线路的退避阶梯与重试上限；候选游标、失败地址去重与终态裁决统一由 `VodSessionController` 裁定：

| 错误类型 | 重解析动作 | 失败记录处理 | 线路切换 | 终态条件 |
|---|---|---|---|---|
| 401 / 403 / 410 | 签名地址在单次预算内强制重解析一次，恢复后复位 | 记入会话 `failedUrls`；重取后仍失败写入 `VodLineNegativeCache` | 重解析返回同一失败地址或重取失败时沿游标切下一未试线路 | 候选耗尽 |
| 404 | 不重解析 | 记入会话 `failedUrls` 与短期负缓存 | 沿游标切下一未试线路 | 候选耗尽 |
| `SourceParsing` | 不重解析 | 标记当前线路解析无效并记入负缓存 | 沿游标尝试下一可用候选 | 全部不可用 |
| 网络 / 超时 | 不重解析 | 仅记入会话 `failedUrls`，绝不写入短期负缓存 | 同线按退避预算重连，耗尽后切下一未试线路 | 候选耗尽 |
| 429 | 不重解析、不消耗预算 | 不记入永久失败集合与负缓存 | 不切线 | 立即进入终态 |
| 正常结束 | 不重试 | 不涉及 | 不切线、不自动连播 | 播完终态 |

限流 `429` 必须同时满足三项约束：终止当前请求、会话立即进入终态且不自动重试、线路不写入失败集合（用户主动重播可建新会话重试）。

### 3.2 单播放器与 one-shot 清单交接

- **单播放器约束**：自动择优期间只允许存在一个活跃 ExoPlayer 实例，其余候选由 `VodCandidatePreparationCoordinator` 在控制面并发准备，严禁为抢首帧创建第二个真实播放器。
- **一次性内存交接**：控制面预读的 HLS 清单仅驻留 `VodOneShotManifestHandoff` 内存槽，携带 `generation`、`sessionKey` 与重定向后的最终 `finalPlaylistUrl`，单次消费后立即清除，确保相对 TS 与 `enc.key` 按最终基址解析并避免签名 URL 被二次消费。
- **当前首帧时序说明**：当前 `VodPlayerActivity` 首次 `playVod` 先于 `configureVodOneShot` 与 `prepareAutoSource`，因此首帧起播暂不消费 one-shot；后续同源重取、切线或预读完成后的播放请求消费 one-shot 内存清单。

## 4. 播放事件、TTFF 观测与画质证据

`VodPlaybackFailoverController` 与 `VodPlaybackStatsTracker` 负责记录真实播放观测并回写 `VodSourceQualityStore`（维度固定为 `(siteKey, providerId)`，严禁记录 URL 或凭据）：

- **TTFF 与 TTFB 分离**：TTFF 衡量点击起播到真实首帧渲染耗时（`onRenderedFirstFrame`）；TTFB 仅表示 HTTP 首字节耗时，不将 `loadEventInfo.loadDurationMs` 充当 TTFB（当前实现 `ttfbMs` 暂为 `null`，待底层 `TransferListener` 接入）。
- **实际视频规格**：分辨率、MIME 与码率一律采自 Media3 `onVideoSizeChanged()` 与 `onVideoInputFormatChanged()`，不被网页宣传标签覆盖。
- **重缓冲与无网隔离**：`VodPlaybackStatsTracker` 仅统计首帧之后的真实重缓冲与 `isPlaying` 有效播放时长；`#EXT-X-DISCONTINUITY` 边界上的缓冲填充不扣分；结合 `ACCESS_NETWORK_STATE` 排除无网期间的重缓冲与用户主动取消，不污染来源健康分。

## 5. 三级故障转移与跨源时间轴续播

稳定播放期间禁止因纸面画质更高而主动切源；仅在不可恢复 HTTP / 网络错误、连续加载超时、持续严重重缓冲或播放器持续故障时触发自动故障转移，且按固定三级顺序推进：

1. **同源重取与换线**：签名源命中 `401` / `403` / `410` 时先在单次预算内同源重取；预算耗尽或非签名线路失效后，写入 `VodLineNegativeCache` 并切换同站其余未命中负缓存的备用线路。
2. **跨源换命中**：当前站点可用线路耗尽后，在 `VodSiteGate` 放行且通过 `EXACT_MATCH` 的跨站候选池中按三源优先级（`ikanbot` → `ncat22`）切换至下一未尝试站点。
3. **兜底回退 `xingfan`**：优先源均不可播时回退至 `xingfan` 的精确匹配对应集；仍失败则进入终态错误并保留人工选线与手动重试入口。

**时间轴续播边界**：

- **同源重取**：沿用原会话身份与 `resumePositionMs`，续播位置仅在播放就绪或位置推进后采样，避免连接阶段以零位置覆盖有效进度；未知时长不参与夹紧。
- **跨源切换**：总时长 `±15 s` 接近不足以单独证明时间轴一致，必须同时满足同作品 / 同季 / 同集 / 同版本、时长在容差内且目标位置有效。当前 `VodPlayerActivity` 在组装跨源上下文时保守将 `timelineEvidenceVerified` 置为 `false`，证据不足时从头起播并提示用户或交由人工确认，绝不静默错误 Seek。
