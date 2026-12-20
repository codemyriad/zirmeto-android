"""Distribution archives must omit speech weights, including inside Play splits."""

import io
import re
import sys
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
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
                     'install-time/assets/vad.onnx', 'lib/arm64-v8a/libzirmeto_whistle_weights.so',
                     'base/lib/arm64-v8a/libzirmeto_whistle_weights.so'):
            for data in (archive(name), archive('splits/base-master.apk', archive(name))):
                with self.subTest(name=name), zipfile.ZipFile(io.BytesIO(data)) as package, self.assertRaises(ValueError):
                    check_apk_models(package)

    def test_notices_and_docs_never_claim_cohere_or_silero_are_bundled(self):
        docs = [
            'THIRD_PARTY_NOTICES.md',
            'app/src/main/assets/licenses/THIRD_PARTY_NOTICES.md',
            'PRIVACY.md',
            'app/src/main/assets/licenses/PRIVACY.md',
            'README.md',
            'docs/release.md',
        ]
        forbidden = [
            re.compile(r'bundled\s+Cohere', re.IGNORECASE),
            re.compile(r'Cohere[^\n.]{0,120}\bis\s+bundled\b', re.IGNORECASE),
            re.compile(r'bundled\s+(?:ONNX\s+)?Silero|Silero[^\n.]{0,80}\bis\s+bundled\b', re.IGNORECASE),
        ]
        for rel in docs:
            text = (ROOT / rel).read_text(encoding='utf-8')
            for pattern in forbidden:
                with self.subTest(file=rel, pattern=pattern.pattern):
                    self.assertIsNone(pattern.search(text), f'{rel} still claims Cohere/Silero is bundled')
