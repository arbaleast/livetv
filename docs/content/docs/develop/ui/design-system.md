---
title: 视觉基线、焦点体系与浮层共用边界
linkTitle: 视觉基线与焦点体系
description: Cinematic Broadcast 落地后的纯黑画布、零蓝控件语义、四层语义色、主题绑定、频道身份色、首页 Hero、共享材质、双端焦点四态与验证边界
weight: 55
params:
  doc_status: implemented
---

LiveTV 双端界面的视觉基线是 Cinematic Broadcast：纯黑画布、控件语义零蓝，频道身份色只来自 `ChannelCardPalette` 的确定性双色渐变。电视端与手机端共用同一组色板与部分布局，按端读取各自的语义层。双端入口分流与按键仲裁见[双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}})，加载层的状态机与解码细节见[播放器通用加载层]({{< relref "/docs/develop/ui/player-loading-overlay" >}})，节目单界面见[电视端 EPG 界面]({{< relref "/docs/develop/ui/epg-tv" >}})与[手机端 EPG 界面]({{< relref "/docs/develop/ui/epg-mobile" >}})。资源 token 的精确数值统一列在[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，本页只写符号名、状态契约与必要的量级。

## 1. 视觉原则与边界

Cinematic Broadcast 把内容色与控件语义分开。首页、目录、播放器覆盖层与设置页统一以 `cb_canvas` 为纯黑画布；电视端通过 `tv_canvas` 等别名消费同一语义。控件语义只用白、炭灰与反色胶囊，蓝色不进入交互强调、焦点、选中、进度、按钮或水波纹。`cb_live_red` 只表达正在播放，不因焦点、选中或父容器状态改变含义。

频道身份色有唯一来源：`ChannelCardPalette.paletteFor(channelId, displayName, category)` 按稳定优先级返回双色渐变端点。电视端频道砖、手机首页频道砖、手机换台抽屉左侧的 `cb_drawer_accent_bar_width` 色标以及无尾帧时的 Hero 渐变底共用这一结果，不存在第二套逐频道色表。

| 范围 | 明确约定 |
|---|---|
| UI 技术栈 | 不引入 Compose 与 Material3，沿用 View、XML 布局与现有主题；TV 首页使用 Leanback |
| 主题能力 | 不实现浅色主题、动态换肤或运行时切主题，主题只在 Manifest 静态绑定 |
| 字体与单位 | 不引入多字体包；不使用按设计稿宽度缩写的 mpx 单位；`tnum` 只服务时间类数字控件 |
| 视频与材质 | 视频由独立合成层承载，View 层实时模糊作用不到直播帧；浮层使用深色半透明面板、细描边与渐变 Scrim，切台过渡只对上一台尾帧做一次截帧与模糊 |
| 焦点预览 | 不实现焦点实时小窗预览，卡片焦点只通过描边、缩放与反色表达 |

当前沿用 View/XML、AppCompat 与 Leanback，是为了保持单模块双端（TV 与手机）UI 体系及焦点链路一致，控制存量页面迁移成本与 APK/构建开销，并贴合暗色全屏播放器的自定义视觉，避免先引入 Material3 后再大面积覆盖默认样式。`androidx.leanback` 官方已进入弃用/维护状态，当前继续作为存量 TV 首页的稳定维护方案保留；这不代表 Compose for TV 不可用，后续新增独立复杂 TV 页面时可单独评估。

## 2. 主题与四层语义色

### 2.1 主题继承与宿主绑定

| 主题 | 父主题 | 绑定宿主 | 关键设定 |
|---|---|---|---|
| `Theme.LiveTv` | `Theme.Leanback` | 应用、`MainActivity` 与电视首页 | 深色背景，电视中立语义，`tv_accent` 解析为 `cb_focus_outline` 纯白 |
| `Theme.LiveTv.Mobile` | `Theme.AppCompat.NoActionBar` | `MobileMainActivity`、全屏设置页与点播三级页面 | 状态栏透明、深色导航栏、挖孔区域按短边裁切 |
| `Theme.LiveTv.Player` | `Theme.AppCompat.NoActionBar` | 手机原生播放页、网页兜底播放页与点播播放页 | 全屏黑底、状态栏与导航栏透明、挖孔区域按短边裁切 |
| `Theme.LiveTv.TvPlayer` | `Theme.LiveTv.Player` | `TvPlayerActivity` | 继承全屏播放设定，背景与控件语义落到 `tv_*` |

主题绑定来自 Manifest 静态声明，代码中没有 `setTheme` 切换路径。电视主题与手机主题各自独立。`Theme.LiveTv.Mobile` 与 `Theme.LiveTv.Player` 的 `colorAccent` 取 `cb_focus_outline`，`colorControlActivated` 与 `colorControlNormal` 分别取 `cb_progress_fill` 与 `cb_progress_track`；两套主题都不引用 `tv_*`。电视播放主题使用 `tv_progress_fill` 与 `tv_progress_track`，其强调名仍是中性白。

### 2.2 四层语义与蓝色残留边界

| 层 | 命名 | 职责 | 端侧约束 |
|---|---|---|---|
| 原始色板 | `palette_*` | 承载大多数原始色值与透明色阶 | 不直接进布局 |
| 共享语义 | `stage_*` | 双端共享控件、文字、表面与抽屉复用 | 共享代码只引用这一层或 `cb_*` |
| 端语义 | `mobile_*`、`tv_*` | 端侧布局与兼容入口 | 电视端不引用 `mobile_*`，手机端不引用 `tv_*` |
| 影院语义 | `cb_*` | 画布、控件、反色、进度、直播红与浮层材质 | 控件语义零蓝；频道身份色由 `ChannelCardPalette` 单独提供 |

`stage_accent` 与 `mobile_accent` 仍指向 `palette_accent` 的蓝色，`accent` 与 `brand_primary` 也只服务图标或品牌 Banner，不用于焦点、选中与按钮。`tv_accent` 解析为 `cb_focus_outline`。`cb_live_red`、`cb_progress_fill` 与 `cb_progress_track` 遵循第 1 节的语义边界。

固定透明度的浮层材质直接定义在影院层，例如 `cb_card_glint_top`、`cb_card_glint_bottom`、`cb_hero_badge_surface`、`cb_drawer_text_normal` 与 `cb_dock_scrim_bottom`；它们不从 `palette_*` 中转，也不作为端侧颜色入口。原始色与长生命周期的端颜色放在 `palette_*`，共享控件语义优先放 `stage_*` 或 `cb_*`。

### 2.3 频道身份色与文字字阶

`ChannelCardPalette.paletteFor(channelId, displayName, category)` 是频道身份内容的唯一色源。映射按稳定频道编号、显示名称、分类和默认色板的固定顺序回退，不依赖台标图片。电视频道砖、手机首页频道砖、换台抽屉侧边色标与 Hero 无帧兜底都复用同一个结果。

电视标题先经 `ChannelTitlePolicy.normalizeHyphen` 归一化，再得到 `CCTV-1`、`CCTV-13` 这样的紧凑台号；主标识显示在频道砖左下大号粗体位置。台号不启用 `tnum`，避免数字字形差异被误读为播放状态。数字等宽只用于时间类控件，手机端统计数字也可使用等宽字体族。共享字阶走 `stage_text_*`，电视独立字阶走 `cb_tv_text_*`；字号与行高档位见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

## 3. 共享组件与浮层材质

### 3.1 手机首页 Hero 与宽屏网格

首页顶部是当前频道的单张 Hero，不铺设多张轮播；标题与当前节目行分别绑定，空 Hero 展示中性的无历史提示，不用本地伪造的推荐内容补齐。Hero 与分类胶囊作为全宽行进入首页列表。

`MobileChannelList` 的 `gridSpanCount` 按可用宽度与单卡下限计算频道砖列数；`homeGridSpanCount`、`homeGridSpacingDp` 与 `resolveNavigationMode` 决定宽屏与窄屏的列数、间距及分类导航形态；`homeHeroHeightDp` 按屏高计算 Hero 高度。列数只看可用宽度，不根据设备方向写死；频道砖宽高比、具体阈值与兜底值见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

首页氛围背景由 `HomeAmbientBackdrop` 托管。`applyBoundsClip` 对根层、实景帧、融黑层与渐变层统一设置 `BOUNDS` 轮廓裁剪，并关闭根容器的子视图溢出；`setFrameBitmap` 用 `TransitionDrawable` 完成交叉淡入，`clearFrame` 取消进行中的动画并隐藏实景帧，`applyFrameCrop` 委托 `HeroFrameVisualPolicy.centerCropTransform` 写入 `ImageView.MATRIX`。`HeroFrameVisualPolicy` 负责四边近黑连续区域探测与居中偏上裁切，暗边裁剪有比例上限，具体数值见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。无有效尾帧时只降级为当前频道身份色渐变，不借用其他频道的帧。

### 3.2 Hero 尾帧缓存与隐私边界

`HeroFrameCache` 以频道 ID 为键，在进程内分别保留当前帧与环境光晕帧的 LRU，在磁盘的 `cacheDir/hero_frames/` 下保存一张位图与同名 `.meta` 元数据文件。位图文件名由 `HeroFrameCachePolicy.safeFileName` 生成，使用频道 ID 的 SHA-256 摘要，避免路径穿越与非法字符；临时文件以 `.tmp` 结尾。缓存条数、字节上限、长边像素、JPEG 质量、抓帧延迟与节流间隔在[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})中唯一维护，磁盘与内存的归属及保留周期见[数据架构的存储边界总表]({{< relref "/docs/develop/data#storage-boundary-table" >}})。

