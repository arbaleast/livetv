---
title: "DEVELOPMENT — 环境、构建与调试"
linkTitle: "环境、构建与调试"
weight: 10
---

## 1. 环境要求

| 组件 | 版本 | 校验命令 |
|---|---|---|
| JDK | **17**（AGP 8.5 硬性要求） | `java -version` |
| Android SDK Platform | **android-34** | `sdkmanager --list_installed` |
| Android SDK Build-Tools | **34.0.0** | 同上 |
| Platform-Tools | 任意近期版本（仅真机调试需要 `adb`） | `adb version` |
| Gradle | 用仓库自带 Wrapper（8.7），**不要**装全局 gradle | `./gradlew --version` |

`app/build.gradle.kts` 里 `sourceCompatibility/targetCompatibility = VERSION_17`、`jvmTarget = "17"`，
JDK 版本不一致会在编译期直接失败。

## 2. 准备 Android SDK

三种方式任选其一：

1. **脚本（无 Android Studio 时）**：

   ```bash
   chmod +x scripts/install-android-sdk.sh
   ./scripts/install-android-sdk.sh "$(pwd)"    # 安装 SDK 并写 local.properties
   ```

   脚本用 F-Droid 版 `sdkmanager`（pip 包）从 `dl.google.com` 下载
   `platform-tools` / `platforms;android-34` / `build-tools;34.0.0`，**需要能访问 dl.google.com**。

2. **Android Studio**：SDK Manager 勾选 Platform 34 + Build-Tools 34.0.0。

3. **已有 SDK**：直接写 `local.properties`：

   ```properties
   sdk.dir=/path/to/Android/Sdk
   ```

> `local.properties` 已被 `.gitignore` 排除，**永远不要提交**；模板见 `local.properties.example`。
> 也可用环境变量 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 代替（此时可不写 `local.properties`）。

## 3. 常用 Gradle 命令

**所有命令都加 `--console=plain --no-daemon`**（进度条会刷屏污染 Agent 上下文，见 `AGENTS.md`）。

| 目的 | 命令 |
|---|---|
| 编译检查（不打包） | `./gradlew compileDebugKotlin --console=plain --no-daemon` |
| 单元测试（纯 JVM） | `./gradlew testDebugUnitTest --console=plain --no-daemon` |
| Lint | `./gradlew lintDebug --console=plain --no-daemon` |
| 构建 Debug APK | `./gradlew assembleDebug --console=plain --no-daemon` |
| 交付前全量 | `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon` |
| 清理 | `./gradlew clean --console=plain --no-daemon` |

产物与报告位置：

| 产物 | 路径 |
|---|---|
| Debug APK | `app/build/outputs/apk/debug/app-debug.apk` |
| Lint 报告 | `app/build/reports/lint-results-debug.html` |
| 单测报告 | `app/build/reports/tests/testDebugUnitTest/index.html` |
| 单测 XML | `app/build/test-results/testDebugUnitTest/*.xml` |

调试技巧：

```bash
# 只看失败与告警，避免刷屏
./gradlew lintDebug --console=plain --no-daemon 2>&1 | grep -E "FAILURE|error:|warning:|^> Task" 

# 定位单测失败原因
grep -r "<failure" app/build/test-results/testDebugUnitTest/
```

## 4. 安装与运行

```bash
adb devices                                   # 确认设备已连接
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.livetv.android/.MainActivity

# 播放页必须带 extras：未传可定位频道的 extras 时不会起播，页面只显示「没有可播放的频道」空态
# （早期单一播放页版本是直接 finish，现在不会自动退出）
# TV 端
adb shell am start -n com.livetv.android/.ui.tv.TvPlayerActivity \
  --es channel_id <CHANNEL_ID> --es channel_name <CHANNEL_NAME> --es stream_url <STREAM_URL>
# 手机 / 平板端（触控）
adb shell am start -n com.livetv.android/.ui.mobile.MobileNativePlayerActivity \
  --es channel_id <CHANNEL_ID> --es channel_name <CHANNEL_NAME> --es stream_url <STREAM_URL>
```

extras 键名取自 `NativePlayerHostActivity.EXTRA_CHANNEL_ID` / `EXTRA_CHANNEL_NAME` / `EXTRA_STREAM_URL`
（字面值 `channel_id` / `channel_name` / `stream_url`）；定位顺序是 `channel_id` → `stream_url` 匹配目录，
都未命中时用 extras 构造临时频道；连 `stream_url` 都没传才进入「没有可播放的频道」空态。

应用包名：`com.livetv.android`；入口 Activity：`.MainActivity`（`LEANBACK_LAUNCHER`）。

## 5. ADB 日志抓取规范

### 5.1 分模块结构化日志（`LTV.*`）

应用内业务日志统一通过 `domain/logging/` 下的 `LogSink` + `LogTag` 输出，由 `src/debug/` 与 `src/release/` 源集隔离实现：

