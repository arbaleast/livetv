---
title: 双端界面、按键拦截与画中画
linkTitle: 双端界面与按键
description: MainActivity 如何分流电视与触控设备、遥控器按键在 dispatchKeyEvent 拦截的原因、300 ms 连按防抖与手机端画中画策略
weight: 60
aliases: ["/docs/ui-routing", "/docs/dev/ui-routing"]
params:
  doc_status: implemented
---

LiveTV 用同一个安装包同时服务两套截然不同的交互方式：电视端只有遥控器的上下左右、确认与返回键，交互围绕“焦点高亮在哪”运转；手机与平板端没有焦点框，交互围绕手指滑动手势、浮层自动收起与横竖屏旋转运转。

本页讲清代码里怎样用**一个入口分流点 + 一个纯净播放宿主**把两端隔离开，互不干扰。

## 1. 页面分流拓扑

```mermaid
flowchart TD
    Entry["MainActivity 唯一桌面入口<br/>DeviceUtils.isTvDevice 判设备形态"]
    Entry -->|电视 / Leanback| Tv["锁定横屏，留当前 Activity<br/>加载 MainBrowseFragment"]
    Entry -->|手机 / 平板触控| Mobile["启动 MobileMainActivity 后 finish 自身"]

    Tv -->|mgtv:| TvMgtv["TvPlayerActivity（继承 NativePlayerHostActivity）"]
    Tv -->|cctv:| TvCctv["TvPlayerActivity（同样原生播放）"]

    Mobile -->|mgtv:| MobMgtv["MobileNativePlayerActivity（继承 NativePlayerHostActivity）"]
    Mobile -->|cctv:| MobCctv["MobileNativePlayerActivity（原生优先，含本地解密）"]

    MobCctv -->|cctv4k 轮播| WebKeep["CctvWebPlayerActivity（常驻兜底）"]
    MobCctv -->|cctv1–17 原生失败| WebFallback["CctvWebPlayerActivity（隔离兜底）"]
    WebFallback -->|兜底内再切 cctv1–17| BackNative["回流原生播放"]

    VodGate{"影视入口可见？<br/>元数据服务配置与本地缓存状态决定"}
    VodGate -->|已配置| VodCatalog["VodCatalogActivity<br/>影视发现（TMDB 目录与资料，豆瓣补充）"]
    VodGate -->|未配置| VodHidden["隐藏入口"]
    VodCatalog --> VodDetail["VodDetailActivity<br/>作品详情与选集"]
    VodDetail --> VodPlayer["VodPlayerActivity<br/>按目标集解析候选并由播放层后台调度"]
    VodPlayer --> VodBack["播完按动作进入下一集 / 返回，逐级退出不回落直播"]
```

> [!IMPORTANT]+ CCTV 原生优先
> 除 4K 点播轮播天生走 WebView 外，所有央视频道一律优先原生播放；只有原生解析或起播失败才降级兜底，且在兜底选台抽屉里再选 `cctv1`–`cctv17` 会回流原生，不会长期停留在 WebView。本页只保留入口级分流概览；WebView 的接管时机、预热保活与尾帧交接等引擎闭环见[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})，全局装配与单向依赖红线见[架构图]({{< relref "/docs/develop/architecture" >}})。

点播入口是独立于直播切台序列的另一条路径：入口显隐由元数据服务配置与本地缓存状态决定；未配置时隐藏，已配置时优先展示 TMDB 驱动的发现目录与基础资料，豆瓣补充中文资料与评分，网络暂不可用且有缓存时优先读取缓存，无缓存且请求失败时展示错误与重试。进入后由 `ui/vod/` 的发现、详情、播放三级宿主承接；用户选择作品与剧集后直接起播，播放提供者在后台按目标集调度候选，播放页复用 `PlayerManager` 的点播会话入口而不走直播的选源与切台逻辑，返回逐级退出、不回落直播频道墙。三级界面的交互设计与双端验收条件见[点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})与[点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})。

### 1.1 设备形态判定（`util/DeviceUtils`）

`DeviceUtils.isTvDevice` 检查两个系统信号：`UiModeManager` 当前是否为电视模式（`UI_MODE_TYPE_TELEVISION`），或者系统是否声明了 `FEATURE_LEANBACK` 特性——满足任意一条即判定为电视设备。为了在无模拟器的纯 JVM 单测中覆盖所有组合，代码将判定拆成读取系统服务的薄门面与接收布尔、整型原始值的纯函数重载。