缓存只接收有效画面：`HeroFrameCachePolicy.analyzeFrame` 与 `isValidFrame` 剔除全黑、近黑无细节和单色异常帧，读取时再以 `channelMatches` 校验频道身份。保存链路先写临时位图与临时元数据，再原子改名；编码或改名失败时清理临时文件，保存成功后按最近写入时间裁剪条目与总字节，并删除残留临时文件和没有对应位图的孤立 `.meta`。

抓帧只发生在前台播放的受控时机：退出或进入后台前补抓，首帧稳定后按基准延迟抓取，后续补抓受节流限制。首页不轮询截图，不通过切换渲染器或重新拉流获取画面。缓存只保存不透明位图，不保存原始响应、播放地址、播放 URL、Cookie 或请求头。

`HeroFrameCache.clear(channelId)` 同步删除该频道的内存帧、磁盘位图与 `.meta`，供缓存维护调用；当前界面没有独立的“清理单频道缓存”按钮。缓存位于应用私有 `cacheDir`，由清应用缓存或卸载进程回收，覆盖安装沿用现有目录，不做额外迁移。

### 3.3 手机全屏设置页与外壳

`MobileSettingsActivity` 以全屏页面承载手机端设置：根层 `FrameLayout` 提供 `mobile_background` 底色，内部 `NestedScrollView` 允许内容滚动；`MobileSettingsActivity` 在 `applyEdgeToEdgeInsets` 中处理系统栏、挖孔、输入法（IME）与横向边距，并在宽屏按 `mobile_settings_max_width` 限制内容列宽后居中。`mobile_settings_bottom_padding` 保证底部留白。

