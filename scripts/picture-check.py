#!/usr/bin/env python3
"""Checks that a frame in which only a TextureView's picture changed, and which repaints only that part of the screen
(PictureFrames, rendering.md "What HWUI's CPU pipeline drew again"), leaves the screen as a whole redraw does. Two
instances take the same steps on testapks/picture-fixture, one with HWUI as Robolectric ships it (-Dapksim.hwui=stock,
which draws all of every frame), and after each step the screens must be the same to the pixel. Where the picture is on
the screen alone the frames must be such partial ones, and where a blur, a layer or an effect shows it too, whole ones.

A screen that stands still gives its buffer back (after 3 s, after 2 s when memory grew, at once when the system runs
short of it), and the first frame into a new buffer is whole. One step waits for that on purpose. On a busy machine it
can happen before any step, so a step whose pictures came to a new buffer (`shaders`: screen buffers) is taken once more.

    scripts/picture-check.py [--stock]     macOS; about a minute. --stock checks HWUI as shipped, which fails"""
from pathlib import Path
import concurrent.futures
import os
import re
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "testapks/picture-fixture/picture-fixture.apk"
OUT = ROOT / "work/picture-check"
# For pictures of a view that is not shown: no frame is drawn; or one, when it is a parent that is not visible, as the first
# invalidate() of the view goes up to the window, as on a device.
STILL, ONCE = "still", "once"
AGAIN = 32  # pictures: after one was shown elsewhere too, the next 30 are drawn the usual way (PictureFrames.WAIT)
# A step of the fixture (or a control command, with a space), and for one with new pictures whether they are repainted alone,
# or STILL or ONCE.
STEPS = [
    ("tick&n=3", None), ("tick", True), ("tick&n=5", True), ("tick-label", False), ("tick", True),
    ("scroll", None), ("tick", True), ("scroll&n=4", None), ("tick&n=2", True), ("top", None), ("tick", True),
    ("scroll&n=40", None), ("tick&n=2", None), ("top", None), ("tick", True),  # out of sight and back
    # The blur view's own place changes after pictures its layer misses, and over the picture, and beside it.
    ("header-over", None), ("tick&n=2", False), ("header-back", None), (f"tick&n={AGAIN}", None), ("tick&n=2", True),
    ("tick-label", False), ("header-over", None), ("header-back", None), (f"tick&n={AGAIN}", None), ("tick&n=2", True),
    ("tick-over", False), ("header-back", None), (f"tick&n={AGAIN}", None), ("tick&n=2", True),
    ("tick-move", None), ("tick", True), ("header-near", None), ("tick&n=2", False), ("header-back", None),
    (f"tick&n={AGAIN}", None), ("tick&n=2", True),
    # Groups drawn into something else first.
    ("fade", None), ("tick&n=2", False), ("solid", None), ("page-fade", None), ("tick&n=2", False), ("solid", None),
    ("layer", None), ("tick&n=2", False), ("no-layer", None), ("effect", None), ("tick&n=2", False), ("no-effect", None),
    (f"tick&n={AGAIN}", None), ("tick&n=2", True),
    # Its place, size and shape.
    ("turn", None), ("tick&n=2", True), ("tilt", None), ("tick&n=2", False), ("straight", None), (f"tick&n={AGAIN}", None),
    ("tick&n=2", True), ("grow", None), ("tick&n=3", None), ("tick&n=2", True),
    ("transform", None), ("tick&n=3", False), ("tick", False), ("no-transform", None), ("tick&n=3", None), ("tick", True),
    ("small", None), ("tick&n=3", None), ("tick&n=2", False), ("not-small", None), ("tick&n=3", None), ("tick", True),
    ("bitmap", None), ("tick", True), ("no-bitmap", None),
    # Two of them, one gone, one back.
    ("second", None), ("ticks&n=3", None), ("ticks&n=2", True), ("tick", True), ("scroll", None), ("ticks", True),
    ("no-second", None), ("tick", True), ("away", None), ("again", None), ("tick&n=3", None), ("tick", True),
    ("hide", None), ("tick&n=4", ONCE), ("show", None), ("tick&n=2", None), ("tick", True),
    ("hide-self", None), ("tick&n=4", STILL), ("show-self", None), ("tick&n=2", None), ("tick", True),
    # Windows over it, and the screen's own changes.
    ("dialog", None), ("tick&n=2", True), ("no-dialog", None), ("tick", True),
    ("keyboard", None), ("tick&n=2", True), ("no-keyboard", None), ("tick&n=2", True),
    ("appearance dark", None), ("tick&n=3", None), ("tick&n=2", True), ("appearance light", None),
    ("rotate", None), ("tick&n=3", None), ("tick&n=2", True), ("rotate", None), ("tick&n=3", None), ("tick&n=2", True),
    # A still screen gives its buffer back after 3 s (Host's idle trim): the next picture comes to a new, empty one.
    ("late tick", False), ("tick&n=3", None), ("tick", True),
]
LATE = 5  # s


