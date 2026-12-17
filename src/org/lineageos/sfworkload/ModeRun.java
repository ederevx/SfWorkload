/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.os.Trace;
import android.view.Choreographer;
import android.view.FrameMetrics;
import android.view.Window;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Runs the hwui, app and game modes from the UI thread's Choreographer callbacks.
 *
 * <p>hwui mode keeps a hardware-accelerated View continuously drawing changing display lists; the
 * framework HWUI RenderThread creates and reports its own session. app/game modes create one
 * explicit public PerformanceHintManager session on the stable owned worker TIDs; each intended
 * frame runs one deterministic worker cycle and the View consumes its checksum in the displayed
 * frame. Evidence is buffered here and in {@link ModeEvidence} and written only after the loop has
 * stopped.
 */
final class ModeRun implements Choreographer.VsyncCallback {

    private static final long NANOS_PER_MILLI = 1000000L;
    private static final int TRACE_COOKIE_WARMUP = 0x51f001;
    private static final int TRACE_COOKIE_MEASURE = 0x51f002;
    private static final String TRACE_WARMUP = "SFWorkload:Warmup";
    private static final String TRACE_MEASURE = "SFWorkload:Measure";

    private static final class ModeFrame {
        long sequence;
        long frameIndex;
        String phase;
        boolean measured;
        long callbackNs;
        long uptimeNs;
        long frameTimeNs;
        long vsyncId;
        long deadlineNs;
        long expectedNs;
        boolean late;
        long submissionNs;
        long drawStartNs;
        long drawEndNs;
        long geometryEndNs = -1L;
        long renderStartNs = -1L;
        long swapStartNs = -1L;
        long swapEndNs = -1L;
        long producerTid = -1L;
        int surfaceGeneration = -1;
        int drawCalls;
        int renderPasses;
        int completedInstances;
        boolean renderSuccess;
        boolean renderSwapped;
        long renderedSequence;
        long renderedChecksum;
        int workUnits;
        long targetNs;
        long actualWorkNs;
        long cycleStartNs;
        long cycleEndNs;
        boolean reportAttempted;
        long reportStartNs;
        long reportEndNs;
        long reportSequence;
        boolean reportOk;
        boolean reportUnresolved;
        String reportError;
        String workerTids;
        long[] workerStartNs = new long[0];
        long[] workerEndNs = new long[0];
        long[] workerDurationNs = new long[0];
        long completedWorkUnits;
        long resultChecksum;
        String error;
        boolean sessionRowAdded;
    }

    private final WorkloadActivity activity;
    private final RunConfig config;
    private final RunLedger ledger;
    private final ModeEvidence evidence;
    private final ModeWorkloadView view;
    private final CompletableFuture<Bundle> result;
    private final Supplier<Bundle> runFacts;
    private final Runnable submissionStopped;
    private final AtomicBoolean submissionStoppedCalled = new AtomicBoolean(false);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<Long, ModeFrame> frames = new LinkedHashMap<>();
    private final Map<Long, ModeFrame> framesByVsyncId = new HashMap<>();
    private ModeFrame pendingDrawRow;

    private Choreographer choreographer;
    private long startedNs;
    private long startWallMs;
    private long startElapsedRealtimeNs;
    private long sequence;
    private long frameIndex;
    private int callbacks;
    private int measuredCallbacks;
    private int drawCallbacks;
    private int metricsCallbacks;
    private int metricDrops;
    private int measuredDrawCallbacks;
    private int measuredMetricsCallbacks;
    private int measuredMetricsMatched;
    private int metricsUnmatched;
    private int metricsAssociationVsync;
    private int metricsAssociationIntended;
    private int metricsAssociationNone;
    private int renderSubmitted;
    private int renderDrawn;
    private int renderMissing;
    private int renderMismatch;
    private boolean renderValidationFailed;
    private boolean metricsBegin;
    private boolean traceWarmupBegun;
    private boolean traceMeasureBegun;
    private boolean measuring;
    private boolean started;
    private boolean stopped;
    private boolean published;
    private boolean failed;
    private String stopReason = "";
    private long warmupStartNs;
    private long measuredStartNs;
    private long measuredLastNs;
    private long measuredFirstNs;
    private long stopNs;
    private long stopWallMs;
    private long stopElapsedRealtimeNs;
    private long publishNs;
    private long publishWallMs;
    private long publishElapsedRealtimeNs;
    private String cleanupError;
    private volatile String currentPhase = "warmup";

    private HintWorkerPool pool;
    private Window.OnFrameMetricsAvailableListener metricsListener;
    private boolean metricsRegistered;
    private long sessionCycles;
    private long sessionReportSuccesses;
    private long sessionReportFailures;
    private long sessionReportAttempted;
    private long sessionReportUnresolved;
    private long sessionReportUnattempted;
    private long sessionCompletedWorkUnits;
    private String sessionError;
    private int sessionWorkerCount;
    private int[] sessionWorkerTids;
    private long sessionTargetNanos;
    private long sessionPreferredRateNanos;

    ModeRun(WorkloadActivity activity, RunConfig config, RunLedger ledger, ModeEvidence evidence,
            ModeWorkloadView view, CompletableFuture<Bundle> result, Supplier<Bundle> runFacts,
            Runnable submissionStopped) {
        this.activity = activity;
        this.config = config;
        this.ledger = ledger;
        this.evidence = evidence;
        this.view = view;
        this.result = result;
        this.runFacts = runFacts;
        this.submissionStopped = submissionStopped;
    }

