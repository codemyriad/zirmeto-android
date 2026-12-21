#!/usr/bin/env bash
# Stage public fixtures and verified models only in an installed debug build.
set -euo pipefail
serial=${1:?ADB serial}
model=${2:?Cohere Nano Q4_K_M}
vad=${3:?Silero v6.3}
speakers=${4:?Nemotron 3 diarization INT8}
ami=${5:?AMI directory with EN2001a/audio.wav and ES2002a/audio.wav}
phone() { adb -s "$serial" "$@"; }
app=io.codemyriad.zirmeto.debug
base=cache/speech-bench
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
phone shell run-as "$app" mkdir -p "$base"
stage() {
    local file=$1 name=$2 digest=$3
    echo "$digest  $file" | sha256sum --check --quiet
    phone shell -T "run-as $app sh -c 'cat > $base/$name'" <"$file"
    phone shell "run-as $app sh -c 'echo \"$digest  $base/$name\" | sha256sum -c -'"
}
weight() {
    local path=models/$1/$2
    phone shell run-as "$app" mkdir -p "$base/$path"
    stage "$3" "$path/$4" "$2"
    phone shell "run-as $app sh -c 'printf %s $2 > $base/$path/verified'"
}
weight cohere-transcribe-2-nano-q4km-v1 96685bb54510d43e6cd7c729d02931a232466721cc4de3cec5d5d4f3438bcf81 "$model" cohere-transcribe-2.0-nano-Q4_K_M.gguf
weight silero-vad-6.3 f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31 "$vad" silero_vad.onnx
stage "$speakers" model.int8.onnx 47c221ea9b4d4e7f6c108bd098e769bc706cdc986c29f6133c93cae335fe6779
for id in EN2001a ES2002a; do
    ffmpeg -v error -ss 180 -i "$ami/$id/audio.wav" -t 300 -ar 16000 -ac 1 -f s16le "$tmp/$id.pcm"
    if [[ $id == EN2001a ]]; then
        digest=0d4e358f5d25d0017536f4ac82c8b6764da238240f85bc4c5489f8942b858e8c
    else
        digest=821952692ed472def6bab067f40700cb922d4439fe3484f9816ac0a9e02dd5fe
    fi
    stage "$tmp/$id.pcm" "$id.pcm" "$digest"
done
phone shell am instrument -w -r -e class io.codemyriad.zirmeto.MeetingInferenceDeviceTest#meetings \
    "$app.test/io.codemyriad.zirmeto.ZirmetoTestRunner" | tee "$tmp/results"
grep -q 'OK (1 test)' "$tmp/results"
