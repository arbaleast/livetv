---
title: 手机端 EPG 界面
linkTitle: 手机端 EPG 界面
description: 手机 / 平板播放器底栏融合节目时间轴、右侧竖向节目单抽屉与自动隐藏生命周期
weight: 71
aliases: ["/docs/develop/cctv/cctv-epg-mobile-ui"]
params:
  doc_status: implemented
---

> [!NOTE] 当前形态已编码落地并完成手机真机验证
> 手机端 EPG 采用“播放控制 + 节目时间轴”融合底栏与右侧竖向节目单抽屉：无 EPG 数据时上方节目与时间轴自动隐藏，只保留播控行；有数据时融入播放器底部渐变暗角，不挡视频字幕、不与锁屏按钮冲突。
> 关联[设计与路线图]({{< relref "/docs/develop/roadmap" >}})，电视端方案见[电视端 EPG 界面]({{< relref "/docs/develop/ui/epg-tv" >}})；当前节目数据与时间口径共用，规则见[CCTV 电子节目单数据链路]({{< relref "/docs/develop/data/cctv-epg" >}})。

## 1. 界面形态与定位

EPG 融入播放器底部控制区，而非叠加在底部的独立列表：

```text
  <  CCTV-1 综合  LIVE                                          选台

  [锁]

  家在澳门第1集                                     节目单 >
  下一档：家在澳门第2集
  20:08  ────────────────────────|───────────  21:00 · 剩 3 分钟
  [|<]  [||]  [>|]                    [画中画] [更多] [旋转]
```

1. **融合底栏（轻触画面即现）**：在 `chrome_bottom_stack` 统一的底部渐变暗角（`bg_player_bottom_gradient`）内，自上而下排布——**当前节目与节目单入口行** → **下一档辅助信息行** → **节目时间轴行** → **播控按钮行**。
2. **右侧节目单抽屉（按需展开）**：只点击第一行右侧的“节目单 ›”按钮，自动收起顶、底播控栏，从右侧滑出深色竖向列表（`#E60B0D12`，约 90% 不透明），可完整浏览当日后续节目；高不透明深色面板压住背后画面与字幕。

## 2. 空间布局与降级表现

### 2.1 融合底栏结构

所有控件共用 `chrome_bottom_stack` 与统一底部安全区（`WindowInsets` 手势条与挖孔内边距），不存在独立边框或黑线断层：

| 行位 | 承载内容 | 无 EPG 数据时表现 |
|---|---|---|
| **节目行** | 左侧：当前节目名（加粗单行截断）；右侧：独立的 `节目单 ›` 按钮（点击打开节目单抽屉，触控高度不低于 48 dp） | 整体 `GONE` |
| **下一档行** | 单行展示 `下一档：<片名>` 辅助信息；无下一档时显示 `今日已无后续节目`，超出宽度时单行省略 | 整体 `GONE` |
| **时间轴行** | 左：`HH:mm`（当前档开始时刻）；中：圆角细进度条 + 进度圆点（只读展示，不拦截拖动）；右：`HH:mm · 剩 N 分钟` | 整体 `GONE` |
| **播控行** | `上一台 / 暂停 / 下一台`（或网页刷新）与功能胶囊（`画中画`、`更多`、`旋转`）；`更多` 在 `chrome_more_panel` 中承载 `广告静音`、`信息`、`超分` 与 `画面比例` | 正常显示，自动贴底对齐安全区 |

### 2.2 锁屏按钮与视频留白

融合底栏较无 EPG 时增加当前节目与节目单入口、下一档辅助信息、时间轴三行紧凑内容；左侧悬浮锁屏按钮 `chrome_lock` 与 `chrome_prev` 错开，并保留动态上移保护，横屏下视频可视区域保持在 75% 以上，且远离底部字幕区。

### 2.3 右侧节目单抽屉（复用选台抽屉样式）

- **容器样式**：节目单抽屉保持贴边不透明的深炭底板与外部暗色遮罩，宽度由 `cb_epg_drawer_panel_width` 提供，竖屏 `280 dp`、横屏 `320 dp`，避让右侧挖孔与底部导航安全区。换台抽屉另用悬浮圆角暗玻璃底板与三边动态外边距，两者安全区策略不共用；视觉基线见[视觉基线、焦点体系与浮层共用边界]({{< relref "/docs/develop/ui/design-system" >}})。
- **列表内容**：顶部显示 `台名 · 今日节目单`；下方竖向列出当日从当前档起到当日末档的全部节目（按北京时间自然日截断，次日起播的节目不混入，防御上限 64 档；每项显示 `起始–结束时间` + `节目标题`），当前档用 `isSelected` 表达选中态并以独立徽标显示直播红标注，聚焦时叠加白色焦点框。
- **无额外详情 / 预约**：受限于当前数据接口字段（仅标题、起始、结束），不设点播回看、预约或详情弹窗。

## 3. 统一生命周期与交互状态

手机端由 `MobilePlayerChromePolicy` 与 `MobilePlayerChromeStateMachine` 管理 `Visible` / `Hidden` / `Switching` 三态，沿用单一 `CHROME_AUTO_HIDE_MS`（`3.5 秒`）计时器：

