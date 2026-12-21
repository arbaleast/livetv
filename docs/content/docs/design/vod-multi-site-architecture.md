---
title: VOD 多站架构设计
linkTitle: VOD 多站架构
description: 冻结 VOD 方案 B 从单站扩展到多站的站点注册表、Provider 分层、请求与 URL 安全策略、缓存隔离与跨站验收门禁
weight: 38
---

本页冻结 VOD 方案 B 从单站扩展到多站的设计，覆盖站点注册表、内容站点与 Playback Provider 的分层模型、统一数据模型、分类型请求与 URL 安全策略、缓存隔离、聚合匹配降级与跨站验收门禁。本轮规划接入站点为 `ikanbot`、`ncat22` 与 `pomo`，本页只冻结公共架构与跨站契约，不展开三站的具体页面解析细节。协议与内容模型以[接入协议设计]({{< relref "/docs/design/vod-p1-protocol" >}})和[内容模型与数据流设计]({{< relref "/docs/design/vod-p2-model-and-dataflow" >}})为基线，交互以[P5 产品界面与交互设计]({{< relref "/docs/design/vod-p5-ui-and-interaction" >}})为准，稳定性验证以[P4 稳定性验证设计]({{< relref "/docs/design/vod-p4-stability-verification" >}})为准。

> [!IMPORTANT] 门禁边界
> 本页冻结多站架构与验收口径。三项使用许可（内容访问、播放使用、分发与再传播）与生产门禁未闭合前不接入真实内容；实现与验证只使用脱敏 Fixture，不启用 WebView 或站点脚本，不绕过地区限制、角色校验与控制台检测。审核通过前不改 `app/` 与现状文档。

## 1. 目标、非目标与门禁边界

### 1.1 目标

方案 B 在既有 VOD 独立领域内做站点扩展，保持直播链路的语义与实现不变。多站改造要达到以下结果：

- 单站点硬编码改为不可变站点注册表，目录、详情、搜索与播放解析按 `siteKey` 选择实现。
- 内容站点与 Playback Provider 解耦：目录站点只负责作品与选集，播放来源由 `providerId` 标识，同一作品可包含多个来源分组，同一来源可包含多条线路。
- 请求策略按请求类型拆分，站点请求头与播放期媒体头分离，媒体请求、签名 URL 与海报请求各自独立。
- 缓存与状态按 `siteKey` 分区，切换站点时取消在途请求，迟到响应不提交。
- 聚合来源匹配采用拒绝优先原则：歧义、缺元数据与未验证来源不自动选首条、不自动起播。

### 1.2 非目标

本页不覆盖以下方向，也不作为后续站点适配器的默认能力：

- 声明式规则 DSL 或脚本化站点适配层。
- 远端热更新引擎：站点配置、解析规则与策略组合只在构建期或本地配置中确定，不做运行时下发。
- WebView 或站点 JS 执行，以及依赖页面脚本的解析路径。
- 绕过反调试、地区校验、角色校验或人机验证的方案设计。
- 自动跨站跳转：一个站点的作品不会静默切换到另一个站点的同名内容。

### 1.3 三项许可门禁

多站接入受三项使用许可约束：内容访问、播放使用、分发与再传播。三项目前未闭合，生产门禁保持关闭：

- 未闭合前只允许脱敏 Fixture 验证，测试不请求真实站点，不携带真实 Cookie、Token 或签名 URL。
- 站点装配受 `VodSiteGate` 静态门禁控制，门禁未通过时站点不进入注册表，也不在界面出现。
- 许可状态变化通过修改构建期或本地配置并重新校验处理，不引入远端开关。

### 1.4 当前契约无法覆盖的未来边界

以下需求超出 A0 冻结的公共契约，需要单独立项并补充新的能力契约，不能以站点适配器的形式绕过本页边界：

| 方向 | 超出点 | 处理要求 |
|---|---|---|
| JS、人机验证与混淆加密 | 需要执行页面脚本或破解加密参数 | 单独评审，不在多站适配器内实现 |
| 网盘、磁力、DRM 与私有解密流 | 非标准 HTTP(S) 播放载体或私有版权保护封装 | 单独立项，不复用媒体 URL 安全策略 |
| 登录态与 Cookie | 需要账号体系、会话保存或续期 | 单独设计凭据存储与用户授权，不进入 VOD 会话缓存 |
| 跨站聚合搜索与自动跳站 | 需要跨站点搜索与自动匹配结果选择 | 单独设计产品流程与授权边界，本期只做站内搜索 |

## 2. 现状核查与改造缺口

### 2.1 实查文件与硬编码点

