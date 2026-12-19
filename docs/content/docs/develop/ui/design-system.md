---
title: 视觉基线、焦点体系与浮层共用边界
linkTitle: 视觉基线与焦点体系
description: 电视与手机双端共用的主题继承、三层语义色板、材质与安全区、字体与数字排版、焦点四态及播放器浮层边界的现状实现
weight: 55
aliases: ["/docs/develop/ui/design-system"]
---

界面采用固定深色主题，所有固定色值由 `colors.xml` 的三层资源承载；字阶、圆角、描边与安全区以 `dimens.xml` 和现有布局、Drawable 的实际引用为准。

LiveTV 的视觉资产集中在单一 `app` 模块内，电视端与手机端共用同一组布局、控制器与色值定义。双端入口分流与按键仲裁见[双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}})，节目单界面见[电视端 EPG 界面]({{< relref "/docs/develop/ui/epg-tv" >}})与[手机端 EPG 界面]({{< relref "/docs/develop/ui/epg-mobile" >}})。

## 1. 设计原则与明确不做项

- **强调色与焦点框解耦**：`#3B82F6`（`stage_accent`）用于正在播放、已选与主操作；白色 `2dp` 框（`stage_focus_stroke` + `tv_focus_stroke_width` / `stage_focus_stroke_width`）专职表示当前焦点位置。白底主按钮使用白底 `#FFFFFF`，聚焦时采用 `2dp #3B82F6` 高对比焦点框与 `#0B0E14` 深色文字。
- **固定深色**：应用面向电视与手机播放场景，维持深色主题与暗色表面层级。
- **低成本伪玻璃替代实时模糊**：视频承载为 `SurfaceView`，由系统独立合成，View 层实时模糊作用不到直播帧；浮层采用深色半透明面板、细描边与渐变 Scrim 表现质感。
- **明确不做**：不引入 Compose / Material3，不实现浅色主题或动态换肤，不引入多字体包，不使用 `1920×1080` 的 `mpx` 单位，不实现焦点实时小窗预览。

## 2. 主题继承链与三层语义色板

### 2.1 主题继承与绑定

| Theme | parent | 绑定宿主 | 关键设定 |
|---|---|---|---|
| `Theme.LiveTv` | `Theme.Leanback` | `application` 与桌面入口 `MainActivity` | 深色背景、主文字色、强调色与 Leanback 品牌色 |
| `Theme.LiveTv.Mobile` | `Theme.AppCompat.NoActionBar` | `MobileMainActivity` | 状态栏透明、深色导航、刘海区域按短边裁切 |
| `Theme.LiveTv.Player` | `Theme.AppCompat.NoActionBar` | `TvPlayerActivity`、`MobileNativePlayerActivity`、`CctvWebPlayerActivity` | 全屏、黑底、状态栏与导航栏透明、刘海区域按短边裁切 |

绑定来自 Manifest 静态声明，代码中没有 `setTheme` 调用。仓库没有 `attrs.xml` 与自定义语义属性，也没有 MaterialComponents 或 Material3 父链。电视壳与手机壳分别落在 Leanback 与 AppCompat 两条支线上，三个播放壳共用 `Theme.LiveTv.Player`。

### 2.2 三层语义色板

`colors.xml` 分为三层：`palette_*` 基础色板是唯一承载原始十六进制值的层；`stage_*` 是电视端与手机端共享的中立语义层，只引用基础色板；`mobile_*` / `tv_*` 为按端兼容名，引用 `stage_*` 或基础色板。`accent` 与 `brand_primary` 仅用于图标与 Banner。

