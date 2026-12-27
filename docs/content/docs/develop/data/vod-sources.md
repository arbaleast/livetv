---
title: 点播源接入与解析
linkTitle: 点播源接入与解析
description: 后台播放提供者、反查门禁、按集候选解析与短期负缓存规则
weight: 3
aliases: ["/docs/develop/data/vod-sources-and-governance"]
params:
  doc_status: implemented
---

本页说明点播后台播放提供者的接入事实、反查门禁、按集解析与短期失败记忆。站点只负责为已知作品与剧集提供播放候选，不组成前台目录，也不对用户暴露为可切换的来源列表。作品与剧集模型见[点播数据架构]({{< relref "/docs/develop/data/vod" >}})。

> [!IMPORTANT] 安全边界
> `ikanbot`、`ncat22`、`xingfan`、`xifang` 与 `pomo` 是第三方公开站点，本仓库不对其内容授权、播放使用、分发与再传播作保证。`VodSiteGate` 是工程启用与紧急停用开关，不构成内容授权证明；当前生产装配放行 `ikanbot`、`ncat22` 与 `xingfan`，`xifang` 与 `pomo` 默认关闭。所有接入不执行页面脚本，不打开 WebView，不绕过地区限制、角色校验、挑战页或人机验证。

## 1. 播放提供者清单

后台按 `ikanbot`、`ncat22`、`xingfan` 的顺序提供候选，`xifang` 与 `pomo` 作为未放行提供者保留在测试装配中。目录与搜索页面只在后台用于按元数据反查，不构成用户可见的发现页。

| 提供者 | 当前状态 | 反查与解析要点 | 边界 |
|---|---|---|---|
| ikanbot | 生产启用 | 电影与电视剧目录页、搜索页用于反查；详情返回 `mtype`，再请求 `/api/getResN` 获取分组、选集与 HTTPS HLS 地址，按 `sourceId` 与 `episodeId` 精确定位候选 | 缺失 `mtype`、`videoId` 等关键字段即判契约不符，不猜测；只接受 HTTPS HLS 直链；外部实测尚未闭环 |
| ncat22 | 生产启用 | 电影、电视剧与动漫栏目单页，搜索页提取 `t` Token 并随请求携带；`/detail/` 解析支持 `.detail-title` 与 `og:title`/`<title>` 兜底，兼容 `a.source-item[href="#"]` + `source-item-label` 并在同作用域 `div.episode-list` 面板内按 `a.episode-item` 的 `/play/{vodId}-{sourceId}-{episodeId}.html` 提取真实 `sourceId`（按 `sourceId` 去重并跳过空面板）；播放页提取 `playSource` 取 HLS `src` | 不分页，不执行 JS；拒绝非规范 URL、非 HTTPS 媒体地址与不支持的 `#EXT-X-KEY`；仅当全部线路有效集数为空时才报契约不符 |
| xingfan | 生产启用 | 电视剧、电影、动漫、综艺四栏目索引页用于后台反查（L1 前台默认仅展示 3 分类，不含综艺 Tab）；播放页提取 `zanpiancms_player` 聚合 id，经统一控制面向 `https://new.playerla.com/api/hub/resolve` 取值并解包 `lines[]`，按 `priority` 降序取通过 HTTPS 校验的直连地址 | 只登记四个栏目，`/xijupian/` 不在范围；拒绝 `back.playerla.com` 挑战页与 `signed` 线路；不绕过挑战页，不清洗广告片段。目录、搜索、详情、播放页与解析请求统一经 `PinnedHttp1ControlClient`，测试通过 `XingfanHttpFetcher` 注入合成响应 |
| xifang | 已实现，生产关闭 | 五分类目录、搜索、详情与单页播放解析；详情按 `.module-tab-item.tab-item` 与 `.module-play-list` 页面顺序配对，播放页解析 `player_aaaa` 并只接受 HTTPS HLS 直链；线路可读文案为“稀饭线路” | 仅允许 `www.xifanys.com` 同主机 HTTPS 跳转与页面请求，不携带 Cookie；不跟随官方网页播放源，不绕过挑战页；已补齐离线测试与门禁守卫，待真机验收后放行 |
| pomo | 观察期，生产关闭 | 目录与搜索页用于反查，来源发现先走 `api.php?type=auto_search`，再走 `api.php?type=auto_detail` 获取提供者与剧集；`fengbao`、`xigua`、`tiantang`、`feifan` 按稳定别名归类；`fengbao` 直链取址失败按底层 `VodSiteError` 透传 | 不调用返回 500 的第三方 `parse` 接口；网盘链接不包装为播放候选；`xigua` 无内联媒体且要求聚合来源时返回 `UNSUPPORTED_SOURCE` 与聚合提示，不跨源取址、不触发提供者熔断；上游协议与真机实测未闭环 |

