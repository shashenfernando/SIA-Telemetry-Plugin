package siatelemetryplugin.service;

import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Holds locally-verifiable telemetry synchronization status (last
 * successful sync time and pending-queue size) so the local tool window
 * (see {@code siatelemetryplugin.ui.TelemetryToolWindowFactory}) can show
 * developers real, non-fabricated information about delivery state.
 *
 * Scope boundary: this plugin does NOT compute, train, or infer any
 * well-being/burnout model locally, and does NOT display an experimental
 * OLBI exhaustion/disengagement prediction here. A prior implementation
 * speculatively parsed an unverified backend response field
 * ("wellbeingStatus" / "status" / "riskLevel") and displayed it as a
 * burnout/risk label — this has been removed because the finalized
 * SIA-Core prediction response contract is not yet verified against this
 * codebase (see API_CONTRACT_CHECKLIST.md). Only verified, locally-known
 * facts (sync time, pending count) are tracked until that contract is
 * confirmed.
 */
@Service(Service.Level.PROJECT)
public final class WellbeingStatusHolder {

    private final AtomicLong lastSyncedMs = new AtomicLong(0L);
    private final AtomicInteger pendingQueueSize = new AtomicInteger(0);

    @NotNull
    public static WellbeingStatusHolder getInstance(@NotNull Project project) {
        return project.getService(WellbeingStatusHolder.class);
    }

    /** Records a confirmed, acknowledged telemetry delivery (never fabricated — only called after a real 2xx response). */
    public void recordSync(long atMs, int remainingPending) {
        lastSyncedMs.set(atMs);
        pendingQueueSize.set(Math.max(0, remainingPending));
    }

    /** Milliseconds since epoch of the last confirmed successful delivery, or 0 if none has occurred yet this session. */
    public long getLastSyncedMs() {
        return lastSyncedMs.get();
    }

    /** Number of individually-queued, not-yet-acknowledged observations as of the last known flush attempt. */
    public int getPendingQueueSize() {
        return pendingQueueSize.get();
    }
}