| 文件 | 关键类或对象 | 当前职责与缺口 |
|---|---|---|
| `app/src/main/java/com/livetv/android/ui/vod/VodHostWiring.kt` | `VodHostWiring` | 单例装配，固定构造 `XingfanCatalogLoader`、`XingfanSourceAdapter`、`XingfanSiteProfile.registry()`；无站点注册表 |
| `app/src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt` | `VodCatalogPaneController` | `siteKey` 与栏目直接取 `XingfanSiteProfile`；页码为 `Int`；无多站点切换入口 |
| `app/src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt` | `MobileMainActivity` | 手机端 VOD 页懒加载并创建 `VodCatalogPaneController`；入口可见性直接调用 `VodHostWiring.hasValidatedProfile()` |
| `app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt` | `MainBrowseFragment` | 电视端 VOD 入口同样依赖 `VodHostWiring.hasValidatedProfile()`，未按站点遍历 |
| `app/src/main/java/com/livetv/android/data/vod/XingfanSiteProfile.kt` | `XingfanSiteProfile` | 固定星帆站点标识、栏目、解析版本与策略标识；无站点配置对象 |
| `app/src/main/java/com/livetv/android/domain/vod/VodContentModels.kt` | `VodWorkDetail`、`VodEpisode` | 详情使用扁平选集与 `sourceNames`，没有 `VodSourceGroup` |
| `app/src/main/java/com/livetv/android/domain/vod/VodProtocolModels.kt` | `VodEpisodeRef`、`VodLineCandidate` | `VodEpisodeRef` 没有 `providerId`；解析结果缺少结构化 TTL 与请求头字段 |
| `app/src/main/java/com/livetv/android/domain/vod/VodLoadModels.kt` | `VodPageResult`、`VodCatalogSnapshot` | 分页与快照以 `Int` 页码为键，没有不透明游标与过滤参数 |
| `app/src/main/java/com/livetv/android/domain/vod/VodSiteProfileValidator.kt` | `VodSiteProfileValidator.Registry` | 校验站点配置的版本与策略标识，但尚无站点注册表与策略版本戳的约束 |
| `app/src/main/java/com/livetv/android/data/vod/XingfanCatalogLoader.kt` | `XingfanCatalogLoader`、`XingfanHttpFetcher` | 取数接口只有 `get(url)`，无请求头、POST 与分类请求策略 |
| `app/src/main/java/com/livetv/android/data/vod/XingfanSourceAdapter.kt` | `XingfanSourceAdapter` | 站点适配器只实现单站；线路候选字段尚不能承载 `providerId` 与结构化解析结果 |
| `app/src/main/java/com/livetv/android/domain/vod/XingfanParser.kt` | `XingfanParser` | 解析器与星帆页面结构绑定，未抽象为站点实现 |
| `app/src/main/java/com/livetv/android/data/vod/VodCatalogCoordinator.kt` | `VodCatalogCoordinator` | 目录与详情按 `siteKey` 分区，页码为 `Int`；可作为多站复用的基础 |
| `app/src/main/java/com/livetv/android/data/vod/VodSessionCacheResolver.kt` | `VodSessionCacheResolver` | 会话缓存键为 `siteKey`、`workId`、`sourceId`、`episodeId`，缺 `providerId` 与策略版本戳 |
| `app/src/main/java/com/livetv/android/domain/vod/VodKeys.kt` | `VodKeys` | 缓存键生成函数，未包含 `providerId` 与策略版本戳 |
| `app/src/main/java/com/livetv/android/domain/vod/VodUrlSafetyPolicy.kt` | `VodUrlSafetyPolicy` | 纯字面量安全校验，不做 DNS 解析；IPv4 保留段覆盖不完整 |
| `app/src/main/java/com/livetv/android/media/ScopedHeaderDataSourceFactory.kt` | `ScopedHeaderDataSourceFactory`、`VodNonRedirectingHttpDataSourceFactory` | 媒体请求实现逐跳重定向校验与请求头主机白名单，但不做 DNS 与建连 IP 绑定 |
| `app/src/main/java/com/livetv/android/domain/stream/HeaderHostPolicy.kt` | `HeaderHostPolicy` | 主机后缀白名单与请求头过滤，供媒体链路复用 |
| `app/src/main/java/com/livetv/android/ui/vod/VodPosterLoader.kt` | `VodPosterLoader` | 海报独立执行器与逐跳校验，不发请求头；缓存只按 URL，未按站点隔离 |
| `app/src/main/java/com/livetv/android/ui/vod/VodDetailActivity.kt`、`VodSearchActivity.kt`、`VodPlayerActivity.kt` | `VodDetailActivity`、`VodSearchActivity`、`VodPlayerActivity` | 直接调用 `VodHostWiring` 的固定加载器、解析器与会话缓存 |
| `app/src/main/java/com/livetv/android/ui/vod/VodCatalogActivity.kt` | `VodCatalogActivity` | 入口与目录宿主，依赖 `VodHostWiring` 的单站装配 |
| `app/src/main/java/com/livetv/android/player/PlayerManager.kt` | `PlayerManager` | VOD 路径用 `ScopedHeaderDataSourceFactory` 包装媒体数据源，直播路径不变 |

补充状态：`work/source-plan/` 当前不存在，`.gitignore` 未覆盖该路径。调研样本只用于本地核对与脱敏后的 Fixture 生成，不进入版本库，也不写入文档。

### 2.2 网络层缺口

