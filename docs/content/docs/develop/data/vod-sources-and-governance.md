---
title: VOD 多源治理与元数据规格
linkTitle: 多源治理
description: 定义默认三源顺序与工程门禁、元数据提供方路由、站点事实与能力位、搜索可播降级、自动校验、请求头隔离与 Fixture 契约
weight: 3
---

本页是 VOD 可用源顺序、元数据提供方路由、站点接入事实与失效源治理的唯一真源。公共分层、注册表、请求安全、播放会话与自动择优架构见 [VOD 多站架构设计]({{< relref "/docs/develop/data/vod-architecture-and-cache" >}})，内容模型、规范化实体与存储边界见 [VOD 内容模型与数据流设计]({{< relref "/docs/develop/data/vod-architecture-and-cache" >}})，跨站守卫、脱敏 Fixture 规范、双端界面验收与真机退出条件见 [VOD 多站验证与双端验收规格]({{< relref "/docs/develop/vod-verification" >}})。

## 1. 默认三源顺序与站点门禁

多源调度按“可用优先三源 + 后置观察源”组织，避免高不确定性来源拖慢首帧或污染搜索结果：

| 顺序 | `siteKey` | 定位 | 当前生产开关 | 未闭环或降级时的处理 |
|---|---|---|---|---|
| 1 | `ikanbot` | 首选可用源，覆盖目录、详情、搜索与线路解析 | 放行 | 单线失败记短期负缓存并同源换线；同源耗尽后顺延次优先级 |
| 2 | `ncat22` | 次选可用源，承接缺片、缺集或线路失效后的补位 | 放行 | 签名过期在预算内重取一次；仍失败顺延 `xingfan` |
| 3 | `xingfan` | 既有稳定兜底源，保留既有目录、搜索与播放基线 | 放行 | 作为自动回退终站；仍失败时进入错误态并保留人工重试 |
| 后置 | `pomo` | 后置观察源，受上游地区限制与匹配约束影响较大 | 关闭 | 仅在独立开关显式打开并通过离线与真机验收后参与候选池 |

`VodSiteGate` 默认关闭，是站点注册与紧急停用的工程开关。关闭后站点不进入 `VodSiteRegistry`，不创建加载器与适配器，不暴露入口、搜索卡片与直达路由；打开也不代表上游所有线路长期可用。生产放行范围为 `ikanbot`、`ncat22`、`xingfan`，`pomo` 保持关闭。开关状态以 [VOD 多站架构设计]({{< relref "/docs/develop/data/vod-architecture-and-cache" >}}) 的注册表规则为准，直播链路不读取该开关。

## 2. 元数据提供方与三级路由

> [!NOTE]
> 当前源码没有实现 TMDB、豆瓣发现层提供方及三级路由，生产播放链路只依赖放行站点的目录、搜索与解析。本节是待实现的接口与安全约束，不能当作已完成能力；实现落地时补对应类与测试后再移除本提示。

### 2.1 发现层与播控层边界

元数据提供层负责首页榜单、分类、关键词搜索、规范化元数据与海报，允许使用 TMDB、豆瓣公开只读接口或降级后的站点直搜；它不解析流媒体地址、不管理播放器会话、不向媒体分片注入请求头。底层播控层只在已放行站点中匹配作品、拉取选集、解析线路并执行故障回退，不主导全局片库编目，也不穿透元数据站的图片或鉴权头。

```mermaid
flowchart TD
    Start["进入目录或发起搜索"] --> HasToken{"存在有效 TMDB Token？"}
    HasToken -- "是" --> Tmdb["TMDB（可配置 API 与图片反代）"]
    HasToken -- "否" --> DoubanCheck{"豆瓣可用且未熔断？"}
    Tmdb -- "成功" --> Canonical["产出规范化作品与元数据"]
    Tmdb -- "网络 / 401 / 429 / 熔断" --> DoubanCheck
    DoubanCheck -- "是" --> Douban["豆瓣免密公开只读"]
    Douban -- "缓存命中或成功" --> Canonical
    Douban -- "403 / 429 / 验证码 / 熔断" --> Direct["放行站点直搜兜底"]
    DoubanCheck -- "否" --> Direct
    Direct --> SiteSearch["按三源顺序聚合搜索"]
    Canonical --> Detail["详情按需匹配站点绑定"]
    SiteSearch --> Detail
    Detail --> Playback["进入放行站点起播与回退链"]
```

