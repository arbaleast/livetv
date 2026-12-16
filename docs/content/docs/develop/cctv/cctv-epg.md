---
title: CCTV 电子节目单数据链路
linkTitle: CCTV 节目单数据链路
description: 央视网公开 EPG 源的实测契约、抓取解析时区缓存四层，以及如何接入手机遮罩、电视预告位与两端 EPG 界面
weight: 68
aliases: ["/docs/develop/cctv/cctv-epg"]
---

> [!NOTE] 数据链路已编码落地并完成手机真机验证
> 对应[设计与路线图]({{< relref "/docs/design/roadmap" >}})中 CCTV 节目单方向，关联 [Issue #8](https://github.com/arbaleast/livetv/issues/8)。抓取、解析、时区、缓存四层与手机原生融合底栏、手机网页兜底遮罩、电视切台预告位均已编码并通过 JVM 单测，手机端真机实测通过；超时、字节上限、TTL 与窗口常量见[参数速查表]({{< relref "/docs/reference/parameters" >}})。两端界面设计见[电视端 EPG 升级]({{< relref "/docs/develop/cctv/cctv-epg-ui" >}})与[手机端 EPG 界面]({{< relref "/docs/develop/cctv/cctv-epg-mobile-ui" >}})。

本篇把 [EPG 可行性调研（归档）]({{< relref "/docs/archive/epg-feasibility" >}})中已选定央视网源的 CCTV 场景落实为数据链路设计。数据层与两端界面分工如下：

```text
接口契约 → 实测脱敏响应确认字段、时间戳单位、跨夜归属与异常形态，作为全部设计的事实基线
链路     → 抓取、解析、时区、缓存四层各自职责与数据流
接线     → 手机加载遮罩、电视切台预告位与两端 EPG 界面共用同一套仓储与缓存
```

> [!NOTE] 为什么先把字段结论做实
> 底部 EPG 的详情、封面、多档时间轴依赖源里是否存在对应字段。实测确认源只提供标题与起止时间（见下），因此先把数据层与字段结论做实；两端界面据此用节目标题、起止时间与本地占位封面组织节目流，不臆造源里没有的分类、简介与真实封面。

## 接口契约：实测脱敏响应是唯一事实基线

数据层所有字段与单位以下方实测为准，不臆测接口未文档化的字段。采样于北京时间 2026-12-14，请求头用官网同源 `Referer` 与常规 UA，无 Cookie、不冒用会话。

| 维度 | 实测结论 | 设计约束 |
|---|---|---|
| 请求 | `https://api.cntv.cn/epg/getEpgInfoByChannelNew?c=<频道>&serviceId=tvcctv&d=<yyyyMMdd>` | `d` 按北京时间取日期，`c` 为频道代码；只请求 `https` |
| 响应形态 | 默认是普通 JSON；加 `callback=<名称>` 参数返回 JSONP 包装 | 抓取层必须能剥掉 `callback(...)` 外壳；剥壳拆为独立纯函数便于单测 |
| 节目节点 | `data.<频道>.list[]`，另有频道级 `isLive` / `liveSt` / `channelName` / `lvUrl` / `vip_flag` | 频道节点缺失按“业务空”处理，不抛异常 |
| 节目字段 | `title`、`startTime`、`endTime`、`showTime`、`eventType`、`eventId`、`length`、`column_url`、`columnBackvideourl`、`top` | **无分类、无简介、无封面图、无 16:9 图片字段**；界面详情态与封面用本地占位，真实图片须另找数据源 |
| 时间戳 | `startTime` / `endTime` 为 Unix 秒级、含秒偏移（如 `1797181755` = 2026-12-14 01:09:15 北京时间，`showTime` 仅为 `01:09`） | 是绝对时刻、不携带时区；领域层按 `Instant`（或秒级 `Long`）处理，展示时再按 `Asia/Shanghai` 格式化 |
| 频道代码 | 除 `cctv9` → `cctvjilu`（纪录）、`cctv14` → `cctvchild`（少儿）沿用官网特殊 slug 外，其余 `cctv1`–`cctv17` 与本项目 `epgId` 逐字一致 | 由 `CctvEpgEndpoints.apiChannel` 统一规范化与映射；`cctv4k` 是本地点播轮播池，直接跳过 |
| 异常响应 | HTTP 200 也可能返回 `{"errcode":"1001","msg":"params error"}`（缺 `data` 节点） | 业务空与 HTTP 成功必须分开判定，不能只看状态码 |

> [!IMPORTANT] 合规边界仍是评估项
> 该接口是官网网页内部接口，没有授权承诺。本设计只覆盖“客户端直连、零自建服务端、不冒用会话”的技术可行性，不据此认定可长期商用。产品化前仍需评估服务条款，与可研结论一致。

### 脱敏 Fixture：普通 JSON

保留真实字段结构与单位，节目名做脱敏替换。单测据此断言字段路径与时间戳类型：

```json
{
  "data": {
    "cctv1": {
      "isLive": "脱敏-直播中节目名",
      "liveSt": 1797250020,
      "channelName": "CCTV-1 综合",
      "lvUrl": "https://tv.cctv.com/live/cctv1",
      "vip_flag": 0,
      "list": [
        {
          "title": "脱敏-节目A",
          "startTime": 1797181755,
          "endTime": 1797184395,
          "showTime": "01:09",
          "length": 2640,
          "column_url": "",
          "columnBackvideourl": "",
          "eventType": "",
          "eventId": "",
          "top": ""
        },
        {
          "title": "脱敏-节目B",
          "startTime": 1797184395,
          "endTime": 1797186315,
          "showTime": "01:53",
          "length": 1920,
          "column_url": "",
          "columnBackvideourl": "",
          "eventType": "",
          "eventId": "",
          "top": ""
        }
      ]
    }
  }
}
```

### 脱敏 Fixture：JSONP 包装

同一内容加 `callback=epgCallback`，剥壳后应与普通 JSON 解析结果完全一致：

```text
epgCallback({"data":{"cctv1":{"isLive":"...","liveSt":1797250020,
"list":[{"title":"脱敏-节目A","startTime":1797181755,"endTime":1797184395,"showTime":"01:09"}]}}})
```

### 五类异常 Fixture 契约

抓取与解析层单测必须覆盖以下五类，统一结论是“按未命中处理、不抛异常、不污染缓存”：

| # | 异常形态 | 实测 / 构造样本 | 期望归类 |
|---|---|---|---|
| 1 | HTTP 200 空业务数据 | `{"errcode":"1001","msg":"params error"}`（无 `data`） | 业务空，命中不展示 |
| 2 | JSON 损坏 | `{"data":`（截断） | `ParseError` / 未命中 |
| 3 | JSONP 包装损坏 | `epgCallback({"data":{}}` 缺右括号与分号 | 剥壳失败，未命中 |
| 4 | 缺少频道节点 | `{"data":{"cctv5":{...}}}` 请求却是 `cctv1` | 业务空，未命中 |
| 5 | 时间字段缺失或类型错误 | `startTime` 为 `null` 或字符串 `"2026-12-14"` | 该节目丢弃，不污染整档 |

## 现有实现依据：只读核对结果

以下来自对现行 `app/` 源码的只读核对，写文档使用精确类名与方法名（现行文档禁写源码行号，避免代码微调导致失真）。凡未在此列出的能力，一律视为“尚未就位”，不写成已验证。

| 核对项 | 现有实现 | 对本设计的作用 |
|---|---|---|
| 编译基线 | `app/build.gradle.kts`：`minSdk = 28`、`compileSdk/targetSdk = 34`、Java 17；全仓未启用 `coreLibraryDesugaring` | `minSdk` 28 ≥ 26，`java.time` 原生可用，领域层时间类型可直接用 `Instant`，无需引入 desugaring 依赖 |
| 手机加载遮罩 | `MobilePlayerLoadingOverlay` 的 `bindProgramInfo(nowPlaying, nextProgram, generation)`：世代无效或 `nowPlaying` 空白时整块 `View.GONE`，命中才淡入 | 现成接线点，`nowPlaying` / `nextProgram` 直接消费 EPG 解析文本，无需新建布局 |
| 四类加载场景 | `MobileLoadingScenePolicy` 的 `MobileLoadingScene`（A MGTV 切台 / B CCTV 同页切台 / C 跨源入 CCTV / D 冷启动），四者 `allowProgramInfo = true`；`isGenerationValid` 校验世代 | 四场景均允许节目信息；世代校验已在遮罩侧，切台防旧台闪回可复用 |
| 字符串资源 | `strings.xml` 的 `info_now_playing`（正在播出：%1$s）、`info_next_program`（下档 %1$s） | 展示文案已就位，数据层只填值不改文案 |
| 电视切台预告 | `TvPlayerActivity.showZapOsd`：台名 `tvZapOsdName` 与位置 / 分类 `tvZapOsdMeta` 之外，已通过 `bindZapProgramInfo` 绑定当前 / 下一节目文案 | 电视切台预告位已接入 EPG 文案，世代校验防旧台闪回；完整节目流见[电视端 EPG 升级]({{< relref "/docs/develop/cctv/cctv-epg-ui" >}}) |
| 电视切台防抖 | `TvZapDebouncePolicy.DEBOUNCE_MS = 300L`，`shouldCommit` / `remainingDelay` | 沿用现有 300 ms，不另立阈值 |
| 抓取结果范式 | `CctvDnFetchResult`：`RawJson` / `HttpError` / `NetworkError` 三态；`HttpCctvDnFetcher` 把 `TooLarge` 与 `InvalidUrl` 都并入 `NetworkError` | EPG 结果类型同构，并将 `Success` / `Timeout` / `ResponseTooLarge` 拆为独立态，不再混并 |
| HTTP 超时与字节上限 | `CctvDnHttpClient` 的超时与字节上限常量，`readCapped` 超限返回 null；具体数值见[参数速查表]({{< relref "/docs/reference/parameters" >}}) | EPG 复用同量级超时与上限，数值只在参数速查表登记，不在本页重复 |
| 播放页顶层容器 | 原生 `activity_player.xml` 根 `FrameLayout`，`PlayerView`（Media3，SurfaceView）铺满；`CctvWebPlayerActivity` 根 `FrameLayout` + `WebView` | 两端 EPG 界面分别适配 SurfaceView 与 WebView 底层，不绑死单一引擎 |

## 实现链路：抓取、解析、时区、缓存四层

分层遵循既有红线：领域层纯 Kotlin，数据层用 `org.json` 解析、可依赖领域层，界面层只消费缓存结果，不碰网络。

```text
触发（手机加载场景 / 电视切台预告）
  │  取当前频道 epgId，为空或 cctv4k 则跳过；日期 d 由注入的北京时间提供者给出
  ↓
data/cctv：CctvEpgRepository 协调抓取（常态当日；晚间补次日；凌晨未命中懒补昨日）
  │  CctvEpgFetcher 经 CctvEpgHttpClient 取 JSON/JSONP → stripJsonp 剥壳 → CctvEpgFetchResult 五态
  │  CctvEpgParser 用 org.json 解析为统一节目列表（Instant 绝对时刻）
  ↓
domain/epg：CctvEpgSchedule.resolveNow（节目列表 + 当前时刻）按绝对时间定位「正在播 / 接下来播」
  │
  ↓
data/cctv：CctvEpgStore 纯内存缓存，按 epgId 存结果 + fetchedAtEpochMillis（TTL 判过期）
  │
  ↓
界面：手机加载遮罩 bindProgramInfo / 电视预告位 / 两端 EPG 界面；缓存未命中整条隐藏
```

### 抓取层（`data/cctv`）

沿用 [CCTV 鉴权]({{< relref "/docs/develop/cctv/cctv-native-player" >}})已验证的“sealed 结果 + 可注入客户端”范式，并补齐失败语义：

- `CctvEpgFetchResult` 五态：`Success(body)` / `HttpError(code, message)` / `NetworkError(message)` / `Timeout` / `ResponseTooLarge`。`Timeout` 与 `ResponseTooLarge` 独立，不再像 `CctvDnFetchResult` 那样并入 `NetworkError`，让界面能区分“超时隐藏”与“响应异常告警”。
- `stripJsonp(raw)` 独立纯函数：仅识别 `callback(...)` 外壳，剥壳失败返回 `null` 交由解析层记为未命中；普通 JSON 原样返回。单测覆盖包裹、非包裹与损坏三类。
- `CctvEpgEndpoints`：统一规范化 `epgId`、映射 `cctv9` → `cctvjilu` / `cctv14` → `cctvchild` 并拼接请求 URL，`d` 与 `c` 由外部注入，便于覆盖跨零点与异常频道。
- `HttpCctvEpgFetcher`：真实 HTTP 实现，`https` 限定、同源 `Referer`、不带 Cookie；超时与字节上限复用 `CctvDnHttpClient` 同量级常量。

### 解析层（`data/cctv`）与领域层（`domain/epg`）

- `CctvEpgProgram`（`domain/epg`）：纯数据模型，字段限于实测存在的 `title` / `startInstant` / `endInstant`（Unix 秒转 `Instant`），不建模封面、分类、简介。
- `CctvEpgParser`（`data/cctv`）：用 `org.json` 只接受已剥壳 JSON，逐字段读取；`startTime` 非数值、缺失或起止倒置时丢弃该节目；返回空列表表示业务空。
- `CctvEpgSchedule.resolveNow(programs, now)`（`domain/epg`）：纯函数，按绝对时刻定位节目，解决两类难点：
  - **时区分离**：Unix 秒是绝对时刻、不携带时区；节目归属与“正在播”判定完全按绝对时间比较，与设备时区无关。固定 `Asia/Shanghai` 只用于两件事——计算请求日期 `d`、把 `Instant` 格式化成界面看到的时刻。
  - **跨零点**：节目列表按绝对时刻排序，“正在播”取覆盖 `now` 的那条，下一条为“接下来播”，间隙期返回空让界面隐藏。

### 时间类型与抓取窗口

编译基线核对结果：`minSdk = 28` 且未启用 desugaring，但 `java.time` 自 API 26 起原生可用，现有 `LoadingCopyConfig` 已直接使用 `LocalDate` / `LocalDateTime`。因此领域层时间类型采用 `java.time.Instant`（绝对时刻），展示格式化用 `ZoneId.of("Asia/Shanghai")`，单测覆盖三类时区场景：

| 场景 | 断言 |
|---|---|
| 北京时间 23:59 与 00:01 | 请求日期 `d` 分别落到相邻两天；跨零点节目按绝对时刻归属正确 |
| 境外设备与北京不同日期 | 设备时区设为非上海时，`resolveNow` 结果不变，`d` 仍按北京计算 |
| 夏令时与系统时区变更 | `Instant` 比较不受影响；格式化始终用固定 `Asia/Shanghai`，不随系统时区漂移 |

抓取窗口按“常态省流量、边界补数据”收敛，避免白天每次冷启都并发拉两档：

| 触发条件 | 抓取范围 |
|---|---|
| 常态（白天） | 只取当日；当日节目通常覆盖未来十余小时 |
| 晚间（北京时间 21:00 后） | 当日 + 次日两档合并去重后按时间排序入库 |
| 当前时刻未命中且处于凌晨跨日边界 | 懒补拉前一日 + 当日合并入库 |

落地实现按“北京小时 + 当前是否有正在播节目”两条件收敛为三档：白天只取当日；晚间 21 点后当日 + 次日合并；凌晨 5 点前且未命中则前一日 + 当日合并。窗口小时常量见[参数速查表]({{< relref "/docs/reference/parameters" >}})。

> [!IMPORTANT] 跨夜空档的展示语义
> 实测发现前一日接口末条止于当日 23:59（如 `23:33–23:59`），当日接口首条约 01:09，中间约 70 分钟无节目数据。因此凌晨窗口可能出现“补了昨日仍无正在播节目”的真实空档。展示按两条件收敛：没有任何正在播放节目时整块隐藏（不单独显示下一档）；有正在播放但无下一档节目时只隐藏下一档那一行，正在播那行照常显示。仓库对这类空档记一条负缓存，避免每次切台反复补拉昨日，但仍不编造节目。

### 缓存与职责边界

明确 `Repository` 与 `Store` 职责分离，且世代留在 UI 侧，消除原草案把 `generation` 放进 `Store` 的反向副作用：

| 组件 | 职责 | 不做什么 |
|---|---|---|
| `CctvEpgRepository` | 请求协调：按 `epgId` 独立单飞合并回调（跨频道切台互不阻塞）、多日节目合并去重、抓取窗口判定与解析入库 | 不持有世代、不直接写界面 |
| `CctvEpgStore` | 纯内存缓存，按 `epgId` 存解析结果 + `fetchedAtEpochMillis`；TTL 判过期；合法响应即落缓存 | 不按世代丢弃合法数据、不碰网络、不落磁盘 |
| UI 绑定侧（手机遮罩 / 电视预告位） | 持有 `channelGeneration`，判定回包对应的频道是否仍是当前活跃频道，防旧台文案闪回 | 不做缓存淘汰 |

缓存更新矩阵（切台绝不展示上一频道数据）：

| 情形 | 处理 |
|---|---|
| 请求失败（任一类） | 保留未过期缓存；无缓存则隐藏，不展示半条 |
| 成功且业务为空 | 不覆盖有效缓存；仅当无缓存时记为空命中 |
| 成功且业务有效 | 按 `epgId` 覆盖写入并刷新 `fetchedAtEpochMillis` |
| 切台瞬间 | UI 侧以新世代绑定；旧台回包世代不匹配即丢弃，Store 仍保留旧台合法缓存供切回复用 |

> [!NOTE] 缓存由双端各维护实例
> 手机与电视端复用同一套缓存实现与数据契约，但各进程独立维护实例，不共享同一份内存对象（两端本就是不同进程）。“双端一致”指实现与契约一致，不是运行时共享缓存。

## 两端接线落地

### 原生播放页与电视切台预告位

- 手机原生播放页进入加载场景时按当前频道 `epgId` 读一次 `CctvEpgStore`，命中即把标题喂给现成的 `bindProgramInfo(nowPlaying, nextProgram, generation)`，并同步绑定底部融合 EPG 信息条；切台把新世代沿调用链传入，旧台节目不闪回。四类加载场景已标记 `allowProgramInfo = true`。
- 电视端在 `TvPlayerActivity.showZapOsd` 切台预告位增补轻量文案位，显示“正在播 / 接下来播”。沿用 `TvZapDebouncePolicy` 的 300 ms 防抖与未提交切台的世代 `pendingZapGeneration`：连按快切只推进目标、未命中干净隐藏、失败零阻塞，旧台异步回包世代不匹配即丢弃。完整节目流与时间轴见[电视端 EPG 升级]({{< relref "/docs/develop/cctv/cctv-epg-ui" >}})。
- 浏览页卡片不在本设计范围，避免实时节目频繁重绘干扰焦点记忆。

> [!NOTE] 双端一致性的边界
> 信息只在能取到节目单的 CCTV 频道出现：MGTV 频道没有可用源，`epgId` 语义也不同（以 `cameraId` 充当），本设计不覆盖，避免为凑齐双端而接错误数据。CCTV 单源先行，MGTV 维持探索，待有源再按同一缓存接口扩展。

### 手机网页兜底路径：切台加载期补节目文案

手机端 `CctvWebPlayerActivity` 是原生失效兜底与 CCTV-4K 点播轮播的 WebView 容器，不服务电视。它复用同一个 `MobilePlayerLoadingOverlay`，因此节目文案槽位与字符串文案都已具备，缺的是接线而不是布局。

成因（只读核对）：兜底页加载入口 `showOverlayVisual` 只调用 `showForCctvScene`，后者开场即 `resetProgramInfoCard` 把节目卡清空并置为隐藏，之后没有任何调用给它填值；原生播放页则由 `refreshProgramInfo` 在加载时同步读缓存、异步补抓并调用 `bindProgramInfo` 填值。两端共用同一遮罩组件，只有原生页接了 EPG，兜底页未接入，所以切台进入兜底时始终看不到“正在播 / 接下来播”。

实现：在兜底页 `showOverlayVisual` 调完 `showForCctvScene` 之后，按原生页同构补一次绑定；四条约束对应的落地如下：

| 约束 | 做法 |
|---|---|
| 触发与槽位 | 在 `showOverlayVisual` 调完 `showForCctvScene` 之后对当前频道补一次节目文案绑定；不新建布局、不改字符串，复用节目卡与 `bindProgramInfo(nowPlaying, nextProgram, generation)` |
| 频道映射 | 从目录匹配当前频道 `epgId`（兜底取 `engine.currentChannelId`）并经 `CctvEpgEndpoints.resolveEpgId` 剥离 `cctv:` 前缀；空值或 `cctv4k`（即 `SKIP_EPG_ID`）直接跳过，界面行为与无 EPG 一致 |
| 世代对齐 | 传入 `showForCctvScene` 写入遮罩的同一个 `generation`（兜底页由 `CctvWebSwitchGeneration` 维护，加载入口已持有），确保连按快切时旧频道异步回包经 `bindProgramInfo` 的世代校验丢弃，不闪回 |
| 数据来源 | 走应用层 `CctvEpgRepository`，与原生页共享同一套仓储与缓存契约：先同步 `resolveNow` 显示已有缓存，未命中再 `refreshAsync` 后台补抓；不由 WebView 页面脚本取数，因为隔离容器会拦截央视网节目接口 |

边界：遮罩只在加载过渡期可见、首帧起播即隐藏，所以这段文案是“切台瞬间看到正在播什么”，不是常驻节目展示位；常驻节目流与时间轴见[电视端 EPG 升级]({{< relref "/docs/develop/cctv/cctv-epg-ui" >}})与[手机端 EPG 界面]({{< relref "/docs/develop/cctv/cctv-epg-mobile-ui" >}})。抓取失败、业务空、跨夜空档都按本文数据链路既定语义处理（整块隐藏、不阻塞播放、不编造节目）。兜底页连按快切沿用其既有代次防抖，与原生页的防抖各自独立。详见[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/cctv/cctv-webplayer" >}})。

## 参数落点

编码后，连接 / 读取超时、响应字节上限、缓存 TTL、晚间补次日与凌晨补前日的窗口小时、跳过频道 ID 与节目时区已全部并入[参数速查表]({{< relref "/docs/reference/parameters" >}})的 CCTV 节目单小节，与 `CctvEpgHttpClient` / `CctvEpgStore` / `CctvEpgRepository` 常量逐字一致。本页不再重复数值，避免双写漂移。

## 验证方式与验收门禁

### JVM 单测

纯 JVM 单测覆盖解析、时区与竞态，不需要真实网络：

```bash
./gradlew testDebugUnitTest \
  --tests "*CctvEpgParserTest" \
  --tests "*CctvEpgScheduleTest" \
  --tests "*CctvEpgFetcherTest" \
  --tests "*CctvEpgStoreTest" \
  --tests "*CctvEpgRepositoryTest" \
  --console=plain --no-daemon
```

- 解析测试用上文脱敏 fixture，覆盖普通 JSON 与 JSONP 两种响应，以及五类异常契约。
- 时区测试覆盖北京时间 23:59/00:01、境外设备、夏令时与系统时区变更三类。
- 抓取测试注入五类失败，确认不抛异常、不污染缓存、`Timeout` / `ResponseTooLarge` 独立归类。
- 存储测试覆盖世代边界：切台不展示上一频道数据，旧台合法缓存可被切回复用。
- 仓库测试覆盖 in-flight 合并与缓存更新矩阵四种情形。

### 端到端验收门禁

除 JVM 单测外，本轮编码后须在有 JDK / Android SDK 的环境逐条真机验收；带底线项不满足即不予交付：

| # | 验收项 | 通过标准 | 底线 |
|---|---|---|---|
| 1 | EPG 完全失败（断网 / 接口全错 / 响应损坏） | 直播仍能正常播放与切台，界面行为与无 EPG 功能时完全一致 | 是 |
| 2 | 主线程不被阻塞 | 抓取与解析在后台，加载遮罩与播放控制不卡顿 | 是 |
| 3 | 手机原生页信息卡命中/未命中 | 命中淡入、未命中整块隐藏，切台无旧台文案闪回 | 是 |
| 4 | 手机网页兜底路径切台文案 | 切进原生失效兜底的 CCTV 频道时加载期显示“正在播 / 接下来播”，命中淡入、未命中隐藏、无旧台文案闪回；4K 轮播频道不显示 | 是 |
| 5 | 电视轻量节目位 | 切台快切沿用 300 ms 防抖与世代校验，不闪回旧台文案；未命中干净隐藏；抓取失败零阻塞 | 是 |
| 6 | 跨零点节目对位 | 23:59 与 00:01 请求日期正确，节目不串台 | 否 |
| 7 | 缓存 TTL 与切回 | 过期重取、切回复用合法缓存、无过期脏数据 | 否 |

> [!WARNING] 轻量接线需真机验证
> 手机信息卡淡入时机涉及加载遮罩生命周期，网页兜底路径与电视预告位涉及切台防抖与世代校验，纯 JVM 单测都无法覆盖。按[双端界面与按键]({{< relref "/docs/develop/ui-routing" >}})的真机门禁，编译通过后三处各跑一轮：切台信息是否刷新且不闪回旧台文案、缓存未命中是否干净隐藏、失败时播放是否完全不受影响。手机原生页与网页兜底路径都在加载期显示文案；网页兜底只在失效兜底的 CCTV 频道出现，4K 轮播不显示，且首帧起播即隐藏、非常驻展示位。电视端当前/下一节目文案的验收见本页，完整节目流、时间轴与详情面板的真机门禁见[电视端 EPG 升级]({{< relref "/docs/develop/cctv/cctv-epg-ui" >}})与[手机端 EPG 界面]({{< relref "/docs/develop/cctv/cctv-epg-mobile-ui" >}})。

## 边界与追溯

- 本页承载 CCTV 单源数据链路：抓取、解析、时区、缓存四层与手机原生信息条、手机网页兜底遮罩、电视切台预告位三处接线已编码，编译与 JVM 单测通过，待真机验证；不含 MGTV 数据源。
- 基于本页字段结论构建的两端 EPG 节目流与时间轴已编码落地，见[电视端 EPG 升级]({{< relref "/docs/develop/cctv/cctv-epg-ui" >}})与[手机端 EPG 界面]({{< relref "/docs/develop/cctv/cctv-epg-mobile-ui" >}})；源无真实封面与简介，界面用本地占位封面，详情态不臆造字段。
- 可行性与三个难点的原始判断见 [EPG 可行性调研（归档）]({{< relref "/docs/archive/epg-feasibility" >}})；方向与排期见[设计与路线图]({{< relref "/docs/design/roadmap" >}})。
- 进度以 [Issue #8](https://github.com/arbaleast/livetv/issues/8) 为准，本页不单独维护状态。
