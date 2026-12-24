package dev.apksim;

import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import java.util.List;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * The status bar and gesture navigation bar: whether the device has them, and whether the app has hidden them.
 *
 * <p>The device's presets (phone, foldable and tablet have both, desktop and TV neither) can be overridden at launch
 * ({@code --status-bar on|off}, {@code --nav-bar gesture|buttons|off}) and while running ({@code bars}). A bar the device does not
 * have gets no inset (Robolectric's {@code SystemUi} behaviour is NO_STATUS_BAR / NO_NAVIGATION_BAR) and is not drawn in
 * the Mac window.
 *
 * <p>The app hiding a bar ({@code WindowInsetsController.hide}, and through ViewRootImpl's compatibility code the legacy
 * {@code SYSTEM_UI_FLAG_FULLSCREEN}/{@code HIDE_NAVIGATION} flags and {@code FLAG_FULLSCREEN}) reaches Robolectric's window
 * session as the window's requested visible types, which sets the bar invisible in {@code SystemUi}: its inset goes
 * to zero there, and this class stops drawing it. A swipe in from a hidden bar's edge shows the bars as the system does
 * for the window's behaviour: for BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE (legacy IMMERSIVE_STICKY) they are drawn over the
 * app for a while and the insets stay as they are; otherwise the window is told to show them
 * ({@code IWindow.showInsets} on a device), so its insets come back. With the deprecated "show by touch" behaviour (legacy
 * flags without IMMERSIVE) any touch does that.
 *
 * <p>Navigation is gestures (a 24 dp bar with a handle, Settings.Secure navigation_mode 2) or three buttons (Back, Home,
 * Recents in a 48 dp bar, navigation_mode 0), as a Pixel's System navigation setting chooses; Robolectric's SystemUi
 * gives each its inset. With buttons the bar is a window of the system's: a touch on it goes to its buttons, not to
 * the app (touch).
 */
final class SystemBars {
  private SystemBars() {}

  /** Overrides of the device's preset (launch options, the {@code bars} command); null follows the preset. */
  private static Boolean status;
  private static String nav;  // "gesture", "buttons" or "off"
  /** In a test run the preset is no bars, as Robolectric has them; only the launch options add them. */
  private static boolean noPreset;
  /** Until when (System.nanoTime) bars the app hid are drawn anyway after a swipe in immersive-sticky mode. */
  private static long transientUntil;
  /** SystemUI's AutoHideController hides transient bars after 2.25 s. */
  private static final long TRANSIENT_NANOS = 2_250_000_000L;
  // The swipe being followed: where it started and from which edge (0 none, 1 top, 2 bottom).
  private static int swipeEdge;
  private static float swipeStartY;

  /** The launch options, read after a standby takes the launch. */
  static void launchOptions() {
    status = parse(System.getProperty("apksim.statusBar"), "on");
    nav = parseNav(System.getProperty("apksim.navBar"));
  }

  private static Boolean parse(String v, String on) {
    if (v == null || v.isEmpty()) return null;
    if (v.equals(on) || v.equals("on")) return true;
    if (v.equals("off")) return false;
    throw new IllegalArgumentException("system bar option: " + v + " (" + on + " or off)");
  }

  private static String parseNav(String v) {
    if (v == null || v.isEmpty()) return null;
    if (v.equals("on")) return "gesture";
    if (v.equals("gesture") || v.equals("buttons") || v.equals("off")) return v;
    throw new IllegalArgumentException("--nav-bar: " + v + " (gesture, buttons or off)");
  }

  static boolean statusBar(Device d) {
    return status != null ? status : !noPreset && d.systemBars();
  }

  static boolean navBar(Device d) {
    return nav != null ? !nav.equals("off") : !noPreset && d.systemBars();
  }

  /** Whether a --setting names navigation_mode: the user's value stays. */
  private static boolean settingGiven() {
    for (int i = 0; ; i++) {
      String s = System.getProperty("apksim.setting." + i);
      if (s == null) return false;
      if (s.startsWith("secure:navigation_mode=")) return true;
    }
  }

  /** Whether navigation is three buttons rather than gestures. */
  static boolean navButtons(Device d) {
    return navBar(d) && "buttons".equals(nav);
  }

  /** The navigation bar's height in display pixels: 24 dp for gestures, 48 dp for buttons. */
  static int navPx(Device d) {
    return Math.round((navButtons(d) ? 48 : 24) * d.density());
  }

  /** The status bar clears a top cutout. Gesture navigation keeps its own 24 dp inset. */
  static int barPx(Device d) {
    int standard = Math.round(24 * d.density());
    android.view.DisplayCutout cutout = SkinShape.cutout();
    return cutout == null ? standard : Math.max(standard, cutout.getSafeInsetTop());
  }

  private static Object statusBehavior(Device d) {
    if (!statusBar(d)) return behavior("NO_STATUS_BAR");
    if (Skinning.current() == null) return behavior("STANDARD_STATUS_BAR");
    Class<?> type = robolectric("SystemUi$StatusBarBehavior");
    return java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, m, args) ->
        switch (m.getName()) {
          case "calculateSize" -> barPx(Device.current());
          case "calculateSide" -> ReflectionHelpers.getStaticField(robolectric("SystemUi$SystemBar$Side"), "TOP");
          case "toString" -> "status bar with cutout";
          case "hashCode" -> System.identityHashCode(proxy);
          case "equals" -> proxy == args[0];
          default -> throw new UnsupportedOperationException(m.getName());
        });
  }

  /** Gives Robolectric's SystemUi the bars this device has, so windows get their insets. */
  static void applyBehavior(Device d) {
    Object ui = systemUi();
    ReflectionHelpers.callInstanceMethod(ui, "setBehavior",
        ClassParameter.from(robolectric("SystemUi$StatusBarBehavior"), statusBehavior(d)),
        ClassParameter.from(robolectric("SystemUi$NavigationBarBehavior"),
            navButtons(d) ? buttonsBehavior() : behavior(navBar(d) ? "GESTURAL_NAVIGATION" : "NO_NAVIGATION_BAR")));
  }

  static void apply(Device d) {
    applyBehavior(d);
    // What apps and libraries read to tell the two apart (Settings.Secure.NAVIGATION_MODE: 0 buttons, 2 gestures, a
    // device's default). Written only when it changes, so a slot keeps no setting it did not need (SlotDevice keeps
    // those that differ from the defaults), and never over a --setting secure:navigation_mode=N.
    try {
      android.app.Application app = org.robolectric.RuntimeEnvironment.getApplication();
      if (app != null && !settingGiven()) {
        android.content.ContentResolver cr = app.getContentResolver();
        int want = navButtons(d) ? 0 : 2;
        if (android.provider.Settings.Secure.getInt(cr, "navigation_mode", 2) != want) {
          android.provider.Settings.Secure.putInt(cr, "navigation_mode", want);
        }
      }
    } catch (RuntimeException e) {
      // no application yet (a standby booting): the next apply sets it
    }
  }

  /** At each test's setup in a test run: Robolectric's no bars, or the launch options' bars, all of them showing. */
  static void testSetUp() {
    noPreset = true;
    launchOptions();
    transientUntil = 0;
    Object ui = systemUi();
    setVisible(ReflectionHelpers.callInstanceMethod(ui, "getStatusBar"), true);
    setVisible(ReflectionHelpers.callInstanceMethod(ui, "getNavigationBar"), true);
    apply(Device.current());
  }

  /** {@code bars [status on|off|toggle] [nav gesture|off|toggle]}: changes take effect in every window at once. */
  static String command(String[] a) {
    Device d = Device.current();
    String usage = "usage: bars [status on|off|toggle] [nav gesture|buttons|off|toggle]";
    if (a.length % 2 == 0) return Answers.failed(usage);
    // Every argument is checked before either bar changes, so a rejected command leaves bars and insets as they were.
    Boolean newStatus = status;
    String newNav = nav;
    for (int i = 1; i + 1 < a.length; i += 2) {
      String v = a[i + 1];
      try {
        switch (a[i]) {
          case "status" -> newStatus = v.equals("toggle") ? !statusBar(d) : parse(v, "on");
          case "nav" -> newNav = v.equals("toggle") ? (navBar(d) ? "off" : "gesture") : parseNav(v);
          default -> {
            return Answers.failed(usage);
          }
        }
      } catch (IllegalArgumentException e) {
        return Answers.failed(usage);
      }
      if ((a[i].equals("status") ? newStatus : newNav) == null) return Answers.failed(usage);
    }
    status = newStatus;
    nav = newNav;
    if (a.length > 1) {
      apply(d);
      notifyWindows();
    }
    return describe(d);
  }

  /** What the device has and what the app sees, e.g. "status on (hidden by the app), nav gesture (shown)". */
  static String describe(Device d) {
    Object ui = systemUi();
    return "status " + (statusBar(d) ? "on (" + shown(ReflectionHelpers.callInstanceMethod(ui, "getStatusBar")) + ")" : "off")
        + ", nav " + (navBar(d) ? (navButtons(d) ? "buttons (" : "gesture (") + shown(ReflectionHelpers.callInstanceMethod(ui, "getNavigationBar")) + ")" : "off")
        + (System.nanoTime() < transientUntil ? ", shown transiently" : "");
  }

  private static String shown(Object bar) {
    return visible(bar) ? "shown" : "hidden by the app";
  }

  /** The bars to draw in the Mac window now (pixels, 0 = none): the device's, less those the app hid. */
  static int[] drawn(boolean homeScreen) {
    Device d = Device.current();
    Object ui = systemUi();
    boolean transientShown = System.nanoTime() < transientUntil;
    boolean s = statusBar(d) && (homeScreen || transientShown || visible(ReflectionHelpers.callInstanceMethod(ui, "getStatusBar")));
    boolean n = navBar(d) && (homeScreen || transientShown || visible(ReflectionHelpers.callInstanceMethod(ui, "getNavigationBar")));
    return new int[] {s ? barPx(d) : 0, n && navBottom() ? navPx(d) : 0};
  }

  /** Whether the navigation bar is at the bottom (buttons go to the side of a phone in landscape: not drawn here). */
  private static boolean navBottom() {
    Object bar = ReflectionHelpers.callInstanceMethod(systemUi(), "getNavigationBar");
    return "BOTTOM".equals(String.valueOf((Object) ReflectionHelpers.callInstanceMethod(bar, "getSide")));
  }

  /** A touch that went down on the navigation buttons: which one ("back", "home", "recents"), until it lifts. */
  private static String button;

  /**
   * A touch on the three-button navigation bar (display pixels), which the bar's window takes rather than the app: the
   * button it lifts on, if it went down on that one ("back", "home" or "recents", for Host to act on), "" for a touch
   * the bar took that does nothing, or null when the touch is the app's.
   */
  static String buttonTouch(int type, float x, float y, int displayW, int displayH) {
    Device d = Device.current();
    if (type == SimWindow.DOWN) {
      button = null;
      // Only where the buttons are drawn: the Mac window, or the frames of a stream that has the bars (serve, beam).
      // The system shell (`apksim os`) draws its own and keeps their touches; a headless instance with neither has
      // none, so the strip stays the app's.
      boolean shown = (!SimWindow.isHeadless() || FrameStream.drawsBars()) && navButtons(d) && navBottom()
          && drawn(false)[1] > 0;
      if (!shown || y < displayH - navPx(d)) return null;
      // Back, Home and Recents centred at 0.3, 0.5 and 0.7 of the width, each 0.2 wide, as SystemUI lays them out.
      float f = x / displayW;
      button = f < 0.2 || f > 0.8 ? "" : f < 0.4 ? "back" : f < 0.6 ? "home" : "recents";
      return "";
    }
    if (button == null) return null;
    String b = button;
    if (type == SimWindow.UP || type == SimWindow.CANCEL) {
      button = null;
      float f = x / displayW;
      String at = f < 0.2 || f > 0.8 ? "" : f < 0.4 ? "back" : f < 0.6 ? "home" : "recents";
      return type == SimWindow.UP && at.equals(b) && y >= displayH - navPx(d) * 2 ? b : "";
    }
    return "";
  }

  /**
   * A touch on the screen (display pixels), before the app gets it: a swipe in from the edge of a bar the app hid shows
   * the bars, as SystemUI's gesture listener does. The app gets the touch either way.
   */
  static void touch(int type, float x, float y, List<View> roots, int displayH) {
    if (type == SimWindow.UP || type == SimWindow.CANCEL) {
      swipeEdge = 0;
      return;
    }
    Device d = Device.current();
    // Keep the edge gesture threshold independent of the camera inset.
    int band = Math.round(24 * d.density());
    if (type == SimWindow.DOWN) {
      swipeEdge = 0;
      View top = topRoot(roots);
      WindowInsetsController c = top == null ? null : top.getWindowInsetsController();
      int hidden = hiddenTypes(d);
      if (c == null || hidden == 0) return;
      if (c.getSystemBarsBehavior() == 0) {  // BEHAVIOR_SHOW_BARS_BY_TOUCH: legacy flags without IMMERSIVE
        c.show(hidden);
        return;
      }
      // Only an edge where the device has a bar: SystemUI listens for swipes from its bars.
      if (y < band && statusBar(d)) swipeEdge = 1;
      else if (y >= displayH - band && navBar(d)) swipeEdge = 2;
      swipeStartY = y;
      return;
    }
    if (swipeEdge == 0 || Math.abs(y - swipeStartY) < band) return;
    boolean inward = swipeEdge == 1 ? y > swipeStartY : y < swipeStartY;
    swipeEdge = 0;
    if (!inward) return;
    View top = topRoot(roots);
    WindowInsetsController c = top == null ? null : top.getWindowInsetsController();
    int hidden = hiddenTypes(d);
    if (c == null || hidden == 0) return;
    if (c.getSystemBarsBehavior() == WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE) {
      transientUntil = System.nanoTime() + TRANSIENT_NANOS;
    } else {
      c.show(hidden);
    }
  }

  /** The bar types this device has that the app has hidden. */
  private static int hiddenTypes(Device d) {
    Object ui = systemUi();
    int t = 0;
    if (statusBar(d) && !visible(ReflectionHelpers.callInstanceMethod(ui, "getStatusBar"))) t |= WindowInsets.Type.statusBars();
    if (navBar(d) && !visible(ReflectionHelpers.callInstanceMethod(ui, "getNavigationBar"))) t |= WindowInsets.Type.navigationBars();
    return t;
  }

  /**
   * The window that controls the bars: the top visible one that can take focus, as the system gives the bars' control
   * to the focused window (a non-focusable popup or tooltip on top does not get it).
   */
  private static View topRoot(List<View> roots) {
    for (int i = roots.size() - 1; i >= 0; i--) {
      View r = roots.get(i);
      if (r.getVisibility() != View.VISIBLE) continue;
      if (r.getLayoutParams() instanceof android.view.WindowManager.LayoutParams lp
          && (lp.flags & android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0) continue;
      return r;
    }
    return null;
  }

  /**
   * Every window gets its insets again, as Robolectric's window session does when a window changes what it shows (its
   * notifyInsetsChanges: new insets state, the bars' controls, a resize).
   */
  static void notifyWindows() {
    Object session = ReflectionHelpers.callStaticMethod(robolectric("ShadowWindowManagerGlobal"), "getWindowSessionDelegate");
    if (session == null) return;
    Object ui = systemUi();
    for (String bar : new String[] {"getStatusBar", "getNavigationBar"}) {
      int id = ReflectionHelpers.callInstanceMethod(ReflectionHelpers.callInstanceMethod(ui, bar), "getId");
      ReflectionHelpers.callInstanceMethod(session, "notifyInsetsChanges",
          ClassParameter.from(robolectric("SystemUi"), ui), ClassParameter.from(Integer.class, id));
    }
  }

  /**
   * The display's insets of these types, from the system bars this display has (a window placing itself in the rest:
   * Host.position), each bar counted while it shows, or always with ignoreVisibility. Only the status and navigation
   * bars: nothing else (a caption bar, the IME) has a frame here.
   */
  static android.graphics.Insets fitInsets(int types, boolean ignoreVisibility) {
    Object ui = systemUi();
    int l = 0, t = 0, r = 0, b = 0;
    for (Object bar : new Object[] {
        (types & WindowInsets.Type.statusBars()) != 0 ? ReflectionHelpers.callInstanceMethod(ui, "getStatusBar") : null,
        (types & WindowInsets.Type.navigationBars()) != 0 ? ReflectionHelpers.callInstanceMethod(ui, "getNavigationBar") : null}) {
      if (bar == null || !(ignoreVisibility || visible(bar))) continue;
      int size = ReflectionHelpers.callInstanceMethod(bar, "getSize");
      switch (String.valueOf((Object) ReflectionHelpers.callInstanceMethod(bar, "getSide"))) {
        case "LEFT" -> l = Math.max(l, size);
        case "RIGHT" -> r = Math.max(r, size);
        case "BOTTOM" -> b = Math.max(b, size);
        default -> t = Math.max(t, size);
      }
    }
    return android.graphics.Insets.of(l, t, r, b);
  }

  /** The display's insets state as the window manager has it: each bar at its side of the display, visible or not. */
  static void into(android.view.InsetsState state) {
    Object ui = systemUi();
    int[] d = SkinShape.display();
    int w = d[0], h = d[1];
    state.setDisplayFrame(new android.graphics.Rect(0, 0, w, h));
    for (int type : new int[] {WindowInsets.Type.statusBars(), WindowInsets.Type.navigationBars()}) {
      Object bar = ReflectionHelpers.callInstanceMethod(ui, type == WindowInsets.Type.statusBars() ? "getStatusBar" : "getNavigationBar");
      int size = ReflectionHelpers.callInstanceMethod(bar, "getSize");
      android.graphics.Rect frame = switch (String.valueOf((Object) ReflectionHelpers.callInstanceMethod(bar, "getSide"))) {
        case "LEFT" -> new android.graphics.Rect(0, 0, size, h);
        case "RIGHT" -> new android.graphics.Rect(w - size, 0, w, h);
        case "BOTTOM" -> new android.graphics.Rect(0, h - size, w, h);
        default -> new android.graphics.Rect(0, 0, w, size);
      };
      state.getOrCreateSource(android.view.InsetsSource.createId(null, 0, type), type).setFrame(frame).setVisible(visible(bar));
    }
  }

  /**
   * Whether an app that draws under the navigation bar gets a scrim behind it ({@code
   * Window.setNavigationBarContrastEnforced}, on by default): with buttons, not with gestures. SystemUI's NavigationBar
   * says so with a flag on the bar's insets, from {@code config_navBarNeedsScrim}, which the gesture navigation overlay
   * turns off; DecorView draws the scrim unless the flag is there. Robolectric's insets never have it.
   */
  static void scrim(android.view.InsetsState state) {
    if (android.os.Build.VERSION.SDK_INT < 34) return;  // no such flag
    // peek: also asked in a standby's warm-up, before the launch's --device is known
    int flag = navButtons(Device.peek()) ? 0 : android.view.InsetsSource.FLAG_SUPPRESS_SCRIM;
    for (int i = state.sourceSize() - 1; i >= 0; i--) {
      android.view.InsetsSource source = state.sourceAt(i);
      if (source.getType() == WindowInsets.Type.navigationBars()) source.setFlags(flag, android.view.InsetsSource.FLAG_SUPPRESS_SCRIM);
    }
  }

  // Robolectric keeps SystemUi package-private.
  private static Object systemUi() {
    return ReflectionHelpers.callStaticMethod(robolectric("SystemUi"), "systemUiForDefaultDisplay");
  }

  private static Object behavior(String name) {
    return ReflectionHelpers.getStaticField(robolectric("SystemUi"), name);
  }

  private static Object buttons;

  /**
   * Three-button navigation as a phone has it: 48 dp at the bottom, and on a phone turned sideways (smallest width
   * under 600 dp) at its right or left edge, 48 dp wide. Robolectric's THREE_BUTTON_NAVIGATION calls any display taller
   * than 600 dp large and gives a phone 56 dp (a tablet's taskbar). Robolectric keeps the interface's outer class
   * package-private, so this is a proxy of it.
   */
  private static Object buttonsBehavior() {
    if (buttons != null) return buttons;
    Class<?> type = robolectric("SystemUi$NavigationBarBehavior");
    buttons = java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, m, args) -> {
      switch (m.getName()) {
        case "calculateSide", "calculateSize" -> {
          android.view.DisplayInfo info = android.hardware.display.DisplayManagerGlobal.getInstance().getDisplayInfo((Integer) args[0]);
          float density = info.logicalDensityDpi / 160f;
          if (m.getName().equals("calculateSize")) return Math.round(48 * density);
          boolean phone = Math.min(info.logicalWidth, info.logicalHeight) / density < 600;
          String side = !phone || info.logicalWidth <= info.logicalHeight ? "BOTTOM" : info.rotation == android.view.Surface.ROTATION_270 ? "LEFT" : "RIGHT";
          return ReflectionHelpers.getStaticField(robolectric("SystemUi$SystemBar$Side"), side);
        }
        case "toString" -> {
          return "three-button navigation";
        }
        case "hashCode" -> {
          return System.identityHashCode(proxy);
        }
        case "equals" -> {
          return proxy == args[0];
        }
        default -> throw new UnsupportedOperationException(m.getName());
      }
    });
    return buttons;
  }

  private static boolean visible(Object bar) {
    return ReflectionHelpers.callInstanceMethod(bar, "isVisible");
  }

  private static void setVisible(Object bar, boolean v) {
    ReflectionHelpers.callInstanceMethod(bar, "setVisible", ClassParameter.from(boolean.class, v));
  }

  private static Class<?> robolectric(String name) {
    try {
      return Class.forName("org.robolectric.shadows." + name);
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }
}
