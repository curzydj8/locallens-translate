# LocalLens Translate 环境审计（初版）

日期：2026-12-19。探针范围：Android 手动构建环境 + OCR 方案 A/B + ONNX Runtime Android。
结论先行：**OCR 选 B（PP-OCRv4 ONNX / RapidOCR 模型 + ONNX Runtime）**，理由与证据见 `docs/OCR_PROBE.md`。

## 1. 主机

| 项 | 实测 |
|---|---|
| OS / arch | Linux x86_64（kernel 7.0.0-58-generic） |
| CPU | 4 核（共享） |
| 内存 | 7.8 GiB 总量，探针期间 available 仅约 0.5–0.7 GiB，swap 1 GiB 已用约 0.4 GiB —— **内存是主要瓶颈**，模拟器（AVD x28 配 1536 MB）与大模型探针不要并行重载 |
| 磁盘 | /home 150 G，已用 48 G，可用 103 G（32%）。下载一律放项目 `downloads/`，不用 /tmp（512 M 易满，历史教训） |
| Python | 系统 3.12.3；项目 `.venv`（翻译探针建）含 onnxruntime 1.32.0 / numpy 1.26.4 / pillow 10.2.0 / sentencepiece 0.2.3，无 opencv；OCR 探针复用 `~/workspace/muse-video-factory/venv`（onnxruntime 1.32.0 + opencv 5.1 + pillow），未新装包 |

## 2. Android 工具链（全部为既有路径，未新装）

| 组件 | 路径 | 实测版本 |
|---|---|---|
| JDK | `~/workspace/muse-toolkit/tools/java` | Temurin OpenJDK 21.0.13.1+2 LTS，javac/jar/keytool 齐全 |
| Build-tools | `~/workspace/sdmg2-emu/bt34/android-14/` | 34.0.0；aapt2 2.19-10229193；含 d8、apksigner、zipalign、aidl、dexdump |
| android.jar | `~/workspace/sdmg2-android/sdk/platforms/android-33/android.jar` | API 33（Android 13，Pkg.Revision 3），26 MB |
| NDK | `~/workspace/sdmg2-emu/android-ndk-r26d` | r26d（26.3.11579264），llvm clang aarch64/armv7/x86_64 API21–34 齐全；本项目若纯 Java + 预编译 .so 可不用 NDK |
| Emulator | `~/workspace/android-emu/sdk/emulator` | 37.4.2（BuildId 16982698）；platform-tools adb 37.0.3 |
| AVD x28 | `~/.android/avd/x28.avd` | API 28 **default** x86_64 镜像（`tag.id=default`，`PlayStore.enabled=false`，**无 GMS**），960×540，RAM 1536 MB，2 核，swiftshader。另有 x30/arm/arm30/test AVD；system-images 有 android-28/30 default、android-33 google_apis（x86_64+arm64） |
| Debug keystore | `~/workspace/sdmg2-android/build/debug.keystore` | 可复用签名（探针已用，v2/v3 verify 通过） |
| 缺失 | 无 Gradle / Kotlin 编译器（PATH 无 gradle/kotlinc） | 构建路线定为**手动 aapt2 + javac + d8**，语言用 Java（或后续单独引入 kotlinc，未评估体积） |

## 3. 手动构建链实测（已跑通，探针 APK）

探针工程 `probe/manual-build/`：单 Activity，assets 内置 det 模型，运行时 `OrtEnvironment.createSession(模型字节)`。
产物 `probe/manual-build/probe.apk` 49,926,858 B（x86_64，含 45 MB 未压缩 libonnxruntime.so + det 模型），apksigner verify v2/v3 通过。**未在模拟器安装运行**（内存紧张 + 非本探针范围），下一步应在 x28 上验证 ORT session 创建与遥测剥离（见 §5）。

