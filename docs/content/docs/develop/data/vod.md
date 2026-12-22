---
title: 点播数据架构
linkTitle: 点播数据架构
description: 说明点播内容模型、多站接入、请求安全、跨站匹配与缓存边界
weight: 30
aliases:
  - "/docs/develop/data/vod-architecture-and-cache"
---

本页界定点播数据与领域层的稳定契约：内容模型、多站接入、请求安全、跨站匹配与自动选源准入、错误与缓存边界。播放开始后的候选准备、重试、换线与故障转移归[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})，站点事实与解析规则见[点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})，双端交互见[点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})，验收见[点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})。

> [!IMPORTANT] 工程启用开关与安全边界
> `ikanbot`、`ncat22`、`xingfan`、`pomo` 是第三方公开站点，本仓库不对其内容授权、播放使用、分发与再传播作保证。`VodSiteGate` 是工程启用开关，也是上游改版、协议未实测或故障时的紧急停用开关（Kill Switch）。当前生产装配放行 `ikanbot`、`ncat22` 与 `xingfan`，`pomo` 默认关闭；`VodSiteRegistry.build` 默认使用 fail-closed 的 `VodSiteGate.Closed`。上线验收严格区分本地回环工程验证与真实外部站点协议实测两类工作，具体放行条件见[点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})。所有接入不执行页面脚本、不打开 WebView，不绕过地区限制、角色校验、反调试或人机验证。

点播用独立领域对象承载影视分类、作品、剧集、来源分组与线路，不复用也不扩展直播的 `Channel` 与 `ChannelCategory`。不提供声明式规则 DSL、远端热更新或脚本化适配层；不接入网盘、磁力、DRM、私有解密流、登录态与 Cookie 持久化；跨站自动起播只接受严格 `EXACT_MATCH`，孤儿或已下线来源不得仅凭片名静默替换为其他站点的同名内容。

## 数据模型

多站接入区分三层稳定身份：Catalog Site（`siteKey`）负责发现与浏览，Playback Provider（`providerId`）负责实际提供播放来源，Playback Line 是 Provider 在当次解析返回的一条可用流。三者及各自运行状态对应如下：

```mermaid
flowchart TD
  site["Catalog Site<br/>siteKey"] -->|"聚合多个"| provider["Playback Provider<br/>providerId"]
  provider -->|"当次解析得到"| line["Playback Line<br/>无持久标识"]
  site -.->|"目录、搜索与缓存分区"| siteState["站点快照与世代"]
  provider -.->|"来源分组、熔断与质量统计"| providerState["Provider 运行状态"]
  line -.->|"仅内存会话使用"| session["VodResolvedSession"]
```

| 概念 | 标识 | 生命周期 | 用途 |
|---|---|---|---|
| Catalog Site | `siteKey` | 长期稳定，注册表主键 | 目录、详情、搜索、缓存分区与站点切换 |
| Playback Provider | `providerId` | 长期稳定，来源级标识 | 来源分组、会话缓存维度、熔断与降级 |
| Playback Line | 无独立持久标识，仅当次解析候选 | 临时，随签名与解析结果变化 | 播放地址选择与故障切换 |

`siteKey` 与 `providerId` 不互为别名。同一站点可聚合多个 Provider，同一 Provider 可在不同站点出现，适配器与策略仍按 `siteKey` 归一化。线路不是稳定身份，不得写入历史、收藏或续播快照。

