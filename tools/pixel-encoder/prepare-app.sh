#!/usr/bin/env bash
# Build the app plugin separately from the fixed-shape instrumentation probe.
set -euo pipefail
cd "$(dirname "$0")/../.."
sdk=${1:?extracted LiteRT 2.5.0 directory}
tools="$PWD/third_party/zirmeto-inference/tools/tensor"
out=$PWD/.tools/pixel-app
jni=$out/jni/arm64-v8a
scripts/fetch-transcribe-source.sh
mkdir -p "$jni" "$out/include/litert/build_common"
h=litert/build_common/build_config.h
sed -E 's/#cmakedefine01 (.*)/#define \1 0/' "$sdk/litert_cc_sdk/$h.in" >"$out/include/$h"
cp "$sdk"/android_arm64/{libLiteRt.so,libLiteRtDispatch_GoogleTensor.so} "$jni/"
(cd "$jni"; sha256sum -c <<'HASH'
70e19e7f70e9ae0b5ebb51f4510806ea9ee17dac418478fe24c8602fbf767e1b  libLiteRt.so
59afa96cb81ed68bc116dec958421b1d6f51cd8811e4054edd93ac26a6e4948b  libLiteRtDispatch_GoogleTensor.so
HASH
)
"$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android35-clang++" \
    -DZI_PIXEL_APP -std=c++17 -O3 -shared -fPIC -static-libstdc++ -Wl,-z,max-page-size=16384 \
    -I"$out/include" -I"$sdk/litert_cc_sdk" "$tools/pixel_encoder.cpp" tools/pixel-encoder/app-status.cpp -L"$jni" -lLiteRt -llog \
    -o "$jni/libzirmeto_pixel.so"
# Never modify the source used by normal, release or reference builds.
rm -rf "$out/source.partial"
cp -R .tools/transcribe/source "$out/source.partial"
patch --batch --forward --fuzz=0 -p1 -d "$out/source.partial" < "$tools/pixel.patch"
sha256sum "$tools/pixel.patch" "$tools/pixel_encoder.cpp" | cut -d' ' -f1 > "$out/source.partial/.pixel-pin"
rm -rf "$out/source"
mv "$out/source.partial" "$out/source"
