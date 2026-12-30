# Test fixtures

The `audio/` directory holds a short Italian speech clip. The device tests, the `:data` unit tests and some `:app` unit tests read this clip. No file in this directory comes from a real user. The directory has no voiceprints and no private recordings.

## audio/

`fleurs-it-short.{wav,m4a,mp3,opus,flac}` is one recording from the Italian dev split of Google FLEURS (file `10017639081645832204.wav`, dataset revision `70bb2e84b976b7e960aa89f1c648e09c59f894dd`), with the license [CC-BY-4.0](https://creativecommons.org/licenses/by/4.0/). Attribution: Google FLEURS contributors. `fleurs-it-short.json` records the source, the reference text, the licence, the conversion and the SHA-256 of each file. The WAV is 16 kHz mono PCM. The other four files are ffmpeg encodes of the WAV. We did not cut or edit the recording.

Two more MP3 files have other kinds of frames for `Mp3BatchDeviceTest`. They are cut from the same WAV, with the same license and attribution. `fleurs-it-short.320k.mp3` is the first 2 s in 44.1 kHz stereo at 320 kbit/s, and its second channel is quieter and 10 ms later. `fleurs-it-short.vbr.mp3` is the first 4 s in 44.1 kHz mono at a variable bit rate.

`app/build.gradle.kts` adds this directory to the androidTest assets. Thus, a test opens `fleurs-it-short.wav` and the other files by name. The `:data` unit tests (Robolectric) also read these files, through the `zirmeto.fixtures` property that `data/build.gradle.kts` sets. The `:app` unit tests `AppGraphTest`, `ProcessingCoordinatorTest` and `ProcessingServiceTest` read them in the same way, and `app/build.gradle.kts` sets the same property. These tests use the length of the WAV: 253,440 frames (15.84 s). The two builds declare the files as test inputs. Thus, if you make the files again, Gradle runs these tests again. `scripts/fetch-smoke-audio.py` makes the files again from the pinned revision. This script needs ffmpeg. The output of ffmpeg can change between versions. Before you commit new files, examine the diff.

`dc-quiet-jfk-v1.wav` is the shared D26.1 vector of the Zirmeto apps (coordination `ux-draft/dc/README.md`): John F. Kennedy's inaugural address, the same JFK clip that whisper.cpp and the desktop's D11 pipeline test use (gocassini `tests/whistle/pipeline/pipeline-input-48k.wav`, SHA-256 `b7062e41…3963`). The recording is a work of the US federal government and is in the public domain. The vector scales it to a quiet level with a DC offset of −2060, as `y = ((x + 64) >> 7) − 2060`. It is 48 kHz mono PCM16, SHA-256 `071f0512…5efda`. It is copied byte for byte from the coordination repository, not made again, because WAV headers differ between writers. The `@NeedsModels` device test `aDcOffsetNoLongerChangesWhatTheDetectorFinds` reads it and rebuilds the control by adding the offset back: with the high-passed input the speech detector finds the same speech in both, and without it the offset changes what it finds.

`.gitignore` ignores all other files in `audio/`. Thus, a recording that you copy into `audio/` does not go into a commit.

Four other sets of clips are not in the repository:

- The long clip of the background device tests and of `scripts/device-kill-resume.sh`. `scripts/make-long-clip.sh` makes it on the host with ffmpeg: the FLEURS WAV 20 times in a row, 316.8 s of 16 kHz mono PCM. The script writes it to `app/src/androidTest/assets/generated/fleurs-it-x20.wav`, which `.gitignore` ignores. `scripts/device-smoke.sh` runs the script before it builds the test APK. If the source WAV changes, the script makes the clip again.
- The clips of the acceptance walk. `scripts/acceptance-audio.sh` makes them on the host with ffmpeg: the FLEURS WAV 2, 3, 8 and 23 times in a row, as `app/src/androidTest/assets/generated/acceptance-x<N>.wav`. Each note of the walk has a different clip, so that no import is a copy of another note. `.gitignore` ignores these files.
- The YouTube excerpts from `tools/fetch-youtube-audio.sh`. The script writes them to `app/src/androidTest/assets/`, which `.gitignore` ignores.
- The private meeting clips for `VoiceprintCalibrationTest`. You put them in `tools/private-fixtures/meetings/`, which `.gitignore` ignores. When the clips are in this directory, the build adds them to the `:bench` APK.

## Other test data

- The `:core` tests use the published conformance vectors for the portable `.opus` format. These vectors come from the `third_party/zirmeto-format` submodule.
- `core/src/test/resources/checkpoint/golden-v1/` holds one `checkpoint.json` and its `names.json`. A 0.1.0 job wrote these two files on an emulator. `CheckpointGoldenTest` uses them to test the codec (the code that reads and writes the checkpoint format).

The 0.2 storage layer does not read app data from 0.0.x or 0.1.0. Thus, there are no captured app-data trees (copies of an old `files/` directory). The golden checkpoint is the only test data that a 0.1.0 job wrote. It stays on purpose, because 0.2 still reads and writes `checkpoint.json` version 1 (`docs/architecture.md`, section 3.5).
