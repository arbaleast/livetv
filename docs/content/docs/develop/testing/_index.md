---
title: 测试体系与真机回归
linkTitle: 测试与回归
description: 纯 JVM 单测、源码守卫与真机验证三层的分工、跑法，以及哪些改动必须上真机回归
weight: 70
aliases: ["/docs/testing", "/docs/dev/testing"]
---

点播多源专项验收、脱敏 Fixture 规范、稳定性矩阵与外部站点实测见[点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})。

## 快速跑通测试

所有测试与构建命令统一附带 `--console=plain --no-daemon`，完整的构建、单测、Lint 命令表与报告路径见[命令、日志与参数速查]({{< relref "/docs/reference/commands" >}})；本节只讲测试分层与真机门禁。失败定位可用可视化报告 `app/build/reports/tests/testDebugUnitTest/index.html`，或命令行 `grep -rn "<failure" app/build/test-results/testDebugUnitTest/`。

## 测试分层

LiveTV 是单 `app` 模块。直播画质与切台时序在模拟器上容易失真，故直播链路不设模拟器仪器测试中间层；点播线路选源与播放接缝另有一组 `app/src/androidTest` 仪器测试，用本地回环假服务在真机验证。三层按“底层便宜确定就多写、顶层慢而脆就少而精”划分，遵循[测试金字塔](https://developer.android.com/training/testing/fundamentals/strategies)：底座 L1 锁分支逻辑，中层守卫锁结构红线，塔尖 L3 锁 L1 触达不到的硬件行为。

### L1 单元测试

`app/src/test/` 现有约 192 个测试类、1600 余个 `@Test`（复核命令：`find app/src/test -name "*Test.kt" | wc -l`、`grep -rn "@Test" app/src/test --include="*.kt" | wc -l`，数字随迭代增长，以复核命令为准），按源码顶层包覆盖全部核心策略：

| 测试包路径 | 测试类数 | 核心覆盖内容与代表测试类 |
|---|---|---|
| `data/`（`cctv` / `mgtv` / `update` / `vod`） | 28 | MGTV MD5 签名黄金向量（`MgtvSignerTest`）、白盒选源过滤（`MgtvSourceSelectorTest`）、本地回环 HTTP 客户端、CCTV VDN 签名黄金向量与鉴权解析（`CctvDnSignerTest` / `CctvDnAuthResponseTest` / `CctvDnStreamResolverTest`）、央视节目单解析与多日缓存合并（`CctvEpgRepositoryTest`）、频道名录与应用更新清单、点播发现与提供者适配（`VodCatalogTest` / `XingfanAdapterLoaderTest` / `VodStabilityConcurrencyTest`） |
| `domain/`（`repository` / `stream` / `logging` / `model` / `epg` / `vod` / `vod/ui`） | 25 | 双槽异步乱序合并（`CompositeCatalogCoordinatorTest`）、分类去重（`ChannelCatalogMergerTest`）、临期主动刷新与 403/429 快速失败（`StreamRefreshCoordinatorTest`）、节目单时间对位（`CctvEpgScheduleTest`）、Host 后缀伪造拦截（`HeaderHostPolicyTest`）、日志 URL 脱敏、点播协议 / 解析 / 会话与界面归约（`XingfanParserTest` / `VodProtocolTest` / `VodUiReducerTest` / `VodCatalogGenerationPolicyTest`） |
| `webplayer/` | 12 | 预建连单次触发（`CctvWebWarmupTest`）、16 MB 内存 LRU 缓存命中与超限淘汰（`CctvWebStaticResourceCacheTest`）、切台代次单调防抖（`CctvWebSwitchGenerationTest`）、选台路由动作与 4K 洗牌袋选集纯函数（`Cctv4kVodPoolTest`） |
| `util/` | 21 | TV / 触控设备判定、遥控器按键分发（`PlayerKeyPolicyTest`）、300 ms 连按防抖（`TvZapDebouncePolicyTest`）、双端节目单展示策略（`TvEpgGuidePolicyTest` / `MobileEpgGuidePolicyTest`）、刷新焦点恢复、亮度音量手势数学计算、超分档位策略 |
| `ui/`（`mobile` / `shared` / `vod`） | 13 | 手机网格列数与 dp 阈值（`MobileChannelListTest`）、浮层与节目单抽屉状态机（`MobilePlayerChromePolicyTest`）、画中画准入与极端宽高比钳制（`PlayerTransitionAndPipPolicyTest`）、选台抽屉分组模型、点播导航持有者（`VodNavigationHolderTest`） |
| `player/` | 8 | 纯策略层零 Android 依赖扫描（`PlayerLayerPurityTest`）、播放状态机归约（`PlaybackReducerTest`）、退避重试与切备用源（`RetryPolicyTest`）、首尾循环切台、广告静音状态机 |
| `media/` | 5 | CCTV 分片解密后缀策略与分段缓冲（`CctvDecryptPolicyTest` / `CctvDecryptBufferTest`）、端侧广告关键词检测模型资产完整性校验（`AdKwsAssetsTest`）、点播数据源与客户端错误快速失败钩子（`VodMediaHooksTest` / `VodStabilityHttpPolicyTest`） |

`app/src/androidTest/` 另有 4 个点播文件：2 个仪器测试类（`VodLoopbackDataSourceInstrumentedTest` 10 例、`VodPlayerManagerInstrumentedTest` 8 例，共 18 个用例）与 2 个回环基础设施类（`VodLoopbackServer` / `VodLoopbackTls`，不产生用例）；在真机用本地回环假服务验证线路选源与播放器接缝，见下文 L3 与仪器测试小节。

#### 4K 洗牌袋选集的纯函数测试口径

`Cctv4kVodPool` 的选集与状态推进是纯 Kotlin 函数（`webplayer` 包、零 `android.*` 依赖、`Random` 从外部注入），`Cctv4kVodPoolTest` 全部针对纯函数，不依赖 Android 运行环境。该测试类覆盖：空池返回 `null` 且快照不变、单条池恒返回唯一项、2 条池连续 12 次严格交替无相邻重复、固定 `Random` 下构造新袋首条等于 `lastUrl` 时断言交换下标落在 `[1, size-1]` 且多组种子下不恒为 1、含失效 URL 的旧袋抽取结果始终属于当前有效池、`avoidLast = false` 跳过交换仍消耗袋子推进快照、抽取后旧快照字段未变且新旧快照不共享可变列表。纯度由 `CctvWebPrototypeGuardTest` 的源码守卫与该纯 JVM 单测共同保证；选集状态推进逻辑与五个入口见[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})。

