# Zirmeto transcription speed

**10× real time means one minute of audio takes six seconds.** Higher is
faster. Times below measure offline Cohere Transcribe 2 Nano Q4_K_M
with word timestamps on physical hardware.

**Android** processed ten minutes of meetings with speaker labels in
**32.8 s (18.3×)** on a Galaxy S26 Ultra, **53.5 s (11.2×)** on a
Pixel 10 Pro and **100.4–106.4 s (5.6–6.0×)** on a plugged-in Galaxy A54.
[See Android meeting times by phone and processing step](#android-meetings-with-speaker-labels).

- [Android, iPhone, Mac and Linux on the same two clips](#app-runtimes-on-the-same-two-clips)
  compare transcription speed after startup.
- [Nextcloud meeting tracks](#nextcloud-meeting-tracks) show how the GPU
  driver cache changes that wait.
- [GPU and TPU performance](#gpu-and-tpu-performance) compares individual
  accelerators, including experimental builds.

## App runtimes on the same two clips

These measurements use 21.56 seconds of English speech from FLEURS and
JFK, Verbatim mode, automatic language selection and word timestamps.
The **ten-minute estimate** assumes sustained warm speed. It excludes
opening the model, first-use setup, speech detection and speaker labels.

![Warm transcription speed in multiples of real time. Android and iPhone share a linear scale. Mac and Linux each use their own scale. The table gives exact rates and opening times.](docs/device-throughput.svg)

| App and hardware | Backend | Warm speed | 10 min at this rate | Model open |
|---|---|---:|---:|---:|
| Android · Galaxy S26 Ultra · 16 | CPU | **28.3–29.7×** | 20–21 s | 18 ms |
| Android · Galaxy S25 Ultra · 15 | CPU | **24.8–26.3×** | 23–24 s | 23–24 ms |
| Android · Galaxy S24 Ultra · 14 | CPU | **19.7–21.1×** | 28–30 s | 33–36 ms |
| Android · Pixel 11 Pro XL · 17 | CPU | **19.2–20.0×** | 30–31 s | 32 ms |
| Android · Pixel 11 Pro · 17 | CPU | **19.5×** | 31 s | 33–165 ms |
| Android · Pixel 10 Pro XL · 16 | CPU | **18.0–18.8×** | 32–33 s | 27–31 ms |
| Android · Pixel 10 · 17 | CPU | **18.1–18.4×** | 33 s | 29–31 ms |
| Android · Pixel 10 Pro · 16 | CPU | **17.1–18.0×** | 33–35 s | 28–31 ms |
| Android · Pixel 9 Pro · 15 | CPU | **15.2–15.6×** | 38–39 s | 38 ms |
| Android · Pixel 8 · 14 | CPU | **13.4–13.6×** | 44–45 s | 39–59 ms |
| Android · Pixel 7a · 13 | CPU | **12.8–13.0×** | 46–47 s | 44–53 ms |
| Android · Pixel 6 · 12L | CPU | **11.5–12.6×** | 48–52 s | 44–52 ms |
| Android · Galaxy A54 · 13 | CPU | **10.3–10.5×** | 57–58 s | 54–56 ms |
| Android · Galaxy A25 · 14 | CPU | **5.7–5.9×** | 102–105 s | 56–62 ms |
| Android · Galaxy A16 · 14 | CPU | **4.1–5.4×** | 111–146 s | 64–146 ms |
| iOS · iPhone 13 | Metal | **29.4–30.2×** | 20 s | 57–60 ms |
| iOS · iPhone 12 | Metal | **22.1–22.2×** | 27 s | 65–3215 ms |
| iOS · iPhone 12 | CPU | **14.1–14.8×** | 41–43 s | 60–91 ms |
| iOS · iPhone 13 | CPU | **12.6–12.8×** | 47–48 s | 57–2948 ms |
| iOS · iPhone 11 | CPU | **10.1–12.0×** | 50–59 s | 55–2759 ms |
| iOS · iPhone 11 | Metal · test | **3.1×** | 3.2 min | 255–278 ms |
| Mac · Apple M4 | Metal | **93.2–94.0×** | 6.4 s | 24–27 ms |
| Mac · Apple M4 | CPU | **43.2–43.6×** | 13.8–13.9 s | 21–58 ms |
| Mac · Intel i5-4308U | CPU · AVX2 | **9.0×** | 67 s | 78–786 ms |
| Mac · Intel i5-4308U | CPU · generic | **0.71×** | 14.1 min | 86–589 ms |
| Zirmeto NC · RTX 5060 | CUDA | **325.5–362.2×** | 1.7–1.8 s | 596–1112 ms |
| GNOME · RTX 5060 | Vulkan | **203.9–216.5×** | 2.8–2.9 s | 258–1227 ms |
| GNOME · Radeon 890M | Vulkan | **81.0–83.2×** | 7.2–7.4 s | 138–139 ms |
| GNOME · Ryzen 5 7600 | CPU | **49.2–50.3×** | 11.9–12.2 s | 26–1960 ms |
| Zirmeto NC · Ryzen 5 7600 | CPU | **41.6–48.0×** | 12.5–14.4 s | 287–384 ms |
| GNOME · Ryzen AI 9 HX PRO 370 | CPU | **45.1–45.6×** | 13.2–13.3 s | 27–41 ms |
| Zirmeto NC · Ryzen AI 9 HX PRO 370 | CPU | **41.3–45.5×** | 13.2–14.5 s | 185–204 ms |

Warm speed divides 21.56 seconds by the sum of the two clip medians.
Each configuration ran in both orders, with five timed passes per clip
for Android, iOS, Mac and GNOME. Nextcloud used three timed passes.
Ranges span runs. CPU tests used four threads except on the two-thread
Intel Mac. These are app components in test builds or packaged runtimes.
Availability varies by build and hardware.

- **Android** uses the app’s native engine with the app visible and
  focused. The number after each phone is its Android version. The
  transcript, all 41 words and their start and end times matched
  on all 15 phones. Background processing can be slower. With no
  visible app window, the same test gave 8.5–9.5× on the Galaxy S26
  Ultra and 12.9–13.4× on the Pixel 10.
- **Zirmeto NC** runs the Go recorder inside the Debian CPU or Ubuntu
  CUDA ExApp image. CUDA used one host thread. On the RTX 5060 the
  first 10.56-second clip after model open took **48.57–48.67 s** with
  an empty driver cache, or **362–365 ms** in a new process with a
  populated cache. All 41 words matched CPU. One start time shifted
  by 10 ms.
- **GNOME** uses the app recognizer with optional Vulkan. The RTX 5060
  used the Ubuntu package with NVIDIA driver 580.126.09. The Radeon
  used Mesa RADV. Both matched CPU words and times on these clips.
- **Mac** uses the app engine on Apple silicon. The Intel measurement
  uses the Mac bridge and two slices of the same universal library on
  macOS 12.7.6. The full app requires macOS 15. The
  [AVX2 implementation](README.md#intel-macs) and generic CPU path
  returned identical words and times.
- **iOS** uses the app decoder on iOS 18.5 or 18.6.2. The iPhone 11
  selects CPU because its GPU lacks the fast matrix operations used by
  this model. Its Metal figure comes from a forced test. iPhone 12 and
  13 use Metal by default. All compared outputs on each phone matched
  exactly, including times.

## Android meetings with speaker labels

The [Android engine](https://github.com/codemyriad/zirmeto-android/blob/9d1037b0601813e6fc5c440a71306fb6bd3dd065/app/src/androidTest/java/io/codemyriad/zirmeto/MeetingInferenceDeviceTest.kt)
processes two continuous five-minute [AMI meeting](https://groups.inf.ed.ac.uk/ami/corpus/)
excerpts, minutes 3–8 of EN2001a and ES2002a. Total time includes opening
the engines, feeding audio, Silero speech detection, Clean transcription,
word times, streaming Sortformer, speaker assignment and in-memory
checkpoints. Recording, voice matching, checkpoint disk writes and
export are excluded.

| Device · Android | Speaker threads | Cohere | Speaker detection | Total for 10 min | Speed |
|---|---:|---:|---:|---:|---:|
| Galaxy S26 Ultra · 16 | 2 | 19.5 s | 10.7 s | **32.8 s** | **18.3×** |
| Galaxy S25 Ultra · 15 | 2 | 22.8–23.2 s | 14.4–15.1 s | **40.4–42.1 s** | **14.3–14.9×** |
| Pixel 10 Pro · 16 | 4 | 33.0 s | 16.8 s | **53.5 s** | **11.2×** |
| Pixel 10 · 17 | 4 | 33.6–34.0 s | 16.7–16.8 s | **54.5–54.9 s** | **10.9–11.0×** |
| Pixel 11 Pro · 17 | 2 | 31.3 s | 21.1 s | **56.3 s** | **10.7×** |
| Pixel 10 Pro XL · 16 | 2–4 | 34.1–35.6 s | 18.4–29.1 s | **58.4–66.9 s** | **9.0–10.3×** |
| Pixel 9 Pro · 15 | 4 | 37.2–38.3 s | 20.6–21.0 s | **63.4–64.9 s** | **9.2–9.5×** |
| Pixel 9 Pro · 15 | 2 | 36.5–36.7 s | 28.0–28.6 s | **69.1–70.4 s** | **8.5–8.7×** |
| iPlay 70 mini Ultra · 14 | 2 | 33.6 s | 29.6 s | **68.5 s** | **8.8×** |
| Galaxy A54 · 13 | 4 | 54.3–57.3 s | 36.3–38.5 s | **100.4–106.4 s** | **5.6–6.0×** |
| Galaxy A54 · 13 | 2 | 51.2–54.9 s | 52.7–54.6 s | **113.6–118.6 s** | **5.1–5.3×** |

All rows use CPU. Ranges span two runs. Single figures cover one run.
Speaker threads depend on chip, power and thermal conditions. Four
threads shortened the speaker step on the Pixel 9 Pro and Galaxy A54
while increasing total CPU use. This setting is for cool, plugged-in
phones with battery saver off. The Pixel 10 Pro XL used four threads
in the faster run and two in the slower one. Those runs also differ in
audio buffering. Across the physical Pixel and Galaxy CPU tests, all
1,401 words, timestamps and speaker labels matched. Each meeting had
four detected speakers. Agreement across runs measures consistency. Measuring accuracy
would require a comparison to human annotations.

### Tensor G5 · experimental TPU with speaker labels

| Android 17 · 4 speaker threads | Cohere | Speaker detection | Total for 10 min | Speed |
|---|---:|---:|---:|---:|
| Pixel 10 · TPU + CPU | 42.9–43.2 s | 30.0–30.1 s | **78.9–79.2 s** | **7.6×** |
| Pixel 10 · CPU | 49.6–50.9 s | 28.6–29.2 s | **84.9–85.3 s** | **7.0–7.1×** |
| Pixel 10 Pro · TPU + CPU | 45.6 s | 31.0 s | **100.8 s** | **6.0×** |
| Pixel 10 Pro · CPU | 52.1 s | 31.0 s | **107.5 s** | **5.6×** |

The debug app uses the TPU for speech windows of at least nine
seconds. Shorter windows, text decoding and speaker detection stay on
CPU. The Pixel 10 runs used a test process without a foreground
screen, with a CPU run on either side of two hybrid runs. The Pixel 10
Pro took 100.8 and 102.2 seconds in hybrid mode. The table shows its
100.8-second run and its paired CPU control. Compare within each pair
because the test process and phone settings affect scheduling. Compiling
the graphs is outside the timer.

On each phone, two words changed and one was added across 1,401 CPU words after
ignoring case and punctuation. Speaker labels agreed on matched words.
The median boundary shift was 0 ms and the largest was 410 ms.

## Nextcloud meeting tracks

The recorder transcribed the same ten minutes of AMI audio on a Ryzen 5
7600 with an RTX 5060, one track at a time. This test includes speech
detection, the first inference call and Clean transcription with word
times across 88 speech windows. Model opening is separate. Speaker
detection, storage, media conversion and result caches are excluded.

| Backend | Model open | Processing for 10 min | Speed |
|---|---:|---:|---:|
| CPU · 4 threads | 222–305 ms | **13.4–15.2 s** | **39.5–44.7×** |
| CPU · 6 threads | 241–271 ms | 12.3–16.4 s | 36.7–48.8× |
| CPU · 8 threads | 265–267 ms | 54.6–55.2 s | 10.9–11.0× |
| CUDA · empty driver cache | 1.73 s | 58.6 s | 10.2× |
| CUDA · populated driver cache | 547–1,390 ms | **3.59–3.74 s** | **160.6–167.3×** |

The container had eight logical CPUs on a shared host. Four and six
threads took similar median wall time over four runs each. Four needed
49 CPU-seconds versus 72 with six. Eight threads ran twice. CPU time
measures processor use. Energy was not measured. All CPU outputs matched.

CUDA ran in three fresh containers sharing a driver cache. The first
paid the compilation cost. All three returned the same 1,403 words,
of which 1,399 aligned with the 1,401 CPU words after ignoring case and
punctuation. For aligned words the largest boundary difference was 70 ms.

## GPU and TPU performance

These warm runs measure Cohere Transcribe 2 Nano Q4_K_M with word
timestamps. They exclude startup and speaker labels.

![Warm transcription speed in multiples of real time. Each device has a GPU or TPU bar and a CPU bar on the same scale. The table gives the values.](docs/accelerator-speed.svg)

| Device | Accelerator | GPU or TPU | CPU | 1 min on GPU or TPU¹ |
|---|---|---:|---:|---:|
| [GeForce RTX 5060 + Ryzen 5 7600](#linux--nvidia-geforce-rtx-5060) | Vulkan GPU | **277.9×** | 48.8× | 0.22 s |
| Apple M4 | Metal GPU | **90.6×** | 43.0× | 0.66 s |
| [Radeon 890M + Ryzen AI 9 HX PRO 370](#linux--amd-radeon-890m) | Vulkan GPU | **90.4×** | 47.8× | 0.66 s |
| [Pixel 10 Pro · Tensor G5](#pixel-10-pro--tensor-g5-tpu) | TPU + CPU | **35–36×** | 9.6× | 1.7 s |
| iPhone 16 | Metal GPU | **28.3×** | 15.9× | 2.1 s |
| [iPlay 70 mini Ultra · Adreno 732](#android--adreno-732-gpu) | Vulkan GPU | 4.3× | **16.3×** | 14 s |
| [Pixel 10 Pro · PowerVR DXT](#android--powervr-dxt-gpu) | Vulkan GPU | 2.8× | **15.1×** | 21 s |

¹ Estimated time for one minute of audio at the warm rate. Startup can
dominate short recordings. On the RTX 5060, the first 22-second Clean
transcript took **7.10 s on GPU** and **0.50 s on CPU**.

Compare within each row for the closest match. Linux uses a 22-second Clean
clip, Android uses four 30-second AMI excerpts and Apple uses six clips
totaling 56.52 seconds. Android GPU rows use total audio divided by warm
processing time. The Pixel TPU row uses median time per clip. Its CPU
control uses four fixed cores, while the Vulkan comparison lets Android
schedule four threads.

These standalone comparisons use test builds. The Android release app
uses CPU. See [meetings with speaker labels](#android-meetings-with-speaker-labels)
for the mixed CPU/TPU debug app.

### Linux · NVIDIA GeForce RTX 5060

| Clip | Style | First CPU | First GPU | Warm CPU | Warm GPU |
|---|---|---:|---:|---:|---:|
| 3 s | Clean | 99 ms | 7.65 s | 69.8 ms | **19.0 ms** |
| 3 s | Verbatim | 104 ms | 280 ms | 72.1 ms | **18.8 ms** |
| 22 s | Clean | 495 ms | 7.10 s | 430.7 ms | **78.2 ms** |
| 22 s | Verbatim | 531 ms | 369 ms | 465.1 ms | **79.1 ms** |

The RTX 5060 used NVIDIA driver 580.126.09. The first Clean run for each
clip length paid a substantial startup cost. Verbatim could reuse the cache.

### Linux · AMD Radeon 890M

| Clip | Style | First CPU | First GPU | Warm CPU | Warm GPU |
|---|---|---:|---:|---:|---:|
| 3 s | Clean | 211 ms | 300 ms | 100.8 ms | **54.4 ms** |
| 3 s | Verbatim | 128 ms | 297 ms | 79.5 ms | **55.8 ms** |
| 22 s | Clean | 469 ms | 511 ms | 454.9 ms | **242.4 ms** |
| 22 s | Verbatim | 578 ms | 511 ms | 491.3 ms | **242.1 ms** |

The integrated Radeon used Mesa RADV 26.0.8 with a warm driver cache.
The GNOME recognizer also matched CPU text, language and word times
on 3, 11 and 22 seconds in both styles, including CPU recovery when
the Vulkan driver was unavailable.

Both [Linux comparisons](docs/linux-vulkan.md) use four CPU threads and
a public JFK sample, doubled for the 22-second test. First times include
model opening in a fresh process. Warm times are medians of ten more
runs. Sustained speed divides total audio by total time for those ten
runs. Both GPUs matched CPU text and word times on the tested clips.

### Android · PowerVR DXT GPU

The Pixel 10 Pro decoded four 30-second AMI excerpts in **42.42 s on GPU**
and **7.94 s on CPU**. The [PowerVR Vulkan profile](tools/android-vulkan/)
matched all 198 CPU words with a maximum boundary difference of 10 ms.
Each excerpt had one warm-up followed by one measured pass with the original
Q4_K_M weights. CPU was 5.3× faster.

### Android · Adreno 732 GPU

On the iPlay 70 mini Ultra, **CPU was about 3.8× faster** than the
[experimental Vulkan path](tools/android-vulkan/) across the four 30-second
clips. The GPU decoder requires 105 MiB of extra FP16 weights.

| AMI excerpts | CPU per clip | Vulkan per clip | Word agreement | Largest timestamp shift |
|---|---:|---:|---:|---:|
| 20 s · 2 clips | **1.16–1.25 s** | 4.50–4.95 s | 68/68 | 10 ms |
| 30 s · 4 clips | **1.75–1.94 s** | 6.64–7.40 s | 198/198 | 20 ms |

### Android · GPU encoder and CPU decoder

The encoder processes the audio. The decoder turns the result into text.
Moving only the encoder to Vulkan reduces the time the CPU spends working.
CPU alone still finishes sooner on each tested phone. CPU work alone
cannot tell us how much battery the combined chips use.

| Phone · GPU | All CPU | Vulkan encoder | All Vulkan | Max boundary shift |
|---|---:|---:|---:|---:|
| Galaxy S26 Ultra · Adreno 840 | **27.4–28.4×** | 17.8× | 7.8× | 20 ms |
| Galaxy S25 Ultra · Adreno 830 | **22.6–24.8×** | 12.3× | 4.7× | 20 ms |
| Pixel 10 · PowerVR DXT | **16.7×** | 4.8× | 2.8× | 10 ms |
| Galaxy A54 · Mali-G68 | **9.3–9.9×** | 2.5× | 2.3× | 20 ms |

The test uses the same four 30-second excerpts, Clean mode and four
CPU threads. Each clip has a warm-up and two timed passes. The CPU
controls bracket the two hybrid runs. Full Vulkan uses a separate pair
of runs. All 198 words and all four transcripts and detected languages
matched CPU on each device. These timings exclude model opening and
speaker labels.

### GPU support

| GPU or runtime | Measured path |
|---|---|
| Apple GPUs | [Metal](patches/transcribe-metal.patch) on M4 and iPhone 11, 12, 13 and 16 |
| NVIDIA GeForce | Vulkan and Zirmeto NC CUDA on RTX 5060 |
| Qualcomm Adreno | Experimental Vulkan on 732, 830 and 840 |
| Arm Mali | Experimental Vulkan on G68 |
| PowerVR DXT | Experimental Vulkan on Pixel 10 and 10 Pro |
| AMD Radeon | Vulkan on 890M. HIP is unmeasured. |
| Intel Arc and integrated GPUs | No verified GPU measurement |

The [shared runtime](inference.h) defaults to CPU. Linux x86-64 builds
can opt into [Vulkan, HIP or CUDA](README.md#experimental-linux-gpu-backends).

## Pixel 10 Pro · Tensor G5 TPU

The [experimental Android CLI](tools/tensor/) transcribes **30 seconds of
meeting audio in 0.83–0.85 seconds** with word timestamps. The TPU
runs the encoder and word-boundary head. A single prime CPU core decodes
the text and aligns the words. These timings use a standalone runtime.

| Pixel 10 Pro · Android 17 | 5 s clips · Verbatim | 30 s clips · Clean |
|---|---:|---:|
| CPU · 4 threads | 637–643 ms | 3.11–3.13 s |
| TPU encoder, CPU timing heads · 4 threads | 596–597 ms | 1.40–1.41 s |
| TPU encoder and boundary head, compact alignment · 4 threads | 494–538 ms | 1.53–1.62 s |
| TPU encoder and boundary head, compact alignment · 1 prime core | **294–296 ms** | **0.83–0.85 s** |

Ranges show warm median transcription times from two passes with reversed
mode order. Both tests used automatic language selection. They exclude
graph compilation and speaker labels. All TPU configurations agreed on
the text and timestamps in both tests.

- **30 seconds** · Four continuous AMI excerpts. All 198 words matched
  CPU after ignoring punctuation and case. Three words shifted by over
  80 ms, with a maximum shift of 410 ms.
- **5 seconds** · Eight 5-second AMI cuts and eight 5.11-second FLEURS
  clips. Twelve of 16 transcripts matched CPU exactly. Two differed in
  punctuation or capitalization. Wording differed on Indonesian and
  Russian, both outside Nano's supported language list.

**Startup** · The meeting graphs take about a minute to compile on the
Pixel. [Loading compiled graphs](tools/tensor/#startup-and-compiled-graphs)
takes **0.91–0.94 s** to initialize the TPU and transcribe the first
5.11-second clip after model loading. These graphs require 762 MiB of
storage in addition to the Nano model.

The Android debug app measures encoder replay separately at **110 ms**
per fixed 5.11-second input after warm-up.

## Other phones and servers

These ten-minute estimates use short clips with word times and no speaker labels.


Ranges show separate runs on the Pixel 8 and two hosts for EPYC Rome.

| Device | Processing | Speed | Estimated time |
|---|---|---:|---:|
| iPhone 16 | GPU · Metal | 28.3× | **21 s** |
| Galaxy S25 Ultra | CPU | 18.4× | **33 s** |
| Galaxy S24 Ultra | CPU | 16.3× | **37 s** |
| iPhone 16 | CPU fallback | 15.9× | **38 s** |
| Pixel 8 | CPU | 8.2–10.7× | **56 s–1 min 13 s** |
| Galaxy A15 5G | CPU | 5.0× | **2 min 01 s** |
| Galaxy S9+ | CPU | 2.7× | **3 min 43 s** |
| AMD EPYC Genoa | CPU · 4 threads | 29.0× | **21 s** |
| AMD EPYC Rome | CPU · 4 threads | 18.7–24.4× | **25–32 s** |
| Arm Neoverse N1 | CPU · 4 threads | 12.6× | **48 s** |
| Intel Xeon Skylake | CPU · 2 threads | 8.2× | **1 min 13 s** |

The Android phones here use 15.84 seconds of Italian speech in Clean
mode, four CPU threads and the Android native bridge. The iPhone 16
uses six clips totaling 56.52 seconds in Verbatim mode on iOS 18.6.2.
Servers use the 21.56-second FLEURS and JFK test in Verbatim mode.
