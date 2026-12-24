---
title: 播放页悬浮圆角暗玻璃换台侧边栏设计规范（方案 A）
linkTitle: 播放页换台侧边栏规范
description: 手机端播放页右侧换台侧边栏（方案 A：悬浮圆角暗玻璃单栏）的现网审计基线、评审决议、尺寸与绘制规范、跨端隔离契约、交互状态机与自动化验收标准
weight: 26
params:
  doc_status: archived
---

> [!NOTE] 已归档
> 本文为手机换台侧边栏方案 A 的设计与验收记录，仅作历史参考；现行交互以 `develop/ui/` 文档为准。

> [!NOTE] 状态：已落地并通过真机回归
> 本文记录手机端播放页右侧换台侧边栏（方案 A）的设计依据与真机验收结论，实现已按本文落地。现行实现说明见[界面视觉与组件基线]({{< relref "/docs/develop/ui/design-system" >}})与[双端分流与交互路由]({{< relref "/docs/develop/ui/routing-and-input" >}})。

## 1. 背景、问题基线与范围边界

### 1.1 现网实现基线与作用域

手机端播放页右侧换台抽屉由共享外框控制器 `MobilePlayerChromeController` 与布局 `view_mobile_player_chrome.xml` 统一托管，同时服务于原生 Media3 播放页 `MobileNativePlayerActivity` 与 CCTV 网页兜底播放页 `CctvWebPlayerActivity`。电视端播放页 `TvPlayerActivity` 使用 `activity_player.xml` 中的独立抽屉节点 `channel_drawer`，经基类 `NativePlayerHostActivity` 实例化 `ChannelDrawerAdapter(mobileStyle = false)`，与手机端视觉资源解耦。

同布局中的今日节目单抽屉 `chrome_epg_drawer_panel` 保持既有的贴边不透明深炭底板 `bg_cb_drawer_panel` 与内部安全区留白，确保视频画面字幕不干扰节目单阅读，不在本次悬浮暗玻璃改造范围内。

以下为只读审计冻结的本地工作区文件与符号定位快照（供编码对照，正文中按文档规范只引用类与资源名）：

```text
# 宿主与控制器
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:106-118   filterAdapter / drawerAdapter 与抽屉状态字段
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:140-143   drawerBaseLeft/Top/Right/Bottom（现网被换台抽屉与 EPG 抽屉共用）
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:261-286   setupDrawerLists() 列表装配与滚动监听
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:357-360   chromeDrawerScrim 点击收起监听
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:363-397   applyCutoutInsets()（现网同时改写 chromeDrawerContent 与 chromeEpgDrawerContent 内部 padding）
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:1158-1176 handleBackPressed() 返回键仲裁（CLOSE_DRAWER 优先于退出）
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:1236-1262 showError() / hideError()（双引擎统一维护 stateMachine.state.isErrorVisible）
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:1266-1339 openDrawer() / closeDrawer() 滑入滑出与控制条互斥
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:1503-1568 scrollDrawerToCurrentChannel() / renderDrawerData() / drawerSlideOffsetPx()
app/src/main/java/com/livetv/android/ui/mobile/MobileNativePlayerActivity.kt:345-361     onChannelPickedFromDrawer()（现网未跳过当前播放频道）
app/src/main/java/com/livetv/android/ui/mobile/MobileNativePlayerActivity.kt:437-509     原生 Media3 通过 mobileChrome.showError() / hideError() 维护错误态
app/src/main/java/com/livetv/android/webplayer/CctvWebPlayerActivity.kt:346-355,434-457  Web 播放页接入 MobilePlayerChromeController；同台已走 NoOp -> closeDrawer()
app/src/main/java/com/livetv/android/webplayer/CctvWebPlayerActivity.kt:684,771,861      CCTV WebView 通过 chrome.showError() / hideError() 维护错误态

# 跨端共享模型、策略与适配器
app/src/main/java/com/livetv/android/ui/tv/TvPlayerActivity.kt:26-27,65,940,978,982      TV 端直接引用 ChannelDrawerModel.buildRows / currentRowIndex 与 ChannelDrawerRow
app/src/main/java/com/livetv/android/ui/player/NativePlayerHostActivity.kt:34,115,595    TV 端宿主以 trailing lambda 调 ChannelDrawerAdapter { ... }（默认 mobileStyle = false）
app/src/main/java/com/livetv/android/ui/shared/ChannelDrawerAdapter.kt:21-25,42-120      双端频道行适配器（onChannelClick 位于末位支持 trailing lambda）
app/src/main/java/com/livetv/android/ui/shared/ChannelCategoryPolicy.kt:22-73            merge() 按 央视 / 卫视·芒果 / 其他（非空时出现）归并
app/src/main/java/com/livetv/android/ui/shared/ChannelDrawerModel.kt:39-133              buildFilterChips() 仅手机端调用；buildRows() 双端共用
app/src/test/java/com/livetv/android/ui/shared/ChannelDrawerModelTest.kt:31,32,34,49,145 依赖 ChannelDrawerRow.ChannelItem data class equals() 的 5 处断言
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromePolicy.kt:57,107,213    MobilePlayerChromePolicy（时序常量）、MobilePlayerChromeHudPolicy（几何计算）、isErrorVisible

# 布局与视觉资源
app/src/main/res/layout/view_mobile_player_chrome.xml:357-447                            chrome_drawer_scrim / chrome_drawer_panel（固定 280dp 贴边）/ chrome_drawer_filters / chrome_drawer_list
app/src/main/res/layout/view_mobile_player_chrome.xml:460-480                            chrome_epg_drawer_panel（保持贴边不透明，不得受本次外边距改造影响）
app/src/main/res/layout/item_player_drawer_filter_chip.xml:1-24                          顶部分类 Tab 项（改由固定三段容器承接）
app/src/main/res/layout/item_mobile_player_drawer_channel.xml:1-78                       手机端频道行项
app/src/main/res/layout/item_mobile_player_drawer_header.xml:1-12                        手机端分组头项
app/src/main/res/drawable/bg_cb_drawer_glass_panel.xml:1-9                               抽屉底板背景（当前仍贴边矩形、无外圆角与顶微高光）
app/src/main/res/drawable/bg_cb_drawer_item.xml:1-14                                     列表项四态选择器（playing_focused / focused 优先于 playing）
app/src/main/res/drawable/bg_cb_drawer_playing_dot.xml:1-5                               直播红微圆点
app/src/main/res/values/colors.xml:165-210                                               cb_drawer_* 语义色板
app/src/main/res/values/dimens.xml:67-72                                                 cb_drawer_* 尺寸基线

# 已落地的可复用纯函数与缓存
app/src/main/java/com/livetv/android/util/ChannelCardPalette.kt:25-29,193-198            paletteFor(channelId, displayName, category) -> ChannelCardPalette
app/src/main/java/com/livetv/android/util/ChannelTitlePolicy.kt:34-44,75-83              normalizeHyphen() 与已落地的 splitStationAndSubtitle()
app/src/test/java/com/livetv/android/util/ChannelTitlePolicyTest.kt:105-119              已覆盖 CCTV-4中文国际 / CCTV - 2 财经 / CCTV-5+体育赛事 等拆分用例
app/src/main/java/com/livetv/android/data/cctv/CctvEpgRepository.kt:41                   resolveNow(epgId, now) 零网络请求内存读取
app/src/debug/java/com/livetv/android/perfbridge/PerfDebugHud.kt:87                      Gravity.TOP or Gravity.START（左上角，与右侧抽屉无空间冲突）
```