提供者的目录页与搜索页只按已知作品元数据反查，不能作为独立作品源出现在发现页。各提供者的支持声明只表示代码接口范围，不代表上游长期可用。

- **已放弃**：`kubb.tv`（2026-12-26 实测直连蜂窝出口首页返回 Cloudflare 403，需代理，已放弃）；替代接入见第 6 节 `xifang`（已实现，生产关闭）

## 2. 反查门禁与优先级

- **身份与门禁**：反查以 `VodWork` 的规范化中文名、原名或别名、年份、`mediaType` 与 `seasonNumber` 为准，并用稳定外部 ID 校验作品与季集身份。匹配必须通过 `EXACT_MATCH`；名称、年份、媒体类型、季集冲突或候选版本不确定时，不进入自动候选。
- **严格匹配**：`EXACT_MATCH` 才允许建立提供者与剧集的关系；同名同年的多个候选、特别篇与正片混排、版本不确定或元数据不足时拒绝自动匹配，不自动选首条，也不凭片名替换孤儿作品。
- **调度顺序**：第一优先组为 `ikanbot → ncat22`，两者都不可用时回退 `xingfan`；调度顺序由后台决定，界面不提供按提供者切换的入口。
- **失败隔离**：一个提供者失败只影响该提供者为作品产生的候选，其他提供者与作品的其他剧集仍可使用；提供者停用后不进入注册表，也不参与后续反查。

## 3. 按集可播候选与缺失处理

- **按集映射**：每个 `VodEpisode` 只维护实际命中该集的候选；同一作品的不同集可以来自不同提供者，界面不显示这种来源差异，只显示该集是否可播。
- **缺集不补造**：提供者缺少某一集时，不借用其他提供者的剧集填充，也不创建空集条目。分集串含末尾 `#`、中间 `##`、缺字段或非法地址时，只保留可解析条目；脏段跳过并计数，全部跳过时为无候选。
- **来源边界**：解析器保留真实 `sourceId` 与提供者分组，禁止把数组下标、展示序号或页面导航区当作稳定来源；无法确认来源身份时返回失败或待确认，不伪造候选。
- **播放页与媒体地址**：`playPageUrl` 只表示单集播放页；直链媒体地址、签名 URL 或带 Token 的查询串不写回剧集引用，只存在于当前解析结果与播放会话中。
- **来源展示**：内部 `displayName` 可用于播放页只读信息，但 `siteKey`、`providerId`、`sourceId` 不进入界面文本、历史、收藏、日志或持久化字段。

| 提供者 | `providerId` | `sourceId` | `episodeId` |
|---|---|---|---|
| ikanbot | 注册表固定键 | 上游 `getResN` 返回的稳定 `sourceId` | 上游稳定 `episodeId` |
| ncat22 | 注册表固定键 | 规范播放页 URL 中的上游 `sourceId` | 规范播放页 URL 中的上游 `episodeId` |
| xingfan | 注册表固定键 | 优先取聚合页或 hub 解析结果中的稳定线路标识；缺失时按聚合 id 与规范化线路键确定性派生 | 优先取上游稳定集标识；缺失时按聚合 id 与规范化季集键确定性派生 |
| pomo | 注册表固定键，观察期 | `auto_detail` 的提供者别名与详情 id 确定性派生 | `auto_detail` 的稳定剧集标识；缺失时按详情 id 与规范化季集键确定性派生 |

