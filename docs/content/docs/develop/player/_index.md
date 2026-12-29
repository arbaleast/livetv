---
title: 播放内核
linkTitle: 播放内核
description: Media3 通用原生播放内核、MGTV 播放接入与 CDN 回源安全、业务播放链路、实时超分与广告静音、性能调试的实现说明
weight: 40
---

本层讲**流地址到手之后怎么播出画面**：Media3 通用播放内核、各业务的接入与回源安全、端侧画面与音频增强，以及原生失效时的 WebView 兜底。四层只表阅读与职责分类，源码中的 `player/`、`media/` 与 `webplayer/` 各自承担不同定位，具体职责与全局禁区见[进阶篇总览]({{< relref "/docs/develop" >}})与[架构图]({{< relref "/docs/develop/architecture" >}})。

**职责**：`PlayerManager` 的 Media3 运行时桥接、单实例生命周期与重试执行、`media/` 共享媒体扩展、MGTV 逐跳清头与明文回源、直播载荷本地解密、`webplayer/` 的 WebView 宿主与跨引擎尾帧交接、Anime4K 实时超分、KWS 广告静音与性能观测。

**禁区**：不重复签名选源算法（属数据与领域，用链接指回）、不列具体落盘清单、不写双端入口分流与按键规则（属交互与界面）。

子页按播放链路顺序阅读：

1. [Media3 通用原生播放内核]({{< relref "/docs/develop/player/media3-pipeline" >}})：单 `ExoPlayer` 生命周期、流装配差异、错误归一与重试、扩展挂载点。
2. [MGTV 播放接入与 CDN 回源安全]({{< relref "/docs/develop/player/mgtv-playback" >}})：`ResolvedStream` 之后的逐跳清头、Host 白名单与明文回源例外。
3. [央视直播流本地解密]({{< relref "/docs/develop/player/stream-decrypt" >}})：NAL 载荷加密成因与已落地的 wasm 解密链路。
4. [央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})：隔离 WebView 容器的接管时机与秒切闭环。
5. [4K 点播迁原生 Media3]({{< relref "/docs/develop/player/cctv4k-native-media3" >}})：点播洗牌袋、纯 HTTP 解析与原生状态机；当前 `cctv4k` 因 wasm 解密 trap 临时回退 WebView。
6. [4K 点播流本地解密]({{< relref "/docs/develop/player/cctv4k-vod-decrypt" >}})：VOD 导出族分派与会话驱动，当前仅保留设计与离线验证依据。
7. [点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})：`PlayerManager` VOD 独立入口、Media3 快失败策略、会话状态所有权、one-shot 交接、TTFF 观测与按站点优先级的故障转移。
8. [VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}})：点播 HLS Media Playlist 的切片级广告识别、岛合并、删减边界与 fail-closed 约束。
9. [移动端 VOD 观看历史与续播]({{< relref "/docs/develop/player/vod-resume-history" >}})：观看历史聚合、短播与完播策略、跨源续播解析、手机继续观看横幅与历史二级页。
10. [Anime4K 实时超分]({{< relref "/docs/develop/player/video-enhancement" >}})：Anime4K v4 CNN 多 Pass、档位与尺寸策略、OFF 直出、护栏与运行态回退。
11. [端侧 KWS 广告自动静音]({{< relref "/docs/develop/player/ad-audio-mute" >}})：音频旁路、离线关键词检测、四态静音状态机与音量渐变。
12. [性能监测与 Debug 工具]({{< relref "/docs/develop/player/playback-perf-debug" >}})：双引擎性能打点、结构化日志、HUD 与故障注入。

> [!NOTE]
> 当前 4K 路由事实以[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})和[央视流本地解密]({{< relref "/docs/develop/player/stream-decrypt" >}})为准：`cctv4k` 暂因原生 wasm 解密 trap 回退 WebView，4K 解密页保留为历史实现依据。
