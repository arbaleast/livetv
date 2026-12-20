---
title: meiju 模板影视源接入可行性调研
linkTitle: meiju 影视源调研
description: 依据 xingfan.cc 抓包样本还原 meiju 模板影视源的目录、播放页、聚合解析与 m3u8 链路，给出分层可行性结论、接入草案与待补前置输入
weight: 32
---

本页判断把 meiju 模板影视源（目标站 `https://www.meijutt.org/dy/`，抓包样本站 `https://www.xingfan.cc/xijupian/gongfu2026/`）接入 LiveTV 的可行性。结论分四层：播放页到 m3u8 的链路有脚本证据，技术可行；目录抓取的页面结构与设备侧网络可达性尚缺实证，要先补样本才能进入实现设计。本页只记录调研结论与跟踪项，不改动现行功能说明，也不改动源码。

> [!IMPORTANT] 门禁状态
> 本页处于可行性调研阶段，跟踪 Issue 待登记。审核通过并补齐第 5 节前置输入后，才在[数据与领域层]({{< relref "/docs/develop/data/" >}})写实现设计，再进入编码；在此之前不改 `app/` 源码。

## 1. 证据来源与口径

| 来源 | 取得内容 | 用于判断 |
|---|---|---|
| 用户提供 HAR（`www.xingfan.cc_Archive [26-12-20 10-04-48].har`） | 1 个页面、9 条请求：详情页、播放页、播放器页各 1 条 HTML，6 条图片请求返回 302 | 目录到播放器的真实请求顺序与响应正文 |
| 抓包正文留存 | 详情页、播放页、播放器页三份 HTML 存于临时目录 `.tmp/har-recon/`，未入库 | 提取播放器参数、选集链接与播放器脚本 |
| 在线复核 | `https://www.meijutt.org/` 与 `https://www.meijutt.org/dy/` 均返回 HTTP 404；聚合解析接口返回 HTTP 403 与 `Just a moment...` | 目标站可达性与接口边缘挑战状态 |

> [!NOTE] 口径
> HAR 里没有 `back.playerla.com` 的请求记录。聚合解析接口的调用路径来自播放器页脚本静态代码，属于脚本推断，不是抓包实证；下文分层结论据此区分两类证据。

## 2. 链路还原

### 2.1 目录到播放页

| 步骤 | 抓包证据 | 产物 |
|---|---|---|
| 分类入口 | 详情页导航含电视剧、电影、动漫、综艺等栏目，子栏目示例为 `/xijupian/` | 分类路径与展示名 |
| 详情页 | 页面含简介、海报、追剧与收藏按钮，选集区给出链接 `/xijupian/gongfu2026/1-1.html`，脚本带 `data-id` 与 `data-cid` | 剧集元数据（编号、分类、海报）与选集链接 |
| 播放页 | 内联对象 `zanpiancms_player` 给出 `url`（聚合 id）、`name`（`juhe`）、`apiurl`（`//new.playerla.com/parse?id=`）；`guestPayload` 给出 `vod_id`、`sid`、`pid`、`title`、`part`、`pic`、`play_url`、`type` | 聚合 id 与可映射为领域频道的最小字段集 |

聚合 id 由播放页内联对象提供，样例值为 `CMjg0NjVfMG1hYw==`。同一页面的 `guestPayload` 说明游客态即可拿到完整元数据，样本里没有要求登录或会员。

### 2.2 播放页到 m3u8

```text
https://new.playerla.com/parse?id=<聚合 id>
  → 页面内嵌 cleanplay-player-config：apiOrigin = https://back.playerla.com，edgeSite = mjplay
  → GET https://back.playerla.com/s/mjplay/api/hub/resolve?id=<聚合 id>
  → 响应 episode.lines[]：url（原始片源）、cleanUrl（清洗后地址）、shortName / label、groupCode、skipCleaner
  → 播放地址取 cleanUrl；需要清洗时改用 /s/mjplay/api/clean.m3u8?url=<原始片源>
```

