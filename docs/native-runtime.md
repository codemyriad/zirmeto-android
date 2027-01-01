# Native runtime

Zirmeto uses a sherpa-onnx AAR that Zirmeto builds itself, and two libraries built from libopus: `libzirmeto_opus.so` and `libzirmeto_opus_decoder.so`. This file tells where they come from, how the repository pins them and how to build them from source.

## The sherpa-onnx AAR

The AAR is sherpa-onnx 1.13.7 from the Zirmeto fork at the tag [`v1.13.7-cassini-parakeet-ultra-v1`](https://github.com/codemyriad/sherpa-onnx/tree/v1.13.7-cassini-parakeet-ultra-v1), commit `0c2ee3f3`: the engine pin of coordination decision D16, the same as the desktop apps and iOS (D53.2). The fork adds, on top of the upstream release, Sortformer speaker diarization for [Nemotron-3-Diarization](https://huggingface.co/nvidia/Nemotron-3-Diarization) (ONNX interface v2), the NeMo-reference frontend for Parakeet TDT 0.6B v3 and Parakeet Ultra (it operates when the encoder metadata identifies one of these models), and Parakeet Ultra's TDT decoding, so that the unmodified model files of dist.gocassini.com load.

The fork has no Kotlin binding for Sortformer, because the desktop apps use the C API. `scripts/streaming-diarization.patch` adds it (the `OfflineSpeakerSegmentationSortformerModelConfig` class and its JNI reader, as in the earlier Android branch of the fork) and the streaming API with the save and restore of the speaker cache (see [The patch API](#the-patch-api)). Until 0.3.0 the AAR came from the branch `feat/nemotron3-diarization-android-parakeet-ultra` at `dbbeef9c`, with the Parakeet frontend of upstream pull request [k2-fsa/sherpa-onnx#4024](https://github.com/k2-fsa/sherpa-onnx/pull/4024).

The AAR contains the sherpa-onnx JNI library and the ONNX Runtime 1.27.1 Android library, for arm64-v8a and x86_64. It also contains text-to-speech parts that Zirmeto does not call.

The app uses the AAR as the Maven coordinate `org.zirmeto.native:sherpa-onnx-nemotron:1.13.7-0c2ee3f3`. Gradle reads this coordinate from the repository-local Maven directory `native/m2/` (see [its README](../native/m2/README.md)). Git ignores all of `native/m2/` except the README.

## Prebuilt or from source

`scripts/setup.sh` gets the AAR from the first source that operates:

1. The AAR that is already in `native/m2`, if its SHA-256 agrees with the pin.
2. The file `app/libs/sherpa-onnx-1.13.7-nemotron.aar` of an older checkout, if its SHA-256 agrees with the pin.
3. The prebuilt AAR of the shared release [`v1.13.7-cassini-mobile.1`](https://github.com/codemyriad/sherpa-onnx/releases/tag/v1.13.7-cassini-mobile.1) of the codemyriad/sherpa-onnx fork, with `scripts/fetch-native-aar.sh`. The same release holds the iOS xcframework, the patches and one `CASSINI-SHA256SUMS` (coordination D53.3); the AAR is the Linux build of `native.yml`.
4. A build from source, with `scripts/build-native-aar.sh`.

| Command | Result |
|---|---|
| `scripts/setup.sh` | The prebuilt AAR if possible, else a build from source |
| `scripts/setup.sh --prebuilt-only` | The prebuilt AAR. If the script cannot get it, it stops with an error. CI uses this command. |
| `scripts/setup.sh --from-source` | Always a build from source. This takes about 10 minutes on a GitHub runner and needs the NDK. |

The prebuilt AAR has the SHA-256 in the `sherpa-onnx-aar` entry of `scripts/native-dependencies.json`. A build from source does not always give the same bytes, because the NDK and JDK versions can change the output. If the hash of a build from source is different, the script installs the AAR and shows a warning.

### Build from source

`scripts/build-native-aar.sh` needs an Android NDK (the pinned build used r28c, 28.2.13676358), CMake and JDK 17 or later:

```sh
ANDROID_NDK=$ANDROID_HOME/ndk/28.2.13676358 scripts/build-native-aar.sh
```

The script does these steps:

1. It downloads the pinned sherpa-onnx source archive and makes sure that its SHA-256 is correct. If `SHERPA_ONNX_SRC` is set, it uses that checkout.
2. It applies `scripts/streaming-diarization.patch`.
3. It runs the upstream scripts `build-android-arm64-v8a.sh` and `build-android-x86-64.sh` with `SHERPA_ONNX_ENABLE_C_API=ON` and ONNX Runtime 1.27.1.
4. It copies the libraries into `android/SherpaOnnxAar` and runs `./gradlew :sherpa_onnx:assembleRelease` there, as the upstream `.github/workflows/android.yaml` does.
5. It installs the AAR and a minimal POM into `native/m2/org/zirmeto/native/sherpa-onnx-nemotron/1.13.7-0c2ee3f3/`.

The upstream build scripts download a prebuilt ONNX Runtime Android library. Its build is in [onnxruntime-libs](https://github.com/csukuangfj/onnxruntime-libs/tree/v1.27.1), `.github/workflows/android-shared.yaml`. That workflow gives the NDK, the Android API level and the build flags. It also removes the VERSION and SOVERSION properties of the shared library from the CMake build of ONNX Runtime. The source archives of the dependencies keep their own build scripts and licenses.

## The lock

`scripts/native-dependencies.json` is the lock file of the native inputs. Each entry has a name, a version, a URL and a SHA-256. These entries are important for the AAR:

| Entry | Content |
|---|---|
| `sherpa-onnx` | The source archive of the fork at commit `0c2ee3f3` |
| `sherpa-onnx-aar` | The URL and SHA-256 of the prebuilt AAR, and `patchSha256`, the SHA-256 of the patch that the AAR contains |
| `onnxruntime` and the other entries | The source archives of the dependencies |

The `onnxruntime` source archive is the upstream `v1.27.1` tag tarball, mirrored on the shared release [`v1.13.7-cassini-mobile.1`](https://github.com/codemyriad/sherpa-onnx/releases/tag/v1.13.7-cassini-mobile.1) as `onnxruntime-1.27.1-source.tar.gz` (listed in its `CASSINI-SHA256SUMS`). The mirror was added when github.com/microsoft/onnxruntime returned 404 and release builds could not collect the source bundle (D-1128). It has the same SHA-256 as the upstream tarball, taken from the bundle of release `android-internal-32`.

`scripts/verify-native-runtime.sh` makes sure of three things:

- The installed AAR has the SHA-256 of the `sherpa-onnx-aar` entry.
- `scripts/streaming-diarization.patch` has the SHA-256 of `patchSha256`.
- The `sherpaOnnx` version in `gradle/libs.versions.toml` is the version of the entry.

The CI workflow `native.yml` builds the AAR from source. It operates each week, when you start it by hand, and after a change to the native inputs ([`development.md`](development.md#nativeyml)). It builds and tests the app with that AAR, and it compares the SHA-256 of the AAR with the pin. A difference gives a warning, not a failure.

To change the patch, do these steps:

1. Change `scripts/streaming-diarization.patch`.
2. Build the AAR with `scripts/setup.sh --from-source`.
3. Test the app with the new AAR.
4. Ask the owner to publish the AAR and the patch in a new shared release of the fork (`v1.13.7-zirmeto-mobile.N`), together with iOS (D53.3).
5. Update the `sherpa-onnx-aar` entry with the new URL, SHA-256 and `patchSha256`.
6. Run `scripts/verify-native-runtime.sh`.

## The patch API

Upstream sherpa-onnx processes each recording in one call. `scripts/streaming-diarization.patch` adds a chunk call that keeps its state between calls. It changes the C++ classes, the JNI layer and the Kotlin class `com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization`:

```kotlin
fun processStreamingChunk(samples: FloatArray): Array<OfflineSpeakerDiarizationSegment>
fun saveStreamingState(): FloatArray
fun restoreStreamingState(values: FloatArray): Boolean
```

- `processStreamingChunk` diarizes one chunk. The Sortformer arrival-order speaker cache stays between calls, so a speaker keeps its number in all chunks. The usual `process` call still starts a new recording each time.
- `saveStreamingState` returns the speaker cache, the FIFO and the activity probabilities as one float array.
- `restoreStreamingState` puts a saved array back. It returns `false` if the diarizer cannot use the array. Only the Sortformer implementation supports it.

`io.codemyriad.zirmeto.engine.speakers.SortformerStream` uses these calls. The checkpoint keeps the saved array (at most 200000 floats) in `diarizer.cache` ([`data-formats.md`](data-formats.md#checkpointjson)).

One model call takes at most 27.19 s (`SpeakerBudget.ONE_CALL_SAMPLES`). A longer chunk costs a second call for a short remainder, which is slower and can mix speakers up. The Parakeet windows are 28 s and repeat 2 s, so from the second window on `SortformerStream` skips the first 0.81 s, which the window before already labelled.

## The superseded release .1

The GitHub release `native-sherpa-onnx-1.13.7-nemotron.1` (SHA-256 `d03a06f8…`) holds a build without the streaming patch. It does not have `processStreamingChunk`, `saveStreamingState` or `restoreStreamingState`. The app calls these methods, so it cannot use this build. Do not use it. The releases `native-sherpa-onnx-1.13.7-nemotron.2` and `.3` of zirmeto-android are superseded too: the pin and `scripts/fetch-native-aar.sh` use the fork's release `v1.13.7-cassini-mobile.1`.

## libopus

The same pass that recognizes the words also encodes the Opus audio with libopus 1.5.2. `scripts/fetch-opus-source.sh` downloads the pinned source into `.tools/opus/source`, and `scripts/setup.sh` runs it. The `:engine` module compiles `libzirmeto_opus.so` from this source for arm64-v8a and x86_64 (`externalNativeBuild`, CMake 3.22.1, NDK 28.2.13676358, `engine/src/main/cpp/CMakeLists.txt`).

Each variant, debug included, compiles with the CMake Release flags (`-O3 -DNDEBUG`). Thus the encoder gives the same output in each build. If the source is not there, the `checkOpusSource` task stops the build with the message "Missing libopus source … Run scripts/setup.sh."

### The decoder of recordings and voice messages

`libzirmeto_opus_decoder.so` holds a second build of the same source, with `OPUS_FIXED_POINT=ON`, `OPUS_DISABLE_INTRINSICS=ON` and `OPUS_HARDENING=ON` (`engine/src/main/cpp/opus-decoder`). `AppOpusStream` uses it for Ogg Opus with one channel, mapping family 0 and no output gain, when `OggOpus.scan` can verify the packets. A recording of the app (vendor string `zirmeto-android/`) always goes there. A finished file from another writer, for example a voice message, goes there only when its page times are counted (see below). All other audio goes to MediaCodec. If the library does not load, new jobs use MediaCodec.

**New imports on Android 8 through 10.** These versions of MediaCodec can round a few samples differently. On a five-minute meeting this moved word boundaries by 10 ms and changed a speaker label. To keep the earlier transcript, `OpusImport` uses MediaCodec on those versions when the packet and pre-skip checks below all pass (`Info.platformPacketTimes`). For the four layouts that can lose speech or shift audio on Android, eligible files still use the app's decoder. The choice is made once before any samples reach the recognizer. An existing checkpoint keeps its choice across app and Android updates.

- **Why it exists.** MediaCodec needs at least one exchange with another process for each 20 ms packet. On a Galaxy A56 it took 11 to 13 s to read five minutes of audio. libopus takes less than 1 s.
- **Why fixed point.** Android's decoder is libopus in fixed point. The samples of the app's recordings were equal on the Android 14 and 15 phones that we measured. They were different on a phone with Android 16. A floating-point build changed a word in a test transcript.
- **Why a separate library.** The encoder must keep its floating-point build, and a CMake project can hold libopus only once. `ExternalProject_Add` configures the second build with the same NDK toolchain, ABI and Release flags.
- **Two readers, one decoder.** `AudioDecoder` reads the finished file and `CommittedOggOpusDecoder` reads the recording while it grows. Both use `AppOpusStream`, so the work done during a recording agrees with the final job sample for sample. The decoder is chosen before the first sample and does not change. A packet that does not decode to its exact length stops the job. The reader of a growing file cannot see the page times that are still to come, so it keeps the rule of the vendor string.

**Counted page times.** `AppOpusStream` counts samples from 0 and does not read the granule positions. MediaCodec gets its times from them. `OggOpus.scan` compares the two in its one pass (`Info.timesCounted`). As in RFC 7845, both count from the first packet and include the pre-skip. Each page must end exactly at the sum of its packets so far. The page with the tags must have the time 0.

These layouts pass the page time check.

- Any number of packets on a page, packets of 2.5 to 120 ms, packets of several frames, packets without audio (DTX), and packets that continue on the next page.
- A last page that ends inside its own packets. Almost every writer trims the end in this way. MediaCodec's audio is cut at the same sample.
- A last page without packets, if its time is correct. It adds no audio.

These files go to MediaCodec:

- A stream that starts late, has a hole or an overlap, or gives the start of each packet in place of its end. Android's own Ogg writer (`MediaRecorder`) does the last, and it writes no end page. FFmpeg can make a late start when it copies the packets of a WebM file.
- A page on which no packet ends (granule position -1). Only a packet of more than 65,025 bytes needs one.
- A last page that ends after its packets, or before its first one. Android's reader places such a page differently.
- Two streams in a row, a file without an end page, and damaged pages. The scan cannot verify them.

The following four cases need the app's decoder even on older phones. Android's reader and decoder (`OggExtractor`, `C2SoftOpusDec`) interpret the timing differently.

- `OggExtractor` reads the number of frames in a packet from the wrong byte if the packet has a frame count (code 3). It then gives wrong times to the packets that follow on the same page. Encoders make such packets for 60 ms of music or wide-band speech.
- `OggExtractor` counts a packet of 100 or 120 ms too short, with or without a frame count, because the product in its calculation does not fit in 32 bits. 120 ms count as 31 ms. The packets that follow on the same page get wrong times here too, and speech can be lost.
- `OggExtractor` gives the pre-skip to the decoder in whole nanoseconds, and the decoder rounds down. If the pre-skip is not a multiple of 3, MediaCodec drops one sample less, and its audio is one 48 kHz sample (0.02 ms) later. Nobody can hear this, but an exact comparison of such a file fails.
- The decoder drops the pre-skip again for each packet with the time 0. If the pre-skip is one packet or longer, the first milliseconds are silent.

On the Android 8 emulator the platform reader returned no audio for a test file with 60 ms packets without padding. The app decoder reads that same file and resumes from the requested sample. The test of both readers uses the same frames with three bytes of padding per packet, so Android can read them too.

**Saved progress.** A paused import keeps its decoder across app updates. A Cohere replay and the rest of the job use the same choice. See [architecture.md](architecture.md) section 3.5 for the checkpoint fields.

`OwnOpusDecoderDeviceTest` compares the two decoders on each CI emulator, on the app's recordings and on files with the layouts of other writers. `AudioDecoder.Options(platformOnly = true)` sends everything to MediaCodec for this test.

## AAC packets in batches

An m4a file goes to Android's AAC decoder. Each buffer costs an exchange with the process of the decoder, and a packet holds only 1024 frames. Thus `AudioDecoder` puts 16 packets into one buffer, each after an ADTS header (`KEY_IS_ADTS`). `AdtsBatches` in `:core` cuts the decoded buffer back into the packets, and each packet keeps its own time. The rest of the reader works as before: gaps, overlaps, resumes, the conversion to 16 kHz and the progress. The samples are the same, bit for bit.

- **When.** Android 11 or later, the decoder is `c2.android.aac.decoder`, and the track is plain AAC-LC with one or two channels and no SBR. All other files, decoders and Android versions get one packet in each buffer. `BATCH_AAC` in `AudioDecoder` turns the batches off.
- **Why the name of the decoder.** Google's decoder reads all ADTS frames in a buffer. Other decoders can stop after the first one.
- **Why always 16.** The decoder holds 131,072 samples and drops the input that does not fit, without an error. And Android 10 to 12 can damage the held-back end of the audio when a buffer is larger than all buffers before it (`SkipCutBuffer::write`). Thus only the last batch can be smaller. The app asks for an input buffer that holds 16 packets of the largest size (`KEY_MAX_INPUT_SIZE`).
- **The delay and the padding.** Android removes the encoder delay and holds the padding back. Together these frames are missing from the first packets after a start or a flush. `AdtsBatches` calculates the length of each packet from this rule.
- **One replay.** A damaged packet makes the decoder drop the rest of its buffer, and a track can hide SBR. If a decoded buffer does not have the expected frames, time, rate and channels, or if the decoder reports an error, nothing of that buffer is used. A new decoder reads the file again from the same start, one packet at a time. `ReadPosition` keeps the count of the audio passed on, so this audio is not passed on twice. Until the new decoder is past it, the receiver gets an empty block for each packet. Thus "Stop and keep progress" does not wait for the end of the replay.

`AacBatchDeviceTest` compares both ways on each CI emulator that has this decoder (Android 14 and 15). It also passed once on Android 12, 12L and 13. On Android 11 the samples were the same too, but its encoder cannot make the HE-AAC test files. The Android 10 emulator uses an older decoder, so there was nothing to compare.

## MP3 packets in batches

An MP3 packet holds 1152 frames, or 576 at rates below 32 kHz. A batch supplies several packets to the decoder in one input buffer, without extra headers. The decoder decides how the samples come back. Zirmeto keeps the decoder chosen by Android.

| Android | Decoder | Input per buffer | Output |
| --- | --- | --- | --- |
| 8 through 10 | `OMX.google.mp3.decoder` | Up to four packets | A separate buffer for each packet |
| 12 and later | `c2.android.mp3.decoder` | Up to 16 packets | One buffer that `Mp3Batches` cuts back into packets |
| 14 | `c2.sec.mp3.decoder`, from the beginning of a 44.1 kHz mono or stereo file or a 16 kHz mono file | Up to 16 packets | One buffer that `Mp3Batches` cuts back into packets |
| All other combinations | Original selection | One packet | Original reader |

The file must have a LAME tag so `Mp3Gapless` can trim the delay and padding, or have no delay and padding. When Android trims them, each packet keeps its own buffer. A file with delay and padding only in an iTunes comment is one example. `AudioDecoder.Options.batchMp3` turns grouping off for comparisons.

On Android 8 through 10, `OmxPacketReader` stages one packet in a 1441-byte buffer because the extractor cannot always tell its size before a read. Four packets reduce trips to the decoder without changing the order of its output. Each output must have the expected frame count, channel count and sample rate. The decoder rounds its times within a buffer. We accept up to 16 microseconds of rounding and keep the original packet time. The final 529 zeros have no corresponding input packet and keep the decoder's time. At most 64 expected packets may be outstanding.

If the first output after a resume lands too late, the next seek needs a fresh decoder. The older decoder can keep state across a flush. Before handing any samples to the caller, the reader reopens the file at the original seek with one packet per buffer. It then uses the original seek logic. The same single replay applies to unexpected output, a packet that cannot be staged, or a failed packet check. As with AAC, the reader skips any audio already delivered.

Samsung's decoder can drop whole packets after a seek. It gets one packet per buffer on a resume. When reading from the start, every packet must have the time given by the number of input frames so far, rounded down to microseconds. The first output starts at zero. For later packets, subtract the delay of 529 frames rounded to the nearest microsecond from each packet time. For example, at 44.1 kHz the second group of 16 starts at 405,964 µs on Samsung and at 405,963 µs on Google. The final zeros use the frame count. A gap or a disagreement on the first output time of a group triggers the same replay as a wrong length.

- **The check before the decoder.** One kind of damage is dangerous: a frame that switches its window but has the forbidden block type 0. The decoder makes this frame and all later frames of the buffer silent, and the length and the time stay right. Thus nothing in the output shows the loss. `Mp3Batches.inspect` reads the header and the side information of each packet before the decoder gets it. A packet with this damage, another length, another rate or another channel count starts the replay. Do not remove this check.
- **Lengths and times.** The decoder cuts its own delay of 529 frames from the first packet after a start or a flush and adds 529 zeros at the end of the stream. Google's Codec2 decoder calculates the times from the first packet and ignores the times of the later packets. `Mp3Batches` uses the rules of the selected decoder so the reader gets the same times and lengths as with single packets.
- **Buffer size.** The largest frame has 1441 bytes. The app asks for space for four on OMX and 16 on Codec2. If the buffer is smaller, a batch ends early.

The rules for Google's Codec2 decoder come from its source in Android 11 to 16. `Mp3BatchDeviceTest` compares the two ways of reading on CI emulators with Android 8, 10, 14 and 15. It checks which decoder ran and compares samples with and without a LAME tag, at constant and variable bit rates, and after a resume. One-off checks of the Codec2 reader also passed on Android 12, 12L, 13 and 16.

On the Galaxy A15, A16, A55 and S23 with Android 14, all 552 reads of public speech agreed across the phones on samples and end times. These checks included seeks, variable bit rates, damaged packets and both mono and stereo files. On the same phones, grouping the packets of a five-minute mono MP3 at 44.1 kHz cut 11,486 input buffers to 718. The note was ready 25 to 27 seconds sooner on the A15 and A16 and 3 to 6 seconds sooner on the A55 and S23. All 16 jobs across both orders produced the same words, times, speakers and turns. Peak proportional memory rose in six of eight pairs, by up to 128 MiB.

On a Pixel 3a XL with Google's Codec2 decoder, grouping saved about two seconds on that recording. Reader time and total time can change by different amounts because recognition and speaker work overlap the reader. These are measurements of one recording. To check a phone, use `onCodecUse` to identify the decoder and compare both orders with `batchMp3` off and on.

Android 11 keeps the original reader. When a file changed from mono to stereo, two of eight comparisons on its emulator gave different samples. Even the original reader gave two different results for that file. On Android 12 and 14 all eight pairs matched. On Android 11 the channel-change test checks that the decoder still sees one packet per buffer and never replays the file.

## Cohere Transcribe 2 Nano

The JNI bridge in `engine/src/main/cpp/transcribe` links the static
[Zirmeto Inference library](../third_party/zirmeto-inference/README.md)
and [transcribe.cpp](https://github.com/handy-computer/transcribe.cpp) 0.6.0
(`fcdf11ce`, MIT, with ggml 1.1.0) into `libzirmeto_transcribe.so` on arm64-v8a.
`scripts/setup.sh` runs `scripts/fetch-transcribe-source.sh` to verify the
source against `scripts/native-dependencies.json` and apply the app's alignment
patch and the shared CPU patches. The extraction stamp includes all patches.
After a checkout changes those patches, rerun `scripts/fetch-transcribe-source.sh`
to refresh an existing tree. CMake rejects a stale CPU patch set.
Without the source, or on x86_64, Settings shows the model as unavailable.

The shared C API owns the memory-mapped session, decoder thread pool, result
lifetime and cancellation. The Android bridge serializes inference, passes word
texts as UTF-8 bytes and uses up to four threads. Statuses 18 (truncation) and
19 (repetition) carry partial results. The ARMv8-A CPU backend checks ASIMDDP
before using specialized Q4_K and Q5_K dot products. Phones that also support
I8MM use signed matrix multiplication for eligible four-frame tiles, while
single-token decoding keeps the dot products. Older phones use the baseline
kernels. All three paths use the fused NEON first convolution. See the
[paired phone measurements](cohere-performance.md).

`CohereDecoder` remains a `WordDecoder`. The app uses the D-1352
[transcription profiles](transcription-parity.md), Silero VAD v6.3 and
`lid.176.ftz`. With no saved choice, a ready Cohere installation takes
precedence for new jobs. Parakeet Ultra keeps its sherpa-onnx runtime.
Queued jobs retain their model identity.

The installer checks the compressed and decoded hashes before writing the
revision marker. The app checks that marker, the expected path and the exact
size of every regular file when reopening Cohere and Parakeet. This skips
reading the full weights just to start a job. A same-size edit after
installation can go undetected. A standalone decoder still checks its file
against the pin. The detector and speaker models retain their digest checks.

### Android behavior

- The phone passes no language hint. The transcript language comes from the offline `lid.176.ftz` labeler, as on the desktop.
- `scripts/transcribe-nano-only.patch` builds the Cohere Transcribe 2 Nano model family into the JNI library. Including all upstream speech models would add code to every installation. Parakeet, speech detection and speaker labels use their own runtimes. The patch also excludes the alternate model loader for Whisper and Silero files.
- The app's `scripts/transcribe-mixed-script.patch` (D-1483) handles mixed scripts. Upstream groups the CTC alignment by spaces unless the language hint is `zh` or `ja`, so without a hint a Mandarin passage between English words became one "word" of 10 s or more. The patched grouping gives each Han or kana piece its own word, starts a new word at a lettered piece after one, and keeps punctuation with the word before it. A run without Han or kana is grouped as upstream, so English timings do not change. The Cohere job identity names the patch (`align=mixed-script-1`), so raw results cached by the unpatched runtime are not reused. `scripts/cohere-grouping-check.sh <model.gguf> <text>...` builds the patched grouping on the host and prints the word texts it aligns for each text. It needs only the model's tokenizer, cmake and a C++17 compiler. The rows of `core/src/test/resources/asr/cohere-supplementary-han.json` come from it: a supplementary-plane character such as 𠮷 becomes a word of its own, so `CohereWords` judges letters by code point, not by UTF-16 unit.
- On API 29 and later, phone recordings can show provisional words from closed SpeechGate spans. A background worker follows flushed Opus pages and keeps 16 seconds of raw PCM. It leaves the open span for Stop. AAC and external recorder sessions still wait for Stop.
- The worker writes up to 4096 checksummed raw span records of at most 16 KiB each under `work/cohere-segments/`. After each closed span it also saves a checkpoint with the words, the speaker state, the number of spans, and the state of the speech detector and its input filter at the end of the span. If the model kept only part of a span's words, the worker still shows them but saves no checkpoint from that span on, so the final job recognizes the span again. After a pause or at Stop, the app reads on from that sample with that state. The gate itself starts over after each span, so it needs no state. A checkpoint of an earlier version, or of another detector, has no usable state: the app then runs the gate from the start and skips the spans of the checkpoint. The Opus decoder still starts at the first packet, but the 48 kHz filter does not compute the samples that are skipped. For a span after the checkpoint, only a complete result with the same model, runtime, settings, sample count and float PCM digest can replace inference. If the checkpoint no longer fits, for example because the speaker models were installed later, the final job finds the speakers again and still reuses the span records. The final job labels the language and formats the transcript again.
- The model is a separate download from Settings › Transcription (Download on its row) and is never part of the model download consent screen. It brings the Silero VAD detector with it when that is missing.

### Adreno on long Galaxy recordings

Release builds can [run the Nano audio encoder on a Galaxy GPU](../tools/galaxy/README.md)
when the phone is charging, at most slightly warm at the start and has enough memory. This targets
long jobs where recognition can recover the cost of starting a second
process. Recordings with saved CPU segments stay on CPU to reuse that
work. The service runs on the phone and keeps audio in shared memory.
If its driver is missing, untested or stops responding, the app uses the
CPU for the affected segment and the rest of the recording.

## Resumable encoding

The checkpoint does not keep the libopus encoder state, because that state holds absolute pointers into the library. It keeps these items:

- The last two encoded frames.
- The incomplete PCM frame.
- The pending Ogg packet.
- The serial number, the sequence number and the granule clock.

At a restore, the app cuts the file tail that the checkpoint did not commit. The new encoder encodes the two saved frames again and does not keep their packets. Thus its lookahead holds the same audio, and the stream continues on the same clock.

The longer-term encoder state does not come back. Thus the packets after a resume point are not always equal to the packets of an encode without a stop. On the x86_64 API 34 emulator they are different from the first packet after the checkpoint. For this reason, `DeviceSmokeTest#opusCheckpointContinuesIdenticalPacketsAfterClosingTheEncoder` has `@Ignore`. `DeviceSmokeTest#opusCheckpointContinuesTheSameStreamAfterClosingTheEncoder` tests what a resume gives:

- Valid framing.
- Equal packets up to the checkpoint.
- The same packet count, granule clock and duration.
- Decoded audio within 1 % of the signal power of the encode without a stop (measured: 0.2 %).

## Source bundle

Each release attaches `zirmeto-native-sources.tar`. It holds the pinned archives in `sources/`. It also holds these files at their repository paths:

- `scripts/native-dependencies.json` and the JNI patch.
- The AAR and libopus build scripts.
- The Arm64 OpenCL worker sources and scripts. With the NDK, CMake and Ninja available, run
  `bash tools/galaxy/prepare-adreno.sh` from the extracted archive to build it offline.
  Only the phone supplies the OpenCL driver.
- The JNI wrapper with its CMake files.
- This file and the notice index.

Run `python3 scripts/package-native-sources.py` to make the bundle again. Downloads and archives stay in directories that git ignores.

Release builds are the only builds that collect the bundle. So that a pinned URL that stops answering fails before a release build, `native.yml` runs `python3 scripts/package-native-sources.py --check-urls` on every change to the pins and each week. That mode sends one HEAD request per entry and downloads nothing.
