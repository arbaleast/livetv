---
title: 快速上手
linkTitle: 快速上手
description: 按手机 / 平板、Android TV 或源码构建三种场景，三分钟完成 LiveTV 安装并验证出画
weight: 8
icon: fa-solid fa-rocket
---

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
2. **验证可用**：用遥控器打开 LiveTV，方向键移动高亮框选中频道，按 <kbd>确认</kbd> 进入播放；播放中按 <kbd>上</kbd> / <kbd>下</kbd> 切台，按 <kbd>左</kbd> 呼出侧边选台栏，按 <kbd>右</kbd> 展开央视频道节目单。
3. **注意平台边界**：电视端支持全部 **MGTV 频道** 与 **CCTV 1–17 原生直播**；CCTV-4K 点播轮播因依赖网页容器，仅在手机与平板端提供。

详细安装步骤见[安装指南]({{< relref "/docs/guide/installation" >}})，遥控器键位见[在 Android TV 上观看]({{< relref "/docs/guide/tv" >}})。

{{< /tab >}}
{{< tab label="从源码构建" value="source" >}}

开发者克隆仓库并在本地编译 64 位调试安装包，请前往[第一次构建与运行]({{< relref "/docs/develop/quickstart" >}})查看 JDK 17 与 Android SDK 34 的完整环境配置、构建与装机步骤。

想先快速看懂项目分层与包职责，请直接阅读[代码地图与分层架构]({{< relref "/docs/develop/architecture" >}})。

{{< /tab >}}
{{< /tabs >}}

安装或播放过程中遇到异常，可直接查阅[故障处理]({{< relref "/docs/appendix/troubleshooting" >}})与[常见问题（FAQ）]({{< relref "/docs/faq" >}})。
