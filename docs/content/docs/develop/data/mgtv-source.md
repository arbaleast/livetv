---
title: MGTV 签名选源与会话刷新
linkTitle: MGTV 签名选源
description: MGTV 频道如何在本地动态算出签名、按四条件白盒选源、用源码守卫锁定黄金向量，并在流地址临期时单次续期刷新
weight: 31
params:
  doc_status: implemented
---

当用户在电视或手机上点开一个 `mgtv:` 前缀的频道时，它手里只有频道标识（如机位 ID），还没有真正能播的 `.m3u8` 地址。本页只讲拿到合规流地址之前的数据与领域环节：本地算签名、白盒选源、TTL 换算、源码守卫与临期刷新。拿到 `ResolvedStream` 后的出画与逐跳清头见[MGTV 播放接入与 CDN 回源安全]({{< relref "/docs/develop/player/mgtv-playback" >}})与[Media3 通用原生播放内核]({{< relref "/docs/develop/player/media3-pipeline" >}})，实时超分与端侧广告静音见[Anime4K 实时超分]({{< relref "/docs/develop/player/video-enhancement" >}})与[端侧 KWS 广告自动静音]({{< relref "/docs/develop/player/ad-audio-mute" >}})。

## 1. 本地计算签名与白盒选源（`data/mgtv/`）

所有鉴权计算均在纯 Kotlin 层动态完成，源码里不存放任何抓包 Cookie、Token 或写死的签名串（由 `MgtvEndpointsTest` 源码扫描守卫强制检查，即[黄金向量守卫]({{< relref "/docs/appendix/glossary#term-golden-vector" >}})）：

1. **动态参数签名（`MgtvSigner`）**：`MgtvEndpoints.sourceParams()` 装配 16 个基础参数（含 `activityId`、`uid`、`token` 等空字符串参数），签名时按参数名升序逐项拼接 `key + value`，首尾加上固定盐值后做 MD5，输出 32 位大写十六进制 `sign`；`_support` 与 `sign` 不参与签名，在签名完成后追加到查询串末尾。`HttpMgtvSourceFetcher` 另用本地持久化的匿名设备 UUID 同时填充 `did` 与 `deviceId`，不携带任何用户凭据或 Cookie。
2. **白盒合规选源（`MgtvSourceSelector`）**：上游接口返回的候选流质量参差不齐，选源器只放行**同时满足以下四条**的流：
    - 非 DRM 加密流（`!isDrm`）；
    - 格式为 `.m3u8`（HLS 直播流）；
    - 生效 HDCP 位严格等于 `0`：单源级 `hdcp` 优先于响应级 `hdcp`，缺失或非整数一律视为不合规并过滤（遵循 fail-closed 原则）；
    - 初始地址为合法的 `https://` 且包含有效主机名。
3. **地址有效期（`MgtvStreamResolver`）**：单源 `urlExpireDuration` 缺失或 `<= 0` 时按 60 秒兜底，超大值按 7 天上限封顶，再与当前时钟相加得到 `expiresAtMs`；既避免动态流退化为永不过期，也避免毫秒换算溢出。

> [!NOTE] 选源不过滤 `isp2p` 字段的原因
> 上游返回的 `isp2p=1` 仅代表“官方客户端另外支持 P2P 加速”，并不影响该 `.m3u8` 地址作为标准 HTTPS HLS 流直接拉取（典型如湖南经视机位返回 `isp2p=1`，实测其分片完全是标准 MPEG-TS）。如果按 `isp2p==0` 误杀，这类频道就会永远提示无可用源。

在所有合规流中，`MgtvSourceSelector` 优先匹配期望清晰度，未命中时按分辨率数值（如 `1080P` > `720P`）确定性降序回退，选出唯一最佳源交给 `MgtvStreamResolver`。

## 2. 会话缓存与单次 403 续期（`domain/stream/`）

直播流地址带有时效签名，播久了或切后台再回来可能会过期返回 `HTTP 403`。这里由数据层的会话缓存与播放内核的退避重试两层策略配合，既保证自动续期，又防止弱网或受限流时死循环重试：

- **内存会话缓存与临期检查（`StreamRefreshCoordinator`）**：流地址与过期时间只作为内存态缓存存在。每次播放准备阶段，`PlayerManager` 调用 `prepareForPlayback()` 检查当前频道缓存；距离过期不足 60 秒时主动重解析并重拿签名地址，没有后台定时轮询。切台或停止播放时由 `resetSession()` 清空会话缓存。
- **403 刷新预算与重置时机**：单次播放失败周期内，`403` 至多触发 1 次协调器重解析并重连；重解析失败、重连后再次 `403`，或收到 `429`（请求过频）立即快速失败。进入 `Player.STATE_READY` 并实际开播后，`onIsPlayingChanged(true)` 调用 `markPlaying()` → `onPlaybackRecovered()` 重置该预算。
- **`npuk` 换节点与 HTTP 请求次数**：协调器的“1 次重解析”不等于 1 次 HTTP 请求。403 换节点时，`StreamResolver.resolveWithOptions(rotateNode = true)` 的首次 `resolveOnce()` 会带回上次响应的 `npuk`；`npuk` 非空时同时附带 `vf=h264`，两者都参与本次签名。若返回的 Host 仍等于失败 Host，且本次响应带回的新 `npuk` 非空并与上次不同，会再追跳 1 次换节点请求——单次 `resolve` 最多发起 2 次 HTTP 请求。

常规网络超时与服务端抖动的退避重试、切备用源属于播放内核职责，见[Media3 通用原生播放内核]({{< relref "/docs/develop/player/media3-pipeline" >}})。理解 MGTV 的数据入口后，下一篇进入央视鉴权与节目单数据：[CCTV 鉴权与原生直连]({{< relref "/docs/develop/data/cctv-auth" >}})。
