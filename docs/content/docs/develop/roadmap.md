---
title: 设计与路线图
linkTitle: 路线图与排期
description: 五项核心架构取舍、已放弃的历史方案、当前打磨重心、后续演进方向与已交付里程碑，规划项关联 GitHub Issue 便于追溯
weight: 20
aliases: ["/docs/roadmap", "/docs/dev/roadmap", "/docs/design"]
---

本页记录 LiveTV 的设计取舍、边界与演进方向。前两节是已稳定的设计取舍，后几节是仍在演进的方向；每项规划关联一个 GitHub Issue，交付状态以 Issue 为准。当前功能范围见[功能与平台概览]({{< relref "/docs/introduction" >}})，代码落点见[代码地图与分层架构]({{< relref "/docs/develop/architecture" >}})。

> [!NOTE] 边界速览
> 零账号、零自建服务端、零内置直播源——理由见下方“五项核心架构取舍”。

## 五项核心架构取舍

以下五项取舍及其代价构成 LiveTV 的设计基线，日常改动不应轻易突破。

### 纯客户端原型

做纯本地直连客户端原型：不设自建后端、不设账号登录、不用用户导入 M3U 源。核心目标是验证双端交互与切台管线，砍掉服务端与账号体系能把精力集中在播放体验上。代价是没有跨设备收藏同步与 EPG，频道可用性取决于上游网络状况。

### 单安装包运行时分流

单 APK 交付，启动瞬间按设备形态一次性分流，底层共用同一份频道快照与播放宿主。双源目录合并、MGTV 签名选源、播放状态机与重试策略在两端完全一致，拆成两份产物只会让发版和细节同步翻倍。代价是同一个 APK 同时携带两套界面资源，改动共用播放宿主或入口分流时两端都要真机回归。

### 双源分槽异步合并

按来源设立两个独立内存槽位，任一侧返回新数据时与另一侧合并写入全局快照；某一侧本次返回空列表时保留该侧上一次的有效槽位，绝不白屏。代价是随包的 CCTV 频道清单要跟随版本更新，频道目录不落盘，每次冷启动重新在内存组装（详见[数据架构：结构、处理与存储]({{< relref "/docs/develop/data" >}})）。

### 双端原生播放为主、WebView 仅作失效兜底

两路频道统一走原生 Media3 ExoPlayer。CCTV 鉴权还原为一次本地可复现的 MD5 签名，鉴权链路因此可原生化；隔离 WebView 退为手机端专用的失效兜底，仅在上游规则变动导致原生失效时接管。这样 CCTV 与 MGTV 共用播放宿主与硬解链路，电视端不再受 WebView 引擎缺失所限。代价是要维护本地鉴权实现，手机端仍保留一套隔离 WebView 及尾帧交接逻辑。机制细节见[CCTV 直播鉴权机制与原生直连]({{< relref "/docs/develop/data/cctv-auth" >}})。

CCTV 直播流本地解密落地后，1–17 路直播原生播放已能清晰出画，原生优先成为完整可行的默认路径：从首页点选、原生切台、兜底抽屉切换都优先走原生；只有原生失败（鉴权或起播异常）才降级到 WebView。4K 点播轮播也已迁到原生 Media3 并在双端播放，WebView 仅作失效兜底；点播通道加密载荷的本地解密实现见[CCTV-4K 点播流本地解密设计]({{< relref "/docs/develop/player/cctv4k-vod-decrypt" >}})。代价是降级策略与跨引擎切换判定要随解密能力一起维护，避免把已能原生的频道长期留在 WebView。详见[CCTV 直播与点播流本地解密方案]({{< relref "/docs/develop/player/stream-decrypt" >}})与[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})。

### 单模块 + 手写装配 + 纯 Kotlin 策略层

维持单 `app` 模块，零 DI 框架、零数据库框架，仅用 JDK 原生并发原语在 `LiveTvApplication` 手工构造组装。对百余个类的工程，注解处理器和多模块配置的编译减速远大于收益；分层纪律交给包结构约定与 `PlayerLayerPurityTest` 源码扫描守卫，核心策略可在纯 JVM 上零成本单测。代价是线程切换与回调管理要手写维护，样板代码略多。

## 已放弃的历史方案

