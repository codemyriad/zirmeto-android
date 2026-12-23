# Test offline transcription on a Galaxy GPU

On a long recording, the CPU spends much of its time converting audio to
features before it can produce words. This optional build lets the GPU do that
part for Cohere Transcribe 2 Nano. The CPU still generates text and word
times. It can identify speakers while the GPU starts the next segment.

The first use can take several seconds to compile the GPU programs. The
worker also needs extra memory for a second copy of the model. A different
rounding decision can change a word or its timing. Check a public recording
both ways before drawing conclusions about speed or accuracy.

## Build a local APK

Follow [the Android setup instructions](../../docs/development.md) on Linux
with JDK 17. Set `ANDROID_NDK_HOME` to the NDK root (tested with r28c).
Have CMake, Ninja, GNU patch, Python 3 and curl on the path. From the
repository root, run the following on a build host.

```sh
set -eu
mkdir -p .tools/galaxy-app
for name in OpenCL-Headers OpenCL-ICD-Loader; do
    curl -fL "https://codeload.github.com/KhronosGroup/$name/tar.gz/refs/tags/v2025.07.22" \
        -o ".tools/galaxy-app/$name.tgz"
done
scripts/fetch-transcribe-source.sh
scripts/heavy-lock.sh bash tools/galaxy/prepare-app.sh \
    .tools/galaxy-app/OpenCL-Headers.tgz .tools/galaxy-app/OpenCL-ICD-Loader.tgz
scripts/heavy-lock.sh ./gradlew -PgalaxyApp :app:assembleDebug
```

The script verifies the archives, applies the CPU and GPU patches in a fresh
directory and checks the exported entry points. Run it again after changing
the native code. Only `libzirmeto_opencl.so` goes into the APK from this
build. The Khronos loader is for linking. The phone must supply its own
`libOpenCL.so`. Do not distribute this test APK. Leave out `-PpixelApp`.
The ordinary debug and release builds have no OpenCL service or driver
dependency.

To check the code after Android shrinks and optimizes it, use
`scripts/heavy-lock.sh ./gradlew -PgalaxyApp :app:assembleRelease`.
This produces unsigned APKs with a separate application ID ending in
`.galaxy`. Sign the Arm64 APK with a local test key. This keeps it
alongside the regular app and out of its data. A successful CPU fallback
can hide a broken native link, so check the worker as well as the text.

## Check the recording

For a GPU run use one of these measured combinations.

| Phone | Chip | Android | Build ID |
|---|---|---|---|
| Galaxy S25 Ultra (SM-S938U1) | SM8750 | 15 | AP3A.240905.015.A2 |
| Galaxy S26 Ultra (SM-S948U1) | SM8850 | 16 | BP4A.251205.006 |

Build IDs can span multiple vendor updates. The worker also verifies
the Adreno device at runtime. Other combinations use the CPU.
Install the APK, download Nano and the speaker model and switch on airplane
mode. Keep the phone charging. Import a public recording with at least
eight minutes of speech and transcribe it with speakers.
Repeat with a second recording to check warm startup. Compare with the same build
type without `-PgalaxyApp` under the same power and temperature conditions.
Live recording always uses the ordinary engine.

The worker runs in a private `:opencl` process bound to the app for one
final transcript. Audio crosses the process boundary in read-only shared
memory. Only compiled GPU programs and an empty marker for an active
attempt use the app's code cache.

The worker starts only when at least eight minutes of detected speech
remain after any completed checkpoint. Silence and completed segments
do not count. A recording with a CPU segment cache stays on CPU, so the
app can reuse work done during capture. For a GPU test use a new import
with no saved segments.

Android must report that the phone is charging, including when it is
fully charged on external power. The worker starts only when Android reports
no thermal pressure. It can keep going under light pressure. Battery saver,
moderate or greater thermal pressure and low memory select the CPU. The app
checks again before each segment. If the driver crashes, stops answering or returns incomplete word
times, the app transcribes the affected segment again on CPU and stays
there for the recording. It also checks empty results on CPU for spans
longer than four seconds. A stale marker after an interrupted attempt
clears the compiled programs and skips the next GPU launch.
Cancelling stops the job without a CPU retry.
Check that cancellation leaves no worker running and the original audio
can be transcribed again.
