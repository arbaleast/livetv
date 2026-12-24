---
title: VOD 续播与观看历史设计（规划修订中）
linkTitle: VOD 续播与观看历史
description: 点播进度记忆、观看历史与跨站降级恢复的规划修订方案，尚未实现
weight: 72
params:
  doc_status: planned
---

> [!IMPORTANT]
> 本页所有条款均为规划修订中（未实现）的设计基线，已合并两轮交叉评审意见完成终版修订，等待人工审核。审核通过前不得依据本页修改业务代码或单元测试；现行已实现契约以[VOD 播放链路]({{< relref "/docs/develop/player/vod-playback" >}})与[VOD 交互]({{< relref "/docs/develop/ui/vod-interaction" >}})为准。

## 1. 范围与源码契约核对

本页覆盖点播（VOD）单集进度记忆、观看历史展示与换源恢复，严格排除直播流。所有设计决策以当前仓库真实类契约为准；评审意见中假设的名称或职责与仓库不一致时，在本页对齐并在交付说明的源码契约偏差清单中列出。

### 1.1 现有类职责与线程模型

| 类与位置 | 真实签名与职责 | 线程模型 | 与本方案的关系 |
| --- | --- | --- | --- |
| `data.vod.VodLocalLibraryStore` | `VodLocalLibraryStore(backend: VodKeyValueBackend, clockMs: () -> Long = System::currentTimeMillis, maxHistoryEntries: Int = DEFAULT_MAX_HISTORY)`；提供 `loadFavorites`、`toggleFavorite`、`loadWatchHistory`、`findProgress(workId)`、`recordWatchProgress(workId, seasonNumber, episodeNumber, positionMs)`、`clearAll`；`DEFAULT_MAX_HISTORY = 100`；独立 `vod_local_library_prefs`，以控制字符分隔的单键文本存储 | 调用线程直接读写 `SharedPreferences.apply()`，当前无独立 IO 调度 | 唯一持久化载体，扩展为单键 JSON + 应用级串行 IO 写入队列，不引入 Room / DataStore / 独立文件后端 |
| `data.vod.VodKeyValueBackend` | `getString(key: String): String?`、`putString(key: String, value: String?)` | 由后端实现决定；生产实现为 `SharedPreferences.apply()`，单测注入内存实现 | 保留作为 Store 的可测键值边界 |
| `ui.vod.VodPlaybackCoordinator` | `internal class VodPlaybackCoordinator(context, work: VodWorkSummary, ordered: List<VodEpisode>, seasonNumber, seasonAirYear, verifiedAliases, playableIndex, playerManager, positionProvider: () -> Long, durationProvider: () -> Long?, offlineProvider: () -> Boolean, callbacks, clockMs = SystemClock.elapsedRealtime(), logSink, clickAtMs)`；持有 `VodLocalLibraryStore`、`VodPlaybackFailoverController`；现有 `startEpisode(index, startPositionMs)`、`saveProgress(positionMs)`、`onReady()`、`onSeekStarted()`、`onSeekCompleted()`、`onEnded()`、`onHostStopped()` | 主线程为主；`lookupExecutor` 为三条后台解析线程；`mainHandler` 回主线程 | 唯一恢复位置裁决入口，承载会话级内存快照与提交决策；`startEpisode` 现直接调用 `findProgress(work.workId)`，`saveProgress` 现直接调用 `recordWatchProgress` |
| `domain.vod.VodSessionController` | `VodSessionController(candidates, sessionGeneration, clockMs, rateLimitCooldownMs)`；持有 `var resumePositionMs: Long? private set`、`notePosition(positionMs)`、`initial(startPositionMs)`、`switchTo(url)`、`onLineFailure`、`onForbidden`、`onRateLimited`、`onReResolveResult`、`onEnded`、`Decision.PlayLine(startPositionMs, ...)`；`companion clampResumePosition(positionMs, durationMs: Long?)` | 纯 Kotlin、无线程约束，由 `PlayerManager` 在主线程调用 | 已承担同集换源/自动故障切源时的会话续播位置，复用而不另建位置管理器 |
| `player.PlayerManager` | `fun playVod(ref: VodEpisodeRef, resolver: VodSourceResolver, startPositionMs: Long? = null)`；私有 `prepareVod(url, startPositionMs, isRetry)` 先归一 `C.TIME_UNSET` 与 `C.TIME_END_OF_SOURCE` 为 null，再执行 `VodSessionController.clampResumePosition` 与 `setMediaSource(mediaSource, position)` + `prepare()`；`handleVodPlaybackError` 仅在 `vodCurrentLineReady` 或 `currentPosition > 0` 时 `notePosition` | 主线程播控，`vodResolutionExecutor` 异步解析后回主线程 | 只在准备阶段被动接收起播位置，禁止反向读取 Store、禁止在 `STATE_READY` 后二次 seek |
| `domain.vod.ui.VodUpNextCountdownPolicy` | `evaluate(hasNextEpisode, durationMs, positionMs, isNormalPlaying, isScrubbing, isEnded, autoAdvanceCancelled, entryDismissed, previousState)` → `VodUpNextState(phase, remainingSeconds, progress, shouldAutoAdvance)`；`revealWindowMs` 按片长分段露出，临尾 10 秒倒计时；`computeLiftTranslationY` 处理底栏避让 | 纯 Kotlin 无副作用 | 已看完条目的下一集入口与自动连播直接复用，不另造连播策略 |
| `domain.vod.VodCrossSiteMatcher` | `match(request: VodCrossSiteRequest, candidates: List<VodCrossSiteCandidate<T>>)` → `VodCrossSiteMatchResult`；硬条件为规范化片名与可信年份，并校验媒体类型、季集、版本标记与 `selectedSources` 唯一性；多来源返回 `AMBIGUOUS` 且 `selected` 为空 | 纯 Kotlin 无网络、无 Android 依赖 | 原站点不可用时的唯一严格匹配裁决器，禁止静默选首条 |
| `ui.vod.VodPlayerActivity` | 承载 `VodPlaybackCoordinator` 与 `MobilePlayerChromeController`；250 ms `PROGRESS_TICK_MS` 循环读取 `exo.currentPosition` / `duration` 并派发 `VodPlaybackEvent.Progress`；`onPause()` 仅释放手势，`onStop()` 与 `onDestroy()` 均调用 `coordinator.onHostStopped()`；返回键由 `VodBackStackPolicy.resolve` 处理；未覆写 `dispatchKeyEvent` | Activity 主线程 | 仅转发采样与生命周期事件、触发 flush；不持有持久化协程作用域，不直接写盘 |
| TV 与手机端 VOD 入口 | TV 端 `ui.MainBrowseFragment` 的 `TvAction.VOD` 打开 `ui.vod.VodCatalogActivity`（顶栏含标题、搜索、设置与 `vodCategoryTabs`）；手机端 `ui.mobile.MobileMainActivity` 的 `PAGE_VOD` 页由 `ui.vod.VodCatalogPaneController` 承载（含内联分类栏、搜索与设置；横屏时复用 `hsvHomeVodSubtabs`）；详情页 `ui.vod.VodDetailActivity` 展示进度与剧集抽屉 | 主线程 UI，列表/详情解析在 `Dispatchers.IO` | 历史入口挂载点：TV 端 `VodCatalogActivity` 顶栏，手机端 `VodCatalogPaneController` 顶栏 |

