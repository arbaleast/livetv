---
title: VOD P2 内容模型与数据流设计
linkTitle: VOD P2 模型与数据流
description: 冻结 Meiju VOD 方案 B 的 P2 第一版内容模型、三级懒加载数据流、存储缓存边界与包边界，仅设计不改源码
weight: 35
---

本页冻结 VOD 方案 B 的 P2 设计：第一版最小内容模型、三级懒加载数据流与显式加载结果态、存储缓存边界、配置与包边界。第一版只落真实必需的纯 Kotlin 模型。播放源与播放线路复用 [P1 协议]({{< relref "/docs/design/vod-p1-protocol" >}})的瞬态对象，不另建持久化实体。本页只写设计，不改 `app/` 源码。所有类型示例与单测夹具均为脱敏合成值。

> [!IMPORTANT] 门禁状态
> 本页是待人工评审的 P2 设计稿。审核通过只冻结内容模型与数据流设计，不自动批准编码与真实内容接入。进入 P3 编码前仍需单独过审。审核前不改 `app/` 源码，不改[数据与领域层]({{< relref "/docs/develop/data/" >}})与界面层现状文档，不接真实站点内容。

## 1. 第一版最小内容模型

概念分六层，第一版只落五个纯 Kotlin 实体。播放源与播放线路不建实体，直接复用 P1 的瞬态对象。影视内容不扩展直播 `Channel` 与 `ChannelCategory`。

### 1.1 概念六层与 V1 落地取舍

| 概念层 | 职责 | V1 落地 | 取舍 |
|---|---|---|---|
| 站点 | 版本化配置与访问规则 | `VodSiteProfile` | 必需，落 `domain/vod/`，随包只读 |
| 分类 | 列表入口与分页归属 | `VodCategory` | 必需，落 `domain/vod/`，与直播分类分离 |
| 影视条目 | 作品元数据、海报、简介 | `VodWorkSummary`、`VodWorkDetail` | 必需，拆列表卡片与详情容器两个视图 |
| 剧集 | 作品下的单集 | `VodEpisode` | 必需，持有 P1 的 `VodEpisodeRef` |
| 播放源 | 聚合 ID 与解析入口 | 不建实体 | 复用 P1 `VodResolvedSession` 瞬态对象 |
| 播放线路 | 候选地址、优先级、有效期 | 不建实体 | 复用 P1 `VodLineCandidate` 瞬态对象 |

### 1.2 V1 实体字段契约

五个实体放 `domain/vod/`，纯 Kotlin，零 Android 与 Media3 依赖。字段只留通用项，不写任何站点的私有字段。

```kotlin
// domain/vod/ · 纯 Kotlin
data class VodSiteProfile(
    val schemaVersion: Int,
    val siteKey: String,
    val normalizedHost: String,
    val parserVersion: String,
    val categories: List<VodCategory>,
    val pagingStrategyId: String,
    val mediaUrlPolicyId: String,
    val headerPolicyId: String,
    val imageUrlPolicyId: String,
)

data class VodCategory(
    val siteKey: String,
    val categoryId: String,
    val name: String,
)

data class VodWorkSummary(
    val siteKey: String,
    val workId: String,
    val categoryId: String,
    val title: String,
    val posterUrl: String,
    val detailPageUrl: String,
    val badgeText: String = "",
    val subtitle: String = "",
)

data class VodWorkDetail(
    val siteKey: String,
    val workId: String,
    val title: String,
    val posterUrl: String,
    val synopsis: String,
    val episodes: List<VodEpisode>,
    val metaTags: List<String> = emptyList(),
    val sourceNames: Map<String, String> = emptyMap(),
)

data class VodEpisode(
    val title: String,
    val ref: VodEpisodeRef,
)
```

`VodEpisode` 只留标题与引用。站点、作品、源、集与播放页定位统一由 `ref` 承载，避免与 `VodEpisodeRef` 字段重复漂移。不提前增加界面用的 `episodeNumber`。

排序键不进实体。Adapter 解析详情页时产出带可选排序键的瞬态条目，Domain 纯策略消费该列表并产出有序 `VodEpisode`。该瞬态条目只在解析层流转，不进 V1 五实体集，不持久化，不进界面。