| 历史方案 | 当前定论 | 背景档案 |
|---|---|---|
| **M3U 本地导入与远程订阅管线** | 已彻底移除，连同相关 UI 与测试一并删除 | [技术债历史档案]({{< relref "/docs/archive/audit/tech-debt" >}}) |
| **早期“原生 VDN + Media3 播 CCTV 不可行”判断** | 已失效，鉴权已还原为本地可复现签名并配齐流解密 | [CCTV 媒体管线研究归档]({{< relref "/docs/archive/cctv-media-pipeline" >}}) |
| **早期“MGTV 无法接入”判断** | 已失效，各项阻断均已解决并稳定出画 | [MGTV 接入报告归档]({{< relref "/docs/archive/mgtv-gap-report" >}}) |
| **多模块拆分与 Hilt / Room 引入提案** | 已否决，维持单模块手写装配 | [架构剖析历史档案]({{< relref "/docs/archive/audit/architecture-review" >}}) |
| **4K 轮播选集的马尔可夫链与 Recent-K 方案** | 已否决，改用洗牌袋 + 跨轮首尾避重并已落地 | [4K 轮播选集设计决策归档]({{< relref "/docs/archive/cctv4k-vod-shuffle-bag" >}}) |

## 当前在打磨什么

重心是把已有主路径做得更稳，而不是扩张新数据源。

| 打磨项 | 解决的问题 | 跟踪 Issue |
|---|---|---|
| 弱网与长时间观看可靠性 | 收敛流地址临期刷新、切台连按防抖与网络波动反馈，减少黑屏等待 | [#2](https://github.com/arbaleast/livetv/issues/2) |
| 跨端交互细节 | 补齐电视端遥控器收藏管理与焦点边界手感，缩小双端找台效率差距 | [#3](https://github.com/arbaleast/livetv/issues/3) |
| 失效兜底切换平滑度 | 压低手机端原生播放与网页容器切换时的内存峰值与首帧等待 | [#4](https://github.com/arbaleast/livetv/issues/4) |

## 接下来做什么

核心播放体验收敛后，按此优先级推进。状态取自关联 Issue 的标签，本页不单独维护进度。

| 演进方向 | 用户价值 | 前置条件与约束 | 状态 | 跟踪 Issue |
|---|---|---|---|---|
| 电视端搜索与收藏操作 | 频道多时不必靠方向键逐行翻找 | 需设计符合纯方向键直觉的首字母检索与长按确认菜单 | 已规划 | [#5](https://github.com/arbaleast/livetv/issues/5) |
| 手动清晰度切换 | 弱网移动数据下主动切低码率省流或保流畅 | 播放器轨道选择能力已具备，需补双端统一选档界面，并视上游多码率供给而定 | 已规划 | [#6](https://github.com/arbaleast/livetv/issues/6) |
| 频道台标展示 | 真实台标比文字色块更好辨识 | 数据模型已预留台标字段，需在不引入重型图片库前提下实现轻量缓存 | 已规划 | [#7](https://github.com/arbaleast/livetv/issues/7) |
| TV 影院化首页 Hero | 当前 TV 首页仍沿用 Leanback 骨架；延期阶段计划用自定义全屏 Hero 与横向 `RecyclerView` 替换，D-Pad 只移动预览，按确认键后才进入播放，且不得阻塞当前交付 | 需先稳定现有 TV 首页焦点与性能；本项不是现行能力承诺 | 延期 | 待建 Issue |

## 长期探索

依赖外部条件、暂无明确方案，不承诺交付时间。

| 探索方向 | 待解问题 | 跟踪 Issue |
|---|---|---|
| 电子节目单（EPG）扩展 | CCTV 1–17 节目单已在双端落地；MGTV 频道仍依赖合规稳定的公开节目单源与频道映射 | [#8](https://github.com/arbaleast/livetv/issues/8) |

- **元数据发现与跨站作品对齐**
  - 目标：用 TMDB、豆瓣等公开只读数据补充作品元数据，并在多个站点间对齐同一作品。
  - 范围：仅限发现与匹配，不解析播放地址，不改变站点启用状态。
  - 状态：未开始，尚无实现与测试；跟踪 Issue 待建。

## 已交付的里程碑

已完成事项按版本归档，不在本页堆叠；可查阅[历史路线图（归档）]({{< relref "/docs/archive/roadmap-history" >}})与[下载与版本说明]({{< relref "/docs/appendix/changelog" >}})。Cinematic Broadcast 双端换肤与手机悬浮换台抽屉已落地，决策与验收口径见[双端视觉重设计归档]({{< relref "/docs/archive/cinematic-broadcast-ui-redesign" >}})、[换台侧边栏归档]({{< relref "/docs/archive/player-channel-drawer-redesign" >}})与[TV Phase 4A 换肤归档]({{< relref "/docs/archive/tv-cinematic-broadcast-redesign" >}})；现行交互规则见[视觉基线与焦点体系]({{< relref "/docs/develop/ui/design-system" >}})和[双端入口分流与输入路由]({{< relref "/docs/develop/ui/routing-and-input" >}})。
