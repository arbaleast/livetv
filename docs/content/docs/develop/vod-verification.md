---
title: VOD 多站验证与验收规格
linkTitle: 多站验证与验收
description: 定义跨站守卫、自动择优、脱敏 Fixture、稳定性矩阵、纯 JVM 单测与外部站点实测清单
weight: 4
---

本页是 VOD 多站验收口径、脱敏 Fixture、稳定性矩阵与真机实测的唯一真源，双端界面与交互见[VOD 双端界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})。架构、注册表、请求安全、内容模型与存储边界见[VOD 多站架构与缓存]({{< relref "/docs/develop/data/vod-architecture-and-cache" >}})，三源顺序、元数据路由、站点事实与可用性规则见[VOD 多源治理与元数据规格]({{< relref "/docs/develop/data/vod-sources-and-governance" >}})。

## 1. 验收口径与边界

- 纯 JVM 验收与离线回环验收只使用仓库内合成的脱敏 Fixture、内存实现、假时钟与模拟播放器状态，测试过程不发起真实站点请求，也不把外部探针原始响应、Cookie、Token、签名参数、真实 IP 或私人请求头作为测试资产。
- `VodSiteGate` 的关闭与开启两条路径都必须测试。关闭路径断言站点不进入 `VodSiteRegistry`、不创建加载器与适配器、不显示入口且直达路由拒绝；开启路径仅用于验证站点装配与后续能力，不能通过测试开关改变生产配置。当前生产装配放行 `ikanbot`、`ncat22`、`xingfan`，`pomo` 保持关闭。
- `VodSiteGate` 是工程启用与紧急停用开关，不是内容授权证明，也不保证上游长期可用。本地工程验收使用回环桩、Fixture 与设备能力，不依赖外部站点；外部站点实测按站点逐项执行，并记录脱敏页面结构、重定向、起播、换线与选集结果。`pomo` 只有完成外部实测并显式放行后才能进入生产。
- 日志、断言失败信息与截图不得包含签名 URL、Cookie、Token、真实 IP、用户标识、未脱敏请求头或完整查询串；只记录脱敏错误枚举、阶段名、Fixture 名与断言结果。
- 当前播放统计中 `ttfbMs` 为 `null`，真实首字节需要数据源接入 `TransferListener` 后记录；`VodPlaybackStatsTracker` 负责首帧、实际播放时长与重缓冲门禁。跨源时间轴上下文默认 `timelineEvidenceVerified = false`，未取得位置级证据前不静默 seek。上述状态不得通过估算字段或测试专用值伪装成已测得。

## 2. 跨站守卫矩阵

以下 17 项是架构与数据层不得回退的公共守卫。输入均为合成 Fixture、内存实现或假时钟，完成后按“通过标准”与错误语义断言。

