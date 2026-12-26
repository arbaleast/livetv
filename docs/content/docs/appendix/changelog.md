---
title: 下载与版本说明
linkTitle: 下载与版本
description: 获取官方签名 APK 安装包、核对设备兼容性与查阅历史版本变更
weight: 30
icon: fa-solid fa-download
aliases: ["/docs/release"]
---

所有正式版安装包均通过 GitHub Actions 自动编译、签名并发布至官方仓库发布页。正式发布使用日期化版本：Git Tag 与 `versionName` 为 `YYYY.MM.DD`（如 `2026.12.26`），`versionCode` 为 `YYYYMMDD`，APK 文件名形如 `livetv-YYYY.MM.DD-release.apk`。

## 获取最新安装包

前往 [GitHub Releases 发布页](https://github.com/arbaleast/livetv/releases)，展开最新版本的 **Assets** 列表，下载以 `.apk` 结尾的安装文件（形如 `livetv-2026.12.26-release.apk`）。

> [!IMPORTANT] 架构与系统兼容性要求
> - **最低系统版本**：Android 9（API 28）及以上。
> - **处理器架构**：仅打包 **64 位 ARM（`arm64-v8a`）**。应用内置了端侧语音检测推理引擎，为控制安装包体积，未打包 32 位（`armeabi-v7a`）或 x86 架构。若在老旧 32 位电视盒上安装提示“解析包错误”或“应用与设备不兼容”，说明硬件架构不在支持范围内。

发布资产中除 `.apk` 外的校验文件或源码压缩包仅供完整性核对与归档，日常安装无需下载。拿到安装包后的具体安装步骤见[下载与安装]({{< relref "/docs/guide/installation" >}})。

## 应用内更新检查

LiveTV 启动首页后会在后台自动检查是否有新版本可用。发现新版本时，电视端与手机端都会弹出更新提示框，展示更新内容并支持多镜像下载与校验后唤起系统安装器。Debug 构建不执行自动检查，仅保留手动检查入口。

> [!NOTE] 签名一致性提示
> 官方发布页提供的正式版使用统一签名密钥，可直接覆盖升级并保留本地收藏数据。如果你此前安装过自行编译的测试版，因签名不同覆盖安装会报错，请先卸载旧版本再安装正式版。

## 已发布版本记录

| 版本 | 核心变更摘要 |
|---|---|
| `v1.0.2` | 验证自动化签名构建与发布校验流水线稳定性。 |
| `v1.0.1` | 接入 GitHub Actions 自动签名、验签与 GitHub Releases 产物归档流程。 |
| `v1.0.0` | 首个正式可用基线：双端自适应入口、MGTV + CCTV 双源目录、Anime4K 三档实时超分、视频信息面板与手机端 CCTV 预热秒切。 |

后续功能方向见[开发路线图]({{< relref "/docs/develop/roadmap" >}})，当前双端能力支持现状见[功能与平台概览]({{< relref "/docs/introduction" >}})。