| 能力 | 现状 | 缺口 |
|---|---|---|
| 请求头域名隔离 | 媒体链路已有 `HeaderHostPolicy` 与 `ScopedHeaderDataSourceFactory` 的逐跳白名单过滤；非媒体取数器不发送请求头 | 缺少按请求类型配置的请求头策略；目录、详情、解析接口与海报尚未接入同一策略框架 |
| 重定向校验 | 媒体与海报逐跳校验协议、目标与安全策略；取数器关闭自动跟随并把 3xx 当失败 | 取数器的重定向策略与媒体策略各自实现，缺少统一对象；后续需要显式支持跟随或失败的站点配置 |
| DNS 解析与建连 IP 绑定 | 只有字面量校验，`URL.openConnection()` 内部解析主机；没有解析结果与实际建连 IP 的绑定 | 存在 DNS Rebinding 与 TOCTOU 窗口，需要统一 HTTP 客户端在解析后校验全部地址并按已校验地址建连 |
| 公网 IPv4 字面量 | 允许公网 IPv4 字面量，阻止私网、环回、链路本地与部分保留段 | 未覆盖 `100.64.0.0/10`、`224.0.0.0/4`、`198.18.0.0/15`、`240.0.0.0/4` 与广播地址等范围 |
| 缓存身份 | 目录与详情按 `siteKey` 分区；会话键含 `siteKey`、`workId`、`sourceId`、`episodeId` | 缺 `providerId` 与策略版本戳；海报缓存只按 URL，未按站点分区 |
| 分页与游标 | 目录、搜索、快照与加载接口全部使用 `Int` 页码 | 没有不透明游标与可选过滤参数，无法容纳非整数分页规则 |
| 站点数据模型 | 详情为扁平选集加来源名映射 | 缺来源分组实体与来源可用状态 |
| 错误与熔断 | 只有 `NETWORK`、`TIMEOUT`、`PARSE`、`UPSTREAM` 四类加载错误 | 缺结构化错误枚举、分层熔断与半开探测 |

### 2.3 现有站点适配器、请求策略、缓存与验证文档

- 站点适配器：`XingfanSiteProfile`、`XingfanParser`、`XingfanCatalogLoader`、`XingfanSourceAdapter`、`VodSiteProfileValidator`。
- 请求与安全策略：`VodUrlSafetyPolicy`、`HeaderHostPolicy`、`ScopedHeaderDataSourceFactory`、`VodPosterLoader`、`VodRedirectGuard` 与 `VodHttpRangeCodec`。
- 缓存与隔离：`VodCatalogCoordinator`、`VodSessionCacheResolver`、`VodKeys`、`VodPosterCaches`、`VodCatalogSnapshotStore`。
- 交互与验证文档：[接入协议设计]({{< relref "/docs/design/vod-p1-protocol" >}})、[内容模型与数据流设计]({{< relref "/docs/design/vod-p2-model-and-dataflow" >}})、[P5 产品界面与交互设计]({{< relref "/docs/design/vod-p5-ui-and-interaction" >}})、[P4 稳定性验证设计]({{< relref "/docs/design/vod-p4-stability-verification" >}})。

## 3. 三层身份分层模型

多站接入区分三个稳定层级：Catalog Site 负责发现与浏览，Playback Provider 负责实际提供播放来源，Playback Line 是 Provider 在当次解析返回的一条可用流。三者不能用同一个字段表示：

| 概念 | 标识 | 生命周期 | 用途 |
|---|---|---|---|
| Catalog Site | `siteKey` | 长期稳定，注册表主键 | 目录、详情、搜索、缓存分区与站点切换 |
| Playback Provider | `providerId` | 长期稳定，来源级标识 | 来源分组、会话缓存维度、熔断与降级 |
| Playback Line | 无独立持久标识，仅当次解析候选 | 临时，随签名与解析结果变化 | 播放地址选择与故障切换 |

`siteKey` 与 `providerId` 不互为别名。同一站点可以聚合多个 Provider，同一 Provider 可以在不同站点出现，但各自的适配器与策略仍按 `siteKey` 归一化。线路不是稳定身份，不得写入历史、收藏或续播快照。

架构归属示例如下，示例只说明分层，不描述页面解析：

| 站点 | Catalog Site | Playback Provider 归属 | Playback Line 归属 |
|---|---|---|---|
| `xingfan` | `xingfan` | 站点适配器将解析结果的线路组归一化为 `providerId` | 解析结果中的候选流 |
| `ikanbot` | `ikanbot` | 站点适配器将线路来源条目归一化为 `providerId` | 某一来源条目下的候选流 |
| `ncat22` | `ncat22` | 站点适配器将线路选择项归一化为 `providerId` | 某一线路选择项下的候选流 |
| `pomo` | `pomo` | 站点适配器将聚合来源归一化为 `providerId` | 某一来源下当前剧集的候选流 |

## 4. 核心数据契约（A0 冻结）

### 4.1 实体职责

| 实体 | 字段职责 | 消费约束 |
|---|---|---|
| `VodWorkSummary` | `siteKey`、`workId`、`categoryId`、`title`、`posterUrl`、`detailPageUrl`、`subtitle`、`badgeText`、可选结构化 `year`、`area`、`genres` | 只承载列表卡片信息，不承载来源分组；结构化元数据供 8.2 聚合匹配 |
| `VodWorkDetail` | `siteKey`、`workId`、`title`、`posterUrl`、`synopsis`、`metaTags`、可选结构化 `year`、`area`、`genres`、异步来源状态 | 基础元数据与来源状态分离加载；来源加载失败不覆盖基础元数据；结构化元数据供 8.2 聚合匹配 |
| `VodSourceGroup` | `sourceId`、`providerId`、`displayName`、`availability`、`episodes: List<VodEpisode>` | UI 与播控只消费来源分组；禁止从 `episode.sourceId` 反推或另建分组 |
| `VodEpisode` | `title`、`ref: VodEpisodeRef`、`sortKey` | 排序只影响展示，不参与身份标识 |
| `VodEpisodeRef` | `siteKey`、`workId`、`providerId`、`sourceId`、`episodeId`、可空 `playPageUrl: String?` | 会话、选集、续播与日志的唯一逻辑引用；禁止承载直链媒体或签名 URL；无单集播放页的站点由 `resolvePlayback(ref)` 重取详情页或解析接口 |

