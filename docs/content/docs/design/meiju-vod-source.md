---
title: meiju 模板影视源接入可行性调研
linkTitle: meiju 影视源调研
description: 依据 xingfan.cc 抓包样本还原 meiju 模板影视源的目录、播放页、聚合解析与 m3u8 链路，给出分层可行性结论、接入草案与调研准入门禁
weight: 32
---

本页判断把 meiju 模板影视源接入 LiveTV 的可行性，当前状态为**已止损（暂缓搁置，不进入实现设计）**。G1 与 G3 两条止损条件均已命中：目标站 `https://www.meijutt.org/` 全部变体返回 HTTP 404、无有效可访问地址；探测环境下聚合解析接口 `hub/resolve` 在多种请求形态下持续返回 HTTP 403 与 `cf-mitigated: challenge`。由此停止在领域层、界面改造与 `app/` 上的投入。当前取得抓包的模板参考站是 `https://www.xingfan.cc/`（根路径在线返回 HTTP 200），仅作模板样本留存，不作为目标站接入。

> [!IMPORTANT] 门禁状态
> 已止损（暂缓搁置，不进入实现设计）。G1 与 G3 两条止损条件均已命中，停止在领域层、界面改造与 `app/` 上的投入，不写[数据与领域层]({{< relref "/docs/develop/data/" >}})与 `develop/ui/` 设计文档。跟踪 Issue 待登记。

## 1. 证据来源与口径

| 来源 | 取得内容 | 用于判断 |
|---|---|---|
| 用户提供 HAR（`www.xingfan.cc_Archive [26-12-20 10-04-48].har`） | 样本站 1 个页面、9 条请求：详情页、播放页、播放器页各 1 条 HTML，6 条图片请求返回 302 | 样本站从目录到播放器的真实请求顺序与响应正文 |
| 抓包正文留存 | 详情页、播放页、播放器页三份 HTML 存于临时目录 `.tmp/har-recon/`，未入库 | 提取播放器参数、选集链接与播放器脚本 |
| 在线复核（目标站） | `https://www.meijutt.org/` 的 `/`、`/dy/`、非 www、`m.` 子域及 http/https 共 10 组变体均返回 Cloudflare HTTP 404；`.net` 与 `.com` 域名 SSL 连接失败；未发现证据支持的替代域名 | 目标站不可用，触发止损；无有效接入地址 |
| 在线复核（样本站列表） | `https://www.xingfan.cc/xijupian/` 抓取成功，单页 24 部（去重前 48 个详情链接），共 2534 部，末页 `index-106.html`，卡片与分页结构可读 | 样本站列表字段映射与分页规则已有实证 |
| 在线复核（接口） | 播放器页 `https://new.playerla.com/parse?id=...` 返回 HTTP 200；探测环境下 `hub/resolve` 在 6 种请求形态下均返回 HTTP 403 与 `cf-mitigated: challenge` | 确认路径级 Managed Challenge，触发止损 |

> [!NOTE] 口径
> `xingfan.cc` 是当前取得抓包的模板参考站，`meijutt.org` 是预定目标接入站。目标站页面与脚本中未出现 `meijutt.org` 字样，仅模板命名空间为 `meiju`（`/tpl/meiju/`），不可据此视作同一站点；两站的 CMS/模板版本、播放器内联对象、`apiOrigin`、`edgeSite`、签名组及 URL 生成规则尚未完成逐字段比对。HAR 里没有 `back.playerla.com` 的请求记录，聚合解析接口的调用路径来自播放器页脚本静态代码，属于脚本推断，不是抓包实证。

## 2. 链路还原

### 2.1 目录到播放页

下表字段全部来自样本站 `xingfan.cc` 的抓包与在线复核；目标站现行列表页、分页规则与目录规模样本未取得，不能据本表推断目标站可直接套用。

