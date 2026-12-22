#!/usr/bin/env bash
# Build the isolated arm64 checks or the reference library for a paired phone benchmark.
set -euo pipefail
# shellcheck source=scripts/heavy-lock.sh
. "$(dirname "$0")/heavy-lock.sh"
heavy_lock "$0" "$@"
cd "$(dirname "$0")/.."

portable=OFF
dotprod=OFF
case "${1:-test}" in
    test) targets=(check-cohere-api check-cohere-kernels check-nano-models); dir=.tools/cohere-kernels ;;
    benchmark|benchmark-sdot|comparable)
        targets=(zirmeto_transcribe)
        dir=.tools/cohere-reference
        if [[ $1 = benchmark-sdot ]]; then dotprod=ON; else portable=ON; fi
        ;;
    *) echo "Usage: $0 [test|benchmark|benchmark-sdot|comparable]" >&2; exit 2 ;;
esac
./scripts/fetch-transcribe-source.sh
ndk_version=$(sed -n 's/^ndk = "\(.*\)"/\1/p' gradle/libs.versions.toml)
cmake_version=$(sed -n 's/^cmake = "\(.*\)"/\1/p' gradle/libs.versions.toml)
ndk=${ANDROID_NDK:-"${ANDROID_HOME:?}/ndk/$ndk_version"}
bin="$ANDROID_HOME/cmake/$cmake_version/bin"
"$bin/cmake" -S engine/src/test/cpp/transcribe -B "$dir" -G Ninja \
    -DCMAKE_MAKE_PROGRAM="$bin/ninja" \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON -DCMAKE_BUILD_TYPE=Release \
    -DTRANSCRIBE_SOURCE="$PWD/.tools/transcribe/source" \
    -DZIRMETO_COHERE_REFERENCE="$portable" -DZI_DOTPROD_REFERENCE="$dotprod"
"$bin/cmake" --build "$dir" --target "${targets[@]}" --parallel "${CMAKE_BUILD_PARALLEL_LEVEL:-4}"

if [[ $portable = ON || $dotprod = ON ]]; then
    mkdir -p "$dir/assets/cohere-comparable"
    for clip in fleurs-en.wav jfk.wav; do
        cp -f ".tools/transcribe/source/samples/$clip" "$dir/assets/cohere-comparable/$clip"
    done
    ./gradlew --no-daemon -Pandroid.builder.sdkDownload=false -PcohereBenchmark :app:assembleDebug :app:assembleDebugAndroidTest
    # Independent libraries and comparable WAV fixtures must land in the right APKs for a meaningful run.
    python3 -I - <<'PY'
from pathlib import Path
from zipfile import ZipFile

root = Path("app/build/outputs/apk")
candidate = "lib/arm64-v8a/libzirmeto_transcribe.so"
reference = "lib/arm64-v8a/libzirmeto_transcribe_reference.so"
comparable_assets = (
    "assets/cohere-comparable/fleurs-en.wav",
    "assets/cohere-comparable/jfk.wav",
)
for apk, expected, excluded in (
    (root / "debug/app-arm64-v8a-debug.apk", (candidate,), (reference, *comparable_assets)),
    (root / "androidTest/debug/app-debug-androidTest.apk", (reference, *comparable_assets), (candidate,)),
):
    with ZipFile(apk) as archive:
        names = set(archive.namelist())
        missing = [item for item in expected if item not in names]
        unexpected = [item for item in excluded if item in names]
        if missing or unexpected:
            raise SystemExit(f"{apk} missing={missing} unexpected={unexpected}")
PY
else
    emulator=${QEMU_AARCH64:-qemu-aarch64}
    if [[ -z ${QEMU_AARCH64:-} ]] && ! command -v qemu-aarch64 >/dev/null; then
        emulator=qemu-aarch64-static
    fi
    check_cpu() {
        local cpu=$1 expected=$2 result
        "$emulator" -cpu "$cpu" "$dir/check-cohere-api"
        "$emulator" -cpu "$cpu" "$dir/check-nano-models"
        result=$("$emulator" -cpu "$cpu" "$dir/check-cohere-kernels")
        printf '%s: %s\n' "$cpu" "$result"
        # Assert which kernel actually ran, even if QEMU lacks an extension.
        if [[ $result != *"with $expected dispatch" ]]; then
            echo "Expected $expected dispatch on $cpu" >&2
            return 1
        fi
    }
    check_cpu cortex-a53 baseline
    check_cpu cortex-a76 ASIMDDP
    check_cpu max I8MM
fi
