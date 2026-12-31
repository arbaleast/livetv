---
title: 点播数据架构
linkTitle: 点播数据架构
description: 点播作品元数据、统一剧集、后台播放候选、归并、安全与缓存边界
weight: 30
aliases: ["/docs/develop/data/vod-architecture-and-cache"]
params:
  doc_status: implemented
---

本页界定点播数据与领域层的稳定契约：作品身份、元数据归并、统一剧集、按集播放候选、后台提供者调度与缓存边界。播放开始后的会话、故障转移与换一条归[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})，各提供者的解析规则见[点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})，界面交互见[点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})，验收口径见[点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})。

> [!IMPORTANT] 工程边界
> 前台发现、分类、搜索与详情由 TMDB、豆瓣等元数据组织。`ikanbot`、`ncat22`、`xingfan`、`xifang`、`jisuzhuiju` 在后台承担播放候选发现与解析。元数据不暴露提供者标识，界面只看到作品、剧集与当前播放来源的可读信息；来源字段的内部落盘与诊断展示边界见[点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})。

## 1. 数据模型

点播使用独立领域对象承载作品、元数据、剧集与播放候选，不复用直播的 `Channel` 与 `ChannelCategory`。对象之间按作品身份和季集身份关联，不按提供者目录建立平行作品。

```mermaid
flowchart TD
  work["VodWork<br/>作品身份"] -->|"外部映射"| ext["VodExternalId<br/>外部身份"]
  work -->|"归并"| meta["VodMetadata<br/>元数据字段"]
  work -->|"按季组织"| season["VodSeason<br/>季级身份与剧集排序"]
  season -->|"按季集展开"| episode["VodEpisode<br/>统一剧集"]
  episode -->|"按集映射"| candidate["VodPlayCandidate<br/>播放候选"]
  metaSource["TMDB / 豆瓣"] -.->|"提供与更新"| meta
  provider["后台播放提供者"] -.->|"解析与回写"| candidate
```

| 对象 | 责任 | 关键约束 |
|---|---|---|
| `VodWork` | 作品身份 | 持有稳定 `workId`、`mediaType` 与季引用；电影没有季，剧集通过 `VodSeason` 组织。跨源映射必须携带 `seasonNumber`，严禁跨季错配评分或剧集。不得写入站点、提供者或来源标识。 |
| `VodExternalId` | 外部身份映射 | 只保存经过验证的 `tmdbId`、`doubanId` 及其关联；关联只能通过 IMDb ID 桥接或显式映射表建立，不能凭中文标题相同自动合并；同一个外部 ID 不得指向多个冲突的 `workId`。 |
| `VodSeason` | 季级身份与剧集排序 | 持有 `seasonNumber`、季标题、季海报、Specials 标识与季内剧集排序规则，支撑收藏、选集与续播；季身份通过作品与季对象关联，不用 `seasonNumber` 字符串拼接。正片按集号排序，特别篇按 Specials 标识独立分组，不混入正片；缺失集不补造。 |
| `VodMetadata` | 元数据字段 | 承载标题、原始标题、简介、海报、背景图、年份、地区、类型、演职员与评分等归并字段，同时记录字段来源与更新时间；TMDB 与豆瓣评分分别保存，不混算；元数据请求失败时保留已有字段并可重试。 |
| `VodEpisode` | 统一剧集 | 由作品、季对象与集号确定逻辑身份，并维护该集的可播候选映射；只展示元数据返回的真实剧集，缺集不补造。 |
| `VodPlayCandidate` | 按集播放候选 | 承载后台为某一集解析出的线路、清晰度、可读展示名、优先级、健康状态与内部提供者/站点/来源引用；作为后台调度对象，不向界面暴露为来源选择器。内部标识不作为用户可见的来源列表展示；`siteKey`、`providerId` 和线路身份在观看历史、快照、质量统计与脱敏诊断中的实际落盘边界见[点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})。 |

`workId` 是元数据作品的身份键，不等于任一提供者的页面 ID。作品标题只用于展示；归并与候选匹配依赖 `VodExternalId` 中经过验证的外部 ID、媒体类型与季集身份，不能仅凭标题建立关系。`VodSeason` 是收藏、选集与续播的季级引用对象；`VodEpisode` 的季与集身份来自元数据，播放候选只挂到对应剧集，不为缺失集创建占位对象。

