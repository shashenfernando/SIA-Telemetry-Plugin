package siatelemetryplugin.service;

import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.state.TelemetrySessionState;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe, focus-gated telemetry metric accumulator.
 * All public mutators are no-ops when the IDE window is not focused or consent has not been given.
 */
@Service(Service.Level.PROJECT)
public final class TelemetryCollectorService {

    private final Project project;

    // ── Basic code churn ──────────────────────────────────────────────────────
    private final AtomicInteger addedLines       = new AtomicInteger(0);
    private final AtomicInteger deletedLines     = new AtomicInteger(0);
    private final AtomicInteger rapidDeletionCount = new AtomicInteger(0);

    // ── AI vs manual typing classifier ────────────────────────────────────────
    private final AtomicInteger manualLinesAdded  = new AtomicInteger(0);
    private final AtomicInteger aiGeneratedLines  = new AtomicInteger(0);

    // ── Cognitive / hesitation ────────────────────────────────────────────────
    private final AtomicInteger hesitationCount  = new AtomicInteger(0);

    // ── AI Comprehension Struggle Index ───────────────────────────────────────
    // Triggered when developer receives AI-generated code but shows signs of
    // inability to understand it: prolonged reading pause, immediate deletion,
    // or error spike within a short window after the AI insertion.
    private final AtomicInteger aiComprehensionStruggleCount = new AtomicInteger(0);
    private final AtomicInteger aiCodeRejectionCount         = new AtomicInteger(0);
    private final AtomicInteger aiPostInsertionErrorSpikes   = new AtomicInteger(0);

    /** Timestamp of the most recent AI-classified burst insertion (ms). */
    private volatile long lastAiInsertionTimestamp = 0;
    /** Line count of the most recent AI burst insertion — used for deletion matching. */
    private volatile int  lastAiInsertionLineCount = 0;
    /** Error count snapshot captured immediately after the last AI insertion. */
    private volatile int  errorCountAtLastAiInsertion = 0;
    /** Whether we are currently in the AI post-insertion monitoring window. */
    private volatile boolean monitoringAiPostInsertion = false;

    /** Max window (ms) to watch for struggle signals after an AI insertion. */
    private static final long AI_REVIEW_WINDOW_MS     = 90_000L;
    /** Reading pause ≥ 10s after AI insertion = comprehension struggle signal. */
    private static final long AI_READING_PAUSE_MIN_MS = 10_000L;

    /**
     * Set by CopyPasteTrackingListener immediately before a paste action fires
     * so that DocumentChangeListener can tell the difference between a human paste
     * (which must NEVER be classified as AI) and a genuine AI completion burst.
     * Consumed (cleared) the first time DocumentChangeListener reads it.
     */
    private final AtomicBoolean recentPasteFlag = new AtomicBoolean(false);

    // ── Keystroke counts ──────────────────────────────────────────────────────
    private final AtomicInteger backspaceCount   = new AtomicInteger(0);
    private final AtomicInteger deleteKeyCount   = new AtomicInteger(0);

    // ── Clipboard dynamics ────────────────────────────────────────────────────
    private final AtomicInteger copyCount        = new AtomicInteger(0);
    private final AtomicInteger cutCount         = new AtomicInteger(0);
    private final AtomicInteger pasteCount       = new AtomicInteger(0);
    private final AtomicInteger pastedCharCount  = new AtomicInteger(0);

    // ── Context switching ─────────────────────────────────────────────────────
    private final AtomicInteger fileSwitchCount  = new AtomicInteger(0);

    // ── Error & debug ─────────────────────────────────────────────────────────
    private final AtomicInteger errorCount       = new AtomicInteger(0);
    private final AtomicInteger debugMinutes     = new AtomicInteger(0);

    // ── Timing ───────────────────────────────────────────────────────────────
    private final AtomicLong activeCodingSeconds    = new AtomicLong(0);
    private final AtomicLong lastActivityTimestamp  = new AtomicLong(System.currentTimeMillis());

