# LocalLens Translate

完全离线的 Android 中英互译应用：文字翻译 + 相机实时翻译 + 拍照/相册 OCR 翻译。
全部推理在本机完成，**APK 不声明 INTERNET 权限**，无账号、无语音、无收藏等未实现功能入口。

## 下载

预编译 APK 在 [Release v1.0.3](https://github.com/curzydj8/locallens-translate/releases/tag/v1.0.3)：

- 真机（arm64）：[locallens-translate-1.0.3-arm64-v8a.apk](https://github.com/curzydj8/locallens-translate/releases/download/v1.0.3/locallens-translate-1.0.3-arm64-v8a.apk)（279,579,054 字节，SHA256 `7357904d47532a8050ece883913bbbc10208aca726a854e4e729adcd3b47768c`）
- 模拟器（x86_64）：[locallens-translate-1.0.3-x86_64.apk](https://github.com/curzydj8/locallens-translate/releases/download/v1.0.3/locallens-translate-1.0.3-x86_64.apk)（288,229,800 字节，SHA256 `259abe4c78bc9b54ddc260cb3801da70987e554a8d82cf227c135c1cb8fd364e`）
- 校验文件：[SHA256SUMS](https://github.com/curzydj8/locallens-translate/releases/download/v1.0.3/SHA256SUMS)

系统要求 Android 8.0+；debug 签名；摄像头方向已真机确认，v1.0.3 版式与性能待真机复测（见「已知限制」）。

## 功能

- **文字翻译**：大输入区、自动判语 / 手动方向（英语 ⇄ 中文（简体）可交换）、
  粘贴、清空、复制译文、长文本自动分段、状态与耗时显示。
- **文字自动翻译**：输入后 600ms 防抖自动翻译，交换语言后自动重译，无需点按钮。
- **智能镜头（实时翻译）**：主屏中间大圆「相机」按钮进入；全屏相机预览，限频分析（间隔 500 ms、忙碌跳过），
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

产出 `release/locallens-translate-1.0.3-arm64-v8a.apk`（真机）与
`release/locallens-translate-1.0.3-x86_64.apk`（模拟器），附 `release/SHA256SUMS`。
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
- 摄像头方向已在真机确认（v1.0.1 修复后）；v1.0.3 快门/相册版式、镜头 OCR 叠加与飞行模式全路径待真机复测，模拟器实测见 `docs/TEST_REPORT.md`。

## 变更记录

- **1.0.3（versionCode 4，2026-12-19）**：版式修正——快门与相册
  移到相框（预览区）底部而非页面最底部：预览区占上部，快门白圆
  「译」叠放在预览区底部中间、贴近预览底边（下缘距底边 16dp），
  相册圆钮在预览区左下角同排，状态行在快门上方，白色语言条在
  预览下方。已上传 GitHub（Release v1.0.3），版式待真机复测。
- **1.0.2（versionCode 3，2026-12-19）**：智能镜头页快门圆钮与相册
  按钮移到镜头页最底部一行（左侧相册、中间白圆快门「译」），
  语言条在其上方，预览区不再叠放快门。未上传 GitHub，待确认。

- **1.0.1（versionCode 2，2026-12-19）**：修复真机摄像头预览向右转 90 度。
  根因：`CameraController.applyTransform()` 竖屏时额外 `postRotate(90)`，
  而 Camera2/TextureView 预览缓冲已按传感器方向呈现，等于多转一次；
  模拟器虚拟相机方向与真机不同，未暴露。修复为 Android 官方
  Camera2Basic `configureTransform` 标准实现：按 display rotation 修正
  （90/270 交换宽高 + `postRotate(90*(rotation-2))`，180 转 180，
  0/180 仅缩放裁切），并始终挂 SurfaceTexture 监听以便旋转时重算。
  `captureFrame()` 的 `getBitmap()` 含预览变换，取图方向与预览一致，
  OCR 框与叠加层坐标无需额外旋转。真机复测已确认方向正确。
  同版 UI 改版：输入防抖自动翻译；主屏只留输入/译文/语言条/中间
  大圆相机按钮（去除左右入口）；相机页改智能镜头版式（顶部返回+
  「智能镜头」、预览内白圆快门「译」、左侧圆形相册钮、底部白色
  语言条，暂停/叠加切换为顶部小图标）。
- 1.0.0（versionCode 1）：首版。
  同版换应用图标：深蓝圆角方块白 E + 浅蓝方块蓝「文」错位叠放
  （PIL 重绘 `tools/make_icon.py`，mipmap 五密度 + adaptive icon）。