| 编号 | 验收项 | 场景与通过标准 | 对应错误或状态 |
|---|---|---|---|
| 1 | 站点隔离 | 站点 A 加载目录、详情与会话后切到站点 B，再切回 A；只呈现当前站点分区数据，旧站点内容与在途请求不出现在界面，切回按当前站点规则重新进入，不串状态 | 旧响应按世代丢弃；目录状态为当前站点的 `Loading` 或 `Loaded` |
| 2 | 跨站同 `workId` 不碰撞 | 两站返回相同 `workId`，先后读取详情、专题与会话缓存；缓存键均带 `siteKey`，不命中他站详情、线路或会话 | 正常缓存未命中；不返回他站数据 |
| 3 | 来源隔离 | 同一作品有来源 S1 与 S2，切换到 S2 后 S1 延迟响应到达；只更新当前来源与选集，不同 `providerId`、`sourceId` 不串组，同 `providerId` 的不同来源不合并 | 来源错误只影响对应来源组并标记 `UNAVAILABLE` 或 `DEGRADED` |
| 4 | 非下标稳定标识 | 上游列表插入、删除或重排条目后重复读取；`providerId`、`sourceId`、`episodeId` 保持稳定，不使用数组下标、展示序号或临时位置；同 `flag` 多条目生成唯一 `sourceId` | 正常返回稳定来源分组 |
| 5 | 切站恢复与取消竞态 | 站点 A 发起慢请求，切到 B 后 A 的响应到达，再切回 A；取消 A 在途请求，迟到响应因世代不匹配被丢弃，不写入 B 或 A 的新会话 | 取消不计熔断；迟到响应不产生用户错误 |
| 6 | 站点头与媒体头隔离 | 配置站点 UA、Referer 与自定义头，依次触发清单、密钥、分片与海报请求；站点头不出现在媒体与海报请求，只有既有 `xingfan` 兼容路径可在 `allowedHeaderHosts` 内发送播放头，跨主机立即清空 | 头泄漏判失败；安全拒绝为 `TlsOrSafetyReject` |
| 7 | GET、POST 与游标扩展 | 适配器分别使用 GET 与 POST；分页响应含非整数 `pageCursor: String?`、`nextCursor` 与 `hasMore`；底层抽象同时支持 GET 与 POST，控制器不把游标当整数，分页由 `nextCursor` 与 `hasMore` 驱动 | 无额外错误；不改变整数页码站点的内部编码 |
| 8 | 旧版快照 schema 失效 | 读取旧 `schemaVersion` 的 `VodCatalogSnapshotStore` 快照，再以当前版本读取；旧快照直接丢弃，不迁移，不把旧整数页码解释为游标 | 缓存未命中；不返回旧数据 |
| 9 | 签名过期重取 | 签名地址返回 `401`、`403` 或 TTL 到期；在单集 `reResolveBudget` 内重取一次，不复用旧签名地址，不覆盖新会话；预算耗尽后才按来源可用性转移 | 过期归 `SignedUrlExpired`；仍 403 归 `GeoOrRoleBlocked` 或 `HttpStatus(403, MEDIA)` |
| 10 | 部分线路失败 | 同一作品多个来源，其中一个返回 `403`、`500`、超时或结构异常，其余来源可用；失败只影响对应来源组，不整站降级 | 来源级 `HttpStatus`、`Timeout` 或 `ContractMismatch`；不误触站点级熔断 |
| 11 | 缺集不补造 | 来源 A 集数少于来源 B，或分集串含末尾 `#`、中间 `##`、缺 `$`、非法或非 HTTPS 地址；只展示实际可解析剧集，末尾单个 `#` 忽略，脏段跳过并计数，不借用其他来源补齐 | 部分跳过为 `DEGRADED`；全部跳过为 `UNAVAILABLE` |
| 12 | 聚合匹配歧义拒配 | 聚合搜索返回多个满足最小元数据的同名同年候选；返回 `AMBIGUOUS` 或 `AmbiguousMatch`，候选不含 `VodEpisodeRef` 与播放地址，不自动选首条、不自动起播 | 动作 `ManualSelect`；不进入可自动起播状态 |
| 13 | 上游局部不可用 | 某来源为 `UNAVAILABLE` 或 `DEGRADED`，其他来源可用；按来源状态展示，不回退到其他来源；全部不可用时显示暂无可播放线路并禁用立即播放 | `UNAVAILABLE`、`DEGRADED` 或 `EmptyPlayableSources` |
| 14 | URL 安全与 DNS 建连绑定 | 测试私网、环回、链路本地、组播、保留地址、IPv6 转换地址与歧义 IP；DNS 多地址中含禁用地址、证书有效但主机名错误、重定向到未校验地址；任一解析地址被禁即拒绝，每跳重新解析，按已校验 IP 建连并保持原主机名与 SNI | `TlsOrSafetyReject`；不重试该目标 |
| 15 | 熔断不误杀离线与半开探测 | 注入无网、本地 DNS 故障、请求取消与单次超时；再注入重复上游失败；前置错误不计入熔断，目录站点、播放 Provider 与签名会话三层独立计数，熔断仅驻留内存，主动重试或重新进入触发一次半开探测 | 可恢复错误为 `Retryable`；打开时动作 `Unavailable` |
| 16 | 孤儿来源下线降级 | 历史、收藏或续播引用的站点或来源已下线；保留基础标题、封面与逻辑引用，显示来源已下线，不按片名静默跳站、不自动起播 | `UNAVAILABLE`；动作 `ManualSelect` |
| 17 | 立即播放与选集隔离 | 详情状态依次为 `Idle`、`Loading`、`Loaded(groups)`、`Ambiguous`、`NoMatch`、`Failed`，并在 `Loaded` 时修改选集；只有 `Loaded(groups)` 且存在 `AVAILABLE` 或 `DEGRADED` 来源时立即播放可用，选集状态不反向改写主操作 | 禁用状态不得用旧选集或默认来源代播 |

## 3. 自动择优与播放期验收矩阵

以下矩阵以内存实现、假时钟与模拟播放器状态验证，不依赖真实站点或真实网络。真实播放器回调与外部站点行为在第 8 节实测确认。

