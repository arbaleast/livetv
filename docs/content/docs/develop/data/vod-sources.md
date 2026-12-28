---
title: 点播源接入与解析
linkTitle: 点播源接入与解析
description: 后台播放提供者、反查门禁、按集候选解析与短期负缓存规则（含极速追剧接入与待验收状态）
weight: 3
aliases: ["/docs/develop/data/vod-sources-and-governance"]
params:
  doc_status: implemented
---

本页说明点播后台播放提供者的接入事实、反查门禁、按集解析与短期失败记忆。站点只负责为已知作品与剧集提供播放候选，不组成前台目录，也不对用户暴露为可切换的来源列表。作品与剧集模型见[点播数据架构]({{< relref "/docs/develop/data/vod" >}})，播放侧 HLS 清洗见[VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}})。

> [!IMPORTANT] 安全边界
> `ikanbot`、`ncat22`、`xingfan`、`xifang` 与 `pomo` 是第三方公开站点，本仓库不对其内容授权、播放使用、分发与再传播作保证。`VodSiteGate` 是工程启用与紧急停用开关，不构成内容授权证明；当前生产装配放行 `ikanbot`、`ncat22`、`xingfan` 与 `xifang`，`pomo` 默认关闭；`jisuzhuiju` 的代码与离线合成测试已完成，生产门禁保持关闭，待真实上游响应对照与真机验收通过后放行。所有接入不执行页面脚本，不打开 WebView，不绕过地区限制、角色校验、挑战页或人机验证。

## 1. 播放提供者清单

后台对当前启用的生产站点并发提交反查任务；`sitePriority` 只决定候选索引与排序，不构成逐个提供者串行等待。`pomo` 作为观察期、默认关闭的提供者保留在测试装配中；`jisuzhuiju` 的代码与离线合成测试已完成，生产门禁保持关闭，待真实上游响应对照与真机验收通过后放行并并入第 1、3、4 节，见第 6 节。目录与搜索页面只在后台用于按元数据反查，不构成用户可见的发现页。

| 提供者 | 当前状态 | 反查与解析要点 | 边界 |
|---|---|---|---|
| ikanbot | 生产启用 | 电影与电视剧目录页、搜索页用于反查；详情响应可带 `mtype`，缺失或非 `1`/`2` 时按 `2 → 1` 顺序探测 `/api/getResN`，两次均无有效分组才判契约不符；再按 `sourceId` 与 `episodeId` 精确定位候选 | 缺失 `videoId`、`resData` 等关键字段按契约失败处理，不以默认值掩盖；只接受 HTTPS HLS 直链；外部实测状态待外部或仓库内验收记录确认 |
| ncat22 | 生产启用 | 电影、电视剧与动漫栏目单页，搜索页提取 `t` Token 并随请求携带；`/detail/` 解析支持 `.detail-title` 与 `og:title`/`<title>` 兜底。存在 `#detail_line_N` 面板时按面板与 `a.episode-item` 配对，`a.source-item[href="#"]` 与 `source-item-label` 可补充来源名，未配对面板跳过；其余页面模式下，任一 `a.episode-item` 播放路径、`vodId`、`sourceId` 或标题不合规即整页返回契约失败；延迟页签模式只有全部面板仍未产生可用来源时才报契约失败。播放页提取 `playSource` 取 HLS `src` | 不分页，不执行 JS；拒绝非规范 URL、非 HTTPS 媒体地址与不支持的 `#EXT-X-KEY`；来源与剧集分别按 `sourceId`、`episodeId` 去重 |
| xingfan | 生产启用 | 电视剧、电影、动漫、综艺四栏目索引页用于后台反查（L1 前台默认仅展示 3 分类，不含综艺 Tab）；播放页提取 `zanpiancms_player` 聚合 id，经统一控制面向 `https://new.playerla.com/api/hub/resolve` 取值并解包 `lines[]`，按 `priority` 降序取通过 HTTPS 校验的直连地址 | 只登记四个栏目，`/xijupian/` 不在范围；拒绝 `back.playerla.com` 挑战页与 `signed` 线路；详情链接缺少线路号时按 `#detail_line_N` 面板号回退来源标识，见第 3 节；不绕过挑战页；HLS 广告过滤见[VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}}) |
| xifang | 生产启用 | 五分类（电影/电视剧/综艺/动漫/短剧）目录、搜索、详情与单页播放解析；详情按 `.module-tab-item.tab-item` 与 `.module-play-list` 页面顺序配对，播放页解析 `player_aaaa` 并只接受 HTTPS HLS 直链；线路可读文案为“稀饭线路” | 仅允许 `www.xifanys.com` 同主机 HTTPS 跳转与页面请求，不携带 Cookie；不跟随官方网页播放源，不绕过挑战页；真机验收记录待外部或仓库内验收记录确认 |
| pomo | 观察期，生产关闭 | 目录与搜索页用于反查，来源发现先走 `api.php?type=auto_search`，再走 `api.php?type=auto_detail` 获取提供者与剧集；`fengbao`、`xigua`、`tiantang`、`feifan` 按稳定别名归类；`fengbao` 直链取址失败按底层 `VodSiteError` 透传；`tiantang` 返回 403 时转为地区拒绝并进入提供者冷却 | 不调用返回 500 的第三方 `parse` 接口；网盘链接不包装为播放候选；`xigua` 无内联媒体且要求聚合来源时返回 `UNSUPPORTED_SOURCE` 与聚合提示，不跨源取址、不触发提供者熔断；上游协议与真机实测待外部或仓库内验收记录确认 |

