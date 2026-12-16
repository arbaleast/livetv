---
title: 播放内核
linkTitle: 播放内核
description: Media3 播控管线、端侧超分与广告静音、央视直播流本地解密与手机端 WebView 兜底引擎的实现说明
weight: 40
---

本层讲**流地址到手之后怎么播出画面**：Media3 解码管线、CDN 跳转安全、端侧画面与音频增强，以及原生失效时的 WebView 兜底。四层只表依赖方向与阅读顺序，具体职责与全局禁区见[进阶篇总览]({{< relref "/docs/develop" >}})。

**职责**：播控状态机与重试退避、302 逐跳清头与明文回源、Anime4K 实时超分、KWS 广告静音、直播载荷本地解密、WebView 兜底的预热保活与跨引擎尾帧交接。

**禁区**：不重复签名选源算法（属数据与领域，用链接指回）、不列具体落盘清单、不写双端入口分流与按键规则（属交互与界面）。

子页按播放链路顺序阅读：

1. [MGTV 播控、超分与广告静音]({{< relref "/docs/develop/player/media3-pipeline" >}})：HLS 拉流、302 清头、Anime4K 与静音状态机。
2. [央视直播流本地解密]({{< relref "/docs/develop/player/stream-decrypt" >}})：NAL 载荷加密成因与已落地的 wasm 解密链路。
3. [央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})：隔离 WebView 容器的接管时机与秒切闭环。