| 编号 | 验收项 | 输入与通过标准 |
|---|---|---|
| 1 | 严格匹配与版本冲突 | 同名同年的导演剪辑版与加长版、电影与剧集、季号或集号不一致、OVA 或特别篇、缺可信年份；只有同作品、同季、同集、同媒体类型且版本一致且通过严格匹配的候选进入自动池；缺可信年份退回当前来源线路 |
| 2 | 自动池硬门禁 | 候选同时包含 `OPEN`、`UNAVAILABLE`、`UNVERIFIED`、已知 `GeoOrRoleBlocked` 与健康候选；硬门禁在画质比较前剔除，不为被剔除候选发起准备请求 |
| 3 | 稳定基线零等待 | 可靠历史达到稳定 1080p，当前候选 1080p，另有带“4K”宣传标签但无实际观测的在途候选；立即零额外等待起播，不以标签等待 |
| 4 | 有界升级等待 | 当前候选稳定 720p，高置信度 1080p 候选推进假时钟到 500 ms 后才返回；最多等待 500 ms，到期用当前最优候选起播，迟到候选不阻塞首帧，稳定期不因画质更高主动切源 |
| 5 | 冷启动不盲等 | `sampleCount < minSamples` 且无历史画质证据、多个候选可用；首个可用候选先通即播，不空等 500 ms，播放期样本逐步建立历史健康 |
| 6 | 全局截止、并发与取消 | 默认并发 2 路、必要时第 3 路，设置独立全局截止时间；注入取消、旧世代与迟到准备结果；不超并发上限，截止时间取消未完成准备，旧世代与取消结果不进入交接，到期只用已就绪候选 |
| 7 | 单播放器与 one-shot 交接 | 预读 HLS 清单经重定向到最终 playlist URI，清单含相对分片与相对密钥，同一结果被请求两次并注入取消与旧世代；始终只有一个真实 `ExoPlayer` 会话，清单仅在内存持有，带 `generation`，单次消费后删除，交接保留最终重定向 URI |
| 8 | 签名 401/403 先重取再跨源 | 当前签名来源返回 401 或 403，另存在严格匹配可用来源；当前来源先在单集预算内重取一次，预算耗尽后才允许跨源，签名 URL 不跨会话复用、不持久化 |
| 9 | 稳定期不因纸面画质切源 | 稳定播放 1080p，备用候选仅有“4K”宣传标签，再注入不可恢复 HTTP 或网络错误、连续加载超时、持续严重重缓冲与持续播放器故障；纸面画质不触发切换，只有满足条件的故障才在自动池内转移 |
| 10 | 时间轴续播证据 | 新旧来源同作品、同季、同集，仅总时长接近或目标位置超过新资源有效时长，或目标位置无法加载；时长接近不足以证明可续播，证据不足时从头播放并提示或交人工；证据完整时续播成功并给出非阻塞轻提示 |
| 11 | 不连续标记与观测口径 | HLS 含 `#EXT-X-DISCONTINUITY`，分别记录 TTFB、TTFF、`ttfbMs` 与首帧；不将不连续标记判为广告或质量扣分，TTFB 与 TTFF 分开，当前 `ttfbMs` 未接入时为 `null`，画质排序使用实际视频规格与观测，宣传标签只作弱参考 |
| 12 | 质量统计隐私与污染 | 注入无网、本地 DNS 故障、取消与正常播放，检查 `(siteKey, providerId)` 聚合、衰减、最小样本、容量与 schema 升版；前置失败不降低健康分、不计熔断，持久化内容不含签名 URL、Token、Cookie、完整查询串、请求头或凭据 |
| 13 | L1 单主目录与跨站补充卡 | 启用开关开启与关闭的多个站点、分类分页、严格匹配的跨站同作品、无搜索能力站点；L1 只有一个主目录与一套分类分页，不出现默认手动站点切换 Tab，补充卡仅来自开关放行且有搜索能力且严格匹配的站点 |
| 14 | L2 隐藏站点名与立即播放 | 打开自动池作品详情，状态依次为 `Idle`、`Loading`、`Loaded`、`Ambiguous`、`NoMatch`、`Failed`；L2 隐藏底层站点名与 Provider 展示名，保留立即播放与选集，禁用条件下列表不明示可播来源名 |
| 15 | L3 更多菜单与人工接管 | 默认不展示线路墙；“更多”菜单显示“自动（当前：…）”与人工兜底切换，人工接管后状态可解释，可返回自动；L2 不因兜底菜单暴露站点名 |

`VodCrossSiteMatcher`、`VodAutoSourceSelector`、`VodSourceQualityStore`、`VodCandidatePreparationCoordinator`、`VodPlaybackStatsTracker` 与 `VodPlaybackFailoverController` 的离线单测覆盖上述契约；`VodCandidatePreparationCoordinator` 的最终接线、播放统计与 TV 共享播放壳由装配测试和真机验收补充，不以离线通过替代真实播放验证。

## 4. 脱敏 Fixture 规范与清单

### 4.1 目录与命名

