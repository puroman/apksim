package dev.apksim;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;
import java.nio.ByteBuffer;
import org.robolectric.util.ReflectionHelpers;

/**
 * Keeps HWUI's CPU pipeline from doing an earlier frame's work again (macOS and Linux x86_64; native/hwuipatch.c): a hardware layer is
 * drawn when it changed, not in every frame after that, and the blur of a path's shadow is kept while frames ask for it.
 * A frame in which only a TextureView's picture changed repaints that part of the screen ({@link dev.apksim.video.PictureFrames}).
 * rendering.md "What HWUI's CPU pipeline drew again". {@code -Dapksim.hwui=stock} leaves HWUI as Robolectric ships it.
 */
public final class HwuiPatch {
  private static final int ALL = 7;
  private static boolean done;
  private static boolean loaded;
  private static boolean wholeLayers;
  /** The library draws layers in part; one from a runtime folder built before that has none of those functions. */
  private static volatile boolean parts;
  // Layers drawn in part while the page under them moved are drawn whole once they rest this long.
  private static final long REST_MS = 100;
  private static final java.util.concurrent.atomic.AtomicBoolean resting = new java.util.concurrent.atomic.AtomicBoolean();
  private static volatile boolean wholeWanted;
  /** Buffers the screen has had: the first frame into a new one is all of the screen, whatever came with it. */
  private static volatile int screens;
  private static long asked;  // which rest a frame was last asked for: one that did not draw the layers whole is not asked again
  private static volatile boolean pictures;

  private HwuiPatch() {}

  /** Before the first frame, once libandroid_runtime is loaded. */
  static synchronized void install() {
    if (done) return;
    done = true;
    if ((!HostOs.MAC && !"x86_64".equals(HostOs.apkAbi())) || "stock".equals(System.getProperty("apksim.hwui"))) return;
    try {
      System.load(HostOs.runtimeLib("libhwuipatch").toString());
      loaded = true;
      int got = nativeInstall();
      pictures = (got & 4) != 0;
      try {
        nativeParts();
        parts = true;
        if (wholeLayers) nativeWholeLayers();
      } catch (UnsatisfiedLinkError e) {
        // built before layers were drawn in part: it draws them whole
      }
      if (got != ALL) System.err.println("[apksim] HWUI is not patched as expected (" + got + " of " + ALL + "): slower, not wrong");
    } catch (UnsatisfiedLinkError e) {
      // a runtime folder built before this: frames are drawn as they were
    }
  }

  /** For {@code shaders}: blurs answered from kept masks, blurs computed and the kept masks' size; "" when not patched. */
  static synchronized String report() {
    if (!loaded) return "";
    long[] n = nativeBlurs();
    String blurs = " | blurred masks: " + n[0] + " kept, " + n[1] + " computed, " + n[2] / 1024 + " KB";
    if (n.length > 4) blurs += ", cut from a whole one: " + n[3] + " (" + n[4] + " blurred in places)";
    try {
      blurs += " | frames of a picture alone: " + nativePictureFrames() + ", screen buffers: " + screens;
      long[] parts = nativeParts();
      return blurs + " | layers drawn in part: " + parts[0] + (wholeLayers ? " (off)" : "") + ", in part now: " + parts[1]
          + ", made whole in motion: " + parts[2] + ", frames drawn again: " + parts[3];
    } catch (UnsatisfiedLinkError e) {
      return blurs;  // a runtime folder built before picture frames, or before layers were drawn in part
    }
  }

  /**
   * After a frame is drawn, on the raster thread. A layer drawn in part may differ by a level in a few pixels from the
   * same layer drawn whole (Skia rounds the edges of a shape that the clip cuts differently), which is not seen while
   * the page moves. So that the screen at rest is the one a whole frame draws, {@link #wholeWanted} asks for one more
   * frame once no frame has drawn a layer in part for REST_MS. A layer that frames go on drawing in part (something
   * moves on under it) counts as left alone after 5 s (hwuipatch.c LONGEST), so that none stays in part for good.
   */
  static void drawn(android.os.Handler main) {
    if (!parts || nativePartRest()[0] == 0 || !resting.compareAndSet(false, true)) return;
    main.postDelayed(() -> rested(main), REST_MS);
  }

  private static void rested(android.os.Handler main) {
    long[] rest = nativePartRest();
    if (rest[0] != 0 && rest[1] < REST_MS) {
      main.postDelayed(() -> rested(main), REST_MS - rest[1]);
      return;
    }
    resting.set(false);
    if (rest[0] == 0 || rest[0] == asked) return;
    asked = rest[0];
    nativeSettle();  // the frame's end comes back here if a layer is still drawn in part by then
    wholeWanted = true;
  }

  /** Whether a frame is wanted to draw whole the layers that were drawn in part. Until {@link #frame}. */
  static boolean wholeWanted() {
    return wholeWanted;
  }

  /** A frame is about to be drawn. */
  static void frame() {
    wholeWanted = false;
  }

  /**
   * Every layer is drawn whole from now on: a node got an effect that may read any part of its layer (a blur that repeats
   * its edges, a shader), so what a frame takes from that layer does not tell what the effect reads.
   */
  public static synchronized void wholeLayers() {
    if (wholeLayers) return;
    wholeLayers = true;
    if (parts) nativeWholeLayers();
  }

  /** Whether a frame can repaint only the part of the screen that shows a new picture. */
  public static boolean pictures() {
    return pictures;
  }

  private static long nativeOf(Bitmap b) {
    return ReflectionHelpers.<Long>getField(b, "mNativePtr");
  }

  /** Keeps track of where [b] is drawn, until {@link #forget}. False: too many are watched. */
  public static boolean watch(Bitmap b) {
    return nativeWatch(nativeOf(b));
  }

  public static void forget(Bitmap b) {
    nativeForget(nativeOf(b));
  }

  /**
   * Where the last whole frame showed [b], empty when it did not, or null when it was drawn elsewhere too (into a layer,
   * for a blur) since it is watched. With no frame under way.
   */
  public static Rect alone(Bitmap b) {
    float[] at = nativeAlone(nativeOf(b));
    if (at == null) return null;
    Rect r = new Rect();
    new RectF(at[0], at[1], at[2], at[3]).roundOut(r);
    return r;
  }

  /** Gives [to] the pixels of [from], without HWUI knowing. Both ARGB_8888; false when their sizes differ. */
  public static boolean copy(Bitmap to, Bitmap from) {
    return nativeCopy(nativeOf(to), nativeOf(from));
  }

  /** The buffer the screen's frames are drawn into: another one after a resize, and after a trim gave the last one back. */
  static void screen(ByteBuffer pixels) {
    screens++;
    if (pictures) nativeScreen(pixels);
  }

  /** The next frame repaints only [part] when HWUI finds nothing else changed; null: all of the screen. */
  static void repaint(Rect part) {
    if (!pictures) return;
    if (part == null) nativeRepaint(0, 0, 0, 0);
    else nativeRepaint(part.left, part.top, part.right, part.bottom);
  }

  private static native int nativeInstall();

  private static native long[] nativeBlurs();

  private static native void nativeScreen(ByteBuffer buffer);

  private static native boolean nativeWatch(long bitmap);

  private static native void nativeForget(long bitmap);

  private static native float[] nativeAlone(long bitmap);

  private static native boolean nativeCopy(long to, long from);

  private static native void nativeRepaint(int left, int top, int right, int bottom);

  private static native long nativePictureFrames();

  private static native long[] nativeParts();

  private static native long[] nativePartRest();

  private static native void nativeSettle();

  private static native void nativeWholeLayers();
}
