---
title: "环境搭建与日常开发"
linkTitle: "环境与开发"
description: "从零搭建 Android/Kotlin 环境编译首个 APK，以及日常构建、调试命令与依赖版本基线"
weight: 60
aliases: ["/docs/setup", "/docs/dev/setup"]
---

新接手项目？读前半段，从零把应用跑起来；日常改代码？读后半段，查高频命令、调试技巧与依赖版本基线。所有版本号均取自当前 `main` 的构建文件（`gradle/wrapper/gradle-wrapper.properties`、根 `build.gradle.kts`、`app/build.gradle.kts`），不是凭经验写的。

## 准备开发环境

**终点**：先说清两件事，避免走偏——编译出 Debug APK（`app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`），并把它装到设备上看到应用启动。APK 名带 `arm64-v8a`：项目只打包 64 位 arm64 架构（ABI 仅 `include("arm64-v8a")`、`isUniversalApk = false`），不是常见的 `app-debug.apk`。

工具链是一条固定流水线：

```text
源码（.kt / .xml）
  └→ Gradle Wrapper（./gradlew）
      ├─ 运行依赖：JDK 17 提供 javac / JVM
      └→ AGP 8.5.2 + Kotlin 1.9.24
          ├─ 编译依赖：JDK 17
          └→ Android SDK 34
              └→ Debug APK（app-arm64-v8a-debug.apk）
```

一句话串起来：源码交给 Gradle Wrapper 领导的构建流程，调用 AGP 与 Kotlin 插件编译，编译需要 Android SDK 提供系统库，最终打包成 APK。

| 工具 | 它是什么 | 类比 |
|---|---|---|
| JDK（Java Development Kit） | Java/Kotlin 开发工具包，提供编译器 `javac` 与 JVM；Gradle 本身是跑在 JVM 上的程序 | 工人与其电动工具 |
| Gradle Wrapper（`./gradlew`） | 项目自带小程序，自动下载正确版本的 Gradle（本项目 8.7）并执行构建 | 自动喊来对版本施工队的包工头 |
| AGP（Android Gradle Plugin，8.5.2） | Gradle 的安卓插件，懂怎么把代码与资源打成 APK | 懂安卓施工规范的监理 |
| Kotlin 插件（1.9.24） | 把 `.kt` 源码编译成字节码 | 处理 Kotlin 这种材料的工人 |
| Android SDK | 提供 `android.jar`（系统 API）、`adb`（连设备）、`build-tools`（打包工具） | 安卓专用材料与量具 |

JDK 与 Android SDK 最容易混淆：JDK 负责"把代码变成字节码"，Android SDK 负责"这些字节码要调用哪些系统功能、怎么装进 APK"，缺一不可但不是一回事。

**为什么锁定 JDK 17 而不是更新的 21**：项目 Kotlin 编译目标锁在 17（`jvmTarget = "17"`、`sourceCompatibility/targetCompatibility = VERSION_17`），AGP 8.5.2 也与 JDK 17 配套验证。跨代会带来编译目标不一致、插件不兼容的报错（典型如 `Unsupported class file major version`）。照源码锁 17，别"用更新的"。

**检查当前环境**：打开终端逐条执行，确认 Git、JDK、SDK/ADB 是否已就绪，注释即预期输出。

```bash
git --version          # 预期：输出版本号
java -version          # 预期：openjdk version "17.x.x"
adb version            # 预期：Android Debug Bridge 版本
echo $ANDROID_HOME     # 预期：指向真实存在的 SDK 目录（Windows 用 echo %ANDROID_HOME%）
```

若报"command not found"：工具没装或没进 PATH，按下列对照安装。`java -version` 显示 21.x/11.x：按下方并存切到 17。`adb` 找不到但 `ANDROID_HOME` 有值：`platform-tools` 没装或没进 PATH。

**安装与配置**（按检查结果缺什么装什么）：