```kotlin
// 解析层瞬态条目，Adapter 产出，不持久化
data class VodEpisodeDraft(
    val title: String,
    val ref: VodEpisodeRef,
    val sortKey: Int?,
)

object VodEpisodeOrdering {
    // 入参：Adapter 解析详情页产出的原始条目列表，含可选 sortKey
    // 产出：统一排序后的剧集实体列表，不含排序键
    fun sorted(drafts: List<VodEpisodeDraft>): List<VodEpisode>
}
```

排序规则：全部条目都有 `sortKey` 时按该键升序稳定排列，同键保持输入顺序；只要有任一条目 `sortKey` 为空，整批保留 Adapter 输入的源站顺序。产出 `VodEpisode` 时只取 `title` 与 `ref`，`sortKey` 不进入实体。P3 的排序单测直接调用 `VodEpisodeOrdering.sorted` 并断言产出顺序，签名在此冻结。

`detailPageUrl` 让列表卡片在进程内显式定位详情页，不靠 `workId` 拼路径。`posterUrl` 在列表卡片与详情容器各留一份，由抓取结果直接写入。`VodWorkSummary` 的 `badgeText`（更新状态或清晰度角标）与 `subtitle`（地区、年份等弱化副信息）及 `VodWorkDetail` 的 `metaTags`（元信息胶囊）均为带默认值的可选展示字段，独立于纯片名 `title`，严禁将副信息拼接进 `title`。`VodWorkDetail.sourceNames` 以保持插入顺序的 `sourceId` 到可读源名映射承载站点播放源名称（不单独新建播放源实体），供界面在单源副文案与多源胶囊中直接呈现。

### 1.3 剧集引用的显式定位与进程内重建

`VodEpisode` 持有 P1 已冻结的 `VodEpisodeRef`。该引用含 `siteKey`、`workId`、`sourceId`、`episodeId` 与 `playPageUrl`。`playPageUrl` 是显式播放页定位。下表按场景写明 V1 支持范围。

| 场景 | V1 支持 | 依据 |
|---|---|---|
| 详情页打开后立即播放 | 支持 | 进程内已持有 `VodEpisodeRef` |
| 播放期间切集 | 支持 | 当前 VOD 会话持有剧集引用 |
| 应用重启后恢复上次剧集 | 不支持 | 不持久化播放定位 |
| 收藏后重启直达 | 不支持 | V1 无收藏存储 |
| 外部显式播放页 URL 重新打开 | 后续可扩展 | 需明确外部入口与重解析流程 |

`VodEpisodeRef` 保证当前进程内的播放定位不依赖目录缓存。跨进程恢复、收藏与续播依赖 3.4 节的延后持久化落地。

`Channel`、`ChannelCategory` 与直播目录双槽不接受 VOD 实体。VOD 不占用 `cctv:`、`mgtv:` 前缀，也不进入 `RoutingStreamResolver.isDynamicChannel` 判定。方案 B 的隔离边界见[接入设计]({{< relref "/docs/design/meiju-vod-integration-design" >}})。

## 2. 三级懒加载数据流与显式结果态

三级按需加载，禁止启动或刷新时同步抓完所有分页，也禁止预抓所有详情页。每级只在用户动作抵达时触发。

### 2.1 三级加载边界

| 级别 | 触发时机 | 输入 | 输出 |
|---|---|---|---|
| L1 分类与分页列表 | 打开分类、翻页 | `siteKey`、`categoryId`、页码 | `VodPageResult` |
| L1.5 站内搜索与分页 | 提交关键词、搜索结果翻页 | `siteKey`、规范化关键词 `query`、页码 | `VodSearchPageResult` |
| L2 作品详情与选集 | 打开具体作品 | `siteKey`、`workId` | `VodDetailResult` |
| L3 播放会话解析 | 点击具体剧集 | `VodEpisodeRef` | P1 `VodResolveResult` |

```mermaid
flowchart TD
    Cat["打开分类"] --> L1["L1 按 category + page 拉取<br/>返回 VodPageResult"]
    L1 --> Card["渲染列表卡片<br/>VodWorkSummary"]
    Card --> Open["打开作品"]
    Open --> L2["L2 按需拉取详情<br/>返回 VodDetailResult"]
    L2 --> Ep["选集列表<br/>VodEpisode"]
    Ep --> Click["点击剧集"]
    Click --> L3["L3 VodSourceResolver.resolve<br/>返回 VodResolveResult"]
```

