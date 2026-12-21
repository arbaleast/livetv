---
title: meiju 模板影视源接入可行性调研
linkTitle: meiju 影视源调研
description: 依据 xingfan.cc 抓包样本还原 meiju 模板影视源的目录、播放页、聚合解析与 m3u8 链路，给出分层可行性结论、接入草案与调研准入门禁
weight: 32
---

本页判断把 meiju 模板影视源接入 LiveTV 的可行性，目标接入站为 `https://www.xingfan.cc/`（样本页 `https://www.xingfan.cc/xijupian/gongfu2026/`）。此前把已停止服务的 `meijutt.org` 误设为目标站并据此判定止损，本轮已纠正该口径并撤销止损结论。当前状态：G1 闭合，G2 收敛为 `xingfan.cc` 站内多栏目模板一致性核对并闭合，G3 在参考站样本上取得 `hub/resolve` 真实 JSON、非签名线路与原生直连证据。是否启动 P5 编码待人工拍板；方案 B 的门禁与分层结论以[正式接入设计]({{< relref "/docs/design/meiju-vod-integration-design" >}})与[P5 产品界面与交互设计]({{< relref "/docs/design/vod-p5-ui-and-interaction" >}})为准，本页只保留调研证据与准入门禁状态。

> [!IMPORTANT] 门禁状态
> G1、G2 闭合，G3 已取得真实响应与原生直连证据；其余门禁按第 5 节状态表推进。本页不改 `app/`、不写[数据与领域层]({{< relref "/docs/develop/data/" >}})与 `develop/ui/` 现状文档。是否进入 P5 编码、生产内容接入仍待人工拍板，三项使用许可与生产门禁未闭合前不接入真实内容。跟踪 Issue 待登记。

## 1. 证据来源与口径

| 来源 | 取得内容 | 用于判断 |
|---|---|---|
| 用户提供 HAR（`www.xingfan.cc_Archive [26-12-20 10-04-48].har`） | 目标站 1 个页面、9 条请求：详情页、播放页、播放器页各 1 条 HTML，6 条图片请求返回 302 | 目标站从目录到播放器的真实请求顺序与响应正文 |
| 抓包正文留存 | 详情页、播放页、播放器页三份 HTML 存于临时目录 `.tmp/har-recon/`，未入库 | 提取播放器参数、选集链接与播放器脚本 |
| 在线复核（目标站详情与播放页） | `https://www.xingfan.cc/xijupian/gongfu2026/` 与 `/xijupian/gongfu2026/1-1.html` 均返回 HTTP/2 200、`server: nginx`、`cf-mitigated` 为空；播放页内联对象给出聚合 id `CMjg0NjVfMG1hYw==` | 目标站当前可达，聚合 id 可从静态 HTML 提取，无需执行脚本 |
| 在线复核（目标站列表与跨栏目） | `/dianying/`（13578 部、末页 `index-566.html`）、`/dianshiju/`（末页 `index-579.html`）、`/xijupian/`（2534 部、末页 `index-106.html`）、`/dongman/`（末页 `index-5.html`）均为单页 24 部、`a.proto-rim.group` 网格卡片与 `/<栏目>/index-N.html` 分页模板；`/zongyi/` 共用同一模板，上游当前精选 0 部 | 多栏目共用同一列表卡片、分页与播放器模板，全量电影入口应指向 `/dianying/` |
| 在线复核（目标站站内搜索） | `GET /search/?wd=<UTF-8 编码关键词>`（“指环王” 9 条、“隐瞒” 3 条、单字“人” 3390 条、无效词 0 条）与路径分页 `/search/<编码关键词>-2.html`、`/search/?wd=<编码关键词>&cid=1` 均直连返回 HTTP/2 200、`server: nginx`、`cf-mitigated` 为空，无挑战或频控；`?page=2` 查询参数被服务端忽略 | 站内搜索可原生直连且支持单字检索，翻页必须走路径模板，结果页使用独立 `a.rim-card` 卡片结构 |
| 在线复核（聚合接口） | 播放器页 `https://new.playerla.com/parse?id=...` 返回 HTTP 200；`back.playerla.com/s/mjplay/api/hub/resolve` 在终端代理出口与真机常规网络均返回 HTTP 403 与 `cf-mitigated: challenge`；`new.playerla.com/api/hub/resolve` 在两种网络下均返回 HTTP 200 与线路 JSON | 聚合路径存在挑战差异，但目标站样本存在原生可达的合法解析路径 |

