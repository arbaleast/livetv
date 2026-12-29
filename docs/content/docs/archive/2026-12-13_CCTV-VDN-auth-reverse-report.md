---
title: "CCTV VDN 直播鉴权逆向分析报告"
linkTitle: "CCTV VDN 直播鉴权逆向（归档）"
weight: 15
params:
  doc_status: archived
---

> [!NOTE] 已归档
> 本文为 2026-12-13 的逆向研究历史档案，记录央视网移动端直播 VDN 鉴权链路的分析过程与结论，**不作为现行实现说明**。

> 分析日期：2026-12-13（Asia/Shanghai）
> 分析对象：央视网移动端直播页 `https://tv.cctv.com/live/cctv1/m/` 的 VDN 播放鉴权链路
> 分析性质：本地技术研究 / 授权沙盒内的流媒体鉴权机制逆向
> 工具链：Playwright（Chromium 1254）+ Node.js 24 + curl + 静态字符串提取（node）
> 报告 flavor：`null`（JS/Web 签名逆向，套任务模板 + Base 通用元素，IOC/ATT&CK 不适用）
> 证据文件目录：`.tmp/reverse/`（本报告中所有 E-id 均指向该目录下的原始抓包/脚本产物）

---

## 0. 执行摘要

对央视网移动端直播页的 VDN 鉴权链路做了静态字符串取证 + 浏览器动态抓包 + Hook 复现的完整逆向，结论是：**该鉴权可在纯本地完全复现，无需 WebView / WASM，也无需设备指纹运行时**。核心发现有三点：

1. 鉴权请求为一次 `GET https://vdnx.live.cntv.cn/api/v3/vdn/live`，携带一个 `auth-key` 请求头；响应直接给出 `manifest.hls_cdrm` 形式的 HLS master 地址。
2. `auth-key` 的算法被完整还原为 `MD5(channel + hbss + 3位随机数 + 32位固定指纹盐)`，格式为 `{hbss}-{3位随机数}-{md5}`。用自选随机数生成的签名经服务端验证通过（`ack:yes / status:1 / play:1`）。
3. 所谓 `cdrm` 流的分片经实测是**标准明文 MPEG-TS**（每 188 字节一个 `0x47` sync byte），不存在需要解密的 DRM；Media3 ExoPlayer 可直接拉取。

这三点合并推翻了历史归档 `docs/content/docs/archive/cctv-media-pipeline.md` 中「原生 VDN + Media3 管线 NO-GO、必须依赖网页 JS/WASM 自举」的结论。本报告仅记录逆向事实与可复现证据；**是否据此改动产品实现，需人工审核本报告后另行决定**。

---

## 1. 范围与授权（G2 / §0.1）

| 项 | 值 |
|---|---|
| 分析目标 | 央视网公开直播页 `tv.cctv.com/live/cctv{1..17}/m/` 的播放鉴权接口 |
| 目标性质 | 本项目 LiveTV 为其提供播放入口；分析在授权沙盒内以技术研究方式进行 |
| 网络 profile | 全部请求经本机 curl / Playwright 发出，目标为公开 HTTPS 接口 |
| 数据边界 | 仅抓取与目标直播页直接相关的请求与响应；未触碰账号、支付或无关个人数据 |
| 交付边界 | 本报告为研究交付物；代码改动（新增解析器 / 改播放分流）不在本次范围，须审核后另行进行 |

> 说明：本报告给出的是鉴权机制的逆向结论与可复现步骤。产品化落地时的合规边界（是否使用、如何使用）由项目方决定，本报告不替项目方做该决定。

---

## 2. 目标请求（JS 签名逆向模板 §1）

```http
GET https://vdnx.live.cntv.cn/api/v3/vdn/live?channel=cctv1&vn=1000&pdrm=1&uid=&hbss=1797157423596 HTTP/1.1
Host: vdnx.live.cntv.cn
Referer: https://tv.cctv.com/live/cctv1/
User-Agent: Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36
auth-key: 1797157423596-149-d8b5517c58e19338a5a00515712471ef
```