`VodSourceGroup.availability` 枚举固定为四态：

- `AVAILABLE`：来源可解析，至少有一条可尝试的线路。
- `DEGRADED`：来源部分可用，允许展示并尝试播放，但需要给出降级提示。
- `UNAVAILABLE`：来源当前不可用，保留分组与已取元数据，不允许自动播放。
- `UNVERIFIED`：来源尚未验证，不得当作可用来源展示为可播放。

稳定标识规则：

- `sourceId` 与 `providerId` 必须锚定上游稳定字段，禁止使用列表下标、数组位置或展示序号。
- 同站存在多条相同 `flag` 来源条目时，`providerId` 表示归一化后的上游来源类型，可以重复；`sourceId` 表示具体来源分组，必须使用上游条目稳定标识或由适配器按稳定条目键生成，并在同一作品内唯一。同 `flag` 条目不得合并为同一 `sourceId`，也不得只用数组位置区分。
- `VodEpisodeRef.playPageUrl` 为可空字段，只允许承载单集播放页 URL；禁止写入直链媒体地址或签名 URL。无单集播放页的站点通过 `resolvePlayback(ref)` 重新取详情页或解析接口获得当次播放地址。
- 不同来源的剧集数量可以不一致，按各来源实际返回结果展示，禁止补造缺失剧集或把其他来源的剧集填入缺集。
- “立即播放”主操作与选集列表严格隔离：主操作使用详情级默认引用，选集只维护自己的选中状态，两者不互相改写集合或选中索引；来源状态未就绪或没有可用分组时，立即播放按 4.1.1 禁用。

#### 4.1.1 详情异步来源状态

`VodWorkDetail` 的来源数据采用独立、可取消的状态模型，不用空列表表达加载失败：

| 状态 | 含义 | 界面约束 |
|---|---|---|
| `Idle` | 尚未请求来源 | 不显示选集；“立即播放”禁用 |
| `Loading` | 来源请求进行中 | 基础元数据可先展示；“立即播放”禁用 |
| `Loaded(groups)` | 来源加载完成，`groups` 为实际返回分组 | 显示分组；“立即播放”仅在至少一个分组为 `AVAILABLE` 或 `DEGRADED` 时可用，否则禁用 |
| `Ambiguous(candidates)` | 聚合来源存在多个候选 | 展示候选等待人工选择；“立即播放”禁用 |
| `NoMatch` | 聚合来源无可信匹配 | 不自动起播；显示无匹配提示；“立即播放”禁用 |
| `Failed(error)` | 来源加载失败 | 显示错误与重试入口；“立即播放”禁用 |

除 `Loaded(groups)` 且至少一个分组为 `AVAILABLE` 或 `DEGRADED` 外，“立即播放”一律禁用；禁用期间不得使用旧选集或默认来源回退起播。

`Ambiguous(candidates)` 的候选对象仅包含展示与消歧元数据（如片名、年份、地区、类型、海报），不得携带 `VodEpisodeRef` 或任何播放地址。

### 4.2 三个轻量预留扩展

为了让后续站点不必再次改公共契约，A0 冻结以下三个扩展点，当前不实现站点逻辑：

1. **不透明分页游标与过滤参数占位**：分页字段由整数页码改为 `pageCursor: String?`，响应提供 `nextCursor: String?` 与 `hasMore: Boolean`；请求携带可选 `filterParams: Map<String, String>`。既有整数分页站点在适配器内部把页码编码为游标，不把整数假设扩散到控制器与归约器。目录快照保存已加载游标集合，不保存 `Set<Int>`。
2. **结构化播放解析结果**：解析结果包含 `url`、`format` 或 `mimeType`、`ttlMillis` 与可选的播放期媒体头字段。播放期媒体头只允许既有 `xingfan` 兼容路径声明，新站默认必须为空；非空时必须同时提供 `allowedHeaderHosts` 后缀白名单，按 `ScopedHeaderDataSourceFactory` 逐跳过滤，且不得携带站点请求头。现有 `VodLineCandidate` 作为候选载体保留，新增字段进入结构化结果对象后再映射到媒体数据源参数。`playPageUrl` 为空的引用通过 `resolvePlayback(ref)` 重取详情或解析接口。
3. **详情基础元数据与异步来源加载分离**：`VodWorkDetail` 的基础字段与来源状态通过独立请求加载，状态按 4.1.1 建模。来源加载可按站点、作品与世代取消，单个来源失败不拖垮首屏与其余来源；请求按作品与世代合并，避免聚合来源造成重复请求风暴。

