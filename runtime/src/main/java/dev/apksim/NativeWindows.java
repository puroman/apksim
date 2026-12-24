package dev.apksim;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.os.Looper;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import dev.apksim.video.EglWindow;
import dev.apksim.video.PicturePool;
import dev.apksim.video.InputSurface;
import dev.apksim.video.ShadowSimSurfaceView;
import dev.apksim.video.SurfaceTarget;
import dev.apksim.video.VideoSurfaces;
import java.nio.ByteBuffer;
import java.nio.file.Path;

/**
 * The Java side of native code's windows (native/nativegl.c: libandroid's ANativeWindow_* and the window surfaces of
 * its EGL): which view shows a Surface, how large its buffers are, and the frames native code posts to it, which go to
 * {@link VideoSurfaces} as a decoded video frame does and are drawn by the view with the rest of the window, or to the
 * ImageReader or SurfaceTexture the Surface belongs to. Only called from native code, on whatever thread it draws on.
 */
final class NativeWindows {
  private NativeWindows() {}

  /**
   * The folder of the GLES library native EGL binds to, or null when there is none: nativegl.c then takes the system's on
   * Linux, and on a Mac the names are missing imports. "" with {@code --gles off}.
   */
  static String glesDir() {
    if ("false".equals(System.getProperty("apksim.gles"))) return "";
    Path d = dev.apksim.gl.Gl.nativeLibraryDir();
    return d == null ? null : d.toString();
  }

  /**
   * Where the shaders ANGLE compiles are kept between launches (native/glcache.m), beside the class cache: the folder
   * and the app's name in it. "" keeps none: {@code -Dapksim.shaderCache=false}, and a beamed instance, which may not
   * write where other launches read.
   */
  static String shaderCache() {
    String pkg = System.getProperty("apksim.package"), root = System.getProperty("apksim.cacheRoot");
    if (pkg == null || root == null || BeamSandbox.ON || "false".equals(System.getProperty("apksim.shaderCache"))) return "";
    return Storage.absolute(root + "/shaders/" + pkg).toString();
  }

  /** Whether a Bitmap's bytes run B, G, R, A here: the order frames are posted in. */
  static boolean bgra() {
    return NativeBitmaps.bgra();
  }

  private static volatile boolean drawn;

  /** One ANativeWindow: a Surface, and the pictures its frames are copied into. */
  static final class Window {
    final Surface surface;
    /** Who takes the frames; null for a Surface of another kind, whose frames go nowhere. */
    final SurfaceTarget target;
    private final PicturePool pictures = new PicturePool();
    /** For nativegl.c to tell one from another without a call of Java. */
    final long id = ++ids;  // under OPEN
    private static long ids;
    private int opened;  // under OPEN: calls of open less those of close
    /** The picture the view shows from the next vsync on. Guarded by this. */
    private Bitmap queued;
    private long turn;  // the queued picture's (VideoSurfaces.turn). Guarded by this
    private boolean closed;  // guarded by this: native code has let go of it

    Window(Surface surface, SurfaceTarget target) {
      this.surface = surface;
      this.target = target;
    }

    private void fill(Bitmap b, ByteBuffer pixels) {
      boolean alpha = !covers(this);
      if (b.hasAlpha() != alpha) b.setHasAlpha(alpha);
      pixels.position(0);
      b.copyPixelsFromBuffer(pixels);
    }

    /** At a vsync: the queued picture is the one the view shows. Main thread. */
    synchronized void latch() {
      if (queued != null) {
        show(queued, turn);
        if (closed) VideoSurfaces.retire(queued);  // once its view shows another
      }
      queued = null;
      notifyAll();
    }

    /** [picture] is the one the view shows, unless another producer's came after its [turn]. Not after the monitor is let go: {@link #close} on another thread would find it neither queued nor shown. */
    private void show(Bitmap picture, long turn) {
      if (VideoSurfaces.publish(target.texture(), picture, System.nanoTime(), turn) && !drawn) {
        drawn = true;
        Timing.mark("native-frame");  // a Flutter app's first content: the window's first-frame may come before it
      }
    }