```mermaid
stateDiagram-v2
    [*] --> Hidden
    Hidden --> Visible: 轻触画面
    Visible --> Hidden: 3.5 秒到时 / 轻触空白 / 系统返回
    Visible --> Switching: 切台（冻结倒计时）
    Switching --> Visible: 起播就绪、遮罩退场
    Visible --> Hidden: 打开节目单抽屉（isEpgDrawerOpen=true）
    Hidden --> Visible: 点遮罩关闭抽屉并恢复控制层

    note right of Hidden
      节目单抽屉打开期间 phase 为 Hidden 且 isEpgDrawerOpen=true；
      返回键关闭抽屉后保持 Hidden。
      EPG 抽屉为竖向 ScrollView，交互不含横滑。
    end note
```

- **切台与加载遮罩**：切台时清空旧台节目数据并重置状态；若加载遮罩（`MobilePlayerLoadingOverlay`）正在显示，冻结 `3.5 秒` 倒计时，待起播就绪、遮罩退场后再给足完整 `3.5 秒`。
- **慢回包不唤醒**：切台后旧世代的 EPG 回包在页面入口即被 `epgBarGeneration` 丢弃，不写入当前频道的节目列表/频道名/`epgId`，也不把已 `Ready` 的 `epgDataState` 退回 `Loading`；仅当前世代的回包才允许更新内存数据。处于 `Hidden` 态时回包仍不自动弹出 UI，下一次轻触画面时再呈现。
- **全局互斥抢占**：进入画中画（PiP）、锁屏、错误态、选台抽屉打开或切后台（`onStop`）时，立即关闭节目单抽屉并隐藏融合区，保证“重试”按钮与安全交互不受遮挡。
- **1000 ms 局部时钟**：仅在“融合底栏可见或节目单抽屉打开”+ 应用前台 + 非 PiP 时运行，每秒更新进度条宽度与剩余分钟文案；跨过节目边界时自动刷新节目行与抽屉高亮项，跨入跨夜空档时立即隐藏融合节目行与抽屉。

## 4. 数据契约与实现边界

- **复用共享数据契约**：手机端消费共享数据层提供的 `CctvEpgPresentation` 与 `EpgDataState`（`Loading` / `NoSource` / `OvernightGap` / `Ready`），不新增接口抓取、字段或运行参数；MGTV、`cctv4k` 与跨夜空档保持隐藏（`GONE`）。
- **代码落点**：
  - **布局**：`view_mobile_player_chrome.xml` 在 `chrome_bottom_bar` 上方融合“当前节目与节目单入口行 + 下一档辅助信息行 + 时间轴行”，右侧为 `chrome_epg_drawer_panel` 竖向节目单抽屉，宽度取 `cb_epg_drawer_panel_width`；不使用横向滚动容器、`chrome_epg_timeline` 与多卡片动态注入，不含 `view_mobile_epg_card.xml` 及横屏卡片布局。
  - **控制器与状态机**：`MobilePlayerChromeController` 绑定当前节目、节目单入口、下一档辅助信息与时间轴进度，负责填充与关闭 `chrome_epg_drawer_panel`；`MobilePlayerChromeStateMachine` 统一管理抽屉态与返回键仲裁。
  - **沿用的机制**：1000 ms 时钟节拍、安全区适配与既有世代防闪回处理。
- **兼容状态边界**：`ChromeUiPhase.Browsing` 在生产代码中由 VOD 进度条拖动进入，用于冻结自动隐藏计时，EPG 抽屉不使用该状态；`enterEpgBrowsing` / `exitEpgBrowsing` 仍保留在状态机 API 与单测中，当前生产代码无调用入口。

## 5. 真机验证项

| # | 验证项 | 通过标准 |
|---|---|---|
| 1 | 融合底栏视觉与字幕避让 | 轻触屏幕后底栏自上而下为“节目行 → 时间轴 → 播控行”，融入底部渐变暗角，不遮挡屏幕底部字幕，锁屏按钮不与 `上一台` 重叠 |
| 2 | 无 EPG 频道退化 | MGTV 与 `cctv4k` 频道下，节目行与时间轴行完全 `GONE`，播控行自动贴底无多余空隙 |
| 3 | 节目单抽屉展开与返回 | 点击“节目单 ›”后顶、底栏收起、右侧滑出深黑竖向节目单并高亮当前档；点遮罩或按返回键关闭抽屉（不误退播放页） |
| 4 | 3.5 秒同步隐藏与遮罩冻结 | 加载遮罩显示时不提前倒计时，出画后满 3.5 秒自动收起；慢回包不主动弹窗 |
| 5 | 竖屏与旋转适配 | 横竖屏切换不中断播放，抽屉宽度在竖屏 `280 dp`、横屏 `320 dp` 间切换，融合底栏与抽屉均避开系统手势条与刘海挖孔 |

## 6. 边界与追溯

- 数据链路与实测字段结论见[CCTV 电子节目单数据链路]({{< relref "/docs/develop/data/cctv-epg" >}})；电视端方案见[电视端 EPG 界面]({{< relref "/docs/develop/ui/epg-tv" >}})；触控控制条、旋转与画中画机制见[双端界面与按键]({{< relref "/docs/develop/ui/routing-and-input" >}})。
- 常量与尺寸收敛记录见[开发参数参考]({{< relref "/docs/reference/parameters" >}})。
- 视觉基线、焦点四态与跨端 token 边界见[视觉基线、焦点体系与浮层共用边界]({{< relref "/docs/develop/ui/design-system" >}})。
