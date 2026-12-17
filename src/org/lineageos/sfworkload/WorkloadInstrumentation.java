/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.sfworkload;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Entry point of the workload: runs the configured number of repetitions and delivers the result.
 *
 * <p>Orchestration only. Buffer preparation runs on its own executor, the UI work belongs to {@link
 * WorkloadActivity}, and liveness is watched by a scheduled executor that is independent of the UI
 * looper, so a stalled callback cannot also stall its own watchdog.
 *
 * <p>Every repetition gets an explicit producer verdict. A repetition is valid only when it ended
 * in a normal duration completion with usable measured submissions; anything else — a precondition
 * failure, a sentinel timeline, a callback limit, a failed submission, a surface or display change,
 * an unresolved teardown — makes the repetition invalid, and a campaign with an invalid repetition
 * (or a configuration error, or an abort) is reported as a failure instead of a success. Dropped
 * frames observed on the SurfaceFlinger side stay measured outcomes and never invalidate a run.
 */
public final class WorkloadInstrumentation extends Instrumentation {

    /** Outcome the campaign itself did not decide; resolved at the terminal transition. */
    private static final String TERMINAL = "terminal";

    /** Status of a result replaced because it broke the key schema or the measured IPC budget. */
    private static final String RESULT_INVALID = "result_invalid";

    /**
     * AIDL descriptors of the two binder calls a terminal result crosses: the app's
     * {@code IActivityManager.finishInstrumentation} (reached from {@link Instrumentation#finish}
     * through {@code ActivityThread.finishInstrumentation}) and system_server's
     * {@code IInstrumentationWatcher.instrumentationFinished} to the shell runner. Both are
     * declared in this tree as {@code (in IApplicationThread|in ComponentName, int resultCode,
     * in Bundle results)}; the mirror in {@link #resultIpcBytes} follows that argument order.
     */
    private static final String FINISH_DESCRIPTOR = "android.app.IActivityManager";
    private static final String WATCHER_DESCRIPTOR = "android.app.IInstrumentationWatcher";

    /**
     * Stand-in for the {@code IApplicationThread} of the first call: a local binder flattens to the
     * same object entry as the real one, so the measured size does not depend on the process.
     */
    private static final IBinder FINISH_BINDER_STAND_IN = new Binder();

    /**
     * What {@code Parcel.dataSize()} of the mirrored calls does not show: the binder offsets array
     * (one 8-byte entry for the single binder object of the first call) and up to 7 bytes of 8-byte
     * alignment on each of the data and offsets buffers. A named allowance derived from those three
     * terms, not a measurement.
     */
    static final int RESULT_IPC_UNMEASURED_BYTES = Long.BYTES + 2 * (Long.BYTES - 1);

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<Bundle> repetitionSummaries = new ArrayList<>();
    private int invalidRepetitions;

    /**
     * Guards the terminal state. Abort and the selection of the campaign's own outcome take the
     * same lock, so a watchdog that fires while the campaign is finishing cannot produce a success
     * that carries an abort, and an abort that arrives after the result was delivered cannot rewrite
     * it.
     */
    private final Object terminalLock = new Object();
    private boolean terminalEmitted;
    private Bundle lastCleanup;

    private Bundle arguments;
    private RunConfig baseConfig;
    private String configError;
    private volatile RunLedger activeLedger;
    private volatile WorkloadActivity activity;
    private volatile String abortReason;
    private volatile boolean aborted;

    private ExecutorService prepareExecutor;
    /** Runs each repetition's evidence write, so its wait can be bounded instead of blocking. */
    private ExecutorService ioExecutor;
    private ScheduledExecutorService watchdog;
    private volatile ScheduledFuture<?> phaseTask;
    private volatile ScheduledFuture<?> livenessTask;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        this.arguments = arguments;
        try {
            this.baseConfig = RunConfig.parse(getTargetContext(), arguments);
        } catch (Exception e) {
            this.configError = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        // Instrumentation must ask for onStart() itself. Without this call the campaign never runs
        // and the runner waits until its own timeout, with the configuration error unreported.
        start();
    }

    @Override
    public void onStart() {
        super.onStart();
        prepareExecutor = Executors.newSingleThreadExecutor(runnable ->
                new Thread(runnable, "sfworkload-prepare"));
        watchdog = Executors.newSingleThreadScheduledExecutor(runnable ->
                new Thread(runnable, "sfworkload-watchdog"));
        ioExecutor = Executors.newSingleThreadExecutor(runnable ->
                new Thread(runnable, "sfworkload-evidence"));

        Bundle results = new Bundle();
        String outcome = TERMINAL;
        try {
            if (configError != null) {
                outcome = "config_error";
                results.putString("config_error", configError);
            } else {
                runCampaign();
            }
        } catch (Throwable t) {
            abort("campaign failure: " + t);
            outcome = "error";
            results.putString("error", t.toString());
        } finally {
            shutdown(prepareExecutor);
            shutdown(ioExecutor);
            shutdown(watchdog);
            emitResults(results, activeLedger, outcome);
        }
    }

    private void runCampaign() throws Exception {
        for (int repetition = 0; repetition < baseConfig.repetitions(); repetition++) {
            if (aborted) {
                return;
            }
            runRepetition(baseConfig.withRepetition(repetition), repetition);
        }
    }

