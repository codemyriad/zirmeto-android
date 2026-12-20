# Measuring Cohere on Android

The CPU implementation lives in [Zirmeto Inference](../third_party/zirmeto-inference/README.md).
The APK still uses the sherpa-onnx AAR for Parakeet Ultra. Cohere uses a separate
session behind the existing `TranscribeNative` interface.

## Paired phone results

These are real AWS Device Farm runs with the same four-thread setting for both
sessions. The reference was the arm64 runtime from `6757ad4`. The candidate
used the shared CPU kernels from `8d1df36`. Both ran the same
Cohere Transcribe 2 Nano Q4_K_M weights, transcribe.cpp 0.6.0 and mixed-script
alignment policy. Each timed pair produced identical UTF-8 words and start
and end times in milliseconds. There were 54 timed pairs in total.

| Device | Android API | CPU path | Pairs per clip | Reference total | Candidate total | Elapsed time saved |
| --- | ---: | --- | ---: | ---: | ---: | ---: |
| Pixel 8 | 35 | ASIMDDP | 8 | 40.30 s | 18.45 s | 54.2% |
| Galaxy A15 5G (SM-A156U1) | 34 | ASIMDDP | 6 | 66.64 s | 29.16 s | 56.2% |
| Galaxy S9+ (SM-G965U) | 26 | Baseline NEON | 4 | 38.82 s | 35.64 s | 8.2% |

Totals sum every timed call on the handset. Compare the two columns within
each row. Rows contain different amounts of audio. The medians below are
milliseconds per clip, shown as reference → shared.

| Device | 2.50 s Clean | 5.64 s Verbatim | 15.84 s Clean |
| --- | ---: | ---: | ---: |
| Pixel 8 | 570 → 270 | 1,145 → 543 | 3,291 → 1,456 |
| Galaxy A15 5G | 1,182 → 528 | 2,558 → 1,135 | 7,350 → 3,188 |
| Galaxy S9+ | 1,001 → 932 | 2,270 → 2,094 | 6,438 → 5,883 |

The opt-in test uses the public Italian parity fixture, its first 40,000
samples and `fixtures/audio/fleurs-it-short.wav`. The three inputs produce
3, 9 and 27 words. Each clip has an untimed warm-up in each session. The
test alternates which session runs first to limit drift. The timer wraps
`run` and `words` and includes JNI copies. Download, integrity checks, model
loading, VAD, language labeling and the rest of the app are outside it.
The two newer devices reported thermal status 0 throughout. The older API
has no thermal status. These runs measure warm inference on three phones.
They do not measure battery use, word error rate or sustained thermal behavior.

## I8MM versus SDOT

At `d020960`, the app uses I8MM for eligible four-frame Q4_K and Q5_K
matrix tiles when the CPU supports both I8MM and dot products. The
reference retains SDOT on those tiles. Both paths use SDOT for single
rows. We tested the app at `d9ab3c26`. Both sessions used the same
JNI code, audio and four-thread setting. The app's native library was
byte-identical across the portable and SDOT benchmark builds.

After warming both paths on each clip, we alternated which path ran first
across 20 pairs per clip. Each 60-pair run covered 479.58 s of audio per
path. The percentages show the median of the time saved in each pair,
`100 × (SDOT − I8MM) / SDOT`. The later column uses the last ten pairs of
each input. Negative values mean I8MM took longer. Totals run from SDOT
to I8MM.

| Device | I8MM wins | Median saved | Later pairs | Total wall time | Process CPU time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Galaxy S24 Ultra (API 34) | 49/60 | 3.3% | 3.6% | 32.22 → 31.18 s | 124.52 → 120.40 s |
| Galaxy S25 Ultra (API 35) | 56/60 | 2.7% | 3.2% | 26.82 → 26.12 s | 105.14 → 102.33 s |
| Pixel 8 (API 35) | 31/60 | 1.0% | -0.4% | 55.08 → 55.22 s | 213.74 → 214.73 s |
| Pixel 8 repeat (API 35) | 44/60 | 2.0% | 1.7% | 47.60 → 46.02 s | 184.62 → 178.04 s |

The table below gives median wall time per input for SDOT → I8MM.

