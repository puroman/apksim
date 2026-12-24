package dev.apksim;

import android.graphics.Rect;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Which nodes of a window a screen reader stops on: TalkBack's own rule, {@code AccessibilityNodeInfoUtils.shouldFocusNode}
 * (github.com/google/talkback, utils/.../accessibility/utils/AccessibilityNodeInfoUtils.java), whose method names those
 * here keep. In short: a node that can be focused, clicked or long-clicked, or an item of a list or scroller, when it
 * has something to say itself or through children that are no stops of their own, or has no children at all; and any
 * other node with a text, unless it is read with such a one above it. So a focusable view inside a clickable card is a
 * stop, and so is a link inside a text (a node of the text view's AccessibilityNodeProvider).
 *
 * <p>Left out: TalkBack also counts the text of children that are not on the screen.
 */
final class ScreenReaderTree {
  private static final Set<String> SCROLLERS = Set.of("android.widget.ScrollView", "android.widget.HorizontalScrollView",
      "android.widget.ListView", "android.widget.GridView", "android.widget.AbsListView");

  /** The nodes a service is given, depth first, and each one's parent and children among them. */
  final List<Nodes.Node> nodes = new ArrayList<>();
  private final List<Integer> parents = new ArrayList<>();
  private final List<List<Integer>> children = new ArrayList<>();
  private final Rect window = new Rect();

  ScreenReaderTree(View root) {
    List<Nodes.Node> all = new ArrayList<>();
    List<Integer> depths = new ArrayList<>();
    Set<View> marked = new HashSet<>();  // whose provider says which of its nodes are important (Compose, Flutter)
    Nodes.walkDepth(List.of(root), (n, depth) -> {
      all.add(n);
      depths.add(depth);
      if (virtual(n) && n.info.isImportantForAccessibility()) marked.add(n.host);
    });
    if (!all.isEmpty()) all.get(0).info.getBoundsInScreen(window);
    List<int[]> above = new ArrayList<>();  // {depth, index in nodes, or its parent's for one left out}
    for (int i = 0; i < all.size(); i++) {
      Nodes.Node n = all.get(i);
      int depth = depths.get(i);
      while (!above.isEmpty() && above.get(above.size() - 1)[0] >= depth) above.remove(above.size() - 1);
      int parent = above.isEmpty() ? -1 : above.get(above.size() - 1)[1];
      // The system leaves out views that are not important, and hands on every node of a provider: one that marks none
      // (ExploreByTouchHelper's links) has them all.
      boolean important = virtual(n) ? n.info.isImportantForAccessibility() || !marked.contains(n.host) : n.host.isImportantForAccessibility();
      if (important && n.info.isVisibleToUser() && !ScreenReader.hidden(n.host)) {
        if (parent >= 0) children.get(parent).add(nodes.size());
        parents.add(parent);
        parent = nodes.size();
        nodes.add(n);
        children.add(new ArrayList<>());
      }
      above.add(new int[] {depth, parent});
    }
  }

  private static boolean virtual(Nodes.Node n) {
    return n.virtualId != AccessibilityNodeProvider.HOST_VIEW_ID;
  }

  /** For each node the one it is read with: itself for a stop, the nearest stop above it, or -1. */
  int[] readWith() {
    int[] with = new int[nodes.size()];
    for (int i = 0; i < with.length; i++) {
      with[i] = shouldFocusNode(i) ? i : parents.get(i) < 0 ? -1 : with[parents.get(i)];
    }
    return with;
  }

  private AccessibilityNodeInfo info(int i) {
    return nodes.get(i).info;
  }

  private boolean shouldFocusNode(int i) {
    if (!isFocusableOrClickable(i) && !children.get(i).isEmpty()) {
      Rect r = new Rect();
      info(i).getBoundsInScreen(r);
      if (r.equals(window)) return false;
    }
    if (isAccessibilityFocusable(i)) return children.get(i).isEmpty() || isSpeakingNode(i);
    for (int p = parents.get(i); p >= 0; p = parents.get(p)) {
      if (isAccessibilityFocusable(p)) return false;
    }
    return hasText(i) || hasStateDescription(i);
  }

  private boolean isAccessibilityFocusable(int i) {
    return isFocusableOrClickable(i) || isTopLevelScrollItem(i) && isSpeakingNode(i);
  }

  private boolean isFocusableOrClickable(int i) {
    return info(i).isScreenReaderFocusable() || isActionableForAccessibility(i);
  }

  private boolean isActionableForAccessibility(int i) {
    AccessibilityNodeInfo n = info(i);
    if (isClickable(n) || n.isFocusable()) return true;
    return n.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_FOCUS);
  }

  private static boolean isClickable(AccessibilityNodeInfo n) {
    return n.isClickable() || n.isLongClickable() || n.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        || n.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK);
  }

  private boolean isSpeakingNode(int i) {
    return hasText(i) || hasStateDescription(i) || info(i).isCheckable() || hasNonActionableSpeakingChildren(i);
  }

  private boolean hasNonActionableSpeakingChildren(int i) {
    for (int c : children.get(i)) {
      if (isFocusableOrClickable(c)) continue;
      boolean speaks = isSpeakingNode(c);
      if (speaks && (!isTopLevelScrollItem(c) || isClickable(info(i)))) return true;
    }
    return false;
  }

  /** An item of a list, a grid or a scroller, but not of a drop-down list. */
  private boolean isTopLevelScrollItem(int i) {
    if (parents.get(i) < 0) return false;
    AccessibilityNodeInfo p = info(parents.get(i));
    String c = String.valueOf(p.getClassName());
    return !c.equals("android.widget.Spinner") && (p.isScrollable() || p.getCollectionInfo() != null || SCROLLERS.contains(c));
  }

  private boolean hasText(int i) {
    Nodes.Node n = nodes.get(i);
    return n.info.getCollectionInfo() == null && !(n.text().isEmpty() && n.description().isEmpty() && n.hint().isEmpty());
  }

  private boolean hasStateDescription(int i) {
    CharSequence s = info(i).getStateDescription();
    return s != null && s.length() > 0;
  }
}
