package siatelemetryplugin.ui;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.project.Project;
import com.intellij.ui.components.JBLabel;
import com.intellij.util.ui.FormBuilder;
import com.intellij.util.ui.JBUI;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.service.DeveloperWellbeingService;
import siatelemetryplugin.service.DeveloperWellbeingSnapshot;
import siatelemetryplugin.service.WellbeingStatusHolder;
import siatelemetryplugin.settings.AppSettingsState;
import siatelemetryplugin.state.TelemetrySessionState;

import javax.swing.*;
import java.awt.*;
import java.util.Map;

/**
 * Read-only local tool window content: satisfies the research proposal's
 * "local developer visibility" requirement (Section 4.8.2).
 *
 * Deliberate scope limits (do not remove without re-reading the proposal):
 *  - Intentionally does NOT display any raw telemetry payload data (no raw
 *    counters, lines-of-code, clipboard counts, etc.) — only (a) whether
 *    collection is currently active for this developer, (b) local
 *    synchronization status, and (c) the verified, server-computed OLBI
 *    exhaustion/disengagement predictions (ML V6, experimental, TreeSHAP),
 *    fetched via {@link DeveloperWellbeingService}. This plugin performs NO
 *    local ML inference, scoring, or burnout/well-being computation.
 *  - When the backend reports {@code HIDDEN_PILOT_POLICY}, predictions,
 *    trends, and SHAP contributions are hidden entirely (including any
 *    previously cached values) — server-side masking is never bypassed.
 *  - Predictions are always labeled experimental, never a medical/clinical
 *    diagnosis, and no unsupported risk-threshold labels are invented here.
 *  - Does not duplicate Pause/Withdraw controls' confirmation flows — those
 *    remain exclusively under Tools > SIA Telemetry so withdrawal always
 *    goes through its one explicit, documented confirmation dialog.
 */
public final class TelemetryStatusPanel extends JPanel implements Disposable {

    private static final int REFRESH_INTERVAL_MS = 3_000;
    private static final int WELLBEING_REFRESH_INTERVAL_MS = 60_000;

    private final Project project;
    private final Timer refreshTimer;
    private final Timer wellbeingTimer;

    private final JBLabel consentValue = new JBLabel();
    private final JBLabel pausedValue = new JBLabel();
    private final JBLabel lastSyncValue = new JBLabel();
    private final JBLabel pendingValue = new JBLabel();
    private final JBLabel exhaustionValue = new JBLabel();
    private final JBLabel disengagementValue = new JBLabel();
    private final JBLabel predictionStatusValue = new JBLabel();
    private final JBLabel coverageValue = new JBLabel();
    private final JBLabel shapValue = new JBLabel();

    public TelemetryStatusPanel(@NotNull Project project) {
        super(new BorderLayout());
        this.project = project;

        JBLabel header = new JBLabel("SIA Telemetry", AllIcons.Toolwindows.ToolWindowProfiler, SwingConstants.LEFT);
        header.setBorder(JBUI.Borders.empty(10, 10, 0, 10));
        header.setFont(header.getFont().deriveFont(Font.BOLD));

        JPanel form = FormBuilder.createFormBuilder()
                .addLabeledComponent("Consent given:", consentValue)
                .addLabeledComponent("Collection status:", pausedValue)
                .addSeparator()
                .addLabeledComponent("Last synced with SIA-Core:", lastSyncValue)
                .addLabeledComponent("Pending offline observations:", pendingValue)
                .addSeparator()
                .addLabeledComponent("OLBI Exhaustion (experimental):", exhaustionValue)
                .addLabeledComponent("OLBI Disengagement (experimental):", disengagementValue)
                .addLabeledComponent("Prediction status:", predictionStatusValue)
                .addLabeledComponent("Observation coverage:", coverageValue)
                .addLabeledComponent("Top SHAP contributors:", shapValue)
                .addComponentFillVertically(new JPanel(), 0)
                .getPanel();
        form.setBorder(JBUI.Borders.empty(10));

        JBLabel disclaimer = new JBLabel("<html><body style='width: 320px; color: gray; font-size: 10px;'>" +
                "Predictions (if shown) are EXPERIMENTAL (SIA ML V6, frozen XGBoost + TreeSHAP), " +
                "not a clinical/medical diagnosis, and may be hidden by the research team's pilot " +
                "visibility policy. This plugin performs no local scoring. " +
                "Use Tools &gt; SIA Telemetry to pause collection, withdraw consent, or take the wellbeing check-in." +
                "</body></html>");
        disclaimer.setBorder(JBUI.Borders.empty(0, 10, 10, 10));

        add(header, BorderLayout.NORTH);
        add(form, BorderLayout.CENTER);
        add(disclaimer, BorderLayout.SOUTH);

        refresh();
        refreshWellbeing();
        // Polling a handful of volatile fields every few seconds is negligible
        // CPU/memory overhead (well under the <1% CPU / <50MB heap guideline)
        // — no background work, allocation, or I/O here beyond formatting a
        // couple of short strings on the EDT.
        refreshTimer = new Timer(REFRESH_INTERVAL_MS, e -> refresh());
        refreshTimer.setRepeats(true);
        refreshTimer.start();

        // Wellbeing predictions change at most every 5 minutes server-side
        // (ML V6 prediction frequency); a 60s UI refresh is more than
        // sufficient and avoids unnecessary network calls.
        wellbeingTimer = new Timer(WELLBEING_REFRESH_INTERVAL_MS, e -> refreshWellbeing());
        wellbeingTimer.setRepeats(true);
        wellbeingTimer.start();
    }

