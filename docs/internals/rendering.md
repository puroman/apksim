# Rendering: HWUI, AGSL on Metal, GPU bitmaps, GLES

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Code notes
- The host draws into its own surface. ViewRootImpl never gets a valid surface on which to
  submit its frame commit callbacks. Before each main-looper hardware window's `dispatchOnDraw`,
  take its one-shot list on the main thread (matching `ViewRootImpl.performDraw()` calling
  `captureFrameCommitCallbacks()` before `draw()`). A pending callback forces a raster even in
  lazy mode, `flushRaster` passes `hw.takeCommits(roots)` so already-captured traversal commits
  are not orphaned when a screenshot flushes a recorded frame, and `takeCommits` delivers every
  captured list even if a dialog dismissed before `Host.render`. The raster thread posts the
  batch to the front of the main queue after `syncAndDraw()` (even when `acquireNextImage()`
  returns `null` on a still screen). `scripts/frame-order-check.sh` taps Commit, Late and
  OnDraw on `apksim://frame-order`: Commit registers a second callback and invalidates
  (`draw, commit, draw, next`); Late registers in a message after the traversal recorded a draw
  (`draw, message, draw, commit`); OnDraw registers inside `ViewTreeObserver.OnDrawListener.onDraw`
  and invalidates after 100 ms (`ondraw, draw, draw, commit`). Instrumentation-only draws do not
  use this path.
- `HwRenderer`: Android's real HWUI pipeline (CPU Skia). A window ViewRootImpl did not make hardware accelerated
  (no FLAG_HARDWARE_ACCELERATED: every window of an app targeting API 13 or lower, `android:hardwareAccelerated="false"`)
  has no ThreadedRenderer, so `updateDisplayListIfDirty` records nothing for it and it drew blank; `displayList`
  records it with `View.draw` into a node of its own while it is dirty (the views keep their software path, the canvas
  records), and HWUI draws it with the rest. Test app: `apksim://software` (`SoftwareWindowActivity`,
  `scripts/software-window-check.py`, in `ci-smoke.sh`). Dimming is one layer, drawn just under the top-most drawn window with `FLAG_DIM_BEHIND` at its `dimAmount`, as the window manager's Dimmer keeps it (issue 507). `syncAndDraw` runs on its own thread; the main thread
  waits only for HWUI's sync (the `FrameDrawingCallback`), so recording overlaps raster.
