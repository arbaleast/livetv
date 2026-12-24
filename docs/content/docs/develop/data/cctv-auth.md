---
title: CCTV 直播鉴权机制与原生直连
linkTitle: CCTV 鉴权与原生直连
description: 央视 VDN 直播鉴权请求与签名算法、响应解析条件、ResolvedStream 输出契约、失败映射与验证证据（覆盖 cctv1–cctv17）
weight: 60
params:
  doc_status: implemented
---

CCTV 直播地址通过带时间戳签名的请求动态获取；服务端验证频道、时间戳与签名后返回 HLS master 地址。签名的时间容差与返回地址的有效期是两个不同概念，分别由服务端签名校验与客户端刷新策略处理。

## 1. 鉴权机制与适用范围

`cctv:` 频道无固定直链，官网直播页按频道与时间签发 HLS 播放地址，由 `CctvDnSigner` 在本地复现官方网页播放器内联脚本的签名计算，请求不携带 Cookie、不冒用他人会话。

VDN 直播解析仅覆盖 `cctv:cctv1`–`cctv:cctv17`：`CctvDnStreamResolver.isLiveChannelKey` 严格校验 `number in 1..17 && k == "cctv$number"`。`cctv:cctv4k` 因原生 wasm 解密 trap 未闭合、当前回退 WebView，`cctv:cctv8k` 为点播轮播，两者均不走 VDN 解析；命中非范围频道时 `CctvDnStreamResolver` 返回 `StreamResolveError.UNSUPPORTED_SOURCE` 且不发起抓取，`RoutingStreamResolver.isCctvWebViewFallback` 将 `cctv:` 前缀中非原生可播频道判为 WebView 兜底。

> [!WARNING]
>
> 明文 MPEG-TS 容器可拉取不等于可直接出画：分片内的视频 NAL 载荷另有加密层，未解密直接送 Media3 会出现灰屏与花屏。取证结论见[逆向研究档案]({{< relref "/docs/archive/cctv-stream-decrypt-reverse" >}})，已落地的本地解密链路见 [CCTV 直播流本地解密方案]({{< relref "/docs/develop/player/stream-decrypt" >}})。

## 2. 请求与签名算法

官方 VDN 鉴权请求格式如下，`hbss` 与查询串一致，`auth-key` 由签名头携带：

```text
GET https://vdnx.live.cntv.cn/api/v3/vdn/live
    ?channel=cctv1&vn=1000&pdrm=1&uid=&hbss=1797157423596
Header: auth-key = 1797157423596-149-d8b5517c58e19338a5a00515712471ef
```

`auth-key = {hbss}-{3 位随机数}-{32 位小写 MD5}`，签名明文为四段字符串直接拼接后取标准 MD5 并转小写：

```text
auth-key = hbss + "-" + rand + "-" + md5(channel + hbss + rand + FINGERPRINT_SALT)
```

| 输入 | 含义 | 约束 |
|---|---|---|
| `channel` | 频道裸 id | 必须与查询串一致，签名绑定频道，跨频道复用被拒 |
| `hbss` | 毫秒时间戳 | 与查询串及 `auth-key` 第一段一致；实测 ±1 小时仍可通过 |
| `rand` | 3 位随机数 | 必须恰好 3 位数字，1/2/4 位及非数字被拒 |
| `FINGERPRINT_SALT` | 官方 JS 硬编码的固定指纹盐 | 换成任意伪造值都会被服务端拒绝 |

官方脚本中同名的 `setH5Str` 函数经实测就是标准 MD5（`setH5Str('abc')` 与标准 MD5 逐字符一致），不是 HMAC，也不是自研哈希。

