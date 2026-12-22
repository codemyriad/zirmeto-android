#!/usr/bin/env bash
# The device checks of the CI emulator matrix (API 26, 29, 34 and 35; docs/development.md, Continuous integration).
# Any device on API 35 or above also works, with the rules of API 35.
#   TEST_API=<level> scripts/ci-emulator-smoke.sh
# Input, as the emulator job downloads it:
#   .tools/ci-apk          the published ABI APKs (minified on tags)
#   .tools/ci-tests        the APK under test (debug, or releaseTest on tags: the release build without R8) and its
#                          instrumentation APK under androidTest/
#   .tools/ci-data-tests   the :data instrumentation APK (API 26 only)
# Output: .tools/emulator-results (instrumentation reports and logcat).
set -euo pipefail
cd "$(dirname "$0")/.."
shopt -s globstar nullglob
# The matrix uses x86_64. ABI splitting also emits ARM and universal APKs; select the actual target explicitly.
published=(.tools/ci-apk/**/*-x86_64.apk)
apks=(.tools/ci-tests/debug/app-x86_64-*.apk .tools/ci-tests/releaseTest/app-x86_64-*.apk)
test_apks=(.tools/ci-tests/androidTest/**/*.apk)
if [ "${#published[@]}" -ne 1 ] || [ "${#apks[@]}" -ne 1 ] || [ "${#test_apks[@]}" -ne 1 ]; then
    echo 'Expected exactly one x86_64 published APK, x86_64 APK under test and instrumentation APK' >&2
    exit 1
fi
export ZIRMETO_APK="${apks[0]}" ZIRMETO_TEST_APK="${test_apks[0]}"
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = "${TEST_API:?Set TEST_API to the emulator API level}"

# Rules for each API level of the matrix (google_apis x86_64 images):
# - platform_opus: whether the image has a platform Opus encoder. PortableDocumentTest fails when the device does
#   not agree, so a changed image is seen. The API 29 image has none; recordings there use AAC (capture.m4a).
#   Empty: no expectation. No API 35 run has confirmed a value yet, so API 35 accepts either result.
#   A level above 35 (for example a Pixel 8 on API 37) uses the rules of API 35: no expectation differs there.
# - data_tests: also run the :data NoteFtsDeviceTest, the FTS4 tokenizer of the oldest SQLite in the matrix.
# PortableDocumentTest's platform Opus round trip has @SdkSuppress for API 34 only, so the selection has one test
# less on the other levels. The dry run of device-smoke.sh counts that.
data_tests=false
case "$TEST_API" in
    26) platform_opus=false; data_tests=true ;;
    29) platform_opus=false ;;
    34) platform_opus=true ;;
    *)
        if [[ "$TEST_API" =~ ^[0-9]+$ ]] && [ "$TEST_API" -ge 35 ]; then
            platform_opus=
        else
            printf 'Unsupported CI emulator API: %s (use 26, 29, 34, or 35 and above)\n' "$TEST_API" >&2
            exit 1
        fi
        ;;
esac
mkdir -p .tools/emulator-results
if [ "$TEST_API" = 29 ] && [ "${GITHUB_ACTIONS:-}" = true ]; then
    # Resolve the Android 10 heap initialization race before installing or testing either APK.
    python3 -I scripts/ci-emulator-heap.py restart "$TEST_API" zirmeto-ci
fi

