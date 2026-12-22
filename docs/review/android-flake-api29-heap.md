# API 29 system-server heap failure

[Main run 42663561968](https://github.com/codemyriad/zirmeto-android/actions/runs/42663561968/job/129326963187)
passed all 27 instrumentation tests. Its `INSTRUMENTATION_CODE: -1` was normal completion, not a failed test.
After the published APK installed, `system_server` died in
`ConfigUpdateInstallReceiver.getAltContent` while growing a byte buffer by 4 MiB.
The retained logcat reports a **16 MiB growth limit**, followed by missing `package` and `settings` services.
This is a guest ART capacity failure, distinct from the host/Gradle OOMs in the inventory.
[Android 10's system server](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-10.0.0_r47/services/java/com/android/server/SystemServer.java)
clears the smaller growth limit at startup, making the guest maximum heap the relevant ceiling here.

Configure API 29's `vm.heapSize=512` before boot, leaving API 26/34/35 profiles unchanged.
This is a maximum heap allowance, not a 512 MiB initial allocation or a host RAM increase.
[Android's AVD documentation](https://developer.android.com/studio/run/managing-avds#avdproperties)
describes the VM heap override. The installed emulator hardware schema declares `vm.heapSize` as an integer in MiB.
The [pinned runner implementation](https://github.com/ReactiveCircus/android-emulator-runner/blob/a421e43855164a8197daf9d8d40fe71c6996bb0d/src/emulator-manager.ts#L43-L45)
writes `hw.heapSize` for its `heap-size` input, so this workflow uses the supported pre-launch hook to set the
actual emulator property directly.

## Starting the Android 10 runtime after the property is set

In [this API 29 job](https://github.com/codemyriad/zirmeto-android/actions/runs/51112691851/job/157850622351)
both emulators received `qemu.dalvik.vm.heapsize=512m`. The system process still failed at 16 MiB on both boots.
[The Android 10 emulator can set the heap property too late](https://www.rainforestqa.com/blog/hunting-race-condition-in-android-10-emulator).
[AndroidRuntime](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-10.0.0_r47/core/jni/AndroidRuntime.cpp#L728)
reads it when the process starts and defaults to 16 MiB if it is missing. Checking the property later cannot tell
us what the running VM used.

On the disposable API 29 GitHub Actions emulator, check the heap setting and then run `am restart` once ahead
of APK installation and instrumentation. Android [stops the old system server](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-10.0.0_r47/services/core/java/com/android/server/am/ActivityManagerService.java#L8179-L8194)
and [restarts Zygote](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-10.0.0_r47/core/jni/com_android_internal_os_Zygote.cpp#L334-L337),
the process that initializes the VM and starts the system server. The helper requires a different server PID and
checks the replacement's own boot and readiness flags. A stale `sys.boot_completed` value cannot pass this check.

The helper verifies the runner, emulator serial, AVD name, emulator property and API first. Other API levels,
local smoke tests and physical phones keep their usual startup. The independent heap check after all tests still
records `dalvik.vm.heapsize` in `emulator-results/heap.txt`. Existing test failure and retry rules still apply.

Run `python3 -m unittest discover -s tests/ci -p 'test_emulator*.py'` to check configuration, device selection,
boot readiness and timeout handling.
Negative controls that write the wrong hardware key or accept the old capacity must fail these regressions.
Full Android CI must show the API 29 guest reporting at least `512m` and every existing device check passing.
