---
title: VOD 多站验证与真机验收规格
linkTitle: 多站验证
description: 冻结 VOD 多站的许可门禁、脱敏测试口径、跨站守卫测试矩阵、Fixture 资产规范、分期退出条件与真机回归清单
weight: 42
---

本页冻结 VOD 多站的统一验证与验收规格。公共分层、实体契约、请求策略与跨站门禁以[VOD 多站架构设计]({{< relref "/docs/design/vod-multi-site-architecture" >}})为准，协议与内容模型以[VOD P1 接入协议]({{< relref "/docs/design/vod-p1-protocol" >}})和[VOD P2 内容模型与数据流设计]({{< relref "/docs/design/vod-p2-model-and-dataflow" >}})为准；站点事实以[ikanbot 站点接入规格]({{< relref "/docs/design/vod-site-ikanbot" >}})、[ncat22 站点接入规格]({{< relref "/docs/design/vod-site-ncat22" >}})、[pomo 站点接入规格]({{< relref "/docs/design/vod-site-pomo" >}})为准。本页不重复公共契约正文，只冻结验收口径、跨站测试矩阵、Fixture 规范、分期退出条件与真机回归清单。

## 1. 许可门禁与脱敏测试口径

- 离线与单测验收只使用仓库内合成的脱敏 Fixture；测试进程不发起任何真实站点网络请求，也不得把前期外部探针的原始响应、Cookie、Token、签名参数、真实 IP 或私人请求头作为测试资产。
- `VodSiteGate` 的关闭与开启两条路径都必须测试。关闭路径断言站点不进入 `VodSiteRegistry`、不创建加载器与适配器、界面不显示入口、直达路由不可进入；开启路径通过测试替换门禁实现，仅用于验证，不得作为生产默认。
- 三项使用许可（内容访问、播放使用、分发与再传播）未闭合前，`VodSiteGate` 保持关闭；A0 至 B 阶段只做离线 Fixture 与静态/单测验证，不进入真实站点实播。
- 测试日志、断言失败信息与截图不得包含签名 URL、Cookie、Token、真实 IP、用户标识或未脱敏请求头；只记录脱敏错误枚举、阶段名、Fixture 名称与断言结果。
- 真机实播只在三项使用许可闭合、`VodSiteGate` 明确开启且本页第 5 节前置条件满足后执行；门禁关闭时只验证入口隐藏与直达拒绝路径。

## 2. 跨站守卫测试矩阵

下表覆盖架构文档 9.3 的全部用例。输入均为合成 Fixture 或测试注入；完成后按表中“对应错误/状态”断言，界面动作与第 6 节的统一动作映射一致。

