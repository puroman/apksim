package dev.apksim.video;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.view.Surface;
import android.view.TextureView;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowTextureView;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;

/**
 * A TextureView that works without GL texture layers. On a device the view gets its SurfaceTexture when its
 * layer is first made, during draw; here the same happens, but the SurfaceTexture is only a name for
 * {@link VideoSurfaces}, and the view draws the latest picture published under it, stretched to its bounds.
 */
@Implements(TextureView.class)
public class ShadowSimTextureView extends ShadowTextureView {
  private static final Paint FILTER = new Paint(Paint.FILTER_BITMAP_FLAG);

  @RealObject private TextureView real;

  private SurfaceTexture surface() {
    return ReflectionHelpers.getField(real, "mSurface");
  }

  private SurfaceTexture ensureSurface() {
    SurfaceTexture s = surface();
    if (s != null || real.getWidth() <= 0 || real.getHeight() <= 0) return s;
    s = new SurfaceTexture(false);
    VideoSurfaces.attach(s, real);  // before a thread that draws can see it
    ReflectionHelpers.setField(real, "mSurface", s);
    TextureView.SurfaceTextureListener l = ReflectionHelpers.getField(real, "mListener");
    if (l != null) l.onSurfaceTextureAvailable(s, real.getWidth(), real.getHeight());
    return s;
  }

  @Implementation
  @Override
  protected void draw(Canvas canvas) {
    VideoSurfaces.withPicture(ensureSurface(), canvas, picture -> {
      // The view's transform (setTransform) maps the content in its bounds, as HWUI applies it to the texture layer: a
      // camera preview (CameraX's PreviewView) turns and scales its picture with it.
      android.graphics.Matrix m = real.getTransform(null);
      int save = canvas.save();
      if (!m.isIdentity()) canvas.concat(m);
      canvas.drawBitmap(PictureFrames.toDraw(real, canvas, picture), null, new Rect(0, 0, real.getWidth(), real.getHeight()), FILTER);
      canvas.restoreToCount(save);
    });
  }

  @Implementation
  protected Bitmap getBitmap(Bitmap bitmap) {
    if (bitmap != null) VideoSurfaces.withPicture(surface(), null, picture -> {
      bitmap.eraseColor(0);
      new Canvas(bitmap).drawBitmap(picture, null, new Rect(0, 0, bitmap.getWidth(), bitmap.getHeight()), FILTER);
    });
    return bitmap;
  }

  /** The Surface lockCanvas draws into: the framework's own way is a native window, which there is none of. */
  private final Object canvasLock = new Object();  // of these three, as the framework's own way has one
  private Surface canvasSurface;
  private SurfaceTexture canvasTexture;
  private Canvas locked;

  @Implementation
  protected Canvas lockCanvas(Rect dirty) {
    synchronized (canvasLock) {
      SurfaceTexture s = surface();
      if (s == null || locked != null) return null;
      if (canvasTexture != s) {
        if (canvasSurface != null) canvasSurface.release();
        canvasSurface = new Surface(s);
        canvasTexture = s;
      }
      return locked = canvasSurface.lockCanvas(dirty);
    }
  }

  @Implementation
  protected void unlockCanvasAndPost(Canvas canvas) {
    synchronized (canvasLock) {
      if (canvas == null || canvas != locked) return;
      locked = null;
      canvasSurface.unlockCanvasAndPost(canvas);
    }
  }

  /** Runs as the view leaves its window: the listener hears the surface is gone, and so does the registry. */
  @Implementation
  protected void releaseSurfaceTexture() {
    PictureFrames.gone(real);
    SurfaceTexture s = surface();
    reflector(TextureViewReflector.class, real).releaseSurfaceTexture();
    synchronized (canvasLock) {  // not around the listener, which may wait for the thread that draws
      if (s != null) VideoSurfaces.detach(s);
      if (canvasSurface != null && locked == null) {
        canvasSurface.release();
        canvasSurface = null;
        canvasTexture = null;
      }
    }
  }

  @ForType(TextureView.class)
  interface TextureViewReflector {
    @Direct
    void releaseSurfaceTexture();
  }
}
