---
title: 播放器通用加载层
linkTitle: 通用加载层
description: 全端通用大肥鱼加载视图的双风格切换、组件结构、内置防闪烁、尺寸分档、异步解码降级与交互穿透契约
weight: 65
params:
  doc_status: implemented
---

跨场景播放器加载层服务于直播起播、直播切台、直播重连、播中缓冲与点播起播，落盘于 `ui/shared/playerloading/`。`WhaleLoadingView` 是全端通用的自定义 View，封装统一状态提交、内置防闪烁、进度条上方水平居中的大肥鱼动图与文案、播中衬底、自适应尺寸和解码降级，并支持在手机端设置页与电视端设置弹窗切换两套角色动图风格；`UniversalPlayerLoadingOverlay` 在其外层增加左下角只读线路 / 解码器日志插槽，供直播双端宿主、手机端过渡遮罩与点播播放页共同消费。精确阈值见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，焦点与安全区基线见[视觉基线、焦点体系与浮层共用边界]({{< relref "/docs/develop/ui/design-system" >}})。

## 1. 组件分层与依赖方向

| 层 | 载体 | 职责 | 依赖边界 |
|---|---|---|---|
| 状态与防抖策略层 | `PlayerLoadingState`、`PlayerLoadingRequest`、`PlayerLoadingScheduler`、`PlayerLoadingDebounceController` | 统一场景枚举、延迟确认、最短展示窗口、生成序号防陈旧回调 | 纯 Kotlin，零 `android.*`；调度时钟由视图注入 |
| 通用自定义视图层 | `WhaleLoadingView`、`LoadingVisualVariant`、`LoadingVisualTier`、`resolveLoadingVisualTier` | 对外统一状态接口、内置防闪烁、容器尺寸分档、动图 / 转圈视觉、衬底与交互穿透、生命周期停帧 | 依赖策略层、骨架层与解码层，不含具体 Activity |
| 双风格分层骨架层 | `WhaleRigPoseEvaluator`、`WhaleRigPose`、`WhaleRigExpression`、`WhaleRigSpec`、`WhaleMaidRigPoseEvaluator`、`WhaleMaidRigSpec`、`ArmSlot`、`ArmSlotSpec`、`WhaleRigView`、`WhaleRigBitmaps` | 纯函数姿态时间轴、512 逻辑舞台锚点、手臂动作槽位、双角色透明 WebP 分层绘制与单 `ValueAnimator` 驱动 | 姿态计算为纯 Kotlin；自绘视图仅依赖 Android 框架，不含业务状态机 |
| 通用容器层 | `UniversalPlayerLoadingOverlay` | 进度条上方水平居中 `WhaleLoadingView` 与左下角只读日志双插槽、XML 变体属性映射 | 仅持有上述视图与只读日志 `TextView` |
| 解码与降级层 | `LoadingStyle`、`LoadingCharacterStyle`、`AnimatedLoadingDrawableFactory` | 按风格选择真 Alpha 分层资源、后台线程异步解码、低内存与异常降级 | 仅依赖 Android 框架与通用资源，不含业务状态机 |

`player/` 包维持纯 Kotlin 策略层约束，本模块全部落在 `ui/shared/playerloading/`，不触碰 `player/` 目录清单；`ui/shared/` 不反向导入 `ui/tv/`、`ui/mobile/` 或 `ui/vod/` 下的具体 Activity，避免循环依赖。

## 2. 统一状态接口与内置防闪烁

`WhaleLoadingView` 对外提供 `submit(request)`、`hide()`、`cancelNow()`、`setVariant(...)`、`setTierOverride(...)`、`setStyle(...)` 与 `release()`。`PlayerLoadingRequest` 承载 `IDLE`、`INITIAL_LOAD`、`CHANNEL_SWITCH`、`BUFFERING`、`RECONNECTING` 五个场景、动态主文案 `primaryText`（默认 `正在加载...`，直播可传切台、重连或实时网速文案）、可选 `debugLogs: List<String>`、`backgroundLit` 标记、`immediate` 强制标记与 `LoadingStyle`。`backgroundLit = false` 表示起播 / 切台纯黑底，`backgroundLit = true` 表示视频画面之上缓冲，该标记决定衬底表现；日志由外层容器独立渲染。

视图内置的 `PlayerLoadingDebounceController` 通过主线程 `Handler` 调度：