| 用例 | 输入条件 | 预期断言 | 对应错误/状态 |
|---|---|---|---|
| 站点隔离 | 站点 A 已加载目录、详情与会话，随后切到站点 B，再切回 A | 切换后只呈现 B 的分区数据；A 的目录、详情、会话不出现在当前界面；A 的在途请求被取消，切回按 A 的分区规则重新进入，不串用 B 状态 | 无错误码；A 旧响应按世代丢弃；`VodCatalogUiState` 为当前站点的 `Loading` 或 `Loaded` |
| 跨站同 `workId` 不碰撞 | 站点 A 与站点 B 都返回相同的 `workId`，先后读取详情、专题与会话缓存 | 目录、详情与会话缓存键均带 `siteKey`；任一站点不命中另一站点的详情、线路或会话；脱敏日志可区分 `siteKey` | 无错误码；缓存未命中按正常加载，不返回他站数据 |
| 来源隔离 | 同一作品存在来源 S1 与 S2；选中 S1 后切换到 S2，并让 S1 的延迟响应晚到 | 只更新当前来源与选集列表；不同来源的 `providerId`、`sourceId` 不串组；S1 的迟到响应不覆盖 S2；同 `providerId` 的不同来源不合并 | 来源级错误只标记对应来源组为 `UNAVAILABLE` 或 `DEGRADED` |
| 非下标稳定标识 | 上游列表插入、删除或重排条目，重复读取同一条目 | 同一内容的 `providerId`、`sourceId` 与 `episodeId` 保持稳定；不使用数组下标、数组位置或展示序号；同 `flag` 多条目生成唯一 `sourceId` | 无错误码；来源分组稳定 |
| 切站恢复与取消竞态 | 站点 A 发起慢请求，用户切到站点 B 后 A 的响应到达，再切回 A | 切站取消 A 的在途请求；迟到响应因世代不匹配被丢弃，不写入 B，也不污染 A 的新会话；切回后不串台 | 取消不计入熔断；世代不匹配响应被丢弃，不产生用户错误 |
| UA 与媒体头隔离 | 配置站点请求头（UA、Referer、站点自定义头），依次触发 m3u8、AES KEY、TS 与海报请求；另验证既有 `xingfan` 兼容路径 | 站点请求头不出现在 Media 与 Poster 请求；仅显式注册的 `xingfan` 兼容路径可发送播放期媒体头，且受 `allowedHeaderHosts` 后缀白名单逐跳过滤；跨主机重定向后清空并重新判定 | 头部泄漏即测试失败；安全拒绝返回 `TlsOrSafetyReject(reason)` |
| GET/POST 与游标扩展 | 适配器分别用 GET 与 POST 取数；分页响应返回非整数 `pageCursor: String?`、`nextCursor` 与 `hasMore` | 底层 HTTP 抽象同时支持 GET 与 POST；控制器与归约器不把游标当整数；分页由 `nextCursor` 与 `hasMore` 驱动；`filterParams` 正确传递 | 无错误码；游标扩展不改变既有整数站点适配器的内部编码 |
| 旧版快照 schema 升版失效 | 读取旧 `schemaVersion` 的 `VodCatalogSnapshotStore` 快照，再以当前 schema 读取 | 旧快照被直接丢弃，不迁移；不把旧 `Int` 页码解释为游标；按当前 schema 重新加载 | 缓存未命中；不作为解析成功返回旧数据 |
| 签名过期重取 | 播放会话的签名地址返回 401、403 或 TTL 到期；同一作品存在或不存在其他可用来源 | 在单集会话重解析预算内重取播放页或解析接口一次；不使用旧签名地址；旧世代响应不覆盖新会话；预算耗尽后按来源可用性切换来源或报错 | 过期归 `SignedUrlExpired`；重取后仍 403 归 `GeoOrRoleBlocked` 或 `HttpStatus(403, MEDIA)` |
| 部分线路失败 | 同一作品有多个来源，其中一个返回 403、500、超时或结构异常，其余来源可用 | 失败只影响对应来源组；其他来源仍显示与可尝试播放；`availability` 按实际为 `UNAVAILABLE` 或 `DEGRADED`；不整站降级 | 来源级 `HttpStatus`、`Timeout` 或 `ContractMismatch`；站点级熔断不误触 |
| 缺集不补造 | 来源 A 的集数少于来源 B；或剧集串含末尾 `#`、中间 `##`、缺 `$`、非法 URL、非 HTTPS 地址 | 只展示实际可解析剧集；末尾单个 `#` 忽略；脏段跳过并计入降级计数；不补造缺失集，不借其他来源剧集填补；全部跳过时来源不可用 | 部分跳过为 `DEGRADED`；全部跳过为 `UNAVAILABLE`；不静默成功 |
| 聚合匹配歧义拒配 | 聚合搜索返回多个满足最小元数据的同名同年候选 | 返回 `AMBIGUOUS` 或 `AmbiguousMatch(candidateCount)`；详情界面为 `Ambiguous(candidates)`；候选对象不含 `VodEpisodeRef` 与播放地址；不自动选首条、不自动起播；“立即播放”禁用 | 动作 `ManualSelect`；`VodSourceGroup` 不进入可自动起播状态 |
| 上游局部不可用 | 某来源为 `UNAVAILABLE` 或 `DEGRADED`，其他来源可用；以及全部来源不可用 | 按来源状态展示，不回退到其他来源；全部不可用时显示暂无可播放线路；“立即播放”按 4.1.1 禁用 | `UNAVAILABLE`、`DEGRADED` 或 `EmptyPlayableSources` |
| URL 安全与 DNS 建连绑定 | 测试 URL 指向私网、环回、链路本地、组播与保留地址、IPv6 转换地址、歧义 IP 表示；DNS 返回多地址且其中一个被禁；证书有效但主机名错误；重定向到未校验地址 | 任一解析地址被禁即整体拒绝；每跳重新解析与校验；按已校验 IP 建连且保持原始主机名与 SNI；错主机名有效证书被拒绝；IP 字面量直接按字面量规则校验；`HostnameVerifier` 与 `endpointIdentificationAlgorithm` 校验生效 | `TlsOrSafetyReject(reason)`；不重试该目标 |
| 熔断不误杀离线与半开探测 | 注入无网、本地 DNS 故障、请求取消与单次超时；再注入重复上游失败并观察恢复 | 前置错误不计入熔断失败率；Catalog Site、Playback Provider 与签名会话三层独立计数；熔断只保存在内存，不自动恢复；用户主动重试或重新切回站点触发一次半开探测，成功关闭、失败重新打开 | 可恢复错误为 `Retryable`；熔断打开时动作 `Unavailable` |
| 孤儿源下线降级 | 历史、收藏或续播快照引用的站点或来源已下线，原站点不返回内容 | 保留基础标题、封面与逻辑引用；显示“该来源已下线”及等价文案；不按片名静默跳到其他站点；不自动起播 | `UNAVAILABLE`；用户可 `ManualSelect` 重新选择站点或来源 |
| 立即播放与选集隔离 | 详情状态依次为 `Idle`、`Loading`、`Loaded(groups)`、`Ambiguous`、`NoMatch`、`Failed`；用户在 `Loaded` 状态修改选集 | 仅 `Loaded(groups)` 且至少一个来源为 `AVAILABLE` 或 `DEGRADED` 时“立即播放”可用；禁用时不得使用旧选集或默认来源回退起播；主操作使用详情级默认引用，选集状态不反向改写主操作 | `Idle`、`Loading`、`Ambiguous`、`NoMatch`、`Failed` 下禁用；歧义与无匹配动作为 `ManualSelect` |

