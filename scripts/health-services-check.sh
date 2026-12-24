#!/bin/bash
# Health Services on a watch, against the local runtime or a Linux image, no companion or plugins.
# health-services-check.sh APK OUTPUT [IMAGE]             testapks/wearapp: what the client is told, call by call
# health-services-check.sh --samples DIR OUTPUT [IMAGE]   Google's sample apps, unmodified: DIR is a checkout of
#   https://github.com/android/health-samples with each sample under health-services/ built (./gradlew assembleDebug)
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
samples=""
if [[ "$1" == --samples ]]; then samples="$2/health-services"; shift 2; else apk="$1"; shift; fi
out="$(mkdir -p "$1" && cd "$1" && pwd)"
image="${2:-}"
port="${HEALTH_PORT:-7551}"
drive() { APKSIM_DRIVE_TRIES=900 python3 "$root/scripts/drive.py" "$port" "$@"; }
fail() { echo "health-services-check: $*" >&2; exit 1; }

name="" pid=""
stop() {
  [[ -n "$name$pid" ]] || return 0
  APKSIM_DRIVE_TRIES=1 python3 "$root/scripts/drive.py" "$port" quit >/dev/null 2>&1 || true
  if [[ -n "$name" ]]; then
    docker logs "$name" >"$out/$app.log" 2>&1 || true
    docker rm -f "$name" >/dev/null || true
  else
    wait "$pid" || true
  fi
  name="" pid=""
}
trap 'if [[ -n "$pid" ]]; then kill "$pid" 2>/dev/null || true; fi; stop' EXIT

# launch NAME APK [OPTION...]: a fresh watch, once it answers.
launch() {
  app="$1"
  cp "$2" "$out/$app.apk"
  local args=(--headless --device watch --data-slots healthcheck --fresh --control "$port" "${@:3}")
  if [[ -n "$image" ]]; then
    name="apksim-health-$$"
    docker run -d --name "$name" --platform "linux/$(docker image inspect -f '{{.Architecture}}' "$image")" \
      -p "127.0.0.1:$port:$port" -v "$out:/work" "$image" "${args[@]}" --control-bind 0.0.0.0 "$app.apk" >/dev/null
  else
    "${APKSIM:-$root/apksim}" "${args[@]}" "$out/$app.apk" >"$out/$app.log" 2>&1 &
    pid=$!
  fi
  for _ in $(seq 1 480); do
    if APKSIM_DRIVE_TRIES=1 python3 "$root/scripts/drive.py" "$port" ping 2>/dev/null | grep -q pong; then return 0; fi
    sleep 0.25
  done
  fail "$app never answered on the control channel"
}
# shows TEXT...: each is on screen within ten seconds.
shows() {
  local t
  for t in "$@"; do
    drive "wait until textContains=$t present 10000" | grep -q -- '-> ok ' || { drive nodes; fail "$app does not show \"$t\""; }
    echo "$app: $t"
  done
}
# never TEXT: not on screen once the app is still.
never() {
  drive 'settle 10000 300' nodes >"$out/nodes.txt"
  if grep -Fq "$1" "$out/nodes.txt"; then fail "$app shows \"$1\""; fi
}

if [[ -n "$samples" ]]; then
  launch MeasureData "$samples/MeasureDataCompose/app/build/outputs/apk/debug/app-debug.apk" --permissions grant
  shows Start
  drive 'tap-text Start' 'sensor heart-rate 72'
  shows 72
  drive 'sensor heart-rate 131'
  shows 131
  drive 'sensor heart-rate off'
  shows --
  drive 'tap-text Stop'
  shows Start
  stop

  # A workout: warm up, start, values as they change, pause and resume on the page of buttons, end, the summary.
  launch Exercise "$samples/ExerciseSampleCompose/app/build/outputs/apk/debug/app-debug.apk" --permissions grant
  shows Preparing
  drive 'location run' 'sensor heart-rate 88' 'wait 1000' 'tap-text Start'
  shows bpm 88
  drive 'whs distance 1230' 'whs calories 180' 'sensor heart-rate 104'
  shows 104 180 1.2
  drive 'swipe 100 227 400 227' 'settle 5000 300' 'tap-text Pause' 'wait 500' whs | grep -q 'exercise paused' || fail "not paused"
  drive 'settle 5000 300' 'swipe 100 227 400 227' 'settle 5000 300' 'tap-text Resume' 'wait 500' whs | grep -q 'exercise active' \
    || fail "not resumed"
  drive 'settle 5000 300' 'swipe 100 227 400 227' 'settle 5000 300' 'tap-text End'
  shows 'Workout complete' 1.2 bpm
  stop
  # In the background: a listener service of the app is told the heart rate, and goals for the day.
  launch PassiveData "$samples/PassiveDataCompose/app/build/outputs/apk/debug/app-debug.apk" --permissions grant
  shows 'Last measurement'
  drive 'tap-text Heart rate' 'wait 1000' 'sensor heart-rate 91'
  shows 91
  drive 'sensor heart-rate 117'
  shows 117
  drive 'tap-text Heart rate' 'wait 1000' 'sensor heart-rate 64'
  never 'text="64"'
  stop

  launch PassiveGoals "$samples/PassiveGoalsCompose/app/build/outputs/apk/debug/app-debug.apk" --permissions grant
  shows 'Keep going!' 'Waiting!'
  drive 'tap-text Goals' 'wait 1000' 'sensor steps +9000' 'whs floors 2'
  never 'Great!'
  shows 'Waiting!'
  drive 'sensor steps +1000' 'whs floors 1'
  shows 'Great!'
  never 'Waiting!'
  stop
  echo "health-services-check: Google's samples passed"
  exit 0
