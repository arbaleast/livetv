---
title: ikanbot 站点接入规格
linkTitle: ikanbot 站点
description: 冻结 ikanbot 站点的能力声明、端点配置、请求策略、解析契约、脱敏 Fixture 与站点单测规格
weight: 39
---

本页冻结 `ikanbot` 站点的接入规格。公共分层、实体契约、请求策略与跨站启用边界以[VOD 多站架构设计]({{< relref "/docs/design/vod-multi-site-architecture" >}})为准，协议与内容模型以[VOD P1 接入协议]({{< relref "/docs/design/vod-p1-protocol" >}})和[VOD P2 内容模型与数据流设计]({{< relref "/docs/design/vod-p2-model-and-dataflow" >}})为准。本页只写站点事实、站点配置、适配契约与 Fixture/单测规格，不重复公共架构定义。

> [!NOTE]
> 本页实测链路摘要来自前期受控探针摘要，原件未入仓，落地前需以脱敏 Fixture 复核。

## 1. 站点概览、能力声明与启用开关

| 项 | 值 |
|---|---|
| `siteKey` | `ikanbot` |
| 站点主机 | `www2.ikanbot.com` |
| 数据来源 | 站点 HTML 列表与播放页，加 `getResN` JSON 接口 |
| 播放载体 | HTTPS HLS（m3u8；可能出现相对路径 AES-128 密钥与第三方分片 CDN） |

能力声明如下，字段语义遵循公共架构的 `VodSiteCapabilities`：

```text
VodSiteCapabilities:
  categories = true
  paging = true
  search = true
  detail = true
  detailSecondaryEpisodeFetch = true
  multiProvider = true
  lineSwitch = true
```

`detailSecondaryEpisodeFetch = true` 表示作品基础字段来自播放页，来源分组与分集来自 `getResN` 二次请求；`multiProvider` 与 `lineSwitch` 表示同一作品可聚合多个来源并切换线路。`search = true` 表示搜索页 `/search?q={kw}` 的卡片与字段已通过脱敏 Fixture 与本地回环验证，真实站点的分页与长期稳定性仍需真机实测。

`ikanbot` 是第三方公开站点，本仓库不对其内容授权、播放使用、分发与再传播作保证。`VodSiteGate` 在当前生产装配中放行本站，同时作为上游改版、协议未实测或故障时的紧急停用开关（Kill Switch）：关闭时站点不进入注册表，不创建加载器与适配器，界面不显示入口；离线验证只使用脱敏 Fixture，真实外部协议与长期稳定性仍需逐站实测确认。

## 2. 端点配置与实测链路摘要

端点、栏目路径、播放页模板与请求头精确域名白名单由站点注册项外置持有；解析器和加载器只消费配置，不写死域名。

| 配置项 | 站点事实 |
|---|---|
| `baseUrl` | `https://www2.ikanbot.com` |
| 精确域名白名单 | `www2.ikanbot.com` |
| 列表栏目 | 电影 `/hot/index-movie-热门.html`；剧集 `/hot/index-tv-热门.html` |
| 分页 | 列表页使用 `-p-N.html` 后缀；适配器内部与该后缀互转，对外使用 `pageCursor: String?` |
| 详情与播放页 | `/play/{videoId}` |
| 线路解析接口 | `GET /api/getResN?videoId={videoId}&mtype={1\|2}` |
| 搜索 | `/search?q={kw}`（仅第 1 页；真机分页规则待实测） |

列表、播放页与线路接口的请求携带站点 UA，且只发往精确域名白名单；跨主机重定向时清空并按公共契约重新判定。

### 2.1 列表与卡片

- 卡片容器为 `div.item`，详情链接取 `a.item[href="/play/{videoId}"]`，标题取 `p` 文本，海报地址取 `img.lazy` 的 `data-src`（doubanio 图源）。
- `workId = videoId`，`detailPageUrl = /play/{videoId}`；`VodWorkSummary` 的 `siteKey` 固定为 `ikanbot`。
- 缺少详情链接或标题的卡片按卡片级跳过并计入降级计数，不生成缺少详情引用的条目。
- 海报由独立图片策略加载，不继承站点请求头，也不继承媒体请求头。

### 2.2 播放页与隐藏字段

`/play/{videoId}` 的 HTML 提供以下隐藏字段与页面元数据：

