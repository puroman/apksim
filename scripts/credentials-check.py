#!/usr/bin/env python3
"""Checks what Credential Manager answers an app on a device without a credential provider (issue 1297), on
testapks/credentials-fixture: the framework's class and androidx's, without and with credentials-play-services-auth.
The expected answers are an API 36 emulator's (the AOSP image, which has no provider).

    scripts/credentials-check.py                    on this checkout, two launches; exits 1 if any check fails
    scripts/credentials-check.py --serial SERIAL    the same on a device or emulator (installs and removes the fixture)
    scripts/credentials-check.py --print            prints every answer, too"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import re
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "dev.apksim.credentials"
FRAMEWORK_NONE = "error TYPE_NO_CREDENTIAL (No credentials available on this device.) on its executor"
ANDROIDX_NONE = "error NoCredentialException (No credentials available on this device.) on its executor"
EXPECTED = {
    "manager": "true, feature: true",
    "framework get": FRAMEWORK_NONE,
    "framework create": "error TYPE_NO_CREATE_OPTIONS (No create options available.) on its executor",
    "framework clear": "error UNKNOWN (No credentials available on this device) on its executor",
    "framework prepare": "result on its executor",
    "framework get, prepared": "error TYPE_NO_CREDENTIAL (null) on its executor",
    "prepared, has a password": "threw SecurityException",
    "cancelled before, get": "no answer",
    "cancelled before, create": "no answer",
    "cancelled before, clear": "no answer",
    "cancelled before, prepare": "no answer",
    "cancelled after, get": FRAMEWORK_NONE,
    "direct executor, get": "on another thread",
    "origin, get": "threw SecurityException",
    "origin, prepare": "threw SecurityException",
    "origin, create": "threw SecurityException",
    "allowed providers, get": "threw SecurityException",
    "own provider enabled": "false",
    "another app's provider enabled": "threw IllegalArgumentException",
    "androidx get password": ANDROIDX_NONE,
    "androidx get Google": ANDROIDX_NONE,
    "androidx create password": "error CreateCredentialCustomException (No create options available.) on its executor",
    "androidx prepare": "result on its executor",
    "androidx clear": "error ClearCredentialUnknownException (null) on its executor",
    "androidx clear restore": "error ClearCredentialUnknownException (clearCredentialStateAsync no provider dependencies found - "
                              "please ensure the desired provider dependencies are added) on another thread",
    "androidx cancelled before, get": "no answer",
}


def answers(text):
    lines = re.findall(r"credfixture: (.+?)\s*$", text, re.M)
    return dict(line.split(": ", 1) for line in lines if ": " in line) if "done" in lines else None


def wait(read, seconds, alive=lambda: True):
    end = time.time() + seconds
    while time.time() < end and alive():
        got = answers(read())
        if got:
            return got
        time.sleep(0.2)
    return {}


def on_apksim(flavour, apk):
    out = ROOT / "work/credentials-check"
    out.mkdir(parents=True, exist_ok=True)
    log = out / f"{flavour}.log"
    with log.open("w") as f:
        app = subprocess.Popen([str(ROOT / "apksim"), "--headless", "--control", "auto", "--data-slots", "cred" + flavour, "--fresh",
                                str(apk)], stdout=f, stderr=subprocess.STDOUT)

    def drive(command):
        port = re.search(r"control\D+(?:127\.0\.0\.1:)?(\d{4,5})\b", log.read_text(errors="replace"))
        if port:
            subprocess.run([sys.executable, str(ROOT / "scripts/drive.py"), port[1], command], capture_output=True, timeout=20)
        return bool(port)

    try:
        end = time.time() + 60
        while time.time() < end and app.poll() is None and not drive("logcat on"):  # the fixture reports 4 s after its start
            time.sleep(0.1)
        return wait(lambda: log.read_text(errors="replace"), 30, lambda: app.poll() is None)
    finally:
        drive("quit")
        try:
            app.wait(10)
        except subprocess.TimeoutExpired:
            app.terminate()


def on_device(serial, apk):
    def adb(*args):
        return subprocess.run(["adb", "-s", serial, *args], capture_output=True, text=True, timeout=120).stdout
    adb("install", "-r", str(apk))
    try:
        adb("logcat", "-c")
        adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
        return wait(lambda: adb("logcat", "-d", "-s", "credfixture"), 60)
    finally:
        adb("uninstall", PACKAGE)


parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
parser.add_argument("--serial")
parser.add_argument("--print", action="store_true", dest="show")
options = parser.parse_args()
apks = {f: ROOT / f"testapks/credentials-fixture/credentials-fixture-{f}.apk" for f in ("plain", "play")}
if options.serial:
    results = {f: on_device(options.serial, apk) for f, apk in apks.items()}
else:
    with ThreadPoolExecutor() as pool:
        results = dict(zip(apks, pool.map(on_apksim, apks, apks.values())))
failures = 0
for flavour, got in results.items():
    for case, want in EXPECTED.items():
        answer = got.get(case, "no line")
        ok = answer == want
        failures += not ok
        print(("ok   " if ok else "FAIL ") + f"{flavour}: {case}" + ("" if ok and not options.show else f": {answer}") + ("" if ok else f", wanted {want}"))
print(f"credentials-check: {failures} failed" if failures else "credentials-check: ok")
sys.exit(1 if failures else 0)