站点以版本化 `VodSiteProfile` 声明 `siteKey`、`parserVersion` 与分类、分页、媒体、请求头、图片策略标识，随包只读，启动时校验，未知版本或策略标识 fail-fast；`normalizedHost` 只用于配置身份说明，不替代 URL 安全策略。分类 `VodCategory` 与直播分类分离。`VodWorkSummary` 只承载列表卡片信息，不承载来源分组；`detailPageUrl` 显式定位详情页，不靠 `workId` 拼路径。`VodWorkDetail` 承载基础元数据与来源状态，结构化 `year`、`area`、`genres` 用于聚合匹配；`sourcesState` 是选集与来源状态的单一事实源，`episodes` 与 `sourceNames` 仍存在但只是为既有单站调用保留的临时兼容字段，界面收口后移除，新代码不得从它们另建第二套来源事实。剧集 `VodEpisode` 只保留标题与 `VodEpisodeRef`，同一来源的剧集按 `VodEpisodeOrdering.sorted` 排序：全部条目有排序键时升序稳定排列，任一条目为空时整批保留源站顺序。来源分组 `VodSourceGroup` 由 `sourceId`、`providerId`、`displayName`、`availability` 与剧集列表组成；`displayName` 是来源唯一用户可见名称，界面不得以 `sourceId`、`providerId` 或其他底层标识替代展示。界面与播放层只消费来源分组，禁止从 `episode.sourceId` 反推或另建分组。

`VodEpisodeRef` 含 `siteKey`、`workId`、`sourceId`、`episodeId`、可空 `playPageUrl` 与默认值为空的 `providerId`；它是会话、选集、续播与日志的唯一逻辑引用。`playPageUrl` 只允许承载单集播放页 URL，禁止写入直链媒体地址、签名地址或带 Token 的查询串；无单集播放页的站点通过 `resolvePlayback(ref)` 重取详情页或解析接口获得当次播放地址。

`sourceId` 与 `providerId` 必须锚定上游稳定字段，禁止使用列表下标、数组位置或展示序号；同一 `flag` 下的多条来源项保留为独立 `sourceId`，不得合并。不同来源的剧集数量按实际返回展示，禁止补造缺失剧集或把其他来源的剧集填入缺集。仅作导航或页面预览的分组不是播放来源，解析器不得将其提升为选集或立即播放默认来源；页面把导航区与来源区混排时，解析结果必须保留来源边界并按真实来源编号区分，无法确认来源身份时返回 `Failed` 或 `Ambiguous`，不得伪造来源或把空分组当作可播放来源。

来源可用状态固定为四态：

| 状态 | 含义 | 展示与自动选源约束 |
|---|---|---|
| `AVAILABLE` | 来源可解析，至少有一条可尝试线路 | 正常展示，可人工点击，参与自动选源 |
| `DEGRADED` | 部分线路或条目不稳定，但仍保留候选 | 弱化展示并提示“部分线路不稳定”，可人工点击并参与自动选源，不得表述为缺集 |
| `UNAVAILABLE` | 当前不可用，保留分组与已取元数据 | 置灰禁用并标注“暂时不可用”，不参与自动选源 |
| `UNVERIFIED` | 来源尚未验证 | 对用户隐藏，不参与自动选源 |

详情来源状态由 `VodAsyncSourcesState` 表达；只有 `Loaded` 且至少一个分组为 `AVAILABLE` 或 `DEGRADED` 时“立即播放”可用，其余状态不提供立即播放，只按状态展示重试、错误或候选选择。状态到界面元素的映射与交互见[点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})。

分页公开接口以整数 `page` 编排：`VodCatalogLoader.loadPage(categoryId, page)` 返回 `VodPageResult.Success(page, works, hasMore, pageCursor = null)` 或 `PageError(page, error, pageCursor = null)`。`pageCursor` 是站点画像的可选不透明游标，页码型站点缺省由 `page` 推导为字符串，只随结果用于游标记录与快照，不替代 `page` 作为排序、去重、重试与加载索引。`VodCatalogCoordinator` 以 `(siteKey, categoryId, pageCursor)` 去重在途请求，整数页码入口编码为 `page.toString()`；成功页按 `page` 存放并保存 `page → pageCursor` 映射，对外暴露 `loadedPages` 与 `loadedCursors`。`VodCatalogSnapshotStore` 只保存首页（`pageCursor` 为 null 或 `"1"`），持久化首页摘要字段、`pageCursor`、`hasMore` 与时间戳；读取时旧版本或非法游标直接丢弃。Pomo 等仅游标型适配器在 `page > 1` 的兼容调用返回 `PageError`（`PARSE`），不发网络请求。

站点接入保留三个扩展点：不透明分页游标与过滤参数、结构化播放解析结果（`url`、格式或 MIME、TTL 与可选播放期媒体头）、详情基础元数据与来源状态分离加载（单个来源失败不影响首屏与其余来源，重复请求按作品与世代合并）。

