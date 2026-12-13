---
title: "环境、构建与调试手册"
linkTitle: "环境、构建与调试"
description: "面向已配好环境的开发者：日常增量构建命令、ADB 高级调试与 Activity extras、项目内部日志规范"
weight: 100
aliases: ["/docs/dev/setup"]
---

> **读者与前提**：本文面向已经装好环境、要在本仓库改代码、跑构建、用真机调试的开发者。**第一次配环境请先看[从零搭建开发环境]({{< relref "/docs/setup" >}})**，那里从装 JDK/SDK 讲到编译出第一个 APK。本文只写现状，待实现能力见[路线图]({{< relref "/docs/roadmap" >}})。动手前请先读[架构与数据流]({{< relref "/docs/architecture" >}})。
>
> 所有版本与行为均取自当前 `main` 分支的 `app/build.gradle.kts`、根 `build.gradle.kts`、`gradle/wrapper/gradle-wrapper.properties` 与源码。

## 1. 版本基线（快速参考）

| 组件 | 版本 | 现场证据 |
|---|---|---|
| JDK | 17 | `app/build.gradle.kts` 中 `sourceCompatibility/targetCompatibility = VERSION_17`、`jvmTarget = "17"` |
| Gradle | 8.7（仓库自带 Wrapper） | `gradle/wrapper/gradle-wrapper.properties` 的 `distributionUrl=...gradle-8.7-bin.zip` |
| Android Gradle Plugin | 8.5.2 | 根 `build.gradle.kts`：`id("com.android.application") version "8.5.2"` |
| Kotlin | 1.9.24 | 根 `build.gradle.kts`：`id("org.jetbrains.kotlin.android") version "1.9.24"` |
| compileSdk / minSdk / targetSdk | 34 / 28 / 34 | `app/build.gradle.kts`（`compileSdk = 34`、`minSdk = 28`、`targetSdk = 34`） |
| Media3 | 全套 1.4.1 | `app/build.gradle.kts`：`media3-exoplayer` / `media3-ui` / `media3-exoplayer-hls` / `media3-effect` |

JDK 版本不一致会在编译期直接失败；一律用仓库自带的 `./gradlew`，不要装全局 `gradle`。SDK 安装与 JDK 切换步骤见[从零搭建开发环境]({{< relref "/docs/setup" >}})，此处不再重复。

## 2. 日常 Gradle 命令

**所有 Gradle 命令都加 `--console=plain --no-daemon`**（输出纯文本、不留常驻进程，见[根 AGENTS 约定]({{< relref "/docs" >}})）。优先跑受影响的那一个任务，全量只在交付前跑。

| 目的 | 命令 | 检查什么 / 是否产出 APK |
|---|---|---|
| 编译检查（不打包） | `./gradlew compileDebugKotlin --console=plain --no-daemon` | 只编译 Kotlin 源码，检查能否通过编译；**不产出 APK** |
| 纯 JVM 单元测试 | `./gradlew testDebugUnitTest --console=plain --no-daemon` | 跑 `app/src/test` 的纯 JVM 用例；**不产出 APK**，产出测试报告；不需要模拟器 |
| Lint | `./gradlew lintDebug --console=plain --no-daemon` | 静态检查代码与资源；**不产出 APK**，产出 Lint 报告 |
| 构建 Debug APK | `./gradlew assembleDebug --console=plain --no-daemon` | 完整打包；**产出 APK**（路径见下表） |
| 交付前全量 | `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon` | 静态检查 + 单测 + 打包；产出 APK 与两类报告 |
| 清理 | `./gradlew clean --console=plain --no-daemon` | 删除 `build/` 产物；不产出 APK |

`connectedAndroidTest` 依赖真机，未接设备时不要承诺它能跑（见[测试策略]({{< relref "/docs/testing" >}})）。

产物与报告位置：

| 产物 | 路径 |
|---|---|
| Debug APK | `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk` |
| Lint 报告 | `app/build/reports/lint-results-debug.html` |
| 单测报告 | `app/build/reports/tests/testDebugUnitTest/index.html` |
| 单测 XML | `app/build/test-results/testDebugUnitTest/*.xml` |

