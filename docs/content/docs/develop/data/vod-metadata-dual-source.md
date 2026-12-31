---
title: 双源元数据与 L2 渐进式加载
linkTitle: 双源元数据与 L2 渐进加载
description: TMDB 与豆瓣双源元数据编排、OFF/DIRECT/PROXY 三态传输、LVDM 离线映射、L2 渐进式加载、缓存分池、严格匹配、独立熔断与 L1 本地缓存只读叠加的当前实现规格
weight: 32
params:
  doc_status: implemented
---

本页固定影视双源元数据（TMDB + 豆瓣）与 L2 渐进式加载的当前实现规格。页面覆盖协调层、槽位合并、缓存分池、严格匹配、独立熔断、三态传输（`OFF` / `DIRECT` / `PROXY`）、客户端直连传输、离线映射、代理 HTTP 契约、L1 本地缓存只读叠加与设置页连通性检测。作品与剧集模型见[点播数据架构]({{< relref "/docs/develop/data/vod" >}})，后台播放提供者见[点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})，界面交互见[点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})。

## 1. 范围与约束

双源元数据由以下职责单元组成：

| 单元 | 职责 |
|---|---|
| `TmdbMetadataClient` | 实现 `VodDiscoveryProvider`，提供 TMDB 规范身份、目录、搜索、详情、分季、视觉资产与 TMDB 评分。 |
| `VodMetadataCoordinator` | L2 编排、热/冷路径调度、单飞、槽位合并与世代隔离。 |
| `DoubanMetadataClient` | 实现 `DoubanMetadataGateway`，串联豆瓣传输、熔断、匹配、并发闸门与单飞。 |
| `RoutingDoubanTransport` | 按当前 `DoubanTransportMode` 实时路由到直连或代理传输，动态透出 `supportsImdbQuerySearch`。 |
| `DirectDoubanTransport` | 客户端直连：`subject_suggest` 搜索、Rexxar 移动端 JSON 详情与显式 P1 HTML IMDb 校验。 |
| `DirectRequestPacer` | 直连全局请求节流（默认 `2000 ms` 基准叠加 `±20%` 抖动）。 |
| `ProxyDoubanTransport` | 访问代理 `GET /v1/search`、`GET /v1/subject/{douban_id}` 与 `GET /healthz`。 |
| `DoubanProxyJsonParser` | 解析代理 JSON、错误响应、`Cache-Control` 与 `Retry-After`。 |
| `DoubanOfflineIdMap` | `LVDM` v1 定长二进制只读二分索引（`filesDir/vod_metadata/douban_tmdb_map.bin`）。 |
| `DoubanOfflineMapUpdater` | 手动更新离线映射：HTTPS、双 SHA-256、防 zip 炸弹、失败保旧。 |
| `DoubanMatcher` | 无状态 P1–P4 严格匹配、标题归一化、首季过滤与短词黑名单。 |
| `DoubanCircuitBreaker` | 独立于 TMDB 的熔断状态机与持久化退避。 |
| `VodMetadataDiskCache` | 目录、TMDB 详情、豆瓣详情与旧键兼容四池磁盘缓存，按池加锁并采用阈值 LRU。 |
| `DoubanLinkIndex` | `vod_douban_links.json` 独立映射与负缓存索引。 |
| `VodCatalogDoubanCacheOverlay` | L1 本地豆瓣缓存只读叠加（内存 LRU、磁盘失效联动）。 |
| `VodMetadataConfigStore` | TMDB 配置、豆瓣三态模式与代理/直连 Cookie 配置、变更监听。 |

实现约束：

- 保持单 `app` 模块、Kotlin 与 View/XML/Leanback，不引入 Room、DataStore、Hilt/Dagger、Gson/Moshi、Jsoup 或其他新依赖。
- 客户端直连只使用公开端点（`subject_suggest`、Rexxar JSON 与桌面详情页），仍不内置 Frodo 私有签名密钥；公开仓库不保存任何豆瓣签名密钥。
- `DoubanTransport` 由 `RoutingDoubanTransport` 按 `OFF` / `DIRECT` / `PROXY` 三态实时委托；`OFF` 零网络并返回 `Disabled`，`DIRECT` 无需代理地址即可启用，`PROXY` 仅在代理 Base URL 合法非空时启用。
- 不通过豆瓣拉取图片，豆瓣来源的 `posterUrl`、`backdropUrl`、`titleLogoUrl` 恒为 null。
- L1 不发起豆瓣网络请求，只读本地缓存。
- 不落盘 `metadata:merged` 合并快照，合并结果只在内存中由 `VodMetadataMerger.merge` 实时计算。
- 元数据请求不自动重试；失败时由熔断器决定短期冷却，不进行后台定时轮询。
- 离线映射仅在设置页手动触发更新，应用启动与后台不自动下载；Cookie 仅存本机，不进入备份、日志或异常信息。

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
    ROUTER["RoutingDoubanTransport<br/>OFF / DIRECT / PROXY"]
    DIRECT["DirectDoubanTransport<br/>subject_suggest + Rexxar + HTML"]
    PACER["DirectRequestPacer<br/>2000ms jitter 20%"]
    MATCH["DoubanMatcher<br/>P1–P4"]
    CB["DoubanCircuitBreaker<br/>独立熔断"]
    PT["ProxyDoubanTransport<br/>同步 HTTP"]
    PARSER["DoubanProxyJsonParser<br/>org.json"]
    OFFLINE["DoubanOfflineIdMap<br/>LVDM v1 只读"]
    UPDATER["DoubanOfflineMapUpdater<br/>手动更新"]
  end

  subgraph CACHE["缓存与配置"]
    DISK["VodMetadataDiskCache<br/>分池锁 + 阈值 LRU"]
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
  MC --> OFFLINE
  DC --> MATCH
  DC --> CB
  DC --> ROUTER
  ROUTER --> DIRECT
  ROUTER --> PT
  DIRECT --> PACER
  PT --> PARSER
  CB --> BREAKER_STORE
  CFG --> MC
  SETTINGS --> CFG
  SETTINGS -->|"/healthz"| PT
  SETTINGS -->|"手动更新 / 清除"| UPDATER
  UPDATER --> OFFLINE
