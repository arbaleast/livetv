---
title: 播放页悬浮圆角暗玻璃换台侧边栏设计规范（方案 A）
linkTitle: 播放页换台侧边栏规范
description: 手机端播放页右侧换台侧边栏（方案 A：悬浮圆角暗玻璃单栏）的现网审计基线、尺寸与绘制规范、复用契约、交互状态机、待确认项与自动化验收标准
weight: 26
---

> [!NOTE] 状态：待人工评审的设计规范（Doc-First）
> 本文为手机端播放页右侧换台侧边栏的未编码设计规范，当前线上实现以[界面视觉与组件基线]({{< relref "/docs/develop/ui/design-system" >}})及[双端分流与交互路由]({{< relref "/docs/develop/ui/routing-and-input" >}})为准。须经人工评审并拍板第 6 节中的待确认项后，方可进入编码与单元测试。

## 1. 背景、问题基线与范围边界

### 1.1 现网实现基线与作用域

手机端播放页右侧换台抽屉由共享外框控制器 `MobilePlayerChromeController` 与布局 `view_mobile_player_chrome.xml` 统一托管，同时服务于原生 Media3 播放页 `MobileNativePlayerActivity` 与 CCTV 网页兜底播放页 `CctvWebPlayerActivity`。电视端播放页 `TvPlayerActivity` 使用 `activity_player.xml` 中的独立抽屉节点 `channel_drawer` 及 `ChannelDrawerAdapter(mobileStyle = false)`，与本文规范完全解耦、互不影响。

同布局中的今日节目单抽屉 `chrome_epg_drawer_panel` 保持既有的不透明深炭底板 `bg_cb_drawer_panel`，确保视频画面字幕不干扰节目单阅读，不在本次悬浮暗玻璃改造范围内。

以下为只读审计冻结的现网文件与符号定位快照（供编码对照，正文中按文档规范只引用类与资源名）：

```text
# 宿主与控制器
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:106-118   filterAdapter / drawerAdapter 与抽屉状态字段
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:261-286   setupDrawerLists() 列表装配与滚动监听
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:357-360   chromeDrawerScrim 点击收起监听
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:363-397   applyCutoutInsets() 安全区内边距（现网作用于内部 padding）
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:1158-1176 handleBackPressed() 返回键仲裁（CLOSE_DRAWER 优先于退出）
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:1266-1339 openDrawer() / closeDrawer() 滑入滑出与控制条互斥
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:1503-1568 scrollDrawerToCurrentChannel() / renderDrawerData() / drawerSlideOffsetPx()
app/src/main/java/com/livetv/android/ui/mobile/MobileNativePlayerActivity.kt:345-361     onChannelPickedFromDrawer()（选台后立即 closeDrawer）
app/src/main/java/com/livetv/android/webplayer/CctvWebPlayerActivity.kt:346-355,434-457  Web 播放页接入 MobilePlayerChromeController 与 handleChannelPicked()

# 适配器与纯模型
app/src/main/java/com/livetv/android/ui/mobile/ChannelDrawerFilterAdapter.kt:13-53       顶部分组筛选胶囊适配器
app/src/main/java/com/livetv/android/ui/shared/ChannelDrawerAdapter.kt:20-127            双端频道行适配器（mobileStyle 分流）
app/src/main/java/com/livetv/android/ui/shared/ChannelDrawerModel.kt:39-133              buildFilterChips() / buildFilteredRows() / currentRowIndex()
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromePolicy.kt:57-120        DRAWER_ANIM_MS=220ms 及视口尺寸策略入口

# 布局与视觉资源
app/src/main/res/layout/view_mobile_player_chrome.xml:357-447                            chrome_drawer_scrim / chrome_drawer_panel（固定 280dp 贴边）/ chrome_drawer_filters / chrome_drawer_list
app/src/main/res/layout/item_player_drawer_filter_chip.xml:1-24                          顶部分类 Tab 项
app/src/main/res/layout/item_mobile_player_drawer_channel.xml:1-78                       手机端频道行项
app/src/main/res/layout/item_mobile_player_drawer_header.xml:1-12                        手机端分组头项
app/src/main/res/drawable/bg_cb_drawer_glass_panel.xml:1-9                               抽屉底板背景（当前仍贴边矩形、无外圆角与顶微高光）
app/src/main/res/drawable/bg_cb_drawer_item.xml:1-14                                     列表项四态选择器（normal / playing / focused / playing_focused）
app/src/main/res/drawable/bg_cb_drawer_playing_dot.xml:1-5                               直播红微圆点
app/src/main/res/values/colors.xml:165-210                                               cb_drawer_* 语义色板
app/src/main/res/values/dimens.xml:67-72                                                 cb_drawer_* 尺寸基线

# 可复用纯函数与缓存
app/src/main/java/com/livetv/android/util/ChannelCardPalette.kt:25-29,193-198            paletteFor(channelId, displayName, category) -> ChannelCardPalette
app/src/main/java/com/livetv/android/util/ChannelTitlePolicy.kt:38-44,68-85              normalizeHyphen() / splitStationAndSubtitle()
app/src/main/java/com/livetv/android/data/cctv/CctvEpgRepository.kt:41                   resolveNow(epgId, now) 零网络请求内存读取
app/src/debug/java/com/livetv/android/perfbridge/PerfDebugHud.kt:87                      Gravity.TOP or Gravity.START（左上角，与右侧抽屉无空间冲突）
```

