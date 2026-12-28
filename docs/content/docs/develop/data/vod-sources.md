---
title: 点播源接入与解析
linkTitle: 点播源接入与解析
description: 后台播放提供者、反查门禁、按集候选解析与短期负缓存规则
weight: 3
aliases: ["/docs/develop/data/vod-sources-and-governance"]
params:
  doc_status: implemented
---

本页说明点播后台播放提供者的接入事实、反查门禁、按集解析与短期失败记忆。站点只负责为已知作品与剧集提供播放候选，不组成前台目录，也不对用户暴露为可切换的来源列表。作品与剧集模型见[点播数据架构]({{< relref "/docs/develop/data/vod" >}})，播放侧 HLS 清洗见[VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}})。

> [!IMPORTANT] 安全边界
> `ikanbot`、`ncat22`、`xingfan`、`xifang`、`jisuzhuiju` 与 `pomo` 是第三方公开站点，本仓库不对其内容授权、播放使用、分发与再传播作保证。`VodSiteGate` 是工程启用与紧急停用开关，不构成内容授权证明；当前生产装配放行 `ikanbot`、`ncat22`、`xingfan`、`xifang` 与 `jisuzhuiju`，`pomo` 默认关闭。所有接入不执行页面脚本，不打开 WebView，不绕过地区限制、角色校验、挑战页或人机验证。

## 1. 播放提供者清单

后台对当前启用的生产站点并发提交反查任务；`sitePriority` 只决定候选索引与排序，不构成逐个提供者串行等待。`pomo` 作为观察期、默认关闭的提供者保留在测试装配中。目录与搜索页面只在后台用于按元数据反查，不构成用户可见的发现页。

| 提供者 | 当前状态 | 反查与解析要点 | 边界 |
|---|---|---|---|
| ikanbot | 生产启用 | 电影与电视剧目录页、搜索页用于反查；详情响应可带 `mtype`，缺失或非 `1`/`2` 时按 `2 → 1` 顺序探测 `/api/getResN`，两次均无有效分组才判契约不符；再按 `sourceId` 与 `episodeId` 精确定位候选 | 缺失 `videoId`、`resData` 等关键字段按契约失败处理，不以默认值掩盖；只接受 HTTPS HLS 直链；外部实测状态待外部或仓库内验收记录确认 |
| ncat22 | 生产启用 | 电影、电视剧与动漫栏目单页，搜索页提取 `t` Token 并随请求携带；`/detail/` 解析支持 `.detail-title` 与 `og:title`/`<title>` 兜底。存在 `#detail_line_N` 面板时按面板与 `a.episode-item` 配对，`a.source-item[href="#"]` 与 `source-item-label` 可补充来源名，未配对面板跳过；其余页面模式下，任一 `a.episode-item` 播放路径、`vodId`、`sourceId` 或标题不合规即整页返回契约失败；延迟页签模式只有全部面板仍未产生可用来源时才报契约失败。播放页提取 `playSource` 取 HLS `src` | 不分页，不执行 JS；拒绝非规范 URL、非 HTTPS 媒体地址与不支持的 `#EXT-X-KEY`；来源与剧集分别按 `sourceId`、`episodeId` 去重 |
| xingfan | 生产启用 | 电视剧、电影、动漫、综艺四栏目索引页用于后台反查（L1 前台默认仅展示 3 分类，不含综艺 Tab）；播放页提取 `zanpiancms_player` 聚合 id，经统一控制面向 `https://new.playerla.com/api/hub/resolve` 取值并解包 `lines[]`，按 `priority` 降序取通过 HTTPS 校验的直连地址 | 只登记四个栏目，`/xijupian/` 不在范围；拒绝 `back.playerla.com` 挑战页与 `signed` 线路；详情链接缺少线路号时按 `#detail_line_N` 面板号回退来源标识，见第 3 节；不绕过挑战页；HLS 广告过滤见[VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}}) |
| xifang | 生产启用 | 五分类（电影/电视剧/综艺/动漫/短剧）目录、搜索、详情与单页播放解析；详情按 `.module-tab-item.tab-item` 与 `.module-play-list` 页面顺序配对，播放页解析 `player_aaaa` 并只接受 HTTPS HLS 直链；线路可读文案为“稀饭线路” | 仅允许 `www.xifanys.com` 同主机 HTTPS 跳转与页面请求，不携带 Cookie；不跟随官方网页播放源，不绕过挑战页；真机验收记录待外部或仓库内验收记录确认 |
| jisuzhuiju | 生产启用 | 五分类（电影/电视剧/动漫/综艺/短剧）目录、搜索、详情与播放解析；详情按 `button.source-tab[data-target]` 与 `div.source-panel#source-N` 配对，剧集链接由 `a.episode-btn[href]` 映射 `playFrom` 与 `index`；通过 `/api/play-url` 返回 `mode = native` 的 HTTPS HLS 地址；线路可读文案为“极速线路” | 只允许 `jisuzhuiju.com` 精确主机；控制请求不跟随重定向，不发送 `Range`、Cookie 与 Referer；播放只接受 HTTPS HLS，不嵌入 iframe、不执行脚本；已知媒体 CDN 可能出现清单 302、响应头伪装与 429 冷却，按统一媒体与冷却规则处理 |
| pomo | 观察期，生产关闭 | 目录与搜索页用于反查，来源发现先走 `api.php?type=auto_search`，再走 `api.php?type=auto_detail` 获取提供者与剧集；`fengbao`、`xigua`、`tiantang`、`feifan` 按稳定别名归类；`fengbao` 直链取址失败按底层 `VodSiteError` 透传；`tiantang` 返回 403 时转为地区拒绝并进入提供者冷却 | 不调用返回 500 的第三方 `parse` 接口；网盘链接不包装为播放候选；`xigua` 无内联媒体且要求聚合来源时返回 `UNSUPPORTED_SOURCE` 与聚合提示，不跨源取址、不触发提供者熔断；上游协议与真机实测待外部或仓库内验收记录确认 |

