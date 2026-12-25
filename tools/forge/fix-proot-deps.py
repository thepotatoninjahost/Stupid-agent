#!/usr/bin/env python3
"""Make the payload's shared-library dependencies resolvable inside Vorv.

The JVM and proot were built for Termux, so their DT_RUNPATH says
/data/data/com.termux/files/usr/lib. That directory does not exist in Vorv, the
app cannot create it (it is another app's private data), and Android's dynamic
linker therefore cannot use it.

proot needs three in-place edits without touching link order or offsets:

  DT_RUNPATH  -> $ORIGIN   the loader searches the directory the binary itself
                           was loaded from, which is nativeLibraryDir, where
                           the rest of the payload sits. Install-independent:
                           no /data/app path has to be known at build time.
  DT_SONAME   -> libtalloc.so
                           the file ships as libtalloc.so (Gradle only packages
                           *.so), while its SONAME is libtalloc.so.2. A loader
                           that matches the requested name against the SONAME
                           would refuse it; making the two identical removes
                           that question entirely.

The JVM libraries keep a Termux path too. Their runpath becomes
$ORIGIN:$ORIGIN/..:$ORIGIN/../lib, which covers every place they are loaded
from: nativeLibraryDir (flat), filesDir/forge/jvm/lib, and
filesDir/forge/jvm/lib/server — libjvm.so lives in lib/server and its
dependencies (libjava, libandroid-shmem, libc++_shared, libzip, ...) live
in ../lib, i.e. $ORIGIN/.. from lib/server.

Every replacement is same-length-or-shorter and NUL padded, so the dynamic
string table keeps its offsets. If a string is not there, or the result is not
what was asked for, this exits non-zero — the build must not silently ship a
payload that cannot load. The script is idempotent: running it on a payload
that is already patched checks the result instead of failing.
"""
import os
import struct
import sys

TERMUX_LIB = b"/data/data/com.termux/files/usr/lib"
ORIGIN = b"$ORIGIN"
JVM_RUNPATH = b"$ORIGIN:$ORIGIN/..:$ORIGIN/../lib"
# The runpath this script wrote before: a payload already carrying it must
# still be upgraded, because the string sits in a fixed-size slot measured
# from the original Termux path (35 bytes) and the new value is 29 bytes.
OLD_JVM_RUNPATH = "$ORIGIN:$ORIGIN/../lib"


def patch(path: str, old: bytes, new: bytes, expect_at_least: int = 1) -> int:
    if len(new) > len(old):
        sys.exit(f"REFUSED: replacement for {old!r} is longer than the original")
    data = bytearray(open(path, "rb").read())
    needle = old + b"\0"
    filler = new + b"\0" * (len(old) - len(new)) + b"\0"
    count = data.count(needle)
    if count < expect_at_least:
        sys.exit(f"REFUSED: {path} contains no {old.decode()!r} (found {count})")
    data = data.replace(needle, filler)
    open(path, "wb").write(data)
    return count