| 语义角色 | 共享 / 端语义 token | 基础色板来源 | 当前值 |
|---|---|---|---|
| 页面底色 | `stage_bg`、`tv_background`、`mobile_background` | `palette_bg` | `#090B0E` |
| 卡片面 | `stage_surface`、`tv_card_surface`、`mobile_card_background` | `palette_surface` | `#151A23` |
| 卡片高亮面 | `stage_surface_elevated`、`tv_card_surface_focused` | `palette_surface_elevated` | `#1E2533` |
| 伪玻璃抽屉底 | `stage_drawer_bg`、`mobile_drawer_background` | `palette_panel_e60b0d12` | `#E60B0D12` |
| 抽屉左缘高光边 | `stage_drawer_edge`、`mobile_drawer_edge` | `palette_white_1f` | `#1FFFFFFF` |
| 抽屉外遮罩 | `stage_drawer_scrim`、`mobile_drawer_scrim` | `palette_black_99` | `#99000000` |
| 抽屉普通条目底 | `stage_drawer_item_normal`、`mobile_drawer_item_normal` | `palette_white_0d` | `#0DFFFFFF` |
| 抽屉选中条目底 | `stage_drawer_item_selected`、`stage_accent_soft` | `palette_accent_1f` | `#1F3B82F6` |
| 抽屉选中条目边 | `stage_drawer_item_selected_stroke`、`stage_accent_outline` | `palette_accent_59` | `#593B82F6` |
| 抽屉条目文字 | `stage_drawer_item_text` | `palette_text_white_e6` | `#E6FFFFFF` |
| 抽屉播放标注 | `stage_drawer_playing_accent` | `palette_accent_light` | `#60A5FA` |
| 悬浮抽屉底渐变 | `cb_drawer_float_bg_start`、`cb_drawer_float_bg_end` | `palette_cb_drawer_float_bg_start`、`palette_cb_drawer_float_bg_end` | `#CC0B0C0F` → `#DB0B0C0F` |
| 悬浮抽屉上缘微高光 | `cb_drawer_float_rim_top`、`cb_drawer_float_rim_bottom` | `palette_cb_drawer_float_rim_top`、`palette_cb_drawer_float_rim_bottom` | `#29FFFFFF` → `#0AFFFFFF` |
| 抽屉分段槽底 | `cb_drawer_segment_track` | `palette_cb_drawer_segment_track` | `#CC161619` |
| 抽屉分段禁用文字 | `cb_drawer_segment_disabled_text` | `palette_cb_drawer_segment_disabled_text` | `#4DFFFFFF` |
| 主强调色 | `stage_accent`、`tv_accent`、`mobile_accent` | `palette_accent` | `#3B82F6` |
| 强调金 / 角标 | `stage_accent_gold` | `palette_accent_gold` | `#FBBF24` |
| 焦点框 | `stage_focus_stroke` | `palette_text_white` | `#FFFFFFFF` |
| 浅底文字 | `stage_text_on_light` | `palette_text_dark` | `#0B0E14` |
| 文字主阶 | `stage_text_primary`、`tv_text_primary`、`mobile_text_primary` | `palette_text_primary` | `#F3F6FA` |
| 文字次阶 | `stage_text_secondary`、`tv_text_secondary`、`mobile_text_secondary` | `palette_text_secondary` | `#B0BACB` |
| 文字弱阶 | `stage_text_tertiary`、`tv_text_tertiary`、`mobile_text_tertiary` | `palette_text_tertiary` | `#8C98AD` |
| 浮层胶囊 / 信息面板底 | `stage_overlay_panel_bg` | `palette_panel_cc181818` | `#CC181818` |
| 浮层细描边 | `stage_hairline` | `palette_white_26` | `#26FFFFFF` |
| 浮层次级细描边 | `stage_hairline_subtle` | `palette_white_1f` | `#1FFFFFFF` |
| 动作常态底 | `stage_action_normal`、`tv_action_normal` | `palette_white_1a` | `#1AFFFFFF` |
| TV 面板遮罩 | `tv_panel_scrim` | `palette_panel_cc0b0d12` | `#CC0B0D12` |

固定色值统一通过资源读取，代码只保留基于 accent 的动态 alpha 派生（如 `ChannelCardPresenter` 与 `MainBrowseFragment` 自绘卡片按分类强调色计算半透明填充与描边）。共享抽屉资源 `bg_player_drawer_item`、`bg_player_drawer_playing_dot` 与手机节目单抽屉项直接使用 `stage_drawer_item_text`、`stage_drawer_playing_accent` 等 `stage_*` 语义名；手机换台抽屉项使用 `cb_drawer_*` 语义名与 `cb_inverse_*` 反色名；`mobile_drawer_playing_accent` 与 `mobile_drawer_item_text` 在仓库中无定义。

## 3. 材质、尺寸与排版基线

### 3.1 两套材质路径

