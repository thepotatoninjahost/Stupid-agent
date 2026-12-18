#!/usr/bin/env python3
"""A-258 regression test: the guest toolchain is the real aapt/JDK closure only."""

import importlib.util
import json
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tools/forge/resolve-toolchain.py"
PACKAGES = Path("/tmp/bookworm-arm64-Packages.gz")


def load_module():
    spec = importlib.util.spec_from_file_location("resolve_toolchain", SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(mod)
    return mod


@unittest.skipUnless(PACKAGES.is_file(), "Debian bookworm arm64 Packages index not present")
class ResolveToolchainTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.mod = load_module()
        cls.packages, cls.provides = cls.mod.parse_packages(PACKAGES)
        cls.closure = cls.mod.resolve(cls.mod.ROOTS, cls.packages, cls.provides)

    def test_roots_are_the_two_tools_the_guest_runs(self):
        self.assertEqual(["aapt", "openjdk-17-jdk-headless"], self.mod.ROOTS)
        for root in self.mod.ROOTS:
            self.assertIn(root, self.closure)

    def test_closure_has_no_unused_jre_gtk_x11_or_zipalign(self):
        self.assertLess(len(self.closure), 120, "the old 169-package GUI closure is back")
        for banned in (
            "default-jre",
            "default-jre-headless",
            "openjdk-17-jre",
            "libgtk2.0-0",
            "libgtk2.0-common",
            "libgl1",
            "libgl1-mesa-dri",
            "libllvm15",
            "adwaita-icon-theme",
            "zipalign",
            "apksigner",
        ):
            self.assertNotIn(banned, self.closure)
        self.assertNotIn("openjdk-17-jre-headless", self.mod.BANNED)
        self.assertIn("openjdk-17-jre-headless", self.closure)

    def test_all_three_inventories_equal_the_resolved_closure(self):
        expected = self.mod.rows_from(self.closure)
        manifest = json.loads((ROOT / "tools/forge/runtime-manifest.json").read_text())
        recorded = json.loads((ROOT / "tools/forge/toolchain-packages.json").read_text())
        asset = json.loads((ROOT / "app/src/main/assets/forge/linux/toolchain.json").read_text())
        tc = manifest["linuxSystem"]["toolchain"]
        self.assertEqual(expected, tc["packages"])
        self.assertEqual(expected, recorded["packages"])
        self.assertEqual(expected, asset["packages"])
        self.assertEqual(len(expected), recorded["total"])
        self.assertEqual(sum(r["size"] for r in expected), tc["totalBytes"])
        self.assertGreater(tc["totalBytes"], 0)
        self.assertIn("aapt, openjdk-17-jdk-headless", tc["resolvedClosure"])

    def test_checker_reports_no_problems(self):
        self.assertEqual([], self.mod.check(self.closure))

    def test_every_row_matches_packages_fields(self):
        for row in self.mod.rows_from(self.closure):
            pkg = self.packages[row["name"]]
            self.assertEqual(pkg["Version"], row["version"])
            self.assertEqual(pkg["SHA256"], row["sha256"])
            self.assertEqual(int(pkg["Size"]), row["size"])
            self.assertEqual(
                "https://deb.debian.org/debian/" + pkg["Filename"], row["url"]
            )


if __name__ == "__main__":
    unittest.main()
