"""Stage pinned seekable Zstandard assets and shared ONNX Runtime C headers."""

import hashlib
import subprocess
from pathlib import Path

from apk_models import PINS  # apk_models.py

ROOT = Path(__file__).resolve().parents[1] / '.tools/cohere-package'


def fetch(path, url, size, digest):
    def verified(file):
        if not file.is_file() or file.stat().st_size != size:
            return False
        sha = hashlib.sha256()
        with file.open('rb') as stream:
            while block := stream.read(1024 * 1024):
                sha.update(block)
        return sha.hexdigest() == digest

    if verified(path):
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    partial = path.with_suffix('.part')
    subprocess.run(['curl', '-fsSL', '--retry', '4', url, '-o', partial], check=True)
    if not verified(partial):
        raise ValueError(f'Pin mismatch for {path.name}')
    partial.replace(path)


for name, (size, digest) in PINS.items():
    fetch(ROOT / name, f'https://dist.gocassini.com/models/files/{digest}/{Path(name).name}', size, digest)

headers = 'https://raw.githubusercontent.com/microsoft/onnxruntime/v1.23.2/include/onnxruntime/core/session'
for name, size, digest in [
    ('onnxruntime_c_api.h', 332350, '71125e66180a991d65c9bdbad4aa20daaa1f7a48c7a5c0fa5f18f250ac839a02'),
    ('onnxruntime_ep_c_api.h', 45129, 'b92778f50c36ecdf53d0344e0129a78b306afed653f81bba8a9597e3e6e9546f'),
]:
    fetch(ROOT / 'include' / name, f'{headers}/{name}', size, digest)