### 1.2 评审假设与真实契约偏差

| 评审表述 | 仓库现状 | 本页对齐方式 |
| --- | --- | --- |
| `VodResumeTracker` 作为独立状态模块 | 仓库不存在该类；同集位置已由 `VodSessionController.resumePositionMs` 与 `notePosition` 维护 | 不新增 `VodResumeTracker` 类，见下一节抽象收敛结论 |
| `VodWatchHistoryEntry` 为待建模型 | 现存 `VodLocalWatchHistory(workId, seasonNumber, episodeNumber, positionMs, updatedAt)`，仅存逻辑键与毫秒进度，无时长、标题、海报、完成态与版本 | 以新增单键 JSON 契约取代分隔文本存储；旧键无损迁移 |
| `PlayerManager` 在 `STATE_READY` 参与恢复 seek | 实际在 `prepareVod` 阶段通过 `setMediaSource(mediaSource, position)` 注入，`STATE_READY` 仅用于门控有效位置采样 | 固化现有职责，禁止新增 `STATE_READY` 二次 seek |
| `VodPlayerActivity` 自行处理返回键与 D-Pad | 返回键走 `VodBackStackPolicy`，未覆写 `dispatchKeyEvent`；播放器控制条与按键由 `MobilePlayerChromeController` 接管 | 续播胶囊只消费自身动作按钮焦点，不改变全局按键分发 |
| 历史页与续播提示条已存在 | 现仅在 `VodCatalogPaneController` 与 `VodDetailActivity` 展示 `findProgress` 进度；无独立历史页，也无续播胶囊 | 规划新增历史页与轻量胶囊，并明确为未实现 |
| 电影的 `seasonNumber` 与 `episodeNumber` 为 `0/0` | `VodDetailActivity.openPlayer` 默认 `activeSeasonNumber = 1`，`VodPlaybackCoordinator.startEpisode` 的集号回退为 `index + 1`，单集电影实际为 `1/1`；`VodLocalWatchHistory` 仅校验 `seasonNumber >= 0` 且 `episodeNumber >= 1` | 电影固定规范为 `seasonNumber = 1, episodeNumber = 1`，由 `VodResumePolicy` 校验不变量 |
| `VodKeyValueBackend` 支持同步 `commit()` | 现仅有 `getString` 与 `putString`，生产实现为 `SharedPreferences.edit().apply()`；`PlayerManager` 也未暴露 `resumePositionMs` 读取接口 | 扩展可选同步落盘语义与只读位置访问器，见第 4.2 节与第 5.1 节 |

### 1.3 抽象收敛：不新增 `VodResumeTracker`

`VodSessionController` 已在同一播放会话内持有 `resumePositionMs`，并在 `initial`、`switchTo`、`onRateLimited`、`onReResolveResult`、`advanceOrFatal` 中统一输出 `Decision.PlayLine(startPositionMs)`；`PlayerManager` 的 `prepareVod` 与错误处理已基于此完成夹紧与位置采样。再建 `VodResumeTracker` 会与 `resumePositionMs` 形成双写源，增加同集换源时新旧位置竞争的风险。

因此本方案只引入两类无状态或单会话内职责的轻量组件，不拆出薄壳类：

1. 纯 Kotlin 策略对象 `VodResumePolicy`：集中主键生成、阈值判定、完成判定、LRU 淘汰、恢复守卫判定与 JSON 编解码，全部可 JVM 单测。
2. `VodPlaybackCoordinator` 内的会话内存快照 `ProgressSample` 与 `CommitIntent` 状态：复用 `positionProvider`、`durationProvider` 与 `VodSessionController.notePosition`，仅新增采样与防抖决策，不新增持久层或线程调度类。

### 1.4 源码契约核对补充表

| 核查项 | 仓库真实结论 | 对本方案的约束 |
| --- | --- | --- |
| `VodWorkSummary` 与详情/播放入口模型字段 | `VodWorkSummary` 提供 `siteKey`、`workId`、`categoryId`、`title`、`posterUrl`、`detailPageUrl`、`badgeText`、`subtitle`、`year`、`area`、`genres`、`tmdbRating`、`doubanRating`、`titleLogoUrl`，不含 `tmdbId` 与 `mediaType`；`VodWorkDetail` 另含 `synopsis`、`seasons`、`metaTags`、`verifiedAliases`、`sourcesState`，同样不含二者。`data.vod.VodDiscoveryItem` / `VodDiscoveryDetail` 另有 `canonicalId = "tmdb:<type>:<id>"`、`mediaType`、`tmdbId`、`doubanId`，`domain.vod.VodExternalId` 含 `tmdbId`、`doubanId`、`imdbId`、`verified` | `identity` 解析器落在纯 Kotlin `domain.vod.VodResumePolicy`，入参取 `(siteKey, workId, categoryId)` 及可选的 `tmdbId` / `VodCrossSiteMediaType`；TMDB 入口由 `VodCatalogPaneController` / `VodSearchActivity` 将 `VodDiscoveryItem.mediaType` 写入 `categoryId`、`tmdbId` 写入 `workId`、`siteKey` 固定为 `"tmdb"`，据此还原 `tmdb:movie:<id>` 或 `tmdb:tv:<id>`；非 TMDB 入口生成 `site:<siteKey>:<workId>` |
| 旧 `workId` 格式与电影季集值 | `VodLocalWatchHistory.workId` 在 `VodCatalogPaneController.resolvePrimaryPlayTarget`、`VodSearchActivity`、`VodDetailActivity.resolvePrimaryEpisode` 与 `VodPlaybackCoordinator.startEpisode` 中均为不含 `siteKey:` 前缀的裸逻辑键：TMDB 发现链路用纯数字 `tmdbId`，站点加载器用站点 ID，单测样例使用 `"tmdb:tv:101"` / `"tmdb:movie:202"`。电影经 `VodDetailActivity.openPlayer` 传 `activeSeasonNumber = 1`，`VodPlaybackCoordinator.startEpisode` 的集号回退为 `index + 1`，即 `1/1` | 迁移不伪造 `site:` 前缀，裸键归入 `legacy:<workId>`；电影键规范固化为 `1/1`，与 `VodLocalWatchHistory` 不变量和既有调用方一致 |
| `VodLocalLibraryStore` 实例化与 `clearAll()` | `VodHostWiring.localLibraryStore(context)` 以 `@Volatile` 字段加同步双重检查锁构造 `VodLocalLibraryStore(context.applicationContext)`，三个现有业务调用方均经此入口；`clearAll()` 同时移除 `vod_favorites_v1` 与 `vod_watch_history_v1` | 沿用进程级单例并补齐 Store 内 `Mutex`、内存快照与水合门控；历史页清空必须走新增 `clearWatchHistory()`，不得复用 `clearAll()` |
| `VodPlaybackCoordinator` 与会话位置接口 | `VodSessionController.resumePositionMs` 为 `var ... private set`，仅 `PlayerManager` 在 `switchVodLine` 与错误处理中调用 `notePosition` 并在重试时读取；`PlayerManager` 现仅暴露 `currentVodLines()`、`currentVodLineIndex()` 与 `currentVodPageUrl()`，Coordinator 没有读取 `resumePositionMs` 的接口 | 新增 `PlayerManager.currentVodResumePositionMs()` 只读访问器与 `noteVodPosition(positionMs)` 受世代保护的写入口，使同集换源位置由 `VodSessionController` 单源提供，消除与 Store 的双源歧义 |
| `VodKeyValueBackend` 与跨站候选发现 | `VodKeyValueBackend` 仅有 `getString(key)` / `putString(key, value)`，生产后端用 `SharedPreferences.apply()`，无同步 `commit()`；仓库已有 `data.vod.VodWorkCandidateResolver`（按 `VodWorkLookupRequest` 反查三站、含 `stageBTimeoutMs` 与在途去重/取消）、`domain.vod.VodCrossSiteMatcher` 与 `domain.vod.ui.VodMultiSiteUiPolicy` | 扩展可选 `commit(key, value): Boolean` 供 IO 串行队列同步落盘；P4 复用 `VodWorkCandidateResolver` 与 `VodCrossSiteMatcher`，仅在其上定义轻量 `VodCrossSiteCandidateProvider` 接口与确认弹窗状态机 |

