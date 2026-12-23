"""Rebuild the worker with only the files that ship in the corresponding source archive."""

import filecmp
import runpy
import shutil
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

package = runpy.run_path('scripts/package-native-sources.py')
worker = Path('.tools/adreno/jni/arm64-v8a/libzirmeto_opencl.so')
with TemporaryDirectory() as work:
    # CI already has these verified downloads. Omit archives for unrelated libraries.
    root = Path(work)
    transcribe = root / 'transcribe.cpp.tar.gz'
    shutil.copyfile('.tools/transcribe/source.tar.gz', transcribe)
    archive = root / 'sources.tar'
    package['write_archive'](archive, [transcribe, package['cache'] / 'OpenCL-Headers.tar.gz',
                                      package['cache'] / 'OpenCL-ICD-Loader.tar.gz'])
    unpacked = root / 'offline'
    unpacked.mkdir()
    subprocess.run(['tar', '-xf', archive], cwd=unpacked, check=True)
    subprocess.run(['bash', 'tools/galaxy/prepare-adreno.sh'], cwd=unpacked, check=True)
    if not filecmp.cmp(worker, unpacked / worker, shallow=False):
        raise SystemExit('Arm64 worker differs between the checkout and the packaged sources')