### 1.2 四项基线问题

| 编号 | 现网现象 | 影响 |
|---|---|---|
| 问题 1 | 顶部分类项以独立按钮平铺且随「其他」或空分类动态增减，缺乏统一深炭凹槽收束 | 视觉边界发散，分段槽位置与宽度不固定 |
| 问题 2 | 抽屉容器 `chrome_drawer_panel` 固定 `280 dp` 贴死屏幕顶、右、底三边，无外圆角与外沿微高光 | 横屏下与全屏直播画面割裂，横向挖孔与底部手势条只能靠内部 padding 消化，整体缺少悬浮呼吸感 |
| 问题 3 | 列表行仅展示台号与副名，未接入内存 EPG 当前节目，且缺少左侧频道身份色标条 | 横屏快速扫台时难以分辨频道大类与正在播出的节目，信息密度与辨识度不足 |
| 问题 4 | 当前播放项在红点外仍并排保留“播放中”文字标签，挤占右侧水平空间 | 信息冗余，窄宽抽屉下长频道副名更易提前省略 |

### 1.3 范围边界与 Zero-Diff 禁止触碰路径

本规范覆盖手机端播放页右侧换台侧边栏（布局、绘制资源、悬浮宽度与安全区外边距策略、固定三段控制器、频道行排版与内存 EPG 条件渲染、配套纯 JVM 守卫单测），严禁修改以下受保护路径：

- `app/src/main/java/com/livetv/android/media/`（Media3 播控与超分管线）
- `app/src/main/java/com/livetv/android/webplayer/`（含 `CctvWebPlayerActivity.kt`，零改动约束：新能力通过 `MobilePlayerChromeController` 默认参数与控制器内部状态兼容）
- `app/src/debug/`（Debug 性能浮窗与故障注入桥）
- `TvPlayerActivity.kt`、`NativePlayerHostActivity.kt`、`activity_player.xml` 中 TV 专属抽屉节点、`item_player_drawer_channel.xml`、`item_player_drawer_header.xml` 与 TV 播控按键路由
- 频道目录抓取、EPG 网络刷新策略与本地缓存结构

## 2. 方案 A 形态与尺寸规范（悬浮圆角暗玻璃单栏）

### 2.1 悬浮容器与沉浸式安全区外边距隔离

换台侧边栏改为脱离屏幕顶、右、底三边的**悬浮圆角暗玻璃卡片**，替代原有的三边贴死矩形面板：

- **沉浸式安全区采集与幂等外边距计算（与 EPG 抽屉严格分离）**：
  - 系统栏安全区使用 `windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())` 读取稳定值，避免全屏沉浸式下系统栏临时呼出或自动隐藏时导致悬浮面板跳动；叠加 `windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())` 避让横向挖孔；对 `windowInsets.getInsets(WindowInsetsCompat.Type.systemGestures())` 单独评估底部手势避让（不与状态栏或挖孔混为一谈，仅在底部取 `maxOf(stableSystemBars.bottom, cutout.bottom, systemGestures.bottom)` 作为底缘安全值）。
  - `MobilePlayerChromeController` 将原有共用的 `drawerBase*` 基线拆分为换台抽屉与节目单抽屉两套独立基线：
    - `epgDrawerBaseLeft / Top / Right / Bottom` 仅从 `binding.chromeEpgDrawerContent` 捕获，`applyCutoutInsets` 中 `chrome_epg_drawer_panel` 及其内容容器的贴边形态、不透明背景 `bg_cb_drawer_panel` 与内部 padding 逻辑**保持完全不变**；
    - `chrome_drawer_panel` 改为通过 `MarginLayoutParams` 承担呼吸边距与安全区避让，基础外边距取 `14 dp`（落在 `12 dp` 至 `16 dp` 区间，语义 Token `@dimen/cb_drawer_float_margin`），**每次 `applyCutoutInsets()` 均从固定基准资源 `floatMarginPx` 幂等重算，严禁基于上一次 `margin` 累加**：
      - `topMargin = floatMarginPx + safeTopPx`
      - `marginEnd = floatMarginPx + safeRightPx`
      - `bottomMargin = floatMarginPx + safeBottomPx`
    - 内部 `chrome_drawer_content` 不再叠加 `safeLeft / safeTop / safeRight / safeBottom`，仅保留紧凑对称的内部留白，避免外边距与内边距双倍叠加。
  - 退场滑出位移拆分为两个独立方法：悬浮换台抽屉 `channelDrawerSlideOffsetPx()` 返回 `panelWidth + marginEnd`（保证卡片连同右外边距与挖孔区完全移出屏幕），EPG 抽屉 `epgDrawerSlideOffsetPx()` 继续仅使用自身宽度。
