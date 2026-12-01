# 端侧广告语音 KWS 模型目录 (`assets/ad_kws/`)

本目录用于存放 `sherpa-onnx` 中文流式 KWS（Zipformer Transducer）模型与词表：

- `keywords.txt`：已预置 A/B 级广告关键词词表（仅含高区分度多字词组，禁用单字/高频日常短词）。
- 模型权重文件（未入库大模型二进制时，应用启动会按 Fail-Closed 策略自动静默降级为关闭，绝不崩溃）：
  - `encoder.onnx`
  - `decoder.onnx`
  - `joiner.onnx`
  - `tokens.txt`

将官方 `sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01`（或同系列 int8 量化模型）的上述 4 个文件放入本目录后重新构建即可启用端侧 KWS 推理。
