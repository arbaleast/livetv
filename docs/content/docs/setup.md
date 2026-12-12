---
title: "从零搭建开发环境"
linkTitle: "环境搭建（新手）"
description: "第一次接触 Android/Kotlin 项目的开发者：从装工具到编译出 APK、装到手机看到应用启动"
weight: 95
aliases: ["/docs/setup"]
---

> **这篇写给谁**：第一次接触 Android / Kotlin 项目、电脑上是干净环境的开发者。你不需要具备任何 Android 工具链知识，跟着下面 8 步走完即可。文中所有版本号都来自仓库源码（`gradle/wrapper/gradle-wrapper.properties`、根 `build.gradle.kts`、`app/build.gradle.kts`），不是凭经验写的。
>
> 已经配好环境、只想查日常构建命令或调试技巧，请直接看[环境、构建与调试手册]({{< relref "/docs/development" >}})。

## 第 1 步：最终要完成什么

先说清楚终点，避免走偏。走完这篇，你要在电脑上达成两件事：

1. **编译出一个 Debug APK**——文件在 `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`。APK 就是 Android 应用的安装包，相当于 Windows 的 `.exe`、macOS 的 `.app`。
2. **把这个 APK 装到一台 Android 手机上，看到应用成功启动**。

注意 APK 文件名带 `arm64-v8a` 后缀：本项目只打包 64 位 arm64 架构（`app/build.gradle.kts` 的 `splits.abi` 只 `include("arm64-v8a")`、`isUniversalApk = false`），所以产物不是常见的 `app-debug.apk`。如果你在别处看到这个名字，那是旧版本或旧文档的说法。

## 第 2 步：需要哪些工具，它们是什么关系

Android 项目的工具链看起来很多，其实是一条固定流水线。先看图：

```mermaid
flowchart LR
    A["源码<br/>.kt / .xml"] --> B["Gradle Wrapper<br/>./gradlew"]
    B --> C["AGP 8.5.2<br/>+ Kotlin 1.9.24"]
    C --> D["Android SDK 34"]
    D --> E["Debug APK<br/>app-arm64-v8a-debug.apk"]
    JDK["JDK 17<br/>提供 javac / JVM"] -.-> B
    JDK -.-> C
```

用一句话串起来：**你写的源码，交给 Gradle Wrapper 领导的构建流程，调用 AGP 和 Kotlin 插件把它编译，编译过程需要 Android SDK 提供系统库，最终打包成 APK。** 逐个解释：

| 工具 | 它是什么 | 类比 |
|---|---|---|
| **JDK**（Java Development Kit） | Java/Kotlin 的开发工具包，提供编译器 `javac` 和运行它们的 JVM。Gradle 本身就是一段跑在 JVM 上的程序 | 工地上的工人和他们的电动工具 |
| **Gradle Wrapper**（`./gradlew`） | 项目自带的一个小程序，负责自动下载**正确版本的 Gradle**（本项目是 8.7）并执行构建任务 | 工地的包工头，自动喊来对版本的施工队 |
| **AGP**（Android Gradle Plugin，8.5.2） | Gradle 的安卓插件，懂怎么把代码和资源打成 APK | 懂安卓施工规范的监理 |
| **Kotlin 插件**（1.9.24） | Gradle 的 Kotlin 插件，负责把 `.kt` 源码编译成字节码 | 专门处理 Kotlin 这种材料的工人 |
| **Android SDK**（Software Development Kit） | 安卓系统的开发包，提供 `android.jar`（系统 API）、`adb`（连手机的工具）、`build-tools`（打包工具） | 施工要用的安卓专用材料和量具 |

**JDK 和 Android SDK 的区别**（最容易混淆）：JDK 是通用的 Java 编译运行环境，负责"把代码变成字节码"；Android SDK 是安卓专属的材料库，负责"这些字节码要调用哪些安卓系统功能、怎么装进 APK"。两者缺一不可，但不是一回事。