- **宽度自适应策略**（纯函数落在 `MobilePlayerChromeHudPolicy.resolveFloatingDrawerWidthPx`）：
  - **横屏**（如 20:9 手机 `852 dp × 393 dp`）：取视口宽度的 `32%`（落在 `30%` 至 `34%` 目标带），钳制在 `[264 dp, 328 dp]` 且不超过 `viewportWidth - safeLeft - safeRight - 2 × floatMargin`，保证左侧及中央超过三分之二的直播画面通透可见且不撞击左侧挖孔。
  - **竖屏降级**：取 `min(288 dp, (viewportWidth - safeLeft - safeRight) × 0.78)` 并保持外边距完整，确保左侧留出足够空白遮罩区供单手点按收起。
- **外圆角、暗玻璃填充与顶部微高光边**：
  - 悬浮容器外圆角统一为 `20 dp`（`@dimen/cb_drawer_panel_corner_radius`），根容器背景透明，由复用自定义 `Drawable`（`FloatingDrawerSurfaceDrawable`）一次性绘制：
    1. 圆角深炭半透暗玻璃填充：左缘 `#CC0B0C0F`（80%）至主体 `#DB0B0C0F`（86%）的柔和水平暗玻璃渐变（语义 Token `@color/cb_drawer_float_bg_start` / `@color/cb_drawer_float_bg_end`）；
    2. 顶部垂直衰减微高光外框：使用 `Paint.Style.STROKE`（`1 dp` 线宽）与垂直 `LinearGradient`（顶部 `16%` 白 `#29FFFFFF` → 底部 `4%` 白 `#0AFFFFFF`），按内缩 `0.5 dp`、圆角 `R - 0.5 dp` 调用 `canvas.drawRoundRect` 绘制，`getOpacity()` 返回 `PixelFormat.TRANSLUCENT`，杜绝四角 90 度深灰直角残留。
  - 悬浮容器启用 `ViewOutlineProvider`（`20 dp` 圆角）配合 `clipToOutline = true` 裁切内部滚动列表，防止列表首尾项在滚动经过圆角时冲出面板边界；内部列表留出水平内边距，确保聚焦项圆角描边完整不被裁切。

### 2.2 顶部分段控制器（Segmented Control）

顶部分类条固定承接三项等宽分段：`全部`、`央视`、`卫视·芒果`（不新增「收藏」），收敛进单一深炭凹槽圆角容器；布局采用固定三项等宽 `LinearLayout`（每项 `layout_width="0dp"`、`layout_weight="1"`），不依赖 `RecyclerView` 或多子项 `TouchDelegate`：

- **固定三段数据归属与空态规则**：
  - `全部`：包含全部合并分类频道（包括自定义 M3U / `ChannelCategoryPolicy.ID_OTHER`「其他」分类频道）；「其他」绝不单独成为第 4 个分段；
  - `央视`：仅展示 `ChannelCategoryPolicy.ID_CCTV` 频道；
  - `卫视·芒果`：仅展示 `ChannelCategoryPolicy.ID_SATELLITE` 频道；
  - **缺分类与空目录**：三段物理位置始终固定不变；某分类无频道时该分段置为禁用态（`isEnabled = false`、`isClickable = false`、`isFocusable = false`、文字视觉降权至低不透明浅灰），点击无效且不切换至空列表；完全空目录时仅「全部」保持可用与选中态，「央视」「卫视·芒果」均为禁用态，由列表区统一展示空态提示。
  - **实现落点**：在 `ChannelDrawerModel` 中新增手机端专用的 `buildFixedThreeSegments(categories, selectedCategoryId, allLabel)`（返回 `List<ChannelDrawerSegment>`，含 `categoryId`、`label`、`selected`、`enabled`），配合 `buildFilteredRows()` 消费；保留既有 `buildFilterChips()` 供兼容过渡，不触碰任何 TV 端逻辑。

| 维度 | 规范值 | 约束说明 |
|---|---|---|
| 布局与触控热区 | 固定三项等宽 `LinearLayout`（`layout_weight="1"`）；每个分段外层点击项原生高度 `48 dp`（`@dimen/cb_drawer_item_height`），内部垂直居中渲染 `34 dp` 凹槽与纯白滑块 | 无需 `TouchDelegate` 即可满足每段 `>= 48 dp` 无障碍触控热区，零换行、零滚动抖动 |
| 外槽容器 | 统一深炭凹槽背景（`@color/cb_drawer_segment_track`，`#CC161619`），可视槽高 `34 dp`（`@dimen/cb_drawer_segment_height`，目标带 `34 dp` 至 `36 dp`），圆角 `12 dp`（`@dimen/cb_drawer_segment_radius`），槽内边距 `3 dp` | 横向充满抽屉内容区（左右外距 `12 dp`），三项等宽收束于同一槽内 |
| 选中态滑块 | 纯白实底圆角滑块（`@color/cb_inverse_surface`，圆角 `9 dp`）+ 粗体纯黑字（`@color/color_cb_inverse_text`） | 与首页选中胶囊同源反色语法，零蓝色残留 |
| 未选中态 | 透明底 + 柔和浅灰白常规字（`@color/cb_drawer_text_secondary`）；禁用态叠加低不透明度降权（`@color/cb_drawer_segment_disabled_text`） | 依靠凹槽统一底色收束，不各自画边框或灰底块 |
| 焦点态（遥控器/键盘） | 未选中聚焦：凹槽内 `2 dp` 纯白圆角外轮廓；已选中聚焦：纯白滑块外圈叠 `2 dp` 纯白环加 `2 dp` 深色间隙 | 聚焦态与选中态清晰分离，严禁系统默认蓝高亮或蓝色水波纹 |

