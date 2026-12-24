---
title: 播放性能监测与 Debug 工具
linkTitle: 性能监测与 Debug
description: 双引擎播放性能打点、结构化日志协议与 Debug 工具契约，覆盖指标口径、构建隔离与真机验收边界
weight: 90
params:
  doc_status: implemented
---

> [!NOTE] 实现与验收边界
> 双引擎性能采集、结构化日志、Debug 桥接、性能浮窗、强制 WebView、故障注入与日志导出已编码，Debug 能力位于 `app/src/debug`，Release 通过 `NoOp` 桥接保持零调试入口。真机验收仍需手机与 TV 在开关 HUD 两态下核对帧耗、内存、画中画与故障自愈；未完成真机验收前，本页作为实现契约与验收依据保留。

本页覆盖原生 Media3 与 CCTV WebView 两条播放引擎的性能打点与 Debug 工具契约，遵守单 `app` 模块、`domain` 零 Android 依赖、不引入第三方 APM SDK、Release 包零调试残留四项约束。符号与入口以当前源码为准，运行阈值集中查[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

## 1. 目标与非目标

端内只做事件打点与轻量快照：统一单调时钟与会话世代号，把切台到出画的关键分段落成结构化日志，并在 Debug 包提供只读观测与故障注入入口。

| 目标 | 非目标 |
|---|---|
| 用单调时钟统一计时，调用侧注入 `SystemClock.elapsedRealtime` | 高频轮询 `/proc`、逐帧重绘或常驻采样线程 |
| 复用现有 `LogTag`、`LogSink`、`LogSanitizer` 输出单行字段日志 | 引入磁盘数据库或自建持久化队列 |
| 双引擎共用一套世代号与指标口径，避免串台 | 接入外部上报后端或第三方 APM SDK |
| Debug 包提供双引擎 HUD、故障注入、强制 WebView 与日志导出 | 在 Release 包保留调试入口或调试符号 |

## 2. 架构与构建隔离

事件源位于两个播放模块，计算口径下沉到纯 Kotlin 的 `domain/perf`，展示与注入位于 `app/src/debug`。三层只经接口通信，`app/src/main` 只依赖 `PerfDebugBridge` 与 `NoOpPerfDebugBridge`。

```mermaid
flowchart TD
    A["app/src/main 事件源<br/>PlayerManager 与 CctvWebEngine"] --> B["domain/perf 采集器<br/>PlaybackPerfRecorder 与 PerfCalculator"]
    B --> C["LogSink 与 PerfDebugBridge 接口"]
    C --> D["Debug 实现<br/>DebugPerfBridge 与 PerfDebugHud"]
    C --> F["Release 实现<br/>NoOpPerfDebugBridge 与 ReleaseLogSink"]
    D --> G["开发机 adb logcat 离线聚合与 Perfetto 对照"]
```

构建隔离沿用现有源集：`app/src/debug/` 与 `app/src/release/` 分别提供同名的 `AppLogSinkFactory`，`LiveTvApplication` 只经 `PerfDebugBridgeFactory` 取实现。采用 `app/src/debug/` 硬隔离，不增加 `sourceSets` 配置。

| 层 | 职责 | 禁区 |
|---|---|---|
| `domain/perf` | `PlaybackPerfRecorder` 单调计时、世代号归集、缓冲与自愈统计、`PerfLogEncoder` 字段编码 | 不引用 `android.*`、不持有 Activity 或 View、不写日志文件 |
| `player/` 与 `webplayer/` | 在既有回调旁打点：`PlayerManager` 的 `Player.Listener`、`CctvWebEngine` 的首帧与状态回调；向 `PlaybackPerfRecorder` 传 `SystemClock.elapsedRealtime` | 不写 HUD、不做故障注入、不在播放页堆叠调试状态机 |
| `app/src/debug/perfbridge` | `DebugPerfBridge`、`PerfDebugHud`、强制 WebView 与故障注入、日志导出 | 不被 `app/src/main` 反向 import；不进入 Release 包 |

`CctvWebPlayerActivity` 的行数由 `CctvWebPrototypeGuardTest` 限制，调试逻辑不得直接堆入 Activity：打点位于 `CctvWebEngine` 与采集器，手机端入口复用既有 `MobileMainActivity.setupDebugEntries` 长按菜单，TV 端复用入口约束与焦点归还策略。浮窗使用低对比暗底并避让挖孔 `WindowInsets`，进入画中画时隐藏，TV 端设 `focusable=false`，不抢 D-Pad 焦点；关闭调试菜单后按 `FocusRestorePolicy` 归还焦点。

## 3. 双引擎指标定义与采集口径

计时通过注入的单调时钟完成；原生侧由宿主传入 `SystemClock::elapsedRealtime`，纯 JVM 场景可注入测试时钟。现有 `domain.stream.SystemClock` 是墙钟，不得作为性能分段计时来源。每条样本带会话世代号：`PlayerManager` 使用 `SessionGenerationGate`，WebView 使用 `CctvWebSwitchGeneration`，跨引擎切换使用 `CrossEngineSwitchCoordinator` 的世代号契约；迟到回调按世代号丢弃。

| 指标 | 起点到终点 | 边界条件 | 采集落点 |
|---|---|---|---|
| `ttff_total_ms` | 会话创建到真首帧 | 按世代号归集；超时回退单独标记 | 两个引擎向 `PlaybackPerfRecorder.markFirstFrame` 上报 |
| `t_resolve_ms` | 解析开始到拿到可播放流 | 只含选源与签名解析，不含下载 | `PlayerManager` 的解析开始与流就绪事件；日志字段由 `PerfLogEncoder` 编码 |
| `t_prepare_ms` | 流就绪到 `markPlaying` 或 WebView 首帧标记 | 不含首次起播缓冲 | 原生播放器状态回调与 WebView 首帧状态脚本 |
| `rebuffer_count` / `rebuffer_ms` | 起播后首次 `isPlaying=false` 到恢复 `isPlaying=true` | 剔除首次起播缓冲与用户主动暂停 | `PerfCalculator.rebuffer`，输入为带 `BUFFERING_START`、`PLAYING`、`FIRST_FRAME` 的事件序列 |
| `dropped_frames` | 采样窗口起点到终点 | 端内只读系统计数，不逐帧重绘 | 播放器回调计数与 `dumpsys gfxinfo framestats` 离线采证 |
| `self_heal_events` | 事件发生到计数 | 按 403/429、302 跳数、原生降级、广告静音触发与覆盖分类 | 403 重解析、跨引擎切换、广告静音事件及故障注入回退路径 |

HUD 刷新间隔、日志环形缓冲上限、HUD 默认状态与故障注入计划以[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})为唯一权威，本页不复制数值。

