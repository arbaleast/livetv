# 端侧广告语音 KWS 模型目录 (`assets/ad_kws/`)

本目录用于存放 `sherpa-onnx` 中文流式 KWS（Zipformer Transducer）模型与词表：

- `keywords.txt`：已预置 16 条 A/B 级广告关键词规则，仅含高区分度多字词组，禁用单字与高频日常短词。
- 模型权重与词表文件：
  - `encoder.onnx`
  - `decoder.onnx`
  - `joiner.onnx`
  - `tokens.txt`

## `keywords.txt` 格式

每行一条规则，token 之间用空白分隔，格式如下：

```text
<空格分隔音素> :boost #threshold @<原始展示词>
```

例如：

```text
l ì j í x ià d ān :1.8 #0.20 @立即下单
```

`keywords.txt` 由 `sherpa-onnx` 原生解析，**严禁包含空行或 `#` 注释行**。原生解析器不会跳过它们，且会把行首裸 `#` 当作 threshold 标记解析空串，导致 JNI 层抛出不可捕获的异常并触发 `SIGABRT`；格式说明与分组信息只记录在本 README。

A 级强广告词（高置信触发立即静音，共 10 条）：立即下单、立即抢购、拨打热线、免费领取、限时特惠、扫码购买、买一送一、限时秒杀、点击下方链接、赶紧抢购。前三条的 boost 为 `1.8`、threshold 为 `0.20`，其余七条为 `1.6` / `0.25`。

B 级弱广告词（需在 10 秒滑窗内多次命中才触发静音，共 6 条）：官方旗舰店、下载APP、购物车、抢购热线、优惠券、全国包邮。boost 为 `1.2`、threshold 为 `0.30`。

模型初始化失败时，应用按 Fail-Closed 策略静默降级为关闭；初始化前会按原生解析语义校验 `tokens.txt` 与 `keywords.txt`，校验失败不进入 JNI 构造流程。

将官方 `sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01`（或同系列 int8 量化模型）的 `encoder.onnx`、`decoder.onnx`、`joiner.onnx`、`tokens.txt` 放入本目录后重新构建即可启用端侧 KWS 推理。