```

### 2.1 TMDB 客户端

`TmdbMetadataClient` 保持 `VodDiscoveryProvider` 接口不变，负责目录发现、搜索、详情与分季查询。详情请求继续使用：

```text
append_to_response=external_ids,credits,images,alternative_titles,translations
include_image_language=zh,null
```

当前实现沿用 `TMDB_REQUEST_TIMEOUT_MS = 15_000`，并在超时或网络不可用时额外尝试一次。TMDB 请求不感知豆瓣；豆瓣字段由协调层独立合并。

### 2.2 协调层与业务接缝

`VodMetadataCoordinator` 构造参数包括 `discoveryProvider`、`ioDispatcher`、`linkIndex`、`doubanGateway`、`diskCache`、`matcherVersion` 与可选 `offlineIdMap`。默认网关注入 `NoOpDoubanMetadataGateway`；`VodHostWiring` 装配时注入真实 `DoubanMetadataClient`、`DoubanLinkIndex`、`VodMetadataDiskCache` 与 `DoubanOfflineIdMap`。

`DoubanMetadataGateway` 只暴露两个只读操作：

```kotlin
fun fetchByDoubanId(
    doubanId: String,
    mediaType: DoubanMediaType = DoubanMediaType.UNKNOWN,
): DoubanGatewayResult
fun matchAndFetch(anchor: DoubanMatchAnchor): DoubanGatewayResult
```

协调层热路径由请求的 `mediaType`（`movie` / `tv`）映射为 `DoubanMediaType.MOVIE` / `DoubanMediaType.TV` 后传入 `fetchByDoubanId`；`ProxyDoubanTransport.subject` 在类型非 `UNKNOWN` 时拼接 `?type=movie|tv`，`DirectDoubanTransport` 则按类型选择 Rexxar `movie` / `tv` 端点（`UNKNOWN` 先试 `movie`，仅明确 `404` 后再试一次 `tv`）。未知类型不做猜测。

结果类型为 `Success`、`NotFound`、`Ambiguous`、`SubjectRemoved`、`TransientFailure`、`RateLimited`、`Blocked`、`Disabled`。只有 `NotFound` 与 `Ambiguous` 允许进入负缓存；`SubjectRemoved` 只失效 `LINKED` 映射；其余失败态不写索引。

### 2.3 配置与装配

`VodMetadataConfigStore` 使用独立 `vod_metadata_config_prefs`。TMDB 配置为 `tmdb_read_access_token`、`tmdb_custom_api_base_url`、`tmdb_custom_image_base_url`；豆瓣配置为：

| 键 | 默认 | 说明 |
|---|---|---|
| `douban_transport_mode` | `off` | `DoubanTransportMode`：`off` / `direct` / `proxy`；未写入该键时按旧 `douban_proxy_enabled` 为真且代理地址合法非空迁移为 `PROXY`，否则 `OFF`。 |
| `douban_direct_cookie` | 空串 | `DIRECT` 模式可选个人 Cookie；写入与读取均剔除 `\r`/`\n` 并 trim；严禁写入日志、异常、Toast 与任何备份。 |
| `douban_proxy_base_url` | 空串 | 规范化后允许 `http://` 或 `https://`，去除首尾空白与末尾 `/`。 |
| `douban_proxy_token` | 空串 | 可选 Bearer Token；不进入日志或状态文案。 |
| `douban_proxy_enabled` | 默认启用 | 保存空代理地址时关闭；非空地址保存时启用。 |

`setDoubanTransportMode` 保存时同步旧 `douban_proxy_enabled`（仅 `PROXY` 为 true）；`setDoubanTransportMode` 与 `setDoubanDirectCookie` 在值实际变化时触发既有配置监听器。`DoubanMetadataClient` 的启用判定为：`OFF` 返回 `Disabled`；`DIRECT` 直接启用；`PROXY` 仅在代理 Base URL 合法非空时启用。

`VodHostWiring` 按需创建单例 `DirectRequestPacer`、`DirectDoubanTransport`、`ProxyDoubanTransport`、`RoutingDoubanTransport`、`DoubanOfflineIdMap`、`DoubanOfflineMapUpdater`、`DoubanCircuitBreaker`、`DoubanMetadataClient`、`VodCatalogDoubanCacheOverlay` 与 `VodMetadataCoordinator`。直连与代理共用同一个 `DoubanCircuitBreaker` 和客户端并发闸门；模式、Cookie、代理地址或 Token 变化均触发 `circuitBreaker.reset()` 与在途请求表清空。

配置变更通过 `VodMetadataConfigStore` 监听器传播：模式、Cookie、基址、Token 或旧开关变化时，`DoubanMetadataClient` 清空在途表并调用 `DoubanCircuitBreaker.reset()`；`VodHostWiring` 同时绑定熔断重置监听。

