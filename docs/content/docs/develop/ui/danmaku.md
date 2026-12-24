---
title: 点播弹幕系统设计
linkTitle: 点播弹幕
description: 点播弹幕的数据源门禁、三层匹配、三类身份与设置作用域、分层关联状态、正交可用性、独立缓存与原生渲染基线，全部条款规划中未实现
weight: 75
params:
  doc_status: planned
---

> [!IMPORTANT] 规划中
>
> 本页全部条款尚未实现，审核通过前不得据此修改业务代码或单元测试。

> [!IMPORTANT]
> 本页所有条款均为规划中（未实现）的设计基线，审核通过前不得修改业务代码。正式接口集成以官方应用审核与客户端凭据安全方案闭环为前提，审核期间只允许使用测试 Fixture 验证本地存储、状态机与渲染内核。

本页固定点播弹幕系统的架构基线：第一版仅接入 dandanplay 弹幕源，仅在手机端点播影视启用，直播流隐藏弹幕入口且不发起匹配。

## 1. 规划中（未实现）

### 1.1 接入原则与范围边界

数据源只有 dandanplay（弹弹play），不引入自建弹幕转发服务。官方应用审核与客户端凭据安全方案未闭环前，不发起正式 API 集成：不硬编码 `AppSecret`，不靠 NDK 混淆伪装安全。审核期间用测试 Fixture 独立验证本地存储、关联状态机与渲染内核，Fixture 与正式接入共用同一套领域接口。

| 维度 | 第一版基线 | 约束与理由 |
|---|---|---|
| 媒体类型 | 仅点播（VOD）启用 | 直播流由 `isCurrentMediaItemLive == true` 判定，直接隐藏入口且不发起匹配 |
| 端侧界面 | 仅手机端 `VodPlayerActivity` | 复用现有 `view_mobile_player_chrome` 与 `chrome_more_panel`，不新增播放器外壳 |
| 平台无关层 | 数据层、领域层与 `DanmakuOverlayView` | 保持平台无关，不依赖具体 Activity 或遥控器按键策略 |
| 电视端 | 正式范围决议：第一版不接入，待 TV VOD 宿主落地后再评估接入 | 基于现网尚无 TV VOD 宿主的正式范围决议，第一版不改 `TvPlayerActivity` 与 `PlayerKeyPolicy`；电视端直播页始终无弹幕入口 |

