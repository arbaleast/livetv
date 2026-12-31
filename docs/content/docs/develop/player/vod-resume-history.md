---
title: 移动端 VOD 观看历史与续播
linkTitle: VOD 观看历史与续播
description: 移动端影视继续观看、观看历史页与直接续播的实现契约
weight: 100
params:
  doc_status: implemented
---

本页说明移动端点播影视的观看历史、首屏继续观看横幅与直接续播。电视端与平板不接入继续观看横幅与独立历史页；手机竖屏展示继续观看横幅，横屏隐藏；电视端通过现有 v1 观看历史与详情页断点保持原有行为。

## 1. 范围与隔离边界

### 1.1 移动端入口

- 手机竖屏影视首屏在分类芯片上方展示「继续观看」Hero 横幅，汇总电影、电视剧、动漫的观看记录，按作品去重并按最近播放时间倒序。
- 主展开卡点击进入续播解析，右侧被挤压窄卡点击先滑入展开；长按卡片打开统一暗炭色圆角 BottomSheet，提供「查看作品详情」与「删除此条记录」。
- 顶栏不放置常驻观看历史入口；完整历史从「继续观看」标题行右侧「全部 ›」进入 `VodWatchHistoryActivity`。
- 没有观看记录或清空后，继续观看区整体 `GONE`，AppBar 恢复展开；分类芯片与下方 `ViewPager2` 由 `ScrollingViewBehavior` 重新衔接，不再有列表 `paddingTop` 归零逻辑；删除或清空后立即同步首屏与历史页。

### 1.2 布局隔离

- 手机竖屏影视页使用独立布局 `view_mobile_vod_catalog_pane.xml`：`CoordinatorLayout` + `AppBarLayout` 承载全局唯一的继续观看 Hero 与吸顶分类 Tab，`ViewPager2` 通过 `app:layout_behavior="@string/appbar_scrolling_view_behavior"` 严格排在 AppBar 下方。向上滚动时继续观看区（`layout_scrollFlags="scroll"`）滚出视口，Tab 行无 scroll flag 自动吸顶；不再由控制器按 AppBar 偏移或 Hero 高度改写 `RecyclerView.paddingTop`。
- 电视端与独立目录页继续使用 `view_vod_catalog_pane.xml`。`VodCatalogPaneViews` 为两种布局提供共同接口，`SharedVodCatalogPaneViews` 不包含继续观看与 AppBar 字段，`MobileVodCatalogPaneViews` 绑定手机布局。
- `VodCatalogPaneController` 的 `enableContinueWatching` 仅在手机宿主（`smallestScreenWidthDp < 600`）为 `true`；独立目录页、`w600dp` 平板与电视端使用默认 `false`，不订阅移动端观看历史，不改动原有焦点、按键、滚动与视图树。手机横屏由 `inlineCategoryBarVisible` 动态隐藏继续观看区，返回竖屏后恢复。
- `MobileMainActivity` 仍负责外层顶栏回缩与安全区：状态栏/外置顶栏的 top inset 统一收口到 `vodPaneContent` 的顶部边界（`AppBarLayout` 不再单独设置 `paddingTop`）；底部安全区由网格底部 padding 承担。

## 2. 数据模型与持久化

### 2.1 聚合模型

观看历史按作品聚合。作品标识遵循以下格式：

- `tmdb:movie:<id>`、`tmdb:tv:<id>`：TMDB 锚定作品。
- `site:<siteKey>:<workId>`：其他站点的作品。
- `legacy:<workId>`：由旧 v1 记录迁移得到的兼容条目。

`VodWatchHistoryEntry` 保存 `originSiteKey`、`originWorkId`、`title`、`posterUrl`、`backdropUrl`、`titleLogoUrl`、`categoryId`、`mediaType`、`year` 等作品展示元数据、最近一集的季集与进度，以及按 `(seasonNumber, episodeNumber)` 维护的 `episodes` 列表。`VodEpisodeProgress` 保存单集的 `positionMs`、`durationMs`、`completed` 与 `lastWatchedAt`。顶层字段始终表示最近观看的一集。

