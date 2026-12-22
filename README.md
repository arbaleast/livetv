# LiveTV

面向 **Android TV** 与 **Android 手机 / 平板** 的开源双端媒体播放器客户端，基于单 `app` 模块与纯原生技术栈构建（无 DI 框架、无数据库、无第三方网络或 UI 重型依赖）。

仓库地址：<https://github.com/arbaleast/livetv> · 最新版本发布：[GitHub Releases](https://github.com/arbaleast/livetv/releases)

---

## 界面预览

| 手机竖屏首页 | 手机横屏双栏（继续观看 + 频道墙） |
| :---: | :---: |
| <img src="docs/static/images/home-portrait.png" alt="手机竖屏首页" width="220" /> | <img src="docs/static/images/home-landscape.png" alt="手机横屏双栏首页" width="480" /> |

| 播放页控制浮层（超分 / 画面比例 / 信息 / 画中画） |
| :---: |
| <img src="docs/static/images/player-overlay.jpg" alt="播放页控制浮层" width="640" /> |

---

## 核心特性

- **双端自适应入口**（`MainActivity`）：自动识别设备形态，Android TV 进入 Leanback 横向浏览界面，手机与平板进入暗黑影院风触控首页（竖屏网格 / 横屏双栏“继续观看 + 频道墙”）。
- **双源频道目录**：整合 **CCTV 静态目录**（元数据）与 **MGTV 频道目录**（公开目录与播放地址解析），由分槽协调器合并写入全局快照。
- **双端原生 Media3 播放器（CCTV 1–17 / MGTV）**：
  - 支持 HLS 直播流播放、CCTV 1–17 原生播放管线、亮度 / 音量手势、画中画（PiP）、横竖屏切换与选台抽屉；
  - 支持 **央视电子节目单（EPG）**，双端实时展示正在播与下一档节目及进度时间轴，手机端点击“节目单 ›”可滑出右侧今日完整节目单抽屉；
  - 集成 **Anime4K v4 CNN（2x / 4x）OpenGL 实时超分辨率**（`media3-effect`），支持“超分关 / AI 超分 / AI 强力”三档切换；
  - 集成 **端侧离线语音关键词（KWS）广告自动静音** 与 **Stats for Nerds 视频信息悬浮面板**（实时展示编码、分辨率、帧率、码率、丢帧与超分状态）；
  - 失败时按每源 2 次退避重试（`1500 ms / 3000 ms`）并自动切换备用源；遇到 HTTP `401 / 403 / 429` 跳过退避立即切源。
- **手机端 CCTV 隔离网页容器（`webplayer/`，4K 轮播与失效兜底）**：
  - 在独立 `WebView` 容器内承载 CCTV-4K 点播轮播池，并在原生通道异常时自动接管兜底，提供两阶段纯净视口聚焦与原控切换；
  - 精确拦截外围资源（P2P、埋点与非播放资源），配合核心播放器脚本 / WASM 进程内 16 MB LRU 缓存；
  - 支持 **1-Slot 频次 / 跳转习惯概率预热** 与 **上一台保活回切（2 s TTL）**，跨引擎切换采用 `PixelCopy` 尾帧交接消除黑屏。
- **手机端高频体验细节**：支持实时内联搜索（滑动自动收起软键盘）、本地收藏、空态 / 断网重试按钮与防连点保护。

---

## 技术栈

| 组成 | 选型 | 版本 |
|---|---|---|
| 语言 | Kotlin | `1.9.24` |
| 播放器与特效 | AndroidX Media3（`exoplayer` / `ui` / `exoplayer-hls` / `effect`） | `1.4.1` |
| 端侧语音唤醒 | sherpa-onnx（本地 AAR，离线中文广告关键词静音） | `2.0.3` |
| TV UI 框架 | AndroidX Leanback | `1.0.0` |
| 视图绑定 | ViewBinding | — |
| 构建工具 | Android Gradle Plugin / Gradle Wrapper | `8.5.2` / `8.7` |
| SDK | `compileSdk` / `targetSdk` / `minSdk` | `34` / `34` / `28` |

异步与网络仅使用 JDK `HttpURLConnection`、`ExecutorService` 与主线程 `Handler`，详见[代码地图与分层架构](docs/content/docs/develop/architecture.md)。

---

## 环境要求

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 17 | `app/build.gradle.kts` 使用 `jvmTarget = "17"` |
| Android SDK Platform | `android-34` | 与 `compileSdk` 一致 |
| Android SDK Build-Tools | `34.0.0` | |
| Android SDK Platform-Tools | 任意近期版本 | 真机调试需要 `adb` |
| Gradle | Wrapper 提供（`8.7`） | 禁止使用全局 `gradle` 命令 |

