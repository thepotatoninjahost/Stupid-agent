#!/usr/bin/env bash
# The list of places a pinned Termux file may live.
#
# A pinned URL can be rotated away at any moment: Termux replaced
# openjdk-17 17.0.21-2 with 17.0.21.1 and every build 404ed, and on
# 2026-12-31 proot 5.1.107.106 was removed from the seed mirror
# (packages.termux.dev answered 404) while the Cloudflare endpoint still
# served it only intermittently. The sha256 in the manifest stays the
# authority for what the bytes must be; this file only says where to look
# for them, so a rotation on one host does not have to be a build failure.
#
# Mirrors are listed in the order they are tried. Every candidate is
# verified against the same hash, so a mirror that serves different bytes
# is rejected exactly like a wrong host would be.
#
# Sources (checked 2026-12-31):
#   https://github.com/termux/termux-packages/wiki/Mirrors
#     "There is a primary package server (seed) and number or mirrors, which
#      replicate the content from it to reduce load and provide a some level
#      of redundancy."
#   https://packages.termux.dev/apt/termux-main/dists/stable/main/binary-aarch64/Packages.gz
#     "Package: proot ... Version: 5.1.107.107 ... Filename: pool/main/p/proot/proot_5.1.107.107_aarch64.deb"

# The pool path of a Termux package, relative to a repository root.
TERMUX_POOL_ROOT="pool/main"

# Repository roots that carry the termux-main pool, in the order to try.
# The first two are the seed and its Cloudflare endpoint; the rest are the
# public mirrors listed in the Termux mirror wiki.
TERMUX_ROOTS=(
  "https://packages.termux.dev/apt/termux-main"
  "https://packages-cf.termux.dev/apt/termux-main"
  "https://mirror.freedif.org/termux/termux-main"
  "https://ftp.agdsn.de/termux/termux-main"
  "https://ftp.icm.edu.pl/pub/Linux/dist/termux/termux-main"
)

# Debian's own mirrors, for the Debian pool files.
DEBIAN_ROOTS=(
  "https://deb.debian.org/debian"
  "https://ftp.debian.org/debian"
  "https://cdn-fastly.deb.debian.org/debian"
)

# Print every candidate URL for a pinned URL, one per line, most likely
# first. A URL that is not on a known host is printed unchanged and alone.
mirror_candidates() {
  local url="$1" rest="" root
  case "$url" in
    https://packages.termux.dev/apt/termux-main/*)
      rest="${url#https://packages.termux.dev/apt/termux-main/}"
      for root in "${TERMUX_ROOTS[@]}"; do
        echo "$root/$rest"
      done
      return 0
      ;;
    https://deb.debian.org/debian/*)
      rest="${url#https://deb.debian.org/debian/}"
      for root in "${DEBIAN_ROOTS[@]}"; do
        echo "$root/$rest"
      done
      return 0
      ;;
  esac
  echo "$url"
}