- **实时视频上的伪玻璃**：深色半透明面板底由 `stage_drawer_bg`（`#E60B0D12`，约 90% 不透明）、`tv_panel_scrim`（`#CC0B0D12`）与 `stage_overlay_panel_bg`（`#CC181818`）承载；抽屉左缘为 `stage_drawer_edge` 细边，浮层细边使用 `stage_hairline` 与 `stage_hairline_subtle`。顶底过渡使用 `bg_player_top_gradient`、`bg_player_bottom_gradient`、`bg_mobile_top_scrim`、`bg_tv_epg_scrim` 渐变 Scrim。`bg_player_hud_pill` 为 `22dp` 圆角胶囊，`bg_player_info_panel` 为 `12dp` 圆角信息卡，两者共享 `stage_overlay_panel_bg` 与 `stage_hairline_subtle`。手机换台抽屉底板由 `FloatingDrawerSurfaceDrawable` 绘制：圆角矩形填充横向深炭渐变，描边内缩半线宽并自上亮向下暗衰减，轮廓按同一圆角裁剪；Paint 与 RectF 在构造时分配，Shader 仅在尺寸变化时重建。
- **切台静态过渡遮罩**：`MobilePlayerLoadingOverlay` 对上一台尾帧使用 `PixelCopy` 截取，API 31+ 施加单次 `RenderEffect.createBlurEffect(24f, 24f, CLAMP)`，撤幕时执行 `setRenderEffect(null)`、释放位图并取消计时器与动画；低版本回退纯色遮罩（`palette_black_80` / `palette_black_8c`）。该路径不对直播视频做实时模糊。

### 3.2 安全区基线

- **TV 端**：Overscan 统一引用 `@dimen/tv_overscan_horizontal`（`48dp`）与 `@dimen/tv_overscan_vertical`（`27dp`），覆盖 `activity_player.xml` 的频道名、广告徽章、状态胶囊、EPG 面板、切台 OSD、`tv_epg_bar` 与错误卡，以及 `dialog_tv_update.xml` 升级弹窗的左右安全边距。选台抽屉在 `TvPlayerActivity` 中按 `maxOf(displayCutout, overscan)` 与底部稳定边距合成内边距；`18dp` 为抽屉标题与列表内部留白，不属于屏幕安全区。
- **手机端**：通过 `WindowInsets` 与 `displayCutout` 动态补齐顶栏、底栏、锁屏按钮、视频信息、底部组合区、选台抽屉与节目单抽屉的内边距；节目单抽屉与 TV 抽屉宽度均为 `280dp`，横竖屏一致。换台抽屉通过 `MarginLayoutParams` 承担三边外边距（`cb_drawer_float_margin` 叠加系统栏、挖孔与手势区），内容区保持对称基线 padding；宽度按视口、左右安全区与外边距幂等钳制，底板以圆角轮廓裁剪。节目单抽屉保持贴边不透明与独立内部安全区 padding，不套用换台抽屉的外边距。
- `activity_player.xml` 由 TV 与手机原生播放页共用；`mobile_chrome` 与 `view_tap_catcher` 按端显隐，TV 端保持 `GONE`，不参与 TV 遥控器焦点。

### 3.3 字体与数字排版

- 字体使用系统无衬线族；`res/font/` 不存在，`textAppearance` 体系与自定义 `fontFamily` 资源均未建立。
- TV 端 5 个 EPG 数字控件已设置 `android:fontFeatureSettings="tnum"`：`activity_player.xml` 的 `tv_epg_guide_clock`、`tv_epg_guide_range`、`tv_epg_guide_progress_text`，以及 `view_tv_epg_card.xml` 的 `tv_epg_card_time`、`tv_epg_card_duration`。
- 手机端 5 处数字或统计控件使用 `android:fontFamily="monospace"`：`view_mobile_player_chrome.xml` 的视频信息、HUD 百分比、EPG 起止时刻、进度剩余分钟，以及 `view_mobile_epg_drawer_item.xml` 的时段行。

### 3.4 字阶、圆角与描边