| 步骤 | 样本站证据 | 产物 |
|---|---|---|
| 分类入口 | 站点根路径实测给出电视剧、电影、动漫、综艺四大栏目及子栏目；分类列表页 `/xijupian/` 单页 24 部（去重前 48 个详情链接），共 2534 部，末页 `/xijupian/index-106.html` | 分类路径与展示名，可作为样本站目录来源 |
| 列表页 | 详情卡片是 `<a href="/<分类>/<标识>/" class="proto-rim group">`，海报在 `img src`、标题在 `img alt` 与相邻标题段落；分页链接形如 `/xijupian/index-2.html`，首页不带编号 | 列表字段映射与翻页规则已有实证 |
| 详情页 | 页面含简介、海报、追剧与收藏按钮，选集区给出链接 `/xijupian/gongfu2026/1-1.html`，脚本带 `data-id` 与 `data-cid` | 剧集元数据（编号、分类、海报）与选集链接 |
| 播放页 | 内联对象 `zanpiancms_player` 给出 `url`（聚合 id）、`name`（`juhe`）、`apiurl`（`//new.playerla.com/parse?id=`）；`guestPayload` 给出 `vod_id`、`sid`、`pid`、`title`、`part`、`pic`、`play_url`、`type` | 聚合 id 与可映射为领域频道的最小字段集 |

聚合 id 由播放页内联对象提供，样例值为 `CMjg0NjVfMG1hYw==`。同一页面的 `guestPayload` 说明游客态即可拿到完整元数据，样本里没有要求登录或会员。

> [!NOTE] 合规边界
> 游客态可读取数据不等于获得在应用中二次分发或播放的授权。目标站内容与播放服务的正式使用许可需另行确认，未确认前不进入编码。

### 2.2 播放页到 m3u8

```text
https://new.playerla.com/parse?id=<聚合 id>
  → 页面内嵌 cleanplay-player-config：apiOrigin = https://back.playerla.com，edgeSite = mjplay
  → GET https://back.playerla.com/s/mjplay/api/hub/resolve?id=<聚合 id>
  → 响应 episode.lines[]：url（原始片源）、cleanUrl（清洗后地址）、shortName / label、groupCode、skipCleaner
  → 播放地址按 2.3 的统一顺序选取，需清洗时走 /s/mjplay/api/clean.m3u8?url=<原始片源>
```

播放器脚本还暴露可选参数 `force_os=1`（请求海外线路）；客户端签名组包括 `xiguam3u8`、`modum3u8`、`bfzym3u8`、`dyttm3u8`、`qsvip`，配置为 `credentials: omit`。无浏览器脚本参与时，这些组的会话签名无法生成，只有不依赖签名的线路可被原生播放器直连。

> [!WARNING] 阻断级风险
> 探测环境下，同一出口 IP 与同一 Cloudflare 边缘节点（`-SIN`）对 `hub/resolve` 发起 6 种请求形态（完整浏览器头、带 `force_os=1`、curl、OkHttp、HTTP/1.1）均返回 HTTP 403 与 `cf-mitigated: challenge`，响应包含 `accept-ch` 与 `critical-ch`，正文为 `Just a moment...`。
>
> 推论边界：同一出口下 `clean.m3u8` 与 `smart.m3u8` 返回应用层 JSON，这只排除了整站或域名级 IP 封禁，确认 `hub/resolve` 存在路径级 Managed Challenge；尚未排除路径规则叠加代理或非住宅出口信誉的影响，也未在真机常规网络与真实浏览器下复验。据此不假设改请求头即可解决，不以浏览器可播放推论原生 OkHttp 可直连，不将绕过挑战、模拟浏览器签名或逆向访问控制作为接入方案；G3 未通过即按第 7 节止损。

### 2.3 线路字段与播放约束

| 字段 | 含义 | 接入取舍 |
|---|---|---|
| `cleanUrl` | 清洗后的 m3u8 地址 | 首选播放地址；须非签名组、合法 HTTPS 且通过 Host 校验 |
| `url` | 原始片源地址 | `cleanUrl` 缺失或不可用且 `skipCleaner == true` 时校验后直连；否则仅作清洗接口输入 |
| `shortName` / `label` | 线路展示名 | 作为清晰度或线路标签，不进入频道名 |
| `groupCode` | 线路分组 | 用于识别签名组并过滤需客户端签名的线路 |
| `skipCleaner` | 是否跳过清洗 | 为 true 且原始地址合法时允许直连 `url`，仍须完整校验协议与 Host |
| `smartUrl` | 服务端优选地址 | 本阶段不接入，不作为候选线路，避免引入不可复现的测速逻辑 |

线路选择与回退顺序统一如下，4.2 复用同一规则：

1. 优先选用非签名组且为合法 HTTPS 的 `cleanUrl`；
2. `cleanUrl` 缺失或不可用，且 `skipCleaner == true` 时，经校验后直接使用原始 `url`；
3. `skipCleaner == false` 且存在合法原始 `url` 时，仅在清洗接口经实测可被原生客户端直连时，才经 `/clean.m3u8` 获取清洗结果并校验；
4. `smartUrl` 本阶段彻底不接入，不在候选顺序内；任何一步拿不到合法 m3u8 都返回解析失败，不做猜测拼接。

