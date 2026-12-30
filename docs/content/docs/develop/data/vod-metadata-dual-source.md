---
title: 双源元数据与 L2 渐进式加载
linkTitle: 双源元数据与 L2 渐进加载
description: TMDB 与豆瓣双源元数据编排、L2 渐进式加载、缓存分池、严格匹配、独立熔断、代理 HTTP 契约与 L1 本地缓存只读叠加的当前实现规格
weight: 32
params:
  doc_status: implemented
---

本页固定影视双源元数据（TMDB + 豆瓣）与 L2 渐进式加载的当前实现规格。页面覆盖协调层、槽位合并、缓存分池、严格匹配、独立熔断、代理 HTTP 契约、L1 本地缓存只读叠加与设置页连通性检测。作品与剧集模型见[点播数据架构]({{< relref "/docs/develop/data/vod" >}})，后台播放提供者见[点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})，界面交互见[点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})。

## 1. 范围与约束

双源元数据由以下职责单元组成：

| 单元 | 职责 |
|---|---|
| `TmdbMetadataClient` | 实现 `VodDiscoveryProvider`，提供 TMDB 规范身份、目录、搜索、详情、分季、视觉资产与 TMDB 评分。 |
| `VodMetadataCoordinator` | L2 编排、热/冷路径调度、单飞、槽位合并与世代隔离。 |
| `DoubanMetadataClient` | 实现 `DoubanMetadataGateway`，串联豆瓣传输、熔断、匹配、并发闸门与单飞。 |
| `ProxyDoubanTransport` | 访问代理 `GET /v1/search`、`GET /v1/subject/{douban_id}` 与 `GET /healthz`。 |
| `DoubanProxyJsonParser` | 解析代理 JSON、错误响应、`Cache-Control` 与 `Retry-After`。 |
| `DoubanMatcher` | 无状态 P1–P4 严格匹配、标题归一化、首季过滤与短词黑名单。 |
| `DoubanCircuitBreaker` | 独立于 TMDB 的熔断状态机与持久化退避。 |
| `VodMetadataDiskCache` | 目录、TMDB 详情与豆瓣详情三池磁盘缓存。 |
| `DoubanLinkIndex` | `vod_douban_links.json` 独立映射与负缓存索引。 |
| `VodCatalogDoubanCacheOverlay` | L1 本地豆瓣缓存只读叠加。 |
| `VodMetadataConfigStore` | TMDB 与豆瓣代理配置、熔断偏好存储入口与变更监听。 |

实现约束：

- 保持单 `app` 模块、Kotlin 与 View/XML/Leanback，不引入 Room、DataStore、Hilt/Dagger、Gson/Moshi、Jsoup 或其他新依赖。
- 不实现豆瓣直连、页面抓取或 Frodo 私有签名；公开仓库不保存任何豆瓣签名密钥。
- `DoubanTransport` 接口保留直连协议扩展点（例如未来的 `DirectDoubanTransport`），本版本未实现直连协议，仅提供 `ProxyDoubanTransport`。
- 不通过豆瓣拉取图片，豆瓣来源的 `posterUrl`、`backdropUrl`、`titleLogoUrl` 恒为 null。
- L1 不发起豆瓣网络请求，只读本地缓存。
- 不落盘 `metadata:merged` 合并快照，合并结果只在内存中由 `VodMetadataMerger.merge` 实时计算。
- 元数据请求不自动重试；失败时由熔断器决定短期冷却，不进行后台定时轮询。

## 2. 双源架构

