# 测试报告

日期：2026-12-19。构建：`./build.sh` 一键产出双 ABI APK（见 `PERFORMANCE.md`
体积与 SHA256），`apksigner verify` v2/v3 通过。

## 环境与重要前提

- 模拟器 AVD x28：API 28、x86_64、default 镜像（无 GMS）、960×540、RAM 1536 MB。
- **本机无 KVM 硬件加速**（无 `/dev/kvm`、CPU 无 vmx/svm），模拟器以
  `ANDROID_I_WANT_MY_TCG=yes -accel off` 纯软件模拟（TCG）运行，
  宿主内存紧张。所有耗时慢约两个数量级，只作功能证据，不作性能结论。
- 断网条件：`svc wifi disable` + `svc data disable` 后
  `dumpsys connectivity` 显示 `Active default network: none`；
  全部测试在此状态完成。飞行模式广播被 shell 权限拒绝，以此为等价条件。
- 权限：`aapt2 dump permissions` 两包均只有 `android.permission.CAMERA`，
  无 INTERNET（见 `OFFLINE_VERIFICATION.md`）。
- 测试触发：应用内置测试钩子（intent extras，代码注释标明），
  结果以 `LOCALLENS_TEST` 前缀打 logcat；截图在 `docs/screenshots/`。

## 结果总览

| # | 用例 | 结果 |
|---|---|---|
| 1 | x86_64 APK 安装并启动首页 | PASS（`01-home.png`） |
| 2 | 文字翻译 en→zh 整句 | PASS（`02-translate-en-zh.png`） |
| 3 | 文字翻译 zh→en 整句 | PASS（`03-translate-zh-en.png`） |
| 4 | OCR 测试图识别 + 逐行翻译 | PASS 6/6（640×380 缩放图，`04-ocr-result.png`） |
| 5 | OCR 原尺寸 1280×760 图 | TCG 下 13 分钟未完成，中止（非功能失败，见下） |
| 6 | 镜头页实时预览（虚拟场景相机） | PASS 预览与控件（`05-lens-realtime.png`） |
| 7 | 权限清单无 INTERNET | PASS |
| 8 | 断网状态全流程 | PASS |
| 9 | Tokenizer 主机回归 vs 探针官方编码 | PASS 5/5（`tools/tokenizer-host-test/run.sh`） |
| 10 | arm64 APK 运行 | 未测（无 arm 设备/加速环境） |
| 11 | 真机相机/性能/实时叠加文字 | 未测 |

## 明细

### 文字翻译

```
test_text="Hello world. This is an offline translation test." dir=en-zh
→ 你好,这是一次离线翻译测试        (234901 ms，含冷启动加载，TCG)
test_text="机器学习正在改变我们的工作方式。" dir=zh-en
→ Machine learning is changing our way of working.   (286300 ms，含复制+加载，TCG)
test_text="Hello," dir=en-zh → 哈啰   (63468 ms，含首次复制+加载，TCG)
```

zh→en 输出与云端探针逐字一致；en→zh 因分段（"Hello world." 独立成段）
少了「世界」，其余与探针一致。模型首次复制大小校验通过
（encoder 52,899,742 B / decoder 59,842,102 B），ORT 版本日志 1.32.0，
遥测关闭且无网络权限下初始化正常——探针遗留的「剥离 ORT manifest
后初始化」待验项至此闭环。

### OCR + 翻译

原图 `probe/test_ocr.png`（1280×760）推入应用外部目录经测试钩子触发，
TCG 下 det+rec 运行 13 分钟未完成而中止；改推同内容 640×380 缩放图，
结果 6/6 行全对（det 框数 6，轴对齐简化后处理）：

| 识别文本 | det | rec | 译文（zh→en 自动判语） |
|---|---:|---:|---|
| 本地离线翻译测试 | 0.907 | 0.999 | Local Offline Translation Test |
| Hello LocalLens 2026 | 0.901 | 0.996 | Hello, LocalLens 2026 |
| 请勿打扰 No Smoking | 0.902 | 0.997 | No Smoking |
| 地铁站入口Metro Entrance | 0.896 | 0.990 | Metro Equality, subway entrance |
| 价格128.50元/千克 | 0.894 | 0.969 | Prices RMB 128.50/kg |
| Opening hours: 09:30 - 21:00 | 0.897 | 0.997 | Coming hours: 09:30 - 21:00 |

耗时（TCG）：det 153,904 ms，rec 576,804 ms，OCR+6 行翻译总 1,848,052 ms。
结果页原图+覆盖框+列表+复制全部入口正常（`04-ocr-result.png`）；
密集行距下译文标签互相重叠，是已知 UI 瑕疵（标签置于框上方），未修。

### 镜头页

虚拟场景后置相机打开成功（id=0，预览 1280×720），实时/拍照模式切换、
语言条、相册、快门、暂停、仅译文/原文+译文控件齐全（`05-lens-realtime.png`）。
虚拟场景无文字且 TCG 单帧分析极慢，实时叠加译文未做端到端验证。

### 主机侧回归

`tools/tokenizer-host-test/run.sh`：桌面 JVM 用桩 Context 跑应用
`Tokenizer.java`，5 句编码模型 id 与探针官方 SentencePiece 路径逐一一致。

