#!/usr/bin/env python3
"""Checks that a view's GL frames are right for whatever asks for pixels while nothing shows the screen (EglWindow,
rendering.md "Window surfaces" and "Frames that nothing shows"), on testapks/glframe-fixture: a TextureView whose
frame K is one colour, so a picture says which frame it shows. Headless, the frames are kept on the GPU and not drawn;
each consumer starts on such a screen and must get the current frame at once, every later one while it watches, and
leave the screen undrawn again when it goes:

 - `shot`, `adb screencap`, a frame stream (`stream`), `record start|stop` and `adb screenrecord`;
 - after the view changed size, after a rotation, with EGL_BUFFER_PRESERVED, from the background;
 - after the app destroyed the window's surface, or its context and then the surface (the view keeps its last frame);
 - after the idle trim gave the screen's buffer back, and with the view not visible (no frame of the window then);
 - with OpenGL ES 1, where frames cannot be kept and are read at each swap as before.

    scripts/kept-frame-check.py     macOS; about a minute. The adb steps are left out where there is no adb."""
from pathlib import Path
import os
import re
import shutil
import socket
import struct
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
import png_pixels  # noqa: E402

APK = ROOT / "testapks/glframe-fixture/glframe-fixture.apk"
OUT = ROOT / "work/kept-frame-check"
ADB = shutil.which("adb") or next((p for p in [os.path.expanduser("~/Library/Android/sdk/platform-tools/adb")] if os.path.exists(p)), None)
failed = 0


def colour(k):
    return (k * 47 + 13 & 255, k * 89 + 7 & 255, k * 151 + 3 & 255)


def frame_of(rgb, low, high, slack):
    """The newest frame in [low, high] of this colour, give or take [slack] a channel; None when there is none."""
    for k in range(high, max(low, high - 255) - 1, -1):
        if all(abs(a - b) <= slack for a, b in zip(colour(k), rgb)):
            return k
    return None


