/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.sfworkload;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Fixed-capacity record of one repetition.
 *
 * <p>Storage is allocated once and never resized, so recording does not allocate on the callback
 * path; a record that does not fit marks the repetition invalid instead of growing it. That is a
 * bound on allocation, not a promise that recording cannot be delayed: an allocation still has to be
 * served by the runtime.
 *
 * <p>Three threads write here — the UI thread (callbacks and submissions), the commit listener of
 * the UI thread's executor (commit acknowledgements, which can arrive later) and the watchdog
 * (reads) — while the instrumentation thread records failures and takes the snapshot. Every mutation
 * and every read is therefore synchronized on this object, with one exception that is deliberate:
 * {@link #emit} takes its two snapshots under the monitor and then writes the files without it, so a
 * stalled filesystem cannot hold a lock that callbacks, the watchdog and the terminal report need.
 * {@link #finish(long)} fixes a terminal cutoff: a commit acknowledgement that arrives after it is counted as late instead of
 * being added to the accounting of a finished repetition.
 *
 * <p>The summary carries scalars only. {@code am instrument -r} renders an array value as an
 * object string, so no array reaches the runner: the per-callback accounting is written as
 * machine-readable rows to a file and the status record carries the path, the row count and a
 * digest, while the failure list is reported as bounded scalar text. A write that fails is
 * reported and makes the repetition invalid instead of silently dropping the evidence.
 */
final class RunLedger {

    /** Failure stages produced by the workload itself; anything here makes the repetition invalid. */
    private static final Set<String> PRODUCER_STAGES = new HashSet<>(Arrays.asList(
            "callback", "frame-timeline", "construct", "listener", "apply", "submit"));

    private static final String NO_VALUE = "-";

    private final int capacity;

    /**
     * Longest inline text this ledger puts in one status value, from {@code max_inline_text}. The
     * failure list is bounded by length, not by a count: a count bound would grow with the
     * configured callback limit, while a length bound keeps every value inside the result
     * transaction it is delivered in.
     */
    private final int maxInlineText;

    private final long[] callbackSequence;
    private final long[] callbackFrameIndex;
    private final boolean[] callbackMeasured;
    private final long[] callbackNs;
    private final long[] frameTimeNs;
    private final long[] callbackVsyncId;
    private final long[] callbackDeadlineNs;
    private final long[] callbackExpectedNs;
    private final boolean[] callbackLate;
    private int callbackCount;

    private final long[] submissionSequence;
    private final long[] submissionBeforeApplyNs;
    private final long[] submissionAfterApplyNs;
    private final String[] submissionFailure;
    private int submissionCount;

    private final long[] commitSequence;
    private final long[] commitNs;
    private int commitCount;

    private final String[] failureStage;
    private final String[] failureReason;
    private final long[] failureNs;
    private int failureCount;

    private long lastCallbackNs;
    private long finishNs;
    private long cutoffNs;
    private int lateCommits;
    private boolean overflow;

    RunLedger(int capacity, int maxInlineText) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        if (maxInlineText < RunConfig.MIN_MAX_INLINE_TEXT) {
            throw new IllegalArgumentException("maxInlineText must be at least "
                    + RunConfig.MIN_MAX_INLINE_TEXT + ": " + maxInlineText);
        }
        this.capacity = capacity;
        this.maxInlineText = maxInlineText;
        this.callbackSequence = new long[capacity];
        this.callbackFrameIndex = new long[capacity];
        this.callbackMeasured = new boolean[capacity];
        this.callbackNs = new long[capacity];
        this.frameTimeNs = new long[capacity];
        this.callbackVsyncId = new long[capacity];
        this.callbackDeadlineNs = new long[capacity];
        this.callbackExpectedNs = new long[capacity];
        this.callbackLate = new boolean[capacity];
        this.submissionSequence = new long[capacity];
        this.submissionBeforeApplyNs = new long[capacity];
        this.submissionAfterApplyNs = new long[capacity];
        this.submissionFailure = new String[capacity];
        this.commitSequence = new long[capacity];
        this.commitNs = new long[capacity];
        this.failureStage = new String[capacity];
        this.failureReason = new String[capacity];
        this.failureNs = new long[capacity];
    }

    synchronized void recordCallback(long sequence, long frameIndex, boolean measured,
            long callbackTimestampNs, long frameTimeNanos, long vsyncId, long deadlineNs,
            long expectedPresentationNs) {
        lastCallbackNs = Math.max(lastCallbackNs, callbackTimestampNs);
        if (callbackCount >= capacity) {
            overflow = true;
            return;
        }
        int slot = callbackCount++;
        callbackSequence[slot] = sequence;
        callbackFrameIndex[slot] = frameIndex;
        callbackMeasured[slot] = measured;
        callbackNs[slot] = callbackTimestampNs;
        frameTimeNs[slot] = frameTimeNanos;
        callbackVsyncId[slot] = vsyncId;
        callbackDeadlineNs[slot] = deadlineNs;
        callbackExpectedNs[slot] = expectedPresentationNs;
        // A callback that runs after the frame's own deadline is late; nothing needs tuning for it.
        callbackLate[slot] = deadlineNs >= 0L && callbackTimestampNs > deadlineNs;
    }

    synchronized void recordSubmission(long sequence, long beforeApplyNs, long afterApplyNs,
            String failure) {
        if (submissionCount >= capacity) {
            overflow = true;
            return;
        }
        int slot = submissionCount++;
        submissionSequence[slot] = sequence;
        submissionBeforeApplyNs[slot] = beforeApplyNs;
        submissionAfterApplyNs[slot] = afterApplyNs;
        submissionFailure[slot] = failure;
    }

    synchronized void recordCommit(long sequence, long timestampNs) {
        if (cutoffNs != 0L && timestampNs > cutoffNs) {
            // The repetition's accounting is closed; a late acknowledgement is reported, not added.
            lateCommits++;
            return;
        }
        if (commitCount >= capacity) {
            overflow = true;
            return;
        }
        int slot = commitCount++;
        commitSequence[slot] = sequence;
        commitNs[slot] = timestampNs;
    }

    synchronized void recordFailure(String stage, String reason, long timestampNs) {
        if (failureCount >= capacity) {
            overflow = true;
            return;
        }
        int slot = failureCount++;
        failureStage[slot] = stage;
        failureReason[slot] = reason;
        failureNs[slot] = timestampNs;
    }

    synchronized long lastCallbackNs() {
        return lastCallbackNs;
    }

    synchronized boolean isOverflowed() {
        return overflow;
    }

    /** Closes the accounting: everything observed after this instant is reported as late. */
    synchronized void finish(long timestampNs) {
        if (finishNs != 0L) {
            return;
        }
        finishNs = timestampNs;
        cutoffNs = timestampNs;
    }

    /** Snapshot of the summary; the caller holds this ledger's monitor. */
    private Bundle summaryLocked() {
        Acknowledgments acks = acknowledgments();
        Bundle b = new Bundle();
        b.putInt("ledger_capacity", capacity);
        b.putBoolean("ledger_overflow", overflow);
        b.putInt("callbacks", callbackCount);
        b.putInt("measured_callbacks", countMeasured());
        b.putInt("late_callbacks", countLate());
        b.putInt("submissions", submissionCount);
        b.putInt("submissions_failed", countSubmissionFailures());
        b.putInt("submissions_acknowledged", acks.acknowledged);
        // A failed submission and a returned-but-unacknowledged one are different facts and are
        // counted separately: the first says the composer was never handed the update, the second
        // says it was handed over and no commit came back before the cutoff.
        b.putInt("submissions_unacknowledged_clean", acks.unacknowledgedClean);
        b.putInt("submissions_unacknowledged", submissionCount - acks.acknowledged);
        b.putInt("commits", commitCount);
        b.putInt("commits_missing", submissionCount - acks.acknowledged);
        b.putInt("commits_missing_clean", acks.unacknowledgedClean);
        b.putInt("commit_orphans", acks.orphans);
        b.putInt("late_commits", lateCommits);
        b.putInt("failures", failureCount);
        b.putInt("producer_failures", countProducerFailures());
        // Scalars, not arrays: the runner renders an array as one object string and drops the
        // elements, which would make the failure list unreadable in the declared text output.
        // Both lists are rendered in one pass and stop at the same entry, so they always describe
        // the same prefix; each is a whole number of entries inside max_inline_text, except the
        // single cut first entry that failure_entry_truncated reports, and the count that was shown
        // and the fact that anything was cut are stated instead of inferred.
        StringBuilder stages = new StringBuilder(Math.min(maxInlineText, 256));
        StringBuilder reasons = new StringBuilder(Math.min(maxInlineText, 256));
        InlineFailures inline = inlineFailures(stages, reasons);
        b.putString("failure_stages", stages.toString());
        b.putString("failure_reasons", reasons.toString());
        StringBuilder timestamps = new StringBuilder();
        for (int i = 0; i < inline.shown; i++) {
            if (i > 0) {
                timestamps.append(',');
            }
            timestamps.append(failureNs[i]);
        }
        b.putString("failure_timestamps_ns", timestamps.toString());
        b.putInt("failures_shown", inline.shown);
        b.putBoolean("failure_entry_truncated", inline.entryCut);
        b.putBoolean("failure_list_truncated", inline.shown < failureCount);
        b.putLong("last_callback_ns", lastCallbackNs);
        b.putLong("finish_ns", finishNs);
        b.putLong("cutoff_ns", cutoffNs);

        long measuredFirst = 0L;
        long measuredLast = 0L;
        long intervalMin = 0L;
        long intervalMax = 0L;
        long intervalSum = 0L;
        int intervals = 0;
        long previous = 0L;
        for (int i = 0; i < callbackCount; i++) {
            if (!callbackMeasured[i]) {
                continue;
            }
            if (measuredFirst == 0L) {
                measuredFirst = callbackNs[i];
            }
            measuredLast = callbackNs[i];
            if (previous != 0L) {
                long interval = callbackNs[i] - previous;
                intervalSum += interval;
                intervalMin = intervals == 0 ? interval : Math.min(intervalMin, interval);
                intervalMax = Math.max(intervalMax, interval);
                intervals++;
            }
            previous = callbackNs[i];
        }
        b.putLong("measured_first_ns", measuredFirst);
        b.putLong("measured_last_ns", measuredLast);
        b.putLong("measured_span_ns",
                measuredLast > measuredFirst ? measuredLast - measuredFirst : 0L);
        b.putInt("measured_intervals", intervals);
        b.putLong("interval_min_ns", intervalMin);
        b.putLong("interval_max_ns", intervalMax);
        b.putLong("interval_mean_ns", intervals == 0 ? 0L : intervalSum / intervals);
        return b;
    }

    /**
     * Per-callback accounting as machine-readable rows, bounded by the ledger capacity and cut off
     * at {@link #finish(long)}. Row 0 is the header; every later row is one callback sequence with
     * its submission and commit acknowledgement joined on that sequence, and {@code sub_fail},
     * {@code sub_ack} and {@code late} make the absence of a value explicit.
     */
    private String[] recordsLocked() {
        String[] rows = new String[callbackCount + 1];
        rows[0] = "seq,frame,meas,cb_ns,frame_ns,vsync,deadline,expected,late,"
                + "sub_before_ns,sub_after_ns,sub_commit_ns,sub_fail";
        int submission = 0;
        Map<Long, Long> commitsBySequence = new HashMap<>(Math.max(16, commitCount * 2));
        for (int i = 0; i < commitCount; i++) {
            commitsBySequence.put(commitSequence[i], commitNs[i]);
        }
        for (int i = 0; i < callbackCount; i++) {
            long sequence = callbackSequence[i];
            while (submission < submissionCount && submissionSequence[submission] < sequence) {
                submission++;
            }
            boolean hasSubmission = submission < submissionCount
                    && submissionSequence[submission] == sequence;
            Long committed = commitsBySequence.get(sequence);
            StringBuilder row = new StringBuilder(160);
            row.append(sequence).append(',')
                    .append(callbackFrameIndex[i]).append(',')
                    .append(callbackMeasured[i] ? 1 : 0).append(',')
                    .append(callbackNs[i]).append(',')
                    .append(frameTimeNs[i]).append(',')
                    .append(callbackVsyncId[i]).append(',')
                    .append(callbackDeadlineNs[i]).append(',')
                    .append(callbackExpectedNs[i]).append(',')
                    .append(callbackLate[i] ? 1 : 0).append(',');
            if (hasSubmission) {
                row.append(submissionBeforeApplyNs[submission]).append(',')
                        .append(submissionAfterApplyNs[submission]).append(',');
            } else {
                row.append(NO_VALUE).append(',').append(NO_VALUE).append(',');
            }
            row.append(committed == null ? NO_VALUE : Long.toString(committed)).append(',');
            String failure = hasSubmission ? submissionFailure[submission] : null;
            if (failure == null) {
                row.append(NO_VALUE);
            } else {
                row.append('"').append(failure.replace('"', '\'')).append('"');
            }
            rows[i + 1] = row.toString();
        }
        return rows;
    }

    /** Everything the report and the audit need, plus the preallocated-storage verdict. */
    synchronized Bundle summary() {
        return summaryLocked();
    }

    /** The accounting rows exactly as they are written. */
    synchronized String[] records() {
        return recordsLocked();
    }

    /**
     * Renders this repetition's accounting as a status bundle and writes its files.
     *
     * <p>It writes and returns; it does not deliver. Delivery stays on the campaign thread, so a
     * write that outlives its budget cannot deliver a status record after the campaign's own result.
     *
     * <p>Nothing large travels in the bundle. The rows go to a file only, because an array value is
     * rendered by the runner as one object string and is neither readable nor bounded; the complete
     * configuration goes to its own file, because an accepted 65,536-row position table is 393,215
     * characters and would be carried once per repetition. The status record carries the paths, the
     * sizes and the digests, and a reader can verify the digests against the files.
     */
    Bundle emit(RunConfig config, int repetition, Context context) {
        // One snapshot under the monitor, then no monitor at all: the writes below are unbounded
        // from this class's point of view, and a stalled filesystem must not hold a lock that
        // callbacks, the watchdog or the terminal report need.
        Bundle status;
        String[] rows;
        synchronized (this) {
            status = summaryLocked();
            rows = recordsLocked();
        }
        status.putString("run_id", config.nameRunId());
        status.putInt("repetition", repetition);
        status.putString("config_hash", config.configHash());
        String error = writeFile(context, status, "records_file",
                RunConfig.recordsFileName(config.evidenceStem(), repetition), rowsBytes(rows),
                maxInlineText);
        if (error == null) {
            status.putInt("records_file_rows", rows.length - 1);
        }
        String configError = writeFile(context, status, "config_file",
                RunConfig.configFileName(config.evidenceStem()),
                config.configText().getBytes(StandardCharsets.UTF_8), maxInlineText);
        if (error == null) {
            error = configError;
        } else if (configError != null) {
            error = error + "; " + configError;
        }
        if (error != null) {
            status.putBoolean("evidence_missing", true);
            // Two bounded errors joined with "; " would be twice the budget: the joined value is
            // bounded again, so every string this ledger reports stays inside max_inline_text.
            status.putString("evidence_error", RunConfig.bounded(error, maxInlineText));
        }
        return status;
    }

    /** The accounting rows exactly as they are written, newline terminated. */
    private static byte[] rowsBytes(String[] rows) {
        StringBuilder sb = new StringBuilder(rows.length * 48);
        for (String row : rows) {
            sb.append(row).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Writes one evidence file and reports its identity under {@code key}. The digest is taken over
     * the bytes written, so a copied file can be shown to be the reported one; for the configuration
     * file those bytes are exactly the text the configuration hash covers, which makes the reported
     * digest equal to {@code config_hash}.
     */
    static String writeFile(Context context, Bundle status, String key, String fileName,
            byte[] bytes, int maxInlineText) {
        File external = context == null ? null : context.getExternalFilesDir(null);
        if (external == null) {
            String error = RunConfig.bounded("external files directory is not available",
                    maxInlineText);
            status.putString(key + "_error", error);
            return error;
        }
        File directory = new File(external, "sfworkload");
        File target = new File(directory, fileName);
        try {
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("could not create " + directory);
            }
            try (FileOutputStream out = new FileOutputStream(target, false)) {
                out.write(bytes);
            }
            status.putString(key, target.getAbsolutePath());
            status.putInt(key + "_bytes", bytes.length);
            status.putString(key + "_sha256", digest(bytes));
            return null;
        } catch (IOException e) {
            String error = RunConfig.bounded(
                    e.getClass().getSimpleName() + ": " + e.getMessage(), maxInlineText);
            status.putString(key + "_error", error);
            return error;
        } catch (RuntimeException e) {
            String error = RunConfig.bounded(
                    e.getClass().getSimpleName() + ": " + e.getMessage(), maxInlineText);
            status.putString(key + "_error", error);
            return error;
        }
    }

    /** Digest of the exact bytes written, so a copied file can be shown to be the reported one. */
    static String digest(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] sum = digest.digest(bytes);
            StringBuilder hex = new StringBuilder(64);
            for (byte b : sum) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16));
                hex.append(Character.forDigit(b & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            return "unavailable: " + e.getMessage();
        }
    }

    private int countMeasured() {
        int count = 0;
        for (int i = 0; i < callbackCount; i++) {
            if (callbackMeasured[i]) {
                count++;
            }
        }
        return count;
    }

    private int countLate() {
        int count = 0;
        for (int i = 0; i < callbackCount; i++) {
            if (callbackLate[i]) {
                count++;
            }
        }
        return count;
    }

    private int countSubmissionFailures() {
        int count = 0;
        for (int i = 0; i < submissionCount; i++) {
            if (submissionFailure[i] != null) {
                count++;
            }
        }
        return count;
    }

    private int countProducerFailures() {
        int count = 0;
        for (int i = 0; i < failureCount; i++) {
            if (PRODUCER_STAGES.contains(failureStage[i])) {
                count++;
            }
        }
        return count;
    }

    /** Matches every commit acknowledgement to the submission of the same sequence. */
    private Acknowledgments acknowledgments() {
        Acknowledgments acks = new Acknowledgments();
        if (submissionCount == 0) {
            acks.orphans = commitCount;
            return acks;
        }
        Map<Long, Integer> submissionBySequence =
                new HashMap<>(Math.max(16, submissionCount * 2));
        for (int i = 0; i < submissionCount; i++) {
            submissionBySequence.put(submissionSequence[i], i);
        }
        Set<Long> acknowledged = new HashSet<>(Math.max(16, commitCount * 2));
        for (int i = 0; i < commitCount; i++) {
            if (submissionBySequence.containsKey(commitSequence[i])) {
                acknowledged.add(commitSequence[i]);
            } else {
                acks.orphans++;
            }
        }
        acks.acknowledged = acknowledged.size();
        for (int i = 0; i < submissionCount; i++) {
            if (submissionFailure[i] == null && !acknowledged.contains(submissionSequence[i])) {
                acks.unacknowledgedClean++;
            }
        }
        return acks;
    }

    /**
     * Appends the leading failures to the two inline lists.
     *
     * <p>One pass fills both: an entry is appended to both lists or to neither, so
     * {@code failure_stages} and {@code failure_reasons} always describe the same prefix. Whole
     * entries only, so a value never ends mid-token, and the stopping point is the length budget
     * rather than a count: a count derived from {@code capacity} would grow with the configured
     * callback limit, which is the unbounded value this budget exists to remove.
     *
     * <p>The first failure is reported even when it alone exceeds the budget: a truncation marker
     * inside the entry says so, and {@link InlineFailures#entryCut} makes that visible to the
     * reader. An empty list next to a non-zero {@code failures} count would be a worse record than
     * a cut one.
     */
    private InlineFailures inlineFailures(StringBuilder stages, StringBuilder reasons) {
        int shown = 0;
        for (; shown < failureCount; shown++) {
            String reason = failureReason[shown] == null ? "" : failureReason[shown];
            String stagePiece = (shown == 0 ? "" : ",") + failureStage[shown];
            String reasonPiece = (shown == 0 ? "" : " ; ") + failureStage[shown] + ": " + reason;
            if (stages.length() + stagePiece.length() > maxInlineText
                    || reasons.length() + reasonPiece.length() > maxInlineText) {
                break;
            }
            stages.append(stagePiece);
            reasons.append(reasonPiece);
        }
        if (shown == 0 && failureCount > 0) {
            String reason = failureReason[0] == null ? "" : failureReason[0];
            stages.append(RunConfig.bounded(failureStage[0], maxInlineText));
            reasons.append(RunConfig.bounded(failureStage[0] + ": " + reason, maxInlineText));
            return new InlineFailures(1, true);
        }
        return new InlineFailures(shown, false);
    }

    /** How many failures the inline lists describe, and whether the entry itself was cut. */
    private static final class InlineFailures {
        final int shown;
        final boolean entryCut;

        InlineFailures(int shown, boolean entryCut) {
            this.shown = shown;
            this.entryCut = entryCut;
        }
    }

    private static final class Acknowledgments {
        int acknowledged;
        int unacknowledgedClean;
        int orphans;
    }
}
