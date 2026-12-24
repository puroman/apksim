#!/usr/bin/env python3
"""Cross-app activities (docs/multi-app.md phase 3): two apps, each in an apksim instance of its own, with this script
as their system process, doing what `apksim os` (native/shell.m) does over the same protocol (dev.apksim.SystemLink):
it tells each instance about the other (`system peer APK`), reads `[apksim] system: start|result ...` lines from
their output, and hands intents and results across (`system deliver`, `system result`).

Checked:
- the other app known from the launch (`--peer`): the test app, started with the peer's APK named, has the peer in its
  PackageManager in Application.onCreate, before the system has said a word (an app that looks for a companion app or
  binds its service at startup found nothing when `system peer` was the only way);
- package visibility: the test app names the peer in <queries> and sees it; the peer, with no <queries>, does not see
  the test app (both in PackageManager, on their screens);
- the test app's startActivityForResult with the peer's implicit ANSWER action goes to the peer, which shows the
  question, and its answer comes back to the test app ("answer: ok, 42 from dev.apksim.peer");
- Decline comes back as cancelled;
- a no-switch control: a unique token is answered once, and a Decline is cancelled once (the caller counts callbacks);
- a request left pending while the peer is left, an unrelated app is visited and the peer is opened again: no result
  arrives early; the peer then answers with the unique token, the caller gets exactly one callback, and another switch
  does not deliver it again. The same pending switch is repeated for cancellation. This is the headless protocol path
  (this script stands in for the shell); the macOS shell path is scripts/multiapp-check.sh;
- an explicit intent for the peer's activity that is not exported is refused in the test app (cancelled), and never
  reaches the system;
- ACTION_PICK of a type the test app's own picker has opens that picker, from the test app and from the peer, which does
  not see the test app: not the Mac's file panel, for which a stand-in documents app resolves such requests;
- services across apps (phase 4), each app's binder endpoint closing a connection that does not open with its key; the test app binds the peer's exported PeerService (`bind` to the system, `system
  bind` to the peer, `bound` back, `system bound` to the test app) and calls it through AIDL: a return value, strings,
  a one-way call whose callback (the test app's own binder) the peer calls back on a binder thread, the callback
  handed back as the same object, ParcelFileDescriptors each way (a returned one and an argument, its offset kept, and copies of both), and 10,000 calls (the mean is printed, and must stay under 1 ms); a service that is
  not exported is refused with SecurityException without reaching the system; unbinding reaches the peer; and when
  the peer's app ends, the test app's connection is told (onServiceDisconnected, onBindingDied) and so is its
  linkToDeath;
- content providers and broadcasts across apps (phase 4): the test app's ContentResolver reaches the peer's exported
  provider (`provider` to the system, `system bind` of the made-up provider component to the peer, `system bound` back
  to the test app on a connection of its own, since the asking thread may be the main thread, as it is for getType):
  insert, update, query (columns of three types), delete, call, a file through openInputStream; the provider sees the
  test app as the caller (Binder.getCallingUid's package, getCallingPackage); a provider that is not exported is refused
  with SecurityException without reaching the system; an explicit broadcast with a URI grant reaches the peer's manifest
  receiver (`broadcast` to the system, `system broadcast` to the peer), which reads the test app's provider that is not
  exported through the grant (and is refused another URI of it, which was not granted) and answers with a broadcast the test app's RECEIVER_EXPORTED receiver gets;
- an app started with no activity (`--no-activity`, as a device starts a process for a bind, and what an app of
  services alone runs as): the peer started so has no activity, stays past the moment an app whose last activity
  finished is given, answers Home and Back over adb as done, and the test app binds its service.

Usage: crossapp-check.py LAUNCHER APP_APK PEER_APK   (in the Linux image: apksim app.apk peer.apk)
Exit 0 when it passes, 1 otherwise.
"""
import os
import queue
import re
import socket
import struct
import subprocess
import sys
import threading
import time

MARK = "[apksim] system: "