设置备份遵循 `SettingsBackupCodec` 的 `vodMetadata` 白名单：`tmdb_read_access_token`、`tmdb_custom_api_base_url`、`tmdb_custom_image_base_url`、`douban_proxy_base_url`、`douban_proxy_enabled`、`douban_proxy_token` 与 `douban_transport_mode` 随 `schemaVersion = 1` 备份/恢复（白名单共 15 项：8 项 `playerUi` + 7 项 `vodMetadata`）。`douban_proxy_token` 与 `tmdb_read_access_token` 采用同一敏感策略：仅在用户显式确认的本地备份文件中保存，预览只暴露 `hasDoubanProxyToken` / `includesDoubanSecret` 标记，不写入日志、摘要或诊断面板；省略键保持原值，显式 `null`/空串清空，非法 URL 或类型跳过并计数。旧版无 `douban_transport_mode` 的备份按恢复后的代理开关与合法基址兼容推导 `PROXY` / `OFF`。`douban_direct_cookie` 绝不导出、导入或进入预览，导入 JSON 中出现该键按黑名单跳过。Android 系统自动备份与 Android 12+ 设备间迁移在清单层整体关闭，并通过 `data_extraction_rules` 排除全部应用数据域，`vod_metadata_config_prefs` 与 `vod_douban_breaker_prefs` 不随系统备份或换机带出；敏感配置仅保留本节 `SettingsBackupCodec` 的用户显式本地导入导出链路。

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

- **热路径**：`DoubanLinkIndex` 命中有效 `LINKED` 或 `MANUAL` 且 `doubanId` 非空时，按 `needsTmdbRefresh` 与 `needsDoubanRefresh` 分别决定是否发出 TMDB 详情与豆瓣详情；需要刷新的源并行发出，任意一方先返回即先渲染。若双方缓存均为 Fresh 且无需强制刷新，两路都跳过，阶段一直接完成。
- **P0.5 离线映射热路径**：仅当无有效 P0 且未命中有效负缓存时，按 `request.mediaType` 与纯数字 `workId` 解析 `(DoubanMediaType, tmdbId)` 查询 `DoubanOfflineIdMap.lookup`；命中 `doubanId` 时先读本地豆瓣详情池进阶段一，再按 `needsTmdbRefresh` / `needsOfflineDoubanRefresh` 条件与 TMDB 并行调用 `fetchByDoubanId(doubanId, mediaType)`，不等待 TMDB 锚点返回。
- **P0.5 晋升与 404 自愈**：离线详情 `Success` 写豆瓣详情池并在共享飞行线程域内把 `DoubanLinkIndex` 晋升为 `LINKED`（`matchLevel = P0_5_OFFLINE`，指纹取本地已有锚点或随后到达的 TMDB 详情）；即使两源本地缓存均 Fresh、无需发网，离线热路径仍执行 `startOfflinePromotion` 完成晋升。`SubjectRemoved`（404）清空旧豆瓣槽位后，复用本轮 TMDB 锚点只执行一次 `matchAndFetch(anchor)` 冷路径自愈（不回查离线映射），冷路径成功写 P1/P2/P3 的 `LINKED`，`NotFound` / `Ambiguous` 落负缓存以后续跳过离线表。`Blocked` / `RateLimited` / `TransientFailure` / `Disabled` 保留 TMDB 展示，绝不写负缓存、绝不补发冷路径搜索。
- **P0 绝对优先**：有效 `LINKED` / `MANUAL` 永远优先于离线映射；有效负缓存（`NOT_FOUND` / `AMBIGUOUS`）命中时直接跳过豆瓣，不查询离线映射；待负缓存过期或指纹变化后，离线映射才重新参与。
- **季结构兜底与安静加载**：电影在无真实季结构时保留单条“正片” `fallbackSeason`；电视剧在没有真实季列表时不生成包含“正片”1 集的伪 `fallbackSeason`，`buildDetail` 返回空季列表，由 L2 的 `refreshing` 态安静加载。TMDB 返回真实季时按真实季展示，不替换为兜底季。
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
- 同 `mediaType + workId` 的 TMDB 请求通过 `ConcurrentHashMap<String, Deferred<...>>` 合并；豆瓣请求按 `fetch:{doubanId}` 或 `match:{workKey}:{tmdbFingerprint}` 合并。普通 `forceRefresh=false` 请求按原 key 单飞；`forceRefresh=true` 使用追加 `|force` 的独立槽位，禁止加入旧的非强制 flight，避免用户“重试”拿到旧请求结果；该标志同时透传到 `DoubanMetadataGateway` / `DoubanMetadataClient` 的网关级 single-flight，强制刷新不会并入客户端侧在途旧请求。两条路径的 `finally` 均以 `remove(key, deferred)` 按值移除，旧 flight 晚结束不会误删新启动的强制刷新 flight。
- 豆瓣结果写入详情缓存与 `DoubanLinkIndex` 的副作用在共享飞行协程内完成，切换作品或取消 UI 收集不会阻止已发请求落盘。
- L2 世代继续使用 `VodCatalogCoordinator.nextDetailGeneration(siteKey, workId)`；`VodDetailUiReducer` 仅接受 `workId` 与 `detailGeneration` 同时匹配的事件。

## 5. 缓存分池与映射索引

### 5.1 `VodMetadataDiskCache`

缓存位于 `filesDir/vod_metadata/`，仍使用单目录，但按文件名前缀分池，独立容量与 LRU：