### 1.2 四项基线问题

| 编号 | 现网现象 | 影响 |
|---|---|---|
| 问题 1 | 顶部分类项使用独立胶囊平铺，在选台抽屉语境下与分段切换预期存在割裂，缺乏统一凹槽容器收束 | 视觉边界发散，选中态与未选中态层级不够聚焦 |
| 问题 2 | 抽屉容器 `chrome_drawer_panel` 固定 `280 dp` 贴死屏幕顶、右、底三边，无外圆角与外沿微高光，视觉仍偏贴边面板 | 横屏下与全屏直播画面割裂，横向挖孔与底部手势条只能靠内部 padding 消化，整体形态缺少悬浮呼吸感 |
| 问题 3 | 列表行仅展示台号与副名，未接入内存 EPG 当前节目，且缺少左侧频道身份色标条，横屏下快速扫台辨识度不足 | 扫台时难以一眼分辨频道大类与正在播出的节目，信息密度与可读性未达最优 |
| 问题 4 | 当前播放项在红点外仍并排保留“播放中”文字标签，挤占右侧水平空间，挤压长频道副名显示宽度 | 信息冗余，窄宽抽屉下频道名更易提前省略 |

### 1.3 范围边界与 Zero-Diff 禁止触碰路径

本规范覆盖手机端播放页右侧换台侧边栏（布局、绘制资源、抽屉尺寸/间距策略、分段控制容器、频道行排版与内存 EPG 条件渲染、配套纯 JVM 守卫单测），不修改以下受保护路径：

- `app/src/main/java/com/livetv/android/media/`（Media3 播控与超分管线）
- `app/src/main/java/com/livetv/android/webplayer/`（含 `CctvWebPlayerActivity.kt`，零改动要求：新能力通过 `MobilePlayerChromeController` 默认参数与可选回调兼容）
- `app/src/debug/`（Debug 性能浮窗与故障注入桥）
- `TvPlayerActivity.kt`、`activity_player.xml` 中 TV 专属抽屉节点与 TV 播控按键路由
- 频道目录抓取、EPG 网络刷新策略与本地缓存结构

## 2. 方案 A 形态与尺寸规范（悬浮圆角暗玻璃单栏）

### 2.1 悬浮容器与安全区几何

换台侧边栏改为脱离屏幕顶、右、底三边的**悬浮圆角暗玻璃卡片**，替代原有的三边贴死矩形面板：