### 1.2 原生播放页共享底层与隔离交互（`NativePlayerHostActivity`）

电视端的 `TvPlayerActivity` 与手机端的 `MobileNativePlayerActivity` 都继承自 `ui/player/NativePlayerHostActivity`：

- **宿主只管共性**：屏幕常亮（`FLAG_KEEP_SCREEN_ON`）、沉浸式边到边全屏、`PlayerManager` 的创建与释放、目录兜底加载（`ensureCatalogLoaded`），以及从 Intent / 实例状态中定位初始频道（优先恢复旋转前保存的 `current_channel_id`，其次按 `channel_id` 查表，再其次按非空 `stream_url` 匹配，防止空地址串台；完整键值表见[命令、日志与参数速查]({{< relref "/docs/reference/commands" >}})）。
- **宿主严禁判设备形态**：遥控器按键、选台抽屉焦点或触控亮度手势全部下沉到两个子类各自实现，保证改手机浮层不会把电视遥控器焦点改坏。
- **双端共用播放布局**：宿主通过 `ActivityPlayerBinding` 加载 `activity_player.xml`；布局中的 `mobile_chrome` 与 `view_tap_catcher` 由子类按端显隐。TV 端保持默认 `GONE`，手机端 `MobileNativePlayerActivity` 在触控初始化时将 `viewTapCatcher` 与 `mobileChrome.chromeRoot` 置为 `VISIBLE`，避免 TV 遥控器焦点落入触控外框。
- **共用加载与交互穿透**：宿主接入[播放器通用加载层]({{< relref "/docs/develop/ui/player-loading-overlay" >}})的 `WhaleLoadingView` 通用视图，防抖内置于视图；加载层不拦截触摸，TV 端点击与方向键完全穿透，手机直播与 WebView 加载期保留单击 `onOverlayTap` 唤出控制栏、纵向亮度 / 音量手势继续由现有手势控制器处理，其他触摸仍交给播放层或 WebView，卡顿时仍可直接切台、唤出控制栏或退出。

## 2. 电视端（Android TV）的三个关键机制

### 2.1 浏览页焦点记忆与 Presenter 生命周期（`MainBrowseFragment`）

在基于 [Leanback]({{< relref "/docs/appendix/glossary#term-leanback" >}}) 的电视首页中，最破坏体验的问题是“刷新完目录或从播放页退回来，高亮框突然跳回第一行第一张卡片”。

- **从播放页返回**：点击卡片打开播放页时绝不重建列表 Adapter，直接利用 Fragment 视图状态让焦点原位保留。
- **后台目录刷新后恢复焦点（`FocusRestorePolicy`）**：刷新前先记下当前所在行的**分类标识**与行内**频道 ID**；新目录合并回来后优先按标识找回对应行与卡片（即使上面新增或删减了分类行也不会错位），找不到标识时才退回有界行号或首行。
- **升级弹窗关闭后的焦点归还**：`MainBrowseFragment.restoreFocusAfterUpdateDialog` 先经 `FocusRestorePolicy.shouldRestoreFocusAfterDialogDismiss(hostAlive, drawerOpen, errorPanelVisible)` 守卫，仅在宿主存活、抽屉未打开且错误卡不可见时，于 `view.post` 中把焦点归还主浏览列表；`TvUpdateDialog` 的 `onDismiss` 回调触发该归还。
- **卡片解绑防泄漏（`ChannelCardPresenter`）**：每个 `ListRow` 持有独立的 Presenter 实例；`onCreateViewHolder` 只从 `parent.context` 取上下文、不缓存 Activity 引用；`onUnbindViewHolder` 清空图片引用，防止已滑出屏幕的视图长期滞留内存。

### 2.2 按键拦截必须写在 `dispatchKeyEvent` 而非 `onKeyDown` 的原因

这是开发 Media3 电视播放页最典型的易错点：

> [!IMPORTANT] Media3 `PlayerView` 会抢先吞掉方向键
> Android 的按键事件先经过 `Activity.dispatchKeyEvent` 向下分发给视图树，视图树无人消费时才会回到 `Activity.onKeyDown`。而 Media3 的 `PlayerView` 在自己的 `dispatchKeyEvent` 里一旦收到方向键或确认键、且底部控制条尚未完全显示，就会内部调用 `maybeShowController()` 并直接返回 `true` **吞掉按键**——如果把上下键切台写在 `onKeyDown` 里，真机上按上下键永远切不了台，只会弹出控制条。