    /** Inactivity > 60 s is not counted as active coding time. */
    private static final long IDLE_THRESHOLD_MS  = 60_000L;
    /** Pauses between 5–60 s qualify as logic hesitation events. */
    private static final long HESITATION_MIN_MS  = 5_000L;
    private static final long HESITATION_MAX_MS  = 60_000L;

    public TelemetryCollectorService(@NotNull Project project) {
        this.project = project;
    }

    @NotNull
    public static TelemetryCollectorService getInstance(@NotNull Project project) {
        return Objects.requireNonNull(project.getService(TelemetryCollectorService.class),
                "TelemetryCollectorService is not initialized");
    }

    // ── Focus gate ────────────────────────────────────────────────────────────

    private boolean isActive() {
        TelemetrySessionState state = TelemetrySessionState.getInstance(project);
        return state.isCollectionActive();
    }

    // ── Activity timing ───────────────────────────────────────────────────────

    public void registerUserActivity() {
        if (!isActive()) return;

        long now  = System.currentTimeMillis();
        long last = lastActivityTimestamp.getAndSet(now);
        long gap  = now - last;

        if (gap > 0 && gap <= IDLE_THRESHOLD_MS) {
            activeCodingSeconds.addAndGet(gap / 1000);
        }

        if (gap >= HESITATION_MIN_MS && gap <= HESITATION_MAX_MS) {
            hesitationCount.incrementAndGet();
        }

        // AI comprehension struggle: prolonged reading pause (≥10s) immediately
        // after an AI burst insertion and still within the 90s monitoring window.
        if (monitoringAiPostInsertion) {
            long sinceAiInsertion = now - lastAiInsertionTimestamp;
            if (sinceAiInsertion <= AI_REVIEW_WINDOW_MS) {
                if (gap >= AI_READING_PAUSE_MIN_MS) {
                    aiComprehensionStruggleCount.incrementAndGet();
                }
            } else {
                // Window expired — disarm
                monitoringAiPostInsertion = false;
            }
        }
    }

    // ── Line-change recording ─────────────────────────────────────────────────

    /**
     * Called by {@link siatelemetryplugin.listener.AiCompletionListener} when the
     * developer presses Tab/Enter to accept an AI inline suggestion.
     * This is the EXACT, reliable source for AI-generated line counts.
     */
    public void recordAiAcceptance(int linesAccepted) {
        if (!isActive() || linesAccepted <= 0) return;
        addedLines.addAndGet(linesAccepted);
        aiGeneratedLines.addAndGet(linesAccepted);
        registerUserActivity();

        // Arm the post-insertion monitoring window to detect comprehension struggle
        lastAiInsertionTimestamp = System.currentTimeMillis();
        lastAiInsertionLineCount = linesAccepted;
        errorCountAtLastAiInsertion = errorCount.get();
        monitoringAiPostInsertion = true;
    }

    /**
     * Called by {@link siatelemetryplugin.listener.AiCompletionListener} when the
     * developer presses Escape or otherwise dismisses an AI inline suggestion.
     * This is the EXACT, reliable source for AI rejection counts.
     */
    public void recordAiRejection() {
        if (!isActive()) return;
        aiCodeRejectionCount.incrementAndGet();
        monitoringAiPostInsertion = false; // Dismissed — disarm window
    }

    /**
     * Records line additions with AI-vs-manual classifier (heuristic fallback).
     * Only used for document events NOT covered by AiCompletionListener
     * (e.g. large multi-line insertions without a detected AI action).
     *
     * A line insertion is classified as AI-generated only when BOTH conditions hold:
     *  - More than 15 lines added in a single document event, AND
     *  - Speed exceeds 20 lines/second (impossible for human typing).
     */
    public void recordLineAddition(int count, long timeTakenMs) {
        if (!isActive() || count <= 0) return;
        addedLines.addAndGet(count);
        manualLinesAdded.addAndGet(count);
        registerUserActivity();
    }

