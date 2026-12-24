package dev.apksim;

import static org.robolectric.Shadows.shadowOf;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.UiAutomation;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.Display;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewRootImpl;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeoutException;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowDisplay;
import org.robolectric.shadows.ShadowInstrumentation;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowUiAutomation;
import org.robolectric.util.ReflectionHelpers;

/**
 * UiAutomation for UiAutomator (androidx.test.uiautomator) in an instrumented test run (Instrument). On a device it is
 * an accessibility service connection to the system; here there is no system, so the window tree comes from the
 * process's own windows. Each window's root node is linked to its view hierarchy with
 * {@link AccessibilityNodeInfo#setQueryFromAppProcessEnabled} (API 34), so getChild, getParent, refresh and
 * performAction go through the framework's own AccessibilityInteractionController to the views and virtual nodes
 * (Compose semantics, with testTagsAsResourceId as resource ids), exactly what a service would read. Robolectric's
 * ShadowUiAutomation keeps input injection (taps and gestures reach the windows); takeScreenshot answers with the
 * screen apksim shows in a running instance; rotation delivers a configuration change to the activities as a device
 * does, kept or recreated by their configChanges.
 *
 * Shell commands run apksim's adb shell in this process ({@link #executeShellCommand}).
 *
 * <p>Not here: an accessibility event stream (executeAndWaitForEvent runs the action, lets the UI settle and reports
 * the scrolls and window change it made, else times out) and global actions other than Back.
 *
 * <p>With `--uia engine` ({@link Uia}; test runs, off by default) the idle wait and the event wait are the engine's:
 * accessibility is on from a test's first call here, and the events the views send are the event stream.
 */
@Implements(UiAutomation.class)
public class ShadowSimUiAutomation extends ShadowUiAutomation {
  @org.robolectric.annotation.RealObject private UiAutomation real;
  private AccessibilityServiceInfo serviceInfo = new AccessibilityServiceInfo();
  /** Window ids for the roots, stable for as long as the root lives (UiAutomator compares them). */
  private static final java.util.Map<ViewRootImpl, Integer> WINDOW_IDS = new java.util.WeakHashMap<>();
  private static int nextWindowId = 1;
  /** The connection and window id of {@link #awayWindow}; no real window has it. */
  private static final int AWAY = Integer.MIN_VALUE;

  // --- Windows and nodes -------------------------------------------------------------------------------------------

  /** One window of this process, bottom to top. */
  private record Win(ViewRootImpl root, View view, WindowManager.LayoutParams params) {
    boolean focusable() {
      return (params.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0;
    }
  }

  /** Every shown window, bottom to top in the stack Host draws ({@link AccessibleWindows#stack}), covered ones included. */
  private static List<Win> allWindows() {
    List<Win> out = new ArrayList<>();
    for (View v : AccessibleWindows.stack()) {
      ViewRootImpl r = v.getViewRootImpl();
      if (r != null) out.add(new Win(r, v, (WindowManager.LayoutParams) v.getLayoutParams()));
    }
    return out;
  }

  /**
   * The windows accessibility reports, bottom to top: those a touch-modal or full-screen window above them covers are
   * left out, as on a device ({@link AccessibleWindows}).
   */
  private static List<Win> windows() {
    List<Win> all = allWindows();
    List<View> views = new ArrayList<>();
    List<WindowManager.LayoutParams> params = new ArrayList<>();
    for (Win w : all) {
      views.add(w.view);
      params.add(w.params);
    }
    boolean[] keep = AccessibleWindows.reported(views, params);
    List<Win> out = new ArrayList<>();
    for (int i = 0; i < all.size(); i++) if (keep[i]) out.add(all.get(i));
    return out;
  }

  /** The root views of the windows accessibility reports, bottom to top; main thread only. */
  static List<View> reportedViews() {
    List<View> out = new ArrayList<>();
    for (Win w : windows()) out.add(w.view);
    return out;
  }

  /** The root views of every shown window, covered ones included, bottom to top; main thread only. */
  static List<View> rootViews() {
    List<View> out = new ArrayList<>();
    for (Win w : allWindows()) out.add(w.view);
    return out;
  }

  private static int windowId(ViewRootImpl root) {
    synchronized (WINDOW_IDS) {
      return WINDOW_IDS.computeIfAbsent(root, r -> nextWindowId++);
    }
  }

  /** Gives the window its accessibility id unless it has one. */
  private static void giveWindowId(ViewRootImpl root) {
    Object attach = ReflectionHelpers.getField(root, "mAttachInfo");
    if (ReflectionHelpers.<Integer>getField(attach, "mAccessibilityWindowId") == AccessibilityWindowInfo.UNDEFINED_WINDOW_ID) {
      ReflectionHelpers.setField(attach, "mAccessibilityWindowId", windowId(root));
    }
  }

  /** The root node of a window, linked to its views so that the whole tree can be walked from it. */
  private static AccessibilityNodeInfo rootNode(Win w) {
    // The window's accessibility id, which the system gives each window it reports (here no one did): every node of
    // the window carries it, and a node's equals and hashCode include it. Without it every window's root node was
    // equal to every other's (the same root item id, window id undefined), and UiDevice, which collects the roots in a
    // set, kept only the active window's.
    giveWindowId(w.root);
    AccessibilityNodeInfo info = w.view.createAccessibilityNodeInfo();
    if (info == null) return null;
    info.setQueryFromAppProcessEnabled(w.view, true);
    return info;
  }

  @Implementation
  protected AccessibilityNodeInfo getRootInActiveWindow() {
    return onMain(() -> {
      Uia.connect(real);
      return activeRoot();
    });
  }

  /** The root node of the active window (the topmost focusable one), linked to its views; main thread only. */
  static AccessibilityNodeInfo activeRoot() {
    List<Win> all = windows();
    for (int i = all.size() - 1; i >= 0; i--) {
      if (all.get(i).focusable()) return rootNode(all.get(i));
    }
    AccessibilityNodeInfo away = away(AccessibilityNodeInfo.ROOT_NODE_ID);
    return away != null || all.isEmpty() ? away : rootNode(all.get(all.size() - 1));
  }