```mermaid
flowchart TB
  subgraph UI["界面层 ui/vod"]
    L1["L1 目录<br/>VodCatalogPaneController"]
    L2["L2 详情<br/>VodDetailActivity"]
    SETTINGS["设置入口<br/>VodMetadataSettingsDialog / MobileSettingsActivity"]
  end

  subgraph COORD["协调层 data/vod"]
    MC["VodMetadataCoordinator<br/>热冷路径与槽位合并"]
    LINK["DoubanLinkIndex<br/>vod_douban_links.json"]
    OVERLAY["VodCatalogDoubanCacheOverlay<br/>L1 只读叠加"]
  end

  subgraph SOURCE["元数据源"]
    TMDB["TmdbMetadataClient<br/>VodDiscoveryProvider"]
    DC["DoubanMetadataClient<br/>DoubanMetadataGateway"]
  end

  subgraph DOUBAN["豆瓣适配"]
    MATCH["DoubanMatcher<br/>P1–P4"]
    CB["DoubanCircuitBreaker<br/>独立熔断"]
    PT["ProxyDoubanTransport<br/>同步 HTTP"]
    PARSER["DoubanProxyJsonParser<br/>org.json"]
  end

  subgraph CACHE["缓存与配置"]
    DISK["VodMetadataDiskCache<br/>三池 LRU"]
    CFG["VodMetadataConfigStore<br/>vod_metadata_config_prefs"]
    BREAKER_STORE["SharedPrefsDoubanBreakerStore<br/>vod_douban_breaker_prefs"]
  end

  L1 -->|"只读目录缓存"| OVERLAY
  OVERLAY --> LINK
  OVERLAY --> DISK
  L1 -->|"TMDB 目录发现"| TMDB
  L2 --> MC
  MC --> TMDB
  MC --> DC
  MC --> LINK
  MC --> DISK
  DC --> MATCH
  DC --> CB
  DC --> PT
  PT --> PARSER
  CB --> BREAKER_STORE
  CFG --> MC
  SETTINGS --> CFG
  SETTINGS -->|"/healthz"| PT
```

### 2.1 TMDB 客户端

`TmdbMetadataClient` 保持 `VodDiscoveryProvider` 接口不变，负责目录发现、搜索、详情与分季查询。详情请求继续使用：

```text
append_to_response=external_ids,credits,images,alternative_titles,translations
include_image_language=zh,null
```

当前实现沿用 `TMDB_REQUEST_TIMEOUT_MS = 15_000`，并在超时或网络不可用时额外尝试一次。TMDB 请求不感知豆瓣；豆瓣字段由协调层独立合并。

### 2.2 协调层与业务接缝

`VodMetadataCoordinator` 构造参数包括 `discoveryProvider`、`ioDispatcher`、`linkIndex`、`doubanGateway`、`diskCache` 与 `matcherVersion`。默认网关注入 `NoOpDoubanMetadataGateway`；`VodHostWiring` 装配时注入真实 `DoubanMetadataClient`。

`DoubanMetadataGateway` 只暴露两个只读操作：

```kotlin
fun fetchByDoubanId(
    doubanId: String,
    mediaType: DoubanMediaType = DoubanMediaType.UNKNOWN,
): DoubanGatewayResult
fun matchAndFetch(anchor: DoubanMatchAnchor): DoubanGatewayResult
```

协调层热路径由请求的 `mediaType`（`movie` / `tv`）映射为 `DoubanMediaType.MOVIE` / `DoubanMediaType.TV` 后传入 `fetchByDoubanId`；`ProxyDoubanTransport.subject` 在类型非 `UNKNOWN` 时拼接 `?type=movie|tv`。未知类型保持不带类型参数，不做猜测。

结果类型为 `Success`、`NotFound`、`Ambiguous`、`SubjectRemoved`、`TransientFailure`、`RateLimited`、`Blocked`、`Disabled`。只有 `NotFound` 与 `Ambiguous` 允许进入负缓存；`SubjectRemoved` 只失效 `LINKED` 映射；其余失败态不写索引。

### 2.3 配置与装配

`VodMetadataConfigStore` 使用独立 `vod_metadata_config_prefs`。TMDB 配置为 `tmdb_read_access_token`、`tmdb_custom_api_base_url`、`tmdb_custom_image_base_url`；豆瓣配置为：

