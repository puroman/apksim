# Many instances and test processes at once

apksim is one ordinary process per simulator, so a machine runs as many as its cores and memory allow: test suites
side by side, one suite split over several processes, or a fleet of instances driven over their control ports. This
page is how to do each, what was measured on a large app (2026-11-04), and the limits found. The app is the one in
[ci-testbed.md](ci-testbed.md): 4,134 device tests in 11 suites, Compose, R8, SQLite and WebRTC.

Setting up an app repository? The [CI quick start](ci-quickstart.md) has two GitHub Actions workflows
and a ready-to-use prompt for a coding agent.

## How

For a single suite on one runner, start with `scripts/instrument.py app.apk test.apk --workers auto --xml results.xml`.
For several suites see [Runner recipes](#runner-recipes).

**Separate suite invocations.** Start one `instrument.py` (or one container) per suite, a few at a time, the longest first:

```bash
# two suites at a time on a 4-CPU runner; each its own container of the image
docker run --rm -v "$PWD:/work" --entrypoint instrument.py ghcr.io/aglose/apksim:VERSION \
  shared-androidTest.apk shared-androidTest.apk --xml out/shared.xml & shared=$!
docker run --rm -v "$PWD:/work" --entrypoint instrument.py ghcr.io/aglose/apksim:VERSION \
  app-androidTest.apk app-androidTest.apk --shards 2 --xml out/app.xml & app=$!
# wait for each by PID: a bare `wait` returns 0 whatever the suites returned
status=0; wait $shared || status=1; wait $app || status=1; exit $status
```

**One suite over several processes.** `instrument.py --shards N` runs N processes at once, each given
AndroidJUnitRunner's `-e numShards N -e shardIndex I` (`--instrument` takes them too, as a device's runner does): a
test's shard comes from its name's hash, every test runs once, and each shard recovers from a crash as one process
does, and from a hang: `--test-timeout SEC` (default 900) kills a shard's process stuck that long on one test. Results make one JUnit XML, with each test's time. A shard's tests share its process, so a suite that passes in
one process passes sharded unless its tests depend on running after one another.

**Workers that take work from a queue.** `instrument.py --workers N` keeps N processes up too, and hands each the next
class, or slice of one, when it finishes one. The processes then end together without an earlier run's timings (and
closer still with them), so prefer it to `--shards N` on one machine (the test app's suite: 26 s against 31 s with four
processes, 23 s against 30 s with six): [workers.md](workers.md). From the second run on it has timings of its own ("Remembered times" below).

