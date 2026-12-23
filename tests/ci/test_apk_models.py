"""Distribution archives must omit speech weights, including inside Play splits."""

import io
import re
import sys
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
from apk_models import check_apk_models, check_gpu_libraries, check_optional_driver  # noqa: E402


def archive(name, payload=b'fixture'):
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, 'w') as package:
        package.writestr(name, payload)
    return stream.getvalue()


class ModelDistributionTest(unittest.TestCase):
    def test_runtime_allowed(self):
        with zipfile.ZipFile(io.BytesIO(archive('lib/arm64-v8a/libzirmeto_transcribe.so'))) as package:
            check_apk_models(package)

    def test_opencl_must_be_optional_even_on_non_galaxy_phones(self):
        library = ('  E: uses-native-library (line=98)\n'
                   '    A: android:name(0x01010003)="libOpenCL.so" (Raw: "libOpenCL.so")\n')
        optional = '    A: android:required(0x0101028e)=(type 0x12)0x0\n'
        other = library.replace('libOpenCL.so', 'libAnother.so') + optional
        check_optional_driver(other + library + optional)
        for manifest in ('', other, library + other, library + optional + library + optional,
                         library + optional.replace(')0x0', ')0xffffffff') + other):
            with self.subTest(manifest=manifest), self.assertRaises(ValueError):
                check_optional_driver(manifest)

    def test_only_the_arm64_worker_ships(self):
        worker = 'lib/arm64-v8a/libzirmeto_opencl.so'
        for bundle, prefix in ((False, ''), (True, 'base/')):
            with zipfile.ZipFile(io.BytesIO(archive(prefix + worker))) as package:
                check_gpu_libraries(package, True, bundle=bundle)
                with self.assertRaises(ValueError):
                    check_gpu_libraries(package, False, bundle=bundle)
            for name in ('lib/x86_64/libzirmeto_opencl.so', 'lib/arm64-v8a/libzirmeto_xclipse.so',
                         'lib/arm64-v8a/libOpenCL.so', 'lib/arm64-v8a/libvulkan.so'):
                with self.subTest(name=name), zipfile.ZipFile(io.BytesIO(archive(prefix + name))) as package:
                    for required in (True, False):
                        with self.assertRaises(ValueError):
                            check_gpu_libraries(package, required, bundle=bundle)
            with zipfile.ZipFile(io.BytesIO(archive(prefix + 'lib/x86_64/libzirmeto_transcribe.so'))) as package:
                check_gpu_libraries(package, False, bundle=bundle)
                with self.assertRaises(ValueError):
                    check_gpu_libraries(package, True, bundle=bundle)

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