## 2. 元数据组织与归并

- **可插拔适配层与职责**：`MetadataProvider` 是可插拔的元数据适配层。TMDB 负责热门、趋势、分类发现、作品基础身份、原名与海报/背景图；豆瓣只作为可选的中文标题、中文简介与独立评分补充，不承担目录发现职责。TMDB 支持配置 API Key 或受控反向代理；豆瓣具备缓存、限流退避与失败静默降级，不作为应用启动强依赖。
- **接口授权与使用限制**：元数据请求只走经授权的 API 或受控反向代理，遵守上游调用配额、访问频率与许可范围；豆瓣接口仅在授权与限流约束下使用。未经许可的页面抓取不得作为默认方案，也不得绕过鉴权、挑战页或配额。
- **发现页摘要与默认播放**：L1 卡片只展示单一主评分，主评分取 TMDB，缺失时回退豆瓣，均缺失时不展示评分占位；主视觉立即播放的电影直接起播，电视剧有本地观看记录时按记录的逻辑季集与续播位置继续，无记录时默认使用第 1 集。收藏、历史与续播只保存逻辑作品、季、集身份与位置，不保存媒体地址。分类切换与从详情返回时，由界面保持分类、滚动位置与焦点恢复。
- **图片缓存**：海报与背景图按来源授权范围缓存，记录来源、获取时间与失效策略；不绕过图片授权，不将缓存图片用于未授权分发。
- **字段优先级**：中文标题与中文简介可由豆瓣补充，TMDB 兜底；原名、海报与背景图以 TMDB 为主；上映时间、地区与演职员以 TMDB 为主、豆瓣补充。TMDB 与豆瓣评分严格独立保存，不混算为单一分数。
- **外部 ID 映射**：`VodExternalId` 的 `tmdbId` 与 `doubanId` 只能通过经过验证的映射关系（如 IMDb ID 桥接或显式映射表）建立关联；未建立映射时，即使中文标题相同，也不得自动合并。一个外部 ID 不得同时指向多个冲突的 `workId`；发现冲突时保留已有映射并拒绝新映射，进入待确认或错误处理。
- **归并规则**：只按经过验证的外部 ID 映射归并同一作品，并用季集身份校验；标题、年份与类型只参与校验，不单独触发自动匹配。无法确认对应关系时保留为两个作品或退回重试，不把不同作品合并。
- **冲突处理**：字段冲突时按来源优先级与更新时间取较新的可信值，并记录来源；海报等展示字段失败时保留其他元数据。归并结果写入缓存，后续请求复用。
- **季级对齐**：TMDB 为 `Series -> Season` 两级，豆瓣与后台播放提供者为按季独立条目，映射必须携带 `seasonNumber` 并关联 `VodSeason`。剧集按季对象与集号对齐；特别篇以 Specials 标识独立分组与排序，不填入正片集数；跨季条目不得合并评分或剧集。电影只保留单一作品信息，不生成剧集列表。
- **失败降级**：任意一方失败或限流时，另一方独立提供其允许的字段，不阻塞播放；TMDB 发现或基础元数据不可用时优先读取缓存，豆瓣只补齐中文标题、简介与独立评分；没有缓存且请求失败时显示元数据错误与重试，不进入没有元数据的空壳详情，也不改用豆瓣目录发现。元数据服务恢复后按请求刷新，不做后台定时轮询。

双源协调层、豆瓣匹配、独立熔断、缓存分池与 L2 渐进式加载的当前实现规格见[双源元数据与 L2 渐进式加载]({{< relref "/docs/develop/data/vod-metadata-dual-source" >}})。

## 3. 后台播放提供者与调度

