"""Cohere Transcribe 2 Nano model row resources (D-1341) come from their own pinned zirmeto-ux catalog."""
import importlib.util
import json
import shutil
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def load(name, script):
    spec = importlib.util.spec_from_file_location(name, ROOT / 'scripts' / script)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


PIN = load('ux_pin_cohere', 'check-ux-pin.py')
COHERE = load('cohere_strings', 'generate-cohere-strings.py')


class CohereStringsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        shutil.copytree(ROOT / PIN.VENDOR, self.root / PIN.VENDOR)
        self.pin_path = self.root / PIN.VENDOR / 'UPSTREAM.json'
        self.pin = json.loads(self.pin_path.read_text())

    def test_generated_resources_are_committed(self):
        PIN.check(self.root)
        outputs = list(COHERE.generated(self.root))
        self.assertEqual(len(COHERE.LOCALES), len(outputs))
        for path, content in outputs:
            self.assertEqual((ROOT / path.relative_to(self.root)).read_text(), content)

    def test_english_wording_is_the_shared_catalog_wording(self):
        content = dict(COHERE.generated(self.root))[self.root / 'ui/src/main/res/values/cohere_nano.xml']
        strings = {e.get('name'): e.text for e in ET.fromstring(content).iter('string')}
        self.assertEqual('Cohere Transcribe 2 Nano', strings['ui_model_cohere_nano'])
        self.assertEqual('Clean', strings['ui_transcript_style_clean'])
        self.assertEqual('Verbatim', strings['ui_transcript_style_verbatim'])
        self.assertEqual(
            '14 languages, including Arabic, Chinese, Japanese, Korean and Vietnamese.',
            strings['ui_model_cohere_nano_short'],
        )
        self.assertNotIn('ui_model_cohere_nano_removed_fallback', strings)

    def test_the_product_name_is_never_translated(self):
        for path, content in COHERE.generated(self.root):
            strings = {e.get('name'): e.text for e in ET.fromstring(content).iter('string')}
            self.assertEqual('Cohere Transcribe 2 Nano', strings['ui_model_cohere_nano'], path)

    def test_catalog_names_its_own_commit(self):
        entry = self.pin['files'][COHERE.SOURCE]
        self.assertEqual('03bf7f013e169c3898c744297b0218037cd638f0', entry['commit'])
        del entry['commit']
        self.pin_path.write_text(json.dumps(self.pin))
        with self.assertRaisesRegex(ValueError, 'own commit'):
            PIN.check(self.root)

    def test_drifted_bytes_are_rejected(self):
        path = self.root / PIN.VENDOR / COHERE.SOURCE
        path.write_bytes(path.read_bytes() + b' ')
        with self.assertRaisesRegex(ValueError, 'SHA-256'):
            list(COHERE.generated(self.root))


if __name__ == '__main__':
    unittest.main()