因此，`TvPlayerActivity`（以及手机端外接键盘或遥控器时的 `MobileNativePlayerActivity`）都在 `dispatchKeyEvent` 入口第一时间调用纯策略类 `util/PlayerKeyPolicy.resolveDispatchKeyDown` 决定按键归属：

- **不查询 `isControllerFullyVisible`**：控制条在收起动画期间该方法仍返回 `true`，且 Media3 切换流之后可能异步自动弹起控制条吞掉后续按键。工程显式设置 `controllerAutoShow = false`，改由 Activity 自行维护布尔标记 `isControllerOpenedByUser`——只有**用户主动按确认键呼出过控制条**（或展开了侧边选台栏、完整节目单面板）时，方向键才交还给界面移动焦点；否则上下键一律执行切台。

一次方向键从系统分发到最终归属的判定链如下：

```mermaid
flowchart TD
    Key["遥控器方向 / 确认键（ACTION_DOWN）"] --> Dispatch["Activity.dispatchKeyEvent<br/>（TV / 外接键盘手机播放页）"]

    subgraph LiveTV["LiveTV 入口拦截（Activity.dispatchKeyEvent 优先调用）"]
        Policy["PlayerKeyPolicy.resolveDispatchKeyDown<br/>读取锁屏/错误卡/抽屉/控制条/EPG 覆层状态"]
        Guard{"锁屏或错误卡可见？"}
        Drawer{"抽屉打开？"}
        CloseDrawer["非触控端按右键：关闭抽屉"]
        Ctrl{"控制条由用户打开？"}
        EPG{"非触控端 EPG 展开态？"}
        EpiActions["上下键切台；左右键移动 EPG 焦点；<br/>确认键收起节目流面板"]
        Play["纯播放态动作键：上下键切台；左键/菜单开抽屉；<br/>右键展开 EPG；确认键开控制条或错误侧重试"]
        Pass["PASS_THROUGH：不消费，交还框架"]
        ConsumedByActivity["Activity 消费并返回 true，事件结束"]
        Policy --> Guard
        Guard -->|是| Pass
        Guard -->|否| Drawer
        Drawer -->|是，非触控端右键| CloseDrawer --> ConsumedByActivity
        Drawer -->|是，其他键| Pass
        Drawer -->|否| Ctrl
        Ctrl -->|是| Pass
        Ctrl -->|否| EPG
        EPG -->|是| EpiActions --> ConsumedByActivity
        EPG -->|否| Play --> ConsumedByActivity
    end

    Dispatch --> Policy
    Pass --> ViewTree

    subgraph Default["未拦截时的默认分发路径"]
        PV{"PlayerView.dispatchKeyEvent<br/>控制条尚未完全显示且收到方向 / 确认键？"}
        Swallow["maybeShowController 并 return true<br/>按键被吞，只弹控制条"]
        ViewTree["视图树继续分发"]
        TreeConsumed{"视图树有人消费？"}
        Handled["交由该视图处理"]
        OnDown["回到 Activity.onKeyDown"]
        PV -->|是| Swallow
        PV -->|否| ViewTree
        ViewTree --> TreeConsumed
        TreeConsumed -->|是| Handled
        TreeConsumed -->|否| OnDown
    end
```

### 2.3 遥控器连按 300 ms 防抖与跳过不可播台（`TvZapDebouncePolicy`）

每次真正切台都要重新请求签名、建立网络连接并初始化解码器。如果用户连按五下 <kbd>下</kbd> 键想跨五个台，每按一下都立刻拉流会导致一串请求堆积卡顿。

`TvZapDebouncePolicy` 把“画面提示”和“真正拉流”拆成两步：

1. 每次按下方向键，本地立刻在频道环上向前推演一格（`isPlayable` 回调过滤掉当前不可播的频道），并立即刷新左下角切台 OSD（`tv_zap_osd`，含台名、位次/分类与节目位）的台名与位次预告；
2. 同时重置 **300 ms**（`DEBOUNCE_MS`）计时器；只有用户停手满 300 ms 后，才真正调用 `switchToChannel` 发起一次拉流，同时清空旧频道残留的重试队列。

