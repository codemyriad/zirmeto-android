# Tensor G5 Android instrumentation

Test only with the private, precompiled G5 pack. Use the Android arm64
libraries and C SDK from the LiteRT 2.5.0 archive. Set ANDROID_NDK_HOME
to NDK 28.2.13676358. Run from the Android checkout on Linux x86-64.

1. Check out [the matching probe](https://github.com/codemyriad/zirmeto-inference/tree/b756645d4dc56600aa0a5590ab5e40382d33f4ac/tools/tensor).
2. Run `bash tools/pixel-encoder/prepare.sh /path/to/tools/tensor /path/to/extracted-litert`.
3. Build both debug and test APKs with `-PpixelEncoderProbe` and install
   them with adb. The flag enables extracted native libraries so LiteRT
   can locate its dispatch library. Leave it off for distribution.
4. Stage the precompiled files and run the test below. Keep all weights
   out of Git and APKs. The instrumented test checks every SHA-256 against
   the fixture manifest before native loading.

```sh
set -eo pipefail
app=io.codemyriad.zirmeto.debug
tar -C "$PACK" -cf - pre.tflite {0..23}.tflite final.tflite |
  adb -s "$SERIAL" shell -T "run-as $app sh -c 'mkdir -p cache/speech-bench/g5 && cd cache/speech-bench/g5 && tar xf -'"
adb -s "$SERIAL" shell am instrument -w -r \
  -e class io.codemyriad.zirmeto.PixelEncoderTest \
  "$app.test/io.codemyriad.zirmeto.ZirmetoTestRunner"
```

The timing row contains setup followed by nine encoder calls in microseconds.
It requires full NPU delegation and exact agreement with every captured
projection. The pack cannot handle arbitrary lengths or word timing.

## Use Tensor G5 for real debug app transcriptions

The separate `-PpixelApp` option builds the Android recognizer with the
192-frame compact encoder and word boundary graphs for Pixel 10 and
Pixel 10 Pro device tests. A full input covers the longest speech span
in the app, so a shorter graph saves work without splitting a phrase.
The app uses the normal installed GGUF and diarizer. It keeps speech
windows below three seconds on CPU and puts the mixed engine's
segment cache in a separate directory. A missing pack uses CPU. The normal
debug and release APKs contain no LiteRT plugin or model pack.

The debug app can start recognizing the next speech segment while the
CPU assigns speakers to the current one. This requires a completed TPU
encode, normal temperature, enough memory and battery saver off. It
keeps at most one extra segment in flight. All speaker labels, progress
and checkpoints stay in recording order. Live capture runs in sequence.
A pause or failure drains the worker before closing the decoder.

Use lab devices with a working Tensor compiler. On Pixel 10, Android 17
build `CP2A.260605.012` completed all 26 stages. On `CP3A.260905.009`,
compilation succeeded but LiteRT could not load `subgraph_0_fn`. The app
finished on CPU. Some Android 16 factory images rejected compilation on
Pixel 10 and Pixel 10 Pro. A successful timing run must show
`Tensor G5 encoder completed` and use a fresh recording with no saved
recognition results.

[LiteRT compilation caching](https://developers.google.com/edge/litert/next/npu)
depends on the Android build fingerprint. This debug app loads compiled
stages directly. It checks the build before using the pack or its cached
transcripts. After an OS change, or with a pack that lacks the build mark,
the app uses CPU. Repeat step 2 in a fresh directory on the updated phone.
Do not reuse the previous compiler cache.

1. Run the normal project setup. Set `ANDROID_NDK_HOME` to NDK 28.2.13676358,
   `SDK` to the extracted LiteRT 2.5.0 directory and `SERIAL` to the Pixel.
   Build and install the app and instrumentation alongside the release app.

   ```bash
   tools/pixel-encoder/prepare-app.sh "$SDK"
   scripts/heavy-lock.sh ./gradlew -PpixelApp :app:assembleDebug :app:assembleDebugAndroidTest
   adb -s "$SERIAL" install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
   adb -s "$SERIAL" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
   ```

2. Use the [graph preparation steps](#prepare-the-meeting-graphs)
   to generate the masked 192-frame graphs for the pinned GGUF (`MEETING_WINDOWS`). With the
   extracted SDK, `mobile/bin/transcribe-cli`, CLI `libpixel.so` and
   `graphs/` in a scratch directory, compile once on the same device.
   Set `ANDROID_REPO` to this checkout and `TC` to the CLI source tree.
   Close the debug app when staging. A pack from a different graph size
   cannot be reused. The app keeps packs and cached transcripts for the
   192-frame encoder separate from other configurations. Finish any
   recordings and close the debug app before staging. The installer refuses
   to replace graphs while the app process is running. It needs room for
   the current and incoming packs until the new one is verified.

   ```bash
   set -eu
   phone() { adb -s "$SERIAL" "$@"; }
   dir=$(phone shell mktemp -d /data/local/tmp/zi-cohere.XXXXXX)
   [[ $dir =~ ^/data/local/tmp/zi-cohere\.[[:alnum:]]{6}$ ]]
   trap 'phone shell rm -rf "$dir"' EXIT
   phone push "$GGUF" "$dir/nano.gguf"
   phone push mobile/bin/transcribe-cli libpixel.so "$TC/samples/jfk.wav" \
     graphs/{pre,{0..23},boundary}.tflite android_arm64/{libLiteRt.so,libLiteRtCompilerPlugin_google_tensor.so,libLiteRtDispatch_GoogleTensor.so} "$dir/"
   phone shell "cd $dir && chmod +x transcribe-cli && [ ! -e compile-build ] && \
     getprop ro.build.fingerprint > compile-build && \
     LD_LIBRARY_PATH=$dir ZIRMETO_PIXEL_ENCODER=$dir \
     ZIRMETO_COMPACT=1 ZIRMETO_MEETING_WINDOW=1 ./transcribe-cli --timestamps word --threads 4 -m nano.gguf jfk.wav"
   "$ANDROID_REPO/tools/pixel-encoder/stage-app.sh" "$SERIAL" "$dir"
   ```

3. Start the debug app and transcribe a meeting. Check
   `adb -s "$SERIAL" logcat -s ZirmetoPixel:I` for a completed encoder.
   The compiled pack lives in the debug app's private no-backup directory.
   Each pack has a directory named for the SHA-256 digest of its list of
   checksums for the build mark and the 26 stages. The app only reuses
   saved recognition results from that pack. The activation marker selects
   the complete directory in one rename. To switch back to CPU, remove the
   marker and restart the app.

   ```bash
   adb -s "$SERIAL" shell run-as io.codemyriad.zirmeto.debug rm -f no_backup/tensor-g5-192/ready
   ```

The [meeting test](../../scripts/meeting-inference.sh) exercises recognition,
speaker labels and checkpoint creation on two five-minute public AMI excerpts.
Pass `-e compareWindows true` to the same instrumentation test to save
per-window sample counts and decode milliseconds, plus the test transcripts
in the debug app's private `cache/speech-bench` directory. Only use this
diagnostic on public fixtures.

## Prepare the meeting graphs

Use an empty Linux x86-64 scratch directory, Python 3.11 in a virtual
environment, CMake, Ninja, ffmpeg, adb and the NDK above. Extract
`android_arm64` and `litert_cc_sdk` from the
[LiteRT 2.5.0 archive](https://storage.googleapis.com/litert/binaries/2.5.0/litert_prebuilts.zip)
there. Use a disposable transcribe.cpp source tree at
`fcdf11ce393741db1bf7a84c9d3b6d74c6684866` for `TC`. The patches below
change that copy. Set `GGUF` to the pinned Nano file, `ANDROID_REPO`
to this checkout and `MEETING_WINDOWS` to the public AMI fixture
directory described above. Keep the model files and all output outside
the checkout. Logs include transcripts.

```bash
TOOLS="$ANDROID_REPO/third_party/zirmeto-inference/tools/tensor"
python -m pip install ai-edge-litert==2.5.0 gguf==0.19.0 numpy==2.4.6 flatbuffers==26.12.11
patch --fuzz=0 -p1 -d "$TC" < "$TOOLS/../../patches/ctc.patch"
patch --fuzz=0 -p1 -d "$TC" < "$TOOLS/pixel.patch"
python "$TOOLS/test_masks.py" "$GGUF"
python "$TOOLS/test_boundary.py" "$GGUF"
MEETING_WINDOWS="$MEETING_WINDOWS" bash "$TOOLS/benchmark.sh" "$SERIAL" "$TC" "$GGUF"
```

The script uses at least one minute of each meeting, starting at minute
three. Supply `EN2001a.pcm` and `ES2002a.pcm` as 16 kHz mono signed
little-endian PCM16. It builds the CLI and the plugin and generates
`graphs/`. It removes its temporary device directory. Continue with
staging on the same handset.