- **提供者清单**：`ikanbot`、`ncat22`、`xingfan`、`xifang`、`jisuzhuiju` 为生产启用的后台播放提供者。提供者不在前台生成目录，也不显示为可切换的来源列表。
- **调度顺序**：后台反查把 `sitePriority` 中的可用站点并发提交，并按优先级整理候选；播放层故障转移另用默认优先级 `ikanbot → ncat22 → xingfan → xifang → jisuzhuiju`，跨站阶段按该顺序推进。选择候选前先通过 `EXACT_MATCH` 与可用性门禁。任何调度都不得仅凭片名把孤儿作品换到另一个同名提供者。
- **反查门禁**：后台提供者从 `VodWork` 的规范化中文名、原名或别名、年份、`mediaType` 与 `seasonNumber` 反查候选，并用稳定外部 ID 校验作品与季集身份；缺少稳定身份、返回多个同等候选或季集冲突时拒绝自动匹配，保留待确认或失败状态。搜索页与目录页只作为后台反查入口，不构成前台作品来源。
- **按集调度**：一集可能没有候选，也可能只有部分提供者命中；映射只覆盖实际命中的集，失败影响该集或该候选，不整站删除其他集的候选。
- **整季并行检查与 L2 / L3 共享在途查询**：`VodWorkCandidateResolver` 对所有适用源并行执行按季反查并统一复用 `VodEpisodeNumberMatcher` 规范化集号对齐（严禁按数组下标归位），每完成一个源即渐进更新状态；L2 与 L3 共享按 `(workId, seasonNumber, siteGateVersion)` 的在途查询（Single-Flight）与有限 TTL 内存缓存。完整且 `failedSites` 为空的快照按 300 秒完整缓存；含 `failedSites` 的残缺快照只允许缓存“已命中的健康剧集候选”供复用：查询目标集已全部落在 `availableEpisodes` 时直接命中，目标集缺失时必须放行网络重新补抓，严禁把残缺快照当 `isFinal = true` 判为无源，也严禁把失败或超时产生的 `UNKNOWN` 缓存为 `NO_MATCH`。点击进入 L3 时直接复用在途或可用缓存结果而不重复发网。最终播放解析、首帧验证与故障转移仍由 L3 执行；Non-Goal：客户端不做后台定时轮询巡检，L1 列表项不触发后台播放提供者探测。
- **统一控制面与 xingfan 收编**：后台提供者的目录、搜索、详情、解析与播放页请求统一经 `PinnedHttp1ControlClient` 与 `DnsPinnedSocketConnector`，每跳重新解析并只按已校验地址建连；`xingfan` 的 `XingfanCatalogLoader` 与 `XingfanSourceAdapter` 默认取数实现使用同一控制面，测试仍通过 `XingfanHttpFetcher` 注入合成响应。重定向按 `followRedirects` 与 `allowedRedirectHosts` 的组合执行：`ikanbot` 与 `jisuzhuiju` 不跟随；`xingfan` 只允许 `www.xingfan.cc`、`xingfan.cc` 与 `new.playerla.com` 的 HTTPS 主机，拒绝 `back.playerla.com` 挑战主机、跨域目标与协议降级；`xifang` 只允许 `www.xifanys.com`；`ncat22` 的名单为空，仍受 HTTPS、地址安全与最大跳数校验约束。站点请求头仍只发送到 `VodSiteEndpointConfig.exactSiteHeaderHosts` 声明的精确主机。
- **控制面响应与重试语义**：控制面客户端按响应 `Content-Type` 的 `charset` 解码正文（UTF-8、GBK、GB2312、GB18030、ISO-8859-1，缺失或未知时按 UTF-8），在响应体上限内解压 `gzip` 或 `deflate`，不支持或叠加未知编码时 fail-closed。瞬态 `GET` 只允许一次受总超时预算约束的重试；`4xx`、重定向拒绝、安全拦截与解码/契约错误不重试。控制面每次尝试以 `LTV.NetDiag` 输出同源脱敏字段，`xingfan` 站点与解析端点统一归入 `hostClass=xingfan`。

## 4. 按集可播候选

- **候选内容**：`VodPlayCandidate` 包含媒体请求所需的安全地址、格式或清晰度信息、必要的播放期请求头限制与内部提供者引用。签名 URL、Token 与请求头不写入历史、收藏、快照或跨会话缓存。
- **候选顺序**：候选按提供者优先级、已记录质量与当前可用性排序；确定性失效的候选由负缓存跳过，网络瞬断不进入永久失败。排序只决定一次播放的尝试顺序，不向界面暴露列表。
- **界面结果**：L2 仅对用户展示已确认的 `有源` 与 `暂无源` 提示（检查中、失败与映射不确定均隐藏状态），全部剧集随时可点击直接进入 L3；L3 复用在途或缓存索引后展示实际播放结果，全部候选不可用或无匹配源时显示明确错误与重试。界面不显示 `siteKey`、`providerId`、`sourceId`、`UNVERIFIED` 等内部状态，也不提供按提供者筛选。
- **精准失败**：单集无候选时只影响该集；同一作品的其他集仍可播放。析构或过期候选按会话重新解析，不覆盖其他剧集的映射。
- **负缓存键**：短期负缓存使用 `VodLineNegativeKey(siteKey, lineId)`；`lineId` 默认由 `providerId`、`sourceId`、`episodeId` 拼接，`normalizedRouteKey` 是可选段，当前播放故障转移未传入该段。缓存只在确定性失效时写入，不缓存签名 URL；403 / 404 / 410、契约不符、地区或角色限制、TLS 或安全拒绝与空可播来源写入，网络瞬断、401、签名过期重取、匹配歧义与用户取消不写入。限流错误进入提供者冷却，明确无权限或地区限制立即终止当前会话，不存在提供者级停止状态；单集失效不推导为整站不可用。

