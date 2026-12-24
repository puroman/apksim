# HWUI on the GPU: the spike's result (B0, 2026-12-13)

Agent reference notes. This is the written go/no-go that track B of the gaps plan asks for before any of B1-B3
starts. The plan is `docs/gaps-plan.md` in pull request 772, not on main when this was written, so what it asks is
repeated here. The spike's code is on the branch `t3/hwui-gpu-spike`, pushed and not for merging.

The plan: HWUI moves from its CPU pipeline to a GPU one, by (a) `SkiaOpenGLPipeline` on ANGLE or (b) a small Metal
pipeline on Skia's Metal backend, and go only if all four hold: frame times at least as good as today's on the test
app's Shader tab and an effect-heavy screen of the owner's app, and better on busy full-screen frames; idle
footprint within +20 MB of today's; a first frame no later; pictures within the tolerance `diff` uses. After a go
come B1 (a surface the window shows without a copy), B2 (GPU or CPU chosen at start) and B3 (removing apksim's own
Metal paths). The plan's fallback is to keep the CPU pipeline and move raster to a second thread.

## Result

**No-go as the plan words it.** The four criteria do not all hold, and one part of the spike could not be done:

- **`SkiaOpenGLPipeline` on ANGLE: no-go.** At rest it keeps 37-48 MB more than a CPU surface (the limit is +20),
  it is about twice as slow as Metal on shader frames, its first frame costs 0.2-0.6 s without a program cache,
  and reading a frame back through it costs 9-11 ms, so it needs the zero-copy surface before it shows anything.
  It is also not "the least new code": the pipeline and `EglManager` are Android-only sources (below).
- **A Metal pipeline on Skia's Metal backend: the frame-time criterion holds, the others do not, or are not shown.**
  Raster-thread time on the owner's effect screens falls from 5-9 ms to 0.8-1.3 ms. Against that: any process that
  draws with Metal holds 112-132 MB more (118 MB for a phone-size target) while frames are drawn and for about 5 s
  after, on every screen (today
  only where an AGSL shader runs); the first frame is 36-90 ms later unless a standby makes the context and a shader
  cache is on disk, and 160-385 ms later the first time a shader is ever seen; pictures are never bit-exact.
- **The library was not built.** `libandroid_runtime` with a GPU pipeline needs a partial AOSP checkout and a Soong
  host build. Free disk on this Mac fell from 67 GB to 38 GB during the spike, from other sessions (the spike's own
  files are 2 GB), so the fetch was not started: see "The library build". Every GPU figure here is therefore from
  replaying frames HWUI recorded, through the same Skia revision, not from HWUI drawing on the GPU inside apksim.

What would change the answer: the owner accepting ~120 MB more while a screen animates, and a machine with room
for the build, to get the two figures a replay cannot give (footprint and first frame inside a real instance).
Without both, the fallback stands (last section).

One finding changes the plan's premise. On the test app's scroll screens today's raster is 0.4-1.3 ms a frame, and
12-23% of frames are still off the 120 Hz grid (headless). Raster time does not hold those frames back, so a GPU
pipeline would not put them on the grid. The 5-9 ms rasters are the owner's effect screens only.

## What the shipped library is

`work/runtime/libandroid_runtime.dylib` is not built here: `scripts/prepare-runtime.sh` unpacks it from
the framework jar (at the time of this spike `android-all-instrumented-16-robolectric-13921718-i7.jar`,
`native/mac/aarch64/`, 18 MB, everything linked in statically, 327 exported symbols). It has no GPU code at all:

- Skia's Ganesh sources are in `external/skia/Android.bp`'s `android:` block only; the `darwin:` block adds four
  files (a codec, debug output, an image generator, file access).
- HWUI's host variant is built with `-DHWUI_NULL_GPU` and `platform/host/` stand-ins for `RenderThread`,
  `CacheManager`, `Readback` and `ReliableSurface` (`RenderThread::requireGlContext()` is empty), and of the
  pipelines only `SkiaCpuPipeline`, which wraps the `ANativeWindow` buffer's pixels in a raster `SkSurface`.
  `SkiaOpenGLPipeline.cpp`, `SkiaGpuPipeline.cpp`, `EglManager.cpp`, `ShaderCache.cpp`, `LayerDrawable.cpp` and the
  real `CacheManager` are in the `android:` source list and lean on libgui, libui, `AHardwareBuffer`, sync fences
  and Android's EGL extensions, none of which the host build has.

