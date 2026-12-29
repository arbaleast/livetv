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
> `ikanbot`、`ncat22`、`xingfan`、`xifang`、`jisuzhuiju` 是第三方公开站点，本仓库不对其内容授权、播放使用、分发与再传播作保证。`VodSiteGate` 是工程启用与紧急停用开关，不构成内容授权证明；当前生产装配放行 `ikanbot`、`ncat22`、`xingfan`、`xifang` 与 `jisuzhuiju`。所有接入不执行页面脚本，不打开 WebView，不绕过地区限制、角色校验、挑战页或人机验证。

## 1. 播放提供者清单

后台对当前启用的生产站点并发提交反查任务；`sitePriority` 只决定候选索引与排序，不构成逐个提供者串行等待。目录与搜索页面只在后台用于按元数据反查，不构成用户可见的发现页。

| 提供者 | 当前状态 | 反查与解析要点 | 边界 |
|---|---|---|---|
| ikanbot | 生产启用 | 电影与电视剧目录页、搜索页用于反查；详情响应可带 `mtype`，缺失或非 `1`/`2` 时按 `2 → 1` 顺序探测 `/api/getResN`，两次均无有效分组才判契约不符；再按 `sourceId` 与 `episodeId` 精确定位候选 | 缺失 `videoId`、`resData` 等关键字段按契约失败处理，不以默认值掩盖；只接受 HTTPS HLS 直链；外部实测状态待外部或仓库内验收记录确认 |
| ncat22 | 生产启用 | 电影、电视剧与动漫栏目单页，搜索页提取 `t` Token 并随请求携带；`/detail/` 解析支持 `.detail-title` 与 `og:title`/`<title>` 兜底。存在 `#detail_line_N` 面板时按面板与 `a.episode-item` 配对，`a.source-item[href="#"]` 与 `source-item-label` 可补充来源名，未配对面板跳过；其余页面模式下，任一 `a.episode-item` 播放路径、`vodId`、`sourceId` 或标题不合规即整页返回契约失败；延迟页签模式只有全部面板仍未产生可用来源时才报契约失败。播放页提取 `playSource` 取 HLS `src` | 不分页，不执行 JS；拒绝非规范 URL、非 HTTPS 媒体地址与不支持的 `#EXT-X-KEY`；来源与剧集分别按 `sourceId`、`episodeId` 去重 |
| xingfan | 生产启用 | 电视剧、电影、动漫、综艺四栏目索引页用于后台反查（L1 前台默认仅展示 3 分类，不含综艺 Tab）；播放页提取 `zanpiancms_player` 聚合 id，经统一控制面向 `https://new.playerla.com/api/hub/resolve` 取值并解包 `lines[]`，按 `priority` 降序取通过 HTTPS 校验的直连地址 | 只登记四个栏目，`/xijupian/` 不在范围；拒绝 `back.playerla.com` 挑战页与 `signed` 线路；详情链接缺少线路号时按 `#detail_line_N` 面板号回退来源标识，见第 3 节；不绕过挑战页；HLS 广告过滤见[VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}}) |
| xifang | 生产启用 | 五分类（电影/电视剧/综艺/动漫/短剧）目录、搜索、详情与单页播放解析；详情按 `.module-tab-item.tab-item` 与 `.module-play-list` 页面顺序配对，播放页解析 `player_aaaa` 并只接受 HTTPS HLS 直链；线路可读文案为“稀饭线路” | 仅允许 `www.xifanys.com` 同主机 HTTPS 跳转与页面请求，不携带 Cookie；不跟随官方网页播放源，不绕过挑战页；真机验收记录待外部或仓库内验收记录确认 |
| jisuzhuiju | 生产启用 | 五分类（电影/电视剧/动漫/综艺/短剧）目录、搜索、详情与播放解析；详情按 `button.source-tab[data-target]` 与 `div.source-panel#source-N` 配对，剧集链接由 `a.episode-btn[href]` 映射 `playFrom` 与 `index`；通过 `/api/play-url` 返回 `mode = native` 的 HTTPS HLS 地址；线路可读文案为“极速线路” | 只允许 `jisuzhuiju.com` 精确主机；控制请求不跟随重定向，不发送 `Range`、Cookie 与 Referer；播放只接受 HTTPS HLS，不嵌入 iframe、不执行脚本；已知媒体 CDN 可能出现清单 302、响应头伪装与 429 冷却，按统一媒体与冷却规则处理 |

`jisuzhuiju` 的能力声明覆盖分类、分页、搜索、详情、多线路与换线，关闭详情二级剧集请求；线路可读名称为“极速线路”。该站点已完成真机验收，覆盖电影与剧集分类、搜索、详情、`mode = native` 起播、换线、历史续播以及 Wi-Fi 与蜂窝出口，未出现持续卡顿或解码异常。

提供者的目录页与搜索页只按已知作品元数据反查，不能作为独立作品源出现在发现页。各提供者的支持声明只表示代码接口范围，不代表上游长期可用。

- **已放弃**：`kubb.tv`（历史外部实测结论：直连蜂窝出口首页返回 Cloudflare 403，需代理，已放弃；仓库内未保留原始验收记录，待外部记录确认）；替代源 `xifang` 已进入当前生产门禁，其验收记录待外部或仓库内记录确认。

## 2. 反查门禁与优先级

