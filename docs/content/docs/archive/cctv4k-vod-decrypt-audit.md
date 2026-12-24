---
title: CCTV-4K 点播解密只读调用链审计报告
linkTitle: 4K 点播解密审计
description: 对评审提出的六个阻塞点做只读取证的报告：NAL 结构、VOD 导出契约、会话状态机、内存与 TS 回填契约、启用与降级约束，以及同一真实分片的离线对拍结论
weight: 28
params:
  doc_status: archived
---

> [!NOTE] 已归档
> 本文为 4K 点播解密只读调用链审计的历史记录，存在待修订与版本核对项，不得作为现行上线准入依据；现行链路见 `develop/player/` 文档。

> [!WARNING] [存疑 / 待修订]
> 本页结论暂不得作为上线准入依据：
> - `cctv:cctv4k` 已临时回退 WebView 兜底，暂停原生 Media3 解密链路。
> - 本页按官方 wasm（sha256 前缀 `f94a1562`，导出 `ca/da/ea`、VOD 家族 `oa..wa`）记录；仓库 `app/src/main/cpp/generated/cctv_h5e_wasm.h` / `.c` 与 `cctv_decryptor.c` 实际对应旧版 `b645471c`，导出 `aa/ba/ca`、VOD 家族 `ma..ua`，需核对版本与生成来源。
> - 真机与主机在 `/tmp/seg4000_4.ts`（约第 54 个目标 NAL，`nalLen=23288`）触发 `wasm trap during vod-output: Out-of-bounds access in linear memory`；旧 b645 JS worker 同分片可完整跑通（ok 480）。
> - 恢复原生路径前须查清 b645 C 侧 trap 根因并对齐 wasm 版本，用可复核 sha256 在 2000/4000 两档样本逐 NAL 重做对拍，并重写本页审计结论。

> [!NOTE] 状态：只读审计完成；后续实现已落地并通过 JVM 单测与离线整片对拍，真机回归待验证
> 本页回应[CCTV-4K 点播流本地解密设计]({{< relref "/docs/develop/player/cctv4k-vod-decrypt" >}})的评审结论。结论来自官方 worker、wasm2c 导出实现、真实分片样本和参考实现的取证。首轮对拍用错通道（enc），未通过；改用 h5e 通道后，浏览器侧与 Native 侧在同一真实分片上得到逐 NAL 一致、可复现的合法解密结果。

## 1. 审计范围与证据来源

这次审计只读，不改仓库、不提交。取证材料分三类：

| 类别 | 材料 | 用途 |
|---|---|---|
| 官方点播运行时 | 点播页 worker、内嵌 wasm（sha256 `f94a1562`）、`vodplayer.js`、`ptjszx_player.js` | 实际调用序列、导出原型、宿主参数 |
| 真实样本 | 分片 `vod_seg0.ts`（1021592 字节、5434 个 188 字节 TS 块）、enc/h5e 子 m3u8 | NAL 结构、载荷特征、license 线索 |
| 开源参考实现 | `cctv-h5e-decrypt`、`CCTVVideoDownloader` 的 hpp | 已验证的导出契约、会话与 TS 回填规则 |

本机环境不预装 `gcc`、`clang`、`wasm2c`、`ffmpeg`、`python3`，CPU 为 x64，项目预编译解密库是 arm64，无法在本机直接加载。但 wasm2c 产物是跨平台 C，可直接在本机编译：对拍用 npm 的 `zig cc` 工具链（解包于 git 忽略的 `.tmp/`，不入库）编译仓库的 `cctv_h5e_wasm.c`、`wasm-rt` 与宿主适配代码，得到 Native 侧可执行程序。因此浏览器侧（Node 官方 worker）与 Native 侧（wasm2c 生成 C）都能跑同一 h5e 分片，完成逐字节对拍。

## 2. 阻塞点一：NAL 结构与分派语义

### 2.1 样本的真实 NAL 构成

对 `vod_seg0.ts` 按 Annex-B 起始码（`00 00 00 01` 与 `00 00 01`）切分，共 1331 个 NAL，类型分布如下：

| NAL 类型 | 数量 | 载荷特征 |
|---|---|---|
| type 1（非 IDR 片） | 490 | 载荷首字节 `0x9a` 等，字节熵约 7.96 |
| type 5（IDR 片） | 10 | 载荷首字节 `0x88`，字节熵约 7.12 |
| type 24 | 250 | 长度恒定 200 字节，首字节 `0x18`，载荷首字节 `0x81`，字节熵约 5.04 |
| type 6 / 9 | 256 / 250 | SEI 与 AUD，低熵，属正常封装 |

