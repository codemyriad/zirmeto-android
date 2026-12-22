# Pixel 10 series word timing

The standalone CLI and opt-in Android development builds can use Tensor G5
with Nano Q4_K_M. Normal builds use the CPU. The model pack is separate
from both the GGUF and the application.

| Mode | Encoder | Word boundary | CTC projection |
|---|---|---|---|
| CPU | CPU | CPU | All 14,965 classes |
| Dense | TPU | CPU | All 14,965 classes |
| Compact | TPU | TPU | CPU, transcript labels and blank |
| Prime | TPU | TPU | Same compact alignment on the prime core |

The compact timing graph consumes the original mel buffer and block 18
directly on the TPU. Scaling before variance reduction limits half-precision
overflow. The 64, 192 and 384-frame graphs return 4, 12 and 24 KiB of boundary
scores respectively. Block 8 supplies 192, 576 and 1,152 KiB of states
for CTC. Selecting rows after decoding works
because every admissible alignment visits every frame once. The softmax
normalization changes by the same amount for every path. The path can
still differ at floating-point ties, and compact scores cannot be used as
full-vocabulary confidence estimates.

The encoder uses valid-frame masks at each convolution stride, attention
and depthwise convolution. The selected graphs accept up to 512, 1,536 or 3,072
mel frames. Longer inputs, internal long-form mode and tensor dumps use CPU. Do not concatenate independent windows to
simulate full-context inference. The test requires full TPU delegation.
A failed compilation or nonfinite output fails the run.

### Meeting windows

Android hands the recognizer up to 15.008 seconds of speech at a time.
A 192-frame encoder covers this with 1,536 mel frames. It halves the padded
sequence length relative to the 30-second benchmark, keeping the complete
speech window and its timing context. The boundary graph fits in one piece.
Both meeting encoders fuse the decoder projection into the last block.

For continuous 30-second excerpts, use the 384-frame graph.
Every attention layer sees the whole input. Its boundary graph splits
the temporal axis into two equal parts to keep intermediate tensors small.
It computes a shared mean and variance across both halves, masks padding
and adds two dilation lengths of context at each convolution seam.
The final scores are concatenated in time order. The NumPy test uses
an unsplit, unpadded reference.

## Reproduce

