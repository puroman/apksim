#!/usr/bin/env python3
"""Checks the contrast behind the navigation bar of an app that draws from edge to edge (SystemBars.scrim), on
testapks/navbar-fixture: one colour, target SDK 36. With three buttons Android puts a scrim behind them, unless the window
turned setNavigationBarContrastEnforced off. With gestures it puts none. The colours are an API 36 emulator's, for this APK.

    scripts/navbar-check.py       on this checkout; exits 1 if any check fails"""
from pathlib import Path
import os
import re
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "testapks/navbar-fixture/navbar-fixture.apk"
OUT = ROOT / "work/navbar-check"
APP = (0x20, 0x60, 0xA0)
SCRIM = (206, 219, 232)
#        link                             gestures  three buttons
CASES = [("icons=dark", APP, SCRIM), ("icons=light", APP, SCRIM), ("icons=dark&contrast=false", APP, APP)]


def bottom(path):
    """The colours of a picture's last row and of the row 200 px above it, in the middle."""
    bmp = path.with_suffix(".bmp")
    subprocess.run(["sips", "-s", "format", "bmp", str(path), "--out", str(bmp)], check=True, capture_output=True)
    data = bmp.read_bytes()
    start, width, height, bits = (int.from_bytes(data[a:a + n], "little", signed=True) for a, n in ((10, 4), (18, 4), (22, 4), (28, 2)))
    row = (width * bits // 8 + 3) // 4 * 4

    def pixel(up):
        line = up if height > 0 else -height - 1 - up  # a BMP's rows start at the bottom
        at = start + line * row + width // 2 * (bits // 8)
        return tuple(data[at:at + 3][::-1])
    return pixel(0), pixel(200)


(OUT / "home/tmp").mkdir(parents=True, exist_ok=True)
env = dict(os.environ, APKSIM_HOME=str(OUT / "home"))
failed = 0
for start, other in (("gesture", "buttons"), ("buttons", "gesture")):
    log = OUT / f"{start}.log"
    with log.open("w") as f:
        app = subprocess.Popen([str(ROOT / "apksim"), "--no-defaults", "--headless", "--control", "auto", "--nav-bar", start, str(APK)],
                               stdout=f, stderr=subprocess.STDOUT, env=env)
    end = time.time() + 90
    while time.time() < end and app.poll() is None and "first-frame" not in log.read_text(errors="replace"):
        time.sleep(0.2)
    port = re.search(r"control\D+(?:127\.0\.0\.1:)?(\d{4,5})\b", log.read_text(errors="replace"))
    if not port:
        app.terminate()
        sys.exit("navbar-check: did not start\n" + log.read_text(errors="replace")[-1500:])

    def ask(*command):
        return subprocess.run([sys.executable, str(ROOT / "scripts/ctl.py"), "@" + port[1], *command], env=env, capture_output=True, text=True).stdout

    try:
        for nav in (start, other):  # launched with one, then changed while the app runs
            ask("bars", "nav", nav)
            for link, gestures, buttons in CASES:
                ask("open", "navbarfixture://show?" + link)
                time.sleep(0.7)
                shot = OUT / "home/tmp" / f"{start}-{nav}-{re.sub('[^a-z]+', '-', link)}.png"
                ask("shot", str(shot))
                want = gestures if nav == "gesture" else buttons
                bar, above = bottom(shot)
                ok = above == APP and bar == want
                failed += not ok
                print(f"{'ok  ' if ok else 'FAIL'} {nav}{'' if nav == start else ' after ' + start}, {link}: {want}{'' if ok else f', got {bar}, above it {above}'}", flush=True)
    finally:
        ask("quit")
        try:
            app.wait(10)
        except subprocess.TimeoutExpired:
            app.terminate()
print(f"navbar-check: {failed} failed" if failed else "navbar-check: ok")
sys.exit(1 if failed else 0)
