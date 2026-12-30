#!/usr/bin/env bash
# 3 项为普通验证，5 项为优化 CPU，6 项为 V75 验证。
set -euo pipefail
if [[ $# != 3 && $# != 5 && $# != 6 ]]; then
  echo '用法：build.sh SDK 模型目录 输出目录 [引擎源码根目录 MNN源码根目录 | 引擎源码根目录 QAIRT根目录 V75图]' >&2
  exit 2
fi
src=$(cd "$(dirname "$0")" && pwd)
sdk=$1
model=$2
out=$3
ndk="$ANDROID_HOME/ndk/28.2.13676358"
bin="$ndk/toolchains/llvm/prebuilt/$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64/bin"
jni="$out/jni/arm64-v8a"
dest="$out/assets/vox-asr"
mkdir -p "$jni" "$dest"
extra=(-DVOX_CPU)
if [[ $# == 5 ]]; then
  srcroot="$4/sherpa-mnn"
  mnn="$5"
  temp=$(mktemp -d)
  trap 'rm -f "$temp/model.cc"; rmdir "$temp"' EXIT
  python3 "$src/cpu/bind.py" "$srcroot/sherpa-mnn/csrc/online-zipformer2-transducer-model.cc" "$temp/model.cc"
  extra=(-DVOX_FAST -iquote "$src/cpu" -iquote "$srcroot" -iquote "$srcroot/sherpa-mnn/csrc"
    -I"$mnn/schema/current" -I"$mnn/3rd_party/flatbuffers/include"
    "$temp/model.cc" "$src/cpu/decoder.cc" "$src/cpu/weights.cc")
elif [[ $# == 6 ]]; then
  srcroot="$4/sherpa-mnn"
  qnn="$5/include/QNN"
  graph="$6"
  [[ $(shasum -a 256 "$graph" | cut -d' ' -f1) == f98210d44822a60c177c3b4fd96c2fba3a48221eb557606066c4530d496284fc ]] || {
    echo "V75 图与验证版不一致" >&2
    exit 3
  }
  temp=$(mktemp -d)
  trap 'rm -f "$temp/encoder.cc"; rmdir "$temp"' EXIT
  python3 "$src/htp/bind.py" "$srcroot/sherpa-mnn/csrc/online-zipformer2-transducer-model.cc" "$temp/encoder.cc"
  extra=(-DVOX_HTP -iquote "$src/htp" -iquote "$srcroot" -iquote "$srcroot/sherpa-mnn/csrc"
    -I"$qnn" -I"$qnn/System" "$temp/encoder.cc" "$src/htp/vx_htp.cc")
fi
"$bin/aarch64-linux-android29-clang++" -O3 -std=c++17 -shared -fPIC -fvisibility=hidden \
  -static-libstdc++ -ffunction-sections -fdata-sections -I"$sdk/include" "$src/vox_jni.cc" \
  "${extra[@]}" \
  -Wl,--start-group "$sdk"/lib/*.a -Wl,--end-group \
  -Wl,--exclude-libs,ALL,--no-undefined,--gc-sections,-z,max-page-size=16384 \
  -s -ldl -llog -landroid -lm -lz -o "$jni/libtaosheng_vox.so"
cp "$model"/{encoder.mnn,decoder.mnn,joiner.mnn,tokens.txt,LICENSE,NOTICE} "$dest/"
cp "$sdk/LICENSE" "$dest/SDK-LICENSE"
cp "$sdk/NOTICE" "$dest/SDK-NOTICE"
cp "$sdk/licenses/mnn-sherpa-third-party.txt" "$dest/"
if [[ $# == 6 ]]; then
  cp "$graph" "$dest/encoder-v75.bin"
else
  rm -f "$dest/encoder-v75.bin"
fi
if [[ $# == 5 ]]; then
  printf '\nTaoSheng modifies the sherpa-mnn decoder dispatch for Arm dot product.\n' >> "$dest/SDK-NOTICE"
  cp "$mnn/3rd_party/flatbuffers/LICENSE.txt" "$dest/FlatBuffers-LICENSE"
  echo 'cpu-dot-v1' > "$out/engine.txt"
else
  rm -f "$out/engine.txt"
fi
