"""Reject model weights in standalone APKs, ABI splits, Play modules and asset packs."""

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


if __name__ == '__main__':
    for path in sys.argv[1:]:
        with zipfile.ZipFile(path) as archive:
            check_apk_models(archive)
