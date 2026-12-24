---
title: TV 端双色渐变砖与播放器去蓝换肤设计规范（Phase 4A）
linkTitle: TV 首页与播放器去蓝换肤规范
description: Phase 4A 的只读审计基线、人工评审决议、TV 端蓝系残留台账、首页频道砖与左侧导航轨四态、播放器覆盖层去蓝 Token 映射、跨端隔离与绘制复用约束，以及自动化与真机验收标准
weight: 27
params:
  doc_status: archived
---

> [!NOTE] 已归档
> 本文为 TV Phase 4A 换肤与审计评审记录，仅作历史参考；现行界面契约以 `develop/ui/` 文档为准。

> [!NOTE] 状态：已落地并完成验收
> 本文记录 Phase 4A 的审计结论、六项人工评审决议与落地规格。[界面视觉与组件基线]({{< relref "/docs/develop/ui/design-system" >}})描述现行实现；本文保留决策依据与验收口径。

## 1. 背景、蓝系残留台账与 Zero-Diff 边界

### 1.1 审计范围与现网文件映射

Phase 4A 只处理电视端视觉：首页频道砖、左侧分类导航轨与播放器覆盖层。目标是把语义控件色从科技蓝收敛到黑、炭灰与白，直播红只承担播放状态，频道砖的双色渐变作为内容身份色独立存在。

以下是改前只读审计冻结的文件与符号定位快照，仅用于评审对照；正文按文档规范只引用类名与资源名。

```text
# TV 入口、首页与播放器 Kotlin
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:121-127   Leanback brandColor / searchColor 设置与去蓝绑定
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:136-146   行容器 clipChildren / clipToPadding 防缩放裁切
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:506-554   TvActionCardPresenter 搜索、刷新、检查更新辅助卡
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:559-600   TvActionCardDrawable 自绘图标与中性色拆通道
app/src/main/java/com/livetv/android/ui/ChannelCardPresenter.kt:42-164  ViewHolder 绘制对象、onBind、四态切换与焦点缩放
app/src/main/java/com/livetv/android/ui/ChannelCardPresenter.kt:177-331  ChannelCardArtDrawable 渐变、微高光、台号与播放点绘制
app/src/main/java/com/livetv/android/ui/tv/TvPlayerActivity.kt:139-184   Overscan 与抽屉边距合成
app/src/main/java/com/livetv/android/ui/tv/TvPlayerActivity.kt:727-782   错误卡焦点归还、切台防抖与切台 OSD
app/src/main/java/com/livetv/android/ui/tv/TvPlayerActivity.kt:977-1027  抽屉定位、请求焦点与播放器焦点归还
app/src/main/java/com/livetv/android/ui/tv/TvUpdateDialog.kt:100-194     升级弹窗焦点请求与 nextFocus 链重建
app/src/main/java/com/livetv/android/ui/player/NativePlayerHostActivity.kt:593-696  共享宿主、抽屉装配与端侧 hook

# 跨端共享与策略
app/src/main/java/com/livetv/android/ui/shared/ChannelDrawerAdapter.kt:24-29,46-89,120-154  mobileStyle=false 的 TV 分支与绑定
app/src/main/java/com/livetv/android/ui/shared/ChannelDrawerModel.kt:39-133                 双端共用的 buildRows 与手机专属 buildFilterChips
app/src/main/java/com/livetv/android/util/ChannelCardPalette.kt:193-208                     paletteFor 与 resolveGroup 优先级
app/src/main/java/com/livetv/android/util/ChannelTitlePolicy.kt:35-83                       normalizeHyphen 与 splitStationAndSubtitle
app/src/main/java/com/livetv/android/util/TvZapDebouncePolicy.kt:18,63,69                   300ms 切台防抖阈值与提交判定
app/src/main/java/com/livetv/android/util/FocusRestorePolicy.kt:36                          弹窗关闭后的焦点归还守卫
app/src/main/java/com/livetv/android/data/cctv/CctvEpgRepository.kt:41-42                   resolveNow 入口
app/src/main/java/com/livetv/android/domain/epg/CctvEpgSchedule.kt:57                        resolveNow 纯函数

# TV 与共享布局
app/src/main/res/layout/activity_main.xml:1-5                    TV 首页 Fragment 容器
app/src/main/res/layout/activity_player.xml:32-68,119-178        播放器信息条、广告徽章、加载态与切台 OSD
app/src/main/res/layout/activity_player.xml:185-249,268-332      EPG 条、面板与等宽时间
app/src/main/res/layout/activity_player.xml:365-433              错误卡与两个可聚焦按钮
app/src/main/res/layout/activity_player.xml:446-510              换台抽屉、遮罩、标题与列表
app/src/main/res/layout/item_player_drawer_channel.xml:1-56      抽屉频道行、状态圆点与文字选择器
app/src/main/res/layout/item_player_drawer_header.xml:1-12       抽屉分组头
app/src/main/res/layout/view_tv_epg_card.xml:1-54                TV 节目卡、进度与 tnum
app/src/main/res/layout/dialog_tv_update.xml:1-121               升级弹窗、进度条与 nextFocus 链

# TV 与共享 Drawable、Color、Theme
app/src/main/res/drawable/bg_tv_card_normal.xml:1-4               频道卡常态
app/src/main/res/drawable/bg_tv_card_focused.xml:1-4              频道卡聚焦态
app/src/main/res/drawable/bg_tv_card_playing.xml:1-4             频道卡上次播放态
app/src/main/res/drawable/bg_tv_card_playing_focused.xml:1-4     频道卡上次播放且聚焦态
app/src/main/res/drawable/bg_tv_action_button.xml:1-23            TV 按钮三态
app/src/main/res/drawable/bg_tv_epg_card.xml:1-6                  EPG 卡常态
app/src/main/res/drawable/bg_tv_epg_card_focused.xml:1-6          EPG 卡聚焦态
app/src/main/res/drawable/bg_player_drawer.xml:1-4                抽屉底板
app/src/main/res/drawable/bg_player_drawer_item.xml:1-38         抽屉行四态选择器
app/src/main/res/drawable/bg_player_drawer_playing_dot.xml:1-5    直播红点
app/src/main/res/color/tv_action_button_text.xml:1-6             TV 按钮文字状态色
app/src/main/res/color/color_cb_drawer_item_text.xml:1-5         抽屉行文字状态色
app/src/main/res/values/colors.xml:122-145                       TV 兼容 Token 与 Phase 4A 语义 Token
app/src/main/res/values/colors.xml:195-256                       cb_* 语义层、双色渐变端点与微高光
app/src/main/res/values/dimens.xml:9-17,39-40,93-96              Overscan、焦点、字阶与缩放参数
app/src/main/res/values/themes.xml:4-17,57-66                    Leanback 根主题与 TV 播放器主题

# 纯 JVM 单测与守卫
app/src/test/java/com/livetv/android/util/TvThemeGuardTest.kt:24-165  TV 布局硬编码、旧蓝 Token、卡片绘制、抽屉与弹窗守卫
app/src/test/java/com/livetv/android/util/TvZapDebouncePolicyTest.kt   300ms 防抖
app/src/test/java/com/livetv/android/util/TvUpdateFocusPolicyTest.kt   升级弹窗焦点顺序与边界
app/src/test/java/com/livetv/android/util/ChannelCardPaletteTest.kt    双色渐变映射与频道身份
app/src/test/java/com/livetv/android/util/ChannelTitlePolicyTest.kt    连字符与副标题拆分
app/src/test/java/com/livetv/android/ui/shared/ChannelDrawerModelTest.kt  双端共用模型
```

