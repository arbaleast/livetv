---
title: CCTV-4K 点播流本地解密
linkTitle: 4K 点播解密
description: cctv4k 点播轮播 h5e 通道载荷的本地解密契约：type25 为使能 NAL、type1/5 载荷走同源 wasm VOD 导出族，覆盖 C 层分派、会话驱动、宿主参数、测试与降级边界
weight: 27
params:
  doc_status: archived
---

> [!NOTE] 已归档
>
> 本页仅作历史设计与离线验证依据留存，不作为现行实现入口；现行播放边界以[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})与[CCTV-4K 点播原生 Media3 链路与回退边界]({{< relref "/docs/develop/player/cctv4k-native-media3" >}})为准。

> [!IMPORTANT] 当前路由与启用前提
> 本地解密实现、JVM 单测与离线整片对拍已存在；原生 wasm 解密在真机/主机触发 `wasm trap during vod-output: Out-of-bounds access in linear memory`，trap 未闭合。`cctv:cctv4k` 当前不进入原生路由：手机端由 `CctvWebPlayerActivity` 兜底，电视端返回不支持提示。恢复原生前须查清 C 侧 trap 根因、对齐 wasm 版本并重做逐 NAL 对拍；本页记录已编码的解密契约与恢复门槛。

本页记录 `cctv4k` 点播轮播 h5e 通道本地解密的现行代码契约与边界。原生路由现状见[CCTV-4K 点播原生 Media3 链路与回退边界]({{< relref "/docs/develop/player/cctv4k-native-media3" >}})，直播与点播解密的分层边界见[CCTV 直播与点播流本地解密方案]({{< relref "/docs/develop/player/stream-decrypt" >}})。

## 1. 结论与背景

`cctv4k` 原生解析结果以 `requiresDecrypt = true` 标记 h5e 载荷；若把 `requiresDecrypt` 保持为 `false`，Media3 会把加密载荷直接送入解码而花屏。只读审计确认：同一个视频的 enc 与 h5e 两条通道载荷相同，enc 通道只有携带 license 参数的 type24、没有使能 NAL，走它是死路；h5e 通道以 type25 为使能 NAL、type1/type5 为被加密载荷，用同源 wasm 的 VOD 导出族解密。浏览器侧与 Native 侧已在同一真实 h5e 整片分片上得到逐 NAL 一致、header 不变的合法解密结果；真机 C 侧仍存在 wasm trap 阻塞，恢复原生前须按审计要求重做验证。

实现路径是复用现有同源 wasm 的 VOD 导出族，在 C 层按会话通道分派解密，目标锁定 h5e 通道。生成产物已含所需符号，无需重新生成 wasm2c；宿主参数已由官方 worker 实测确定。取证与门槛判定见[CCTV-4K 点播解密只读调用链审计报告]({{< relref "/docs/archive/cctv4k-vod-decrypt-audit" >}})。本页只给结论与设计，不追真 4K 签名逆向。

## 2. 问题定位

### 2.1 花屏的直接原因

原实现中 `CctvVod4kResolver` 的解析结果把 `requiresDecrypt` 置为 `false`，画面未经解密直接送进 Media3 解码成花屏。把 `requiresDecrypt` 直接置 `true` 同样无效：原直播解密器 `cctv_decryptor.c` 的 `decrypt_nal` 按播放器标签里的 `"0123456"` 字符选直播导出族 `da..la`，对 VOD 导出族 `ma..ua` 零引用；若再走 enc 通道，分片里只有 type24 的 license 元数据 NAL，没有使能信号。这一 oracle 结果记录在[CCTV 直播流视频载荷解密逆向研究（归档）]({{< relref "/docs/archive/cctv-stream-decrypt-reverse" >}})。

对样本 #1《味道》的 h5e 分片实测：type1 载荷首字节 `9a 21 36 22 3f d7 f3 83`，type5 载荷首字节 `88 ...`，type25 使能 NAL 的头为 `79 01 01 09...`、`payload[0] == 1`；同一视频的 enc 分片中 type1/type5 载荷与 h5e 完全一致，只是把 type25 换成了 type24。视频载荷本身是同一份，差别只在封装信令。

### 2.2 点播与直播的区别

| 维度 | 直播 `cdrm` | 点播 `h5e` / `enc` |
|---|---|---|
| 加密 NAL 类型 | type1 / type5 | type25 使能 + type1 / type5 载荷（h5e 通道） |
| 解密导出族 | `jsdecLive0..8`（`da..la`） | `jsdecVOD0..8`（`ma..ua`） |
| 子 m3u8 密钥描述 | 无 `EXT-X-KEY` | 无 `EXT-X-KEY` |
| 会话参数 | 标签 + 页面来源 + `blob:` 地址 | 播放器标签 `player_container_player` + 页面来源 `https://tv.cctv.com` + `blob:` 地址，官方 worker 实测 |
| 输出函数 | `la` | `ua` |

## 3. 可行性证据

### 3.1 wasm 同源且导出齐全

点播页 wasm 与已入库直播 wasm 字节相同。worker 脚本把两套导出并列暴露：`jsdecLive0..8` 映射 `da..la`，`jsdecVOD0..8` 映射 `ma..ua`。两套变换函数签名相同，均为 `(player, data, len, hostLen) -> i32`。

### 3.2 wasm2c 产物已含 VOD 符号

生成头文件 `cctv_h5e_wasm.h` 已声明 `ma..ua` 的 extern，生成 C 文件 `cctv_h5e_wasm.c` 已含实现（`ma` 在定义处）。因此本路径不需要重新生成 wasm2c，C 层可直接调用 VOD 导出族。