class Instance:
    """One app: its launcher process, its output read on a thread, its control port."""

    def __init__(self, launcher, apk, name, options=()):
        self.name, self.apk = name, apk
        self.lines = queue.Queue()  # the system lines it printed
        self.log = []
        self.port = None
        self.ready = threading.Event()
        self.proc = subprocess.Popen([launcher, "--headless", "--control", "auto", *options, apk], stdin=subprocess.DEVNULL,
                                     stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1)
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        for line in self.proc.stdout:
            line = line.rstrip("\n")
            self.log.append(line)
            m = re.search(r"\[apksim\] control port (\d+)", line)
            if m and self.port is None:
                self.port = int(m.group(1))
            if "first-frame" in line or ("[apksim]" in line and "first frame" in line):
                self.ready.set()
            if line.startswith(MARK):  # as the shell reads them: a line of its own
                self.lines.put(line[len(MARK):].split(" "))
        self.ready.set()

    def ctl(self, cmd, timeout=60.0):
        with socket.create_connection(("127.0.0.1", self.port), timeout=timeout) as s:
            s.sendall((cmd + "\n").encode())
            buf = b""
            while not buf.endswith(b"\n"):
                chunk = s.recv(1 << 20)
                if not chunk:
                    raise RuntimeError(f"{self.name}: connection closed before the reply to {cmd.split(' ')[0]!r}")
                buf += chunk
            return buf.decode(errors="replace").strip()

    def next_event(self, timeout):
        try:
            return self.lines.get(timeout=timeout)
        except queue.Empty:
            return None

    def shows(self, text, timeout=20.0):
        """Waits until the screen has a node whose text contains TEXT."""
        end = time.time() + timeout
        while time.time() < end:
            if text in self.ctl("nodes"):
                return True
            time.sleep(0.25)
        return False

    def device(self):
        """The port of its adb device (--adb auto)."""
        return next(int(m[1]) for m in (re.search(r"adb device on localhost:(\d+)", line) for line in list(self.log)) if m)

    def quit(self):
        try:
            if self.port:
                self.ctl("quit", 5)
        except Exception:
            pass
        try:
            self.proc.wait(10)
        except subprocess.TimeoutExpired:
            self.proc.kill()


def adb_shell(port, line):
    """(output, exit status) of a shell line on an instance's adb device: `adb shell` says no status here."""
    with socket.create_connection(("127.0.0.1", port), timeout=30) as s, s.makefile("rb") as f:
        def send(tag, a, b, data):
            s.sendall(struct.pack("<4s5I", tag, a, b, len(data), sum(data), int.from_bytes(tag, "little") ^ 0xffffffff) + data)
        send(b"CNXN", 0x01000001, 1 << 18, b"host::\0")
        send(b"OPEN", 1, 0, f"shell,v2,raw:{line}\0".encode())
        got, tag = b"", b""
        while tag != b"CLSE":
            tag, theirs, _, size, _, _ = struct.unpack("<4s5I", f.read(24))
            data = f.read(size)
            if tag == b"WRTE":
                got += data
                send(b"OKAY", 1, theirs, b"")
    out, status = b"", None
    while got:  # shell v2: a kind (3 is the exit status), a length, the bytes
        kind, size = struct.unpack("<BI", got[:5])
        if kind == 3:
            status = got[5]
        else:
            out += got[5:5 + size]
        got = got[5 + size:]
    return out.decode(errors="replace").strip(), status


def resolves(instance, url):
    """What the app's PackageManager answers for a VIEW of URL, asked over its adb device."""
    return adb_shell(instance.device(), f"cmd package resolve-activity -a android.intent.action.VIEW -d '{url}'")[0]