| 键 | 默认 | 说明 |
|---|---|---|
| `douban_proxy_base_url` | 空串 | 规范化后允许 `http://` 或 `https://`，去除首尾空白与末尾 `/`。 |
| `douban_proxy_token` | 空串 | 可选 Bearer Token；不进入日志或状态文案。 |
| `douban_proxy_enabled` | 默认启用 | 保存空代理地址时关闭；非空地址保存时启用。 |

`VodHostWiring` 按需创建 `DoubanCircuitBreaker`、`ProxyDoubanTransport`、`DoubanMetadataClient`、`VodCatalogDoubanCacheOverlay` 与 `VodMetadataCoordinator`。豆瓣代理地址为空或开关关闭时，`DoubanMetadataClient` 在传输调用前返回 `Disabled`。

配置变更通过 `VodMetadataConfigStore` 监听器传播：基址、Token 或开关变化时，`DoubanMetadataClient` 清空在途表并调用 `DoubanCircuitBreaker.reset()`；`VodHostWiring` 同时绑定熔断重置监听。

设置备份遵循 `SettingsBackupCodec` 的 `vodMetadata` 白名单：`douban_proxy_base_url`、`douban_proxy_enabled` 与 `douban_proxy_token` 随 `schemaVersion = 1` 备份/恢复（白名单共 14 项：8 项 `playerUi` + 6 项 `vodMetadata`）。`douban_proxy_token` 与 `tmdb_read_access_token` 采用同一敏感策略：仅在用户显式确认的本地备份文件中保存，预览只暴露 `hasDoubanProxyToken` / `includesDoubanSecret` 标记，不写入日志、摘要或诊断面板；省略键保持原值，显式 `null`/空串清空，非法 URL 或类型跳过并计数。

## 3. L2 渐进式加载

### 3.1 状态与事件

`VodDetailViewState` 包含：

- `LOADING`：无摘要、无详情、无本地缓存时的冷加载。
- `PROGRESSIVE_LOADING`：已有摘要或本地缓存，远端仍在补全。
- `CONTENT`：详情已就绪。
- `REFRESH_FAILED`：已有摘要或详情时刷新失败，保留内容并收敛加载指示器。
- `FAILURE`：无任何可展示内容时失败，展示错误与重试。

`VodDetailUiState` 增加 `summary: VodWorkSummary?` 与 `refreshing: Boolean`。`VodDetailEvent.SummaryReady` 用于阶段一摘要到达，`VodDetailEvent.DetailResult` 携带可选的 `refreshing` 标记；`SwitchWork` 可同时携带摘要。`VodDetailActivity` 订阅协调层事件流，阶段二、阶段三增量渲染，不重建相同内容的 meta tags 与分季 Tab。

### 3.2 三阶段

| 阶段 | 输出 | 约束 |
|---|---|---|
| 阶段一 | L1 摘要、内存详情、TMDB 本地缓存、P0 映射与豆瓣详情缓存合并快照。 | 不等待网络；已有摘要或缓存时不得显示全屏加载遮挡。 |
| 阶段二 | TMDB 或豆瓣详情回包增量更新各自槽位。 | 每次更新调用 `VodMetadataMerger.merge(tmdb, douban)` 全量重算；失败不覆盖既有内容。 |
| 阶段三 | 分季、演职员、Logo、背景图与后台补全。 | 不阻塞首屏；继续受 `detailGeneration` 门禁约束。 |

### 3.3 热路径、冷路径与负缓存

- **热路径**：`DoubanLinkIndex` 命中有效 `LINKED` 或 `MANUAL` 且 `doubanId` 非空时，TMDB 详情与豆瓣详情并行发出；任意一方先返回即先渲染。若双方缓存均为 Fresh 且无需强制刷新，阶段一直接完成。
- **冷路径**：无 P0 且未命中有效负缓存时，先等待 TMDB 详情（或复用本地 Fresh/Stale 锚点），计算 `tmdbFingerprint`，再调用 `DoubanMetadataClient.matchAndFetch`。
- **负缓存路径**：有效 `NOT_FOUND` / `AMBIGUOUS` 命中时跳过豆瓣网关，零调用；`tmdbFingerprint` 变化或 `matcherVersion` 递增后自动穿透。
- **404**：热路径详情返回 404 映射为 `SubjectRemoved`，只失效对应 `LINKED` 映射，不写负缓存。
- **失败**：超时、断网、401、403、429、5xx、解析错误与熔断短路都不会写入负缓存。