## 3. 脱敏 Fixture 资产规范与清单

### 3.1 目录与命名规范

- 站点 Fixture 建议放在 `app/src/test/resources/vod-fixtures/<siteKey>/`，跨站共享夹具放在 `app/src/test/resources/vod-fixtures/shared/`。
- 文件名使用小写字母、数字与下划线，格式为 `<stage>_<scenario>.<ext>`，例如 `catalog_dianshiju_page1.html`、`play_missing_mtype.html`、`auto_search_ambiguous.json`。同一用例引用稳定文件名，不按日期或抓取序号命名。
- HTML Fixture 只包含页面结构与占位数据，不嵌入可执行采集脚本；JSON Fixture 只包含响应包络与字段结构，不包含真实播放地址。
- 禁止把前期探针原件、抓包工具输出、可运行抓取脚本、真实 Cookie 或登录态保存到仓库。

### 3.2 脱敏自检清单

每个新增或修改的 Fixture 必须通过以下检查：

| 检查项 | 要求 |
|---|---|
| Cookie 与登录态 | 无 `Cookie` 请求头或响应头，无会话存储内容 |
| 鉴权凭据 | 无 `Authorization`、Token、`e_token`、`v_tks` 等真实值 |
| 签名与播放地址 | 无真实签名参数、真实 m3u8 地址与真实分片地址；必要字段使用 `<REDACTED>` 或玩法示例域名 `media.example.invalid` |
| 网络地址 | 无真实 IP、真实 CDN 主机与可回放的真实重定向链 |
| 请求头 | 无私人请求头、用户代理中的设备唯一标识、用户标识或邮箱 |
| 页面脚本 | 不含可执行的抓取逻辑、反调试绕过或外部请求脚本 |
| 上下文 | 保留足够断言结构，但去掉真实片名以外的个人信息与活体 ID |

