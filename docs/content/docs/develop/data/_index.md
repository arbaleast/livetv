---
title: 数据架构：结构、处理与存储
linkTitle: 数据架构
description: 全项目六类数据的领域模型、抓取解析链路与内存 / 磁盘存储边界——改任何字段、解析规则或缓存策略前先在这里定位它属于哪一层
weight: 30
aliases: ["/docs/develop/catalog", "/docs/catalog"]
---

本页是全项目的数据字典，覆盖频道目录、直播流、节目单、应用更新、日志与设备标识、点播内容六类数据的结构、来源、处理与存储边界，供维护数据链路的开发者在改字段、解析规则或缓存策略前定位所属层。数据来自随包静态文件或联网接口，驻留在进程内存或私有目录；终端用户行为见[产品简介]({{< relref "/docs/introduction" >}})与[使用指南]({{< relref "/docs/guide" >}})。

## 数据全景与分层设计

所有领域模型、纯 Kotlin 界面归约与处理策略集中在 `domain` 包（零 Android 依赖），`data` 包负责抓包、签名、DTO 映射与线程切换；点播子系统另由 `ui/vod/VodHostWiring` 装配站点注册表、缓存与存储，并直接消费 `data/vod/` 实现。完整包结构、单向依赖红线与两处装配边界见[架构图]({{< relref "/docs/develop/architecture" >}})。六类数据各走一条独立链路，互不写对方的存储。

| 数据类别 | 领域模型（`domain`） | 来源与解析（`data`） | 处理协调 | 存储归属 |
|---|---|---|---|---|
| 频道目录 | `Channel`、`ChannelCategory` | 随包 assets 静态名录 + MGTV 在线目录 | `CompositeCatalogCoordinator`、`ChannelCatalogMerger` | `ChannelCatalogStore` 进程内快照 |
| 直播流 | `ResolvedStream`、`StreamResolveResult` | MGTV 本地签名选源 + CCTV DN 鉴权 | `StreamRefreshCoordinator`、`SessionGenerationGate` | 会话缓存 + 匿名设备标识 |
| 节目单 | `CctvEpgProgram`、`CctvEpgResolution` | CCTV JSONP 接口 | `CctvEpgRepository` | `CctvEpgStore` 内存缓存 |
| 应用更新 | `AppUpdateManifest`、决策四态 | 自有清单主源、GitHub Release 清单镜像与 APK 加速源 | `AppUpdateCoordinator`、`AppUpdatePolicy`、`ReleaseMirrorPolicy`、`ReleaseResponsePolicy` | 私有目录文件 + 偏好 |
| 日志与标识 | `LogTag`、`LogSink`、`LogSanitizer` | 端侧采集与脱敏 | 无状态输出 | 匿名设备标识持久化 |
| 点播内容 | `VodWork`、`VodExternalId`、`VodMetadata`、`VodSeason`、`VodEpisode`、`VodPlayCandidate` | TMDB / 豆瓣元数据接口 + 后台播放提供者按需反查 | `VodDiscoveryProvider`、`VodMetadataMerger`、`VodSessionController`、`VodCandidatePreparationCoordinator` | 元数据缓存、本地收藏与历史、会话缓存 |

> [!IMPORTANT]
> 新增一类数据时沿用[分层单向依赖红线]({{< relref "/docs/develop/architecture#51-依赖红线与守卫现状" >}})：把可测的判定逻辑留在 `domain`，把网络与框架的脏活挡在 `data`。

## 点播内容数据

点播是独立于直播的第六条数据链路，使用统一作品、季集与按集候选节点，不复用也不扩展直播的 `Channel` 与 `ResolvedStream`。公共分层、元数据归并与缓存边界见[点播数据架构]({{< relref "/docs/develop/data/vod" >}})，后台提供者与反查规则见[点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})，播放会话与故障转移见[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})，本节只固定数据结构与存储契约。

**结构**。`VodWork` 是统一作品身份，持有稳定 `workId`、`mediaType` 与季引用；`VodExternalId` 保存经过验证的 `tmdbId`、`doubanId` 等外部映射；`VodMetadata` 保存归并后的作品资料与独立评分；`VodSeason` 按季组织剧集与排序；`VodEpisode` 是统一剧集身份；`VodPlayCandidate` 挂载到具体剧集，承载后台解析出的播放候选与内部提供者引用。剧集身份不绑定站点或来源，播放候选不作为作品或剧集身份的一部分。

**处理**。TMDB 负责发现目录、作品基础身份与图片资料，豆瓣补充中文标题、中文简介与独立评分；`ikanbot`、`ncat22`、`xingfan`、`xifang`、`jisuzhuiju` 五个播放站点只在后台按元数据反查，为具体剧集提供播放候选；`jisuzhuiju` 已放行生产门禁并完成真机验收。VOD HLS 插播广告过滤属于播放内核，规则见[VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}})。点播入口由元数据服务配置与本地缓存状态决定：未配置时隐藏；网络暂不可用但有缓存时优先展示缓存；无缓存且请求失败时显示错误与重试。用户点击剧集后按需解析候选，`VodSessionController` 持有播放会话与候选顺序，界面不保存第二份候选状态。

