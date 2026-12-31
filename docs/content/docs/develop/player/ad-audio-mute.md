---
title: 端侧 KWS 广告自动静音
linkTitle: 广告自动静音
description: AdAudioTapProcessor 音频旁路、SherpaOnnxAdAudioDetector 离线关键词唤醒与 fail-closed 降级、AdMuteStateMachine 四态规则及 PlayerManager 音量渐变执行
weight: 81
params:
  doc_status: implemented
---

[端侧 KWS 广告静音]({{< relref "/docs/appendix/glossary#term-ad-kws" >}})在设备本地对原生播放音频做离线关键词检测，命中广告词后自动静音，全程不上传音频数据；它挂在 `PlayerManager` 的 `DefaultAudioSink` 音频处理器链上，与直播切换、点播会话独立。

## 1. 适用范围与启用边界

| 播放路径 | 覆盖范围 | 说明 |
|---|---|---|
| 手机 / 平板原生直播（MGTV 与 CCTV 1–17） | 已实现，可开启 | `MobileNativePlayerActivity.setupTouchUi()` 统一传入 `PlayerChromeCapabilities.MGTV`（`showAdMuteToggle = true`）；`PlayerManager` 为所有原生播放挂载 `AdAudioTapProcessor`，偏好 `ad_auto_mute_enabled` 默认 `false`，开启后由 `setAdAutoMuteEnabled(true)` 进入 `MONITORING` |
| 手机影视点播 | 音频旁路已挂载，静音开关不开放 | `VodPlayerActivity` 使用 `PlayerChromeCapabilities.VOD`（`showAdMuteToggle = false`）；`AdMuteStateMachine` 保持 `DISABLED` |
| TV 端原生直播 | 状态徽标展示与偏好读取已接入 | `NativePlayerHostActivity` 读取 `ad_auto_mute_enabled` 并驱动 `onAdMuteBadgeChanged`，`TvPlayerActivity` 持有 `tvAdMuteBadge` |
| WebView 兜底引擎（含 CCTV-4K 手机轮播） | 未覆盖 | 网页容器不经 `DefaultAudioSink`，不含音频旁路与自动静音；`CctvWebPlayerActivity` 使用 `PlayerChromeCapabilities.CCTV`（`showAdMuteToggle = false`） |

## 2. 音频旁路与离线检测

### 2.1 AdAudioTapProcessor

`AdAudioTapProcessor` 通过 `DefaultAudioSink.Builder.setAudioProcessors` 挂载到音频渲染链路，仅对 `C.ENCODING_PCM_16BIT` 做旁路采样：按 `65_536` shorts 环形缓冲、`4_096` shorts 分块，把多声道混音并线性降采样为 `16 kHz` 单声道 PCM，推入名为 `livetv-ad-audio` 的低优先级后台 daemon 线程调用 `SherpaOnnxAdAudioDetector.processPcm16k`。

`onFlush`、`onReset`、`setEnabled(false)` 与 `resetForPlayback()` 都递增代次；worker 在安全点清空读指针并调用 `detector.reset()`。`processPcm16k` 返回后仅在代次未变化且处理器未释放时派发静音信号，丢弃切台或停止瞬间旧 PCM 的迟到结果；`release()` 后调用 `resetForPlayback()` 为安全空操作。

### 2.2 SherpaOnnxAdAudioDetector

检测器采用延迟初始化，仅在首次有 PCM 输入时创建 `sherpa-onnx` 关键词唤醒实例，读取 `assets/ad_kws/` 下 5 个必需文件：`encoder.onnx`、`decoder.onnx`、`joiner.onnx`、`tokens.txt`、`keywords.txt`。模型配置为 `FeatureConfig(sampleRate = 16_000, featureDim = 80)`、`numThreads = 2`、`keywordsScore = 1.5f`、`keywordsThreshold = 0.25f`。

初始化原生实例前，检测器会读取 `tokens.txt` 与 `keywords.txt`，并用纯 Kotlin 校验器按原生解析语义逐行校验。`keywords.txt` 禁止空行与 `#` 注释行；任一 token 非法或某行缺少命中 `tokens.txt` 的音素时，检测器记录错误并直接降级为关闭，不进入 `KeywordSpotter` 构造流程。

