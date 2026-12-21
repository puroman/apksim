package dev.apksim;

import java.net.InetAddress;
import java.util.regex.Pattern;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowInetAddressUtils;

/**
 * libcore's parser of addresses written out, behind android.net.InetAddresses and VpnService.Builder: a device's never
 * looks a name up. Robolectric's asks InetAddress.getByName, which does for whatever is no address, so
 * isNumericAddress("localhost") was true and a host name sent out a query.
 */
@Implements(className = "libcore.net.InetAddressUtils", isInAndroidSdk = false)
public class ShadowSimInetAddressUtils extends ShadowInetAddressUtils {
  private static final String BYTE = "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
  /** All four numbers (as inet_pton), or what getByName takes for IPv6 and refuses itself when it is not. */
  private static final Pattern WRITTEN_OUT = Pattern.compile(BYTE + "(\\." + BYTE + "){3}|[0-9A-Fa-f]+:.*|:.*");

  @Implementation
  protected static InetAddress parseNumericAddressNoThrow(String address) {
    if (address == null || !WRITTEN_OUT.matcher(address).matches()) return null;
    return ShadowInetAddressUtils.parseNumericAddressNoThrow(address);
  }
}
