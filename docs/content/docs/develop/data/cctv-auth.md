---
title: CCTV 直播鉴权机制与原生直连
linkTitle: CCTV 鉴权与原生直连
description: 央视直播 VDN 鉴权机制解决什么问题、包含哪些协议与签名信息、流格式特征，以及这些事实如何改变 LiveTV 的播放架构
weight: 60
---

央视频道（`cctv:` 前缀）没有固定直链，官网按次鉴权临时签发播放地址。本篇说明这套机制要解决什么、包含哪些信息，以及它给播放架构带来的结论，按四步展开：

```text
问题 → 机制要解决什么（签发一次性凭证）
信息 → 一次鉴权请求与签名包含哪些内容
验证 → 用一组实测确认这些事实
结论 → 对播放架构的判断
```

## 1. 机制定位与目标

CCTV 鉴权按频道、按时间签发一次性播放凭证，防止直链被长期固定分发。

官网直播页 `tv.cctv.com/live/{频道}/m/` 打开时，页面里的 JavaScript 会向 `vdnx.live.cntv.cn` 发一次带签名的鉴权请求，服务端验证通过后临时返回一个 HLS 播放地址。

对 LiveTV 而言，核心问题是：官方网页用一段内联脚本完成签名，客户端能否在本地复现同样的计算，拿到原生播放器可直接消费的流地址。实测答案是**可以**——签名算法还原为一次标准 MD5 计算，鉴权能稳定拿到 HLS 地址。

> [!WARNING]+ 鉴权成功不等于直接出画
> 鉴权拿到的分片是明文 MPEG-TS 容器，但视频 NAL 载荷另有加密层，原生直连未解密会得到灰屏与花屏。这一加密层的取证结论见[逆向研究档案]({{< relref "/docs/archive/cctv-stream-decrypt-reverse" >}})，已落地的本地解密链路见 [CCTV 直播流本地解密方案]({{< relref "/docs/develop/player/stream-decrypt" >}})。本篇下述鉴权机制本身保持不变。

## 2. 鉴权协议与签名构成

### 2.1 一次鉴权请求

```text
GET https://vdnx.live.cntv.cn/api/v3/vdn/live
    ?channel=cctv1&vn=1000&pdrm=1&uid=&hbss=1797157423596
Header: auth-key = 1797157423596-149-d8b5517c58e19338a5a00515712471ef
```

- `channel` 是频道裸 id，`hbss` 是毫秒时间戳，两者也出现在查询串里。
- `auth-key` 是签名头，由三段拼成：`{hbss}-{3 位随机数}-{32 位 md5}`。
- 缺少签名头返回 `status:20`，签名参数不匹配返回 `status:25`，都不给流地址。

### 2.2 签名算法

签名明文是四段字符串直接拼接，取标准 MD5 后转小写：

```text
auth-key = hbss + "-" + rand + "-" + md5(channel + hbss + rand + 固定指纹盐)
```

| 输入 | 含义 | 约束 |
|---|---|---|
| `channel` | 频道裸 id | 必须与查询串一致，签名绑定频道，跨频道复用被拒 |
| `hbss` | 毫秒时间戳 | 与查询串一致；服务端容差极宽，实测 ±1 小时仍通过 |
| `rand` | 3 位随机数 | 必须恰好 3 位数字，1/2/4 位或字母都被拒 |
| `固定指纹盐` | 官方 JS 里硬编码的 32 位十六进制串 | 实测只有它能通过，换任何伪造值都被拒 |

官方脚本里那个同名的 `setH5Str` 函数经实测就是标准 MD5（`setH5Str('abc')` 与标准 MD5 逐字符一致），不是 HMAC，也不是自研哈希。

### 2.3 固定指纹盐而非设备指纹

签名里的 `fp` 容易误认为设备指纹，但三项事实证明它是官方下发的固定常量：

- 多个**独立浏览器会话**里它恒定不变；
- 全链路抓包**没有任何指纹注册或上报请求**，它随脚本一起下发；
- 换成全 0、随机串、`md5('abc')` 等伪造值全部鉴权失败。

因此它是一道公开的固定盐，不是绑定用户设备的凭据。这一点决定了应用可以完全离线复现签名，无需模拟设备指纹运行时。

### 2.4 签发出的流格式特征

