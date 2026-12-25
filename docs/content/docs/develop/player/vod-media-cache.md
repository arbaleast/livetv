---
title: VOD 磁盘媒体缓存
linkTitle: VOD 磁盘媒体缓存
description: 聚合点播 HLS 与 Progressive 媒体字节的 Media3 磁盘缓存实现架构，覆盖依赖、装配分流、元数据净化、键身份、异常降级与验证门禁
weight: 101
params:
  doc_status: implemented
---

## 1. 范围与明确不做项

本页规定聚合点播媒体字节的磁盘缓存规格，适用对象为 `PlayerManager.playVod()` 入口且 `channel == null` 的播放会话中明确判定为 HLS 或 Progressive 的媒体流。缓存只保存传输层媒体字节区间：经 `CacheDataSource` 成功提交且未被 LRU 淘汰或系统回收的媒体字节区间可跨次复用。

明确不做项：

- 直播流（Static IPTV、MGTV、央视直播与解密流）与任何 `channel != null` 的播放链路，包括 CCTV 4K 原生解密流。
- MIME 与扩展名均无法判定的未知流类型，Fail-Closed 直连，不入盘。
- Master Playlist、Media Playlist 与 `VodOneShotManifestHandoff` 一次性内存清单交接。
- AES-128 Key、解密后明文及任何自定义 TS 解密载荷。
- 重定向 URI 元数据（`exo_redir`）与 `custom_*` 等未知元数据键。

### 1.1 职责正交

媒体字节缓存只作用于 Media3 传输层，与[点播数据架构与来源]({{< relref "/docs/develop/data/vod" >}})中的会话缓存、[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})中的续播位置与故障转移各守边界：

- 不替代 `VodSessionCacheResolver` 的解析会话缓存；签名过期仍按既有 `forceRefresh` 裁决回源重解析。
- 不替代 `VodSessionController.resumePositionMs` 与跨集续播时间轴定位；缓存命中只影响媒体字节来源，不改变播放位置语义。
- 不替代 `VodMetadataDiskCache` 的元数据持久化与海报、快照缓存。

## 2. 依赖、目录与生命周期

### 2.1 依赖与持久化索引

显式声明 `androidx.media3:media3-database:1.4.1` 与 `androidx.media3:media3-datasource:1.4.1`，初始化使用 `StandaloneDatabaseProvider(applicationContext)` 提供的数据库提供者构造 `SimpleCache`。禁止使用两参 `SimpleCache(File, CacheEvictor)` 构造：该构造传入空数据库提供者，使 `CachedContentIndex` 的存储后端为空、索引退化为纯内存，进程重启后磁盘文件与索引失联。

`VodMediaCache` 是位于 `com.livetv.android.media` 的进程级单例，独占子目录 `cacheDir/vod_media_cache/`。该目录当前无其他模块占用，且项目内不存在删除 `cacheDir` 根目录的清理逻辑。

### 2.2 淘汰粒度与容量

淘汰器采用 `LeastRecentlyUsedCacheEvictor`，按 `CacheSpan` 粒度淘汰；Media3 1.4.1 中 `CacheDataSink.DEFAULT_FRAGMENT_SIZE` 为 `5242880` 字节（5 MiB），因此一次淘汰的最小粒度为单个 5 MiB 分片区间。

容量上限为手机 `384 MiB`、TV `192 MiB`，参数权威基线见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

初始化全量容错：缓存目录锁冲突、建库失败或目录不可写时记录诊断并返回 `null`，本次进程周期降级为纯在线流，不阻断起播。

### 2.3 空间统计、清理与设置入口

空间占用读取 `Cache.getCacheSpace()`。用户清理采用逐 key `removeResource(key)`，跳过当前活跃播放 key；空闲态下可遍历全部 key 移除。严禁对活跃缓存目录调用 `deleteRecursively()`；全量删除标准 API 为先 `SimpleCache.release()` 解除目录锁，再由 `SimpleCache.delete(cacheDir, databaseProvider)` 连同数据库索引行清理，仅允许在空闲态使用。

首版在 `MobileSettingsActivity` 按现有分组卡片结构挂入「点播媒体缓存占用 + 一键清理」入口，与既有的更新缓存、加载文案缓存 Debug 菜单保持一致的清理语义。