- **身份与门禁**：反查以 `VodWork` 的规范化中文名、原名或别名、年份、`mediaType` 与 `seasonNumber` 为准，并用稳定外部 ID 校验作品与季集身份。匹配必须通过 `EXACT_MATCH`；名称、年份、媒体类型、季集冲突或候选版本不确定时，不进入自动候选。
- **严格匹配**：`EXACT_MATCH` 才允许建立提供者与剧集的关系；同名同年的多个候选、特别篇与正片混排、版本不确定或元数据不足时拒绝自动匹配，不自动选首条，也不凭片名替换孤儿作品。
- **拒绝原因顺序**：跨站匹配的拒绝原因优先返回结构性冲突，`year_mismatch`、`season_mismatch`、`episode_mismatch`、`type_mismatch` 先于 `year_missing`；缺年只在没有结构性冲突时作为原因，标题不一致返回 `title_mismatch`，严格 `EXACT_MATCH` 门禁不因缺年放宽。
- **后台反查调度**：`VodWorkCandidateResolver` 把 `sitePriority` 中所有当前可用站点同时提交到后台执行器，优先级只在候选索引与排序中体现，不按站点分阶段串行回退。`sitePriority` 来源为注册表 `enabledSites`，当前顺序为 `ikanbot → ncat22 → xingfan → xifang → jisuzhuiju`。
- **共享在途查询的取消**：L2 与 L3 共享的按季在途查询由独立内部取消令牌托管，不借用调用方 Scope。单个等待者取消或自身 Stage B 超时只解除该等待者且不再投递其结果，L2 返回非完整快照而不写成已确认无源；只有活跃等待者全部离开后，才取消共享查询令牌、中断站点执行（含 Pinned HTTP、DNS 与 TLS 握手）、移除单飞条目并阻止后续重试。
- **播放故障转移默认顺序**：播放层另有独立默认优先级 `ikanbot → ncat22 → xingfan → xifang → jisuzhuiju`，与当前生产启用站点顺序一致；跨站阶段按该顺序切换，不再设置单独的站点兜底。
- **失败隔离**：一个提供者失败只影响该提供者为作品产生的候选，其他提供者与作品的其他剧集仍可使用；提供者停用后不进入注册表，也不参与后续反查。

## 3. 按集可播候选与缺失处理

- **按集映射**：每个 `VodEpisode` 只维护实际命中该集的候选；同一作品的不同集可以来自不同提供者，界面不显示这种来源差异，只显示该集是否可播。
- **缺集不补造**：提供者缺少某一集时，不借用其他提供者的剧集填充，也不创建空集条目。分集串含末尾 `#`、中间 `##`、缺字段或非法地址时，只保留可解析条目；脏段跳过并计数，全部跳过时为无候选。
- **来源边界**：解析器保留真实 `sourceId` 与提供者分组，禁止把数组下标、展示序号或页面导航区当作稳定来源；无法确认来源身份时返回失败或待确认，不伪造候选。`xingfan` 在播放链接缺少线路号时，以 `#detail_line_N` 的 `N` 作为 `sourceId` 回退值，这是受上游页面结构影响的结构性例外，列为后续硬化项。
- **极速追剧目录与搜索**：频道 `1` 为电视剧、`2` 为电影、`3` 为动漫、`4` 为综艺、`5` 为短剧；分类页使用 `/filter?channel={channel}&sort=hot&page=N`，搜索页使用 `/search?keyword={query}&field=all&page=N&sort=hits`，均只在后台用于按元数据反查。分类卡片位于 `.search-result-card` 下的 `a[href] > .vod-card`，标题取 `.vod-title`、副标题取 `.vod-subtitle`、角标取 `.vod-badge`、海报取 `.vod-cover img`；搜索卡片为 `.search-item`，标题取 `.search-item-title`、海报取 `.search-item-poster img`，分类由 `.search-item-type` 映射。搜索卡片的“类型：”元信息按 `·` 拆为年份（`19xx` / `20xx`）、地区与以逗号、顿号分隔的类型列表，缺失或格式不符时保持空值。详情链接只接受同主机的 `/detail/{workId}.html`，`workId` 必须为纯数字；海报按站点基址补全并校验，只保留 HTTPS，非法或 HTTP 地址置空，卡片不因海报缺失而丢弃。`#pageData` 的 `data-totalpages` 存在时按 `page < totalpages` 判定 `hasMore`，缺失按单页处理；搜索总数取“共 N 个结果”，缺失为 `null`；分类与搜索每页 12 个卡片。页码小于 1、频道越界或搜索关键词去空白后为空时不发请求，分别返回 `VodPageResult.PageError(page, VodLoadError.PARSE)` 与 `VodSearchPageResult.PageError(page, VodLoadError.PARSE)`；成功但无卡片时返回空列表、`hasMore = false`，页面明确给出总数时为 `0`。
- **极速追剧详情与来源**：详情标题取 `h1.detail-title`，海报取 `.detail-poster-wrapper img`，简介取 `.synopsis-content`，标签取 `.tag-pill`；`.meta-item` 的“年份”“地区”“类型”分别解析为年份、地区与类型数组，年份只接受四位数字，缺少元数据时保持空值。媒体类型按 JSON-LD 的 `@type` 区分 `Movie` 与 `TVSeries`，缺失或未知类型返回契约不符；评分与 `titleLogoUrl` 为空，`verifiedAliases` 为空，`metaTags` 由年份、地区、类型与标签去重生成。来源页签取 `button.source-tab[data-target]`，面板取 `div.source-panel#source-N`，按 `data-target` 与面板 `id` 精确配对；页签文本解码并压缩空白后作为展示名，匹配不到页签时为空；无有效条目的面板不生成来源组。面板只读取 `a.episode-btn[href]`，忽略 `button.episode-expand-btn`；播放链接必须为同主机的 `/vodplay/{workId}-{playFrom}-{index}.html`，`workId` 与详情一致、`playFrom` 为小写字母数字、`index` 为从 1 开始的十进制正整数，不读取 `data-index`。`sourceId` 全局等于 `playFrom`：跨面板重复的 `playFrom` 合并为同一来源组，组顺序按首次出现位置、展示名沿用首次有效页签；一个面板混入多个 `playFrom` 时按首次出现顺序拆分，组内按 `(playFrom, index)` 去重并保留首个。电影每个来源只保留页面顺序中的首个有效条目，电视剧、综艺、动漫与短剧保留全部有效条目。详情 `seasons` 取首个有效来源组的剧集列表 `groups.first().episodes`，`sourcesState = Loaded(groups)` 仍包含全部来源组；首个来源组的有效集数可能少于其他组，当前不跨组补齐，也不伪造集号。没有任何有效来源组时基础详情仍成功，`seasons` 为空，来源状态为 `Failed(EmptyPlayableSources)`。组名超长、含 URL 或站点键时由统一可读名称映射降级为“极速线路”。
- **播放页与媒体地址**：`playPageUrl` 存在时可填，可为 `null`，不保证按集唯一，也不得携带签名、Token 或查询串。当前实现中 `ikanbot` 可填作品级播放页，`jisuzhuiju` 填规范化的 `/vodplay/{workId}-{playFrom}-{index}.html` 播放页；直链媒体地址只存在于当前解析结果与播放会话中。
- **来源展示与内部字段**：面向用户界面只展示当前来源的可读名称，不展示候选列表、不提供按提供者切换的入口；但内部字段按用途实际进入持久层与诊断。`siteKey` 会作为 `originSiteKey` 写入观看历史，并进入目录快照与质量统计键；`providerId` 进入质量统计键；`siteKey` 还会以 `site=` 字段出现在 `VodTraceRecorder` 脱敏报告与播放诊断弹窗中。`sourceId`、`episodeId` 用于候选与线路身份；这些字段不得作为用户可见的来源列表暴露，但不再宣称完全不进入历史、日志或持久化。