## 测试中发现并已修复的问题

1. 空 `View` 间隔件在 AT_MOST 测量下撑满父容器，首页只剩标题——
   间隔件改明确 1px 高度，三屏改 MATCH_PARENT，输入/译文卡改权重自适应。
2. `.onnx` 资产被 aapt2 默认 deflate 压缩（与 Stored 规格不符）——
   `aapt2 link -0 onnx` 强制 Stored（体积代价见 `PERFORMANCE.md`）。
3. Manifest 缺 versionCode/versionName——已补 1 / 1.0.0。

## 未测与风险

- 真机（arm64）相机对焦/方向、推理延迟、发热、2 GB 低内存机型：未测。
- 实时叠加在真实文字场景的帧率与框稳定性：未测（仅预览+控件验证）。
- 相册选择器 UI 流程、粘贴/复制/暂停等点击交互：代码已实现，
  本轮未逐项点测（结果页数据流已由测试钩子覆盖）。
- OCR 轴对齐框对倾斜/透视/竖排文字的退化：未测，预期弱于探针旋转框。
- OPUS-MT 译文质量缺陷（否定、标点等）见 `MODEL_GUIDE.md`。
- APK 266.6 MiB（arm64）体积大；debug 签名，正式发布须换签名并做
  CC-BY-4.0 署名随包（`model-assets/LICENSES.md`）与 en→zh 许可口径确认。

## 1.0.1 摄像头方向修复（2026-12-19）

- 问题：用户真机反馈预览向右转 90 度。根因 `applyTransform()` 竖屏
  额外 `postRotate(90)` 多转一次（缓冲已按传感器方向呈现）。
- 修复：官方 Camera2Basic 标准变换（display rotation 驱动），
  versionCode 2 / versionName 1.0.1，双 ABI 重建，权限仍仅 CAMERA。
- 模拟器验证：x86_64 包安装成功（versionCode 2 / 1.0.1），镜头页
  打开相机 id=0 预览 1280x720、sensor=90，logcat
  `applyTransform view=888x504 rotation=0 sensor=90`（不再多转 90），
  进程存活未崩；截图 `06-lens-1.0.1.png`（含 SystemUI ANR 弹窗，
  TCG 过载所致，预览在弹窗后可见）。**模拟器虚拟相机方向与真机
  不同，不能证明真机方向已修复**，须真机复测。
- 同版 UI 改版（自动翻译/主屏相机圆钮/智能镜头版式）模拟器截图：
  `07-home-1.0.1.png`、`08-lens-1.0.1.png`。
- 图标：应用列表截图 `09-launcher-1.0.1.png` 显示新 E/文图标；
  主屏 `07-home-1.0.1.png`、智能镜头 `08-lens-1.0.1.png` 版式正常，
  预览画面正向未横转。自动翻译为 TextWatcher 600ms 防抖（代码核对，
  TCG 下未做输入端到端计时验证）。

## 1.0.2 镜头页底部按钮（2026-12-19）

- 变更：智能镜头页快门圆钮与相册按钮从预览区内叠放移到镜头页
  最底部一行（左侧相册圆钮、中间白圆快门「译」），底部白色面板
  内语言条在其上方，预览区不再叠放快门。versionCode 3 / 1.0.2。
- 构建：双 ABI 重建，权限仍仅 CAMERA。arm64 279,579,054 B
  SHA256 `111efa0dc3b8ff60674f71489cb7c5f7128c2172b2ed175bad4c26d9164394d2`；
  x86_64 288,229,800 B
  SHA256 `f9049bca8a2bacc4169677d897f1c486af1d7145afb9cf4681df2d7a9500ad5f`。
- 模拟器截图 `11-lens-1.0.2.png` 验证镜头页版式（见下，TCG 横屏，
  竖屏真机比例不同）。

## 1.0.3 相框底部按钮（2026-12-19）

- 变更：用户澄清快门和相册要移到相框（预览区）底部、不是页面
  最底部。智能镜头页改为纵向布局：预览区占上部（语言条以上全部
  空间），快门白圆「译」叠放在预览区底部中间、下缘距预览底边
  16dp，相册圆钮在预览区左下角同排（半透明深底），状态行在
  快门上方（底边距 108dp），底部白色面板仅含语言条
  （英语 ⇄ 中文（简体））。versionCode 4 / versionName 1.0.3。
- 构建：双 ABI 重建，签名 v2/v3 通过，权限仍仅 CAMERA、无
  INTERNET。arm64 279,579,054 B
  SHA256 `7357904d47532a8050ece883913bbbc10208aca726a854e4e729adcd3b47768c`；
  x86_64 288,229,800 B
  SHA256 `259abe4c78bc9b54ddc260cb3801da70987e554a8d82cf227c135c1cb8fd364e`。
- 模拟器验证：AVD x28（API 28，960×540，TCG）安装 Success，
  versionCode 4 / 1.0.3，进智能镜头页未崩、实时分析状态正常；
  截图 `12-lens-1.0.3.png` 显示快门在预览底部中间、相册左下、
  状态行在快门上方、语言条在预览下方。TCG 横屏比例与竖屏真机
  不同，真机版式待用户复测。未上传 GitHub，待确认。
