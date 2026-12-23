"""Run the Pixel pack installer against a temporary phone directory."""

import hashlib
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

STAGE = Path(__file__).resolve().parents[2] / "tools/pixel-encoder/stage-app.sh"
BUILD = "brand/device/phone:17/RELEASE/1:user/release-keys"
UPDATED = BUILD.replace("/1:", "/2:")

ADB = r"""#!/usr/bin/env bash
set -eu
[[ "$1 $2 $3" == "-s phone shell" ]]
shift 3
case "$*" in
    "getprop ro.product.model") echo 'Pixel 10' ;;
    "getprop ro.build.fingerprint") echo "$BUILD" ;;
    *)
        pidof() { return 1; }
        run-as() {
            test "$1" = io.codemyriad.zirmeto.debug || exit 1
            shift
            (cd "$PHONE" && "$@")
        }
        command=$*
        export -f pidof run-as
        bash -c "${command//\/data\/local\/tmp/$PHONE}"
        ;;
esac
"""


class PixelStagingTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        adb = self.root / "adb"
        adb.write_text(ADB)
        adb.chmod(0o700)
        self.cache = self.root / "cache"
        self.pack = self.root / "no_backup/tensor-g5-192"
        self.ready = self.pack / "ready"
        for stage in ["pre", *map(str, range(24)), "boundary"]:
            folder = self.cache / stage / "key"
            folder.mkdir(parents=True)
            (folder / "stage.tflite").write_text(stage)

    def stage(self, current, success=True):
        result = subprocess.run(
            ["bash", STAGE, "phone", "/data/local/tmp/cache"],
            env=dict(os.environ, PATH=f"{self.root}:{os.environ['PATH']}", PHONE=str(self.root), BUILD=current),
            cwd=self.root, capture_output=True, text=True, timeout=30,
        )
        self.assertEqual(result.returncode == 0, success, result.stdout + result.stderr)

    def test_build_change_requires_recompilation_and_separates_cached_results(self):
        stamp = self.cache / "compile-build"
        self.stage(BUILD, success=False)
        self.assertFalse(self.ready.exists())
        stamp.write_text(BUILD + "\n")
        self.stage(BUILD)
        original = self.ready.read_text()
        installed = self.pack / original
        self.assertEqual(original, hashlib.sha256((installed / "sums").read_bytes()).hexdigest())
        self.assertEqual((installed / "build.sha256").read_text(), hashlib.sha256(BUILD.encode()).hexdigest())
        self.assertEqual(len(list(installed.glob("*.tflite"))), 26)
        self.stage(UPDATED, success=False)
        self.assertEqual(self.ready.read_text(), original)
        self.assertTrue(installed.exists())

        # Even if the compiler produces byte-identical graphs on the new OS,
        # the app must use a separate recognition cache.
        stamp.write_text(UPDATED + "\n")
        self.stage(UPDATED)
        self.assertNotEqual(self.ready.read_text(), original)
        self.assertFalse(installed.exists())

    def test_incomplete_rebuild_does_not_replace_the_active_pack(self):
        stamp = self.cache / "compile-build"
        stamp.write_text(BUILD + "\n")
        self.stage(BUILD)
        original = self.ready.read_bytes()
        stamp.write_text(UPDATED + "\n")
        (self.cache / "boundary/key/stage.tflite").unlink()
        self.stage(UPDATED, success=False)
        self.assertEqual(self.ready.read_bytes(), original)
        self.assertEqual(list(self.pack.glob("tmp.*")), [])
