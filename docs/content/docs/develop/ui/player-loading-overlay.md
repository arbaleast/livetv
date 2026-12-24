---
title: 播放器通用加载层
linkTitle: 通用加载层
description: 全端通用大肥鱼加载视图的组件结构、内置防闪烁、尺寸分档、异步解码降级与交互穿透契约
weight: 65
---

跨场景播放器加载层服务于直播起播、直播切台、直播重连、播中缓冲与点播起播，落盘于 `ui/shared/playerloading/`。`WhaleLoadingView` 是全端通用的自定义 View，封装统一状态提交、内置防闪烁、居中大肥鱼动图与文案、播中衬底、自适应尺寸和解码降级；`UniversalPlayerLoadingOverlay` 在其外层增加左上角只读线路 / 解码器日志插槽，供直播双端宿主、手机端过渡遮罩与点播播放页共同消费。精确阈值见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，焦点与安全区基线见[视觉基线、焦点体系与浮层共用边界]({{< relref "/docs/develop/ui/design-system" >}})。

## 1. 组件分层与依赖方向

| 层 | 载体 | 职责 | 依赖边界 |
|---|---|---|---|
| 状态与防抖策略层 | `PlayerLoadingState`、`PlayerLoadingRequest`、`PlayerLoadingScheduler`、`PlayerLoadingDebounceController` | 统一场景枚举、延迟确认、最短展示窗口、生成序号防陈旧回调 | 纯 Kotlin，零 `android.*`；调度时钟由视图注入 |
| 通用自定义视图层 | `WhaleLoadingView`、`LoadingVisualVariant`、`LoadingVisualTier`、`resolveLoadingVisualTier` | 对外统一状态接口、内置防闪烁、容器尺寸分档、动图 / 转圈视觉、衬底与交互穿透、生命周期停帧 | 依赖策略层与解码层，不含具体 Activity |
| 通用容器层 | `UniversalPlayerLoadingOverlay` | 居中 `WhaleLoadingView` 与左上角只读日志双插槽、XML 变体属性映射 | 仅持有上述视图与只读日志 `TextView` |
| 解码与降级层 | `LoadingStyle`、`AnimatedLoadingDrawableFactory`、`LegacyMovieGifDrawable` | `OnHeaderDecodedListener` 按目标尺寸降采样、后台线程异步解码、低内存与异常降级 | 仅依赖 Android 框架与通用资源，不含业务状态机 |

`player/` 包维持纯 Kotlin 策略层约束，本模块全部落在 `ui/shared/playerloading/`，不触碰 `player/` 目录清单；`ui/shared/` 不反向导入 `ui/tv/`、`ui/mobile/` 或 `ui/vod/` 下的具体 Activity，避免循环依赖。

## 2. 统一状态接口与内置防闪烁

`WhaleLoadingView` 对外提供 `submit(request)`、`hide()`、`cancelNow()`、`setVariant(...)`、`setTierOverride(...)`、`setStyle(...)` 与 `release()`。`PlayerLoadingRequest` 承载 `IDLE`、`INITIAL_LOAD`、`CHANNEL_SWITCH`、`BUFFERING`、`RECONNECTING` 五个场景、动态主文案 `primaryText`（默认 `正在加载...`，直播可传切台、重连或实时网速文案）、可选 `debugLogs: List<String>`、`backgroundLit` 标记、`immediate` 强制标记与 `LoadingStyle`。`backgroundLit = false` 表示起播 / 切台纯黑底，`backgroundLit = true` 表示视频画面之上缓冲，该标记决定衬底表现；日志由外层容器独立渲染。

视图内置的 `PlayerLoadingDebounceController` 通过主线程 `Handler` 调度：

- `INITIAL_LOAD`、`CHANNEL_SWITCH`、`RECONNECTING` 立即展示。
- `BUFFERING` 与 `backgroundLit = true` 的播中缓冲延迟 `250 ms` 确认仍未恢复后展示；`immediate = true` 可强制立即展示。等待期内收到 `IDLE` 即取消，不产生闪现。
- 一旦展示，至少保留 `300 ms` 再隐藏；不足时计算剩余时间延后隐藏，期间新请求会取消待隐藏任务。
- 每次请求自增生成序号，过期定时器回调直接丢弃。`hide()` 遵守最短展示窗口，`cancelNow()` 立即清空所有待执行任务并卸载画面，供 `onStop` 与 `onDestroy` 调用。

主文案可由调用方按场景传入加载提示、切台提示或实时网速；日志插槽内容变化且加载层已展示时可直接刷新日志，不重置防抖计时。

## 3. 容器尺寸分档与交互穿透

`WhaleLoadingView` 通过 `app:loadingVariant`（`auto` / `phone` / `tv`）声明设备档位，默认 `auto` 依据系统界面模式与容器尺寸综合判定，宿主在布局中显式声明 `tv` 或 `phone`。按实际测量宽高（dp）落到四档：

