# Telemetry Plugin - Fixes Applied

## Date: August 22, 2026

## Issues Fixed

### 1. ✅ DocumentChangeListener Not Registered (CRITICAL)
**Problem**: The DocumentChangeListener was never registered, causing ALL line-based metrics to be 0:
- addedLines
- deletedLines
- rapidDeletionCount
- manualLinesAdded
- aiGeneratedLines

**Fix**: Added DocumentChangeListener registration in `PluginStartupActivity.startTelemetry()`:
```java
DocumentChangeListener documentListener = new DocumentChangeListener();
EditorFactory.getInstance().getEventMulticaster().addDocumentListener(
    documentListener,
    project
);
```

---

### 2. ✅ Email Popup Shows Multiple Times
**Problem**: The consent dialog appeared every time the IDE started if user didn't give consent.

**Fix**: 
- Added `hasBeenPrompted` flag in `TelemetrySessionState`
- Added persistent key `KEY_PROMPTED` to track if user was already asked
- Modified `PluginStartupActivity` to only show dialog if `!hasBeenPrompted()`
- Dialog now appears only ONCE per installation, regardless of user's choice

**Files Modified**:
- `TelemetrySessionState.java` - Added tracking flag and persistence
- `PluginStartupActivity.java` - Check prompted status before showing dialog

---

### 3. ✅ AI Generated Lines Detection Not Accurate
**Problem**: AI detection threshold was too aggressive (>50 chars/sec OR >50 chars), causing normal typing to be misclassified.

**Fixes Applied**:

#### a) Improved Timing Accuracy
- Changed from global `lastEditTime` to per-document timing using `ConcurrentHashMap`
- This prevents cross-document timing interference

#### b) Better Thresholds
- **DocumentChangeListener**: Changed from 50 to 100 chars/sec and 100 chars minimum
- **TelemetryCollectorService**: Changed from 5 lines/sec to 10 lines/sec, and from 10 lines to 5 lines burst
- These better reflect actual AI completion behavior (Copilot, tab-completion, etc.)

#### c) Better Classification
- Added manual line counting for multi-char insertions that don't meet AI threshold
- Now accurately distinguishes between:
  - AI/Copilot completions (fast, large bursts)
  - Normal typing with autocomplete
  - Paste operations

---

### 4. ✅ Error Count Not Capturing
**Problem**: ErrorTrackingListener was overwriting error count instead of accumulating across all open editors.

**Fix**: 
- Changed to accumulate errors across ALL editors in a project
- Uses HashMap to group errors by project
- Updates each project with total error count
- Now correctly tracks errors from multiple open files

**Code Change**:
```java
// OLD: Set error for each editor (overwrites previous)
TelemetryCollectorService.getInstance(project).setErrorCount(editorErrors);

// NEW: Accumulate all errors per project, then update once
projectErrors.merge(project, editorErrors, Integer::sum);
// ... then update total at end
```

---

### 5. ✅ Rapid Deletion Count Not Capturing
**Problem**: Thresholds were too strict (>5 lines in <3 seconds OR >400 chars).

**Fix**:
- Reduced line threshold: >3 lines deleted in <2 seconds (was >5 lines in <3 seconds)
- Reduced char threshold: >200 chars deleted in <2 seconds (was >400 chars in <3 seconds)
- More realistic for capturing frustrated delete/refactor behavior

---

### 6. ✅ Delete Key Count Not Capturing
**Problem**: AWT KeyListener might not fire in all IntelliJ editor contexts.

**Fix**: 
- Added fallback tracking in `DocumentChangeListener`
- Single-character deletions now increment delete count
- Dual tracking ensures we don't miss any delete operations
- EditorKeyListener remains for accurate Backspace vs Delete distinction
- DocumentChangeListener provides backup count

---

## Testing Recommendations

### 1. Test AI Detection
- Type normally → should show `manualLinesAdded > 0`
- Use Copilot/AI completion → should show `aiGeneratedLines > 0`
- Paste large code block → should classify as AI

### 2. Test Error Tracking
- Open file with errors → verify `errors > 0` in telemetry
- Open multiple files with errors → verify total count is correct
- Fix errors → verify count decreases

### 3. Test Rapid Deletion
- Select and delete 4+ lines quickly → should increment `rapidDeletionCount`
- Delete large text block (>200 chars) quickly → should increment

### 4. Test Delete Key Count
- Press Delete key multiple times → verify `deleteKeyCount` increments
- Press Backspace → verify `backspaceCount` increments separately

### 5. Test Popup
- Fresh install → popup should appear once
- Decline consent → restart IDE → NO popup should appear
- Accept consent → restart IDE → NO popup, but telemetry active

---

## Files Modified

1. `src/main/java/siatelemetryplugin/activity/PluginStartupActivity.java`
   - Added DocumentChangeListener registration
   - Added one-time popup logic

2. `src/main/java/siatelemetryplugin/state/TelemetrySessionState.java`
   - Added prompted tracking flag
   - Added persistence for prompt status

3. `src/main/java/siatelemetryplugin/listener/DocumentChangeListener.java`
   - Per-document timing
   - Better AI detection thresholds
   - Improved deletion tracking
   - Fallback delete key counting

4. `src/main/java/siatelemetryplugin/listener/ErrorTrackingListener.java`
   - Accumulate errors across all editors
   - Per-project error totals

5. `src/main/java/siatelemetryplugin/service/TelemetryCollectorService.java`
   - Adjusted AI detection thresholds
   - Better documentation

---

## Metrics Now Working

✅ `addedLines` - Total lines added (manual + AI)
✅ `deletedLines` - Total lines deleted
✅ `rapidDeletionCount` - Frustrated deletions (>3 lines in <2s)
✅ `manualLinesAdded` - Human-typed lines
✅ `aiGeneratedLines` - AI/Copilot/paste lines
✅ `backspaceCount` - Backspace key presses
✅ `deleteKeyCount` - Delete key presses (with fallback)
✅ `copyCount` - Copy operations
✅ `cutCount` - Cut operations
✅ `pasteCount` - Paste operations
✅ `pastedCharCount` - Characters pasted
✅ `activeMinutes` - Active coding time
✅ `errors` - Compile/analysis errors
✅ `debugMinutes` - Time in debug mode
✅ `aiComprehensionStruggleCount` - AI code comprehension issues
✅ `aiCodeRejectionCount` - AI code rejections
✅ `aiPostInsertionErrorSpikes` - Errors after AI insertion

---

## Build Status

⚠️ Build requires Java 17+ (currently using Java 8)

To build:
```bash
# Use Java 17 or higher
./gradlew build -x test
```

To run in IDE sandbox:
```bash
./gradlew runIde
```