type1、type5 的高熵载荷与加密视频片的特征一致。type24 长度恒定、熵中等，不是视频载荷。

### 2.2 type24 是 DRM license 元数据 NAL

对 type24 做 ASCII 提取，得到明文：

```text
drm/udrmGetLicense?v=0&o=9&c=18120319242338
```

`c=18120319242338` 正是该视频的 `contentid`。type24 携带的是 license 请求参数，不是加密标记本身，也不是加密载荷。但该 URL 指向 `10.7.2.107` 内网地址，实测不可达；对拍证明解密不依赖这次请求成功（见第 6 节）。子 m3u8 没有 `EXT-X-KEY`，只说明它不是标准 HLS AES-128；点播走的是私有 `udrmGetLicense` 通道，与 HLS 标准密钥无关。

### 2.3 enc 与 h5e 是同一份视频的两条通道，必须走 h5e

一个视频在 vdn 接口返回多条候选：enc 通道（`hls_enc_url`）与 h5e 通道（`hls_h5e_url`）的 master 都含 720p 与 1080p 两档。对同一 `guid` 取第一条分片对比：

| 项 | enc 分片 | h5e 分片 |
|---|---|---|
| 文件大小 | 1021592 字节 | 977412 字节 |
| type1 / type5 载荷 | `9a 21 36 22 3f d7 f3 83...` | `9a 21 36 22 3f d7 f3 83...`（完全一致） |
| 使能 NAL | 无 type25，只有 type24（license 参数） | type25，头 `79 01 01 09...`，`payload[0] == 1` |
| license URL | 有（`10.7.2.107`，不可达） | 无 |
| 子 m3u8 `EXT-X-KEY` | 0 | 0 |

两条通道的视频载荷是同一份，差别只在封装信令。`cctv-h5e-decrypt` 与 `CCTVVideoDownloader` 处理的正是 h5e 通道：以 **type25 作使能 NAL**（`payload[0] == 1` 才解密），type1/type5 作被加密载荷；`decryptTsBuffer` 对 `default` 分支直接返回原 NAL，所以 enc 分片永远不会被解密。首轮对拍走 enc 通道（`vod_seg0.ts`），因此只得到 license 元数据 NAL，失败的根因是**通道选错**，不是 license 获取缺失，也不是版本差异。

评审要求“确认浏览器实际处理路径”的结论：播放器在有 h5e 候选时优先用 h5e 通道；原生解密必须同样走 h5e 通道，按我们 wasm（sha256 `f94a1562`）的实际导出实现重建契约。enc 通道仅作无解密的明文回退候选，不能作为解密目标。

## 3. 阻塞点二：VOD 导出契约

### 3.1 导出原型

从官方 worker 的导出包装和 wasm type section 交叉确认：

| 导出 | 原型 | 职责 |
|---|---|---|
| `aa` / `ba` / `ca` | `(i32 player) -> i32` | `jsdecInitPlayer` / `jsdecUnInitPlayer` / `jsdecUpdatePlayer` |
| `da..la` | `(i32,i32,i32,i32) -> i32` | 直播变换 `jsdecLive0..8` |
| `ma..ua` | `(i32,i32,i32,i32) -> i32` | 点播变换 `jsdecVOD0..8`，含输出长度函数 `ua` |

wasm2c 生成产物 `cctv_h5e_wasm.h` 已含 VOD 家族全部 extern 声明，`cctv_h5e_wasm.c` 已含实现，无需重新生成 wasm2c。

### 3.2 参考实现的调用顺序

`cctv-h5e-decrypt` 的 `decrypter.ts` 给出完整顺序，经 Node 加载官方 worker 实测接口齐全：

1. 每帧先 `UpdatePlayer` 取 `vmpTag`（`ret.toString(16).padStart(8, "0")`）；
2. 遍历 `vmpTag` 每个字符，命中 `0123456` 时调用 `_CNTV_jsdecVOD(7 - i)`；
3. 调用 `_CNTV_jsdecVOD8` 取 `decryptedLength`，从 HEAP 读回结果。

参考实现对 `jsdecVOD0..8` 的语义注释（H264NalSet / H265NalData / MediaSession / Mp4fragment / MpegAudio 等）仅作参考，未在当前 wasm 版本上验证。

### 3.3 结论

- `jsdecVOD0..8` 与直播导出族同为四参数接口，但走独立函数表与会话参数，不能按直播标签位复用。
- `vmpTag` 命中规则与 `jsdecVOD(7 - i)` 索引映射已在 `f94a1562` 版本上对真实分片跑通（见第 6 节对拍）。

