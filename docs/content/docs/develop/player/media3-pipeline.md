---
title: Media3 通用原生播放内核
linkTitle: Media3 播放内核
description: PlayerManager 单实例生命周期、直播与点播共用 ExoPlayer 的装配差异矩阵、RetryPolicy 退避与错误归一、世代隔离和视频/音频/观测扩展挂载点
weight: 20
aliases: ["/docs/media-pipeline", "/docs/dev/media-pipeline"]
params:
  doc_status: implemented
---

`PlayerManager` 是直播与点播共用的 Media3 ExoPlayer 原生播放内核，负责单一播放器实例的生命周期、流源装配、错误归一与退避重试；MGTV 回源安全、分片解密、超分、广告静音与点播会话规则分别在各自专题页展开。

## 1. 生命周期与对外契约

`PlayerManager` 在 `onStart → onStop` 区间持有唯一的 `ExoPlayer` 实例，切台、切源与退避重试都复用该实例，不重建播放器。对外只开放三个契约口：

| 契约口 | 形态 | 职责 |
|---|---|---|
| `listener` | `PlayerManagerListener?` | 唯一观察口，向界面推送 `NativePlayerUiState` 与 `PlayerEvent` |
| `dispatch(PlayerAction)` | 唯一控制口 | 纯转发 `PlayerActionRouter`，随后补推一次状态，避免双路径改状态 |
| `onPlayerChanged` | `((ExoPlayer?) -> Unit)?` | Surface 绑定回调，唯一携带 Media3 类型的出口 |

`retryHandler` 是绑定主 `Looper` 的独立调度器，切台、手动重连与 `onStop` 都会调用 `removeCallbacksAndMessages(null)` 清除在途重试。`SessionGenerationGate` 为每个播放会话分配世代号，过期异步回调一律丢弃，防止旧源的失败或状态回落覆盖新会话。

```mermaid
flowchart TD
    Start["onStart 创建唯一 ExoPlayer"] --> Dispatch["dispatch(PlayerAction) → PlayerActionRouter"]
    Dispatch --> Resolve["解析并校验流地址"]
    Resolve --> Build["按流类型装配 MediaSource"]
    Build --> Source["DataSource.Factory 与 LoadControl"]
    Source --> Render["ExoPlayer 渲染音视频"]
    Render --> Observe["listener 推送 NativePlayerUiState / PlayerEvent"]
    Render --> Surface["onPlayerChanged 绑定 Surface"]
    Render --> Ext["扩展挂载点：setVideoEffects / DefaultAudioSink / AnalyticsListener"]
    Observe --> Error["失败：错误归一与 RetryPolicy 退避"]
    Error -->|"可重试且未超预算"| Build
    Error -->|"耗尽且有备用源"| Resolve
    Error -->|"终态"| Observe
    Surface --> Stop["onStop 清理 retryHandler 并释放播放器"]
    Observe --> Stop
```

## 2. 各类流在内核层的装配差异

内核按 `Static IPTV / MGTV / CCTV 解密 / VOD` 分流装配数据源、缓冲控制与客户端错误快速失败集合；业务选源与会话裁决不在此展开。

| 流类型 | `DataSource.Factory` 装配 | `LoadControl` | `NoRetryOnClientErrorPolicy` 快速失败集合 |
|---|---|---|---|
| Static IPTV | `DefaultHttpDataSource.Factory`（允许跨协议跳转，携带静态请求头） | 直播默认缓冲 | `401` / `403` / `429` |
| MGTV | `ScopedHeaderDataSourceFactory` 包裹 `DefaultHttpDataSource.Factory`（禁止跨协议跳转，按白名单逐跳清头） | 直播默认缓冲 | `401` / `403` / `429` |
| CCTV 解密 | 上述基座在 `requiresDecrypt` 且原生解密器可用时再套 `CctvDecryptDataSourceFactory` | 直播默认缓冲 | `401` / `403` / `429` |
| VOD | `ScopedHeaderDataSourceFactory` 包裹 `VodNonRedirectingHttpDataSourceFactory`（禁用底层跟随，强制 HTTPS 与 URL 安全校验） | `createVodLoadControl()` 低首帧：`50 s` / `50 s` / `1 s` / `2.5 s`（`min` / `max` / `forPlayback` / `afterRebuffer`） | `401` / `403` / `429` / `404` / `410` |

`StreamTypeDetector.inferMimeType` 把 `application/vnd.apple.mpegurl` 归一为 HLS MIME。`ProgressiveMediaSourceFactoryHolder.create` 按上表把快速失败集合注入 `NoRetryOnClientErrorPolicy`，直播的 `404` 仍由 Media3 退避重试，点播首次命中 `404` / `410` 即上抛给点播会话裁决。

[VOD 磁盘媒体缓存]({{< relref "/docs/develop/player/vod-media-cache" >}})在明确判定为 HLS 或 Progressive 的点播流上插入 `CacheDataSource`：HLS 经 `VodHlsDataSourceFactory` 仅对 `DATA_TYPE_MEDIA` 启用缓存，清单与 AES-128 Key 直连；Progressive 走同一三层缓存链（`VodUrlValidatingDataSource` → `CacheDataSource` → `ScopedHeaderDataSourceFactory`）；未知流类型 Fail-Closed 直连，直播与 CCTV 4K 解密流保持纯网络直连。

