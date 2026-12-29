---
title: 第一次构建与运行
linkTitle: 第一次构建
description: 配置 JDK 17 与 Android SDK 34，用一条命令编出首个 arm64 安装包并装到真机验证
weight: 10
aliases: ["/docs/setup", "/docs/dev/setup", "/docs/development"]
params:
  doc_status: implemented
---

本页覆盖从克隆代码、安装工具到编译首个 Debug 安装包并在真机验证首页启动的完整流程。日常增量编译与日志抓取速查见[命令、日志与参数速查]({{< relref "/docs/reference/commands" >}})。

## 1. 前置准备

开始前只需要准备两样工具：**JDK 17** 与 **Android SDK（Platform 34 + Build-Tools 34.0.0）**；Gradle 无需手动安装，一律使用仓库自带的 `./gradlew`（自动拉取 Gradle 8.7）。这些版本是本项目的唯一基线，数值以[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})为准，日常命令见[命令、日志与参数速查]({{< relref "/docs/reference/commands" >}})。

> [!IMPORTANT] 推荐使用 JDK 17，且产物文件名带 `arm64-v8a`
> - **JDK 17 推荐基线**：工程编译目标为 Java 17（`sourceCompatibility` / `targetCompatibility` / `jvmTarget = 17`），推荐使用 JDK 17。低于 JDK 17 不满足当前 Android Gradle Plugin 8.5.2 的最低要求；若使用更高版本 JDK（如 JDK 21），需自行验证与当前 Gradle、AGP、Kotlin 组合的兼容性，不建议直接替换默认工具链。
> - **认准 64 位产物名**：为了容纳端侧语音检测库并控制包体积，工程只输出 64 位包，生成路径为 `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`（而非默认的 `app-debug.apk`）。

先在终端跑四条命令检查本机现成环境：

```bash
git --version
java -version          # 应显示 17.x.x
adb version            # 应输出 Android Debug Bridge 版本
echo $ANDROID_HOME     # 应指向有效的 Android SDK 目录（Windows 用 echo %ANDROID_HOME%）
```

若某一项缺失或版本不对，按你当前的操作系统补齐：

{{< tabs group="dev-os" default="linux" >}}
{{< tab label="Linux（Debian / Ubuntu）" value="linux" >}}

1. **安装并切换到 JDK 17**：

   ```bash
   sudo apt update && sudo apt install -y openjdk-17-jdk
   export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
   export PATH="$JAVA_HOME/bin:$PATH"
   java -version
   ```

2. **用仓库自带脚本一键安装 Android SDK**（需能访问 `dl.google.com`，脚本会自动下载 `platform-tools`、`platforms;android-34`、`build-tools;34.0.0` 并生成 `local.properties`）：

   ```bash
   chmod +x scripts/install-android-sdk.sh
   ./scripts/install-android-sdk.sh "$(pwd)"
   ```

{{< /tab >}}
{{< tab label="Windows / Android Studio" value="windows" >}}

1. **安装 JDK 17**：从 Eclipse Adoptium 下载 Windows 64 位 JDK 17（`.msi`），安装时勾选自动配置 `JAVA_HOME`，确保重开终端后 `java -version` 输出 `17.x`。
2. **安装 Android SDK**：打开 Android Studio 的 **SDK Manager**，在 *SDK Platforms* 勾选 **Android 14.0（API 34）**，在 *SDK Tools* 勾选 **Android SDK Build-Tools 34.0.0** 与 **Android SDK Platform-Tools**。
3. **指定 SDK 路径**：把仓库根目录的 `local.properties.example` 复制为 `local.properties`，填入本机 SDK 路径（或设置 `ANDROID_HOME` 环境变量）。

{{< /tab >}}
{{< /tabs >}}

> [!WARNING] 不要提交本地配置文件
> `local.properties` 与签名配置 `keystore.properties` 均已被 `.gitignore` 忽略，包含本机路径与私钥口令，严禁提交入库。

## 2. 三步编译并装到真机

### 2.1 克隆仓库并执行首次编译

在仓库根目录执行（Windows 将 `./gradlew` 换为 `gradlew.bat`）：

```bash
git clone https://github.com/arbaleast/livetv.git
cd livetv
./gradlew assembleDebug --console=plain --no-daemon
```

> [!NOTE] 统一附带 `--console=plain --no-daemon` 的原因
> `--console=plain` 关闭动态进度条刷屏、保留清晰报错上下文；`--no-daemon` 每次跑完即释放后台进程，防止多项目切换 JDK 时常驻守护进程卡死或占满内存。这是本仓库所有 Gradle 命令的统一约定。

**如何确认成功**：终端末尾输出 `BUILD SUCCESSFUL`，且 `ls -lh app/build/outputs/apk/debug/app-arm64-v8a-debug.apk` 能看到约数十 MB 的安装包。首次运行需要下载 Gradle 8.7 与 Media3 依赖，耗时几分钟属正常现象（本地默认优先走国内镜像源加速）。

### 2.2 跑一次离线单元测试

无需插手机、也无需启动模拟器，验证本地代码与架构守卫全部通过：

```bash
./gradlew testDebugUnitTest --console=plain --no-daemon
```

**如何确认成功**：数秒内输出 `BUILD SUCCESSFUL`，600 余个纯 JVM 单元测试全部通过。

### 2.3 安装到 64 位设备并拉起首页

在手机或电视上开启“开发者选项 → USB 调试”（或无线调试），连接电脑后执行：

```bash
adb devices
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb shell am start -n com.livetv.android/.MainActivity
```

**如何确认成功**：`adb devices` 状态列为 `device`，`adb install` 返回 `Success`，设备屏幕自动打开 LiveTV 首页（手机呈现频道卡片网格，Android TV 呈现横向焦点行）。

## 3. 首次搭建常见卡点排查

| 报错关键词 | 根因 | 解决方式 |
|---|---|---|
| `Unsupported class file major version` | 当前终端命中的是 JDK 21 或更低版本 | 检查 `JAVA_HOME` 与 `PATH` 顺序，确保 `java -version` 为 `17.x` |
| `SDK location not found` | 未设置 `ANDROID_HOME` 且缺少 `local.properties` | 参考 `local.properties.example` 创建 `local.properties` 指向 SDK 目录 |
| `NoSuchFileException: ~/.android/cache/...` | 当前用户主目录只读或不可写（常见于容器环境） | 先执行 `export ANDROID_USER_HOME=/tmp/android-home` 再运行 SDK 脚本 |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 设备上已装有官方 Release 签名的 LiveTV | 先执行 `adb uninstall com.livetv.android` 卸载旧包，再重新 `adb install` |
| `INSTALL_FAILED_NO_MATCHING_ABIS` | 连接的是 32 位设备或 x86 模拟器 | 换用 64 位 ARM（`arm64-v8a`）真机或 `arm64-v8a` 系统镜像 |

应用已经在设备上跑起来后，下一步推荐阅读[架构图]({{< relref "/docs/develop/architecture" >}})，花五分钟看清整个工程的骨架。