本机 SDK 路径通过 `local.properties` 的 `sdk.dir` 指定（不入库，模板见 `local.properties.example`）。

---

## 构建、测试与发布

所有 Gradle 命令均需附加 `--console=plain --no-daemon`。从零配置环境见[第一次构建与运行](docs/content/docs/develop/quickstart.md)，完整命令表见[构建、调试与日志命令速查](docs/content/docs/reference/commands.md)，测试分层见[测试体系与真机回归](docs/content/docs/develop/testing/_index.md)。

快速入口（交付前全量校验）：

```bash
./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon
```

- 纯 JVM 单测共 79 个测试类、639 个用例，无需模拟器；Debug APK 产物位于 `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`。

### Release 签名与自动发版

- **本地签名构建**：复制 `keystore.properties.example` 为 `keystore.properties` 并配置 Keystore 路径与密码（均已加入 `.gitignore`，严禁入库），运行 `./gradlew assembleRelease --console=plain --no-daemon`，产物为 `app/build/outputs/apk/release/app-arm64-v8a-release.apk`。
- **GitHub Actions 自动发版**：在仓库 `Settings -> Secrets and variables -> Actions` 配置 `RELEASE_KEYSTORE_BASE64`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 后，推送 `v*` 标签（如 `git tag -a v1.0.3 -m "..." && git push origin v1.0.3`）即可通过 [.github/workflows/release.yml](.github/workflows/release.yml) 自动执行 Lint、单测、签名构建、验签并发布至 GitHub Releases。

### 真机安装

```bash
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb shell am start -n com.livetv.android/.MainActivity
```

---

## 目录结构

```text
app/src/main/java/com/livetv/android/
├── LiveTvApplication.kt            # 全局单例：频道目录 / 协调器 / 播放源解析
├── MainActivity.kt                 # 入口分流：TV 走 Leanback，触控设备走 ui/mobile
├── data/
│   ├── cctv/                       # CCTV 静态目录加载与协调器
│   └── mgtv/                       # MGTV 公开目录抓取、签名与播放地址解析
├── domain/                         # 纯 Kotlin 领域模型、频道快照仓库与流解析抽象
├── media/                          # Anime4K CNN 超分 GLSL 特效、ScopedHeaderDataSource、错误策略
├── player/                         # 播放状态机与策略层（PlayerManager 之外均为纯 Kotlin）
├── util/                           # 设备形态判定、超分档位策略、手势与按键策略
├── webplayer/                      # 手机端 CCTV 隔离 WebView 播放器、静态资源缓存与预热池
└── ui/
    ├── MainBrowseFragment.kt       # Android TV Leanback 浏览页
    ├── player/                     # 原生播放页共享宿主：ViewBinding / PlayerManager 生命周期 / 切台 / 跨引擎切换
    ├── tv/                         # TV 端播放页：遥控器按键表、焦点恢复、控制条与频道抽屉
    ├── mobile/                     # 手机/平板首页与原生播放页（触控浮层 / 手势 / PiP）与加载过渡遮罩
    └── shared/                     # 跨端共用件（UI 偏好、转场与 PiP 策略、频道抽屉模型/适配器）+ 手机/webplayer 专用件（转场辅助、分类策略）
```

---

## 文档索引

