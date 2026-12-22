---
title: pomo 站点接入规格
linkTitle: pomo 站点
description: 冻结 pomo 站点的能力声明、端点外置配置、聚合匹配拒绝优先、来源分级、请求策略、脱敏 Fixture 与站点单测规格
weight: 41
---

本页冻结 `pomo` 站点的接入规格。公共分层、实体契约、请求策略与跨站启用边界以[VOD 多站架构设计]({{< relref "/docs/design/vod-multi-site-architecture" >}})为准，协议与内容模型以[VOD P1 接入协议]({{< relref "/docs/design/vod-p1-protocol" >}})和[VOD P2 内容模型与数据流设计]({{< relref "/docs/design/vod-p2-model-and-dataflow" >}})为准。本页只写站点事实、站点配置、适配契约与 Fixture/单测规格，不重复公共架构定义。

> [!NOTE]
> 本页实测链路摘要来自前期受控探针摘要，原件未入仓，落地前需以脱敏 Fixture 复核。示例地址使用 `media.example.invalid` 占位或标注 `<REDACTED>`，不包含真实签名地址与真实媒体地址。

## 1. 站点概览、能力声明与启用开关

| 项 | 值 |
|---|---|
| `siteKey` | `pomo` |
| 站点主机 | `pomo.mom` |
| 数据来源 | 站点 HTML 列表、详情与播放页，加聚合搜索与详情 API |
| 播放载体 | HTTPS HLS（上游聚合来源；含直链播放列表与两段式播放页） |

能力声明如下，字段语义遵循公共架构的 `VodSiteCapabilities`：

```text
VodSiteCapabilities:
  categories = true
  paging = true
  search = true           # SEARCH_CONTRACT_VERIFIED = true
  detail = true
  detailSecondaryEpisodeFetch = true
  multiProvider = true
  lineSwitch = true
```

`detailSecondaryEpisodeFetch = true` 表示详情页只提供基础元数据，来源分组与选集需要二次聚合请求；`multiProvider` 与 `lineSwitch` 表示同一作品可聚合多个上游来源并按来源切换。`paging = true` 表示列表存在分页。`SEARCH_CONTRACT_VERIFIED = true` 且 `search = true` 表示 `/?keyword={kw}` 的卡片与字段已通过脱敏 Fixture 与本地回环验证，真实站点的排序与稳定性仍需真机实测。

`pomo` 是第三方公开站点，本仓库不对其内容授权、播放使用、分发与再传播作保证。`VodSiteGate` 在当前生产装配中放行本站，同时作为上游改版、协议未实测或故障时的紧急停用开关（Kill Switch）：关闭时站点不进入注册表，不创建加载器与适配器，界面不显示入口，离线验证只使用脱敏 Fixture；真实外部协议与长期稳定性仍需逐站实测确认。

## 2. 端点外置配置与前期探针摘要

端点、栏目路径、播放页模板、聚合接口路径与请求头精确域名白名单由站点注册项的配置对象持有；解析器与加载器只消费配置，不写死域名。

| 配置项 | 站点事实 |
|---|---|
| `baseUrl` | `https://pomo.mom` |
| 精确域名白名单 | `pomo.mom` |
| 列表栏目 | `/dianshiju` |
| 分页 | 第 1 页 `/dianshiju`，后续页 `/dianshiju/page/{N}`；适配器内部编码为 `pageCursor: String?` |
| 详情 | `/{gid}` |
| 搜索 | `/?keyword={kw}` |
| 播放页入口 | `/?plugin=plyr_player&gid={gid}` |
| 聚合搜索接口 | `api.php?type=auto_search&wd={keyword}` |
| 聚合详情接口 | `api.php?type=auto_detail&site={source}&id={id}` |
| 解析接口 | `api.php?type=parse&url={episodeUrl}`，实测 HTTP 500，不接入 |

表中 `api.php` 的相对路径由 `baseUrl` 拼接；精确域名表中的域名只用于站点请求头，不用于媒体与海报请求头。

### 2.1 列表、分类与搜索

