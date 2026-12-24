package dev.apksim;

import android.graphics.RecordingCanvas;
import android.graphics.Rect;
import android.graphics.RenderNode;
import android.view.View;
import android.view.ViewRootImpl;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowViewRootImpl;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * In a test run each window draw draws the window's views, as a device's does after every traversal that asks for
 * one. Robolectric's draw has no surface and draws nothing, so between screenshots views were never drawn: their
 * View.computeScroll never ran, so a Scroller-driven move (a DrawerLayout opening, ScrollView.smoothScrollTo) stood
 * still until a screenshot drew the window, and a view not drawn since its last invalidate drops the next one as
 * already pending. The views draw into a display list that is then thrown away: recording only, nothing rasterized.
 *
 * <p>In a running instance the window's display lists are recorded there too, for Host's frame ({@link
 * Host#recordIfRunning}), and a window's frame starts where Host shows the window ({@link #setFrame}). A window's own
 * touch-mode switch is the display's ({@link #ensureTouchMode}).
 */
@Implements(value = ViewRootImpl.class, isInAndroidSdk = false)
public class ShadowSimViewRootImpl extends ShadowViewRootImpl {
  private RenderNode node;
  /** Window draws under way on the main thread (nested ones too): {@link TestRecorder} never captures inside one. */
  static int drawing;

  @Implementation(minSdk = 34)
  @Override
  protected boolean draw(boolean fullRedrawNeeded, Object activeSyncGroup, boolean syncBuffer) {
    boolean drew;
    drawing++;
    try {
      drew = super.draw(fullRedrawNeeded, activeSyncGroup, syncBuffer);
      if (TestActivities.testRun()) record();
      else Host.recordIfRunning(realObject.getView());
    } finally {
      drawing--;
    }
    // --record: a frame of the test's movie when one is due, taken from a message posted now, once this draw (and
    // the traversal, and any draw this one is nested in) has returned (issue 144).
    if (TestActivities.testRun()) TestRecorder.onDraw();
    return drew;
  }

  /**
   * ViewRootImpl tells its renderer's thread of every traversal it schedules, so that the thread's own animations go on
   * while the main thread is busy. That renderer draws nothing here: a window has no surface, and the frame is
   * {@link HwRenderer}'s. Waking its thread was a system call in every frame of every animation, for nothing.
   */
  @Implementation
  protected void notifyRendererOfFramePending() {}

  /**
   * Called by View.cleanupDraw alone, once it has discarded the display list of a view that is detached or hidden: a
   * recording of the window that no frame has shown yet refers to it ({@link Host#displayListLost}).
   */
  @Implementation
  protected void cancelInvalidate(View view) {
    org.robolectric.shadow.api.Shadow.directlyOn(realObject, ViewRootImpl.class, "cancelInvalidate",
        ClassParameter.from(View.class, view));
    if (!TestActivities.testRun()) Host.displayListLost(realObject.getView());
  }

  /**
   * In a running instance, the frame a relayout (or a resize) gives the window is moved to where Host shows it, so
   * that AttachInfo's window position, which ViewRootImpl copies from it, and with it getLocationOnScreen and
   * accessibility's boundsInScreen, are the screen's from the traversal on: Robolectric's window session places a window
   * that is not full-screen (a centred dialog) inside the bars' insets, not where the window manager would (with
   * useRequestedSize off, at lp.x/lp.y with the display's size). A Compose dialog relayouts on every
   * traversal and Compose caches the window's position it reads then, so moving it only afterwards
   * ({@link Host#syncWindowPositions}) left its nodes at the top left. Insets are worked out from the frame as
   * Robolectric gave it, as before.
   */
  @Implementation(minSdk = 37)
  protected void setFrame(Rect frame) {
    org.robolectric.shadow.api.Shadow.directlyOn(realObject, ViewRootImpl.class, "setFrame",
        ClassParameter.from(Rect.class, frame));
    View view = realObject.getView();
    if (view == null || TestActivities.testRun()) return;
    // Measured already: a relayout comes after the traversal's measure, before its layout.
    int[] at = Host.screenPositionIfRunning(view, view.getMeasuredWidth(), view.getMeasuredHeight());
    if (at == null) return;
    Rect winFrame = ReflectionHelpers.getField(realObject, "mWinFrame");
    winFrame.offsetTo(at[0], at[1]);
  }

  /**
   * Whether the window can be drawn into: only with a valid surface, which is what Android 16 asked. Android 17 asks
   * mRenderTargetIsValid instead and sets it after every relayout, but a window here has no surface (real draw
   * traversals are off, scripts/relocate-libs.java): its renderer was then enabled again in every draw, which asked
   * for another traversal, without end.
   */
  @Implementation(minSdk = 37)
  protected void updateRenderTargetIfNeeded() {
    org.robolectric.shadow.api.Shadow.directlyOn(realObject, ViewRootImpl.class, "updateRenderTargetIfNeeded");
    android.view.Surface surface = ReflectionHelpers.getField(realObject, "mSurface");
    if (!surface.isValid()) ReflectionHelpers.setField(realObject, "mRenderTargetIsValid", false);
  }

  /**
   * A window going away, or stopping (which discards its views' display lists): a test movie or the viewer takes the
   * frame it still owes from the window's last draw first.
   */
  @Implementation
  protected void setWindowStopped(boolean stopped) {
    if (stopped && TestActivities.testRun()) TestRecorder.windowGoing();
    org.robolectric.shadow.api.Shadow.directlyOn(realObject, ViewRootImpl.class, "setWindowStopped",
        ClassParameter.from(boolean.class, stopped));
  }

  /**
   * The window switching touch mode by itself (a touch or key through its input stages, View.requestFocusFromTouch,
   * Compose's requestInputMode(Keyboard)). ViewRootImpl tells the window manager, whose mode is the display's; the
   * stand-in Robolectric gives it drops that, so a dialog opened after the app left touch mode started in it again.
   * The display follows here ({@link TouchMode#windowSwitched}).
   */
  @Implementation
  protected boolean ensureTouchMode(boolean inTouchMode) {
    boolean focusChanged = org.robolectric.shadow.api.Shadow.directlyOn(realObject, ViewRootImpl.class, "ensureTouchMode",
        ClassParameter.from(boolean.class, inTouchMode));
    TouchMode.windowSwitched(inTouchMode);  // nothing when the display and every window are already so
    return focusChanged;
  }

  @Implementation
  protected boolean die(boolean immediate) {
    if (TestActivities.testRun()) TestRecorder.windowGoing();
    return org.robolectric.shadow.api.Shadow.directlyOn(realObject, ViewRootImpl.class, "die",
        ClassParameter.from(boolean.class, immediate));
  }

  private void record() {
    View view = realObject.getView();
    if (view == null || view.getWidth() == 0 || view.getHeight() == 0) return;
    if (node == null) node = RenderNode.create("apksim-window", null);
    RecordingCanvas c = node.beginRecording(view.getWidth(), view.getHeight());
    boolean keep = TestRecorder.ON;
    try {
      view.draw(c);
    } finally {
      node.endRecording();
      // A test movie or the --window viewer (issue 881) rasterizes this recording for its frames ({@link #drawn}),
      // so that it never draws the views itself: a view that changes state in onDraw or computeScroll must see the
      // same draws whether the run is watched or not (WindowDrawTest.viewsDrawOnlyInWindowDraws).
      if (keep) node.setPosition(0, 0, view.getWidth(), view.getHeight());
      else node.discardDisplayList();
    }
  }

  /**
   * The display list of [root]'s window as its last window draw recorded it (kept only when {@link TestRecorder} is
   * on), or null when there is none or the window has been resized since. Main thread.
   */
  static RenderNode drawn(View root) {
    ViewRootImpl vri = root.getViewRootImpl();
    if (vri == null) return null;
    Object shadow = org.robolectric.shadow.api.Shadow.extract(vri);
    if (!(shadow instanceof ShadowSimViewRootImpl s) || s.node == null || !s.node.hasDisplayList()) return null;
    return s.node.getWidth() == root.getWidth() && s.node.getHeight() == root.getHeight() ? s.node : null;
  }
}
