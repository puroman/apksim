package dev.apksim.composeapp

import android.net.ConnectivityManager
import android.net.TrafficStats
import android.net.VpnService
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.DatagramSocket
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Public API that reaches members libcore added to java.* classes. The JDK's classes, which are the ones a JVM loads, do
 * not have them, so each of these threw NoSuchMethodError (issue 1078's kind of fault).
 */
@RunWith(AndroidJUnit4::class)
class LibcoreMembersTest {
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

  /** InetAddress.getAllByNameOnNet and getByNameOnNet. */
  @Test
  fun aNetworkLooksHostsUp() {
    val network = context.getSystemService(ConnectivityManager::class.java).activeNetwork!!
    assertTrue(network.getAllByName("localhost").all { it.isLoopbackAddress })
    assertEquals(InetAddress.getByAddress(byteArrayOf(10, 1, 2, 3)), network.getByName("10.1.2.3"))
  }

  /** InetAddress.parseNumericAddress. */
  @Test
  fun aVpnTakesAddressesAsText() {
    val vpn = object : VpnService() {}.Builder()
    vpn.addAddress("10.0.0.2", 24).addAddress("fd00::2", 64).addRoute("0.0.0.0", 0).addDnsServer("192.0.2.1")
    assertThrows(IllegalArgumentException::class.java) { vpn.addDnsServer("dns.example") }
    assertThrows(IllegalArgumentException::class.java) { vpn.addDnsServer("") }  // the loopback address, which it refuses
  }

  /** DatagramSocket.getFileDescriptor$. */
  @Test
  fun aDatagramSocketIsTaggedAndUntagged() {
    TrafficStats.setThreadStatsTag(7)
    try {
      DatagramSocket().use {
        TrafficStats.tagDatagramSocket(it)
        TrafficStats.untagDatagramSocket(it)
      }
    } finally {
      TrafficStats.clearThreadStatsTag()
    }
  }
}
