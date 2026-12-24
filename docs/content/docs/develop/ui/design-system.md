---
title: 视觉基线、焦点体系与浮层共用边界
linkTitle: 视觉基线与焦点体系
description: Cinematic Broadcast 落地后双端界面的纯黑画布、零蓝控件语义、四层语义色、频道身份渐变、焦点四态与浮层安全区现状
weight: 55
params:
  doc_status: implemented
---

LiveTV 双端界面的现状基线是 Cinematic Broadcast：纯黑画布、控件语义零蓝，频道身份色只来自 `ChannelCardPalette` 的确定性双色渐变。电视端与手机端共用同一组资源定义和部分布局，按端读取各自的语义层。双端入口分流与按键仲裁见[双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}})，节目单界面见[电视端 EPG 界面]({{< relref "/docs/develop/ui/epg-tv" >}})与[手机端 EPG 界面]({{< relref "/docs/develop/ui/epg-mobile" >}})。运行期取值集中在[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，本页只写符号名与必要的量级。

## 1. 视觉基线与明确不做项

Cinematic Broadcast 把内容颜色与控件语义分开。画布用 `cb_canvas` 纯黑；控件语义只用白、炭灰和反色胶囊，蓝色不进入交互强调、焦点、选中、进度或水波纹。`cb_live_red` 只表达正在播放；`cb_progress_fill` 是纯白，`cb_progress_track` 是白色 24% 透明。频道身份色有唯一来源，`ChannelCardPalette.paletteFor(channelId, displayName, category)` 按稳定优先级返回双色渐变端点，首页频道砖与手机抽屉左侧色标共用这一结果，不维护逐频道色表。

明确不引入 Compose 与 Material3，不实现浅色主题或动态换肤，不引入多字体包，不使用 `1920×1080` 的 mpx 单位，不实现焦点实时小窗预览。视频承载由系统独立合成，View 层实时模糊作用不到直播帧，所以浮层用深色半透明面板、细描边与渐变 Scrim 表现质感。

## 2. 四层语义色体系

### 2.1 主题继承与宿主绑定

| 主题 | 父主题 | 绑定宿主 | 关键设定 |
|---|---|---|---|
| `Theme.LiveTv` | `Theme.Leanback` | 应用与桌面主入口 | 深色背景、主文字色；品牌色与搜索色写进中立电视语义，不写蓝系字面量 |
| `Theme.LiveTv.Mobile` | `Theme.AppCompat.NoActionBar` | 手机主入口 | 状态栏透明、深色导航、挖孔区域按短边裁切 |
| `Theme.LiveTv.Player` | `Theme.AppCompat.NoActionBar` | 三个播放宿主 | 全屏、黑底、状态栏与导航栏透明、挖孔区域按短边裁切 |

绑定来自 Manifest 静态声明，代码里没有运行时切主题的调用。电视壳与手机壳分别落在 Leanback 与 AppCompat 两条支线，三个播放壳共用 `Theme.LiveTv.Player`。

手机 `Theme.LiveTv.Mobile` 与播放 `Theme.LiveTv.Player` 的 `colorAccent` 取 `cb_focus_outline`，系统控件着色 `colorControlActivated` 与 `colorControlNormal` 分别取 `cb_progress_fill` 与 `cb_progress_track`。两套主题都不引用 `tv_*`。电视主题走 `tv_*` 语义，与手机主题各自独立。

### 2.2 四层语义与蓝语义边界

资源按四层组织。`palette_*` 是唯一承载原始色值的底层；`stage_*` 是双端共享的中立语义层；`mobile_*` 与 `tv_*` 是按端的语义名，只服务端侧布局与兼容入口；`cb_*` 是 Cinematic Broadcast 语义层，表达画布、控件、反色与进度。共享代码与共享抽屉引用 `stage_*` 或 `cb_*` 中立名。

`tv_accent` 解析到 `cb_focus_outline`（白），电视语义控件统一走 `cb_*` 中性名。`stage_accent` 与 `mobile_accent` 指向 `palette_accent`（蓝），定义仍存在，但不用于控件语义；`accent` 与 `brand_primary` 只用于图标与 Banner。

| 层 | 命名 | 职责 | 端侧约束 |
|---|---|---|---|
| 原始色板 | `palette_*` | 唯一承载色值 | 不直接进布局 |
| 共享语义 | `stage_*` | 双端与共享控件复用 | 共享代码只引用这一层或 `cb_*` |
| 端语义 | `mobile_*`、`tv_*` | 端侧兼容入口 | 电视端不引用 `mobile_*`，手机端不引用 `tv_*` |
| 影院语义 | `cb_*` | 画布、控件、反色与进度 | 控件语义零蓝；频道身份色由 `ChannelCardPalette` 单独提供 |

## 3. 频道身份色与浮层材质

### 3.1 身份色与文字排版

`ChannelCardPalette.paletteFor(channelId, displayName, category)` 是频道身份内容的唯一色源：手机首页 16:10 双色渐变砖、电视 16:9 频道砖与手机抽屉左侧 3dp 色标都读它的渐变端点。映射按稳定编号、显示名、分类与默认色板的固定顺序回退，不依赖台标图片，也没有第二套逐频道色表。

电视标题复用 `ChannelTitlePolicy.normalizeHyphen` 得到 `CCTV-1`、`CCTV-13` 这样的紧凑台号，主标识在频道砖左下以大号粗体显示；台号不启用 tnum，避免把数字字形差异误读为播放状态。数字等宽只用于时间类控件，手机端数字与统计控件使用等宽字体族。字阶走 `stage_text_*` 与 `cb_tv_text_*` 语义档，具体字号见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

### 3.2 浮层绘制与安全区

实时视频上的浮层走伪玻璃路径：深色半透明面板、细描边与顶底渐变 Scrim，不使用 View 层实时模糊。切台过渡对上一台尾帧做一次 `PixelCopy` 截帧与模糊，撤幕时释放位图与效果，低版本回退纯色遮罩。

手机换台抽屉底板由 `FloatingDrawerSurfaceDrawable` 绘制：用 `STROKE` 配 `drawRoundRect` 画圆角轮廓，叠加顶部微高光避免灰角；Paint 与 RectF 在构造时分配，Shader 只在尺寸变化时重建，绘制过程没有逐帧分配。圆角、描边、抽屉宽度与暗幕量级见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

电视内容位置遵守 5% Overscan，覆盖频道名、广告徽章、状态胶囊、EPG 面板与错误卡；播放宿主按端装配抽屉内边距。手机通过稳定的 WindowInsets 填充系统栏、挖孔与手势区域的内边距；节目单抽屉保持贴边不透明与独立内部安全区，与换台抽屉的三边外边距隔离。播放布局由双端共用，手机控制层与触控捕获层按端显隐，电视端保持不可见且不进入遥控器焦点。

## 4. 手机端界面现状

首页是 `cb_canvas` 纯黑画布，根层叠加氛围光晕；频道砖按 16:10 展示双色渐变。播放页换台侧边栏采用悬浮圆角暗玻璃形态：`cb_drawer_float_margin` 叠加 WindowInsets（系统栏、挖孔、手势）形成三边外边距，圆角 20dp 并带顶部微高光，底板按圆角轮廓裁剪；分段槽固定三项且等宽，没有频道的段保留位置并禁用。

### 4.1 首页 Hero 与宽屏网格

首页顶部 Hero 是当前频道的单卡入口，不铺设多张轮播；标题与当前节目行分别绑定，空 Hero 展示中性的无历史提示，不用本地伪造的推荐内容补齐。网格列数由 `MobileChannelList.gridSpanCount` 按可用宽度计算：小于 360dp 退为 1 列，其余宽度以 190dp 为单卡下限钳制在 2 至 5 列；列数只看可用宽度，不根据设备方向写死。宽屏下 Hero 高度按 `MobileChannelList.homeHeroHeightDp` 收敛，卡片与文字保持点击区，不遮挡屏幕顶部状态栏或底部手势区。

首页回退背景只允许使用当前频道的有效尾帧缓存；没有有效帧时退回当前频道身份色 `ChannelCardPalette` 的渐变，禁止跨频道借用“最近一次全局有效帧”。`HomeAmbientBackdrop` 对根层、实景帧、底部融黑层与渐变层统一使用 `BOUNDS` 轮廓裁剪，保留跨状态栏的硬边界；实景帧切换使用 280ms 交叉淡入，并由 `HeroFrameVisualPolicy` 的居中偏上裁切避免切掉人物或台标。首帧加载失败只降级为身份色底，不重复拉流或阻塞频道入口。

### 4.2 Hero 尾帧缓存与隐私边界

`HeroFrameCache` 以频道 ID 为键保存一张最近帧，默认目录为 `cacheDir/hero_frames`；每个文件包含图片与 `.meta` 元数据。缓存上限、长边像素、JPEG 质量、抓帧节流与基准延迟以[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})为唯一权威。文件写入先写入临时文件再改名，失败时清理临时产物；剩余条目按最近使用时间裁剪，超容量也淘汰最旧条目。近黑画面、无法截取受保护画面、首帧未稳定或解码失败时不写入缓存，并回退到渐变色底。

