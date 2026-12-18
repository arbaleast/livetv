---
title: 播放性能监测与 Debug 工具设计
linkTitle: 性能监测与 Debug
description: 双引擎播放性能打点、结构化日志协议与 Debug 工具的设计提案，含指标口径、构建隔离与真机验收标准
weight: 25
---

> [!NOTE] 状态：编码已落地，待 L3 真机验收后归档
> 本页设计已按第 2 阶段完成编码（Debug 包桥接、HUD、强制 WebView、故障注入、日志导出），阈值已写入[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。待手机与 TV 完成 L3 真机验收且无显著退化后，再按第 8 节拆分至现行文档并将本页归档。

本页覆盖原生 Media3 与 CCTV WebView 两条播放引擎的性能打点与 Debug 工具设计，遵守单 `app` 模块、`domain` 零 Android 依赖、不引入第三方 APM SDK、Release 包零调试残留四条架构红线。文中已有符号均来自当前源码，计划新增的符号一律标注「拟新增」。

## 目标与非目标

端内只做事件打点与轻量快照：统一单调时钟与会话世代号，把切台到出画的关键分段落成结构化日志，并在 Debug 包提供只读观测与故障注入入口。

| 目标 | 非目标 |
|---|---|
| 用 `android.os.SystemClock.elapsedRealtime()` 单调时钟统一计时 | 高频轮询 `/proc`、逐帧重绘或常驻采样线程 |
| 复用现有 `LogTag`、`LogSink`、`LogSanitizer` 输出单行字段日志 | 引入磁盘数据库或自建持久化队列 |
| 双引擎共用一套世代号与指标口径，避免串台 | 接入外部上报后端或第三方 APM SDK |
| Debug 包提供 HUD、故障注入与日志导出 | 在 Release 包保留任何调试入口或调试符号 |

## 架构与构建隔离

事件源留在两个播放模块，采计算法下沉到纯 Kotlin 的 `domain`，展示与注入只存在于 `app/src/debug`，开发机用离线脚本聚合。三层之间只经接口通信，`app/src/main` 只依赖采集器接口与 `NoOp` 实现。

```mermaid
flowchart TD
    A["app/src/main 事件源<br/>PlayerManager 与 CctvWebEngine"] --> B["domain 采集器 拟新增<br/>纯 Kotlin 单调计时与世代号归集"]
    B --> C["LogSink 接口与 NoOpLogSink"]
    C --> D["Debug 源集 LogcatLogSink"]
    D --> E["app/src/debug HUD 故障注入 触发入口 拟新增"]
    C --> F["Release 源集 ReleaseLogSink<br/>d i 空实现"]
    E --> G["开发机离线 adb logcat 聚合脚本 拟新增"]
```

构建隔离已有先例：`app/build.gradle.kts` 仅显式声明 `release`（`isMinifyEnabled = true`、`isShrinkResources = true`），并开启 `buildConfig = true`；`app/src/debug/` 与 `app/src/release/` 源集目录均已存在，各自提供同名的 `AppLogSinkFactory`。采用 `app/src/debug/` 硬隔离无构建障碍，无需新增 `sourceSets` 配置。

| 层 | 职责 | 禁区 |
|---|---|---|
| `domain/` | 纯 Kotlin 采集器（拟新增）、单调计时、世代号归集与字段编码，复用 `Clock`、`SessionGenerationGate` 的设计思路 | 不引用 `android.*`、不持有 Activity 或 View、不写日志文件 |
| `player/` 与 `webplayer/` | 在既有回调旁打点：`PlayerManager` 的 `Player.Listener`、`CctvWebEngine.logTtffIfNeeded` | 不写 HUD、不做故障注入、不新增播放页的大段状态机 |
| `app/src/debug/` | HUD、故障注入、触发入口与日志导出（均为拟新增），实现 main 侧预留的调试接口 | 不被 `app/src/main` 反向 import；不进入 Release 包 |

`CctvWebPlayerActivity` 当前 895 行，`CctvWebPrototypeGuardTest` 的断言要求其不超过 900 行，余量仅 5 行。调试逻辑不得直接加入该 Activity：打点下沉到 `CctvWebEngine` 与采集器，点击入口复用手机端既有的 `setupDebugEntries` 长按菜单，TV 端入口作为独立协作者挂接，Activity 只保留一处单行调用。

## 双引擎指标定义与采集口径

计时统一用 `android.os.SystemClock.elapsedRealtime()`。源码中 `domain.stream.SystemClock` 实为墙钟（`currentTimeMillis`），单调实现是 `MonotonicClock`（`nanoTime`）；现有 TTFF 日志用的是墙钟，落地时须改为单调时钟。每条样本带会话世代号：`PlayerManager` 侧用 `SessionGenerationGate.next()`/`isCurrent()`，WebView 侧用 `CctvWebSwitchGeneration.nextGeneration()`/`isCurrent()`，跨引擎切换经 `CrossEngineSwitchCoordinator` 的 Host 方法 `nextGeneration()`/`isGenerationCurrent()`；拟新增统一 `trace_id` 贯穿三者，异步回调按世代号丢弃过期样本。

| 指标 | 起点 → 终点 | 边界条件 | 采集落点 | 现状 |
|---|---|---|---|---|
| `ttff_total_ms` | 会话创建 → 真首帧 | 按世代号归集；超时回退单独标记 | Media3 拟新增首帧回调后补齐；WebView 在 `logTtffIfNeeded` 已有 `totalTtffMs` 字段 | WebView 字段已有、时钟口径需改；Media3 为缺口 |
| `t_resolve_ms` | 解析开始 → 拿到可播放流 | 只含选源与签名解析，不含下载 | `MgtvStreamResolver`、`CctvDnStreamResolver`、`MgtvCatalogFetcher` 已有 `ms=$elapsedMs` 日志 | 已有非结构化日志，需对齐字段协议 |
| `t_prepare_ms` | 流就绪 → `markPlaying()` / `__livetvFirstFrameRendered` | 不含首次起播缓冲 | Media3 在 `onIsPlayingChanged` 附近补齐；WebView 以 `CctvWebViewportFocusScript` 的首帧标记为准 | 两端需补齐 |
| `rebuffer_count` / `rebuffer_ms` | 起播后首次 `isPlaying=false` → 恢复 `isPlaying=true` | 剔除首次起播缓冲与用户主动暂停 | Media3 复用 `onIsPlayingChanged` 状态机；WebView 复用状态探针 `CHECK_STATE_SCRIPT` | 需补齐 |
| `dropped_frames` | 采样窗口起点 → 窗口终点 | 端内只读系统计数，不逐帧重绘 | `dumpsys gfxinfo framestats` 与 Perfetto 离线采证 | 端内无，离线采证 |
| `self_heal_events` | 事件发生 → 计数 | 按类型分列：403/429、302 跳数、原生降级、广告静音触发与覆盖 | 403 重解析已有日志；原生降级经 `CrossEngineSwitchCoordinator`；广告静音见 `SherpaOnnxAdAudioDetector` | 部分已有日志，需结构化 |

阈值（HUD 节流周期、采样窗口、缓冲判定门限）为拟新增参数，编码验收后写入[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，本页不写具体数值。

## 结构化日志协议

输出沿用[命令与日志契约]({{< relref "/docs/reference/commands" >}})中的 `LogTag` 分模块标签（前缀 `LTV.`，如 `LTV.Player`、`LTV.CctvWeb`）。每条日志为单行 `key=value`，字段之间以空格分隔，消息用 `LogSink` 的 `msg: () -> String` 延迟求值；Debug 包由 `LogcatLogSink` 走 `android.util.Log` 并支持 `enabledTags` 运行期裁剪，Release 包 `ReleaseLogSink` 的 `d`/`i` 为空实现。

| 字段 | 含义 | 来源 | 脱敏要求 |
|---|---|---|---|
| `ts_ms` | 单调时钟毫秒 | `elapsedRealtime()` | 无 |
| `trace_id` | 会话世代号（拟新增） | `SessionGenerationGate` / `CctvWebSwitchGeneration` | 无 |
| `engine` | `native` 或 `webview` | 事件源 | 无 |
| `event` | 事件名 | 采集器 | 无 |
| `channel` | 频道标识 | 事件源 | 只写 id，不写标题以外文本 |
| `t_*_ms` | 各分段耗时 | 采集器 | 无 |
| `url` | 请求地址 | 事件源 | 必须经 `LogSanitizer.sanitizeUrl` |
| `headers` | 请求头摘要 | 事件源 | 必须经 `LogSanitizer.sanitizeHeaders` |

`LogSanitizer.sanitizeUrl` 剥离 Query 与 Fragment，只保留 `scheme://host[:port]/path`，覆盖 `sign`、`did`、`token`、`npuk`、`vf`；空值分别输出 `<none>`、`<empty>`、`<invalid-url>`。`sanitizeHeaders` 只输出数量与排序后的键名（`headers(0): []` 或 `headers(N): [key1, key2]`），严禁输出 `Cookie`、`Authorization` 等值。两条脱敏示例：

```text
ttff engine=webview trace=42 event=first_frame channel=822501 ttff_total_ms=<ms> url=https://pcvideocmobile-v6.titan.mgtv.com/path headers(0): []
resolve engine=native trace=43 event=source_ok channel=822501 t_resolve_ms=<ms> url=<none> headers(2): [Origin, Referer]
```

## Debug 工具能力与交互入口

能力全部放在 Debug 包，通过 main 侧预留的调试接口（拟新增 `PerfDebugBridge`，main 侧 `NoOp` 实现）接线，Release 包无实现即无入口。

| 能力 | 行为 | 触发与持久性 |
|---|---|---|
| 实时性能浮窗（HUD，拟新增） | 低频节流刷新最近一次切台的指标快照，不逐帧重绘 | Debug 包开关；默认冷启动关闭，不持久化，避免调试态带入下轮 |
| 强制 WebView 兜底（拟新增） | 把下一次切台强制走 `CrossEngineSwitchCoordinator` 的 WebView 路径 | Debug 菜单项，单次生效 |
| 故障注入（拟新增 `PerfFaultInjector`） | 注入 403/429、超时、空 EPG 三类响应，验证自愈分支 | Debug 菜单项，仅当前会话 |
| 一键清缓存（拟新增） | 调用现有加载文案与更新缓存的清理入口 | 复用既有 Debug 菜单动作 |
| 会话日志导出（拟新增） | 导出最近 N 条 `key=value` 日志到可分享文件 | Debug 菜单项，显式点击才导出 |

手机端不新增控制条按钮：`MobilePlayerChromeController` 的二十余个按钮位已占满，改为在既有 `MobileMainActivity.setupDebugEntries` 长按标题菜单中扩展条目。TV 端目前无调试入口（`PlayerKeyPolicy` 已占用返回、四向、确认、菜单键），候选是「设置」行新增一项或数字键 / `KEYCODE_INFO` / `KEYCODE_GUIDE` 这类未列入常量表的键——两者均需在真机确认系统或 Leanback 未占用后再定。

UI 约束：浮窗用低对比暗底，避让挖孔的 `WindowInsets`；进入画中画时同步隐藏；TV 端设 `focusable=false`，不抢 D-Pad 焦点；关闭调试菜单后经 `FocusRestorePolicy.shouldRestoreFocusAfterDialogDismiss` 归还焦点到主内容；刷新按固定周期节流，不逐帧重绘。

## 离线采集、守卫测试与验收标准

离线侧流程与命令细节归[命令与日志契约]({{< relref "/docs/reference/commands" >}})：固定切台压测后用 `adb logcat` 抓 `LTV.Player` 与 `LTV.CctvWeb` 标签，按 `trace_id` 分段聚合 `P50`/`P90`/`P95`；用 `dumpsys gfxinfo framestats` 取掉帧、用 `dumpsys meminfo` 取内存（含 WebView 渲染进程）；用 Perfetto 录制一段切台轨迹做时间轴对照。

| 守卫 | 校验内容 | 落点 |
|---|---|---|
| 口径单测 | 单调计时、世代号归集、字段编码的纯 JVM 测试 | 随采集器落地 |
| 日志脱敏守卫 | 断言 `url` 无 Query、`headers` 无值、`sign`/`did`/`token` 不落盘 | 复用 `LogSanitizer` 的测试基线 |
| Release 隔离守卫 | 扫描 `app/src/main/` 禁止 import `app/src/debug/` 的调试包 | 与 `CctvWebPrototypeGuardTest` 同类静态检查 |

L3 真机验收：手机与 TV 分别在开 / 关 HUD 两态下对比掉帧与内存，确认无显著退化；验证画中画、旋转与焦点归还不退化；故障注入后自愈分支能回到可播态。此项纯 JVM 单测无法覆盖，必须由真机回归确认。

## 落地后文档拆分去向

| 本节内容 | 沉淀去向 |
|---|---|
| 目标、范围与状态横幅 | [历史档案]({{< relref "/docs/archive" >}})，[路线图]({{< relref "/docs/design/roadmap" >}})留一行索引 |
| 架构隔离与双引擎指标口径 | [Media3 播控管线]({{< relref "/docs/develop/player/media3-pipeline" >}})与 [WebView 兜底引擎]({{< relref "/docs/develop/player/webview-fallback" >}}) |
| 世代号与会话边界 | [数据架构]({{< relref "/docs/develop/data" >}}) |
| 结构化日志协议 | [命令与日志契约]({{< relref "/docs/reference/commands" >}}) |
| 阈值与窗口参数 | [版本基线与运行参数]({{< relref "/docs/reference/parameters" >}}) |
| Debug 入口与交互约束 | [交互分流与按键]({{< relref "/docs/develop/ui/routing-and-input" >}}) |
| 守卫测试与真机验收 | [测试分层与真机回归]({{< relref "/docs/develop/testing" >}}) |