**为什么必须用 JDK 17，而不是更新的 JDK 21**：本项目的 Kotlin 编译目标明确锁在 17（`app/build.gradle.kts` 的 `jvmTarget = "17"`、`sourceCompatibility/targetCompatibility = VERSION_17`），AGP 8.5.2 也与 JDK 17 配套验证。JDK 21 虽然能跑很多项目，但版本跨代会带来编译目标不一致、插件不兼容的报错（典型如 `Unsupported class file major version`）。**照源码锁定 JDK 17，不要"用更新的"**，这是新手最常踩的坑。

## 第 3 步：检查当前环境

先摸清电脑上已经有什么，再决定装什么，避免重复安装。

- **目的**：确认 Git、JDK、Android SDK / ADB 是否已就绪，以及版本对不对。
- **操作**：打开终端（Windows 用 PowerShell 或"终端"，macOS/Linux 用 Terminal），逐条执行：

  ```bash
  git --version          # 看 Git 是否安装
  java -version          # 看 JDK 版本，重点确认显示 17.x
  adb version            # 看 ADB 是否可用
  echo $ANDROID_HOME     # macOS/Linux 看 SDK 路径环境变量
  ```

  Windows 下最后一条用 `echo %ANDROID_HOME%`。

- **预期结果**：`git --version` 输出版本号；`java -version` 显示 `openjdk version "17.x.x"` 或 `java version "17.x.x"`；`adb version` 输出 Android Debug Bridge 版本；`ANDROID_HOME` 指向一个真实存在的 SDK 目录。

- **异常处理**：
  - 命令报"不是内部或外部命令 / command not found"：说明相应工具没装或没加进 PATH，进入第 4 步安装。
  - `java -version` 显示 `21.x` 或 `11.x`：版本不对，按第 4 步的"JDK 21 并存切换"处理。
  - `adb` 找不到但 `ANDROID_HOME` 有值：可能 SDK 的 `platform-tools` 没装，或没把它加进 PATH，见第 4 步。

## 第 4 步：安装与配置缺失的工具

按第 3 步的结果，缺什么装什么。JDK 是重点，单独讲清"已有 21 时如何并存切到 17"。

- **目的**：装齐 JDK 17、Android SDK（含 ADB），并让终端能找到它们。

- **操作**：

  **Windows**
  1. 装 JDK 17：到 Eclipse Adoptium 等发行版下载 Windows 版 JDK 17（`.msi`），安装时勾选"设置 JAVA_HOME 环境变量"。
  2. 装 Android SDK：最省事的方式是装 Android Studio，安装向导会带上 SDK；再用它的 SDK Manager 勾选 `Platform 34`（Android 14）与 `Build-Tools 34.0.0`。
  3. 配置环境变量：把 JDK 的 `bin` 目录加入 `Path`，新增 `JAVA_HOME` 指向 JDK 17 安装目录；新增 `ANDROID_HOME` 指向 SDK 目录，并把 `%ANDROID_HOME%\platform-tools` 加入 `Path`。

  **Linux**（以 Debian/Ubuntu 为例）
  1. 装 JDK 17：`sudo apt update && sudo apt install openjdk-17-jdk`。
  2. 装 Android SDK：可直接用仓库自带的脚本，它会下载 `platform-tools`、`platforms;android-34`、`build-tools;34.0.0` 并写好 `local.properties`：

     ```bash
     chmod +x scripts/install-android-sdk.sh
     ./scripts/install-android-sdk.sh "$(pwd)"    # 需能访问 dl.google.com
     ```

     也可手动安装后设置 `ANDROID_HOME` / `ANDROID_SDK_ROOT`。

  **已装 JDK 21 时如何并存并切换到 JDK 17**（关键）：

  JDK 允许多个版本共存，"切换"本质是让终端优先用哪一个。

  - **Windows**：装好 JDK 17 后，把 `JAVA_HOME` 改为指向 17 的目录，并确保 `Path` 里 JDK 17 的 `%JAVA_HOME%\bin` 排在 JDK 21 的路径**之前**。改完重开终端，`java -version` 应显示 17。
  - **Linux**：若系统同时有 17 和 21，用 `sudo update-alternatives --config java` 选择 17；或只在当前终端临时指定：

    ```bash
    export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64   # 路径按实际安装位置调整
    export PATH="$JAVA_HOME/bin:$PATH"
    java -version   # 确认变成 17
    ```

    想长期生效，把上面两行写进 `~/.bashrc` 或 `~/.zshrc`。**影响范围**：用 `export` 只对当前终端会话有效，不写进配置文件就不会影响其他项目；写进配置文件则对所有新终端生效。如果别的项目需要 21，建议用 `export` 临时切换，不要全局改死。

  > 仓库根目录的 `local.properties.example` 是 SDK 路径配置模板。实际用的 `local.properties` 已被 `.gitignore` 排除，**永远不要提交**。也可用 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 环境变量代替，此时可不写 `local.properties`。