### 3.3 清单

| 目录 | Fixture 或集合 | 覆盖内容 |
|---|---|---|
| `shared/` | `guard_site_isolation.json`、`guard_cross_site_workid.json` | 站点隔离与跨站同 `workId` 的目录、详情、会话键 |
| `shared/` | `guard_header_isolation.json` | 站点请求头、播放期媒体头、`xingfan` 兼容路径与逐跳白名单 |
| `shared/` | `guard_paging_cursor.json` | GET/POST、非整数 `pageCursor: String?`、`filterParams` 与 `nextCursor` |
| `shared/` | `guard_snapshot_schema_legacy.json` | 旧 schema 快照丢弃与游标化失效 |
| `shared/` | `guard_signed_url_expiry.json` | 401、403、TTL 到期、预算内重取与旧世代丢弃 |
| `shared/` | `guard_dns_binding_cases.json`、`guard_redirect_chain.txt` | 私网与保留地址、DNS 多地址、错主机名证书、逐跳校验、已校验 IP 建连 |
| `shared/` | `guard_circuit_breaker.json` | 离线与取消不计熔断、三层独立计数、手动半开探测 |
| `shared/` | `guard_orphan_source.json` | 孤儿源保留标题封面与“该来源已下线”降级 |
| `shared/` | `guard_playback_action_state.json` | 立即播放禁用条件与选集隔离 |
| `ikanbot/` | 站点文档 6.1 所列 Fixture | 目录、`-p-N.html`、`#mtype`、`resData` 嵌套与相对 `enc.key` |
| `ncat22/` | 站点文档 5.1 所列 Fixture | 栏目、`source-item`、内联 `playSource`、302 公网 IPv4、`#EXT-X-DISCONTINUITY` |
| `pomo/` | 站点文档 5.3 所列 Fixture | 列表、详情元数据、网盘链接边界、两段式聚合与匹配四态 |

## 4. 分期验收退出条件

| 分期 | 范围 | 退出条件 |
|---|---|---|
| A0 | 公共架构、数据模型、请求策略与跨站契约冻结 | 架构文档与三站文档通过人工审核；`check_docs.js` 通过；公共契约与站点文档不冲突；本轮不改 `app/` 源码 |
| A1 | `ikanbot` 站点实现 | 站点 Fixture 的目录、详情、`#mtype`、`getResN` 嵌套解析、相对密钥路径与 `playPageUrl` 约束单测通过；门禁开/关双路径测试通过；零联网请求 |
| A2 | `ncat22` 站点实现 | 播放页静态内联解析、302 逐跳校验、公网 IPv4 字面量、签名过期重取与单页能力单测通过；门禁开/关双路径测试通过；零联网请求 |
| A3 | `pomo` 站点实现 | 聚合匹配四态、歧义拒配、来源解析、失败来源降级、`parse` 端点不被调用与两段式取消/防抖单测通过；门禁开/关双路径测试通过；零联网请求 |
| B | 多站界面装配 | 注册表装配、站点切换、来源分组、懒加载与 `ViewPager` 的 `onPageSelected(VOD)` 衔接通过；全部跨站守卫用例通过；`TvThemeGuardTest` 的 `ac2a`、`ac2b`、`ac2c` 与既有视觉、分层守卫通过；全量门禁与 Zero-Diff 白名单核对通过 |
| C | 真机分站验收 | 三项使用许可闭合且 `VodSiteGate` 开启；在手机端、TV 端与 `OP5D2BL1` 完成第 5 节的回归清单；每站至少一条线路起播冒烟；保留截图与脱敏日志；直播 P4 回归无回退 |

任一阶段未满足退出条件时不得进入下一阶段。A0 至 B 阶段的通过不等同生产可用；C 阶段是真实站点实播的唯一验收入口。