播放与校验约束：

- 所有地址（含重定向后的最终 URL）都须做 URI、HTTPS 协议与 Host 二次校验，不可只检初始 URL。
- m3u8 清单 Host 与内部 `.ts` 分片 Host 可能不同；部分第三方 CDN 对多余 `Referer` 或 `Origin` 返回 403，`allowedHeaderHosts` 须按实测结果收敛。
- `ResolvedStream.expiresAtMs` 优先采用服务端真实返回的有效期字段；真实响应无显式过期字段时，按实测有效窗口在参数唯一权威表登记保守短 TTL，并由 403/410 触发重解析，本页不硬编码具体数值。
- 海报来自 `cdn.04pic.com`，样本中六张图片全部 302 跳到 `wework.qpic.cn`；不可直接视为可用，约束见 4.1。

## 3. 分层可行性结论

| 层级 | 结论 | 依据 | 剩余风险 |
|---|---|---|---|
| 目录抓取 | 有条件可行，目标站未验证 | 样本站根路径、列表卡片与分页链接均在线实测，详情页与播放页字段齐全 | 缺目标站现行列表页、分页规则与目录规模样本；页面改版需解析降级 |
| 播放器参数提取 | 抓包样本已验证，目标站未逐字段核对 | 样本站播放页内联对象与游客载荷在抓包正文中直接可见 | 目标站内联对象名或字段可能变化，改版后需解析失败即降级 |
| 聚合解析接口 | 协议路径有脚本证据，真实响应与原生可达性未验证 | 播放器脚本给出 `hub/resolve` 与 `clean.m3u8` 调用路径 | 存在 Cloudflare 403 阻断风险，真实 `lines[]` 响应未取得 |
| 线路选择规则 | 设计方向可行 | 已按 2.3 与 4.2 收敛为单一顺序，不接入 `smartUrl` | 缺真实 `lines[]` 响应验证，签名组过滤待实测 |
| 原生播放 | 引擎预期兼容 HLS，源接入未验证 | 现有 Media3 管线支持 m3u8 | 缺真实流地址、分片 Header、重定向与 Media3 真机实测 |
| 双端产品接入 | 待产品决策 | 现有双端入口与频道模型可复用 | 未拍板兼容 `Channel` 还是独立 VOD 模型及 TV 入口 |

## 4. 接入方案草案

### 4.1 数据层

- 新增与 `data/mgtv/` 平行的 `data/meiju/` 包，职责限定为站点配置读取、列表页抓取、详情与播放页解析、聚合线路解析、目录异步协调；不触碰播放内核与界面代码。
- 站点配置采用版本化 `MeijuSiteProfile`（`siteKey`、规范化域名、分类与分页规则、解析器版本、播放器协议、播放页定位与 Host 策略）。配置打入 APK `assets`，新增站点仍需发版；只有同版本解析器验证通过的站点可共用配置。
- 播放页定位契约：`meiju:<siteKey>:<vodId>:<sid>:<pid>` 无法在冷启动或收藏直达时无损还原带 slug 的播放页路径（如 `/xijupian/gongfu2026/1-1.html`）。后续设计须引入显式 `MeijuEpisodeRef`（站点、作品、源、集及播放页定位信息），不隐式依赖内存目录缓存。
- 多源协调与目录规模：当前 `CompositeCatalogCoordinator` 与 `ChannelCatalogMerger` 是双源硬编码（`latestCctv` / `latestMgtv`），「空列表忽略」无法区分部分分页失败与完整小目录。影视目录体量远大于直播频道，后续设计须定义显式加载结果态（禁止部分分页成功覆盖完整旧快照）、分页与去重、并发与请求预算、本地快照与缓存策略；绝不同步全量抓完所有详情页与选集。扩展第三来源槽位仅适用于 G5 拍板采用方案 A（兼容 `Channel` 模型）；若采用方案 B（独立 VOD 模型），影视目录走独立存储与协调链路，不混入直播频道槽位。
- 海报链路约束：`cdn.04pic.com` 302 跳 `wework.qpic.cn` 不可直接视为可用，须核实重定向、防盗链及大图并发加载对播放与目录请求的隔离策略。
- 列表页与详情页解析写成纯 Kotlin 策略，输入是 HTML 字符串，用脱敏合成片段做 JVM 单测，不依赖 Android 环境。