## 2. 数据模型与持久化契约

### 2.1 主键与历史条目模型

```kotlin
data class VodResumeKey(
    val identity: String,       // tmdb:movie:<id> / tmdb:tv:<id> / site:<siteKey>:<workId> / legacy:<workId>
    val seasonNumber: Int,      // 电影固定为 1，剧集从 1 起，特别季可为 0
    val episodeNumber: Int,     // 从 1 起，电影固定为 1
)

data class VodWatchHistoryEntry(
    val key: VodResumeKey,
    val title: String,
    val posterUrl: String?,
    val episodeName: String?,
    val lastPositionMs: Long?,
    val durationMs: Long?,
    val completed: Boolean,
    val lastWatchedAt: Long,
    val originSiteKey: String?,
    val mediaType: VodCrossSiteMediaType? = null, // 非易失轻量元数据，供跨站匹配还原
    val year: Int? = null,                        // 非易失轻量元数据，供跨站匹配还原
    val originWorkId: String? = null,             // 原站逻辑定位提示，非身份主键、非 URL
)
```

不变量如下：

- `lastPositionMs = null` 表示历史条目保留但当前无有效续播点，包括已完成、用户主动拖动到 `0` 秒或点击「从头播放」；历史页排序与展示不受影响。
- `durationMs = null` 表示片源时长未知；此时禁止用任何哨兵值替代，禁止做时长减法与比例判定，直接复用 `VodSessionController.clampResumePosition` 的 null 语义。
- `completed = true` 时 `lastPositionMs` 必须为 `null`；`completed = false` 且 `lastPositionMs != null` 时该值非负，且在有 durations 时不超过 `durationMs`。
- `title`、`posterUrl`、`episodeName` 为展示快照，只用于历史页渲染与跨站恢复消歧，不参与身份唯一性判定，也不参与 `VodCrossSiteMatcher` 的自动匹配条件。
- `identity` 共四类命名空间：`tmdb:movie:<id>` 与 `tmdb:tv:<id>` 为 TMDB 锚定主键；`site:<siteKey>:<workId>` 为非 TMDB 作品的站点主键；`legacy:<workId>` 仅用于旧版 `v1` 记录迁移后的兼容展示与续播，不与在线站点主键互相推断。
- 电影键规范：`tmdb:movie:<id>` 固定 `seasonNumber = 1, episodeNumber = 1`，与当前 `VodDetailActivity.openPlayer` 及 `VodPlaybackCoordinator.startEpisode` 的实际值一致；`VodResumePolicy` 校验不变量拒绝电影的其他季集值，迁移遇到历史 `0/0` 时归一为 `1/1`。
- `VodResumePolicy.resolveIdentity(siteKey, workId, categoryId, tmdbId?, mediaType?)` 位于 `domain.vod` 纯 Kotlin 层：`siteKey == "tmdb"` 且能确认 `movie` / `tv` 时生成 `tmdb:<mediaType>:<数字 id>`，否则生成 `site:<siteKey>:<workId>`；`categoryId` 为 `"movie"` 映射 `MOVIE`，其余映射 `TV`，与 `VodDetailActivity.resolveMediaType` 一致。
- `mediaType`、`year`、`originWorkId` 仅在来源可信且非易失时写入，作为展示与跨站恢复提示；三者均不参与 `VodResumeKey` 唯一性判定，`originWorkId` 严禁写入 URL、查询串、凭据、`sourceId` 或 `episodeId`。

### 2.2 时间字段口径

只保留单一 `lastWatchedAt`（毫秒 Unix 时间戳，由注入时钟产生），不拆分为 `createdAt` 与 `updatedAt`：单端零账号本地场景下没有多端同步、最近播放入口与其他排序维度，两个时间字段会重复写入且易产生排序口径分歧。历史页按 `lastWatchedAt` 倒序展示；每次有效采样提交、完成标记与从头播放重置均刷新 `lastWatchedAt`。旧版 `updatedAt` 在迁移时直接映射为 `lastWatchedAt`。

### 2.3 单键 JSON 与版本兼容

持久化沿用 `VodLocalLibraryStore` 与 `VodKeyValueBackend`，在独立新键 `vod_watch_history_v2` 中保存单个 UTF-8 JSON 对象：

```json
{
  "schemaVersion": 2,
  "entries": [
    {
      "key": { "identity": "tmdb:tv:1399", "seasonNumber": 1, "episodeNumber": 1 },
      "title": "示例剧集",
      "posterUrl": "https://image.tmdb.org/t/p/w342/example.jpg",
      "episodeName": "第 1 集",
      "lastPositionMs": 642000,
      "durationMs": 3300000,
      "completed": false,
      "lastWatchedAt": 1766659200000,
      "originSiteKey": "ikanbot",
      "mediaType": "TV",
      "year": 2011,
      "originWorkId": null
    }
  ]
}
```