- 站点 Fixture 统一放在 `app/src/test/resources/vod/<siteKey>/`；新增跨站共享夹具时放在 `app/src/test/resources/vod/shared/`。当前跨站守卫主要使用内存构造的合成结构，不要求为每项守卫创建单独资源文件。
- 文件名使用小写字母、数字与下划线，格式为 `<stage>_<scenario>.<ext>`；内容只保留页面结构、JSON 包络与占位数据，不嵌入可执行采集脚本，不包含真实播放地址。
- 不把探针原件、抓包工具输出、抓取脚本、真实 Cookie 或登录态保存到仓库；`ncat22` 的 `t` Token、`ikanbot` 的 `e_token`、`xingfan` 聚合签名参数只能以脱敏占位值出现。

### 4.2 脱敏自检

| 检查项 | 要求 |
|---|---|
| Cookie 与登录态 | 无 `Cookie` 请求头或响应头，无真实会话内容 |
| 鉴权凭据 | 无 `Authorization`、Token、`e_token`、`v_tks` 等真实值 |
| 签名与播放地址 | 无真实签名参数、真实 `.m3u8` 或分片地址，使用 `<REDACTED>` 或 `media.example.invalid` 等不可解析示例域名 |
| 网络地址 | 无真实 IP、真实 CDN 主机与可回放的真实重定向链 |
| 请求头 | 无私人请求头、设备唯一标识、用户标识或邮箱 |
| 页面脚本 | 无抓取逻辑、反调试绕过、地区绕过或外部请求脚本 |
| 上下文 | 保留足够断言结构，去掉真实片名以外的个人信息与活体 ID |

### 4.3 当前资源清单

| 目录 | 文件 | 覆盖内容 |
|---|---|---|
| `vod/ikanbot/` | `catalog_movie_hot.html`、`catalog_movie_page2.html`、`catalog_tv_hot.html`、`getResN_dirty_resData.json`、`getResN_multi_entry.json`、`getResN_multi_entry_reordered.json`、`getResN_source_pruned.json`、`getResN_state_error.json`、`play_detail_missing_mtype.html`、`play_detail_movie.html`、`play_detail_tv.html`、`playlist_aes128_relative.m3u8`、`search_result.html`、`search_result_media.html` | 目录与分页、缺失 `mtype`、嵌套 `resData`、脏地址跳过、相对密钥、搜索与媒体识别 |
| `vod/ncat22/` | `catalog_anime_hot.html`、`catalog_movie_hot.html`、`catalog_tv_hot.html`、`detail_multi_source.html`、`detail_reordered.html`、`play_geo_blocked.html`、`play_inline.html`、`play_malformed_source.html`、`play_missing_source.html`、`play_obfuscated.html`、`playlist_clean.m3u8`、`playlist_mixed.m3u8`、`search_missing_token.html`、`search_with_token.html` | 单页栏目、稳定来源标识、内联播放源、签名字段、地区或角色失败、清单与不连续标记、缺失 Token |
| `vod/pomo/` | `auto_detail_data_routes.json`、`auto_detail_feifan.json`、`auto_detail_fengbao.json`、`auto_detail_fengbao_deleted.json`、`auto_detail_fengbao_missing_episode.json`、`auto_detail_fengbao_netdisk.json`、`auto_detail_fengbao_reordered.json`、`auto_detail_mixed.json`、`auto_detail_tiantang.json`、`auto_detail_xigua.json`、`catalog_anime_hot.html`、`catalog_movie_hot.html`、`catalog_tv_hot.html`、`detail_missing_title.html`、`detail_multi_source.html`、`detail_reordered.html`、`play_geo_blocked.html`、`play_inline.html`、`play_malformed_source.html`、`play_missing_source.html`、`play_obfuscated.html`、`search_ambiguous.json`、`search_data_routes.json`、`search_fengbao.json`、`search_fengbao_tiantang.json`、`search_not_found.json`、`search_page.html`、`search_single_source.json`、`search_xigua.json` | 两段式聚合、匹配四态、来源裁决、网盘边界、缺集不补造、分类与替代播放页 |
| `vod/xingfan/` | 当前无独立资源文件；`XingfanParserTest` 使用内联脱敏 HTML 与 HLS 样本 | 目录与搜索解析、静态播放页、聚合响应、挑战页与清单边界；新增文件遵守同一规范 |

## 5. 纯 JVM 单测验收矩阵

下表合并内容模型、元数据路由、可用性、播放协议与界面策略的离线验收项。标为“实现时新增”的项目当前没有独立生产实现或测试类，作为契约冻结与后续实现的完成条件，不能视为已通过。

