#!/usr/bin/env bash
# Build the isolated worker's library on Linux. Package the worker alone, without the driver.
set -euo pipefail
# Use the NDK's release flags regardless of host compiler customizations.
unset CFLAGS CXXFLAGS CPPFLAGS LDFLAGS

if [[ $# -eq 1 && $1 == --xclipse ]]; then
    worker=zirmeto_xclipse
    driver=libvulkan.so
    other=libOpenCL.so
    prefix=$(realpath "${ZI_VULKAN_PREFIX:-/usr}")
    compiler=$(command -v glslc) || { echo 'Install glslc for the build host.' >&2; exit 1; }
    sdk=(
        -DZI_VULKAN_ENCODER=ON -DVulkan_GLSLC_EXECUTABLE="$compiler"
        -DSPIRV-Headers_DIR="$prefix/share/cmake/SPIRV-Headers"
    )
    folder=xclipse-app
elif [[ $# -eq 2 && $1 != --xclipse ]]; then
    worker=zirmeto_opencl
    driver=libOpenCL.so
    other=libvulkan.so
    headers=$(realpath "$1")
    loader=$(realpath "$2")
    folder=galaxy-app
else
    echo 'Usage: prepare-app.sh --xclipse | OPENCL_HEADERS_ARCHIVE OPENCL_LOADER_ARCHIVE' >&2
    exit 1
fi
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

out=$PWD/.tools/$folder
mkdir -p "$out"
stage=$(mktemp -d "$out/build.XXXXXXXX")
trap 'rm -rf -- "$stage"' EXIT
if [[ $worker == zirmeto_opencl ]]; then
    bash "$tools/sdk.sh" "$headers" "$loader" "$stage/sdk"
    if [[ ${ZI_TEST_OPENCL_DRIVER:-} == 1 ]]; then
        c++ -std=c++17 -Wall -Wextra -Werror -I"$stage/sdk/include" tools/galaxy/test-driver.cpp -o "$stage/test-driver"
        "$stage/test-driver"
    fi
    sdk=(-DZI_OPENCL_ENCODER=ON -DOpenCL_INCLUDE_DIR="$stage/sdk/include" -DOpenCL_LIBRARY="$stage/sdk/icd/libOpenCL.so")
else
    # Keep host C and C++ headers off the Android include path.
    mkdir "$stage/include"
    ln -s "$prefix"/include/{spirv,vulkan,vk_video} "$stage/include/"
    sdk+=(-DVulkan_INCLUDE_DIR="$stage/include" -DGGML_VULKAN_SPIRV_INCLUDE_DIR="$stage/include")
fi

# The GPU patch changes the session layout. Keep the ordinary engine and its
# build cache independent, including when both are being built at once.
mkdir "$stage/src"
tar xf "$archive" --strip-components=1 -C "$stage/src"
for change in scripts/transcribe-mixed-script.patch scripts/transcribe-nano-only.patch \
        "$root"/patches/{transcribe-cpu-pool,cpu-encoder-cancel,cpu,arm64,ctc,android-encoder}.patch; do
    patch --batch --forward --fuzz=0 -p1 -d "$stage/src" <"$change"
done
if [[ $worker == zirmeto_opencl ]]; then
    python3 -I "$tools/defer.py" "$stage/src"
fi
# ggml asks Git for its build revision. The archived source has no .git,
# so stop discovery before it can record the enclosing app checkout.
export GIT_CEILING_DIRECTORIES="$stage"
cmake -S tools/galaxy -B "$stage/build" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release -DBUILD_TESTING=OFF \
    -DZI_TRANSCRIBE_SOURCE="$stage/src" "${sdk[@]}"
cmake --build "$stage/build" --target "$worker" --parallel 1

bin=$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
lib=lib$worker.so
"$bin/llvm-strip" "$stage/build/$lib" -o "$stage/$lib"
"$bin/llvm-readelf" --dynamic "$stage/$lib" >"$stage/needed"
grep -Fq "Shared library: [$driver]" "$stage/needed"
if grep -Fq "Shared library: [$other]" "$stage/needed"; then
    echo "Unexpected dependency on $other" >&2
    exit 1
fi
"$bin/llvm-nm" --defined-only --dynamic "$stage/$lib" >"$stage/exports"
grep -q 'Java_io_codemyriad_zirmeto_galaxy_GalaxyNative_nativeRun$' "$stage/exports"
if grep -q 'TranscribeNative_' "$stage/exports"; then
    echo 'Unexpected ordinary engine symbols in the worker' >&2
    exit 1
fi
mkdir -p "$out/jni/arm64-v8a"
mv "$stage/$lib" "$out/jni/arm64-v8a/$lib"
sha256sum "$out/jni/arm64-v8a/$lib"
