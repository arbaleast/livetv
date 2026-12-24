---
title: "CCTV 直播流视频载荷解密逆向研究（归档）"
linkTitle: "CCTV 流解密逆向（归档）"
weight: 20
params:
  doc_status: archived
---

> [!NOTE] 已归档
> 本文为 2026-12-13 的逆向研究档案，记录 CCTV 直播 `cdrm` 分片视频载荷加密的取证过程、失败路线与结论，**不作为现行实现说明**。现行播放链路请以[代码地图与分层架构]({{< relref "/docs/develop/architecture" >}})和[CCTV 直播鉴权机制与原生直连]({{< relref "/docs/develop/data/cctv-auth" >}})为准；拟议的原生解密方案见[CCTV 直播流本地解密方案]({{< relref "/docs/develop/player/stream-decrypt" >}})。

> [!NOTE]+ 研究缘起
> [CCTV 直播鉴权机制与原生直连]({{< relref "/docs/develop/data/cctv-auth" >}})记录了「鉴权签名可本地复现、分片是标准 MPEG-TS」这一历史结论。后续真机观察发现央视 1–17 直播在原生 Media3 下**出现灰屏与花屏**，促使本轮重新取样：TS 容器确实明文，但视频 NAL 载荷另有加密层。本档案保存这次重新取证的全过程。

## 一、结论摘要

- `cdrm` 分片的 **MPEG-TS 容器是明文**（每 188 字节一个 `0x47` 同步字节），但**视频 NAL 单元的载荷字节被加密**，直接喂给 Media3 会解码出灰屏与宏块错误。
- 加密不是固定密钥的静态 TEA：以 NAL 第 16 字节起的 16 字节作 key、从第 32 字节起每 80 字节解一个 8 字节 TEA 块的静态方案，只能把画面从纯灰（约 4–6 KB 单帧）恢复到局部有细节（约 25 KB），**仍残留 41 个宏块解码错误**；对 key 偏移与步长做二维穷举（偏移 5/16 × 步长 8/16/32/40/64/80）全部落在 38–49 错误区间，无一收敛到个位数。
- 决定性依据：当前直播流每个 VCL NAL 携带**不同的 key**（一段 1.1 秒取样里 21 个 NAL 出现 21 种 key），且 `(NAL 长度 - 32) % 80` 余数不为 0；这些特征与「单一固定 key + 固定步长网格」的静态 TEA 不相容，指向**由 wasm 状态机按会话动态派生密钥与参数**的加密模型。
- 完全解密的可行路径是把官方 wasm 播放器转成 C（wasm2c）后经 JNI 在**本地 HTTP 代理**里逐分片解密，再交给 Media3。本轮已验证：当前 wasm 可被 `wasm2c` 成功转换（约 1.3 MB C + 7.6 KB 头），其 39 个导出函数与 544 项函数表与公开参考实现 `NativeWasmTv` 的驱动完全对得上；但**尚未在当前流上跑通端到端解密**，因此该路径仍属强可行性信号，不是已完成验证。

## 二、取证过程

### 2.1 重新取样：鉴权链路仍然成立

用 Lavf UA 加 `Referer: https://tv.cctv.com` 重新走 VDN 鉴权，成功拿到 master playlist 与一个约 992 KB 的 `cdrm` 分片（CDN 为 myqcloud）。关键点：**浏览器 UA 会被 403**，必须用 `Lavf/60.10.100` 系列 UA 才能取到分片。

对该分片提取 H.264 NAL，类型分布为 `{1:98, 5:2, 7:2, 8:2, 9:100}`，**没有历史文档里提到的 type 25 使能 NAL**。

### 2.2 切片头是明文，加密在宏块层

对首个 IDR（NAL 类型字节 `0x65`）在正确 RBSP 起点做 exp-golomb 解析：`first_mb_in_slice=0`、`slice_type=7`（I 帧）、`pic_parameter_set_id=0`，三项全部合法。这说明 NAL 头部未被加密，被加密的是**宏块层载荷**——这正是「容器可见、画面却花」的原因。

### 2.3 配对会话鉴权排除 AES 密钥假说

一次鉴权抓 manifest →  master playlist 变体 → 下载对应分片 → 配对会话 id。会话 id 后 16 字节固定为 `cdacb023a1e2bfd656d5b4d91486031b`、前 16 字节随机。用配对会话 id 及其 9 种派生（md5、sid 拼接时间等）分别以 AES-128/256 的 CBC/ECB/CTR 模式解密 IDR 载荷，零比例恒定在 0.4、`EP003` 校验恒为 0，**全部失败**。结论：客户端会话 id 不是 AES 密钥，AES 路线排除。