## 多站接入

`VodSiteRegistry` 是 `siteKey` 到 `VodSiteRegistration` 的不可变集合，在装配阶段一次性构造，运行时不做动态增删。注册项包含 `profile`、`endpoint`、`requestPolicy` 与 `capabilities`。`VodSiteCapabilities` 声明 `categories`、`paging`、`search`、`detail`、`detailSecondaryEpisodeFetch`、`multiProvider` 与 `lineSwitch`；界面与加载器先读能力位再决定入口与按钮，缺项时不显示入口，不做静默降级。`VodSiteProfileValidator.Registry` 在启动装配期与单测守卫期校验解析版本、分页策略、媒体地址策略、请求头策略与图片地址策略；未注册的 `parserVersion` 或策略标识必须 fail-fast，禁止静默回退到星帆策略。入口与准入检查读取 `VodSiteRegistry.enabledSites.isNotEmpty()`。

`VodSiteGate` 以构建期或本地配置决定站点是否启用，并作为上游改版、协议未实测或故障时的紧急停用开关（Kill Switch）：

- `VodSiteGate.Closed` 是 fail-closed 默认实现，`VodSiteRegistry.build` 默认使用它。
- 当前生产装配 `VodHostWiring.productionSiteGate` 放行 `ikanbot`、`ncat22` 与 `xingfan`，`pomo` 默认关闭；主目录以 `xingfan` 为基线。
- 开关拒绝时，站点不进入 `enabledSites`，不创建加载器与适配器，界面不显示入口，直达路由不可进入；跨站搜索、候选准备与自动池均不包含该站点。
- 开关值在构建期或本地配置中确定并重新校验，不引入远端下发；测试通过替换 `VodSiteGate` 验证开启与关闭两条路径，关闭路径只允许脱敏 Fixture 离线验证。

站点下线按固定顺序执行：关闭并移出注册表；清理策略标识与专用配置；通过零残留守卫确认无残留分支；历史、收藏与续播中的孤儿源显示“该来源已下线”，保留基础标题与封面。孤儿源不因自动选源改写归属，严禁仅凭片名静默跳到其他站点；用户需要时通过人工选择重新进入正常匹配流程。

站点级隔离同时覆盖缓存：目录、分类、滚动位置与加载状态按 `siteKey` 分区，切换站点时取消上一站在途请求，迟到响应按世代丢弃；`parserVersion`、`pagingStrategyId`、`mediaUrlPolicyId`、`headerPolicyId` 任一变化时相关缓存整体失效；`invalidateSite(siteKey)` 只清理指定站点的目录、详情与会话缓存并递增世代，全局清空只用于内存紧张场景。缓存过期、容量与清理策略由各缓存按自身规则执行，不依赖全站统一的删盘控制。

各站点的接入顺序、启用状态、能力差异与解析规则见[点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})。点播在包边界上保持 `domain/vod/` 纯 Kotlin、零 `android.*`、`androidx.*`、`org.json` 与 Media3 依赖；`data/vod/` 承载配置加载、HTTP、适配器、缓存与持久化实现；`ui/vod/` 只消费前两层，`domain/vod/ui/` 仅是纯状态归约辅助，不反向引用 UI，也不承载第二套播放会话状态。完整分层与依赖红线见[架构骨架]({{< relref "/docs/develop/architecture" >}})。点播目录走独立协调链路，直播的 `Channel`、`ChannelCategory`、`CompositeCatalogCoordinator`、`ChannelCatalogMerger` 与 `RoutingStreamResolver.isDynamicChannel` 不接受点播实体，也不被点播修改。

## 请求与安全

### 六类请求策略

站点请求按用途拆为六类独立策略，每类独立配置请求头、域名范围、重定向行为、超时与响应体上限，底层 HTTP 抽象同时支持 GET 与 POST。站内搜索没有独立的第七类策略，复用 Catalog 策略；`xingfan` 的目录与搜索走其既有抓取器。