TV 布局只覆盖上述文件，`res/values/` 下没有 `styles.xml`，电视端样式全部落在 `themes.xml`。手机专属包、手机专属布局以及 CCTV WebView 播放页不属于本范围。

### 1.2 控件语义蓝系残留完整台账

台账区分三类：TV 可见的蓝系来源、已指向中性 Token 但需防止回退的入口、明确豁免或属于手机端与品牌资产的蓝。第六类“豁免”不属于待编码项，但必须在自动化门禁中显式放行。

```text
# TV 可见的蓝系来源
app/src/main/res/values/colors.xml:74          stage_drawer_playing_accent -> palette_accent_light，抽屉播放标注蓝
app/src/main/res/values/colors.xml:71-72       stage_drawer_item_selected / stage_drawer_item_selected_stroke 蓝底蓝边
app/src/main/res/values/colors.xml:65-66       stage_accent_soft / stage_accent_outline 蓝透明底与蓝描边
app/src/main/res/values/colors.xml:54          stage_accent -> palette_accent，语义层蓝源
app/src/main/res/drawable/bg_player_circle_button.xml:8,11  #4D3B82F6 填充 + mobile_accent 描边
app/src/main/res/layout/activity_player.xml:57 stage_accent_gold 广告徽章（金色，非蓝，属离调待确认项）

# 已指向中性 Token 的系统默认蓝入口
app/src/main/res/values/themes.xml:11          colorAccent -> tv_accent，现解析为 cb_focus_outline 白
app/src/main/res/values/themes.xml:12-13        colorControlActivated / colorControlNormal -> 进度白与暗轨
app/src/main/res/values/themes.xml:15-16        defaultBrandColor / defaultSearchColor -> 抽屉选中面与卡片面
app/src/main/res/values/themes.xml:61-65        TV 播放器主题 colorAccent、colorControl* -> tv_canvas 与进度 Token
app/src/main/res/layout/activity_player.xml:84 indeterminateTint -> tv_progress_fill，加载旋转已中性

# 手机端与品牌资产蓝，禁止改动
app/src/main/res/values/themes.xml:28,54        mobile_accent 手机主题
app/src/main/res/drawable/app_banner.xml:21,33,35  启动 Banner 深蓝渐变与蓝高光
app/src/main/res/values/colors.xml:7             palette_brand_blue 基础色板
app/src/main/res/values/colors.xml:13-14         palette_accent / palette_accent_light 基础色板
app/src/main/res/values/colors.xml:41-42,44      palette_accent_1f / palette_accent_59 / palette_badge_2 基础色板
app/src/main/res/values/colors.xml:208           cb_drawer_text_normal 为白透明，非蓝源，保留

# 内容身份色豁免
app/src/main/java/com/livetv/android/util/ChannelCardPalette.kt:81,93  INDIGO_BLUE / SLATE_BLUE 语义分组名
app/src/main/java/com/livetv/android/util/ChannelCardPalette.kt:100,112 分组渐变端点中的蓝调内容色
app/src/main/java/com/livetv/android/util/ChannelCardPalette.kt:119,143,177 频道 ID 与关键词到分组的映射

# 中性但易误判为蓝源的调用
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:572,576  Color.argb 从中性 accentColor 拆通道生成 alpha
```