- `schemaVersion` 为整数；读取时未知顶层字段与未知条目字段一律忽略，不抛错、不回写删除，保证向前兼容。
- `schemaVersion > 2` 时触发会话级只读熔断：Store 置 `readOnlyDegraded = true`，内存快照进入 `ReadOnlyDegraded` 状态，仅按已知字段降级解析用于展示；**硬约束是阻断本次进程运行期间所有对 `vod_watch_history_v2` 的写回**，包括进度提交、完成标记、单条删除、清空全部与迁移写入，下一次正常播放提交也不得覆写高版本数据。该熔断只在进程重启后重新评估。
- `schemaVersion < 2` 或新键缺失时执行一次性无损迁移：读取旧 `vod_watch_history_v1` 的 `workId` / `seasonNumber` / `episodeNumber` / `positionMs` / `updatedAt`。旧 `workId` 的真实格式为不带 `siteKey:` 前缀的裸逻辑键（TMDB 发现链路写入纯数字 `tmdbId`，各站点加载器写入站点 ID，单测样例使用 `"tmdb:<mediaType>:<id>"`），因此迁移主键映射为：命中 `tmdb:(movie|tv):[1-9]\d*$` 时归入 `tmdb:<mediaType>:<id>`，其余一律归入 `legacy:<workId>` 并仅作兼容展示与续播，不伪造 `site:` 前缀、不猜测裸数字的媒体类型；电影季集归一为 `1/1`；`durationMs` 置 null、`completed` 置 false、`lastWatchedAt = updatedAt`、`originWorkId = null`。旧 `v1` 与收藏键 `vod_favorites_v1` 均只保存 `workId` 与时间戳、不保存标题；迁移时先用收藏快照确认作品存在并作为查询提示，再从 `VodCatalogSnapshotStore` 缓存的 `VodWorkSummary` 按 `workId` 回填 `title`、`posterUrl`、`year` 与 `mediaType`，仍缺失则 `title = ""`，由历史页 UI 使用兜底展示文案。迁移成功写入新键后保留旧 `v1` 键不删除，以便回滚或双版本共存。
- 防清空复活：`clearWatchHistory()` 必须向 `vod_watch_history_v2` 写入空壳 `{"schemaVersion":2,"entries":[]}`，并移除旧 `vod_watch_history_v1` 键；禁止通过删除 `vod_watch_history_v2` 键表达清空，否则下次启动会因新键缺失再次触发 `v1` 迁移。兼容桥接 `clearAll()` 同样只写入空壳而不删新键，再额外移除 `vod_favorites_v1`。
- JSON 损坏、字段类型非法、条目不通过不变量校验时跳过坏条目并保留其余条目；整段不可解析时返回空历史而不清空旧键，待下一次有效提交覆盖。

### 2.4 不持久化字段

严格不落盘 `sourceId`、`episodeId`、`playPageUrl`、候选线路 URL、请求头、签名参数与任何凭据；`originSiteKey` 仅记录站点标识，用于恢复链路优先解析原站点，不作为身份主键；`originWorkId` 仅作为非易失逻辑定位提示，不得包含可失效的播放页或集标识。

## 3. 采样与落盘解耦

### 3.1 内存快照与持久化意图

```kotlin
data class ProgressSample(
    val key: VodResumeKey,
    val positionMs: Long,
    val durationMs: Long?,
    val playbackReady: Boolean,       // 有效起播门禁：决定可建/更新历史与刷新 lastWatchedAt
    val meetsResumeThreshold: Boolean, // 15 秒片头阈值：决定普通采样可写非空 lastPositionMs
    val scrubbing: Boolean,
    val sessionGeneration: Long,
)

data class CommitIntent(
    val key: VodResumeKey,
    val lastPositionMs: Long?,
    val durationMs: Long?,
    val completed: Boolean,
    val flushNow: Boolean,     // 边界事件强制立即提交
    val epoch: Long,           // 产生时的 Store clearEpoch
    val sessionGeneration: Long,
    val reason: String,
)
```

`VodPlayerActivity` 的 250 ms 定时循环只更新内存 `ProgressSample`，不触发磁盘写入；持久化意图由 2 秒防抖检查与边界事件产生。正常播放期间，仅当当前有效位置相对上次已提交位置变化达到实质性增量（默认 2 秒）时才生成 `CommitIntent`，位置未实质变化不落盘。磁盘实际写入频率始终低于或等于采样频率，二者不得等同。

`CommitIntent.epoch` 在意图产生时从 Store 读取当前 `clearEpoch`；单条删除由 Store 维护按 `VodResumeKey` 索引的 `deleteRevision`，串行队列合并意图时执行第 4.2 节的纪元校验，晚到的旧提交一律丢弃。

### 3.2 全事件状态矩阵

| 事件 | 内存样本动作 | 提交意图与落盘策略 | 幂等与并发保护 |
| --- | --- | --- | --- |
| 正常播放（250 ms 采样） | 读取 `positionProvider()` 与 `durationProvider()`，仅在首帧与 `STATE_READY` 后且 `isNormalPlaying` 时标记 `playbackReady = true`；再按 15 秒片头阈值标记 `meetsResumeThreshold` | 每 2 秒检查一次；仅当 `playbackReady = true` 且 `meetsResumeThreshold = true`、有效增量达到 2 秒时生成普通 `CommitIntent`，走防抖提交；首次观看小于 15 秒但 `playbackReady = true` 时创建条目并写入 `lastPositionMs = null`、刷新 `lastWatchedAt`，不覆盖已有更靠后的续播点 | 同一 `sessionGeneration` 内旧样本不得覆盖新样本 |
| Seek 开始 | 置 `scrubbing = true`，暂停旧样本提交 | 严禁落盘 Seek 前旧位置；取消待执行的防抖任务 | `onSeekStarted` 只影响当前会话 |
| Seek 完成 | 置 `scrubbing = false`，读取并更新新落点样本，按有效起播门禁校验 | 确认新落点后生成 `flushNow` 意图提交；暂停态下 Seek 完成只需已通过有效起播门禁 `playbackReady = true` 即可提交新落点，不要求 `isNormalPlaying = true`；用户主动 Seek 落点小于 15 秒（含 1–5 秒与 `0` 秒）视为重置，清空 `lastPositionMs = null` 并保留历史条目、刷新 `lastWatchedAt`；落点不小于 15 秒时写入该落点 | 以确认后的新位置作为唯一基准 |
| 同集换源 / 自动故障切源 | 有效采样经 `PlayerManager.noteVodPosition(positionMs)` 同步给 `VodSessionController.notePosition`；换源时 Coordinator 通过 `PlayerManager.currentVodResumePositionMs()` 读取同一会话位置 | 不回读磁盘旧值；以 `sessionGeneration` 匹配的 `resumePositionMs` 为唯一有效位置生成 `PlayLine.startPositionMs` 并检查点提交，缺失时回退当前 `ProgressSample` 有效位置 | 会话世代校验，禁止用连接阶段 `0` 或旧世代位置覆盖 |
| 切集 | 先提交旧集终态（有效位置或完成态） | `flushNow` 落盘旧集后，再初始化新集会话与 `ProgressSample`；新集 `startEpisode` 按四级优先级裁决起播位置 | 切集世代递增，旧集迟到回调丢弃 |
| `onPause` | 冻结当前有效样本快照；**不停止 250 ms 采样 tick**，采样随播放器活跃状态持续驱动 | 强制提交最新有效位置；进入画中画（PiP）时 `onPause` 触发但视频继续播放，本次只做一次检查点提交，不中止后续 250 ms 采样与 2 秒防抖 | 与上次已提交状态一致时跳过写盘 |
| `onStop` | 读取最新有效样本 | 幂等补偿性提交；与上次已成功提交状态一致时不重复写盘，不新建磁盘写入 | `onStop` 与 `onDestroy` 经同一幂等入口 |
| `STATE_ENDED` | 冻结最终位置与时长 | 完成有效性校验通过后生成 `completed = true`、`lastPositionMs = null` 的终态提交；校验不通过只保留原续播点 | 禁止盲信 `STATE_ENDED` 一律标完成，见第 6 节 |
| 历史页单条删除 / 清空 | Store 递增 `deleteRevision` 或 `clearEpoch` | 单条删除按 key 更新修订号；清空调用 `clearWatchHistory()` 并写空壳，不触碰收藏 | 晚到 `CommitIntent` 按第 4.2 节纪元校验丢弃 |