播放器脚本还暴露两个可选参数：`force_os=1` 请求海外线路，`smartUrl` 是服务端优选线路。客户端签名组包括 `xiguam3u8`、`modum3u8`、`bfzym3u8`、`dyttm3u8`、`qsvip`，配置为 `credentials: omit`；无浏览器脚本参与时，这些组的会话签名无法生成，只有不依赖签名的线路可被原生播放器直连。

### 2.3 线路字段与播放约束

| 字段 | 含义 | 接入取舍 |
|---|---|---|
| `cleanUrl` | 清洗后的 m3u8 地址 | 首选播放地址；非 HTTPS 或缺失时丢弃 |
| `url` | 原始片源地址 | 仅在本地清洗可用时作为 `clean.m3u8` 的输入 |
| `shortName` / `label` | 线路展示名 | 作为清晰度或线路标签，不进入频道名 |
| `groupCode` | 线路分组 | 用于识别签名组并过滤需客户端签名的线路 |
| `skipCleaner` | 是否跳过清洗 | 为 true 时直接用 `url`，但仍需校验协议与 Host |
| `smartUrl` | 服务端优选地址 | 桌面脚本按测速结果决定是否采用；原生端先不接，避免引入不可复现的测速逻辑 |

海报地址来自 `cdn.04pic.com`，样本中六张图片全部 302 跳到 `wework.qpic.cn`；这意味着列表与详情卡片要走允许重定向的加载路径，并核对目标 Host 的防盗链策略。

## 3. 分层可行性结论

| 层级 | 结论 | 依据 | 剩余风险 |
|---|---|---|---|
| 目录抓取 | 有条件可行 | 详情页与播放页结构明确，选集与元数据字段齐全 | 列表页结构、分页规则、目标站域名可达性未取证 |
| 聚合 id 提取 | 可行 | 播放页内联对象与游客载荷在抓包正文中直接可见 | 站点改版后内联对象名或字段可能变化，需要解析失败即降级 |
| 线路解析 | 可行但受限 | 播放器脚本给出完整请求路径与响应字段 | 解析接口从本环境返回边缘挑战；签名组线路无法直连 |
| 原生播放 | 可行 | 线路是标准 HLS，现有 Media3 管线支持 m3u8 | 需要实测清洗地址的 Header、重定向与有效期 |

## 4. 接入方案草案

### 4.1 数据层

- 新增与 `data/mgtv/` 平行的 `data/meiju/` 包，职责限定为站点配置读取、列表页抓取、详情与播放页解析、聚合线路解析、目录异步协调；不触碰播放内核与界面代码。
- 站点清单（域名、分类路径、模板选择器版本）落在配置资产中，源码不硬编码频道、播放地址或站点域名；新增站点只改配置。
- 频道 id 采用 `meiju:<siteKey>:<vodId>:<sid>:<pid>`，分类 id 采用 `meiju:<siteKey>:<category>`；`Channel.streamUrl` 保持空串，`logo` 取海报，`epgId` 留空，播放时动态解析。
- `CompositeCatalogCoordinator` 增加第三个来源槽位，空结果保留上一次有效快照，避免影视源失败清空央视或芒果频道；`LiveTvApplication` 注入第三个加载器。
- 列表页与详情页的解析写成纯 Kotlin 策略，输入是 HTML 字符串，便于用抓包正文做 JVM 单测，不依赖 Android 环境。

### 4.2 领域层

