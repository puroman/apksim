package dev.apksim;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAccessibilityManager;
import org.robolectric.util.ReflectionHelpers;

/**
 * An opt-in screen reader, for testing an app's accessibility without a device (issue 805): the `screenreader` control
 * command. While on, AccessibilityManager reports what it does with TalkBack running (isEnabled, isTouchExplorationEnabled,
 * one enabled spoken-feedback service, listeners called when it changes), so an app and Compose build and publish their
 * semantics as they do for a screen reader. The reader keeps a focus on one element of the topmost accessibility window,
 * moves it in traversal order (`next`, `previous`), acts on it (`activate`: ACTION_CLICK, a double tap) and says what a
 * screen reader would announce: label, role, state and hint, and what the app announces itself (announcements, window
 * titles, toasts and live-region changes). Nothing is spoken aloud: the utterances are kept in
 * a log, read through the control API and echoed to stderr, so tests can assert on them. A focus outline can be drawn
 * over the focused element (a ViewOverlay of the window's root view, so it shows in screenshots).
 *
 * <p>Simplified: the traversal is the tree's own order (a depth-first walk of what Nodes sees), not TalkBack's
 * top-to-bottom, left-to-right sort of siblings. Which nodes are stops is TalkBack's rule ({@link ScreenReaderTree}); a
 * Compose node arrives merged as Compose published it.
 */
final class ScreenReader {
  private ScreenReader() {}

  /** One element a screen reader can land on, with what it says. */
  private record Stop(Nodes.Node node, Rect bounds, String says) {}

  private static final String SERVICE_PACKAGE = "dev.apksim.screenreader";
  private static final String SERVICE_CLASS = "dev.apksim.screenreader.ScreenReaderService";
  private static final String ROLE_KEY = "AccessibilityNodeInfo.roleDescription";
  private static final String UNLABELED = "Unlabeled";  // TalkBack's word for a control it cannot name
  private static final int LOG_LIMIT = 500;

  private static volatile boolean on;
  private static boolean outline = true;
  private static Nodes.Node focus;
  private static android.graphics.drawable.Drawable outlineDrawable;
  private static View outlineHost;
  private static final List<String> LOG = new ArrayList<>();
  private static int seq;

  static boolean on() {
    return on;
  }

