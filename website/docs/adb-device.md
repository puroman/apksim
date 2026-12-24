---
description: "Launch an APK with --adb and it appears in adb devices: input, screencap, uiautomator dump, logcat, am, pm, dumpsys and file sync work with standard adb tools."
title: "adb device: use adb tools without an emulator"
---

# adb device

```bash
apksim --adb 5600 app.apk &
adb connect localhost:5600
adb shell input tap 733 1533
adb exec-out screencap -p > shot.png
adb exec-out uiautomator dump /dev/tty
adb logcat -s MyTag
```

The instance appears in `adb devices` as `apksim_phone`. It speaks adb's transport and sync protocols, so standard
tools work against it.

**Supported:**

- **Input and screen:** `input tap|swipe|text|keyevent`, `screencap`, `screenrecord --time-limit N FILE` (to `/sdcard`), `perfetto [-t DURATION] [-c CONFIG [--txt]] [-o FILE|-] [--samples [MS]]` (writes `.perfetto-trace` to `/data/misc/perfetto-traces/`, `/data/local/tmp/`, or stdout `-`), `atrace` (`--async_start`, `--async_stop`, `-t`, `-o`), `uiautomator dump` (the stock XML, Compose
    nodes and test tags included; behind the home or lock screen, a window that says the app is in the background).