## 5. 阶段 C 真机回归清单

以下清单必须覆盖手机端与 TV 端，并在 `OP5D2BL1` 上留档；真实站点起播、换线与选集操作仅在三项使用许可闭合且 `VodSiteGate` 开启后执行，门禁关闭时只验证入口隐藏与直达拒绝。

| 编号 | 端与设备 | 验证步骤 | 通过标准 |
|---|---|---|---|
| C1 | 手机端、TV 端 | 门禁关闭与开启各一次，核对入口显隐并尝试直达 VOD 路由 | 关闭时入口不显示、直达拒绝；开启时入口出现且可进入；不出现既有直播入口变化 |
| C2 | 手机端 | 从主界面入口进入 VOD 区域，首次进入时观察 `ViewPager` 挂载与懒加载，再切换到其他主页分区 | 首次进入 VOD 页或 `onPageSelected(VOD)` 后才挂载并加载，未进入前不发网络请求；切走与切回不重复创建页面、不残留旧站点请求 |
| C3 | TV 端 | 使用遥控器方向键、OK 键与返回键进入 VOD 区域、切换栏目与返回 | 焦点路径可预测，焦点环不被裁切；返回键按层级返回，不误退主界面；无触控依赖 |
| C4 | 手机端、TV 端 | 在 VOD 内切换站点，并在站点 A 的加载请求未完成时切到站点 B | A 的在途请求取消，迟到响应不覆盖 B；B 的栏目、滚动位置与加载态独立；切回 A 不串台 |
| C5 | 手机端、TV 端 | 打开每个站点的作品详情，观察来源分组、来源状态与不可用来源 | 分组按来源展示，`AVAILABLE`、`DEGRADED`、`UNAVAILABLE`、`UNVERIFIED` 与预期一致；不显示可播放状态的 `UNVERIFIED` 来源 |
| C6 | 手机端、TV 端、`OP5D2BL1` | 对 `ikanbot`、`ncat22`、`pomo` 各选一部作品，至少一条线路起播；以 `xingfan` 作为既有基线检查 | 每个站点至少一条线路进入播放并持续出画；`xingfan` 既有链路不回归；失败时显示脱敏错误，不崩溃 |
| C7 | 手机端、TV 端、`OP5D2BL1` | 播放中制造单一线路失败或签名过期，再触发换线 | 预算内重取一次，失败后切换到其他可用来源；不无限重试、不跨站静默替换；原因可区分来源失败与网络离线 |
| C8 | 手机端、TV 端 | 在播放页打开选集，切换剧集；在详情页观察来源集数不一致 | 选集只展示实际返回剧集；不补造缺失集；切换剧集后保持当前来源；“立即播放”与选集状态互不改写 |
| C9 | 手机端、TV 端 | 从播放页返回详情、返回栏目与返回主界面，并做前后台切换后恢复 | 返回层级与选中站点、栏目、作品和选集状态符合预期；后台恢复不重复起播或丢失当前会话 |
| C10 | 手机端、TV 端、`OP5D2BL1` | 执行既有直播 P4 回归矩阵并对比基线 | 直播频道、切换、播放与既有门禁无回退；VOD 新增状态不影响直播 |
| C11 | 手机端、TV 端、`OP5D2BL1` | 保存每个站点 L1、L2、L3 截图，保存脱敏日志与 Fixture 名称 | 截图包含入口、目录、详情、来源分组与播放页；日志无 Cookie、Token、签名 URL、真实 IP 与个人标识 |
| C12 | 仅 `OP5D2BL1` | 在手机端重复 C2、C4、C6、C8、C9 的冒烟步骤并记录设备状态 | 设备屏幕方向、密度与焦点/触控行为一致；恢复测试前的系统设置；留存设备信息与软件版本 |

## 6. 失败语义总表与风险追踪

### 6.1 统一动作映射

VOD 数据层与播控层的错误统一映射到四个动作；界面按动作选择重试、切换来源、显示不可用或等待人工选择，不透传上游原始错误文本。