Use a disposable Linux x86-64 directory, Python 3.11, CMake, Ninja, ffmpeg,
adb and NDK 28.2.13676358. Set TOOLS to this directory, GGUF to the pinned
model, SERIAL to the Pixel and TC to a fresh transcribe.cpp checkout at
fcdf11ce393741db1bf7a84c9d3b6d74c6684866 with ggml 1.1.0.
Extract android_arm64 and litert_cc_sdk from the [LiteRT 2.5.0 archive](https://storage.googleapis.com/litert/binaries/2.5.0/litert_prebuilts.zip)
into the working directory. Keep graphs, weights and logs outside the repo.
Logs contain transcripts. The script removes its temporary device directory.

```bash
python -m pip install ai-edge-litert==2.5.0 gguf==0.19.0 numpy==2.4.6 flatbuffers==26.12.11
patch --fuzz=0 -p1 -d "$TC" < "$TOOLS/pixel.patch"
python "$TOOLS/test_masks.py" "$GGUF"
python "$TOOLS/test_boundary.py" "$GGUF"
bash "$TOOLS/benchmark.sh" "$SERIAL" "$TC" "$GGUF"
```

The default run tests eight variable-length FLEURS inputs after warming up
on JFK. For the meeting comparison, set MEETINGS to a directory with
EN2001a.f32 and ES2002a.f32 (20 seconds each from 03:00 of AMI,
16 kHz mono float32 little-endian). Each yields four independent 5-second
clips. This mode also runs eight 5.11-second FLEURS cuts. Indonesian and
Russian test unsupported languages. The CLI uses automatic language
selection and verbatim style. The prime mode uses one thread on CPU 7.
All other modes use four threads on cores 2–5. These masks are specific
to the Pixel 10 Pro. CPU-only runs on the prime core took 1.23 s per
clip, so the single-thread setting is confined to the TPU test. The script reverses
mode order for the second pass. Timings sum mel, encode and decode
(including alignment) after one warm-up per mode. Initial graph compilation
can take tens of seconds. The performance figures exclude diarization.

Set `MEETING_WINDOWS` to a directory containing `EN2001a.pcm` and `ES2002a.pcm`
for the 192-frame test. Each file should start at minute 3 of the AMI meeting
and contain at least one minute of 16 kHz mono signed little-endian PCM16.
This mode takes four 15-second clips per meeting in Clean style. To test
two 30-second clips per meeting instead, set `LONG_MEETINGS` to the same
directory and leave `MEETING_WINDOWS` unset. Both take precedence over
`MEETINGS`. Use a separate working directory for each graph size.

## Startup and compiled graphs

Set `REPLAY=1` to test direct loading on the same Pixel. After measuring
the normal modes, the script collects only the compiled stages from this
run, then starts two new CLI processes with just the dispatch directory
configured. The replay check requires full TPU delegation and identical
transcripts and timed words, including the first clip. It removes the
temporary copies with the rest of the benchmark. This is a local test
of LiteRT 2.5.0 cache files, with no cross-device compatibility guarantee.

| Tensor G5 graph set | Compiled graphs | First 5.11 s input | Warm meeting or short clips |
|---|---:|---:|---:|
| Short | 724 MiB | 850–866 ms | 287–294 ms |
| Meeting | 762 MiB | 908–940 ms | 802–806 ms |

Both first inputs used JFK. The meeting test then ran four 30-second
excerpts and the short test ran sixteen clips around five seconds each.
These are new-process timings on a warm filesystem. They include TPU
initialization in the encoder time and exclude GGUF loading. Graph
compilation is separate and took about a minute for the meeting graphs
on this phone. The original GGUF is still needed for CPU decoding.

Each intermediate activation goes directly into the next stage's input
buffer. Checking its shape without allocating a second output removes
24 redundant buffer requests (13.5 MiB at 192 frames, 27 MiB at 384). Actual resident memory depends on
the driver.

## Android application builds

Apply `pixel.patch` to a separate copy of the app's patched transcribe.cpp.
Build both transcribe.cpp and `pixel_encoder.cpp` with `ZI_PIXEL_APP` defined.
Link the latter with LiteRT and Android log as `libzirmeto_pixel.so`.
Set `ZIRMETO_PIXEL_DISPATCH` to the APK's extracted native library directory
and `ZIRMETO_PIXEL_ENCODER` to the private precompiled graph directory before
starting inference. Leave the encoder variable unset for CPU. The plugin
accepts only a 192-frame compact pack, with no runtime compilation. Build both
libraries together and use a separate graph directory for this shape. The
plugin checks the host's window and timing layout before writing results.
LiteRT tensor dimensions and sizes are checked when the pack loads.

The normal C session and JNI entry points are unchanged. Windows of at
least three seconds that fit the graph use the TPU encoder and boundary graph. The decoder and compact word
alignment run on CPU. Other windows use the regular CPU encoder. If the
plugin cannot load or reports failure, the app discards its output and
uses the original mel features on CPU for this window and the remaining
process. A truncated compact transcript is decoded again on CPU before
publication. Cancellation is checked either side of TPU execution.
The CLI still fails on a requested TPU error so fallback cannot count as
a successful benchmark.

### Check host and plugin compatibility on Linux

In a scratch directory with the LiteRT SDK, its `linux_x86_64` libraries and
the generated headers from `benchmark.sh`, run the layout checks without a
phone. Each process loads the actual plugin and tries every incompatible
combination of window size and timing layout.

```sh
g++ -std=c++17 -O2 -shared -fPIC -Iheaders -Ilitert_cc_sdk \
    "$TOOLS/pixel_encoder.cpp" -Llinux_x86_64 -lLiteRt -o libpixel.so
LD_LIBRARY_PATH="$PWD/linux_x86_64" python3 "$TOOLS/test_layout.py" libpixel.so
```