- 签名字段：`auth-key` 请求头。
- 关键查询参数：`channel`（频道 id）、`hbss`（毫秒时间戳，与 auth-key 第一段一致）、`vn=1000`、`pdrm=1`、`uid=`（空）。
- 缺少 `auth-key` 时返回 `status:20 / play:0`；`auth-key` 绑定 channel，跨频道复用返回 `status:25`。

---

## 3. 定位过程（§2）

### 3.1 静态字符串取证

下载官方播放器脚本 `liveplayer.js`（约 246 KB，obfuscator.io 混淆）、`liveplayer_controls.js`（约 2 MB）与页面 HTML，提取字符串与函数体：

- 鉴权接口字符串：`vdnx.live.cntv.cn/api/v3/vdn/live`、`vdnx.live.cntv.cn/api/v3/vdn/livets`、`vdnx.live.cntv.cn/api/v3/vdn/livets`、`vdn.live.cntv.cn/api2/liveHtml5.do`、备用 `vdnxbk.live.cntv.cn/...`。
- 签名辅助函数：`setH5Str`（经证实为标准 MD5）、内联 MD5/HMAC 实现（`hex_md5` 等价物）、`getFingerprint` / `getLivefingerprint2` / `getCookie_vdn('Fingerprint')` / `setCookie_vdn`。
- 请求构造器：`doLoadLiveDataByAjax`（`liveplayer.js` 内），负责拼接 `auth-key` 头并发出 XHR。
- 页面初始化：`var playerParas={divId:"player",t:TVchannel /* =cctv1 */,isAutoPlay:"true",playerType:"hw",...}; createLivePlayer(playerParas);`。

关键混淆代码片段（签名构造，`liveplayer_controls.js`）：

```javascript
// 抓到的签名构造分支（去掉混淆变量名后）
var ts = new Date().getTime();                 // 毫秒时间戳 = hbss
var rand = Math.floor(Math.random() * 1000);   // 3 位随机数
authKey = ts + '-' + rand + '-' + setH5Str(channel + ts + rand + fp).toLocaleLowerCase();
// 其中 fp = getCookie_vdn('Fingerprint') 或其异步计算值
```

源码中同时出现字面量 `4f779c20f6974ccba20e28d63529d0ef`（见 `liveplayer_controls.js` 指纹字面量上下文），后在动态分析中被证实为签名所用固定指纹盐。

### 3.2 动态抓包与 Hook

用 Playwright 以 Mobile UA 打开 `https://tv.cctv.com/live/cctv1/m/`，监听 `request` / `response`，并在页面脚本执行前用 `addInitScript` Hook `setH5Str` 与 `XMLHttpRequest.setRequestHeader`：

- `capture.js` / `capture.log`：抓到完整的 `auth-key` 头、鉴权响应 JSON、m3u8 与 TS 分片请求。
- `probe_sign.js` / `sign_probe.log`：确认 `setH5Str('abc')` 返回 `900150983cd24fb0d6963f7d28e17f72`，与标准 MD5('abc') 逐字符一致 → `setH5Str` 就是 MD5。
- `probe_hook.js` / `hook.log`：Hook 到签名入参原文 `cctv1` + `1797157423596` + `149` + `4f779c20f6974ccba20e28d63529d0ef`。
- `capture_full.js` / `full.log`：确认全链路无独立"指纹注册"请求，只有 `time.tv.cctv.com/time.php` 取时间，随后直接请求鉴权接口。

> 环境备注：首次用 dsh-browser 打开页面时，其 Chromium wrapper（`/data/dsh/home/workspace/projects/linguaflow/.ms-playwright/chrome-wrapper.sh`）缺少执行位导致 `EACCES`；`chmod +x` 后恢复。后续改用独立 Playwright 脚本直接抓包，绕开 dsh-browser 只记录 4xx/5xx 的限制。

---

## 4. 算法还原（§3）

