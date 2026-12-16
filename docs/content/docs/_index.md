---
title: LiveTV 文档总览
linkTitle: 文档
description: Android TV 与手机 / 平板双端原生直播客户端的使用指南、开发手册、架构取舍与命令参数速查
weight: 1
---

通过左侧导航浏览[使用指南]({{< relref "/docs/guide" >}})、[开发指南]({{< relref "/docs/develop" >}})、[设计与规划]({{< relref "/docs/design" >}})与[术语表]({{< relref "/docs/glossary" >}})，或直接前往[下载与版本说明]({{< relref "/docs/release" >}})获取安装包。构建命令与运行阈值两张速查表已并入[开发指南]({{< relref "/docs/develop" >}})末尾。

当前文档对应发布基线 **LiveTV v1.0.2**（构建目标 Android 9 及以上、64 位 `arm64-v8a` 架构，基于 Kotlin `1.9.24` 与 AndroidX Media3 `1.4.1`）。

> [!WARNING] 免责声明与项目边界
> **LiveTV 是面向个人学习与双端媒体架构验证的开源客户端原型。** 应用不提供任何自建流媒体服务端、账号体系或付费内容，安装包内不内置任何直播流地址或第三方鉴权凭据；所有频道均由客户端在本地直接访问公开网页或公开目录接口获取。详细说明见[关于与免责声明]({{< relref "/docs/about" >}})。

LiveTV 解决的核心痛点是“传统 IPTV 播放器装好后还要自己找源、配列表”：同一个安装包在电视上自动呈现遥控器横向浏览界面，在手机与平板上自动呈现触控频道墙，打开即看。

## 快速开始

按你的使用场景选择对应标签页，照步骤做完即可验证可用：

{{< tabs group="quickstart" default="mobile" >}}
{{< tab label="手机与平板" value="mobile" >}}

1. **确认设备要求**：系统版本为 Android 9 或更高，且为近几年主流 64 位处理器（`arm64-v8a`）。
2. **下载并安装**：在浏览器打开 [GitHub Releases](https://github.com/arbaleast/livetv/releases)，下载最新版本的 `livetv-v*-release.apk` 并点击安装（首次安装需按系统提示允许“安装未知来源应用”）。
3. **验证可用**：保持设备联网并打开 LiveTV，首页加载出频道分类与卡片后，点选任意频道即可出画；在画面左、右半屏上下滑动分别调节亮度与音量。

完整手势、小窗（画中画）与三档 AI 超分说明见[在手机与平板上观看]({{< relref "/docs/guide/mobile" >}})。

{{< /tab >}}
{{< tab label="Android TV 电视" value="tv" >}}

1. **传输安装包**：在电脑或手机上从 [GitHub Releases](https://github.com/arbaleast/livetv/releases) 下载 `livetv-v*-release.apk`，通过 U 盘或局域网互传工具发到电视上完成安装。
2. **验证可用**：用遥控器打开 LiveTV，方向键移动高亮框选中频道，按 <kbd>确认</kbd> 进入播放；播放中按 <kbd>上</kbd> / <kbd>下</kbd> 切台，按 <kbd>左</kbd> 呼出侧边选台栏。
3. **注意平台边界**：电视端支持全部 **MGTV 频道** 与 **CCTV 1–17 原生直播**；CCTV-4K 点播轮播因依赖网页容器，仅在手机与平板端提供。

详细安装排障见[下载与安装]({{< relref "/docs/guide/install" >}})，遥控器键位见[在 Android TV 上观看]({{< relref "/docs/guide/tv" >}})。

{{< /tab >}}
{{< tab label="从源码构建" value="source" >}}

在已安装 **JDK 17** 与 **Android SDK Platform 34** 的机器上执行：

```bash
git clone https://github.com/arbaleast/livetv.git
cd livetv
./gradlew assembleDebug --console=plain --no-daemon
```

**验证构建与装机**：终端输出 `BUILD SUCCESSFUL` 后，连接开启了 USB 调试的 64 位真机安装并拉起首页：

```bash
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb shell am start -n com.livetv.android/.MainActivity
```

首次配环境或遇到 JDK / SDK 报错请看[第一次构建与运行]({{< relref "/docs/develop/quickstart" >}})；想先看懂代码结构请读[代码地图与分层架构]({{< relref "/docs/develop/architecture" >}})。

{{< /tab >}}
{{< /tabs >}}

## 分区导航