- 电影归一为 `seasonNumber = 1`、`episodeNumber = 1`。
- `completed = true` 时 `positionMs = null`；`durationMs = null` 表示时长未知，此时不做比例与剩余时长判定。
- 写入时 title 为空或只是纯数字 workId 的占位标题会被清空，不得作为真实片名落盘；后续由元数据回填补齐。
- `durationMs <= 0` 视为时长未知，`durationMs > 0` 才参与百分比、剩余分钟与进度条展示。
- `backdropUrl` 为 TMDB 横版剧照（`w1280`），`titleLogoUrl` 为透明标题 Logo，均为可空展示字段；旧记录缺字段时按 `null` 处理。
- `VodWorkSummary` 与 `VodWorkDetail` 通过 `backdropUrl` 透传横版剧照；`VodPlaybackCoordinator` 将作品摘要中的 `backdropUrl`、`titleLogoUrl` 带入进度草稿，同作品合并时本次为 `null` 的字段不覆盖已有非空值。
- 不落盘播放页地址、单集 ID、线路地址、请求头、签名参数或凭据。

### 2.2 排序、分组与展示

`VodWatchHistoryPolicy` 集中维护纯 Kotlin 规则：

- 继续观看与历史页按 `lastPlayedAt` 倒序；首屏最多取 8 部作品。
- 历史页按本地自然日分为「今天」「昨天」「更早」，空分组在展示层裁剪。
- 标题真实可展示时显示片名；title 为空或仍为纯数字 workId 时显示「加载中…」，卡片与历史行保持可点击。
- 剧集与动漫：`seasonNumber >= 1` 显示「第 X 季 第 Y 集」，季号为 0 时显示「第 Y 集」；有时长时追加「· 剩 XX 分钟」或「· 已看完」，无时长时显示「· 已看 MM:SS」。电影不显示集数，有时长显示「剩 XX 分钟」，无时长显示「已看 MM:SS」。
- 历史页行显示精确时长：有时长显示 `22:14 / 40:30`；无时长显示「已看 MM:SS」，完成态显示「已看完」。
- 只有 `durationMs > 0` 时才展示进度条；`durationMs` 缺失或为 0 时隐藏进度轨道，不以空轨或臆造百分比填充。

### 2.3 存储键、容量与兼容

- 持久化位于现有 `vod_local_library_prefs`，使用独立键 `vod_watch_history_v2` 保存单个 UTF-8 JSON 对象，`schemaVersion = 2`，不引入额外数据库依赖。
- v2 在现有字段上向后兼容携带可空 `backdropUrl` 与 `titleLogoUrl`；旧 JSON 缺字段按 `null` 读取，`schemaVersion` 与存储键保持不变。
- 容量上限为 100 部作品、每部作品 200 条单集进度；超限时按最近播放时间淘汰最旧作品或最旧单集，当前提交的作品与单集保留。
- 旧 v1 记录位于 `vod_watch_history_v1`，迁移标记为 `vod_watch_history_v1_migrated`。只有 v2 缺失、v1 存在且未完成迁移时，启动后执行一次迁移；迁移后写入标记，清空后重启不会从 v1 回迁。迁移以 v1 的 `updatedAt` 作为 `lastPlayedAt`，v1 未保存时长，`durationMs` 保持未知。
- 迁移与存量回填优先读取本地目录快照（`VodCatalogSnapshotStore`，兼容旧 8 列、第 9 列 `year` 与可选的 `backdropUrl` / `titleLogoUrl` 列），把数字 workId 回填为真实 title、posterUrl、backdropUrl、titleLogoUrl、mediaType、year、categoryId，并按媒体类型规范化为 `tmdb:movie:<id>` 或 `tmdb:tv:<id>`；无法确定媒体类型时保留 `legacy:<workId>`。
- 每次有效提交同时把最近一集写回 v1，供现有详情页与搜索历史读取；单条删除与清空同步清理 v1 中对应作品，但不触碰收藏键。
- 读取时跳过字段非法的单个条目；整段 JSON 损坏、顶层结构非法或 `schemaVersion > 2` 时进入进程级只读状态，本进程禁止任何写入、删除、清空与迁移回写，等待下次启动重新评估。

### 2.4 进程单例与异步落盘