`bg_player_circle_button.xml` 经引用核查只被手机播放控件使用，TV 布局中命中数为零；本文不修改该文件与手机主题。`TvThemeGuardTest` 的旧蓝 Token 名单覆盖语义层蓝、`holo_blue` 与 `progressTint` / `thumbTint` 等系统默认蓝入口，TV 可见资源对这些 Token 的命中必须为零。

### 1.3 旧蓝 Token 引用面与 Token 隔离策略

全局只读核查确认：旧蓝 Token 的业务使用集中在手机端与手机专属资源，TV 端只剩广告徽章一处。手机抽屉测试还要求保留 `stage_drawer_playing_accent` 的定义入口。

```text
app/src/main/res/values/colors.xml:54,55,65,66,71,72,74,97,102,103,105  蓝 Token 定义与手机兼容名引用
app/src/main/res/layout/activity_player.xml:57               TV 端广告徽章使用 stage_accent_gold
app/src/main/res/layout/view_mobile_player_chrome.xml:70      手机端收藏文字使用 stage_accent_gold
app/src/main/res/drawable/bg_player_error_primary_button.xml:12 手机错误主按钮焦点框使用 stage_accent
app/src/main/res/drawable/bg_mobile_epg_progress_fill.xml:3   手机 EPG 进度使用 stage_accent
app/src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt:753  手机收藏态使用 stage_accent_gold
app/src/test/java/com/livetv/android/webplayer/CctvWebPrototypeGuardTest.kt:423-424  手机抽屉守卫要求 stage_drawer_playing_accent 入口存在
app/src/test/java/com/livetv/android/util/TvThemeGuardTest.kt:127  TV 守卫禁止 TV 资源引用 stage_accent
app/src/test/java/com/livetv/android/ui/mobile/MobilePlayerChromeHudPolicyTest.kt:559  手机守卫禁止手机资源引用 stage_accent
```

编码阶段只替换 TV 端引用，改指独立的中性 `tv_*` / `cb_*` Token；不原地篡改 `stage_*` 定义、`palette_*` 基础色或 `mobile_*` 兼容名。手机端与非 TV 页面继续沿用原色值，已验收的手机配色契约保持不变。

| 旧蓝来源 | 语义归属 | 目标 Token 与处理 |
|---|---|---|
| `stage_drawer_item_selected` / `stage_drawer_item_selected_stroke` | 抽屉选中态 | `tv_drawer_selected_surface` 与 `tv_focus_outline`，选中不再用蓝底蓝边 |
| `stage_drawer_playing_accent` / `palette_accent_light` | 正在播放标注 | `tv_drawer_playing_text` 配合 `tv_live_dot` 红点 |
| `stage_accent_soft` / `stage_accent_outline` | 辅助卡与按钮底 | `tv_action_normal` / `tv_canvas` 与 2 dp 白色焦点轮廓 |
| Leanback `defaultBrandColor` / `defaultSearchColor` | 左侧导航轨与搜索 | `tv_drawer_selected_surface` 与 `tv_card_surface`，保持中性 |
| `colorAccent` / `colorControlActivated` / `indeterminateTint` | 系统控件默认蓝 | `tv_accent`（白）、`tv_progress_fill`、`tv_progress_track` |
| `stage_accent_gold` 广告徽章 | 离调暖色 | TV 引用改为 `tv_text_primary` 中性白；手机端引用与 Token 定义不动 |
| `ChannelCardPalette` 蓝调分组 | 频道内容身份 | 原样复用 `paletteFor`，不进入语义蓝门禁 |

### 1.4 Zero-Diff 禁止触碰路径

以下路径与逻辑在 Phase 4A 全程零改动，自动化门禁按 `git diff --name-only HEAD`、未跟踪文件清单与 `git status --short` 三重核对，禁止路径及其未跟踪文件的命中数都必须为零。编码阶段允许修改首页频道砖与分类轨相关实现，但不得触碰下列任何路径或文件；这与“首页与播放器视觉换肤”并不矛盾，零改动约束只针对跨端共享与交互不变量。