## 5. 不可变注册表、预留缝与退场流程

### 5.1 不可变注册表

`VodSiteRegistry` 是 `siteKey` 到 `VodSiteRegistration` 的不可变集合，在装配阶段由构建期列表一次性构造，运行时不做动态增删。注册项结构为：

```text
VodSiteRegistration:
  profile, catalogLoader, sourceAdapter, searchAdapter?, requestPolicy, capabilities
```

`VodSiteCapabilities` 声明该站实际支持的能力：`categories`、`paging`、`search`、`detail`、`detailSecondaryEpisodeFetch`、`multiProvider`、`lineSwitch`。界面与加载器先读能力再决定按钮与入口，缺项时不显示入口，不做静默降级。

`VodSiteProfileValidator.Registry` 继续作为启动期校验器，并补齐新增策略标识的校验。新站点加入前必须在注册集合中显式声明解析版本、分页策略、媒体地址策略、请求头策略与图片地址策略；未注册的新 `parserVersion` 或新策略标识必须 fail-fast，禁止静默回退到星帆策略。校验分两处执行：启动装配期与单测守卫期。

入口与准入检查迁移为 `VodSiteRegistry.enabledSites.isNotEmpty()`；`VodHostWiring.hasValidatedProfile()` 不再单站查询星帆校验结果。

### 5.2 预留缝

- **`VodSiteGate` 静态门禁接口**：以构建期或本地配置与三项许可状态决定站点是否启用。门禁返回拒绝时，站点不进入注册表，不创建加载器与适配器，界面不显示入口；测试通过替换门禁实现验证开与关两条路径。
- **端点配置外置**：站点的 base URL、栏目路径表与允许携带站点请求头的精确域名表从解析器抽离为配置对象，由站点注册项持有。解析器只消费配置，不在代码中写死端点与域名；站点请求头的精确域名表不复用为媒体或海报请求头白名单。

### 5.3 退场流程

站点下线按固定顺序执行，保证已产生的历史、收藏与续播数据可读：

1. 从注册表移除该站点，`VodSiteGate` 返回拒绝，界面不再出现该站点入口。
2. 清理该站点的策略标识与专用配置；历史、收藏与续播只依赖已持久化的快照元数据（基础标题、封面与逻辑引用），不保留已下线站点的 Parser 与 Adapter。
3. 通过零残留守卫测试确认没有残留的站点分支、策略标识或路由引用。
4. 历史、收藏与续播中的孤儿源降级显示“该来源已下线”，保留基础标题与封面；严禁按片名静默跳到其他站点。

## 6. 分类型请求策略、安全边界与签名生命周期

### 6.1 六类请求策略

站点请求按用途拆为六类独立策略，每类独立配置请求头、域名范围、重定向行为、超时与响应体上限。请求头分为站点请求头与播放期媒体头，定义见 6.2。底层 HTTP 抽象同时支持 GET 与 POST，不能假定所有站点都只有 GET 取数。

| 类型 | 适用范围 | 策略要点 |
|---|---|---|
| Catalog | 栏目、分类、分页列表 | 站点请求头只发往精确域名白名单；校验响应契约 |
| Detail | 作品基础元数据 | 站点请求头限于详情站点域名；与来源加载分离；失败不覆盖基础字段 |
| Resolve API | 线路解析接口 | 站点请求头限于解析接口域名；逐字段校验响应；TTL 取显式字段与本地保守上限的较小值 |
| Playback Page | 播放页与内联签名数据 | 站点请求头限于播放页域名；不执行页面脚本；提取结构化结果 |
| `Media` | 播放地址、分片与加密密钥 | 严禁发送站点请求头，仅既有 `xingfan` 兼容路径按 6.2 携带播放期媒体头；逐跳安全校验；禁止 HTTP 降级 |
| Poster | 海报图片 | 不继承站点请求头或播放期媒体头；独立图片策略与主机校验；失败降级占位图 |

### 6.2 站点请求头与播放期媒体头

站点请求头与播放期媒体头是两类不同请求头，不得混用。

- **站点请求头**：站点为通过目录、详情、解析接口与播放页访问校验所需的请求头，例如 User-Agent、Referer、鉴权头与站点自定义头。请求头只在策略声明的精确域名白名单内发送，匹配不使用通配符或后缀放行；严禁进入 Media 与 Poster 请求；跨主机重定向时清空并重新按策略判定。
- **播放期媒体头**：仅为兼容既有 `xingfan` 路径的 `HeaderHostPolicy` 历史行为（播放期 `headers` 配合 `allowedHeaderHosts` 后缀白名单）保留，新站默认不发送。非空时必须仅包含媒体请求所需的非站点鉴权头，按 `allowedHeaderHosts` 后缀白名单经 `ScopedHeaderDataSourceFactory` 逐跳过滤；跨主机重定向清空并重新判定，不得写入磁盘/持久化缓存、历史或日志；如暂存于内存解析结果，仅限当次活跃会话、不得跨会话复用。该兼容行为只对显式注册的站点开启，未注册站点不得启用；不得复用站点请求头的精确域名表或站点凭据。

请求头策略由策略标识注册，`VodSiteProfileValidator` 校验其存在。