| 类型 | 适用范围 | 策略要点 |
|---|---|---|
| Catalog | 栏目、分类、分页列表与站内搜索 | 站点请求头只发往精确域名白名单；校验响应契约 |
| Detail | 作品基础元数据 | 站点请求头限于详情站点域名；与来源加载分离；失败不覆盖基础字段 |
| Resolve API | 线路解析接口 | 站点请求头限于解析接口域名；逐字段校验响应；TTL 取显式字段与本地保守上限的较小值 |
| Playback Page | 播放页与内联签名数据 | 站点请求头限于播放页域名；不执行页面脚本；提取结构化结果 |
| Media | 播放地址、分片与加密密钥 | 严禁发送站点请求头；仅显式注册的 `xingfan` 兼容路径按后文约束发送播放期媒体头；逐跳安全校验；禁止 HTTP 降级 |
| Poster | 海报图片 | 不继承站点请求头或播放期媒体头；独立图片策略与主机校验；失败降级占位图 |

### 请求头隔离

站点请求头与播放期媒体头是两类不同请求头：

- **站点请求头**：访问目录、详情、解析接口、播放页与搜索时所需的 UA、Referer、鉴权头与站点自定义头。只在策略声明的精确域名白名单内发送，不使用通配符或后缀放行；严禁进入 Media 与 Poster 请求；跨主机重定向时清空并按新目标重新判定。
- **播放期媒体头**：仅为兼容既有 `xingfan` 路径的历史行为（播放期 `headers` 配合 `allowedHeaderHosts` 后缀白名单）保留，新站默认不发送。非空时仅包含媒体请求所需的非鉴权头，按 `allowedHeaderHosts` 逐跳过滤；跨主机重定向清空重新判定；不得写入磁盘、快照、历史、质量统计或日志；暂存于内存时仅限当次活跃会话，不得跨会话复用。只有显式注册的 `xingfan` 兼容路径可以开启，未注册站点不得启用，也不得由站点请求头自动派生播放期媒体头。

`VodSiteProfileValidator` 校验请求头策略标识存在；站点请求头的精确域名表不复用为媒体或海报请求头白名单。

### URL 安全与 DNS 绑定

媒体请求不绑定易轮换 CDN Host 的固定白名单，安全边界由以下不变量保证：

- 强制 HTTPS，禁止从 HTTPS 降级到 HTTP；逐跳解析重定向目标并限制跳转链长度，每一跳重新执行协议与地址安全校验。
- 拒绝私网、环回、链路本地、组播与保留地址，拒绝 `userinfo@`、`localhost`、以 `.local` 结尾的主机名、空地址、未解析成功的相对地址，以及前导零、十六进制、非四段 IP 形式等歧义主机表示。
- 媒体请求不携带站点请求头；既有 `xingfan` 兼容路径的播放期媒体头按上节约束。测试注入的 loopback 放行只存在于测试构造，不适用于生产站点或新站策略。
- DNS 解析与建连 IP 绑定：域名解析一次并校验全部返回地址，任一地址属于禁止范围则整体拒绝，不挑选可用地址继续；按已校验 IP 建连，同时保持 TLS 主机名与 SNI 为原始域名，证书主机校验仍对原始域名执行；IP 字面量跳过 DNS，直接按字面量规则校验；每一跳重定向重新解析、重新校验，不沿用上一跳的解析缓存，建连失败时返回错误，不在未校验情况下重解析重试。不符合策略时返回 `TlsOrSafetyReject`。

签名 URL 生命周期同样受本策略约束。带签名的播放地址只属于单次会话：

- 不写入磁盘、历史或收藏，不跨会话复用；续播只保存逻辑引用 `VodEpisodeRef`。
- TTL 取服务端显式字段与本地保守上限的较小值；本地上限不超过实测有效期窗口。
- 遇到 401、403 或过期判定时，回到播放页或解析接口重新取数；重取次数受单次会话预算限制，仍失败按错误枚举上报。
- 重取结果按会话世代提交，旧世代响应直接丢弃，不能覆盖新会话的播放地址。

## 跨站搜索与选源