### 3.4 性能埋点

`VodNavPerf` 保留 `detail_first_frame_ms`；`detail_text_ms` 在首次有摘要或详情内容并完成 `render()` 后只记录一次，通过 `vodDetailContent.post` 等到视图下一轮消息循环；`detail_remote_ms` 在首个 `networkAttempted = true` 的协调层事件后只记录一次。

## 4. 槽位、并发与世代

### 4.1 `DetailSourceSlots`

```kotlin
data class DetailSourceSlots(
    val workId: String,
    val seed: VodWorkSummary? = null,
    val tmdb: VodMetadataSource? = null,
    val douban: VodMetadataSource? = null,
)
```

`seed` 是 L1 摘要，只作字段兜底；协调层把 `seed` 拆成可归因的 TMDB / 豆瓣兜底输入，槽位已有值时槽位优先。`VodMetadataMerger.merge` 保持现有两参签名，每次从完整槽位重新计算，不在回调中做局部字段 patch。

`VodMetadataSource` 字段末尾包含可选 `ratingCount` 与 `doubanId`，既有的构造调用与 L1 消费者保持兼容。

### 4.2 并发与世代

- 每个 `VodMetadataCoordinator.Request` 携带 `siteKey`、`workId`、`mediaType`、`generation`、`seed`、可选 `memoryDetail` 与 `forceRefresh`。
- 事件携带 `workId`、`generation`、`requestId` 与 `networkAttempted`。
- 同 `mediaType + workId` 的 TMDB 请求通过 `ConcurrentHashMap<String, Deferred<...>>` 合并；豆瓣请求按 `fetch:{doubanId}` 或 `match:{workKey}:{tmdbFingerprint}` 合并。
- 豆瓣结果写入详情缓存与 `DoubanLinkIndex` 的副作用在共享飞行协程内完成，切换作品或取消 UI 收集不会阻止已发请求落盘。
- L2 世代继续使用 `VodCatalogCoordinator.nextDetailGeneration(siteKey, workId)`；`VodDetailUiReducer` 仅接受 `workId` 与 `detailGeneration` 同时匹配的事件。

## 5. 缓存分池与映射索引

### 5.1 `VodMetadataDiskCache`

缓存位于 `filesDir/vod_metadata/`，仍使用单目录，但按文件名前缀分池，独立容量与 LRU：

| 池 | 文件前缀 | 默认容量 | 默认 Fresh |
|---|---|---:|---|
| 目录池 | `catalog_<sha256前32位>.cache` | 64 条 | 6 小时 |
| TMDB 详情与分季池 | `tmdb_detail_<sha256前32位>.cache` | 128 条 | 7 天 |
| 豆瓣原始详情池 | `douban_detail_<sha256前32位>.cache` | 128 条 | 7 天 |
| 旧键兼容池 | `legacy_<sha256前32位>.cache` | `maxEntries` | `ttlMs` |

- 键分类：`tmdb:discover:*`、`tmdb:search:*`、`tmdb:catalog:*`、`tmdb_hot_zh_tv`、`tmdb_hot_trending` 进目录池；`tmdb:detail:*`、`tmdb:season:*` 进 TMDB 详情池；`douban:detail:*` 进豆瓣详情池；未知键进入兼容池。
- 文件格式使用 `VODMETA2` 头（写入时间、条目级 `maxAgeMs`、payload），仍兼容读取旧版 `VODMETA1` 与 `meta_<sha256前32位>.cache` 扁平文件；损坏或截断文件删除并返回未命中。
- 写入采用临时文件加 `renameTo`；读取刷新文件 `lastModified`，每池按该时间做 LRU 淘汰。
- 豆瓣详情写入的 `maxAgeSec` 被钳位在 `[1 小时, 30 天]`。
- 豆瓣详情缓存 JSON 持久化 `ratingCount` 与 `doubanId` 并在反序列化时完整还原；缺少这两个字段的旧缓存条目仍可读取，缺省为 null。
- 写入前拒绝 `Authorization`、`Bearer`、`Cookie`、TMDB Token 与签名 URL 查询参数；`clear()` 清理全部池与旧文件。