**存储**。点播存储按内存运行态与私有磁盘缓存分离：`VodMetadataDiskCache` 缓存元数据，`VodMetadataConfigStore` 保存元数据服务配置（`vod_metadata_config_prefs`，含 `douban_transport_mode` 与用户显式配置的 `douban_direct_cookie`，Cookie 不入备份），`VodLocalLibraryStore` 保存本地收藏，`VodWatchHistoryRepository` 在 `vod_local_library_prefs` 的 `vod_watch_history_v2` 键保存观看历史并一次性迁移旧 `vod_watch_history_v1`；模型与续播规则见[移动端 VOD 观看历史与续播]({{< relref "/docs/develop/player/vod-resume-history" >}})。`VodPosterDiskCache`、`VodSearchHistoryStore` 与 `FileVodSourceQualityStore` 保存海报字节、搜索历史与聚合质量统计。`VodSessionController`、`VodSessionCacheResolver`、`VodOneShotManifestHandoff` 与 `VodLineNegativeCache` 只驻留进程内存，进程结束即释放。严禁落盘播放流地址、签名参数、播放会话 Token、会话 Cookie 或原始 HTML（个人豆瓣 Cookie 仅为本机偏好配置，不进入备份、日志或诊断），具体明细见下方[存储边界总表](#storage-boundary-table)。弹幕关联配置、绑定历史与轨道缓存作为点播附属数据独立管理，见[弹幕关联与缓存数据](#弹幕关联与缓存数据)。

## 点播元数据读取机制

`VodMetadataDiskCache` 以持久化 stale-while-revalidate（SWR）读取元数据，fresh / stale / expired 三态、后台合并刷新与 30 天保留期等细节见[点播数据架构]({{< relref "/docs/develop/data/vod" >}})，归属与清理规则见[存储边界总表](#storage-boundary-table)。四个命名池默认容量为目录池 `64` 条、TMDB 详情与分季池 `128` 条、豆瓣原始详情池 `384` 条，旧键兼容池沿用 `maxEntries = 128`；各池使用独立锁，读命中仅在距上次文件修改达到 `24 小时` 时刷新 mtime。

双源元数据（TMDB + 豆瓣）与 L2 渐进式加载的当前实现规格见[双源元数据与 L2 渐进式加载]({{< relref "/docs/develop/data/vod-metadata-dual-source" >}})。该页涵盖协调层、槽位合并、分池阈值 LRU、`vod_douban_links.json` 映射索引合并写、`LVDM` 离线映射、`OFF` / `DIRECT` / `PROXY` 三态传输、客户端直连、豆瓣匹配与独立熔断。

## 弹幕关联与缓存数据

弹幕是点播的附属数据，全部条款规划中未实现，设计基线见[点播弹幕系统设计]({{< relref "/docs/develop/ui/danmaku" >}})。配置、绑定历史与轨道缓存独立落在私有偏好与私有目录，不进入现有元数据缓存目录；归属与清理规则见[存储边界总表](#storage-boundary-table)，严禁落盘播放 URL、签名参数、播放会话 Token、Cookie、AppSecret 与完整原始 API 响应。默认阈值与缓存参数见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。

## 频道目录数据

频道目录是随包 CCTV 静态名录与联网 MGTV 公开目录异步合并成的进程内快照。本节讲清两路快慢不一的数据如何安全合并、互不覆盖。

**结构**。`Channel` 携带频道 ID、名称、分类、台标与节目单标识，`streamUrl` 恒为空字符串——目录阶段只给台名与归属，播放地址在点台时实时解析；`ChannelCategory` 持有非空频道列表。两路的频道 ID 带不同前缀：CCTV 路统一 `cctv:`，MGTV 路统一 `mgtv:`，播放阶段据此分流。

**处理**。界面触发刷新后两路并发，每路返回时各自成槽，再由归并器合成一份总表：

```mermaid
flowchart TD
    Trigger["界面触发刷新<br/>TV / 手机首页 · 播放页兜底"] --> Coord["CompositeCatalogCoordinator.refresh"]

    Coord --> Cctv["CCTV 路<br/>CctvCatalogCoordinator → CctvChannelCatalog<br/>(assets/cctv_channels.json)"]
    Coord --> Mgtv["MGTV 路<br/>MgtvCatalogCoordinator → MgtvCatalogFetcher<br/>(MgtvJsonParser / MgtvProvider)"]

    Cctv --> SlotC["写入 CCTV 槽位<br/>空结果保留旧值"]
    Mgtv --> SlotM["写入 MGTV 槽位<br/>空结果保留旧值"]

    SlotC --> Merge["applySource → ChannelCatalogMerger.merge<br/>CCTV 在前 · 同类合并 · 保序去重"]
    SlotM --> Merge

    Merge --> Store["ChannelCatalogStore.update<br/>更新进程内唯一快照"]
    Store --> Gate{"两路到齐？<br/>原子计数归零"}
    Gate -- "是（只回调一次）" --> UI["界面渲染完整列表"]
```

三个细节保证结果稳定：一是[分槽合并]({{< relref "/docs/appendix/glossary#term-slot-merge" >}})——某路返回空列表时视作本次无新数据，保留该槽上次的旧值，只有两槽历史都为空才输出空表，弱网抖动不会清空频道表；二是两路到齐只回调一次，界面不会先闪半截列表再跳动重排；三是排序去重固定，CCTV 段在前、MGTV 段在后，同 ID 分类合并其频道，频道按 ID 保序去重，跳过空分类。抓取与解析全程失败即返回空列表，再交给槽位机制兜底。

**存储**。唯一快照是 `ChannelCatalogStore`，界面只读 `getAllCategories()`；目录不落盘，每次冷启动重新从随包 assets 组装。

> [!WARNING] 严禁往静态名录填播放链接
> 守卫测试扫描 `data/cctv/` 源码与 assets 名录文件：一旦出现 `http://`、`https://`、`streamUrl`、IP 地址或疑似凭据字段，单测立即失败。架构红线同样禁止在源码里硬编码频道或播放地址。

## 直播流数据

目录只给台名，真正能播的地址在点台那一刻才解析出来。播放器是这条链的唯一编排者，它把解析结果交给 Media3，并用世代号挡住快速切台时的旧结果。

**结构**。`ResolvedStream` 是一次解析的快照，含播放地址、请求头、有效期、清晰度标签与是否需要解密，并提供临近到期与已到期判定；`StreamResolveResult` 用成功态加七类错误枚举表达结果，覆盖不支持的源、鉴权被拒、未找到、限流、解析失败、网络错误与凭据不可用。请求头按主机名白名单裁剪，防止 302 跳转把凭据带到别的域。

**处理**。播放器切台或播放出错时按频道前缀路由、选源、世代校验后交给 Media3；MGTV 本地签名与白盒选源链路见[MGTV 选源与播放链路]({{< relref "/docs/develop/data/mgtv-source" >}})，CCTV 本地鉴权与直连结论见[CCTV 直播鉴权机制与原生直连]({{< relref "/docs/develop/data/cctv-auth" >}})，载荷解密见[CCTV 直播流本地解密方案]({{< relref "/docs/develop/player/stream-decrypt" >}})。本节只固定数据结构与存储契约，不复制上述链路细节。

**存储**。可复用的解析结果缓存在 `StreamRefreshCoordinator` 的会话缓存里，命中未临期的同频道结果直接复用；旋转节点轨迹与匿名设备标识各自保留，有效期快照随结果一起传递。切台、停播与刷新失败都会重置会话缓存。

## 节目单数据

双端共用的电子节目单从 CCTV 公开接口按日拉取，经脱壳、解析、跨日合并后交给界面展示。

**结构**。`CctvEpgProgram` 是单档节目，含标题与起止时刻。节目单有三套分属不同层的状态：抓取层 `CctvEpgFetchResult` 的五态（成功、HTTP 错误、网络错误、超时、响应过大）描述一次请求发生了什么；领域层 `CctvEpgResolution` 的三态（正在播放 `Playing`、跨夜空档 `Gap`、无节目单 `Empty`）回答“此刻落在哪一档”；展示层的 `EpgDataState` 四态（`Loading`、`NoSource`、`OvernightGap`、`Ready`）决定界面此刻渲染什么。领域三态按绝对时刻对位，跨夜空档不会被下一档节目顶替。

三套状态按层分工，抓取结果经对位后决定领域状态，领域状态再决定界面渲染：

```mermaid
flowchart TD
    subgraph S1["1. 抓取层 · CctvEpgFetchResult（回答：这次请求发生了什么）"]
        direction LR
        F1["成功 → 剥壳解析并写入 CctvEpgStore"]
        F2["HTTP 错误 / 网络错误 / 超时 / 响应过大 → 保留未过期旧缓存"]
    end

    subgraph S2["2. 领域层 · CctvEpgResolution（回答：绝对时刻此刻落在哪一档）"]
        direction LR
        D1["Playing · 正在播放"]
        D2["Gap · 跨夜空档（不被下一档顶替）"]
        D3["Empty · 无节目单"]
    end

    subgraph S3["3. 展示层 · EpgDataState（回答：界面此刻怎么渲染）"]
        direction LR
        U1["Loading · 加载中"]
        U2["NoSource · 无 EPG 源"]
        U3["OvernightGap · 跨夜空档"]
        U4["Ready · 展示节目"]
    end

    S1 --> S2 --> S3
```

**处理**。仓储先判缓存与在途，再逐日抓取归一，完整的抓取、脱壳、解析、跨日合并与时间对位四层链路见[央视节目单数据链路]({{< relref "/docs/develop/data/cctv-epg" >}})。解析器丢弃标题缺失、时间非数值或起止倒置的坏条目并按开始时刻排序；凌晨与晚间会额外取相邻日期以覆盖跨夜；`cctv4k` 这类无节目单的频道直接跳过。四类抓取失败一律保留旧缓存，业务上的空只记一次空命中，不覆盖有效数据。

**存储**。`CctvEpgStore` 是带有效期的内存缓存，过期即失效，时钟回拨同样按过期处理；同频道的在途请求合并进一张回调表，避免并发重复拉取。节目单不落盘。

## 应用更新数据

应用更新先按候选源拉取清单，再按加速源优先顺序下载安装包。响应防劫持、包大小与摘要校验贯穿两段。

**结构**。`AppUpdateManifest` 是可信升级凭据，含版本、最低系统版本、包大小、摘要与镜像列表；`AppUpdatePolicy` 输出四态决策：可升级、已是最新、已忽略、系统版本过低，并以 `auto_check_update_enabled` 偏好键（默认 `true`）作为自动检查的开关闸门。`AppUpdateCoordinator` 在实例内维护自动检查的会话去重标记，手动检查绕过开关、去重与冷却；Debug 构建的自动检查直接短路，手动检查仍放行。`ReleaseMirrorPolicy` 生成清单与安装包候选链，`ReleaseResponsePolicy` 判别 HTML 假响应与 APK 魔数。清单只接受 HTTPS 地址，HTTP 仅限本机回环供调试与单测，包大小与摘要格式都在解析阶段校验。

**处理**。检查与下载分两段：

- 触发与闸门：首页视图就绪后由 `AppUpdateFlowController.checkAutoIfNeeded` 非阻塞触发自动检查，与频道目录刷新分离；Debug 构建的自动检查直接短路，仅保留手动检查；自动检查在开关关闭时于发起网络请求前直接短路，同一会话已尝试过或处于冷却窗口内也直接返回，手动检查不受这些条件限制。
- 清单候选：生产默认链依次为自有主源、三个公共代理拼接的 GitHub Release 清单、GitHub 清单直连。Debug 人工覆写只访问覆写地址，不混入公网候选。
- 安装包候选：本地测试地址保持原顺序并去重。公网场景先放自定义非 GitHub 直连源，再放内置代理与清单已有加速源，裸 GitHub 直连统一垫底。重复代理前缀会折叠，不生成双层代理。
- 响应守卫：清单与安装包都拦截 `text/html`、`application/xhtml+xml` 和 HTML 正文前缀。安装包写入临时文件前还要校验 `PK\x03\x04` 本地文件头；大小不符、下载超限或 SHA-256 不符都会切换下一个源。
- 安装校验：`ApkInstaller` 在拉起系统安装器前，用单次读取的已安装与待装 `PackageInfo` 先校验包名与版本，再比对签名证书。包名必须严格等于当前应用包名；待装版本号必须大于 0、不低于当前安装版本，并与更新清单目标版本一致（目标版本由 `cacheDir/updates/update-<versionCode>.apk` 命名约定绑定）。包名或版本缺失、不一致、降级、目标不符及归档读取失败均按 fail-closed 拒绝。
- 缓存清理：`clearCache()` 取消在途下载、递增缓存代次、删除 `cacheDir/updates/` 全部 APK 与 `.tmp`，并将状态流同步复位为 `Idle`；在途任务在重命名与状态发布前校验代次，避免清缓存后迟到写回或残留指向已删 APK 的待安装状态。
- 发版契约：Release 工作流在签名校验通过后，从构建元数据读取版本、从实际 APK 计算大小与摘要，生成 `update.json`，并把清单与 APK 一起上传为 Release 资产。清单同时写回仓库的 `config/update.json`，由 Workers 静态资源部署发布到清单主源地址，保证发版后客户端立即读到新版本；不再依赖人工同步 CDN。

```mermaid
flowchart TD
    Start["首页视图就绪 → AppUpdateFlowController.checkAutoIfNeeded"] --> Check["AppUpdateCoordinator.checkForUpdates"]
    Manual["手机设置页或电视“检查更新” → AppUpdateFlowController.checkManual"] --> Check
    Check --> Guard{"自动检查：Debug 构建 / 开关关闭 / 会话内已尝试 / 冷却期内？<br/>自动或手动：已在途？"}
    Guard -- "是" --> Skip["跳过本次检查"]
    Guard -- "否" --> Manifest["按 ReleaseMirrorPolicy 顺序取清单<br/>拦截 HTML 假响应 · 校验 AppUpdateManifest"]

    Manifest --> Eval["AppUpdatePolicy.evaluate<br/>按固定顺序四态判定"]
    Eval --> EndState["已是最新 / 系统版本过低 / 已忽略"]
    Eval --> Upgradable["可升级"]

    Upgradable -- "用户确认" --> Dl["startDownload<br/>按加速源优先顺序生成候选链"]
    Dl --> Reuse{"已有校验通过的旧包？"}
    Reuse -- "是" --> Ready["待安装"]
    Reuse -- "否" --> Mirror["逐源调用 downloadApk<br/>拦截 HTML 与非 ZIP 魔数 · 禁降级 · 边下边算 SHA-256"]

    Mirror -- "校验通过并改名" --> Ready
    Mirror -- "失败" --> HasNext{"还有备用镜像？"}
    HasNext -- "是" --> Mirror
    HasNext -- "否" --> Fail["全部镜像失败报错"]
```

四态按固定顺序判定：版本不高于当前即最新，系统版本低于下限即不兼容，非手动检查且命中冷却与忽略条件即忽略，其余才可升级。下载先复用已校验的旧包，否则逐个候选源尝试，成功即改名待安装，全部失败才报错。下载限制重定向跳数，禁止 HTTPS 降级到 HTTP，并校验 ZIP 魔数、包大小与摘要。用户取消时立即停止，不继续切换候选源。

**存储**。APK 与临时文件落在应用私有更新目录，校验通过才改名保留；上次检查时间、忽略版本与自动检查开关经偏好接口持久化。残留临时文件和旧版本包会定期清理，用户清缓存会取消下载并清空目录。

## 日志与设备标识

日志不是业务数据，但贯穿所有链路。九个日志标签按子系统分组，输出接口对消息做延迟求值，避免关闭日志时仍拼接字符串；脱敏器剥掉地址中的查询串与片段，请求头只输出键名不输出值。MGTV 签名需要一个匿名设备标识，它首次生成后持久化，重启保持不变，不含任何用户身份信息。

## 存储边界总表

判断一份数据该放哪里，看它要不要跨进程存活、是不是随包只读；这张表汇总全项目存储边界。运行阈值（缓存有效期、冷却窗口、重试上限、请求超时与体积上限）与工具链版本集中在[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，本页只讲机制与符号名。

| 数据类别 | 进程内存态 | 磁盘态 | 归属类 | 进程重启后 | 生命周期与清理 |
|---|---|---|---|---|---|
| 频道目录 | `ChannelCatalogStore` 全局快照、双源最新槽位 | 随包 assets 静态名录，只读 | `LiveTvApplication` / `CompositeCatalogCoordinator` | 不保留 | 每次冷启动重新组装，不落盘 |
| 直播流 | 会话缓存、有效期快照、节点轨迹 | 匿名设备标识 | `StreamRefreshCoordinator` / `MgtvDeviceId` | 内存不保留，设备标识长期保留 | 切台、停播、刷新失败重置会话缓存 |
| 节目单 | TTL 缓存、在途回调表 | 无 | `CctvEpgStore` | 不保留 | 有效期到期或时钟回拨失效 |
| 应用更新 | 检查状态机、在途标志、会话内自动检查去重标记 | 私有目录 APK 与临时文件、偏好时间戳与自动检查开关 | `AppUpdateCoordinator` / `AppUpdatePolicy` / `AppUpdateFlowController` | 保留 | 安装或清理时结束，清缓存会取消下载并复位 `Idle` |
| 网页资源与尾帧 | 央视网页核心脚本 16 MB LRU 缓存、跨引擎单次尾帧 Bitmap | 无 | `CctvWebStaticResourceCache` / `PlayerTransitionHelper` | 不保留 | 进程销毁即清空 |
| Hero 尾帧缓存 | `HeroFrameCache.memory` 与 `ambientMemory` 各自 `LruCache`（每档 `2` 条） | `cacheDir/hero_frames/frame_<sha256(channelId)>.jpg` 与同名 `.meta`；写入先落 `.tmp`，成功后原子改名 | `HeroFrameCache` / `HeroFrameCachePolicy` | 内存不保留，磁盘保留 | `clear(channelId)` 同步清内存与磁盘条目；超出 `30` 条或 `2 MB` 时按最近写入裁剪，并清理残留 `.tmp` 与无图 `.meta`；随清应用缓存或卸载回收 |
| 加载提示文案 | 无 | 切台过渡提示短文案配置缓存 | `LoadingCopyRepository` | 保留 | 随远程更新覆盖 |
| 日志与标识 | 无状态输出 | 匿名设备标识、收藏频道 ID、超分档位、UI 开关 | `LogSink` / `PlayerUiPreferences` / `MgtvDeviceId` | 长期保留 | 随应用卸载清除，不含用户身份 |
| 点播内容 | 会话控制、候选准备、会话缓存（`VodSessionCacheResolver`）、一次性预读清单（`VodOneShotManifestHandoff`）、短期负缓存（`VodLineNegativeCache`）与海报内存缓存 | 私有持久化目录 `filesDir/vod_metadata/`（`VodMetadataDiskCache`，SWR）、私有缓存 `cacheDir/vod_posters/`（`VodPosterDiskCache`）、独立偏好 `vod_metadata_config_prefs`（`VodMetadataConfigStore`）与 `vod_local_library_prefs`（`VodLocalLibraryStore` 收藏、`VodWatchHistoryRepository` 的 `vod_watch_history_v2` 观看历史并兼容迁移 `vod_watch_history_v1`）、搜索历史（`VodSearchHistoryStore`）与私有文件 `filesDir/vod_source_quality_v1.txt`（`FileVodSourceQualityStore`）；严禁落盘播放流地址、签名参数、播放会话 Token、Cookie 与原始 HTML；[VOD 磁盘媒体缓存]({{< relref "/docs/develop/player/vod-media-cache" >}})占用独立 `cacheDir/vod_media_cache/`，仅允许落盘经 `CacheDataSource` 成功提交的传输层媒体字节区间，严禁落盘签名 URL、播放会话、AES-128 Key、`exo_redir` 重定向元数据及直播流 | `VodMetadataDiskCache` / `VodMetadataConfigStore` / `VodLocalLibraryStore` / `VodWatchHistoryRepository` / `VodPosterDiskCache` / `VodSearchHistoryStore` / `FileVodSourceQualityStore` / `VodSessionController` / `VodSessionCacheResolver` / `VodCandidatePreparationCoordinator` / `VodOneShotManifestHandoff` / `VodLineNegativeCache` / `VodMediaCache` | 元数据缓存、配置、本地收藏与观看历史、海报字节、搜索历史与质量统计保留；会话缓存、一次性清单与负缓存不保留；媒体字节区间经提交且未被 LRU 淘汰或系统回收时可跨次复用 | 内存态按单调时钟 TTL、单次消费或容量上限淘汰；元数据缓存按 fresh / stale / expired 三态 SWR 刷新、30 天保留期与有界 LRU 容量淘汰，本地收藏与观看历史按用户清理，观看历史按 100 部／每作品 200 集上限淘汰并支持 v1 一次性迁移，海报按写入时间 FIFO 与 TTL 淘汰，质量统计按 schema 清理；媒体缓存按 5 MiB `CacheSpan` LRU 淘汰并逐 key `removeResource(key)` 清理，跳过活跃播放 key |
| 豆瓣映射与熔断 | `DoubanLinkIndex` 内存 LRU 条目、`DoubanCircuitBreaker` 状态机与单探针标志 | 独立私有文件 `filesDir/vod_douban_links.json`（2000 条 LRU，临时文件原子替换）、独立偏好 `vod_douban_breaker_prefs`（状态、冷却到期与退避级别） | `DoubanLinkIndex` / `DoubanCircuitBreaker` / `SharedPrefsDoubanBreakerStore` | 映射索引与持久化冷却保留；`OPEN_TRANSIENT` 与 `HALF_OPEN` 不持久化 | 映射索引被 LRU 淘汰或自身 `clear()` 清理，元数据缓存清理与系统清缓存不删除 `MANUAL` 映射；配置变更重置熔断并清理持久化冷却；`OPEN_RATE_LIMITED` / `OPEN_BLOCKED` 跨进程保留 |
| 豆瓣离线映射 | `DoubanOfflineIdMap` 文件头元数据缓存（按 `lastModified + length` 校验） | 私有文件 `filesDir/vod_metadata/douban_tmdb_map.bin`（`LVDM` v1，16 字节 Big-Endian 头 + 每条 8 字节定长记录，按 key 严格升序，只读二分索引；零 SQLite、零 `MappedByteBuffer`） | `DoubanOfflineIdMap` / `DoubanOfflineMapUpdater` | 保留；仅设置页手动更新/清除，启动与后台不自动下载；更新失败保留旧文件 | 更新先校验临时 `.bin`（文件头、全量 key 递增与 `value > 0`）再原子 `renameTo` 替换；设置页“清除映射”或 `clear()` 删除；随 `VodMetadataDiskCache.clear()` 对 `filesDir/vod_metadata/` 的目录清理一并删除 |
| 弹幕关联与缓存（规划中） | `InFlightRequests` 在途请求去重表；正在播放、下载与写入轨道的保护标记；渲染离屏 `Bitmap` 缓存 | 独立偏好 `danmaku_prefs` 保存全局开关、`contentId` 级 `enabledOverride`、按播放源 / 视频版本保存的 `timeOffsetMs`、绑定版本状态 / 确认来源 / 匹配过程状态、远端检查结果与本地缓存状态、完整历史绑定版本与最小证据快照；私有目录 `filesDir/danmaku/` 按 `dandanplay:{episodeId}:v{parserVersion}` 归属弹幕轨道缓存 | `DanmakuSettingsStore` / `DanmakuAssociationStore` / `DanmakuTrackCache` / `InFlightRequests` | 设置、完整绑定版本历史与最小证据快照、轨道缓存保留；在途去重、保护标记与渲染内存态不保留 | 历史绑定版本完整保留，`USER` 确认来源不被失败与过期清除，远端身份失效只标记 `INVALID`；缓存按获取时间 TTL、解析格式版本 `parserVersion`、LRU、容量上限与原子替换清理，正在播放、下载与写入中的轨道不可清理，临时文件写入完成前不可读，解除绑定后下载完成仍允许安全写入 |
{#storage-boundary-table .wide}

## 应用级缓存管理归类与清理边界 {#cache-management-boundary}

手机端一级「缓存管理」总览由 `AppCacheManager` 统一聚合与清理，仅覆盖 3 个真实分类、5 个自有目录：

| 分类 | 自有目录 | 归属与清理契约 |
|---|---|---|
| 点播媒体缓存 | `cacheDir/vod_media_cache/` | `VodMediaCache.clearUnusedResources()` / `clearUnusedResourcesBySource(siteKey)` 逐 key 清理并跳过活跃播放 key，严禁 `deleteRecursively`；详情见[VOD 磁盘媒体缓存]({{< relref "/docs/develop/player/vod-media-cache" >}}) |
| 海报与首帧 | `cacheDir/vod_posters/`、`cacheDir/hero_frames/` | `VodPosterCaches.clearAll()` 清磁盘并同步清空内存 LRU；`HeroFrameCache.clearAll()` 清磁盘时避开 `.tmp` 原子写入文件并同步清空 `memory` 与 `ambientMemory` 内存 LRU |
| 目录与元数据 | `cacheDir/vod_snapshots/`、`filesDir/vod_metadata/` | 由 `AppCacheManager.clearCatalogAndMetadata()` 按目录边界清理；`VodMetadataDiskCache.clear()` 删除 `filesDir/vod_metadata/` 下全部池与旧文件，但不删除 `filesDir/vod_douban_links.json`、`vod_douban_breaker_prefs` 或 `vod_metadata_config_prefs`，`MANUAL` 映射不会被清缓存破坏 |

硬排除清单（严禁纳入统计或一键清理）：

- `cacheDir/updates/`：待安装更新 APK 与 `.tmp`，由 `AppUpdateCoordinator` 独立管理生命周期，清缓存会取消下载，不由缓存管理扫描或删除。
- `filesDir/loading_copy_cache.json`、`filesDir/vod_source_quality_v1.txt`、`filesDir/perf_session_log.txt`：分别为加载文案缓存、点播源质量统计与性能会话日志，不进入缓存管理统计口径。
- 全部 `shared_prefs/*`：用户设置、收藏、历史与 TMDB 配置，属于偏好与用户资产，不在缓存清理范围内。
- 系统 WebView `app_webview/` 磁盘目录：不扫描、不直删，避免破坏 WebView 运行时状态。

双页界面与视觉口径见[视觉基线、焦点体系与浮层共用边界]({{< relref "/docs/develop/ui/design-system" >}})。

## 纯设置配置导入导出边界 {#settings-backup-boundary}

手机设置页通过 `SettingsBackupCodec` 与 `MobileSettingsBackupController`（系统 SAF `CreateDocument` / `OpenDocument`，零存储权限）提供纯设置配置 JSON 导入导出：

- **JSON 信封与白名单**：顶层包含 `schemaVersion`（当前 `1`）、`exportedAtMs`、`appVersionName`、`playerUi`（8 项：`video_enhance_mode`、`vod_video_enhance_mode`、`ad_auto_mute_enabled`、`loading_character_style`、`vod_media_cache_max_bytes`、`video_info_visible`、`cctv_web_controls_visible`、`auto_check_update_enabled`）与 `vodMetadata`（7 项：`tmdb_read_access_token`、`tmdb_custom_api_base_url`、`tmdb_custom_image_base_url`、`douban_proxy_base_url`、`douban_proxy_enabled`、`douban_proxy_token`、`douban_transport_mode`），白名单共 15 项。`douban_proxy_token` 与 `tmdb_read_access_token` 采用同一敏感字段策略：只进入用户显式确认的本地备份文件，不写入日志、摘要或诊断面板。导入旧版无 `douban_transport_mode` 的备份时按代理开关与合法基址兼容恢复 `PROXY` / `OFF`。
- **严格黑名单**：用户资产（`favorite_channel_ids`、`VodLocalLibraryStore`、`VodSearchHistoryStore`）、运行态（`last_played_channel_id`、`cctv_channel_freq`、`cctv_channel_transitions`、`last_update_check_ms`、`ignored_update_version_code`）、调试态（`debug_loading_copy_override_url`、`debug_update_manifest_override_url`）、设备标识（`MgtvDeviceId`）与个人豆瓣 Cookie（`douban_direct_cookie`）绝不导出；`douban_direct_cookie` 同时绝不从备份导入，也不出现在备份预览中，导入 JSON 中出现按未知键跳过并计数。
- **体积上限与两阶段校验**：导入流式读取上限 `256 KiB`（262,144 字节）；非法 JSON 或不支持的 `schemaVersion` 整体拒绝且零写入；单字段类型/枚举/URL 安全校验失败仅跳过该字段并计数；省略键保持原值不变，`vodMetadata` 显式 `null`/空串清空对应项；先生成预览摘要经 `MobileAppDialogs.showConfirm` 确认后才写入，严禁将 JSON 原文、TMDB Token、豆瓣代理 Token 或豆瓣个人 Cookie 打印到日志或诊断面板。

**与系统自动备份的边界**：`AndroidManifest` 关闭 `allowBackup` 与 `fullBackupContent`，并通过 `data_extraction_rules` 在云备份与 Android 12+ 设备间迁移中排除全部 `root`、`file`、`database`、`sharedpref`、`external` 域；`vod_metadata_config_prefs`、`vod_douban_breaker_prefs`、`livetv_mgtv` 与 `app_webview/` 不随系统备份或换机带出。系统自动备份与本节的 `SettingsBackupCodec` 用户显式 SAF 导入导出是两条独立链路，后者只按白名单导出用户确认的设置项。

## 改完跑哪些单测

按改动所属的数据类别跑对应的定向单测，代表性测试类如下（完整分组、守卫覆盖面与真机回归项见[测试体系与真机回归]({{< relref "/docs/develop/testing" >}})）：

| 数据类别 | 代表性定向单测 |
|---|---|
| 频道目录 | `CompositeCatalogCoordinatorTest`、`ChannelCatalogMergerTest`、`ChannelCatalogStoreTest`、`CctvCatalogSourceGuardTest` |
| 直播流 | `StreamRefreshCoordinatorTest`、`HeaderHostPolicyTest`、`MgtvSourceSelectorTest`、`CctvDnStreamResolverTest` |
| 节目单 | `CctvEpgRepositoryTest`、`CctvEpgScheduleTest`、`CctvEpgStoreTest`、`CctvEpgParserTest` |
| 应用更新 | `AppUpdateCoordinatorTest`、`AppUpdatePolicyAndParserTest`、`ReleaseMirrorPolicyTest`、`ReleaseResponsePolicyTest` |
| Hero 尾帧缓存 | `HeroFrameCachePolicyTest`、`HeroFrameVisualPolicyTest`、`HeroAmbientBlurPolicyTest`、`HomeAmbientBackdropTest` |
| 日志与标识 | `LogSanitizerTest` |
| 点播内容 | `VodPhase1FoundationTest`、`VodMetadataAndLibraryStoreTest`、`VodStabilitySessionTest`、`VodCandidatePreparationCoordinatorTest`、`VodStabilityConcurrencyTest` |

把要验证的类别对应类名填入 `--tests` 后运行：

```bash
./gradlew testDebugUnitTest \
  --tests "*CompositeCatalogCoordinatorTest" \
  --tests "*CctvEpgRepositoryTest" \
  --tests "*AppUpdateCoordinatorTest" \
  --tests "*ReleaseMirrorPolicyTest" \
  --tests "*ReleaseResponsePolicyTest" \
  --tests "*LogSanitizerTest" \
  --tests "*VodPhase1FoundationTest" \
  --tests "*VodMetadataAndLibraryStoreTest" \
  --tests "*VodStabilitySessionTest" \
  --console=plain --no-daemon
```

本页产出的是带 `cctv:` 或 `mgtv:` 前缀的频道与可播流，以及独立于直播的点播内容；直播播放阶段的内核装配与重试接着读[Media3 通用原生播放内核]({{< relref "/docs/develop/player/media3-pipeline" >}})，MGTV 回源清头读[MGTV 播放接入与 CDN 回源安全]({{< relref "/docs/develop/player/mgtv-playback" >}})，超分与广告静音读[Anime4K 实时超分]({{< relref "/docs/develop/player/video-enhancement" >}})与[端侧 KWS 广告自动静音]({{< relref "/docs/develop/player/ad-audio-mute" >}})，网页兜底读[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})，点播播放会话与故障转移见[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})。
