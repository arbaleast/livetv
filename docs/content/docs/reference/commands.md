---
title: 构建、调试与日志命令速查
linkTitle: 命令与日志速查
description: Gradle 构建与单测命令、产物路径、ADB 直启播放页 Intent Extra 契约及 LTV.* 结构化日志过滤命令
weight: 10
aliases: ["/docs/develop/commands"]
---

本仓库所有 `./gradlew` 命令必须附带 `--console=plain --no-daemon`（Windows 将 `./gradlew` 换为 `gradlew.bat`），避免动态进度条污染输出或遗留常驻后台守护进程。

## Gradle 高频任务与产物路径

| 目的 | 执行命令 | 产出物 / 报告路径 |
|---|---|---|
| **仅检查 Kotlin 编译**（最快，不打包） | `./gradlew compileDebugKotlin --console=plain --no-daemon` | 无 APK |
| **跑单个或一类纯 JVM 单测** | `./gradlew testDebugUnitTest --tests "*RetryPolicyTest" --console=plain --no-daemon` | `app/build/reports/tests/testDebugUnitTest/index.html` |
| **跑全量纯 JVM 单测**（无需设备） | `./gradlew testDebugUnitTest --console=plain --no-daemon` | `app/build/test-results/testDebugUnitTest/*.xml` |
| **运行 Android Lint 静态检查** | `./gradlew lintDebug --console=plain --no-daemon` | `app/build/reports/lint-results-debug.html` |
| **构建 Debug 安装包** | `./gradlew assembleDebug --console=plain --no-daemon` | `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk` |
| **构建本地签名 Release 包** | `./gradlew assembleRelease --console=plain --no-daemon` | `app/build/outputs/apk/release/app-arm64-v8a-release.apk` |
| **交付前强制全量校验** | `./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon` | Debug APK + Lint 报告 + 单测报告 |
| **校验文档站静态规范** | `node docs/scripts/check_docs.js --self-test && node docs/scripts/check_docs.js` | 终端打印校验汇总 |
{#gradle-tasks-table .wide}

快速筛选 Lint 告警或失败单测断言：

```bash
./gradlew lintDebug --console=plain --no-daemon 2>&1 | grep -E "FAILURE|error:|warning:|^> Task"
grep -rn "<failure" app/build/test-results/testDebugUnitTest/
```

## ADB 安装、拉起与遥控器按键模拟

应用包名为 `com.livetv.android`，唯一对外导出的桌面入口为 `.MainActivity`；三个播放页 Activity 均声明为 `exported=false`（仅可通过 `adb shell` 调试权限直启）：

```bash
# 覆盖安装并启动自适应首页
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb shell am start -n com.livetv.android/.MainActivity

# 直启 Android TV 原生播放页（需传频道定位参数，否则进入空态提示）
adb shell am start -n com.livetv.android/.ui.tv.TvPlayerActivity \
  --es channel_id <CHANNEL_ID> --es channel_name <CHANNEL_NAME> --es stream_url <STREAM_URL>

# 直启手机 / 平板原生播放页
adb shell am start -n com.livetv.android/.ui.mobile.MobileNativePlayerActivity \
  --es channel_id <CHANNEL_ID> --es channel_name <CHANNEL_NAME> --es stream_url <STREAM_URL>

# 模拟电视遥控器方向键、确认键与返回键
adb shell input keyevent KEYCODE_DPAD_DOWN
adb shell input keyevent KEYCODE_DPAD_CENTER
adb shell input keyevent KEYCODE_BACK
```

## 播放页 Intent Extra 与状态恢复契约

跨页面跳转或调试直启播放页时，参数键名与恢复优先级统一遵循下表：

| 常量归属 | 实际字符串键名 | 作用说明 |
|---|---|---|
| `NativePlayerHostActivity.EXTRA_CHANNEL_ID` | `channel_id` | 原生播放页目标频道 ID（优先在内存目录中匹配完整频道信息） |
| `NativePlayerHostActivity.EXTRA_STREAM_URL` | `stream_url` | 播放流地址（仅当非空且 ID 未命中目录时用于回退匹配，空串一律忽略防串台） |
| `NativePlayerHostActivity.EXTRA_CHANNEL_NAME` | `channel_name` | 频道显示名称（ID 与地址均未命中目录时，兜底构造临时单频道） |
| `STATE_CURRENT_CHANNEL_ID` | `current_channel_id` | 屏幕旋转或后台进程重建时保存的当前频道 ID，**恢复优先级高于初始 Intent** |
| `CctvWebPlayerActivity.EXTRA_CHANNEL_ID` | `com.livetv.android.extra.CCTV_CHANNEL_ID` | 手机端央视网页播放页目标频道 ID |
| `CctvWebPlayerActivity.EXTRA_CHANNEL_NAME` | `com.livetv.android.extra.CCTV_CHANNEL_NAME` | 手机端央视网页播放页频道名称 |
| `PlayerTransitionAndPipPolicy.EXTRA_ENTRY_ORIENTATION` | `com.livetv.android.extra.ENTRY_ORIENTATION` | 手机端跨引擎切台的精确进场方向（对应 `ROTATION_0/90/180/270` 映射出的 `PORTRAIT/LANDSCAPE/REVERSE_PORTRAIT/REVERSE_LANDSCAPE`），目标页 `setContentView` 前应用以防 180° 翻转 |
| `PlayerTransitionAndPipPolicy.EXTRA_PREFERRED_ORIENTATION` | `com.livetv.android.extra.PREFERRED_ORIENTATION` | 手机端跨引擎切台窗口稳定后恢复的连续旋转策略方向（如 `SENSOR_LANDSCAPE` 或用户在原页锁定的方向） |
| `PlayerTransitionAndPipPolicy.EXTRA_FROM_CROSS_SWITCH` | `com.livetv.android.extra.FROM_CROSS_SWITCH` | 标记本次启动来自跨引擎无缝切台，触发消费暂存尾帧 Bitmap |
{#intent-extra-contract-table .wide}

## `LTV.*` 分模块结构化日志抓取

业务日志统一经 `domain/logging/LogSink` 输出：Debug 包默认开启全部模块标签，Release 包自动剥离 `Debug` / `Info` 级别日志；所有 URL 与重定向地址均经过 `LogSanitizer` 剥离查询参数（仅保留协议、域名与路径），请求头仅打印数量与键名。

| `LogTag` 枚举 | Logcat 标签名 | 覆盖的业务范围 |
|---|---|---|
| `PLAYER` | `LTV.Player` | `PlayerManager` 会话起播、403 续期重解析、退避重试与致命错误 |
| `HTTP` | `LTV.Http` | `ScopedHeaderDataSourceFactory` 的 3xx 跳转跟随与 Host 白名单请求头过滤 |
| `MGTV` | `LTV.Mgtv` | MGTV 目录抓取、流解析耗时与白盒选源结果 |
| `CCTV` | `LTV.Cctv` | CCTV 本地 VDN 鉴权流解析与分片实时解密状态 |
| `CCTV_WEB` | `LTV.CctvWeb` | 手机端央视网页容器预建连、预热槽晋升、2 秒旧槽保活与销毁生命周期 |
| `WEB_CACHE` | `LTV.WebCache` | 央视核心 `.js` / `.wasm` 内存 LRU 缓存命中与后台预拉取统计 |
| `AD_KWS` | `LTV.AdKws` | `sherpa-onnx` 离线关键词推理耗时告警与 `AdMuteStateMachine` 静音状态跃迁 |
| `UI_TV` | `LTV.UiTv` | 电视端浏览页焦点与遥控器交互事件 |
| `UI_MOBILE` | `LTV.UiMobile` | 手机端触控浮层、画中画状态与加载过渡遮罩 |
{#logcat-tag-table .wide}

常用抓日志命令（复现问题前务必先执行 `adb logcat -c` 清空旧日志）：

```bash
# 实时查看全部 LTV.* 业务日志
adb logcat -c && adb logcat -v time -s LTV.Player:D LTV.Http:D LTV.Mgtv:D LTV.CctvWeb:D LTV.WebCache:D LTV.AdKws:D LTV.UiTv:D LTV.UiMobile:D *:S

# 只盯 MGTV 选源解析与 302 跳转链路
adb logcat -c && adb logcat -v time -s LTV.Mgtv:D LTV.Http:D *:S

# 只盯端侧广告语音检测与自动静音状态机
adb logcat -c && adb logcat -v time -s LTV.AdKws:D *:S

# 导出全量日志到本地临时目录（.tmp/ 已加入 .gitignore，严禁提交日志文件）并筛查崩溃栈
mkdir -p .tmp && adb logcat -d -v time > .tmp/logcat.txt
grep -E "E/|W/|FATAL|AndroidRuntime" .tmp/logcat.txt | tail -200
```

工具链版本与运行期时间阈值请查阅姊妹篇[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})；存储落点见[数据架构的存储边界总表]({{< relref "/docs/develop/data#storage-boundary-table" >}})。