- **四周呼吸边距与安全区**：`chrome_drawer_panel` 顶、右、底三边保留 `14 dp` 基础外边距（允许在 `12 dp` 至 `16 dp` 之间收敛到单一语义 Token `@dimen/cb_drawer_float_margin`），并与 `WindowInsets` 叠加为外部 `MarginLayoutParams`：
  - `topMargin = floatMarginPx + safeTopPx`
  - `marginEnd = floatMarginPx + safeRightPx`
  - `bottomMargin = floatMarginPx + safeBottomPx`
  - `marginStart = floatMarginPx + safeLeftPx`（仅作最大宽度安全约束，不让悬浮卡片撞击左侧挖孔）
  - 内部 `chrome_drawer_content` 不再重复叠加 `safeTop / safeRight / safeBottom`，只保留紧凑对称的内边距，彻底避免双倍留白。
- **宽度自适应策略**（纯函数落在 `MobilePlayerChromeHudPolicy.resolveFloatingDrawerWidthPx`）：
  - **横屏**（如 20:9 手机 `852 dp × 393 dp`）：取视口宽度的 `32%`（落在 `30%` 至 `34%` 目标带），钳制在 `[264 dp, 328 dp]` 且不超过 `availableWidth - 2 × floatMargin`，保证左侧及中央超过三分之二的直播画面保持通透可见。
  - **竖屏降级**：取 `min(288 dp, availableWidth × 0.78)` 并保证右侧悬浮边距完整，确保左侧留出足够空白遮罩区供单手点按收起。
- **外圆角、暗玻璃填充与顶部微高光边**：
  - 悬浮容器外圆角统一为 `20 dp`（`@dimen/cb_drawer_panel_corner_radius`），根容器自身背景透明，由复用自定义 `Drawable`（`FloatingDrawerSurfaceDrawable`）一次性绘制：
    1. 圆角深炭半透暗玻璃填充：`#D60B0C0F`（约 `84%` 不透明度，落在 `80%` 至 `86%` 区间；语义 Token `@color/cb_drawer_float_bg`），左缘至主体可带微幅水平衰减（`#CC0B0C0F` 80% → `#DB0B0C0F` 86%）；
    2. 顶部垂直衰减微高光外框：使用 `Paint.Style.STROKE`（`1 dp` 线宽）与垂直 `LinearGradient`（顶部 `16%` 白 `#29FFFFFF` → 底部 `4%` 白 `#0AFFFFFF`），按内缩 `0.5 dp`、圆角 `R - 0.5 dp` 调用 `canvas.drawRoundRect` 绘制，`getOpacity()` 返回 `PixelFormat.TRANSLUCENT`，杜绝四角 90 度灰角残留。
  - 悬浮容器启用 `ViewOutlineProvider`（`20 dp` 圆角）配合 `clipToOutline = true` 裁切内部滚动列表，防止列表首尾项在滚动经过圆角时冲出面板边界；同时内部聚焦项通过足够内边距留出完整描边，不被裁切。

### 2.2 顶部分段控制器（Segmented Control）

顶部全部分类项收敛进单一深炭凹槽圆角容器，消除多枚散落按钮的割裂感：

| 维度 | 规范值 | 约束说明 |
|---|---|---|
| 外槽容器 | 单一圆角深炭凹槽（`@color/cb_drawer_segment_track`，`#24FFFFFF` 或 `#CC161619` 暗凹槽），圆角 `12 dp`（`@dimen/stage_radius_md`），内边距 `3 dp` | 横向充满抽屉内容区（左右内距 `12 dp`）；分类数 `<= 3` 时均分等宽，分类数 `> 3` 时支持横向平滑滚动不换行 |
| 可视槽高与触控热区 | 可视凹槽高度 `34 dp`（目标带 `34 dp` 至 `36 dp`）；通过外层 `48 dp` 容器与垂直 `inset`（或 `TouchDelegate`）保证触控与焦点热区 `>= 48 dp` | 兼顾高密度首屏空间与防误触要求 |
| 选中态滑块 | 纯白实底圆角滑块（`@color/cb_inverse_surface`，圆角 `9 dp`）+ 粗体纯黑字（`@color/color_cb_inverse_text`） | 与首页选中胶囊同源反色语法，零蓝色残留 |
| 未选中态 | 透明底 + 柔和浅灰白常规字（`@color/cb_drawer_text_secondary`） | 依靠凹槽统一底色收束，不各自画边框或灰底块 |
| 焦点态（遥控器/键盘） | 未选中聚焦：凹槽内 `2 dp` 纯白圆角外轮廓；已选中聚焦：纯白滑块外圈叠 `2 dp` 纯白环加 `2 dp` 深色间隙 | 聚焦态与选中态清晰分离，严禁系统默认蓝高亮或蓝色水波纹 |

