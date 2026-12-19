# 性能与体积

## APK 体积（1.0.0，debug 签名）

| 包 | 字节 | MiB | SHA256 |
|---|---:|---:|---|
| arm64-v8a（真机） | 279,516,664 | 266.6 | `17ffdbbb6d294e37c8e527b7cdfa711ba614686c07ef0e2fcb1ee222d5fda2c5` |
| x86_64（模拟器） | 288,167,410 | 274.8 | `ef5b4f3708d6ecc5ae9b7761813d07abf26b6af35aeccd7d55cbfb8a2b94d44c` |

构成（单 ABI）：翻译模型双向 225.5 MB（每方向 encoder 52.9 + decoder 59.8 MB，
pieces TSV 压缩后约 0.9 MB/方向）+ OCR 模型 15.6 MB + ORT .so
（arm64 36.4 MB / x86_64 45.1 MB）+ dex/清单约 0.1 MB。
`.onnx` 与 `.so` 以 ZIP Stored 入包（规格要求，便于页对齐与直接映射）。

**体积优化选项（未采用，代价/收益已实测）**：去掉 `aapt2 link -0 onnx`
让翻译模型 deflate 压缩，APK 可降到约 214 MB（arm64）/ 222 MB（x86_64），
省约 66 MB；运行时复制模型时透明解压，功能不变。进一步瘦身需单方向分包、
按需下载（与离线定位冲突）或更小模型，均未做。

安装后占用：APK 本体 + 首次使用时复制到 filesDir 的模型
（单方向翻译 112.7 MB、双向 225.5 MB、OCR 15.6 MB，按需复制）+
ORT .so 解压（extractNativeLibs=true，36–45 MB）。

## 延迟

### 云端主机探针（量级参考，4 核共享 VM，ORT 1.32 CPU）

- 翻译单句贪心：中位数 507–1122 ms（4 线程，5+5 句，见 `MODEL_EVALUATION.md`）。
- OCR（1280×768 输入）：det 515–869 ms，rec 6 行合计 704–821 ms，
  总 1.48–1.80 s（见 `OCR_PROBE.md`）。Android 侧 det 长边上限 960，
  输入更小，真机延迟预期低于此量级，但**未在真机验证**。

### 模拟器实测（TCG 软件模拟，数字不可外推）

本机无 KVM（`/dev/kvm` 不存在，CPU 无 vmx/svm），x28 模拟器以
`ANDROID_I_WANT_MY_TCG=yes` + `-accel off` 纯软件模拟运行，
宿主可用内存一度 <100 MB。以下数字只证明功能跑通，
**不代表真机/硬件加速模拟器性能**（慢约两个数量级）：

| 操作 | TCG 耗时 |
|---|---:|
| APK 安装（288 MB） | 2 分 11 秒 – 3 分 8 秒 |
| 模型复制 en-zh encoder/decoder | 5.3 s / 5.0 s |
| 模型复制 zh-en encoder/decoder | 9.7 s / 6.5 s |
| 翻译 session 加载（含复制，en-zh / zh-en） | 22.2 s / 26.8 s |
| OCR session 加载（含复制） | 12.8 s |
| 文字翻译 "Hello,"（含首次加载） | 63.5 s |
| 文字翻译 en→zh 整句（冷启动） | 234.9 s |
| 文字翻译 zh→en 整句（冷启动） | 286.3 s |
| OCR 640×380 图 det / rec 6 行 | 153.9 s / 576.8 s |
| OCR + 6 行逐行翻译总计 | 1848.1 s |

原尺寸 1280×760 测试图 OCR 在 TCG 下运行 13 分钟未完成而中止，
改用同内容 640×380 缩放图完成 6/6 识别（见 `TEST_REPORT.md`）。

## 内存

- 模拟器内应用 RSS：zh-en 翻译时约 561 MB，OCR 时约 285 MB
  （`top` 采样，含 ORT arena 与模型映射）。
- 设计控制：翻译只常驻单方向 session；推理单线程串行；
  实时帧缩放长边 960；译文缓存上限 256 条。
- `largeHeap=true` 已声明。低内存真机（2 GB）未测，存在被系统回收风险。

## 实时模式预算

分析间隔 500 ms（≤2 fps）+ 推理忙碌跳帧 + 文字签名去重 + 译文缓存。
真机单帧 OCR+逐行翻译若超过 500 ms，实际帧率由推理耗时决定（自动降频，
不堆积队列）。TCG 下单帧远超预算，实时叠加未做端到端文字验证。

## 后续优化候选（未做）

1. decoder merged/with_past 图 + KV cache：每步不再重算全序列，
   长输出延迟显著下降（体积相近）。
2. NNAPI / XNNPACK EP 真机评估（INT8 算子兼容性须实测）。
3. det 输入降到长边 736、rec 批量推理：OCR 延迟与召回权衡。
4. 模型 deflate 压缩入包（省约 66 MB，见上）。
5. 拍照改 ImageReader JPEG 高清通道（现为预览帧分辨率）。
