---
title: CCTV 专题
linkTitle: CCTV 专题
description: 央视频道的鉴权、直播载荷解密与网页兜底链路集中入口
weight: 65
section_index: cards
---

本专题集中收录央视频道相关的开发说明，与其他数据源分开维护。按链路顺序阅读：

1. [CCTV 直播鉴权机制与原生直连]({{< relref "/docs/develop/cctv/cctv-native-player" >}})：按频道与时间签发临时播放地址的本地签名机制，以及鉴权链路如何收敛为原生。
2. [CCTV 直播流本地解密方案]({{< relref "/docs/develop/cctv/cctv-stream-decrypt" >}})：视频 NAL 载荷加密的成因与拟议的本地解密方案，当前为待审草案。
3. [央视网页兜底与跨引擎切换]({{< relref "/docs/develop/cctv/cctv-webplayer" >}})：手机端失效兜底网页容器与 4K 轮播通道。
4. [CCTV 电子节目单数据链路（Phase 1）]({{< relref "/docs/develop/cctv/cctv-epg" >}})：央视网公开节目源的实测契约、抓取解析时区缓存四层与手机信息条轻接线，已编码，编译与 JVM 单测通过，待真机验证。
5. [CCTV 电视端 EPG 升级（设计与落地）]({{< relref "/docs/develop/cctv/cctv-epg-ui" >}})：基于 Phase 1 字段结论的底部悬浮覆层、横向节目流与遥控器三态状态机，已评审并编码落地，编译与单测通过，待电视端真机验证。
6. [CCTV 手机端 EPG 界面（设计与落地）]({{< relref "/docs/develop/cctv/cctv-epg-mobile-ui" >}})：把手机端面板升级为贴近参考图的复刻版，并把面板挂接扩展到网页兜底页，已评审并编码落地，编译与单测通过，待真机验证。

载荷加密的取证过程另见[逆向研究档案]({{< relref "/docs/archive/cctv-stream-decrypt-reverse" >}})。