鉴权响应的 `manifest.hls_cdrm` 给出 HLS master 地址，下面挂多档清晰度（高清到标清）。沿 master → media playlist → 分片一路拉取，分片的**容器**是标准 MPEG-TS（每 188 字节一个 `0x47` 同步字节，`Content-Type: video/MP2T`）。

容器可拉取只是必要条件：分片内的视频载荷另有加密层，直接喂给 Media3 会解出灰屏与花屏。这层加密的取证与本地解密实现不在本篇职责内，见[CCTV 直播流本地解密方案]({{< relref "/docs/develop/player/stream-decrypt" >}})与[逆向研究档案]({{< relref "/docs/archive/cctv-stream-decrypt-reverse" >}})。

## 3. 验证事实

| 维度 | 结果 |
|---|---|
| 算法复算 | Hook 抓到的明文算出的 MD5 与真实 `auth-key` 第三段精确一致 |
| 自制签名 | 自选随机数 + 固定盐生成的新签名，服务端返回 `ack=yes / status=1 / play=1` |
| 频道覆盖 | `cctv1`–`cctv17` 逐频道独立签名全部鉴权通过 |
| 伪造指纹 | 全 0 / 随机 hex / 短串全部返回 `status:25` |
| 时间戳 / 随机数 | 时间戳 ±1 小时可用；随机数必须恰好 3 位数字 |
| 分片容器格式 | HTTP 200、`video/MP2T`、首字节与每 188 字节均为 `0x47`（容器明文；视频载荷由本地解密层还原） |

个别频道（如 CCTV-3 / CCTV-8 部分时段）会返回 `ack=yes / status=2 / play=0` 并附带面向移动端网页的时段软提示，但 `manifest.hls_cdrm` 依然完整下发含音视频轨的 HLS 流，同样按有效鉴权放行；若真遇空流则由起播失败回退机制接管。

## 4. 架构结论

鉴权可由本地复现签名算法完成，不依赖 WebView 运行官方脚本；鉴权链路收敛为：

```text
现状                                 收敛后（原生为主 + WebView 兜底）
手机 cctv → 隔离 WebView             手机 cctv → 原生 Media3 为主，失效回退隔离 WebView
电视 cctv → 拦截、提示不支持          电视 cctv → 原生 Media3
mgtv / 静态 → 原生 Media3            mgtv / 静态 → 原生 Media3（不变）
```

对应的改动面只有四类，播放器主体不用动：

- **数据层**：`data/cctv/` 下新增鉴权签名、HTTP 抓取与流解析组件（沿用 `HttpURLConnection` 与 `org.json`，项目无 OkHttp）；产出带 HLS mime 与 Host 白名单的 `ResolvedStream`。
- **路由层**：`RoutingStreamResolver` 从 `mgtv:` / fallback 二选一扩为 `cctv:` / `mgtv:` / fallback 三选一，`LiveTvApplication` 装配处注入新解析器。
- **入口层**：电视端不再把 `cctv` 判为不支持，手机端不再默认跳 WebView，统一走共用播放宿主的原生切台。
- **测试**：新增签名、解析器、路由与入口策略单测；`data/cctv/` 源码守卫把“名录类”与“端点常量类”分开约束。

关键点在于：`PlayerManager` 只消费 `StreamResolver` 返回的 `ResolvedStream`，只要解析器交出有效 m3u8 地址并配合 `media/` 层解密数据源，播放宿主、重试状态机与 Media3 桥接全部复用。

> [!NOTE]+ 载荷加密由本地解密层解决
> 本节结论解决“能否本地拿到流地址”。原生直连出画曾遇到视频载荷加密导致的灰屏与花屏，该问题已由[央视直播流本地解密链路]({{< relref "/docs/develop/player/stream-decrypt" >}})解决并在真机验证通过，央视 1–17 已可原生清晰出画。WebView 兜底通道的触发与接管见[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})。

原生直连是主路径，但固定盐、鉴权接口或 CDN 路径都可能随官方版本变化而失效，因此保留隔离 WebView 作为手机端兜底。这一通道的接管时机、槽位预热与尾帧交接细节属播放内核层职责，见[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})，各接入点见[代码地图与分层架构]({{< relref "/docs/develop/architecture" >}})，双引擎方案的来由见[设计与路线图]({{< relref "/docs/develop/roadmap" >}})。

## 参考

- 完整逆向证据、签名复现代码与逐项验证记录：仓库根目录 `docs/2026-12-13_CCTV-VDN-auth-reverse-report.md`（研究档案，不随站点发布）
