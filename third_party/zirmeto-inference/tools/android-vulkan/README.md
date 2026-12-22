# Android Vulkan acceleration

This standalone executable compares Vulkan and CPU on the same Android device.
It builds the shared C adapter with `ZI_VULKAN=ON` and patches a disposable
copy of ggml for Adreno. Stock Android builds keep CPU inference.

## Pixel 10 Pro · PowerVR DXT

Use the original Nano GGUF for both backends. The [device runner](run-vulkan.sh)
selects a conservative profile on Pixel 10 Pro. It serializes submissions,
disables asynchronous transfers, cooperative matrices, FP16 arithmetic and
fusion. Other devices keep their own defaults.

In the default configuration, intermediate encoder activations diverged and
became nonfinite. The decoder reached its 512-token limit. Serialization
alone produced the expected word count on three seconds but two words were
wrong. Always compare actual words and boundaries before qualifying a driver.

On four 30-second AMI excerpts the conservative profile matched 198 CPU words.
The maximum boundary difference was 10 ms. Four warm decodes took 42.42 s on
GPU and 7.94 s on CPU, with one warm-up per clip. Keep CPU as the default.
Expanding the decoder weights gave no material improvement on the two
30-second excerpts tested.

## iPlay 70 mini Ultra · Adreno 732

On the iPlay 70 mini Ultra (Android 14, Adreno 732, driver 0762.24), the driver
reported a shader link failure at compute pipeline creation. The captured
`matmul_q4_k_q8_1_1` module passed `spirv-val --target-env vulkan1.3`.
The driver also rejected `mul_mat_vec_q4_k_f32_f32`. The specific linker
limitation is unknown.

For Qualcomm's proprietary driver this probe converts quantized weights
separately and routes both operations through floating-point matrix multiply.
It disables fusion because that path cannot consume fused vector additions.
The decoder repeatedly uses the same matrices. Expanding just those weights
to FP16 once lets the decoder use Vulkan's floating-point vector kernels.
This costs 105.4 MiB of extra device weight storage (423.4 vs 318.0 MiB).
Expanding the entire model needs 897.1 MiB and offered little extra speed.

## Run on a connected device

Use a Linux x86-64 host with the Android NDK (tested with 28.2.13676358),
CMake, Ninja, glslc, SPIR-V headers and Vulkan development headers under
/usr/include. Supply the pinned transcribe.cpp archive, a Nano Q4_K_M model
and 16 kHz mono float32 little-endian audio. The builder checks the archive
digest and requires a new output directory.

```bash
set -eu
export ANDROID_SERIAL=your-device
tools/android-vulkan/build.sh "$ARCHIVE" /tmp/zi-vulkan
dir=$(adb shell mktemp -d /data/local/tmp/zirmeto.XXXXXX)
[[ $dir =~ ^/data/local/tmp/zirmeto\.[[:alnum:]]{6}$ ]]
trap 'adb shell rm -rf "$dir"' EXIT
# Python 3.11 with gguf==0.19.0 and numpy==2.4.6 in a scratch environment.
python tools/android-vulkan/expand_decoder.py nano.gguf /tmp/zi-vulkan/decoder.gguf
adb push tools/android-vulkan/run-vulkan.sh /tmp/zi-vulkan/zi-benchmark /tmp/zi-vulkan/decoder.gguf nano.gguf EN2001a.f32 ES2002a.f32 "$dir/"
clips='EN2001a.f32 ES2002a.f32'
adb shell "cd $dir && chmod +x zi-benchmark && ./zi-benchmark 4 2 clean nano.gguf $clips"
# Pixel and other GPUs use the original GGUF.
adb shell "cd $dir && sh run-vulkan.sh 4 2 clean nano.gguf $clips"
# Optional Adreno comparison with expanded decoder weights.
adb shell "cd $dir && sh run-vulkan.sh 4 2 clean decoder.gguf $clips"
```

Check every JSON row for the requested `backend`, zero `fallback` and nonempty words. Keep the expanded model
local. The original model remains the CPU control.

| Adreno AMI excerpt, 20 s each | CPU, four threads | Vulkan, FP16 decoder |
|---|---:|---:|
| EN2001a | 1.23–1.25 s | 4.94–4.95 s |
| ES2002a | 1.16 s | 4.50–4.53 s |

Ranges show two warm passes with word timestamps and no speaker labels.
The harness checks repeatability within each mode. A separate cross-backend
check on these excerpts matched all 68 words. Four words had a 10 ms
timestamp difference. Running the original quantized decoder on Vulkan took
13.40 s and 7.73 s respectively in a single warm pass.