def check(ok, what):
    global failed
    failed += not ok
    print(("ok   " if ok else "FAIL ") + what, flush=True)
    return ok


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def bmp_pixel(path):
    """(width, height, pixel(x, y) -> (r, g, b)) of what sips makes of a JPEG."""
    bmp = Path(str(path) + ".bmp")
    subprocess.run(["sips", "-s", "format", "bmp", str(path), "--out", str(bmp)], check=True, capture_output=True)
    d = bmp.read_bytes()
    bmp.unlink()
    start, width, height, bits = struct.unpack_from("<I", d, 10)[0], *struct.unpack_from("<ii", d, 18), struct.unpack_from("<H", d, 28)[0]
    row = (width * bits // 8 + 3) & ~3

    def pixel(x, y):
        at = start + (height - 1 - y if height > 0 else y) * row + x * bits // 8
        return (d[at + 2], d[at + 1], d[at])
    return width, abs(height), pixel


class Instance:
    def __init__(self):
        shutil.rmtree(OUT, ignore_errors=True)
        (OUT / "home/tmp").mkdir(parents=True)
        self.log = OUT / "app.log"
        self.env = dict(os.environ, APKSIM_HOME=str(OUT / "home"))
        self.adb = f"localhost:{free_port()}" if ADB else None
        options = ["--adb", self.adb.split(":")[1]] if ADB else []
        with self.log.open("w") as f:
            self.app = subprocess.Popen([str(ROOT / "apksim"), "--no-defaults", "--headless", "--gles", "on", "--control", "auto", *options, str(APK)],
                                        stdout=f, stderr=subprocess.STDOUT, env=self.env)
        self.wait(lambda text: "glframefixture: ready" in text, 90)
        self.port = int(re.search(r"control\D+(?:127\.0\.0\.1:)?(\d{4,5})\b", self.text())[1])
        self.at = None
        if ADB:
            subprocess.run([ADB, "connect", self.adb], capture_output=True)

    def text(self):
        return self.log.read_text(errors="replace")

    def wait(self, done, seconds):
        end = time.time() + seconds
        while not done(self.text()):
            if time.time() > end or self.app.poll() is not None:
                self.app.terminate()
                sys.exit(f"kept-frame-check: {self.log} waited in vain\n{self.text()[-1500:]}")
            time.sleep(0.02)

    def ask(self, *command):
        with socket.create_connection(("127.0.0.1", self.port), timeout=60) as s:
            s.sendall((" ".join(command) + "\n").encode())
            return s.makefile().readline().strip()

    def go(self, step):
        """Takes the fixture's step; the last frame it swapped."""
        before = self.text().count(": shown ")
        self.ask("open", f"glframefixture://go?do={step}")
        self.wait(lambda text: text.count(": shown ") > before, 30)
        frame, *self.at = map(int, re.findall(r": shown \S+ frame=(\d+) at=(\d+),(\d+),(\d+),(\d+)", self.text())[-1])
        return frame

    def stats(self):
        """Frames drawn, and the views' GL frames read as swapped, kept, and read later."""
        line = self.ask("stats")
        return (int(re.search(r"drawn=(\d+)", line)[1]), *map(int, re.search(r"glFrames=(\d+)/(\d+)/(\d+)", line).groups()))

    def frames(self):
        """Frames of the window, drawn or only recorded."""
        return int(re.search(r"frames=(\d+)", self.ask("stats"))[1])

    def spot(self, size, quarter=None):
        """The middle of the view, or of one quarter of it (bit 0: right, bit 1: top), in a picture of [size]."""
        left, top, width, height = self.at
        x = left + width * (1 + 2 * (quarter & 1)) // 4 if quarter is not None else left + width // 2
        y = top + height - height * (1 + 2 * (quarter >> 1 & 1)) // 4 if quarter is not None else top + height // 2
        screen = self.shot_size  # device pixels, which the fixture's place is in
        return x * size[0] // screen[0], y * size[1] // screen[1]

    def shot(self, name, quarter=None):
        path = OUT / "home/tmp" / f"{name}.png"
        self.ask("shot", str(path))
        width, height, pixel = png_pixels.read_png(str(path))
        self.shot_size = (width, height)
        self.beside = tuple(pixel(width - 4, height // 2)[:3])  # the window's white, far from the view
        return tuple(pixel(*self.spot((width, height), quarter))[:3])

    def jpeg(self, data, name):
        path = OUT / "home/tmp" / f"{name}.jpg"
        path.write_bytes(data)
        width, height, pixel = bmp_pixel(path)
        return pixel(*self.spot((width, height)))

    def undrawn(self, what, moving):
        """Nothing draws the screen: over half a second no frame is drawn, and a moving view's frames are kept, not read."""
        a = self.stats()
        time.sleep(0.5)
        b = self.stats()
        check(b[0] == a[0] and b[1] == a[1] and (b[2] - a[2] > 10 if moving else True),
              f"{what}: the screen is not drawn ({b[0] - a[0]} frames drawn, {b[1] - a[1]} read, {b[2] - a[2]} kept in 0.5 s)")

    def quit(self):
        if ADB:
            subprocess.run([ADB, "disconnect", self.adb], capture_output=True)
        try:
            self.ask("quit")
            self.app.wait(10)
        except (OSError, subprocess.TimeoutExpired):
            self.app.terminate()


def movie(app, path, name, since):
    """A recording of the moving view: its first frame is the one on the screen as it started, and they go on."""
    data = Path(path).read_bytes()
    frames, at = [], 0
    while (at := data.find(b"00dc", at)) >= 0:
        size = struct.unpack_from("<I", data, at + 4)[0]
        if data[at + 8:at + 10] == b"\xff\xd8":
            frames.append(data[at + 8:at + 8 + size])
        at += 8
    now = app.go("frame")
    seen = [frame_of(app.jpeg(f, name), since - 2, now, 12) for f in (frames[:1] + frames[-1:])]
    check(len(frames) >= 10 and None not in seen and seen[0] <= since + 30 and seen[1] > seen[0] + 10,
          f"{name}: {len(frames)} pictures, from frame {seen[:1]} (started at {since}) to {seen[1:]} (now {now})")


def main():
    app = Instance()
    try:
        start = app.stats()
        last = app.go("draw&n=5")
        s = app.stats()
        check(s[0] == start[0] and s[1] == start[1] and s[2] - start[2] == 5 and s[3] - start[3] == 1,
              f"five frames on a screen nothing shows: none drawn, none read as swapped, 5 kept, the first read at once as the proof {s} from {start}")
        got = app.shot("first")
        s2 = app.stats()
        check(got == colour(last) and s2[3] - s[3] == 1, f"shot: frame {last} {colour(last)}, read then; got {got}")
        got = app.shot("again")
        check(got == colour(last) and app.stats()[3] == s2[3], f"shot again: the same frame, not read again; got {got}")

        app.go("run")
        app.undrawn("a moving view", True)
        since = app.go("frame")
        got = app.shot("moving")
        now = app.go("frame")
        check(frame_of(got, since - 1, now, 0) is not None, f"shot of the moving view: a frame from {since} to {now}, got {frame_of(got, 0, now, 0)}")
        app.undrawn("after shot", True)

        if ADB:
            since = app.go("frame")
            png = OUT / "home/tmp/screencap.png"
            with png.open("wb") as f:
                subprocess.run([ADB, "-s", app.adb, "exec-out", "screencap", "-p"], stdout=f, timeout=60)
            now = app.go("frame")
            width, height, pixel = png_pixels.read_png(str(png))
            got = tuple(pixel(*app.spot((width, height)))[:3])
            check(frame_of(got, since - 1, now, 0) is not None, f"adb screencap: a frame from {since} to {now}, got {frame_of(got, 0, now, 0)}")
            app.undrawn("after adb screencap", True)
        else:
            print("     no adb: screencap and screenrecord are not checked")

        since = app.go("frame")
        a = app.stats()
        with socket.create_connection(("127.0.0.1", app.port), timeout=10) as s:
            f = s.makefile("rb")
            s.sendall(b"stream 90\n")
            f.readline()
            seen, end = [], time.time() + 1.5
            while time.time() < end:
                body = f.read(struct.unpack(">i", f.read(4))[0])
                seen.append(body[body.find(b"\xff\xd8"):])
            now = app.go("frame")
            b = app.stats()
            f.close()  # the socket closes with its last user: that is how the instance learns the viewer went
        frames = [frame_of(app.jpeg(j, "stream"), since - 2, now, 12) for j in seen]
        steps = [y - x for x, y in zip(frames, frames[1:])] if None not in frames else []
        check(len(frames) >= 30 and None not in frames and frames[0] <= since + 15 and min(steps) >= 0 and max(steps) <= 12,
              f"stream: {len(frames)} pictures in 1.5 s, the first of frame {frames[:1]} (started at {since}), "
              f"none older than the one before and at most {max(steps, default='?')} frames between two")
        check(b[0] - a[0] >= 30 and b[1] - a[1] >= 30, f"while it streams the screen is drawn and the frames are read ({b[0] - a[0]} drawn, {b[1] - a[1]} read)")
        time.sleep(0.3)
        app.undrawn("after the stream", True)

        since = app.go("frame")
        avi = OUT / "home/tmp/record.avi"
        app.ask("record", "start", str(avi))
        time.sleep(1.5)
        app.ask("record", "stop")
        movie(app, avi, "record", since)
        app.undrawn("after record stop", True)

        if ADB:
            since = app.go("frame")
            subprocess.run([ADB, "-s", app.adb, "shell", "screenrecord", "--time-limit", "2", "/sdcard/kept.avi"], capture_output=True, timeout=60)
            subprocess.run([ADB, "-s", app.adb, "pull", "/sdcard/kept.avi", str(OUT / "home/tmp/screenrecord.avi")], capture_output=True, timeout=60)
            movie(app, OUT / "home/tmp/screenrecord.avi", "adb screenrecord", since)
            app.undrawn("after adb screenrecord", True)

        app.go("stop")
        app.go("draw&n=3")
        app.go("resize")
        last = app.go("draw&n=2")
        got = app.shot("resized")
        check(got == colour(last), f"after the view changed its size: frame {last} at {app.at}, got {frame_of(got, 0, last, 0)}")
        app.ask("rotate")
        time.sleep(1)
        last = app.go("draw&n=2")
        got = app.shot("rotated")
        check(got == colour(last), f"rotated: frame {last} at {app.at}, got {frame_of(got, 0, last, 0)}")
        app.ask("rotate")
        time.sleep(1)
        last = app.go("draw&n=2")
        got = app.shot("upright")
        check(got == colour(last), f"and back: frame {last} at {app.at}, got {frame_of(got, 0, last, 0)}")

        app.go("preserved")
        last = app.go("draw&n=6")
        quarters = {k & 3: k for k in range(last - 3, last + 1)}
        got = {q: app.shot("preserved", q) for q in quarters}
        check(all(got[q] == colour(k) for q, k in quarters.items()),
              f"EGL_BUFFER_PRESERVED, a quarter a frame: the last four frames, one in each; got {[frame_of(got[q], 0, last, 0) for q in sorted(got)]}, want {[quarters[q] for q in sorted(quarters)]}")
        app.go("es2")  # a window of one colour again

        app.go("run")
        app.ask("home")
        time.sleep(1)
        app.undrawn("in the background", False)
        last = app.go("stop")
        time.sleep(0.3)
        got = app.shot("foreground")
        check(got == colour(last), f"back from the background: frame {last}, got {frame_of(got, 0, last, 0)}")

        last = app.go("draw&n=3")
        app.go("close")
        got = app.shot("closed")
        check(got == colour(last), f"the surface destroyed after frames nobody read: the view keeps frame {last}, got {frame_of(got, 0, last, 0)}")
        app.go("open")
        last = app.go("draw&n=2")
        got = app.shot("opened")
        check(got == colour(last), f"a new surface: frame {last}, got {frame_of(got, 0, last, 0)}")
        last = app.go("draw&n=3")
        app.go("close-context")
        got = app.shot("closed-context")
        check(got == colour(last), f"the context destroyed, then the surface: the view keeps frame {last}, got {frame_of(got, 0, last, 0)}")
        app.go("open")
        last = app.go("draw&n=2")
        got = app.shot("opened-context")
        check(got == colour(last), f"a new context and surface: frame {last}, got {frame_of(got, 0, last, 0)}")

        # The screen's buffer is given back after 3 s still (Host's idle trim): the frame after that is all of the screen,
        # not the view's part of it in a new, empty buffer.
        last = app.go("draw&n=2")
        app.shot("before-trim")
        before = app.beside
        time.sleep(5)
        last = app.go("draw")
        got = app.shot("after-trim")
        check(got == colour(last) and app.beside == before == (255, 255, 255),
              f"a frame after the idle trim: frame {last}, got {frame_of(got, 0, last, 0)}, and beside the view {app.beside}, {before} before")

        # A view that is not visible: its frames go on, and the window records no frame for them.
        app.go("hide")
        app.go("run")
        time.sleep(0.3)
        a = app.frames()
        time.sleep(0.5)
        b = app.frames()
        last = app.go("stop")
        check(b == a, f"a view that is not visible: {b - a} frames of the window in 0.5 s of its pictures")
        app.go("show")
        time.sleep(0.3)
        got = app.shot("shown-again")
        check(got == colour(last), f"visible again: frame {last}, got {frame_of(got, 0, last, 0)}")

        app.go("es1")
        a = app.stats()
        last = app.go("draw&n=3")
        b = app.stats()
        got = app.shot("es1")
        check(got == colour(last) and b[1] - a[1] == 3 and b[2] == a[2],
              f"OpenGL ES 1: each frame is read as it is swapped ({b[1] - a[1]} read, {b[2] - a[2]} kept), frame {last}, got {frame_of(got, 0, last, 0)}")
        app.go("es3")
        a = app.stats()
        last = app.go("draw&n=3")
        b = app.stats()
        got = app.shot("es3")
        check(got == colour(last) and b[1] == a[1] and b[2] - a[2] == 3,
              f"OpenGL ES 3: kept again ({b[1] - a[1]} read, {b[2] - a[2]} kept), frame {last}, got {frame_of(got, 0, last, 0)}")
        crashed = re.findall(r"FATAL EXCEPTION.*|\[apksim\] exit [1-9].*", app.text())
        check(not crashed, f"no crash {crashed[:1]}")
    finally:
        app.quit()
    print("kept-frame-check: " + (f"{failed} failed" if failed else "ok"))
    sys.exit(1 if failed else 0)


main()