So a GPU pipeline on the Mac is new host code in either flavour: a `GrDirectContext` in the host `RenderThread`, a
real cache manager, and a pipeline modelled on `SkiaCpuPipeline` that draws into a GPU surface. ANGLE saves none of
it.

**The revision.** The jar's `build.prop` says `ro.build.id=BLR2.250402.052`, security patch 2025-06-05: an internal
branch with no public tag. The closest public tags are `android-16.0.0_r1` to `_r4`. Checked against `_r1`:
`external/skia` is milestone 136, and pictures the shipped library writes are format 108, that tree's current one;
`scripts/spike/jni-drift.py` finds every `JNINativeMethod` name and signature of `libs/hwui/jni` in the shipped
library except 34 of 910, all in files the host build leaves out (`Movie`, `pdf/`, `TextureLayer`,
`GraphicsStatsService`). `core/jni` was not compared this way (most of it is not in the host build either): a
rebuilt library's tables must be checked against the jar's classes when it exists.

## How it was measured

1. `skp DIR N` (spike branch, `HwRenderer.capture`): `HardwareRenderer.setPictureCaptureCallback` hands over each
   frame HWUI draws as an `SkPicture`, written with `Picture.writeToStream`. Captures run with apksim's own Metal
   paths off (`-Dapksim.noGpu=true -Dapksim.cpuLayerEffects=true -Dapksim.gpuBitmaps=false`), so the picture holds
   what HWUI would draw by itself: runtime shaders as `SkRuntimeEffect`s, effect layers, unscaled bitmaps.