- **Debug 包（`app-debug`）**：使用 `AppLogSinkFactory.logcatSink`（`LogcatLogSink`）输出至 Logcat，默认开启全部 `LogTag`；可通过 `AppLogSinkFactory.logcatSink.enabledTags` 在运行期按模块动态增删。
- **Release 包（`app-release`）**：`d`/`i` 为纯空实现（No-Op），仅保留 `w`/`e`；同时 `app/proguard-rules.pro` 配置了 `-assumenosideeffects` 剥离残留的 `Log.v`/`Log.d`/`Log.isLoggable`。
- **脱敏约定**：所有 URL 与重定向 `Location` 必须经 `LogSanitizer.sanitizeUrl()` 剥离 Query 与 Fragment（仅保留 `scheme://host[:port]/path`），HTTP Header 经 `LogSanitizer.sanitizeHeaders()` 仅输出数量与键名。

| `LogTag` | Logcat Tag | 覆盖模块 |
|---|---|---|
| `PLAYER` | `LTV.Player` | `PlayerManager` 会话就绪、403 重解析、解析失败 |
| `HTTP` | `LTV.Http` | `ScopedHeaderDataSourceFactory` 3xx 跳转与 Host 过滤 |
| `MGTV` | `LTV.Mgtv` | `MgtvCatalogFetcher`、`MgtvStreamResolver` 解析耗时与源选择 |
| `CCTV_WEB` | `LTV.CctvWeb` | `CctvWebPlayerActivity`、`CctvWebWarmup` 预建连与 WebView 生命周期 |
| `WEB_CACHE` | `LTV.WebCache` | `CctvWebStaticResourceCache` 静态脚本缓存命中/回源 |
| `AD_KWS` | `LTV.AdKws` | `SherpaOnnxAdAudioDetector` 推理/命中与 `AdMuteStateMachine` 状态跃迁 |
| `UI_TV` | `LTV.UiTv` | TV 端界面交互 |
| `UI_MOBILE` | `LTV.UiMobile` | `MobileNativePlayerActivity` 触控 PiP 与 `MobilePlayerLoadingOverlay` |

代码接入方式：
- **Android 组件**：从 `(application as? LiveTvApplication)?.logSink ?: NoOpLogSink` 获取后传入下层。
- **纯 Kotlin 模块（`data/`、`domain/`）**：构造函数追加 `private val logSink: LogSink = NoOpLogSink`，严禁直接 `import android.util.Log`（`player/` 下 9 个纯策略文件保持零日志）。

### 5.2 常用 `adb logcat` 命令

```bash
# 1) 全量 LTV.* 分模块日志（先清空，再复现）
adb logcat -c && adb logcat -v time -s LTV.Player:D LTV.Http:D LTV.Mgtv:D LTV.CctvWeb:D LTV.WebCache:D LTV.AdKws:D LTV.UiTv:D LTV.UiMobile:D *:S

# 2) 仅广告静音链路（KWS 命中 / 耗时告警 + AdMuteStateMachine 跃迁）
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

抓日志约定：

- **先 `adb logcat -c` 再复现问题**，否则历史日志会淹没现场。
- 全量 logcat 必须落文件再用 `grep` 过滤，**不要**直接把几万行贴进对话或提交进仓库。
- 导出文件放 `.tmp/`（已被 `.gitignore` 排除），**不要**提交日志文件。
- 播放器问题优先看 `LTV.Player` / `ExoPlayer` / `Media3` / `PlaybackException` 相关 tag。

## 6. 真机 / 模拟器调试补充

```bash
adb shell dumpsys media_session                 # 播放会话状态
adb shell dumpsys activity activities | grep -i livetv
adb shell input keyevent KEYCODE_DPAD_DOWN    # 模拟遥控器方向键
adb shell input keyevent KEYCODE_DPAD_CENTER  # 模拟 OK 键
adb shell input keyevent KEYCODE_BACK
```

> `android.hardware.touchscreen` 声明为 `required=false`，同一份 APK 同时支持 Android TV 与手机/平板。
> 入口由 `MainActivity` 按设备形态分流：TV 设备进入 Leanback 浏览页（`MainBrowseFragment`），
> 手机/平板进入独立的触控首页 `MobileMainActivity`（RecyclerView 网格），播放页则是
> TV 端 `TvPlayerActivity` 与触控端 `MobileNativePlayerActivity` 各自承接——手机端是完整的触控体验，并非遥控器布局。

## 7. 常见问题

| 现象 | 原因 | 处理 |
|---|---|---|
| `SDK location not found` | 缺 `local.properties` / `ANDROID_HOME` | 按第 2 节配置 |
| `sdkmanager` 报 `NoSuchFileException: ~/.android/cache/...` | `$HOME` 不可写，sdkmanager 写不了缓存 | `export ANDROID_USER_HOME=<可写目录>` 后重试 |
| 依赖下载超时 | `settings.gradle.kts` 已配阿里云镜像；仍失败时检查网络/代理 | 重跑或换可用镜像 |
| `Unsupported class file major version` | JDK 版本不是 17 | 切换到 JDK 17 |
| Lint 报 `MissingTranslation` / `HardcodedText` | 新增了硬编码文案 | 改用 `strings.xml` |
| Lint 报 `UnsafeOptInUsageError` | 用了 Media3 等库标注 `@UnstableApi` 的实验 API | 在类上加 `@androidx.annotation.OptIn(UnstableApi::class)`（本仓库 `NativePlayerHostActivity` / `TvPlayerActivity` / `MobileNativePlayerActivity` 已如此处理） |
| Gradle 卡住 / 内存不足 | 守护进程残留 | `--no-daemon`；必要时调 `gradle.properties` 的 `org.gradle.jvmargs` |
