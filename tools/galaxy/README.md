# Offline transcription on a Galaxy GPU

On a long recording, the CPU spends much of its time converting audio to
features before it can produce words. On supported Galaxy phones, the GPU can do that
part for Cohere Transcribe 2 Nano. The CPU still generates text and word
times. It can identify speakers while the GPU starts the next segment.

The first use can take several seconds to compile the GPU programs. The
worker also needs extra memory for a second copy of the model. A different
rounding decision can change a word or its timing. Check a public recording
both ways before drawing conclusions about speed or accuracy.

## Release builds

The Arm64 release includes an optional OpenCL worker for the three
Adreno phones listed below. A phone without OpenCL can still install the
app and use the CPU. The x86-64 split has no GPU worker. The Vulkan
worker for the A56 is available for local testing only.

To check the release configuration with the normal application ID,
follow [Android setup](../../docs/development.md), set
`ANDROID_NDK_HOME` to the NDK root and put CMake and Ninja on the path.
Use a checkout without release signing credentials for local tests.

```sh
scripts/heavy-lock.sh bash tools/galaxy/prepare-adreno.sh
scripts/heavy-lock.sh ./gradlew -PzirmetoAdreno :app:assembleRelease
scripts/heavy-lock.sh ./gradlew -PzirmetoAdreno -PzirmetoBundle=true :app:bundleRelease
```

These builds use the release application ID. Installing a test build with a
different signature can require removing the installed app and its data.
Use the separate local APK below on a phone with existing recordings.

## Build a local APK

Follow [the Android setup instructions](../../docs/development.md) on Linux
with JDK 17. Set `ANDROID_NDK_HOME` to the NDK root (tested with r28c).
Have CMake, Ninja, GNU patch and Python 3 on the path. Choose one
of the following builds from the repository root. Leave out `-PpixelApp`.
A build with none of the GPU options uses the CPU.

### Galaxy A56 with Xclipse 540

The A56 can use Vulkan for the audio encoder. Other models in the
same product family can be faster on CPU. The shader compiler determines
which Vulkan features are enabled. Reproduce the measured compiler and
headers on an x86-64 Debian 13 build host with these commands. This
extracts the host packages locally without installing them.

```sh
set -eu
root=$PWD
mkdir -p .tools/vulkan-host
(
    cd .tools/vulkan-host
    apt-get download glslc=2025.2-1 libshaderc1=2025.2-1 \
        libvulkan-dev=1.4.309.0-1 spirv-headers=1.6.1+1.4.309.0-1
    list="$root/tools/galaxy/vulkan-host.sha256"
    sha256sum --strict -c "$list"
    while read -r hash file; do dpkg-deb -x "$file" .; done <"$list"
)
export ZI_VULKAN_PREFIX="$root/.tools/vulkan-host/usr"
export PATH="$ZI_VULKAN_PREFIX/bin:$PATH"
export LD_LIBRARY_PATH="$ZI_VULKAN_PREFIX/lib/x86_64-linux-gnu${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
scripts/fetch-transcribe-source.sh
scripts/heavy-lock.sh bash tools/galaxy/prepare-app.sh --xclipse
scripts/heavy-lock.sh ./gradlew -PxclipseApp :app:assembleDebug
```

This builds `libzirmeto_xclipse.so`. The phone supplies `libvulkan.so`.
Other build hosts need `glslc` on the path and Vulkan and SPIR-V headers
under `ZI_VULKAN_PREFIX` (default `/usr`). Retest the APK after changing these inputs.

### Galaxy S25 Ultra, S26 and S26 Ultra with Adreno

The phone supplies its own OpenCL driver. The script downloads and
checks the Khronos headers and loader used at build time. It stages the
same worker for local testing and release packaging.

```sh
scripts/heavy-lock.sh bash tools/galaxy/prepare-adreno.sh
scripts/heavy-lock.sh ./gradlew -PgalaxyApp :app:assembleDebug
```

### Check the optimized build

The preparation script verifies the model runtime source, applies the CPU and GPU
patches in a fresh directory, and checks the exported entry points. Run
it again after changing the native code. Each test APK contains only
the selected worker. Do not distribute these APKs.

Replace `:app:assembleDebug` with `:app:assembleRelease` in the matching
command to test after Android shrinks and optimizes the code. The resulting
APK is unsigned. Sign the Arm64 APK with a local test key. The application
ID ends in `.xclipse` or `.galaxy` so it installs alongside the regular
app and keeps its data separate. CPU recovery can hide a broken native
link, so check the worker as well as the text.

## Check the recording

For a GPU run use one of these measured combinations.

| Phone | Chip | Android | Build ID |
|---|---|---|---|
| Galaxy A56 (SM-A566U1) | s5e8855 | 15 | AP3A.240905.015.A2 |
| Galaxy S25 Ultra (SM-S938U1) | SM8750 | 15 | AP3A.240905.015.A2 |
| Galaxy S26 (SM-S942U1) | SM8850 | 16 | BP4A.251205.006 |
| Galaxy S26 Ultra (SM-S948U1) | SM8850 | 16 | BP4A.251205.006 |

Build IDs can span multiple vendor updates. Before opening the model,
the Adreno worker checks for a single OpenCL platform and GPU and matches
both the GPU name and driver version against the tested combinations in
[adreno-driver.h](adreno-driver.h). Other combinations use the CPU,
including the S26+.
Install the APK, download Nano and the speaker model and switch on airplane
mode. Keep the phone charging. Import a public recording with at least
eight minutes of speech and transcribe it with speakers.
Repeat with a second recording to check warm startup. Compare with the same build
type without either GPU flag under the same power and temperature conditions.
Live recording always uses the ordinary engine.

The worker runs in a private `:galaxy` process bound to the app for one
final transcript. Audio crosses the process boundary in read-only shared
memory. Only compiled GPU programs and an empty marker for an active
attempt use the app's code cache.

The worker starts only when at least eight minutes of detected speech
remain after any completed checkpoint. Silence and completed segments
do not count. A recording with a CPU segment cache stays on CPU, so the
app can reuse work done during capture. For a GPU test use a new import
with no saved segments.

Android must report that the phone is charging, including when it is
fully charged on external power. Battery saver and low memory select the CPU.
The Adreno worker starts under no or light thermal pressure and keeps going
until Android reports critical pressure. On a hot phone the CPU has to work
longer for the same recording, so an earlier switch costs time and does not
cool the phone. This is not measured on Xclipse: its worker starts only
without thermal pressure and stops at moderate pressure. The app
checks again before each segment. If the driver crashes, stops answering or returns incomplete word
times, the app transcribes the affected segment again on CPU and stays
there for the recording. It also checks empty results on CPU for spans
longer than four seconds. A stale marker after an interrupted attempt
skips the next launch of that worker and clears its OpenCL programs, if any.
Cancelling stops the job without a CPU retry.
Check that cancellation leaves no worker running and the original audio
can be transcribed again.
