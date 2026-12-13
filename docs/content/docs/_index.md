---
title: 文档
linkTitle: 文档
description: LiveTV 文档总览——用户指南、设计决策、开发实现、路线图与历史档案
weight: 1000
aliases: ["/docs/guide", "/docs/dev"]
no_list: true
---

LiveTV 文档按「谁来读、解决什么问题」组织为一页一职责的 13 篇正文，另设历史档案区。建议按顺序阅读：先了解产品，再看设计与实现，最后查路线图与历史证据。

## 用户指南（面向普通用户，只讲可见行为）

| # | 文档 | 解决什么问题 |
|---|---|---|
| 10 | [概览]({{< relref "/docs/overview" >}}) | LiveTV 是什么、双端双源边界、已知限制 |
| 20 | [安装]({{< relref "/docs/install" >}}) | 系统要求、APK 安装与首次启动 |
| 30 | [电视端操作]({{< relref "/docs/tv" >}}) | 遥控器按键、焦点、选台栏与切台体验 |
| 40 | [手机/平板操作]({{< relref "/docs/mobile" >}}) | 触控首页、手势、浮层、PiP 与 AI 超分 |
| 50 | [常见问题]({{< relref "/docs/faq" >}}) | 双端差异、网络限制、切台表现的疑问 |

## 设计与开发（面向开发者，只写 main 已实现事实）

| # | 文档 | 解决什么问题 |
|---|---|---|
| 60 | [设计决策与取舍]({{< relref "/docs/design" >}}) | 为什么这样设计：目标、单 APK 双端、双源、双引擎、极简约束、已放弃方案 |
| 70 | [架构与数据流]({{< relref "/docs/architecture" >}}) | 鸟瞰：工程形态、包结构、双源数据流、缓存边界、技术债 |
| 80 | [双源媒体管线]({{< relref "/docs/media-pipeline" >}}) | 两条播放链路：Media3/Anime4K 与 CCTV/WebView 的实现细节 |
| 90 | [UI 与双端路由]({{< relref "/docs/ui-routing" >}}) | 双端分流、按键拦截、按端旋转策略 |
| 95 | [从零搭建开发环境]({{< relref "/docs/setup" >}}) | 新手向：装工具、编 APK、装到手机的完整 8 步 |
| 100 | [环境、构建与调试手册]({{< relref "/docs/development" >}}) | 日常增量构建命令、ADB 高级调试、日志规范 |
| 110 | [测试策略]({{< relref "/docs/testing" >}}) | 纯 JVM 单测分层、运行命令、真机回归清单 |
| 120 | [能力现状与路线图]({{< relref "/docs/roadmap" >}}) | 已完成里程碑与待实现规划 |

## 历史档案（不作为现行说明）

[历史档案区]({{< relref "/docs/archive" >}})收录早期 CCTV 媒体管线研究、MGTV 接入报告及审计证据，仅作设计取舍的历史背景；现行实现请以用户指南与开发文档为准。