- `INITIAL_LOAD`、`CHANNEL_SWITCH`、`RECONNECTING` 立即展示。
- `BUFFERING` 与 `backgroundLit = true` 的播中缓冲延迟 `250 ms` 确认仍未恢复后展示；`immediate = true` 可强制立即展示。等待期内收到 `IDLE` 即取消，不产生闪现。
- 一旦展示，至少保留 `300 ms` 再隐藏；不足时计算剩余时间延后隐藏，期间新请求会取消待隐藏任务。
- 每次请求自增生成序号，过期定时器回调直接丢弃。`hide()` 遵守最短展示窗口，`cancelNow()` 立即清空所有待执行任务并卸载画面，供 `onStop` 与 `onDestroy` 调用。

主文案可由调用方按场景传入加载提示、切台提示或实时网速；日志插槽内容变化且加载层已展示时可直接刷新日志，不重置防抖计时，也不改变动图列锚点。点播起播诊断流由 `VodStartupDiagnosticBuffer` 生成最多 4 行时间轴，以错落透明度文本经 `setDebugLogs(CharSequence)` 写入同一下方日志插槽，首帧渲染后 300 ms 淡出；首帧后的拖动进度条缓冲由共享 `PlayerDiagnosticLogController` 驱动，使用 `VodBufferDiagnosticAggregator` 将 Media3 的清单与媒体分片请求按类型聚合为最多 3 行：活跃请求计数、最近完成项、最近失败或最新解码器。同一加载任务按 `loadTaskId` 原地更新，取消只扣减活跃计数，不生成完成行；转换完成与失败使用独立的成功 / 错误色调，正常行保留错落透明度，恢复就绪后由控制层先清除文本再隐藏，不写入预设的占位文案；宿主不得另建重复日志视图。

## 3. 容器尺寸分档与交互穿透

`UniversalPlayerLoadingOverlay` 在布局中通过 `app:loadingVariant`（`auto` / `phone` / `tv`）声明设备档位并经 `setVariant` 传给 `WhaleLoadingView`；默认 `auto` 依据系统界面模式与容器尺寸综合判定，宿主在布局中显式声明 `tv` 或 `phone`。按实际测量宽高（dp）落到四档：

| 档位 | 判定条件 | 动图尺寸 | 文案字号 | 图文间距 | 圆角 |
|---|---|---|---|---|---|
| `PIP` | 容器高度 `< 180 dp` | 隐藏动图，仅显示极简加载文字 | `11 sp` | `4 dp` | 无衬底 |
| `COMPACT` | 手机半屏小窗：高度 `180 dp` 至 `420 dp` 且不满足全屏条件 | `76 dp × 76 dp` | `12 sp` | `6 dp` | `16 dp` |
| `FULL` | 手机全屏：高度 `≥ 420 dp`，或高度 `≥ 300 dp` 且宽高比 `≥ 1.7` | `110 dp × 110 dp` | `13 sp` | `8 dp` | `20 dp` |
| `TV` | `tv` 变体且高度 `≥ 180 dp` | `144 dp × 144 dp` | `16 sp` | `12 dp` | `24 dp` |

动图与文案置于水平居中的垂直列，以固定锚点距进度条上方 `92 dp + bottomSafeInset`，与左下角日志插槽的高度完全解耦；日志行数增减、滚动更新或淡出均不推动动图列上下移动。左下角只读诊断日志同样以 `92 dp + bottomSafeInset` 为底边锚点，按容器宽度约束最大宽度以避开居中动图列，最多 6 行、超出省略，从上向下增长但不影响动图位置；点播诊断流自身先聚合为最多 3 行再写入该插槽。文案紧随动图下方按档位图文间距排列。动图槽按档位为正方形区域，女仆款与卫衣款均在 `512 × 512` 逻辑舞台内等比居中绘制；两类素材均保留真实 Alpha 通道与平滑透明边缘，不做黑底阈值抠图，因此起播纯黑态与黑屏自然融合、播中亮画面缓冲态也不出现黑点噪点或黑影。容器仅按档位圆角做 `clipToOutline` 柔边裁切，`bg_player_loading_medallion.xml` 为纯透明底且无描边与阴影。

