# Zirmeto for Android

Zirmeto records audio and makes the transcript on your phone. It labels the speakers and can remember the voices of the people that you name. It keeps the audio and the timed words together in one `.opus` file. Any audio player plays this file, and other Zirmeto software reads the transcript in it.

You can record, save and play audio offline on a fresh install. One user-initiated setup downloads Cohere Transcribe 2 Nano, speaker separation (Nemotron) and saved-voice recognition (CAM++) together from `dist.gocassini.com` (~390 MB total for all three) and reuses the verified weights across app updates. Settings › Transcription also lets you download [Parakeet Ultra](https://huggingface.co/moondream/parakeet-ultra) by Moondream, a further-trained NVIDIA Parakeet TDT 0.6B v3 for 25 European languages.

**[Download the latest release](https://github.com/codemyriad/zirmeto-android/releases/latest)** · [Changelog](CHANGELOG.md)

## Privacy

Zirmeto does all speech recognition and speaker analysis on the phone. It does not upload audio, transcripts or voiceprints. It has no accounts, no analytics and no advertising. The app uses the network only to download the models, and only after you agree. Voiceprints stay in the private storage of the app. Android can copy notes, the catalogue and saved voices in two ways, which you can turn off in Settings: encrypted cloud backup (Google or Seedvault, on by default) and, on Android 9 or later, direct device-to-device transfer to a new phone (on by default). Zirmeto itself uploads nothing, and downloaded models and unfinished work are never copied. Zirmeto never writes a voiceprint into a document or an export. [`PRIVACY.md`](PRIVACY.md) gives the full privacy policy.

## Requirements

- Android 8.0 (API 26) or later, on a 64-bit ARM phone (`arm64-v8a`). The APK also has `x86_64` for emulators.
- The optional Parakeet, speaker and voice models need about 1.3 GB free while installing and about 0.8 GB afterwards. Their total download is about 530 MB.
- 4 GB of RAM is a good start. This is not a tested minimum.

## Screenshots

These screenshots are the phone goldens of the `:ui` screenshot tests ([`docs/development.md`](docs/development.md#screenshot-tests)). CI compares them with the current screens on every change, so they show the current design. They use test data and test names.

| | Notes | Read and listen | Transcribing | Name a speaker | Settings |
|---|---|---|---|---|---|
| Light | <img src="ui/src/test/screenshots/light/00-library.png" width="150" alt="Notes, light theme"> | <img src="ui/src/test/screenshots/light/03-read-and-listen.png" width="150" alt="Read and listen, light theme"> | <img src="ui/src/test/screenshots/light/02-transcribing.png" width="150" alt="Transcribing, light theme"> | <img src="ui/src/test/screenshots/light/04-name-a-speaker.png" width="150" alt="Name a speaker, light theme"> | <img src="ui/src/test/screenshots/light/08-settings.png" width="150" alt="Settings, light theme"> |
| Dark | <img src="ui/src/test/screenshots/dark/00-library.png" width="150" alt="Notes, dark theme"> | <img src="ui/src/test/screenshots/dark/03-read-and-listen.png" width="150" alt="Read and listen, dark theme"> | <img src="ui/src/test/screenshots/dark/02-transcribing.png" width="150" alt="Transcribing, dark theme"> | <img src="ui/src/test/screenshots/dark/04-name-a-speaker.png" width="150" alt="Name a speaker, dark theme"> | <img src="ui/src/test/screenshots/dark/08-settings.png" width="150" alt="Settings, dark theme"> |

## Build

```sh
git clone --recurse-submodules https://github.com/codemyriad/zirmeto-android zirmeto-android
cd zirmeto-android
./scripts/setup.sh
./gradlew :app:assembleDebug
```

The build needs JDK 17 and the Android SDK. [`CONTRIBUTING.md`](CONTRIBUTING.md) gives the tools, the tests and the rules for a change.

## Modules

```
:core       Pure Kotlin/JVM. The verbatim engine plus pure app rules (statuses, search,
            trash arithmetic, exports, speaker stats, model plan), the semantic search
            recipe, the recorder protocol and the local LLM summary harness.
:app-logic  Pure Kotlin/JVM app policies (leaf state, import tracking, model-install
            ownership and sequencing).
:data       Android library. Room catalogue, DataStore settings, file repositories.
:engine     Android library. Native wrappers (sherpa-onnx, transcribe.cpp, libzirmeto_opus),
            MediaCodec decoder, microphone capture, TranscriptionJob, ProgressTracker.
:ui         Android library. Compose design system and stateless screens.
:app        Android application. AppGraph, ViewModels, navigation, services, notifications.
:bench      Experiments and calibration on a device (com.android.test). Never in CI.
:baselineprofile  Generates the Baseline Profile of :app on a device. Never in CI.

app -> ui
app -> app-logic -> core
data, engine -> app-logic
app -> data -> core
app -> engine -> core
bench, baselineprofile -(instrument)-> app
```

`tools/` holds host programs that Gradle does not build.

## Documentation

- [`CONTRIBUTING.md`](CONTRIBUTING.md): build, tests, style and pull requests. Coding agents also read [`AGENTS.md`](AGENTS.md).
- [`docs/README.md`](docs/README.md): the index of every document, with the guides, the reference, the design specifications and the dated records.
- [`docs/development.md`](docs/development.md): worktrees, test tiers, device scripts and the pre-release gate.
- [`docs/architecture.md`](docs/architecture.md): modules, storage, background work and the build.
- [`docs/data-formats.md`](docs/data-formats.md): storage layout, the portable document, exports and the differences from gocassini.
- [`docs/native-runtime.md`](docs/native-runtime.md): the sherpa-onnx AAR and libopus.
- [`docs/semantic-search.md`](docs/semantic-search.md) and [`docs/local-llm.md`](docs/local-llm.md): semantic passage search and the local LLM tiers, summary and titles.
- [`docs/release.md`](docs/release.md): tags, signing and the F-Droid draft.
- [`scripts/README.md`](scripts/README.md): the helper scripts, grouped by task.
- [`SECURITY.md`](SECURITY.md), [`PRIVACY.md`](PRIVACY.md), [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md) and [`CHANGELOG.md`](CHANGELOG.md).

The [zirmeto-format](https://github.com/codemyriad/zirmeto-format) repository gives the specification of the portable format. The desktop pipeline and the web viewer are in [gocassini](https://github.com/codemyriad/gocassini).

## License

Zirmeto for Android is free software under the [GPLv3](LICENSE). [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) gives the licenses and sources of the dependencies and the models. We developed Zirmeto with AI coding assistance.