    /** Starts the UI loop; must be called on the UI thread. */
    void start() {
        if (started) {
            throw new IllegalStateException("mode run is already started");
        }
        started = true;
        choreographer = Choreographer.getInstance();
        evidence.putSummaryString("mode", config.mode());
        evidence.putSummaryString("package", activity.getPackageName());
        ApplicationInfo appInfo = activity.getApplicationInfo();
        evidence.putSummaryString("application_category",
                Integer.toString(appInfo == null ? ApplicationInfo.CATEGORY_UNDEFINED
                        : appInfo.category));
        evidence.putSummaryLong("uid", Process.myUid());
        evidence.putSummaryLong("pid", Process.myPid());
        evidence.putSummaryLong("ui_tid", Process.myTid());
        evidence.putSummaryString("process_thread_identities", threadIdentities());
        evidence.putSummaryString("clock_domain_phase", "System.nanoTime monotonic (ns)");
        evidence.putSummaryString("clock_domain_work", "SystemClock.uptimeNanos (ns)");
        evidence.putSummaryString("clock_domain_wall", "System.currentTimeMillis (ms)");
        evidence.putSummaryLong("seed", config.seed());
        evidence.putSummaryLong("work_units", config.workUnits());
        evidence.putSummaryLong("target_duration_ms", config.targetDurationMs());
        evidence.putSummaryLong("target_duration_nanos", config.targetDurationNanos());
        evidence.putSummaryLong("worker_count", config.workerCount());
        evidence.putSummaryLong("burst_period_cycles", config.burstPeriodCycles());
        evidence.putSummaryLong("burst_length_cycles", config.burstLengthCycles());
        evidence.putSummaryLong("burst_work_units", config.burstWorkUnits());
        evidence.putSummaryLong("hwui_draw_ops", config.hwuiDrawOps());
        evidence.putSummaryString("payload", config.payload());
        evidence.putSummaryLong("coverage_permille", config.coveragePermille());
        evidence.putSummaryLong("mesh_grid", config.meshGrid());
        evidence.putSummaryLong("instance_count", config.instanceCount());
        evidence.putSummaryLong("shader_iterations", config.shaderIterations());
        evidence.putSummaryLong("render_passes", config.renderPasses());
        evidence.putSummaryLong("render_scale_permille", config.renderScalePermille());
        evidence.putSummaryBoolean("animate_transform", config.animateTransform());
        if (config.isForestGles()) {
            int b = config.forestBranchCount();
            int g = config.meshGrid();
            int n = config.instanceCount();
            evidence.putSummaryLong("forest_tree_count", n);
            evidence.putSummaryLong("forest_branch_count", b);
            evidence.putSummaryLong("forest_canopy_clusters", b + 1);
            evidence.putSummaryLong("forest_shadow_map_px", config.forestShadowMapPx());
            evidence.putSummaryLong("forest_terrain_vertices", ForestMesh.terrainVertexCount(g));
            evidence.putSummaryLong("forest_terrain_indices", ForestMesh.terrainIndexCount(g));
            evidence.putSummaryLong("forest_wood_vertices", ForestMesh.woodVertexCount(b));
            evidence.putSummaryLong("forest_wood_indices", ForestMesh.woodIndexCount(b));
            evidence.putSummaryLong("forest_foliage_vertices", ForestMesh.foliageVertexCount(b));
            evidence.putSummaryLong("forest_foliage_indices", ForestMesh.foliageIndexCount(b));
            evidence.putSummaryLong("forest_draw_calls_per_frame",
                    config.forestDrawCallsPerFrame());
            if (config.hasForestLeaves()) {
                evidence.putSummaryLong("forest_leaf_physics_version",
                        config.forestLeafPhysicsVersion());
                evidence.putSummaryLong("forest_leaf_count",
                        config.forestLeafCount());
                evidence.putSummaryLong("forest_leaf_substeps",
                        config.forestLeafSubsteps());
                evidence.putSummaryLong("forest_leaf_simulation_hz",
                        ForestLeaves.SIMULATION_HZ);
                evidence.putSummaryLong("forest_leaf_integrations_per_frame",
                        (long) config.forestLeafCount() * config.forestLeafSubsteps());
                evidence.putSummaryLong("forest_leaf_draw_calls_per_frame",
                        config.renderPasses() - 1);
                evidence.putSummaryLong("forest_completed_instances_per_frame",
                        config.forestCompletedInstancesPerFrame());
            }
        }
        evidence.putSummaryLong("layer_count", config.layerCount());
        evidence.putSummaryString("config_hash", config.configHash());
        evidence.putSummaryString("run_id", config.nameRunId());
        if (config.isHwuiAgs()) {
            evidence.putSummaryString("agsl_shader_hash", ModeWorkloadView.agslSourceHash());
        }
        if (view != null) {
            view.setDrawListener(this::onDrawComplete);
        }

        if (RunConfig.MODE_APP.equals(config.mode()) || RunConfig.MODE_GAME.equals(config.mode())) {
            pool = new HintWorkerPool(activity, config,
                    config.isEnginePayload() ? activity.engineSurface() : null);
            try {
                pool.start();
            } catch (HintWorkerPool.SessionException e) {
                failStartup("session", e.getMessage());
                return;
            }
            sessionWorkerCount = config.workerCount();
            sessionTargetNanos = pool.targetDurationNanos();
            sessionPreferredRateNanos = pool.preferredUpdateRateNanos();
            sessionWorkerTids = pool.workerTids();
            evidence.putSummaryString("worker_thread_identities",
                    pool.workerThreadIdentities());
            evidence.putSummaryString("process_thread_identities", threadIdentities());
        }
        metricsListener = (window, frameMetrics, dropCount) -> onFrameMetrics(
                frameMetrics, dropCount);
        try {
            activity.getWindow().addOnFrameMetricsAvailableListener(metricsListener, handler);
            metricsRegistered = true;
        } catch (RuntimeException e) {
            ledger.recordFailure("frame-metrics", e.toString(), System.nanoTime());
        }
        // Warmup starts only after worker/session and metrics preparation succeeded, so slow
        // startup does not consume the configured warmup interval.
        startedNs = System.nanoTime();
        warmupStartNs = startedNs;
        startWallMs = System.currentTimeMillis();
        startElapsedRealtimeNs = SystemClock.elapsedRealtimeNanos();
        evidence.putSummaryLong("start_ns", startedNs);
        evidence.putSummaryLong("start_wall_ms", startWallMs);
        evidence.putSummaryLong("start_elapsed_realtime_ns", startElapsedRealtimeNs);
        Trace.beginAsyncSection(TRACE_WARMUP, TRACE_COOKIE_WARMUP);
        traceWarmupBegun = true;
        choreographer.postVsyncCallback(this);
    }