- 字阶由 `dimens.xml` 的 `stage_text_*` 六档承载：`micro` `11sp`、`caption` `12sp`、`body` `13sp`、`subtitle` `14sp`、`title` `16sp`、`headline` `22sp`。布局中的 83 处 `android:textSize` 全部引用上述 dimen，`themes.xml` 的 `WidgetLiveTvHeaderAction` 使用 `stage_text_caption`；`android:textSize` 的 `sp` 字面量为 0。
- 圆角由 `stage_radius_xs`（`2dp`）、`stage_radius_sm`（`10dp`）、`stage_radius_md`（`12dp`）与 `stage_radius_pill`（`18dp`）四档承载，`tv_card_corner_radius` 指向 `stage_radius_md`。`bg_player_hud_pill` 的 `22dp`、`bg_player_loading_capsule` 的 `20dp` 与 `bg_tv_epg_track` 的 `4dp` 保留几何特例。
- 常规细描边统一使用 `stage_stroke_thin`（`1dp`），仓库中 `android:width="1px"` 为 0 处；焦点框宽度由 `tv_focus_stroke_width` / `stage_focus_stroke_width`（`2dp`）承载。手机首页的 `bg_mobile_action_button`、`bg_mobile_category_pill`、`bg_mobile_channel_card` 焦点描边仍直接写 `2dp`，TV 与共享抽屉、弹窗按钮走宽度 dimen。

## 4. 焦点分级、四态矩阵与防死锁策略

### 4.1 分级与四态契约

视觉层级按列表项（`LIST_ROW`）、操作按钮（`ACTION`）与主操作（`PRIMARY`）三档组织。各组件按以下四态核对：

| 状态 | 语义 | 视觉契约 |
|---|---|---|
| Normal | 未聚焦、未选中 | 低存在感常规底；无边框或 `stage_stroke_thin` 淡白边 |
| Selected / Playing | 已选或正在播放、未聚焦 | 主蓝半透底或蓝边，叠加播放点或主文字高亮 |
| Focused | 当前焦点、未选 | 微亮底 + `2dp` 白色焦点外框 |
| Selected / Playing + Focused | 已选或播放中且聚焦 | 保留蓝色语义并叠加 `2dp` 白色焦点外框 |

白底主按钮例外：`bg_player_error_primary_button` 保留白色填充，聚焦态采用 `2dp #3B82F6` 高对比焦点框，按压态填充 `#E6FFFFFF`，保留深色文字对比度。

### 4.2 关键组件实现

