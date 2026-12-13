---
title: "测试策略与边界"
linkTitle: "测试策略与边界"
description: "纯 JVM 单测分层、守卫测试与黄金向量、真机回归边界，以及改动对应的回归决策"
weight: 100
aliases: ["/docs/dev/testing"]
---

LiveTV 把核心逻辑压到纯 JVM 可测层，只有真正碰 Android 框架与真机时序的部分才下沉到设备验证。这篇讲清分层、现有用例分布、守卫与黄金向量机制，以及哪类改动必须真机；状态与数据流见[架构与数据流]({{< relref "/docs/architecture" >}})。现行基线经现场复核为 66 个测试类 / 508 个用例，全部位于 `app/src/test/`。

## 从改动到交付：验证流水线

先看验证顺序，再拆每层。

```
代码改动
  └→ 本地静态检查 + 编译（check_docs / lint / assemble）
       └→ 纯 JVM 单元测试（快、可离线、秒级）
            └→ 真机验证（播放 / 尾帧 / 焦点 / 超分）
                 └→ 交付前全量回归
```

默认从最便宜的一层开始：纯 JVM 单测不依赖模拟器与设备、秒级完成，覆盖解析、合并、状态机与策略；只有焦点、渲染、解码、系统交互这类无法在 JVM 表达的行为才需要真机。越往上越慢、越接近真实，因此把能在下层拦住的问题尽量拦在下层。下面按层拆开。

## 测试分层与职责

三层各管一段，职责不重叠；判定标准是被测逻辑不碰 Android framework 就写 L1，一旦用到 `Context` / `View` / `Uri` / `Handler`，要么改写成纯函数或注入接口，要么升级到 L2。`connectedAndroidTest` 依赖已连接设备，未接设备时不要承诺它能跑，L1 不需要设备。

| 层级 | 运行环境 | 覆盖对象 | 现状 |
|---|---|---|---|
| L1 纯 JVM 单测 | 本地 JVM | 数据解析与签名、目录合并、状态机、重试与导航、WebView 纯策略 | 已建立，66 类 / 508 用例 |
| L2 仪器测试 | 模拟器/真机 | View 渲染、Leanback 焦点、Activity 生命周期 | 未建立，无 `app/src/androidTest` 源集与 `androidx.test` 依赖 |
| L3 真机验收 | 真实 TV / 手机 | 遥控器手感、直播流解码、控制器可见性、状态文案 | 手动执行，无自动化 |

现场计数命令见下文「运行命令」，数字易变时以现场统计为准，不硬记。

## 现有单测全景

按包归类当前 `app/src/test/` 下真实存在的测试类，每类只列代表；按包分布能看出每层的测试密度，也方便改动某模块时快速定位该跑哪些用例。

| 包 | 类数 | 代表测试类 |
|---|---|---|
| `data/cctv/`、`data/mgtv/`、`data/update/` | 13 | `data/mgtv/MgtvSignerTest`、`data/cctv/CctvChannelCatalogTest`、`data/update/AppUpdatePolicyAndParserTest` |
| `domain/repository/`、`domain/stream/`、`domain/model/`、`domain/logging/` | 12 | `domain/repository/CompositeCatalogCoordinatorTest`、`domain/stream/StreamRefreshCoordinatorTest`、`domain/logging/LogSanitizerTest` |
| `player/` | 8 | `player/PlayerLayerPurityTest`、`player/RetryPolicyTest`、`player/PlaybackReducerTest`、`player/AdMuteStateMachineTest` |
| `ui/mobile/`、`ui/shared/` | 10 | `ui/mobile/MobileHomeLayoutGuardTest`、`ui/shared/PlayerTransitionAndPipPolicyTest`、`ui/shared/ChannelDrawerModelTest` |
| `util/` | 9 | `util/DeviceUtilsTest`、`util/TvChannelRoutePolicyTest`、`util/PlayerKeyPolicyTest`、`util/VideoEnhancePolicyTest` |
| `webplayer/` | 13 | `webplayer/CctvWebWarmupTest`、`webplayer/CctvWebStaticResourceCacheTest`、`webplayer/CctvWebSwitchGenerationTest` |
| `media/` | 1 | `media/AdKwsAssetsTest` |

- **路径口径**：`ChannelCatalogMergerTest`、`ChannelCatalogStoreTest`、`CompositeCatalogCoordinatorTest` 的真实路径在 `domain/repository/`，不在 `data/`；引用时按源码路径写。
- **选源覆盖**：选源策略单测覆盖合规放行、清晰度匹配与确定性回退，具体选源条件见[双源媒体管线]({{< relref "/docs/media-pipeline" >}})。

## 守卫测试与黄金向量

有一类测试以扫描源码或资源的方式强制架构与合规边界，另有一类用预先算好的输入输出对锁死算法；架构红线与签名算法一旦被无意改动，普通行为测试未必能立刻发现，守卫测试与黄金向量把它们变成硬性门禁，改坏即失败。