> [!NOTE] 口径
> `xingfan.cc` 既是当前取得抓包的样本站，也是本轮确认的目标接入站；`meijutt.org` 仅作历史背景，不再作为目标站或止损依据。目标站多栏目共用模板命名空间 `meiju`（`/tpl/meiju/`）与同一播放器内联对象；跨栏目逐字段核对见第 2.1 节。线路调用路径由播放器页脚本静态代码给出，HAR 里没有 `back.playerla.com` 的请求记录，属脚本推断；真实 `lines[]` 响应由第 5 节 G3 的在线实测补齐。

## 2. 链路还原

### 2.1 目录到播放页

下表字段全部来自目标站 `xingfan.cc` 的抓包与在线复核；跨栏目抽查确认同一套模板。

| 步骤 | 目标站证据 | 产物 |
|---|---|---|
| 分类入口 | 站点根路径实测给出电视剧（`/dianshiju/`）、电影（`/dianying/`，13578 部、末页 `index-566.html`）、动漫（`/dongman/`）、综艺（`/zongyi/`，当前 0 部）四大主栏目及子栏目（如喜剧片 `/xijupian/` 共 2534 部、末页 `index-106.html`） | 四大主栏目分类路径与展示名 |
| 列表页 | 网格容器内每张卡片外层即 `<a href="/<子栏目>/<标识>/" class="proto-rim group">`（单页 24 张），海报在 `img src`（部分条目可为空串），纯片名在卡片主标题段落与 `img alt`，地区/年份/更新状态位于独立子节点；分页链接形如 `/<栏目>/index-2.html`，首页不带编号 | 列表字段映射与翻页规则已有实证 |
| 站内搜索页 | 首页请求 `GET /search/?wd=<UTF-8 URL 编码关键词>`（支持单字检索，可选分类筛选 `&cid=1/2/3`），第 N 页（`N >= 2`）走路径分页 `/search/<UTF-8 URL 编码关键词>-<N>.html`；`<main>` 内卡片为 `a.rim-card`（单页 20 张），无隐藏列表视图，详情 `href` 与列表页一致 | 站内搜索请求、路径分页与结果卡片映射规则 |
| 详情页 | `#hero-section` 含首个 `h1` 纯片名、主海报 `img.mxu-ar23-cover`（另有 `og:image` 与背景图）、元信息标签与“立即播放”按钮；`#playlist` 含 `data-tab-target="detail_line_N"` 源切换按钮与对应 `#detail_line_N` 面板内的 `a.episode-link` 选集链接 | 剧集元数据、可读源名与选集链接边界 |
| 播放页 | 内联对象 `zanpiancms_player` 给出 `url`（聚合 id）、`name`（`juhe`）、`apiurl`（`//new.playerla.com/parse?id=`）；`guestPayload` 给出 `vod_id`、`sid`、`pid`、`title`、`part`、`pic`、`play_url`、`type` | 聚合 id 与可映射为领域条目的最小字段集 |

聚合 id 由播放页内联对象提供，`gongfu2026` 当前值为 `CMjg0NjVfMG1hYw==`；动漫样本 `longzhigupoxiaoqibing` 为 `CMTQzNjNfMGp1aGU=`，两者 `name` 均为 `juhe`、`apiurl` 均为 `//new.playerla.com/parse?id=`。同一页面的 `guestPayload` 说明游客态即可拿到完整元数据，样本里没有要求登录或会员。聚合 id 不能由 `vod_id`、`sid`、`pid` 本地推导，必须由播放页静态 HTML 提取。

目录页与详情页静态解析须遵守以下真实 DOM 边界：

