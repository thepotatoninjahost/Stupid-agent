#!/usr/bin/env python3
"""The pinned-jar fetch verifies bytes and never copies an unverified file.

A file:// URL keeps the test offline while it exercises the same download,
digest and cache path the build uses.
"""
from __future__ import annotations

import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "fetch-maven.py"
PAYLOAD = b"a pinned compiler jar\n"


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def run(manifest: Path, cache: Path, out: Path) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPT), str(manifest), str(cache), str(out)],
        capture_output=True,
        text=True,
    )


class FetchMavenTest(unittest.TestCase):
    def test_a_file_url_is_verified_and_the_cache_is_reused(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "source.jar"
            source.write_bytes(PAYLOAD)
            manifest = root / "manifest.json"
            manifest.write_text(
                json.dumps(
                    {
                        "mavenFiles": [
                            {
                                "as": "compiler.jar",
                                "url": source.as_uri(),
                                "sha256": sha256(PAYLOAD),
                            }
                        ]
                    }
                ),
                encoding="utf-8",
            )
            cache = root / "cache"
            out = root / "out"

            first = run(manifest, cache, out)
            self.assertEqual(0, first.returncode, first.stderr)
            self.assertEqual(PAYLOAD, (out / "compiler.jar").read_bytes())

            # The source is gone, so a second success proves the verified
            # cache was reused rather than downloaded again.
            source.unlink()
            second = run(manifest, cache, out)
            self.assertEqual(0, second.returncode, second.stderr)
            self.assertEqual(PAYLOAD, (out / "compiler.jar").read_bytes())

    def test_a_bad_digest_is_refused_and_nothing_reaches_the_output(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "source.jar"
            source.write_bytes(PAYLOAD)
            manifest = root / "manifest.json"
            manifest.write_text(
                json.dumps(
                    {
                        "mavenFiles": [
                            {
                                "as": "compiler.jar",
                                "url": source.as_uri(),
                                "sha256": sha256(b"different bytes"),
                            }
                        ]
                    }
                ),
                encoding="utf-8",
            )
            cache = root / "cache"
            out = root / "out"

            result = run(manifest, cache, out)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("REFUSED", result.stderr)
            self.assertFalse((out / "compiler.jar").exists())
            self.assertFalse((cache / "compiler.jar").exists())
            self.assertFalse((cache / "compiler.jar.part").exists())


if __name__ == "__main__":
    unittest.main()