    /** One complete repetition: prepare, create, warm up, measure, drain, reset, report. */
    void runRepetition(RunConfig config, int repetition) {
        // The stop decision is taken after a callback was recorded, so storage has to hold the one
        // callback that exceeds the limit; otherwise that excess would be reported as a storage
        // overflow instead of the configured callback limit that actually stopped the repetition.
        RunLedger ledger = new RunLedger(config.maxCallbacks() + 1, config.maxInlineText());
        activeLedger = ledger;
        BufferBank bank = null;
        boolean surfaceMode = RunConfig.MODE_SF.equals(config.mode());
        WorkloadActivity running = null;
        try {
            checkCancelled();
            if (surfaceMode) {
                bank = new BufferBank(config);
                // One absolute allowance for the whole bank: the watchdog's single occurrence in
                // campaign_budget_ms covers preparing every buffer, so the bank must not spend a
                // fresh full timeout per buffer. Cancellation is polled before each allocation and
                // each render; nothing here claims that a blocking native allocation can be
                // interrupted.
                armPhaseWatchdog(config.prepareTimeoutMs(), "prepare");
                long prepareDeadline = System.nanoTime()
                        + TimeUnit.MILLISECONDS.toNanos((long) config.prepareTimeoutMs());
                bank.prepare(prepareExecutor, prepareDeadline, () -> aborted);
                checkCancelled();
            }

            // The launch blocks on the instrumentation thread, so it runs on its own thread and is
            // bounded here: a blocked startActivitySync() must not be able to outlast the watchdog.
            armPhaseWatchdog(config.prepareTimeoutMs(), "startup");
            running = launchActivityBounded(config);
            activity = running;
            final WorkloadActivity started = running;
            final BufferBank startBank = bank;

            CompletableFuture<Bundle> phase = onMainThread(
                    () -> started.startRun(config, startBank, ledger, this::disarmLiveness),
                    config.phaseSlackMs());
            // Liveness watches callbacks only; the loop disarms it when submission stops, so the
            // drain window is not counted as missing callbacks. Never re-arm it when startup
            // already completed synchronously (for example a failed hint session).
            if (!phase.isDone()) {
                armLivenessWatchdog(config, ledger);
            }
            long measureBudget = measureBudgetMs(config);
            armPhaseWatchdog(measureBudget, "measure");

            Bundle summary = phase.get(measureBudget, TimeUnit.MILLISECONDS);
            disarmLiveness();
            augmentCommonSummary(config, started, summary);
            recordRepetition(config, repetition, summary);

            // The measurement deadline belongs to the measurement. Teardown gets its own budget, so
            // a deadline that the measurement already used up cannot abort a healthy teardown, and
            // the drain and reset that follow are not charged to the callback watchdog either.
            long teardownBudget = config.drainTimeoutMs() + (long) config.phaseSlackMs();
            armPhaseWatchdog(teardownBudget, "teardown");
            // Posting the detach and waiting for it are two waits of the same phase, so they share
            // one deadline: spending the full budget twice would make the phase twice as long as
            // the campaign budget counts it.
            long teardownDeadline = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(teardownBudget);
            try {
                CompletableFuture<Void> teardown = onMainThread(
                        () -> started.stopRun("repetition-end"), remainingMs(teardownDeadline));
                teardown.get(remainingMs(teardownDeadline), TimeUnit.MILLISECONDS);
            } finally {
                // Reported after the teardown resolved (or failed to): the loop's own snapshot was
                // taken before it began and cannot carry its outcome.
                attachCleanup(repetition, started.cleanupFacts());
            }
        } catch (AbortedException e) {
            // The campaign is already cancelled; the reason is carried by the campaign status.
        } catch (BufferBank.PreparationAborted e) {
            ledger.recordFailure("prepare", e.getMessage(), System.nanoTime());
            abort("preparation of repetition " + repetition + ": " + e.getMessage());
        } catch (TimeoutException e) {
            ledger.recordFailure("watchdog", "phase timed out", System.nanoTime());
            abort("phase timed out in repetition " + repetition);
        } catch (Exception e) {
            ledger.recordFailure("run", e.toString(), System.nanoTime());
            abort("repetition " + repetition + " failed: " + e);
        } finally {
            disarmWatchdog();
            if (running != null) {
                finishRepetition(running, config, repetition);
            }
            if (bank != null) {
                bank.close();
            }
            ledger.finish(System.nanoTime());
            String evidenceError = emitEvidence(ledger, config, repetition, running);
            if (evidenceError != null) {
                recordEvidenceFailure(repetition, evidenceError);
            }
            activity = null;
        }
    }

