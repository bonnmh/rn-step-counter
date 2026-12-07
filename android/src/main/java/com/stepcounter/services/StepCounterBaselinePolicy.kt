package com.stepcounter.services

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.max

/**
 * Persisted hardware `TYPE_STEP_COUNTER` session checkpoint.
 * `lastUpdatedMs == 0L` denotes a legacy v2.0.0 checkpoint written before
 * wall-clock update timestamps were recorded.
 */
data class PersistedStepSession(
  val startDateMs: Long,
  val bootCount: Long,
  val baseline: Double,
  val lastRaw: Double,
  val offset: Double,
  val lastUpdatedMs: Long = 0L,
)

enum class PendingBaselineMode {
  NONE,
  ANCHOR_FIRST_RAW,
  POST_BOOT_ZERO,
  CARRY_OVER_PREVIOUS_RAW,
}

data class RestoredSessionPlan(
  val baseline: Double?,
  val accumulatedOffset: Double,
  val initialSteps: Double,
  val pendingMode: PendingBaselineMode,
  val previousLastRaw: Double = 0.0,
  val previousLastUpdatedMs: Long = 0L,
  val lastReadingWallMs: Long = 0L,
  val hasPersistedCurrentSession: Boolean = false,
)

/**
 * Pure policy helpers for restoring and advancing `TYPE_STEP_COUNTER` daily baselines
 * across local midnight, device reboots, DST transitions, and minor timezone shifts.
 */
object StepCounterBaselinePolicy {
  const val UNKNOWN_BOOT_COUNT = -1L
  const val MAX_STEPS_PER_SECOND = 5.0
  const val MIN_PLAUSIBLE_BURST_STEPS = 500.0
  const val MAX_LEGACY_CARRY_OVER_STEPS = 200_000.0
  const val MIN_PREVIOUS_DAY_SPAN_MS = 20L * 60L * 60L * 1000L
  const val MAX_PREVIOUS_DAY_SPAN_MS = 28L * 60L * 60L * 1000L
  const val TIMEZONE_OFFSET_QUANTUM_MS = 15L * 60L * 1000L
  const val BOOT_TIME_DRIFT_MARGIN_MS = 60_000L

  fun startOfLocalDay(
    timestampMs: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
  ): Long =
    Calendar.getInstance(timeZone).apply {
      timeInMillis = timestampMs
      set(Calendar.HOUR_OF_DAY, 0)
      set(Calendar.MINUTE, 0)
      set(Calendar.SECOND, 0)
      set(Calendar.MILLISECOND, 0)
    }.timeInMillis

  fun isStartOfLocalDay(
    timestampMs: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
  ): Boolean = timestampMs > 0L && startOfLocalDay(timestampMs, timeZone) == timestampMs

  fun isImmediatelyPreviousLocalDay(
    previousStartMs: Long,
    targetStartMs: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
  ): Boolean {
    if (previousStartMs <= 0L || previousStartMs >= targetStartMs) {
      return false
    }
    val prevMidnight =
      Calendar.getInstance(timeZone).apply {
        timeInMillis = startOfLocalDay(targetStartMs, timeZone)
        add(Calendar.DAY_OF_MONTH, -1)
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
      }.timeInMillis
    if (previousStartMs == prevMidnight) {
      return true
    }
    val spanMs = targetStartMs - previousStartMs
    return spanMs in MIN_PREVIOUS_DAY_SPAN_MS..MAX_PREVIOUS_DAY_SPAN_MS &&
      previousStartMs % TIMEZONE_OFFSET_QUANTUM_MS == 0L
  }

  fun hasRolledPastSessionDay(
    sessionStartDateMs: Long,
    startedAsTodayDailySession: Boolean,
    nowWallMs: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
  ): Boolean {
    if (!startedAsTodayDailySession) {
      return false
    }
    return startOfLocalDay(nowWallMs, timeZone) > sessionStartDateMs
  }