| 池 | 文件前缀 | 默认容量 | 默认 Fresh |
|---|---|---:|---|
| 目录池 | `catalog_<sha256前32位>.cache` | 64 条 | 6 小时 |
| TMDB 详情与分季池 | `tmdb_detail_<sha256前32位>.cache` | 128 条 | 7 天 |
| 豆瓣原始详情池 | `douban_detail_<sha256前32位>.cache` | 384 条 | 7 天 |
| 旧键兼容池 | `legacy_<sha256前32位>.cache` | `maxEntries` | `ttlMs` |

- 键分类：`tmdb:discover:*`、`tmdb:search:*`、`tmdb:catalog:*`、`tmdb_hot_zh_tv`、`tmdb_hot_trending` 进目录池；`tmdb:detail:*`、`tmdb:season:*` 进 TMDB 详情池；`douban:detail:*` 进豆瓣详情池；未知键进入兼容池。
- 文件格式使用 `VODMETA2` 头（写入时间、条目级 `maxAgeMs`、payload），仍兼容读取旧版 `VODMETA1` 与 `meta_<sha256前32位>.cache` 扁平文件；损坏或截断文件删除并返回未命中。
- 写入采用临时文件加 `renameTo`；读取命中仅在距文件上次修改达到 `lruTouchThresholdMs`（默认 `24 小时`）时刷新 `lastModified`，避免把高频读放大为高频写 IO，同时保留每池按 mtime 的 LRU 淘汰。
- 四个池使用独立锁 `poolLocks` 与 `lockFor`，禁止跨池嵌套加锁；`put` 触发的 `trimPoolLocked` 只扫描当前池，`clear()` 逐池分别加锁处理。
- `DOUBAN_DETAIL` 池在写入、删除、裁剪驱逐或清空后于池锁外回调 `onDoubanDetailInvalidated`：能对应到 `doubanId` 时精确失效 overlay 单条，`clear()` 或无法从哈希文件名反查 id 的跨进程 trim 传 `null`，由 overlay 全清；回调不得在磁盘池锁内执行。
- 豆瓣详情写入的 `maxAgeSec` 被钳位在 `[1 小时, 30 天]`。
- 豆瓣详情缓存 JSON 持久化 `ratingCount` 与 `doubanId` 并在反序列化时完整还原；缺少这两个字段的旧缓存条目仍可读取，缺省为 null。
- 写入前拒绝 `Authorization`、`Bearer`、`Cookie`、TMDB Token 与签名 URL 查询参数；`clear()` 清理全部池与旧文件。

### 5.2 `DoubanLinkIndex`

独立落盘于 `filesDir/vod_douban_links.json`，不随 `VodMetadataDiskCache.clear()` 清理。`DoubanLinkIndex` 使用 `LinkedHashMap(accessOrder = true)` 保存最多 2000 条，按最近访问时间 LRU 淘汰。内存状态由 `stateLock` 保护、文件读写由 `ioLock` 串行化，两锁不嵌套持有；`ensureLoaded` 在 `ioLock` 内读盘后释放，再在 `stateLock` 内应用。修改递增 `version` 并置 `dirty`，常规写入在 `debounceMs`（默认 `600 ms`）窗口内合并后交给单线程 daemon `persistExecutor` 异步落盘；写盘前在 `ioLock` 内比较快照版本与 `lastWrittenVersion`，旧快照不会覆盖新快照。`lookup` 仅因过期或指纹不匹配淘汰内存记录时也标记脏并调度异步合并写，不阻塞查询；`clear()` 与手动覆盖立即同步落盘，`flush()` 提供确定性同步写盘接口。写入仍采用临时文件加原子重命名。

索引文件顶层字段为 `schemaVersion` 与 `entries` 数组；条目字段与 `DoubanLinkEntry` 一致：

| 字段 | 说明 |
|---|---|
| `workKey` | `movie:{tmdbId}` 或 `tv:{tmdbId}`。 |
| `status` | `DoubanLinkStatus`：`LINKED`、`MANUAL`、`NOT_FOUND`、`AMBIGUOUS`。 |
| `doubanId` | 豆瓣条目 ID；负缓存为 null。 |
| `matchLevel` | `P1`、`P2`、`P3`、`MANUAL` 或 `P0_5_OFFLINE`。 |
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
- **P1**：TMDB 有合法 IMDb ID 时，先找直接携带相同 `imdb_id` 的候选。代理模式（`prefersDetailWithoutHtmlImdb = false`）在通过过滤的候选均无 IMDb ID 时，由匹配器通过 `detailLookup` 补查最多 Top 2 详情，首个命中即停止；详情补查出现超时、限流、封控或解析错误时立即返回 `Failed`，由客户端透传失败态。直连模式（`prefersDetailWithoutHtmlImdb = true`）跳过桌面 HTML 的 Top-2 补查，优先用候选自带的 `imdb_id` 完成本地 P1，未命中再走 P2/P3；唯一命中后的详情抓取固定传 `requireImdbId = false` 走 Rexxar JSON，最终未命中按 `NotFound` / `Ambiguous` 收口。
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
- `HALF_OPEN` 的所有路径（含冷路径搜索与详情请求）共用 `AtomicBoolean probeInFlight` 竞争唯一探针，`tryAcquire` 不再按 `allowProbe` 区分资格；首个请求认领探针，其余并发请求在探针在途期间继续短路。空索引或无 P0 热路径时冷路径也能完成探针并恢复 `CLOSED`，避免永久停留在 `HALF_OPEN`。
- `NotFound` 与 `InvalidRequest` 不计入熔断；`AuthError` 置位配置鉴权锁并在 `reset()` 前短路后续请求，不改写 `backoffLevel`。
- `reset()` 清空状态、鉴权锁、退避级别、探针标志与持久化记录。
- 持久化存储由 `DoubanCircuitBreakerStore` 抽象；生产实现 `SharedPrefsDoubanBreakerStore` 使用 `vod_douban_breaker_prefs`，键为 `douban_breaker_state`、`douban_breaker_open_until_ms` 与 `douban_breaker_backoff_level`。