### 3.3 有效起播门禁与片头忽略阈值

- 有效起播门禁（`playbackReady`）：已渲染首帧、播放器进入 `STATE_READY`、当前线路非连接阶段、`isNormalPlaying = true`、样本位置非负且时长已知为正或明确未知。它决定本次会话是否可以创建/更新历史条目与刷新 `lastWatchedAt`；连接阶段 `currentPosition` 恒为 `0`，不得覆盖已保存的续播点，沿用 `PlayerManager` 既有 `vodCurrentLineReady` 门控。暂停态 Seek 完成沿用已获得的 `playbackReady`，不重新要求 `isNormalPlaying = true`。
- 15 秒片头阈值（`meetsResumeThreshold`）：仅在普通播放采样中生效，有效位置小于 15 秒且未完成时不写非空 `lastPositionMs`，不清空既有更靠后的续播位；首次观看时仍创建条目并刷新 `lastWatchedAt`。用户主动 Seek 落点小于 15 秒时按第 3.2 节视为重置并清空 `lastPositionMs`，与普通采样保护规则区分。该阈值与完成判定的比例阈值分别独立配置。
- 有效起播门禁未通过就因报错或用户退出时，不写历史、不刷新排序，避免失败起播污染历史页。

## 4. 异步作用域与串行写入

### 4.1 作用域上移

移除「在 `VodPlayerActivity` 创建 `ioScope` 并在 `onDestroy` 取消」的设计。`VodLocalLibraryStore` 持有应用级 `CoroutineScope(SupervisorJob() + Dispatchers.IO)`（与 `context.applicationContext` 生命周期一致），只在真实进程结束或 Store 显式释放时清理；`VodPlayerActivity.onStop` 与 `onDestroy` 只负责触发一次幂等 flush，不取消未完成写入，避免截断最后一次落盘。

进程级共享边界固定：`VodHostWiring.localLibraryStore(context)` 已通过 `@Volatile` 字段加同步双重检查锁持有进程级 `VodLocalLibraryStore` 单例，Store 自身需补入唯一的 `Mutex`、内存快照与水合门控。`VodPlaybackCoordinator`、`VodCatalogPaneController`、`VodDetailActivity` 与历史页统一通过 `VodHostWiring.localLibraryStore(context.applicationContext)` 获取或注入同一实例，禁止在 Activity、Controller 或历史页内另行构造 Store；纯 JVM 单测可注入 `VodKeyValueBackend` 构造隔离实例。由此保证跨页面共享同一内存快照与同一串行写入队列。

Store 内存快照的加载状态定义为枚举 `VodStoreLoadState`：`Uninitialized`（尚未触发磁盘加载）、`Loading`（首次磁盘反序列化与迁移进行中）、`Ready`（快照可用且可写）、`ReadOnlyDegraded`（检测到 `schemaVersion > 2`，仅内存降级只读展示，禁止全部写回）。

分层边界固定为：Activity 仅转发采样与生命周期事件、触发 flush；`VodPlaybackCoordinator` 管理会话、内存快照、四级恢复裁决与提交决策；`VodLocalLibraryStore` 负责 JSON 编解码、串行落盘与容量淘汰。

### 4.2 单写入队列

Store 内部使用单个 `Mutex`（或单消费者 `Channel` / `Dispatchers.IO.limitedParallelism(1)`）串行化所有读写，每次实际落盘都从最新内存快照序列化当前全量条目，而不是按事件逐条追加写。由此从机制上杜绝并发提交导致旧位置覆盖新位置。所有 `SharedPreferences` 读写与 JSON 编解码只在 `Dispatchers.IO` 执行，主线程只通过不可变快照与挂起提交接口交互。

- 删除与清空纪元防护：Store 维护单调递增的 `clearEpoch` 与按 `VodResumeKey` 索引的 `deleteRevision`。串行队列合并 `CommitIntent` 时，凡 `intent.epoch < currentClearEpoch` 或目标 key 已命中更高 `deleteRevision` 的旧提交一律丢弃；若删除的是当前正在播放的 key，抑制该 key 的旧提交直至当前会话产生新的有效播放样本或新会话开始，避免重新写回已删除条目。历史页清空必须调用 `clearWatchHistory()`；严禁复用会同时删除收藏的 `clearAll()`。
- 写穿内存缓存：有效提交先在 `Mutex` 保护下同步更新内存全量快照，再向 `Dispatchers.IO` 串行队列投递落盘任务并合并待写快照。播放页返回详情页或历史页时读取同一内存快照，无需等待异步落盘即可见最新进度；若落盘失败，保留内存态并等待下一次成功提交或冷启动重新水合。
- 冷启动首次水合门控：Store 初始化时在 `Dispatchers.IO` 触发一次磁盘加载（含 `v1 -> v2` 迁移）并发布水合完成信号，状态由 `Uninitialized` 经 `Loading` 进入 `Ready` 或 `ReadOnlyDegraded`；首次 `loadWatchHistory` / `findProgress` 通过挂起 `awaitHydration()` 等待水合就绪，禁止用未水合的空内存缓存误判为无历史。只阻塞首次读取，后续读取直接命中写穿内存快照。
- 同步提交与失败可观测：扩展 `VodKeyValueBackend` 可选方法 `commit(key, value): Boolean`，生产实现使用 `SharedPreferences.edit().commit()` 并仅在 `Dispatchers.IO` 调用，单测内存后端实现相同签名；常规 2 秒防抖与边界 flush（`onPause`、`onStop`、切集、换源、清空）均在 IO 串行队列中调用同步 `commit()` 后再确认已落盘。`commit()` 返回 false 或抛异常时记录含 key、epoch 与原因的警告日志，保留写穿内存快照，下一次有效提交或边界事件重试并保留待写脏标记，不静默吞错。

