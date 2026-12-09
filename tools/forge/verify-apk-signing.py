#!/usr/bin/env python3
"""Refuse to publish an APK that cannot install over the one on the phone.

Android accepts an in-place update only when three conditions hold: the
application ID is the same, the signing certificate is the same, and the
versionCode is equal or higher
(https://developer.android.com/google/play/app-updates). A different
certificate forces an uninstall, and an uninstall deletes all app data.

The sideload APK is signed with the committed debug key
`app/vorv-debug.keystore`. `app/vorv-debug.pin` pins that key's certificate
fingerprint and the exact versionCode the build ships. This script checks the
keystore and the finished APK against the pin, so a regenerated key fails here
instead of on the phone, and a versionCode that does not match the pin fails
here before it can ship.

Usage: verify-apk-signing.py <apk>
"""
from __future__ import annotations

import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
KEYSTORE = REPO / "app" / "vorv-debug.keystore"
PIN = REPO / "app" / "vorv-debug.pin"
STOREPASS = "android"
ALIAS = "vorvdebug"
PACKAGE_NAME = "host.vorv"


class Refused(Exception):
    """A condition the phone would refuse, found before the phone sees it."""


def find_android_tool(name: str) -> str | None:
    """Find a build-tools binary under $ANDROID_HOME, newest version first."""
    roots = [
        Path(os.environ[var]) / "build-tools"
        for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT")
        if os.environ.get(var)
    ]
    for root in roots:
        if root.is_dir():
            for version in sorted(root.iterdir(), reverse=True):
                candidate = version / name
                if candidate.is_file():
                    return str(candidate)
    return shutil.which(name)


def find_java_tool(name: str) -> str | None:
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = Path(java_home) / "bin" / name
        if candidate.is_file():
            return str(candidate)
    return shutil.which(name)