- **稳定身份生成**：`providerId` 取提供者注册表中的固定键，不随目录条目、页面位置或会话变化。`sourceId` 与 `episodeId` 优先取上游稳定字段；上游缺少稳定字段时，仅允许适配器按提供者固定键、上游作品或详情 id 与规范化季集或线路键确定性派生，禁止使用数组下标、展示序号或页面导航位置；不能确定派生输入时拒绝候选。`xingfan` 与观察期 `pomo` 的派生结果只在相同上游稳定输入下稳定。
- **会话态边界**：签名 URL、临时 Token、播放期请求头、解析结果缓存、会话重试与跳过集合、短期负缓存及质量统计只在当前会话或进程内有效，不得作为 `providerId`、`sourceId` 或 `episodeId` 的生成依据，也不持久化用于身份匹配。

## 4. 请求与安全

- **请求隔离**：目录、搜索、详情、解析与播放页请求按用途使用独立策略；站点请求头只发送到策略声明的精确域名，不进入媒体分片、密钥或海报请求。跨主机重定向时清空旧请求头并按新目标重新判定。
- **统一控制面**：`ikanbot`、`ncat22`、`xingfan` 与观察期 `pomo` 的控制请求共用 `PinnedHttp1ControlClient`，由 `DnsPinnedSocketConnector` 每次按全量校验后的地址建连；不发送 `Range`，不跟随跨主机任意重定向。站点策略可通过 `VodRequestPolicy.allowedRedirectHosts` 声明允许的 HTTPS 重定向主机，策略为空时保持既有逐跳安全校验语义；xingfan 只放行 `www.xingfan.cc`、`xingfan.cc` 与 `new.playerla.com`，拒绝挑战主机与协议降级。控制面响应按 `Content-Type` 的 `charset` 解码，在响应体上限内解压 `gzip` / `deflate`，未知或叠加编码 fail-closed；瞬态 `GET` 受总预算约束最多重试一次，`4xx`、安全拦截与契约错误不重试，诊断输出与 `LTV.NetDiag` 同源脱敏。
- **媒体头限制**：只有显式注册的兼容路径可以携带播放期媒体头，新提供者默认不发送；媒体头不含鉴权字段，不进入磁盘、快照、历史、质量统计或日志，跨会话不复用。
- **地址校验**：只接受 HTTPS；逐跳解析重定向并限制跳转链长度；拒绝私网、环回、链路本地、组播、保留地址与歧义主机；DNS 解析后校验全部地址，按已校验地址建连并保留原主机名与 SNI。
- **失败语义**：四站控制面共用同一套状态码归一规则：401 为认证不可用，403、CF 挑战页（`cf-mitigated: challenge` 或 `Just a moment` 正文）与控制面拒绝为禁止访问，404 为未找到，429 为限流，其余非 2xx（含 5xx）为网络错误；响应体超限为解析错误，套接字超时与 IO 异常为网络错误。站点适配器与目录加载器都以局部密封结果返回当次请求的响应或失败类型，实例不保存跨请求错误状态，同一实例可被并发解析复用。
- **签名与权限边界**：签名 URL 或临时 Token 只属于当前播放会话，不持久化、不跨会话复用。401、403 先按语义分类：明确为签名或临时令牌过期时，允许播放层在同一提供者内按会话预算有限次重新解析；明确无权限、角色校验或地区限制时，立即停止当前提供者访问，不重试、不跨站切换规避，也不尝试绕过。
- **禁止行为**：不执行页面脚本，不绕过挑战页、人机验证、地区限制或角色校验；不接入网盘、磁力、DRM 与私有解密流。

## 5. 短期负缓存与冷却

- **逻辑键**：负缓存不使用持久 `lineId`，统一使用去签名后的稳定逻辑键 `siteKey + providerId + sourceId + episodeId + normalizedRouteKey`，短 TTL 只保存已确认失效的事实，不保存完整签名 URL、Token 或请求头。
- **写入条件**：重取后仍返回 404、410、契约解析失败、清单损坏或不可恢复的解码失败时写入；无网络、本地 DNS 故障、用户取消与瞬时超时不写入。401、403 仅在签名或临时令牌过期重解析耗尽后写入当前候选失效；明确无权限、角色校验或地区限制写入提供者级停止，不自动重试。
- **限流冷却**：429 使当前提供者进入冷却并停止后续请求，冷却时间到期前不再尝试该提供者；调度可继续尝试其他独立提供者，全部独立提供者均不可用或处于冷却期时才进入终态。429 不写永久失败，不无限重试，也不绕过上游限流。
- **作用范围**：单集候选失效只跳过该集的该候选，不把整个提供者判为不可用；单站失效只在重复确认后进入提供者级冷却，其他集的映射保持有效；明确权限或地区限制停止当前提供者，不触发跨站规避。
- **清理**：用户主动重试、当前会话重新解析、提供者停用与版本变化时清除对应记忆；不提供后台定时轮询。

