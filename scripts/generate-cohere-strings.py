#!/usr/bin/env python3
"""Generate the optional model row resources from their separately pinned catalogs."""
import argparse
import hashlib
import json
import re
from pathlib import Path
from xml.sax.saxutils import escape

ROOT = Path(__file__).resolve().parents[1]
VENDOR = Path('third_party/zirmeto-ux')
SOURCE = 'cohere/strings.json'
LOCALES = {'en': 'values', 'it': 'values-it', 'fr': 'values-fr', 'es': 'values-es',
           'pt-BR': 'values-pt-rBR', 'pt-PT': 'values-pt-rPT'}
# Android resource name -> (catalog id, placeholders in argument order). zirmeto-ux D-1287 / D-1338, draft copy.
LABELS = {
    'transcript_style': ('settings.transcriptStyle', ()),
    'transcript_style_clean': ('settings.transcriptStyle.clean', ()),
    'transcript_style_verbatim': ('settings.transcriptStyle.verbatim', ()),
    'transcript_style_help': ('settings.transcriptStyle.help', ()),
    'transcript_style_upgrade': ('settings.transcriptStyle.upgrade', ()),

    'model_cohere_nano': ('models.cohereNano.name', ()),
    'model_cohere_nano_short': ('models.cohereNano.description.short', ()),
}
SUMMARY_LABELS = {
    'summary_heading': ('summary.title', ()),
    'summary_generate': ('summary.summarize', ()),
    'summary_regenerate': ('summary.regenerate', ()),
    'summary_generating': ('summary.generating', ()),
    'summary_limited': ('summary.insufficientRam', ()),
    'summary_disk': ('summary.insufficientDisk', ()),
}
SEMANTIC_LABELS = {
    'semantic_name': ('models.semanticSearch.name', ()),
    'semantic_description': ('models.semanticSearch.description.short', ()),
    'semantic_download_failed': ('models.semanticSearch.downloadFailed', ()),
    'semantic_download_offline': ('models.semanticSearch.downloadOffline', ()),
    'semantic_download_timed_out': ('models.semanticSearch.downloadTimedOut', ()),
    'semantic_download_no_space': ('models.semanticSearch.downloadNoSpace', ()),
    'semantic_remove_failed': ('models.semanticSearch.removeFailed', ()),
}
# CLDR `many` (large round numbers) takes the `other` wording in these languages; Android lint asks for it.
MANY = {'it', 'fr', 'es', 'pt-BR', 'pt-PT'}


def android_text(text, arguments, *, literal=False):
    # Android may select `one` for zero (Portuguese), so a singular spelled with a literal 1 keeps its count dynamic.
    if literal and 'n' in arguments and '{n}' not in text:
        text, count = re.subn(r'(?<!\w)1(?!\w)', '{n}', text)
        if count != 1:
            raise ValueError('Shared count plural must carry its count')
    if set(re.findall(r'\{([^{}]+)\}', text)) != set(arguments):
        raise ValueError('Shared string placeholders changed')
    for index, name in enumerate(arguments, start=1):
        text = text.replace('{' + name + '}', f'%{index}$s')
    return escape(text).replace('\n', r'\n').replace("'", "\\'").replace('"', '\\"')


def generated(root, source=SOURCE, labels=LABELS, filename='cohere_nano.xml'):
    raw = (root / VENDOR / source).read_bytes()
    pin = json.loads((root / VENDOR / 'UPSTREAM.json').read_text())
    entry_pin = pin['files'][source]
    if hashlib.sha256(raw).hexdigest() != entry_pin['sha256']:
        raise ValueError('Model catalog differs from pinned SHA-256')
    entries = {entry['id']: entry for entry in json.loads(raw)['entries']}
    for locale, qualifier in LOCALES.items():
        lines = ['<?xml version="1.0" encoding="utf-8"?>',
                 f"<!-- Generated from zirmeto-ux {entry_pin['commit']}; do not edit. -->", '<resources>']
        for name, (identifier, arguments) in labels.items():
            entry = entries[identifier]
            # D117 extends the shared removedFallback message to Android.
            if 'android' not in entry.get('platforms', []) and identifier != 'models.cohereNano.removedFallback':
                raise ValueError(f'Catalog entry is not for Android: {identifier}')
            if set(entry.get('placeholders', {})) != set(arguments):
                raise ValueError(f'Shared placeholder declaration changed: {identifier}')
            if 'plural' in entry:
                forms = dict(entry['plural'] if locale == 'en' else entry['l10n'][locale]['plural'])
                if 'other' not in forms:
                    raise ValueError(f'Missing other plural: {identifier}/{locale}')
                if locale in MANY:
                    forms.setdefault('many', forms['other'])
                lines.append(f'    <plurals name="ui_{name}">')
                for quantity in ('zero', 'one', 'two', 'few', 'many', 'other'):
                    if quantity in forms:
                        value = android_text(forms[quantity], arguments, literal=quantity == 'one')
                        lines.append(f'        <item quantity="{quantity}">{value}</item>')
                lines.append('    </plurals>')
            else:
                text = entry['en'] if locale == 'en' else entry['l10n'][locale]['text']
                lines.append(f'    <string name="ui_{name}">{android_text(text, arguments)}</string>')
        lines.append('</resources>')
        yield root / 'ui/src/main/res' / qualifier / filename, '\n'.join(lines) + '\n'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    semantic = generated(ROOT, 'semantic/strings.json', SEMANTIC_LABELS, 'semantic_search.xml')
    summary = generated(ROOT, 'strings/strings.json', SUMMARY_LABELS, 'summary_actions.xml')
    for path, source in (*generated(ROOT), *semantic, *summary):
        if args.check:
            if not path.exists() or path.read_text() != source:
                raise SystemExit(f'Stale shared resources: {path.relative_to(ROOT)}')
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(source)


if __name__ == '__main__':
    main()
