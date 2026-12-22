---
title: VOD 多源可用优先与自动校验规格
linkTitle: VOD 多源可用优先与校验
description: 定义可用优先三源顺序（ikanbot、ncat22、xingfan）与 pomo 后置开关、跨站搜索可播保证、失效源自动校验状态机及策略隔离契约
weight: 43
---

本页在 [VOD 多站架构设计]({{< relref "/docs/design/vod-multi-site-architecture" >}}) 的基础上，补充并冻结「可用优先三源 + 搜索可播保证 + 自动校验失效源」的运行期调度与校验规格。各单站端点与解析细节以 [ikanbot 站点接入规格]({{< relref "/docs/design/vod-site-ikanbot" >}})、[ncat22 站点接入规格]({{< relref "/docs/design/vod-site-ncat22" >}})、[pomo 站点接入规格]({{< relref "/docs/design/vod-site-pomo" >}}) 与 [meiju 影视源调研]({{< relref "/docs/design/meiju-vod-source" >}}) 为准，跨站测试口径以 [VOD 多站验证与真机验收规格]({{< relref "/docs/design/vod-multi-site-verification" >}}) 为准。本页仅冻结设计契约，不修改 `app/` 源码；运行期具体 TTL 与容量阈值在编码落地后统一收口至 [版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

> [!IMPORTANT] 工程门禁与安全边界
> 所有第三方公开站点均受 `VodSiteGate` 工程开关控制，默认 fail-closed；本仓库不对其内容授权、播放使用与再传播作保证。任何校验与回退逻辑均不得绕过反调试、地区/角色校验或人机验证，也不得弱化直播链路的既有实现与守卫。

## 1. 默认三源优先级与后置开关

多源调度采用「可用优先三源 + 后置观察源」的分层启用策略，避免高不确定性聚合源拖慢首帧或污染搜索结果：

| 优先级 | 站点标识（`siteKey`） | 定位与职责 | 默认启用状态 | 异常处置 |
|---|---|---|---|---|
| 1 | `ikanbot` | 首选主可用源，覆盖电影/剧集检索与直链线路解析 | `VodSiteGate` 默认放行 | 单线失败记短期负缓存并同源换线；整站故障顺延至下一优先级 |
| 2 | `ncat22` | 次选可用源，承接 `ikanbot` 缺片、缺集或线路失效后的跨源补位 | `VodSiteGate` 默认放行 | 签名过期在预算内重取一次；重取失败顺延至 `xingfan` |
| 3 | `xingfan` | 稳定兜底源，保留既有主目录与全量检索/播放基线 | `VodSiteGate` 默认放行 | 作为跨源回退终站，保障基础可用性 |
| 后置 | `pomo`（`pomo.mom`） | 观察与后置扩展源，受聚合匹配与上游地区限制影响较大 | 默认由 `VodSiteGate` 关闭（后置开关） | 仅在独立开关显式打开且通过离线/真机验收后参与候选池，不进入默认三源链 |

切换或关闭任一站点开关时，该站立即退出不可变站点注册表 `VodSiteRegistry`，不创建加载器与解析器实例，界面与跨站搜索均不暴露该站入口。

## 2. 搜索聚合去重、匹配与“搜得到且可播”降级规则

### 2.1 聚合去重与标题年份匹配

跨站搜索仅在 `VodSiteGate` 已放行且声明 `search = true` 的站点集合内并发触发，遵循以下去重与匹配边界：

- **规范化主归并键**：以「规范化片名 + 可信年份 + 媒体类型（电影/剧集/动漫/综艺）」作为跨站合并主键；规范化片名统一做全半角折叠、空白收敛与标点剥离，不把清晰度或更新状态角标拼入片名。
- **拒绝优先四态**：沿用 `EXACT_MATCH`、`AMBIGUOUS`、`NOT_FOUND`、`INSUFFICIENT_METADATA` 四态。只有通过 `EXACT_MATCH` 且无季/集与版本剪辑冲突的多站命中，才合并进同一张展示卡片与同一自动播放池；合并卡片内部按默认三源优先级（`ikanbot` → `ncat22` → `xingfan`）保留各站逻辑引用。
- **歧义与缺元数据隔离**：`AMBIGUOUS` 保留独立展示项等待用户人工选择，绝不自动合卡或自动选首条；缺少片名或可信年份的 `INSUFFICIENT_METADATA` 仅可作为单站独立卡片展示，不参与跨站自动合并与跨源代播。

### 2.2 “搜得到且可播”降级规则

为避免用户点开搜索卡片后落入空选集或死链，检索展示与起播准备遵循以下分层降级规则：

1. **静态预检过滤**：进入合并卡片的各站命中先过静态字段与协议预检；明确缺失必需字段或已知处于整站熔断 `OPEN` 的站点，不排在首播位。
2. **多命中顺延可播**：同一合并卡片内，若优先级 1（`ikanbot`）在详情或解析阶段返回 `EmptyPlayableSources`、`ContractMismatch` 或全部线路命中负缓存，自动顺延至优先级 2（`ncat22`）；若仍不可播，继续顺延至优先级 3（`xingfan`）。
3. **单站无兜底保护**：若该作品仅单站命中或所有命中源均无可用线路，详情页保留基础片名、封面与简介元数据，显式提示“暂无可播放线路”并禁用“立即播放”，禁止静默替换为同名不同年份或不同季的作品。
4. **缺集不补造**：某站某集缺失时，跨源仅在通过同作品、同季、同集严格校验的其他命中站中查找对应集；找不到则如实呈现缺集，不拼造占位剧集。

## 3. 自动校验状态机与失效源治理

### 3.1 状态流转

```mermaid
stateDiagram-v2
    [*] --> StaticPrecheck: 用户触发起播或切集
    StaticPrecheck --> NegativeCacheFilter: 字段与协议合法
    StaticPrecheck --> NextLineOrSource: 字段缺失或协议非法
    NegativeCacheFilter --> StartPlayback: 未命中负缓存
    NegativeCacheFilter --> NextLineOrSource: 命中短期负缓存
    StartPlayback --> Playing: 首帧就绪
    StartPlayback --> SameSourceRetry: 起播失败或 401/403/410
    SameSourceRetry --> StartPlayback: 签名重取或同源换线成功
    SameSourceRetry --> CrossSourceFallback: 同源线路耗尽
    CrossSourceFallback --> StaticPrecheck: 切至下一精确匹配站点
    CrossSourceFallback --> XingfanFallback: 优先源均失败且未尝试 xingfan
    XingfanFallback --> StaticPrecheck: 尝试 xingfan 兜底
    XingfanFallback --> TerminalFailure: 兜底仍失败
    NextLineOrSource --> SameSourceRetry: 仍有同源备用线
    NextLineOrSource --> CrossSourceFallback: 同源无备用线
    TerminalFailure --> [*]: 展示错误与人工选源入口
```

### 3.2 静态字段与协议预检

候选线路进入播放前必须通过无网络的纯静态预检：

- **必需字段校验**：站点声明的必需字段缺失时直接返回 `ContractMismatch`，不猜测默认值（例如 `ikanbot` 缺失 `#mtype` 直接判定契约错误，不默认归类为电影或剧集）。
- **协议与地址安全**：强制 HTTPS，拒绝明文 HTTP、带 `userinfo` 的地址以及私网、环回、链路本地、组播与保留 IP；拒绝空串或未解析成功的相对地址。
- **状态门禁**：处于 `UNAVAILABLE`、`UNVERIFIED`、`GeoOrRoleBlocked` 或熔断 `OPEN` 的来源在预检阶段直接剔除。

### 3.3 短期负缓存（失效源记忆）

短期负缓存用于在当前会话内快速跳过已确认失效的线路，减少重复等待：

- **键与作用域**：仅驻留进程内存，以 `siteKey + lineId`（配合当前 `VodEpisodeRef` 逻辑维度或稳定线路标识）为键，不以完整签名 URL 建键，避免查询参数变化导致缓存穿透或泄露凭据。
- **TTL 与容量**：采用单调时钟驱动的短 TTL 与固定容量上限，到期自动失效；具体数值在编码落地时登记至 [版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。
- **写入边界（防误杀）**：仅在上游返回确定性失效（如重取后仍 `403`、`404`、`410`、契约解析失败、清单格式损坏或解码不可恢复）时写入负缓存；**无网络、本地 DNS 故障、用户主动取消与单次瞬时超时绝不写入负缓存**。
- **主动清除**：用户手动点“重试”、手动在 L3 切回该线路，或站点发生 `invalidateSite(siteKey)` 时，立即清除对应负缓存条目，允许重新探测。

### 3.4 三级起播失败回退链

单次起播或切集失败时，按固定顺序执行自动回退，不因纸面画质更高而在稳定播放期间主动切源：

1. **同源换线**：若当前线路为签名地址且遇到 `401` / `403` / `410`，先在单集重解析预算（`reResolveBudget`）内同源重取一次；重取仍失败或非签名线路失败，将该 `siteKey + lineId` 记入短期负缓存，切换至同一来源分组下其余未命中负缓存的候选线路。
2. **跨源换命中**：当前站点的可用线路全部耗尽后，在同一作品、同季、同集且通过 `EXACT_MATCH` 的跨站命中集合中，按默认优先级（`ikanbot` → `ncat22`）切换至下一个尚未尝试且未熔断的站点，重新进入静态预检与起播。
3. **回退 `xingfan`**：若优先源均不可播且合并命中中包含 `xingfan` 的 `EXACT_MATCH` 对应集，最终回退至 `xingfan` 兜底起播；仍失败则进入终态错误，保留用户手动重试与人工切线入口。

### 3.5 世代隔离与签名 URL 不落盘

- **世代隔离**：目录刷新、分类切换、搜索关键词变更、作品详情切换、选集切换、同源重取与跨源回退均持有单调递增世代（`generation`）。任一异步预检、解析或播放准备回调到达时必须同时核对活跃世代与目标逻辑键，过期回调一律静默丢弃，不得写入内存缓存、负缓存或提交给播放器。
- **签名 URL 不落盘**：任何带签名的播放地址、临时 Token、Cookie、播放期请求头与原始解析 HTML 严禁写入磁盘缓存、搜索历史、L1 目录快照、质量统计或日志。跨进程与跨会话仅保留无凭据的逻辑引用 `VodEpisodeRef`。

## 4. 策略注册、按站请求头隔离与海报域名策略

### 4.1 `VodSiteProfileValidator` 新策略标识注册

所有接入站点在启动期与单测守卫期均通过 `VodSiteProfileValidator.requireAllAccepted` 校验，遵循以下注册约束：

- 每个站点的 `VodSiteProfile` 必须显式声明 `schemaVersion`、`parserVersion`、`pagingStrategyId`、`mediaUrlPolicyId`、`headerPolicyId` 与 `imageUrlPolicyId`。
- 新增站点或新增解析能力时，必须先将对应策略标识合入 `VodSiteProfileValidator.Registry`（经 `Registry.merge` 汇总为全站不可变注册表）；**任何未登记的 `parserVersion` 或策略 ID 一律 fail-fast 抛出拒绝异常，严禁静默回退到 `xingfan` 策略**。
- `VodHostWiring` 按 `VodSiteGate` 过滤已通过校验的站点，构建不可变 `VodSiteRegistry`，目录、搜索、详情与播控均按 `siteKey` 分发，不再写死单一站点实例。

### 4.2 按站请求头作用域隔离（UA 不进分片）

请求头按请求类型与域名作用域严格拆分：

| 请求类型 | 站点 UA / Referer 策略 | 域名边界 | 重定向行为 |
|---|---|---|---|
| `Catalog` / `Detail` / `Search` / `ResolveApi` / `PlayPage` | 允许按 `headerPolicyId` 发送该站声明的站点 UA 与必要 Referer | 仅限策略声明的精确站点域名白名单，不使用通配符或后缀放行 | 跨主机 3xx 立即清空旧头，按目标主机重新判定 |
| `Media`（HLS 清单与 `.ts` / 分片） | **严禁透传站点 UA、Cookie 与站点自定义头**；仅既有 `xingfan` 兼容路径按 `allowedHeaderHosts` 后缀白名单发送非鉴权播放头，新站默认空头 | 依赖 HTTPS、DNS 建连 IP 绑定与逐跳安全校验，不绑易轮换 CDN 静态域名 | 每跳清空旧头并重新执行安全校验 |
| `Poster`（海报图片） | **严禁透传站点 UA、Cookie 与播放期媒体头** | 独立 `imageUrlPolicyId` 通道与独立线程池 | 每跳 3xx 复检 HTTPS 与目标地址安全 |

### 4.3 海报域名与重定向策略

- **独立通道与安全复检**：海报加载走独立的 `imageUrlPolicyId` 与 `VodPosterLoader` 线程池，不与目录和播放线程争抢；每跳 3xx 重定向均强制校验 HTTPS 并拒绝私网、环回与保留地址，不强绑静态 CDN 域名白名单以兼容上游图床跳转。
- **缓存与降级**：沿用 [P2 模型与数据流]({{< relref "/docs/design/vod-p2-model-and-dataflow" >}}) 冻结的海报内存 LRU 与 `cacheDir/vod_posters/` 按写入时间淘汰（FIFO，不因读取续期）磁盘缓存；空串、不安全地址、`403` / `410` 或解码异常均清除坏条目、进入会话内短冷却并降级为占位图，不阻塞目录与播放。

## 5. 纯 JVM 单测验收矩阵

后续代码落地须补齐以下纯 Kotlin JVM 单测（全部使用脱敏合成夹具，不入库原始抓包与真实敏感字段）：

| 序号 | 用例 | 核心断言 |
|---|---|---|
| 1 | 默认三源优先级与后置开关 | 默认注册表顺序为 `ikanbot` → `ncat22` → `xingfan`；`pomo` 默认关闭且不进入搜索与自动池 |
| 2 | 搜索去重与拒绝优先 | 相同规范化片名与年份合并为单卡并按三源排序；`AMBIGUOUS` 与 `INSUFFICIENT_METADATA` 不自动合卡、不自动起播 |
| 3 | 搜索可播降级 | 高优先级站无可用线时顺延至次优先级直至 `xingfan`；全站无可用线时保留元数据并禁用立即播放 |
| 4 | 静态预检与负缓存 | 缺失必需字段或非 HTTPS 地址被预检拦截；确定性失败写入 `siteKey + lineId` 负缓存并在 TTL 内跳过；无网与取消不写负缓存 |
| 5 | 三级回退链与世代隔离 | 失败按同源重取/换线 → 跨源换命中 → 回退 `xingfan` 执行；旧世代迟到回调全部丢弃；签名 URL 不落盘 |
| 6 | 策略注册与头隔离 | 未注册策略标识在 `VodSiteProfileValidator` fail-fast 拒绝；站点 UA 绝不进入 `Media` 分片与 `Poster` 请求 |