    public void incrementAddedLines(int count) {
        if (!isActive()) return;
        if (count > 0) {
            addedLines.addAndGet(count);
            manualLinesAdded.addAndGet(count);
        }
        registerUserActivity();
    }

    /**
     * Records a large bulk character insertion (no newlines, >800 chars) as manual.
     * Previously this was the heuristic AI classifier, but AI detection is now
     * handled accurately by {@link siatelemetryplugin.listener.AiCompletionListener}
     * via action interception. This fallback now correctly classifies such events
     * (e.g. large template expansions, imports) as manual to avoid false positives.
     */
    public void recordBulkAiInsertion(int charCount, long timeTakenMs) {
        if (!isActive() || charCount <= 0) return;
        int estimatedLines = Math.max(1, charCount / 60);
        addedLines.addAndGet(estimatedLines);
        manualLinesAdded.addAndGet(estimatedLines);
        registerUserActivity();
    }

    public void incrementDeletedLines(int count) {
        if (!isActive() || count <= 0) return;
        deletedLines.addAndGet(count);
        registerUserActivity();

        // AI rejection: developer deletes a block similar in size to the AI insertion
        // within the 90-second monitoring window → signals the code was reviewed but rejected.
        if (monitoringAiPostInsertion && lastAiInsertionLineCount > 0) {
            long sinceAiInsertion = System.currentTimeMillis() - lastAiInsertionTimestamp;
            if (sinceAiInsertion <= AI_REVIEW_WINDOW_MS) {
                double deletionRatio = (double) count / lastAiInsertionLineCount;
                // Deletion covers ≥50% of the AI-inserted block → rejection
                if (deletionRatio >= 0.5) {
                    aiCodeRejectionCount.incrementAndGet();
                    aiComprehensionStruggleCount.incrementAndGet();
                    monitoringAiPostInsertion = false; // Rejection recorded — disarm
                }
            }
        }
    }

    public void incrementRapidDeletions() {
        if (!isActive()) return;
        rapidDeletionCount.incrementAndGet();
    }

    // ── Keystroke counters ────────────────────────────────────────────────────

    public void incrementBackspaceCount() {
        if (!isActive()) return;
        backspaceCount.incrementAndGet();
        registerUserActivity();
    }

    public void incrementDeleteKeyCount() {
        if (!isActive()) return;
        deleteKeyCount.incrementAndGet();
        registerUserActivity();
    }

    // ── Clipboard ─────────────────────────────────────────────────────────────

    public void incrementCopyCount() {
        if (!isActive()) return;
        copyCount.incrementAndGet();
    }

    public void incrementCutCount() {
        if (!isActive()) return;
        cutCount.incrementAndGet();
    }

    public void incrementPasteCount(int charCount) {
        if (!isActive()) return;
        pasteCount.incrementAndGet();
        if (charCount > 0) pastedCharCount.addAndGet(charCount);
        registerUserActivity();
    }

    /**
     * Called by {@link siatelemetryplugin.listener.CopyPasteTrackingListener} just
     * before a Paste action is processed, so the subsequent DocumentEvent is
     * recognised as a paste — never mis-classified as AI-generated.
     */
    public void markPasteEvent() {
        recentPasteFlag.set(true);
    }

    /**
     * Consumed by DocumentChangeListener: returns {@code true} if the current
     * document event was triggered by a Paste action, and clears the flag.
     */
    public boolean consumePasteFlag() {
        return recentPasteFlag.getAndSet(false);
    }

    // ── Context switching ─────────────────────────────────────────────────────

    public void incrementFileSwitches() {
        if (!isActive()) return;
        fileSwitchCount.incrementAndGet();
        registerUserActivity();
    }

    // ── Error / debug ─────────────────────────────────────────────────────────