| 提供者 | `providerId` | `sourceId` | `episodeId` |
|---|---|---|---|
| ikanbot | 规范化 `flag`（小写、空白转 `-`、去首尾 `-`） | `{siteId}:{videoId}:{providerId}`；同一响应中重复时按出现顺序追加 `#2`、`#3` 等序号 | 媒体 URL 去查询串与片段后的 `scheme://host[:port]/path`；无法解析时退化为去掉 `?` 与 `#` 后的原串 |
| ncat22 | 节点 `data-provider-id`；缺失时为 `ncat22-{sourceId}` | 播放路径 `/play/{vodId}-{sourceId}-{episodeId}.html` 中的 `sourceId` | 同一路径中的 `episodeId` |
| xingfan | 固定 `xingfan`（来源组取该组首条的 `providerId`，空则回退站点键） | 播放链接第一段；缺失时回退到 `#detail_line_N` 的面板号 `N`（结构性例外） | 播放链接的季集组合段；聚合 id 不参与身份派生 |
| xifang | 固定 `xifang` | 播放页 `/vodplay/{workId}-{sid}-{nid}.html` 中的 `sid-{sid}` | 播放页链接中的 `nid-{nid}` |
| jisuzhuiju | 固定 `jisuzhuiju` | 来源组的 `playFrom`（跨面板同值合并） | 播放链接中的 `index` 十进制字符串 |

- **稳定身份生成**：`providerId` 取提供者真实字段或固定键，不随目录条目、页面位置或会话变化。`sourceId` 与 `episodeId` 优先取上游稳定字段；上游缺少稳定字段时，仅允许适配器按提供者规则和上游作品、详情 id 或规范化线路、季集键确定性派生，不得使用数组下标、展示序号或页面导航位置。`xingfan` 的 `detail_line_N` 回退属于当前已记录的站点特例，只依赖上游页面结构。不能确定派生输入时拒绝候选。
- **会话态边界**：签名 URL、临时 Token、播放期请求头、解析结果缓存、会话重试与跳过集合、短期负缓存及质量统计只在当前会话、进程或各自质量存储的有效期内使用，不带入身份生成。`siteKey` 会写入观看历史 `originSiteKey`、目录快照与质量统计键，`providerId` 会写入质量统计键；播放地址、签名参数、Token、Cookie 与原始 HTML 不因这些键落盘。

## 4. 请求与安全