### 2.3 高密度频道行

单行频道采用「左侧色标条 + 主体单/双行信息 + 右侧直播红点」的紧凑结构，在 20:9 横屏（`393 dp` 高，扣除顶底悬浮边距 `28 dp`、手势条 `24 dp`、顶部分段槽 `44 dp` 后列表可视高约 `297 dp`）下目标一屏展示约 `6` 个双行频道；无 EPG 缓存时自动收紧为单行以容纳更多频道：

- **高度与间距**：
  - 有 EPG 双行态：行高约 `48 dp` 至 `50 dp`，行间距 `4 dp`（单槽占约 `52 dp`，一屏稳定展示约 `5.7` 至 `6` 行）；
  - 无 EPG 单行态：行高自动收紧至 `42 dp` 至 `44 dp`，主标题行垂直居中，行间距 `4 dp`；
  - 分组头（仅「全部」视图出现）：高度收紧至约 `26 dp`，弱化为 `11 sp` 至 `12 sp` 浅灰分组标签，避免打断扫台节奏。
- **最左侧频道色标条**：
  - 宽 `3 dp`（`@dimen/cb_drawer_accent_bar_width`）、高 `22 dp`（双行态可随内容延展至 `26 dp`）、全圆角（`1.5 dp` 半径）的竖向色条，贴近行内左侧；
  - 颜色直接读取 `paletteFor(channel.id, channel.name, categoryName).startColorArgb`，与首页双色渐变频道砖完全同源、确定性错色，不另行维护第二份色表。
- **第 1 行（台号 + 副名）**：
  - 调用 `ChannelTitlePolicy.splitStationAndSubtitle(channel.name)` 统一归一连字符并拆分台号与中文副名（解决 `CCTV-2财经`、`CCTV-4中文国际` 类粘连）；
  - 台号使用纯白粗体（`14 sp` `@dimen/stage_text_subtitle`，不启用会拉宽连字符的 `tnum`），与副名之间固定 `8 dp` 水平间距；副名使用次级浅灰白常规字（`13 sp` `@dimen/stage_text_body`），单行末尾省略；
  - 无台号前缀的频道（如 `湖南卫视`）主名占满可用宽度，副名视图 `GONE`。
- **第 2 行（内存 EPG 当前节目，条件渲染）**：
  - 仅同步读取内存 EPG 缓存（`CctvEpgRepository.resolveNow(epgId)`，零网络请求、零磁盘 I/O）；
  - 当返回 `CctvEpgResolution.Playing` 且节目标题非空时显示（`11 sp` `@dimen/stage_text_micro`，`@color/cb_drawer_text_tertiary`，单行末尾省略）；
  - 无缓存、跨夜空档、跳过 ID 或非 CCTV 频道时直接置 `View.GONE` 收拢为单行居中，严禁展示“暂无节目单”等占位文案，严禁在滑动绑定中触发异步拉取阻塞滚动。
- **状态矩阵与去冗余**：