播放期媒体头在结构化解析结果中的约束边界：对应 4.2 第 2 项的“播放期媒体头字段”，新站必须为空，仅 `xingfan` 兼容路径可声明，并同时提供 `allowedHeaderHosts` 后缀白名单；不存在由站点请求头自动派生播放期媒体头的路径。

### 6.3 媒体请求安全不变量

媒体请求不绑定易轮换 CDN Host 的固定白名单，安全边界由以下不变量保证：

- 强制 HTTPS，禁止从 HTTPS 降到 HTTP。
- 逐跳解析重定向目标，重定向链长度受限；每一跳都重新执行协议与地址安全校验。
- 拒绝私网、环回、链路本地、组播与保留 IP。
- 公网 IPv4 字面量规则明确：允许全球单播 IPv4 字面量，但拒绝 `0.0.0.0/8`、`10.0.0.0/8`、`100.64.0.0/10`、`127.0.0.0/8`、`169.254.0.0/16`、`172.16.0.0/12`、`192.0.0.0/24`、`192.0.2.0/24`、`192.168.0.0/16`、`198.18.0.0/15`、`198.51.100.0/24`、`203.0.113.0/24`、`224.0.0.0/4`、`240.0.0.0/4` 与广播地址。拒绝前导零、十六进制写法与非四段数字型主机的歧义 IP 表示。
- IPv6 禁用段：拒绝 `::/128`、`::1/128`、`fc00::/7`、`fe80::/10`、`ff00::/8`、`2001:db8::/32` 与 `64:ff9b::/96`、`2002::/16`、`2001::/32` 转换地址；`::ffff:0:0/96` 内嵌 IPv4 地址按内嵌 IPv4 规则检查。
- 媒体请求不携带站点请求头；既有 `xingfan` 兼容路径的播放期媒体头按 6.2 单独约束，不视为站点请求头。`ScopedHeaderDataSourceFactory` 的既有逐跳过滤与 `VodRedirectGuard` 校验作为实现基础保留。
- P4 测试注入的 loopback 豁免仅限测试注入路径，不适用于生产站点或新站策略。

### 6.4 DNS 解析与建连 IP 绑定

现有 `VodUrlSafetyPolicy` 只对字面量做校验，`URL.openConnection()` 在内部解析域名，存在 TOCTOU 与 DNS Rebinding 风险。多站契约要求统一 HTTP 客户端按以下顺序处理每次请求：

1. 对域名解析一次，校验全部返回地址；任一地址属于禁止范围则整体拒绝，不挑选可用地址继续。
2. 按已校验的 IP 建连，同时保持 TLS 主机名与 SNI 为原始域名，确保证书主机校验仍对原始域名执行。
3. IP 字面量跳过 DNS，直接按字面量规则校验。
4. 每一跳重定向重新解析、重新校验，不沿用上一跳的解析缓存；建连失败时返回错误，不在未校验的情况下重解析重试。

在零新增 HTTP 依赖的前提下，DNS 绑定与 SNI/证书校验基于 JDK `Socket` 与 `SSLSocketFactory.createSocket(socket, originalHost, port, true)` 实现：解析并校验全部地址后对已校验 IP 建连，再以原始主机名继续 TLS 握手与证书校验。

JDK 裸 `SSLSocket` 不会自动做主机名校验：TLS 握手完成后必须显式调用 `HostnameVerifier.verify(originalHost, sslSocket.session)`，或在 API 24+ 同时设置 `SSLParameters.endpointIdentificationAlgorithm = "HTTPS"`；校验失败立即关闭 Socket，不得继续收发。

裸 `Socket` 上的 HTTP/1.1 实现须覆盖 `chunked` 解码、`gzip` 解压、`Range` 请求/206 分段响应与连接、读取超时；这些 framing 与解压边界纳入共用客户端的统一校验，不能把未解码或未校验的响应直接交给解析器。

该契约适用于目录、详情、解析接口、播放页、媒体与海报全部请求，并替代只在媒体数据源内局部实现的现状。

### 6.5 签名 URL 生命周期

带签名的播放地址只属于单次会话：

- 不写入磁盘、不写入历史或收藏，不跨会话复用；续播只保存逻辑引用 `VodEpisodeRef`。
- TTL 取服务端显式字段与本地保守上限的较小值，保守上限不超过实测有效期窗口。
- 遇到 401、403 或过期判定时，回到播放页或解析接口重新取数；重取次数受预算限制，仍失败则按错误枚举上报。
- 重取结果按会话世代提交，旧世代响应直接丢弃，不能覆盖新会话的播放地址。

## 7. 缓存隔离、错误枚举、熔断与孤儿源兼容

### 7.1 缓存与状态隔离

- 目录、分类、滚动位置与加载状态按 `siteKey` 分区；切换站点时取消上一站点的在途请求，迟到的响应按世代丢弃。
- 会话与播放缓存键至少包含 `(siteKey, workId, providerId, sourceId, episodeId)`，并携带策略版本戳；`parserVersion`、`pagingStrategyId`、`mediaUrlPolicyId`、`headerPolicyId` 任一变化时相关缓存整体失效。
- 目录列表缓存键包含 `siteKey`、`categoryId`、分页游标与过滤参数摘要；详情缓存按 `siteKey` 与 `workId` 隔离；海报缓存按 `siteKey` 与 URL 隔离。
- `invalidateSite` 只清理指定站点，不影响其他站点的目录、详情与会话；清理时同步递增该站的站点世代并取消该站在途请求。
- `VodCatalogSnapshotStore` 在快照游标化时提升 schema 版本；读取到旧 schema 版本的快照直接丢弃，不迁移，也不把旧 `Int` 页码解释为游标。