页面内容由分组标题与 `bg_settings_card` 卡片组成。卡片使用 `mobile_card_background`、`mobile_card_stroke` 与圆角轮廓，`addCard` 开启 `clipToOutline`；行模板 `item_settings_value_row` 与 `item_settings_switch_row` 统一提供图标徽章、最小行高、标题与副标题字阶、内边距与右箭头或开关，具体数值见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。入口分组为元数据服务配置，随后是“播放与增强”“外观与交互”“工具与诊断”“应用更新”；每一项复用既有偏好键与业务入口，不展示未实现的假开关。应用更新分组提供“检查更新”值行与“自动检查更新”开关行，后者复用 `auto_check_update_enabled` 键（默认开启）。检查更新行订阅 `AppUpdateCoordinator.state`：后台下载中显示“下载中 XX% · X.X MB/s”，本地缓存或整包就绪时显示“安装包已就绪”；点击优先通过 `AppUpdateFlowController.reconnectIfActive()` 恢复当前升级 BottomSheet，无活跃任务后再发起手动检查。安装回流与弹窗状态见第 3.4 节。

### 3.4 双端升级弹窗

应用更新弹窗以更新日志内容为主体，标题、版本信息与操作区固定。双端共用 `AppUpdateCoordinator.State`、`AppUpdateChangelogParser` 与 `AppUpdateUiPolicy` 的状态和展示口径，各自持有本端资源与交互；日志分组与解析规则见 [Release Notes 编写与接入]({{< relref "/docs/develop/release-notes" >}})，精确阈值见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

#### 手机端高容积 BottomSheet

- **形态与 Token 隔离**：`MobileUpdateDialog` 使用 Material `BottomSheetDialog`，在透明窗口与透明 `design_bottom_sheet` 之上放置 `bg_mobile_update_dialog` 暗炭色顶部大圆角内容根；弹层形态与外观和 `MobileAppDialogs` 同源。布局沿用 `bg_mobile_update_dialog`、`bg_mobile_update_progress`、`bg_mobile_update_primary_button` 与 `bg_mobile_update_secondary_button` 资源命名，只消费 `cb_*` 与共享字阶，不引用 `tv_*` 或电视策略常量，不写硬编码十六进制色值与裸 `sp`；`Phase4BGuardTest` 约束手机更新布局与资源的 Token 化。
- **自适应高度**：`AppUpdateUiPolicy.mobileSheetLayout()` 以可用视口高度、顶栏与吸底操作区加两条分隔线和根容器上下安全区组成的固定高度、日志自然高度为输入。常规视口下，默认高度在“固定高度 + 80 dp 日志视口”与“可用视口 74%”之间按内容贴合；当固定区加最小日志视口已高于 74% 时以最小内容高度为准，并钳制在可用高度内。展开高度取可用视口 91% 且不低于默认高度。可用视口为窗口高度减去状态栏或挖孔顶部安全区。`MobileUpdateDialog` 先测量顶栏、吸底区与日志容器，再设置根容器高度；`ScrollView` 仍为 `height=0dp`、`weight=1`，不依赖 `WRAP_CONTENT`。展开与收起使用 220 ms `ValueAnimator`。
- **三段结构**：固定顶栏展示标题、版本演进胶囊（当前版本 → 新版本）、包体大小与可选的“已下载就绪”标签；中部是结构化更新日志滚动区，底部以轻柔暗角渐隐提示；吸底操作区固定，不随长日志滚动。
- **溢出与暗角**：默认态日志内容高度超过默认日志视口时显示“展开阅读”，展开态显示“收起”，默认态未溢出时隐藏该按钮。日志内容超过当前视口时才在日志容器底部追加 44 dp 留白；底部渐隐暗角仅在 `canScrollVertically(1)` 为 true 时显示，未溢出或滚到底部时隐藏。
- **单容器状态机**：吸底操作区在同一容器内原位切换。待下载态显示“立即更新”；本地同版本安装包已校验通过时显示“已下载就绪 / 立即安装”；下载中显示进度条、百分比、已下载与总字节、平滑速率与镜像序号；校验就绪时显示安装提示并拉起安装；失败态按 `FailureKind` 显示可读原因与重试；签名冲突态显示原因、分享、导出与关闭。强更态隐藏忽略版本，并将次按钮设为退出应用。
- **关闭、返回与后台重连**：弹窗统一 `setCanceledOnTouchOutside(false)` 并关闭拖拽。非强更态下载中点击“后台下载”或按返回键只收起弹窗并给轻提示，不中断协调器内的下载；显式点击“取消下载”才中止。强更态锁定返回与关闭。手机设置页“检查更新”行的实时摘要与点击重连见第 3.3 节。
- **签名冲突与导出**：签名不一致时在弹窗内原位展示原因；手机端提供经 `FileProvider` 的 `ACTION_SEND` 分享与经 `ACTION_CREATE_DOCUMENT` 的系统保存框导出，授权路径沿用 `res/xml/file_provider_paths.xml` 的 `cache-path="updates/"`，导出文件名由 `AppUpdateUiPolicy.exportFileName()` 归一为 `livetv-<versionName>-release.apk`。不改变 `cacheDir/updates/`，不新增存储权限，`AppCacheManager` 继续硬排除 `updates/`。

#### 电视端 16:9 双栏分屏

- **宿主与比例**：`TvUpdateDialog` 保持全屏半透明 Dialog 宿主、`tv_*` 与 `stage_text_*` 语义隔离和 `TvThemeGuardTest` 守卫。`dialog_tv_update.xml` 的暗卡按屏幕宽高减去 `tv_overscan_horizontal` / `tv_overscan_vertical` 后的可用区域动态计算 16:9 尺寸，内部分为 37% 左栏与 63% 右栏。
- **左栏与右栏**：左栏承载标题、版本演进、包体积与就绪标签、下载状态与速率、失败或签名冲突说明，以及纵向排列的遥控器操作按钮；右栏为可聚焦滚动的结构化更新日志面板，带焦点描边、滚动条与滚动提示。TV 端不提供安装包分享或导出，签名冲突态只显示“需卸载当前版本后重新安装”。
- **跨栏焦点**：初始焦点落在左栏主操作按钮。左栏任意可见按钮按右键进入右栏日志滚动区；右栏上下键通过 `smoothScrollBy` 按约 80% 视口高度平滑翻页，左键返回左栏当前可见主入口。`TvUpdateFocusPolicy.verticalNeighbors()` 维护左栏上下邻接，`preferredEntry()` 给出右栏返回目标；状态切换时由 `ensureValidFocus()` 仅在当前焦点失效时校正，避免下载进度刷新把焦点从日志阅读区抢走。
- **返回与焦点归还**：返回键沿用既有电视契约，非强更态下载中按返回取消下载，强更态锁定返回；弹窗关闭后由 `FocusRestorePolicy` 在宿主存活、抽屉关闭且错误卡不可见时归还浏览页焦点。

