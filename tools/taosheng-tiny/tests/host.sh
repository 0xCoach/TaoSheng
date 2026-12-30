#!/bin/sh
# Desktop smoke test using the actual TinyEngine, a filesystem asset reader and a host ORT library.
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d "$PWD/.test.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
src=../../app/src/main/java/app/resound/envsound
test -f "$ORT_DYLIB"
ln -s "$ORT_DYLIB" "$tmp/libonnxruntime.1.dylib"
"${PYTHON:-python3}" src/weights.py "$tmp/parameters.hpp"
clang++ -std=c++17 -O3 -ffp-contract=fast -fno-math-errno -dynamiclib \
  -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/darwin" -I"$tmp" -isystem "$ORT_HEADERS" \
  src/library.cpp src/tiny_jni.cpp "$ORT_DYLIB" -Wl,-rpath,@loader_path -o "$tmp/libtaosheng_tiny.dylib"
cat > "$tmp/Context.kt" <<'KT'
package android.content
class Context(val open: (String) -> java.io.InputStream) { val assets get() = this }
KT
printf '%s\n' 'package androidx.annotation' 'annotation class Keep' >"$tmp/Keep.kt"
{ echo 'package app.resound.envsound';sed -n '/^internal interface TinySession /,/^}/p' "$src/EnvSoundModel.kt"; } > "$tmp/TinySession.kt"
"$JAVA_HOME/bin/java" -Xmx512m -XX:ActiveProcessorCount=2 -Djava.io.tmpdir="$tmp" -cp "$KOTLIN_CP" \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -cp "$KOTLIN_CP" -d "$tmp" \
  "$tmp"/*.kt "$src/TinyEngine.kt" tests/EngineCheck.kt
"$JAVA_HOME/bin/java" -Xcheck:jni -Djava.library.path="$tmp" -cp "$tmp:$KOTLIN_CP" app.resound.envsound.EngineCheckKt
