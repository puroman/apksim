package dev.apksim.wearapp

import android.app.Activity
import android.os.Bundle
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.health.services.client.HealthServices
import androidx.health.services.client.PassiveListenerCallback
import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.data.ComparisonType
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DataTypeCondition
import androidx.health.services.client.data.HealthEvent
import androidx.health.services.client.data.PassiveGoal
import androidx.health.services.client.data.PassiveListenerConfig
import androidx.health.services.client.data.UserActivityInfo
import com.google.common.util.concurrent.ListenableFuture

/** Bound by Health Services when it has something to tell; what it hears goes to the screen. */
class PassiveService : PassiveListenerService() {
  override fun onNewDataPointsReceived(dataPoints: DataPointContainer) {
    val thread = if (Looper.getMainLooper().isCurrentThread) "on the main thread" else "today"
    dataPoints.getData(DataType.STEPS_DAILY).lastOrNull()?.let {
      heard?.add("${it.value} $thread")
      PassiveActivity.shown?.show("service", "${it.value} steps $thread")
    }
  }

  override fun onGoalCompleted(goal: PassiveGoal) {
    goals++
    heard?.add("goal")
    PassiveActivity.shown?.show("goal", "$goals: ${goal.dataTypeCondition.dataType.name} ${goal.dataTypeCondition.threshold}")
  }

  override fun onPermissionLost() {
    PassiveActivity.shown?.show("service", "permission lost")
  }

  companion object {
    private var goals = 0
    /** For HealthServicesTest. */
    @Volatile var heard: MutableList<String>? = null
  }
}

/** Health Services' PassiveMonitoringClient, as scripts/health-services-check.sh reads it: a callback and a service. */
class PassiveActivity : Activity() {
  private val client by lazy { HealthServices.getClient(this).passiveMonitoringClient }
  private val lines = mutableMapOf<String, TextView>()

  private var falls = 0

  private val callback = object : PassiveListenerCallback {
    override fun onRegistered() = show("callback", "registered")
    override fun onRegistrationFailed(throwable: Throwable) = show("callback", describe(throwable))
    override fun onUserActivityInfoReceived(info: UserActivityInfo) = show("doing", info.userActivityState.name)
    override fun onHealthEventReceived(event: HealthEvent) {
      if (event.type == HealthEvent.Type.FALL_DETECTED) show("falls", "${++falls}")
    }
    override fun onPermissionLost() = show("callback", "permission lost")
    override fun onNewDataPointsReceived(dataPoints: DataPointContainer) {
      dataPoints.getData(DataType.HEART_RATE_BPM).lastOrNull()?.let { show("heart", "%.0f".format(it.value)) }
      dataPoints.getData(DataType.STEPS).lastOrNull()?.let { show("steps", "+${it.value}") }
      dataPoints.getData(DataType.DISTANCE_DAILY).lastOrNull()?.let { show("walked", "%.0f m today".format(it.value)) }
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    shown = this
    val column = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER
    }
    for (name in listOf("can", "said", "callback", "doing", "falls", "heart", "steps", "walked", "service", "goal")) {
      lines[name] = TextView(this).apply { textSize = 8f }.also(column::addView)
    }
    column.addView(row("Listen" to {
      client.setPassiveListenerCallback(PassiveListenerConfig(setOf(DataType.HEART_RATE_BPM, DataType.STEPS, DataType.DISTANCE_DAILY),
        true, emptySet(), setOf(HealthEvent.Type.FALL_DETECTED)), callback)
      null
    }, "Unknown" to {
      client.setPassiveListenerCallback(PassiveListenerConfig(setOf(DataType.VO2_MAX), false, emptySet(), emptySet()), callback)
      null
    }, "Quiet" to client::clearPassiveListenerCallbackAsync))
    column.addView(row("Serve" to {
      client.setPassiveListenerServiceAsync(PassiveService::class.java, PassiveListenerConfig(setOf(DataType.STEPS_DAILY), false,
        setOf(PassiveGoal(DataTypeCondition(DataType.STEPS_DAILY, 1000L, ComparisonType.GREATER_THAN_OR_EQUAL))), emptySet()))
    }, "Flush" to client::flushAsync, "Clear" to client::clearPassiveListenerServiceAsync))
    setContentView(column)

    val capabilities = client.getCapabilitiesAsync()
    capabilities.addListener({
      show("can", runCatching {
        val can = capabilities.get()
        "${can.supportedDataTypesPassiveMonitoring.size} types, goals ${can.supportedDataTypesPassiveGoals.size}, " +
          "events ${can.supportedHealthEventTypes.size}, states ${can.supportedUserActivityStates.size}"
      }.getOrElse(::describe))
    }, mainExecutor)
  }

  override fun onDestroy() {
    shown = null
    super.onDestroy()
  }

  /** Buttons that each make one call and show whether it succeeded, where the call says. */
  private fun row(vararg calls: Pair<String, () -> ListenableFuture<Void>?>) = LinearLayout(this).apply {
    gravity = Gravity.CENTER
    for ((label, call) in calls) {
      addView(Button(context).apply {
        text = label
        textSize = 8f
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setOnClickListener {
          val done = call() ?: return@setOnClickListener
          done.addListener({ show("said", "$label " + runCatching { done.get(); "ok" }.getOrElse(::describe)) }, mainExecutor)
        }
      }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
  }

  fun show(name: String, value: String) = runOnUiThread { lines.getValue(name).text = "$name $value" }

  private fun describe(t: Throwable): String = (t.cause ?: t).let { "${it.javaClass.simpleName} ${it.message}" }

  companion object {
    var shown: PassiveActivity? = null
  }
}
