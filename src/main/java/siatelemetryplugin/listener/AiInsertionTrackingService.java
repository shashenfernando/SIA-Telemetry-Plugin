package siatelemetryplugin.listener;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.RangeMarker;
import com.intellij.openapi.editor.event.CaretEvent;
import com.intellij.openapi.editor.event.CaretListener;
import com.intellij.openapi.editor.event.DocumentEvent;
import com.intellij.openapi.editor.event.DocumentListener;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.service.TelemetryCollectorService;
import siatelemetryplugin.settings.AppSettingsState;
import siatelemetryplugin.state.TelemetrySessionState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Measures ACTIVE developer inspection time of reliably-AI-attributed code
 * insertions and classifies {@code aiComprehensionStruggleCount} /
 * {@code aiPostInsertionErrorSpikes} per the research proposal. This is the
 * single source of truth for both metrics; {@link TelemetryCollectorService}
 * only holds the resulting counters.
 *
 * <h2>Design, per proposal requirement D</h2>
 * <ul>
 *   <li>Gated on reliable AI origin: only invoked from
 *       {@link AiCompletionListener} after a confirmed AI acceptance action,
 *       never from generic document heuristics.</li>
 *   <li>Measures ACTIVE inspection time: a {@link CaretListener} registered
 *       on the global editor multicaster accumulates time only while (a) the
 *       caret is within/near the tracked insertion range, (b) consecutive
 *       caret signals are no further apart than {@link #MAX_ACTIVE_GAP_MS}
 *       (anything larger is idle and excluded), and (c) the IDE application
 *       is focused (see {@link #onApplicationFocusChanged}).</li>
 *   <li>Ends the inspection window at the first subsequent document edit
 *       that overlaps the tracked range (a {@link DocumentListener} on the
 *       same multicaster).</li>
 *   <li>Computes a per-session median over PRIOR completed inspection
 *       durations (excluding the one just completed, to avoid self-bias) and
 *       classifies a struggle event only if the just-completed duration
 *       exceeds {@code median * struggleMultiplier} (configurable via
 *       {@link AppSettingsState}), and only once at least
 *       {@code aiStruggleMinSessionSamples} prior completed events exist.</li>
 *   <li>At most one struggle event is emitted per insertion (enforced by the
 *       {@code finalized} flag below) and the median/duration list is reset
 *       on session rotation, pause, consent withdrawal, project close, and
 *       app shutdown — never carried across those boundaries.</li>
 * </ul>
 *
 * <h2>Naming / reporting (requirement D.8)</h2>
 * {@code aiComprehensionStruggleCount} is a BEHAVIORAL INDICATOR: a
 * longer-than-usual active inspection was observed. It is NOT proof the
 * developer failed to understand the code, and must never be surfaced or
 * logged with that framing.
 *
 * <h2>Privacy</h2>
 * Only numeric durations/counts are retained in memory and only aggregate
 * counts leave the device (via {@code TelemetryCollectorService}). No code
 * contents, snippets, caret positions, or file paths are logged or
 * transmitted; log messages below are limited to counts.
 */
@Service(Service.Level.PROJECT)
public final class AiInsertionTrackingService implements Disposable, CaretListener, DocumentListener {

    private static final Logger LOG = Logger.getInstance(AiInsertionTrackingService.class);

    /**
     * Gaps between consecutive caret signals larger than this are treated as
     * idle (not actively inspecting) and excluded from the measured duration.
     * This is an operational detection-resolution constant (how often a
     * "still reading" signal is expected), not a research threshold — the
     * research-meaningful, calibratable parameter is the struggle multiplier
     * in {@link AppSettingsState}.
     */
    private static final long MAX_ACTIVE_GAP_MS = 15_000L;

    /**
     * Fixed 2-minute post-insertion window for {@code aiPostInsertionErrorSpikes},
     * per proposal requirement E ("within two minutes"). Intentionally
     * independent of the (unbounded-until-edit) struggle inspection window.
     */
    private static final long ERROR_SPIKE_WINDOW_MS = 2 * 60 * 1000L;

    /**
     * New-error heuristic: a jump of at least this many errors within the
     * window is treated as a spike. The compiler/analyzer does not expose
     * per-error causal attribution to a specific code change, so this is a
     * documented heuristic (temporal association only — requirement E),
     * consistent with the magnitude used by the prior implementation.
     */
    private static final int MIN_NEW_ERRORS_FOR_SPIKE = 2;

    /**
     * Safety cap: if an insertion is never followed by an edit (the
     * developer never returns to it, switches files permanently, etc.) we
     * cannot bound the inspection window the way requirement D.2 defines it
     * ("ends at the first subsequent edit"). Rather than guess a duration,
     * such stale events are discarded WITHOUT counting them into the median
     * or emitting a struggle event — a documented limitation, not a bug.
     */
    private static final long MAX_TRACKING_TTL_MS = 10 * 60 * 1000L;

    /**
     * Bounds {@link #sessionInspectionDurationsMs} so a single long-running,
     * continuously-active session (no 5-minute idle gap for hours) cannot
     * grow this list without limit. The median only needs a representative
     * recent sample, not the full history, so once this cap is reached the
     * oldest sample is dropped as each new one is added (sliding window).
     * This is a performance/memory bound, not a research-semantics change.
     */
    private static final int MAX_SESSION_SAMPLES = 200;

    private final Project project;

    /** Currently open (not yet finalized) tracked AI insertion events. */
    private final List<AiInsertionEvent> openEvents = new CopyOnWriteArrayList<>();

    /** Per-session list of completed active-inspection durations (ms), oldest first. */
    private final ConcurrentLinkedDeque<Long> sessionInspectionDurationsMs = new ConcurrentLinkedDeque<>();
    private final Object sessionLock = new Object();

    /** The {@code TelemetryCollectorService} session id this tracker's state currently belongs to. */
    private volatile String trackedSessionId;

    /** True while the IDE application is not focused — caret signals are ignored while true. */
    private volatile boolean suspendedForFocusLoss = false;

    public AiInsertionTrackingService(@NotNull Project project) {
        this.project = project;
    }

    @NotNull
    public static AiInsertionTrackingService getInstance(@NotNull Project project) {
        return Objects.requireNonNull(project.getService(AiInsertionTrackingService.class),
                "AiInsertionTrackingService is not initialized");
    }

    private boolean isActive() {
        return !project.isDisposed() && TelemetrySessionState.getInstance(project).isCollectionActive();
    }

    // ── Insertion event creation ──────────────────────────────────────────────

    /**
     * Called by {@link AiCompletionListener} immediately after a confirmed AI
     * insertion/acceptance action, with the actual inserted text range in the
     * given editor's document. Arms active-inspection and error-spike
     * tracking for this specific insertion event.
     */
    public void onAiInsertionAccepted(@NotNull com.intellij.openapi.editor.Editor editor, int startOffset, int endOffset) {
        if (!isActive()) return;
        checkSessionBoundary();

        Document document = editor.getDocument();
        int length = document.getTextLength();
        int safeStart = Math.max(0, Math.min(startOffset, length));
        int safeEnd = Math.max(safeStart, Math.min(endOffset, length));
        if (safeEnd <= safeStart) return;

        RangeMarker marker;
        try {
            marker = document.createRangeMarker(safeStart, safeEnd);
            marker.setGreedyToLeft(false);
            marker.setGreedyToRight(true);
        } catch (Exception e) {
            return;
        }

        long now = System.currentTimeMillis();
        int errorBaseline = TelemetryCollectorService.getInstance(project).getErrorCount();
        openEvents.add(new AiInsertionEvent(document, marker, now, errorBaseline));
        pruneStaleEvents();
    }

    // ── Active inspection time (CaretListener) ────────────────────────────────

    @Override
    public void caretPositionChanged(@NotNull CaretEvent event) {
        if (suspendedForFocusLoss || openEvents.isEmpty()) return;
        com.intellij.openapi.editor.Editor editor = event.getEditor();
        Project editorProject = editor.getProject();
        if (editorProject == null || !editorProject.equals(project)) return;
        if (!isActive()) return;

        Document document = editor.getDocument();
        int offset = event.getCaret() != null ? event.getCaret().getOffset() : editor.getCaretModel().getOffset();
        long now = System.currentTimeMillis();

        for (AiInsertionEvent evt : openEvents) {
            if (evt.finalized.get() || evt.document != document || !evt.rangeMarker.isValid()) continue;
            if (isNearRange(document, evt.rangeMarker, offset)) {
                evt.registerActiveSignal(now, MAX_ACTIVE_GAP_MS);
            }
        }
    }

    private boolean isNearRange(@NotNull Document document, @NotNull RangeMarker marker, int offset) {
        int length = document.getTextLength();
        int markerStart = Math.max(0, Math.min(marker.getStartOffset(), length));
        int markerEnd = Math.max(markerStart, Math.min(marker.getEndOffset(), length));
        int safeOffset = Math.max(0, Math.min(offset, length));

        int startLine = document.getLineNumber(markerStart);
        int endLine = document.getLineNumber(markerEnd == length ? Math.max(markerStart, markerEnd - 1) : markerEnd);
        int caretLine = document.getLineNumber(safeOffset);
        // "near" = within the inserted block or immediately adjacent (±1 line),
        // per requirement D.2 ("caret movement within or near the inserted block").
        return caretLine >= startLine - 1 && caretLine <= endLine + 1;
    }

    // ── Inspection window end (DocumentListener) ──────────────────────────────

    @Override
    public void documentChanged(@NotNull DocumentEvent event) {
        if (openEvents.isEmpty()) return;
        Document document = event.getDocument();

        // Only process documents that belong to an editor in THIS project —
        // the multicaster fires for every open project's documents.
        com.intellij.openapi.editor.Editor[] editors =
                com.intellij.openapi.editor.EditorFactory.getInstance().getEditors(document, project);
        if (editors.length == 0) return;

        checkSessionBoundary();

        int changeStart = event.getOffset();
        int changeEnd = event.getOffset() + event.getNewLength();

        for (AiInsertionEvent evt : openEvents) {
            if (evt.finalized.get() || evt.document != document) continue;
            boolean overlapsOrInvalidated = !evt.rangeMarker.isValid()
                    || rangesOverlap(changeStart, changeEnd, evt.rangeMarker.getStartOffset(), evt.rangeMarker.getEndOffset());
            if (overlapsOrInvalidated) {
                finalizeEvent(evt);
            }
        }
        pruneStaleEvents();
    }

    private static boolean rangesOverlap(int aStart, int aEnd, int bStart, int bEnd) {
        return aStart < bEnd && bStart < aEnd;
    }

    // ── Post-insertion error spikes (requirement E) ───────────────────────────

    /**
     * Called by {@link siatelemetryplugin.listener.ErrorTrackingListener}
     * whenever the live compile/analysis error count is refreshed. Evaluates
     * all open insertion events independently (each with its own baseline and
     * 2-minute window) so overlapping insertions cannot clobber each other's
     * attribution, and emits at most one spike per insertion event.
     */
    public void onErrorCountChanged(int newErrorCount) {
        if (openEvents.isEmpty() || !isActive()) return;
        long now = System.currentTimeMillis();
        TelemetryCollectorService collector = TelemetryCollectorService.getInstance(project);

        for (AiInsertionEvent evt : openEvents) {
            if (evt.errorSpikeClassified.get()) continue;
            if (now > evt.insertionTimestampMs + ERROR_SPIKE_WINDOW_MS) continue;

            int newErrors = newErrorCount - evt.errorBaselineAtInsertion;
            if (newErrors >= MIN_NEW_ERRORS_FOR_SPIKE && evt.errorSpikeClassified.compareAndSet(false, true)) {
                collector.incrementAiPostInsertionErrorSpikes();
            }
        }
    }

    // ── Application focus gating ──────────────────────────────────────────────

    /**
     * Called by {@link WindowFocusTrackingListener} on every application
     * activation/deactivation. While unfocused, caret signals are ignored
     * entirely; on refocus, each open event's activity clock is reset to
     * "now" so the unfocused gap is never counted as active inspection time.
     */
    public void onApplicationFocusChanged(boolean focused) {
        suspendedForFocusLoss = !focused;
        if (focused) {
            long now = System.currentTimeMillis();
            for (AiInsertionEvent evt : openEvents) {
                evt.resetActivityClock(now);
            }
        }
    }

    // ── Session boundary / lifecycle resets ───────────────────────────────────

    /**
     * Detects that {@code TelemetryCollectorService}'s session id has rotated
     * (5-minute idle boundary) since this tracker last observed it, and
     * resets session-scoped struggle state if so. Checked opportunistically
     * from every entry point so a rotation is never missed even if no new AI
     * insertion happens immediately afterward.
     */
    private void checkSessionBoundary() {
        String liveSessionId = TelemetryCollectorService.getInstance(project).getSessionId();
        if (!liveSessionId.equals(trackedSessionId)) {
            trackedSessionId = liveSessionId;
            resetSessionState();
        }
    }

    /**
     * Clears the per-session median state and discards any in-flight
     * (unfinished) inspection windows WITHOUT counting them into the median
     * or emitting a struggle event. Called on: session rotation (5-minute
     * idle boundary), pause, consent withdrawal, project close
     * ({@link #dispose()}), and app shutdown.
     */
    public void resetSessionState() {
        synchronized (sessionLock) {
            sessionInspectionDurationsMs.clear();
        }
        for (AiInsertionEvent evt : openEvents) {
            if (evt.finalized.compareAndSet(false, true) && evt.rangeMarker.isValid()) {
                evt.rangeMarker.dispose();
            }
        }
        openEvents.clear();
    }

    private void pruneStaleEvents() {
        long now = System.currentTimeMillis();
        for (AiInsertionEvent evt : openEvents) {
            if (!evt.finalized.get() && now - evt.insertionTimestampMs > MAX_TRACKING_TTL_MS) {
                if (evt.finalized.compareAndSet(false, true) && evt.rangeMarker.isValid()) {
                    evt.rangeMarker.dispose();
                }
                LOG.info("AI insertion inspection window exceeded max tracking TTL without a subsequent edit; " +
                        "discarded without counting (duration cannot be bounded per requirement D.2).");
            }
        }
        openEvents.removeIf(e -> e.finalized.get());
    }

    // ── Finalization / median classification ──────────────────────────────────

    private void finalizeEvent(@NotNull AiInsertionEvent evt) {
        if (!evt.finalized.compareAndSet(false, true)) return;
        openEvents.remove(evt);
        if (evt.rangeMarker.isValid()) evt.rangeMarker.dispose();
        recordCompletedInspection(evt.accumulatedActiveMs.get());
    }

    /**
     * Records a newly-completed active-inspection duration and classifies a
     * struggle event if warranted. The median is computed over PRIOR
     * completed durations only (the current one is excluded from its own
     * baseline, then appended afterward) to avoid self-referential bias.
     */
    private void recordCompletedInspection(long durationMs) {
        AppSettingsState settings = AppSettingsState.getInstance();
        int minSamples = settings.getAiStruggleMinSessionSamples();
        double multiplier = settings.getAiStruggleMultiplier();

        synchronized (sessionLock) {
            List<Long> priorDurations = new ArrayList<>(sessionInspectionDurationsMs);
            sessionInspectionDurationsMs.addLast(durationMs);
            while (sessionInspectionDurationsMs.size() > MAX_SESSION_SAMPLES) {
                sessionInspectionDurationsMs.pollFirst();
            }

            if (!shouldClassifyAsStruggle(priorDurations, durationMs, minSamples, multiplier)) {
                LOG.info("AI comprehension struggle: insufficient session data (" + priorDurations.size()
                        + "/" + minSamples + " completed inspections) or below threshold — classification skipped.");
                return;
            }

            // Behavioral indicator only — "longer-than-usual active inspection
            // detected", never framed as a comprehension failure (requirement D.8).
            TelemetryCollectorService.getInstance(project).incrementAiComprehensionStruggleCount();
        }
    }

    /**
     * Pure classification logic (requirement D.3–D.5), extracted as a static
     * method so it is independently unit-testable without any IntelliJ
     * Platform test fixtures: returns {@code true} only when (a) at least
     * {@code minSamples} prior completed durations exist, AND (b) the current
     * duration exceeds {@code median(priorDurations) * multiplier}.
     */
    static boolean shouldClassifyAsStruggle(@NotNull List<Long> priorDurations, long currentDurationMs,
                                             int minSamples, double multiplier) {
        if (priorDurations.size() < minSamples) return false;
        double median = computeMedian(priorDurations);
        return currentDurationMs > median * multiplier;
    }

    static double computeMedian(@NotNull List<Long> values) {
        if (values.isEmpty()) return 0;
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int n = sorted.size();
        if (n % 2 == 1) return sorted.get(n / 2);
        return (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0;
    }

    @Override
    public void dispose() {
        resetSessionState();
    }

    // ── Per-insertion tracked state ───────────────────────────────────────────

    private static final class AiInsertionEvent {
        final Document document;
        final RangeMarker rangeMarker;
        final long insertionTimestampMs;
        final int errorBaselineAtInsertion;
        final AtomicLong accumulatedActiveMs = new AtomicLong(0);
        final AtomicBoolean finalized = new AtomicBoolean(false);
        final AtomicBoolean errorSpikeClassified = new AtomicBoolean(false);
        volatile long lastActiveTimestampMs;

        AiInsertionEvent(@NotNull Document document, @NotNull RangeMarker rangeMarker, long now, int errorBaseline) {
            this.document = document;
            this.rangeMarker = rangeMarker;
            this.insertionTimestampMs = now;
            this.errorBaselineAtInsertion = errorBaseline;
            this.lastActiveTimestampMs = now;
        }

        void registerActiveSignal(long now, long maxGapMs) {
            long gap = now - lastActiveTimestampMs;
            accumulatedActiveMs.addAndGet(activeDeltaForGap(gap, maxGapMs));
            lastActiveTimestampMs = now;
        }

        void resetActivityClock(long now) {
            lastActiveTimestampMs = now;
        }
    }

    /**
     * Pure rule (requirement D.2) extracted for independent unit testing:
     * a gap between consecutive caret-activity signals contributes to the
     * measured active-inspection duration only if it is positive and does
     * not exceed {@code maxGapMs}; larger gaps are idle time and contribute
     * nothing (not even partially).
     */
    static long activeDeltaForGap(long gapMs, long maxGapMs) {
        return (gapMs > 0 && gapMs <= maxGapMs) ? gapMs : 0;
    }
}