def main():
    launcher, app_apk, peer_apk = sys.argv[1:4]
    app = Instance(launcher, os.path.abspath(app_apk), "app", ("--adb", "auto", "--peer", os.path.abspath(peer_apk)))
    peer = Instance(launcher, os.path.abspath(peer_apk), "peer", ("--adb", "auto"))
    failures = []

    def fail(what):
        failures.append(what)
        print(f"crossapp-check: FAIL {what}", file=sys.stderr)

    def ok(what):
        print(f"crossapp-check: ok {what}")

    try:
        for i in (app, peer):
            if not i.ready.wait(300) or i.port is None:
                raise RuntimeError(f"{i.name} did not start:\n" + "\n".join(i.log[-30:]))
            i.ctl("settle")

        # 0. The test app was started with the peer named (--peer): it had it from its first line, and has it now,
        # before the system says anything.
        app.ctl("open apksim://crossapp")
        app.ctl("settle")
        if app.shows("peer installed: yes, at the app's start: yes"):
            ok("the other app is known from the launch (--peer), in Application.onCreate")
        else:
            fail("the test app, started with --peer, did not have the peer from its start: "
                 + ", ".join(re.findall(r"peer installed: [^|\n\"]*", app.ctl("nodes"))))

        # 1. Each learns about the other; visibility follows <queries>.
        a = app.ctl(f"system peer {peer.apk}")
        b = peer.ctl(f"system peer {app.apk}")
        if a != "ok dev.apksim.peer visible":
            fail(f"the test app's `system peer`: {a!r}, wanted the peer visible")
        if b != "ok dev.apksim.composeapp hidden":
            fail(f"the peer's `system peer`: {b!r}, wanted the test app hidden (no <queries>)")
        app.ctl("open apksim://crossapp")
        app.ctl("settle")
        if not app.shows("peer installed: yes"):
            fail("the test app's PackageManager does not show the peer")
        peer.ctl("home")  # its main screen reads PackageManager when it resumes
        peer.ctl("resume")
        peer.ctl("settle")
        if not peer.shows("sees the test app: no"):
            fail("the peer's PackageManager shows the test app, which is not in its <queries>")
        ok("package visibility by <queries>")
        # The stand-in browser too: the test app asks for a web page's in its <queries>, the peer for nothing.
        for i, wanted in ((app, "com.android.chrome/"), (peer, "No activity found")):
            said = resolves(i, "https://some.host/path?query=1")
            if wanted not in said:
                fail(f"a web page in {i.name} resolves to {said!r}, wanted {wanted!r}")
        ok("a browser is seen by <queries>")

        def ask(button, peer_button):
            """Taps BUTTON in the test app; carries the intent and the result across; returns the answer line."""
            app.ctl(f"tap-text {button}")
            ev = app.next_event(20)
            if not ev or ev[0] != "start" or len(ev) < 4:
                raise RuntimeError(f"no start from the test app after {button!r}: {ev}")
            req, intent, target = ev[1], ev[2], " ".join(ev[3:])
            if target != peer.apk:
                raise RuntimeError(f"the intent went to {target}, not the peer's APK")
            token = "7"
            r = peer.ctl(f"system deliver {token} {intent}")
            if r != "ok":
                raise RuntimeError(f"system deliver: {r}")
            peer.ctl("settle")
            if not peer.shows("question: six times seven?"):
                raise RuntimeError("the peer does not show the question it was asked")
            peer.ctl(f"tap-text {peer_button}")
            ev = peer.next_event(20)
            if not ev or ev[0] != "result" or ev[1] != token:
                raise RuntimeError(f"no result from the peer after {peer_button}: {ev}")
            r = app.ctl(f"system result {req} {ev[2]} {ev[3]}")
            if r != "ok":
                raise RuntimeError(f"system result: {r}")
            app.ctl("settle")

        # 2. An answer.
        ask("Ask the peer", "Answer")
        if app.shows("answer: ok, 42 from dev.apksim.peer"):
            ok("startActivityForResult across apps: the peer's answer came back")
        else:
            fail("the peer's answer did not reach the test app")

        # 3. Declined.
        ask("Ask the peer", "Decline")
        if app.shows("answer: cancelled"):
            ok("a declined request comes back cancelled")
        else:
            fail("the declined request did not come back cancelled")

        # 3b. Unique answers, callback counts, and a task switch while a request is pending. A third instance of the
        # test app is the unrelated app the switch visits. This script is the system: it homes and resumes instances
        # as the shell does, and it does not deliver a result until the peer actually answers.
        other = Instance(launcher, os.path.abspath(app_apk), "other")
        switch_tokens = iter(range(21, 80))

        def field(inst, label):
            text = inst.ctl("nodes")
            m = re.search(rf"{re.escape(label)}: ([^|\n\"]*)", text)
            return None if not m else m.group(1).strip()

        def show(inst):
            r = inst.ctl("resume")
            if r not in ("ok", "not hidden"):
                raise RuntimeError(f"{inst.name} resume: {r}")
            inst.ctl("settle")

        def hide(inst):
            r = inst.ctl("home")
            if r not in ("ok", "already home"):
                raise RuntimeError(f"{inst.name} home: {r}")

        def caller_view():
            show(app)
            return field(app, "callbacks"), field(app, "answer"), field(app, "asked"), app.ctl("nodes")

        def start_unique():
            show(app)
            app.ctl("open apksim://crossapp")
            app.ctl("settle")
            app.ctl("tap-text Ask uniquely")
            ev = app.next_event(20)
            if not ev or ev[0] != "start" or len(ev) < 4:
                raise RuntimeError(f"no start from the test app after Ask uniquely: {ev}")
            req, intent, target = ev[1], ev[2], " ".join(ev[3:])
            if target != peer.apk:
                raise RuntimeError(f"the intent went to {target}, not the peer's APK")
            token = str(next(switch_tokens))
            r = peer.ctl(f"system deliver {token} {intent}")
            if r != "ok":
                raise RuntimeError(f"system deliver: {r}")
            app.ctl("settle")  # the frame with the token, which the system line does not wait for
            asked = field(app, "asked")
            hide(app)  # the shell backgrounds the caller while the peer is in front
            show(peer)
            if not peer.shows("question: six times seven?"):
                raise RuntimeError("the peer does not show the question it was asked")
            peer_token = field(peer, "token")
            if not asked or asked == "none" or peer_token != asked:
                raise RuntimeError(f"unique token mismatch: caller asked {asked!r}, peer token {peer_token!r}")
            return req, token, asked

        def answer_pending(req, token, button):
            show(peer)
            peer.ctl(f"tap-text {button}")
            ev = peer.next_event(20)
            if not ev or ev[0] != "result" or ev[1] != token:
                raise RuntimeError(f"no result from the peer after {button}: {ev}")
            r = app.ctl(f"system result {req} {ev[2]} {ev[3]}")
            if r != "ok":
                raise RuntimeError(f"system result: {r}")
            show(app)

        def switch_through_other(leave):
            """Leave LEAVE before it answers, visit the unrelated app, and open LEAVE again."""
            hide(leave)
            show(other)
            hide(other)
            show(leave)

        def expect_pending(asked, when):
            callbacks, answer, seen, nodes = caller_view()
            hide(app)
            if callbacks != "0" or answer != "asking":
                fail(f"{when}: a result arrived early (callbacks: {callbacks}, answer: {answer})")
                return False
            if seen != asked:
                fail(f"{when}: the pending request's token changed ({seen!r}, wanted {asked!r})")
                return False
            stray = peer.next_event(0.4)
            if stray:
                fail(f"{when}: the peer produced a result while the request was still pending: {stray[:3]}")
                return False
            return True

        def expect_once(asked, want_answer, when):
            callbacks, answer, seen, nodes = caller_view()
            if callbacks != "1" or answer != want_answer:
                fail(f"{when}: wanted callbacks: 1 and {want_answer!r}, got callbacks: {callbacks}, answer: {answer}")
                return False
            return True

        try:
            if not other.ready.wait(300) or other.port is None:
                raise RuntimeError("the unrelated app did not start:\n" + "\n".join(other.log[-30:]))
            other.ctl("settle")
            hide(other)

            # No-switch control: unique answer, then cancellation.
            req, token, asked = start_unique()
            answer_pending(req, token, "Answer")
            if expect_once(asked, f"ok, {asked} from dev.apksim.peer", "no-switch unique answer"):
                ok("no-switch control: a unique answer arrives once")
            req, token, asked = start_unique()
            answer_pending(req, token, "Decline")
            if expect_once(asked, "cancelled", "no-switch cancellation"):
                ok("no-switch control: a declined request is cancelled once")

            # Pending request, leave the peer, visit an unrelated app, come back: no early result.
            req, token, asked = start_unique()
            switch_through_other(peer)
            if expect_pending(asked, "after leaving the peer and visiting another app"):
                ok("a pending request is not answered by leaving the peer and switching apps")
            answer_pending(req, token, "Answer")
            if expect_once(asked, f"ok, {asked} from dev.apksim.peer", "unique answer after a pending switch"):
                switch_through_other(app)
                if expect_once(asked, f"ok, {asked} from dev.apksim.peer", "unique answer after another switch"):
                    ok("after a pending switch, the unique answer arrives once and stays once")

            req, token, asked = start_unique()
            switch_through_other(peer)
            if expect_pending(asked, "after leaving the peer, before cancellation"):
                ok("a pending request is not cancelled by leaving the peer and switching apps")
            answer_pending(req, token, "Decline")
            if expect_once(asked, "cancelled", "cancellation after a pending switch"):
                switch_through_other(app)
                if expect_once(asked, "cancelled", "cancellation after another switch"):
                    ok("after a pending switch, cancellation arrives once and stays once")
        finally:
            other.quit()

        # 4. Not exported: refused in the test app, nothing for the system.
        app.ctl("open apksim://crossapp")
        app.ctl("settle")
        app.ctl("tap-text Ask a hidden activity")
        app.ctl("settle")
        ev = app.next_event(2)
        if ev:
            fail(f"an intent for an activity that is not exported reached the system: {ev[:2]}")
        elif not app.shows("answer: cancelled"):
            fail("the intent for an activity that is not exported was not answered cancelled")
        else:
            ok("an activity that is not exported is refused")

        # 4b. A request to pick a file or a picture (ACTION_PICK of a type the test app's own picker has): that picker,
        # not the Mac's file panel, which is for a request nothing else answers. In the app itself, and from the peer,
        # whose PackageManager does not show the test app.
        def picker_line(i):
            return next((l for l in reversed(i.log) if "file picker" in l), "no file picker either")

        def choose():
            app.ctl("settle")
            if not app.shows("The app's own picker", 5):
                raise RuntimeError(f"the test app's picker did not open: {picker_line(app)}")
            app.ctl("tap-text Choose the sample")
            app.ctl("settle")

        for _ in range(3):  # below the fold on a phone
            app.ctl("drag 411 1500 411 300")
            app.ctl("settle")
        app.ctl("tap-text Pick a sample")
        choose()
        if app.shows("sample: content://dev.apksim.composeapp.sample/1"):
            ok("the app's own picker answers its request")
        else:
            fail("the app's own picker did not answer")
        ev = app.next_event(1)
        if ev:
            fail(f"a request the app answers itself reached the system: {ev[:2]}")
        peer.ctl("restart")
        peer.ctl("settle")
        peer.ctl("tap-text Pick a sample")
        ev = peer.next_event(20)
        if not ev or ev[0] != "start" or " ".join(ev[3:]) != app.apk:
            raise RuntimeError(f"the peer's request did not go to the test app's picker: {ev or picker_line(peer)}")
        r = app.ctl(f"system deliver 9 {ev[2]}")
        if r != "ok":
            raise RuntimeError(f"system deliver: {r}")
        choose()
        back = app.next_event(20)
        if not back or back[:2] != ["result", "9"]:
            raise RuntimeError(f"no result from the test app's picker: {back}")
        peer.ctl(f"system result {ev[1]} {back[2]} {back[3]}")
        if peer.shows("sample: content://dev.apksim.composeapp.sample/1"):
            ok("another app's picker answers, which this app's PackageManager does not show")
        else:
            fail("the other app's pick did not come back")

        # 5. Services across apps.
        tokens = iter(range(11, 100))

        def bind():
            """Taps Bind; carries the bind to the peer and its binder back; returns (the test app's id, the token)."""
            app.ctl("tap-text Bind the service")
            ev = app.next_event(20)
            if not ev or ev[0] != "bind" or len(ev) < 4:
                raise RuntimeError(f"no bind from the test app: {ev}")
            if " ".join(ev[3:]) != peer.apk:
                raise RuntimeError(f"the bind went to {' '.join(ev[3:])}, not the peer's APK")
            token = next(tokens)
            r = peer.ctl(f"system bind {token} {ev[2]}")
            if r != "ok":
                raise RuntimeError(f"system bind: {r}")
            back = peer.next_event(20)
            if not back or back[0] != "bound" or back[1] != str(token) or len(back) != 4:
                raise RuntimeError(f"no bound from the peer: {back}")
            if back[2] == "0":
                raise RuntimeError("the peer's service returned no binder")
            r = app.ctl(f"system bound {ev[1]} {back[2]} {back[3]}")
            if r != "ok":
                raise RuntimeError(f"system bound: {r}")
            return ev[1], token, back[2]

        app.ctl("open apksim://crossapp")
        app.ctl("settle")
        _, first, endpoint = bind()
        if not app.shows("service: connected to .PeerService"):
            raise RuntimeError("the test app's connection was not told its service connected")
        ok("bindService across apps")

        # The peer's binder endpoint takes only connections that open with its key: a browser's request is closed.
        with socket.create_connection(("127.0.0.1", int(endpoint.split(":")[0])), timeout=10) as s:
            s.sendall(b"GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            try:
                closed = s.recv(1) == b""
            except (ConnectionResetError, socket.timeout):
                closed = True
        if closed:
            ok("a binder endpoint closes a connection without its key")
        else:
            fail("the binder endpoint answered a connection without its key")

        app.ctl("tap-text Call the service")
        if app.shows("calls: add 13=true, hello test app from dev.apksim.peer, echo same=true", 60):
            ok("AIDL calls across apps: a return value, strings, the caller's own binder handed back as itself")
        else:
            fail("the calls to the peer's service did not all answer: " + re.sub(r".*(calls: [^|\n]*).*", r"\1", app.ctl("nodes"), flags=re.S))
        if app.shows("files: note from dev.apksim.peer, peer read: Hello from the test app, copies too", 30):
            ok("ParcelFileDescriptors across apps, each way, the offset with them, and copies of them")
        else:
            fail("a file did not cross between the apps: " + re.sub(r".*(files: [^|\n]*).*", r"\1", app.ctl("nodes"), flags=re.S))
        if app.shows("callback: 2 from dev.apksim.peer on a binder thread"):
            ok("a one-way call whose callback the peer calls back")
        else:
            fail("the peer did not call the test app's callback back")
        if app.shows("latency: 10000 calls", 60):
            m = re.search(r"latency: 10000 calls, ([0-9.]+) us each(, WRONG SUM)?", app.ctl("nodes"))
            if not m or m.group(2):
                fail(f"the 10,000 calls: {m.group(0) if m else 'no latency line'}")
            elif float(m.group(1)) > 1000:
                fail(f"a call across apps takes {m.group(1)} us, over 1 ms")
            else:
                ok(f"10,000 calls across apps, {m.group(1)} us each")
        else:
            fail("the 10,000 calls did not finish")

        app.ctl("tap-text Bind a private one")
        app.ctl("settle")
        ev = app.next_event(2)
        if ev:
            fail(f"a bind to a service that is not exported reached the system: {ev[:2]}")
        elif not app.shows("private service: refused"):
            fail("a bind to a service that is not exported was not refused")
        else:
            ok("a service that is not exported is refused")

        app.ctl("tap-text Unbind")
        ev = app.next_event(20)
        if not ev or ev[0] != "unbind":
            fail(f"no unbind from the test app: {ev}")
        else:
            r = peer.ctl(f"system unbind {first}")
            if r != "ok":
                fail(f"the peer's `system unbind`: {r}")
            elif app.shows("service: unbound"):
                ok("unbindService across apps")
            else:
                fail("the test app did not show the service unbound")

        # 6. Content providers and broadcasts: the system's part runs on a thread of its own here, as the shell's does,
        # since the instances wait on each other (a provider asked for from a main thread).
        stop = threading.Event()
        routed = []

        def router():
            owner = {}  # token: (the app that asked, its id)
            while not stop.is_set():
                for src, dst in ((app, peer), (peer, app)):
                    ev = src.next_event(0.05)
                    if not ev:
                        continue
                    routed.append(f"{src.name}:{ev[0]}")
                    try:
                        if ev[0] == "provider" and len(ev) >= 4:
                            token = next(tokens)
                            owner[token] = (src, ev[1])
                            r = dst.ctl(f"system bind {token} {ev[2]}")
                            if r != "ok":
                                fail(f"{dst.name}'s `system bind` for a provider: {r}")
                        elif ev[0] in ("bound", "unbound") and int(ev[1]) in owner:
                            who, rid = owner[int(ev[1])]
                            # The reply to an outstanding provider request must get through even if a writer
                            # claimed the instance in the meantime. The system uses a separate connection.
                            with socket.create_connection(("127.0.0.1", who.port), timeout=10) as writer:
                                with writer.makefile("rw") as f:
                                    f.write("claim\n")
                                    f.flush()
                                    assert f.readline().startswith("ok ")
                                    try:
                                        reply = who.ctl(f"system bound {rid} {ev[2]} {ev[3]}" if ev[0] == "bound" else f"system unbound {rid}")
                                        if reply.startswith("error:"):
                                            fail("provider reply while claimed: " + reply)
                                    finally:
                                        f.write("claim release\n")
                                        f.flush()
                                        assert f.readline().strip() == "ok"
                        elif ev[0] == "broadcast" and len(ev) >= 3:
                            r = dst.ctl(f"system broadcast {ev[1]}")
                            if not r.startswith("ok"):
                                fail(f"{dst.name}'s `system broadcast`: {r}")
                    except Exception as e:
                        fail(f"routing {ev[0]} from {src.name}: {e}")

        route = threading.Thread(target=router, daemon=True)
        route.start()
        try:
            app.ctl("open apksim://crossapp")
            app.ctl("settle")
            # The provider part is below the fold on a phone: scroll to the end (the drag does not fling).
            for _ in range(2):
                app.ctl("drag 411 1500 411 300")
                app.ctl("settle")
            threading.Thread(target=lambda: app.ctl("tap-text Use its provider", 60), daemon=True).start()
            want = ("provider: type vnd.android.cursor.dir/vnd.dev.apksim.note, inserted 2, updated 1, rows "
                    "1:first note:0.5 2:edited by the test app:1.0, deleted 1, left 1")
            if app.shows(want, 60):
                ok("a content provider across apps: getType from the main thread, insert, update, query, delete")
            else:
                fail("the peer's provider did not answer: " + ", ".join(re.findall(r"provider: [^|\n\"]*", app.ctl("nodes"))))
            if app.shows("who: uid dev.apksim.composeapp, package dev.apksim.composeapp, other true"):
                ok("the provider sees the caller: Binder.getCallingUid and getCallingPackage")
            else:
                fail("the provider did not see the test app as its caller: " + ", ".join(re.findall(r"who: [^|\n\"]*", app.ctl("nodes"))))
            if app.shows("provider file: a file from the peer's provider"):
                ok("a file from another app's provider (openInputStream)")
            else:
                fail("the peer provider's file did not reach the test app")
            if app.shows("private provider: refused"):
                ok("a provider that is not exported is refused")
            else:
                fail("a provider that is not exported was not refused: " + ", ".join(re.findall(r"private provider: [^|\n\"]*", app.ctl("nodes"))))
            app.ctl("drag 411 1500 411 300")  # the lines above grew as they filled in
            app.ctl("settle")
            r = app.ctl("tap-text Ping the peer")
            if not r.startswith("tapped"):
                fail(f"tap-text Ping the peer: {r}")
            if app.shows("broadcast: pong 2 from dev.apksim.peer (sent by dev.apksim.composeapp), peer read: shared by the test app, not granted: refused", 60):
                ok("broadcasts across apps both ways, with a URI grant for a provider that is not exported")
            else:
                fail("the ping did not come back: " + ", ".join(re.findall(r"broadcast: [^|\n\"]*", app.ctl("nodes"))) + f" (routed: {routed})")
        finally:
            stop.set()
            route.join(5)

        # Last: the peer's app ends while the test app is bound to its service.
        bind()
        if not app.shows("service: connected to .PeerService"):
            raise RuntimeError("the second bind did not connect")
        peer.quit()
        if app.shows("service: disconnected, binding died") and app.shows("peer died: yes"):
            ok("the peer's app ending: onServiceDisconnected, onBindingDied and linkToDeath")
        else:
            fail("the test app was not told that the peer's app ended: " + ", ".join(
                l for l in re.findall(r"(?:service|peer died): [^|\n\"]*", app.ctl("nodes"))))

        # 7. An app started with no activity: the process alone, kept, and its service bound.
        peer = Instance(launcher, peer.apk, "peer", ("--no-activity", "--adb", "auto"))
        end = time.time() + 300
        while peer.port is None and peer.proc.poll() is None and time.time() < end:
            time.sleep(0.1)
        if peer.port is None:
            raise RuntimeError("the peer did not start with --no-activity:\n" + "\n".join(peer.log[-30:]))
        if peer.ctl("ping") != "pong" or peer.ctl("activity") != "none":
            raise RuntimeError(f"the peer started with --no-activity has an activity: {peer.ctl('activity')}")
        time.sleep(3)  # an app whose last activity finished ends after a second (Exits.LINGER_MS); this one stays
        if peer.proc.poll() is not None or peer.ctl("activity") != "none":
            raise RuntimeError("the peer started with --no-activity did not stay")
        # Commands the loop answers once the screen is quiet are answered with no screen too, and `restart` says why not.
        if peer.ctl("settle", 15) != "none" or not peer.ctl("restart").startswith("error: the app was started with no activity"):
            raise RuntimeError(f"settle and restart with no activity: {peer.ctl('settle', 15)!r}, {peer.ctl('restart')!r}")
        # Text no window will ever take is dropped at once, and the log says so without the text (issue 1178).
        peer.ctl("type secret")
        end = time.time() + 5
        while not any("no window takes keys: dropped text (6 events)" in line for line in list(peer.log)):
            if time.time() > end:
                raise RuntimeError("text typed with no activity: no line in the log:\n" + "\n".join(peer.log[-10:]))
            time.sleep(0.05)
        if any("secret" in line for line in list(peer.log)):
            raise RuntimeError("text typed with no activity is in the log")
        # Home and Back on what is the home screen already: nothing to do, and no failure.
        device = peer.device()
        for key in ("3", "HOME", "4"):
            if (said := adb_shell(device, f"input keyevent {key}")) != ("", 0):
                raise RuntimeError(f"input keyevent {key} with no activity: {said}")
        app.ctl("open apksim://crossapp")
        app.ctl("settle")
        bind()
        if app.shows("service: connected to .PeerService") and peer.ctl("activity") == "none":
            ok("an app started with no activity (--no-activity) stays, and its service is bound")
        else:
            fail("the service of the peer started with no activity did not connect")
    except Exception as e:
        fail(str(e))
    finally:
        app.quit()
        peer.quit()
    if failures:
        for i in (app, peer):
            print(f"== {i.name} log (last 25 lines)", file=sys.stderr)
            print("\n".join(i.log[-25:]), file=sys.stderr)
        return 1
    print("crossapp-check: passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
