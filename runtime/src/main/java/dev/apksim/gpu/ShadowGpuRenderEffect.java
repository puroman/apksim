package dev.apksim.gpu;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.graphics.RenderEffect;
import android.graphics.Shader;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowNativeRenderEffect;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;
import org.robolectric.util.reflector.Static;

/** Keep the reason with the effect. Creating an effect without installing it is not a fallback. */
@Implements(value = RenderEffect.class, callNativeMethodsByDefault = true)
public class ShadowGpuRenderEffect extends ShadowNativeRenderEffect {
  private GpuFallbacks.Reason reason = GpuFallbacks.Reason.layerOther;
  private boolean near;

  /** Whether [effect] reads only next to what it draws, as far as its bounds say: a blur that does not repeat its edges. */
  static boolean near(RenderEffect effect) {
    return Shadow.<ShadowGpuRenderEffect>extract(effect).near;
  }

  private static RenderEffect near(RenderEffect effect, boolean near) {
    Shadow.<ShadowGpuRenderEffect>extract(effect).near = near;
    return effect;
  }

  static GpuFallbacks.Reason reason(RenderEffect effect) {
    return Shadow.<ShadowGpuRenderEffect>extract(effect).reason;
  }

  static RenderEffect mark(RenderEffect effect, GpuFallbacks.Reason reason) {
    Shadow.<ShadowGpuRenderEffect>extract(effect).reason = reason;
    return effect;
  }

  @Implementation
  protected static RenderEffect createChainEffect(RenderEffect outer, RenderEffect inner) {
    return near(mark(reflector(Factory.class).createChainEffect(outer, inner), GpuFallbacks.Reason.layerChain), near(outer) && near(inner));
  }

  @Implementation
  protected static RenderEffect createBlurEffect(float x, float y, RenderEffect input, Shader.TileMode mode) {
    return near(mark(reflector(Factory.class).createBlurEffect(x, y, input, mode), GpuFallbacks.Reason.layerBlur), mode != Shader.TileMode.REPEAT && near(input));
  }

  @Implementation
  protected static RenderEffect createBlurEffect(float x, float y, Shader.TileMode mode) {
    return near(mark(reflector(Factory.class).createBlurEffect(x, y, mode), GpuFallbacks.Reason.layerBlur), mode != Shader.TileMode.REPEAT);
  }

  @ForType(RenderEffect.class)
  interface Factory {
    @Static @Direct RenderEffect createChainEffect(RenderEffect outer, RenderEffect inner);
    @Static @Direct RenderEffect createBlurEffect(float x, float y, RenderEffect input, Shader.TileMode mode);
    @Static @Direct RenderEffect createBlurEffect(float x, float y, Shader.TileMode mode);
  }
}