## 3. 手机与平板端的触控、旋转与画中画

### 3.1 触控外框控制器（`MobilePlayerChromeController`）

手机原生播放页与网页兜底页将顶栏、融合底栏（播控按钮 + 节目进度时间轴）、选台抽屉、右侧节目单抽屉、亮度 / 音量滑动提示（HUD）与防误触锁屏按钮统一交由 `MobilePlayerChromeController` 和纯策略 `MobilePlayerChromePolicy` 托管：

- 轻触画面显隐控制面板，面板展开后无操作满 **3.5 秒**（`CHROME_AUTO_HIDE_MS`）自动隐藏；锁屏图标满 **2 秒**隐藏，亮度 / 音量数值浮层满 **0.8 秒**隐藏。
- **错误态不自动隐藏浮层**：一旦播放进入报错状态，自动隐藏计时器立即暂停，确保“重试”按钮和切台入口一直留在屏幕上供用户点击；一旦恢复播放或切台离开错误态，立即收起错误卡片。
- **换台抽屉悬浮隔离**：换台抽屉用 `FloatingDrawerSurfaceDrawable` 绘制圆角暗玻璃底板，按系统栏、挖孔与手势区计算三边外边距，内部 padding 保持对称；宽度按视口与安全区幂等钳制，滑入位移覆盖自身宽度与尾部外边距。节目单抽屉保持贴边不透明与独立内部安全区 padding，不套用换台抽屉的外边距。
- **固定双 Tab 分类**：换台抽屉固定“央视 / 芒果”两段等宽槽位（`ChannelDrawerModel.buildFixedTwoSegments`），打开时按当前播放频道自动落点（`resolveDefaultTwoTabCategoryId`），内存预缓存两组行（`buildTwoTabRowsCache`）；单层胶囊滑块 180ms 位移加文字色插值，列表 135ms 轻量 `Crossfade`，支持点击与左右滑动切换并记忆各自滚动位置，空分组保留可点击空态不回退“全部”。抽屉展开时先定位且聚焦当前频道；展开即隐藏节目单抽屉、更多面板与控制条，保证同一时刻只有一个浮层接收按键和触控。
- **频道行信息降级**：频道行左侧 `3dp` 色标复用 `ChannelCardPalette` 主色，台号与中文副名经 `ChannelTitlePolicy.splitStationAndSubtitle` 拆分；第 2 行节目名经 `CctvEpgRepository.resolveNow` 从内存快照同步读取，仅正在播放且标题非空时显示，其他情况隐藏该行，标题过长时单行截断；右侧只显示直播圆点。
- **点击即派发与同台收起**：非触控端按确认键或触控端点击其他频道后立即收起抽屉并派发 `SelectChannel`，不等待播放首帧；跨引擎切台先关抽屉再做页面切换。非错误态点击当前频道直接收起抽屉且不重复派发切台；错误态或点击其他频道继续派发 `SelectChannel`。
- **返回键层级与焦点归还**：返回键依次判定锁屏、更多面板、选台抽屉、节目单抽屉，最后才交还上层导航。关闭选台抽屉后焦点归还频道入口，关闭节目单抽屉后焦点归还“节目单 ›”入口，关闭更多面板后焦点归还打开它的按钮，不落到播放器根节点。选台抽屉打开且焦点位于列表时，异步目录刷新按“原聚焦 channelId → 当前播放频道 → 最近有效频道行”确定性恢复焦点（跳过不可聚焦分组头）；抽屉未打开或焦点不在列表内不抢焦点。

### 3.2 按端屏幕方向与旋转处理（`PlayerOrientationPolicy` / `PlayerTransitionHelper` / `PlayerTransitionAndPipPolicy`）

三个播放页在 `AndroidManifest.xml` 中均声明自行处理 `orientation|screenSize|screenLayout|smallestScreenSize` 配置变更，旋转屏幕时只重算安全区与挖孔屏内边距（`WindowInsets`），**不重建 Activity、不销毁 ExoPlayer 或 WebView**：