| 状态 | 背景与描边 | 右侧指示 | 文字色阶 |
|---|---|---|---|
| `Normal` | 透明底 + 柔和浅白按压水波纹（`12 dp` 圆角掩码） | 无 | 台号 `@color/cb_drawer_text_normal`，副名/节目 `@color/cb_drawer_text_secondary` / `tertiary` |
| `Playing` | 圆角暗透高亮底（`12 dp` 至 `14 dp` 圆角，`@color/cb_drawer_playing_bg` + `1 dp` `@color/cb_drawer_playing_stroke`） | 仅保留 `6 dp` 直播红微圆点（`@color/cb_live_red`），彻底移除“播放中”文字标签 | 台号纯白粗体 `@color/cb_drawer_text_primary`，副名 `@color/cb_drawer_text_secondary` |
| `Focused` | 纯白实底反色圆角底（`@color/cb_inverse_surface`，`12 dp` 圆角） | 无 | 全行通过 `duplicateParentState="true"` 反转为纯黑与深灰字（`@color/cb_inverse_text` / `@color/cb_drawer_focus_subtitle`） |
| `Playing + Focused` | 纯白实底反色圆角底（`@color/cb_inverse_surface`，`12 dp` 圆角） | 保留右侧 `6 dp` 直播红微圆点（在纯白底上对比度清晰） | 与 `Focused` 一致，与普通播放态彻底区分 |

## 3. 架构复用与性能约束

### 3.1 既有纯函数与 Token 复用清单

| 复用资产 | 所在位置 | 复用方式 |
|---|---|---|
| `paletteFor(channelId, displayName, category)` | `util/ChannelCardPalette.kt` | 读取返回 `ChannelCardPalette.startColorArgb` 作为行左侧 `3 dp` 色标条主色；分类名随 `ChannelDrawerRow.ChannelItem` 透传 |
| `ChannelTitlePolicy.normalizeHyphen` 与 `splitStationAndSubtitle` | `util/ChannelTitlePolicy.kt` | 统一清洗全角/破折号并拆分台号与中文副名，保证与首页砖块台号口径一致 |
| `CctvEpgRepository.resolveNow` | `data/cctv/CctvEpgRepository.kt` | 通过只读闭包 `(Channel) -> String?` 同步读取内存快照；`MobilePlayerChromeController` 提供默认解析器以保证 `CctvWebPlayerActivity` 零改动 |
| 既有 `cb_*` 颜色与尺寸 Token | `res/values/colors.xml`、`res/values/dimens.xml` | 直接复用 `cb_inverse_surface`、`cb_inverse_text`、`cb_live_red`、`cb_focus_outline`、`cb_drawer_playing_bg`、`cb_drawer_playing_stroke`、`cb_drawer_text_*`、`stage_radius_md`、`stage_stroke_thin`、`stage_text_*` |

### 3.2 拟新增语义 Token 草案

全部视觉数值收敛到 `colors.xml` 与 `dimens.xml`，触碰布局 XML 严格遵守 **0 硬编码 hex** 与 **0 硬编码 `sp`**：

| 资源文件 | 拟新增 Token | 提案值 | 职责 |
|---|---|---|---|
| `colors.xml` | `cb_drawer_float_bg_start` / `cb_drawer_float_bg_end` | `#CC0B0C0F` / `#DB0B0C0F` | 悬浮暗玻璃底板左缘（80%）至主体（86%）水平渐变 |
| `colors.xml` | `cb_drawer_float_rim_top` / `cb_drawer_float_rim_bottom` | `#29FFFFFF` / `#0AFFFFFF` | 悬浮卡片 `1 dp` 顶部垂直衰减微高光边 |
| `colors.xml` | `cb_drawer_segment_track` | `#CC161619` | 顶部分段控制器统一深炭凹槽底色 |
| `dimens.xml` | `cb_drawer_float_margin` | `14 dp` | 悬浮面板距屏幕顶、右、底三边的基础呼吸边距 |
| `dimens.xml` | `cb_drawer_panel_corner_radius` | `20 dp` | 悬浮暗玻璃面板外圆角 |
| `dimens.xml` | `cb_drawer_panel_min_width` / `cb_drawer_panel_max_width` | `264 dp` / `328 dp` | 横屏悬浮宽度安全钳制范围 |
| `dimens.xml` | `cb_drawer_segment_height` | `34 dp` | 分段控制器可视凹槽高度（外层热区维持 `>= 48 dp`） |
| `dimens.xml` | `cb_drawer_segment_radius` | `12 dp` | 分段凹槽外圆角（内滑块圆角 `9 dp`） |
| `dimens.xml` | `cb_drawer_accent_bar_width` | `3 dp` | 频道行左侧色标条宽度 |
| `dimens.xml` | `cb_drawer_row_single_min_height` / `cb_drawer_row_double_min_height` | `42 dp` / `48 dp` | 无 EPG 单行态与有 EPG 双行态最小行高 |