  /**
   * What stands for the home or lock screen while one is in front of the app, whose windows are not reported then: a
   * window of the launcher's (the system's) with a few lines that say so. A device has its launcher there; without it
   * a tool only says that it found nothing. An overlay window of a service stays above it. Null when neither is in
   * front, or a window that takes every touch covers it.
   */
  private static AccessibilityWindowInfo awayWindow() {
    String by = Host.hiddenBy();
    List<Win> above = windows();
    if (by == null || above.stream().anyMatch(w -> AccessibleWindows.touchModal(w.params))) return null;
    // Until a view's node has been linked, Robolectric's shadows answer for windows and nodes from lists of their own.
    ReflectionHelpers.setStaticField(org.robolectric.shadows.ShadowAccessibilityNodeInfo.class, "queryFromAppProcessWasEnabled", true);
    AccessibilityWindowInfo info = AccessibilityWindowInfo.obtain();
    info.setId(AWAY);
    info.setLayer(0);
    info.setDisplayId(Display.DEFAULT_DISPLAY);
    info.setType(by.equals("home") ? AccessibilityWindowInfo.TYPE_APPLICATION : AccessibilityWindowInfo.TYPE_SYSTEM);
    boolean active = above.stream().noneMatch(Win::focusable);
    info.setActive(active);
    info.setFocused(active);
    info.setTitle(by.equals("home") ? "Home screen" : "Lock screen");
    android.util.DisplayMetrics size = android.content.res.Resources.getSystem().getDisplayMetrics();
    info.setRegionInScreen(new android.graphics.Region(0, 0, size.widthPixels, size.heightPixels));
    info.setConnectionId(AWAY);
    return info;
  }

  /**
   * A node of that window, or null: its root, or the line whose number is the id's virtual part. Sealed, as what a
   * service receives is, or reading its parent or children throws (a window's root is let off that by its direct
   * connection). Those, the window and refresh() ask {@link ShadowSimInteractionClient}, so refresh() is false once
   * the app is back.
   */
  private static AccessibilityNodeInfo away(long id) {
    AccessibilityWindowInfo window = awayWindow();
    if (window == null) return null;
    String[] lines = {window.getTitle().toString(), "The app is in the background.", "Start its activity again, or `resume`, to come back."};
    boolean root = id == AccessibilityNodeInfo.ROOT_NODE_ID;
    int line = AccessibilityNodeInfo.getVirtualDescendantId(id);
    if (!root && (line < 0 || line >= lines.length)) return null;
    AccessibilityNodeInfo n = AccessibilityNodeInfo.obtain();
    n.setSourceNodeId(id, AWAY);
    n.setConnectionId(AWAY);
    n.setPackageName(window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION ? "com.android.launcher3" : "com.android.systemui");
    n.setClassName(root ? "android.widget.FrameLayout" : "android.widget.TextView");
    android.graphics.Rect at = new android.graphics.Rect();
    window.getBoundsInScreen(at);
    if (root) {
      android.util.LongArray children = new android.util.LongArray();
      for (int i = 0; i < lines.length; i++) children.add(AccessibilityNodeInfo.makeNodeId(AccessibilityNodeInfo.ROOT_ITEM_ID, i));
      ReflectionHelpers.setField(n, "mChildNodeIds", children);
    } else {
      ReflectionHelpers.setField(n, "mParentNodeId", AccessibilityNodeInfo.ROOT_NODE_ID);
      n.setText(lines[line]);
      at.set(at.left, at.height() * line / lines.length, at.right, at.height() * (line + 1) / lines.length);
    }
    n.setBoundsInScreen(at);
    n.setEnabled(true);
    n.setVisibleToUser(true);
    n.setSealed(true);
    return n;
  }

  @Implementation
  protected AccessibilityNodeInfo getRootInActiveWindow(int prefetchingStrategy) {
    return getRootInActiveWindow();
  }

  @Implementation
  protected List<AccessibilityWindowInfo> getWindows() {
    return onMain(() -> {
      Uia.connect(real);
      return windowInfos();
    });
  }

  /**
   * Every window accessibility reports (none a touch-modal or full-screen window covers), topmost first as the system
   * lists them, each one's root linked to its views, or the home or lock screen's; main thread.
   */
  static List<AccessibilityWindowInfo> windowInfos() {
    List<Win> all = windows();
    List<AccessibilityWindowInfo> out = new ArrayList<>();
    AccessibilityWindowInfo away = awayWindow();
    int active = -1;
    for (int i = all.size() - 1; i >= 0 && active < 0; i--) if (all.get(i).focusable()) active = i;
    // Topmost first, as the system lists them.
    for (int i = all.size() - 1; i >= 0; i--) {
      Win w = all.get(i);
      // The framework's own (hidden) setters: once nodes query the app process, Robolectric's shadow defers to
      // the real object. Its connection is the root's direct one, so getRoot() reads the window's views.
      AccessibilityWindowInfo info = AccessibilityWindowInfo.obtain();
      info.setId(windowId(w.root));
      info.setLayer(away == null ? i : i + 1);
      info.setDisplayId(Display.DEFAULT_DISPLAY);
      info.setType(w.params.type >= WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW
          ? AccessibilityWindowInfo.TYPE_SYSTEM : AccessibilityWindowInfo.TYPE_APPLICATION);
      info.setActive(i == active);
      info.setFocused(i == active);
      int[] at = Host.screenPosition(w.view);
      info.setRegionInScreen(new android.graphics.Region(at[0], at[1], at[0] + w.view.getWidth(), at[1] + w.view.getHeight()));
      info.setTitle(w.params.getTitle());
      rootNode(w);  // links the root's direct connection
      info.setConnectionId(w.root.getDirectAccessibilityConnectionId());
      out.add(info);
    }
    if (away != null) out.add(away);
    return out;
  }

  @Implementation
  protected SparseArray<List<AccessibilityWindowInfo>> getWindowsOnAllDisplays() {
    SparseArray<List<AccessibilityWindowInfo>> out = new SparseArray<>();
    out.put(Display.DEFAULT_DISPLAY, getWindows());
    return out;
  }