| 字段 | 用途 | 契约 |
|---|---|---|
| `#current_id` | 当前 `videoId` | 必须与请求的 `videoId` 一致；不一致报 `ContractMismatch(DETAIL, "current_id")` |
| `#mtype` | 内容类型 | `1` 为电影，`2` 为剧集；缺失或不合法时返回 `ContractMismatch(DETAIL, "mtype")`，禁止猜默认值 |
| `#article_title` | 作品标题 | 缺失时按 `ContractMismatch(DETAIL, "article_title")` 处理 |
| `#e_token` | 页面上下文令牌 | 仅用于本站页面请求，不写入日志或持久化缓存 |

标题之外的年份、地区、类型、演员与简介从页面可见字段提取；必需字段缺失时按 `ContractMismatch(DETAIL, missingField)` 处理，不以空字符串或默认值掩盖页面结构变化。

### 2.3 线路接口与 `resData`

`GET /api/getResN?videoId=<id>&mtype=<1|2>` 必须携带站点 UA，前期探针未发现必须 Referer 的要求。响应包络为 `state`、`message` 与 `data.list`；每条列表项提供 `siteId`、`id` 与 `resData`。

`resData` 是嵌套 JSON 字符串，解析后为带 `flag` 与 `url` 的对象列表。`url` 的每条剧集采用“名称 + `$` + 地址”的形式，多条剧集以 `#` 分隔；只有地址路径以 `.m3u8` 结尾的条目进入播放候选。该结构与错误处理细则见 5 节。

## 3. 来源身份映射与选集规则

- `providerId` 锚定归一化后的上游 `flag`，表示来源类型，允许在同一作品内重复；`sourceId` 锚定上游 `siteId` 与 `id` 的稳定组合，或由适配器按稳定条目键生成，同一作品内必须唯一。
- 同一站出现多条相同 `flag` 条目时，保留为多个独立 `sourceId`，不得合并为同一来源；不得使用列表下标、数组位置或展示序号作为身份。
- `episodeId` 优先使用上游分集的稳定标识或由去除签名后的分集 URL 派生；实现前须在脱敏 Fixture 中文档化并断言其稳定性，禁止使用分集下标作为持久标识。
- `VodEpisodeRef.playPageUrl` 固定存放 `/play/{videoId}`，只承载单集播放页引用；禁止放 `.m3u8` 直链或带签名的播放地址。
- 不同来源的集数不一致时按实际返回结果展示，禁止补造缺失剧集或把其他来源的剧集填入缺集。
- 来源可用状态：分组内至少存在一条可解析 m3u8 候选时为 `AVAILABLE`；部分条目在解析中被跳过但仍保留候选时为 `DEGRADED`；全部条目不可解析时为 `UNAVAILABLE`；尚未验证的来源为 `UNVERIFIED`。

## 4. 分类型请求策略

| 类型 | 站点请求头 | 域名范围 | 处理与校验 |
|---|---|---|---|
| Catalog | 携带站点 UA；其他站点自定义头按精确域名白名单 | 仅 `www2.ikanbot.com` | GET；校验列表结构；列表分页使用 `pageCursor` |
| Detail | 携带站点 UA | 仅 `www2.ikanbot.com` | 校验 `#current_id`、`#mtype`、标题等必需字段 |
| Resolve API | 携带站点 UA；前期探针未要求 Referer | 仅 `www2.ikanbot.com` | GET；校验 `state == 1`，逐条解析 `resData` |
| Media | 严禁发送站点请求头（含 UA、Referer） | 不绑定 CDN Host 固定白名单，逐跳重新校验 | 覆盖 m3u8、相对路径 AES-128 `enc.key` 与第三方分片 CDN（如 `g.xlzyd.com:9999`）；强制 HTTPS 与安全地址规则 |
| Poster | 使用独立图片策略，不继承站点请求头或媒体头 | 按图片策略单独判定 | 每跳 HTTPS 与主机校验；失败降级占位图 |

站点请求头只在精确域名白名单内发送，严禁进入媒体、分片、密钥与海报请求；媒体请求按公共架构执行逐跳协议与地址校验，禁止 HTTP 降级。

## 5. 解析契约与容错

