---
title: 双源频道目录与合并
linkTitle: 双源频道目录
description: CCTV 随包静态元数据与 MGTV 在线目录如何独立异步加载、分槽容错合并并通知双端首页
weight: 30
---

首页那份频道表不是从一个接口拉回来的，而是随包的 CCTV 静态名录与联网获取的 MGTV 公开目录异步拼成的进程内快照。本页讲清两路快慢不一的数据如何安全合并、互不覆盖——改目录解析、分类顺序或刷新回调前先读这里。

## 为什么两路数据各自直写仓库会互相冲掉

应用启动时两路并发：读本地 `assets/cctv_channels.json` 只要几毫秒，联网拉 MGTV 目录可能几百毫秒甚至弱网失败。因为返回快慢不一，若谁先回来就直接覆盖全局快照 `ChannelCatalogStore`，后回来的 MGTV 会冲掉先回来的 CCTV；更糟的是某次 MGTV 超时返回空列表，会把用户正在看的整份频道表清空。所以 `domain/repository/` 层用[分槽合并]({{< relref "/docs/appendix/glossary#term-slot-merge" >}})把两路先各自成槽，再合成总表。

## 一次刷新如何合成一份频道快照

```text
UI 触发刷新（MainBrowseFragment / MobileMainActivity / NativePlayerHostActivity）
  └→ CompositeCatalogCoordinator.refresh(callback)
       ├─ 并发支路 A：CctvCatalogCoordinator ─→ 读 assets/cctv_channels.json ─→ 写入 latestCctv 槽
       └─ 并发支路 B：MgtvCatalogCoordinator ─→ 请求公开目录接口、MgtvJsonParser 解析 ─→ 写入 latestMgtv 槽
            ↓ 每路返回时都在锁内执行 applySource()
       ChannelCatalogMerger.merge(latestCctv, latestMgtv)
            ↓
       ChannelCatalogStore.update(merged)（更新进程内存快照）
            ↓ 两路均已结束（原子计数器归零）
       触发一次 UI callback，渲染完整列表
```

三个细节保证合并结果稳定：

1. **空结果保留旧槽**：`CompositeCatalogCoordinator` 遇到某侧返回空列表（如弱网导致 MGTV 拉取失败）时，视其为“本次无新数据”，保留该槽上一次成功拉到的有效列表；只有两侧历史槽位都为空，合并结果才为空。因此单次网络抖动不会清空频道表。
2. **两路到齐只回调一次**：`refresh(callback)` 用原子计数器等两路加载器都结束（无论成败），回调触发那一刻 `ChannelCatalogStore` 里放的必是合并后的完整目录，首页不会先闪半截列表再跳动重排。
3. **排序去重固定**：`ChannelCatalogMerger` 把 CCTV 分类排在 MGTV 之前，剔除无频道的空分类；两侧出现相同分类 ID 时合并其下频道并按 `channel.id` 保序去重，每次刷新顺序一致。

## 两路数据源的职责与禁区

| 维度 | CCTV 目录（`data/cctv/`） | MGTV 目录（`data/mgtv/`） |
|---|---|---|
| 协调器与解析器 | `CctvCatalogCoordinator` + `CctvChannelCatalog` | `MgtvCatalogCoordinator` + `MgtvCatalogFetcher` + `MgtvJsonParser` |
| 数据来源 | 随包静态 `assets/cctv_channels.json`（6 个分类、18 路频道） | 在线公开目录接口，兼容 JSON 与 JSONP 包裹脱壳 |
| 频道 ID 前缀 | 统一 `cctv:`（如 `cctv:cctv1`） | 统一 `mgtv:` |
| `streamUrl` | 恒为空字符串，只提供台名、分类与 EPG 标识 | 目录阶段同样不含流地址，点选播放时按频道参数实时签名解析 |

> [!WARNING] 严禁往 `cctv_channels.json` 填播放链接
> 守卫测试 `CctvCatalogSourceGuardTest` 扫描 `data/cctv/` 源码与 `assets/cctv_channels.json`：一旦出现 `http://`、`https://`、`streamUrl`、IP 地址或疑似凭据字段，单测立即失败。

## 界面从三个入口触发加载

双端界面从不自己拼装数据源，统一向 `LiveTvApplication` 持有的协调器与 `catalogStore` 取数：

- **Android TV 首页**：`ui/MainBrowseFragment` 的 `reloadCatalogs(preserveFocus)`，刷新后恢复原焦点所在的分类行与频道卡片。
- **手机 / 平板首页**：`ui/mobile/MobileMainActivity` 的 `reloadCatalogs(silent)` 与 `loadChannels()`。
- **播放页直启兜底**：`ui/player/NativePlayerHostActivity` 的 `ensureCatalogLoaded()`——命令行直接拉起播放页、内存快照尚未初始化时自动补拉，保证上下键切台能找到相邻频道。

## 改完跑哪些单测、下一步读什么

改目录解析、分类顺序或刷新回调后，本地定向跑以下单测即可秒级验证：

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

本页产出的是带 `cctv:` 或 `mgtv:` 前缀的频道，播放阶段据此分流进各自解析管线——接着读 [MGTV 原生播放、超分与广告静音]({{< relref "/docs/develop/mgtv-player" >}}) 与[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/cctv/cctv-webplayer" >}})。