    /**
     * Waits until a vsync has taken the picture queued before this one, as a device's producer waits for a free buffer:
     * a picture that comes a little early or late is then still shown for one frame, and an engine that draws as fast as
     * it can draws at the display's rate. For two frames at most, after which this one takes its place: the main thread
     * may be waiting for the thread that draws (a surface being destroyed).
     */
    private void awaitQueue(long frameNanos) {
      long deadline = System.nanoTime() + 2 * frameNanos;
      try {
        for (long left; queued != null && (left = deadline - System.nanoTime()) > 0; ) {
          java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this, left);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** The windows native code holds references to; nativegl.c's `windows`. */
  private static final java.util.ArrayList<Window> OPEN = new java.util.ArrayList<>();

  /**
   * The window of [surface], or null for one that is released or null (ANativeWindow_fromSurface's NULL): the one native
   * code already has, when it holds a reference, unless the Surface has been made another's since. Each call is ended by
   * one of close.
   */
  static Object open(Surface surface) {
    if (surface == null || !surface.isValid()) return null;
    SurfaceTarget target = SurfaceTarget.of(surface);
    synchronized (OPEN) {
      Window w = null;
      for (Window o : OPEN) if (o.surface == surface && java.util.Objects.equals(o.target, target)) w = o;
      if (w == null) OPEN.add(w = new Window(surface, target));
      w.opened++;
      return w;
    }
  }

  static long id(Object window) {
    return ((Window) window).id;
  }

  static Surface surface(Object window) {
    return ((Window) window).surface;
  }

  /** The size of the window's buffers ({@link SurfaceTarget#size}), width in the high half. */
  static long size(Object window) {
    SurfaceTarget t = ((Window) window).target;
    int[] size = t == null ? new int[] {1, 1} : t.size();
    return (long) size[0] << 32 | size[1];
  }

  /**
   * The WINDOW_FORMAT_* of the window's buffers when native code sets none: a SurfaceView's is what its holder was given
   * (RGB_565 for one that was given none or OPAQUE), an ImageReader's what it was made with, any other's RGBA_8888.
   */
  static int format(Object window) {
    SurfaceTarget t = ((Window) window).target;
    SurfaceView view = t != null && t.view() instanceof SurfaceView v ? v : null;
    int format = view != null ? ShadowSimSurfaceView.format(view)
        : t != null && t.reader() != null ? t.reader().getImageFormat() : PixelFormat.RGBA_8888;
    if (format == PixelFormat.RGB_565 || format == PixelFormat.RGBX_8888) return format;  // the WINDOW_FORMAT_* too
    return view != null && !PixelFormat.formatHasAlpha(format) ? PixelFormat.RGBX_8888 : PixelFormat.RGBA_8888;
  }

  /**
   * Whether the view covers what is behind it whatever alpha the pixels have, as a TextureView does unless setOpaque(false).
   * Native code then hands over opaque pixels: Bitmap.setHasAlpha alone leaves their alpha for whoever copies them.
   */
  static boolean covers(Object window) {
    SurfaceTarget t = ((Window) window).target;
    View view = t == null ? null : t.view();
    return view instanceof TextureView ? view.isOpaque() : t != null && t.opaque();
  }

  /**
   * A frame of [width] x [height] pixels in a Bitmap's byte order, top row first: shown by the view of the window's
   * Surface from Host's next vsync on. With [wait] it first waits for the display to take the frame before it, but in a
   * test run, which draws as fast as it can, and on the main thread, which gives the vsyncs. An ImageReader, a
   * SurfaceTexture no view shows and an encoder have it, with [time] (nanoseconds, or InputSurface.NOW), on return: no
   * display takes those, so nothing waits for one, but for an encoder to have room.
   */
  static void post(Object window, ByteBuffer pixels, int width, int height, boolean wait, long time) {
    Window w = (Window) window;
    SurfaceTarget t = w.target;
    if (t == null || width <= 0 || height <= 0 || !t.open()) return;
    if (!t.keeps()) {
      synchronized (w) {
        w.queued = null;  // of the view that showed the texture until now: older than this one
        w.notifyAll();
      }
      InputSurface input = InputSurface.of(t.texture());
      if (input == null) {
        t.post(pixels, width, height, time);
        return;
      }
      input.awaitRoom();
      synchronized (w) {
        Bitmap b = w.pictures.spare(width, height);
        w.fill(b, pixels);
        VideoSurfaces.publish(t.texture(), b, time);  // read before the next frame is filled in
      }
      return;
    }
    boolean queue = NativeVsync.loopRuns();
    Bitmap b;
    synchronized (w) {
      if (queue && wait && Looper.myLooper() != Looper.getMainLooper()) w.awaitQueue(1_000_000_000L / Features.maxFps());
      b = w.queued;  // replaced before it was shown
      w.queued = null;
      if (b == null || b.getWidth() != width || b.getHeight() != height) b = w.pictures.spare(width, height);
      w.fill(b, pixels);
      long turn = VideoSurfaces.turn();
      if (queue) {
        w.queued = b;
        w.turn = turn;
      } else {
        w.show(b, turn);
      }
    }
    if (queue) NativeVsync.queue(w);
  }

  /** Java's window surfaces on [display], before native code's eglTerminate, for {@link #displayEnded}. */
  static Object javaWindows(long display) {
    return EglWindow.on(display);
  }

  /** That eglTerminate was the display's last: Java's [windows] ended with it. */
  @SuppressWarnings("unchecked")
  static void displayEnded(Object windows) {
    EglWindow.closeAll((java.util.List<EglWindow>) windows);
  }

  /**
   * The end of one open. With the last, no native code has the window: its pictures' pixels are freed now (HotSpot does
   * not count them towards a collection), but for those its view still reads and the one it shows next, as a device
   * keeps the last frame on screen.
   */
  static void close(Object window) {
    Window w = (Window) window;
    synchronized (OPEN) {
      if (--w.opened > 0) return;
      OPEN.remove(w);
    }
    synchronized (w) {
      w.closed = true;
      w.pictures.retire(w.queued);
    }
  }
}