视图及全部子视图设置 `clickable = false`、`focusable = false`、`focusableInTouchMode = false` 与 `descendantFocusability = BLOCK_DESCENDANTS`，并重写触摸与按键分发返回 `false`。手机端点击、双击与滑动手势直接穿透至播放器手势层；直播与 WebView 加载遮罩的单击由手势层转交 `onOverlayTap` 唤出控制栏，纵向亮度 / 音量手势继续由现有控制器处理，WebView 的非纵向触摸仍交还页面；TV 端不可获焦，卡顿时上下切台与返回键仍由播放页正常消费。

## 4. 异步解码、内存与降级

`LoadingStyle` 提供 `WHALE_ANIMATION`（动图）与 `MINIMAL_SPINNER`（原生简约转圈）两档，其中后者仍作为低内存与解码失败降级路径。动图角色风格由独立的 `LoadingCharacterStyle` 表达：女仆款与卫衣款均由透明 WebP 分层骨架经 `WhaleRigView` 绘制，单循环 `2400 ms`；女仆款绘制静态底图、4 张表情贴片、三个共画布手臂槽位、筷尖米饭、鲸鱼尾、呆毛与双耳，卫衣款绘制静态底图、4 张表情贴片、三个共画布手臂槽位、筷尖米饭、鲸鱼尾与呆毛：

| 风格枚举 | 设置文案 | 资源 | 来源 |
|---|---|---|---|
| `MAID`（默认） | 女仆款 | `res/drawable-nodpi/whale_maid_base.webp`、`whale_maid_expr_happy.webp`、`whale_maid_expr_eat.webp`、`whale_maid_expr_chew.webp`、`whale_maid_expr_blink.webp`、`whale_maid_arm_rest.webp`、`whale_maid_arm_dip.webp`、`whale_maid_arm_eat.webp`、`whale_maid_rice.webp`、`whale_maid_tail.webp`、`whale_maid_ahoge.webp`、`whale_maid_ear_left.webp`、`whale_maid_ear_right.webp` | 深蓝女仆装、持碗吃饭的蓝发女孩 13 张分层部件（1 张 `512 × 512` 底图、4 张 `168 × 123` 表情、3 张 `174 × 162` 共画布手臂槽位 REST / DIP / EAT、`40 × 19` 米饭、`155 × 141` 尾巴、`82 × 59` 呆毛、`78 × 76` 左耳、`80 × 80` 右耳） |
| `HOODIE` | 卫衣款 | `res/drawable-nodpi/whale_rig_base.webp`、`whale_rig_expr_happy.webp`、`whale_rig_expr_eat.webp`、`whale_rig_expr_chew.webp`、`whale_rig_expr_blink.webp`、`whale_rig_arm_rest.webp`、`whale_rig_arm_dip.webp`、`whale_rig_arm_eat.webp`、`whale_rig_rice.webp`、`whale_rig_tail.webp`、`whale_rig_ahoge.webp` | 米色连帽卫衣、鱼发夹的蓝发女孩 11 张分层部件（1 张 `512 × 512` 底图、4 张 `168 × 127` 表情、3 张 `131 × 144` 共画布手臂槽位 REST / DIP / EAT、`48 × 41` 米饭、`152 × 103` 尾巴、`52 × 58` 呆毛） |

风格偏好由 `PlayerUiPreferences` 以 `loading_character_style` 键持久化于双端共用的 `livetv_mobile_ui` 偏好文件，默认 `maid`，另一取值为 `hoodie`。手机端全屏设置页的「外观与交互」分组与电视端设置弹窗提供「加载动图样式」双档切换，点击后立即写入偏好并生效：下一次加载展示直接采用新风格；若当前加载层正在显示，先停止动画并释放旧骨架位图，再按新风格重新解码挂载。替换或新增风格时扩展 `LoadingCharacterStyle`、解码工厂与对应视图挂载分支，视图状态机、防抖与尺寸分档链路不变。

`AnimatedLoadingDrawableFactory` 在后台共享单线程 `HandlerThread` 上按角色风格分两组解码。`decodeRigAsync` 根据 `LoadingCharacterStyle` 按固定顺序将女仆款 13 张或卫衣款 11 张 WebP 解码为 `ARGB_8888` 位图并返回 `WhaleRigBitmaps`，单张失败时回收已解码位图并回调空结果。解码结果回传主线程后按视图代际与解码序号校验，仅在当前请求仍有效时调用 `rigView.setAssets(bitmaps)` 再 `play()`。同一档位与样式的高频 `submit` 只更新文案，不重新解码、不重设素材。`ActivityManager.isLowRamDevice` 为 `true`、解码失败或样式为 `MINIMAL_SPINNER` 时降级为原生转圈；极简 `PIP` 档仅显示文字，不创建动图解码任务。