### 2.3 高密度频道行

单行频道采用「左侧色标条 + 主体单/双行信息 + 右侧直播红点」的紧凑结构，严格遵守无障碍 `48 dp` 最小触控底线：

- **高度、间距与可视行数目标**：
  - **无障碍触控底线**：单行态（无 EPG）与双行态（有 EPG）的外层可点击行均严格维持 **`minHeight >= 48 dp`**（`@dimen/cb_drawer_item_height`）；单行态不压缩可点击行高，通过 `gravity="center_vertical"` 让主标题行在 `48 dp` 槽内紧凑居中；双行态行高约 `50 dp` 至 `54 dp`；
  - 行间距定为 `0 dp` 至 `4 dp`（初始取 `2 dp` 语义 Token `@dimen/cb_drawer_row_gap`，真机按视觉节奏微调确认）；
  - **20:9 横屏可视数量目标**：在 `393 dp` 屏高扣除顶底悬浮边距、安全区与顶部分段槽（剩余列表可视高约 `285 dp` 至 `295 dp`）下，双行态实现 **5 行完整可见 + 第 6 行部分露出**，并配合底部滚动渐隐层提示列表延续（真机实测验收）；
  - 分组头（仅「全部」视图出现）：高度收紧至约 `26 dp`，弱化为 `12 sp` 浅灰分组标签，避免打断扫台节奏。
- **最左侧频道色标条**：
  - 宽 `3 dp`（`@dimen/cb_drawer_accent_bar_width`）、高 `22 dp`（双行态随内容自然延展至 `26 dp`）、全圆角（`1.5 dp` 半径）的竖向色条，贴近行内左侧；
  - 颜色直接读取 `paletteFor(channel.id, channel.name, categoryName).startColorArgb`，与首页双色渐变频道砖共用唯一内容色源，不另行维护第二份色表。
- **第 1 行（台号 + 副名）**：
  - 复用本地工作区已落地的 `ChannelTitlePolicy.splitStationAndSubtitle(channel.name)` 统一归一连字符并拆分台号与中文副名（解决 `CCTV-2财经`、`CCTV-4中文国际` 类粘连）；
  - 台号使用纯白粗体（`14 sp` `@dimen/stage_text_subtitle`，不启用会拉宽连字符的 `tnum`），与副名之间固定 `8 dp` 水平间距；副名使用次级浅灰白常规字（`13 sp` `@dimen/stage_text_body`），单行末尾省略；
  - 无台号前缀的频道（如 `湖南卫视`）主名占满可用宽度，副名视图 `GONE`。
- **第 2 行（内存 EPG 当前节目，条件渲染）**：
  - 仅同步读取内存 EPG 缓存（`CctvEpgRepository.resolveNow(epgId, now)`，零网络请求、零磁盘 I/O，严禁在绑定期间调用 `refreshAsync()`）；
  - 仅当返回 `CctvEpgResolution.Playing` 且节目标题 `trim()` 后非空时显示（`11 sp` `@dimen/stage_text_micro`，`@color/cb_drawer_text_tertiary`，单行末尾省略）；
  - 无缓存、跨夜空档、跳过 ID（`CctvEpgRepository.SKIP_EPG_ID`）或非 CCTV 频道时直接置 `View.GONE` 收拢为单行居中，严禁展示“暂无节目单”等占位文案。
- **状态矩阵与状态优先级**：
  - `bg_cb_drawer_item.xml` 状态选择器严格保持 **`state_focused + state_selected` → `state_focused` → `state_selected` → 默认态** 的匹配顺序，确保聚焦态优先级高于播放态；
  - 右侧 `6 dp` 直播红微圆点（`bg_cb_drawer_playing_dot.xml`）保持独立着色（`@color/cb_live_red`），**不设置 `duplicateParentState="true"`**，避免在 `Playing + Focused` 纯白反色底上被父态误染或隐藏。

| 状态 | 背景与描边 | 右侧指示 | 文字色阶 |
|---|---|---|---|
| `Normal` | 透明底 + 柔和浅白按压水波纹（`12 dp` 圆角掩码） | 无 | 台号 `@color/cb_drawer_text_normal`，副名/节目 `@color/cb_drawer_text_secondary` / `tertiary` |
| `Playing` | 圆角暗透高亮底（`12 dp` 圆角，`@color/cb_drawer_playing_bg` + `1 dp` `@color/cb_drawer_playing_stroke`） | 仅保留 `6 dp` 直播红微圆点（`@color/cb_live_red`），彻底移除“播放中”文字标签 | 台号纯白粗体 `@color/cb_drawer_text_primary`，副名 `@color/cb_drawer_text_secondary` |
| `Focused` | 纯白实底反色圆角底（`@color/cb_inverse_surface`，`12 dp` 圆角） | 无 | 全行文字通过 `duplicateParentState="true"` 反转为纯黑与深灰字（`@color/cb_inverse_text` / `@color/cb_drawer_focus_subtitle`） |
| `Playing + Focused` | 纯白实底反色圆角底（`@color/cb_inverse_surface`，`12 dp` 圆角） | 保留右侧 `6 dp` 直播红微圆点（独立 `@color/cb_live_red`，不跟随父态变色） | 文字与 `Focused` 一致，与普通播放态彻底区分 |