#### 状态流、安装前检查与非目标

- **进程级状态流**：`AppUpdateCoordinator.state` 为进程级 `StateFlow`，宿主通过 `AppUpdateFlowController.attach()` / `detach()` 订阅与解绑，`reconnectIfActive()` 用于从设置页或首页重新打开当前下载或就绪弹窗；宿主重建时重新订阅当前状态即可接回；`onHostDestroyed()` 只解除宿主订阅，不取消协调器内的下载任务。
- **缓存预检与下载状态**：`Available` 携带 `cachedApkFile`，探测复用 `findPendingApk` 与 `isApkValid`；命中的安装包可直接安装。`Downloading` 携带 `speedBytesPerSec`；速率使用 2 s 滑动窗口、500 ms 上报与更新节流和 500 ms 最小跨度。`Failed` 使用 `FailureKind` 区分网络或镜像不可达、包体完整性、存储空间不足与未知错误。
- **秒停取消**：`cancelDownload()` 设置取消信号并调用 `AppUpdateHttpClient.cancelActiveDownload()`，由客户端活动连接引用执行 `HttpURLConnection.disconnect()`，无需等待读取超时。
- **签名预检**：拉起系统安装器前，使用 minSdk 28+ 的 `PackageManager.GET_SIGNING_CERTIFICATES` 读取当前应用与待装 APK 的 `signingInfo`；`ApkSignaturePolicy` 对证书 SHA-256 摘要做单签名、多签名与轮换历史比对，任一侧缺失或无法解析时 fail-closed。不一致返回 `AppUpdateInstallResult.SIGNATURE_MISMATCH`，不拉起系统安装器。
- **非目标**：不引入 WorkManager、前台 Service、通知权限或 Markdown/HTML 解析库，不做 HTTP Range 断点续传，不修改 `update.json` schema 或发版签名字段。

### 3.5 通用加载层与切台过渡

直播起播、切台、重连、播中缓冲与点播起播共用 `WhaleLoadingView`，外层 `UniversalPlayerLoadingOverlay` 增加左下角只读日志插槽。加载层支持 `MAID` 与 `HOODIE` 两套角色动图风格，偏好键 `loading_character_style` 默认 `maid`，持久化于 `livetv_mobile_ui`；手机设置页“外观与交互”分组与电视端设置弹窗都可切换，点击后立即写入，重新提交加载请求时按新风格解码。低内存、解码失败或 `MINIMAL_SPINNER` 时降级为原生转圈，`PIP` 档只显示文字。完整状态机、四档尺寸、日志滚动与释放规则见[播放器通用加载层]({{< relref "/docs/develop/ui/player-loading-overlay" >}})，精确阈值见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

切台过渡对上一台尾帧执行一次 `PixelCopy` 截帧与模糊：支持 `RenderEffect` 的设备使用模糊效果，低版本回退纯色遮罩；撤幕时释放位图与模糊效果。过渡层、加载层与播放器浮层都不能获得焦点，触摸事件穿透到播放手势层。

### 3.6 换台抽屉、更多面板与播放控件

手机换台抽屉底板由 `FloatingDrawerSurfaceDrawable` 绘制：使用 `STROKE` 配 `drawRoundRect` 画圆角轮廓，并叠加顶部微高光；Paint 与 RectF 在构造时分配，Shader 只在尺寸变化时重建，绘制过程没有逐帧分配。三段分类槽固定等宽，没有频道的分类保留槽位并禁用。抽屉宽度由 `MobilePlayerChromeHudPolicy.resolveFloatingDrawerWidthPx` 计算，`resolveFloatingDrawerInsets` 将系统栏、挖孔与手势区叠加到 `cb_drawer_float_margin`，每次安全区变化都幂等重算三边外边距。数值见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

`view_mobile_player_chrome.xml` 的顶部与底部 Scrim 由 `cb_scrim_top_*`、`cb_scrim_bottom_*` 约束，当前节目名使用无框白色大标题，节目单入口与下一档辅助信息使用低对比次级样式。更多面板与更多入口的可见性由 `PlayerChromeCapabilities.hasMorePanelItems` 决定；广告静音、超分或非默认画面比例任一有效时，`MobilePlayerChromeActionPolicy.shouldShowMoreIndicator` 让更多入口显示激活点并更新无障碍描述。面板展开期间暂停自动隐藏，关闭后由控制器恢复计时并归还焦点。返回键与浮层互斥顺序见[双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}})。

### 3.7 `VodCachedSeekBar` 视觉 Token 与状态契约

共享进度条使用独立语义 Token，不改动既有 `cb_*` 主题定义，遵守 `TvThemeGuardTest` 的 `ac2c` 守卫；双端共用的 `view_mobile_player_chrome.xml` 与点播进度条资源不写硬编码十六进制色值或裸 `sp`，遵守 `ac2a` 守卫。禁止跨端互借 `mobile_*` 或 `tv_*` Token。精确数值见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

