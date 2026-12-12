---
title: "UI 与双端路由"
linkTitle: "UI 与双端路由"
description: "当前 main 的 MainActivity 双端分流、Leanback/触控隔离、播放页按键拦截、CCTV 播放拦截与按端旋转策略"
weight: 90
aliases: ["/docs/dev/ui-routing"]
---

> **读者与前提**：本文面向需要改动 UI、焦点或遥控器交互的开发者，假设你已读过 [架构与数据流]({{< relref "/docs/architecture" >}}) 的双端鸟瞰。本文只讲**双端如何分流、按键如何拦截、CCTV 如何在 TV 端拦截、旋转如何处理**这些实现细节；普通用户的操作说明见 [电视端操作]({{< relref "/docs/tv" >}})与 [手机/平板操作]({{< relref "/docs/mobile" >}})。双源目录合并的宏观数据流见[架构与数据流]({{< relref "/docs/architecture" >}})，双引擎选型的取舍见[设计决策与取舍]({{< relref "/docs/design" >}})。所有现行实现均附源码路径，路径前缀为 `app/src/main/java/com/livetv/android/`。

## 1. 双端入口分流

`MainActivity.kt:27-28` 用 `DeviceUtils.isTvDevice(this)` 判定设备形态：

- **非 TV（手机/平板）**：`startActivity(Intent(this, MobileMainActivity::class.java))` 后 `finish()`，转交触控首页（`RecyclerView` 网格）。
- **TV 设备**：留在 `MainActivity`，`:38` `replace(R.id.main_browse_fragment, MainBrowseFragment())` 加载 Leanback 浏览页。

播放页共享宿主 `ui/player/NativePlayerHostActivity.kt:59`（`abstract class NativePlayerHostActivity : AppCompatActivity()`）：它只依赖 `domain/` + Android View + `PlayerManager`，**不做设备形态判断、不硬编码业务数据**；TV 端 `ui/tv/TvPlayerActivity.kt:38`、触控端 `ui/mobile/MobileNativePlayerActivity.kt:50` 各自继承宿主、承接专属交互。

**验证方式**：`DeviceUtilsTest`、`MobileHomeLayoutGuardTest`、双端真机回归（见 [测试策略]({{< relref "/docs/testing" >}})）。

## 2. Leanback 浏览页：焦点与绑定规范

**焦点记忆**（`MainBrowseFragment`）：

| 环节 | 源码坐标 |
|---|---|
| 加载入口 `loadRows(preserveFocus: Boolean)` | `:122`，调用点 `:95`/`:111`/`:319` |
| 恢复焦点 `restoreFocus`（经 `FocusRestorePolicy.resolveRowIndex`） | `:215`、`:223` |
| 焦点标识字段 `selectedRowKey`/`selectedItemKey` | `:53-57` |
| 行头名 `rowHeaderName()` | `:231` |

规则：刷新前记录行的**标识**（行头名/"设置"行名）与行内频道 id；刷新后优先按标识找回，标识丢失才退回有界的原行号。不要在 `onItemViewClickedListener` 里重建 adapter（会丢焦点位置）；焦点标识由 `onItemViewSelectedListener` 维护。

> "设置"行真实存在（`MainBrowseFragment.kt:175`，`tv_row_settings`，含"重新加载频道"/"检查更新"卡），是焦点标识的一部分。源码里个别注释仍写"设置与订阅"，属过时措辞，行名以 `strings.xml` 为准。

**Presenter 生命周期**（`ui/ChannelCardPresenter.kt`，继承 `androidx.leanback.widget.Presenter`）：
- `onCreateViewHolder`（`:32`）：只从 `parent.context` 取 Context，不缓存 Activity/Fragment、不做 IO；
- `onBindViewHolder`（`:49`）：完整覆盖所有可变属性（`titleText` / `contentText`），不做网络/磁盘；
- `onUnbindViewHolder`（`:67`，清理在 `:72-73`）：清理 `mainImage` / `badgeImage` 引用，避免图片加载器持有已销毁的 View。

每个 `ListRow` 各持一个 `ChannelCardPresenter` 实例，互不共享状态。

## 3. 播放页按键拦截（TV 与触控）

**关键约束**：按键拦截在 `dispatchKeyEvent`，**不是** `onKeyDown`：

| 端 | 拦截点 | 对比（不用于拦截） |
|---|---|---|
| TV | `ui/tv/TvPlayerActivity.dispatchKeyEvent`（`:227`） | `onKeyDown`（`:280`） |
| 触控 | `ui/mobile/MobileNativePlayerActivity.dispatchKeyEvent`（`:509`） | `onKeyDown`（`:558`） |