- **请求隔离**：目录、搜索、详情、解析与播放页请求按用途使用独立策略；站点请求头只发送到策略声明的精确域名，不进入媒体分片、密钥或海报请求。跨主机重定向时清空旧请求头并按新目标重新判定。
- **统一控制面**：五个生产站点的控制请求共用 `PinnedHttp1ControlClient`，由 `DnsPinnedSocketConnector` 每次按全量校验后的地址建连；不发送 `Range`。重定向按策略组合执行：`followRedirects = false` 时不跟随跳转，`ikanbot` 与 `jisuzhuiju` 属于此分支；`followRedirects = true` 且 `allowedRedirectHosts` 非空时，仅允许跳到名单中的精确 HTTPS 主机，`xingfan` 放行 `www.xingfan.cc`、`xingfan.cc` 与 `new.playerla.com`，`xifang` 放行 `www.xifanys.com`；`followRedirects = true` 且名单为空时不限制主机名单，但仍受 HTTPS、地址安全与最大跳数校验约束，`ncat22` 属于此分支。控制面响应按 `Content-Type` 的 `charset` 解码，在响应体上限内解压 `gzip` 或 `deflate`，未知或叠加编码 fail-closed；瞬态 `GET` 受总预算约束最多重试一次，`4xx`、安全拦截与契约错误不重试，诊断输出与 `LTV.NetDiag` 同源脱敏。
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
- **目录与搜索加载器语义**：目录与搜索加载器只使用 `VodLoadError` 的 `NETWORK`、`TIMEOUT`、`PARSE` 与 `UPSTREAM`。非 2xx、挑战页以及部分超限响应会折叠为 `UPSTREAM`，不会在加载器层细分 401、403、404、429 与 5xx；超时单独归为 `TIMEOUT`，契约字段缺失归为 `PARSE`。`xingfan`、`xifang`、`ikanbot`、`ncat22`、`jisuzhuiju` 的加载器不保存跨请求错误状态。
- **签名与权限边界**：签名 URL 或临时 Token 只属于当前播放会话，不持久化、不跨会话复用。401、403 先按语义分类：明确为签名或临时令牌过期时，允许播放层在同一提供者内按会话预算有限次重新解析；明确无权限、角色校验或地区限制时，立即停止当前提供者访问，不重试、不跨站切换规避，也不尝试绕过；当前实现没有独立的提供者级停止状态对象。
- **禁止行为**：不执行页面脚本，不绕过挑战页、人机验证、地区限制或角色校验；不接入网盘、磁力、DRM 与私有解密流。

## 5. 短期负缓存与冷却

- **逻辑键**：负缓存使用 `VodLineNegativeKey(siteKey, lineId)`。`lineId` 默认由 `providerId`、`sourceId`、`episodeId` 拼接，`normalizedRouteKey` 是可选段；当前播放故障转移未传入 `normalizedRouteKey`。短 TTL 只保存已确认失效的事实，不保存完整签名 URL、Token 或请求头。
- **写入条件**：负缓存只在确定性失效时写入。`NetworkUnavailable`、`Timeout`、`SignedUrlExpired`、`AmbiguousMatch`、`NoTrustedMatch` 不写入；`HttpStatus` 只有 403、404、410 写入，401 不写；`ContractMismatch`、`GeoOrRoleBlocked`、`TlsOrSafetyReject`、`EmptyPlayableSources` 写入。明确权限或地区限制会立即终止当前会话，不自动重试，也不跨站规避。
- **限流冷却**：429 使当前提供者立即进入冷却并停止后续请求，不要求重复确认，也没有通用提供者级熔断计数；冷却期内调度继续尝试其他独立提供者，全部独立提供者均不可用或处于冷却期时进入终态。`jisuzhuiju` 短时间连续解析时可能触发 429，同样进入提供者冷却且不重试。429 不写永久失败，不无限重试，也不绕过上游限流。
- **作用范围**：单集候选失效只跳过该集的该候选，不把整个提供者判为不可用；单站 429 冷却只影响该站点的后续请求，其他集的映射保持有效；明确权限或地区限制停止当前会话，不触发跨站规避。
- **清理**：`resetSessionAttempts()` 只清空当前会话的尝试与跳过集合及提示，不清线路负缓存或冷却；用户手动重试还会调用 `clearCurrentLineNegativeCache()` 清除当前线路负缓存；`invalidateSite(siteKey)` 提供站点级清理接口，但当前生产流程未在“提供者停用/版本变化”时自动调用它。不提供后台定时轮询。

## 6. VOD HLS 插播广告过滤

VOD HLS 插播广告过滤属于播放内核的 Media Playlist 解析阶段，入口、算法、失败边界与阈值见[VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}})；阈值绝对值统一登记在[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})的 VOD HLS 阈值表。

## 7. lxyy 聚合源接入（待真机验收）

> [!NOTE] 待验收
> `lxyy` 的代码、离线合成测试与线上只读探针已完成：`mj`、`360zy`、`ik`、`md` 四源通过无头媒体探针，`jl`、`dytt` 因无头清单返回 HTTP 403 被排除。生产门禁保持关闭，待真机验收通过后放行并并入第 1 至 5 节；当前生产门禁、站点清单、默认顺序与测试仍以第 1 至 5 节的五站现状为准。

### 7.1 站点与接入范围

`lxyy` 聚合源以 `tv.lxyy.club` 为站点主机，通过同主机 `/api/proxy.php` 的 JSON 接口读取搜索与详情。站点档案声明搜索、详情、多来源与换线能力，不声明分类和分页；该站点只用于后台按元数据反查，不提供独立分类浏览。

允许请求的接口行为仅限 `action=search&wd={关键词}&page=1` 与 `action=detail&source={来源}&id={作品 id}`。搜索固定只取第 1 页，`page` 大于 1 时不发请求并返回空页；`page` 小于 1 或 `wd` 为空白时不发请求并返回本地参数错误；未知 `action` 不转发代理请求。响应必须满足 JSON 契约，`success = false`、`need_captcha`、限流和风控状态按失败处理，不重试、不绕过验证码。

直连 HLS 上游固定为 `mj`、`360zy`、`ik`、`md`，顺序沿用站点配置中剔除官方源后的 `source_order`，并只保留已通过无头探针的四源。`qilin`、`fy` 依赖外部播放器或解析器，不接入；`jlplayer` 分组返回播放页而非媒体地址，同样跳过。`jl`（`jlm3u8`）与 `dytt`（`dyttm3u8`）经线上只读探针确认，无头媒体清单返回 HTTP 403 `access_denied`/`forbidden`，不满足空媒体头契约，移入排除来源。接入分组为 `mj` 的 `mjzy`、`360zy` 的 `360zy`、`ik` 的 `ikm3u8` 与 `md` 的 `modum3u8`；同一来源后续新增的其他分组仅在同时满足直连 HTTPS HLS 校验时按同一规则处理。

