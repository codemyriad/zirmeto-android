"""Check the Pixel plugin's output layout guard on Linux without a device."""

import ctypes
import os
from pathlib import Path
import subprocess
import sys


def check(plugin, frames, compact):
    library = ctypes.CDLL(plugin)
    # The old unversioned entry point cannot communicate the destination sizes.
    if hasattr(library, "pixel_encode_timed"):
        raise AssertionError("An old host can still call the plugin")
    succeeded = library.pixel_last_encode_succeeded
    succeeded.argtypes = []
    succeeded.restype = ctypes.c_bool
    if succeeded():
        raise AssertionError("The encoder has not run yet")
    reset = library.pixel_reset_last_encode_succeeded
    reset.argtypes = []
    reset.restype = None
    reset()
    if succeeded():
        raise AssertionError("A reset must clear the execution signal")
    release = library.pixel_release_encoder
    release.argtypes = []
    release.restype = None
    release()
    release()
    if succeeded():
        raise AssertionError("Releasing an idle encoder must not enable overlap")
    run = library.pixel_encode_timed_v2
    ptr, integer = ctypes.c_void_p, ctypes.c_int
    run.argtypes = [ctypes.c_char_p, ptr, integer, ptr, integer, ptr, integer, ptr, integer, ctypes.c_bool]
    run.restype = ctypes.c_bool
    for host_frames in (64, 192, 384):
        for host_compact in (False, True):
            if (frames, compact) == (host_frames, host_compact):
                continue
            # A mismatch must return before accessing any buffers or model files.
            if run(None, None, 298, None, 8, None, 18, None, host_frames, host_compact):
                raise AssertionError("Incompatible host accepted")
            if succeeded():
                raise AssertionError("An incompatible layout counted as an offload")


if __name__ == "__main__":
    if len(sys.argv) == 4:
        check(sys.argv[1], int(sys.argv[2]), sys.argv[3] == "True")
    else:
        plugin = Path(sys.argv[1]).resolve(strict=True)
        for size in (64, 192, 384):
            for timing in (False, True):
                # The plugin reads graph settings once at process startup.
                env = {k: v for k, v in os.environ.items() if not k.startswith("ZIRMETO_")}
                if size == 192:
                    env["ZIRMETO_MEETING_WINDOW"] = "1"
                elif size == 384:
                    env["ZIRMETO_LONG_WINDOW"] = "1"
                if timing:
                    env["ZIRMETO_COMPACT"] = "1"
                subprocess.run([sys.executable, __file__, plugin, str(size), str(timing)], env=env, check=True)
