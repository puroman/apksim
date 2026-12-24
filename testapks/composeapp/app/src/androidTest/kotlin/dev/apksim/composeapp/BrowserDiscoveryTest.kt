package dev.apksim.composeapp

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * OAuth SDKs (AppAuth, Auth0) look for a browser before they start. The device has one: the probes they send resolve
 * to it with its filter, its signatures can be read, and it offers no Custom Tabs service (SDKs then use a plain VIEW).
 * Each test starts from a reset device, so both run the registration again.
 */
@RunWith(AndroidJUnit4::class)
class BrowserDiscoveryTest {
  private val pm = InstrumentationRegistry.getInstrumentation().targetContext.packageManager

  private fun probe(data: Uri, browsable: Boolean) =
    Intent(Intent.ACTION_VIEW, data).apply { if (browsable) addCategory(Intent.CATEGORY_BROWSABLE) }

  private fun check() {
    // The stand-in browser is apksim's: a device has its own (Chrome offers a Custom Tabs service, several may match).
    assumeTrue(Build.FINGERPRINT == "robolectric")
    val probes = listOf(
      Uri.parse("http://www.example.com"),
      Uri.parse("https://www.example.com"),
      Uri.fromParts("http", "", null), // AppAuth's BrowserSelector
      Uri.parse(PAGE),
      Uri.parse("http://127.0.0.1:8080/"),
    )
    for (data in probes) for (browsable in listOf(false, true)) {
      @Suppress("DEPRECATION")
      val found = pm.queryIntentActivities(probe(data, browsable), PackageManager.GET_RESOLVED_FILTER)
      assertEquals("$data browsable=$browsable", 1, found.size)
      assertNotNull("filter for $data", found[0].filter)
      assertTrue(found[0].filter.hasDataScheme(data.scheme))
      @Suppress("DEPRECATION")
      val info = pm.getPackageInfo(found[0].activityInfo.packageName, PackageManager.GET_SIGNATURES)
      assertNotNull(info.signatures)
    }
    val tabs = pm.queryIntentServices(Intent("android.support.customtabs.action.CustomTabsService"), 0)
    assertTrue(tabs.isEmpty())
  }

  /** What a library asks before it opens a page (expo-web-browser: the Custom Tabs intent for the page itself). */
  @Test fun aPageResolvesToTheBrowser() {
    assumeTrue(Build.FINGERPRINT == "robolectric")
    val page = Uri.parse(PAGE)
    // As CustomTabsIntent.Builder makes it: a VIEW with a session, none here.
    val tab = probe(page, false)
      .putExtras(Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) })
      .putExtra("android.support.customtabs.extra.TITLE_VISIBILITY", 1)
    val asked = mapOf(
      "VIEW" to probe(page, false),
      "BROWSABLE" to probe(page, true),
      "Custom Tabs" to tab,
      "its package" to Intent(tab).setPackage(BROWSER),
    )
    for ((name, intent) in asked) {
      @Suppress("DEPRECATION")
      for (flags in listOf(0, PackageManager.MATCH_DEFAULT_ONLY)) {
        val found = pm.queryIntentActivities(intent, flags).map { it.activityInfo.packageName }
        assertEquals("$name, flags $flags", listOf(BROWSER), found)
        assertEquals("$name, flags $flags", BROWSER, pm.resolveActivity(intent, flags)?.activityInfo?.packageName)
      }
      assertEquals(name, BROWSER, intent.resolveActivityInfo(pm, 0)?.packageName)
      assertEquals(name, BROWSER, intent.resolveActivity(pm)?.packageName)
    }
  }

  /** The app's own link filters come before it, and it takes nothing but web pages. */
  @Test fun onlyWhatABrowserTakes() {
    assumeTrue(Build.FINGERPRINT == "robolectric")
    val own = InstrumentationRegistry.getInstrumentation().targetContext.packageName
    for (link in listOf("https://unbrowsable.example.com/a", "apksim://composeapp/trips")) {
      assertEquals(link, own, pm.resolveActivity(probe(Uri.parse(link), false), 0)?.activityInfo?.packageName)
    }
    val others = listOf("mailto:a@example.com", "tel:5550100", "geo:0,0", "market://details?id=x", "ftp://example.com/a")
      .map { probe(Uri.parse(it), false) } +
      Intent(Intent.ACTION_EDIT, Uri.parse(PAGE)) +
      probe(Uri.parse(PAGE), false).setPackage("com.example.missing")
    for (intent in others) assertNull("$intent", pm.resolveActivity(intent, 0))
  }

  @Test fun probesResolveToABrowser() = check()

  @Test fun againAfterTheDeviceWasReset() = check()

  private companion object {
    const val BROWSER = "com.android.chrome"
    const val PAGE = "https://some.host/path?query=1"
  }
}