前期探针观察到的站点分类路径包括 `/dianshiju`、`/huayurm`、`/jiating`、`/donghuadadiany`、`/lengmenjiapian`、`/paihangbang` 与 `/sort/12`。栏目表由配置表持有，未纳入栏目表的路径不进入界面导航；栏目页的卡片解析只提取标题、封面、详情链接与稳定的 `gid`。

- 列表第一页为 `/dianshiju`，后续页为 `/dianshiju/page/{N}`；适配器把页码编码为不透明 `pageCursor: String?`，控制器与归约器不感知整数页码。
- 搜索页为 `/?keyword={kw}`；`PomoSiteProfile.SEARCH_CONTRACT_VERIFIED` 为 `true`，卡片字段与分页边界由脱敏 Fixture 与本地回环验证覆盖，真实站点排序与稳定性待真机实测确认。
- 列表卡片缺少详情链接、标题或 `gid` 时按卡片级跳过并计入降级计数，不生成缺少 `detailPageUrl` 的条目。

### 2.2 详情页基础元数据与网盘链接边界

`/{gid}` 详情页提取以下基础元数据：

| 字段 | 页面来源 | 约定 |
|---|---|---|
| 标题 | 标题节点（前期探针见 `h2.x-dbjs-title`） | 缺失报 `ContractMismatch(DETAIL, "title")` |
| 年份、地区、类型 | `.x-dbjs-meta` 中的对应行 | 作为可选结构化元数据，供聚合匹配辅助消歧 |
| 别名、国家、导演、时间、语言、演员阵容 | `.x-dbjs-meta` 与详情区块 | 展示用元数据；缺失不构造默认值 |
| 剧情简介 | 简介区块 | 页面结构与选择器以脱敏 Fixture 复核 |
| 剧照与封面 | 详情页图片字段 | 只用于图片策略加载，不进入播放链路 |

详情页还包含指向网盘的下载或分享链接。该区块超出 A0 播放契约：只能作为页面展示信息保留或直接忽略，严禁包装为 `VodSourceGroup`、`VodEpisode`、`VodEpisodeRef` 或任何可播来源，也不得触发自动跳转。详情页必须只提供基础元数据，不得把页面中的网盘链接误判为来源分组。

### 2.3 两段式播放流程与聚合接口

详情页的播放入口由页面脚本改写跳转目标；本方案不执行页面 JavaScript，也不打开 WebView。适配器依据外置端点配置构造播放页 URL `/?plugin=plyr_player&gid={gid}`，只解析播放页静态内联信息与聚合 API 的响应。

播放页的内联配置可能标记 `hasDbContent = false`，此时来源与剧集不在播放页内，而来自聚合搜索与聚合详情。因此 `pomo` 的详情流程拆为两段：

1. 基础元数据首屏：只请求并解析 `/{gid}`，先渲染标题、封面与简介。
2. 聚合来源加载：按作品标题或关键词请求 `auto_search`，再按命中的来源请求 `auto_detail`；来源状态独立于基础元数据，失败不覆盖首屏。

第二段必须异步、可取消、按作品与世代去重并带防抖。连续点进多部作品时，前一部作品的未完成聚合请求必须取消或按世代丢弃；同一作品同一世代的重复请求合并，避免聚合来源造成请求风暴。防抖窗口与并发上限由站点配置或参数表固定，复核时以脱敏 Fixture 断言。

聚合接口的约定如下：

- `GET api.php?type=auto_search&wd={keyword}`：返回多个上游来源的候选条目，按来源分组。条目可含稳定 `id`、名称、备注、年份、地区、封面与 `play_url` 剧集串。
- `GET api.php?type=auto_detail&site={source}&id={id}`：返回该来源的线路与分集；这是 `detailSecondaryEpisodeFetch = true` 对应的二次取集请求。
- `GET api.php?type=parse&url={episodeUrl}`：前期探针实测响应 `code` 为 500、`msg` 为解析返回格式错误。该接口不得作为依赖，不包装为可恢复能力，也不在运行时调用；只能作为失败样本保留在 Fixture 中。

