#!/usr/bin/env bash
set -eu
src=$(cd "$(dirname "$0")" && pwd)
ddk=$1
headers=$2
out=$3
ndk="$ANDROID_HOME/ndk/28.2.13676358/toolchains/llvm/prebuilt/darwin-x86_64"
lib="$out/jni/arm64-v8a"
mkdir -p "$lib" "$out/assets"
(cd "$headers" && shasum -a 256 -c "$src/headers.sha256")
# 仅在 Android 构建的临时副本中接入旋转因子表。原前端及其摘要保持不变。
work=$(mktemp -d "$out/fft.XXXXXXXX")
trap 'rm -f "$work/android_frontend.h"; rmdir "$work"' EXIT
test "$(grep -Fc 'Fft512(fftIn, fftRe, fftIm);' "$headers/sv_frontend.h")" = 1
sed 's/Fft512(fftIn, fftRe, fftIm);/kirin::fft512(fftIn, fftRe, fftIm);/' "$headers/sv_frontend.h" > "$work/android_frontend.h"
"$ndk/bin/aarch64-linux-android29-clang++" -std=c++17 -shared -fPIC -O3 -fvisibility=hidden -Wl,-z,max-page-size=16384 -Wl,-z,defs -s \
 -I"$ddk/ddk/ai_ddk_lib/include" -I"$work" -I"$headers" "$src/engine.cc" -L"$ddk/ddk/ai_ddk_lib/lib64" -lhiai -llog -o "$lib/libtaosheng_kirin.so"
cp "$ddk"/ddk/ai_ddk_lib/lib64/lib{hiai,hiai_ir,hiai_ir_build,hiai_model_compatible,hiai_tensor_impl}.so "$lib"
"$ndk/bin/llvm-strip" --strip-unneeded "$ndk/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" -o "$lib/libc++_shared.so"
cp "$ddk/license/Third_Party_Open_Source_Software_Notice.doc" "$out/assets/HiAI-notices.doc"