| 档位 | 判定条件 | 动图尺寸 | 文案字号 | 图文间距 | 圆角 |
|---|---|---|---|---|---|
| `PIP` | 容器高度 `< 180 dp` | 隐藏动图，仅显示极简加载文字 | `11 sp` | `4 dp` | 无衬底 |
| `COMPACT` | 手机半屏小窗：高度 `180 dp` 至 `420 dp` 且不满足全屏条件 | `76 dp × 76 dp` | `12 sp` | `6 dp` | `16 dp` |
| `FULL` | 手机全屏：高度 `≥ 420 dp`，或高度 `≥ 300 dp` 且宽高比 `≥ 1.7` | `110 dp × 110 dp` | `13 sp` | `8 dp` | `20 dp` |
| `TV` | `tv` 变体且高度 `≥ 180 dp` | `144 dp × 144 dp` | `16 sp` | `12 dp` | `24 dp` |

动图以 `centerCrop` 填充，圆角衬底复用 `bg_player_loading_medallion.xml`：`backgroundLit = false` 的起播纯黑态保持透明背景且无阴影，与黑屏自然融合；`backgroundLit = true` 的播中缓冲态叠加 `palette_black_80` 半透明深色底、`#1AFFFFFF` 极淡浅色描边、按档位圆角与微弱阴影，在暗底上可见轮廓且不形成生硬黑方框。

视图及全部子视图设置 `clickable = false`、`focusable = false`、`focusableInTouchMode = false` 与 `descendantFocusability = BLOCK_DESCENDANTS`，并重写触摸与按键分发返回 `false`。手机端点击、双击与滑动手势直接穿透至播放器手势层；TV 端不可获焦，卡顿时上下切台与返回键仍由播放页正常消费。

## 4. 异步解码、内存与降级

`LoadingStyle` 提供 `WHALE_ANIMATION`（动图）与 `MINIMAL_SPINNER`（原生简约转圈）两档，供后续设置页接入开关。动图资源按逻辑名 `R.drawable.loading_whale` 引用，当前落盘为 `res/drawable-nodpi/loading_whale.gif`（12 帧 GIF，640 × 360）；同名替换为 Animated WebP 时资源引用不变。

API 28+ 由 `AnimatedLoadingDrawableFactory` 在后台单线程 `HandlerThread` 上调用 `ImageDecoder.decodeDrawable`，经 `OnHeaderDecodedListener` 按目标边长 `setTargetSize` 降采样并启用 `ALLOCATOR_SOFTWARE`，仅接受 `AnimatedImageDrawable`（兼容 GIF 与 Animated WebP）；解码结果回传主线程后按视图代际与解码序号校验，仅在当前请求仍有效时挂载并 `start()`。API < 28 且资源为 GIF 时，使用基于 `android.graphics.Movie` 的 `LegacyMovieGifDrawable` 逐帧绘制。`ActivityManager.isLowRamDevice` 为 `true`、解码失败或样式为 `MINIMAL_SPINNER` 时降级为原生转圈；极简 `PIP` 档仅显示文字，不创建动图解码任务。

隐藏、`onVisibilityChanged`、`onDetachedFromWindow`、`onStop` 与 `onDestroy` 时调用 `stopAnimation()` 或 `cancelNow()`：停止 `AnimatedImageDrawable` 或逐帧动画、清空 `ImageView` 的 `Drawable` 与回调、作废旧解码回调并释放资源字节，保证帧调度不常驻、不与视频硬解争抢主线程与图形内存。

## 5. 全端接入与验证边界

| 入口 | 接入方式 | 日志插槽来源 |
|---|---|---|
| 直播 TV（`activity_player.xml` / `TvPlayerActivity`） | XML 中 `UniversalPlayerLoadingOverlay` 声明 `app:loadingVariant="tv"`，共用宿主 `NativePlayerHostActivity` 仅调用 `render` / `clear` / `cancelNow` / `release`；防抖与尺寸分档内置于 `WhaleLoadingView` | 传入空列表时不渲染 |
| 直播手机（`MobileNativePlayerActivity`） | `MobilePlayerLoadingOverlay` 的过渡遮罩在无法细分阶段时经 `fallbackToIndeterminate` 调用 `WhaleLoadingView.submit`，并以 `setTierOverride(FULL)` 固定手机全屏档位；切台、重连与网速文案由过渡遮罩自身承载 | 由过渡遮罩既有文案体系承载 |
| 网页兜底（`CctvWebPlayerActivity`） | 复用 `MobilePlayerLoadingOverlay`，自动获得同一自定义视图 | 同上 |
| 点播（`VodPlayerActivity` / `activity_vod_player.xml`） | XML 中 `UniversalPlayerLoadingOverlay` 声明 `app:loadingVariant="phone"`，承接起播与首帧后缓冲；`vodStartupDiagnostics` 诊断日志插槽不变 | `VodStartupDiagnosticBuffer` 的四行只读事件流 |

纯 JVM 单元测试覆盖防抖控制器的立即展示、缓冲延迟确认、最短展示、待隐藏取消、过期回调丢弃与尺寸分档判定；静态检查覆盖 `player/` 包纯度。`check_docs.js` 校验文档索引与交叉引用；亮画面衬底融合、PiP 小窗、TV 焦点穿透与低内存降级需真机验证。
