# AGENTS.md — LiveTV Agent 路由与硬约束

> 本文件仅作**任务路由**与**全局命令约束**，具体架构、分层依赖与文档规范以对应文档及源码为准。

## 1. 按需阅读路由（动手前先读对应文档）

| 任务场景 | 必读文档 |
|---|---|
| 新增、修改或维护任何文档 | `docs/AGENTS.md` |
| 了解设计取舍与非目标 | `docs/content/docs/design.md` |
| 改架构、分层依赖、包结构或数据流 | `docs/content/docs/architecture.md` |
| 改 CCTV / MGTV 目录或播放管线 | `docs/content/docs/media-pipeline.md` |
| 改 TV / 手机端分流、UI 布局或按键拦截 | `docs/content/docs/ui-routing.md` |
| 从零配环境、编译第一个 APK（新手向） | `docs/content/docs/setup.md` |
| 日常构建、增量编译、ADB 调试与抓日志 | `docs/content/docs/development.md` |
| 写单测、评估回归风险 | `docs/content/docs/testing.md` |
| 评估新功能或排期 | `docs/content/docs/roadmap.md` |

## 2. 全局硬约束

- **Gradle 命令**：所有 `./gradlew` 命令必须附带 `--console=plain --no-daemon`；优先跑受影响任务，交付前跑全量 `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon`。
- **架构红线**：单 `app` 模块，禁止引入 Hilt/Dagger/Room 等重型依赖；严禁在源码/布局中硬编码频道或播放 URL。
- **真机回归**：涉及播放页按键拦截、控制条可见性或双端入口分流改动，纯 JVM 单测无法覆盖，交付说明必须标注需真机验证。