## 4. 结构化日志协议

输出沿用[命令与日志契约]({{< relref "/docs/reference/commands" >}})中的 `LogTag` 分模块标签。每条日志为单行 `key=value`，字段之间以空格分隔，消息经 `LogSink` 延迟求值；Debug 包由 `LogcatLogSink` 走 `android.util.Log` 并支持运行期标签过滤，Release 包 `ReleaseLogSink` 的 `d`/`i` 为空实现。

| 字段 | 含义 | 来源 | 脱敏要求 |
|---|---|---|---|
| `ts_ms` | 单调时钟毫秒 | 注入的单调时钟 | 无 |
| `trace` / `trace_id` | 会话世代号 | `SessionGenerationGate` / `CctvWebSwitchGeneration` | 无 |
| `engine` | `native` 或 `webview` | 事件源 | 无 |
| `event` | 事件名 | 采集器 | 无 |
| `channel` | 频道标识 | 事件源 | 只写 id，不写标题以外文本 |
| `t_*_ms` | 各分段耗时 | 采集器 | 无 |
| `url` | 请求地址 | 事件源 | 经 `LogSanitizer.sanitizeUrl` 剥离 Query 与 Fragment |
| `headers` | 请求头摘要 | 事件源 | 经 `LogSanitizer.sanitizeHeaders` 只输出数量与键名，不输出值 |

