/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.sfworkload;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Choreographer;
import android.view.SurfaceControl;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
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

    private final RunConfig config;
    private final LayerScene scene;
    private final RunLedger ledger;
    private final Executor commitExecutor;
    private final CompletableFuture<Bundle> result;
    private final Supplier<Bundle> runFacts;
    private final Runnable submissionStopped;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private Choreographer choreographer;
    private long startedNs;
    private long frameIndex;
    private long sequence;
    private int callbacks;
    private boolean measuring;
    private boolean started;
    private boolean stopped;
    private String stopReason = "";

    VsyncLoop(RunConfig config, LayerScene scene, RunLedger ledger, Executor commitExecutor,
            CompletableFuture<Bundle> result, Supplier<Bundle> runFacts,
            Runnable submissionStopped) {
        this.config = config;
        this.scene = scene;
        this.ledger = ledger;
        this.commitExecutor = commitExecutor;
        this.result = result;
        this.runFacts = runFacts;
        this.submissionStopped = submissionStopped;
    }

    /** Posts the first callback; must run on the UI thread. */
    void start() {
        if (started) {
            throw new IllegalStateException("loop is already started");
        }
        choreographer = Choreographer.getInstance();
        startedNs = System.nanoTime();
        started = true;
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
        }
        final boolean measured = measuring;

        ledger.recordCallback(sequence, frameIndex, measured, callbackNs, frameTimeNanos, vsyncId,
                deadlineNs, expectedNs);

        if (timelineFailure != null) {
            ledger.recordFailure("frame-timeline", timelineFailure, callbackNs);
            stop("frame-timeline-unreadable");
            return;
        }
        if (vsyncId == RunConfig.NO_VSYNC_ID) {
            ledger.recordFailure("frame-timeline",
                    "protocol sentinel vsyncId=" + RunConfig.NO_VSYNC_ID + " with deadline="
                            + deadlineNs + " expected=" + expectedNs
                            + " (the sentinel is owned by the callback protocol, not a tunable)",
                    callbackNs);
            stop("frame-timeline-sentinel");
            return;
        }
        // A non-sentinel id is not enough: a timeline whose frame time, deadline or
        // expected-presentation time is missing (or left at its default) cannot attribute the
        // frame, so it fails the timeline instead of being recorded as a valid value.
        String incomplete = incompleteTimeline(frameTimeNanos, deadlineNs, expectedNs);
        if (incomplete != null) {
            ledger.recordFailure("frame-timeline", incomplete, callbackNs);
            stop("frame-timeline-incomplete");
            return;
        }
        if (callbacks > config.maxCallbacks()) {
            ledger.recordFailure("callback", "max_callbacks " + config.maxCallbacks()
                    + " exceeded", callbackNs);
            stop("max-callbacks");
            return;
        }

        if (!submit(frameIndex, vsyncId)) {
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
    private boolean submit(long frame, long vsyncId) {
        final long submissionSequence = sequence;
        final long beforeApplyNs = System.nanoTime();

        SurfaceControl.Transaction transaction;
        try {
            transaction = scene.transaction(frame, vsyncId);
        } catch (RuntimeException e) {
            finishSubmission(submissionSequence, beforeApplyNs, "construct",
                    e.getClass().getSimpleName() + ": " + e.getMessage());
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
        finishSubmission(submissionSequence, beforeApplyNs, "submit", failure);
        return failure == null;
    }

    private void finishSubmission(long submissionSequence, long beforeApplyNs, String stage,
            String failure) {
        final long afterApplyNs = System.nanoTime();
        if (failure != null && "construct".equals(stage)) {
            ledger.recordFailure(stage, failure, afterApplyNs);
        }
        ledger.recordSubmission(submissionSequence, beforeApplyNs, afterApplyNs, failure);
    }

    /** Stops posting, drains the commit observations for a bounded window, then publishes. */
    void stop(String reason) {
        if (stopped) {
            return;
        }
        stopped = true;
        stopReason = reason;
        // Submission has ended. The callback-liveness watchdog must stop counting the drain window
        // as missing callbacks, or a healthy run trips its own watchdog while it drains.
        submissionStopped.run();
        if (choreographer != null) {
            choreographer.removeVsyncCallback(this);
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
        // The configuration is not copied into the result: it is a file, referenced by identity, so
        // the terminal bundle stays bounded whatever the configuration contains.
        summary.putString("config_hash", config.configHash());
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