- **方向默认值来源**：`PlayerOrientationPolicy.resolveRequestedOrientation` 定义按端默认方向——TV 恒为 `SCREEN_ORIENTATION_LANDSCAPE`，触控设备默认 `SCREEN_ORIENTATION_SENSOR_LANDSCAPE`；`PlayerOrientationPolicy.resolveChannelIdToRestore` 负责重建时优先恢复已保存频道 ID，再由宿主在 Intent 中兜底匹配。
- **电视端**：`TvPlayerActivity` 直接调用 `PlayerTransitionAndPipPolicy.resolveInitialOrientation(isTvDevice = true, preferredOrientation = null)` 恒定锁定横屏（`SCREEN_ORIENTATION_LANDSCAPE`）。
- **手机与平板端**：`MobileNativePlayerActivity` 与 `CctvWebPlayerActivity` 经 `PlayerTransitionHelper.applyInitialOrientation` 起播；该薄层读取 Intent 中的 `EXTRA_ENTRY_ORIENTATION` / `EXTRA_PREFERRED_ORIENTATION` 并委托 `PlayerTransitionAndPipPolicy.resolveInitialOrientation`，无方向信息时回退 `PlayerOrientationPolicy.resolveRequestedOrientation(isTvDevice = false)`（`SENSOR_LANDSCAPE`）。用户可点击底栏按钮手动切为竖屏；跨引擎切台时透传精确进场方向与稳定后的策略方向，既不翻转也不丢失后续旋转能力。

跨引擎切台的方向恢复分**进场**与**稳定后**两步，避免反向横屏切页时先翻转 180° 再转回：

1. **精确进场方向**：发起切台的播放页先读当前显示旋转角（API 30+ 用 `display?.rotation`，低版本回退 `windowManager.defaultDisplay?.rotation`），`PlayerTransitionAndPipPolicy.orientationForEntry` 把 `ROTATION_0/90/180/270` 分别映射为 `PORTRAIT/LANDSCAPE/REVERSE_PORTRAIT/REVERSE_LANDSCAPE`，经 `PlayerTransitionAndPipPolicy.EXTRA_ENTRY_ORIENTATION` 透传；目标页在 `setContentView` 之前以及 `onNewIntent`/`onIncomingIntent` 收到该 extra 时优先应用精确方向。缺少 extra 时用 `PlayerOrientationPolicy.resolveRequestedOrientation(isTvDevice)` 兜底，保证普通同页换台也有确定方向。
2. **稳定后恢复连续旋转**：目标页窗口挂载稳定后（`decorView.post`）把方向切回 `EXTRA_PREFERRED_ORIENTATION` 透传的策略方向（如 `SENSOR_LANDSCAPE` 或用户在原页锁定的方向），此后翻转手机仍可自由旋转。

旋转角到精确方向的纯映射与兜底判定留在 `PlayerTransitionAndPipPolicy`（可纯 JVM 单测；`ORIENTATION_REVERSE_LANDSCAPE` / `ORIENTATION_REVERSE_PORTRAIT` 常量对齐 `ActivityInfo`），`PlayerTransitionHelper` 只保留读取 Intent / 窗口旋转角、投递稳定后恢复任务与调用 `requestedOrientation` 的薄层；`PlayerOrientationPolicy` 负责默认方向与频道恢复兜底。

### 3.3 画中画（PiP）六项准入门禁与比例钳制（`PlayerTransitionAndPipPolicy`）

调用系统进入画中画 API 之前，必须先通过 `PlayerTransitionAndPipPolicy.canEnterPip` 的六项检查：**非电视设备、系统具备 PiP 硬件特性、当前未处于跨引擎切换途中、非播放错误态、播放器已就绪出画、Activity 未处于退出销毁过程**。

同时 Android 系统要求小窗宽高比严格落在 `1:2.39` 至 `2.39:1` 之间（越界会直接抛异常崩溃），`resolvePipAspectRatio` 会将异常或未知视频尺寸兜底为 `16:9`，并将极端宽高比安全钳制在 `[101/240, 238/100]` 闭区间内。

## 4. 改代码前须知与必跑测试

修改设备判定、按键路由、焦点恢复、旋转或画中画逻辑后，先执行策略层单测：

```bash
./gradlew testDebugUnitTest \
  --tests "*DeviceUtilsTest" \
  --tests "*TvChannelRoutePolicyTest" \
  --tests "*PlayerKeyPolicyTest" \
  --tests "*TvZapDebouncePolicyTest" \
  --tests "*FocusRestorePolicyTest" \
  --tests "*PlayerOrientationPolicyTest" \
  --tests "*PlayerTransitionAndPipPolicyTest" \
  --tests "*MobilePlayerChromePolicyTest" \
  --tests "*MobileHomeLayoutGuardTest" \
  --tests "*VodNavigationHolderTest" \
  --tests "*VodInteractionTest" \
  --console=plain --no-daemon
```

