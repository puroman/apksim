package dev.apksim;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;
import java.nio.ByteBuffer;
import org.robolectric.util.ReflectionHelpers;

/**
 * Keeps HWUI's CPU pipeline from doing an earlier frame's work again (macOS; native/hwuipatch.c): a hardware layer is
 * drawn when it changed, not in every frame after that, and the blur of a path's shadow is kept while frames ask for it.
 * A frame in which only a TextureView's picture changed repaints that part of the screen ({@link dev.apksim.video.PictureFrames}).
 * rendering.md "What HWUI's CPU pipeline drew again". {@code -Dapksim.hwui=stock} leaves HWUI as Robolectric ships it.
 */
public final class HwuiPatch {
  private static final int ALL = 7;
  private static boolean done;
  private static boolean loaded;
  /** Buffers the screen has had: the first frame into a new one is all of the screen, whatever came with it. */
  private static volatile int screens;
  private static volatile boolean pictures;

  private HwuiPatch() {}

  /** Before the first frame, once libandroid_runtime is loaded. */
  static synchronized void install() {
    if (done) return;
    done = true;
    if (!HostOs.MAC || "stock".equals(System.getProperty("apksim.hwui"))) return;
    try {
      System.load(HostOs.runtimeLib("libhwuipatch").toString());
      loaded = true;
      int got = nativeInstall();
      pictures = (got & 4) != 0;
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
    try {
      return blurs + " | frames of a picture alone: " + nativePictureFrames() + ", screen buffers: " + screens;
    } catch (UnsatisfiedLinkError e) {
      return blurs;  // a runtime folder built before picture frames
    }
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
}