提供者的目录页与搜索页只按已知作品元数据反查，不能作为独立作品源出现在发现页。各提供者的支持声明只表示代码接口范围，不代表上游长期可用。

- **已放弃**：`kubb.tv`（历史外部实测结论：直连蜂窝出口首页返回 Cloudflare 403，需代理，已放弃；仓库内未保留原始验收记录，待外部记录确认）；替代源 `xifang` 已进入当前生产门禁，其验收记录待外部或仓库内记录确认。

## 2. 反查门禁与优先级

- **身份与门禁**：反查以 `VodWork` 的规范化中文名、原名或别名、年份、`mediaType` 与 `seasonNumber` 为准，并用稳定外部 ID 校验作品与季集身份。匹配必须通过 `EXACT_MATCH`；名称、年份、媒体类型、季集冲突或候选版本不确定时，不进入自动候选。
- **严格匹配**：`EXACT_MATCH` 才允许建立提供者与剧集的关系；同名同年的多个候选、特别篇与正片混排、版本不确定或元数据不足时拒绝自动匹配，不自动选首条，也不凭片名替换孤儿作品。
- **后台反查调度**：`VodWorkCandidateResolver` 把 `sitePriority` 中所有当前可用站点同时提交到后台执行器，优先级只在候选索引与排序中体现，不按站点分阶段串行回退。`sitePriority` 来源为注册表 `enabledSites`，当前顺序为 `ikanbot → ncat22 → xingfan → xifang`；`pomo` 默认关闭。`jisuzhuiju` 放行后按计划插在 `xifang` 与 `pomo` 之间，排序低于现有生产四站。
- **播放故障转移默认顺序**：播放层另有独立默认优先级 `ikanbot → ncat22 → xingfan`，最终兜底站点为 `xingfan`。`xifang` 不在默认优先级列表中，但仍会作为跨站候选按候选排名被尝试，因而可能先于兜底 `xingfan`。`jisuzhuiju` 放行时需要同步评审该默认优先级与兜底集合；在未进入列表前，它只会按候选排名在跨站阶段出现，不自动成为兜底。
- **失败隔离**：一个提供者失败只影响该提供者为作品产生的候选，其他提供者与作品的其他剧集仍可使用；提供者停用后不进入注册表，也不参与后续反查。

## 3. 按集可播候选与缺失处理

- **按集映射**：每个 `VodEpisode` 只维护实际命中该集的候选；同一作品的不同集可以来自不同提供者，界面不显示这种来源差异，只显示该集是否可播。
- **缺集不补造**：提供者缺少某一集时，不借用其他提供者的剧集填充，也不创建空集条目。分集串含末尾 `#`、中间 `##`、缺字段或非法地址时，只保留可解析条目；脏段跳过并计数，全部跳过时为无候选。
- **来源边界**：解析器保留真实 `sourceId` 与提供者分组，禁止把数组下标、展示序号或页面导航区当作稳定来源；无法确认来源身份时返回失败或待确认，不伪造候选。`xingfan` 在播放链接缺少线路号时，以 `#detail_line_N` 的 `N` 作为 `sourceId` 回退值，这是受上游页面结构影响的结构性例外，列为后续硬化项。
- **播放页与媒体地址**：`playPageUrl` 存在时可填，可为 `null`，不保证按集唯一，也不得携带签名、Token 或查询串。当前实现中 `ikanbot` 可填作品级播放页，`pomo` 的 `fengbao` 为 `null`、`xigua` 为来源级播放页；直链媒体地址只存在于当前解析结果与播放会话中。
- **来源展示与内部字段**：面向用户界面只展示当前来源的可读名称，不展示候选列表、不提供按提供者切换的入口；但内部字段按用途实际进入持久层与诊断。`siteKey` 会作为 `originSiteKey` 写入观看历史，并进入目录快照与质量统计键；`providerId` 进入质量统计键；`siteKey` 还会以 `site=` 字段出现在 `VodTraceRecorder` 脱敏报告与播放诊断弹窗中。`sourceId`、`episodeId` 用于候选与线路身份；这些字段不得作为用户可见的来源列表暴露，但不再宣称完全不进入历史、日志或持久化。