完整文档站入口见 [LiveTV 文档站](https://arbaleast.github.io/livetv/)（总览见 [`/docs/`](https://arbaleast.github.io/livetv/docs/)），遵循 [ruanyf/document-style-guide](https://github.com/ruanyf/document-style-guide) 文档体系划分：

**简介与入门篇（`docs/content/docs/` & `guide/`）**

| 文档 | 内容 |
|---|---|
| [产品简介](docs/content/docs/introduction.md) | LiveTV 定位、双端频道支持差异、增强能力与已知限制 |
| [环境准备](docs/content/docs/guide/prerequisite.md) | Android 9+ 与 64 位兼容性检查、网络与权限前置条件 |
| [安装指南](docs/content/docs/guide/installation.md) | 签名 APK 下载、双端安装步骤与首次启动验证 |
| [设置与播放选项](docs/content/docs/guide/configuration.md) | 播放浮层开关、AI 超分、广告静音、画面比例与本地收藏 |
| [在 Android TV 上观看](docs/content/docs/guide/tv.md) | 遥控器按键速查、0.3 秒连按防抖切台与选台栏操作 |
| [在手机与平板上观看](docs/content/docs/guide/mobile.md) | 触控首页搜索与收藏、亮度音量手势、画中画与三档超分 |

**进阶篇（`develop/`）与参考手册（`reference/`）**

| 文档 | 内容 |
|---|---|
| [第一次构建与运行](docs/content/docs/develop/quickstart.md) | JDK 17 与 SDK 34 配置、首次编译与真机安装排障 |
| [代码地图与分层架构](docs/content/docs/develop/architecture.md) | 包结构目录树、单向依赖红线与跨层装配 |
| [数据架构：结构、处理与存储](docs/content/docs/develop/data/_index.md) | 全项目数据结构、抓取解析与进程内存 / 磁盘存储边界总表 |
| [MGTV 签名选源与会话刷新](docs/content/docs/develop/data/mgtv-source.md) | 本地 MD5 签名、白盒选源与会话缓存刷新 |
| [央视鉴权与直连](docs/content/docs/develop/data/cctv-auth.md) | CCTV DN 鉴权协议与直连结论 |
| [央视节目单数据链路](docs/content/docs/develop/data/cctv-epg.md) | EPG 抓取、解析、时区与缓存链路 |
| [Media3 播控管线](docs/content/docs/develop/player/media3-pipeline.md) | 302 逐跳清头、Anime4K 超分与端侧 KWS 广告静音 |
| [央视流本地解密](docs/content/docs/develop/player/stream-decrypt.md) | 直播分片载荷解密方案与参数索引 |
| [央视网页兜底与跨引擎切换](docs/content/docs/develop/player/webview-fallback.md) | 隔离 WebView 引擎闭环与预热保活 |
| [双端界面、按键拦截与画中画](docs/content/docs/develop/ui/routing-and-input.md) | 设备分流、Leanback 焦点记忆、`dispatchKeyEvent` 拦截与画中画门禁 |
| [测试体系与真机回归](docs/content/docs/develop/testing/_index.md) | 纯 JVM 单测全景、6 组源码守卫测试与强制真机回归清单 |
| [构建、调试与日志命令速查](docs/content/docs/reference/commands.md) | Gradle 任务、Intent Extra 契约与 `LTV.*` 分模块日志抓取命令 |
| [版本基线、运行参数与存储边界](docs/content/docs/reference/parameters.md) | 工具链版本、重试 / 预热 / 防抖 / 缓存时间阈值与持久化对照表 |
| [设计与路线图](docs/content/docs/develop/roadmap.md) | 五项核心架构取舍、已放弃方案定论、当前收敛重心与后续演进方向 |
| [AGENTS.md](AGENTS.md) | 开发红线、构建规范与按需阅读路由 |

**附录（`docs/content/docs/appendix/`）**

| 文档 | 内容 |
|---|---|
| [术语表](docs/content/docs/appendix/glossary.md) | 项目专有工程术语的白话释义 |
| [故障处理](docs/content/docs/appendix/troubleshooting.md) | 安装报错、黑屏转圈、广告静音误判与画中画异常排查 |
| [下载与版本说明](docs/content/docs/appendix/changelog.md) | 签名 APK 兼容性要求、应用内更新与版本变更记录 |
| [反馈与免责声明](docs/content/docs/appendix/feedback.md) | 问题反馈模板、开源客户端定位、第三方服务关系与合规说明 |

**历史档案（不作为现行说明）**

| 文档 | 内容 |
|---|---|
| [CCTV 媒体管线研究归档](docs/content/docs/archive/cctv-media-pipeline.md) | 早期 VDN / JS-WASM 研究结论 |
| [MGTV 接入报告](docs/content/docs/archive/mgtv-gap-report.md) | 历史 No-Go 判断与已解除的阻断项 |

---

## 当前边界与限制

- **双端差异**：CCTV 1–17 与 MGTV 频道在手机、平板与 Android TV 双端均走原生 Media3 播放；CCTV-4K 点播轮播依赖隔离 WebView 容器，仅在手机与平板端提供。
- **尚未实现**：MGTV 频道节目单、观看历史云同步与独立设置页。
- **网络安全**：默认禁止明文 HTTP，Release 构建仅对 MGTV CDN 302 回源域名 `*.qing.mgtv.com` 放行明文；Debug 构建额外对 `127.0.0.1` 与 `localhost` 放行。
- **测试覆盖**：全部 79 个测试类（639 个用例）均为纯 JVM 单元测试，界面交互与真机播放链路通过 ADB 真机回归验证。
- **第三方服务与合规边界**：本项目仅提供开源客户端播放器软件，不运营流媒体服务、不内置播放流地址或私有凭据，实际可用性随第三方网络服务变化；详见[反馈与免责声明](docs/content/docs/appendix/feedback.md)。