## 8. 三态传输与客户端直连

### 8.1 模式与路由

`DoubanTransportMode` 定义 `OFF("off")`、`DIRECT("direct")`、`PROXY("proxy")`。`VodMetadataConfigStore.getDoubanTransportMode()` 在 `douban_transport_mode` 未写入时按旧 `douban_proxy_enabled` 与合法代理地址无损迁移；`setDoubanTransportMode` 同步写入旧 `douban_proxy_enabled`（仅 `PROXY` 为 true）并在值实际变化时通知监听器。

- `OFF`：`DoubanMetadataClient` 直接返回 `Disabled`，零网络调用；正常链路不会触达传输层。
- `DIRECT`：无需配置代理地址即可启用；`RoutingDoubanTransport` 委托 `DirectDoubanTransport`，`supportsImdbQuerySearch = false`，`prefersDetailWithoutHtmlImdb = true`。
- `PROXY`：仅在 `doubanProxyBaseUrl` 合法非空时启用；路由委托 `ProxyDoubanTransport`，`supportsImdbQuerySearch = false`，`prefersDetailWithoutHtmlImdb = false`。

`RoutingDoubanTransport(modeProvider, directTransport, proxyTransport)` 每次调用实时读取当前模式，不缓存模式；`search` 与 `subject`（含 `requireImdbId` 三参重载）按模式委托，并动态透出 `supportsImdbQuerySearch` 与 `prefersDetailWithoutHtmlImdb`（`DIRECT` 的 `supportsImdbQuerySearch = false`、`prefersDetailWithoutHtmlImdb = true`；`PROXY` 与 `OFF` 均为 `false`）。若绕过客户端直接调用且模式为 `OFF`，返回 `InvalidRequest`。`DoubanTransport` 的 `subject(doubanId, mediaType, requireImdbId = false)` 默认方法忽略 `requireImdbId` 回落两参版本，保持既有代理与测试实现兼容。

### 8.2 `DirectDoubanTransport`

直连实现使用公开端点，不内置 Frodo 私有签名密钥，不解析或透传任何图片 URL：

| 路径 | 请求 | 超时 | 说明 |
|---|---|---|---|
| 搜索 | `GET https://movie.douban.com/j/subject_suggest?q={urlEncoded}` | 3000 ms | 只按标题或原名查询，不发送 IMDb ID 查询；桌面 UA、`Accept: application/json`、`Referer: https://movie.douban.com/`、可选 Cookie |
| Rexxar 详情 | `GET https://m.douban.com/rexxar/api/v2/{movie 或 tv}/{id}?ck=&for_mobile=1` | 3000 ms | 移动端 UA、`Referer: https://m.douban.com/movie/subject/{id}/`、`Origin: https://m.douban.com`、`Accept: application/json, text/plain, */*`、可选 Cookie |
| HTML IMDb 校验 | `GET https://movie.douban.com/subject/{id}/` | 4000 ms | 桌面 UA、响应体上限 512 KB；仅 `requireImdbId = true` 走此路径 |

- **搜索解析**：返回 JSON 数组；空数组为 `Success(emptyList())`；缺少合法 `id`（`^\d{4,12}$`）或 `title` 的条目跳过；`img` 字段不读取；`sub_title` 映射 `originalTitle`；`year` 仅接受 `1888..2100`。
- **媒体类型纠偏**：`episode` 为正整数字符串或数字优先判 `TV`；否则 `type = "tv"` 判 `TV`；否则标题含 `第[0-9一二三四五六七八九十]+季` 或 `Season\s*\d+` 判 `TV`；否则 `type = "movie"` 判 `MOVIE`；其余 `UNKNOWN`。
- **Rexxar 详情**：解析 `id`、`type`、`title`、`original_title`、`aka`、`year`、`intro`（去末尾 `©豆瓣` 与多余空白）、`rating.value`（`(0.0, 10.0]`）、`rating.count`（正整数）、`genres`、`countries`、`directors[].name`、`actors[].name` 与 `episodes_count`；`pic` / `cover` 不读取。`UNKNOWN` 先查 `movie`，仅当明确返回 `404` 后再经节流器试探一次 `tv`。
- **风控红线**：Rexxar 返回 `Blocked`（403/418/验证码重定向）、`RateLimited`（429）或 `TransientError`（超时/5xx/IO）时立即返回该错误交给熔断器，**绝不降级补拉 HTML**；仅 `ParseError` 直接返回 `ParseError`。
- **`requireImdbId` 与搜索路径**：`DirectDoubanTransport.supportsImdbQuerySearch = false`；`subject_suggest` 不返回可用 `imdbId` 字段，也不接受 `tt` 查询，因此 DIRECT 冷路径跳过 `q = tt...` 搜索与对应 `cold_imdb` 阶段，直接按标题或原名进入 P2/P3 与 Rexxar 详情。仅当传输层显式暴露 `supportsImdbQuerySearch = true` 时客户端才执行 `q = imdbId` 搜索；当前 DIRECT 与 PROXY 均为 false，代理模式行为保持不变。`requireImdbId = true` 仍可由显式调用触发直连桌面 HTML 详情校验；自动冷匹配唯一命中后固定传 `requireImdbId = false` 走 Rexxar JSON。
- **详情路径选择**：直连模式 `prefersDetailWithoutHtmlImdb = true`，`handleSearchSuccess` 的 P1 补查回调直接返回 `NotFound`，跳过桌面 HTML Top-2 校验；候选自带 `imdb_id` 时本地完成 P1，否则按 P2/P3 匹配，唯一命中后详情以 `requireImdbId = false` 走 Rexxar JSON。代理模式 `prefersDetailWithoutHtmlImdb = false`，保留 Top-2 P1 补查；`ProxyDoubanTransport.subject` 忽略 `requireImdbId` 并维持原代理详情行为。显式调用 `requireImdbId = true` 时仅直连走一次桌面 HTML 详情。