### 3.3 license 参数不参与解密计算

两条通道的子 m3u8 都只有分片列表，没有 `EXT-X-KEY`，不是标准 AES-128。enc 通道的 type24 携带 `drm/udrmGetLicense` 参数，指向内网地址且不可达；h5e 通道没有 type24。对拍证明解密全程不依赖这次 license 请求成功：只需 `InitPlayer` 后等待约 600 ms 即可稳定解密。license 参数不构成需要复现的独立 HTTP 步骤，解密目标锁定 h5e 通道即可。

### 3.4 宿主参数已实测确定

wasm 经 emval 回调从宿主取三个值：播放器标签 `player_container_player`、页面来源 `https://tv.cctv.com`、页面地址为 `blob:` 形式，由官方 worker 实测得到。现有直播解密器硬编码的是直播值（`h5player_player`、`tv.cctv.com`、`blob:...`），源码注释明确：把标签换成 VOD 值才能产生有效 transform key。点播路径使用点播实测值，不复用直播值。

## 4. 实现设计

### 4.1 解密分派流程

```mermaid
flowchart TD
    Route["解析结果锁定 h5e 通道"] --> Seg["h5e 分片进入 DataSource"]
    Seg --> Open["native 读取 TS 分片"]
    Open --> Scan["逐 NAL 扫描类型"]
    Scan --> Q{"NAL 类型"}
    Q -->|"type 25 且 payload 首字节为 1"| Enable["置 shouldDecrypt"]
    Enable --> Vod["type1 / type5 走 VOD 导出族 ma..ua"]
    Q -->|"type 1 / 5 且已使能"| Vod
    Q -->|"其他类型"| Pass["原样透传该 NAL"]
    Vod --> Out["ua 输出并回填 TS"]
    Pass --> Back["字节流交回 Media3"]
    Out --> Back
    Back --> Play["Media3 硬解出画"]
```

enc 通道不作为解密目标：它没有 type25 使能 NAL，只有携带 license 参数的 type24，native 侧对该通道直接透传。

### 4.2 C 层分派

- 点播会话独立走 VOD 分支，不复用直播的标签位驱动；`decrypt_nal` 先按会话通道区分直播与点播，点播内再按 NAL 类型处理。
- 点播分支先解 type25（`payload[0] == 1`）置 `shouldDecrypt`，随后 type1 与 type5 走 VOD 导出族 `ma..ua`；type24 与未使能在点播通道下原样透传。
- VOD 导出族与直播导出族同为四参数接口，在 C 层按会话模式独立分派，不按标签字符复用直播函数表。

### 4.3 会话驱动

- VOD 与直播的初始化、更新和解密顺序不同，VOD 用独立会话路径，不复用直播的标签位驱动。
- 同一会话参数贯穿初始化、更新与全部解密调用；切台重建会话。
- 宿主参数取点播页实测值，定值写入[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，本页不复制数值。

### 4.4 Kotlin 装配

- `CctvVod4kResolver` 把 `requiresDecrypt` 改为 `true`。
- `PlayerManager` 已按 `requiresDecrypt` 装配解密 DataSource，无需改装配代码。
- `CctvDecryptPolicy.shouldDecrypt` 按分片 URL 判断；两条点播通道的分片都是 `.ts`，命中现有规则，无需改策略。

### 4.5 分层边界

- 改动集中在 native 解密器与 `data/cctv` 的解析标记，不动播放状态机，不新增重型依赖，不加频道或 URL 硬编码。
- 单 `app` 模块与现有包结构保持不变，继续遵守[代码地图与分层架构]({{< relref "/docs/develop/architecture" >}})的单向依赖红线。

## 5. 测试与验证

- 纯 JVM 单测：NAL 类型到导出族的分派策略、type25 使能判定、点播会话参数取值。
- 离线对拍：取 h5e 通道真实分片，浏览器侧与 Native 侧逐 NAL 对拍。已完成：整片 977412 字节、1011 个 NAL 全部一致，type25 与 type1 两端 sha256 相同。
- 全量门禁：`lintDebug`、`testDebugUnitTest`、`assembleDebug` 全绿，确认 `libcctvdecrypt.so` 打入 arm64 分包。
- 真机播放验收前提：清除原生 wasm trap 后，4K 原生清晰出画，连续分片走 native 解密，无花屏；手机端与电视端分别验证。

## 6. 风险与降级

- 官方 wasm 随版本变化，播放器标签与页面来源要重新标定；离线对拍脚本是每次版本变动后的第一道校验。Native 侧对拍可在本机用 zig cc 编译 wasm2c 产物完成，不依赖 arm64 预编译库。
- 解密失败或 wasm 初始化失败时，DataSource 透传原始分片；手机端由 WebView 兜底接管，电视端无兜底，维持现有提示。机制见[央视网页兜底与跨引擎切换]({{< relref "/docs/develop/player/webview-fallback" >}})。
- 所谓 4K 实际最高 `1920x1080`：master 声明 720p 与 1080p 两档，没有 3840x2160。本设计目标是清晰出画，不是真 4K。

## 7. 文档归属与后续

- 实现已落地，编码约束与在线行为见[CCTV 直播与点播流本地解密方案]({{< relref "/docs/develop/player/stream-decrypt" >}})。
- 后续改动若改变本页结论，同步更新，不在此保留过程叙述。
- 运行参数写入[版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})，保持单一权威。