MGTV 签名选源与 `302` 清头见[MGTV 播放接入与 CDN 回源安全]({{< relref "/docs/develop/player/mgtv-playback" >}})，签名与会话刷新见[MGTV 签名选源与会话刷新]({{< relref "/docs/develop/data/mgtv-source" >}})，分片解密见[央视直播流本地解密]({{< relref "/docs/develop/player/stream-decrypt" >}})，点播错误裁决见[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})。

## 3. 错误归一、退避重试与世代隔离

`RetryPolicy` 对常规网络超时与 `500` / `503` 服务端抖动，在**当前源**上最多重试 2 次（合计 3 次尝试），退避延迟依次为 `1500 ms`、`3000 ms`；普通切源的调度延迟为 `500 ms`。命中 `401` / `403` / `429` 走零等待快速失败，不消耗退避预算。源耗尽后若有备用源则切换，全部耗尽才进入错误态提示用户手动重置。

| 事件 | 源索引行为 |
|---|---|
| `onSuccess` | 保持当前源，不自动回切主源 |
| `onManualReset` | 回到索引 0，按主源重新起播 |
| `onChannelSwitched` | 重置重试预算与源索引，并清空 `retryHandler` 在途消息 |

错误归一只把 Media3 `PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS = 2004` 的原因链解析为 HTTP 状态码，`2001` / `2002` 等其他 Media3 错误码不会被误显示为 HTTP 码；`findInvalidResponseCode` 与 `classifyCause` 均限制 `MAX_CAUSE_DEPTH = 10`，超深原因链按 `UNKNOWN` 收尾。`classifyCause` 将 `SocketTimeoutException` 归为 `TIMEOUT`，`UnknownHostException` / `ConnectException` / 其他 `IOException` 归为 `NETWORK`，`2004` 归为 `SOURCE_PARSING`。重试与阈值基线见[版本基线与运行参数]({{< relref "/docs/reference/parameters#native-playback-threshold-table" >}})。

[VOD 磁盘媒体缓存]({{< relref "/docs/develop/player/vod-media-cache" >}})通过 `NoRetryOnClientErrorPolicy` 对 `Cache.CacheException` 快失败，并由 `VodCacheFallbackPolicy` 按 `currentPosition` 执行单次有界降级纯在线流（`FLAG_IGNORE_CACHE_ON_ERROR` 的 `seenCacheError` 仅绑定单个 `CacheDataSource` 实例，跨请求不会自动持续旁路）；降级后再遇 `Cache.CacheException` 直接上抛 `Fatal`。

## 4. 扩展挂载点

### 4.1 视频后处理

`PlayerManager.setVideoEnhanceMode` 通过 `setVideoEffects` 挂载或清空视频效果列表；运行态跟踪与视频输入格式回调在同一路径补报直通原因。超分档位、适用范围、着色器与回退规则见[Anime4K 实时超分]({{< relref "/docs/develop/player/video-enhancement" >}})。

### 4.2 音频旁路

音频渲染链通过 `DefaultAudioSink.Builder.setAudioProcessors` 挂载 `AdAudioTapProcessor`，在 `livetv-ad-audio` 后台线程旁路 16 kHz 单声道 PCM；音量执行由 `PlayerManager` 与 `AdMuteStateMachine` 协作。词表、状态机与音量渐变见[端侧 KWS 广告自动静音]({{< relref "/docs/develop/player/ad-audio-mute" >}})。

### 4.3 性能与起播观测

`AnalyticsListener` 负责采集起播与渲染事件，向 Debug 性能 HUD 与点播诊断事件模型提供输入；Debug 桥接与日志环形缓冲见[播放性能监测与 Debug 工具]({{< relref "/docs/develop/player/playback-perf-debug" >}})，点播会话诊断与首帧指标见[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})。

## 5. 点播会话边界

点播复用本页的 `PlayerManager` 与 Media3 装配，但走独立的 `playVod` 入口，不进入直播频道选源与切台序列。候选映射、错误裁决、负缓存、世代与播完态隔离，统一由[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})与[点播数据架构]({{< relref "/docs/develop/data/vod" >}})承载；点播独立的视频增强档位见[Anime4K 实时超分]({{< relref "/docs/develop/player/video-enhancement" >}})。

## 6. 内核层必跑测试与真机验证

改动内核生命周期、流源装配、错误归一或重试策略后，先跑纯 JVM 单测：

```bash
./gradlew testDebugUnitTest \
  --tests "*RetryPolicyTest" \
  --tests "*PlaybackErrorMapperTest" \
  --tests "*SessionGenerationGateTest" \
  --tests "*PlayerActionDispatchTest" \
  --tests "*PlayerLayerPurityTest" \
  --tests "*NativePlayerUiStateTest" \
  --tests "*VodStabilityHttpPolicyTest" \
  --console=plain --no-daemon
```

> [!IMPORTANT] 真机验证范围
> 改动 `DataSource.Factory`、`LoadControl` 或重试调度时，纯 JVM 单测无法覆盖真实网络抖动、CDN 重定向与硬件解码时序，交付前须在 64 位真机上验证切台、切源、重试与错误提示。

## 相关文档

- [MGTV 播放接入与 CDN 回源安全]({{< relref "/docs/develop/player/mgtv-playback" >}})
- [Anime4K 实时超分]({{< relref "/docs/develop/player/video-enhancement" >}})
- [端侧 KWS 广告自动静音]({{< relref "/docs/develop/player/ad-audio-mute" >}})
- [点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})
