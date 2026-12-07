package com.stepcounter.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class StepCounterBaselinePolicyTest {
  private val hcmTz = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
  private val nyTz = TimeZone.getTimeZone("America/New_York")
  private val sgTz = TimeZone.getTimeZone("Asia/Singapore")
  private val indiaTz = TimeZone.getTimeZone("Asia/Kolkata")

  private fun localMs(
    tz: TimeZone,
    year: Int,
    month1Based: Int,
    day: Int,
    hour: Int = 0,
    minute: Int = 0,
    second: Int = 0,
    ms: Int = 0,
  ): Long =
    Calendar.getInstance(tz).apply {
      set(Calendar.YEAR, year)
      set(Calendar.MONTH, month1Based - 1)
      set(Calendar.DAY_OF_MONTH, day)
      set(Calendar.HOUR_OF_DAY, hour)
      set(Calendar.MINUTE, minute)
      set(Calendar.SECOND, second)
      set(Calendar.MILLISECOND, ms)
    }.timeInMillis

  @Test
  fun sameDayReopenRestoresExactBaselineAndAccumulatedSteps() {
    val day1Start = localMs(hcmTz, 2026, 12, 6)
    val nowMs = localMs(hcmTz, 2026, 12, 6, 18, 0)
    val elapsedMs = 48L * 3_600_000L
    val sessions =
      listOf(
        PersistedStepSession(
          startDateMs = day1Start,
          bootCount = 12L,
          baseline = 50_000.0,
          lastRaw = 52_340.0,
          offset = 0.0,
          lastUpdatedMs = localMs(hcmTz, 2026, 12, 6, 12, 0),
        ),
      )

    val plan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = day1Start,
        sessions = sessions,
        currentBootCount = 12L,
        nowWallMs = nowMs,
        elapsedRealtimeMs = elapsedMs,
        timeZone = hcmTz,
      )

    assertEquals(PendingBaselineMode.NONE, plan.pendingMode)
    assertEquals(50_000.0, plan.baseline!!, 0.0)
    assertEquals(2_340.0, plan.initialSteps, 0.0)
    assertTrue(plan.hasPersistedCurrentSession)
  }

  @Test
  fun nextDayCarryOverRecoversStepsWalkedBeforeFirstOpen() {
    val day1Start = localMs(hcmTz, 2026, 12, 6)
    val day2Start = localMs(hcmTz, 2026, 12, 7)
    val day1Updated = localMs(hcmTz, 2026, 12, 6, 20, 0)
    val day2Open = localMs(hcmTz, 2026, 12, 7, 19, 0)
    val elapsedMs = 72L * 3_600_000L
    val sessions =
      listOf(
        PersistedStepSession(
          startDateMs = day1Start,
          bootCount = 12L,
          baseline = 48_000.0,
          lastRaw = 50_000.0,
          offset = 0.0,
          lastUpdatedMs = day1Updated,
        ),
      )

    val plan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = day2Start,
        sessions = sessions,
        currentBootCount = 12L,
        nowWallMs = day2Open,
        elapsedRealtimeMs = elapsedMs,
        timeZone = hcmTz,
      )

    assertEquals(PendingBaselineMode.CARRY_OVER_PREVIOUS_RAW, plan.pendingMode)
    assertNull(plan.baseline)
    assertEquals(50_000.0, plan.previousLastRaw, 0.0)
    assertFalse(plan.hasPersistedCurrentSession)

    val resolved =
      StepCounterBaselinePolicy.resolveFirstReading(
        plan = plan,
        rawSteps = 55_000.0,
        nowWallMs = day2Open,
        elapsedRealtimeMs = elapsedMs,
      )
    assertEquals(50_000.0, resolved, 0.0)
    assertEquals(5_000.0, 55_000.0 - resolved, 0.0)
  }

  @Test
  fun legacyV2SessionWithoutLastUpdatedMsStillCarriesOverSafely() {
    val day1Start = localMs(hcmTz, 2026, 12, 6)
    val day2Start = localMs(hcmTz, 2026, 12, 7)
    val day2Open = localMs(hcmTz, 2026, 12, 7, 9, 0)
    val elapsedMs = 72L * 3_600_000L
    val sessions =
      listOf(
        PersistedStepSession(
          startDateMs = day1Start,
          bootCount = 7L,
          baseline = 10_000.0,
          lastRaw = 12_000.0,
          offset = 0.0,
          lastUpdatedMs = 0L,
        ),
      )

    val plan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = day2Start,
        sessions = sessions,
        currentBootCount = 7L,
        nowWallMs = day2Open,
        elapsedRealtimeMs = elapsedMs,
        timeZone = hcmTz,
      )

    assertEquals(PendingBaselineMode.CARRY_OVER_PREVIOUS_RAW, plan.pendingMode)
    assertEquals(
      12_000.0,
      StepCounterBaselinePolicy.resolveFirstReading(plan, 16_500.0, day2Open, elapsedMs),
      0.0,
    )
    // Reject absurd corrupted spike above legacy cap (200,000 steps).
    assertEquals(
      262_000.0,
      StepCounterBaselinePolicy.resolveFirstReading(plan, 262_000.0, day2Open, elapsedMs),
      0.0,
    )
  }

  @Test
  fun dstSpringForward23HourAndFallBack25HourDaysCarryOver() {
    val springPrev = localMs(nyTz, 2026, 3, 8)
    val springNext = localMs(nyTz, 2026, 3, 9)
    assertEquals(23L * 3_600_000L, springNext - springPrev)
    assertTrue(StepCounterBaselinePolicy.isImmediatelyPreviousLocalDay(springPrev, springNext, nyTz))

    val fallPrev = localMs(nyTz, 2026, 11, 1)
    val fallNext = localMs(nyTz, 2026, 11, 2)
    assertEquals(25L * 3_600_000L, fallNext - fallPrev)
    assertTrue(StepCounterBaselinePolicy.isImmediatelyPreviousLocalDay(fallPrev, fallNext, nyTz))
  }

  @Test
  fun timezoneFlightBetweenUtc7AndUtc8OrUtc530CarriesOver() {
    val prevHcm = localMs(hcmTz, 2026, 12, 6)
    val nextSg = localMs(sgTz, 2026, 12, 7)
    assertEquals(23L * 3_600_000L, nextSg - prevHcm)
    assertTrue(StepCounterBaselinePolicy.isImmediatelyPreviousLocalDay(prevHcm, nextSg, sgTz))

    val nextIndia = localMs(indiaTz, 2026, 12, 7)
    assertEquals((25L * 60L + 30L) * 60_000L, nextIndia - prevHcm)
    assertTrue(StepCounterBaselinePolicy.isImmediatelyPreviousLocalDay(prevHcm, nextIndia, indiaTz))
  }

  @Test
  fun randomMillisecondMidDayTimerYesterdayIsRejectedForTzWindow() {
    val randomTimer = localMs(hcmTz, 2026, 12, 6, 2, 13, 45, 678)
    val day2Start = localMs(hcmTz, 2026, 12, 7)
    assertFalse(StepCounterBaselinePolicy.isImmediatelyPreviousLocalDay(randomTimer, day2Start, hcmTz))
  }

  @Test
  fun twoOrMoreDayGapDoesNotDumpMultiDayStepsIntoToday() {
    val day1Start = localMs(hcmTz, 2026, 12, 5)
    val day3Start = localMs(hcmTz, 2026, 12, 7)
    val day3Open = localMs(hcmTz, 2026, 12, 7, 10, 0)
    val elapsedMs = 96L * 3_600_000L
    val sessions =
      listOf(
        PersistedStepSession(
          startDateMs = day1Start,
          bootCount = 12L,
          baseline = 40_000.0,
          lastRaw = 45_000.0,
          offset = 0.0,
          lastUpdatedMs = localMs(hcmTz, 2026, 12, 5, 21, 0),
        ),
      )

    val plan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = day3Start,
        sessions = sessions,
        currentBootCount = 12L,
        nowWallMs = day3Open,
        elapsedRealtimeMs = elapsedMs,
        timeZone = hcmTz,
      )

    assertEquals(PendingBaselineMode.ANCHOR_FIRST_RAW, plan.pendingMode)
    assertEquals(
      62_000.0,
      StepCounterBaselinePolicy.resolveFirstReading(plan, 62_000.0, day3Open, elapsedMs),
      0.0,
    )
  }

  @Test
  fun midDayAdHocCallerStaysAnchoredAtFirstRawSample() {
    val day1Start = localMs(hcmTz, 2026, 12, 6)
    val workoutStart = localMs(hcmTz, 2026, 12, 7, 17, 30, 12)
    val elapsedMs = 4L * 3_600_000L
    val sessions =
      listOf(
        PersistedStepSession(
          startDateMs = day1Start,
          bootCount = 12L,
          baseline = 1_000.0,
          lastRaw = 2_000.0,
          offset = 0.0,
          lastUpdatedMs = localMs(hcmTz, 2026, 12, 6, 20, 0),
        ),
      )

    val plan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = workoutStart,
        sessions = sessions,
        currentBootCount = 12L,
        nowWallMs = workoutStart + 1_000L,
        elapsedRealtimeMs = elapsedMs,
        timeZone = hcmTz,
      )

    assertEquals(PendingBaselineMode.ANCHOR_FIRST_RAW, plan.pendingMode)
    assertEquals(
      4_500.0,
      StepCounterBaselinePolicy.resolveFirstReading(plan, 4_500.0, workoutStart + 1_000L, elapsedMs),
      0.0,
    )
  }

  @Test
  fun sameDayRebootRecoversPostBootStepsOnTopOfSavedOffset() {
    val todayStart = localMs(hcmTz, 2026, 12, 7)
    val reopenMs = localMs(hcmTz, 2026, 12, 7, 15, 0)
    // Booted at 12:00 today (3 hours before reopen)
    val elapsedMs = 3L * 3_600_000L
    val sessions =
      listOf(
        PersistedStepSession(
          startDateMs = todayStart,
          bootCount = 10L,
          baseline = 50_000.0,
          lastRaw = 52_000.0,
          offset = 0.0,
          lastUpdatedMs = localMs(hcmTz, 2026, 12, 7, 9, 0),
        ),
      )

    val plan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = todayStart,
        sessions = sessions,
        currentBootCount = 11L,
        nowWallMs = reopenMs,
        elapsedRealtimeMs = elapsedMs,
        timeZone = hcmTz,
      )

    assertEquals(PendingBaselineMode.POST_BOOT_ZERO, plan.pendingMode)
    assertEquals(2_000.0, plan.accumulatedOffset, 0.0)
    assertEquals(2_000.0, plan.initialSteps, 0.0)
    assertEquals(
      0.0,
      StepCounterBaselinePolicy.resolveFirstReading(plan, 1_500.0, reopenMs, elapsedMs),
      0.0,
    )
  }

  @Test
  fun firstEverInstallAfterSameDayBootCreditsPostBootSteps() {
    val todayStart = localMs(hcmTz, 2026, 12, 7)
    val openMs = localMs(hcmTz, 2026, 12, 7, 19, 0)
    // Booted at 07:00 today (12 hours before open)
    val elapsedMs = 12L * 3_600_000L

    val plan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = todayStart,
        sessions = emptyList(),
        currentBootCount = 5L,
        nowWallMs = openMs,
        elapsedRealtimeMs = elapsedMs,
        timeZone = hcmTz,
      )

    assertEquals(PendingBaselineMode.POST_BOOT_ZERO, plan.pendingMode)
    assertEquals(
      0.0,
      StepCounterBaselinePolicy.resolveFirstReading(plan, 4_200.0, openMs, elapsedMs),
      0.0,
    )
  }

  @Test
  fun manualClockRollForwardDoesNotUsePostBootZeroWhenPriorSessionSharesBoot() {
    val day1Start = localMs(hcmTz, 2026, 12, 6)
    val day2Start = localMs(hcmTz, 2026, 12, 7)
    // Device actually booted 2h ago, user jumped wall clock forward into Day 2.
    val fakeDay2Now = localMs(hcmTz, 2026, 12, 7, 10, 0)
    val elapsedMs = 2L * 3_600_000L
    val sessions =
      listOf(
        PersistedStepSession(
          startDateMs = day1Start,
          bootCount = 10L,
          baseline = 0.0,
          lastRaw = 5_000.0,
          offset = 0.0,
          lastUpdatedMs = localMs(hcmTz, 2026, 12, 6, 9, 55),
        ),
      )

    val plan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = day2Start,
        sessions = sessions,
        currentBootCount = 10L,
        nowWallMs = fakeDay2Now,
        elapsedRealtimeMs = elapsedMs,
        timeZone = hcmTz,
      )

    assertEquals(PendingBaselineMode.CARRY_OVER_PREVIOUS_RAW, plan.pendingMode)
    assertEquals(
      5_000.0,
      StepCounterBaselinePolicy.resolveFirstReading(plan, 5_000.0, fakeDay2Now, elapsedMs),
      0.0,
    )
  }

  @Test
  fun nonVolatileOemHalSpikeAfterBootIsRejected() {
    val todayStart = localMs(hcmTz, 2026, 12, 7)
    val openMs = localMs(hcmTz, 2026, 12, 7, 8, 0, 10)
    val elapsedMs = 10_000L // 10 seconds after boot -> max 500 burst steps

    val plan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = todayStart,
        sessions = emptyList(),
        currentBootCount = 9L,
        nowWallMs = openMs,
        elapsedRealtimeMs = elapsedMs,
        timeZone = hcmTz,
      )

    assertEquals(PendingBaselineMode.POST_BOOT_ZERO, plan.pendingMode)
    assertEquals(
      950_000.0,
      StepCounterBaselinePolicy.resolveFirstReading(plan, 950_000.0, openMs, elapsedMs),
      0.0,
    )
  }

  @Test
  fun carryOverRejectsRegressedRawAndImplausibleSpike() {
    val day1Start = localMs(hcmTz, 2026, 12, 6)
    val day2Start = localMs(hcmTz, 2026, 12, 7)
    val day1Updated = localMs(hcmTz, 2026, 12, 6, 23, 59, 50)
    val day2Open = localMs(hcmTz, 2026, 12, 7, 0, 0, 10) // 20s later -> max 500 steps
    val elapsedMs = 72L * 3_600_000L
    val sessions =
      listOf(
        PersistedStepSession(
          startDateMs = day1Start,
          bootCount = 12L,
          baseline = 10_000.0,
          lastRaw = 15_000.0,
          offset = 0.0,
          lastUpdatedMs = day1Updated,
        ),
      )

    val plan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = day2Start,
        sessions = sessions,
        currentBootCount = 12L,
        nowWallMs = day2Open,
        elapsedRealtimeMs = elapsedMs,
        timeZone = hcmTz,
      )

    // Counter regressed below yesterday's lastRaw -> anchor cleanly at rawSteps
    assertEquals(
      1_200.0,
      StepCounterBaselinePolicy.resolveFirstReading(plan, 1_200.0, day2Open, elapsedMs),
      0.0,
    )
    // Implausible +10,000 steps in 20 seconds -> anchor cleanly at rawSteps
    assertEquals(
      25_000.0,
      StepCounterBaselinePolicy.resolveFirstReading(plan, 25_000.0, day2Open, elapsedMs),
      0.0,
    )
  }

  @Test
  fun unknownBootCountFallsBackToMonotonicBootTimeCheck() {
    val day1Start = localMs(hcmTz, 2026, 12, 6)
    val day2Start = localMs(hcmTz, 2026, 12, 7)
    val day1Updated = localMs(hcmTz, 2026, 12, 6, 20, 0)
    val day2Open = localMs(hcmTz, 2026, 12, 7, 8, 0)
    val sessions =
      listOf(
        PersistedStepSession(
          startDateMs = day1Start,
          bootCount = StepCounterBaselinePolicy.UNKNOWN_BOOT_COUNT,
          baseline = 1_000.0,
          lastRaw = 3_000.0,
          offset = 0.0,
          lastUpdatedMs = day1Updated,
        ),
      )

    // Booted 48h ago (well before day1Updated) -> safe to carry over.
    val sameBootPlan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = day2Start,
        sessions = sessions,
        currentBootCount = StepCounterBaselinePolicy.UNKNOWN_BOOT_COUNT,
        nowWallMs = day2Open,
        elapsedRealtimeMs = 48L * 3_600_000L,
        timeZone = hcmTz,
      )
    assertEquals(PendingBaselineMode.CARRY_OVER_PREVIOUS_RAW, sameBootPlan.pendingMode)

    // Booted 10h ago (22:00 on Day 1, after day1Updated 20:00, before day2Start) -> rebooted overnight!
    val rebootedOvernightPlan =
      StepCounterBaselinePolicy.planRestore(
        targetStartDateMs = day2Start,
        sessions = sessions,
        currentBootCount = StepCounterBaselinePolicy.UNKNOWN_BOOT_COUNT,
        nowWallMs = day2Open,
        elapsedRealtimeMs = 10L * 3_600_000L,
        timeZone = hcmTz,
      )
    assertEquals(PendingBaselineMode.ANCHOR_FIRST_RAW, rebootedOvernightPlan.pendingMode)
  }

  @Test
  fun midSessionResetCreditsZeroOnlyWhenRebootedAfterLastReading() {
    val todayStart = localMs(hcmTz, 2026, 12, 7)
    val lastReading = localMs(hcmTz, 2026, 12, 7, 9, 0)
    val nowMs = localMs(hcmTz, 2026, 12, 7, 15, 0)

    // Rebooted at 12:00 (after lastReading 09:00 and after todayStart) -> credit 0.0 baseline.
    assertEquals(
      0.0,
      StepCounterBaselinePolicy.resolveMidSessionResetBaseline(
        sessionStartDateMs = todayStart,
        lastReadingWallMs = lastReading,
        rawSteps = 1_500.0,
        nowWallMs = nowMs,
        elapsedRealtimeMs = 3L * 3_600_000L,
      ),
      0.0,
    )

    // Booted at 07:00 (before lastReading 09:00) -> non-reboot HAL glitch must NOT double-count.
    assertEquals(
      990.0,
      StepCounterBaselinePolicy.resolveMidSessionResetBaseline(
        sessionStartDateMs = todayStart,
        lastReadingWallMs = lastReading,
        rawSteps = 990.0,
        nowWallMs = nowMs,
        elapsedRealtimeMs = 8L * 3_600_000L,
      ),
      0.0,
    )
  }

  @Test
  fun hasRolledPastSessionDayProtectsDailySessionsAcrossMidnightOnly() {
    val day1Start = localMs(hcmTz, 2026, 12, 6)
    val day1Late = localMs(hcmTz, 2026, 12, 6, 23, 59, 59)
    val day2Early = localMs(hcmTz, 2026, 12, 7, 0, 0, 1)

    assertFalse(StepCounterBaselinePolicy.hasRolledPastSessionDay(day1Start, true, day1Late, hcmTz))
    assertTrue(StepCounterBaselinePolicy.hasRolledPastSessionDay(day1Start, true, day2Early, hcmTz))
    assertFalse(StepCounterBaselinePolicy.hasRolledPastSessionDay(day1Start, false, day2Early, hcmTz))
  }
}