### 7.2 错误枚举

VOD 数据与播控使用脱敏的结构化错误枚举，不用字符串透传上游错误。`Stage` 枚举固定为 `CATALOG`、`DETAIL`、`RESOLVE`、`PLAYBACK_PAGE`、`MEDIA`、`POSTER`，用于 `HttpStatus`、`Timeout` 与 `ContractMismatch` 的阶段字段：

| 枚举 | 含义 | 界面与处理 |
|---|---|---|
| `NetworkUnavailable` | 无网络或连接失败 | 显示网络错误与重试入口 |
| `Timeout(stage)` | 指定阶段请求超时 | 单次超时波动不计入熔断失败率；显示重试入口 |
| `HttpStatus(code, stage)` | 指定阶段返回非 2xx | 按阶段区分重试、重新解析或来源降级 |
| `TlsOrSafetyReject(reason)` | TLS 失败或地址安全策略拒绝 | 不重试，显示资源不可用 |
| `ContractMismatch(stage, missingField)` | 页面结构或响应缺少必需字段 | 标记站点或来源契约异常，不静默补默认值 |
| `GeoOrRoleBlocked` | 上游地区或角色校验拒绝 | 标记来源或站点当前不可用，不提供绕过 |
| `SignedUrlExpired` | 签名地址过期或鉴权被拒 | 重新解析播放页，超过预算后报错 |
| `AmbiguousMatch(candidateCount)` | 聚合来源匹配存在多个候选 | 展示候选列表等待人工选择，不自动起播 |
| `NoTrustedMatch` | 聚合来源没有可信匹配 | 不自动起播，不回退错源 |
| `EmptyPlayableSources` | 所有来源都没有可用线路 | 显示暂无可播放线路，保留元数据 |

403 双义分类：阶段为 `MEDIA` 且请求地址为签名地址时，先按 6.5 在重取预算内重取一次播放页或解析接口；重取后仍为 403 再判定 `GeoOrRoleBlocked` 或 `HttpStatus(403, MEDIA)`。其他阶段或非签名请求的 403 直接按 `HttpStatus(403, stage)` 或明确的 `GeoOrRoleBlocked` 归类，不得未经重取就把签名 403 直接归为地区封锁。

### 7.3 熔断三约束

- **前置错误分类**：无网络、本地 DNS 故障、请求取消与单次超时波动不计入失败率；只统计站点或来源实际返回的失败。
- **分层独立计数**：Catalog Site、Playback Provider 与签名会话三个层级分别计数，互相不影响；某一来源失败只影响该来源。
- **手动半开探测恢复**：熔断状态只保存在内存中，不持久化；打开后不自动恢复。由用户主动重试或重新切回该站点触发一次半开探测，成功才关闭熔断，失败重新打开。

### 7.4 孤儿源兼容

历史、收藏与续播快照保留基础标题、封面与逻辑引用，不强依赖来源在线。来源或站点下线时显示“该来源已下线”，已有基础元数据仍可浏览与返回；严禁按片名静默匹配到另一个站点的同名作品。用户需要时由人工重新选择来源，走正常匹配流程。

## 8. 共享纯函数原语与聚合匹配拒绝优先

### 8.1 共享原语

以下逻辑作为共享纯函数或基础组件沉淀，站点适配器只做取数与字段映射，不各自复制：

- 剧集字符串的边界安全解析：以 `#` 与 `$` 分隔剧集与名称地址时，先按边界切分再校验每段，名称中的分隔符不受此影响；末尾单个分隔符忽略；中间空段、缺 `$` 或非法 URL 属于结构化错误，或按站点契约跳过该单集并降级计数，不静默丢弃或补造；段内若标题或 URL 可能含 `$`，按站点契约明确分隔策略，禁止盲目 `split('$')` 取下标 0/1。
- 结构化提取工具：必需字段缺失时返回 `ContractMismatch(stage, missingField)`，不以空字符串或默认值掩盖结构变化。
- 带 DNS 绑定与逐跳校验的 HTTP 客户端：目录、详情、解析接口、播放页、媒体与海报共用同一底层安全实现，每跳按对应策略执行。

### 8.2 聚合匹配拒绝优先原则

依赖聚合搜索反查作品的站点必须显式约束匹配结果：

- 自动匹配最小元数据为“规范化片名 + 年份”，任一缺失判 `INSUFFICIENT_METADATA`；`area` 与 `genres` 只在存在时参与比对消歧，不参与最小元数据门槛；海报只作为人工核对信息，不参与自动匹配。
- 匹配结果四态：`EXACT_MATCH`、`AMBIGUOUS`、`NOT_FOUND`、`INSUFFICIENT_METADATA`。
- 只有唯一命中的 `EXACT_MATCH` 可以进入播放页；`AMBIGUOUS` 必须展示候选并等待人工选择，绝不自动选首条；`NOT_FOUND` 与 `INSUFFICIENT_METADATA` 不自动起播。
- 匹配结果与站点、作品逻辑引用、策略版本一起缓存，策略版本变化即失效。