默认未配置 TMDB Token 时优先豆瓣；配置有效 Token 后优先 TMDB，TMDB 单次故障或限流回退豆瓣，豆瓣不可用再回退放行站点直搜。任意元数据来源都不改变 `VodSiteGate`，也不绕过匹配拒绝条件。规范化实体、`VodSourceBinding` 与匹配评分规则在 [VOD 内容模型与数据流设计]({{< relref "/docs/develop/data/vod-architecture-and-cache" >}}) 维护，本页不重复其字段表。

### 2.2 TMDB 提供方契约

- 仅使用用户配置的 API v4 Read Access Token（`Authorization: Bearer`）或等价只读凭据，不内置公共 Key。Token 只保存在应用私有配置，不进入目录缓存、搜索历史、质量统计、诊断日志或导出内容。
- 可配置 API 反代与图片反代基址；基址必须为 HTTPS，且通过 `VodUrlSafetyPolicy` 的地址安全与重定向逐跳校验，拒绝 `userinfo`、环回、私网、链路本地以及保留地址。Bearer 头只发往已校验的 TMDB API 基址，绝不透传给图片反代、海报重定向目标、站点控制面或媒体分片；非法基址直接拒绝保存。
- 请求使用 `language=zh-CN`；中文片名或简介为空时按 `zh-SG`、`zh-TW` 回退到原名或 `original_title`，并保留原片名与别名供匹配。剧集详情按 `seasons` 展开展示，过滤或单独折叠特别篇；进入某一季时以“规范化主片名 + 第 N 季 + 该季首播年份 + 该季总集数”构造季级上下文。
- 错误与日志只保留路径模板、状态码与耗时，剥离 `Authorization`、查询串中的敏感参数以及第三方图片地址携带的凭据。

### 2.3 豆瓣免密提供方契约

- 仅使用免登录、无私人密钥的公开只读发现接口，不采集或持久化用户 Cookie。提取作品标识、中文名、原名与别名、年份、媒体类型、集数提示、评分、地区、题材与海报地址。
- 使用进程内 LRU 与私有目录分层缓存：榜单与分类为长缓存，详情为强缓存，关键词搜索为中短缓存；容量、TTL 与淘汰参数以 [版本基线与运行参数]({{< relref "/docs/reference/parameters" >}}) 为准，本页不重复数值。
- 控制面请求串行或低并发节流，同关键词搜索合并防抖；上游返回 `403`、`429`、风控页或人机验证时立即停止重试，不绕过验证，并以单调时钟触发熔断。熔断期间缓存命中仍可只读使用，新请求直接降级；冷却后只允许一次半开探测。
- 只有海报通道可对已确认的 `doubanio` 精确主机白名单附加必要只读 `Referer`；每跳 `3xx` 清空旧头并重新校验目标地址。该 Referer 与豆瓣请求头绝不进入站点控制面、TMDB、媒体分片或海报以外的请求。

### 2.4 直搜兜底与站点绑定

