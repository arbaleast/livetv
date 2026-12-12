---
title: "UI 与双端路由"
linkTitle: "UI 与双端路由"
description: "当前 main 的 MainActivity 双端分流、Leanback/触控隔离、播放页按键拦截与按端旋转策略"
weight: 90
aliases: ["/docs/dev/ui-routing"]
---

> **读者与前提**：本文面向需要改动 UI、焦点或遥控器交互的开发者，假设你已读过 [架构与数据流]({{< relref "/docs/architecture" >}}) 的双端鸟瞰。本文只讲**双端如何分流、按键如何拦截、旋转如何处理**这些实现细节；普通用户的操作说明见 [电视端操作]({{< relref "/docs/tv" >}})与 [手机/平板操作]({{< relref "/docs/mobile" >}})。所有现行实现均附源码路径，路径前缀为 `app/src/main/java/com/livetv/android/`。

## 1. 双端入口分流

`MainActivity.kt:27-28` 用 `DeviceUtils.isTvDevice(this)` 判定设备形态：

- **非 TV（手机/平板）**：`startActivity(Intent(this, MobileMainActivity::class.java))`，转交触控首页（`RecyclerView` 网格）。
- **TV 设备**：留在 `MainActivity`，加载 Leanback 浏览页 `MainBrowseFragment`。

播放页共享宿主 `ui/player/NativePlayerHostActivity.kt`：它只依赖 `domain/` + Android View + `PlayerManager`，**不做设备形态判断、不硬编码业务数据**；TV 端 `ui/tv/TvPlayerActivity`、触控端 `ui/mobile/MobileNativePlayerActivity` 各自继承宿主、承接专属交互。分流与宿主边界的取舍见 [设计决策与取舍]({{< relref "/docs/design" >}})。

**验证方式**：`DeviceUtilsTest`、`MobileHomeLayoutGuardTest`、双端真机回归（见 [测试策略]({{< relref "/docs/testing" >}})）。

## 2. Leanback 浏览页：焦点与绑定规范

**焦点记忆**：`MainBrowseFragment.loadRows(preserveFocus = true)` + `restoreFocus`，刷新前记录行的**标识**（分类名/"设置"行名）与行内频道 id，刷新后优先按标识找回，标识丢失才退回有界的原行号。不要在 `onItemViewClickedListener` 里重建 adapter（会丢焦点位置）。焦点标识由 `onItemViewSelectedListener` 维护。

**Presenter 生命周期**（`ChannelCardPresenter` 继承 `androidx.leanback.widget.Presenter`）：
- `onCreateViewHolder(parent)`：只从 `parent.context` 取 Context，不缓存 Activity/Fragment、不做 IO；
- `onBindViewHolder(holder, item)`：完整覆盖所有可变属性（`titleText` / `contentText`），不做网络/磁盘；
- `onUnbindViewHolder(holder)`：清理 `mainImage` / `badgeImage` 引用，避免图片加载器持有已销毁的 View。

每个 `ListRow` 各持一个 `ChannelCardPresenter` 实例，互不共享状态。

## 3. 播放页按键拦截（TV 与触控）

**关键约束**：按键拦截在 `ui/tv/TvPlayerActivity.dispatchKeyEvent`，**不是** `onKeyDown`；触控端对应 `ui/mobile/MobileNativePlayerActivity.dispatchKeyEvent`。原因是 Media3 `PlayerView.dispatchKeyEvent` 会早于 `Activity.onKeyDown` 拿到事件，并在"收到方向键且控制器未完全可见"时调 `maybeShowController()` 后吞掉事件——只在 `onKeyDown` 处理会导致真机上切台与 OK 重试失效（实测 D1/D2）。因此拦截前移到视图树分发之前。其余按键策略在 `util/PlayerKeyPolicy.kt`。

**TV 播放页按键映射**（`dispatchKeyEvent`）：

| 按键 | 控制器未由用户呼出 | 控制器已由用户呼出 |
|---|---|---|
| 上 / 下 | 切上一台/下一台（循环），显示"已切换到：xxx" | 交还 `PlayerView` 或侧边选台栏 |
| 左 / 菜单 | 呼出侧边频道选台栏并聚焦当前频道 | 交还控制器或选台栏 |
| 右 | 交回系统默认 | 选台栏打开时收起；控制器打开时交还控制器 |
| 确认 | Error 态手动重置；正常态呼出控制器并标记"用户呼出" | 选台栏打开时切到焦点频道并收起；控制器打开时执行按钮 |
| 返回 | 关闭 Activity | 先收起侧边选台栏，其次隐藏控制器并清除"用户呼出"标记 |