抓帧只发生在前台播放的受控时机：进入后台或退出播放前补抓，基准抓帧由延迟任务触发并受节流限制；不在首页轮询截图，也不通过切换渲染器或重新拉流来获取画面。缓存仅保存不透明位图，不保存原始响应、播放地址、Cookie 或请求头；删除频道缓存由统一清空入口完成，升级安装时按现有缓存策略自然回收。

频道行左侧 3dp 色标复用 `ChannelCardPalette` 主色；第 2 行节目名由 `CctvEpgRepository.resolveNow` 从内存快照同步读取，零网络与磁盘 I/O，只有正在播放且标题非空时才显示，其他情况收单行，标题过长时单行截断。右侧只有 `cb_live_red` 直播圆点，没有“播放中”文字。节目单抽屉保持贴边不透明的 `bg_cb_drawer_panel`，内部安全区留白独立，与换台抽屉的外边距隔离。画布底部暗幕上限 38%。

手机升级弹窗用 `dialog_mobile_update.xml` 布局，背景由 `bg_mobile_update_dialog.xml`、`bg_mobile_update_progress.xml` 与 `bg_mobile_update_secondary_button.xml` 承载。卡底与次按钮为深炭 `cb_surface_deep`，主文字为纯白 `cb_on_dark_text`，次级文字为浅灰 `cb_drawer_text_secondary`；进度填充为纯白 `cb_progress_fill`，轨道为暗透 `cb_progress_track`；主按钮为白底反色 `cb_inverse_surface`。弹窗不写十六进制色值与 `sp` 字号，颜色与尺寸全部走语义资源，下载、安装与取消回调沿用既有业务入口。