### 单元测试编写铁律

新增单测遵守以下写法，让断言真实、可回归、不自我欺骗：

1. **期望值写死字面量**：断言直接写具体结果（如 `assertEquals(2, categories.size)`），严禁把被测函数再调一遍算期望值。
2. **用强断言替代弱断言**：直接断言状态枚举、字段值与列表顺序，不要只写 `assertNotNull` 或 `assertTrue(list.size >= 0)` 敷衍过关。
3. **只 Mock 外部边界**：网络套接字（本地测试统一用 `ServerSocket` 绑定 `127.0.0.1` 随机端口离线回环，不访问外网）、时钟（注入 `Clock` 接口模拟过期）可替换；被测类纯业务逻辑严禁 Mock。
4. **先红后绿**：先确认测试在未修复/空实现上确实失败，再写实现让它变绿，防止写出永远通过的假测试。
5. **留意 `org.json` 测试依赖**：Android SDK 的 `android.jar` 里 `JSONObject` 是抛 `not mocked` 异常的空壳，本工程已在 `app/build.gradle.kts` 引入 `testImplementation("org.json:json:20231013")`（仅测试期生效，不进 APK），故纯 JVM 单测可直接运行真实 JSON 解析器。

### 守卫测试

输入输出测试锁不住不改变功能输出的结构性违规（代码越界、夹带真实凭据）——这类违规功能照常跑通，输入输出测试看不出异常，却会破坏分层边界或泄露秘密。下述扫描源码文本与资源文件的守卫测试补这个盲区，越界即报错并指明违规文件（[守卫测试]({{< relref "/docs/appendix/glossary#term-guard-test" >}})）；完整守卫清单以源码为准，下表列出代表项。点播领域与归约层的纯 Kotlin 约束由 `PlayerLayerPurityTest` 递归扫描 `domain/vod/` 一并拦截：

