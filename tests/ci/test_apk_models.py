"""Distribution archives must omit speech weights, including inside Play splits."""

import io
import sys
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'scripts'))
from apk_models import check_apk_models  # noqa: E402


def archive(name, payload=b'fixture'):
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, 'w') as package:
        package.writestr(name, payload)
    return stream.getvalue()


class ModelDistributionTest(unittest.TestCase):
    def test_runtime_allowed(self):
        with zipfile.ZipFile(io.BytesIO(archive('lib/arm64-v8a/libzirmeto_transcribe.so'))) as package:
            check_apk_models(package)

    def test_weights_rejected(self):
        for name in ('assets/speech/model.gguf.zst', 'base/assets/model.gguf',
                     'install-time/assets/vad.onnx', 'lib/arm64-v8a/libzirmeto_whistle_weights.so'):
            for data in (archive(name), archive('splits/base-master.apk', archive(name))):
                with self.subTest(name=name), zipfile.ZipFile(io.BytesIO(data)) as package, self.assertRaises(ValueError):
                    check_apk_models(package)