| 范围 | 验收项 | 纯 JVM 断言 | 当前覆盖或状态 |
|---|---|---|---|
| 站点与门禁 | 站点 profile、能力位、策略注册与不可变注册表 | 未注册策略标识 fail-fast；关闭站点不进入注册表、不创建加载器；顺序为 `ikanbot` → `ncat22` → `xingfan`，`pomo` 默认关闭 | `IkanbotSiteProfileTest`、`Ncat22SiteProfileTest`、`PomoSiteProfileTest`、`VodSiteRegistryTest`、`B1HostWiringGateTest` |
| 站点与门禁 | 目录加载器与来源适配器 | `ikanbot` 搜索、详情、分页与解析；`ncat22` 单页、内联源、302 校验与 Token 缺失；`pomo` 两段式、来源裁决与禁止解析接口；`xingfan` 既有基线不回归 | `IkanbotCatalogLoaderAndAdapterTest`、`Ncat22CatalogLoaderAndAdapterTest`、`PomoCatalogLoaderAndAdapterTest`、`XingfanAdapterLoaderTest` 等 |
| 规范化实体 | `VodCanonicalWork`、`VodSourceBinding` 字段与存储约束 | 实体只保存无凭据逻辑键；绑定缓存拒绝 `.m3u8`、签名 URL、Token、Cookie、请求头；失效绑定不命中播放 | 设计验收；当前以 `VodMultiSiteModelsTest` 的模型边界为基础，实现时新增提供方实体测试 |
| 元数据路由 | 三级路由、TMDB 与豆瓣隔离 | 有效 TMDB Token 优先，失败回退豆瓣，再回退三源直搜；TMDB API Bearer 不发往图片反代；非法反代基址拒绝；豆瓣 `403`、`429`、挑战页触发熔断且不绕过，熔断期间缓存命中可只读；只有 `doubanio` 精确主机海报请求带 Referer | 实现时新增 |
| 匹配与补位 | `VodWorkMatcher` 与严格匹配 | 规范名、别名、年份容差、媒体类型与季号硬否决、集数佐证；`EXACT_MATCH`、`AMBIGUOUS`、`NOT_FOUND`、`INSUFFICIENT_METADATA` 四态；异版本、异季、异集不合并 | `VodCrossSiteMatcherTest`、`PomoMatcherTest`；通用提供方匹配器实现时扩展 |
| 播放协议 | `VodEpisodeRef`、候选选择与会话错误 | `playPageUrl` 只表示播放页而非媒体地址；候选按优先级稳定过滤安全 HTTPS；空候选快速失败；404、410、401、403、429、5xx 与超时映射符合状态机 | `VodProtocolTest`、`VodSitePolicyAndErrorTest`、`VodEpisodeListParserTest` |
| 播放会话 | 双层世代、重解析预算、时间轴与结束态 | 切集或停止递增会话世代，切线或重解析递增加载世代；预算内 401、403、410 重取一次；404 不重取；未知时长不减法、不启用 seek；`STATE_ENDED` 不重试、不自动下一集 | `VodStabilitySessionTest`、`B1FailoverControllerTest`、`VodTimelineContinuityPolicyTest` |
| 可用性与质量 | 负缓存、熔断、质量统计与 one-shot | 无网、DNS、取消、瞬时超时不写负缓存、不计熔断；仅确定性失败写入；质量按站点与 Provider 聚合，持久化无凭据；清单单次消费且保留最终重定向基址 | `VodLineNegativeCacheTest`、`VodCircuitBreakerCleanupTest`、`VodSourceQualityStoreTest`、`B1FileQualityStoreTest`、`VodOneShotManifestHandoffTest`、`VodCandidatePreparationCoordinatorTest` |
| 统计与时间轴 | `VodPlaybackStatsTracker` 与故障转移 | 首帧后累计播放时长、重缓冲门禁、`ttfbMs = null` 不冒充 TTFB、首帧与 TTFB 分开记录；跨源上下文默认 `timelineEvidenceVerified = false`，证据不足从头起播 | `VodPlaybackStatsTrackerTest`、`VodTimelineContinuityPolicyTest`、`B1FailoverControllerTest` |
| 界面策略 | 入口、分页、搜索、详情、抽屉与返回 | 只有门禁放行且页面可见时显示入口；单主目录与跨站补充卡片；无站点名泄漏；20 集分段与条件下一集；返回按锁屏、选集或线路浮层、播完态、控制层与详情层级仲裁；无死按钮 | `VodEntryVisibilityPolicyTest`、`VodMultiSiteUiPolicyTest`、`VodInteractionTest`、`VodUiReducerTest`、`VodSearchUiReducerTest`、`VodDrawerChunkPolicyTest` |
| 安全与持久化 | URL、DNS、重定向、快照与海报缓存 | 地址安全纯函数与 DNS 已校验 IP 建连；重定向 hop 上限、跨 Host 清头；旧 schema 快照丢弃；海报缓存原子写、坏条目冷却与占位 | `VodUrlSafetyHardeningTest`、`DnsPinnedSocketConnectorTest`、`PinnedHttp1ControlClientTest`、`VodStabilityHttpPolicyTest`、`VodCatalogSnapshotStoreTest`、`VodPosterCacheTest`、`VodCacheGuardTest` |

