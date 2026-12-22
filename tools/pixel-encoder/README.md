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
384-frame compact encoder and word boundary graphs. This is for Pixel 10
Pro device testing. It uses the normal installed GGUF and diarizer. It
keeps short windows below nine seconds on CPU and puts the mixed engine's
segment cache in a separate directory. A missing pack uses CPU. The normal
debug and release APKs contain no LiteRT plugin or model pack.

1. Run the normal project setup. Set `ANDROID_NDK_HOME` to NDK 28.2.13676358,
   `SDK` to the extracted LiteRT 2.5.0 directory and `SERIAL` to the Pixel.
   Build and install the app and instrumentation alongside the release app.

   ```bash
   tools/pixel-encoder/prepare-app.sh "$SDK"
   scripts/heavy-lock.sh ./gradlew -PpixelApp :app:assembleDebug :app:assembleDebugAndroidTest
   adb -s "$SERIAL" install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
   adb -s "$SERIAL" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
   ```

2. Use the [shared Tensor tools](../../third_party/zirmeto-inference/tools/tensor/README.md)
   to generate the masked 384-frame graphs for the pinned GGUF. With the
   extracted SDK, `mobile/bin/transcribe-cli`, CLI `libpixel.so` and
   `graphs/` in a scratch directory, compile once on the same device.
   Set `ANDROID_REPO` to this checkout and `TC` to the CLI source tree.

   ```bash
   set -eu
   phone() { adb -s "$SERIAL" "$@"; }
   dir=$(phone shell mktemp -d /data/local/tmp/zi-cohere.XXXXXX)
   [[ $dir =~ ^/data/local/tmp/zi-cohere\.[[:alnum:]]{6}$ ]]
   trap 'phone shell rm -rf "$dir"' EXIT
   phone push "$GGUF" "$dir/nano.gguf"
   phone push mobile/bin/transcribe-cli libpixel.so "$TC/samples/jfk.wav" \
     graphs/{pre,{0..23},boundary}.tflite android_arm64/{libLiteRt.so,libLiteRtCompilerPlugin_google_tensor.so,libLiteRtDispatch_GoogleTensor.so} "$dir/"
   phone shell "cd $dir && chmod +x transcribe-cli && LD_LIBRARY_PATH=$dir ZIRMETO_PIXEL_ENCODER=$dir \
     ZIRMETO_COMPACT=1 ZIRMETO_LONG_WINDOW=1 ./transcribe-cli --timestamps word --threads 4 -m nano.gguf jfk.wav"
   "$ANDROID_REPO/tools/pixel-encoder/stage-app.sh" "$SERIAL" "$dir"
   ```

3. Restart the debug app and transcribe a meeting. Check
   `adb -s "$SERIAL" logcat -s ZirmetoPixel:I` for a completed encoder.
   The 763 MiB pack lives in the debug app's private no-backup directory.
   To switch back to CPU remove only its activation marker and restart.

   ```bash
   adb -s "$SERIAL" shell run-as io.codemyriad.zirmeto.debug rm -f no_backup/tensor-g5/ready
   ```

The [meeting test](../../scripts/meeting-inference.sh) exercises recognition,
speaker labels and checkpoint creation on two five-minute public AMI excerpts.
Pass `-e compareWindows true` to the same instrumentation test to save
per-window sample counts and decode milliseconds, plus the test transcripts
in the debug app's private `cache/speech-bench` directory. Only use this
diagnostic on public fixtures.
