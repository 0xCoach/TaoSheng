#!/bin/sh
set -eu
cd "$(dirname "$0")"
ndk="${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME}"
headers="${ORT_HEADERS:?Set ORT_HEADERS to the ONNX Runtime 1.28 headers}"
case "$(uname -s)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) echo 'Use macOS or Linux' >&2; exit 1 ;;
esac
bin="$ndk/toolchains/llvm/prebuilt/$host/bin"
dest=../../app/src/main/jniLibs/arm64-v8a
test -f "$dest/libresound_asr_ort.so"
tmp=$(mktemp -d .build.XXXXXXXX)
trap 'rm -rf "$tmp"' EXIT
"${PYTHON:-python3}" src/weights.py "$tmp/parameters.hpp"
"$bin/aarch64-linux-android28-clang++" -std=c++17 -O3 -fPIC -ffp-contract=fast -fno-math-errno \
    -Wall -Wextra -Werror -fvisibility=hidden -fvisibility-inlines-hidden \
    -I"$tmp" -isystem "$headers" src/library.cpp src/tiny_jni.cpp -shared -static-libstdc++ \
    -L"$dest" -lresound_asr_ort -Wl,--exclude-libs,ALL -Wl,--no-undefined \
    -Wl,-z,max-page-size=16384 -Wl,-soname,libtaosheng_tiny.so -Wl,--version-script=src/android.map \
    -o "$tmp/libtaosheng_tiny.so"
"$bin/llvm-strip" --strip-unneeded "$tmp/libtaosheng_tiny.so"
"$bin/llvm-readelf" -d "$tmp/libtaosheng_tiny.so" | grep 'Shared library: \[libresound_asr_ort.so\]'
"$bin/llvm-readelf" -l "$tmp/libtaosheng_tiny.so" | grep LOAD
"$bin/llvm-nm" -D --defined-only "$tmp/libtaosheng_tiny.so" | grep 'Java_app_resound_envsound_TinyEngine_'
mv "$tmp/libtaosheng_tiny.so" "$dest/"
