package siatelemetryplugin.service;

import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds the most recent well-being status label returned by the SIA-Core
 * backend in response to a telemetry delivery, so the local tool window
 * (see {@code siatelemetryplugin.ui.TelemetryToolWindowFactory}) can display
 * it to the developer.
 *
 * Scope boundary: this plugin does NOT compute, train, or infer any
 * well-being/burnout model locally. It only stores and displays whatever
 * short status label the backend chooses to return (e.g. "low", "moderate",
 * "high" risk, or a short message) — all OLBI scoring / SHAP / ML inference
 * is performed server-side by SIA-Core, never on the client. If the backend
 * response does not contain a recognizable status field, or no batch has
 * been delivered yet, the tool window shows "Not available" rather than
 * fabricating a value.
 *
 * NOTE: the exact response contract (field name/shape) returned by SIA-Core
 * is not available to this plugin's codebase, so the parser in
 * {@link BackendHttpService} defensively looks for a small set of plausible
 * field names and otherwise leaves this holder unset. See
 * API_CONTRACT_CHECKLIST.md for the compatibility status of this field.
 */
@Service(Service.Level.PROJECT)
public final class WellbeingStatusHolder {

    private final AtomicReference<String> statusLabel = new AtomicReference<>(null);
    private final AtomicLong lastUpdatedMs = new AtomicLong(0L);

    @NotNull
    public static WellbeingStatusHolder getInstance(@NotNull Project project) {
        return project.getService(WellbeingStatusHolder.class);
    }

    /** Records a new backend-provided status label. Never called with raw code, file paths, or PII. */
    public void recordStatus(@Nullable String label) {
        if (label == null || label.isBlank()) return;
        // Defensive cap: this must only ever be a short status word/phrase,
        // never an arbitrarily large payload echoed back by a misbehaving
        // or compromised backend.
        String trimmed = label.trim();
        statusLabel.set(trimmed.length() > 80 ? trimmed.substring(0, 80) : trimmed);
        lastUpdatedMs.set(System.currentTimeMillis());
    }

    @Nullable
    public String getStatusLabel() {
        return statusLabel.get();
    }

    /** Milliseconds since epoch of the last recorded status, or 0 if none has ever been received. */
    public long getLastUpdatedMs() {
        return lastUpdatedMs.get();
    }
}
