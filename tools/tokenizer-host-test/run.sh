#!/usr/bin/env bash
# 主机侧 Tokenizer 回归：用桩 Context/AssetManager 在桌面 JVM 跑 app 的 Tokenizer.java，
# 对照探针 docs/probe_results.json 中官方 SentencePiece 路径的模型 id 序列。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/muse-toolkit/tools/java}"
OUT="$ROOT/build/host-test/classes"
mkdir -p "$OUT"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -d "$OUT" \
  "$ROOT/tools/tokenizer-host-test/android/content/Context.java" \
  "$ROOT/tools/tokenizer-host-test/android/content/res/AssetManager.java" \
  "$ROOT/app/src/com/locallens/translate/Tokenizer.java" \
  "$ROOT/tools/tokenizer-host-test/test/TokenizerHostTest.java"
"$JAVA_HOME/bin/java" -Dlocallens.root="$ROOT" -cp "$OUT" test.TokenizerHostTest
