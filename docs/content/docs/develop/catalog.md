---
title: 双源频道目录与合并
linkTitle: 双源频道目录
description: CCTV 随包静态元数据与 MGTV 在线目录如何独立异步加载、分槽容错合并并通知双端首页
weight: 30
---

首页展示的频道列表并不是从同一个接口拉回来的，而是由**随包自带的 CCTV 静态名录**和**联网获取的 MGTV 公开目录**拼成的一份统一快照。本页讲清楚这两路快慢不一的数据怎样安全合并、互不覆盖。

## 为什么不能两边拉完各自直接写仓库？

设想应用刚启动时并发发出两个请求：读取本地 `assets/cctv_channels.json` 只需几毫秒，联网拉取 MGTV 目录可能需要几百毫秒甚至因弱网失败。如果谁先回来谁就直接覆盖全局频道仓库 `ChannelCatalogStore`：

- 后回来的 MGTV 会把先回来的 CCTV 冲掉；
- 或者某次刷新时 MGTV 接口超时返回空列表，直接把用户正在看的整份频道表清空。

为了解决这个问题，LiveTV 在 `domain/repository/` 层设计了 **[分槽合并]({{< relref "/docs/glossary#term-slot-merge" >}})** 机制。

## 完整合并流程

```text
UI 触发刷新（MainBrowseFragment / MobileMainActivity / NativePlayerHostActivity）
  └→ CompositeCatalogCoordinator.refresh(callback)
       ├─ 并发支路 A：CctvCatalogCoordinator ──→ 读取 assets/cctv_channels.json ──→ 写入 latestCctv 槽
       └─ 并发支路 B：MgtvCatalogCoordinator ──→ 请求公开目录接口并经 MgtvJsonParser 解析 ──→ 写入 latestMgtv 槽
            ↓ 每路返回时都在锁内执行 applySource()
       ChannelCatalogMerger.merge(latestCctv, latestMgtv)
            ↓
       ChannelCatalogStore.update(merged)  （更新进程内存快照）
            ↓ 两路均已结束（原子计数器归零）
       触发一次 UI callback，渲染完整列表
```

这里有三个关键设计细节：

1. **空结果不冲掉旧槽位**：在 `CompositeCatalogCoordinator` 中，如果某一侧本次返回了空列表（例如网络抖动导致 MGTV 拉取失败），协调器会将其视为「本次无新数据」，**保留该槽位上一次成功拉到的有效列表**；只有两侧历史槽位全都为空时，合并结果才为空。
2. **合并完只回调 UI 一次**：`refresh(callback)` 内部用原子计数器等待两路加载器都结束（无论成功或失败），保证回调触发那一刻，`ChannelCatalogStore` 里放的一定是两路合并后的完整目录，首页不会先闪出半截列表再跳动重排。
3. **确定性的排序与去重规则**：`ChannelCatalogMerger` 固定把 CCTV 分类排在前、MGTV 分类排在后；自动剔除没有任何频道的空分类；若两侧出现相同分类 ID，则合并其下频道并按 `channel.id` 保序去重。

## 两路数据源各自的边界

| 维度 | CCTV 目录（`data/cctv/`） | MGTV 目录（`data/mgtv/`） |
|---|---|---|
| **协调器与解析器** | `CctvCatalogCoordinator` + `CctvChannelCatalog` | `MgtvCatalogCoordinator` + `MgtvCatalogFetcher` + `MgtvJsonParser` |
| **数据来源** | 随包静态文件 `assets/cctv_channels.json`（共 6 个分类、18 路频道） | 在线公开目录接口（支持纯 JSON 与 JSONP 包裹脱壳） |
| **频道 ID 前缀** | 统一带 `cctv:` 前缀（如 `cctv:cctv1`） | 统一带 `mgtv:` 前缀 |
| **`streamUrl` 字段** | **恒为空字符串**（只提供台名、分类与 EPG 标识，不含直播流地址） | 目录阶段同样不含最终流地址，点选播放时再按频道参数实时签名解析 |

> [!WARNING] 严禁往 `cctv_channels.json` 填入播放链接
> 静态资源守卫测试 `CctvCatalogSourceGuardTest` 会自动扫描 `data/cctv/` 源码与 `assets/cctv_channels.json`：一旦发现 `http://`、`https://`、`streamUrl`、IP 地址或疑似凭据字段，单测会立即报错失败。

## UI 层从哪里触发目录加载？

双端界面从不自己拼装数据源，统一向 `LiveTvApplication` 持有的协调器与 `catalogStore` 取数：

- **Android TV 首页**：`ui/MainBrowseFragment` 的 `reloadCatalogs(preserveFocus)`，刷新完成后恢复原先焦点所在的分类行与频道卡片。
- **手机 / 平板首页**：`ui/mobile/MobileMainActivity` 的 `reloadCatalogs(silent)` 与 `loadChannels()`。
- **原生播放页直启兜底**：`ui/player/NativePlayerHostActivity` 的 `ensureCatalogLoaded()`——当通过命令行直接拉起播放页、内存快照尚未初始化时，自动补拉一次目录以便上下键切台能找到相邻频道。

## 改代码前须知与必跑单测

修改目录解析、分类顺序或刷新回调时，直接在本地执行以下单测即可秒级验证：

```bash
./gradlew testDebugUnitTest \
  --tests "*CompositeCatalogCoordinatorTest" \
  --tests "*ChannelCatalogMergerTest" \
  --tests "*ChannelCatalogStoreTest" \
  --tests "*CctvChannelCatalogTest" \
  --tests "*CctvCatalogSourceGuardTest" \
  --tests "*MgtvJsonParserTest" \
  --console=plain --no-daemon
```

拿到统一目录后，用户在界面上点选某个频道时就会按 `mgtv:` 与 `cctv:` 前缀分流进两套完全隔离的播放管线——接下来可分别阅读[MGTV 原生播放、超分与广告静音]({{< relref "/docs/develop/mgtv-player" >}})与[CCTV 网页播放与跨引擎切换]({{< relref "/docs/develop/cctv/cctv-webplayer" >}})。