## 3. 数据源与 `MediaSource` 装配架构

### 3.1 按流类型与 `C.DATA_TYPE_*` 分流

直播与 CCTV 4K 保持 `ScopedHeaderDataSourceFactory` 纯网络直连。VOD 装配按流类型与 Media3 1.4.1 字节码核实的 `C.DATA_TYPE_*` 白名单分流：

```text
播放入口
├─ 直播 / CCTV 4K（channel != null）→ ScopedHeaderDataSourceFactory → 网络直连
└─ PlayerManager.playVod（channel == null）
   ├─ HLS（mimeType == APPLICATION_M3U8 或 StreamTypeDetector.inferMimeType 判定）
   │  └─ HlsMediaSource.Factory(VodHlsDataSourceFactory)
   │     ├─ DATA_TYPE_MEDIA (1)：.ts/.m4s 分片与 EXT-X-MAP 初始化分片
   │     │  → VodUrlValidatingDataSource → CacheDataSource → ScopedHeaderDataSourceFactory
   │     └─ 其他 dataType（MANIFEST 4 / DRM 3 / UNKNOWN 0 等）
   │        → ScopedHeaderDataSourceFactory 直连
   ├─ Progressive（明确 MP4 / MKV / WebM 等点播直链）
   │  └─ ProgressiveMediaSource.Factory
   │     → VodUrlValidatingDataSource → CacheDataSource → ScopedHeaderDataSourceFactory
   └─ 未知流类型 → Fail-Closed：DefaultMediaSourceFactory(ScopedHeaderDataSourceFactory) 直连
```

分流依据来自 `media3-exoplayer-hls` 1.4.1 字节码：Master Playlist 与 Media Playlist 均传入 `C.DATA_TYPE_MANIFEST (4)`；`HlsChunkSource` 为媒体分片创建 `mediaDataSource` 时传入 `C.DATA_TYPE_MEDIA (1)`，为 AES-128 Key 创建 `encryptionDataSource` 时传入 `C.DATA_TYPE_DRM (3)`；`EXT-X-MAP` 初始化分片复用同一 `mediaDataSource`，全 HLS 包内不存在 `createDataSource(C.DATA_TYPE_MEDIA_INITIALIZATION)` 调用，因此 `DATA_TYPE_MEDIA (1)` 同时承载 `.ts`/`.m4s` 与 `EXT-X-MAP`。`DefaultHlsDataSourceFactory.createDataSource(int)` 忽略 `dataType`，故必须显式装配 `HlsMediaSource.Factory(VodHlsDataSourceFactory)` 才能按类型白名单分流；若只需覆盖全部 HLS 类型，在现有 `DataSource.Factory` 上叠加缓存层即可。

### 3.2 URL 安全复用

`VodUrlValidatingDataSource` 复用同源 `requireHttps` 与 `urlSafetyCheck`（默认 `VodUrlSafetyPolicy.isAllowed`），在缓存命中路径上同样执行 HTTPS 与 Host/IP 字面解析准入，确保缓存命中不绕过 URL 安全策略。重定向逐跳校验与 Header 域名作用域继续由 `ScopedHeaderDataSourceFactory` 与 `VodRedirectGuard` 承担，播放列表内存交接仍走 `VodOneShotManifestResolver`，缓存层不改变当前会话的 302 基准地址。

## 4. `MetadataSanitizingCache` 无反射净化契约

缓存写入前净化 `ContentMetadataMutations`，保留 `ContentMetadata.KEY_CONTENT_LENGTH`（`exo_len`），剥离 `ContentMetadata.KEY_REDIRECTED_URI`（`exo_redir`）与 `custom_*` 等全部未知键，不使用反射。Media3 1.4.1 的 `getEditedValues()` 与 `getRemovedValues()` 返回不可变拷贝，必须构造新的 `ContentMetadataMutations` 再委托；`setRedirectedUri(mutations, null)` 内部调用 `remove("exo_redir")`，可清除历史残留。

