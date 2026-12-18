#!/usr/bin/env python3
"""Resolve and check the Debian guest toolchain closure.

The guest only runs two Debian binaries from the toolchain plan: `aapt` and
`javac` (from `openjdk-17-jdk-headless`).  Signing is done by the SDK's
`apksigner.jar` through the app's own JVM; `zipalign` has no caller.  Resolving
the apt dependency closure from those two roots keeps a GUI JRE, GTK/X11 and
unused tools out of the phone download.

Usage:
  python3 tools/forge/resolve-toolchain.py --packages-file Packages.gz
  python3 tools/forge/resolve-toolchain.py --packages-file Packages.gz --write

Only the Python standard library is used.  `--write` rewrites the three package
inventories from the Packages index; without it the script checks the tree.
"""

from __future__ import annotations

import argparse
import gzip
import json
import re
import sys
from pathlib import Path

ROOTS = ["aapt", "openjdk-17-jdk-headless"]

# Packages A-258 removed.  These must never come back through a root change.
BANNED = {
    "default-jre",
    "default-jre-headless",
    "openjdk-17-jre",
    "libgtk2.0-0",
    "libgtk2.0-common",
    "libgtk-3-0",
    "adwaita-icon-theme",
    "libgl1",
    "libgl1-mesa-dri",
    "libllvm15",
    "zipalign",
    "apksigner",
}

ROOT_DIR = Path(__file__).resolve().parents[2]
MANIFEST = ROOT_DIR / "tools/forge/runtime-manifest.json"
CLOSURE = ROOT_DIR / "tools/forge/toolchain-packages.json"
ASSET = ROOT_DIR / "app/src/main/assets/forge/linux/toolchain.json"

DEP_SPLIT = re.compile(r",\s*")


def parse_packages(path: Path) -> tuple[dict[str, dict[str, str]], dict[str, list[str]]]:
    opener = gzip.open if path.suffix == ".gz" else open
    packages: dict[str, dict[str, str]] = {}
    provides: dict[str, list[str]] = {}
    cur: dict[str, str] = {}

    def flush() -> None:
        if not cur:
            return
        name = cur.get("Package")
        if not name:
            return
        packages[name] = dict(cur)
        for raw in cur.get("Provides", "").split(","):
            provided = raw.strip().split(" ")[0].split(":")[0]
            if provided:
                providers = provides.setdefault(provided, [])
                if name not in providers:
                    providers.append(name)

    with opener(path, "rt", encoding="utf-8", errors="replace") as f:
        for line in f:
            line = line.rstrip("\n")
            if not line:
                flush()
                cur = {}
            elif ": " in line:
                key, value = line.split(": ", 1)
                cur[key] = value
    flush()
    return packages, provides


def dependency_groups(raw: str) -> list[list[str]]:
    groups: list[list[str]] = []
    for part in DEP_SPLIT.split(raw or ""):
        part = part.strip()
        if not part:
            continue
        alts = []
        for alt in part.split("|"):
            name = re.split(r"\s|\(", alt.strip())[0].split(":")[0]
            if name:
                alts.append(name)
        if alts:
            groups.append(alts)
    return groups


def resolve(
    roots: list[str],
    packages: dict[str, dict[str, str]],
    provides: dict[str, list[str]],
) -> dict[str, dict[str, str]]:
    seen: dict[str, dict[str, str]] = {}
    stack = list(roots)
    while stack:
        wanted = stack.pop()
        name = wanted if wanted in packages else (provides.get(wanted) or [None])[0]
        if name is None or name not in packages:
            raise SystemExit(f"unresolved dependency: {wanted}")
        if name in seen:
            continue
        pkg = packages[name]
        seen[name] = pkg
        deps = dependency_groups(pkg.get("Pre-Depends", "")) + dependency_groups(
            pkg.get("Depends", "")
        )
        for alts in deps:
            pick = next((a for a in alts if a in packages or a in provides), alts[0])
            if pick not in seen:
                stack.append(pick)
    return seen


def rows_from(
    closure: dict[str, dict[str, str]],
    order: tuple[str, ...] = ("name", "version", "size", "sha256", "url"),
) -> list[dict[str, object]]:
    rows: list[dict[str, object]] = []
    for name in sorted(closure):
        pkg = closure[name]
        values = {
            "name": name,
            "version": pkg["Version"],
            "size": int(pkg["Size"]),
            "sha256": pkg["SHA256"],
            "url": "https://deb.debian.org/debian/" + pkg["Filename"],
        }
        rows.append({k: values[k] for k in order})
    return rows


