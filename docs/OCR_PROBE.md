# OCR 方案探针：ML Kit bundled 中文（A）vs PP-OCRv4 ONNX（B）

日期：2026-12-19。**推荐 B**。下载物全部在 `downloads/`，未用 /tmp。

## 1. 方案 A：ML Kit text-recognition-chinese 16.0.1（bundled）

来源：`https://maven.google.com/com/google/mlkit/text-recognition-chinese/`
（maven-metadata 最新版 16.0.1，2024-08-07 后无新版）。

- AAR 本体 2,036,186 B，sha256 `cb81f8036a6410e036cff88350ee8548e5258ff6f9e2ffbc7455defa7f672dbe`。
  内含：assets 模型约 2.49 MB（`assets/mlkit-google-ocr-models/`，Hani/Latn CTC + taser 检测器 tflite 等 24 文件）、
  classes.jar 仅 1,192 B、无 res、无 jni。manifest minSdk 21。
- **classes.jar 里只有一个类**：
  `com/google/android/gms/dynamite/descriptors/com/google/mlkit/dynamite/text/chinese/ModuleDescriptor.class`
  ——即 bundled AAR 本质是 **Dynamite 模块描述符 + 模型 assets**，运行时由 play-services 侧代码按
  module id `com.google.mlkit.dynamite.text.chinese` / `com.google.android.gms.mlkit_ocr_chinese` 加载。
- 传递依赖（POM 递归实拉，脚本 `probe/resolve_mlkit.py`，清单 `probe/mlkit-deps.txt`，构件在 `downloads/mlkit-deps/`）：
  直接依赖 6 个：`play-services-base 18.5.0`、`play-services-basement 18.4.0`、
  `play-services-mlkit-text-recognition-chinese 16.0.1`、`play-services-mlkit-text-recognition-common 19.1.0`、
  `com.google.mlkit:common 18.11.0`、`text-recognition-bundled-common 17.0.0`（17,960,748 B）。
  递归共 **66 个构件**（65 个成功下载，`appcompat-resources:[1.6.1]` 版本区间需 Gradle 式解析），
  含 appcompat 1.6.1（545 个 res 文件）、androidx.core（217 res）、play-services-base（124 res）、
  firebase-components、datatransport（transport-runtime manifest 带 ACCESS_NETWORK_STATE + JobScheduler service，
  即遥测上报链）、kotlin-stdlib、coroutines 等。
- native 在 `text-recognition-bundled-common`：`libmlkit_google_ocr_pipeline.so`
  arm64-v8a 11,064,544 B / armeabi-v7a 6,781,940 B / x86 11,561,048 B / x86_64 11,626,128 B。
- 多个构件 classes 含 `com/google/android/gms/dynamite`、`GoogleApiAvailability` 字符串；
  manifest 需合并 MlKitInitProvider、MlKitComponentDiscoveryService（多 registrar meta-data）、
  GoogleApiActivity、`@integer/google_play_services_version` 等。
- 许可证：POM 标注 **ML Kit Terms of Service**（https://developers.google.com/ml-kit/terms，非开源许可证）；
  play-services 为 Android SDK License。
- 是否依赖 GMS 动态下载：模型与 native 确在 APK 内（bundled 名副其实），**不需联网下载模型**；
  但加载路径是 play-services Dynamite 模块机制，且依赖链含 play-services 动态模块与遥测链。
  按任务裁决规则（A 含 play-services 动态模块则选 B），且手动构建要合并 66 构件的 dex/res/manifest/R.txt
  （appcompat 等 res 合并 + R.java 生成在无 Gradle 下成本极高、版本冲突需自研解析），**A 不适合本项目手动构建路线**。
  另：x28 AVD 为 default 镜像无 GMS，A 在其上的行为未验证（也无需再验）。

## 2. 方案 B：PP-OCRv4 ONNX（RapidOCR 模型）+ ONNX Runtime —— 选定