> APK 文件名带 `arm64-v8a`：本项目 ABI 分包只 `include("arm64-v8a")` 且 `isUniversalApk = false`，产物不是 `app-debug.apk`。

调试技巧：

```bash
# 只看失败与告警，避免刷屏
./gradlew lintDebug --console=plain --no-daemon 2>&1 | grep -E "FAILURE|error:|warning:|^> Task"

# 定位单测失败原因
grep -r "<failure" app/build/test-results/testDebugUnitTest/
```

## 3. ADB 装机与启动

```bash
adb devices                                   # 确认设备已连接
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb shell am start -n com.livetv.android/.MainActivity

# 播放页必须带 extras（键名与定位顺序见下文）：未传可定位频道的 extras 时不起播，页面显示「没有可播放的频道」空态。
# TV 端
adb shell am start -n com.livetv.android/.ui.tv.TvPlayerActivity \
  --es channel_id <CHANNEL_ID> --es channel_name <CHANNEL_NAME> --es stream_url <STREAM_URL>
# 手机 / 平板端（触控）
adb shell am start -n com.livetv.android/.ui.mobile.MobileNativePlayerActivity \
  --es channel_id <CHANNEL_ID> --es channel_name <CHANNEL_NAME> --es stream_url <STREAM_URL>
```

三个播放页 Activity（`.ui.tv.TvPlayerActivity`、`.ui.mobile.MobileNativePlayerActivity`、`.webplayer.CctvWebPlayerActivity`）在 Manifest 中均为 `exported=false`，上面用 `adb shell am start` 直启依赖 ADB shell 权限；普通应用无法这样拉起。

频道定位优先级：**已保存的实例状态 `current_channel_id`（旋转或进程重建时恢复）优先于传入的 `channel_id`**；两者都没命中目录时，按非空的 `stream_url` 回退匹配（**空串会被忽略**，防止串台到空地址频道），仍未命中才用 extras 构造临时频道；连 `stream_url` 都没传才进入「没有可播放的频道」空态。

完整 Intent Extra 键值（含 CCTV 网页播放页使用的独立键）见 `{{< relref "/docs/ui-routing" >}}`，本文不展开。

应用包名：`com.livetv.android`；入口 Activity：`.MainActivity`（`LEANBACK_LAUNCHER`）。

## 4. ADB 日志抓取

### 4.1 分模块结构化日志（`LTV.*`）

业务日志统一经 `domain/logging/` 的 `LogSink` + `LogTag` 输出，由 `src/debug/` 与 `src/release/` 源集隔离实现（`LiveTvApplication.logSink`）：

- **Debug 包**：`AppLogSinkFactory.logcatSink`（`LogcatLogSink`）输出至 Logcat，默认开启全部 `LogTag`，可在运行期按模块动态增删。
- **Release 包**：`d`/`i` 为 No-Op，仅保留 `w`/`e`；`app/proguard-rules.pro` 配置 `-assumenosideeffects` 剥离残留的 `Log.v`/`Log.d`/`Log.isLoggable`。
- **脱敏约定**：URL 与重定向 `Location` 必须经 `LogSanitizer.sanitizeUrl()` 去掉 Query/Fragment，Header 经 `LogSanitizer.sanitizeHeaders()` 只输出数量与键名。

| LogTag | Logcat Tag | 覆盖模块 |
|---|---|---|
| `PLAYER` | `LTV.Player` | `PlayerManager` 会话就绪、403 重解析、解析失败 |
| `HTTP` | `LTV.Http` | `media/ScopedHeaderDataSourceFactory.kt` 3xx 跳转与 Host 过滤 |
| `MGTV` | `LTV.Mgtv` | `data/mgtv/` 目录拉取、解析耗时与源选择 |
| `CCTV_WEB` | `LTV.CctvWeb` | `webplayer/` CCTV WebView 预建连与生命周期 |
| `WEB_CACHE` | `LTV.WebCache` | `webplayer/` 静态脚本缓存命中/回源 |
| `AD_KWS` | `LTV.AdKws` | 广告静音检测与状态机 |
| `UI_TV` / `UI_MOBILE` | `LTV.UiTv` / `LTV.UiMobile` | TV / 触控端界面交互 |

### 4.2 常用 `adb logcat` 命令

