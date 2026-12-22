---
title: VOD 多站架构与缓存
linkTitle: VOD 多站架构与缓存
description: 冻结 VOD 方案 B 从单站扩展到多站的站点注册表、Provider 分层、请求与 URL 安全策略、数据模型、缓存持久化与跨站验收边界
weight: 30
---

本页是 VOD 多站架构、内容模型、缓存与持久化的唯一真源，覆盖站点注册表、内容站点与 Playback Provider 分层、请求与 URL 安全、接入协议、播放会话、跨站匹配、自动择优、数据模型与存储缓存边界。站点事实、元数据路由与可用性治理见[VOD 多源治理与元数据规格]({{< relref "/docs/develop/data/vod-sources-and-governance" >}})，验证、Fixture 与真机验收见[VOD 多站验证与验收规格]({{< relref "/docs/develop/vod-verification" >}})，双端界面与交互见[VOD 双端界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})。

> [!IMPORTANT] 工程启用开关与安全边界
> `ikanbot`、`ncat22`、`pomo` 是第三方公开站点，本仓库不对其内容授权、播放使用、分发与再传播作保证。`VodSiteGate` 是工程启用开关，也是上游改版、协议未实测或故障时的紧急停用开关（Kill Switch）。当前生产装配放行 `ikanbot`、`ncat22` 与 `xingfan` 三个站点，`pomo` 默认关闭；`VodSiteRegistry.build` 默认使用 fail-closed 的 `VodSiteGate.Closed`。Stage C 区分本地回环与设备工程验收、真实外部站点协议实测两类工作：前者使用脱敏 Fixture、回环桩与设备能力，不依赖外部站点；后者逐站验证页面结构、签名与重定向、线路起播与故障转移，作为门禁启用的依据。所有接入不执行页面脚本、不打开 WebView，不绕过地区限制、角色校验、反调试或人机验证。

## 1. 目标、非目标与文档职责

### 1.1 目标

- 将单站点硬编码替换为不可变站点注册表，目录、详情、搜索与播放解析按 `siteKey` 选择实现。
- 内容站点与 Playback Provider 解耦：目录站点负责发现、基础元数据与选集；播放来源由 `providerId` 标识，同一作品可包含多个来源分组，同一来源可包含多条线路。
- 请求策略按用途拆分；站点请求头与播放期媒体头分离，媒体、签名 URL 与海报请求各自独立。
- 缓存与状态按 `siteKey`、`providerId` 与策略版本戳隔离，切换站点时取消在途请求，迟到响应不提交。
- 聚合来源匹配坚持拒绝优先：`AMBIGUOUS`、`INSUFFICIENT_METADATA`、`NOT_FOUND`、版本或季集冲突与未验证来源不进入自动池，不自动选首条，不自动起播。
- 在 `VodSiteGate` 放行的站点集合内，对通过严格 `EXACT_MATCH` 的同一作品、同一季、同一集执行跨站搜索合并、用户触发“立即播放”后的后台自动择优，以及播放期故障转移。

### 1.2 非目标

- 声明式规则 DSL、远端热更新引擎或脚本化站点适配层。
- WebView、站点 JavaScript 执行，以及依赖页面脚本的解析路径。
- 绕过反调试、地区校验、角色校验或人机验证。
- 未经 `EXACT_MATCH` 的跨站自动起播，`AMBIGUOUS` 或 `INSUFFICIENT_METADATA` 自动选首条，以及把孤儿或已下线来源仅凭片名静默替换为其他站点的同名内容。
- 网盘、磁力、DRM 与私有解密流；需要账号体系、Cookie 持久化或续期的登录态接入。

### 1.3 四个真源文档

| 文档 | 职责 |
|---|---|
| [VOD 多站架构与缓存]({{< relref "/docs/develop/data/vod-architecture-and-cache" >}})（本页） | 公共分层、身份模型、注册表与启用开关、请求安全、接入协议、错误与熔断、自动择优架构、数据模型与持久化边界 |
| [VOD 多源治理与元数据规格]({{< relref "/docs/develop/data/vod-sources-and-governance" >}}) | 默认三源顺序与后置开关、元数据提供方路由、站点事实与 Fixture 契约、搜索可播保证、可用性验证与策略隔离 |
| [VOD 多站验证与验收规格]({{< relref "/docs/develop/vod-verification" >}}) | 跨站守卫、自动择优验收、Fixture 清单、稳定性与失败动作映射、纯 JVM 矩阵、双端真机回归和验收退出条件 |
| [VOD 双端界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}}) | L1/L1.5/L2/L3 页面分层、手机与 TV 入口、分享播放壳、浮层与播控交互边界 |

### 1.4 超出当前公共契约的方向

| 方向 | 超出点 | 处理要求 |
|---|---|---|
| JS、人机验证与混淆加密 | 需要执行页面脚本或破解加密参数 | 单独评审，不在多站适配器中实现 |
| 网盘、磁力、DRM 与私有解密流 | 非标准 HTTP(S) 播放载体或私有版权保护封装 | 单独立项，不复用媒体 URL 安全策略 |
| 登录态与 Cookie | 需要账号体系、会话保存或续期 | 单独设计凭据存储与用户授权，不进入 VOD 会话缓存 |
| 未通过 `EXACT_MATCH` 的跨站选源 | 作品、季、集或版本身份未闭合 | 禁止自动起播；历史、收藏与续播中的孤儿归属不自动改变 |

## 2. 身份分层与核心实体

### 2.1 三层身份模型

多站接入区分三个稳定层级：Catalog Site 负责发现与浏览，Playback Provider 负责实际提供播放来源，Playback Line 是 Provider 在当次解析返回的一条可用流。三者不能用同一个字段表示。

| 概念 | 标识 | 生命周期 | 用途 |
|---|---|---|---|
| Catalog Site | `siteKey` | 长期稳定，注册表主键 | 目录、详情、搜索、缓存分区与站点切换 |
| Playback Provider | `providerId` | 长期稳定，来源级标识 | 来源分组、会话缓存维度、熔断与降级 |
| Playback Line | 无独立持久标识，仅当次解析候选 | 临时，随签名与解析结果变化 | 播放地址选择与故障切换 |

`siteKey` 与 `providerId` 不互为别名。同一站点可聚合多个 Provider，同一 Provider可在不同站点出现，适配器与策略仍按 `siteKey` 归一化。线路不是稳定身份，不得写入历史、收藏或续播快照。

### 2.2 实体与状态约束

`VodWorkSummary` 只承载列表卡片信息，不承载来源分组。`VodWorkDetail` 分离基础元数据与异步来源状态；结构化 `year`、`area`、`genres` 供聚合匹配使用。`VodSourceGroup` 由 `sourceId`、`providerId`、`displayName`、`availability` 与剧集列表组成；UI 与播控只消费来源分组，禁止从 `episode.sourceId` 反推或另建分组。`VodEpisode` 只保留标题、`VodEpisodeRef` 与排序键。

`VodEpisodeRef` 含 `siteKey`、`workId`、`providerId`、`sourceId`、`episodeId` 与可空 `playPageUrl: String?`。该引用是会话、选集、续播与日志的唯一逻辑引用；`playPageUrl` 只允许承载单集播放页 URL，禁止写入直链媒体地址或签名 URL。无单集播放页的站点通过 `resolvePlayback(ref)` 重取详情页或解析接口获得当次播放地址。

来源可用状态固定为四态：

| 状态 | 含义 | 约束 |
|---|---|---|
| `AVAILABLE` | 来源可解析，至少有一条可尝试线路 | 可进入播放 |
| `DEGRADED` | 部分条目不可解析但仍保留候选 | 允许展示与尝试，给出降级提示 |
| `UNAVAILABLE` | 当前不可用，保留分组与已取元数据 | 不允许自动播放 |
| `UNVERIFIED` | 来源尚未验证 | 不得当作可播放来源展示 |