### 4.3 播放器暗幕分组、更多面板与换台抽屉尺寸

手机原生播放页与 CCTV WebView 兜底页共用 `view_mobile_player_chrome.xml`。`chrome_top_scrim` 与 `chrome_bottom_scrim` 是贴屏幕物理边缘的三段暗幕，高度由 `cb_scrim_top_*`、`cb_scrim_bottom_*` 约束；系统栏与挖孔只用于定位控件，不重复计入暗幕高度。当前节目使用无框白色大标题，节目单入口与下一档辅助信息使用低对比次级样式；右下角次级控制保留画中画、更多与旋转三个圆钮（`chrome_pip`、`chrome_more_btn`、`chrome_rotate`），其余可见项按当前引擎能力掩码显示，能力不可用的入口不占位。

`chrome_more_panel` 与 `chrome_more_scrim` 位于播放器根视图树内，承载广告静音、视频信息、超分与画面比例四项。`PlayerChromeCapabilities.hasMorePanelItems` 决定更多入口与面板条目的可见性；广告静音、超分或非默认画面比例任一有效时，`MobilePlayerChromeActionPolicy.shouldShowMoreIndicator` 让更多入口显示激活点并更新无障碍描述。面板展开期间暂停自动隐藏，关闭后由控制器恢复计时，并把焦点归还更多按钮；与选台、锁屏、EPG、错误卡的互斥和返回键顺序见[双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}})。

换台抽屉宽度由 `MobilePlayerChromeHudPolicy.resolveFloatingDrawerWidthPx` 计算：横屏按视口宽度的固定比例钳制在 `cb_drawer_panel_min_width` 与 `cb_drawer_panel_max_width` 之间；竖屏取视口可用宽度与 `cb_drawer_panel_portrait_max_width` 的较小值，并扣除圆角悬浮所需的外边距。`resolveFloatingDrawerInsets` 将稳定系统栏、挖孔与底部手势区叠加到 `cb_drawer_float_margin`，每次安全区变化都从资源基准幂等重算三边外边距，不累加历史值。抽屉宽度策略的数值与资源见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})；三段分类和行信息见[交互路由]({{< relref "/docs/develop/ui/routing-and-input" >}})。

## 5. 电视端界面现状

电视端是 `cb_canvas` 纯黑画布，内容位置遵守 5% Overscan。左侧分类轨有三态：未选中为浅灰文字、透明底；选中失焦为中性炭灰透底、白字；D-Pad 聚焦为纯白反色胶囊、黑字。频道砖按 16:9 排版，基准尺寸 313dp × 176dp。焦点用独立的 3dp 白色卡片描边 `tv_card_focus_stroke_width`，配 1.05 缩放（120ms，`AccelerateDecelerateInterpolator`）；EPG 与抽屉保持 2dp 描边，宽度由 `tv_focus_stroke_width` 或 `stage_focus_stroke_width` 承载。顶部白微高光从 14% 衰减到 2%。

播放器覆盖层的控件语义零蓝：紧凑台号换台抽屉、反色聚焦胶囊、广告徽章中性白、进度与加载指示器纯白，只有时间类控件保留 tnum。四态按第 6 节契约切换，播放状态与焦点框独立表达。