  fun planRestore(
    targetStartDateMs: Long,
    sessions: List<PersistedStepSession>,
    currentBootCount: Long,
    nowWallMs: Long,
    elapsedRealtimeMs: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
  ): RestoredSessionPlan {
    val bootTimeMs =
      if (elapsedRealtimeMs >= 0L) nowWallMs - elapsedRealtimeMs else Long.MIN_VALUE

    val exact = sessions.firstOrNull { it.startDateMs == targetStartDateMs }
    if (exact != null) {
      val safeOffset = exact.offset.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
      val safeBaseline = exact.baseline.takeIf { it.isFinite() && it >= 0.0 }
      val safeLastRaw = exact.lastRaw.takeIf { it.isFinite() && it >= 0.0 }
      val deltaSteps =
        if (safeBaseline != null && safeLastRaw != null) {
          (safeLastRaw - safeBaseline).coerceAtLeast(0.0)
        } else {
          0.0
        }
      val savedSteps = (safeOffset + deltaSteps).coerceAtLeast(0.0)
      val rebooted =
        exact.bootCount != UNKNOWN_BOOT_COUNT &&
          currentBootCount != UNKNOWN_BOOT_COUNT &&
          currentBootCount != exact.bootCount

      if (rebooted) {
        val mode =
          if (bootTimeMs >= targetStartDateMs) {
            PendingBaselineMode.POST_BOOT_ZERO
          } else {
            PendingBaselineMode.ANCHOR_FIRST_RAW
          }
        return RestoredSessionPlan(
          baseline = null,
          accumulatedOffset = savedSteps,
          initialSteps = savedSteps,
          pendingMode = mode,
          lastReadingWallMs = exact.lastUpdatedMs.coerceAtLeast(0L),
          hasPersistedCurrentSession = true,
        )
      }

      return RestoredSessionPlan(
        baseline = safeBaseline,
        accumulatedOffset = safeOffset,
        initialSteps = savedSteps,
        pendingMode =
          if (safeBaseline != null) {
            PendingBaselineMode.NONE
          } else {
            PendingBaselineMode.ANCHOR_FIRST_RAW
          },
        lastReadingWallMs = exact.lastUpdatedMs.coerceAtLeast(0L),
        hasPersistedCurrentSession = true,
      )
    }

    // Leave mid-day ad-hoc callers (e.g. workout timers) strictly anchored at first sample.
    if (!isStartOfLocalDay(targetStartDateMs, timeZone)) {
      return RestoredSessionPlan(
        baseline = null,
        accumulatedOffset = 0.0,
        initialSteps = 0.0,
        pendingMode = PendingBaselineMode.ANCHOR_FIRST_RAW,
        hasPersistedCurrentSession = false,
      )
    }

    // Guard manual clock roll-forward: if an earlier day's checkpoint shares the current boot,
    // the hardware counter still includes prior-day steps and must not use 0.0 as baseline.
    val priorSessionSharesBoot =
      currentBootCount != UNKNOWN_BOOT_COUNT &&
        sessions.any { it.startDateMs < targetStartDateMs && it.bootCount == currentBootCount }

    if (bootTimeMs >= targetStartDateMs && !priorSessionSharesBoot) {
      return RestoredSessionPlan(
        baseline = null,
        accumulatedOffset = 0.0,
        initialSteps = 0.0,
        pendingMode = PendingBaselineMode.POST_BOOT_ZERO,
        hasPersistedCurrentSession = false,
      )
    }

    val previousDay =
      sessions
        .asSequence()
        .filter { it.lastRaw.isFinite() && it.lastRaw >= 0.0 }
        .filter { isImmediatelyPreviousLocalDay(it.startDateMs, targetStartDateMs, timeZone) }
        .filter { hasSameBootSession(it, currentBootCount, nowWallMs, elapsedRealtimeMs) }
        .maxWithOrNull(
          compareBy<PersistedStepSession>({ it.lastUpdatedMs }, { it.lastRaw }, { it.startDateMs }),
        )

    if (previousDay != null) {
      return RestoredSessionPlan(
        baseline = null,
        accumulatedOffset = 0.0,
        initialSteps = 0.0,
        pendingMode = PendingBaselineMode.CARRY_OVER_PREVIOUS_RAW,
        previousLastRaw = previousDay.lastRaw,
        previousLastUpdatedMs = previousDay.lastUpdatedMs.coerceAtLeast(0L),
        hasPersistedCurrentSession = false,
      )
    }

    return RestoredSessionPlan(
      baseline = null,
      accumulatedOffset = 0.0,
      initialSteps = 0.0,
      pendingMode = PendingBaselineMode.ANCHOR_FIRST_RAW,
      hasPersistedCurrentSession = false,
    )
  }

