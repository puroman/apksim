#!/usr/bin/env python3
"""What scripts/drive.py and scripts/ctl.py print of the commands they send (#913).

An instance logs the text of `type`, `type64`, `autofill fill`, `devpush`, `system deliver|result|bind|broadcast`, of a
`key` that types (#1129), of `clipboard set` and of an `auth` token (#1241) by its length only (CommandLog.java), so that a password or a pasted token stays out of a terminal, a CI log and an agent's transcript. The
`command -> reply` line of the two clients must not undo that. A fake instance (a socket on an ephemeral port that
answers `ok` and keeps every line it gets) stands in for `--control auto`. For each command the check wants:
  - the instance receives the whole command, as typed;
  - the client prints the length, not the text, and nothing reaches stderr;
  - a command without a payload is printed as typed.
Usage: control-echo-check.py. Needs no runtime build and no APK; the text is a made-up string.
"""
import base64, os, socket, subprocess, sys, tempfile, threading

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SECRET = "FAKE-SECRET-4711"
N = len(SECRET)
B64 = base64.b64encode(SECRET.encode()).decode()
EXTRAS = f"token={SECRET}"

# (command, what the client may print for it). The list is CommandLog.java's (the instance's log line), which both
# clients' `shown_command` follow; add a row whenever that line or either client's `shown_command` gains a command.
CASES = [
    (f"type {SECRET}", f"type ({N} characters)"),
    (f"checked type {SECRET}", f"checked type ({N} characters)"),
    (f"type {SECRET} {SECRET}", f"type ({2 * N + 1} characters)"),
    (f"type64 {B64}", f"type64 ({len(B64)} Base64 characters)"),
    (f"autofill fill {SECRET}", f"autofill fill ({N} characters)"),
    (f"devpush example.app {SECRET}", f"devpush example.app ({N} characters)"),
    *((f"system {verb} example.app {EXTRAS}", f"system {verb} example.app ({len(EXTRAS)} characters)")
      for verb in ("deliver", "result", "bind", "broadcast")),
    (f"clipboard set {SECRET}", f"clipboard set ({N} characters)"),
    (f"auth {SECRET}", f"auth ({N} characters)"),
    # A password sent a key at a time: one line a key, without what tells a capital, a symbol or a space from a letter.
    *((f"key {k}", "key (1 characters)") for k in ("H shift", "h", "A 1 shift", "7", "1 shift", "SPACE", "MINUS shift", "AT",
                                                 "NUMPAD_ADD", "NUMPAD_7", "SHIFT_LEFT", "E alt", "NUMPAD_7 numlock", "H capslock", "!", "\u00df")),
    ("key SPACE 3", "key (3 characters)"),
    *((f"key {k}", f"key {k}") for k in ("ENTER", "DEL 2", "TAB", "BACK", "DPAD_LEFT shift", "NUMPAD_ENTER", "A 1 ctrl", "Z ctrl shift",
                                         "V meta", "NO_SUCH_KEY")),
    ("tap 733 1533", "tap 733 1533"),
    ("clipboard get", "clipboard get"),
    ("nodes", "nodes"),
]


class FakeInstance:
    """Answers `ok` to every line and keeps the lines, in the order they came."""

    def __init__(self):
        self.lines = []
        self.server = socket.create_server(("127.0.0.1", 0))
        self.port = self.server.getsockname()[1]
        threading.Thread(target=self.accept, daemon=True).start()

    def accept(self):
        while True:
            try:
                conn, _ = self.server.accept()
            except OSError:
                return
            threading.Thread(target=self.talk, args=(conn,), daemon=True).start()

    def talk(self, conn):
        with conn, conn.makefile("rw") as f:
            for line in f:
                self.lines.append(line.rstrip("\n"))  # kept before the reply, so the client's exit means it is here
                f.write("ok\n")
                f.flush()


def run(argv, env):
    r = subprocess.run([sys.executable, *argv], cwd=ROOT, env=env, capture_output=True, text=True, timeout=60)
    return r.returncode, r.stdout, r.stderr


def main():
    failures = []

    def expect(what, ok, detail=""):
        if not ok:
            failures.append(f"{what}: {detail}")

    instance = FakeInstance()
    with tempfile.TemporaryDirectory() as home:
        # ctl.py finds an instance by the control.port file of a live PID under $APKSIM_HOME/tmp; this process is live.
        slot = os.path.join(home, "tmp", str(os.getpid()))
        os.makedirs(slot)
        with open(os.path.join(slot, "control.port"), "w") as f:
            f.write(str(instance.port))
        with open(os.path.join(slot, "launch.info"), "w") as f:
            f.write("apk=/example/app.apk\ndevice=phone\n")
        env = {k: v for k, v in os.environ.items() if not k.startswith("APKSIM_")}
        env.update(APKSIM_HOME=home, APKSIM_DRIVE_TRIES="1")
        ctl, drive = "scripts/ctl.py", "scripts/drive.py"

        for cmd, shown in CASES:
            runs = [
                ("drive.py", [drive, str(instance.port), cmd], f"{shown} -> ok\n"),
                # One command prints the reply alone, which cannot echo anything.
                ("ctl.py, one command", [ctl, *cmd.split(" ")], "ok\n"),
                # Several commands print `command -> reply` for each; a wait prints nothing.
                ("ctl.py, a chain", [ctl, f"wait 1; {cmd}; wait 1"], f"{shown} -> ok\n"),
            ]
            for client, argv, want in runs:
                instance.lines.clear()
                what = f"{client}, `{shown}`"
                code, out, err = run(argv, env)
                expect(what + " exit", code == 0, f"exit {code}, stderr {err!r}")
                expect(what + " reaches the instance", instance.lines == [cmd], f"the instance got {instance.lines!r}")
                expect(what + " output", out == want, f"printed {out!r}, wanted {want!r}")
                expect(what + " stderr", err == "", f"printed {err!r}")
                if shown != cmd and not cmd.startswith("key "):  # the text itself must not be anywhere, not only missing from the expected line
                    expect(what + " hides the text", SECRET not in out + err and B64 not in out + err,
                           f"found it in {(out + err)!r}")

        # A control token the client reads from its file is sent first and is not shown.
        token_file = os.path.join(home, "token")
        with open(token_file, "w") as f:
            f.write(SECRET + "\n")
        instance.lines.clear()
        code, out, err = run([drive, str(instance.port), "ping"], dict(env, APKSIM_CONTROL_TOKEN_FILE=token_file))
        expect("drive.py with a token file", code == 0 and instance.lines == [f"auth {SECRET}", "ping"],
               f"exit {code}, the instance got {instance.lines!r}, stderr {err!r}")
        expect("drive.py with a token file output", out == "ping -> ok\n" and err == "", f"printed {out!r}, {err!r}")

    instance.server.close()
    if failures:
        print("\n".join(failures), file=sys.stderr)
        print(f"control echo: {len(failures)} check(s) failed", file=sys.stderr)
        return 1
    print(f"control echo: {len(CASES)} commands through drive.py and ctl.py reach the instance whole and print without their text")
    return 0


if __name__ == "__main__":
    sys.exit(main())