## 3. 架构复用、跨端隔离与性能约束

### 3.1 `ui/shared/` 跨端严格隔离策略与单测更新契约

经本地工作区只读核实，`TvPlayerActivity` 与 `NativePlayerHostActivity` 直接共用 `ui/shared/` 中的 `ChannelDrawerModel` 与 `ChannelDrawerAdapter`，编码必须严格遵守以下签名、隔离与单测更新契约：

- **`ChannelDrawerAdapter` 构造函数签名与 trailing lambda 零破坏**：
  - 现网 `NativePlayerHostActivity` 以 trailing lambda 调用 `ChannelDrawerAdapter { channel -> onChannelPickedFromDrawer(channel) }`，因此新增可选参数 **`currentProgramProvider` 必须位于 `onChannelClick` 之前**：

  ```kotlin
  class ChannelDrawerAdapter(
      rows: List<ChannelDrawerRow> = emptyList(),
      private val mobileStyle: Boolean = false,
      private val currentProgramProvider: (Channel) -> String? = { null },
      private val onChannelClick: (Channel) -> Unit,
  ) : RecyclerView.Adapter<RecyclerView.ViewHolder>()
  ```

  - 手机端在 `MobilePlayerChromeController` 中以命名参数调用：

  ```kotlin
  private val drawerAdapter = ChannelDrawerAdapter(
      mobileStyle = true,
      currentProgramProvider = ::resolveDrawerCurrentProgram,
      onChannelClick = ::handleDrawerChannelClick,
  )
  ```

  - 左侧 `3 dp` 色标条绑定、第 2 行内存 EPG 当前节目条件渲染、以及移除“播放中”文字标签仅作用于 `mobileStyle == true` 分支及手机专属布局 `item_mobile_player_drawer_channel.xml`；`mobileStyle == false` 分支继续绑定 `item_player_drawer_channel.xml` 与 `item_player_drawer_header.xml`，TV 端零编译改动、零视觉变化。
- **`ChannelDrawerModel` 与 `ChannelItem.categoryName` 单测同步契约**：
  - 在 `ChannelDrawerRow.ChannelItem` 上保留主构造参数 `val categoryName: String = ""`，并在 `buildRows` 与 `buildFilteredRows` 中透传所属 `category.name` 供手机端色标条查色；
  - 由于 `ChannelDrawerRow.ChannelItem` 为 `data class`，`buildRows` / `buildFilteredRows` 填充 `categoryName` 后会改变 `equals()` 比对结果，因此编码阶段**必须同步更新 `ChannelDrawerModelTest` 中全部依赖 `ChannelItem` `equals()` 的 5 处期望断言**，显式校验 `categoryName` 透传正确；
  - 固定三段逻辑通过新增的手机端方法 `ChannelDrawerModel.buildFixedThreeSegments(categories, selectedCategoryId, allLabel)` 落地，不触碰 TV 端对 `buildRows` / `currentRowIndex` 的既有调用。

### 3.2 既有纯函数、EPG Provider 契约与刷新时机

| 复用资产 | 所在位置与现状 | 复用与约束 |
|---|---|---|
| `paletteFor(channelId, displayName, category)` | `util/ChannelCardPalette.kt`（已落地） | 读取返回 `ChannelCardPalette.startColorArgb` 作为行左侧 `3 dp` 色标条主色 |
| `ChannelTitlePolicy.normalizeHyphen` 与 `splitStationAndSubtitle` | `util/ChannelTitlePolicy.kt`（已落地，含 `ChannelTitlePolicyTest`） | 统一清洗连字符并拆分台号与中文副名；编码阶段在 `ChannelTitlePolicyTest` 补充 `CCTV-2财经` 与 `CCTV - 13 新闻` 回归用例 |
| `CctvEpgRepository.resolveNow` | `data/cctv/CctvEpgRepository.kt`（已落地） | 通过只读闭包 `resolveDrawerCurrentProgram(channel)` 同步读取内存快照，遵循下方固定执行链路 |
| `MobilePlayerChromePolicy` 与 `MobilePlayerChromeHudPolicy` | `ui/mobile/MobilePlayerChromePolicy.kt`（已落地） | 时序常量归 `MobilePlayerChromePolicy`，新增悬浮宽度纯函数 `resolveFloatingDrawerWidthPx` 归 `MobilePlayerChromeHudPolicy` |
| 既有 `cb_*` 颜色与尺寸 Token | `res/values/colors.xml`、`res/values/dimens.xml`（已落地） | 直接复用 `cb_inverse_surface`、`cb_inverse_text`、`cb_live_red`、`cb_focus_outline`、`cb_drawer_playing_bg`、`cb_drawer_playing_stroke`、`cb_drawer_text_*`、`stage_radius_md`、`stage_stroke_thin`、`stage_text_*` |

- **EPG Provider 固定执行链路**（`resolveDrawerCurrentProgram(channel: Channel): String?`）：
  1. 取 `val epgId = channel.epgId.trim()`；若为空串或等于 `CctvEpgRepository.SKIP_EPG_ID`，直接返回 `null`；
  2. 通过 `MobilePlayerChromeController` 构造可选注入（默认从 `applicationContext as? LiveTvApplication` 读取 `cctvEpgRepository`，保证 `CctvWebPlayerActivity.kt` 零改动）同步调用 `repository.resolveNow(epgId)`；
  3. 仅当结果为 `CctvEpgResolution.Playing` 且 `program.title.trim()` 非空时返回节目标题，其余状态一律返回 `null`；
  4. **严禁**在 `resolveDrawerCurrentProgram` 或 `onBindViewHolder` 期间调用 `refreshAsync()` 或发起任何网络 / 磁盘操作。
