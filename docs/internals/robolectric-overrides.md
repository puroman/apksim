# Robolectric: apksim's copies of its classes, call sites, the gap tripwire, resources

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Code notes
- `RemoteBinders` (binder calls across apps, docs/multi-app.md phase 4) reads and fills Robolectric's Parcel by
  reflection on private names of `ShadowParcel`: `NATIVE_BYTE_BUFFER_REGISTRY`, `ByteBuffer.data`, `dataSize` and
  `writeItem`, and `FakeEncodedItem(int, Object)` with its `sizeBytes` and `value`. Re-check them at every Robolectric
  upgrade: only `scripts/crossapp-check.py` (ci-smoke's device leg) would catch a break. ShadowParcel stores a file
  descriptor as its int, so a bare descriptor cannot cross. `RemoteFds` subclasses `ShadowParcelFileDescriptor`
  (running instances; SimRunner adds it) and reads its private `file`, `origFile`, `origMode`, `lazyFileId`,
  `fileIdPledgedOnClose`, `filesInTransitById` and `NEXT_FILE_ID`, and for `LocalSockets.ShadowSimParcelFileDescriptor`
  `closed`, `handler` and `onCloseListener`: the same rule applies to them (`DescriptorOwnershipTest` reads those).
- ART's own methods of `java.io.FileDescriptor` (`getInt$`, `setInt$`, `release$`, `getOwnerId$`, `setOwnerId$`,
  `isSocket$`, `cloneForFork`), which the JDK's class lacks on the Mac and Linux alike. Robolectric's instrumentation
  answers the first three at the call site; `ShadowIoUtils.setFdOwner` and `ShadowBlockGuardOs.close` replace callers of
  the others. `IoUtils.acquireRawFd` was the one caller left, so `ParcelFileDescriptor.detachFd` (and `wrap`, which calls
  it) threw NoSuchMethodError (issue 1053). `Descriptors.ShadowSimIoUtils` replaces it, and
  `scripts/stub-census.sh` (CI's quick checks) now fails for a framework method that calls such a method, runs here and
  has no registered shadow (`checkDescriptorCalls`; the system server's and zygote's code is listed as never run).
  Who owns a number: the JDK has no owner tag but a cleanup on each FileDescriptor it opened, which closes the number when
  the object is collected. `release$` alone leaves that cleanup behind, and the caller's number would be closed under it at
  some later collection, so `Descriptors.take` goes through `FileDescriptor.set(-1)`, which drops it. `adoptFd` and
  `fromFd` register one (`owning`), so close, and the collector, close the number; before, nothing did, and `getFd`
  and `getStatSize` threw on them. A Parcel that holds the file keeps a duplicate when its writer detaches.
  Both `dup`s are `fcntl(F_DUPFD_CLOEXEC)`: the copy shares the open file and its offset and closes on its own.
  Robolectric's opened the path again (at offset 0, truncating again, failing once unlinked), returned a wrapper that
  closed the original with it when it knew no path (ContentResolver's, one read from a Parcel), and for a
  FileDescriptor gave a copy of the content in a temporary file, so writes were lost. The copy of one that has a file
  has one too (`Descriptors.dupAsFile`, `RemoteFds.dup`), with its path and mode, so it still goes into a Parcel and
  to another app.
  Not done: `Os.close` still does nothing (Robolectric's), so a number the app opened with `Os.open` closes when its
  object is collected. Making it real needs `Parcel.writeFileDescriptor` to duplicate first: it writes the bare number,
  and a sender that closes its own would take the reader's file with it.
- `org.robolectric.internal.bytecode.InvokeDynamicSupport` and `ShadowInvalidator` (apksim's copies, ahead of
  Robolectric's on the class path): every framework call site is bound straight to its shadow or original, without
  Robolectric's SwitchPoint guard, fallback and per-site stack-trace cleaning (a quarter of a cold launch in method
  handle chains, ~35-50 MB). An invalidation resets that class's sites to bind again at their next call. Traces are
  cleaned where apksim reports them (`StackTraces`: crashes, test failures, bundles); one the app prints itself shows
  `$$robo$$` frames. `-Dapksim.directCallSites=false` is Robolectric's binding (docs/perf-plan.md, B1).
  `scripts/check-call-sites.sh` (CI) checks re-binding and a binding racing an invalidation (`CallSiteCheck`).
  The gap tripwire (`Gaps`): a site bound with no shadow whose method is native (`bindCallSite`: Robolectric's
  handler found none and `isNative`) runs the instrumenter's default body (0/false/null), the class of bug behind
  issue 514 (Visualizer). Only those sites get a counting handle in front (`foldArguments`, one `AtomicLong` per
  "Class.method(desc)"); every other site is bound as before. `gaps` (control, `adb shell apksim gaps`, `executeShellCommand("apksim gaps")`)
  lists them, most called first, one per line (joined `; `); `Exits.log` (every exit, crashes too) adds `[apksim] gaps: N unshadowed
  framework natives called: A xN, ... (apksim gaps)` when N > 0; `AppInfo.load` resets the counts per launch.
  The baseline (`runtime/src/main/resources/dev/apksim/gaps-baseline.txt`, sorted `Class.method(desc)`): 85 natives
  that are harmless as defaults (Trace, Binder, Parcel fds, Perfetto, VMRuntime (`setHiddenApiExemptions` among them: Media3's
  player calls it at startup; `CompatChangeTest.hiddenApiExemptionsIsNotAGap`), SurfaceControl, BLASTBufferQueue,
  MotionEvent, input channels, XmlBlock flag info, OsConstantsHolder, finalizers), taken from the test app's session
  over the bottom tabs and ~30 `apksim://` screens
  (`--camera fake`, warm and cold: the same set). They are bound as if not gaps, with no counter (`Trace.nativeIsTagEnabled`
  was ~5,000 counted calls), parsed by `Gaps.preload` (standby warm-up, Main's ahead thread). `gaps` lists the others and
  ends "(N baseline natives not counted)"; the exit line shows only those. Each entry was looked at: a getter whose default
  could mislead stays out. `OsConstants.initConstants` is in: Robolectric's `ShadowOsConstants` sets the constants itself
  (read in a running instance: ENOENT=2, EACCES=13, O_RDONLY=0, S_IFMT=61440). `CameraMetadataNative.nativeGetBufferSize`
  (0; its only caller is the object's native-allocation accounting, where 0 is harmless) is left out for now, so `gaps`
  shows it once the camera screen is used; a plain test-app session shows none. The tripwire's first find, `Os.chmod`
  (a no-op that the test app's launch calls), has a shadow now (`LocalSockets.ShadowSimLinux`: the mode's owner rwx
  bits to the host file, its group/other bits left to the host: they belong to the host's users and tools reading the slot,
  and ContextImpl's 0771 applied whole made a root container's slot unlistable for CI's runner user; ENOENT for a
  missing file; `CompatChangeTest.chmodAppliesTheMode`).
  Counts reset per launch (`AppInfo.load`) and per test (`SimRunner.resetState`; `CompatChangeTest.gapsCommandAnswers`).
  `ci-smoke.sh` (app part) prints `gaps` and, with `GAPS_CHECK=strict` (ci.yml's app and arm64 legs; a warning
  elsewhere), fails for anything beyond the baseline and the eight open gaps its `known` list names with what each gets
  wrong. Of the 24 natives CI's legs called before that (the same 21 in 36 runs, three more that hang on the collector
  or timing), 15 went into the baseline (setup and teardown of media, sensor and VelocityTracker objects that shadows
  stand in for, two Binder calls to the driver), three got shadows and six are open. The three: `MotionEvent`'s cursor
  position answered 0, and ViewGroup looks for the child under a *mouse* event there, so a wheel or hover went to the
  view in the parent's top left corner instead of the one under the pointer (`ShadowSimMotionEvent`: a mouse's pointer,
  NaN for every other source, as the framework sets it); `MediaCodec.getCanonicalName` was null, and with it `getName`
  for a codec made by type (a type with no codec here gets a made-up name, `apksim.opus.decoder`; `FrameworkNativesTest`, which failed before). The eighth, `SharedMemory.nSetProt`,
  showed in a local run of the arm64 image, not in those 36 (`FastNativeLoader.saveFontMapAsync` serializes the font map). `-Dapksim.gaps=false` (cold launches: a standby has read it) binds them all plainly;
  `CallSiteCheck` covers counting, the baseline and both bindings.
- `org.robolectric.shadows.ShadowSimDisplayManagerGlobal` (host.md) is apksim's subclass, not a copy: it overrides
  `ShadowDisplayManagerGlobal.addDisplay` and `changeDisplay`. Check both still exist at a Robolectric upgrade (the
  `@Override`s fail the build).
- **Replaced shadows and the classes below them** (issue 898): an object has one shadow, of its own class or the
  nearest superclass with one, and a method is called on the shadow class of the class that declares it. So when
  `SimRunner` replaces the shadow of a class, Robolectric's shadows of its subclasses must be replaced too, with ones that
  extend the replacement, or the first replaced method throws ClassCastException: GLSurfaceView and VideoView
  (`ShadowSimSurfaceView`), ActivityGroup and TabActivity (`TestActivities.ShadowSimActivity`). Those four run the framework's own code
  now, and so do TabHost, its TabSpec and TabWidget (`ShadowSimTabHost`), whose Robolectric shadows only listed the tabs: none was
  ever shown, in a TabActivity or an AndroidX FragmentTabHost. A tab that is an activity is launched by ActivityThread,
  which needs its system context and `getSdkSandboxPackageName`. `scripts/stub-census.sh` (CI) fails on the next such class:
  it reads every registration in `SimRunner`, conditional ones too, and the framework's class hierarchy.
- Known gaps (`KnownGaps`, `ShadowKnownGaps`): what apksim is known to lack, said when an app meets it (the tripwire above
  finds the natives nobody knew of). Two kinds, each in `gaps` (`known gap: ...` after the natives), after the exit line
  (`[apksim] known gaps in this run: ...`, `Exits.log`) and in a native crash's summary (host.md "Fatal signals"):
  - The manifest's declarations apksim ignores, one line at launch: components with another `android:process` (count and
    names; providers apart, as `InstallState.installProviders` never creates those), `isolatedProcess` services,
    `sharedUserId` (not with a `sharedUserMaxSdkVersion` below 37, which a device's Android 17 ignores too). A
    component with `enabled="false"`, and a process name that is the app's own, do not count. `AppInfo.load` collects
    them in the parse of the manifest every launch makes anyway, so nothing is stored in the APK's cache entry and an
    old entry needs nothing. `apksim compat` words the same finding (`compat.py` `declared`); `-Dapksim.quiet=true`
    leaves this line and the next kind's out, not the one after the exit line.
  - The first real use in a run of a subsystem with only a silent stand-in, one line (`KnownGaps.used`): a WebView page
    (`loadUrl`, `loadData`, `loadDataWithBaseURL`, `postUrl`; not `about:` or `javascript:`, nor creating the view),
    `SmsManager.sendTextMessage`/`sendMultipartTextMessage`, `MediaRecorder.start` with audio (now writes silence, issue 940). Each was first seen to do nothing
    and say nothing on `testapks/gaps-fixture`. Left out, not tried there: `AudioRecord`
    (Robolectric's shadow is final, so it needs another way in), `SpeechRecognizer`, classic Bluetooth sockets, the legacy
    camera, data and multimedia messages. A new entry needs a `missing` row in `subsystem-audit.py`'s STATUS.

  The state is in system properties: `AppInfo` runs outside the sandbox, the shadows inside it, each with its own copy of
  the class. In a test run the lines come once per process, whatever the test; `serve` and `beam` sessions have them in
  their log, never as the reason a session ended (`Crash.Reason`). `scripts/known-gaps-check.py` (`--static` in CI's quick
  checks, the launches in ci-smoke's app leg).
- The service report (`ServiceReport`, `gaps services [on|off|all|reset]`; control, `adb shell apksim gaps services`): the
  list of what to build next for an app, as droidsim's `--trace-services` is. For every call site on a framework service
  manager (an `android.*` class named `*Manager`, `*ManagerImpl` or `*ManagerGlobal`, and `Vibrator`; not `AssetManager`
  or `ServiceManager`) it counts the calls under "Class.method(desc)" and who answered them: `stand-in` (a shadow
  answered), `framework` (no shadow, the framework's own code ran and reached the service's binder) or `native, no
  stand-in` (an unshadowed native: the default body, the same finding as `gaps`); and how many answers *look like a
  default* (null, false, 0, an empty string, collection, map or array: a `hasSystemFeature` false may be right, a
  `getActiveNotifications` empty array may not be). The short list shows the methods with a default answer, most first,
  grouped by service (`SystemServiceRegistry`'s name, read when the report is asked for); `all` every method called. It is
  off by default and costs nothing then: `on` (or `-Dapksim.serviceReport=true` on a cold launch; a standby has read it)
  has `InvokeDynamicSupport.rebindWhere` reset the managers' sites, which bind again with a counting handle (`call`
  count in front, `answer` filter on the return) and never alter an argument or answer; `off` binds them plainly again.
  Counts start at `on` and reset with `Gaps.reset` (a launch, and each test under `--instrument`, where the report shows the last test); a control `restart` does not clear them, so for an app's launch use `-Dapksim.serviceReport=true`. Only with
  direct call sites (the default): `-Dapksim.directCallSites=false` does not rebind. Test app, bottom tabs: 45 methods, 7
  with a default answer, among them `AccessibilityManager.isEnabled` x1052 (stand-in), `NotificationManager.getActiveNotifications`
  (stand-in); `CallSiteCheck` covers the counting, the three answerers, defaults and the rebind on `on`/`off`. Not done:
  a call a stand-in answers with a default by design is not told apart from one it answers by lack of work; a void
  method's answer is not judged.
- `Gaps`, `gaps-baseline.txt`: the gap tripwire, framework natives no shadow covers that were called (described under `InvokeDynamicSupport` below; `gaps` command, exit line).
- `org.robolectric.shadows.ShadowContextWrapper` (apksim's copy of Robolectric 4.18.1's): `registerReceiver` remembers the
  Activity, Service or Application it was called on while the shared base context registers (`registering()`), for
  `SystemLimits`. A copy, because every wrapper's shadow extends this class.
- `org.robolectric.android.controller.ActivityController` (apksim's copy of Robolectric 4.18.1's, ahead of it on the
  class path), two changes. First, a configuration change that recreates an activity no longer calls `System.gc()`.
  Robolectric collects there after destroying the old activity (its activities share one base context, and
  it wants AppCompat's weak per-context caches flushed so tests do not depend on when a collection last ran): a full
  stop-the-world collection inside every rotation, appearance, locale or font-scale change, for each activity of the
  stack that is recreated, shown or not; ~60 ms on the test app's heap, 180-250 ms with 500 MB live (JFR's
  jdk.SystemGC gave the stack), where a device collects nothing. Test runs kept it until 2026-12-20; there it was 12% of
  the CPU of most of the test app's suite in one process (perf-plan.md, "Test processes, 2026-12-20").
  `-Dapksim.recreateGc=true` brings it back (launches cold). The test app's `apksim://appcompat` (`AppCompatCheckActivity`: a
  night-qualified colour and vector read through AppCompatResources with the activity's and the application's
  context, "appcompat: activity color=#.. vector=#.., app color=#.. vector=#.., instances N") shows the same values
  with and without the collection across appearance switches and rotations; `ci-smoke.sh` checks it. The trade is
  deliberate: a destroyed activity's native-backed objects (Bitmap pixels, renderers) now wait for the next
  collection that reaches them, or Host.Memory's idle one, instead of going at the recreation. Second, both
  `configurationChange` and `recreate` instantiate the new activity through `LoadedApk.getAppFactory()` on API 28+
  (matching `Robolectric.buildActivity`) before falling back to `ReflectionHelpers.callConstructor`, so activities
  created via `AppComponentFactory` constructor injection (no default no-arg constructor) survive window resize,
  configuration changes and `ActivityScenario.recreate()` (issue 867; `InjectedActivity`, `ActivityConformanceTest`
  and `ci-smoke.sh`).
- `org.robolectric.res.android.CppAssetManager2` (apksim's copy of Robolectric 4.18.1's, ahead of it on the class
  path) and `ResourceHits`: two hook lines (`GetResource`, and `GetBag(int, List)` before its cache) record every
  resource id the framework resolves, for the `deps resources` command and `crawl.py --record-deps`. Off unless
  `-Dapksim.deps=true` in a running instance (read at start and again by `Probes.reload` as a standby takes the launch, so `--record-deps --standby` is warm; test runs never). Re-copy the file and put the two
  lines back at every Robolectric upgrade.
  Robolectric 4.18.1 adopted the sparse `Theme.SetTo` and reverse-loop `Theme.ApplyStyle` optimizations upstream;
  apksim's copy keeps clearing absent types (`packages_[p].types[t] = null`) in `Theme.SetTo` and adds `trimIdle()`
  (clearing `cached_bags_` and `cachedResolvedValues` via `ConcurrentHashMap` on standby ready and first idle trim).
- `org.robolectric.internal.bytecode.ShadowWrangler` (apksim's copy of Robolectric 4.18.1's, ahead of it on the class
  path): Robolectric 4.18.1 added a permanent `ClassValueMap<ShadowMethods>` cache (`cachedShadowMethods`) that eagerly
  calls `method.getParameters()` on every shadow method and pins ~1.9 MB of reflected `Method`, `Parameter`,
  `AnnotationInvocationHandler`, and `LinkedHashMap` objects in Tenured for the life of the process. apksim's copy
  guards `method.getParameters()` to methods with an `Object.class` parameter and replaces the four `ClassValueMap`
  caches with clearable `ConcurrentHashMap`s dropped by `ShadowWrangler.trimIdle()` on standby ready (`Standby`) and
  first idle trim (`HeapTrim`), bringing Android 17 idle and standby footprints back to Android 16 levels. Re-copy and
  re-apply at every Robolectric upgrade.
- `scripts/relocate-libs.java` `patchVelocityMovement`: `ShadowVelocityTracker.Movement.clear` also forgets its positions.
  Robolectric resets only the pointer count while `hasPointer` looks at the positions, so a recycled tracker counted an
  earlier gesture's samples, and a fling soon after another (or after a test whose clock had run further) got a wrong
  speed or none (`InputUpgradeTest.aFlingHasTheFingersSpeed`, after any test that had flung). The build fails if the
  class changes shape.
- Android 17 (API 37) and Robolectric 4.18.1, where Robolectric changes its mind at 37 and apksim does not (each patch in
  `relocate-libs.java` fails the build if what it patches is gone):
  - `patchShadowView`: real draw traversals are not forced on. They draw each window a second time on the main thread,
    beside HwRenderer or a screenshot: slower scrolling and captures of the frame before. Without them
    `ShadowSimViewRootImpl.updateRenderTargetIfNeeded` keeps 37's `mRenderTargetIsValid` false while there is no
    surface, or ViewRootImpl waits for a draw that never comes.
  - `patchShadowChoreographer`: 37 keeps the vsync Choreographer. The one without vsync paces frames 15 ms apart
    whatever `setFrameDelay` says: 66 fps for 118. Its DisplayEventReceiver shadow is capped at 36, and the capped
    class's methods are not found through a subclass either, so `ShadowSimDisplayEventReceiver` declares each again
    (and `nativeInit` with 37's arguments).
  - `SimRunner.setUpApplicationState` turns 37's lock-free MessageQueue off (`setUseDeliQueue(false)`): it leaves
    `mMessages` empty, which `settle`, the crawler and `Host` read, so `settle` answered while a message was due.
  - `ShadowSimViewConfiguration`: the framework's own timeouts, and no permanent menu key.
  - `CppAssetManager2.Theme.SetTo` between two AssetManagers maps cookies and package ids and leaves out what the
    destination cannot resolve, as AOSP has since Android 11 (`setToAcrossAssetManagers`); both managers first take the
    framework's packages as they are now, or a copy into the first context of a second language lost every framework
    reference (`ThemesUpgradeTest.aThemeCopiedToAnotherLanguageKeepsTheFrameworksReferences`, run alone).
- The copies name Guava (and errorprone's annotations) as `apksim.relocated.com.google...`, as the relocated
  Robolectric jars in `work/runtime/lib` do (translator-and-caches.md "The runtime's libraries"): a fresh copy's
  `com.google.common` imports must be changed the same way, or it compiles against nothing.
- `org.robolectric.res.android.ZipArchiveHandle`, `ZipFileRO` and `FileMap` (apksim's copies of Robolectric 4.18.1's,
  ahead of them on the class path): replace per-archive `java.util.zip.ZipFile` + `localHeaderOffsets`
  `HashMap<String, Long>` (2.5-8.5 MB of `ZipFile$Source` CEN/entries/table + ~4.3 MB of boxed header offsets per
  process) with a read-only `MappedByteBuffer` and a compact open-addressed `int[]` hash table of CEN offsets (~256 KB
  for the framework jar, ~8 KB for a typical APK), supporting ZIP64 EOCD for >65,535 entries and falling back to
  `ZipFile` for >2 GB archives or 64-bit per-entry fields (`-Dapksim.mappedZip=false` disables). `ZipFileRO` drops the
  throwing `finalize()`; `FileMap.createFromHandle` reads entries directly from `ZipArchiveHandle.readEntryBytes`, and
  `MappedResources.table` slices stored `resources.arsc` or inflates deflated ones straight from the mapped archive.
  Re-copy and re-apply on Robolectric upgrades.
- `MappedResources`, `org.robolectric.res.android.CppApkAssets` and `ResourceString` (apksim's copies of
  Robolectric 4.18.1's, ahead of them on the class path): a `resources.arsc` is a mapped file, not a `byte[]` on the
  heap. Robolectric inflates the framework's table (16.7 MB, the largest object of an idle instance's heap) and
  reads the app's own into arrays in every process; `CppApkAssets.LoadImpl`, the one place a table becomes a buffer,
  now asks `MappedResources.table` first. A stored table (an APK's) is mapped where it lies in the APK
  (`ZipArchiveHandle.dataOffset`), as AppClasses maps DEX files; a deflated one is inflated once into a file named
  by the entry's CRC and length and mapped from there: the framework's in `STATE/cache/framework/` (a standby has no
  APK), another APK's in its cache entry (`arsc/`, swept with it). The buffer is read-only and direct, so the copy
  of `ResourceString.decodeString`, the only reader that asked a buffer for its array, copies a string's bytes out
  first when there is none. Anything that fails answers null and the table is read as before; a beamed instance may
  read `cache/framework` (the launcher's profile) and never writes it, so it maps the table once any other launch
  or training has left it; the Linux image keeps the file from its training (a volume mounted at its `work/cache`
  hides it, and the first run inflates it into the volume). A table inflated for a cache folder that cannot be
  written serves that launch from the heap. Old framework tables, one per framework jar ever used, are not
  removed. `-Dapksim.mappedResources=false`, or `APKSIM_MAPPED_RESOURCES=0` in the environment, reads tables into
  arrays again (A/B; a standby keeps the environment it was started with, so `--stop-standbys` between runs).
  `scripts/check-mapped-resources.sh [APK...]` (CI, `MappedResourcesCheck`) decodes every string of the framework's
  table and the APKs' both ways and compares them, with a deflated copy of the first APK's table, then
  (`--system-locales`) the framework table's re-parse for a second language (below).
- The framework table parsed for one language (`CppApkAssets.addResType`/`ensureSystemLocale`, PR 830; launch.md
  "Lazy framework start"): the first `CppAssetManager2.SetConfiguration` with another language re-parses the whole
  table from the mapped buffer. Two things the re-parse must keep (fixed after 0.92.0, whose release image's split
  fixture crashed in `new TextView` with "Could not find object with nativeId: 1"):
  - The value pool's native id. The Java `ApkAssets`' `StringBlock` names the framework table's global
    `ResStringPool` by the id `ShadowArscApkAssets9.nativeGetStringBlock` handed out; Robolectric's registry holds
    pools weakly and a pool's finalizer unregisters its id, so a re-parse that dropped the old `LoadedArsc` left the
    id dangling after the next GC (timing-dependent: CI images missed the window, the release image hit it every
    time). The re-parsed table now takes the old one's pool (the same bytes: only type chunks were left out), set
    reflectively since `LoadedArsc.global_string_pool_` is final; if that ever fails the old pool is kept in a static
    field instead (and the check below fails). That is the only pool handed to Java by id (`nativeGetStringBlock`; the
    package type and key pools are read in Java). Memory: none extra, one pool as before; the filtered table's
    packages are collected once no manager holds them (a manager not configured again keeps them, ~14% of the type
    chunks' ~2.3 MB, as in 0.92.0; the proposed alternative, keeping the whole old `LoadedArsc` reachable, would
    have kept them for good and left two pools).
  - Every manager's packages, not only the one that asked. A `CppAssetManager2` holds the `LoadedPackage`s of the
    table it was built from in its package groups; before, only the manager whose `SetConfiguration` caused the
    re-parse rebuilt them, so any other manager built earlier (`Resources.getSystem()`'s, an earlier context's)
    kept the one-language table and answered, for example, `android:string/cancel` in English after being configured
    for French. Each manager now records `CppApkAssets.systemTableGeneration()` when it builds its package groups and
    rebuilds them at its next `SetConfiguration` once the generation moved (once per manager; a manager is only asked
    for another language through `SetConfiguration`). The fast path's flag (`allSystemLocalesLoaded_`) turns true only
    after the re-parsed table and the new generation are published (filtering reads `parseAllSystemLocales_`, set at
    the start), so a manager configured on another thread during the re-parse waits for it rather than keeping the
    filtered packages.
  - A framework table read without the mapped buffer (`-Dapksim.mappedResources=false`, a cache folder that cannot be
    written, a beam sandbox without the cached table) has nothing to re-parse from, so it is not filtered at all
    (before, it kept English only and never recovered).
  `scripts/check-mapped-resources.sh` (`MappedResourcesCheck --system-locales`, a plain JVM, `-Dapksim.locale=en`):
  loads the framework table, keeps only its pool's id, builds a manager for English, one for French (the re-parse),
  GCs and runs finalizers five times, then looks the id up and configures the first manager for French. On 0.92.0's
  runtime both fail (the id names nothing, or a collected pool; "Cancel" for "Annuler"); after, both pass. It runs
  again with `-Dapksim.mappedResources=false` (the unmapped table: "Cancel" in French before, "Annuler" after).
  docs/perf-plan.md, "Resources mapped", has the measurements.
- `CppApkAssets.ForEachFile` (the same copy; `AssetManager.list`): answers from an index of the archive's `assets/`
  entries, built at the first call, with the device's rule (ApkAssets::ForEachFile, quoted in the file): the files
  directly in the directory, and each directory directly in it once. Robolectric's port walked every entry of every
  archive at each call (the framework jar has ~77,000: 2.8 ms a call once compiled), named a file in a subdirectory
  as `sub/file`, and named a subdirectory only if the archive had an entry for the directory itself, which APKs do
  not; an app that walks its assets by `list` therefore saw no directories at all. `AssetManager.list` holds the
  manager's lock, so a keyboard app indexing 40 asset directories on a background thread kept its main thread
  waiting at every resource read: its warm launch went from ~770 to ~240 ms. `scripts/check-asset-list.sh` (CI quick checks, `AssetListCheck`, a plain JVM) checks the names for an
  archive with and without directory entries and that 200 listings beside the framework jar take under 0.4 s (1-2 ms;
  Robolectric's file fails every part of it). An archive with no entries used to end the whole listing (`false`, which AOSP keeps for an iteration error) and no longer does. Not done: the same listing compared on an emulator (a test app screen).
- `FrameworkFlattener`'s `STATICS_APART`: tagsoup's `HTMLScanner` (android-all's, behind `Html.fromHtml`) has its
  static fields in `HTMLScanner$ApksimStatics` in `android-all-flat.jar`, and every `getstatic`/`putstatic` of them
  is redirected (launch.md "Static initializers that loop over their own fields" for why). Nothing may read those
  fields by name; `APKSIM_FLAT_FRAMEWORK=0` runs the class as Robolectric ships it.
- `org.robolectric.util.reflector.Reflector` (apksim's copy ahead of Robolectric's on the class path): checks for a
  pre-generated `<Interface>$$ApksimReflector` class emitted into `android-all-flat.jar` by `FrameworkFlattener`
  (`b2-v15`, 359 `@ForType` interfaces, framed at Java 8 so JDK 24 CDS archives all 51 startup reflectors into shared
  RO pages) and isolates `ReflectorClassWriter`/ASM inside `Reflector$RuntimeGen` so ASM is never loaded on the fast
  path. `FrameworkFlattener` (`b2-v17`) also prunes duplicate `__robo_data__` / `$$robo$init()` / `$$robo$getData()` on unshadowed
  subclasses (`roboDupPruned=12742`), synthesizes `Activity.isUiContext()`, `isConfigurationContext()`, and
  `getDisplay()` (keeping `Application.getDisplay()` throwing as on a device; `UiContextTest`), and `scripts/relocate-libs.java` upgrades pre-Java-6 library classes (`< 50`) to
  `V1_8` with `JSRInlinerAdapter` + `COMPUTE_FRAMES` so JDK 24 CDS archives `javax.inject`, `junit`, `hamcrest`,
  `sqlite4java`, and `asm`. Re-copy and re-apply at every Robolectric upgrade.

## Stand-ins for the JDK classes the framework calls

On a device the framework and libcore's `sun.*` and `jdk.internal.*` are one boot class path. Here those are the JDK's,
in packages java.base does not export, or gone from it: such a call threw IllegalAccessError or NoClassDefFoundError
(issue 1078). `FrameworkFlattener` (`JdkInternalRefs`) rewrites the references in `android-all-flat.jar` to the nested
classes of `JdkInternals`, which have the members the framework uses, on public API. No `--add-exports`: that would
change every launch and the AOT cache, and open the JDK's internals to app code.

- `PKCS7`, `SignerInfo`: `RecoverySystem.verifyPackage` (public API) reads the block and checks the signature with the
  framework's own Bouncy Castle (CMS), streaming the package. The framework's body still finds the footer, compares the
  key with the trusted certificates and reports progress. As in libcore, an expired certificate passes, and one whose key
  usage excludes signing does not. Bouncy Castle throws unchecked for a signature value the provider cannot read and for a
  malformed signer, which it parses late: they become the SignatureException and IOException of a device, and what the
  app's progress listener throws passes through. `RecoverySystemTest`: blocks made with OpenSSL, RSA without signed
  attributes and EC with; a changed package, a changed signature and an untrusted certificate are SignatureExceptions.
- `CalendarDataUtility`, `LanguageTag`: `libcore.icu.LocaleData`, and through it `SimpleDateFormatData` and
  `DecimalFormatData`. Hidden API, which older code reads by reflection for month names or the first day of the week.
- `CompoundEnumeration` (gone since JDK 9): `getResources` of a `BaseDexClassLoader` with shared libraries
  (`DexLoadingTest.resourcesOfSharedLibrariesAreListed`).
- Members libcore added to public JDK classes (`JDK_MEMBERS`, static methods of `JdkInternals`), which threw
  NoSuchMethodError, mostly out of public API (`LibcoreMembersTest`):
  - `InetAddress.getAllByNameOnNet`, `getByNameOnNet`: `Network.getAllByName` and `getByName`, now the JDK's lookup,
    and so `NetResolver`'s. `parseNumericAddress`: `VpnService.Builder`'s methods that take addresses as text.
    It parses with `InetAddresses`, whose Robolectric shadow looked names up (`isNumericAddress("localhost")` was true, a
    host name sent a DNS query); `ShadowSimInetAddressUtils` lets through only addresses written out, as a device.
  - `DatagramSocket.getFileDescriptor$`: `TrafficStats.untagDatagramSocket`, `VpnService.protect` (false). The JDK does
    not give the descriptor out, so it is one that is no open file, and `ParcelFileDescriptor.fromDatagramSocket` throws.
  - `ByteBuffer.setAccessible` does nothing: a MediaCodec buffer the app has given back stays usable. `System.logI`,
    `logW` go to logcat.
  - `DateFormat.is24Hour`, a field, is read from `Settings.System.TIME_12_24`, from which ActivityThread sets it on a
    device (`SimpleDateFormatData.getTimeFormat`).
- `ShadowSimICU`: `ICU.getBestDateTimePattern`, which those time patterns come from. Robolectric's shadow answers four
  skeletons in US English and gives any other back as it is ("Hm" for "HH:mm"); ICU's own generator answers now.
  `LocaleDataTest` compares names, weeks, date patterns and number symbols with `android.icu` for 19 locales (right to
  left, Persian, Buddhist and Japanese calendars, other digits, `-u-fw-` and `-u-nu-`), and a few with CLDR's values.

`JDK_LEFT` names every other reference, class and target, with the reason it stays. **`build.sh` fails** for a reference
to an internal class, or to a member the JDK's class does not have or keeps to itself, that is in none of the tables, for
a stand-in without the member called, and for a reason no longer needed, so a framework upgrade cannot bring one in
unseen. The stamp covers `JdkInternals`, so an edit there is checked too. ART's own methods of `java.io.FileDescriptor`
get no stand-in: their callers are shadowed (above, who owns a number), or never run. Their rows in `JDK_LEFT` name the
same classes as `checkDescriptorCalls` in the stub census, which verifies that each such shadow is there. Left out: the system server's classes
(com.android.server), and the constructor without arguments the instrumentor adds. The internal classes by hand (the
`sun.misc.Unsafe` rows are fine, `jdk.unsupported` exports it; the `java.*` classes are the JDK's own copies here):

    jdeps --multi-release 21 --ignore-missing-deps -verbose:class -e '^(jdk\.internal|sun)\..*' \
      work/lib/android-all-instrumented-*.jar

Not done: `PackageManager.getVerifiedSigningInfo` still throws IllegalAccessError (the APK verifier maps the file into a
`java.nio.DirectByteBuffer`), and `libcore.icu.TimeZoneNames` UnsatisfiedLinkError, for a native method there is none of;
reflection into the JDK's internals is not seen; nothing was compared with a device.

## Services Robolectric lacks

The device-difference probe (docs/conformance.md) found 16 system services `getSystemService` gave null for, and getters
that threw because a proxy without a service answered null for an object or a list. An app's `getSystemService(X)!!` or the
first call on the manager then crashed. The answers below were compared with an API 37 emulator.

- `SimServices` has the binders: `LazyBinderServices.onMiss` asks it on a service's first lookup, so nothing is built at
  launch. Each extends the AIDL interface's `Default` and answers what a phone with nothing of that kind answers: game
  (mode, configuration), domain_verification (the web links the manifest declares), midi (no devices), people (conversation
  statuses), lights (none), hardware_properties, security_state (patch levels, kernel), serial (no ports), blob_store,
  sdk_sandbox (no sandbox to load into: the documented load error), device_lock, pcc_sandbox, file, uri_grants,
  media_communication. `reset()` drops them between tests.
- `SimBlobStore` is a working blob store: sessions, the digest check on commit, leases and their quota. Blobs are temporary
  files that live as long as the process and are not shared between instances.
- `ServiceAnswers` holds the shadows for managers whose answer is not a binder's: performance hints (sessions are accepted
  and their reports dropped), PackageInstaller's staged sessions, GnssCapabilities, the managed subscriptions policy, contact
  keys (the permission check, then nothing stored) and AutofillManager's user data and field classification (no service:
  empty). Values a test sets win. `VolumeKeys` answers `getSession2Tokens`.
- `SystemFeatures` lists `android.software.midi` and `android.software.device_lock` for handhelds, as the emulator does.
- Left null: `app_search` (the platform's document index is not simulated; a service that failed every session would be no
  better) and `app_function`, which is indexed by it.
- Not done: the app's own MidiDeviceService and MediaSession2 sessions are not listed; `createHintSession` accepts another
  process's thread ids (a device gives null); security_state has no WebView or module keys; conversation statuses end with
  the process.
- `SystemServiceManagersTest` and `ServiceAnswersTest` in the test app's suite state the behaviour; the latter's
  `theHeadroomFollowsTheThermalStatus` needs apksim's `thermal` command and is skipped on a device.
- Additional device-probe shadows: `LocalSockets.ShadowSimOs` / `ShadowSimParcelFileDescriptor` / `ShadowSimLinux`
  implement real fd `lseek`, `ftruncate`, `fsync`, `fdatasync`, `read`/`write`/`pread`/`pwrite` (`OsLinuxFdTest`), and who
  owns a descriptor (`DescriptorOwnershipTest`; "ART's own methods of `java.io.FileDescriptor`" above);
  `ShadowSimInputMethodManager` lists a default `en_US` system keyboard subtype and focused-window `isActive`
  (`InputMethodManagerTest`); `ShadowSimInputManagerGlobal` exposes a virtual keyboard (`-1`) and touchscreen (`1`)
  with display motion ranges matching `Host` touch `MotionEvent` device IDs (`InputDeviceTest`); and
  `ShadowSimTelephony` (`TelephonyManager`, `TelecomManager`), `ShadowAnnouncedSmsManager.getSubscriptionId`, and a
  sticky `SIM_STATE_CHANGED = ABSENT` broadcast in `SystemBroadcasts` return consistent no-SIM answers
  (`NoSimTelephonyTest`).