### 8.3 `DirectRequestPacer` 与 HTML 解析

- **全局节流**：`DirectRequestPacer` 默认 `BASE_INTERVAL_MS = 2000`，`jitterFactor` 夹在 `[0.8, 1.2]`（实际槽位间隔 `1600..2400 ms`）。锁内只计算并推进 `nextAllowedAtMs`，锁外按计算等待时长睡眠；构造可注入 `nowMs`、`jitterFactor`、`sleepMs`，单测零真实睡眠。
- **HTML JSON-LD**：提取 `<script type="application/ld+json">...</script>`（忽略大小写），先把 `[\u0000-\u001F]` 裸控制字符替换为空格再解析，防止简介内嵌裸换行导致 `JSONObject` 崩溃。提取 `name`、`@type`（`Movie` / `TVSeries`）、`description`（去 `©豆瓣`）、`aggregateRating.ratingValue` 与 `ratingCount`、`director` / `actor`（单对象或数组）、`genre`（单字符串或数组）与 `datePublished` 年份（`1888..2100`）；不读取 `image`，并过滤字符串 `"null"`。
- **`#info` 补充**：`IMDb`（归一为小写 `tt\d{5,10}`）、`又名`（按 `/` 拆分去空）与 `集数`（正整数；`@type` 未知时辅助判 `TV`）；基础 HTML 实体（`&amp;`、`&quot;`、`&#39;`、`&apos;`、`&lt;`、`&gt;`、`&nbsp;`）反转义。
- **反爬拦截（优先于解析）**：3xx 响应 `Location` 含 `sec.douban.com`、`accounts.douban.com` 或 `misc/sorry` 返回 `Blocked`；`403` / `418` 返回 `Blocked`；`429` 解析 `Retry-After` 返回 `RateLimited`；`404` 返回 `NotFound`；HTTP 200 正文含 `sec.douban.com`、`<title>禁止访问`、`检测到有异常请求`或登录墙标识返回 `Blocked`。执行器禁止自动重定向并透出 `Location` 与本次响应体上限。
- **Cookie**：仅来自可选 `cookieProvider`；发送前剔除控制字符并 trim，空串不发 `Cookie` 头；严禁出现在任何日志、异常或 `Error` 结果文本中。

### 8.4 脱敏诊断日志

豆瓣诊断统一写入 `LTV.Vod` 标签，三类行只输出固定字段与白名单值：

| 日志前缀 | 字段 | 说明 |
|---|---|---|
| `douban.direct` | `op`、`id`、`waitMs`、`http`、`durMs`、`loc`、`outcome`、`reason`、`bodyBytes` | 直连单次请求；`op` 为 `suggest` / `html` / `rexxar_movie` / `rexxar_tv`，搜索只输出 `id=qlen:<长度>`，详情只输出合法数字 ID |
| `douban.client` | `path`、`target`、`result`、`match` | 网关出口；`path` 为 `hot` / `cold_imdb` / `cold_title`，其中 `cold_imdb` 仅由显式支持 IMDb 查询的传输触发，当前 DIRECT 与 PROXY 均不进入；`target` 为 `movie` / `tv` / `other` 或合法豆瓣 ID，`result` 使用 `ok` / `not_found` / `ambiguous` / `subject_removed` / `blocked` / `rate_limited` / `transient` / `disabled` / `circuit_open` |
| `douban.breaker` | `from`、`to`、`level`、`cooldownMs`、`cause` | 熔断状态转换；`from == to` 不输出 |

- **敏感信息禁令**：任何日志行都不得出现 Cookie、代理 Token、查询词原文、`Location` 的 query 或 fragment；`loc` 只保留 `host + path` 并截断到 120 字符，无主机名的相对地址只保留 `path`。
- **3xx 优先级**：状态码在 `300..399` 时先于 `failure` 标注原因；`Location` 命中反爬域名输出 `reason=redirect_sec` / `redirect_accounts` / `redirect_sorry` / `redirect_other`，即使响应体同时带 `failure_too_large` 也不改写成失败原因。
- **熔断拒绝**：网关调用被熔断器拒绝时输出 `result=circuit_open`，不落入普通 `result=transient`；该标记由请求线程内的 `ThreadLocal` 状态携带，避免并发请求互相覆盖。

## 9. 代理 HTTP JSON 契约

### 9.1 端点与请求

| 方法与路径 | 查询参数 | 超时 |
|---|---|---|
| `GET /v1/search` | `q`、`type=movie\|tv`、可选 `year`、`limit`（默认 8） | 2 秒 |
| `GET /v1/subject/{douban_id}` | 已知媒体类型时 `type=movie\|tv` | 3 秒 |
| `GET /healthz` | 无 | 3 秒 |

