"""Reject model weights in standalone APKs, ABI splits, Play modules and asset packs."""

import re
import sys
import zipfile


def check_apk_models(apk):
    for entry in apk.infolist():
        name = entry.filename.lower()
        if name.endswith(('.onnx', '.cact', '.gguf', '.zst', '.tflite', '.keystore', '.safetensors')) or (
            '/lib/' in '/' + name and ('whistle' in name or 'needle' in name)
        ) or '/assets/speech/' in '/' + name or entry.file_size in (297453684, 334728224):
            raise ValueError(f'Unexpected model, worker or signing entry: {name}')
        if name.endswith('.apk'):
            with apk.open(entry) as stream, zipfile.ZipFile(stream) as split:
                check_apk_models(split)


def check_optional_driver(manifest):
    """Check aapt's merged XML tree. A required driver would hide the app on other phones."""
    entries = [item for item in re.split(r'^ *E: ', manifest, flags=re.MULTILINE)
               if item.startswith('uses-native-library ') and
               re.search(r'android:name\(0x[0-9a-f]+\)="libOpenCL\.so"', item)]
    if len(entries) != 1 or not re.search(
            r'android:required\(0x[0-9a-f]+\)=\(type 0x12\)0x0\s*$', entries[0], re.MULTILINE):
        raise ValueError('The release manifest must declare libOpenCL.so as optional')


def check_gpu_libraries(archive, include_worker, *, bundle=False):
    """The device supplies its GPU driver. Only Arm64 can use the optional worker."""
    root = 'base/' if bundle else ''
    worker = 'libzirmeto_opencl.so'
    expected = [root + 'lib/arm64-v8a/' + worker] if include_worker else []
    gpu = {worker, 'libzirmeto_xclipse.so', 'libOpenCL.so', 'libvulkan.so'}
    actual = [name for name in archive.namelist() if name.rsplit('/', 1)[-1] in gpu]
    if actual != expected:
        raise ValueError(f'Unexpected GPU libraries {actual}, expected {expected}')


if __name__ == '__main__':
    for path in sys.argv[1:]:
        with zipfile.ZipFile(path) as archive:
            check_apk_models(archive)
            if path.endswith('.aab'):
                check_gpu_libraries(archive, True, bundle=True)