### 4.2 领域层

- 新增 `MeijuStreamResolver` 实现 `StreamResolver`，由 `RoutingStreamResolver` 按 `meiju:` 前缀路由。`isDynamicChannel` 当前仅覆盖 `mgtv:` 与 `cctv:cctv1` 至 `cctv:cctv17`，须在该规则同步纳入 `meiju:`；否则 `meiju:` 频道会落到 `StaticStreamResolver`。
- `StaticStreamResolver` 拒绝空 `streamUrl` 并返回 `UNSUPPORTED_SOURCE`，因此 `Channel.streamUrl` 保持空串的契约必须配合动态解析路由，不能只靠静态解析器。
- `rotateNode` 在 `StreamResolver` 中的既有语义是 403/401 时切换 CDN 节点，与 MGTV 的节点轮换相关；它不能靠简单重新请求 `hub/resolve` 赌服务端换序。须先定义独立的线路选择顺序、失败线路记忆与本地游标及并发安全策略，再决定如何对接 `rotateNode`。
- 线路选择复用 2.3 顺序：非签名组且合法 HTTPS 的 `cleanUrl`、`skipCleaner == true` 且校验通过的原始 `url`、清洗接口实测可原生直连时的 `/clean.m3u8` 结果；`smartUrl` 不接入。任何一步拿不到合法 m3u8 都返回解析失败，不做猜测拼接。
- `ResolvedStream` 输出 HLS MIME；Header 只带播放器页同源的 `Referer` 与 `Origin`，`allowedHeaderHosts` 收敛到聚合域与线路实际 Host 的窄集合；`expiresAtMs` 优先用服务端真实有效期字段，无显式字段时按实测窗口在[参数唯一权威表]({{< relref "/docs/reference/parameters" >}})登记保守短 TTL，并由 403/410 触发重解析，本页不重复数值。
- 解析接口的合法可用访问路径由 G3 双验证给出；未取得该路径时按第 7 节止损，不在领域层继续投入。

### 4.3 界面层

- 手机端 `ChannelCategoryPolicy.merge` 当前只收口央视、卫视芒果、其他三类，`meiju:` 频道会全部落进「其他」。影视内容需要独立大类并排在「其他」之前，这是用户可见的分类变更，按文档先行门禁单独过审。该分类收口变更同样仅适用于方案 A；若采用方案 B，由独立影视入口承载，不改动直播分类合并策略。
- 产品与领域模型二选一，属于待拍板项：
  - 方案 A（受控过渡）：兼容现有 `Channel` 模型，限定小规模范围（精选或单页）；选集沿用频道列表呈现，上下切台即上一集与下一集，`epgId` 为空时节目单区域自然隐藏。接受选集铺平污染频道列表、缺少点播进度、续播与自动连播语义的局限。
  - 方案 B（独立 VOD 模型，推荐用于大目录）：引入「作品 → 季 → 集」独立内容模型与入口，点击选集后复用现有 `StreamResolver` 与 Media3 管线。
- TV 端入口与点播播放交互边界（进度条、续播、切集）必须在进入实现设计前拍板；不提前改写双端现状文档。

## 5. 调研准入门禁

G1 至 G3 按先证伪或证实链路的顺序推进，G5 为产品拍板，全部闭合后才允许进入实现设计。本次 G1 与 G3 未通过并触发止损，G2、G4、G5 挂起；若日后重启，须先提供有效合法目标站并在真机常规网络复验 G3。

