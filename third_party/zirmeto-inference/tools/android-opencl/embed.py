"""Store the pinned OpenCL source as a separate zlib stream per kernel."""

from pathlib import Path
import sys
import zlib


def embed(src, dst):
    # Match the text-mode line endings in ggml's original embed_kernel.py.
    plain = src.read_text(encoding="utf-8").encode("utf-8")
    compressed = zlib.compress(plain, level=9)
    with dst.open("w", encoding="ascii") as out:
        print("zi_opencl::unpack(", file=out)
        for offset in range(0, len(compressed), 32):
            chunk = compressed[offset:offset + 32]
            print('    "' + "".join(f"\\x{byte:02x}" for byte in chunk) + '"', file=out)
        print(f"    , {len(compressed)}, {len(plain)})", file=out)


if __name__ == "__main__":
    embed(Path(sys.argv[1]), Path(sys.argv[2]))