| 提供者 | `providerId` | `sourceId` | `episodeId` |
|---|---|---|---|
| ikanbot | 规范化 `flag`（小写、空白转 `-`、去首尾 `-`） | `{siteId}:{videoId}:{providerId}`；同一响应中重复时按出现顺序追加 `#2`、`#3` 等序号 | 媒体 URL 去查询串与片段后的 `scheme://host[:port]/path`；无法解析时退化为去掉 `?` 与 `#` 后的原串 |
| ncat22 | 节点 `data-provider-id`；缺失时为 `ncat22-{sourceId}` | 播放路径 `/play/{vodId}-{sourceId}-{episodeId}.html` 中的 `sourceId` | 同一路径中的 `episodeId` |
| xingfan | 固定 `xingfan`（来源组取该组首条的 `providerId`，空则回退站点键） | 播放链接第一段；缺失时回退到 `#detail_line_N` 的面板号 `N`（结构性例外） | 播放链接的季集组合段；聚合 id 不参与身份派生 |
| xifang | 固定 `xifang` | 播放页 `/vodplay/{workId}-{sid}-{nid}.html` 中的 `sid-{sid}` | 播放页链接中的 `nid-{nid}` |
| pomo | `normalizeProvider(sourceName)`，稳定别名包括 `fengbao`、`xigua`、`tiantang`、`feifan` 等 | `v1|providerId|sourceName|recordId|routeKey`；`routeKey` 取显式线路标识清洗值或由提供者、记录 id、展示名与剧集列表摘要生成 `slug_sha1` | 显式稳定集标识清洗值；缺失时为 `ep_` 与 `sha1(title.lowercase() + "|" + url去掉query/fragment)` 前 16 位 |

- **稳定身份生成**：`providerId` 取提供者真实字段或固定键，不随目录条目、页面位置或会话变化。`sourceId` 与 `episodeId` 优先取上游稳定字段；上游缺少稳定字段时，仅允许适配器按提供者规则和上游作品、详情 id 或规范化线路、季集键确定性派生，不得使用数组下标、展示序号或页面导航位置。`xingfan` 的 `detail_line_N` 回退与 `pomo` 的求导结果属于当前已记录的站点特例，分别只依赖上游页面结构或相同稳定输入。不能确定派生输入时拒绝候选。
- **会话态边界**：签名 URL、临时 Token、播放期请求头、解析结果缓存、会话重试与跳过集合、短期负缓存及质量统计只在当前会话、进程或各自质量存储的有效期内使用，不带入身份生成。`siteKey` 会写入观看历史 `originSiteKey`、目录快照与质量统计键，`providerId` 会写入质量统计键；播放地址、签名参数、Token、Cookie 与原始 HTML 不因这些键落盘。

## 4. 请求与安全

