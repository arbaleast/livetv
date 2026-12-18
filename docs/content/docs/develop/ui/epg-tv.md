---
title: 电视端 EPG 界面
linkTitle: 电视端 EPG 界面
description: 切台轻提示、右键展开的底部节目流面板、频道节目窗口与电视端按键仲裁的实现说明
weight: 69
aliases: ["/docs/develop/cctv/cctv-epg-ui"]
---

电视端节目单采用“切台轻提示 + 右键展开节目流”的按需界面。切台后，`TvPlayerActivity` 在右下角展示当前与下一档节目；该提示在 4 秒后自动收起，不改变遥控器按键语义。纯播放状态下按 <kbd>右</kbd> 键，才会从底部展开横向节目流面板。按 <kbd>确认</kbd> 或 <kbd>返回</kbd> 收起面板，回到纯播放状态。

节目数据来自[央视节目单数据链路]({{< relref "/docs/develop/data/cctv-epg" >}})，视觉基线和焦点四态见[视觉基线、焦点体系与浮层共用边界]({{< relref "/docs/develop/ui/design-system" >}})，遥控器仲裁总规则见[双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}})。

## 1. 界面形态与入口

电视端播放页的 EPG 由只属于电视端的控件承载：`activity_player.xml` 中的 `tv_epg_bar`、底部渐变遮罩 `tv_epg_scrim` 和展开面板 `tv_epg_guide`。手机端不显示这些控件，改用[手机端 EPG 界面]({{< relref "/docs/develop/ui/epg-mobile" >}})。

| 形态 | 触发 | 内容 | 退场 |
|---|---|---|---|
| 切台轻提示 | 切台完成、播放器渲染出新频道 | 右下角 `tv_epg_bar` 展示“正在播 / 接下来播”两行文案 | 4 秒后自动隐藏；再次切台时替换内容并重新计时 |
| 展开节目流 | 纯播放状态（含轻提示显示期间）按 <kbd>右</kbd> 键 | 底部面板展示当前节目、刷新中的进度和横向多档节目卡片 | 确认键、返回键或切台后收起，回到纯播放状态 |
| 无节目数据 | 频道无节目单、当前无节目或刷新未命中 | 不显示 `tv_epg_bar`，也不展开空面板 | 保持纯播放，不弹提示、不阻塞切台 |

切台轻提示的内容由 `CctvEpgSchedule.resolveNow` 的当前档和下一档生成：当前档没有节目标题时整条隐藏；只缺少下一档时，仅隐藏第二行。`refreshAsync` 返回后在同一世代内更新两行文案，不让旧频道的异步结果覆盖新频道。轻提示的 4 秒计时与切台防抖复用 `TvPlayerActivity` 的 `Handler` 和世代检查；每次绑定先移除旧定时回调，再为新频道重新计时。

## 2. 节目窗口、数据与时间对齐

### 2.1 当前档与连续窗口

节目列表时间排序、当前档定位与取窗口共用 `CctvEpgSchedule` 的排序结果。`resolveNow` 返回 `Playing`、`Gap` 或 `Empty`，其中 `Playing` 包含当前档与可选的下一档；`windowFromNow(programs, now, maxCount)` 返回从当前档开始的连续节目窗口，最多包含 `TvEpgGuidePolicy.MAX_EPG_GUIDE_CARDS` 档。

- 当前档按 `now >= startInstant && now < endInstant` 判定，不使用节目是否已缓存或频道当前选中状态替代时间判定。
- 窗口从当前档开始向后截取，不把已经结束的节目带入面板；超过上限的后续节目不渲染。
- 没有任何正在播出的节目时返回空窗口。跨夜空档不把下一档提升为当前档，界面整块隐藏。
- `CctvEpgProgram` 仅保留 `title`、`startInstant`、`endInstant` 与由起止时刻派生的时长；界面据此生成起止时间、时长、进度和卡片宽度，不预留封面、分类或简介占位。

### 2.2 展开态数据装载

`TvPlayerActivity` 按当前频道 `epgId` 取 `CctvEpgRepository.currentPrograms(epgId)`，通过 `CctvEpgSchedule.windowFromNow` 得到窗口。`epgId` 为空或为 `CctvEpgRepository.SKIP_EPG_ID` 时不展开；窗口为空时同样不展开，不改变 `epgOverlayState`。

展开后，面板头部显示频道名、`LIVE` 标记、当前系统时刻、当前节目标题和起止时段。横向卡片按窗口顺序创建，每张卡显示节目时段、标题和分钟数。节目时间的格式化使用 `CctvEpgTime` 的固定 `Asia/Shanghai` 口径，绝对时刻比较不依赖展示时区。

### 2.3 每秒刷新与进度

