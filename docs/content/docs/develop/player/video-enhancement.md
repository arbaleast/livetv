---
title: Anime4K 实时超分
linkTitle: Anime4K 实时超分
description: Anime4K v4 CNN 多 Pass 超分在 PlayerManager 中的接入范围、VideoEnhancePolicy 尺寸策略、OFF 零拷贝直出与动态切换、护栏目标键与运行态回退
weight: 80
params:
  doc_status: implemented
---

视频增强通过 `PlayerManager.setVideoEnhanceMode` 把效果列表挂到 Media3 视频渲染链路，档位独立于播放器实例持久化；运行时状态由真实帧处理反馈，不依赖用户所选档位推断。

## 1. 适用范围与着色器清单

### 1.1 适用范围矩阵

| 播放路径 | 是否接入 `setVideoEffects` | 偏好键与默认值 | 说明 |
|---|---|---|---|
| 手机 / 平板 MGTV 直播 | 已接入 | `PlayerUiPreferences` 独立持久化，默认 `OFF` | 视频信息面板展示真实运行态、帧率与输入 / 输出分辨率 |
| 手机影视点播 | 已接入 | `vod_video_enhance_mode` 独立持久化，默认 `OFF` | 与直播档位互不覆盖；初始化、运行中切换、切集、换源 / 重连与旋屏后复用同一入口 |
| TV 端直播（含 CCTV） | 未接入 | 无覆盖入口，按 `OFF` 执行 | `NativePlayerHostActivity.resolveInitialVideoEnhanceMode()` 返回 `OFF`，TV 无超分入口 |
| 手机 CCTV 直播 | 已接入 | `MobileNativePlayerActivity.setupTouchUi()` 传入 `PlayerChromeCapabilities.MGTV`（`showVideoEnhance = true`），偏好 `PlayerUiPreferences` 独立持久化，默认 `OFF` | 与 MGTV 直播共用同一原生页能力配置，`VideoEnhancePolicy` 不按来源限制 |
| WebView 兜底引擎（含 CCTV-4K 手机轮播） | 未接入 | 不适用 | 网页容器不经 ExoPlayer 视频效果管线；`CctvWebPlayerActivity` 使用 `PlayerChromeCapabilities.CCTV`（`showVideoEnhance = false`） |

[Anime4K 实时超分]({{< relref "/docs/appendix/glossary#term-anime4k" >}})档位包含 `OFF`、`STANDARD`、`STRONG` 与真人增强 `FILM`；`FILM` 使用内联 FSR1 / RCAS 着色器 `CasGlEffect`，面板按输出倍率显示“真人增强 · FSR1 2x”或“真人增强 · RCAS 1x”，与 CNN 超分独立。

### 1.2 Anime4K v4 CNN 与多 Pass 清单

`Anime4kCnnGlEffect` 基于 GLES 3.0 实现 Anime4K v4 CNN，由 `Restore_CNN` 与 `Upscale_CNN_x2` 组成多级卷积通道，中间特征纹理使用 `RGBA16F` 半精度浮点格式。`VideoEnhancePolicy` 按档位与倍率返回 `assets/shaders/` 下的 `.passes` 清单：

| 档位 | 2x 清单 | 4x 清单 | Pass 数量（2x / 4x） |
|---|---|---|---|
| `STANDARD` | `shaders/a4k_standard.passes` | `shaders/a4k_standard_4x.passes` | `17` / `22` |
| `STRONG` | `shaders/a4k_strong.passes` | `shaders/a4k_strong_4x.passes` | `18` / `23` |

## 2. VideoEnhancePolicy 尺寸策略

`VideoEnhancePolicy` 是纯策略类，负责把用户档位、源分辨率与显示尺寸折算为是否直通、是否允许 4x：

- 高清直通与 4x 资格都先把源宽高按长短边归一化，再与阈值比较。`BYPASS_MIN_LONG_EDGE = 1920`、`BYPASS_MIN_SHORT_EDGE = 1080` 用于高清直通判定；`FOUR_X_MAX_LONG_EDGE = 960`、`FOUR_X_MAX_SHORT_EDGE = 480` 用于 4x 资格判定。以竖屏为例，`720×1280` 归一化后达到高清门槛，走 2x 而不直通；`480×854` 虽是 480p，归一化后同样具备 4x 资格。
- 输出按显示设备短边 / 长边封顶，屏幕无法容纳 4x 时回落 2x。`FILM` 档另有 `FILM_MAX_LONG_EDGE = 1280`、`FILM_MAX_SHORT_EDGE = 720` 封顶。
- 源命中直通条件时效果的 `isNoOp = true`，跳过 shader 配置与帧卷积，输出尺寸等于输入尺寸。

## 3. OFF 零拷贝直出与动态切换

`OFF` 启动绝不调用 `setVideoEffects(...)`，保留原生 `SurfaceView api=3` 硬件直出与系统 PQ / SR；运行中动态开启时才首次设置效果列表。