| 守卫测试类 | 保护什么红线 | 什么时候失败 |
|---|---|---|
| `player/PlayerLayerPurityTest` | `player/` 包（除 `PlayerManager.kt` 外）与 `domain/`（含 `domain/vod/`、`domain/vod/ui/`）必须保持 100% 纯 Kotlin | 策略文件里写了 `import android.*` / `import androidx.media3.*`，或新增未登记白名单的文件 |
| `data/cctv/CctvCatalogSourceGuardTest` | CCTV 名录类只存静态元数据；鉴权协议类只能带公开端点与固定盐，均不得夹带真实凭据 | 名录源码或 `assets/cctv_channels.json` 出现 `http(s)://` / `streamUrl` / 签名 / 凭据 / 频道名表；或 `CctvDn` 鉴权源码出现 `Cookie` 头、IP 地址、硬编码频道名表，或除官方公开固定盐外的 32 位十六进制疑似签名值 |
| `data/mgtv/MgtvEndpointsTest` | MGTV 数据层只走动态签名，严禁残留抓包隐私或写死签名 | `data/mgtv/*.kt` 检出 32 位十六进制疑似 `sign` 字面量、IP 地址、`Cookie`、`ftc=` 等抓包痕迹 |
| `webplayer/CctvWebPrototypeGuardTest` | 隔离 WebView 播放器的安全配置与资源边界 | 破坏 WebView 容器的域名限制或安全开关约定 |
| `ui/mobile/MobileHomeLayoutGuardTest` | 手机触控首页布局契约与双栏/单栏组件完整性 | 改坏手机首页 XML 布局的关键触控容器与无障碍属性 |
| `data/mgtv/MgtvSignerTest` | 本地签名与独立参考实现的[黄金向量]({{< relref "/docs/appendix/glossary#term-golden-vector" >}})完全一致 | 无意改动参数排序、空字符串拼接、盐值位置或大小写格式 |

### L3 真机验证

Activity 转场、视图树竞争、硬件解码、OpenGL 渲染只在真机发生，L1 与守卫原理上碰不到——这是 L3 存在的唯一理由。

真机验证不可靠的根因与对策，按因果链排列便于对照排查：

| 因为（根因） | 导致（后果） | 所以（切断手段） | 从而（效果） |
|---|---|---|---|
| 异步与后台工作未结束就断言 | 数据未到、控件未出现，同代码时过时挂 | 等真实条件：Espresso `IdlingResource`、Compose `waitUntil` | 断言永远发生在事情做完之后，结果不看时序运气 |
| 动画与转场还在移动容器 | 控件在屏幕上却点不到 | 关动画：`animationsDisabled = true`，操作前确认稳定态 | 控件位置固定，点击落在预期目标 |
| 上一轮状态没清 | 单跑通过、连跑偶发失败 | 隔离：Test Orchestrator + `clearPackageData` 每例清数据 | 每轮从同一初始态开始，前后轮互不影响 |
| 用了真实网络与真实时钟 | 外部波动导致同码不同结果 | 用 fake 数据源、注入测试 `Clock` | 结果只由被测行为决定，不受外部波动影响 |