请求头为 `Accept: application/json`；仅在 Token 非空时附加 `Authorization: Bearer <token>`。`ProxyDoubanTransport` 使用可注入的 `DoubanHttpExecutor`，默认实现为 `UrlConnectionDoubanHttpExecutor`：基于 JDK `HttpURLConnection` 同步基线，禁止自动重定向，按调用设置连接与读取超时，并限制响应体大小。默认同步执行器选用 `UrlConnectionDoubanHttpExecutor` 而非 `PinnedHttp1ControlClient`：后者面向控制面固定链路，保持原样不改动；豆瓣代理自身已有可注入执行器边界与按调用短超时、禁重定向和响应体上限，自建代理默认同步请求无需耦合控制面客户端。传输层不记录 Token 或 Authorization 头；`X-Proxy-Cache`、`X-Upstream-Source`、`X-Request-Id` 仅经字符白名单过滤后交给可选诊断日志。

### 9.2 JSON 响应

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

### 9.3 错误与缓存头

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

## 10. L1 本地缓存只读叠加

`VodCatalogDoubanCacheOverlay` 只读取 `DoubanLinkIndex` 与 `VodMetadataDiskCache`：

- 按 `workKey` 查询有效 `LINKED` / `MANUAL`，取得 `doubanId` 后读取 `douban:detail:{doubanId}`；Fresh 与 Stale 均允许展示，不触发后台刷新。
- overlay 以 `doubanId` 为键维护纯 JDK access-order `LinkedHashMap` 内存 LRU，容量对齐豆瓣详情池 `384` 条；只缓存解码成功后的标题与评分增强结果，本地过期时间取 `min(savedAtMs + DOUBAN_DETAIL_FRESH_TTL_MS, now + LOCAL_CACHE_TTL_MS)`（`LOCAL_CACHE_TTL_MS = 5 分钟`）。LRU 命中仍先经过 `DoubanLinkIndex` 有效性判断，但不重复读取磁盘缓存与解析 JSON。
- 命中时只叠加豆瓣中文标题与独立豆瓣评分；保留 TMDB 海报、背景图、TMDB 评分、`workId` 与 `siteKey`。
- 无记录、`NOT_FOUND`、`AMBIGUOUS`、详情被 LRU 淘汰或缓存损坏时原样返回 TMDB 卡片。
- `VodCatalogPaneController` 在网络结果、磁盘兜底快照与后台刷新结果进入 UI 前于 IO 线程调用叠加；不在 `onBindViewHolder` 或主线程读取磁盘。
- 从 L2 返回 L1 时，`resumeVisibleCategoryIfNeeded` 通过 `refreshVisibleCategoryLocalOverlay` 在 IO 线程重新叠加当前列表，再通过 `VodCatalogCoordinator.applyLocalWorkOverlay` 原地替换同作品摘要，保持页序、分页边界与焦点。
- 保存磁盘快照时写入未叠加的 TMDB 作品，避免把一次本地豆瓣增强固化为 TMDB 元数据。
- `VodMetadataDiskCache` 在 `DOUBAN_DETAIL` 池写入、删除、裁剪驱逐或清空后于池锁外回调 `onDoubanDetailInvalidated`；overlay 按 `doubanId` 精确移除对应 LRU 项，收到 `null` 时清空整个 LRU。`VodHostWiring` 负责把缓存回调接到当前 overlay 实例。

## 11. 离线映射（LVDM）与手动更新

### 11.1 `DoubanOfflineIdMap`

离线映射位于 `filesDir/vod_metadata/douban_tmdb_map.bin`，零 SQLite、零 `MappedByteBuffer`，使用 `LVDM` v1 Big-Endian 格式：

| 区域 | 字节 | 内容 |
|---|---|---|
| Header | 16 | `magic = 0x4C56444D`（`"LVDM"`）、`version = uint16(1)`、`flags = uint16(0)`、`recordCount = uint32`、`builtAtSec = uint32` |
| Record | 每条 8 | `key = (mediaTypeBit << 30) or (tmdbId & 0x3FFFFFFF)`（bit30：0 = MOVIE，1 = TV；bit31 恒 0），按 key 严格升序；`value = doubanId`（`uint32`） |

- 文件长度严格等于 `16 + recordCount * 8`；读取 `value` 时按 `int.toLong() and 0xFFFF_FFFFL` 还原无符号十进制字符串。
- 并发读使用 `ReentrantReadWriteLock` 读锁 + `RandomAccessFile` 二分查找；`replaceAtomically` 持写锁，先校验完整临时文件（文件头、长度、全部记录 key 严格递增且 `value > 0`），校验失败删除临时文件并返回 `false`、旧有效文件不受损；校验通过原子 `renameTo` 替换并失效头缓存。
- `metadata()` 按 `lastModified + length` 缓存校验后的文件头，文件缺失/空/截断/错误魔数/不支持版本/长度不符统一返回 `null`；`lookup` 对非法 `tmdbId`、`UNKNOWN`、缺失与坏文件安全返回 `null`；`clear()` 写锁删除文件并重置缓存。未部署映射文件时客户端零报错、零额外开销，回落 P0 / 冷路径。

### 11.2 离线映射构建脚本

`scripts/build_douban_offline_map.py` 纯 Python 3 标准库实现（`urllib.request`、`json`、`struct`、`gzip`、`hashlib`、`argparse`、`time`）：