## 5. 请求与安全

- **元数据请求与播放请求分离**：TMDB、豆瓣请求使用元数据适配器；提供者目录、详情、解析与播放页请求使用播放提供者适配器。两类请求的地址、请求头、超时与错误边界互不复用。
- **请求头隔离**：元数据请求头只能发往元数据 API 域名；提供者站点请求头只能发往策略声明的精确域名，不进入媒体分片、密钥或海报请求。媒体请求只使用显式注册的播放期头策略，跨主机重定向后重新判定。
- **URL 安全**：播放候选只接受 HTTPS 媒体地址；逐跳校验重定向目标，拒绝私网、环回、链路本地、组播、保留地址与歧义主机。DNS 解析后校验全部地址并按已校验地址建连，保留原主机名与 SNI。
- **控制面多地址排序与坏节点短期降权**：控制面建连在全量地址安全校验通过后，按四桶保序排列（`健康 V4 → 冷却中 V4 → 健康 V6 → 冷却中 V6`）。冷却表达的是近期出现过瞬态失败而非不可用，双栈环境下优先用可用的 V4（包括冷却中的 V4）试探，避免一次 V4 抖动后立刻被不可达或高延迟的 V6 抢占单次请求预算；没有 V4 候选的纯 IPv6 环境仍按 `健康 V6 → 冷却中 V6` 的原预算建连。多地址探测按剩余候选分配时间片，避免前序失败地址耗尽整次请求预算。DNS 解析计入请求的绝对 deadline 预算，提交到共享的严格有界守护解析池；默认池提供 16 条守护线程与 64 深度有界队列，覆盖六站并发、lxyy 四源并发与 L2 后台刷新，解析池饱和时快速失败并归类为 DNS 超时，不创建无界线程，也不触发 0 ms 盲重试。`PinnedHttp1ControlClient` 与 `PinnedManifestPrefetchClient` 默认构造在客户端生命周期内复用一个 `DnsPinnedSocketConnector`，同一主机并发请求与重定向跳共享在途单飞表；每次 IP 建连/TLS 尝试与每跳 HTTP 连接的取消关闭钩子在对应 `finally` 中立即 `unregisterClose`，token 不滞留已关闭 Socket 引用。同一主机的在途解析按单飞合并，多个等待方各自按剩余 deadline 等待；单个等待方取消只移除自身并立即返回，最后一个等待方离开时才中断底层解析。取消令牌触发时立即唤醒等待方、丢弃迟到结果，等待超时则按超时返回且不再尝试后续建连。纯内存冷却表按 `(normalizedHost, port, canonicalIp)` 隔离、有界淘汰、默认冷却 90 秒，仅在建连/TLS 或 HTTP 响应读取遇到瞬态超时/握手失败/网络异常时写入冷却（4xx、安全拦截与解析错误不写入），节点一旦成功响应立即清除冷却，单地址冷却时仍兜底尝试；严禁将 IP 落盘或在诊断日志中输出真实 IP。已发起的控制面请求被取消中断时，诊断错误类别记为 `cancelled`，不重试、不将地址写入冷却、不写负缓存；发出网络请求前已取消则直接返回且不产生诊断事件。
- **签名生命周期**：签名地址只存在于当前会话；仅当签名或临时令牌明确过期时按会话预算回源重新解析，重取次数耗尽后按当前候选顺序转移。明确无权限或地区限制时立即停止当前提供者，不重试、不跨站规避，也不尝试绕过。签名地址不写磁盘，也不跨会话复用。
- **禁止绕过**：不执行页面脚本，不打开 WebView，不绕过挑战页、地区限制、角色校验或人机验证，不接入网盘、磁力、DRM 或私有解密流。
- **控制面脱敏观测**：控制面请求不输出 URL、域名、查询串、请求头或真实 IP；诊断只保留阶段、归一化主机类别、地址族、DNS 返回数量、节点层级、尝试次数、HTTP 状态码、错误类别、耗时与重定向类别。

