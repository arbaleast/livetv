---
title: VOD HLS 插播广告过滤
linkTitle: VOD HLS 插播广告过滤
description: 点播 HLS Meta Playlist 切片级插播广告的识别、合并与删减边界
weight: 71
params:
  doc_status: implemented
---

本页说明点播 HLS 变体 Media Playlist 解析阶段在切片层级做的插播广告过滤。入口是 `VodAdStrippingHlsPlaylistParserFactory`，纯策略对象是 `VodHlsPlaylistSanitizer`；所有阈值以[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})的 VOD HLS 阈值表为准。过滤仅作用于点播链路（`channel == null && isVod`）的 HLS 变体清单，直播流、Master 清单、动态清单与硬压进连续 TS 或 MP4 码流的广告不在文本层处理。过滤采用 fail-closed：不能确认的块原样保留，清理后播放时长与进度以清洗后的清单为准。

## 1. 入口、透传与保护

- **入口**：`VodAdStrippingHlsPlaylistParserFactory` 包装默认 `HlsPlaylistParser`，在解析前对清单字符串调用 `VodHlsPlaylistSanitizer.sanitize`。清洗异常或清单读数超过 `MAX_PLAYLIST_BYTES` 时，将原始字节重新交给默认解析器，不返回半成品。
- **静态清单门禁**：清单必须同时包含 `#EXTINF:`、`#EXT-X-ENDLIST` 与 `#EXT-X-DISCONTINUITY`，且不得包含 `#EXT-X-STREAM-INF:`；不满足时原样透传。切片块数不足参数表登记的可处理最少块数、主内容基线无法确定或全片时长为非正数时也原样透传。
- **重建约束**：保留原有行尾风格（`\r\n` 或 `\n`）、末尾换行与无关头部标签顺序；`#EXT-X-MEDIA-SEQUENCE` 原样保留；被删除块两侧的成对 `#EXT-X-DISCONTINUITY` 在重建时合并消除。

## 2. 基本分析单位与主内容识别

- **块与签名**：清单按 `#EXT-X-DISCONTINUITY` 切成块，每个块记录切片总时长、切片签名、`KEY` / `MAP` / `BYTERANGE` 标记、两侧加密状态与是否有 `#ppvod-ad-injected` 显式广告注释。切片签名由 URI 去掉 query 与 fragment 后的目录前缀，加文件名去掉末尾数字与扩展名后的前缀构成。
- **主内容基线**：以全片总时长最大的切片签名为 `mainBaseline`；其时长占全片总时长不足一半时，`isHashStream` 为真。`isHashStream` 的精确判定与预算见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。
- **普通分支的主块**：策略 C 未启用时，块非空且主导签名等于 `mainBaseline` 即为主块。策略 C 启用且使用回退网格时，块非空且没有切片相对锁定网格残差超过 `GRID_DEVIATE_THRESHOLD_SEC` 才是主块；使用长块规则时，块满足 `STRATEGY_C_MAIN_BLOCK_MIN_SEC` 或 `STRATEGY_C_MAIN_BLOCK_MIN_RATIO` 才是主块。
- **回退网格锁定**：`isHashStream` 为真且按长块规则得到的主块切片为空时，对全片切片筛选唯一满足 `STRATEGY_C_FALLBACK_MAIN_GRID_MIN_ALIGN_RATIO` 对齐率与 `STRATEGY_C_MAIN_MIN_SEGMENTS` 命中数的标准帧网格，作为 `fallbackMainGrid`。随后以无超过 `GRID_DEVIATE_THRESHOLD_SEC` 偏离的非空块收集 `hashMainSegments`；只有 `hashMainSegments.size >= STRATEGY_C_MAIN_MIN_SEGMENTS` 时才启用策略 C。无候选网格、多个候选网格或主内容切片数不足时，策略 C、C1、C2 与片尾例外观均不启用。
- **标准帧网格**：网格取值由 `STANDARD_FRAME_GRIDS` 定义，见[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})。`lockedMainGrids` 在回退路径取唯一 `fallbackMainGrid`；普通策略 C 路径取 `hashMainSegments` 对齐率达到 `STRATEGY_C_FALLBACK_MAIN_GRID_MIN_ALIGN_RATIO` 的标准网格。

## 3. 策略 A、B 与 C1

- **共同密钥边界守卫**：候选块内不得出现 `#EXT-X-KEY`、`#EXT-X-MAP`、`#EXT-X-BYTERANGE`，且前一块生效加密状态、候选块入口与出口状态、后一块入口加密状态必须一致。
- **策略 A**：候选块非空、带 `#ppvod-ad-injected` 注释、前置 `#EXT-X-DISCONTINUITY`、时长不超过 `STRATEGY_A_MAX_DURATION_SEC`，并通过共同密钥边界守卫；不依赖策略 C 是否启用。
- **策略 B**：仅在策略 C 未启用时检查。候选块前后都有 `#EXT-X-DISCONTINUITY`、两侧都有主块、时长不超过 `STRATEGY_B_MAX_DURATION_SEC` 且低于全片 `STRATEGY_B_MAX_RATIO`，并通过密钥边界守卫；还需满足相邻主块尾号连续，或该块 URI 指纹重复次数达到参数表的重复指纹门槛。
- **策略 C1**：仅在 `strategyCEnabled == true` 且 `fallbackMainGrid == null` 时检查。候选块必须有前后主块、前后均有 `#EXT-X-DISCONTINUITY`、时长不超过 `STRATEGY_C_MAX_DURATION_SEC` 且低于全片 `STRATEGY_C_MAX_RATIO`、切片数达到参数表的最小合并切片数，并通过密钥边界守卫；其毫秒量化时长指纹须通过参数表的 C1 重复时长指纹判定。