- **预期结果**：重开终端后，`java -version` 显示 17.x；`adb version` 有输出；`ANDROID_HOME` 指向真实 SDK 目录且其中能找到 `platform-tools/adb`。

- **异常处理**：
  - 装完 `java -version` 还是旧版本：环境变量没生效，重开终端，或检查 `Path`（Windows）/ `PATH`（Linux）里 JDK 17 是否排在前面。
  - Linux 下 `sdkmanager` 报 `NoSuchFileException: ~/.android/cache/...`：是 `$HOME` 不可写，执行 `export ANDROID_USER_HOME=<可写目录>` 后重试。
  - `dl.google.com` 连不上：SDK 脚本需要访问谷歌下载源，检查网络/代理后重跑。

## 第 5 步：获取并打开项目

- **目的**：拿到源码，用编辑器打开，让构建工具完成首次同步。

- **操作**：克隆仓库并进入目录：

  ```bash
  git clone https://github.com/arbaleast/livetv.git
  cd livetv
  ```

  核心目录只用认三个：
  - `app/`：应用主体代码都在这里（`app/src/main/` 下是源码）。
  - `gradle/` + `gradlew`：Gradle Wrapper，构建入口，本项目的 Gradle 8.7 由它自动下载。
  - `docs/`：文档站与说明文档（你正在读的这篇也在其中）。

  用 Android Studio 打开项目根目录时，它会自动做一次 **Gradle Sync（同步）**。

- **预期结果**：目录里有 `gradlew`（Windows 是 `gradlew.bat`）、`app/build.gradle.kts` 等文件；首次同步时编辑器底部显示解析依赖的进度，最终提示同步成功。

- **异常处理**：
  - 同步时卡在下载 Gradle 或依赖：属正常首次拉取，耐心等；长时间失败多是网络问题，见第 8 步。
  - Android Studio 提示用哪个 JDK / Gradle JDK：选 JDK 17。若它自带 JBR（JetBrains Runtime）版本不匹配，手动指定到 JDK 17。

  > "同步"在做什么：让构建工具读取 `build.gradle.kts`，下载声明的第三方库（如 Media3、Leanback），确认代码能被正确编译。第一次最慢，之后会走缓存。

## 第 6 步：第一次构建

- **目的**：把源码编译成可安装的 Debug APK，验证环境真的通了。

- **操作**：在项目根目录执行（Windows 用 `gradlew.bat assembleDebug ...`）：

  ```bash
  ./gradlew assembleDebug --console=plain --no-daemon
  ```

  两个参数的作用：`--console=plain` 让输出是纯文本、不画进度条（信息清晰、便于排错）；`--no-daemon` 让本次构建不启动常驻后台进程（环境干净，避免旧进程干扰）。第一次构建会下载 Gradle 8.7 和全部依赖，耗时较长。