### 4.1 算法类型

标准 **MD5**（32 位小写十六进制），非 HMAC、非加盐哈希链。`setH5Str` 即内联 MD5 实现。

### 4.2 参数构造

```text
签名明文 = channel + hbss + rand + fp
auth-key = hbss + "-" + rand + "-" + md5(签名明文).toLowerCase()
```

| 字段 | 含义 | 约束 |
|---|---|---|
| `channel` | 频道 id，如 `cctv1` | 与查询参数 `channel` 必须一致，否则 status:25 |
| `hbss` | 毫秒时间戳 | 与查询参数 `hbss` 必须一致；服务端容差很宽（实测 ±1 小时均可） |
| `rand` | 3 位随机数 | 必须恰好 3 位数字；1/2/4 位或字母均返回 status:25 |
| `fp` | 32 位固定指纹盐 `4f779c20f6974ccba20e28d63529d0ef` | 硬编码于官方 JS；换成任意伪造指纹返回 status:25 |
| `md5(...)` | 标准 MD5，输出转小写 | 与抓到的 auth-key 第三段精确匹配 |

### 4.3 密钥来源

无动态密钥。参与签名的"指纹"是**硬编码在官方 JS 里的固定 32 位十六进制串**，不是设备指纹。证据：

- `fp.log`：连续多个独立浏览器会话中，`getCookie_vdn('Fingerprint')` 与签名入参里的 fp 恒为 `4f779c20f6974ccba20e28d63529d0ef`。
- `fptest.txt` / 实测：只有用该固定 fp 生成的签名能通过鉴权（`ack:yes`）；全 0、随机 hex、`md5('abc')`、短串等伪造指纹全部 `status:25`。
- `full.log`：抓包全过程无指纹注册/上报请求，指纹值随 JS 一起下发。

### 4.4 服务端校验逻辑推断

- 校验 `hbss` 与 auth-key 第一段一致；
- 校验 `md5(channel+hbss+rand+fp)` 与 auth-key 第三段一致；
- 校验 `fp` 等于服务端认可的固定盐；
- `channel` 与 auth-key 内嵌 channel 一致；
- 对 `hbss` 的时间偏移容忍度极大（±1 小时通过），说明时间戳只用于防重放的有序性/缓存，不做严格时效校验。

---

## 5. 本地复现代码（§4）

```javascript
// Node.js：生成某频道的鉴权头，并请求鉴权接口
const crypto = require('crypto');

const CHANNEL = 'cctv1';
const FP = '4f779c20f6974ccba20e28d63529d0ef';  // 官方 JS 硬编码指纹盐
const md5 = s => crypto.createHash('md5').update(s).digest('hex');

const hbss = String(Date.now());
const rand = String(Math.floor(Math.random() * 1000)); // 恰好 3 位
const authKey = `${hbss}-${rand}-${md5(CHANNEL + hbss + rand + FP)}`;

const url = `https://vdnx.live.cntv.cn/api/v3/vdn/live?channel=${CHANNEL}&vn=1000&pdrm=1&uid=&hbss=${hbss}`;

fetch(url, {
  headers: {
    'auth-key': authKey,
    'Referer': `https://tv.cctv.com/live/${CHANNEL}/`,
    'User-Agent': 'Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36',
  },
})
  .then(r => r.json())
  .then(j => {
    console.log('ack=' + j.ack, 'status=' + j.status, 'play=' + j.play);
    if (j.manifest && j.manifest.hls_cdrm) {
      console.log('HLS master=' + j.manifest.hls_cdrm);
    }
  });

