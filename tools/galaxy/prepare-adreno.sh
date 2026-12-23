#!/usr/bin/env bash
# Build the Arm64 worker for the standard APK and bundle from the same
# pinned inputs as the local hardware test. Only copy the worker itself.
set -euo pipefail

cd "$(dirname "$0")/../.."
. scripts/native-common.sh

out=.tools/adreno/jni/arm64-v8a
worker=libzirmeto_opencl.so
mkdir -p "$out" .tools/native-sources
rm -f -- "$out/$worker"
# Unpacked corresponding sources are sufficient for an offline build.
if [[ -f sources/transcribe.cpp.tar.gz ]]; then
    mkdir -p .tools/transcribe
    for name in transcribe.cpp OpenCL-Headers OpenCL-ICD-Loader; do
        printf '%s  %s\n' "$(pin "$name" sha256)" "sources/$name.tar.gz" | sha256sum --check --quiet
    done
    cp sources/transcribe.cpp.tar.gz .tools/transcribe/source.tar.gz
    cp sources/{OpenCL-Headers,OpenCL-ICD-Loader}.tar.gz .tools/native-sources/
elif [[ ! -s .tools/transcribe/source.tar.gz ]]; then
    bash scripts/fetch-transcribe-source.sh
fi
archives=()
for name in OpenCL-Headers OpenCL-ICD-Loader; do
    path=".tools/native-sources/$name.tar.gz"
    sha=$(pin "$name" sha256)
    if [[ ! -s "$path" || "$(sha256_of "$path")" != "$sha" ]]; then
        curl --fail --silent --show-error --location --retry 3 "$(pin "$name" url)" -o "$path.part"
        printf '%s  %s\n' "$sha" "$path.part" | sha256sum --check --quiet
        mv "$path.part" "$path"
    fi
    archives+=("$path")
done
bash tools/galaxy/prepare-app.sh "${archives[@]}"
cp ".tools/galaxy-app/jni/arm64-v8a/$worker" "$out/$worker.part"
mv "$out/$worker.part" "$out/$worker"