- **预期结果**：终端最后出现 `BUILD SUCCESSFUL`，并在以下路径生成 APK：

  ```
  app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
  ```

- **异常处理**：
  - 报 `Unsupported class file major version` 或 JDK 相关错误：用的是 JDK 21/11，回到第 4 步切到 17。
  - 报 `SDK location not found`：缺 `local.properties` 且没设 `ANDROID_HOME`，回到第 4 步。
  - 依赖下载超时：网络/代理问题，见第 8 步。
  - 内存不足、`Gradle daemon` 相关：`--no-daemon` 已规避守护进程残留；仍不够可调 `gradle.properties` 的 `org.gradle.jvmargs`。

## 第 7 步：安装到手机并运行

- **目的**：把 APK 装到真机，亲眼看到应用启动，确认整条链路打通。

- **操作**：
  1. 手机开启"开发者选项"→"USB 调试"，用数据线连接电脑；首次连接时手机上点"允许 USB 调试"。
  2. 确认设备被识别：

     ```bash
     adb devices
     ```

  3. 安装 APK 并启动应用（包名为 `com.livetv.android`，入口 Activity 为 `.MainActivity`）：

     ```bash
     adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
     adb shell am start -n com.livetv.android/.MainActivity
     ```

     Windows 下路径用反斜杠或正斜杠均可；`-r` 表示覆盖安装已有版本。

- **预期结果**：`adb devices` 列出一台 `device` 状态的设备；`adb install` 输出 `Success`；启动后手机屏幕上出现应用首页（手机/平板是频道列表网格，Android TV 是 Leanback 浏览页）。

- **异常处理**：
  - `adb devices` 显示 `unauthorized`：手机上没点"允许 USB 调试"，重新授权或撤销授权后重连。
  - 显示 `offline` 或列表为空：换数据线/USB 口，确认驱动（Windows）已装，或重启 `adb kill-server && adb start-server`。
  - `adb install` 报 `INSTALL_FAILED_*`：常见是签名冲突或版本问题，先 `adb uninstall com.livetv.android` 再装。
  - 应用启动后显示"没有可播放的频道"空态：这是正常行为——首页要选中一个具体频道才开始播放；用 adb 直接拉起播放页还需带频道 extras，那是进阶调试，见[环境、构建与调试手册]({{< relref "/docs/development" >}})。

## 第 8 步：遇到问题怎么办

按最高频的报错对号入座：

| 现象 | 先检查什么 | 怎么修 |
|---|---|---|
| `Unsupported class file major version` / JDK 报错 | `java -version` 是不是 17 | 切到 JDK 17（第 4 步），确认 `Path` 顺序 |
| `SDK location not found` | 有没有 `local.properties`、`ANDROID_HOME` 是否指向真实目录 | 写 `local.properties`（模板 `local.properties.example`）或设 `ANDROID_HOME`（第 4 步） |
| 依赖 / Gradle 下载超时 | 网络与代理、`dl.google.com` / `services.gradle.org` 是否可达 | 检查代理设置，配国内镜像后重跑；确认 `networkTimeout`（wrapper 里为 10000ms）别设得过短 |
| `adb` 找不到设备 / `unauthorized` | 数据线、USB 调试授权、`platform-tools` 是否在 PATH | 重授权、换线、`adb kill-server && adb start-server`（第 7 步） |
| 编译通过但产物路径找不到 | 是不是只装了 64 位产物 | 认准 `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`（第 1、6 步） |

如果上面都解决不了，把完整报错文本（不要只截最后一行）连同 `java -version`、`adb version` 的输出一起记录，再去查[环境、构建与调试手册]({{< relref "/docs/development" >}})的高级排错章节。

## 下一步

- [环境、构建与调试手册]({{< relref "/docs/development" >}})——日常构建命令、ADB 高级调试、日志规范。
- [架构与数据流]({{< relref "/docs/architecture" >}})——了解工程结构与分层后再动手改代码。