2. Skia from `external/skia` at `android-16.0.0_r1`, built standalone for macOS arm64 with gn (raster, Ganesh GL
   for GLES, Ganesh Metal; FreeType; Android's text gamma and legacy-blur defines in a stand-in `SkUserConfig.h`).
3. `native/spike/skpbench.mm` replays a folder of frames on one backend per process: `raster` (what
   `SkiaCpuPipeline` does), `metal`, or `angle` (GLES 3 from the Android SDK emulator's ANGLE, Metal renderer, the
   one `gl/` uses), with HWUI's `GrContextOptions` and cache budget. Frames start on a 120 Hz grid (`--pace-ms`),
   each is timed until the GPU has finished it, and the footprint is `phys_footprint`.

The replay is faithful where it can be checked: pure-CPU Skia on the Shader tab is 214 ms a frame in the replay and
219-257 ms in the instance; the home screen's scroll is 1.25 ms in the replay and 1.27 ms in the instance. It
differs from a real GPU pipeline in three ways: HWUI's own per-frame work (sync, buffer queue) is not in it, about
1.5 ms on the Shader tab today and the same for any pipeline; a layer's content is drawn inline and its result
arrives as an image, so layer render targets are not exercised and each captured frame's layer images stay cached
(the replay's running footprints on layered screens are too high); and damage is the full screen.

Machine: M4 Pro, 12 cores, 24 GB, macOS 26.1, load average 2-10 from other sessions. Phone size, 822x1782.

## Frame times

Milliseconds per frame, median of two paced runs where two were made (p95 in brackets).

| Screen | Today, in the instance (`fps`: raster) | Skia CPU alone | Metal | ANGLE |
|---|---|---|---|---|
| Test app, Shader tab | 3.0-3.1, plus 0.4-0.5 of apksim's Metal shader on the main thread | 214 | 2.1-2.3 (2.2-3.1) | 3.8-4.3 (4.7-6.2) |
| Owner's app, a weather screen (several shaders, effect layers) | 5.9-8.7 | 544 | 1.2-1.3 (1.4-1.7) | 2.1-2.3 (2.3-2.4) |
| Owner's app, a map screen's full-screen shader | 4.9-5.3 | 654 | 0.8 (0.9-1.0) | 0.8 (0.9) |
| Test app, home scroll | 1.27 | 1.25 | 1.5 (3.9) | 1.15 (1.5) |
| Test app, `apksim://bitmaps?header=1` scroll | 0.36 | 0.87 | 0.66 | 0.68 |

- The owner's two screens are the busy full-screen frames, and there the GPU is 4.5-7 times faster. Both run at
  30 fps by the app's own choice of shader clock, so the gain is headroom, not a higher frame rate on these two.
- The Shader tab is a draw. One extra capture, the only one made with apksim's Metal paths on (three of today's
  own frames, where the shader arrives as a bitmap), replays on the CPU in 1.5 ms: the instance's 3.0 includes
  HWUI's overhead. Beside that, the instance's `fps` shows 0.45 ms of apksim's Metal shader a frame ahead. Metal
  takes 2.1 ms with the shader in the frame itself.
- Plain screens gain nothing: their CPU raster is already about a millisecond.
- The raster thread itself is busy 0.09-0.8 ms a frame on Metal (not waiting for the GPU).
- Reading a finished frame back to memory, as a pipeline without B1's surface would have to: +2.2-2.9 ms on Metal,
  +9-11 ms through ANGLE. So B1's zero-copy surface is a requirement for either, not a later improvement.

## Footprint

- **A bare Metal render pass costs 112-132 MB while a process draws.** A 30-line program (device, queue, one
  texture, one empty render pass a frame): 4 MB before the first pass, 116-136 MB after it for a 64x64, a phone and
  a 2560x1600 target (116, 122.5 and 136 MB in that order), and 10, 16 and 30 MB five seconds after the last frame. `footprint` lists it as "Owned
  physical footprint (unmapped) (graphics)", reclaimable once it rests. It is the driver's, not Skia's.
- apksim already pays it wherever an AGSL shader runs: the test app is 216 MB idle on Home (1 MB of graphics),
  411 MB on the Shader tab (101 MB of graphics), 271 MB eight seconds after leaving it. A GPU pipeline pays it on
  every screen while it draws, and for good on a screen that never stops (a progress indicator, a cursor, a 30 Hz
  shader).
- At rest, Shader tab frames, over the replay's own 7 MB: Metal +21 MB in one run and +39 MB in two (the driver
  does not always hand everything back within 4-5 s), ANGLE +37 and +48 MB. The bare program's +12 MB for a phone
  target is the floor. "Within +20 MB idle" is therefore not shown for Metal and fails for ANGLE.
- Not measured: a real instance at rest with a GPU pipeline, and its standby.

## First frame

| | Metal | ANGLE |
|---|---|---|
| Making the context | 23-55 ms, usually 25-30 | 35-68 ms |
| First frame, shader never seen on this Mac | 163-384 ms | 213-573 ms |
| First frame on later runs, no cache of our own | 10-46 ms (macOS caches compiled Metal shaders by itself) | 213-573 ms every run |
| First frame with a cache on disk (`GrContextOptions::fPersistentCache`, as HWUI's `ShaderCache`) | 11-55 ms | 13-48 ms |

A warm launch's first frame is ~220 ms today, so 36-90 ms more is a regression unless both answers the plan names
work: the standby makes the context (it is the same process as the launch it becomes, so this is possible, at
+4 MB for the device, or about +118 MB for 5 s if it also draws a warm-up pass), and the cache is on disk. Neither was
tried inside apksim. The first launch after an app update or a macOS update compiles again: 0.16-0.4 s on Metal.

## Pictures

`diff`'s default tolerance is exact, and no GPU picture is exact. Share of pixels whose largest channel difference
from Skia's CPU picture exceeds a delta (Metal; ANGLE is within 0.2 points of it, and Metal and ANGLE differ from
each other by at most 2 on 0.13% of pixels):

| Screen | > 0 | > 1 | > 2 | > 16 | max |
|---|---|---|---|---|---|
| Test app, home | 0.82% | 0.25% | 0.19% | 0.05% | 77 |
| Test app, bitmaps | 9.8% | 0.05% | 0 | 0 | 2 |
| Owner's weather screen | 54.6% | 2.6% | 0.06% | 0.002% | 21 |
| Owner's map screen | 5.1% | 0.005% | 0.001% | 0 | 22 |