| 场景 | 约定 |
|---|---|
| HTTP 非 2xx | 按 `HttpStatus(code, RESOLVE)` 或对应阶段错误上报，不解析错误页冒充成功 |
| 外层 JSON 不可解析 | 返回 `ContractMismatch(RESOLVE, "body")` |
| `state != 1` | 返回 `ContractMismatch(RESOLVE, "state")`，不得当成空来源静默成功 |
| `data.list` 某一项异常 | 该项独立解析并计为失败；其他条目继续处理，不因单条失败丢弃整个响应 |
| `resData` 非法或嵌套 JSON 解析失败 | 返回该条目级 `ContractMismatch(RESOLVE, "resData")`，该条目不产生候选 |
| `#` 分集边界 | 末尾单个 `#` 忽略；中间 `##` 形成空段，按单集跳过并升高级降级计数 |
| `$` 分隔名称与地址 | 使用段内第一个 `$` 分隔名称和 URL，URL 保留其余字符；禁止对整段盲目 `split('$')` 后取下标 0/1 |
| 缺 `$`、空名称、非法 URL、非 HTTPS 或非 `.m3u8` | 跳过该单集并计入降级计数，不静默丢弃，不生成占位剧集 |
| 单个来源全部条目被跳过 | 该来源标记为 `UNAVAILABLE`，不影响同一响应中的其他来源 |
| 相对路径 `enc.key` | 以最终播放列表基址解析为绝对地址，每一跳重新执行 HTTPS 与地址安全校验 |

同一响应内 `data.list` 条目逐条独立解析；单条异常只影响该来源，并在 Fixture 中断言降级计数。`resData` 中只接受具备可解析 m3u8 的候选，其他地址保留用于诊断计数，不进入播放候选。

## 6. 脱敏 Fixture、站点单测与待核实项

### 6.1 脱敏 Fixture 清单

| Fixture 名称 | 覆盖内容 |
|---|---|
| `catalog_movie_hot.html` | 电影列表卡片、标题、海报 `data-src` 与详情链接 |
| `catalog_tv_hot.html` | 剧集列表卡片与栏目结构 |
| `catalog_movie_page2.html` | `-p-N.html` 分页与 `pageCursor` 互转 |
| `play_detail_movie.html` | `#current_id`、`#mtype = 1` 与标题 |
| `play_detail_tv.html` | `#mtype = 2` 的剧集播放页 |
| `play_detail_missing_mtype.html` | 缺失 `#mtype` 的契约错误路径 |
| `getResN_multi_entry.json` | 多来源、多条同 `flag` 条目与集数不一致 |
| `getResN_dirty_resData.json` | 嵌套 JSON 字符串异常、末尾 `#`、`##`、缺 `$`、非法 URL |
| `getResN_state_error.json` | `state != 1` 的外层错误 |
| `playlist_aes128_relative.m3u8` | 相对路径 `enc.key` 与第三方分片 CDN |
| `search_result.html` | `/search?q=` 的字段与分页结构，待复核 |

### 6.2 站点单测用例

| 用例 | 验收点 |
|---|---|
| 列表与游标 | 电影、剧集栏目解析；`-p-N.html` 与 `pageCursor: String?` 的编码解码；缺链接卡片跳过并计数 |
| `#mtype` 缺失 | 返回 `ContractMismatch(DETAIL, "mtype")`，不默认成电影或剧集 |
| 同 `flag` 多条目 | 相同 `flag` 产生相同 `providerId`、不同 `sourceId`；来源分组不合并 |
| 集数不一致 | 各来源按实际条目数展示，不补造缺失剧集 |
| 嵌套 `resData` | 每个列表项独立解析；坏条目隔离，其他条目仍生成候选 |
| 脏 `resData` 边界 | 末尾单个 `#` 忽略；`##`、缺 `$`、非法 URL、非 HTTPS 或非 `.m3u8` 跳过并计数 |
| UA 不泄漏 | 站点 UA 不出现在 m3u8、相对 `enc.key`、第三方 CDN（含 `g.xlzyd.com:9999`）分片与海报请求 |
| 相对密钥解析 | `enc.key` 相对最终播放基址解析，并经过逐跳安全校验 |
| `playPageUrl` 约束 | `VodEpisodeRef.playPageUrl` 为 `/play/{videoId}`，不含 m3u8 或签名参数 |
| `state != 1` | 返回 `ContractMismatch(RESOLVE, "state")`，不当作空来源 |
| 搜索解析 | 从 `/search?q=` 提取 `div.media` 卡片的标题、路径、年份、地区与海报，忽略非同站详情链接 |

### 6.3 待核实项

| 事项 | 影响 |
|---|---|
| 搜索页分页参数与真实站点分页稳定性 | 决定是否开放下一页入口 |
| 列表分页 `-p-N.html` 的精确拼接规则与末页行为 | 决定游标编码与 `hasMore` 判定 |
| `resData` 中 URL 带 query 时 `.m3u8` 后缀判定 | 决定候选过滤规则 |
| `flag` 全集与各来源额外媒体头需求 | 决定 `providerId` 归一化与媒体头策略边界 |
| AES-128 `enc.key` 相对路径的实例基址 | 决定密钥地址解析与逐跳校验测试 |
| 搜索条件、地区限制与站点访问稳定性 | 决定请求策略与降级展示 |
