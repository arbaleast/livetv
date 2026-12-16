---
title: CCTV 专题
linkTitle: CCTV 专题
description: 央视频道的鉴权、直播载荷解密、电子节目单与网页兜底链路集中入口
weight: 65
section_index: cards
---

本专题集中收录央视频道相关的开发说明，与其他数据源分开维护。按链路顺序阅读：

1. [CCTV 直播鉴权机制与原生直连]({{< relref "/docs/develop/cctv/cctv-native-player" >}})：按频道与时间签发临时播放地址的本地签名机制，以及鉴权链路如何收敛为原生。
2. [CCTV 直播流本地解密方案]({{< relref "/docs/develop/cctv/cctv-stream-decrypt" >}})：视频 NAL 载荷加密的成因与已落地的本地解密链路，已通过真机验证。
3. [央视网页兜底与跨引擎切换]({{< relref "/docs/develop/cctv/cctv-webplayer" >}})：手机端失效兜底网页容器与 4K 轮播通道。
4. [CCTV 电子节目单数据链路]({{< relref "/docs/develop/cctv/cctv-epg" >}})：央视网公开节目源的实测契约、抓取解析时区缓存四层与双端接线设计。
5. [CCTV 电视端 EPG 升级设计与落地]({{< relref "/docs/develop/cctv/cctv-epg-ui" >}})：电视端 4 秒自动收起轻提示与右键呼出底部节目流面板。
6. [CCTV 手机端 EPG 界面设计与落地]({{< relref "/docs/develop/cctv/cctv-epg-mobile-ui" >}})：手机端融合底栏节目时间轴与右侧竖向今日节目单抽屉，已通过手机真机验证。

载荷加密的取证过程另见[逆向研究档案]({{< relref "/docs/archive/cctv-stream-decrypt-reverse" >}})。