第一版不包含发弹幕、账号登录、点赞与评论等社区能力、关键词屏蔽、本地文件 Hash 匹配、多弹幕源聚合与云同步。渲染叠加在现有 `SurfaceView` 视频容器之上，层级、手势与字幕遮挡约束见[渲染、时间同步与生命周期](#16-渲染时间同步与生命周期)。

### 1.2 三层匹配与规则约束

作品身份匹配、剧集身份匹配与弹幕可用性检查三层互相独立，禁止用单一布尔值把「关联上了」与「有弹幕可播」混为一谈。绑定版本、确认来源与匹配过程状态同可用性状态分别维护，任一层的失败只在自身状态里体现。

```mermaid
flowchart TD
    Start["手机端点播页进入剧集<br/>且 isCurrentMediaItemLive == false"] --> Work["1. 作品身份匹配<br/>TMDB ID 优先 · 硬性排除与置信度评分"]
    Work --> Episode["2. 剧集身份匹配<br/>季集对齐 · 冲突检测 · 人工确认"]
    Episode --> Avail["3. 弹幕可用性检查<br/>远端检查结果 × 本地缓存状态"]
    Avail --> Bind["写入当前生效绑定版本与最小证据快照"]
    Avail --> Track["按远端 episodeId 写入独立轨道缓存"]
    Bind --> Render["以 Media3 currentPosition 为时间权威 · Canvas 渲染"]
    Track --> Render
```

匹配以准确性优先、人工确认优先：硬性排除条件先过滤明显错配，再以置信度评分排序候选。有 TMDB ID 时优先按 TMDB ID 匹配；无 TMDB ID 时仅允许检索候选并由人工确认，禁止自动绑定；集数冲突禁止自动匹配。允许人工建立单集跨集数映射，该映射只作用于当前单集，不推导出整季偏移。真人影视尽力匹配，不承诺覆盖率。

每个绑定版本独立持有一份最小结构化证据快照，字段包括身份快照、TMDB ID、评分细项、第二候选分、算法版本与确认来源；不永久保存完整原始 API 响应。快照同时用于历史追溯与人工重新确认时比对。

### 1.3 三类身份与设置作用域

现网点播模型以 `VodEpisodeRef` 表达单源播放候选，以 `VodKeys.workKey(siteKey, workId)` 与 `VodEpisodeKey(seasonNumber, episodeNumber)` 表达跨源稳定的作品与季集定位；源码中不存在 `contentId` 字段。以下三类身份职责不同，不得互相替代。

| 身份层次 | 标识 | 作用与复用范围 | 约束 |
|---|---|---|---|
| TMDB 跨站点作品身份 | `tmdb:{mediaType}:{id}` 加剧集或电影标识 | 作品级身份，跨站点复用，作为有 TMDB ID 时的跨站点作品依据 | 以经验证的 `VodExternalId` 为准；仅表示作品本身，不等于远端弹幕剧集 |
| LiveTV 复合逻辑身份 | `VodKeys.contentId(siteKey, workId, VodEpisodeKey)` 确定性投影，有 TMDB ID 时并入 TMDB 作品身份 | 剧集绑定与 `enabledOverride` 的主键，同站点跨播放源复用 | 不另造 ID，不依赖 `sourceId`、`episodeId` 与签名 URL |
| 远端轨道归属 | `dandanplay:{episodeId}:v{parserVersion}` | 弹幕明文缓存归属，按远端剧集独立管理生命周期 | 与 LiveTV 绑定解耦；不同 LiveTV 剧集映射到同一远端剧集时，经身份校验后可复用 |

换源复用按设置作用域区分：同一复合逻辑身份切换播放线路时，自动复用剧集绑定关系与单集 `enabledOverride`；`timeOffsetMs` 绑定到具体播放源 / 视频版本（以当前 `sourceId` 与上游 `episodeId` 标识），**不随换源无条件复用**，新播放源默认无偏移，需要时单独校准。远端轨道复用只遵循远端轨道归属与身份校验，与 LiveTV 侧绑定版本无关。

### 1.4 分层关联状态与正交可用性

关联关系拆为三个独立维度：绑定版本状态表达版本生命周期，确认来源表达生效版本的权威级别，匹配过程状态表达尚未形成生效版本的检索过程。可用性拆为远端检查结果与本地缓存状态两个正交维度，二者均不改写绑定版本。

| 维度 | 取值 | 含义 |
|---|---|---|
| 绑定版本状态 | `ACTIVE` | 当前生效绑定版本，同一复合逻辑身份最多一个 |
| 绑定版本状态 | `SUPERSEDED` | 被新版本原子替换后的历史版本 |
| 绑定版本状态 | `REVOKED` | 用户主动解除的版本 |
| 绑定版本状态 | `INVALID` | 远端身份失效的版本，保留历史并引导重新确认 |
| 确认来源 | `AUTO` | 自动匹配确认，写入前必须通过状态二次校验 |
| 确认来源 | `USER` | 人工确认，优先级最高，自动算法绝不覆盖 |
| 匹配过程状态 | `UNMATCHED` | 无候选、尚未检索或已重置 |
| 匹配过程状态 | `CANDIDATE` | 存在未确认候选；不得覆写已有历史绑定 |

| 远端检查结果 | 含义 | 本地缓存状态 | 含义 |
|---|---|---|---|
| `UNKNOWN` | 尚未发起远端检查 | `MISS` | 本地无该远端轨道缓存 |
| `AVAILABLE` | 远端有弹幕且本次拉取成功 | `VALID` | 缓存未过期且校验通过，可读取 |
| `EMPTY` | 远端确认无弹幕 | `EXPIRED` | 缓存按获取时间与 TTL 判定过期 |
| `TEMPORARILY_UNAVAILABLE` | 超时或限流等瞬时故障 | `CORRUPT` | 缓存解析或完整性校验失败 |
| `AUTH_ERROR` | `401` / `403`，不按普通临时错误持续重试 | — | — |

```mermaid
flowchart TD
    UNMATCHED["UNMATCHED"]
    CANDIDATE["CANDIDATE"]
    ACTIVE["ACTIVE"]
    SUPERSEDED["SUPERSEDED"]
    REVOKED["REVOKED"]
    INVALID["INVALID"]
    UNMATCHED -- "检索到候选" --> CANDIDATE
    CANDIDATE -- "AUTO：无 USER 生效版本且状态二次校验通过" --> ACTIVE
    CANDIDATE -- "USER：人工选择或建立单集跨集数映射" --> ACTIVE
    ACTIVE -- "新版本原子生效，旧版本留档" --> SUPERSEDED
    ACTIVE -- "用户主动解除，不级联删除缓存" --> REVOKED
    ACTIVE -- "远端身份失效，保留历史" --> INVALID
    INVALID -- "重新检索候选，不覆写已有历史版本" --> CANDIDATE
    REVOKED -- "重新检索候选" --> CANDIDATE
```

核心不变量在编码与单测中逐条守卫：同一复合逻辑身份最多一个 `ACTIVE` 绑定版本；历史绑定版本完整保留，不做条数上限裁剪，每个版本独立持有一份最小结构化证据快照。`USER` 确认来源优先级最高，自动算法绝不覆盖 `USER` 生效版本；`USER` 加 `EMPTY`、`TEMPORARILY_UNAVAILABLE`、`AUTH_ERROR`、解析失败、`EXPIRED` 或 `CORRUPT` 均不得删除或失效已有绑定版本。`AUTH_ERROR` 不按普通临时错误持续重试，待凭据或授权恢复后再触发远端检查。远端身份失效时把绑定版本标记 `INVALID`、保留历史并引导重新确认；未确认 `CANDIDATE` 不覆写已有历史绑定；恢复历史时仅恢复绑定关系，并重新检查远端结果与本地缓存。远端检查结果与本地缓存状态正交：远端 `TEMPORARILY_UNAVAILABLE` 或 `AUTH_ERROR` 时本地 `VALID` 仍可继续展示，`CORRUPT` 仅影响缓存读取，不影响绑定。

### 1.5 原子存储与缓存独立生命周期

存储对齐现网零数据库架构，不引入 Room、SQLite 或 DataStore，沿用 `VodMetadataDiskCache` 模式：`synchronized(lock)` 串行化、临时文件写入、`fsync` 后 `renameTo` 原子替换。一次替换中把旧绑定版本置为 `SUPERSEDED` 并激活新版本；`AUTO` 写入前二次校验当前绑定状态与确认来源，防止并发结果覆盖人工选择。配置、绑定历史与轨道缓存的具体磁盘落点、归属类与重启后行为统一收在[存储边界总表]({{< relref "/docs/develop/data#storage-boundary-table" >}})，本页不复制表格。

严禁落盘播放 URL、签名参数、播放会话 Token、Cookie、AppSecret 与完整原始 API 响应；每个绑定版本只落最小结构化证据快照。

弹幕轨道缓存按 `dandanplay:{episodeId}:v{parserVersion}` 归属远端剧集，与 LiveTV 绑定解耦。`parserVersion` 表示解析格式版本，仅在该缓存结构不兼容时递增，使旧格式缓存键自然失效；远端数据新鲜度由获取时间与 TTL 单独判定，与 `parserVersion` 正交，过期对应本地缓存 `EXPIRED`。缓存采用 TTL、LRU、容量上限与原子写入；内存维护 `InFlightRequests` 去重并发下载。保护规则：正在播放、正在下载、正在写入的轨道均不可被 LRU 清理；临时文件写入完成（`fsync` 与 `renameTo` 成功）前不可读；下载完成时即使绑定已解除，仍允许安全写入独立缓存。默认阈值与缓存参数以[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})为唯一权威，本页不重复数值。