- 新增 `MeijuStreamResolver` 实现 `StreamResolver`，由 `RoutingStreamResolver` 按 `meiju:` 前缀路由；`isDynamicChannel` 必须同步纳入该前缀，否则播放页会按静态源处理并直接失败。
- `resolveWithOptions` 的 `rotateNode` 语义落地为“重新拉取解析结果并切到下一条可用线路”，与芒果源的节点轮换不是同一件事，实现设计要写清差异，避免复用时误判。
- `ResolvedStream` 输出 HLS MIME；Header 只带播放器页同源的 `Referer` 与 `Origin`，`allowedHeaderHosts` 收敛到聚合域与线路实际 Host 的窄集合；有效期先按保守短 TTL 处理，具体阈值登记到[参数唯一权威表]({{< relref "/docs/reference/parameters" >}})，本页不重复数值。
- 线路选择顺序固定为：HTTPS 且不属签名组的 `cleanUrl`、非跳清洗的原始地址、最后才考虑服务端优选地址；任何一步拿不到合法 m3u8 都返回解析失败，不做猜测拼接。

### 4.3 界面层

- 手机端 `ChannelCategoryPolicy.merge` 当前只收口央视、卫视芒果、其他三类，`meiju:` 频道会全部落进「其他」。影视内容需要独立大类并排在「其他」之前，这是用户可见的分类变更，按文档先行门禁单独过审。
- 选集沿用频道列表呈现，上下切台即上一集与下一集；简介与海报进入 `Channel.description` 与 `logo`；`epgId` 为空时节目单区域自然隐藏，不需要为影视源做 EPG 适配。
- TV 端复用现有频道抽屉与卡片，是否需要独立影视入口在审核时确定；不提前改写双端现状文档。

## 5. 待补前置输入与难点

| 序号 | 难点 | 需要的输入 |
|---|---|---|
| 1 | 目标站 `https://www.meijutt.org/dy/` 及其根路径在本环境均返回 404，无法确认现行域名或路径别名 | 用户确认可访问地址，或提供该站的完整抓包 |
| 2 | 列表页 HTML 与分页规则未取证，选择器只能靠模板惯例猜测 | 一份目标站列表页 HAR 或 HTML 样本 |
| 3 | 聚合解析接口从本环境返回 `Just a moment...` 边缘挑战，无法确认真机网络是否同样受限 | 真机或常规网络下的解析接口复现结果 |
| 4 | 客户端签名组线路在无浏览器脚本时不可直连，样本里没有出现可直连线路的实测流量 | 一条可直连线路的真机播放记录 |
| 5 | 海报 CDN 外链 302 到第三方图床，防盗链行为未知 | 卡片图片加载的实机截图与请求记录 |
| 6 | 会员线路与广告插入未在样本中出现，链路里也存在广告与弹幕配置 | 明确是否只接游客态内容，以及是否需要静音与广告策略 |

## 6. 验证计划

1. 用 HAR 正文写 JVM 单测：内联播放器对象提取、游客载荷字段映射、线路白名单筛选、非 HTTPS 与签名组线路拒绝。
2. 补齐目标站列表页与一条播放页的完整抓包，再写列表解析与分页单测，避免用猜测选择器落代码。
3. 真机复现聚合解析与清洗地址请求，记录挑战状态、Header、重定向与有效期；命令与日志标签按[命令契约]({{< relref "/docs/reference/commands" >}})登记，不在本页复制口径。
4. 播放回归覆盖原生 HLS 起播、连续播放、切集、解析失败与切线路；手机与电视双端各跑一轮。涉及控制条与入口改动的项标记为真机必验。
5. 编码阶段结束时跑全量 `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon`，并把类名、阈值与测试基线和实现文档双向核对。

## 7. 门禁与跟踪

- 跟踪 Issue：待登记；方向正式进入排期时补入[路线图]({{< relref "/docs/design/roadmap" >}})并关联该 Issue。
- 本页审核通过只代表可以补前置输入，不代表可以直接编码；第 5 节前四项有结论后，再写 `develop/data/` 实现设计与 `develop/ui/` 分类变更说明，并按文档先行门禁停下待审。
- 人工审核未通过前不改 `app/` 源码；抓包正文留存于临时目录，不作为仓库 fixture 提交。