```bash
# 1) 全量 LTV.* 分模块日志（先清空，再复现）
adb logcat -c && adb logcat -v time -s LTV.Player:D LTV.Http:D LTV.Mgtv:D LTV.CctvWeb:D LTV.WebCache:D LTV.AdKws:D LTV.UiTv:D LTV.UiMobile:D *:S

# 2) 仅广告静音链路
adb logcat -c && adb logcat -v time -s LTV.AdKws:D *:S

# 3) 仅 MGTV 解析与 HTTP 重定向链路
adb logcat -c && adb logcat -v time -s LTV.Mgtv:D LTV.Http:D *:S

# 4) 一次性导出到文件（不要把全量 logcat 灌进对话）
adb logcat -d -v time > .tmp/logcat.txt
grep -E "E/|W/|FATAL|AndroidRuntime" .tmp/logcat.txt | tail -200

# 5) 按进程过滤 / 崩溃栈
adb logcat --pid=$(adb shell pidof com.livetv.android) -v time
adb logcat -d -b crash -v time
```

抓日志约定：**先 `adb logcat -c` 再复现**；全量 logcat 必须落文件再用 `grep` 过滤，导出文件放 `.tmp/`（已被 `.gitignore` 排除），**不要**提交日志文件。

## 5. 项目地基（动手前必知）

- **单 `app` 模块、无 DI 框架、不拆多模块**；依赖用手动构造（见[架构与数据流]({{< relref "/docs/architecture" >}})）。
- **双端独立入口**：`MainActivity.kt` 在 `onCreate` 中按 `DeviceUtils.isTvDevice(this)` 分流——TV 设备走 Leanback 浏览页（`MainBrowseFragment`，`setContentView(R.layout.activity_main)`），触控设备 `startActivity(Intent(this, MobileMainActivity::class.java))` 进入 RecyclerView 网格首页（`ui/mobile/MobileMainActivity.kt`）。播放页共享宿主 `ui/player/NativePlayerHostActivity.kt`，TV 端 `ui/tv/TvPlayerActivity.kt`、手机端 `ui/mobile/MobileNativePlayerActivity.kt` 各自承接专属交互。
- **播放页按键拦截**在 `ui/tv/TvPlayerActivity.dispatchKeyEvent` 与 `ui/mobile/MobileNativePlayerActivity.dispatchKeyEvent`，均在 `onKeyDown` 之前——Media3 会抢先吞掉方向键；改动后必须真机回归（见[测试策略]({{< relref "/docs/testing" >}})）。
- `android.hardware.touchscreen` 声明为 `required=false`，同一份 APK 同时支持 Android TV 与手机/平板。目录与数据流见[媒体管线]({{< relref "/docs/media-pipeline" >}})。

## 6. 常见问题（日常构建 / 调试）

| 现象 | 原因 | 处理 |
|---|---|---|
| `sdkmanager` 报 `NoSuchFileException: ~/.android/cache/...` | `$HOME` 不可写 | `export ANDROID_USER_HOME=<可写目录>` 后重试 |
| Lint 报 `MissingTranslation` / `HardcodedText` | 新增硬编码文案 | 改用 `strings.xml` |
| Lint 报 `UnsafeOptInUsageError` | 用了 `@UnstableApi` 实验 API | 加 `@androidx.annotation.OptIn(UnstableApi::class)` |
| Gradle 卡住 / 内存不足 | 守护进程残留 | `--no-daemon`；必要时调 `gradle.properties` 的 `org.gradle.jvmargs` |
| 播放页空态「没有可播放的频道」 | 未传可定位频道的 extras | 按第 3 节带 `--es` extras 拉起 |

> JDK 版本、SDK 路径、依赖超时、ADB 找不到设备等**环境类**问题，见[从零搭建开发环境]({{< relref "/docs/setup" >}})第 8 步。

## 前置阅读

- [从零搭建开发环境]({{< relref "/docs/setup" >}})
- [概览]({{< relref "/docs/overview" >}})
- [架构与数据流]({{< relref "/docs/architecture" >}})

## 下一步

- [测试策略与边界]({{< relref "/docs/testing" >}})
- [能力现状与路线图]({{< relref "/docs/roadmap" >}})
- [常见问题]({{< relref "/docs/faq" >}})