| 错误枚举或状态 | 统一动作 | 说明 |
|---|---|---|
| `NetworkUnavailable` | `Retryable` | 显示网络错误与重试；不计入熔断 |
| `Timeout(stage)` | `Retryable` | 单次超时波动不计入熔断；显示重试入口 |
| `HttpStatus(code, stage)` | 按阶段与状态码选择 `Retryable`、`SwitchSource` 或 `Unavailable` | CATALOG 与 DETAIL 的临时失败为 `Retryable`；RESOLVE 与 PLAYBACK_PAGE 在预算内可重试，预算耗尽后为 `SwitchSource`；MEDIA 的 404、5xx 为 `SwitchSource`；无法恢复的 4xx 为 `Unavailable` |
| `TlsOrSafetyReject(reason)` | `Unavailable` | 不重试；显示资源不可用 |
| `ContractMismatch(stage, missingField)` | `Unavailable` | 标记站点或来源契约异常，不静默补默认值 |
| `GeoOrRoleBlocked` | `Unavailable` | 标记站点或来源不可用；不提供绕过、不伪造地区或角色 |
| `SignedUrlExpired` | `SwitchSource` | 先按预算自动重取一次；预算耗尽仍有其他来源则切换，否则 `Unavailable` |
| `AmbiguousMatch(candidateCount)` | `ManualSelect` | 展示候选并等待人工选择；不自动起播 |
| `NoTrustedMatch` 或 `INSUFFICIENT_METADATA` | `ManualSelect` | 不自动起播；等待人工选择或人工搜索 |
| `EmptyPlayableSources` | `Unavailable` | 保留基础元数据；显示暂无可播放线路 |

来源状态与动作的关系：`AVAILABLE` 可进入播放；`DEGRADED` 允许展示并尝试播放但需降级提示；`UNAVAILABLE` 不允许自动播放；`UNVERIFIED` 不得作为可播放来源展示。海报加载失败只降级占位图，不进入播控错误动作表。

### 6.2 风险追踪

| 风险 | 影响 | 验证节点与追踪位置 |
|---|---|---|
| 三项使用许可未闭合 | 阻塞真实站点实播与 C 阶段交付 | A0 门禁声明；C 阶段前置条件 |
| 新站策略标识未注册 | 静默回退到既有站点策略，破坏隔离 | A0 注册表校验；测试守卫与单测 |
| `ncat22` 签名有效期、`t` token 轮换与 302 公网 IPv4 行为变化 | 播放失败、误判地区或重复重试 | A2 Fixture 单测；C6 与 C7 真机冒烟 |
| `ikanbot` 的 `#mtype` 缺失、`resData` 嵌套与相对 `enc.key` 变动 | 线路解析错误、密钥请求越界 | A1 Fixture 单测与请求头隔离 |
| `pomo` 的 `feifan` 状态、`tiantang` 地区限制与匹配规范化未定 | 误配、自动起播错误或来源状态错误 | A3 四态单测；C5 与 C7 |
| `pomo` 两段式聚合请求风暴 | 连续点进多个作品时请求放大、详情卡顿 | A3 取消、防抖与世代合并单测 |
| DNS 建连绑定与裸 Socket HTTP/1.1 实现复杂 | URL 安全绕过、TLS 主机名校验或 framing 缺陷 | `shared/` 安全 Fixture；A0 至 B 全量守卫 |
| `ViewPager` 懒加载与切站取消竞态 | 移动端串台、重复请求或错误覆盖 | B 阶段守卫；C2 与 C4 真机 |
| TV 端方向键焦点与返回层级回归 | 不可操作或误退出 | B 阶段 UI 守卫；C3 与 C9 |
| 上游页面结构变化或反爬策略改变 | Fixture 漂移、解析失败 | 站点文档待核实项；A1 至 A3 与 C6 复核 |
| 真机设备不可用或系统设置残留 | C 阶段无法收尾或影响后续回归 | C11 截图与 C12 恢复设备设置 |