身份规则要求 `sourceId` 与 `providerId` 锚定上游稳定字段，禁止使用列表下标、数组位置或展示序号。同一 `flag` 下的多条来源项保留为独立 `sourceId`，不得合并。不同来源的剧集数量按实际返回展示，禁止补造缺失剧集或把其他来源剧集填入缺集。

详情来源状态独立于基础元数据，禁止用空列表表达加载失败：

| 状态 | 含义 | 界面约束 |
|---|---|---|
| `Idle` | 尚未请求来源 | 不显示选集，“立即播放”禁用 |
| `Loading` | 来源请求进行中 | 基础元数据可先展示，“立即播放”禁用 |
| `Loaded(groups)` | 来源加载完成 | 至少一个分组为 `AVAILABLE` 或 `DEGRADED` 时“立即播放”可用 |
| `Ambiguous(candidates)` | 聚合来源存在多个候选 | 展示候选等待人工选择，“立即播放”禁用 |
| `NoMatch` | 聚合来源无可信匹配 | 不自动起播，显示无匹配提示 |
| `Failed(error)` | 来源加载失败 | 显示错误与重试入口 |

除 `Loaded(groups)` 且至少一个分组为 `AVAILABLE` 或 `DEGRADED` 外，“立即播放”一律禁用；禁用期间不得使用旧选集或默认来源回退起播。`Ambiguous(candidates)` 的候选对象只包含展示与消歧元数据，不得携带 `VodEpisodeRef` 或播放地址。“立即播放”主操作使用详情级默认引用，选集列表只维护自己的选中状态，两者不互相改写。

### 2.3 三个扩展点

1. **不透明分页游标与过滤参数**：分页字段统一为 `pageCursor: String?`，响应提供 `nextCursor: String?` 与 `hasMore: Boolean`，请求携带可选 `filterParams: Map<String, String>`。既有整数分页站点在适配器内部编码页码，不把整数假设扩散到控制器与归约器。
2. **结构化播放解析结果**：解析结果包含 `url`、`format` 或 `mimeType`、`ttlMillis` 与可选播放期媒体头字段。播放期媒体头按第 4.2 节单独约束；无单集播放页的引用通过 `resolvePlayback(ref)` 重取详情或解析接口。
3. **详情元数据与来源加载分离**：基础字段与来源状态通过独立请求加载；来源加载按站点、作品与世代取消，单个来源失败不拖垮首屏与其余来源，重复请求按作品与世代合并。

## 3. 注册表、能力位与站点开关

### 3.1 不可变注册表

`VodSiteRegistry` 是 `siteKey` 到 `VodSiteRegistration` 的不可变集合，在装配阶段一次性构造，运行时不做动态增删。注册项包含 `profile`、`catalogLoader`、`sourceAdapter`、可选 `searchAdapter`、`requestPolicy` 与 `capabilities`。

`VodSiteCapabilities` 声明 `categories`、`paging`、`search`、`detail`、`detailSecondaryEpisodeFetch`、`multiProvider` 与 `lineSwitch`。界面与加载器先读能力位，再决定按钮与入口；缺项时不显示入口，不做静默降级。

`VodSiteProfileValidator.Registry` 在启动装配期与单测守卫期校验解析版本、分页策略、媒体地址策略、请求头策略与图片地址策略。未注册的 `parserVersion` 或策略标识必须 fail-fast，禁止静默回退到星帆策略。

入口与准入检查读取 `VodSiteRegistry.enabledSites.isNotEmpty()`，据此判断是否可以展示 VOD 入口。

### 3.2 `VodSiteGate` 工程启用开关

`VodSiteGate` 以构建期或本地配置决定站点是否启用，并作为上游改版、协议未实测或故障时的紧急停用开关（Kill Switch）：

- `VodSiteGate.Closed` 是 fail-closed 默认实现，`VodSiteRegistry.build` 默认使用它。
- 当前生产装配 `VodHostWiring.productionSiteGate` 放行 `ikanbot`、`ncat22` 与 `xingfan`，`pomo` 默认关闭；主目录仍以 `xingfan` 为基线。
- 开关拒绝时，站点不进入 `enabledSites`，不创建加载器与适配器，界面不显示入口，直达路由不可进入；跨站搜索、候选准备与自动池均不包含该站点。
- 开关值在构建期或本地配置中确定并重新校验，不引入远端下发。测试通过替换 `VodSiteGate` 验证开启与关闭两条路径；关闭路径只允许脱敏 Fixture 离线验证。

### 3.3 退场与孤儿源

站点下线按固定顺序执行：关闭并移出注册表；清理策略标识与专用配置；通过零残留守卫确认无残留分支；历史、收藏与续播中的孤儿源显示“该来源已下线”，保留基础标题与封面。孤儿源不因自动择优改写归属，严禁仅凭片名静默跳到其他站点；用户需要时通过人工选择重新进入正常匹配流程。

## 4. 请求策略与安全边界

### 4.1 六类请求策略

站点请求按用途拆为六类独立策略，每类独立配置请求头、域名范围、重定向行为、超时与响应体上限。底层 HTTP 抽象同时支持 GET 与 POST。

| 类型 | 适用范围 | 策略要点 |
|---|---|---|
| Catalog | 栏目、分类、分页列表 | 站点请求头只发往精确域名白名单；校验响应契约 |
| Detail | 作品基础元数据 | 站点请求头限于详情站点域名；与来源加载分离；失败不覆盖基础字段 |
| Resolve API | 线路解析接口 | 站点请求头限于解析接口域名；逐字段校验响应；TTL 取显式字段与本地保守上限的较小值 |
| Playback Page | 播放页与内联签名数据 | 站点请求头限于播放页域名；不执行页面脚本；提取结构化结果 |
| Media | 播放地址、分片与加密密钥 | 严禁发送站点请求头；仅显式注册的 `xingfan` 兼容路径按 4.2 发送播放期媒体头；逐跳安全校验；禁止 HTTP 降级 |
| Poster | 海报图片 | 不继承站点请求头或播放期媒体头；独立图片策略与主机校验；失败降级占位图 |

### 4.2 站点请求头与播放期媒体头

站点请求头与播放期媒体头是两类不同请求头：

- **站点请求头**：访问目录、详情、解析接口、播放页与搜索时所需的 UA、Referer、鉴权头与站点自定义头。只在策略声明的精确域名白名单内发送，不使用通配符或后缀放行；严禁进入 Media 与 Poster 请求；跨主机重定向时清空并按新目标重新判定。
- **播放期媒体头**：仅为兼容既有 `xingfan` 路径的 `HeaderHostPolicy` 历史行为（播放期 `headers` 配合 `allowedHeaderHosts` 后缀白名单）保留，新站默认不发送。非空时仅包含媒体请求所需的非鉴权头，按 `allowedHeaderHosts` 逐跳过滤；跨主机重定向清空重新判定；不得写入磁盘、快照、历史、质量统计或日志；暂存于内存时仅限当次活跃会话，不得跨会话复用。只有显式注册的 `xingfan` 兼容路径可以开启，未注册站点不得启用，也不得由站点请求头自动派生播放期媒体头。

`VodSiteProfileValidator` 校验请求头策略标识存在；站点请求头的精确域名表不复用为媒体或海报请求头白名单。

### 4.3 URL 安全与媒体不变量

媒体请求不绑定易轮换 CDN Host 的固定白名单，安全边界由以下不变量保证：

