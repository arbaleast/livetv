---
title: MGTV 原生播放、超分与广告静音
linkTitle: MGTV 原生播放
description: MGTV 频道从本地签名、白盒选源、302 逐跳清头与明文回源，到 Media3 解码、Anime4K 超分与端侧广告静音的完整链路
weight: 40
aliases: ["/docs/media-pipeline", "/docs/dev/media-pipeline"]
---

当用户在电视或手机上点开一个 `mgtv:` 前缀的频道时，它手里只有频道标识（如机位 ID），还没有真正能播的 `.m3u8` 地址。本页顺着一次点击的时间顺序，讲清应用怎样在本地算出签名、选出合规的 HLS 流、安全跟随 CDN 跳转，并在 Media3 ExoPlayer 上挂载实时超分与离线广告静音。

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

## 本地计算签名与白盒选源（`data/mgtv/`）

所有鉴权计算均在纯 Kotlin 层动态完成，源码里不存放任何抓包 Cookie、Token 或写死的签名串（由 `MgtvEndpointsTest` 源码扫描守卫强制检查）：

1. **动态参数签名（`MgtvSigner`）**：将请求参数按参数名升序拼接，首尾加上固定盐值后做 MD5，输出 32 位大写十六进制 `sign`；`HttpMgtvSourceFetcher` 附上该签名与匿名设备 ID 请求播放源接口。
2. **白盒合规选源（`MgtvSourceSelector`）**：上游接口返回的候选流质量参差不齐，选源器只放行**同时满足以下四条**的流：
   - 非 DRM 加密流（`!isDrm`）；
   - 格式为 `.m3u8`（HLS 直播流）；
   - HDCP 硬件保护位严格等于 `0`（缺失或非零一律拒绝，遵循 fail-closed 原则）；
   - 初始地址为合法的 `https://` 且包含有效主机名。

> [!NOTE] 选源不过滤 `isp2p` 字段的原因
> 上游返回的 `isp2p=1` 仅代表“官方客户端另外支持 P2P 加速”，并不影响该 `.m3u8` 地址作为标准 HTTPS HLS 流直接拉取（典型如湖南经视机位返回 `isp2p=1`，实测其分片完全是标准 MPEG-TS）。如果按 `isp2p==0` 误杀，这类频道就会永远提示无可用源。

在所有合规流中，`MgtvSourceSelector` 优先匹配期望清晰度，未命中时按分辨率数值（如 `1080P` > `720P`）确定性降序回退，选出唯一最佳源交给 `MgtvStreamResolver`。

## 临期刷新与错误快速失败（`domain/stream/` & `player/`）

直播流地址带有时效签名，播久了或切后台再回来可能会过期返回 `HTTP 403`。这里由两层策略配合处理，既保证自动续期，又防止弱网或受限流时死循环重试：

- **会话缓存与单次 403 续期（`StreamRefreshCoordinator`）**：流地址在内存中附带过期时间缓存；距离过期不足 60 秒时主动重解析。播放中途若收到 `403`，协调器允许**重解析一次**拿新签名重试；若新地址紧接着第二次仍返回 `403`，或遇到 `429`（请求过频），立即快速失败，绝不无限刷接口。
- **退避重试与切备用源（`RetryPolicy`）**：对于常规网络超时或 `500` / `503` 服务端抖动，状态机在当前源上按 `1500 ms`、`3000 ms` 退避重试两次；耗尽后若有备用源则自动切换，全部耗尽才进入错误态提示用户按确认键重置。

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
  --console=plain --no-daemon
```

> [!IMPORTANT] 必须上真机验证的改动
> 修改 `ScopedHeaderDataSourceFactory` 的 302 跟随、`Anime4kCnnGlEffect` 着色器或 `SherpaOnnxAdAudioDetector` 音频旁路时，纯 JVM 单测无法模拟真实 CDN 重定向与 OpenGL / 音频硬件时序，交付前必须在 64 位真机上实测出画、超分切换与音频恢复。

了解 MGTV 原生播放管线后，下一篇进入央视播放链路：[CCTV 专题]({{< relref "/docs/develop/cctv" >}})。
