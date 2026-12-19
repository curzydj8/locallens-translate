# LocalLens Translate

完全离线的 Android 中英互译应用：文字翻译 + 相机实时翻译 + 拍照/相册 OCR 翻译。
全部推理在本机完成，**APK 不声明 INTERNET 权限**，无账号、无语音、无收藏等未实现功能入口。

## 功能

- **文字翻译**：大输入区、自动判语 / 手动方向（英语 ⇄ 中文（简体）可交换）、
  粘贴、清空、复制译文、长文本自动分段、状态与耗时显示。
- **实时翻译**：全屏相机预览，限频分析（间隔 500 ms、忙碌跳过），
  识别文字后逐行翻译并叠加译文框；结果去重 + 译文缓存；可暂停/继续；
  叠加层可切换「仅译文 / 原文+译文」。
- **相机翻译**：拍照或从相册选图（`ACTION_OPEN_DOCUMENT`），
  结果页原图 + 覆盖框 + 识别/译文列表，复制全部或点选单条复制。

## 模型（全部打包进 APK，首次使用复制到 filesDir）

| 能力 | 模型 | 许可 |
|---|---|---|
| 中→英 / 英→中 | OPUS-MT（Helsinki-NLP）Xenova ONNX INT8 双向，encoder+decoder 非 merged | CC-BY-4.0（署名见 `model-assets/LICENSES.md`） |
| OCR | PP-OCRv4 mobile det/rec ONNX（RapidOCR）+ 6623 字字典 | Apache-2.0 |
| 推理运行时 | ONNX Runtime Android 1.32.0 | MIT |

模型清单、大小与 SHA256 见 `model-assets/manifest.json`、`model-assets/SHA256SUMS`。
翻译为真实神经网络模型推理，不是词典查词。

## 构建（手动，无 Gradle）

```bash
./build.sh
```

产出 `release/locallens-translate-1.0.0-arm64-v8a.apk`（真机）与
`release/locallens-translate-1.0.0-x86_64.apk`（模拟器），附 `release/SHA256SUMS`。
工具链路径可用环境变量覆盖：`JAVA_HOME`、`BT`（build-tools）、`AJAR`（android.jar）、
`KEYSTORE`、`KS_PASS`。默认使用既有本地工具链与 debug keystore 签名
（正式发布须换正式签名）。构建细节与约束见 `docs/ARCHITECTURE.md`。

系统要求：Android 8.0+（minSdk 26），targetSdk 33；仅需 CAMERA 权限（镜头功能）。

## 文档

- `docs/ARCHITECTURE.md` — 模块划分、数据流、构建链
- `docs/MODEL_GUIDE.md` — 模型参数、Tokenizer、解码、OCR 后处理细节
- `docs/OFFLINE_VERIFICATION.md` — 离线保证与验证证据
- `docs/PERFORMANCE.md` — 延迟与体积数据
- `docs/TEST_REPORT.md` — 模拟器实测报告与截图索引
- 探针阶段文档：`docs/ENVIRONMENT_AUDIT.md`、`docs/OCR_PROBE.md`、`docs/MODEL_EVALUATION.md`

## 已知限制

- APK 体积大（双向翻译模型 + OCR + ORT 单 ABI 约 280 MB 量级，模型 Stored 不压缩；
  见 `docs/PERFORMANCE.md` 的压缩对比与瘦身选项）。
- OCR 框为轴对齐简化版（探针为旋转框+透视裁剪），倾斜/透视文字识别率下降。
- OPUS-MT 为 2020 年小模型，译文质量有已知缺陷（否定丢失、标点等，见模型评估）。
- 真机相机与性能未测；模拟器实测见 `docs/TEST_REPORT.md`。
