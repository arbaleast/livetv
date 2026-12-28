---
title: MGTV 播放接入与 CDN 回源安全
linkTitle: MGTV 播放接入
description: ResolvedStream 进入 PlayerManager 后的 MGTV 播放流程、ScopedHeaderDataSourceFactory 逐跳清头与 Host 白名单、*.qing.mgtv.com 明文回源例外
weight: 21
aliases: ["/docs/develop/mgtv-player"]
params:
  doc_status: implemented
---

MGTV 频道在拿到带域名白名单的 `ResolvedStream` 后，由 `PlayerManager` 接入 Media3 内核处理 CDN 重定向与请求头隔离；签名算法与白盒选源见[MGTV 签名选源与会话刷新]({{< relref "/docs/develop/data/mgtv-source" >}})，内核装配与重试见[Media3 通用原生播放内核]({{< relref "/docs/develop/player/media3-pipeline" >}})。

## 1. 从 ResolvedStream 到出画

```mermaid
flowchart TD
    Stream["ResolvedStream：流地址、请求头与允许域名后缀"] --> Manager["PlayerManager 装配 ScopedHeaderDataSourceFactory"]
    Manager --> Header["首跳按 Host 白名单过滤请求头"]
    Header --> Hls["ExoPlayer 请求 HLS 清单与分片"]
    Hls -->|"301 / 302 重定向"| Clear["清空旧 DataSpec 全部请求头"]
    Clear --> Guard["VodRedirectGuard 解析 Location<br/>白名单保留专用头，非白名单剥离专用头后放行"]
    Guard -->|"跳数未达上限"| Header
    Guard -->|"超 5 跳或越界"| Fail["上抛错误，交 RetryPolicy 归一"]
    Hls --> Render["解码出画"]
```

`ScopedHeaderDataSourceFactory` 在 MGTV 场景包裹禁止自动跟随的 `HttpDataSource` 工厂并逐跳接管重定向；`301` / `302` 均由外层循环按跳处理，普通静态 IPTV 源仍沿用允许跨协议跳转的默认工厂。

## 2. 逐跳清头与白名单边界

### 2.1 Host 白名单与逐跳清头

`HeaderHostPolicy` 是纯策略类，供所有需要源站专用请求头的播放场景复用，**不是 MGTV 独占**：直播与 MGTV、VOD 都会按各自的允许域名后缀调用它。白名单为空时不限制；白名单非空时按精确域名或子域名后缀匹配（防 `evilmgtv.com` 这类后缀伪造），拦截带 `userinfo` 的 URL，并在 `requireHttps = true` 时只放行 HTTPS。

`ScopedHeaderDataSourceFactory` 最多跟随 `MAX_REDIRECTS = 5` 跳。每一跳先清空旧 `DataSpec` 上的全部请求头，再用 `HeaderHostPolicy.filterHeadersForUrl` 按新目标域名重算：命中白名单才重新附上 `Referer` 等专用请求头，未命中则剥离全部旧请求头后继续请求，避免跨域跳转时泄漏给第三方节点。VOD 分支在跳转前额外执行 HTTPS 与 `VodUrlSafetyPolicy` 校验，由 `VodRedirectGuard.resolve` 统一裁决目标协议与主机；直播 / MGTV 分支（`requireHttps = false`）不因目标不在 Host 白名单而拒绝跳转：白名单目标保留专用头，非白名单目标剥离专用头后放行。

### 2.2 明文回源例外

[302 明文回源]({{< relref "/docs/appendix/glossary#term-cleartext-origin" >}})指 `*.qing.mgtv.com`：芒果 CDN 边缘节点把 `https://` 的 `.m3u8` 请求 `302` 到明文 `http://hlsal-*.qing.mgtv.com/...`，强改为 `https://` 会直接返回 `403`。直播侧 `requireHttps = false`，重定向策略不因目标为明文或不在 Host 白名单而拒绝跳转；实际明文连接在 `res/xml/network_security_config.xml` 中**仅对 `*.qing.mgtv.com` 放行**（Debug 构建额外放行本地回环），其余域名维持全局禁止明文流量。该例外不改动[Host 白名单与逐跳清头]({{< relref "/docs/appendix/glossary#term-host-allowlist" >}})的专用头过滤规则，也不扩大到其他 CDN 域名。

## 3. 归口后的测试与真机验证

改动重定向过滤、请求头隔离或 URL 安全校验后，跑以下纯 JVM 单测：

```bash
./gradlew testDebugUnitTest \
  --tests "*HeaderHostPolicyTest" \
  --tests "*StreamHardeningRegressionTest" \
  --tests "*StreamRefreshCoordinatorTest" \
  --tests "*VodMediaHooksTest" \
  --console=plain --no-daemon
```

> [!IMPORTANT] 必须上真机验证的改动
> 修改 `ScopedHeaderDataSourceFactory` 的 `301` / `302` 跟随或 `network_security_config.xml` 放行范围时，纯 JVM 单测无法覆盖真实 CDN 跳转协议与网络栈行为，交付前须在 64 位真机上确认 MGTV 频道出画、请求头未泄漏到第三方域名。

## 相关文档

- [MGTV 签名选源与会话刷新]({{< relref "/docs/develop/data/mgtv-source" >}})
- [Media3 通用原生播放内核]({{< relref "/docs/develop/player/media3-pipeline" >}})
- [版本基线与运行参数]({{< relref "/docs/reference/parameters#native-playback-threshold-table" >}})
