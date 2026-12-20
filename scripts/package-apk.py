#!/usr/bin/env python3
"""Name CI's APK (and, on tags, the Play bundle) from Android's generated metadata and reject mismatched tags."""
import hashlib
import json
import os
import re
import shutil
import subprocess
import zipfile
from pathlib import Path

from apk_compatibility import check_apk_compatibility
from apk_models import check_apk_models
from play_changelog import utf16_units


def check_signed_release(apk_source, sdk, expected):
    """Apply certificate and non-debuggable checks to every APK we stage."""
    certificate = subprocess.check_output([str(sdk / 'apksigner'), 'verify', '--print-certs',
                                           str(apk_source)], text=True)
    if f'Signer #1 certificate SHA-256 digest: {expected}' not in certificate.splitlines():
        raise SystemExit('APK signing certificate does not match the release key')
    manifest = subprocess.check_output([str(sdk / 'aapt'), 'dump', 'xmltree', str(apk_source),
                                       'AndroidManifest.xml'], text=True)
    if any('android:debuggable' in line and '0xffffffff' in line for line in manifest.splitlines()):
        raise SystemExit('Release APK must not be debuggable')


variant = os.environ.get('APK_VARIANT', 'debug')
if variant not in {'debug', 'release'}:
    raise SystemExit('APK_VARIANT must be debug or release')
output = Path('app/build/outputs/apk') / variant
metadata = json.loads((output / 'output-metadata.json').read_text())
element, = [item for item in metadata['elements'] if not item['filters']]
version = element['versionName']
if os.environ.get('IS_TAG') == 'true' and os.environ['TAG'] != f'v{version}':
    raise SystemExit(f'Tag does not match APK version {version}')
source = output / element['outputFile']
with zipfile.ZipFile(source) as apk:
    names = apk.namelist()
    for required in ['assets/licenses/Zirmeto-GPL-3.0.txt', 'assets/licenses/THIRD_PARTY_NOTICES.md']:
        if required not in names:
            raise SystemExit(f'APK is missing {required}')
    check_apk_models(apk)
    if os.environ.get('IS_TAG') == 'true':
        # The Licenses screen shows these files. Merge notes ("TODO(") belong in files that do not ship.
        for name in names:
            if name.startswith('assets/licenses/') and name.endswith('.md') and b'TODO(' in apk.read(name):
                raise SystemExit(f'{name} in the APK contains a TODO( note')
libraries = check_apk_compatibility(source)
print(f'Checked {libraries} native libraries: 64-bit ABI and 16 KB ELF/ZIP alignment')
if os.environ.get('IS_TAG') == 'true':
    if variant != 'release':
        raise SystemExit('Tagged APK must use the release build type')
    sdk = Path(os.environ['ANDROID_HOME']) / 'build-tools' / '36.0.0'
    expected = Path('scripts/release-signing-cert.sha256').read_text().strip()
    if not re.fullmatch('[0-9a-f]{64}', expected):
        raise SystemExit('scripts/release-signing-cert.sha256 has no certificate digest of the release key')
    check_signed_release(source, sdk, expected)
destination = Path('dist')
destination.mkdir(exist_ok=True)
name = f'zirmeto-android-{version}.apk'
shutil.copyfile(output / element['outputFile'], destination / name)
checksum = hashlib.sha256((destination / name).read_bytes()).hexdigest()
(destination / f'{name}.sha256').write_text(f'{checksum}  {name}\n')
# Validate and stage every ABI APK too; the universal remains available for existing install scripts.
for split in metadata['elements']:
    if not split['filters']:
        continue
    abi, = [item['value'] for item in split['filters'] if item['filterType'] == 'ABI']
    split_source = output / split['outputFile']
    with zipfile.ZipFile(split_source) as apk:
        check_apk_models(apk)
    check_apk_compatibility(split_source, {abi})
    if os.environ.get('IS_TAG') == 'true':
        check_signed_release(split_source, sdk, expected)
    split_name = f'zirmeto-android-{version}-{abi}.apk'
    shutil.copyfile(split_source, destination / split_name)
    split_sha = hashlib.sha256((destination / split_name).read_bytes()).hexdigest()
    (destination / f'{split_name}.sha256').write_text(f'{split_sha}  {split_name}\n')
shutil.copyfile('THIRD_PARTY_NOTICES.md', destination / 'THIRD_PARTY_NOTICES.md')
# R8 renames classes in the release APK; keep its mapping so crash traces can be decoded.
mapping = Path('app/build/outputs/mapping') / variant / 'mapping.txt'
if variant == 'release':
    if not mapping.is_file():
        raise SystemExit(f'Release build has no R8 mapping at {mapping}')
    mapping_name = f'zirmeto-android-{version}-mapping.txt'
    shutil.copyfile(mapping, destination / mapping_name)
    mapping_checksum = hashlib.sha256((destination / mapping_name).read_bytes()).hexdigest()
    (destination / f'{mapping_name}.sha256').write_text(f'{mapping_checksum}  {mapping_name}\n')

# The bundle for Google Play goes to play/, not dist/: the GitHub release attaches everything in dist/.
if os.environ.get('IS_TAG') == 'true':
    bundle = Path('app/build/outputs/bundle/release/app-release.aab')
    if not bundle.is_file():
        raise SystemExit(f'Tag build has no bundle at {bundle}')
    with zipfile.ZipFile(bundle) as archive:
        check_apk_models(archive)
    # keytool prints the certificate of the signed bundle; the digest is in upper case with colons.
    printed = subprocess.check_output(['keytool', '-printcert', '-jarfile', str(bundle)], text=True)
    digests = {line.split(':', 1)[1].strip().replace(':', '').lower()
               for line in printed.splitlines() if line.strip().startswith('SHA256:')}
    if digests != {expected}:
        raise SystemExit('Bundle signing certificate does not match the release key')
    play = Path('play')
    play.mkdir(exist_ok=True)
    shutil.copyfile(bundle, play / f'zirmeto-android-{version}.aab')
    shutil.copyfile(mapping, play / 'mapping.txt')
    # Play shows at most 500 characters of release notes per language.
    notes = Path('metadata/en-US/changelogs') / f'{element["versionCode"]}.txt'
    if not notes.is_file():
        raise SystemExit(f'Tag build has no Play release notes at {notes}')
    (play / 'whatsnew').mkdir(exist_ok=True)
    for notes in sorted(Path('metadata').glob(f'*/changelogs/{element["versionCode"]}.txt')):
        if utf16_units(notes.read_text().strip()) > 500:
            raise SystemExit(f'{notes} is longer than the 500 UTF-16 units that Play accepts')
        locale = notes.parent.parent.name
        shutil.copyfile(notes, play / 'whatsnew' / f'whatsnew-{locale}')