### 2.4 静态 TEA 的部分成功与彻底失败

依据公开实现 `DevLARLEY/cctv-decrypt`（TEA 16 轮，delta `0x9E3779B9`，sum 初值 `delta << 4`）在 Node 侧实现解密：

- 对早期配对分片，解密后单帧从 4–6 KB 灰屏跃升到约 25 KB（出现画面细节），但宏块错误不降反升（49 > 原始 41）。
- 对 Lavf UA 重新取的分片做 EPB-aware 静态 TEA（key 取 NAL `[16:32]`，从第 32 字节起每 80 字节解 8 字节块），错误从原始 49 降到 41，抽帧从 4.3 KB 升到 21 KB。
- 从纯 IDR 起解码验证（排除跨分片参考缺失的干扰）：41 个宏块错误、36 个 Reference 越界、4 个 intra 错误；从第二个 IDR 起解码仍有 22 个错误。
- 二维穷举 key 偏移 × 步长（见结论摘要）无一收敛。至此静态 TEA 被彻底排除。

### 2.5 wasm 状态机判断

综合三点——每 NAL 不同 key、步长网格整除不成立、历史版本 classic TEA 曾可用而当前不可用——判定当前 `cdrm` 流由官方 wasm 播放器的 VMP 状态机按会话动态派生密钥与解密参数。这与公开的 wasm VMP 分析（52pojie 相关帖）以及 `NativeWasmTv` 采用 wasm2c + JNI 而非静态 TEA 的实现选择一致。

## 三、参考实现可比性验证

公开仓库 `yangmain/NativeWasmTv` 提供了一条已在真机验证、支持 cctv1–17 直播的完整路径：把官方 H5E wasm 转成 C，经 JNI 暴露 `decryptTransportStream`，由本地 HLS 代理逐分片解密后再交给播放器。本轮比对其驱动与当前 wasm：

| 比对项 | 参考实现 | 当前 wasm | 结论 |
|---|---|---|---|
| wasm2c 转换 | 已转换 | 成功产出约 1.3 MB C + 7.6 KB 头 | 可行 |
| 函数表项数 | `TABLE_ELEMENTS = 544` | 导出表后函数表 `count=544` | 一致 |
| 导出函数 | `ca da ... Ba Ca Da` 等 | 39 个导出，含 `ca da ea fa ... Ba Ca Da Ea Fa ... Oa` | 驱动命名可映射 |
| 会话标签 | `PLAYER_TAG = "h5player_player"` | 页面播放器同族标识 | 需实机复核 |
| wasm 版本 | 历史版本 | 哈希前缀 `f94a1562`（参考实现记录为 `b645471c`） | 版本不同，参数需重新标定 |

结论：路线可复用，但 wasm 版本差异意味着密钥派生参数、播放器标签与配置串必须以当前页面实际取值为准，不能直接照搬参考实现的常量。

## 四、遗留问题与交接

- 尚未在当前流上完成 wasm2c 端到端解密验证；需在本地用 `wasm-interp` 或编译后的 C 驱动跑通一个分片，确认宏块错误降到个位数。
- 需确认当前直播页的播放器标签、页面地址与配置串（参考实现的 `h5player_player` / `https://tv.cctv.com` / `H5PLAYER_CONFIG` 系列常量可能已变）。
- 历史文档 `drpy-node/docs/cctv-h5e-plugin-design.md` 曾记录 classic TEA 可把 122 个 ffmpeg 错误降到 3 个，判断为更早版本行为，不作为当前流依据。
- 相关素材：`docs/2026-12-13_CCTV-VDN-auth-reverse-report.md`（鉴权签名研究档案，随仓库但不随站点发布）。

## 参考

- `DevLARLEY/cctv-decrypt`：TEA-16 解密与 TS PID 聚合散回的公开实现。
- `yangmain/NativeWasmTv`：wasm2c + JNI 本地代理的完整真机方案。
- `letr007/CCTVVideoDownloader` 的 `cctv_h5e_decrypt.hpp`：header-only 的 oracle 验证实现。
- `cctv-h5e-decrypt` 的 `decrypter.ts` / `nalutil.ts`：点播 h5e 的 wasm VMP 状态机与 NAL 切分参考。