fi

# Two tests in one process, with the androidTest APK where it was built beside the APK.
tests="$(dirname "$apk")/../androidTest/debug/wearapp-debug-androidTest.apk"
if [[ -f "$tests" ]]; then
  cp "$apk" "$out/app.apk" && cp "$tests" "$out/tests.apk"
  if [[ -n "$image" ]]; then
    docker run --rm --platform "linux/$(docker image inspect -f '{{.Architecture}}' "$image")" -v "$out:/work" "$image" \
      --device watch --timeout 180 --instrument tests.apk app.apk >"$out/tests.log" 2>&1 || true
  else
    "${APKSIM:-$root/apksim}" --device watch --timeout 180 --instrument "$out/tests.apk" "$out/app.apk" >"$out/tests.log" 2>&1 || true
  fi
  grep '^OK (' "$out/tests.log" || { tail -60 "$out/tests.log" >&2; fail "HealthServicesTest failed"; }
elif [[ -n "${CI:-}" ]]; then
  fail "no androidTest APK at $tests"
fi

# MeasureClient
launch measure "$apk" --activity .MeasureActivity
shows 'can measure HeartRate' 'vo2max HealthServicesException VO2 Max cannot be measured'
drive 'tap-text Start'
shows 'registered SecurityException Missing permissions: android.permission.health.READ_HEART_RATE'
drive 'permission grant android.permission.health.READ_HEART_RATE' 'tap-text Start'
shows 'registered yes' 'availability HeartRate ACQUIRING'
drive 'sensor heart-rate 72'
shows 'availability HeartRate AVAILABLE' 'reading 1: 72.0 ACCURACY_HIGH'
drive 'sensor heart-rate off'
shows 'availability HeartRate ACQUIRING'
drive 'sensor heart-rate 80'
shows 'reading 2: 80.0'
drive 'whs heart-rate off-body' 'sensor heart-rate 81'
shows 'availability HeartRate UNAVAILABLE_DEVICE_OFF_BODY' 'reading 2: 80.0'
drive 'whs heart-rate auto'
shows 'availability HeartRate AVAILABLE' 'reading 3: 81.0'
drive 'tap-text Stop'
shows 'registered no'
drive 'sensor heart-rate 90'
never 'reading 4'
drive 'tap-text Start'
shows 'reading 4: 90.0'
drive 'permission revoke android.permission.health.READ_HEART_RATE' 'sensor heart-rate 91'
never 'reading 5'
stop