### 7.2 搜索聚合与作品身份

搜索行的 `name`、`year`、`area`、`type`、`pic` 与来源 `source` 只作为上游事实。标题按跨站匹配器的规范化规则（NFKC、小写、仅保留字母数字）得到规范标题；年份按 `LxyyProtocol.parseYear` 归一化并提取起始年：只接受 1900 至 2100 的四位年份，或“四位起始年 + 区间连接符（`-`、`–`、`—`、`~`、`～`，连接符两侧允许可选空格）+ 可选四位终止年”，终止年须不早于起始年且同在 1900 至 2100。完整日期（如 `2019-05-01`）、年月格式（如 `2019-05`）、倒挂区间或带文字前后缀的字符串返回空。四直连源的搜索行 `year` 普遍为空字符串，详情层偶现区间写法（如 `2019–`、`2019-2020`），缺失时记录为无年份；跨站严格年份匹配规则不放宽。`area` 不参与作品身份键，仅用于展示并从固定来源顺序中的首个非空值取得，避免不同上游的地区文案差异制造歧义。

类型标签按包含关系归一：包含 `剧`、`综艺`、`国综`、`日综`、`韩综`、`港综`、`台综`、`动漫`、`动画`、`番剧` 任一文案的归为剧集；否则包含 `电影` 或以 `片` 结尾的归为电影；其余保持 UNKNOWN。判定按上述顺序进行，不猜测补全。

同一规范标题、年份、媒体类型、季标记与版本标记的搜索结果合并为一个作品；缺少年份的条目单独成组，不并入有年份的同名组，也不在再次搜索或 `partial` 响应后自动迁移到另一年份组。同一作品键下若同时出现明确的电影与剧集类型，则按类型拆分；只有一种明确类型时 UNKNOWN 行并入该类型，没有明确类型时保持 UNKNOWN 组。季标记与版本标记沿用匹配器对 `第N季`、`S1`、`Season 1`、`特别篇`、`总集篇`、`剧场版`、`OVA`、`SP`、`TC` 等的识别结果；同一作品的不同季、不同标记以及未进入标记表的 `加更版` 均分别成组。仅含被排除来源的组不产出搜索结果；组内同一来源出现多个不同上游 id 时该来源不可用于详情请求；全部来源均不可用时该组不产出。

作品主键采用可逆的版本化编码，不使用数组下标、来源集合或展示字段，`workId` 格式为：

```text
lxyy-1.<Base64URL(规范标题)>.<YYYY|n>.<m|t|u>.<sN|sx>.<标记码|0>
```

- 字段以 `.` 分隔，Base64URL 使用 UTF-8 且不带 `=` 填充；标记码固定为 `DC`（导演剪辑版）、`EX`（加长版）、`UC`（未删减）、`PR`（抢先版）、`TC`、`SPL`（特别篇）、`REC`（总集篇）、`MOV`（剧场版）、`OVA`、`SP`，按字典序用 `-` 连接，无标记为 `0`；类型 `m` 为电影、`t` 为剧集、`u` 为未知；季号 `sN` 为已识别数字，缺失为 `sx`。
- 规范化标题为空、UTF-8 超过 300 字节、`workId` 超过 512 字符、年份不是 1900 至 2100 的四位数字且不为 `n`，或编码后含 `A-Za-z0-9._-` 之外字符时不产出作品。解码时逐段校验版本、字段数量、Base64URL、年份（仍须为 1900 至 2100 的四位数字或 `n`）、类型、季号与标记码，任一项非法按无效主键处理。
- 无年份条目的 `workId` 固定带 `n` 字段；再次搜索或 `partial` 响应中若该无年份组消失，不寻找其他年份的同名组替代。同一标题、年份、类型、季与标记重新出现时得到同一 `workId`，不受来源数量、来源顺序或 `partial` 截断影响。

`VodWorkSummary` 的 `categoryId` 只取 `movie`、`tv` 或空字符串，`detailPageUrl` 置空；来源集合、上游 `source:id` 与原始标题不写入 `workId`。搜索固定返回 `hasMore = false`，`totalCount` 为聚合后的作品数；`partial = true` 仍按可用行解析，不重试、不将其视为完整列表，也不提高 `hasMore`。

### 7.3 详情、来源组与剧集

`loadDetail` 从 `workId` 还原规范标题、年份、类型、季与标记，用 `action=search&wd={规范标题}&page=1` 复核并找到同一作品键的分组；`detailPageUrl` 不参与请求。复核无分组时返回详情失败；复核成功但只含排除来源时保留基础详情并给出无可用来源状态。随后仅向该组内通过唯一性检查的四个直连来源按并发上限 4 有界并发请求 `action=detail`，同一来源最多 1 次，不访问其他未在组内的来源。并发返回仅用于填充各来源结果，最终成功来源、基础字段、年份与线路分组严格按 `mj`、`360zy`、`ik`、`md` 顺序组装，与完成先后无关。搜索响应已观察到 `partial` 字段；详情接口的线上只读探针确认正常响应不含 `partial` 字段，缺失按 `false` 处理。某来源失败或预算截止只丢弃未完成或失败的来源，至少一个来源成功即保留基础详情与成功来源组，并返回已成功来源的部分结果；全部来源失败才返回详情失败，聚合错误优先级为 `UPSTREAM`、`PARSE`、`TIMEOUT`、`NETWORK`。若至少一个来源成功但没有任何有效 HLS 来源组，则返回基础详情、`sourcesState = Failed(EmptyPlayableSources)`，不编造空组或借用其他作品集数。

