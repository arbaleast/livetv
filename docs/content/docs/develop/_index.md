---
title: 开发指南
linkTitle: 开发指南
description: 从第一次编译装机、读懂单模块代码地图，到修改双源目录、双播放引擎、双端按键与单测回归的完整工程指南
weight: 20
icon: fa-solid fa-code
aliases: ["/docs/dev"]
---

本分区面向克隆仓库、阅读源码或准备提交改动的 Android / Kotlin 开发者。

如果你是**第一次接触本项目**，建议按以下顺序用 20 分钟走通主干：

1. **[第一次构建与运行]({{< relref "/docs/develop/quickstart" >}})**：配齐 JDK 17 与 Android SDK 34，编出第一个 64 位安装包并装到手机或电视上。
2. **[代码地图与分层架构]({{< relref "/docs/develop/architecture" >}})**：用一张目录树看清每个包管什么、哪几层严禁碰 Android 框架。
3. **按需深入具体链路**：改频道拉取看[双源频道目录与合并]({{< relref "/docs/develop/catalog" >}})；改原生播放或超分看 [MGTV 原生播放、超分与广告静音]({{< relref "/docs/develop/mgtv-player" >}})；央视鉴权、直播解密、节目单与网页兜底看独立的 [CCTV 专题]({{< relref "/docs/develop/cctv" >}})；改界面或遥控器看[双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui-routing" >}})。
4. **[测试体系与真机回归]({{< relref "/docs/develop/testing" >}})**：提交前跑通离线单测守卫并核对真机必验项。

主干走完后，日常构建命令、日志过滤标签与运行阈值表收在两篇速查页里随时回查：[命令、日志与参数速查]({{< relref "/docs/develop/commands" >}})与[版本基线、运行参数与存储边界]({{< relref "/docs/develop/parameters" >}})。
