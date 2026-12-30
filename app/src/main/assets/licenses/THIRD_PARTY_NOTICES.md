# Licenses and sources

Zirmeto Android is licensed under [GNU GPLv3](LICENSE). Copyright © 2026 Codemyriad OÜ and contributors. Source and build instructions are available in this repository; each release tag identifies its app source. The APK includes full license texts in `assets/licenses/`, including the app license.

## Native Android runtime

The APK contains a sherpa-onnx 1.13.7 AAR that Zirmeto builds. The AAR is the [upstream release](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v1.13.7) plus Sortformer speaker diarization for Nemotron-3-Diarization, the NeMo-reference Parakeet frontend and Parakeet Ultra decoding, from the [Zirmeto fork](https://github.com/codemyriad/sherpa-onnx/tree/v1.13.7-cassini-parakeet-ultra-v1) at commit `0c2ee3f3`, with the Android patch `scripts/streaming-diarization.patch` (the Sortformer Kotlin binding and the streaming API). The AAR comes from one of two sources:

- `scripts/build-native-aar.sh` builds it from the pinned source plus `scripts/streaming-diarization.patch`.
- `scripts/fetch-native-aar.sh` downloads it from the shared Zirmeto runtime release [`v1.13.7-cassini-mobile.1`](https://github.com/codemyriad/sherpa-onnx/releases/tag/v1.13.7-cassini-mobile.1) of the fork, which also holds the iOS build and `CASSINI-SHA256SUMS`.

The `sherpa-onnx-aar` entry of `scripts/native-dependencies.json` pins the SHA-256 of the AAR. The AAR also contains text-to-speech components that Zirmeto does not use, including eSpeak NG under GPLv3. Zirmeto uses only speech recognition and speaker diarization.

| Component | Pinned version | License |
| --- | --- | --- |
| [sherpa-onnx](https://github.com/codemyriad/sherpa-onnx/tree/v1.13.7-cassini-parakeet-ultra-v1) | 1.13.7, the Zirmeto fork at `0c2ee3f3` (Sortformer diarization, the NeMo Parakeet frontend, Parakeet Ultra) | Apache-2.0 |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime/tree/v1.27.1) | 1.27.1 | MIT, with upstream third-party notices |
| [Eigen](https://gitlab.com/libeigen/eigen/-/tree/5.0.1) | 5.0.1 | MPL-2.0, with component notices |
| [nlohmann JSON](https://github.com/nlohmann/json/tree/v3.12.0) | 3.12.0 | MIT |
| [kaldi-decoder](https://github.com/k2-fsa/kaldi-decoder/tree/v0.3.0) | 0.3.0 | Apache-2.0 |
| [kaldi-native-fbank](https://github.com/csukuangfj/kaldi-native-fbank/tree/v1.22.3) | 1.22.3 | Apache-2.0 |
| [OpenFst](https://github.com/csukuangfj/openfst/tree/v1.8.5-2026-07-09) | 1.8.5-2026-07-09 | Apache-2.0 |
| [SentencePiece](https://github.com/google/sentencepiece/tree/v0.2.1) | 0.2.1 | Apache-2.0, bundled protobuf-lite (BSD) |
| [simple-sentencepiece](https://github.com/pkufool/simple-sentencepiece/tree/v0.7) | 0.7 | Apache-2.0 |
| [hclust-cpp](https://github.com/csukuangfj/hclust-cpp/tree/2026-02-25) | 2026-02-25 | BSD-2-Clause |
| [piper-phonemize](https://github.com/csukuangfj/piper-phonemize/tree/f3ff95afc03640bc1399e113e83361192a2fafb4) | f3ff95afc03640bc1399e113e83361192a2fafb4 | MIT, including uni-algo notices |
| [eSpeak NG](https://github.com/csukuangfj/espeak-ng/tree/ed530aa113046142eb5115cf2fc9157854d0ffe1) | ed530aa113046142eb5115cf2fc9157854d0ffe1 | GPL-3.0, with Apache/BSD/Unicode component notices |

The APK also bundles [zstd-jni](https://central.sonatype.com/artifact/com.github.luben/zstd-jni/1.5.7-26) 1.5.7-26 (BSD-2-Clause, including Zstandard under BSD-3-Clause) from Maven Central, to decompress the speaker model download.

The streaming encoder (`libzirmeto_opus.so`) and the decoder of the app’s own recordings and of imported mono Ogg Opus files (`libzirmeto_opus_decoder.so`, a fixed-point build) bundle unmodified [libopus 1.5.2](https://github.com/xiph/opus/tree/v1.5.2), under its BSD license. Zirmeto’s JNI wrapper and its CMake build files are included in the corresponding source archive.

The APK bundles [transcribe.cpp 0.6.0](https://github.com/handy-computer/transcribe.cpp/tree/fcdf11ce393741db1bf7a84c9d3b6d74c6684866) (commit `fcdf11ce`, MIT), with the ggml 1.1.0 (MIT), miniz (MIT) and Silero VAD (MIT) code that it contains, as `libzirmeto_transcribe.so`, the runtime of the downloaded Cohere Transcribe 2 Nano model. `scripts/fetch-transcribe-source.sh` fetches the source that the `transcribe.cpp` entry of `scripts/native-dependencies.json` pins. It applies the shared CPU and cancellation patches in `third_party/zirmeto-inference` and `scripts/transcribe-mixed-script.patch`, to `src/arch/cohere_v2/text.cpp`: the word grouping of mixed English and Chinese or Japanese speech. Zirmeto’s JNI wrapper and its CMake build files are in `engine/src/main/cpp/transcribe/`. Its licence texts are under `licenses/transcribe.cpp/`.

The Arm64 distribution also includes the same Nano runtime in a separate worker, `libzirmeto_opencl.so`. On supported Galaxy phones the worker uses the phone's OpenCL driver to process speech. The build uses Khronos [OpenCL-Headers](https://github.com/KhronosGroup/OpenCL-Headers/tree/v2025.07.22) and [OpenCL-ICD-Loader](https://github.com/KhronosGroup/OpenCL-ICD-Loader/tree/v2025.07.22), both v2025.07.22 under the Apache License 2.0. Their source archives are included in the corresponding source package. The driver and the build machine's loader stay out of the app.

Full texts and copyright notices are checked in under [app assets](app/src/main/assets/licenses/). The release’s `zirmeto-native-sources.tar` contains these pinned source archives, including native build files. [The source manifest](scripts/native-dependencies.json) provides archive URLs and SHA-256 hashes; [native build notes](docs/native-runtime.md) describe the upstream build. Apart from the sherpa-onnx diarization changes, the Parakeet frontend of upstream PR #4024 and the transcribe.cpp word grouping patch, dependency code is unmodified by Zirmeto.

## Android and Kotlin libraries

The APK contains these libraries from Maven Central and the Google Maven repository. Their authors publish them under the Apache License 2.0. The full text of this license is in `assets/licenses/sherpa-onnx/LICENSE` in the APK.

| Library | Version |
| --- | --- |
| [AndroidX](https://developer.android.com/jetpack/androidx) Core, AppCompat, Activity, Lifecycle and Annotation | Core 1.19.1, AppCompat 1.8.0, Activity Compose 1.13.0, Lifecycle 2.11.0, Annotation 1.11.0 |
| [Room](https://developer.android.com/jetpack/androidx/releases/room) | 2.8.5 |
| [DataStore](https://developer.android.com/jetpack/androidx/releases/datastore) Preferences | 1.2.1 |
| [Navigation 3](https://developer.android.com/jetpack/androidx/releases/navigation3) | 1.2.0 |
| [Media3](https://developer.android.com/jetpack/androidx/releases/media3) ExoPlayer and Session (with Common, Container, Database, DataSource, Decoder and Extractor), the player and its lock-screen controls | 1.11.1 |
| [AndroidX Media](https://developer.android.com/jetpack/androidx/releases/media), a dependency of Media3 Session | 1.7.0 |
| [Jetpack Compose](https://developer.android.com/jetpack/androidx/releases/compose) UI, Foundation and Material 3 | Compose BOM 2026.12.00 |
| [Kotlin standard library](https://github.com/JetBrains/kotlin) | 2.4.21 |
| [kotlinx-coroutines](https://github.com/Kotlin/kotlinx.coroutines) | 1.11.0 |
| [kotlinx-serialization](https://github.com/Kotlin/kotlinx.serialization) | 1.13.0 |
| [kotlinx-collections-immutable](https://github.com/Kotlin/kotlinx.collections.immutable) | 0.5.2 |
| [Okio](https://github.com/square/okio), a dependency of DataStore | 3.9.1 |
| AndroidX Arch Core, Autofill, Collection, Concurrent Futures, CursorAdapter, CustomView, DrawerLayout, Emoji2, Fragment, Graphics, Interpolator, Loader, NavigationEvent, ProfileInstaller, ResourceInspection, SavedState, SQLite, Startup, Tracing, VectorDrawable, VersionedParcelable, ViewPager and WindowManager, dependencies of the libraries above | The versions that these libraries ask for |
| [Guava](https://github.com/google/guava) (Android flavor) and its failureaccess, dependencies of Media3; they replace the Guava ListenableFuture stub that AndroidX asks for | 33.3.1-android, failureaccess 1.0.2 |
| [JetBrains Java Annotations](https://github.com/JetBrains/java-annotations), a dependency of the Kotlin standard library | 23.0.0 |
| [JSpecify](https://github.com/jspecify/jspecify) annotations, a dependency of AndroidX | 1.0.0 |

`gradle/libs.versions.toml` pins these versions. The libraries are unmodified.

DataStore Preferences also contains `datastore-preferences-external-protobuf` 1.2.1, a copy of [Protocol Buffers](https://github.com/protocolbuffers/protobuf) for Java with its package names changed by the AndroidX authors. Its license is BSD-3-Clause: Copyright 2008 Google Inc. All rights reserved. The full text of this license is in `assets/licenses/protobuf/LICENSE` in the APK.

## Typography

Zirmeto uses the Android system font. No font files are bundled in the APK.

## Downloaded models and local test fixtures

Zirmeto downloads every model from its model host, `dist.gocassini.com`, after the user agrees. The models are not in the APK. Each model file on the host is compressed with seekable Zstandard; the decompressed files are the files listed below, byte for byte. The host publishes the notices of all its models in [NOTICE.txt](https://dist.gocassini.com/NOTICE.txt). The APK has a copy of that file (`licenses/model-distribution/NOTICE.txt`), and the Licenses screen shows it under "Model notices". `ModelCatalog.kt` pins each model by its identifier on the host and the SHA-256 of its source, and pins the sizes and hashes of each file.

The speech recognition model is [Parakeet Ultra](https://huggingface.co/moondream/parakeet-ultra) by Moondream (revision `73175eb7`), under CC-BY-4.0. Moondream made it by further training of [NVIDIA Parakeet TDT 0.6B v3](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3), also CC-BY-4.0. Zirmeto downloads the INT8 ONNX export for sherpa-onnx that Zirmeto made and publishes on its model host (`parakeet-ultra-0.6b-int8-v2`), under CC-BY-4.0. The export maps the weights of Ultra onto the NeMo checkpoint layout of v3 and exports only the transducer with the sherpa-onnx script of v3; the preprocessor, the tokenizer and `tokens.txt` are those of v3. The encoder, decoder and joiner are quantized to INT8 with onnxruntime dynamic quantization. Zirmeto runs on-device inference with this model, and does not change it. The license text is at https://creativecommons.org/licenses/by/4.0/.

Zirmeto 0.3.0 used the INT8 conversion of Parakeet Ultra that tpmaerk publishes in [tpmaerk/parakeet-ultra-sherpa-onnx-int8](https://huggingface.co/tpmaerk/parakeet-ultra-sherpa-onnx-int8) (CC-BY-4.0). Zirmeto 0.2.0 and earlier used [NVIDIA Parakeet TDT 0.6B v3](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3) (CC-BY-4.0) directly, in the INT8 ONNX conversion that the sherpa-onnx maintainer publishes. The documents that these versions made name that model in their provenance.

The optional Semantic search download uses the Apache-2.0 [EmbeddingGemma 2 text export](https://huggingface.co/onnx-community/embeddinggemma-2-ONNX/tree/daa72c51). Zirmeto downloads the int8 ONNX graph, its external weights and its tokenizer from the model host. Inference runs on the phone.

[Qwen3.5-0.8B](https://huggingface.co/Qwen/Qwen3.5-0.8B) by the Qwen team, Alibaba Cloud, is an optional model for meeting titles under Apache-2.0. Zirmeto downloads it only when you push "Download" on its row in Settings › Transcription. The file is the text-only Q4_K_M GGUF of [unsloth/Qwen3.5-0.8B-GGUF](https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF) (revision `6ab46149`), which the model host serves as `qwen3.5-0.8b-q4_k_m` (520 MB to download, 533 MB installed). Zirmeto runs on-device inference with it through llama.cpp and does not change it. The license text is at https://www.apache.org/licenses/LICENSE-2.0.

[Cohere Transcribe 2 Nano](https://huggingface.co/CohereLabs/cohere-transcribe-2.0-nano) by Cohere Labs (revision `5c711e69`) is downloaded under Apache-2.0 only after user consent and kept across app updates. The APK includes the license and conversion notices in `licenses/model-distribution/NOTICE.txt`. The file is the Q4_K_M GGUF of [handy-computer/cohere-transcribe-2.0-nano-gguf](https://huggingface.co/handy-computer/cohere-transcribe-2.0-nano-gguf) (revision `e964315c`, Apache-2.0), which the model host serves as `cohere-transcribe-2-nano-q4km-v1` (about 298 MB to download, 335 MB installed). Zirmeto runs on-device inference with it through transcribe.cpp and does not change it. The license text is at https://www.apache.org/licenses/LICENSE-2.0.

[fastText `lid.176.ftz`](https://fasttext.cc/docs/en/language-identification.html) by Facebook AI Research (SHA-256 `8f3472cfe8738a7b6099e8e999c3cbfae0dcd15696aac7d7738a8039db603e83`) is bundled unmodified for offline final-text language labeling of Cohere transcripts, under [CC BY-SA 3.0](https://creativecommons.org/licenses/by-sa/3.0/). The license and attribution notice are in `assets/licenses/fasttext/` in the APK.

[Silero VAD](https://github.com/snakers4/silero-vad) is MIT-licensed. Its ONNX model (`silero_vad.onnx` v6.3, 2.2 MB) is the file of `snakers4/silero-vad` at revision 63d4a2a7bfce8cd9bb39ed8fa0afcb5236d73e01, which the model host serves as `silero-vad-6.3`. Earlier versions used the 630 KB v4 file of the sherpa-onnx `asr-models` release.

[NVIDIA Nemotron-3-Diarization](https://huggingface.co/nvidia/Nemotron-3-Diarization) is the optional speaker-identification model, under the [OpenMDW License Agreement 1.1](https://openmdw.ai/license/1-1/). Zirmeto exported it to INT8 ONNX (interface v2) for sherpa-onnx with the sherpa-onnx export script (about 62 MiB to download). The source revision is pinned in `ModelCatalog.kt`; the license text is included in the APK. Speaker labels are anonymous estimates.

[3D-Speaker CAM++](https://github.com/modelscope/3D-Speaker) (`3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx`, Apache-2.0) computes voiceprints for naming speakers. It is the file of the [sherpa-onnx release](https://github.com/k2-fsa/sherpa-onnx/releases/tag/speaker-recongition-models) (about 26 MiB to download).

[Google FLEURS](https://huggingface.co/datasets/google/fleurs) is CC-BY-4.0 (attribution: Google FLEURS contributors). One Italian FLEURS clip, at a pinned dataset revision, is committed in the repository under `fixtures/audio/` (WAV, M4A, MP3 and Opus encodings) and its samples and recognised words are reused in the golden checkpoint under `core/src/test/resources/checkpoint/`; `fixtures/README.md` and `fixtures/audio/fleurs-it-short.json` give its source, attribution, reference text and changes. It is packaged only in the device test APK, not in the app APK. The historical device notes in `docs/notes/` used an excerpt of [il Pericolo Invisibile](https://www.youtube.com/watch?v=UmZwQf5TV3c) by Dario Bressanini. `tools/fetch-youtube-audio.sh` fetches that audio locally. The repository and the APK do not contain it.

JUnit, AndroidX Test, Robolectric, Roborazzi, Turbine, the Compose test libraries and the JVM JSON library are test dependencies. The app APK does not contain them.


The local summary runtime uses [llama.cpp](https://github.com/ggml-org/llama.cpp/tree/0da2b846c5ab3a009f8ee022e065c95a3c4f4ac4) and ggml (MIT). The APK includes the licence in licenses/llama.cpp.txt. Model weights are separate.