  /** The `screenreader` control command; main thread. */
  static String command(String[] a) {
    String sub = a.length > 1 ? a[1] : "status";
    switch (sub) {
      case "on" -> {
        setEnabled(true);
        return status();
      }
      case "off" -> {
        setEnabled(false);
        return status();
      }
      case "status" -> {
        return status();
      }
      case "outline" -> {
        if (a.length < 3 || !a[2].matches("on|off")) return Answers.failed("usage: screenreader outline on|off");
        outline = a[2].equals("on");
        Nodes.Node refreshed = outline && focus != null ? focus.refresh() : null;
        if (refreshed != null) focus = refreshed;
        drawOutline(outline ? focus : null);
        return "outline " + a[2];
      }
      case "log" -> {
        if (a.length > 2 && a[2].equals("clear")) {
          synchronized (LOG) {
            LOG.clear();
          }
          return "ok";
        }
        int n = a.length > 2 ? Math.max(1, parse(a[2], Integer.MAX_VALUE)) : Integer.MAX_VALUE;
        synchronized (LOG) {
          if (LOG.isEmpty()) return "empty";
          return String.join(" ; ", LOG.subList(Math.max(0, LOG.size() - n), LOG.size()));
        }
      }
      default -> {
        // fall through: the commands below need the reader on
      }
    }
    if (!on) return Answers.failed("error: the screen reader is off (screenreader on)");
    switch (sub) {
      case "next", "previous", "prev", "first", "last" -> {
        List<Stop> stops = stops();
        if (stops.isEmpty()) return Answers.failed("error: nothing to focus");
        int at = indexOf(stops, focus);
        int to = switch (sub) {
          case "first" -> 0;
          case "last" -> stops.size() - 1;
          case "next" -> at + 1;
          default -> at < 0 ? stops.size() - 1 : at - 1;
        };
        if (to < 0 || to >= stops.size()) return Answers.failed("error: " + (to < 0 ? "no previous element" : "no next element"));
        return land(stops.get(to));
      }
      case "focus" -> {
        if (focus == null) return "no focus";
        List<Stop> stops = stops();
        int at = indexOf(stops, focus);
        return at < 0 ? Answers.failed("error: the focused element is gone") : describe(at, stops.get(at));
      }
      case "activate" -> {
        if (focus == null) return Answers.failed("error: nothing focused (screenreader next)");
        List<Stop> stops = stops();
        int at = indexOf(stops, focus);
        if (at < 0) return Answers.failed("error: the focused element is gone");
        Stop s = stops.get(at);
        boolean done = s.node().perform(AccessibilityNodeInfo.ACTION_CLICK, null);
        record("activate", s.says() + (done ? "" : " (not actionable)"));
        return done ? "ok: " + s.says() : Answers.failed("error: " + s.says() + " does not handle a click");
      }
      case "traversal" -> {
        // Every stop in order, with its bounds and what is said: a missing label or a wrong order shows here.
        StringBuilder b = new StringBuilder();
        List<Stop> stops = stops();
        for (int i = 0; i < stops.size(); i++) b.append(describe(i, stops.get(i))).append(" ; ");
        return stops.isEmpty() ? "empty" : b.toString();
      }
      default -> {
        return Answers.failed("usage: screenreader [on|off|status|next|previous|first|last|focus|activate|traversal|log [N|clear]|outline on|off]");
      }
    }
  }