  @Implementation
  protected AccessibilityServiceInfo getServiceInfo() {
    return serviceInfo;
  }

  @Implementation
  protected void setServiceInfo(AccessibilityServiceInfo info) {
    serviceInfo = info;
  }

  @Implementation
  protected boolean clearCache() {
    return true;
  }

  @Implementation
  protected boolean clearCachedSubtree(AccessibilityNodeInfo node) {
    return true;
  }

  // --- Idle and events ---------------------------------------------------------------------------------------------

  /**
   * Lets the UI settle: runs what the main thread has due, then moves the simulated clock on frame by frame while
   * work is due within the quiet time (a frame, an animation step), so a test sees the screen a device would show
   * once it stopped changing. An endless animation stops it at the quiet time, as it would a device's wait.
   */
  @Implementation
  protected void waitForIdle(long idleTimeoutMillis, long globalTimeoutMillis) {
    if (!TestActivities.testRun()) {
      liveSettle(Math.min(idleTimeoutMillis, globalTimeoutMillis));
      return;
    }
    onMain(() -> {
      if (Uia.active()) {  // --uia engine: idle decided from the queue, the frames and the tree
        Uia.connect(real);
        Uia.waitForIdle(idleTimeoutMillis, globalTimeoutMillis);
      } else {
        settle(Math.min(idleTimeoutMillis, globalTimeoutMillis));
      }
      return null;
    });
  }

