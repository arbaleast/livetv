---
title: 参考手册
linkTitle: 参考手册
description: 集中收录 LiveTV 日常构建调试命令、Intent Extra 契约、日志标签、版本基线与运行期阈值权威表
weight: 25
icon: fa-solid fa-book
section_index: cards
---

本分区作为开发与调试期间的单一权威速查手册，与叙事型的[进阶篇（开发指南）]({{< relref "/docs/develop" >}})分离维护：

- 查 Gradle 构建任务、ADB 调试、播放页 Intent 契约与 `LTV.*` 日志过滤：见[构建、调试与日志命令速查]({{< relref "/docs/reference/commands" >}})。
- 查工具链依赖版本与重试 / 预热 / 防抖 / 缓存时间阈值：见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。
- 查数据落盘位置、是否跨进程存活与清理时机：见[数据架构的存储边界总表]({{< relref "/docs/develop/data-architecture#storage-boundary-table" >}})。