`play_url` 的剧集串使用 `#` 与 `$` 分隔。解析必须遵守公共架构 8.1 的边界安全规则：末尾单个分隔符忽略；中间空段、缺 `$` 或非法 URL 跳过并计入降级计数；禁止对整段盲目 `split('$')` 后取下标 0/1；名称或 URL 可能含分隔符时按站点契约处理。`auto_detail` 中某个来源失败时，该来源组标记 `UNAVAILABLE`，其他来源继续返回。

## 3. 聚合匹配与拒绝优先规则

`pomo` 的播放来源依赖聚合搜索反查作品，必须显式执行拒绝优先规则，不得从候选列表直接取首条。

自动匹配的最小元数据为“规范化片名 + 年份”，任一缺失判 `INSUFFICIENT_METADATA`；`area` 与 `genres` 只在存在时参与辅助消歧，不参与最小元数据门槛；海报只作为人工核对信息，不参与自动匹配。候选对象与四态映射如下：

| 结果 | 条件 | 界面与播控 |
|---|---|---|
| `EXACT_MATCH` | 规范化片名与年份唯一命中 | 唯一允许自动进入播放页的结果；仍受来源可用性约束 |
| `AMBIGUOUS` | 存在多个满足最小元数据的候选 | 展示候选并等待人工选择；不自动选首条、不自动起播；`VodDetailUiState` 为 `Ambiguous(candidates)` |
| `NOT_FOUND` | 没有可信匹配 | 不自动起播；显示无匹配提示；不按片名跳其他站点 |
| `INSUFFICIENT_METADATA` | 片名或年份缺失 | 不自动匹配、不自动起播；等待人工选择或人工搜索 |

`Ambiguous(candidates)` 的候选对象仅包含展示与消歧元数据（如片名、年份、地区、类型、海报），不得携带 `VodEpisodeRef` 或任何播放地址。匹配结果缓存键必须包含 `siteKey`、`workId` 与策略版本戳，策略版本变化即失效。不得把 `auto_search` 的首条结果当作默认来源，也不得在匹配失败时回退到其他站点按片名静默匹配。

## 4. Provider 逐项裁决与 `VodEpisodeRef.playPageUrl` 约束

| `providerId` | 前期来源名 | 探针摘要 | 裁决与状态 |
|---|---|---|---|
| `fengbao` | 暴风 | 观察到直接 HLS 载体；无单集播放页 | 第一批脱敏 Fixture 验证目标；`VodEpisodeRef.playPageUrl` 必须为 `null`，严禁填 `.m3u8` |
| `xigua` | 西瓜 | 观察到两段式播放页与短时效跳转地址 | 第二批 Fixture 验证目标；通过前按 `UNVERIFIED` 处理；`playPageUrl` 仅允许非签名页面引用 |
| `tiantang` | 天堂 | 观察到 HTTP 403 地区拒绝 | 标记 `UNAVAILABLE`，并记录 Provider 级冷却；不实现任何绕过逻辑 |
| `feifan` | 非凡 | 未充分验证 | 标记 `UNVERIFIED`，不注册为可播放 Provider |

- 没有单集播放页的 `fengbao` 通过 `resolvePlayback(ref)` 重取详情或解析接口获得播放地址，`VodEpisodeRef.playPageUrl` 为 `null`；严禁把播放列表地址写进逻辑引用。
- `xigua` 是两段式播放页，遵循公共架构 6.5 的短 TTL 与单会话生命周期；`playPageUrl` 只能保存非签名的播放页引用，禁止填解析后的直链或带签名参数地址。
- 同一 `providerId` 下出现多条候选时，以稳定条目字段生成唯一 `sourceId`；不得按数组下标或展示序号区分，也不得把同来源条目合并为一个分组。
- 站点返回地区或角色拒绝时按 `GeoOrRoleBlocked` 归类；`tiantang` 的 Provider 级冷却与站点级失败计数独立，不因单个聚合来源失败熔断整个站点。
- `feifan` 即使出现在候选列表中，也不得标记为 `AVAILABLE`、不得进入“立即播放”的可用判定，展示时按未验证来源处理。

## 5. 请求策略、失败语义矩阵与脱敏 Fixture/单测

### 5.1 分类型请求策略