双角色姿态分别由纯函数 `WhaleRigPoseEvaluator` 与 `WhaleMaidRigPoseEvaluator` 按 `progress ∈ [0, 1)` 计算：尾巴以每周期两次正弦轻摆；卫衣款与女仆款的呆毛均保持固定站姿，不参与循环摆动；女仆款双耳按错相位轻颤。双角色手臂均在 REST、DIP、EAT 三个预对齐槽位间按相位硬切，槽位在素材导出阶段已完成筷尖与碗口、张口中心的对齐，绘制阶段只在槽位内绕同一肩点做小角度旋转；卫衣款按进度 `0.14`、`0.34`、`0.52` 切换槽位并在 `0.34` 至 `0.40` 显示米饭，女仆款按 `0.08`、`0.22`、`0.50` 切换槽位并在 `0.14` 至 `0.38` 显示米饭，二者配合 `HAPPY`、`EAT`、`CHEW`、`BLINK` 四种表情贴片。`WhaleRigView` 用单个 `ValueAnimator` 驱动进度，严格按尾巴、双耳、底图、呆毛、表情、米饭、手臂的层级绘制；`onDraw` 复用 `Paint`、矩阵与姿态对象，不随帧分配对象。系统关闭动画时保持 `t = 0` 的开心默认姿态。

自身或祖先不可见、窗口不可见时暂停动画器，重新可见且仍挂载时恢复；`onDetachedFromWindow`、`onStop`、`onDestroy` 或 `cancelNow()` 时停止动画、取消回调并释放当前角色的一套分层位图，保证帧调度与 `ValueAnimator` 不常驻、不与视频硬解争抢主线程与图形内存。

## 5. 全端接入与验证边界

| 入口 | 接入方式 | 日志插槽来源 |
|---|---|---|
| 直播 TV（`activity_player.xml` / `TvPlayerActivity`） | XML 中 `UniversalPlayerLoadingOverlay` 声明 `app:loadingVariant="tv"`，共用宿主 `NativePlayerHostActivity` 仅调用 `render` / `clear` / `cancelNow` / `release`；防抖与尺寸分档内置于 `WhaleLoadingView` | 传入空列表时不渲染 |
| 直播手机（`MobileNativePlayerActivity`） | `MobilePlayerLoadingOverlay` 的过渡遮罩在无法细分阶段时经 `fallbackToIndeterminate` 调用 `WhaleLoadingView.submit`，并以 `setTierOverride(FULL)` 固定手机全屏档位；切台、重连与网速文案由过渡遮罩自身承载 | 由过渡遮罩既有文案体系承载 |
| 网页兜底（`CctvWebPlayerActivity`） | 复用 `MobilePlayerLoadingOverlay`，自动获得同一自定义视图 | 同上 |
| 点播（`VodPlayerActivity` / `activity_vod_player.xml`） | XML 中 `UniversalPlayerLoadingOverlay` 声明 `app:loadingVariant="phone"`，承接起播与首帧后缓冲及唯一诊断日志出口 | 起播由 `VodStartupDiagnosticBuffer` 生成四行只读事件流并在首帧后 300 ms 淡出；首帧后缓冲由 `PlayerDiagnosticLogController` 驱动 `VodBufferDiagnosticAggregator`，聚合为最多三行后复用同一插槽，恢复就绪时清除并隐藏 |

纯 JVM 单元测试覆盖防抖控制器的立即展示、缓冲延迟确认、最短展示、待隐藏取消、过期回调丢弃与尺寸分档判定、双角色姿态闭环连续性及表情与米饭相位、双角色三手臂槽位与槽位几何、24 张 WebP 的 Alpha 标志与逻辑尺寸，以及旧逐帧资源已移除；静态检查覆盖 `player/` 包纯度、分层绘制顺序与单动画器生命周期约束。`check_docs.js` 校验文档索引与交叉引用；双端设置入口双风格切换即时生效与跨重启保留、双角色实机节奏与筷尖对位、亮画面边缘融合、PiP 小窗、TV 焦点穿透与低内存降级需真机验证。
