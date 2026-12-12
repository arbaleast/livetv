---
title: "测试策略与边界"
linkTitle: "测试策略与边界"
description: "纯 JVM 单测分层、运行命令、测试包分布、源码守卫与真机回归清单，以及仪器测试的边界与当前基线"
weight: 110
aliases: ["/docs/dev/testing"]
---

> **读者与前提**：本文面向要写测试、评估改动风险的开发者，动手写第一个用例前先读本文。现行测试基线经现场复核为 **66 个测试类（含 `@Test` 的 `.kt` 文件）/ 508 个 `@Test` 用例**，全部位于 `app/src/test/`；状态与数据流见[架构与数据流]({{< relref "/docs/architecture" >}})。本文只列当前 `main` 上真实存在的用例，待实现的能力见[路线图]({{< relref "/docs/roadmap" >}})。

## 1. 总体策略

默认用**纯 JVM 单元测试**：不依赖模拟器、不依赖设备、秒级完成。只有真正无法在 JVM 上表达的（焦点、渲染、播放器解码、系统交互）才下沉到仪器测试或真机验收。

| 层级 | 运行环境 | 覆盖对象 | 现状 |
|---|---|---|---|
| L1 纯 JVM 单测 | 本地 JVM，`testDebugUnitTest` | 数据解析与签名、目录合并、状态机、重试与频道导航、CCTV WebView 纯策略 | **已建立**：66 个测试类 / 508 个用例（`app/src/test/`） |
| L2 仪器测试 | 模拟器/真机，`connectedAndroidTest` | View 渲染、Leanback 焦点、Activity 生命周期 | **未建立**：无 `app/src/androidTest` 源集、无 `androidx.test` 依赖 |
| L3 真机验收 | 真实 Android TV / 手机 | 遥控器手感、直播流解码、控制器可见性与状态文案 | **手动**：无自动化，见第 6 节 |

> `connectedAndroidTest` 依赖已连接的设备（`adb devices` 有输出），未接设备时不要承诺它能跑；L1 不需要设备。

## 2. 测试包分布

现场计数（`app/src/test/` 下含 `@Test` 的 `.kt` 文件），按包分布如下，合计 66 类：

| 包 | 类数 | 子类分布 | 代表测试类 |
|---|---|---|---|
| `data/` | 13 | `cctv/` 2、`mgtv/` 9、`update/` 2 | `data/mgtv/MgtvSignerTest`、`data/cctv/CctvChannelCatalogTest` |
| `domain/` | 12 | `logging/` 1、`model/` 1、`repository/` 3、`stream/` 7 | `domain/repository/CompositeCatalogCoordinatorTest`、`domain/stream/StreamRefreshCoordinatorTest` |
| `media/` | 1 | — | 媒体层纯策略测试 |
| `player/` | 8 | — | `player/PlayerLayerPurityTest`、`RetryPolicyTest` |
| `ui/` | 10 | `mobile/` 6、`shared/` 4 | `ui/mobile/MobileHomeLayoutGuardTest` |
| `util/` | 9 | — | `util/VideoEnhancePolicyTest`、`TvChannelRoutePolicyTest` |
| `webplayer/` | 13 | — | `webplayer/CctvWebWarmupTest`、`CctvWebStaticResourceCacheTest` |

> `ChannelCatalogMergerTest` 与 `CompositeCatalogCoordinatorTest` 的真实路径是 `domain/repository/`，不在 `data/` 下；引用时按源码路径写。

## 3. L1 分层与用例清单

以下均为 `app/src/test/` 下真实存在的测试类（按主题节选，完整清单以源码为准）。

### 3.1 `player/` 纯策略层

`player/` 下除 `PlayerManager.kt` 外全部是纯 Kotlin 策略层，**禁止引用 `android.*` / `androidx.media3.*`**。该约束由 `player/PlayerLayerPurityTest` 扫描源码强制执行，新增文件违反会直接测试失败。

