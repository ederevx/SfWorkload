/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.sfworkload;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.Trace;
import android.view.Choreographer;
import android.view.SurfaceControl;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Drives the workload from the vsync callbacks of the UI thread.
 *
 * <p>A callback that reaches submission produces one transaction, in warm-up and in the measured
 * interval alike; a callback rejected before submission (sentinel timeline, callback limit) is
 * recorded but produces none. The measured boundary only resets the animation index and starts
 * recording. The loop never catches up with a burst and never paces itself from commit callbacks:
 * the next callback is posted only after the current one finished.
 *
 * <p>Every stage of a callback that can fail — reading the timeline, building the transaction,
 * registering its commit listener, applying it — is accounted separately, so a failure is visible
 * in the ledger instead of escaping the callback path.
 */
final class VsyncLoop implements Choreographer.VsyncCallback {

    private static final long NANOS_PER_MILLI = 1000000L;
    private static final int TRACE_COOKIE_WARMUP = 0x51f011;
    private static final int TRACE_COOKIE_MEASURE = 0x51f012;
    private static final String TRACE_WARMUP = "SFWorkload:Warmup";
    private static final String TRACE_MEASURE = "SFWorkload:Measure";

    private final RunConfig config;
    private final LayerScene scene;
    private final RunLedger ledger;
    private final Executor commitExecutor;
    private final CompletableFuture<Bundle> result;
    private final Supplier<Bundle> runFacts;
    private final Runnable submissionStopped;
    private final ModeEvidence renderEvidence;
    private final IntSupplier surfaceGeneration;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private Choreographer choreographer;
    private long startedNs;
    private long measuredStartNs = -1L;
    private long stoppedNs = -1L;
    private long frameIndex;
    /** Continuous visual scene index: frame 0 is presented at create(), first callback uses 1. */
    private long sceneFrameIndex = 1L;
    private long sequence;
    private int callbacks;
    private boolean measuring;
    private boolean started;
    private boolean stopped;
    private String stopReason = "";

    VsyncLoop(RunConfig config, LayerScene scene, RunLedger ledger, Executor commitExecutor,
            CompletableFuture<Bundle> result, Supplier<Bundle> runFacts,
            Runnable submissionStopped, ModeEvidence renderEvidence,
            IntSupplier surfaceGeneration) {
        this.config = config;
        this.scene = scene;
        this.ledger = ledger;
        this.commitExecutor = commitExecutor;
        this.result = result;
        this.runFacts = runFacts;
        this.submissionStopped = submissionStopped;
        this.renderEvidence = renderEvidence;
        this.surfaceGeneration = surfaceGeneration;
    }

    /** Posts the first callback; must run on the UI thread. */
    void start() {
        if (started) {
            throw new IllegalStateException("loop is already started");
        }
        choreographer = Choreographer.getInstance();
        startedNs = System.nanoTime();
        started = true;
        Trace.beginAsyncSection(TRACE_WARMUP, TRACE_COOKIE_WARMUP);
        choreographer.postVsyncCallback(this);
    }