- **请求隔离**：目录、搜索、详情、解析与播放页请求按用途使用独立策略；站点请求头只发送到策略声明的精确域名，不进入媒体分片、密钥或海报请求。跨主机重定向时清空旧请求头并按新目标重新判定。
- **统一控制面**：四个生产站点与观察期 `pomo` 的控制请求共用 `PinnedHttp1ControlClient`，由 `DnsPinnedSocketConnector` 每次按全量校验后的地址建连；不发送 `Range`。重定向按策略组合执行：`followRedirects = false` 时不跟随跳转，`ikanbot` 属于此分支；`followRedirects = true` 且 `allowedRedirectHosts` 非空时，仅允许跳到名单中的精确 HTTPS 主机，`xingfan` 放行 `www.xingfan.cc`、`xingfan.cc` 与 `new.playerla.com`，`xifang` 放行 `www.xifanys.com`；`followRedirects = true` 且名单为空时不限制主机名单，但仍受 HTTPS、地址安全与最大跳数校验约束，`ncat22`、`pomo` 属于此分支。控制面响应按 `Content-Type` 的 `charset` 解码，在响应体上限内解压 `gzip` 或 `deflate`，未知或叠加编码 fail-closed；瞬态 `GET` 受总预算约束最多重试一次，`4xx`、安全拦截与契约错误不重试，诊断输出与 `LTV.NetDiag` 同源脱敏。
- **媒体头限制**：只有显式注册的兼容路径可以携带播放期媒体头，新提供者默认不发送；媒体头不含鉴权字段，不进入磁盘、快照、历史、质量统计或日志，跨会话不复用。
- **地址校验**：只接受 HTTPS；逐跳解析重定向并限制跳转链长度；拒绝私网、环回、链路本地、组播、保留地址与歧义主机；DNS 解析后校验全部地址，按已校验地址建连并保留原主机名与 SNI。
- **播放适配器失败语义**：播放解析适配器沿用统一细分语义：401 为 `AUTH_UNAVAILABLE`，403、挑战页与安全拒绝归入 `HTTP_FORBIDDEN`，404 为 `HTTP_NOT_FOUND`，429 为 `HTTP_RATE_LIMITED`，其余非 2xx（含 5xx）为 `NETWORK_ERROR`，响应体超限与契约错误为 `PARSE_ERROR`，套接字超时与 IO 异常为 `NETWORK_ERROR`。`VodResolveResult.Failure` 保留 `error`、`message`、`httpCode` 与 `detailCode`；401、403 的错误语义再由播放会话按签名过期与权限拒绝分开处理。`VodSiteError` 仅用于站点控制层与目录加载器，不具备 `UNSUPPORTED_SOURCE` 等播放错误成员。
- **目录与搜索加载器语义**：目录与搜索加载器只使用 `VodLoadError` 的 `NETWORK`、`TIMEOUT`、`PARSE` 与 `UPSTREAM`。非 2xx、挑战页以及部分超限响应会折叠为 `UPSTREAM`，不会在加载器层细分 401、403、404、429 与 5xx；超时单独归为 `TIMEOUT`，契约字段缺失归为 `PARSE`。`xingfan`、`xifang`、`ikanbot`、`ncat22` 的加载器不保存跨请求错误状态；`PomoCatalogLoader` 持有 `generationByWork`、`entriesByKey`、`sourceCache` 与 `cooldownUntilMs` 等跨请求缓存、代际与冷却状态，`tiantang` 403 另有提供者级冷却，因此不能把它当作无状态并发复用实例。
- **签名与权限边界**：签名 URL 或临时 Token 只属于当前播放会话，不持久化、不跨会话复用。401、403 先按语义分类：明确为签名或临时令牌过期时，允许播放层在同一提供者内按会话预算有限次重新解析；明确无权限、角色校验或地区限制时，立即停止当前提供者访问，不重试、不跨站切换规避，也不尝试绕过；当前实现没有独立的提供者级停止状态对象。
- **禁止行为**：不执行页面脚本，不绕过挑战页、人机验证、地区限制或角色校验；不接入网盘、磁力、DRM 与私有解密流。

## 5. 短期负缓存与冷却

- **逻辑键**：负缓存使用 `VodLineNegativeKey(siteKey, lineId)`。`lineId` 默认由 `providerId`、`sourceId`、`episodeId` 拼接，`normalizedRouteKey` 是可选段；当前播放故障转移未传入 `normalizedRouteKey`。短 TTL 只保存已确认失效的事实，不保存完整签名 URL、Token 或请求头。
- **写入条件**：负缓存只在确定性失效时写入。`NetworkUnavailable`、`Timeout`、`SignedUrlExpired`、`AmbiguousMatch`、`NoTrustedMatch` 不写入；`HttpStatus` 只有 403、404、410 写入，401 不写；`ContractMismatch`、`GeoOrRoleBlocked`、`TlsOrSafetyReject`、`EmptyPlayableSources` 写入。明确权限或地区限制会立即终止当前会话，不自动重试，也不跨站规避。
- **限流冷却**：429 使当前提供者立即进入冷却并停止后续请求，不要求重复确认，也没有通用提供者级熔断计数；冷却期内调度继续尝试其他独立提供者，全部独立提供者均不可用或处于冷却期时进入终态。`pomo` 的 `tiantang` 返回 403 时还会进入提供者冷却。429 不写永久失败，不无限重试，也不绕过上游限流。
- **作用范围**：单集候选失效只跳过该集的该候选，不把整个提供者判为不可用；单站 429 冷却只影响该站点的后续请求，其他集的映射保持有效；明确权限或地区限制停止当前会话，不触发跨站规避。
- **清理**：`resetSessionAttempts()` 只清空当前会话的尝试与跳过集合及提示，不清线路负缓存或冷却；用户手动重试还会调用 `clearCurrentLineNegativeCache()` 清除当前线路负缓存；`invalidateSite(siteKey)` 提供站点级清理接口，但当前生产流程未在“提供者停用/版本变化”时自动调用它。不提供后台定时轮询。

