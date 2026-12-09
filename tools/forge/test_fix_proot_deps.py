#!/usr/bin/env python3
"""A-254: the runpath patch is idempotent and leaves no Termux runpath.

The real payload is ~200 MB and is not in the test job, so this builds small
shared objects with the same dynamic entries the payload has, runs the shipped
script twice, and reads every result back with readelf.
"""
from __future__ import annotations

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "fix-proot-deps.py"
TERMUX = "/data/data/com.termux/files/usr/lib"
JVM_RUNPATH = "$ORIGIN:$ORIGIN/../lib"

# (file name, SONAME, expected runpath after the patch)
LIBS = [
    ("libforge-proot.so", "libforge-proot.so", "$ORIGIN"),
    ("libtalloc.so", "libtalloc.so.2", "$ORIGIN"),
    ("libandroid-shmem.so", "libandroid-shmem.so", "$ORIGIN"),
    ("libjvm.so", "libjvm.so", JVM_RUNPATH),
    ("libjava.so", "libjava.so", JVM_RUNPATH),
    ("libforge-java.so", "libforge-java.so", JVM_RUNPATH),
]


@unittest.skipUnless(
    shutil.which("cc") and shutil.which("readelf"),
    "needs a C compiler and readelf to build a small ELF fixture",
)
class FixProotDepsTest(unittest.TestCase):
    def test_every_library_is_patched_and_a_second_run_is_clean(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "empty.c"
            source.write_text("int vorv_fixture(void) { return 0; }\n", encoding="utf-8")
            for name, soname, _ in LIBS:
                subprocess.run(
                    [
                        "cc", "-shared", "-fPIC", "-Wl,--enable-new-dtags",
                        f"-Wl,-rpath,{TERMUX}", f"-Wl,-soname,{soname}",
                        "-o", str(root / name), str(source),
                    ],
                    check=True, capture_output=True,
                )

            for run in (1, 2):
                result = subprocess.run(
                    [sys.executable, str(SCRIPT), str(root)],
                    capture_output=True, text=True,
                )
                self.assertEqual(
                    0, result.returncode,
                    f"run {run} failed:\n{result.stdout}\n{result.stderr}",
                )
                self.assertIn("payload runpaths: no .so", result.stdout)

            for name, _, expected in LIBS:
                dynamic = subprocess.check_output(
                    ["readelf", "-d", str(root / name)], text=True,
                )
                self.assertNotIn("com.termux", dynamic, f"{name} still names Termux")
                self.assertIn(f"Library runpath: [{expected}]", dynamic, name)

            talloc = subprocess.check_output(
                ["readelf", "-d", str(root / "libtalloc.so")], text=True,
            )
            self.assertIn("Library soname: [libtalloc.so]", talloc)


if __name__ == "__main__":
    unittest.main()
