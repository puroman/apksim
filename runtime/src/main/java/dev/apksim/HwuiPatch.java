package dev.apksim;

/**
 * Keeps HWUI's CPU pipeline from doing an earlier frame's work again (macOS; native/hwuipatch.c): a hardware layer is
 * drawn when it changed, not in every frame after that, and the blur of a path's shadow is kept while frames ask for it.
 * rendering.md "What HWUI's CPU pipeline drew again". {@code -Dapksim.hwui=stock} leaves HWUI as Robolectric ships it.
 */
final class HwuiPatch {
  private static final int ALL = 3;
  private static boolean done;
  private static boolean loaded;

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
      if (got != ALL) System.err.println("[apksim] HWUI is not patched as expected (" + got + " of " + ALL + "): slower, not wrong");
    } catch (UnsatisfiedLinkError e) {
      // a runtime folder built before this: frames are drawn as they were
    }
  }

  /** For {@code shaders}: blurs answered from kept masks, blurs computed and the kept masks' size; "" when not patched. */
  static synchronized String report() {
    if (!loaded) return "";
    long[] n = nativeBlurs();
    return " | blurred masks: " + n[0] + " kept, " + n[1] + " computed, " + n[2] / 1024 + " KB";
  }

  private static native int nativeInstall();

  private static native long[] nativeBlurs();
}
