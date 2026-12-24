#!/bin/bash
# The test app's androidTest suite in the Linux image, every way CI runs it (scripts/ci-leg.sh: the legs `app`, `suites`,
# `options` and `tools`), in lanes side by side: a test process waits more than it computes (0.8 of a core), so one after
# another they left the runner idle.
#   scripts/ci-tests.sh IMAGE PART...
# observer  a suite with bundles, movies and the recorder against one without: alone, as it compares times
# suites    the whole suite in one process, and in 3 shards with two tests that end theirs (-e crashOnPurpose), which must
#           agree; the test workers (--workers); and focused runs with an option each (Health Connect, cameras, device
#           identity, folds...)
# options   the suite with --realtime-clock, which fails on a machine with no core to spare, beside runs of one process at a
#           time (UiAutomator's engine, a test that hangs, killed, listeners, granted permissions, target 28, failure
#           bundles, the pre-warmed pool, exit-check)
# tools     the flake hunter
# From anywhere, with the `testapp` artifact's APKs in place. JUnit XML, lane logs and bundles go to tests/ in the repository.
# IMAGE may hold the test app's classes translated ahead (scripts/ci-load-image.sh); SHIPPED_IMAGE (default IMAGE) is then
# the image as released, which the whole suite in one process runs on.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
IMAGE="$1"
shift
SHIPPED_IMAGE="${SHIPPED_IMAGE:-$IMAGE}"
APKS=testapks/composeapp/app
mkdir -p tests
OUT="$PWD/tests"
. scripts/ci-lanes.sh
cp $APKS/build/outputs/apk/debug/app-debug.apk tests/app.apk
cp $APKS/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk tests/test.apk
INST="docker run --rm -v $PWD/tests:/work $IMAGE"

# --- suites

suite_whole() {
  python3 scripts/instrument.py --apksim "docker run --rm -v $PWD/tests:/work $SHIPPED_IMAGE" app.apk test.apk \
    --xml tests/junit.xml -e timezone America/New_York -- --timezone America/New_York --test-outputs /work/outputs
  # The runner's listener (RecordingListener) wrote through Test Storage after each test's teardown.
  test -s "tests/outputs/googletest/test_outputfiles/listener/dev.apksim.composeapp.RunnerListenersTest#theRunnersListenerHearsTheTest.txt"
  test -s "tests/outputs/googletest/test_outputfiles/listener-started/dev.apksim.composeapp.RunnerListenersTest#theRunnersListenerHearsTheTest.txt"
  test -s tests/outputs/googletest/test_outputfiles/storage-check/out.txt
  # Opening a missing file to read made nothing.
  test ! -e tests/outputs/googletest/test_outputfiles/never-written
}
# Split over 3 processes at once (-e numShards/shardIndex), with ProcessDeathTest's two tests that end theirs (a halt, the
# Timeout watchdog): instrument.py must report those two failed and still run every other test, in new processes.
suite_sharded() {
  local status=0
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk --xml tests/junit-sharded.xml --shards 3 \
    -e timezone America/New_York -e crashOnPurpose true -- --timezone America/New_York || status=$?
  test "$status" = 1
}
suite_run_time_code() {  # code loaded at run time is translated once: two launches
  scripts/dex-cache-check.sh tests/app.apk tests/test.apk tests/dex-cache "$SHIPPED_IMAGE"
}
suite_workers() {  # --workers: two crashes on purpose, recycling, a replay
  mkdir -p tests-workers
  cp tests/app.apk tests/test.apk tests-workers/
  python3 scripts/workers-check.py app.apk test.apk --apksim "docker run --rm -v $PWD/tests-workers:/work $IMAGE" \
    --local tests-workers
}
suite_sharded_then_code() { suite_sharded; suite_run_time_code; }
suite_workers_then_modes() { suite_workers; modes_device; }
observer() {  # alone, so that --time-factor 3 compares uncontended runs
  local p=dev.apksim.composeapp
  local classes=$p.MainActivityTest,$p.conformance.ComposeUiConformanceTest,$p.conformance.EspressoConformanceTest,$p.UiAutomatorTest,$p.DialogFocusTest,$p.PopupTouchTest,$p.CoveredWindowsTest,$p.WindowDrawTest,$p.ComposeEspressoIdleTest,$p.conformance.RotationConformanceTest,$p.StackWindowsTest,$p.conformance.Material3ConformanceTest,$p.conformance.ComposeFoundationConformanceTest,$p.FailureBundleTest,$p.FailureBundleEspressoTest,$p.FailureBundleAfterTest,$p.FailureBundleExpectedTest,$p.FailureBundleHandledTest
  python3 scripts/observer-gate.py app.apk test.apk /work/observer-gate --time-factor 3 --min-tests 60 \
    --apksim "$INST" --local tests/observer-gate \
    -- -e timezone America/New_York -e failOnPurpose true -e class "$classes" -- --timezone America/New_York
}
suites() {
  run_lanes "whole::suite_whole" "sharded-code::suite_sharded_then_code" "workers-modes::suite_workers_then_modes"
  # In shards: every test once, the same results but for the two.
  python3 - tests/junit.xml tests/junit-sharded.xml <<'EOF'
import sys, xml.etree.ElementTree as ET
def cases(f):
    return [(c.get("classname"), c.get("name"), c.find("failure") is not None) for c in ET.parse(f).iter("testcase")]
whole, sharded = cases(sys.argv[1]), cases(sys.argv[2])
crash = {"b_haltsTheProcess", "d_ignoresInterruptsPastItsTimeout"}
failed = {n for c, n, f in sharded if f and c.endswith(".ProcessDeathTest")}
assert failed == crash, f"failed: {sorted(failed)}"
rest = lambda cs: sorted(x for x in cs if x[1] not in crash)
assert len({x[:2] for x in sharded}) == len(sharded), "a test ran twice"
differ = {x[:2] for x in sharded} ^ {x[:2] for x in whole}
assert not differ, f"tests differ: {differ}"
assert rest(sharded) == rest(whole), f"results differ: {set(rest(sharded)) ^ set(rest(whole))}"
print(f"{len(sharded)} tests in 3 shards, as in one process but for those that end theirs: {sorted(crash)}")
EOF
}

