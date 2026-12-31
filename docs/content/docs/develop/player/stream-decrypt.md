---
title: CCTV 直播与点播流本地解密方案
linkTitle: CCTV 流本地解密方案
description: 针对央视直播分片视频载荷被加密导致原生播放花屏的问题，说明已落地并在真机验证通过的 wasm 解密链路、DataSource 内联接入方式、模块协作与验证结论
weight: 70
params:
  doc_status: implemented
---

> [!IMPORTANT]+ 已落地并验证
> 本页解密链路已完成实现并在真机验证通过：央视 1–17 原生播放清晰出画，逐分片解密日志与抽帧证据齐全（见[验证结论](#6-验证结论)）。鉴权与地址解析链路仍沿用 [CCTV 直播鉴权机制与原生直连]({{< relref "/docs/develop/data/cctv-auth" >}})，本页只描述新增的解密环节。

> [!WARNING]+ 问题背景
> 现行原生直连能正确复现鉴权签名并拿到 HLS 分片，但央视 1–17 直播在 Media3 下出现灰屏与花屏：MPEG-TS 容器是明文，视频 NAL 载荷却另有加密层。这条加密并非固定密钥的静态 TEA，而是由官方 wasm 播放器按会话动态派生参数；完整取证见[逆向研究档案]({{< relref "/docs/archive/cctv-stream-decrypt-reverse" >}})。

## 1. 问题与已验证结果

```text
问题：鉴权正常、分片能下载，但画面灰 / 花
  └─ 根因：视频 NAL 载荷另有动态加密层（非静态 TEA）
  └─ 后果：原生主路径不可用 → 大量回落 WebView 兜底

已验证结果（真机离线对拍，CCTV-1 真实分片）
  ├─ 原始密文分片：98 个 H.264 解码错误，抽帧为纯灰
  ├─ 解密后分片：0 个解码错误，画面完全清晰
  └─ 结论：加密层可稳定还原，原生出画路径成立
```

## 2. 方案主线：触发到出画

### 2.1 DataSource 内联解密链路

解密链路不改鉴权、不改播放器主体，只在分片字节流送进 Media3 之前，由 DataSource 内联调用 wasm 解密器解出视频 NAL 载荷。

```mermaid
flowchart TD
    Pick["频道选择 cctv1–cctv17"] --> Resolve["CctvDnStreamResolver 鉴权拿到 hls_cdrm master（沿用现行实现，不变）"]
    Resolve --> Ds["Media3 用带解密能力的 DataSource 请求真实 CDN 分片"]
    Ds --> Read["DataSource 读取分片字节流"]
    Read --> Jni["经 JNI 调用 wasm 解密器逐分片解出视频 NAL 载荷"]
    Jni --> Back["把解密后的字节流交回 Media3"]
    Back --> Play["Media3 硬解出画（沿用现行 PlayerManager，不变）"]
```

关键取舍是**把解密挂在 DataSource 与 CDN 之间，而不是再起一个本地 HTTP 代理**：DataSource 本就是分片字节进入播放器的入口，在这里内联解密，天然复用播放器已有的切台、重试、缓存与生命周期管理；不额外占用回环端口，也没有代理线程的启停与端口冲突问题。这条链路落在[架构图]({{< relref "/docs/develop/architecture" >}})里 `media/` 层已有的 DataSource 扩展点（现行 `ScopedHeaderDataSourceFactory` 属于同类机制）。

### 2.2 不采用本地 HTTP 代理的原因

本地回环代理方案（在播放器与 CDN 之间改写分片地址为本地地址）未被采用，原因有三条：

```text
1. 多一层端口占用与生命周期管理，切台 / 进程回收时要处理端口冲突与清理
2. 代理与播放器是两个生命周期，切台时要额外同步解密会话状态，易错
3. DataSource 本就是字节入口，内联解密能用更少代码复用播放器已有的全部状态机
```

## 3. 模块协作与职责

| 模块 | 职责 | 改动性质 |
|---|---|---|
| 鉴权与流解析（`data/cctv/`） | 继续产出 master / 分片地址，鉴权链路整体不变 | 不改动 |
| 解密 DataSource（`media/` 新增） | 继承现有带 Host 白名单的 DataSource；读取分片字节后经 JNI 调解密器，回写解密结果 | 新增 |
| wasm 解密器（JNI + native） | 把官方 H5E wasm 转成 C（wasm2c），经 JNI 暴露“输入 TS、输出解密 TS”单一接口；维护会话状态 | 新增 |
| 播放器（`player/PlayerManager.kt`） | 构建 DataSource 时为 CCTV 域名装配解密 DataSource；播放状态机不变 | 局部扩展 |

分层边界继续遵守[架构图]({{< relref "/docs/develop/architecture" >}})：`data/` 只负责鉴权与地址，解密能力放在 `media/` 与 native 层，纯 Kotlin 的策略与播控规则不受污染。native 代码作为 CMake 外部构建目标接入，不改变单 `app` 模块的工程形态。

## 4. 解密器驱动要点

解密器复刻官方 wasm 播放器的会话驱动，不是固定密钥的静态算法。落地时须保留以下已验证要点，任一改动都可能让画面退回花屏：

| 要点 | 说明 |
|---|---|
| 播放器标签 | 用当前直播页实际使用的 video 元素标识参与密钥派生，不能换成临时值或历史值 |
| 页面来源 | 参与派生的页面地址取当前直播页域名，随官方版本变动需重新标定 |
| 更新驱动 | 每个 NAL 解密前先调用一次 wasm 的 UpdatePlayer，用其产出值选择本轮的变换步骤 |
| 会话生命周期 | 同一个会话参数须贯穿初始化、更新与全部解密调用；切台时重建会话 |
| 分片独立性 | 当前直播分片可独立解密，每个分片前重置 native 模块状态即可，不依赖跨分片控制 NAL |

> [!NOTE]+ 版本适配风险仍在
> 官方 wasm 会随版本变化，标签、页面地址与派生参数都要跟进标定。这正是保留 WebView 兜底的原因；离线对拍脚本是每次版本变动后的第一道校验。

## 5. 异常边界与降级

- **解密失败或 wasm 初始化失败**：DataSource 回退透传原始分片，不阻塞播放；若持续花屏，则由现行手机端 WebView 兜底通道接管。
- **回源失败**：透传错误状态给播放器，复用现有重试状态机，不额外吞错。
- **会话过期**：重新走一次 wasm 初始化与会话建立；连续失败则判定原生通道失效，回落兜底。
- **电视端**：电视端无 WebView 兜底，若解密通道不可用，维持现状提示，不引入新引擎。

## 6. 验证结论

```text
离线对拍（已完成）
  ├─ 取流：CCTV-1 真实 cdrmld 分片，Lavf UA + 直播页 Referer
  ├─ 环境：wasm2c 产物在 Android arm64 真机执行（动态链接）
  ├─ 指标：原始密文 98 个解码错误 → 解密后 0 个
  └─ 视觉：抽帧从纯灰恢复为完整清晰画面（台标 / 节目 / 字幕正常）

落地后验证（已完成）
  ├─ 单元测试：判定策略与分段读取共 7 条新增用例通过，全套 JVM 单测全绿
  ├─ 全量构建：lintDebug + testDebugUnitTest + assembleDebug 全部通过
  ├─ 打包确认：libcctvdecrypt.so 已打入 arm64-v8a 分包
  └─ 真机播放：央视 1–17 原生出画清晰，逐分片“分片解密完成”日志连续出现，花屏消失
```

真机播放经 Media3 ExoPlayer（HLS）原生路径出画，非网页兜底；播放期间连续分片均走 native 解密，未出现“解密不可用 / 透传”降级日志。

## 7. CCTV-4K 点播通道

点播轮播与直播共用同一份 wasm 和 wasm2c 产物，但会话标签与导出函数族独立：

- 解析结果走 `CctvVod4kResolver`，`requiresDecrypt = true`，`autoAdvanceOnEnd = true`。
- `CctvDecryptPolicy.isVodChannel` 判断分片 URL 的 `/asp/h5e/` 或 `/asp/enc.../` 路径；`CctvDecryptDataSource` 对点播 URL 走 `CctvNativeDecryptor.decryptVodTransportStream`。
- Native 侧使用点播标签 `player_container_player`、页面来源 `https://tv.cctv.com`，`InitPlayer` 后等待 600 ms 落配置，再按 `type25` 使能、`type1/type5` 载荷走 `jsdecVOD0..8`（`ma..ua`）；`type24` 与其他 NAL 原样透传。
- 解密以整分片为原子单位：任一目标 NAL 解密失败或 wasm trap 时返回 `null`，DataSource 透传原始分片；`CctvVod4kResolver` 的 `requiresDecrypt` 与 native 能力同批启用。
- 离线对拍：h5e 通道真实分片（977412 字节、1011 个 NAL）两端逐 NAL 一致，mismatch 0；实现与设计依据见 [4K 点播流本地解密设计]({{< relref "/docs/develop/player/cctv4k-vod-decrypt" >}})。

## 8. 代价与限制

- 增加一份 wasm2c 生成的 native 代码与预编译 `libcctvdecrypt.so`，包体相应增大；native 代码需随官方 wasm 版本跟进维护，离线对拍脚本是每次版本更新的第一道校验。
- 预编译 so 按 16 KB 页对齐（ELF 的 `PT_LOAD` 段对齐值为 `0x4000`），满足 Android 15+ 设备的 16 KB 页要求，避免系统提示段对齐检查失败。常规 Gradle 构建不依赖本机 NDK / CMake；只有官方 wasm 版本更新、需要重编 so 时才用 NDK r27c，重编脚本 `scripts/rebuild-cctvdecrypt-16k.sh` 内置链接对齐与 JNI 符号自检。
- Release 混淆通过 `proguard-rules.pro` 显式保留 `com.livetv.android.media.CctvNativeDecryptor`（与 sherpa-onnx 规则并列），避免 JNI 按类名与方法名反向查找时被裁剪或重命名；该保留不依赖默认 Android 混淆规则。
- 分片解密采用“一次性读完整片”方式，单分片内存占用约 1–2 MB，由分段缓冲供播放器消费。
- 解密器是会话状态机，切台时由播放器通知 native 释放线程上下文；极端并发或 wasm 版本突变时自动降级透传，由网页兜底接管。

## 参考

- [CCTV 直播流视频载荷解密逆向研究档案]({{< relref "/docs/archive/cctv-stream-decrypt-reverse" >}})：取证过程、失败路线与参考实现比对。
- [CCTV 直播鉴权机制与原生直连]({{< relref "/docs/develop/data/cctv-auth" >}})：现行鉴权与播放链路。
- [版本基线与运行参数]({{< relref "/docs/reference/parameters" >}})：解密器会话参数与阈值集中落点。