`jisuzhuiju` 的能力声明覆盖分类、分页、搜索、详情、多线路与换线，关闭详情二级剧集请求；线路可读名称为“极速线路”。该站点已完成真机验收，覆盖电影与剧集分类、搜索、详情、`mode = native` 起播、换线、历史续播以及 Wi-Fi 与蜂窝出口，未出现持续卡顿或解码异常。

提供者的目录页与搜索页只按已知作品元数据反查，不能作为独立作品源出现在发现页。各提供者的支持声明只表示代码接口范围，不代表上游长期可用。

- **已放弃**：`kubb.tv`（历史外部实测结论：直连蜂窝出口首页返回 Cloudflare 403，需代理，已放弃；仓库内未保留原始验收记录，待外部记录确认）；替代源 `xifang` 已进入当前生产门禁，其验收记录待外部或仓库内记录确认。

## 2. 反查门禁与优先级

- **身份与门禁**：反查以 `VodWork` 的规范化中文名、原名或别名、年份、`mediaType` 与 `seasonNumber` 为准，并用稳定外部 ID 校验作品与季集身份。匹配必须通过 `EXACT_MATCH`；名称、年份、媒体类型、季集冲突或候选版本不确定时，不进入自动候选。
- **严格匹配**：`EXACT_MATCH` 才允许建立提供者与剧集的关系；同名同年的多个候选、特别篇与正片混排、版本不确定或元数据不足时拒绝自动匹配，不自动选首条，也不凭片名替换孤儿作品。
- **后台反查调度**：`VodWorkCandidateResolver` 把 `sitePriority` 中所有当前可用站点同时提交到后台执行器，优先级只在候选索引与排序中体现，不按站点分阶段串行回退。`sitePriority` 来源为注册表 `enabledSites`，当前顺序为 `ikanbot → ncat22 → xingfan → xifang → jisuzhuiju`；`pomo` 默认关闭。
- **播放故障转移默认顺序**：播放层另有独立默认优先级 `ikanbot → ncat22 → xingfan`，最终兜底站点为 `xingfan`。`xifang` 与 `jisuzhuiju` 不在默认优先级列表中，但仍会作为跨站候选按候选排名被尝试，因而可能先于兜底 `xingfan`；两者不自动成为兜底。
- **失败隔离**：一个提供者失败只影响该提供者为作品产生的候选，其他提供者与作品的其他剧集仍可使用；提供者停用后不进入注册表，也不参与后续反查。

