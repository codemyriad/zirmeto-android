#!/usr/bin/env python3
"""Collect the pinned native dependency sources, with their upstream build files.

With --check-urls it only checks that every pinned URL still answers, without downloading the archives.
native.yml runs that check on pull requests and weekly; the full collection runs only for release builds.
"""
import hashlib
import json
import re
import subprocess
import sys
import tarfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

manifest = Path('scripts/native-dependencies.json')
cache = Path('.tools/native-sources')
engine_sources = (
    Path('engine/src/main/cpp/CMakeLists.txt'),
    Path('engine/src/main/cpp/embedding-ort.c'),
    Path('engine/src/main/cpp/embedding-tokenizer.cpp'),
    Path('engine/src/main/cpp/opus-decoder/CMakeLists.txt'),
    Path('engine/src/main/cpp/opus-decoder/opus-decoder-jni.cpp'),
    Path('engine/src/main/cpp/opus-jni.cpp'),
    Path('engine/src/main/cpp/silero-vad-jni.c'),
    Path('engine/src/main/cpp/transcribe/CMakeLists.txt'),
    Path('engine/src/main/cpp/transcribe/transcribe-jni.cpp'),
    Path('engine/src/main/cpp/whistle-capability.c'),
)

def inference_sources(root):
    """Only package reviewed files. A working directory can also contain reports or models."""
    manifest_path = root / 'sources.sha256'
    if root.is_symlink() or manifest_path.is_symlink():
        raise ValueError('Expected a local inference snapshot')
    files = []
    for line in manifest_path.read_text(encoding='ascii').splitlines():
        match = re.fullmatch(r'([0-9a-f]{64})  ([a-zA-Z0-9_][a-zA-Z0-9_/-]*\.(?:c|cpp|h|cmake|patch|py|sh|txt))', line)
        if not match:
            raise ValueError('Invalid inference source entry')
        expected, name = match.groups()
        path = root / name
        if path in files or path.resolve() != root.resolve() / name or not path.is_file():
            raise ValueError(f'Invalid inference source path: {name}')
        if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
            raise ValueError(f'Inference source hash mismatch: {name}')
        files.append(path)
    if not files:
        raise ValueError('Empty inference source list')
    return [root / 'README.md', manifest_path, *files]

def fetch(entry):
    suffix = '.zip' if entry['url'].endswith('.zip') else '.tar.gz'
    path = cache / (entry['name'] + suffix)
    expected = entry['sha256']
    if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest() != expected:
        temporary = path.with_suffix(path.suffix + '.part')
        subprocess.run(['curl', '--fail', '--location', '--retry', '3', '--silent', '--show-error',
                        entry['url'], '-o', str(temporary)], check=True)
        actual = hashlib.sha256(temporary.read_bytes()).hexdigest()
        if expected and actual != expected:
            raise ValueError(f"Source hash mismatch for {entry['name']}")
        temporary.replace(path)
    print(f"Verified source: {entry['name']}", flush=True)
    return path

def check_url(entry):
    result = subprocess.run(['curl', '--fail', '--location', '--head', '--retry', '3', '--silent', '--show-error',
                             '--output', '/dev/null', entry['url']], capture_output=True, text=True)
    if result.returncode != 0:
        return f"{entry['name']}: {entry['url']}: {result.stderr.strip()}"
    print(f"Reachable: {entry['name']}", flush=True)
    return None

def write_archive(archive, paths):
    """Use the same file selection for release and offline rebuild checks."""
    inference = inference_sources(Path('third_party/zirmeto-inference'))
    with tarfile.open(archive, 'w') as output:
        # Files keep their repository paths, so the packaged scripts find the manifest and the
        # patch where they look for them.
        build_files = [manifest, Path('scripts/streaming-diarization.patch'),
                       Path('scripts/build-native-aar.sh'), Path('scripts/ci-downloads.py'),
                       Path('scripts/ci-download-pins.json'), Path('scripts/fetch-opus-source.sh'),
                       Path('scripts/fetch-transcribe-source.sh'), Path('scripts/transcribe-mixed-script.patch'),
                       Path('scripts/transcribe-nano-only.patch'),
                       *inference,
                       Path('scripts/native-common.sh'), Path('engine/build.gradle.kts'),
                       *engine_sources,
                       Path('tools/galaxy/CMakeLists.txt'),
                       Path('tools/galaxy/adreno-driver.h'),
                       Path('tools/galaxy/test-driver.cpp'),
                       Path('tools/galaxy/prepare-app.sh'),
                       Path('tools/galaxy/prepare-adreno.sh'),
                       Path('docs/native-runtime.md'), Path('THIRD_PARTY_NOTICES.md')]
        for path in build_files:
            if not path.is_file() or path.resolve() != path.absolute():
                raise ValueError(f'Expected a regular source file: {path}')
            output.add(path, arcname=str(path), recursive=False)
        for path in paths:
            output.add(path, arcname='sources/' + path.name)
    checksum = hashlib.sha256(archive.read_bytes()).hexdigest()
    archive.with_suffix('.tar.sha256').write_text(f'{checksum}  {archive.name}\n')

if __name__ == '__main__':
    cache.mkdir(parents=True, exist_ok=True)
    pins = json.loads(manifest.read_text())
    if sys.argv[1:] == ['--check-urls']:
        failures = [failure for failure in ThreadPoolExecutor(max_workers=4).map(check_url, pins) if failure]
        for failure in failures:
            print(f"::error title=Unreachable native pin::{failure}", flush=True)
        sys.exit(1 if failures else 0)
    # The prebuilt AAR entry pins a binary, not a source archive.
    entries = [entry for entry in pins if not entry['url'].endswith('.aar')]
    paths = list(ThreadPoolExecutor(max_workers=4).map(fetch, entries))
    destination = Path('dist')
    destination.mkdir(exist_ok=True)
    archive = destination / 'zirmeto-native-sources.tar'
    write_archive(archive, paths)
