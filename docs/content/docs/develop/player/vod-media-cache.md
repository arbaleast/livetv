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
- Ncat22 采样受阻，采用保守黑名单加 SHA-256 摘要兜底；已确认参数名按解析器与夹具口径处理，未实测的签名参数名不写入键明文。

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

## 8. 多段缓存区间投影契约

### 8.1 只读暴露面边界

投影链路只向下暴露时间区间结果，不暴露缓存实现细节：

- `VodMediaCache` 在既有文件内提供内部封装的只读批量区间查询方法，入参为标准化后的键集合或流描述，返回排序后的只读区间列表；查询过程不修改索引、不触发淘汰、不发起网络请求。该契约守住 `ac2b` 对 `media/` 目录白名单的约束，不新增缓存实现类文件。
- `PlayerManager` 仅向界面暴露只读 `VodCacheProjectionContext(identity, streamKind, currentUrl, isFallbackUsed, isLive)`，由 `VodCacheIdentity`、流类型、当前播放 URL 与降级/直播标记构成。
- 严禁向 UI 暴露 `SimpleCache` 实例、`CacheSpan` 原始对象、`ContentMetadata`、签名参数或可写缓存句柄；UI 侧只消费不可变区间列表与上下文只读快照。

### 8.2 双流区间映射规则

| 流类型 | 输入来源 | 区间映射与校验 | 空投影条件 |
|---|---|---|---|
| HLS | 主线程读取 `Player.currentManifest` 中 `HlsManifest.mediaPlaylist` 的不可变引用；后台按 `playlist` 引用缓存分片 Key 表 | 分片 URI 经 `UriUtil.resolveToUri(baseUri, segment.url)` 归一后交 `VodCacheKeyFactory` 生成键；支持普通分片与 `#EXT-X-BYTERANGE` 偏移校验，仅当缓存覆盖该分片的起始偏移与有效长度时计入；按分片起止时间排序，相邻已缓存分片合并为有序时间区间 | 无 `mediaPlaylist`、清单换引用或键表未就绪时返回空列表 |
| Progressive MP4 / MKV | `CacheSpan` 与 `MetadataSanitizingCache` 保留的 `exo_len` | 字节区间按 `exo_len` 比例线性映射到时间轴，产出单段有序区间 | `exo_len <= 0` 或长度未知时退回仅画原生缓冲，不猜测时长 |
| 直播、降级纯在线与未知流 | 只读上下文判定 | 直接返回空列表，不触碰缓存索引 | `isLive == true`、`isFallbackUsed == true` 或流类型未知 |

HLS 清单可能随滚动窗口更新，后台 Key 表以 `playlist` 引用为代际边界：引用变化时重建表并丢弃旧代际回调，避免旧清单分片与新时间轴错位。`EXT-X-MAP` 初始化分片与主分片共同落在 `DATA_TYPE_MEDIA` 白名单内，投影只统计可定位到媒体时间轴的分片区间。

### 8.3 锁争用控制契约

- **实测基准（PKG110 真机 645 分片压测）**：真实 `SimpleCache` + `StandaloneDatabaseProvider` + `MetadataSanitizingCache` 下稀疏写入 45 个分片（含普通分片与 `EXT-X-BYTERANGE`），单次冷算（645 次 SHA-256）中位数 `28 ms`（P95 `45 ms`），Manifest 引用复用后的热刷（0 次重复 SHA-256）中位数 `0 ms`（P95 `1 ms`），2 秒节流刷新不阻塞播放线程。

Media3 1.4.1 的 `SimpleCache` 全部读方法共享实例 `synchronized` 锁，逐分片查询会在播放线程与 UI 刷新之间放大锁争用。投影刷新必须同时满足四项控制：