## 3. 按集可播候选与缺失处理

- **按集映射**：每个 `VodEpisode` 只维护实际命中该集的候选；同一作品的不同集可以来自不同提供者，界面不显示这种来源差异，只显示该集是否可播。
- **缺集不补造**：提供者缺少某一集时，不借用其他提供者的剧集填充，也不创建空集条目。分集串含末尾 `#`、中间 `##`、缺字段或非法地址时，只保留可解析条目；脏段跳过并计数，全部跳过时为无候选。
- **来源边界**：解析器保留真实 `sourceId` 与提供者分组，禁止把数组下标、展示序号或页面导航区当作稳定来源；无法确认来源身份时返回失败或待确认，不伪造候选。`xingfan` 在播放链接缺少线路号时，以 `#detail_line_N` 的 `N` 作为 `sourceId` 回退值，这是受上游页面结构影响的结构性例外，列为后续硬化项。
- **极速追剧目录与搜索**：频道 `1` 为电视剧、`2` 为电影、`3` 为动漫、`4` 为综艺、`5` 为短剧；分类页使用 `/filter?channel={channel}&sort=hot&page=N`，搜索页使用 `/search?keyword={query}&field=all&page=N&sort=hits`，均只在后台用于按元数据反查。分类卡片位于 `.search-result-card` 下的 `a[href] > .vod-card`，标题取 `.vod-title`、副标题取 `.vod-subtitle`、角标取 `.vod-badge`、海报取 `.vod-cover img`；搜索卡片为 `.search-item`，标题取 `.search-item-title`、海报取 `.search-item-poster img`，分类由 `.search-item-type` 映射。搜索卡片的“类型：”元信息按 `·` 拆为年份（`19xx` / `20xx`）、地区与以逗号、顿号分隔的类型列表，缺失或格式不符时保持空值。详情链接只接受同主机的 `/detail/{workId}.html`，`workId` 必须为纯数字；海报按站点基址补全并校验，只保留 HTTPS，非法或 HTTP 地址置空，卡片不因海报缺失而丢弃。`#pageData` 的 `data-totalpages` 存在时按 `page < totalpages` 判定 `hasMore`，缺失按单页处理；搜索总数取“共 N 个结果”，缺失为 `null`；分类与搜索每页 12 个卡片。页码小于 1、频道越界或搜索关键词去空白后为空时不发请求，分别返回 `VodPageResult.PageError(page, VodLoadError.PARSE)` 与 `VodSearchPageResult.PageError(page, VodLoadError.PARSE)`；成功但无卡片时返回空列表、`hasMore = false`，页面明确给出总数时为 `0`。
- **极速追剧详情与来源**：详情标题取 `h1.detail-title`，海报取 `.detail-poster-wrapper img`，简介取 `.synopsis-content`，标签取 `.tag-pill`；`.meta-item` 的“年份”“地区”“类型”分别解析为年份、地区与类型数组，年份只接受四位数字，缺少元数据时保持空值。媒体类型按 JSON-LD 的 `@type` 区分 `Movie` 与 `TVSeries`，缺失或未知类型返回契约不符；评分与 `titleLogoUrl` 为空，`verifiedAliases` 为空，`metaTags` 由年份、地区、类型与标签去重生成。来源页签取 `button.source-tab[data-target]`，面板取 `div.source-panel#source-N`，按 `data-target` 与面板 `id` 精确配对；页签文本解码并压缩空白后作为展示名，匹配不到页签时为空；无有效条目的面板不生成来源组。面板只读取 `a.episode-btn[href]`，忽略 `button.episode-expand-btn`；播放链接必须为同主机的 `/vodplay/{workId}-{playFrom}-{index}.html`，`workId` 与详情一致、`playFrom` 为小写字母数字、`index` 为从 1 开始的十进制正整数，不读取 `data-index`。`sourceId` 全局等于 `playFrom`：跨面板重复的 `playFrom` 合并为同一来源组，组顺序按首次出现位置、展示名沿用首次有效页签；一个面板混入多个 `playFrom` 时按首次出现顺序拆分，组内按 `(playFrom, index)` 去重并保留首个。电影每个来源只保留页面顺序中的首个有效条目，电视剧、综艺、动漫与短剧保留全部有效条目。详情 `seasons` 取首个有效来源组的剧集列表 `groups.first().episodes`，`sourcesState = Loaded(groups)` 仍包含全部来源组；首个来源组的有效集数可能少于其他组，当前不跨组补齐，也不伪造集号。没有任何有效来源组时基础详情仍成功，`seasons` 为空，来源状态为 `Failed(EmptyPlayableSources)`。组名超长、含 URL 或站点键时由统一可读名称映射降级为“极速线路”。
- **播放页与媒体地址**：`playPageUrl` 存在时可填，可为 `null`，不保证按集唯一，也不得携带签名、Token 或查询串。当前实现中 `ikanbot` 可填作品级播放页，`pomo` 的 `fengbao` 为 `null`、`xigua` 为来源级播放页，`jisuzhuiju` 填规范化的 `/vodplay/{workId}-{playFrom}-{index}.html` 播放页；直链媒体地址只存在于当前解析结果与播放会话中。
- **来源展示与内部字段**：面向用户界面只展示当前来源的可读名称，不展示候选列表、不提供按提供者切换的入口；但内部字段按用途实际进入持久层与诊断。`siteKey` 会作为 `originSiteKey` 写入观看历史，并进入目录快照与质量统计键；`providerId` 进入质量统计键；`siteKey` 还会以 `site=` 字段出现在 `VodTraceRecorder` 脱敏报告与播放诊断弹窗中。`sourceId`、`episodeId` 用于候选与线路身份；这些字段不得作为用户可见的来源列表暴露，但不再宣称完全不进入历史、日志或持久化。