`sanitizeUrl` 只保留 `scheme://host[:port]/path`，空值分别输出 `<none>`、`<empty>`、`<invalid-url>`；`sanitizeHeaders` 禁止输出 `Cookie`、`Authorization` 等值。示例：

```text
ttff engine=webview trace=42 event=first_frame channel=822501 ttff_total_ms=<ms> url=https://pcvideocmobile-v6.titan.mgtv.com/path headers(0): []
resolve engine=native trace=43 event=source_ok channel=822501 t_resolve_ms=<ms> url=<none> headers(2): [Origin, Referer]
```

## 5. Debug 工具能力与入口

所有调试能力位于 `app/src/debug/perfbridge`，通过 `PerfDebugBridge` 接线，Release 包 `NoOpPerfDebugBridge` 不提供入口或日志缓冲。

| 能力 | 行为 | 触发与持久性 |
|---|---|---|
| 实时性能浮窗（HUD） | 按固定周期节流刷新最近一次切台的指标快照，不逐帧重绘 | 手机端 Debug 菜单开关；默认冷启动关闭，不持久化 |
| 强制 WebView 兜底 | 把下一次切台强制走 `CrossEngineSwitchCoordinator` 的 WebView 路径 | Debug 菜单项，单次消费后失效 |
| 故障注入 | 选择 `NONE`、`HTTP_403`、`HTTP_429`、`TIMEOUT`、`EMPTY_EPG`，验证解析失败与自愈回退 | Debug 菜单项，仅当前会话，重启回到 `NONE` |
| 会话日志导出 | 从 `recentLogLines()` 取当前会话结构化日志，显式点击后写入应用私有文件 | Debug 菜单项，不自动上传、不常驻落盘 |
| 清缓存入口 | 复用既有加载文案与更新检查的清理动作 | 既有 Debug 菜单动作 |

手机端入口位于 `MobileMainActivity.setupDebugEntries` 的长按标题菜单，不占用播放器控制条按钮位。TV 端调试入口须避让 `PlayerKeyPolicy` 已占用的返回、四向、确认、菜单键，具体入口以设备模拟器真机确认结果为准；HUD 不抢焦点。

## 6. 离线采集、守卫测试与验收边界

离线流程与命令细节归[命令与日志契约]({{< relref "/docs/reference/commands" >}})：固定切台压测后用 `adb logcat` 抓 `LTV.Player` 与 `LTV.CctvWeb` 标签，按 `trace_id` 分段聚合 `P50`/`P90`/`P95`；用 `dumpsys gfxinfo framestats` 取掉帧、`dumpsys meminfo` 取内存（含 WebView 渲染进程），并用 Perfetto 对照切台时间轴。

| 守卫 | 校验内容 | 落点 |
|---|---|---|
| 口径单测 | 单调计时、世代号归集、首帧前缓冲剔除、`PerfLogEncoder` 字段编码 | `domain/perf` 的纯 JVM 单测 |
| 日志脱敏守卫 | 断言 `url` 无 Query、`headers` 无值、`sign`/`did`/`token` 不落盘 | 复用 `LogSanitizer` 测试基线 |
| Release 隔离守卫 | 扫描 `app/src/main/` 禁止 import `app/src/debug/` 调试实现 | 与 `CctvWebPrototypeGuardTest` 同类静态检查 |

真机验收仍须手机与 TV 分别在开、关 HUD 两态下对比掉帧与内存，确认无明显退化；验证画中画、旋转与焦点归还不退化；故障注入后自愈分支能回到可播态。此项纯 JVM 单测无法覆盖，须由真机回归确认。相关架构边界见[Media3 通用原生播放内核]({{< relref "/docs/develop/player/media3-pipeline" >}})、[WebView 兜底引擎]({{< relref "/docs/develop/player/webview-fallback" >}})、[数据架构]({{< relref "/docs/develop/data" >}})、[交互分流与按键]({{< relref "/docs/develop/ui/routing-and-input" >}})与[测试分层与真机回归]({{< relref "/docs/develop/testing" >}})。