| 轨道层 | 语义 Token | 色值 | 用途 |
|---|---|---|---|
| 暗白底轨 | `cb_vod_seek_base_track` | 低透明度暗白语义 | 全宽平直圆角底轨，承载其余三层 |
| 内存缓冲 | `cb_vod_seek_mem_buffer` | `#61FFFFFF` | 浅灰白内存缓冲区间 |
| 磁盘缓存 | `cb_vod_seek_disk_cache` | `#9E7CB7D8` | 低饱和冰蓝磁盘缓存区间，与蓝色交互强调色解耦 |
| 已播 | `cb_vod_seek_played` | 纯白语义 | 已播放进度 |
| 起点刻度 | `cb_vod_seek_origin_tick` | `#66FFFFFF` | 拖拽起点幽灵刻度与磁吸回吸提示 |
| 游标 | `cb_vod_seek_cursor` | 纯白语义 | 细白竖线胶囊游标与外描边 |

三层状态按可见性切换尺寸，游标保持纯白竖线胶囊形态：

| 状态 | 轨道高度 | 竖线胶囊游标 |
|---|---|---|
| 空闲态 | `3 dp` | `2.5 × 14 dp`，无外描边 |
| 拖拽态 | `5.5 dp` | `3 × 18 dp`，加外描边 |
| TV 聚焦态 | `6 dp` | `3 × 18 dp`，加外描边与主题焦点环 |

底部渐变暗幕 `scrim_cb_bottom` 由 `cb_scrim_start`、`cb_scrim_mid` 与 `cb_scrim_end` 构成，四层轨叠加其明暗过渡段时需保持层间可分辨：冰蓝磁盘缓存与浅灰白内存缓冲在亮画面暗幕与暗画面暗幕上均须与纯白已播段区分。极亮与极暗画面下的对比度调优和描边透明度标注为待真机验收校准，校准结果落地后再登记到参数权威表。

## 4. 双端差异与红线

### 4.1 端侧差异

| 维度 | 电视端 | 手机端 |
|---|---|---|
| 首页载体 | `MainActivity` 载入 Leanback `MainBrowseFragment` | `MobileMainActivity` 使用 RecyclerView 网格与 Hero |
| 导航与安全区 | `tv_overscan_horizontal` / `tv_overscan_vertical` 安全区，焦点框与 D-Pad 可达性优先 | 系统栏、挖孔与手势区由 WindowInsets 填充，宽屏使用左侧分类轨 |
| 主要卡片 | 电视端横版频道砖，焦点缩放与独立焦点框 | 手机首页横版频道砖，Hero 实景帧与身份色渐变底 |
| 浮层形态 | 贴边不透明抽屉、节目单面板与错误卡，全部避开 Overscan | 悬浮圆角暗玻璃换台抽屉、贴边不透明节目单抽屉与融合底栏 |
| 输入与焦点 | 遥控器焦点移动、确定与返回键仲裁 | 点击、滑动、旋转与画中画，无焦点框 |
| 宿主装配 | `TvPlayerActivity` 继承 `NativePlayerHostActivity` | `MobileNativePlayerActivity` 与 `CctvWebPlayerActivity` 复用手机控制层 |

### 4.2 材质、安全区与宿主边界

实时画面上的目录与浮层采用伪玻璃材质：深色半透明面板、细描边和顶底渐变 Scrim。手机换台抽屉遵守 `cb_drawer_float_margin` 叠加安全区后的三边外边距；节目单抽屉保持贴边不透明与独立内部安全区，不套用换台抽屉的外边距。手机全屏设置页在系统栏、挖孔和 IME 变化时重新计算内边距，内容列宽不会超过 `mobile_settings_max_width`。

电视内容位置按 `tv_overscan_horizontal` 与 `tv_overscan_vertical` 留出安全区，覆盖频道名、广告徽章、状态胶囊、EPG 面板与错误卡。`Theme.LiveTv.Mobile` 与 `Theme.LiveTv.Player` 的挖孔区域按短边裁切，直播与点播样式布局按稳定 WindowInsets 摆放。双端共用 `activity_player.xml`，`mobile_chrome` 与 `view_tap_catcher` 由手机子类显式显示，电视宿主保持 `GONE`。

### 4.3 跨端红线

- 电视端不引用 `mobile_*` 资源或手机策略常量；手机端不引用 `tv_*` 资源或电视策略常量。
- 共享资源统一使用中立 `stage_*` 或 `cb_*` 语义名；`mobile_*` 与 `tv_*` 只出现在端侧布局与兼容入口。
- 控件语义不引入蓝色；频道身份色只来自 `ChannelCardPalette`，不维护逐频道色表。
- 主题只在 Manifest 静态绑定，不增加运行时切主题入口；手机与电视主题互不引用。
- 双端原生播放宿主共用 `NativePlayerHostActivity`，设备判定、遥控器按键、触控手势与浮层焦点留在各自子类；CCTV WebView 兜底复用手机控制层与加载遮罩。
- 调试浮窗只存在于 debug 源集，不复用生产资源，不进入生产布局。

## 5. 状态与跨端焦点契约

### 5.1 电视端四态

| 状态 | 频道砖与分类轨 | 红点与覆盖层 |
|---|---|---|
| Normal | 低存在感底，无焦点描边 | 无红点 |
| Playing / LastPlayed | 常规底，不改焦点外观 | 右上角 `cb_live_red` 红点 |
| Focused | `tv_card_focus_stroke_width` 白色描边与 `tv_card_focus_scale` 缩放；分类轨为纯白反色胶囊 | 红点按播放状态独立显示 |
| Playing + Focused | 焦点外观叠加播放态，红点仍独立显示 | 红点在反色底上保持 `cb_live_red`，不被父态染色或隐藏 |

焦点框只表达焦点位置，播放状态由红点表达，两者独立切换。存在缩放或外描边的卡片与容器，其父容器按需关闭子视图裁剪；滚动列表关闭 padding 裁剪。频道卡的父容器由 Leanback 运行时生成，裁边结果需要在真机核验。红点不能通过 `duplicateParentState` 跟随父级状态。