- **目录页网格与隐藏列表视图隔离**：列表页同时输出 `viewMode==='grid'`（24 张 `a.proto-rim.group` 网格卡片）与紧随其后的隐藏 `viewMode==='list'`（24 条无 `proto-rim` 的列表项，内含片名与地区、年份、状态拼接文本）。解析器必须以完整的 `<a ... class="...proto-rim...">...</a>` 标签为卡片边界（兼容属性顺序）或限定在网格容器内，禁止在 `class=` 属性位置切片导致丢卡并跨入隐藏列表视图引发图文错位；纯片名从主标题段落提取（回退 `img alt`），地区、年份、更新状态独立提取不拼入标题；海报读取 `img src`（兼容 `data-original` 与 `data-src`），空串留空由界面降级占位图。
- **详情页主海报优先级**：优先提取 `#hero-section` 内的 2:3 竖版封面 `img.mxu-ar23-cover`，次选 `<meta property="og:image">`；禁止按泛 `object-cover` 抓取整页首个图片，否则会误抓顶部导航「近期热播」下拉框中的推荐缩略图。
- **详情页播放源名与选集隔离**：播放源按钮位于 `#playlist` 内 `data-tab-group="detail-lines"` 下的 `data-tab-target="detail_line_N"`，按钮文本即对应源的可读名称（如“云播”）；选集链接必须严格限定在各 `<div id="detail_line_N">` 面板内的 `a.episode-link` 节点提取，禁止全页扫描 `.html` 链接，以隔离 `#hero-section` 的“立即播放”按钮与 `#playlist` 顶部的“进入播放页”按钮。热播剧集头部可能标注总集数，实际可播集数以对应源面板内的 `a.episode-link` 为准。
- **站内搜索协议与结果页 DOM 边界**：第 1 页使用 `GET /search/?wd=<UTF-8 URL 编码关键词>`，第 N 页（`N >= 2`）必须使用路径分页模板 `/search/<UTF-8 URL 编码关键词>-<N>.html`（服务端忽略 `?page=N` 查询参数）；支持单字检索且原生直连返回 200，无 Cloudflare 挑战；关键词包含 `/` 或 `-` 等路径敏感字符时须在路径段完成百分号编码转义。结果页不复用目录页的 `a.proto-rim.group`，也不含隐藏 `viewMode==='list'` 视图，所有结果卡片集中于 `<main>` 内的 `<a href="/<子栏目>/<标识>/" class="rim-card ...">`（单页 20 条，详情 `href` 与目录页同构）。总结果数位于页面顶部摘要（“找到 N 个结果”）与 `<main>` 区块头（“共 N 个”），下一页链接位于 `.pagination-wrap` 下的 `li.next > a`（末页或空结果时 `.pagination-wrap` 为空）；纯片名优先取 `img alt`，或提取标题段落 `<p>` 并去除命中关键词的高亮 `<span>` 标签；分类角标取 `.vtag`，年份副信息取后续年份段落；海报读取 `img src`，空串 `src=""` 留空由界面降级占位图；空结果页 `<main>` 内无任何 `a.rim-card` 节点。

> [!NOTE] 合规边界
> 游客态可读取数据不等于获得在应用中二次分发或播放的授权。内容访问、播放使用、分发与再传播三项授权需另行确认，未确认前不接入真实内容。

### 2.2 播放页到 m3u8

```text
https://new.playerla.com/parse?id=<聚合 id>
  → 页面内嵌 cleanplay-player-config：apiOrigin = https://back.playerla.com，edgeSite = mjplay
  → GET <apiOrigin>/s/<edgeSite>/api/hub/resolve?id=<聚合 id>（带 /s/<edgeSite> 前缀）
  → 实测：back.playerla.com 带前缀路径返回 403 挑战；new.playerla.com/api/hub/resolve（无前缀）返回 200 线路 JSON
  → 响应 episode.lines[]：url（原始片源）、cleanUrl（清洗后地址）、shortName / label、groupCode、skipCleaner
  → 播放地址按 2.3 的统一顺序选取
```