## 6. 缓存、错误与降级

- **元数据入口三态**：元数据服务未配置时隐藏点播入口；已配置但网络暂不可用且存在本地缓存时，优先展示缓存，不隐藏已使用的入口；无缓存且请求失败时，展示错误与重试，不显示空壳详情。
- **元数据缓存**：作品与季集元数据按经过验证的外部 ID 持久化缓存在 `filesDir/vod_metadata/`（`VodMetadataDiskCache`），记录来源与更新时间；读取采用 stale-while-revalidate（SWR），先返本地快照再按需后台静默刷新，失败保留旧值，详情见第 7 节。海报与背景图缓存遵循来源授权范围与图片缓存规则。
- **候选映射缓存**：按集映射只在进程内保留短期结果，键包含作品、季、集与提供者维度；策略版本或提供者停用后相关结果失效。残缺快照可保留已命中集引用，但每次以目标集是否在 `availableEpisodes` 决定“直接复用”还是“重新补抓”；完整快照（无 `failedSites`）保持 300 秒命中。签名 URL 不进入缓存摘要。
- **三层缓存职责**：元数据磁盘缓存落在 `filesDir/vod_metadata/` 保存作品与季集快照，60 秒会话内存缓存由 `VodSessionCacheResolver` 持有解析会话，[VOD 磁盘媒体缓存]({{< relref "/docs/develop/player/vod-media-cache" >}})落在独立 `cacheDir/vod_media_cache/` 仅保存传输层媒体字节区间；三层互不替代，签名 URL、播放会话、AES-128 Key 与 `exo_redir` 重定向元数据严禁落盘。
- **控制面解析复用**：`IkanbotCatalogLoader` 由站点装配与播放适配器共享同一进程内单例，对成功解析的播放源列表维护有界 LRU 内存缓存与同作品并发单飞（Single-flight）；采用单调时钟绝对过期（默认 60 秒，命中不续期），失败结果不缓存、严禁落盘与写敏感日志。403/410 触发重解析时，`VodSessionCacheResolver` 将 `forceRefresh = true` 全链路穿透至底层加载器以绕过内存缓存重新发网。
- **会话缓存强刷隔离**：`VodSessionCacheResolver` 保留全局 `cacheEpoch` 处理按站失效与全局清空，并维护按缓存键隔离的 `keyGenerations`。`forceRefresh = true` 只递增目标键代次；写回同时校验全局 epoch 与目标键 generation，防止慢普通请求覆盖已完成的强刷结果，也不阻断其他键的并发有效写回。
- **候选聚合快照**：`VodWorkCandidateResolver` 在锁内将站点集合、候选条目与 `siteResults` 复制为不可变快照，并以单调 `snapshotSeq` / `latestSnapshotSeq` 更新 `latestSnapshot`；锁外只执行索引构建等纯计算，超时读取在锁内取得一致副本，避免并发修改异常与旧快照倒退覆盖。
- **后台刷新等待者隔离**：`TmdbMetadataClient` 的后台单飞刷新逐个通知等待者，单个等待者的 `Exception` 不阻断其他等待者；`CancellationException` 继续向上传播，`Error` 不被吞掉。
- **稳定来源身份与跨季边界**：Ikanbot `sourceId` 基于稳定业务身份（`providerId` 与规范化线路 `flag`，同组重名时按原响应顺序序号消歧），与剧集列表内容解耦，避免连载更新导致 `sourceId` 漂移；`FileVodSourceQualityStore` 旧键冷启动自动重建，不影响按 `(workId, seasonNumber, episodeNumber)` 索引的本地播放历史。跨站季号与年份匹配遵循：`target=1` 兼容无季号单季剧且优先显式第 1 季；`target>=2` 严格拒绝无季号与异季，严禁将来源第 1 季静默回退到请求的第 N 季（N > 1），且优先使用 TMDB 单季 `airYear`（零额外 HTTP 请求），在季号精确一致前提下允许兼容整剧首播年 `seriesYear` 作为次级命中（同时存在时单季年严格优先）；电影请求（`target=null`）拒绝带季号剧集条目。
- **检索终态四态区分**：`VodWorkLookupResult` 明确区分确认无匹配（`NotFound`，全部已启用站点均完成有效检查且无匹配）与检索失败/未查明（`Failed`，存在站点超时/网络/403/解析失败且无任何已命中候选），避免上游瞬时故障被误报为无资源；只要任一站点成功命中候选，其余站点失败不覆盖成功结果。
- **质量记录**：播放层按提供者与来源记录聚合质量统计，用于候选排序；记录不含 URL、Token、Cookie、请求头或用户标识，网络不可用期间的重缓冲不扣分。
- **错误归一**：元数据错误、提供者反查错误与无候选分别进入元数据失败、映射失败与“暂未找到可播资源”；界面只消费归一后的状态，不读取上游错误文本。
- **磁盘边界**：落盘只保存可复用的元数据、海报图片、搜索历史与白名单质量聚合；不保存播放地址、签名参数、Cookie、请求头、原始 HTML 或完整查询串。存储位置见[数据架构存储边界总表]({{< relref "/docs/develop/data#storage-boundary-table" >}})，容量与有效期见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。
- **海报共享调度与真取消**：`VodPosterLoader` 通过共享引擎（全局默认 `4` 并发线程）统一调度各页面 Scope 句柄，禁止多页面各自新建独立线程池。同一 `cacheKey` 的在途字节下载按 URL 级 single-flight 合并，仅下载与写盘一次；每个在途请求维护活跃订阅者集合，`cancel(view)` 与 `cancelScope()` 仅移除订阅，仅当订阅者归零时才 `future.cancel(true)` 并断开当前 `HttpURLConnection`、中断重试等待；主动取消产生的异常严禁重试、严禁写入 `VodPosterFailureCooldown`。内存缓存键纳入尺寸桶（`cacheKey + bucket`），避免小图与大图互相击穿或覆盖。L1 在 `openDetail()` 前调用 `pausePosterLoads(keepUrl)` 保活目标图给 L2 合并并取消其余积压，`MobileMainActivity.onStop()` 调用 `pausePosterLoads(null)` 兜底，`onStart()` 仅恢复当前可见卡片未命中海报。
- **L1 首屏补页与末页判定**：分类页首屏数据不足以填满视口时允许有限自动补页，补页判定在 `ListAdapter.submitList` 的列表提交回调之后以及请求释放之后触发，并等到列表完成布局、可见子项就位后读取视口高度；补页期间首页或后续页在途、存在失败页、Footer 已进入终止态或达到补页上限时立即停止。请求释放只复用同一布局后校验入口，不得用 `submitList(currentList)` 重提交列表——`AsyncListDiffer` 每次提交都会递增 generation，未落地的列表 diff 会被判过期丢弃，使列表停留在空态。`hasMore` 以 TMDB Discover 每页返回数量为基准按整页返回判定，返回不足一整页即视为末页，避免末页之后继续拉取空页。补页上限与每页条数见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。
- **L1 滚动与切页节流**：列表处于 `SCROLL_STATE_SETTLING` 时，卡片只同步展示命中内存缓存的海报；未命中的卡片保留占位并移除旧订阅，不向磁盘或网络队列提交请求；滚动进入 `SCROLL_STATE_IDLE` 后只对 `firstVisible..lastVisible` 可见区间补齐未命中海报，命中内存缓存的卡片保持原图不闪烁。分类页切换时旧页关闭 `postersEnabled` 并取消该页已绑定卡片的在途请求，新页只对可见区间做局部刷新。内层分类 `ViewPager2` 保留相邻页预加载以维持横滑跟手，离屏分类页不发起海报请求。VOD 页切到直播页时调用 `pausePosterLoads()`，切回 VOD 页时调用 `resumeVisiblePosterLoads()`，离开 VOD 页期间不保留列表取图队列。