def read_json(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def write_json(path: Path, data: dict, indent: int, trailing_newline: bool) -> None:
    text = json.dumps(data, indent=indent)
    if trailing_newline:
        text += "\n"
    path.write_text(text, encoding="utf-8")


def manifest_rows(manifest: dict) -> list[dict]:
    return manifest["linuxSystem"]["toolchain"]["packages"]


def write_tree(closure: dict[str, dict[str, str]]) -> None:
    recorded_rows = rows_from(closure)
    manifest_order = rows_from(closure, ("name", "version", "url", "sha256", "size"))
    total = sum(int(r["size"]) for r in recorded_rows)
    total_mb = round(total / 1_000_000)

    manifest = read_json(MANIFEST)
    linux = manifest["linuxSystem"]
    linux["why"] = (
        "proot runs an unprivileged userland by interposing on syscalls, so the "
        "guest sees a root filesystem that is really a folder in Vorv's storage. "
        "Debian, not Alpine, because Android's build tools are glibc binaries: "
        "Debian ships aapt and openjdk-17 for arm64 natively (research: "
        "docs/research/linux-choice.md). Alpine's musl cannot run them."
    )
    tc = linux["toolchain"]
    tc["what"] = (
        "The Android build tools used inside the guest: aapt and openjdk-17 "
        "(javac/java), plus every library their apt dependency closure needs, "
        "fetched once on first setup and unpacked into the guest. Payloads are "
        "Debian .deb archives, each checked against the sha256 apt published for it."
    )
    tc["where"] = (
        f"On the phone, at run time \u2014 {total_mb} MB of .deb files is too much "
        "to ship inside the APK."
    )
    tc["packages"] = manifest_order
    tc["resolvedClosure"] = (
        "tools/forge/toolchain-packages.json lists the full apt-resolved dependency "
        f"closure ({len(recorded_rows)} packages) of the roots "
        f"{', '.join(ROOTS)}."
    )
    tc["totalBytes"] = total
    write_json(MANIFEST, manifest, indent=2, trailing_newline=True)

    recorded = read_json(CLOSURE)
    recorded = {
        "what": (
            "Debian 12 (bookworm) arm64 build-toolchain closure: aapt and "
            "openjdk-17-jdk-headless (javac/java) and every library they link "
            "against, resolved from Debian's arm64 Packages index."
        ),
        "suite": "debian-12-bookworm",
        "generator": (
            "tools/forge/resolve-toolchain.py: Depends/Pre-Depends closure against "
            f"the roots {', '.join(ROOTS)}"
        ),
        "architecture": "arm64",
        "total": len(recorded_rows),
        "packages": recorded_rows,
        "recorded": recorded.get("recorded", "2026-12-18"),
    }
    write_json(CLOSURE, recorded, indent=1, trailing_newline=True)

    asset = {
        "what": (
            "Debian bookworm arm64 build toolchain for the guest: aapt and "
            "openjdk-17-jdk-headless dependency closure"
        ),
        "packages": manifest_order,
    }
    write_json(ASSET, asset, indent=1, trailing_newline=False)


def check(closure: dict[str, dict[str, str]]) -> list[str]:
    problems: list[str] = []
    expected = rows_from(closure)
    by_name = {r["name"]: r for r in expected}
    expired = sorted(BANNED)
    for name in expired:
        if name in closure:
            problems.append(f"unused package is still in the closure: {name}")
    for root in ROOTS:
        if root not in closure:
            problems.append(f"required root is missing from the closure: {root}")

    manifest = read_json(MANIFEST)
    recorded = read_json(CLOSURE)
    asset = read_json(ASSET)
    tc = manifest["linuxSystem"]["toolchain"]
    for label, rows in (
        ("runtime-manifest", manifest_rows(manifest)),
        ("toolchain-packages", recorded.get("packages", [])),
        ("asset toolchain.json", asset.get("packages", [])),
    ):
        if rows != expected:
            problems.append(f"{label} does not match the resolved closure ({len(rows)} vs {len(expected)})")

    total = sum(int(r["size"]) for r in expected)
    if tc.get("totalBytes") != total:
        problems.append(f"runtime-manifest totalBytes is {tc.get('totalBytes')}, expected {total}")
    if recorded.get("total") != len(expected):
        problems.append(f"toolchain-packages total is {recorded.get('total')}, expected {len(expected)}")
    if not str(tc.get("resolvedClosure", "")).endswith(
        f"roots {', '.join(ROOTS)}."
    ):
        problems.append("runtime-manifest resolvedClosure does not name the real roots")
    if len(recorded.get("packages", [])) != recorded.get("total"):
        problems.append("recorded closure total does not count its rows")
    what = str(tc.get("what", "")).lower()
    if any(word in what for word in ("zipalign", "apksigner", "default-jre", "gtk")):
        problems.append("toolchain what still names a removed GUI/unused package")
    # Every row must describe the same package as the Debian index.
    for row in expected:
        name = str(row["name"])
        pkg = closure[name]
        if row["version"] != pkg["Version"]:
            problems.append(f"{name}: version {row['version']} != Packages {pkg['Version']}")
        if row["sha256"] != pkg["SHA256"]:
            problems.append(f"{name}: sha256 does not match Packages")
        if row["size"] != int(pkg["Size"]):
            problems.append(f"{name}: size does not match Packages")
        if row["url"] != "https://deb.debian.org/debian/" + pkg["Filename"]:
            problems.append(f"{name}: url does not match Packages Filename")
        if name not in by_name:
            problems.append(f"{name}: not in expected set")
    return problems


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument(
        "--packages-file",
        type=Path,
        default=Path("/tmp/bookworm-arm64-Packages.gz"),
        help="Debian bookworm arm64 Packages or Packages.gz index",
    )
    ap.add_argument("--write", action="store_true", help="rewrite the three inventories")
    args = ap.parse_args()
    packages, provides = parse_packages(args.packages_file)
    closure = resolve(ROOTS, packages, provides)
    print(f"roots: {', '.join(ROOTS)}")
    print(f"closure: {len(closure)} packages, {sum(int(p['Size']) for p in closure.values())} bytes")
    if args.write:
        write_tree(closure)
        print("wrote runtime-manifest.json, toolchain-packages.json, toolchain.json")
    problems = check(closure)
    if problems:
        for p in problems:
            print("FAIL:", p, file=sys.stderr)
        return 1
    print("OK: all three inventories match the resolved closure; unused packages absent")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