### 3.3 绘制对象复用与零逐帧分配约束

- **悬浮容器背景**：`FloatingDrawerSurfaceDrawable` 在 `MobilePlayerChromeController` 初始化时创建一次；`LinearGradient` 仅在 `onBoundsChange` 尺寸变化时重建，`draw()` 期间零 `Paint` / `RectF` / `Shader` 分配。
- **列表项左侧色标条**：在 `ChannelDrawerAdapter.ChannelViewHolder` 初始化时创建一次复用 `GradientDrawable`（设定 `shape = RECTANGLE` 与 `cornerRadius`），`bind()` 仅调用 `setColor(palette.startColorArgb)` 原地变色，禁止在 `onBindViewHolder` 中 `new GradientDrawable`。
- **列表性能**：保持 `chrome_drawer_list.itemAnimator = null`，滚动时不触发额外测量抖动；内存 EPG 查询仅做 `Map` 内存读取与时间二分，单行绑定耗时控制在亚毫秒级。

## 4. 交互状态机与互斥规则

### 4.1 展开与收起动效

- **展开**：遮罩 `chrome_drawer_scrim` 淡入（`alpha: 0 -> 1`），悬浮面板 `chrome_drawer_panel` 从右侧平滑入场（`translationX: panelWidth + floatMargin + safeRight -> 0`，叠加轻度 `alpha: 0 -> 1`，时长沿用 `MobilePlayerChromePolicy.DRAWER_ANIM_MS = 220 ms`），避免贴边硬切。
- **收起**：反向平滑退场并在 `withEndAction` 将视图置 `View.GONE` 且复位 `translationX = 0f`、`alpha = 1f`，避免透明残留拦截点击。
- **打开即定位**：每次展开或切换分段后，调用 `scrollDrawerToCurrentChannel()` 将当前播放项定位到列表可视区，并同步刷新上下滚动渐隐指示。

### 4.2 互斥逻辑与返回键层级

```mermaid
flowchart TD
    A["用户按下返回键"] --> B{"是否锁屏?"}
    B -- "是" --> C["BLOCKED_BY_LOCK: 闪现解锁按钮与提示"]
    B -- "否" --> D{"换台侧边栏是否展开?"}
    D -- "是" --> E["CLOSE_DRAWER: 收起侧边栏并恢复控制条与焦点"]
    D -- "否" --> F{"EPG 节目单抽屉或底部信息条是否展开?"}
    F -- "是" --> G["CLOSE_EPG_GUIDE: 收起 EPG"]
    F -- "否" --> H{"更多面板是否展开?"}
    H -- "是" --> I["CLOSE_MORE_PANEL: 收起更多面板"]
    H -- "否" --> J["PASS_THROUGH: 退出播放页"]
```

