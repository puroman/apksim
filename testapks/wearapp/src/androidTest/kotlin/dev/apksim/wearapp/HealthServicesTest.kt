package dev.apksim.wearapp

import android.os.ParcelFileDescriptor
import androidx.health.services.client.ExerciseUpdateCallback
import androidx.health.services.client.HealthServices
import androidx.health.services.client.MeasureCallback
import androidx.health.services.client.PassiveListenerCallback
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.ComparisonType
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DataTypeCondition
import androidx.health.services.client.data.DeltaDataType
import androidx.health.services.client.data.ExerciseConfig
import androidx.health.services.client.data.ExerciseGoal
import androidx.health.services.client.data.ExerciseLapSummary
import androidx.health.services.client.data.ExerciseState
import androidx.health.services.client.data.ExerciseType
import androidx.health.services.client.data.ExerciseUpdate
import androidx.health.services.client.data.PassiveGoal
import androidx.health.services.client.data.PassiveListenerConfig
import androidx.health.services.client.data.UserActivityInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Health Services in a test run. Each client is used by two tests: it is a static of the app and stays connected, so what
 * the second one registers must still hear the device (scripts/health-services-check.sh runs this).
 */
@RunWith(AndroidJUnit4::class)
class HealthServicesTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val client = HealthServices.getClient(instrumentation.targetContext)
  private val heard = CopyOnWriteArrayList<String>()

  @Before
  fun grant() {
    for (p in listOf("android.permission.health.READ_HEART_RATE", "android.permission.ACTIVITY_RECOGNITION")) {
      instrumentation.uiAutomation.grantRuntimePermission("dev.apksim.wearapp", p)
    }
  }

  @Test
  fun measureOnce() = measure()

  @Test
  fun measureAgain() = measure()

  @Test
  fun exerciseOnce() = exercise()

  @Test
  fun exerciseAgain() = exercise()

  /** An app may wait, in the update it is hearing, for a call that changes the exercise. */
  @Test
  fun endInAnUpdate() {
    client.exerciseClient.setUpdateCallback(Runnable::run, object : ExerciseUpdateCallback {
      override fun onRegistered() {}
      override fun onRegistrationFailed(throwable: Throwable) {}
      override fun onAvailabilityChanged(dataType: DataType<*, *>, availability: Availability) {}
      override fun onLapSummaryReceived(lapSummary: ExerciseLapSummary) {}
      override fun onExerciseUpdateReceived(update: ExerciseUpdate) {
        val steps = update.latestMetrics.getData(DataType.STEPS_TOTAL)?.total
        if (steps == 30L && update.exerciseStateInfo.state == ExerciseState.ACTIVE) {
          client.exerciseClient.endExerciseAsync().get(3, TimeUnit.SECONDS)
          heard += "done"
        }
        if (update.exerciseStateInfo.state.isEnded) heard += "ended"
      }
    })
    val started = client.exerciseClient.startExerciseAsync(ExerciseConfig(ExerciseType.WALKING, setOf(DataType.STEPS_TOTAL),
      isAutoPauseAndResumeEnabled = false, isGpsEnabled = false))
    waitFor("the start") { started.isDone }
    apksim("sensor steps +30")
    hears("done", "ended")
  }

  /** A milestone passed while nobody listens waits for the next listener, over a pause too. */
  @Test
  fun milestoneWithoutAListener() {
    val exercise = client.exerciseClient
    val callback = listener { update ->
      for (s in update.latestMilestoneMarkerSummaries) heard += "${s.achievedGoal.dataTypeCondition.threshold} in ${s.summaryMetrics.getData(DataType.DISTANCE_TOTAL)?.total}"
    }
    exercise.setUpdateCallback(callback)
    done(exercise.startExerciseAsync(ExerciseConfig(ExerciseType.WALKING, setOf(DataType.DISTANCE_TOTAL),
      isAutoPauseAndResumeEnabled = false, isGpsEnabled = false, exerciseGoals = listOf(ExerciseGoal.createMilestone(
        DataTypeCondition(DataType.DISTANCE_TOTAL, 1000.0, ComparisonType.GREATER_THAN_OR_EQUAL), 1000.0)))))
    done(exercise.clearUpdateCallbackAsync(callback))
    apksim("whs distance 1100")
    done(exercise.pauseExerciseAsync())
    exercise.setUpdateCallback(callback)
    hears("1000.0 in 1100.0")
  }

  private fun listener(told: (ExerciseUpdate) -> Unit) = object : ExerciseUpdateCallback {
    override fun onRegistered() {}
    override fun onRegistrationFailed(throwable: Throwable) {}
    override fun onAvailabilityChanged(dataType: DataType<*, *>, availability: Availability) {}
    override fun onLapSummaryReceived(lapSummary: ExerciseLapSummary) {}
    override fun onExerciseUpdateReceived(update: ExerciseUpdate) = told(update)
  }

  private fun done(call: ListenableFuture<Void>) {
    waitFor("answer") { call.isDone }
    call.get()
  }

  /** Never ended, as the measuring below never stops. */
  private fun exercise() {
    client.exerciseClient.setUpdateCallback(object : ExerciseUpdateCallback {
      override fun onRegistered() {}
      override fun onRegistrationFailed(throwable: Throwable) {
        heard += "$throwable"
      }

      override fun onAvailabilityChanged(dataType: DataType<*, *>, availability: Availability) {}
      override fun onLapSummaryReceived(lapSummary: ExerciseLapSummary) {}
      override fun onExerciseUpdateReceived(update: ExerciseUpdate) {
        val totals = update.latestMetrics
        val told = "${update.exerciseStateInfo.state} ${totals.getData(DataType.STEPS_TOTAL)?.total} " +
          "${totals.getData(DataType.DISTANCE_TOTAL)?.total}"
        if (heard.lastOrNull() != told) heard += told  // also once a second
      }
    })
    client.exerciseClient.startExerciseAsync(ExerciseConfig(ExerciseType.WALKING, setOf(DataType.STEPS_TOTAL, DataType.DISTANCE_TOTAL),
      isAutoPauseAndResumeEnabled = false, isGpsEnabled = false))
    hears("ACTIVE 0 0.0")
    apksim("sensor steps +30")
    apksim("whs distance 21")
    hears("ACTIVE 0 0.0", "ACTIVE 30 0.0", "ACTIVE 30 21.0")
  }

  @Test
  fun passiveOnce() = passive()

  @Test
  fun passiveAgain() = passive()

  private fun passive() {
    PassiveService.heard = heard
    client.passiveMonitoringClient.setPassiveListenerServiceAsync(PassiveService::class.java, PassiveListenerConfig(
      setOf(DataType.STEPS_DAILY), false,
      setOf(PassiveGoal(DataTypeCondition(DataType.STEPS_DAILY, 100L, ComparisonType.GREATER_THAN_OR_EQUAL))), emptySet()))
    apksim("sensor steps +60")
    hears("60 today")
    apksim("sensor steps +50")
    hears("60 today", "110 today", "goal")
  }

  /** An exercise is what the wearer is doing, awake or not. */
  @Test
  fun exerciseIsTheActivity() {
    client.passiveMonitoringClient.setPassiveListenerCallback(PassiveListenerConfig(emptySet(), true, emptySet(), emptySet()),
      object : PassiveListenerCallback {
        override fun onUserActivityInfoReceived(info: UserActivityInfo) {
          heard += info.userActivityState.name.removePrefix("USER_ACTIVITY_") + (info.exerciseInfo?.let { " ${it.exerciseType.name}" } ?: "")
        }
      })
    hears("PASSIVE")
    val config = ExerciseConfig(ExerciseType.WALKING, setOf(DataType.STEPS_TOTAL), isAutoPauseAndResumeEnabled = false, isGpsEnabled = false)
    client.exerciseClient.startExerciseAsync(config)
    hears("PASSIVE", "EXERCISE WALKING")
    apksim("whs asleep")
    client.exerciseClient.endExerciseAsync()
    hears("PASSIVE", "EXERCISE WALKING", "ASLEEP")
  }

  /** Never unregistered: the next test must not hear this one's either. */
  private fun measure() {
    client.measureClient.registerMeasureCallback(DataType.HEART_RATE_BPM, object : MeasureCallback {
      override fun onAvailabilityChanged(dataType: DeltaDataType<*, *>, availability: Availability) {
        heard += "$availability"
      }

      override fun onDataReceived(data: DataPointContainer) {
        data.getData(DataType.HEART_RATE_BPM).forEach { heard += "${it.value}" }
      }
    })
    hears("ACQUIRING")
    apksim("sensor heart-rate 72")
    hears("ACQUIRING", "AVAILABLE", "72.0")
  }

  private fun hears(vararg events: String) = waitFor("${events.toList()}") { heard == events.toList() }

  private fun waitFor(what: String, done: () -> Boolean) {
    val deadline = System.nanoTime() + 5_000_000_000  // real time: a test run's clock stands still here
    while (!done()) {
      assertTrue("no $what; heard $heard", System.nanoTime() < deadline)
      instrumentation.waitForIdleSync()
      Thread.sleep(10)
    }
  }

  private fun apksim(command: String) {
    val out = instrumentation.uiAutomation.executeShellCommand("apksim $command")
    val answer = ParcelFileDescriptor.AutoCloseInputStream(out).use { it.readBytes().decodeToString() }
    assertTrue(answer, !answer.startsWith("error"))
  }
}