```text
app/src/main/java/com/livetv/android/ui/mobile/       手机首页与播放器控制器
app/src/main/res/layout/activity_mobile_main.xml      手机首页
app/src/main/res/layout/view_mobile_player_chrome.xml 手机播放器覆盖层
app/src/main/res/layout/item_mobile_*.xml             手机频道行与分组头
app/src/main/res/drawable/bg_mobile_*.xml             手机专属背景与按钮
app/src/main/res/color/mobile_*.xml                   手机专属状态色
app/src/main/java/com/livetv/android/media/           播放内核
app/src/main/java/com/livetv/android/webplayer/       含 CctvWebPlayerActivity.kt
app/src/debug/                                        调试浮窗
app/src/main/java/com/livetv/android/ui/tv/TvPlayerActivity.kt  播放路由与切台状态机
app/src/main/java/com/livetv/android/ui/player/NativePlayerHostActivity.kt  共享播放宿主
```

TV 端播放路由、300 ms 切台防抖状态机与切台 OSD、返回键关闭层级、焦点记忆与弹窗关闭后的焦点归还守卫均以现网行为为准。视觉换肤不新增、删除或改写 `nextFocus*` 链路、`requestFocus` 调用点、`isFocusable` 设置与 `clipToPadding` 之外的布局交互属性。

Git 零改动门禁按下列三条命令逐项核对，三条输出中第 1.4 节禁止路径及其未跟踪文件的命中数都必须为零；首页频道砖与分类轨相关文件的改动不属于门禁失败：

```bash
git -c safe.directory="$(pwd)" diff --name-only HEAD
git -c safe.directory="$(pwd)" ls-files --others --exclude-standard
git -c safe.directory="$(pwd)" status --short
```

## 2. TV 首页视觉与 D-Pad 四态规范

### 2.1 画布、安全区与左侧导航轨

首页画布使用纯黑 `@color/cb_canvas`，经 `tv_canvas` 兼容名引用；所有内容位置遵守 `@dimen/tv_overscan_horizontal`（48 dp）与 `@dimen/tv_overscan_vertical`（27 dp）的 5% 安全区。Leanback 根主题的品牌色与搜索色写入 `tv_drawer_selected_surface` 与 `tv_card_surface`，不写蓝色字面量，也不从手机端 Token 取值。

| 左侧分类轨状态 | 目标视觉 | Token |
|---|---|---|
| 普通未选中 | 浅灰字、无底 | `tv_drawer_playing_text` 的次级透明档 |
| 选中但失焦 | 低饱和炭灰透底、纯白字 | `tv_drawer_selected_surface`、`tv_drawer_playing_text` |
| 焦点 | 纯白实底黑字反色胶囊 | `tv_drawer_focus_surface`、`tv_drawer_focus_text` |

搜索、刷新与设置辅助控件与分类轨共用同一套状态色；辅助卡图标用中性 `tv_action_focused` 拆通道生成透明度，不产生蓝色水波纹或蓝色选中底。分类轨与辅助控件只使用上表三态，焦点态全轨统一为纯白反色胶囊，不使用第二套外轮廓语言。

现网左侧分类轨使用 Leanback 默认 `RowHeaderPresenter`，没有自定义分类项 Presenter，也没有 `headersSupportFragment` 或 `setHeaderPresenterSelector` 调用。落地三态需要在首页 Fragment 中新增轻量 `RowHeaderPresenter` 子类，并通过 `setHeaderPresenterSelector` 挂到分类轨；`onCreateViewHolder` 一次分配背景画刷、圆角矩形与文字画笔，`onBindViewHolder` 只按聚焦与选中状态更新颜色和文字，不再逐帧分配绘制对象。

```text
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:17-28   Leanback 导入区，补 RowHeaderPresenter / PresenterSelector
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:89-103   onCreate 调用顺序，PresenterSelector 在 setupUi 后、loadRows 前装配
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:121-127   setupUi 的 headersState 与 brandColor 设置点
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:136-150   ListRowPresenter 与 rowsAdapter 创建点
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:204-212   adapter 赋值与 restoreFocus 调用点
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:264-306   restoreFocus / rowHeaderName / restoreChildSelection 焦点恢复链
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:314-329   setupEventListeners 的选中与点击回调
```

`nextFocus` 零回归边界：不改写 `restoreFocus`、`rowHeaderName`、`restoreChildSelection` 与 `setupEventListeners` 的任何调用与查询逻辑；自定义 Presenter 只负责分类头视图的绘制与状态色，不设置 `nextFocus*`、`requestFocus`、`isFocusable` 或 `OnFocusChangeListener`，不改变 `getRowsSupportFragment()` 与行内 `gridView.setSelectedPosition()` 的焦点归还路径。

### 2.2 频道砖几何、渐变与微高光