## 7. 元数据持久化 SWR

`VodMetadataDiskCache` 与 `TmdbMetadataClient` 已落地持久化 stale-while-revalidate（SWR）机制，存储目录位于 `filesDir/vod_metadata/`（初始化时静默清理旧 `cacheDir/vod_metadata/`）：

- **fresh / stale / expired 三态**：缓存条目保留写入时间与最近一次有效载荷；发现页分类列表 fresh 窗口为 6 小时，作品详情与分季剧集 fresh 窗口为 7 天，最大保留期为 30 天；超过 fresh 窗口但未超过最大保留期的条目为 stale（不因过期立即删除），超期或损坏条目按 expired 清理。条目数超过上限时按最近访问时间淘汰最旧条目，避免无界增长。
- **先读本地与后台静默刷新**：fresh 命中直接返回且零网络请求；stale 命中立即返回本地数据供首屏渲染，同时在后台 IO 线程发起静默刷新。用户主动点击刷新时以 `forceRefresh = true` 绕过 fresh 窗口强制拉取。
- **响应业务准入与防投毒**：TMDB 列表响应必须包含 `results` 数组与 `page` / `total_results` 基本分页字段，详情响应必须包含有效正数 `id` 与标题字段，分季响应必须包含 `episodes` 数组；含 `status_code` 非零、非空 `status_message`、`error` 或 `success=false` 的错误信封一律拒绝。结构合法但列表 `results` 为空的响应不写入 6 小时目录/搜索长缓存（搜索无结果仍正常返回空列表展示），仅结构合法且非空的列表响应进入长缓存；损坏/旧投毒缓存读取时按校验失败清理并按未命中处理。
- **并发合并与失败保旧**：同一缓存键的并发后台刷新合并为一次在途请求（Single-flight）；后台 SWR 必须先通过同一业务级 `parser` 与结构校验、且列表结果非空，才允许覆盖磁盘快照；刷新返回空数组、错误信封或结构异常时保留本地旧值不覆盖，不把已有内容的页面刷成整页错误，仅回传非阻断 `refreshFailed` 状态。会话缓存命中后的后台刷新等待者绑定发起方取消令牌，播放 `release()` 取消令牌后立即移除该等待者并停止共享查询，不在已释放会话后继续消耗站点预算。
- **世代与落盘边界**：后台刷新回包按分类/作品详情世代校验，旧世代结果不覆盖当前视图。写入前强拦截 Token、Cookie、`Authorization` 头与签名 URL 查询参数；容量与有效期见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，存储归属见[数据架构存储边界总表]({{< relref "/docs/develop/data#storage-boundary-table" >}})。