L3 交给 P1 的解析委托，复用其线路选择、失败线路记忆与世代隔离，不在本层重做播放逻辑。

### 2.2 单次请求结果与目录快照分离

直播协调器用空列表忽略来兜底，无法区分部分分页失败与真实空目录。VOD 把单次分页请求结果与目录当前快照拆成两个模型。`VodPageResult` 只描述一次请求，`VodCatalogSnapshot` 描述目录当前累积状态，归属目录协调器。

```kotlin
enum class VodLoadError { NETWORK, TIMEOUT, PARSE, UPSTREAM }

sealed interface VodPageResult {
    data class Success(
        val page: Int,
        val works: List<VodWorkSummary>,
        val hasMore: Boolean,
    ) : VodPageResult

    data class PageError(
        val page: Int,
        val error: VodLoadError,
    ) : VodPageResult
}

data class VodCatalogSnapshot(
    val siteKey: String,
    val categoryId: String,
    val loadedPages: Set<Int>,
    val orderedWorks: List<VodWorkSummary>,
    val hasMore: Boolean,
    val failedPages: Map<Int, VodLoadError>,
    val loadGeneration: Long,
)

sealed interface VodDetailResult {
    data class Success(val detail: VodWorkDetail) : VodDetailResult
    data class Failure(val error: VodLoadError) : VodDetailResult
}

sealed interface VodSearchPageResult {
    data class Success(
        val page: Int,
        val works: List<VodWorkSummary>,
        val hasMore: Boolean,
        val totalCount: Int? = null,
    ) : VodSearchPageResult

    data class PageError(
        val page: Int,
        val error: VodLoadError,
    ) : VodSearchPageResult
}
```

站内搜索与分页契约：

- 内容适配器与加载层（如 `VodContentAdapter` / `XingfanCatalogLoader`）提供按关键词与页码检索的方法 `searchPage(query: String, page: Int): VodSearchPageResult`，直接复用 `VodWorkSummary` 实体与 `VodLoadError` 错误语义，不另起平行作品模型。
- 空白关键词在发起网络请求前直接拦截；`page == 1` 返回 `Success` 且 `works` 为空、`hasMore == false` 时进入无结果空态；`page > 1` 失败返回 `PageError(page, error)` 时保留已加载结果并允许尾部局部重试；`totalCount` 在上游页面可解析时透出，缺失时置空。
- 关键词变更递增搜索加载世代，旧关键词的迟到回包按世代丢弃，绝不污染当前搜索结果列表。

分页语义约定：

- 仅当 `page == 1` 返回 `Success` 且 `works` 为空、`hasMore == false` 时，目录进入真正的空目录态。
- 任一页返回 `Success` 且 `hasMore == false`（含 `page > 1` 返回空列表）时，标记到达末页，保留全部已加载页，绝不清空既有列表。
- 单页失败返回 `PageError(page, error)`，只把失败页码记入 `failedPages`，绝不覆盖或清空已加载的有效页快照。

协调器按每次 `VodPageResult` 更新 `VodCatalogSnapshot`：`loadedPages` 累加成功页，`failedPages` 记录失败页，`orderedWorks` 按 `siteKey + workId` 去重后保序，`loadGeneration` 随分类切换或刷新递增。

L2 详情链路对称：`VodDetailResult.Success` 更新详情缓存，`Failure` 只返回错误，不覆盖既有有效详情缓存。`detailPageUrl` 与 `posterUrl` 由 `VodWorkSummary` 与 `VodWorkDetail` 显式承载，不靠 `workId` 拼路径。加载期错误独立于 P1 的 `StreamResolveError`，因为列表与详情抓取不涉及播放。

### 2.3 去重、防重入、世代隔离与请求预算

- 跨页去重键是 `siteKey + workId`。翻页合并时按该键去重，保留首次出现的顺序。
- 同分类同页的在途请求去重。已有相同请求时复用在途回调，不重复发起。
- 单分类保留的最大内存页数与单次刷新的请求预算见[参数唯一权威表]({{< relref "/docs/reference/parameters" >}})，本页不写数值。超限先淘汰最旧页，再允许新页进入。