频道砖按 16:9 比例在 10 英尺客厅视距排版，卡片基准尺寸沿用现网 313 dp × 176 dp。唯一色源是 `ChannelCardPalette.paletteFor(channelId, displayName, category)`，按稳定编号、显示名、分类、默认色板的固定优先级返回双色端点；编码阶段不得新建第二套逐频道色表，也不得改动该策略与手机配色契约。

微高光从卡片顶部约 14% 白衰减到底部约 2% 白，采用 `Paint.Style.STROKE` 加垂直 `LinearGradient` 的 `drawRoundRect` 沿圆角内缘绘制，`PixelFormat.TRANSLUCENT`，根容器背景透明。禁止用 `canvas.drawRect` 或实心矩形覆盖卡片顶部，避免四角出现 90° 深灰直角。高光端点颜色引用 `tv_card_glint_top` 与 `tv_card_glint_bottom`，高度引用 `tv_card_glint_height`，不出现硬编码 hex。

补核结论：现网绘制结构已满足无灰角要求，编码阶段保留该结构，不引入实心覆盖层，也不重新启用 Leanback 阴影。

```text
app/src/main/java/com/livetv/android/ui/ChannelCardPresenter.kt:190-219  构造期分配色值数组、Paint 与 RectF
app/src/main/java/com/livetv/android/ui/ChannelCardPresenter.kt:238-250  onBind 原地更新渐变端点
app/src/main/java/com/livetv/android/ui/ChannelCardPresenter.kt:253-277  onBoundsChange 重建 Shader
app/src/main/java/com/livetv/android/ui/ChannelCardPresenter.kt:280-287  STROKE + drawRoundRect 微高光
app/src/main/java/com/livetv/android/ui/ChannelCardPresenter.kt:330       getOpacity 返回 PixelFormat.TRANSLUCENT
app/src/main/res/drawable/bg_tv_card_normal.xml:4,6                     透明 solid + 圆角描边
app/src/main/res/drawable/bg_tv_card_focused.xml:4,6                    透明 solid + 圆角描边
app/src/main/res/drawable/bg_tv_card_playing.xml:4,6                    透明 solid + 圆角描边
app/src/main/res/drawable/bg_tv_card_playing_focused.xml:6,10-25         透明层 + 圆角描边
app/src/main/java/com/livetv/android/ui/MainBrowseFragment.kt:136-148   行容器 clipChildren / clipToPadding false 与 shadowEnabled=false
```

标题拆分复用 `ChannelTitlePolicy.normalizeHyphen` 与 `splitStationAndSubtitle`，输出紧凑 `CCTV-1`、`CCTV-13` 形式的台号与次级副名。主台号左下左对齐、大号粗体、不启用 `tnum`；副标题柔和白、与台号错层，字号走 `cb_tv_text_channel_number`、`cb_tv_text_program_title`、`cb_tv_text_subtitle` 与 `cb_tv_text_program_time` 语义 Token。台号使用静态等宽之外的排版，避免把数字字形差异误当成播放状态。

### 2.3 四态与焦点防裁切

| 状态 | 视觉 | 触发来源 |
|---|---|---|
| Normal | 双色渐变砖、微高光、中性描边 | 默认绑定 |
| Playing or Last Played | 右上克制红色微圆点，其余保持常态 | `lastPlayedChannelId` 模型字段 |
| Focused | 3 dp 纯白高对比外轮廓，`tv_card_focus_scale` 固定 1.05 抬升 | `OnFocusChangeListener` 与绑定阶段同步 |
| Playing + Focused | 红点与白色焦点轮廓叠加，播放点不夺取焦点语义 | 两个独立状态源同时成立 |

卡片焦点宽度固定为 3 dp，由新增的 TV 专用 `@dimen/tv_card_focus_stroke_width` 承载，白色仍用 `tv_focus_outline`；通用 `tv_focus_stroke_width` 与 `stage_focus_stroke_width` 保持 2 dp，只供 EPG 卡与抽屉等控件使用，不改其解析值。缩放系数固定引用 `tv_card_focus_scale` 的 1.05，不上调至 1.08；缩放动画沿用 120 ms 时长与 `AccelerateDecelerateInterpolator`。四态资源切换只改背景与圆点可见性，不改 `nextFocus*`、`requestFocus`、切台路由与焦点回调。

3 dp 描边画在卡片边界内，不向卡片 View 自身增加内缩 padding，避免卡片内容被挤小、卡距被拉倍。卡片父容器和列表容器保持 `clipChildren="false"` 与 `clipToPadding="false"`，现网已在卡片视图与行容器、网格视图上设置。1.05 倍缩放的单边溢出量约为 `(313 dp × 0.05) / 2 ≈ 7.8 dp`、`(176 dp × 0.05) / 2 ≈ 4.4 dp`，由外层列表容器与 48 dp / 27 dp Overscan 安全区承接；编码时核实顶部与左边缘无裁切即可。