## 8. 播放诊断事件模型

`VodTraceRecorder` 是纯 Kotlin 的进程内诊断采集器，线程安全，只保留最近 20 次播放会话且总事件数不超过 256 条；记录只驻留内存，不落盘、不持有 Activity、Context 或 View 引用，进程退出即清空。播放层在 A→E 阶段写入结构化事件，控制面网络事件由 `PinnedHttp1ControlClient` 直接写入，并与 `LTV.NetDiag` 使用同一套脱敏字段。

| 阶段 | 采集位置 | 事件重点 |
|---|---|---|
| A 元数据与门禁 | 元数据结果、站点门禁与解析器入口 | TMDB / 快照结果、站点被门禁停用或跳过原因 |
| B 检索与匹配 | `VodWorkCandidateResolver` 的按站查询 | 各站耗时、空结果、标题年份不匹配、集号映射为空、解析失败、超时与安全拦截 |
| C 候选准备与解析 | `VodCandidatePreparationCoordinator`、`VodSourceResolver` | 候选准备胜负、解析成功或失败原因、解析耗时 |
| D Media3 首帧拉流 | `PlayerManager`、`VodPlaybackCoordinator` | 首帧 TTFF、403/404 快速切源与失败阶段，不读取媒体分片地址 |
| E 质量反馈与冷却 | `VodPlaybackFailoverController`、质量库与站点冷却写入点 | 是否写入质量库、跳过错记原因、节点是否进入短期冷却 |