### 5.2 `DoubanLinkIndex`

独立落盘于 `filesDir/vod_douban_links.json`，不随 `VodMetadataDiskCache.clear()` 清理。`DoubanLinkIndex` 使用 `LinkedHashMap(accessOrder = true)` 保存最多 2000 条，按最近访问时间 LRU 淘汰；写入采用临时文件加原子重命名。

索引文件顶层字段为 `schemaVersion` 与 `entries` 数组；条目字段与 `DoubanLinkEntry` 一致：

| 字段 | 说明 |
|---|---|
| `workKey` | `movie:{tmdbId}` 或 `tv:{tmdbId}`。 |
| `status` | `DoubanLinkStatus`：`LINKED`、`MANUAL`、`NOT_FOUND`、`AMBIGUOUS`。 |
| `doubanId` | 豆瓣条目 ID；负缓存为 null。 |
| `matchLevel` | `P1`、`P2`、`P3` 或 `MANUAL`。 |
| `tmdbFingerprint` | TMDB 身份锚点摘要。 |
| `matcherVersion` | 匹配规则版本。 |
| `updatedAtMs` | 写入时间。 |
| `freshUntilMs` / `staleUntilMs` | 状态有效期；`MANUAL` 为 null。 |

TTL 规则：

| 状态 | Fresh | Stale |
|---|---|---|
| `MANUAL` | 永久 | 无 |
| `LINKED` | 30 天 | 90 天 |
| `NOT_FOUND`（上映 90 天内或年份缺失） | 48 小时 | 无 |
| `NOT_FOUND`（上映超过 90 天） | 14 天 | 无 |
| `AMBIGUOUS` | 14 天 | 无 |

`lookup(workKey, tmdbFingerprint, matcherVersion)` 对非 `MANUAL` 记录校验指纹与版本；负缓存不匹配时立即淘汰旧记录。`invalidateLinked` 只移除匹配的 `LINKED`，不影响 `MANUAL`。索引读写使用 `org.json`，所有可选字符串读取都检查 `has` 与 `isNull`，不接受字面量 `"null"`。

## 6. 严格匹配

`DoubanMatcher.match(anchor, candidates, detailLookup)` 为无状态纯函数：

- **归一化**：NFKC、去首尾空白、英文转小写、剔除中英文标点与空白；中文标题集合取 `anchor.zhTitles` 与 `anchor.titleZh`。
- **媒体类型隔离**：`movie` 只匹配 `MOVIE`，`tv` 只匹配 `TV`，`UNKNOWN` 不参与自动绑定。
- **剧集首季锚定**：候选标题、原名或 `aka` 命中 `第[2-9二三四五六七八九十]+季|Season\s*[2-9]|S0?[2-9]|Part\s*[2-9]` 时直接淘汰。
- **P1**：TMDB 有合法 IMDb ID 时，先找直接携带相同 `imdb_id` 的候选；若通过过滤的候选均无 IMDb ID，由匹配器通过 `detailLookup` 补查最多 Top 2 详情，首个命中即停止。详情补查出现超时、限流、封控或解析错误时立即返回 `Failed`，由客户端透传失败态。
- **P2**：候选 `title` 或任一 `aka` 命中中文标题集合，双方年份均存在时差不超过 1，候选严格唯一；若双方导演列表均非空且无交集，同时双方原名均非空且归一化后不同，则否决该候选。
- **P3**：候选 `originalTitle` 或任一 `aka` 命中 TMDB 原名，年份差不超过 1，候选严格唯一。归一化原名长度小于 4 或为纯数字时，必须有导演或主演交集，否则返回 `Ambiguous`。
- **P4**：仅子串或模糊命中时绝不绑定；无有效命中返回 `NotFound`，多候选并列或触发短词/导演否决时返回 `Ambiguous`。