- **EPG 内存快照刷新时机**：
  - 仅在 **`openDrawer()` 展开侧边栏** 与 **切换顶部分段** 时调用 `renderDrawerData()` 强制刷新列表视图以重读最新内存 EPG 快照（即便频道列表本身未变，也必须触发视图重绑，避免未来接入 `DiffUtil` 时因频道未变而漏刷跨档 EPG 节目名）；
  - 不为换台侧边栏新增持续后台定时器或每秒时钟 tick，保持零额外电量与主线程开销。

### 3.3 拟新增语义 Token 草案

全部视觉数值收敛到 `colors.xml` 与 `dimens.xml`，触碰布局 XML 严格遵守 **0 硬编码 hex** 与 **0 硬编码 `sp`**：

| 资源文件 | 拟新增 Token | 提案值 | 职责 |
|---|---|---|---|
| `colors.xml` | `cb_drawer_float_bg_start` / `cb_drawer_float_bg_end` | `#CC0B0C0F` / `#DB0B0C0F` | 悬浮暗玻璃底板左缘（80%）至主体（86%）水平渐变 |
| `colors.xml` | `cb_drawer_float_rim_top` / `cb_drawer_float_rim_bottom` | `#29FFFFFF` / `#0AFFFFFF` | 悬浮卡片 `1 dp` 顶部垂直衰减微高光边 |
| `colors.xml` | `cb_drawer_segment_track` | `#CC161619` | 顶部分段控制器统一深炭凹槽底色 |
| `colors.xml` | `cb_drawer_segment_disabled_text` | `#4DFFFFFF` | 缺失数据分类分段的禁用态文字色（30% 白） |
| `dimens.xml` | `cb_drawer_float_margin` | `14 dp` | 悬浮面板距屏幕顶、右、底三边的基础呼吸边距 |
| `dimens.xml` | `cb_drawer_panel_corner_radius` | `20 dp` | 悬浮暗玻璃面板外圆角 |
| `dimens.xml` | `cb_drawer_panel_min_width` / `cb_drawer_panel_max_width` | `264 dp` / `328 dp` | 横屏悬浮宽度安全钳制范围 |
| `dimens.xml` | `cb_drawer_segment_height` | `34 dp` | 分段控制器可视凹槽高度（外层点击项维持 `48 dp`） |
| `dimens.xml` | `cb_drawer_segment_radius` | `12 dp` | 分段凹槽外圆角（内滑块圆角 `9 dp`） |
| `dimens.xml` | `cb_drawer_accent_bar_width` | `3 dp` | 频道行左侧色标条宽度 |
| `dimens.xml` | `cb_drawer_row_gap` | `2 dp` | 频道行垂直间距（范围 `0 dp` 至 `4 dp`，真机确认） |

### 3.4 绘制对象复用与零逐帧分配约束

- **悬浮容器背景**：`FloatingDrawerSurfaceDrawable` 在 `MobilePlayerChromeController` 初始化时创建一次；`LinearGradient` 仅在 `onBoundsChange` 尺寸变化时重建，`draw()` 期间零 `Paint` / `RectF` / `Shader` 分配。
- **列表项左侧色标条**：在 `ChannelDrawerAdapter.ChannelViewHolder` 初始化时创建一次复用 `GradientDrawable`（设定 `shape = RECTANGLE` 与 `cornerRadius`），`bind()` 仅调用 `setColor(palette.startColorArgb)` 原地变色，禁止在 `onBindViewHolder` 中 `new GradientDrawable`。
- **列表性能**：保持 `chrome_drawer_list.itemAnimator = null`，滚动时不触发额外测量抖动；内存 EPG 查询仅做 `Map` 内存读取与时间二分，单行绑定耗时控制在亚毫秒级。

## 4. 交互状态机与互斥规则

### 4.1 选台与收起状态流转（含错误态同台判定）

```mermaid
flowchart TD
    A["用户点击频道行"] --> B{"channel.id == currentChannelId 且 !stateMachine.state.isErrorVisible?"}
    B -- "是" --> C["直接 closeDrawer(), 不派发 SelectChannel"]
    B -- "否" --> D{"是否跨引擎切换?"}
    D -- "是" --> E["先收起当前侧边栏, 再执行既有跨引擎 Activity 切换流程"]
    D -- "否" --> F["立即派发 SelectChannel 切台并收起侧边栏, 不等待首帧"]
```

- **权威错误态来源**：经审计确认，原生 Media3 播放页（`MobileNativePlayerActivity`）与 CCTV 网页播放页（`CctvWebPlayerActivity`）均统一经 `MobilePlayerChromeController.showError()` 与 `hideError()` 维护 `stateMachine.state.isErrorVisible`。因此同台拦截守卫直接读取 `stateMachine.state.isErrorVisible`，无需在控制器外引入额外状态字段，也不改动 `CctvWebPlayerActivity.kt` 任何代码。
- **点击新频道**：点击后立即派发 `PlayerAction.SelectChannel(channel)` 发起切台，请求被接受后立即收起侧边栏，不等待视频首帧，原生 Media3 与 CCTV WebView 交互结果保持一致。
- **跨引擎切换**：先关闭当前侧边栏（既有 `dismissAllImmediately` 路径在截取尾帧前同步置 `GONE`），再执行既有跨引擎 Activity 切换流程，不引入额外跨 Activity 状态恢复机制。
- **点击当前正在播放频道**：
  - **非错误态**（`!stateMachine.state.isErrorVisible`）：在 `MobilePlayerChromeController` 的 `handleDrawerChannelClick` 入口直接调用 `closeDrawer()`，不派发 `PlayerAction.SelectChannel`，避免触发 `switchToChannel` 黑屏重连或网页重载；
  - **错误态**（`stateMachine.state.isErrorVisible`）：放行 `PlayerAction.SelectChannel(channel)` 派发，允许用户点选当前台触发恢复重播并收起侧边栏。

