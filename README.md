# LiveTV

面向 **Android TV** 与 **Android 手机/平板** 的双端直播电视客户端，基于单 `app` 模块与纯原生技术栈构建（无 DI 框架、无数据库、无第三方网络/UI 重型依赖）。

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

- **双端自适应入口**（`MainActivity`）：自动识别设备形态，Android TV 进入 Leanback 横向浏览界面，手机/平板进入暗黑影院风触控首页（竖屏网格 / 横屏双栏「继续观看 + 频道墙」）。
- **双源频道目录**：整合 **CCTV 静态目录**（元数据）与 **MGTV 公开目录**（免签名抓取 + 播放地址解析），由分槽协调器合并写入全局快照。
- **原生 Media3 播放器（MGTV / IPTV）**：
  - 支持 HLS 直播流播放、亮度/音量手势、画中画（PiP）、横竖屏切换与选台抽屉；
  - 集成 **Anime4K v4 CNN（2x / 4x）OpenGL 实时超分辨率**（`media3-effect`），支持「超分 关 / AI 超分 / AI 强力」三档切换；
  - 集成 **Stats for Nerds 视频信息悬浮面板**（实时展示编码、分辨率、帧率、码率、丢帧与超分状态）；
  - 失败时按每源 2 次退避重试（`1500ms / 3000ms`）→ 自动切备用源；HTTP `401 / 403 / 429` 跳过退避立即切源。
- **手机端 CCTV 隔离播放器（`webplayer/`）**：
  - 在独立 `WebView` 容器内加载官方直播页（CCTV 1–17 及 4K 点播池），提供两阶段纯净视口聚焦与原控切换；
  - 精确外围资源黑名单拦截（P2P/埋点/非播放资源）+ 核心播放器脚本/WASM 进程内 LRU 缓存；
  - 支持 **1-Slot 频次/跳转习惯概率预热** 与 **上一台保活回切（2s TTL）**，实现常见切台与回切的瞬切体验。
- **手机端高频体验细节**：支持实时内联搜索（滑动自动收起软键盘）、本地收藏、空态/断网重试按钮与防连点保护。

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

所有 Gradle 命令都附加 `--console=plain --no-daemon`。从零配环境见 [第一次构建与运行](docs/content/docs/develop/quickstart.md)，完整命令表见 [构建、调试与日志命令速查](docs/content/docs/reference/commands.md)，测试分层见 [测试体系与真机回归](docs/content/docs/develop/testing.md)。

快速入口（交付前全量校验）：

```bash
./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon
```

- 纯 JVM 单测共 66 个测试类 / 508 个用例，无需模拟器；Debug APK 产物为 `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`。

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

完整文档站入口见 [LiveTV 文档站](https://arbaleast.github.io/livetv/)（总览快速开始见 [`/docs/`](https://arbaleast.github.io/livetv/docs/)），按读者任务划分为四个核心分区与公共参考页：

**使用指南（`docs/content/docs/guide/`）**

| 文档 | 内容 |
|---|---|
| [功能与平台概览](docs/content/docs/guide/overview.md) | LiveTV 定位、双端频道支持差异、增强能力与已知限制 |
| [下载与安装](docs/content/docs/guide/install.md) | 64 位兼容性检查、手机与电视安装步骤及首次启动 |
| [在 Android TV 上观看](docs/content/docs/guide/tv.md) | 遥控器按键速查、0.3 秒连按防抖切台与选台栏操作 |
| [在手机与平板上观看](docs/content/docs/guide/mobile.md) | 触控首页搜索与收藏、亮度音量手势、画中画与三档超分 |
| [常见问题与排障](docs/content/docs/guide/faq.md) | 双端差异、加载重试、广告自动静音与小窗权限排查 |

**开发指南（`docs/content/docs/develop/`）与设计规划（`docs/content/docs/design/`）**

| 文档 | 内容 |
|---|---|
| [第一次构建与运行](docs/content/docs/develop/quickstart.md) | JDK 17 与 SDK 34 配置、首次编译与真机安装排障 |
| [代码地图与分层架构](docs/content/docs/develop/architecture.md) | 包结构目录树、单向依赖红线与内存/存储边界 |
| [双源频道目录与合并](docs/content/docs/develop/catalog.md) | CCTV 静态名录与 MGTV 在线目录的分槽异步容错合并 |
| [MGTV 原生播放、超分与广告静音](docs/content/docs/develop/mgtv-player.md) | 本地 MD5 签名、白盒选源、302 逐跳清头、Anime4K 超分与端侧 KWS 静音 |
| [CCTV 网页播放与跨引擎切换](docs/content/docs/develop/cctv-webplayer.md) | 隔离 WebView、16 MB 脚本缓存、1-Slot 预热、2 秒保活与尾帧交接 |
| [双端界面、按键拦截与画中画](docs/content/docs/develop/ui-routing.md) | 设备分流、Leanback 焦点记忆、`dispatchKeyEvent` 拦截与画中画门禁 |
| [测试体系与真机回归](docs/content/docs/develop/testing.md) | 纯 JVM 单测全景、5 道源码守卫测试与强制真机回归清单 |
| [核心架构取舍与已放弃方案](docs/content/docs/design/decisions.md) | 六项核心架构决策与已放弃历史方案定论 |
| [双端能力矩阵与路线图](docs/content/docs/design/roadmap.md) | 双端能力支持对照矩阵、当前收敛重心与后续演进方向 |
| [AGENTS.md](AGENTS.md) | 开发红线、构建规范与按需阅读路由 |

**参考手册（`docs/content/docs/reference/`）与公共页**

| 文档 | 内容 |
|---|---|
| [构建、调试与日志命令速查](docs/content/docs/reference/commands.md) | Gradle 任务、Intent Extra 契约与 `LTV.*` 分模块日志抓取命令 |
| [版本基线、运行参数与存储边界](docs/content/docs/reference/parameters.md) | 工具链版本、重试/预热/防抖/缓存时间阈值与持久化对照表 |
| [下载与版本说明](docs/content/docs/release.md) | 官方 APK 兼容性要求、应用内更新与版本变更记录 |
| [术语表](docs/content/docs/glossary.md) | 项目专有工程术语的大白话释义 |
| [关于与免责声明](docs/content/docs/about.md) | 开源客户端原型定位与合规边界说明 |

**历史档案（不作为现行说明）**

| 文档 | 内容 |
|---|---|
| [CCTV 媒体管线研究归档](docs/content/docs/archive/cctv-media-pipeline.md) | 早期 VDN / JS-WASM 研究结论 |
| [MGTV 接入报告](docs/content/docs/archive/mgtv-gap-report.md) | 历史 No-Go 判断与已解除的阻断项 |

---

## 当前边界与限制

- **双端差异**：Android TV 端保持原生 Leanback + ExoPlayer，暂不支持 CCTV WebView 播放；CCTV 1–17 仅在手机/平板端播放。
- **尚未实现**：EPG 节目单、云端同步历史与独立设置页。
- **网络安全**：默认禁止明文 HTTP，Release 仅对 MGTV CDN 302 回源域名 `*.qing.mgtv.com` 放行明文；`debug` 构建额外对 `127.0.0.1` / `localhost` 放行。
- **测试覆盖**：全部 66 个测试类（508 个用例）为纯 JVM 单元测试，UI 与真机播放链路通过真机 ADB 回归验证。