## 5. 恢复位置唯一裁决

### 5.1 四级优先级

`VodPlaybackCoordinator` 是起播恢复位置的唯一裁决入口，`startEpisode(index, startPositionMs)` 按以下固定优先级求值：

1. 用户明确指定的起播位置，包括「从头播放」（`0L`）与点击历史记录时携带的指定时间戳。
2. 当前播放会话显式持有或传入的有效位置，涵盖同集换源、同源重取与自动故障切源；经 `PlayerManager.currentVodResumePositionMs()` 读取当前 `sessionGeneration` 下的 `VodSessionController.resumePositionMs`，或取同次 `Decision.startPositionMs`，与 Coordinator 当前 `ProgressSample` 有效位置共用单一裁决顺序，不再从 Store 重复取同集位置。
3. 本地 Store 中该条目的有效续播位置：读取前必须经 `awaitHydration()` 等待 Store 进入 `Ready` 或 `ReadOnlyDegraded`，禁止拿 `Uninitialized` / `Loading` 的空缓存判断无历史；条件为 `lastPositionMs != null && !completed`，且通过 15 秒片头忽略阈值与 `VodSessionController.clampResumePosition` 时长夹紧。
4. 从 `0L` 开始。

裁决结果仅作为 `playVod` / `startVodPlayback` 的 `startPositionMs` 注入 `PlayerManager.prepareVod`。`PlayerManager` 禁止读取 `VodLocalLibraryStore`，禁止在 `STATE_READY` 后做二次 seek；缓冲重连、切换清晰度、屏幕旋转均沿用现有会话世代与加载世代守卫，不重复触发恢复 seek 或重复弹窗。

### 5.2 会话内提示守卫

续播提示胶囊的展示生命周期由会话内 `consumed` 布尔状态控制，仅存在于 `VodPlaybackCoordinator` 内存，不持久化。一次自动恢复成功后置 `consumed = true`；一次 `onSeekStarted` 只隐藏当前胶囊，不因该事件永久屏蔽本集后续会话的续播提示。切集、切会话或重新进入播放页时 `consumed` 复位。

## 6. 完成判定与异常结束防护

### 6.1 初始判定公式

采用评审公式作为初始策略并标注待真机校准。公式求值前先将采样位置经 `VodSessionController.clampResumePosition(positionMs, durationMs)` 夹紧到合法区间，再与下列规划常量联合判定：

| 规划常量 | 初始值 | 用途与校准说明 |
| --- | --- | --- |
| 完成比例阈值 | `0.95` | `positionMs >= durationMs * 0.95` 时视为接近片尾；待真机校准 |
| 临尾绝对阈值与最小片长 | `30_000L`、`600_000L` | 片长至少 10 分钟且剩余不超过 30 秒时视为接近片尾；待真机校准 |
| 有效播放时长累积 | `30_000L` | 同集实际有效播放累计至少 30 秒，防止起播瞬间的伪结束被误标完成；待真机校准 |
| 动态时长稳定容差 | `max(2_000L, durationMs * 0.02)` | 相邻样本片长变化在容差内才认为时长稳定；HLS 动态时长待真机校准 |
| 连续稳定样本数 | `3` | 连续 3 个 250 ms 采样满足时长稳定后才允许判完成；待真机校准 |

```kotlin
durationMs > 0L && positionMs > 0L &&
    (positionMs >= durationMs * 0.95 ||
        (durationMs >= 600_000L && durationMs - positionMs <= 30_000L))
```

公式仅在有效起播门禁通过、非 scrubbing、有效播放时长达到累积下限、片长连续稳定样本数达标、且事件来源具备完成有效性证据时求值；命中后提交 `completed = true`、`lastPositionMs = null`。接近结束但未命中完成公式时保持 `completed = false`，写入夹紧后的 `lastPositionMs` 并在历史页展示进度百分比；下一集入口仅在 `VodUpNextCountdownPolicy` 按自身窗口露出时提供，不因接近片尾强制置完成或自动跳集。

### 6.2 边界防护矩阵

| 边界 | 处理规则 |
| --- | --- |
| 用户主动拖动到片尾 | 允许命中完成公式，但仅当 `isNormalPlaying = true` 且 `scrubbing = false` 后完成；拖动过程中不提前标完成，避免误判 |
| 播放器异常报错退出 | 不因 `STATE_ENDED` 或错误事件标完成；按当前有效内存样本提交续播位置；无有效样本则不写盘 |
| 缓冲中意外终止 | 无 `STATE_READY` 新位置证据时不标完成；保留上一次有效样本或检查点位置，不写 `0` |
| `C.TIME_UNSET` 与 `C.TIME_END_OF_SOURCE` | 桥接层先归一为 `durationMs = null`，禁止做时长减法与 95% 比例判定；`clampResumePosition` 只夹到非负 |
| HLS 动态 `duration` 变化 | 完成判定始终使用本次采样同一时刻的 `positionMs` 与 `durationMs` 快照；若相邻样本 `durationMs` 变化超过合理容差，本轮不判完成，等待下一次稳定样本 |
| 坏源提前断流触发伪 `STATE_ENDED` | 必须同时满足有效起播门禁通过、有效播放时长达到第 6.1 节累积下限、片长连续稳定样本数达标，并且当前夹紧后位置确实满足第 6.1 节完成公式；任一条件不满足则不得标记 `completed = true`，保留当前续播点并仅记录检查点，交由既有 `VodPlaybackFailoverController` 判定是否切源。片中提前断流触发的伪 `STATE_ENDED` 一律按此降级处理 |

## 7. 作品身份与跨站恢复

### 7.1 身份分层与不持久化字段

- `identity`：由 `domain.vod.VodResumePolicy.resolveIdentity` 生成；TMDB 作品优先生成 `tmdb:movie:<id>` 或 `tmdb:tv:<id>`；非 TMDB 来源或无可靠外部 ID 时降级为 `site:<siteKey>:<workId>`，其中 `workId` 使用站点逻辑键并禁止包含 URL、查询串与凭据；旧版迁移记录使用 `legacy:<workId>` 兼容键，语义与生成规则见第 2.3 节。
- 集身份：`seasonNumber` 与 `episodeNumber` 与 `identity` 共同构成 `VodResumeKey`。
- 原播放来源：`originSiteKey` 仅用于恢复时优先尝试原站点解析，不参与主键。
- 非易失轻量提示：`mediaType` 与 `year` 仅存储已从 `VodWorkSummary` / `VodWorkDetail` 或 TMDB 详情确认的值，`originWorkId` 仅存储原站逻辑定位提示，三者均供跨站匹配构造 `VodCrossSiteRequest`，不参与身份唯一性判定。
- 不持久化 `sourceId`、`episodeId`、`playPageUrl` 与候选媒体 URL；直链过期后由 `VodEpisodeRef` 重新解析，身份不随线路变化。