# --- options

realtime_suite() {  # the clock following real time (opt-in), which RealTimeClockTest needs. Six shards mostly wait: 1.5 cores
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --shards 6 --xml tests/junit-realtime.xml -e timezone America/New_York -e realtimeClock true \
    -- --timezone America/New_York --realtime-clock
}

# ProcessDeathTest's hanging test has nothing in the process to end it: --test-timeout must kill the container (not just
# the docker client: none with this run's label may be left), report that test timed out with its stack, and run the one
# after it.
realtime_hang() {
  local status=0 label="apksim-ci-hang=$$"
  python3 scripts/instrument.py --apksim "docker run --rm --label $label -v $PWD/tests:/work $IMAGE" app.apk test.apk \
    --xml tests/junit-hang.xml -e class dev.apksim.composeapp.ProcessDeathTest -e hangOnPurpose true \
    --test-timeout 30 || status=$?
  test "$status" = 1
  test -z "$(docker ps -q --filter "label=$label")"
  python3 - tests/junit-hang.xml <<'EOF'
import sys, xml.etree.ElementTree as ET
cases = {c.get("name"): c.find("failure") for c in ET.parse(sys.argv[1]).iter("testcase")}
failed = sorted(n for n, f in cases.items() if f is not None)
assert failed == ["f_hangsWithNoTimeout"], f"failed: {failed}"
text = cases["f_hangsWithNoTimeout"].text
assert "timed out after 30 s" in text and "ProcessDeathTest.f_hangsWithNoTimeout(" in text, text
assert "g_runsAfterTheHang" in cases, f"tests: {sorted(cases)}"
print(f"{len(cases)} tests, the hang killed and reported: {failed}")
EOF
}