```kotlin
override fun applyContentMetadataMutations(key: String, mutations: ContentMetadataMutations) {
    val sanitized = ContentMetadataMutations()
    val contentLength = mutations.getEditedValues()[ContentMetadata.KEY_CONTENT_LENGTH]
    if (contentLength is Long) {
        ContentMetadataMutations.setContentLength(sanitized, contentLength)
    }
    sanitized.remove(ContentMetadata.KEY_REDIRECTED_URI)
    delegate.applyContentMetadataMutations(key, sanitized)
}

override fun getContentMetadata(key: String): ContentMetadata {
    val inner = delegate.getContentMetadata(key)
    return object : ContentMetadata {
        override fun get(name: String, defaultValue: ByteArray?): ByteArray? =
            if (ContentMetadata.KEY_CONTENT_LENGTH == name) inner.get(name, defaultValue) else defaultValue
        override fun get(name: String, defaultValue: String?): String? =
            if (ContentMetadata.KEY_CONTENT_LENGTH == name) inner.get(name, defaultValue) else defaultValue
        override fun get(name: String, defaultValue: Long): Long =
            if (ContentMetadata.KEY_CONTENT_LENGTH == name) inner.get(name, defaultValue) else defaultValue
        override fun contains(name: String): Boolean =
            ContentMetadata.KEY_CONTENT_LENGTH == name && inner.contains(name)
    }
}
```

读侧包装的原因：`CachedContentIndex.getContentMetadata()` 返回 `DefaultContentMetadata`，其 `get(String, long)` 与 `contains(String)` 为 `final`，无法继承覆写；包装 `ContentMetadata` 接口仅白名单放行 `exo_len`，使 `ContentMetadata.getRedirectedUri()` 恒返回 `null`，从而让 `CacheDataSource.getRedirectedUriOrDefault()` 回退原始 URI，不转发任何历史重定向地址。

## 5. 身份透传与 `VodCacheKeyFactory` 契约

### 5.1 身份字段与 URI 规范化

`PlaybackSession` 定义不可变 `VodCacheIdentity(siteKey, workId, seasonNumber, episodeNumber, providerId, sourceId, episodeId)`，与现有 `VodEpisodeRef`、`VodLineCandidate` 一并透传至 `PlayerManager.buildMediaSource()`；站点标识、作品 ID、季集身份、提供者与线路标识在此前仅停留在上游裁决层，装配层缺失这些字段。

URI 规范化规则：

- 保留小写 `scheme`、`host` 与非默认 `port`；`https` 省略 `:443`，其余端口保留。Ikanbot 站源采样中分片域名为 `p.jisuts.com:999`，端口属于稳定身份的一部分。
- 保留完整 `path`；query 按键名字典序排序，仅剥离黑名单签名参数（`token`、`expires`、`expire`、`sign`、`signature`、`sig`、`auth`、`auth_key`、`t`），保留全部非黑名单参数。
- 严禁纳入 `DataSpec.position` 与 `DataSpec.length`。

最终缓存键为 `vod:v1:<kind>:<siteKey>:<sha256Hex(canonicalString)>`，`<kind>` 取 `hls` 或 `prog`，`canonicalString` 由 `VodCacheIdentity` 与规范化 URI 组成。业务身份参与摘要避免跨作品、季集与线路碰撞；SHA-256 摘要避免未知签名参数与完整 URL 明文落盘，非黑名单参数变化仍会导致缓存键变化。

### 5.2 站源实证摘要

站源 URL 形态来自仓库解析器、单测夹具与站源采样：

- Xingfan 两轮采样中 Master 与 Media 清单及分片 URI 完全一致，签名来自解析 JSON 的 `signed` 字段，未发现稳定 URL 查询签名参数名。
- Ikanbot 采样确认清单含 `#EXT-X-KEY:METHOD=AES-128` 与 `#EXT-X-MAP`，分片位于独立域 `p.jisuts.com:999` 且带 `token` 查询参数；`token` 属黑名单剥离对象，端口与路径保留。
- Ncat22 与 Pomo 采样受阻，采用保守黑名单加 SHA-256 摘要兜底；`token`、`expires`、`t` 与 `plugin`、`gid` 按各自解析器与夹具口径处理，未实测的签名参数名不写入键明文。

## 6. 异常降级与前置依赖

### 6.1 缓存错误与单次有界降级