    private void failStartup(String stage, String message) {
        String reason = message == null ? stage + " failed" : stage + ": " + message;
        if (sessionError == null) {
            sessionError = reason;
        }
        failed = true;
        ledger.recordFailure(stage, reason, System.nanoTime());
        stopped = true;
        stopReason = "startup-failed";
        notifySubmissionStopped();
        if (traceWarmupBegun) {
            Trace.endAsyncSection(TRACE_WARMUP, TRACE_COOKIE_WARMUP);
            traceWarmupBegun = false;
        }
        cleanupSession();
        publish();
    }

    private void notifySubmissionStopped() {
        if (submissionStopped != null
                && submissionStoppedCalled.compareAndSet(false, true)) {
            submissionStopped.run();
        }
    }

    private String threadIdentities() {
        List<String> identities = new ArrayList<>();
        try {
            java.io.File taskDir = new java.io.File("/proc/self/task");
            java.io.File[] tasks = taskDir.listFiles();
            if (tasks != null) {
                java.util.Arrays.sort(tasks);
                for (java.io.File task : tasks) {
                    String name = "";
                    try {
                        java.io.File comm = new java.io.File(task, "comm");
                        byte[] buffer = new byte[64];
                        try (java.io.FileInputStream in = new java.io.FileInputStream(comm)) {
                            int n = in.read(buffer);
                            if (n > 0) {
                                name = new String(buffer, 0, n,
                                        java.nio.charset.StandardCharsets.US_ASCII).trim();
                            }
                        }
                    } catch (RuntimeException | java.io.IOException ignored) {
                        name = "?";
                    }
                    identities.add(task.getName() + ":" + name.replace(' ', '_'));
                }
            }
        } catch (RuntimeException ignored) {
            // Thread list is diagnostic; it is reported as unavailable rather than failing a run.
        }
        return String.join(";", identities);
    }