# ExerciseClient: a walk
launch exercise "$apk" --activity .ExerciseActivity
shows 'can 9 types, goals 4'
drive 'tap-text End'
shows 'said End HealthServicesException No exercise is in progress'
drive 'tap-text Start'
shows 'said Start SecurityException Missing permissions: android.permission.health.READ_HEART_RATE'
for p in health.READ_HEART_RATE ACTIVITY_RECOGNITION ACCESS_FINE_LOCATION; do drive "permission grant android.permission.$p"; done
drive 'tap-text Prepare'
shows 'said Prepare ok' 'state PREPARING' 'heart ACQUIRING' 'gps ACQUIRING'
drive 'sensor heart-rate 90' 'location 51.5 -0.12' 'sensor steps +500'
shows 'heart AVAILABLE' 'gps ACQUIRED_UNTETHERED'
drive 'tap-text Start'
shows 'state ACTIVE' 'steps 0 of 0' 'walked 0 m, 0 kcal' 'bpm 90 to 90' 'at 51.5000 -0.1200'
drive 'sensor steps +60' 'whs distance 1200'
shows 'steps 60 of 60' 'walked 1200 m' 'reached milestone 1000.0 after 1200.0 m and 60 steps'
drive 'tap-text Lap'
shows 'lap 1: 60 steps'
drive 'sensor steps +50' 'sensor heart-rate 120' 'location 51.5005 -0.12'  # 56 m on
shows 'steps 110 of 110' 'walked 1256 m' 'bpm 90 to 120' '60 steps, Steps 100'
drive 'tap-text Goal'
shows 'said Goal ok'
drive 'whs calories 55'
shows '55 kcal' 'Steps 100, Calories 50.0'
drive 'tap-text Pause'
shows 'state USER_PAUSED'
drive 'sensor steps +9' 'location 51.6 -0.12' 'tap-text Resume'
shows 'state ACTIVE' 'steps 110 of 110' 'walked 1256 m'
drive 'whs gps no-gnss' 'location 51.6005 -0.12'
shows 'gps NO_GNSS' 'walked 1256 m'
drive 'whs gps tethered' 'location 51.601 -0.12'  # 56 m on from where it has a place again
shows 'gps ACQUIRED_TETHERED' 'walked 1311 m'
drive 'whs distance 800'  # the second kilometre, counted from the first milestone
shows 'walked 2111 m' 'Calories 50.0, milestone 1000.0 after 91'
drive 'settle 5000 300' | grep -q -- '-> settled in' || fail "an exercise in progress kept the screen from settling"
drive 'tap-text End'
shows 'state ENDED 4' 'steps 110 of 110'
drive 'sensor steps +9'
never 'steps 119'
stop

# the launch's steps, back after a reset, are not walked
launch reset "$apk" --activity .ExerciseActivity --sensor heart-rate=70 --sensor steps=500
for p in health.READ_HEART_RATE ACTIVITY_RECOGNITION ACCESS_FINE_LOCATION; do drive "permission grant android.permission.$p"; done
drive 'tap-text Start'
shows 'state ACTIVE' 'bpm 70 to 70'
drive 'sensor steps 40' 'sensor reset' 'sensor steps +7'
shows 'steps 7 of 7'
# while the device is a phone nothing counts, and as a watch again it does
drive 'device phone' 'sensor steps +9' 'device watch' 'sensor steps +1'
shows 'of 8'
stop

# PassiveMonitoringClient: a callback, and a service of the app with a goal for the day
launch passive "$apk" --activity .PassiveActivity
shows 'can 9 types, goals 4, events 1, states 3'
drive 'tap-text Listen'
shows 'callback SecurityException Missing permissions: android.permission.health.READ_HEART_RATE'
for p in health.READ_HEART_RATE ACTIVITY_RECOGNITION; do drive "permission grant android.permission.$p"; done
drive 'tap-text Unknown'
shows 'callback HealthServicesException VO2 Max is not supported on this device'
drive 'clock 2027-03-01T10:00:00Z' 'sensor heart-rate 71' 'tap-text Listen'
shows 'callback registered' 'heart 71' 'doing USER_ACTIVITY_PASSIVE'
drive 'whs asleep' 'whs fall'
shows 'doing USER_ACTIVITY_ASLEEP' 'falls 1'
drive 'whs awake'
shows 'doing USER_ACTIVITY_PASSIVE'
drive 'sensor steps +300' 'whs distance 250' 'sensor heart-rate 74'
shows 'steps +300' 'walked 250 m today' 'heart 74'
drive 'tap-text Serve'
shows 'said Serve ok' 'service 300 steps today'
drive 'sensor steps +650'
shows 'steps +650' 'service 950 steps today'
never 'goal 1'
drive 'sensor steps +50'
shows 'service 1000 steps today' 'goal 1: Daily Steps 1000'
drive 'sensor steps +500' 'tap-text Flush'
shows 'service 1500 steps today' 'said Flush ok'
never 'goal 2'
drive 'clock 2027-03-02T08:00:00Z' 'sensor steps +400' 'whs distance 10'  # the next day starts from nothing
shows 'service 400 steps today' 'walked 10 m today'
drive 'sensor steps +700'
shows 'goal 2: Daily Steps 1000'
drive 'tap-text Clear'
shows 'said Clear ok'
drive 'sensor steps +5'
shows 'steps +5' 'service 1100 steps today'
drive 'tap-text Quiet'
shows 'said Quiet ok'
drive 'sensor steps +6'
never 'steps +6'
drive 'tap-text Listen' 'tap-text Serve'
shows 'callback registered' 'service 1111 steps today'
drive 'permission revoke android.permission.ACTIVITY_RECOGNITION'
shows 'callback permission lost' 'service permission lost'
drive 'permission grant android.permission.ACTIVITY_RECOGNITION' 'sensor steps +7'
never 'steps +7'
stop
echo "health-services-check: passed"