    /**
     * Delivers the campaign result to the runner: the producer's verdict, the evidence that was
     * written, and the reporting verdict that combines them.
     *
     * <p>The caller's {@code results} bundle carries the campaign status and any error; they are
     * delivered as they are, never replaced by a fresh bundle.
     *
     * <p>Two verdicts exist and are kept apart. {@code producer_status} is the campaign's own
     * outcome from the repetitions it ran ({@code complete}, {@code invalid}, {@code aborted},
     * {@code config_error}, {@code error}). {@code status} is the reporting verdict, selected after
     * the two campaign-level evidence files were written: {@code complete} only when the producer
     * says complete <em>and</em> both files exist, {@code evidence_invalid} when the producer says
     * complete and a required file is missing, and otherwise the producer's own verdict. Only
     * {@code status = complete} returns {@code RESULT_OK}. A repetition whose own evidence failed is
     * already counted in {@code producer_status = invalid}, so {@code evidence_invalid} covers only
     * the campaign-level files.
     *
     * <p>The campaign record carries {@code producer_status} and no key named {@code status}: it is
     * written by the very writes it would have to describe, so its own identity exists only in the
     * result bundle.
     *
     * <p>The campaign's own outcome is selected here, under {@link #terminalLock}, and delivered
     * without releasing it: an abort that arrives meanwhile either wins (the result is an abort) or
     * finds the result already emitted and leaves it alone. A watchdog cannot add an abort to a
     * success that was already being delivered.
     */
    void emitResults(Bundle results, RunLedger ledger, String outcome) {
        synchronized (terminalLock) {
            String producerStatus = TERMINAL.equals(outcome)
                    ? (aborted ? "aborted"
                            : invalidRepetitions > 0 ? "invalid" : "complete")
                    : outcome;
            terminalEmitted = true;
            int maxInlineText = baseConfig == null
                    ? RunConfig.FALLBACK_MAX_INLINE_TEXT : baseConfig.maxInlineText();

            // Only bounded scalars enter the terminal bundle. The configuration is unbounded by
            // construction (an accepted 65,536-row position table is 393,215 characters, and a copy
            // per repetition would not fit a result transaction), the accounting rows are unbounded
            // by interval length, and the raw arguments are neither: each is written to a file and
            // referenced by path, size and digest instead.
            //
            // This bundle is the file's content, not the transaction's, and it keeps full values:
            // every result candidate below is rebuilt from it, so a truncated value never becomes
            // the source of a later, tighter candidate.
            Bundle campaign = new Bundle();
            campaign.putString("producer_status", producerStatus);
            campaign.putBoolean("aborted", aborted);
            campaign.putString("abort_reason", abortReason);
            campaign.putInt("invalid_repetitions", invalidRepetitions);
            campaign.putInt("repetition_count", repetitionSummaries.size());
            hoist(campaign, "last_ledger_", ledger == null ? null : ledger.summary());
            hoist(campaign, "last_cleanup_", lastCleanup);
            campaign.putString("build_fingerprint", Build.FINGERPRINT);
            campaign.putString("build_display", Build.DISPLAY);
            campaign.putString("build_id", Build.ID);
            campaign.putString("build_incremental", Build.VERSION.INCREMENTAL);
            campaign.putInt("sdk_int", Build.VERSION.SDK_INT);
            campaign.putString("config_error", configError);

            // The campaign record now carries the caller's error too: it is part of the campaign's
            // own outcome, and a reader of the file should not have to consult the result to learn it.
            campaign.putString("error", results.getString("error"));

            // Source of truth for every candidate: flat, full values only. The caller's bundle is
            // merged in, and the evidence bundle is merged after the writes, so a candidate is
            // always built from original values no matter how many candidates were rejected.
            Bundle source = new Bundle();
            source.putAll(campaign);
            source.putAll(results);

            // The raw arguments are campaign detail, not result scalars: they are written to the
            // campaign record below and never travel in the result transaction.
            if (arguments != null) {
                campaign.putBundle("arguments", new Bundle(arguments));
            }
            String stem = baseConfig == null ? null : baseConfig.evidenceStem();
            String body = stem == null ? null : campaignText(campaign);
            Bundle evidence = stem == null
                    ? missingEvidence("no effective configuration: nothing to write",
                            "no effective configuration: nowhere to name the campaign record")
                    : writeCampaignEvidence(stem, body,
                            baseConfig.evidenceTimeoutMs(), maxInlineText);
            source.putAll(evidence);

            boolean evidenceComplete = evidence.getString("config_file") != null
                    && evidence.getString("campaign_file") != null
                    && evidence.getString("config_file_error") == null
                    && evidence.getString("campaign_file_error") == null;
            String status = !"complete".equals(producerStatus) ? producerStatus
                    : evidenceComplete ? "complete" : "evidence_invalid";
            source.putString("status", status);
            source.putString("producer_status", producerStatus);
            source.putBoolean("evidence_complete", evidenceComplete);

            // Delivery is measured, not estimated: each candidate is parceled the way the two binder
            // calls that carry it parcel it, and the larger call must fit the platform's suggested
            // IPC size. A candidate that does not fit is rebuilt from the full values above with a
            // halved inline limit - never by cutting a link - until it fits or the floor is reached,
            // and then the result is replaced by the bounded fallback.
            int budget = IBinder.getSuggestedMaxIpcSizeBytes();
            int code = "complete".equals(status) ? Activity.RESULT_OK : Activity.RESULT_CANCELED;
            int limit = maxInlineText;
            long lastBytes = -1L;
            String resultError = null;
            Bundle delivered = null;
            while (true) {
                Bundle candidate = new Bundle();
                String violation = buildCandidate(source, limit, candidate);
                if (violation != null) {
                    resultError = "result schema violation: " + violation;
                    break;
                }
                candidate.putInt("result_inline_limit", limit);
                candidate.putInt("result_ipc_budget_bytes", budget);
                // A fixed-width placeholder first, so reporting the measured size cannot change it:
                // a boxed long parcels as a type tag plus 8 bytes whatever its value.
                candidate.putLong("result_ipc_bytes", 0L);
                lastBytes = resultIpcBytes(code, candidate);
                if (lastBytes <= budget) {
                    candidate.putLong("result_ipc_bytes", lastBytes);
                    delivered = candidate;
                    break;
                }
                if (limit <= RunConfig.MIN_MAX_INLINE_TEXT) {
                    resultError = "result of " + lastBytes + " bytes at the floor inline limit "
                            + limit + " exceeds the suggested IPC size of " + budget + " bytes";
                    break;
                }
                limit = Math.max(RunConfig.MIN_MAX_INLINE_TEXT, limit / 2);
            }
            if (delivered == null) {
                code = Activity.RESULT_CANCELED;
                delivered = fallbackResult(source, resultError, budget, lastBytes);
            }
            finish(code, delivered);
        }
    }

    /**
     * Builds one candidate result from the full-value source: {@link RunConfig#RESULT_TEXT_KEYS}
     * values cut to {@code inlineLimit}, {@link RunConfig#RESULT_LINK_KEYS} values whole, numbers and
     * booleans copied. Returns the first schema violation, or null.
     *
     * <p>A string-valued key in neither list, a key in both, a listed key with a non-string value,
     * and any non-scalar value are violations. Nothing is dropped or guessed: the caller replaces
     * the whole result with the bounded fallback, which reports the violation.
     */
    private static String buildCandidate(Bundle source, int inlineLimit, Bundle out) {
        for (String key : new TreeSet<>(source.keySet())) {
            Object value = source.get(key);
            boolean text = RunConfig.isResultTextKey(key);
            boolean link = RunConfig.isResultLinkKey(key);
            if (value == null || value instanceof String) {
                if (text && link) {
                    return key + " is declared as both a text and a link key";
                }
                if (!text && !link) {
                    return key + " carries text but is in neither RESULT_TEXT_KEYS nor"
                            + " RESULT_LINK_KEYS";
                }
                out.putString(key, text
                        ? RunConfig.bounded((String) value, inlineLimit) : (String) value);
            } else if (value instanceof Integer || value instanceof Long
                    || value instanceof Boolean || value instanceof Float
                    || value instanceof Double) {
                if (text || link) {
                    return key + " is a declared text or link key but carries a "
                            + value.getClass().getSimpleName();
                }
                put(out, key, value);
            } else {
                return key + " carries " + value.getClass().getName()
                        + ", which the terminal result does not admit";
            }
        }
        return null;
    }

    /** The larger of the two mirrored binder calls that carry the result, plus the unmeasured part. */
    private long resultIpcBytes(int resultCode, Bundle candidate) {
        return Math.max(finishCallBytes(resultCode, candidate),
                watcherCallBytes(resultCode, candidate)) + RESULT_IPC_UNMEASURED_BYTES;
    }

