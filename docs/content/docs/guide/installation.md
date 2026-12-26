---
title: 安装指南
linkTitle: 安装指南
description: 获取项目签名 APK 安装包，并按手机、平板或 Android TV 设备类型完成安装与首启验证
weight: 20
aliases: ["/docs/install", "/docs/guide/install"]
---

确认设备满足[环境准备]({{< relref "/docs/guide/prerequisite" >}})后，按以下三步完成下载、安装与验证。全程无需账号与额外配置。

## 下载签名安装包

打开 [GitHub Releases 发布页](https://github.com/arbaleast/livetv/releases)，在最新版本的 **Assets** 区域下载以 `.apk` 结尾的文件（例如 `livetv-2026.12.26-release.apk`）。

> [!TIP] 认准 `.apk` 后缀
> 发布页中的 `.json` 或源码压缩包仅供版本校验与开发归档，不是安装包。下载完成后确认文件大小正常、后缀为 `.apk`。

## 按设备类型完成安装

{{< tabs group="install-device" default="mobile" >}}
{{< tab label="手机与平板" value="mobile" >}}

1. 打开系统的“文件管理”或浏览器的“下载内容”，点击刚下载的日期版安装包（文件名形如 `livetv-YYYY.MM.DD-release.apk`）。
2. 若系统弹出“出于安全考虑，禁止安装此来源的未知应用”，点击**设置**，打开“允许来自此来源的应用”开关，随后返回继续点击**安装**。
3. 看到“应用安装完成”后，桌面即出现 **LiveTV** 图标。

{{< /tab >}}
{{< tab label="Android TV（U 盘安装）" value="tv-usb" >}}

大多数电视没有内置网页浏览器，推荐用 U 盘拷入安装：

1. 在电脑浏览器下载日期版安装包（文件名形如 `livetv-YYYY.MM.DD-release.apk`），复制到 U 盘根目录。
2. 将 U 盘插入电视或机顶盒的 USB 接口，打开电视自带的“媒体中心 / 文件管理器 / 高清播放器”。
3. 找到 U 盘中的 `.apk` 文件并按遥控器 <kbd>确认</kbd> 键。若提示未知来源限制，按屏幕引导前往“设置 → 安全与限制”允许当前文件管理器安装应用，再返回完成安装。

{{< /tab >}}
{{< tab label="Android TV（局域网互传）" value="tv-lan" >}}

手头没有 U 盘时，可通过同一 Wi-Fi 无线传包：

1. 确保手机与电视连接到**同一个家庭 Wi-Fi**（切勿一端连主网络、另一端连访客网络）。
2. 在电视应用商店安装任意常见的“局域网文件互传 / 电视助手”工具并在电视上打开接收界面。
3. 在手机上把下载好的日期版安装包（文件名形如 `livetv-YYYY.MM.DD-release.apk`）发送到电视，在电视端按提示点击安装即可。

{{< /tab >}}
{{< /tabs >}}

## 首次打开与验证成功

保持设备联网，点击打开 **LiveTV**：

- **手机与平板**：首页加载出分类胶囊栏与频道卡片网格；点击任意频道即可进入全屏或竖屏播放。
- **Android TV**：首页呈现横向频道行，焦点落在首张卡片上；按遥控器 <kbd>确认</kbd> 键即可打开直播。

安装过程中若遇到“解析软件包时出现问题”“签名冲突”或首页列表为空，请前往[故障处理]({{< relref "/docs/appendix/troubleshooting" >}})按报错关键词排查。装好后可继续查看[设置与播放选项]({{< relref "/docs/guide/configuration" >}})。
