package dev.apksim.gpu;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import dev.apksim.HwuiPatch;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowNativeRenderNode;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;

/** View.setRenderEffect uses a framework node, outside the app's GpuRenderNode override. */
@Implements(value = RenderNode.class, callNativeMethodsByDefault = true)
public class ShadowGpuRenderNode extends ShadowNativeRenderNode {
  @RealObject private RenderNode node;

  @Implementation
  protected boolean setRenderEffect(RenderEffect effect) {
    if (effect != null && !ShadowGpuRenderEffect.near(effect)) HwuiPatch.wholeLayers();
    boolean changed = reflector(DirectNode.class, node).setRenderEffect(effect);
    if (changed && effect != null && !(node instanceof GpuRenderNode)) GpuFallbacks.Reason.layerPlainNode.hit();
    return changed;
  }

  /** The effect reads what is behind the node, from whatever the node is drawn on. */
  @Implementation
  protected boolean setBackdropRenderEffect(RenderEffect effect) {
    if (effect != null) HwuiPatch.wholeLayers();
    return reflector(DirectNode.class, node).setBackdropRenderEffect(effect);
  }

  @ForType(RenderNode.class)
  interface DirectNode {
    @Direct boolean setRenderEffect(RenderEffect effect);

    @Direct boolean setBackdropRenderEffect(RenderEffect effect);
  }
}