## 6. 极速追剧接入（待验收放行）

> [!IMPORTANT] 待验收放行
> `jisuzhuiju.com`（极速追剧）的代码与离线合成测试已完成，生产门禁保持关闭；当前生产启用站点仍为 `ikanbot`、`ncat22`、`xingfan` 与 `xifang`，`pomo` 保持关闭。待真实上游响应对照与真机验收通过后放行，并并入第 1、3、4 节。

### 6.1 站点范围、能力与调度

| 项目 | 约定 |
|---|---|
| 站点键与主机 | `jisuzhuiju`；`https://jisuzhuiju.com` |
| 分类 | 频道 `1` 电视剧、`2` 电影、`3` 动漫、`4` 综艺、`5` 短剧；分类页 `https://jisuzhuiju.com/filter?channel={channel}&sort=hot&page=N` |
| 搜索 | `https://jisuzhuiju.com/search?keyword={query}&field=all&page=N&sort=hits`，只在后台用于按元数据反查 |
| 详情 | `https://jisuzhuiju.com/detail/{workId}.html`，`workId` 为纯数字 |
| 播放解析 | `GET https://jisuzhuiju.com/api/play-url?vodId={workId}&playFrom={sourceId}&index={episodeId}`，返回 JSON |

| `VodSiteCapabilities` 字段 | 目标值 |
|---|---|
| `categories` | `true` |
| `paging` | `true` |
| `search` | `true` |
| `detail` | `true` |
| `detailSecondaryEpisodeFetch` | `false` |
| `multiProvider` | `true` |
| `lineSwitch` | `true` |

- **注册与顺序**：站点档案登记 `dianying`（电影，频道 `2`）、`dianshiju`（电视剧，频道 `1`）、`dongman`（动漫，频道 `3`）、`zongyi`（综艺，频道 `4`）与 `duanju`（短剧，频道 `5`）五类。内置插件追加在 `xifang` 之后、`pomo` 之前，后台 `sitePriority` 位于现有生产四站之后；`pomo` 保持关闭。生产门禁 `VodSiteGate` 放行前不创建运行时、不发起请求，`VodSitePluginAssembly.runtime("jisuzhuiju")` 返回 `null` 且不调用 `createRuntime`；通过真实上游响应对照与真机验收后加入放行集合，并同步并入第 1、3、4 节及更新第 2 节顺序。
- **播放故障转移对齐项**：当前播放层默认优先级为 `ikanbot → ncat22 → xingfan`，兜底为 `xingfan`。`jisuzhuiju` 放行时必须在变更评审中明确是否加入 `VodPlaybackFailoverController` 的 `DEFAULT_SITE_PRIORITY` 与兜底策略；未进入该列表前，它只能通过候选排名在跨站阶段被尝试，不自动获得优先级或兜底位置。
- **可读名称映射**：线路可读文案为“极速线路”，必须同步更新 `VodProtocolModels.kt` 的 `readableVodSourceDisplayName` 与 `VodWorkCandidateResolver.readableSourceDisplayName` 两处，避免未知站点的默认文案不同。

### 6.2 请求与安全

- 目录、搜索、详情与 `api/play-url` 统一经 `PinnedHttp1ControlClient`；计划策略为 `followRedirects = false`、`allowedRedirectHosts = emptySet()`，精确主机仅 `jisuzhuiju.com`；不发送 `Range`、`Cookie` 与 `Referer`，不执行页面脚本。站点请求头只发送到精确站点主机，不进入媒体、密钥或海报请求。
- 页面请求使用桌面 Chrome UA 与 `Accept: text/html,application/xhtml+xml`；播放解析 API 使用 `Accept: */*`。两类请求均带 `Accept-Language: zh-CN,zh;q=0.9`。
- 页面与 JSON 按 UTF-8 解码，沿用控制面压缩、响应体上限及逐跳安全校验；挑战页（`cf-mitigated: challenge` 或 `Just a moment` 正文）按禁止访问失败。
- HTTP 非 2xx 与 429 冷却按第 4 节、第 5 节执行；API 返回 HTTP 200 但应用层 `code` 非 200 时的分类见第 6.5 节，不把应用层失败冒充 HTTP 失败。
- 海报只接受经安全校验的 HTTPS 地址，外部图片 CDN 不携带站点请求头；播放地址只存在于解析结果，不写回剧集引用、历史或日志。日志只记录解析结果类别、数量与状态码，不记录完整 URL、查询串或响应正文。