    /** Mirrors {@code IActivityManager.finishInstrumentation(IApplicationThread, int, in Bundle)}. */
    private static int finishCallBytes(int resultCode, Bundle candidate) {
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(FINISH_DESCRIPTOR);
            p.writeStrongBinder(FINISH_BINDER_STAND_IN);
            p.writeInt(resultCode);
            // What a generated proxy writes for an {@code in Bundle}: a non-null marker, then the
            // bundle. This is the larger and more faithful of the two candidates.
            p.writeTypedObject(candidate, 0);
            return p.dataSize();
        } finally {
            p.recycle();
        }
    }

    /**
     * Mirrors {@code IInstrumentationWatcher.instrumentationFinished(in ComponentName, int,
     * in Bundle)}: the second hop, from system_server to the shell runner's watcher.
     */
    private int watcherCallBytes(int resultCode, Bundle candidate) {
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(WATCHER_DESCRIPTOR);
            p.writeTypedObject(getComponentName(), 0);
            p.writeInt(resultCode);
            p.writeTypedObject(candidate, 0);
            return p.dataSize();
        } finally {
            p.recycle();
        }
    }

    /**
     * Bounded replacement for a result that broke the key schema or the measured IPC budget. It is
     * always delivered with {@code RESULT_CANCELED}.
     *
     * <p>Tier 1 keeps the campaign-level links whole. If tier 1 does not fit, tier 2 drops every
     * link instead of cutting one and says so in {@code result_links_dropped}. Tier 2's strings are
     * source-owned statuses plus one error capped at {@code FALLBACK_MAX_INLINE_TEXT}, so its size
     * does not depend on the device or on the run - and it is still measured and reported, not
     * assumed.
     *
     * <p>Tiers 3 and 4 exist because tier 1 and 2 are measured against a budget this code does not
     * own: if tier 2 still does not fit, the error text is cut to {@link RunConfig#MIN_MAX_INLINE_TEXT}
     * ({@code result_error_truncated}), then removed entirely, and the outcome is measured again each
     * time. What remains after tier 4 is a fixed set of source-owned scalars whose size does not
     * depend on the run, the configuration or the device. If even that exceeded the platform's
     * suggested IPC size, the result says so in {@code result_ipc_budget_exceeded} rather than
     * claiming a fit it does not have; it is still delivered, and still canceled.
     */
    private Bundle fallbackResult(Bundle source, String resultError, int budget, long lastBytes) {
        Bundle fallback = new Bundle();
        fallback.putString("status", RESULT_INVALID);
        fallback.putString("producer_status", RunConfig.bounded(source.getString("producer_status"),
                RunConfig.MIN_MAX_INLINE_TEXT));
        fallback.putBoolean("evidence_complete", source.getBoolean("evidence_complete"));
        fallback.putString("result_error",
                RunConfig.bounded(resultError, RunConfig.FALLBACK_MAX_INLINE_TEXT));
        fallback.putLong("result_candidate_bytes", lastBytes);
        fallback.putInt("result_ipc_budget_bytes", budget);
        // Fixed-width placeholders, so reporting a tier's measurement cannot change that tier's
        // size: a boolean and a long parcel identically whatever their value.
        fallback.putBoolean("result_links_dropped", false);
        fallback.putBoolean("result_error_truncated", false);
        fallback.putBoolean("result_ipc_budget_exceeded", false);
        fallback.putLong("result_ipc_bytes", 0L);
        for (String link : RunConfig.RESULT_LINK_KEYS) {
            if (source.containsKey(link)) {
                fallback.putString(link, source.getString(link));
            }
        }
        long bytes = resultIpcBytes(Activity.RESULT_CANCELED, fallback);
        if (bytes > budget) {
            for (String link : RunConfig.RESULT_LINK_KEYS) {
                fallback.remove(link);
            }
            fallback.putBoolean("result_links_dropped", true);
            bytes = resultIpcBytes(Activity.RESULT_CANCELED, fallback);
        }
        if (bytes > budget) {
            fallback.putString("result_error",
                    RunConfig.bounded(resultError, RunConfig.MIN_MAX_INLINE_TEXT));
            fallback.putBoolean("result_error_truncated", true);
            bytes = resultIpcBytes(Activity.RESULT_CANCELED, fallback);
        }
        if (bytes > budget) {
            fallback.remove("result_error");
            bytes = resultIpcBytes(Activity.RESULT_CANCELED, fallback);
        }
        if (bytes > budget) {
            fallback.putBoolean("result_ipc_budget_exceeded", true);
            bytes = resultIpcBytes(Activity.RESULT_CANCELED, fallback);
        }
        fallback.putLong("result_ipc_bytes", bytes);
        return fallback;
    }

    /**
     * Flattens a nested bundle into {@code prefix + key} scalars, recursing with an extended prefix.
     * The report has one level, so a nested bundle cannot reach the result transaction; the file
     * keeps the same names it always had, only joined with {@code _} instead of {@code .}.
     */
    private static void hoist(Bundle target, String prefix, Bundle source) {
        if (source == null) {
            return;
        }
        for (String key : source.keySet()) {
            Object value = source.get(key);
            if (value instanceof Bundle) {
                hoist(target, prefix + key + "_", (Bundle) value);
            } else {
                put(target, prefix + key, value);
            }
        }
    }

    /** Copies one scalar into a bundle, keeping its type; a null value stays a null string. */
    private static void put(Bundle target, String key, Object value) {
        if (value == null) {
            // abort_reason and config_error are null on a normal run, and a bundle may carry a null
            // string: it is a value, not an error state, and dropping it would hide that the run
            // had nothing to report under that key.
            target.putString(key, null);
        } else if (value instanceof String) {
            target.putString(key, (String) value);
        } else if (value instanceof Integer) {
            target.putInt(key, (Integer) value);
        } else if (value instanceof Boolean) {
            target.putBoolean(key, (Boolean) value);
        } else if (value instanceof Long) {
            target.putLong(key, (Long) value);
        } else if (value instanceof Float) {
            target.putFloat(key, (Float) value);
        } else if (value instanceof Double) {
            target.putDouble(key, (Double) value);
        } else {
            throw new IllegalStateException(
                    "unexpected scalar type for " + key + ": " + (value == null
                            ? "null" : value.getClass().getName()));
        }
    }

    /**
     * Writes the two campaign-level evidence files and waits for them with an explicit budget.
     *
     * <p>The writes run on a fresh executor, because the evidence executor may be stuck behind a
     * repetition write that already timed out, and they fill a fresh bundle that is merged into the
     * result only after they returned: a write that outlives its budget must not touch a bundle the
     * result transaction is already parceling. When the budget expires, both files are reported as
     * missing with that reason, the abandoned bundle is never returned, and the result is still
     * delivered, so no storage stall can keep the campaign from reporting.
     *
     * <p>The configuration file is written first, so the campaign record can carry its outcome. The
     * campaign record is the one artifact that cannot describe its own write; whatever it says about
     * the configuration file was true when its bytes were produced.
     */
    private Bundle writeCampaignEvidence(String stem, String body, long budgetMs,
            int maxInlineText) {
        ExecutorService writer = Executors.newSingleThreadExecutor(runnable ->
                new Thread(runnable, "sfworkload-result-evidence"));
        Bundle written = new Bundle();
        Context context = getTargetContext();
        byte[] configBytes = baseConfig.configText().getBytes(StandardCharsets.UTF_8);
        try {
            CompletableFuture<Void> files = CompletableFuture.runAsync(() -> {
                RunLedger.writeFile(context, written, "config_file",
                        RunConfig.configFileName(stem), configBytes, maxInlineText);
                StringBuilder sb = new StringBuilder(body);
                sb.append("\n[campaign evidence]\n");
                dumpScalars(sb, "", written);
                RunLedger.writeFile(context, written, "campaign_file",
                        RunConfig.campaignFileName(stem),
                        sb.toString().getBytes(StandardCharsets.UTF_8), maxInlineText);
            }, writer);
            files.get(budgetMs, TimeUnit.MILLISECONDS);
            return written;
        } catch (TimeoutException e) {
            return missingEvidence("the writes did not return within evidence_timeout_ms "
                    + budgetMs + " ms; the campaign stopped waiting for them");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return missingEvidence("interrupted while waiting for the writes: " + e);
        } catch (ExecutionException e) {
            return missingEvidence("the writes failed: " + e.getCause());
        } finally {
            writer.shutdownNow();
        }
    }

    private static Bundle missingEvidence(String reason) {
        return missingEvidence(reason, reason);
    }

    private static Bundle missingEvidence(String configReason, String campaignReason) {
        Bundle missing = new Bundle();
        missing.putString("config_file_error", configReason);
        missing.putString("campaign_file_error", campaignReason);
        return missing;
    }

    /**
     * The campaign record written next to the evidence: every scalar the terminal bundle carries,
     * plus one section per repetition. Written to a file because the repetition detail grows with
     * the campaign, while a result transaction does not.
     *
     * <p>This is a full-value document, not a bounded transport: nothing is truncated, because the
     * file's size is bounded by the configuration (repetitions times a key set fixed in source) and
     * a truncated record would be worse evidence than a large one.
     */
    private String campaignText(Bundle campaign) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("format=sfworkload-campaign-2\n");
        dumpScalars(sb, "", campaign);
        for (int i = 0; i < repetitionSummaries.size(); i++) {
            Bundle b = repetitionSummaries.get(i);
            sb.append("\n[repetition ").append(b.getInt("repetition", i)).append("]\n");
            dumpScalars(sb, "", b);
        }
        return sb.toString();
    }

    /** A null value; cannot be produced by {@link #escape}, so it differs from the text "null". */
    private static final String NULL_VALUE = "\\N";

    /** A value the producer could not read; the rest of the line is the escaped exception text. */
    private static final String UNREADABLE_PREFIX = "\\E";

    /**
     * Renders one bundle as {@code key=value} lines, recursing into nested bundles. Both the key and
     * the value are escaped, and so is the nesting separator, so neither a key nor a value can add a
     * line or move the delimiter: {@code arguments} keys come from {@code am -e} and are not under
     * this module's control. {@link #escape} documents the escapes; INSTRUMENTATION.md documents the
     * decoding.
     */
    private static void dumpScalars(StringBuilder sb, String prefix, Bundle b) {
        for (String key : new TreeSet<>(b.keySet())) {
            String name = prefix + escape(key, true);
            Object value;
            try {
                value = b.get(key);
            } catch (RuntimeException e) {
                sb.append(name).append('=').append(UNREADABLE_PREFIX)
                        .append(escape(String.valueOf(e), false)).append('\n');
                continue;
            }
            if (value instanceof Bundle) {
                dumpScalars(sb, name + ".", (Bundle) value);
            } else {
                sb.append(name).append('=')
                        .append(value == null ? NULL_VALUE : escape(String.valueOf(value), false))
                        .append('\n');
            }
        }
    }

    /**
     * Escapes one key ({@code key = true}) or value of the campaign record. Keys additionally escape
     * {@code =} and {@code .}, the delimiter and the nesting separator; values do not need to,
     * because the delimiter is the first unescaped {@code =} of a line. Both escape control
     * characters and the Unicode line and paragraph separators, because a reader that splits lines
     * with Python's {@code splitlines()} or a similar helper treats them as line breaks.
     */
    private static String escape(String s, boolean key) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                sb.append("\\\\");
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (key && (c == '=' || c == '.')) {
                sb.append('\\').append(c);
            } else if (c < 0x20 || c == 0x7f || c == 0x85 || c == 0x2028 || c == 0x2029) {
                sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Free text truncated to this run's inline bound, or the fallback bound with no configuration. */
    private String bounded(String text) {
        return RunConfig.bounded(text,
                baseConfig == null ? RunConfig.FALLBACK_MAX_INLINE_TEXT : baseConfig.maxInlineText());
    }

    /**
     * What is left of a shared deadline in milliseconds, never negative. Two waits that belong to
     * the same phase take their remaining time from one deadline instead of each spending the whole
     * budget, so the campaign budget counts that phase once.
     */
    private static long remainingMs(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    /**
     * Writes one repetition's evidence, delivers its status record and reports why the evidence is
     * missing, or {@code null} when it was written.
     *
     * <p>The write runs on the evidence executor and is synchronous, so the budget bounds the wait
     * and not the write: when it expires the campaign stops waiting, delivers a record that says the
     * evidence is missing and marks the repetition invalid, instead of holding the campaign open
     * indefinitely. Delivery happens here, on the campaign thread, never on the writer's, so a write
     * that outlives its budget cannot deliver a record after the campaign's own result.
     */
    private String emitEvidence(RunLedger ledger, RunConfig config, int repetition,
            WorkloadActivity modeActivity) {
        ExecutorService executor = ioExecutor;
        Context context = getTargetContext();
        Bundle status = null;
        String waitError = null;
        if (executor == null) {
            waitError = "no evidence executor: nothing was written";
        } else {
            long budget = config.evidenceTimeoutMs();
            CompletableFuture<Bundle> written = CompletableFuture.supplyAsync(
                    () -> {
                        Bundle emitted = ledger.emit(config, repetition, context);
                        ModeEvidence modeEvidence = modeActivity == null ? null
                                : modeActivity.modeEvidence();
                        if (modeEvidence != null) {
                            emitted = modeEvidence.emit(context, config, repetition, emitted);
                        }
                        return emitted;
                    }, executor);
            try {
                status = written.get(budget, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                waitError = "the evidence write did not return within evidence_timeout_ms " + budget
                        + " ms; the campaign stopped waiting for it";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                waitError = "interrupted while waiting for the evidence write: " + e;
            } catch (ExecutionException e) {
                waitError = bounded("the evidence write failed: " + e.getCause());
            }
        }
        if (status == null) {
            // The repetition is still reported, so its outcome is visible although its evidence is
            // not: the missing evidence is then part of why it is invalid.
            status = new Bundle();
            status.putString("run_id", config.nameRunId());
            status.putInt("repetition", repetition);
            status.putString("config_hash", config.configHash());
            status.putBoolean("evidence_missing", true);
            status.putString("evidence_error", waitError);
        }
        summaryFor(repetition).putBundle("evidence", new Bundle(status));
        sendStatus(Activity.RESULT_OK, status);
        return waitError != null ? waitError : status.getString("evidence_error");
    }

    /** Shared identity, clock-domain and display facts added to every mode's repetition summary. */
    private void augmentCommonSummary(RunConfig config, WorkloadActivity running, Bundle summary) {
        Context target = getTargetContext();
        summary.putString("package", target == null ? "" : target.getPackageName());
        if (target != null) {
            android.content.pm.ApplicationInfo appInfo = target.getApplicationInfo();
            summary.putInt("application_category",
                    appInfo == null ? android.content.pm.ApplicationInfo.CATEGORY_UNDEFINED
                            : appInfo.category);
        }
        summary.putInt("uid", android.os.Process.myUid());
        summary.putInt("pid", android.os.Process.myPid());
        summary.putString("clock_domain_phase", "System.nanoTime monotonic (ns)");
        summary.putString("clock_domain_work", "SystemClock.uptimeNanos (ns)");
        summary.putString("clock_domain_wall", "System.currentTimeMillis (ms)");
        if (running != null) {
            Bundle display = running.describeDisplay();
            if (display != null) {
                summary.putLong("refresh_period_ns",
                        display.getLong("refresh_period_ns", -1L));
                summary.putBundle("display_snapshot", display);
            }
        }
        if (!summary.containsKey("process_thread_identities")) {
            StringBuilder ids = new StringBuilder();
            java.io.File[] tasks = new java.io.File("/proc/self/task").listFiles();
            if (tasks != null) {
                java.util.Arrays.sort(tasks);
                for (java.io.File task : tasks) {
                    if (ids.length() > 0) {
                        ids.append(';');
                    }
                    String name = "?";
                    try (java.io.FileInputStream in =
                            new java.io.FileInputStream(new java.io.File(task, "comm"))) {
                        byte[] buffer = new byte[64];
                        int n = in.read(buffer);
                        if (n > 0) {
                            name = new String(buffer, 0, n,
                                    java.nio.charset.StandardCharsets.US_ASCII).trim()
                                    .replace(' ', '_');
                        }
                    } catch (java.io.IOException | RuntimeException ignored) {
                        name = "?";
                    }
                    ids.append(task.getName()).append(':').append(name);
                }
            }
            summary.putString("process_thread_identities", ids.toString());
        }
        summary.putString("process_thread_identities_at_publish",
                java.util.Arrays.toString(new java.io.File("/proc/self/task").list()));
        summary.putInt("instrumentation_tid", android.os.Process.myTid());
    }

    /** Campaign-level abort; the teardown of the current repetition still completes. */
    void abort(String reason) {
        synchronized (terminalLock) {
            // A result that was already delivered is final: an abort that arrives afterwards cannot
            // rewrite it, and an abort that arrives first wins the selection above.
            if (terminalEmitted || aborted) {
                return;
            }
            aborted = true;
            abortReason = reason;
        }
        disarmWatchdog();
        // Cleanup is posted and not awaited: the abort path must not depend on UI progress.
        mainHandler.post(() -> {
            WorkloadActivity running = activity;
            if (running != null) {
                running.stopRun("abort: " + reason);
            }
        });
    }

    /**
     * Resets the activity, finishes it, waits for its destruction and settles, each phase under its
     * own budget, and refuses the reset when the repetition's own teardown was not acknowledged.
     *
     * <p>A reset is the second teardown of the same scene. Starting it after a failed, unacknowledged
     * or destruction-released teardown would hide the first failure behind a second attempt, so the
     * campaign ends instead: the activity is still finished, because leaving it in front of the
     * device is worse than an aborted campaign.
     */
    private void finishRepetition(WorkloadActivity running, RunConfig config, int repetition) {
        Bundle before = running.cleanupFacts();
        attachCleanup(repetition, before);
        if (!cleanupAcknowledged(before)) {
            abort("reset refused: repetition " + repetition + " ended with an unacknowledged "
                    + "teardown: " + describeCleanup(before));
        } else {
            long budget = config.drainTimeoutMs() + (long) config.phaseSlackMs();
            armPhaseWatchdog(budget, "reset");
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget);
            try {
                CompletableFuture<Void> teardown = onMainThreadCleanup(
                        () -> running.stopRun("repetition-reset"), remainingMs(deadline));
                teardown.get(remainingMs(deadline), TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                // An unresolved teardown leaves the scene in an unknown state, so no further
                // repetition starts on top of it: the campaign ends with the reason attached.
                abort("teardown unresolved in repetition " + repetition + ": " + e);
            } finally {
                // The reset has its own deadline; it must not stay armed over the finish, the
                // destruction wait, the settle or the evidence write that follow.
                cancel(phaseTask);
                attachCleanup(repetition, running.cleanupFacts());
            }
            if (!cleanupAcknowledged(running.cleanupFacts())) {
                abort("reset refused: the reset teardown of repetition " + repetition
                        + " was not acknowledged: " + describeCleanup(running.cleanupFacts()));
            }
        }
        if (aborted) {
            // The activity is still finished and its destruction still observed, so the terminal
            // evidence carries the real lifecycle outcome instead of a guess.
            finishAndObserve(running, config, repetition);
            return;
        }
        finishAndObserve(running, config, repetition);
        // A bounded sleep, not a wait for an event: it cannot be cut short and it cannot overrun
        // reset_settle_ms, which is what campaign_budget_ms accounts for. No watchdog is armed here.
        settle(config.resetSettleMs());
    }

    /**
     * Finishes the activity and waits, bounded, for the system to destroy it, then collects the
     * cleanup facts again: the destruction is a lifecycle fact that only exists after the finish, and
     * reporting the earlier snapshot as the final one would hide it. The finish is posted and bounded
     * by {@code phase_slack_ms}; the destruction is then awaited for {@code destruction_timeout_ms},
     * and when it is not observed within that wait, that is reported as exactly that, never assumed.
     */
    private void finishAndObserve(WorkloadActivity running, RunConfig config, int repetition) {
        armPhaseWatchdog(config.phaseSlackMs(), "cleanup");
        try {
            onMainThreadCleanup(() -> {
                running.finish();
                return null;
            }, config.phaseSlackMs());
        } catch (Exception e) {
            abort("could not finish the activity of repetition " + repetition + ": " + e);
        } finally {
            cancel(phaseTask);
        }
        if (!running.awaitDestroyed(config.destructionTimeoutMs())) {
            // A finished activity whose destruction was not observed may still own its scene, so
            // the next repetition would start over an unknown lifecycle. That ends the campaign.
            String reason = "the activity of repetition " + repetition
                    + " was not destroyed within destruction_timeout_ms "
                    + config.destructionTimeoutMs() + " ms after finish()";
            summaryFor(repetition).putString("destruction_unobserved", reason);
            abort(reason);
        }
        attachCleanup(repetition, running.cleanupFacts());
    }

    /** True when the teardown was acknowledged and nothing was released by destruction. */
    private static boolean cleanupAcknowledged(Bundle cleanup) {
        if (cleanup == null) {
            return true;
        }
        return cleanup.getBoolean("teardown_acknowledged")
                && cleanup.getString("teardown_failure") == null
                && !cleanup.getBoolean("released_during_destruction");
    }

    private static String describeCleanup(Bundle cleanup) {
        if (cleanup == null) {
            return "no cleanup facts";
        }
        return "acknowledged=" + cleanup.getBoolean("teardown_acknowledged")
                + ", failure=" + cleanup.getString("teardown_failure")
                + ", released_during_destruction="
                + cleanup.getBoolean("released_during_destruction")
                + ", scene_owned=" + cleanup.getBoolean("scene_owned");
    }

    /**
     * Attaches the teardown outcome to the repetition it belongs to and to the campaign result.
     *
     * <p>Keyed by the repetition number, never by position: a repetition that failed before it
     * reported a producer verdict has no entry of its own yet, and writing into the previous entry
     * would attribute this repetition's teardown to a measurement it did not touch.
     */
    private void attachCleanup(int repetition, Bundle cleanup) {
        if (cleanup == null) {
            return;
        }
        lastCleanup = cleanup;
        summaryFor(repetition).putBundle("cleanup", cleanup);
    }

    /** The reported repetition with this number, created when it ended before it could report. */
    private Bundle summaryFor(int repetition) {
        for (Bundle b : repetitionSummaries) {
            if (b.getInt("repetition") == repetition) {
                return b;
            }
        }
        Bundle b = new Bundle();
        b.putInt("repetition", repetition);
        b.putString("status", "invalid");
        b.putString("invalid_reason",
                "the repetition ended before it reported a producer verdict");
        repetitionSummaries.add(b);
        synchronized (terminalLock) {
            invalidRepetitions++;
        }
        return b;
    }

    /**
     * A repetition whose accounting could not be delivered is not a usable measurement: the
     * evidence write is part of the verdict, not a side effect of it.
     */
    private void recordEvidenceFailure(int repetition, String error) {
        Bundle b = summaryFor(repetition);
        // Counted once per repetition: an already invalid repetition keeps its own reason too,
        // because the evidence failure explains a different defect than the producer verdict did.
        boolean countedInvalid = "invalid".equals(b.getString("status"));
        String previous = b.getString("invalid_reason");
        b.putString("status", "invalid");
        b.putString("invalid_reason", (previous == null || previous.isEmpty() ? "" : previous + "; ")
                + "ledger evidence could not be written: " + error);
        b.putBoolean("evidence_missing", true);
        if (!countedInvalid) {
            synchronized (terminalLock) {
                invalidRepetitions++;
            }
        }
    }

    /**
     * Runs {@code action} on the main thread and returns what it produced. A campaign that was
     * cancelled meanwhile neither posts the action nor runs it when the looper gets to it, so a
     * timed-out step cannot later start work against resources the campaign already abandoned.
     *
     * <p>The campaign runs on the instrumentation thread, which has no looper of its own, while the
     * window, the scene and the vsync loop belong to the main looper ({@code VsyncLoop.start} calls
     * {@code Choreographer.getInstance()}, which throws on a thread without a looper, and {@code
     * removeVsyncCallback} must run on the thread that posted it). Only the posted action runs on
     * the main thread; every blocking wait stays on the caller.
     */
    private <T> T onMainThread(Callable<T> action, long timeoutMs) throws Exception {
        return post(action, timeoutMs, true);
    }

    /** Same as {@link #onMainThread} but always runs, so cleanup is not skipped after an abort. */
    private <T> T onMainThreadCleanup(Callable<T> action, long timeoutMs) throws Exception {
        return post(action, timeoutMs, false);
    }

    private <T> T post(Callable<T> action, long timeoutMs, boolean honourCancellation)
            throws Exception {
        if (honourCancellation) {
            checkCancelled();
        }
        final AtomicReference<T> value = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
        if (!mainHandler.post(() -> {
            try {
                if (honourCancellation) {
                    checkCancelled();
                }
                value.set(action.call());
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                done.countDown();
            }
        })) {
            throw new IllegalStateException("main looper rejected the posted action");
        }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw new TimeoutException("main thread did not run the posted action within "
                    + timeoutMs + " ms");
        }
        Throwable thrown = failure.get();
        if (thrown instanceof Exception) {
            throw (Exception) thrown;
        }
        if (thrown != null) {
            throw new IllegalStateException(thrown);
        }
        return value.get();
    }

    /**
     * Launches the activity on its own thread; a blocked launch is bounded, not waited for.
     *
     * <p>Ownership of the launched activity is handed over exactly once. The campaign claims it when
     * the wait returned it; every other outcome — a timeout, a failed launch — abandons it, and an
     * abandoned launch finishes whatever appears later. A single global cancellation flag cannot
     * establish that handoff, because the launch can complete between the wait giving up and the
     * flag being set.
     */
    private WorkloadActivity launchActivityBounded(RunConfig config) throws Exception {
        final LaunchHandle launch = new LaunchHandle(mainHandler);
        Thread thread = new Thread(() -> {
            try {
                launch.future().complete(launchActivity(config));
            } catch (Throwable t) {
                launch.future().completeExceptionally(t);
            }
        }, "sfworkload-launch");
        thread.setDaemon(true);
        thread.start();

        WorkloadActivity launched;
        try {
            launched = launch.future().get(config.prepareTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // The launch may still be blocked inside the system; the campaign stops waiting for it
            // and hands ownership to the cleanup that finishes whatever appears later.
            launch.abandon();
            throw new TimeoutException("activity launch did not return within "
                    + config.prepareTimeoutMs() + " ms");
        } catch (InterruptedException | ExecutionException e) {
            launch.abandon();
            throw e;
        }
        if (!launch.claim()) {
            throw new IllegalStateException("launch ownership was resolved elsewhere; the campaign "
                    + "does not own the activity it received");
        }
        return launched;
    }

    /**
     * Ownership of one launch: the campaign or the cleanup path, never both and never neither.
     * Exactly one side wins the atomic decision, and the loser's activity (if it appears at all) is
     * finished on the main thread instead of being left in front of the device.
     */
    private static final class LaunchHandle {
        private final CompletableFuture<WorkloadActivity> future = new CompletableFuture<>();
        private final AtomicBoolean decided = new AtomicBoolean();
        private final Handler mainHandler;

        LaunchHandle(Handler mainHandler) {
            this.mainHandler = mainHandler;
        }

        CompletableFuture<WorkloadActivity> future() {
            return future;
        }

        /** Takes ownership for the campaign; false when the cleanup path already owns it. */
        boolean claim() {
            return decided.compareAndSet(false, true);
        }

        /** Gives up ownership; an activity that still arrives is finished, not leaked. */
        void abandon() {
            if (!decided.compareAndSet(false, true)) {
                return;
            }
            future.whenComplete((launched, error) -> {
                if (launched != null) {
                    mainHandler.post(launched::finish);
                }
            });
        }
    }

    private WorkloadActivity launchActivity(RunConfig config) {
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.setClassName(getTargetContext(), WorkloadActivity.class.getName());
        intent.putExtra(WorkloadActivity.EXTRA_MODE, config.mode());
        intent.putExtra(WorkloadActivity.EXTRA_PAYLOAD, config.payload());
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        Activity launched = startActivitySync(intent);
        waitForIdleSync();
        if (!(launched instanceof WorkloadActivity)) {
            throw new IllegalStateException("launched activity is not a WorkloadActivity: "
                    + launched);
        }
        return (WorkloadActivity) launched;
    }

    /**
     * Turns one repetition's phase summary into a reported repetition with an explicit producer
     * verdict. Only a normal duration completion with usable measured submissions is valid.
     */
    private void recordRepetition(RunConfig config, int repetition, Bundle phaseSummary) {
        String invalid = producerInvalidReason(config, phaseSummary);
        Bundle b = new Bundle();
        b.putInt("repetition", repetition);
        b.putString("run_id", config.nameRunId());
        b.putString("config_hash", config.configHash());
        b.putString("status", invalid == null ? "ok" : "invalid");
        if (invalid != null) {
            b.putString("invalid_reason", invalid);
            synchronized (terminalLock) {
                invalidRepetitions++;
            }
        }
        b.putBundle("phase", phaseSummary);
        repetitionSummaries.add(b);
    }

    private static String producerInvalidReason(RunConfig config, Bundle summary) {
        String status = summary.getString("status");
        if (status != null && !"ok".equals(status)) {
            return "producer status " + status;
        }
        String stop = summary.getString("stop_reason");
        if (!"duration-complete".equals(stop)) {
            return "stop reason '" + stop + "' is not a normal duration completion";
        }
        if (summary.getBoolean("ledger_overflow")) {
            return "ledger overflow";
        }
        int producerFailures = summary.getInt("producer_failures");
        if (producerFailures > 0) {
            return producerFailures + " producer failure(s): " + summary.getString("failure_reasons");
        }
        int measured = summary.getInt("measured_callbacks");
        if (measured <= 0) {
            return "no measured callbacks";
        }
        if (summary.getLong("measured_span_ns") <= 0L) {
            return "measured interval is empty";
        }
        int failed = summary.getInt("submissions_failed");
        if (failed > 0) {
            return failed + " submission(s) failed";
        }
        if (summary.getBoolean("render_validation_failed")) {
            String renderFailure = summary.getString("render_validation_failure");
            return renderFailure == null ? "render validation failed" : renderFailure;
        }
        if (!RunConfig.MODE_SF.equals(config.mode())) {
            if (summary.getInt("draw_callbacks_measured") <= 0) {
                return "no measured draw completion";
            }
            if (RunConfig.MODE_HWUI.equals(config.mode())
                    && summary.getInt("metrics_matched_measured") <= 0) {
                return "no measured associated FrameMetrics for HWUI";
            }
        }
        Bundle display = summary.getBundle("display");
        String changed = display == null ? null : display.getString("environment_change");
        if (changed != null) {
            return "environment changed during the run: " + changed;
        }
        if (measured > config.maxCallbacks()) {
            return "measured callbacks " + measured + " exceed max_callbacks "
                    + config.maxCallbacks();
        }
        return null;
    }

    /**
     * Disarms the callback-liveness watchdog. Called from the campaign when the phase completed and
     * from the loop when submission stops, because the bounded drain that follows a stop is not a
     * missing callback.
     */
    void disarmLiveness() {
        cancel(livenessTask);
    }

    private void armPhaseWatchdog(long timeoutMs, String stage) {
        ScheduledExecutorService executor = watchdog;
        if (executor == null) {
            return;
        }
        cancel(phaseTask);
        phaseTask = executor.schedule(() -> abort("watchdog: " + stage + " exceeded "
                + timeoutMs + " ms"), timeoutMs, TimeUnit.MILLISECONDS);
    }

    private void armLivenessWatchdog(RunConfig config, RunLedger ledger) {
        ScheduledExecutorService executor = watchdog;
        if (executor == null) {
            return;
        }
        cancel(livenessTask);
        final long armedNs = System.nanoTime();
        long period = Math.max(config.livenessMinPeriodMs(),
                config.callbackTimeoutMs() / config.livenessPeriodDivisor());
        livenessTask = executor.scheduleAtFixedRate(() -> {
            long last = ledger.lastCallbackNs();
            long referenceNs = last == 0L ? armedNs : last;
            long silenceMs = (System.nanoTime() - referenceNs) / 1000000L;
            if (silenceMs > config.callbackTimeoutMs()) {
                abort("watchdog: " + (last == 0L ? "no first vsync callback"
                        : "no vsync callback") + " for " + silenceMs + " ms (limit "
                        + config.callbackTimeoutMs() + " ms)");
            }
        }, period, period, TimeUnit.MILLISECONDS);
    }

    private void disarmWatchdog() {
        cancel(phaseTask);
        cancel(livenessTask);
    }

    private void checkCancelled() throws AbortedException {
        if (aborted) {
            throw new AbortedException("campaign aborted: " + abortReason);
        }
    }

    private static void cancel(ScheduledFuture<?> task) {
        if (task != null) {
            task.cancel(false);
        }
    }

    private static long measureBudgetMs(RunConfig config) {
        return config.prepareTimeoutMs() + (long) config.warmupMs() + config.durationMs()
                + config.drainTimeoutMs() + config.phaseSlackMs();
    }

    private static void settle(int settleMs) {
        if (settleMs <= 0) {
            return;
        }
        try {
            Thread.sleep(settleMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void shutdown(ExecutorService executor) {
        if (executor == null) {
            return;
        }
        executor.shutdownNow();
    }

    /** A cancelled campaign; not a failure of the workload and not an invalid repetition. */
    static final class AbortedException extends Exception {
        private static final long serialVersionUID = 1L;

        AbortedException(String message) {
            super(message);
        }
    }
}
