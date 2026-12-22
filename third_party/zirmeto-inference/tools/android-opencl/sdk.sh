#!/usr/bin/env bash
# Build an Android linker input. Never deploy this loader onto the phone.
set -euo pipefail
headers=${1:?OpenCL-Headers v2025.07.22 source archive}
loader=${2:?OpenCL-ICD-Loader v2025.07.22 source archive}
out=${3:?empty output path}
ndk=${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME}

verify() {
    local actual
    actual=$(sha256sum <"$1")
    [[ ${actual%% *} == "$2" ]] || { echo "Unexpected checksum for $1" >&2; exit 1; }
}
verify "$headers" 98f0a3ea26b4aec051e533cb1750db2998ab8e82eda97269ed6efe66ec94a240
verify "$loader" dff7a0b11ad5b63a669358e3476e3dc889a4a361674e5b69b267b944d0794142
mkdir "$out"
out=$(realpath "$out")
mkdir "$out"/{include,loader}
tar xf "$headers" -C "$out/include" --strip-components=1
tar xf "$loader" -C "$out/loader" --strip-components=1
cmake -S "$out/loader" -B "$out/icd" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release -DOPENCL_ICD_LOADER_HEADERS_DIR="$out/include" \
    -DOPENCL_ICD_LOADER_BUILD_TESTING=OFF
cmake --build "$out/icd" --target OpenCL --parallel 1
test -s "$out/icd/libOpenCL.so"