### 6.3 目录与搜索

- 分类页从 `/filter` 取频道、热度和页码，搜索页使用 `/search?keyword=...&field=all&page=N&sort=hits`；两者每页 12 个卡片。详情链接只接受 `jisuzhuiju.com` 的 `/detail/{workId}.html`，`workId` 必须为纯数字；不符合或标题为空的卡片跳过。
- 分类卡片位于 `.search-result-card` 下的 `a[href] > .vod-card`，标题取 `.vod-title`，副标题取 `.vod-subtitle`，角标取 `.vod-badge`，海报取 `.vod-cover img` 的 `src`；`categoryId` 取当前频道。
- 搜索卡片位于 `.search-item`，标题取 `.search-item-title`，海报取 `.search-item-poster img` 的 `src`，`categoryId` 由 `.search-item-type` 映射到五个分类，无法映射时为空。从“类型：”元信息中按 `·` 分段解析年份（`19xx` / `20xx`）、地区与以逗号、顿号分隔的类型列表；字段缺失或格式不符时保持空值，不猜测。
- 海报地址按站点基址补全并做安全校验；只保留 HTTPS，`http` 或非法地址置空，卡片本身不因海报缺失而丢弃。
- `#pageData` 的 `data-totalpages` 存在时以 `page < totalpages` 判定 `hasMore`，缺失时按单页处理；不依赖当前页可见的最大页码推断末页。搜索页的总数取结果摘要“共 N 个结果”，缺失时为 `null`；分类页不解析总数。
- 页码小于 1、频道不在五类内或搜索关键词去除空白后为空时，不发请求并立即返回调用方参数错误：分类返回 `VodPageResult.PageError(page, VodLoadError.PARSE)`，搜索返回 `VodSearchPageResult.PageError(page, VodLoadError.PARSE)`；不产生 `VodSiteError.ContractMismatch`，也不进入上游契约失败统计。上游页面没有卡片但响应成功时返回空列表、`hasMore = false`，页面明确给出总数时为 0。

### 6.4 详情与来源映射

- 详情页标题取 `h1.detail-title`，海报取 `.detail-poster-wrapper img` 的 `src`，简介取 `.synopsis-content`，标签取 `.tag-pill`；`.meta-item` 的“年份”“地区”“类型”分别解析为年份、地区与类型数组。年份只接受四位数字；缺少元数据时保持空集合或 `null`。评分与 `titleLogoUrl` 为空，`verifiedAliases` 为空；`metaTags` 由年份、地区、类型和标签去重生成。
- 媒体类型按 JSON-LD 的 `@type` 判定：`Movie` 为电影，`TVSeries` 为剧集；缺失或未知类型返回契约不符。JSON-LD 只用于类型判定，不用于标题、评分或来源。
- 来源页签取 `button.source-tab[data-target]`，面板取 `div.source-panel#source-N`，按 `data-target` 与面板 `id` 精确配对；页签文本解码并压缩空白后作为展示名，匹配不到页签时展示名为空。面板按页面顺序形成来源组；面板有效条目为空时不生成来源组。
- 面板内只读取 `a.episode-btn[href]`，忽略 `button.episode-expand-btn`；播放链接必须为同主机的 `/vodplay/{workId}-{playFrom}-{index}.html`，`workId` 与详情一致、`playFrom` 为小写字母数字、`index` 为从 1 开始的十进制正整数。`playPageUrl` 规范化为站点完整 HTTPS 地址；不读取 `data-index`，不把页面下标或展示序号当作身份。
- **跨面板同 `playFrom`**：`sourceId` 全局等于 `playFrom`。不同面板出现同一 `playFrom` 时合并为同一来源组，组顺序按该 `playFrom` 首次出现的位置确定；展示名沿用该 `playFrom` 首次出现的有效页签文本。合并时按页面顺序追加条目，组内按 `(playFrom, index)` 去重并保留首个。一个面板混入多个 `playFrom` 时，按首次出现顺序拆成多个来源组。剧集标题保持页面文本（解码、压缩空白），空标题或任何非法链接跳过。
- **季集列表组选择**：电影每个来源只保留页面顺序中的首个有效条目，组内只有一集，从而满足电影单集匹配；电视剧、综艺、动漫与短剧保留全部有效条目并保持页面顺序，不伪造集号。详情 `seasons` 首版对齐 `xifang` 的实现，只取首个有效来源组的剧集列表 `groups.first().episodes`；`sourcesState = Loaded(groups)` 仍包含全部来源组，后台候选解析也会遍历全部来源组。首组集数少于其他组时，可能出现其他组候选不在可见季集列表中的已知漏集限制，不跨组补齐，不伪造集号，列为后续实现优化项。没有任何有效来源组时，基础详情仍成功，`seasons` 为空，来源状态为 `Failed(EmptyPlayableSources)`。
- 组名超过统一展示规则的长度、含 URL 或站点键时，由统一可读名称映射降级为站点线路名。

