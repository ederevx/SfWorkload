/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import android.content.Context;
import android.os.PerformanceHintManager;
import android.os.Process;
import android.os.SystemClock;
import android.view.Surface;

import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Persistent named worker pool and explicit public PerformanceHintManager session.
 *
 * <p>The session is created through the public {@code createHintSession(int[], long)} API with the
 * stable TIDs of the owned worker threads. The UI and RenderThread are deliberately excluded. One
 * worker cycle performs deterministic CPU work and returns a checksum that the View consumes in the
 * displayed frame; the coordinator measures the monotonic interval of the actual work and calls
 * {@code reportActualWorkDuration} at most once per completed cycle. A cycle has one absolute
 * monotonic deadline, cancellation may win only before reporting starts, and session reporting and
 * session closure are serialized by one lock. A null session, unsupported service, worker failure,
 * timeout or report exception is surfaced as an explicit error rather than hidden.
 */
final class HintWorkerPool {

    static final class SessionException extends Exception {
        SessionException(String message) {
            super(message);
        }

        SessionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static final class CycleResult {
        long sequence;
        long frameIndex;
        String phase;
        int[] workerTids;
        int workerCount;
        int workUnits;
        long targetDurationNanos;
        long preferredUpdateRateNanos;
        long[] startsNs;
        long[] endsNs;
        long[] checksums;
        long completedWorkUnits;
        long cycleStartNs;
        long cycleEndNs;
        long actualDurationNanos;
        long geometryEndNs = -1L;
        long renderStartNs = -1L;
        long drawEndNs = -1L;
        long swapStartNs = -1L;
        long swapEndNs = -1L;
        int drawCalls;
        int renderPasses;
        int completedInstances;
        boolean renderSuccess;
        boolean renderSwapped;
        boolean reportAttempted;
        long reportStartNs;
        long reportSequence;
        boolean reportOk;
        boolean reportUnresolved;
        String reportError;
        long reportEndNs;
        long resultChecksum;
        String error;
    }

    private static final class ReportObservation {
        final long sequence;
        final long startNs;
        final long endNs;
        final boolean ok;
        final String error;

        ReportObservation(long sequence, long startNs, long endNs, boolean ok, String error) {
            this.sequence = sequence;
            this.startNs = startNs;
            this.endNs = endNs;
            this.ok = ok;
            this.error = error;
        }
    }

    private static final class WorkerTask {
        final Cycle cycle;
        final int workerIndex;

        WorkerTask(Cycle cycle, int workerIndex) {
            this.cycle = cycle;
            this.workerIndex = workerIndex;
        }
    }

    private static final int STATE_PENDING = 0;
    private static final int STATE_REPORTING = 1;
    private static final int STATE_REPORTED = 2;
    private static final int STATE_CANCELLED = 3;
    private static final int STATE_FAILED = 4;

    private static final class Cycle implements BooleanSupplier {
        final long sequence;
        final long frameIndex;
        final String phase;
        final int workUnits;
        final long seed;
        final long timeoutMs;
        final long deadlineNs;
        final CompletableFuture<CycleResult> future = new CompletableFuture<>();
        final AtomicLongArray starts;
        final AtomicLongArray ends;
        final AtomicLongArray checksums;
        final AtomicIntegerArray completedUnits;
        final AtomicReferenceArray<String> errors;
        final CountDownLatch done;
        final AtomicInteger state = new AtomicInteger(STATE_PENDING);
        volatile long cycleStartNs;
        volatile long cycleEndNs;
        volatile long geometryEndNs = -1L;
        volatile EngineRenderer.RenderResult renderResult;
        volatile ReportObservation report;

        Cycle(long sequence, long frameIndex, String phase, int workUnits, long seed,
                long timeoutMs, long deadlineNs, int workerCount) {
            this.sequence = sequence;
            this.frameIndex = frameIndex;
            this.phase = phase;
            this.workUnits = workUnits;
            this.seed = seed;
            this.timeoutMs = timeoutMs;
            this.deadlineNs = deadlineNs;
            this.starts = new AtomicLongArray(workerCount);
            this.ends = new AtomicLongArray(workerCount);
            this.checksums = new AtomicLongArray(workerCount);
            this.completedUnits = new AtomicIntegerArray(workerCount);
            this.errors = new AtomicReferenceArray<>(workerCount);
            this.done = new CountDownLatch(workerCount);
        }