## 6. 稳定性与一致性验收矩阵

本矩阵是播放管线、HTTP、缓存与并发的实现级验收，与第 2 节公共守卫互补。纯 JVM 可覆盖的条目在 `test` 层运行；回环播放与设备生命周期在 `androidTest` 或真机执行。回环桩只是测试注入，生产 `VodUrlSafetyPolicy` 始终拒绝回环、私网与保留地址。

| 编号 | 验收项 | 通过标准 | 层级 |
|---|---|---|---|
| 1 | 地址安全纯判定 | HTTPS 强制；拒绝 `userinfo`、私网、环回、链路本地、组播、保留地址、IPv6 转换与歧义 IP；不回退到明文 HTTP | 纯 JVM |
| 2 | 重定向手动跟随 | 控制客户端不自动跟随；每跳重新解析并校验 Location 与目标 IP；跨 Host 清空旧头；跳数上限后抛出当前错误 | 纯 JVM |
| 3 | Range 生成与解析 | 206、200、416、非法 `Content-Range` 与长度不一致均按纯函数断言；不在未知长度时伪造片段范围 | 纯 JVM |
| 4 | 非 2xx 映射 | 401、403、404、410、429、5xx 的码值与阶段类型透传；连接关闭后错误码不被重置或误判为成功 | 纯 JVM |
| 5 | 端到端透传与头作用域 | 播放头只进入允许的主机；媒体分片、密钥与海报不携带站点 UA 或 Cookie；403 不触发无限重取 | 纯 JVM与回环 |
| 6 | 退避与切线 | 网络、超时与 5xx 按单线策略退避后切线；正常 `STATE_ENDED` 不重试、不切线 | 纯 JVM |
| 7 | 重解析预算 | 401、403、410 同一来源只重取一次；预算耗尽后才跨源；404 与 429 不重解析 | 纯 JVM |
| 8 | 限流终态 | 429 进入明确终态并保留用户重试入口；不写永久失败记录，不无限循环 | 纯 JVM |
| 9 | 双层世代 | 播放器迟到状态、错误、首帧、缓冲与解析回调都核对世代；旧世代不更新 UI、不写入统计或缓存 | 纯 JVM与设备 |
| 10 | 位置恢复异常时长 | 已知时长按边界夹紧；未知时长 `C.TIME_UNSET` 不进行减法、不 seek；目标超出有效时长则从头并提示 | 纯 JVM |
| 11 | 会话缓存并发 | 锁内读与记代次、锁外解析、锁内比对代次后写回；失效或清空不持锁递增代次；无死锁、无旧结果回写 | 纯 JVM |
| 12 | 目录并发与乱序 | 首屏失败不当作空目录；刷新失败保留旧列表；分页升序稳定去重；旧世代不拼入新快照 | 纯 JVM |
| 13 | 回环播放开放范围 | 测试连接只放行测试注入的回环 HLS/MP4；生产 URL 策略拒绝回环；清单成功后只创建一个播放器 | 设备/回环 |
| 14 | 播放器生命周期 | 停止、切集、退出与重建均释放播放器、注销监听与定时器，不残留回调，不重复起播 | 设备/回环 |
| 15 | 播放统计 | 首帧前不累计播放时长，首帧后按 `isPlaying` 区间统计；重缓冲门禁生效；TTFB 与 TTFF 不混用，`ttfbMs` 未接入保持 `null` | 纯 JVM与设备 |
| 16 | 时间轴与来源转移 | 未验证时间轴不静默续播；跨源证据不足从头；有证据时提示；同源重取保留时间轴，跨源重建证据 | 纯 JVM与设备 |
| 17 | 直播零回归 | VOD 开关、路由、缓存、播放器与 UI 改动不改变直播频道加载、切换、播放与现有守卫；双端布局与焦点基线不回退 | 纯 JVM与设备 |

## 7. 双端工程验收清单

下表同时覆盖手机端与电视端，并保留 `OP5D2BL1` 设备复核。工程验收使用本地回环或注入门禁，不依赖外部站点；外部站点实测按第 8 节逐站执行。`pomo` 的生产开关保持关闭，本地离线测试只通过测试装配验证其契约。