### 5.2 手机端与共享控件

共享抽屉条目按 Normal、Selected、Focused、Focused + Selected 四态定义：底与描边分别使用 `stage_drawer_item_*` 与 `stage_focus_stroke`，焦点框是独立于选中态的 `stage_focus_stroke_width` 白色描边。抽屉筛选 Chip 与横屏合并顶栏的分类胶囊按同一组状态给出底、描边与文字色，聚焦或选中时文字为纯白；手机影视页的极简文字 Tab 以字重与文字颜色区分选中态；频道行聚焦缩放使用共享 `cb_focus_scale`。

白底错误主按钮填充纯白，聚焦时使用 `cb_focus_outline` 与 `cb_surface_deep` 组成的中性高对比焦点框，宽度由 `stage_focus_stroke_width` 承载，按压时提高填充亮度，文字使用 `stage_text_on_light`。

### 5.3 浮层状态与竞态边界

| 组件 | 状态入口 | 关键状态契约 |
|---|---|---|
| 播放器控制层 | `MobilePlayerChromeController` | 触控轻触显隐；浮层展开期间暂停自动隐藏；进入错误态后自动隐藏计时暂停，恢复播放或切台离开错误态后立即收起错误卡；关闭抽屉、面板与更多层后焦点归还对应入口，详细层级见路由页 |
| 换台抽屉 | `MobilePlayerChromeController` 与选中分类 | 固定双 Tab 分类（央视 / 芒果）与单层胶囊滑块；空分组展示空态不回退“全部”；非触控端确定键与触控点击都先派发选台再收起，非错误态点击当前频道只收起不重复派发 |
| 更多面板 | `PlayerChromeCapabilities`、`MobilePlayerChromeActionPolicy` | 能力项不足时隐藏入口；广告静音、超分或非默认画面比例任一有效时显示激活点；展开暂停自动隐藏，关闭恢复计时并归还焦点 |
| 加载层 | `PlayerLoadingRequest`、`PlayerLoadingDebounceController` | 五类场景中 `INITIAL_LOAD`、`CHANNEL_SWITCH`、`RECONNECTING` 立即展示，`BUFFERING` 与 `backgroundLit = true` 延迟确认；展示后保留最短窗口；日志更新不重置防抖；`onStop` 与 `onDestroy` 取消待执行任务 |
| 错误态 | 播放页错误卡与 `PlaybackState` | 错误卡可见时自动隐藏暂停、焦点不归还主列表；重试、切台恢复播放后收起错误卡并恢复自动隐藏 |

电视升级弹窗的焦点顺序、强更锁与失败复位由 `TvUpdateFocusPolicy` 托管；升级弹窗关闭后的浏览页焦点只在宿主存活、抽屉关闭且错误卡不可见时归还，规则见 `FocusRestorePolicy`。

### 5.4 焦点恢复与清理

电视主浏览页从播放页返回时复用原 Adapter 与视图状态，刷新目录时由 `FocusRestorePolicy` 按分类标识与频道 ID 恢复焦点。升级弹窗关闭后同样经该策略判定再归还焦点。返回键在锁屏、更多面板、选台抽屉、节目单抽屉之间逐层关闭并归还焦点，顺序与按键仲裁见[双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}})。

手机端没有焦点框；按压反馈由触控状态、选中态与缩放共同表达。播控顶栏、底栏、锁屏、错误卡核心操作按钮以及 EPG 入口（`chrome_epg_next_btn`）统一复用 `SpringMotionHelper` 提供的按压缩放反馈：按下（`ACTION_DOWN`）缩至 `0.90f` 并将透明度降至 `0.70f`，抬起或取消时弹性回弹至 `1.0f` / `1.0f`；该反馈不消费触摸事件、保留既有 ripple 与 `state_pressed` 背景，在控件禁用态或系统关闭动画（`animationsEnabled` 为 `false`）时不触发缩放插值。旋转时只重算安全区与内边距，不重建 Activity、不销毁播放器；这一步与画中画准入由 `PlayerTransitionAndPipPolicy` 约束，细节见路由页。

`VodCachedSeekBar` 三态尺寸、独立语义 Token 与 `scrim_cb_bottom` 对比度校准口径见第 3.7 节。

## 6. 验证边界

### 6.1 纯 JVM 单测与静态守卫