| 组件 | 当前实现 |
|---|---|
| TV 首页频道卡（`ChannelCardPresenter`） | 焦点白框与 `1.05` 缩放（`120ms`，`AccelerateDecelerateInterpolator`）由 `applyFocusState` 按 `card.isFocused` 切换 `bg_tv_card_focused` / `bg_tv_card_normal`；上次播放由模型字段 `lastPlayedChannelId` 驱动 `bg_tv_card_playing` / `bg_tv_card_playing_focused` 与自绘蓝色播放点。Leanback `BrowseItemFocusHighlight.onItemFocused` 会改写 `View.isSelected`，频道卡通过模型字段与该框架状态解耦；`MainBrowseFragment.refreshLastPlayedCards` 通过 `ChannelCardPresenter.updateLastPlayedChannelId` 与 `notifyArrayItemRangeChanged` 只重绑旧/新频道卡片，不重建 Adapter。 |
| TV 设置行卡（`TvActionCardPresenter`） | 复用 `bg_tv_card_normal` / `bg_tv_card_focused`，焦点监听与绑定阶段按 `card.isFocused` 同步背景。 |
| TV 紧凑 EPG 卡（`bg_tv_epg_card` / `bg_tv_epg_card_focused`） | 默认态为 `stage_surface` + `stage_stroke_thin` 描边；聚焦为 `bg_tv_epg_card_focused`，使用 `2dp` 白色描边（宽度引用 `tv_focus_stroke_width`）；当前播放档进度线由 `tv_epg_card_progress` 的 `@color/tv_accent` 背景独立表达，与焦点框分离。 |
| 共享抽屉条目（`bg_player_drawer_item`） | 四态完整：Normal 为 `stage_drawer_item_normal`；Selected 为 `stage_drawer_item_selected` 底 + `1dp` `stage_drawer_item_selected_stroke`；Focused 为 `stage_action_normal` 底 + `2dp` `stage_focus_stroke`；Focused + Selected 为 `stage_drawer_item_selected` 底 + `2dp` `stage_focus_stroke`。 |
| 手机悬浮换台抽屉（`FloatingDrawerSurfaceDrawable`） | 圆角暗玻璃底板与内缩微高光描边，轮廓裁剪；固定三段槽（全部 / 央视 / 卫视·芒果）等宽排列，无频道的段保留位置并禁用；选中文字为反色，未选中文字为次级灰，禁用文字为 `cb_drawer_segment_disabled_text`。 |
| 手机换台抽屉频道行（`bg_cb_drawer_item`） | 四态由 `bg_cb_drawer_item_normal`、`bg_cb_drawer_item_playing`、`bg_cb_drawer_item_focused` 与 `bg_cb_drawer_item_playing_focused` 组合；左侧 `3dp` 色标复用 `ChannelCardPalette` 主色，右侧只显示 `cb_live_red` 直播圆点；第 2 行节目名从内存 EPG 读取，空值时隐藏该行。 |
| 抽屉筛选 Chip（`bg_player_filter_chip` + `selector_player_filter_chip_text`） | 补齐 Focused + Selected 与 Focused 态：复合态使用 `#2EFFFFFF` 底 + `2dp` 白框，Focused 使用 `#12FFFFFF` 底 + `2dp` 白框；Selected 保持 `#2EFFFFFF` 底 + `1dp #59FFFFFF` 边；文字在聚焦或选中时为纯白 `#FFFFFFFF`，默认 `#99FFFFFF`。 |
| 手机分类胶囊（`bg_mobile_category_pill` + `mobile_category_pill_text`） | 四态定义在 `colors.xml` 相关语义色上：Normal 为 `#12FFFFFF` 底且无描边；Selected 为 `#2EFFFFFF` 底 + `1dp #59FFFFFF` 描边；Focused 为 `#12FFFFFF` 底 + `2dp #59FFFFFF` 描边；Focused + Selected 为 `#2EFFFFFF` 底 + `2dp #FFFFFFFF` 描边。文字在聚焦或选中时为 `#FFFFFFFF`，默认 `#99FFFFFF`。 |
| 手机错误主按钮（`bg_player_error_primary_button`） | 白底 `#FFFFFF`，聚焦为 `stage_focus_stroke_width` 的 `#3B82F6` 描边，按压为 `#E6FFFFFF` 填充；文字使用 `stage_text_on_light`。 |
| TV 升级弹窗焦点策略（`TvUpdateFocusPolicy`） | 按当前可见且可聚焦的按钮生成从左到右的顺序与封闭左右邻接；边界按钮对应方向指向自身。强制更新态保留 `laterBtn` 左边界锁；非强更下载后失败重试时，主按钮恢复可聚焦并按当前可见性重建 `nextFocus*`，`laterBtn` 的左右邻接随状态复位。`TvUpdateFocusPolicyTest` 覆盖顺序、强更边界锁、下载单按钮自锁与失败复位。 |

抽屉分段文字选择器包含 `state_enabled="false"` 禁用态，分段槽位同步置 `isEnabled`、`isClickable` 与 `isFocusable` 为否；其余 Drawable 选择器只定义 `state_focused`、`state_pressed`、`state_selected` 或默认分支，仓库没有 `state_checked` 或 `state_activated` 分支。

### 4.3 防裁切规范与动效时长

防裁切规范：存在缩放（如频道卡 `tv_card_focus_scale` = `1.05`）或外描边的卡片/容器，其父容器按需设置 `android:clipChildren="false"`；滚动列表保持 `android:clipToPadding="false"`。当前布局中 `clipToPadding="false"` 共 8 处（抽屉列表、分类与频道列表、EPG 抽屉滚动容器），`clipChildren` 尚无显式属性；频道卡父容器由 Leanback 运行时生成，裁边结果列入真机核验。