跨站搜索只在 `VodSiteGate` 放行的站点集合内进行，单站失败与其他站隔离；站点顺序与搜索降级见[点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})。`VodCrossSiteMatcher` 对已放行站点中的作品与剧集执行聚合匹配与自动池准入，坚持拒绝优先。

自动匹配的最小元数据门槛是“规范化片名 + 可信年份”，任一缺失判 `INSUFFICIENT_METADATA`。`area` 与 `genres` 只在存在时参与辅助消歧，不参与最小门槛；海报只作为人工核对信息，不参与自动匹配。匹配结果四态固定为 `EXACT_MATCH`、`AMBIGUOUS`、`NOT_FOUND` 与 `INSUFFICIENT_METADATA`。只有 `EXACT_MATCH` 且通过媒体类型、季号、集号、版本与剪辑检查的候选可进入自动池；版本标记覆盖“导演剪辑版”“加长版”“未剪辑版”“抢先版”“TC”“特别篇”“OVA”“SP”与季数标记，候选之间存在版本或剪辑冲突时拒绝。`AMBIGUOUS` 必须展示候选等待人工选择，绝不自动选首条；`NOT_FOUND` 与 `INSUFFICIENT_METADATA` 不进入自动池、不自动起播；孤儿或已下线来源不得仅凭片名静默替换为其他站点的同名内容。

初始自动选源先通过元数据完整性、严格匹配、季集与版本身份和候选可用性四道拒绝关口，再进入质量排序与候选选择。任一前四关拒绝的候选都不进入自动池，也不自动起播。

```mermaid
flowchart TD
  meta["元数据完整性"] -->|"通过"| exact["EXACT_MATCH"]
  meta -->|"缺少规范化片名或可信年份"| rejectMeta["拒绝<br/>INSUFFICIENT_METADATA"]
  exact -->|"通过"| season["季集与版本检查"]
  exact -->|"非严格匹配"| rejectExact["拒绝自动起播<br/>AMBIGUOUS 或 NOT_FOUND"]
  season -->|"通过"| availability["站点与线路可用性"]
  season -->|"冲突或未验证"| rejectSeason["拒绝该候选"]
  availability -->|"通过"| quality["质量排序"]
  availability -->|"门禁关闭、熔断或来源不可用"| rejectAvail["剔除候选"]
  quality -->|"按严格字典序"| select["候选选择"]
```

`VodAutoSourceSelector` 仅负责初始自动选源，不接管运行中的播放会话；其择优采用严格字典序：

```text
正确内容与安全 > 可靠起播 > 低首帧延迟（TTFF） > 稳定画质 > 纸面最高画质
```

- **正确内容与安全**是否决门槛：作品、年份、媒体类型、季/集与版本/剪辑不匹配的候选不进入自动池；TLS、地址安全、地区与角色限制不能用高画质或低延迟抵消。
- **可靠起播**包含历史成功率、熔断状态、来源可用性与准备状态；`OPEN`、`UNAVAILABLE`、`UNVERIFIED` 与已知 `GeoOrRoleBlocked` 在画质比较之前剔除。
- **低首帧延迟（TTFF）与稳定画质**以真实播放观测为准（TTFF、实际分辨率、格式、码率与重缓冲率，观测与回写见[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})）；网页宣传标签只作同层级弱平局参考，纸面最高画质优先级最低。

`VodSourceQualityStore` 使用独立统计接口与持久化实现，记录维度固定为 `(siteKey, providerId)` 的聚合值，不按完整 URL 建表。统计应用时间衰减、最小样本门槛、容量上限与 schema 版本，schema 升版后不兼容统计整体失效并重建。无网、本地 DNS 故障与用户取消不降低来源健康分，也不计入熔断失败率。质量统计严禁持久化签名 URL、Token、Cookie、请求头、完整查询串或凭据。

运行期的质量观测、候选准备、有界画质升级、线路切换与故障转移见[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})。

## 错误边界与缓存

### 错误模型与映射

点播的错误分为三类边界，各自服务不同层级，并通过映射串联：