# A system error dialog stays over every test, so no test activity gets window focus and no soft keyboard opens.
# The emulator runner injects a key right after boot; when the launcher has no window yet, the key times out and some
# seconds later the launcher gets an "Application Not Responding" dialog (seen on API 34 and 35). dumpsys does not
# always report such a dialog as the focused window (API 34), so look for it in the window list.
# With hide_error_dialogs Android shows no new error dialog (it stops the app instead); a dialog that is already
# open closes when its process stops. The setting gets its old value at the end. The workflow runs everything again
# when a dialog stays, because that happens before the tests.
hide_before=$(adb shell settings get global hide_error_dialogs | tr -d '\r')
messages=com.google.android.apps.messaging
messages_disabled=false
finish() {
    if $messages_disabled; then adb shell pm enable --user 0 "$messages" >/dev/null || true; fi
    if [ "$hide_before" = null ] || [ -z "$hide_before" ]; then
        adb shell settings delete global hide_error_dialogs >/dev/null || true
    else
        adb shell settings put global hide_error_dialogs "$hide_before" || true
    fi
    adb logcat -d > .tools/emulator-results/logcat.txt 2>&1 || true
    # The crash buffer separates an app crash from a system_server crash (INSTRUMENTATION_ABORTED: System has
    # crashed.); scripts/ci-emulator-retry.py prints its tail when the workflow classifies a failed attempt.
    adb logcat -d -b crash > .tools/emulator-results/crash-logcat.txt 2>&1 || true
}
trap finish EXIT
# Subscribe before the retained-state check. Dialog appearance and removal both publish window events.
wait_for() (
    local seconds=$1 message=$2 notifications=$3 work watcher='' process_watcher='' remote remote_pid='' line remaining since
    shift 3
    since=$(adb shell "date '+%m-%d %H:%M:%S.000'" | tr -d '\r')
    work=$(mktemp -d)
    remote=/data/local/tmp/zirmeto-window-events-$$-$RANDOM.apk
    mkfifo "$work/events" "$work/control"
    exec 3<>"$work/events"
    exec 4<>"$work/control"
    # shellcheck disable=SC2317,SC2329 # Invoked by this subshell's EXIT trap.
    cleanup_window_observer() {
        if [ -n "$process_watcher" ]; then
            kill "$process_watcher" 2>/dev/null || true
            wait "$process_watcher" 2>/dev/null || true
        fi
        if [ -n "$watcher" ]; then
            printf 'stop\n' >&4
            local cleanup_end=$((SECONDS + 5)) stopped=false
            while IFS= read -r -t "$((cleanup_end - SECONDS))" line <&3; do
                line=${line%$'\r'}
                if [ "$line" = STOPPED ]; then stopped=true; break; fi
                [ "$SECONDS" -lt "$cleanup_end" ] || break
            done
            if ! $stopped && [[ "$remote_pid" =~ ^[0-9]+$ ]]; then
                adb shell kill "$remote_pid" || true
            fi
            kill "$watcher" 2>/dev/null || true
            wait "$watcher" || cat "$work/error.txt" >&2
        fi
        exec 3>&- 4>&-
        adb shell rm -f "$remote" || true
        rm -rf "$work"
    }
    trap 'cleanup_window_observer' EXIT
    adb push "$ZIRMETO_TEST_APK" "$remote" > "$work/push.txt"
    adb shell "CLASSPATH=$remote app_process / io.codemyriad.zirmeto.preflight.WindowEvents" \
        < "$work/control" > "$work/events" 2> "$work/error.txt" &
    watcher=$!
    adb logcat -b events -T "$since" -v raw -s am_anr:I am_proc_died:I am_kill:I \
        > "$work/events" 2> "$work/process-error.txt" &
    process_watcher=$!
    local end=$((SECONDS + seconds))
    while :; do
        remaining=$((end - SECONDS))
        if [ "$remaining" -le 0 ] || ! IFS= read -r -t "$remaining" line <&3; then
            printf 'Could not attach the Android window observer.\n' >&2
            cat "$work/error.txt" >&2
            return 1
        fi
        line=${line%$'\r'}
        if [[ "$line" == START\ * ]]; then remote_pid=${line#START }; fi
        [ "$line" = READY ] && break
        if [ "$line" = STOPPED ]; then
            printf 'The Android window observer exited before attaching.\n' >&2
            cat "$work/error.txt" >&2
            return 1
        fi
    done
    if "$@"; then return 0; fi
    end=$((SECONDS + seconds))
    while :; do
        remaining=$((end - SECONDS))
        if [ "$remaining" -le 0 ] || ! IFS= read -r -t "$remaining" line <&3; then break; fi
        line=${line%$'\r'}
        if {
            [ "$line" = WINDOW ] ||
                { [ "$notifications" = state ] && [[ "$line" == \[* ]]; }
        } && "$@"; then
            return 0
        fi
    done
    printf '%s (no matching window change within %s s)\n' "$message" "$seconds" >&2
    return 1
)
error_dialog() {
    adb shell dumpsys window windows | tr -d '\r' | grep -m 1 -oE 'Application (Not Responding|Error): [^ }:]+' || true
}
dialog_closed() { [ "$(error_dialog)" != "$1" ]; }
# From the start of an ANR until its end (a dialog, or the process killed) the activity manager marks the app as not
# responding (mNotResponding=true in its process list).
not_responding() {
    [ -n "$(adb shell dumpsys activity processes | tr -d '\r' | grep -oE 'otResponding=true' || true)" ]
}
anr_settled() { [ -n "$(error_dialog)" ] || ! not_responding; }
# Android reports no state for the setting (no API level dumps mShowDialogs), so there is nothing to wait for: the
# system server applies it when the settings provider notifies it.
adb shell settings put global hide_error_dialogs 1
# No test uses Google Messages, but on the google_apis images it crashes in the background, and its Application Error
# dialog took the input focus from the tests despite hide_error_dialogs (job 124901766143, API 26). So it is disabled
# for the run (pm returns once it is) and enabled again at the end, as on a phone it was enabled before. A device
# where it is missing or already disabled keeps it as it is; one where pm refuses keeps the dialog loop below.
packages=$(adb shell pm list packages -e "$messages" | tr -d '\r')
if grep -qx "package:$messages" <<<"$packages"; then
    if adb shell pm disable-user --user 0 "$messages"; then
        messages_disabled=true
    else
        printf 'Could not disable %s; continuing\n' "$messages" >&2
    fi
fi
# The launcher ANR starts before this script (the runner's `input keyevent` returns when the key is dropped and the
# ANR raised), and its dialog can open after the first look: in run 41188862768 the window list had no dialog at
# 09:44:07.0 and the dialog opened at 09:44:07.05, after the trace dumps. So each ANR in progress ends first.
for _ in 1 2 3 4 5; do
    wait_for 60 'An app is still in an ANR: it got neither an error dialog nor stopped' state anr_settled
    dialog=$(error_dialog)
    [ -n "$dialog" ] || break
    printf 'Closing a system error dialog before the tests: %s\n' "$dialog"
    adb shell am force-stop "${dialog##* }"
    wait_for 10 "The system error dialog did not close: $dialog" window dialog_closed "$dialog"
done
if [ -n "$(error_dialog)" ] || not_responding; then
    printf 'A system error dialog is still open (%s), or an app is still in an ANR\n' "$(error_dialog)" >&2
    exit 1
fi

# The tests that need no models and no microphone. The dry run of the same selection gives the expected count.
expectation=()
if [ -n "$platform_opus" ]; then expectation=(--arg "expectPlatformOpus=$platform_opus"); fi
# After this script prints the dry-run count, the workflow retries the job only for a system_server crash with no
# failed test (scripts/ci-emulator-retry.py).
./scripts/device-smoke.sh --sample fleurs --annotation CiSmoke "${expectation[@]}" \
    | tee .tools/emulator-results/instrumentation.txt

if [ "$TEST_API" = 35 ]; then
    ./scripts/device-smoke.sh --class io.codemyriad.zirmeto.EmbeddingProbeTest \
        | tee .tools/emulator-results/embedding-probe.txt
fi

if $data_tests; then
    data_apks=(.tools/ci-data-tests/**/*.apk)
    test "${#data_apks[@]}" -eq 1
    # A library test APK instruments itself (io.codemyriad.zirmeto.data.test) and never touches io.codemyriad.zirmeto.
    adb install -r "${data_apks[0]}"
    adb shell am instrument -w -r -e class io.codemyriad.zirmeto.data.NoteFtsDeviceTest \
        io.codemyriad.zirmeto.data.test/androidx.test.runner.AndroidJUnitRunner | tee .tools/emulator-results/data-instrumentation.txt
    python3 -I - .tools/emulator-results/data-instrumentation.txt <<'PY'
import pathlib, re, sys
report = pathlib.Path(sys.argv[1]).read_text()
count = re.search(r'OK \((\d+) tests?\)', report)
if not count or int(count.group(1)) == 0 or any(m in report for m in ['FAILURES!!!', 'INSTRUMENTATION_FAILED', 'shortMsg=']):
    raise SystemExit('NoteFtsDeviceTest failed; inspect the instrumentation output above.')
if re.search(r'INSTRUMENTATION_STATUS_CODE: -(3|4)\b', report):
    raise SystemExit('A NoteFtsDeviceTest test was skipped; inspect the instrumentation output above.')
print(f'Passed: {count.group(1)} NoteFtsDeviceTest tests')
PY
fi

# The published APK (minified on tags) is not instrumented; install it over the tested build and check
# that it starts and stays up.
./scripts/launch-check.sh "${published[0]}" | tee .tools/emulator-results/launch.txt

# Verify the booted property, not just config.ini. This runs after the tests, so bad guest configuration cannot
# enter the workflow's pre-test boot recovery path or turn a completed test run into a retry.
python3 -I scripts/ci-emulator-heap.py verify "$TEST_API" \
    "$(adb shell getprop dalvik.vm.heapsize | tr -d '\r')" | tee .tools/emulator-results/heap.txt
