---
title: MGTV Media3 播控、超分与广告静音
linkTitle: MGTV 播控与增强
description: 合规 HLS 流如何经 Media3 解码出画、302 逐跳清头与明文回源、Anime4K 实时超分与端侧广告静音状态机的完整播控管线
weight: 41
aliases: ["/docs/develop/mgtv-player", "/docs/media-pipeline", "/docs/dev/media-pipeline"]
---

拿到合规的 `.m3u8` 流地址后（签名选源与会话刷新见[MGTV 签名选源与会话刷新]({{< relref "/docs/develop/data/mgtv-source" >}})），本页顺着一次点击的时间顺序，讲清应用如何在 Media3 ExoPlayer 上安全跟随 CDN 跳转，并挂载实时超分与离线广告静音。

## 一条流从点击到出画的全过程

```mermaid
flowchart TD
    Click["点选 mgtv: 频道"] --> Resolve["PlayerManager 请求流地址（RoutingStreamResolver → StreamRefreshCoordinator）"]
    Resolve --> Mgtv["MgtvStreamResolver.resolve"]
    Mgtv --> Sign["本地签名请求：MgtvSigner 算 sign、拉源列表"]
    Sign --> Select["白盒过滤选源：剔除 DRM / HDCP / 非 https / 非 m3u8"]
    Select --> Stream["返回带过期时间戳与域名白名单的 ResolvedStream"]
    Stream --> Hls["Media3 ExoPlayer 拉 HLS 分片（ScopedHeaderDataSourceFactory 拦截）"]
    Hls --> Redirect["逐跳清头与白名单复核，放行明文回源"]
    Redirect --> Post["音视频解码后处理（仅在对应开关开启时激活）"]
    Post --> Video["视频帧：Anime4kCnnGlEffect 实时超分"]
    Post --> Audio["音频流：旁路采样 → 离线检出 → AdMuteStateMachine 静音"]
```

## 302 逐跳清头与明文回源（`media/ScopedHeaderDataSourceFactory`）

这是 MGTV 能否真实出画最容易踩坑的一环，涉及两项安全与兼容性机制：

1. **[Host 白名单与逐跳清头]({{< relref "/docs/appendix/glossary#term-host-allowlist" >}})**：请求上游流地址时需要携带 `Referer` 等源站专用请求头。一旦遇到 HTTP `301/302` 重定向（最多跟随 5 跳），数据源工厂会在每一跳**先清空旧 DataSpec 上的全部请求头**，再调用 `HeaderHostPolicy.isHostAllowed` 检查新目标域名是否仍在允许后缀白名单内——只有命中白名单才重新附上请求头，防止专有请求头在跨域跳转时泄漏给第三方节点。
2. **[302 明文回源例外]({{< relref "/docs/appendix/glossary#term-cleartext-origin" >}})**：芒果 CDN 边缘节点会把 `https://` 的 `.m3u8` 请求 `302` 重定向到**明文 `http://*.qing.mgtv.com/...`** 节点，且该回源节点强制校验原始协议（若客户端强行改成 `https://` 访问会直接吃 `403`）。因此 `ScopedHeaderDataSourceFactory` 允许白名单内的 `http://` 跳转目标，同时在 `app/src/main/res/xml/network_security_config.xml` 中**仅对 `*.qing.mgtv.com` 放行明文 HTTP**，其余所有域名依旧全局禁止明文流量。

## Anime4K 实时超分与端侧广告静音

原生 ExoPlayer 解码出的音视频帧在送往屏幕和扬声器前，可挂载两条端侧增强管线：

### 视频后处理：Anime4K 实时超分

`PlayerManager` 通过 `androidx.media3:media3-effect` 将 `Anime4kCnnGlEffect` 接入 OpenGL 帧处理管线。着色器脚本位于 `assets/shaders/`（包含标准与强力两套 `2x` / `4x` `.passes` 通道），由纯策略类 `VideoEnhancePolicy` 管理“超分关 / AI 超分 / AI 强力”三档切换。手机播放页的视频信息面板会实时采集帧率与着色器耗时供真机调优。

### 音频旁路：端侧 KWS 广告自动静音

广告静音全程在设备本地离线推理，不上传任何音频数据：

