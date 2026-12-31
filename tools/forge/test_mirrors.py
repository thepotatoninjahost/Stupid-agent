#!/usr/bin/env python3
"""The mirror list must survive a package being rotated away upstream.

On 2026-12-31 Termux rotated `proot` from 5.1.107.106 to 5.1.107.107 and
removed the old file from the pool. `packages.termux.dev` answered 404 for
the pinned URL, and the Cloudflare endpoint that still had it failed the CI
run too, so a clean checkout could not fetch the computer at all.

The fix is a list of repositories that carry the same pool, tried in order
with the manifest's sha256 as the authority. This test proves the list
really covers several hosts and that a pinned Termux URL expands to them,
without touching the network.
"""

import os
import subprocess
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
MIRRORS = os.path.join(HERE, "mirrors.sh")

PROOT_URL = (
    "https://packages.termux.dev/apt/termux-main/pool/main/p/proot/"
    "proot_5.1.107.107_aarch64.deb"
)


def candidates(url: str) -> list:
    out = subprocess.run(
        ["bash", "-c", '. "$1"; mirror_candidates "$2"', "_", MIRRORS, url],
        check=True,
        capture_output=True,
        text=True,
    )
    return [line for line in out.stdout.splitlines() if line.strip()]


class MirrorListTest(unittest.TestCase):
    def test_the_script_exists(self):
        self.assertTrue(os.path.isfile(MIRRORS), f"{MIRRORS} is missing")

    def test_a_termux_url_expands_to_several_hosts(self):
        urls = candidates(PROOT_URL)
        self.assertGreaterEqual(
            len(urls),
            3,
            f"a pinned Termux URL must be tried on more than one host, got {urls}",
        )
        self.assertEqual(PROOT_URL, urls[0], "the canonical seed URL must be tried first")
        hosts = {u.split("/")[2] for u in urls}
        self.assertIn(
            "packages.termux.dev",
            hosts,
            "the seed mirror must be in the list",
        )
        self.assertIn(
            "packages-cf.termux.dev",
            hosts,
            "the Cloudflare endpoint must be in the list",
        )
        self.assertGreaterEqual(
            len(hosts),
            3,
            f"the list must name at least three distinct hosts, got {sorted(hosts)}",
        )

    def test_every_candidate_keeps_the_same_path(self):
        rest = PROOT_URL.split("/apt/termux-main/", 1)[1]
        for url in candidates(PROOT_URL):
            self.assertTrue(
                url.endswith(rest),
                f"{url} does not carry the pinned pool path {rest}",
            )

    def test_a_debian_url_expands_to_the_debian_mirrors(self):
        url = "https://deb.debian.org/debian/pool/main/g/glibc/libc6_2.36-9+deb12u14_arm64.deb"
        urls = candidates(url)
        self.assertEqual(url, urls[0])
        self.assertGreaterEqual(len(urls), 2, f"expected Debian mirrors, got {urls}")
        for candidate in urls:
            self.assertTrue(candidate.endswith("libc6_2.36-9+deb12u14_arm64.deb"))

    def test_an_unknown_host_is_left_alone(self):
        url = "https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.4.21/kotlin-stdlib-2.4.21.jar"
        self.assertEqual([url], candidates(url))

    def test_both_fetchers_use_the_mirror_list(self):
        for name in ("fetch-linux.sh", "fetch-runtime.sh"):
            path = os.path.join(HERE, name)
            self.assertTrue(os.path.isfile(path), f"{path} is missing")
            body = open(path).read()
            self.assertIn(
                '. "$here/mirrors.sh"',
                body,
                f"{name} must source mirrors.sh",
            )
            self.assertIn(
                "mirror_candidates",
                body,
                f"{name} must ask the mirror list for its candidates",
            )


if __name__ == "__main__":
    unittest.main()
