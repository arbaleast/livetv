---
title: 点播源接入与解析
linkTitle: 点播源接入与解析
description: 当前接入的点播站点、播放来源、支持情况与解析规则
weight: 3
aliases: ["/docs/develop/data/vod-sources-and-governance"]
---

本文介绍 LiveTV 当前接入的点播源、各站点支持的功能及其解析规则。站点顺序、启用门禁与单站红线为当前稳定契约，各站解析细节与待核实项随上游变化。站点、Provider 与播放线路的分层定义见[点播数据架构]({{< relref "/docs/develop/data/vod" >}})。

## 站点顺序与支持情况

生产装配按 ikanbot、ncat22、xingfan、pomo 的顺序登记：ikanbot、ncat22 与 xingfan 放行，pomo 作为后置观察源默认关闭。自动选源第一优先组为 ikanbot → ncat22，兜底回退 xingfan；所有切换必须通过 `EXACT_MATCH` 与来源可用性门禁。`VodSiteGate` 与注册表的内部机制见[点播数据架构]({{< relref "/docs/develop/data/vod" >}})。

下表的能力声明只表示代码接口支持范围，不代表上游已通过真机实测。

| 站点 | 目录与分页 | 搜索 | 详情与选集 | 当前限制 |
|---|---|---|---|---|
| ikanbot（生产启用，目录与直链解析一体） | 电影、电视剧两栏目，按页拼接分页，支持多页目录 | 按关键词分页搜索 | 详情同时给出标题与 `mtype`，`getResN` 返回分组、选集与 HTTPS 直链 | 仅接受 HTTPS HLS 直链，`mtype` 等关键字段缺失即判契约不符，不做猜测；外部实测未闭环 |
| ncat22（生产启用，静态单页目录与播放页） | 电影、电视剧、动漫三栏目单页，不合成下一页 | 关键词搜索，从页面提取 `t` Token 并随请求携带 | 详情与播放页给出稳定来源标识、剧集与 HLS 地址，支持 302 跟随 | 无分页能力，不含二次选集抓取；只解析静态 HTML，不执行 JS，加密播放列表拒绝 |
| xingfan（生产启用，四栏目索引与集中解析） | 电视剧、电影、动漫、综艺四栏目，索引页分页 | 支持关键词搜索 | 详情给出基础信息与选集，`zanpiancms_player` 聚合 id 经解析接口换取线路 | 挑战页与签名线路不绕过，仅取直连 HTTPS 线路；广告片段与 `#EXT-X-DISCONTINUITY` V1 不清洗 |
| pomo（生产关闭，聚合来源后置观察） | 七栏目目录，游标分页 | 站内目录搜索 `/?keyword=` | 详情先给基础元数据，再通过多 Provider 异步发现来源与剧集 | 不调用返回 500 的第三方 `parse` 接口，网盘链接不包装为播放候选；上游协议与真机实测未闭环 |

## 各站点解析规则

### ikanbot

**契约边界**：详情与线路解析缺失 `mtype`、`videoId` 等关键字段时返回 `ContractMismatch`，不猜测；播放候选仅接受通过安全白名单的 HTTPS HLS 地址，不把 `.m3u8` 或签名地址回写进播放页引用。

**解析要点**：电影 `/hot/index-movie-热门.html`、电视剧 `/hot/index-tv-热门.html` 与 `/search?q=` 提供目录与搜索；详情页同时给出标题和 `mtype`，随后请求 `/api/getResN?videoId=...&mtype=1|2`，从 `data.list` 的 `resData` 得到分组、选集与 `url`，按 `sourceId` 与 `episodeId` 精确定位线路。

**待核实与测试样本**：真实站点协议与线上播放尚未闭环，当前结论基于脱敏夹具与单测。样本覆盖范围与完整清单见[点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})。

### ncat22

**契约边界**：`paging=false`，目录不合成下一页；只解析静态 HTML，不执行 JS，也不绕过挑战或人机验证。播放页拒绝非规范 URL、非 HTTPS 媒体地址与不支持的 `#EXT-X-KEY`。

**解析要点**：电影 `/channel/1.html`、电视剧 `/channel/2.html`、动漫 `/channel/3.html` 为单页栏目，搜索 `/search?k=` 从页面提取 `t` Token 并随请求携带；`/detail/` 与规范 `/play/{vodId}-{sourceId}-{episodeId}.html` 给出稳定 `sourceId`、`providerId` 和剧集引用，播放页经 302 跟随取 HLS `src`，签名地址只留在会话候选中。

**待核实与测试样本**：真实站点使用许可与线上稳定性尚未闭环，当前结论以离线夹具为准。样本覆盖范围与完整清单见[点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})。

### xingfan

**契约边界**：`back.playerla.com` 挑战页与 `cf-mitigated: challenge` 一律拒绝，不绕过；`signed` 线路、指向挑战路径的 `cleanUrl` 与 `smartUrl` 不选用，广告片段与 `#EXT-X-DISCONTINUITY` 原样播放，V1 不清洗。

**解析要点**：只登记电视剧 `/dianshiju/`、电影 `/dianying/`、动漫 `/dongman/`、综艺 `/zongyi/` 四个栏目，`/xijupian/` 不在登记范围；索引页按 `index-N` 分页并支持搜索，播放页提取 `zanpiancms_player` 聚合 id，请求 `https://new.playerla.com/api/hub/resolve` 解包 `lines[]`，按 `priority` 降序取通过 HTTPS 校验的直连 `url`。

**待核实与测试样本**：`xingfan` 同时承担默认首选目录站角色，上游模板与线路字段变化需要重新比对。样本覆盖范围与完整清单见[点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})。

### pomo

**契约边界**：不调用返回 500 的第三方 `parse` 接口，不执行页面脚本，也不访问媒体分片；网盘链接不包装为播放候选，`fengbao` 直链只保留在内存索引，不写入选集引用。

**解析要点**：站内目录与搜索（`/?keyword=`）取栏目、作品与基础详情；播放来源发现走另一套多 Provider 接口，先 `api.php?type=auto_search` 发现 Provider，再 `api.php?type=auto_detail` 取来源与剧集；`fengbao`、`xigua`、`tiantang`、`feifan` 按稳定 provider 别名归类。

**待核实与测试样本**：生产门禁默认关闭，聚合来源的线上可用性与真机播放尚未闭环。样本覆盖范围与完整清单见[点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})。

## 搜索与可播性边界

跨站搜索只查询门禁放行且支持搜索的站点，单站失败与其他站隔离；搜到但无可用线路时，详情保留作品与选集信息并禁用播放，禁止静默替换为同名不同作品。跨站匹配与自动选源见[点播数据架构]({{< relref "/docs/develop/data/vod" >}})，运行期故障转移见[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})。

## 相关文档

- [点播数据架构]({{< relref "/docs/develop/data/vod" >}})
- [点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})
- [点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})
- [点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})