播放器脚本还暴露可选参数 `force_os=1`（请求海外线路）；内嵌配置列出客户端签名组 `xiguam3u8`、`modum3u8`、`bfzym3u8`、`dyttm3u8`、`qsvip`，`credentials: omit`。线上 `/api/player-config` 返回的签名组为空、客户端哈希关闭，以内嵌配置为准。签名组不是 HMAC，而是观众端读取源清单后回传网关换取短时效 token；原生链路只选不依赖签名的线路即可绕过，无需执行脚本。

> [!WARNING] 阻断级风险与实测边界
> 终端走代理出口（`188.253.121.108`，经 `mihomo` 代理、Cloudflare 边缘 `-SIN`）与在线真机 `OP5D2BL1` 常规网络下，`back.playerla.com/s/mjplay/api/hub/resolve` 均返回 HTTP 403、`cf-mitigated: challenge`、`server: cloudflare`、正文 `Just a moment...`，属 Cloudflare 边缘挑战。同一网络下 `new.playerla.com/api/hub/resolve` 返回 HTTP 200 nginx JSON。
>
> 推论边界：这是路径级差异而非整站或域名级 IP 封禁，说明目标站样本存在可原生直连的合法解析路径。据此不假设改请求头即可解开挑战路径，不以浏览器可播放推论挑战路径可直连，不将绕过挑战、模拟浏览器签名或逆向访问控制作为接入方案；只使用原生可直连的路径与非签名线路。

### 2.3 线路字段与播放约束

| 字段 | 含义 | 接入取舍 |
|---|---|---|
| `cleanUrl` | 清洗后的 m3u8 地址 | 须非签名组、合法 HTTPS 且通过 Host 校验；实测样本中全部指向 `back.playerla.com` 的挑战路径，不作为首选 |
| `url` | 原始片源地址 | 非签名组的合法 HTTPS 直链；实测样本中非签名线路均由此字段直连 |
| `shortName` / `label` | 线路展示名 | 作为清晰度或线路标签，不进入条目名 |
| `groupCode` | 线路分组 | 用于识别签名组并过滤需客户端签名的线路 |
| `skipCleaner` | 是否跳过清洗 | 为 true 且原始地址合法时允许直连 `url`，仍须完整校验协议与 Host |
| `smartUrl` | 服务端优选地址 | 本阶段不接入，不作为候选线路，避免引入不可复现的测速逻辑 |

线路选择与回退顺序统一如下，4.2 复用同一规则，最终类型以[P1 接入协议]({{< relref "/docs/design/vod-p1-protocol" >}})为准：

1. 优先选用非签名组、合法 HTTPS 且经实测可原生直连的地址；实测样本中该地址是 `lines[].url`，`cleanUrl` 因指向挑战路径不可用；
2. `skipCleaner == true` 时，经完整校验后直接使用原始 `url`；
3. `skipCleaner == false` 时，仅在清洗接口经实测可被原生客户端直连时，才经 `/clean.m3u8` 获取清洗结果并校验；
4. `smartUrl` 本阶段彻底不接入，不在候选顺序内；任何一步拿不到合法 m3u8 都返回解析失败，不做猜测拼接。

播放与校验约束：

- 所有地址（含重定向后的最终 URL）都须做 URI、HTTPS 协议与 Host 二次校验，不可只检初始 URL。
- m3u8 清单 Host 与内部 `.ts` 分片 Host 可能不同；部分第三方 CDN 对多余 `Referer` 或 `Origin` 返回 403，`allowedHeaderHosts` 须按实测结果收敛。
- 现网取流网络栈是 `java.net.HttpURLConnection`（`ScopedHeaderDataSourceFactory`），不是 OkHttp；VOD 会话强制 HTTPS 并对每一跳落点做二次校验。直播动态流由 HTTP 403 触发单次重解析（`StreamRefreshCoordinator` 只处理 403），不处理 410；VOD 侧把 410 纳入快失败集合，401、403、410 触发单次重解析或切线。`expiresAtMs` 优先采用服务端真实返回的有效期字段；无显式字段时按实测窗口在[参数唯一权威表]({{< relref "/docs/reference/parameters" >}})登记保守短 TTL，本页不硬编码具体数值。
- 海报来自 `cdn.04pic.com`，样本中六张图片全部 302 跳到 `wework.qpic.cn`；不可直接视为可用，约束见 4.1。

