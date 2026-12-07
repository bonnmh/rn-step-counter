const fs = require("fs");
const path = require("path");

const servicesDir = path.resolve(
  __dirname,
  "../../android/src/main/java/com/stepcounter/services"
);

function readService(fileName) {
  return fs.readFileSync(path.join(servicesDir, fileName), "utf8");
}

describe("Android native step-counter contracts", () => {
  it("guards initial emission and refreshes listener after background pause", () => {
    const base = readService("SensorListenService.kt");

    expect(base).toContain("protected open fun shouldEmitInitialSnapshotOnStart(): Boolean = true");
    expect(base).toContain("if (isListening && shouldEmitInitialSnapshotOnStart())");
    expect(base).toContain("protected fun rebindListenerPreservingState(): Boolean");
    expect(base).toContain("override fun onHostPause()");
    expect(base).toContain("hostPaused = true");
    expect(base).toContain("refreshListenerOnResume()");
  });

  it("suppresses initial 0-step snapshot, guards midnight resume, and persists lastUpdatedMs", () => {
    const service = readService("StepCounterService.kt");

    expect(service).toContain("override fun shouldEmitInitialSnapshotOnStart(): Boolean");
    expect(service).toContain("currentStepsValue > 0.0");
    expect(service).toContain("StepCounterBaselinePolicy.planRestore(");
    expect(service).toContain("StepCounterBaselinePolicy.resolveFirstReading(");
    expect(service).toContain("StepCounterBaselinePolicy.resolveMidSessionResetBaseline(");
    expect(service).toContain("StepCounterBaselinePolicy.hasRolledPastSessionDay(");
    expect(service).toContain("rebindListenerPreservingState()");
    expect(service).toContain('put("lastUpdatedMs", updatedAtMs)');
    expect(service).toContain("MAX_PERSISTED_SESSIONS = 7");
    expect(service).toContain("RESUME_REFRESH_THROTTLE_MS = 2_000L");
  });

  it("keeps SharedPreferences writes outside stateLock", () => {
    const service = readService("StepCounterService.kt");
    const updateIdx = service.indexOf("override fun updateCurrentSteps(");
    const updateBlock = service.slice(updateIdx, service.indexOf("private fun resolveBootCount()"));
    const lockStart = updateBlock.indexOf("synchronized(stateLock)");
    const persistCall = updateBlock.indexOf("persistSession(");

    expect(lockStart).toBeGreaterThan(-1);
    expect(persistCall).toBeGreaterThan(lockStart);
    const persistRequestDispatch = updateBlock.indexOf("persistRequest?.let");
    expect(persistRequestDispatch).toBeGreaterThan(lockStart);
    expect(persistCall).toBeGreaterThan(persistRequestDispatch);
  });

  it("defines pure Kotlin baseline policy without Android framework imports", () => {
    const policy = readService("StepCounterBaselinePolicy.kt");

    expect(policy).not.toContain("import android.");
    expect(policy).toContain("CARRY_OVER_PREVIOUS_RAW");
    expect(policy).toContain("POST_BOOT_ZERO");
    expect(policy).toContain("MAX_LEGACY_CARRY_OVER_STEPS = 200_000.0");
  });
});
