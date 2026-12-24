#!/usr/bin/env python3
"""Checks `apksim serve`'s warm-launch standby against its session limit (docs/serve.md `--warm-standby`).

    scripts/serve-standby-check.py URL --token FILE [--exec "docker exec NAME"] [--tmp /tmp]

URL is a server started with `--max 1` and the standby on (its default). With nothing running a standby waits; a
session takes it, at the size it asks for, and none is started again while that session runs (no session could take
one), past the first frame and the second after it when an instance used to start the next; once the session ends, one
waits again. The standbys are read from their claims (`apksim-standby-*.pid` in the instances' temporary folder; ready
ones have their socket beside it) through --exec (the container serve runs in), or on this machine without it. Exits 1
on any failure.
"""
import argparse
import importlib.util
import json
import os
import shlex
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("serve_check", os.path.join(HERE, "serve-check.py"))
sc = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sc)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("url")
    ap.add_argument("--token")
    ap.add_argument("--exec", default="", help="command prefix that runs a command where serve runs (docker exec NAME)")
    ap.add_argument("--tmp", default="/tmp", help="the instances' temporary folder there (TMPDIR)")
    a = ap.parse_args()
    token = open(a.token).read().strip() if a.token else None

    def waiting(ready=False):
        """Standbys whose claim names a live process (booting or ready); with ready, only those whose socket is up."""
        code = ("import glob, os\nn = 0\nfor f in glob.glob(%r):\n    try:\n        os.kill(int(open(f).read().strip()), 0)\n"
                "        if %r and not os.path.exists(f[:-4]):\n            continue\n"
                "        n += 1\n    except Exception:\n        pass\nprint(n)\n") % (os.path.join(a.tmp, "apksim-standby-*.pid"), ready)
        out = subprocess.run(shlex.split(a.exec) + ["python3", "-c", code], capture_output=True, text=True)
        return int(out.stdout.strip() or "0")

    def wait_for(what, cond, seconds):
        end = time.time() + seconds
        while time.time() < end:
            if cond():
                return True
            time.sleep(0.25)
        sc.check(False, what)
        return False

    def sessions():
        st, body = sc.http(a.url, "/api/status", token)
        return len(json.loads(body).get("sessions", [])) if st == 200 else -1

    st, body = sc.http(a.url, "/api/apps", token)
    sc.check(st == 200, f"/api/apps answers ({st})")
    app = json.loads(body)[0]["id"]
    # Booting can take a while on a slow runner (and the cache warm-up runs beside it). Ready, not only claimed: a
    # launch passes over a standby still booting (apksim-client waits only for one booting a second or more), goes cold,
    # and that standby then finishes beside the only session allowed, which is not what this checks.
    if wait_for("a standby waits before any session (120 s)", lambda: waiting(ready=True) >= 1, 120):
        sc.check(True, "a standby waits before any session")
    s = sc.Session(a.url, token, app, "tablet", still=False)
    got = s.pump(240, until=lambda: len(s.frames) > 0)
    sc.check(got, "the session's first frame")
    if got:
        size = s.frames[0][4:6]  # the launch's --device, not the phone a standby warms up as (Device.peek)
        sc.check(size == (2560, 1600), f"a tablet session taken by the standby shows 2560x1600 (got {size})")
        # An instance used to start the next standby a second after its first frame: watch well past that.
        seen = 0
        end = time.time() + 6
        while time.time() < end:
            seen = max(seen, waiting())
            s.pump(0.25)
        sc.check(seen == 0, f"no standby while the only session allowed runs (saw {seen} in the 6 s after its first frame)")
    try:
        s.ws.s.close()
    except OSError:
        pass
    wait_for("the session ends (30 s)", lambda: sessions() == 0, 30)
    if wait_for("a standby waits again after the session ended (120 s)", lambda: waiting(ready=True) >= 1, 120):
        sc.check(True, "a standby waits again once the session ended")
    sc.finish()


if __name__ == "__main__":
    main()