## 6. xifang

> [!NOTE] 接入状态
> 本节为 `xifanys.com` 的 `xifang` 站点接入实现，已落入代码与离线测试。`kubb.tv` 已放弃，本方案作为其替代源；生产门禁仍只放行 `ikanbot`、`ncat22` 与 `xingfan`，未放行前不创建运行时、不发起请求。真机验收通过并加入放行集合前，`xifang` 默认关闭。

### 6.1 站点范围与调度

| 项目 | 约定 |
|---|---|
| 站点键与主机 | `xifang`；`https://www.xifanys.com` |
| 分类 | `dianying` 电影、`dianshiju` 电视剧、`zongyi` 综艺、`dongman` 动漫、`duanju` 短剧；入口 `/vodtype/{typeId}.html`，`typeId` 依次为 1–5 |
| 列表分页 | `/vodshow/{typeId}--------{page}---.html`，页码从 1 开始；分类入口页无分页，目录加载走 `/vodshow` 分页路径 |
| 搜索 | `/vodsearch/{encoded}----------{page}---.html`，`encoded` 为 UTF-8 百分号编码的单个路径段，只在后台用于按元数据反查；半角 `-` 原样保留（实测与 `%2D` 等价，空格编为 `%20` 而非 `+`）；`/` 编为 `%2F` 实测 301 回首页，查询词含 `/` 时不发请求并返回 `PARSE` |
| 详情 | `/voddetail/{workId}.html`，`workId` 为纯数字 |
| 播放解析 | `GET /vodplay/{workId}-{sid}-{nid}.html`，解析页面内 `player_aaaa` |

- **能力声明**：分类、分页、搜索、详情、多提供者聚合与选线均为支持；`multiProvider = true`，与现有 `ikanbot`、`ncat22`、`xingfan`、`pomo` 的多来源语义一致；不启用 `detailSecondaryEpisodeFetch`，详情页已返回全部播放源与选集。
- **注册与顺序**：站点档案登记五个分类；内置插件位于 `xingfan` 之后、`pomo` 之前，放行后在现有启用集合中的生产顺序为 `ikanbot → ncat22 → xingfan → xifang`。生产门禁 `VodSiteGate` 当前不包含 `xifang`，未放行时不创建运行时、不发起请求；通过真机验证后加入放行集合。线路可读文案为“稀饭线路”。
- **前台边界**：五分类只用于后台反查与目录加载；发现页是否展示“短剧”Tab 由现有界面规则决定，不因接入新增分类自动改 UI。

### 6.2 请求与安全

- 目录、搜索、详情与播放页统一经 `PinnedHttp1ControlClient`，策略限定 HTTPS 与精确主机 `www.xifanys.com`，只允许同主机的 HTTPS 跳转；不发送 `Range`，不跟随跨主机重定向，不执行页面脚本。
- 只向 `www.xifanys.com` 的目录、搜索、详情与播放页请求附加固定站点请求头：桌面 Chrome User-Agent、`Accept: text/html,application/xhtml+xml` 与 `Accept-Language: zh-CN,zh;q=0.9`；不发送 Cookie、登录态或鉴权字段。`data-original` 海报与媒体地址不继承站点请求头。
- 控制面按 UTF-8 解码，沿用统一压缩与响应体上限；挑战页（`cf-mitigated: challenge` 或 `Just a moment` 正文）按禁止访问失败，不重试、不绕过。
- 状态码、超时、超限、控制拒绝与 IO 异常沿用第 4 节统一归一；目录、搜索与详情加载沿用现有站点的局部映射：非 2xx、挑战页、响应超限与控制拒绝返回 `UPSTREAM`，套接字超时返回 `TIMEOUT`，IO 异常返回 `NETWORK`，其余解析或契约异常返回 `PARSE`。
- 控制请求日志只记录阶段、状态码分类与错误类型，不记录完整 URL、查询串、响应正文、`player_aaaa` 内容或媒体地址。
- 搜索连续请求不依赖 Cookie 与频率冷却：实测 5 秒内 3 次不同关键词请求均返回 200；服务端下发的 `Set-Cookie` 不携带。

