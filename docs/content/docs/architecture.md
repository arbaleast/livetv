---
title: "架构与数据流"
linkTitle: "架构与数据流"
description: "单 app 模块的分层、手写依赖边界、双源数据流与缓存边界——当前 main 的鸟瞰"
weight: 70
aliases: ["/docs/dev", "/docs/dev/architecture"]
---

LiveTV 是一个 APK 覆盖 Android TV 与手机/平板的直播客户端：单模块、手写装配、无服务端、无登录。这篇给出系统鸟瞰——分层边界、主干数据流、双端如何共享核心又隔离壳层；播放链路的内部细节见[双源媒体管线]({{< relref "/docs/media-pipeline" >}})，按键与路由见[UI 与双端路由]({{< relref "/docs/ui-routing" >}})。源码路径均以 `app/src/main/java/com/livetv/android/` 为前缀。

## 从入口到出画面：系统鸟瞰

先看分层与依赖方向，再往下拆。

```
入口 MainActivity 按设备形态分流
  ├─ TV / 遥控器 → MainBrowseFragment（Leanback 浏览页）
  └─ 手机 / 平板 → MobileMainActivity（触控网格首页）
       ↓ 两路目录各自异步加载
  ├─ CCTV 静态元数据（随包 assets）
  └─ MGTV 在线目录接口
       ↓ 两槽齐备合并一次 → 统一频道目录（进程内存快照）
       ↓ 按频道 id 前缀路由播放
  ├─ mgtv: → Media3 原生播放（可叠加超分）
  └─ cctv: → 隔离 WebView 播放（仅手机/平板）
```

分层依赖自上而下单向流动：`ui/` 依赖 `domain/` 与必要的 `data/` 实现，`data/` 把网络或 assets 的数据解析成 `domain/` 模型，`player/` 与 `media/` 承担播放状态与解码，核心业务规则尽量压在可脱离 Android 单测的纯 Kotlin 层。应用启动时先判设备形态决定首页，首页拉取并合并两路目录写进单一 store，点频道时按 id 前缀选择播放引擎。下面把每层拆开讲。

## 工程形态与装配

单 `app` 模块，不拆多模块、不引入 Hilt/Dagger/Room 等重型框架；一份 APK 同时支持 TV 与触控设备。共享对象集中在 `LiveTvApplication`：目录快照 `catalogStore` 与各目录协调器由它持有并手工注入。直播客户端的核心逻辑不复杂，引入 DI 框架和多模块只会增加构建与维护成本，手写装配让依赖关系在源码里一眼可见。

- **全局装配**：`LiveTvApplication` 持有 `catalogStore`、`compositeCatalogCoordinator` 等，供首页与播放页取用。
- **依赖版本**：核心依赖版本（Media3 各 artifact、Gradle、AGP、Kotlin、SDK 版本）统一在构建文件声明，完整版本基线见[环境搭建与日常开发]({{< relref "/docs/development" >}})，本文不复述。
- **原生播放**：原生播放层基于 Media3 ExoPlayer 解码，画质增强依赖 Media3 的 effect 构件；具体依赖版本同上，链到开发文档。

## 分层与依赖边界

每层的允许依赖与禁止依赖写死在下表，新增文件前先对照，核心目标是让业务规则能被 JVM 单测直接覆盖，并防止重试/切台逻辑渗进界面或反向污染数据层。

| 目录 | 允许依赖 | 禁止 |
|---|---|---|
| `player/`（除 `PlayerManager.kt`） | 纯 Kotlin | `android.*`、`androidx.media3.*` |
| `player/PlayerManager.kt` | Android + Media3 | 把重试/切台逻辑写进这里（应放 `RetryPolicy` / `ChannelNavigator`） |
| `domain/` | 纯 Kotlin | 依赖 `data/` 或 `android.*` |
| `data/` | `domain/` + 纯 Kotlin | 直接依赖 UI 层 |
| `util/` | 纯 Kotlin 判定逻辑 + 框架门面 | 在 `util/` 里塞业务逻辑 |
| `ui/` | `domain/` + 必要的 `data/` 实现类 | 硬编码业务数据、自行拼装 `ChannelDataSource` |
| `ui/player/`（`NativePlayerHostActivity.kt`） | `domain/` + Android View + `PlayerManager` | 设备形态判断、业务数据硬编码 |
| `ui/tv/`（`TvPlayerActivity.kt`） | `domain/` + Android View（遥控器按键/焦点/控制条） | 触控专用控件、绕过 `PlayerManager` 直接驱动 Media3 |
| `ui/mobile/`（除 `MobileChannelList.kt`） | `domain/` + Android View | 改动共享宿主、`PlayerManager` 与 `ui/shared/`，引入重型依赖 |
| `ui/shared/` | `domain/` + 框架门面 | 直接依赖 `ui/mobile/` 或 `ui/tv/` |
| `media/` | Media3 + `player/` | 在纯策略里塞 Android 依赖 |

`player/` 里除 `PlayerManager` 外都是可 JVM 单测的纯策略；一旦它们依赖 Android 或 Media3，测试就得上模拟器，失去快速反馈。`ui/shared/` 要被两端与网页播放页共用，内含跨端共用件（偏好、旋转与 PiP 策略、抽屉模型与适配器）与手机/`webplayer/` 专用件（转场、频道分类策略），不能假设每条都两端通用。

- **纯度守卫**：`player/PlayerLayerPurityTest` 以源码扫描强制第一行红线——断言纯策略文件零 `android.*` / `androidx.media3.*` 引用，并断言 `player/` 目录恰好等于「纯策略文件集合 + `PlayerManager.kt`」。上表所有目录与类都能在源码树下逐一核对。