| 错误类型 | 所属层 | 用途与组成 |
|---|---|---|
| `VodSiteError` | 领域请求边界 | 数据层请求与解析的细粒度脱敏错误：`NetworkUnavailable`、`Timeout(stage)`、`HttpStatus(code, stage)`、`TlsOrSafetyReject(reason)`、`ContractMismatch(stage, missingField)`、`GeoOrRoleBlocked`、`SignedUrlExpired`、`AmbiguousMatch(candidateCount)`、`NoTrustedMatch`、`EmptyPlayableSources`；阶段为 `CATALOG`、`DETAIL`、`RESOLVE`、`PLAYBACK_PAGE`、`MEDIA`、`POSTER` |
| `VodLoadError` | 目录加载结果边界 | 四类目录加载错误 `NETWORK`、`TIMEOUT`、`PARSE`、`UPSTREAM`，用于 `VodPageResult`、`VodDetailResult` 与 `VodSearchPageResult` |
| `StreamResolveError` | 播放解析结果边界 | 与直播共用的流解析错误 `UNSUPPORTED_SOURCE`、`HTTP_FORBIDDEN`、`HTTP_NOT_FOUND`、`HTTP_RATE_LIMITED`、`PARSE_ERROR`、`NETWORK_ERROR`、`AUTH_UNAVAILABLE`，用于 `VodResolveResult.Failure` |

目录加载器把 `VodSiteError` 映射为 `VodLoadError`：`NetworkUnavailable` → `NETWORK`，`Timeout` → `TIMEOUT`，`ContractMismatch` → `PARSE`，其余 → `UPSTREAM`。播放适配器把 `VodSiteError` 映射为 `StreamResolveError`：401 → `AUTH_UNAVAILABLE`，404 → `HTTP_NOT_FOUND`，429 → `HTTP_RATE_LIMITED`；403 先按 `classifyHttp403` 分类，媒体阶段若当前地址为签名地址且尚未重取过则归 `SignedUrlExpired`，其余媒体阶段归 `GeoOrRoleBlocked`，Ikanbot/Ncat22 将这两类归 `UNSUPPORTED_SOURCE`，非媒体阶段的 403 与 Pomo/Xingfan 直接返回的 403 归 `HTTP_FORBIDDEN`；其他 HTTP 状态 → `NETWORK_ERROR`，无网与超时 → `NETWORK_ERROR`；安全拒绝、地区限制、签名过期、无匹配、无可用线路与歧义 → `UNSUPPORTED_SOURCE`，`ContractMismatch` → `PARSE_ERROR`。播放层再把 `StreamResolveError` 映射为 Media3 `PlaybackError` 并按会话故障矩阵裁决，见[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})。错误枚举不透传上游原始错误文本。

403 双义分类由 `classifyHttp403(stage, isSignedUrl, alreadyRefetched)` 统一判定：仅 `MEDIA` 阶段、当前地址为签名地址且尚未重取过时归类为 `SignedUrlExpired`，其余 `MEDIA` 403 归为 `GeoOrRoleBlocked`，非媒体阶段返回 `HttpStatus(403, stage)`。分类结果的后续动作由播放会话控制器裁决。

### 熔断与短期负缓存

熔断遵循三条约束：前置错误分类排除无网络、本地 DNS 故障、请求取消与单次超时波动，只统计站点或来源实际返回的失败；Catalog Site、Playback Provider 与签名会话分层独立计数，互不影响；熔断状态只保存在内存，不持久化，打开后不自动恢复，用户主动重试或重新切回该站点触发一次半开探测，成功才关闭，失败重新打开。自动池在候选进入前读取熔断状态，`OPEN`、`UNAVAILABLE`、`UNVERIFIED` 与已知 `GeoOrRoleBlocked` 候选先被剔除。

`VodLineNegativeCache` 作为跨请求来源健康记忆只驻留进程内存（区别于单次播放会话内部的 `failedUrls`），以 `siteKey` 与稳定 `lineId`（严禁以完整签名 URL）为键，采用单调时钟 TTL 与固定容量；仅在重取后仍 403、404、410、契约解析失败、清单损坏或解码不可恢复时写入，无网、本地 DNS 故障、用户取消与瞬时超时不写入；用户手动重试、切回线路或 `invalidateSite(siteKey)` 时清除。具体 TTL 与容量以[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})为准。

