# AGENTS.md — LiveTV Agent 路由与硬约束

> 本文件仅作**任务路由**与**全局命令约束**，具体架构、分层依赖与文档规范以对应文档及源码为准。

## 1. 按需阅读路由（动手前先读对应文档）

| 任务场景 | 必读文档 |
|---|---|
| 新增、修改或维护任何文档 | `docs/AGENTS.md` |
| 了解设计取舍、非目标、已放弃路线、双端能力矩阵、新功能或排期 | `docs/content/docs/develop/roadmap.md` |
| 改架构、分层依赖、包结构或数据流 | `docs/content/docs/develop/architecture.md` |
| 改数据结构、频道 / 流 / 节目单 / 更新的抓取解析与存储边界 | `docs/content/docs/develop/data/_index.md` |
| 改 MGTV 签名选源 | `docs/content/docs/develop/data/mgtv-source.md` |
| 改 Media3 播控内核、重试与错误归一 | `docs/content/docs/develop/player/media3-pipeline.md` |
| 改 MGTV 播放接入、302 跟随与明文回源 | `docs/content/docs/develop/player/mgtv-playback.md` |
| 改 Anime4K / FILM 超分 | `docs/content/docs/develop/player/video-enhancement.md` |
| 改 KWS 广告自动静音 | `docs/content/docs/develop/player/ad-audio-mute.md` |
| 改 CCTV 隔离 WebView、预热保活或跨引擎切换 | `docs/content/docs/develop/player/webview-fallback.md` |
| 改 TV / 手机端分流、UI 布局、按键拦截或画中画 | `docs/content/docs/develop/ui/routing-and-input.md` |
| 从零配环境、编译第一个 APK（新手向） | `docs/content/docs/develop/quickstart.md` |
| 查日常构建命令、Intent Extra 契约、ADB 调试与抓日志 | `docs/content/docs/reference/commands.md` |
| 查工具链版本基线、运行期阈值常量与存储边界 | `docs/content/docs/reference/parameters.md` |
| 写单测、评估守卫测试与真机回归风险 | `docs/content/docs/develop/testing/_index.md` |

## 2. 全局硬约束

- **文档先行与人工过审门禁（Doc-First Gate）**：
  1. **先写文档并停下待审**：凡涉及新增功能、用户可见交互变更、架构 / 分层 / 数据流调整或新增关键参数（不改变既有行为与边界的纯内部 Bug 修复、等价局部重构除外），**严禁直接修改 `app/` 源码**。必须先按 `docs/AGENTS.md` 编写或更新对应文档（用户行为写 `guide/`，链路与取舍写 `develop/` 对应目标文档，参数与命令落 `reference/`），通过 `node docs/scripts/check_docs.js` 校验后**立即暂停并请用户人工审核文档**。
  2. **审核通过后再落代码**：只有在用户明确确认文档通过后，才允许按文档划定的边界编写业务代码与单元测试；编码验证完成后，交付前再双向核对一次类名、阈值与测试基线，确保文档与最终代码完全一致。
- **Gradle 命令**：所有 `./gradlew` 命令必须附带 `--console=plain --no-daemon`；优先跑受影响任务，交付前跑全量 `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon`。
- **架构红线**：单 `app` 模块，禁止引入 Hilt/Dagger/Room 等重型依赖；严禁在源码/布局中硬编码频道或播放 URL。
- **真机回归**：涉及播放页按键拦截、控制条可见性或双端入口分流改动，纯 JVM 单测无法覆盖，交付说明必须标注需真机验证。