- `VodHostWiring.watchHistoryRepository` 持有进程级 `VodWatchHistoryRepository` 单例；播放器协调器、目录控制器、历史页与续播解析器共用同一个 `StateFlow` 快照。
- 写链路先在锁内同步更新内存快照并发布状态流，再投递唯一串行 IO 执行器落盘 v2 与 v1；所有磁盘读写、编解码与迁移都在该执行器执行。
- 每次播放会话通过 `newPlaybackToken` 获取包含 `workKey`、全局 `clearEpoch` 与作品 `deleteRevision` 的 `VodPlaybackWriteToken`；提交前校验三者，删除或清空后迟到的防抖、暂停、退出与切集写回都会得到 `STALE_TOKEN` 并被丢弃。
- 删除单条立即递增作品删除代次并清理 v1；清空全部立即递增全局清空代次、发布空状态、写入空 v2 快照、清理 v1 并设置迁移标记。
- `awaitHydrated()` 供需要先读后写的入口等待首次读取完成；播放器提交遇到 `NOT_HYDRATED` 时最多延迟重试 2 次。

### 2.5 存量元数据回填

- 首屏继续观看区与历史页渲染时调用 `VodWatchHistoryRepository.requestMetadataBackfill()`；迁移完成后同样触发。条件为标题占位、posterUrl 为空，TMDB/legacy 类条目缺 mediaType、year、backdropUrl 或 titleLogoUrl；非 TMDB 条目只在本地快照中补齐可用字段，不因缺少横幅字段发起远端发现层查询。
- 回填请求通过独立元数据执行器运行，按 `flightKey` 单飞：TMDB 数字 ID 与 `legacy:<id>` 归一为 `tmdb:<id>`，同一键在途只执行一次；成功与失败结果都在本进程内按 workKey 去重，失败不会无限重试。
- `VodHostWiring` 优先查本地目录快照；快照不完整且为 TMDB 数字 ID 时再调用发现层详情并合并字段，不从其他站点数字 ID 猜测 TMDB 作品；本地快照与发现层详情都透传 `backdropUrl` 与 `titleLogoUrl`。回填只补缺失字段，不覆盖已有非空 title、posterUrl、backdropUrl、titleLogoUrl、mediaType、year、categoryId。
- 回填成功后合并规范化键下的同作品集数与进度，发布 `StateFlow` 并以删除代次/清空代次校验后异步落盘 v2；落盘失败不会回滚内存展示，下次启动会重新尝试。回填期间 UI 显示「加载中…」，不显示纯数字 workId。

## 3. 播放采样与续播裁决

### 3.1 采样与短播保护

- `VodPlayerActivity` 每 `PROGRESS_TICK_MS = 250 ms` 读取一次位置与时长，调用 `VodPlaybackCoordinator.onPlaybackProgress(position, duration)`；播放器只缓存最新样本，不直接写存储。
- 协调器按 `VodWatchHistoryPolicy.PROGRESS_DEBOUNCE_MS = 1000 ms` 防抖落盘；暂停、片尾、退出页面、切集与切后台时立即 flush。
- 有效播放时长由 `VodPlaybackStatsTracker` 按实际播放状态累计，暂停、缓冲与连接等待不计入。单次会话实际播放不足 **5 秒**且该集已有有效断点或完成态时，非完播提交返回 `SHORT_PLAY_SKIPPED`，不覆盖原有位置、完成态与最后播放时间。
- 完播判定由 `isEpisodeCompleted` 执行：位置达到时长 95%，或剩余时长不超过 30 秒即视为完成。片尾回调通过 `completedOverride = true` 强制标记完成。

### 3.2 续播裁决

`VodWatchHistoryPolicy.resumeDecision` 统一决定起播目标：

- 电视剧与动漫未完成且存在有效断点时传入断点位置续播；剧集完成时优先进入下一集，当前季没有下一集时由解析器查找下一季首集，没有下一集则从当前集 `0 ms` 重播。
- 电影完成、没有有效断点或点击重播时从 `0 ms` 开始。
- 历史页与首屏通过 `VodNavigationHolder.storePlayer` 把作品、剧集列表、选中集与 `startPositionMs` 交给 `VodPlayerActivity`；显式 `0 ms` 优先于仓库旧断点。

### 3.3 目标解析与源失效降级

`VodWatchHistoryTargetResolver` 把历史条目解析为可播放目标或详情页降级目标：