The Shader tab's shader is `fract(sin(dot(...)))` noise, which amplifies float precision: 79% of its pixels differ
and the picture is still a correct one (a different, equally valid noise field). Snapshot baselines would have to
stay CPU pictures, as B2 already says.

## The library build

Not done. What it needs, and what stopped it:

- **Source:** `frameworks/base` (`libs/hwui`, `core/jni`, `libs/hostgraphics`, `libs/androidfw`), `external/skia`,
  and the host library's static dependencies from `core/jni/Android.bp`'s `host:` block: libbase, libcutils,
  libutils, liblog, libnativehelper, libinput, libui-types, minikin, ICU, HarfBuzz, FreeType, libpng, libjpeg,
  libwebp, wuffs, zlib, dng_sdk, piex, libultrahdr and the image_io and jpeg helpers, plus what Soong generates
  (aconfig flag libraries, sysprop and AIDL code). Sparse, shallow clones keep the source small: the hwui, jni,
  hostgraphics and androidfw trees are 28 MB, all of Skia 246 MB.
- **Build system:** Soong itself (`build/soong`, `build/blueprint`, `build/make`, `build/release`) and its macOS
  prebuilts: `prebuilts/clang/host/darwin-x86`, `prebuilts/go/darwin-x86`, `prebuilts/build-tools`,
  `prebuilts/rust` (aconfig is a Rust tool), `prebuilts/jdk`. These are the bulk. Their sizes were not measured:
  the probe was stopped when free disk reached 41 GB, with other sessions taking about half a gigabyte a minute.
  Soong also has to accept this Mac (macOS 26 and its SDK are newer than the tree; Rosetta is installed for the
  x86 prebuilts). Not tried.
- **Changes on top:** Ganesh and its Metal sources into Skia's `darwin:` list with `SK_GANESH` and `SK_METAL`; the
  new host pipeline; a one-line fix for the layer queue (below).
- **The alternative, a hand-written build** of the same sources without Soong (as Robolectric's older
  `nativeruntime` did with CMake): no toolchain prebuilts, but every generated source and flag has to be
  reproduced by hand for some thirty projects. Weeks, and again at every android-all upgrade.
- **Another machine would work:** a Mac with 60 GB or more free (the stock library's `native/mac` builds come from
  this Soong configuration), or a Linux machine if Soong's Linux-to-macOS cross build is given a macOS SDK. The
  result is one dylib to carry into `work/runtime`.
- **The standing cost if it is ever done:** today the library comes out of the android-all jar by `unzip`. A fork
  has to be rebuilt, with the pipeline patch re-applied, at every Robolectric upgrade, and the Linux image keeps
  the stock library, so the Mac and Linux would run different HWUI builds.

## Two bugs in the shipped library

- **The host CPU pipeline never clears HWUI's layer update queue.** `SkiaOpenGLPipeline::draw` and
  `SkiaVulkanPipeline::draw` call `layerUpdateQueue->clear()` after the frame; `SkiaCpuPipeline::draw` does not
  (`android-16.0.0_r1`, `_r4` and `main` alike). Every node that ever had a layer stays queued, kept alive by the
  queue, and each still-layered one is rastered again every frame over the union of all its past damage.
  `HardwareRenderer.buildLayer` on an empty node renders and clears the queue from Java
  (`-Dapksim.spike.clearLayerQueue=true` on the spike branch does it before every frame), at the price of
  rastering each dirty layer twice: on the owner's weather screen, three interleaved pairs, raster 7.4, 8.7 and
  5.9 ms without against 10.4, 6.6 and 6.0 ms with it. No gain outside the noise, so it is not proposed. The real
  fix is the one line, in a rebuilt library; its gain is not measured. Since then `HwuiPatch` clears the queue in the
  library as shipped, on macOS (rendering.md "What HWUI's CPU pipeline drew again").