  fun resolveFirstReading(
    plan: RestoredSessionPlan,
    rawSteps: Double,
    nowWallMs: Long,
    elapsedRealtimeMs: Long,
  ): Double =
    when (plan.pendingMode) {
      PendingBaselineMode.NONE -> plan.baseline ?: rawSteps
      PendingBaselineMode.ANCHOR_FIRST_RAW -> rawSteps
      PendingBaselineMode.POST_BOOT_ZERO -> {
        if (elapsedRealtimeMs >= 0L && rawSteps <= maxPlausibleSteps(elapsedRealtimeMs)) {
          0.0
        } else {
          rawSteps
        }
      }
      PendingBaselineMode.CARRY_OVER_PREVIOUS_RAW -> {
        val prevRaw = plan.previousLastRaw
        if (!prevRaw.isFinite() || prevRaw < 0.0 || rawSteps < prevRaw) {
          rawSteps
        } else {
          val delta = rawSteps - prevRaw
          val maxDelta =
            if (plan.previousLastUpdatedMs > 0L) {
              val elapsedMs = (nowWallMs - plan.previousLastUpdatedMs).coerceAtLeast(0L)
              maxPlausibleSteps(elapsedMs)
            } else {
              MAX_LEGACY_CARRY_OVER_STEPS
            }
          if (delta <= maxDelta) prevRaw else rawSteps
        }
      }
    }

  /**
   * Decide the replacement baseline when `rawSteps < currentBaseline` during an active session.
   * Only credits post-boot steps from `0.0` when `bootTimeMs` proves a device reboot occurred
   * at or after both the session start and the last recorded reading (protects against
   * non-reboot OEM sensor HAL glitches when `BOOT_COUNT` is unavailable).
   */
  fun resolveMidSessionResetBaseline(
    sessionStartDateMs: Long,
    lastReadingWallMs: Long,
    rawSteps: Double,
    nowWallMs: Long,
    elapsedRealtimeMs: Long,
  ): Double {
    if (elapsedRealtimeMs < 0L || lastReadingWallMs <= 0L) {
      return rawSteps
    }
    val bootTimeMs = nowWallMs - elapsedRealtimeMs
    val bootedAfterLastReading =
      bootTimeMs >= sessionStartDateMs && bootTimeMs >= lastReadingWallMs
    return if (bootedAfterLastReading && rawSteps <= maxPlausibleSteps(elapsedRealtimeMs)) {
      0.0
    } else {
      rawSteps
    }
  }

  private fun hasSameBootSession(
    previous: PersistedStepSession,
    currentBootCount: Long,
    nowWallMs: Long,
    elapsedRealtimeMs: Long,
  ): Boolean {
    if (previous.bootCount != UNKNOWN_BOOT_COUNT && currentBootCount != UNKNOWN_BOOT_COUNT) {
      return previous.bootCount == currentBootCount
    }
    if (previous.lastUpdatedMs <= 0L || elapsedRealtimeMs < 0L) {
      return false
    }
    val bootTimeMs = nowWallMs - elapsedRealtimeMs
    return bootTimeMs <= previous.lastUpdatedMs - BOOT_TIME_DRIFT_MARGIN_MS
  }

  internal fun maxPlausibleSteps(elapsedMs: Long): Double {
    val elapsedSeconds = elapsedMs.coerceAtLeast(0L) / 1000.0
    return max(MIN_PLAUSIBLE_BURST_STEPS, elapsedSeconds * MAX_STEPS_PER_SECOND)
  }
}