### 6.3 目录与搜索

- 分类页主体卡片为 `a.module-poster-item.module-item[href]`，搜索页卡片为 `.module-card-items .module-card-item.module-item`。只接受指向 `/voddetail/{纯数字}.html` 的链接，主机与路径不符的卡片跳过。

| 字段 | 来源与规则 |
|---|---|
| 详情链接 | 分类页取卡片自身 `href`；搜索页取 `a.module-card-item-poster[href]`，缺失时取 `.module-card-item-title a[href]`；统一补全为 `https://www.xifanys.com/voddetail/{workId}.html` |
| 标题 | 分类页取卡片 `title` 属性，缺失时取 `.module-poster-item-title` 文本；搜索页取 `.module-card-item-title` 文本；解码实体、压缩空白，为空则跳过卡片 |
| 海报 | 取 `.module-item-pic img` 的 `data-original`；该属性非空时作为唯一来源，若为 `http://`、占位（`load.gif`、`errorpic.png` 与 `logo1.png`）或未通过地址校验则直接置空，不回退读取 `src` 或后续图片；属性缺失时才读取 `src`。相对路径按 `https://www.xifanys.com` 基址补全，补全后只保留绝对 HTTPS 地址，否则置空 |
| 角标 | `.module-item-note` 文本，缺失时为空字符串 |
| 评分 | 分类页从 `.module-item-douban` 的 `豆瓣:x.x分` 提取数值；搜索页没有该字段时为 `null` |
| 年份、地区、类型 | 搜索卡读取首个 `.module-info-item-content`，按 `/` 分段；第一段为四位年份时写 `year`，第二段写 `area`，末段按逗号拆分写 `genres`；无有效年份时 `year = null`。分类页卡片没有这些元数据，年份为空、地区与类型为空集合 |
| 分类 | 分类页使用当前 `categoryId`；搜索页由 `.module-card-item-class` 映射“电影、剧集、动漫、综艺、短剧”，未知标签留空字符串 |

- `subtitle` 与 `titleLogoUrl` 留空，`tmdbRating` 为空，`doubanRating` 按可用字段写入；重复 `workId` 保留首次出现的卡片，作品顺序保持页面顺序。
- `hasMore` 取分页区中可解析的最大页码，只有最大页码大于当前页时为 `true`；尾页的 `page-next` 可能指向自身，不能仅凭链接存在判断。搜索不解析总数，`totalCount = null`。
- `page < 1`、未知分类或缺少有效查询词时不发请求并返回 `PARSE`；页面正常但无有效卡片时返回空列表与 `hasMore = false`。

### 6.4 详情与剧集映射

- **作品信息**：标题取 `.module-info-heading h1`，为空时判契约失败；海报只在 `.module-info-poster img` 内取 `data-original`，该属性非空时作为唯一来源，若为 `http://`、`load.gif` / `errorpic.png` / `logo1.png` 占位或未通过地址校验则直接置空，不回退读取 `src` 或后续图片；属性缺失时才读取 `src`。相对路径按 `https://www.xifanys.com` 补全，只保留绝对 HTTPS 地址，否则置空；不回退到页面其他区域的图片；简介取 `.module-info-introduction-content` 的纯文本。年份、地区与类型依次取 `.module-info-tag-link a`：四位年份写 `year`，首个非年份标签写 `area`，其余标签按逗号拆分写 `genres`；`metaTags` 由这些非空字段生成。`titleLogoUrl` 留空，`tmdbRating` 为空，`verifiedAliases` 为空。
- **来源组**：播放源 tab 为 `.module-tab-item.tab-item`，排除排序等控制项，展示名取 `data-dropdown-value` 或 `span` 文本，`small` 数量不参与身份。播放列表为 `.module-play-list`，所有容器即使 `id` 相同也只能按页面顺序与对应 tab 配对；tab 与列表数量不一致时所有来源组展示名留空，仍按列表顺序生成组，不按 `id` 或标签推断配对。
- 每个列表中的 `a.module-play-list-link[href]` 必须匹配 `/vodplay/{workId}-{sid}-{nid}.html`，`sid`、`nid` 为纯数字且 `workId` 与详情一致。来源身份取链接中的 `sid`，不取列表下标或 tab 序号；展示名只取同序 tab 文本。重复 `sid` 只保留首个列表，同一 `(sid, nid)` 只保留首个条目。