- **事件字段**：每条事件只允许 `sessionId`、`generation`、`timestampMs`、`stage`、`siteKey` / `hostClass`、`ipFamily`、`dnsV4` / `dnsV6`、`ipTier`、`attempt`、`httpCode`、`errorClass`、`droppedReason`、`durationMs` 与 `redirect`（`none` / `same` / `cross`）。`siteKey` 与 `hostClass` 只保留归一化标识，不接收 URL、域名、路径、查询串或任意异常文本。B 阶段按站查询成功时写入原因码 `lookup_ok`。季节缓存命中并立即回调候选时，缓存内各站摘要以 `lookup_ok_cache_hit` 或 `<原因>_cache_hit` 重放进当前诊断会话的 B 阶段，保留命中站点与淘汰站点；`_cache_hit` 仅作为诊断后缀，不改变成功、淘汰与失败分类。
- **脱敏报告**：`formatSanitizedReport()` 由内存快照生成只读文本，禁止出现完整 URL、域名、查询参数、Token、Cookie、API Key、请求头或真实 IP；裁剪与转义在写入和格式化两处同时生效，测试用恶意输入覆盖这些串。报告按事件语义导出原因字段：生命周期标记（`metadata_entry`、`metadata_cache_hit`、`host_stopped`、`session_released` 等）、超时重试与成功里程碑（`lookup_ok`、`winner`、`prepared`、`first_frame`、`quality_written`）使用 `event=`；仅淘汰或失败原因（如 `gate_closed`、`no_result`、`title_year_mismatch`、`detail_failed`、`unsafe_url`、`playback_error`）使用 `dropped=`。
- **时间口径与幂等**：事件行的 `elapsedMs=` 是事件时间相对会话起点 `t=0` 的毫秒数，`first_frame` 等里程碑直接使用该值；`durationMs=` 保留单次解析或网络请求耗时；会话行的 `会话总时长=` 按最后事件时间减会话起点计算。同一 `sessionId` 的 `host_stopped` 只记录一条，重复回调不再追加事件。
- **A/B 归因边界**：A 阶段记录本次播放入口站点与元数据结果；详情页的 TMDB 元数据请求发生在播放会话创建前，不归属该次 `s1` 的 A→E 事件。默认 B 阶段优先级为 `ikanbot`、`ncat22`、`xingfan`、`xifang`、`jisuzhuiju`。`ncat22` 处于默认优先级与门禁白名单内，其 B 事件缺失时按加载器可用性、该季查询是否覆盖、会话录制状态与事件环形缓冲淘汰顺序排查。
- **C/D 归因分离**：C 阶段解析失败记录真实 `httpCode` 与细化 `errorClass`（白名单码，如 `contract_mismatch`、`geo_or_role_blocked`、`safety_rejected`、`aggregate_required`、`http_429`、`http_5xx`）；`VodResolveResult.Failure` 可携带可选的 `httpCode` 与 `detailCode`，沿用同一码形约束，不写 URL、查询串、Token、Cookie 或上游正文。D 阶段只记录媒体清单加载与播放器失败。`direct_entry` 首次解析失败归入 C 阶段，不写入 D 阶段 `playlist` 错误；`activeEpisodeRef` 赋值前的早失败路径沿用已知 `siteKey`，D/E 事件不出现空站点归因。
- **错记边界**：用户主动取消、退后台、手动切源、整机断网与本地 DNS 故障不写入质量失败，也不触发站点冷却；Stage E 只记录实际质量库写入结果、跳过原因与真实坏节点冷却。控制面冷却只由瞬态建连/TLS/读取超时或网络异常触发，`4xx`、安全拦截与解析错误不进入冷却。

## 9. 规划中（未实现）

> [!IMPORTANT] 规划中
> 以下诊断事件归因与结果摘要口径已拍板，尚未落入当前实现；播放会话边界见[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})，报告字段口径见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

### 9.1 事件归因与首帧幂等

- **世代归属**：B/C/D/E 诊断事件与控制面网络事件强制携带发起时捕获的会话标识与世代，缺省不回落全局活跃会话；旧世代迟到事件在写入采集器前丢弃，控制面事件同样遵循该口径。
- **首帧幂等**：`VodTraceRecorder` 对同一会话的 `first_frame` 里程碑做首次锁定，重复的首帧回调不再追加事件，与[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})中起播诊断缓冲的锁定语义对齐。

### 9.2 会话结果摘要口径

- **无模糊态**：会话结果摘要仅在 `ok` 与真实终态错误之间取值，不引入新的模糊状态。`quality_skip` 之后候选成功渲染首帧时摘要判为 `ok`；因无备选源进入阻断终态且无后续成功首帧时，摘要直接输出真实终态错误类别（如 `timeout`、`network_error`），不停留在运行中，也不因生命周期标记误判为 `ok`。

## 相关文档

- [点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})
- [点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})
- [点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})
- [点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})