`DoubanMatchAnchor` 当前字段包括 `workKey`、`mediaType`、`tmdbId`、`titleZh`、`originalTitle`、`year`、`imdbId`、`directors`、`actors`、`releaseDate`、`tmdbFingerprint`、`matcherVersion`，并提供默认的 `zhTitles` 与 `casts`。协调层构造锚点时以主标题加 TMDB 详情已解析的 `verifiedAliases`（`alternative_titles` 与中文 `translations`）填充 `zhTitles`，以 `credits.crew`（`job = Director`）与剧集 `created_by` 填充 `directors`，并将 TMDB 详情的演职员列表同时写入 `actors` 与 `casts`，使 P2 别名匹配与 P3 短词导演/主演防线在真实链路生效。`DoubanSearchCandidate` 与 `DoubanRawSubject` 不包含图片 URL。

## 7. 独立熔断器

```mermaid
stateDiagram-v2
  [*] --> CLOSED
  CLOSED --> OPEN_TRANSIENT: 2 分钟内超时或 5xx 达 3 次
  CLOSED --> OPEN_RATE_LIMITED: 单次 429
  CLOSED --> OPEN_BLOCKED: 单次 Blocked 或连续 3 次解析失败
  OPEN_TRANSIENT --> HALF_OPEN: 退避到期
  OPEN_RATE_LIMITED --> HALF_OPEN: 退避到期
  OPEN_BLOCKED --> HALF_OPEN: 退避到期
  HALF_OPEN --> CLOSED: 单探针业务成功
  HALF_OPEN --> OPEN_TRANSIENT: 探针超时或 5xx
  HALF_OPEN --> OPEN_RATE_LIMITED: 探针 429
  HALF_OPEN --> OPEN_BLOCKED: 探针 Blocked
```

`DoubanCircuitBreaker` 的关键契约：

- 状态枚举为 `DoubanCircuitState`：`CLOSED`、`HALF_OPEN`、`OPEN_TRANSIENT`、`OPEN_RATE_LIMITED`、`OPEN_BLOCKED`。
- 退避阶梯：`OPEN_TRANSIENT` 30 秒 → 2 分钟 → 5 分钟；`OPEN_RATE_LIMITED` 2 分钟 → 10 分钟 → 30 分钟 → 60 分钟；`OPEN_BLOCKED` 15 分钟 → 60 分钟 → 4 小时 → 12 小时。连续 3 次解析失败从 4 小时档起步。
- 429 的 `Retry-After` 与阶梯退避取较大值；`OPEN_TRANSIENT` 只驻内存，`OPEN_RATE_LIMITED` 与 `OPEN_BLOCKED` 持久化。
- 退避乘以由注入随机源产生的 `0.85..1.15` 抖动因子。
- `HALF_OPEN` 使用 `AtomicBoolean` 单探针；热路径详情请求允许充当探针，冷路径搜索禁止充当探针；探针在途期间并发请求继续短路。
- `NotFound` 与 `InvalidRequest` 不计入熔断；`AuthError` 置位配置鉴权锁并在 `reset()` 前短路后续请求，不改写 `backoffLevel`。
- `reset()` 清空状态、鉴权锁、退避级别、探针标志与持久化记录。
- 持久化存储由 `DoubanCircuitBreakerStore` 抽象；生产实现 `SharedPrefsDoubanBreakerStore` 使用 `vod_douban_breaker_prefs`，键为 `douban_breaker_state`、`douban_breaker_open_until_ms` 与 `douban_breaker_backoff_level`。

## 8. 代理 HTTP JSON 契约