| Device | 2.50 s Clean | 5.64 s Verbatim | 15.84 s Clean |
| --- | ---: | ---: | ---: |
| Galaxy S24 Ultra | 179 → 169 ms | 366 → 358 ms | 1,000 → 974 ms |
| Galaxy S25 Ultra | 139 → 135 ms | 315 → 308 ms | 881 → 862 ms |
| Pixel 8 | 266 → 263 ms | 562 → 548 ms | 1,870 → 1,931 ms |
| Pixel 8 repeat | 268 → 265 ms | 566 → 551 ms | 1,511 → 1,477 ms |

The Galaxy S24 Ultra (SM-S928U1) and Galaxy S25 Ultra (SM-S938U1)
improved in both orders. Adding each pair to the next opposite-order
pair gives 30 blocks per phone. I8MM was faster in 26 blocks on the S24
and 29 on the S25. Total process CPU time fell by 3.3% and 2.7%
respectively.

The Pixel 8 varied more. Its first run was effectively tied. We repeated
the same test once with unchanged APKs. Across those 120 pairs I8MM was
faster 75 times. The paired median improved 1.9%. Total wall time fell
1.4% (102.68 → 101.24 s), as did total process CPU time. The two runs
used the same Device Farm phone profile. Individual handsets may differ.

All 240 timed pairs matched words and both timestamps. All thermal
readings were 0. Both cancellation requests per run returned native
status 13 with no stale words. Each run samples two cancellations,
so these checks establish behavior only. The process CPU totals include
all app threads. They cannot establish battery savings or performance
through an hour of continuous dictation.

Use the SDOT comparison command below with `coherePairs=20`,
`cohereThreads=4`, `cohereCancel=true` and `cohereMeasureChecks=false`
to repeat this protocol.

### Earlier Pixel 8 prototype

On a Pixel 8 running Android 15, I compared the shared engine at `7c5a8f5`
with a prototype that used Arm's I8MM instructions for the Q4_K and Q5_K
matrix tiles. The two builds used the same JNI wrapper, four threads and
the clips above. A probe outside the timer confirmed I8MM execution.
All 12 pairs returned the same words and timestamps. Thermal status was 0.

| Clip | Faster with I8MM | Median paired time reduction |
| --- | ---: | ---: |
| 2.50 s Clean | 3/4 | 4.0% |
| 5.64 s Verbatim | 3/4 | 5.1% |
| 15.84 s Clean | 4/4 | 1.9% |
| All | 10/12 | 3.0% |

I8MM won five of six pairs in each run order. Removing the first pair for
each clip gave a 2.6% median reduction. The longer runs above use the
integrated kernel. The 12 prototype pairs are excluded from those totals.

## Reproduce the comparison

Run `scripts/setup.sh` first. The model-free check uses the NDK and
`qemu-aarch64` or `qemu-aarch64-static`. It runs the C adapter and compares
the optimized CPU kernels against the baseline. It checks which kernel ran
on emulated Cortex-A53 (NEON), Cortex-A76 (SDOT) and max (I8MM) CPUs.
Use a real arm64 handset for timing.

```sh
scripts/cohere-cpu-check.sh test
scripts/cohere-cpu-check.sh benchmark
ZIRMETO_APK=app/build/outputs/apk/debug/app-arm64-v8a-debug.apk \
ZIRMETO_TEST_APK=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk \
scripts/device-smoke.sh \
  --class 'io.codemyriad.zirmeto.CohereInferenceDeviceTest#pairedInference' \
  --arg coherePairs=6 --arg cohereThreads=4 --arg cohereCancel=true
```

The device script runs direct adb instrumentation with `downloadModels=true`.
The app prepares the bundled GGUF on the test phone. The decoded 334,728,224-byte
file must have SHA-256 `96685bb54510d43e6cd7c729d02931a232466721cc4de3cec5d5d4f3438bcf81`.
Use a dedicated debug installation. The script keeps app data.

With `cohereCancel=true`, the test runs the longest clip once more on each
session after all timed pairs. It requests cancellation after 35 ms and reports
the actual request time and delay until JNI returned in microseconds. Only
status 13 (aborted) has a `returnAfterUs` measurement. A run that completed
before the abort took effect has status 0. No wall-time threshold gates the test.

Ordinary jobs now signal native cancellation when the coroutine is discarded,
including on Start over. Stop and keep progress still finishes the current
span so it can write a checkpoint. Recording preemption also signals the
native session. Parakeet keeps its existing sherpa-onnx lifecycle.