### 1.6 渲染、时间同步与生命周期

渲染采用原生 `View + Canvas`、离屏 `Bitmap` 缓存与 `Choreographer` 驱动。在 `activity_vod_player.xml` 中，`DanmakuOverlayView` 作为 `vodPlayerView`（内部承载 `SurfaceView`）之上的同级 Overlay、`vodChrome` 之下，`clickable=false`、`focusable=false`，背景透明且禁用软件层模糊，保证单击、双击、滑动手势与控件点击穿透；底部预留字幕安全带，避免遮挡内嵌字幕。无活动弹幕时停止帧回调并释放离屏缓存。最终层级表现以真机验证为准，覆盖 `SurfaceView` 独立合成、手势穿透与字幕遮挡。

时间同步以 Media3 `currentPosition` 为唯一时间权威，由 `Player.Listener` 读取并驱动每帧弹幕位置计算；单调时钟插值仅作为真机性能验证出现抖动时的可选实现优化，不作为基线架构。渲染时间按当前播放源 / 视频版本的 `timeOffsetMs` 偏移，并由复合逻辑身份的 `enabledOverride` 覆盖全局开关。

```mermaid
flowchart TD
    Start["onPlaybackSessionStarted<br/>复用 sessionPlanner.currentSession"] --> Gate{"isCurrentMediaItemLive<br/>或 sessionId 过期？"}
    Gate -- "是" --> Hide["隐藏入口 · 停止帧回调 · 解绑监听"]
    Gate -- "否" --> Attach["绑定 ExoPlayer 与 Player.Listener<br/>读取 contentId、enabledOverride 与当前源 timeOffsetMs"]
    Attach --> Match["三层匹配与轨道加载<br/>InFlightRequests 去重"]
    Match --> Draw["DanmakuOverlayView · 以 currentPosition 为时间权威 · Canvas + Choreographer"]
    Draw --> Switch["切集 / 换源 / onPlayerChanged(null)"]
    Switch --> Cancel["取消旧会话子作业 · removeListener 旧 player · 停止帧回调"]
    Cancel --> Start
```

