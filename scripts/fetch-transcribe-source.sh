#!/usr/bin/env bash
# Download the pinned transcribe.cpp source (MIT, with ggml) and unpack it into .tools/transcribe/source, where the
# Gradle externalNativeBuild compiles libzirmeto_transcribe.so for both ABIs: the runtime of the bundled Cohere
# Transcribe 2 Nano model (D-1341).
# scripts/transcribe-nano-only.patch keeps the separate model runtimes out of this library.
# scripts/transcribe-mixed-script.patch is applied to the unpacked source (D-1483): automatic-language runs time Han and
# kana pieces one by one instead of as one space-delimited word. The shared CPU patches add compute and cancellation.
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/native-common.sh
url=$(pin transcribe.cpp url)
sha=$(pin transcribe.cpp sha256)
patches=(
    scripts/transcribe-mixed-script.patch
    scripts/transcribe-nano-only.patch
    third_party/zirmeto-inference/patches/{transcribe-cpu-pool,cpu-encoder-cancel,cpu,arm64,ctc}.patch
)
stamp_value=$sha
for patch_file in "${patches[@]}"; do
    stamp_value+=" $(sha256_of "$patch_file")"
done
work=.tools/transcribe
archive=$work/source.tar.gz
mkdir -p "$work"
if ! printf '%s  %s\n' "$sha" "$archive" | sha256sum --check --status >/dev/null 2>&1; then
    curl --fail --location --retry 3 --silent --show-error "$url" -o "$archive.part"
    printf '%s  %s\n' "$sha" "$archive.part" | sha256sum --check --quiet
    mv "$archive.part" "$archive"
fi
# Unpacked and patched beside its final place and renamed, so an existing source directory is complete; the stamp
# records the archive and patches, so a changed pin or patch unpacks the source again.
stamp=$work/source/.archive-sha256
if [ ! -f "$work/source/include/transcribe.h" ] || [ "$(cat "$stamp" 2>/dev/null)" != "$stamp_value" ]; then
    rm -rf "$work/source" "$work/source.partial"
    mkdir -p "$work/source.partial"
    tar xzf "$archive" -C "$work/source.partial" --strip-components=1
    for patch_file in "${patches[@]}"; do
        patch -p1 --forward --batch --fuzz=0 --silent -d "$work/source.partial" -i "$PWD/$patch_file"
    done
    printf '%s\n' "$stamp_value" > "$work/source.partial/.archive-sha256"
    mv "$work/source.partial" "$work/source"
fi
printf 'transcribe.cpp source ready in %s\n' "$work/source"