```bash
export JAVA_HOME=~/workspace/muse-toolkit/tools/java
export PATH=$JAVA_HOME/bin:$PATH
BT=~/workspace/sdmg2-emu/bt34/android-14
AJAR=~/workspace/sdmg2-android/sdk/platforms/android-33/android.jar

# 1) 编译（-parameters 必加，见风险 1）
javac -parameters -source 8 -target 8 -bootclasspath $AJAR \
  -cp <ort-classes.jar> -d classes src/**/*.java
jar cf app.jar -C classes .

# 2) dex（应用 classes + 依赖 classes.jar 一起）
$BT/d8 --lib $AJAR --min-api 24 --output dex app.jar <ort-classes.jar>

# 3) 资源/manifest/assets 打包（.onnx asset 被 aapt2 以 Stored 方式存入）
$BT/aapt2 link -o base.apk -I $AJAR --manifest AndroidManifest.xml \
  -A assets --min-sdk-version 24 --target-sdk-version 33

# 4) 塞入 dex + 单 ABI .so（.so 必须 ZIP_STORED 以便 zipalign -p 页对齐）
python3 - <<'PY'
import zipfile, shutil
shutil.copy("base.apk","unsigned.apk")
with zipfile.ZipFile("unsigned.apk","a") as z:
    z.write("dex/classes.dex","classes.dex",compress_type=zipfile.ZIP_DEFLATED)
    for so in ["libonnxruntime.so","libonnxruntime4j_jni.so"]:
        z.write(f"lib/x86_64/{so}",f"lib/x86_64/{so}",compress_type=zipfile.ZIP_STORED)
PY

# 5) 对齐 + 签名
$BT/zipalign -f -p 4 unsigned.apk aligned.apk
$BT/apksigner sign --ks ~/workspace/sdmg2-android/build/debug.keystore \
  --ks-pass pass:android --key-pass pass:android --out probe.apk aligned.apk
$BT/apksigner verify --verbose probe.apk
```

资源合并说明：本项目自有 res 若只用少量 values/layout，aapt2 compile+link 即可；
**不要引入带 res 的 AAR**（appcompat 等有数百 res 文件、R.txt 需逐包生成 R.java 并合并，
手动构建成本爆炸——这正是 ML Kit 方案 A 的问题，见 OCR_PROBE.md）。
ORT AAR 与 RapidOCR 模型均无 res（R.txt 为空），零资源合并。

## 4. 依赖体积速览（单 ABI，详见 OCR_PROBE.md）

| 件 | arm64-v8a | x86_64 | 备注 |
|---|---|---|---|
| libonnxruntime.so 1.32.0 | 36,307,784 B | 44,970,184 B | + libonnxruntime4j_jni.so 约 0.11 MB；classes.jar 149,401 B |
| PP-OCRv4 det+rec 模型 | 15,603,475 B | 同 | +cls 585,532 B（可选）；字典 26,250 B |
| ML Kit 中文 bundled 边际 | native 11,064,544 B + assets 模型约 2.49 MB + 65 个传递构件 dex/res | native 11,626,128 B | 但含 play-services/dynamite 链，见 OCR_PROBE |

APK 体积主项是 ORT .so（翻译与 OCR 共用，只付一次）；按 ABI 分包（arm64 真机包 / x86_64 模拟器包）是必须项，
全 ABI fat APK 光 ORT 就 152 MB（未压缩）。

## 5. 风险与待验

1. **javac 必须加 `-parameters`**：JDK21 javac 默认产出的匿名内部类 class 会让 bt34 d8 抛 NPE
   （`String.length() ... parameter1 is null`，origin 为 `MainActivity$1$1.class`）；
   加 `-parameters` 后 d8 成功。已实测三组对照（-g / -g:none 均失败，-parameters 成功）。
2. **ORT AAR manifest 带 INTERNET/ACCESS_NETWORK_STATE 权限 + TelemetryInitializer provider**。
   手动构建时不合并该 manifest（探针 APK 已如此：无 INTERNET 权限、无 provider）；
   需在 x28 模拟器验证剥离后 OrtEnvironment 正常初始化、且无遥测外联。离线定位下不得带 INTERNET 权限出货。
3. **内存**：主机 available <1 GiB 时跑模拟器（1.5 GiB）+ ORT session 易触发 swap/oom；
   构建与模拟器验证串行做，d8/ORT 探针不要与翻译大模型探针并行。
4. **minSdk**：ORT 1.32 AAR manifest minSdk 24；ML Kit 21。项目 minSdk 建议 24（覆盖面与 ORT 对齐），
   模拟器 x28（API28）可测；真机 arm64 需另验 NNAPI/XNNPACK EP 是否启用（默认 CPU EP 先行）。
5. **assets 模型 Stored 不压缩**：APK 体积即模型原体积；若要压缩需改名绕过 aapt2 的 no-compress 扩展名表
   或运行时解压，收益/复杂度待评估（ONNX 权重压缩率通常低）。
6. 无 Gradle 意味着依赖升级全手动：每个 AAR 更新都要重走下载/POM 核查/SHA256 记录流程（见 downloads/ 与 OCR_PROBE.md 清单）。
