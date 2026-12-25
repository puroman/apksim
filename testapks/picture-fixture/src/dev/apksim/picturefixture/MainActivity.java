package dev.apksim.picturefixture;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RecordingCanvas;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * A TextureView that shows a new picture only when asked, in a scrolling page, with views over it that blur the page behind
 * them (as blur libraries do: the page's display list drawn a second time, into a layer with a blur). Everything on the
 * screen follows from the steps so far: picturefixture://go?do=STEP&n=N, N times. "shown STEP" is printed when it is done.
 */
public class MainActivity extends Activity {
  private float dp;
  private Page page;
  private ScrollView scroll;
  private FrameLayout holder;
  private Picture picture;
  private Picture second;
  private Blur header;
  private Blur bar;
  private EditText field;
  private TextView label;
  private Dialog dialog;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    dp = getResources().getDisplayMetrics().density;
    FrameLayout root = new FrameLayout(this);
    root.setClipChildren(false);
    page = new Page(this);
    scroll = new ScrollView(this);
    scroll.setVerticalScrollBarEnabled(false);
    FrameLayout content = new FrameLayout(this);
    content.setClipChildren(false);
    for (int i = 0; i < 20; i++) {
      TextView row = new TextView(this);
      row.setText("Row " + i);
      row.setTextSize(18);
      row.setBackgroundColor(Color.HSVToColor(new float[] {i * 37 % 360, 0.25f, 0.95f}));
      content.addView(row, at(0, 70 * i, -1, 62));
    }
    holder = new FrameLayout(this);
    picture = new Picture(this, 0);
    holder.addView(picture, new FrameLayout.LayoutParams(-1, -1));
    content.addView(holder, at(60, 180, 160, 160));
    content.addView(new View(this), at(0, 0, 1, 1400));
    scroll.addView(content);
    page.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
    root.addView(page, new FrameLayout.LayoutParams(-1, -1));
    header = new Blur(this, page);
    root.addView(header, at(20, 40, 60, 60));
    bar = new Blur(this, page);
    root.addView(bar, at(0, 420, 300, 70));
    label = new TextView(this);
    label.setText("0");
    root.addView(label, at(320, 60, 60, 30));
    field = new EditText(this);
    root.addView(field, at(20, 520, 200, 50));
    setContentView(root);
    getWindow().getDecorView().post(() -> step(getIntent()));
  }

  private FrameLayout.LayoutParams at(int left, int top, int width, int height) {
    FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(width < 0 ? width : (int) (width * dp), (int) (height * dp));
    p.leftMargin = (int) (left * dp);
    p.topMargin = (int) (top * dp);
    return p;
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    step(intent);
  }

  @Override
  public void onConfigurationChanged(Configuration c) {
    super.onConfigurationChanged(c);
    boolean dark = (c.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    page.setBackgroundColor(dark ? 0xFF202020 : 0xFFFFFFFF);
  }

  private void step(Intent intent) {
    if (intent.getData() == null) return;
    String what = intent.getData().getQueryParameter("do");
    String n = intent.getData().getQueryParameter("n");
    step(what, n == null ? 1 : Integer.parseInt(n));
  }

  /** One step a frame, so each has a frame of its own. */
  private void step(String what, int left) {
    if (left == 0) {
      page.postDelayed(() -> System.out.println("picturefixture: shown " + what), 100);
      return;
    }
    one(what);
    page.postOnAnimation(() -> page.post(() -> step(what, left - 1)));
  }

  private void one(String what) {
    switch (what) {
      case "tick" -> picture.next();
      case "ticks" -> {
        picture.next();
        second.next();
      }
      case "tick-label" -> {  // a picture and another change in one frame
        picture.next();
        label.setText(label.getText() + "1");
      }
      case "tick-move" -> {  // and one that no display list has
        picture.next();
        header.setTranslationY(header.getTranslationY() + 10 * dp);
      }
      case "tick-over" -> {
        picture.next();
        header.setTranslationX(100 * dp);
        header.setTranslationY(200 * dp);
      }
      case "transform" -> {  // shown from the next picture on
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.setScale(0.5f, 0.7f, 40, 40);
        picture.setTransform(m);
      }
      case "no-transform" -> picture.setTransform(null);
      case "small" -> picture.getSurfaceTexture().setDefaultBufferSize(100, 90);
      case "not-small" -> picture.getSurfaceTexture().setDefaultBufferSize(picture.getWidth(), picture.getHeight());
      case "scroll" -> scroll.scrollBy(0, (int) (13 * dp));
      case "row" -> {  // under the header and beside it: each frame draws a part of the header's layer, and a part of that
        TextView row = (TextView) ((FrameLayout) scroll.getChildAt(0)).getChildAt(0);
        row.setText("Row 0 " + (row.getText().length() % 7));
      }
      case "top" -> scroll.scrollTo(0, 0);
      case "header-over" -> {  // the blur view itself is not drawn again: its layer is what it was
        header.setTranslationX(100 * dp);
        header.setTranslationY(200 * dp);
      }
      case "header-near" -> {  // beside the picture, within the blur's reach
        header.setTranslationX(100 * dp);
        header.setTranslationY(76 * dp);
      }
      case "header-back" -> {
        header.setTranslationX(0);
        header.setTranslationY(0);
      }
      case "fade" -> holder.setAlpha(0.6f);
      case "page-fade" -> page.setAlpha(0.7f);
      case "solid" -> {
        holder.setAlpha(1);
        page.setAlpha(1);
      }
      case "layer" -> holder.setLayerType(View.LAYER_TYPE_HARDWARE, null);
      case "no-layer" -> holder.setLayerType(View.LAYER_TYPE_NONE, null);
      case "effect" -> holder.setRenderEffect(RenderEffect.createBlurEffect(6 * dp, 6 * dp, Shader.TileMode.CLAMP));
      case "no-effect" -> holder.setRenderEffect(null);
      case "turn" -> {
        holder.setRotation(30);
        holder.setScaleX(1.3f);
      }
      case "tilt" -> holder.setRotationY(35);
      case "straight" -> {
        holder.setRotation(0);
        holder.setScaleX(1);
        holder.setRotationY(0);
      }
      case "grow" -> {
        holder.getLayoutParams().width += (int) (20 * dp);
        holder.requestLayout();
      }
      case "second" -> {
        second = new Picture(this, 90);
        ((FrameLayout) scroll.getChildAt(0)).addView(second, at(250, 230, 90, 60));
      }
      case "no-second" -> ((FrameLayout) scroll.getChildAt(0)).removeView(second);
      case "away" -> holder.removeView(picture);
      case "again" -> holder.addView(picture, new FrameLayout.LayoutParams(-1, -1));
      case "hide" -> holder.setVisibility(View.INVISIBLE);
      case "show" -> holder.setVisibility(View.VISIBLE);
      case "hide-self" -> picture.setVisibility(View.INVISIBLE);
      case "show-self" -> picture.setVisibility(View.VISIBLE);
      case "dialog" -> {
        dialog = new Dialog(this);
        TextView text = new TextView(this);
        text.setText("A window over the page");
        text.setPadding(60, 60, 60, 60);
        dialog.setContentView(text);
        dialog.getWindow().setLayout((int) (220 * dp), (int) (90 * dp));
        dialog.getWindow().setWindowAnimations(0);
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        dialog.getWindow().setGravity(Gravity.CENTER);
        dialog.show();
      }
      case "no-dialog" -> dialog.dismiss();
      case "keyboard" -> {
        field.setCursorVisible(false);
        field.requestFocus();
        getSystemService(InputMethodManager.class).showSoftInput(field, 0);
      }
      case "no-keyboard" -> getSystemService(InputMethodManager.class).hideSoftInputFromWindow(field.getWindowToken(), 0);
      case "bitmap" -> {  // what getBitmap gives, shown beside the picture
        Bitmap b = picture.getBitmap(80, 80);
        header.setForeground(new android.graphics.drawable.BitmapDrawable(getResources(), b));
      }
      case "no-bitmap" -> header.setForeground(null);
      default -> throw new IllegalArgumentException(what);
    }
  }

  /** Its next picture follows from how many it has shown. */
  private static final class Picture extends TextureView implements TextureView.SurfaceTextureListener {
    private final int hue;
    private int count;

    Picture(Context context, int hue) {
      super(context);
      this.hue = hue;
      setOpaque(false);
      setSurfaceTextureListener(this);
    }

    void next() {
      count++;
      draw();
    }

    private void draw() {
      Canvas c = lockCanvas();
      if (c == null) return;
      c.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
      Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
      p.setColor(Color.HSVToColor(new float[] {(hue + count * 47) % 360, 0.9f, 0.8f}));
      float w = c.getWidth();
      float h = c.getHeight();
      c.drawOval(0, 0, w, h, p);
      p.setColor(Color.WHITE);
      c.drawCircle(w * (0.2f + count % 7 * 0.1f), h / 2, h / 6, p);
      unlockCanvasAndPost(c);
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture s, int width, int height) {
      draw();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture s, int width, int height) {
      draw();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture s) {
      return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture s) {}
  }

  /** Its children in a display list of its own, which {@link Blur} draws too. */
  private static final class Page extends FrameLayout {
    final RenderNode node = new RenderNode("page");

    Page(Context context) {
      super(context);
      setBackgroundColor(0xFFFFFFFF);
      setClipChildren(false);
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
      if (!canvas.isHardwareAccelerated()) {
        super.dispatchDraw(canvas);
        return;
      }
      node.setPosition(0, 0, getWidth(), getHeight());
      RecordingCanvas c = node.beginRecording();
      super.dispatchDraw(c);
      node.endRecording();
      canvas.drawRenderNode(node);
    }
  }

  /** What is behind it in the page, blurred: all of the page is in the layer, and this view's part of it is shown. */
  private static final class Blur extends View {
    private final RenderNode node = new RenderNode("blur");
    private final Page page;

    Blur(Context context, Page page) {
      super(context);
      this.page = page;
      float radius = 5 * getResources().getDisplayMetrics().density;
      node.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP));
      // As the libraries do, so the blur follows this view when only its place changes.
      page.getViewTreeObserver().addOnPreDrawListener(() -> {
        node.setTranslationX(-getLeft() - getTranslationX());
        node.setTranslationY(-getTop() - getTranslationY());
        return true;
      });
    }

    @Override
    protected void onDraw(Canvas canvas) {
      if (!canvas.isHardwareAccelerated()) return;
      node.setPosition(0, 0, page.getWidth(), page.getHeight());
      RecordingCanvas c = node.beginRecording();
      c.drawRenderNode(page.node);
      node.endRecording();
      canvas.save();
      canvas.clipRect(0, 0, getWidth(), getHeight());
      canvas.drawRenderNode(node);
      canvas.drawColor(0x40FFFFFF);
      canvas.restore();
    }
  }
}