## 双源数据流

首页那份统一目录来自两处——CCTV 随包静态元数据与 MGTV 公开目录接口。两路各自异步拉取、按来源分槽保存，任一来源不可用都不能拖垮另一来源；只在两路都结束后回调一次，保证回调那一刻目录已是合并后的完整结果，界面不会先显示半份再补，两槽都返回后合并一次写入单一 store。

- **协调与合并**：`domain/repository/CompositeCatalogCoordinator` 按来源把结果落到对应槽位，两槽齐备时经 `ChannelCatalogMerger.merge` 合并，再 `store.update` 一次写入。某源本次为空时保留上次槽位，两槽都空才判为空。
- **两路入口**：CCTV 由 `data/cctv/CctvCatalogCoordinator` 读 `assets/cctv_channels.json`（`cctv:` 频道播放地址恒空，只含元数据）；MGTV 由 `data/mgtv/MgtvCatalogCoordinator` 走公开接口拉取解析。
- **应用更新**：这是一条独立支线，`data/update/AppUpdateCoordinator` 驱动升级检查，TV 与触控首页分别触发并弹更新对话框；与用户手动安装互补，见[安装与首次启动]({{< relref "/docs/install" >}})。

合并规则、加载器真实方法名与相关测试属于管线细节，见[双源媒体管线]({{< relref "/docs/media-pipeline" >}})。随包资源只有 CCTV 静态清单、4K 点播清单与着色器目录，早期订阅与本地 M3U 管线均已归档，不作现行说明。

## 缓存与持久化边界

区分哪些数据只活在内存、哪些落到磁盘，避免误以为重启后目录还在。频道目录与播放地址属于可随时重新拉取的临时数据，放内存即可；只有需要跨启动保留的偏好才落盘。

| 介质 | 存放内容 | 重启后 |
|---|---|---|
| 进程内存 | 频道目录快照 `ChannelCatalogStore`、双源最新槽、带时间戳的流地址缓存 | 清空，重启重拉 |
| 进程内 LRU | CCTV WebView 静态资源（脚本/WASM/样式） | 清空 |
| `SharedPreferences` | 画质档位、UI 开关、设备 UUID、收藏频道 id | 保留 |
| 磁盘资源 | 加载提示文案 | 保留 |

CCTV WebView 静态资源缓存是进程内 LRU，上限、单条大小与 TTL 等具体阈值属于管线参数，见[双源媒体管线]({{< relref "/docs/media-pipeline" >}})。目录与播放地址只在内存缓存，进程退出即释放。

## 双端共享与播放入口

`MainActivity` 用 `DeviceUtils.isTvDevice` 判形态——TV 留在入口页加载 Leanback `MainBrowseFragment`，手机/平板转交 `ui/mobile/MobileMainActivity`。播放页共享宿主 `ui/player/NativePlayerHostActivity`，只依赖 domain + Android View + `PlayerManager`，不做形态判断、不硬编码数据；`ui/tv/TvPlayerActivity` 与 `ui/mobile/MobileNativePlayerActivity` 各自继承宿主承接专属交互。播放状态机与引擎只有一套，双端差异收敛到各自的壳层子类，避免两套播放状态互相打架。

- **频道路由**：`util/TvChannelRoutePolicy` 在 TV 端对 `cctv:` 前缀拦截（提示暂不支持）、对 `mgtv:` 或有地址的源放行原生播放；手机端由 `MobileMainActivity` 按前缀把 `cctv:` 交给隔离 WebView、`mgtv:` 交给原生。
- **链路细节**：两条播放链路的内部实现（签名、选源、跳转跟随、画质增强、预热保活）见[双源媒体管线]({{< relref "/docs/media-pipeline" >}})；按键拦截、焦点与按需旋转见[UI 与双端路由]({{< relref "/docs/ui-routing" >}})。

## 改代码前须知与必跑测试

**容易踩的坑**：

- 纯 Kotlin 层不要引入 `android.*` / `androidx.media3.*`，否则 `PlayerLayerPurityTest` 直接失败。
- 不要为"统一风格"拆多模块或引入 DI 框架；依赖手工在 `LiveTvApplication` 装配。
- 频道数据只能来自目录源，不要在 UI 或布局里硬编码频道、URL。
- 单源本次为空时不能覆盖另一源已合并的旧槽。
- 不要改动共享宿主 `NativePlayerHostActivity` 的设备形态判断约定，形态分流由 `ui/tv/`、`ui/mobile/` 子类承接。

**必跑验证矩阵**：

| 改动范围 | 必跑单元测试 | 真机验证 |
|---|---|---|
| 分层纯度 | `player/PlayerLayerPurityTest` | 否 |
| 目录合并 | `domain/repository/CompositeCatalogCoordinatorTest`、`ChannelCatalogMergerTest`、`domain/repository/ChannelCatalogStoreTest`、`data/cctv/CctvCatalogSourceGuardTest` | 否 |
| 设备分流 | `util/DeviceUtilsTest`、`ui/mobile/MobileHomeLayoutGuardTest` | 是，TV 进浏览页、触控进网格首页 |
| 应用更新 | `data/update/AppUpdateCoordinatorTest`、`AppUpdatePolicyAndParserTest` | 建议真机验安装流程 |

当前无 `app/src/androidTest` 仪器测试源集，细节见[测试策略]({{< relref "/docs/testing" >}})。

继续深入可看[双源媒体管线]({{< relref "/docs/media-pipeline" >}})与[UI 与双端路由]({{< relref "/docs/ui-routing" >}})。