`onUnbindViewHolder` 保持现网清引用动作：取消进行中的缩放动画、恢复缩放系数、清空图标与图片引用；焦点归还与上次播放刷新逻辑原样保留，列表只重绑旧项与新项，不重建 Adapter。

## 3. TV 播放器覆盖层全面去蓝换肤规范

### 3.1 状态优先级通则

覆盖层四态统一为 Normal、Playing、Focused、Playing + Focused，焦点优先于播放。现网抽屉行把 `isCurrent` 映射为 `isSelected`，所以播放态在状态选择器中就是 `state_selected=true`，红点作为独立视图按同一个 `isCurrent` 控制可见性；选择器只需保持“聚焦且选中、聚焦、选中、常态”的顺序。状态圆点不挂 `duplicateParentState="true"`，也不随父焦点反色。红色只用于直播与正在播放，不用于普通操作强调。

| 状态 | 选中 / 聚焦 | 背景与文字 | 红点 |
|---|---|---|---|
| Normal | 未选中、未聚焦 | 透明底、常规白字 | 隐藏 |
| Playing | 选中、未聚焦 | 低饱和炭灰透底、纯白字 | 可见 |
| Focused | 未选中、聚焦 | 纯白实底黑字反色胶囊、白框 | 隐藏 |
| Playing + Focused | 选中、聚焦 | 纯白实底黑字反色胶囊、白框，焦点优先 | 可见 |

```text
app/src/main/res/drawable/bg_player_drawer_item.xml:6-38        聚焦且选中、聚焦、选中、常态四段选择器
app/src/main/res/color/tv_action_button_text.xml:4-6            聚焦黑字、常态白字
app/src/main/java/com/livetv/android/ui/shared/ChannelDrawerAdapter.kt:120-152  isCurrent 到 isSelected 与红点可见性的映射
app/src/main/res/layout/item_player_drawer_channel.xml:25,28,36,41-45,50,52  文字与圆点的父态继承现状
```

编码阶段把圆点拆为不继承父态的独立视图，文字视图保留父态继承以取得聚焦黑字；不通过改动文字状态色或红点 Token 解决反色问题。

### 3.2 换台抽屉

抽屉底板使用深炭半透暗玻璃 `tv_panel_scrim` 与细白缘，列表项四态由 `bg_player_drawer_item` 承担，严格按第 3.1 节状态表：常态透明底、播放态炭灰透底白字、聚焦态纯白反色胶囊黑字、播放且聚焦仍为反色胶囊。播放态使用 `tv_drawer_selected_surface` 与 `tv_drawer_playing_text`，不再出现蓝底或蓝条，也不另设白色描边。行高、文字状态色与圆点尺寸全部引用 `cb_drawer_*` Token。

频道名按决议只做去蓝换肤与统一紧凑连字符台号：复用 `ChannelTitlePolicy.normalizeHyphen` 与 `splitStationAndSubtitle`，把主台号与副名以单个空格拼回单行 `TextView`，例如 `CCTV-2 财经`。现网 TV 分支已调用拆分函数，播放且聚焦时文字使用粗体，其余使用常规字重；编码只需在 `ChannelDrawerAdapter` 的 `mobileStyle = false` 分支内补接紧凑拼接，不改构造函数签名与 `mobileStyle = true` 分支，不引入 `resolveNow` 副行、不添加左侧色标条。TV 播放页节目单由独立节目卡承载，`resolveNow` 仍只用于 EPG 面板链路。TV 抽屉只含分组头与频道行，没有分类筛选 Tab。

### 3.3 信息条、OSD 与 EPG 条

顶部与底部信息条使用暗幕渐变或深炭暗玻璃，文字全部走 `tv_text_*` 中性阶。切台 OSD 与广告徽章保留 Overscan 边距，徽章底 `tv_canvas`、细边 `tv_card_stroke`；广告徽章文字由 `stage_accent_gold` 收敛为 `tv_text_primary` 中性白，与暗玻璃底形成高对比，不再保留金色。直播点统一 `@color/cb_live_red`（`tv_live_dot`），EPG 进度填充用 `tv_progress_fill`。

EPG 起止时间、时钟与进度时间保留 `tnum` 等宽，防止播放过程中数字跳动；其他台号、标题与分类文字不使用 `tnum`。EPG 卡片常态为炭灰底加细描边，聚焦态为 2 dp 白色描边，当前播放档的进度线与焦点框相互独立。

### 3.4 进度条、加载与错误态

`ProgressBar` 与 `SeekBar` 的前景统一纯白 `tv_progress_fill`，轨道为暗透灰 `tv_progress_track`；加载旋转使用 `indeterminateTint`，不出现蓝色 `progressTint`、`thumbTint`、`indeterminateTint` 字面量。加载胶囊与遮罩保持深色半透，文字白色。