| 机制 | 测试类 | 守护内容 |
|---|---|---|
| 分层纯度守卫 | `player/PlayerLayerPurityTest` | 纯策略层零 Android / Media3 依赖，且 `player/` 目录集合固定 |
| 静态元数据守卫 | `data/cctv/CctvCatalogSourceGuardTest` | CCTV 静态清单只含元数据，无播放地址或凭据 |
| 端点白名单 | `data/mgtv/MgtvEndpointsTest` | MGTV 域名/端点白名单，防止私接外部地址 |
| WebView 边界 | `webplayer/CctvWebPrototypeGuardTest` | WebView 原型边界与隔离约束 |
| 触控首页隔离 | `ui/mobile/MobileHomeLayoutGuardTest` | 手机首页布局与触控隔离约束 |
| 签名黄金向量 | `data/mgtv/MgtvSignerTest` | 排序拼接、空串参与、参数顺序无关、32 位大写输出 |

- **黄金向量**：预先算好的输入输出对，用来锁死签名算法不被改动。
- **fail-closed 用例**：如 `data/mgtv/MgtvFailClosedHardeningTest`、`domain/stream/HeaderHostPolicyTest`，验证白名单之外一律拒绝；改动对应目录时最容易触发这些守卫。

## 真机验证边界

纯 JVM 单测在结构上无法覆盖、必须真机的行为集中在 Activity 与 Media3 之间的事件分发与时序问题、渲染与解码效果，纯 JVM 用例看不到，只能靠真机。

| 触发改动 | 必验项 |
|---|---|
| 播放页按键处理 | TV 与手机的 `dispatchKeyEvent` 都在 `onKeyDown` 之前拦截方向键/确认，不被 Media3 抢先吞掉 |
| 控制器可见性 | 切台后控制器不误弹；用户主动呼出后上下键在控制器内移动且不切台 |
| 状态文案顺序 | 切台提示可见并按时消失；错误态文案正确、无残留重试按钮 |
| 双端入口分流 | TV 进 Leanback 浏览页、触控设备进网格首页 |
| 触控布局与旋转 | 竖屏列数、挖孔屏避让、横竖屏旋转后分类与滚动位置保持 |
| 尾帧与超分 | 跨引擎切换无黑屏、单活跃引擎、画质增强档位观感 |

- **日志约定**：真机回归先清空日志再复现，日志抓取与装机见[环境搭建与日常开发]({{< relref "/docs/development" >}})。
- **实现约定**：UI 路由与焦点的实现约定见[UI 与双端路由]({{< relref "/docs/ui-routing" >}})。

## 改代码前须知与必跑决策

**容易踩的坑**：

1. 期望值硬编码字面量，不得调用被测逻辑再算一遍（否则断言恒真）。
2. 强断言具体值（状态、字段、顺序），禁止 `assertNotNull` 或 `assertTrue(x >= 0)` 这类弱断言。
3. mock 只挡网络、文件系统、时钟等外部依赖，被测单元的纯逻辑不许 mock。
4. 先红后绿：新测试必须先在旧实现上跑出失败，再让实现通过。
5. 不改旧断言凑绿：旧用例失败先怀疑实现或口径。
6. 纯 JVM 单测调用 `org.json` 会抛 `not mocked`；解析器实现需测试期依赖，见[环境搭建与日常开发]({{< relref "/docs/development" >}})。

**必跑验证决策表**：

| 改动类型 | 最小必跑 | 真机回归 |
|---|---|---|
| 纯策略 / 解析 / 合并 | 对应包的 L1 单测 + 相关守卫 | 否 |
| 签名 / 选源 / 端点 | 黄金向量 + fail-closed 用例 + 端点守卫 | 否 |
| 播放状态机 / 重试 / 切台 | `player/` 全部 L1 | 是，切台与异常恢复观感 |
| UI / 焦点 / 按键 / 旋转 | 对应 `util/`、`ui/` 策略单测 | 是，遥控器与触控各自回归 |
| 跨引擎 / 尾帧 / 超分 | 纯策略部分 L1 | 是，尾帧交接、单活跃引擎、画质观感 |
| 交付前 | lint + 全量 L1 + 编译 | 视改动范围补真机 |

**运行命令**：测试高频命令（单类、L1 全量）与实时基线统计如下；完整构建、日志与交付前全量命令见[环境搭建与日常开发]({{< relref "/docs/development" >}})。

```bash
./gradlew testDebugUnitTest --tests "*ChannelTest" --console=plain --no-daemon
./gradlew testDebugUnitTest --console=plain --no-daemon
find app/src/test -name "*Test.kt" | wc -l
grep -rn "@Test" app/src/test | wc -l
```

`--console=plain` 关进度条、`--no-daemon` 用干净进程，是本项目所有 Gradle 命令的强制参数。报告在 `app/build/reports/tests/testDebugUnitTest/index.html`，机器可读结果在 `app/build/test-results/testDebugUnitTest/*.xml`。L2 尚未建立、L3 无自动化，待实现方向见[路线图]({{< relref "/docs/roadmap" >}})。

继续深入可看[架构与数据流]({{< relref "/docs/architecture" >}})与[设计决策与取舍]({{< relref "/docs/design" >}})。