**Shards balanced by measured time.** Hash sharding gives shards equal numbers of tests, not equal times.
`--shards N --timings XML` (an earlier run's `--xml`) splits the suite longest test first, each to the shard with the
least time so far, and names each shard's tests with `-e class`; `--shard I` runs just one shard, for N CI jobs on
separate machines. See [affected-tests.md](affected-tests.md#balanced-shards), which also covers running only the
tests a change reaches (`--record-deps`, `--affected-by`).

**Let the machine decide.** `--workers auto`, `--shards auto` and `--isolate -j auto` choose the number from the machine's cores and
memory and print it ("Sized to the machine" below); with `APKSIM_JOBS=auto` in the environment, runs started side by side
share one budget of processes instead of each taking its own ("One budget for several runs").

**Prefer one process per suite to one per test.** `--isolate` (a process per test, as the Orchestrator with
`clearPackageData`) pays a JVM start, a cold JIT and an app start for every test. apksim already gives every test a
fresh Application and data folder; only statics carry over. The app's 10 end-to-end tests: 16 s isolated, 4 at a
time, against 8 s in one process on the Mac; ~560 CPU-seconds against ~30 in the Linux image. `--isolate` now boots
processes ahead of their tests (`--prewarm`, twice `-j` by default): the start-up leaves the test's path, not the
machine's CPU ([test-pool.md](test-pool.md)).

**A fleet of instances.** `scripts/fleet.py N APK -- CMD...` starts N headless instances, waits for each, sends every
one the same control commands at once (`tap`, `type`, `nodes`, ...; `until MS TEXT` waits for text on screen,
`expect TEXT` checks the last reply, `{i}` is the instance's number), and reports each instance's result and the
memory they took together. Each instance keeps its own app data. An instance answers `ping` before its first frame,
so start a script with an `until`.

**A class cache shared by suites' containers: little gain.** In the image, translated classes go to
`/opt/apksim/work/cache`, and library DEX files are often identical across an app's test APKs (57% of the bytes of
this app's 11). But a volume there shared by every suite's container made no measurable difference (2026-11): four suites at
once took 175 s with a fresh volume and 159 s with a warm one, against 154 s without. Translation is a small part of
a suite in one process (it shows only in tiny ones: the 6-test suite took 6.6 CPU-seconds cold, 4.1 warm). Many processes started
together on an empty cache are another matter: "A machine's first run" below. Containers can share one
safely (writes go through a temporary file and a rename, and each adds to what is there).

## Sized to the machine

```
$ scripts/instrument.py app.apk test.apk --workers auto
12 cores (4 of them efficiency cores), 24 GB: 11 workers
$ scripts/instrument.py app.apk test.apk --isolate --group-size 10 -j auto
12 cores (4 of them efficiency cores), 24 GB: 6 processes at a time, 12 booted ahead
$ scripts/capacity.py          # the same, without running anything
```

A number given always wins: `--shards 4` is four shards anywhere, and nothing is sized unless `auto` is said. Without `-j`,
`--isolate` runs a third of the cores at a time, 4 at most, as it always has, and a run without `--isolate`, `--shards` or
`--workers` is one process. `auto` is not the default of `-j` because it was only measured on one 12-core Mac (6 at a time
against 4, below): on 4 cores it gives 2 where the default gives 1, and in a container held to 4 of many cores 2 where the default, which
sees the host's cores, gives 4. Neither was measured, so nobody's run changes without being asked.

**What counts as the machine** (`scripts/capacity.py`): on Linux the CPU affinity, the cgroup's CPU quota (v2 `cpu.max`,
v1 `cpu.cfs_quota_us`) and memory limit (`memory.max` or `memory.high`, v1 `memory.limit_in_bytes`), the tightest from the
process's own group up to the top of what it sees, so `docker run --cpus 4` counts as 4 cores where `os.cpu_count()` says
64; on a Mac, the performance cores and half of each efficiency core. Memory is what is free when the run starts, less 1
GB (for `APKSIM_JOBS=auto`, all there is, less 1 GB). With `--apksim "docker run ..."` the tests run on the container engine's machine, on a Mac a VM with fewer cores than
the Mac, so its size counts, as `docker info` gives it (podman and nerdctl are asked the same way): "4 cores, 8 GB (the
container engine's): 2 processes at a time, 4 booted ahead". A `--cpus` or `--memory` in that command bounds one test
process, each being a container, and does not change the number; a `--cpuset-cpus` there is not read: give a number. An engine that does not
answer makes `auto` an error. A launcher that hides its
`docker run` in a script, or reaches another machine some other way, is sized as this one: give a number there too.

**What a process takes**, so how many fit:

| | cores | memory | 3 cores, 7 GB | 4 cores, 16 GB | 12-core M4 Pro, 24 GB |
|---|---|---|---|---|---|
| `--shards auto`, `--workers auto` | 1 a process, and one more | 800 MB a process, 1.2 GB each for one or two | 4 | 5 | 11 |
| `--isolate -j auto` | 1.5 a test | 500 MB a test, 300 MB a process booted ahead | 2 | 2 | 6 |
| `APKSIM_JOBS=auto` | 1 a process, and two more | 800 MB a process, 1.2 GB each for one or two | 5 | 6 | 12 |

With `-j auto` the pool ([test-pool.md](test-pool.md)) is twice `-j`, or fewer when memory holds fewer; `--prewarm N`
still sets it. `--workers auto` likewise boots ahead (for `--recycle-*` and `--isolate-classes`) as many as workers, or fewer when memory holds fewer. With `--timings XML`, `--shards auto` and `--workers auto` give a short suite fewer processes: one per 10 s of tests (of this
machine's share of them with `--workers auto --shards N --shard I`). Workers are sized as shards are because a worker is what a shard is, a
process that runs a share of the suite.

**Why one more process than cores.** A test process of this suite waits about as much as it computes, so a process per
core leaves cores idle. On GitHub's runners (972 tests, medians of 3 runs, `scripts/throughput.py`, 2026-12-20), the
first rule, 1.25 cores a process, gave one or two workers fewer than the fastest, and the runs' own `limit` lines said to
try one more than the cores:

| runner | 1.25 cores a process (the first rule) | one more than the cores | fastest | least CPU within 10% of the fastest |
|---|---|---|---|---|
| Linux x86, 4 cores, 16 GB | 35 s (3 workers) | 5 workers | 30 s (6) | 32 s (4) |
| Linux Arm, 4 cores, 16 GB | 42 s (3) | 5 | 33 s (6) | 36 s (4) |
| Mac M1 VM, 3 cores, 7 GB | 87 s (2) | 4: 63 s | 63 s (4) | 63 s (4) |

On the 4-core runners 5 workers was not run; it lies between 4 (32 and 36 s) and 6 (30 and 33 s). On the 12-core M4 Pro
the rule gives 11, where 8 and 12 shards took the same time (below): the extra processes cost CPU there but no time.
`APKSIM_JOBS=auto` gives one more again, so that several suites together fill what one leaves. The figures below are
shards', measured with the first rule.

Measured on the test app's suite (887 tests, M4 Pro, 8 + 4 cores, 24 GB, 2026-12-19; arms interleaved, but other sessions
loaded the Mac, load average 5-38, and 9 of the 13 runs of the two `auto` rows had other test runs beside them; medians and range):

| | runs | wall | CPU | cores busy | resident memory of a process, all together | failures |
|---|---|---|---|---|---|---|
| `--shards 4` | 4 | 38 s (32-55) | 60 CPU-s (44-93) | 1.5 | 0.7 GB, 2.5 GB | 0 |
| `--shards 6` | 3 | 30 s (30-39) | 51 CPU-s (48-87) | 1.7 | 0.6 GB, 3.3 GB | 0 |
| `--shards 8` (auto) | 13 | 24 s (23-38) | 60 CPU-s (53-115) | 2.4 | 0.55 GB, 4.1 GB | 0 |
| `--shards 12` | 3 | 25 s (25-36) | 76 CPU-s (75-139) | 3.0 | 0.5 GB, 5.1 GB | 0 |
| `--isolate --group-size 10 -j 4` (the default) | 5 | 46 s (45-60) | 276 CPU-s | 6.0 | 0.3 GB, 3.7 GB | 1 |
| `--isolate --group-size 10 -j 6` (auto) | 13 | 41 s (38-56) | 285 CPU-s | 7.1 | 0.3 GB, 5.5 GB | 0 |
| `--isolate --group-size 10 -j 8` | 3 | 39 s (38-40) | 290 CPU-s | 7.6 | 0.3 GB, 7.1 GB | 0 |

These runs are from before test processes stopped collecting at each recreated activity
([perf-plan.md](perf-plan.md), "Test processes, 2026-12-20"), which makes a long process larger. Since then (971 or 989 tests, the same Mac under a load of
28-125, one or two runs each, none failing; resident memory of the largest process, and the most they took together):

| | largest process | together |
|---|---|---|
| `--workers 2` | 0.95 and 1.12 GB (0.99 with the collections) | 1.9 and 2.0 GB |
| `--shards 2` | 1.01 GB | 1.9 GB |
| `--workers 3` | 0.81 GB | 2.4 GB |
| `--workers 4` | 0.78 and 0.78 GB (0.84 with the collections) | 3.1 GB |

Hence 1.2 GB each for one or two processes, a little over the largest measured (1.12 GB resident), and 800 MB from three on:
`docker run --memory 4g` holds four, `3g` one (two need 2.4 GB beside the 1 GB left to the rest). A suite that recreates
activities more than this one grows larger, and `auto` does not see that: give such a suite a number.

The failure at `-j 4` is a GLES test whose process aborted (signal 6), once in the 116 runs of the suite made for this section
and the next: not a matter of `-j`.
Past 8 shards and 6 isolated processes the wall time hardly falls.

On fewer cores than it was sized for, beside 12 spinning processes (the isolated runs then got 2.3 to 4.3 cores):

| | runs | wall | failures |
|---|---|---|---|
| `--shards 4` | 2 | 43, 78 s | 0 |
| `--shards 8` | 3 | 34 s (32-37) | 0 |
| `--isolate --group-size 10 -j 4` | 3 | 77 s (73-113) | 0 |
| `--isolate --group-size 10 -j 6` | 3 | 69 s (64-126) | 0 |

That, and two runs of `-j 6` with an empty class cache (every process translating the app at once), all passing, JUnit `Timeout`
rules included, is what `-j auto` rests on. Where the CPU is far scarcer than that, tests that count real
time do fail: at macOS's background priority (0.3 cores for three shards, 1.2 for `-j 2`), `SensorsTest`'s rate tests
did (and once a Bluetooth scan's wait), in all three runs.

Not done: `auto` does not know the app. A suite whose tests compute more than this one's is given too many processes, and
one that waits more (its shards using 0.3 cores each) too few; give such a suite a number: the run's `limit` line ("What bounded a run") says when `auto` gave too few, and what to try. An app whose process is larger than the table's is not seen either. Not measured: a real 4-CPU container, 5 workers on
4 cores, and more than 12 cores. `docker info` was checked through a stand-in, not with a daemon.

## Remembered times

Every `instrument.py` run that gets to its end leaves its tests' times in apksim's state folder, and the next `--workers` run of
the same suite plans by them when no `--timings` is given: it cuts its units by time and starts the longest first ([workers.md](workers.md)).

```
$ scripts/instrument.py app.apk test.apk --workers 4      # again
balanced by this suite's last times (--timings off: in the suite's order)
```

Times are kept from every kind of run, but only `--workers` uses them:

- **The machines of a CI matrix** (`--shards N --shard I`, with `--workers` or not) must cut the suite alike. Each would remember times of its own, and tests
  would be in two shares or in none. Give them all one `--timings` file.
- **Plain `--shards N`** (one machine) keeps its hash split, the one AndroidJUnitRunner makes on a device. Which tests share a
  process is part of a test run: statics carry over, so a test that fails only after another one fails every time with a stable
  split, and now and then with one that moves with each run's times. The split would also need a listing first. For the time
  it would save, use `--workers N`, which ends no later than balanced shards do and records what ran before each test.
- **`--isolate`** would only start its tests in another order, and that gained nothing (below). `--timings XML` still does it.

A first run says nothing and runs as ever. A later one prints the line above, and its XML has the property `apksim.run.timings`
= `remembered`. With `--workers` which tests share a process changes from run to run with or without times; the times also move the
cuts inside a class. The XML says where each test ran, and `--replay-worker` runs a failed one after the same tests again. To plan
several runs alike, give them one `--timings XML` (it is never topped up with remembered times), or `--timings off`.

**What is kept:** one JSON file a suite, `timings/TESTPACKAGE-HASH.times.json` in the state folder (`$APKSIM_HOME` if set, otherwise
`work/` in a checkout, `~/Library/Application Support/apksim` for a Mac release or `/opt/apksim/work` in the image).

- The suite is the app's and the test APK's package names, not the APKs' bytes, which every build changes. Runs of parts of it (`-e class`, `--affected-by`, a
  shard) add to the same record. It is used once it knows four fifths of the tests about to run: the others count as the median, and from few tests that
  would be a guess.
- A test's own seconds, its CPU seconds and, where it had a process to itself, that process's peak memory, apart for tests that shared a process and
  tests that ran alone, a single test rerun with `-e class C#m` too (cold code runs slower). A run takes the figure of its own kind, else the other. Only the seconds are used so far.
- A test measured again moves halfway to the new figure: a run on a busy machine does not upset the plan, and a test that did change is
  three quarters known after two runs.
- Passed and skipped tests only. One that failed ended early or waited out a timeout, so its last good time stays, and one that has
  none counts as the median. Of a retried test the last attempt counts. Interrupted runs and runs with `--coverage`, `--record-deps` or `--record` keep nothing.
  `throughput.py` disables remembered times so the warm-up and earlier runs cannot change a later run's plan.
- Tests and suites that have not run for 60 days are dropped, as is what is over 20,000 tests a suite or 100 suites. The test app's 969 tests take 84 KB.

Runs that end together each add theirs (a lock, then a new file renamed into place). Nothing here can fail a run or makes it say
a word: a damaged record counts as none and is replaced, and with a read-only state folder, or one that does not exist, nothing is kept.

**Off:** `--timings off`, or `APKSIM_TIMINGS=off` in the environment, neither uses nor keeps them. `APKSIM_TIMINGS=DIR` keeps
them in another folder. **In containers** the state folder goes with the container: mount a folder and name it (`-v times:/times -e APKSIM_TIMINGS=/times`
with the image's own `instrument.py`), or keep the folder with the CI cache. With `--apksim "docker run ..."` `instrument.py` runs outside and keeps
them there, if it can read the two APKs under the names given.

**Measured** (2026-12-20, the test app's suite, 971 tests, M4 Pro with 12 cores; arms interleaved, their order rotated; other sessions' work kept the load
average at 24 to 118, so the walls spread widely; medians, range). Each second run had the times of one earlier `--workers 4` run (`--isolate`'s of one
of its own kind):

| | Runs | Wall, without | Wall, with | CPU | First worker out of work before the last |
|---|---|---|---|---|---|
| `--workers 4` | 5 of each | 39.1 s (26.8-47.2) | 27.6 s (24.1-45.1) | 55, 53 CPU-s | 4.2 s (1.6-5.9), then 0.1 s |
| `--workers auto` (8, by the first sizing rule) | 5 of each | 23.9 s (20.9-38.3) | 14.9 s (13.6-40.2) | 66, 64 CPU-s | 8.8 s (6.2-10.0), then 0.3 s (0.1-0.4) |
| `--isolate --group-size 10 -j 4` | 3 of each | 62.5 s (52.5-102.8) | 70.3 s (51.8-70.8) | 321, 325 CPU-s | (its tail) 1.4 s, then 0.9 s |

- The last column is the steady one: it was shorter in every run with the times. What that saves of the wall depends on the rest of the machine: with
  `--workers 4` each of the five pairs was shorter, by 2.0 to 12.6 s (2.0 to 2.7 s in the first three); with 8 workers three of five, by 7.3 to 9.0 s, and two, beside the
  heaviest load, were 1.5 and 13.1 s longer.
- With 8 workers the run then ends with its longest test (a 10 s wait, a floor of ~12.5 s), so more processes would not shorten it.
- `--isolate` had 1 to 2 s at its end to save in a run of 50 and more, and did not show it: it was slower in one pair, the same in one and faster in one. `--order longest-first`
  once: 62.3 s. So `--isolate` does not use the times. A suite whose longest test is listed last would gain from `--timings XML`.

Not done: `--shards auto` and `--workers auto` still choose their number without these times, as before the suite is listed nobody knows whether they
are all of it; and a run beside other work is kept like any other.

## One budget for several runs

Suites started side by side (Gradle tasks, `&` and `wait`, a container each) each size themselves for the whole machine.
With `APKSIM_JOBS=N` in the environment of all of them, they run at most N processes at once between them:

```bash
export APKSIM_JOBS=auto                   # or a number: the processes this machine runs at once
scripts/instrument.py shared.apk shared-test.apk --xml out/shared.xml & shared=$!
scripts/instrument.py app.apk app-test.apk --workers auto --xml out/app.xml & app=$!
scripts/instrument.py e2e.apk e2e-test.apk --isolate --xml out/e2e.xml & e2e=$!
status=0; for p in $shared $app $e2e; do wait $p || status=1; done; exit $status
```

- Every process that runs tests (a shard, an isolated test or group, a listing, a rerun) waits for a slot before it starts
  and gives it back when it has ended. Waiting runs are served in the order they came and take turns: one with eight shards
  waiting does not hold back one with a single process. A test's time and `--test-timeout` start once it has its slot.
- A worker of `--workers` keeps its slot for as long as there is work for it: over all its units, and over the processes that follow one another
  (`--recycle-*`, `--isolate-classes`, a crash), each starting on the slot of the one before, which may still be ending. While an isolated test or a `--retry-isolated` rerun has a process of its own on that slot,
  the worker's shared one waits, idle, in a place among the waiting processes below, or ends when none is free. A worker that finds no slot free waits without taking a
  test (its process boots once it has a slot, even while the suite is still being listed), so the others run the suite meanwhile, and stops waiting when they have emptied the queue. So a run with workers does not take turns: what starts after it gets the slots it
  leaves, and more as its queue runs out. Where short runs should not wait for a long one, start it with fewer workers than N.
- `auto` is one process a core (the table above), or what the machine's memory holds. Memory in use does not count, so runs
  that start one after another get the same N. With a number, `-j` is N unless given; with `auto` it is what it is without
  a budget, N at most. `--shards auto`, `--workers auto` and `-j auto` are at most N.
- Waiting for a slot is neither busy nor idle time in "What bounded a run": the run says how long its slots waited, and names the
  budget as its limit when that is what held it back. A worker's wait counts once there are units to run, not while the suite is listed. The exception is the run's first slot, which it waits for before the suite can be listed at all: that wait counts
  as waiting for the budget.
- Processes booted ahead (`--prewarm`, with `--workers` too) boot only on slots nobody waits for, always leaving one free. Booted, they use no core
  and hold no slot, but a place among at most twice N waiting processes over all runs (fewer when memory holds fewer). So N
  bounds the processes at work; with those waiting there can be up to three times N in memory. When tests
  fill the budget nothing is booted ahead: the boot then happens on the test's slot, as with `--prewarm off`.
- Give every run the same number: each compares the slots in use with its own N, so a run with a smaller one that is first
  in line holds up all others until that few are in use. `auto` is the same for runs that see the same machine; for
  containers with different limits, or runs inside and outside containers, give a number.
- The slots are locked files in the `jobs` folder of apksim's state folder (`work/` in a checkout; for a release `~/Library/Application
  Support/apksim`, on Linux `~/.local/state/apksim`; or `$APKSIM_HOME`);
  `APKSIM_JOBS_DIR` names another, for two installs of apksim or for containers: `-v jobs:/jobs -e APKSIM_JOBS_DIR=/jobs -e
  APKSIM_JOBS=4`. The kernel frees a lock when its process ends, so a run that is killed, or a container that is removed,
  leaves nothing to clean up. A run that is suspended (Ctrl-Z, a paused container) while it waits is passed by the others
  after 5 s; slots it holds stay held. (It looks for 0.1 ms every 50 ms or more; stopped just then, about 1 time in 500, it
  blocks the others until it goes on or is killed.) The folder must be on one kernel's file system: containers of one Docker VM share it, a
  container and the Mac outside do not.
- `scripts/capacity.py` with the same variables set prints how many slots are held and how many runs wait.

Measured: three runs of the test app's suite at once, each `--shards 8` or `--isolate --group-size 10 -j 6`, wall time until the last
one ended (same Mac and day as above; 1 to 6 rounds an arm, medians, range):

| | no budget (24 shards; 18 tests and 36 booted ahead) | `APKSIM_JOBS=8` | `APKSIM_JOBS=10` (auto) | `APKSIM_JOBS=14` |
|---|---|---|---|---|
| shards, wall | 35 s (31-41) | 46 s (44-49) | 38, 40 s | 28 s (one round) |
| shards, CPU | 220 CPU-s (206-241) | 179 CPU-s (165-192) | 179, 191 CPU-s | 187 CPU-s |
| isolated, wall | 92, 136, 137 s | 121 s (one round) | 101, 203 s | |
| isolated, CPU | 833-836 CPU-s | 714 CPU-s | 745, 793 CPU-s | |
| failures | 1 in 27 runs | 0 in 15 | 0 in 12 | 0 in 3 |

So the budget saves CPU (5-25%), and runs fewer JVMs at once (their memory was not measured). The one failure is a test that counts real time, with no budget and three isolated
runs at once: what a budget is there to prevent, but one failure does not show that it does. And it does not make *this* app's shards faster: they use 0.3
cores each, and a budget of processes holds back work that cores were free for. For suites like it give a number above the cores
(14 here). The isolated walls are too noisy to compare: another session loaded the Mac during the slowest (load average
158). Three runs at once on fewer cores were not measured.

Workers on a budget were checked, not timed: three runs of the test app at once (`--workers auto`, the same with `--recycle-tests
100`, and `--isolate`) with `APKSIM_JOBS=auto` on the same Mac, every test passing, 5 and 6 of their 8 workers getting a slot.

Runs that share a budget do not know each other's tests: a long suite started last still ends last, so start the longest
first, or give them to one run ("Several suites in one run" below), which does. Not done: counting cores rather than processes (`capacity.Gate` takes fractions and memory for it).

## Several suites in one run

An app with several test APKs (modules, a shared library's, end-to-end ones) can name them in one file and run them as
one: one budget of processes, the longest suite first, one summary, one exit status and one merged XML.

```
# suites.txt: a suite a line, as instrument.py's arguments; `NAME:` first names it (else the test APK's file name)
app: app.apk app-test.apk --workers auto
data: data.apk data-test.apk -e notAnnotation androidx.test.filters.LargeTest
e2e: app.apk e2e-test.apk --isolate \
     --test-timeout 120             # a line that ends in \ goes on in the next
```

```
$ scripts/instrument.py --suites suites.txt --xml out/all.xml --bundles out/bundles
3 suites, at most 12 processes at once (12 cores (4 of them efficiency cores), 24 GB): e2e (94 s of tests), app (21 s of tests), data (no times yet)
[app]  ...                          # each line of output after its suite's name
ok     app   157 tests in 12.7 s: 152 passed, 5 skipped
FAILED e2e   12 tests in 30.2 s: 1 failed, 11 passed
             com.example.CheckoutTest#paysWithACard
...
to run the failed suites again: add --only e2e
```

- Each suite is an `instrument.py` of its own, started by this one: its mode (`--workers`, `--shards`, `--isolate`),
  retries, timeouts and report are what they would be alone. Options beside `--suites` are given to every suite (the
  line's own win; of a mode, the line's or else the command line's, `--workers auto` if neither names one); options
  after `--` go to apksim for all of them. `--changed`/`--diff` reach only the suites with `--affected-by`.
- The whole file is read and checked before anything starts: every problem in it is reported at once, as `FILE:LINE:`,
  and nothing runs (exit 2). The same name twice, two suites writing one `--xml`, `--bundles` or `--record-dir`
  (`{suite}` in a path stands for the suite's name), an unknown option after `--` (when the run uses this apksim,
  not `--apksim`), an APK that is not there.
- One budget: at most `-j N` processes at once over all suites (`-j auto` by default, what `APKSIM_JOBS=auto` would
  give), or the shared `APKSIM_JOBS` folder when that is set, so other runs on the machine count too. `auto` inside a
  suite is sized once for all of them, as the others hold part of the memory a suite starting later would count.
- The longest first, by remembered times ("Remembered times") or `--timings`; a suite with no times yet counts as the
  longest. Each starts once the one before has its first slot or stands in line for one.
  A partial history can affect this order, but only explicit `--timings` can reduce the process count.
  Use each suite’s own XML for that option. The merged file includes other suites and the estimate
  only understands class and package filters. Omit the outer `-j` when setting `APKSIM_JOBS`.
- `--xml FILE` merges the suites' XML into one `<testsuites>` with a `<testsuite>` a suite named after it; each suite's
  own goes into a folder beside it (`out/all/app.xml`), not where a CI's `out/*.xml` would count its tests twice. A
  suite that ends with no XML is one failed entry, so it cannot go unnoticed. With `--bundles DIR` each suite's
  bundles go into `DIR/NAME`, and `DIR/index.html` lists the suites, failed ones first.
  For an extensionless `--xml report`, individual files go in `report.suites/`. A rerun with `--only`
  replaces the merged report with just those suites. Use a new filename to keep both runs.
- One "what bounded this run" for all the suites' processes. Exit status 1 if any suite failed, and the line to run
  only those again (`--only NAME...`). Ctrl-C or a SIGTERM is passed on to every suite, which end their processes
  (containers too), within 90 s.
- Not for `--replay-worker` (one test again: give it to `instrument.py` by itself).

Measured (2026-12-20, M4 Pro, 12 cores, load average 6-16): the test app's suite as two suites, its conformance package
(157 tests) and the rest (847), each `--workers auto`, three rounds interleaved:

| | wall | failures |
|---|---|---|
| two `instrument.py` side by side, no budget | 13.2, 12.9, 15.0 s | 0 |
| `--suites` | 12.0, 12.0, 12.1 s | 0 |

Here the gain is the shared budget's: side by side, each run sized itself for the whole machine (11 workers each); in one
run the two shared 12 processes. With suites of very different lengths the order matters more; that was not measured.
`scripts/suites-check.py` (CI's tests leg, beside `instrument-check.py`) checks the file, the summary, the merged XML,
`--only` and the usage errors against the stand-in apksim.

## Measured

Each row is the whole set of 4,134 tests, wall time and CPU-seconds of all processes, every test passing. "At once" is
how many suites run at the same time, longest first; the journeys suite (76 whole-app tests, the longest) is split
into shards; the end-to-end suite runs in one process except in the first row, which is the app's CI schedule today.

**Mac (M4 Pro, 12 cores):**

| Schedule | Wall | CPU |
|---|---|---|
| one suite at a time, end-to-end isolated (4 at a time) | 167 s | 333 CPU-s |
| one suite at a time | 152 s | 215 CPU-s |
| 2 at once | 77 s | 211 CPU-s |
| 4 at once, journeys in 2 shards | 59 s | 255 CPU-s |
| 4 at once, journeys in 2 shards, C1 JIT (now the default) | 58-61 s | 151-154 CPU-s |
| 6 at once, 3 shards | 65 s | 295 CPU-s |
| 8 at once, 4 shards | 66 s | 310 CPU-s |

**Linux image, 4 CPUs (Colima on the same Mac, x86 under Rosetta), runs interleaved:** C1 is the JIT test runs now
use; C2 the JVM's default, which they used before.

| Schedule | C1 (now) | C2 (before) |
|---|---|---|
| one suite at a time, end-to-end isolated (the app's CI today) | | 670 s, 1,318 CPU-s |
| 2 at once | 191 s, 381 CPU-s | 228 s, 628 CPU-s |
| 2 at once, journeys in 2 shards | 175 s, 422 CPU-s | |
| **3 at once, journeys in 2 shards** | **133-137 s, 431-440 CPU-s** (3 runs) | 312 s, 1,158 CPU-s |
| 3 at once, journeys in 3 shards | 142 s, 486 CPU-s | |
| 4 at once, journeys in 2 shards | 154-175 s, 452-525 CPU-s | 225-457 s, 789-1,617 CPU-s |

So on 4 CPUs: three suites at once, the longest split in two, five times faster than one after another with a third
of the CPU. The VM shares the Mac's cores and Apple's virtualization reports no steal time, so a busy host slows a run
without showing it: one run of the best schedule took 261 s. Compare runs made back to back, as these were.

**In the app's own CI (GitHub's ubuntu-24.04, 4 vCPU, native x86; 2026-11-05):** the same schedule (three suites at
once, the journeys in 2 shards, the end-to-end tests in one process) on the released 0.8.0 image:

| The device-test step | Wall |
|---|---|
| 0.5.0, one suite at a time, end-to-end isolated: 10 recent green runs | median 310 s (265-349 s) |
| 0.8.0, three at once | **140 s**, all 4,144 tests passing, none flaky |

Each suite takes longer side by side (the journeys 95 → 115 s, the shared module 58 → 89 s), the end-to-end tests less
(82 → 29 s, one process instead of ten), and the whole set 2.2 times less. The runner came out close to the Mac's VM
(147 s there with the same image and script). The job's Gradle build of the test APKs (4-11 minutes) is now most of it.

**Instances at once (`fleet.py`, the test app, Mac):** each instance started cold, waited for its UI, tapped the
FAB three times and checked the count, opened Trips and checked a trip, then ran the Shader tab for 2 s.

| Instances | All passed | Total time | Memory together |
|---|---|---|---|
| 4 | yes | 8 s | 1.4 GB |
| 8 | yes | 13 s | 2.6 GB |
| 16 | yes | 25 s | 4.3 GB |
| 24 | yes | 38 s (ready in 21-24 s) | 6.3 GB |
| 32 | yes | 62 s (ready in 26-36 s) | 7.0 GB |

Throughput levels off between 16 and 24 instances on 12 cores (about 38 scripts a minute); 32 still all pass, each
more slowly. Memory is not the limit: ~220-340 MB resident each.

## Runner recipes

[Copy the example workflow](examples/parallel-tests.yml) into the app repository and adapt the Gradle tasks
and APK paths. It builds once on x86 Linux and sends the APKs to the runner you select. Choose a release
whose `instrument.py --help` lists `--suites`. Older releases need the separate commands under “How”.

The example runs an app and a library that instruments itself. Both entries draw from the same process
budget, even when the two suites have very different lengths. Run from the folder containing the APKs.

```bash
cat > suites.txt <<'EOF'
app: app.apk test.apk --workers auto
data: data.apk data.apk --workers auto
EOF
```

- **GitHub-hosted Apple Silicon Mac** (`macos-15`). Supply a release number such as `X.Y.Z` without
  the leading `v`. The workflow uses that tag's installer and the installed copy of the test runner.
  It saves only the small timing records. For frequent isolated tests, add the startup cache step
  [below](#on-ci). Short runs with a few workers rarely repay training.
- **Self-hosted Apple Silicon Mac** (`apksim-mac`). Use a dedicated runner for trusted builds. Install the
  same release once with `install.sh` as the runner user, with the default prefix and Python 3 available.
  Its state folder persists between jobs. When several jobs share the Mac, set `APKSIM_JOBS=auto` for all
  of them in the same account and leave out the outer `-j`. Run either Mac job locally with
  `python3 "$HOME/.local/share/apksim/$APKSIM_VERSION/scripts/instrument.py" --suites suites.txt --xml results/all.xml --bundles results/bundles`.
- **Linux** (`ubuntu-24.04` or `ubuntu-24.04-arm`). The image already has the trained startup cache.
  Use one container per job so every process sees the same translated classes. Keep timings on the host.

```bash
docker run --rm --init -v "$PWD:/work" -e APKSIM_TIMINGS=/work/timings \
  --entrypoint instrument.py "ghcr.io/aglose/apksim:$APKSIM_VERSION" \
  --suites suites.txt --xml results/all.xml --bundles results/bundles
```

Upload the results directory even on failure. Point the JUnit reader at `results/all.xml` alone to avoid
counting individual reports twice. Keep bundle access restricted to people who may see the app's test data.
The hosted jobs restore timings for the same runner and release, then save a new key on success.

## Measuring a machine

`scripts/throughput.py APP.apk TEST.apk` (in the Mac release or a checkout) runs a suite over a grid of `instrument.py` configurations, the arms
interleaved over `--rounds`, and prints for each how many tests a minute it gives, what a test costs in CPU-seconds,
how many of the usable cores were busy, the peak memory, and which tests ended differently:

```bash
scripts/throughput.py app.apk app-androidTest.apk --json out.json               # one process, shards, groups, --isolate
scripts/throughput.py app.apk app-androidTest.apk --arms 'one workers-4 workers-auto shards-4 groups-6' \
  --arm 'timed-8=--shards 8 --timings last.xml' -- -e package com.example.checkout -- --device tablet
# in the Linux image: one container, so the test processes are its own and share the class cache
docker run --rm --init -v "$PWD:/work" --entrypoint throughput.py \
  ghcr.io/aglose/apksim:VERSION app.apk app-androidTest.apk --arms 'one workers-4 workers-auto'
```

`workers-N` is `--workers N`, `shards-N` is `--shards N`, `groups-N` is `--isolate -j N --group-size 10 --retry-isolated 1`, `isolate-N` is `--isolate
-j N`; use `-auto` to measure the automatic choice, or omit the suffix to try several sizes. Cores are the CPU affinity's and the container's quota, not
the host's. `others` is the CPU the rest of the machine used meanwhile: compare runs where it is small
(`--max-others CORES` leaves the rest out). `retried` is the tests that failed beside others and then passed or failed
alone (`--retry-isolated`, in the `groups` arms): they are named under the table, because a pass on the second attempt is
no `failed`, and the second run is in the arm's time and CPU.

Put the reference schedule first. To qualify for a speed recommendation every measured run must complete,
exit successfully without failures or retries, run the full count and match the first schedule's test names
and outcomes (including duplicates and skips, in any order). If that schedule itself varies, there is no
recommendation. Older JSON without the outcome digest still gives a table. Use `--logs DIR` to compare the
XML with your existing CI job. The benchmark reports test failures but only a missing or empty test result
makes a measured run fail the command. Keep `instrument.py` as the test gate.

Confirm the chosen schedule with the same APKs and normal timing history. Save the reference XML, start
with an empty timings directory and repeat with the times saved by the first worker run.

```bash
scripts/throughput.py --compare-xml reference.xml fresh.xml repeat1.xml repeat2.xml repeat3.xml
```

Use single-suite or merged `instrument.py` reports with the same suite names. The command fails on an empty,
incomplete, failed or retried run and names missing or extra outcomes, including changes in skip status.

`--wrap CMD` runs each under a lock or `nice`. `--help` has the
rest, and what each column is made of. `.github/workflows/throughput.yml` (by hand) measures the test app's suite on
GitHub's `macos-15`, `ubuntu-24.04` and `ubuntu-24.04-arm` runners. Its default includes workers. The local
script keeps the original default grid, so request `workers` or `workers-auto` there.

**GitHub runners** (972 tests, three interleaved runs per configuration, 2026-12-20). The times are
medians for the test phase. Each machine used its native architecture.

| Runner | One process | Four workers | Six workers | Fastest tests/min | CPU-s at fastest |
|---|---:|---:|---:|---:|---:|
| Linux x86_64, 4 cores | 91 s | 32 s | 30 s | 1,936 | 88 |
| Linux arm64, 4 cores | 110 s | 36 s | 33 s | 1,780 | 99 |
| Mac M1, 3 cores | 173 s | 63 s | 64 s | 927 | 81 |

Four workers used the least CPU within 10% of the fastest time on each runner. No test failed.
Skip counts varied by configuration, so compare the test names in the report as well as times.
The original benchmark used custom worker arms and an earlier sizing rule. See [Sized to the machine](#sized-to-the-machine)
for how those measurements changed `auto`.

**The test app's suite, this Mac** (M4 Pro, 8 performance and 4 efficiency cores, 24 GB; 2026-12-19, main at 84189314,
887 tests; medians of 3 runs, 5 for `shards-8` and 6 for `shards-12`; our own runs one at a time, but other sessions used 1 to 9
cores throughout, with a load average of 6 to 42, so wall times are upper bounds):

| | wall (range) | tests/min | CPU-s | CPU-s a test | cores busy of 12 | peak memory, private | processes |
|---|---|---|---|---|---|---|---|
| one process | 84 s (84-126) | 631 | 32 | 0.036 | 0.4 | 1.0 GB | 1 |
| `--shards 2` | 51 s (51-52) | 1,042 | 34 | 0.039 | 0.7 | 1.2 GB | 2 |
| `--shards 3` | 41 s (41-44) | 1,302 | 41 | 0.046 | 1.0 | 1.7 GB | 3 |
| `--shards 4` | 33 s (32-36) | 1,622 | 47 | 0.053 | 1.5 | 2.0 GB | 4 |
| `--shards 6` | 31 s (30-35) | 1,735 | 55 | 0.062 | 1.8 | 2.4 GB | 6 |
| `--shards 8` | 24 s (23-32) | 2,242 | 63 | 0.071 | 2.6 | 2.9 GB | 8 |
| `--shards 10` | 23 s (23-24) | 2,274 | 72 | 0.081 | 3.0 | 3.2 GB | 10 |
| `--shards 12` | 27 s (25-31) | 1,999 | 81 | 0.091 | 2.9 | 3.7 GB | 12 |
| `--shards 4 --timings` | 25 s (25-25) | 2,109 | 42 | 0.048 | 1.7 | 1.7 GB | 4 |
| `--shards 8 --timings` | 16 s (16-18) | 3,401 | 57 | 0.064 | 3.7 | 3.0 GB | 8 |
| **`--shards 12 --timings`** | **14 s (13-15)** | **3,905** | 73 | 0.082 | 5.3 | 3.4 GB | 12 |
| groups of 10, `-j 2` | 89 s (80-93) | 601 | 279 | 0.314 | 3.2 | 1.2 GB | 6 |
| groups of 10, `-j 4` | 51 s (47-60) | 1,051 | 286 | 0.322 | 5.6 | 2.2 GB | 12 |
| groups of 10, `-j 6` | 39 s (38-43) | 1,365 | 286 | 0.323 | 7.3 | 2.9 GB | 18 |
| groups of 10, `-j 8` | 42 s (38-44) | 1,278 | 292 | 0.330 | 7.0 | 3.7 GB | 24 |

(`--timings` from an earlier one-process run. "Private" leaves out the pages the processes share; resident sizes added
up, which count those once a process, are 1.1-5.0 GB for shards and 1.7-6.6 GB for groups. `processes` counts the pool.)

- **Hash shards stop paying at 8 to 10 processes, and not for want of CPU**: never more than 3 of the 12 cores were busy. The
  slowest shard decides: at 12 shards it took 27 s where the median one took 11 s, and the shards' processes ran for 45% of
  the time they could have (83% at 2, 58% at 8). Which one is slowest is the luck of the hash: it holds the suite's longest
  test (WorkManager's 10 s of real back-off) and others besides, and 6 shards were hardly better than 4.
- **Balancing by measured time is worth more than more processes**: `--timings` took about a quarter off at 4 shards,
  25-34% at 8 and half at 12 (those two compared back to back), at about the same CPU. 4 balanced shards matched 8 unbalanced ones at two thirds of the CPU. At 12 the run is within 4 s of
  the longest test, which no schedule can beat.
- **A process costs about 4 CPU-seconds**, its start-up and its own cold code: CPU a test climbs from the first shard on, in
  step with their number (32 + 4 for each further one), with no cliff up to 12. So more shards buy wall time with
  CPU, until the longest test is the floor.
- **Groups cost about nine times the CPU of one process**, the same at `-j 2` as at `-j 8`, with 12 processes at
  `-j 4`, 18 at `-j 6` and 24 at `-j 8`. Past today's default, `-j 4`, two more took a quarter off. `-j 8` was no faster than
  `-j 6` beside the 2 to 4 cores of other work, which with the groups' own 7 nearly filled the Mac: 3 runs each, and
  beside equal load `-j 8` against `-j 6` was 38 s against 39 (2 cores) and 44 against 43 (4 cores). Where they stop on a quiet Mac is not measured. Groups
  depend on the load more than shards do: beside 6 cores of other work one run each took 65 s at `-j 4` and 53 s at `-j 6`.
- **No test failed in any of the 50 runs**, and none of the groups' needed `--retry-isolated`'s second attempt. Shards skip 5 to 9 tests more than one process (101), groups 1 more: 9 tests
  of the pattern "a later test finds what an earlier one left" (`LeakedCallbacksTest`, `LeftOpenActivityTest`,
  `LeftUndestroyedActivityTest`, `SensorsTest#kept2...`, five of `AppCallbacksConformanceTest`), which skip when the earlier
  test ran in another process or after them.

This suite waits more than it computes (one process keeps 0.4 of a core busy), which is why its shards can pass the
number of performance cores; the large app above, at 1-1.5 cores a process, fills a 4-CPU machine with three.

## What bounded a run

Every `instrument.py` run ends (on stderr) with what kept it from being shorter:

```
what bounded this run:
  slots   4 (--shards) on 12 cores: 89 slot-seconds busy, 35 idle
  CPU     41 CPU-s in 4 processes, 0.05 a test; 1.3 cores busy (11%), 2.7 with the machine's other work
  memory  769 MB resident in the largest process (977 MB footprint), at most 2.9 GB together of 24 GB
  time    0.7 s before the first test, 15.9 s at the end without work for every slot
  floor   no shorter than 12 s: p.WorkManagerConformanceTest#aRetryRunsAgainAfterItsBackoff took 10.3 s
  limit   waiting for the longest shard: for the last 15.9 s some had already finished; --timings with this run's --xml evens them out
```

| Line | What it counts |
|---|---|
| slots | `-j`, `--workers`, or the shards running here, or one process, on the cores this process may use (the CPU affinity and a container's CPU quota count). A slot is busy from a process getting its test to its exit (with `--reap-early`, to its result), the listing and a fill of the APKs' caches included; a worker's process has its slot from its first unit to its exit, or until the next process takes over, an isolated test's for that test included |
| CPU | user + system seconds of every process the run started, each counted once: retries, the listing, the caches' fill, processes started after a crash, and pooled ones that got no test. "With the machine's other work" is the whole machine's, from its own counters |
| memory | the largest process's peak resident size (on a Mac its peak footprint too, which still counts the pages the system compressed), and the sum of the peaks of the processes alive at one time. That sum is an upper bound: the peaks need not coincide, and file pages the processes share count in each |
| time | from the start to the first test (listing, a first run's fill, and boot), and the tail: from the last moment every slot was busy to the end |
| floor | the listing and the fill, if there were any, and the longest test with its process's start-up and exit: no number of slots makes the run shorter than that |
| limit | one line, printed only when the figures are clear (below) |

With `APKSIM_JOBS` the slots line also says how long slots that had work waited for the budget ("62 waiting for APKSIM_JOBS=10"):
time that is neither busy nor idle, no part of the floor, and no tail.

The limit is the first of these that holds. A run under 10 s or with fewer than five tests names none, and neither does one
in between (say 8 of 12 cores busy).

- **memory** (`memory`): run fewer at once (`--prewarm` holds processes too). Named in two cases: the kernel ended a process
  in the container whose memory limit this run has; or the run's processes together may have held at least half the
  machine's memory, and meanwhile the kernel ended some process for want of it, the machine swapped (over 1 GB, at 20
  MB/s or more) or, on Linux, its tasks waited for memory a tenth of the time.
- **CPU-bound** (`cpu`): at least 85% of the cores were busy while every slot had work, most of them with this run. More
  slots only slow each test down. Fewer, longer processes cost less CPU a test (shards, larger groups; with `--workers`
  less recycling and isolating, if there was any).
- **waiting for the longest test** (`longest-test`): the floor is at least 80% of the wall time.
- **CPU-bound by other work** (`other-load`): the cores were busy, and not with this run.
- **waiting for `APKSIM_JOBS`** (`budget`): slots that had work went without a process for at least a tenth of the run, because the
  budget had none to give. If cores were free meanwhile it says so: a larger number would use them. (This one and the next two
  are weighed against each other: the one that cost the most is named.)
- **waiting for the longest shard, or the last processes** (`longest-shard`, `tail`): evenly filled slots would have ended at
  least a tenth of the run sooner. `--timings` with an earlier run's `--xml` evens out shards. Workers even themselves
  out, so a `--workers` run is told of `--timings` (which starts the longest classes first), or that its next run will do that by itself ("Remembered times"), only when it had none, no process
  started in the tail (a retry, or the rest of a unit whose process died) and the longest test leaves something to gain.
- **too few slots** (`slots`): the slots were full while at least a quarter of the cores were free. It says which `-j` or
  `--shards` or `--workers` to try: one step, at most double, and no more than the memory bound allows (for `-j` and
  `--workers`, only when there were at least twice as many groups or units to hand out), with the `APKSIM_JOBS` that needs, and
  when `auto` gave the present number it says that too. Look at the failures of the
  next run too: more at once makes a test's own timeout more likely to pass.

The JUnit XML's `<testsuite>` has the same as `<properties>`: `apksim.run.cores`, `.slots`, `.processes`, `.wall_seconds`,
`.slot_seconds_busy`, `.slot_seconds_idle`, (with `APKSIM_JOBS`) `.slot_seconds_waiting` and `.jobs`, `.cpu_seconds`, `.cpu_seconds_per_test`, `.cores_busy`,
`.machine_cores_busy`, `.peak_rss_mb`, `.peak_footprint_mb` (Mac), `.together_mb_max`, `.memory_mb`,
`.first_test_seconds`, `.tail_seconds`, `.floor_seconds`, `.longest_test`, `.longest_test_seconds`, and, when a limit was
named, `.limit` (the word in brackets above) and `.limit_text`. Of `--isolate`'s tests each also has its process's
`apksim.peak_rss_mb` (below); of `--workers`' tests those that had a process to themselves ([workers.md](workers.md)).

It only observes: the processes' own figures come from the `wait4` that reaps them, the machine's from counters the
kernel keeps anyway, read when a process ends; nothing is started and nothing polls. With a `docker`, `podman` or
`nerdctl` command as `--apksim` (`docker run ...`, `docker exec ...`) the CPU and memory lines and properties are left
out (they would be the client's); the slots, times and floor stay. A wrapper script around docker cannot be told from
apksim itself: its figures are the client's, so ignore them. Running `instrument.py` inside the image has them all.

Measured 2026-12-19 on the test app's suite (887 tests, M4 Pro, 12 cores, 24 GB, beside other work on the Mac,
mostly 1 to 4 cores of it), following the last line from run to run (medians):

| Run | Wall | CPU | Its limit |
|---|---|---|---|
| `--shards 4` (5 runs) | 30.9 s (30.7-31.8) | 41 CPU-s | the longest shard: `--timings` |
| `--shards 4 --timings` (3) | 23.5 s (23.2-23.7) | 41 CPU-s | too few slots: `--shards 8` |
| `--shards 8 --timings` (3) | 13.8 s (13.6-14.1) | 54 CPU-s | the longest test (a floor of 12 s) |
| `--shards 8` (3) | 23.2 s (22.9-25.3) | 55 CPU-s | the longest shard |
| `--isolate -j 4 --group-size 10 --retry-isolated 1` (3) | 48.0 s (45.5-48.0) | 280 CPU-s | none named: ~9.5 of 12 cores busy |
| the same, `-j 6` (2) | 38.6 and 39.5 s | 285 CPU-s | CPU-bound |
| the same, `-j 8` (1) | 41.2 s | 295 CPU-s | CPU-bound |

The limits are the present rules' on the figures of those runs: three of the rules were changed after some of them (more slots are
not credited with the tail, half the busy cores make a run CPU-bound itself, the longest test counts from 80%).
The CPU-seconds added up to 99.5-99.8% of what `time` gave for the whole command in every one of these runs; the rest is
`instrument.py`'s own. (The machine's other work moves wall times: one `--shards 4` run beside 9 cores of it took 49 s and
93 CPU-s, and named that as its limit.)

Not covered: the memory bound is not a sample, so it cannot say what was really held at once; a Mac's efficiency cores
count as cores; a container whose host is overcommitted sees only its own quota; and under a cgroup v1 CPU quota how busy
the cores were is not known, so neither the cores nor too few slots are ever named. The Linux readings have been checked
against made-up files only, not in a real container.

## Groups: between a process per test and a process per shard

`--isolate` gives every test a JVM that has never run the app's code; a shard's process is warm but shares everything.
`instrument.py --isolate --group-size N` is in between: a process runs up to N tests of one class, in the suite's
order, then exits; `-j` processes at a time, taken from the pool (`--prewarm`) as before.
Between two tests of a process apksim finishes and destroys the activities a test left open (a scenario it did not
close, an activity the app started) and removes their windows, as AndroidJUnitRunner does on a device, so the next
test does not find a leftover window holding the focus.

- `--group-seconds T` (with `--timings XML`): a group also ends before its tests' measured times pass T s (a test with
  no time counts as the median), so one long group does not keep a machine waiting.
- `--shards N --shard I` cut the groups first and give whole groups to machines, longest first by the groups'
  measured time (by count without `--timings`), so a class's group stays on one machine. Before, the tests were
  split over machines first and groups cut from each share, which left most groups with one test (issue 358).
  `--order` orders the groups' starts by each group's total time.
- `--isolate-classes REGEX` (repeatable, Python `re.search` on the class name): those classes keep a process per test
  in the same run, for tests that rely on a fresh process.
- `--retry-isolated N`: a test that failed in a shared process (or was running when it died) runs again in a process
  of its own, up to N times; the last attempt wins. Its JUnit entry gets `apksim.retried` (attempts) and
  `apksim.shared_failure` (the first failure's first line), and a retry that passes removes the first attempt's
  bundle and movie (one that fails keeps them until apksim writes its own). A test that fails in a process of its own is not retried, so a real failure still fails.
- A group's tests that never started because its process died always get a process each (their first run, no retry).
- A group's process that dies, hangs or fails at exit after its tests all reported gets a failed `(run)` entry, and
  a class-level failure beside them (`@AfterClass`) a `Class#null` entry, as a one-process run reports them; neither
  is retried.
- A grouped test's `time` is the test's own; a test alone in its process has the whole process's (start-up and exit
  included). Take `--timings` from a run of the same mode.
- Every test's JUnit entry has `apksim.cpu_seconds` (a retried test's attempts added up): its process's CPU time (user + system, from `wait4`), a group's
  divided evenly over its tests, with `apksim.group_tests` (the group's size), and `apksim.peak_rss_mb`: that process's
  peak resident memory, whole (a group's tests all carry their process's; a retried test the largest of its attempts').
  With `--apksim "docker ..."` neither is there: they would be the client's, not the container's.

What a group shares is what a shard shares: the app's statics carry over from test to test (Robolectric resets the
framework and app data). Retries and never-started tests run in cold processes, after the pool has closed.

Measured on the test app's suite (471 tests, M-series Mac, `-j 4`, same APKs, one run each):

| | wall | CPU (user + sys) | result |
|---|---|---|---|
| one process | 60 s | 22 CPU-s | 387 passed, 82 skipped, 2 ignored |
| `--isolate` | 196 s | 1,866 CPU-s | 381 passed, 88 skipped, 2 ignored |
| `--isolate --group-size 10 --retry-isolated 1` | 60 s | 461 CPU-s | 386 passed, 83 skipped, 2 ignored |

No test failed in any of them (the skips are tests whose assumptions depend on what ran before in their process).
These runs are from before a test process ended with `_exit`: each then slept ~0.4 s in the JVM's exit on its slot, 33 s of
slot time in a later run of the suite in groups of 10 (docs/perf-plan.md, "Test processes, 2026-12-20"). What an exit still takes is the
class cache save and the scratch removal, 0.0-0.1 s, and that is all `--reap-early` can still take off a slot.
The sum of `apksim.cpu_seconds` agrees with `time`'s user + sys (1,866 against 1,870; 461 against 464).
`scripts/instrument-check.py`'s `group*` scenarios check the modes against a stand-in apksim.

To run the same two APKs many times with a process per test, set `APKSIM_TEST_AOT=32`: once tests of 32 classes have run,
a startup cache for the pair of APKs is built in the background from the classes they loaded, and later processes took
5-16% less CPU with it (docs/perf-plan.md, "A test process's start"). Off otherwise: the run that builds it is over
before it pays. The caches of the 8 pairs built last are kept (120-165 MB each): with more pairs than that in turn, it
does not help. The processes of `--workers` use such a cache but leave no class lists to build one from: there are few of
them, so it has little to give them. The build is a background process of its own: it takes no slot of `APKSIM_JOBS`, and
its CPU is not in what the run says it used.

Not done: an annotation on a test class as the opt-out, retries from the pool, and a warm process copied per test (a
checkpoint), which would give warmth without sharing.

## A machine's first run

apksim translates an APK's classes to JVM bytecode and keeps them (`STATE/cache/classes`, a pack per DEX file). On a
machine that has not run the APK pair yet, test processes started together each translated the same classes, in JVMs that had
compiled nothing yet, on their first tests' clocks, and lost part of one another's work when they saved it.

`instrument.py` now fills the caches once, before several processes run tests (`--isolate` with `-j` over 1,
`--shards`, `--workers` over 1): the process that lists the suite translates every class of both APKs meanwhile, on two thirds of the cores
(with `--workers` that is the first worker; `--shards` without `--timings` has no listing, so a process of its own does it), and says so when there was something to do:

```
first run of these APKs here: 60989 classes of 24 of 48 DEX files translated (1473 ms) before the tests (--prepare off leaves it to them)
```

On filled caches `--isolate` pays nothing measurable for looking, and plain `--shards` ~0.15 s (the process of its own). `--prepare off` leaves the caches to the tests. A run in one process is as before.

To do it yourself, in a CI step or while an image is built: `apksim --prepare APP.apk [TEST.apk]` fills the pair's caches
(translated classes, extracted libraries, resource tables), runs none of the APKs' code and exits 0 (1 when it could not fill them: it says
`prepare: stopped` and why); again, it takes ~0.15 s. It is safe beside launches and test runs, and a second one beside it waits for the first (a minute at
most, then it fills them itself). The listing process waits 5 s for another's fill and 30 s for its own: what is not filled by then
is translated by the tests. A listing that fills the caches and ends before its result, or that a `--test-timeout` of 60 s or less
ends, is done once more without filling. So filling never fails or hangs a run.

**Measured** (2026-12-19, M4 Pro, 12 cores; load 6-8 from other work on the machine; arms interleaved; medians of 3). A large
app of 61,000 classes, 79 of its UI tests in 12 processes, `--isolate --group-size 10 -j 4`:

| | First run (no classes kept) | Second run | First run costs |
|---|---|---|---|
| before | 21.0 s (19.9-21.2), 78 CPU-s | 15.8 s, 57 CPU-s | +33% wall, +38% CPU |
| `--prepare off` (packs merged and shared) | 19.4 s (19.2-19.8), 74 CPU-s | | |
| now | **16.4 s** (16.2-17.0), 58 CPU-s | 15.8 s, 53 CPU-s | +4% wall, +8% CPU |

The first test of each of the first four processes took 4.6-5.9 s before and 1.9-2.5 s now (one run each), which is what
pushed them past their own timeouts on slower machines (issue 602).

Shards gain less, as each translates mostly classes of its own. The same 79 tests' first run, `--prepare off` against the default:
`--shards 2` 17.8 s and 25 CPU-seconds against 17.7 s and 26; 3: 17.6 s and 33 against 17.3 s and 31; 4: 12.1 s and 42 against 12.1 s and 39 (12.5 s
and 43 before). The next run finds everything there. One process on filled caches is as it was (12 tests: 2.2 s, 2.3
CPU-seconds, 8 pairs), though it now has the whole app's packs under it rather than its own classes'.

`--workers` gains nothing measurable in CPU on the test app either: 228 of its tests with `--workers 4` on an empty cache took 22-25
CPU-seconds with the fill and 22-25 without (2026-12-20, two interleaved pairs on a loaded Mac, whose wall times say nothing). The
first test started 1-2 s later, after the fill, and no test translates on its own clock. A large app was not measured with workers.

The test app (44,900 classes) has less to gain: its whole suite with `--isolate --group-size 10 -j 4` took 428 CPU-seconds on an empty
cache and 432 on a filled one before this (one run each).

Not worth it: filling beside the shards rather than before them (`--shards 4`: 11.4 s against 12.1 s, but 43 CPU-seconds
against 39, and a 4-core machine has fewer idle cores to do it on).

### On CI

What a job on a fresh machine is missing, and what each part is worth. Sizes are the test app's, compressed as `actions/cache` does (zstd).

| Under the state folder (on a Mac `~/Library/Application Support/apksim`, in the image `/opt/apksim/work`) | Made by | Cost to make | Size | Keep it between jobs? |
|---|---|---|---|---|
| `app.aot`, `app.aot.root`, `app.aot.release` (the JVM's startup cache) | `apksim --train` | 8 s, 9 CPU-s (median of 3) and a 22 MB download | 65 MB, 18 MB compressed | Mac: yes, if the job isolates tests. Image: it has one |
| `cache/framework` (resource table, font map) | any launch | under a second | 20 MB, 5 MB | with `app.aot` |
| `cache/classes` (translated classes) | `apksim --prepare`, `instrument.py` | 4 CPU-s (5.5 for a large app) | 112 MB, 30 MB (a large app: 168 MB) | no: about as long to download as to make, and stale at every build |
| `cache/APP.apk-KEY` (libraries, inflated DEX) | the same | in the above | 57 MB, 26 MB | no, the same |
| `cache/data`, `tmp`, `run` (app data, scratch) | launches | | | never: one job's app state in the next |

**A Linux job in the image** needs nothing: the image was trained as it was built. Run one `instrument.py` in one container
(`--entrypoint instrument.py`, as in [Run tests in Docker](linux-docker.md)), so that its processes share one cache. With
`--apksim "docker run ..."` (a container per process) give them one, `-v apksim-classes:/opt/apksim/work/cache/classes`, which
`instrument.py` then fills first; without it, it says what is missing and fills nothing. On a machine that keeps its volumes, the same volume spares later jobs of the same APKs.

**A Mac job** installs a release, whose first launch builds the startup cache in the background, beside the tests
(~9 CPU-seconds, ~10 s); processes started after that use it. Whether this pays within the job depends on how many processes it
starts. Measured on the release build with the test app's suite, `-j 4`, a new state folder each time (M4 Pro, 12 cores; the
training's own CPU is not in the table; medians, ranges in brackets):

| Startup cache | 17 processes (121 tests, groups of 10; 4 runs, load 6-18) | 164 processes (887 tests, groups of 10; 2-3 runs, load 13-74) | A process per test (887 tests; one pair, load 20) |
|---|---|---|---|
| trained beside the run (the default) | 9.4 s (8.6-9.5), 46.5 CPU-s | 51.8 s (50.0-53.5), 290 CPU-s | **156 s**, 1252 CPU-s |
| none (`APKSIM_NOCACHE=1`; with one process per test, a build that did not train) | 8.6 s (7.8-11.0), 46.3 CPU-s | 52.1 s (50.6-52.3), 317 CPU-s | 228 s, 1537 CPU-s |
| restored | **7.1 s** (6.7-7.6), 34.4 CPU-s | **46.4 s** (46.0-46.8), 231 CPU-s | not measured |
| trained before the run | 7.4 s (6.5-7.8), 38.3 CPU-s, after 17 s and 18 CPU-s (8 s, 9 CPU-s with `APKSIM_APK_AOT=0`) | | |

So the cache saves ~0.5-0.7 CPU-seconds a process and has paid for its making after about 20. Training beside a short run gains nothing
(and costs less than these runs vary), beside 160 processes it about breaks even, and beside many more it is worth minutes.
It therefore stays as it is, on CI machines too: leaving it out there was tried, and cost a process-per-test run 46% more time.
With `--shards 4` the whole suite took 32-40 s and 44-58 CPU-seconds, two runs of each, with no order among them: for a
few long processes the startup cache is not worth a step. For isolated tests, do not leave it to the race: keep it between jobs.

```yaml
      - run: |   # env: APKSIM_VERSION, a pinned release
          curl -fsSL https://raw.githubusercontent.com/aglose/apksim/main/install.sh | bash
          echo "$HOME/.local/bin" >> "$GITHUB_PATH"
      - uses: actions/cache@v4
        id: startup
        with:
          # Valid only for the release and the folder it was built for: the version in the key, always the same install path.
          key: apksim-startup-${{ runner.os }}-${{ runner.arch }}-${{ env.APKSIM_VERSION }}
          path: |
            ~/Library/Application Support/apksim/app.aot
            ~/Library/Application Support/apksim/app.aot.root
            ~/Library/Application Support/apksim/app.aot.release
            ~/Library/Application Support/apksim/cache/framework
      - if: steps.startup.outputs.cache-hit != 'true'
        run: APKSIM_APK_AOT=0 apksim --train --headless
```

`APKSIM_APK_AOT=0` leaves out the cache `--train` also makes for the app it trains on, half its time and nothing to your tests. A
cache that does not fit (another release, another folder) is ignored: processes start as without one. Checked
by unpacking the release again at the same path and the four paths from a tar: the JVM took 6,194 of its 13,154 classes from the restored cache. The
workflow was not run on a hosted Mac here, whose 3-4 cores make every step slower than this table's.

**A self-hosted machine** keeps its state folder, so only its first job after an install or upgrade pays, and that job builds the
startup cache (`apksim --train` builds it ahead). Leave the rest alone: packs and APK entries unused for two weeks go by themselves, and the two
are kept under 2 GB each.

## Spending less per instance

Launch options for what a journey does not need (AGENTS.md, "Per-instance costs"): `--max-fps N`, `--video
on|blank|off`, `--audio on|mute|off`, `--anim-scale N`. Each is per instance, so instances of one fleet or one CI job
can differ, and warm launches take them. With fleet.py: `fleet.py N APK -- --max-fps 30 --video blank -- CMD...`.

Measured 2026-11-05 on the Mac, one headless instance of the test app, CPU-seconds of the whole process over the
window (one run each; the machine was otherwise quiet):

| Launch | Home, idle 5 s | Shader tab 6 s (fps) | First clip play (9 s) | Second play |
|---|---|---|---|---|
| default, before the grid fix | 0.3 | 6.9 (105) | 3.7 | 1.0 |
| default | 0.4 | 4.1 (120) | 3.7 | 0.7 |
| `--max-fps 60` | 0.2 | 2.6 (60) | 2.6 | 0.5 |
| `--max-fps 30` | 0.4 | 1.3 (30) | 3.3 | 0.6 |
| `--video blank` | 0.2 | 4.3 (120) | 2.1 | 0.6 |
| `--video off` | 0.2 | 3.7 (120) | 2.1 | 0.5 |
| `--audio off` | 0.3 | 3.6 (120) | 3.2 | 0.5 |

The clip is the test app's 3 s 640x360 HEVC + AAC (Settings, "Play clip"); a first play includes loading Media3's
classes, which is the app's own cost and stays. apksim's own share of a play with video on is small: ~15 ms of
VideoToolbox decoding and ~5-50 ms of drawing for 90 pictures (`video` counters), plus a screen frame per picture.
With blank or off the clip still ends at 3.0 s. "Before the grid fix": the frame loop spun the main thread between
grid lines whenever anything animated (docs/internals/host.md, Rules), so every headless instance and every hidden
window paid about half a core extra while animating. So for many instances: cap the frame rate first (anything animating
costs in proportion), then video, which only matters on screens that play it. Memory hardly moves with any of
these: resident size was 330-500 MB in every run, the peak set by the player's own buffers.

## What sets the limits

- **CPU, not memory.** One test process keeps 1-1.5 cores busy (the test's thread, the app's coroutines and render
  thread, JIT, GC), so a 4-CPU runner is full with three. Past that, processes slow each other more than linearly with C2: three
  suites at once took 1.8 times the CPU of two in the Linux image (1,158 against 628 CPU-seconds), the JIT compiling
  under contention (and every compiled method going through Rosetta again there). With the JIT stopped at C1 it was
  1.1 times (436 against 381), which is why test runs now stop there (`--jvm -XX:TieredStopAtLevel=4` brings C2 back).
- **Real-time waits.** One journey waits for the app's 30-second poll in real time, as it would on a device: the
  suite cannot finish in less, however many shards. Past 4 suites at once, the Mac run stays at ~60 s for that reason.
  Sharding helps until the shard holding the slowest test is the last one left.
- **Starting processes.** Each JVM start costs several CPU-seconds before any test (more under Rosetta), so prefer
  fewer, longer processes: shards over `--isolate`, and only as many shards as there are cores to run them.

Two apksim bugs surfaced only with many processes at once, both macOS-only and fixed:
- A `CLOCK_MONOTONIC` condition variable's timed wait returned at once (the shim ignored `pthread_condattr_setclock`
  and Apple's `pthread_cond_timedwait` reads deadlines as wall-clock time), so two of WebRTC's threads spun a core
  each for as long as the app ran: a journey that waits 30 s took 41.5 CPU-seconds, now 10.6.
- A short run ending while WebRTC's threads were still starting crashed the exit (a JNI call from native code during
  VM exit read a signature JVMTI no longer gives), failing processes whose tests had passed. Such a thread now waits
  for the process to end.