- 强制 HTTPS，禁止从 HTTPS 降低到 HTTP。
- 逐跳解析重定向目标，限制跳转链长度；每一跳重新执行协议与地址安全校验。
- 拒绝私网、环回、链路本地、组播与保留地址。
- 公网 IPv4 字面量允许全球单播地址，拒绝 `0.0.0.0/8`、`10.0.0.0/8`、`100.64.0.0/10`、`127.0.0.0/8`、`169.254.0.0/16`、`172.16.0.0/12`、`192.0.0.0/24`、`192.0.2.0/24`、`192.168.0.0/16`、`198.18.0.0/15`、`198.51.100.0/24`、`203.0.113.0/24`、`224.0.0.0/4`、`240.0.0.0/4` 与广播地址；拒绝前导零、十六进制写法与非四段数字型主机的歧义表示。
- IPv6 拒绝 `::/128`、`::1/128`、`fc00::/7`、`fe80::/10`、`ff00::/8`、`2001:db8::/32`、`64:ff9b::/96`、`2002::/16`、`2001::/32` 等禁止段；`::ffff:0:0/96` 内嵌 IPv4 地址按内嵌 IPv4 规则检查。
- 拒绝 `userinfo@`；拒绝 `localhost` 与以 `.local` 结尾的主机名；拒绝空地址或未解析成功的相对地址。
- 媒体请求不携带站点请求头；既有 `xingfan` 兼容路径的播放期媒体头按 4.2 约束。测试注入的 loopback 放行只存在于测试构造，不适用于生产站点或新站策略。

候选在产出时与每跳重定向后各校验一次；`ScopedHeaderDataSourceFactory` 的逐跳过滤与 `VodRedirectGuard` 校验作为实现基础保留。

### 4.4 DNS 解析与建连 IP 绑定

`VodUrlSafetyPolicy` 只对字面量做校验，`URL.openConnection()` 在内部解析域名，存在 TOCTOU 与 DNS Rebinding 风险。统一 HTTP 客户端按以下顺序处理每次请求：

1. 对域名解析一次，校验全部返回地址；任一地址属于禁止范围则整体拒绝，不挑选可用地址继续。
2. 按已校验的 IP 建连，同时保持 TLS 主机名与 SNI 为原始域名，确保证书主机校验仍对原始域名执行。
3. IP 字面量跳过 DNS，直接按字面量规则校验。
4. 每一跳重定向重新解析、重新校验，不沿用上一跳的解析缓存；建连失败时返回错误，不在未校验情况下重解析重试。

在零新增 HTTP 依赖的前提下，DNS 绑定与 SNI/证书校验基于 JDK `Socket` 与 `SSLSocketFactory.createSocket(socket, originalHost, port, true)` 实现：解析并校验全部地址后对已校验 IP 建连，再以原始主机名继续 TLS 握手与证书校验。

JDK 裸 `SSLSocket` 不会自动做主机名校验：TLS 握手完成后必须显式调用 `HostnameVerifier.verify(originalHost, sslSocket.session)`，或在 API 24+ 同时设置 `SSLParameters.endpointIdentificationAlgorithm = "HTTPS"`；校验失败立即关闭 Socket，不得继续收发。

裸 `Socket` 上的 HTTP/1.1 实现须覆盖 `chunked` 解码、`gzip` 解压、`Range` 请求与 206 分段响应、连接与读取超时；这些 framing 与解压边界纳入共用客户端统一校验，不能把未解码或未校验的响应直接交给解析器。该契约适用于目录、详情、解析接口、播放页、媒体与海报全部请求。

### 4.5 签名 URL 生命周期

带签名的播放地址只属于单次会话：

- 不写入磁盘、历史或收藏，不跨会话复用；续播只保存逻辑引用 `VodEpisodeRef`。
- TTL 取服务端显式字段与本地保守上限的较小值；本地上限不超过实测有效期窗口。
- 遇到 401、403 或过期判定时，回到播放页或解析接口重新取数；重取次数受单次会话预算限制，仍失败按第 6.1 节错误枚举上报。
- 重取结果按会话世代提交，旧世代响应直接丢弃，不能覆盖新会话的播放地址。

## 5. 接入协议与播放会话

### 5.1 最小领域协议

`domain/vod/` 保持纯 Kotlin，零 Android 与 Media3 依赖。最小协议包含：

- `UrlSafetyState`：`VALIDATED_HTTPS` 与 `REJECTED`。
- `VodLineCandidate`：`url`、`priority`、可选播放期媒体头与 `allowedHeaderHosts`、`mimeType`、`urlSafety`。
- `VodResolvedSession`：`episodeRef`、候选列表、可选 `expiresAtMs` 与 `resolvedAtMs`。
- `VodResolveResult`：`Success(session)` 或 `Failure(error, message)`。
- `VodSourceAdapter.resolve(ref)` 与 `VodSourceResolver.resolve(ref, forceRefresh)`。

线路选择纯策略要求 `priority` 数值越大优先级越高，同优先级保持输入顺序；过滤 `urlSafety != VALIDATED_HTTPS` 的候选。经排序过滤后候选为空时，按 `UNSUPPORTED_SOURCE` 快速失败，不进入播放会话。聚合 ID 提取、清洗取舍与线路字段映射属于站点适配器内部实现，不进入通用协议。

### 5.2 播放器接入边界

`PlayerManager` 提供独立入口：

```kotlin
fun playVod(
    ref: VodEpisodeRef,
    resolver: VodSourceResolver,
    startPositionMs: Long? = null,
)
```

首次起播传 `forceRefresh = false`，读取解析缓存；播放期触发单次重解析时传 `forceRefresh = true`，由解析层主动失效并覆盖对应缓存键。两种路径都走现有解析执行器与世代校验链路，不在界面层或解析层各自发起请求。入口将 `VodResolvedSession` 映射为内部播放会话，复用会话应用到媒体源构建管线。

直播入口 `start(Channel?)`、`switchChannel(Channel)`、`RoutingStreamResolver` 与 `CompositeCatalogCoordinator` 不改；方案 B 的最小切层固定为“`PlayerManager` 独立 VOD 入口加 `domain/vod/` 纯协议”，不修改 `StreamResolver` 泛型。

Media3 底层错误策略按会话注入：直播保持默认快失败集合，VOD 注入包含 404 与 410 的快失败集合。401、403、429 已在应用层与 Media3 底层快速失败；VOD 的 404 首次即刻上抛到会话控制器并切线，直播的 404 仍按默认退避处理。`PlaybackErrorMapper` 对 HTTP 错误统一映射 `PlaybackError.HttpStatus(code)`。

VOD 模式区分 `LIVE` 与 `VOD`；正常 `STATE_ENDED` 不重试、不切线，不复用 4K 轮播的自动连播标记。切集、退出播放页与 `stop()` 递增会话世代并销毁旧控制器；同集切线或重解析递增加载世代，保留 `failedUrls` 与 `resumePositionMs`。

### 5.3 会话控制器与故障裁决

`VodSessionController` 是纯 Kotlin 类，每个 `playVod` 建一个实例，维护 `failedUrls`、候选游标、单次重解析预算与 `resumePositionMs`。`RetryPolicy` 只负责同一线路的退避阶梯与单线重试次数上限；候选游标、失败地址去重与终态裁决只由会话控制器负责。