| 提供者 | `providerId` | `sourceId` | `episodeId` |
|---|---|---|---|
| ikanbot | 规范化 `flag`（小写、空白转 `-`、去首尾 `-`） | `{siteId}:{videoId}:{providerId}`；同一响应中重复时按出现顺序追加 `#2`、`#3` 等序号 | 媒体 URL 去查询串与片段后的 `scheme://host[:port]/path`；无法解析时退化为去掉 `?` 与 `#` 后的原串 |
| ncat22 | 节点 `data-provider-id`；缺失时为 `ncat22-{sourceId}` | 播放路径 `/play/{vodId}-{sourceId}-{episodeId}.html` 中的 `sourceId` | 同一路径中的 `episodeId` |
| xingfan | 固定 `xingfan`（来源组取该组首条的 `providerId`，空则回退站点键） | 播放链接第一段；缺失时回退到 `#detail_line_N` 的面板号 `N`（结构性例外） | 播放链接的季集组合段；聚合 id 不参与身份派生 |
| xifang | 固定 `xifang` | 播放页 `/vodplay/{workId}-{sid}-{nid}.html` 中的 `sid-{sid}` | 播放页链接中的 `nid-{nid}` |
| jisuzhuiju | 固定 `jisuzhuiju` | 来源组的 `playFrom`（跨面板同值合并） | 播放链接中的 `index` 十进制字符串 |
| pomo | `normalizeProvider(sourceName)`，稳定别名包括 `fengbao`、`xigua`、`tiantang`、`feifan` 等 | `v1|providerId|sourceName|recordId|routeKey`；`routeKey` 取显式线路标识清洗值或由提供者、记录 id、展示名与剧集列表摘要生成 `slug_sha1` | 显式稳定集标识清洗值；缺失时为 `ep_` 与 `sha1(title.lowercase() + "|" + url去掉query/fragment)` 前 16 位 |