三级请求身份与世代边界：

| 级别 | 请求身份 | 世代边界 | 过期处理 |
|---|---|---|---|
| L1 | `siteKey + categoryId + page` | 目录加载世代，切分类或刷新递增 | 过期回包不得写入当前快照 |
| L1.5 | `siteKey + query + page` | 搜索加载世代，更换关键词或重新搜索递增 | 旧关键词迟到回包不得写入当前结果列表 |
| L2 | `siteKey + workId` | 详情请求世代，快速切换作品时递增 | 作品 A 的迟到回包不得覆盖作品 B 的页面状态 |
| L3 | `VodEpisodeRef` | P1 会话世代与加载世代，由解析委托与 `VodSessionController` 管理 | 过期结果不得提交到当前播放会话 |

旧世代的异步请求可自然结束或取消，但过期结果绝不得提交到当前界面或当前播放会话。

## 3. 存储与缓存边界

V1 的 VOD 数据以进程内存与随包只读配置为主，不新增数据库表；仅有两类可重建的磁盘缓存例外（海报字节与目录第 1 页兜底快照，见 3.5），均位于应用私有缓存目录，系统清理缓存后自然重建。归属类落在 `data/vod/`，与直播流的 `StreamRefreshCoordinator`、目录的 `ChannelCatalogStore` 分属不同实例，互不读写对方的存储。表中归属类为本设计拟引入，P3 编码时确定最终命名。

### 3.1 与存储边界总表逐项对照

下表对齐[存储边界总表]({{< relref "/docs/develop/data/#storage-boundary-table" >}})的分类口径：进程内存态、磁盘态、归属类、进程重启后、生命周期与清理。所有缓存与定位键以 `siteKey` 为前缀，避免跨站覆盖。

| VOD 数据 | 进程内存态 | 磁盘态 | 归属类 | 重启后 | 生命周期与清理 |
|---|---|---|---|---|---|
| 站点配置 | 解析后的 `VodSiteProfile` 注册表 | 随包 assets 版本化配置，只读 | 配置加载器 | 随包只读，重启重读 | 启动读取并做 schema 校验，未知版本或策略 ID 拒绝加载 |
| 分页列表快照 | 各分类已加载页的有序缓存，键 `siteKey + categoryId + page` | 仅第 1 页轻量兜底快照，见 3.5 | 目录缓存协调器 / 目录快照存储 | 仅兜底快照保留 | 内存按页数与短 TTL 淘汰，按站点失效；磁盘快照按独立 TTL 过期，阈值见 3.5 |
| 海报图片 | 解码后位图的内存 LRU | 私有缓存目录下的海报字节缓存（按写入时间淘汰） | 海报缓存 | 保留，系统清缓存后重建 | 内存按 LRU 淘汰，磁盘按写入时间淘汰并带 TTL，阈值见 3.5 |
| 作品详情缓存 | `workId` 到 `VodWorkDetail` 的缓存，键 `siteKey + workId` | 无 | 详情缓存协调器 | 不保留 | 按 TTL 淘汰，页失败不写缓存 |
| 播放会话缓存 | P1 `VodResolvedSession` 按 `VodEpisodeRef` 稳定键缓存 | 无 | 会话缓存协调器 | 不保留 | `forceRefresh` 主动失效，TTL 到期淘汰，阈值见参数表 |
| 影视搜索历史 | 最近搜索关键词有序列表 | 独立轻量本地偏好存储（与直播偏好隔离） | VOD 搜索历史存储 | 保留 | 按规范化关键词去重并最新置顶，限定最大条数，支持单条删除与一键清空，不落盘流地址或播放定位 |
| 续播进度、收藏、观看历史 | V1 无 | 无 | P3/P5 后置 | 不保留 | 只预留 `siteKey + workId + sourceId + episodeId` 稳定键，不建表 |

### 3.2 禁止落盘项

解析后的候选流地址、`VodResolvedSession`、临时鉴权与请求头严禁写磁盘。它们含时效凭据与第三方地址，落盘会绕过有效期与合规边界。V1 不为此建数据库表或偏好项。解析器读到的原始 HTML、播放定位与剧集列表同样不落盘；目录快照只允许保存 3.5 列出的作品摘要轻量字段。