class Instance:
    def __init__(self, name, *options):
        self.log = OUT / f"{name}.log"
        self.env = dict(os.environ, APKSIM_HOME=str(OUT / name))
        self.shots = OUT / name / "tmp"
        self.shots.mkdir(parents=True, exist_ok=True)
        with self.log.open("w") as f:
            self.app = subprocess.Popen([str(ROOT / "apksim"), "--no-defaults", "--headless", "--control", "auto", *options, str(APK)],
                                        stdout=f, stderr=subprocess.STDOUT, env=self.env)
        self.wait(lambda text: "first-frame" in text, 90)
        self.port = re.search(r"control\D+(?:127\.0\.0\.1:)?(\d{4,5})\b", self.text())[1]

    def text(self):
        return self.log.read_text(errors="replace")

    def wait(self, done, seconds):
        end = time.time() + seconds
        while not done(self.text()):
            if time.time() > end or self.app.poll() is not None:
                self.app.terminate()
                sys.exit(f"picture-check: {self.log} waited in vain\n{self.text()[-1500:]}")
            time.sleep(0.02)

    def ask(self, *command):
        return subprocess.run([sys.executable, str(ROOT / "scripts/ctl.py"), "@" + self.port, *command], env=self.env,
                              capture_output=True, text=True).stdout

    def take(self, step, number):
        """Takes the step; the pictures repainted alone in it, the frames drawn in it, the screen after it, and the buffers
        the screen got in it."""
        (alone, buffers), before, frames = self.alone(), self.text().count(": shown "), self.frames()
        if step.startswith("late "):
            time.sleep(LATE)
            step = step[5:]
        if " " in step or step == "rotate":
            self.ask(*step.split())
            time.sleep(1)
        else:
            self.ask("open", f"picturefixture://go?do={step}")
            self.wait(lambda text: text.count(": shown ") > before, 30)
        if "keyboard" in step:
            time.sleep(0.7)
        frames = self.frames() - frames
        shot = self.shots / f"{number:02}-{re.sub('[^a-z0-9]+', '-', step)}.png"
        self.ask("shot", str(shot))  # waits for the frame, so the count has it
        now = self.alone()
        return now[0] - alone, frames, pixels(shot), now[1] - buffers

    def frames(self):
        return int(re.search(r"frames=(\d+)", self.ask("stats"))[1])

    def alone(self):
        got = re.search(r"frames of a picture alone: (\d+), screen buffers: (\d+)", self.ask("shaders"))
        return (int(got[1]), int(got[2])) if got else (0, 0)

    def quit(self):
        self.ask("quit")
        try:
            self.app.wait(10)
        except subprocess.TimeoutExpired:
            self.app.terminate()


def pixels(path):
    bmp = path.with_suffix(".bmp")
    subprocess.run(["sips", "-s", "format", "bmp", str(path), "--out", str(bmp)], check=True, capture_output=True)
    data = bmp.read_bytes()
    bmp.unlink()
    return data


failed = 0
OUT.mkdir(parents=True, exist_ok=True)
with concurrent.futures.ThreadPoolExecutor(2) as both:
    stock = both.submit(Instance, "stock", "--jvm", "-Dapksim.hwui=stock")
    ours = both.submit(Instance, "ours", *(["--jvm", "-Dapksim.hwui=stock"] if "--stock" in sys.argv else []))
    stock, ours = stock.result(), ours.result()
    try:
        last = None
        for number, (step, alone) in enumerate(STEPS):
            pictures = int(step.partition("&n=")[2] or 1)
            for again in False, True:
                a, b = both.submit(stock.take, step, number), both.submit(ours.take, step, number)
                (_, _, want, _), (got, frames, have, buffers) = a.result(), b.result()
                # The screen gave its buffer back before these pictures (still for seconds on a busy machine, or memory
                # ran short): they came to a new one, which is drawn whole, as it must be. Once more, then.
                if again or not (alone is True and buffers and want == have and got < max(1, pictures - 1)):
                    break
                print(f"     {number:02} {step}: the screen had a new buffer, so its frame was whole; once more", flush=True)
                last = want
            wrong = []
            if want != have or len(want) < 1 << 20:
                wrong.append("the screen is not what a whole redraw shows")
            if alone is True and want == last:
                wrong.append("the picture did not change")
            if alone is True and got < max(1, pictures - 1) or alone is False and got:  # two pictures may meet in one frame
                wrong.append(f"{got} of {pictures} frames repainted the picture alone")
            if step.startswith("late ") and not buffers and "--stock" not in sys.argv:
                wrong.append("the screen kept its buffer")
            if alone in (STILL, ONCE) and frames > (alone == ONCE):
                wrong.append(f"{frames} frames drawn for {pictures} pictures of a view that is not shown")
            failed += bool(wrong)
            last = want
            print(("FAIL " if wrong else "ok   ") + f"{number:02} {step}: " + ("; ".join(wrong) or f"the same screen, {got} partial frames"), flush=True)
    finally:
        stock.quit()
        ours.quit()
print(f"picture-check: {failed} of {len(STEPS)} failed" if failed else "picture-check: ok")
sys.exit(1 if failed else 0)