- **与播控浮层互斥**：展开换台侧边栏时，取消 `autoHideControlsRunnable`，立即隐藏 EPG 底部信息条、今日节目单抽屉 `chrome_epg_drawer_panel` 与「更多」面板 `chrome_more_panel`，淡出顶栏、底栏与锁屏按钮；锁屏态与画中画态禁止展开侧边栏。
- **与调试浮层关系**：Debug 性能浮窗 `PerfDebugHud` 固定在屏幕左上角（`Gravity.TOP or Gravity.START`），与右侧悬浮换台侧边栏在横屏下天然无重叠，且 `app/src/debug/` 保持零改动。
- **点击空白区收起**：点击悬浮卡片左侧及四周的 `chrome_drawer_scrim` 空白区即收起侧边栏；点击悬浮卡片内部非按钮空白处消费事件，不穿透至底层播放器手势层。
- **焦点归还**：经返回键收起侧边栏时，焦点归还至底栏选台入口 `chrome_channels`，避免焦点丢失到根容器。

## 5. 待确认项清单

以下两项涉及用户可见交互与分类数据范围，编码前须评审拍板：

1. **`[待确认]` 点选新频道后的面板行为**：
   - 现网行为：`MobileNativePlayerActivity.onChannelPickedFromDrawer` 切台后立即调用 `closeDrawer()`；`CctvWebPlayerActivity.handleChannelPicked` 在同引擎切换时调用 `chrome.dismissAllImmediately()`，跨引擎切台会重建/切换目标 Activity。
   - **选项 A（推荐，与现网双引擎一致）**：点击频道后立即切台并自动收起侧边栏，聚焦全屏直播画面，且同引擎与跨引擎行为完全统一。
   - **选项 B**：同引擎内点击频道后保持侧边栏打开便于连续扫台（仅在点空白区或按返回键时收起）；但跨引擎切换（原生 Media3 与 CCTV WebView 互切）仍会因页面切换而收起，存在双引擎行为差异。
2. **`[待确认]` 顶部分段控制器的分类项范围**：
   - 现网行为：`ChannelDrawerModel.buildFilterChips` 按 `ChannelCategoryPolicy.merge` 输出「全部 / 央视 / 卫视·芒果」（及非空「其他」），当前**不包含「收藏」**；而手机首页分类条包含「收藏」。
   - **选项 A（固定 3 项，紧贴分段槽极简形态）**：保持现网「全部 / 央视 / 卫视·芒果」三项等宽分段，槽内无横向拥挤，零滚动。
   - **选项 B（纳入「收藏」）**：在「全部」后插入「收藏」形成 4 项（与首页分类口径对齐；无收藏时展示空态引导或仅在存在收藏频道时动态显示）。

## 6. 验收标准与验证门禁

### 6.1 自动化验收标准（纯 JVM 守卫与静态扫描）