## 9. 文档拆分、分期与跨站验收门禁

### 9.1 后续文档职责

后续四篇站点与验证文档只记录本站点事实、配置与测试契约，不重复本页的公共架构：

| 文档 | 职责 |
|---|---|
| `docs/content/docs/design/vod-site-ikanbot.md` | `ikanbot` 站点配置、目录与详情契约、请求策略、脱敏 Fixture 与单测 |
| `docs/content/docs/design/vod-site-ncat22.md` | `ncat22` 站点配置、播放页解析契约、签名生命周期与重定向验证 |
| `docs/content/docs/design/vod-site-pomo.md` | `pomo` 站点配置、聚合匹配契约、来源降级与未验证来源处理 |
| `docs/content/docs/design/vod-multi-site-verification.md` | 跨站验收矩阵、Fixture 清单、真机回归与实播冒烟步骤 |

### 9.2 实施分期

| 阶段 | 范围 | 通过门禁 |
|---|---|---|
| A0 | 公共架构、数据模型、请求策略与跨站契约冻结 | 本页审核通过 |
| A1 | `ikanbot` 站点实现 | 目录、详情、线路解析与直链起播单测通过 |
| A2 | `ncat22` 站点实现 | 播放页解析、重定向校验与签名过期重取单测通过 |
| A3 | `pomo` 站点实现 | 聚合匹配四态、来源解析与失败来源降级单测通过 |
| B | 多站界面装配 | 站点切换、来源分组、跨站隔离与既有门禁通过 |
| C | 真机分站验收 | 手机与电视端完成 P4 回归、各站至少一条线路实播冒烟与截图留档 |

### 9.3 跨站守卫测试清单

| 用例 | 验收点 |
|---|---|
| 站点隔离 | 切换站点后旧站点的目录、详情与会话缓存不再出现 |
| 跨站同 `workId` 不碰撞 | 不同站点相同 `workId` 的缓存、会话与日志按 `siteKey` 前缀隔离，不互相命中或覆盖 |
| 来源隔离 | 切换来源只更新选集列表，不同来源之间不串 Provider |
| 非下标稳定标识 | 上游条目增删或重排不改变同一内容的 `sourceId`、`providerId` 与 `episodeId` |
| 切站恢复与取消竞态 | 切站取消在途请求，迟到响应被世代校验丢弃，切回不串台 |
| UA 与媒体头隔离 | 站点请求头不进入媒体、分片与海报请求；播放期媒体头仅既有 `xingfan` 兼容路径按后缀白名单发送 |
| GET/POST 与游标扩展 | 适配器可用 POST 取数；不透明游标为非整数时控制器与归约器仍正确工作 |
| 旧版快照 schema 升版失效 | `VodCatalogSnapshotStore` schema 升版后旧快照被丢弃，不按旧 `Int` 页码解释为游标 |
| 签名过期重取 | 401、403 或过期后重取播放页，不沿用旧签名地址，旧世代响应不覆盖新会话 |
| 部分线路失败 | 单个 Provider 失败不影响其他 Provider，失败按来源级错误展示 |
| 缺集不补造 | 来源剧集较少时只显示实际返回项，不生成替代剧集 |
| 聚合匹配歧义拒配 | `AMBIGUOUS` 不自动选首条、不自动起播，必须人工选择 |
| 上游局部不可用 | `UNAVAILABLE` 或 `DEGRADED` 按状态展示，不回退到其他来源 |
| URL 安全与 DNS 建连绑定 | 私网、环回、链路本地、组播与保留地址被拒绝；DNS 返回地址全部校验，建连使用已校验 IP；错主机名有效证书被拒绝 |
| 熔断不误杀离线与半开探测 | 无网、本地 DNS 故障与取消不计入熔断；分层独立计数；半开探测由用户主动重试或重新切回站点触发 |
| 孤儿源下线降级 | 来源下线显示“该来源已下线”，基础标题封面保留，不静默跨站替换 |
| 立即播放与选集隔离 | 主操作与选集状态互不改写，选中同一集时两处状态不串扰 |

### 9.4 待确认项与风险

| 事项 | 类型 | 影响 |
|---|---|---|
| `ncat22` 列表翻页规则、token 轮换与签名有效期窗口 | 需三站实测 | 决定游标实现、会话 TTL 与重取预算 |
| `ikanbot` 局部线路剧集不全的展示；类型标识 `#mtype` 缺失的判定 | 已冻结（`#mtype` 缺失报 `ContractMismatch`，不猜默认值）；缺集展示需三站实测 | 决定来源状态与缺集界面 |
| `pomo` 未验证来源的结论与地区限制来源是否固定不可用 | 需三站实测 | 决定 Provider 状态与降级展示 |
| 聚合匹配的片名规范化细则 | 需实测并配单测 | 决定歧义判定与误配率 |
| 站点入口露出形式、三站是否同时上线、是否先用站内搜索入口 | 产品决策 | 决定界面装配与分期顺序 |
| 三项使用许可的闭合时间 | 外部依赖 | 决定生产门禁与实播验收时间 |