**Non-Goal**：客户端不做后台定时轮询巡检；来源可用性与健康记忆仅通过请求、播放期被动反馈更新，并在进入 L2 详情页或用户点击“重试”时按需刷新。

### 内存缓存与世代规则

目录、分类、滚动位置与加载状态按 `siteKey` 分区；切换站点时取消上一站在途请求，迟到响应按世代丢弃。会话与播放缓存键至少包含 `(siteKey, workId, providerId, sourceId, episodeId)`，并携带策略版本戳；`parserVersion`、`pagingStrategyId`、`mediaUrlPolicyId`、`headerPolicyId` 任一变化时相关缓存整体失效。`invalidateSite(siteKey)` 只清理指定站点的目录、详情与会话缓存，并递增该站点世代；全局清空只用于内存紧张场景，不动随包配置。`VodCatalogSnapshotStore` 读取到旧版本 schema 直接丢弃，不迁移，也不把旧整数页码解释为游标。单页加载失败只记录失败页，不覆盖既有有效页快照；按 `siteKey + workId` 去重并保序；`loadedPages` 与 `loadedCursors` 分别记录已加载页码与不透明游标；分类切换或刷新递增加载世代，旧世代回包不得污染当前快照。

### 磁盘持久化边界

当前点播落盘数据有四类，使用与异常处理遵循下列边界：

| 数据 | 保存内容（数据安全） | 缓存使用 | 异常处理 |
|---|---|---|---|
| 目录快照 | `cacheDir/vod_snapshots/` 下按 `siteKey + categoryId` 每类一个文件，只保存首页作品摘要（`siteKey`、`workId`、`categoryId`、`title`、`posterUrl`、`detailPageUrl`、`badgeText`、`subtitle`）、不透明 `pageCursor`、`hasMore` 与写入时间 `savedAtMs`；不含流地址、原始 HTML 或播放定位；先写临时文件再原子改名 | 首页离线兜底与立即展示；命中后后台刷新按世代覆盖，手动刷新绕过旧快照 | 版本头不符、字段残缺、键不匹配、过期或时间戳落在未来时删除文件并返回空，网络加载兜底 |
| 海报缓存 | 规范化 URL 的哈希键与图片字节；不继承站点请求头或播放期媒体头 | 图片加载独立降级，不阻塞焦点与滚动 | 坏条目冷却，加载失败回退占位图 |
| 搜索历史 | 最近 10 条规范化用户输入关键词（`SharedPreferences`） | 只作搜索建议，不进入网络请求日志 | 损坏或缺失时按空历史处理 |
| 来源质量快照 | 按 `(siteKey, providerId)` 保存白名单聚合统计与 MIME、schema 版本；不保存 URL、Token、签名、IP 或凭据 | 供初始自动选源的时间衰减、最小样本、容量与 schema 治理使用 | schema 升版后不兼容统计整体失效并重建；读取时逐条拒绝脏字段 |

播放流地址、`VodResolvedSession`、签名 URL、临时 Token、Cookie、请求头、原始 HTML 与 one-shot 清单只驻留于进程内存或当前会话，不写入上述落盘数据。当前没有播放历史持久化，`resumePositionMs` 仅在当前播放会话内存中保留。搜索关键词和目录页地址来自用户输入或上游响应，调用方应避免把带凭据的内容写入这些字段。存储位置见[数据架构存储边界总表]({{< relref "/docs/develop/data#storage-boundary-table" >}})，容量与有效期见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

目录、搜索、详情与播放解析各自管理内存或磁盘缓存，并按自身有效期、容量与刷新策略清理或重拉。刷新、切换站点、切换内容或站点停用后，各缓存按自身策略使旧结果失效或重新加载，不依赖全站统一的删盘控制。目录快照或来源质量文件损坏、格式不兼容时丢弃重建，不向界面抛出崩溃；海报加载失败回退占位图。需要丢弃迟到请求的控制器按各自代次判断，不能推广为所有磁盘缓存的通用不变量。

## 相关文档

- [点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})
- [点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})
- [点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})
- [点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})