- **App control:** `am start` (including deep links), `am broadcast` (with its result), `am force-stop` of the app (below), `am instrument` of an instrumentation that targets its own package and `am force-stop` of it, `monkey`.
- **Packages and settings:** `pm list packages|features|instrumentation`, `pm path|grant|revoke`, `pm set-app-links` and `pm get-app-links` (and `set-app-links-user-selection`, `set-app-links-allowed`, `reset-app-links`; nothing is verified against `assetlinks.json`), `pm install` and `adb install` of another build of the running app (below) or of an instrumentation-only APK (with `-g` the app's runtime permissions are granted), `wm size|density`, `settings get|put`, `cmd uimode night`, `getprop`.
- **Bluetooth:** `svc bluetooth enable|disable`, `cmd bluetooth_manager enable|disable|wait-for-state:STATE_ON`, `settings put global bluetooth_on 0|1`, `dumpsys bluetooth_manager`; the app gets `ACTION_STATE_CHANGED` as on a device.
- **`dumpsys`:** `activity activities|top` (the stack's `ActivityRecord`s and their states, `mResumedActivity`), `window windows` (`Window #N` with `mFrame`, `mCurrentFocus`), `package PKG` (version, SDK levels, permissions and whether they are granted), `alarm`, `jobscheduler` (what the app scheduled) and `notification` (`NotificationRecord`s with their titles and texts), in the layout a device prints, so scripts that grep a device's dump work here. Only what the simulator holds is in them; `dumpsys -l` lists the services.
- **Files:** `ls/cat/rm/mkdir`, `run-as`, and `adb push/pull` of the app's data folder, `/sdcard` and `/data/local/tmp`. `/sdcard` and what `settings put` sets are kept with the app's data slot across launches, as a device keeps them across app restarts. MediaStore lists a pushed image, video or sound to an app that [may read other apps' media](devices-and-launch-options.md).
- **Logs and forwarding:** `logcat` (with filters, `-v` formats such as `long`, `epoch`, `uid` and `UTC`, and binary `-B`), so Android Studio's Logcat window shows the app's log; `log -t TAG MESSAGE` to write a line; `adb forward` to a `LocalServerSocket`.
- **Anything else:** `adb shell apksim CMD` runs any [control command](automation.md).

## As an emulator: `adb emu`

```bash
apksim --adb emulator app.apk &
adb devices                     # emulator-5554   device
adb -s emulator-5554 shell getprop sys.boot_completed
adb emu status                  # the package, its top activity, the uptime
adb emu kill                    # quits the instance: [apksim] exit 0: adb emu kill
```

`adb emu` does not go through the adb device at all: adb's client sends it to an emulator's console, on port N for
the serial `emulator-N` (or for the only emulator `adb devices` lists), so it cannot reach an instance added with
`adb connect localhost:PORT`. With `--adb emulator` the instance takes the first free pair in adb's emulator range
(console on N, from 5554 to 5584; adb on N + 1), tells the adb server about itself as an emulator does, and is listed
as `emulator-N` with no `adb connect`. The console asks for the token in `~/.emulator_console_auth_token` as the
emulator's does (adb sends it), or for none when that file is missing or empty; when the file is there but cannot be
read, the console refuses every command. It answers `kill`, `ping`, `avd name`
(`apksim_phone`, or the AVD's name below), `avd path`, `avd status`, `help` and apksim's own `status`; the emulator's other console commands (`geo`, `sms`,
`power`, `network`, `sensor`...) answer `KO: unknown command`: use `adb shell apksim CMD` (location, network, sensor,
battery). The ports are on loopback only, whatever `--control-bind` says. `scripts/adb-emu-check.py` checks it.

Tools that run an on-device server, such as the Android CLI's `android layout`, `input` and `screen capture`, work too.
`scripts/adb-check.py` checks all of this.

**Installing a new build:** `adb install -r app.apk` (or `install-multiple` for splits, `pm install`, Gradle's
`installDebug`, an Expo or Android Studio run) of another build of the app the instance runs restarts it with that build, as an update on a
device does: the same launch options, the app's data and granted permissions kept, the same adb serial. `Success` means the
new build is in place and starting. If it crashes as it starts, the instance ends as after any crash: launch it again. The same build again is a no-op, except after `am force-stop`: then any install restarts the app and leaves its activity for `am start`, which is how `flutter run` starts it. As on a device, a build signed with another key and a downgrade (without `-d`) are
refused. The file you launched is not changed: apksim runs a copy of the new build for as long as the instance lives, so
launching the old file again runs the old build. `--no-relaunch-on-exit`, test runs, and `apksim serve` and `beam` sessions keep the build
they started with.

**Stopping the app:** `adb shell am force-stop PKG` ends the app's process. A new one without an activity takes its place, so
the device stays connected, and `am start` opens the app with its data and permissions, as `agent-device open --relaunch`
does. A tool's on-device server ends with the app and has to be started again. Unlike on a device, night mode, the font and
animation scale, `wm size`, Wi-Fi, mobile data, airplane mode and Bluetooth go back to the launch options, here and when a new
build is installed: set them again after it. Stopping is not possible where a new build cannot be installed either (the end of the last paragraph), or
once the APK, archive or folder of splits you launched has changed on disk: then the command says why and leaves the app open.

**Not supported:** other apps alongside the running one, `jdwp` (use `--debug`), and
interactive shell v2 or separate stderr.

## In Android Studio's Device Manager

```bash
apksim avd install app.apk        # the AVD apksim_phone; --name, --device, --config SAVED to choose
apksim avd list                   # apksim's AVDs, their apps, whether they run
apksim avd status                 # what would stop one from starting
apksim avd uninstall apksim_phone
```

`apksim avd install` adds an AVD that Android Studio's Device Manager lists beside the emulator's (refresh the list,
or restart Studio, if it does not show). Its **Start** runs apksim with that APK, as `--adb emulator` (above): the
app opens in apksim's own window, Studio sees `emulator-N` boot and marks the device running, and Logcat, Run of
that APK and the rest of the adb device work as usual. **Stop** ends the instance (through the console's `kill`, or
by ending its process). One AVD runs one app: install another, with `--name`, for another app or device.

The AVD is two entries in `~/.android/avd` (or `$ANDROID_AVD_HOME`): `NAME.ini` and the folder `NAME.avd`, whose
`user-settings.ini` tells Studio to start a small script in that folder in place of the emulator. Nothing in the
Android SDK, in Studio or in Studio's settings changes, and the other AVDs still run the emulator. `apksim avd
uninstall NAME` (or Delete in the Device Manager) removes both entries. Studio still needs the SDK's Android
Emulator package (35.6.11 or later) to start any AVD; `install` warns when it is missing or older.

What does not work, or works differently:

- **Running Devices:** the device is not shown in Studio's Running Devices window, which needs the emulator's own
  gRPC service; use apksim's own window.
- **Run with another build:** the running device takes the new build, but the next Start opens the APK the AVD was set
  up with. To change that one, run `apksim avd install --name NAME new.apk`. Debug (jdwp) and Apply Changes are not supported
  (see above; use `--debug`).
- **Wipe Data** erases the app's data at the next Start, as `apksim --fresh app.apk` does. Two AVDs of the same app
  share its data. **Cold Boot and
  snapshots** do nothing: every Start is a fresh boot of the app with its data kept.
- **The API level** is always 37, whatever Studio shows; network speed and latency settings are ignored, and so is a
  console port: the first free pair is taken.
- **Other tools** see the AVD too (`emulator -list-avds`, Flutter): the emulator itself cannot start it.
- **Edit in the Device Manager** may drop the setting that runs apksim. `apksim avd status` says so, and `apksim avd
  install` again repairs it. `install` again also takes a moved APK or launcher.

Checked with Android Studio 2026.2.2: Start and Stop clicked in its Device Manager, and Studio's own classes run
against the AVD (`scripts/avd-check.py`).

## Maestro

Use `apksim maestro` for flows that stop the app, launch it cold or clear its data. Put `adb` and the Maestro CLI
on PATH. This integration was tested on macOS and in the Linux image (arm64) with Maestro 2.2.0. It depends on that
version's Android driver. Its typing (`inputText`, `eraseText`, `pressKey`), `stopApp`, `openLink` and `clearState` were also
run with Maestro 2.13.0 on macOS; other versions have not been tried. Install grpcio in a virtual environment, then
run the flow with the APK it targets. In a container, use [an image built on
apksim's](linux-docker.md#maestro-in-docker).

```bash
python3 -m venv .venv
source .venv/bin/activate
python3 -m pip install grpcio
apksim maestro app.apk flow.yaml
```

The runner takes `maestro-client.jar` from the Maestro on PATH, else from `~/.maestro/lib`. For another installation
pass `--client PATH` before the APK. It runs `maestro test` headless on a temporary device with its own app data.
Each invocation starts clean and discards that device on exit. One invocation can take a flow directory. Use the default local adb server.
The temporary adb and driver listeners are unauthenticated on loopback. Run on a trusted host.
The runner replays Maestro's runtime permission commands after restart. Grants made only through an app
dialog do not carry over.

- `stopApp` ends the app JVM. A subsequent `launchApp` runs a new process with the same files and databases.
- `launchApp` leaves one launcher activity, whose `getIntent()` has the `arguments`, so `back` leaves the app. With
  `stopApp: false` a running app comes to the front on the screen it was on. As on a device, new arguments then reach
  it in `onNewIntent` only if the launcher activity is `singleTask` or `singleInstance` (which also closes the screens
  over it), or `singleTop` and on top. In other cases they are lost. If a link started the app, a new launcher activity
  opens over the link's.
- `openLink` after `stopApp` also starts a new process. The link's activity is the first one, `getIntent()` has the
  link, and `back` leaves the app. A link that no activity of the app takes fails the flow and leaves the app stopped.
- After `stopApp` the screen is empty, as if the launcher had no icons: `pressKey: Home`, `back` and
  `assertNotVisible` work there, and tapping the app's icon does not. The same holds once the app's last activity has
  finished, but a process that `launchApp` or `openLink` started stays until the next stop, as on a device. After a
  crash, or when the app ends its own process (`System.exit`, a restart), these steps fail until the next `launchApp` or
  `openLink`.
- `clearState` or `launchApp` with `clearState: true` also clears the package's private data and its external
  data and media folders. Shared files and device settings survive within the run.
- The runner supports one app. It starts the app once to set up the driver. A restart also starts a new copy of
  the driver, which can take several seconds. `setLocation` does not work. Run one `apksim maestro` at a time: Maestro
  uses a fixed port. If Maestro says that the device "is not connected", look for an `offline` entry in `adb devices`
  and `adb disconnect` it. Cross-app flows and parallel shards are outside this mode.

For a running instance with `--adb 5600`, use `adb connect localhost:5600` and
`maestro --device localhost:5600 test flow.yaml`. This simpler mode supports taps and visibility assertions.
It shares the app's process, so it cannot cold-start the app or clear live data. A successful `launchApp` in
that mode can leave the existing process running.