  /**
   * In a running instance (an instrumentation started over adb) the Host loop owns the clock, which follows real time:
   * waits, in real time, until the main thread has nothing due, or QUIET ms at most (an endless animation).
   */
  static void liveSettle(long quietMillis) {
    long end = System.nanoTime() + quietMillis * 1_000_000;
    do {
      try {
        Thread.sleep(16);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      boolean idle = onMain(() -> {
        ShadowLooper main = shadowOf(Looper.getMainLooper());
        long next = main.getNextScheduledTaskTime().toMillis();
        return next == 0 || next > SystemClock.uptimeMillis() + 32;
      });
      if (idle) return;
    } while (System.nanoTime() < end);
  }

  private static void settle(long quietMillis) {
    ShadowLooper main = shadowOf(Looper.getMainLooper());
    if (RealTimeClock.requested()) {
      // The clock follows real time, so an endless animation always has its next frame due and idle() never ends; on a
      // device the wait returns after its timeout. Run what comes due for at most the quiet time, in real time, and
      // stop early once nothing is scheduled within 50 ms. Not at the first moment nothing is due: a window just
      // shown has its first layout at the next vsync, a few ms on, and a query before it found an empty window
      // (UiAutomatorConformanceTest's first queries after a launch, with --realtime-clock).
      long until = System.nanoTime() + quietMillis * 1_000_000L;
      while (System.nanoTime() < until) {
        if (!main.isIdle()) {
          main.runOneTask();
          continue;
        }
        long next = main.getNextScheduledTaskTime().toMillis();
        if (next == 0 || next - SystemClock.uptimeMillis() > 50) return;  // the clock read moves it up to real time
        try {
          Thread.sleep(1);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
      return;
    }
    // Not main.idle() or idleFor(): with Robolectric's Choreographer unpaused, as in test runs, a frame asked for runs
    // at once, so an endless frame loop never leaves either. A Compose Popup has one (it polls where its anchor is on
    // screen with withInfiniteAnimationFrameNanos), and UiAutomator's every query waited for idle forever once one was
    // shown; a device's wait gives up after its timeout. So tasks run one at a time, what is due first, then the next
    // one scheduled within the quiet time (runOneTask moves the clock to it), and both the simulated and the real
    // quiet time are checked between tasks.
    long end = SystemClock.uptimeMillis() + quietMillis;
    long realEnd = System.nanoTime() + quietMillis * 1_000_000L;
    while (SystemClock.uptimeMillis() < end && System.nanoTime() < realEnd) {
      if (main.isIdle()) {
        long next = main.getNextScheduledTaskTime().toMillis();
        if (next == 0 || next > end) break;  // nothing scheduled within the quiet time
      }
      main.runOneTask();
    }
  }

  /**
   * Without an event stream: runs the action, lets the UI settle, and offers the filter the events the action would
   * have brought. First a TYPE_VIEW_SCROLLED for each view whose scroll state changed (filled by the view itself, as
   * its own event would be: scrollY and maxScrollY for a ScrollView, from, to and item count for an AdapterView or
   * RecyclerView), then those of a window change. UiAutomator's clickAndWait(newWindow / windowChanged) return once
   * the action is done, and its scroll, fling and scrollUntil learn whether the end was reached from the scroll
   * event (Until.scrollFinished). Without it each scroll looked like nothing happened, and scrollUntil gave up after
   * five (UiAutomatorConformanceTest). Compose's scrolling reports no such state through its view, so it still does.
   * A filter that wants anything else times out.
   */
  @Implementation
  protected AccessibilityEvent executeAndWaitForEvent(Runnable command, UiAutomation.AccessibilityEventFilter filter,
      long timeoutMillis) throws TimeoutException {
    java.util.Map<View, String> before = onMain(ShadowSimUiAutomation::scrollStates);
    if (Uia.active()) {
      // --uia engine: the events the views sent, as they come, until the filter takes one or the UI is idle. Then
      // the events below, which stand for what the system would send (a window change) or a view did not.
      Uia.connect(real);
      AccessibilityEvent sent = Uia.runAndAwait(command, filter, timeoutMillis);
      if (sent != null) return sent;
      AccessibilityEvent made = synthesized(before, filter);
      if (made != null) {
        Uia.Stats.waitsBySynthesized++;
        return made;
      }
      throw new TimeoutException("apksim: no accessibility event matched after the action, and the UI is idle");
    }
    command.run();
    if (TestActivities.testRun()) {
      onMain(() -> {
        settle(500);
        return null;
      });
    } else {
      liveSettle(500);
    }
    AccessibilityEvent made = synthesized(before, filter);
    if (made != null) return made;
    throw new TimeoutException("apksim: no accessibility events; nothing matched after the action");
  }

  /**
   * The events an action would have brought, made from what changed: a TYPE_VIEW_SCROLLED for each view whose scroll
   * state differs from {@code before}, then those of a window change. The first the filter accepts, or null.
   */
  private static AccessibilityEvent synthesized(java.util.Map<View, String> before,
      UiAutomation.AccessibilityEventFilter filter) {
    List<AccessibilityEvent> scrolled = onMain(() -> {
      List<AccessibilityEvent> out = new ArrayList<>();
      for (java.util.Map.Entry<View, String> e : before.entrySet()) {
        View v = e.getKey();
        if (v.isAttachedToWindow() && !scrollState(v).equals(e.getValue())) out.add(delivered(v, scrollEvent(v)));
      }
      return out;
    });
    for (AccessibilityEvent e : scrolled) {
      if (filter.accept(e)) return e;
    }
    for (int type : new int[] {AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
        AccessibilityEvent.TYPE_WINDOWS_CHANGED}) {
      AccessibilityEvent e = new AccessibilityEvent(type);
      e.setEventTime(SystemClock.uptimeMillis());
      if (filter.accept(e)) return e;
    }
    return null;
  }

  /**
   * An event a view sent itself ({@link Uia#onEvent}), as a service receives it: sealed, on its window's in-process
   * connection, getSource() the node it names. One whose window has no id (sent before its window registered) or is
   * gone is passed on as it is, with no source.
   */
  static AccessibilityEvent asDelivered(AccessibilityEvent e) {
    if (ReflectionHelpers.<Boolean>getField(e, "mSealed")) return e;  // offered to a filter before
    ViewRootImpl root = null;
    int windowId = e.getWindowId();
    synchronized (WINDOW_IDS) {
      for (java.util.Map.Entry<ViewRootImpl, Integer> w : WINDOW_IDS.entrySet()) {
        if (w.getValue() == windowId) root = w.getKey();
      }
    }
    if (root != null && root.getView() != null) {
      e.setConnectionId(root.getDirectAccessibilityConnectionId());
      e.setSealed(true);
      try {
        Shadow.<org.robolectric.shadows.ShadowAccessibilityRecord>extract(e).setSourceNode(e.getSource(0));
      } catch (RuntimeException gone) {
        // the view it names has left the window since
      }
    } else {
      e.setSealed(true);
    }
    return e;
  }

  /** Each shown view of the reported windows that can scroll, with its scroll event's fields. Main thread. */
  private static java.util.Map<View, String> scrollStates() {
    java.util.Map<View, String> out = new java.util.LinkedHashMap<>();
    for (Win w : windows()) addScrollables(w.view(), out);
    return out;
  }

  private static void addScrollables(View v, java.util.Map<View, String> out) {
    if (v.getVisibility() != View.VISIBLE) return;
    if (v.canScrollVertically(1) || v.canScrollVertically(-1) || v.canScrollHorizontally(1) || v.canScrollHorizontally(-1)) {
      out.put(v, scrollState(v));
    }
    if (v instanceof android.view.ViewGroup g) {
      for (int i = 0; i < g.getChildCount(); i++) addScrollables(g.getChildAt(i), out);
    }
  }

  /** The TYPE_VIEW_SCROLLED event the view would send now, as View.sendAccessibilityEvent fills it. */
  private static AccessibilityEvent scrollEvent(View v) {
    AccessibilityEvent e = new AccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED);
    v.onInitializeAccessibilityEvent(e);
    e.setEventTime(SystemClock.uptimeMillis());
    return e;
  }

  /**
   * The event as an accessibility service receives it: its source the view (View's own onInitializeAccessibilityEvent
   * sets it, with the window's id, which the window gets here if no query gave it one yet), sealed, on the window's
   * in-process connection, and getSource() that view's node. Before, getSource() was null, so a filter that reads it
   * matched nothing and the wait timed out (UiAutomatorConformanceTest.aScrollEventsSourceIsTheScrolledView).
   */
  private static AccessibilityEvent delivered(View v, AccessibilityEvent e) {
    ViewRootImpl root = v.getViewRootImpl();
    if (root == null) return e;
    giveWindowId(root);
    e.setSource(v);
    e.setConnectionId(root.getDirectAccessibilityConnectionId());
    e.setSealed(true);
    // Robolectric's AccessibilityRecord shadow answers getSource() only with a node given to it (setSourceNode),
    // never through the connection: the node the source fields name, looked up as a service's getSource() would.
    Shadow.<org.robolectric.shadows.ShadowAccessibilityRecord>extract(e).setSourceNode(e.getSource(0));
    return e;
  }

  /**
   * What tells a scroll happened: the event's fields, and the first child's position, since a list (RecyclerView,
   * ListView) moves its children, not its own scroll, and a scroll within one tall item changes no index. A device
   * sends the event for any movement, so UiAutomator then hears "not at the end yet".
   */
  private static String scrollState(View v) {
    AccessibilityEvent e = scrollEvent(v);
    String child = v instanceof android.view.ViewGroup g && g.getChildCount() > 0
        ? g.getChildAt(0).getLeft() + "," + g.getChildAt(0).getTop() + "," + g.getChildAt(0).hashCode() : "-";
    return e.getScrollX() + "," + e.getScrollY() + "," + e.getFromIndex() + "," + e.getToIndex() + "," + e.getItemCount()
        + "," + child;
  }

  @Implementation
  protected boolean performGlobalAction(int action) {
    if (action != AccessibilityService.GLOBAL_ACTION_BACK) {
      System.err.println("[apksim] UiAutomation.performGlobalAction(" + action + ") is not supported");
      return false;
    }
    if (!TestActivities.testRun()) return live(true, "back");
    long now = SystemClock.uptimeMillis();
    injectInputEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0));
    injectInputEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0));
    return true;
  }

  /**
   * A shell command, as the shell user would run it on a device: apksim's adb shell ({@link AdbShell}: getprop,
   * settings, logcat -c/-d, touch, ls, am, pm, ...) run in this process. It runs to the end before this returns, and
   * the descriptor reads what it printed: on a device the shell is another process and the test reads its output as
   * it comes, but here the test is usually on the main thread, which most commands need.
   */
  @Implementation
  protected ParcelFileDescriptor executeShellCommand(String command) {
    return output(AdbShell.runInProcess(command));
  }

  /** {@link #executeShellCommand} with a standard input, which nothing here reads: [output, input]. */
  @Implementation(minSdk = 31)
  protected ParcelFileDescriptor[] executeShellCommandRw(String command) {
    return new ParcelFileDescriptor[] {executeShellCommand(command), sink()};
  }

  /** {@link #executeShellCommandRw} with standard error, which the shell writes into its output: [out, in, err]. */
  @Implementation(minSdk = 31)
  protected ParcelFileDescriptor[] executeShellCommandRwe(String command) {
    return new ParcelFileDescriptor[] {executeShellCommand(command), sink(), output(new byte[0])};
  }

  /**
   * A running instance answers with the screen apksim shows. Robolectric's own screenshot composes the windows itself:
   * it draws the dialog of a stopped activity (apksim hides it), leaves out the dim behind a dialog, and its redraw
   * clears the dirty flag so apksim can skip a frame it owed. A test run has no Host and keeps Robolectric's.
   * Taken on the main thread, as every other call here is: Maestro's driver asks on a gRPC thread, and Robolectric
   * reads the started activities through the activity monitor, which refuses to be asked off it.
   */
  @Implementation
  @Override
  protected Bitmap takeScreenshot() throws Exception {
    return onMain(() -> {
      Bitmap shown = TestActivities.testRun() ? null : Host.runningScreen();
      return shown != null ? shown : super.takeScreenshot();
    });
  }

  /** Robolectric grants here without going through {@code shadowOf(app)}; telephony flags follow the grant (issue 955). */
  @Implementation
  @Override
  protected void grantRuntimePermission(String packageName, String permission) {
    super.grantRuntimePermission(packageName, permission);
    PermissionGuards.syncTelephony(permission);
  }

  /**
   * Robolectric leaves revoke to the real method, which does not update its granted set. A device revokes; so does
   * this, and the telephony flags follow (issue 955).
   */
  @Implementation
  protected void revokeRuntimePermission(String packageName, String permission) {
    org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(permission);
    SystemFeatures.permissionLost();
  }

  private static ParcelFileDescriptor output(byte[] bytes) {
    try {
      File f = File.createTempFile("uiautomation", ".out");  // java.io.tmpdir: this instance's scratch
      java.nio.file.Files.write(f.toPath(), bytes);
      ParcelFileDescriptor pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
      f.delete();  // the descriptor keeps it readable
      return pfd;
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static ParcelFileDescriptor sink() {
    try {
      return ParcelFileDescriptor.open(new File("/dev/null"), ParcelFileDescriptor.MODE_WRITE_ONLY);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  // --- Input in a running instance -------------------------------------------------------------------------------

  /**
   * In a running instance, injected events go through the Host's input queue, as the window's and `adb shell input`'s
   * do, so they reach the window the Host would pick and pass its gesture tracking. One finger: the Host's second contact
   * (`touch second-down`) stays where it went down, and two injected fingers move. Keys on their down.
   */
  @Implementation
  @Override
  protected boolean injectInputEvent(android.view.InputEvent event, boolean sync) {
    // --uia engine: a test's first use of UiAutomation turns accessibility on, as on a device
    if (TestActivities.testRun() || Looper.myLooper() == Looper.getMainLooper()) Uia.connect(real);
    return deliver(event, sync);
  }

  /**
   * An event as a device's input system delivers it to the app's windows: UiAutomation.injectInputEvent, and
   * Instrumentation.send*Sync (TestActivities.ShadowSimInstrumentation), which on a device inject through the input
   * manager and do not connect UiAutomation. Keys and trackball moves go to the focused window, touches to the window
   * under them. Returns once the window has handled it.
   */
  static boolean deliver(android.view.InputEvent event, boolean sync) {
    if (event instanceof android.view.MotionEvent m
        && m.isFromSource(android.view.InputDevice.SOURCE_CLASS_TRACKBALL)) {
      // ViewRootImpl gives a trackball move to the focused window's views; Robolectric (and the Host's queue) would
      // take it for a touch. Not turned into D-pad keys when no view takes it, as ViewRootImpl's synthetic stage does.
      return onMainPosted(() -> {
        View root = keyWindow();
        return root != null && root.dispatchTrackballEvent(m);
      });
    }
    // On the main thread (an instrumentation's onCreate, runOnMainSync) the Host loop that would take the event is
    // this thread, so the queue would never be served: dispatch directly, as in test runs.
    if (TestActivities.testRun() || Looper.myLooper() == Looper.getMainLooper()) {
      return onMainPosted(() -> {
        // Touch mode switches before the window gets the event, as on a device (TouchMode.atWindow). The root views
        // that dispatch it switch too (a DecorView's, a PopupWindow's); this also covers windows apksim has no shadow
        // for (a Compose Popup's), and for keys the window a device's input dispatcher gives them to.
        View focused = event instanceof KeyEvent ? keyWindow() : null;
        if (TouchMode.atWindow(focused, event)) return true;
        // Robolectric gives a key to the topmost focusable window even when it is hidden (Dialog.hide).
        if (focused != null) {
          focused.dispatchKeyEvent((KeyEvent) event);
          return true;  // as Robolectric's: injected, whether or not a view took it
        }
        return ShadowUiAutomation.injectInputEvent(event);  // what Robolectric's instance method does
      });
    }
    if (event instanceof android.view.MotionEvent m) {
      int masked = m.getActionMasked();
      String action = masked == android.view.MotionEvent.ACTION_DOWN ? "down"
          : masked == android.view.MotionEvent.ACTION_MOVE ? "move"
          : masked == android.view.MotionEvent.ACTION_UP ? "up"
          : masked == android.view.MotionEvent.ACTION_CANCEL ? "cancel" : null;
      if (action == null) return dropped(event, undelivered(masked));
      return live(sync, "touch", action, String.valueOf(m.getRawX()), String.valueOf(m.getRawY()));
    }
    if (event instanceof KeyEvent k) {
      // The Host's key command makes a whole press and release, so the down carries it and the up is done.
      if (k.getAction() == KeyEvent.ACTION_UP) return true;
      if (k.getAction() != KeyEvent.ACTION_DOWN) return dropped(event, "neither a press nor a release");
      if (k.getKeyCode() == KeyEvent.KEYCODE_BACK && k.getMetaState() == 0) return live(sync, "back");
      // HOME leaves the app (as `adb shell input keyevent HOME` does); the app never sees the key on a device.
      if (k.getKeyCode() == KeyEvent.KEYCODE_HOME) return live(sync, "home");
      String name = KeyEvent.keyCodeToString(k.getKeyCode());
      if (!name.startsWith("KEYCODE_")) return dropped(event, "no key has code " + k.getKeyCode());  // by its number a digit's name would do
      List<String> c = new ArrayList<>(List.of("key", name.substring("KEYCODE_".length())));
      // A press with only the left or right key's bit (Maestro's "!" is 1 with META_SHIFT_LEFT_ON) has the modifier too:
      // the key map reads the state normalized, KeyEvent.isShiftPressed does not.
      int meta = KeyEvent.normalizeMetaState(k.getMetaState());
      if ((meta & KeyEvent.META_CTRL_ON) != 0) c.add("ctrl");
      if ((meta & KeyEvent.META_SHIFT_ON) != 0) c.add("shift");
      if ((meta & KeyEvent.META_ALT_ON) != 0) c.add("alt");
      if ((meta & KeyEvent.META_META_ON) != 0) c.add("meta");
      if ((meta & KeyEvent.META_NUM_LOCK_ON) != 0) c.add("numlock");
      if ((meta & KeyEvent.META_CAPS_LOCK_ON) != 0) c.add("capslock");
      return live(sync, c.toArray(new String[0])) || dropped(event, "the Host refused the key");
    }
    return dropped(event, "neither touch nor key");
  }

  /**
   * The hidden overload (API 31) behind the public one, which tools call by reflection to skip the wait for window
   * animations (Maestro 2.13; issue 1129). Without it the event went to a UiAutomationConnection that answers false.
   * There is no such wait here, so both do the same.
   */
  @Implementation(minSdk = 31)
  protected boolean injectInputEvent(android.view.InputEvent event, boolean sync, boolean waitForAnimations) {
    return injectInputEvent(event, sync);
  }

  /** Why a motion event other than one finger's touch is not delivered. A reason each: dropped() says each once. */
  private static String undelivered(int action) {
    if (action == android.view.MotionEvent.ACTION_POINTER_DOWN || action == android.view.MotionEvent.ACTION_POINTER_UP) return "a second finger: only the first is";
    if (action == android.view.MotionEvent.ACTION_HOVER_ENTER || action == android.view.MotionEvent.ACTION_HOVER_MOVE
        || action == android.view.MotionEvent.ACTION_HOVER_EXIT) return "hover";
    if (action == android.view.MotionEvent.ACTION_SCROLL) return "scroll";
    if (action == android.view.MotionEvent.ACTION_BUTTON_PRESS || action == android.view.MotionEvent.ACTION_BUTTON_RELEASE) return "a mouse button";
    return "not a touch";
  }

  /**
   * An event the app does not get: false, as injection fails on a device, and said once a reason (tools ignore it). A
   * key is told without its name: it may be a password's (CommandLog). Not the event's toString(): it asks natives that
   * have no shadow (nativeGetId, nativeGetDisplayId).
   */
  private static boolean dropped(android.view.InputEvent event, String why) {
    if (DROPPED.add(why)) {
      System.err.println("[apksim] UiAutomation.injectInputEvent: not delivered (" + why + ")" + (event instanceof android.view.MotionEvent m ? ": " + android.view.MotionEvent.actionToString(m.getAction()) : ""));
    }
    return false;
  }

  private static final java.util.Set<String> DROPPED = java.util.concurrent.ConcurrentHashMap.newKeySet();

  /**
   * The window a key or trackball move goes to ({@link Host#keyTarget}), null for none; main thread. A
   * window just added (a dialog shown right before the key) has no size until its first traversal, so keyTarget passes
   * over it to the one below. On a device the main thread runs that traversal before it gets the key, so from the test
   * body it runs here first, and with it the window focus change show() posted: one that came between a key's down and
   * up would lose the press.
   */
  private static View keyWindow() {
    if (windowPending() && TestActivities.onInstrumentationThread()) TestActivities.runInputWork();
    return Host.keyTarget(Host.rootViews());
  }

  /** Whether a window that is shown has not had its first traversal, which attaches its views and gives it a size. */
  private static boolean windowPending() {
    for (View r : Host.rootViews()) {
      if (r.getVisibility() == View.VISIBLE && !r.isAttachedToWindow()) return true;
    }
    return false;
  }

  /** Queues input with the Host and, when SYNC, waits until the Host has dispatched it, as a device's injection does. */
  private static boolean live(boolean sync, String... command) {
    try {
      String r = AdbShell.control(command);
      if (r != null && (r.startsWith("error") || r.startsWith("unknown"))) return false;
      long end = System.nanoTime() + 5_000_000_000L;
      while (sync && System.nanoTime() < end && Boolean.TRUE.equals(onMain(Host::inputQueued))) Thread.sleep(4);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  // --- Rotation ----------------------------------------------------------------------------------------------------

  /**
   * UiDevice.setOrientation*: turns the display (width and height swap, the qualifiers say land or port) and delivers
   * the configuration change to every activity, which handles it or is recreated, as on a device.
   */
  @Implementation
  @Override
  protected boolean setRotation(int rotation) {
    if (rotation == UiAutomation.ROTATION_FREEZE_CURRENT || rotation == UiAutomation.ROTATION_UNFREEZE) return true;
    if (rotation < 0 || rotation > 3) return false;
    if (!TestActivities.testRun()) {
      // A running instance: the Host's device controls turn the display, so the window and renderer follow.
      if (Looper.myLooper() == Looper.getMainLooper()) return false;  // would wait on this thread's own loop
      return live(true, "rotate", rotation % 2 == 0 ? "portrait" : "landscape");
    }
    return onMain(() -> {
      Context app = RuntimeEnvironment.getApplication();
      Display display = ShadowDisplay.getDefaultDisplay();
      int from = display.getRotation();
      if (from == rotation) return true;
      Configuration before = new Configuration(app.getResources().getConfiguration());
      android.util.DisplayMetrics m = app.getResources().getDisplayMetrics();
      int w = m.widthPixels;
      int h = m.heightPixels;
      if ((from + rotation) % 2 == 1) {
        int t = w;
        w = h;
        h = t;
      }
      float d = m.density;
      // The stack before the change, hidden activities (stopped below the top) included: the controller stays, its
      // activity is replaced when it is recreated.
      java.util.Map<ActivityController<?>, Activity> was = new java.util.LinkedHashMap<>();
      java.util.Map<ActivityController<?>, Integer> states = new java.util.IdentityHashMap<>();
      java.util.Set<ActivityController<?>> shown = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
      for (Activity a : activities()) {
        ActivityController<?> c = ReflectionHelpers.getField(Shadow.extract(a), "controller");
        if (c == null) continue;
        was.put(c, a);
        states.put(c, Host.state(a));
        View decor = a.getWindow().peekDecorView();
        if (decor != null && decor.getVisibility() == View.VISIBLE) shown.add(c);
      }
      // Robolectric's instrumentation recreates the activities ActivityScenario launched here, itself.
      RuntimeEnvironment.setQualifiers("+w" + Math.round(w / d) + "dp-h" + Math.round(h / d) + "dp-" + (w > h ? "land" : "port"));
      shadowOf(display).setRotation(rotation);
      Configuration config = new Configuration(app.getResources().getConfiguration());
      int changed = before.diff(config);
      if (changed != 0) {
        for (java.util.Map.Entry<ActivityController<?>, Activity> e : was.entrySet()) {
          ActivityController<?> c = e.getKey();
          if (c.get() == e.getValue()) c.configurationChange(config, app.getResources().getDisplayMetrics(), changed);
        }
        // Recreating left each activity resumed (whatever it was: a stopped or paused one too), with its window
        // detached (Robolectric's recreate) or added after the others. Each gets its state and window back, and the
        // windows their order (TestActivities reads the stack from it) and focus.
        List<Activity> order = new ArrayList<>();
        for (ActivityController<?> c : was.keySet()) {
          Host.moveTo(c, states.get(c));
          View decor = c.get().getWindow().peekDecorView();
          if (decor == null || decor.getViewRootImpl() == null) c.visible();
          Host.setWindowVisible(c.get(), shown.contains(c));
          order.add(c.get());
        }
        Host.windowsInOrder(order);
      }
      if (Uia.active()) Uia.idle(100, 100, null); else settle(100);
      return true;
    });
  }

  /** The activities that have a window, bottom to top, hidden ones (stopped below the top) included. */
  private static List<Activity> activities() {
    return TestActivities.withWindows();
  }

  // ------------------------------------------------------------------------------------------------------------------

  /**
   * As {@link #onMain}, but from another thread of a test run the work is posted to the main looper, which the test
   * body runs while it waits for that thread (a latch, a sleep), and this waits for it. onMain's runOnMainSyncNoIdle
   * runs it on the calling thread in a test run's looper mode, where window lookups that must be on the main thread
   * (ActivityLifecycleMonitor's) threw: input a test sent from its own thread (Instrumentation.sendKeyDownUpSync).
   *
   * <p>A body that waits for that thread with a call that does not run the main queue (Thread.join, Future.get) would
   * hold both for good, where a device's main thread is free. So after 30 s (a device's own limit for injected input;
   * -Dapksim.inputTimeout=MS) this throws, naming what the main thread waits in. Only when the work has not started
   * and the main thread is in a wait with no end of its own: a handler that takes long, a busy main thread and a wait
   * with a timeout are waited for.
   */
  private static <T> T onMainPosted(Callable<T> work) {
    if (Looper.myLooper() == Looper.getMainLooper() || !TestActivities.testRun()) return onMain(work);
    // Taken by whoever comes first: the main thread starting the work, or this one giving up on it.
    java.util.concurrent.atomic.AtomicBoolean taken = new java.util.concurrent.atomic.AtomicBoolean();
    java.util.concurrent.FutureTask<T> task =
        new java.util.concurrent.FutureTask<>(() -> taken.compareAndSet(false, true) ? work.call() : null);
    new android.os.Handler(Looper.getMainLooper()).post(task);
    long limit = Math.max(1, Long.getLong("apksim.inputTimeout", 30_000));
    try {
      while (true) {
        try {
          return task.get(limit, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
          Thread main = Looper.getMainLooper().getThread();
          Thread.State state = main.getState();
          StackTraceElement[] at = main.getStackTrace();
          if (state != Thread.State.WAITING && state != Thread.State.BLOCKED) continue;
          if (!taken.compareAndSet(false, true)) continue;  // started: its handler may take as long as it needs
          Throwable where = new Throwable("the main thread (" + state + ")");
          where.setStackTrace(at);
          throw new IllegalStateException("Input from " + Thread.currentThread() + " was not delivered in " + limit
              + " ms: the main thread, which also runs the test body here, is blocked in "
              + (at.length == 0 ? "an unknown call" : at[0]) + ". Wait for this thread with CountDownLatch.await, "
              + "which lets the main thread go on, not with Thread.join or Future.get.", where);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (java.util.concurrent.ExecutionException e) {
      if (e.getCause() instanceof RuntimeException r) throw r;
      if (e.getCause() instanceof Error r) throw r;
      throw new IllegalStateException(e.getCause());
    }
  }

  /** Runs on the main thread: the test's own thread here (Instrument), or posted there from another one. */
  private static <T> T onMain(Callable<T> work) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      try {
        return work.call();
      } catch (RuntimeException e) {
        throw e;
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
    if (!TestActivities.testRun()) {
      // A running instance: the Host loop runs the main looper's messages.
      try {
        return AdbShell.onMain(work);
      } catch (RuntimeException e) {
        throw e;
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
    Object[] result = new Object[1];
    RuntimeException[] failed = new RuntimeException[1];
    ShadowInstrumentation.runOnMainSyncNoIdle(() -> {
      try {
        result[0] = work.call();
      } catch (RuntimeException e) {
        failed[0] = e;
      } catch (Exception e) {
        failed[0] = new IllegalStateException(e);
      }
    });
    if (failed[0] != null) throw failed[0];
    @SuppressWarnings("unchecked") T t = (T) result[0];
    return t;
  }

  /**
   * A window's direct connection prefetches nothing, whatever a read asks for: DirectAccessibilityConnection passes
   * flags of its own on (384), so the window answers with the one node. With FLAG_PREFETCH_UNINTERRUPTIBLE the client
   * takes the node out of the list of prefetched ones instead, which nothing fills here: getChild and getParent answered
   * null, and a tool that asks for it (depth first, uninterruptible) saw the root node alone. So a read over such a
   * connection, which is one without a cache, goes without that flag. The others stay: the client throws for two
   * descendant strategies at once.
   */
  @Implements(value = android.view.accessibility.AccessibilityInteractionClient.class, isInAndroidSdk = false)
  public static class ShadowSimInteractionClient extends org.robolectric.shadows.ShadowBinder {
    @org.robolectric.annotation.RealObject private android.view.accessibility.AccessibilityInteractionClient real;

    @Implementation(minSdk = 33)
    protected AccessibilityNodeInfo findAccessibilityNodeInfoByAccessibilityId(int connectionId, int windowId, long nodeId,
        boolean bypassCache, int prefetchFlags, android.os.Bundle arguments) {
      if (connectionId == AWAY) return onMain(() -> away(nodeId));
      if (android.view.accessibility.AccessibilityInteractionClient.getCache(connectionId) == null) {
        prefetchFlags &= ~AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE;
      }
      return org.robolectric.util.reflector.Reflector.reflector(ClientReflector.class, real)
          .findAccessibilityNodeInfoByAccessibilityId(connectionId, windowId, nodeId, bypassCache, prefetchFlags, arguments);
    }

    @Implementation(minSdk = 33)
    protected AccessibilityWindowInfo getWindow(int connectionId, int windowId, boolean bypassCache) {
      if (connectionId == AWAY) return onMain(ShadowSimUiAutomation::awayWindow);
      return org.robolectric.util.reflector.Reflector.reflector(ClientReflector.class, real)
          .getWindow(connectionId, windowId, bypassCache);
    }
  }

  @org.robolectric.util.reflector.ForType(android.view.accessibility.AccessibilityInteractionClient.class)
  interface ClientReflector {
    @org.robolectric.util.reflector.Direct
    AccessibilityNodeInfo findAccessibilityNodeInfoByAccessibilityId(int connectionId, int windowId, long nodeId,
        boolean bypassCache, int prefetchFlags, android.os.Bundle arguments);

    @org.robolectric.util.reflector.Direct
    AccessibilityWindowInfo getWindow(int connectionId, int windowId, boolean bypassCache);
  }

  /**
   * The transform from a window to the screen, as the accessibility service hands it to a window's direct connection:
   * AccessibilityInteractionController takes the window's position (AttachInfo's mWindowLeft/mWindowTop) off each node's
   * boundsInScreen and applies this matrix, which on a device moves it back by the window's frame. Robolectric's is the
   * identity, so every node of a window not at 0,0 (a centred dialog) reported bounds inside its window, and
   * UiAutomator clicked there.
   */
  @Implements(android.view.accessibility.AccessibilityManager.class)
  public static class ShadowSimAccessibilityManager extends org.robolectric.shadows.ShadowAccessibilityManager {
    /** An event a view sends while accessibility is on: also to the UiAutomator engine, when it listens. */
    @Implementation
    @Override
    protected void sendAccessibilityEvent(AccessibilityEvent event) {
      if (TestActivities.testRun()) super.sendAccessibilityEvent(event);  // keeps every event for a test to read
      Uia.onEvent(event);
      ScreenReader.onEvent(event);
      Inspect.bump();  // a view's own tree changes without a frame of its window
    }

    /**
     * A window registering with accessibility (ViewRootImpl, once it is on): the id the system would give it, the one
     * its nodes carry here. Robolectric's stand-in service answered 0 for every window, and two windows' root nodes
     * were then equal (see rootNode).
     */
    @Implementation
    protected int addAccessibilityInteractionConnection(android.view.IWindow windowToken, android.os.IBinder leashToken,
        String packageName, android.view.accessibility.IAccessibilityInteractionConnection connection) {
      try {
        java.lang.ref.WeakReference<ViewRootImpl> ref = ReflectionHelpers.getField(connection, "mViewRootImpl");
        ViewRootImpl root = ref == null ? null : ref.get();
        if (root != null) return windowId(root);
      } catch (RuntimeException e) {
        // not a view root's connection
      }
      return AccessibilityWindowInfo.UNDEFINED_WINDOW_ID;
    }

    @Implementation(minSdk = 33)
    @Override
    protected Object getWindowTransformationSpec(int windowId) {
      Object spec = super.getWindowTransformationSpec(windowId);
      ViewRootImpl root = null;
      synchronized (WINDOW_IDS) {
        for (java.util.Map.Entry<ViewRootImpl, Integer> e : WINDOW_IDS.entrySet()) {
          if (e.getValue() == windowId) root = e.getKey();
        }
      }
      if (root == null) return spec;
      Object attach = ReflectionHelpers.getField(root, "mAttachInfo");
      if (attach == null) return spec;
      int left = ReflectionHelpers.<Integer>getField(attach, "mWindowLeft");
      int top = ReflectionHelpers.<Integer>getField(attach, "mWindowTop");
      if (left == 0 && top == 0) return spec;
      android.graphics.Matrix m = new android.graphics.Matrix();
      m.setTranslate(left, top);
      float[] values = new float[9];
      m.getValues(values);
      ReflectionHelpers.setField(spec, "transformationMatrix", values);
      return spec;
    }
  }
}