> **为什么前移**：Media3 `PlayerView.dispatchKeyEvent` 会早于 `Activity.onKeyDown` 拿到事件，并在"收到方向键且控制器未完全可见"时调 `maybeShowController()` 后吞掉事件——只在 `onKeyDown` 处理会导致真机上切台与 OK 重试失效，因此拦截前移到视图树分发之前。

两端统一走 `util/PlayerKeyPolicy.kt` 的 `resolveDispatchKeyDown`（`:35`）与 `resolveBackKeyDown`（`:79`），TV 传 `isTouchChrome=false`（`:235`）、手机传 `true`（`:512`）。

**TV 播放页按键映射**（`dispatchKeyEvent`）：

| 按键 | 控制器未由用户呼出 | 控制器已由用户呼出 |
|---|---|---|
| 上 / 下 | 切上一台/下一台（循环），显示"已切换到：xxx" | 交还 `PlayerView` 或侧边选台栏 |
| 左 / 菜单 | 呼出侧边频道选台栏并聚焦当前频道 | 交还控制器或选台栏 |
| 右 | 交回系统默认 | 选台栏打开时收起；控制器打开时交还控制器 |
| 确认 | Error 态手动重置；正常态呼出控制器并标记"用户呼出" | 选台栏打开时切到焦点频道并收起；控制器打开时执行按钮 |
| 返回 | 关闭 Activity | 先收起侧边选台栏，其次隐藏控制器并清除"用户呼出"标记 |

**控制器可见性判定**：不查 `PlayerView.isControllerFullyVisible`（隐藏动画期间仍返回 true）；设 `controllerAutoShow = false`，切台只看"用户是否主动呼出过控制器"这个标记——Media3 切源后异步弹出的控制器不影响连续切台。

**切台防抖**：`util/TvZapDebouncePolicy.kt:18` `DEBOUNCE_MS = 300L`，`resolveTargetIndex`（`:43-48`）在连按时解析目标频道；策略层不硬编码 CCTV，靠 `isPlayable` 回调跳过不可播频道——`TvPlayerActivity.kt:423-428` 传 `isPlayable = { canRotateTo(channels[it]) }`，`commitPendingZap`（`:449`/`:453`）二次兜底。

**切台连带行为**：

| 项 | 行为 |
|---|---|
| 重试状态 | 切台丢弃旧频道重试状态（`RetryPolicy.onChannelSwitched`，新频道从主源、计数 0 开始） |
| ExoPlayer 实例 | 不重建，同一实例跨 `onStart`/`onStop` 复用，只重建 `MediaSource` |
| 频道来源 | `ChannelNavigator` 扁平列表，定位失败保留当前频道 |
| 待执行重试 | 清空；旧任务延迟回调校验"频道没变"（见 [双源媒体管线]({{< relref "/docs/media-pipeline" >}})） |

## 4. TV 端 CCTV 播放拦截

TV 浏览列表里**仍会显示** CCTV 频道（目录是 CCTV+MGTV 合并快照），但交互层全部拦截为"电视端暂不支持央视频道播放"，不启动播放：

- 路由判定 `util/TvChannelRoutePolicy.kt:26` `decide(channel)`：`cctv:` 前缀（`CCTV_PREFIX` `:20`）→ `TvChannelRouteAction.UnsupportedCctv`（`:27`）；`streamUrl` 非空或 `mgtv:` 前缀 → `PlayNative`（`:28-29`），其余 `NoStreamUrl`。
- 点击拦截：`ui/MainBrowseFragment.kt:284-290`（Toast `tv_cctv_unsupported`，不起播）。
- 抽屉选台与切台提交拦截：`ui/tv/TvPlayerActivity.kt:216-218`、`:453-457`。
- 旋转可达性：`:193-194` `canRotateTo = !TvChannelRoutePolicy.isCctvChannel(...)`。
- CCTV 在 TV 端的实际可播放路径是手机端 WebView 引擎，见 [双源媒体管线]({{< relref "/docs/media-pipeline" >}})。

## 5. 触控端隔离与交互

**入口隔离**：`isTouchDevice = !DeviceUtils.isTvDevice(this)`。触控 UI 由 `ui/mobile/MobilePlayerChromeController.kt:30` 与布局 `view_mobile_player_chrome.xml` 承载。手机端 `MobileNativePlayerActivity` 与 WebView 端 `CctvWebPlayerActivity` 是**两个独立 Activity，共享同一 controller 与布局**，不是"单个共用 Activity 的 GONE 切换"。