| 错误类型 | 重解析 | 失败地址处理 | 线路切换 | 终态条件 |
|---|---|---|---|---|
| 401 / 403 / 410 | 预算内单次强制重解析，恢复后复位 | 记入 `failedUrls` | 重解析返回同一失败地址或失败时沿游标切下一未试线路 | 候选耗尽 |
| 404 | 不重解析 | 记入 `failedUrls` | 切下一未试线路 | 候选耗尽 |
| `SourceParsing` | 不重解析 | 按解析错误标记当前线路无效 | 沿游标尝试下一可用候选，不与 404 混淆 | 全部不可用 |
| 网络 / 超时 | 不重解析 | 记入 `failedUrls` | 同线按退避预算重连，预算耗尽后切下一未试线路 | 候选耗尽 |
| 429 | 不重解析、不消耗重解析预算 | 不记入永久失败集合 | 不切线 | 立即进入终态 |
| 正常结束 | 不重试 | 不涉及 | 不切线、不自动连播 | 播完终态 |

限流 429 的三项语义必须同时成立：当前请求终止；当前会话进入终态且不自动重试；线路不写入永久失败集合，用户后续主动重播可建立新会话重新尝试。续播位置只在当前线路进入就绪态或位置已推进时采样，避免连接阶段用零位置覆盖上次保存位置。起播位置口径为：首次进入与切到另一集传空位置从头播放；同集致命错误后手动重试与同集进程内恢复传上次记录的有效位置。未知时长不参与减法或上限夹紧，只有有效正时长才把越界位置夹到合法区间。

### 5.4 错误枚举与动作映射

结构化错误枚举用于 VOD 数据与播控，不把上游原始错误字符串透传界面。Stage 固定为 `CATALOG`、`DETAIL`、`RESOLVE`、`PLAYBACK_PAGE`、`MEDIA` 与 `POSTER`。

| 枚举 | 含义 | 统一动作与处理 |
|---|---|---|
| `NetworkUnavailable` | 无网络或连接失败 | `Retryable`；显示网络错误与重试 |
| `Timeout(stage)` | 指定阶段超时 | `Retryable`；单次超时波动不计入熔断 |
| `HttpStatus(code, stage)` | 指定阶段返回非 2xx | 按阶段选择重试、重新解析、切换来源或 `Unavailable` |
| `TlsOrSafetyReject(reason)` | TLS 失败或地址安全策略拒绝 | `Unavailable`；不重试 |
| `ContractMismatch(stage, missingField)` | 页面结构或响应缺少必需字段 | `Unavailable`；标记站点或来源契约异常，不静默补默认值 |
| `GeoOrRoleBlocked` | 上游地区或角色校验拒绝 | `Unavailable`；不重试、不提供绕过 |
| `SignedUrlExpired` | 签名地址过期或鉴权被拒 | 单次会话预算内先同源重取；预算耗尽后按自动池条件切换或交人工接管 |
| `AmbiguousMatch(candidateCount)` | 聚合匹配存在多个候选 | `ManualSelect`；展示候选，不自动起播 |
| `NoTrustedMatch` | 聚合来源没有可信匹配 | `ManualSelect`；不自动起播、不回退错源 |
| `EmptyPlayableSources` | 所有来源都没有可用线路 | `Unavailable`；保留元数据，显示暂无可播放线路 |

403 双义分类：阶段为 `MEDIA` 且请求地址为签名地址时，按 4.5 在重取预算内重取一次播放页或解析接口；重取后仍为 403 再判定 `GeoOrRoleBlocked` 或 `HttpStatus(403, MEDIA)`。其他阶段或非签名请求的 403 直接按 `HttpStatus(403, stage)` 或明确的 `GeoOrRoleBlocked` 归类，不得未经重取就把签名 403 直接归为地区封锁。

### 5.5 熔断与短期负缓存

熔断遵循三条约束：

- **前置错误分类**：无网络、本地 DNS 故障、请求取消与单次超时波动不计入失败率；只统计站点或来源实际返回的失败。
- **分层独立计数**：Catalog Site、Playback Provider 与签名会话分别计数，互不影响。
- **手动半开探测**：熔断状态只保存在内存，不持久化；打开后不自动恢复。用户主动重试或重新切回该站点触发一次半开探测，成功才关闭，失败重新打开。

自动池在候选进入前读取熔断状态：`OPEN`、`UNAVAILABLE`、`UNVERIFIED` 与已知 `GeoOrRoleBlocked` 候选先被剔除。短期负缓存由运行层维护，只驻留内存，以 `siteKey` 与稳定线路标识（不以完整签名 URL）为键，采用单调时钟 TTL 与固定容量；仅在重取后仍 403、404、410、契约解析失败、清单损坏或解码不可恢复时写入，无网、本地 DNS 故障、用户取消与瞬时超时不写入；用户手动重试、切回线路或 `invalidateSite(siteKey)` 时清除。具体 TTL 与容量以[参数唯一权威表]({{< relref "/docs/reference/parameters" >}})为准。

## 6. 跨站匹配、元数据衔接与自动择优

### 6.1 `VodWorkMatcher` 与 `VodCrossSiteMatcher` 分工

| 组件 | 输入与职责 | 不负责 |
|---|---|---|
| `VodWorkMatcher` | 规范化元数据作品（`VodCanonicalWork`）与站点候选的评分、片名/别名归一、年份容差、电影/剧集与季号否决、集数规模佐证、集号对齐，输出绑定判断与 `matchScore` | 不访问网络、不管理来源分组，不参与播放器会话 |
| `VodCrossSiteMatcher` | 对已进入当前放行站点集合的作品与剧集执行聚合匹配与自动池准入，决定 `EXACT_MATCH`、`AMBIGUOUS`、`NOT_FOUND`、`INSUFFICIENT_METADATA`，并执行媒体类型、季/集、版本/剪辑检查 | 不计算元数据绑定评分，不发起网络请求，不依赖海报与宣传标签选源 |

`VodWorkMatcher` 与 `VodCanonicalWork`、`VodSourceBinding` 目前是待实现的设计组件；当前源码只有 `VodCrossSiteMatcher` 等自动池组件。`VodWorkMatcher` 的评分与分季对齐用于元数据提供方到站点的逻辑绑定；`VodCrossSiteMatcher` 决定候选能否进入搜索合并卡片与自动播放池。两者共享拒绝优先原则，但各自输出不同层级的决策，禁止在站点适配器内复制匹配规则。

### 6.2 聚合匹配与拒绝优先

自动匹配的最小元数据门槛是“规范化片名 + 可信年份”，任一缺失判 `INSUFFICIENT_METADATA`。`area` 与 `genres` 只在存在时参与辅助消歧，不参与最小门槛；海报只作为人工核对信息，不参与自动匹配。匹配结果四态固定为 `EXACT_MATCH`、`AMBIGUOUS`、`NOT_FOUND` 与 `INSUFFICIENT_METADATA`。

只有 `EXACT_MATCH` 且通过媒体类型、季号、集号、版本与剪辑检查的候选可进入自动池；满足条件的不同站点或来源可同时进入候选池，由选择器择优。`AMBIGUOUS` 必须展示候选等待人工选择，绝不自动选首条；`NOT_FOUND` 与 `INSUFFICIENT_METADATA` 不进入自动池、不自动起播。版本标记覆盖“导演剪辑版”“加长版”“未删减”“抢先版”“TC”“特别篇”“OVA”“SP”与季数标记，候选之间存在版本或剪辑冲突时拒绝。

`#EXT-X-DISCONTINUITY` 按 RFC 8216 表示媒体片段不连续性，不得直接等价为广告贴片，也不得仅凭该标记大幅扣分；质量统计与选择器只把它作为媒体不连续提示，广告判定不进入自动择优算法。

### 6.3 严格字典序与质量证据

自动择优采用严格字典序：

```text
正确内容与安全 > 可靠起播 > 低首帧延迟（TTFF） > 稳定画质 > 纸面最高画质
```