### 4.2 展开动效、互斥逻辑与返回键层级

- **展开与收起动效**：遮罩 `chrome_drawer_scrim` 淡入（`alpha: 0 -> 1`），悬浮面板 `chrome_drawer_panel` 从右侧平滑入场（`translationX: channelDrawerSlideOffsetPx() -> 0`，叠加轻度 `alpha: 0 -> 1`，时长沿用 `MobilePlayerChromePolicy.DRAWER_ANIM_MS = 220 ms`）；收起时反向退场并在 `withEndAction` 置 `View.GONE` 且复位 `translationX = 0f`、`alpha = 1f`。
- **打开即定位**：每次展开或切换分段后，调用 `scrollDrawerToCurrentChannel()` 将当前播放项定位到列表可视区，并同步刷新上下滚动渐隐指示。
- **与播控浮层互斥**：展开换台侧边栏时，取消 `autoHideControlsRunnable`，立即隐藏 EPG 底部信息条、今日节目单抽屉 `chrome_epg_drawer_panel` 与「更多」面板 `chrome_more_panel`，淡出顶栏、底栏与锁屏按钮；锁屏态与画中画态禁止展开侧边栏。
- **与调试浮层关系**：Debug 性能浮窗 `PerfDebugHud` 固定在屏幕左上角（`Gravity.TOP or Gravity.START`），与右侧悬浮换台侧边栏在横屏下天然无重叠，且 `app/src/debug/` 保持零改动。
- **点击空白区与返回键优先级**：点击悬浮卡片四周 `chrome_drawer_scrim` 空白区即收起侧边栏；悬浮卡片内部非按钮区域消费点击，不穿透至底层播放器手势层。按下返回键时按下列顺序判定：`BLOCKED_BY_LOCK` → `CLOSE_MORE_PANEL` → `CLOSE_DRAWER`（收起侧边栏并恢复控制条与 `chrome_channels` 焦点）→ `CLOSE_EPG_GUIDE` → `PASS_THROUGH`（退出播放页）。更多面板先于选台抽屉处理，避免打开更多面板时误收起侧边栏。

## 5. 人工评审决议

本规范的两项产品与交互分歧已评审拍板，作为后续编码与测试的最终约束：

| 决议项 | 拍板结论 | 落地约束 |
|---|---|---|
| 选台后侧边栏行为 | **立即切台并自动收起（选项 A）** | 点击新频道立即发起切台并在请求接受后收起，不等待首帧；跨引擎先关侧边栏再切 Activity；非错误态点击当前正在播放频道直接收起侧边栏且不重复切台，错误态放行恢复重播；不新增播放状态或跨 Activity 恢复机制 |
| 顶部分段控制器分类 | **固定三项等宽分段（选项 A）** | 固定展示「全部」「央视」「卫视·芒果」三项等宽分段，「其他」归入「全部」且不单列第 4 段；缺数据分类置禁用态；不新增「收藏」，收藏筛选留作独立后续需求 |

## 6. 验收标准与验证门禁

### 6.1 自动化验收标准（纯 JVM 守卫与静态扫描）

