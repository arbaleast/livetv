---
title: 设计与规划
linkTitle: 设计与规划
description: LiveTV 五项核心架构取舍、已放弃的历史方案、当前打磨与后续演进方向，以及新功能的可行性调研
weight: 30
icon: fa-solid fa-compass-drafting
---

本分区记录 LiveTV 的核心架构取舍、已放弃方案与演进方向，详细规划见[路线图与排期]({{< relref "/docs/design/roadmap" >}})。已落地的[4K 点播流本地解密设计]({{< relref "/docs/design/cctv4k-vod-decrypt" >}})及其[只读调用链审计报告]({{< relref "/docs/design/cctv4k-vod-decrypt-audit" >}})记录实现依据，[CCTV-4K 迁原生 Media3 播放设计]({{< relref "/docs/design/cctv4k-native-media3" >}})记录原生化事实。[Cinematic Broadcast 双端视觉重设计提案]({{< relref "/docs/design/cinematic-broadcast-ui-redesign" >}})记录已分阶段落地的视觉方向；[播放页悬浮圆角暗玻璃换台侧边栏设计规范（方案 A）]({{< relref "/docs/design/player-channel-drawer-redesign" >}})记录手机端悬浮换台侧边栏的设计依据与验收结论；[TV 端双色渐变砖与播放器去蓝换肤设计规范]({{< relref "/docs/design/tv-cinematic-broadcast-redesign" >}})记录 Phase 4A 的验收口径；[VOD 多站架构设计]({{< relref "/docs/design/vod-multi-site-architecture" >}})记录方案 B 从单站扩展到多站的站点注册与分层模型；[ikanbot 站点接入规格]({{< relref "/docs/design/vod-site-ikanbot" >}})、[ncat22 站点接入规格]({{< relref "/docs/design/vod-site-ncat22" >}})与[pomo 站点接入规格]({{< relref "/docs/design/vod-site-pomo" >}})冻结三站的站点事实与适配契约；[VOD 多站验证与真机验收规格]({{< relref "/docs/design/vod-multi-site-verification" >}})冻结跨站验收口径；[VOD 多源可用优先与自动校验规格]({{< relref "/docs/design/vod-multi-site-availability-and-validation" >}})冻结默认三源优先级、搜索可播降级与失效源自动校验状态机；[VOD 元数据提供方解耦与跨源匹配规格]({{< relref "/docs/design/vod-metadata-provider-and-matching" >}})定义 TMDB 主用、豆瓣免密强缓存备源、三源直搜兜底的三级元数据路由与纯 Kotlin 跨源匹配契约。长期探索项的可行性调研在结论兑现后归入[历史档案]({{< relref "/docs/archive" >}})，例如[电子节目单（EPG）调研（归档）]({{< relref "/docs/archive/epg-feasibility" >}})。当前双端能力见[功能与平台概览]({{< relref "/docs/introduction" >}})。
