---
title: 交互与界面
linkTitle: 交互与界面
description: 电视与手机双端入口分流、遥控器按键拦截、画中画策略、视觉基线与两端 EPG 界面接入方式的实现说明
weight: 50
---

LLMS 索引： [llms.txt](/livetv/llms.txt)

本层讲**用户看到和按到什么**：设备形态如何决定首页、遥控器与触控按键如何仲裁、画中画何时启用，以及 EPG 数据如何落到两端的播放界面。四层只表依赖方向与阅读顺序，具体职责与全局禁区见[进阶篇总览]({{< relref "/docs/develop" >}})。

**职责**：双端入口分流、按键拦截与防抖、触控浮层与画中画、视觉基线与焦点四态、电视端 EPG 悬浮节目指南、手机端 EPG 融合底栏与节目单抽屉。

**禁区**：不重复数据抓取契约与存储边界（属数据与领域）、不写播控内核实现细节（属播放内核）、不修改单向依赖红线与全局装配方式（属架构骨架）。

## 文档导航与职责边界

| 文档 | 层级 | 职责与当前状态 |
|---|---|---|
| [视觉基线、焦点体系与浮层共用边界]({{< relref "/docs/develop/ui/design-system" >}}) | 基线层 | 主题继承、两层语义色板、材质与安全区、排版、焦点四态与共用边界；Stage 1–2 已落地，Stage 3 待推进 |
| [双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}}) | 跨端机制层 | 入口分流、`dispatchKeyEvent` 按键仲裁、连按防抖、旋转与画中画 |
| [电视端 EPG 界面]({{< relref "/docs/develop/ui/epg-tv" >}}) | 单功能面 | 切台轻提示自动收起、右键呼出节目流面板 |
| [手机端 EPG 界面]({{< relref "/docs/develop/ui/epg-mobile" >}}) | 单功能面 | 融合底栏时间轴与右侧竖向节目单抽屉 |

> [!NOTE] 目录拆分原则
> 全局色板、焦点与安全区基线只在 `design-system.md` 记录，功能页用链接指向；`routing-and-input.md` 记录跨端按键与生命周期机制；单功能页只记该界面的布局、状态与交互。未合入方案放 `design/`，精确常量归 `reference/parameters.md`，功能页不重复抄录。

## 双端归属与共享边界

| 边界项 | 电视端 | 手机 / 平板端 | 共享或隔离事实 |
|---|---|---|---|
| 首页与入口 | `MainActivity` → `MainBrowseFragment`（Leanback） | `MobileMainActivity`（RecyclerView 网格） | `MainActivity` 按 `DeviceUtils.isTvDevice` 分流，两端首页物理隔离 |
| 原生播放宿主 | `TvPlayerActivity` | `MobileNativePlayerActivity` | 二者继承 `NativePlayerHostActivity`，共用 `activity_player.xml`；`mobile_chrome` 与 `view_tap_catcher` 按端显隐，TV 端保持 `GONE` |
| 网页兜底播放 | 无独立页面（CCTV 走原生优先） | `CctvWebPlayerActivity` | WebView 壳复用 `MobilePlayerChromeController` 与 `MobilePlayerLoadingOverlay` |
| 选台抽屉 | `ChannelDrawerAdapter`（`NativePlayerHostActivity` 绑定） | `ChannelDrawerAdapter`（`MobilePlayerChromeController` 绑定） | 共用 `ChannelDrawerAdapter`、`item_player_drawer_channel.xml` 与抽屉色板，抽屉宽 `280dp` |
| 加载 / 切台过渡遮罩 | 无独立 TV 遮罩（仅状态胶囊） | `MobilePlayerLoadingOverlay` | `MobileNativePlayerActivity` 与 `CctvWebPlayerActivity` 双入口共用；`PixelCopy` + API 31+ `RenderEffect` |
| 错误卡 | `activity_player.xml` 的 `tv_error_card` | `view_mobile_player_chrome.xml` 的 `chrome_error_card` | 双端各自布局与视觉实现，不共用同一布局节点 |
| 升级弹窗 | `TvUpdateDialog` + `dialog_tv_update.xml` | `MobileUpdateDialog`（系统 AlertDialog 代码构建） | 双端各自实现，视觉资源不共用 |
| 调试性能浮窗 | — | — | 仅 `app/src/debug/java/com/livetv/android/perfbridge/PerfDebugHud.kt`，位于 debug 源集，与生产资源隔离 |

## 关联索引

- [代码地图与分层架构]({{< relref "/docs/develop/architecture" >}})
- [央视节目单数据链路]({{< relref "/docs/develop/data/cctv-epg" >}})
- [央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})
- [测试体系与真机回归]({{< relref "/docs/develop/testing" >}})
- [设计与路线图]({{< relref "/docs/design/roadmap" >}})
- [版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})