错误卡、线路与清晰度面板使用深炭半透底板与白字；可聚焦按钮常态为深炭透底白字，聚焦态为纯白反色胶囊黑字，对应 `bg_tv_action_button`、`tv_action_button_text`、`bg_cb_inverse_button` 与 `cb_inverse_text` 语义。错误卡可见性、返回键关闭层级与弹窗关闭后的焦点归还守卫原样保留。升级弹窗进度条复用同一组进度 Token，按钮 `nextFocus*` 链与边界锁由焦点策略维护，换肤不改写。

## 4. 跨端隔离与遥控器快速连按性能约束

### 4.1 跨端隔离边界

若编码阶段触碰 `ChannelDrawerAdapter` 的 `mobileStyle = false` 分支，必须保持 `ChannelDrawerModel.buildRows()` 的双端共用契约与 `buildFilterChips()` 的手机专属调用边界；紧凑台号只在 TV 分支的单行 `TextView` 内通过 `splitStationAndSubtitle` 拆分并以空格拼回，不改构造函数签名。手机端 `mobileStyle = true` 的布局、色标条、分类胶囊与 `MobilePlayerChromeController` 均不得出现 diff；`CctvWebPlayerActivity.kt` 与调试浮窗同样零改动。

TV 端不引用 `mobile_*` 资源与手机策略常量，手机端不引用 `tv_*` 资源与 TV 策略常量；共享资源只用中立语义名。TV 与手机共用 `activity_player.xml` 时，手机控件在 TV 端保持 `GONE`，不参与遥控器焦点遍历。

补核结论：在去蓝换肤与紧凑台号的决议范围内，共享播放宿主保持完全 Zero-Diff。该宿主只以默认 `mobileStyle = false` 装配抽屉，TV 行数据由 TV 播放页构建，`resolveNow` 只在 TV 的 EPG 面板链路调用，抽屉行仍是单个紧凑文字视图，不需要新增双行或节目回调。

```text
app/src/main/java/com/livetv/android/ui/player/NativePlayerHostActivity.kt:593-597  抽屉装配，未传 mobileStyle
app/src/main/java/com/livetv/android/ui/shared/ChannelDrawerAdapter.kt:24-29,57,120-154  TV 单行分支与绑定
app/src/main/java/com/livetv/android/ui/tv/TvPlayerActivity.kt:250,876,940             resolveNow 仅服务 EPG，抽屉用 buildRows
app/src/main/res/layout/item_player_drawer_channel.xml:20-29                         抽屉频道名单行 TextView
```

编码阶段不修改宿主、共享适配器构造签名、共享行模型与手机端 `mobileStyle = true` 分支。

### 4.2 绘制对象复用与 60 fps 约束

Presenter 的 ViewHolder 在视图创建阶段一次性分配渐变背景、描边 Paint、文字 Paint、圆点 Paint 与矩形缓存，绑定阶段只更新颜色、文字与可见性。自定义 Drawable 在 `onBoundsChange` 中重建 Shader 与圆角矩形路径，`draw()` 与 `bind()` 内不做对象分配、不创建 Paint、不做字符串拼接分配以外的临时对象。

D-Pad 长按连滚时，卡片与抽屉行复用同一组绘制对象，微高光与红点不触发额外布局或无效重绘。缩放动画只改变 `scaleX` / `scaleY`，不改变布局参数；焦点切换只切换背景资源与文字颜色状态。验收以连续按键时无抖动、无逐帧内存增长为准。

## 5. 人工评审决议

| 编号 | 决议项 | 最终结论 |
|---|---|---|
| Q-1 | 换台抽屉聚焦态 | 纯白实底黑字反色胶囊；`bg_player_drawer_item` 保持聚焦优先于播放，状态圆点不挂 `duplicateParentState="true"` |
| Q-2 | 抽屉改造范围 | 去蓝换肤与统一紧凑连字符台号；不引入 EPG 副行与左侧色标条，共享播放宿主保持 Zero-Diff |
| Q-3 | 分类轨选中但失焦态 | 低饱和炭灰透底加纯白字，使用 `tv_drawer_selected_surface` 与 `tv_drawer_playing_text` |
| Q-4 | 广告徽章金色强调 | TV 引用由 `stage_accent_gold` 收敛为 `tv_text_primary` 中性白配暗玻璃底；Token 定义与手机引用不动 |
| Q-5 | 卡片焦点缩放 | 固定 1.05 倍，沿用 `tv_card_focus_scale` 与现网动画参数 |
| Q-6 | 卡片焦点框宽 | 固定 3 dp 纯白外轮廓，新增 TV 专用描边 dimen；EPG 卡与抽屉仍用 2 dp |

六项为最终结论，编码阶段不再保留候选分支。本文第 2、3、4、6 章与全部 AC 按上述决议执行。

## 6. 自动化验收标准与真机 D-Pad 清单

### 6.1 可机检验收标准

以下 AC 在编码阶段扩展纯 JVM 单测与文档检查脚本，全部要求在提交前通过。

