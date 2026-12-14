---
title: 项目路线图
linkTitle: 路线图
description: 近期打磨重心、后续演进方向与明确不做的边界，每项关联 GitHub Issue 便于追溯
weight: 20
aliases: ["/docs/roadmap", "/docs/dev/roadmap"]
---

本页说明 LiveTV 接下来往哪走、当前在打磨什么、哪些方向明确不做。想先看「现在装上能看什么」请读[功能与平台概览]({{< relref "/docs/guide/overview" >}})。每项规划都关联一个 GitHub Issue，交付状态以 Issue 为准。

> [!NOTE] 边界速览
> 零账号、零自建服务端、零内置直播源——详细理由见[架构决策]({{< relref "/docs/design/decisions" >}})。

## 当前在打磨什么

重心是把已有主路径做得更稳，而不是扩张新数据源。

| 打磨项 | 解决的问题 | 跟踪 Issue |
|---|---|---|
| 弱网与长时间观看可靠性 | 收敛流地址临期刷新、切台连按防抖与网络波动反馈，减少黑屏等待 | [#2](https://github.com/arbaleast/livetv/issues/2) |
| 跨端交互细节 | 补齐电视端遥控器收藏管理与焦点边界手感，缩小双端找台效率差距 | [#3](https://github.com/arbaleast/livetv/issues/3) |
| 失效兜底切换平滑度 | 压低手机端原生播放与网页容器切换时的内存峰值与首帧等待 | [#4](https://github.com/arbaleast/livetv/issues/4) |

## 接下来做什么

核心播放体验收敛后，按此优先级推进。状态取自关联 Issue 的标签，本页不单独维护进度。

| 演进方向 | 用户价值 | 前置条件与约束 | 状态 | 跟踪 Issue |
|---|---|---|---|---|
| 电视端搜索与收藏操作 | 频道多时不必靠方向键逐行翻找 | 需设计符合纯方向键直觉的首字母检索与长按确认菜单 | 已规划 | [#5](https://github.com/arbaleast/livetv/issues/5) |
| 手动清晰度切换 | 弱网移动数据下主动切低码率省流或保流畅 | 播放器轨道选择能力已具备，需补双端统一选档界面，并视上游多码率供给而定 | 已规划 | [#6](https://github.com/arbaleast/livetv/issues/6) |
| 频道台标展示 | 真实台标比文字色块更好辨识 | 数据模型已预留台标字段，需在不引入重型图片库前提下实现轻量缓存 | 已规划 | [#7](https://github.com/arbaleast/livetv/issues/7) |

## 长期探索

依赖外部条件、暂无明确方案，不承诺交付时间。

| 探索方向 | 待解问题 | 跟踪 Issue |
|---|---|---|
| 电子节目单（EPG） | 选台时看到「正在播什么」，依赖合规稳定的公开节目单源与本地时区对齐 | [#8](https://github.com/arbaleast/livetv/issues/8) |

## 明确不做的三件事

无论后续版本如何迭代，以下三件事明确不做（理由见[架构决策]({{< relref "/docs/design/decisions" >}})）：

1. 不做账号体系与云端同步，保持零注册、零隐私收集的本地应用形态。
2. 不建直播源聚合与爬虫后台，不维护自建流媒体中转，也不恢复自定义 M3U 订阅导入。
3. 不引入重型工程框架与多模块拆分，坚持单模块极简架构与高覆盖率离线单测。

## 已交付的里程碑

已完成事项按版本归档，不在本页堆叠；可查阅[历史路线图（归档）]({{< relref "/docs/archive/roadmap-history" >}})与[下载与版本说明]({{< relref "/docs/release" >}})。
