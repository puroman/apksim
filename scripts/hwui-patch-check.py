#!/usr/bin/env python3
"""The HWUI that Robolectric ships is the build native/hwuipatch.c was checked against. Another build is not patched: frames
are right and cost more (rendering.md "What HWUI's CPU pipeline drew again").

    scripts/hwui-patch-check.py [LIBRARY]    the one in work/lib's jar when not given; exits 1 when it is another build"""
from pathlib import Path
import re
import struct
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
NAME = "native/mac/aarch64/libandroid_runtime.dylib"


def uuid(library):
    """A 64-bit Mach-O file's LC_UUID, in hex."""
    count, at = struct.unpack_from("<I", library, 16)[0], 32
    for _ in range(count):
        command, size = struct.unpack_from("<II", library, at)
        if command == 0x1B:
            return library[at + 8:at + 24].hex().upper()
        at += size
    return None


def check_linux(library):
    """Match the x86_64 build note and the relative relocations for the six virtual methods."""
    header = (ROOT / "native/linux/hwui.h").read_text()
    line = re.search(r"BUILD_ID\[16\] = \{([^}]*)\}", header)[1]
    known = bytes.fromhex("".join(re.findall(r"0x(\w\w)", line)))
    if library[:6] != b"\x7fELF\x02\x01" or struct.unpack_from("<H", library, 18)[0] != 62:
        sys.exit("hwui-patch-check: expected Linux x86_64 ELF")
    phoff, shoff = struct.unpack_from("<QQ", library, 32)
    phsize, phnum, shsize, shnum = struct.unpack_from("<4H", library, 54)
    note = struct.pack("<III4s", 4, len(known), 3, b"GNU") + known
    for at in range(phoff, phoff + phnum * phsize, phsize):
        kind, _, offset, _, _, size = struct.unpack_from("<II4Q", library, at)
        if kind == 4 and library[offset:offset + size] == note:
            break
    else:
        sys.exit("hwui-patch-check: unknown Linux build, recheck native/linux/hwui.h and the rendering fixtures")
    relocations = {}
    for at in range(shoff, shoff + shnum * shsize, shsize):
        kind, _, _, offset, size = struct.unpack_from("<I4Q", library, at + 4)
        if kind == 4:  # SHT_RELA, R_X86_64_RELATIVE
            relocations.update((addr, value) for addr, info, value in struct.iter_unpack("<QQq", library[offset:offset + size]) if info == 8)
    addresses = {key: int(value, 16) for key, value in re.findall(r"\[(\w+)\] = (0x[\da-f]+)", header)}
    entries = re.findall(r"\{(\w+_VTABLE), (\w+), (\d+)\}", header)
    if len(entries) != 6:
        sys.exit("hwui-patch-check: expected six Linux vtable entries")
    for table, method, slot in entries:
        if relocations.get(addresses[table] + 8 * (2 + int(slot))) != addresses[method]:
            sys.exit(f"hwui-patch-check: Linux {table} slot {slot} does not point to {method}")
    print(f"hwui-patch-check: Linux ok ({known.hex()})")


if len(sys.argv) > 1:
    library = Path(sys.argv[1]).read_bytes()
    if library.startswith(b"\x7fELF"):
        check_linux(library)
        sys.exit(0)
    found = uuid(library)
else:
    jars = sorted((ROOT / "work/lib").glob("android-all-instrumented-*.jar"))
    if not jars:
        print("hwui-patch-check: no android-all-instrumented jar in work/lib, skipped")
        sys.exit(0)
    with zipfile.ZipFile(jars[-1]) as jar:
        found = uuid(jar.read(NAME))
        check_linux(jar.read("native/linux/x86_64/libandroid_runtime.so"))
line = re.search(r"LIBRARY\[16\] = \{([^}]*)\}", (ROOT / "native/hwuipatch.c").read_text())[1]
known = "".join(re.findall(r"0x(\w\w)", line)).upper()
if found != known:
    sys.exit(f"hwui-patch-check: the library's UUID is {found}, native/hwuipatch.c knows {known}: read its filterMask, "
             "layouts and vtables again, run scripts/shadow-check.py and scripts/picture-check.py, then change LIBRARY")
print(f"hwui-patch-check: ok ({known})")