def read_pin(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, _, value = line.partition("=")
        values[key.strip()] = value.strip()
    for required in ("cert-sha256", "version-code"):
        if required not in values:
            raise Refused(f"{path} has no {required} line")
    return values


def normalise_digest(text: str) -> str:
    return re.sub(r"[^0-9a-f]", "", text.lower())


def keystore_digest(keytool: str, keystore: Path) -> str:
    result = subprocess.run(
        [
            keytool, "-list", "-v",
            "-keystore", str(keystore),
            "-storepass", STOREPASS,
            "-alias", ALIAS,
        ],
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        raise Refused(
            f"cannot read {keystore.name} (alias {ALIAS}): "
            f"{(result.stderr or result.stdout).strip()}"
        )
    match = re.search(r"SHA256:\s*([0-9A-Fa-f:]+)", result.stdout)
    if not match:
        raise Refused(f"keytool printed no SHA-256 fingerprint for {keystore.name}")
    return normalise_digest(match.group(1))


def parse_signer_digest(output: str) -> str:
    """Read the signer's SHA-256 digest from apksigner --print-certs output.

    Build-tools 36 and earlier print `Signer #1 certificate SHA-256 digest:`.
    Build-tools 37 names the scheme instead: `V2 Signer: certificate SHA-256
    digest:` and `V3.0 Signer: certificate SHA-256 digest:`. Both forms are
    accepted. A rotated key reports two different certificates; that is
    refused here rather than guessed, because the pin is one identity.
    """
    digests = {
        normalise_digest(match)
        for match in re.findall(
            r"certificate SHA-256 digest:\s*([0-9a-fA-F]+)",
            output,
            re.IGNORECASE,
        )
    }
    if not digests:
        detail = output.strip().splitlines()
        raise Refused(
            "apksigner printed no signer digest"
            + (f": {detail[0]}" if detail else "")
        )
    if len(digests) > 1:
        raise Refused(
            "apksigner reported more than one signer certificate "
            f"({', '.join(sorted(digests))}); this is not the single-key "
            "sideload build"
        )
    return digests.pop()


def apk_digest(apksigner: str, apk: Path) -> str:
    result = subprocess.run(
        [apksigner, "verify", "--print-certs", str(apk)],
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        detail = (result.stderr or result.stdout).strip().splitlines()
        raise Refused(
            f"apksigner refused {apk.name}: "
            + (detail[0] if detail else "no verification detail")
        )
    try:
        return parse_signer_digest(result.stdout + "\n" + result.stderr)
    except Refused as refusal:
        raise Refused(f"{apk.name}: {refusal}") from None


def apk_identity(aapt2: str, apk: Path) -> tuple[str, int]:
    result = subprocess.run(
        [aapt2, "dump", "badging", str(apk)],
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        raise Refused(f"aapt2 cannot read {apk.name}: {(result.stderr or result.stdout).strip()}")
    match = re.search(
        r"^package: name='([^']+)' versionCode='([^']*)'",
        result.stdout,
        re.MULTILINE,
    )
    if not match:
        raise Refused(f"{apk.name} has no readable package name and versionCode")
    name, code = match.group(1), match.group(2)
    if not code.isdigit():
        raise Refused(f"{apk.name} has no numeric versionCode (got {code!r})")
    return name, int(code)


def short(digest: str) -> str:
    return ":".join(digest[i:i + 2] for i in range(0, len(digest), 2))


def check(apk: Path) -> None:
    pin = read_pin(PIN)
    wanted = normalise_digest(pin["cert-sha256"])
    pinned_code = int(pin["version-code"])

    if not KEYSTORE.is_file():
        raise Refused(
            f"{KEYSTORE.relative_to(REPO)} is missing. CI would sign with a "
            "different key, and every installed build would need an uninstall "
            "(which deletes app data). Restore it from git."
        )
    keytool = find_java_tool("keytool")
    if not keytool:
        raise Refused("keytool not found (set JAVA_HOME or install a JDK)")
    actual_key = keystore_digest(keytool, KEYSTORE)
    if actual_key != wanted:
        raise Refused(
            "the debug key in app/vorv-debug.keystore is not the pinned update "
            f"key:\n  pinned {short(wanted)}\n  actual {short(actual_key)}\n"
            "Every installed build is signed with the pinned key. Restore the "
            "committed keystore, or accept one uninstall and update the pin."
        )

    if not apk.is_file():
        raise Refused(f"{apk} does not exist")
    apksigner = find_android_tool("apksigner")
    aapt2 = find_android_tool("aapt2")
    if not apksigner or not aapt2:
        raise Refused("apksigner/aapt2 not found (set ANDROID_HOME)")

    signed_by = apk_digest(apksigner, apk)
    if signed_by != wanted:
        raise Refused(
            f"{apk.name} is not signed with the pinned update key:\n"
            f"  pinned {short(wanted)}\n  actual {short(signed_by)}\n"
            "Android would refuse to install it over the current app, and an "
            "uninstall would delete app data."
        )

    package, version_code = apk_identity(aapt2, apk)
    if package != PACKAGE_NAME:
        raise Refused(
            f"{apk.name} has package {package}, not {PACKAGE_NAME}. Android "
            "treats it as another app, not an update."
        )
    if version_code != pinned_code:
        raise Refused(
            f"{apk.name} has versionCode {version_code}, but "
            f"app/vorv-debug.pin pins {pinned_code}. The pin is exact so it "
            "cannot go stale: a lower versionCode is a downgrade Android "
            "refuses, and a higher one would ship while the pin still names "
            "the old number. Set versionCode in app/build.gradle.kts and "
            "version-code in the pin to the same number in one commit."
        )

    print(
        f"{apk.name}: package {package}, versionCode {version_code}, signed "
        f"with the pinned update key {short(wanted)}"
    )


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print("usage: verify-apk-signing.py <apk>", file=sys.stderr)
        return 2
    try:
        check(Path(argv[1]))
    except Refused as refusal:
        print(f"REFUSED: {refusal}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