| 编号 | 端与设备 | 验证步骤 | 通过标准 |
|---|---|---|---|
| C1 | 手机端、电视端 | 在测试装配或门禁注入下分别关闭、开启站点开关，核对入口显隐并尝试直达 VOD 路由 | 关闭时入口不显示且直达拒绝；开启时入口出现并可进入；直播既有入口无异常变化 |
| C2 | 手机端 | 从直播主界面进入影视分页，观察 `ViewPager` 挂载与懒加载，再切回直播并再次进入 | 首次被选中的进入路径只创建一次影视页；未进入前不发起 VOD 请求；切回与重进不残留旧请求 |
| C3 | 电视端 | 使用遥控器方向键、OK 键与返回键进入影视、切换栏目、打开详情并逐层返回 | 焦点路径可预测，焦点环不被裁切，返回按层级回退且不误退应用，无触控依赖 |
| C4 | 手机端、电视端 | 在 L1 跨站补充卡片设置站点 A 的慢准备，切到 B 后返回；再从 L3“更多”菜单执行人工切换 | L1 无默认站点 Tab；A 的迟到准备被取消或丢弃，B 状态独立；人工切换有效且可回到自动 |
| C5 | 手机端、电视端 | 从 L1 或跨站卡片打开详情，观察来源状态，并展开 L3“更多”菜单 | L2 隐藏底层站点名；立即播放与选集状态一致；L3 显示自动当前状态与可用人工来源，不展示 `UNVERIFIED` 来源 |
| C6 | 手机端、电视端、`OP5D2BL1` | 对 `ikanbot`、`ncat22`、`xingfan` 各选一部作品，至少一条线路起播；复核既有 `xingfan` 基线 | 每个生产放行站点至少一条线路持续出画；失败显示脱敏错误，不崩溃；`pomo` 在关闭状态不出现 |
| C7 | 手机端、电视端 | 播放中制造签名 401 或 403 与不可恢复加载失败，观察同源重取和跨源转移 | 当前签名源先重取一次，预算耗尽后只在严格匹配自动池内转移；不无限重试、不替换孤儿源、不绕过地区或角色限制 |
| C8 | 手机端、电视端 | 在 L3 打开选集切集，在 L2 观察来源集数不一致 | 选集只显示实际返回集；不补造缺集；切集建立新会话并保持自动或人工状态；立即播放与选集互不改写 |
| C9 | 手机端、电视端 | 从 L3 返回 L2、从 L2 返回 L1、从 L1 返回直播，并执行前后台切换与恢复 | 返回层级、站点、栏目、作品与选集状态符合预期；恢复不重复起播、不丢失当前会话 |
| C10 | 手机端、电视端、`OP5D2BL1` | 执行既有直播回归矩阵并对比基线 | 直播频道、切换、播放、画中画与现有守卫无回退，VOD 状态不影响直播 |
| C11 | 手机端、电视端、`OP5D2BL1` | 保存 L1、L1.5、L2、L3 截图，记录 Fixture 名称与脱敏日志 | 截图包含入口、单主目录、跨站补充卡、详情隐藏站点名、L3“更多”菜单与自动状态、播放页；日志无 Cookie、Token、签名 URL、真实 IP 与个人标识 |
| C12 | 仅 `OP5D2BL1` | 重复 C2、C4、C6、C8、C9 的冒烟步骤并记录设备状态 | 屏幕方向、密度、触控与焦点行为一致；恢复测试前系统设置，留存设备信息与软件版本 |

## 8. 外部站点实测清单

当前生产装配放行 `ikanbot`、`ncat22`、`xingfan`；它们仍需逐站复核页面结构、签名、重定向与起播稳定性，作为后续改版或停用的依据。`pomo` 保持关闭，只有完成离线与外部实测并显式放行后才可加入生产集合。

| 范围 | 实测内容 | 通过标准 |
|---|---|---|
| `ikanbot` | 目录分页、搜索首屏与真实分页、详情 `mtype`、`getResN` 多入口、相对密钥与 CDN 分片 | 至少一条线路起播；缺失字段与脏地址按契约降级；站点头不进入密钥与分片 |
| `ncat22` | 栏目单页、详情选集、内联 `playSource`、302 公网 IPv4、签名过期重取、搜索 `t` Token | 起播与重取符合预算；302 每跳安全校验；搜索未闭环前不宣称稳定可用 |
| `xingfan` | 四栏目目录与 `index-N` 分页、搜索首屏与第 N 页、详情线路面板、`hub/resolve`、挑战页与清单播放 | 既有线路持续起播；`back.playerla.com` 挑战页不绕过；广告片段与不连续标记按原样播放 |
| `pomo` | 仅测试装配下的两段式搜索、来源裁决、网盘边界与禁止 `parse` 接口 | 生产不出现入口与可播来源；不调用 `parse`；无法验证的来源保持 `UNVERIFIED` |