前三条在本项目落地为轮询信号 / 确认稳定态 / 每轮清状态，第四条已在 L1 用回环与注入时钟解决。参照[大测试稳定性](https://developer.android.com/training/testing/instrumented-tests/stability)与[Espresso IdlingResource](https://developer.android.com/training/testing/espresso/idling-resource)。

> [!WARNING]
> 不要用固定延时（`Thread.sleep` 或 sleep 几秒碰运气）切断第一条因果。它没有消除竞态，只是把竞态变慢：快设备白等、慢设备仍不够，同一套延时在不同机器上表现相反。正确做法是等待真实条件：信号出现、Activity 切换、日志行计数变化。

#### 回归清单：何时必须上真机

真机成本高，因此只验证 L1 原理覆盖不到的四类改动：视图树竞争、硬件解码、OpenGL 渲染、Activity 转场时序。触碰下列模块时按“结构化信号优先”逐项验证，并在提交说明中注明：

| 改动模块 | 真机必验动作与合格标准 |
|---|---|
| **双端入口分流（`MainActivity` / `DeviceUtils`）** | 手机打开直接进触控频道墙且按返回直接回桌面（无残留空白页）；电视打开进 Leanback 横向行且自动锁横屏 |
| **遥控器按键与防抖（`TvPlayerActivity` / `PlayerKeyPolicy`）** | 正常播放按上下键能连续切台（连按 5 下只在停手 0.3 秒后拉流 1 次，控制条不自动乱弹）；按确认呼出控制条后上下键在按钮间移焦点而不再切台；按返回先关选台栏 / 节目单 / 控制条再退出播放页 |
| **状态提示与错误重试** | 切台瞬间左上角“已切换到：xxx”提示清晰可见并数秒后自动消失；断网触发错误卡后按确认键（或手机点重试）立即重连，恢复出画后无残留“重试”按钮 |
| **手机旋转与画中画（`MobileNativePlayerActivity`）** | 横竖屏切换不中断直播、不回退到旧频道，挖孔屏与底部手势条无遮挡；出画后点小窗能悬浮，未出画或报错时点小窗有友好提示且不崩溃 |
| **CCTV 网页容器与跨引擎切台（`webplayer/`）** | 手机 CCTV-4K 进 `CctvWebPlayerActivity` 且画面铺满无网页杂项；连续进入 CCTV-4K 时节目按洗牌袋换期且一个周期内不重复，退出重进、切台再切回延续同轮袋子；抽屉切 CCTV 1–17 后 `topResumedActivity` 变 `MobileNativePlayerActivity` 且“分片解密完成”计数增长；切台 2 秒内瞬开；跨 CCTV / MGTV 无黑屏闪烁、无两个频道同时出声 |
| **Anime4K 超分与广告静音（`media/`）** | 切换“超分关 / AI 超分 / AI 强力”画面实时变化、视频信息面板帧率正常；广告静音触发后按机身音量加键立刻恢复声音 |
| **点播入口与三级宿主（`ui/vod/`）** | 入口按元数据服务配置与本地缓存状态显隐：未配置隐藏；断网有缓存优先展示；无缓存且请求失败显示错误与重试。进入发现页（TMDB 目录与资料，豆瓣补充）后选择作品与剧集直接起播；播完按既定动作进入下一集或返回；海报加载失败降级为占位图，不阻塞列表；退出逐级返回且不回落直播频道墙 |

无结构化信号的项（无花屏、无两个频道同时出声）才用截图与听感辅助确认，每条合格标准都对应明确观测手段，不因“看着差不多”放过回归。

#### 操作：实时坐标 + 单条命令

控制栏在 `hideHudDelayed` 后自动隐藏，拆成多次调用会因等待而点空；固定坐标又随分辨率、滚动、布局漂移。所以把流程收进一条命令，坐标从实时控件树按标识解析：

| 步骤 | 动作 | 消除什么 |
|---|---|---|
| 1 | 轻触画面唤出控制栏 | 自动隐藏的等待窗口 |
| 2 | `uiautomator dump` 导出当前控件树 | 凭空猜坐标 |
| 3 | 按 resource-id 或文本解析目标 bounds 算中心点 | 坐标漂移 |
| 4 | `input tap` 中心点 | 误点相邻控件 |
| 5 | 再 dump / 抓信号验证结果 | 盲点无反馈 |

Espresso 用 resource-id、Compose 用 `testTag`、Maestro 用可访问性树定位，本质都是用稳定标识替代易变坐标。

> [!TIP]
> 条件允许可引入 [Maestro](https://docs.maestro.dev/get-started/what-is-maestro)：用可读 YAML 描述流程，内置对异步与动画的容忍（zero-wait intelligence），基于可访问性树定位，比手写坐标脚本稳定得多。属可选进阶方案，不改变本仓库测试分层。

#### 判定：结构化信号优先，截图辅助

引擎路由、解密、切台的正确性本质是“状态变了没有”，因此判定建立在可脚本复现的 Activity 栈与 `LTV.*` 日志上；截图只兜底花屏这类无信号的视觉问题。

| 顺序 | 观测信号（可脚本） | 回答什么 |
|---|---|---|
| 1 | `dumpsys activity activities` 取 `topResumedActivity`：`MobileNativePlayerActivity` / `CctvWebPlayerActivity` | 进入了原生还是 WebView |
| 2 | `logcat` 过滤 `LTV.Cctv`“分片解密完成”计数是否增长 | 解密是否持续生效 |
| 3 | 截图：清晰、无花屏、无外围网页杂项（唯一主观项） | 解码是否正确 |

前两条可写进脚本反复执行，主观比对压到最小。ADB 参数与日志过滤写法见[命令、日志与参数速查]({{< relref "/docs/reference/commands" >}})。

#### 点播仪器测试：本地回环假服务的成熟组合

`app/src/androidTest/` 的点播仪器测试已落地，采用下列组合而非自研点击脚本（概念见[大测试稳定性](https://developer.android.com/training/testing/instrumented-tests/stability)）：

- **fake 优先**：用 `VodLoopbackServer` / `VodLoopbackTls` 在真机本机起 HTTPS 回环假服务，替换真实点播来源，线路选源与播放器接缝只验证关键用户旅程，不涉及公网。
- **自签 TLS 夹具**：PKCS12 自签证书夹具供回环服务使用，逐跳 URL 校验不被真实网络波动干扰。
- **测试接缝受控**：播放器仅为测试暴露受控接缝，生产路径不受影响。
- **IdlingResource / `waitUntil`**：等真实异步条件，替代固定延时。
- **Test Orchestrator + `clearPackageData`**：每例独立进程并清数据，消除跨用例状态污染。
- **`animationsDisabled = true`**：命令行统一关动画，避免 CI 与开发机表现不一致。

> [!NOTE]
> 新增或扩展仪器测试基础设施仍按文档先行门禁：先在此文档与[参数基线]({{< relref "/docs/reference/parameters" >}})落位并经人工审核，再改 `app/` 源码与构建配置。点播线路选源与播放接缝的验证设计与故障注入项见[点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})。

现状：手机真机 `OP5D2BL1` 已完成发现→详情→实播的 L1→L3 验收，并完成连续 3 轮、每轮 18/18 全绿的仪器化回归；电视端与手机共用 `VodPlayerActivity` 播放壳，端到端真机回归仍按[点播多源测试与验收]({{< relref "/docs/develop/testing/vod" >}})补齐。点播入口显隐由元数据服务配置与本地缓存状态决定：未配置时隐藏；已配置但网络暂不可用且有缓存时优先展示缓存，无缓存且请求失败时显示错误与重试，不因暂时断网隐藏已使用的入口。