单次 `loadDetail` 的逻辑请求上限为 1 次搜索复核加 4 次来源详情（共 5 次）；只有网络或超时类单次失败且总预算仍有至少 2 秒时才允许重试同一请求 1 次，最多 6 次 HTTP 尝试，非 2xx、风控、验证码、取消和解析失败不重试。单请求基础超时为 8000 ms，整次 `loadDetail` 总预算为 12 秒；每个请求的实际超时按 `min(basePolicy.timeoutMs, remainingMs - 250 ms)` 从剩余预算动态裁剪，剩余不超过 1 秒（1000 ms）时不再发起新请求或重试。预算截止时取消未完成子任务并保留已成功来源的部分结果。429、验证码或风控响应立即停止后续来源请求与重试，为外层候选解析的 20 秒阶段预算留出余量。

加载器在进程内维护两级线程安全有界内存缓存：搜索缓存按规范化关键词与页码（仅第 1 页）索引，TTL 90 秒、最多 32 条，只在搜索成功、未触发 `need_captcha` 且 `partial = false` 时写入；详情缓存按 `workId` 索引，TTL 60 秒、最多 32 条，只在至少一个直连来源成功、搜索响应非 `partial` 且未触发 `need_captcha`、限流、风控、取消或预算截止时写入。缓存超过容量时淘汰最旧条目；搜索与详情缓存各自独立过期。缓存仅存于进程内，不落盘，不改变 `workId`、`sourceId`、`VodEpisodeRef` 或本地持久层。`searchPage` 命中未过期搜索缓存时不发网络请求；`loadDetail` 优先复用未过期搜索分组与详情缓存；播放解析 `LxyySourceAdapter` 不读取详情缓存，仍直接发起一次新鲜的 `action=detail` 请求。

集名统一去除首尾空白、把内部连续空白折叠为单个空格，其余字符保持原样；空集名跳过。`episodes[]` 的每个 `(source, group)` 分开处理，不合并同名来源的不同分组。每个分组先过滤掉非 HTTPS、路径不以 `.m3u8` 结尾、名称为空或字段类型不符的集；规范化名称后同一 `(source, group)` 内重名的集全部丢弃，不保留首条。剧集保持详情响应顺序；电影（类型 `m`）仅保留过滤后的首条有效集，剧集保留全部不重名有效集。有效集为空的分组不进入 `sourcesState`。

详情的基础字段取固定来源顺序下首个成功的来源响应，后续成功响应只补充空字段，不覆盖已有非空字段。每个有效 `(source, group)` 生成一个 `VodSourceGroup`，`sourceId` 使用下述来源键（`upstreamId` 取该来源详情响应中的作品 id），`providerId` 为上游来源代码（`mj`、`360zy`、`ik`、`md`），`displayName` 使用该来源的 `source_name`（去除首尾空白，为空时退回来源代码），同一来源存在多个有效分组时追加 ` · {group}` 区分，不暴露 API 地址。`VodWorkDetail.seasons` 使用有效集数最多的来源组作为唯一当季剧集来源，并列时按固定来源顺序、再按上游分组顺序取首个，不把多个上游的季混合补齐。

来源与集身份采用可逆且带来源信息的编码：

```text
sourceId = s-1.<Base64URL(source)>.<Base64URL(group)>.<Base64URL(upstreamId)>
episodeId = e-1.<Base64URL(source)>.<Base64URL(group)>.<Base64URL(规范化集名)>
```

`sourceId` 超过 256 字符、`episodeId` 超过 192 字符或上游 id、分组、集名为空时跳过该条，不使用数组下标。`playPageUrl` 为空；详情接口的 `url` 不写入 `workId`、`sourceId`、`episodeId` 或持久层。`VodEpisodeRef.providerId` 记录上游来源代码，`VodEpisodeRef.sourceId` 与 `episodeId` 分别使用上述编码，且与所属 `VodSourceGroup.sourceId` 一致；同一作品同一来源的同一集必须得到相同 `sourceId` 与 `episodeId`。

播放解析不调用 `action=search`：直接解码 `sourceId` 与 `episodeId` 得到 `(source, group, upstreamId)` 与规范化集名，校验 `siteKey == "lxyy"`、`providerId` 属于四个允许直连来源且与 `sourceId`、`episodeId` 中的 `source` 一致，并校验两个标识中的 `(source, group)` 一致、`workId` 可逆解码合法后，仅向该来源发起 1 次 `action=detail&source={source}&id={upstreamId}`。按 `episodeId` 中的稳定集名在该 `(source, group)` 内重新查找目标集；找不到来源或分组、该集不在返回中时返回 `NO_PLAYABLE_SOURCE`，不借用同名其他集，也不遍历其他来源。仅接受 HTTPS 且 `URI.path`（不含 query 与 fragment、忽略大小写）以 `.m3u8` 结尾的地址；`jlplayer`、官方外链和其他播放页返回 `UNSUPPORTED_SOURCE`。成功候选固定 `headers = emptyMap()`、`allowedHeaderHosts = emptySet()`、`mimeType = HLS MIME`、`urlSafety = VALIDATED_HTTPS`、`providerKey = "lxyy"`；空 `headers` 表示不携带任何站点请求头，空 `allowedHeaderHosts` 不是拒绝全部媒体请求，而是不额外限制 Host 归属，单测直接断言这两个字段与 `providerKey`。