- **正确内容与安全**是否决门槛：作品、年份、媒体类型、季/集与版本/剪辑不匹配的候选不进入自动池；TLS、地址安全、地区与角色限制不能用高画质或低延迟抵消。
- **可靠起播**包含历史成功率、熔断状态、来源可用性与准备状态；`OPEN`、`UNAVAILABLE`、`UNVERIFIED` 与已知 `GeoOrRoleBlocked` 在画质比较之前剔除。
- **低首帧延迟（TTFF）**以用户点击“立即播放”到首帧渲染衡量；`TTFB` 只表示 HTTP 或播放列表首字节时间，不能替代 `TTFF`。当前实现中 `ttfbMs` 暂为 `null`，不将 `loadEventInfo.loadDurationMs` 当作 TTFB，真实首字节待 `ScopedHeaderDataSourceFactory` / `TransferListener` 接入。TTFF 由播放页起播计时配合首帧回调上报；`VodPlaybackStatsTracker` 负责首帧状态、`isPlaying` 区间累计播放时长与首帧后重缓冲门禁，并配合 `VodPlayerActivity`、`VodPlaybackFailoverController` 完成 TTFF 记录。离线排除由 `ACCESS_NETWORK_STATE` 支撑，无网期间不把首帧后重缓冲计为来源劣迹。
- **稳定画质**以真实播放观测为准，包含成功率、重缓冲、TTFF，以及 Media3 `onVideoSizeChanged()` 与 `onVideoInputFormatChanged()` 暴露的实际分辨率、格式与码率；网页宣传标签只作为同一层级内的弱平局参考，不得覆盖实际观测。
- **纸面最高画质**优先级最低；没有真实观测或可靠历史支持的候选不得让当前稳定起播等待，也不得在稳定播放期触发主动切源。

`VodSourceQualityStore` 使用独立统计接口与持久化实现，记录维度固定为 `(siteKey, providerId)` 的聚合值，不按完整 URL 建表。统计至少包含实际起播成功率、重缓冲、TTFF、实际分辨率、格式与码率，并分开保存 TTFB 与 TTFF；应用时间衰减、最小样本门槛、容量上限与 schema 版本，schema 升版后不兼容统计整体失效并重建。无网、本地 DNS 故障与用户取消不降低来源健康分，也不计入熔断失败率。质量统计严禁持久化签名 URL、Token、Cookie、请求头、完整查询串或凭据。

### 6.4 组件职责与数据流

| 组件 | 层与形态 | 职责 | 明确不负责 |
|---|---|---|---|
| `VodCrossSiteMatcher` | 纯 Kotlin，`domain/vod` | 跨站作品与剧集身份匹配，执行媒体类型、季/集、版本/剪辑检查，唯一决定候选能否进入自动池 | 不发起网络请求，不创建播放器，不依据海报或宣传标签选源 |
| `VodAutoSourceSelector` | 纯 Kotlin，可注入假时钟单测 | 读取硬门禁、历史健康与准备状态，执行有界升级状态机并输出选择决策 | 不发起网络请求，不操作 ExoPlayer，不持久化签名 URL |
| `VodCandidatePreparationCoordinator` | 数据与编排层 | 解析候选、受限并发准备（默认 2 路，必要时第 3 路）、取消、全局准备截止时间、单次交接缓存 | 不创建多个真实播放会话，不替代匹配器，不绕过来源安全策略 |
| `VodPlaybackFailoverController` | `domain/vod/`，通过 `VodPlaybackSurface` 窄接口对接 `VodPlayerActivity` 与 `PlayerManager` | 采集 TTFF 与实际视频规格，执行播放期故障转移，判断时间轴能否续播，确保签名 401/403 的单次重取先于跨源转移 | 不改变匹配器准入，不因纸面画质在稳定播放期切源，不伪造时间轴证据 |
| `VodSourceQualityStore` | 独立统计接口与持久化实现 | 保存 `(siteKey, providerId)` 聚合统计，提供时间衰减、最小样本门槛、容量上限与 schema 升版 | 不保存签名 URL、Token、完整查询串、Cookie、请求头或凭据 |

数据流为：`VodCrossSiteMatcher` 生成自动池，`VodAutoSourceSelector` 读取 `VodSourceQualityStore` 与熔断、可用性状态并输出决策，`VodCandidatePreparationCoordinator` 在并发与截止时间内准备候选，`VodPlaybackFailoverController` 通过 `VodPlaybackSurface` 消费准备结果并在播放期故障转移；实际 TTFF 与视频规格回写质量统计。

### 6.5 Fast Start, Bounded Quality Upgrade

- 最大额外画质升级预算为 500 ms：这是候选已就绪后，为更高画质候选额外等待的上限，不是强制等待，也不是完整起播时间。全局候选准备截止时间独立设置，由协调器约束解析、候选准备与取消。
- 默认并发为 2 路，确有必要时扩展到第 3 路；准备器只处理已进入自动池且被选择器选中的候选项。
- 冷启动以 `sampleCount < minSamples` 判定，没有历史画质证据时不假定来源画质，先通即播并在播放期学习。
- 候选有可靠历史且达到稳定基线时立即起播，零额外等待；只有当前候选明显低于基线且存在来自真实观测的高置信度更高画质候选正在准备时才最多等待 500 ms；到期立即用当前最优候选起播，迟到候选不得阻塞首帧，也不得在稳定播放期仅因画质更高主动切源。
- 全局截止时间到期后只使用已就绪候选，取消未完成准备；没有可用候选时按来源状态与错误枚举处理，不伪造来源。

### 6.6 防双请求与 one-shot 交接

- 严禁创建多个真实 ExoPlayer 播放会话抢首帧；自动择优只允许一个活跃播放器会话，其他候选仅在控制面准备。
- 如预读 HLS 清单，清单只存在于内存，携带 `generation`，单次消费后立即删除；交接给 Media3 时保留重定向后的最终 playlist URI，保证相对 TS、`enc.key` 等资源按正确基址解析，并防止签名 URL 被重复消费。
- 未采用预读清单时，只允许并发控制面解析，不为探测画质或验证候选额外触发媒体请求。
- 旧世代、已取消或不在自动池内的准备结果不得进入交接缓存，也不得回调播放器。
- 当前 `VodPlayerActivity` 的初始 `playVod` 先于 `configureVodOneShot` 与 `prepareAutoSource`，因此首帧起播暂不消费 one-shot；后续同源重取、切线或预读完成后的播放请求才会消费。该时序列为真机实测可评估项，不视为 one-shot 已覆盖首帧。

### 6.7 播放期故障转移与时间轴证据

稳定播放期间禁止因发现纸面画质更高的备用线路而主动切源。自动故障转移只在确认不可恢复的 HTTP 或网络错误、连续加载超时、持续严重重缓冲或播放器持续故障时触发，阈值由配置固定并以假时钟与错误注入验证。

故障处理顺序为：当前签名源出现 401 或 403 时先在同一来源重取一次（`reResolveBudget = 1`），重取成功继续当前会话，预算耗尽后才允许跨源故障转移；跨源目标只在 `VodSiteGate` 放行且通过 `EXACT_MATCH` 的自动池内选择；切换前取消旧候选准备与旧世代回调，旧世代响应到达后直接丢弃；没有符合条件的候选时按错误枚举上报并保留人工接管入口。

跨源续播不能只靠总时长 `±15s` 接近作为充分证明，必须同时满足：同作品、同季、同集身份一致并通过版本/剪辑检查；新来源总时长在预设容差内；目标续播位置未超过新资源有效时长；新来源在目标位置附近能够正常加载。当前 `VodPlayerActivity` 组装跨源故障转移上下文时将 `timelineEvidenceVerified` 保守置为 `false`；取得真实时间轴验证证据前不静默 seek，证据不足时从头起播并提示用户或交由人工决定。同源重取沿用会话身份与时间轴，跨源转移重新建立证据；续播成功给出非阻塞轻提示。