### 8.1 端点与请求

| 方法与路径 | 查询参数 | 超时 |
|---|---|---|
| `GET /v1/search` | `q`、`type=movie\|tv`、可选 `year`、`limit`（默认 8） | 2 秒 |
| `GET /v1/subject/{douban_id}` | 已知媒体类型时 `type=movie\|tv` | 3 秒 |
| `GET /healthz` | 无 | 3 秒 |

请求头为 `Accept: application/json`；仅在 Token 非空时附加 `Authorization: Bearer <token>`。`ProxyDoubanTransport` 使用可注入的 `DoubanHttpExecutor`，默认实现为 `UrlConnectionDoubanHttpExecutor`：基于 JDK `HttpURLConnection` 同步基线，禁止自动重定向，按调用设置连接与读取超时，并限制响应体大小。默认同步执行器选用 `UrlConnectionDoubanHttpExecutor` 而非 `PinnedHttp1ControlClient`：后者面向控制面固定链路，保持原样不改动；豆瓣代理自身已有可注入执行器边界与按调用短超时、禁重定向和响应体上限，自建代理默认同步请求无需耦合控制面客户端。传输层不记录 Token 或 Authorization 头；`X-Proxy-Cache`、`X-Upstream-Source`、`X-Request-Id` 仅经字符白名单过滤后交给可选诊断日志。

### 8.2 JSON 响应

搜索响应：

```json
{
  "schema_version": 1,
  "items": [
    {
      "douban_id": "1292052",
      "media_type": "movie",
      "title": "肖申克的救赎",
      "original_title": "The Shawshank Redemption",
      "aka": [],
      "year": 1994,
      "season_number": null,
      "directors": [],
      "actors": [],
      "imdb_id": "tt0111161",
      "rating": 9.7,
      "rating_count": 2900000
    }
  ]
}
```

详情响应：

```json
{
  "schema_version": 1,
  "douban_id": "1292052",
  "media_type": "movie",
  "title": "肖申克的救赎",
  "original_title": "The Shawshank Redemption",
  "aka": [],
  "year": 1994,
  "season_number": null,
  "genres": ["剧情", "犯罪"],
  "countries": ["美国"],
  "directors": ["弗兰克·德拉邦特"],
  "actors": ["蒂姆·罗宾斯", "摩根·弗里曼"],
  "writers": ["弗兰克·德拉邦特", "斯蒂芬·金"],
  "summary": "一场谋杀案使银行家安迪蒙冤入狱……",
  "release_date": "1994-09-10",
  "imdb_id": "tt0111161",
  "rating": 9.7,
  "rating_count": 2900000
}
```

字段约束：

- 搜索无结果返回 HTTP `200` 与 `items: []`；缺少合法 `douban_id` 或 `title` 的单项跳过；顶层非法或 `schema_version != 1` 返回 `ParseError`。
- `douban_id` 必须匹配 `^\d{4,12}$`；`year` 必须在 `1888..2100`；`rating` 必须在 `(0, 10]`，否则归一化为 null；`imdb_id` 必须匹配 `^tt\d{5,10}$` 并转小写；`rating_count`、`episode_count`、`season_number`、`fetched_at` 必须是正整数。
- 缺失字段必须返回 JSON `null`（标量）或 `[]`（列表）；解析器显式检查 `has` 与 `isNull`，不接受字符串 `"null"`。
- 响应不得包含图片 URL；`DoubanMetadataClient` 映射到 `VodMetadataSource` 时图片字段为 null。

### 8.3 错误与缓存头