Add `--arg cohereMeasureChecks=true` to benchmark verification separately.
The `modelChecks` array compares two preflight operations on warm storage.
Each of six iterations times a full `WeightVerification.verifyFileSha256`
of the GGUF followed by a fresh `ModelCheck.require` and `ModelDescriptor.ready`
on the installed revision. On a Pixel 8 (API 35), the medians were 344.49 ms
and 1.31 ms respectively. Both timings exclude downloading, the installer's
checks, opening the native session and recognizing speech.

To isolate the batch path when there is no segment cache, run

```sh
ZIRMETO_MEASURE=1 ./gradlew :engine:testDebugUnitTest --tests '*CohereCacheMeasurementTest' --rerun --info
```

The JVM test processes sixteen eight-second spans with fixed decoder output.
It compares a read-only cache backed by a missing directory to the empty
cache, which skips hashing the samples. It checks equivalent results and
reports nine alternating timing pairs after three warm-ups. A Ryzen 7 5800H
ran the two paths in 12.23 ms and 4.36 ms respectively (median). This
measures sample handling and finalization on the host. It excludes ASR.

`benchmark` builds an extra portable reference into the instrumentation APK
only. To measure just the effect of I8MM, run
`scripts/cohere-cpu-check.sh benchmark-sdot` in place of the `benchmark`
command above on a phone that supports both instructions. This retains
the SDOT and convolution optimizations in the reference and omits only
the I8MM object. The test checks both CPU features before loading the
weights and rejects an unsupported SDOT comparison. The JSON records
`i8mmAvailable` and the `referenceBuild` value `portable` or `dotprod`.
To compare against a historical release as
above, retain that revision's reference APK. Keep the fixture and native
method signatures compatible. The candidate is always the application APK.
The test emits `cohere-paired-v1` JSON with wall time in microseconds, counts
and thermal samples between the handset qualification markers. It also
samples [process CPU time](https://developer.android.com/reference/android/os/Process#getElapsedCpuTime())
just outside each wall timer. The `referenceCpuMs` and `candidateCpuMs`
fields count work on all process threads, including other app activity.
Compare their sums over many pairs because the timer is coarse. Measuring
battery drain requires separate instrumentation. The Device Farm
qualification script accepts the same test class, `--skip-build`,
`--no-cohere`, `--no-parakeet` and the `--arg` options.

## Bundled model qualification (D-1664)

A local release bundle from the packaging change measured 389,750,140 bytes
(SHA-256 `0c60717ca10aa4fd44b018ba1a7c9973af587d31d3b1ece010dfac131392e8b5`).
Bundletool 1.18.3 generated debug-signed splits for these synthetic profiles.
Each uses arm64-v8a and en-US. These are compressed download estimates.

| API | Density | Download bytes |
| --- | ---: | ---: |
| 26 | 420 | 327,679,939 |
| 34 | 450 | 327,709,254 |

Both estimates fit the 500 MB base limit and exceed the 200 MB mobile-data
notice threshold. Confirm the final signed build in Play Console before release.
To repeat, put the API and density in a device spec such as
`{"supportedAbis":["arm64-v8a"],"supportedLocales":["en-US"],"screenDensity":420,"sdkVersion":26}`
and run the following for each profile.

```sh
java -jar bundletool.jar build-apks --bundle=app/build/outputs/bundle/release/app-release.aab \
  --output=measure.apks --device-spec=device.json --overwrite
java -jar bundletool.jar get-size total --apks=measure.apks --device-spec=device.json
```

The API 34 splits total 368,663,361 bytes before installation. They include
one 297,453,684-byte Zstandard GGUF object and one 1,914,337-byte detector
object. First use streams them directly to private files of 334,728,224 and
2,204,103 bytes. The partial file becomes the installed file after verification.
There is no second compressed staging file. Parakeet shares that detector.
This accounts for model bytes only. Android's installed footprint also
depends on compilation and filesystem overhead.

### Release evidence still required

The short paired runs above cannot establish sustained memory or latency.
On a 4 GB Galaxy A15 and an API 26 phone without dot products, repeat the
same clips and 30-minute capture against build 75. Use
`scripts/devicefarm-qualify.py --long-engine cohere` on approved lab hardware
for the endurance lane. Record peak PSS, elapsed time to publication, dropped
frames, word error rate, thermal state, installed and peak temporary bytes.
Keep the results separate for the public APK and Play delivery. For each
clean install go offline before launch, record, pause, resume, stop, transcribe,
restart and play. Export portable Opus and verify playback, word timings and
provenance in a second app. Exercise low storage, damaged asset recovery and
optional Parakeet install, cancellation, selection and removal. These device
checks and Play Console confirmation remain untested in this local build.
