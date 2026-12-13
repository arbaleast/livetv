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

载荷加密的取证过程另见[逆向研究档案]({{< relref "/docs/archive/cctv-stream-decrypt-reverse" >}})。