modes_runner() {
  # Runner listeners (-e listener)
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-listeners.xml -e class dev.apksim.composeapp.RunnerListenersTest \
    -e listener androidx.test.internal.runner.listener.SuiteAssignmentPrinter
  status=0
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-badlistener.xml -e class dev.apksim.composeapp.RunnerListenersTest \
    -e listener does.not.Exist || status=$?
  test "$status" = 1
  # What a plain run skips: runtime permissions granted at install (--grant-permissions), and leaks of the
  # app's own code counted across tests (systemLimits=strict), which must still refuse nothing the Application
  # registered.
  p=dev.apksim.composeapp
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-granted.xml --grant-permissions -e permissions grant -e limits strict \
    -e class $p.InstallPermissionsTest,$p.LeakedCallbacksTest,$p.LeakedAppCallbacksTest,$p.ApplicationCallbacksTest,$p.ApplicationCallbacksInATestTest \
    -- --jvm -Dapksim.systemLimits=strict
  # Both must have run (an assumption would skip them silently).
  python3 -c "
import xml.etree.ElementTree as ET
ran = {t.get('name') for t in ET.parse('tests/junit-granted.xml').iter('testcase')
       if t.find('skipped') is None and t.get('classname', '').rsplit('.', 1)[-1] in ('InstallPermissionsTest', 'LeakedAppCallbacksTest')}
assert {'runtimePermissionsAreWithAGrantingInstall', 't3_theThirdIsRefused'} <= ran, ran"
  # Target 28
  python3 scripts/instrument.py --apksim "docker run --rm -v $PWD/tests28:/work $IMAGE" app.apk test.apk \
    --xml tests28/junit.xml -e expectTarget 28 \
    -e class dev.apksim.composeapp.Target28Test,dev.apksim.composeapp.BleTest,dev.apksim.composeapp.BluetoothTest,dev.apksim.composeapp.InstallPermissionsTest
  python3 -c "
import xml.etree.ElementTree as ET
c = [t for t in ET.parse('tests28/junit.xml').iter('testcase') if 'Target28Test' in t.get('classname', '') and t.find('skipped') is None]
assert len(c) >= 3, c
print(len(c), 'Target28Test cases ran')"
  # Device-difference probe: a test run, and a running instance of the probe app
  cp testapks/composeapp/probe/build/outputs/apk/debug/probe-debug.apk tests/probe.apk
  python3 scripts/device-probe-check.py app.apk test.apk probe.apk --apksim "$INST"
  # Network replay
  status=0
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-network.xml -e class dev.apksim.composeapp.NetworkReplayTest -e networkReplay true \
    -e unmatchedOnPurpose true -- --network replay /work/greeting.har || status=$?
  test "$status" = 1
  python3 - tests/junit-network.xml <<'EOF'
import sys, xml.etree.ElementTree as ET
cases = {c.get("name"): c.find("failure") for c in ET.parse(sys.argv[1]).iter("testcase")}
failed = sorted(n for n, f in cases.items() if f is not None)
assert len(cases) == 7, f"tests: {sorted(cases)}"
assert failed == ["z_anUnmatchedRequestLeftUnclearedFailsItsTest"], f"failed: {failed}"
assert "POST https://api.apksim.test/v1/elsewhere" in cases[failed[0]].text, cases[failed[0]].text
print(f"{len(cases)} network replay tests, failed as meant: {failed}")
EOF
}

modes_uiautomator() {
  # --uia engine (both clocks)
  classes=dev.apksim.composeapp.UiAutomatorTest,dev.apksim.composeapp.conformance.UiAutomatorConformanceTest,dev.apksim.composeapp.UiaEngineTest
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-uia-engine.xml -e class "$classes" -e uiaEngine true -- --uia engine
  python3 scripts/ci-no-skips.py tests/junit-uia-engine.xml 23
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-uia-engine-realtime.xml -e class "$classes" -e uiaEngine true -e realtimeClock true \
    -- --uia engine --realtime-clock
  python3 scripts/ci-no-skips.py tests/junit-uia-engine-realtime.xml 23
  # --start-activities
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-start.xml -e startActivities true \
    -e class dev.apksim.composeapp.StartActivityTest,dev.apksim.composeapp.StackWindowsTest,dev.apksim.composeapp.LeftOpenActivityTest,dev.apksim.composeapp.ActivityMonitorWaitTest \
    -- --start-activities
  python3 scripts/ci-no-skips.py tests/junit-start.xml 24
  up=dev.apksim.composeapp.upgrade
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-upgrade-start.xml -e startActivities true \
    -e class "$up.LifecycleUpgradeTest#oneActivityOverAnotherInterleavesAsDocumented,$up.LifecycleUpgradeTest#aSingleTaskActivityIsReusedFromAbove,$up.AppUiAutomatorUpgradeTest#theAccountScreenCoversTheSignedInOneUntilBack" \
    -- --start-activities
  python3 scripts/ci-no-skips.py tests/junit-upgrade-start.xml 3
}