`PlayerTransitionHelper` 是 Android 薄层，不承载纯策略，也没有独立 JVM 测试类；它委托的 `PlayerOrientationPolicy` 与 `PlayerTransitionAndPipPolicy` 分别由上述两个测试类覆盖。

> [!WARNING] 界面与按键改动必须双端真机回归
> `dispatchKeyEvent` 与 Media3 控件的按键争夺、Leanback 焦点记忆以及挖孔屏安全区避让在纯 JVM 单测中不可见。凡改动本页涉及的 Activity 或布局文件，交付说明中必须标注并在真机（或对应形态模拟器）上实测遥控器按键与触控旋转。

整套工程如何用离线单测与真机清单守住质量底线，见[测试体系与真机回归]({{< relref "/docs/develop/testing" >}})。

主题语义、共享材质、安全区与跨端焦点分级见[视觉基线、焦点体系与浮层共用边界]({{< relref "/docs/develop/ui/design-system" >}})。

## 5. L1 沉浸式导航与全局播放器升级（方案 A）

### 5.1 移动端首页与影视 L1 导航

- **手势归属**：首页外层的“直播 / 影视”模式切换容器使用 `ViewPager2`（`home_pager`）并禁用横向滑动手势（`isUserInputEnabled = false`），仅通过点击顶栏切换胶囊切页，避免在海报墙左滑误切回直播；影视内部分类同样使用 `ViewPager2`（`vodCategoryPager`）接管横向滑动，支持左右滑动切换“电影 / 电视剧 / 动漫”并保持各分类独立滚动位置。
- **横屏单行顶栏**：横屏下顶栏为单行紧凑布局，与竖屏底栏共用一级视觉层级。左侧为 `48dp` 高、全圆角深灰描边的「直播 | 影视」双段胶囊：选中段用浅灰内嵌圆角滑块与纯白字，未选中段用低对比浅灰字与透明底，点击任一段立即切到对应 Tab，滑块以 200 ms 插值平移；未配置元数据时隐藏影视段与滑块，仅保留不可点击的直播胶囊。胶囊与分类栏之间以 `1dp` 宽、`16dp` 高的低透明度白竖线分隔。中间为当前模式的二级分类胶囊：影视态展示 3 分类（`hsv_home_vod_subtabs`），直播态展示直播分类（`hsv_home_live_subtabs`），保持白底黑字高对比且可横向滚动，横屏下不再保留底部分类行；右侧动作区按当前激活页呈现，直播态为刷新与设置两枚圆形按钮，影视态为搜索、刷新与设置三枚圆形按钮。顶栏不设指向搜索按钮的显式焦点跳转，直播态隐藏搜索后右起首个可聚焦动作为刷新。
- **滚动收起**：内容列表向下滚动超过阈值时，顶栏通过 `HomeHeaderScrollPolicy` 平滑上移隐藏以释放展示空间；轻向上滑立即恢复。空态、加载中、加载异常、内容不足一屏无法滚动或切换分类时强制展开并锁定顶栏常驻，确保用户随时可切回直播或操作当前页可用的刷新、设置与影视搜索。

### 5.2 全局播放器外壳与共享手势层