    @Override
    public void onVsync(Choreographer.FrameData data) {
        final long callbackNs = System.nanoTime();
        if (stopped) {
            return;
        }

        // Reading the timeline is its own stage: the getters are outside the try that submits, and a
        // missing or default timeline is recorded as missing timestamps, not only as an id.
        long frameTimeNanos = -1L;
        long vsyncId = RunConfig.NO_VSYNC_ID;
        long deadlineNs = -1L;
        long expectedNs = -1L;
        String timelineFailure = null;
        try {
            frameTimeNanos = data.getFrameTimeNanos();
            Choreographer.FrameTimeline timeline = data.getPreferredFrameTimeline();
            if (timeline == null) {
                timelineFailure = "callback has no preferred frame timeline";
            } else {
                vsyncId = timeline.getVsyncId();
                deadlineNs = timeline.getDeadlineNanos();
                expectedNs = timeline.getExpectedPresentationTimeNanos();
            }
        } catch (RuntimeException e) {
            timelineFailure = "reading the frame timeline failed: " + e;
        }

        callbacks++;
        sequence++;

        final long elapsedNs = callbackNs - startedNs;
        if (!measuring && elapsedNs >= config.warmupMs() * NANOS_PER_MILLI) {
            measuring = true;
            frameIndex = 0L;
            measuredStartNs = callbackNs;
            Trace.endAsyncSection(TRACE_WARMUP, TRACE_COOKIE_WARMUP);
            Trace.beginAsyncSection(TRACE_MEASURE, TRACE_COOKIE_MEASURE);
        }
        final boolean measured = measuring;

        ledger.recordCallback(sequence, frameIndex, measured, callbackNs, frameTimeNanos, vsyncId,
                deadlineNs, expectedNs);

        if (timelineFailure != null) {
            ledger.recordFailure("frame-timeline", timelineFailure, callbackNs);
            recordCompositeRenderRow(sequence, measured, -1L, -1L, -1L, -1L, -1L,
                    0, 0, 0, 0L, false, timelineFailure);
            stop("frame-timeline-unreadable");
            return;
        }
        if (vsyncId == RunConfig.NO_VSYNC_ID) {
            String failure = "protocol sentinel vsyncId=" + RunConfig.NO_VSYNC_ID;
            ledger.recordFailure("frame-timeline", failure, callbackNs);
            recordCompositeRenderRow(sequence, measured, -1L, -1L, -1L, -1L, -1L,
                    0, 0, 0, 0L, false, failure);
            stop("frame-timeline-sentinel");
            return;
        }
        // A non-sentinel id is not enough: a timeline whose frame time, deadline or
        // expected-presentation time is missing (or left at its default) cannot attribute the
        // frame, so it fails the timeline instead of being recorded as a valid value.
        String incomplete = incompleteTimeline(frameTimeNanos, deadlineNs, expectedNs);
        if (incomplete != null) {
            ledger.recordFailure("frame-timeline", incomplete, callbackNs);
            recordCompositeRenderRow(sequence, measured, -1L, -1L, -1L, -1L, -1L,
                    0, 0, 0, 0L, false, incomplete);
            stop("frame-timeline-incomplete");
            return;
        }
        if (callbacks > config.maxCallbacks()) {
            String failure = "max_callbacks " + config.maxCallbacks() + " exceeded";
            ledger.recordFailure("callback", failure, callbackNs);
            recordCompositeRenderRow(sequence, measured, -1L, -1L, -1L, -1L, -1L,
                    0, 0, 0, 0L, false, failure);
            stop("max-callbacks");
            return;
        }

        if (!submit(sceneFrameIndex++, vsyncId, measured)) {
            frameIndex++;
            stop("submit-failed");
            return;
        }
        frameIndex++;

        if (measured && elapsedNs >= (config.warmupMs() + (long) config.durationMs())
                * NANOS_PER_MILLI) {
            stop("duration-complete");
            return;
        }
        choreographer.postVsyncCallback(this);
    }

    /**
     * Names the first timeline value that cannot attribute a frame, or returns {@code null} when the
     * timeline is complete. A frame time, a deadline and an expected-presentation time are each
     * required; a non-positive value means the timeline did not carry it.
     */
    private static String incompleteTimeline(long frameTimeNanos, long deadlineNs,
            long expectedNs) {
        if (frameTimeNanos <= 0L) {
            return "frame timeline has no frame time (frame_time_ns=" + frameTimeNanos
                    + ", deadline_ns=" + deadlineNs + ", expected_ns=" + expectedNs + ")";
        }
        if (deadlineNs <= 0L) {
            return "frame timeline has no deadline (frame_time_ns=" + frameTimeNanos
                    + ", deadline_ns=" + deadlineNs + ", expected_ns=" + expectedNs + ")";
        }
        if (expectedNs <= 0L) {
            return "frame timeline has no expected-presentation time (frame_time_ns="
                    + frameTimeNanos + ", deadline_ns=" + deadlineNs + ", expected_ns="
                    + expectedNs + ")";
        }
        return null;
    }

    /**
     * One submission, staged: construction, listener registration and application are separate
     * observable failures. Returns whether the submission was handed to the compositor.
     */
    private boolean submit(long frame, long vsyncId, boolean measured) {
        final long submissionSequence = sequence;
        final long beforeApplyNs = System.nanoTime();

        SurfaceControl.Transaction transaction;
        try {
            transaction = scene.transaction(frame, vsyncId);
        } catch (RuntimeException e) {
            finishSubmission(submissionSequence, beforeApplyNs, "construct",
                    e.getClass().getSimpleName() + ": " + e.getMessage(), measured);
            return false;
        }

        String failure = null;
        try {
            try {
                transaction.addTransactionCommittedListener(commitExecutor,
                        () -> ledger.recordCommit(submissionSequence, System.nanoTime()));
            } catch (RuntimeException e) {
                failure = "listener: " + e.getClass().getSimpleName() + ": " + e.getMessage();
                ledger.recordFailure("listener", failure, System.nanoTime());
            }
            transaction.apply();
        } catch (RuntimeException e) {
            String applyFailure = "apply: " + e.getClass().getSimpleName() + ": " + e.getMessage();
            ledger.recordFailure("apply", applyFailure, System.nanoTime());
            failure = failure == null ? applyFailure : failure + "; " + applyFailure;
        } finally {
            transaction.close();
        }
        finishSubmission(submissionSequence, beforeApplyNs, "submit", failure, measured);
        return failure == null;
    }