modes_device() {
  # Health Connect seeded
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-health.xml -e class dev.apksim.composeapp.HealthConnectTest -e healthSeed week -- --health week
  python3 scripts/ci-no-skips.py tests/junit-health.xml 18
  # Simulated camera
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-camera-fake.xml -e class dev.apksim.composeapp.CameraTest,dev.apksim.composeapp.CameraLeftOpenTest \
    -e camera fake -- --camera fake
  python3 scripts/ci-no-skips.py tests/junit-camera-fake.xml 16
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-camera-off.xml -e camera off \
    -e class dev.apksim.composeapp.CameraTest#theCameraFeaturesFollowTheOption,dev.apksim.composeapp.CameraTest#cameraManagerListsABackAndAFrontCameraOrNone \
    -- --camera off
  python3 scripts/ci-no-skips.py tests/junit-camera-off.xml 2
  # Inline mocks with a space in the state folder's path, as in a Mac's "Application Support" (JvmAgent's jar is there)
  mkdir -p "tests/state folder"
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-mocks-space.xml -e class dev.apksim.composeapp.MockkTest \
    -- --jvm "-Djava.io.tmpdir=/work/state folder"
  python3 scripts/ci-no-skips.py tests/junit-mocks-space.xml 10
  # Simulated microphone
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-mic.xml -e mic synthetic \
    -e class dev.apksim.composeapp.MicrophoneTest,dev.apksim.composeapp.AudioRecordProbeTest#syntheticMicrophoneEndToEndAcceptance \
    -- --mic synthetic
  python3 scripts/ci-no-skips.py tests/junit-mic.xml 10
  # Device identity & settings
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-identity.xml -e class dev.apksim.composeapp.DeviceIdentityTest,dev.apksim.composeapp.SlotStateTest \
    -e serial R5CT20ABCDE -e feature android.hardware.camera.any -e model SimPhone9 \
    -e absentFeature android.hardware.fingerprint -e bluetooth off -e settingSeed seeded \
    -e animSeed 0.5 -e fontSeed 1.3 \
    -- --serial R5CT20ABCDE --feature android.hardware.camera.any --build MODEL=SimPhone9 \
    --feature android.hardware.fingerprint=false --bluetooth off \
    --setting global:apksim_slot_seed=seeded --setting global:animator_duration_scale=0.5 \
    --setting system:font_scale=1.15 --setting system:font_scale=1.3
  python3 - tests/junit-identity.xml <<'EOF'
import sys, xml.etree.ElementTree as ET
cases = list(ET.parse(sys.argv[1]).iter("testcase"))
skipped = [c.get("name") for c in cases if c.find("skipped") is not None]
assert len(cases) == 11 and not skipped, f"tests: {[c.get('name') for c in cases]}, skipped {skipped}"
print(f"{len(cases)} device identity and setting tests")
EOF
  # Radios at launch
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-radios.xml -e radios launch \
    -e class dev.apksim.composeapp.RadiosTest#y_theLaunchOptionsSetTheRadios \
    -- --cellular on --wifi-signal level:1
  python3 scripts/ci-no-skips.py tests/junit-radios.xml 1
  # Folding devices
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-fold-open.xml -e class dev.apksim.composeapp.FoldTest -e fold open -- --device pixel-10-pro-fold
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-fold-closed.xml -e class dev.apksim.composeapp.FoldTest -e fold closed -- --device pixel-10-pro-fold --fold closed
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-fold-flip.xml -e class dev.apksim.composeapp.FoldTest -e fold open -e foldDevice galaxy-z-flip7 -- --device galaxy-z-flip7
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-fold-trifold.xml -e class dev.apksim.composeapp.FoldTest -e fold open -e foldDevice galaxy-z-trifold -- --device galaxy-z-trifold
  python3 - tests/junit-fold-open.xml tests/junit-fold-closed.xml tests/junit-fold-flip.xml tests/junit-fold-trifold.xml <<'EOF'
import sys, xml.etree.ElementTree as ET
for f, want in zip(sys.argv[1:], (2, 1, 2, 2)):
    cases = list(ET.parse(f).iter("testcase"))
    ran = [c for c in cases if c.find("skipped") is None]
    assert len(ran) == want, f"{f}: {len(ran)} tests ran, expected {want}"
print("fold tests ran open and closed")
EOF
  # A watch's square display
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-square.xml -e class dev.apksim.composeapp.DisplayDetailsTest#aSquareDisplayStartsUpright -- --device watch
  python3 scripts/ci-no-skips.py tests/junit-square.xml 1
  # Animation scale
  python3 scripts/instrument.py --apksim "$INST" app.apk test.apk \
    --xml tests/junit-animscale.xml -e class dev.apksim.composeapp.AnimScaleOptionTest -e animScale 0 -- --anim-scale 0
  python3 - tests/junit-animscale.xml <<'EOF'
import sys, xml.etree.ElementTree as ET
cases = list(ET.parse(sys.argv[1]).iter("testcase"))
bad = [c.get("name") for c in cases if c.find("skipped") is not None or c.find("failure") is not None]
assert len(cases) == 2 and not bad, f"tests: {[c.get('name') for c in cases]}, skipped or failed {bad}"
print(f"{len(cases)} animation scale tests")
EOF
}