- **稳定身份生成**：`providerId` 取提供者真实字段或固定键，不随目录条目、页面位置或会话变化。`sourceId` 与 `episodeId` 优先取上游稳定字段；上游缺少稳定字段时，仅允许适配器按提供者规则和上游作品、详情 id 或规范化线路、季集键确定性派生，不得使用数组下标、展示序号或页面导航位置。`xingfan` 的 `detail_line_N` 回退与 `pomo` 的求导结果属于当前已记录的站点特例，分别只依赖上游页面结构或相同稳定输入。不能确定派生输入时拒绝候选。
- **会话态边界**：签名 URL、临时 Token、播放期请求头、解析结果缓存、会话重试与跳过集合、短期负缓存及质量统计只在当前会话、进程或各自质量存储的有效期内使用，不带入身份生成。`siteKey` 会写入观看历史 `originSiteKey`、目录快照与质量统计键，`providerId` 会写入质量统计键；播放地址、签名参数、Token、Cookie 与原始 HTML 不因这些键落盘。

## 4. 请求与安全

- **请求隔离**：目录、搜索、详情、解析与播放页请求按用途使用独立策略；站点请求头只发送到策略声明的精确域名，不进入媒体分片、密钥或海报请求。跨主机重定向时清空旧请求头并按新目标重新判定。
- **统一控制面**：五个生产站点与观察期 `pomo` 的控制请求共用 `PinnedHttp1ControlClient`，由 `DnsPinnedSocketConnector` 每次按全量校验后的地址建连；不发送 `Range`。重定向按策略组合执行：`followRedirects = false` 时不跟随跳转，`ikanbot` 与 `jisuzhuiju` 属于此分支；`followRedirects = true` 且 `allowedRedirectHosts` 非空时，仅允许跳到名单中的精确 HTTPS 主机，`xingfan` 放行 `www.xingfan.cc`、`xingfan.cc` 与 `new.playerla.com`，`xifang` 放行 `www.xifanys.com`；`followRedirects = true` 且名单为空时不限制主机名单，但仍受 HTTPS、地址安全与最大跳数校验约束，`ncat22`、`pomo` 属于此分支。控制面响应按 `Content-Type` 的 `charset` 解码，在响应体上限内解压 `gzip` 或 `deflate`，未知或叠加编码 fail-closed；瞬态 `GET` 受总预算约束最多重试一次，`4xx`、安全拦截与契约错误不重试，诊断输出与 `LTV.NetDiag` 同源脱敏。
- **媒体头限制**：只有显式注册的兼容路径可以携带播放期媒体头，新提供者默认不发送；媒体头不含鉴权字段，不进入磁盘、快照、历史、质量统计或日志，跨会话不复用。
- **地址校验**：只接受 HTTPS；逐跳解析重定向并限制跳转链长度；拒绝私网、环回、链路本地、组播、保留地址与歧义主机；DNS 解析后校验全部地址，按已校验地址建连并保留原主机名与 SNI。
- **播放适配器失败语义**：播放解析适配器沿用统一细分语义：401 为 `AUTH_UNAVAILABLE`，403、挑战页与安全拒绝归入 `HTTP_FORBIDDEN`，404 为 `HTTP_NOT_FOUND`，429 为 `HTTP_RATE_LIMITED`，其余非 2xx（含 5xx）为 `NETWORK_ERROR`，响应体超限与契约错误为 `PARSE_ERROR`，套接字超时与 IO 异常为 `NETWORK_ERROR`。`VodResolveResult.Failure` 保留 `error`、`message`、`httpCode` 与 `detailCode`；401、403 的错误语义再由播放会话按签名过期与权限拒绝分开处理。`VodSiteError` 仅用于站点控制层与目录加载器，不具备 `UNSUPPORTED_SOURCE` 等播放错误成员。
- **极速追剧请求与解析接口**：目录、搜索、详情与 `GET /api/play-url?vodId={workId}&playFrom={sourceId}&index={episodeId}` 统一经 `PinnedHttp1ControlClient`；策略为 `followRedirects = false`、`allowedRedirectHosts = emptySet()`，精确请求主机为 `jisuzhuiju.com`，不发送 `Range`、`Cookie`、`Referer` 或 `Origin`。页面请求使用桌面 Chrome UA 与 `Accept: text/html,application/xhtml+xml`，API 请求使用 `Accept: */*`，两者均带 `Accept-Language: zh-CN,zh;q=0.9`。页面与 JSON 按 UTF-8 解码，沿用控制面压缩、响应体上限与地址安全校验；挑战页（`cf-mitigated: challenge` 或 `Just a moment` 正文）按禁止访问失败。每次解析只请求一次 API，不依赖播放页 HTML，不轮询其他线路；瞬态 `GET` 重试遵循本节总预算，429 不重试。入参在发请求前校验：`siteKey` 或 `providerId` 不是 `jisuzhuiju` 时返回 `UNSUPPORTED_SOURCE`（`source_mismatch`）；`workId` 非纯数字、`sourceId` 不是合法 `playFrom`、`episodeId` 不是正整数，或非空 `playPageUrl` 不等于 `https://jisuzhuiju.com/vodplay/{workId}-{playFrom}-{index}.html` 时返回 `PARSE_ERROR`（`contract_mismatch`）；`playPageUrl` 为 `null` 或空白时允许重取接口。