  private static int parse(String s, int fallback) {
    try {
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static String status() {
    return (on ? "on" : "off") + " touchExploration=" + (on ? "true" : "false") + " outline=" + (outline ? "on" : "off")
        + (!on && LateTrees.on() ? " accessibility=on (a query asked for a view's tree)" : "")
        + (focus == null ? "" : " focus=\"" + Nodes.quote(sayNow(focus)) + "\"");
  }

  // --- AccessibilityManager ---------------------------------------------------------------------------------------

  private static void setEnabled(boolean now) {
    if (now == on) return;
    on = now;
    AccessibilityManager am = RuntimeEnvironment.getApplication().getSystemService(AccessibilityManager.class);
    ShadowAccessibilityManager shadow = Shadow.extract(am);
    shadow.setEnabledAccessibilityServiceList(now ? List.of(serviceInfo()) : List.of());
    shadow.setTouchExplorationEnabled(now);
    if (now || !(Uia.connected() || LateTrees.on())) shadow.setEnabled(now);  // a test's UiAutomation keeps accessibility on, as a query of a Flutter screen does
    if (!now) {
      SAID.clear();
      focus = null;
      drawOutline(null);
    }
    record(now ? "on" : "off", "screen reader " + (now ? "on" : "off"));
  }

  private static AccessibilityServiceInfo serviceInfo() {
    AccessibilityServiceInfo info = new AccessibilityServiceInfo();
    info.feedbackType = AccessibilityServiceInfo.FEEDBACK_SPOKEN;
    info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
    info.flags = AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
        | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
    ServiceInfo service = new ServiceInfo();
    service.packageName = SERVICE_PACKAGE;
    service.name = SERVICE_CLASS;
    service.applicationInfo = new android.content.pm.ApplicationInfo();
    service.applicationInfo.packageName = SERVICE_PACKAGE;
    ResolveInfo resolve = new ResolveInfo();
    resolve.serviceInfo = service;
    ReflectionHelpers.setField(info, "mResolveInfo", resolve);
    return info;
  }

  // --- Events ------------------------------------------------------------------------------------------------------

  /** An accessibility event a view sent (ShadowSimAccessibilityManager), on the sending thread: what the app announces. */
  static void onEvent(AccessibilityEvent event) {
    if (!on) return;
    try {
      int type = event.getEventType();
      String kind;
      if (type == AccessibilityEvent.TYPE_ANNOUNCEMENT) kind = "announcement";
      else if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) kind = "window";
      else if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) kind = "toast";
      else if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) kind = "live";  // a change with text, or a live region's to be read
      else return;
      StringBuilder said = new StringBuilder();
      for (CharSequence t : event.getText()) {
        if (t != null && t.length() > 0) said.append(said.length() > 0 ? " " : "").append(t);
      }
      if (said.length() == 0 && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && event.getContentDescription() != null) {
        said.append(event.getContentDescription());
      }
      if (said.length() > 0) record(kind, said.toString());
      else if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) liveNode(event.getSourceNodeId());
    } catch (RuntimeException e) {
      // an event this cannot read: not spoken
    }
  }

  /** The changed nodes a posted read is still to come for: several events for one node are one announcement. */
  private static final Set<Long> CHANGED = new HashSet<>();

  /** What each live region (a view, or a node of its provider) said last: unchanged, it is not said again. */
  private static final Map<View, Map<Integer, String>> SAID = new WeakHashMap<>();

  /**
   * A view or a node of a provider (Compose's, say) changed, and its event has no text: the framework puts none in a
   * content change, so what it says is read from the node, if that is a live region, once the call that sent the event
   * is over (a node is not read inside it).
   */
  private static void liveNode(long source) {
    synchronized (CHANGED) {
      if (!CHANGED.add(source)) return;
    }
    new Handler(Looper.getMainLooper()).post(() -> {
      synchronized (CHANGED) {
        CHANGED.remove(source);
      }
      if (!on) return;
      try {
        int virtual = AccessibilityNodeInfo.getVirtualDescendantId(source);
        for (View root : Host.rootViews()) {
          View host = view(root, AccessibilityNodeInfo.getAccessibilityViewId(source));
          if (host == null) continue;
          AccessibilityNodeInfo info;
          if (virtual == AccessibilityNodeProvider.HOST_VIEW_ID) {
            info = host.createAccessibilityNodeInfo();
          } else {
            AccessibilityNodeProvider p = host.getAccessibilityNodeProvider();
            info = p == null ? null : p.createAccessibilityNodeInfo(virtual);
          }
          String said = info == null || info.getLiveRegion() == View.ACCESSIBILITY_LIVE_REGION_NONE || !info.isVisibleToUser()
              || hidden(host) ? null : liveText(new Nodes.Node(host, virtual, info));
          if (said == null) {
            Map<Integer, String> of = SAID.get(host);
            if (of != null) of.remove(virtual);  // gone: said again when it comes back
          } else if (!said.equals(SAID.computeIfAbsent(host, h -> new HashMap<>()).put(virtual, said)) && !said.isEmpty()) {
            record("live", said);
          }
          return;
        }
      } catch (RuntimeException e) {
        // a node this cannot read: not spoken
      }
    });
  }

  /** What a live region says now, or "" for nothing. A layout with no label of its own says what its views say. */
  private static String liveText(Nodes.Node n) {
    List<String> inner = new ArrayList<>();
    if (label(n).isEmpty() && n.virtualId == AccessibilityNodeProvider.HOST_VIEW_ID && n.host instanceof ViewGroup) {
      Nodes.walkDepth(List.of(n.host), (c, depth) -> {
        String t = depth > 0 && c.info.isVisibleToUser() && !hidden(c.host) ? label(c) : "";
        if (!t.isEmpty()) inner.add(t);
      });
    }
    return label(n).isEmpty() && inner.isEmpty() ? "" : says(n, inner);
  }

  /** Not findViewByAccessibilityIdTraversal: AndroidComposeView's calls itself for ever here. */
  private static View view(View v, int accessibilityId) {
    if (v.getAccessibilityViewId() == accessibilityId) return v;
    if (v instanceof ViewGroup g) {
      for (int i = 0; i < g.getChildCount(); i++) {
        View found = view(g.getChildAt(i), accessibilityId);
        if (found != null) return found;
      }
    }
    return null;
  }

  private static void record(String kind, String text) {
    String line;
    synchronized (LOG) {
      line = "#" + ++seq + " " + kind + " \"" + Nodes.quote(text) + "\"";
      LOG.add(line);
      if (LOG.size() > LOG_LIMIT) LOG.remove(0);
    }
    System.err.println("[apksim] screen reader: " + line);
  }

  // --- Traversal ---------------------------------------------------------------------------------------------------

  private static String land(Stop s) {
    focus = s.node();
    drawOutline(focus);
    record("focus", s.says());
    List<Stop> stops = stops();
    int at = indexOf(stops, focus);
    return describe(at, s);
  }

  private static String describe(int index, Stop s) {
    Rect r = s.bounds();
    return "#" + index + " [" + r.left + "," + r.top + "," + r.right + "," + r.bottom + "] \"" + Nodes.quote(s.says()) + "\"";
  }

  private static int indexOf(List<Stop> stops, Nodes.Node of) {
    if (of == null) return -1;
    for (int i = 0; i < stops.size(); i++) {
      Nodes.Node n = stops.get(i).node();
      if (n.host == of.host && n.virtualId == of.virtualId) return i;
    }
    return -1;
  }

  private static String sayNow(Nodes.Node n) {
    List<Stop> stops = stops();
    int at = indexOf(stops, n);
    if (at >= 0) return stops.get(at).says();
    Nodes.Node fresh = n.refresh();
    return fresh == null ? "(gone)" : says(fresh, List.of());
  }

  /** The elements of the topmost accessibility window a screen reader stops on, in traversal order. */
  private static List<Stop> stops() {
    List<View> reported = AccessibleWindows.reported(Host.rootViews());
    List<Stop> out = new ArrayList<>();
    if (reported.isEmpty()) return out;
    ScreenReaderTree tree = new ScreenReaderTree(reported.get(reported.size() - 1));
    int[] with = tree.readWith();
    for (int i = 0; i < with.length; i++) {
      if (with[i] != i) continue;
      Nodes.Node n = tree.nodes.get(i);
      Rect r = new Rect();
      n.info.getBoundsInScreen(r);
      if (r.width() <= 0 || r.height() <= 0) continue;
      List<String> inner = new ArrayList<>();  // the labels below it that are no stops of their own
      for (int j = i + 1; j < with.length; j++) {
        String t = with[j] == i ? label(tree.nodes.get(j)) : "";
        if (!t.isEmpty()) inner.add(t);
      }
      String says = says(n, inner);
      out.add(new Stop(n, r, says.isEmpty() ? UNLABELED : says));
    }
    return out;
  }

  /** Whether a view or an ancestor hides its descendants from accessibility (importantForAccessibility noHideDescendants). */
  static boolean hidden(View host) {
    for (Object p = host; p instanceof View v; p = v.getParent()) {
      if (v.getImportantForAccessibility() == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) return true;
    }
    return false;
  }

  // --- What is said ------------------------------------------------------------------------------------------------

  private static String label(Nodes.Node n) {
    if (n.info.isPassword()) return "";  // a password's characters are never read; role/hint carry the field info
    String d = n.description();
    return d.isEmpty() ? n.text() : d;  // a content description replaces the text, as TalkBack reads it
  }

  /** What a screen reader says on landing on [n]: label, role, state, then the hint for what a double tap does. */
  static String says(Nodes.Node n, List<String> inner) {
    AccessibilityNodeInfo i = n.info;
    List<String> parts = new ArrayList<>();
    String label = label(n);
    if (label.isEmpty() && !inner.isEmpty()) label = String.join(", ", inner);
    if (label.isEmpty() && i.isEditable() && !n.hint().isEmpty()) label = n.hint();
    if (label.isEmpty() && (i.isClickable() || i.isEditable() || i.isCheckable() || className(i).endsWith("ImageView"))) {
      label = UNLABELED;
    }
    if (!label.isEmpty()) parts.add(label.replace('\n', ' '));
    String role = role(i);
    if (!role.isEmpty()) parts.add(role);
    CharSequence stateText = i.getStateDescription();
    if (stateText != null && stateText.length() > 0) parts.add(stateText.toString());
    else if (i.isCheckable()) parts.add(switchLike(i) ? (i.isChecked() ? "on" : "off") : (i.isChecked() ? "checked" : "not checked"));
    if (i.isSelected()) parts.add("selected");
    AccessibilityNodeInfo.RangeInfo range = i.getRangeInfo();
    if (range != null) parts.add(trim(range.getCurrent()));
    if (!i.isEnabled()) parts.add("disabled");
    if (i.isPassword()) parts.add("password");
    if (i.isEditable() && i.isFocusable() && !n.hint().isEmpty() && !n.text().isEmpty()) parts.add(n.hint());
    if (i.isEnabled() && i.isClickable()) parts.add("double tap to activate");
    else if (i.isEnabled() && i.isLongClickable()) parts.add("double tap and hold to long press");
    return String.join(", ", parts);
  }

  private static String className(AccessibilityNodeInfo i) {
    return String.valueOf(i.getClassName());
  }

  private static boolean switchLike(AccessibilityNodeInfo i) {
    String c = className(i);
    return c.endsWith("Switch") || c.endsWith("ToggleButton");
  }

  private static String role(AccessibilityNodeInfo i) {
    CharSequence custom = i.getExtras().getCharSequence(ROLE_KEY);
    if (custom != null && custom.length() > 0) return custom.toString();
    String c = className(i);
    String simple = c.substring(c.lastIndexOf('.') + 1);
    if (i.isHeading()) return "heading";
    return switch (simple) {
      case "Button", "ImageButton", "MaterialButton", "AppCompatButton" -> "button";
      case "CheckBox", "AppCompatCheckBox", "MaterialCheckBox" -> "check box";
      case "RadioButton", "AppCompatRadioButton" -> "radio button";
      case "Switch", "SwitchCompat", "ToggleButton", "MaterialSwitch" -> "switch";
      case "EditText", "AppCompatEditText", "TextInputEditText" -> "edit box";
      case "ImageView", "AppCompatImageView" -> "image";
      case "SeekBar" -> "slider";
      case "ProgressBar" -> "progress bar";
      case "Spinner" -> "drop-down list";
      case "TabWidget" -> "tab";
      case "WebView" -> "web view";
      default -> "";
    };
  }

  private static String trim(float v) {
    return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
  }

  // --- Focus outline -----------------------------------------------------------------------------------------------

  /** The outline over [n] in its window's root view overlay, or none for null. Main thread. */
  private static void drawOutline(Nodes.Node n) {
    try {
      if (outlineHost != null && outlineDrawable != null) outlineHost.getOverlay().remove(outlineDrawable);
      outlineHost = null;
      outlineDrawable = null;
      if (n == null || !outline) return;
      Rect screen = new Rect();
      n.info.getBoundsInScreen(screen);
      View root = n.host.getRootView();
      int[] at = Host.screenPosition(root);
      Rect local = new Rect(screen);
      local.offset(-at[0], -at[1]);
      android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
      d.setStroke(Math.max(3, Math.round(root.getResources().getDisplayMetrics().density * 3f)), Color.rgb(0x1a, 0x73, 0xe8));
      d.setBounds(local);
      root.getOverlay().add(d);
      outlineHost = root;
      outlineDrawable = d;
    } catch (RuntimeException e) {
      System.err.println("[apksim] screen reader outline not drawn: " + e);
    }
  }
}
