package siatelemetryplugin.ui;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.project.Project;
import com.intellij.ui.components.JBLabel;
import com.intellij.util.ui.FormBuilder;
import com.intellij.util.ui.JBUI;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.service.WellbeingStatusHolder;
import siatelemetryplugin.state.TelemetrySessionState;

import javax.swing.*;
import java.awt.*;

/**
 * Read-only local tool window content: satisfies the research proposal's
 * "local developer visibility" requirement (Section 4.8.2).
 *
 * Deliberate scope limits (do not remove without re-reading the proposal):
 *  - Intentionally does NOT display any telemetry payload data (no raw
 *    counters, lines-of-code, clipboard counts, etc.) — only (a) whether
 *    collection is currently active for this developer, and (b) the
 *    backend-provided burnout/well-being prediction status, so a developer
 *    cannot reverse-engineer granular behavioral data about themselves from
 *    this window and the window cannot be mistaken for a payload viewer.
 *  - Performs NO local ML inference, scoring, or burnout/well-being
 *    computation. The status line is purely a passthrough of whatever (if
 *    any) short label SIA-Core returned with the last successfully
 *    delivered batch; all scoring happens server-side.
 *  - Does not duplicate Pause/Withdraw controls' confirmation flows — those
 *    remain exclusively under Tools > SIA Telemetry so withdrawal always
 *    goes through its one explicit, documented confirmation dialog.
 */
public final class TelemetryStatusPanel extends JPanel implements Disposable {

    private static final int REFRESH_INTERVAL_MS = 3_000;

    private final Project project;
    private final Timer refreshTimer;

    private final JBLabel consentValue = new JBLabel();
    private final JBLabel pausedValue = new JBLabel();
    private final JBLabel burnoutStatusValue = new JBLabel();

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
                .addLabeledComponent("Burnout prediction status (from SIA-Core):", burnoutStatusValue)
                .addComponentFillVertically(new JPanel(), 0)
                .getPanel();
        form.setBorder(JBUI.Borders.empty(10));

        JBLabel disclaimer = new JBLabel("<html><body style='width: 320px; color: gray; font-size: 10px;'>" +
                "Burnout prediction status, if shown, is computed entirely on the research " +
                "backend from previously delivered, aggregated data — this plugin performs no " +
                "local scoring and does not display any raw telemetry counters here. " +
                "Use Tools &gt; SIA Telemetry to pause collection or withdraw consent." +
                "</body></html>");
        disclaimer.setBorder(JBUI.Borders.empty(0, 10, 10, 10));

        add(header, BorderLayout.NORTH);
        add(form, BorderLayout.CENTER);
        add(disclaimer, BorderLayout.SOUTH);

        refresh();
        // Polling two volatile booleans and one atomic reference every few
        // seconds is negligible CPU/memory overhead (well under the <1% CPU
        // / <50MB heap guideline) — there is no background work, allocation,
        // or I/O here beyond formatting a couple of short strings on the EDT.
        refreshTimer = new Timer(REFRESH_INTERVAL_MS, e -> refresh());
        refreshTimer.setRepeats(true);
        refreshTimer.start();
    }

    private void refresh() {
        if (project.isDisposed()) return;

        TelemetrySessionState session = TelemetrySessionState.getInstance(project);
        WellbeingStatusHolder wellbeing = WellbeingStatusHolder.getInstance(project);

        consentValue.setText(session.isConsentGiven() ? "Yes" : "No — not participating");
        pausedValue.setText(!session.isConsentGiven() ? "Inactive (no consent)"
                : session.isPaused() ? "Paused by you" : "Active");

        String status = wellbeing.getStatusLabel();
        burnoutStatusValue.setText(status != null ? status : "Not available");
    }

    @Override
    public void dispose() {
        refreshTimer.stop();
    }
}