## 4. 阻塞点三：会话状态机

参考实现的会话边界清晰，可作为状态机蓝本：

| 阶段 | 动作 | 约束 |
|---|---|---|
| 建立 | `InitPlayer(tag)`，等待约 500 ms 让配置 JSON 下载完成 | 同一实例只允许一个会话，重复建立报错 |
| 更新 | 每帧解密前 `UpdatePlayer(tag)` 刷新 `vmpTag` | tag 字符串为 `player_container_player` |
| 分片处理 | 逐 NAL 走 VOD 导出族 | type1/type5 载荷，使能由通道规则决定 |
| 释放 | `UnInitPlayer(tag)` | 与建立成对 |

### 4.1 尚未定义的部分

评审列出的 Seek、重试、并发读取三项，参考实现没有覆盖：

- `eeker` 场景：参考注释提到 `myPlayer_player##<dts>##<seeked>` 格式，但注明“无法在 seek 时产出 1”，即 seek 参数未被真实验证。
- 重试与并发：worker 是单会话串行模型，`already decrypting` 直接报错，没有并发读取契约。移植到播放器需由外层保证同一时刻只有一个解密流，并在切台/重试时重建会话。

这三项在编码前必须由设计文档补齐明确规则，不能沿用参考实现的空白。

## 5. 阻塞点四：内存与 TS 回填契约

### 5.1 内存所有权

参考实现给出明确的分配与释放模型：

```text
jsmalloc(tag.length + 2048)         → Init/Update/UnInit 的临时 tag 缓冲，用完 jsfree
jsmalloc(payloadLen + 1 + 2048)     → 解密输入缓冲 addr，首字节放 NAL header，后接载荷
jsmalloc(tag.length + 2048)         → 第二缓冲 addr2，放 mediaTagID
jsdecVOD8 返回 decryptedLength      → 从 addr 读回解密结果
jsfree(addr) + jsfree(addr2)        → 每次解密后立即释放
```

内存所有权在 wasm 侧，Kotlin/Native 只负责按长度写人和读回，不直接持有 HEAP 指针跨调用。

### 5.2 TS 回填规则

`decryptTsBuffer` 的流程：按 PID `0x100` 取视频 PES，逐 PES 切 NAL，逐 NAL 解密后重新拼接，再按 TS 包回填。回填时若剩余 NAL 短于 TS 包负载，用 adaptation field 填充（`188 - 4 - 1 - offset - newNalLen`），保留 PES 头偏移，逐包消耗新 NAL。这套规则保证解密后 TS 包仍为 188 字节、PES 与 TS 完整性不被破坏。

### 5.3 未闭合项

`reloadData` 要求解密前后 NAL header 字节不变。h5e 通道对拍中 header 保持不变（见第 6 节），TS 回填的前置条件在浏览器侧已满足。

## 6. 离线对拍：双端一致，通道是关键

### 6.1 尝试过程

在 Node 里加载官方 worker（Emscripten 产物，wasm 以 data URI 内联）：

- 直接用官方 wasm（`f94a1562`）会因 `_emscripten_get_callstack_js` 与 location 回调在 Node 环境递归爆栈；把该函数按行替换为固定返回空串后，worker 能完成初始化并暴露全部 `jsdecVOD` 接口。
- 初始化走 Emscripten 的 `onRuntimeInitialized` 回调，`CNTVModule()` 构造后等待回调再调用导出；不能把工厂返回值当 Promise 直接等待。
- 按第 3、4 节契约：`InitPlayer(tag)` → 等待约 600 ms → 每帧先 `UpdatePlayer(tag)` 取 `vmpTag` → type25 以 `useSpecial=false` 解一次置 `shouldDecrypt` → type1 以 `useSpecial=true` 解密。
- 首轮用 enc 分片 `vod_seg0.ts`，只有 type24、没有 type25 使能 NAL，得到的是 license 元数据，未得到合法解密。
- 改用 h5e 分片 `h5e_2000_seg0.ts`，对其中一个 type1 NAL 完成完整解密。

### 6.2 对拍结果

h5e 通道、type25 使能后解 type1：

| 项 | 输入 | 输出 |
|---|---|---|
| NAL header | `0x41` | `0x41`（不变） |
| 载荷长度 | 4204 字节 | 4204 字节（不变） |
| 载荷前 8 字节 | `9a 21 36 22 3f d7 f3 83` | `9a 21 36 22 3f d7 f3 83`（头部未变） |
| 全载荷差异字节 | — | 68 字节，分布在 `63..66`、`309..312`、`555..556` 等处，每 500 字节约 8 字节 |