直搜兜底只查询 `VodSiteGate` 放行的站点，按 [第 1 节](#1-默认三源顺序与站点门禁) 的顺序聚合。搜索结果的规范化、跨站归并与自动播放池准入遵守 [第 4 节](#4-搜索聚合与可用性降级)；规范化模型、匹配器与 `VodSourceBinding` 缓存由 [VOD 内容模型与数据流设计]({{< relref "/docs/develop/data/vod-architecture-and-cache" >}}) 定义，TMDB 或豆瓣只提供发现层数据，不能直接生成可播放线路。

## 3. 站点事实、能力位与解析边界

### 3.1 能力位与事实口径

站点能力由 `VodSiteProfile.capabilities` 显式声明，包括 `categories`、`paging`、`search`、`detail`、`detailSecondaryEpisodeFetch`、`multiProvider` 与 `lineSwitch`。能力位描述当前实现的接口范围，不等于上游长期可用性：`search = true` 仍可能因 Token 提取或风控未闭环而不承诺稳定搜索；`paging = false` 的站点界面不展示下一页。

| 站点 | 主机与基础地址 | `categories` | `paging` | `search` | `detail` | 二次选集拉取 | `multiProvider` | `lineSwitch` | 当前状态 |
|---|---|---|---|---|---|---|---|---|---|
| `ikanbot` | `www2.ikanbot.com` | 支持 | 支持 | 支持 | 支持 | 支持 | 支持 | 支持 | 已接入，作为首选源 |
| `ncat22` | `www.ncat22.com` | 支持 | 不支持 | 能力位支持 | 支持 | 不支持 | 支持 | 支持 | 线路播放已接入；搜索 Token 与真机验收未闭环 |
| `pomo` | `pomo.mom` | 支持 | 支持 | 支持 | 支持 | 支持 | 支持 | 支持 | 默认关闭；仅离线接入，未放开生产 |
| `xingfan` | `www.xingfan.cc` | 支持 | 支持 | 支持 | 支持 | 不支持 | 支持 | 支持 | 既有稳定兜底源 |

以下端点、字段和失败语义是当前实现的契约边界。站点改版时先更新 Fixture 与单测，再调整解析器；不得通过执行页面脚本、反调试、绕过地区或角色限制、绕过人机验证来维持解析。

### 3.2 ikanbot

- **目录与详情**：电影热门列表 `/hot/index-movie-热门.html`，剧集热门列表 `/hot/index-tv-热门.html`，分页为 `-p-N.html`；详情与播放页定位为 `/play/{videoId}`。搜索入口为 `/search?q={关键词}`，第一页可验证，真实搜索分页、末页与排序仍需真机复核。
- **解析接口**：`GET /api/getResN?videoId={videoId}&mtype={1|2}`；`mtype` 只取播放页 `#mtype` 的值，1 表示电影，2 表示剧集。`#mtype` 缺失或非法返回 `ContractMismatch(DETAIL, "mtype")`，不默认猜测。`resData` 是嵌套 JSON 字符串，线路条目的地址分布在以 `$` 分隔的字段中，多地址以 `#` 分隔；只接受以 `.m3u8` 结尾且通过 HTTPS 与安全校验的候选。`state != 1`、外层响应非法或 `resData` 无法解析均返回对应阶段的 `ContractMismatch`。
- **选集与失败**：`#current_id` 必须与请求的 `videoId` 一致，`#article_title` 缺失视为详情契约失败。选集末尾单个 `#` 忽略，中间出现 `##`、缺 `$`、空地址、非法 URL、非 HTTPS 或非 HLS 地址时跳过该条并计入降级；全部候选被跳过时来源为 `UNAVAILABLE`。若 HLS 清单含相对 `enc.key`，按最终清单的基址解析并逐跳校验。
- **请求头与 Token**：站点 UA 只发往 `www2.ikanbot.com`；播放页的 `e_token` 只用于本站解析请求，不写日志、不进磁盘、不导出，也不透传给第三方分片或海报请求。`www2.ikanbot.com` 之外的密钥、分片 CDN 与海报通道不携带站点头。
- **Fixture 契约**：当前 `app/src/test/resources/vod/ikanbot/` 覆盖 `catalog_movie_hot.html`、`catalog_movie_page2.html`、`catalog_tv_hot.html`、`getResN_dirty_resData.json`、`getResN_multi_entry.json`、`getResN_multi_entry_reordered.json`、`getResN_source_pruned.json`、`getResN_state_error.json`、`play_detail_missing_mtype.html`、`play_detail_movie.html`、`play_detail_tv.html`、`playlist_aes128_relative.m3u8`、`search_result.html` 与 `search_result_media.html`。本页列出的未闭环项在 Fixture 中只能标明待核实，不能写成稳定承诺。

### 3.3 ncat22

- **目录与端点**：栏目页 `/channel/1.html`（电影）、`/channel/2.html`（剧集）、`/channel/3.html`（动漫）；`/channel/4.html` 返回 `403`，不绕过并排除。详情为 `/detail/{vodId}.html`，播放页为 `/play/{vodId}-{sourceId}-{episodeId}.html`，搜索为 `/search?k={关键词}&t={token}`。
- **能力与搜索边界**：当前只声明单页目录，`paging = false`，不合成原站不存在的下一页。`search` 能力位保留，但 `t` Token 的提取、轮换、失效与真机搜索验收尚未闭环，在完成实测前不将搜索视为稳定可用。
- **线路与选集**：线路来自 `a.source-item`，选集来自 `a.episode-item`；`sourceId` 与 `episodeId` 使用稳定条目标识，不使用数组下标或展示顺序。播放页只解析静态 HTML 中的 `playSource.src` 与 `application/x-mpegURL` 信息，不执行 JavaScript、不启用 WebView 逃逸。缺少 `playSource.src`、地址非 HTTPS 或非 HLS 时返回 `ContractMismatch(PLAYBACK_PAGE, "playSource.src")`。
- **签名与重定向**：播放页可能返回公网 IPv4 字面量，经 `302` 跳转到另一公网 IPv4 的 `host:port`；分片地址可以是相对路径并携带签名查询串。每跳都重新校验 HTTPS、主机安全与已解析 IP，拒绝环回、私网、链路本地、组播、保留地址以及前导零、十六进制等歧义 IPv4 表示；4 段点分十进制才可作为 IPv4 字面量。密钥标签与 `#EXT-X-DISCONTINUITY` 必须原样保留，不得静默忽略密钥或删除不连续标记。
- **失败语义**：`401`、`403` 或签名过期先在单集 `reResolveBudget` 内重新获取播放页一次；重取后仍失败按 `GeoOrRoleBlocked` 或 `HttpStatus(403, MEDIA)` 处理。`404` 直接按 `HttpStatus(404, MEDIA)` 处理，不重取；TLS 或主机名校验失败进入 `TlsOrSafetyReject`，不重试该目标。禁止通过修改反调试、控制台、地区或角色状态来恢复播放。
- **Fixture 契约**：当前 `app/src/test/resources/vod/ncat22/` 覆盖 `catalog_anime_hot.html`、`catalog_movie_hot.html`、`catalog_tv_hot.html`、`detail_multi_source.html`、`detail_reordered.html`、`play_geo_blocked.html`、`play_inline.html`、`play_malformed_source.html`、`play_missing_source.html`、`play_obfuscated.html`、`playlist_clean.m3u8`、`playlist_mixed.m3u8`、`search_missing_token.html` 与 `search_with_token.html`；`channel/4` 拒绝、302 链与播放地址安全由内联或用例构造覆盖。

### 3.4 pomo

- **站点与端点**：基础地址为 `https://pomo.mom`；剧集栏目为 `/dianshiju` 与 `/dianshiju/page/{N}`，其他已知栏目包含 `/huayurm`、`/jiating`、`/donghuadadiany`、`/lengmenjiapian`、`/paihangbang` 与 `/sort/12`。详情为 `/{gid}`，搜索为 `/?keyword={关键词}`，播放页为 `/?plugin=plyr_player&gid={gid}`。
- **数据来源与禁止调用项**：基础元数据从详情页提取标题、年份、地区、类型、别名、国家、导演、时间、语言、演员、简介、剧照与封面；聚合搜索使用 `api.php?type=auto_search&wd={关键词}`，聚合详情使用 `api.php?type=auto_detail&site={source}&id={id}`。`api.php?type=parse&url={episodeUrl}` 在实测中返回 `500`，当前不接入、不调用、不用它生成播放入口。网盘下载、分享链接和提取码只作为元数据展示或忽略，严禁包装为 `VodSourceGroup`、`VodEpisodeRef` 或播放候选。
- **两段式解析**：详情先返回首屏基础元数据，再按标题或关键词请求 `auto_search`，用命中的来源与 ID 请求 `auto_detail`。两段请求异步执行，可按作品与世代取消，同作品与关键词防抖合并；响应中的 `play_url` 分集串按 `#` 与 `$` 拆解，末尾单个 `#` 忽略，`##`、缺 `$`、空项、非法 URL、非 HTTPS 或非 HLS 地址跳过并计数，全部无效时该来源不可用。
- **匹配与来源裁决**：匹配只使用规范化片名与可信年份作为最小元数据，海报、地区与题材只作辅助，输出 `EXACT_MATCH`、`AMBIGUOUS`、`NOT_FOUND` 或 `INSUFFICIENT_METADATA`；歧义不自动选首条，不自动起播。来源裁决保持保守：`fengbao`/`暴风` 仅有直连 HLS、没有单集页时 `playPageUrl = null`，不得把 `.m3u8` 填入播放页引用；`xigua`/`西瓜` 的两段短时效跳转在未通过 Fixture 验收前不视为可播，`tiantang`/`天堂` 的 `403` 地区限制归为 `GeoOrRoleBlocked` 并使来源 `UNAVAILABLE`；`feifan`/`非凡` 未验证时保持 `UNVERIFIED`，不注册为可播放来源。`403` 地区或角色限制、`500` 解析失败、接口超时与解析契约错误按阶段返回明确错误，单个来源失败不拖累其他来源组。
- **开关与 Fixture**：`pomo` 当前不进入生产注册表，只有显式打开后才参与候选池。当前 `app/src/test/resources/vod/pomo/` 覆盖 `auto_detail_data_routes.json`、`auto_detail_feifan.json`、`auto_detail_fengbao.json`、`auto_detail_fengbao_deleted.json`、`auto_detail_fengbao_missing_episode.json`、`auto_detail_fengbao_netdisk.json`、`auto_detail_fengbao_reordered.json`、`auto_detail_mixed.json`、`auto_detail_tiantang.json`、`auto_detail_xigua.json`、`catalog_anime_hot.html`、`catalog_movie_hot.html`、`catalog_tv_hot.html`、`detail_missing_title.html`、`detail_multi_source.html`、`detail_reordered.html`、`play_geo_blocked.html`、`play_inline.html`、`play_malformed_source.html`、`play_missing_source.html`、`play_obfuscated.html`、`search_ambiguous.json`、`search_data_routes.json`、`search_fengbao.json`、`search_fengbao_tiantang.json`、`search_not_found.json`、`search_page.html`、`search_single_source.json` 与 `search_xigua.json`。

### 3.5 xingfan

- **站点与目录**：基础地址为 `https://www.xingfan.cc`；四个现有栏目为电影、电视剧、动漫与综艺，栏目根路径分别为 `/dianying/`、`/dianshiju/`、`/xijupian/`、`/dongman/`、`/zongyi/`，分页为 `/栏目/index-N.html`。HAR 当前观测中综艺栏为空，目录末页、每页条数与站点范围会随上游变化。
- **搜索**：首页请求为 `GET /search/?wd={UTF-8 百分号编码关键词}`；第二页起为 `/search/{编码关键词}-{N}.html`，不是查询串 `?page=N`。关键词中的 `/` 与 `-` 需要按路径安全方式编码；结果位于 `<main>`，使用 `a.rim-card` 提取，翻页链接来自 `.pagination-wrap li.next > a`，不根据页面文案推断总页数。
- **详情与线路**：详情标题与海报从 `#hero-section` 提取，海报优先使用 `img.mxu-ar23-cover`，无法取得时使用页面主图元数据；线路入口位于 `#playlist` 的 `data-tab-group=detail-lines`，线路名取按钮文本，`#detail_line_N` 面板中的 `a.episode-link` 为选集入口。播放页的 `zanpiancms_player` 字段提供聚合 ID 与名称，解析请求发往 `https://new.playerla.com/api/hub/resolve`；`back.playerla.com` 的 Cloudflare 挑战页不绕过、不重试成规范来源。
- **播放与隔离**：返回的线路优先使用 `lines[].url` 中通过 HTTPS 与 HLS 校验的地址；`cleanUrl` 指向 `back.playerla.com` 挑战时不选用，`skipCleaner` 仅在原始地址安全且为 HLS 时生效。清单中的广告片段与 `#EXT-X-DISCONTINUITY` 原样交给播放器，V1 不重写、不清洗、不去广告；HAR 单样本无 `#EXT-X-KEY`，一旦出现密钥标签必须保留并逐跳校验其地址。站点请求头只用于 `www.xingfan.cc` 控制面；`xingfan` 兼容的播放期媒体头仅按 `allowedHeaderHosts` 白名单发送并在跨主机重定向时清空。
- **Fixture 契约**：`app/src/test/resources/vod/xingfan/` 当前无独立资源文件，`XingfanParserTest` 使用内联脱敏 HTML 与 HLS 样本，新增文件遵守[脱敏 Fixture 规范与清单]({{< relref "/docs/develop/vod-verification#4-脱敏-fixture-规范与清单" >}})。

## 4. 搜索聚合与可用性降级

### 4.1 聚合去重与匹配

跨站搜索只并发触发 `VodSiteGate` 已放行且 `capabilities.search = true` 的站点。归并键由规范化片名、可信年份与媒体类型组成，规范化包括全半角折叠、空白收敛与标点剥离，区间与清晰度角标不进入片名。沿用 `EXACT_MATCH`、`AMBIGUOUS`、`NOT_FOUND` 与 `INSUFFICIENT_METADATA` 四态：

- 只有严格 `EXACT_MATCH` 且不存在季、集、版本或剪辑冲突的候选，才合并为同一展示卡片并进入跨站自动播放池；
- `AMBIGUOUS` 保留独立卡片，等待用户人工选择，不自动合卡、不自动选首条、不自动起播；
- `NOT_FOUND` 与 `INSUFFICIENT_METADATA` 只作为单站结果展示，不参与跨站自动归并与跨源代播；
- 同一合并卡片内按 `ikanbot` → `ncat22` → `xingfan` 保存来源顺序，不因画质宣传标签跳过严格匹配与门禁。

### 4.2 “搜得到且可播”降级

1. 进入合并卡片的来源先过静态字段、协议与安全预检；缺失必需字段、`UNAVAILABLE`、`UNVERIFIED`、已知 `GeoOrRoleBlocked` 或熔断 `OPEN` 的来源不排入首播位。
2. 同一卡片内高优先级来源在详情或解析阶段返回 `EmptyPlayableSources`、`ContractMismatch` 或全部线路命中负缓存时，按来源顺序顺延到下一站，直至 `xingfan`。
3. 单站命中但无可用线路时，详情保留基础片名、封面与简介，显示“暂无可播放线路”并禁用“立即播放”；禁止静默替换为同名不同年份或不同季的作品。
4. 某站缺集时不补造。跨源只在通过同作品、同季、同集严格匹配且未熔断的来源中查找对应集，找不到则如实显示缺集，不拼造占位剧集。

## 5. 自动校验与失效源治理

### 5.1 状态流转

```mermaid
stateDiagram-v2
    [*] --> StaticPrecheck: 用户触发起播或切集
    StaticPrecheck --> NegativeCacheFilter: 字段、协议与安全合法
    StaticPrecheck --> NextCandidate: 契约、地址或安全校验失败
    NegativeCacheFilter --> StartPlayback: 未命中负缓存
    NegativeCacheFilter --> NextCandidate: 命中短期负缓存
    StartPlayback --> Playing: 首帧就绪
    StartPlayback --> SameSourceRetry: 可恢复失败或 401/403/410
    SameSourceRetry --> StartPlayback: 签名重取或同源换线成功
    SameSourceRetry --> CrossSourceFallback: 同源重解析预算耗尽
    CrossSourceFallback --> StaticPrecheck: 切换至下一严格匹配来源
    CrossSourceFallback --> TerminalFailure: 自动池无可用候选
    NextCandidate --> SameSourceRetry: 同源仍有候选线
    NextCandidate --> CrossSourceFallback: 同源无候选线
    TerminalFailure --> [*]: 展示错误与人工选源入口
```

### 5.2 静态字段、协议与安全预检

候选线路进入播放器前必须完成无网络预检。站点声明的必需字段缺失时直接返回 `ContractMismatch`，不猜测默认值；例如 `ikanbot` 缺少 `#mtype` 不默认按电影或剧集处理，`ncat22` 缺少 `playSource.src` 不生成空线路。地址必须为 HTTPS，拒绝空串、相对地址、带 `userinfo` 的地址、明文 HTTP，以及私网、环回、链路本地、组播与保留 IP；每跳重定向重新执行相同校验。处于 `UNAVAILABLE`、`UNVERIFIED`、`GeoOrRoleBlocked` 或熔断 `OPEN` 的来源在预检阶段剔除。

### 5.3 熔断与短期负缓存

熔断与负缓存均只驻留进程内存，不持久化，也不承载签名 URL。目录站点、播放 Provider 与签名会话分别计数；无网、本地 DNS 故障、用户取消与单次瞬时超时不计入熔断，也不写入负缓存。可恢复错误在熔断打开前仍按正常重试处理；依赖人工主动重试或重新进入来源触发一次半开探测，成功关闭、失败重新打开。

短期负缓存的键为 `siteKey` 与稳定线路标识，不使用完整签名 URL。只有确定性失败才写入：重取后仍为 `403`、`404`、`410`，契约解析失败，清单格式损坏或解码不可恢复。用户手动重试、手动切回线路或站点执行 `invalidateSite(siteKey)` 时立刻清除对应条目。

### 5.4 三级起播失败回退

1. **同源重取或换线**：签名地址遇到 `401`、`403`、`410` 或 TTL 到期时，先在单集 `reResolveBudget` 内重新获取一次；重取仍失败或线路非签名失败，将当前 `siteKey + lineId` 记入短期负缓存并切换同组其他未命中负缓存的候选线。
2. **跨源换命中**：同来源候选耗尽后，只在共享作品、同季、同集且通过 `EXACT_MATCH` 的跨站命中中，按 `ikanbot` → `ncat22` 切换到下一个未尝试且未熔断的来源，重新进入静态预检。
3. **回退 `xingfan`**：优先源均不可播且严格匹配集合包含 `xingfan` 时，回退到 `xingfan` 对应集；仍失败进入终态错误，保留人工重试与人工选源入口。禁止为挽救失败而跨到同名不同作品、不同季或未通过门禁的来源。

### 5.5 世代隔离与签名 URL 不落盘

目录刷新、分类切换、搜索词变化、详情切换、选集切换、同源重取与跨源回退都会推进单调递增的 `generation`。异步解析、预检或准备回调到达时同时核对活跃世代与目标逻辑键，过期回调静默丢弃，不写入缓存、负缓存、质量统计或播放器会话。

任何签名播放地址、临时 Token、Cookie、播放期请求头、原始解析 HTML 与带凭据的聚合响应都不得写入磁盘缓存、搜索历史、L1 目录快照、质量统计或日志。跨进程与跨会话只保留无凭据的逻辑引用；签名 URL 只在当前播放会话内存中使用，单次消费后清除。

## 6. 策略注册、请求头隔离与海报边界

### 6.1 策略标识校验

每个站点的 `VodSiteProfile` 显式声明 `schemaVersion`、`parserVersion`、`pagingStrategyId`、`mediaUrlPolicyId`、`headerPolicyId` 与 `imageUrlPolicyId`。新增站点或解析能力时，先把策略标识合入 `VodSiteProfileValidator.Registry`，由 `Registry.merge` 汇总为全站不可变注册表；`VodSiteProfileValidator.requireAllAccepted` 对未注册的 `parserVersion` 或策略标识直接 fail-fast 拒绝，禁止回退到既有站点策略。

`VodHostWiring` 先用 `VodSiteGate` 过滤站点，再构建不可变 `VodSiteRegistry`。目录、搜索、详情、选集与播控都从注册表按 `siteKey` 分发，不保留单一站点写死实例。

### 6.2 按站请求头作用域

| 请求类型 | 允许的头 | 域名范围 | 重定向处理 |
|---|---|---|---|
| 目录、详情、搜索、解析接口、播放页 | 对应站点的 UA 与必要 `Referer` | 仅该策略声明的精确主机，不使用通配符或后缀放行 | 跨主机 `3xx` 立即清空旧头，按目标主机重新判定 |
| HLS 清单与分片媒体 | 不发送站点 UA、Cookie 或自定义控制头；仅既有 `xingfan` 兼容路径按 `allowedHeaderHosts` 发送非鉴权播放头 | 逐跳校验目标地址；新站默认不带媒体头 | 每跳清空旧头并重新执行 DNS、IP 与 HTTPS 校验 |
| 海报图片 | 不发送站点 UA、Cookie、Bearer 或播放期媒体头；仅海报策略允许的精确来源可带只读 `Referer` | 独立 `imageUrlPolicyId` 的精确主机与重定向校验 | 每跳重定向按目标主机重新校验，拒绝环回、私网与保留地址 |

海报加载使用独立 `VodPosterLoader` 线程池与 `imageUrlPolicyId`，不复用控制面或播放线程。海报名与图片策略不匹配、地址非法、`403`、`410` 或解码失败时清除坏条目，在会话内短冷却并显示占位图；海报失败不改变播放来源状态，也不阻塞目录与播放。

## 7. 站点观测待核实项与验收边界

以下项目只能作为“已知事实待复核”记录，不得在文案中表述为稳定保证：

| 范围 | 待核实项 | 约束 |
|---|---|---|
| `ikanbot` | 搜索分页、末页、排序与 `resData` 查询后缀 | 完成 Fixture 与真机复核前，搜索分页不作为承诺 |
| `ikanbot` | `flag` 全集、额外媒体头、`enc.key` 的最终实例基址 | 只允许通过 HTTPS 与逐跳安全校验的地址 |
| `ncat22` | 搜索 `t` Token 的获取、轮换、失效与风控表现 | Token 未闭环前不进入稳定搜索路径 |
| `ncat22` | 签名有效期与 `302` 到公网 IPv4 的长期行为 | 每次起播及重定向逐跳校验，不用静态白名单代替 |
| `pomo` | `feifan` 来源可用性、详情标题年份提取、限流与防抖边界 | 保持 `UNVERIFIED`，不注册为可播来源 |
| `pomo` | `tiantang` 地区限制持续时间、`xigua` 跳转时效与栏目全集 | 以 Fixture 与实测为准，不绕过地区或角色限制 |
| `xingfan` | 目录末页、每页条数与栏目变化，`back.playerla.com` 挑战表现 | 挑战页不绕过，不将单样本可用性外推为长期保证 |

所有站点与元数据解析器验收只使用脱敏合成 Fixture，不在测试进程发真实网络请求。Fixture 目录、脱敏自检、测试矩阵与真机退出条件统一见 [VOD 多站验证与双端验收规格]({{< relref "/docs/develop/vod-verification" >}})。
