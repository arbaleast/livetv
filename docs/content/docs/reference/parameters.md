---
title: 版本基线与运行参数
linkTitle: 版本与参数参考
description: 构建工具链与依赖版本基线、播放重试/预热/防抖/缓存与 CCTV 节目单抓取核心常量表
weight: 20
aliases: ["/docs/develop/parameters"]
---

本页集中记录当前 `main` 分支的构建版本基线与运行期关键阈值常量。调整源码中的对应常量时，请同步更新本表；内存与磁盘落点、是否跨进程存活的[存储边界总表]({{< relref "/docs/develop/data#storage-boundary-table" >}})是另一篇的唯一权威。

## 构建工具链与核心依赖版本

| 组件 / 依赖库 | 锁定版本 | 声明位置与用途说明 |
|---|---|---|
| **JDK 编译目标** | `17` | `app/build.gradle.kts`（`VERSION_17` / `jvmTarget = "17"`） |
| **Gradle Wrapper** | `8.7` | `gradle/wrapper/gradle-wrapper.properties` |
| **Android Gradle Plugin** | `8.5.2` | 根目录 `build.gradle.kts` |
| **Kotlin** | `1.9.24` | 根目录 `build.gradle.kts` |
| **Android SDK（compile / target / min）** | `34` / `34` / `28` | 最低支持 Android 9，目标 API Android 14 |
| **Android NDK（原生 so 重编）** | `r27c` | 仅在重编 `libcctvdecrypt.so` 满足 16 KB 页对齐时需要，常规 Gradle 构建不依赖本机 NDK；用法见脚本 `scripts/rebuild-cctvdecrypt-16k.sh` |
| **打包 ABI 分包** | `arm64-v8a` | `isUniversalApk = false`，仅输出 64 位 ARM 安装包 |
| **AndroidX Media3** | `1.4.1` | `exoplayer` / `database` / `datasource` / `ui` / `exoplayer-hls` / `effect`（`database` / `datasource` 供 VOD 磁盘缓存使用，`effect` 提供 OpenGL 超分帧处理） |
| **AndroidX Leanback** | `1.0.0` | Android TV 遥控器横向浏览组件库 |
| **sherpa-onnx（本地 AAR）** | `2.0.3` | `app/libs/sherpa-onnx-2.0.3.aar`，端侧离线中文关键词唤醒推理 |
| **JUnit / org.json（仅测试期）** | `4.13.2` / `20231013` | `testImplementation`，仅供本地纯 JVM 单测执行，不打入 APK |
{#toolchain-version-table .wide}

## 运行期核心策略与时间阈值

### 原生播放、重定向与广告静音

> 本表参数对应[Media3 通用原生播放内核]({{< relref "/docs/develop/player/media3-pipeline" >}})、[MGTV 播放接入与 CDN 回源安全]({{< relref "/docs/develop/player/mgtv-playback" >}})与[端侧 KWS 广告自动静音]({{< relref "/docs/develop/player/ad-audio-mute" >}})的编码落地；[Anime4K 实时超分]({{< relref "/docs/develop/player/video-enhancement" >}})的着色器与模型内部实现常量归该专题页。

| 参数 / 规则 | 当前设定值 | 归属类 / 配置文件 | 作用说明 |
|---|---|---|---|
| **单源退避重试延迟** | `1500 ms` → `3000 ms`（最多 2 次） | `player/RetryPolicy` | 常规网络波动或 `500/503` 时退避重连，耗尽后切备用源 |
| **客户端错误快速失败** | `401` / `403` / `429` 跳过退避 | `player/RetryPolicy` + `StreamRefreshCoordinator` | `403` 触发单次重解析续期，第二次 `403` 或首次 `429` 立即快速失败；进入 `Player.STATE_READY` 实际开播后经 `markPlaying()` → `onPlaybackRecovered()` 复位预算 |
| **VOD 客户端错误快速失败集合** | 派生自 `RetryPolicy.FAST_FAIL_HTTP_STATUSES` 并额外加入 `404` 与 `410` | `player/PlayerManager` 的 `VOD_FAST_FAIL_HTTP_STATUSES` | 仅注入 VOD 会话的 `media/NoRetryOnClientErrorPolicy`，不改写直播默认集合；`404` 与 `410` 不在 Media3 底层退避，首次命中即上抛，交由 `domain/vod/VodSessionController` 记入失败线路后触发单次 `forceRefresh` 重解析或切到下一条线路；直播分支的 `404` 仍走 Media3 退避重试，保持不变 |
| **VOD 单集会话重解析预算** | `DEFAULT_RESOLVE_BUDGET = 1`（次） | `domain/vod/VodSessionController` | 与直播动态会话的 `403` 单次刷新语义一致：单集会话内 `401` / `403` / `410` 各触发一次重解析，起播恢复后复位预算 |
| **流地址临期主动刷新窗口** | `< 60 秒` | `domain/stream/StreamRefreshCoordinator` | 距过期不足 60 秒时在播放准备阶段由 `prepareForPlayback()` 主动重拿签名流地址，无后台轮询 |
| **MGTV 动态地址 TTL 兜底与上限** | 缺失或 `<= 0` 时 `60 秒`；上限 `7 天` | `data/mgtv/MgtvStreamResolver` | `urlExpireDuration` 换算 `expiresAtMs` 时的兜底与封顶 |
| **MGTV 播放源接口超时与响应上限** | 连接 `5 秒`、读取 `8 秒`；响应体 `2 MB` | `data/mgtv/MgtvHttpClient` | 单次播放源接口请求的快速失败边界 |
| **MGTV 403 换节点请求上限** | 单次 `resolve` 至多 `2` 次 HTTP 请求 | `data/mgtv/MgtvStreamResolver` | 首次带回上次 `npuk`；命中同一失败 Host 且新 `npuk` 变化时再追跳 1 次 |
| **HTTP 跳转最大跳数** | `MAX_REDIRECTS = 5` | `media/ScopedHeaderDataSourceFactory` | 每一跳清空旧请求头并按 `HeaderHostPolicy` 白名单重算 |
| **明文 HTTP 放行白名单** | 仅 `*.qing.mgtv.com` | `res/xml/network_security_config.xml` | 兼容芒果 CDN 边缘 `302` 明文回源；Debug 构建额外放行本地回环 |
| **广告静音自动恢复静默时长** | `8000 ms`（8 秒） | `player/AdMuteStateMachine` | 自动静音后连续 8 秒未再检出广告词即恢复原音量 |
| **手动调音覆盖冷却期** | `30000 ms`（30 秒） | `player/AdMuteStateMachine` | 用户手动按音量键后立即恢复声音，且 30 秒内或切台前不再自动静音 |
{#native-playback-threshold-table .wide}

### 应用更新清单与下载

| 参数 / 规则 | 当前设定值 | 归属类 / 工作流 | 作用说明 |
|---|---|---|---|
| **清单主源** | `https://release.arbaleast.top/update.json` | `ReleaseMirrorPolicy` | 生产默认主源；Debug 人工覆写只访问覆写地址 |
| **清单候选链** | 主源、三个公共代理拼接的 GitHub 清单、GitHub 清单直连 | `ReleaseMirrorPolicy` | 共五级去重候选；任一源失败或返回 HTML 假响应就切下一个 |
| **APK 候选顺序** | 自定义非 GitHub 直连源、内置代理与清单加速源、裸 GitHub 直连 | `ReleaseMirrorPolicy` | 裸 GitHub 直连垫底；本地测试地址保持原序且不混入公网源 |
| **清单连接 / 读取超时** | `3000 ms` / `3000 ms` | `AppUpdateHttpClient` | 清单请求与响应读取上限 |
| **APK 连接 / 读取超时** | `5000 ms` / `15000 ms` | `AppUpdateHttpClient` | 安装包流式下载上限 |
| **清单体积上限** | `64 KB` | `AppUpdateHttpClient` | 超过上限或不完整即失败 |
| **APK 体积上限** | `256 MB` | `AppUpdateManifestParser` / `AppUpdateHttpClient` | 清单声明值与实际读取字节都受此上限约束 |
| **重定向上限** | `3` 跳 | `AppUpdateHttpClient` | 仅处理 `301`、`302`、`307`、`308`，禁止 HTTPS 降级到 HTTP |
| **自动检查冷却** | `24 小时` | `AppUpdatePolicy` | 非手动检查按上次成功检查时间节流 |
| **自动检查更新开关** | 默认开启（`auto_check_update_enabled` 为 `true`） | `PlayerUiPreferences` / `AppUpdatePolicy` | 关闭后自动检查在发起网络请求前短路，手动检查不受影响 |
| **Debug 自动检查** | 跳过（保留手动检查） | `AppUpdatePolicy` | Debug 构建的自动检查在发起网络请求前短路，手动检查不受影响 |
| **响应守卫** | HTML Content-Type、HTML 正文前缀、`PK\x03\x04` ZIP 魔数 | `ReleaseResponsePolicy` | 拦截假 200 与非 APK 响应，失败即切源 |
| **发版清单产物** | `update.json` | `.github/workflows/release.yml` | 签名校验后按构建元数据与实际 APK 生成，随 APK 上传 Release |
{#app-update-threshold-table .wide}

### 应用更新界面与状态契约

> 本表为[视觉基线、焦点体系与浮层共用边界]({{< relref "/docs/develop/ui/design-system" >}})第 3.4 节应用更新契约的当前数值；清单、下载与重试阈值沿用上表。

| 参数 / 规则 | 当前设定值 | 归属类 / 资源 | 作用说明 |
|---|---|---|---|
| **手机更新面板默认高度** | 内容自适应；常规视口可用 `74%` 上限；默认日志视口下限 `80 dp` | `ui/shared/update/AppUpdateUiPolicy`、`ui/mobile/MobileUpdateDialog` | 默认高度取固定区（顶栏、吸底操作区、两条分隔线、根容器上下安全区）加日志视口，按内容贴合；固定区加 `80 dp` 已高于 74% 时以最小内容高度为准，极小视口优先保留固定区并钳制在可用高度内 |
| **手机更新面板最小高度** | 无固定整体 dp 常量；固定区 + `80 dp` 日志视口，并受可用视口钳制 | `ui/shared/update/AppUpdateUiPolicy` | 最小高度由实际顶栏、吸底区与安全区派生，不写死固定整体数值 |
| **手机更新面板展开高度** | 可用视口 `91%`，且不低于默认高度 | `ui/shared/update/AppUpdateUiPolicy` | 顶栏“展开阅读”切换后的近全屏阅读高度，上限为可用视口 |
| **手机更新面板展开动画** | `220 ms` | `ui/mobile/MobileUpdateDialog` | `ValueAnimator` 在默认自适应高度与展开高度之间过渡；系统关闭动画时直接落位 |
| **手机日志溢出留白与暗角** | 溢出时日志容器底部追加 `44 dp`；暗角仅 `canScrollVertically(1)` 为 true 时显示 | `ui/mobile/MobileUpdateDialog`、`res/values/dimens.xml` | 未溢出时留白为 `0 dp` 且展开按钮隐藏；滚到底部时暗角隐藏 |
| **电视更新卡片与双栏** | 卡片 `16:9`；左栏 `37%`、右栏 `63%` | `ui/tv/TvUpdateDialog`、`res/layout/dialog_tv_update.xml` | 卡片宽高按显示区域扣除 `tv_overscan_horizontal` / `tv_overscan_vertical` 后的可用尺寸取最大 16:9，两栏合计 100% |
| **电视更新日志翻页步长** | `ScrollView` 高度的 `80%`（`4 / 5`） | `ui/tv/TvUpdateDialog` | 右栏焦点态 DPAD_UP / DPAD_DOWN 调 `smoothScrollBy`，DPAD_LEFT 返回 `preferredEntry()` 选出的左栏按钮 |
| **下载速率采样与平滑** | 滑动窗口 `2 s`；下载进度回调在百分比变化之外每 `500 ms` 至少上报一次；`speedBytesPerSec` 每 `500 ms` 最多更新一次；最小样本跨度 `500 ms` | `data/update/AppUpdateCoordinator`、`AppUpdateHttpClient`、`AppUpdateSpeedEstimator` | 窗口内新增字节除以对应时间跨度；窗口内无新增字节按 `0` 计；样本跨度不足时沿用上一次有效值 |
| **取消下载立即中断** | `cancelDownload()` 触发活动 `HttpURLConnection.disconnect()` | `data/update/AppUpdateCoordinator`、`AppUpdateHttpClient` | 通过 `cancelActiveDownload()` 断开当前 APK 连接，不等待 APK 读取超时 |
| **清缓存复位** | `clearCache()` 取消下载并递增缓存代次，删除 `cacheDir/updates/` 全部 APK 与 `.tmp`，`StateFlow` 同步复位为 `Idle` | `data/update/AppUpdateCoordinator` | 在途任务只有代次未变才允许重命名与发布状态，拒绝清缓存后的迟到写回 |
| **安装前元数据与签名校验** | minSdk 28+；单次读取已安装与待装 `PackageInfo`；`packageName` 严格等于当前应用包名；`versionCode` 大于 0、不低于当前安装版本且等于更新清单目标版本（由 `update-<versionCode>.apk` 命名绑定）；`GET_SIGNING_CERTIFICATES` 校验签名，单签名支持密钥轮换历史，多签名要求签名集合完全一致 | `util/ApkInstaller`、`util/ApkInstallMetadataPolicy`、`util/ApkSignaturePolicy` | 元数据缺失、不一致、降级、目标不符或归档读取失败均 fail-closed 拒绝；元数据失败返回 `FAILED`，签名不兼容返回 `SIGNATURE_MISMATCH`，均不拉起系统安装器 |
| **就绪缓存预检** | `Available` 态携带 `cachedApkFile`；命中条件沿用 `isApkValid` 与 `findPendingApk` | `data/update/AppUpdateCoordinator` | 命中直接呈现“已下载就绪 / 立即安装”，无需下载 |
| **下载失败分类** | `FailureKind`：`NETWORK_OR_MIRROR`、`PACKAGE_INTEGRITY`、`STORAGE`、`UNKNOWN` | `data/update/AppUpdateCoordinator` | 网络或镜像不可达、包体完整性校验失败、存储空间不足、其他 |
| **后台重连状态源** | 进程级可观察状态流 `StateFlow<State>`，进程内单实例；`AppUpdateFlowController.reconnectIfActive()` 读取当前状态重开弹窗 | `data/update/AppUpdateCoordinator`、`ui/shared/update/AppUpdateFlowController` | 宿主重建或再次进入时订阅当前状态；`onHostDestroyed()` 只解除订阅，不取消下载 |
| **手机端导出与分享** | `FileProvider` + `ACTION_SEND` 分享、`ACTION_CREATE_DOCUMENT` 保存；`exportFileName()` 生成 `livetv-<versionName>-release.apk`（非法字符替换为 `_`，去除首尾 `.`，空值回落 `unknown`） | `util/ApkInstaller`、`ui/shared/update/AppUpdateUiPolicy`、`ui/mobile/MobileUpdateDialog`、`res/xml/file_provider_paths.xml` | 不改变 `cacheDir/updates/`，不新增存储权限，`AppCacheManager` 继续硬排除 `updates/` |
| **更新日志分组解析** | 整行 `【...】` 为分组标题，推荐 `【新增】`、`【优化】`、`【修复】`；条目行首 `-`、`•`、`*` 防御性剥离；同名分组按首次出现顺序合并，空分组丢弃；无分组时降级为单一圆点列表 | 纯 Kotlin `AppUpdateChangelogParser` | 零依赖，不引入 Markdown 或 HTML 解析库；解析结果为空时沿用 `update_dialog_changelog_empty` 提示 |
| **非目标边界** | 不引入 WorkManager、前台 Service、通知权限或 Markdown/HTML 解析库；不做 HTTP Range 断点续传；不修改 `update.json` schema 与 `release.yml` 签名字段 | 应用更新模块 | 控制改动范围 |
{#app-update-ui-param-table .wide}

### 央视网页容器（`webplayer/`）与双端交互浮层

| 参数常量 | 当前设定值 | 归属类 | 作用说明 |
|---|---|---|---|
| `PREVIOUS_SLOT_TTL_MS` | `2000 ms`（2 秒） | `webplayer/CctvWebEngine` | 切走后的上一台 WebView 静音隐藏保活时长，2 秒内回切零加载 |
| `WARM_POOL_PREPARE_DELAY_MS` | `1800 ms`（1.8 秒） | `webplayer/CctvWebEngine` | 当前台稳定播放满 1.8 秒后，后台启动 1-Slot 相邻台预热 |
| `WARM_POOL_POLL_MS` | `300 ms` | `webplayer/CctvWebEngine` | 后台预热槽就绪状态轮询间隔 |
| `WARM_PROMOTE_WATCHDOG_MS` | `1500 ms`（1.5 秒） | `webplayer/CctvWebEngine` | 预热槽晋升为前台主视图后的起播看门狗超时 |
| **静态资源内存缓存容量** | 总计 `16 MB` / 单条 `4 MB` / TTL `15 分钟` | `webplayer/CctvWebStaticResourceCache` | 进程内 `LinkedHashMap` LRU 缓存官方核心 `.js` / `.wasm` / `.css` |
| `DEBOUNCE_MS`（电视连按切台） | `300 ms`（0.3 秒） | `util/TvZapDebouncePolicy` | 电视遥控器连按上下键停手满 0.3 秒才真正发起拉流 |
| `CHROME_AUTO_HIDE_MS` | `3500 ms`（3.5 秒） | `ui/mobile/MobilePlayerChromePolicy` | 手机播放页触控控制浮层自动收起延迟（错误态不自动收起） |
| `LOCK_BUTTON_AUTO_HIDE_MS` | `2000 ms`（2 秒） | `ui/mobile/MobilePlayerChromePolicy` | 手机锁屏态下防误触解锁图标自动隐藏延迟 |
| `LOCK_SHAKE_AMPLITUDE_DP` / `LOCK_SHAKE_DURATION_MS` | `±3 dp` / `180 ms` | `ui/mobile/MobilePlayerChromePolicy` | 锁屏态误触唤出 `chrome_lock` 时的水平晃动振幅与时长（遵守系统动画开关） |
| `HUD_AUTO_HIDE_DELAY_MS` | `800 ms`（0.8 秒） | `ui/mobile/MobilePlayerChromePolicy` | 亮度与音量滑动调节百分比指示器自动消失延迟 |
| `PRESSED_SCALE` / `PRESSED_ALPHA` | `0.90f` / `0.70f` | `ui/shared/SpringMotionHelper` | 手机端播控按钮统一按压缩放比例与按下透明度 |
| `MIN_BRIGHTNESS` / `MAX_BRIGHTNESS` | `0.01f` / `1.0f` | `util/PlayerTouchGestureMath` | 三端统一窗口亮度上下限，线性映射至 HUD `0%..100%` |
| **四边防误触死区** | 左 / 右 `maxOf(24 dp, safeLeft / safeRight)`、顶 `maxOf(28 dp, safeTop + 12 dp)`、底 `maxOf(24 dp, safeBottom)` | `util/PlayerTouchGestureMath` | 结合 `systemBars`、`displayCutout` 与 `systemGestures` 的手势起手死区 |
| **画中画安全宽高比区间** | `[101/240, 238/100]`（兜底 `16:9`） | `ui/shared/PlayerTransitionAndPipPolicy` | 将任意视频宽高比安全钳制在 Android 系统允许的 `1:2.39 ~ 2.39:1` 内 |
{#cctv-web-threshold-table .wide}

### CCTV 节目单（EPG）抓取与缓存

> 本表参数来自[央视节目单数据链路]({{< relref "/docs/develop/data/cctv-epg" >}})的编码落地，与 `data/cctv` 的 `CctvEpgHttpClient` / `CctvEpgStore` / `CctvEpgRepository` 实现一致；常量调整时请同步更新本表。

| 参数常量 | 当前设定值 | 归属类 | 作用说明 |
|---|---|---|---|
| `CONNECT_TIMEOUT_MS` | `5000 ms`（5 秒） | `data/cctv/CctvEpgHttpClient` | EPG 接口连接超时，对齐 `CctvDnHttpClient`，超时即按未命中隐藏 |
| `READ_TIMEOUT_MS` | `8000 ms`（8 秒） | `data/cctv/CctvEpgHttpClient` | EPG 接口读取超时 |
| `MAX_RESPONSE_BYTES` | `512 * 1024`（512 KB） | `data/cctv/CctvEpgHttpClient` | 响应体字节上限，超限归类 `ResponseTooLarge`，不并入网络错误 |
| `EPG_CACHE_TTL_MS` | `10 * 60 * 1000 ms`（10 分钟） | `data/cctv/CctvEpgStore` | 进程内节目缓存有效期，缓存有效期内复用，过期后重新抓取 |
| `NEXT_DAY_HOUR` | `21`（北京时间 21 点） | `data/cctv/CctvEpgRepository` | 晚间抓取窗口起点，到点后当日一档补拉次日 |
| `EARLY_MORNING_END_HOUR` | `5`（北京时间 5 点） | `data/cctv/CctvEpgRepository` | 凌晨跨日边界，未命中时懒补前一日起点 |
| `SKIP_EPG_ID` | `cctv4k` | `data/cctv/CctvEpgRepository` | 点播轮播频道，无节目单，直接跳过不抓取 |
| **节目时区** | `Asia/Shanghai` 固定 | `domain/epg/CctvEpgTime` | 用于请求日期 `d`、展示时刻格式化与手机端当日节目单日界，不参与绝对时刻比较 |
{#cctv-epg-param-table .wide}

### 手机端 EPG 融合底栏与节目单抽屉

> 本表对应[手机端 EPG 界面]({{< relref "/docs/develop/ui/epg-mobile" >}})的“融合底栏 + 右侧竖向抽屉”实现参数。播放器统一自动隐藏时长沿用上表 `CHROME_AUTO_HIDE_MS`（3.5 秒），不在此重复。

| 参数常量 | 当前值 | 归属类 / 资源 | 作用说明 |
|---|---|---|---|
| `EPG_CLOCK_INTERVAL_MS` | `1000 ms`（1 秒） | `ui/mobile/MobilePlayerChromePolicy` | 融合时间轴与节目单抽屉的进度刷新周期；电视端时钟由 `util/TvEpgGuidePolicy.EPG_GUIDE_CLOCK_INTERVAL_MS` 管理 |
| `MAX_DAILY_PROGRAMS` | `64` | `util/MobileEpgGuidePolicy` | 手机端当日节目单窗口的防御上限；实际窗口按北京时间自然日截断 |
| 时间轴进度条高度 | `2 dp` | `res/values/dimens.xml` 的 `cb_progress_height`、`res/layout/view_mobile_player_chrome.xml` 的 `chrome_epg_progress_track` | 融合时间轴细进度条高度；电视端 `tv_progress_height` 同为 `2 dp` |
| 节目单抽屉宽度 | `280 dp`（竖屏）/ `320 dp`（横屏） | `res/values/dimens.xml` 与 `res/values-land/dimens.xml` 的 `cb_epg_drawer_panel_width` | 右侧贴边不透明节目单抽屉宽度；换台抽屉改用视口钳制宽度，与之不一致 |
{#mobile-epg-present-param-table .wide}

### 双端视觉与布局阈值

> 本表收录[视觉基线、焦点体系与浮层共用边界]({{< relref "/docs/develop/ui/design-system" >}})引用的界面 Token 落地值，统一以当前资源定义为准；机制与端侧差异回到该页阅读，真机可读性另行验证。

| Token / 常量 | 当前值 | 归属资源或类 | 作用说明 |
|---|---|---|---|
| `tv_overscan_horizontal` / `tv_overscan_vertical` | `48 dp` / `27 dp` | `res/values/dimens.xml` | TV 横竖安全边距基线 |
| `tv_focus_stroke_width` / `stage_focus_stroke_width` | `2 dp` | `res/values/dimens.xml` | TV EPG、抽屉与共享组件焦点描边 |
| `tv_card_focus_stroke_width` | `3 dp` | `res/values/dimens.xml` | TV 频道砖独立焦点描边，不改写通用 `2 dp` 档 |
| `tv_card_focus_scale` / `cb_focus_scale` | `1.05` / `1.04` | `res/values/dimens.xml` | TV 频道砖 / 共享控件聚焦缩放系数 |
| `cb_drawer_float_margin` | `14 dp` | `res/values/dimens.xml` | 手机悬浮换台抽屉三边外边距基准，叠加稳定系统栏、挖孔与手势区 |
| `cb_drawer_panel_corner_radius` | `20 dp` | `res/values/dimens.xml` | 手机悬浮换台抽屉圆角 |
| `cb_drawer_panel_min_width` / `cb_drawer_panel_max_width` | `264 dp` / `328 dp` | `res/values/dimens.xml` | 横屏换台抽屉视口宽度钳制区间 |
| `cb_drawer_panel_portrait_max_width` | `288 dp` | `res/values/dimens.xml` | 竖屏换台抽屉宽度上限 |
| `cb_drawer_accent_bar_width` | `3 dp` | `res/values/dimens.xml` | 手机换台频道行左侧身份色标宽度 |
| `cb_progress_height` / `tv_progress_height` | `2 dp` | `res/values/dimens.xml` | 手机融合时间轴与 TV 进度条高度 |
| `cb_scrim_top_height` / `cb_scrim_top_height_min` / `cb_scrim_top_max_fraction` | `112 dp` / `96 dp` / `18%` | `res/values/dimens.xml` | 播放器顶部暗幕参考高度、下限与视口上限 |
| `cb_scrim_bottom_height` / `cb_scrim_bottom_height_min` / `cb_scrim_bottom_max_fraction` | `152 dp` / `140 dp` / `38%` | `res/values/dimens.xml` | 播放器底部暗幕参考高度、下限与视口上限 |
| `stage_text_micro` / `caption` / `body` / `subtitle` / `title` / `headline` | `11` / `12` / `13` / `14` / `16` / `22 sp` | `res/values/dimens.xml` | 共享字阶六档 |
| `PlayerLoadingDebounceController` 缓冲确认延迟 / 最短展示 | `250 ms` / `300 ms` | `ui/shared/playerloading/PlayerLoadingDebounceController` | 内置于 `WhaleLoadingView`；`BUFFERING` 与 `backgroundLit = true` 延迟确认，加载态展示后至少保留窗口，避免瞬时抖动闪烁 |
| `LoadingVisualTier` 尺寸判定 | 高度 `< 180 dp` 为 `PIP`；`tv` 变体且高度 `≥ 180 dp` 为 `TV`；手机高度 `≥ 420 dp` 或高度 `≥ 300 dp` 且宽高比 `≥ 1.7` 为 `FULL`；其余为 `COMPACT` | `ui/shared/playerloading/PlayerLoadingState` | 按 `loadingVariant` 与容器实际宽高分 `PIP` / `COMPACT` / `FULL` / `TV` 四档 |
| `LoadingVisualTier` 动图尺寸 / 圆角 | `PIP` 隐藏动图；`76 dp` / `16 dp`；`110 dp` / `20 dp`；`144 dp` / `24 dp` | `ui/shared/playerloading/WhaleLoadingView` | `centerCrop` 裁切 + 纯透明圆角轮廓裁切，无描边、无阴影、无深色衬底 |
| 加载动图列与日志锚点 | 底边均距容器底部 `92 dp + bottomSafeInset`，日志左边距 `16 dp + leftSafeInset`，日志插槽最多 `6` 行，起播诊断最多 `4` 行且首帧后淡出 `300 ms`，缓冲诊断最多 `3` 行 | `ui/shared/playerloading/UniversalPlayerLoadingOverlay`、`PlayerDiagnosticLogController` | 动图列锚点与日志高度解耦；日志宽度按容器宽度、安全区、`12 dp` 间隔与动图档位计算，最大 `220 dp` 并允许随窄屏收缩，避免与动图列重叠 |
| 通用加载分层骨架资源（女仆款） | 13 张透明 WebP：`512 × 512` 底图；4 张 `168 × 123` 表情；3 张 `174 × 162` 共画布手臂槽位（REST / DIP / EAT）、`40 × 19` 米饭、`155 × 141` 尾巴、`82 × 59` 呆毛、`78 × 76` 左耳、`80 × 80` 右耳；单循环 `2400 ms`；REST→DIP 在进度 `0.08` 硬切、DIP→EAT 在 `0.22` 硬切、EAT→REST 在 `0.50` 硬切，米饭在 `0.14` 至 `0.38` 显示 | `ui/shared/playerloading/WhaleMaidRigSpec`、`WhaleMaidRigPoseEvaluator`、`WhaleRigView` | `LoadingCharacterStyle.MAID`；三个手臂槽位共用 `174 × 162` 画布，在 `512 × 512` 逻辑舞台按锚点与枢轴分层绘制，后台异步解码为 `ARGB_8888` 位图，低内存或解码失败降级为简约转圈 |
| 通用加载分层骨架资源（卫衣款） | 11 张透明 WebP：`512 × 512` 底图；4 张 `168 × 127` 表情；3 张 `131 × 144` 共画布手臂槽位（REST / DIP / EAT）、`48 × 41` 米饭、`152 × 103` 尾巴、`52 × 58` 呆毛；单循环 `2400 ms`；REST→DIP 在进度 `0.14` 硬切、DIP→EAT 在 `0.34` 硬切、EAT→REST 在 `0.52` 硬切，米饭在 `0.34` 至 `0.40` 显示 | `ui/shared/playerloading/WhaleRigSpec`、`WhaleRigPoseEvaluator`、`WhaleRigView` | `LoadingCharacterStyle.HOODIE`；三个手臂槽位共用 `131 × 144` 画布，在 `512 × 512` 逻辑舞台按锚点与枢轴分层绘制，后台异步解码为 `ARGB_8888` 位图，低内存或解码失败降级为简约转圈 |
| 加载动图样式偏好 | `loading_character_style`：`maid`（默认）/ `hoodie` | `ui/shared/PlayerUiPreferences`、`ui/mobile/MobileSettingsActivity`、`ui/vod/VodMetadataSettingsDialog` | 持久化于 `livetv_mobile_ui`；手机全屏设置页「外观与交互」与双端设置弹窗点击即写入并即时生效 |
| 手机全屏设置页 | `mobile_settings_max_width` 600 dp；`mobile_settings_bottom_padding` 24 dp；`mobile_home_grid_content_edge` 16 dp；`mobile_home_top_header_breathing` 8 dp | `res/values/dimens.xml`、`ui/mobile/MobileSettingsActivity` | 内容列宽上限、底部留白；系统栏、挖孔与 IME 变化时重算内边距 |
| 手机设置卡片与行 | 卡片圆角 `18 dp`、描边 `1 dp`；行最小高度 `72 dp`；图标徽章 `36 dp`；标题 `15 sp` / 副标题 `12 sp` | `res/drawable/bg_settings_card.xml`、`res/layout/item_settings_value_row.xml` | 分组卡片与通用设置行，`clipToOutline` 只在卡片根启用 |
| 手机首页频道网格 | `gridSpanCount`：可用宽 `< 360 dp` 为 `1` 列，其余 `(width / 190).coerceIn(2, 5)`；`homeGridSpanCount` / `homeGridSpacingDp`：宽 `≥ 600 dp` 为 `4` 列 / `12 dp`，否则 `2` 列 / `10 dp` | `ui/mobile/MobileChannelList` | 单卡下限 `190 dp`；列数、分类导航形态与间距 |
| 手机 Hero 高度 | `homeHeroHeightDp`：宽屏按屏高 `38%` 钳制 `[144, 240] dp`，非宽屏按 `42%` 钳制 `[176, 480] dp`；无效高度回退 `320 dp`（宽屏 `148 dp`） | `ui/mobile/MobileChannelList` | Hero 高度随屏高变化，方向不写死像素 |
| `HeroFrameCachePolicy` 缓存阈值 | `MAX_ENTRIES=30`、`MAX_CACHE_BYTES=2 MB`、`MAX_FRAME_EDGE_PX=640`、`JPEG_QUALITY=75`、`BASELINE_CAPTURE_DELAY_MS=2500 ms`、`CAPTURE_THROTTLE_MS=1000 ms` | `util/HeroFrameCachePolicy` | 稳定首帧基准延迟、节流、长边与质量、内存条数与磁盘 LRU 裁剪 |
| `HeroFrameCachePolicy` 帧有效性 | `NEAR_BLACK_CHANNEL=12`、`DARK_SCENE_LUMA=18`、`NEAR_BLACK_RATIO_LIMIT=0.995` | `util/HeroFrameCachePolicy` | 近黑占比与平均亮度联合拒收暗场景，另按单色与亮度筛选有效帧 |
| `HeroFrameVisualPolicy` 裁边 | `MAX_CROP_FRACTION=0.30`（四边上限）、`WIDE_VERTICAL_ANCHOR=0.28`、`EDGE_DARK_RATIO=0.92`、`MIN_REMAINING_FRACTION=0.40` | `util/HeroFrameVisualPolicy` | 暗边探测、单边裁剪上限、宽图偏上锚点与剩余区域下限 |
| 手机 Hero 淡入 | `HomeAmbientBackdrop.setFrameBitmap` 默认 `280 ms` | `ui/mobile/HomeAmbientBackdrop` | 换帧交叉淡入时长 |
| `cb_tv_text_channel_number` / `program_title` / `program_time` / `subtitle` | `34` / `26` / `18` / `15 sp` | `res/values/dimens.xml` | TV 独立字阶四档 |
| TV 频道砖尺寸 | `313 dp × 176 dp` | `ui/ChannelCardPresenter` | TV 首页双色渐变频道砖固定尺寸，比例 `16:9` |
| 手机首页频道砖比例 | `16:10` | `ui/mobile/MobileChannelBrickLayout` | 手机双色渐变频道砖容器比例 |
| `ChannelCardPresenter.FOCUS_ANIM_MS` | `120 ms` | `ui/ChannelCardPresenter` | TV 频道砖焦点缩放与回位时长 |
| `MobilePlayerChromePolicy.DRAWER_ANIM_MS` / `EPG_PANEL_ANIM_MS` | `220 ms` | `ui/mobile/MobilePlayerChromePolicy` | 手机选台抽屉与节目单面板显隐时长 |
| `PlayerTouchGestureStateMachine.MIN_SEEK_COMMIT_DELTA_MS` | `1_000 ms` | `ui/shared/PlayerTouchGesturePolicy` | 手机端横向滑屏寻址最小有效变化阈值，低于该值松手不触发 `seekTo` |
| `PlayerTouchGestureStateMachine.MAX_FULL_WIDTH_SEEK_SPAN_MS` | `120_000 ms`（`120 s`） | `ui/shared/PlayerTouchGesturePolicy` | 横向滑屏寻址基准满屏跨度上限（再乘 `G(v)`） |
| `PlayerTouchGestureStateMachine` 速度倍率 `G(v)` | `[1.0, 3.0]`（smoothstep，`300`–`2400 px/s`，EMA `α = 0.35`） | `ui/shared/PlayerTouchGesturePolicy` | 低通平滑水平速度连续倍率，无阶跃突跳 |
| `MobilePlayerChromePolicy.HUD_METER_FADE_DELAY_MS` / `HUD_FADE_MS` | `600 ms` / `180 ms` | `ui/mobile/MobilePlayerChromePolicy` | 亮度 / 音量 HUD 松手后延迟隐藏与淡出时长 |
| `MobilePlayerChromePolicy.HUD_TOP_MARGIN_DP` / `HUD_ENTER_DURATION_MS` / `HUD_ENTER_TRANSLATION_DP` / `HUD_RESUME_DURATION_MS` | `16 dp` / `100 ms` / `4 dp` / `80 ms` | `ui/mobile/MobilePlayerChromePolicy` | 顶部 HUD 距安全区顶部的固定偏移、首次入场与淡出中断后恢复时长 |
| `cb_canvas` / `cb_focus_outline` / `cb_live_red` / `cb_progress_fill` | 纯黑 / 纯白 / `#FF453A` / 纯白 | `res/values/colors.xml` | Cinematic Broadcast 画布、焦点、直播红与进度填充语义色 |
| `tv_accent` | 解析为 `cb_focus_outline`（纯白） | `res/values/colors.xml` | TV 语义强调名，不承担蓝色语义 |
| 手机竖屏底部 Dock 几何 | `vod_portrait_dock_height` / `vod_portrait_dock_mode_width` / `vod_portrait_dock_actions_expanded_width` / `vod_portrait_dock_search_touch`：`54` / `136` / `102` / `48 dp`；`vod_portrait_dock_search_start_margin` / `vod_portrait_dock_visual_padding`：`3` / `7 dp` | `res/values/dimens.xml`、`ui/mobile/MobileMainActivity` | 竖屏 Dock 高度、左岛固定宽度、右岛展开宽度与搜索触控宽度；搜索 3 dp 外边距叠加 `bg_home_icon_button` 4 dp inset 与设置 7 dp 视觉内边距相等；横屏与平板布局不引用 |
| 手机竖屏底部 Dock 留白 | `vod_portrait_dock_bottom_margin` / `vod_portrait_dock_extra_clearance`：`12` / `16 dp`；左右内边距复用 `mobile_home_grid_content_edge` | `res/values/dimens.xml`、`domain/vod/ui/VodPortraitDockPolicy` | 底部悬浮边距与列表底部留白补偿；Dock 左右边缘与直播卡片网格、影视海报网格对齐 |
| `VodPortraitDockPolicy.EXPAND_DURATION_MS` | `200 ms` | `domain/vod/ui/VodPortraitDockPolicy`、`ui/mobile/MobileMainActivity` | 右岛宽度展开与收起时长，减速曲线；反向打断从当前宽度进度继续 |
| `SEARCH_REVEAL_START_RATIO` / `searchRevealStartDelayMs()` / `SEARCH_FADE_IN_DURATION_MS` / `SEARCH_FADE_OUT_DURATION_MS` | `0.25` / `50 ms` / `150 ms` / `80 ms` | `domain/vod/ui/VodPortraitDockPolicy`、`ui/mobile/MobileMainActivity` | 搜索图标展开时延（`EXPAND_DURATION_MS × 0.25`）、展开淡入与收起淡出时长；搜索显隐使用独立进度，反向打断从当前 alpha / 位移 / 缩放继续 |
| `SEARCH_INTERACTIVE_THRESHOLD` | `0.5` | `domain/vod/ui/VodPortraitDockPolicy`、`VodPortraitDockExpandState` | 影视目标下恢复搜索点击、焦点与无障碍暴露的展开进度阈值；收起目标立即关闭 |
| `SEARCH_TRANSLATION_DP` / `SEARCH_MIN_SCALE` | `10 dp` / `0.85f` | `domain/vod/ui/VodPortraitDockPolicy` | 搜索图标展开位移起点与缩放起点 |
| 手机影视极简文字顶栏 | `mobile_vod_top_tab_text_size` `17 sp`；`mobile_vod_top_tab_touch_height` `44 dp`；`mobile_vod_top_tab_horizontal_padding` `11 dp`；`mobile_vod_top_tab_vertical_padding` `8 dp`；`mobile_vod_top_tab_top_offset` `6 dp`；`mobile_vod_top_tab_indicator_width` / `height` / `radius` / `bottom_margin`：`18` / `3` / `1.5` / `4 dp` | `res/values/dimens.xml`、`ui/vod/VodMinimalTopBarMetrics`、`ui/vod/VodCatalogPaneController` | 选中与未选中统一字号，字重 `600` / `400`，指示条 `200 ms` 平滑位移；顶栏左缘与海报网格首列对齐（复用 `mobile_home_grid_content_edge`）；列表与 AppBar 由 `appbar_scrolling_view_behavior` 衔接，列表顶部固定间距 `8 dp`，不再手算 paddingTop 或遮罩高度 |
{#ui-visual-token-table .wide}

### 央视流本地解密（已落地，参数经真机验证）

> 本表参数来自[本地解密方案]({{< relref "/docs/develop/player/stream-decrypt" >}})的真机验证，已与 native 实现保持一致；官方 wasm 版本变动后需重新标定。

| 参数 / 常量 | 当前标定值 | 归属层 | 作用说明 |
|---|---|---|---|
| **播放器标签** | 当前直播页 video 元素标识 | native 解密器 | 参与 H5E 密钥派生，必须与实际页面一致，不能用临时值 |
| **页面来源** | 央视直播页域名 | native 解密器 | 参与派生的来源串，随官方版本变动需重标 |
| **回源 UA / Referer** | Lavf 系列 UA + 直播页 Referer | 解密 DataSource | 取分片必须用 Lavf UA，浏览器 UA 返回 403 |
| **每个 NAL 前置驱动** | 解密前先更新一次播放器状态 | native 解密器 | 用更新产出值选择本轮变换步骤，缺此步画面退回花屏 |
| **分片会话策略** | 每分片重置 native 模块状态 | native 解密器 | 当前直播分片可独立解密，不依赖跨分片控制 NAL |
{#cctv-decrypt-param-table .wide}

### 央视 4K 点播轮播（原生 Media3）

> 本表参数来自 [CCTV-4K 点播轮播原生化设计]({{< relref "/docs/develop/player/cctv4k-native-media3" >}})的编码落地，归属 `data/cctv/CctvVod4kResolver` 与 `domain/stream/VodAutoAdvancePolicy`。档位带宽由 CDN 的 HLS master 描述文件声明、播放器按 HLS 规范自选，源码不硬编码带宽数值，避免与 CDN 变更漂移。

| 参数常量 | 当前设定值 | 归属类 | 作用说明 |
|---|---|---|---|
| `MAX_SKIP_PER_RESOLVE` | `3`（次） | `data/cctv/CctvVod4kResolver` | 单期解析失败后推进洗牌袋跳过的上限，仍失败则交上层错误 UI；复用当期页解析失败也计入该上限 |
| `DEFAULT_SHORT_END_THRESHOLD_MS` | `2000 ms`（2 秒） | `domain/stream/VodAutoAdvancePolicy` | 有效播放不足该时长按畸形空流计入连续短结束；未进 `STATE_READY` 即 `STATE_ENDED` 按 `0 ms` 计 |
| `DEFAULT_PROTECTION_MAX_COUNT` | `3`（次） | `domain/stream/VodAutoAdvancePolicy` | 连续短结束达该计数后停止推进，转既有错误与重试；正常时长后计数清零，切台 `reset()` 清零 |
| `DEFINITION_LABEL` | `1080P` | `data/cctv/CctvVod4kResolver` | 点播 `ResolvedStream` 的档位标签，供 UI 展示；HLS master 两档由 CDN 声明，播放器自选 |
| `VDN_ENDPOINT` | `https://vdn.apps.cntv.cn/api/getHttpVideoInfo.do` | `data/cctv/CctvVod4kResolver` | 点播页 guid 换流接口，仅校验 `ack == "yes"`；通道取 `hls_h5e_url` 优先、`hls_enc_url` 次之，不校验 `play_channel` |
{#cctv-4k-vod-param-table .wide}

### VOD 海报缓存与 L1 目录兜底快照

> 本表参数来自 [点播数据架构]({{< relref "/docs/develop/data/vod" >}}) 的编码落地，阈值集中在 `ui/vod/VodHostWiring`；生产门控关闭时不创建缓存实例、不读写磁盘目录。

| 参数常量 | 当前设定值 | 归属类 | 作用说明 |
|---|---|---|---|
| `CATALOG_MEMORY_TTL_MS` | `300_000 ms`（5 分钟） | `ui/vod/VodHostWiring` | L1 目录与 L2 详情进程内内存缓存有效期，到期按未命中处理 |
| `SNAPSHOT_TTL_MS` | `30 分钟`（`1_800_000 ms`） | `ui/vod/VodHostWiring` | L1 分类第 1 页磁盘兜底快照有效期，仅用于冷启动与弱网即时展示 |
| `SNAPSHOT_CACHE_DIR` | `cacheDir/vod_snapshots/` | `ui/vod/VodHostWiring` / `data/vod/VodCatalogSnapshotStore` | 兜底快照私有缓存目录，按 `siteKey + categoryId` 分文件原子写盘，仅存轻量摘要 |
| `POSTER_MEMORY_MAX_BYTES` | `min(32 MB, maxMemory / 8)` | `ui/vod/VodHostWiring` / `ui/vod/VodPosterCaches` | 海报解码位图内存 LRU 上限，按规范化 `posterUrl` + 尺寸桶分键，低内存回调清空 |
| `POSTER_DISK_MAX_BYTES` / `POSTER_DISK_LOW_WATER_BYTES` | `64 MB` 淘汰至 `56 MB` | `ui/vod/VodHostWiring` / `data/vod/VodPosterDiskCache` | 海报磁盘字节缓存容量水位，超限按写入时间淘汰（FIFO，不因读取续期） |
| `POSTER_DISK_TTL_MS` | `7 天` | `ui/vod/VodHostWiring` / `data/vod/VodPosterDiskCache` | 海报磁盘条目有效期（按写入时间计算），过期或时钟回拨自动删除 |
| `POSTER_CACHE_DIR` | `cacheDir/vod_posters/` | `ui/vod/VodHostWiring` / `data/vod/VodPosterDiskCache` | 海报磁盘缓存私有目录，文件名为规范化 URL 的 `SHA-256` 十六进制，原子写盘 |
| `POSTER_FAILURE_COOLDOWN_MS` | `60_000 ms`（60 秒） | `ui/vod/VodHostWiring` / `data/vod/VodPosterFailureCooldown` | 海报命中 `403` / `410` 或解码异常清条目后的会话内冷却时长；主动取消不计入冷却 |
| `POSTER_IO_THREADS` / 海报尺寸规格 | 全局共享 `4` 并发；网格 `w342` / 详情 `w500` | `ui/vod/VodPosterLoader` / `data/vod/VodDiscoveryProvider` | 全局共享海报引擎按 URL 级字节 single-flight 合并与引用计数真取消；L1/L1.5 网格降级 `w342`，L2 详情保留 `w500` |
| `DISCOVER_PAGE_SIZE` | `20`（条） | `domain/vod/ui/VodCatalogPaginationMath` | TMDB Discover 单页返回数量基准；作品数不足一整页判定 `hasMore = false`，末页后停止续拉 |
| `PRELOAD_REMAINING_ROWS` | `2`（行） | `domain/vod/ui/VodCatalogPaginationMath` | 网格列表距底端剩余行数不超过该值时触发下一页预加载 |
| `MAX_AUTO_FILL_PAGES` | `2`（页） | `domain/vod/ui/VodCatalogPaginationMath` | 首屏未填满视口时每分类自动补页上限；达到上限、存在失败页或 `hasMore = false` 时停止 |
{#vod-cache-param-table .wide}

### VOD 磁盘媒体缓存

> 本表参数来自[VOD 磁盘媒体缓存]({{< relref "/docs/develop/player/vod-media-cache" >}})的编码落地，归属 `media/VodMediaCache`、`media/MetadataSanitizingCache`、`media/VodCacheFallbackPolicy` 与 `ui/mobile/MobileSettingsActivity`。

| 参数常量 / 配置 | 当前设定值 | 归属类 / 依赖 | 作用说明 |
|---|---|---|---|
| **缓存独占目录** | `cacheDir/vod_media_cache/` | `media/VodMediaCache` | 聚合点播 HLS / Progressive 媒体字节私有缓存目录，不存清单、AES Key、直播流与 `exo_redir` |
| **容量上限** | 手机默认 `384 MiB`（可选 `256 MiB` / `384 MiB` / `512 MiB` / `1 GiB`）；TV 固定只读 `192 MiB` | `media/VodMediaCache`、`util/PlayerUiPreferences` | 手机端四档上限持久化于 `PlayerUiPreferences`（非法值回落 `384 MiB`），调小上限时运行期按 LRU 逐 key 裁切非活跃项、不重建活跃 `SimpleCache` |
| **应用级缓存管理边界** | 3 类 5 自有目录；总览占比条最小可见段宽 `4%`（`0.04f`） | `data/AppCacheManager`、`ui/mobile/CacheUsageBarView` | 仅统计与清理点播媒体缓存、海报与首帧、目录与元数据；严格排除 `cacheDir/updates/`、偏好设置、持久化配置/日志与 `app_webview/` |
| **设置配置导入导出基线** | `SCHEMA_VERSION = 1`；导入体积上限 `256 KiB`（`262,144` 字节） | `data/settings/SettingsBackupCodec`、`ui/mobile/MobileSettingsBackupController` | 纯 `org.json` 编解码与 SAF 读写，白名单覆盖 15 项纯设置（8 项 `playerUi` + 7 项 `vodMetadata`，含豆瓣代理 3 项与 `douban_transport_mode`）；`douban_direct_cookie` 永不导出/导入/进入预览；超限即中止防 OOM |
| **分片淘汰粒度** | `5 MiB`（`5242880` 字节） | `CacheDataSink.DEFAULT_FRAGMENT_SIZE` | `CacheSpan` 最小淘汰粒度；用户清理采用逐 key `removeResource(key)` 并跳过活跃播放 key |
| **Media3 缓存依赖** | `media3-database` / `media3-datasource`（版本同上表 **AndroidX Media3**） | `app/build.gradle.kts` | 使用 `StandaloneDatabaseProvider` 持久化 `CachedContentIndex` 索引，支持跨进程重启复用 |
| **缓存区间投影节流** | `2000 ms`（可见性门控，PKG110 645 分片热刷中位数 `0 ms` / P95 `1 ms`） | `ui/vod/VodPlayerActivity`、`media/VodCachedRangeProjector` | 仅在完整控制栏或极简底轨可见时后台投影，隐藏即停；Manifest 引用复用零重复 SHA-256 |
| **进度条轨道与游标尺寸** | 轨道 `3 dp`（空闲）/ `5.5 dp`（拖拽）/ `6 dp`（TV 聚焦）；游标 `2.5×14 dp` → `3×18 dp`；热区 `44 dp` | `ui/shared/VodCachedSeekBar`、`res/values/dimens.xml` | 手机、平板与 TV 共用四层平直圆角缓存进度条，TV 聚焦态附加 `1.5 dp` 描边 |
| **进度条手势与触感阈值** | 原点磁吸 `±10 dp`、上拉取消 `80 dp`、极简底轨收起 `400 ms`、进缓存段触感冷却 `300 ms` | `ui/shared/VodSeekTouchPolicy`、`ui/mobile/MobilePlayerChromeController` | 底缘防误触、原点回吸与上拉取消、三级节流触感防连震 |
| **TV 端 VOD 方向键步进** | 短按 `±10 s`；长按 `0–1.2 s`（`10 s`）/ `1.2–2.5 s`（`30 s`）/ `>= 2.5 s`（`60 s`） | `ui/shared/VodDpadSeekPolicy` | Preview-then-Commit 阶梯加速，松键单次提交，预览态按返回取消回原点 |
{#vod-media-cache-param-table .wide}

### VOD HLS 插播广告过滤

> 本表参数来自[VOD HLS 插播广告过滤]({{< relref "/docs/develop/player/vod-hls-ad-filter" >}})的编码落地，归属 `domain/vod/VodHlsPlaylistSanitizer` 与 `media/VodAdStrippingHlsPlaylistParserFactory`。机制与守卫见该文档，本表是该组阈值的唯一权威。

| 参数常量 / 规则 | 当前设定值 | 归属类 | 作用说明 |
|---|---|---|---|
| `MAX_PLAYLIST_BYTES` | `2 MiB`（`2,097,152` 字节） | `VodHlsPlaylistSanitizer`、`VodAdStrippingHlsPlaylistParserFactory` | 读取超过上限或清洗异常时直接回退原始字节，交给默认 `HlsPlaylistParser` |
| 可处理最少切片块数 | `2` 块 | `VodHlsPlaylistSanitizer` | 分块结果少于该值时整份清单原样透传 |
| `STANDARD_FRAME_GRIDS` | `24`、`25`、`30`、`24000/1001`、`30000/1001` fps | `VodHlsPlaylistSanitizer` | 固定 5 组标准帧网格 |
| `isHashStream` 判定 | 全片占时长最大的切片签名占比 `< 50%`（代码内联 `0.50`） | `VodHlsPlaylistSanitizer` | 高频 `#EXT-X-DISCONTINUITY` 哈希切片流判定，无独立常量 |
| `STRATEGY_A_MAX_DURATION_SEC` | `60 s` | `VodHlsPlaylistSanitizer` | 显式 `#ppvod-ad-injected` 标记块的时长上限 |
| `STRATEGY_B_MAX_DURATION_SEC` | `45 s` | `VodHlsPlaylistSanitizer` | 纯结构孤岛时长上限 |
| `STRATEGY_B_MAX_RATIO` | `0.10`（全片 `10%`，严格 `<`） | `VodHlsPlaylistSanitizer` | 纯结构孤岛占全片时长上限 |
| `STRATEGY_C_MAX_DURATION_SEC` | `30 s` | `VodHlsPlaylistSanitizer` | 策略 C1 与 C2 单块/合并岛/尾部候选的时长上限 |
| `STRATEGY_C_MAX_RATIO` | `0.05`（全片 `5%`，严格 `<`） | `VodHlsPlaylistSanitizer` | C1/C2 单块或合并岛占全片时长上限；片尾例外以“已剥离中插 + 片尾”累计值严格 `<` 该比例 |
| `STRATEGY_C_MAIN_BLOCK_MIN_SEC` | `120 s` | `VodHlsPlaylistSanitizer` | 非回退路径中长块主段的绝对时长下限 |
| `STRATEGY_C_MAIN_BLOCK_MIN_RATIO` | `0.10`（全片 `10%`） | `VodHlsPlaylistSanitizer` | 非回退路径中长块主段占全片时长下限 |
| `STRATEGY_C_MAIN_MIN_SEGMENTS` | `20` 片 | `VodHlsPlaylistSanitizer` | 回退网格候选的命中片数下限，以及 `hashMainSegments` 启用策略 C 的最低片数 |
| `GRID_ALIGN_TOLERANCE_SEC` | `0.002 s`（`2 ms`） | `VodHlsPlaylistSanitizer` | 帧网格对齐容差及 C1/C2 软偏离判定下限 |
| `GRID_DEVIATE_THRESHOLD_SEC` | `0.004 s`（`4 ms`） | `VodHlsPlaylistSanitizer` | 主块与偏离片硬阈值 |
| `STRATEGY_C_FALLBACK_MAIN_GRID_MIN_ALIGN_RATIO` | `0.95`（`95%`） | `VodHlsPlaylistSanitizer` | 回退网格要求的全片对齐率，以及普通路径锁定网格对齐率 |
| `STRATEGY_C_MERGE_MAX_SUBBLOCKS` | `3` 块 | `VodHlsPlaylistSanitizer` | C2 连续非主块合并上限；超限整段 fail-closed 跳过 |
| `STRATEGY_C_STRONG_ALT_MIN_SEGMENTS` | `3` 片 | `VodHlsPlaylistSanitizer` | 强异网格锁定路径的候选岛最少切片数 |
| `STRATEGY_C_STRONG_ALT_MIN_DEVIATED_SEGMENTS` | `2` 片 | `VodHlsPlaylistSanitizer` | 强异网格路径相对主网格软偏离（`> GRID_ALIGN_TOLERANCE_SEC`）的最少片数 |
| `STRATEGY_C_STRONG_ALT_MIN_DEVIATED_RATIO` | `0.50`（`50%`） | `VodHlsPlaylistSanitizer` | 强异网格路径软偏离占比下限 |
| `STRATEGY_C_STRONG_ALT_MIN_HARD_DEVIATED_SEGMENTS` | `1` 片 | `VodHlsPlaylistSanitizer` | 强异网格路径相对主网格硬偏离（`> GRID_DEVIATE_THRESHOLD_SEC`）的最少片数 |
| `STRATEGY_C_STRONG_ALT_MAIN_MAX_ALIGN_RATIO` | `0.20`（`20%`） | `VodHlsPlaylistSanitizer` | 候选岛对齐另一网格时，主内容对该网格的对齐率上限 |
| 重复指纹门槛（策略 B / C1） | `>= 2` 次 | `VodHlsPlaylistSanitizer` | 策略 B 的 URI 指纹重复次数下限；策略 C1 的时长指纹重复次数下限 |
| 最小合并切片数（C1 / C2） | `2` 片 | `VodHlsPlaylistSanitizer` | C1 与 C2 候选岛的最低切片数，含合并后的 C2 岛 |
| C2 强异网格另一网格对齐 | `1.0`（`100%`） | `VodHlsPlaylistSanitizer` | 非尾部强异网格路径对另一标准网格的完整对齐要求（代码内联阈值） |
| C2 常规强偏离路径 | 候选岛硬偏离 `>= 2` 片且占比 `>= 0.40`；候选岛对另一标准网格对齐率 `>= 0.80`；主内容对该网格对齐率 `< 0.70`（代码内联阈值） | `VodHlsPlaylistSanitizer` | 不含独立常量的普通 C2 路径数值，统一在本表登记 |
| C1 重复时长指纹 | 毫秒量化；同指纹在非主短块出现 `>= 2` 次；指纹至少含 2 个不同值或至少 1 个非整秒值（代码内联） | `VodHlsPlaylistSanitizer` | 非回退路径下的策略 C1 判定 |
| `MAX_TAIL_AD_DURATION_SEC` | `25 s` | `VodHlsPlaylistSanitizer` | 片尾例外单块时长上限 |
| `TAIL_C2_MIN_SEGMENTS` | `3` 片 | `VodHlsPlaylistSanitizer` | 片尾例外最少切片数 |
| `TAIL_C2_MIN_HARD_DEVIATED_SEGMENTS` | `2` 片 | `VodHlsPlaylistSanitizer` | 片尾例外相对锁定主网格的硬偏离片数下限 |
| `TAIL_C2_REQUIRED_ALT_ALIGN_RATIO` | `1.0`（`100%`） | `VodHlsPlaylistSanitizer` | 片尾候选对另一标准网格的完整对齐要求 |
| 删减主块兜底 | 清理后至少保留 `1` 个主块，否则整份清单不修改 | `VodHlsPlaylistSanitizer` | 全片删除保护；尾部例外的累计删减另受 `STRATEGY_C_MAX_RATIO` 约束 |
{#vod-hls-param-table .wide}

### 点播播放诊断内存采集

> 本表参数来自[点播数据架构]({{< relref "/docs/develop/data/vod" >}})的播放诊断事件模型，归属 `domain/vod/VodTraceRecorder` 与双端设置弹窗；仅驻留内存，不落盘。

| 参数常量 | 当前设定值 | 归属类 | 作用说明 |
|---|---|---|---|
| `MAX_SESSIONS` | `20` 次 | `domain/vod/VodTraceRecorder` | 最近滚动保留的播放会话上限，超过后淘汰最旧会话及其事件 |
| `MAX_EVENTS` | `256` 条 | `domain/vod/VodTraceRecorder` | 所有会话共享的事件环形缓冲上限，写入与快照均受限 |
| 事件字段边界 | 归一化标识与枚举 | `domain/vod/VodTraceEvent` | 只允许阶段、站点 / 主机类别、地址族、DNS 数量、节点层级、尝试、状态码、错误与丢弃原因、耗时与重定向类别 |
| 报告字段口径 | `event=` / `dropped=`；`elapsedMs=` / `durationMs=` / `会话总时长=` | `domain/vod/VodTraceRecorder`、`domain/vod/VodTraceStatus` | 生命周期、重试与成功里程碑导出 `event=`，仅淘汰/失败导出 `dropped=`；事件相对时间为 `elapsedMs`，单次操作耗时为 `durationMs`，会话总时长为最后事件时间减 `t=0` |
{#vod-trace-param-table .wide}

### 移动端 VOD 观看历史与续播

> 本表来自[移动端 VOD 观看历史与续播]({{< relref "/docs/develop/player/vod-resume-history" >}})的编码落地，归属 `domain/vod/VodWatchHistoryPolicy`、`data/vod/VodWatchHistoryRepository`、`ui/vod/VodPlaybackCoordinator` 与手机端影视视图。

| 参数 / 规则 | 当前设定值 | 归属类 | 作用说明 |
|---|---|---|---|
| 历史存储结构 | `schemaVersion = 2`；键 `vod_watch_history_v2`、`vod_watch_history_v1`、`vod_watch_history_v1_migrated` | `VodWatchHistoryPolicy`、`VodWatchHistoryRepository` | 位于 `vod_local_library_prefs`；v2 缺失且未迁移时一次性读取 v1，清空后写迁移标记阻止回迁 |
| 历史容量上限 | `100` 部作品 / 每部作品 `200` 条单集进度 | `VodWatchHistoryPolicy` | 超限按最近播放时间淘汰最旧条目，当前提交的作品与单集保留 |
| 首屏继续观看数量 | `8` 部作品（`CONTINUE_LIMIT = 8`） | `VodWatchHistoryPolicy`、`VodCatalogPaneController` | 按作品聚合去重后取最近播放的 8 部，横滑展示 |
| 进度采样周期 | `250 ms` | `ui/vod/VodPlayerActivity` | 播放页读取当前位置与时长并交给 `VodPlaybackCoordinator`，不直接写盘 |
| 历史落盘防抖 | `1000 ms` | `VodWatchHistoryPolicy.PROGRESS_DEBOUNCE_MS`、`VodPlaybackCoordinator` | 进度提交合并后延迟落盘；暂停、片尾、退出与切集立即 flush；`NOT_HYDRATED` 最多重试 2 次，间隔 `300 ms` |
| 短播保护阈值 | `5000 ms` | `VodWatchHistoryPolicy.MIN_VALID_PLAYBACK_MS` | 实际播放不足 5 秒时非完播提交不覆盖已有断点或完成态 |
| 完播判定 | 位置 `>= 95%` 或剩余 `<= 30000 ms` | `VodWatchHistoryPolicy.COMPLETION_RATIO` / `COMPLETION_REMAINING_MS` | 满足任一条件标记已看完；再次续播按已看完规则选择下一集或重播 |
| 历史行海报尺寸 | `48 x 72 dp` | `res/values/dimens.xml` | 2:3 竖版缩略图，底部贴细进度条 |
| 历史元数据回填 | 每进程每个 flightKey 最多 `1` 次；TMDB 数字 ID 与 `legacy:<id>` 归一为 `tmdb:<id>` | `VodWatchHistoryRepository`、`VodHostWiring` | 优先查快照，快照不完整再走 TMDB 详情；成功后合并到规范键并落盘，占位标题显示「加载中…」 |
{#vod-watch-history-param-table .wide}

### 手机影视继续观看横幅

> 本表登记手机影视首页继续观看 Hero 横幅的当前参数，归属 `VodContinueHeroPolicy`、`VodContinueHeroAdapter`、`VodCatalogPaneController`、`ContinueWatchingRecyclerView` 与 `res/values/dimens.xml`；机制见[移动端 VOD 观看历史与续播]({{< relref "/docs/develop/player/vod-resume-history" >}})与[点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})。数量上限 `CONTINUE_LIMIT = 8` 与短播保护 `MIN_VALID_PLAYBACK_MS = 5000 ms` 沿用上表。

| 参数 / 规则 | 当前设定值 | 归属类 / 资源 | 作用说明 |
|---|---|---|---|
| 横幅历史字段 | `backdropUrl`、`titleLogoUrl` 可空；`schemaVersion = 2` | `VodWatchHistoryEntry`、`VodWatchHistoryJson`、`VodWorkSummary`、`VodWorkDetail` | v2 向后兼容扩展，不升级 v3；播放写入时从详情 / 元数据链路透传，存量记录由 `requestMetadataBackfill()` 异步回填；快照兼容旧 8 列、第 9 列 `year` 及可选两列 |
| 横幅区段与卡片高度 | `vod_continue_section_height = 206 dp`；`vod_continue_hero_card_height = 162 dp`；列表顶部固定间距 `8 dp` | `res/values/dimens.xml`、`VodCatalogPaneController`、`item_vod_catalog_page.xml` | 区段含标题栏与横幅；`vodContinueContainer` 使用 `layout_scrollFlags="scroll"` 随列表滚出，Tab 行无 scroll flag 自动吸顶；列表顶部间距固定，AppBar 偏移与 Hero 显隐不再改写 |
| 横幅卡片圆角与描边 | 圆角 `22 dp`；描边 `1 dp` / `#24FFFFFF`（`cb_vod_hero_outline`） | `ShapeAppearanceLiveTvVodContinueHero`、`bg_vod_continue_hero_border.xml`、`res/values/dimens.xml` | 独立 `ShapeAppearanceModel` 显式指定，不依赖 Material3 主题属性；不修改全局 `Theme.LiveTv.Mobile` |
| 小卡宽度参数 | `smallItemSizeMin = 44 dp`、`smallItemSizeMax = 54 dp` | `VodCatalogPaneController`、`HeroCarouselStrategy` | 通过 `CarouselStrategy.setSmallItemSizeMin/Max` 约束右侧预告卡宽度 |
| 兜底小竖海报 | `48 x 72 dp`；圆角 `stage_radius_sm`（`10 dp`）；`marginEnd = 16 dp` | `item_vod_continue_hero_card.xml`、`res/values/dimens.xml`、`ShapeAppearanceLiveTvVodContinuePoster` | 仅兜底底图模式显示；2:3 竖版清晰海报，位于横幅右侧 |
| 标题 Logo 与回退片名 | Logo `maxWidth = 220 dp`、`maxHeight = 60 dp`；回退片名 `20 sp` 粗体白字 | `item_vod_continue_hero_card.xml`、`res/values/dimens.xml` | `adjustViewBounds = true`、`fitStart`、左对齐；Logo 缺失或加载失败时回退片名 |
| 元数据胶囊 | 胶囊 `11 sp`；内边距水平 `7 dp` / 垂直 `2 dp`；上边距 `6 dp`；`maxWidth = 240 dp` | `item_vod_continue_hero_card.xml`、`res/values/dimens.xml`、`bg_vod_continue_hero_meta_pill.xml` | 低透明度背景 `cb_vod_hero_meta_bg`（`#33000000`）、`stage_radius_pill`；`tnum`；背景保持次级信息权重 |
| 内容内边距与进度条 | 内容 `paddingStart = 18 dp`、`paddingBottom = 12 dp`；`paddingEnd = 14 dp`（无兜底海报）/ `76 dp`（有兜底海报）；进度条高 `3 dp`，左右 margin `8 dp`，上 margin `10 dp` | `item_vod_continue_hero_card.xml`、`res/values/dimens.xml`、`bg_vod_seek_progress.xml` | 进度条复用 `bg_vod_seek_progress`；左右安全内边距避免被 `22 dp` 圆角裁切；横版底图模式释放右侧宽度，仅兜底海报可见时避让 |
| 底部渐变暗角与压暗 | 顶部透明，`centerY = 0.35` 处 `#4D000000`，底部 `#D9000000`；兜底模式叠加 `backdrop_dim = #66000000` | `bg_vod_continue_hero_scrim.xml`、`res/values/colors.xml` | 暗角覆盖下半区域并柔和过渡，提升 Logo、白字与胶囊对比度；兜底海报模式额外压暗底图 |
| 遮罩淡出与点击阈值 | 淡出区间 `0.55f` 至 `0.82f`；主展开点击阈值 `0.75f` | `VodContinueHeroPolicy`、`VodContinueHeroAdapter` | `visibleRatio = maskRect.width() / width`；线性 alpha，并同步 `contentOverlay.translationX = maskRect.left`；`visibleRatio >= 0.75f` 续播，低于阈值先 `smoothScrollToPosition` 展开 |
| 手机门禁 | `smallestScreenWidthDp < 600` | `MobileMainActivity`、`VodCatalogPaneController` | `enableContinueWatching` 在手机窄屏为 `true`；手机横屏由 `inlineCategoryBarVisible` 动态隐藏、返回竖屏恢复；`w600dp` 平板与 TV 不启用 |
| AppBar 与 ScrollingViewBehavior | 标准 `AppBarLayout.Behavior` 直接拖拽；`ViewPager2` 绑定 `@string/appbar_scrolling_view_behavior`；列表顶部间距固定 `8 dp` | `view_mobile_vod_catalog_pane.xml`、`VodCatalogPaneController`、`ContinueWatchingRecyclerView` | 不保留 `canDrag=false`、旧纵向 relay、`appBarCollapsePx` 与动态 `paddingTop`；Hero 上下拖动由 AppBar 折叠/展开，横向手势由 Carousel 处理，Hero 位于 ViewPager2 之外不随分类横滑 |
| 横幅底图解码 | 目标尺寸上限 `640 x 360 px` | `VodContinueHeroAdapter` | 按控件尺寸桶解码并封顶，避免多张 `w1280` 位图挤占共享海报内存 LRU |
| 横幅刷新动画 | `vodContinueRecycler.supportsChangeAnimations = false` | `VodCatalogPaneController` | 消除返回刷新闪烁；历史页复用的 `VodHistoryListAdapter` 不受影响 |
| 数量与短播保护 | `CONTINUE_LIMIT = 8`；`MIN_VALID_PLAYBACK_MS = 5000 ms` | `VodWatchHistoryPolicy` | 首屏最多 8 部；短播保护沿用上表规则 |
{#vod-continue-hero-param-table .wide}

### 点播起播看门狗与诊断归因（规划中，未实现）

> 本表为起播超时边界与诊断归因的规划口径，尚未落入当前实现；机制见[点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})与[点播数据架构]({{< relref "/docs/develop/data/vod" >}})。落地后按实测校准并原地并入上表。

| 参数 / 规则 | 规划设定值 | 归属类 | 作用说明 |
|---|---|---|---|
| 首帧看门狗超时与起点 | `15000 ms`（15 秒）；自 `PlayerManager.prepareVod()` 完成后起算 | `ui/vod/VodPlaybackCoordinator` | 候选检索与解析耗时不计入该窗口；以 `onRenderedFirstFrame` 为唯一取消点，回调校验发起时捕获的会话世代 |
| `first_frame` 记账幂等 | 单会话首次 | `domain/vod/VodTraceRecorder` | 同一会话只记录一条首帧里程碑，与起播诊断缓冲的首次锁定对齐 |
| 会话结果摘要归因 | 无模糊态 | `domain/vod/VodTraceRecorder` | `quality_skip` 后成功出首帧判为 `ok`；阻断终态且无后续成功时输出真实终态错误类别 |
{#vod-startup-watchdog-param-table .wide}

### 双源元数据与 L2 渐进式加载

> 本表为[双源元数据与 L2 渐进式加载]({{< relref "/docs/develop/data/vod-metadata-dual-source" >}})的当前实现参数；代码常量与阈值变更时同步更新本表。

| 参数项 | 当前设定值 | 归属类 | 作用说明 |
|---|---|---|---|
| TMDB 元数据请求超时 | `15000 ms`；超时或网络不可用时额外重试 `1` 次 | `TmdbMetadataClient` | `append_to_response` 聚合查询保持不变；不进行后台定时轮询 |
| 豆瓣传输模式 | `off`（默认）/ `direct` / `proxy`；旧配置按 `douban_proxy_enabled && 合法代理地址` 迁移为 `PROXY`，否则 `OFF` | `VodMetadataConfigStore`、`RoutingDoubanTransport`、`DoubanMetadataClient` | `OFF` 返回 `Disabled` 零网络；`DIRECT` 启用无需代理地址；`PROXY` 仅代理地址合法非空时启用；模式/Cookie/代理配置变化重置熔断器与在途表 |
| 豆瓣代理传输超时 | 搜索 `2000 ms`；详情 `3000 ms`；`/healthz` `3000 ms`；单页零自动重试 | `ProxyDoubanTransport`、`DoubanMetadataClient` | `/healthz` 独立于熔断器，不写缓存、不计失败计数 |
| 豆瓣直连传输超时 | Suggest `3000 ms`；Rexxar `3000 ms`；HTML 详情 `4000 ms`；HTML 响应体上限 `512 KB` | `DirectDoubanTransport`、`UrlConnectionDoubanHttpExecutor` | 直连禁止自动重定向，逐响应透出 `Location` 并按状态码识别反爬；风控/限流/瞬时失败不降级抓 HTML |
| 直连全局节流 | `BASE_INTERVAL_MS = 2000 ms`，抖动因子夹在 `0.8..1.2`（实际槽位 `1600..2400 ms`） | `DirectRequestPacer` | 锁内只推进 `nextAllowedAtMs`、锁外睡眠；进程内单例，与代理共用客户端并发闸门 `Semaphore(2)` 与同一 `DoubanCircuitBreaker` |
| 豆瓣并发闸门 | `Semaphore(permits = 2)` | `DoubanMetadataClient` | 限制进程内同时进行的豆瓣网络请求数；同键请求走单飞 |
| 元数据缓存分池配额 | 目录池 `64` 条；TMDB 详情池 `128` 条；豆瓣详情池 `384` 条；旧键兼容池 `maxEntries = 128` | `VodMetadataDiskCache` | 文件头 `VODMETA2`，兼容读取 `VODMETA1` 与旧 `meta_*.cache`；每池独立锁与 LRU，禁止跨池嵌套加锁；禁止落盘 `metadata:merged` |
| 元数据缓存 LRU 刷新阈值 | `DEFAULT_LRU_TOUCH_THRESHOLD_MS = 24 小时` | `VodMetadataDiskCache` | 读命中仅在距上次修改达到阈值时刷新 `lastModified`；`0` 表示每次读取都刷新；`put` 触发的 trim 仅扫描当前池 |
| 豆瓣详情外部 maxAge | 钳位 `[1 小时, 30 天]` | `VodMetadataDiskCache` | 由 `DoubanGatewayResult.Success.cacheMaxAgeSec` 传入并按条目保存 |
| 豆瓣映射索引 | `vod_douban_links.json`，`2000` 条 LRU，`schemaVersion = 1` | `DoubanLinkIndex` | 独立于 `filesDir/vod_metadata/`；缓存清理不删除；记录 `DoubanLinkStatus`、`tmdbFingerprint` 与 `matcherVersion` |
| 豆瓣映射索引合并写 | 常规写入 `600 ms` 防抖合并；`clear()` 与手动覆盖立即同步；`flush()` 同步落盘 | `DoubanLinkIndex` | `stateLock` 与 `ioLock` 分离且不嵌套；`version` / `lastWrittenVersion` 防止旧快照覆盖新快照；`lookup` 淘汰仅调度异步写 |
| 设置配置备份白名单 | `schemaVersion = 1`；15 项（8 项 `playerUi` + 7 项 `vodMetadata`） | `SettingsBackupCodec` | `vodMetadata` 含 `tmdb_read_access_token`、`tmdb_custom_api_base_url`、`tmdb_custom_image_base_url`、`douban_proxy_base_url`、`douban_proxy_enabled`、`douban_proxy_token`、`douban_transport_mode`；两个 Token 同策略处理，只进入用户确认的备份；`douban_direct_cookie` 永不导出/导入/进入预览 |
| 系统自动备份与迁移排除 | `allowBackup="false"`；`fullBackupContent="false"`；`dataExtractionRules` 在 `cloud-backup` 与 `device-transfer` 均排除 `root`、`file`、`database`、`sharedpref`、`external` 全量域 | `AndroidManifest`、`res/xml/data_extraction_rules.xml` | 三个敏感偏好（`vod_metadata_config_prefs`、`vod_douban_breaker_prefs`、`livetv_mgtv`）与 `app_webview/` 不随系统备份或 Android 12+ 换机迁移带出；用户显式设置导出仍走 `SettingsBackupCodec` 的 SAF 流程 |
| 豆瓣离线映射文件 | `LVDM` v1；16 字节头 + 每条 8 字节记录（`key = (typeBit << 30) \| (tmdbId & 0x3FFFFFFF)`，`value = uint32 doubanId`） | `DoubanOfflineIdMap`、`scripts/build_douban_offline_map.py` | 位于 `filesDir/vod_metadata/douban_tmdb_map.bin`；按 key 严格升序二分查找，零 SQLite、零 `MappedByteBuffer`；缺失/损坏静默返回 `null` |
| 离线映射更新校验 | manifest HTTPS；重定向最多 `3` 跳且仅 `https -> https`；`.bin.gz` 上限 `5 MB`；解压 raw 上限 `16 MB`；`gzip_sha256` 与 `raw_sha256` 双 SHA-256 | `DoubanOfflineMapUpdater` | 仅设置页手动触发，启动/后台不自动下载；`AlreadyUpToDate`（`builtAtSec <=` 本地且条数相同）短路不下载；任意失败清理临时文件并保留本地既有有效 `.bin` |
| 映射 TTL | `MANUAL` 永久；`LINKED` Fresh 30 天 / Stale 90 天；`NOT_FOUND` 新片 48 小时 / 老片 14 天；`AMBIGUOUS` 14 天 | `DoubanLinkIndex` | 新片按上映 90 天内判定；`NOT_FOUND` 与 `AMBIGUOUS` 不保留 Stale |
| 负缓存写入禁令 | 超时、断网、`401`、`403`、`429`、`5xx`、解析错误、熔断短路与取消均不写 | `DoubanMetadataClient` | 只允许在匹配器明确给出 `NOT_FOUND` / `AMBIGUOUS` 时写入负缓存 |
| 豆瓣熔断退避 | `OPEN_TRANSIENT` 30 秒 → 2 分钟 → 5 分钟；`OPEN_RATE_LIMITED` 2 分钟 → 10 分钟 → 30 分钟 → 60 分钟；`OPEN_BLOCKED` 15 分钟 → 60 分钟 → 4 小时 → 12 小时 | `DoubanCircuitBreaker` | 阶梯叠加 `0.85..1.15` 抖动；429 与 `Retry-After` 取较大值；`OPEN_RATE_LIMITED` 与 `OPEN_BLOCKED` 持久化 |
| 熔断触发阈值 | 2 分钟内超时或 `5xx` 达 3 次；单次 `429`；单次 `Blocked`；连续 3 次解析失败 | `DoubanCircuitBreaker` | `NotFound` 与 `InvalidRequest` 不熔断；`AuthError` 锁配置鉴权失败；配置变更立即重置；`HALF_OPEN` 所有路径共用 `AtomicBoolean` 单探针 |
| L1 本地缓存叠加 | 内存 LRU `384` 条、本地缓存 TTL `5 分钟`；只读 `DoubanLinkIndex` 与豆瓣详情池；Fresh / Stale 均展示；零网络请求 | `VodCatalogDoubanCacheOverlay` | 仅叠加豆瓣中文标题与独立评分，保留 TMDB 海报、背景图与 TMDB 评分；豆瓣详情池写入、删除、trim、clear 时于锁外回调精确失效或全清 LRU |
| L2 性能门槛 | 本地缓存命中 `detail_text_ms` P95 不超过 `150 ms`；携带 L1 摘要进入 L2 不超过 `200 ms` | `VodDetailActivity`、`VodNavPerf` | 阶段二与阶段三回包不得用全屏加载遮挡已展示字段 |
{#vod-metadata-dual-source-param-table .wide}

### 播放性能监测与 Debug 工具（仅 Debug 包）

> 本表参数来自[播放性能监测与 Debug 工具设计]({{< relref "/docs/develop/player/playback-perf-debug" >}})的编码落地，仅 Debug 包生效；Release 包桥接恒为 `NONE`、无 HUD、无日志环形缓冲，零调试残留。

| 参数常量 | 当前设定值 | 归属类 | 作用说明 |
|---|---|---|---|
| `renderIntervalMs` | `250 ms` | `debug/perfbridge/PerfDebugHud` | HUD 快照刷新最小间隔，按周期节流而非逐帧重绘 |
| `maxRecentLines` | `200` 行 | `debug/logging/LogcatLogSink` | 会话日志环形缓冲上限，仅内存、不落盘，供 Debug 显式导出 |
| 故障注入计划 | `NONE` / `HTTP_403` / `HTTP_429` / `TIMEOUT` / `EMPTY_EPG` | `domain/perf/PerfFaultPlan` | Debug 菜单项切换，仅当前会话有效，进程重启回到 `NONE` |
| HUD 默认状态 | 冷启动关闭、不持久化 | `debug/perfbridge/DebugPerfBridge` | 调试态不带入下一轮，需菜单显式开启 |
{#perf-debug-param-table .wide}

### 弹幕规划默认阈值与缓存参数（规划中，未实现）

> 本表为[点播弹幕系统设计]({{< relref "/docs/develop/ui/danmaku" >}})的规划数值基线，全部条款尚未实现；审核前仅以测试 Fixture 验证本地存储、状态机与渲染内核，不发起正式接口请求。编码落地后按实测校准并原地更新本表，不另建数值口径。

| 参数项 | 规划设定值 | 归属类 | 作用说明 |
|---|---|---|---|
| 历史绑定版本保留 | 完整保留，不设条数上限 | `DanmakuAssociationStore` | 每个绑定版本独立持有一份最小结构化证据快照；`USER` 确认来源优先级最高，不被失败与过期清除，自动算法绝不覆盖 |
| 单集弹幕设置 | `enabledOverride` 按 `contentId`；`timeOffsetMs` 按 `contentId` 加当前播放源 / 视频版本，无偏移为 `0 ms` | `DanmakuSettingsStore`、`DanmakuOverlayView` | 换源自动复用剧集绑定关系与 `enabledOverride`；`timeOffsetMs` 绑定到具体 `sourceId` 与上游 `episodeId`，不随换源无条件复用 |
| 时间权威 | Media3 `currentPosition` 为唯一权威 | `DanmakuOverlayView` | 由 `Player.Listener` 读取并驱动每帧位置计算；单调时钟插值仅作为真机性能验证出现抖动时的可选优化，不设基线周期 |
| 轨道缓存 TTL | `7 天` | `DanmakuTrackCache` | 按 `dandanplay:{episodeId}:v{parserVersion}` 归属远端剧集，数据新鲜度按远端获取时间与 TTL 判定，与解析格式版本 `parserVersion` 正交；过期对应本地缓存 `EXPIRED`，不失效已有绑定版本 |
| 轨道缓存磁盘容量上限 | `64 MB`，LRU 淘汰至 `80%` | `DanmakuTrackCache` | 对齐海报磁盘缓存水位；原子替换写入，正在播放、下载与写入中的轨道不可清理，临时文件写入完成前不可读，绑定解除后下载完成仍允许安全写入 |
| 离屏 `Bitmap` 内存缓存 | `256` 条，有界 LRU | `DanmakuOverlayView` | 对齐海报内存水位；无活动弹幕时停止 `Choreographer` 帧回调并释放离屏缓存 |
| 底部字幕安全带 | `18%` 视口高度 | `DanmakuOverlayView` | 对齐 `cb_scrim_bottom_max_fraction` 上限，底部安全带内不排布弹幕，避免遮挡内嵌字幕 |
| 在途请求去重 | `InFlightRequests`，按远端缓存键去重 | `InFlightRequests` | 仅进程内存态，防止并发切集或换源重复拉取同一远端弹幕轨道 |
| 正式接口门禁 | 不硬编码 `AppSecret` | 审核门禁 | 官方应用审核与客户端凭据安全方案闭环前不发起正式接口请求，避免审核阻塞 |
{#danmaku-param-table .wide}

### 手机默认首页

> 本表为[点播界面与交互]({{< relref "/docs/develop/ui/vod-interaction" >}})默认首页的数值与键名基线；默认首页本体已实现，仅「设置备份白名单 12 项」保留为待设置备份合入后单独补齐的规划项。

| 参数项 | 规划设定值 | 归属类 | 作用说明 |
|---|---|---|---|
| 默认首页偏好键 | `default_home_page`，取值 `live`（默认）/ `vod` | `PlayerUiPreferences` / `PlayerUiPreferenceStore` | 持久化于 `livetv_mobile_ui`；未知或非法值安全回退 `live`；枚举 `DefaultHomePage` 为 `LIVE -> "live"`、`VOD -> "vod"` |
| 有效默认页 | 仅偏好为 `vod` 且 `vodEnabled == true` 时为 `vod`，其余为 `live` | `MobileHomePagePolicy` | TMDB 未配置导致 `vodEnabled == false` 时冷启动静默回退直播，不清空或覆盖底层已存偏好 |
| 初始页优先级 | 显式起始页 Intent > `savedInstanceState` 恢复页 > 有效默认页 | `MobileHomePagePolicy` | 恢复页或显式页指向影视但门禁关闭时同样回退直播；修改设置返回首页不强行切离当前 Tab；旋转与进程恢复保持原 Tab |
| 首页返回动作 | `SWITCH_TO_LIVE` / `SWITCH_TO_VOD` / `EXIT` | `MobileHomePagePolicy` | 非有效默认首页按返回切回有效默认首页，有效默认首页按返回放行退出应用 |
| 设置备份白名单（默认首页键待补齐） | 当前 15 项：`playerUi` 8 项 + `vodMetadata` 7 项；`schemaVersion = 1` | `SettingsBackupCodec` | 默认首页键仍为待补项；导入缺少新键的旧备份不报错、不覆盖现有值，`applicableCount` 只统计实际命中的有效键；当前代码为 15 项，`douban_direct_cookie` 永不进入备份 |
| 设置页门禁态 | `VodMetadataConfigStore.isConfigured() == false` 时置灰不可点击，副标题「需先配置 TMDB 数据源」 | `MobileSettingsActivity` / `VodMetadataConfigStore` | 保留底层存储值不清空；数据源保存、清除与备份导入完成后由 `summaryRefreshers` 刷新摘要与可用态 |
{#mobile-home-page-param-table .wide}

## 存储边界

各类数据的进程内存态、磁盘落点、归属类与“进程重启后是否保留”统一收在[数据架构的存储边界总表]({{< relref "/docs/develop/data#storage-boundary-table" >}})，本页不再重复，只保留纯数值常量与版本基线。
