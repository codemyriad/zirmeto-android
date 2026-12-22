"""The public native source bundle needs build inputs only."""

import hashlib
import runpy
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
package = runpy.run_path(str(ROOT / 'scripts/package-native-sources.py'))
sources = package['inference_sources']


def tracked(root):
    return set(subprocess.check_output(['git', 'ls-files'], cwd=root, text=True).splitlines())


class InferenceSourcesTest(unittest.TestCase):
    def test_receipt_covers_the_checkout(self):
        root = ROOT / 'third_party/zirmeto-inference'
        paths = {file.relative_to(root).as_posix() for file in sources(root)}
        required = {'CMakeLists.txt', 'inference.c', 'patches/arm64.patch', 'patches/ctc.patch',
                    'tools/tensor/pixel.patch', 'tools/android-opencl/encoder.patch',
                    'tools/android-opencl/defer.py', 'tools/android-opencl/deferred.h',
                    'tools/android-opencl/sdk.sh'}
        self.assertTrue(required <= paths)
        self.assertFalse(any(path.startswith(('docs/', '.github/')) for path in paths))
        if (ROOT / '.git').exists():
            self.assertEqual(paths, tracked(root))
            engine = Path('engine/src/main/cpp')
            expected = {p.relative_to(engine).as_posix() for p in package['engine_sources']}
            self.assertEqual(expected, tracked(ROOT / engine))

    def test_extra_files_are_ignored_and_changed_files_rejected(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            file, manifest = root / 'one.c', root / 'sources.sha256'
            file.write_bytes(b'code')
            sha = hashlib.sha256(file.read_bytes()).hexdigest()
            manifest.write_text(f'{sha}  one.c\n')
            (root / 'notes.txt').touch()
            self.assertEqual(sources(root), [root / 'README.md', manifest, file])
            file.write_bytes(b'changed')
            with self.assertRaisesRegex(ValueError, 'hash mismatch'):
                sources(root)

    def test_rejects_empty_duplicate_indirect_and_outside_entries(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            file, manifest = root / 'one.c', root / 'sources.sha256'
            file.touch()
            (root / 'link.c').symlink_to(file)
            sha = hashlib.sha256(b'').hexdigest()
            for entry in ('', f'{sha}  one.c\n{sha}  one.c', f'{sha}  link.c', f'{sha}  ../one.c', f'{sha}  net.gguf'):
                with self.subTest(entry=entry), self.assertRaises(ValueError):
                    manifest.write_text(entry)
                    sources(root)