| 编号 | 验收条款 | 验证方式 |
|---|---|---|
| AC-1 | 本次触碰的全部布局 XML 保持 **0 硬编码 hex** 与 **0 硬编码 `sp`** | `rg -n '#[0-9a-fA-F]{3,8}\|android:textSize="[0-9.]+sp"' <触碰布局>` 返回 `0` 命中，并写入守卫单测 |
| AC-2 | 控件语义 **0 蓝系残留**：严禁将蓝色用于交互强调、焦点、选中、进度与水波纹等控件语义色（无旧蓝 Token、无 `holo_blue`、无蓝系 `progressTint` / 水波纹）；频道左侧 `3 dp` 身份色标条允许复用 `ChannelCardPalette` 既有内容色（单一色源，不得另设第二套色表） | `rg` 扫描 + `MobilePlayerChromeHudPolicyTest` 守卫断言 |
| AC-3 | 悬浮容器圆角外侧 **0 深灰直角残留**：背景使用 `FloatingDrawerSurfaceDrawable` 的 `drawRoundRect(..., Paint.Style.STROKE)` 顶部微高光且 `PixelFormat.TRANSLUCENT`，无未设圆角的底层矩形；列表行与分段槽点击项均满足 `minHeight >= 48 dp` | 源码守卫单测断言 `drawRoundRect`、无 `drawRect` 越界、`clipToOutline` 及 `48 dp` 触控底线 |
| AC-4 | 频道行台号与副名无粘连且连字符紧凑：`CCTV-2财经`、`CCTV-4中文国际`、`CCTV - 13 新闻` 稳定拆分为主台号与副名，静态台号不启 `tnum` | `ChannelTitlePolicyTest` 纯 JVM 单测覆盖全部样例与无副名频道 |
| AC-5 | 左侧 `3 dp` 色标条与首页频道砖同源错色：直接复用 `paletteFor(channel.id, channel.name, categoryName).startColorArgb`，ViewHolder 复用 `GradientDrawable` 不逐次 `new` | 守卫单测断言 `ChannelDrawerAdapter` 引用 `paletteFor` 且不硬编码色表 |
| AC-6 | 内存 EPG 条件渲染与零阻塞：仅调用 `CctvEpgRepository.resolveNow`（严禁绑定期间调 `refreshAsync()`），空 `epgId` / `SKIP_EPG_ID` / 无正在播时第 2 行直接 `View.GONE` 且无占位文案；`openDrawer()` 与切换分段时强制刷新内存快照，无抽屉后台定时器 | 纯 JVM 策略单测 + 源码守卫断言 |
| AC-7 | 正在播放态已移除“播放中”文字标签，仅保留精致暗透圆角底与 `@color/cb_live_red` 微圆点；`bg_cb_drawer_item` 保持聚焦态优先于播放态，且右侧红点不挂 `duplicateParentState="true"` | 布局与 Drawable 守卫单测断言 `item_mobile_player_drawer_channel.xml` 不引用 `@string/player_drawer_playing` 且状态顺序正确 |
| AC-8 | 横竖屏宽度与沉浸式 `WindowInsets` 避让隔离正确：横屏宽度落于 `30%` 至 `34%` 钳制区间 `[264 dp, 328 dp]`，竖屏不溢出可用视口；系统栏经 `getInsetsIgnoringVisibility(systemBars())` 叠加 `displayCutout()` 并单独评估 `systemGestures()`，换台抽屉走 `MarginLayoutParams` 幂等外边距（不累加），`chrome_epg_drawer_panel` 继续走独立内部 padding 不受影响 | `MobilePlayerChromeHudPolicyTest` 覆盖横屏 20:9、窄竖屏、非对称挖孔、手势导航、非法视口及源码外边距/EPG 抽屉隔离断言 |
| AC-9 | 固定三段分类、同台点击与跨端隔离契约正确：`buildFixedThreeSegments` 固定输出「全部 / 央视 / 卫视·芒果」（覆盖含自定义 M3U「其他」分类、缺某一分类置禁用态、完全空目录仅「全部」可用 3 类边界）；`stateMachine.state.isErrorVisible == false` 时点击当前播放频道直接 `closeDrawer()` 不重切，错误态放行重播；`ChannelDrawerAdapter` 参数 `currentProgramProvider` 位于 `onChannelClick` 之前，`mobileStyle = false`（TV 分支）零破坏；`ChannelDrawerModelTest` 同步校验 `ChannelItem.categoryName` | `ChannelDrawerModelTest` + `MobilePlayerChromeHudPolicyTest` 纯 JVM 单测全覆盖 |
| AC-10 | 禁止触碰路径（`media/`、`webplayer/`、`CctvWebPlayerActivity.kt`、`app/src/debug/`、`TvPlayerActivity.kt`、`NativePlayerHostActivity.kt`、TV 抽屉布局）零改动且无意外未跟踪文件 | 同时运行 `git diff --name-only HEAD`、`git ls-files --others --exclude-standard` 与 `git status --short` 交叉校验 |
| AC-11 | 全量构建与单元测试零错误、零失败、零跳过 | 仓库内临时 `.gradle-home` / `.android-home` 执行 `./gradlew assembleDebug testDebugUnitTest --rerun-tasks --console=plain --no-daemon`，跑完清理临时目录 |

### 6.2 真机必验核对清单

纯 JVM 单测无法覆盖真实光影合成、手势触摸与硬件挖孔，代码落地后必须在真机完成以下核对：

1. **横屏 20:9 悬浮形态、安全区与隔离**：打开换台侧边栏后，面板明显脱离顶、右、底三边（四周留白均匀，避开横向挖孔与底部手势导航条）；拉出/隐藏系统状态栏与导航栏时悬浮面板位置稳定不跳动；右侧宽度约占三分之一，放大检视 20 dp 四角外侧无 90 度深灰直角残留；切换至今日节目单抽屉确认 `chrome_epg_drawer_panel` 仍贴边不透明且位置不受影响。
2. **亮/暗画面对比度**：在纯白亮画面与纯黑暗画面下，80% 至 86% 深炭暗玻璃底板上的白色台号、次级浅灰副名、EPG 节目名与分段槽选中滑块均清晰可读，顶部微高光边柔和不刺眼。
3. **顶部分段控制器手感**：单手点击「全部 / 央视 / 卫视·芒果」三项等宽分段无误触，选中态纯白滑块黑字、未选中态透明底灰白字、缺数据分类禁用态区分清晰，自定义 M3U 频道在「全部」下可见且不出现第 4 段。
4. **高密度列表与双/单行降级**：20:9 横屏双行态实现 5 行完整可见 + 第 6 行部分露出（底缘滚动渐隐清晰提示延续），行间距舒适；左侧 3 dp 彩色竖条错色明显、台号与副名间距清晰；切到无 EPG 的卫视台时自动收紧为单行垂直居中（仍保持 `>= 48 dp` 舒适点按），无空行与占位字。
5. **选台、同台点击、焦点态与互斥**：当前播放项呈暗透高亮底加右侧克制红点（无“播放中”文字）；遥控器/键盘聚焦到当前播放项时，纯白反色底上黑字与右侧红点均清晰可见；点击新频道立即发起切台并收起侧边栏，跨引擎切换先关侧边栏再切页；正常播放下点击当前正在播放频道直接收起侧边栏且画面不黑屏重连，播放出错时点击当前频道可触发重播；展开侧边栏时底栏/顶栏/EPG 面板自动隐藏，点左侧空白遮罩或按系统返回键均优先收起侧边栏再退出播放页；竖屏下宽度适中且左侧留有收起热区。

## 7. 参考索引

- 视觉体系总纲：[Cinematic Broadcast 双端视觉重设计提案]({{< relref "/docs/archive/cinematic-broadcast-ui-redesign" >}})
- 现行组件基线：[界面视觉与组件基线]({{< relref "/docs/develop/ui/design-system" >}})
- 播放页路由与交互：[双端分流与交互路由]({{< relref "/docs/develop/ui/routing-and-input" >}})
- 手机端 EPG 接线：[手机端节目单界面]({{< relref "/docs/develop/ui/epg-mobile" >}})
- 测试与真机门禁：[测试体系与真机回归]({{< relref "/docs/develop/testing" >}})