| 编号 | 验收标准 | 判定方式 |
|---|---|---|
| AC-1 | TV 布局与 Drawable 中硬编码 hex 数为 0，硬编码 `sp` 数为 0 | `TvThemeGuardTest` 遍历 TV 布局清单逐行断言 |
| AC-2 | TV 可见资源中旧蓝 Token 与系统默认蓝入口命中数为 0，手机端引用保留，显式豁免频道身份色 | 旧蓝名单只扫描 TV 布局与覆盖层资源，另对 `ChannelCardPalette` 内容色放行，`stage_*` 与 `mobile_*` 定义不变 |
| AC-3 | 频道砖高光只走 `Paint.Style.STROKE` 与 `drawRoundRect`，无 `drawRect` 实心角，Leanback 阴影保持关闭 | 源码结构断言配合 `PixelFormat.TRANSLUCENT`、四张卡片透明背景与 `shadowEnabled=false` 断言 |
| AC-4 | 抽屉状态圆点不挂 `duplicateParentState`，文字仍取得聚焦黑字，弹窗按钮 `nextFocus*` 链完整 | 资源属性断言与焦点策略单测 |
| AC-5 | 时钟、起止时间、进度时间保留 `tnum`，其余台号与标题不启用 | 布局属性断言 |
| AC-6 | 卡片与网格 `clipChildren="false"`、`clipToPadding="false"`，3 dp 描边画在卡片边界内且卡片 View 不增加内缩 padding，缩放溢出由外层容器与 Overscan 承接 | 布局属性断言与真机复核 |
| AC-7 | 第 1.4 节全部 Zero-Diff 禁止触碰路径的改动数与未跟踪数为 0 | `git -c safe.directory="$(pwd)" diff --name-only HEAD`、`ls-files --others --exclude-standard`、`status --short` 三重核对 |
| AC-8 | 文档职责边界、源码行号坐标、站内链接与写作禁令全部通过 | `node docs/scripts/check_docs.js --self-test && node docs/scripts/check_docs.js` |
| AC-9 | JVM 单测零错误、零失败、零跳过 | `./gradlew assembleDebug testDebugUnitTest --rerun-tasks --console=plain --no-daemon` |
| AC-10 | 六项评审决议逐条落地：反色胶囊、无 EPG 副行、选中炭灰白字、徽章中性白、缩放 1.05、焦点框 3 dp | 资源属性与源码结构断言，逐项与第 5 章结论对齐 |

### 6.2 真机与模拟器验收清单

以下项目纯 JVM 单测无法覆盖，在电视或模拟器上按 10 英尺视距执行，逐项记录通过或失败：

1. 3 米外分辨频道卡主台号与副标题，紧凑连字符清晰，静态台号无数字跳动。
2. 频道卡四态切换时焦点框与圆角外侧无裁切，微高光四角无深灰直角，背景不溢出父容器。
3. D-Pad 长按连续滚动时焦点框跟随稳定、无抖动，卡片缩放回位无残影。
4. 左侧分类轨三态可辨，选中但失焦与聚焦两态不被误认；搜索、刷新、设置按钮无蓝。
5. 抽屉四态中黑字反色胶囊与红点同时可辨，状态圆点不被焦点态反色，播放点与焦点框同时可见。
6. 覆盖层全量目视检查：信息条、OSD、EPG、进度条、加载、错误卡、线路与清晰度面板、升级弹窗均无语义蓝残留。
7. 返回键逐层关闭弹窗与错误卡后焦点归还到原位置；切台 OSD 与 300 ms 防抖行为未改变。
8. Overscan 边缘 48 dp 与 27 dp 安全区在真实电视上不被裁切，3 dp 焦点框与 1.05 放大增量都不贴屏边。
9. 极亮画面下半透面板文字与直播红点仍可辨识。

## 7. 参考索引

- [Cinematic Broadcast 双端视觉重设计提案]({{< relref "/docs/archive/cinematic-broadcast-ui-redesign" >}})：目标视觉语法、双色渐变映射与分阶段工程契约。
- [播放页悬浮圆角暗玻璃换台侧边栏设计规范（方案 A）]({{< relref "/docs/archive/player-channel-drawer-redesign" >}})：手机端已验收边界与跨端隔离依据。
- [路线图与排期]({{< relref "/docs/develop/roadmap" >}})：方向状态与跟踪入口。
- [界面视觉与组件基线]({{< relref "/docs/develop/ui/design-system" >}})：现行 Token、焦点四态与真机核验基线。
- [双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}})：入口分流、返回键与焦点归还机制。
- [电视端 EPG 界面]({{< relref "/docs/develop/ui/epg-tv" >}})：EPG 面板与等宽数字现状。
- [测试分层与守卫边界]({{< relref "/docs/develop/testing" >}})：纯 JVM 守卫与真机必验项的分工。
- [命令与日志契约]({{< relref "/docs/reference/commands" >}})：构建与调试命令。
- [工具链版本与运行阈值]({{< relref "/docs/reference/parameters" >}})：Token 数值与阈值的唯一权威表。
