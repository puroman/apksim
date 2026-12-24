package dev.apksim.video;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.Looper;
import android.view.TextureView;
import android.view.View;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.util.ReflectionHelpers;

/**
 * Where decoded pictures meet the views showing them. There is no GL here, so a TextureView's SurfaceTexture
 * is only a name ({@link ShadowSimTextureView} makes it, and {@link ShadowSimSurfaceView} one for a SurfaceView's
 * holder), and a renderer drawing "into" it publishes a Bitmap under that name instead; the view draws the latest one.
 */
public final class VideoSurfaces {
  private VideoSurfaces() {}

  private static final class Entry {
    final View view;
    volatile Bitmap picture;
    /** Reads a newer picture than [picture], which its producer has not read yet ({@link #unread}), or null. */
    volatile java.util.function.Supplier<Bitmap> unread;
    /** Counts the unread pictures: one that comes while another is read stays unread. Guarded by readers. */
    long unreadCount;
    /** The picture's {@link #turn()}. Guarded by readers. */
    long turn;
    // HWUI can rasterize the preceding display list while the main thread records its successor.
    Bitmap recorded;
    Bitmap previous;
    /** Pictures published to this surface so far (the totals below are process-wide, this one is the view's own). */
    final java.util.concurrent.atomic.AtomicLong pictures = new java.util.concurrent.atomic.AtomicLong();
    /** A codec was configured with this surface, or something published to it (camera, WebRTC). */
    volatile boolean producer;
    /** The surface's buffer size (setDefaultBufferSize; a SurfaceView's fixed size or its own), packed, or 0. */
    volatile long bufferSize;
    /** The view is to hear of a picture: one post at a time, however fast they come. */
    final java.util.concurrent.atomic.AtomicBoolean posted = new java.util.concurrent.atomic.AtomicBoolean();
    /** Not the view's, which the app can clear (View.getHandler): with the post gone, [posted] would stay set for good. */
    final Handler main = new Handler(Looper.getMainLooper());

    Entry(View view) {
      this.view = view;
    }
  }

  private static final Map<SurfaceTexture, Entry> ENTRIES = new ConcurrentHashMap<>();
  private static final java.util.concurrent.atomic.AtomicLong published = new java.util.concurrent.atomic.AtomicLong();

  /** Pictures published to any surface so far: what the flight recorder counts as the app drawing, whatever the frame cap lets through. */
  public static long publishedCount() {
    return published.get();
  }

  private static final java.util.concurrent.atomic.AtomicLong turns = new java.util.concurrent.atomic.AtomicLong();

  /** A picture's place among those of every producer: taken when it is drawn, for one that is published later. */
  public static long turn() {
    return turns.incrementAndGet();
  }

  /** libwebrtc frames dropped for --video blank (here: SimEglRenderer references org.webrtc, which not every app has). */
  static final java.util.concurrent.atomic.AtomicLong webrtcBlank = new java.util.concurrent.atomic.AtomicLong();

  // A paused player can keep its codec and surface indefinitely. Only recent input needs clock ticks.
  static volatile long lastVideoInputNanos;

  public static boolean videoPlaying() {
    long last = lastVideoInputNanos;
    return last != 0 && System.nanoTime() - last < 500_000_000L;
  }

  /** Video codecs configured so far, live or released (the report's `codecs` lists only live ones). */
  private static final java.util.concurrent.atomic.AtomicLong configured = new java.util.concurrent.atomic.AtomicLong();
  /** How long a laid-out view may hold its surface with nothing attached before one stderr line says so. */
  private static final long NO_CODEC_WARN_MS = 3000;
  private static java.util.concurrent.ScheduledExecutorService watch;

  /** A video codec was configured with [surface] (null: no surface). */
  static void codecConfigured(android.view.Surface surface) {
    configured.incrementAndGet();
    SurfaceTexture t = textureOf(surface);
    Entry e = t == null ? null : ENTRIES.get(t);
    if (e != null) e.producer = true;
  }

  /** A codec's output moved to [surface] (MediaCodec.setOutputSurface): it is that view's producer now. */
  static void codecMoved(android.view.Surface surface) {
    SurfaceTexture t = textureOf(surface);
    Entry e = t == null ? null : ENTRIES.get(t);
    if (e != null) e.producer = true;
  }

  /** Views already warned about, so a SurfaceView whose surface is recreated is named once. */
  private static final java.util.Set<View> warned =
      java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

