package dev.apksim.navbarfixture;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsetsController;

/**
 * One colour from edge to edge, with target SDK 36 and nothing said about the navigation bar, so Android's defaults hold.
 * navbarfixture://show?icons=light asks for light icons in the bar, and ?contrast=false for no contrast behind them.
 */
public class MainActivity extends Activity {
  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    View view = new View(this);
    view.setBackgroundColor(0xFF2060A0);
    setContentView(view);
    show(getIntent());
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    show(intent);
  }

  private void show(Intent intent) {
    Uri link = intent.getData();
    boolean lightIcons = link != null && "light".equals(link.getQueryParameter("icons"));
    int dark = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
    getWindow().getInsetsController().setSystemBarsAppearance(lightIcons ? 0 : dark, dark);
    getWindow().setNavigationBarContrastEnforced(link == null || link.getBooleanQueryParameter("contrast", true));
  }
}
