#!/usr/bin/env bash
# Puts Vorv's build toolchain where the Android build picks it up.
#
# Every download is checked against the sha256 in runtime-manifest.json before
# a single byte is unpacked, so a swapped or truncated file fails loudly here
# instead of on the phone at the user's expense. Nothing lands in git: the
# payload is ~200 MB and the repository must stay clonable.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(cd "$here/../.." && pwd)"
manifest="$here/runtime-manifest.json"
cache="${FORGE_CACHE:-/tmp/forge-runtime}"
jni="$root/app/src/main/jniLibs/arm64-v8a"
jvm="$root/app/src/main/assets/forge/jvm"
tools="$root/app/src/main/assets/forge/tools"

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[ -n "$sdk" ] || { echo "set ANDROID_HOME to an Android SDK that has platforms/android-37 and build-tools/37.0.0" >&2; exit 1; }

mkdir -p "$cache" "$jni" "$jvm" "$tools"

python3 - "$manifest" <<'PY' > "$cache/plan.tsv"
import json, sys
m = json.load(open(sys.argv[1]))
for p in m["packages"]:
    # A-259: ONE shape. `take` is a source -> destination map here, exactly
    # as in linuxSystem.packages, so a reader cannot meet the other shape.
    for src, dest in p["take"].items():
        print("\t".join([p["name"], p["url"], p["sha256"], p["prefix"], src, dest]))
PY

while IFS=$'\t' read -r name url sha prefix f dest; do
  deb="$cache/$name.deb"
  if [ ! -f "$deb" ] || [ "$(sha256sum "$deb" | cut -d' ' -f1)" != "$sha" ]; then
    echo "fetching $name"
    # A pinned URL on a third-party mirror can be rotated at any time (Termux
    # replaced openjdk-17 17.0.21-2 with 17.0.21.1 and every build 404ed). The
    # hash, not the host, is the authority: try the canonical mirror, then the
    # Cloudflare mirror, and fail loudly naming the package.
    alt="${url/packages.termux.dev/packages-cf.termux.dev}"
    ok=0
    if curl -fsSL --retry 3 --connect-timeout 30 --max-time 900 -o "$deb.part" "$url" \
        && [ "$(sha256sum "$deb.part" | cut -d' ' -f1)" = "$sha" ]; then
      ok=1
    elif [ "$alt" != "$url" ]; then
      # A-250: a rotated file that still answers 200 must reach the alternate
      # too; the hash, not the host, is the authority.
      echo "  $url did not match the pin; trying $alt" >&2
      if curl -fsSL --retry 3 --connect-timeout 30 --max-time 900 -o "$deb.part" "$alt" \
          && [ "$(sha256sum "$deb.part" | cut -d' ' -f1)" = "$sha" ]; then
        ok=1
      fi
    fi
    if [ "$ok" != 1 ]; then
      got="$(sha256sum "$deb.part" | cut -d' ' -f1)"
      echo "REFUSED: $name has sha256 $got, manifest says $sha" >&2
      rm -f "$deb.part"; exit 1
    fi
    mv "$deb.part" "$deb"
  fi
  echo "$name verified"

  work="$cache/$name.d"
  rm -rf "$work"; mkdir -p "$work"
  dpkg-deb -x "$deb" "$work"

  src="$work/$prefix/$f"
  [ -e "$src" ] || { echo "missing $name:$f" >&2; exit 1; }
  # A-259: the destination comes from the manifest's map, so the data and the
  # fetcher cannot disagree about where a file lands.
  case "$f" in
    # The JVM image is laid out the way the launcher expects a JDK home:
    # $JAVA_HOME/lib/modules and $JAVA_HOME/lib/jvm.cfg (the old tree put
    # modules at the home root, where HotSpot never looks for it).
    lib/modules|lib/jvm.cfg|lib/jrt-fs.jar|lib/tzdb.dat) mkdir -p "$(dirname "$jvm/$dest")"; cp "$src" "$jvm/$dest" ;;
    # A-253: copy the CONTENTS. `cp -r conf jvm/conf` nests jvm/conf/conf
    # on a second run; clearing first keeps the tree flat.
    conf) rm -rf "$jvm/$dest"; cp -r "$src" "$jvm/$dest" ;;
    *)
      destfile="$jni/$dest"; rm -rf "$destfile"; cp -r "$src" "$destfile"
      case "$f" in bin/*) chmod 755 "$destfile" ;; esac
      ;;
  esac
done < "$cache/plan.tsv"

python3 - "$manifest" "$sdk" "$tools" <<'PY'
import glob, hashlib, json, os, shutil, sys
m = json.load(open(sys.argv[1])); sdk, out = sys.argv[2], sys.argv[3]
for f in m["sdkFiles"]:
    # The platform directory is named "android-37" on some SDKs and
    # "android-37.0" on others (Android 17 is API "37.0"), and the whole
    # point of ensure-sdk.sh is that either is acceptable. So each manifest
    # "from" is a glob, not a literal path.
    hits = sorted(glob.glob(os.path.join(sdk, f["from"])))
    if not hits:
        sys.exit("missing SDK file %s — run tools/forge/ensure-sdk.sh (needs android-37 and build-tools 37.0.0)" % f["from"])
    dest = os.path.join(out, f["as"])
    shutil.copyfile(hits[0], dest)
    # A-242: the SDK files are pinned like every other payload file. A
    # wrong or tampered SDK file must fail here, not on the phone.
    got = hashlib.sha256(open(dest, "rb").read()).hexdigest()
    if got != f["sha256"]:
        os.remove(dest)
        sys.exit("REFUSED: %s has sha256 %s, manifest says %s" % (f["as"], got, f["sha256"]))
    print("sdk %s -> %s (sha256 verified)" % (os.path.relpath(hits[0], sdk), f["as"]))
PY

# Kotlin compiler jars: self-repair compiles patches on the phone, so the
# compiler travels with the app. Verified against its pinned sha256 first.
python3 "$here/fetch-maven.py" "$manifest" "$cache/maven" "$tools"

echo
du -sh "$jni" "$jvm" "$tools"
echo "payload ready"