| 字段 | 约定 |
|---|---|
| `providerId` | 固定 `xifang` |
| `sourceId` | `sid-{sid}` |
| `episodeId` | `nid-{nid}` |
| `playPageUrl` | `https://www.xifanys.com/vodplay/{workId}-{sid}-{nid}.html` |

- 剧集标题取链接文本并解码压缩空白，为空则跳过；不按“第 N 集”正则重排、补号或过滤非集号标签，页面顺序原样保留。2026-12-27 PKG110 真机探针的 4 个详情样本（电影、电视剧、综艺、动漫，共 20 个来源列表）与此前抓包 7206 的 7 个来源列表的 `nid` 均按升序排列；加载器不自动升降序，直接保留页面顺序。没有有效条目的来源组跳过；全部组都为空时详情仍可成功，来源状态为 `Failed(EmptyPlayableSources)`。
- 电影与剧集使用同一套来源组结构，每个 tab 是一组，电影通常每组一条，不另外构造版本组。季集列表取首个有效来源组的完整条目，季号固定为 1，季标题为“第 1 季”，`airYear` 使用详情年份；多组来源保持不变。
- 详情加载器由 `workId` 重新生成规范的 `/voddetail/{workId}.html`，不采用调用方传入的详情地址或页面内跳转目标；详情页返回 200 但命中“错误提示”与“你要找的影片居然不在这个页面了”等缺失提示时返回 `Failure(UPSTREAM, detailCode = "not_found")`，不重试；其他缺少标题或关键结构的情况返回 `PARSE`。

### 6.5 播放解析与错误语义

- 适配器只校验 `siteKey`、`providerId` 为 `xifang`，`workId` 为纯数字，`sourceId` 满足 `sid-\d+`，`episodeId` 满足 `nid-\d+`；`playPageUrl` 为 `null`、空或仅空白时放行并按数字字段重建规范地址，非空白时必须等于规范地址。站点或提供者不符返回 `UNSUPPORTED_SOURCE`，引用格式或地址不一致返回 `PARSE_ERROR`，均不发起请求。
- 解析只发一次 `GET /vodplay/{workId}-{sid}-{nid}.html`，不调用目录加载器、不读取详情或 `playList` 缓存、不预取播放页之外的资源，也不跟随页面里的官方站外播放链接。网络目标由数字字段重建，不使用引用中的任意主机。
- 从页面提取 `var player_aaaa = {...};` 并解析为 JSON。`id`、`sid`、`nid`、`encrypt`、`url` 必须存在；`id`、`sid`、`nid` 与 `encrypt` 接受非负 JSON 整数或纯数字字符串，拒绝浮点数、布尔及非数字类型，`url` 必须为字符串。`id` 归一后的数字值与 `workId` 一致，`sid` 与 `nid` 与引用一致，`encrypt` 归一后必须为 0。任一字段缺失或身份不一致返回 `PARSE_ERROR`；`encrypt` 非 0 返回 `UNSUPPORTED_SOURCE`。
- `url` 为空或仅空白返回 `UNSUPPORTED_SOURCE`；只接受 HTTPS、URL path（忽略 query，大小写不敏感）以 `.m3u8` 结尾且通过 `VodUrlSafetyPolicy` 校验的地址。站外 HTML 播放页、HTTP 地址、非 HLS 地址与不安全地址逐条按不支持的来源处理，不探测、不下载媒体。
- HTTP 200 且命中站内明确缺失提示时，按 `/vodplay/` 软 404 处理，映射 `HTTP_NOT_FOUND` 与 `detailCode = "play_not_found"`，不重试；HTTP 200 但未命中缺失提示且页面缺少 `player_aaaa` 时返回 `PARSE_ERROR`。页面存在 `player_aaaa` 但 `url` 为空或仅空白，或为官方 HTML 地址时，不视为软 404，按 `UNSUPPORTED_SOURCE` 返回。同主机 301/302 跳转到站点根路径 `/` 时同样映射 `HTTP_NOT_FOUND` 与 `detailCode = "play_not_found"`；未回到根路径但最终页面缺少 `player_aaaa` 时返回 `PARSE_ERROR`。普通直接返回首页正文且未发生重定向时不按缺失处理。
- 成功时产生唯一候选：`priority = 0`，`headers` 为空，`allowedHeaderHosts` 为空，`mimeType` 为 HLS，`urlSafety = VALIDATED_HTTPS`，`providerKey` 固定为 `xifang`；`expiresAtMs` 为 `null`，由调用方按统一短期 TTL 管理。`from`、页面标题与展示标签不进入候选身份、优先级或请求头。
- 错误映射沿用统一规则：401 → `AUTH_UNAVAILABLE`，403 或挑战页 → `HTTP_FORBIDDEN`，404 → `HTTP_NOT_FOUND`，429 → `HTTP_RATE_LIMITED`，5xx、超时与 IO 异常 → `NETWORK_ERROR`，超限、非法 HTML 或 JSON 与契约不符 → `PARSE_ERROR`，加密、空地址、非 HTTPS/HLS、官方 HTML 播放页与不安全地址 → `UNSUPPORTED_SOURCE`。官方源返回 `UNSUPPORTED_SOURCE` 只影响当前候选，不触发提供者循环熔断或跨源取址。适配器与加载器均无跨请求可变状态，可被并发调用。
- 失败信息只带归因码与状态码，不包含完整播放页 URL、查询串、`player_aaaa`、媒体地址或 Cookie。