- 原站点仍启用且对应 `VodCatalogLoader` 可用时，直接加载原作品详情并按季集定位当前目标集；成功时 `switchedSource = false`。
- 存量 `legacy:<数字>` 或缺少 `originSiteKey` 的数字 workId 按 TMDB 作品解析，不受规范化前旧键影响；标题仍在回填占位时也可进入解析。
- 原站点被关闭、移除、缺少加载器或详情失败时，尝试通过 TMDB 发现层严格匹配同名、同年、同媒体类型的作品；TMDB 作品按当前季按需加载单集列表，完播且位于季末时再加载下一季首集。
- 匹配成功并重建选集后返回 `Play(switchedSource = true)`，调用方提示已切换来源；无法匹配或数据不足时返回 `OpenDetail`，由详情页供用户手动选源。
- 点击期间使用解析中标记与「正在加载播放源…」轻提示抑制重复触发；解析协程绑定调用方生命周期，页面销毁或退出时自动取消。所有跨页入口复用同一个 `VodWatchHistoryTargetResolver` 构造约定。
- 解析仅使用历史中的展示元数据与当前站点状态，不持久化解析得到的线路或单集地址。

## 4. 界面与交互

### 4.1 继续观看 Hero 横幅

- 标题行左侧为「继续观看」，右侧为「全部 ›」；横幅位于分类芯片上方，左右边距与下方海报网格对齐。继续观看与历史页按作品去重后最多展示 8 部作品。
- `vodContinueContainer` 位于 `view_mobile_vod_catalog_pane.xml` 的全局 `vodAppBar` 内，使用 `app:layout_scrollFlags="scroll"`；下方 `vodCategoryScroll` 不设置 scroll flag，自动吸顶，AppBar 背景与 Tab 背景保持不透明。`vod_continue_section_height`、卡片高度、圆角、小卡宽度、标题 Logo 上下限、胶囊字号、进度条与暗角参数见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。不再存在按 AppBar 折叠高度计算的 `mobileRecyclerTopPadding`。
- `vodContinueRecycler` 使用 Material `1.12.0` 的 `CarouselLayoutManager(HeroCarouselStrategy(), ALIGNMENT_START)`、`CarouselSnapHelper` 与 `MaskableFrameLayout`；卡片由 `VodContinueHeroAdapter`（`ListAdapter` + `DiffUtil` + payload）与 `item_vod_continue_hero_card.xml` 承载，`supportsChangeAnimations` 保持关闭。Material 版本与全局 `Theme.LiveTv.Mobile` 主题保持不变；卡片圆角由 `ShapeAppearanceLiveTvVodContinueHero` 显式指定，不依赖 Material3 主题属性。历史页复用的 `VodHistoryListAdapter` 保持不变。
- 两级底图：优先加载 `backdropUrl`（TMDB `w1280` 横版剧照）；`backdropUrl` 缺失、加载失败或来源不是 TMDB 时，使用 `posterUrl` 经纯 Kotlin 降采样与盒式模糊、压暗铺满底图，并由 `VodContinueBlurCache` 维护独立内存缓存。兜底模式在右侧叠加清晰的 2:3 圆角小竖海报，避免竖版海报直接 `centerCrop` 裁切人像或主体；横版底图模式释放 `contentOverlay` 右侧宽度，只有兜底小竖海报可见时才避让海报与间距。
- 前景信息：`titleLogoUrl` 可用时显示透明标题 Logo（`fitStart`、限宽限高、左对齐、位于底部渐变暗角之上）；缺失或加载失败时回退为粗体白字片名。标题下方显示半透明圆角胶囊（季 / 集与剩余分钟摘要），底部悬浮 `3 dp` 细进度条并复用 `bg_vod_seek_progress`，左右保留安全内边距避免被 `22 dp` 圆角裁切；`durationMs <= 0` 时隐藏进度条轨道。兜底竖海报可见时，内容区右侧避让参数由参数表登记。
- 1 条记录时由 `HeroCarouselStrategy` 自动铺满全宽；0 条记录时 `vodContinueContainer` 置 `GONE`、`appBarLayout.setExpanded(true, false)`。切换电影、电视剧、动漫分类只切换下方 `ViewPager2` 页面，横幅与 Tab 保持全局唯一、不随分类横滑；`ScrollingViewBehavior` 负责列表与 AppBar 的上下衔接。

#### 4.1.1 遮罩、点击与长按