面板展开期间，`TvPlayerActivity` 在主线程每 `TvEpgGuidePolicy.EPG_GUIDE_CLOCK_INTERVAL_MS`（1000 ms）刷新一次头部时刻、已播与剩余分钟文案，以及当前档进度条填充宽度。每次刷新重新读取 `Instant.now()`，不依赖动画推进，也不从零开始累计。收起面板、切台或销毁页面时移除时钟回调，避免面板关闭后继续计算。

进度比例由 `TvEpgGuidePolicy.progressOf` 计算并限制在 `0..1`；进度填充宽度按轨道当前像素宽度计算。当前档是窗口的第一张卡，其进度线单独高亮；焦点移动到其他卡片时，播放进度仍只属于当前档。

## 3. 状态机与按键仲裁

### 3.1 状态枚举与实际使用

`PlayerKeyPolicy.EpgOverlayState` 定义 `HIDDEN`、`COMPACT`、`EXPANDED` 三个值。运行时 UI 状态机只在 `HIDDEN` 与 `EXPANDED` 之间切换：展开面板对应 `EXPANDED`，收起后直接回到 `HIDDEN`。`COMPACT` 是保留给按键策略与单测的兼容值，不代表当前存在一个独立的常驻紧凑面板。

`PlayerKeyPolicy.epgStateAfterOverlayHidden` 统一判断视图收起后的归位：只要 `tv_epg_bar` 与 `tv_epg_guide` 都不可见，状态就归为 `HIDDEN`。切台、抽屉打开、错误卡、动画收起和自动隐藏最后都走这一归位规则，防止残留状态误吞纯播放态的第一次返回键。

### 3.2 按键映射

`PlayerKeyPolicy.resolveDispatchKeyDown` 先处理锁屏、错误卡、抽屉与控制条等占用型状态，再处理 EPG 覆层，最后落到纯播放映射。`resolveBackKeyDown` 按触控锁屏、抽屉、控制条、EPG 展开或收起、透传的顺序解析返回键。

| 当前状态 | 上 / 下 | 左 | 右 | 确认（OK） | 返回 |
|---|---|---|---|---|---|
| 纯播放，包含轻提示显示期（`HIDDEN`） | 切上一台 / 下一台，300 ms 防抖 | 打开选台抽屉 | 展开底部节目流 | 打开播放控制条；错误卡可见时先由错误卡按钮接管 | 关闭抽屉、关闭控制条；无覆层时透传给宿主 |
| 节目流展开（`EXPANDED`） | 切换上一台 / 下一台 | 焦点移到上一张节目卡片 | 焦点移到下一张节目卡片 | 收起面板回纯播放 | 收起面板回纯播放 |
| 兼容值（`COMPACT`） | 沿用展开态的上下切台 | 移到上一档焦点 | 移到下一档焦点 | 展开节目流 | 收起覆层回纯播放 |

展开态下，上下键仍通过切换频道入口处理；切台后 `resetEpgOverlay` 清空窗口、卡片、焦点和时钟。错误卡内的重试、选台按钮是真实可聚焦控件，错误卡可见时按键先透传给其焦点；抽屉和用户打开的控制条也高于 EPG 覆层。控制条淡出后若面板仍处于 `EXPANDED`，左右键与确认键继续由节目流接管。

展开态面板底部的提示文案固定为 `左右键 选择节目 · 确认/返回 关闭 · 上下键 切台`，与 `PlayerKeyPolicy` 的实际映射一致；修改任一按键路径时同步修改该文案与对应 JVM 单测。

## 4. 视觉、层级与动效

### 4.1 叠加顺序与材质

`activity_player.xml` 的根 `FrameLayout` 将 `tv_epg_bar`、`tv_epg_scrim`、`tv_epg_guide`、`tv_error_card` 依序叠放在视频承载之上。EPG 面板与遮罩位于播放画面之上、错误卡之下，不参与视频尺寸测量；展开和收起只改变覆盖层，不重排视频。

- **渐变遮罩**：`tv_epg_scrim` 高 360 dp，位于底部，背景 `bg_tv_epg_scrim` 从 `#E60B0D12` 向透明过渡。遮罩始终在面板下方，不把面板内部压暗。
- **面板**：`tv_epg_guide` 底部对齐、横向铺满，背景 `bg_tv_epg_panel` 使用 `#E00B0D12`、顶部 12 dp 圆角和 1 dp 的 `#26FFFFFF` 描边。左右与上下内边距分别引用 TV Overscan 与 `tv_panel_padding`。
- **不使用实时模糊**：面板、遮罩与轻提示均由深色半透明填充、细描边和渐变实现。直播视频位于独立的 `SurfaceView` 合成层，View 层实时模糊无法作用到视频帧。
- **切台轻提示**：`tv_epg_bar` 使用 `bg_tv_osd` 背景，靠右下放置，左右安全边距引用 `tv_overscan_horizontal`，底部边距使用 `tv_osd_margin`。当前节目文字为 `tv_text_primary`，下一档文字为 `tv_text_secondary`，均单行截断。

