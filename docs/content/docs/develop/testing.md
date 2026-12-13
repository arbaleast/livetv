---
title: 测试体系与真机回归
linkTitle: 测试与回归
description: 如何秒级运行纯 JVM 单测、5 类架构与合规守卫测试各自保护什么红线，以及哪些改动必须上真机验证
weight: 70
aliases: ["/docs/testing", "/docs/dev/testing"]
---

LiveTV 的测试策略非常务实：**把 90% 的分支逻辑抽进不依赖 Android 的纯 Kotlin 类，用本地秒级跑完的纯 JVM 单元测试（L1）锁死；把纯 JVM 测不到的焦点、渲染与系统交互浓缩成一份精简的手动真机回归清单（L3）。** 当前仓库不引入重型的模拟器仪器测试（L2，无 `app/src/androidTest` 源集）。

## 快速跑通测试：日常反馈 vs 交付前全量

日常改某一个模块时，只跑受影响的测试类，两三秒即可拿到结果；准备提交代码前，再跑一次全量门禁（所有命令统一附带 `--console=plain --no-daemon`）：

```bash
# 1. 日常最快反馈：只跑单个测试类或通配符匹配的测试集
./gradlew testDebugUnitTest --tests "*RetryPolicyTest" --console=plain --no-daemon

# 2. 跑完全部纯 JVM 单元测试（位于 app/src/test/）
./gradlew testDebugUnitTest --console=plain --no-daemon

# 3. 交付前强制全量门禁：静态检查 + 全量单测 + 构建 arm64 Debug APK
./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon
```

如果单测失败，可在 `app/build/reports/tests/testDebugUnitTest/index.html` 查看可视化报告，或直接用 `grep -rn "<failure" app/build/test-results/testDebugUnitTest/` 定位失败断言。

## 现有 L1 单元测试全景

当前 `app/src/test/` 下共有 **66 个测试类、508 个 `@Test` 用例**（可通过 `find app/src/test -name "*Test.kt" | wc -l` 与 `grep -rn "@Test" app/src/test | wc -l` 现场复核），按七个顶层包覆盖全部核心策略：

| 测试包路径 | 测试类数 | 核心覆盖内容与代表测试类 |
|---|---|---|
| `data/`（`cctv` / `mgtv` / `update`） | 13 | MGTV MD5 签名黄金向量（`MgtvSignerTest`）、白盒选源过滤（`MgtvSourceSelectorTest`）、本地回环 HTTP 客户端、CCTV JSON 解析、应用更新清单与镜像策略 |
| `domain/`（`repository` / `stream` / `logging` / `model`） | 12 | 双槽异步乱序合并（`CompositeCatalogCoordinatorTest`）、分类去重（`ChannelCatalogMergerTest`）、临期主动刷新与 403/429 快速失败（`StreamRefreshCoordinatorTest`）、Host 后缀伪造拦截（`HeaderHostPolicyTest`）、日志 URL 脱敏 |
| `webplayer/` | 13 | 预建连单次触发（`CctvWebWarmupTest`）、16 MB 内存 LRU 缓存命中与超限淘汰（`CctvWebStaticResourceCacheTest`）、切台代次单调防抖（`CctvWebSwitchGenerationTest`）、选台路由动作与 4K 轮播池 |
| `ui/`（`mobile` / `shared`） | 10 | 手机网格列数与 dp 阈值（`MobileChannelListTest`）、浮层自动隐藏策略、画中画准入与极端宽高比钳制（`PlayerTransitionAndPipPolicyTest`）、选台抽屉分组模型 |
| `util/` | 9 | TV / 触控设备判定、遥控器按键分发（`PlayerKeyPolicyTest`）、300ms 连按防抖（`TvZapDebouncePolicyTest`）、刷新焦点恢复、亮度音量手势数学计算、超分档位策略 |
| `player/` | 8 | 纯策略层零 Android 依赖扫描（`PlayerLayerPurityTest`）、播放状态机归约（`PlaybackReducerTest`）、退避重试与切备用源（`RetryPolicyTest`）、首尾循环切台、广告静音状态机 |
| `media/` | 1 | 端侧广告关键词检测模型资产完整性校验（`AdKwsAssetsTest`） |

## 五道自动化「架构与合规守卫」

除了常规的输入输出测试，仓库里还有五组专门**扫描源码文本或资源文件**的[守卫测试]({{< relref "/docs/glossary#term-guard-test" >}})和一组算法[黄金向量]({{< relref "/docs/glossary#term-golden-vector" >}})。新同学改代码不小心越界时，它们会直接报错指明违规文件：