**控制器可见性判定**：不查 `PlayerView.isControllerFullyVisible`（隐藏动画期间仍返回 true）；设 `controllerAutoShow = false`，切台只看"用户是否主动呼出过控制器"这个标记——Media3 切源后异步弹出的控制器不影响连续切台（实测 D4）。

**切台连带行为**：切台丢弃旧频道重试状态（`RetryPolicy.onChannelSwitched`，新频道从主源、计数 0 开始）；不重建 ExoPlayer（同一实例跨 `onStart`/`onStop` 复用，只重建 `MediaSource`）；频道来自 `ChannelNavigator` 扁平列表，定位失败保留当前频道；清空待执行重试任务，旧任务延迟回调校验"频道没变"（见 [双源媒体管线]({{< relref "/docs/media-pipeline" >}})）。

## 4. 触控端隔离与交互

**入口隔离**：`isTouchDevice = !DeviceUtils.isTvDevice(this)`。所有触控视图（`view_tap_catcher` / `touch_overlay_container` / `drawer_scrim` / `channel_drawer`）在布局里默认 `GONE`，仅 `isTouchDevice` 为真时可见——因此 TV 端焦点树与按键路径完全不含这些视图。`MobileNativePlayerActivity.setupTouchUi()` 启用触控浮层，显隐由 `MobilePlayerChromeController` 承载。

| 操作 | 行为 |
|---|---|
| 轻触画面 | 切换浮层显隐 |
| 顶栏「返回」 | `finish()` |
| 顶栏「频道列表」 | 打开右侧抽屉（`openDrawer()` + `ChannelDrawerModel`，280dp，当前频道标"播放中"并自动定位） |
| 底部「上一台/下一台」 | `switchChannel(direction)`，与遥控器共用状态流 |
| 底部「重试」 | 仅错误态可见，`playerManager.manualReset()` |

浮层显示后 `TOUCH_OVERLAY_AUTO_HIDE_DELAY_MS = 5000` 自动收起，**错误态不自动隐藏**；`renderState()` 每次同步 `overlayRetry` 可见性，离开错误态立即收起；`onDestroy()` 移除所有 `postDelayed` 回调，不持有 Activity。文案分端：触控 `player_error_hint_touch`，TV `player_error_hint`。

## 5. 按端旋转策略（B18 / B19）

**两条入口、同一个底层策略**，不可混用：

- **TV 端**：`ui/tv/TvPlayerActivity` 调 `PlayerTransitionAndPipPolicy.resolveInitialOrientation`，锁定横屏（`SCREEN_ORIENTATION_LANDSCAPE`）。
- **手机 / WebView 端**：`ui/mobile/MobileNativePlayerActivity` 与 WebView 的 `CctvWebPlayerActivity` 调 `PlayerTransitionHelper.resolveInitialOrientation`，默认正/反横屏（`SCREEN_ORIENTATION_SENSOR_LANDSCAPE`），支持手动切竖屏。
- 两者底层都落到 `PlayerOrientationPolicy.resolveRequestedOrientation` 计算最终 `requestedOrientation`。

三者在 manifest 声明 `configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden"`，旋转由 `onConfigurationChanged` 刷新沉浸式与 `displayCutout`/`systemBars` 安全区，不释放 `ExoPlayer`、不中断播放；`onSaveInstanceState` 保存当前频道 id 防止后台重建回退。

**验证方式**：`PlayerTransitionAndPipPolicyTest`、`PlayerTransitionHelper` 相关测试、真机旋转回归。

## 6. 无障碍与自检清单

- 所有可见文案走 `strings.xml`（`player_*`）；焦点项有可读内容描述；错误提示给可执行指引而非错误码。
- 新增界面自检：能否只用 D-Pad + OK + Back 完成全部操作？焦点是否被重建列表冲掉？`onUnbindViewHolder` 是否清理引用？是否误用触摸控件？新增触控视图是否默认 `GONE`？延时/动画是否在 `onDestroy` 移除回调？

## 前置阅读 / 下一步

- **前置阅读**：[架构与数据流]({{< relref "/docs/architecture" >}})（双端鸟瞰）、[双源媒体管线]({{< relref "/docs/media-pipeline" >}})（切台背后的播放状态流）
- **下一步**：[测试策略]({{< relref "/docs/testing" >}})（真机回归清单）、[设计决策与取舍]({{< relref "/docs/design" >}})（单 APK 双端取舍）