- `SharedSurface` (`surfacewatch NAME`, `native/sharedsurface.m`): after `SimWindow.present`, the frame is copied into a free surface of a ring of four IOSurfaces whose Mach rights went to a host on the same Mac; the host's client is `native/surfaceclient.m`. The raster thread only copies and queues: a writer thread sends. A surface is reused only after the host's `r SEQ` and while no process has it in use; otherwise the frame is dropped and the writer asks for the screen again after 8 ms, backing off to 250 ms, until a surface is free. A watch the instance ends (host not reading, ring refused) closes its connection. docs/shared-surfaces.md.
- `gpu/`: AGSL → Metal. `AgslTranslator` puts uniforms and functions in one MSL struct. `TrackedRuntimeShader`
  renders on the GPU one frame ahead (`submit`/`collect`) and is drawn as a BitmapShader; a shader not drawn for a
  second has its frame collected by `sweep` (each one left behind mid-animation held a full-size Metal texture for
  good: the owner's app grew ~16 MB per visit to a shader screen). One shader drawn at several places in a frame (a
  shared RuntimeShader whose uniforms change between cards) gets a slot per draw site, keyed by the RenderNode and
  its draw's order in the frame, each with two bitmaps (HWUI may still be drawing the last frame's); past 32 draw sites
  of one shader in a window, and in test runs past 32 draws (nothing moves slots on), HWUI's CPU shader
  draws the rest. The slots are free again at each recording of a window (`TrackedRuntimeShader.recording`), not at each
  frame: a window is recorded in its traversal, and `fast-drag` runs ~40 of those before a frame, a screen that nothing shows
  ("Frames that nothing shows") any number; each took a new slot, waiting for the GPU, and then the CPU drew (`gpu-check.py --metal`). A software Canvas (`Canvas(bitmap)`) draws at once and shares one bitmap per shader; a Picture's canvas,
  which records for later, goes to the CPU. A node that does not clip to its bounds is not clipped to them (a glow past
  a card's edge), but a clip the app set inside it still bounds the shaded area (a clip that contains the node's
  bounds, mapped back through the canvas matrix, counts as none); strokes are padded by half their width times the miter limit or sqrt(2) for square caps.
  Self-test `shared+bleed shaders` (three unclipped cards of one shader): mean 0.144 max 2 against HWUI's CPU, the
  bleed edges' sampling. `uniform shader` inputs
  become textures (`AgslChild`: bilinear, transparent outside, as Skia samples an effect's input).
  `GpuRenderNode` (Compose's graphicsLayer nodes) runs `createRuntimeShaderEffect(shader, "content")` on Metal:
  the app's drawing goes into a separate content node, which `HwRenderer.draw` (`beforeSync`, before HWUI syncs)
  rasterizes every frame with its own HardwareRenderer, uploads, shades, and records into the layer as a bitmap.
  Anything it cannot do goes to HWUI's CPU effect as before. `-Dapksim.cpuLayerEffects=true` turns it off for A/B
  runs; `-Dapksim.effectSelfTest=true` compares it with HWUI's CPU result at startup (log: mean diff under 0.12),
  alone and inside a parent as scaled, rotated and nested layers. `shaders` reports `rasters` (open content
  rasters) and `discards`. Memory freed only at GC: HotSpot does not count native memory (Bitmap pixels, renderers)
  towards collecting as ART does, so free native-backed objects eagerly where the code knows they are done.
  `GpuBitmaps`: every `drawBitmap` recorded into a RenderNode (`ShadowGpuRecordingCanvas`, a shadow of
  BaseRecordingCanvas and RecordingCanvas: framework Views such as ImageView and BitmapDrawable backgrounds, Compose's
  drawImage, app code; the src/dst Rect(F), x/y and Matrix overloads) that scales a filtered bitmap onto whole device
  pixels (canvas and Matrix scale+translate only) gets a copy already that size, resampled once on the CPU
  (`GpuNative.resampleCpu`, bilinear in float matching Skia; Metal in 0.95 and earlier), which HWUI then blits 1:1; Skia's CPU bilinear was most of a map screen's frame, and of a 2560x1600
  tablet screen with a full-screen background (raster ~36 → ~2.3 ms, test app `apksim://bitmaps`). Copies are cached
  (96 MB, LRU), and so are the uploaded originals (their own 96 MB); no table holds a Bitmap itself (copies are keyed
  by Skia's process-wide generation ID), so an app drawing a new bitmap every frame keeps nothing alive. They are made for every size asked for in the frame a bitmap is first drawn (a View records its
  background once and HWUI redraws that recording every frame, so it is never asked for twice), then only for a
  size asked for again within 8 frames, so zooms and per-frame content (video) stay on the CPU after their first
  frame. sRGB ARGB_8888 only (other colour spaces and configs stay HWUI's, counted under `config`). A draw off whole pixels is left to HWUI, except a big one (256K device pixels or more: a full-width
  CENTER_CROP header, 1782 x 1002.4) which is snapped to the pixel grid, edges moving half a pixel at most and the size by under 0.2% (for the clipped CENTER_CROP case maxDelta 4 of 255
  against HWUI's own sampling; an unclipped fractional edge becomes a hard one; raster 8.3 → 2.2 ms on `apksim://bitmaps?header=1` in landscape, issue 491;
  `-Dapksim.gpuBitmapsSnap=false` keeps them HWUI's). A copy dropped from the
  cache stays alive in display lists still drawing it. `-Dapksim.gpuBitmaps=false` turns it off; `shaders` shows
  hits and why draws went to HWUI (`small`, `config` by Bitmap.Config, `new`, `budget`, `unaligned`). Metal targets
  are linear (buffer-backed, pooled): reading back a tiled texture made the CPU untile it, ~3 ms per full screen.
- `gpushader.m` & `AgslCpuCompiler`: Metal compute pipelines (`MTLComputeCommandEncoder`, `apksim_kernel`) are the
  default for translated AGSL, writing packed BGRA straight to shared `MTLBuffer`s (`POOL_MAX = 4`, avoiding
  `MTLRenderCommandEncoder`'s ~115 MB Apple Silicon TBDR parameter buffer; ~77-80 ms first shader draw, `nativeTrimPools()`
  releases pools and sets `queue = nil` on idle to drop Metal graphics memory to 0 B). Opt-in `-Dapksim.agslCpu=true`
  on Apple Silicon macOS (outside `apksim beam`) instead compiles the APK's AGSL shader text to native code via
  `clang++` (`AgslTranslator.translateCpu` produces a zero-header 4-wide NEON C++20 `.cpp` file compiled to a `.dylib`
  in the process's private temp directory, unlinked immediately after `dlopen`, with output discarded unless
  `-Dapksim.agslCpu.log=true` so the 10 s `waitFor` timeout covers the whole call; the token filter is a syntax guard,
  not a security boundary). That trades ~310-730 ms on first shader draw (macOS `dlopen` syspolicyd scan on a fresh dylib) for
  **0 B** Metal AGX driver memory (~95 MB lower active shader footprint). `collectView`/`releaseHandle` expose zero-copy
  buffer views to `TrackedRuntimeShader` and `GpuRenderNode` (no persistent 4.5 MB scratch `DirectByteBuffer`s);
  `TrackedRuntimeShader$Slot` double-buffers lazily (only allocating `bitmaps[1]` when `HwRenderer` is still
  rasterizing the prior frame) and drops stale/idle bitmap references for GC.
  `GpuBitmaps.scaled` uses `GpuNative.resampleCpu` (CPU bilinear matching Skia/Metal texel centers) so bitmap-only and
  video screens never initialize Metal's ~76 MB AGX driver context or upload `SOURCES` textures (budget 32 MB), and
  drops its direct scratch buffers via `DirectBuffers.free` (`Unsafe.invokeCleaner`, guarded by `SCRATCH_LOCK`) after 2
  idle frames. `ShadowSimMediaCodec$Decoder` uses a 2-bitmap pool, sizes default input buffers from `w * h`, drops
  pooled bitmap references without recycling in `close()` (so attached views keep their last published frame), and frees
  `rgba` and `input` via `DirectBuffers.free` under per-buffer locks.
- `gl/`: GLES20/30 and EGL14 on a real GLES (ANGLE) for offscreen rendering in test runs (see "GLES").

## What HWUI's CPU pipeline drew again

Robolectric's HWUI redraws the whole screen for every frame (open-work.md "Partial (damage-rect) redraw"), so what a still
part of the screen costs is paid as long as anything on it moves. Three costs were an earlier frame's work done again.
`HwuiPatch` (`native/hwuipatch.c`, `libhwuipatch`, macOS and x86_64 Linux) takes them away by replacing entries of the library's C++
vtables, each found by the function it points to. `-Dapksim.hwui=stock` leaves the library as it is.

- **The layer queue.** `CanvasContext` queues each hardware layer whose content changed, and the pipeline draws the queued
  layers before the frame. `SkiaOpenGLPipeline::draw` and `SkiaVulkanPipeline::draw` then clear the queue;
  `SkiaCpuPipeline::draw` does not (hwui-gpu-spike.md "Two bugs in the shipped library"), so a layer that changed once was
  drawn again in every later frame, and its RenderNode stayed alive. The replacement for `renderLayersImpl`, the one method
  that reads the queue, calls it and clears the queue, as `SkiaPipeline::renderLayers` does. A layer whose content changes in
  each frame is still drawn in each.
- **Blurred masks.** Skia keeps the blur of a rectangle or a round rectangle (`SkMaskCache`), but `Canvas.drawPath` with a
  `BlurMaskFilter` is rasterized to a mask and blurred every time, also when the path is a round rectangle. That is how
  React Native draws `boxShadow` with rounded corners. The blur depends on the mask's coverage, the filter and the matrix
  without its translation, so the replacement for `SkBlurMaskFilterImpl::filterMask` keeps its result by those (128 bits of
  hash for the coverage) and answers with a copy. A mask is stored the second time it is seen, so a shadow that changes in
  each frame costs no memory; at most 16 MB and 128 masks are kept, and one that no frame asked for in 2 s goes when another
  is stored. A path that the clip cuts is rasterized only where the clip, grown by the blur's reach, has it, so a shadow
  that scrolls over the edge of the window, or under a layer drawn in part, was another mask in every frame. Inside the
  clip its blur is that of the whole mask, so the part takes it from a kept mask that has its coverage, at the place it
  has in the whole (the filter is asked about the whole path's bounds just before). Skia rasterizes a path that the clip
  cuts a little differently at round corners; around the pixels that differ the blur is computed anew, of the coverage
  within twice the reach, and a part that differs in more places than a third of it is blurred as before. Only masks
  that `SkMaskFilterBase::filterPath` asks for are taken so, with a reach of 128 px at most, which is how far Skia grows
  the clip. The coverage a mask was made from is kept with it for that. `shaders` ends with the counts
  (`blurred masks: 2258 kept, 0 computed, 1034 KB, cut from a whole one: 310 (120 blurred in places)`).
- **All but a TextureView's new picture** (an animation in OpenGL, a small video). The view records a bitmap of its own
  (`PictureFrames`), and the next picture is copied into it between two frames, so HWUI sees no change and the frame
  repaints only where the last whole frame showed the bitmap. `HwRenderer` marks such a frame by recording a node of one
  pixel; if HWUI's damage is more than that pixel, something else changed too and the whole screen is drawn as always.
  So it is into a buffer that does not have the last frame, after a trim or a resize: the rectangle is given only for the
  reader that drew the frame before, and HWUI takes all of a new surface for damaged besides.
  A view that blurs what is behind it has the whole page in a layer, and so the picture. That layer is left with the old
  picture while nothing the screen shows of it depends on the picture (the filter's own bounds say how far it reaches), and
  is drawn again before the next whole frame. When it does show it, or the picture went through an effect, a group's alpha
  or any other surface, the view is drawn as before for 30 pictures, then this is tried again. So is one that is scaled or
  has a transform, always: the GPU may scale it, into a copy (GpuBitmaps). `shaders` has
  `frames of a picture alone: N, screen buffers: M` (M: the first frame into each buffer is whole, whatever came with it). The pictures of a view that is not shown take the usual way: `invalidate()` does
  nothing for a view that is not visible, where damaging its parent drew a frame of the window for each. An antialiased edge of something over the picture that crosses its border can differ from
  a whole redraw by rounding (up to 10 of 255 in about 70 pixels, seen on one screen), as Skia cuts the shape at the clip.
- **All but the part of a layer that the screen shows.** A view that blurs what is behind it (a `RenderEffect` on a node
  that draws the page again, as blur libraries do from Android 12 on) has the whole page in a layer the size of the window
  and shows the part behind itself. A page that scrolls damages all of each such layer, so with six of them the page was
  drawn seven times a frame. What a frame takes from a layer is noted when the layer's picture is drawn on the screen: where
  it goes, cut by the clip, and what the layer's filter reads for that (the filter's own bounds). The next whole frame draws
  that part of the layer's damage and no more. A frame that takes more than is up to date (the view moved, the layer went
  into another layer, another renderer drew it) is drawn again with the layer whole, which then stays whole for 30 frames.
  A layer with a stretch is drawn whole, and so is every layer once a node got an effect that may read any part of its
  layer: a blur with `TileMode.REPEAT`, an effect that is neither a blur nor a chain of blurs, a backdrop effect. A shape
  that the clip cuts can differ from the whole shape by rounding, as above (one level of 255 in up to 23 pixels of a
  frame, seen on one app), so a layer drawn in part is drawn whole once no frame has done that for 100 ms, in a frame asked
  for when none comes: the screen at rest is the one a whole redraw gives. A layer that frames go on drawing in part
  (something moves on beside what the layer shows) is drawn whole once it was not for 5 s, so none stays in part for good.
  `shaders` ends with `layers drawn in part: N, in part now: N, made whole in motion: N, frames drawn again: N`.

The root of a window is recorded again only when it was invalidated (`HwRenderer.displayList`), as `ThreadedRenderer` does;
it was in every frame, which damaged the whole window.

`scripts/shadow-check.py` (testapks/shadow-fixture) compares both with stock HWUI: the same pixels, no blur computed on a
still screen nor for a shadow that the window cuts, no layer drawn again. `scripts/picture-check.py` (testapks/picture-fixture) takes 120 steps with stock HWUI
and without (scrolling, blurs, layers, effects, windows, the keyboard, dark mode, rotation, a buffer given back when idle): the same pixels after each,
the picture repainted alone where it may be (a step whose pictures came to a new buffer, as on a busy machine where the screen stood still for seconds between two steps, is taken once more), no frame for the pictures of a view that is not visible, layers drawn in part, and one that each frame draws in part made whole. The fields the blur reads (the filter's sigma, style and matrix flag at 12, 16 and 20,
`SkMask`'s) were read in the shipped library's `filterMask`, so only that build is patched, known by its `LC_UUID` on macOS. The stripped x86_64
Linux library is identified by its GNU build ID. `native/linux/hwui.h` also checks all six relocated method pointers
in the read-only tables before installation. Only those data pages are made writable while updating the entries. With
another, HWUI stays as shipped and a line says `HWUI is not patched as expected`; `scripts/hwui-patch-check.py` (a quick
check) fails when Robolectric brings one. More than 128 different path shadows on one screen push each other out, and
none is kept.

On Linux arm64 HWUI stays as shipped. What is left of a path's shadow is its rasterizing, a clip
around the card in some toolkits, and the blend. Elevation shadows are not blurred masks and cost what they did.

## GPU fallbacks and shader profiles

`GpuFallbacks` counts one decision to use HWUI per rejected paint draw, filtered bitmap scale or
effect installation, plus a GPU layer giving up at sync. A display list played again without being
recorded makes no new decision. Empty draws, unfiltered and 1:1 blits and the disabled bitmap path
never try to scale. A shader that never compiled counts on each use. Reusing a GPU result is a hit.
`ShadowGpuRenderEffect` tags blur and chain effects on the effect itself, so an unused one adds nothing.
`ShadowGpuRenderNode` counts changes on plain nodes (including View.setRenderEffect) as `layerPlainNode`.
`GpuRenderNode` counts its own changes, including a CPU effect pending a new recording (`layerWaiting`).
The existing bitmap report groups source upload failures and source budget misses with the copy budget.
The new counts split out `bitmapSource` and `bitmapBudget`. Totals and affected frames include
deliberate CPU choices, such as small icons (`bitmapSmall`), waiting for a repeated size or content
(`bitmapNew`), and `shaderDisabled` on Linux. Use the reasons and frame times together to spot regressions.

Only a rejection takes the counter lock. After beforeSync, one volatile read tells whether there was
work to count for that frame. `frames` reports the interval, `shaders` the totals and `stats` their sum.
Decisions made between syncs (including offscreen draws on workers) count toward the next sync in
the interval. A read before that sync gets the reasons but no affected frame. `selftest gpu` records
a gradient input and a small scale, sets blur and chain effects and a View effect, and checks the counts.
The test's own decisions are visible in the reports.

On Mac, `--jvm -Dapksim.prewarmShaders=record` saves the AGSL sources with positive GPU runs on
normal Host exit. Closing the window and `quit` save the profile. `quit fast` bypasses Host.exit,
and crashes and nonzero exits skip the save. `ShaderProfile` replaces `metal-shaders-v1` in the APK cache atomically (last writer
wins). Most runs first, ties by source, at most 32 programs, 65535 modified UTF-8 bytes each and
256 KiB total. No uniforms, input textures or native code. The source determines the descriptor
(entry points, math mode and BGRA format fixed in gpushader.m). With `=true`, Host validates the
sources as RuntimeShaders and runs this build's translator and compiler before starting the first
activity. A miss compiles on demand as usual. No profile work by default, on Linux or in snapshot mode.

Test app, headless Mac, cold JVM, interleaved three-second Shader tab samples (2026-12-19).
Three runs on the parent averaged 120.0–120.1 fps, p95 10.4–11.8 ms. Three with counters averaged
119.6–120.0 fps, p95 11.2–11.6 ms. Four with the one recorded pipeline prewarmed averaged
120.0 fps, p95 10.3–11.2 ms. Warming took 25–26 ms before the first activity. From sending the tap
to observing a GPU run via `shaders`, 53–67 ms warmed and 70–117 ms on demand. Small samples on a
busy machine, including control and scheduling delays. No claim of a steady-state speedup.

## GLES (offscreen)
`dev.apksim.gl`: android.opengl.GLES20/GLES30/EGL14 on a real GLES 3 in test runs, with `--gles on`, or when
native code has requested GL before Java's first GL call. That last case lets an app pass EGL14 handles to a
native render thread in a plain launch. `NativeWindows.glesDir` signals the request without loading the driver.
`Gl.on` keeps its first decision for the process so handles already handed out keep their meaning.
Use `--gles on` if Java calls GL first and the app loads its native library later. `--gles off` disables both paths.
The library is ANGLE on Metal (native.md "Native EGL": where it
is looked for, `apksim gles install`; `-Dapksim.gles.dir` to choose), the system's libEGL/libGLESv2 on Linux (the image has
Mesa's llvmpipe with `EGL_PLATFORM=surfaceless`: pbuffers, no display server), called through the JDK's foreign function API (hence `--release 22`). `ShadowSimGLES20/30` are generated by
`scripts/gen-gles-shadows.py` from the framework jar's signatures, mapping Java to C as Android's bindings do
(array+offset and Buffer arguments are pointers, an int where another overload has a Buffer is a buffer-object
offset, GLsizeiptr widened to 64 bits); `ShadowSimEGL14` is by hand, and a window surface is a pbuffer of its size
(EGL has no window here; "Window surfaces" below says how its frames reach the view). So `eglChooseConfig` asks the real EGL for pbuffer configs where the app asked
for window ones or named no surface type (EGL's default is windows), and drops `EGL_RECORDABLE_ANDROID`: Mesa's
surfaceless platform has no window configs, and WebRTC's `EglBase.create()` threw "Unable to find any matching EGL
config" in every journey that showed a live camera. On a Mac `eglGetDisplay` asks for ANGLE's Metal display
(`eglGetPlatformDisplayEXT`): the default one is desktop OpenGL (CGL), which remembers the threads its one context is
current on by the thread's address and is never told that a thread ended, so a new thread at an old address was taken to
have the context and its `eglCreatePbufferSurface` wrote through freed memory (`rx::PbufferSurfaceCGL::initialize` in
the crash report). ExoPlayer's placeholder surface has a thread per player, and a suite of players died at a random
one; `GlesTest` makes pbuffers on 180 threads in turn.
ANGLE's Metal display has a race of its own: its sampler states (`rx::mtl::StateCache::getSamplerState`) are in an unlocked
map that all its contexts share, and a context's first `glClear` puts one there. Two threads doing so at once freed
the empty map's static table ("pointer being freed was not allocated", signal 6) or wrote past the new one (SIGSEGV): `GlesTest` died so
once in 116 runs of the suite, less than half a second after its process first used GL. So on a Mac `Gl.call` makes one call at a time (a lock), but waits
without it: `glFinish` and `glClientWaitSync` flush under the lock and then wait outside it (the flush can use those maps
too). Measured 2026-12-20 with three threads that clear at once on a new display, through `Gl`, 60 rounds a process, old and new interleaved:
22 of 500 processes died before, 0 of 500 after. In C, with GuardMalloc (`DYLD_INSERT_LIBRARIES=/usr/lib/libgmalloc.dylib`), one round a process: 38 of 100 without a
lock around `glClear`, 0 of 100 with it. `scripts/check-gles-race.sh` (by hand, on a Mac) runs the first of these. The lock is native (`gl_lock`, jnigraphics.c), as
native code's GL calls take it too (below). Outside it: native `glGetString`, which only reads strings ANGLE made with the context. Not done: `eglWaitClient` and `eglWaitGL` keep the lock, for as long as ANGLE waits in them (not measured); `glReadPixels` holds the lock while it waits for the GPU, so other GL threads wait too,
and so does a `glFlush` (also the one before `glFinish`) after a `glWaitSync` on a fence whose context has not flushed it: ANGLE gives up on that after 5 s,
with or without the lock, but with it an unrelated context's `glClear` waits those 5 s too (without it, it returned at once). On Linux Mesa is called without a lock.
macOS stops writing a program's crash reports when there are many of them (that run's abort left none): what it found is then only in the unified log
(`/usr/bin/log show --predicate 'process == "ReportCrash"'`: "ASI found", "Log limit exceeded").
Without a library the shadows fall back to Robolectric's stand-ins.
**GL from the app's native code** (issues 811 and 897; a context native code makes itself: native.md "Native EGL", the same path):
a context that Java's EGL makes current is current in ANGLE or Mesa for the thread, so native code there can call the same library. `ShadowSimEGL14` tells `jnigraphics.c` at each successful
make-current (`Gl.current`: `glGetString`'s and `eglGetProcAddress`'s addresses) and clears it on unbind or release. A stand-in context of Java's, or its unbinding, leaves
one that native code made current alone.
- *Which functions*: every `gl*` one the library has, extensions too, by import, by `dlsym` and by native
  `eglGetProcAddress` (which `dlsym` finds too). An import is bound when its library loads, perhaps before Java has touched GL, so it stays a
  `missing_stub` (native.md): on a thread with a real context the stub calls the library's function (looked up at
  its first call, `gles_target`), on any other it fails as before. `dlsym` and `eglGetProcAddress` give that stub once a real
  context has been current, else NULL; with native EGL (native.md) at any time, loading the library for the first. Linux's libEGL is libglvnd's, whose `eglGetProcAddress` answers any `gl*` name with a
  function that does nothing: there a name must be one `libGLESv2` exports (OpenGL ES 3.2) or end as an extension's does
  (`gles_function`). A vendor function Mesa lacks is still found and does nothing, without a log line or zeroed results, so
  the extension list decides, as EGL's specification has it. Nothing is loaded or looked up for an app that makes no GL call.
- *Arguments on a Mac* (`gles_enter`): Apple's convention wants a GLboolean extended to an int, where Android's leaves the rest
  of the register as it was, and packs stack arguments, where Android gives each eight bytes (`glTexSubImage3D`'s eleven,
  `glBlitFramebuffer`'s ten). `native/gles_abi.h` lists the functions this is about, from the NDK's headers
  (`scripts/gen-ndk-returns.py`).
- *The lock on a Mac* is Java's and native code's together, with the exceptions for `glFinish` and `glClientWaitSync` on both sides, and for native code `eglWaitClient`, `eglWaitGL` and `eglClientWaitSync` too. A
  native call waits 2 s for it and then goes ahead: inside `GetPrimitiveArrayCritical` it holds off the garbage
  collection that the lock's holder, in Java, may be waiting for.
- *With the stand-in* (Java chose it first, `--gles off`, or no library) native code gets no extensions, no error and NULL (with native EGL, functions that need a context of its own), as Java does, and a
  labelled `glGetString(GL_VERSION)`. macOS's desktop GL entry points assume a CGL context and crashed: `bionic_lookup`
  never binds them.
- *Checks*: `GlesTest` (`glesfixture.c`: version, extensions and errors against Java's, a draw with calls of each shape on a pbuffer,
  into a TextureView's window, three threads at once, unbinding, a thread without a context, a name no library has); `native-stubs-check.py` (arguments and the lock, against a pretend
  library, also where there is no GLES); the issue's app, built from its source: 93 extensions with `--gles on`, 0 and NULL without.
- *Not done*: OpenGL ES 1's
  functions (ANGLE has them in another library, untried; Linux's `libGLESv2` has none); on a Mac, an extension function the NDK's headers lack (ANGLE's own) with a byte or packed stack
  arguments. Not compared with a device.
The legacy `javax.microedition.khronos.egl.EGL10` (`EGLContext.getEGL()`) works too (issue 574): apksim.jar carries its
own `com.google.android.gles_jni.EGLImpl` and `EGLContextImpl` ahead of the framework's (that jar's EGLImpl is not
instrumented, so its natives cannot be shadowed, and its class initializer, like GLImpl's, called one nothing
implements: touching EGL10 ended the app). EGLImpl is EGL10 over `android.opengl.EGL14`, so a real EGL where
`ShadowSimEGL14` has one and Robolectric's stand-ins otherwise; a window surface is EGL14's pbuffer (512 square for a SurfaceTexture no
view shows: its default buffer size is not read). `EGLContext.getGL()`, and so the `GL10` a GLSurfaceView hands its renderer, is apksim's
`GLImpl`, generated by `gen-gles-shadows.py` from the five GL10/GL11 interfaces: the 74 methods GLES20 has with the same signature go there
(libGDX reads its version from it before anything else, and ended with a NullPointerException while it was null), and the 176
that are OpenGL ES 1's own do nothing and log `called unimplemented OpenGL ES API`, once each. Not done: pixmap surfaces, `eglCopyBuffers`. `GlesTest`
renders through it.
GLSurfaceView (issue 898) runs its own code on `ShadowSimSurfaceView`'s surface in running instances: the GL thread makes
its context when the surface comes up, and the renderer's three callbacks run, through onPause and onResume. With the stand-in
the view stays blank. With real GL, ANGLE or Mesa draws and the view shows it (next section).
- `eglSwapBuffers` of a window a view shows (a SurfaceHolder, or the Surface or SurfaceTexture of a SurfaceView or
  TextureView) waits for the display (`awaitDisplay`, the instance's `--max-fps`): a pbuffer's returns at once, so a
  view in its default continuous mode would keep a core busy. A video encoder's, an ImageReader's or a lone
  SurfaceTexture's does not wait.
- The stand-in's configs answer `eglGetConfigAttrib` with what `eglChooseConfig` was asked for, and as a device's do about
  the surface type, ES versions, id and buffer size (`standInAttribute`). On a real EGL a pbuffer config says it draws
  into windows too, as it does here. A context without a
  client version is made (GLSurfaceView's defaults for both failed: "No config chosen", then a NullPointerException).
- A config chosen for an alpha size of exactly 0 says it has none. ANGLE's all have alpha, and GLSurfaceView's default
  chooser takes only one without.
- Test runs keep Robolectric's SurfaceHolder, so there no surface comes up and the renderer is not called.
- Not done: OpenGL ES 1's own functions, so a renderer that draws with the matrix stack and vertex arrays runs but shows only what it clears.
`scripts/replaced-class-check.sh`.

### The emulator's ANGLE

`native/msaaresolve.c` (Apple Silicon Macs; issue 1141: Rive's views stayed blank) works around two bugs of the ANGLE that the Android
SDK's emulator ships (2.1.1, git hash fbf66f49c7cc, in 37.1.11, 37.3.10 and the beta 37.4.5). Seen in the Metal passes it makes and in the pixels; its source at that hash is not public:
- *After an invalidate* the next render pass does not store the attachments that were named: what is drawn is gone for a resolve, for a
  draw that samples the texture and, for depth, for the depth test of a later pass, multisampled or not (`glReadPixels` still had the colour). So `glInvalidateFramebuffer`,
  `glInvalidateSubFramebuffer` and `glDiscardFramebufferEXT` get no attachments. An invalidate is a hint, so an app sees no difference. A
  call with a wrong attachment goes on as it is, for its error. Depth and stencil too: passed on, a framebuffer whose depth was invalidated, cleared and
  drawn had lost it once another framebuffer had been drawn into. Leaving them out costs little: a 2000x2000 frame that invalidates them at its end took 110 to 122 µs, against 100 to 116 with them passed on, and at 4x 900 µs either way.
- *Another framebuffer bound for drawing* loses a multisampled one's samples, depth and stencil: the pass is not stored, and the next one there
  loads nothing, so drawing on starts from nothing. Every resolve does that, as its target is bound, but it needs no `glBlitFramebuffer`. So `glBindFramebuffer` makes a
  `glFlush` before it leaves a multisampled framebuffer (then the pass is stored) and attaches the same renderbuffers again when it comes to one
  (then the next pass loads them).
- *Where*: `gles_function` (native code) and `Gl.handle` (Java) ask `msaaresolve_function` for what takes the place of the library's function, once per name; all other
  names never reach it. Nothing is noted between calls: the wrapper asks the library what is bound and attached, so contexts, threads and
  shared renderbuffers need no care.
- *Only for that library*, by the hash in `GL_VERSION`. A test of the behaviour would need a context of its own and work for the GPU in each process that
  resolves. If another build has the bugs, the two tests below fail with it. A newer ANGLE (Electron's, `APKSIM_GLES_DIR`) passes them without this.
- *What it costs* (M4 Pro, a busy machine): an invalidate 80 ns (26 before), a `glBindFramebuffer` 0.2 µs (0.02 before), 0.5 µs of a multisampled one. The flush sends a
  command buffer, and storing the samples is work for the GPU that the library left out: a 2000x2000 frame at 4x took 900 µs, 225 without this (and wrong), 630 with the newer ANGLE. With another library one branch.
- *Tried and not enough*: toggling `glReadBuffer` or `glDrawBuffers` in the place of attaching again; skipping the
  invalidates of multisampled framebuffers only (Rive's tessellation texture is invalidated too, and both views stayed nearly blank); a flush and attaching
  again around `glBlitFramebuffer`, which misses a framebuffer that is left for another with no resolve, and one of two that share a renderbuffer.
- *Checks*: `aMultisampledFramebufferKeepsWhatIsDrawn` in `NativeEglTest` (`eglfixture.c`) and `GlesTest`; without any one of the parts (the invalidates, those of depth
  alone, the flush, attaching again, `Gl.handle`) one of them fails. `native-loader-check.sh` runs both, so CI's `mac-native` does, and prints which ANGLE that Mac has; the image's run of `GlesTest` is on Mesa. Rive 11.10.0's
  sample, two views: as many pixels that are not 0 in every frame as with the newer ANGLE, also after home and resume, `recreate`, a rotation, lock and unlock.
- *Not done*: a multisampled framebuffer still loses what it had when it stays bound while another context (or none) is made current on its thread, and a renderbuffer
  when it is detached from it, or it is deleted, while it is bound. A multisampled default framebuffer (an EGL config with samples) loses it when another is
  bound, as for a resolve: its attachments cannot be attached again. The first resolve is right. A renderbuffer deleted while it is attached to a framebuffer that is not bound is not
  attached again, and if a new renderbuffer has got its name, that one is attached in its place.
- With Electron's ANGLE, contexts of several threads whose calls alternate block for ever in Metal's `waitUntilCompleted` or draw nothing, also in a program without apksim:
  `NativeEglTest.multisampledFramebuffersOnSeveralThreads` fails with it and `GlesTest.nativeCodeDrawsInTheContextJavaMadeCurrent` hangs.

### Window surfaces

`video.EglWindow` (issue 900): an EGL window surface on a TextureView or SurfaceView (the view, its holder, its Surface or its
SurfaceTexture; `EGL14`, `EGL10` and GLSurfaceView all end in `ShadowSimEGL14`). After a successful `eglSwapBuffers`,
`swapped(HANDLE)` reads the pbuffer with `glReadPixels` on the thread that swapped and publishes a Bitmap through `VideoSurfaces`,
so the view, `shot`, recordings and the browser stream have it. The handle and the current context are all it needs, so another
way to swap (a library's own `eglSwapBuffers`) can end there too. Windows native code makes itself are shown by `nativegl.c` instead (native.md "Native EGL").
- *Size*: the texture's buffer size (`setDefaultBufferSize`, `setFixedSize`), else the view's. When that changed, the first swap
  after it makes a pbuffer of the new size current, as a device's window takes it with its next buffer. The app keeps its handle:
  that is the first pbuffer's, which lives until `eglDestroySurface` so that no other surface gets its address.
- *Its size before the first draw*: ANGLE on Metal makes a pbuffer's pixels with the first draw or read. Until then it is 0 by 0,
  for `eglQuerySurface`, for a new context's viewport and for a scissored `glClear`, which draws nothing. `makePixels`
  reads a pixel of each window's pbuffer as it is made. An app's own pbuffers (`eglCreatePbufferSurface`) still start that way.
- *Pixels*: GL's rows start at the bottom. The colours go in as they are, premultiplied, as a device composites them. Alpha is
  made opaque for an opaque view (`TextureView.setOpaque`; a SurfaceView until `SurfaceHolder.setFormat` asks for alpha) and for a
  config chosen with an alpha size of 0.
- *The app's GL state* is put back: the read framebuffer, its read buffer, the pack buffer and the pack parameters, and the read
  surface when it is not the draw surface. The context's version is read from `GL_VERSION`: asking an ES 2 context for
  `GL_MAJOR_VERSION` would leave the app a GL error. The thread keeps its context throughout, a resize only changes the
  surface under it, so `Gl.current` needs no telling; `makePixels`' context is current on a thread of its own only. Each GL
  call takes the lock on a Mac by itself (`Gl.call`), so other threads' calls go in between.
- *Native drawing*: what a library draws in the context Java made current goes into the same pbuffer, so the view shows it after
  Java's `eglSwapBuffers`: seen on a Mac with a GLSurfaceView whose renderer draws in C, and with a TextureView, also after a resize
  and with the library's own framebuffer left bound. When the native thread itself calls `eglSwapBuffers`,
  `nativegl.c` calls the same `EglWindow.beforeSwap` and, on success, `swapped` on that thread. The first Java window
  registers those callbacks. Its first pbuffer remains the app's handle through resizes. Native binds and queries
  resolve the current pbuffer, and `eglGetCurrentSurface` translates it back. Neither lock is held across Java calls.
- *eglTerminate* closes the display's windows only when its last user leaves (native.md: the count is Java's and native code's
  together), whichever side that is (`e_terminate`, `NativeWindows.displayEnded`). `GlesTest.aViewsWindowOutlivesAnotherUsersEglTerminate`,
  `NativeEglTest.javasWindowGoesWithTheDisplayNativeCodeEnds`.
- *The pictures* are four in rotation (`PicturePool`, native code's windows too), under `VideoSurfaces`' pins (media.md): one that a view or a display list still reads is passed
  over, or replaced when all are read. One replaced or resized is recycled after its last reader, as all are when the window is
  destroyed; the last one stays until its view goes.
- *Every frame is read*, none dropped to save time: an app that draws on demand would lose its last one. Swaps are paced to the
  display before that (above): the grid of swaps goes on unless one came a whole interval late, so a sleep that ends a few ms
  late (3-7 ms on a busy Mac) does not add up. With a restart at 4 ms a view that draws all the time had 48 frames a second
  at a cap of 60.
- *While nothing shows the screen* (`Host.unseen`: headless with no stream, recording or shared surface, "Frames that nothing
  shows" below) a view's frame is kept and not read. `keep` copies it at the swap into a texture of the app's context, on the
  GPU (`glCopyTexSubImage2D`, then `glFlush`), with the read framebuffer, read buffer and texture binding put back. The window's
  own buffer stays as it is, so an app that draws over its last frame (`EGL_SWAP_BEHAVIOR` `EGL_BUFFER_PRESERVED`) sees no
  difference; two buffers swapped in turn would not do for it. What wants the view's picture (`VideoSurfaces.picture` and
  `withPicture`: `TextureView.getBitmap`, a software draw, and `readAll` before any frame that is drawn) has the last frame
  read then (`latest`): by a context of the window's own, which shares the app's textures, on a thread of its own, so the
  app's thread and context are not needed. That context lives until the window closes, so the last frame outlives the
  app's context; a window that closes, or whose display may end (`on`, before an `eglTerminate`), has it read first
  (`settle`). The texture's name is one no `glGenTextures` gives out, so another context that swaps the window has it
  only if it shares it (`glIsTexture`), and gets one of its own otherwise. The first frame kept is read at once: if that
  fails, or the context is OpenGL ES 1, or the buffer is multisampled, or making the texture left a GL error, the
  window's frames are read at each swap as before (`readEach`). Measured on an M-series Mac, a TextureView about 230 px square
  on a 1080 by 2400 screen, drawn 110-120 times a second from JavaScript: 51% of a core with every frame read and drawn,
  18% so (15% in a quiet minute), of which the app's own threads are a third.
- *The main thread* is told once of the frames that came since it last heard (`VideoSurfaces.publish`, for video and the camera
  too): the view shows the latest. The post goes through a Handler of apksim's own. An app can clear its view's
  (`View.getHandler`), and with a post lost there the view heard of no later frame.
- *Test runs*: a TextureView shows its frames. A SurfaceView or GLSurfaceView does not: no surface comes up there, so
  Robolectric's SurfaceHolder tells its callbacks nothing and its `getSurface()` is never valid (nor null, media.md).
  Swaps are paced there too, because an idle wait (`waitForIdleSync`) ends only when the main thread has nothing due. With an unpaced thread drawing into a 200 by 200 view and 4 ms of the app's own work for each frame it
  went on for thousands of frames. A screen whose frame takes longer than the display's (8 ms) can still hold it up:
  `--max-fps 30` leaves more room.
- A surface whose view is gone is not read. After `eglDestroySurface` the view keeps its last picture.
- Checked by `EglPictureActivity` and `GlActivity` of `replaced-class-fixture` (`scripts/replaced-class-check.sh`, `--gles on`), and
  in a test run by `ReplacedClassesTest.anIdleWaitEndsWhileAViewIsDrawnAllTheTime` and `GlesTest` (`aViewShowsWhatNativeCodeDraws`,
  `aPictureBeingReadIsNotDrawnInto`).
- An encoder's Surface (MediaCodec's, MediaRecorder's) has its frames read the same way, opaque and with the time `eglPresentationTimeANDROID` gave
  (media.md "Encoders"). Its swaps wait for the encoder, not for the display.
- Not done: frames that Java's EGL draws into an ImageReader's Surface, or that of a SurfaceTexture read with `updateTexImage` (issue 1146; native EGL's arrive, and so do a Canvas's and a decoder's);
  surfaces of a `TextureView.setSurfaceTexture`.

### Visible GLES and native EGL plan

[Roadmap and acceptance tests](../public-roadmap.md#visible-gles-and-native-egl). Proposed steps,
keeping the existing HWUI pipeline and loading graphics libraries only when needed. Steps 2 and 3 are done for
native code, with a readback of its own (native.md "Native EGL").

1. **Present a window frame** (issue 900): done for Java's `eglSwapBuffers`, whoever drew, with a readback at each swap ("Window surfaces").
2. **Share surface ownership** (issue 899). Give `ANativeWindow_fromSurface` a reference-counted
   handle with dimensions, format, stride and buffer geometry. Exercise lock and unlock-and-post
   without EGL first. Bound the buffers in flight, release them after the last reader and reject
   stale posts after detach. Stress resize, context loss and teardown alongside video playback.
3. **Expose EGL to APK libraries.** GLES calls in a context Java made current are done (issue 897, "GL from
   the app's native code"). Route the EGL imports through the same backend as Java. Adapt window configs
   and swaps, and tell `jnigraphics.c` of a context that native code makes current. Trace
   `eglCreateImageKHR` and `eglDestroyImageKHR` when an app uses EGL images. Run the
   existing offscreen, WebRTC and concurrent context checks on the applicable hosts.
4. **Measure presentation separately.** The [HWUI experiment](hwui-gpu-spike.md) measured
   9–11 ms for ANGLE readback in a different workload. Measure the new path against the 8.33 ms
   budget at 120 Hz. Probe the shipped ANGLE for `EGL_ANGLE_iosurface_client_buffer`, then compare
   synchronized IOSurface buffers and Metal composition with readback. Check capture parity,
   p95 frame intervals, missed presentations and idle and peak memory. Retain a headless Mesa
   path. Check unrelated launches and UI suites against the same build without the change.
5. **Validate Flutter release APKs.** LocalSend, Trudido, Sossoldi and TU Expense reach their first screen on a Mac and in the Linux image and
   take a tap (native.md "Flutter", which lists what is missing). `flutter-check.py` exercises text, scrolling and
   accessibility on `testapks/flutter-fixture`, and LocalSend's journey passes. Next: animations and scrolling at 120 Hz,
   then the other three pinned journeys.

## Frames that nothing shows

Headless, with no stream (`FrameStream`), screen recording, shared surface or window, a frame is recorded and not drawn
(`Host.deferRaster`, `HwRenderer.recordOnly`): the app's traversal, its draw callbacks and its display lists are as always, and
HWUI rasterizes nothing. What asks for pixels draws the last frame first (`flushRaster`: `shot`, `UiAutomation.takeScreenshot`,
`adb screencap`, a skin's screenshot, a stream as it starts). A view's GL frames are kept on the GPU meanwhile ("Window
surfaces"). This was `-Dapksim.lazyRaster=true`, for crawls; it is the default now, and `-Dapksim.lazyRaster=false` draws every
frame (read at each frame: a standby has its launch's options only from the hand-off on).
- `fps` and `frames` measure drawn frames, so the first of them makes every frame drawn from then on (`Host.measured`).
  `stats`' `frames=` counts recorded frames too.
- What takes the frames `HwRenderer` presents is what `deferRaster` asks for: the window, `FrameStream`, `SharedSurface`,
  `FlightRecorder.screen` and `MjpegRecorder` (`record start` headless, `adb screenrecord`: without it a recording begun on
  such a screen had no frames). `stats` says how many frames were drawn (`drawn=`) and what became of the views' GL frames
  (`glFrames=READ/KEPT/LATER`: read at their swap, kept, and of those read later). `scripts/kept-frame-check.py`
  (testapks/glframe-fixture) takes each of them, and `surfacewatch-check.sh` a late watcher of a still screen.
- `picture-check.py` and `shadow-check.py` count drawn frames and run with `-Dapksim.lazyRaster=false`; `picture-check.py
  --unseen` compares the screens with the default, where each screenshot draws the pictures that came since the last.
- A frame nobody sees may start late: `parkPrecisely` sleeps once to its vsync and does not spin for the last 0.25 ms. The
  window's `ThreadedRenderer` is not told of a pending frame (`ShadowSimViewRootImpl.notifyRendererOfFramePending`): it
  has no surface here, and each scheduled traversal woke its thread for nothing.

## Rules
- **Native memory counts towards collection** (`NativeMemory`, running instances on macOS via `phys_footprint` and on
  Linux via `RssAnon` from `/proc/self/status` plus `HeapTrim.trimMalloc()`, from 2 s after the
  first frame). HotSpot never counts a Bitmap's pixels or HWUI's buffers, which a Cleaner frees only once the Java object
  is collected: flinging the test app's `apksim://bitmaps?list=1` (a new 720x400 bitmap per bound row) reached 8.5 GB
  and stayed at 6.2 GB idle, since a scroll allocates too little Java heap to fill the 64 MB young generation. Its
  shadow of `VMRuntime` gets what `NativeAllocationRegistry` reports (every allocation of 300 KB or more, every 384th
  smaller one) and reads the footprint, at most every 5 ms; past `-Dapksim.nativeGcMB` (64; 0 off; cold launches
  only, a standby reads it at boot) above what the last collection left, a thread `apksim-native-gc` runs a young
  collection (HeapTrim's eden fill), and a full one (at most every 2 s) when the young one freed under a quarter of
  that or what young ones leave has added up to twice it. A collection that frees nothing doubles the threshold (up to
  8 times). 25 flings, two interleaved pairs (2026-12-12, cold, headless): peak 521-559 MB against 2.6-5.0 GB, idle
  after 476-512 MB against 4.8-7.3 GB, 113 fps average and p95 13.2-13.3 ms against 97-102 fps and 18-21.5 ms (the
  footprint without it is what slows frames: page faults and memory pressure). The full collections show as single
  frames of up to ~70 ms; an app that legitimately grows by 64 MB and more after its first frame (data, a picture
  cache) pays up to four of them (+64, +128, +256, +512 MB) until the threshold has doubled past its growth. `-Dapksim.nativeGc.log=true` prints each collection.
- Some apps step their shader clocks at 30 Hz on purpose (the owner's does): idle shader screens at 30-60 fps can be
  by design. Measure 120 fps on interactions or the test app's Shader tab.
- A RenderNode whose last parent goes away (removed from every renderer's tree, or its renderer destroyed) loses its
  display list in HWUI and draws nothing until recorded again. `GpuRenderNode` closes a content raster only a frame
  after the content is drawn in the screen's tree again; destroying a HardwareRenderer also deletes the display lists
  of everything it draws, so it empties its root first.