来源：PyPI `rapidocr-onnxruntime 1.4.4` wheel（14,915,192 B，
sha256 `971d7d5f223a7a808662229df1ef69893809d8457d834e6373d3854bc1782cbf`，METADATA 标注 **Apache-2.0**，
主页 github.com/RapidAI/RapidOCR）。模型已提取到 `downloads/rapidocr-models/`：

| 文件 | 字节 | sha256 |
|---|---|---|
| ch_PP-OCRv4_det_infer.onnx | 4,745,517 | d2a7720d45a54257208b1e13e36a8479894cb74155a5efe29462512d42f49da9 |
| ch_PP-OCRv4_rec_infer.onnx | 10,857,958 | 48fc40f24f6d2a207a2b1091d3437eb3cc3eb6b676dc3ef9c37384005483683b |
| ch_ppocr_mobile_v2.0_cls_infer.onnx（方向分类，可选） | 585,532 | e47acedf663230f8863ff1ab0e64dd2d82b838fceb5957146dab185a89d6215c |
| config.yaml（RapidOCR 默认参数） | 1,221 | bf94a1da4cba828e67b1d61e27cee14d9e7da27c9f272e04048a17e41ae97332 |
| ppocr_keys_v4.txt（本探针从 rec 模型 metadata 导出的字典） | 26,250 | a1c84d9bdb9ab29043c58896224d32941783eb821629618416dcb08f12886492 |

- det：输入 `x` [N,3,H,W] 动态，输出 sigmoid 概率图 [N,1,H,W]（DBNet）。
- rec：输入 `x` [N,3,48,W]，输出 [N,T,6625]；**字典内嵌在模型 custom metadata `character`**
  （6,623 字，6625 = blank + 6623 + 空格），无需另找字典文件；已导出 ppocr_keys_v4.txt 供 Android assets 直接用。
- cls：输入 [N,3,48,192]，输出 [N,2]（0/180 度），屏幕截图场景可先不带，拍照场景再加（仅 0.59 MB）。
- det+rec 合计 15,603,475 B；与翻译共用 ORT .so，OCR 边际成本即模型体积。

### Python 实测（云端 CPU，证据）

脚本 `probe/ocr_probe.py`（自研 DB 后处理 + CTC 解码，**未用 pyclipper/shapely**，
unclip 用矩形扩张近似，逻辑可直接移植 Java；OpenCV 仅用于 findContours/minAreaRect/warpPerspective，
Android 侧需自研等价实现或引入 OpenCV AAR——见风险）。
测试图 `probe/test_ocr.png`（1280×760，PIL + Noto Sans CJK SC，6 行中英混排）。
环境：muse-video-factory venv，onnxruntime 1.32.0 CPU EP，4 核共享、内存紧张下：

| run | det 输入 | det ms | rec 合计 ms（6 行逐行） | 总 ms | 检出框 |
|---|---|---|---|---|---|
| 0 | 1280×768 | 514.9 | 724.6 | 1497.4 | 6 |
| 1 | 1280×768 | 868.9 | 821.3 | 1803.5 | 6 |
| 2 | 1280×768 | 665.6 | 703.6 | 1484.4 | 6 |

识别结果（run2，`probe/ocr_result.json`），6/6 行基本全对（仅空格/全角斜杠差异）：

```
本地离线翻译测试            det 0.891 rec 0.997
Hello LocalLens 2026        det 0.873 rec 0.994
请勿打扰NoSmoking           det 0.778 rec 0.999   （原文含双空格）
地铁站入口 Metro Entrance   det 0.756 rec 0.969
价格128.50元／千克          det 0.848 rec 0.985
Opening hours: 09:30 - 21:00 det 0.776 rec 0.994
```

注：det 输入未降采样（min 边 760 > limit 736）；Android 侧建议长边上限 960–1280 降采样，
det 延迟可望显著低于此。云端数字只作量级参考，真机/模拟器须复测。

