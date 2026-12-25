package dev.apksim.shadowfixture;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Intent;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

/**
 * Twelve cards that never change, and a dot that moves for ever above them. shadowfixture://show?shadow=S&layer=true shows
 * them with a shadow S of none, elevation, roundrect (Canvas.drawRoundRect with a BlurMaskFilter) or path (Canvas.drawPath
 * with one), and in a hardware layer. With cut=N the cards are moved so that the window shows N px of the last row and of
 * the right column: the clip cuts their shadows.
 */
public class MainActivity extends Activity {
  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    show(getIntent());
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    show(intent);
  }

  private void show(Intent intent) {
    Uri link = intent.getData();
    String shadow = link == null ? "none" : link.getQueryParameter("shadow");
    boolean layer = link != null && link.getBooleanQueryParameter("layer", false);
    float dp = getResources().getDisplayMetrics().density;
    int width = getResources().getDisplayMetrics().widthPixels;
    FrameLayout root = new FrameLayout(this);
    root.setBackgroundColor(0xFFEDE4DC);
    FrameLayout cards = new FrameLayout(this);
    cards.setClipChildren(false);
    for (int i = 0; i < 12; i++) {
      Card card = new Card(this, shadow, dp);
      FrameLayout.LayoutParams at = new FrameLayout.LayoutParams((width - (int) (60 * dp)) / 2, (int) (90 * dp));
      at.leftMargin = (int) (20 * dp) + (i % 2) * (at.width + (int) (20 * dp));
      at.topMargin = (int) (120 * dp) + (i / 2) * (int) (112 * dp);
      cards.addView(card, at);
    }
    String cut = link == null ? null : link.getQueryParameter("cut");
    if (cut != null) {  // by whole pixels: the shadows are the same ones, at another place
      int shown = Integer.parseInt(cut);
      cards.setTranslationX((width - (int) (60 * dp)) / 2 + (int) (20 * dp) - shown);
      cards.setTranslationY(getResources().getDisplayMetrics().heightPixels - (int) (120 * dp) - 5 * (int) (112 * dp) - shown);
    }
    if (layer) cards.setLayerType(View.LAYER_TYPE_HARDWARE, null);
    root.addView(cards, new FrameLayout.LayoutParams(-1, -1));
    View dot = new View(this);
    dot.setBackgroundColor(0xFF6A3DE0);
    FrameLayout.LayoutParams at = new FrameLayout.LayoutParams((int) (24 * dp), (int) (24 * dp));
    at.topMargin = (int) (56 * dp);
    root.addView(dot, at);
    setContentView(root);
    ObjectAnimator move = ObjectAnimator.ofFloat(dot, View.TRANSLATION_X, 0, width - 24 * dp);
    move.setDuration(2000);
    move.setRepeatCount(ValueAnimator.INFINITE);
    move.setRepeatMode(ValueAnimator.REVERSE);
    move.start();
    Log.i("shadowfixture", "shown shadow=" + shadow + " layer=" + layer);
  }

  private static final class Card extends View {
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint blur = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final String shadow;
    private final float dp;

    Card(Activity activity, String shadow, float dp) {
      super(activity);
      this.shadow = shadow;
      this.dp = dp;
      fill.setColor(Color.WHITE);
      blur.setColor(0x40201040);
      blur.setMaskFilter(new BlurMaskFilter(12 * dp, BlurMaskFilter.Blur.NORMAL));
      if (shadow.equals("elevation")) {
        setElevation(8 * dp);
        setOutlineProvider(new ViewOutlineProvider() {
          @Override
          public void getOutline(View view, Outline outline) {
            outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), 20 * dp);
          }
        });
      }
    }

    @Override
    protected void onDraw(Canvas canvas) {
      float radius = 20 * dp;
      float down = 4 * dp;
      if (shadow.equals("roundrect")) {
        canvas.drawRoundRect(0, down, getWidth(), getHeight() + down, radius, radius, blur);
      } else if (shadow.equals("path")) {
        Path path = new Path();
        path.addRoundRect(0, down, getWidth(), getHeight() + down, radius, radius, Path.Direction.CW);
        canvas.drawPath(path, blur);
      }
      canvas.drawRoundRect(0, 0, getWidth(), getHeight(), radius, radius, fill);
    }
  }
}