def _elf(path: str):
    """(file bytes, {tag: value}, strtab offset, vaddr->offset) for ELF64 LE."""
    d = open(path, "rb").read()
    if d[:4] != b"\x7fELF" or d[4] != 2:
        return None
    e_phoff, = struct.unpack_from("<Q", d, 0x20)
    e_phentsize, e_phnum = struct.unpack_from("<HH", d, 0x36)
    loads, dyn = [], None
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, = struct.unpack_from("<I", d, off)
        p_offset, p_vaddr = struct.unpack_from("<QQ", d, off + 0x08)
        p_filesz, = struct.unpack_from("<Q", d, off + 0x20)
        if p_type == 1:
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2:
            dyn = (p_offset, p_filesz)

    def to_off(vaddr: int) -> int:
        for v, o, size in loads:
            if v <= vaddr < v + size:
                return o + (vaddr - v)
        raise ValueError(f"{path}: vaddr {vaddr:#x} is in no PT_LOAD segment")

    if dyn is None:
        return d, {}, None, to_off
    strtab = None
    entries = {}
    for i in range(dyn[1] // 16):
        tag, val = struct.unpack_from("<qQ", d, dyn[0] + i * 16)
        if tag == 5:
            strtab = to_off(val)
        elif tag in (14, 15, 29):
            entries[tag] = val
    return d, entries, strtab, to_off


def dt_strings(path: str) -> dict:
    """Read DT_RUNPATH / DT_RPATH / DT_SONAME (ELF64 LE)."""
    parsed = _elf(path)
    if parsed is None:
        return {}
    d, entries, strtab, _ = parsed
    out = {}
    for tag, name in ((29, "runpath"), (15, "rpath"), (14, "soname")):
        if tag in entries and strtab is not None:
            start = strtab + entries[tag]
            end = d.index(b"\0", start)
            out[name] = d[start:end].decode("utf-8", "replace")
    return out


def _runpath_slot(path: str):
    """(start, end, value) of the runpath string, preferring DT_RUNPATH."""
    parsed = _elf(path)
    if parsed is None:
        return None
    d, entries, strtab, _ = parsed
    if strtab is None:
        return None
    for tag in (29, 15):
        if tag in entries:
            start = strtab + entries[tag]
            end = d.index(b"\0", start)
            return start, end, d[start:end].decode("utf-8", "replace")
    return None


def set_runpath(path: str, new: bytes) -> bool:
    slot = _runpath_slot(path)
    if slot is None:
        return False
    start, end, old = slot
    if old.encode() == new:
        return False
    if len(new) > end - start:
        sys.exit(f"REFUSED: {path} has only {end - start} bytes for a runpath")
    data = bytearray(open(path, "rb").read())
    data[start:end] = new + b"\0" * (end - start - len(new))
    open(path, "wb").write(data)
    return True


def main(argv: list[str]) -> int:
    if len(argv) < 2:
        return 2
    jni = argv[1]
    proot = f"{jni}/libforge-proot.so"
    talloc = f"{jni}/libtalloc.so"
    shmem = f"{jni}/libandroid-shmem.so"

    for lib, minimum in ((proot, 0), (talloc, 0), (shmem, 0)):
        n = patch(lib, TERMUX_LIB, ORIGIN, minimum)
        if n:
            print(f"runpath  {lib}: {n} Termux path(s) -> $ORIGIN")
    patch(talloc, b"libtalloc.so.2", b"libtalloc.so", expect_at_least=0)
    print(f"soname   {talloc}: libtalloc.so.2 -> libtalloc.so")

    # Android's bionic has no libz.so.1: the system zlib is libz.so. The Termux
    # JDK was linked against the Termux zlib soname, so libjli (the launcher)
    # and libzip (java.util.zip / the Kotlin compiler reading jars) could not
    # load at all on a phone. Shorter name, same-length NUL-padded patch in
    # the dynamic string table; the system libz.so exports every symbol they
    # import (inflate*, deflate*, crc32).
    zpatched = []
    for name in sorted(os.listdir(jni)):
        if not name.endswith(".so"):
            continue
        path = os.path.join(jni, name)
        n = patch(path, b"libz.so.1", b"libz.so", expect_at_least=0)
        if n:
            zpatched.append(f"{name}({n})")
    if zpatched:
        print("needed   libz.so.1 -> libz.so (Android system zlib): " + ", ".join(zpatched))

    # A-254: every library that still names Termux in its runpath gets the
    # directories it is actually loaded from. This includes libjvm, libjli and
    # the launchers, which the old script left alone. A payload that already
    # carries the previous shorter runpath is upgraded too.
    patched = []
    for name in sorted(os.listdir(jni)):
        if not name.endswith(".so") or name == "libforge-proot.so":
            continue
        path = os.path.join(jni, name)
        slot = _runpath_slot(path)
        if slot is None or ("com.termux" not in slot[2] and slot[2] != OLD_JVM_RUNPATH):
            continue
        if slot[2] == JVM_RUNPATH.decode():
            continue
        set_runpath(path, JVM_RUNPATH)
        patched.append(name)
    if patched:
        print(f"runpath  {len(patched)} JVM/library file(s) -> {JVM_RUNPATH.decode()}: "
              + ", ".join(patched))

    # The post-condition is the whole point: a build that ships the Termux path
    # as its runpath again must fail here, not on the owner's phone. proot also
    # carries the string as its compiled-in libexec/ default loader path, which
    # PROOT_LOADER overrides, so the check reads the dynamic entry itself.
    for lib in (proot, talloc, shmem):
        dyn = dt_strings(lib)
        if dyn.get("runpath") != "$ORIGIN":
            sys.exit(f"FAILED: {lib} runpath is {dyn.get('runpath')!r}, expected '$ORIGIN'")
    if dt_strings(talloc).get("soname") != "libtalloc.so":
        sys.exit(f"FAILED: libtalloc.so soname is {dt_strings(talloc).get('soname')!r}")
    for name in sorted(os.listdir(jni)):
        if not name.endswith(".so"):
            continue
        path = os.path.join(jni, name)
        if b"libz.so.1\0" in open(path, "rb").read():
            sys.exit(f"FAILED: {name} still needs libz.so.1, which Android does not provide")
        dyn = dt_strings(path)
        for key in ("runpath", "rpath"):
            value = dyn.get(key)
            if value and "com.termux" in value:
                sys.exit(f"FAILED: {name} {key} still points at Termux: {value}")
    for name in sorted(os.listdir(jni)):
        if not name.endswith(".so") or name.startswith("libforge-proot") or name in (
            "libtalloc.so", "libandroid-shmem.so", "libc++_shared.so",
        ):
            continue
        dyn = dt_strings(os.path.join(jni, name))
        if dyn.get("runpath") != JVM_RUNPATH.decode():
            sys.exit(f"FAILED: {name} runpath is {dyn.get('runpath')!r}, expected {JVM_RUNPATH.decode()!r}")
    print(
        "payload runpaths: no .so RUNPATH/RPATH references /data/data/com.termux "
        "(proot's compiled-in loader default remains; PROOT_LOADER overrides it)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
