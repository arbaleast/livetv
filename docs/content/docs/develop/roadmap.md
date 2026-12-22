---
title: 开发路线图
linkTitle: 路线图与排期
description: 按现在、接下来与暂缓三个时间层次整理 LiveTV 的功能打磨与演进方向，规划项关联 GitHub Issue 便于追溯
weight: 20
aliases: ["/docs/roadmap", "/docs/dev/roadmap", "/docs/design"]
---

LiveTV 已稳定交付双端直播、节目单与点播能力，当前重点是打磨已有观看与操作体验。以下按现在、接下来和暂缓三个时间层次列出方向，进度以关联 Issue 为准。

## 现在：打磨现有体验

先稳住打开应用后的第一屏与日常观看主路径。

| 打磨项 | 解决的问题 | 跟踪 Issue |
|---|---|---|
| 弱网与长时间观看 | 减少播放地址过期、连续切台和网络波动带来的黑屏等待 | [#2](https://github.com/arbaleast/livetv/issues/2) |
| 双端操作手感 | 补齐电视端遥控器收藏管理与焦点边界，缩小手机与电视的找台体验差距 | [#3](https://github.com/arbaleast/livetv/issues/3) |
| 手机端切换顺畅度 | 减少原生播放与网页备用通道切换时的卡顿和等待 | [#4](https://github.com/arbaleast/livetv/issues/4) |

## 接下来：完善功能

按以下顺序推进，具体进度见关联 Issue。

| 功能方向 | 用户价值 | 跟踪 Issue |
|---|---|---|
| 电视端搜索与收藏操作 | 频道多时不必靠方向键逐行翻找 | [#5](https://github.com/arbaleast/livetv/issues/5) |
| 手动清晰度切换 | 弱网或移动数据下主动选低码率，省流并减少卡顿 | [#6](https://github.com/arbaleast/livetv/issues/6) |
| 频道台标展示 | 用真实台标代替文字色块，更容易辨认频道 | [#7](https://github.com/arbaleast/livetv/issues/7) |

## 暂缓与长期探索

以下方向依赖外部条件或先要稳定现有体验，不承诺交付时间。

- TV 影院化首页：先稳定现有电视首页的焦点与性能；后续计划改为全屏大图加横向内容行，遥控器只移动预览，按确认键后才进入播放。
- 电子节目单（EPG）扩展：CCTV 1–17 节目单已在双端落地；MGTV 频道仍在等待合规稳定的公开节目单源与频道对应，关联 [#8](https://github.com/arbaleast/livetv/issues/8)。
- 跨站作品规范化与外部元数据：用统一的作品身份连接多个站点的片名、年份、季集和别名，并补充外部元数据来源。范围覆盖作品规范化、站点绑定与匹配纠偏，当前尚未开始设计与实现。

## 项目原则与历史记录

- 零账号、零自建服务端、零内置直播源；具体架构与取舍见[代码地图与分层架构]({{< relref "/docs/develop/architecture" >}})。
- 一份安装包覆盖手机与电视，两端共用同一套频道目录和播放能力。
- 频道目录两路独立容错，任一侧波动不会清空另一侧。
- 双端优先原生播放，网页容器只在原生失效时接管。
- 单模块、零重型框架，用清晰包结构和单元测试守住边界。

已交付里程碑见[下载与版本说明]({{< relref "/docs/appendix/changelog" >}})与[历史路线图（归档）]({{< relref "/docs/archive/roadmap-history" >}})。
已放弃的历史方案与背景档案索引见[历史路线图（归档）]({{< relref "/docs/archive/roadmap-history" >}})。