`api/play-url` 的响应按下表归一：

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

- **极速追剧成功结果与安全不变量**：成功时 `VodResolvedSession` 包含当前 `episodeRef` 与单条 `VodLineCandidate`：`url` 为 API 返回的 HTTPS HLS 地址，`priority = 0`，`headers = emptyMap()`，`allowedHeaderHosts = emptySet()`，`mimeType = "application/vnd.apple.mpegurl"`，`urlSafety = VALIDATED_HTTPS`，`providerKey = "jisuzhuiju"`；`expiresAtMs = null`，`resolvedAtMs` 取当前时钟采样。响应中的 `headers` 不采纳，也不添加到媒体请求。候选 `headers` 固定为空映射，`allowedHeaderHosts = emptySet()` 本身不是 deny-all 约束，不能在通用层把空白名单误当作拒绝所有媒体头，单测必须直接断言 `headers.isEmpty()`。失败日志只记录结果分类、`detailCode` 与状态码；不记录 API URL、完整媒体 URL、查询串或响应正文。`url` 不是稳定身份，同一候选重解析后可以变化，`playFrom` 与 `index` 才构成 `sourceId`、`episodeId`。
- **极速追剧媒体 CDN 兼容**：媒体清单可能返回 302（媒体层按 HTTPS 与地址安全规则跟随，含跨主机目标），相对分片 URI 按清单最终 URL 解析；清单与分片的响应头可能出现与正文不一致的图片类型（例如 `image/png`），播放器不按 `Content-Type` 拦截，按 HLS 正文解析；短时间连续请求可能触发 HTTP 429，按第 5 节进入提供者冷却、不重试。该站点已按此路径完成真机起播、换线与出口切换验收。
- **目录与搜索加载器语义**：目录与搜索加载器只使用 `VodLoadError` 的 `NETWORK`、`TIMEOUT`、`PARSE` 与 `UPSTREAM`。非 2xx、挑战页以及部分超限响应会折叠为 `UPSTREAM`，不会在加载器层细分 401、403、404、429 与 5xx；超时单独归为 `TIMEOUT`，契约字段缺失归为 `PARSE`。`xingfan`、`xifang`、`ikanbot`、`ncat22`、`jisuzhuiju` 的加载器不保存跨请求错误状态；`PomoCatalogLoader` 持有 `generationByWork`、`entriesByKey`、`sourceCache` 与 `cooldownUntilMs` 等跨请求缓存、代际与冷却状态，`tiantang` 403 另有提供者级冷却，因此不能把它当作无状态并发复用实例。
- **签名与权限边界**：签名 URL 或临时 Token 只属于当前播放会话，不持久化、不跨会话复用。401、403 先按语义分类：明确为签名或临时令牌过期时，允许播放层在同一提供者内按会话预算有限次重新解析；明确无权限、角色校验或地区限制时，立即停止当前提供者访问，不重试、不跨站切换规避，也不尝试绕过；当前实现没有独立的提供者级停止状态对象。
- **禁止行为**：不执行页面脚本，不绕过挑战页、人机验证、地区限制或角色校验；不接入网盘、磁力、DRM 与私有解密流。