| 字段 | 电影 | 电视剧、综艺、动漫、短剧 |
|---|---|---|
| `providerId` | 固定 `jisuzhuiju` | 固定 `jisuzhuiju` |
| `sourceId` | 该组首个条目的 `playFrom` | 该组的 `playFrom` |
| `episodeId` | 该条目的 `index` 十进制字符串 | 该条目的 `index` 十进制字符串 |
| `playPageUrl` | 规范播放页 | 规范播放页 |
| `providerKey`（候选） | `jisuzhuiju` | `jisuzhuiju` |

### 6.5 播放解析与错误语义

- 适配器按 `VodSourceAdapter` 契约返回 `VodResolveResult`，失败模型为 `VodResolveResult.Failure(error: StreamResolveError, message, httpCode, detailCode)`；不修改 `VodSiteError`，不新增 `VodSiteError` 子类型。`detailCode` 是字符串归因码，`httpCode` 保留真实 HTTP 状态；`message` 只说明脱敏原因。
- 入参校验在发请求前完成：`siteKey` 或 `providerId` 不等于 `jisuzhuiju` 时返回 `UNSUPPORTED_SOURCE`（`source_mismatch`）；`workId` 不是纯数字、`sourceId` 不是合法 `playFrom`、`episodeId` 不是正整数，或非空 `playPageUrl` 不等于规范播放页时，返回 `PARSE_ERROR`（`contract_mismatch`）。`playPageUrl` 为 `null` 或空白时允许重取接口。有效 `playPageUrl` 为 `https://jisuzhuiju.com/vodplay/{workId}-{playFrom}-{index}.html`。
- 每次成功鉴权的解析只请求一次 `GET /api/play-url?vodId={workId}&playFrom={sourceId}&index={episodeId}`；不依赖播放页 HTML，不额外轮询或尝试其他线路；瞬态 GET 重试遵循第 4 节总预算，429 不重试。

| 响应 / 情况 | `StreamResolveError` | `detailCode` | 说明 |
|---|---|---|---|
| 控制面挑战页、403 | `HTTP_FORBIDDEN` | `safety_rejected` 或 `http_forbidden` | 挑战页按安全拒绝处理；不绕过 |
| HTTP 401 | `AUTH_UNAVAILABLE` | `http_401` | 认证不可用 |
| HTTP 404 | `HTTP_NOT_FOUND` | `http_404` | 接口不存在 |
| HTTP 429 | `HTTP_RATE_LIMITED` | `http_429` | 触发提供者冷却，不重试 |
| HTTP 5xx 或其他非 2xx | `NETWORK_ERROR` | `http_5xx` 或 `http_error` | 保留 `httpCode` |
| 响应体超限 | `PARSE_ERROR` | `body_too_large` | 不解析截断正文 |
| JSON 非法、非对象、缺少 `code` 或 `code` 非整数 | `PARSE_ERROR` | `contract_mismatch` | HTTP 200 也不当作成功 |
| `code = 500` | `UNSUPPORTED_SOURCE` | `api_no_url` | 上游无可用地址，不冒充网络错误 |
| `code` 其他非 200 应用码 | `PARSE_ERROR` | `contract_mismatch` | 不接受的业务码 |
| `mode` 缺省、`null` 或空字符串 | 视同 `native` | 同下 | 只有 `code = 200` 后进入 `mode`/`url` 判定 |
| `mode` 非字符串（数字、布尔、对象、数组） | `PARSE_ERROR` | `contract_mismatch` | 类型不符 |
| `mode = native` | 继续判定 `url` | — | 仅接受 HTTPS HLS 直链 |
| `mode = iframe` | `UNSUPPORTED_SOURCE` | `iframe_unsupported` | 不嵌入 iframe |
| `mode` 其他字符串 | `UNSUPPORTED_SOURCE` | `unsupported_mode` | 不支持的播放模式 |
| `code = 200` 但 `url` 缺失、为空、非字符串、非 HTTPS、主机不合法，或路径不以 `.m3u8` 结尾 | `UNSUPPORTED_SOURCE` | `not_direct_hls` | 不写死 CDN 主机；路径按解析后的 `URI.path` 判断，剥离 query/fragment 并忽略大小写 |
| `url` 为非 HLS 的合法 HTTPS | `UNSUPPORTED_SOURCE` | `not_direct_hls` | 不包装为播放候选 |

