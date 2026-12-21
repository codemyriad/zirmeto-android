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