1. **`cache.keys` 单锁预筛**：一次批量取回已缓存键集合，未命中的分片直接跳过，避免对每个分片再进锁查询 `CacheSpan`。
2. **Manifest 级 Key 复用**：同一 `playlist` 引用在会话内复用解析后的分片 Key 表，URI 归一与 SHA-256 摘要只算一次；清单引用变化时才重建。
3. **可见性门控**：控制栏与横滑底轨均隐藏时暂停投影刷新，不因后台定时器持续持锁。
4. **事件驱动与节流刷新**：缓存写入、清单切换、可见性变化与起播事件触发刷新，刷新间隔约 2 s 节流；该毫秒数与压测结果待真机验收校准，不提前写入[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

> [!WARNING] 真机验收校准
> 节流周期、HLS 长清单的 Key 表构建耗时与长视频拖拽时的锁等待，须在手机与 TV 真机上结合回放压测校准；未校准前不在参数权威表登记毫秒值。

## 9. 手机端容量上限与只读来源统计

本节契约已落地，容量档位与归类参数同步登记至[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

### 9.1 手机端可配置容量上限与运行期安全回收

手机默认上限维持 `384 MiB`，TV 端 `192 MiB` 维持只读默认不变。手机端提供 `256 MiB` / `384 MiB` / `512 MiB` / `1 GiB` 四档可选上限，由 `PlayerUiPreferences.getVodMediaCacheMaxBytes(context)` 与 `setVodMediaCacheMaxBytes(context, maxBytes)` 持久化（含白名单校验，非法值自动回落 `384 MiB`），由设置页「缓存上限」四档选择卡读写。

运行期调小上限由 `VodMediaCache.trimUnusedResourcesToMaxBytes(newMaxBytes)` 按以下安全回收契约执行：

1. 严禁在运行期调用 `release()` 或重建活跃 `SimpleCache`，避免目录锁冲突、数据库索引失联与正在读取的 `CacheDataSource` 中断。
2. 当新上限小于当前占用时，在后台 IO 线程读取非活跃 key 关联 `CacheSpan` 的最近访问时间戳（`lastTouchTimestamp`），按最久未访问（LRU）顺序逐 key 调用 `removeResource(key)`，裁至 `<= newMaxBytes`，严格跳过 `activeKeys`。
3. 活跃占用已超过新上限时只回收非活跃部分，不打断当前播放；剩余超额待空闲态再收敛。
4. 下次冷启动按新上限初始化 `LeastRecentlyUsedCacheEvictor`，使后续写入与正常淘汰沿用新阈值。

### 9.2 只读来源与状态统计快照

`VodMediaCache.queryBreakdownSnapshot()` 返回不可变只读快照 `VodCacheBreakdownSnapshot`（含 `sources: List<VodCacheSourceStats>`），严禁暴露底层 `SimpleCache` 实例、`CacheSpan` 原始对象、原始 URL 或签名参数；读取过程不修改索引、不触发淘汰、不发起网络请求。

- 来源聚合按缓存键第 4 段 `sanitizedSiteKey` 分组；非 `vod:v1:` 前缀的历史或异常 key 兜底归入 `unknown`，界面展示「其他来源」。
- 状态切分按 `activeKeys` 互斥划分 `activeBytes` 与 `reclaimableBytes`，严格保证 `totalBytes == activeBytes + reclaimableBytes`；各来源字节按同一口径互斥累加，来源之和与总量一致。
- 展示名复用现有可读线路展示名映射（`xingfan`、`ikanbot`、`ncat22` 等），未映射的站点键以 `unknown` /「其他来源」兜底，不向界面透出原始站点标识或 URL。
- 单来源清理通过 `VodMediaCache.clearUnusedResourcesBySource(siteKey)` 只对该来源下非活跃 key 逐 key `removeResource(key)`，跳过 `activeKeys`，严禁目录递归删除；统计读取复用第 8.3 节的 `cache.keys` 单锁预筛与可见性门控，避免与播放线程争用锁。

## 10. 命中率观测与后台预热契约 {#vod-cache-hit-rate-warmup}

本节契约已落地并通过 PKG110 真机回环与预热验收。

### 10.1 会话级媒体缓存命中率观测

- **精确统计边界**：只统计经过 `CacheDataSource` 的媒体字节。`VodHlsDataSourceFactory` 已将 HLS 清单（`DATA_TYPE_MANIFEST`）与 AES-128 密钥（`DATA_TYPE_DRM`）路由至直连分支，两者绝不进入命中率分母；直播与未启用缓存态不产生计数。
- **每会话与世代独立归因**：`CacheDataSource.EventListener.onCachedBytesRead` 不携带 `sessionId`、`generation` 或 `DataSpec`，因此每次 `prepareVod()` 在 `PlayerManager` 内为当前播放构造绑定不可变 `(sessionId, generation)` 的局部 `CacheDataSource.Factory` 配置与统计接收器，复用底层单例 `SimpleCache` 与只读上游工厂；严禁在并发会话间动态修改共享 Factory 的监听器。写入前通过 `VodTraceRecorder.registerCacheMetricsGeneration(sessionId, generation)` 强制校验 `generation`，旧世代迟到回调直接丢弃，严禁回退写入全局活跃会话。
- **命中率计算口径**：指标为会话读取字节命中率，公式为 `cachedBytes / (cachedBytes + networkMediaBytes)`；经 Media3 1.4.1 `CacheDataSource.notifyBytesRead()` 字节码核实，`cachedBytesRead` 为每次回调后即清零的严格增量值，可直接累加，严禁混用缓存总占用 `cacheSizeBytes`。磁盘命中字节由 `CacheDataSource.Factory.setEventListener` 采集；媒体网络字节（`networkMediaBytes`）由仅包裹 `CacheDataSource` 上游的专用 `TransferListener`（`isNetwork == true`）采集，严禁挂在直播与点播共用的 `ScopedHeaderDataSourceFactory` 上。
- **同会话跨 `generation` 累计**：同一 `sessionId` 内因重解析或故障切线递增 `generation` 时，保留该 `TraceSession` 已确认的磁盘与网络字节累计值；仅匹配当前活跃 `generation` 的回调允许写入，旧世代尾包丢弃。指标收纳于 `VodTraceSessionSnapshot.cacheMetrics`（`VodCacheSessionMetrics`），纯内存滚动保留，随最近 20 会话淘汰，零磁盘写入，严禁携带 URL、域名、查询串、Token、请求头或签名。
- **忽略、降级与不完整统计口径**：`onCacheIgnored`（区分 `CACHE_IGNORED_REASON_UNSET_LENGTH` 与 `CACHE_IGNORED_REASON_ERROR`）与 `fallbackUsed` 分别记账，不将 `onCacheIgnored` 等同于应用级故障降级；`fallbackUsed` 仅在 `VodCacheFallbackPolicy` 实际切换纯在线流时置位，不重复计数。触发降级绕过 `CacheDataSource` 后，`hitRatePercent` 返回 `null`，诊断摘要命中率展示为 `—` 并标注已降级在线，不拿不完整字节计算百分比。
- **弹窗展示条件**：`VodPlaybackDiagnosticsDialog`（手机与 TV 共用）在会话摘要行与脱敏导出报告中，展示条件为 `cacheMetrics.hasAnyActivity`（即 `cachedBytes + networkMediaBytes > 0 || cacheIgnoredCount > 0 || fallbackUsed`）；直播与未启用缓存态零干扰。

### 10.2 SimpleCache 后台预热与真机实测

- **共享同步初始化与失败边界**：`VodMediaCache.warmUpAsync(context)` 与设置页等后台入口共用同一同步锁保护的 `getCacheOrNull()` 初始化入口，确保同目录同时只初始化一个 `SimpleCache`；仅捕获 `applicationContext`，严禁持有 `Activity` 或 `View` 引用。初始化成功后不重复执行；任务在进入 `getCacheOrNull()` 前被取消或投递异常时允许再次触发；一旦 `getCacheOrNull()` 真实初始化失败，沿用第 2.2 节进程周期降级纯在线语义，不再重复建库。主线程播放装配只调用无锁快路径 `getCacheIfReadyOrNull()`：缓存已发布则直接返回，未就绪（含 `warmUpAsync()` 正在初始化）立即返回 `null` 并走纯在线降级，绝不等待初始化锁；同时触发一次幂等后台预热，后续切集/续播自动命中缓存。
- **幂等入口与双端触发时机**：`VodMediaCache.warmUpAsync(context)` 通过 `AtomicBoolean` 去重，并在独立后台 IO 线程记录只读耗时 `lastWarmUpDurationMs()`；手机端在 `MobileMainActivity` 首次切入「影视」Tab、`VodDetailActivity` / `VodCatalogActivity` / `VodPlayerActivity` 首帧后执行 `window.decorView.post` 投递预热；纯直播启动与观看路径全程零触发，不影响首页首帧 TTFF。
- **PKG110 真机实测结论**（`VodCacheHitRateAndWarmUpInstrumentedTest`）：
  - `warmUpAsync(context)` 真实 `SimpleCache` 后台预热耗时 `41 ms`（二次调用去重返回 `false`）。
  - 同分片回环冷播命中率 `0%`（`cached = 0 B`、`network = 262,144 B`），热播回放命中率 `100%`（`cached = 262,144 B`、`network = 0 B`）。
  - 真实聚合源在跨集连播或并发预取下的源站 429 限流与动态路径 Token 命中率表现，留待下一集静默预取阶段结合真机长播继续实测。

## 11. 下一集开头静默预取契约 {#vod-next-episode-prefetch}

本节契约已落地并通过 PKG110 真机回环验收，由 `VodNextEpisodePrefetchPolicy`、`VodNextEpisodePrefetcher` 与 `VodPlaybackCoordinator` / `VodPlayerActivity` 协同实现。

### 11.1 触发条件与网络门控

- **触发窗口**：`VodNextEpisodePrefetchPolicy.shouldTrigger()` 仅在当前点播集稳定播放且接近末尾（剩余时长 `<= 60 s` 或播放进度 `>= 90%`）、且同季存在下一集（不跨季、已是最后一集不触发）时允许触发一次；每集通过 `triggeredIdentities` 去重最多预取一次，避免重复请求。
- **非计费网络门控**：`VodNextEpisodePrefetchPolicy.isUnmeteredNetwork(context)` 仅在非计费网络（Wi-Fi 或 TV 有线以太网，`NET_CAPABILITY_NOT_METERED`）下放行；移动蜂窝网络、无网络与纯直播路径全程零触发。
- **降级与熔断**：若当前进程媒体缓存已触发降级（`VodCacheFallbackPolicy`）或 `getCacheOrNull()` 不可用，直接跳过预取。

### 11.2 隔离执行与防串态

- **独立执行与取消令牌**：`VodNextEpisodePrefetcher` 使用独立低优先级单线程执行器（`Thread.MIN_PRIORITY`）与独立 `VodPreparationToken` 执行下一集地址解析与字节预取（`VodControlCancellation.Scope(token = token, trace = null)`），严禁复用当前播放会话的 `VodControlCancellation.Scope`，严禁写入或修改当前会话的 `sessionPlanner`、`VodSessionController` 状态或续播点。
- **即时取消边界**：`VodPlaybackCoordinator` 在 `startEpisode`、`skipCurrentLine`、`onHostStopped`、`release` 联动调用 `nextEpisodePrefetcher.cancel()` / `release()`，立即中止在途解析与 `CacheWriter` 读取。
- **零故障污染**：预取阶段的解析失败、超时、401/403/410 或 429 限流均静默中止，严禁写入当前播放会话的 `VodTraceRecorder` 故障事件、负缓存或终态错误提示。

### 11.3 Key 对齐、选轨边界与预取预算

- **7 元组 `VodCacheIdentity` 对齐**：`VodNextEpisodePrefetchPolicy.isSameOriginForPrefetch()` 仅针对同 `siteKey` 与 `providerId` 的下一集构造完整 7 元组 `VodCacheIdentity`（与真正切到下一集播放时 `PlayerManager` 使用的身份完全一致），确保预取写入的缓存 Key 与实播 100% 命中对齐。
- **重定向后的清单基地址**：预取 HLS 清单时以 `DataSource.getUri()` 返回的最终 URI 作为解析基地址，主清单与后续媒体清单均按各自重定向后的最终 URI 解析相对 variant 与分片地址，不能沿用重定向前的请求地址。
- **HLS 预取范围**：面对单一 `HlsMediaPlaylist` 或单 variant 主清单时，按顺序预取初始化分片 `initializationSegment`（`EXT-X-MAP`，若存在）及前 `3` 个媒体 `Segment`；面对多码率主清单（`HlsMultivariantPlaylist` 且 `variants.size != 1`）时保守跳过，避免与实播 ABR 选轨不一致造成浪费。
- **Progressive 预取范围**：MP4 / MKV 等渐进式流仅预取开头 `5 MiB` 媒体字节（含头部元数据与起播片段），不拉取整集。

### 11.4 安全红线、淘汰约束与真机实测

- **零敏感落盘**：复用 Media3 `CacheWriter`、URL 安全校验与剥离签名的 `VodCacheKeyFactory`，严格遵守零签名 URL、零清单、零 AES-128 密钥与零 `exo_redir` 落盘红线。
- **预取上游安全边界**：生产 `VodPlaybackCoordinator` 为下一集预取装配 `ScopedHeaderDataSourceFactory` 包装的 `VodNonRedirectingHttpDataSourceFactory(requireHttps = true)`，清单、variant 与分片每一跳都重新执行 HTTPS 与 `VodUrlSafetyPolicy.isAllowed`，禁止 `DefaultHttpDataSource` 自动跟随同协议重定向；`VodNextEpisodePrefetcher` 保留可注入 `upstreamFactory` 参数，测试仍可提供环回数据源。
- **容量与活跃保护**：预取写入受 `SimpleCache` 既有容量上限（手机可配置四档 / TV `192 MiB`）与 LRU 淘汰约束，且不抢占或驱逐当前正在播放集的活跃 key。
- **PKG110 真机回环实测**（`VodNextEpisodePrefetchInstrumentedTest`）：
  - 单一 `HlsMediaPlaylist` 预取落盘 `4` 项（`EXT-X-MAP` + `seg0..seg2`），切集读取 `seg0.m4s` **100% 命中磁盘**（切集后 `0` 次额外网络请求）。
  - 多码率主清单保守跳过（预取 `0` 项）。
  - HTTP 429 静默隔离，当前 `VodTraceRecorder` 会话 `0` 故障污染。