- `ChannelCardPaletteTest` 覆盖频道、卫星频道与空分类下的双色渐变映射，断言不存在第二套逐频道色表；`ChannelTitlePolicyTest` 覆盖 `CCTV-2财经`、`CCTV - 13 新闻` 的连字符归一与台号拆分。
- `Phase4BGuardTest` 断言手机更新布局与更新资源不写死十六进制色值和裸 `sp`、不借用电视 Token，并约束 BottomSheet 结构、版本与就绪标签、进度详情、滚动暗角与导出分享入口；`TvThemeGuardTest` 断言电视布局不写死色值与字号、旧蓝色控件 token 不回流、主题与控件语义走中性 token、频道砖引用 `paletteFor` 与 `normalizeHyphen`、远程焦点不受引用的手机策略影响，并约束双栏更新布局与焦点链。
- `TvUpdateFocusPolicyTest` 覆盖左栏纵向邻接、强更边界锁、单按钮自锁、右栏返回首选入口与各状态焦点兜底；`FocusRestorePolicyTest` 覆盖弹窗关闭后的焦点归还条件。
- `AppUpdateChangelogParserTest` 覆盖整行分组标题、行首符号剥离、空分组丢弃与旧版无分组降级；`AppUpdateSpeedEstimatorTest` 覆盖 2 s 滑动窗口、500 ms 更新节流与最小跨度；`ApkSignaturePolicyTest` 覆盖单签名、多签名、密钥轮换历史与 fail-closed。
- `AppUpdateUiPolicyTest` 覆盖默认按内容贴合、74% 上限、80 dp 最小日志视口、极窄视口钳制、展开态 91% 与展开按钮显隐；`AppUpdateCoordinatorTest` 覆盖进程级状态流、缓存预检、下载速率、取消连接钩子与失败分类；`AppUpdateFlowControllerTest` 覆盖后台重连、缓存直达安装、签名冲突透传与宿主销毁不断流。
- `MobileHomeLayoutGuardTest` 覆盖列数、Hero 高度、分类轨切换与布局 token；`MobileSettingsActivityTest` 覆盖设置页注册、`adjustResize`、边到边内边距、卡片轮廓与设置行模板；`MobilePlayerChromePolicyTest` 覆盖抽屉宽度、安全区内边距与更多入口激活点；`MobileLoadingScenePolicyTest` 覆盖加载层场景与档位。
- `HeroFrameCachePolicyTest` 覆盖安全文件名、LRU 条目与字节裁剪、孤立文件、近黑与单色帧拒收及频道匹配；`HeroFrameVisualPolicyTest` 与 `HeroAmbientBlurPolicyTest` 覆盖暗边裁剪、偏上锚点与氛围图；`HomeAmbientBackdropTest` 覆盖 `BOUNDS` 裁剪、交叉淡入与空帧清理。
- `PerfReleaseIsolationGuardTest` 断言 debug 浮窗与生产源集隔离，`TvThemeGuardTest` 同时检查共享控制层没有引入手机专属依赖。

### 6.2 真机必验项

1. 电视红点亮画面可辨识度：`cb_live_red` 在极亮与极暗画面下的对比度，以及 Playing + Focused 反色底上不被父态染色或隐藏。
2. 电视节目单与台号排版：时间类控件在目标 ROM 字体回退下保持等宽，台号保持非等宽。
3. 电视频道砖焦点缩放裁边：`tv_card_focus_stroke_width` 白色焦点框在 Leanback 父容器内不被裁切。
4. 电视 Overscan：频道名、广告徽章、状态胶囊、EPG 面板、错误卡与升级弹窗在真实电视上的边缘观感。
5. 电视升级与强更 D-Pad 路径：边界锁、焦点回位与全部可见按钮的左右互达。
6. 极亮画面可读性：半透面板文字、纯白进度、加载指示器与白底错误主按钮的焦点框可辨识度。
7. 切台过渡帧耗：低端设备截帧与 `RenderEffect` 模糊的 GPU 与 Overdraw 开销，低版本纯色回退表现。
8. 手机悬浮换台抽屉：圆角与微高光在视频上的灰角残留，挖孔与手势屏上的三边外边距、禁用态对比度与手感。
9. 手机首页宽屏形态：手机频道砖、Hero 高度与标题在宽屏布局下的溢出和分栏层级，以及首页氛围背景在根层、状态栏与底部的裁剪和交叉淡入。
10. 手机全屏设置页：窄屏、横屏、挖孔屏与 IME 弹出时的边到边内边距、滚动、内容列宽上限、卡片圆角与设置行点击反馈。
11. 手机更新 BottomSheet：短日志按内容贴合、默认上限 74%、展开 91%、80 dp 最小日志视口、展开与收起显隐、底部暗角随滚动、安全区与极窄横屏下的按钮可点击性；电视双栏更新弹窗的 16:9 尺寸、Overscan、37/63 布局与全状态焦点链。
12. 加载层动态切换：手机设置页与电视设置弹窗切换 `MAID` 与 `HOODIE` 后立即生效、跨重启保留，以及加载中切换、低内存降级、PiP 小窗与 TV 焦点穿透。
13. Hero 尾帧缓存与隐私：有效帧入缓存、无效近黑帧拒收、退出前后补抓、断网与清缓存后的回退，以及不跨频道借用尾帧。
14. 手机更新重连与签名冲突：后台下载中切到设置页后点击检查更新行的状态摘要重连、本地缓存免重复下载、签名冲突时的分享与系统保存框导出、强更态锁定返回与关闭。

## 7. 设置页“缓存管理”双页信息架构与视觉 Token

归类与硬排除边界见[应用级缓存管理归类与清理边界]({{< relref "/docs/develop/data#cache-management-boundary" >}})，容量上限与只读统计契约见[VOD 磁盘媒体缓存]({{< relref "/docs/develop/player/vod-media-cache" >}})。

### 7.1 信息架构

- 设置首页「工具与诊断」分组提供「缓存管理」入口，副文案展示三类缓存总占用；返回设置页时 `onResume` 异步刷新占用数据，避免展示过期总量。
- 一级总览页（`MobileCacheManagementActivity`）：顶部大字号展示总实际占用，不展示 `384 MiB` 配额分母；其下为自定义多段圆角占比条 `CacheUsageBarView`，段宽按真实字节比例切分，小占比段设最小可见段宽防止消失；圆点分类列表卡片列出点播媒体缓存、海报与首帧、目录与元数据三类，点播媒体缓存带右箭头进入二级页，海报与首帧、目录与元数据点击弹确认执行单项清理；底部悬浮深灰胶囊「清理可回收缓存」按钮。
- 二级详情页（`MobileVodCacheDetailActivity`）：顶部展示「当前占用 | 缓存上限」；`CacheUsageBarView` 配额模式由高饱和冰蓝活跃占用、低饱和冰蓝可回收占用与暗轨剩余配额三段构成；活跃与可回收一行明文说明；「缓存上限」四档选择卡提供 `256 MB` / `384 MB` / `512 MB` / `1 GB` 四档（容量口径分别为 `256 MiB` / `384 MiB` / `512 MiB` / `1 GiB`）；「按来源查看」明细卡展示各来源占用并支持单来源清理非活跃项；底部悬浮「清理点播缓存」按钮。