| 状态 / 错误码 | 结果 |
|---|---|
| `401` 或 `PROXY_AUTH_FAILED` | `AuthError` |
| `404` 或 `SUBJECT_NOT_FOUND` | `NotFound` |
| `400` 或 `INVALID_PARAM` | `InvalidRequest` |
| `429`、`UPSTREAM_RATE_LIMITED`、`PROXY_RATE_LIMITED` | `RateLimited`，`Retry-After` 头优先于 JSON `retry_after_sec` |
| `503` 与 `UPSTREAM_BLOCKED`，或裸 `403` / `451` | `Blocked` |
| `502` 与 `UPSTREAM_PARSE_ERROR` | `ParseError` |
| `504` 或 `UPSTREAM_TIMEOUT` | `TransientError` |
| 其他 `5xx` | `TransientError` |
| 超时 / IO 异常 | `TransientError` |

`Cache-Control` 中 `no-store` 返回 null，否则提取 `max-age`。`Retry-After` 支持秒数与 HTTP 日期。`/healthz` 结果使用独立 `DoubanHealthCheckResult`（`Healthy`、`AuthFailed`、`Unreachable`、`InvalidUrl`），不进入熔断器、不写缓存、不参与业务匹配。

## 9. L1 本地缓存只读叠加

`VodCatalogDoubanCacheOverlay` 只读取 `DoubanLinkIndex` 与 `VodMetadataDiskCache`：

- 按 `workKey` 查询有效 `LINKED` / `MANUAL`，取得 `doubanId` 后读取 `douban:detail:{doubanId}`；Fresh 与 Stale 均允许展示，不触发后台刷新。
- 命中时只叠加豆瓣中文标题与独立豆瓣评分；保留 TMDB 海报、背景图、TMDB 评分、`workId` 与 `siteKey`。
- 无记录、`NOT_FOUND`、`AMBIGUOUS`、详情被 LRU 淘汰或缓存损坏时原样返回 TMDB 卡片。
- `VodCatalogPaneController` 在网络结果、磁盘兜底快照与后台刷新结果进入 UI 前于 IO 线程调用叠加；不在 `onBindViewHolder` 或主线程读取磁盘。
- 从 L2 返回 L1 时，`resumeVisibleCategoryIfNeeded` 通过 `refreshVisibleCategoryLocalOverlay` 在 IO 线程重新叠加当前列表，再通过 `VodCatalogCoordinator.applyLocalWorkOverlay` 原地替换同作品摘要，保持页序、分页边界与焦点。
- 保存磁盘快照时写入未叠加的 TMDB 作品，避免把一次本地豆瓣增强固化为 TMDB 元数据。

## 10. 设置页与连通性检测

- TV 端在 `VodMetadataSettingsDialog` 的 TMDB 元数据配置区内新增豆瓣代理配置区（启用开关、代理地址、访问令牌、测试连接、保存与清除），沿用既有 TV 弹窗与 D-Pad 焦点回收；手机全屏 `MobileSettingsActivity` 在“TMDB 数据源”行下方新增“豆瓣代理”行，编辑面板由 `MobileAppDialogs.showForm` 按深色弹窗规范呈现。
- 列表副标题只显示“未配置（仅使用 TMDB）”或“已配置 · 代理主机名”，不显示 Token。
- 配置面板提供代理地址、访问令牌、测试连接、保存与清除；代理地址为空保存即关闭豆瓣代理；非空时由 `VodMetadataConfigStore.sanitizeDoubanProxyBaseUrl` 校验，非法地址本地拦截。
- 测试连接调用 `VodHostWiring.checkDoubanProxyHealth` → `ProxyDoubanTransport.checkHealthz(baseUrl, token)`，在 IO 线程发送 `GET /healthz`，独立超时 3 秒，携带 `Accept` 与可选 `Authorization`；结果展示连接正常、鉴权失败、不可达或地址非法，并附带耗时。该探针不改变 `DoubanCircuitBreaker` 状态。
- 保存时只提交输入框当前值；`VodMetadataConfigStore` 在值变化时通知监听器，`DoubanMetadataClient` 清空在途表并调用 `DoubanCircuitBreaker.reset()`。清空代理地址并保存后，网关立即回到 `Disabled`。

## 相关文档

- [点播数据架构]({{< relref "/docs/develop/data/vod" >}})
- [点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})
- [点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})
- [点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})
- [版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})