- 通过 `MaskableFrameLayout.setOnMaskChangedListener` 以 `visibleRatio = maskRect.width() / width` 驱动 `VodContinueHeroPolicy`：在遮罩淡出区间 `[0.55f, 0.82f]` 线性更新 `contentOverlay`、暗角、压暗层与兜底小竖海报的 alpha，并同步设置 `contentOverlay.translationX = maskRect.left`，保证右侧被挤压的卡片只露出干净画面，不出现文字被切半。
- 主展开卡（`visibleRatio >= 0.75f`）点击沿用 `resumeFromHistory`：经 `VodWatchHistoryTargetResolver` 直达续播，解析失败时回退作品详情。右侧被挤压窄卡（`visibleRatio < 0.75f`）点击先执行 `smoothScrollToPosition` 展开，不直接进入播放。
- 长按卡片调用 `showContinueActions`，提供「查看作品详情」与「删除此条记录」。
- `VodContinueHeroAdapter` 通过 DiffUtil payload 局部更新进度与文案，不重置当前 `visibleRatio`、遮罩 alpha、`translationX` 与底图；全量绑定与回收时重置遮罩状态并取消在途图片回调，避免复用串图与错位。

#### 4.1.2 标准 AppBar 手势与单坐标系

- 不再禁用 `AppBarLayout.Behavior` 的直接拖拽：Hero 区域上下拖动由 AppBar 自身顺滑折叠/展开，下方 `ViewPager2` 通过 `ScrollingViewBehavior` 自动跟随；海报列表 `RecyclerView` 只保留固定顶部间距（`item_vod_catalog_page.xml` 的 `8dp`）与底部 Dock 留白，AppBar 偏移或 Hero 显隐不再修改列表 `paddingTop`。
- `ContinueWatchingRecyclerView` 不再实现纵向 relay，也不拦截垂直手势；横向拖动由 Hero Carousel 自己处理，因 Hero 位于 `ViewPager2` 之外，不会触发分类横滑。
- `renderContinueWatching()` 与显隐切换只更新 `vodContinueContainer` 可见性；当历史从隐藏变为显示且当前页仍在列表顶部（`!canScrollVertically(-1)`）或 AppBar 存在残留非零偏移时，`VodCatalogHeaderExpansionPolicy` 决策调用 `appBarLayout.setExpanded(true, false)`，保证 Hero 完整展开而不卡半截。
- 分类切 Tab 只切换 `ViewPager2` 页面；`onSaveInstanceState` / `onRestoreInstanceState` 保存的是列表自身滚动锚点，不再受旧 `paddingTop` 动态漂移影响。

### 4.2 观看历史二级页

- `VodWatchHistoryActivity` 是独立 Activity，不显示底部 Dock，内容按状态栏与手势导航安全区施加 padding。
- 顶栏包含左侧返回、居中标题「观看历史」与右侧「清空」；无记录时清空不可用，点击清空弹出统一暗炭色二次确认弹窗。
- 列表按「今天」「昨天」「更早」分组，空组头不渲染；行主体显示海报、进度条、作品名、断点摘要与精确时长，右侧为纵向三点按钮 `⋮`。
- 空态在页面中央显示一行淡灰「暂无观看记录」；无其他装饰。
- 点击行主体进入续播解析；点击 `⋮` 或长按行弹出统一暗炭 BottomSheet，仅包含「查看作品详情」与「删除此条记录」。

### 4.3 删除、清空与同步

- 删除单条或清空全部后，仓库立即更新共享 `StateFlow`；历史页、首屏继续观看横幅与详情页断点读取同一仓库状态，不需要额外广播。
- 删除后当前分组为空时列表同步移除分组头；全部删除后展示空态，首屏继续观看区立即隐藏。
- 删除与清空的结果通过 Toast 提示成功或失败；删除无需二次确认，清空需要统一确认弹窗。
- 当前正在播放的作品被删除或全部清空后，旧播放会话的后续提交凭代次校验被拒绝，新一次播放会话会取得新代次重新建立记录。

### 4.4 二期非目标

- 不接入 `VodPlayerActivity` 的 `PixelCopy` 实时截帧，不新增 `vod_resume_frames` 磁盘缓存目录。

## 5. 验证

### 5.1 纯 JVM 单元测试