## 3. 分层可行性结论

| 层级 | 结论 | 依据 | 剩余风险 |
|---|---|---|---|
| 目录抓取 | 可行，目标站多栏目已实测 | 目标站列表卡片、分页链接与跨栏目模板一致，详情页与播放页字段齐全 | 页面改版需解析降级 |
| 播放器参数提取 | 目标站样本已验证 | 播放页内联对象与游客载荷在抓包正文与在线复核中直接可见 | 内联对象名或字段变化后需解析失败即降级 |
| 聚合解析接口 | 合法原生路径已验证 | `new.playerla.com/api/hub/resolve` 在两种网络下返回 200，取得 5 条非签名线路 JSON | 挑战路径不可直连；仅取到单一样本单个时点响应 |
| 线路选择规则 | 设计方向可行 | 已按 2.3 与 4.2 收敛为单一顺序，不接入 `smartUrl` | 签名组过滤与清洗路径依赖真实线路字段，仍按协议设计约束 |
| 原生播放 | 引擎兼容 HLS，样本线路可直连 | 现有 Media3 管线支持 m3u8，非签名线路 `url` 直连返回 200 | 样本清单存在密集 `DISCONTINUITY` 广告贴片，有效期与多线路稳定性由 P4 验证 |
| 双端产品接入 | 方案 B 已获批，P5 界面待拍板启动 | 正式接入设计已批准独立 VOD 领域，P5 已冻结界面与交互结论 | TV 端入口真机回归待补，生产门禁未闭合 |

## 4. 接入方案草案

### 4.1 数据层

- 新增与 `data/mgtv/` 平行的 VOD 数据链路，职责限定为站点配置读取、列表页抓取、详情与播放页解析、聚合线路解析与目录异步协调；不触碰播放内核与界面代码。方案 B 下不复用直播双源目录槽位。
- 站点配置采用版本化站点画像（站点标识、规范化域名、分类与分页规则、解析器版本、播放器协议、播放页定位与 Host 策略）。配置打入 APK `assets`，新增站点仍需发版；只有同版本解析器验证通过的站点可共用配置。
- 播放页定位契约：`meiju:<siteKey>:<vodId>:<sid>:<pid>` 无法在冷启动或收藏直达时无损还原带 slug 的播放页路径（如 `/xijupian/gongfu2026/1-1.html`）。后续设计须引入显式剧集引用（站点、作品、源、集及播放页定位信息），不隐式依赖内存目录缓存。
- 多源协调与目录规模：当前 `CompositeCatalogCoordinator` 与 `ChannelCatalogMerger` 是双源硬编码（`latestCctv` / `latestMgtv`），「空列表忽略」无法区分部分分页失败与完整小目录。影视目录体量远大于直播频道，后续设计须定义显式加载结果态（禁止部分分页成功覆盖完整旧快照）、分页与去重、并发与请求预算、本地快照与缓存策略；绝不同步全量抓完所有详情页与选集。方案 B 下影视目录走独立存储与协调链路，不混入直播频道槽位。
- 海报链路约束：`cdn.04pic.com` 302 跳 `wework.qpic.cn` 不可直接视为可用，须核实重定向、防盗链及大图并发加载对播放与目录请求的隔离策略。
- 列表页与详情页解析写成纯 Kotlin 策略，输入是 HTML 字符串，用脱敏合成片段做 JVM 单测，不依赖 Android 环境。

### 4.2 领域层

