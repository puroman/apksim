package dev.apksim.composeapp

import android.app.GameManager
import android.app.GameState
import android.app.blob.BlobHandle
import android.app.blob.BlobStoreManager
import android.app.people.ConversationStatus
import android.app.people.PeopleManager
import android.app.sdksandbox.AppOwnedSdkSandboxInterface
import android.app.sdksandbox.LoadSdkException
import android.app.sdksandbox.SandboxedSdk
import android.app.sdksandbox.SdkSandboxManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.devicelock.DeviceLockManager
import android.hardware.lights.LightsManager
import android.media.midi.MidiManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.OutcomeReceiver
import android.os.ParcelFileDescriptor
import android.os.PerformanceHintManager
import android.os.Process
import android.os.SecurityStateManager
import android.os.storage.FileManager
import android.os.storage.operations.FileOperationRequest
import android.os.storage.operations.FileOperationResult
import android.os.storage.operations.sources.AppDataFileSource
import android.os.storage.operations.targets.PccTarget
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What the system services behind getSystemService do beyond their getters (those are the device-difference probe's):
 * the ones apksim makes itself (SimServices, SimBlobStore), since Robolectric has no binder for them. Written against an
 * API 37 emulator, where it passes too.
 */
@RunWith(AndroidJUnit4::class)
class SystemServiceManagersTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val inline = Executor { it.run() }

  @Before
  fun api37() = assumeTrue("the API 37 services", Build.VERSION.SDK_INT >= 37)

  @After
  fun noShortcuts() = context.getSystemService(ShortcutManager::class.java).removeAllDynamicShortcuts()

  private fun <T> LinkedBlockingQueue<T>.next(): T? = poll(10, TimeUnit.SECONDS)

  @Test
  fun theGameServiceTakesAnAppsState() {
    val games = context.getSystemService(GameManager::class.java)!!
    games.setGameState(GameState(true, GameState.MODE_GAMEPLAY_INTERRUPTIBLE))
    assertEquals("not a game", GameManager.GAME_MODE_UNSUPPORTED, games.gameMode)
  }

  @Test
  fun appLinksListTheManifestsWebHosts() {
    val links = context.getSystemService(DomainVerificationManager::class.java)!!
    val state = links.getDomainVerificationUserState(context.packageName)!!
    assertEquals(context.packageName, state.packageName)
    assertTrue(state.isLinkHandlingAllowed)
    val none = DomainVerificationUserState.DOMAIN_STATE_NONE
    // Neither the filter without BROWSABLE, nor the one without DEFAULT, nor a host that is no domain.
    assertEquals(mapOf("links.example.com" to none, "*.wild.example.com" to none), state.hostToStateMap)
    assertThrows(PackageManager.NameNotFoundException::class.java) { links.getDomainVerificationUserState("no.such.app") }
  }

  /** What `pm set-app-links` records is what DomainVerificationManager answers (issue 1310). */
  @Test
  fun appLinksTakeTheShellsVerification() {
    val links = context.getSystemService(DomainVerificationManager::class.java)!!
    fun pm(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("pm $command"),
    ).use { it.readBytes().decodeToString() }
    fun hosts() = links.getDomainVerificationUserState(context.packageName)!!.hostToStateMap
    val pkg = context.packageName
    try {
      assertEquals("", pm("set-app-links --package $pkg 1 links.example.com"))
      assertEquals(DomainVerificationUserState.DOMAIN_STATE_VERIFIED, hosts()["links.example.com"])
      assertEquals(DomainVerificationUserState.DOMAIN_STATE_NONE, hosts()["*.wild.example.com"])
    } finally {
      pm("set-app-links --package $pkg 0 all")
    }
  }

  @Test
  fun midiHasNoDevicesAndTakesCallbacks() {
    assertTrue(context.packageManager.hasSystemFeature(PackageManager.FEATURE_MIDI))
    val midi = context.getSystemService(MidiManager::class.java)!!
    val added = LinkedBlockingQueue<Any>()
    val callback = object : MidiManager.DeviceCallback() {
      override fun onDeviceAdded(device: android.media.midi.MidiDeviceInfo) { added += device }
    }
    midi.registerDeviceCallback(MidiManager.TRANSPORT_MIDI_BYTE_STREAM, inline, callback)
    midi.unregisterDeviceCallback(callback)
    assertTrue(added.isEmpty())
    assertTrue(midi.getDevicesForTransport(MidiManager.TRANSPORT_UNIVERSAL_MIDI_PACKETS).isEmpty())
    assertThrows(IllegalArgumentException::class.java) { midi.openDevice(null, { }, null) }
  }

  private fun shortcut(id: String, longLived: Boolean) = ShortcutInfo.Builder(context, id).setShortLabel(id).setLongLived(longLived)
    .setIntent(Intent(Intent.ACTION_VIEW, Uri.parse("apksim://composeapp"), context, MainActivity::class.java)).build()

  /** The people service hears of a shortcut a moment after ShortcutManager returns, on a device. */
  private fun conversation(people: PeopleManager, id: String, exists: Boolean) {
    val end = System.currentTimeMillis() + 10_000
    while (runCatching { people.getStatuses(id) }.isSuccess != exists) {
      assertTrue("conversation $id exists: ${!exists}", System.currentTimeMillis() < end)
      Thread.sleep(50)
    }
  }

  @Test
  fun aConversationKeepsItsStatusesWhileItsShortcutLasts() {
    val people = context.getSystemService(PeopleManager::class.java)!!
    val shortcuts = context.getSystemService(ShortcutManager::class.java)
    val playing = ConversationStatus.Builder("playing", ConversationStatus.ACTIVITY_GAME).setDescription("a game").build()
    assertThrows(IllegalArgumentException::class.java) { people.addOrUpdateStatus("friend", playing) }
    shortcuts.pushDynamicShortcut(shortcut("friend", longLived = true))
    shortcuts.pushDynamicShortcut(shortcut("action", longLived = false))
    conversation(people, "friend", true)
    assertThrows(IllegalArgumentException::class.java) { people.getStatuses("action") }

    people.addOrUpdateStatus("friend", playing)
    people.addOrUpdateStatus("friend", ConversationStatus.Builder("song", ConversationStatus.ACTIVITY_AUDIO).build())
    assertEquals(setOf("playing", "song"), people.getStatuses("friend").map { it.id }.toSet())
    people.addOrUpdateStatus("friend", ConversationStatus.Builder("playing", ConversationStatus.ACTIVITY_LOCATION).build())
    assertEquals(ConversationStatus.ACTIVITY_LOCATION, people.getStatuses("friend").single { it.id == "playing" }.activity)
    people.clearStatus("friend", "playing")
    assertEquals(listOf("song"), people.getStatuses("friend").map { it.id })
    people.clearStatuses("friend")
    assertTrue(people.getStatuses("friend").isEmpty())

    shortcuts.removeAllDynamicShortcuts()
    conversation(people, "friend", false)
  }

  @Test
  fun lightsAreNotAnAppsToSet() {
    val lights = context.getSystemService(LightsManager::class.java)!!
    assertThrows(SecurityException::class.java) { lights.openSession() }
  }

  // BlobStoreManager.COMMIT_RESULT_*, hidden
  private val COMMITTED = 0
  private val REFUSED = 1

  private val text = "a blob".toByteArray()
  private fun handle(digest: ByteArray) = BlobHandle.createWithSha256(digest, "label", 0, "tag")

  private fun commit(blobs: BlobStoreManager, handle: BlobHandle): Int? {
    blobs.openSession(blobs.createSession(handle)).use { s ->
      ParcelFileDescriptor.AutoCloseOutputStream(s.openWrite(0, text.size.toLong())).use { it.write(text) }
      assertEquals(text.size.toLong(), s.size)
      s.allowSameSignatureAccess()
      assertTrue(s.isSameSignatureAccessAllowed)
      assertFalse(s.isPublicAccessAllowed)
      val result = LinkedBlockingQueue<Int>()
      s.commit(inline) { result += it }
      val r = result.next()
      assertThrows(IllegalStateException::class.java) { s.openWrite(0, 1) }
      return r
    }
  }

  @Test
  fun aBlobIsWrittenFromAnOffset() {
    val blobs = context.getSystemService(BlobStoreManager::class.java)!!
    blobs.openSession(blobs.createSession(handle(MessageDigest.getInstance("SHA-256").digest(text)))).use { s ->
      ParcelFileDescriptor.AutoCloseOutputStream(s.openWrite(0, 0)).use { it.write(text, 0, 3) }
      ParcelFileDescriptor.AutoCloseOutputStream(s.openWrite(3, 0)).use { it.write(text, 3, text.size - 3) }
      assertArrayEquals(text, ParcelFileDescriptor.AutoCloseInputStream(s.openRead()).use { it.readBytes() })
      s.abandon()
    }
  }

  @Test
  fun aCommittedBlobIsReadAndLeased() {
    val blobs = context.getSystemService(BlobStoreManager::class.java)!!
    val handle = handle(MessageDigest.getInstance("SHA-256").digest(text))
    assertEquals(COMMITTED, commit(blobs, handle))
    assertArrayEquals(text, ParcelFileDescriptor.AutoCloseInputStream(blobs.openBlob(handle)).use { it.readBytes() })
    val quota = blobs.remainingLeaseQuotaBytes
    blobs.acquireLease(handle, "wanted")
    assertEquals(listOf(handle), blobs.leasedBlobs)
    assertEquals(quota - text.size, blobs.remainingLeaseQuotaBytes)
    blobs.releaseLease(handle)
    assertTrue(blobs.leasedBlobs.isEmpty())
  }

  @Test
  fun aBlobWithAnotherDigestIsRefused() {
    val blobs = context.getSystemService(BlobStoreManager::class.java)!!
    val handle = handle(ByteArray(32) { 1 })
    assertEquals(REFUSED, commit(blobs, handle))
    assertThrows(SecurityException::class.java) { blobs.openBlob(handle) }
    assertThrows(SecurityException::class.java) { blobs.acquireLease(handle, "wanted") }
    val id = blobs.createSession(handle)
    blobs.abandonSession(id)
    assertThrows(SecurityException::class.java) { blobs.openSession(id) }
  }

  @Test
  fun theSecurityStateIsTheBuilds() {
    val state = context.getSystemService(SecurityStateManager::class.java)!!.globalSecurityState
    assertEquals(Build.VERSION.SECURITY_PATCH, state.getString(SecurityStateManager.KEY_SYSTEM_SPL))
    assertTrue(state.getString(SecurityStateManager.KEY_KERNEL_VERSION)!!.matches(Regex("\\d+\\.\\d+\\.\\d+")))
  }

  @Test
  fun theSdkSandboxLoadsNothingAndKeepsTheAppsInterfaces() {
    val sandbox = context.getSystemService(SdkSandboxManager::class.java)!!
    val answer = LinkedBlockingQueue<Any>()
    sandbox.loadSdk("no.such.sdk", Bundle(), inline, object : OutcomeReceiver<SandboxedSdk, LoadSdkException> {
      override fun onResult(result: SandboxedSdk) { answer += result }
      override fun onError(error: LoadSdkException) { answer += error.loadSdkErrorCode }
    })
    assertEquals(SdkSandboxManager.LOAD_SDK_SDK_SANDBOX_DISABLED, answer.next())
    val own = Binder()
    sandbox.registerAppOwnedSdkSandboxInterface(AppOwnedSdkSandboxInterface("ads", 1, own))
    assertEquals(listOf("ads"), sandbox.appOwnedSdkSandboxInterfaces.map { it.name })
    sandbox.unregisterAppOwnedSdkSandboxInterface("ads")
    assertTrue(sandbox.appOwnedSdkSandboxInterfaces.isEmpty())
  }

  @Test
  fun theDeviceLockAnswersOnlyItsOwnApp() {
    val lock = context.getSystemService(DeviceLockManager::class.java)!!
    val answer = LinkedBlockingQueue<Any>()
    lock.isDeviceLocked(inline, object : OutcomeReceiver<Boolean, Exception> {
      override fun onResult(result: Boolean) { answer += result }
      override fun onError(error: Exception) { answer += error }
    })
    assertTrue(answer.next() is SecurityException)
    lock.getKioskApps(inline, object : OutcomeReceiver<Map<Int, String>, Exception> {
      override fun onResult(result: Map<Int, String>) { answer += result }
      override fun onError(error: Exception) { answer += error }
    })
    assertEquals(emptyMap<Int, String>(), answer.next())
  }

  @Test
  fun aFileOperationWithoutPrivateComputeStorageFails() {
    val files = context.getSystemService(FileManager::class.java)!!
    fun enqueue(f: File) = files.enqueueOperation(
      FileOperationRequest.Builder(FileOperationRequest.OPERATION_COPY).setSource(AppDataFileSource(f)).setTarget(PccTarget())
        .setRegisterCompletionListener(true).build())
    assertEquals(FileOperationResult.ERROR_UNSUPPORTED_SOURCE, enqueue(File("/sdcard/x")).errorCode)
    val told = LinkedBlockingQueue<Intent>()
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(c: Context, i: Intent) { told += i }
    }
    val thread = android.os.HandlerThread("files").apply { start() }
    context.registerReceiver(receiver, IntentFilter(FileManager.ACTION_FILE_OPERATION_COMPLETED), null,
      android.os.Handler(thread.looper), Context.RECEIVER_EXPORTED)
    try {
      val queued = enqueue(File(context.filesDir, "x").apply { writeText("x") })
      assertTrue(queued.isSuccessful)
      val i = told.next()
      assertNotNull("no broadcast", i)
      assertEquals(queued.requestId, i!!.getStringExtra(FileManager.EXTRA_REQUEST_ID))
      val result = files.fetchResult(queued.requestId!!)!!
      assertEquals(FileOperationResult.STATUS_FAILED, result.status)
      assertEquals(FileOperationResult.ERROR_INVALID_REQUEST, result.errorCode)
      assertNull(files.fetchResult("no such request"))
    } finally {
      context.unregisterReceiver(receiver)
      thread.quitSafely()
    }
  }

  @Test
  fun aHintSessionTakesReportsUntilClosed() {
    val hints = context.getSystemService(PerformanceHintManager::class.java)!!
    val session = hints.createHintSession(intArrayOf(Process.myTid()), 16_666_666)
    assertNotNull(session)
    session!!.updateTargetWorkDuration(8_333_333)
    session.reportActualWorkDuration(7_000_000)
    session.setThreads(intArrayOf(Process.myTid()))
    session.setPreferPowerEfficiency(true)
    session.close()
    session.close()
    assertThrows(IllegalArgumentException::class.java) { hints.createHintSession(intArrayOf(), 1) }
  }
}