## 7. 内容模型、缓存隔离与持久化边界

目录、分类、滚动位置与加载状态按 `siteKey` 分区；切换站点时取消上一站在途请求，迟到响应按世代丢弃。会话与播放缓存键至少包含 `(siteKey, workId, providerId, sourceId, episodeId)`，并携带策略版本戳；`parserVersion`、`pagingStrategyId`、`mediaUrlPolicyId`、`headerPolicyId` 任一变化时相关缓存整体失效。`invalidateSite(siteKey)` 只清理指定站点的目录、详情与会话缓存，并递增该站点世代；全局清空只用于内存紧张场景，不动随包配置。`VodCatalogSnapshotStore` 读取到旧 schema 版本直接丢弃，不迁移，也不把旧 `Int` 页码解释为游标。

### 7.1 概念六层与 V1 实体

| 概念层 | 职责 | 第一版实体 | 取舍 |
|---|---|---|---|
| 站点 | 版本化配置、策略 ID 与能力位 | `VodSiteProfile` | 随包只读；schema、parserVersion、策略 ID 校验失败即拒绝加载 |
| 分类 | 目录入口与分页归属 | `VodCategory` | 与直播 `ChannelCategory` 分离 |
| 影视条目 | 列表卡片与详情基础信息 | `VodWorkSummary`、`VodWorkDetail` | 列表与详情分离；详情基础元数据与来源状态分离 |
| 剧集 | 单集展示与稳定引用 | `VodEpisode` | 只持有标题与 `VodEpisodeRef` |
| 播放来源分组 | 聚合来源与可用性 | `VodSourceGroup` | 供详情呈现与立即播放判定 |
| 播放线路 | 候选地址、优先级与安全结论 | `VodLineCandidate`、`VodResolvedSession` | 瞬态对象，不建持久化实体，不落盘 |

第一版纯 Kotlin 字段契约只保留通用语义，不写站点私有字段：

```kotlin
data class VodSiteProfile(
    val schemaVersion: Int,
    val siteKey: String,
    val normalizedHost: String,
    val parserVersion: String,
    val categories: List<VodCategory>,
    val pagingStrategyId: String,
    val mediaUrlPolicyId: String,
    val headerPolicyId: String,
    val imageUrlPolicyId: String,
)

data class VodCategory(
    val siteKey: String,
    val categoryId: String,
    val name: String,
)

data class VodWorkSummary(
    val siteKey: String,
    val workId: String,
    val categoryId: String,
    val title: String,
    val posterUrl: String,
    val detailPageUrl: String,
    val badgeText: String = "",
    val subtitle: String = "",
    val year: Int? = null,
    val area: String? = null,
    val genres: List<String> = emptyList(),
)

data class VodWorkDetail(
    val siteKey: String,
    val workId: String,
    val title: String,
    val posterUrl: String,
    val synopsis: String,
    val episodes: List<VodEpisode>,
    val metaTags: List<String> = emptyList(),
    val sourceNames: Map<String, String> = emptyMap(),
    val year: Int? = null,
    val area: String? = null,
    val genres: List<String> = emptyList(),
    val sourcesState: VodAsyncSourcesState = VodAsyncSourcesState.Idle,
)
```

`VodWorkDetail.sourcesState` 是选集与来源状态的单一事实源；`episodes` 与 `sourceNames` 只为既有单站调用兼容保留，界面不得从这两个字段另建第二套来源事实。列表卡片与详情容器的 `posterUrl` 各自独立缓存，海报加载失败降级占位，不阻塞焦点与滚动。`badgeText`、`subtitle`、`metaTags` 是可选弱化元信息，不拼接进纯片名 `title`。

`VodSiteProfile.normalizedHost` 是兼容读取的规范化基础域名，只用于配置身份说明；地址安全仍以 `mediaUrlPolicyId`、`headerPolicyId` 与 `imageUrlPolicyId` 为准，不得把 `normalizedHost` 当作 URL 校验替代或唯一域名白名单。`siteKey`、`parserVersion` 与四类策略 ID 的校验失败按 fail-fast 处理。

`VodEpisodeRef` 是进程内定位播放入口的稳定引用，字段顺序为 `siteKey`、`workId`、`sourceId`、`episodeId`、`playPageUrl`、`providerId`。`playPageUrl: String?` 非空时只允许单集播放页 URL；`null` 表示该来源没有单集播放页，由 `resolvePlayback(ref)` 重取详情或解析接口获得播放地址；禁止写入 `.m3u8`、签名地址或带 Token 的查询串。`providerId` 追加在末尾并带默认值，兼容既有调用与续播定位。同一来源的剧集按 `VodEpisodeOrdering.sorted` 排序：全部条目有 `sortKey` 时按升序稳定排列，任一条目为空时整批保留源站顺序；输出 `VodEpisode` 不携带 `sortKey`。来源四态与详情异步状态沿用第 2.2 节契约，不重复维护第二套枚举。

仅作导航或页面预览的分组不是播放来源，解析器不得将其提升为选集或立即播放默认来源。页面把导航区与来源区混排时，解析结果必须保留来源边界并按真实来源编号区分；无法确认来源身份时返回 `Failed` 或 `Ambiguous`，不得伪造来源或把空分组当作可播放来源。

### 7.2 单次请求结果与目录快照

`VodLoadError` 提供 `NETWORK`、`TIMEOUT`、`PARSE`、`UPSTREAM` 四类目录加载错误，与播放解析的 `StreamResolveError` 分开。单次请求结果不直接等于目录当前快照：

```kotlin
enum class VodLoadError { NETWORK, TIMEOUT, PARSE, UPSTREAM }

sealed interface VodPageResult {
    data class Success(
        val page: Int,
        val works: List<VodWorkSummary>,
        val hasMore: Boolean,
    ) : VodPageResult

    data class PageError(
        val page: Int,
        val error: VodLoadError,
    ) : VodPageResult
}

sealed interface VodDetailResult {
    data class Success(val detail: VodWorkDetail) : VodDetailResult
    data class Failure(val error: VodLoadError) : VodDetailResult
}

sealed interface VodSearchPageResult {
    data class Success(
        val page: Int,
        val works: List<VodWorkSummary>,
        val hasMore: Boolean,
        val totalCount: Int? = null,
    ) : VodSearchPageResult

    data class PageError(
        val page: Int,
        val error: VodLoadError,
    ) : VodSearchPageResult
}
```

`VodCatalogSnapshot` 由目录协调器维护，包含 `siteKey`、`categoryId`、`loadedPages`、`orderedWorks`、`hasMore`、`failedPages` 与 `loadGeneration`。分页状态规则固定为：

- `page == 1` 返回 `Success` 且 `works` 为空、`hasMore == false`，才进入真正的空目录态。
- 任一 `Success` 且 `hasMore == false`（包括 `page > 1` 返回空列表）标记到达末页，保留全部已加载页。
- 单页 `PageError` 只记录失败页码，绝不覆盖或清空既有有效页快照。
- 协调器按 `siteKey + workId` 去重并保序；`loadedPages` 累加成功页，`failedPages` 记录失败页，分类切换或刷新递增 `loadGeneration`。
- 空白关键词在网络前拦截；搜索第 1 页空结果进入空态；第 2 页以后失败保留既有结果并允许尾部局部重试；更换关键词递增搜索世代，旧回包不得污染当前列表。
- `totalCount` 仅在上游页面提供时透出，缺失时保持可空，不推测总数。