| 测试类 | 覆盖 |
|---|---|
| `player/PlayerLayerPurityTest` | 架构约束：纯策略层源码零 `android.*` / `androidx.media3.*` 引用 |
| `player/RetryPolicyTest` | 候选源生成、主源重试退避、Failover 到备用源、全部耗尽、手动/切台重置、401/403/429 快速失败（不重试当前源、立即切源）与 500/503 仍走退避 |
| `player/PlaybackReducerTest` | 合法状态路径、非法转换保持原状态、Error 态忽略后续回调、致命错误、Released |
| `player/ChannelNavigatorTest` | id/streamUrl 定位、上下切台与首尾循环、单频道、空列表、分类扁平化 |
| `player/PlaybackErrorMapperTest` | HTTP 状态码（含 code=0 边界）、超时、网络、源解析、未知原因 |

### 3.2 数据层

| 测试类 | 覆盖 |
|---|---|
| `data/mgtv/MgtvSignerTest` | 签名算法黄金向量：排序拼接、空串参与、参数顺序无关、`_t` 变化即变、32 位大写十六进制输出 |
| `data/mgtv/MgtvSourceSelectorTest` | 白盒选源：放行合规 `.m3u8` + https（`cameraId=221 isp2p=1` 仍放行，`isp2p==0` 过滤已移除），拦截 HDCP / HTTP / 非 m3u8；清晰度优先与确定性回退 |
| `domain/repository/ChannelCatalogMergerTest` | CCTV 在前 / MGTV 在后、空分类丢弃、同分类 id 合并频道并按 `channel.id` 去重、单侧为空保留另一侧 |
| `domain/repository/CompositeCatalogCoordinatorTest` | 两源乱序到达不互相覆盖、单源失败保留另一槽、二次刷新保留另一源、回调仅在两侧完成后触发一次且此时 store 已更新 |
| `data/cctv/CctvChannelCatalogTest` | `cctv:` 频道/分类前缀、`streamUrl` 恒空、名称/Logo/EPG ID 映射、损坏 JSON 与缺字段 fail-closed |
| `data/cctv/CctvCatalogSourceGuardTest` | 源码守卫：`data/cctv/` 无播放地址/签名/凭据/IP/硬编码频道表；`assets/cctv_channels.json` 只含静态元数据 |

### 3.3 CCTV WebView 纯策略层（`webplayer/`）

| 测试类 | 覆盖 |
|---|---|
| `webplayer/CctvWebWarmupTest` | 官方 host 预连接仅触发一次、并发 `triggerOnce` 恰好执行一次、吞掉预连接异常与异步 runner 拒绝、仅移动端预热 |
| `webplayer/CctvWebStaticResourceCacheTest` | 仅放行官方 host 的 GET 核心 js/wasm、拒绝非 GET 与未知 host、MIME 解析、miss 返回 null 并记 missCount、`prefetchAsync` 填充缓存并拒绝超限条目 |
| `webplayer/CctvWebSwitchGenerationTest` | 初始 generation 非 current、快速连切使早前代失效、陈旧异步回调不能为新频道露出 overlay、并发 `nextGeneration` 严格唯一单调 |

## 4. 源码守卫测试

以下 5 个测试以"扫描源码/资源"方式强制架构与合规边界，改动对应目录时最容易触发失败：

| 守卫测试 | 守护边界 |
|---|---|
| `player/PlayerLayerPurityTest` | `player/` 纯策略层零 Android / Media3 依赖 |
| `data/cctv/CctvCatalogSourceGuardTest` | `assets/cctv_channels.json` 只含静态元数据，无播放地址/凭据 |
| `data/mgtv/MgtvEndpointsTest` | MGTV 域名/端点白名单，防止私接外部地址 |
| `webplayer/CctvWebPrototypeGuardTest` | WebView 原型边界与隔离约束 |
| `ui/mobile/MobileHomeLayoutGuardTest` | 手机首页布局与触控隔离约束 |

现行目录只有 CCTV 静态元数据 + MGTV 公开目录两源，见[媒体管线]({{< relref "/docs/media-pipeline" >}})。

## 5. 运行命令

```bash
./gradlew testDebugUnitTest --tests "*ChannelTest" --console=plain --no-daemon      # 单类测试
./gradlew testDebugUnitTest --console=plain --no-daemon                              # L1 全量单测
./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon      # 交付前全量校验
./gradlew connectedAndroidTest --console=plain --no-daemon                           # L2（需先 adb devices 有设备）
```