### 7.4 请求、错误与安全

所有请求经统一固定地址控制客户端发往 `tv.lxyy.club`，GET 请求不携带 Cookie、Referer、Origin 与 Range，不执行页面脚本、不打开 WebView。请求策略不跟随重定向，禁止访问私网、环回与非法地址；请求参数由规范参数编码，不能把任意 URL 作为代理参数转发。`success`、`results`、`details`、`partial` 等字段类型不符、响应体超过 2 MiB 或 JSON 解析失败归为解析错误；超时归为超时；IO 失败归为网络错误；非 2xx、限流、验证码与风控归为上游或对应播放错误。

`need_captcha` 在所有入口统一按限流处理：在搜索与详情加载层归为 `VodLoadError.UPSTREAM`，在播放解析层归为 `StreamResolveError.HTTP_RATE_LIMITED`（记录实际 HTTP 状态码，不因状态码为 200 而改判），不以 `HTTP_FORBIDDEN` 表示验证码。播放层不依赖原始 HTTP 状态码是否为 429：枚举 `HTTP_RATE_LIMITED` 在通用错误映射中转为 429 并按候选 `providerKey` 进入提供者冷却，冷却不写线路负缓存，也不继续对同一提供者重试；`HTTP_FORBIDDEN` 只用于明确的 403 安全拒绝，按现有规则可能写入权限类负缓存并立即终止当前会话。429 与验证码均不重试、不绕过；风控响应立即停止本次后续来源请求。

搜索与详情加载的错误决策如下（`detailCode` 为详情失败或播放失败使用的固定短码）：

| 场景 | 搜索接口结果 | 详情接口结果 | `detailCode` |
|---|---|---|---|
| `page > 1` | `Success(page, emptyList(), hasMore=false, totalCount=0)`，不发请求 | 不适用 | 不适用 |
| `page < 1` 或 `wd` 为空白 | `PageError(page, PARSE)`，不发请求 | 不适用 | 不适用 |
| 任意分类页 `loadPage` | `PageError(page, PARSE)`，不发请求 | 不适用 | 不适用 |
| `workId` 解码失败 | 不适用 | `Failure(PARSE, "contract_mismatch")`，不发请求 | `contract_mismatch` |
| `partial = true` | 使用可解析作品，不重试、不提高 `hasMore` | 使用可用来源继续 | 不适用 |
| 响应体超限或非 JSON/字段类型不符 | `PageError(page, PARSE)` | `VodDetailResult.Failure(PARSE, "parse_error")` | `body_too_large` / `parse_error` |
| `success = false` 且 `need_captcha` | `PageError(page, UPSTREAM)` | `Failure(UPSTREAM, "need_captcha")` | `need_captcha` |
| `success = false` 且声明无可用地址（错误字段与错误码待上游抓包确认） | `PageError(page, UPSTREAM)` | `Failure(UPSTREAM, "no_playable_source")` | `no_playable_source` |
| 其他 `success = false` | `PageError(page, UPSTREAM)` | `Failure(UPSTREAM, "upstream_rejected")` | `upstream_rejected` |
| HTTP 429 或 403/404/410/401 等非 2xx | `PageError(page, UPSTREAM)` | `Failure(UPSTREAM, "http_<status>")` | `http_429`、`http_forbidden`、`http_404` 等 |
| 单请求超时 / IO 失败 | `PageError(page, TIMEOUT/NETWORK)` | `Failure(TIMEOUT/NETWORK, "timeout"/"network_error")` | `timeout` / `network_error` |
| 搜索复核找不到作品键或全部来源详情失败 | 不适用 | `Failure(UPSTREAM, "work_not_found")` 或按 `UPSTREAM > PARSE > TIMEOUT > NETWORK` 聚合 | 对应聚合错误码 |

播放解析的错误决策如下：

| 场景 | `StreamResolveError` | `detailCode` |
|---|---|---|
| 站点不匹配或来源不属于四个直连来源（含 `jl`、`dytt` 等排除来源） | `UNSUPPORTED_SOURCE` | `unsupported_source` / `not_direct_hls` |
| `workId`、`sourceId`、`episodeId` 解码或校验失败，或 `providerId` 与来源/分组不一致 | `PARSE_ERROR` | `contract_mismatch` |
| 来源详情中找不到目标来源或分组 | `NO_PLAYABLE_SOURCE` | `source_not_found` / `group_not_found` |
| 目标集在来源详情中不存在 | `NO_PLAYABLE_SOURCE` | `episode_not_found` |
| 来源分组只含被排除外链或非 HLS 地址 | `UNSUPPORTED_SOURCE` | `not_direct_hls` |
| 目标来源详情 `success = false` 且 `need_captcha`；详情 HTTP 429 | `HTTP_RATE_LIMITED` | `need_captcha` / `http_429` |
| 来源详情 `success = false` 且声明无可用播放地址（字段待上游抓包确认） | `NO_PLAYABLE_SOURCE` | `no_playable_source` |
| 目标来源详情其他 `success = false` | `NETWORK_ERROR` | `upstream_rejected` |
| HTTP 403 / 404 或 410 / 401 | `HTTP_FORBIDDEN` / `HTTP_NOT_FOUND` / `AUTH_UNAVAILABLE` | `http_forbidden` / `http_404` / `http_401` |
| HTTP 5xx 或其他非 2xx | `NETWORK_ERROR` | `http_5xx` / `http_error` |
| 超时 / IO 失败 | `NETWORK_ERROR` | `timeout` / `network_error` |
| 目标来源详情 JSON/字段契约非法或响应体超限 | `PARSE_ERROR` | `parse_error` / `contract_mismatch` / `body_too_large` |
| HTTPS 或路径 `.m3u8` 校验不通过 | `UNSUPPORTED_SOURCE` | `not_direct_hls` |