`playbackSessionId` 直接复用现有 `sessionPlanner.currentSession()` 与 `VodPlayerActivity.sessionGeneration`，不另建会话 ID；切集、换源与播放器实例更换时按代际取消旧作业与帧回调，所有异步匹配结果与状态回调均校验会话代际。

> [!WARNING] 编码前置修复项
> 实现弹幕接线前，`VodPlayerActivity.onPlayerChanged` 需先对旧 `ExoPlayer` 执行 `removeListener`，再绑定新实例与注册新监听，避免旧实例回调串入新会话。

### 1.7 验证口径与门禁顺序

文档先于代码：本页与关联文档经人工审核通过后，才进入业务代码与单测实现。官方审核与客户端凭据安全方案闭环前，仅以测试 Fixture 验证本地存储、状态机与渲染内核，不发起正式接口请求。

| 验证层 | 覆盖范围 |
|---|---|
| 纯 JVM 单测 | `contentId` 跨源稳定、三类身份与设置作用域、三层匹配与最小证据快照、绑定版本状态 × 确认来源 × 匹配过程状态、远端检查结果 × 本地缓存状态正交不变量、`USER` 不被 `AUTO` 覆盖、完整历史版本保留、原子替换与写入前二次校验、缓存 `parserVersion` 与 TTL 及保护规则 |
| 真机回归 | `activity_vod_player.xml` 同级 Overlay 层级与 `SurfaceView` 合成、单击与滑动手势穿透、字幕安全带、以 `currentPosition` 为时间权威下的切集与换源无旧弹幕串台、直播入口隐藏 |

具体命令行与构建门禁见[命令与调试契约]({{< relref "/docs/reference/commands" >}})；通用测试分层见[测试体系与真机回归]({{< relref "/docs/develop/testing" >}})。

## 相关文档

- [数据架构：结构、处理与存储]({{< relref "/docs/develop/data" >}})——存储边界总表与点播数据契约
- [版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})——弹幕默认阈值与缓存参数
- [点播播放交互]({{< relref "/docs/develop/ui/vod-interaction" >}})——手机端控制栏与更多面板接线
- [点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})——切集、换源与会话代际
- [开发路线图]({{< relref "/docs/develop/roadmap" >}})——弹幕规划状态与取舍