### 3.3 按站点失效与全局清空

内存缓存支持按站点失效与全局清空两条路径。切站点或站点配置变更时调用 `invalidateSite(siteKey)`，只清理该站点的列表、详情与会话缓存，不影响其他站点。全局清空只保留给内存紧张场景，清空全部列表、详情与会话缓存，不动随包配置。

P1 与 P2 的缓存桥接归属：`data/vod/` 中的会话缓存协调器实现 P1 的 `VodSourceResolver` 接口，负责内存 TTL 缓存与 `forceRefresh = true` 主动失效。未命中或强制刷新时，协调器委托给无状态的 `VodSourceAdapter.resolve(ref)`。`VodSourceAdapter` 只做一次纯解析，不带缓存状态。

TTL 与容量阈值见[参数唯一权威表]({{< relref "/docs/reference/parameters" >}})。

### 3.4 延后持久化边界

本节指跨进程的用户数据（续播、收藏、观看历史）。3.5 的缓存属于可丢弃的性能副本，不承载用户数据，与本节互不替代。

跨进程重启的续播进度、收藏与观看历史留到 P3 与 P5。P2 只约定稳定定位键：剧集级为 `siteKey + workId + sourceId + episodeId`，作品级为 `siteKey + workId`。后续持久化据此无损定位到作品与剧集，不在 V1 提前建表。定位键与 [P1 协议]({{< relref "/docs/design/vod-p1-protocol" >}})的 `VodEpisodeRef` 字段一一对应。

### 3.5 海报缓存与目录兜底快照契约

本节冻结下一轮编码的默认契约。落地后，运行阈值同步进[参数唯一权威表]({{< relref "/docs/reference/parameters" >}})，落点同步进存储边界总表。缓存与落盘实现放 `data/vod/`，调度与回写放 `ui/vod/`，`domain/vod/` 保持纯 Kotlin。生产门控关闭时不创建任何缓存对象，也不读写缓存目录。

| 缓存 | 键与内容 | 容量与有效期 | 失效与自愈 |
|---|---|---|---|
| 海报内存 LRU | 规范化 `posterUrl` 为键，值为按卡片目标尺寸采样解码后的位图；3 列与 5 列网格按各自 `2:3` 目标宽高采样 | 上限取 `min(32 MB, maxMemory / 8)` | 超限按最久未用淘汰，系统低内存回调时清空 |
| 海报磁盘缓存 | 目录 `cacheDir/vod_posters/`，文件名为规范化 URL 的 `SHA-256` 十六进制，只存图片原始字节，临时文件写完后原子改名 | 上限 64 MB，超限按写入时间淘汰（FIFO，不因读取续期）至约 56 MB；有效期 7 天 | 到期、`403`、`410` 或解码异常立即删除该条目并回源重拉；同一 URL 在本会话内冷却 60 秒，冷却期内不重复重拉，防止死循环 |
| L1 内存缓存 | `siteKey + categoryId + page` 的页缓存，沿用目录缓存协调器 | 有效期 5 分钟（`300_000 ms`） | 过期后按未命中处理；刷新递增加载世代 |
| L1 兜底快照 | 目录 `cacheDir/vod_snapshots/`，每个 `siteKey + categoryId` 一个文件，只存第 1 页；字段限 `VodWorkSummary` 的轻量展示字段、页码与写入时间戳 | 有效期 30 分钟 | 原子写盘；文件损坏、版本不符或过期时删除并降级为普通加载，不抛到界面 |

海报键规范化规则：去除片段与无关查询，主机名小写，保留与图片内容相关的路径与查询。占位图与空串不进入任何缓存，空地址直接展示占位图。海报请求仍走 `imageUrlPolicyId` 的逐跳校验与独立线程池，缓存命中不绕过校验以外的任何安全约束，磁盘条目只在原始地址通过校验后写入。