- 成功时 `VodResolvedSession` 包含当前 `episodeRef`、单条 `VodLineCandidate`：`url` 为 API 返回的 HTTPS HLS 地址，`priority = 0`，`headers = emptyMap()`，`allowedHeaderHosts = emptySet()`，`mimeType = "application/vnd.apple.mpegurl"`，`urlSafety = VALIDATED_HTTPS`，`providerKey = "jisuzhuiju"`；`expiresAtMs = null`，`resolvedAtMs` 取当前时钟采样。响应中的 `headers` 不采纳，不添加到媒体请求。
- **安全不变量**：候选 `headers` 固定为空映射；`allowedHeaderHosts = emptySet()` 本身不是 deny-all 约束，不能在通用层把空白名单误当作拒绝所有媒体头，单测必须直接断言 `headers.isEmpty()`。
- 失败日志只记录结果分类、`detailCode` 与状态码；不记录 API URL、完整媒体 URL、查询串或响应正文。`url` 不是稳定身份，同一候选重解析后可以变化；`playFrom` 与 `index` 才构成 `sourceId`、`episodeId`。

### 6.6 测试与放行

- JVM 单测使用离线合成的分类、搜索、详情和 `api/play-url` 响应夹具（非线上实抓样本），覆盖：分类五频道与分页参数、每页 12 卡解析、搜索页单页无 `data-totalpages` 与多页总数、字段缺失保持空值、海报 HTTP 地址置空、详情 `Movie` / `TVSeries` 类型、来源页签与面板配对、电影多版本只取首条、跨面板重复 `playFrom` 合并、同组 `(playFrom, index)` 去重、单面板多 `playFrom` 拆分、首组集数不足且不补造集数、剧集特殊标签保留且不伪造集号、无来源状态、`EmptyPlayableSources`、播放 API 的 `code = 200`、`500`、其他非 200、缺失或非整数 `code`、`mode` 缺省、`null`、空串、非字符串、`native`、`iframe`、其他模式、非法 JSON、不安全 URL、非 HTTPS 与非 `.m3u8` 路径、429 冷却、前置身份校验、日志不含 URL 与查询串，以及 `headers.isEmpty()` 与 `allowedHeaderHosts` 非 deny-all 的回归断言。
- 入参校验单测覆盖分类页码小于 1、频道越界与搜索关键词为空白时返回 `VodPageResult.PageError(page, VodLoadError.PARSE)` 或 `VodSearchPageResult.PageError(page, VodLoadError.PARSE)`，且不发起网络请求；调用方参数错误不混同为上游 `VodSiteError.ContractMismatch`。
- 接入守卫测试覆盖：生产门禁不包含 `jisuzhuiju`、内置插件顺序为 `xifang → jisuzhuiju → pomo`、可读线路名“极速线路”在两处映射一致、跨站候选与历史展示文案、启动诊断脱敏规则覆盖站点键，以及 `VodSitePluginAssembly.runtime("jisuzhuiju")` 在未放行时返回 `null` 且不触发 `createRuntime`。放行前不得把该站点加入生产门禁。
- 真机验收至少覆盖一部电影与一部剧集的分类进入、搜索结果点击、详情来源列表、播放、换线与历史续播；样本必须实际返回 `mode = native` 的 HTTPS HLS 地址；只返回 `code = 500` 的线路不能作为放行依据。验收记录保存前状态为待验收放行；通过真实上游响应对照与真机验收后，将本节内容并入第 1、3、4 节并移除待验收标记。

## 7. VOD HLS 插播广告过滤

VOD HLS 插播广告过滤属于播放内核的 Media Playlist 解析阶段，入口、算法、失败边界与阈值见[VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}})；阈值绝对值统一登记在[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})的 VOD HLS 阈值表。

## 相关文档

- [点播数据架构]({{< relref "/docs/develop/data/vod" >}})
- [点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})
- [VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}})
- [点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})
- [点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})
