#!/usr/bin/env python3
"""Checks where `screenreader` stops (issue 1359), on testapks/reader-fixture: TalkBack's rule
(AccessibilityNodeInfoUtils.shouldFocusNode, control-commands.md). A focusable child with a label is a stop inside a
clickable card, a link inside a text is one and can be activated, and what is no stop is read with the one around it.

    scripts/screenreader-check.py        on this checkout, one launch; exits 1 if any check fails"""
from pathlib import Path
import re
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "testapks/reader-fixture/reader-fixture.apk"
TAP = ", double tap to activate"
STOPS = ["Plain text", "Weekly goals" + TAP, "Movement, 0 of 2", "Sleep, 1 of 3", "Left, Right",
         "Sources: first.example, second.example", "first.example, button" + TAP, "second.example, button" + TAP,
         "Inside" + TAP, "Unlabeled" + TAP]

out = ROOT / "work/screenreader-check"
out.mkdir(parents=True, exist_ok=True)
log = out / "app.log"
with log.open("w") as f:
    app = subprocess.Popen([str(ROOT / "apksim"), "--headless", "--control", "auto", "--data-slots", "readercheck", "--fresh", str(APK)],
                           stdout=f, stderr=subprocess.STDOUT)
port, failures = None, 0


def text():
    return log.read_text(errors="replace")


def drive(*commands):
    return subprocess.run([sys.executable, str(ROOT / "scripts/drive.py"), port[1], *commands],
                          capture_output=True, text=True, timeout=30).stdout


def check(ok, what, got):
    global failures
    failures += not ok
    print(("ok   " if ok else "FAIL ") + what + ("" if ok else f", got {got}"))


try:
    end = time.time() + 60
    while time.time() < end and app.poll() is None and "first-frame" not in text():
        time.sleep(0.2)
    port = re.search(r"control\D+(?:127\.0\.0\.1:)?(\d{4,5})\b", text())
    if not port:
        sys.exit("FAIL did not start\n" + text()[-1500:])
    drive("logcat on", "screenreader on", "wait 500")
    said = re.findall(r'#\d+ \[[-\d,]+\] "((?:[^"\\]|\\.)*)"', drive("screenreader traversal"))
    for stop in STOPS:
        check(stop in said, f"a stop: {stop}", said)
    check(said == STOPS, "those, in this order, and no other", said)
    drive("screenreader first", *["screenreader next"] * STOPS.index("first.example, button" + TAP), "screenreader activate", "wait 300")
    check("readerfixture: click first.example" in text(), "a link is activated", text()[-300:])
finally:
    if port:
        drive("quit")
    try:
        app.wait(10)
    except subprocess.TimeoutExpired:
        app.terminate()
print(f"screenreader-check: {failures} failed" if failures else "screenreader-check: ok")
sys.exit(1 if failures else 0)
