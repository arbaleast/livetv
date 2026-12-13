---
title: "UI 与双端路由"
linkTitle: "UI 与双端路由"
description: "设备分流、页面拓扑、Intent Extra 契约、按键与手势拦截、按端旋转与画中画的权威落点"
weight: 90
aliases: ["/docs/dev/ui-routing"]
---

LiveTV 用一份 APK 覆盖遥控器与触控两类设备，页面分流、按键拦截、Intent Extra 契约和按端旋转集中在这几处。双端鸟瞰见[架构与数据流]({{< relref "/docs/architecture" >}})，切台背后的播放状态流见[双源媒体管线]({{< relref "/docs/media-pipeline" >}})，用户操作见[电视端操作]({{< relref "/docs/tv" >}})与[手机/平板操作]({{< relref "/docs/mobile" >}})。源码路径前缀为 `app/src/main/java/com/livetv/android/`。

## 从入口到播放页：页面拓扑

先看两端各自怎么走，再拆每一段。

```
MainActivity 按设备形态分流
  ├─ TV / 遥控器 → MainBrowseFragment（Leanback 浏览页）
  │     └→ TvPlayerActivity（共享宿主 + 遥控器交互）
  └─ 手机 / 平板 → MobileMainActivity（触控网格首页）
        ├→ MobileNativePlayerActivity（原生播放）
        └→ CctvWebPlayerActivity（隔离 WebView 播放）

播放页共享宿主 NativePlayerHostActivity
  ├─ TvPlayerActivity      遥控器按键 / 焦点 / 控制条
  └─ MobileNativePlayerActivity  触控手势 / 浮层 / 画中画
```

入口只判一次形态，之后 TV 留在 Leanback 浏览页、手机走触控网格首页；两个播放页都继承同一宿主，宿主只放共用逻辑，遥控器与触控的专属交互各自落在子类。下面按段拆开。

## 设备判定与首页分流

`MainActivity` 用 `DeviceUtils.isTvDevice` 判形态。非 TV 时 `startActivity` 到 `MobileMainActivity` 后 `finish()`，不留空白页；TV 时留在入口页加载 `MainBrowseFragment` 并锁定横屏。Leanback 的卡片按固定尺寸排版，在手机竖屏上会错位，所以入口处就分到两套首页实现。判定逻辑拆成 Android 门面与纯判定两个重载，纯判定只用 UI 模式与 Leanback 特性两个原始值，能在 JVM 单测里直接断言。

- **判定规则**（`DeviceUtils`）：电视 UI 模式，或系统声明 `FEATURE_LEANBACK`，满足其一即视为 TV；`isTvDevice(context)` 取信号，`isTvDevice(uiModeType, hasLeanbackFeature)` 为纯判定。
- **共享宿主**：播放页共享宿主 `ui/player/NativePlayerHostActivity` 只依赖 domain + Android View + `PlayerManager`，不做形态判断、不硬编码数据；`ui/tv/TvPlayerActivity`、`ui/mobile/MobileNativePlayerActivity` 各自继承宿主。

## 频道路由策略

手机按频道 id 前缀把 `cctv:` 交给隔离 WebView、`mgtv:` 交给原生；TV 只放行 `mgtv:`，拦截 `cctv:`。CCTV 频道页依赖站点自身脚本，只能在隔离 WebView 里播放；TV 端不承载这条链路，但仍会显示 CCTV 频道，因此交互层需要统一拦截并给出明确提示。

- **手机端**：`MobileMainActivity` 按频道 id 前缀分流——`cctv:` → `CctvWebPlayerActivity`，`mgtv:` → 原生播放器。
- **TV 端**：`util/TvChannelRoutePolicy.decide` 返回三种动作——`cctv:` 前缀 → `UnsupportedCctv`；非空 `streamUrl` 或 `mgtv:` 前缀 → `PlayNative`；其余 → `NoStreamUrl`。点击、抽屉选台与切台提交处分别拦截 CCTV，Toast 提示暂不支持。
- **规则一致**：两端路由规则与[双源媒体管线]({{< relref "/docs/media-pipeline" >}})一致；跨引擎尾帧交接细节见该文，本文不复述。

## 按键与手势拦截

TV 与触控的按键拦截都放在 `dispatchKeyEvent`，早于 `onKeyDown`。Media3 的 `PlayerView.dispatchKeyEvent` 会先于 `Activity.onKeyDown` 拿到事件，并在方向键到达且控制器未完全可见时弹出控制器后吞掉事件；只在 `onKeyDown` 处理会导致真机上切台与确认失效。

- **拦截点**：TV 在 `ui/tv/TvPlayerActivity.dispatchKeyEvent`，触控在 `ui/mobile/MobileNativePlayerActivity.dispatchKeyEvent`，两者都先于各自的 `onKeyDown`。两端统一走 `util/PlayerKeyPolicy` 的 `resolveDispatchKeyDown` 与 `resolveBackKeyDown`，TV 传 `isTouchChrome=false`、手机传 `true`。
- **控制器可见性**：设 `controllerAutoShow = false`，切台只认"用户是否主动呼出过控制器"这个标记；不依赖 `isControllerFullyVisible`（隐藏动画期间它仍返回真）。
- **遥控器映射**：上/下切台并显示提示；左呼出侧边选台栏；确认在错误态重置、正常态呼出控制器；返回逐级收起选台栏与控制器后关闭页面。细节见[电视端操作]({{< relref "/docs/tv" >}})。
- **切台防抖**：`util/TvZapDebouncePolicy.resolveTargetIndex` 在连按时解析目标频道，靠 `isPlayable` 回调跳过不可播频道，策略层不硬编码 CCTV。
- **触控交互**：`ui/mobile/MobilePlayerChromeController` 与布局承载浮层，轻触切换显隐、顶部返回、频道列表抽屉、底部上下台与错误态重试；自动收起时长由 `MobilePlayerChromePolicy` 定义，错误态不自动隐藏。细节见[手机/平板操作]({{< relref "/docs/mobile" >}})。