`hbss` 实测 ±1 小时仍可通过，属于服务端对签名时间戳的容差；不能据此推导签名只能使用一次，也不能把 HLS 地址的有效期等同于 1 小时。鉴权响应未给出明确有效期，地址保鲜由客户端保守 TTL 与刷新协调器承担，见[第 4 节](#4-resolvedstream-输出契约与职责边界)。

签名中的 `fp` 是固定指纹盐而非设备指纹，三项证据为：多个独立浏览器会话中该值恒定不变；全链路抓包没有任何指纹注册或上报请求，它随官方脚本一起下发；换成全 0、随机串或 `md5('abc')` 等伪造值全部鉴权失败。因此应用可完全离线复现签名，无需模拟设备指纹运行时。

## 3. 响应解析与放行规则

`CctvDnAuthResponse.parse` 采用 fail-closed 解析，必须同时满足三项条件才返回 `Parsed`：

1. `ack` 忽略大小写等于 `yes`；
2. `status` 属于可播状态码集合 `{"1", "2"}`（`PLAYABLE_STATUS_CODES`，`1` 为常态直播，`2` 为移动端 H5 时段软提示但仍签发完整音视频流）；
3. `manifest.hls_cdrm` 是非空的 `http://` 或 `https://` 地址。

`play` 字段**不作为解析器放行门禁**。CCTV-3 与 CCTV-8 部分时段在移动端参数下会返回 `ack=yes / status=2 / play=0` 并附带面向移动端 H5 的软提示，但 `manifest.hls_cdrm` 依然完整下发含音视频轨的 HLS 流，仍按有效鉴权放行。鉴权成功拿到 HLS 地址与播放器实际能出画是两件事：若放行后真遇空流，交由起播失败回退机制接管。

典型拒绝码 `status=20`（缺签名）、`status=21`（渠道受限无流）、`status=25`（参数或签名不匹配）以及非法 JSON、缺失或非法协议 `hls_cdrm` 均返回 `null`。

## 4. ResolvedStream 输出契约与职责边界

`CctvDnStreamResolver` 将解析结果装配为通用 `ResolvedStream`，逐字段如下：

| 字段 | 输出值 | 说明 |
|---|---|---|
| `url` | `parsed.hlsMasterUrl` | `manifest.hls_cdrm` 给出的 HLS master 地址 |
| `headers` | `emptyMap()` | 播放流不发 `auth-key` 或 Cookie |
| `allowedHeaderHosts` | `emptySet()` | 头透传 Host 白名单为空集合 |
| `mimeType` | `StreamTypeDetector.MIME_HLS` | 显式标明 HLS 类型 |
| `definitionLabel` | `"直播"` | 固定标签，不表达清晰度档位 |
| `requiresDecrypt` | `true` | 仅标记分片载荷需本地解密 |
| `expiresAtMs` | `clock.nowMs() + TTL_MS` | `TTL_MS = 60_000L` |

`allowedHeaderHosts` 控制请求头可向哪些 Host 透传，并非播放域名白名单。VDN 鉴权头仅用于鉴权请求本身，后续拉取 HLS 播放流不携带 `auth-key` 或 Cookie，因此 `headers` 与 `allowedHeaderHosts` 均为空。

当前解析器忽略 `preferredDefinition`、`rotateNode` 与 `reusePageUrl`，不实现手动清晰度选源，master playlist 直接交给 Media3 自适应处理；`requiresDecrypt = true` 仅作打标，解析器本身不感知解密细节。

`TTL_MS = 60_000L` 是客户端保守刷新期限，不是服务端返回的真实过期时间。`StreamRefreshCoordinator` 默认提前刷新窗口 `DEFAULT_REFRESH_LEAD_MS = 60_000L`，其 `ResolvedStream.isExpiringSoon` 判定为 `now + refreshLeadMs >= expiresAtMs`；两者同为 60 秒，因此当前同频道再次调用 `prepareForPlayback()` 时默认直接触发重新鉴权，不复用缓存。播放中遇 HTTP `403` 走协调器的单次刷新预算（`MAX_FORBIDDEN_REFRESH_ATTEMPTS = 1`），预算耗尽或遇 `429` 立即快速失败。

失败映射口径如下：非范围频道返回 `StreamResolveError.UNSUPPORTED_SOURCE`；`CctvDnAuthResponse.parse == null` 映射为 `HTTP_FORBIDDEN`；HTTP `403` 映射为 `HTTP_FORBIDDEN`、`404` 映射为 `HTTP_NOT_FOUND`、`429` 映射为 `HTTP_RATE_LIMITED`，其余 HTTP 状态与网络异常映射为 `NETWORK_ERROR`。

职责边界：

- 鉴权与解析：本页负责 `cctv1–cctv17` 频道标识到 HLS master `ResolvedStream` 的转换；
- 分片解密：见 [CCTV 直播流本地解密方案]({{< relref "/docs/develop/player/stream-decrypt" >}})；
- 播放失败兜底与全局路由：分别见 [央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}}) 与 [代码地图与分层架构]({{< relref "/docs/develop/architecture" >}})。

## 5. 验证证据与风险限制

### 5.1 自动化 JVM 单元测试

以下命令覆盖四组随构建自动执行的单测：

```bash
./gradlew testDebugUnitTest \
  --tests "*CctvDnSignerTest" \
  --tests "*CctvDnAuthResponseTest" \
  --tests "*CctvDnStreamResolverTest" \
  --tests "*RoutingStreamResolverTest" \
  --console=plain --no-daemon
```

| 测试类 | 覆盖维度 |
|---|---|
| `CctvDnSignerTest` | 已知向量 MD5 复算、3 位随机数归一化、`newHbss` 透传注入时钟 |
| `CctvDnAuthResponseTest` | `ack` 大小写不敏感、`status=2 / play=0` 放行、`status=20/21/25` 与 `ack=no` 拒绝、缺失或非 HTTP `hls_cdrm` 拒绝、非法 JSON 拒绝 |
| `CctvDnStreamResolverTest` | 成功流七字段契约与 TTL、点播频道不发起抓取直接判 `UNSUPPORTED_SOURCE`、鉴权被拒与 HTTP/网络错误映射、`extractCctvKey` / `isLiveChannelKey` / `isNativePlayable` 范围 |
| `RoutingStreamResolverTest` | `mgtv:` / 原生 CCTV / fallback 路由、`cctv4k` 走 WebView 兜底且不调用原生解析器、`isCctvNativePlayable` / `isCctvWebViewFallback` / `isDynamicChannel` 纯规则 |

### 5.2 历史实测与逆向档案

`2026-12-13` 的在线抓包与实测记录归档于仓库根目录 `docs/2026-12-13_CCTV-VDN-auth-reverse-report.md`，不随构建自动执行，也不随站点发布。该档案记录算法明文复算与真实 `auth-key` 第三段逐字符一致、自制签名获得 `ack=yes / status=1 / play=1`、`cctv1`–`cctv17` 逐频道独立签名通过、伪造指纹返回 `status:25`、时间戳 ±1 小时可用而随机数必须恰好 3 位数字，以及分片为 HTTP 200 且 `Content-Type: video/MP2T`、每 188 字节 `0x47` 同步字节的明文 MPEG-TS 容器。

### 5.3 风险限制

固定指纹盐、VDN 接口协议或 CDN 路径都可能随官方版本变化而失效，导致本地鉴权无法再换取可用 HLS 地址。此时手机端回退隔离 WebView 兜底，由官方网页脚本继续播放；兜底通道的接管时机与跨引擎切换见[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})。