- `VodWatchHistoryPolicyTest`：作品聚合、最近一集、倒序、首屏 8 条截取；今天/昨天/更早分组与空组裁剪；短播保护、完播判定、下一集与电影重播；占位标题与「加载中…」、季号文案、无时长与零时长降级展示、断点摘要与精确时长。
- `VodWatchHistoryRepositoryTest`：同作品聚合与倒序、首屏上限、短播不覆盖、删除与清空后的迟到写回拒绝、JSON 往返与重启恢复；v2 可空 `backdropUrl` / `titleLogoUrl` 往返且版本保持 2；v1 迁移按快照回填元数据并规范化 workKey、`legacy:` 存量条目回填成功后落盘且不重复请求、回填失败保留占位且不死循环；非 TMDB 条目带海报时不追横幅元数据。
- `VodWatchHistoryTargetResolverTest`：原站点解析、TMDB 剧集按需加载与跨季完播衔接、禁用源时严格匹配切换、无匹配时降级详情、无 `originSiteKey` 的 legacy 数字 ID 走 TMDB 详情续播。
- `VodContinueHeroPolicyTest`：遮罩在 `0`、`0.55`、`0.685`、`0.82`、`1` 的 alpha 映射，`0.749` / `0.75` 点击阈值，以及横版剧照、模糊海报和无底图的两级裁决。
- `VodCatalogHeaderExpansionPolicyTest`：Hero 显隐时位于顶部/存在残留偏移的展开决策，以及已滚离顶部且正常折叠时不强制跳回顶部。
- `VodContinueWatchingScrollGuardTest`：标准 AppBar 结构下不得保留 `setupAppBarDragLock`、`appBarCollapsePx`、`updateRecyclerTopPaddings` 或旧纵向 relay；Hero 列表不再消费纵向事件。
- `VodMobileHistoryLayoutGuardTest`：手机布局的 `ViewPager2` 绑定 `appbar_scrolling_view_behavior`，继续观看与 Tab 位于全局 `vodAppBar` 内，`vodContinueContainer` 使用 `scroll` flag，`vodCategoryScroll` 不设置 scroll flag；共享电视布局不引用继续观看；手机宿主按 `smallestScreenWidthDp < 600` 门控继续观看，使用 `VodContinueHeroAdapter`、`CarouselLayoutManager`、`HeroCarouselStrategy` 与 `CarouselSnapHelper`；独立目录页保持默认关闭。

### 5.2 真机手测清单

1. 无记录启动影视页，确认顶部直接展示分类芯片，没有空白占位。
2. 分别观看电影与动漫后返回影视页，确认继续观看横幅统一出现在芯片上方；切换电影、电视剧、动漫子 Tab 时横幅不重建、不闪烁。
3. 竖向滑动海报网格，确认继续观看区平滑收起且分类芯片吸顶；横向滑动 Hero Carousel 正常切换卡片且不误触分类切换；在 Hero 区域上下拖动可平滑折叠/展开 AppBar，不出现覆盖海报或裁切 Hero。
4. 点击主展开横幅直接续播；点击右侧被挤压窄卡先滑入展开；播放不足 5 秒退出后确认旧断点未被覆盖；播至片尾后再次点击确认进入下一集。
5. 通过长按横幅、历史页 `⋮` 删除单条及顶栏「清空」，确认列表、分组头与首屏横幅即时同步，清空后重启不恢复；确认清空不影响收藏。
6. 360 dp 窄屏下横幅、标题 Logo、胶囊与进度条无截断错位，兜底小竖海报不遮挡前景信息。
7. 关闭原站点或使其解析失败后点击历史记录，确认尝试严格匹配其他源并提示，匹配失败时打开作品详情页。
8. 电视端进入影视目录，确认焦点移动、按键切换、返回与滚动行为保持原状。
9. 在旧版本设备上留下 v1 记录后升级启动，确认继续观看与历史页不显示纯数字 workId、海报自动补齐，回填前短暂显示「加载中…」；有季号的剧集显示「第 X 季 第 Y 集」，无总时长记录隐藏进度条并显示「已看 MM:SS」或「已看完」。
10. 分类栏吸顶后按住继续观看区域下拉，确认 AppBar 平滑展开、Hero 标题行完整显示且分类 Tab 不与第一行海报重叠；无横版剧照的记录显示模糊竖海报与右侧清晰小竖海报；有横版剧照且无标题 Logo 时回退为粗体白字片名。

## 6. 参数唯一权威

本页涉及的容量、防抖、短播保护、完播阈值与 UI 尺寸统一登记在[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，本页不重复维护数值表。

## 相关文档

- [VOD 播放链路]({{< relref "/docs/develop/player/vod-playback" >}})
- [VOD 交互]({{< relref "/docs/develop/ui/vod-interaction" >}})
- [VOD 数据与来源]({{< relref "/docs/develop/data/vod" >}})
- [参数唯一权威]({{< relref "/docs/reference/parameters" >}})
