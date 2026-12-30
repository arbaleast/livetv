---
title: 交互与界面
linkTitle: 交互与界面
description: 电视与手机双端入口分流、遥控器按键拦截、画中画策略、共享视觉基线与两端 EPG 界面接入方式的实现说明
weight: 50
---

LLMS 索引： [llms.txt](/livetv/llms.txt)

本层讲**用户看到和按到什么**：设备形态如何决定首页、遥控器与触控按键如何仲裁、画中画何时启用，以及 EPG 数据如何落到两端的播放界面。四层只表依赖方向与阅读顺序，具体职责与全局禁区见[进阶篇总览]({{< relref "/docs/develop" >}})。

**职责**：双端入口分流、按键拦截与防抖、触控浮层与画中画、共享视觉基线与焦点四态、电视端 EPG 悬浮节目指南、手机端 EPG 融合底栏与节目单抽屉。

**禁区**：不重复数据抓取契约与存储边界（属数据与领域）、不写播放层实现细节（属播放内核）、不修改单向依赖红线与应用级 / VOD 子系统装配边界（属架构骨架）。

## 文档导航与职责边界

| 文档 | 层级 | 职责与当前状态 |
|---|---|---|
| [视觉基线、焦点体系与浮层共用边界]({{< relref "/docs/develop/ui/design-system" >}}) | 基线层 | 主题继承、四层语义色体系、频道身份渐变、共享组件与浮层材质、安全区、字阶与主导焦点四态 |
| [双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}}) | 跨端机制层 | 入口分流、`dispatchKeyEvent` 按键仲裁、连按防抖、旋转与画中画 |
| [播放器通用加载层]({{< relref "/docs/develop/ui/player-loading-overlay" >}}) | 跨端机制层 | 全端通用加载视图、双风格切换、内置防闪烁、按容器尺寸自适应、交互穿透、异步解码与降级兜底 |
| [点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}}) | 单功能面 | 影视发现、详情、选集与播放交互、失败态与双端交互边界 |
| [电视端 EPG 界面]({{< relref "/docs/develop/ui/epg-tv" >}}) | 单功能面 | 切台轻提示自动收起、右键呼出节目流面板 |
| [手机端 EPG 界面]({{< relref "/docs/develop/ui/epg-mobile" >}}) | 单功能面 | 融合底栏时间轴与右侧竖向节目单抽屉 |

> [!NOTE] 目录拆分原则
> 全局色板、共享材质、焦点与安全区基线只在 `design-system.md` 记录，功能页用链接指向；`routing-and-input.md` 记录跨端按键与生命周期机制；单功能页只记该界面的布局、状态与交互。未落地技术方案写入对应 `develop/` 目标文档并显式标注规划态，纯探索或废弃提案归 `archive/` 或 Issue；精确常量归 `reference/parameters.md`，功能页不重复抄录。

## 双端归属与共享边界

| 边界项 | 电视端 | 手机 / 平板端 | 共享或隔离事实 |
|---|---|---|---|
| 首页与入口 | `MainActivity` → `MainBrowseFragment`（Leanback） | `MobileMainActivity`（RecyclerView 网格） | `MainActivity` 按 `DeviceUtils.isTvDevice` 分流，两端首页物理隔离 |
| 原生播放宿主 | `TvPlayerActivity` | `MobileNativePlayerActivity` | 二者继承 `NativePlayerHostActivity`，共用 `activity_player.xml`；`mobile_chrome` 与 `view_tap_catcher` 按端显隐，TV 端保持 `GONE` |
| 网页兜底播放 | 无独立页面（CCTV 走原生优先） | `CctvWebPlayerActivity` | WebView 壳复用 `MobilePlayerChromeController` 与 `MobilePlayerLoadingOverlay` |
| 选台抽屉 | `ChannelDrawerAdapter`（`NativePlayerHostActivity` 绑定） | `ChannelDrawerAdapter`（`MobilePlayerChromeController` 绑定） | 共用频道行适配逻辑，电视端宽 `280dp`；手机端换台抽屉用悬浮圆角暗玻璃面板与安全区钳制宽度 |
| 加载 / 切台过渡遮罩 | `UniversalPlayerLoadingOverlay` 内含 `WhaleLoadingView`（共用宿主） | `MobilePlayerLoadingOverlay` 内含 `WhaleLoadingView` | 通用视图内置防抖、双角色风格与视觉渲染；手机过渡遮罩另含 `PixelCopy` + API 31+ `RenderEffect` 尾帧转场 |
| 错误卡 | `activity_player.xml` 的 `tv_error_card` | `view_mobile_player_chrome.xml` 的 `chrome_error_card` | 双端各自布局与视觉实现，不共用同一布局节点 |
| 升级弹窗 | `TvUpdateDialog` + `dialog_tv_update.xml`（16:9 双栏） | `MobileUpdateDialog`（Material `BottomSheetDialog` + `dialog_mobile_update.xml`） | 双端各自实现，视觉资源不共用；更新状态流与日志解析共享 |
| 设置入口 | `VodMetadataSettingsDialog`（共享轻量弹窗） | `MobileSettingsActivity` 全屏页与 `VodMetadataSettingsDialog` | 加载动图样式经 `PlayerUiPreferences` 双端共用并即时生效；手机全屏页含元数据入口及播放与增强、外观与交互、工具与诊断分组 |
| 调试性能浮窗 | — | — | 仅 `app/src/debug/java/com/livetv/android/perfbridge/PerfDebugHud.kt`，位于 debug 源集，与生产资源隔离 |

## 关联索引

- [架构图]({{< relref "/docs/develop/architecture" >}})
- [央视节目单数据链路]({{< relref "/docs/develop/data/cctv-epg" >}})
- [央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})
- [测试体系与真机回归]({{< relref "/docs/develop/testing" >}})
- [设计与路线图]({{< relref "/docs/develop/roadmap" >}})
- [版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})
