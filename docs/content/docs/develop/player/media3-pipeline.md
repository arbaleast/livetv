---
title: MGTV Media3 播控、超分与广告静音
linkTitle: MGTV 播控与增强
description: 合规 HLS 流如何经 Media3 解码出画、302 逐跳清头与明文回源、Anime4K 实时超分与端侧广告静音状态机的完整播控管线
weight: 41
aliases: ["/docs/develop/mgtv-player", "/docs/media-pipeline", "/docs/dev/media-pipeline"]
---

拿到合规的 `.m3u8` 流地址后（签名选源与会话刷新见[MGTV 签名选源与会话刷新]({{< relref "/docs/develop/data/mgtv-source" >}})），本页顺着一次点击的时间顺序，讲清应用如何在 Media3 ExoPlayer 上安全跟随 CDN 跳转，并挂载实时超分与离线广告静音。

## 1. 一条流从点击到出画的全过程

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

## 2. 302 逐跳清头与明文回源（`media/ScopedHeaderDataSourceFactory`）

这是 MGTV 能否真实出画最容易踩坑的一环，涉及两项安全与兼容性机制：

1. **[Host 白名单与逐跳清头]({{< relref "/docs/appendix/glossary#term-host-allowlist" >}})**：请求上游流地址时需要携带 `Referer` 等源站专用请求头。一旦遇到 HTTP `301/302` 重定向（最多跟随 5 跳），数据源工厂会在每一跳**先清空旧 DataSpec 上的全部请求头**，再调用 `HeaderHostPolicy.isHostAllowed` 检查新目标域名是否仍在允许后缀白名单内——只有命中白名单才重新附上请求头，防止专有请求头在跨域跳转时泄漏给第三方节点。
2. **[302 明文回源例外]({{< relref "/docs/appendix/glossary#term-cleartext-origin" >}})**：芒果 CDN 边缘节点会把 `https://` 的 `.m3u8` 请求 `302` 重定向到**明文 `http://*.qing.mgtv.com/...`** 节点，且该回源节点强制校验原始协议（若客户端强行改成 `https://` 访问会直接吃 `403`）。因此 `ScopedHeaderDataSourceFactory` 允许白名单内的 `http://` 跳转目标，同时在 `app/src/main/res/xml/network_security_config.xml` 中**仅对 `*.qing.mgtv.com` 放行明文 HTTP**，其余所有域名依旧全局禁止明文流量。

## 3. Anime4K 实时超分与端侧广告静音

原生 ExoPlayer 解码出的音视频帧在送往屏幕和扬声器前，可挂载两条端侧增强管线：

### 3.1 视频后处理：Anime4K 实时超分

`PlayerManager` 通过 `androidx.media3:media3-effect` 将 `Anime4kCnnGlEffect` 接入 OpenGL 帧处理管线。着色器脚本位于 `assets/shaders/`（包含标准与强力两套 `2x` / `4x` `.passes` 通道），由纯策略类 `VideoEnhancePolicy` 管理“超分关 / AI 超分 / AI 强力”三档切换。

已接入手机端 MGTV 直播与手机端影视点播（独立偏好、默认 `OFF`）；TV 端与 CCTV 直播暂未接入。直播与点播分别持久化档位，互不覆盖；点播页在初始化、运行中切换、切集、换源/重连与旋屏后复用 `PlayerManager.setVideoEnhanceMode` 及显示尺寸封顶。两处手机播放页的视频信息面板与切换反馈均展示真实运行态，实时显示帧率、输入/输出分辨率与具体直通/回退原因，不采集着色器耗时。

- **OFF 零拷贝直出**：OFF 启动不调用 `setVideoEffects`，保持原生 `SurfaceView api=3` 硬件直出与系统 PQ/SR。Media3 1.4.1 的默认 `MediaCodecVideoRenderer` 满足 `ownsVideoSink == true`，`onEnabled` 即使效果列表为 null 也会创建 `VideoSink`；若 `setVideoEffects` 早于首次 `onEnabled`，renderer 会保存列表并在 `onEnabled` 中应用。`onDisabled` 不释放 sink，`onReset` 只清 `hasSetVideoSink` 标记，下次 `onEnabled` 复用该 sink 并应用当前效果列表。因此 OFF 启动后动态开启只用 `setVideoEffects` 更新列表，不执行 `stop`/`prepare`；后续档位切换与关闭同样只更新列表。运行中回到 OFF 只清空效果列表，sink 不释放，后续帧走 Media3 直通而非原生 `api=3` 直出；OFF 启动态不预挂空效果列表。
- **HDR 与尺寸护栏**：`toGlShaderProgram(context, useHdr)` 在 `useHdr == true` 时返回直通路径并上报 `HDR_UNSUPPORTED`，不把 HDR 帧送入 SDR CNN 模型。`configure` 查询 `GL_MAX_TEXTURE_SIZE`，计划输出任一边超出时直通并上报 `MAX_TEXTURE_SIZE`（当前各 stage 中间纹理均不大于最终输出）。`VideoEnhancePolicy` 支持按显示设备短边/长边封顶输出，屏幕无法容纳 4x 时回落 2x；高清直通与 4x 资格均按源长短边归一化，竖屏 720p（720×1280）走 2x 而非直通，竖屏 480p（480×854）同样具备 4x 资格。
- **4x 中间纹理**：4x 清单两级 CNN 存在跨 stage 的同名 `conv2d_*`；非 `MAIN` 中间目标键由 `save + 输出尺寸` 复合生成，`MAIN` 目标键额外包含 pass 序号，第二级严格按 2x 分辨率分配与绘制，不与第一级 1x 目标共享。
- **异常回退与真实运行态**：着色器加载、编译/链接、FBO 创建或帧渲染失败时释放当前资源并回落直通，上报 `FAILED_FALLBACK` 及原因。运行态独立于用户档位，状态为 `OFF / INITIALIZING / ACTIVE / BYPASSED / FAILED_FALLBACK`；只有实际处理过至少一帧才进入 `ACTIVE`，并带上真实输入/输出尺寸。源分辨率触发 `isNoOp` 时，由视频输入格式回调补报 `BYPASSED`。关闭到 OFF 后运行态立即回到 `OFF`，旧 GL 线程的迟到回调按 token 丢弃。

