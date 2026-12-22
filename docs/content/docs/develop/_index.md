---
title: 进阶篇（开发指南）
linkTitle: 进阶篇
description: 从第一次编译装机、读懂单模块代码地图，到修改数据链路、播放内核、双端界面与单测回归的完整开发教程
weight: 20
icon: fa-solid fa-code
aliases: ["/docs/dev"]
section_index: cards
---

本分区面向克隆仓库、阅读源码或准备提交改动的 Android / Kotlin 开发者。文档按「架构骨架 → 数据与领域 → 播放内核 → 交互与界面」四层组织，四层只表示依赖方向与阅读顺序；`quickstart` 与 `testing` 是横切四层的工程辅助。每层、每篇各有唯一权威职责，同主题不双写。

## 职责与禁区

新增内容先按层归位，再遵守该层的写作边界。跨层细节只在所属层写一次，其他层用链接指向。

| 层 | 写什么 | 不写什么 |
|---|---|---|
| 横切工程辅助 | 从零配环境、构建装机、测试分层、守卫测试与真机必验项 | 架构取舍、单源协议细节、具体业务链路 |
| 架构骨架 | 全仓包结构、单向依赖红线、应用级全景链路、跨层装配方式 | 单源协议细节、具体落盘清单、UI 手势规则 |
| 数据与领域 | 六类数据模型、抓取解析、存储边界总表、签名选源与鉴权、EPG 与 VOD 领域链路 | Media3 播放参数、UI 分流与手势、播放内核状态机 |
| 播放内核 | Media3 播控管线、分片解密、302 清头、超分与广告静音、WebView 兜底引擎闭环 | 签名算法与选源细节、存储落点清单、UI 分流规则 |
| 交互与界面 | 双端入口分流、遥控器按键拦截、触控浮层、节目单界面接线 | 数据契约、播控细节、单向依赖红线 |

## 分层导航

| 层 | 文档 | 唯一权威职责 |
|---|---|---|
| 工程辅助 | [第一次构建与运行]({{< relref "/docs/develop/quickstart" >}}) | 从零配环境、编译装机的新手路径 |
| 架构骨架 | [代码地图与分层架构]({{< relref "/docs/develop/architecture" >}}) | 单模块包结构、全局装配与单向依赖红线 |
| 架构骨架 | [设计与路线图]({{< relref "/docs/develop/roadmap" >}}) | 五项核心架构取舍、已放弃方案、当前演进方向与延期项 |
| 数据与领域 | [数据架构：结构、处理与存储]({{< relref "/docs/develop/data" >}}) | 六类数据的模型、抓取解析与存储边界总表 |
| 数据与领域 | [MGTV 签名选源与会话刷新]({{< relref "/docs/develop/data/mgtv-source" >}}) | MGTV 本地签名、四条件过滤、黄金向量守卫与会话缓存刷新 |
| 数据与领域 | [VOD 多站架构与数据缓存]({{< relref "/docs/develop/data/vod-architecture-and-cache" >}}) | VOD 多站装配、内容模型、三级懒加载与缓存持久化边界 |
| 数据与领域 | [VOD 站点接入与来源治理]({{< relref "/docs/develop/data/vod-sources-and-governance" >}}) | 站点画像、元数据路由、自动校验与失效源治理 |
| 数据与领域 | [央视鉴权与直连]({{< relref "/docs/develop/data/cctv-auth" >}}) | CCTV DN 鉴权协议与直连结论 |
| 数据与领域 | [央视节目单数据链路]({{< relref "/docs/develop/data/cctv-epg" >}}) | EPG 接口契约与抓取、解析、时区、缓存四层链路 |
| 播放内核 | [Media3 播控管线]({{< relref "/docs/develop/player/media3-pipeline" >}}) | 302 清头、Anime4K 超分、KWS 广告静音与退避重试 |
| 播放内核 | [央视流本地解密]({{< relref "/docs/develop/player/stream-decrypt" >}}) | 分片载荷解密方案与参数索引 |
| 播放内核 | [央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}}) | 隔离 WebView 引擎闭环与预热保活 |
| 播放内核 | [4K 点播迁原生 Media3]({{< relref "/docs/develop/player/cctv4k-native-media3" >}}) | 离线 HLS 通道、点播状态机与双端路由 |
| 播放内核 | [4K 点播流本地解密]({{< relref "/docs/develop/player/cctv4k-vod-decrypt" >}}) | VOD 导出族分派、会话驱动与降级边界（当前回退 WebView） |
| 播放内核 | [性能监测与 Debug 工具]({{< relref "/docs/develop/player/playback-perf-debug" >}}) | 双引擎性能打点、结构化日志与 Debug 故障注入 |
| 播放内核 | [VOD 播控会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}}) | `PlayerManager` VOD 接入、会话状态所有权、one-shot 交接、TTFF 观测与三级故障转移 |
| 交互与界面 | [双端界面、按键拦截与画中画]({{< relref "/docs/develop/ui/routing-and-input" >}}) | 双端入口分流、遥控器按键与触控浮层 |
| 交互与界面 | [VOD 双端界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}}) | 首页、搜索、详情、播放与失败态的双端交互契约 |
| 交互与界面 | [电视端节目单界面]({{< relref "/docs/develop/ui/epg-tv" >}}) | 电视端 EPG 界面接线 |
| 交互与界面 | [手机端 EPG 界面设计]({{< relref "/docs/develop/ui/epg-mobile" >}}) | 手机端融合底栏与节目单抽屉 |
| 工程辅助 | [测试体系与真机回归]({{< relref "/docs/develop/testing" >}}) | 测试分层、守卫测试与真机必验项 |
| 工程辅助 | [VOD 验证、稳定性与 Fixture]({{< relref "/docs/develop/vod-verification" >}}) | 跨站守卫、Fixture 清单、纯 JVM 与真机验收矩阵 |

第一次接触本项目可按「工程辅助 → 架构骨架 → 数据与领域 → 播放内核 → 交互与界面 → 工程辅助」的顺序用 20 分钟走通主干。日常构建命令与日志标签收在[参考手册]({{< relref "/docs/reference" >}})，纯数值常量与版本见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，存储边界的唯一权威是上表的数据架构页。