| 编号 | 验收条款 | 验证方式 |
|---|---|---|
| AC-1 | 本次触碰的全部布局 XML 保持 **0 硬编码 hex** 与 **0 硬编码 `sp`** | `rg -n '#[0-9a-fA-F]{3,8}\|android:textSize="[0-9.]+sp"' <触碰布局>` 返回 `0` 命中，并写入守卫单测 |
| AC-2 | 抽屉相关布局、Drawable 与 Color 选择器 **0 蓝系残留**（无旧蓝 Token、无 `holo_blue`、无蓝系 `progressTint` / 水波纹） | `rg` 扫描 + `MobilePlayerChromeHudPolicyTest` 守卫断言 |
| AC-3 | 悬浮容器圆角外侧 **0 深灰直角残留**：背景使用 `FloatingDrawerSurfaceDrawable` 的 `drawRoundRect(..., Paint.Style.STROKE)` 顶部微高光且 `PixelFormat.TRANSLUCENT`，无未设圆角的底层矩形 | 源码守卫单测断言 `drawRoundRect`、无 `drawRect` 越界与 `clipToOutline` 配置 |
| AC-4 | 频道行台号与副名无粘连且连字符紧凑：`CCTV-2财经`、`CCTV-4中文国际`、`CCTV - 13 新闻` 稳定拆分为主台号与副名，静态台号不启 `tnum` | `ChannelTitlePolicyTest` 纯 JVM 单测覆盖全部样例与无副名频道 |
| AC-5 | 左侧 `3 dp` 色标条与首页频道砖同源错色：直接复用 `paletteFor(channel.id, channel.name, categoryName).startColorArgb`，ViewHolder 复用绘制对象不逐次 `new` | 守卫单测断言 `ChannelDrawerAdapter` 引用 `paletteFor` 且不硬编码色表 |
| AC-6 | 无 EPG 缓存自动收拢为单行居中：内存快照无正在播节目时第 2 行直接 `View.GONE`，不出现占位文案且零网络调用 | 纯 JVM 策略单测 + 源码守卫断言仅调用 `resolveNow` |
| AC-7 | 正在播放态已移除“播放中”文字标签，仅保留精致暗透圆角底与 `@color/cb_live_red` 微圆点 | 布局守卫单测断言 `item_mobile_player_drawer_channel.xml` 不再引用 `@string/player_drawer_playing` |
| AC-8 | 横竖屏宽度与 `WindowInsets` 避让纯函数边界正确：横屏落于 `30%` 至 `34%` 钳制区间 `[264 dp, 328 dp]`，竖屏不溢出可用视口，外边距幂等叠加安全区不累加 | `MobilePlayerChromeHudPolicyTest` 覆盖横屏 20:9、窄竖屏、非对称挖孔与非法视口 |
| AC-9 | 禁止触碰路径（`media/`、`webplayer/`、`CctvWebPlayerActivity.kt`、`app/src/debug/`、TV 抽屉）diff 为 `0` 文件 | `git diff --name-only` 静态校验 |
| AC-10 | 全量构建与单元测试零错误、零失败、零跳过 | 仓库内临时 `.gradle-home` / `.android-home` 执行 `./gradlew assembleDebug testDebugUnitTest --rerun-tasks --console=plain --no-daemon`，跑完清理临时目录 |

### 6.2 真机必验核对清单

纯 JVM 单测无法覆盖真实光影合成、手势触摸与硬件挖孔，代码落地后必须在真机完成以下核对：

1. **横屏 20:9 悬浮形态与比例**：打开换台侧边栏后，面板明显脱离顶、右、底三边（四周留白均匀，避开横向挖孔与底部手势条），右侧宽度约占三分之一，左侧直播画面清晰通透；放大检视 20 dp 四角外侧无任何 90 度深灰直角残留。
2. **亮/暗画面对比度**：在纯白亮画面与纯黑暗画面下，80% 至 86% 深炭暗玻璃底板上的白色台号、次级浅灰副名、EPG 节目名与分段槽选中滑块均清晰可读，顶部微高光边柔和不刺眼。
3. **顶部分段控制器手感**：单手点击「全部 / 央视 / 卫视·芒果」无误触，选中态纯白滑块黑字与未选中态透明底灰白字区分清晰，切换无闪烁。
4. **高密度列表与双/单行降级**：有 EPG 缓存的央视台一屏约显示 6 行（左侧 3 dp 彩色竖条错色明显、台号与副名间距舒适、下方显示当前节目）；切到无 EPG 的卫视台时自动收紧为单行居中，无空行与占位字。
5. **状态层级与互斥**：当前播放项呈暗透高亮底加右侧克制红点（无“播放中”文字）；展开侧边栏时底栏/顶栏/EPG 面板自动隐藏，点左侧空白遮罩或按系统返回键均优先收起侧边栏再退出播放页；竖屏下宽度适中且左侧留有收起热区。

## 7. 参考索引

- 视觉体系总纲：[Cinematic Broadcast 双端视觉重设计提案]({{< relref "/docs/design/cinematic-broadcast-ui-redesign" >}})
- 现行组件基线：[界面视觉与组件基线]({{< relref "/docs/develop/ui/design-system" >}})
- 播放页路由与交互：[双端分流与交互路由]({{< relref "/docs/develop/ui/routing-and-input" >}})
- 手机端 EPG 接线：[手机端节目单界面]({{< relref "/docs/develop/ui/epg-mobile" >}})
- 测试与真机门禁：[测试体系与真机回归]({{< relref "/docs/develop/testing" >}})
