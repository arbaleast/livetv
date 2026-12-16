---
title: 进阶篇（开发指南）
linkTitle: 进阶篇
description: 从第一次编译装机、读懂单模块代码地图，到修改双源目录、双播放引擎、双端按键与单测回归的完整开发教程
weight: 20
icon: fa-solid fa-code
aliases: ["/docs/dev"]
section_index: cards
---

本分区面向克隆仓库、阅读源码或准备提交改动的 Android / Kotlin 开发者。文档按下表四层组织，层号只表示依赖方向与阅读顺序，文件路径保持不变；每篇各有唯一权威职责，同主题不双写。

| 层 | 文档 | 唯一权威职责 |
|---|---|---|
| 工程辅助 | [第一次构建与运行]({{< relref "/docs/develop/quickstart" >}}) | 从零配环境、编译装机的新手路径 |
| L0 架构骨架 | [代码地图与分层架构]({{< relref "/docs/develop/architecture" >}}) | 单模块包结构、全局装配与单向依赖红线 |
| L1 数据与协议 | [数据架构：结构、处理与存储]({{< relref "/docs/develop/data-architecture" >}}) | 五类数据的模型、抓取解析与存储边界总表 |
| L1 数据与协议 | [央视鉴权与直连]({{< relref "/docs/develop/cctv/cctv-native-player" >}}) | CCTV DN 鉴权协议与直连结论 |
| L1 数据与协议 | [央视流本地解密]({{< relref "/docs/develop/cctv/cctv-stream-decrypt" >}}) | 分片载荷解密方案与参数索引 |
| L1 数据与协议 | [央视节目单数据链路]({{< relref "/docs/develop/cctv/cctv-epg" >}}) | EPG 接口契约与四层数据链路 |
| L2 播放内核 | [MGTV 原生播放、超分与广告静音]({{< relref "/docs/develop/mgtv-player" >}}) | MGTV 签名选源、Anime4K 超分与广告静音完整链路 |
| L2 播放内核 | [央视网页兜底与跨引擎切换]({{< relref "/docs/develop/cctv/cctv-webplayer" >}}) | 隔离 WebView 引擎闭环与预热保活 |
| L3 交互与界面 | [双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui-routing" >}}) | 双端入口分流、遥控器按键与触控浮层 |
| L3 交互与界面 | [电视端节目单界面]({{< relref "/docs/develop/cctv/cctv-epg-ui" >}}) | 电视端 EPG 界面接线 |
| L3 交互与界面 | [手机端 EPG 界面设计]({{< relref "/docs/develop/cctv/cctv-epg-mobile-ui" >}}) | 手机端融合底栏与节目单抽屉 |
| 工程辅助 | [测试体系与真机回归]({{< relref "/docs/develop/testing" >}}) | 测试分层、守卫测试与真机必验项 |

第一次接触本项目可按“工程辅助 → L0 → L1 → L2 → L3 → 工程辅助”的顺序用 20 分钟走通主干。日常构建命令与日志标签收在[参考手册]({{< relref "/docs/reference" >}})，纯数值常量与版本见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，存储边界的唯一权威是上表 L1 的数据架构页。