- 方案 B 下 VOD 不扩展直播 `RoutingStreamResolver.isDynamicChannel`，也不占用直播目录槽位；`meiju:` 不进入直播动态源判定。线路解析由独立解析器承担，类型与职责以[P1 接入协议]({{< relref "/docs/design/vod-p1-protocol" >}})为准。
- `StaticStreamResolver` 拒绝空 `streamUrl` 并返回 `UNSUPPORTED_SOURCE`，因此 VOD 条目不能依赖空 `streamUrl` 的静态解析路径，必须走独立解析链路。
- `rotateNode` 在 `StreamResolver` 中的既有语义是 403、401 时切换 CDN 节点，与 MGTV 节点轮换相关，只属直播链路；VOD 不靠简单重新请求 `hub/resolve` 赌服务端换序，而是定义独立线路顺序、失败地址记忆与本地游标及并发安全策略，对接方式见 P1 协议。
- 线路选择复用 2.3 顺序：非签名组且合法 HTTPS、经实测可直连的地址，实测样本中为 `lines[].url`；`skipCleaner == true` 且校验通过的原始 `url`；清洗接口实测可原生直连时的 `/clean.m3u8` 结果；`smartUrl` 不接入。任何一步拿不到合法 m3u8 都返回解析失败，不做猜测拼接。
- 输出 HLS MIME；Header 按实际线路 Host 收敛，跨 Host 跳转清空鉴权头；`expiresAtMs` 优先用服务端真实有效期字段，无显式字段时按实测窗口在[参数唯一权威表]({{< relref "/docs/reference/parameters" >}})登记保守短 TTL。快失败、重解析、游标切线与位置恢复的裁决以 P1 协议为准，本页不重复数值。
- 解析接口的合法可用访问路径由 G3 双验证给出；挑战路径不作为接入方案，只使用原生可直连路径。

### 4.3 界面层

- 手机端 `ChannelCategoryPolicy.merge` 当前只收口央视、卫视芒果、其他三类。方案 B 下影视由独立入口承载，不改动直播分类合并策略。
- 产品与领域模型采用方案 B（独立 VOD 模型）：引入「作品 → 季 → 集」独立内容模型与入口，点击选集后复用现有播放管线；方案 A（兼容 `Channel`、限定精选或单页）仅作受控过渡备选，不用于大目录。
- TV 端入口与点播播放交互边界（进度条、续播、切集）以[P5 产品界面与交互设计]({{< relref "/docs/design/vod-p5-ui-and-interaction" >}})为准；生产门禁闭合前不展示入口，不提前改写双端现状文档。

## 5. 调研准入门禁

G1 至 G3 按先证伪或证实链路的顺序推进，G5 为产品拍板。本轮纠正目标站后，G1、G2 闭合，G3 在参考站样本上取得真实响应与原生直连证据；G4 的样本起播证据见[P4 稳定性验证设计]({{< relref "/docs/design/vod-p4-stability-verification" >}})，G5 的方案取舍已在正式接入设计获批，是否启动界面编码待人工拍板。

| 门禁 | 验证内容 | 可验收结果 | 当前状态 |
|---|---|---|---|
| G1 目标站身份与列表样本 | 确认 `xingfan.cc` 当前有效可访问地址，取得列表页、分页规则、目录规模、详情页与播放页样本 | 现行列表页与播放页可达，聚合 id 可提取 | 已闭合：详情页与播放页均 200，聚合 id `CMjg0NjVfMG1hYw==`；`/xijupian/` 单页 24 部、共 2534 部、末页 `index-106.html` |
| G2 模板与协议逐字段比对 | 核对 `xingfan.cc` 站内多栏目的列表卡片、分页、播放器内联对象与聚合 URL 规则是否一致 | 明确能否共用同一解析器版本 | 已闭合：全量电影（`/dianying/`，13578 部、末页 `index-566.html`）、电视剧（`/dianshiju/`）、动漫（`/dongman/`）与喜剧片（`/xijupian/`）均共用 24 卡 `a.proto-rim.group` 网格、分页规则与 `zanpiancms_player`（`name: juhe`、`apiurl: //new.playerla.com/parse?id=`），`/zongyi/` 模板一致且当前 0 部 |
| G3 聚合接口与原生直连双验证 | 取 `hub/resolve` 真实 JSON、非签名线路字段；在终端代理出口与真机常规网络用无浏览器 Cookie 的原生客户端分别直连 | 区分路径级挑战与原生可达路径，给出合法可用访问路径 | 已闭合：终端与真机下 `back` 带前缀路径 403 挑战、`new` 无前缀路径 200；取得 5 条非签名线路，`cleanUrl` 均指向挑战路径，原生直连用 `lines[].url`；未取完整浏览器 HAR，不作为放行条件 |
| G4 原生播放实测 | 选取一条有合法依据的非签名线路完成 Media3 真机起播与分片行为核对 | 起播、续播、切线路稳定，分片 Header 明确 | 样本线路已在真机常规网络起播并通过 P4 稳定性矩阵；清单存在 `DISCONTINUITY` 广告贴片、无 `EXT-X-KEY`；有效期窗口与全线路稳定性以 P4 结论为准 |
| G5 产品与领域模型拍板 | 确定方案 A 与方案 B、TV 端入口、点播交互边界与使用许可 | 形成可落入实现设计的结论 | 方案 B 已在正式接入设计获批，P5 已冻结界面与交互结论；三项使用许可与生产门禁未闭合，是否启动界面编码待人工拍板 |