| 步骤 | Windows | Linux（Debian/Ubuntu 为例） |
|---|---|---|
| 装 JDK 17 | 到 Eclipse Adoptium 等发行版下载 Windows 版 JDK 17（`.msi`），安装时勾选"设置 JAVA_HOME 环境变量" | `sudo apt update && sudo apt install openjdk-17-jdk` |
| 装 Android SDK | 装 Android Studio，向导会带上 SDK；再用 SDK Manager 勾选 `Platform 34`（Android 14）与 `Build-Tools 34.0.0` | 用仓库脚本下载 `platform-tools`、`platforms;android-34`、`build-tools;34.0.0` 并写好 `local.properties`（见下）；也可手动安装 |
| 配置环境变量 | JDK 的 `bin` 加入 `Path`；新增 `JAVA_HOME` 指向 JDK 17；新增 `ANDROID_HOME` 指向 SDK，并把 `%ANDROID_HOME%\platform-tools` 加入 `Path` | 手动安装时设置 `ANDROID_HOME` / `ANDROID_SDK_ROOT` |

Linux 下用仓库脚本装 SDK（需能访问 `dl.google.com`）：

```bash
chmod +x scripts/install-android-sdk.sh
./scripts/install-android-sdk.sh "$(pwd)"
```

**已装 JDK 21 时并存并切到 17**（切换本质是让终端优先用哪个）：