  private static synchronized void watchFor(SurfaceTexture surface, Entry e) {
    if (watch == null) {
      watch = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "apksim-video-watch");
        t.setDaemon(true);
        return t;
      });
    }
    watch.schedule(() -> {
      try {
        if (ENTRIES.get(surface) != e || e.producer) return;
        int w = e.view.getWidth(), h = e.view.getHeight();
        if (w <= 0 || h <= 0) return;
        // Only while video is in use somewhere: a map or game view in an app that never configures a codec says nothing.
        if (configured.get() == 0) return;
        synchronized (warned) {
          if (!warned.add(e.view)) return;
        }
        System.err.println("[apksim] " + e.view.getClass().getSimpleName() + " " + w + "x" + h + " has had its surface for "
            + NO_CODEC_WARN_MS / 1000 + " s with no codec attached and no picture published (expected for a map, game or camera view; a player that starts later is fine)");
      } catch (Throwable ignored) {
        // Diagnostics only.
      }
    }, NO_CODEC_WARN_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
  }

  /** For the `video` control command. */
  public static String report() {
    StringBuilder b = new StringBuilder("decoded=" + VideoToolbox.decoded.get() + " decodeErrors=" + VideoToolbox.failed.get()
        + " drawn=" + published.get() + " blank=" + webrtcBlank.get() + " surfaces=" + ENTRIES.size()
        + " codecsConfigured=" + configured.get());
    b.append(" | mediacodec");
    for (int i = 0; i < ShadowSimMediaCodec.STAT_NAMES.length; i++) {
      b.append(' ').append(ShadowSimMediaCodec.STAT_NAMES[i]).append('=').append(ShadowSimMediaCodec.STATS.get(i));
    }
    b.append(" | audiotrack opened=").append(ShadowSimAudioTrack.STATS.get(0)).append(" frames=").append(ShadowSimAudioTrack.STATS.get(1))
        .append(" underrunsOfClosed=").append(ShadowSimAudioTrack.STATS.get(2)).append(SimAudio.available() ? "" : " (no sound here)");
    b.append(" | listed").append(ShadowSimMediaCodec.listedReport());
    b.append(" | codecs").append(ShadowSimMediaCodec.liveReport()).append(" | views");
    for (Entry e : ENTRIES.values()) {
      Bitmap p = e.picture;
      b.append(" [").append(e.view.getWidth()).append('x').append(e.view.getHeight())
          .append(p == null ? " empty" : " " + p.getWidth() + "x" + p.getHeight())
          .append(", pictures=").append(e.pictures.get()).append(e.producer ? "" : ", no codec attached").append(']');
    }
    return b.toString();
  }

  static void attach(SurfaceTexture surface, View view) {
    Entry e = new Entry(view);
    synchronized (readers) {
      forget(ENTRIES.put(surface, e));
    }
    watchFor(surface, e);
  }

  static void detach(SurfaceTexture surface) {
    synchronized (readers) {
      forget(ENTRIES.remove(surface));
    }
  }

  private static void forget(Entry e) {
    if (e == null) return;
    unpin(e.picture);
    unpin(e.recorded);
    unpin(e.previous);
  }

  // One pin for the current picture, one per display list and one for each draw in progress.
  // Only ShadowSimSurface, PicturePool's users and NativeWindows own their pictures: never recycle pictures supplied by codecs or cameras.
  private static final class Pins {
    int count;
    boolean retired;
  }

  private static final Map<Bitmap, Pins> readers = new IdentityHashMap<>();

  private static void pin(Bitmap frame) {
    if (frame != null) readers.computeIfAbsent(frame, ignored -> new Pins()).count++;
  }

  private static void unpin(Bitmap frame) {
    if (frame == null) return;
    Pins pins = readers.get(frame);
    if (--pins.count == 0) {
      readers.remove(frame);
      if (pins.retired) frame.recycle();
    }
  }

  /** [frame]'s owner is done with it: recycled once no view shows it and no display list has it. */
  public static void retire(Bitmap frame) {
    synchronized (readers) {
      Pins pins = readers.get(frame);
      if (pins == null) frame.recycle();
      else pins.retired = true;
    }
  }

  static boolean inUse(Bitmap frame) {
    synchronized (readers) {
      return readers.containsKey(frame);
    }
  }

  static void withPicture(SurfaceTexture surface, Canvas canvas, java.util.function.Consumer<Bitmap> draw) {
    if (surface == null) return;
    // PictureCanvas is a software recording canvas. Ordinary software copies finish synchronously.
    boolean recording = canvas != null && (canvas.isHardwareAccelerated()
        || canvas.getClass().getName().equals("android.graphics.Picture$PictureCanvas"));
    // A frame that nothing shows is recorded with the picture the view had: whatever draws it reads the new one first (readAll).
    if (!(recording && unseenFrame)) read(ENTRIES.get(surface));
    Bitmap frame;
    synchronized (readers) {
      Entry e = ENTRIES.get(surface);
      if (e == null) return;
      frame = e.picture;
      if (recording && frame != e.recorded) {
        unpin(e.previous);
        e.previous = e.recorded;
        e.recorded = frame;
        pin(frame);
      }
      if (frame == null) return;
      pin(frame);
    }
    // A client Canvas can wait for the next frame. Never hold the lock through the draw.
    try {
      draw.accept(frame);
    } finally {
      synchronized (readers) {
        unpin(frame);
      }
    }
  }

  /** The picture [surface]'s view shows now, or null. */
  public static Bitmap picture(SurfaceTexture surface) {
    Entry e = surface == null ? null : ENTRIES.get(surface);
    read(e);
    return e == null ? null : e.picture;
  }

  /** The Host is recording a frame that nothing shows (HwRenderer): the views in it need no pixels yet. Main thread. */
  public static boolean unseenFrame;

  /**
   * [surface]'s producer has a new picture and did not read it, as nothing shows the screen ({@link dev.apksim.Host#unseen},
   * EglWindow): [source] reads it, once, when something wants the view's picture, and answers null when it has none (any
   * more). The view and its listener hear of it as of any other picture.
   */
  static void unread(SurfaceTexture surface, java.util.function.Supplier<Bitmap> source) {
    Entry e = ENTRIES.get(surface);
    if (e == null) return;
    synchronized (readers) {
      if (ENTRIES.get(surface) != e) return;
      e.turn = turn();
      e.unread = source;
      e.unreadCount++;
    }
    published.incrementAndGet();
    e.pictures.incrementAndGet();
    e.producer = true;
    tell(surface, e);
  }

  /** Reads the picture [e]'s producer left unread, if any. Any thread; never with the lock held, as the read can take a while. */
  private static void read(Entry e) {
    java.util.function.Supplier<Bitmap> source = e == null ? null : e.unread;
    if (source == null) return;
    long count;
    synchronized (readers) {
      count = e.unreadCount;
    }
    Bitmap picture = source.get();
    synchronized (readers) {
      if (e.unread != source) return;  // a picture published since is the newer one
      if (e.unreadCount == count) e.unread = null;
      if (picture == null) return;
      pin(picture);
      Bitmap old = e.picture;
      e.picture = picture;
      unpin(old);
    }
  }

  /**
   * Before a frame is drawn: every view has its newest picture, and one that was recorded with an older one is drawn
   * again. Main thread.
   */
  public static void readAll() {
    for (Entry e : ENTRIES.values()) {
      if (e.unread == null) continue;
      read(e);
      if (e.view instanceof TextureView view) PictureFrames.arrived(view, e.picture);
      else e.view.invalidate();
      if (e.view.isDirty()) dev.apksim.Host.displayListLost(e.view.getRootView());
    }
  }

  /**
   * The SurfaceTexture a Surface was made from. Android's Surface(SurfaceTexture) names the surface after it, which is
   * all that survives here (the native half is a stand-in).
   */
  public static SurfaceTexture textureOf(android.view.Surface surface) {
    if (surface == null) return null;
    String name = ReflectionHelpers.getField(surface, "mName");
    if (name == null) return null;
    for (SurfaceTexture t : ENTRIES.keySet()) {
      if (name.equals(t.toString())) return t;
    }
    for (SurfaceTexture t : InputSurface.textures()) {
      if (name.equals(t.toString())) return t;
    }
    return null;
  }

  /** The view showing [surface] (a TextureView or a SurfaceView), or null. */
  public static View viewOf(SurfaceTexture surface) {
    Entry e = surface == null ? null : ENTRIES.get(surface);
    return e == null ? null : e.view;
  }

  /** Notes the buffer size [surface] was given (ShadowSimSurfaceTexture); 0 forgets it. */
  static void bufferSize(SurfaceTexture surface, int width, int height) {
    Entry e = surface == null ? null : ENTRIES.get(surface);
    if (e == null) return;
    e.bufferSize = width > 0 && height > 0 && width <= 16384 && height <= 16384 ? (long) width << 32 | height : 0;
  }

  /** [surface]'s buffer size, {width, height}, or null when nothing set one. An encoder's is the size it encodes. */
  public static int[] bufferSize(SurfaceTexture surface) {
    Entry e = surface == null ? null : ENTRIES.get(surface);
    InputSurface input = e == null ? InputSurface.of(surface) : null;
    if (input != null) return new int[] {input.width(), input.height()};
    long size = e == null ? 0 : e.bufferSize;
    return size == 0 ? null : new int[] {(int) (size >>> 32), (int) size};
  }

  /** The size the view showing [surface] draws at, or null while it has none. */
  static int[] viewSize(SurfaceTexture surface) {
    Entry e = surface == null ? null : ENTRIES.get(surface);
    if (e == null) return null;
    int w = e.view.getWidth(), h = e.view.getHeight();
    return w <= 0 || h <= 0 ? null : new int[] {w, h};
  }

  /** The next frame of a SurfaceTexture no view shows, which owns [frame] from now on. */
  static void queue(SurfaceTexture surface, GraphicFrame frame, long timestamp) {
    if (ShadowSimSurfaceTexture.offer(surface, frame, timestamp == InputSurface.NOW ? System.nanoTime() : timestamp)) published.incrementAndGet();
  }

  /** As {@link #publish(SurfaceTexture, Bitmap, long)}, drawn now. */
  public static void publish(SurfaceTexture surface, Bitmap picture) {
    publish(surface, picture, InputSurface.NOW);
  }

  /**
   * Shows [picture] (null clears) and, as SurfaceTexture would, tells the view's listener on the main thread: once for the
   * pictures that came since it last heard, as the view shows only the latest. An encoder ({@link InputSurface}) takes it
   * with its time in nanoseconds, or {@link InputSurface#NOW}; any other SurfaceTexture no view shows gets a copy of it as
   * its next frame, for the app's updateTexImage.
   */
  public static void publish(SurfaceTexture surface, Bitmap picture, long timeNs) {
    publish(surface, picture, timeNs, 0);
  }

  /**
   * The same for a picture drawn at [turn] (0: now). False, and nothing done, when the view already shows one drawn after
   * it: a native window's picture waits for a vsync, and a Canvas, Java's EGL or a codec may draw in the meantime.
   */
  public static boolean publish(SurfaceTexture surface, Bitmap picture, long timeNs, long turn) {
    Entry e = ENTRIES.get(surface);
    if (e == null) {
      if (picture == null) return true;
      InputSurface input = InputSurface.of(surface);
      if (input != null) {
        input.picture(picture, timeNs);
      } else if (ShadowSimSurfaceTexture.open(surface)) {
        queue(surface, GraphicFrame.of(picture, android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE), timeNs);
      }
      return true;
    }
    synchronized (readers) {
      if (ENTRIES.get(surface) != e) return false;
      if (turn == 0) turn = turn();
      if (turn < e.turn) return false;
      e.turn = turn;
      pin(picture);
      Bitmap old = e.picture;
      e.picture = picture;
      e.unread = null;  // older than this one
      unpin(old);
    }
    if (picture != null) {
      published.incrementAndGet();
      e.pictures.incrementAndGet();
      e.producer = true;
    }
    tell(surface, e);
    return true;
  }

  /** Tells the view of [surface] and its listener on the main thread that it has a new picture, once however fast they come. */
  private static void tell(SurfaceTexture surface, Entry e) {
    if (!e.posted.compareAndSet(false, true)) return;
    e.main.post(() -> {
      e.posted.set(false);  // before the view is drawn: a picture that comes meanwhile posts again
      if (ENTRIES.get(surface) != e) return;
      if (e.view instanceof TextureView view) {
        TextureView.SurfaceTextureListener l = view.getSurfaceTextureListener();
        if (l != null) l.onSurfaceTextureUpdated(surface);
        if (e.unread != null) PictureFrames.unread(view);
        else PictureFrames.arrived(view, e.picture);
      } else {
        e.view.invalidate();
      }
    });
  }
}