| 门禁 | 验证内容 | 可验收结果 | 当前状态 |
|---|---|---|---|
| G1 目标站身份与列表样本 | 确认 `meijutt.org` 当前有效可访问地址；若旧版确已停用，由用户给出替代目标站地址 | 取得现行列表页、分页规则、粗略目录规模、详情页与播放页样本 | 未通过（触发止损）：10 组变体全 404，无有效替代目标站；仅取得样本站 `xingfan.cc` 目录与播放页样本 |
| G2 模板与协议逐字段比对 | 对照目标站与 `xingfan.cc` 的页面结构、播放器内联对象、`apiOrigin`、`edgeSite` 与 URL 规则 | 明确两站能否共用同一解析器版本，差异逐条登记 | 因 G1/G3 止损而挂起 |
| G3 聚合接口与原生直连双验证 | 先取完整浏览器 HAR（从列表到起播并拉出多片 `.ts`），取得 `hub/resolve` 真实 JSON、非签名线路字段、海报 302 请求头及广告与弹幕配置；再在真机常规网络下，用无浏览器 Cookie 的原生客户端（`curl` 或 OkHttp）直接请求 `hub/resolve` 与 `cleanUrl` | 区分机房 IP 被拦与 Cloudflare 拦截所有非浏览器客户端，给出是否存在合法可用原生访问路径的结论 | 未通过（触发止损）：探测环境下 6 种原生/模拟请求持续 403 Managed Challenge，未取得真实 JSON 与合法原生路径；真实浏览器 HAR 与真机常规网络复测未执行 |
| G4 原生播放实测 | 选取一条具合法使用依据的非签名线路 | 完成 Media3 真机起播、`.ts` 分片 Header 与重定向行为、有效期窗口与 403/410 重解析验证，并核对海报真机加载 | 因 G1/G3 止损而挂起 |
| G5 产品与领域模型拍板 | 确定方案 A 与方案 B 的取舍、TV 端入口、点播交互边界 | 明确仅接游客态内容、广告策略与使用许可边界，形成可落入实现设计的结论 | 因 G1/G3 止损而挂起 |

> [!NOTE] 归属边界
> 分页失败回退、完整快照保护与本地缓存机制属于进入实现设计后的架构设计项，归第 4 节约束，不混入 G1 至 G5 的调研实证门禁。

## 6. 验证计划

1. JVM 单测只提交脱敏、裁剪后的最小合成 HTML/JSON 片段作为测试资源 fixture，覆盖内联播放器对象提取、游客载荷字段映射、线路白名单筛选、非 HTTPS 与签名组线路拒绝。
2. 原始 HAR 与完整抓取 HTML 仅留存 `.tmp/` 不入库；列表解析、分页与详情字段映射单测使用同一批最小合成 fixture，保证 CI 可离线稳定回归。
3. 真机复现聚合解析与清洗地址请求，记录挑战状态、Header、重定向与有效期；命令与日志标签按[命令契约]({{< relref "/docs/reference/commands" >}})登记，不在本页复制口径。
4. 播放回归覆盖原生 HLS 起播、连续播放、切集、解析失败与切线路；手机与电视双端各跑一轮。涉及控制条与入口改动的项标记为真机必验。
5. 编码阶段结束时跑全量 `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon`，并把类名、阈值与测试基线和实现文档双向核对。

## 7. 门禁与跟踪

- 当前状态：已止损（暂缓搁置，不进入实现设计）。G1（目标站 `meijutt.org` 不可用）与 G3（探测环境下 `hub/resolve` 持续 403 Managed Challenge）两条止损条件均已命中，停止在领域层、界面改造与 `app/` 上的投入。
- 跟踪 Issue：待登记；方向正式重启排期时补入[路线图]({{< relref "/docs/design/roadmap" >}})并关联该 Issue。
- 第 5 节 G1 至 G5 全部闭合且人工审核通过后，才写 `develop/data/` 实现设计与 `develop/ui/` 分类变更说明，并按文档先行门禁停下待审；在此之前不改 `app/` 源码。本次两条止损条件命中，不进入上述环节。
- 止损原则：优先推进 G1 至 G3 实证；若目标站不可用，或聚合接口对非浏览器原生客户端持续返回 403，则直接止损，不在领域与界面改造上继续投入。本次两条条件均成立，已执行止损。
- 重启前提：提供有效合法的目标站地址，并在真机常规网络与真实浏览器下复验 G3，重新裁决后方可解除止损。
- 参考站新证据交叉引用：参考站 `xingfan.cc` 样本在真机常规网络下的原生解析与起播证据，记录于[Meiju VOD 正式接入设计]({{< relref "/docs/design/meiju-vod-integration-design" >}})。该证据只更新 G3 的原生解析可达性判断；原目标站 `meijutt.org` 的身份与可达性、内容访问、播放使用与分发再传播三项授权，以及生产门禁仍未闭合，本页止损状态不变。参考站样本结论不外推到原目标站。
- 文档校验门禁：`node docs/scripts/check_docs.js` 只查静态规则，不能替代 Hugo 实际构建；补装 Hugo 并执行 `--check-public` 验证页面生成与 relref 列为待补门禁。
- 原始 HAR 与完整抓取 HTML 仅留存 `.tmp/`，不作为仓库 fixture 提交；JVM 单测只提交脱敏合成的最小片段。