## 4. 策略 C2 与连续岛合并

- **块合并**：策略 C 启用时，C2 从非主块开始，向后收集连续非主块形成候选 `run`。`run` 长度不超过 `STRATEGY_C_MERGE_MAX_SUBBLOCKS` 才继续；超过上限时整段不剥离、不做部分截取，并一次跳过该 `run`。
- **合并守卫**：`run` 两侧必须各有一个主块；每个子块非空、非主、前后都有 `#EXT-X-DISCONTINUITY`，且不含 `KEY`、`MAP`、`BYTERANGE`，入口与出口加密状态及两侧主块状态一致。每个子块以及合并后的总时长都必须为正、不超过 `STRATEGY_C_MAX_DURATION_SEC` 且低于全片 `STRATEGY_C_MAX_RATIO`；合并切片数达到参数表的最小合并切片数；每个子块至少有一个切片相对锁定网格的残差超过 `GRID_DEVIATE_THRESHOLD_SEC`。
- **C2 两条路径**：在锁定网格上相对主内容做互斥判定，常规强偏离路径先行，未命中再检查强异网格锁定路径。两条路径都要求候选岛存在前后主块夹持；常规路径按参数表的 C2 常规强偏离路径阈值判定，强异网格路径要求候选岛不少于 `STRATEGY_C_STRONG_ALT_MIN_SEGMENTS` 个切片，相对主网格有至少 `STRATEGY_C_STRONG_ALT_MIN_DEVIATED_SEGMENTS` 个且占比不低于 `STRATEGY_C_STRONG_ALT_MIN_DEVIATED_RATIO` 的残差超过 `GRID_ALIGN_TOLERANCE_SEC` 的切片、至少 `STRATEGY_C_STRONG_ALT_MIN_HARD_DEVIATED_SEGMENTS` 个残差超过 `GRID_DEVIATE_THRESHOLD_SEC` 的切片，并按参数表的强异网格对齐率要求对齐另一标准网格，主内容对该网格的对齐率不超过 `STRATEGY_C_STRONG_ALT_MAIN_MAX_ALIGN_RATIO`。主内容对齐率基于 `hashMainSegments` 计算。
- **独立岛预算**：C2 的删减限额按每个候选岛独立执行 `<= STRATEGY_C_MAX_DURATION_SEC` 与 `< 全片 * STRATEGY_C_MAX_RATIO`；普通中插岛之间不累计全片删减比例，只有尾部例外检查全片累计删减比例。
- **尾部例外前置**：只有策略 C 已启用且 `lockedMainGrids` 非空、至少已剥离一处前后被主块夹持的中插岛、清单最后一个块尚未剥离且左侧紧邻主块时，才进入片尾 C2 判定。片尾块需非主、切片数不少于 `TAIL_C2_MIN_SEGMENTS`、时长不超过 `MAX_TAIL_AD_DURATION_SEC`、无后置 `#EXT-X-DISCONTINUITY`、通过密钥边界守卫，并满足双验证：至少 `TAIL_C2_MIN_HARD_DEVIATED_SEGMENTS` 个切片相对主网格残差超过 `GRID_DEVIATE_THRESHOLD_SEC`，候选岛对齐另一标准网格达到 `TAIL_C2_REQUIRED_ALT_ALIGN_RATIO`，且主内容对该网格对齐率不超过 `STRATEGY_C_STRONG_ALT_MAIN_MAX_ALIGN_RATIO`。剥离时必须同时满足：已剥离中插岛时长与片尾时长之和严格低于全片 `STRATEGY_C_MAX_RATIO`（`<`，不是 `<=`）；剥离后按参数表的删减主块兜底保留主块。
- **最终兜底**：若清理后没有任何主块剩余，整份清单返回未修改原文；片尾剥离时同步移除紧邻前置 `#EXT-X-DISCONTINUITY`。

## 5. 已知 fail-closed 放行边界

- 同帧率哈希流插播（如 25fps 正片中插入 25fps 哈希切片广告）在 M3U8 文本层无帧网格偏离，C2 无法识别，按原样放行。
- 同帧率片尾、没有中插广告的独立片源片尾，以及不满足强异网格门禁的片尾块，保持原样放行。
- 跨 `#EXT-X-KEY` 状态切换的片尾贴片（如 AES-128 正片中插入 `METHOD=NONE` 片尾块）被加密状态一致性与结构守卫拦截，保持原样放行。
- 连续非主块超过 `STRATEGY_C_MERGE_MAX_SUBBLOCKS`、合并岛任一侧没有主块夹持、`KEY` / `MAP` / `BYTERANGE` 出现或相邻加密状态不一致时，整段不剥离。
- 只有 A、B 中插命中而策略 C / `lockedMainGrids` 未启用时，不执行片尾剥离。

## 相关文档

- [点播源接入与解析]({{< relref "/docs/develop/data/vod-sources" >}})
- [点播播放会话与故障转移]({{< relref "/docs/develop/player/vod-playback" >}})
- [版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})