## 3. ONNX Runtime Android AAR（翻译与 OCR 共用，已下载核实）

来源：`https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.32.0/`
（maven-metadata 最新 1.32.0，与 Python onnxruntime 1.32.0 对齐）。

- AAR 59,335,382 B，sha256 `8e8dbb412ed4939675a157702f0c1e3621b436a645af7f7244536ac20bfad628`；
  POM 无任何传递依赖，许可证 **MIT**。
- 内容：classes.jar 149,401 B（90 个 class，ai.onnxruntime.*）、R.txt 空、无 res、无 assets、headers/（C API 头文件，Java 路线可丢弃）。
- jni 四 ABI（libonnxruntime.so / libonnxruntime4j_jni.so）：
  arm64-v8a 36,307,784 / 122,192；armeabi-v7a 25,791,836 / 89,588；
  x86 43,328,156 / 102,684；x86_64 44,970,184 / 109,432。未压缩总计 152,115,038 B，必须按 ABI 分包。
- manifest：minSdk 24，**带 INTERNET + ACCESS_NETWORK_STATE 权限与 TelemetryInitializer provider**
  （initOrder 100）。手动构建不合并此 manifest 即可剥离，探针 APK 已如此做，待模拟器验证初始化无碍。
- 手动集成已实测：classes.jar 参与 javac+d8 成功，单 ABI .so 以 Stored 入包、zipalign -p、签名 verify 通过
  （见 ENVIRONMENT_AUDIT.md §3）。资源合并问题：无。

## 4. 推荐与理由

**选 B**：① A 依赖链含 play-services Dynamite 动态模块（任务裁决规则直接触发）；
② 手动构建可行性：B = 1 个 classes.jar + 1 组 .so + assets 模型，零 res 合并，已实测出 APK；
A = 66 构件 dex/res/manifest/R 合并 + 版本冲突解析，无 Gradle 下不可维护；
③ ORT 本就是翻译刚需，B 边际成本仅 15.6 MB 模型，A 边际 native+模型约 13.5 MB 但另付整条 GMS 链；
④ 许可证：B 为 Apache-2.0 + MIT，A 为 ML Kit ToS（非开源，商用/分发受条款约束）；
⑤ B 已在云端用与 Android 相同的 ORT 1.32 + 同一模型文件跑通 6/6 行，证据闭环；
A 云端无法运行，只能靠模拟器验证且 x28 无 GMS。

## 5. 风险 / 下一步

1. **Android 侧图像后处理自研**：DB 概率图 → 轮廓 → minAreaRect → unclip → 透视裁剪，
   Python 探针用了 OpenCV；Java 侧需自研（连通域+凸包+旋转矩形+透视变换，屏幕文字多为水平，
   可先做轴对齐框简化版）或引入 OpenCV Android AAR（体积/许可证另行核查，默认不引入）。
2. **模拟器未跑**：探针 APK 未在 x28 安装运行（内存 + 范围）；下一步验证 ORT session 创建、
   遥测剥离、det 单帧延迟（x86_64 .so 45 MB，AVD RAM 1.5 GB）。
3. **真机性能未知**：arm64 CPU EP 下 det（736–1280 输入）+ rec 逐行延迟须真机复测；
   可评估 XNNPACK/NNAPI EP（ORT Android 默认含 NNAPI provider 类，启用与否待测）。
4. **模型版本**：PP-OCRv4 mobile 为 2023 年模型；RapidOCR 新版（PP-OCRv5）可能更好，
   本探针未下载验证，升级时重走下载/SHA256/Python 复测流程。
5. **复杂场景**：竖排、弯曲、强透视、低对比文字未测；cls 模型未测（拍照旋转场景需要时再验）。
6. RapidOCR wheel 内模型与 PaddleOCR 官方权重的一致性未做上游溯源，仅核了 wheel METADATA 许可证与模型可运行性。