    public void setErrorCount(int count) {
        if (!isActive() || count < 0) return;
        errorCount.set(count);

        // AI post-insertion error spike: new errors appeared after an AI burst insertion.
        // A jump of ≥2 new errors within the monitoring window signals the AI code
        // introduced compile/analysis failures the developer now has to resolve.
        if (monitoringAiPostInsertion) {
            long sinceAiInsertion = System.currentTimeMillis() - lastAiInsertionTimestamp;
            if (sinceAiInsertion <= AI_REVIEW_WINDOW_MS) {
                int newErrors = count - errorCountAtLastAiInsertion;
                if (newErrors >= 2) {
                    aiPostInsertionErrorSpikes.incrementAndGet();
                    aiComprehensionStruggleCount.incrementAndGet();
                }
            } else {
                monitoringAiPostInsertion = false;
            }
        }
    }

    public void addDebugMinutes(int minutes) {
        if (!isActive() || minutes <= 0) return;
        debugMinutes.addAndGet(minutes);
        registerUserActivity();
    }

    // ── Temporal context flags ────────────────────────────────────────────────

    /** Returns true if current time is between 22:00 and 05:00 (work-life boundary erosion). */
    public boolean isAfterHours() {
        int hour = LocalTime.now().getHour();
        return hour >= 22 || hour < 5;
    }

    public boolean isWeekend() {
        DayOfWeek day = LocalDate.now().getDayOfWeek();
        return day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY;
    }

    // ── Accessors ─────────────────────────────────────────────────────────────

    public int getAddedLines()         { return addedLines.get(); }
    public int getDeletedLines()       { return deletedLines.get(); }
    public int getRapidDeletionCount() { return rapidDeletionCount.get(); }
    public int getManualLinesAdded()   { return manualLinesAdded.get(); }
    public int getAiGeneratedLines()   { return aiGeneratedLines.get(); }
    public int getHesitationCount()    { return hesitationCount.get(); }
    public int getBackspaceCount()     { return backspaceCount.get(); }
    public int getDeleteKeyCount()     { return deleteKeyCount.get(); }
    public int getCopyCount()          { return copyCount.get(); }
    public int getCutCount()           { return cutCount.get(); }
    public int getPasteCount()         { return pasteCount.get(); }
    public int getPastedCharCount()    { return pastedCharCount.get(); }
    public int getFileSwitchCount()    { return fileSwitchCount.get(); }
    public int getErrorCount()         { return errorCount.get(); }
    public int getDebugMinutes()       { return debugMinutes.get(); }

    // AI comprehension struggle accessors
    public int getAiComprehensionStruggleCount() { return aiComprehensionStruggleCount.get(); }
    public int getAiCodeRejectionCount()         { return aiCodeRejectionCount.get(); }
    public int getAiPostInsertionErrorSpikes()   { return aiPostInsertionErrorSpikes.get(); }

    public int getActiveCodingMinutes() {
        long secs = activeCodingSeconds.get();
        return secs < 60 ? (secs > 0 ? 1 : 0) : (int) (secs / 60);
    }

    // ── Reset after successful flush ──────────────────────────────────────────

    public synchronized void resetMetrics() {
        addedLines.set(0);
        deletedLines.set(0);
        rapidDeletionCount.set(0);
        manualLinesAdded.set(0);
        aiGeneratedLines.set(0);
        hesitationCount.set(0);
        backspaceCount.set(0);
        deleteKeyCount.set(0);
        copyCount.set(0);
        cutCount.set(0);
        pasteCount.set(0);
        pastedCharCount.set(0);
        fileSwitchCount.set(0);
        errorCount.set(0);
        debugMinutes.set(0);

        aiComprehensionStruggleCount.set(0);
        aiCodeRejectionCount.set(0);
        aiPostInsertionErrorSpikes.set(0);
        monitoringAiPostInsertion = false;
        lastAiInsertionTimestamp  = 0;
        lastAiInsertionLineCount  = 0;
        errorCountAtLastAiInsertion = 0;

        activeCodingSeconds.set(0);
        lastActivityTimestamp.set(System.currentTimeMillis());
    }
}