`--console=plain` 关闭进度条与光标动画，日志可 pipe/归档；`--no-daemon` 每次用干净进程构建，避免守护进程累积状态影响可复现性。两者是本项目所有 Gradle 命令的强制参数。

实时核对当前基线（数字易变，优先现场统计而非硬记）：

```bash
find app/src/test -name "*Test.kt" | wc -l   # 测试类数
grep -rn "@Test" app/src/test | wc -l        # @Test 用例数
```

报告位置：`app/build/reports/tests/testDebugUnitTest/index.html`；机器可读结果：`app/build/test-results/testDebugUnitTest/*.xml`。Gradle 成功时不打印用例数，CI 靠汇总 XML 计数。

## 6. 什么写成 L1，以及写法规则

> **判定标准**：被测逻辑不碰 Android framework 才写 L1。一旦用到 `Context`/`View`/`Uri`/`Handler`，要么改写为纯函数 / 注入接口，要么升级到 L2。
>
> **适合 L1 的主题**：数据解析、目录合并、状态流转、重试 / Failover、频道导航、错误分类、模型语义、请求头隔离与快照语义。

强制规则：

1. **期望值硬编码字面量**，不得调用被测逻辑再算一遍（否则断言恒真）。
2. **强断言**：断言具体值（状态、字段、顺序），禁止 `assertNotNull` / `assertTrue(x >= 0)` 这类弱断言。
3. **mock 只挡外部依赖**：网络、文件系统、时钟可 mock；被测单元的纯逻辑不许 mock。
4. **先红后绿**：新测试必须先在旧实现/空实现上跑出失败，再让实现通过。
5. **不改旧断言凑绿**：旧用例失败先怀疑实现或口径。

> **异常处理 · `org.json`**：Android 的 `android.jar` 只是编译期桩，纯 JVM 单测直接调用 `org.json` 会抛 `Method ... not mocked`。凡用 `org.json` 实现解析器，须在 `app/build.gradle.kts` 加测试期依赖 `testImplementation("org.json:json:20231013")`（不进 APK）。

## 7. 真机回归清单（手动，强制）

纯 JVM 单测在结构上无法发现 Activity 与 Media3 之间的事件/时序问题。以下改动**必须真机验证**：

| 触发改动 | 必验项 |
|---|---|
| 播放页按键处理 | TV 端 `dispatchKeyEvent` 与手机端 `dispatchKeyEvent` 在 `onKeyDown` 之前拦截方向键/OK，不被 Media3 抢先吞掉 |
| 控制器可见性 | 切台后控制器不误弹；用户主动呼出后上下键在控制器内移动且不切台；Back 只关控制器再退出 |
| 状态文案顺序 | "已切换到：xxx"提示在切台后可见并能按时消失；错误态文案正确、无残留重试按钮 |
| `MainActivity` 分流 | TV 设备进 Leanback 浏览页、触控设备进 `MobileMainActivity` 网格首页 |
| `ui/mobile/` 布局 | 竖屏列数、挖孔屏/安全区避让、横竖屏旋转后分类与滚动位置保持、顶栏收起/唤回 |

> 真机回归先 `adb logcat -c` 再复现；日志抓取与装机见[环境、构建与调试]({{< relref "/docs/development" >}})。UI 路由与焦点的实现约定见[UI 路由]({{< relref "/docs/ui-routing" >}})。

## 8. 边界与现状

- **L2 未建立**：当前没有 `app/src/androidTest` 源集，也没有 `androidx.test` / espresso 依赖；引入属新增依赖，需单独论证（归入[路线图]({{< relref "/docs/roadmap" >}})）。
- **L3 无自动化**：真实遥控器手感、直播流解码、长期稳定性靠手动验收，纯 JVM 用例不可替代。
- 当前基线 **66 个测试类 / 508 个用例**，以 `app/src/test/` 现场计数为准。

## 前置阅读 / 下一步

- **前置阅读**：[环境、构建与调试]({{< relref "/docs/development" >}})、[架构与数据流]({{< relref "/docs/architecture" >}})
- **下一步**：[路线图]({{< relref "/docs/roadmap" >}})、[UI 路由]({{< relref "/docs/ui-routing" >}})
