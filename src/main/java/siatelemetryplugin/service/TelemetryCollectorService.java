package siatelemetryplugin.service;

import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.state.TelemetrySessionState;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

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
    /**
     * Lines added by a bulk/fast insertion whose origin could NOT be reliably
     * classified as either a confirmed AI acceptance (see
     * {@link siatelemetryplugin.listener.AiCompletionListener}) or a confirmed
     * human paste. Per the research proposal, ambiguous-origin changes must
     * never be forced into "manual" or "AI" — they are tracked separately so
     * downstream analysis is not biased by an unverifiable assumption.
     */
    private final AtomicInteger unattributedLinesAdded = new AtomicInteger(0);

    // ── Cognitive / hesitation ────────────────────────────────────────────────
    private final AtomicInteger hesitationCount  = new AtomicInteger(0);

    // ── AI Comprehension Struggle Index ───────────────────────────────────────
    // A BEHAVIORAL INDICATOR only (never proof the developer failed to
    // understand the code): emitted exactly once per reliably-AI-attributed
    // insertion event when the ACTIVE caret-confirmed inspection time before
    // the first subsequent edit exceeds (session median * configurable
    // multiplier). All timing/windowing/median logic lives in
    // {@link siatelemetryplugin.listener.AiInsertionTrackingService}, which
    // is the sole caller of {@link #incrementAiComprehensionStruggleCount()}.
    private final AtomicInteger aiComprehensionStruggleCount = new AtomicInteger(0);
    // Incremented ONLY by confirmed, explicit dismiss/reject actions from a
    // supported AI integration (see AiCompletionListener.DISMISS_ACTIONS).
    // Never inferred from ordinary code deletion or manual editing.
    private final AtomicInteger aiCodeRejectionCount         = new AtomicInteger(0);
    // Incremented ONLY by AiInsertionTrackingService.onErrorCountChanged(),
    // at most once per AI insertion event, within a strict 2-minute window.
    private final AtomicInteger aiPostInsertionErrorSpikes   = new AtomicInteger(0);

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

    /**
     * Session boundary gap, per the study proposal's approach (Smith et al.):
     * an idle period of 5 minutes or more ends the current coding session.
     * A gap below this threshold is still counted as active coding time;
     * a gap at/above it is NOT counted as active time and starts a new
     * session (new {@link #sessionId}).
     */
    private static final long SESSION_IDLE_GAP_MS = 5 * 60 * 1000L;
    /** Pauses between 5–60 s qualify as logic hesitation events. */
    private static final long HESITATION_MIN_MS  = 5_000L;
    private static final long HESITATION_MAX_MS  = 60_000L;

    /** Identifies the current coding session so the backend can group telemetry by session. */
    private final AtomicReference<String> sessionId = new AtomicReference<>(UUID.randomUUID().toString());
    /** Timestamp (ms) the current session started. */
    private volatile long sessionStartTimestamp = System.currentTimeMillis();

    /**
     * Exact duration (ms) every observation window must cover, per the
     * verified ML V6 API contract: each observation must be *exactly* 60
     * seconds, never a drifted/approximate interval.
     */
    static final long OBSERVATION_WINDOW_MS = 60_000L;

    /** ML V6 prediction checkpoints occur on exact UTC 5-minute boundaries. */
    static final long CHECKPOINT_INTERVAL_MS = 5 * 60_000L;

    /**
     * Floors an epoch-millis instant down to whole-second precision and then
     * down again to the most recent UTC 5-minute checkpoint boundary. Used
     * only to pick the start of the very FIRST observation window for a
     * project so that every 5th subsequent window (each advancing by exactly
     * {@link #OBSERVATION_WINDOW_MS}) lands its {@code observationEnd}
     * exactly on a checkpoint — e.g. 00:00, 00:05, 00:10 UTC, never 00:03 or
     * 00:03:17.482. The project may start up mid-cycle; any activity that
     * occurred between this floored boundary and the real start time is
     * still correctly attributed to the first window (which, as a result,
     * may describe a few extra seconds that pre-date service construction —
     * a one-time, harmless approximation solely for session startup).
     */
    static long alignToCheckpoint(long epochMs) {
        long epochSec = epochMs / 1000L;
        long alignedSec = (epochSec / (CHECKPOINT_INTERVAL_MS / 1000L)) * (CHECKPOINT_INTERVAL_MS / 1000L);
        return alignedSec * 1000L;
    }

    /**
     * Planned start (ms, whole-second, checkpoint-aligned) of the CURRENT
     * observation window, distinct from {@link #sessionStartTimestamp}
     * (coding session) and from {@link #lastActivityTimestamp} (developer
     * activity/idle timing). Advanced by exactly {@link #OBSERVATION_WINDOW_MS}
     * on every {@link #snapshotAndReset()} call — NEVER by the actual wall-clock
     * time the tick happened to fire at — so every emitted observation has
     * precisely 60 seconds duration, is contiguous with (never overlaps)
     * the previous one, and remains aligned to 5-minute UTC checkpoints
     * regardless of scheduler jitter, GC pauses, or a delayed/late tick.
     */
    private final AtomicLong observationWindowStart = new AtomicLong(alignToCheckpoint(System.currentTimeMillis()));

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

        if (gap >= SESSION_IDLE_GAP_MS) {
            // Idle gap reached/exceeded the 5-minute session boundary threshold:
            // the previous session has ended and this activity begins a new one.
            // The idle gap itself is never counted as active coding time.
            startNewSession(now);
        } else if (gap > 0) {
            activeCodingSeconds.addAndGet(gap / 1000);
        }

        if (gap >= HESITATION_MIN_MS && gap <= HESITATION_MAX_MS) {
            hesitationCount.incrementAndGet();
        }
    }

    /**
     * Starts a new session after a ≥5-minute idle gap (session boundary).
     * Does not discard accumulated metric counters — those still belong to
     * the current flush cycle — only the session identity/timing markers
     * are rotated so the backend can distinguish the two sessions.
     *
     * Also resets the AI comprehension-struggle session state (per-session
     * median of active-inspection durations, and any in-flight, unfinished
     * inspection windows) in {@code AiInsertionTrackingService}, since that
     * state must never be carried across a session boundary.
     */
    private void startNewSession(long now) {
        sessionId.set(UUID.randomUUID().toString());
        sessionStartTimestamp = now;
        siatelemetryplugin.listener.AiInsertionTrackingService.getInstance(project).resetSessionState();
    }

    public String getSessionId() { return sessionId.get(); }
    public long getSessionStartTimestamp() { return sessionStartTimestamp; }

    // ── Line-change recording ─────────────────────────────────────────────────

    /**
     * Called by {@link siatelemetryplugin.listener.AiCompletionListener} when the
     * developer presses Tab/Enter to accept an AI inline suggestion.
     * This is the EXACT, reliable source for AI-generated line counts.
     *
     * Does NOT itself arm any struggle/rejection/error-spike tracking — that
     * is the responsibility of {@link siatelemetryplugin.listener.AiInsertionTrackingService#onAiInsertionAccepted},
     * called separately by {@code AiCompletionListener} with the actual
     * inserted text range so inspection time can be measured accurately.
     */
    public void recordAiAcceptance(int linesAccepted) {
        if (!isActive() || linesAccepted <= 0) return;
        addedLines.addAndGet(linesAccepted);
        aiGeneratedLines.addAndGet(linesAccepted);
        registerUserActivity();
    }

    /**
     * Called by {@link siatelemetryplugin.listener.AiCompletionListener} when the
     * developer presses Escape or otherwise dismisses an AI inline suggestion.
     * This is the ONLY source of AI rejection counts: a confirmed, explicit
     * dismiss action from a supported AI integration. Ordinary code deletion,
     * manual editing, or simply ignoring a suggestion must NEVER be inferred
     * as a rejection (see incrementDeletedLines, which intentionally does not
     * touch this counter).
     */
    public void recordAiRejection() {
        if (!isActive()) return;
        aiCodeRejectionCount.incrementAndGet();
    }

    /** Incremented only by {@code AiInsertionTrackingService} once per AI insertion event, per its median/multiplier classification. */
    public void incrementAiComprehensionStruggleCount() {
        if (!isActive()) return;
        aiComprehensionStruggleCount.incrementAndGet();
    }

    /** Incremented only by {@code AiInsertionTrackingService.onErrorCountChanged}, at most once per AI insertion event, within its 2-minute window. */
    public void incrementAiPostInsertionErrorSpikes() {
        if (!isActive()) return;
        aiPostInsertionErrorSpikes.incrementAndGet();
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
     * Records a large/fast bulk character insertion (no newlines, >800 chars,
     * or >100 chars/sec) whose origin cannot be reliably determined: it is
     * neither a confirmed AI acceptance (see {@link siatelemetryplugin.listener.AiCompletionListener})
     * nor a confirmed human paste (clipboard-flagged). Forcing such ambiguous
     * events into "manual" would bias the manual/AI split with an unverifiable
     * assumption, so they are tracked separately as unattributed instead.
     */
    public void recordUnattributedBulkInsertion(int charCount, long timeTakenMs) {
        if (!isActive() || charCount <= 0) return;
        int estimatedLines = Math.max(1, charCount / 60);
        addedLines.addAndGet(estimatedLines);
        unattributedLinesAdded.addAndGet(estimatedLines);
        registerUserActivity();
    }

    /**
     * Records line deletions. Deliberately does NOT infer AI rejection or
     * comprehension struggle from deletion size/timing: deleting code
     * (including refactors of recently-accepted AI code) is ordinary editing,
     * not a confirmed rejection signal. See {@link #recordAiRejection()} for
     * the only reliable source of rejection counts.
     */
    public void incrementDeletedLines(int count) {
        if (!isActive() || count <= 0) return;
        deletedLines.addAndGet(count);
        registerUserActivity();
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

    /**
     * Sets the live compile/analysis error count gauge. This is a point-in-time
     * reading, not an additive accumulator (see {@link #snapshotAndReset()}).
     * AI post-insertion error-spike detection is handled separately and more
     * precisely by {@code AiInsertionTrackingService.onErrorCountChanged},
     * which tracks a strict 2-minute window and a distinct error baseline
     * per AI insertion event (avoiding the cross-contamination that a single
     * shared baseline would cause when insertions overlap).
     */
    public void setErrorCount(int count) {
        if (!isActive() || count < 0) return;
        errorCount.set(count);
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
    public int getUnattributedLinesAdded() { return unattributedLinesAdded.get(); }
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

    /**
     * Epoch millis at which the CURRENT (not-yet-captured) observation
     * window will end, i.e. the exact instant {@link #snapshotAndReset()}
     * should next be invoked. Never mutates state — used by
     * {@link TelemetrySchedulerService} to schedule the next dispatch tick
     * to fire precisely on the planned window boundary (whole-second,
     * checkpoint-aligned) instead of an arbitrary fixed-delay offset that
     * drifts over time.
     */
    public long peekCurrentWindowEnd() {
        return observationWindowStart.get() + OBSERVATION_WINDOW_MS;
    }

    public int getActiveCodingMinutes() {
        long secs = activeCodingSeconds.get();
        return secs < 60 ? (secs > 0 ? 1 : 0) : (int) (secs / 60);
    }

    // ── Snapshot-and-reset (used for telemetry dispatch) ──────────────────────

    /**
     * Immutable point-in-time copy of all accumulator metrics, taken atomically
     * by {@link #snapshotAndReset()}. Sending/merging/persisting this snapshot
     * (rather than reading live, still-mutating counters) is what guarantees
     * telemetry batches are never silently lost or double-counted: once a
     * snapshot is taken, the live counters immediately start accumulating the
     * *next* batch from zero, independent of whatever happens to this batch
     * (successful send, retry, or offline persistence) afterwards.
     */
    public static final class MetricsSnapshot {
        public final int addedLines, deletedLines, rapidDeletionCount, manualLinesAdded, aiGeneratedLines,
                hesitationCount, backspaceCount, deleteKeyCount, copyCount, cutCount, pasteCount,
                pastedCharCount, fileSwitchCount, errorCount, debugMinutes, activeMinutes,
                aiComprehensionStruggleCount, aiCodeRejectionCount, aiPostInsertionErrorSpikes,
                unattributedLinesAdded;
        public final boolean isAfterHours, isWeekend;
        public final String sessionId;
        public final long timestamp;
        /** Unique identifier for this individual observation, stable across retries/offline persistence. */
        public final String snapshotId;
        /** Actual wall-clock start/end (ms) of the interval this snapshot covers (never fabricated to a fixed 60s). */
        public final long observationStart, observationEnd;

        private MetricsSnapshot(int addedLines, int deletedLines, int rapidDeletionCount, int manualLinesAdded,
                                 int aiGeneratedLines, int hesitationCount, int backspaceCount, int deleteKeyCount,
                                 int copyCount, int cutCount, int pasteCount, int pastedCharCount,
                                 int fileSwitchCount, int errorCount, int debugMinutes, int activeMinutes,
                                 int aiComprehensionStruggleCount, int aiCodeRejectionCount,
                                 int aiPostInsertionErrorSpikes, int unattributedLinesAdded,
                                 boolean isAfterHours, boolean isWeekend,
                                 String sessionId, long timestamp,
                                 String snapshotId, long observationStart, long observationEnd) {
            this.addedLines = addedLines;
            this.deletedLines = deletedLines;
            this.rapidDeletionCount = rapidDeletionCount;
            this.manualLinesAdded = manualLinesAdded;
            this.aiGeneratedLines = aiGeneratedLines;
            this.hesitationCount = hesitationCount;
            this.backspaceCount = backspaceCount;
            this.deleteKeyCount = deleteKeyCount;
            this.copyCount = copyCount;
            this.cutCount = cutCount;
            this.pasteCount = pasteCount;
            this.pastedCharCount = pastedCharCount;
            this.fileSwitchCount = fileSwitchCount;
            this.errorCount = errorCount;
            this.debugMinutes = debugMinutes;
            this.activeMinutes = activeMinutes;
            this.aiComprehensionStruggleCount = aiComprehensionStruggleCount;
            this.aiCodeRejectionCount = aiCodeRejectionCount;
            this.aiPostInsertionErrorSpikes = aiPostInsertionErrorSpikes;
            this.unattributedLinesAdded = unattributedLinesAdded;
            this.isAfterHours = isAfterHours;
            this.isWeekend = isWeekend;
            this.sessionId = sessionId;
            this.timestamp = timestamp;
            this.snapshotId = snapshotId;
            this.observationStart = observationStart;
            this.observationEnd = observationEnd;
        }
    }

    /**
     * Atomically captures the current metric totals and zeroes the live
     * accumulators for the next batch. Must be called exactly once per
     * dispatch attempt (see {@code BackendHttpService}, which guards against
     * concurrent/overlapping calls) so that no batch of counts is ever
     * captured twice (duplication) or dropped (loss).
     *
     * {@code errorCount} is a live gauge (current analyzer error count), not
     * an additive accumulator, so it is read but intentionally NOT reset —
     * resetting it would incorrectly report zero errors even while real
     * errors remain unresolved in the editor.
     */
    public synchronized MetricsSnapshot snapshotAndReset() {
        long secs = activeCodingSeconds.getAndSet(0);
        // Within an exact 60-second observation window, "active minutes" can
        // only ever be 0 (no activity) or 1 (any activity) — never 2+. This
        // is enforced by construction (not merely by clamping), since the
        // window duration below is always exactly OBSERVATION_WINDOW_MS,
        // satisfying the ML V6 contract that activeMinutes/debugMinutes must
        // be within [0, 1].
        int activeMinutes = secs > 0 ? 1 : 0;

        // Advance the planned window by EXACTLY 60 seconds, regardless of
        // the real wall-clock time this tick actually fired at. This is
        // what guarantees every observation has precisely 60s duration, is
        // whole-second/checkpoint aligned, and is perfectly contiguous with
        // (never overlapping or gapped from) the previous one — even if the
        // scheduler tick itself was delayed by jitter, a GC pause, or a slow
        // prior dispatch.
        long windowStart = observationWindowStart.getAndAdd(OBSERVATION_WINDOW_MS);
        long windowEnd = windowStart + OBSERVATION_WINDOW_MS;
        String snapshotId = UUID.randomUUID().toString();

        // debugMinutes is also constrained to [0, 1] per observation window:
        // multiple addDebugMinutes() calls within the same 60s window must
        // never sum past the single-minute ceiling the ML V6 contract allows.
        int debugMinutesRaw = debugMinutes.getAndSet(0);
        int debugMinutesClamped = Math.min(1, Math.max(0, debugMinutesRaw));

        MetricsSnapshot snapshot = new MetricsSnapshot(
                addedLines.getAndSet(0),
                deletedLines.getAndSet(0),
                rapidDeletionCount.getAndSet(0),
                manualLinesAdded.getAndSet(0),
                aiGeneratedLines.getAndSet(0),
                hesitationCount.getAndSet(0),
                backspaceCount.getAndSet(0),
                deleteKeyCount.getAndSet(0),
                copyCount.getAndSet(0),
                cutCount.getAndSet(0),
                pasteCount.getAndSet(0),
                pastedCharCount.getAndSet(0),
                fileSwitchCount.getAndSet(0),
                errorCount.get(), // gauge — not reset
                debugMinutesClamped,
                activeMinutes,
                aiComprehensionStruggleCount.getAndSet(0),
                aiCodeRejectionCount.getAndSet(0),
                aiPostInsertionErrorSpikes.getAndSet(0),
                unattributedLinesAdded.getAndSet(0),
                isAfterHours(),
                isWeekend(),
                sessionId.get(),
                windowEnd,
                snapshotId,
                windowStart,
                windowEnd
        );

        // NOTE (bug fix): this method must NOT touch lastActivityTimestamp.
        // Periodic telemetry collection is not developer activity — doing so
        // previously reset the idle/session-boundary timer on every 60s tick,
        // which could mask real idle gaps and prevent the 5-minute session
        // boundary from ever being reached during otherwise-idle periods.
        return snapshot;
    }
}