Media3 1.4.1 中 `FLAG_IGNORE_CACHE_ON_ERROR` 的 `seenCacheError` 只绑定单个 `CacheDataSource` 实例，`open()` 不复位该标志，而 `CacheDataSource.Factory.createDataSource()` 每次分配新实例，因此跨请求不会自动持续旁路缓存。缓存异常需由应用层闭环，分两级处理：

- `NoRetryOnClientErrorPolicy` 对 `Cache.CacheException` 快失败，避免缓存读写异常进入 Media3 退避重试。
- `PlayerManager.handleVodPlaybackError` 委托 `VodCacheFallbackPolicy` 在位置采样之后、401/403/410 分支之前识别缓存异常，以当前 `currentPosition` 使用纯在线 `DataSource.Factory` 重建 `MediaSource` 并重新准备播放，配 `vodCacheFallbackUsed` 单次有界标志与 `generationGate` 世代号守护；标志仅随 `start`、`switchChannel`、`stop` 复位，`markPlaying` 不清零。降级为纯在线流后若再次出现 `Cache.CacheException`，直接按 `Fatal` 上抛，不再循环降级或重复访问缓存。

### 6.2 401/403/410 恢复职责边界

401/403/410 的同源单次重解析、切线与终态已统一收口至 `VodPlaybackFailoverController`，`PlayerManager` 收到 401/403/410 直接采位并上抛 `Fatal`，避免缓存命中与未缓存分片交织时触发双重 `forceRefresh`。

## 7. 验证门禁

### 7.1 JVM 单测

覆盖 `VodCacheKeyFactory`（规范化、黑名单、端口、身份防碰撞与摘要不含明文签名）、`MetadataSanitizingCache`（`exo_len` 保留、`exo_redir` 与未知键剥离、历史残留读侧屏蔽）、`VodMediaCache`（初始化容错、`CacheSpan` 淘汰、统计与逐 key 清理跳过活跃 key）、`NoRetryOnClientErrorPolicy`（`Cache.CacheException` 快失败）、`PlayerManager` 单次有界降级与 `VodCacheIdentity` 透传守卫；先跑定向单测，交付前跑全量 `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon`。

### 7.2 回环测试场景

扩展 `VodLoopbackServer` 增加动态 HLS 清单与 AES-128 分片构造、故障 `Cache` 注入能力，在 `VodLoopbackDataSourceInstrumentedTest` 与 `VodPlayerManagerInstrumentedTest` 覆盖下列 12 条场景：

1. 缓存空目录首次播放命中在线源，Range 206 精确切片提交缓存。
2. 同一规范化 URI 二次起播命中缓存，仅请求未缓存字节区间。
3. 动态签名参数变化但黑名单剥离后规范化 URI 一致，仍命中同一缓存键。
4. 非黑名单参数变化产生不同缓存键，不误命中旧内容。
5. `EXT-X-MAP` 初始化分片经 `DATA_TYPE_MEDIA` 缓存，Master/Media 清单与 AES-128 Key 不落盘。
6. `scheme` 与 `host` 大小写归一及非默认端口保留，跨主机端口不碰撞。
7. `302` 重定向逐跳校验在缓存命中路径不被跳过；跨主机跳转清除旧 Header。
8. 缓存命中时 `VodUrlValidatingDataSource` 仍拒绝非 HTTPS 与私网、环回地址。
9. 写侧注入含 `exo_redir` 与 `custom_*` 的 mutations，磁盘元数据仅保留 `exo_len`。
10. 故障 `Cache` 抛 `Cache.CacheException` 时快失败，按 `currentPosition` 单次降级纯在线流并播放成功。
11. 前段命中本地缓存、未缓存分片上游返回 401/403 时，触发一次有界重解析且不重复双重 force-refresh。
12. 逐 key 清理跳过当前活跃播放 key；空闲态全量清理后统计归零且无索引残留。

### 7.3 真机验证

纯 JVM 与回环测试无法覆盖双端目录权限、系统回收、旋屏重建与设置页交互，交付说明须标注真机必验项：手机与 TV 端首次起播与二次起播缓存命中、切 Tab 与竖横屏旋转后缓存目录不泄漏签名参数、`MobileSettingsActivity` 占用显示与一键清理、清理后仍能正常起播、缓存损坏与磁盘空间不足时降级纯在线不阻断播放。
