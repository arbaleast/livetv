---
title: ncat22 站点接入规格
linkTitle: ncat22 站点
description: 冻结 ncat22 站点的能力声明、端点配置、播放页解析、签名生命周期、安全边界、脱敏 Fixture 与站点单测规格
weight: 40
---

本页冻结 `ncat22` 站点的接入规格。公共分层、实体契约、请求策略与跨站启用边界以[VOD 多站架构设计]({{< relref "/docs/design/vod-multi-site-architecture" >}})为准，协议与内容模型以[VOD P1 接入协议]({{< relref "/docs/design/vod-p1-protocol" >}})和[VOD P2 内容模型与数据流设计]({{< relref "/docs/design/vod-p2-model-and-dataflow" >}})为准。本页只写站点事实、站点配置、适配契约与 Fixture/单测规格，不重复公共架构定义。

> [!NOTE]
> 本页实测链路摘要来自前期受控探针摘要，原件未入仓，落地前需以脱敏 Fixture 复核。

## 1. 站点概览、能力声明与启用开关

| 项 | 值 |
|---|---|
| `siteKey` | `ncat22` |
| 站点主机 | `www.ncat22.com` |
| 数据来源 | 站点 HTML 栏目与详情页，加播放页静态内联播放信息 |
| 播放载体 | HTTPS HLS（m3u8；签名查询参数与公网 IPv4 字面量 302） |

能力声明如下，字段语义遵循公共架构的 `VodSiteCapabilities`：

```text
VodSiteCapabilities:
  categories = true
  paging = false        # 单页能力；列表翻页规则未证实前不声明多页分页
  search = true
  detail = true
  detailSecondaryEpisodeFetch = false
  multiProvider = true
  lineSwitch = true
```

`paging = false` 表示当前站点只声明单页栏目能力，界面不暴露下一页入口。`detailSecondaryEpisodeFetch = false` 表示当前以详情页已返回的线路与选集为准；切换来源后是否需要二次取集列入待核实项。`multiProvider` 与 `lineSwitch` 表示同一作品存在多条来源线路并可切换。`search = true` 仅表示代码能力位已开启；搜索的 `t` token 提取与轮换策略仍待人工拍板，且尚未经过真机验收，不视为已验收能力。

`ncat22` 是第三方公开站点，本仓库不对其内容授权、播放使用、分发与再传播作保证。`VodSiteGate` 在当前生产装配中放行本站，同时作为上游改版、协议未实测或故障时的紧急停用开关（Kill Switch）：关闭时站点不进入注册表，不创建加载器与适配器，界面不显示入口；离线验证只使用脱敏 Fixture。本站的 `search = true` 已开启，但 `t` token 的提取与轮换未经过真机实测验证，真机实测后再决定保留或收为 `false`，不在未验证情况下对外承诺搜索稳定可用。

## 2. 端点配置与实测链路摘要

端点、栏目路径、播放页模板、搜索路径与请求头精确域名白名单由站点注册项外置持有；解析器和加载器只消费配置，不写死域名。

| 配置项 | 站点事实 |
|---|---|
| `baseUrl` | `https://www.ncat22.com` |
| 精确域名白名单 | `www.ncat22.com` |
| 栏目 | 电影 `/channel/1.html`；电视剧 `/channel/2.html`；动漫 `/channel/3.html` |
| 排除栏目 | `/channel/4.html` 实测 403，标记为不可用与排除项，不做硬编码绕过 |
| 详情 | `/detail/{vodId}.html` |
| 选集与播放页 | `/play/{vodId}-{sourceId}-{episodeId}.html` |
| 搜索 | `/search?k={kw}&t={token}`（代码能力位已开启；`t` token 轮换策略待拍板，真机未验收） |

### 2.1 详情、线路与选集