| 类型 | 站点请求头 | 域名范围 | 处理与校验 |
|---|---|---|---|
| Catalog 与 Search | 按配置携带站点请求头；前期探针未发现必须 Cookie | 仅 `pomo.mom` | GET；分类列表、分页与关键字搜索；缺必需字段报 `ContractMismatch` |
| Detail | 按配置携带站点请求头 | 仅 `pomo.mom` | GET；只解析基础元数据；网盘链接不进入播放契约 |
| Playback Page | 按配置携带站点请求头 | 仅 `pomo.mom` | GET；读取静态内联信息，不执行页面脚本 |
| Resolve API | 按配置携带站点请求头；不使用登录态或持久化 Cookie | 仅 `pomo.mom` | GET；校验 `auto_search`/`auto_detail` 响应结构；一次调用不扩大为多页无限扫描 |
| Media | 严禁携带站点请求头（含 UA、Referer） | 不绑定 CDN Host 固定白名单，逐跳校验 | 强制 HTTPS、DNS 建连绑定、拒绝私网/环回/链路本地/组播/保留地址；禁止 HTTP 降级 |
| Poster | 不继承站点请求头或播放期媒体头 | 按独立图片策略逐跳校验 | 失败降级占位图；不得因海报失败阻断播放列表解析 |

若站点后续要求登录态或 Cookie，应按不支持处理并报告能力缺口；不得引入持久化 Cookie 或把 Cookie 写入配置文件、缓存、日志或 Fixture。

### 5.2 失败语义矩阵

| 场景 | 分类/枚举 | 处理与状态 |
|---|---|---|
| HTTP 403（目录、详情或搜索） | `HttpStatus(403, stage)`；响应明确地区或角色限制时为 `GeoOrRoleBlocked` | 按阶段上报；不绕过；涉及来源时标记对应来源 `UNAVAILABLE` |
| 聚合搜索 HTTP 500 | `HttpStatus(500, RESOLVE)` | 按 `Retryable` 展示重试；不得误判为 `NOT_FOUND` |
| 聚合详情 HTTP 500 或单来源异常 | `HttpStatus(500, RESOLVE)` 或来源级错误 | 该来源组 `UNAVAILABLE`，其他来源继续；全部失败为 `EmptyPlayableSources` |
| `api.php?type=parse` 返回 500 | 不纳入运行时路径 | 解析接口不作为依赖，不包装为可恢复能力；只保留失败样本断言 |
| 请求超时 | `Timeout(stage)` | 重试入口；单次超时波动不计入熔断 |
| 聚合匹配歧义 | `AmbiguousMatch(candidateCount)` | `ManualSelect`；展示候选，不自动起播，不自动选首条 |
| 无匹配或最小元数据不足 | `NoTrustedMatch` 或 `INSUFFICIENT_METADATA` | 不自动起播；等待人工选择；不跨站按片名兜底 |
| 缺集或脏剧集分隔 | 按实际可解析集返回，脏段计数 | 禁止补造剧集；部分跳过标记 `DEGRADED`，全部跳过标记 `UNAVAILABLE` |
| 详情基础元数据缺失必需字段 | `ContractMismatch(DETAIL, missingField)` | 不覆盖其他作品数据，不静默补默认值 |
| 详情来源加载失败但基础元数据成功 | `VodDetailUiState` 来源失败态 | 首屏基础元数据保留；`Loaded` 未成立时“立即播放”禁用 |
| 来源地区限制 | `GeoOrRoleBlocked` | 来源不可用并冷却；不伪造地区或角色信息重试 |

### 5.3 脱敏 Fixture 与站点单测