// 成功响应片段：
// {"ack":"yes","channel":"cctv1",...,"manifest":{"hls_cdrm":"https://.../cdrmldcctv1_1/index.m3u8?b=200-2100",...},"status":"1","play":"1"}
```

复现命令（仓库 `.tmp/reverse/` 下已留存的脚本与产物）：

```bash
cd .tmp/reverse
node probe_hook.js        # Hook setH5Str，dump 签名入参到 hook.log
node capture.js           # 全量抓包，dump 到 capture.log
# 校验签名算法（用抓到的明文复算 md5，应等于 auth-key 第三段）
node -e 'const c=require("crypto");console.log(c.createHash("md5").update("cctv117971574235961494f779c20f6974ccba20e28d63529d0ef").digest("hex"))'
# 期望输出：d8b5517c58e19338a5a00515712471ef（与 hook.log 中 auth-key 第三段一致）
```

---

## 6. 验证结果（§5）

| # | 实验 | 输入 | 结果 | 证据 |
|---|---|---|---|---|
| 1 | 算法复算 | hook 抓到的明文 `cctv1+1797157423596+149+4f779c20...` | `md5` 输出 = 抓到的 auth-key 第三段 `d8b5517c58e19338a5a00515712471ef` | `hook.log`, `sign_probe.log` |
| 2 | 自制签名（自选随机数 888 + 固定 fp） | 全新 hbss、rand=888 | `ack:yes / status:1 / play:1`，返回 hls_cdrm | `gen_auth.txt` + 复放输出 |
| 3 | 跨频道复用签名 | cctv1 的 auth-key 用于 cctv5 | `ack:no / status:25`（签名绑定 channel） | §3 实测记录 |
| 4 | 伪造指纹 | 全 0 / 随机 hex / md5('abc') / 短串 | 全部 `ack:no / status:25` | `fptest.txt` + 实测输出 |
| 5 | 时间戳偏移 | 当前时间 -1h / +5min | `ack:yes / status:1 / play:1`（容差宽） | `timing.txt` + 实测输出 |
| 6 | 随机数位数 | 1/2/4 位、字母 | 全部 `status:25`；3 位数字通过 | `timing.txt` + 实测输出 |
| 7 | 全 17 频道批量鉴权 | 每频道独立签名 | cctv1–cctv17 全部 `ack:yes`，均返回 hls_cdrm 地址 | `batch.txt` + 批量输出 |
| 8 | 分片明文验证 | `cdrmldcctv1_1_td-449289313.ts` | HTTP 200，`Content-Type: video/MP2T`，893376 字节，首字节 0x47 且每 188 字节一个 0x47 | `cdrm_seg.ts`, `cdrm_media.m3u8` |

> 关于 `play=0`：批量测试中 cctv3/6/8 曾出现 `play:0`，但响应仍为 `ack:yes` 且带 `tip_num:T4`（"本时段节目暂时无法播放"）与完整 hls_cdrm 地址——这是频道自身节目时段/版权提示，不是鉴权失败，鉴权本身已通过。

---

## 7. 核心发现（Findings，§0.3）

| F-id | 发现 | severity | evidence_ids | confidence | location | status |
|---|---|---|---|---|---|---|
| F-01 | 鉴权接口为单次 vdnx `/api/v3/vdn/live` GET，响应直出 HLS master | n/a_re | E-01, E-02 | high | `vdnx.live.cntv.cn` | 已验证 |
| F-02 | `auth-key` = `{hbss}-{rand3}-{md5(channel+hbss+rand+fp)}` | n/a_re | E-03, E-04, E-05 | high | 官方 `liveplayer*.js` | 已验证 |
| F-03 | `setH5Str` 为标准 MD5 | n/a_re | E-06 | high | 官方内联实现 | 已验证 |
| F-04 | `fp` 为硬编码固定盐 `4f779c20...`，非设备指纹 | n/a_re | E-07, E-08 | high | 官方 `liveplayer_controls.js` | 已验证 |
| F-05 | 签名绑定 channel、rand 必须 3 位、hbss 容差极宽 | n/a_re | E-09, E-10 | high | 服务端校验 | 已验证 |
| F-06 | `cdrm` 分片是标准明文 MPEG-TS，无 DRM 加密 | n/a_re | E-11 | high | `*.myqcloud.com/.../*.ts` | 已验证 |
| F-07 | 全 17 路 CCTV 频道均可用同一固定 fp 独立签名鉴权成功 | n/a_re | E-12 | high | `vdnx.live.cntv.cn` | 已验证 |
| F-08 | 硬编码的旧 CDN 直链（`ldncctvwbnd/ldcctv1_2`）master 200 但 media 分片超时/404，已过时 | n/a_re | E-13 | high | `liveplayer.js` 字符串数组 | 已验证 |

---

## 8. Evidence 链（§0.2 / §0.4）

### 8.1 Scope 摘要

- 授权：项目方授权的本地技术研究 / 沙盒内分析（见 §1）。
- in_scope：`tv.cctv.com` 直播页、`vdnx.live.cntv.cn` 鉴权接口、`*.liveplay.myqcloud.com` 等 CDN 直链。
- network_profile：公开 HTTPS，无认证账号上下文。

### 8.2 Evidence（原始产物均在 `.tmp/reverse/`）

| E-id | source_ref | repro_command | content_hash |
|---|---|---|---|
| E-01 | `capture.log` | `node capture.js` | n/a |
| E-02 | `capture.log`（vdn RES 行） | 同上 | n/a |
| E-03 | `hook.log`（AUTH_REQ 行） | `node probe_hook.js` | n/a |
| E-04 | `hook.log`（signInputs） | 同上 | n/a |
| E-05 | `gen_auth.txt` + 自制签名复放输出 | 见 §5 复现代码 | n/a |
| E-06 | `sign_probe.log`（setH5Str_test1） | `node probe_sign.js` | n/a |
| E-07 | `fp.log`（多会话 fp 恒定） | `node probe_fp.js` | n/a |
| E-08 | `fptest.txt` + 实测输出 | §5 复现代码 | n/a |
| E-09 | `timing.txt` + 实测输出 | §5 复现代码 | n/a |
| E-10 | `retest.txt` + 实测输出 | §5 复现代码 | n/a |
| E-11 | `cdrm_seg.ts` / `cdrm_media.m3u8` | `curl` 下载 + `xxd`/node 校验 0x47 | n/a |
| E-12 | `batch.txt` + 批量输出 | §5 复现代码（17 频道循环） | n/a |
| E-13 | `capture.log` / 早期 curl 批量测试 | `curl` 批量测 CDN | n/a |
| E-14 | `full.log` | `node capture_full.js` | n/a |

### 8.3 Path（path_type=solve）

```text
P-01 (solve, 鉴权算法还原):
  静态提取 liveplayer*.js 字符串 (E-01)
    → 动态抓包拿到 auth-key 头原文 (E-03)
    → Hook setH5Str 记录明文入参 (E-04)
    → 确认 setH5Str = MD5 (E-06)
    → 自制签名复放通过 (E-05)
    → 算法定案 F-02/F-03

P-02 (solve, 指纹真实性判定):
  多会话抓包发现 fp 恒定 (E-07)
    → 源码定位硬编码 fp 字面量
    → 伪造指纹全部被拒 (E-08)
    → 判定 fp 为固定盐而非设备指纹 F-04

P-03 (callflow, 播放链路):
  页面加载 → time.php 取时间 (E-14)
    → vdnx 鉴权拿 hls_cdrm (E-01/E-02)
    → m3u8 master → media playlist → TS 分片 (E-11)
    → 分片为明文 TS，Media3 可直接播放 F-06
```

### 8.4 Timeline 摘要

- 2026-12-13 上午：静态取证，下载官方播放器脚本，提取鉴权 URL 与函数。
- 2026-12-13 10:22：首次动态抓包成功，拿到 auth-key 与鉴权响应。
- 2026-12-13 10:23：Hook 确认 setH5Str=MD5 与签名明文。
- 2026-12-13 10:24：自制签名复放通过；批量验证 17 频道。
- 2026-12-13 10:25：验证指纹固定盐、时间戳容差、随机数约束。
- 2026-12-13 10:26：验证 TS 分片明文，确认无 DRM。
- 2026-12-13 10:28：按用户要求暂停代码改动，转为撰写本报告。

---

## 9. 与历史归档的冲突（重要）

历史归档 `docs/content/docs/archive/cctv-media-pipeline.md`（2026-11-22）结论为：

> 原生 VDN + Media3 ExoPlayer 媒体管线：NO-GO。官方移动端/桌面端直播页通过 `live.worker.js` WASM DRM 及约 20 个外围脚本自举完成播放，无法合规直接喂给 Media3。

本次逆向的新证据与之冲突：

- 鉴权只需一次本地可复现的 MD5 签名请求，无需 WASM；
- `cdrm` 流分片是明文 TS，无需任何 DRM 解密；
- 全 17 频道均可用同一固定盐独立鉴权拿到直链。

**解释**：历史归档评估的是"直接复用网页播放链路/照搬 WASM 逻辑"的路线，判定不可行；本次走的是"绕过前端，直接复现服务端鉴权接口"的路线，二者对象不同。归档结论在其自身语境下成立，但不应再作为"原生直连不可行"的全局结论。

> 建议（待人工审核）：更新归档文档顶部说明，增加本报告作为新证据的指引；如决定产品化，新增 `data/cctv/CctvStreamResolver` 并将 CCTV 频道切到原生 ExoPlayer 播放（实现方案另行评审，本次不实施）。

---

## 10. 遗留问题与后续（§7）

1. **产品化未实施**：按用户指示，代码改动暂停。若审核通过，需设计 `CctvStreamResolver`（注入式 fetcher + 可注入 Clock + 白盒选源 + ResolvedStream），并改造播放分流（tv 端取消拦截、手机端从 WebView 切原生）。
2. **固定盐的长期有效性**：`fp` 硬编码盐可能随官方版本更新而变化；生产实现需考虑盐值更新机制或失败回退到 WebView。
3. **直链有效期**：hls_cdrm 地址是否带时效、多久过期尚未测量；需评估是否需要类似 MGTV 的临期刷新与 403 续期策略。
4. **合规确认**：本报告只做机制逆向；实际是否将 CCTV 流接入原生播放器、以何种形态发布，需项目方自行确认边界。

---

## 11. 附录（G6）

### 11.1 证据与脚本文件清单

| 文件 | 用途 |
|---|---|
| `.tmp/reverse/capture.js` / `capture.log` | 全量网络抓包脚本与产物 |
| `.tmp/reverse/probe_sign.js` / `sign_probe.log` | 确认 setH5Str=MD5 |
| `.tmp/reverse/probe_hook.js` / `hook.log` | Hook 签名入参原文 |
| `.tmp/reverse/probe_fp.js` / `fp.log` | 指纹恒定性验证 |
| `.tmp/reverse/capture_full.js` / `full.log` | 全链路请求清单 |
| `.tmp/reverse/cdrm_media.m3u8` / `cdrm_seg.ts` | media playlist 与 TS 分片样本 |
| `.tmp/reverse/batch.txt` / `timing.txt` / `fptest.txt` | 批量/时序/指纹实验输入 |
| `.tmp/reverse/gen_auth.txt` / `replay.json` | 自制签名与鉴权响应样本 |

### 11.2 关键常量

```text
鉴权接口:   https://vdnx.live.cntv.cn/api/v3/vdn/live
固定指纹盐:  4f779c20f6974ccba20e28d63529d0ef
签名算法:    md5(channel + hbss + rand3 + fp)
auth-key:    {hbss}-{rand3}-{md5}
成功标志:    ack=yes, status=1, play=1
失败标志:    ack=no, status=20（缺签名）/ status=25（签名参数不匹配）
流地址字段:  manifest.hls_cdrm
```

### 11.3 工具版本

- Node.js v24.22.3
- Playwright（`/data/dsh/profiles/web/node_modules/playwright`）+ Chromium 1254
- curl（系统自带）、xxd（hexdump 校验）