## 5. 短期负缓存与冷却

- **逻辑键**：负缓存使用 `VodLineNegativeKey(siteKey, lineId)`。`lineId` 默认由 `providerId`、`sourceId`、`episodeId` 拼接，`normalizedRouteKey` 是可选段；当前播放故障转移未传入 `normalizedRouteKey`。短 TTL 只保存已确认失效的事实，不保存完整签名 URL、Token 或请求头。
- **写入条件**：负缓存只在确定性失效时写入。`NetworkUnavailable`、`Timeout`、`SignedUrlExpired`、`AmbiguousMatch`、`NoTrustedMatch` 不写入；`HttpStatus` 只有 403、404、410 写入，401 不写；`ContractMismatch`、`GeoOrRoleBlocked`、`TlsOrSafetyReject`、`EmptyPlayableSources` 写入。明确权限或地区限制会立即终止当前会话，不自动重试，也不跨站规避。
- **限流冷却**：429 使当前提供者立即进入冷却并停止后续请求，不要求重复确认，也没有通用提供者级熔断计数；冷却期内调度继续尝试其他独立提供者，全部独立提供者均不可用或处于冷却期时进入终态。`pomo` 的 `tiantang` 返回 403 时还会进入提供者冷却。`jisuzhuiju` 短时间连续解析时可能触发 429，同样进入提供者冷却且不重试。429 不写永久失败，不无限重试，也不绕过上游限流。
- **作用范围**：单集候选失效只跳过该集的该候选，不把整个提供者判为不可用；单站 429 冷却只影响该站点的后续请求，其他集的映射保持有效；明确权限或地区限制停止当前会话，不触发跨站规避。
- **清理**：`resetSessionAttempts()` 只清空当前会话的尝试与跳过集合及提示，不清线路负缓存或冷却；用户手动重试还会调用 `clearCurrentLineNegativeCache()` 清除当前线路负缓存；`invalidateSite(siteKey)` 提供站点级清理接口，但当前生产流程未在“提供者停用/版本变化”时自动调用它。不提供后台定时轮询。

## 6. VOD HLS 插播广告过滤

VOD HLS 插播广告过滤属于播放内核的 Media Playlist 解析阶段，入口、算法、失败边界与阈值见[VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}})；阈值绝对值统一登记在[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})的 VOD HLS 阈值表。

## 相关文档

- [点播数据架构]({{< relref "/docs/develop/data/vod" >}})
- [点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})
- [VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}})
- [点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})
- [点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})