控制面请求的 TLS 握手超时归入超时错误（目录阶段，reason 为 `tls_handshake`），仍受总预算与取消约束并按瞬态超时策略重试；证书校验、协议或地址安全拒绝归入 `TlsOrSafetyReject`，不重试。网络诊断的站点字段优先取得请求策略中的显式 `siteKey`，缺省时回退宿主归类；归类覆盖 `xifanys`、`jisuzhuiju` 与 `lxyy` 主机。诊断只记录错误分类、状态码与来源代码，不记录 API URL、完整媒体 URL、查询串或响应正文；`lxyy` 站点 key、作品键、来源键与集键在诊断中按现有密钥脱敏规则处理。

`lxyy` 的取消信号在请求、搜索与详情加载入口、并发提交前、重试前和异常捕获处通过 `VodControlCancellation` 令牌或线程中断识别，映射为不可重试的取消状态，立即中止在途请求与并发子任务。并发子任务在父调用方令牌下创建链接子令牌并透传当前追踪上下文，父令牌取消会使子令牌同步取消；单个调用方取消或超时不互相拖累，任务退出时移除父令牌监听。取消后不发起后续请求与重试、不返回成功，也不写入搜索或详情缓存。

### 7.5 门禁与验收

实现阶段把 `lxyy` 作为独立插件注册在现有站点之后，生产门禁白名单在打开前保持关闭：关闭状态下该站不进入启用站点列表，搜索、反查与播放解析均不发请求。打开门禁时同步把 `lxyy` 加入默认站点优先级与播放故障转移顺序末尾，并补充可读来源名“洛雪线路”；不得改变现有五站的相对顺序。无分类、无分页的站点不应成为 `primaryCatalogSiteKey`，搜索入口按搜索能力纳入；`loadPage` 仍须在本地返回安全错误而不发请求。

直连白名单固定为通过无头探针的 `mj`、`360zy`、`ik`、`md` 四源；`jl` 与 `dytt` 不进入详情请求，播放解析收到其来源标识时返回 `UNSUPPORTED_SOURCE`。

单测必须使用离线 JSON fixture，覆盖多源搜索聚合、同名多季与版本分离、缺年份不误并、类型拆分、单页截断、`partial`、`need_captcha`、429、非 HLS 与官方来源过滤、四源固定顺序及 `jl`/`dytt` 排除、详情部分来源失败、`workId`/`sourceId`/`episodeId` 稳定可逆、空来源组、请求策略和日志脱敏；门禁测试同时断言五站现状在未启用时保持不变。真机验收至少覆盖搜索结果进入详情、换线与起播，并确认错误态、验证码态和弱网退出路径；未完成验收前不打开生产门禁。

### 7.6 能力声明与接线同步

`lxyy` 的 `VodSiteCapabilities` 目标值如下：

| 能力 | 目标值 | 约束 |
|---|---|---|
| `categories` | `false` | 不提供分类页；不进入目录主站选择 |
| `paging` | `false` | 搜索固定单页，`hasMore=false` |
| `search` | `true` | 单页聚合搜索；`searchSiteKeys` 纳入 |
| `detail` | `true` | 需要 `catalogLoader` 与详情缓存容量 |
| `detailSecondaryEpisodeFetch` | `false` | 详情响应已含全部来源与集，不二次拉取 |
| `multiProvider` | `true` | 同作品下多个独立上游来源组 |
| `lineSwitch` | `true` | 支持来源组间换线 |

`VodSiteProfile` 的 `normalizedHost` 为 `tv.lxyy.club`，`parserVersion` 与策略 ID 使用该插件注册的常量；`VodSitePluginAssembly` 对 `search`/`detail` 要求提供 `catalogLoader`，对 `multiProvider`/`lineSwitch` 要求提供 `siteKey` 匹配的 `sourceAdapter`，因此 lxyy 插件必须同时注册两者。插件注册顺序与生产站点注册列表在末尾追加，不改变既有五站顺序。

实现时需同步修改以下可读名与脱敏位置：`VodProtocolModels.kt` 的 `readableVodSourceDisplayName`、`VodWorkCandidateResolver.kt` 的站点默认顺序与显示名映射、`VodWatchHistoryPolicy.kt` 的 `sourceDisplayName`、`VodPlaybackCoordinator.kt` 的 `readableSourceDisplayName`、`VodStartupDiagnostics.kt` 的站点键脱敏正则，以及门禁/接线测试中的站点清单与显示名断言；`VodPlayerSubtitleFormatter.kt` 的前缀清理与推断映射也需加入“洛雪线路”，防止副标题把站点名当作线路名重复显示。`VodCatalogSnapshotStore`、`VodWatchHistoryJson`、`VodLineNegativeCache` 的现有键约束决定 `workId` 必须使用上述安全字符集与长度上限；详情与搜索适配器通过 `VodCatalogLoaderAdapters` 对齐接口，播放解析通过 `VodProtocolModels.kt` 的 `VodLineCandidate` 字段契约暴露。

代码、离线合成测试与线上只读探针已完成，生产门禁保持关闭，待真机验收通过后放行并并入第 1 至 5 节；当前不改变第 1 至 5 节的五站生产清单、门禁、排序与测试断言。

## 相关文档

- [点播数据架构]({{< relref "/docs/develop/data/vod" >}})
- [点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})
- [VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}})
- [点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})
- [点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})