双端加载动画、动态主文案与左上角只读日志插槽的排版、明画面衬底融合和尺寸分档见[播放器通用加载层]({{< relref "/docs/develop/ui/player-loading-overlay" >}})，精确尺寸归[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

## 6. 焦点与四态契约

### 6.1 手机端与共享控件

共享抽屉条目按 Normal、Selected、Focused、Focused + Selected 四态定义：底与描边分别走 `stage_drawer_item_*` 与 `stage_focus_stroke`，焦点框是独立于选中态的 2dp 白色描边。抽屉筛选 Chip 与手机分类胶囊按同一组状态给出底、描边与文字色，聚焦或选中时文字为纯白；频道行聚焦缩放使用共享 `cb_focus_scale`。白底错误主按钮填充纯白，聚焦时用 `cb_focus_outline` 与 `cb_surface_deep` 组成的中性高对比焦点框，宽度由 `stage_focus_stroke_width` 承载，按压时提高填充亮度，文字用 `stage_text_on_light`。

### 6.2 电视端四态

| 状态 | 频道砖与分类轨 | 红点与覆盖层 |
|---|---|---|
| Normal | 低存在感底，无描边或细描边 | 无红点 |
| Playing / LastPlayed | 常规底，不改焦点外观 | 右上角 `cb_live_red` 红点，独立于父态 |
| Focused | 3dp 白色 `tv_card_focus_stroke_width` 描边与 1.05 缩放；分类轨为纯白反色胶囊 | 红点按播放状态独立显示 |
| Playing + Focused | 焦点外观叠加播放态 | 反色底上红点保持 `cb_live_red`，不被父态染色或隐藏 |

焦点框只表达当前焦点位置，播放状态由红点表达，两者独立切换。电视语义控件不引用 `mobile_*` 或蓝系控件语义；频道身份色属于内容色，按 `ChannelCardPalette` 提供。存在缩放或外描边的卡片与容器，其父容器按需关闭子视图裁剪；滚动列表关闭 padding 裁剪。频道卡的父容器由 Leanback 运行时生成，裁边结果列入真机核验。

## 7. 双端边界红线

- 电视端不引用 `mobile_*` 资源或手机策略常量；手机端不引用 `tv_*` 资源或电视策略常量。
- 共享资源统一用中立 `stage_*` 或 `cb_*` 语义名；`mobile_*` 与 `tv_*` 只出现在端侧布局与兼容入口。
- 播放器宿主按端装配：电视与手机原生播放页共用宿主基类，设备判定与输入交互留在子类；共用播放布局按端显隐手机控制层与触控捕获层。
- CCTV WebView 播放壳复用手机控制层与加载遮罩，与原生播放页共享触控外框。
- 调试源集的浮窗只在 debug 构建中存在，不复用生产资源，也不进入生产布局。

## 8. 验证边界

### 8.1 纯 JVM 静态项

- `ChannelCardPaletteTest` 覆盖全量频道、卫星频道与空分类下的双色渐变映射，断言没有第二套色表。
- `ChannelTitlePolicyTest` 覆盖 `CCTV-2财经` 与 `CCTV - 13 新闻` 的连字符归一与台号拆分。
- `TvUpdateFocusPolicyTest` 覆盖焦点顺序、强更左边界锁、单按钮自锁与失败复位。
- 源码守卫断言控件语义零蓝、抽屉色标只引用 `paletteFor`、绑定期间只调用 `resolveNow`、状态选择器顺序正确，以及红点不设置 `duplicateParentState`。

### 8.2 真机必验项

1. 电视红点亮画面可辨识度：`cb_live_red` 在极亮与极暗画面下的对比度，以及在 Playing + Focused 反色底上不被父态染色或隐藏。
2. 电视 EPG 与台号数字排版：时间类控件在目标 ROM 字体回退下滚动时稳定等宽，台号保持非等宽排版。
3. 电视频道卡 1.05 缩放裁边：白色 3dp 焦点框在 Leanback 运行时父容器内是否被裁切。
4. 电视 HUD Overscan：频道名、广告徽章、状态胶囊与切台 OSD 的 5% 边距在真实电视上的边缘观感。
5. 强更与失败重试 D-Pad 路径：边界锁、焦点回位与全部可见按钮的左右互达。
6. 极亮画面可读性：半透面板文字、纯白进度与加载指示器在亮画面切换下的对比度，以及白底错误主按钮中性高对比焦点框与深色文字的可辨识度。
7. 切台过渡帧耗：截帧与模糊在低端设备上的 GPU 与 Overdraw 开销，低版本纯色回退表现。
8. 手机悬浮换台抽屉：圆角与微高光在视频画布上的灰角残留、三边外边距在挖孔与手势屏上的裁切、禁用态对比度与实际手感。
9. 手机首页宽屏形态：16:10 砖与标题在宽屏布局下的溢出和分栏层级。
