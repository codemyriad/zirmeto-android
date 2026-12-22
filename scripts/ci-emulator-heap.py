#!/usr/bin/env python3
"""Configure and verify the API 29 guest ART heap, independently of host/Gradle memory."""
import argparse
import os
import re
import subprocess
import time
from pathlib import Path

API29_HEAP_MIB = 512


def configure(api, config):
    if api != 29:
        print(f'API {api}: retaining the image VM heap')
        return
    lines = config.read_text(encoding='utf-8').splitlines()
    lines = [line for line in lines if line.partition('=')[0].strip() != 'vm.heapSize']
    # The emulator hardware schema defines vm.heapSize as an integer in MiB. hw.heapSize is not that property.
    config.write_text('\n'.join([*lines, f'vm.heapSize={API29_HEAP_MIB}']) + '\n', encoding='utf-8')
    print(f'API 29: configured vm.heapSize={API29_HEAP_MIB} MiB in {config}')


def verify(api, value):
    print(f'API {api}: guest dalvik.vm.heapsize={value!r}')
    if api != 29:
        return
    match = re.fullmatch(r'(\d+)([kmg]?)', value.strip(), re.IGNORECASE)
    if match is None:
        raise SystemExit('Cannot verify the API 29 guest ART heap')
    multiplier = {'': 1, 'k': 1024, 'm': 1024 ** 2, 'g': 1024 ** 3}[match[2].lower()]
    capacity = int(match[1]) * multiplier
    if capacity < API29_HEAP_MIB * 1024 * 1024:
        raise SystemExit(f'API 29 guest ART heap is {value!r}; requires at least {API29_HEAP_MIB} MiB')


def adb(*args, check=True):
    return subprocess.run(['adb', *args], stdout=subprocess.PIPE, check=check, text=True, timeout=15).stdout.strip()


def restart_framework(api, avd):
    """Start ART with the verified property on the disposable API 29 CI emulator."""
    if api != 29 or avd != 'zirmeto-ci' or os.environ.get('GITHUB_ACTIONS') != 'true':
        raise SystemExit('Framework restart is restricted to the API 29 CI emulator')
    serial = adb('get-serialno')
    if not re.fullmatch(r'emulator-[0-9]+', serial):
        raise SystemExit('Expected the CI emulator serial')

    def device(*args, check=True):
        return adb('-s', serial, *args, check=check)

    if (device('emu', 'avd', 'name').splitlines()[:1] != [avd]
            or device('shell', 'getprop', 'ro.kernel.qemu') != '1'
            or device('shell', 'getprop', 'ro.build.version.sdk') != '29'
            or device('shell', 'getprop', 'ro.debuggable') != '1'):
        raise SystemExit('Unexpected CI emulator identity')

    # Android 10 can start Zygote with ART's 16 MiB default, then publish
    # the configured value. Reading the property cannot fix a running VM.
    verify(api, device('shell', 'getprop', 'dalvik.vm.heapsize'))
    old = device('shell', 'pidof', 'system_server')
    if not old.isdigit():
        raise SystemExit('No initial system server')
    # The Google APIs debug image supports a single privileged command.
    # Keep adbd and the rest of the smoke test running as the shell user.
    # https://github.com/ReactiveCircus/android-emulator-runner/issues/264
    device('shell', 'su', '0', 'setprop', 'ctl.restart', 'zygote')
    # sys.boot_completed can remain set throughout a framework restart.
    # Require the replacement process itself to report a completed boot.
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        new = device('shell', 'pidof', 'system_server', check=False)
        if new.isdigit() and new != old:
            status = device('shell', 'dumpsys', 'activity', '-a', 'processes', check=False)
            if 'mBooted=true' in status and 'mSystemReady=true' in status:
                print(f'API 29: system server {old} replaced by {new} with heap property established')
                device('shell', 'wm', 'dismiss-keyguard')
                return
        time.sleep(1)
    raise SystemExit('API 29 framework did not finish restarting')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['configure', 'verify', 'restart'])
    parser.add_argument('api', type=int)
    parser.add_argument('value', help='AVD config path, booted heap value or CI AVD name')
    args = parser.parse_args()
    if args.mode == 'configure':
        configure(args.api, Path(args.value))
    elif args.mode == 'restart':
        restart_framework(args.api, args.value)
    else:
        verify(args.api, args.value)


if __name__ == '__main__':
    main()
