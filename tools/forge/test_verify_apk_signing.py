#!/usr/bin/env python3
"""The update-key gate must accept the committed key and refuse any other.

Android accepts an in-place update only when the signing certificate is the
same and the versionCode is equal or higher
(https://developer.android.com/google/play/app-updates). This builds tiny
signed APKs, so it runs without the 200 MB payload, and proves both refusals
that would otherwise surface on the phone as "App not installed".
"""
from __future__ import annotations

import importlib.util
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "verify-apk-signing.py"
REPO = HERE.parents[1]

_spec = importlib.util.spec_from_file_location("verify_apk_signing", SCRIPT)
assert _spec and _spec.loader
gate = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gate)

# The fixtures must follow the pin, not a number typed here: a hardcoded 84
# made three tests fail on the commit that moved the pin to 85, which would
# have looked like a defect in the gate instead of a stale test.
PINNED = int(gate.read_pin(gate.PIN)["version-code"])

MANIFEST = """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="{package}"
    android:versionCode="{version_code}"
    android:versionName="0.0.1">
    <uses-sdk android:minSdkVersion="31" android:targetSdkVersion="35" />
</manifest>
"""


def android_jar() -> Path | None:
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(var)
        if not root:
            continue
        platforms = Path(root) / "platforms"
        if platforms.is_dir():
            jars = sorted(platforms.glob("*/android.jar"), reverse=True)
            if jars:
                return jars[0]
    return None


def build_apk(
    tmp: Path,
    name: str,
    keystore: Path,
    alias: str,
    password: str,
    *,
    version_code: int = PINNED,
    package: str = "host.vorv",
) -> Path:
    manifest = tmp / f"{name}.xml"
    manifest.write_text(
        MANIFEST.format(package=package, version_code=version_code),
        encoding="utf-8",
    )
    unsigned = tmp / f"{name}-unsigned.apk"
    aapt2 = gate.find_android_tool("aapt2")
    apksigner = gate.find_android_tool("apksigner")
    jar = android_jar()
    assert aapt2 and apksigner and jar
    subprocess.run(
        [aapt2, "link", "-o", str(unsigned), "-I", str(jar), "--manifest", str(manifest)],
        check=True,
        capture_output=True,
        text=True,
    )
    signed = tmp / f"{name}.apk"
    subprocess.run(
        [
            apksigner, "sign",
            "--ks", str(keystore),
            "--ks-pass", f"pass:{password}",
            "--ks-key-alias", alias,
            "--key-pass", f"pass:{password}",
            "--min-sdk-version", "31",
            "--out", str(signed),
            str(unsigned),
        ],
        check=True,
        capture_output=True,
        text=True,
    )
    return signed


def run_gate(apk: Path) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPT), str(apk)],
        capture_output=True,
        text=True,
    )


class SignerDigestParserTest(unittest.TestCase):
    """No SDK needed: this pins the two output shapes apksigner has used."""

    def test_both_apksigner_formats_are_read(self) -> None:
        # Build-tools 37 renamed the line to the signing scheme. The CI runner
        # picked 37 while the local SDK still had 36, so the old parser said
        # "printed no signer digest" on every APK.
        digest = "e2" * 32
        old_form = f"Signer #1 certificate SHA-256 digest: {digest}"
        scheme_form = (
            f"V2 Signer: certificate SHA-256 digest: {digest}\n"
            f"V3.0 Signer: certificate SHA-256 digest: {digest}"
        )
        self.assertEqual(digest, gate.parse_signer_digest(old_form))
        self.assertEqual(digest, gate.parse_signer_digest(scheme_form))
        with self.assertRaises(gate.Refused):
            gate.parse_signer_digest("Signer #1 certificate DN: CN=Android Debug")

    def test_a_rotated_key_is_refused_rather_than_guessed(self) -> None:
        text = (
            "V2 Signer: certificate SHA-256 digest: " + "aa" * 32 + "\n"
            "V3.0 Signer: certificate SHA-256 digest: " + "bb" * 32
        )
        with self.assertRaises(gate.Refused):
            gate.parse_signer_digest(text)


@unittest.skipUnless(
    gate.find_android_tool("aapt2")
    and gate.find_android_tool("apksigner")
    and gate.find_java_tool("keytool")
    and android_jar(),
    "Android build-tools and a JDK are needed to build the signed fixtures",
)
class UpdateKeyGateTest(unittest.TestCase):
    def test_the_committed_key_is_accepted(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = build_apk(
                Path(tmp), "good",
                REPO / "app" / "vorv-debug.keystore", "vorvdebug", "android",
            )
            result = run_gate(apk)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("signed with the pinned update key", result.stdout)

    def test_a_different_key_is_refused(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            other = root / "other.keystore"
            keytool = gate.find_java_tool("keytool")
            assert keytool
            subprocess.run(
                [
                    keytool, "-genkeypair",
                    "-keystore", str(other),
                    "-storepass", "changeit",
                    "-keypass", "changeit",
                    "-alias", "other",
                    "-keyalg", "RSA",
                    "-keysize", "2048",
                    "-validity", "10000",
                    "-dname", "CN=Other",
                ],
                check=True,
                capture_output=True,
                text=True,
            )
            apk = build_apk(root, "other-key", other, "other", "changeit")
            result = run_gate(apk)
            self.assertEqual(1, result.returncode, result.stdout)
            self.assertIn("not signed with the pinned update key", result.stderr)
            self.assertIn("delete app data", result.stderr)

    def test_a_version_downgrade_is_refused(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = build_apk(
                Path(tmp), "downgrade",
                REPO / "app" / "vorv-debug.keystore", "vorvdebug", "android",
                version_code=PINNED - 1,
            )
            result = run_gate(apk)
            self.assertEqual(1, result.returncode, result.stdout)
            self.assertIn(f"has versionCode {PINNED - 1}", result.stderr)
            self.assertIn(f"pins {PINNED}", result.stderr)

    def test_a_version_above_the_pin_is_refused(self) -> None:
        # The pin is exact, not a floor. A higher build would ship while the
        # pin still names the old number, so the pin could go stale and a later
        # build could pass with a versionCode below what is on the phone.
        with tempfile.TemporaryDirectory() as tmp:
            apk = build_apk(
                Path(tmp), "above-pin",
                REPO / "app" / "vorv-debug.keystore", "vorvdebug", "android",
                version_code=PINNED + 1,
            )
            result = run_gate(apk)
            self.assertEqual(1, result.returncode, result.stdout)
            self.assertIn(f"has versionCode {PINNED + 1}", result.stderr)
            self.assertIn(f"pins {PINNED}", result.stderr)

    def test_another_package_is_refused(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = build_apk(
                Path(tmp), "other-package",
                REPO / "app" / "vorv-debug.keystore", "vorvdebug", "android",
                package="com.example.other",
            )
            result = run_gate(apk)
            self.assertEqual(1, result.returncode, result.stdout)
            self.assertIn("Android treats it as another app", result.stderr)


if __name__ == "__main__":
    unittest.main()
