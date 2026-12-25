package dev.apksim;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.HardwareRenderer;
import android.graphics.RecordingCanvas;
import android.graphics.RenderNode;
import android.media.Image;
import android.media.ImageReader;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import com.android.internal.R;
import dev.apksim.video.PictureFrames;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.robolectric.util.ReflectionHelpers;

/**
 * Draws through Android's real render pipeline (HWUI display lists on its render thread), which is what
 * gives elevation shadows and RenderEffect. All windows are composed under one root node.
 *
 * <p>The main thread only records. HWUI's syncAndDraw blocks its caller until the whole frame is
 * rasterized, so it runs on its own thread: the main thread waits only until HWUI has synced (taken its
 * copy of the display lists), then starts on the next frame while this one rasterizes. Frame rate is then
 * limited by the slower stage instead of the sum of both.
 */
final class HwRenderer {
  /** Positions a window on screen. */
  interface Placer {
    int[] position(View root);
  }

  long recordNanos;
  volatile long renderNanos;
  volatile long presentNanos;
  volatile long syncWaitNanos;
  volatile long presented;
  volatile long overBudget;

  private static final long BUDGET_NANOS = 1_000_000_000L / 120;

  private int width;
  private int height;
  private ImageReader reader;
  private android.view.Surface surface;
  private final HardwareRenderer renderer = new HardwareRenderer();
  private final RenderNode rootNode = RenderNode.create("apksim-root", null);
  private final Semaphore idle = new Semaphore(1);
  private final Semaphore go = new Semaphore(0);
  private final Semaphore synced = new Semaphore(0);
  private final Object frameLock = new Object();
  private final AtomicBoolean syncSignalled = new AtomicBoolean();
  private Image current;
  // Main thread until go.release(), then the raster thread until idle.release().
  private volatile ArrayList<Runnable> inFlightCommits;
  private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());

  // Looked up once: by name it was a walk up the window's classes for each, in every frame.
  private static final java.lang.reflect.Field PRIVATE_FLAGS = viewField("mPrivateFlags");
  private static final java.lang.reflect.Field RECREATE_DISPLAY_LIST = viewField("mRecreateDisplayList");

  private static java.lang.reflect.Field viewField(String name) {
    try {
      java.lang.reflect.Field f = View.class.getDeclaredField(name);
      f.setAccessible(true);
      return f;
    } catch (NoSuchFieldException e) {
      throw new IllegalStateException(e);
    }
  }

  private static final int PFLAG_DRAWN = 0x20;
  private static final int PFLAG_INVALIDATED = 0x80000000;

  /** What {@link #rootNode} shows: whether windows cover it, then each window's display list, place and dim. */
  private ArrayList<Object> rootShows;
  /** One pixel that shows nothing, recorded anew to have HWUI draw a frame in which only pictures changed. */
  private final RenderNode mark = RenderNode.create("apksim-mark", null);
  private ImageReader screenOf;

  private boolean renderThreadBoosted;
  private volatile boolean closed;
  private volatile boolean surfaceTrimmed;
  private final Thread worker;
  private final long[] intervals = new long[8192];
  private long intervalCount;
  private long lastPresent;

  HwRenderer(Context context, int w, int h) {
    HwuiPatch.install();
    width = w;
    height = h;
    reader = dev.apksim.camera.ShadowSimImageReader.raster(w, h, 2);
    surface = reader.getSurface();
    renderer.setSurface(surface);
    rootNode.setPosition(0, 0, w, h);
    renderer.setContentRoot(rootNode);
    mark.setPosition(0, 0, 1, 1);
    this.context = context;
    setLight();
    worker = new Thread(this::rasterLoop, "apksim-raster");
    worker.setDaemon(true);
    worker.setPriority(Thread.MAX_PRIORITY);
    worker.start();
  }

  private void signalSynced() {
    if (syncSignalled.compareAndSet(false, true)) synced.release();
  }

  private void rasterLoop() {
    ThreadQos.ui();
    while (true) {
      go.acquireUninterruptibly();
      if (closed) return;
      long t0 = System.nanoTime();
      renderer.createRenderRequest().syncAndDraw();
      signalSynced(); // In case HWUI skipped the frame and never called back.
      long t1 = System.nanoTime();
      Image next = reader.acquireNextImage();
      var commits = inFlightCommits;
      if (commits != null) {
        inFlightCommits = null;
        main.postAtFrontOfQueue(() -> commits.forEach(Runnable::run));
      }
      if (next != null) {
        if (screenOf != reader) {
          screenOf = reader;
          HwuiPatch.screen(next.getPlanes()[0].getBuffer());
          main.post(PictureFrames::newScreen);
        }
        SimWindow.present(next.getPlanes()[0].getBuffer());
        if (FrameStream.active()) FrameStream.frame(next.getPlanes()[0].getBuffer(), next.getWidth(), next.getHeight());
        if (SharedSurface.active()) SharedSurface.frame(next.getPlanes()[0].getBuffer(), next.getWidth(), next.getHeight());
        if (FlightRecorder.screen) FlightRecorder.frame(next.getPlanes()[0].getBuffer(), next.getWidth(), next.getHeight());
        synchronized (frameLock) {
          if (current != null) current.close();
          current = next;
        }
      }
      long t2 = System.nanoTime();
      renderNanos += t1 - t0;
      presentNanos += t2 - t1;
      if (t2 - t0 > BUDGET_NANOS) overBudget++;
      presented++;
      long interval = t2 - lastPresent;
      lastPresent = t2;
      // Gaps longer than this are the app having nothing to draw, not slow frames.
      if (interval < 100_000_000L) intervals[(int) (intervalCount++ % intervals.length)] = interval;
      dev.apksim.gpu.TrackedRuntimeShader.rasterBusy = false;
      idle.release();
      HwuiPatch.drawn(main);
    }
  }

  /** Whether a frame draws this window: it is shown and has a size. */
  static boolean drawn(View root) {
    return root.getVisibility() == View.VISIBLE && root.getWidth() != 0;
  }

  /**
   * Records each drawn window's display list (clearing dirty flags and running Compose's draw phase) without
   * syncing or rasterizing pixels on HWUI/Metal. Used headless while nothing shows the screen (Host.deferRaster), where pixels
   * are only needed when `shot` runs (which then calls {@link #draw} once).
   */
  void recordOnly(List<View> roots) {
    boolean tracing = dev.apksim.trace.PerfettoTracer.enabled;
    if (tracing) dev.apksim.trace.PerfettoTracer.beginSection("gfx", "HwRenderer.recordOnly");
    try {
      dev.apksim.video.VideoSurfaces.unseenFrame = true;
      for (View root : roots) {
        if (drawn(root)) recording(root);
      }
      recorded.clear();
    } finally {
      dev.apksim.video.VideoSurfaces.unseenFrame = false;
      if (tracing) dev.apksim.trace.PerfettoTracer.endSection("gfx");
    }
  }

  /**
   * The windows recorded in their own traversals since the last frame, with their display lists; null for one that has
   * a hole in it by now ({@link #lost}).
   */
  private final java.util.Map<View, RenderNode> recorded = new java.util.WeakHashMap<>();

  /** Records a window's display list in its traversal ({@link Host#recordIfRunning}), for the next frame to show. */
  void record(View root) {
    recorded.put(root, recordNow(root));
  }

  /** Whether the window was recorded in its traversal and no frame has shown that yet. */
  boolean awaitsFrame(View root) {
    return recorded.containsKey(root);
  }

  /** Whether a frame shows the window as its traversal recorded it. */
  boolean recorded(View root) {
    return recorded.get(root) != null;
  }

  /**
   * A view of the window lost its display list (it was removed, moved to another parent or hidden), which the window's
   * recording refers to: shown as it is, the frame would have a hole there and the rest of the window as before the
   * change. The frame records the window again.
   */
  void lost(View root) {
    if (recorded.containsKey(root)) recorded.put(root, null);
  }

  /**
   * The app discarded the display list of a RenderNode of its own (Compose releasing a graphics layer), which any
   * window's recording may refer to: each is recorded again if it is dirty, as after {@link #lost(View)}. Not one
   * discarded while a window is recorded, which draws what it needs.
   */
  void lost() {
    if (recording == 0 && !recorded.isEmpty()) recorded.replaceAll((root, node) -> null);
  }

  /** Recordings of a window under way. */
  private int recording;

  private RenderNode recordNow(View root) {
    dev.apksim.gpu.TrackedRuntimeShader.recording();
    DrawingTime.stamp(root);  // legacy view Animations read AttachInfo.mDrawingTime
    recording++;
    try {
      return displayList(root);
    } finally {
      recording--;
    }
  }

  /**
   * What a frame draws of the window: the recording its traversal made, else one made now. A window recorded in its
   * traversal is not recorded again when it is dirty by now (a view that invalidates itself in its onDraw, or a message
   * that ran since): its views would draw twice a frame, and an animation that steps in onDraw run at twice its speed.
   * That change has the next traversal, as on a device. Except one that took a view's display list ({@link #lost}).
   */
  private RenderNode recording(View root) {
    RenderNode node = recorded.get(root);
    if (node != null && node.hasDisplayList() && node.getWidth() == root.getWidth() && node.getHeight() == root.getHeight()) return node;
    return recordNow(root);
  }

  /**
   * A software window's recordings, kept while the window lives. A window ViewRootImpl did not make hardware
   * accelerated (no FLAG_HARDWARE_ACCELERATED: an app targeting API 13 or lower, or android:hardwareAccelerated="false"
   * on its application or activity) has no ThreadedRenderer, so View.updateDisplayListIfDirty records nothing for it
   * ({@code canHaveDisplayList} is false) and the window drew blank. On a device ViewRootImpl.drawSoftware draws it
   * with View.draw into the surface's canvas; here View.draw records it into a node of its own instead, which HWUI
   * rasterizes with the other windows. The views keep their software path (no display list per view, software
   * layers as drawing caches, View.isHardwareAccelerated() false); only the canvas they draw on records.
   */
  private final java.util.Map<View, RenderNode> softwareNodes = new java.util.WeakHashMap<>();

  /** The window's display list: its own (hardware accelerated), or recorded here from View.draw (software). */
  RenderNode displayList(View root) {
    if (root.isHardwareAccelerated()) {
      // As ThreadedRenderer.updateViewTreeDisplayList: the root itself is drawn again only when it was invalidated. No
      // parent answers that for it, and with the flag left on, HWUI took the whole window for damaged in every frame.
      try {
        int flags = PRIVATE_FLAGS.getInt(root);
        RECREATE_DISPLAY_LIST.setBoolean(root, (flags & PFLAG_INVALIDATED) != 0);
        PRIVATE_FLAGS.setInt(root, (flags | PFLAG_DRAWN) & ~PFLAG_INVALIDATED);
        RenderNode node = root.updateDisplayListIfDirty();
        RECREATE_DISPLAY_LIST.setBoolean(root, false);
        return node;
      } catch (IllegalAccessException e) {
        throw new IllegalStateException(e);
      }
    }
    RenderNode node = softwareNodes.get(root);
    if (node == null) {
      node = RenderNode.create("apksim-software-window", null);
      softwareNodes.put(root, node);
    }
    // View.draw clears the dirty flags it draws, as drawSoftware's does.
    if (root.isDirty() || !node.hasDisplayList() || node.getWidth() != root.getWidth() || node.getHeight() != root.getHeight()) {
      node.setPosition(0, 0, root.getWidth(), root.getHeight());
      RecordingCanvas c = node.beginRecording(root.getWidth(), root.getHeight());
      try {
        root.draw(c);
      } finally {
        node.endRecording();
      }
    }
    return node;
  }

  private static final java.lang.reflect.Method CAPTURE_COMMITS = captureMethod();

  private static java.lang.reflect.Method captureMethod() {
    try {
      var method = ViewTreeObserver.class.getDeclaredMethod("captureFrameCommitCallbacks");
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  // ViewRootImpl has no valid surface here. Take the one-shot list before dispatchOnDraw, matching
  // ViewRootImpl.performDraw() calling captureFrameCommitCallbacks() before draw(). A message after
  // this traversal can already be preparing the next frame.
  private final java.util.Map<View, ArrayList<Runnable>> recordedCommits = new java.util.IdentityHashMap<>();

  @SuppressWarnings("unchecked")
  void captureCommits(View root) {
    if (!root.isHardwareAccelerated()) return;
    android.os.Handler handler = root.getHandler();
    if (handler != null && handler.getLooper() != android.os.Looper.getMainLooper()) return;
    try {
      var callbacks = (ArrayList<Runnable>) CAPTURE_COMMITS.invoke(root.getViewTreeObserver());
      if (callbacks == null || callbacks.isEmpty()) return;
      var previous = recordedCommits.putIfAbsent(root, callbacks);
      if (previous != null) previous.addAll(callbacks);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  ArrayList<Runnable> takeCommits(List<View> roots) {
    if (recordedCommits.isEmpty()) return null;
    ArrayList<Runnable> result = null;
    for (View root : roots) {
      var callbacks = recordedCommits.remove(root);
      if (callbacks == null) continue;
      if (result == null) result = callbacks;
      else result.addAll(callbacks);
    }
    // Deliver callbacks for windows (e.g. dialogs) that recorded in their traversal and dismissed before render.
    for (var callbacks : recordedCommits.values()) {
      if (result == null) result = callbacks;
      else result.addAll(callbacks);
    }
    recordedCommits.clear();
    return result;
  }

  /** Records the windows bottom-to-top and starts rasterizing them; returns once HWUI has synced. */
  void draw(List<View> roots, Placer placer, ArrayList<Runnable> commits) {
    boolean tracing = dev.apksim.trace.PerfettoTracer.enabled;
    if (tracing) dev.apksim.trace.PerfettoTracer.beginSection("gfx", "HwRenderer.draw");
    try {
    long t0 = System.nanoTime();
    dev.apksim.video.VideoSurfaces.readAll();  // pictures left unread while nothing showed the screen
    boolean pictures = PictureFrames.waiting();
    if (pictures) {
      finish();
      PictureFrames.settle();
      pictures = PictureFrames.waiting();
    }
    // An opaque first window covers everything, so clearing first would only waste a full-screen fill. The first one
    // drawn: hidden and unsized windows below it (an app's empty overlay, a stopped activity's) draw nothing.
    View first = roots.stream().filter(HwRenderer::drawn).findFirst().orElse(null);
    boolean covered = first != null && first.isOpaque() && first.getWidth() >= width && first.getHeight() >= height;
    // One dim layer, as the window manager's Dimmer keeps: beneath the top-most drawn window with FLAG_DIM_BEHIND, at
    // its dimAmount. Dims of lower windows do not stack on it (issue 507).
    View dimmer = null;
    for (View root : roots) {
      if (drawn(root) && root.getLayoutParams() instanceof WindowManager.LayoutParams lp
          && (lp.flags & WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0) dimmer = root;
    }
    ArrayList<Object> shows = new ArrayList<>();
    shows.add(covered);
    for (View root : roots) {
      if (!drawn(root)) continue;
      int[] at = placer.position(root);
      java.util.Collections.addAll(shows, recording(root), at[0], at[1],
          root == dimmer ? ((WindowManager.LayoutParams) root.getLayoutParams()).dimAmount : -1f);
    }
    // With new pictures and the windows as they were, the root is left as it is: HWUI then says whether anything else changed.
    boolean onlyPictures = pictures && shows.equals(rootShows);
    if (!onlyPictures) recordRoot(shows);
    rootShows = shows;
    RecordingCanvas m = mark.beginRecording(1, 1);
    m.drawColor(0);
    mark.endRecording();
    recorded.clear();
    // Layers with a runtime-shader RenderEffect over their content: rasterize that content and run the shader
    // on Metal now, so HWUI only draws the result (see GpuRenderNode).
    dev.apksim.gpu.GpuRenderNode.beforeSync();
    dev.apksim.gpu.GpuFallbacks.frame();
    long t1 = System.nanoTime();
    // Recording may overlap the previous frame's raster, but HWUI takes one frame at a time.
    idle.acquireUninterruptibly();
    inFlightCommits = commits;
    android.graphics.Rect repaint = pictures ? PictureFrames.show() : null;
    // Only into the buffer that has the last frame: after a trim or a resize the reader is a new one, with nothing in it.
    HwuiPatch.repaint(onlyPictures && reader != null && screenOf == reader ? repaint : null);
    HwuiPatch.frame();
    if (reader == null) {
      reader = dev.apksim.camera.ShadowSimImageReader.raster(width, height, 2);
      surface = reader.getSurface();
      renderer.setSurface(surface);
      surfaceTrimmed = false;
    }
    syncSignalled.set(false);
    renderer.setFrameCallback(frame -> {
      // Runs on HWUI's render thread, the only way to reach that native thread from here.
      if (!renderThreadBoosted) {
        renderThreadBoosted = true;
        ThreadQos.ui();
      }
      signalSynced();
    });
    dev.apksim.gpu.TrackedRuntimeShader.rasterBusy = true;
    go.release();
    try {
      // The callback fires after HWUI has taken its copy; the timeout is only a safety net.
      synced.tryAcquire(1, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    recordNanos += t1 - t0;
    syncWaitNanos += System.nanoTime() - t1;
    } finally {
      if (tracing) dev.apksim.trace.PerfettoTracer.endSection("gfx");
    }
  }

  private void recordRoot(ArrayList<Object> shows) {
    RecordingCanvas c = rootNode.beginRecording(width, height);
    if (!(Boolean) shows.get(0)) c.drawColor(0xff000000);
    for (int i = 1; i < shows.size(); i += 4) {
      int save = c.save();
      float dim = (Float) shows.get(i + 3);
      if (dim >= 0) c.drawColor((int) (dim * 255) << 24);
      c.translate((Integer) shows.get(i + 1), (Integer) shows.get(i + 2));
      c.drawRenderNode((RenderNode) shows.get(i));
      c.restoreToCount(save);
    }
    c.drawRenderNode(mark);
    rootNode.endRecording();
  }

  /** Percentiles of the time between frames reaching the window since the last call. */
  String frameIntervals() {
    int n = (int) Math.min(intervalCount, intervals.length);
    if (n == 0) return "no frames";
    long[] sorted = java.util.Arrays.copyOf(intervals, n);
    java.util.Arrays.sort(sorted);
    intervalCount = 0;
    double p50 = sorted[n / 2] / 1e6;
    double p95 = sorted[Math.min(n - 1, n * 95 / 100)] / 1e6;
    double p99 = sorted[Math.min(n - 1, n * 99 / 100)] / 1e6;
    // The clock's 1 ms steps make a 120 Hz grid alternate 8 and 9 ms, so 9 ms is still on pace.
    long within = java.util.Arrays.stream(sorted).filter(v -> v <= 9_500_000L).count();
    return String.format("frames=%d avg=%.1f fps, interval p50=%.1fms p95=%.1fms p99=%.1fms max=%.1fms; on 120 Hz pace: %d%%",
        n, n / (java.util.Arrays.stream(sorted).sum() / 1e9), p50, p95, p99, sorted[n - 1] / 1e6, within * 100 / n);
  }

  /** A new display size (rotation, resizing): swaps the surface and the window's buffers while no frame is in flight. */
  private final Context context;

  /**
   * Shadows' light, from the theme's Lighting attributes, above the display's top centre, as ThreadedRenderer places it
   * for each window. Set again on every resize: with the launch width kept, a phone switched to a tablet cast its
   * shadows from the phone's centre, and the same screen differed from one launched as a tablet.
   */
  private void setLight() {
    DisplayMetrics m = context.getResources().getDisplayMetrics();
    TypedArray a = context.obtainStyledAttributes(null, R.styleable.Lighting, 0, 0);
    float lightY = a.getDimension(R.styleable.Lighting_lightY, 0f);
    float lightZ = a.getDimension(R.styleable.Lighting_lightZ, 600f * m.density);
    float lightRadius = a.getDimension(R.styleable.Lighting_lightRadius, 800f * m.density);
    float ambient = a.getFloat(R.styleable.Lighting_ambientShadowAlpha, 0.039f);
    float spot = a.getFloat(R.styleable.Lighting_spotShadowAlpha, 0.19f);
    a.recycle();
    renderer.setLightSourceGeometry(width / 2f, lightY, lightZ, lightRadius);
    renderer.setLightSourceAlpha(ambient, spot);
    dev.apksim.gpu.GpuRenderNode.setLight(width / 2f, lightY, lightZ, lightRadius, ambient, spot);
  }

  void resize(int w, int h, boolean actualSize) {
    idle.acquireUninterruptibly();
    try {
      synchronized (frameLock) {
        if (current != null) current.close();
        current = null;
      }
      ImageReader old = reader;
      android.view.Surface oldSurface = surface;
      reader = dev.apksim.camera.ShadowSimImageReader.raster(w, h, 2);
      surface = reader.getSurface();
      renderer.setSurface(surface);
      surfaceTrimmed = false;
      rootNode.setPosition(0, 0, w, h);
      width = w;
      height = h;
      setLight();
      if (old != null) {
        old.discardFreeBuffers();
        old.close();
      }
      if (oldSurface != null) oldSurface.release();
      SimWindow.resize(w, h, actualSize);
    } finally {
      idle.release();
    }
  }

  /**
   * Releases the idle {@link ImageReader} and its native {@code HostBufferQueue} pixel buffer (~5.6 MB on a phone,
   * ~16 MB on a tablet) while the instance is quiet. The next {@link #draw} (or screenshot via {@code flushRaster})
   * recreates it on demand. Off with {@code -Dapksim.idleSurfaceTrim=false}.
   */
  void trimIdleSurface() {
    if ("false".equals(System.getProperty("apksim.idleSurfaceTrim"))) return;
    idle.acquireUninterruptibly();
    try {
      if (reader == null) return;
      renderer.setSurface(null);
      synchronized (frameLock) {
        if (current != null) current.close();
        current = null;
      }
      reader.discardFreeBuffers();
      reader.close();
      reader = null;
      if (surface != null) {
        surface.release();
        surface = null;
      }
      surfaceTrimmed = true;
    } finally {
      idle.release();
    }
  }

  boolean isSurfaceTrimmed() {
    return surfaceTrimmed;
  }

  /** Frees the renderer, its surface, and stops its raster thread so the native proxy Cleaner can run. */
  void close() {
    finish();
    closed = true;
    go.release();
    try {
      worker.join(2000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    renderer.setSurface(null);
    renderer.destroy();
    rootNode.discardDisplayList();
    synchronized (frameLock) {
      if (current != null) current.close();
      current = null;
    }
    if (reader != null) {
      reader.discardFreeBuffers();
      reader.close();
      reader = null;
    }
    if (surface != null) {
      surface.release();
      surface = null;
    }
  }

  /** Waits for the frame in flight, for when the exact pixels matter. */
  void finish() {
    idle.acquireUninterruptibly();
    idle.release();
  }

  /** Runs with the latest frame's pixels, or does nothing if there is no frame yet. */
  void withLatestFrame(java.util.function.Consumer<ByteBuffer> use) {
    finish();
    synchronized (frameLock) {
      if (current != null) use.accept(current.getPlanes()[0].getBuffer());
    }
  }
}
