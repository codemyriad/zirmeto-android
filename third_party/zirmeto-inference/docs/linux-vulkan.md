# Reproduce the Linux Vulkan comparison

Use the Vulkan build in the [README](../README.md#experimental-linux-gpu-backends) and the pinned source's public JFK clip.
The [Nano Q4_K_M weights](https://huggingface.co/handy-computer/cohere-transcribe-2.0-nano-gguf/resolve/main/cohere-transcribe-2.0-nano-Q4_K_M.gguf)
used here have SHA-256 `96685bb54510d43e6cd7c729d02931a232466721cc4de3cec5d5d4f3438bcf81`.

```sh
set -e
ffmpeg -i build/src/samples/jfk.wav -f f32le build/jfk
head -c 192000 build/jfk >build/short
cat build/jfk build/jfk >build/long
for backend in vulkan cpu; do
  for clip in short long; do
    for style in clean verbatim; do
      ZI_BENCH_BACKEND=$backend build/vk/zi-benchmark 4 10 "$style" build/model "build/$clip" \
        >"build/$backend-$clip-$style.jsonl"
    done
  done
done
for clip in short jfk long; do
  build/vk/zi-parity build/model "build/$clip" vulkan 4
done
```
