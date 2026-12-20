"""The only speech weights allowed in a distribution APK."""

import hashlib

PINS = {
    'assets/speech/cohere-transcribe-2.0-nano-Q4_K_M.gguf.zst': (
        297453684, '6cd765b832c189f93eedbc28c309ec7e38c057d359ca43e955660237a2848ef7',
    ),
    'assets/speech/silero_vad.onnx.zst': (
        1914337, '6f3f95fb26aa9f1b4418ff4f49463d6e6cf1ee0bd7a9f276ffe6d7b032435e78',
    ),
}


def check_apk_models(apk, pins=PINS):
    seen = set()
    for entry in apk.infolist():
        name = entry.filename
        if name in pins:
            size, sha = pins[name]
            if name in seen or entry.file_size != size or entry.compress_type != 0:
                raise ValueError(f'Duplicate, compressed or wrong size: {name}')
            digest = hashlib.sha256()
            with apk.open(entry) as source:
                while block := source.read(65536):
                    digest.update(block)
            if digest.hexdigest() != sha:
                raise ValueError(f'Included model integrity mismatch: {name}')
            seen.add(name)
        elif name.endswith(('.onnx', '.cact', '.gguf', '.zst', '.tflite', '.keystore')) or (
            name.startswith('lib/') and ('whistle' in name or 'needle' in name)
        ):
            raise ValueError(f'Unexpected model, worker or signing entry: {name}')
    if seen != set(pins):
        raise ValueError('Missing bundled speech assets')