第一版分页仍使用整数 `page`；跨站与未来游标契约通过 `pageCursor: String?`、`nextCursor: String?` 等扩展点演进，不在当前版本提前引入不透明游标，也不把旧快照的整数页码解释成游标。

### 7.3 三级懒加载、去重与请求预算

| 级别 | 触发时机 | 输入 | 输出与缓存 | 世代边界 |
|---|---|---|---|---|
| L1 分类与分页 | 打开分类、翻页、刷新 | `siteKey`、`categoryId`、`page` | `VodPageResult`；目录快照 | 分类加载世代；切分类或刷新递增 |
| L1.5 站内搜索与分页 | 提交关键词、结果翻页 | `siteKey`、规范化 `query`、`page` | `VodSearchPageResult`；跨站搜索时按站点合并 | 搜索加载世代；换关键词或重新搜索递增 |
| L2 作品详情与选集 | 打开作品、跨站搜索合并、进入选源 | 规范化作品或 `siteKey + workId` | `VodWorkDetail` + `VodAsyncSourcesState` | 详情请求世代；快速切换作品递增 |
| L3 播放会话解析 | 用户点击剧集或“立即播放” | `VodEpisodeRef`、`VodSourceResolver` | `VodResolveResult` → `VodResolvedSession` | 会话世代与加载世代双层隔离 |

L1 与 L1.5 不在列表阶段预抓详情或播放地址；L2 才触发详情与来源加载；L3 才解析线路。L1 读取顺序为门禁拦截 → 内存短 TTL → 磁盘快照兜底 → 网络；快照命中只用于立即展示，后台刷新递增世代并覆盖旧结果；手动刷新绕过旧快照。L2 失败不覆盖既有有效详情，L3 过期结果不提交到当前会话。

列表页只消费 `VodWorkSummary`，以 `detailPageUrl` 显式进入详情，不靠 `workId` 拼路径；海报与列表文字独立加载与降级。详情页先展示基础元数据，再按来源状态流式呈现选集、来源抽屉与“立即播放”；来源加载中或失败时保留基础信息，禁用立即播放，不显示空选集成功态。播放页本身不驱动重解析、切线或跨源回退，状态由播放会话控制器与播放器事件归约后呈现。所有页面切换与异步回包按世代提交，旧世代成功、失败、进度与海报回调均不得覆盖当前页面。

- 跨页去重键为 `siteKey + workId`，保留首次出现顺序；同分类同页的在途请求复用在途回调，不重复发起。
- 单分类最大内存页数与单次刷新请求预算以[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})为准；超限先淘汰最旧页，再允许新页进入。
- 请求身份：L1 为 `siteKey + categoryId + page`，L1.5 为 `siteKey + query + page`，L2 为 `siteKey + workId`，L3 为 `VodEpisodeRef`；各自维护独立世代。
- 旧世代请求可以取消，也可以自然结束，但过期结果绝不能写入当前界面、快照或播放会话。

### 7.4 规范化实体与元数据绑定

> [!NOTE]
> 当前源码没有实现 `VodCanonicalWork`、`VodSourceBinding`、`VodWorkMatcher` 及 TMDB/豆瓣发现层，以下为规范化实体与元数据绑定的设计契约；现行站点候选匹配由 `VodCrossSiteMatcher` 承担。

元数据提供层的三级路由、TMDB 与豆瓣契约、请求头隔离与熔断规则以[VOD 多源治理与元数据规格]({{< relref "/docs/develop/data/vod-sources-and-governance" >}})为唯一权威。本页只定义其输出必须满足的规范化实体；发现层不解析流媒体地址、不管理播放器会话、不向媒体分片注入请求头，底层播控层也不反向主导全局片库编目。

规范化 `VodCanonicalWork` 包含 `provider`（`TMDB`、`DOUBAN` 或 `DIRECT`）、`canonicalId`、`mediaType`、`title`、`originalTitle`、`aliases`、`year`、`seasonNumber`、`episodeCount`、`area`、`genres`、`synopsis`、`posterUrl` 与 `rating`。`VodSourceBinding` 只保存 `canonicalKey`、`siteKey`、`workId`、`seasonNumber`、`matchScore`、`matchStatus`、`verifiedAtMs` 与 `isManualOverride` 等无凭据逻辑字段；绑定缓存不得写入 `.m3u8`、`.mp4`、签名 URL、临时 Token、Cookie 或播放期请求头。两层实体都不保存原始 HTML、完整查询串或响应原文。

`VodWorkMatcher` 位于 `domain/vod/`，以确定性评分判断候选是否可自动绑定：规范化片名与别名（全半角折叠、空白收敛、去标点与清晰度角标）、年份精确匹配或首播 1 年容差、媒体类型与季号硬否决、集数规模佐证，输出 `EXACT_MATCH`、`AMBIGUOUS`、`NOT_FOUND` 或 `INSUFFICIENT_METADATA`。只有达到精确阈值且最高分显著领先次高分时才允许自动绑定；主名与别名均不匹配判 `NOT_FOUND`，媒体类型或季号冲突直接否决，年份差超容差或候选总集数明显超出规范全集时不得判 `EXACT_MATCH`。

详情按需加载时先复用有效 `VodSourceBinding`；未命中时按放行站点顺序触发候选匹配，并遵守作品与分季世代隔离。`AMBIGUOUS`、`NOT_FOUND` 或用户发现错片时展示手动纠偏候选；用户确认后的绑定以 `isManualOverride = true` 保存并优先复用，清除后重新匹配。`VodSourceBinding` 只保存逻辑键，绑定失效或站点下线时忽略并重匹配；禁止保存任何播放地址、签名 URL、Token、Cookie 或请求头。

### 7.5 存储缓存与持久化总表

下表与[数据架构存储边界总表]({{< relref "/docs/develop/data#storage-boundary-table" >}})保持一致；归属类在 `data/vod/`，不与直播 `StreamRefreshCoordinator`、`ChannelCatalogStore` 或 `domain/live` 互读。

| VOD 数据 | 进程内存态 | 磁盘态 | 归属类 | 重启后 | 生命周期与清理 |
|---|---|---|---|---|---|
| 站点配置 | 注册表与解析后的 `VodSiteProfile` | 随包 assets，只读 | 配置加载器 | 重读随包配置 | schema、parser、策略 ID 校验失败拒绝加载 |
| 分页列表快照 | 按站点与分类分页缓存 | 第 1 页轻量兜底快照 | 目录缓存协调器 / 快照存储 | 仅兜底快照保留 | 超页数或 TTL 淘汰；`invalidateSite` 只清目标站点 |
| 海报字节与位图 | 解码位图内存 LRU | 私有缓存目录海报字节 | 海报缓存 | 保留，系统清缓存后重建 | 内存按 LRU 淘汰，磁盘按写入时间与 TTL 淘汰；失败回源有冷却 |
| 作品详情 | `siteKey + workId` 对应 `VodWorkDetail` | 无 | 详情缓存协调器 | 不保留 | TTL 淘汰；失败不覆盖既有详情 |
| 播放会话缓存 | 按稳定 `VodEpisodeRef` 键的 `VodResolvedSession` | 无 | 会话缓存 / 解析器 | 不保留 | `forceRefresh` 主动失效；TTL 按本地单调时钟；容量有界 |
| 搜索历史 | 最近搜索关键词 | 独立轻量本地偏好存储 | `VodSearchHistoryStore` | 保留 | 规范化去重、最新置顶、条数上限、单条删除与清空；不保存 URL 或播放定位 |
| 源质量统计 | `(siteKey, providerId)` 聚合统计 | 私有目录 JSON 快照 | `FileVodSourceQualityStore` | 保留（schema 兼容时） | TTL / 样本门槛 / 容量上限；schema 升版整体清除；拒绝 URL、Token、Cookie、查询串 |
| 一次性预读清单 | `VodOneShotManifestHandoff` 内存单次槽 | 无 | 会话编排 | 不保留 | 按世代写入、单次消费、覆盖或取消即清除 |
| 负缓存 / 熔断状态 | `VodLineNegativeCache`、熔断器 | 无 | 数据层运行态 | 不保留 | 单调时钟 TTL、容量上限、`invalidateSite` 清除；无网与取消不写入 |
| 续播、收藏与观看历史 | 第一版无持久库 | 无 | 后续能力 | 不保留 | 只约定稳定逻辑定位键，不提前建表 |
| 规范化实体与元数据绑定 | 纯内存设计模型，当前未实现 | 无持久库 | 后续发现层 | 不保留 | 只存逻辑键；不得写媒体地址、签名 URL、Token 或请求头 |
| 作品详情来源状态 | `VodAsyncSourcesState` 随详情对象 | 无 | 详情缓存协调器 | 不保留 | 与基础元数据分离；失败不覆盖有效详情，异常状态不伪装成功 |