### 4.2 展开面板与节目卡片

头部使用频道名与 `LIVE` 标签，当前节目标题使用 `stage_text_headline` 并加粗；时钟、时段和进度文案使用次级文字色。`tv_epg_guide_clock`、`tv_epg_guide_range`、`tv_epg_guide_progress_text`、`tv_epg_card_time`、`tv_epg_card_duration` 均设置 `fontFeatureSettings="tnum"`，保持时间与时长数字等宽。

节目卡片宽度按节目时长换算，约每分钟 4.5 dp，结果限制在 160 dp 到 380 dp。卡片使用 `bg_tv_epg_card` 作为常态背景，使用 `bg_tv_epg_card_focused` 作为当前焦点背景；两者分别采用浮起表面色与焦点态表面色，并带 1 dp 或 2 dp 的描边。当前档的进度线与焦点卡片的白色描边是两个独立视觉信号，不能互相代替。

### 4.3 入场、退场与焦点移动

展开时先把面板和遮罩的透明度置零，面板额外下移 16 dp；随后两者在 `TvEpgGuidePolicy.PANEL_ANIM_MS`（220 ms）内淡入，面板回到原位。收起时执行反向位移和淡出，动画结束后再把面板和遮罩设为不可见并复位变换。切台、手动收起和重入展开前都先取消旧动画。

展开态左右键按 `TvEpgGuidePolicy.moveFocus` 在窗口索引内移动焦点，到达边界时不改变索引。焦点移动后，用 `bg_tv_epg_card_focused` 与 `bg_tv_epg_card` 更新卡片背景；当前卡片被居中滚入可视区，横向滚动使用 `smoothScrollTo`。卡片容器不可聚焦，焦点由电视播放页的按键逻辑管理，面板节点不抢抽屉、错误卡或控制条焦点。

## 5. 双端边界与真机核验

### 5.1 双端数据共享与 UI 隔离

电视端面板与手机端节目单共用 `CctvEpgSchedule` 的窗口函数、`CctvEpgProgram` 和 `TvEpgGuidePolicy.MAX_EPG_GUIDE_CARDS`；手机端面板尺寸、抽屉与刷新策略由 `MobileEpgGuidePolicy` 和 `MobilePlayerChromePolicy` 管理。手机端时钟常量为 `MobilePlayerChromePolicy.EPG_CLOCK_INTERVAL_MS`，电视端时钟常量为 `TvEpgGuidePolicy.EPG_GUIDE_CLOCK_INTERVAL_MS`，两端不互借策略常量。参数唯一表见[运行阈值与常量]({{< relref "/docs/reference/parameters" >}})。

电视端布局、视觉和按键实现不引用 `mobile_*` 资源；手机端布局不引用 `tv_*` 资源。动效时长、卡片宽度和面板内边距按各自平台策略定义，避免在手机端触控页面触发 Leanback 或电视遥控器逻辑。

### 5.2 真机核验项

| 核验项 | 关注点 | 通过标准 |
|---|---|---|
| 覆层叠加与视频测量 | 面板或遮罩参与父容器测量，导致视频尺寸变化 | 原生播放页中视频始终铺满，面板只覆盖底部，不引起重排 |
| 亮画面下的文字可读性 | 渐变遮罩与面板叠加后压暗过度，或亮场下主标题与进度文字对比不足 | 高亮画面能读清标题、时段与卡片文字，暗场不过度压黑 |
| 电视端 `tnum` 数字对齐 | 目标机型的系统字体回退 | 时钟、时段、进度与卡片时长在每秒刷新时不跳动 |
| 卡片宽度与横向滚动 | 160–380 dp 宽度、16 dp 位移动画与焦点滚动 | 极短与较长节目均不挤爆面板，焦点卡片可滚动到可视区 |
| 按键仲裁与焦点归属 | 面板展开时与抽屉、控制条、错误卡抢占输入 | 展开态上下切台、左右移动焦点、确认/返回收起与提示文案一致，错误卡按钮仍可获得焦点 |
| 切台防抖与跨夜空档 | 300 ms 防抖、跨零点节目边界、异步刷新回包 | 连续切台不闪回旧频道文案；无当前节目时整块隐藏，不把下一档标为当前 |
| 自动隐藏与退出清理 | 4 秒轻提示计时、面板收起动画后的状态归位 | 切台轻提示按时消失；面板关闭后第一次返回键不会被残留覆层状态吞掉，退出播放页不继续刷新时钟 |