# instrument.py's tools, in working folders of their own.

tools_pool() {
  local pool=0
  python3 scripts/pool-check.py app.apk test.apk -j 1 --apksim "docker run --rm -v $PWD/tests-pool:/work $IMAGE" \
    --local tests-pool || pool=$?  # (both run: a failing pool-check does not hide exit-check's result)
  python3 scripts/exit-check.py app.apk test.apk --apksim "docker run --rm -v $PWD/tests-pool:/work $IMAGE"
  return $pool
}
tools_flake_hunter() {
  python3 scripts/flake-hunt-check.py app.apk test.apk -n 1 --perturb suite,shuffle,isolate,realtime \
    --apksim "docker run --rm -v $PWD/tests-flake:/work $IMAGE" --local tests-flake
}
tools_bundles() {
  python3 scripts/bundle-check.py app.apk test.apk bundle-check --apksim "$INST" --local tests
}
options() {
  mkdir -p tests28
  cp $APKS/build-t28/outputs/apk/debug/app-t28-debug.apk tests28/app.apk
  cp $APKS/build-t28/outputs/apk/androidTest/debug/app-t28-debug-androidTest.apk tests28/test.apk
  cp $APKS/src/androidTest/network/greeting.har tests/greeting.har
  mkdir -p tests-pool
  cp tests/app.apk tests/test.apk tests-pool/
  # The suite on real time mostly waits, and needs a core to spare: beside it two lanes of one process at a time (pool-check
  # with -j 1, for the same reason).
  run_lanes "realtime::realtime_suite" "hang-runner::options_hang_then_runner" "uiautomator-bundles-pool::options_uiautomator_bundles_pool"
}
tools() {
  mkdir -p tests-flake
  cp tests/app.apk tests/test.apk tests-flake/
  run_lanes "flake-hunter::tools_flake_hunter"
}
options_hang_then_runner() { realtime_hang; modes_runner; }
options_uiautomator_bundles_pool() { modes_uiautomator; tools_bundles; tools_pool; }

for part in "$@"; do
  case "$part" in
    observer|suites|options|tools) "$part" ;;
    *) echo "ci-tests.sh: no part '$part' (observer, suites, options, tools)" >&2; exit 2 ;;
  esac
done
echo "test runs passed (parts: $*)"