| 载体 | 坐标 |
|---|---|
| controller + 布局 | `ui/mobile/MobilePlayerChromeController.kt:30`、`view_mobile_player_chrome.xml` |
| `MobileNativePlayerActivity` | `:575` 设 chromeRoot VISIBLE、`:577` 建 controller |
| `CctvWebPlayerActivity` | `:341/:342` 对应 addView + 建 controller |

布局子控件（`chrome_video_info` / `ad_mute_badge` / `top_bar` / `bottom_bar` / `lock` / `hud` / `error_card` / `drawer_scrim` / `drawer_panel`）默认 `android:visibility="gone"`，由 controller 按状态切换显隐。

| 操作 | 行为 |
|---|---|
| 轻触画面 | 切换浮层显隐 |
| 顶栏「返回」 | `finish()` |
| 顶栏「频道列表」 | 打开右侧抽屉（`ChannelDrawerModel` `ui/shared/ChannelDrawerModel.kt:39`，280dp，当前频道标"播放中"并自动定位） |
| 底部「上一台/下一台」 | 与遥控器共用状态流切换频道 |
| 底部「重试」 | 仅错误态可见，`playerManager.manualReset()` |

**自动收起常量**（`ui/mobile/MobilePlayerChromePolicy.kt`）：

| 常量 | 值 | 坐标 |
|---|---|---|
| `CHROME_AUTO_HIDE_MS` | `3_500L` | `:50` |
| `LOCK_BUTTON_AUTO_HIDE_MS` | `2_000L` | `:56` |
| `HUD_AUTO_HIDE_DELAY_MS` | `800L` | `:59` |

> **错误态不自动隐藏**：`shouldAutoHideControls()`（`:253-260`）含 `!state.isErrorVisible`，`showError()`（`:587`）会 `removeCallbacks`。文案分端：触控 `player_error_hint_touch`，TV `player_error_hint`。

## 6. 按端旋转策略与画中画

**两条入口、同一个底层策略**，不可混用：

- **TV 端**：`ui/tv/TvPlayerActivity` 调 `ui/shared/PlayerTransitionAndPipPolicy.resolveInitialOrientation`，锁定横屏（`SCREEN_ORIENTATION_LANDSCAPE`）。
- **手机 / WebView 端**：`ui/mobile/MobileNativePlayerActivity` 与 `CctvWebPlayerActivity` 调 `ui/shared/PlayerTransitionHelper.resolveInitialOrientation`，默认正/反横屏（`SCREEN_ORIENTATION_SENSOR_LANDSCAPE`），支持手动切竖屏。
- 两者底层都落到 `util/PlayerOrientationPolicy.kt:28-29` `resolveRequestedOrientation`：TV → `ORIENTATION_LANDSCAPE`，非 TV → `ORIENTATION_SENSOR_LANDSCAPE`。

三者在 manifest 声明 `configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden"`，旋转由 `onConfigurationChanged` 刷新沉浸式与 `displayCutout`/`systemBars` 安全区，不释放 `ExoPlayer`、不中断播放；`onSaveInstanceState` 保存当前频道 id 防止后台重建回退。

**画中画（PiP）**：`PlayerTransitionAndPipPolicy.canEnterPip`（`:93-105`）需同时满足 6 项门禁：

| # | 门禁 |
|---|---|
| 1 | 非 TV |
| 2 | 设备支持 PiP |
| 3 | 非切引擎中 |
| 4 | 非错误态 |
| 5 | 播放已就绪 |
| 6 | Activity 未结束 |

`resolvePipAspectRatio`（`:108-128`）默认 16:9，钳制在 `[101/240, 238/100]`（`:45-52`）。

**验证方式**：`PlayerTransitionAndPipPolicyTest`、`PlayerOrientationPolicyTest`、`TvChannelRoutePolicyTest`、`TvZapDebouncePolicyTest`、`PlayerKeyPolicyTest`、真机旋转回归。

## 7. 无障碍与自检清单

- 所有可见文案走 `strings.xml`（`player_*`）；焦点项有可读内容描述；错误提示给可执行指引而非错误码。
- 新增界面自检：能否只用 D-Pad + OK + Back 完成全部操作？焦点是否被重建列表冲掉？`onUnbindViewHolder` 是否清理引用？是否误用触摸控件？新增触控视图是否默认 `GONE`？延时/动画是否在 `onDestroy` 移除回调？

## 前置阅读 / 下一步

- **前置阅读**：[架构与数据流]({{< relref "/docs/architecture" >}})（双端鸟瞰）、[双源媒体管线]({{< relref "/docs/media-pipeline" >}})（切台背后的播放状态流）
- **下一步**：[测试策略]({{< relref "/docs/testing" >}})（真机回归清单）、[设计决策与取舍]({{< relref "/docs/design" >}})（单 APK 双端取舍）
