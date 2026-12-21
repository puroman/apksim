package dev.apksim;

import android.icu.text.DateTimePatternGenerator;
import java.util.Locale;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowICU;

/**
 * libcore.icu.ICU's date pattern for a skeleton: Robolectric's shadow knows four skeletons, with US English answers for
 * any locale, and gives any other back as it is ("Hm" for "HH:mm"). ICU's answer is what the framework's own body
 * returns, and what the public android.text.format.DateFormat.getBestDateTimePattern gives already.
 */
@Implements(className = "libcore.icu.ICU", isInAndroidSdk = false)
public class ShadowSimICU extends ShadowICU {
  @Implementation
  public static String getBestDateTimePattern(String skeleton, Locale locale) {
    return DateTimePatternGenerator.getInstance(locale).getBestPattern(skeleton);
  }
}