### 7.2 历史恢复链路

1. 依据 `identity` 与 `VodCrossSiteMatcher` 所要求的标题、年份、`mediaType`、季集与版本等元数据恢复作品详情与剧集列表；TMDB 条目优先通过 TMDB 元数据恢复。
2. 在 `originSiteKey` 上解析当前集可用来源；可用则按四级优先级裁决起播位置并提示「已从 MM:SS 继续播放」。
3. 原站点不可用或下线时，跨站恢复仅适用于 `tmdb:<mediaType>:<id>` 锚定条目，因为只有该类条目可从 TMDB 元数据还原可信年份与 `mediaType` 以构造合规 `VodCrossSiteRequest`；以经过验证的标题、可信年份、作品类型、季集与版本标记构造请求，调用 `VodCrossSiteMatcher.match` 寻找其他来源，仅当返回 `EXACT_MATCH` 且 `selectedSources` 唯一严格匹配、候选得分为精确一致且无歧义候选时，弹窗请用户确认切换，禁止静默切源。
4. 非 TMDB 条目（`site:` 与 `legacy:`）在原站不可用时直接保留历史条目并提示无法自动恢复，不猜测年份或媒体类型，不擅自扩张历史模型字段。TMDB 条目匹配返回 `AMBIGUOUS`、`NOT_FOUND` 或 `INSUFFICIENT_METADATA` 时同样保留历史条目并提示无法自动恢复，不猜测来源、不自动选首条。

P4 跨站候选发现边界：复用 `data.vod.VodWorkCandidateResolver`（按 `VodWorkLookupRequest` 反查已启用站点，自带 `stageBTimeoutMs`、在途去重与取消）与 `domain.vod.VodCrossSiteMatcher` / `domain.vod.ui.VodMultiSiteUiPolicy`，仅在其上定义轻量 `VodCrossSiteCandidateProvider` 接口承载候选发现、超时、按 `(siteKey, workId)` 去重与协程取消；交互状态机为 `Idle → Searching → ConfirmRequired → Switching → Retained / Failed`，只有用户在 `ConfirmRequired` 弹窗确认后才进入 `Switching` 并保留原续播位置，取消或超时统一回到 `Retained` 并保留历史条目。

## 8. 从头播放、consumed 与双端交互

### 8.1 从头播放语义

拖动到 `0` 秒或点击「从头播放」保留观看历史条目，仅将 `lastPositionMs` 置为 `null`、`completed` 置为 `false`，并刷新 `lastWatchedAt`；随后按真实播放重新累计进度与完成态，不因一次归零删除历史。

`consumed` 严格限定为当前播放会话内续播提示胶囊的展示生命周期，不持久化；一次 `onSeekStarted` 不永久屏蔽该集后续会话的提示。

### 8.2 历史入口与已看完条目交互

- TV 端历史入口挂在 `VodCatalogActivity` 顶栏，与搜索、设置并列；手机端历史入口挂在 `VodCatalogPaneController` 顶栏，与搜索、设置并列。入口可见性沿用 `VodDiscoveryEntryState` 的既有门禁。
- 历史页按 `lastWatchedAt` 倒序展示海报、标题、集数、进度条或时间；点击直达续播，支持单条删除与清空全部（清空需二次确认）。单条删除更新该 key 的 `deleteRevision`，清空全部只调用 `clearWatchHistory()` 并写入空壳，不调用会同时清除收藏的 `clearAll()`。
- 已看完条目：若存在下一集则提供下一集入口，无下一集则提供本集从头播放；自动连播直接复用 `VodUpNextCountdownPolicy`，不重复实现倒计时与避让逻辑。

### 8.3 续播提示胶囊与 TV 端 D-Pad 焦点

自动恢复成功后展示轻量悬浮提示条「已从 MM:SS 继续播放 · [从头播放]」，3.5 秒后自动消失；手机端复用播放器顶部胶囊区样式，TV 端置于不与 `vodBufferCapsule` 冲突的顶部安全区。

- TV 端提示胶囊的文本容器不可聚焦，仅「从头播放」动作按钮可聚焦；胶囊出现时不默认抢焦点，播放器主控的左右快进/后退与 OK 暂停键保持原有行为，不被胶囊劫持。
- 焦点进入方式：胶囊展示期间，在播放器控制条可见时按 D-Pad 上键或使用显式快捷键（`菜单`键）进入胶囊「从头播放」按钮；胶囊出现时不默认抢焦点，也不拦截返回键与左右快进/后退键。
- 用户通过 D-Pad 主动移动到「从头播放」时，OK 键消费该按钮并触发归零；按钮获焦后暂停 3.5 秒自动消失倒计时，焦点离开按钮后恢复倒计时，胶囊消失后焦点归还至播放器主控或历史来源卡片。
- 历史页视觉分组卡片按 D-Pad 上下键在分组间移动、左右键在组内条目间移动；进入单条时详情焦点优先，删除与清空全部使用独立确认弹窗，返回键只退出确认弹窗或历史页，不触发播放器返回栈策略。

```mermaid
flowchart TD
    A["播放页采样 250 ms"] --> B{"有效起播门禁"}
    B -->|"未通过"| C["仅更新内存态"]
    B -->|"通过"| D["更新 ProgressSample 并同步 noteVodPosition"]
    D --> E{"15 秒阈值 / 2 秒检查或边界事件"}
    E -->|"普通增量"| F["生成 CommitIntent 防抖"]
    E -->|"Seek 完成 / 切集 / onPause / onStop / STATE_ENDED"| G["生成 flushNow 意图"]
    F --> H["Store 串行队列"]
    G --> H
    H --> I{"clearEpoch 与 deleteRevision 校验"}
    I -->|"过期意图"| J["丢弃"]
    I -->|"有效意图"| K["写穿内存快照并同步 commit 到单键 JSON"]
```

## 9. 容量淘汰与实施路线

### 9.1 淘汰与视觉分组

按 `(identity, seasonNumber, episodeNumber)` 去重，总上限 100 条，按 `lastWatchedAt` 倒序保留最近观看条目；不做整部剧合并淘汰，同一作品的不同集可共存。历史页提供按 `identity` 维度的视觉分组，展示作品海报、标题与组内最近一集进度，组内核对条目仍按 `lastWatchedAt` 倒序。并发提交下先合并内存全量快照再执行淘汰，保证淘汰后条目数不超过上限。