L1 读取链路依次为：门控拦截，内存短 TTL，磁盘 30 分钟快照兜底，网络加载。快照命中只用于冷启动与弱网时立即展示，界面随即发起后台刷新；手动刷新与后台刷新都递增 `generation`，绕过旧快照并以新结果覆盖内存与磁盘，持有旧世代的回包一律丢弃，不写缓存也不更新界面。首页加载失败且快照仍在有效期内时，继续展示快照而不是空态；快照已过期则按普通失败处理。

L2 详情返回规范 `posterUrl` 后，需同步回写 L1 对应作品的摘要与海报缓存键，避免列表继续显示旧缩略图；详情的规范海报与列表海报不是同一地址时，两个键各自独立缓存，回写只负责更新列表摘要里的地址。

## 4. 配置、数据源适配与包边界

### 4.1 VodSiteProfile 最小字段契约

`VodSiteProfile` 是版本化配置。`siteKey` 是稳定键，`normalizedHost` 是规范化基础域名。`schemaVersion` 是配置结构版本，`parserVersion` 是页面解析器版本，两者解耦。四类策略 ID 分别指向分页与三类地址策略，职责对齐 P1。

| 策略 ID | 职责 | 对齐 P1 |
|---|---|---|
| `pagingStrategyId` | 页码推进、分页规则与末页判定 | P2 目录协调器 |
| `mediaUrlPolicyId` | 媒体地址安全：强制 HTTPS，拒绝 `userinfo` 与内网和保留地址，3xx 重定向逐跳复检 | 复用 P1 `VodUrlSafetyPolicy`，不把动态媒体 CDN 写成静态域名白名单 |
| `headerPolicyId` | 请求头隔离：严格限制允许附带请求头的窄主机集合 | 复用 P1 `HeaderHostPolicy` |
| `imageUrlPolicyId` | 海报图片安全与重定向校验：强制 HTTPS，防内网与保留地址，每次 3xx 后重新校验目标主机，失败降级占位图 | 独立策略，不与媒体策略混用，也不强绑静态 CDN 域名白名单 |

新增或变更站点随版本发布，启动从 assets 读取并做 schema 校验。未知 `schemaVersion`、未知 `parserVersion` 或任一未知策略 ID 均拒绝加载，不让配置进入目录。已知旧版本仅在显式声明兼容或迁移路径时允许加载。只有解析器版本验证通过的站点共用同一实现，版本不同必须提供对应解析器，不跨版本复用配置。

### 4.2 单向依赖边界

| 包 | 职责 | 依赖约束 |
|---|---|---|
| `domain/vod/` | 纯 Kotlin 模型、仓库与适配器接口、列表详情纯解析契约 | 零 `android.*`、`androidx.*`、`org.json` 依赖 |
| `data/vod/` | 配置加载、HTTP 抓取、内存缓存协调、具体适配器实现 | 依赖 `domain/vod/`，网络与框架代码留在此层 |

VOD 两侧与[架构红线]({{< relref "/docs/develop/architecture" >}})一致：判定逻辑留 `domain/vod/`，网络抓取放 `data/vod/`。`CompositeCatalogCoordinator`、`ChannelCatalogMerger`、`RoutingStreamResolver` 不接受 VOD 入参，VOD 目录走独立协调链路。新增影视源只加适配器实现与版本化配置，不改直播目录双槽与路由判定。

### 4.3 纯度守卫

`PlayerLayerPurityTest` 现有的 `domain/stream/` 零依赖断言覆盖直播流目录。`domain/vod/` 新增后纳入同类守卫，保持零 Android、Media3 与 `org.json` 依赖，直播模块对 VOD 零侵入。P3 新增或移动文件后跑 `--tests "*PlayerLayerPurityTest"` 守卫。

## 5. 海报与图片加载隔离约束

海报是外链图片。加载失败只影响卡片展示，不阻塞列表与详情渲染。图片地址按 `imageUrlPolicyId` 校验：强制 HTTPS，拒绝内网与保留地址，每次 3xx 重定向后重新校验目标主机，不绑定静态 CDN 域名白名单。校验失败或防盗链返回错误时展示占位图。图片策略与 `mediaUrlPolicyId` 的媒体策略相互独立，不混用。