| Fixture 名称 | 覆盖内容 |
|---|---|
| `catalog_dianshiju_page1.html` | `/dianshiju` 列表卡片、标题、封面、详情链接与 `gid` |
| `catalog_dianshiju_page2.html` | `/dianshiju/page/2` 分页与 `pageCursor` 编码 |
| `search_keyword.html` | `/?keyword=` 的结果字段与分页结构（复核前不启用 UI） |
| `detail_base.html` | 详情页基础元数据区块、剧照与网盘链接区块 |
| `detail_missing_meta.html` | 缺少标题或年份的契约错误路径 |
| `playback_page_hasdbcontent_false.html` | `hasDbContent = false` 的播放页内联状态 |
| `auto_search_multi.json` | 多上游来源、同名候选、重复来源名与年份字段 |
| `auto_search_ambiguous.json` | 同名同年多候选的 `AMBIGUOUS` 路径 |
| `auto_search_not_found.json` | 无可信匹配的 `NOT_FOUND` 路径 |
| `auto_search_missing_year.json` | 年份缺失的 `INSUFFICIENT_METADATA` 路径 |
| `auto_search_error500.json` | 聚合搜索 HTTP 500 的错误路径 |
| `auto_detail_source_ok.json` | 单来源 `routes`/`episodes` 正常响应 |
| `auto_detail_source_partial.json` | 部分来源失败、部分来源可用 |
| `parse_error500.json` | 解析接口 500 失败样本，仅用于断言不被调用 |
| `dirty_episode_list.json` | 末尾 `#`、中间 `##`、缺 `$`、非法 URL 与分隔符边界 |

| 用例 | 验收点 |
|---|---|
| 分页与 `pageCursor` | `/dianshiju` 与 `/dianshiju/page/N` 互转；控制器与归约器不假设整数页码 |
| 列表卡片字段 | 标题、海报、详情链接与 `gid` 正确；缺必需字段跳过并计数 |
| 详情基础元数据 | 解析标题、年份、地区、类型、简介与剧照；缺失必需字段报 `ContractMismatch` |
| 网盘链接边界 | 页面网盘链接不生成 `VodSourceGroup`、`VodEpisodeRef` 或播放候选 |
| 两段式来源加载 | 基础首屏先完成；聚合请求异步、可取消、防抖、按作品与世代合并 |
| 连续切作品取消 | 连续进入作品 A、B 时 A 的迟到响应丢弃，不污染 B 的状态 |
| 聚合匹配四态 | `EXACT_MATCH`、`AMBIGUOUS`、`NOT_FOUND`、`INSUFFICIENT_METADATA` 逐态断言 |
| 歧义拒绝自动起播 | `AMBIGUOUS` 的候选不含 `VodEpisodeRef` 与播放地址；“立即播放”禁用 |
| 匹配缓存键 | 包含 `siteKey`、`workId` 与策略版本戳；版本变化后失效 |
| Provider 裁决 | `fengbao` 的 `playPageUrl = null`；`xigua` 仅非签名页面引用与短 TTL；`tiantang` 为 `UNAVAILABLE` 且冷却；`feifan` 为 `UNVERIFIED` 且不可播放 |
| 请求头隔离 | 站点请求头不出现在媒体、分片、密钥与海报请求；跨主机重定向清空 |
| 失败语义 | 403、500、超时、无匹配、歧义、缺集、部分来源失败逐项映射到错误枚举与界面状态 |
| 解析接口不被依赖 | `api.php?type=parse` 在任何播放路径中均不被调用，500 样本不触发降级重试 |
| 缺集不补造 | 来源集数不一致时按实际返回展示；脏段跳过并计数；不回填其他来源剧集 |
| 地区拒绝对话 | `GeoOrRoleBlocked` 不重试、不绕过，只标记来源不可用并冷却 |

### 5.4 待核实项

| 事项 | 影响 |
|---|---|
| `feifan` 来源的可用性与稳定字段 | 决定是否仍为 `UNVERIFIED`、是否纳入 Provider 注册集合 |
| 标题规范化与年份提取细则 | 决定 `EXACT_MATCH`/`AMBIGUOUS` 的判定与误配率 |
| 聚合搜索的限流策略与防抖窗口 | 决定请求节流参数与请求风暴防护配置 |
| `tiantang` 的地区限制是否固定不可用 | 决定 Provider 状态与冷却策略是否长期保留 |
| `auto_detail` 的字段集合与多条目 `sourceId` 稳定键 | 决定二次取集、来源隔离与 Fixture 断言 |
| 分类路径全集与列表分页末页行为 | 决定栏目配置、`nextCursor` 与 `hasMore` 判定 |
| 搜索页真实站点排序与分页稳定性 | 决定是否开放下一页入口 |
| 成功语义下 `xigua` 的签名有效期窗口 | 决定短 TTL 与签名过期重取的 Fixture 断言 |