1. **音频分流（`AdAudioTapProcessor`）**：在 ExoPlayer 音频渲染链路上旁路重采样出 16 kHz 单声道 PCM 数据块，推入独立后台线程 `livetv-ad-audio`。
2. **离线关键词唤醒（`SherpaOnnxAdAudioDetector`）**：加载 `assets/ad_kws/` 下的 `sherpa-onnx` 中文流式关键词模型。若原生库或模型文件缺失，自动静默降级为关闭（fail-closed），绝不崩溃或阻塞播放。
3. **纯状态机决策（`AdMuteStateMachine`）**：检出 A 级强广告词立即将播放器目标音量设为 `0f`，检出 B 级弱广告词在时间滑窗内累计达标后静音；连续 **8 秒**未再检出广告词自动恢复音量 `1f`。若用户在静音期间手动按音量键调音，状态机立刻恢复声音并进入 **30 秒冷却期**（切台时自动重置）。

状态机的四态与转移如下（状态名对齐源码 `Status` 枚举）：

```mermaid
stateDiagram-v2
    [*] --> DISABLED
    DISABLED --> MONITORING: 库与模型就绪，旁路启用
    MONITORING --> MUTED_BY_AD: 检出 A 级强词 / B 级滑窗达标
    MUTED_BY_AD --> MONITORING: 连续 8 秒未检出，恢复 1f
    MUTED_BY_AD --> USER_OVERRIDDEN_COOLDOWN: 静音期用户手动调音
    USER_OVERRIDDEN_COOLDOWN --> MONITORING: 冷却 30 秒结束 / 切台重置
```

## 退避重试与切备用源（`player/RetryPolicy`）

对于常规网络超时或 `500` / `503` 服务端抖动，状态机在当前源上按 `1500 ms`、`3000 ms` 退避重试两次；耗尽后若有备用源则自动切换，全部耗尽才进入错误态提示用户按确认键重置。

## VOD 会话复用同一播放内核的差异点

影视点播复用 `PlayerManager` 与 Media3 硬解管线，但走独立的 VOD 会话入口 `playVod`，不进入直播的频道选源与切台序列。与上文 MGTV 链路的关键差异有三处：

- **线路来自解析而非签名**：线路候选由 `domain/vod/` 的 `VodLineSelectionPolicy` 与 `VodUrlSafetyPolicy` 纯策略筛选，请求头按主机白名单隔离，不经 MGTV 本地签名；站点画像与解析版本由校验器登记，具体选线与安全口径见[VOD 多站架构与缓存]({{< relref "/docs/develop/data/vod-architecture-and-cache" >}})。
- **客户端错误快速失败**：`NoRetryOnClientErrorPolicy` 在 `401` / `403` / `429` / `404` / `410` 上不按常规退避重试，交由 VOD 会话控制器做一次重解析或切换候选线路；该集合的单一权威见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。
- **世代与播完态隔离**：VOD 会话带独立世代，切集与重解析的过期回包不提交；播完事件只驱动 VOD 的下一集 / 重播 / 返回动作，不触发直播切台。入口门控与三级宿主见[双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}})。

## 改代码前须知与必跑测试

改动签名、选源、跳转过滤、重试或广告静音状态机后，先跑对应纯 JVM 单测套件：

```bash
./gradlew testDebugUnitTest \
  --tests "*Mgtv*" \
  --tests "*StreamRefreshCoordinatorTest" \
  --tests "*HeaderHostPolicyTest" \
  --tests "*RetryPolicyTest" \
  --tests "*VideoEnhancePolicyTest" \
  --tests "*AdMuteStateMachineTest" \
  --tests "*AdKwsAssetsTest" \
  --tests "*VodMediaHooksTest" \
  --tests "*VodStabilityHttpPolicyTest" \
  --console=plain --no-daemon
```

> [!IMPORTANT] 必须上真机验证的改动
> 修改 `ScopedHeaderDataSourceFactory` 的 302 跟随、`Anime4kCnnGlEffect` 着色器或 `SherpaOnnxAdAudioDetector` 音频旁路时，纯 JVM 单测无法模拟真实 CDN 重定向与 OpenGL / 音频硬件时序，交付前必须在 64 位真机上实测出画、超分切换与音频恢复。

了解 MGTV 原生播控管线后，下一篇进入央视播放链路：[央视直播鉴权与原生直连]({{< relref "/docs/develop/data/cctv-auth" >}})。