任一声库加载失败、模型文件缺失或推理抛异常时，检测器置 `degraded` 并释放 stream / spotter，静默降级为关闭（fail-closed），不崩溃也不阻塞播放。命中词来自 A 级强词集合（如“立即下单”“拨打热线”“限时秒杀”）时打 `STRONG_SCORE = 0.90f`，其余弱词打 `WEAK_SCORE = 0.60f`；单次推理耗时超过 `SLOW_INFERENCE_MS = 30 ms` 时只记录慢推理告警，不改变静音裁决。

## 3. 静音状态机与音量执行

`AdMuteStateMachine` 以纯状态机裁决静音，四态与转移对齐源码 `Status` 枚举：

```mermaid
stateDiagram-v2
    [*] --> DISABLED
    DISABLED --> MONITORING: setAdAutoMuteEnabled(true)
    MONITORING --> MUTED_BY_AD: A 级强词立即静音 / B 级弱词 10 秒滑窗累计 2 次
    MUTED_BY_AD --> MONITORING: 连续 8 秒未检出广告词，恢复至 1.0f
    MUTED_BY_AD --> USER_OVERRIDDEN_COOLDOWN: 静音期用户手动调音
    USER_OVERRIDDEN_COOLDOWN --> MONITORING: 冷却 30 秒结束
    MONITORING --> MONITORING: ChannelSwitched / Stopped 重置滑窗与计时
    USER_OVERRIDDEN_COOLDOWN --> MONITORING: ChannelSwitched / Stopped 立即重置
    MUTED_BY_AD --> DISABLED: setAdAutoMuteEnabled(false)
```

源码默认常量：`DEFAULT_STRONG_SCORE_THRESHOLD = 0.85f`（或命中 A 级强词即立即静音）、`DEFAULT_WEAK_HIT_WINDOW_MS = 10_000L`（10 秒滑窗）、`DEFAULT_WEAK_HIT_THRESHOLD = 2`（累计 2 次触发）、`DEFAULT_UNMUTE_SILENCE_MS = 8_000L`（8 秒静默恢复 `VOLUME_FULL = 1.0f`）、`DEFAULT_COOLDOWN_MS = 30_000L`（手动调音后 30 秒冷却）。切台与停止事件清空滑窗、静默计时与冷却，回到 `MONITORING` 并恢复 `1.0f`；`PlayerManager.resetAdMuteState()` 同时调用 `AdAudioTapProcessor.resetForPlayback()`，在切台、停止、快速失败与 Fatal 清理路径清空旧 PCM 缓冲并推进代次。

`PlayerManager` 执行音量变化时按 `AD_VOLUME_FADE_MS = 200L`、`AD_VOLUME_FADE_STEPS = 10` 做每步 `20 ms` 的平滑渐变至 `VOLUME_MUTED = 0.0f` 或 `1.0f`；在 `MUTED_BY_AD` 与 `USER_OVERRIDDEN_COOLDOWN` 状态下通过 `adMuteTickRunnable` 按 `AD_MUTE_TICK_INTERVAL_MS = 1_000L` 周期推进状态机时钟与恢复判定。

## 4. 单测与真机验证

改动音频旁路、词表、状态机阈值或音量渐变后，跑以下纯 JVM 单测：

```bash
./gradlew testDebugUnitTest \
  --tests "*AdMuteStateMachineTest" \
  --tests "*AdKwsAssetsTest" \
  --console=plain --no-daemon
```

> [!IMPORTANT] 必须上真机验证的改动
> 修改 `AdAudioTapProcessor` 采样与线程、原生 KWS 模型文件或 `PlayerManager` 音量调度时，纯 JVM 单测无法覆盖真实音频硬件时序、广告词识别率与系统音量键事件，交付前须在 64 位真机上实测强词静音、弱词累计、8 秒恢复、手动调音冷却与切台重置，并确认缺失模型时静默降级不影响出画出声。

## 相关文档

- [Media3 通用原生播放内核]({{< relref "/docs/develop/player/media3-pipeline" >}})
- [版本基线与运行参数]({{< relref "/docs/reference/parameters#native-playback-threshold-table" >}})
