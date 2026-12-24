# Native code: the ELF loader, the bionic shim, the window

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Code notes
- `ElfLoader`, `Natives`: load the APK's arm64 `.so` files through `native/`.
- `ApplicationInfo.nativeLibraryDir` (and `nativeLibraryRootDir`) is the folder the libraries are extracted to
  (`ShadowSimPackageParser` for the launch's own APK, `ElfLoader.libraryDir`), extracted when the package is parsed,
  before the Application exists. Robolectric left it null: SoLoader (React Native) makes a `File` of it in
  `Application.onCreate` and threw a NullPointerException. A device leaves it empty when the APK keeps its libraries
  uncompressed; a full folder only lets SoLoader find them by path, and its `System.load(path)` of one reaches `ElfLoader` by
  file name. The cache folder is named for the APK's contents (`ApkCache.key`), so `lib/.extracted`, written once every
  library is out, makes a later launch one stat (extracting cost the test app's cold launch 2-4 ms on the main thread);
  a library missing from a marked folder is extracted again, once a process. `System.mapLibraryName` in app code is
  `Natives.mapLibraryName`, `libNAME.so` as on Android (the JDK's gives `libNAME.dylib`; SoLoader looked for that).
- **Where an import is looked up** (`import_scope`, `resolve` in `elfloader.c`): as bionic does it, in the global group (the libraries
  loaded so far that were linked with `-z global`, DF_1_GLOBAL, the oldest first; for a plugin's library the app's too, as bionic's `create_namespace` gives
  a new namespace its parent's `get_shared_group`), then in the local group of the library whose load brought this one (it and its DT_NEEDED
  libraries, theirs and so on, breadth first; its own group when the app loads it itself), then in the shim. A load ends at the loader's own libraries, as at a
  namespace's: one of the app's that a plugin's library needs is looked up for as if the app had loaded it, and gets nothing of the plugin's.
  Before, the newest definition in any loaded library won: a Swift library asks for jemalloc's `sdallocx` with a weak
  import, React Native's `libreactnative.so`, which it does not need, has a variable of that name, and the call jumped into its .bss (SIGBUS).
  So a weak import that the group and the shim lack is NULL, as in bionic. Bionic refuses a library with any other such import; here it
  is still bound to what the app's other libraries have by that name (a variable too, when nothing says it is called), and else to a stub. What the library calls
  (its `R_JUMP_SLOT`s, `note_calls`) is never bound to a variable, and neither is its address, which is how it asks whether to call. Bionic's lookup
  does not ask for a symbol's type (`is_symbol_global_and_defined`), so there both are bound and the call jumps into the data. The same for an import whose type is a function's, which the linker writes when it saw the definition. This is all that is promised: a library that
  only takes the address, to call through a pointer, of a name its linker did not see (`NOTYPE`) can still get a variable's, as in bionic. The file has the same relocation
  and symbol for a weak variable, which has to be found. **The rule about calls, and not the lookup order, is what fixed the app that showed this**: its `libappmodules.so` needs both
  libraries, so the variable is in the group, and with bionic's order alone the app still crashed. The rule is a difference from bionic on purpose.
  What is said of bionic here was read in its linker's source, not run on a device. Different from it: a reference to a symbol the library itself defines is always its own (bionic lets the group's earlier
  libraries take it), the system's libraries come after the whole group and not at their place in it, libraries of the group that load later than this one are
  not seen (loading is one by one; bionic maps them all first), nor are those that only such a one needs, even when the app has loaded them before (R needs A and B, B needs P,
  P is loaded: while A is relocated B is not there to lead to P, so A's weak import of P's is NULL), a plugin's library also finds
  the app's `-z global` libraries that were loaded after its loader's first (bionic copies the group when it makes the namespace) but not those the app opened with `dlopen(RTLD_GLOBAL)` (`get_shared_group` gives a
  loader's namespace these too, so a plugin's weak import of a symbol of one is NULL here and found on a device), and `dlsym(RTLD_DEFAULT)` still searches every
  library. `scopefixture.c` / `NativeLoaderTest.importsAreLookedUpInWhatTheLibraryNeeds`, `aLoadsLibrariesFindEachOther`,
  `aStrongImportFallsBackToTheAppsOtherLibraries`, `aCallIsNeverBoundToAVariable`, `anAddressAloneMayBeAVariables`,
  `DexLoadingTest.anAppsLibraryAPluginNeedsIsNotGivenThePlugins`, `aPluginsLibraryFindsTheAppsGlobalGroup`.
- **Libraries of a loader the app made** (a `DexClassLoader`'s library path, "Code loaded at run time" in
  translator-and-caches.md): each such loader has a number (`ElfLoader.SPACES`, `Module.space`; 0 is the app's own), as
  Android's linker keeps a namespace for each. Its libraries are told apart by file and not by name, so a plugin may
  have a `libfoo.so` beside the app's; what one needs (`DT_NEEDED`, `dlopen` by name) is its loader's first
  and then the app's (`needed_by`), and so is what its `dlsym` finds (`elf_find_visible`). Its imports are looked up as the item above says: the app's libraries outside its group answer only when
  they are of the global group, or last, for an import that is not weak. Nothing of a plugin's answers for the app. Its classes'
  natives are bound in that loader, and `FindClass` in its `JNI_OnLoad` asks that loader (next item).
  A file one living loader has open is refused to another with ART's words, "Shared library … already opened by
  ClassLoader …". A library inside an archive (`plugin.apk!/lib/ABI/libfoo.so`) must be stored, as on a device, and is
  copied with its neighbours to the process's scratch folder. Nothing is unloaded. Checked by `DexLoadingTest` on
  `pluginfixture.c`.
- **`FindClass` and `NewObjectArray` are ART's, not HotSpot's** (`jniclasses.h`, in both bridges): HotSpot's initialize
  the class, ART's leave it as it is. `FindClass` (`s_find_class`, `ElfLoader.findFromNative`) asks the loader of the
  class whose native method calls. In `JNI_OnLoad` that is the library's loader, but for a native method `JNI_OnLoad`
  reaches through Java, which gets its own class's; a thread the library attached, with no Java method running, gets the
  app's (a device's system loader finds only the framework there). `java/...` names and callers of the boot loader
  (nearly all of the JDK's natives, whose libraries share the JNI table) get HotSpot's `FindClass`. So does a name
  `findFromNative` does not find, which leaves HotSpot's NoClassDefFoundError where ART leaves the loader's
  ClassNotFoundException; should HotSpot find it after all, it initializes it. `NewObjectArray` is `Array.newInstance`.
  Why (issue 1131): React Native's merged library registers each part's natives in a native method
  (`OpenSourceMergedSoMapping`), called in `NativeArray`'s or `NativeMap`'s initializer under `staticInit`'s lock. Two
  threads in the two initializers waited for each other; or the lookup of `ReadableNativeMap` initialized it inside
  `NativeMap`'s initializer, and another thread could then make a `WritableNativeMap`, whose natives were not registered
  yet (`UnsatisfiedLinkError: initHybrid`). PR 1109 had fixed the lookups in `JNI_OnLoad` only.
  Cost, in a loop in a native method on an M-series Mac (JDK 24, C1 only as apps run, medians of 21 interleaved rounds):
  `FindClass` of a loaded class 0.12 -> 1.1 us, on an attached thread 0.11 -> 2.0, a missing one 4.1 -> 8.8, about 6
  before the JIT has compiled it; `NewObjectArray` of four 0.07 -> 0.18.
  Not done: HotSpot's `FromReflectedMethod` and `FromReflectedField` initialize the class too, and ART's do not; the IDs
  would have to be looked for by name and signature in what JVMTI lists for the class. Checked by `NativeLoaderTest.findClassFromANativeMethodDoesNotInitialize`,
  `aNativeMethodsArrayDoesNotInitializeItsClass`, `findClassDoesNotWaitForAnotherThreadsInitializer` and
  `aSubclassIsNotUsableWhileItsBaseRegistersItsNatives` (`onloadfixture.c`), and `DexLoadingTest`'s
  `aLoadersLibraryPathIsLookedIn` and `aNativeMethodCalledByJniOnLoadFindsItsOwnLoadersClasses` (`pluginfixture.c`).
- `System.load(path)` from the app's own code loads the file there when it is a library of this machine's and not one of
  the extracted ones; anything else is looked up in the APK by its file name, as all paths were before.
- `JNI_OnLoad` runs at a library's first `System.load`/`loadLibrary`, even when it is already in the process as another
  library's DT_NEEDED (`Module.jni_onload_done`), as ART keeps its own list of libraries loaded from Java. Before it
  ran only for a library not loaded yet: libfbjni, which React Native's libreactnative needs and `HybridData` then loads,
  never registered its natives (`UnsatisfiedLinkError: NativeRunnable.run()` on the JS thread). `onloadfixture.c` /
  `NativeLoaderTest.jniOnLoadRunsForALibraryFirstLoadedAsADependency`; the parent library there has a `JNI_OnLoad` of its
  own, or its load would run the child's (next item) and the test would prove nothing.
- **Whose `JNI_OnLoad`** (issue 1135): the library's own, else the first one among its DT_NEEDED libraries, breadth first
  (`elf_find_in_group`). ART's `JavaVMExt::LoadNativeLibrary` calls `dlsym(handle, "JNI_OnLoad")` once for each library
  on that list, and bionic's `dlsym` with a handle walks the library and then its dependencies (`dlsym_handle_lookup_impl`,
  `walk_dependencies_tree`; the system's libraries are in another namespace and are skipped, and are not modules here). So
  a dependency's can run several times: for each library without one that Java loads, and for the dependency itself.
  apksim looked in the opened library alone, so a Swift app made with Skip never got its bridge: its Java loads
  `libHowdySkip.so`, which has none, and `libSkipBridge.so` under it has. `onloaddepsfixture.c` /
  `NativeLoaderTest.jniOnLoadOfADependencyRunsForALibraryWithout` counts them. `JNI_OnUnload` is looked for the same way on a
  device, when a class loader was collected; nothing is unloaded here, so it never runs. HowdySkip 1.8.13 (Skip's public sample app) ended with
  SIGTRAP as it loaded; with this and `<fts.h>` (below) it runs on a Mac: its three tabs, editing an item, saving to a file and reading it back after `restart`. Its libraries still
  lack `AChoreographer_*`, `pthread_mutex_timedlock`, `sigsuspend`, `clone`, `execvpe` and `posix_spawnattr_setflags`, none of which was called. Not done: ART's list is by path
  as it was given, apksim's by file, so two spellings of one path run it once here and twice there; and what
  `JNI_OnLoad` returns is not read (ART throws UnsatisfiedLinkError for `JNI_ERR` or an unknown version).
- `dlsym(RTLD_NEXT, name)` (bionic's handle -1) finds the next definition after the calling library, never its own
  (issue 875): `s_dlsym` takes the caller from its return address and `elf_find_next` searches the libraries loaded
  after it (ahead of it in the newest-first `modules` list; the nearest wins), then its local group past it (its
  DT_NEEDED libraries and theirs, breadth first, from `Module.dynamic`), then the shim and the host. Bionic does the
  same: the RTLD_GLOBAL libraries after the caller, then the caller's local group after it. A library that needs the
  caller (directly or not) is skipped in the first part: bionic creates a library ahead of its dependencies, so it is
  never "after" them, and a chain of interposers (A needs B needs C, each forwarding) would otherwise go from B back to
  A forever. The search holds `load_lock` (a module is published before it is relocated, and one that fails to load is
  freed), and a local group is cut at 256 libraries (a symbol only its tail defines goes to the shim). Before, RTLD_NEXT was
  RTLD_DEFAULT, so an interposer (a library defining `__cxa_throw` or `malloc` that forwards to the real one) got its
  own function back and recursed until the stack overflowed. What is not done: apksim has no RTLD_LOCAL, so a library
  loaded after the caller is searched even when it was not opened RTLD_GLOBAL (a device skips it); the local group
  starts at the caller, not at the library that was opened (a device also searches the caller's siblings after it);
  a library loaded before the caller that it does not need is skipped (as on a device, where it is RTLD_LOCAL).
  `onloadfixture.c` (the parent forwards to the child's definition, to the grandchild's, and to the first of two
  libraries it opens RTLD_GLOBAL afterwards, ahead of the child's; and a parent-child-grandchild chain of interposers,
  123, which looped before the parent was skipped) and `loaderfixture.c`'s `getpagesize` (forwards to
  the C library's) / `NativeLoaderTest.rtldNextSkipsTheCallersOwnDefinition`: the first answered -1 (its own
  definition) before, 107 after.
- On arm64 the loader gives the module a read-only page just after its image (after any moved data). Each
  `mrs xN, tpidr_el0` becomes an `adrp` of that page, with a process-wide random stack guard at +0x28. The Mac used
  Darwin's TPIDRRO_EL0, whose slot read zero here and belongs to the host. Like arm64 Linux, the Mac now returns
  TLSDESC offsets relative to the module page and saves all SIMD registers in the resolver. TLS variables themselves
  still use a pthread key per module. Other bionic slots and using the raw thread pointer as an identity are unsupported,
  but in a library that makes its own system calls (the section below).
  `NativeLoaderTest.stackGuardIsStableOnEveryThread` also checks for a zero guard. A failed check in an APK still
  aborts, with the calling library and offset on the Mac. `__memchr_chk` (both hosts, checked by `bionicExtras`)
  checks the buffer size before calling memchr. Issue 866: a local arm64 harness loading React Native 0.87.1, Hermes
  and Quick MD5 3.0.9 returned the right digest for `abc` before and after, with the missing import warnings gone
  after. The reported app's abort was not reproduced.
- Issue 848: writable LOADs are copied into anonymous pages even when the file offset is unaligned. A synthetic
  library with the three reported LOADs, RELATIVE relocations and a table at 0x785d8c0 passed 30,000 indexed
  reads and the .bss check locally. `NativeLoaderTest.relocatedStringsOnNativeThread` covers a smaller table after
  RELRO and a multi-page .bss. No segment mapping change. For a SIGBUS, compare the instruction and fault addresses
  in the launcher summary (host.md).
- `__fwrite_chk` (FORTIFY's fwrite, React Native's glog): `fwrite`, aborting as bionic does when the write would read
  past the caller's buffer. Was a stub returning 0.
- Exported `Java_*` functions are registered by `ElfLoader.bindJavaSymbols` (JNI's by-name lookup cannot see ELF
  symbols), walking the loaded library's transitive `DT_NEEDED` local group (`elf_local_group` / `nativeLocalGroup`)
  in reverse breadth-first order before `JNI_OnLoad` (`nativeOnLoad`) runs, so the loaded library's exports win over
  its dependencies' and explicit `RegisterNatives` in `JNI_OnLoad` still wins over `Java_*`, matching ART's
  `FindNativeMethod` (which calls bionic `dlsym(handle)` on each library loaded in the class loader; React Native's
  `libappmodules.so` links codegen `.so` libraries via `DT_NEEDED` whose `Java_*` methods are called without an
  explicit `System.loadLibrary`). Bound module handles are tracked per `ClassLoader` (`ElfLoader.BOUND`) so a later
  load of a dependent library skips already-bound dependencies, avoiding repeated reflection and keeping
  `RegisterNatives` bindings from an earlier `JNI_OnLoad` intact. `dlsym(handle, name)` in `bionic_common.c` likewise
  searches `handle`'s local group (`elf_find_in_group`) before falling back to `elf_find_visible`. `depjavafixture.c` /
  `NativeLoaderTest.javaSymbolsInDtNeededDependenciesAreBound`, `rebindingDependencyDoesNotOverwriteRegisterNatives`,
  and `pluginfixture.c` / `DexLoadingTest` check direct and transitive `DT_NEEDED` `Java_*` exports, precedence,
  `RegisterNatives` preservation, `dlsym(handle)` against a newer conflicting global library, and plugin class loaders. An overload's long name (`Java_cls_method__SIG`) is matched by mangling each native method's argument
  descriptor as JNI does: `/` `_`, `_` `_1`, `;` `_2`, `[` `_3`, and every other character but ASCII letters and
  digits `_0xxxx` (lowercase hex). Before, only the first four were escaped, so an overload whose signature named a
  nested class (`Outer$Inner`, `_00024` in the symbol) or any other such character was never bound
  (UnsatisfiedLinkError at its first call; issue 813). `loaderfixture.c` `overloaded` /
  `NativeLoaderTest.overloadedNativesWithANestedClassInTheSignatureAreBound`. JNI's own table is HotSpot's apart from the
  varargs slots, RegisterNatives (`jnibridge.c`), FindClass and NewObjectArray (`jniclasses.h`), so
  `IsAssignableFrom(clazz1, clazz2)` is HotSpot's, and right: "can clazz1 be cast to clazz2", as ART's `c2->IsAssignableFrom(c1)` (issue 812 read it the other way round);
  `loaderfixture.c` `assignable` / `NativeLoaderTest.isAssignableFromFollowsTheJniSpec` pins it.
- On the Mac every registered ELF method enters through `jnibridge.c`'s `jt_common`, including those with all
  arguments in registers (a direct call without a spill). This gives a tail branch to a JNI varargs slot a known
  return address, `jt_return`. Checking only for an address in the ELF arena missed these calls: clang had already
  restored HotSpot's return address, and HotSpot read the stack as a jobject instead of the argument register
  (issue 814, SIGBUS in VtableBlob). The 16,384 entry stubs are shared by target and stack layout across repeated
  registrations. As before, signatures with more than 48 stack arguments bypass adaptation. All three JNI forms of `CallObjectMethod` and of
  `CallNonvirtualObjectMethod` (issue 1097) for `ClassLoader.loadClass(String)` and `loadClass(String, boolean)` go
  through `jninames.h` to `JniNames`: slash-separated names and array descriptors for any loader, without initializing
  the class (translator-and-caches.md "Class names with slashes"). A call that is not virtual runs ClassLoader's own
  method and skips the loader's override, as in JNI. Any other name keeps HotSpot's call, but for the virtual
  `loadClass(String)`, which is always `JniNames.load`'s. `jnibridge_linux.c` includes the same file and puts it in
  those six slots of HotSpot's JNI table (libwebrtc asks for `[I` before it calls
  any Java `VideoEncoder`, and aborts without it); the A forms take the arguments from the jvalues, the second only for the overload that has one.
  An ARM64 split APK failed before its first frame when this path sent a slashed class name to HotSpot.
  `NativeLoaderTest.tailCallFromNativeToClassLoader` (the arm64
  fixture ends in `br x4`) and `nativeEntryRebuildsStackArguments` cover both entry paths.
- Stack overflows in ELF code (issue 876; Mac only). ELF code called from Java runs on the calling thread's own stack,
  not one apksim maps: a Java thread's (2 MB, the launcher's `-Xss2m`, unless the app's `Thread` asked for another
  size; HotSpot keeps its lowest 48 KB unreadable as its red, yellow and reserved zones), or for a thread the library
  starts itself with `pthread_create`, the size it asks for (1 MB by default, as bionic's). Code that ran past the guard
  faulted with its stack pointer inside it, the kernel had no room for the signal frame of HotSpot's handler, and the
  process ended with SIGILL (132), no report and no `[apksim] exit` line (macOS's crash report: "Could not determine
  thread index for stack guard region"). Now `jt_common` gives a thread an alternate signal stack (256 KB with an
  unreadable page below, freed by a TSD destructor at the thread's exit) on its first call into ELF code (a check of a
  thread-local flag through Darwin's TLV getter, which keeps every register but x0, x16 and x17; no change measured in
  `bench.py --warm`), `nativeLoad` does so for the thread running initializers and `JNI_OnLoad`, and `bionic.c`'s
  `thread_start` for threads ELF code starts; HotSpot's SIGSEGV and SIGBUS handlers get `SA_ONSTACK` (a thread without
  an alternate stack still takes them on its own). HotSpot then does what it does for a JNI library anywhere: the
  yellow zone lets native code go on, the red zone is a fatal error (stdout: "An irrecoverable stack overflow has
  occurred") with its report, and `--crash-summary` (and `Crash.hsErrReason`) word it `native crash: stack overflow
  (SIGBUS) in lib/arm64-v8a/NAME.so+0xOFFSET` when the fault is within 64 KB of the report's `sp` and in the guard
  pages at the low end of its `Stack: [LOW,HIGH]` (below LOW + 128 KB, above LOW - 64 KB). `scripts/native-overflow-check.sh`
  (ci.yml's `mac-native`)
  runs `NativeLoaderTest.nativeStackOverflowIsReported` (`-e nativeStackOverflow java|native`, skipped otherwise:
  `loaderfixture.c` `overflowStack` recurses with 4 KB frames) on a Java thread and on a library thread; both ended 132
  before. Not covered: a thread apksim's own native code starts and runs ELF callbacks on (they take no alternate
  stack), and Linux (no trampolines there; not changed or checked).
- `ioctl` (Mac only; Linux has glibc's) translates Linux request numbers: FIONBIO, FIONREAD, FIOASYNC, and FIOCLEX/
  FIONCLEX as `fcntl(F_SETFD)` without reading the third argument, which those two do not take (libuv's `uv__cloexec`
  leaves a stale value there: issue 829, a SIGSEGV in `net_ioctl`, which copied an interface name from it before even
  looking at the request). `net_ioctl` handles only SIOCGIFFLAGS, SIOCGIFINDEX and SIOCGIFMTU and answers ENOTTY for
  anything else without touching the argument. `syscall(SYS_ioctl)` goes the same way. `loaderfixture.c` `ioctl` /
  `NativeLoaderTest.ioctlCloexecIgnoresItsThirdArgument`.
- Bionic-only names a large libuv-based library imports (issue 829; Mac and Linux): `__fgets_chk`, `__fread_chk`,
  `__memchr_chk`, `__pread_chk`, `__pwrite_chk`, `__readlink_chk` and `__strncpy_chk2`, which abort as bionic does
  when the call would go past the compiler's buffer size and otherwise make the call (glibc's own `__fgets_chk` and
  `__fread_chk` take their arguments in another order, so Linux must not find them by name); `__assert2` (assert: logs
  bionic's `F/libc: file:line: function: assertion "x" failed`, then aborts); `__get_h_errno` (the host's h_errno:
  macOS's global, glibc's per-thread one); libandroid's `ATrace_beginSection`, `endSection`, `isEnabled` (false),
  `begin`/`endAsyncSection` and `setCounter` as no-ops. `loaderfixture.c` `bionicExtras` /
  `NativeLoaderTest.bionicFortifyHErrnoAndATraceWork`.
- `simwindow.m`: Cocoa window and IOSurface present, input queue, Cmd+V paste, `wshot` self-capture.
- `threadqos.c`: the main, drawing and VM threads' priority, with a window or headless (`ThreadQos`, launch.md
  "Launches on a busy machine").
- `hwuipatch.c`: methods of the HWUI that Robolectric ships, replaced in their vtables (`HwuiPatch`, rendering.md
  "What HWUI's CPU pipeline drew again").
- `elfloader.c`, `bionic*.c`, `jnibridge.c`: the Android ELF loader, bionic→libSystem shim, and a JNI table wrapper
  for the AAPCS-vs-Apple varargs difference (chosen by caller address).
- `bionic.c` also has `timerfd_create`/`timerfd_settime` (Mac only, Linux has glibc's: a pipe fed by a thread per
  timer, freed when ELF code calls `close` on it (`net_close`; not `dup2` over it); expirations are added up and written as one 8-byte count while the pipe
  is empty (asked again once the thread is not between taking the old count back and sending the sum: a read at the
  moment of an expiry said EAGAIN with ten counts pending, 5 of 75 runs of `NativeLoaderTest.timerfdCountsLikeLinux`
  before, none of 100 after; only for an fd marked as a timer, so other fds' EAGAINs take no lock), and `timerfd_settime` clears a count not yet read; no `timerfd_gettime`, no epoll) and a SIGABRT handler
  that logs `[apksim] exit 134: native abort: MESSAGE` (the message from `android_set_abort_message`, a C++ uncaught
  exception's text): before, a native abort ended the process with nothing after the library's own line (issue 477).
  Mac only (Linux has no such line yet). It replaces the JVM's own SIGABRT disposition, so a JVM-internal abort prints it too.
- Unnamed POSIX semaphores (issue 848): `sem_init`, `sem_destroy`, `sem_post`, `sem_wait`, `sem_trywait`,
  `sem_timedwait` (a CLOCK_REALTIME deadline), `sem_timedwait_monotonic_np`, `sem_clockwait` (realtime or monotonic)
  and `sem_getvalue`. Bionic's `sem_t` is 16 bytes and only int-aligned, so it holds a pointer (`shell_of`, as for
  mutexes) to state made by `sem_init`, or with a count of 0 at first use for one left all zeros, and freed by
  `sem_destroy`. On the Mac that state is an atomic count (minus the waiters when below zero) and a Mach semaphore
  that a post wakes a waiter through, with no lock, so `sem_post` stays async-signal-safe as POSIX requires (a
  mutex would deadlock a handler that posts while its thread holds it); a timed-out waiter gives back its advance
  count unless a post already claimed it. macOS's `sem_init` answers -1
  ENOSYS, and `bionic_lookup` fell through to it, so a library that takes `sem_init` as infallible (as it is on
  Android) had every `sem_wait` return at once. The reported app handed a pointer to a request on its stack to an
  event-loop thread and waited on a semaphore; the other thread read the request after the caller had returned and
  used a garbage id as an index (SIGSEGV). Timed waits are relative waits measured on the deadline's clock, an
  available count is taken even past the deadline, an invalid deadline is EINVAL only when the call would block, a
  post past bionic's SEM_VALUE_MAX (0x3fffffff) is EOVERFLOW, as bionic. No wait returns EINTR: bionic does when a
  signal handler interrupts one (apps targeting API 24 and up), so callers already retry; the shim retries a Mach
  wait a signal aborted.
  On Linux the state is a glibc `sem_t` (whose 64-bit atomic would fault at 4 mod 8 on arm64, as condition variables
  did); the shim checks bionic's SEM_VALUE_MAX before `sem_post` (glibc allows INT_MAX) and tries the count before a
  timed wait (glibc checks the deadline first). Named semaphores fail as bionic's: `sem_open` NULL with ENOSYS, `sem_close` EINVAL, `sem_unlink` ENOENT
  (macOS's and glibc's would hand back a `sem_t` the calls above cannot take). Not done: process-shared semaphores
  across processes (`pshared` is ignored; there is one process). `loaderfixture.c` `sem` /
  `NativeLoaderTest.semaphoresBlockUntilPostedAtFourModEight`, which fails before the fix with `sem_init failed: errno 38`.
- `setpriority` answers 0 and changes nothing on the Mac: macOS refuses a Linux tid with ESRCH, and Flutter's engine logs a
  failure for each thread it sets a priority on. On Linux it is the kernel's, but a raise a container's process may not make (EACCES, EPERM), which
  Android lets an app do, is 0 and changes nothing too. `loaderfixture.c` `priority` / `NativeLoaderTest.setpriorityOnOwnThreadsSucceeds`.
- `madvise(MADV_DONTNEED)` on Linux leaves the pages alone that hold bytes of a loaded library's file: on a device they come from the file again, here they
  are an anonymous copy (`load_segment`), which the kernel would leave zeroed. Dart's debug VM does it to the snapshot in `libflutter.so`'s data once it
  has read it, so every Flutter debug build aborted as it started. A library's `.bss` past those pages is zeroed, as on a device (an allocator with a static
  arena counts on it). Not as on a device: `.data` the library has written to keeps what was written. macOS keeps the contents of any memory, `.bss` and
  the heap too. `loaderfixture.c` `dontNeed`, `dontNeedZeroes` / `NativeLoaderTest.aLibrarysConstantsOutlastMadvise`, `aLibrarysUninitialisedDataIsZeroAfterMadvise`.
- `bionic_events.c` (Mac only; Linux has glibc's), what Dart's event handler (every Flutter app aborted at `pipe2`,
  `eventhandler_linux.cc: Pipe creation failed`) and Rust's mio need: `pipe2` (O_CLOEXEC, O_NONBLOCK; other flags
  EINVAL); `eventfd` (EFD_SEMAPHORE, EFD_NONBLOCK, EFD_CLOEXEC), a counter kept here behind one end of a socket pair
  that is sent a byte at every write adding to it (an edge for edge-triggered epoll each time, as on Linux: mio's
  waker writes without reading) and drained when it goes back to zero, so poll, epoll and ALooper see it readable
  exactly while it is not, and always writable (a pipe's read end never polls writable); ELF code's `read`, `write`, `__read_chk` and `__write_chk` check
  a byte per fd (`efd_mark`) and, for an eventfd, read or add to the counter (8 bytes or EINVAL, 2^64-1 EINVAL,
  overflow EAGAIN or a wait); `epoll_create`/`create1`/`ctl`/`wait`/`pwait` on a kqueue: EVFILT_READ for EPOLLIN or a
  socket's EPOLLRDHUP (EPOLLRDHUP alone: NOTE_LOWAT at INT32_MAX, so only end of stream fires; events no filter
  stands for, such as 0, are taken and report nothing), EVFILT_WRITE for
  EPOLLOUT, udata the caller's epoll_data; EPOLLET is EV_CLEAR, EPOLLONESHOT EV_DISPATCH (the fd's other knote is
  disabled once one fires, until EPOLL_CTL_MOD); the two filters' results for one fd merged into one event, at most
  `maxevents` knotes read per wait so no edge-triggered event is dropped; a pipe with no writer is EPOLLHUP, with no
  reader EPOLLERR, a socket's end of stream EPOLLIN | EPOLLRDHUP; EEXIST, ENOENT, EBADF, EINVAL (the epoll fd itself)
  and EPERM (regular files and folders) as Linux. `net_close` (every close of ELF code) frees an eventfd or epoll
  instance and forgets a closed fd in every instance, and so does `dup2` or `dup3` over one. A descriptor below 0 is in no table:
  Flutter's file code closes AT_FDCWD (-100) as it starts, which wrote a zero byte 796 bytes before each instance's table of
  watched descriptors, in whatever the heap had there (LocalSend: 5 of 43 launches ended in a SIGSEGV, in three different
  libraries; 0 of 55 since. Guard Malloc, `DYLD_INSERT_LIBRARIES=/usr/lib/libgmalloc.dylib`, stops at the write itself). The zero byte is the 5th of an 8-byte word, so a pointer
  that lay there lost bits 32 to 39: the rare crashes at GPU start-up at addresses with their upper half gone. 340 launches of the Flutter fixture's release
  build, with the check and without it by turns, three at a time: 0 of 170 failed with it (under 1.8% at 95%); 7 of 170 without (p = 0.007), and in 6 of the 7
  the fault address was the very word the write had changed, that byte cleared (in CoreFoundation five times, once in the JVM's class dictionary); the
  seventh had a class name cut short. The debug build, with the check: 0 of 300 (under 1.0%).
  A duplicate of an epoll descriptor (`dup`, `dup2`, `dup3`, `fcntl` F_DUPFD) is the same instance (`events_duplicated`): Rust's tokio
  registers through one, and its runtime could not be made. Not done: an eventfd or watched fd `dup`ed (the copy is a plain
  socket, and epoll does not follow it), EPOLLPRI, EPOLLEXCLUSIVE and EPOLLWAKEUP (ignored), the signal mask of
  `epoll_pwait` (not looked at, as `ppoll`'s), EPOLLHUP for an fd registered without EPOLLIN. `loaderfixture.c` `pipe2`,
  `eventfd`, `epoll`, `closebadfd` / `NativeLoaderTest.pipe2TakesLinuxFlags`, `eventfdCountsLikeLinux`, `epollLevelEdgeAndOneShot`,
  `closeOfANegativeDescriptorWritesNothing`; `libcfixture.c` `asyncRuntime` / `anAsyncRuntimesPollerAndWakersAreBuilt`.
- `bionic_inotify.c` (Mac only; Linux has glibc's): `inotify_init`/`init1`/`add_watch`/`rm_watch`, which Dart's `Directory.watch` and other file watchers use. The
  fd is one end of a socket pair, as an eventfd's, so poll, epoll, ALooper and FIONREAD see it; the events are Linux's bytes in it, whole ones per `read` (EINVAL for a
  buffer too small). One thread (`apksim-inotify`, started by the first watch) has a kqueue with a knote on each watched folder and each file in it, looks at a folder again when it changed and
  says what came, went and moved (a pair with one cookie, also between two watched folders of an instance; what had the new name is told first, so a log's rotation comes in its order: `gone`), IN_ISDIR, IN_ONESHOT, IN_MASK_ADD, IN_ONLYDIR, and IN_IGNORED at a watch's end. kqueue does not tell of a close: a file that was written to is looked for among this process's
  descriptors until none has it open for writing, and that is IN_CLOSE_WRITE. Four things under load made a file's story wrong now and then, each traced: a file is born a moment before
  its folder lists it, so one that a look just missed seemed older than that look, hence moved in (now the time it was added to the folder, ATTR_CMN_ADDEDTIME, must differ from its birth's);
  NOTE_ATTRIB also comes for a mapped read's access time and for the `com.apple.provenance` macOS gives a new file (IN_ATTRIB needs a new ctime that is not that attribute's); a file is there before
  the `open()` that makes it has a descriptor (an empty new one is asked about 20 ms later); and a write or close can be seen before its knote's event (IN_MODIFY is then said first, once). A file cut shorter has only a changed attribute for kqueue: its size says it was modified. A file whose name does not lead
  to it is looked for by its descriptor (F_GETPATH), not only in the names just read, which a rename meanwhile can leave out. IN_Q_OVERFLOW comes as soon as an event is lost, in the room kept for it, since there may be no later event. *Not done*: IN_OPEN, IN_ACCESS and IN_CLOSE_NOWRITE never come; changes in quick succession can be
  told as one (a file made and deleted between two looks is not told at all; two files that swap names are told as two moves); a `truncate` by path is followed by an IN_CLOSE_WRITE, which Linux does not send; writes to a file by another
  process are closed at once as far as IN_CLOSE_WRITE goes; at most 4,096 watched files and folders in the process have a descriptor (`MAX_FILES`), and past that a file is followed by name only: its writes, closes and changed attributes are not told; so is a symlink or a pipe always, and one moved to another watched folder is an IN_DELETE there and an IN_MOVED_TO here, not a pair; a `dup` of the fd is a plain socket. `inotifyfixture.c` / `InotifyTest`; an earlier version of the same source as a program (`-DMAIN`) passed on a Linux 6.8 kernel, 3 of 3 runs.
- Also for Flutter (Mac only): `__system_property_find` answers NULL for every name, as `__system_property_get`
  answers "" (no property has a value; Linux's shim did so already), and `__system_property_read_callback`/`_read` take
  the NULL (before, the stub's -1 came back as a pointer); `sched_setaffinity` succeeds and changes nothing,
  `sched_getaffinity` gives every CPU, `__sched_cpucount` (CPU_COUNT) counts them, `pthread_getschedparam` gives
  SCHED_OTHER (Linux's 0) at 0; `__openat_2`, `lseek64`, `malloc_usable_size` (`malloc_size`), and `__gnu_strerror_r`
  (Mac and Linux, issue 801: translates Android errno with `a2d_errno` on macOS, unlike host `strerror` fallthrough,
  and falls back to `Unknown error N`).
  `loaderfixture.c` `properties`, `priority`, `libcNames`. What `_FORTIFY_SOURCE` makes of ordinary calls, each with the buffer's size last and an abort past it: `__poll_chk`,
  `__ppoll_chk`, `__pread64_chk`, `__pwrite64_chk`, `__readlinkat_chk`, `__recvfrom_chk`, `__sendto_chk`, `__mempcpy_chk`, `__memrchr_chk`, `__getcwd_chk`, `__umask_chk` (`__stpncpy_chk2` is still missing); and `ppoll`, whose
  wait is rounded up to a whole millisecond and whose signal mask is ignored (Linux: only those glibc lacks). `fortifyfixture.c` / `NativeLoaderTest.fortifiedCallsAreThere`. And `getenv` (Mac and Linux) has
  ANDROID_ROOT, ANDROID_DATA and ANDROID_STORAGE, which init gives every app: Skia opens `$ANDROID_ROOT/fonts/...` with no fallback.
  The fonts themselves and `/proc/self/exe`, which the Dart VM reads as it starts, are storage-and-device.md's.
  `libcfixture.c` `deviceFiles` / `NativeLoaderTest.aDevicesEnvironmentAndSystemFilesAreThere`.
- `assets.c` (Mac and Linux): libandroid's asset calls, through the app's own Java AssetManager
  (`dev.apksim.NativeAssets`), so native code sees the assets the app's Java code sees: `AAssetManager_fromJava` (one
  pointer per Java AssetManager, held by a weak reference so native code does not keep it alive), `AAssetManager_open` (the asset read whole into memory of
  ours, whatever the mode: what a device does for a compressed asset with ACCESS_BUFFER; NULL for a missing asset or a
  folder), `AAsset_getBuffer`, `read`, `seek`/`seek64` (Android's `handleSeek`: before the start or past the end is -1),
  `getLength`/`64`, `getRemainingLength`/`64`, `isAllocated` (always 1), `close`; `AAsset_openFileDescriptor`/`64` a
  dup of the APK's descriptor with the stored asset's start and length (`AssetManager.openFd`), -1 for a compressed one
  as on a device; `AAssetManager_openDir` and `AAssetDir_getNextFileName`/`rewind`/`close` (files only, no subfolders;
  a missing folder is an empty one). Only open, openDir and openFileDescriptor call Java; a thread the JVM never saw is
  attached as a daemon at its first call and detached when it ends. Before, every Flutter app crashed in `libflutter.so` when
  `AAssetManager_open` gave the stub's -1 as a pointer (it reads `flutter_assets/FontManifest.json` and
  `NativeAssetsManifest.json` this way). Not done: nothing is mapped or streamed, whatever the mode: an open holds the
  asset in the Java heap (read whole) and then in native memory, so a very large one (a game's pack file) can fail to
  open where a device streams it; `AAssetManager_fromJava`'s small structs are never freed. `loaderfixture.c` `assets` (the test app's `loader-fixture/`
  assets, on the test's thread and a native one) / `NativeLoaderTest.assetsReadThroughLibandroid`.
- **The native census** (`scripts/native-census.tsv`, `scripts/native-census.py`): what an import or a `dlsym` gets when
  no library of the APK has the name. One row per symbol of the NDK's libc, libm, libdl, liblog, libz, libandroid, EGL,
  GLES and libjnigraphics, with a status for the Mac and for Linux (`ARM64/X86_64` where the two differ): `shim` (a table
  of `native/`), `host-same` (the host's function behaves as Android's: reviewed), `host-differs` (the host has the name
  with another struct, constant or meaning; the note says which) and `missing`. Libraries nothing here implements have
  one row each. Only `host-same` names are taken from the host (`native/native_census.h`, a sorted table made from the
  census, in `bionic_lookup`). Every other name without a shim is a missing import: its typed stub, the load line, the
  crash summary, and for `dlsym` NULL with a `dlerror` and no line on stderr. Before, `bionic_lookup` ended in
  `dlsym(RTLD_DEFAULT)`, so whatever macOS, the JVM or Robolectric's library exported was bound without a word: `sem_init`
  (issue 848), `glGetString` (811), `ANativeWindow_fromSurface` (899, a crash in libandroid_runtime; now
  "Native EGL" below). On the
  Mac a `host-same` name comes from libSystem, libz, libc++ or libiconv by handle, since RTLD_DEFAULT answered from
  another library with a copy (`open_memstream` from CoreImage, `reallocarray` from libcrypto). On Linux it is
  RTLD_DEFAULT, where `libdevicepaths.so` is in front, then the image's libz and libstdc++.
  - *A row's status*: run `--compare mac`, and `--compare arm64|x86_64 --headers DIR` with an Ubuntu 24.04
    /usr/include (the packages `libc6-dev`, `linux-libc-dev`, `zlib1g-dev` of each architecture, unpacked). It compiles the
    NDK's headers and the host's (one that is not there or does not compile fails it) and writes what differs of the prototype, of the structs it
    reaches (size, offsets) and of the constants that belong to the function into `differs`. `host-same` needs either
    nothing there or a note on why it does not matter, and an empty column says nothing about behaviour: read the function,
    and ask what it does in another locale, as another user and with a NULL or a literal. `glob` was `host-same` on Linux,
    where its struct, flags and results are others: --compare left out every name beginning with `gl`, meant for GL's. In doubt it is
    `host-differs`; shim it when an app wants it (`scripts/corpus.py --imports-only`). `declared nowhere` is a symbol no
    header has (compiler and C++ runtime names).
  - *The check* (no arguments; CI quick check, needs no NDK) fails on an NDK symbol without a row (with the census's NDK
    installed; CI has none, and sees only a missing variadic one), a status or a note that is missing, a name in a shim's table that the
    census does not call `shim` and the reverse, a variadic or `va_list` function that is `host-same` on the Mac (macOS
    reads those from the stack), and a stale `native_census.h`. After a change to a shim's table: set the row's status,
    then `scripts/native-census.py --update`. After a new NDK: `gen-ndk-returns.py`, then `--update`, which adds the new
    symbols as `unclassified`.
  - *Off switch*, for one release: `--jvm -Dapksim.nativeFallthrough=true` (read at each load, warm launches too) binds
    what the census refuses to whatever the process has, as before (but no `gl*` on the Mac: issue 811). The load line
    names the imports it would change, and the switch. `native-stubs-check.py` and a run of `native-loader-check.sh` test
    it. Remove it (ElfLoader, `native_fallthrough`, the
    launcher's list) after that.
  - *Functions added with it* (`bionic_libc.c`, both hosts; `hostfixture.c`): `strerror` and `strerror_r` (error numbers;
    glibc's symbol is the GNU one), `strtold`, `strtold_l`, `wcstold` (Android's long double is an IEEE quad in a vector
    register, with a double's precision on the Mac), `ilogb`, `fegetround`/`fesetround`, `pathconf`, `localeconv`, `isatty` (never), regex, `fnmatch`,
    `basename`/`dirname` (Linux), `glob` (above; macOS's `gl_matchc` is an int), `nl_langinfo`
    (other item numbers; its stub's NULL crashed the usual `strcmp(nl_langinfo(CODESET), "UTF-8")`), `getpwuid`, `getgrgid`
    and their kin (the app's user and group, not the Mac's or the image's), `gethostname` (Mac: "localhost"), and every stdio function that
    takes a `FILE`, for code that has `stdin` as `&__sF[0]` (`fgets` read through it as a FILE). The Mac's
    `sendfile`, `accept4`, `getnameinfo`, `getifaddrs`, `mkostemp`, `lseek`'s SEEK_DATA and SEEK_HOLE, and a few names macOS lacks
    (`ftruncate64`, `pread64`, `pwrite64`, `preadv64`, `pwritev64`, `memalign`, `getrandom`, `eventfd_read`). An app's `fclose` or `freopen` of a standard stream
    leaves the process's own open. `hsearch` (macOS's `hdestroy` frees the app's keys), `popen` and `fopen` with "e"
    (macOS refuses it, or ignores it), `get_crc_table` (64-bit entries there), `strchrnul` (macOS 15.4), `syslog` on Linux.
  - *Locale* (`bionic_wchar.c`, both hosts): the process's is the user's. In a UTF-8 one macOS's `isalpha(0xe9)` and
    `isspace(0xa0)` are true for a byte, in "C" its `towupper` and `wcwidth` know ASCII only; `strcoll`, `glob` and `strftime`
    sort and name days in the user's language. Byte classes are ASCII here, wide ones Unicode's, the order `strcmp`'s, the
    names English, and the `*_l` functions ignore their locale, as bionic's do (glibc's crash on `LC_GLOBAL_LOCALE`).
    The legacy ELF data symbol `_ctype_` stores a pointer to the byte classification table. An older GNU C++ runtime
    dereferences that symbol during stream parsing. `native-stubs-check.py` reads it the same way and checks the masks.
    `MB_CUR_MAX` is 4. Not done: `%ls` and `%s` of the wide formats on Linux.
  - *Static mutex initialisers on x86_64 Linux*: `PTHREAD_RECURSIVE_MUTEX_INITIALIZER_NP` has the type in glibc's lock
    word, so the first lock waited for ever. `host_mutex` (`bionic_linux.c`) moves it to where glibc has it.
  - *A stub's answer*: `sbrk` and `shmat` fail with `(void *)-1`, not NULL (`gen-ndk-returns.py`).
  - *Cost*: the binary search stands in for dlsym's walk of every loaded image for a name nobody has: all of libluanti's
    757 imports take 1.0 ms against 1.7, libmpv's 574 0.65 against 1.45, and libwebrtc's 238 the same as before (0.2).
  - *Corpus* (16 apps, December 2026): the names bound before and refused now are `ANativeWindow_*` (9 apps link it),
    `setitimer` (Luanti's Lua profiler: its signal would end the process, no handler being installed) and `__libc_init` (WireGuard's
    command-line programs). Each app's 12 s on the Mac ended as before.
  - *Not done*: `glob` with `GLOB_ALTDIRFUNC` on the Mac (the app's `readdir` gives Android's structs: it fails with ENOSYS); `%Lf` of an x86_64 app prints
    the x87's number on Linux; the rest of the long double functions on the Mac (`sqrtl`, `fmodl`, ...) and x86_64 Linux are refused.
- **Flutter** (on an Apple Silicon Mac and in the Linux image: "On Linux" below; the figures are the Mac's): the engine in the APK runs, and draws with Impeller on GLES ("Native
  EGL" below), a plugin's textures and Android views among its own ("External textures"). The corpus's four (LocalSend, Trudido, TU Expense, Sossoldi) reach their first screen, and a tap changes it
  (screenshots looked at, 2026-12-21).
  - *Without a GLES library* `elf_load` refuses `libflutter.so`, if it has a DT_NEEDED on `libEGL.so`, before its constructors run (issue
    845), as Impeller goes on with a NULL config after EGL failed (SIGSEGV). One line says what is missing (`nativegl_problem`: none on this Mac and `apksim gles install`, `--gles off`, or the folder and dyld's
    reason, without its list of paths) and is the UnsatisfiedLinkError's text too: Flutter's ReLinker catches that and blames the ABI ("Could not find
    'libflutter.so'. Looked for: [armeabi-v7a]"), an uncaught exception, exit 10. The exit line, the log's last, says the real reason again (`ElfLoader.refusal`, for any library an uncaught exception names that did not load earlier), and the other engine is not suggested then (`ElfLoader.lacksGles`). Any other library that lacks it gets the same
    line as it loads, before its missing imports, and again at its end if it crashes or aborts after a call that failed for it (host.md "Fatal signals"). One that imports none and asks `dlsym` (SDL) gets NULL, and the line then (`gles_symbol`). `scripts/gles-check.py --launch` has the cases.
  - *Start-up* ("ANGLE's shaders" below; an M4 Pro under a load of about 10 from other work and, for the warm ones, 7; medians of 5 interleaved headless launches, 3 for the warm
    ones, in ms from the command to the first frame native code posted, `native-frame` in the log; "before" is `-Dapksim.shaderCache=false`; a build without the change
    gave Trudido 3.9 s and Sossoldi 3.1):

    | App | Cold, before | Cold, no cache yet | Cold | Warm, before | Warm |
    |---|---|---|---|---|---|
    | fixture | 911 | 703 | 674 | 523 | 169 |
    | Trudido | 3560 | 773 | 774 | 3083 | 319 |
    | Sossoldi | 3433 | 813 | 762 | 2567 | 304 |
    | TU Expense | 3650 | 821 | 808 | 2962 | 311 |
    | LocalSend | 3699 | 1157 | 1017 | 3383 | 564 |

    "No cache yet" had macOS's own cache of GPU pipelines from earlier launches: a Mac that never ran the app was not measured.
    Of what is left in a cold launch 500-650 ms are the framework's, as in any app. In Trudido's 300 ms after that, translating its 130 shaders to Metal's
    language is 53 ms of the raster thread and creating the display 30-45; LocalSend's main thread is idle for most of them (`sample`). ANGLE and its
    display made ahead, from the moment the APK is known, saved 1-6 ms of 165-300 in 7 warm pairs per app: not kept.
  - *Text*: letters come as keys, which `TextInputPlugin` gives its text field while `InputMethodManager.isAcceptingText()` is true and the
    view was asked for a connection (robolectric-overrides.md "The served view"), and what no key types is committed, in order (control-commands.md, `Host.sendChar`). `flutter-check.py`
    `text`, `text_editing`, `text_pasted`, `text_replayed`: plain, password, multi-line and digits-only fields, caret, selection, Backspace and Delete, Enter, accents, CJK, an
    emoji. Typed into TU Expense's search field and LocalSend's Send > Text dialog too (screenshots looked at, 2026-12-21).
  - *Semantics*: the first `nodes`, `tap-text`, `ui` or `wait until` turns accessibility on in the app and waits for the tree (control-commands.md, `LateTrees`).
    LocalSend's journey (`scripts/journeys/localsend/send.json`) passes by its labels.
  - *Pace*: a frame crosses the main ALooper three or four times (the engine's tasks are a timerfd there), begins at an AChoreographer callback and ends in
    `eglSwapBuffers`; each of the three has to be quick and on Host's grid (`alooper.c` below, "Native EGL", host.md `NativeVsync`). Frames on pace (`frames`: at most 9.5 ms after the one before), before and after, three interleaved
    runs each on an M-series Mac at load 4-18: LocalSend's list dragged 64-86% and 96-97%, Trudido 66-85% and 90-99%, the fixture's list 84-90% and 94-96%, its animation 67-72% and 99%
    (120.0 fps, p95 9.0-9.2 ms).
    What is left per frame is mostly the read back in `eglSwapBuffers`: 2.3 ms at the median on LocalSend.
  - *On Linux* (2026-12-22, the arm64 image under Colima, Mesa on the CPU): `flutter-check.py` passes on the release fixture but for what it skips there: `text_pasted`
    needs a JDK, and `smooth_start` had 4 to 8 frames over 100 ms (the worst 410-660 ms of the raster thread, among the first, with no shaders kept yet). An animation
    held 120 fps in three runs, and a drag of the list in two (p90 8.3 ms; 16.7 in the third, the Mac busy). The corpus's four reach their first screens (screenshots looked at; `native-frame` 1.2-2.0 s).
    The fixture's debug build starts, draws and takes taps; hot reload was not tried there. Its x86_64 build passes the same cases in an amd64 container under Rosetta.
    Curves have jagged edges: Impeller asks for four samples and there is one ("Native EGL").
  - *Not done*: Vulkan: the engine asks `dlopen` for `libvulkan.so`, gets NULL and draws with GLES; TU Expense's llama.cpp
    plugin imports six `vk*` functions, which the app never calls (open-work.md).
  - *Debug builds* (Dart's JIT; `flutter run`, `flutter attach`, hot reload and hot restart: adb.md "Installing another build of the running app", checked by `scripts/flutter-run-check.py`). The engine starts Dart's VM with `--no_write_protect_code`,
    code pages writable and executable at once, and macOS refuses those: "mmap failed: 13 (Permission denied)", exit 134. The VM can also flip its
    pages between the two (its engines for Apple's systems do), but the engine takes no VM flag from outside but those on its own list, and ends the
    process at this one. So `dart_write_protect` (`elfloader.c`, `libflutter.so` only) changes two of the engine's constants in this process's copy:
    `--no_write_protect_code` becomes a flag the VM does not know (which the engine tells it to ignore), and `--background_compilation`, the VM's default
    anyway, `--write-protect-code`. The VM's own name for that flag is the end of the second string, so it is renamed too, which is harmless: the VM turns
    `-` into `_` before it looks a flag up, so nothing finds the hyphenated name, and the flag keeps its default. An engine without both strings that has the VM's compiler service (`kernel-service`, only in debug engines) gets a line that
    names its Dart version and what will happen, and is started as it is. `scripts/flutter-engine-strings.py VERSION|FILE...` asks Google's published engines (MD5 as the server
    says): the debug ones of 13 Flutter versions, 3.13.9 to 3.52.0-0.2.pre (Dart 3.1.5 to 3.15 beta), have both strings once; two profile and five release engines have no
    `--no_write_protect_code` and are not touched. A debug engine reads `CTR_EL0` too, 1 to 15 times (`raw_patch_cache_type` below). Only 3.50.4 was run.
- `elfloader.c` logs, once per library as it loads, the imports nothing implements (neither another loaded library,
  the shim nor a `host-same` row of the census): `[apksim] lib/arm64-v8a/NAME.so: N imports have no implementation: a, b, c` (names
  counted once each, the list cut at ~400 characters with `(list cut)`, weak imports left out), and after it those the
  host has but not as Android's, with the switch that binds them. Before (issue 523) the
  line named the symbol only, without its library, and every relocation of it. Of the test app's fixtures only
  `libmissingfixture.so` prints one.
- `bionic_common.c` (Mac and Linux) `missing_stub`: the stub each such import gets. A call logs `native code called
  unsupported function: NAME` (the first 20 of a name) and fails as that function does: 0 for one returning a pointer,
  a handle, an unsigned value, a bool or a GL or EGL value, 38 (ENOSYS) for `pthread_*`, `posix_*` and others that
  return an error number, 0.0 in d0 for all, else -1 with errno ENOSYS; a variable (`SL_IID_*`, `AMEDIAFORMAT_KEY_*`)
  reads as NULL. The kinds are `native/ndk_returns.h`, a sorted table `scripts/gen-ndk-returns.py` makes from the NDK's
  headers and stub libraries (rerun it for a new NDK; names whose failure is the default are not in it, and an
  undeclared `gl*`/`egl*` name is 0, and `UNDECLARED_POINTERS` there has the names no header declares that return a pointer, `__memrchr_chk` say). Stubs also zero what callers read unasked: one value of `glGetIntegerv` and its kin, the
  names of `glGen*`, `eglInitialize`'s version, `eglChooseConfig`'s count (`outs`). `eglGetError` is EGL_NOT_INITIALIZED
  once after a failed EGL stub, then EGL_SUCCESS, so a loop until EGL_SUCCESS ends. A `gl*` stub calls the real function instead on a
  thread with a context of a real GLES current, Java's or native code's, and an `egl*` one where there is a GLES library (rendering.md "GLES", "Native EGL" below). One slot per name, 1024 for the process; names past them
  share a stub per kind that still logs, without the name or the zeroing. Before, every stub returned -1 (a pointer an
  app read through: issue 897, `glGetStringi` then `strlen`; a `while (glGetError())` without end), each importing
  library took a slot of its own, and past the last (512 then) the import was NULL. Checks: `scripts/native-stubs-check.py` (the
  library loaded in Python; first in `native-loader-check.sh`), `missingfixture.c` / `NativeLoaderTest.missingImportsFailAsTheFunctionDoes`.
- `DT_SONAME` (`elfloader.c`, `bionic_common.c`, `scripts/so-imports.py`, `scripts/compat.py`): APKs only package
  `*.so` files under `lib/<abi>/`, while cross-compiled libraries can embed a versioned `DT_SONAME` (e.g.
  `libfoo.so` with `DT_SONAME` `libfoo.so.1`) referenced by another library's `DT_NEEDED` or `dlopen`. `elfloader.c`
  saves `DT_SONAME` on `Module.soname`, and `loaded_in` matches bare names (`DT_NEEDED`, bare `dlopen`, `needed_by`,
  `local_group`) against already-loaded libraries by filename first and then `DT_SONAME` (picking the first-loaded
  module on duplicates, matching bionic). On-disk search stays strictly by filename (no directory scan by `DT_SONAME`,
  so missing preloads still fail as on Android). Path loads (`load_in` and `dlopen` with `/`, in both app and plugin
  spaces, including under `RTLD_NOLOAD`) deduplicate by `(dev, ino)` or load path via `loaded_file_in`/`elf_loaded_file`
  and never match by `DT_SONAME`. `compat.py` and `so-imports.py` include packaged `DT_SONAME`s in the set of available ABI
  libraries so `apksim compat` does not misreport them as missing dependencies. `sonamefixture.c` /
  `NativeLoaderTest.dtNeededAndDlopenMatchLoadedLibrariesBySoname`, `DexLoadingTest.aPluginsPathDlopenDistinguishesDirectories`,
  and `scripts/compat-check.py` check these paths.
- `dlopen` (`bionic_common.c`) fails for a library that is not there: NULL, with bionic's message in `dlerror`. In
  order: for bare names, a loaded library matching that filename or `DT_SONAME`; for paths containing `/`, a loaded
  library matching that file's `(dev, ino)` or load path; the APK's own; a handle for the NDK's public libraries (`is_system_lib`; by
  name, or under /system or /apex), whose `dlsym` finds the shim's and host's functions ahead of an app library's of the
  same name. `RTLD_NOLOAD` (4) loads nothing. Libraries nothing here implements a function of
  (`elf_system_lib`: Vulkan, AAudio by default, OpenSL ES, OpenMAX AL, NNAPI, media, camera2, AMidi, binder, ICU, sync)
  are NULL to dlopen, with a line on stderr, since an app that probes for one has another path, and still
  load as a DT_NEEDED, with stubs (the APK's own copy first). Before, every name gave a handle. EGL and GLES keep
  theirs (`dlsym` finds `glGetString` and `eglGetCurrentContext`, and the other `gl*` functions once Java has a real context: rendering.md "GLES"; with native EGL every function the library has). `libcfixture.c` `dlopen`,
  `unimplemented`.
- On macOS, `APKSIM_AAUDIO=1` exposes `libaaudio.so` and reports SDK 37 to native property queries so Oboe can
  open a shared output callback stream. `native/aaudio.c` adapts mono/stereo PCM16 or float blocks to the default
  AudioUnit output, with the unit muted. The first non-silent block is logged before volume control. This path
  needs an output device. Recording, blocking writes and OpenSL ES are unsupported. The launcher sends
  `apksim.aaudio` on every Mac launch. ElfLoader sets the native flag before loading a library so the app gets
  its own setting even when the standby process inherited a different environment.
- Structs and numbers that differ on the Mac, reached by name before (`bionic_sys.c`, `bionic_wchar.c`; `libcfixture.c`
  has guard bytes after each struct): `uname` (1280 bytes there, 390 here: Luanti 5.18.1 of the corpus ended with "stack
  corruption detected"; it gets further now and stops at EGL) answers as `adb shell uname -a`; `statfs`/`statvfs` and
  the f and 64 forms (2168 against 120, from the host's statfs, so through `devicepaths.c`); `gettimeofday` and
  `getrusage` (macOS's tv_usec is an int, so the upper half of Android's was garbage; ru_maxrss in kB); `tcgetattr` and
  `tcsetattr` (ENOTTY, as for any descriptor of an app; Linux too); `getrlimit`, `setrlimit`, `prlimit` (resource
  numbers, RLIM_INFINITY); `msync` (MS_SYNC is macOS's MS_KILLPAGES); the `*at` calls (AT_FDCWD, AT_REMOVEDIR and the
  other flags, UTIME_NOW and UTIME_OMIT); `sysconf`'s `_SC_PAGE_SIZE`, `_SC_OPEN_MAX`, `_SC_CHILD_MAX`. The multibyte functions (`mbrtowc` and the rest, also `<uchar.h>`) are apksim's own
  on both hosts, always UTF-8: macOS's mbstate_t is 128 bytes against 8, and both hosts convert by the process's locale.
  `kill`, `raise` and `pthread_kill` translate signal numbers (SIGUSR1 was SIGBUS); one the app has a handler for is
  dropped, since handlers are never installed (but SIGSEGV's and SIGBUS's in a library like Go's, below), unless it is a fatal one. `tgkill` does the same on Linux; on the Mac,
  which has no thread for a Linux tid, it checks the number and sends nothing, so a library that ends the process this
  way runs on. Blocked signals are "Signals", below. `sigaltstack` keeps what the library sets and
  changes nothing: the thread's stack is the JVM's (issue 876). Not done: `android.system.Os.uname()` (null: no shadow).
- Variadic functions on the Mac: every one the NDK declares, and every one taking a `va_list`, has an entry in
  `bionic.c` (`dprintf`, `asprintf`, the wide printf and scanf families, `err.h`, `execl*`, zlib's `gzprintf`, the log
  buffers), else it would be libSystem's, which reads its arguments from the stack. `scripts/native-census.py`
  (CI quick check) fails when one that `scripts/ndk-variadics.tsv` names is `host-same` on the Mac; `clone`, `error` and
  `error_at_line` are `missing`, macOS has none. Wide formats go through UTF-8 (`a_format`'s `wide`), strings are formatted by apksim (`%ls` by the host's locale
  ended in a negative length, `%.*s` read up to the NUL), and `fprintf` has no 4 KB limit any more. The scanf family passes on as many pointers as the
  format has (`scan_pointers`; `libcfixture.c` `scans`): a UUID parser's 17 were cut to 12, and `vfscanf` stored the rest wherever the stack said. macOS's scanf ends at
  `%m` and `%b`, storing nothing, and reads only the `0` of a `0b` number for `%i`; Android's reads all three. `ptrace` is 0 for PTRACE_TRACEME (macOS's 0 is PT_TRACE_ME, which
  stops the process at signals) and EPERM otherwise; on Linux PTRACE_TRACEME is 0 too, in the app's process only (the
  launcher would be its tracer and the first signal would stop it), and the rest is the kernel's. `%ls` of other than ASCII on Linux is glibc's, by the process's locale.
- The processors' files (issue 1045, Mac only): ONNX Runtime 1.22 ended the process as its library loaded. Its static
  initializer asks cpuinfo (XNNPACK's and PyTorch's too) about the processors and logs a failure before any logger exists;
  that throws, and nothing catches it. cpuinfo gives up without `/sys/devices/system/cpu/possible` and `present`, and then
  without `/proc/cpuinfo`: each alone still ended it. `libdevicepaths` answers for both now (storage-and-device.md
  "The processors' files"). Checked with ONNX Runtime 1.22.0 (1.22.2 is not on Maven Central) in a throwaway app that runs a
  matrix product on XNNPACK: exit 134 before, the right answer after. The missing imports of the
  same log were not the cause (with them stubbed it runs), and are there now:
  - `sched_getcpu` and the getcpu system call (the processor macOS names, below sysconf's count); `lroundl`, `llroundl`
    (x86_64 Linux too: a long double is an IEEE quad); `nftw`, `ftw` and their 64 forms on both hosts (the callback gets
    bionic's `struct stat`, and bionic's FTW_ numbers, where glibc has others).
  - `fts_open`, `fts_read`, `fts_children`, `fts_set` and `fts_close` on both hosts (`bionic_fts.c`, issue 1135): the app
    reads `FTS`, `FTSENT` and the `struct stat` in it, and the hosts have others by those names, so it is bionic's own
    `fts.c` (OpenBSD's, BSD licence, THIRD-PARTY-NOTICES.md) over the host's `opendir`, `readdir` and `fstatat`, which map device
    paths: `fts_path` and `fts_accpath` stay the paths the app gave. Swift's Foundation lists
    `/system/etc/security/cacerts` with it and got ENOSYS. As on a device, a walk without `FTS_NOCHDIR` or `FTS_LOGICAL` changes
    the process's working folder until `fts_close`, the JVM's too. A folder mapped inside a mapped one is listed as it is on
    the host. Checked against bionic's `fts.c`, both compiled for the Mac: 8,000 walks of random trees with random options, `fts_set`
    and `fts_children` between the reads and folders that cannot be read (`FTS_AGAIN` for files only: on a followed link
    bionic's uses freed memory) gave the same
    entries, errors and working folders. `ftsfixture.c` / `NativeLoaderTest.ftsWalksAsAndroids`, `ftsListsAFolderOfTheDevice`; it also
    runs as a program against a host's own `<fts.h>`.
  - `process_vm_readv` and `process_vm_writev`, and their system calls 270 and 271, for the process's own memory (another
    process: EPERM). libunwind asks this way whether an address can be read: EFAULT, not a fault. Newer ones, and Abseil,
    ask `rt_sigprocmask` with a `how` of ~0: EFAULT for an address that cannot be read, else EINVAL.
  - `processorfixture.c` / `NativeLoaderTest.theProcessorsFilesAreThere`, `javaReadsTheSameProcessors`, `theProcessorsFilesCannotBeChanged`,
    `theKernelsFilesAreThere` (the files of `/proc` and `/sys` any app may read on a device, and libraries do: add the next one that turns up missing),
    `aLibraryCanAskWhetherAnAddressIsReadable`, `nftwAndFtwWalkAsAndroids`; `numbersAndLongDoublesAreAndroids` for `lroundl`.
  - Not done: `getauxval(AT_HWCAP)` is still 0, so a library that asks it (cpuinfo on arm64) sees no optional CPU
    features. A host function bound as it is (`strtol`) does not reach a copy of errno's address the caller took before the
    call (clang keeps `__errno()`'s answer): `errno = 0; strtol(...); errno == ERANGE` in one function reads 0 on the Mac.
    These do reach it (`REPORTED` in `bionic_net.c`, `socketErrno` in `libcfixture.c`): `socket`, `socketpair`, `close`,
    `bind`, `connect`, `accept`, `accept4`, `getsockname`, `getpeername`, `send`, `sendto`, `sendmsg`, `recv`, `recvfrom`,
    `recvmsg`, `setsockopt`, `getsockopt`, `poll`, the interface `ioctl`s, `read` and `write`. BoringSSL clears errno before
    every operation, so Cronet took EINPROGRESS for connected and EAGAIN for end of stream. Not done: the host's `listen`,
    `shutdown`, `readv`, `writev` and `select`, and `inet_pton`, `inet_ntop`, `getifaddrs` and `getaddrinfo`, which set
    errno for some failures.
- Small imports the Expo report of issue 1058 named (`bionic_net.c`, `bionic_common.c`, `bionic_sys.c`), each a stub before:
  - `recvmmsg` and `sendmmsg` (QUIC: react-native-quick-crypto; Mac only), as the kernel's over the shim's `recvmsg` and
    `sendmsg`, so addresses, flags, timestamps and `network offline` are theirs, message by message. The answer is how many were done; an error
    is -1 only when it was the first message's. `MSG_WAITFORONE` waits for one; the time limit is looked at after each datagram and
    what is left of it written back (a call waiting for the next datagram waits on, there too); an error the socket held comes
    first; `sendmmsg` takes 1024 at most and stops after a stream took part of a message. Both set errno where a caller in a
    loop keeps a pointer to it. The emulated netlink socket answers both. Also raw (243, 269). Not done: an error after the first datagram is lost (Linux gives it to the next
    call), and ancillary data is dropped on sending, as `sendmsg` does.
  - `__libc_current_sigrtmin` and `sigrtmax` (`SIGRTMIN`: Sentry's NDK library): 42 and 64, both hosts. Bionic keeps 32 to 41
    (the NDK 29's libc.a, API 36; 41 is the first in NDK 27's); glibc's own answers 34. Such a signal is like any other here: a handler is remembered and never
    run, sending one that has a handler and is not blocked does nothing (0), and without one is EINVAL on the Mac, where a device ends the
    process. So a library that asks another thread for its stack by signal waits until it gives up.
  - The twelve `xattr` calls (Mac; raw 5 to 16 too): macOS's have more arguments and other flags, so they were refused. What
    an app may on a device: `user.` names on files and folders; `trusted.`, `security.` and names without a namespace fail as the
    kernel answers an app. Kept on the host's file by the same name, so Java's (`FileAttributes`, robolectric-overrides.md) and these agree;
    the host's own attributes are not listed, and apksim's (`user.apksim.*`, MediaStore's mark on a pushed file) are not there for the app;
    on Linux, where the kernel's calls answer, native code still sees that mark. Not done: names above macOS's 127 bytes (ENAMETOOLONG; Linux takes 255), f2fs's
    limit of about 4 KB for a file's attributes, SELinux's own `security.selinux` (a device lists it).
  - `hostfixture.c` `messages` and `attributes`, `libcfixture.c` `signals` / `NativeLoaderTest.recvmmsgAndSendmmsgTakeSeveralDatagrams`,
    `extendedAttributesAreLinuxs`, `apksimsMarkOnAPushedFileIsNotTheApps`, `signalNumbersAreLinuxs`. Not compared with a device or an emulator.
- `alooper.c` (Mac and Linux): the NDK's `ALooper_*` (prepare, forThread, acquire, release, addFd, removeFd,
  pollOnce, pollAll, wake), which native SDKs run their event loops on (issue 477: Mapbox's common library ended the
  app at `ALooper_prepare`). Watched fds are polled with poll(2), level-triggered as epoll is, with Android's
  `Looper::pollOnce` results: idents for fds without a callback (`ALOOPER_PREPARE_ALLOW_NON_CALLBACKS`), callbacks
  unregistered when they return 0, `ALOOPER_POLL_WAKE` for `ALooper_wake`, and an fd added from another thread
  watched at once. A thread with a Java Looper (the main thread, a HandlerThread) gets one backed by it, found by
  `forThread` without `prepare`, as on a device: an `apksim-alooper` thread polls its fds and posts an asynchronous
  message to that Looper (`NativeLoopers`) that runs the ready callbacks there, then waits for it before polling
  again (a message a test reset dropped is posted again after a second; a looper that quit stops its watcher). An fd
  closed without `removeFd` is forgotten, as epoll forgets it. `ALooper_pollOnce` on a Java-backed looper's own
  thread also works, beside the watcher (unusual on a device). The main thread's message also wakes Host's loop
  (host.md), so it runs at once while the screen animates. Not done: `ALooper_addFd` of an epoll fd, `AInputQueue`.
  `NativeLoaderTest`'s looper tests check a native thread (timerfd, idents, wake), the main thread and a HandlerThread;
  `scripts/native-pace-check.py` how soon a callback runs in a running instance (a test run has no frame loop).
  - `AChoreographer` (getInstance; postFrameCallback, 64 and the delayed ones; postVsyncCallback with one frame timeline;
    refresh rate callbacks): one per thread with a looper. The main thread's callbacks run at Host's vsync, after its frame (`NativeVsync`); another
    thread's at the next line of the same grid, which its own `ALooper_pollOnce` or, for a Java looper, the watcher waits for; in a test run the main
    thread's too, as no frame loop runs there. A thread Java has not seen is attached once, until it ends, to ask for that line and for the rate,
    or to post to the main thread's (attached and detached for each post before: 28-134 us, now 1-2). When frames follow a display (the window's, a viewer's) the line is that
    display's vsync, and one before the 120 Hz budget is skipped, as `Host.vsyncFrameAt` does (`next_vsync`, `NativeVsync.step`): it stepped by 1/120 s whatever the display, and a native
    thread got 120 callbacks a second on a 60 Hz display, half of them off its vsyncs, and 240 on a 240 Hz one (`choreographer-check.sh`). Frame times are CLOCK_MONOTONIC. A Flutter engine that does not find these uses Java's
    Choreographer, whose frame times are on the app's clock: each vsync looked 38 hours late to it (`flutter-check.py`'s `vsync_clock`), now 0-2 ms.
    A refresh rate callback is called once, as the display has one mode. Checked by three `NativeLoaderTest`s (`choreographer` in `loaderfixture.c`: a native
    thread, the main thread, a HandlerThread), `native-pace-check.py` and `flutter-check.py`; not compared with a device. Not done: `ASurfaceControl` and
    choosing among timelines. Java's own `Choreographer` on a HandlerThread in a test run is untouched, and runs unpaced there.
- `nativeactivity.c` (Mac and Linux): `android.app.NativeActivity`'s framework natives via `ShadowSimNativeActivity`
  and `NativeActivityBridge`. `loadNativeCode` loads the path `findLibrary` returns through `ElfLoader.loadFile`
  (the app's own space, its module handle now returned by the loader) and calls `elf_find_in_group` for the
  metadata-selected entry point (default `ANativeActivity_onCreate`) in that module and its DT_NEEDED group. The
  framework's `classLoader`/`ldLibraryPath` arguments are not used: the library is loaded in the app's own
  class-loader space, so a library or NativeActivity subclass from another loader is not covered.
  `ElfLoader.loadFile` runs `JNI_OnLoad` here inside `super.onCreate`, where a device's framework `loadNativeCode`
  only opens the library and looks up the entry point. The native side fills an `ANativeActivity` (AOSP layout:
  callback table, VM/env, global ref to the activity, owned
  internal/external/OBB paths, SDK, `AAssetManager_fromJava`) and calls the entry point with the saved state.
  Lifecycle natives call the app's callback
  pointers; `onSaveInstanceState` copies the returned buffer into a `byte[]` and frees it; content rect passes an
  `ARect`; `unloadNativeCode` calls `onDestroy`, deletes the refs and frees the state (libraries are never dlclosed);
  `getDlError` returns and clears the thread-local error, and Java-side loader errors are kept in the shadow field.
  Surface and input-queue natives are no-ops: the activity is never handed an `ANativeWindow` or `AInputQueue`
  (once per run `loadNativeCode` names that missing window through `KnownGaps.note`); native EGL/GLES and
  `ANativeWindow_*` exist for an APK's own code on Apple Silicon and in the Linux image (nativegl.c), while
  `AConfiguration_*`, the `ANativeActivity_*` helpers and Vulkan remain missing, so a winit/Vulkan NativeActivity
  still draws nothing. Fixture `testapks/nativeactivity-fixture` and `scripts/nativeactivity-check.py` check load, create,
  the main lifecycle, focus, content-rect, configuration, low-memory, saved state across a recreate, and the
  `getDlError` message (issue 1144). `apksim compat` reports enabled NativeActivity activities and aliases
  targeting one as a partial `native-activity` finding (a launcher one is worded as such), with the limits above.
- JNA and libffi (PR 830; an app using JNA with Rust UniFFI and SQLCipher reaches its welcome screen): JNA picks its
  library from `System.getProperty`, so the translator sends app code's calls of it from `com.sun.jna.*` classes to
  `AppProperties` (`os.name` Linux, `os.arch` aarch64 or x86_64 for the APK's ABI, `java.vm.name` Dalvik, and others
  as a device reports them), and `Platform.isAndroid()` loads the APK's `libjnidispatch.so`; other app code
  (Objenesis, Mockito) keeps the host's values. `ElfLoader`'s demangling finds an overload's `__` separator from the
  right and skips `__0`/`__1`/`__2` (a method name starting with an escaped character:
  `Java_com_sun_jna_Native__1getPointer` is `Native._getPointer`). On the Mac, `bionic.c`'s `mmap` answers a refused
  RWX anonymous mapping with EACCES (macOS gives EINVAL/ENOMEM; libffi falls back to dual-mapped closures only on
  EACCES), and gives libffi's dual mapping (an RX then an RW `MAP_SHARED` mapping of one unlinked temporary file,
  which macOS refuses RX) an anonymous RW region with an RX alias made by `mach_vm_remap`, handed out as the RW half
  when that mapping is asked for (at most 64 RX halves waiting for theirs). `elfloader.c` redirects NDK compiler-rt's
  `__aarch64_sync_cache_range` and `__clear_cache` to `sys_icache_invalidate`: they read `CTR_EL0`, which macOS traps
  at EL0 (SIGILL after libffi writes a trampoline). Those are found by name, and a stripped library's copy has none (nor has code of
  its own that flushes, as V8's, Dart's or libffi's): so on the Mac every `mrs xN, ctr_el0` in a library's code is replaced as it loads
  (`raw_patch_cache_type`, one instruction for one, found by the scan that looks for `svc`) by a move of 0x0004000400040004 to xN:
  lines of 64 bytes, which every arm64 processor's are at least (a smaller step than Apple's 128 only flushes a line
  twice), and neither IDC nor DIC, so both caches are always flushed. `codefixture.c` / `NativeLoaderTest.theCacheLineSizesCanBeRead` and
  `codeWrittenAgainRunsAsLastWritten` (a function written over 2,000 times and run each time); both end the
  process without it. Not done: the instruction in code a library writes at run time.
- `crashnotes.c` (Mac and Linux): what a native crash's summary says besides the signal: a library's unimplemented
  imports, the last of them called, and on macOS the line for a library's own system call (host.md "Fatal signals").
- `jnigraphics.c` (Mac and Linux): libjnigraphics' `AndroidBitmap_*` for ELF code, through `NativeBitmaps` (see "Video").
- `atrace.c` (Mac and Linux): libandroid's `<android/trace.h>` (`ATrace_isEnabled`, `ATrace_beginSection`, `ATrace_endSection`, `ATrace_beginAsyncSection`, `ATrace_endAsyncSection`, `ATrace_setCounter`), through `NativeTrace` into `PerfettoTracer`; `ATrace_isEnabled` is a single atomic load when tracing is off.
- `sharedmem.c` (Mac and Linux), "Shared memory" (issue 1173): the NDK's `ASharedMemory_create`, `getSize`, `setProt` and
  `dupFromJava`, all four missing imports before. A region is an unlinked file in the scratch folder (`Storage.scratch`, which
  `ElfLoader.nativeSetScratch` hands over: a beamed instance may write nowhere else, and has no `APKSIM_SCRATCH`), as Robolectric's
  `android.os.SharedMemory` is a file. The file's permission bits hold the rest: 063x says that it is a region, and the last
  three are what its maps may still do (r, w, x). So there is no table to keep right: a duplicate, a Parcel's copy, a number
  used again and a region that Java made (`ShadowSimSharedMemory`, which marks and reads the same bits through the descriptor)
  all give the same answer, and nothing has to be handed over when the native library loads. The rules are ashmem's driver's:
  `setProt` only takes away (EINVAL for giving back), a map that asks for more than is left is EPERM and one longer than the
  region EINVAL, maps made before keep what they had, and `mprotect` cannot give a later map what the region lost (EACCES;
  on Linux only for writing to a shared map: the kernel allows it for a private one, and PROT_EXEC for any, where a device does not). A region mapped by Java's `Os.mmap` (`OsMemory`) is refused as above when the map asks
  for more than is left, but native `mprotect` can still make a read-only map of it writable, also after the region lost PROT_WRITE.
  - `mmap` asks `sharedmem_limit` for every map of a descriptor (one `fstat`; none for anonymous memory). On Linux `mmap`
    was the host's own and is a shim now. What a later `mprotect` may do: on the Mac the map's maximum protection
    (`mach_vm_protect`), on Linux a map of a region that lost PROT_WRITE is made from a descriptor open for reading only.
  - The Mac's `mprotect` and `access` got shims for their errno alone: code built against bionic may ask `__errno` for its
    address before a call and read there after it (as "socketErrno" checks), which a host's own function does not write to.
    That holds for the other `host-same` functions as well; these two have a test that saw it.
  - Errors: size 0 is -22 (not -1 with an errno), `getSize` of anything else is 0, `dupFromJava` of NULL, another class or a closed
    one is -1. `setProt` of a descriptor that is no region is -1 with ENOTTY, where a device ends the process.
  - Not done: a PROT_EXEC map of a region on the Mac is separate memory (macOS refuses to run a shared file's pages; the
    dual mapping above), `/dev/ashmem` and its ioctls, `memfd_create` on the Mac (ENOSYS: with one, libffi and other JITs would take another way
    through `mmap`, which needs a check of its own), a raw `mmap` system call on Linux (the kernel answers it, and knows no regions).
  - Tests: `sharedfixture.c` / `NativeLoaderTest.sharedMemoryIsAndroids`, `sharedMemoryGoesBetweenJavaAndNativeCode`, both also in beam's sandbox
    (`native-loader-check.sh`). The rules are from
    AOSP's sources (android16-release's sharedmem.cpp, the kernel's ashmem.c), not compared with a device.
- `bionic_common.c` (Mac and Linux), the end of a thread: `pthread_cleanup_push` and `pthread_cleanup_pop` compile to calls of
  `__pthread_cleanup_push` and `__pthread_cleanup_pop` on Android, which neither host has, so a library that uses them had
  missing imports. The handlers are kept by thread, and `pthread_exit`, a shim for that, runs those still pushed, the last first,
  before the host's ends the thread and its keys' destructors run. Android cannot cancel a thread, so nothing else runs them.
  glibc's unwinds the stack too, which would run C++ destructors, as Android's does not. It stops at the first frame of an app's library, as libgcc knows only the libraries that glibc loaded: a library whose frames are ever made known to it
  (`__register_frame_info`) needs another way out. `thrd_exit` is a shim on Linux for the same handlers; the Mac has no `<threads.h>`, and it stays missing there.
  Not done: `__cxa_thread_atexit_impl` is a stub on both hosts, so the destructors of an app's C++ `thread_local` objects never run, however the thread ends.
  `pthread_gettid_np` was missing too: another thread's `gettid`, from its clock on Linux and by `apksim_thread_id_of`
  (`devicepaths.c`) on the Mac, where the main thread's is the process's; -1 for none.
  `threadendfixture.c` / `NativeLoaderTest.aThreadRunsWhatItPushedAsItEnds`, `anotherThreadsNumberIsItsGettid`.
- `bionic_signals.c` (Mac and Linux), "Signals" (issue 1174): masks, pending signals, `sigqueue`, `pthread_sigqueue`, `sigtimedwait`,
  `sigwaitinfo`, `sigwait`, `sigpending` and `signalfd` (and their 64 forms). Before, a mask that was set read back as empty, a
  blocked signal ended the process and the rest were missing imports. All of it is kept beside the host's signals, which are HotSpot's: no
  handler is installed, no mask of the host's changes and none of its signals is waited for (`native-stubs-check.py` compares the
  host's mask before and after). So a thread that blocks everything still stops at safepoints and reports a crash.
  - *Masks* are each thread's own. A thread starts with its maker's (`pthread_create`, a shim on x86_64 Linux too now) or, made by
    Java or first seen here, with what ART blocks: SIGPIPE, SIGQUIT and SIGUSR1. SIGKILL, SIGSTOP and bionic's 32 to 41 are never in one.
  - *To a thread* (`raise`, `pthread_kill`, `tgkill`, `pthread_sigqueue`): blocked or waited for there, the signal is pending on
    it; else what it was before (above). On the Mac `tgkill` finds a thread only once it has used one of these calls or was made by
    `pthread_create`. A signal that ART's mask blocks, for a thread not known here, is lost.
  - *To the process* (`kill`, `sigqueue` with its own pid): a thread that waits for it gets it. Else SIGQUIT and those that end
    the process (SIGABRT, SIGSEGV, SIGTERM...) go to the host as before, also when the sender blocks them: another thread takes them on a device.
    Any other that the sender blocks is pending until it takes or unblocks it; on a device one of ART's
    threads, which block none, would take it at once. SIGUSR1 does nothing (ART collects garbage).
  - A standard signal is pending once, real-time ones queue with their values (8192 in all, then EAGAIN), the lowest number first.
    Unblocked, one is dropped if it has a handler, as no handler ever runs, and else meets its default action.
  - `signalfd` is a pipe that a blocked signal of its set is written into, so `read`, `poll`, `epoll` and `ALooper_addFd` need nothing
    new. What is unread there still counts as pending (the size of the pipe's content, which its writing end can tell). Each record is known by the queue it came from (a thread's or
    the process's), so a standard signal is pending once in each. A thread that waits comes before a descriptor. Closed descriptors are
    found, and the records that were read counted, whenever a signal is written or one of these calls asks. Different from Linux: any
    thread reads any thread's signals from it; of two descriptors for one signal only the newest gets it; `sigtimedwait` cannot take back what is in it, and
    closing it loses that; with 512 signals unread the next ones are written only when another signal comes or a `sigtimedwait` ends; and a `read` of less than 128 bytes
    takes part of a record where Linux says EINVAL.
  - System calls: the Mac's `syscall()` and raw `svc` go here too (74, 137, 138, 240 besides those of before). On Linux
    `syscall()` is a shim for these alone, which keeps a library's `rt_sigprocmask` from the JVM's thread; a raw `svc` (Go's) is still the kernel's
    there, and does change the host's mask. A `how` there is none of, by which libunwind asks whether memory can be read, is answered as before.
  - Not done: handlers do not run; a signal from outside (the kernel's SIGCHLD, a timer's, another process's) is never seen; the masks of `ppoll`,
    `pselect` and `epoll_pwait` (on Linux the kernel's, for the length of the call); EINTR; `sigsuspend` (it returns after a handler, so it is refused, on Linux too now) and
    the old BSD calls (`sigblock`, `sigpause`...); `killpg`.
  - Tests: `signalfixture.c` / `NativeLoaderTest.signalMasksAreKeptByThread`, `aBlockedSignalWaitsUntilItIsTaken`, `signalfdReadsBlockedSignals`,
    `aSignalToTheProcessWaitsForItsSender`, `javaRunsOnAThreadThatBlocksEverySignal`. Written from the kernel's and ART's sources, not compared with a device.

## Libraries that make their own system calls

Go's runtime (WireGuard's `libwg-go.so`, gomobile's `libgojni.so`) does without the C library: it makes Linux system calls
with `svc #0` and keeps its current goroutine at `[TPIDR_EL0 + 16]` (bionic's TLS_SLOT_APP). Neither is an import, so the
shim never saw them. `native/rawsyscalls.c` rewrites both as a library loads that has an `svc #0` in its code (arm64
only), Go's or not (a crash reporter with system calls of its own, say); other libraries load as before.

What was traced (wireguard and syncup of the corpus, at 94dcb265). WireGuard did not hang, it crashed, one cause behind another:
- SIGBUS at its first store to the thread block, the read-only page every `mrs xN, tpidr_el0` got; then SIGSYS at the
  first of 40 `svc #0`. `setresuid` and `setresgid`, the imports it lacks, were not reached.
- Go asks `/proc/self/auxv` for the page size and, without one, tries `mincore` on unaligned addresses until one is
  accepted. macOS accepts any, so it took 4 KB and its `mmap`s were refused ("cannot map pages in arena address space").
- gomobile `dup3`s a pipe over 1 and 2 and logs what it reads there. The log here *is* 2: the pipe filled itself and the
  main thread waited in `write` for ever (syncup, on both hosts).
- Go recovers from a nil dereference through its SIGSEGV handler (`fmt` prints `<nil>` that way); HotSpot's took the fault
  and ended the process (syncup).

How it works:
- Each site becomes a branch to a thunk of its own (20 instructions) on pages after the image, so nothing is written
  once it is executable. `mrs` gives this thread's block, made at its first use (`raw_first_use`), with the stack guard in
  its slot; the module's TLSDESC offsets count from it. The block is found through a pthread key on the Mac (its value is at
  the thread pointer; asked at start, not assumed) and through `librawslot.so` on Linux (`native/linux/rawslot.c`: one
  initial-exec pointer; in `libelfloader.so`, with its 9 KB of thread buffers, it kept that library from loading in some
  apps, "cannot allocate memory in static TLS block").
- On the Mac `svc` saves every register, as the kernel does, and runs `linux_syscall` on a 128 KB stack of the thread's (a goroutine's
  has a few hundred bytes left). `linux_syscall` maps arm64 Linux's numbers to the shim's functions (`calls[]`), so a raw `openat`
  and an imported one are the same code; results are negative error numbers and errno is not touched. An unknown number
  is said once and gets ENOSYS. bionic's `syscall()` goes the same way now, which had five numbers before.
- On Linux the kernel answers, but for `dup3` over 1 or 2 in this process (`raw_dup3`; a child Go clones does get it).
- `dup2`/`dup3` over 1 or 2 are answered and not done, whoever asks (`bionic_keeps_output`, both hosts).
- `setresuid`/`setresgid` (and raw) take -1 or the app's own id for each, and give EPERM for another, as the kernel does
  for a process without privileges; the host's ids are never changed. `getresuid`/`getresgid`, `setfsuid`/`setfsgid`, `dup3` and a `mincore` that
  refuses unaligned addresses are the shim's too; `/proc/self/auxv` has the page size, 16384.
- A SIGSEGV or SIGBUS handler such a library sets (Mac) goes in front of HotSpot's: it is called only for a fault whose pc is in that library,
  on the stack it gave `sigaltstack`, with Linux's siginfo and context, whose registers are put back. Every other fault
  goes to HotSpot, and nothing is installed until a library asks. On Linux Go's `rt_sigaction` reaches the kernel: its
  handler is the process's, in front of HotSpot's, and passes on what is not Go's, as it does on a device with ART's.
- `exit_group` (Go's `os.Exit(N)`) on the Mac prints `[apksim] exit N: native code ended the process ...` and ends at
  once, without the JVM's shutdown.

Checked by `rawfixture.c` / `NativeLoaderTest` (`setresuid...`, `aSystemCall...`, `everyThread...`, `raw...`, `loggingGoesOn...`,
`aFault...`): the first eight failed on 94dcb265's library, all nine pass on the Mac; in the arm64 and amd64 images all but the fault one, skipped there. Not compared with a device or an emulator yet.
WireGuard draws its first frame and names its Go backend's version in Settings, on the Mac and in the arm64 image; syncup runs its
daemon on the Mac. In the image its screen shows an error: a raw `openat("/storage/emulated/0/...")` reaches the kernel without
`devicepaths.c`, which only the C library's calls go through. Reading a 25 MB library's code for sites takes under 2 ms once in
memory, and loading read all of it before too (for `mrs`).

Not done: a WireGuard tunnel was not brought up (`VpnService`). On the Mac: Go's SIGURG preemption (a goroutine that loops without
calls is not interrupted) and its profiler's timers; child processes (`clone` is ENOSYS) and a raw thread `exit`; futex
operations other than WAIT, WAKE, their BITSET forms (Rust's thread parking, whose deadline is absolute: answered with ENOSYS, each idle
tokio worker kept a core busy; the bits are not looked at, a wake reaches every waiter; `libcfixture.c` `futex`) and the PI locks (next section), so
REQUEUE, CMP_REQUEUE and WAKE_OP; inotify, netlink (Go lists no network interfaces, as on Android 11 and
later); a bad pointer is a crash where the kernel says EFAULT. `svc` with another number than 0, or in code made at run time, still ends with
SIGSYS (host.md "Fatal signals"; `gaps-fixture`). A 4 KB-aligned library of this kind under `--move-shared-data` was not tried. On x86_64 Linux nothing is rewritten (next section).

### Go on x86_64 Linux
`bionic_is_go_asking` (`linux/bionic_linux.c`), for a library that defines runtime/cgo's `x_cgo_inittls`. Status (React Native, with a gomobile library) crashed at the library's first call, then hung.
- *The slot*: Go takes TLS_SLOT_APP, `%fs:0x10`, if `dlsym` finds `android_get_device_api_level`; glibc has a pointer to the thread there. Told that the function is missing, Go makes a pthread key and looks for its value in the 384 words from `%fs:0`, as it does before Android 10. glibc has its first 32 keys there and the rest elsewhere, so
  four are kept from the start for that (Go is told the same in every library, and each takes one).
- *The log*: gomobile puts its pipe over 1 and 2 with a `syscall` that `bionic_keeps_output` does not see. The log goes to a copy of stderr made when Go first asks, before the pipe. So does what the loader and the shim say themselves (`bionic_log_fd`): functions and libraries with no implementation, and what comes ahead of an abort (assertions, FORTIFY, `android_set_abort_message`), as the process may end before Go reads its pipe. A process with no Go library logs to stderr as before.
- `gofixture.c` / `NativeLoaderTest.goGetsAThreadSlotOfItsOwnOnX86` and `loggingGoesOnWithGosPipeOverStderrOnX86`. Not done: file descriptors 1 and 2 themselves stay
  gomobile's, so what apksim, the JVM or a test run prints on them once its library is loaded comes out through Go's reader as `GoLog` lines on stderr, and the last of it can be lost at the end (arm64 does not do the `dup3`, `raw_dup3`), the JVM's own crash report too; a process that starts itself again in place (`nativeExec`, host.md) keeps the two, whose reader is gone by then, so it prints nothing; and another library than Go's that puts a pipe over 2 by its own `syscall`.

### Futexes that know their owner
`FUTEX_LOCK_PI`, `FUTEX_LOCK_PI2`, `FUTEX_TRYLOCK_PI` and `FUTEX_UNLOCK_PI` (`rawsyscalls.c`, macOS; issue 1166), for `syscall()` and a library's own `svc`.
libdispatch, under every Swift app, has them for its internal locks: free, a thread puts its `gettid` in the word and takes it out without a call; the first
time two threads met at one, `FUTEX_LOCK_PI` answered ENOSYS and libdispatch ended the process (SIGTRAP in `_dispatch_unfair_lock_lock_slow`).
- The rules are those of the kernel's `kernel/futex/pi.c` (read in v6.12): a waiter sets `FUTEX_WAITERS` in the word, so that the owner's own compare-and-swap fails
  and it calls `FUTEX_UNLOCK_PI`, which puts the longest waiter's tid in the word (with `FUTEX_WAITERS`, always) and wakes only that one. EDEADLK for a lock one has,
  EPERM for leaving one that is another's, ESRCH for an owner that is no thread of the process, EINVAL when somebody wrote over the word while others waited, EAGAIN from a refused try
  (which sets `FUTEX_WAITERS` too). `FUTEX_LOCK_PI`'s deadline is absolute on CLOCK_REALTIME, `FUTEX_LOCK_PI2`'s on CLOCK_MONOTONIC unless `FUTEX_CLOCK_REALTIME` is there.
- The waiters are in a list by the word's address (64 of them, each under an `os_unfair_lock`), each asleep on a word of its own stack.
- An owner that ends with the lock: the kernel hands it on with `FUTEX_OWNER_DIED` as the thread exits. Here the longest waiter looks twice a second whether the owner is still there
  (`proc_pidinfo`), so it gets the lock up to half a second later. Robust lists stay ignored (`set_robust_list`): with nobody waiting the word keeps the dead thread's tid, and the next one gets ESRCH.
- Not done: priority inheritance itself (the waiters queue in the order they came), a word in memory shared with another process, `FUTEX_WAIT_REQUEUE_PI` and `CMP_REQUEUE_PI`,
  and EDEADLK for a circle of locks: two threads that each wait for the other's stay asleep (or until their deadline), where the kernel follows the owners and refuses the second.
- `futexfixture.c` / `NativeLoaderTest.piFutexesKeepTheirOwnerInTheWord`, `aPiFutexIsHandedToTheThreadThatWaits` and `contendedPiFutexesLetOneThreadIn` (12 threads, 3 locks); in the Linux image the
  same tests ask the kernel. Not run: an app with libdispatch.

### Realm
realm-java 10.19.0 (issue 1179) opens a database, writes, reads, watches for changes from another thread and encrypts, on the Mac. Two things stopped it:
- `FindClass("io/realm/internal/core/NativeRealmAny")` in its `JNI_OnLoad` answered NULL up to 0.102.0, and Realm asserts on that. The class was found; HotSpot's `FindClass` then ran its static initializer, which calls
  a native method of the library (`nativeGetFinalizerPtr`), bound only once `JNI_OnLoad` is done: UnsatisfiedLinkError, in an ExceptionInInitializerError nobody printed. ART's `FindClass` initializes nothing, and nor does ours since #1109.
  Since #1192 the library's `Java_*` functions are bound before its `JNI_OnLoad` too, so a class that is initialized there (by GetStaticMethodID, say) can call them.
- `posix_fallocate` had no implementation on the Mac. It, `posix_fallocate64`, `fallocate` and `fallocate64` (`bionic_sys.c` `set_aside`, and system call 47) set room aside past the end of what the file has with macOS's
  F_PREALLOCATE, then lengthen the file (not with `FALLOC_FL_KEEP_SIZE`) by a 0 at its new end, and answer as Linux's `vfs_fallocate` does (EBADF, EINVAL, ESPIPE, ENODEV, EFBIG, ENOSPC). `ftruncate` for that cut off what another thread wrote past the end meanwhile. Not done: filling holes inside a file, and the modes that
  punch or move (EOPNOTSUPP). In the Linux image they are glibc's. `libcfixture.c` `room` / `NativeLoaderTest.roomIsSetAsideForAFile`.

## C++ exceptions through a library without an unwinder
Bionic's libc exports `_Unwind_Resume`, and a library linked without the NDK's unwinder imports it (React Native's `libreanimated.so`): what it runs once it has cleaned up after an exception that passes through it. It was a missing import, whose stub returns into code that is not there.
The host's libgcc cannot go on with it: `libc++_shared.so`'s `__gxx_personality_v0` reads its own unwinder's frames, and that unwinder is hidden. On x86_64 Linux `bionic_unwind_resume` catches the exception with the functions of the C++ library that this one links and jumps to its `__cxa_rethrow_primary_exception` from the same frame, so the
search goes on from there. One reference to the last exception of each thread is kept until the next one, as the rethrow does not return, so its destructor runs then, or never if the thread ends first. An exception that is not C++'s, or no `libc++_shared.so`: a line that names the library and says which, and abort.
`unwindfixture.cpp` / `NativeLoaderTest.exceptionsPassThroughALibraryWithoutAnUnwinder`: 100 exceptions, rethrown ones among them, 300 cleanups. Not done: arm64, on both hosts (the import is missing there as before).

## Native EGL
`native/nativegl.c` and `NativeWindows` (Apple Silicon Macs): `libEGL.so`, `libGLESv2.so` and `libandroid.so`'s `ANativeWindow_*` for an APK's own
native code (issues 899 and 1010), which makes its context and draws into a view with no Java GL: a Flutter engine, a game, a video player.

- *The library* is ANGLE (GLES on Metal), the one Java's GLES has (`Gl.libraryDir`): `-Dapksim.gles.dir` or `APKSIM_GLES_DIR`, `work/runtime/gles`,
  `~/.apksim-versions/gles` (`apksim gles install`), the Android SDK emulator's (`ANDROID_HOME`, `ANDROID_SDK_ROOT`, else the usual folder). On Linux it is the system's `libEGL.so.1` and `libGLESv2.so.2` unless `apksim.gles.dir` names
  a folder or an Android SDK with its emulator is there, whose ANGLE nobody has tried with native code on Linux (the image has no SDK): in the image libglvnd's, with Mesa (llvmpipe: the CPU draws) behind them ("On Linux" below). The launcher passes these as `apksim.gles.dir`,
  `apksim.gles.installed` and `apksim.gles.sdk` on every launch, as a standby has the environment of an earlier one. The installed one goes ahead of the SDK's: it is the build apksim was tested with. `--gles on` is not needed, `--gles off` turns it off.
- *A release carries none* (the owner's decision). `apksim gles install` (`scripts/gles.sh`) fetches Google's build: two files of the Android emulator's package, by range (4.2 of 420 MB, about a second), from offsets pinned in the script
  with each file's SHA-256, so it needs only curl and gzip: a new Mac has no Python or unzip it can count on. It shows source, size and both licences (ANGLE's BSD, and the SDK's, as the package is Google's SDK) and
  goes on only when somebody types `yes` in a terminal, or with `--accept-licence`, for the user's own CI. Nothing accepts for the user: without a terminal it stops. It goes beside `apksim use`'s releases, which no app's sandbox may write (one pinned from before the command does not look there: `install` and `status` say so); `apksim beam`'s sandbox, which may not
  read the home folder, reads those two files (and the SDK's or `APKSIM_GLES_DIR`'s two) and nothing beside them. Before, a beamed Flutter app was refused its library (`file system sandbox blocked open()`).
  A new pin: `scripts/gles-pin.py URL` prints the lines, once it has checked Google's signature on both files, which their hashes then stand for. Run `flutter-check.py`'s images and fonts cases at least five times with that build first: with Electron 43's newer ANGLE 5 of 5 runs failed there, with the
  pinned one none, while `NativeEglTest` passed with both: one thread waits for the GPU with our GL lock held (`glTexSubImage2D`, `glReadPixels`) while the other, which has work it has not flushed, waits for the lock, for 4 to 8 s. So apksim does not look for ANGLE in other apps' folders; `APKSIM_GLES_DIR` is there for who wants to try one.
  macOS has an ANGLE too, WebKit's private `libANGLE-shared.dylib` (in the dyld cache only, so `dlopen` finds it and a file test does not), whose names are `EGL_*` and `GL_*`. Through a renaming shim on macOS 26.1 it drew the Flutter fixture, with the same stall in 2 of 5 runs. Once that is fixed it could be the last fallback, with nothing to
  download; Apple may rename it with any update. Not done: that; a server or proxy that sends no ranges is refused, not given the whole package.
  `scripts/gles-check.py` (quick checks) has the installer against its own server, and compares the script's search with `Gl.libraryDir`.
- *One path for every call*. An import of a GL or EGL name is bound to its `missing_stub` (`nativegl_binds`, in `resolve`), and `dlsym` and
  `eglGetProcAddress` give the same stub (`gles_symbol`). At a call the stub asks `gles_target` (jnigraphics.c), the one place that says what answers: for `gl*` the
  library, if a real context is current on the thread, whoever made it (ANGLE crashes on a thread that never used EGL); for `egl*` the library, loaded now
  if it was not. It then calls through `gles_enter`, with the ABI's table (`gles_abi.h`) and the lock (rendering.md "GLES"). The names an app needs another answer for
  are functions in `nativegl.c` (`overrides`): displays, configs, window surfaces, make-current, swap, errors. `lacking` there lists the NDK's 99 names ANGLE does
  not have, which stay missing imports (on Linux also what `libGLESv2` does not export: OpenGL ES 1); `so-imports.py` reads it, so `compat` and the corpus baseline know them.
- *Nothing until it is used*: the folder is looked for when a library that imports GL or EGL is loaded, and ANGLE is loaded (13 ms) at the first EGL
  call, or with `libflutter.so`. For an app with other native libraries it costs 0.07-0.14 ms once (looking up `NativeWindows`), for one without any nothing. The test app maps no ANGLE.
- *Windows*: an `ANativeWindow` is a counted handle on a Java `Surface`, with the size of its view, its fixed size or `setBuffersGeometry`'s, and the format of the SurfaceView's holder (RGB_565 unless it was given one) or of its ImageReader until `setBuffersGeometry` or an EGL surface on it (its config's) sets another.
  One Surface is one window while a reference is held (`NativeWindows.open`, `Window.id`): the same pointer, and a size or format set through one reference is the other's, until the last EGL surface on it has ended (AOSP's `Surface::disconnect`; a device has one EGL surface on a window at most,
  here a second may be made while the first one's frame is still being shown). One thread at a time has its software buffer, from `ANativeWindow_lock` to the end of `unlockAndPost`.
  `ANativeWindow_lock` gives memory of ours (RGBA, RGBX, 565) and `unlockAndPost` a picture to the view (`VideoSurfaces`, as a decoded video frame), so `shot`, recordings
  and streams have it. No GLES library is needed for these. The picture is one that nobody reads (rendering.md "Window surfaces").
- *Opaque means opaque*: an RGBX buffer, and any frame for an opaque SurfaceView or TextureView (the default for both), is handed over with its alpha
  set to 255 (`covers`), as players leave X at 0 and a game may clear to alpha 0. `Bitmap.setHasAlpha(false)` alone did not do: the pixels were copied
  with the alpha they had. It is done in the loop that turns the frame over, which takes no longer for it (0.24 ms for 822x1782).
- *A window surface is a pbuffer* of the window's size. `eglSwapBuffers` reads it back (`glReadPixels`, the context's state left as it was), turns it over, queues it
  and takes the window's new size, if it has one. Surfaces and windows are counted, as a surface can be destroyed while another thread swaps it. The last user destroys the pbuffer (unless the display ended first): a swap that
  takes the window's new size after `eglDestroySurface` has put a new one there, which leaked, and destroyed the old one twice (EGL_BAD_SURFACE after a swap that succeeded).
- *One picture per vsync*: a window holds the picture shown and one queued, and each of Host's vsyncs shows the queued one (`NativeWindows.latch`), as a device's BufferQueue does. A swap
  whose window still has one queued waits for that vsync (two frames at most, never on the main thread, not at swap interval 0; a test run shows each at once). Before, a swap slept to a
  frame clock of its own, and two pictures that fell between two of Host's frames were one shown and one lost. It costs up to a frame of latency.
  A queued picture that a Canvas, Java's EGL or a codec has since drawn over is not shown (`VideoSurfaces.turn`): those publish at once, and it would come after them.
  Only a view's window has vsyncs: a swap to an ImageReader or to a SurfaceTexture no view shows returns once its frame is in their queue (media.md "Video"), as a device's never waits for the display there.
- *What differs from ANGLE's own answer*: one display (ANGLE's Metal one), whose users are counted as by Android's libEGL (`gles_initialize`, `gles_terminate` in jnigraphics.c, for Java's EGL14 too, on both hosts):
  only the last `eglTerminate` reaches the library, and it frees the contexts and window surfaces that are left (a thread that ends lets go of its context first, by a pthread key older than ANGLE's, `thread_ended`: ANGLE on a Mac hears nothing of it, and does not end a display with a context current;
  the destructors of an app's own keys come after, and their GL calls answer as with no context);
  `EGL_RECORDABLE_ANDROID` and `EGL_FRAMEBUFFER_TARGET_ANDROID` hold for every config; `EGL_NATIVE_VISUAL_ID` is the window format; a
  context's priority is ignored. The emulator's ANGLE loses what is drawn after an invalidate, and a multisampled framebuffer's contents once another is bound: `msaaresolve.c`
  takes the place of those calls, for Java's GLES too (rendering.md "The emulator's ANGLE").
- *ANGLE's shaders* are kept between launches (`native/glcache.m`, `libglcache`, loaded with ANGLE). ANGLE writes each shader as Metal source and Metal compiles it as the program
  links, 15-60 ms each, one after another, under the GL lock: 130 for a Flutter engine, before its first frame (older engines) or beside it (the IO thread; the raster thread then waited
  for the lock, 160-560 ms in the first frames). macOS keeps what it compiled by its source, but ANGLE writes the structs in an order that follows its pointers, so 2 of 80
  sources were the same in two launches of the fixture.
  - *The cache*: `newLibraryWithSource` of the Metal device is replaced for calls from ANGLE's library (by the caller's address: an app's AGSL may say `START_ANGLE`). The key is the source without the order of its structs and the numbers of
    their padding, and the options; the value the compiled library, written with `-[_MTLLibrary serializeToURL:error:]` (not public; without it nothing is kept) and read with
    `newLibraryWithData` (22 ms for 304). `cache/shaders/<ANGLE's UUID and the macOS build>/<package>.pack` (~1 MB an app, 16 MB at most, 128 MB in all, 30 days unused) is replaced by rename,
    under a lock, with what other processes saved since; each entry has a CRC. A miss asks the other apps' packs: 68-77 of an app's ~80 were another's, where the engines were of
    like age, so a rebuilt APK or a second Flutter app starts as a second launch does. `-Dapksim.shaderCache=false` turns it off (also for a warm launch). A beamed instance has none.
  - *The first launch* compiles side by side: ANGLE gets a stand-in for the library, and waits when it wants a function of it, at the first draw with the program. The library waited
    for goes first. macOS compiles two sources at a time for a process, whatever is asked of it (79 sources: 2.9 s one by one, 1.5 s with 2, 4, 8 or 12 at once, with
    `shouldMaximizeConcurrentCompilation` too). So a source Metal refuses no longer fails `glLinkProgram`: a line in the log, and the draws with it fail (not met in an app; the check has the stand-in's half).
  - *Tried*: `EGL_ANDROID_blob_cache` works in this ANGLE (65 programs found of 65) and alone makes second launches as fast (0.8-1.1 s), as it keeps the Metal source and macOS's
    own cache then finds it. It does nothing for the first launch, for another app or for a second instance (macOS gives each running process of a program a cache file of its own), and on top of
    this one it saves no time: `glCompileShader` translates again all the same. This ANGLE has no switch for cached Metal libraries or parallel compiling.
  - One line a launch says what it did: `[apksim] GL shaders: 130 from the cache (1 of them another app's), 2 compiled in 40 ms`. `scripts/gl-cache-check.sh` (in
    `native-loader-check.sh`) and `flutter-check.py`'s `shader_cache` and `smooth_start` check it.
  - It outlasts the display: a recreated activity's engine ends it with the last `eglTerminate` and starts it again, and the fixture's first screen was the same to the byte before and after, in warm launches with
    an empty pack, a full one and no cache (2026-12-22).
  - Java's GLES (`gl/`, test runs) does not start it: a process with no native EGL keeps nothing. Where native EGL has started it, Java's later compiles go through it too, as both use one ANGLE library.
  - *Not done*: the pipelines Metal builds from the libraries are left to macOS's cache.
- *No Java call under the GL lock*, nor under nativegl.c's own (which is taken inside it): a collection may wait for a Java thread that holds or wants it.
- *On Linux* (`nativegl.c` is the same code but for these):
  - The display is EGL's surfaceless one (`EGL_PLATFORM_SURFACELESS_MESA`), whatever `EGL_PLATFORM` says: no display server, and pbuffers are all it has. Its configs say so, so
    a window's config is asked for as a pbuffer's (EGL_WINDOW_BIT, which is also what EGL takes when no surface type is given), and `eglGetConfigAttrib` says both.
  - *One sample only*: Mesa 25.2.8 has multisampled pbuffer configs and cannot draw into them: the picture is black, `glReadPixels` is GL_INVALID_OPERATION, and
    `glInvalidateFramebuffer` or `glDiscardFramebufferEXT` crashes (SIGSEGV in Mesa). `eglChooseConfig` and `eglGetConfigs` leave them out, so Impeller, which asks for four
    samples first, takes one, as on a device without them. With one sample both calls work.
  - Mesa takes calls from any thread, so an app's GL calls take no lock; `gles_lock` is there for the display's own bookkeeping. Without it a swap beside another thread's last `eglTerminate` hung.
  - Mesa keeps its compiled shaders itself: the launcher points `MESA_SHADER_CACHE_DIR` at `cache/shaders` in apksim's folder (2 MB for the fixture), so a volume for the
    cache keeps them. A second launch adds none (`flutter-check.py` `shader_cache`).
  - Mesa's driver (LLVM with it) is mapped at the first EGL display. The test app maps none without `--gles on`.
- *Checks*: `NativeEglTest` (`eglfixture.c`; in `native-loader-check.sh`, skipped with a line where a Mac has no library; in the Linux image it runs with the suite, and a missing EGL fails it): a pbuffer, a program, ten and eleven arguments,
  window frames in a TextureView, an odd fixed size, alpha 0 in an opaque view, software buffers (RGBA and RGBX), a render thread, two users of the display, what the last one leaves, Java's window as native code ends it, a picture still being read, a pending exception of the app's, one window for one Surface (its size and format, two EGL surfaces on it, four threads), 200 surfaces destroyed during a swap, the display ended during a swap 100 times, a window asked for with four samples, multisampled and invalidated framebuffers (they failed before `msaaresolve.c` with the emulator's ANGLE). `scripts/native-gl-check.py` (by hand): the test app's
  `apksim://nativegl` in a running instance, its pixels, 120 frames a second, a rotation, back and again, and a view that native code and a Canvas draw in one turn. `native-stubs-check.py` has the stubs' side.
- *Not done*: multisampling on Linux (a multisampled renderbuffer behind the window's surface would do). Java's EGL14 there still hands out Mesa's multisampled pbuffer configs. The frame is read back on the thread that swaps, and on a Mac there is one lock for all contexts, so an engine's IO thread waits for its raster thread. Android's native fences, window colour spaces. A pbuffer's EGL_WIDTH is 0 until something is drawn into it
  (ANGLE's; a window's is right). Frames for an ImageReader's Surface, a lone SurfaceTexture's (media.md "Video") and an encoder's arrive, with `eglPresentationTimeANDROID`'s time (media.md "Encoders"; `MediaCodecsTest`). If Java chose stand-in handles before the first native GL import, use `--gles on` from launch (rendering.md "GLES (offscreen)"). Not compared with a device.

## External textures
How a device's engine shows a camera, a video or an Android view: the producer's buffer is a texture of the target `GL_TEXTURE_EXTERNAL_OES`, sampled
with a `samplerExternalOES`. ANGLE's Metal back end has neither, nor Android's EGLImages; Mesa has the target, for buffers of the kernel's. `native/externaltex.c` (for native code and Java's
GLES alike) has them on `GL_TEXTURE_2D`, on both hosts, and `native/hwbuffer.c` has `AHardwareBuffer_*` on `GraphicFrame` (media.md "Video").
- *Where*: `gles_function` (jnigraphics.c), `Gl.handle` and `nativegl.c`'s `override_lookup` ask it first (`externaltex_function`, `externaltex_egl`). A context that never
  names the target has its calls passed on, whatever they are.
- *Shaders*: `glShaderSource` turns `samplerExternalOES` into `sampler2D` and leaves out the extension's directives, keeping the line numbers. `glGetActiveUniform`
  still says SAMPLER_EXTERNAL_OES, `glGetString` and `glGetStringi` list the extensions, each once (Mesa lists some itself). Which uniforms are external is read from the source without its comments (arrays, and a
  type named by `#define NAME samplerExternalOES`, too). Where the source has an `#if`, the compiler says whether it comes to the declaration: a copy with an unknown type there
  must fail to compile (`reached`). Before, an app with one source for both kinds of texture (`#ifdef USE_OES`) had the video's texture in its 2D program.
- *Two bindings a unit*: on a device each unit has a 2D and an external texture bound at once, and Skia, which counts on it, does not bind again. Both are kept for a
  unit that has had an external one: `aim` binds the one a texture call names, `settle` the one the program samples, before a draw (a call that ANGLE adds under a name of its own needs a row in
  the table too). The notes are kept by context, whose
  address the library may give to the next one, so they go with it: at `eglDestroyContext`, and for all of them at the last `eglTerminate`, which frees the EGLImages that are left too
  (`externaltex_display_end`). Those of shaders and programs are kept by the group of contexts that share (`externaltex_context`, at each `eglCreateContext`), and go with its last one:
  the same number is another program in a context that shares nothing.
- *Contents are copied* when a device would bind the buffer: `glEGLImageTargetTexture2DOES` on an EGLImage of an AHardwareBuffer (`eglGetNativeClientBufferANDROID`,
  `eglCreateImageKHR` or `eglCreateImage`), and `SurfaceTexture.updateTexImage`. A blue-first frame is uploaded as it is (`GL_BGRA_EXT`) or turned.
  An EGLImage keeps its buffer, whose memory may go with the last reference: `eglDestroyImage` waits for an upload from it on another thread (`images_lock`).
- *Errors*: an EGLImage of no buffer is EGL_BAD_PARAMETER; a format with no texture here (YUV, depth) is GL_INVALID_OPERATION, with one line in the log, and the texture keeps its contents.
- *Flutter*: `SurfaceProducer` (an ImageReader's hardware buffers), `SurfaceTexture`, `AndroidView` (its view drawn with `lockHardwareCanvas` into one of them) and hybrid
  composition (`FlutterImageView`: the engine's own frames through an ImageReader, `Bitmap.wrapHardwareBuffer`) draw and take taps. A minute of the fixture's texture screens, 30 frames a second, left the
  footprint where it was (378 and 455 MB).
- *Checks*: `NativeEglTest` (`eglfixture.c`: `external`, `externalPrograms`, `surfaceTexture`, and a frame through Java's GLES), whose steps each failed with the part of `externaltex.c` they are about switched off; `flutter-check.py`'s
  `texture_surfacetexture`, `texture_producer`, `platformview` and `hybridview`, of which none passed before.
- *Not done*: sharing memory with the GPU (an IOSurface): each frame is copied once or twice on the CPU. A texture does not follow a buffer that is written to after it was bound.
  Rendering into a buffer through its EGLImage; YUV buffers; the external samplers of a program from `glProgramBinary`, or of a type made by any other macro (both sample the unit's 2D texture), and their type from
  `glGetActiveUniformsiv`; `AHardwareBuffer_sendHandleToUnixSocket`;
  `AndroidBitmap_getHardwareBuffer`.

## Checking an APK before launch

On a Mac `scripts/compat.py` asks `gles.sh` for the OpenGL ES library a launch would use and says so for Flutter and any library that imports `egl*` (`glesLibrary` in `--json`);
`vk*` imports are a finding of their own. It estimates HostOs.apkAbi from Python's machine architecture (a translated Python may
differ from the JVM). `so-imports.py` reads the loader's `is_system_lib` list from elfloader.c. Every other
DT_NEEDED name must appear in this ABI's directory or the referring library cannot load. The scanner
also shares the import check with `corpus.py`, and reads the shim's names by following `bionic_lookup` to the
`*_lookup` functions it asks and the tables they walk (a new table or lookup needs no change there). An APK library's definitions count even if it might load
later. Missing functions are partial findings because the loader can substitute stubs until called. The
1024 stub slots are process-wide, one per name (later names share stubs), and the scan cannot predict their use. Weak imports may stay null.
Strong imports need another library, a shim entry or a `host-same` row of scripts/native-census.tsv: what the loader binds,
whatever machine the scan runs on. Never load the APK's libraries. Desktop GL exports cannot supply Android GL. The
`glGetString` exception is jnigraphics_lookup's. The scanner checks PT_LOAD alignment and also mirrors
`code_page_conflict` for a 16 KB host, including the GNU RELRO exception. Only overlapping writable data
outside RELRO needs the move on Mac. The test app has both cases in loader-fixture. The scan cannot predict whether
rewriting a particular reference will succeed or whether a missing import will be called.

## Rules
- macOS (16 KB pages) never makes a page writable and executable at once: `mprotect`/`mmap` refuse RWX, and MAP_JIT
  memory is writable or executable per thread, never both (checked: a thread executing a MAP_JIT page it may write
  faults). A 4 KB-aligned `.so` (an NDK before r27) has 16 KB pages holding the end of its code and what lld put
  after it, RELRO first: `elfloader.c` makes such pages read+execute once relocated, which a device's linker does to
  RELRO anyway. Writable `.data`/`.bss` on a page with code (`code_page_conflict`: a RELRO under ~12 KB, as in
  libevent's in a Flipper debug build, or `-z norelro`) is refused by default before anything is mapped: a catchable
  UnsatisfiedLinkError naming the APK entry, the rebuild (16 KB pages) and the switch. `--move-shared-data`
  (`-Dapksim.moveSharedData`, warm launches too; ElfLoader hands it to the native side before each load) moves it
  instead (`plan_data_move`): from its 4 KB page to the end of the image, the file's bytes are copied to pages after
  the image, a multiple of 16 KB on, so low 12 bits stay; the code's adrp (and adr/ldr-literal, if still within 1 MB)
  of moved pages is repointed (`patch_moved_refs`, executable sections only); relocations, symbol lookups and the
  dynamic section go through `at()`; dl_iterate_phdr's view follows the move (program headers, the dynamic section's
  address entries, moved symbols' st_value, then read as they are: `symbols_moved`); .eh_frame's PC-relative
  personality and LSDA pointers and each LSDA's type-table entries (typed catches) are repointed (`move_eh_frame`,
  `move_lsda`). What cannot be repointed (code after the moved data, an adr/ldr out of reach, an unwind pointer it
  cannot rewrite) refuses the library; a failed load gives its range back. A line on stderr names each moved library.
  Opt-in only because references with no relocation and no recognisable instruction cannot all be found: clang's
  relative lookup tables (offsets from a table in .rodata to globals), other link-time offsets in data, address
  differences folded into immediates, a one-past-the-end pointer at the moved boundary, data words in code that look
  like adrp. Each review of the move found another class. `--skip-library NAME` makes the app's
  `System.loadLibrary(NAME)` throw without trying (`ElfLoader.skipped`; not DT_NEEDED or dlopen). Every loader error
  names the library's APK entry (`lib/arm64-v8a/NAME.so`) (issue 137).
- A `.so`'s code pages are mapped from the extracted file (`elfloader.c` `load_segment`), not copied, so pages nothing
  patches stay clean (a large app's WebRTC library: 6.1 of 10.9 MB). macOS refuses `mmap(PROT_EXEC)` of a file but
  allows `mprotect` to read+execute of a private file mapping; if refused, the range is copied as before. Never rewrite
  an extracted `.so` in place (ElfLoader renames a new file over it).
- Nothing may change the process locale once the JVM runs threads: macOS's `setlocale` swaps the global locale under
  any thread in `vsnprintf` (a JIT compiler thread crashed in `localeconv_l` while a standby booted, under load). The
  launcher sets `LC_NUMERIC=en_US.UTF-8` on macOS, the value libandroid_runtime's `JNI_OnLoad` sets, so its
  `setlocale` changes nothing. Check new native libraries for `setlocale` imports (`nm -u`).