### 6.6 测试与放行

- JVM 单测使用 `.invalid` 占位域名的脱敏合成夹具，不写入真实站点 Cookie、带签名或追踪参数的媒体 URL。覆盖：分类页尾页自指与第 88 页 `hasMore`、搜索第 2 页自指、未知分类与空白查询、查询词 `-` 与 `%2D` 等价、空格 `%20`、含 `/` 不发请求、卡片字段与搜索分类映射、相对路径海报补全与 `data-original` 被拒绝时不回退 `src` 或后续图片、`load.gif` / `errorpic.png` / `logo1.png` 占位忽略、详情海报只作用于 `.module-info-poster`、详情 tab 与 `panel1` 顺序配对（已探样本 4/5/6/5 组，及 7 个重复 `panel1` 同 `id` 列表）、tab 与列表数量不一致时全组展示名留空、重复 `sid`/`nid`、空标签与来源组、电影单条组、缺失详情页、详情规范地址重建、`player_aaaa` 整数与数字字符串类型及浮点拒绝、身份校验、`encrypt` 非 0、空地址、HTTP/HLS 非 m3u8 页面、m3u8 查询串与大小写、缺失提示软 404、缺少 `player_aaaa` 的 `PARSE_ERROR`、301 回根路径映射 `HTTP_NOT_FOUND`、同主机非根重定向缺 `player_aaaa` 仍返回 `PARSE_ERROR`、未重定向的首页正文不误判、空白 `playPageUrl`、官方源不触发熔断、非法 JSON、状态码与超时映射、挑战页、响应超限、日志脱敏、以及解析时只发一次播放页请求且不触发详情或列表请求。
- 站点接入点为站点档案、注册表校验、内置插件装配、`catalogLoader(siteKey)` 分发、目录加载器与播放适配器；`xifang` 的线路展示名需同步覆盖领域可读名、播放协调器、历史策略、候选解析与字幕前缀清洗，避免回显为“其他来源”。自动候选按插件顺序参与，类别仍由统一匹配规则决定。
- 门禁守卫测试确认 `productionSiteGate` 仍未包含 `xifang`，并确认现有 `ikanbot → ncat22 → xingfan` 顺序不变；加入生产集合时同步更新放行测试与站点清单。
- 真机验收至少覆盖短剧分类入口、电影与剧集、多播放源详情、HTTPS HLS 源起播、官方网页源被拒绝后的错误提示、同集选线与 CDN 跳转不带站点头、返回重进与历史续播；通过后把 `xifang` 加入生产放行集合，并把线路文案与站点清单同步到最终状态。

## 相关文档

- [点播数据架构]({{< relref "/docs/develop/data/vod" >}})
- [点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})
- [点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})
- [点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})
