#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
tools=${1:?path to pixel-tpu tools/tensor}
sdk=${2:?extracted LiteRT 2.5.0 directory}
out=$PWD/.tools/pixel
jni=$out/jni/arm64-v8a
mkdir -p "$jni" "$out/assets" "$out/include/litert/build_common"
h=litert/build_common/build_config.h
sed -E 's/#cmakedefine01 (.*)/#define \1 0/' "$sdk/litert_cc_sdk/$h.in" >"$out/include/$h"
cp "$sdk"/android_arm64/{libLiteRt.so,libLiteRtDispatch_GoogleTensor.so} "$jni/"
(cd "$jni"; sha256sum -c <<'HASH'
70e19e7f70e9ae0b5ebb51f4510806ea9ee17dac418478fe24c8602fbf767e1b  libLiteRt.so
59afa96cb81ed68bc116dec958421b1d6f51cd8811e4054edd93ac26a6e4948b  libLiteRtDispatch_GoogleTensor.so
HASH
)
"$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android35-clang++" \
    -std=c++17 -O3 -shared -fPIC -static-libstdc++ -Wl,-z,max-page-size=16384 -I"$out/include" -I"$sdk/litert_cc_sdk" \
    "$tools/android_probe.cpp" -L"$jni" -lLiteRt -o "$jni/libzi_probe.so"
cp "$tools/fixtures/g5-manifest.json" "$out/assets/"
zstd -qdc "$tools/fixtures/pixel-mel.f32.zst" >"$out/assets/mel.bin"
python3 - "$tools/fixtures/pixel-stages.f32.zst" "$out/assets/projection.bin" <<'PY'
import pathlib, subprocess, sys
data = subprocess.check_output(["zstd", "-qdc", sys.argv[1]])
stride = (25 * 768 + 1024) * 64 * 4
assert len(data) == 9 * stride
pathlib.Path(sys.argv[2]).write_bytes(b"".join(data[i-64*1024*4:i] for i in range(stride, len(data)+1, stride)))
PY