### 7.2 视觉 Token 与守卫约束

- 沿用 `MobileSettingsActivity` 的 `@color/mobile_background`、`bg_settings_card`、`mobile_card_background`、`mobile_card_stroke` 与 `item_settings_value_row` 等既有样式与行模板；双页布局零硬编码十六进制色值与裸 `sp`，遵守 `ac2a` 守卫。
- 独立语义色 Token 集中在 `colors.xml`：`mobile_cache_bar_vod`（可回收低饱和冰蓝）、`mobile_cache_bar_vod_active`（活跃高饱和冰蓝）、`mobile_cache_bar_poster`、`mobile_cache_bar_metadata`、`mobile_cache_bar_track`（暗轨）、`mobile_cache_fab_bg`、`mobile_cache_fab_stroke`、`mobile_cache_chip_selected_bg`、`mobile_cache_chip_selected_stroke`、`mobile_cache_divider`；未改动既有 `cb_*` 定义，守住 `TvThemeGuardTest` 的 `ac2c` 守卫，手机端不引用 `tv_*`。
- `CacheUsageBarView`、`MobileCacheManagementActivity` 与 `MobileVodCacheDetailActivity` 已登记 `TvThemeGuardTest` 的 `allowedMobile` 白名单；容量档位与占比条参数见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

## 8. 手机端统一弹窗与表单控件契约

手机端原生弹窗与设置页表单控件已统一收敛至深炭卡片视觉体系，同时保持电视端既有焦点链与弹窗零回归。

### 8.1 统一弹窗组件与三类形态（`MobileAppDialogs`）

`ui/mobile/MobileAppDialogs.kt` 以 `MobileUpdateDialog` 的透明窗口与深炭圆角卡片（与 `bg_settings_card`、`bg_mobile_update_dialog` 同源表面与描边）为视觉基准，基于 `material:1.12.0` 与 `AppCompat`，统一替代手机端分散调用的 `android.app.AlertDialog` 与 `androidx.appcompat.app.AlertDialog`：

- **单选列表（`showSingleChoiceSheet`）**：用于 `MobileSettingsActivity` 的“加载动图样式”“直播画质增强”“点播画质增强”等单选场景；使用 `bg_mobile_bottom_sheet.xml`，包含顶部抓手条、标题、选项高亮选中态与右侧勾选标记，点选即生效并自动收起。
- **二次确认（`showConfirm`）**：用于 `MobileCacheManagementActivity` 与 `MobileVodCacheDetailActivity` 的清理与调小上限确认弹窗，以及 `MobileSettingsActivity`「工具与诊断」分组中“导入设置配置”的两阶段预览确认弹窗；使用居中深炭卡片 `bg_mobile_dialog_card.xml`，包含标题、说明文案与底部等宽双胶囊按钮（次操作 `bg_mobile_dialog_btn_secondary.xml` + 主操作 `bg_mobile_dialog_btn_primary.xml` 或危险操作 `bg_mobile_dialog_btn_danger.xml`）。
- **表单输入（`showForm` / `createRoundedInput`）**：用于 `MobileSettingsActivity` 的“TMDB 数据源”配置编辑器；以深色圆角输入框（`bg_mobile_dialog_input.xml`）替代系统默认下划线 `EditText`，内置 `ScrollView` 与 `SOFT_INPUT_ADJUST_RESIZE` 适配，保留提交前输入校验拦截与错误提示。
- **清理冗余入口**：已移除 `MobileSettingsActivity` 中未再使用的 `showVodCacheClearDialog()` 与 `clearVodCache()` 死代码。

### 8.2 双端共用与电视端零回归边界

- **双端共用诊断弹窗（`VodPlaybackDiagnosticsDialog`）**：已去除系统 `AlertDialog` 默认外框（透明窗口背景）并为底部三枚操作按钮关闭 `isAllCaps`，保持深炭圆角一致；未改动既有 D-Pad `requestFocus()` 焦点链，未在类内引入 `isTvDevice` 分支。
- **电视端独立弹窗保持不变**：`TvUpdateDialog` 与仅电视端可见的 `VodMetadataSettingsDialog` 未纳入手机端视觉改造范围。

### 8.3 非弹窗设置控件与语义 Token

- **语义色值与资源**：在 `colors.xml` 新增 `mobile_dialog_surface`、`mobile_dialog_stroke`、`mobile_dialog_input_bg`、`mobile_dialog_btn_secondary`、`mobile_dialog_btn_danger`、`mobile_switch_track_off`、`mobile_switch_thumb_off`，配套 `bg_mobile_dialog_*`、`bg_mobile_bottom_sheet.xml` 与 `color_mobile_switch_track.xml` / `color_mobile_switch_thumb.xml`。
- **`item_settings_switch_row.xml`**：`SwitchCompat` 已绑定 `app:trackTint="@color/color_mobile_switch_track"` 与 `app:thumbTint="@color/color_mobile_switch_thumb"`，与深炭卡片体系一致。
- **`item_settings_value_row.xml`**：行背景使用 `?attr/selectableItemBackground`，配合父级 `bg_settings_card` 容器的 `clipToOutline = true` 保持圆角裁剪边界，按压涟漪不溢出圆角。

### 8.4 守卫约束与后续收口

- `MobileAppDialogs.kt` 已登记至 `TvThemeGuardTest` 中 `ac2c` 的 `allowedMobile` 白名单。
- 严禁修改 `colors.xml` 中受 `ac2c` 保护的既有手机主题 Token；全部新增与修改的布局与主题 XML 严禁硬编码十六进制色值或裸 `sp` 字号。
- `MobileMainActivity` 中 5 处 `BuildConfig.DEBUG` 调试弹窗列为 P2 后续顺手收口项，不阻塞本轮 P0 与 P1 落地。