    @Override
    public void onVsync(Choreographer.FrameData data) {
        final long callbackNs = System.nanoTime();
        final long uptimeNs = SystemClock.uptimeNanos();
        if (stopped) {
            return;
        }
        if (pendingDrawRow != null) {
            String failure = "render-consumption: previous cycle "
                    + pendingDrawRow.sequence + " was not drawn before being replaced";
            renderValidationFailed = true;
            renderMissing++;
            ledger.recordFailure("render-consumption", failure, System.nanoTime());
            stop("render-consumption");
            return;
        }
        long frameTimeNs = -1L;
        long vsyncId = RunConfig.NO_VSYNC_ID;
        long deadlineNs = -1L;
        long expectedNs = -1L;
        String timelineFailure = null;
        try {
            frameTimeNs = data.getFrameTimeNanos();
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
            currentPhase = "measured";
            Trace.endAsyncSection(TRACE_WARMUP, TRACE_COOKIE_WARMUP);
            traceWarmupBegun = false;
            Trace.beginAsyncSection(TRACE_MEASURE, TRACE_COOKIE_MEASURE);
            traceMeasureBegun = true;
            evidence.putSummaryLong("warmup_end_ns", measuredStartNs);
            evidence.putSummaryLong("measure_start_ns", measuredStartNs);
        }
        final boolean measured = measuring;
        final String phase = measured ? "measured" : "warmup";
        if (measured) {
            measuredCallbacks++;
            if (measuredFirstNs == 0L) {
                measuredFirstNs = callbackNs;
            }
            measuredLastNs = callbackNs;
        }
        ledger.recordCallback(sequence, frameIndex, measured, callbackNs, frameTimeNs, vsyncId,
                deadlineNs, expectedNs);

        ModeFrame row = new ModeFrame();
        row.sequence = sequence;
        row.frameIndex = frameIndex;
        row.phase = phase;
        row.measured = measured;
        row.callbackNs = callbackNs;
        row.uptimeNs = uptimeNs;
        row.frameTimeNs = frameTimeNs;
        row.vsyncId = vsyncId;
        row.deadlineNs = deadlineNs;
        row.expectedNs = expectedNs;
        row.late = deadlineNs >= 0L && callbackNs > deadlineNs;
        row.submissionNs = -1L;
        row.drawStartNs = -1L;
        row.drawEndNs = -1L;
        row.renderedSequence = -1L;
        row.renderedChecksum = 0L;
        row.reportSequence = -1L;
        row.workerTids = "";
        frames.put(sequence, row);

        if (timelineFailure != null) {
            ledger.recordFailure("frame-timeline", timelineFailure, callbackNs);
            row.error = timelineFailure;
            stop("frame-timeline-unreadable");
            return;
        }
        if (vsyncId == RunConfig.NO_VSYNC_ID) {
            String failure = "protocol sentinel vsyncId=" + RunConfig.NO_VSYNC_ID;
            ledger.recordFailure("frame-timeline", failure, callbackNs);
            row.error = failure;
            stop("frame-timeline-sentinel");
            return;
        }
        String incomplete = incompleteTimeline(frameTimeNs, deadlineNs, expectedNs);
        if (incomplete != null) {
            ledger.recordFailure("frame-timeline", incomplete, callbackNs);
            row.error = incomplete;
            stop("frame-timeline-incomplete");
            return;
        }
        if (callbacks > config.maxCallbacks()) {
            String failure = "max_callbacks " + config.maxCallbacks() + " exceeded";
            ledger.recordFailure("callback", failure, callbackNs);
            row.error = failure;
            stop("max-callbacks");
            return;
        }
        framesByVsyncId.put(vsyncId, row);

        Trace.beginSection("SFWorkload:" + config.mode() + ":frame");
        try {
            if (RunConfig.MODE_HWUI.equals(config.mode())) {
                long frameChecksum = config.isHwuiAgs() ? (config.seed() ^ sequence) : 0L;
                row.resultChecksum = frameChecksum;
                view.setFrame(sequence, frameIndex, frameChecksum, config.isHwuiAgs());
                view.requestLayout();
                view.postInvalidateOnAnimation();
                view.invalidate();
                pendingDrawRow = row;
                if (row.measured) {
                    renderSubmitted++;
                }
                row.submissionNs = System.nanoTime();
            } else {
                int workUnits = config.workUnitsForCycle(sequence);
                row.workUnits = workUnits;
                row.targetNs = config.targetDurationNanos();
                HintWorkerPool.CycleResult cycle = pool.runCycle(sequence, frameIndex, phase,
                        workUnits, config.seed(), config.callbackTimeoutMs());
                row.actualWorkNs = cycle.actualDurationNanos;
                row.cycleStartNs = cycle.cycleStartNs;
                row.cycleEndNs = cycle.cycleEndNs;
                row.reportAttempted = cycle.reportAttempted;
                row.reportStartNs = cycle.reportStartNs;
                row.reportEndNs = cycle.reportEndNs;
                row.reportSequence = cycle.reportSequence;
                row.reportOk = cycle.reportOk;
                row.reportUnresolved = cycle.reportUnresolved;
                row.reportError = cycle.reportError;
                row.completedWorkUnits = cycle.completedWorkUnits;
                row.resultChecksum = cycle.resultChecksum;
                row.workerTids = joinInts(cycle.workerTids);
                row.workerStartNs = cycle.startsNs == null ? new long[0]
                        : cycle.startsNs.clone();
                row.workerEndNs = cycle.endsNs == null ? new long[0]
                        : cycle.endsNs.clone();
                row.workerDurationNs = new long[row.workerStartNs.length];
                for (int w = 0; w < row.workerStartNs.length; w++) {
                    row.workerDurationNs[w] = row.workerEndNs[w] - row.workerStartNs[w];
                }
                if (cycle.workerTids != null) {
                    sessionWorkerTids = cycle.workerTids.clone();
                }
                if (cycle.error != null) {
                    row.error = cycle.error;
                    if (sessionError == null) {
                        sessionError = cycle.error;
                    }
                    ledger.recordFailure("session", cycle.error, System.nanoTime());
                }
                if (config.isEnginePayload()) {
                    row.geometryEndNs = cycle.geometryEndNs;
                    row.renderStartNs = cycle.renderStartNs;
                    row.swapStartNs = cycle.swapStartNs;
                    row.swapEndNs = cycle.swapEndNs;
                    row.drawStartNs = cycle.renderStartNs;
                    row.drawEndNs = cycle.drawEndNs;
                    row.drawCalls = cycle.drawCalls;
                    row.renderPasses = cycle.renderPasses;
                    row.completedInstances = cycle.completedInstances;
                    row.renderSuccess = cycle.renderSuccess;
                    row.renderSwapped = cycle.renderSwapped;
                    row.producerTid = pool.engineOwnerTid();
                    row.surfaceGeneration = activity.surfaceGeneration();
                    if (cycle.error == null) {
                        row.renderedSequence = sequence;
                        row.renderedChecksum = cycle.resultChecksum;
                        row.submissionNs = cycle.swapEndNs;
                        drawCallbacks++;
                        if (row.measured) {
                            renderSubmitted++;
                            measuredDrawCallbacks++;
                        }
                    }
                } else if (cycle.error == null) {
                    view.setFrame(sequence, frameIndex, cycle.resultChecksum, true);
                    view.invalidate();
                    pendingDrawRow = row;
                    if (row.measured) {
                        renderSubmitted++;
                    }
                    row.submissionNs = System.nanoTime();
                }
            }
        } catch (Throwable t) {
            String failure = t.getClass().getSimpleName() + ": " + t.getMessage();
            row.error = failure;
            if (sessionError == null) {
                sessionError = failure;
            }
            ledger.recordFailure("workload", failure, System.nanoTime());
        } finally {
            Trace.endSection();
            if (!RunConfig.MODE_HWUI.equals(config.mode())) {
                recordSessionRow(row);
            }
        }

        if (row.error != null) {
            stop("workload-failed");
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

    private void recordSessionRow(ModeFrame row) {
        if (row.sessionRowAdded) {
            return;
        }
        evidence.addSessionRow(sessionRow(row));
        row.sessionRowAdded = true;
        sessionCycles++;
        sessionCompletedWorkUnits += row.completedWorkUnits;
        if (!row.reportAttempted) {
            sessionReportUnattempted++;
        } else {
            sessionReportAttempted++;
            if (row.reportUnresolved) {
                sessionReportUnresolved++;
            } else if (row.reportOk) {
                sessionReportSuccesses++;
            } else {
                sessionReportFailures++;
            }
        }
    }

    private static String incompleteTimeline(long frameTimeNanos, long deadlineNs,
            long expectedNs) {
        if (frameTimeNanos <= 0L) {
            return "frame timeline has no frame time";
        }
        if (deadlineNs <= 0L) {
            return "frame timeline has no deadline";
        }
        if (expectedNs <= 0L) {
            return "frame timeline has no expected presentation time";
        }
        return null;
    }

    private void onDrawComplete(long sequenceValue, long checksum, long startNs, long endNs) {
        if (stopped && published) {
            return;
        }
        drawCallbacks++;
        ModeFrame row = frames.get(sequenceValue);
        if (row == null) {
            return;
        }
        row.drawStartNs = startNs;
        row.drawEndNs = endNs;
        row.renderedSequence = sequenceValue;
        row.renderedChecksum = checksum;
        if (row.measured) {
            measuredDrawCallbacks++;
        }
        if (pendingDrawRow == row) {
            pendingDrawRow = null;
        }
    }

    private void onFrameMetrics(FrameMetrics metrics, int dropCount) {
        try {
            metricsCallbacks++;
            metricDrops += Math.max(0, dropCount);
            long deliveryNs = System.nanoTime();
            long total = metrics.getMetric(FrameMetrics.TOTAL_DURATION);
            long layout = metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION);
            long draw = metrics.getMetric(FrameMetrics.DRAW_DURATION);
            long sync = metrics.getMetric(FrameMetrics.SYNC_DURATION);
            long command = metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION);
            long swap = metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION);
            long gpu = metrics.getMetric(FrameMetrics.GPU_DURATION);
            long intended = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP);
            long vsync = metrics.getMetric(FrameMetrics.VSYNC_TIMESTAMP);
            long deadline = metrics.getMetric(FrameMetrics.DEADLINE);
            long firstDraw = metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME);
            long metricVsyncId = metricVsyncId(metrics);
            ModeFrame matched = null;
            String association = "none";
            if (metricVsyncId != RunConfig.NO_VSYNC_ID) {
                matched = framesByVsyncId.get(metricVsyncId);
                if (matched != null) {
                    association = "vsync_id";
                    metricsAssociationVsync++;
                }
            }
            if (matched == null && intended > 0L) {
                ModeFrame candidate = null;
                int candidateCount = 0;
                for (ModeFrame row : frames.values()) {
                    if (row.frameTimeNs == intended) {
                        candidate = row;
                        candidateCount++;
                    }
                }
                if (candidateCount == 1) {
                    matched = candidate;
                    association = "intended_vsync";
                    metricsAssociationIntended++;
                }
            }
            if (matched == null) {
                metricsUnmatched++;
                metricsAssociationNone++;
            } else if (matched.measured) {
                measuredMetricsCallbacks++;
                measuredMetricsMatched++;
            }
            List<String> cols = new ArrayList<>(42);
            cols.add("frame_metrics"); // row_type
            cols.add(matched != null ? Long.toString(matched.sequence) : "-1"); // sequence
            cols.add(matched != null ? Long.toString(matched.frameIndex) : "-1"); // frame_index
            cols.add(matched != null ? matched.phase : ""); // phase
            cols.add(matched != null ? (matched.measured ? "1" : "0") : ""); // measured
            cols.add(config.mode()); // mode
            cols.add(""); // callback_ns
            cols.add(""); // uptime_ns
            cols.add(""); // frame_time_ns
            cols.add(String.valueOf(metricVsyncId)); // vsync_id
            cols.add(""); // deadline_ns
            cols.add(""); // expected_ns
            cols.add(""); // late
            cols.add(""); // invalidation_ns
            cols.add(""); // draw_start_ns
            cols.add(""); // draw_end_ns
            cols.add(""); // rendered_sequence
            cols.add(""); // rendered_checksum
            cols.add(""); // work_units
            cols.add(""); // target_ns
            cols.add(""); // actual_work_ns
            cols.add(""); // session_report_sequence
            cols.add(""); // session_report_ok
            cols.add(""); // session_report_error
            cols.add(""); // worker_tids
            cols.add(""); // completed_work_units
            cols.add(""); // result_checksum
            cols.add(Long.toString(deliveryNs)); // metric_delivery_ns
            cols.add(Integer.toString(dropCount)); // metric_drop_count
            cols.add(Long.toString(total)); // metric_total_duration_ns
            cols.add(Long.toString(layout)); // metric_layout_ns
            cols.add(Long.toString(draw)); // metric_draw_ns
            cols.add(Long.toString(sync)); // metric_sync_ns
            cols.add(Long.toString(command)); // metric_command_issue_ns
            cols.add(Long.toString(swap)); // metric_swap_ns
            cols.add(Long.toString(gpu)); // metric_gpu_ns
            cols.add(Long.toString(intended)); // metric_intended_vsync_ns
            cols.add(Long.toString(vsync)); // metric_vsync_ns
            cols.add(Long.toString(deadline)); // metric_deadline_ns
            cols.add(Long.toString(firstDraw)); // metric_first_draw
            cols.add(association); // metric_association
            cols.add(""); // error
            evidence.addModeRow(String.join(",", cols));
        } catch (RuntimeException e) {
            ledger.recordFailure("frame-metrics-read", e.toString(), System.nanoTime());
        }
    }

    private static long metricVsyncId(FrameMetrics metrics) {
        try {
            Field field = FrameMetrics.class.getField("FRAME_TIMELINE_VSYNC_ID");
            int id = field.getInt(null);
            return metrics.getMetric(id);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return -1L;
        }
    }

    private String sessionRow(ModeFrame row) {
        StringBuilder sb = new StringBuilder(512);
        long[] starts = row.workerStartNs;
        long[] ends = row.workerEndNs;
        long[] durations = row.workerDurationNs;
        sb.append(row.sequence).append(',').append(row.frameIndex).append(',')
                .append(row.phase).append(',').append(csv(row.workerTids)).append(',')
                .append(sessionTargetNanos).append(',').append(sessionPreferredRateNanos).append(',')
                .append(row.workUnits).append(',').append(sessionWorkerCount).append(',')
                .append(joinLongs(starts)).append(',').append(joinLongs(ends)).append(',')
                .append(joinLongs(durations)).append(',').append(row.cycleStartNs).append(',')
                .append(row.cycleEndNs).append(',').append(row.actualWorkNs).append(',')
                .append(row.reportAttempted ? 1 : 0).append(',')
                .append(row.reportSequence).append(',').append(row.reportStartNs).append(',')
                .append(row.reportEndNs).append(',').append(row.reportOk ? 1 : 0).append(',')
                .append(csv(row.reportError)).append(',').append(row.completedWorkUnits).append(',')
                .append(row.resultChecksum).append(',').append(csv(row.error));
        return sb.toString();
    }

    private String renderRow(ModeFrame row) {
        if (!config.requiresRenderEvidence()) {
            return null;
        }
        long producerTid = row.producerTid;
        int surfaceGeneration = row.surfaceGeneration;
        long renderStartNs = row.renderStartNs;
        long geometryEndNs = row.geometryEndNs;
        long drawEndNs = row.drawEndNs;
        long swapStartNs = row.swapStartNs;
        long swapEndNs = row.swapEndNs;
        int drawCalls = row.drawCalls;
        int passes = row.renderPasses;
        int completedInstances = row.completedInstances;
        long checksum = row.resultChecksum;
        boolean success = false;
        String error = row.error;
        if (config.isEnginePayload()) {
            success = row.error == null && row.renderSuccess && row.renderSwapped;
            if (!success && error == null) {
                error = "engine render/swap did not complete";
            }
        } else if (config.isHwuiAgs()) {
            boolean drawn = row.drawStartNs > 0L && row.drawEndNs >= row.drawStartNs
                    && row.renderedSequence == row.sequence
                    && row.renderedChecksum == row.resultChecksum;
            producerTid = drawn && view != null ? view.lastDrawTid() : -1L;
            surfaceGeneration = -1;
            renderStartNs = row.drawStartNs;
            geometryEndNs = -1L;
            drawEndNs = row.drawEndNs;
            swapStartNs = -1L;
            swapEndNs = -1L;
            drawCalls = drawn ? config.hwuiDrawOps() : 0;
            passes = drawn ? 1 : 0;
            completedInstances = drawn ? config.hwuiDrawOps() : 0;
            checksum = row.renderedChecksum;
            success = drawn && row.error == null;
            if (!success && error == null) {
                error = "canvas draw did not complete";
            }
        }
        if (success) {
            error = "";
        } else if (error == null) {
            error = "render did not complete";
        }
        StringBuilder sb = new StringBuilder(192);
        sb.append(row.sequence).append(',').append(row.phase).append(',')
                .append(row.measured ? 1 : 0).append(',').append(csv(config.payload())).append(',')
                .append(producerTid).append(',').append(surfaceGeneration).append(',')
                .append(renderStartNs).append(',').append(geometryEndNs).append(',')
                .append(drawEndNs).append(',').append(swapStartNs).append(',')
                .append(swapEndNs).append(',').append(drawCalls).append(',').append(passes)
                .append(',').append(completedInstances).append(',').append(checksum).append(',')
                .append(success ? 1 : 0).append(',').append(csv(error));
        return sb.toString();
    }

    private String modeRow(ModeFrame row) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("frame,").append(row.sequence).append(',').append(row.frameIndex).append(',')
                .append(row.phase).append(',').append(row.measured ? 1 : 0).append(',')
                .append(config.mode()).append(',').append(row.callbackNs).append(',')
                .append(row.uptimeNs).append(',').append(row.frameTimeNs).append(',')
                .append(row.vsyncId).append(',').append(row.deadlineNs).append(',')
                .append(row.expectedNs).append(',').append(row.late ? 1 : 0).append(',')
                .append(row.submissionNs).append(',').append(row.drawStartNs).append(',')
                .append(row.drawEndNs).append(',').append(row.renderedSequence).append(',')
                .append(row.renderedChecksum).append(',').append(row.workUnits).append(',')
                .append(row.targetNs).append(',').append(row.actualWorkNs).append(',')
                .append(row.reportSequence).append(',').append(row.reportOk ? 1 : 0).append(',')
                .append(csv(row.reportError)).append(',').append(csv(row.workerTids)).append(',')
                .append(row.completedWorkUnits).append(',').append(row.resultChecksum).append(',')
                .append("-,-,-,-,-,-,-,-,-,-,-,-,-,-,").append(csv(row.error));
        return sb.toString();
    }

    private void stop(String reason) {
        if (stopped) {
            return;
        }
        stopped = true;
        stopReason = reason;
        captureStopClocks();
        notifySubmissionStopped();
        if (choreographer != null) {
            choreographer.removeVsyncCallback(this);
        }
        if (measuring && traceMeasureBegun) {
            Trace.endAsyncSection(TRACE_MEASURE, TRACE_COOKIE_MEASURE);
            traceMeasureBegun = false;
        } else if (traceWarmupBegun) {
            Trace.endAsyncSection(TRACE_WARMUP, TRACE_COOKIE_WARMUP);
            traceWarmupBegun = false;
        }
        cleanupSession();
        handler.postDelayed(this::publish, config.drainTimeoutMs());
    }

    private void captureStopClocks() {
        stopNs = System.nanoTime();
        stopWallMs = System.currentTimeMillis();
        stopElapsedRealtimeNs = SystemClock.elapsedRealtimeNanos();
    }

    private void cleanupSession() {
        if (pool != null) {
            String error = pool.close();
            if (error != null) {
                cleanupError = cleanupError == null ? error : cleanupError + "; " + error;
                ledger.recordFailure("cleanup", error, System.nanoTime());
            }
        }
    }

    private void publish() {
        if (published) {
            return;
        }
        published = true;
        removeMetricsListener();
        publishMetricsListener();
        publishNs = System.nanoTime();
        publishWallMs = System.currentTimeMillis();
        publishElapsedRealtimeNs = SystemClock.elapsedRealtimeNanos();
        if (stopNs == 0L) {
            captureStopClocks();
        }
        for (ModeFrame row : frames.values()) {
            evidence.addModeRow(modeRow(row));
        }
        if (config.requiresRenderEvidence()) {
            for (ModeFrame row : frames.values()) {
                String render = renderRow(row);
                if (render != null) {
                    evidence.addRenderRow(render);
                }
            }
        }
        String renderFailure = validateMeasuredFrames();
        if (renderFailure != null) {
            renderValidationFailed = true;
            failed = true;
            ledger.recordFailure("render-validation", renderFailure, System.nanoTime());
        }
        evidence.putSummaryLong("stop_ns", stopNs);
        evidence.putSummaryLong("stop_wall_ms", stopWallMs);
        evidence.putSummaryLong("stop_elapsed_realtime_ns", stopElapsedRealtimeNs);
        evidence.putSummaryLong("publish_ns", publishNs);
        evidence.putSummaryLong("publish_wall_ms", publishWallMs);
        evidence.putSummaryLong("publish_elapsed_realtime_ns", publishElapsedRealtimeNs);
        evidence.putSummaryLong("frame_callbacks", callbacks);
        evidence.putSummaryInt("measured_callbacks", measuredCallbacks);
        evidence.putSummaryLong("measured_first_ns", measuredFirstNs);
        evidence.putSummaryLong("measured_last_ns", measuredLastNs);
        evidence.putSummaryLong("measured_span_ns",
                measuredLastNs > measuredFirstNs ? measuredLastNs - measuredFirstNs : 0L);
        evidence.putSummaryLong("draw_callbacks", drawCallbacks);
        evidence.putSummaryInt("draw_callbacks_measured", measuredDrawCallbacks);
        evidence.putSummaryLong("metrics_callbacks", metricsCallbacks);
        evidence.putSummaryInt("metrics_callbacks_measured", measuredMetricsCallbacks);
        evidence.putSummaryInt("metrics_matched_measured", measuredMetricsMatched);
        evidence.putSummaryInt("metrics_unmatched", metricsUnmatched);
        evidence.putSummaryInt("metrics_association_vsync", metricsAssociationVsync);
        evidence.putSummaryInt("metrics_association_intended", metricsAssociationIntended);
        evidence.putSummaryInt("metrics_association_none", metricsAssociationNone);
        evidence.putSummaryInt("render_submitted", renderSubmitted);
        evidence.putSummaryInt("render_drawn", renderDrawn);
        evidence.putSummaryInt("render_missing", renderMissing);
        evidence.putSummaryInt("render_mismatch", renderMismatch);
        evidence.putSummaryBoolean("render_validation_failed", renderValidationFailed);
        if (renderFailure != null) {
            evidence.putSummaryString("render_validation_failure", renderFailure);
        }
        evidence.putSummaryLong("metric_drops", metricDrops);
        evidence.putSummaryLong("session_cycles", sessionCycles);
        evidence.putSummaryLong("session_report_attempted", sessionReportAttempted);
        evidence.putSummaryLong("session_report_successes", sessionReportSuccesses);
        evidence.putSummaryLong("session_report_failures", sessionReportFailures);
        evidence.putSummaryLong("session_report_unresolved", sessionReportUnresolved);
        evidence.putSummaryLong("session_report_unattempted", sessionReportUnattempted);
        evidence.putSummaryLong("session_completed_work_units", sessionCompletedWorkUnits);
        evidence.putSummaryLong("session_target_duration_ns", sessionTargetNanos);
        evidence.putSummaryLong("session_preferred_update_rate_ns", sessionPreferredRateNanos);
        if (config.isEnginePayload() && pool != null) {
            String compileStatus = pool.engineShaderCompileStatus();
            evidence.putSummaryString("egl_vendor", pool.engineEglVendor());
            evidence.putSummaryString("egl_renderer", pool.engineEglRenderer());
            evidence.putSummaryString("egl_api_version", pool.engineEglVersion());
            evidence.putSummaryString("shader_hashes", pool.engineShaderHashes());
            evidence.putSummaryString("shader_compile_status", compileStatus);
            evidence.putSummaryLong("engine_owner_tid", pool.engineOwnerTid());
            evidence.putSummaryInt("engine_display_width_px", pool.engineDisplayWidth());
            evidence.putSummaryInt("engine_display_height_px", pool.engineDisplayHeight());
            evidence.putSummaryInt("engine_fbo_width_px", pool.engineFboWidth());
            evidence.putSummaryInt("engine_fbo_height_px", pool.engineFboHeight());
            evidence.putSummaryInt("resolved_coverage_permille", 1000);
            if (!"ok".equals(compileStatus)) {
                evidence.putSummaryString("shader_error", compileStatus);
                if (sessionError == null) {
                    sessionError = "shader_compile_status: " + compileStatus;
                }
                failed = true;
                ledger.recordFailure("shader", compileStatus, System.nanoTime());
            }
        }
        if (sessionWorkerTids != null) {
            evidence.putSummaryString("session_worker_tids", joinInts(sessionWorkerTids));
        }
        if (sessionError != null) {
            evidence.putSummaryString("session_error", sessionError);
        }
        Bundle summary = new Bundle();
        ledger.finish(System.nanoTime());
        summary.putAll(ledger.summary());
        summary.putString("stop_reason", stopReason);
        summary.putString("config_hash", config.configHash());
        summary.putBundle("display", runFacts.get());
        summary.putAll(evidence.summarySnapshot());
        if (failed || sessionError != null || ledger.isOverflowed()) {
            summary.putString("status", "error");
        }
        if (failed) {
            summary.putBoolean("failed", true);
        }
        result.complete(summary);
    }

    private void publishMetricsListener() {
        if (metricsRegistered) {
            return;
        }
    }

    private String validateMeasuredFrames() {
        boolean hwui = RunConfig.MODE_HWUI.equals(config.mode());
        for (ModeFrame row : frames.values()) {
            if (!row.measured) {
                continue;
            }
            if (row.error != null) {
                continue;
            }
            boolean drawn = row.drawStartNs > 0L && row.drawEndNs >= row.drawStartNs
                    && row.renderedSequence == row.sequence;
            if (config.isEnginePayload()) {
                drawn = drawn && row.renderSuccess && row.renderSwapped
                        && row.geometryEndNs > 0L
                        && row.geometryEndNs <= row.renderStartNs
                        && row.renderStartNs <= row.drawEndNs
                        && row.drawEndNs <= row.swapStartNs
                        && row.swapStartNs <= row.swapEndNs
                        && row.renderPasses == config.renderPasses()
                        && row.drawCalls >= row.renderPasses + 1
                        && row.completedInstances
                                >= config.instanceCount() * config.renderPasses();
                if (config.isForestGles()) {
                    drawn = drawn
                            && row.drawCalls == config.forestDrawCallsPerFrame()
                            && row.completedInstances
                                    == config.forestCompletedInstancesPerFrame();
                }
            }
            boolean checksumOk = hwui || row.renderedChecksum == row.resultChecksum;
            if (hwui) {
                if (drawn) {
                    renderDrawn++;
                } else {
                    renderMissing++;
                }
                if (!drawn) {
                    return "measured HWUI frame " + row.sequence + " was not drawn";
                }
            } else if (row.reportOk) {
                if (!drawn) {
                    renderMissing++;
                    return "measured cycle " + row.sequence + " was not consumed by a draw";
                }
                if (!checksumOk) {
                    renderMismatch++;
                    return "measured cycle " + row.sequence
                            + " rendered checksum mismatch";
                }
                renderDrawn++;
            }
        }
        if (measuredDrawCallbacks <= 0) {
            return "no measured draw completion";
        }
        if (hwui && measuredMetricsMatched <= 0) {
            return "no measured associated FrameMetrics for HWUI";
        }
        return null;
    }

    private void removeMetricsListener() {
        if (metricsRegistered) {
            try {
                activity.getWindow().removeOnFrameMetricsAvailableListener(metricsListener);
            } catch (RuntimeException ignored) {
                // Removing a listener cannot affect the measured evidence.
            }
            metricsRegistered = false;
        }
    }

    /** Stops posting and returns a future that reports cleanup failure if closing failed. */
    CompletableFuture<Void> stopForTeardown(String reason) {
        stop(reason);
        CompletableFuture<Void> future = new CompletableFuture<>();
        if (cleanupError == null) {
            future.complete(null);
        } else {
            future.completeExceptionally(new IllegalStateException(cleanupError));
        }
        return future;
    }

    void stopFromActivity(String reason) {
        stop(reason);
    }

    /** Called from Activity.onDestroy; performs synchronous cleanup and completes any pending run. */
    String destroy() {
        if (!stopped) {
            stop("activity-destroyed");
        }
        cleanupSession();
        publish();
        return cleanupError;
    }

    boolean isRunning() {
        return started && !stopped;
    }

    String sessionError() {
        return sessionError;
    }

    private static String csv(String value) {
        if (value == null) {
            return "";
        }
        return value.replace(',', ';').replace('\n', ' ').replace('\r', ' ');
    }

    private static String joinInts(int[] values) {
        if (values == null || values.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                sb.append(';');
            }
            sb.append(values[i]);
        }
        return sb.toString();
    }

    private static String joinLongs(long[] values) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                sb.append(';');
            }
            sb.append(values[i]);
        }
        return sb.toString();
    }
}
