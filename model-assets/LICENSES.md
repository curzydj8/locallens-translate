# 第三方模型与运行时许可证 / Third-party licenses

LocalLens Translate 打包的全部第三方资产如下。文件级清单（大小、SHA256、来源）
见 `manifest.json` 与 `SHA256SUMS`。

## 1. OPUS-MT 翻译模型（zh↔en）— CC-BY-4.0

- 原始模型：Helsinki-NLP `opus-mt-zh-en` 与 `opus-mt-en-zh`
  （Language Technology Research Group, University of Helsinki），
  MarianMT 架构，2020-07-17 版。
- 本应用使用的形态：Xenova 仓库的 ONNX 导出 + 动态 INT8 权重量化
  （per-channel、reduce_range、QInt8），并导出了 SentencePiece pieces TSV。
  上述转换与量化属于对原模型的修改，按 CC-BY-4.0 在此标注。
- 许可证：Creative Commons Attribution 4.0 International (CC-BY-4.0)，
  https://creativecommons.org/licenses/by/4.0/
- 署名要求：分发本应用时须保留本署名，注明模型来自 Helsinki-NLP / OPUS-MT
  并标注 ONNX 转换与 INT8 量化修改。
- 口径说明：`opus-mt-en-zh` 模型卡标注 apache-2.0，但 OPUS-MT 原始发布
  （opus-2020-07-17）的 LICENSE 为 CC-BY-4.0；本项目按从严口径统一以
  CC-BY-4.0 处理两方向（探针核查见 `docs/MODEL_EVALUATION.md`）。
  正式发布前建议法务再确认 en→zh 口径。

## 2. PP-OCRv4 OCR 模型 — Apache-2.0

- 模型：PP-OCRv4 mobile 检测（DB）与识别（CRNN）ONNX 模型，
  经 RapidOCR `rapidocr-onnxruntime 1.4.4` wheel 取得
  （RapidAI/RapidOCR，https://github.com/RapidAI/RapidOCR）；
  上游为 PaddleOCR（PaddlePaddle）PP-OCRv4。
- 字典 `ppocr_keys_v4.txt`（6623 字）由识别模型内嵌 metadata 导出。
- 许可证：Apache License 2.0，
  https://www.apache.org/licenses/LICENSE-2.0

## 3. ONNX Runtime Android 1.32.0 — MIT

- 运行时：Microsoft ONNX Runtime（`onnxruntime-android-1.32.0.aar`），
  本应用仅取用其中的 `classes.jar` 与 `jni/<abi>/libonnxruntime*.so`，
  未合并其 AndroidManifest（其中含 INTERNET 权限与遥测 provider，
  与本应用离线定位冲突，故剥离；见 `docs/OFFLINE_VERIFICATION.md`）。
- 许可证：MIT License，Copyright (c) Microsoft Corporation。
  https://github.com/microsoft/onnxruntime/blob/main/LICENSE