- **能力位边界**：`MobilePlayerChromeController` 保持零 `domain/vod/` 依赖，按 `ChromeMode.LIVE` / `ChromeMode.VOD` 与 `PlayerChromeCapabilities` 的 `supportsSeek`、`supportsSpeed`、`showVodSkipLine` 决定控件与手势显隐。直播模式保持既有切台、节目单与网页控件行为。
- **顶栏与更多面板**：顶栏由返回、主标题、通用只读次级信息槽（`setSecondaryInfoLabel`）与右上角“更多”组成。直播次级信息保持既有状态展示；点播显示当前实际播放来源的可读名称与 Media3 实际画质，不显示裸 `siteKey`、`providerId`、`sourceId`、播放 URL 或鉴权参数。更多面板统一收纳低频操作，点播收纳“换一条”与画面比例。
- **底栏**：保留播放 / 暂停、旋转、按 `supportsSeek` 显示的进度条、点播多集时的底栏“选集”胶囊（单集电影自动隐藏）与直播切台 / EPG 入口。
- **横向滑屏寻址算法（仅 `supportsSeek == true` 生效）**：采用基于起滑点位移与低通平滑水平速度的连续公式 `Δt = (Δx / W) × min(120, D) × G(v)`（以起滑点累计位移 `Δx` 为基准计算目标时间，严禁按 `MotionEvent` 增量反复累加倍率；`G(v)` 经 smoothstep 连续映射至 `[1.0, 3.0]` 无阶跃突跳）；目标时间严格钳制在 `[0, D]`；`MOVE` 阶段仅更新预览，松手 `UP` 仅当 `|targetMs - startMs| >= 1000 ms` 时执行一次 `seekTo`，`CANCEL` 或时长未知（`D <= 0`）不提交；超大跨度跳转由底栏进度条直接拖拽承担。
- **独立手势反馈层**：`view_mobile_player_chrome.xml` 通过 `chrome_root` 下的独立非拦截 `FrameLayout`（`chrome_gesture_feedback_layer`，显式 `clickable="false"`、`focusable="false"`）承载 `chrome_hud` 与 `chrome_speed_capsule`，与控栏显隐容器完全解耦，由 `MobilePlayerChromeController` 统一管理生命周期。`chrome_hud` 固定在顶部居中槽位（`top|center_horizontal`，顶部偏移为 `safeTop + 16dp`，不随顶栏显隐上下移动），显示时隐藏倍速胶囊；倍速胶囊或错误卡显示时立即清理 HUD。亮度 / 音量浮层松手后 `600 ms` 触发淡出，淡出时长 `180 ms`；淡出中途再次触发时取消淡出，从当前透明度与位移用 `80 ms` 恢复到可读态，不重播完整入场；长按倍速胶囊抬手 / 取消 / 失焦立即消失。
- **双引擎手势入口**：原生 Media3（`VodPlayerActivity` / `MobileNativePlayerActivity`）由共享 `PlayerTouchGestureController` 承接；Web 播放器（`CctvWebPlayerActivity`）通过 `CctvTouchContainer` 保持与网页原控态的触摸分流边界，控栏隐藏态下复用同一 `MobilePlayerChromeController` 反馈层展示亮度 / 音量 HUD，不引入寻址与倍速手势。
- **四边系统手势防误触死区**：三端将合并 `systemBars`、`displayCutout` 与 `systemGestures` 后的安全区 insets 传入 `PlayerTouchGestureMath.isInEdgeExclusionZone` 执行四边起手校验——左 / 右取 `maxOf(24 dp, safeLeft / safeRight)`，顶部取 `maxOf(28 dp, safeTop + 12 dp)`，底部取 `maxOf(24 dp, safeBottom)`。落在四边死区内的 `ACTION_DOWN` 不触发亮度、音量或横向寻址拖拽，但保持单击显隐控栏与锁屏提示可用。
- **音量浮点平滑与亮度双轨统一**：
  - **音量**：三端在手势拖动期间维护 `[0f, 1f]` 连续浮点进度，HUD 进度条与百分比直接由浮点进度四舍五入映射至 `0%..100%`，仅在映射到系统整数档位变化时调用 `AudioManager.setStreamVolume`，保持画面反馈平滑连续。
  - **亮度**：三端复用统一的 `Settings.System.SCREEN_BRIGHTNESS`（支持 `255` / `4095` / `8191` 档位归一化）读取工具，在窗口 `screenBrightness < 0f` 时以系统当前亮度作为调节起点；窗口亮度下限统一为 `MIN_BRIGHTNESS = 0.01f`（OLED 夜间保底不黑屏），并将 `[0.01f, 1.0f]` 线性映射至 HUD `0%..100%`，使最低亮度可触达 `0%` 边界。