| 守卫测试类 | 它在保护什么红线？ | 什么时候会报错失败？ |
|---|---|---|
| `player/PlayerLayerPurityTest` | `player/` 包（除 `PlayerManager.kt` 外）必须保持 100% 纯 Kotlin | 在 `player/` 下的策略文件里写了 `import android.*` 或 `import androidx.media3.*`，或者新增了未登记到白名单的文件 |
| `data/cctv/CctvCatalogSourceGuardTest` | CCTV 随包目录只存静态元数据，严禁夹带流地址或凭据 | 在 `data/cctv/*.kt` 或 `assets/cctv_channels.json` 里出现了 `http(s)://`、`streamUrl`、IP 地址或硬编码频道表 |
| `data/mgtv/MgtvEndpointsTest` | MGTV 数据层只走动态签名，严禁残留抓包隐私或写死签名 | 在 `data/mgtv/*.kt` 源码里检出了 32 位十六进制疑似 `sign` 字面量、IP 地址、`Cookie`、`ftc=` 等抓包痕迹 |
| `webplayer/CctvWebPrototypeGuardTest` | 隔离 WebView 播放器的安全配置与资源边界 | 破坏了 WebView 容器的域名限制或安全开关约定 |
| `ui/mobile/MobileHomeLayoutGuardTest` | 手机触控首页布局契约与双栏/单栏组件完整性 | 误删或改坏了手机首页 XML 布局中的关键触控容器与无障碍属性 |
| `data/mgtv/MgtvSignerTest` | 本地签名结果与独立参考实现的[黄金向量]({{< relref "/docs/glossary#term-golden-vector" >}})完全一致 | 无意中改动了参数排序、空字符串拼接、盐值位置或大小写格式 |

## 编写新 L1 单测的五条铁律

往 `app/src/test/` 新增单元测试时，必须遵守以下写法规范：

1. **期望值写死字面量**：断言中直接写具体期望结果（如 `assertEquals(2, categories.size)`），严禁把被测函数再调一遍算期望值。
2. **用强断言替代弱断言**：直接断言返回对象的状态枚举、字段值与列表顺序，不要只写 `assertNotNull` 或 `assertTrue(list.size >= 0)` 敷衍过关。
3. **只 Mock 外部边界**：网络套接字（本地测试统一用 `ServerSocket` 绑定 `127.0.0.1` 随机端口离线回环，不访问外网）、时钟（注入 `Clock` 接口模拟过期）可以替换；被测类的纯业务逻辑严禁 Mock。
4. **先红后绿**：先确认测试在未修复/空实现上确实会失败，再写实现代码让它变绿，防止写出永远通过的假测试。
5. **留意 `org.json` 测试依赖**：Android SDK 自带的 `android.jar` 里 `JSONObject` 只是一层抛 `not mocked` 异常的空壳，本工程已在 `app/build.gradle.kts` 引入 `testImplementation("org.json:json:20231013")`（仅测试期生效，不进 APK），因此纯 JVM 单测可以直接运行真实的 JSON 解析器。

## 强制真机回归清单（L3）

以下六类改动涉及 Android 视图树事件竞争、硬件解码、OpenGL 渲染或 Activity 转场时序，**纯 JVM 单测在原理上无法覆盖**。只要触碰了对应模块，就必须装到真机上逐项勾选验证，并在提交说明中注明：

| 你改动了哪里 | 真机必验动作与合格标准 |
|---|---|
| **双端入口分流（`MainActivity` / `DeviceUtils`）** | 手机打开直接进触控频道墙且按返回直接回桌面（无残留空白页）；电视打开进 Leanback 横向行且自动锁横屏 |
| **遥控器按键与防抖（`TvPlayerActivity` / `PlayerKeyPolicy`）** | 正常播放按上下键能连续切台（连按 5 下只在停手 0.3 秒后拉流 1 次，且控制条不自动乱弹）；按确认呼出控制条后，上下键在按钮间移动焦点而不再切台；按返回先关选台栏/控制条，再按才退出播放页 |
| **状态提示与错误重试** | 切台瞬间左上角「已切换到：xxx」提示清晰可见并在数秒后自动消失；断网触发错误卡后按确认键（或手机点重试）能立即重连，恢复出画后屏幕上无残留的「重试」按钮 |
| **手机旋转与画中画（`MobileNativePlayerActivity`）** | 横竖屏切换不中断直播、不回退到刚进页时的旧频道，挖孔屏与底部手势条无遮挡；播放出画后点小窗能正常悬浮，未出画或报错时点小窗有友好提示且不崩溃 |
| **CCTV 网页容器与跨引擎切台（`webplayer/`）** | 手机上 CCTV 1–17 画面铺满无外围网页杂项；切台后 2 秒内回切瞬开；从 CCTV 抽屉点 MGTV 频道（及反向切换）过渡无黑屏闪烁、绝不出现两个频道同时出声 |
| **Anime4K 超分与广告静音（`media/`）** | 切换「超分关 / AI 超分 / AI 强力」画面实时变化、视频信息面板帧率正常；广告静音触发后按机身音量加键能立刻恢复声音 |

真机排查时如何清空历史日志并按 `LTV.*` 模块过滤抓日志，请直接查阅[构建、调试与日志命令速查]({{< relref "/docs/reference/commands" >}})。