- 线路项选择器为 `a.source-item`，内部提供来源名称、线路子标签与集数三类节点（`label`、`sublabel`、`num`）。
- 选集项选择器为 `a.episode-item`，链接指向 `/play/{vodId}-{sourceId}-{episodeId}.html`。
- `sourceId` 与 `episodeId` 必须锚定播放页路径中的稳定字段或详情页条目的稳定属性；禁止使用列表下标、数组位置或展示序号。
- 同一作品存在多条来源时按实际条目返回，不得合并为同一 `sourceId`；不同来源的集数以各自列表为准，不补造缺失剧集。
- 缺失必需标题、详情链接或线路稳定标识时返回 `ContractMismatch(DETAIL, missingField)`，不以空字符串或默认值掩盖结构变化。

### 2.2 播放页静态内联信息

`/play/{vodId}-{sourceId}-{episodeId}.html` 的静态 HTML 含内联播放配置，其中 `playSource` 对象提供 `src` 与内容类型 `application/x-mpegURL`。适配器只做静态 HTML 解析，不执行页面脚本。

- `src` 必须是 HTTPS m3u8 地址并通过站点策略的 URL 安全校验，示例中的签名查询参数一律以 `<REDACTED>` 表示。
- 前期探针观察到的签名参数包括 `appId`、`sign`、`timestamp` 等；参数完整集合、有效期与重取键在 Fixture 复核时确认。
- 缺失 `playSource`、缺失 `src`、`src` 非 HTTPS 或非 m3u8 时返回 `ContractMismatch(PLAYBACK_PAGE, "playSource.src")`，不得尝试猜构造签名。
- `VodEpisodeRef.playPageUrl` 固定存放本站播放页 URL，禁止写入 m3u8 直链或签名地址。

### 2.3 取流特征

- m3u8 主地址为公网 IPv4 字面量或以公网主机提供的 HTTPS 地址；首个播放列表请求观察到 302 重定向到另一公网 IPv4 主机与端口。
- 重定向后的分片多使用相对路径并携带签名查询参数；相对 URI 按最终播放列表 URL 解析。
- 片单中观察到 `#EXT-X-DISCONTINUITY` 标记，解析与透传时必须保留其位置，不得丢弃或重排。
- 前期探针未观察到 `#EXT-X-KEY`；如 Fixture 复核出现加密标签，按公共契约报告不支持或来源不可播，不静默忽略。

## 3. 反调试、角色与地区校验不动点

站点页面含反调试风格脚本、混淆脚本，以及角色与地区校验相关的页面行为。本站接入的固定边界如下：

- 不执行页面 JavaScript，不打开 WebView，仅解析静态 HTML 与内联的 `playSource` 字段。
- 不实现、不复用也不文档化任何反调试、控制台检测、角色校验或地区校验的绕过方法。
- 上游返回地区或角色限制时按 `GeoOrRoleBlocked` 归类；该来源失败时交由既有线路切换与降级流程兜底，不伪造地区与角色信息重试。
- 站点请求头仅用于 `www.ncat22.com` 精确域名；不得因线路失败把整个站点误判为熔断，失败计数按公共架构分层独立统计。

## 4. 签名 URL 生命周期与安全边界

- 签名 `src` 与分片签名参数只存在于当次播放会话，不写入磁盘、历史、收藏或日志，不跨会话复用；续播仅保存 `VodEpisodeRef` 逻辑引用。
- 有效期取服务端显式到期字段与本地保守上限的较小值；本地保守上限由参数表冻结，核实前只使用短 TTL。
- 遇到 401、403 或过期判定时，按公共架构的重解析预算在预算内重取播放页一次；重取后仍失败按 `GeoOrRoleBlocked` 或 `HttpStatus(403, MEDIA)` 上报，不无限重试。
- TLS 或主机名校验失败归 `TlsOrSafetyReject`；HTTP 404 归 `HttpStatus(404, MEDIA)` 并作为线路失败，不触发签名重取。不得把证书错误或普通 404 误判为地区/角色拒绝。
- 每跳重定向、相对分片与相对路径资源都要重新执行 HTTPS 与地址安全校验；公网 IPv4 字面量在通过校验后允许，私网、环回、链路本地、组播与保留地址拒绝，拒绝前导零、十六进制与非四段数字型歧义 IP 表示。
- 无论 302 是否落到 IPv4 字面量，均保持原始主机名的 TLS 证书校验与 SNI，不以地址替换主机名。