- **锁屏态误触反馈**：锁屏态拦截全部播放手势；单击屏幕唤出 `chrome_lock`（满 `2 秒` 自动隐藏）时叠加轻微水平晃动（`translationX` 振幅 `±3 dp`、时长 `180 ms`，遵守系统动画开关，结束归零且不干扰 `translationY`）；锁屏态滑动越过拖拽阈值被拦截时同样唤出 `chrome_lock` 并播放轻晃（单次手势至多触发一次），不额外弹出文字 HUD（锁屏切换与返回键的 `showHudText` 保持不变）。
- **冲突裁决与生命周期清理**：单次手势识别锁定后中途不得切换类型；长按 `2.0x` 倍速识别后锁定，后续 `MOVE` 不得误判为寻址；双击播停与单击控栏互斥；发生 `UP`、`CANCEL`、窗口失焦（`onWindowFocusChanged(false)`）、`onPause` 或销毁时立即清理临时手势并恢复长按前的原倍速。
- **标准触觉反馈**：统一使用 `View.performHapticFeedback()`（严禁调用 `Vibrator`），在以下场景触发：长按进入 `2.0x` 倍速（`LONG_PRESS`）、锁屏状态切换与双击播停切换（`CONTEXT_CLICK`）、直播上一台 / 下一台切台按钮（`CONTEXT_CLICK`）、亮度 / 音量首次触达 `0%` 或 `100%` 边界（`CLOCK_TICK`，同一手势停留在边界期间不重复触发），以及锁屏态误触拦截唤出锁屏图标时（API 30+ `REJECT`，低版本静默）。

全屏横滑与多段缓存底轨协同边界、电视端 VOD 方向键输入分界见第 5.3 节。

### 5.3 全屏横滑与多段缓存底轨协同及 TV 端 VOD 输入分界

- **全屏横滑手势归属不变**：全屏横向滑屏快进继续由 `PlayerTouchGestureController` 托管，沿用 `PlayerTouchGestureMath.isInEdgeExclusionZone` 的四边 `WindowInsets` 排除区、锁屏态拦截与单次手势类型锁定。`VodCachedSeekBar` 不重复接管全屏触摸，只处理自身 `44 dp` 热区内的拖拽与磁吸取消。
- **极简底轨浮现**：`supportsSeek == true` 且只读投影非空时，全屏横滑仅淡入极简底轨与顶部预览浮窗，不展开整组控制栏；松手 `400 ms` 后自动收起。落在四边排除区内的 `ACTION_DOWN` 与锁屏态手势不触发底轨浮现，锁屏提示仍按既有规则显示。
- **TV 端 VOD 与直播输入分界**：`VodPlayerActivity` 的纯 Kotlin `VodDpadSeekPolicy` 只接管 VOD 纯播放态的左右键步进与长按预览提交，与直播 `PlayerKeyPolicy` 的切台、控制条、选台抽屉和 EPG 裁决解耦；两者在 `dispatchKeyEvent` 入口按当前播放会话属性分流，不共享状态或按键计数。锁屏、错误卡与选集浮层可见时，VOD 策略让位给通用返回层级。
- **防回退协同**：`VodDpadSeekPolicy` 松键提交与 `VodCachedSeekBar` 松手提交共用 `MobilePlayerVodSeekState` 乐观保持窗口，避免播放器上报旧进度覆盖目标位置。

## 6. 规划中（未实现）

> [!IMPORTANT] 规划中
> 以下手机首页默认页返回策略已落地；默认首页的偏好键、设置入口与冷启动挂载规则见[点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})第 7.4 节。

### 6.1 手机首页默认页与返回键

- **策略边界**：首页返回键统一由纯 Kotlin 策略 `MobileHomePagePolicy.resolveBackAction(currentPage, effectiveDefaultPage)` 裁决，返回 `HomeBackAction.SWITCH_TO_LIVE` / `SWITCH_TO_VOD` / `EXIT`；有效默认页仅当 `PlayerUiPreferences` 的默认首页偏好为 `VOD` 且 `vodEnabled` 为 true 时为 `VOD`，其余为 `LIVE`。
- **对称切换**：在非有效默认首页 Tab 按返回时，`OnBackPressedCallback` 接管并复用 `switchHomePage()` 路径切回有效默认首页（默认直播或默认影视）；在有效默认首页 Tab 按返回时禁用该回调，交由系统默认返回退出应用。
- **既有返回栈优先**：内联搜索态、设置/诊断弹窗、播放页及其选集/控制栏等既有返回层级继续先于首页兜底回调处理；首页策略只处理一级首页 Tab 的兜底切换。
- **恢复与范围**：横竖屏旋转与进程恢复时保持 `savedInstanceState` 中的当前 Tab，不因默认首页偏好变化被强制重定位；仅修改手机端 `MobileMainActivity`，不改动 TV / Leanback 的返回与焦点逻辑。