列表滚动时图片请求与目录、播放请求分通道，使用独立并发与 Dispatcher 通道。限制图片并发数与解码尺寸，具体上限见[参数唯一权威表]({{< relref "/docs/reference/parameters" >}})。解码按卡片目标尺寸采样，避免大图占用内存挤占播放缓冲。内存与磁盘缓存的键、容量、有效期与自愈规则见 3.5。

## 6. 纯 JVM 单测矩阵

下表是 P2 进入编码前必补的纯 Kotlin JVM 单测。全部使用脱敏合成夹具，原始抓包与完整 HTML 不入仓库。

| 序号 | 用例 | 断言 |
|---|---|---|
| 1 | `VodSiteProfile` 合法性与版本拒绝 | 合法配置加载成功；未知 `schemaVersion`、未知 `parserVersion` 与未知策略 ID 被拒绝；已知旧版本仅在声明兼容时加载 |
| 2 | 单次请求结果与目录快照分离 | `page == 1` 空列表进入空目录态；`page > 1` 空列表标记末页并保留已加载页；`PageError` 只记失败页，不覆盖快照 |
| 3 | L2 结果态与字段映射 | `VodDetailResult.Failure` 不覆盖有效详情缓存；`detailPageUrl` 与 `posterUrl` 映射正确 |
| 4 | 跨站点缓存隔离 | 相同 `workId` 的跨站缓存不互相覆盖；`invalidateSite` 只清理目标站点；`forceRefresh` 覆盖旧会话 |
| 5 | 三级世代隔离 | 快速切分类丢弃 L1 过期回包；快速切作品丢弃 L2 过期回包；快速切集丢弃 L3 过期结果 |
| 6 | 列表解析、翻页推进与跨页去重 | `Success.hasMore` 正确推进页码；重复 `siteKey + workId` 被去重 |
| 7 | 剧集统一排序 | `VodEpisodeOrdering.sorted` 接收 `List<VodEpisodeDraft>`：全有排序键时升序且同键保序；任一为空时整批保源站原序；产出的 `VodEpisode` 不含排序键 |
| 8 | 缓存命中、淘汰与主动失效 | 命中未过期缓存；超限按最旧页淘汰；`forceRefresh` 覆盖旧会话 |
| 9 | 三套独立策略逐跳复检 | media、header、image 三策略在 3xx 后各自复检；image 策略不绑定静态 CDN 白名单 |
| 10 | 纯度守卫 | `domain/vod/` 零 Android、Media3、`org.json` 依赖，直播模块零侵入 |
| 11 | 站内搜索结果态、世代隔离与历史规约 | 空关键词不发请求，`page == 1` 空列表进空态，`page > 1` 失败保留旧结果；更换关键词丢弃旧世代回包；搜索历史去重、最新置顶、超上限淘汰与一键清空 |
| 12 | 海报缓存命中、过期与淘汰 | 命中不重复回源；过期条目被丢弃并重拉；磁盘超限按 `lastModified` 淘汰至低水位；规范化键使同一海报的等价地址共用条目；空串不入缓存 |
| 13 | 海报自愈 | `403`、`410` 与解码异常清除条目并回源；会话内冷却期不重复重拉；写盘中断不留下半截文件 |
| 14 | L1 兜底快照 | 命中返回第 1 页摘要；过期或损坏文件被清理并降级；不同 `siteKey + categoryId` 互不覆盖；快照内容不含流地址与原始 HTML |
| 15 | 快照世代隔离 | 手动或后台刷新递增世代后绕过旧快照并覆盖；旧世代回包不写内存与磁盘；门控关闭时零缓存读写 |

## 7. 门禁与边界声明

### 7.1 双门禁重申

设计门禁放行后，本页只冻结 P2 内容模型与数据流设计，不自动批准编码与真实内容接入。[接入设计]({{< relref "/docs/design/meiju-vod-integration-design" >}})的三层授权与生产门禁仍独立生效。P3 播放链路集成、生产内容接入与界面改造各自单独过审。审核前不改 `app/` 源码，不改数据与界面层现状文档。

### 7.2 待补文档门禁

文档静态检查 `node docs/scripts/check_docs.js --self-test && node docs/scripts/check_docs.js` 只查静态规则。本机未安装 Hugo，补装后运行 `--check-public` 验证 relref、页面生成与公开构建，列为待补门禁。通过前不视为文档校验完成。