        @Override
        public boolean getAsBoolean() {
            return state.get() == STATE_CANCELLED
                    || SystemClock.uptimeNanos() >= deadlineNs;
        }
    }

    private static final class WorkerThread extends Thread {
        final HintWorkerPool pool;
        final int index;
        final ArrayBlockingQueue<Object> queue = new ArrayBlockingQueue<>(4);
        volatile int tid = -1;

        WorkerThread(HintWorkerPool pool, int index) {
            super("sfworkload-worker-" + index);
            this.pool = pool;
            this.index = index;
            setDaemon(true);
        }

        @Override
        public void run() {
            tid = Process.myTid();
            if (index == 0) {
                try {
                    pool.initEngineOnWorker();
                } catch (Throwable t) {
                    pool.failFatal(0, t);
                }
            }
            pool.workerReady(index, tid);
            try {
                while (true) {
                    Object item = queue.take();
                    if (item == STOP) {
                        return;
                    }
                    if (index == 0) {
                        pool.coordinate((Cycle) item);
                    } else {
                        pool.work((WorkerTask) item);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                pool.failFatal(index, t);
            } finally {
                if (index == 0) {
                    pool.closeEngineOnWorker();
                }
            }
        }
    }

    private static final Object STOP = new Object();
    private static final long WORK_ITERATIONS_PER_UNIT = 128L;

    private final Context context;
    private final RunConfig config;
    private final Surface surface;
    private final EngineRenderer engine;
    private final int workerCount;
    private final WorkerThread[] workers;
    private final CountDownLatch ready;
    /** Serializes session reporting, closure and report admission. */
    private final ReentrantLock sessionLock = new ReentrantLock();
    private final Object stateLock = new Object();
    private volatile boolean closeRequested;
    private PerformanceHintManager manager;
    private PerformanceHintManager.Session session;
    private long preferredUpdateRateNanos;
    private final long targetDurationNanos;
    private long reportSequence;
    private volatile boolean started;
    private volatile boolean closed;
    private volatile boolean sessionClosed;
    private volatile String closeError;
    private volatile String fatalError;

    HintWorkerPool(Context context, RunConfig config) {
        this(context, config, null);
    }

    HintWorkerPool(Context context, RunConfig config, Surface surface) {
        this.context = context;
        this.config = config;
        this.surface = surface;
        this.engine = config.isEnginePayload() ? new EngineRenderer(config) : null;
        this.workerCount = config.workerCount();
        this.workers = new WorkerThread[workerCount];
        this.ready = new CountDownLatch(workerCount);
        this.targetDurationNanos = config.targetDurationNanos();
    }

    private void initEngineOnWorker() throws Exception {
        if (engine != null) {
            engine.initialize(surface, Process.myTid());
        }
    }

    private void closeEngineOnWorker() {
        if (engine != null) {
            engine.close();
        }
    }

    void start() throws SessionException {
        if (started) {
            throw new IllegalStateException("worker pool already started");
        }
        started = true;
        for (int i = 0; i < workerCount; i++) {
            workers[i] = new WorkerThread(this, i);
            workers[i].start();
        }
        boolean allReady;
        long startupBudgetMs = Math.max(1L, config.prepareTimeoutMs());
        try {
            allReady = ready.await(startupBudgetMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopWorkers(cleanupBudgetMs());
            throw new SessionException("interrupted while starting hint workers", e);
        }
        if (!allReady) {
            stopWorkers(cleanupBudgetMs());
            throw new SessionException("hint workers did not become ready within "
                    + startupBudgetMs + " ms");
        }
        if (fatalError != null) {
            String error = fatalError;
            stopWorkers(cleanupBudgetMs());
            throw new SessionException(error);
        }
        int[] tids = new int[workerCount];
        for (int i = 0; i < workerCount; i++) {
            tids[i] = workers[i].tid;
            if (tids[i] <= 0) {
                stopWorkers(cleanupBudgetMs());
                throw new SessionException("worker " + i + " has an invalid tid " + tids[i]);
            }
        }
        try {
            manager = context.getSystemService(PerformanceHintManager.class);
            if (manager == null) {
                stopWorkers(cleanupBudgetMs());
                throw new SessionException("PerformanceHintManager service is unavailable");
            }
            preferredUpdateRateNanos = manager.getPreferredUpdateRateNanos();
            PerformanceHintManager.Session created = manager.createHintSession(tids,
                    targetDurationNanos);
            if (created == null) {
                stopWorkers(cleanupBudgetMs());
                throw new SessionException("PerformanceHintManager.createHintSession returned null "
                        + "for tids " + Arrays.toString(tids));
            }
            sessionLock.lock();
            try {
                if (sessionClosed) {
                    try {
                        created.close();
                    } catch (Throwable ignored) {
                        // already failing startup
                    }
                    throw new SessionException("worker pool closed during startup");
                }
                session = created;
            } finally {
                sessionLock.unlock();
            }
        } catch (SessionException e) {
            throw e;
        } catch (Throwable t) {
            stopWorkers(cleanupBudgetMs());
            throw new SessionException("creating explicit hint session failed: " + t, t);
        }
    }

    private long cleanupBudgetMs() {
        return Math.max(1L, config.drainTimeoutMs());
    }

    void workerReady(int index, int tid) {
        ready.countDown();
    }

    void failFatal(int index, Throwable t) {
        String error = "worker " + index + " failed: " + t;
        if (fatalError == null) {
            fatalError = error;
        }
    }

    CycleResult runCycle(long sequence, long frameIndex, String phase, int workUnits, long seed,
            long timeoutMs) throws SessionException {
        if (!started || closed) {
            throw new SessionException("worker pool is not running");
        }
        if (fatalError != null) {
            throw new SessionException(fatalError);
        }
        long boundedTimeoutMs = Math.max(1L, timeoutMs);
        long deadlineNs = SystemClock.uptimeNanos()
                + TimeUnit.MILLISECONDS.toNanos(boundedTimeoutMs);
        Cycle cycle = new Cycle(sequence, frameIndex, phase, workUnits, seed, boundedTimeoutMs,
                deadlineNs, workerCount);
        if (!workers[0].queue.offer(cycle)) {
            throw new SessionException("worker 0 queue rejected cycle " + sequence);
        }
        long waitNs = Math.max(1L, deadlineNs - SystemClock.uptimeNanos());
        try {
            return cycle.future.get(waitNs, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            boolean cancelled = cycle.state.compareAndSet(STATE_PENDING, STATE_CANCELLED);
            if (!cancelled) {
                // A report was already admitted. Wait for its outcome within the cleanup budget
                // and retain the result so the session CSV records the actual report outcome.
                try {
                    CycleResult result = cycle.future.get(cleanupBudgetMs(), TimeUnit.MILLISECONDS);
                    result.error = result.error == null
                            ? "cycle exceeded callback deadline"
                            : result.error + "; cycle exceeded callback deadline";
                    return result;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException ee) {
                    throw new SessionException("worker cycle " + sequence + " failed: "
                            + ee.getCause(), ee.getCause());
                } catch (TimeoutException te) {
                    return snapshotUnresolved(cycle, e);
                }
            }
            throw new SessionException("worker cycle " + sequence + " timed out after "
                    + boundedTimeoutMs + " ms", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cycle.state.compareAndSet(STATE_PENDING, STATE_CANCELLED);
            throw new SessionException("interrupted waiting for worker cycle " + sequence, e);
        } catch (ExecutionException e) {
            throw new SessionException("worker cycle " + sequence + " failed: " + e.getCause(),
                    e.getCause());
        }
    }

    private CycleResult snapshotUnresolved(Cycle cycle, Throwable cause) {
        CycleResult result = new CycleResult();
        result.sequence = cycle.sequence;
        result.frameIndex = cycle.frameIndex;
        result.phase = cycle.phase;
        result.workerCount = workerCount;
        result.workerTids = new int[workerCount];
        result.startsNs = new long[workerCount];
        result.endsNs = new long[workerCount];
        result.checksums = new long[workerCount];
        long completed = 0L;
        long combined = 0x9E3779B97F4A7C15L;
        for (int i = 0; i < workerCount; i++) {
            result.workerTids[i] = workers[i] == null ? -1 : workers[i].tid;
            result.startsNs[i] = cycle.starts.get(i);
            result.endsNs[i] = cycle.ends.get(i);
            result.checksums[i] = cycle.checksums.get(i);
            completed += cycle.completedUnits.get(i);
            combined = mix64(combined ^ result.checksums[i] ^ ((long) i << 48));
        }
        result.workUnits = cycle.workUnits;
        result.targetDurationNanos = targetDurationNanos;
        result.preferredUpdateRateNanos = preferredUpdateRateNanos;
        result.completedWorkUnits = completed;
        result.resultChecksum = combined;
        result.cycleStartNs = cycle.cycleStartNs;
        result.cycleEndNs = cycle.cycleEndNs == 0L
                ? SystemClock.uptimeNanos() : cycle.cycleEndNs;
        result.actualDurationNanos = result.cycleEndNs - result.cycleStartNs;
        result.geometryEndNs = cycle.geometryEndNs;
        copyRenderObservation(result, cycle.renderResult);
        ReportObservation report = cycle.report;
        result.reportAttempted = report != null;
        result.reportSequence = report == null ? -1L : report.sequence;
        result.reportStartNs = report == null ? -1L : report.startNs;
        result.reportEndNs = report == null ? -1L : report.endNs;
        result.reportOk = report != null && report.ok;
        result.reportError = report == null ? null : report.error;
        result.reportUnresolved = report != null && report.endNs < 0L;
        result.error = (result.reportUnresolved
                ? "report outcome unresolved after callback deadline: "
                : "cycle deadline exceeded; last report observation: ") + cause;
        return result;
    }

    private void coordinate(Cycle cycle) {
        long cycleStart = SystemClock.uptimeNanos();
        cycle.cycleStartNs = cycleStart;
        try {
            for (int i = 1; i < workerCount; i++) {
                if (!workers[i].queue.offer(new WorkerTask(cycle, i))) {
                    cycle.errors.set(i, "queue rejected cycle " + cycle.sequence);
                    cycle.done.countDown();
                }
            }
            long ownStart = SystemClock.uptimeNanos();
            cycle.starts.set(0, ownStart);
            workUnits(cycle, 0, share(cycle.workUnits, 0));
            cycle.ends.set(0, SystemClock.uptimeNanos());
            cycle.done.countDown();
            long remaining = cycle.deadlineNs - SystemClock.uptimeNanos();
            boolean complete = remaining > 0L
                    ? cycle.done.await(remaining, TimeUnit.NANOSECONDS)
                    : cycle.done.getCount() == 0L;
            long geometryEnd = SystemClock.uptimeNanos();
            cycle.geometryEndNs = geometryEnd;
            String error = collectError(cycle, complete);
            long completed = 0L;
            for (int i = 0; i < workerCount; i++) {
                completed += cycle.completedUnits.get(i);
                int assigned = share(cycle.workUnits, i);
                if (cycle.completedUnits.get(i) != assigned && error == null) {
                    error = "worker " + i + " completed " + cycle.completedUnits.get(i)
                            + " of " + assigned + " units";
                }
                if ((cycle.starts.get(i) <= 0L || cycle.ends.get(i) < cycle.starts.get(i))
                        && error == null) {
                    error = "worker " + i + " has invalid timestamps";
                }
            }
            if (completed != cycle.workUnits && error == null) {
                error = "completed work units " + completed + " != assigned " + cycle.workUnits;
            }
            CycleResult result = new CycleResult();
            result.sequence = cycle.sequence;
            result.frameIndex = cycle.frameIndex;
            result.phase = cycle.phase;
            result.workerCount = workerCount;
            result.workerTids = new int[workerCount];
            result.startsNs = new long[workerCount];
            result.endsNs = new long[workerCount];
            result.checksums = new long[workerCount];
            long combined = 0x9E3779B97F4A7C15L;
            for (int i = 0; i < workerCount; i++) {
                result.workerTids[i] = workers[i].tid;
                result.startsNs[i] = cycle.starts.get(i);
                result.endsNs[i] = cycle.ends.get(i);
                result.checksums[i] = cycle.checksums.get(i);
                combined = mix64(combined ^ result.checksums[i] ^ ((long) i << 48));
            }
            result.workUnits = cycle.workUnits;
            result.targetDurationNanos = targetDurationNanos;
            result.preferredUpdateRateNanos = preferredUpdateRateNanos;
            result.completedWorkUnits = completed;
            result.resultChecksum = combined;
            result.cycleStartNs = cycleStart;
            result.geometryEndNs = geometryEnd;
            result.reportSequence = -1L;
            result.reportStartNs = -1L;
            result.reportEndNs = -1L;
            result.error = error;
            if (engine != null && result.error == null) {
                EngineRenderer.RenderResult render = engine.render(cycle.sequence, cycle.seed,
                        result.resultChecksum, cycle.deadlineNs);
                cycle.renderResult = render;
                copyRenderObservation(result, render);
                result.renderSuccess = render.success;
                result.renderSwapped = render.success && render.swapEndNs >= render.swapStartNs
                        && render.swapStartNs >= 0L;
                if (!render.success) {
                    result.error = render.error != null ? render.error : "engine render failed";
                }
            }
            long cycleEnd = SystemClock.uptimeNanos();
            cycle.cycleEndNs = cycleEnd;
            result.cycleEndNs = cycleEnd;
            result.actualDurationNanos = cycleEnd - cycleStart;
            if (result.error == null && result.actualDurationNanos <= 0L) {
                result.error = "non-positive actual cycle duration "
                        + result.actualDurationNanos;
            }
            if (result.error == null && SystemClock.uptimeNanos() > cycle.deadlineNs) {
                result.error = "cycle exceeded deadline before report";
            }
            if (result.error == null && cycle.state.compareAndSet(STATE_PENDING, STATE_REPORTING)) {
                boolean locked = false;
                try {
                    locked = sessionLock.tryLock(cleanupBudgetMs(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                if (!locked) {
                    result.error = "session report lock unavailable within cleanup budget";
                    cycle.state.set(STATE_FAILED);
                } else {
                    try {
                        if (sessionClosed || session == null) {
                            result.error = "session closed before report";
                            cycle.state.set(STATE_FAILED);
                        } else {
                            result.reportAttempted = true;
                            result.reportSequence = ++reportSequence;
                            result.reportStartNs = SystemClock.uptimeNanos();
                            cycle.report = new ReportObservation(
                                    result.reportSequence, result.reportStartNs,
                                    -1L, false, null);
                            try {
                                session.reportActualWorkDuration(result.actualDurationNanos);
                                result.reportOk = true;
                            } catch (Throwable t) {
                                result.reportOk = false;
                                result.reportError = t.getClass().getSimpleName()
                                        + ": " + t.getMessage();
                                result.error = "reportActualWorkDuration failed: "
                                        + result.reportError;
                                cycle.state.set(STATE_FAILED);
                            }
                            result.reportEndNs = SystemClock.uptimeNanos();
                            cycle.report = new ReportObservation(
                                    result.reportSequence, result.reportStartNs,
                                    result.reportEndNs, result.reportOk,
                                    result.reportError);
                            if (result.reportOk) {
                                cycle.state.set(STATE_REPORTED);
                            }
                        }
                    } finally {
                        sessionLock.unlock();
                    }
                    closeDeferredIfRequested();
                }
            } else if (result.error == null) {
                result.error = "cycle cancelled before report";
                cycle.state.compareAndSet(STATE_PENDING, STATE_CANCELLED);
            } else {
                cycle.state.compareAndSet(STATE_PENDING, STATE_FAILED);
            }
            cycle.future.complete(result);
        } catch (Throwable t) {
            cycle.state.compareAndSet(STATE_PENDING, STATE_FAILED);
            cycle.future.completeExceptionally(t);
        }
    }

    private void work(WorkerTask task) {
        Cycle cycle = task.cycle;
        int index = task.workerIndex;
        try {
            long start = SystemClock.uptimeNanos();
            cycle.starts.set(index, start);
            workUnits(cycle, index, share(cycle.workUnits, index));
            cycle.ends.set(index, SystemClock.uptimeNanos());
        } catch (Throwable t) {
            cycle.errors.set(index, t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            cycle.done.countDown();
        }
    }

    private int share(int workUnits, int workerIndex) {
        int base = workUnits / workerCount;
        int remainder = workUnits % workerCount;
        return base + (workerIndex < remainder ? 1 : 0);
    }

    private void workUnits(Cycle cycle, int index, int units) {
        long acc = mix64(cycle.seed ^ (cycle.sequence * 0xD1B54A32D192ED03L)
                ^ ((long) index * 0x94D049BB133111EBL));
        for (int unit = 0; unit < units; unit++) {
            if (cycle.state.get() == STATE_CANCELLED) {
                cycle.errors.compareAndSet(index, null, "cancelled before completing assigned work");
                return;
            }
            if (SystemClock.uptimeNanos() >= cycle.deadlineNs) {
                cycle.errors.compareAndSet(index, null,
                        "deadline exceeded before completing assigned work");
                return;
            }
            long x = acc ^ ((long) unit * 0x9E3779B97F4A7C15L) ^ cycle.sequence;
            for (int i = 0; i < WORK_ITERATIONS_PER_UNIT; i++) {
                x ^= x << 13;
                x ^= x >>> 7;
                x ^= x << 17;
                acc = acc * 31L + x;
            }
            cycle.checksums.set(index, mix64(acc ^ units));
            cycle.completedUnits.incrementAndGet(index);
        }
        if (engine != null) {
            if (cycle.state.get() == STATE_CANCELLED) {
                cycle.errors.compareAndSet(index, null,
                        "cancelled before completing assigned work");
                return;
            }
            if (SystemClock.uptimeNanos() >= cycle.deadlineNs) {
                cycle.errors.compareAndSet(index, null,
                        "deadline exceeded before completing assigned work");
                return;
            }
            long geometryChecksum = mix64(cycle.seed ^ (cycle.sequence * 0xD1B54A32D192ED03L));
            long leafChecksum = engine.fillInstanceSlice(index, workerCount, cycle.sequence,
                    cycle.seed, geometryChecksum, cycle);
            if (cycle.state.get() == STATE_CANCELLED) {
                cycle.errors.compareAndSet(index, null,
                        "cancelled during leaf simulation");
                return;
            }
            if (SystemClock.uptimeNanos() >= cycle.deadlineNs) {
                cycle.errors.compareAndSet(index, null,
                        "deadline exceeded during leaf simulation");
                return;
            }
            if (leafChecksum != 0L) {
                cycle.checksums.set(index, mix64(cycle.checksums.get(index) ^ leafChecksum));
            }
        }
    }

    private static void copyRenderObservation(CycleResult result,
            EngineRenderer.RenderResult render) {
        result.renderStartNs = -1L;
        result.drawEndNs = -1L;
        result.swapStartNs = -1L;
        result.swapEndNs = -1L;
        result.drawCalls = 0;
        result.renderPasses = 0;
        result.completedInstances = 0;
        result.renderSuccess = false;
        result.renderSwapped = false;
        if (render == null) {
            return;
        }
        result.renderStartNs = render.renderStartNs;
        result.drawEndNs = render.drawEndNs;
        result.swapStartNs = render.swapStartNs;
        result.swapEndNs = render.swapEndNs;
        result.drawCalls = render.drawCalls;
        result.renderPasses = render.passes;
        result.completedInstances = render.completedInstances;
        result.renderSuccess = render.success;
    }

    private String collectError(Cycle cycle, boolean complete) {
        StringBuilder sb = new StringBuilder();
        if (!complete) {
            sb.append("worker cycle did not complete before deadline");
        }
        for (int i = 0; i < workerCount; i++) {
            String error = cycle.errors.get(i);
            if (error != null) {
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                sb.append("worker ").append(i).append(": ").append(error);
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static long mix64(long value) {
        value ^= value >>> 30;
        value *= 0xBF58476D1CE4E5B9L;
        value ^= value >>> 27;
        value *= 0x94D049BB133111EBL;
        value ^= value >>> 31;
        return value;
    }

    /** Closes the session and joins the workers; returns a non-null error when cleanup failed. */
    String close() {
        synchronized (stateLock) {
            if (closed) {
                return closeError;
            }
            closed = true;
            sessionClosed = true;
            closeRequested = true;
        }
        stopWorkers(cleanupBudgetMs());
        String error = null;
        boolean alive = false;
        StringBuilder aliveWorkers = new StringBuilder();
        for (WorkerThread worker : workers) {
            if (worker != null && worker.isAlive()) {
                alive = true;
                if (aliveWorkers.length() > 0) {
                    aliveWorkers.append(", ");
                }
                aliveWorkers.append(worker.index);
            }
        }
        if (alive) {
            error = "workers did not stop within " + cleanupBudgetMs() + " ms: ["
                    + aliveWorkers + "]";
        }
        boolean locked = false;
        try {
            locked = sessionLock.tryLock(cleanupBudgetMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!locked) {
            String busy = "session close deferred: admitted report did not finish within "
                    + cleanupBudgetMs() + " ms";
            error = error == null ? busy : error + "; " + busy;
        } else {
            try {
                PerformanceHintManager.Session current = session;
                session = null;
                if (current != null) {
                    try {
                        current.close();
                    } catch (Throwable t) {
                        String closeFailure = "session close failed: " + t;
                        error = error == null ? closeFailure : error + "; " + closeFailure;
                    }
                }
                if (error == null) {
                    closeRequested = false;
                }
            } finally {
                sessionLock.unlock();
            }
        }
        if (error == null && fatalError != null) {
            error = fatalError;
        }
        synchronized (stateLock) {
            if (closeError == null) {
                closeError = error;
            }
            return closeError;
        }
    }

    private void closeDeferredIfRequested() {
        if (!closeRequested) {
            return;
        }
        if (!sessionLock.tryLock()) {
            return;
        }
        try {
            PerformanceHintManager.Session current = session;
            session = null;
            if (current != null) {
                try {
                    current.close();
                } catch (Throwable t) {
                    String failure = "deferred session close failed: " + t;
                    synchronized (stateLock) {
                        closeError = closeError == null ? failure : closeError + "; " + failure;
                    }
                }
            }
            closeRequested = false;
        } finally {
            sessionLock.unlock();
        }
    }

    private void stopWorkers(long budgetMs) {
        for (WorkerThread worker : workers) {
            if (worker != null) {
                worker.queue.offer(STOP);
            }
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, budgetMs));
        for (WorkerThread worker : workers) {
            if (worker == null) {
                continue;
            }
            while (worker.isAlive()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    break;
                }
                try {
                    worker.join(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (worker.isAlive()) {
                worker.interrupt();
            }
        }
    }

    synchronized String fatalError() {
        return fatalError;
    }

    synchronized long preferredUpdateRateNanos() {
        return preferredUpdateRateNanos;
    }

    long targetDurationNanos() {
        return targetDurationNanos;
    }

    synchronized int[] workerTids() {
        int[] tids = new int[workers.length];
        for (int i = 0; i < workers.length; i++) {
            tids[i] = workers[i] == null ? -1 : workers[i].tid;
        }
        return tids;
    }

    synchronized String workerThreadIdentities() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < workers.length; i++) {
            if (i > 0) {
                sb.append(';');
            }
            sb.append(workers[i] == null ? "" : workers[i].getName()).append(':')
                    .append(workers[i] == null ? -1 : workers[i].tid);
        }
        return sb.toString();
    }

    String engineEglVendor() {
        return engine == null ? "" : engine.eglVendor();
    }

    String engineEglRenderer() {
        return engine == null ? "" : engine.eglRenderer();
    }

    String engineEglVersion() {
        return engine == null ? "" : engine.eglVersion();
    }

    String engineShaderHashes() {
        return engine == null ? "" : engine.shaderHashes();
    }

    String engineShaderCompileStatus() {
        return engine == null ? "" : engine.shaderCompileStatus();
    }

    int engineDisplayWidth() {
        return engine == null ? 0 : engine.displayWidth();
    }

    int engineDisplayHeight() {
        return engine == null ? 0 : engine.displayHeight();
    }

    int engineFboWidth() {
        return engine == null ? 0 : engine.fboWidth();
    }

    int engineFboHeight() {
        return engine == null ? 0 : engine.fboHeight();
    }

    int engineOwnerTid() {
        return engine == null ? -1 : engine.ownerTid();
    }
}