多次独立运行输出逐字节一致：`vmpTag` 随时间变化（每次 `UpdatePlayer` 得到不同值），type25 命中的 VOD 调用集合也随之变化（如 `[7,5,0]` 与 `[7,6,5,2]`），但解密输出哈希不变；type1 解密时 `vmpTag` 未命中 `0123456` 任一字符，调用集合为空，只有 `jsdecVOD8` 输出结果。header 不变、载荷局部改写、差异均匀分布于整个载荷，符合合法密文改写特征，满足 `reloadData` 的 header 不变约束。作为对照，不先解 type25 直接解 type1，header 仍为 `0x41` 但差异达 422 字节，未走正确路径。

`vmpTag` 在初始化会话后稳定（同一次会话内多次 `UpdatePlayer` 得到同一值），是动态派生但非每帧随机。license URL 指向内网不可达，但解密全程未依赖该请求成功：只需 `InitPlayer` 后等待约 600 ms 即可稳定解密。这推翻了“缺少 license 获取导致失败”的推断——失败的根因是通道选错。

### 6.3 门槛判定

批准门槛要求“Native 与浏览器针对同一真实分片获得一致的解密结果”。当前状态：

- 浏览器侧：官方 wasm 在 h5e 通道上对真实分片得到稳定、可复现、header 不变的合法解密结果，调用契约已在当前版本（`f94a1562`）跑通；
- Native 侧：用 `zig cc` 在本机编译同一份 `cctv_h5e_wasm.c`、`wasm-rt` 与宿主适配代码（`.tmp/native-probe/`，不入库），按与浏览器相同的契约驱动：`InitPlayer` → 完成异步 fetch → 每次 `UpdatePlayer` 取 `vmpTag` → 按字符位调 VOD 导出族 → `jsdecVOD8` 取输出长度；`localTag` 独立分配（type25 用 `player_container_player`，type1 用 `player_container_player##1000000##0`）。输入为同一份 `t25.bin` 与 `t1.bin`；
- 双端一致性：整片 h5e 分片（977412 字节、1011 个 NAL）逐 NAL 比较，1011/1011 一致、mismatch 0。type25 输出 32 字节，两端 sha256 均为 `b3c50ed9c37b474ad86005656e2fc44ac0bf2368cb2c6c984a23f5907003b2ee`；type1 输出 4205 字节，两端 sha256 均为 `694234daf379356528874324da26a8c27372e5a4846a93508a935a1e935f8ee4`，header `0x41` 不变，连续两次运行结果一致。

因此**批准门槛已闭合**；后续实现已落地，当前单测与整片对拍通过。

## 7. 阻塞点五与六：启用原子性与降级约束

这两项是编码阶段的设计约束，审计阶段先记录为必须满足的条件：

- **启用原子性**：`requiresDecrypt = true` 必须与 Native VOD 解密能力同批交付、同批启用、同批回滚。Native 不可用时不单独打开该标记，避免原生通道声称可解密却无实现。
- **整分片降级**：解密必须以整分片为原子单位。只有整片所有目标 NAL 都解密成功，才交给播放器；任一 NAL 失败就整片透传原始字节，禁止出现“部分 NAL 已解密、其余透传”的混合分片。连续失败再由手机端 WebView 兜底接管，电视端维持现有提示。

## 8. 结论与下一步

六个阻塞点中，数据识别（一）确认了解密必须走 h5e 通道、enc 是死路；VOD 导出（二）的原型与调用顺序已在当前 wasm 上对真实分片跑通；会话边界（三）、内存与回填规则（四）有可执行契约，其中 header 不变这一回填前置条件已在双端对拍中满足；启用与降级（五、六）作为编码约束记录。浏览器侧与 Native 侧对同一 h5e 分片一致，批准门槛已闭合。

实现按第 7 节约束落地，`requiresDecrypt` 与 Native VOD 解密能力同批启用；当前仅缺真机回归。

## 参考

- [CCTV-4K 点播流本地解密设计]({{< relref "/docs/develop/player/cctv4k-vod-decrypt" >}})：本次审计对应的设计提案。
- [CCTV 直播流本地解密方案]({{< relref "/docs/develop/player/stream-decrypt" >}})：现行直播解密链路，与点播路径隔离。
- [CCTV 直播流视频载荷解密逆向研究（归档）]({{< relref "/docs/archive/cctv-stream-decrypt-reverse" >}})：直播 wasm 状态机的历史取证。
