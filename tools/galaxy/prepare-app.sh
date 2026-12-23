#!/usr/bin/env bash
# Build the isolated worker's library on Linux. Only this library belongs in the debug APK.
set -euo pipefail

headers=$(realpath "${1:?OpenCL-Headers v2025.07.22 archive}")
loader=$(realpath "${2:?OpenCL-ICD-Loader v2025.07.22 archive}")
ndk=$(realpath "${ANDROID_NDK_HOME:?Android NDK root}")
cd "$(dirname "$0")/../.."
. scripts/native-common.sh

archive=.tools/transcribe/source.tar.gz
if [[ ! -s "$archive" || "$(sha256_of "$archive")" != "$(pin transcribe.cpp sha256)" ]]; then
    echo 'First run scripts/fetch-transcribe-source.sh to obtain the pinned archive.' >&2
    exit 1
fi
root=$PWD/third_party/zirmeto-inference
tools=$root/tools/android-opencl
(cd "$root" && sha256sum --check --strict --quiet sources.sha256)

out=$PWD/.tools/galaxy-app
mkdir -p "$out"
stage=$(mktemp -d "$out/build.XXXXXXXX")
trap 'rm -rf -- "$stage"' EXIT
bash "$tools/sdk.sh" "$headers" "$loader" "$stage/sdk"

# The GPU patch changes the session layout. Keep the ordinary engine and its
# build cache independent, including when both are being built at once.
mkdir "$stage/src"
tar xf "$archive" --strip-components=1 -C "$stage/src"
for change in scripts/transcribe-mixed-script.patch scripts/transcribe-nano-only.patch \
        "$root"/patches/{transcribe-cpu-pool,cpu-encoder-cancel,cpu,arm64,ctc}.patch \
        "$tools/encoder.patch"; do
    patch --batch --forward --fuzz=0 -p1 -d "$stage/src" <"$change"
done
python3 -I "$tools/defer.py" "$stage/src"
cmake -S tools/galaxy -B "$stage/build" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release -DBUILD_TESTING=OFF \
    -DZI_TRANSCRIBE_SOURCE="$stage/src" -DZI_OPENCL_ENCODER=ON \
    -DOpenCL_INCLUDE_DIR="$stage/sdk/include" -DOpenCL_LIBRARY="$stage/sdk/icd/libOpenCL.so"
cmake --build "$stage/build" --target zirmeto_opencl --parallel 1

bin=$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
lib=libzirmeto_opencl.so
"$bin/llvm-strip" "$stage/build/$lib" -o "$stage/$lib"
"$bin/llvm-readelf" --dynamic "$stage/$lib" >"$stage/needed"
grep -Fq 'Shared library: [libOpenCL.so]' "$stage/needed"
"$bin/llvm-nm" --defined-only --dynamic "$stage/$lib" >"$stage/exports"
grep -q 'Java_io_codemyriad_zirmeto_galaxy_GalaxyNative_nativeRun$' "$stage/exports"
if grep -q 'TranscribeNative_' "$stage/exports"; then
    echo 'Unexpected ordinary engine symbols in the worker' >&2
    exit 1
fi
mkdir -p "$out/jni/arm64-v8a"
mv "$stage/$lib" "$out/jni/arm64-v8a/$lib"
sha256sum "$out/jni/arm64-v8a/$lib"
