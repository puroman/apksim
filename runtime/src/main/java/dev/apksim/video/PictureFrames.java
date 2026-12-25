package dev.apksim.video;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorSpace;
import android.graphics.RecordingCanvas;
import android.graphics.Rect;
import android.view.TextureView;
import android.view.View;
import dev.apksim.Host;
import dev.apksim.HwuiPatch;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.robolectric.util.ReflectionHelpers;

/**
 * New pictures of a TextureView (an animation in OpenGL, a small video) without drawing the rest of the screen again.
 * On a device the GPU puts the texture over what it has; here a new picture made HWUI draw the whole screen on the CPU,
 * and every blurred layer whose content has the view in it somewhere, seen or not.
 *
 * <p>The view records a bitmap of its own instead of the picture. The next picture's pixels are copied into it between
 * two frames, so HWUI has nothing to do, and the frame repaints where the bitmap is on the screen ({@link HwuiPatch}).
 * That holds only while the screen is the one place that shows it. When a layer or a blur drew it too, the view draws its
 * pictures as before ({@link #WAIT} of them), then this is tried again. Main thread only.
 */
public final class PictureFrames {
  /** Pictures drawn the usual way after one was shown elsewhere too. */
  private static final int WAIT = 30;

  private static final class Kept {
    /** What the view's display list draws, or null: the picture itself. */
    Bitmap bitmap;
    /** Pictures to draw the usual way first: the only one of a view that shows a still needs no bitmap of its own. */
    int wait = 1;
  }

  private static final Map<View, Kept> KEPT = new WeakHashMap<>();
  /** Views with a picture no frame has shown. */
  private static final Set<TextureView> changed = new LinkedHashSet<>();

  private PictureFrames() {}

  /** What [view] draws for [picture] on [canvas]: a bitmap that takes the next pictures, or the picture. */
  static Bitmap toDraw(TextureView view, Canvas canvas, Bitmap picture) {
    if (!HwuiPatch.pictures() || !(canvas instanceof RecordingCanvas)
        || ReflectionHelpers.getField(canvas, "mNode") != ReflectionHelpers.getField(view, "mRenderNode")) return picture;
    Kept k = KEPT.computeIfAbsent(view, v -> new Kept());
    drop(k);
    changed.remove(view);
    if (k.wait > 0) {
      k.wait--;
      return picture;
    }
    // Scaled ones may go to the GPU instead (GpuBitmaps), as a copy that no later picture would reach.
    if (!plain(picture) || !view.getTransform(null).isIdentity() || picture.getWidth() != view.getWidth() || picture.getHeight() != view.getHeight()) return picture;
    Bitmap b = Bitmap.createBitmap(picture.getWidth(), picture.getHeight(), Bitmap.Config.ARGB_8888);
    b.setHasAlpha(picture.hasAlpha());
    if (!HwuiPatch.copy(b, picture) || !HwuiPatch.watch(b)) return picture;
    k.bitmap = b;
    return b;
  }

  private static boolean plain(Bitmap b) {
    return b.getConfig() == Bitmap.Config.ARGB_8888 && b.isPremultiplied() && ColorSpace.get(ColorSpace.Named.SRGB).equals(b.getColorSpace());
  }

  private static void drop(Kept k) {
    if (k.bitmap != null) {
      HwuiPatch.forget(k.bitmap);
      // Its pixels stay for as long as a display list draws them; nothing records it again.
      k.bitmap.recycle();
    }
    k.bitmap = null;
  }

  /** [view] has a new picture: its window draws a frame, and the view itself is drawn again only if it has to be. */
  static void arrived(TextureView view, Bitmap picture) {
    Kept k = KEPT.get(view);
    Bitmap b = k == null ? null : k.bitmap;
    // A view that is not shown takes the usual way too: invalidate() does nothing for one that is not visible, and
    // damaging the parent would draw a frame of the window for each picture.
    if (b == null || !view.isShown() || picture == null || !plain(picture) || picture.hasAlpha() != b.hasAlpha()
        || !view.getTransform(null).isIdentity() || picture.getWidth() != b.getWidth() || picture.getHeight() != b.getHeight()) {
      view.invalidate();
      return;
    }
    changed.add(view);
    damage(view);
  }

  /**
   * [view] has a new picture that nobody has read ({@link VideoSurfaces#unread}): its window draws a frame all the same.
   * What kind of picture it is, {@link #arrived} hears when it is read, before a frame that something shows.
   */
  static void unread(TextureView view) {
    Kept k = KEPT.get(view);
    if (k == null || k.bitmap == null || !view.isShown()) {  // not shown: as in arrived
      view.invalidate();
      return;
    }
    changed.add(view);
    damage(view);
  }

  private static java.lang.reflect.Method damageInParent;

  /** As for a property of the view (its translation): the window's frame, listeners included, and no new display list. */
  private static void damage(View view) {
    try {
      if (damageInParent == null) {
        damageInParent = View.class.getDeclaredMethod("damageInParent");
        damageInParent.setAccessible(true);
      }
      damageInParent.invoke(view);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The view left its window. */
  static void gone(View view) {
    Kept k = KEPT.remove(view);
    if (k != null) drop(k);
    changed.remove(view);
  }

  /** Whether the frame to come has new pictures. */
  public static boolean waiting() {
    return !changed.isEmpty();
  }

  /** Before a frame is recorded, none under way: views whose picture is shown elsewhere too are drawn again with it. */
  public static void settle() {
    for (TextureView view : List.copyOf(changed)) {
      Kept k = KEPT.get(view);
      if (HwuiPatch.alone(k.bitmap) != null) continue;
      drop(k);
      k.wait = WAIT;
      changed.remove(view);
      view.invalidate();
      Host.displayListLost(view.getRootView());
    }
  }

  /** The frame is recorded and none under way: shows the new pictures. Where they are on the screen. */
  public static Rect show() {
    Rect all = new Rect();
    for (TextureView view : changed) {
      Bitmap b = KEPT.get(view).bitmap;
      boolean[] copied = {false};
      VideoSurfaces.withPicture(view.getSurfaceTexture(), null, p -> copied[0] = plain(p) && HwuiPatch.copy(b, p));
      Rect at = HwuiPatch.alone(b);
      // Another kind of picture since it arrived, or a GPU effect drew this one after settle: the next frame draws the view.
      if (!copied[0] || at == null) view.invalidate();
      if (at != null) all.union(at);
    }
    changed.clear();
    if (all.isEmpty()) all.set(0, 0, 1, 1);  // scrolled away or covered: nothing to repaint, and any part will do
    return all;
  }

  /** The screen has another buffer: where the pictures are is found out anew. */
  public static void newScreen() {
    for (Map.Entry<View, Kept> e : new ArrayList<>(KEPT.entrySet())) {
      if (e.getValue().bitmap != null) e.getKey().invalidate();
      e.getValue().wait = 0;
    }
  }
}