- Windows：把 `JAVA_HOME` 改为指向 17，并确保 `Path` 里 JDK 17 的 `%JAVA_HOME%\bin` 排在 21 之前，重开终端后 `java -version` 应显示 17。
- Linux：系统同时有 17 和 21 时用 `sudo update-alternatives --config java` 选 17；或只在当前终端临时指定：

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64   # 路径按实际安装位置调整
export PATH="$JAVA_HOME/bin:$PATH"
java -version   # 确认变成 17
```

想长期生效把这两行写进 `~/.bashrc` 或 `~/.zshrc`。`export` 只对当前终端有效，写进配置则对所有新终端生效；别的项目需要 21 时建议临时切换，不要全局改死。

仓库根目录的 `local.properties.example` 是 SDK 路径模板；实际用的 `local.properties` 已被 `.gitignore` 排除，永远不要提交。也可用 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 环境变量代替，此时可不写 `local.properties`。

**预期结果**：重开终端后 `java -version` 显示 17.x，`adb version` 有输出，`ANDROID_HOME` 指向真实 SDK 目录且其中能找到 `platform-tools/adb`。若装完仍是旧版本：重开终端，或检查 `Path`（Windows）/`PATH`（Linux）里 JDK 17 是否排在前面；`sdkmanager` 报 `NoSuchFileException: ~/.android/cache/...`：`$HOME` 不可写，执行 `export ANDROID_USER_HOME=<可写目录>` 后重试；`dl.google.com` 连不上：检查网络/代理后重跑。

## 首次构建与安装运行

**获取项目**：克隆仓库并进入目录。

```bash
git clone https://github.com/arbaleast/livetv.git
cd livetv
```

只需认三个核心目录：`app/`（应用主体代码）、`gradle/` + `gradlew`（Gradle Wrapper，Gradle 8.7 由它自动下载）、`docs/`（文档站与说明文档）。用 Android Studio 打开根目录会自动做一次 Gradle Sync（读取 `build.gradle.kts`、下载声明的第三方库如 Media3/Leanback、确认代码能编译），第一次最慢，之后走缓存。**预期**：目录里有 `gradlew`（Windows 是 `gradlew.bat`）与 `app/build.gradle.kts`，同步最终提示成功。若卡在下载依赖属正常首次拉取，长时间失败多为网络问题（见下节）；提示选 JDK/Gradle JDK 时选 17。

**第一次构建**：在项目根目录执行（Windows 用 `gradlew.bat assembleDebug ...`）。

```bash
./gradlew assembleDebug --console=plain --no-daemon
```

`--console=plain` 让输出为纯文本、不画进度条；`--no-daemon` 让本次构建不启动常驻后台进程。第一次会下载 Gradle 8.7 与全部依赖，耗时较长。**预期**：终端最后出现 `BUILD SUCCESSFUL`，并在 `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk` 生成 APK。若报 JDK 相关错误：回到上节切到 17；报 `SDK location not found`：写 `local.properties` 或设 `ANDROID_HOME`；依赖下载超时：检查网络/代理。

**安装到手机并运行**：手机开启"开发者选项 → USB 调试"，数据线连接，首次连接点"允许 USB 调试"。确认设备被识别后安装并启动（包名 `com.livetv.android`，入口 `.MainActivity`）：

```bash
adb devices
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb shell am start -n com.livetv.android/.MainActivity
```

Windows 下路径用正/反斜杠均可，`-r` 表示覆盖安装。**预期**：`adb devices` 列出一台 `device` 状态的设备，`adb install` 输出 `Success`，启动后屏幕出现首页（手机/平板是频道列表网格，Android TV 是 Leanback 浏览页）。若 `adb devices` 显示 `unauthorized`：重新授权 USB 调试；显示 `offline` 或列表为空：换数据线/USB 口、确认驱动（Windows），或 `adb kill-server && adb start-server`；`adb install` 报 `INSTALL_FAILED_*`：常见是签名冲突，先 `adb uninstall com.livetv.android` 再装。应用启动后显示"没有可播放的频道"是正常空态——首页要选中具体频道才开始播放；用 adb 直启播放页需带频道 extras，见下节。

## 首次搭建常见报错

下表含首次搭建与日常开发的高频问题，按现象对号入座：

| 现象 | 先检查什么 | 怎么修 |
|---|---|---|
| `Unsupported class file major version` / JDK 报错 | `java -version` 是不是 17 | 切到 JDK 17，确认 `Path` 顺序 |
| `SDK location not found` | 有没有 `local.properties`、`ANDROID_HOME` 是否指向真实目录 | 写 `local.properties`（模板 `local.properties.example`）或设 `ANDROID_HOME` |
| 依赖 / Gradle 下载超时 | 网络与代理、`dl.google.com` / `services.gradle.org` 是否可达 | 检查代理，必要时配镜像；确认 wrapper 的 `networkTimeout`（10000ms）别设过短 |
| `adb` 找不到设备 / `unauthorized` | 数据线、USB 调试授权、`platform-tools` 是否在 PATH | 重授权、换线、`adb kill-server && adb start-server` |
| 编译通过但产物路径找不到 | 是不是只装了 64 位产物 | 认准 `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk` |
| `sdkmanager` 报 `NoSuchFileException: ~/.android/cache/...` | `$HOME` 是否不可写 | `export ANDROID_USER_HOME=<可写目录>` 后重试 |
| Lint 报 `MissingTranslation` / `HardcodedText` | 是否新增硬编码文案 | 改用 `strings.xml` |
| Lint 报 `UnsafeOptInUsageError` | 是否用了 `@UnstableApi` 实验 API | 加 `@androidx.annotation.OptIn(UnstableApi::class)` |
| Gradle 卡住 / 内存不足 | 守护进程残留 | `--no-daemon`；必要时调 `gradle.properties` 的 `org.gradle.jvmargs` |
| 播放页空态"没有可播放的频道" | 是否未传可定位频道的 extras | 按下一节带 `--es` extras 拉起 |

仍解决不了时，把完整报错文本（不要只截最后一行）连同 `java -version`、`adb version` 的输出一起记录再排查。

## 日常开发命令速查

**所有 Gradle 命令都加 `--console=plain --no-daemon`**（输出纯文本、不留常驻进程）。优先跑受影响的那一个任务，全量只在交付前跑。

| 目的 | 命令 | 检查什么 / 是否产出 APK |
|---|---|---|
| 编译检查（不打包） | `./gradlew compileDebugKotlin --console=plain --no-daemon` | 只编译 Kotlin 源码；不产出 APK |
| 纯 JVM 单元测试 | `./gradlew testDebugUnitTest --console=plain --no-daemon` | 跑 `app/src/test` 的纯 JVM 用例；不产出 APK，产出测试报告；不需要模拟器 |
| Lint | `./gradlew lintDebug --console=plain --no-daemon` | 静态检查代码与资源；不产出 APK，产出 Lint 报告 |
| 构建 Debug APK | `./gradlew assembleDebug --console=plain --no-daemon` | 完整打包；产出 APK |
| 交付前全量 | `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon` | 静态检查 + 单测 + 打包；产出 APK 与两类报告 |
| 清理 | `./gradlew clean --console=plain --no-daemon` | 删除 `build/` 产物；不产出 APK |

`connectedAndroidTest` 依赖真机，未接设备时不要承诺它能跑。产物与报告位置：

| 产物 | 路径 |
|---|---|
| Debug APK | `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk` |
| Lint 报告 | `app/build/reports/lint-results-debug.html` |
| 单测报告 | `app/build/reports/tests/testDebugUnitTest/index.html` |
| 单测 XML | `app/build/test-results/testDebugUnitTest/*.xml` |

只看失败与告警、定位单测失败原因：

```bash
./gradlew lintDebug --console=plain --no-daemon 2>&1 | grep -E "FAILURE|error:|warning:|^> Task"
grep -r "<failure" app/build/test-results/testDebugUnitTest/
```

**ADB 装机与启动**：

```bash
adb devices                                   # 确认设备已连接
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb shell am start -n com.livetv.android/.MainActivity

# 播放页必须带 extras：未传可定位频道的 extras 时不起播，显示空态
# TV 端
adb shell am start -n com.livetv.android/.ui.tv.TvPlayerActivity \
  --es channel_id <CHANNEL_ID> --es channel_name <CHANNEL_NAME> --es stream_url <STREAM_URL>
# 手机 / 平板端（触控）
adb shell am start -n com.livetv.android/.ui.mobile.MobileNativePlayerActivity \
  --es channel_id <CHANNEL_ID> --es channel_name <CHANNEL_NAME> --es stream_url <STREAM_URL>
```

三个播放页 Activity（`.ui.tv.TvPlayerActivity`、`.ui.mobile.MobileNativePlayerActivity`、`.webplayer.CctvWebPlayerActivity`）在 Manifest 中均为 `exported=false`，上面用 `adb shell am start` 直启依赖 ADB shell 权限，普通应用无法这样拉起。频道定位优先级：已保存实例状态 `current_channel_id`（旋转或进程重建时恢复）优先于传入的 `channel_id`；两者都没命中目录时按非空的 `stream_url` 回退匹配（空串会被忽略，防止串台到空地址频道），仍未命中才用 extras 构造临时频道。完整 Intent Extra 键值见[UI 与双端路由]({{< relref "/docs/ui-routing" >}})。

**ADB 日志抓取**：业务日志经 `domain/logging/` 的 `LogSink` + `LogTag` 输出，由 `src/debug/` 与 `src/release/` 源集隔离实现（`LiveTvApplication.logSink`）。Debug 包输出到 Logcat、默认开启全部 `LogTag` 并可运行期增删；Release 包 `d`/`i` 为 No-Op、仅保留 `w`/`e`，并用 `app/proguard-rules.pro` 的 `-assumenosideeffects` 剥离残留的 `Log.v`/`Log.d`/`Log.isLoggable`。URL 与重定向 `Location` 须经 `LogSanitizer.sanitizeUrl()` 去掉 Query/Fragment，Header 经 `LogSanitizer.sanitizeHeaders()` 只输出数量与键名。

| LogTag | Logcat Tag | 覆盖模块 |
|---|---|---|
| `PLAYER` | `LTV.Player` | `PlayerManager` 会话就绪、403 重解析、解析失败 |
| `HTTP` | `LTV.Http` | `media/ScopedHeaderDataSourceFactory.kt` 3xx 跳转与 Host 过滤 |
| `MGTV` | `LTV.Mgtv` | `data/mgtv/` 目录拉取、解析耗时与源选择 |
| `CCTV_WEB` | `LTV.CctvWeb` | `webplayer/` CCTV WebView 预建连与生命周期 |
| `WEB_CACHE` | `LTV.WebCache` | `webplayer/` 静态脚本缓存命中/回源 |
| `AD_KWS` | `LTV.AdKws` | 广告静音检测与状态机 |
| `UI_TV` / `UI_MOBILE` | `LTV.UiTv` / `LTV.UiMobile` | TV / 触控端界面交互 |

```bash
# 1) 全量 LTV.* 分模块日志（先清空，再复现）
adb logcat -c && adb logcat -v time -s LTV.Player:D LTV.Http:D LTV.Mgtv:D LTV.CctvWeb:D LTV.WebCache:D LTV.AdKws:D LTV.UiTv:D LTV.UiMobile:D *:S

# 2) 仅广告静音链路
adb logcat -c && adb logcat -v time -s LTV.AdKws:D *:S

# 3) 仅 MGTV 解析与 HTTP 重定向链路
adb logcat -c && adb logcat -v time -s LTV.Mgtv:D LTV.Http:D *:S

# 4) 一次性导出到文件，再 grep 过滤（不要把全量 logcat 灌进对话）
adb logcat -d -v time > .tmp/logcat.txt
grep -E "E/|W/|FATAL|AndroidRuntime" .tmp/logcat.txt | tail -200

# 5) 按进程过滤 / 崩溃栈
adb logcat --pid=$(adb shell pidof com.livetv.android) -v time
adb logcat -d -b crash -v time
```

抓日志约定：先 `adb logcat -c` 再复现；全量 logcat 必须落文件再用 `grep` 过滤，导出文件放 `.tmp/`（已被 `.gitignore` 排除），不要提交日志文件。

## 构建环境与核心依赖版本

本表是全站构建常量的唯一权威落点，现场证据为当前 `main` 的构建文件：

| 组件 | 版本 | 现场证据 |
|---|---|---|
| JDK | 17 | `app/build.gradle.kts` 的 `sourceCompatibility/targetCompatibility = VERSION_17`、`jvmTarget = "17"` |
| Gradle | 8.7（仓库自带 Wrapper） | `gradle/wrapper/gradle-wrapper.properties` 的 `distributionUrl=...gradle-8.7-bin.zip` |
| Android Gradle Plugin | 8.5.2 | 根 `build.gradle.kts`：`id("com.android.application") version "8.5.2"` |
| Kotlin | 1.9.24 | 根 `build.gradle.kts`：`id("org.jetbrains.kotlin.android") version "1.9.24"` |
| compileSdk / minSdk / targetSdk | 34 / 28 / 34 | `app/build.gradle.kts` 的 `compileSdk = 34`、`minSdk = 28`、`targetSdk = 34` |
| Media3 | 全套 1.4.1 | `app/build.gradle.kts`：`media3-exoplayer` / `media3-ui` / `media3-exoplayer-hls` / `media3-effect` |

JDK 版本不一致会在编译期直接失败；一律用仓库自带的 `./gradlew`，不要装全局 `gradle`。

## 项目地基（动手前必知）

- 单 `app` 模块、无 DI 框架、不拆多模块；依赖用手动构造，禁止引入 Hilt/Dagger/Room 等重型框架，也禁止在源码或布局中硬编码频道与播放 URL。
- 双端独立入口：`MainActivity.kt` 在 `onCreate` 中按 `DeviceUtils.isTvDevice(this)` 分流——TV 设备走 Leanback 浏览页（`MainBrowseFragment`），触控设备 `startActivity` 进入 `ui/mobile/MobileMainActivity.kt` 的 RecyclerView 网格首页。播放页共享宿主 `ui/player/NativePlayerHostActivity.kt`，TV 端 `ui/tv/TvPlayerActivity.kt`、手机端 `ui/mobile/MobileNativePlayerActivity.kt` 各自承接专属交互。
- 播放页按键拦截在 `ui/tv/TvPlayerActivity.dispatchKeyEvent` 与 `ui/mobile/MobileNativePlayerActivity.dispatchKeyEvent`，均在 `onKeyDown` 之前——Media3 会抢先吞掉方向键；改动后必须真机回归。
- `android.hardware.touchscreen` 声明为 `required=false`，同一份 APK 同时支持 Android TV 与手机/平板。

相关阅读：[架构与数据流]({{< relref "/docs/architecture" >}}) · [双源媒体管线]({{< relref "/docs/media-pipeline" >}}) · [UI 与双端路由]({{< relref "/docs/ui-routing" >}}) · [测试策略]({{< relref "/docs/testing" >}})。
