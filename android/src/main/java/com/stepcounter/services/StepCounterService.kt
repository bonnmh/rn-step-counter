package com.stepcounter.services

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.SystemClock
import android.provider.Settings
import com.stepcounter.StepCounterModule
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone

/**
 * This class is responsible for listening to the hardware step counter sensor.
 * @param counterModule The module responsible for communicating with React Native
 * @param sensorManager The system [SensorManager]
 * @param appContext Android context used to persist session baselines across app restarts
 * @property sensorType Always [Sensor.TYPE_STEP_COUNTER]
 * @property sensorTypeString Always `"STEP_COUNTER"`
 * @property detectedSensor The detected hardware step counter sensor
 * @property currentSteps Cumulative steps counted in the active session
 */
class StepCounterService(
  counterModule: StepCounterModule,
  sensorManager: SensorManager,
  private val appContext: Context,
) : SensorListenService(counterModule, sensorManager) {
  override val sensorTypeString = "STEP_COUNTER"
  override val sensorType = Sensor.TYPE_STEP_COUNTER
  override val detectedSensor: Sensor? = sensorManager.getDefaultSensor(sensorType)

  private val stateLock = Any()
  private val prefsLock = Any()

  private var baselineSteps: Double? = null
  private var accumulatedOffset: Double = 0.0
  private var currentStepsValue: Double = 0.0
  private var pendingPlan: RestoredSessionPlan =
    RestoredSessionPlan(
      baseline = null,
      accumulatedOffset = 0.0,
      initialSteps = 0.0,
      pendingMode = PendingBaselineMode.ANCHOR_FIRST_RAW,
    )
  private var lastReadingWallMs: Long = 0L
  private var startedAsTodayDailySession: Boolean = false
  private var lastResumeRefreshElapsedMs: Long = 0L

  override var currentSteps: Double
    get() = synchronized(stateLock) { currentStepsValue }
    set(value) {
      synchronized(stateLock) { currentStepsValue = value }
    }

  private val prefs by lazy {
    appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  }

  override fun shouldEmitInitialSnapshotOnStart(): Boolean =
    synchronized(stateLock) { currentStepsValue > 0.0 }

  override fun resetSessionState() {
    val targetStartDateMs = startDate
    val nowWallMs = System.currentTimeMillis()
    val elapsedRealtimeMs = SystemClock.elapsedRealtime()
    val timeZone = TimeZone.getDefault()
    val currentBootCount = resolveBootCount()
    val sessions = loadPersistedSessions()
    val plan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = targetStartDateMs,
        sessions = sessions,
        currentBootCount = currentBootCount,
        nowWallMs = nowWallMs,
        elapsedRealtimeMs = elapsedRealtimeMs,
        timeZone = timeZone,
      )
    val isTodayDaily =
      StepCounterBaselinePolicy.isStartOfLocalDay(targetStartDateMs, timeZone) &&
        StepCounterBaselinePolicy.startOfLocalDay(nowWallMs, timeZone) == targetStartDateMs

    synchronized(stateLock) {
      pendingPlan = plan
      baselineSteps = plan.baseline
      accumulatedOffset = plan.accumulatedOffset
      currentStepsValue = plan.initialSteps
      lastReadingWallMs = plan.lastReadingWallMs
      startedAsTodayDailySession = isTodayDaily
      lastResumeRefreshElapsedMs = elapsedRealtimeMs
    }
  }

  override fun refreshListenerOnResume() {
    val nowWallMs = System.currentTimeMillis()
    val nowElapsedMs = SystemClock.elapsedRealtime()
    val timeZone = TimeZone.getDefault()
    val sessionStartDateMs = startDate

    val shouldRebind =
      synchronized(stateLock) {
        // Wait for JS midnight rollover instead of attributing next-day steps to yesterday.
        if (
          StepCounterBaselinePolicy.hasRolledPastSessionDay(
            sessionStartDateMs = sessionStartDateMs,
            startedAsTodayDailySession = startedAsTodayDailySession,
            nowWallMs = nowWallMs,
            timeZone = timeZone,
          )
        ) {
          return@synchronized false
        }
        if (nowElapsedMs - lastResumeRefreshElapsedMs < RESUME_REFRESH_THROTTLE_MS) {
          return@synchronized false
        }
        lastResumeRefreshElapsedMs = nowElapsedMs
        true
      }

    if (shouldRebind) {
      rebindListenerPreservingState()
    }
  }

  private data class PersistRequest(
    val sessionStartDateMs: Long,
    val baseline: Double,
    val lastRaw: Double,
    val offset: Double,
    val updatedAtMs: Long,
  )

  /**
   * Update the cumulative step count relative to the session baseline.
   * Persists `(startDate, bootCount, baseline, lastRaw, offset, lastUpdatedMs)` so reopening
   * the app across process restarts, local midnight, or device reboots recovers steps counted
   * by the hardware `TYPE_STEP_COUNTER` while the process was stopped.
   */
  override fun updateCurrentSteps(
    eventData: FloatArray,
    eventTimestampNs: Long,
  ): Boolean {
    if (eventData.isEmpty()) {
      return false
    }
    val rawSteps = eventData[0].toDouble()
    if (!rawSteps.isFinite() || rawSteps < 0.0) {
      return false
    }

    val sessionStartDateMs = startDate
    val nowWallMs = System.currentTimeMillis()
    val elapsedRealtimeMs = SystemClock.elapsedRealtime()
    var persistRequest: PersistRequest? = null
    var shouldEmit = false

    synchronized(stateLock) {
      val currentBaseline = baselineSteps
      if (currentBaseline == null) {
        val resolvedBaseline =
          StepCounterBaselinePolicy.resolveFirstReading(
            plan = pendingPlan,
            rawSteps = rawSteps,
            nowWallMs = nowWallMs,
            elapsedRealtimeMs = elapsedRealtimeMs,
          )
        baselineSteps = resolvedBaseline
        pendingPlan =
          pendingPlan.copy(
            baseline = resolvedBaseline,
            pendingMode = PendingBaselineMode.NONE,
            hasPersistedCurrentSession = true,
          )
        val totalSteps = accumulatedOffset + (rawSteps - resolvedBaseline).coerceAtLeast(0.0)
        if (totalSteps > currentStepsValue) {
          currentStepsValue = totalSteps
          shouldEmit = true
        }
        lastReadingWallMs = nowWallMs
        persistRequest =
          PersistRequest(
            sessionStartDateMs = sessionStartDateMs,
            baseline = resolvedBaseline,
            lastRaw = rawSteps,
            offset = accumulatedOffset,
            updatedAtMs = nowWallMs,
          )
      } else if (rawSteps < currentBaseline) {
        // Handle sensor reset / reboot while keeping monotonic session progress.
        val replacementBaseline =
          StepCounterBaselinePolicy.resolveMidSessionResetBaseline(
            sessionStartDateMs = sessionStartDateMs,
            lastReadingWallMs = lastReadingWallMs,
            rawSteps = rawSteps,
            nowWallMs = nowWallMs,
            elapsedRealtimeMs = elapsedRealtimeMs,
          )
        accumulatedOffset = currentStepsValue
        baselineSteps = replacementBaseline
        val totalSteps = accumulatedOffset + (rawSteps - replacementBaseline).coerceAtLeast(0.0)
        if (totalSteps > currentStepsValue) {
          currentStepsValue = totalSteps
          shouldEmit = true
        }
        lastReadingWallMs = nowWallMs
        persistRequest =
          PersistRequest(
            sessionStartDateMs = sessionStartDateMs,
            baseline = replacementBaseline,
            lastRaw = rawSteps,
            offset = accumulatedOffset,
            updatedAtMs = nowWallMs,
          )
      } else {
        val totalSteps = accumulatedOffset + (rawSteps - currentBaseline)
        if (totalSteps > currentStepsValue) {
          currentStepsValue = totalSteps
          lastReadingWallMs = nowWallMs
          shouldEmit = true
          persistRequest =
            PersistRequest(
              sessionStartDateMs = sessionStartDateMs,
              baseline = currentBaseline,
              lastRaw = rawSteps,
              offset = accumulatedOffset,
              updatedAtMs = nowWallMs,
            )
        }
      }
    }

    persistRequest?.let { req ->
      persistSession(
        sessionStartDateMs = req.sessionStartDateMs,
        baseline = req.baseline,
        lastRaw = req.lastRaw,
        offset = req.offset,
        updatedAtMs = req.updatedAtMs,
      )
    }
    return shouldEmit
  }

  private fun resolveBootCount(): Long =
    try {
      Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1).toLong()
    } catch (_: Throwable) {
      StepCounterBaselinePolicy.UNKNOWN_BOOT_COUNT
    }

  private fun loadPersistedSessions(): List<PersistedStepSession> {
    val rawJson = synchronized(prefsLock) { prefs.getString(KEY_SESSIONS, null) } ?: return emptyList()
    return try {
      val array = JSONArray(rawJson)
      val results = ArrayList<PersistedStepSession>(array.length())
      for (i in 0 until array.length()) {
        val item = array.optJSONObject(i) ?: continue
        val startDateMs = item.optLong("startDateMs", -1L)
        if (startDateMs <= 0L || !item.has("baselineBits") || !item.has("lastRawBits")) {
          continue
        }
        results.add(
          PersistedStepSession(
            startDateMs = startDateMs,
            bootCount = item.optLong("bootCount", StepCounterBaselinePolicy.UNKNOWN_BOOT_COUNT),
            baseline = java.lang.Double.longBitsToDouble(item.getLong("baselineBits")),
            lastRaw = java.lang.Double.longBitsToDouble(item.getLong("lastRawBits")),
            offset = java.lang.Double.longBitsToDouble(item.optLong("offsetBits", 0L)),
            lastUpdatedMs = item.optLong("lastUpdatedMs", 0L).coerceAtLeast(0L),
          ),
        )
      }
      results
    } catch (_: Throwable) {
      emptyList()
    }
  }

  private fun persistSession(
    sessionStartDateMs: Long,
    baseline: Double,
    lastRaw: Double,
    offset: Double,
    updatedAtMs: Long,
  ) {
    try {
      val bootCount = resolveBootCount()
      synchronized(prefsLock) {
        val updated = JSONArray()
        updated.put(
          JSONObject().apply {
            put("startDateMs", sessionStartDateMs)
            put("bootCount", bootCount)
            put("baselineBits", java.lang.Double.doubleToRawLongBits(baseline))
            put("lastRawBits", java.lang.Double.doubleToRawLongBits(lastRaw))
            put("offsetBits", java.lang.Double.doubleToRawLongBits(offset))
            put("lastUpdatedMs", updatedAtMs)
          },
        )

        val existingRaw = prefs.getString(KEY_SESSIONS, null)
        if (existingRaw != null) {
          val existing = JSONArray(existingRaw)
          for (i in 0 until existing.length()) {
            if (updated.length() >= MAX_PERSISTED_SESSIONS) {
              break
            }
            val item = existing.optJSONObject(i) ?: continue
            if (item.optLong("startDateMs", -1L) != sessionStartDateMs) {
              updated.put(item)
            }
          }
        }

        prefs.edit().putString(KEY_SESSIONS, updated.toString()).apply()
      }
    } catch (_: Throwable) {
      // Best-effort persistence must never disrupt live sensor updates.
    }
  }

  companion object {
    private const val PREFS_NAME = "com.blife.rnstepcounter.sessions"
    private const val KEY_SESSIONS = "step_counter_sessions_v1"
    private const val MAX_PERSISTED_SESSIONS = 7
    private const val RESUME_REFRESH_THROTTLE_MS = 2_000L
  }
}