## 5. 脱敏 Fixture、站点单测与待核实项

### 5.1 脱敏 Fixture 清单

| Fixture 名称 | 覆盖内容 |
|---|---|
| `channel_movie.html` | 电影栏目卡片与详情链接，单页无下一页入口 |
| `channel_tv.html` | 电视剧栏目结构 |
| `channel_anime.html` | 动漫栏目结构 |
| `channel_4_403.html` | 403 排除栏目响应，不进入可用栏目表 |
| `detail_sources.html` | `a.source-item` 的 `label`、`sublabel`、`num` 与选集链接 |
| `play_inline_source.html` | 静态内联 `playSource.src`，签名参数用 `<REDACTED>` 占位 |
| `play_missing_source.html` | 缺失 `playSource.src` 的契约错误路径 |
| `playlist_discontinuity.m3u8` | `#EXT-X-DISCONTINUITY` 保留与分片顺序 |
| `redirect_302_chain.txt` | 公网 IPv4 主机 302 到相对分片，签名参数占位 |
| `search_token.html` | `/search?k=&t=` 中的 `t` token 提取，值使用占位符 |
| `geo_or_role_blocked.html` | 地区或角色拒绝页面，不做任何绕过 |

### 5.2 站点单测用例

| 用例 | 验收点 |
|---|---|
| 内联播放信息提取 | 从静态 HTML 提取 `playSource.src`；缺失报 `ContractMismatch(PLAYBACK_PAGE, "playSource.src")` |
| `#EXT-X-DISCONTINUITY` 保留 | 解析与透传不丢失、不重排该标记 |
| 签名过期重取 | 401/403 触发播放页重取；预算耗尽仍失败时上报错误，不无限重试 |
| 公网 IPv4 字面量放行 | 通过 HTTPS、逐跳与地址安全校验的公网 IPv4 字面量可继续访问 |
| 私网与保留段拒绝 | 私网、环回、链路本地、组播、保留段与歧义 IPv4 表示被拒绝 |
| 错主机名有效证书拒绝 | 证书有效但主机名不匹配时经 `HostnameVerifier` 拒绝 |
| 302 逐跳校验 | 首跳与各重定向跳均重新校验；重定向到私网或 HTTP 被拒绝 |
| `t` token 提取 | 从搜索页提取 `t`；缺失按 `ContractMismatch` 处理，不构造默认 token |
| 单页能力 | `paging = false` 时不生成下一页请求，不把栏目页误判为多页 |
| 403 与 404 分类 | 签名 403 在重取后仍失败进入 403 分类；404 不进入签名重取 |
| 未知加密标记 | 观察到 `#EXT-X-KEY` 时不静默忽略，按契约异常或来源不可播处理 |

### 5.3 待核实项

| 事项 | 影响 |
|---|---|
| 栏目全表与其他 `/channel/N.html` 的可用性 | 决定栏目配置与排除项；`/channel/4.html` 的 403 原因待复核 |
| 列表翻页规则 | 当前只声明单页能力；复核后再决定 `paging` 是否升级 |
| 搜索 `t` token 的生成、轮换与复用规则 | 决定搜索请求策略与 token 失效处理 |
| 签名有效期窗口、`timestamp` 语义与重取键 | 决定保守 TTL、重取预算的 Fixture 断言 |
| 线路切换后的选集来源 | 决定 `detailSecondaryEpisodeFetch` 是否升级为可用能力 |
| `sourceId`、`episodeId` 的稳定字段确认 | 决定来源分组与选集 ID 生成规则 |
| `#EXT-X-KEY` 或加密变化 | 决定媒体解析是否需扩展或拒绝该来源 |
| 地区与角色校验的独立表现 | 决定 `GeoOrRoleBlocked` 与线路失败的分流 |
