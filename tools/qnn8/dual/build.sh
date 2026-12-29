#!/usr/bin/env bash
set -eu
# Usage: bash build.sh <external dependency directory> <QAIRT include/QNN> <output> [env-htp.zip]
src=$(cd "$(dirname "$0")" && pwd)
deps=$1
qnn=$2
out=$3
ndk="$ANDROID_HOME/ndk/28.2.13676358/toolchains/llvm/prebuilt/darwin-x86_64/bin"
knf="$deps/kaldi-native-fbank-1.22.4"
fft="$deps/kissfft-febd4caeed32e33ad8b2e0bb5ea77542c40f18ec"
mkdir -p "$out"/{jni/arm64-v8a,assets}
if [[ -n "${4:-}" ]]; then
  python3 "$src/../../env-sound/htp/stage.py" "$4" "$out/assets"
elif [[ -e "$out/assets/env-htp" ]]; then
  echo "已有环境音资源，请明确指定第 4 个参数或改用空目录" >&2
  exit 1
fi
cd "$out"
cc="$ndk/aarch64-linux-android29-clang"
flags=(-O3 -fPIC -ffunction-sections -fdata-sections -fvisibility=hidden -I"$fft" -I"$knf")
"$cc" "${flags[@]}" -c "$fft"/{kiss_fft,kiss_fftr}.c
"$cc++" "${flags[@]}" -std=c++17 -shared -static-libstdc++ -Wl,--no-undefined,--gc-sections,-z,max-page-size=16384 -s \
 -I"$qnn" -I"$qnn/System" "$src/dual.cc" "$knf"/kaldi-native-fbank/csrc/{feature-*,online-feature,kaldi-math,log,mel-computations,rfft,whisper-feature}.cc \
 kiss_fft.o kiss_fftr.o -ldl -llog -o jni/arm64-v8a/libtaosheng_dual.so
cat "$knf/LICENSE" "$fft/COPYING" "$fft/LICENSES/BSD-3-Clause" > assets/dual-notices.txt
