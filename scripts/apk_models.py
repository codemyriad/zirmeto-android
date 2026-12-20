"""Verify that distribution APKs and AABs contain no bundled speech weights, retired Whistle libs, or signing keys."""

PINS = {}


def check_apk_models(apk, pins=PINS):
    if pins:
        raise ValueError('Bundled speech weights are forbidden in distribution APKs and AABs (D-1664)')
    for entry in apk.infolist():
        name = entry.filename
        if (
            name.endswith(('.onnx', '.cact', '.gguf', '.zst', '.tflite', '.keystore'))
            or name.startswith('assets/speech/')
            or (name.startswith('lib/') and ('whistle' in name or 'needle' in name))
        ):
            raise ValueError(f'Unexpected model, worker or signing entry: {name}')
