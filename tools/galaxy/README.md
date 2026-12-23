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
Have CMake, Ninja, GNU patch and Python 3 on the path. Choose one
of the following builds from the repository root. Leave out `-PpixelApp`.
The ordinary app has no Galaxy GPU worker or driver dependency.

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

### Galaxy S25 Ultra and S26 Ultra with Adreno

Use curl to fetch the OpenCL build inputs. The phone must supply its
own `libOpenCL.so`.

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

This builds `libzirmeto_opencl.so`. The Khronos loader is for linking.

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
| Galaxy S26 Ultra (SM-S948U1) | SM8850 | 16 | BP4A.251205.006 |

Build IDs can span multiple vendor updates. The worker also verifies
the GPU at runtime. Other combinations use the CPU.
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
fully charged on external power. The worker starts only when Android reports
no thermal pressure. It can keep going under light pressure. Battery saver,
moderate or greater thermal pressure and low memory select the CPU. The app
checks again before each segment. If the driver crashes, stops answering or returns incomplete word
times, the app transcribes the affected segment again on CPU and stays
there for the recording. It also checks empty results on CPU for spans
longer than four seconds. A stale marker after an interrupted attempt
skips the next launch of that worker and clears its OpenCL programs, if any.
Cancelling stops the job without a CPU retry.
Check that cancellation leaves no worker running and the original audio
can be transcribed again.
