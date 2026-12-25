package dev.apksim.glframefixture;

import android.app.Activity;
import android.content.Intent;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;

/**
 * A TextureView that a thread of its own draws with EGL, a frame at a time: frame K is one colour ({@link #colour}), so a
 * screenshot says which frame the view shows. scripts/kept-frame-check.py drives it with glframefixture://go?do=STEP&n=N
 * and reads "glframefixture: shown STEP frame=K at=LEFT,TOP,WIDTH,HEIGHT" (the last frame swapped, the view on the screen).
 *
 * <p>Steps: draw (N frames), run and stop (a frame every 14 ms or so), frame (which one is it), resize (the view's other
 * size), preserved (EGL_BUFFER_PRESERVED: from then on a frame paints one quarter of the window, K % 4, over the last),
 * close (the surface), close-context (the context, then the surface), open, es1, es2, es3 (a new context and surface).
 */
public class MainActivity extends Activity implements TextureView.SurfaceTextureListener {
  private static final int EGL_OPENGL_ES3_BIT = 0x40;
  private TextureView view;
  private Handler gl;
  private float dp;
  private boolean small;
  private SurfaceTexture texture;
  private EGLDisplay display;
  private EGLConfig config;
  private EGLContext context;  // null: none
  private EGLSurface surface;
  private int version = 2;
  private boolean preserved;
  private boolean running;
  private volatile int frame;

  /** Frame K's colour: 256 in a row are all different in each channel. */
  static int[] colour(int k) {
    return new int[] {k * 47 + 13 & 255, k * 89 + 7 & 255, k * 151 + 3 & 255};
  }

  @Override
  protected void onCreate(Bundle saved) {
    super.onCreate(saved);
    dp = getResources().getDisplayMetrics().density;
    HandlerThread thread = new HandlerThread("glframe");
    thread.start();
    gl = new Handler(thread.getLooper());
    FrameLayout root = new FrameLayout(this);
    root.setBackgroundColor(0xFFFFFFFF);
    view = new TextureView(this);
    view.setSurfaceTextureListener(this);
    root.addView(view, place());
    setContentView(root);
  }

  private FrameLayout.LayoutParams place() {
    FrameLayout.LayoutParams p = new FrameLayout.LayoutParams((int) ((small ? 120 : 200) * dp), (int) ((small ? 160 : 200) * dp));
    p.leftMargin = (int) (40 * dp);
    p.topMargin = (int) (120 * dp);
    return p;
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    step(intent);
  }

  private void step(Intent intent) {
    if (intent.getData() == null) return;
    String what = intent.getData().getQueryParameter("do");
    String n = intent.getData().getQueryParameter("n");
    int count = n == null ? 1 : Integer.parseInt(n);
    if (what.equals("resize")) {
      small = !small;
      view.setLayoutParams(place());
      view.post(() -> shown(what));
      return;
    }
    if (what.equals("hide") || what.equals("show")) {
      view.setVisibility(what.equals("hide") ? View.INVISIBLE : View.VISIBLE);
      view.post(() -> shown(what));
      return;
    }
    gl.post(() -> {
      switch (what) {
        case "draw" -> {
          for (int i = 0; i < count; i++) {
            draw();
            pause(12);
          }
        }
        case "run" -> {
          running = true;
          gl.post(this::next);
        }
        case "stop" -> running = false;
        case "frame" -> { }
        case "preserved" -> {
          EGL14.eglSurfaceAttrib(display, surface, EGL14.EGL_SWAP_BEHAVIOR, EGL14.EGL_BUFFER_PRESERVED);
          preserved = true;
        }
        case "close" -> close(false);
        case "close-context" -> close(true);
        case "open" -> open();
        case "es1", "es2", "es3" -> {
          close(true);
          version = what.charAt(2) - '0';
          open();
        }
        default -> throw new IllegalArgumentException(what);
      }
      shown(what);
    });
  }

  private void shown(String what) {
    int k = frame;
    view.postDelayed(() -> {
      int[] at = new int[2];
      view.getLocationOnScreen(at);
      System.out.println("glframefixture: shown " + what + " frame=" + k + " at=" + at[0] + "," + at[1] + "," + view.getWidth() + "," + view.getHeight());
    }, 100);
  }

  private void next() {
    if (!running) return;
    draw();
    pause(14);  // real time: a delayed message waits for the app's clock, which moves with the main thread's turns
    gl.post(this::next);
  }

  private static void pause(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  // ---------------------------------------------------------------- the GL thread

  private void open() {
    if (texture == null) return;
    display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
    EGL14.eglInitialize(display, new int[2], 0, new int[2], 1);
    int type = version == 1 ? 1 : version == 2 ? EGL14.EGL_OPENGL_ES2_BIT : EGL_OPENGL_ES3_BIT;
    EGLConfig[] configs = new EGLConfig[1];
    int[] found = new int[1];
    EGL14.eglChooseConfig(display, new int[] {EGL14.EGL_RENDERABLE_TYPE, type, EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
        EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE}, 0, configs, 0, 1, found, 0);
    if (found[0] == 0) throw new IllegalStateException("no config for OpenGL ES " + version);
    config = configs[0];
    if (context == null) {
      context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, version, EGL14.EGL_NONE}, 0);
    }
    surface = EGL14.eglCreateWindowSurface(display, config, texture, new int[] {EGL14.EGL_NONE}, 0);
    if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
      throw new IllegalStateException("EGL error " + Integer.toHexString(EGL14.eglGetError()));
    }
    preserved = false;
  }

  private void close(boolean contextFirst) {
    if (surface == null) return;
    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
    if (contextFirst) {
      EGL14.eglDestroyContext(display, context);
      context = null;
    }
    EGL14.eglDestroySurface(display, surface);
    surface = null;
  }

  private void draw() {
    if (surface == null) return;
    int k = frame + 1;
    int[] c = colour(k);
    int[] size = new int[2];
    EGL14.eglQuerySurface(display, surface, EGL14.EGL_WIDTH, size, 0);
    EGL14.eglQuerySurface(display, surface, EGL14.EGL_HEIGHT, size, 1);
    GLES20.glViewport(0, 0, size[0], size[1]);
    if (preserved) {
      GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
      GLES20.glScissor((k & 1) * size[0] / 2, (k >> 1 & 1) * size[1] / 2, size[0] / 2, size[1] / 2);
    } else {
      GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
    }
    GLES20.glClearColor(c[0] / 255f, c[1] / 255f, c[2] / 255f, 1);
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
    EGL14.eglSwapBuffers(display, surface);
    frame = k;
  }

  // ---------------------------------------------------------------- the view's texture

  @Override
  public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
    gl.post(() -> {
      this.texture = texture;
      open();
      System.out.println("glframefixture: ready");
    });
  }

  @Override
  public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) { }

  @Override
  public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
    gl.post(() -> {
      running = false;
      close(true);
      this.texture = null;
    });
    return true;
  }

  @Override
  public void onSurfaceTextureUpdated(SurfaceTexture texture) { }
}
