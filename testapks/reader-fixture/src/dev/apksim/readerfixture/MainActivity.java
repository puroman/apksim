package dev.apksim.readerfixture;

import android.app.Activity;
import android.content.Context;
import android.graphics.Rect;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** A scrolled column of what a screen reader stops on, and of what it reads with something else or not at all. */
public class MainActivity extends Activity {
  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout column = column();
    column.addView(text("Plain text"));

    // A card that is clickable, holding rows that are focusable with a label and no click, as React Native's
    // `accessible` views are, a text of its own, and one kept from screen readers.
    LinearLayout card = column();
    card.setOnClickListener(v -> Log.i("readerfixture", "click card"));
    card.addView(text("Weekly goals"));
    TextView unsaid = text("Not for readers");
    unsaid.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    card.addView(unsaid);
    card.addView(row("Movement, 0 of 2", "Movement"));
    card.addView(row("Sleep, 1 of 3", "Sleep"));
    column.addView(card);

    // A focusable row without a label of its own is read as its texts.
    column.addView(row(null, "Left", "Right"));
    column.addView(new LinkedText(this));

    // Focusable, with nothing to say that is not a stop of its own: none itself.
    LinearLayout around = column();
    around.setFocusable(true);
    TextView button = text("Inside");
    button.setOnClickListener(v -> Log.i("readerfixture", "click inside"));
    around.addView(button);
    column.addView(around);

    View unnamed = new View(this);
    unnamed.setOnClickListener(v -> Log.i("readerfixture", "click unnamed"));
    column.addView(unnamed, new LinearLayout.LayoutParams(200, 100));

    ScrollView scroller = new ScrollView(this);
    scroller.setFitsSystemWindows(true);
    scroller.addView(column);
    setContentView(scroller);
  }

  private LinearLayout column() {
    LinearLayout l = new LinearLayout(this);
    l.setOrientation(LinearLayout.VERTICAL);
    return l;
  }

  private LinearLayout row(String label, String... texts) {
    LinearLayout l = new LinearLayout(this);
    l.setFocusable(true);
    l.setContentDescription(label);
    for (String t : texts) l.addView(text(t));
    return l;
  }

  private TextView text(String s) {
    TextView t = new TextView(this);
    t.setText(s);
    return t;
  }

  /** A text whose two links are nodes of its own, made as androidx's ExploreByTouchHelper makes them. */
  private static final class LinkedText extends TextView {
    private static final String[] LINKS = {"first.example", "second.example"};

    LinkedText(Context context) {
      super(context);
      setText("Sources: first.example, second.example");
    }

    @Override
    public AccessibilityNodeProvider getAccessibilityNodeProvider() {
      return new AccessibilityNodeProvider() {
        @Override
        public AccessibilityNodeInfo createAccessibilityNodeInfo(int id) {
          if (id == HOST_VIEW_ID) {
            AccessibilityNodeInfo host = AccessibilityNodeInfo.obtain(LinkedText.this);
            onInitializeAccessibilityNodeInfo(host);
            for (int i = 0; i < LINKS.length; i++) host.addChild(LinkedText.this, i);
            return host;
          }
          AccessibilityNodeInfo link = AccessibilityNodeInfo.obtain(LinkedText.this, id);
          link.setParent(LinkedText.this);
          link.setPackageName(getContext().getPackageName());
          link.setClassName("android.widget.Button");
          link.setContentDescription(LINKS[id]);
          link.setEnabled(true);
          link.setFocusable(true);
          link.setClickable(true);
          link.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
          link.setVisibleToUser(true);
          int[] at = new int[2];
          getLocationOnScreen(at);
          link.setBoundsInScreen(new Rect(at[0] + id * 200, at[1], at[0] + id * 200 + 190, at[1] + getHeight()));
          return link;
        }

        @Override
        public boolean performAction(int id, int action, Bundle arguments) {
          if (id == HOST_VIEW_ID) return performAccessibilityAction(action, arguments);
          if (action != AccessibilityNodeInfo.ACTION_CLICK) return false;
          Log.i("readerfixture", "click " + LINKS[id]);
          return true;
        }
      };
    }
  }
}