### 7.6 禁止落盘、失败自愈与缓存并发

解析后的线路地址、`VodResolvedSession`、签名 URL、临时 Token、Cookie、请求头与原始 HTML 一律不得写入磁盘、搜索历史、绑定缓存或质量统计。播放定位只保存逻辑 `VodEpisodeRef`，不保存带签名的播放地址。任何目录快照不得保存原始 HTML，只保存作品摘要轻量字段、页码与写入时间戳。

海报缓存以规范化 `posterUrl` 的摘要作为文件名，只保存图片原始字节；写盘采用临时文件写完再原子改名，写入失败不留半截文件。海报地址在通过独立图片策略校验后才写入缓存；`403`、`410`、超时、解码失败或防盗链一律清条目、回源并显示统一占位图。内存 LRU 容量、磁盘容量、TTL 与回源冷却值以[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})为准，不在本文重复。

L1 兜底快照只保存第 1 页摘要，文件损坏、schema 不符或过期时删除并降级为普通加载，不抛异常到界面。手动刷新与后台刷新递增 `generation`，绕过旧快照并以新结果覆盖内存与磁盘；旧世代响应不写缓存。无已启用站点或门禁关闭时不创建缓存对象、不读写缓存目录。

会话缓存协调器只在内部缓存结构上持有细粒度私有锁，采用三阶段：锁内读取并记录失效代次；锁外执行网络解析；锁内比对代次且校验未过期后才写回。按站点失效、全局清空与容量查询使用同一把锁，但网络解析期间不持锁。这样单集慢解析不阻塞其他剧集、失效与清空；在途期间发生失效或清空时递增代次，旧解析结果写回时被丢弃。服务端有效期折算到本地单调时钟后与本地 TTL 取较小值；折算后已经过期的结果不写缓存。

目录页合并、搜索分页合并与会话缓存均须受容量与 TTL 约束：超限先淘汰最旧或最久未使用条目，过期按单调时钟回收；按站点失效只影响目标站点，不误清其他站点与活跃详情世代。`VodCatalogSnapshot` 与 `VodResolvedSession` 的世代校验覆盖解析回包、播放器状态、错误与首帧回调，不能只拦解析回包。

### 7.7 包边界与模型纯 JVM 验收矩阵

| 包 | 职责 | 依赖边界 |
|---|---|---|
| `domain/vod/` | 纯 Kotlin 模型、协议、匹配器、纯 UI 归约、解析契约 | 零 `android.*`、`androidx.*`、`org.json`、Media3 |
| `data/vod/` | 配置加载、HTTP 请求、适配器、缓存与持久化实现 | 依赖 `domain/vod/`，网络与 Android 框架代码只在此层 |
| `ui/vod/` | Activity、Fragment、ViewModel 与界面绑定 | 依赖 data/domain；不在领域层反向引用 UI |

`domain/vod/ui/` 只是纯状态归约辅助，不承载第二套播放会话状态；会话世代、线路游标、重解析预算与播放器生命周期仍归本页第 5 节的播放会话控制。VOD 目录走独立协调链路，`Channel`、`ChannelCategory`、`CompositeCatalogCoordinator`、`ChannelCatalogMerger` 与 `RoutingStreamResolver.isDynamicChannel` 不接受 VOD 实体，也不被 VOD 修改。

以下用例全部使用脱敏合成 Fixture 与假时钟，不发起真实网络请求；实现变化后以 `testDebugUnitTest --offline` 与全量门禁复核。元数据路由、站点门禁与跨站系统的统一验收矩阵见[VOD 多站验证与验收规格]({{< relref "/docs/develop/vod-verification" >}})，本页不重复列出。

| 序号 | 用例主题 | 核心断言 |
|---|---|---|
| 1 | `VodWorkMatcher` | 精确匹配、年份容差、类型 / 季号否决、多候选歧义、集数对齐与缺集不补造 |
| 2 | 绑定缓存与手动纠偏 | 只存逻辑键；签名 URL / Token 拒绝落盘；手动覆盖优先；切作品与分季丢弃旧世代 |
| 3 | 配置校验 | 合法配置加载成功；未知 schema、parserVersion 与策略 ID 被拒绝 |
| 4 | 分页与快照分离 | 首页空列表进空目录；后页空列表到达末页并保留旧页；`PageError` 不覆盖快照；跨页去重 |
| 5 | 详情结果态 | `Failure` 不覆盖有效详情；`Failed`、`Ambiguous`、`NoMatch` 与 `Idle` 可区分；禁用立即播放时不可回退起播 |
| 6 | 搜索与世代 | 空关键词不发请求；换关键词丢弃旧回包；分页失败保留结果；搜索历史去重、置顶、上限与清空 |
| 7 | 剧集排序 | 全部 `sortKey` 按升序稳定；任一缺失保留源序；产出不含排序键 |
| 8 | 缓存隔离与失效 | 相同 `workId` 跨站不覆盖；`invalidateSite` 只清目标站；`forceRefresh` 覆盖旧会话；旧世代不写回 |
| 9 | 海报缓存与自愈 | 命中不重复回源；过期 / TTL / 超限淘汰；403 / 410 / 解码异常清理并冷却；写盘失败无半截文件 |
| 10 | L1 快照 | 只有第 1 页；过期或损坏删除降级；不同 `siteKey + categoryId` 互不覆盖；无流地址与 HTML |
| 11 | 纯度与并发 | `domain/vod/` 零 Android、Media3、`org.json`；直播模块零侵入；慢解析不阻塞失效与清空；缓存有界 |

## 8. Stage C 验收与放行边界

Stage C 分为两类验收，必须分别记录：

- **本地回环与设备工程验收**：使用脱敏 Fixture、回环桩与设备能力，不依赖外部站点；覆盖入口显隐、懒加载、TV 焦点与返回、错误语义、播放回调与双端回归。
- **真实外部站点协议实测**：按站点分别验证页面结构、签名与重定向、线路起播与故障转移，至少一条线路持续出画并保留截图与脱敏日志；对应站点实测稳定后才放开其 `VodSiteGate`。

生产门禁、双端入口与验收清单见[VOD 多站验证与验收规格]({{< relref "/docs/develop/vod-verification" >}})。`VodSiteGate` 关闭时只验证入口隐藏与直达拒绝；开关放行不等于所有线路、所有影片或所有时段可用。各站点的协议细节、Fixture 与待核实项统一由[VOD 多源治理与元数据规格]({{< relref "/docs/develop/data/vod-sources-and-governance" >}})维护。