Media3 1.4.1 的默认 `MediaCodecVideoRenderer` 满足 `ownsVideoSink == true`：`onEnabled` 即使效果列表为 null 也会创建 `VideoSink`；若 `setVideoEffects` 早于首次 `onEnabled`，renderer 会保存列表并在 `onEnabled` 中应用。`onDisabled` 不释放 sink，`onReset` 只清除 `hasSetVideoSink` 标记，下次 `onEnabled` 复用同一个 sink 并应用当前效果列表。因此从 `OFF` 启动到动态开启、档位切换与切回 `OFF` 都只更新效果列表，不执行 `stop` / `prepare`。

运行中切回 `OFF` 时清空效果列表，sink 不释放，后续帧走 Media3 直通而非原生 `api=3` 直出；`OFF` 启动态不预挂空效果列表。`shouldApplyOnPlayerStart` 仅在档位非 `OFF` 时为真，`onStart` 据此决定是否应用效果。

## 4. 护栏、目标键与运行态回退

### 4.1 HDR 与纹理尺寸护栏

`toGlShaderProgram(context, useHdr)` 在 `useHdr == true` 时返回直通路径并上报 `HDR_UNSUPPORTED`，不把 HDR 帧送入 SDR CNN 模型，同时启用 `useHighPrecisionColorComponents = true` 保持直通色彩精度。`configure` 查询 `GL_MAX_TEXTURE_SIZE`，计划输出任一边超限时直通并上报 `MAX_TEXTURE_SIZE`（非永久、可随显示尺寸变化恢复）；当前各 stage 中间纹理均不大于最终输出。

### 4.2 4x 跨 stage 复合目标键

4x 清单的两级 CNN 存在跨 stage 同名 `conv2d_*`。`Anime4kTargetKey` 用复合键避免目标纹理串用：非 `MAIN` 中间目标键由 `save + 输出尺寸` 组合（格式 `${save}_${width}x${height}`），`MAIN` 目标键额外包含 pass 序号（格式 `MAIN_OUT_${passIndex}_${width}x${height}`）。第二级严格按 2x 分辨率分配与绘制，不与第一级 1x 目标共享。

### 4.3 运行态与失败回退

运行态独立于用户档位，取值为 `OFF`、`INITIALIZING`、`ACTIVE`、`BYPASSED`、`FAILED_FALLBACK`；只有实际处理过至少一帧才进入 `ACTIVE`，并保留真实输入 / 输出尺寸。着色器加载失败上报 `SHADER_LOAD_FAILED`，初始化失败上报 `GL_INIT_FAILED`，两者归为 `FAILED_FALLBACK`；帧渲染失败上报 `GL_RENDER_FAILED` 后同样回退并释放当前纹理目标、着色器程序、拷贝程序与 VAO。`configureBypass` 在释放资源后按是否属于失败回退分别落到 `FAILED_FALLBACK` 或 `BYPASSED`，`HIGH_RESOLUTION` 直通以 `isNoOp` 跳过着色器配置。

`perfAnalyticsListener.onVideoInputFormatChanged` 在非 `OFF` 且输入宽高有效时，按 `HDR_UNSUPPORTED` 或 `HIGH_RESOLUTION` 调用 `enhanceRuntimeTracker.onBypassed`，为 `isNoOp` 直通补报 `BYPASSED`，避免面板停在 `INITIALIZING`。关闭到 `OFF` 后运行态立即回到 `OFF`，并递增 `enhanceRuntimeToken`，旧 GL 线程的迟到回调用 token 比对丢弃。

## 5. 单测与真机验证

改动档位策略、着色器清单、目标键或运行态跟踪后，跑以下纯 JVM 单测：

```bash
./gradlew testDebugUnitTest \
  --tests "*VideoEnhancePolicyTest" \
  --tests "*VideoEnhanceRuntimeStateTest" \
  --tests "*Anime4kTargetKeyTest" \
  --tests "*CasGlEffectTest" \
  --tests "*PlayerManagerVideoEnhanceGuardTest" \
  --tests "*VideoEnhanceUiTextTest" \
  --console=plain --no-daemon
```

> [!IMPORTANT] 必须真机验证的改动
> 修改 `.passes` 清单、GLSL 着色器、FBO 目标或 `setVideoEffects` 切换时序时，纯 JVM 单测无法覆盖 GPU 编译、帧耗时与硬件直出差异，交付前须在 64 位真机上实测 `OFF` 启动、动态开关、2x / 4x 切换、HDR 与高清直通，以及失败回退后的画面恢复。

## 相关文档

- [Media3 通用原生播放内核]({{< relref "/docs/develop/player/media3-pipeline" >}})
- [播放性能监测与 Debug 工具]({{< relref "/docs/develop/player/playback-perf-debug" >}})
- [版本基线与运行参数]({{< relref "/docs/reference/parameters#toolchain-version-table" >}})
