#!/usr/bin/env python3
"""Checks that HWUI does not draw again what has not changed (HwuiPatch, rendering.md "What HWUI's CPU pipeline drew
again"), on testapks/shadow-fixture: twelve cards that never change, and a dot that moves for ever above them. Two instances
run, one with HWUI as Robolectric ships it (-Dapksim.hwui=stock), and each kind of shadow, in a hardware layer and not, must

 - look the same in both, to the pixel (below the dot);
 - as a path, be blurred once and then taken from the kept masks, also where the window shows a part of it;
 - in a hardware layer, not be drawn at all once the layer is, and cost about what a layer without shadows does.

    scripts/shadow-check.py [--stock]     macOS; about half a minute. --stock checks HWUI as shipped, which fails"""
from pathlib import Path
import os
import re
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "testapks/shadow-fixture/shadow-fixture.apk"
OUT = ROOT / "work/shadow-check"
SHADOWS = ("none", "elevation", "roundrect", "path")


class Instance:
    def __init__(self, name, *options):
        self.log = OUT / f"{name}.log"
        env = dict(os.environ, APKSIM_HOME=str(OUT / name))
        self.shots = OUT / name / "tmp"
        self.shots.mkdir(parents=True, exist_ok=True)
        with self.log.open("w") as f:
            # Every frame is drawn, as with a window: headless, frames that nothing shows are not, and none would be counted.
            options = (*options, "--jvm", "-Dapksim.lazyRaster=false")
            self.app = subprocess.Popen([str(ROOT / "apksim"), "--no-defaults", "--headless", "--control", "auto", *options, str(APK)],
                                        stdout=f, stderr=subprocess.STDOUT, env=env)
        end = time.time() + 90
        while time.time() < end and self.app.poll() is None and "first-frame" not in self.text():
            time.sleep(0.2)
        port = re.search(r"control\D+(?:127\.0\.0\.1:)?(\d{4,5})\b", self.text())
        if not port or "first-frame" not in self.text():
            self.app.terminate()
            sys.exit(f"shadow-check: {name} did not start\n{self.text()[-1500:]}")
        self.port, self.env = port[1], env

    def text(self):
        return self.log.read_text(errors="replace")

    def ask(self, *command):
        return subprocess.run([sys.executable, str(ROOT / "scripts/ctl.py"), "@" + self.port, *command], env=self.env,
                              capture_output=True, text=True).stdout

    def show(self, shadow, layer, cut=None):
        self.ask("open", f"shadowfixture://show?shadow={shadow}&layer={str(layer).lower()}" + (f"&cut={cut}" if cut else ""))
        time.sleep(1)

    def counts(self):
        """Frames, CPU ms, blurs from the kept masks and blurs computed (None where HWUI is not patched)."""
        stats = dict(re.findall(r"(\w+)=(\d+)", self.ask("stats")))
        blurs = re.search(r"blurred masks: (\d+) kept, (\d+) computed", self.ask("shaders"))
        return int(stats["frames"]), int(stats["cpuMs"]), int(blurs[1]) if blurs else None, int(blurs[2]) if blurs else None

    def quit(self):
        self.ask("quit")
        try:
            self.app.wait(10)
        except subprocess.TimeoutExpired:
            self.app.terminate()


def pixels(path):
    """The picture below the dot's strip, as sips writes a BMP: rows from the bottom, so the end is the strip."""
    bmp = path.with_suffix(".bmp")
    subprocess.run(["sips", "-s", "format", "bmp", str(path), "--out", str(bmp)], check=True, capture_output=True)
    data = bmp.read_bytes()
    start, width, height, bits = (int.from_bytes(data[a:a + n], "little", signed=True) for a, n in ((10, 4), (18, 4), (22, 4), (28, 2)))
    row = (width * bits // 8 + 3) // 4 * 4
    strip = 180  # px: the dot is above 80 dp at density 2
    return data[start:start + row * (height - strip)] if height > 0 else data[start + row * strip:start + row * -height]


failed = 0


def check(ok, what):
    global failed
    failed += not ok
    print(("ok   " if ok else "FAIL ") + what, flush=True)


OUT.mkdir(parents=True, exist_ok=True)
stock = Instance("stock", "--jvm", "-Dapksim.hwui=stock")
ours = Instance("ours", *(["--jvm", "-Dapksim.hwui=stock"] if "--stock" in sys.argv else []))
try:
    cost = {}
    for layer in (False, True):
        for shadow in SHADOWS:
            name = shadow + (" in a layer" if layer else "")
            for i in (stock, ours):
                i.show(shadow, layer)
            a = ours.counts()
            time.sleep(1.5)
            b = ours.counts()
            frames = b[0] - a[0]
            cost[name] = (b[1] - a[1]) / max(frames, 1)
            shots = []
            for i in (stock, ours):
                shot = i.shots / (name.replace(" ", "-") + ".png")
                i.ask("shot", str(shot))
                shots.append(pixels(shot))
            check(shots[0] == shots[1] and len(shots[0]) > 1 << 20, f"{name}: the same picture as stock HWUI draws")
            if frames < 60:
                check(False, f"{name}: {frames} frames in 1.5 s")
            elif shadow == "path":
                kept, computed = (None, None) if b[2] is None else (b[2] - a[2], b[3] - a[3])
                if layer:
                    check((kept, computed) == (0, 0), f"{name}: no blur in {frames} frames, got {kept} kept and {computed} computed")
                else:
                    check(computed == 0 and kept >= 11 * frames, f"{name}: {frames} frames took every blur from the kept masks, got {kept} kept and {computed} computed")
    # The last row and the right column beyond the window, all but some pixels: a shadow that the clip cuts is rasterized
    # only where the clip has it, and its blur is to come from the kept one of the whole shadow. With 110 px the clip cuts
    # the round corners, where the part differs from the whole by rounding and is blurred anew in those places alone.
    for i in (stock, ours):
        i.show("path", False)
    a = ours.counts()
    for cut in (150, 110, 70, 30):
        shots = []
        for i in (stock, ours):
            i.show("path", False, cut)
            shot = i.shots / f"path-cut-{cut}.png"
            i.ask("shot", str(shot))
            shots.append(pixels(shot))
        check(shots[0] == shots[1] and len(shots[0]) > 1 << 20, f"path with {cut} px of the last cards in the window: the same picture as stock HWUI draws")
    if a[3] is not None:
        computed = ours.counts()[3] - a[3]
        parts = re.search(r"cut from a whole one: (\d+) \((\d+) blurred in places\)", ours.ask("shaders"))
        check(computed == 0 and parts and int(parts[1]) > int(parts[2]) > 0,
              f"path cut by the window: every blur from the kept masks, got {computed} computed and {parts[0] if parts else 'no parts'}")
    ratio = cost["path in a layer"] / cost["none in a layer"]
    check(ratio < 1.45, f"a layer with shadows costs {cost['path in a layer']:.1f} ms of CPU a frame, one without {cost['none in a layer']:.1f}: {ratio:.2f} times")
finally:
    stock.quit()
    ours.quit()
print(f"shadow-check: {failed} failed" if failed else "shadow-check: ok")
sys.exit(1 if failed else 0)