| 动效 / 计时场景 | 常量与归属 | 当前值 |
|---|---|---|
| 频道卡焦点缩放与回位 | `ChannelCardPresenter.FOCUS_ANIM_MS` | `120ms` |
| TV EPG 面板显隐 / TV 抽屉滑动 | `TvEpgGuidePolicy.PANEL_ANIM_MS` / `TvPlayerActivity.DRAWER_ANIM_MS` | `220ms` |
| 手机抽屉滑动 / 手机 EPG 面板显隐 | `MobilePlayerChromePolicy.DRAWER_ANIM_MS` / `EPG_PANEL_ANIM_MS` | `220ms`（手机自有常量，与 TV 策略解耦） |
| 手机顶底栏 / 锁屏淡入淡出 | `MobilePlayerChromePolicy.CHROME_FADE_MS` | `150ms` |
| 手机 HUD 淡出 | `MobilePlayerChromePolicy.HUD_FADE_MS` | `180ms` |
| 手机控制层自动隐藏 | `MobilePlayerChromePolicy.CHROME_AUTO_HIDE_MS` | `3500ms` |
| 手机锁屏按钮与 HUD 自动隐藏 | `LOCK_BUTTON_AUTO_HIDE_MS` / `HUD_AUTO_HIDE_DELAY_MS` | `2000ms` / `800ms` |
| 手机 EPG 局部时钟 | `MobilePlayerChromePolicy.EPG_CLOCK_INTERVAL_MS` | `1000ms` |
| 加载遮罩淡入淡出 / 呼吸周期 | `MobileLoadingScenePolicy.FADE_DURATION_MS` / `SEGMENT_BREATH_CYCLE_MS` | `200ms` / `900ms` |
| TV 频道名自动隐藏 / 切台 OSD 停留 | `CHANNEL_NAME_AUTO_HIDE_DELAY_MS` / `ZAP_OSD_MAX_LINGER_MS` | `4000ms` / `2500ms` |
| TV 连按切台防抖 | `TvZapDebouncePolicy.DEBOUNCE_MS` | `300ms` |

## 5. 双端与共享边界红线

- TV 端不引用 `mobile_*` 资源或手机策略常量；手机端不引用 `tv_*` 资源或 `TvEpgGuidePolicy` 等 TV 策略常量。
- 共享资源统一使用中立 `stage_*` 语义名；`mobile_*` / `tv_*` 只保留在端侧布局与兼容入口，共享代码与共享抽屉引用中立名。
- 播放器宿主隔离：`TvPlayerActivity` 与 `MobileNativePlayerActivity` 继承 `NativePlayerHostActivity`，设备判定与输入交互留在子类；共用 `activity_player.xml` 并按端显隐 `mobile_chrome` 与 `view_tap_catcher`。
- `CctvWebPlayerActivity` 复用 `MobilePlayerChromeController` 与 `MobilePlayerLoadingOverlay`，与原生播放页共享触控外框与加载遮罩。
- `app/src/debug/` 的 `PerfDebugHud.kt` 等调试浮窗只存在于 debug 源集，不复用生产资源，也不污染生产布局。

## 6. 真机回归核验项（静态代码无法确认）

1. **TV EPG `tnum` 实际等宽效果**：`tv_epg_guide_clock`、`tv_epg_guide_range`、`tv_epg_guide_progress_text`、`tv_epg_card_time`、`tv_epg_card_duration` 在目标 ROM 字体回退下滚动时数字是否稳定等宽。
2. **Leanback 频道卡 `1.05` 缩放裁边**：`ChannelCardPresenter` 的缩放与白色焦点框在 Leanback 运行时父容器内是否被裁切。
3. **TV HUD Overscan 物理边缘安全区**：`channel_name`、`tv_ad_mute_badge`、`status_container` 的 `48dp` / `27dp` 边距与 `TvPlayerActivity.applyOverscanMargins` 在真实电视上的边缘观感与裁边。
4. **`TvUpdateDialog` 强更 / 失败 D-Pad 路径**：强更态左边界锁、非强更下载→失败→重试的焦点回位，以及全部可见按钮的左右互达。
5. **极亮画面可读性**：半透面板文字、抽屉播放标注 `stage_drawer_playing_accent`（`#60A5FA`）与主强调色 `#3B82F6` 在深底及亮画面切换下的明度对比度，以及白底错误主按钮的 `2dp #3B82F6` 焦点框与 `#0B0E14` 文字可辨识度。
6. **`MobilePlayerLoadingOverlay` 低端盒子帧耗**：`PixelCopy` 首帧/切台过渡与 API 31+ `RenderEffect(24f)` 在低端设备上的 GPU / Overdraw 帧耗时，以及低版本纯色遮罩回退表现。
7. **手机首页与宽屏形态截断**：`item_mobile_channel.xml` 的频道名使用 `stage_text_title`（`16sp`）后的单行/两行截断，以及 `w600dp` 布局中标题与辅助文案按 `stage_text_*` 档位后的溢出和分栏导轨层级。
8. **手机悬浮换台抽屉**：圆角与描边在视频画布上的灰角残留、三边外边距在挖孔与手势屏上的裁切、分段禁用态对比度，以及同台点击直接收起与错误态继续切台的实际手感。