### 9.2 分阶段路线

| 路线 | 准入前置 | 纯 Kotlin 单元测试验收清单 | 真机 / 端到端验收点 |
| --- | --- | --- | --- |
| P0（模型、主键、编解码与 Store 兼容） | 本页通过人工审核 | `VodResumeKey` 生成与去重、TMDB 优先与站点降级、电影 `1/1` 不变量、单键 JSON 编解码、未知字段忽略、高版本会话级只读熔断阻断写回、进程级共享单例与多调用方并发、旧版分隔文本迁移 `siteKey` 对齐与标题兜底、`clearWatchHistory` 写空壳防清空复活且不影响收藏、损坏兜底、100 条 LRU 淘汰 | 旧版本安装数据升级后收藏与历史不丢失；坏数据不导致启动崩溃 |
| P1（采样与串行持久化） | P0 合入并通过 | `ProgressSample` 与 `CommitIntent` 分离、250 ms 采样不等同写盘、2 秒增量防抖、新看与主动 Seek 的 15 秒边界、暂停态 Seek 完成、切集先旧后新、PiP `onPause` 不停止 tick 且单次检查点、`onStop` 幂等、写穿内存快照与冷启动未水合门禁、删除/清空与晚到 `CommitIntent` 竞争、同步 `commit()` 失败日志与重试 | 连续快进与频繁切后台无旧位置回退；PiP 中进度继续累计；主线程无磁盘 IO 卡顿 |
| P2（自动恢复、完成判定与提示胶囊） | P1 合入并通过 | 四级恢复优先级与同集换源位置单源、电影 `episodeNumber` 不变量、完成公式各分支与规划常量、接近片尾未命中公式策略、`C.TIME_UNSET` 与动态时长、片中断流伪 `STATE_ENDED` 防护、`consumed` 会话生命周期、重连不重复 seek | 杀进程重启续播准确；换源与旋转不重复 seek；拖动到 `0` 后保留历史；提示胶囊按时消失 |
| P3（TV 与手机端历史页） | P2 合入并通过 | 按 `lastWatchedAt` 倒序、按 `identity` 视觉分组、单条删除与清空全部的状态归约及收藏保留 | TV 端 D-Pad 分组焦点流、胶囊获焦暂停倒计时与焦点归还、返回键不劫持；手机端顶栏入口与横竖屏布局 |
| P4（跨站降级与异常恢复） | P3 合入并通过 | `VodCrossSiteMatcher` 严格唯一匹配、歧义拒绝、非 TMDB 条目不强行跨站、不持久化易失效字段校验、候选去重取消与确认弹窗状态机 | 原站点下线时弹窗确认切源并保留续播位置；无唯一匹配时保留历史条目并提示 |

P0 兼容准出：为现有调用方保留兼容桥接方法 `findProgress(workId)`、`recordWatchProgress(workId, seasonNumber, episodeNumber, positionMs)`、`loadWatchHistory()` 与 `clearAll()`，覆盖 `VodCatalogPaneController.resolvePrimaryPlayTarget`、`VodDetailActivity.resolvePrimaryEpisode` 与 `VodPlaybackCoordinator.startEpisode` / `saveProgress`，内部转换为新 `VodResumeKey` 与 `VodWatchHistoryEntry` 读写；`clearAll()` 桥接为 `clearWatchHistory()` 加移除 `vod_favorites_v1`，不得删除 `vod_watch_history_v2` 键。桥接层标记为过渡接口，在后续阶段迁移调用方后再移除。P0 独立提交后必须通过全量现有编译与单测（含 `VodMetadataAndLibraryStoreTest`、`VodMultiSiteUiGuardTest`），不得因模型升级破坏既有调用方。

## 10. 八项开放问题裁决

| 序号 | 开放问题 | 裁决 | 理由 |
| --- | --- | --- | --- |
| 1 | 持久化载体与线程方案 | 复用 `VodLocalLibraryStore` 单键 JSON + `SharedPreferences` 单键提交 + 应用级 `Dispatchers.IO` 串行队列，不引入 Room / DataStore / 独立文件后端 | 与零账号轻量偏好现状一致，避免重型依赖与双写源 |
| 2 | 历史模型的时间字段 | 合并为单一 `lastWatchedAt` | 单端本地无多端同步与第二排序维度，避免 `updatedAt` 与 `lastWatchedAt` 口径分叉 |
| 3 | `VodResumeTracker` 是否独立成类 | 不新增；复用 `VodSessionController.resumePositionMs` 与 `ProgressSample` 会话快照 | 防止会话位置双写，符合控制抽象膨胀的约束 |
| 4 | 恢复位置裁决权 | `VodPlaybackCoordinator` 唯一裁决，`PlayerManager` 仅在准备阶段被动接收 | 与现有 `prepareVod` 契约一致，消除 `STATE_READY` 后二次 seek |
| 5 | 完成态与 `STATE_ENDED` 关系 | 完成公式加有效起播门禁、稳定时长与有效播放累积校验，不盲信 `STATE_ENDED` | 坏源提前断流会产生伪结束事件，避免误标完成清空续播点 |
| 6 | `siteVodId` 等易失效字段是否持久化 | 严格不持久化 `sourceId`、`episodeId`、`playPageUrl`；仅保留 `originSiteKey` 与可选非易失 `originWorkId`、`mediaType`、`year` 作为提示 | 直链与单集 ID 易失效，跨站恢复只覆盖 TMDB 锚定条目并走严格匹配与用户确认 |
| 7 | 「从头播放」与 `consumed` 语义 | 归零仅清空 `lastPositionMs` 并保留历史；`consumed` 仅管理当前会话胶囊展示，不持久化 | 不因单次操作丢失历史，也不因一次 Seek 永久屏蔽后续会话提示 |
| 8 | 淘汰粒度与连播复用 | 按单集 `(identity, seasonNumber, episodeNumber)` 去重、100 条上限，历史页按作品视觉分组；已看完条目复用 `VodUpNextCountdownPolicy` | 保留最近观看的单集恢复能力，同时避免重复实现下一集倒计时 |

> [!NOTE]
> 本页给出的 15 秒片头阈值、2 秒采样检查周期、3.5 秒胶囊时长与完成公式常量均为规划值；审核通过进入编码阶段时，须按[参数唯一权威]({{< relref "/docs/reference/parameters" >}})的口径登记并完成真机校准。

## 相关文档

- [VOD 播放链路]({{< relref "/docs/develop/player/vod-playback" >}})
- [VOD 交互]({{< relref "/docs/develop/ui/vod-interaction" >}})
- [VOD 数据与来源]({{< relref "/docs/develop/data/vod" >}})
- [VOD 测试策略]({{< relref "/docs/develop/testing/vod" >}})
- [规划中文档状态约定]({{< relref "/docs/develop/ui/danmaku" >}})
