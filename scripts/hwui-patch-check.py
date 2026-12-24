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


if len(sys.argv) > 1:
    found = uuid(Path(sys.argv[1]).read_bytes())
else:
    jars = sorted((ROOT / "work/lib").glob("android-all-instrumented-*.jar"))
    if not jars:
        print("hwui-patch-check: no android-all-instrumented jar in work/lib, skipped")
        sys.exit(0)
    with zipfile.ZipFile(jars[-1]) as jar:
        found = uuid(jar.read(NAME))
line = re.search(r"LIBRARY\[16\] = \{([^}]*)\}", (ROOT / "native/hwuipatch.c").read_text())[1]
known = "".join(re.findall(r"0x(\w\w)", line)).upper()
if found != known:
    sys.exit(f"hwui-patch-check: the library's UUID is {found}, native/hwuipatch.c knows {known}: read its filterMask, "
             "layouts and vtables again, run scripts/shadow-check.py and scripts/picture-check.py, then change LIBRARY")
print(f"hwui-patch-check: ok ({known})")
