# 架构

## 总览

单 Activity 三屏（首页 / 镜头页 / 结果页）+ 后台单线程推理执行器。
纯 Java、程序化 UI，无 Compose、无 Gradle、无第三方 UI 库。
唯一第三方运行时是 ONNX Runtime Android 1.32.0（classes.jar + 单 ABI .so）。

```
MainActivity ── 三屏切换、语言条、实时循环、相册、测试钩子
   ├─ TranslateEngine ─ OPUS-MT encoder/decoder session（单方向常驻）
   │     └─ Tokenizer ─ 纯 Java unigram Viterbi（pieces TSV）
   ├─ OcrEngine ─ PP-OCRv4 det（DB 连通域轴对齐框）+ rec（CTC 贪心）
   ├─ CameraController ─ Camera2 后置预览（TextureView）
   ├─ OverlayView ─ 识别框 + 译文标签叠加（FIT/FILL 映射）
   ├─ ModelStore ─ assets 模型首次复制到 filesDir 并校验大小
   └─ Ui ─ 程序化 UI 工具（配色/圆角/控件工厂）
```

源码：`app/src/com/locallens/translate/`，中文注释。清单：`app/AndroidManifest.xml`
（minSdk 26 / targetSdk 33，只声明 CAMERA）。

## 数据流

- **文字翻译**：输入 → 自动判语（含汉字→zh-en，否则 en-zh）或手动方向 →
  长文本分段（句末标点切句、单段 ≤180 字符）→ 逐段 Tokenizer 编码 →
  encoder 前向 → decoder 贪心解码（≤96 token）→ 拼接显示 + 耗时。
- **实时翻译**：TextureView 预览帧（500 ms 限频、推理忙碌时跳帧）→
  缩放到长边 960 → OCR → 与上一帧文字签名比对去重 → 逐行翻译
  （LRU 缓存 256 条，方向+原文为键）→ OverlayView 叠加（FILL 映射）。
- **拍照/相册**：预览帧位图或 `ACTION_OPEN_DOCUMENT` 选图（采样到长边 ≤2048）→
  结果页原图 + OCR + 逐行翻译 → 覆盖框（FIT 映射）+ 列表，点选复制单条。

## 线程与资源

- 推理全部在单线程 `ExecutorService` 上串行执行，避免 ORT session 并发与内存峰值叠加；
  UI 更新经主线程 Handler。ORT session 内 intra-op 线程数 = min(4, 核数)，inter-op = 1。
- 翻译引擎同一时刻只常驻一个方向（encoder+decoder 约 113 MB 权重），
  切换方向先释放旧 session；OCR det+rec 约 15.6 MB 常驻（首次用后）。
- 模型按需复制：只复制当前功能/方向需要的模型到 `filesDir/models/...`，
  已存在且字节数与期望一致则跳过（期望值硬编码于 `ModelStore`，
  与 `model-assets/manifest.json` 一致）。
- 离开镜头页 / onPause 释放相机；onDestroy 关闭全部 session 与执行器。

## 相机

Camera2 后置相机，预览尺寸取不超过 1280×720 的最大者，连续自动对焦。
实时分析帧与拍照均取 TextureView 当前画面位图（所见即所得，方向由预览变换处理），
代价是拍照分辨率等于预览分辨率；真机高清拍照需另接 ImageReader JPEG 通道（未做）。

## 构建链（build.sh）

手动构建，原因是环境无 Gradle/Kotlin（见 `ENVIRONMENT_AUDIT.md`）：

1. 解包 ORT AAR，只取 `classes.jar` + `jni/<abi>/*.so`；
   **不合并其 AndroidManifest**（含 INTERNET + 遥测 provider，离线定位必须剥离）。
2. 暂存 assets：翻译双向 encoder/decoder + source/target pieces TSV、
   OCR det/rec + 字典（硬链接优先）。
3. `javac -parameters -source 8 -target 8 -bootclasspath android.jar(33)`；
   `-parameters` 必加，否则 bt34 d8 对匿名内部类抛 NPE（探针实测）。
4. `d8 --min-api 26` 合并应用 classes + ORT classes.jar。
5. `aapt2 link -0 onnx` 打包 manifest + assets（.onnx 以 Stored 入包；
   TSV/字典正常压缩）。
6. Python zip 追加 `classes.dex`（deflate）与 `lib/<abi>/*.so`（Stored）。
7. `zipalign -p 4` 页对齐 → `apksigner` 签名（默认 debug keystore）→ verify。
8. 输出 arm64-v8a 与 x86_64 两包 + `SHA256SUMS` + 权限清单打印。

按 ABI 分包是必须项：ORT 四 ABI .so 未压缩合计约 152 MB。

## 测试钩子

`MainActivity` 内置自动化实测钩子（代码注释标明，正式使用不触发）：
`--es test_text/--es test_dir` 触发文字翻译、`--ez test_image true`
读取应用外部目录 `test_ocr.png` 走结果页 OCR+翻译、`--es test_screen lens`
直达镜头页。结果以 `LOCALLENS_TEST` 前缀打 logcat。
