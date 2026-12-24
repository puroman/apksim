#!/usr/bin/env python3
"""Runs scripts/maestro-screenshot.yaml and checks its PNGs: Home, Settings and the open dialog differ from one another, none
is blank, and the dialog's equals what `adb exec-out screencap -p` reads from the instance while the flow holds it open
(the dim behind the dialog is in both). Needs grpcio, adb and Maestro as `apksim maestro` does; by hand, on a Mac.
Usage: python3 scripts/maestro-screenshot-check.py APK"""
import os, subprocess, sys, tempfile, time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from png_pixels import read_png

if len(sys.argv) != 2:
    sys.exit(__doc__)
apk = str(Path(sys.argv[1]).resolve())


def devices():
    out = subprocess.run(["adb", "devices"], capture_output=True, text=True).stdout.split("\n")[1:]
    return {l.split()[0] for l in out if l.strip().endswith("device")}


def colors(path):
    w, h, px = read_png(path)
    return {px(x, y) for y in range(0, h, 7) for x in range(0, w, 7)}


bad = 0


def check(ok, what):
    global bad
    print(("ok   " if ok else "FAIL ") + what)
    bad += 0 if ok else 1


with tempfile.TemporaryDirectory() as work:
    before = devices()
    run = subprocess.Popen([str(HERE.parent / "apksim"), "maestro", apk, str(HERE / "maestro-screenshot.yaml")], cwd=work)
    dialog = Path(work, "maestro-screenshot-dialog.png")
    deadline = time.time() + 180
    while not dialog.exists() and run.poll() is None and time.time() < deadline:
        time.sleep(0.2)
    time.sleep(1)  # the PNG is complete before the flow's next step; the screen is read while it waits
    new = sorted(devices() - before)
    cap = Path(work, "screencap.png")
    if new:
        with open(cap, "wb") as f:
            subprocess.run(["adb", "-s", new[0], "exec-out", "screencap", "-p"], stdout=f, timeout=30)
    check(run.wait(timeout=120) in (0, 1), "the flow ran to its end")  # the closing wait is optional: a warning
    shots = [Path(work, f"maestro-screenshot-{n}.png") for n in ("home", "settings", "dialog")]
    check(all(s.exists() for s in shots), "three PNGs written")
    if all(s.exists() for s in shots):
        sets = [colors(s) for s in shots]
        check(all(len(c) > 8 for c in sets), "none is blank: " + ", ".join(str(len(c)) for c in sets) + " colors")
        check(len({s.read_bytes() for s in shots}) == 3, "Home, Settings and the dialog differ")
        check(cap.exists() and cap.read_bytes() == dialog.read_bytes(), "the dialog's PNG equals what screencap reads")
sys.exit(1 if bad else 0)