- **Picture capture crashes on a queued layer whose surface is gone** (`recordLayers` calls
  `getSkiaLayer()->inverseTransformInWindow.mapPoint3d()` unchecked; `renderLayersImpl` checks). Every capture on
  the owner's layered screens died there, also with the queue flushed first. `scripts/spike/patch-capture.py`
  writes a copy of the library whose call skips a missing layer (16 bytes, re-signed ad hoc), used for captures
  only; all timings of instances ran on the stock library. A capture of today's own frames on the weather screen
  (apksim's Metal paths on, so further renderers) still crashed with it and was left out.

## If it goes ahead later: what B1 and B2 need

- **B1** needs the library build first, then: the host pipeline drawing into an `IOSurface`-backed Metal texture
  that `simwindow.m` shows without a copy and `SharedSurface`, `FrameStream`, `shot` and `record` read (readback is
  2-3 ms, so readers map the surface); the context made on HWUI's render thread, by the standby where there is
  one; a shader cache on disk beside the class cache, keyed by the Skia and macOS versions; HWUI's cache manager
  with a trim when frames stop; the layer-queue fix; a check of the rebuilt library's JNI tables against the jar.
  Its first measurements are the two this spike could not make: footprint at rest and first frame, in an instance.
- **B2** as planned (`--renderer auto|gpu|cpu`), with two additions from here: a memory rule (the driver's
  ~120 MB is why `--instrument`, `--snapshot`, fleets and the image stay on the CPU), and the cold-cache case,
  where the first frame should be drawn on the CPU while the pipelines compile.
- **B3** would then remove `TrackedRuntimeShader`, `GpuRenderNode` and `AgslTranslator` from the GPU renderer. The
  replay says Skia's own shaders are as fast on the Shader tab and 4.5-7 times faster on the effect screens.

## The fallback

The plan's fallback, "keep the CPU pipeline and move only raster to a second thread", is already how apksim runs:
`HwRenderer`'s `apksim-raster` thread calls `syncAndDraw`, and the main thread waits only for HWUI's sync
(rendering.md). What is left on the CPU side, by cost:

- **Nothing to do for plain screens.** Their raster is about a millisecond. Their off-grid frames come from
  somewhere else (pacing against the grid, the main thread): open-work.md's pacing item is the place to look, and
  it needs no renderer change.
- **Effect screens (5-9 ms today).** The cost is content rasters queued one after another on HWUI's single render
  thread, and full-screen CPU blits of what apksim's Metal paths produce. Options within the stock library: draw
  those results in the window's layer tree instead of blitting them through HWUI (the surface work of B1 without
  the pipeline; a week or two, Mac window only), or leave them: both screens already hold their 30 fps.
- **With a rebuilt CPU-only library** (the same build blocker, none of the pipeline work): the layer-queue fix,
  and raster in bands on a small thread pool inside `SkiaCpuPipeline` (about a week of C++ once the build exists).
  This carries the standing rebuild cost too, so it is only worth it together with something else that needs the
  build.

## Reproducing

On the spike branch, with `external/skia` (and the seven `third_party/externals` its `DEPS` pins: expat, freetype,
libjpeg-turbo, libpng, libwebp, wuffs, zlib) at `android-16.0.0_r1` under `work/aosp/skia`, built with gn
(`skia_use_gl`, `skia_gl_standard="gles"`, `skia_use_metal`, `skia_use_freetype`, system libraries off, the
stand-in config's folder on the include path):

```bash
scripts/spike/build-skpbench.sh
scripts/spike/capture.sh today   APK 'wait 2500' -- 'swipe 400 1300 400 500 200'       # today's fps and frames
scripts/spike/capture.sh capture APK NAME 'wait 2500' -- 'swipe 400 1300 400 500 200'  # frames to work/spike/skp/NAME
scripts/spike/replay.sh work/spike/skp/NAME NAME --pace-ms 8.333    # raster, metal, angle; pictures to work/spike/out
work/spike/skpbench --diff work/spike/out/NAME-raster-001.png work/spike/out/NAME-metal-001.png
python3 scripts/spike/jni-drift.py work/runtime/libandroid_runtime.dylib work/aosp/fb/libs/hwui/jni
```

Not done: any measurement on a lit display (all runs were headless); tablet sizes; Graphite (Skia's newer GPU
backend, not what HWUI uses at this revision); a GPU pipeline's own layer handling; the Linux image, which keeps
the CPU pipeline in every version of the plan.