- **输入**：默认分页查询 Wikidata SPARQL（电影 `P4947` + `P4529`、剧集 `P4983` + `P4529`，合规 `User-Agent`，`429` / `504` 指数退避）；离线模式通过 `--input-movie-json` / `--input-tv-json` 读取本地 SPARQL JSON，CI 可复现且单测零网络。
- **过滤规则**：SPARQL 用 `FILTER NOT EXISTS { ?item wdt:P31 wd:Q3464665 }` 剔除单季条目，并对 P4529 语句 `pq:P1545` 序号非 `"1"` 的记录丢弃；仅保留纯数字且 `1..0x3FFFFFFF` 的 TMDB ID 与 `1..0xFFFFFFFF` 的豆瓣 ID；同一 `(mediaType, tmdbId)` 对应 `>= 2` 个不同豆瓣 ID 时整组丢弃并统计；相同键值对去重。
- **输出**：按编码后的 32 位 key 严格升序写 `douban_tmdb_map.bin`，同步生成 `douban_tmdb_map.bin.gz` 与 `manifest.json`（含 `schema_version: 1`、`format: "LVDM"`、`record_count`、`built_at_sec`、`raw_size_bytes`、`gzip_size_bytes`、`raw_sha256`、`gzip_sha256`、电影/剧集计数与统计）；支持 `--max-records` 截断与 `--built-at` 固定时间戳。脚本本身不随应用运行，生成物由发布流程/手动下载提供。

### 11.3 `DoubanOfflineMapUpdater`

`DoubanOfflineMapUpdater(offlineIdMap, tempDir, manifestUrl = DEFAULT_MANIFEST_URL, httpRequester)` 只在设置页用户显式触发时运行，默认清单地址为 `https://github.com/arbaleast/livetv/releases/download/douban-offline-map/manifest.json`：

- **HTTPS 门禁**：`manifestUrl` 与清单内 `download_url` 必须为合法 `https://`（拒绝 `http://`、userinfo、缺 host 与非法 scheme）；未提供 `download_url` 时默认取清单同目录 `douban_tmdb_map.bin.gz`。重定向最多 `3` 跳且逐跳仅允许 `https -> https`，禁止 `https -> http` 降级。
- **Manifest 校验**：要求 `schema_version == 1`、`format == "LVDM"`、`record_count > 0`、`built_at_sec > 0`、两个 64 位十六进制 SHA-256、`gzip_size_bytes <= 5 MB`、`raw_size_bytes <= 16 MB`，且 `raw_size_bytes == 16 + record_count * 8`。
- **防降级**：本地 `metadata()` 存在且 `remote.builtAtSec <= local.builtAtSec` 且 `remote.recordCount == local.recordCount` 时返回 `AlreadyUpToDate(local)`，不下载 `.bin.gz`。
- **流式校验**：下载 `.bin.gz` 到临时文件，实时计算 SHA-256 并限制 `5 MB`（超限立即中止）；用 `GZIPInputStream` 流式解压到临时 `.bin`，实时计算 SHA-256 并限制 `16 MB`（防 zip 炸弹）；比对 gzip/raw 的大小与 SHA-256，最后校验 LVDM 头（magic/version/recordCount/builtAtSec/长度）后调用 `replaceAtomically(rawTmp)`。
- **失败保旧**：任意失败清理全部临时文件，绝不删除或覆盖本地既有有效 `.bin`；结果类型 `Success` / `AlreadyUpToDate` / `Failure(reason)`，`Failure` 原因枚举覆盖 `INVALID_URL`、`INVALID_MANIFEST`、`DOWNLOAD_FAILED`、`TOO_LARGE`、`SIZE_MISMATCH`、`CHECKSUM_MISMATCH`、`INVALID_MAP`、`IO_ERROR`。

## 12. 设置页与连通性检测

- TV 端 `VodMetadataSettingsDialog` 与手机端 `MobileSettingsActivity` 均提供“豆瓣数据源”三态入口（`关闭` / `本地直连` / `自建代理`）。手机行副标题按模式展示 `已关闭（仅使用 TMDB）` / `本地直连` / `代理：{host}`；TV 用 D-Pad 可聚焦的循环切换按钮动态显隐对应控件，保留原焦点回收与按钮导航链路。
- 切换 `关闭` 隐藏输入项仅保留保存；`本地直连` 展示直连说明、可选掩码 Cookie 输入框（提示“仅存本机，不写入备份与日志”）与离线映射状态/更新/清除；`自建代理` 保留代理地址、掩码 Token、`/healthz` 测试连接，并共用离线映射状态/更新/清除。离线映射状态显示未安装或条数与 `YYYY-MM-DD` 日期。
- 列表副标题不显示 Token 或 Cookie。`DIRECT` 保存 Cookie 走 `setDoubanDirectCookie`（剔除 `\r`/`\n` 并 trim）；`PROXY` 保存时校验合法代理地址并写 Base URL、Token 与模式；`OFF` 仅写模式并保留既有代理/直连配置。任意模式/ Cookie 变化触发配置监听器重置熔断器与在途表。
- 更新映射与清除映射、`/healthz` 均在 IO 线程执行并禁用按钮防重复点击；更新失败按原因文案展示，不泄露 Cookie 或 Token。
- 测试连接调用 `VodHostWiring.checkDoubanProxyHealth` → `ProxyDoubanTransport.checkHealthz(baseUrl, token)`，在 IO 线程发送 `GET /healthz`，独立超时 3 秒，携带 `Accept` 与可选 `Authorization`；结果展示连接正常、鉴权失败、不可达或地址非法，并附带耗时。该探针不改变 `DoubanCircuitBreaker` 状态。

## 相关文档

- [点播数据架构]({{< relref "/docs/develop/data/vod" >}})
- [点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})
- [点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})
- [点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})
- [版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})