## Intent Extra 契约

本文是频道定位 Extra 键值与恢复优先级的唯一权威落点；外部拉起或跨页跳转按此契约传参。把键名与优先级收在一处，避免各入口各写一套导致串台或恢复错频道。

| 键常量 | 实际键名 | 用途 |
|---|---|---|
| `NativePlayerHostActivity.EXTRA_CHANNEL_ID` | `channel_id` | 原生播放页目标频道 id |
| `NativePlayerHostActivity.EXTRA_STREAM_URL` | `stream_url` | 播放地址 |
| `NativePlayerHostActivity.EXTRA_CHANNEL_NAME` | `channel_name` | 频道名，兜底构造时用 |
| `STATE_CURRENT_CHANNEL_ID` | `current_channel_id` | 进程重建时保存的当前频道 id |
| `CctvWebPlayerActivity.EXTRA_CHANNEL_ID` | `com.livetv.android.extra.CCTV_CHANNEL_ID` | CCTV 网页播放页频道 id |
| `CctvWebPlayerActivity.EXTRA_CHANNEL_NAME` | `com.livetv.android.extra.CCTV_CHANNEL_NAME` | CCTV 网页播放页频道名 |

- **恢复优先级**：`PlayerOrientationPolicy.resolveChannelIdToRestore` 先取保存的 `current_channel_id`，空白时回退 Intent 的 `channel_id`。
- **定位顺序**（`NativePlayerHostActivity.resolveInitialChannel`）：先按 id 在扁平目录里找；未命中且 `stream_url` 非空时按地址找；都没有才用 Extra 构造一个兜底频道。URL 回退只在地址非空时启用，否则空串会匹配到第一个空地址频道造成串台。
- **调试拉起**：完整的 `adb shell am start` 命令见[环境搭建与日常开发]({{< relref "/docs/development" >}})。

## 按端旋转与画中画

TV 锁横屏，手机/平板默认正/反横屏并可手动切竖屏；画中画只在手机端满足门禁时开放。遥控器界面固定横屏；触控端保留旋转自由。两条入口共用底层策略，避免各端各算一套方向。

- **两条入口、同一底层**：TV 的 `TvPlayerActivity` 调 `ui/shared/PlayerTransitionAndPipPolicy.resolveInitialOrientation`；手机的 `MobileNativePlayerActivity` 与 CCTV 网页播放页调 `ui/shared/PlayerTransitionHelper.resolveInitialOrientation`；两者都落到 `util/PlayerOrientationPolicy.resolveRequestedOrientation`——TV 为锁定横屏，非 TV 为正/反横屏。
- **旋转刷新**：`onConfigurationChanged` 刷新沉浸式与安全区，不释放播放器、不中断播放；`onSaveInstanceState` 保存当前频道 id，防止后台重建回退。
- **画中画**：`PlayerTransitionAndPipPolicy.canEnterPip` 需同时满足六项——非 TV、设备支持、非切引擎中、非错误态、播放已就绪、Activity 未结束；宽高比默认 16:9 并钳制在合法区间。

## 改代码前须知与必跑测试

**容易踩的坑**：

- 按键拦截必须在 `dispatchKeyEvent` 且早于 `onKeyDown`，否则会被 Media3 抢先吞掉。
- 不要查 `isControllerFullyVisible` 判断可见性，隐藏动画期间它会误报真。
- 新增触控视图默认设为 `GONE`；延时与动画要在 `onDestroy` 移除回调。
- 不要改 `ui/shared/` 去反向依赖某一端，它被两端与网页播放页共用。
- CCTV 在 TV 端所有入口都要拦截，漏一处就可能起播失败。

**必跑验证矩阵**：

| 改动范围 | 必跑单元测试 | 真机验证 |
|---|---|---|
| 设备分流 | `util/DeviceUtilsTest`、`ui/mobile/MobileHomeLayoutGuardTest` | 是，TV 与手机各进对应首页 |
| 频道路由 | `util/TvChannelRoutePolicyTest` | 是，TV 点 CCTV 有提示且不启播 |
| 按键/防抖 | `util/PlayerKeyPolicyTest`、`util/TvZapDebouncePolicyTest` | 是，遥控器方向键/确认/返回 |
| 焦点恢复 | `util/FocusRestorePolicyTest` | 是，刷新后焦点回到原位置 |
| 旋转与画中画 | `util/PlayerOrientationPolicyTest`、`ui/shared/PlayerTransitionAndPipPolicyTest` | 是，旋转不中断播放、PiP 门禁 |
| 触控手势 | `util/PlayerTouchGestureMathTest`、`ui/mobile/MobilePlayerChromePolicyTest`、`ui/shared/ChannelDrawerModelTest`、`ui/shared/ChannelCategoryPolicyTest` | 是，浮层显隐、抽屉、上下台 |

遥控器手感、控制器可见性与横竖屏旋转无法用纯 JVM 单测发现，必须真机回归；完整测试分层见[测试策略]({{< relref "/docs/testing" >}})。

继续深入可看[架构与数据流]({{< relref "/docs/architecture" >}})与[设计决策与取舍]({{< relref "/docs/design" >}})。