外部实测的截图、脱敏日志与设备信息按 C11 留档。任一站点的协议发生变化时，先补 Fixture 与单测，再决定是否收紧或放开对应开关。

## 9. 失败语义与风险

### 9.1 统一动作映射

数据层与播控层的错误统一映射到四个动作，界面不转发上游原始错误文本。

| 错误枚举或状态 | 统一动作 | 说明 |
|---|---|---|
| `NetworkUnavailable` | `Retryable` | 显示网络错误与重试入口，不计入熔断 |
| `Timeout(stage)` | `Retryable` | 单次超时波动不计熔断，显示重试入口 |
| `HttpStatus(code, stage)` | `Retryable`、`SwitchSource` 或 `Unavailable` | 目录与详情临时失败为 `Retryable`；解析与播放页在预算内重试，预算耗尽后为 `SwitchSource`；媒体 404 与 5xx 为 `SwitchSource`；不可恢复 4xx 为 `Unavailable` |
| `TlsOrSafetyReject(reason)` | `Unavailable` | 不重试，显示资源不可用 |
| `ContractMismatch(stage, missingField)` | `Unavailable` | 标记契约异常，不静默补默认值 |
| `GeoOrRoleBlocked` | `Unavailable` | 不绕过，不伪造地区或角色 |
| `SignedUrlExpired` | `SwitchSource` | 先在同一来源预算内重取一次；耗尽后仅在严格匹配自动池内有候选时跨源，否则人工接管或不可用 |
| `AmbiguousMatch(candidateCount)` | `ManualSelect` | 展示候选并等待人工选择 |
| `NoTrustedMatch` 或 `INSUFFICIENT_METADATA` | `ManualSelect` | 不自动起播，等待人工选择或人工搜索 |
| `EmptyPlayableSources` | `Unavailable` | 保留基础元数据，显示暂无可播放线路 |

来源状态中，`AVAILABLE` 可进入播放，`DEGRADED` 允许展示并尝试播放但需提示，`UNAVAILABLE` 不允许自动播放，`UNVERIFIED` 不得作为可播放来源展示。海报失败只降级占位图，不进入播控错误表。

### 9.2 风险追踪

| 风险 | 影响 | 验证与收口位置 |
|---|---|---|
| 外部站点协议变化、签名失效或长期可用性下降 | 对应站点线路失败，搜索结果或首帧延迟 | 第 9 节逐站实测；站点 `VodSiteGate` 紧急停用 |
| `ncat22` 的 `t` Token、签名有效期与 302 公网 IPv4 行为变化 | 搜索不可用、起播失败或重试浪费 | 第 2、6 节守卫与第 9 节实测 |
| `ikanbot` 的 `#mtype`、`resData` 嵌套、搜索分页或相对密钥变化 | 解析契约失败、密钥越界或线路漏选 | 第 4 节 Fixture、第 5 节解析器单测与第 9 节实测 |
| `pomo` 的来源可用性、网盘边界与地区限制 | 错误来源进入候选池或被误当作播放地址 | 第 4 节 Fixture、第 5 节两段式与匹配验收；保持生产关闭 |
| `xingfan` 的聚合接口或挑战页变化 | 播放页解析失败或清单无法获取 | 第 4 节内联样本与第 9 节实测；不绕过挑战页 |
| 元数据提供方 Token、反代或豆瓣限流泄漏 | 凭据进入日志、缓存或海报请求 | 第 5 节元数据路由验收；实现时强制脱敏与精确主机隔离 |
| 自动池混入错误版本、季或集 | 自动播放错误剧情或跨站误配 | 第 2、3 节严格匹配与门禁验收 |
| 500 ms 升级预算、并发准备与单播放器交接竞态 | 首帧延迟放大、重复请求或重复播放器 | 假时钟、并发与 one-shot 单测；C6、C7 真机 |
| 播放统计、时间轴或缓存污染 | 选源偏移、静默错位、潜在凭据残留 | 第 5、6 节统计与持久化测试；`ttfbMs` 未接入保持 `null`，时间轴证据不足从头 |
| `ViewPager` 懒加载、切站取消或 TV 焦点回归 | 手机串台、重复请求、TV 无法操作 | 第 2、3 节与第 8 节 C2 至 C5、C9 |
| 共享播放壳改动影响直播 | 直播入口、手势或播控回退 | C10 直播回归与双端真机冒烟 |
| 外部测试网络、设备或系统设置残留 | 验收不可复现或影响后续回归 | C11、C12；清理生成产物与恢复系统设置 |
