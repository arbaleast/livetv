---
title: 开发路线图
linkTitle: 路线图
description: LiveTV 当前重点、后续计划与暂缓探索的功能方向
weight: 20
aliases: ["/docs/roadmap", "/docs/dev/roadmap", "/docs/design"]
---

LiveTV 已交付双端直播、节目单与点播能力，当前阶段以打磨弱网观看与遥控操作体验为主。下面按现在、接下来与暂缓探索三个时间层次列出功能方向，有明确跟踪项的附上对应 Issue 链接。

## 1. 现在：打磨现有体验

- **弱网与长时间观看稳定性**：减少播放地址过期、连续切台和网络波动带来的黑屏与等待（[#2](https://github.com/arbaleast/livetv/issues/2)）。
- **电视端遥控器收藏与焦点手感**：让电视端可用遥控器完成收藏增删与置顶，并保持列表和弹层的焦点边界清晰（[#3](https://github.com/arbaleast/livetv/issues/3)）。
- **失效兜底切换的内存与首帧优化**：减少失效线路切换到兜底播放时的首帧等待与内存峰值（[#4](https://github.com/arbaleast/livetv/issues/4)）。

## 2. 接下来：完善功能

- **电视端首字母搜索与长按菜单**：频道多时可用遥控器按首字母筛选，并通过长按菜单完成常用操作（[#5](https://github.com/arbaleast/livetv/issues/5)）。
- **双端统一手动清晰度切换**：在手机与电视上都能主动选择可用清晰度，弱网或移动数据下可切低码率省流（[#6](https://github.com/arbaleast/livetv/issues/6)）。
- **频道台标轻量缓存与展示**：用真实台标替代文字色块，方便快速辨认频道（[#7](https://github.com/arbaleast/livetv/issues/7)）。

## 3. 暂缓与长期探索

- **电视影院化首页（延期）**：现有首页焦点与性能稳定后再评估。
- **电子节目单（EPG）可行性调研（待数据源）**：CCTV 1–17 节目单已在双端落地；尚未覆盖的频道继续评估合规稳定的公开节目单源、时区对齐与频道对应，当前不进入实现阶段（[#8](https://github.com/arbaleast/livetv/issues/8)）。
- **作品规范化与外部元数据（方案已明确，实施待排期）**：方案已明确（TMDB / 豆瓣外部 ID 映射、字段归并、季集与缓存策略已定稿），实施待排期。

## 4. 架构取舍与历史

- **纯客户端**：不建设账号和自有服务端，减少部署与维护负担；代价是收藏不能跨设备同步，服务可用性依赖上游。
- **双端共用**：手机和电视使用同一安装包及核心播放能力，减少两套产品的维护成本；代价是共用部分改动需要双端回归。
- **原生优先**：优先使用原生播放器，手机端保留 WebView 故障兜底；代价是需要维护跨引擎切换。

具体结构与包边界见[代码地图与分层架构]({{< relref "/docs/develop/architecture" >}})；已交付里程碑见[下载与版本说明]({{< relref "/docs/appendix/changelog" >}})或[历史路线图与已完成里程碑]({{< relref "/docs/archive/roadmap-history" >}})。

已放弃方案见[已关闭方案]({{< relref "/docs/archive/roadmap-history#已关闭方案" >}})。
