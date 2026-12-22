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
4. [4K 点播迁原生 Media3]({{< relref "/docs/develop/player/cctv4k-native-media3" >}})：点播洗牌袋、纯 HTTP 解析与原生状态机；当前 `cctv4k` 因 wasm 解密 trap 临时回退 WebView。
5. [4K 点播流本地解密]({{< relref "/docs/develop/player/cctv4k-vod-decrypt" >}})：VOD 导出族分派与会话驱动，当前仅保留设计与离线验证依据。
6. [性能监测与 Debug 工具]({{< relref "/docs/develop/player/playback-perf-debug" >}})：双引擎性能打点、结构化日志、HUD 与故障注入。
7. [VOD 播控会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})：`PlayerManager` VOD 独立入口、Media3 快失败策略、会话状态所有权、one-shot 交接、TTFF 观测与三级故障转移。

> [!NOTE]
> 当前 4K 路由事实以[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})和[央视流本地解密]({{< relref "/docs/develop/player/stream-decrypt" >}})为准：`cctv4k` 暂因原生 wasm 解密 trap 回退 WebView，4K 解密页保留为历史实现依据。