### 3.2 音频旁路：端侧 KWS 广告自动静音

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

## 4. 退避重试与切备用源（`player/RetryPolicy`）

对于常规网络超时或 `500` / `503` 服务端抖动，状态机在当前源上按 `1500 ms`、`3000 ms` 退避重试两次；耗尽后若有备用源则自动切换，全部耗尽才进入错误态提示用户按确认键重置。

## 5. 点播会话复用同一播放内核的差异点

点播复用 `PlayerManager` 与 Media3 硬解管线，但走独立的点播会话入口 `playVod`，不进入直播的频道选源与切台序列。与上文 MGTV 链路的关键差异有四处：

- **候选来自按集映射而非签名**：候选由后台提供者按元数据反查并映射到具体剧集，播放层按目标集与提供者顺序筛选，请求头按主机白名单隔离，不经 MGTV 本地签名；具体模型与安全口径见[点播数据架构]({{< relref "/docs/develop/data/vod" >}})。
- **点播错误裁决**：点播的 401、403 先区分签名或临时令牌过期与无权限 / 地区限制；前者仅在当前提供者内按会话预算有限次重新解析，后者立即停止当前提供者，不重试、不跨站规避；404、410 等确定性失败按点播规则写入负缓存并切换候选；429 使当前提供者进入冷却并继续其他独立提供者；5xx 按有限退避重试当前提供者。错误分类、负缓存与终态处理以[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})为准。
- **世代与播完态隔离**：点播会话带独立世代，切集与重解析的过期回包不提交；播完事件只驱动点播的下一集 / 重播 / 返回动作，不触发直播切台。入口显隐与三级宿主见[双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}})。
- **超分独立接入**：手机点播页开放 `showVideoEnhance`，通过独立的 `vod_video_enhance_mode` 持久化档位（默认 `OFF`）；切集、换源/重连与旋屏后持续生效，视频信息面板展示输入/输出分辨率与 `ACTIVE` / `BYPASSED` / `FAILED_FALLBACK` 运行态。未选择增强时保持 OFF 零拷贝直出。TV 端与手机 CCTV 直播不挂载该效果，CCTV `showVideoEnhance` 保持关闭。

## 6. 改代码前须知与必跑测试

改动签名、选源、跳转过滤、重试或广告静音状态机后，先跑对应纯 JVM 单测套件：

```bash
./gradlew testDebugUnitTest \
  --tests "*Mgtv*" \
  --tests "*StreamRefreshCoordinatorTest" \
  --tests "*HeaderHostPolicyTest" \
  --tests "*RetryPolicyTest" \
  --tests "*VideoEnhancePolicyTest" \
  --tests "*VideoEnhanceRuntimeStateTest" \
  --tests "*Anime4kTargetKeyTest" \
  --tests "*AdMuteStateMachineTest" \
  --tests "*AdKwsAssetsTest" \
  --tests "*VodMediaHooksTest" \
  --tests "*VodStabilityHttpPolicyTest" \
  --console=plain --no-daemon
```

> [!IMPORTANT] 必须上真机验证的改动
> 修改 `ScopedHeaderDataSourceFactory` 的 302 跟随、`Anime4kCnnGlEffect` 着色器或 `SherpaOnnxAdAudioDetector` 音频旁路时，纯 JVM 单测无法模拟真实 CDN 重定向与 OpenGL / 音频硬件时序，交付前必须在 64 位真机上实测出画、超分切换与音频恢复。

了解 MGTV 原生播控管线后，下一篇进入央视播放链路：[央视直播鉴权与原生直连]({{< relref "/docs/develop/data/cctv-auth" >}})。