> [!NOTE] 归属边界
> 分页失败回退、完整快照保护与本地缓存机制属于进入实现设计后的架构设计项，归第 4 节约束，不混入 G1 至 G5 的调研实证门禁。

## 6. 验证计划

1. JVM 单测只提交脱敏、裁剪后的最小合成 HTML/JSON 片段作为测试资源 fixture，覆盖内联播放器对象提取、游客载荷字段映射、线路白名单筛选、非 HTTPS 与签名组线路拒绝。
2. 原始 HAR 与完整抓取 HTML 仅留存 `.tmp/` 不入库；列表解析、分页与详情字段映射单测使用同一批最小合成 fixture，保证 CI 可离线稳定回归。
3. 真机复现聚合解析与清洗地址请求，记录挑战状态、Header、重定向与有效期；命令与日志标签按[命令契约]({{< relref "/docs/reference/commands" >}})登记，不在本页复制口径。
4. 播放回归覆盖原生 HLS 起播、连续播放、切集、解析失败与切线路；手机与电视双端各跑一轮。涉及控制条与入口改动的项标记为真机必验。
5. 编码阶段结束时跑全量 `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon`，并把类名、阈值与测试基线和实现文档双向核对。

## 7. 门禁与跟踪

- 当前状态：调研方向保留。G1、G2 闭合，G3 取得真实响应与原生直连证据，G4 样本起播证据见 P4，G5 方案已获批；不再沿用原目标站 `meijutt.org` 触发的止损结论。
- 跟踪 Issue：待登记；方向正式排期时补入[路线图]({{< relref "/docs/design/roadmap" >}})并关联该 Issue。
- 进入编码的条件：按第 5 节状态表，调研门禁已具备支撑进入设计门禁的证据；是否启动 P5 编码、生产内容接入仍须人工拍板，并按文档先行门禁在设计阶段单独过审，在此之前不改 `app/` 源码。
- 止损原则：若后续实证发现目标站不可达、聚合接口对所有原生路径持续返回挑战、或非签名线路无法稳定起播，则停止在领域与界面改造上继续投入。
- 三项使用许可（内容访问、播放使用、分发与再传播）与生产门禁未闭合前，不接入真实内容；游客态可访问只满足内容访问一项。
- 门禁口径对齐：方案 B 的领域边界、双门禁与界面结论以[正式接入设计]({{< relref "/docs/design/meiju-vod-integration-design" >}})和[P5 产品界面与交互设计]({{< relref "/docs/design/vod-p5-ui-and-interaction" >}})为准；本页只描述调研证据与准入门禁，不重复或改写其结论。
- 文档校验门禁：`node docs/scripts/check_docs.js` 只查静态规则，不能替代 Hugo 实际构建；补装 Hugo 并执行 `--check-public` 验证页面生成与 relref 列为待补门禁。
- 原始 HAR 与完整抓取 HTML 仅留存 `.tmp/`，不作为仓库 fixture 提交；JVM 单测只提交脱敏合成的最小片段。