    private void refresh() {
        if (project.isDisposed()) return;

        TelemetrySessionState session = TelemetrySessionState.getInstance(project);
        WellbeingStatusHolder sync = WellbeingStatusHolder.getInstance(project);

        consentValue.setText(session.isConsentGiven() ? "Yes" : "No — not participating");
        pausedValue.setText(!session.isConsentGiven() ? "Inactive (no consent)"
                : session.isPaused() ? "Paused by you" : "Active");

        long lastSynced = sync.getLastSyncedMs();
        lastSyncValue.setText(lastSynced > 0
                ? java.time.Instant.ofEpochMilli(lastSynced).toString()
                : "Not yet synced");
        pendingValue.setText(String.valueOf(sync.getPendingQueueSize()));
    }

    /**
     * Triggers an async refresh of the cached wellbeing snapshot (never
     * blocks the EDT) and re-renders from whatever is currently cached —
     * including {@code null} (not yet fetched, fetch failed, or masked by
     * {@code HIDDEN_PILOT_POLICY}), in which case every prediction field
     * shows a neutral placeholder rather than a stale/fabricated value.
     */
    private void refreshWellbeing() {
        if (project.isDisposed()) return;

        TelemetrySessionState session = TelemetrySessionState.getInstance(project);
        if (!session.isConsentGiven()) {
            renderWellbeing(null);
            return;
        }

        String developerToken = AppSettingsState.getInstance().getDeveloperToken();
        DeveloperWellbeingService service = DeveloperWellbeingService.getInstance(project);
        service.refreshAsync(developerToken, () ->
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(() -> {
                    if (!project.isDisposed()) renderWellbeing(service.getCached());
                }));
    }

    private void renderWellbeing(DeveloperWellbeingSnapshot snapshot) {
        if (snapshot == null) {
            exhaustionValue.setText("—");
            disengagementValue.setText("—");
            predictionStatusValue.setText(DeveloperWellbeingSnapshot.NO_PREDICTION_YET);
            coverageValue.setText("—");
            shapValue.setText("—");
            return;
        }

        // Never bypass server masking: HIDDEN_PILOT_POLICY hides every
        // prediction/trend/SHAP field, even though other status fields
        // (e.g. coverage) may still be legitimately shown.
        if (snapshot.isHiddenByPolicy()) {
            exhaustionValue.setText("Hidden (pilot policy)");
            disengagementValue.setText("Hidden (pilot policy)");
            predictionStatusValue.setText(DeveloperWellbeingSnapshot.HIDDEN_PILOT_POLICY);
            shapValue.setText("Hidden (pilot policy)");
        } else {
            exhaustionValue.setText(snapshot.latestExhaustion() != null ? String.valueOf(snapshot.latestExhaustion()) : "—");
            disengagementValue.setText(snapshot.latestDisengagement() != null ? String.valueOf(snapshot.latestDisengagement()) : "—");
            predictionStatusValue.setText(snapshot.latestPredictionStatus() != null
                    ? snapshot.latestPredictionStatus() : DeveloperWellbeingSnapshot.NO_PREDICTION_YET);
            shapValue.setText(formatTopShap(snapshot.latestShapExhaustionContributions()));
        }

        coverageValue.setText(
                (snapshot.activeMinutesTodayCoverage() != null ? snapshot.activeMinutesTodayCoverage() + " active min today" : "—")
                        + (snapshot.historicalDaysAvailableCoverage() != null ? ", " + snapshot.historicalDaysAvailableCoverage() + " historical days" : ""));
    }

    @NotNull
    private static String formatTopShap(@NotNull Map<String, Double> shap) {
        if (shap.isEmpty()) return "—";
        return shap.entrySet().stream()
                .sorted((a, b) -> Double.compare(Math.abs(b.getValue()), Math.abs(a.getValue())))
                .limit(3)
                .map(e -> e.getKey() + "=" + e.getValue())
                .reduce((a, b) -> a + ", " + b)
                .orElse("—");
    }

    @Override
    public void dispose() {
        refreshTimer.stop();
        wellbeingTimer.stop();
    }
}