    private void finishSubmission(long submissionSequence, long beforeApplyNs, String stage,
            String failure, boolean measured) {
        final long afterApplyNs = System.nanoTime();
        if (failure != null && "construct".equals(stage)) {
            ledger.recordFailure(stage, failure, afterApplyNs);
        }
        ledger.recordSubmission(submissionSequence, beforeApplyNs, afterApplyNs, failure);
        if (config.isSfComposite()) {
            long checksum = config.seed() ^ (submissionSequence * 0x9E3779B97F4A7C15L);
            recordCompositeRenderRow(
                    submissionSequence, measured, beforeApplyNs, -1L, afterApplyNs, -1L, -1L,
                    config.layerCount(), 1, config.layerCount(), checksum,
                    failure == null, failure == null ? "" : failure);
        }
    }

    private void recordCompositeRenderRow(long sequenceValue, boolean measured,
            long renderStartNs, long geometryEndNs, long drawEndNs, long swapStartNs,
            long swapEndNs, int drawCalls, int passes, int completedInstances, long checksum,
            boolean success, String error) {
        if (renderEvidence == null || !config.isSfComposite()) {
            return;
        }
        String safeError = error == null ? ""
                : error.replace(',', ';').replace('\n', ' ').replace('\r', ' ');
        int generation = surfaceGeneration == null ? -1 : surfaceGeneration.getAsInt();
        StringBuilder sb = new StringBuilder(192);
        sb.append(sequenceValue).append(',').append(measured ? "measured" : "warmup").append(',')
                .append(measured ? 1 : 0).append(',').append(config.payload()).append(',')
                .append(Process.myTid()).append(',').append(generation).append(',')
                .append(renderStartNs).append(',').append(geometryEndNs).append(',')
                .append(drawEndNs).append(',').append(swapStartNs).append(',')
                .append(swapEndNs).append(',').append(drawCalls).append(',').append(passes)
                .append(',').append(completedInstances).append(',').append(checksum).append(',')
                .append(success ? 1 : 0).append(',').append(safeError);
        renderEvidence.addRenderRow(sb.toString());
    }

    /** Stops posting, drains the commit observations for a bounded window, then publishes. */
    void stop(String reason) {
        if (stopped) {
            return;
        }
        stopped = true;
        stopReason = reason;
        stoppedNs = System.nanoTime();
        // Submission has ended. The callback-liveness watchdog must stop counting the drain window
        // as missing callbacks, or a healthy run trips its own watchdog while it drains.
        submissionStopped.run();
        if (choreographer != null) {
            choreographer.removeVsyncCallback(this);
        }
        if (measuring) {
            Trace.endAsyncSection(TRACE_MEASURE, TRACE_COOKIE_MEASURE);
        } else {
            Trace.endAsyncSection(TRACE_WARMUP, TRACE_COOKIE_WARMUP);
        }
        handler.postDelayed(this::publish, config.drainTimeoutMs());
    }

    private void publish() {
        if (result.isDone()) {
            return;
        }
        ledger.finish(System.nanoTime());
        Bundle summary = ledger.summary();
        summary.putString("stop_reason", stopReason);
        summary.putLong("start_ns", startedNs);
        summary.putLong("warmup_end_ns", measuredStartNs);
        summary.putLong("measure_start_ns", measuredStartNs);
        summary.putLong("stop_ns", stoppedNs);
        summary.putLong("publish_ns", System.nanoTime());
        // The configuration is not copied into the result: it is a file, referenced by identity, so
        // the terminal bundle stays bounded whatever the configuration contains.
        summary.putString("config_hash", config.configHash());
        if (config.isSfComposite()) {
            summary.putString("payload", config.payload());
            summary.putLong("layer_count", config.layerCount());
            summary.putLong("coverage_permille", config.coveragePermille());
            summary.putLong("resolved_coverage_permille", config.coveragePermille());
        }
        // The run facts are taken before the future is completed, so the reader never observes a
        // bundle that is still being written.
        summary.putBundle("display", runFacts.get());
        result.complete(summary);
    }

    boolean isRunning() {
        return started && !stopped;
    }

    String stopReason() {
        return stopReason;
    }
}
