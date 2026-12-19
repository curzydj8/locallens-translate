#!/usr/bin/env bash
# LocalLens Translate 手动构建（无 Gradle）：aapt2 + javac + d8 + zipalign + apksigner。
# 产出 arm64-v8a（真机）与 x86_64（模拟器）两个 APK 到 release/，附 SHA256SUMS。
# 关键约束（探针实测）：
#   - javac 必须加 -parameters，否则 bt34 d8 对匿名内部类抛 NPE。
#   - ORT AAR 只取 classes.jar 与 jni/*.so，不合并其 manifest
#     （其 manifest 带 INTERNET 权限与遥测 provider，本应用离线定位绝不引入）。
#   - .so 与 .onnx 模型以 ZIP Stored 入包，zipalign -p 做页对齐。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/muse-toolkit/tools/java}"
export PATH="$JAVA_HOME/bin:$PATH"
BT="${BT:-$HOME/workspace/sdmg2-emu/bt34/android-14}"
AJAR="${AJAR:-$HOME/workspace/sdmg2-android/sdk/platforms/android-33/android.jar}"
KEYSTORE="${KEYSTORE:-$HOME/workspace/sdmg2-android/build/debug.keystore}"
KS_PASS="${KS_PASS:-android}"
ORT_AAR="$ROOT/downloads/onnxruntime-android-1.32.0.aar"
BUILD="$ROOT/build"
RELEASE="$ROOT/release"
VERSION="${VERSION:-1.0.3}"

mkdir -p "$BUILD" "$RELEASE"

echo "== 工具链 =="
javac -version
"$BT/aapt2" version || true
test -f "$AJAR" || { echo "缺 android.jar: $AJAR"; exit 1; }
test -f "$ORT_AAR" || { echo "缺 ORT AAR: $ORT_AAR"; exit 1; }
test -f "$KEYSTORE" || { echo "缺签名 keystore: $KEYSTORE"; exit 1; }

echo "== 解包 ORT AAR（只取 classes.jar + jni，不合并 manifest）=="
rm -rf "$BUILD/ort"
mkdir -p "$BUILD/ort"
(cd "$BUILD/ort" && unzip -o -q "$ORT_AAR" classes.jar 'jni/*')
ls -l "$BUILD/ort/classes.jar"

echo "== 暂存 assets 模型 =="
ASSETS="$BUILD/assets"
rm -rf "$ASSETS"
mkdir -p "$ASSETS/models/translation/zh-en" "$ASSETS/models/translation/en-zh" \
         "$ASSETS/models/ocr"
link_or_copy() { cp -al "$1" "$2" 2>/dev/null || cp "$1" "$2"; }
for dir in zh-en en-zh; do
  link_or_copy "$ROOT/model-assets/translation/$dir/onnx/encoder_model_quantized.onnx" \
               "$ASSETS/models/translation/$dir/encoder.onnx"
  link_or_copy "$ROOT/model-assets/translation/$dir/onnx/decoder_model_quantized.onnx" \
               "$ASSETS/models/translation/$dir/decoder.onnx"
  link_or_copy "$ROOT/model-assets/translation/$dir/source_pieces.tsv" \
               "$ASSETS/models/translation/$dir/source_pieces.tsv"
  link_or_copy "$ROOT/model-assets/translation/$dir/target_pieces.tsv" \
               "$ASSETS/models/translation/$dir/target_pieces.tsv"
done
link_or_copy "$ROOT/downloads/rapidocr-models/ch_PP-OCRv4_det_infer.onnx" \
             "$ASSETS/models/ocr/det.onnx"
link_or_copy "$ROOT/downloads/rapidocr-models/ch_PP-OCRv4_rec_infer.onnx" \
             "$ASSETS/models/ocr/rec.onnx"
link_or_copy "$ROOT/downloads/rapidocr-models/ppocr_keys_v4.txt" \
             "$ASSETS/models/ocr/ppocr_keys_v4.txt"
find "$ASSETS" -type f -printf '%s %p\n' | sort -k2

echo "== 编译 Java（-parameters 必加）=="
rm -rf "$BUILD/classes" "$BUILD/dex" "$BUILD/app.jar"
mkdir -p "$BUILD/classes" "$BUILD/dex"
find "$ROOT/app/src" -name '*.java' > "$BUILD/sources.txt"
cat "$BUILD/sources.txt"
javac -parameters -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$AJAR" -cp "$BUILD/ort/classes.jar" \
  -d "$BUILD/classes" @"$BUILD/sources.txt"
jar cf "$BUILD/app.jar" -C "$BUILD/classes" .

echo "== d8 dex =="
JAVA_TOOL_OPTIONS="-Xmx1024m" "$BT/d8" --lib "$AJAR" --min-api 26 \
  --output "$BUILD/dex" "$BUILD/app.jar" "$BUILD/ort/classes.jar"
ls -l "$BUILD/dex/classes.dex"

echo "== aapt2 compile res（图标）+ link（manifest + assets）=="
rm -rf "$BUILD/res-compiled" && mkdir -p "$BUILD/res-compiled"
"$BT/aapt2" compile --dir "$ROOT/app/res" -o "$BUILD/res-compiled/res.zip"
"$BT/aapt2" link -o "$BUILD/base.apk" -I "$AJAR" \
  --manifest "$ROOT/app/AndroidManifest.xml" \
  "$BUILD/res-compiled/res.zip" \
  -A "$ASSETS" -0 onnx --min-sdk-version 26 --target-sdk-version 33
ls -l "$BUILD/base.apk"

build_abi() {
  local abi="$1"
  local out="$RELEASE/locallens-translate-$VERSION-$abi.apk"
  echo "== 打包 $abi -> $out =="
  python3 - "$BUILD/base.apk" "$BUILD/unsigned-$abi.apk" \
            "$BUILD/dex/classes.dex" "$BUILD/ort/jni/$abi" "$abi" <<'PY'
import shutil, sys, zipfile, os
base, unsigned, dex, jni_dir, abi = sys.argv[1:6]
shutil.copy(base, unsigned)
with zipfile.ZipFile(unsigned, "a") as z:
    z.write(dex, "classes.dex", compress_type=zipfile.ZIP_DEFLATED)
    for so in sorted(os.listdir(jni_dir)):
        # .so 必须 Stored，配合 zipalign -p 页对齐
        z.write(os.path.join(jni_dir, so), f"lib/{abi}/{so}",
                compress_type=zipfile.ZIP_STORED)
PY
  "$BT/zipalign" -f -p 4 "$BUILD/unsigned-$abi.apk" "$BUILD/aligned-$abi.apk"
  "$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$KS_PASS" \
    --key-pass "pass:$KS_PASS" --out "$out" "$BUILD/aligned-$abi.apk"
  "$BT/apksigner" verify --verbose "$out" | head -5
  ls -l "$out"
}

build_abi arm64-v8a
build_abi x86_64

echo "== SHA256 =="
(cd "$RELEASE" && sha256sum locallens-translate-$VERSION-*.apk | tee SHA256SUMS)
echo "== 权限检查（应只有 CAMERA，无 INTERNET）=="
for apk in "$RELEASE"/locallens-translate-$VERSION-*.apk; do
  echo "-- $apk"
  "$BT/aapt2" dump permissions "$apk"
done
echo "构建完成。"
