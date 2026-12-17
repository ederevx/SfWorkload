/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.sfworkload;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.view.WindowManager;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Hosts the {@link SurfaceView} whose child layer the workload composes into, and owns the window
 * and display preconditions of one repetition.
 *
 * <p>Screen-on and unlocked are preconditions, not things this activity arranges: the driver never
 * unlocks the phone, so every run rechecks them and fails the repetition when they do not hold. The
 * activity keeps the screen on for the duration it is in front.
 *
 * <p>The environment is frozen at start: the display configuration and the surface geometry the run
 * began with are the ones its numbers belong to. A surface resize, a rotation, a mode or a refresh
 * change during the run stops the loop and marks the run as changed, instead of letting a moving
 * environment masquerade as a measurement.
 */
public final class WorkloadActivity extends Activity
        implements SurfaceHolder.Callback, DisplayManager.DisplayListener {

    static final String EXTRA_MODE = "mode";
    static final String EXTRA_PAYLOAD = "payload";

    private SurfaceView surfaceView;
    private ModeWorkloadView modeView;
    private ModeRun modeRun;
    private ModeEvidence modeEvidence;
    private String mode = RunConfig.MODE_SF;
    private CompletableFuture<Void> modeTeardown;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean surfaceReady = new AtomicBoolean(false);
    private final AtomicInteger surfaceGeneration = new AtomicInteger(0);
    private final AtomicReference<LayerScene> scene = new AtomicReference<>();
    private final AtomicReference<String> environmentChange = new AtomicReference<>();
    private volatile VsyncLoop loop;
    private volatile CompletableFuture<Void> teardown;
    private volatile String teardownFailure;
    private volatile String teardownReason;
    private volatile boolean teardownAcknowledged;
    private volatile boolean destroyedWithOwnedScene;
    /** Counted down in {@link #onDestroy()}, so the campaign can report whether it observed it. */
    private final CountDownLatch destroyedLatch = new CountDownLatch(1);
    private Bundle initialFacts;
    private volatile int initialDisplayId = -1;
    private DisplayManager displayManager;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        String requestedMode = getIntent() == null ? null
                : getIntent().getStringExtra(EXTRA_MODE);
        if (requestedMode != null && !requestedMode.isEmpty()) {
            mode = requestedMode;
        }
        String requestedPayload = getIntent() == null ? null
                : getIntent().getStringExtra(EXTRA_PAYLOAD);
        if (RunConfig.MODE_SF.equals(mode)
                || RunConfig.PAYLOAD_ENGINE_GLES3.equals(requestedPayload)) {
            surfaceView = new SurfaceView(this);
            surfaceView.setKeepScreenOn(true);
            surfaceView.getHolder().addCallback(this);

            setContentView(surfaceView, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            modeView = new ModeWorkloadView(this);
            modeView.setKeepScreenOn(true);
            setContentView(modeView, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
    }

    Surface engineSurface() {
        SurfaceView view = surfaceView;
        return view == null ? null : view.getHolder().getSurface();
    }

    int surfaceGeneration() {
        return surfaceGeneration.get();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceGeneration.incrementAndGet();
        surfaceReady.set(true);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        surfaceGeneration.incrementAndGet();
        surfaceReady.set(true);
        if (loop != null && loop.isRunning()) {
            environmentChange.compareAndSet(null,
                    "surface changed to " + width + "x" + height + " during the run");
            stopLoop("surface-changed");
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady.set(false);
        if (loop != null && loop.isRunning()) {
            environmentChange.compareAndSet(null, "surface was destroyed during the run");
        }
        stopLoop("surface-destroyed");
    }

    @Override
    public void onDisplayChanged(int displayId) {
        Display display = getDisplay();
        if (display != null && displayId == display.getDisplayId()
                && loop != null && loop.isRunning()) {
            environmentChange.compareAndSet(null,
                    "display configuration changed during the run (rotation, mode or refresh)");
            stopLoop("display-changed");
        }
    }

    @Override
    public void onDisplayAdded(int displayId) {
    }

    @Override
    public void onDisplayRemoved(int displayId) {
        // The display the run started on is remembered: once getDisplay() returns null, the id of
        // the removed display can no longer be recovered from the activity.
        Display display = getDisplay();
        int current = display != null ? display.getDisplayId() : initialDisplayId;
        if (displayId == current && loop != null && loop.isRunning()) {
            environmentChange.compareAndSet(null, "the display left during the run");
            stopLoop("display-removed");
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        // The manifest declares configChanges, so the activity survives a rotation, a ui-mode or a
        // density change instead of being recreated mid-run. The change is still reported: the
        // numbers of this repetition belong to the configuration they started under.
        environmentChange.compareAndSet(null, "configuration changed during the run");
        super.onConfigurationChanged(newConfig);
    }

    @Override
    protected void onPause() {
        stopLoop("activity-paused");
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        try {
            ModeRun currentRun = modeRun;
            if (currentRun != null) {
                boolean wasRunning = currentRun.isRunning();
                String modeError = currentRun.destroy();
                if (modeError != null) {
                    teardownFailure = teardownFailure == null ? modeError
                            : teardownFailure + "; " + modeError;
                }
                if (wasRunning) {
                    destroyedWithOwnedScene = true;
                    if (!teardownAcknowledged) {
                        teardownFailure = teardownFailure == null
                                ? "destroyed with an active mode run: teardown was not acknowledged"
                                : teardownFailure;
                    }
                }
            }
            unregisterDisplayListener();
            LayerScene current = scene.getAndSet(null);
            if (current != null) {
                // Destruction can only release locally. That is not an acknowledged detachment, so
                // it is recorded as what it is instead of being reported as a completed teardown,
                // and the fact outlives the ownership it belongs to: stopRun() after this point sees
                // no scene, and must not mistake that for a teardown that was acknowledged.
                destroyedWithOwnedScene = true;
                if (!teardownAcknowledged) {
                    teardownFailure = teardownFailure == null
                            ? "destroyed with an owned scene: the detach was never acknowledged"
                            : teardownFailure;
                }
                current.close();
            }
        } finally {
            destroyedLatch.countDown();
            super.onDestroy();
        }
    }

    /**
     * Waits, bounded, for the system to destroy this activity. Called after {@link #finish()} on the
     * campaign thread: the destruction itself is dispatched on the main thread, so waiting for it
     * there would wait for the very thread that has to run it.
     */
    boolean awaitDestroyed(long timeoutMs) {
        try {
            return destroyedLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Whether destruction already happened, without waiting. */
    boolean destructionObserved() {
        return destroyedLatch.getCount() == 0L;
    }

    /** Display and window facts this repetition ran against, for the report. */
    Bundle describeDisplay() {
        Bundle b = new Bundle();
        Display display = getDisplay();
        PowerManager power = getSystemService(PowerManager.class);
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);

        if (display != null) {
            Display.Mode mode = display.getMode();
            b.putInt("display_id", display.getDisplayId());
            b.putInt("display_state", display.getState());
            b.putInt("rotation", display.getRotation());
            b.putFloat("refresh_hz", display.getRefreshRate());
            long refreshPeriodNs = display.getRefreshRate() > 0f
                    ? Math.round(1_000_000_000.0 / display.getRefreshRate()) : -1L;
            b.putLong("refresh_period_ns", refreshPeriodNs);
            b.putBoolean("display_valid", display.isValid());
            if (mode != null) {
                b.putInt("mode_id", mode.getModeId());
                b.putFloat("mode_refresh_hz", mode.getRefreshRate());
                b.putInt("mode_width_px", mode.getPhysicalWidth());
                b.putInt("mode_height_px", mode.getPhysicalHeight());
            }
        } else {
            b.putBoolean("display_valid", false);
        }
        b.putBoolean("interactive", power != null && power.isInteractive());
        b.putBoolean("keyguard_locked", keyguard != null && keyguard.isKeyguardLocked());
        // This is the user setting, not a measurement of the emitted panel luminance.
        b.putInt("screen_brightness_setting",
                Settings.System.getInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, -1));
        b.putString("screen_brightness_note",
                "screen_brightness_setting is Settings.System.SCREEN_BRIGHTNESS, a user setting, "
                        + "not a measurement of the panel's emitted luminance");
        b.putBoolean("surface_ready", surfaceReady.get());

        SurfaceView view = surfaceView;
        if (view != null) {
            Rect frame = view.getHolder().getSurfaceFrame();
            b.putInt("surface_width_px", frame.width());
            b.putInt("surface_height_px", frame.height());
            SurfaceControl parent = view.getSurfaceControl();
            b.putBoolean("parent_present", parent != null && parent.isValid());
        }
        return b;
    }

    /**
     * Facts a repetition is attributed to: the environment it started in and the one it ended in,
     * reported separately, with the display it started on. Read once, before the result future is
     * completed, so the reader never observes a bundle that is still being written. The teardown
     * outcome is not part of this snapshot: it did not exist yet when the loop published, and it is
     * reported separately by {@link #cleanupFacts()} after the teardown resolved.
     */
    Bundle runFacts() {
        Bundle b = new Bundle();
        b.putBundle("initial", initialFacts == null ? describeDisplay() : initialFacts);
        b.putBundle("final", describeDisplay());
        b.putInt("initial_display_id", initialDisplayId);
        b.putString("environment_change", environmentChange.get());
        return b;
    }

    /**
     * Outcome of the teardown of this repetition, taken after it resolved: whether the detach was
     * acknowledged, why it failed, whether the scene is still owned and whether the activity was
     * destroyed while still owning it.
     */
    Bundle cleanupFacts() {
        Bundle b = new Bundle();
        b.putString("reason", teardownReason);
        b.putBoolean("teardown_acknowledged", teardownAcknowledged);
        b.putString("teardown_failure", teardownFailure);
        b.putBoolean("scene_owned", scene.get() != null);
        b.putBoolean("released_during_destruction", destroyedWithOwnedScene);
        b.putBoolean("destruction_observed", destructionObserved());
        return b;
    }

    /**
     * Creates the children, starts the vsync loop and completes when the campaign phase ends. Runs
     * on the UI thread because both the scene and the loop belong to it.
     */
    CompletableFuture<Bundle> startRun(RunConfig config, BufferBank bank, RunLedger ledger,
            Runnable submissionStopped) {
        if (loop != null) {
            throw new IllegalStateException("a run is already active");
        }
        environmentChange.set(null);
        teardown = null;
        teardownFailure = null;
        teardownReason = null;
        teardownAcknowledged = false;
        destroyedWithOwnedScene = false;
        modeTeardown = null;
        modeRun = null;
        modeEvidence = null;
        // The environment the numbers belong to is frozen before anything is created: the initial
        // and final facts are reported separately, and a display that leaves can still be named.
        initialFacts = describeDisplay();
        Display initialDisplay = getDisplay();
        initialDisplayId = initialDisplay == null ? -1 : initialDisplay.getDisplayId();

        String failure = preconditionFailure(config);
        if (failure != null) {
            ledger.recordFailure("precondition", failure, System.nanoTime());
            Bundle summary = new Bundle();
            summary.putString("status", "precondition_failed");
            summary.putString("precondition", failure);
            summary.putString("config_hash", config.configHash());
            summary.putBundle("display", runFacts());
            CompletableFuture<Bundle> failed = new CompletableFuture<>();
            failed.complete(summary);
            return failed;
        }

        if (!RunConfig.MODE_SF.equals(config.mode())) {
            return startModeRun(config, ledger, submissionStopped);
        }

        SurfaceControl parent = surfaceView.getSurfaceControl();
        Rect surfaceFrame = surfaceView.getHolder().getSurfaceFrame();
        LayerScene created = new LayerScene(config, bank, surfaceFrame.width(),
                surfaceFrame.height());
        // Ownership is registered before create(), so a scene that fails half-way is still cleaned
        // up by the caller's teardown rather than leaked.
        scene.set(created);
        created.create(parent);

        DisplayManager manager = getSystemService(DisplayManager.class);
        if (manager != null) {
            displayManager = manager;
            manager.registerDisplayListener(this, mainHandler);
        }

        CompletableFuture<Bundle> result = new CompletableFuture<>();
        ModeEvidence compositeEvidence = null;
        if (config.isSfComposite()) {
            long rowBudget = (long) config.maxCallbacks() * 4L + 128L;
            compositeEvidence = new ModeEvidence(
                    (int) Math.min(rowBudget, Integer.MAX_VALUE - 16L));
            modeEvidence = compositeEvidence;
        }
        VsyncLoop newLoop = new VsyncLoop(config, created, ledger, getMainExecutor(), result,
                this::runFacts, submissionStopped, compositeEvidence, this::surfaceGeneration);
        loop = newLoop;
        newLoop.start();
        return result;
    }

    /** Starts the Choreographer/View workload for hwui, app or game mode. */
    private CompletableFuture<Bundle> startModeRun(RunConfig config, RunLedger ledger,
            Runnable submissionStopped) {
        DisplayManager manager = getSystemService(DisplayManager.class);
        if (manager != null) {
            displayManager = manager;
            manager.registerDisplayListener(this, mainHandler);
        }
        long rowBudget = (long) config.maxCallbacks() * 4L + 128L;
        int modeRows = (int) Math.min(rowBudget, Integer.MAX_VALUE - 16L);
        modeEvidence = new ModeEvidence(modeRows);
        ModeWorkloadView modeViewForRun = config.isEngineGles() ? null : modeView;
        if (modeViewForRun != null) {
            modeViewForRun.configure(config);
        }
        CompletableFuture<Bundle> result = new CompletableFuture<>();
        ModeRun run = new ModeRun(this, config, ledger, modeEvidence, modeViewForRun, result,
                this::runFacts, submissionStopped);
        modeRun = run;
        run.start();
        return result;
    }

    ModeEvidence modeEvidence() {
        return modeEvidence;
    }

    /**
     * Stops posting and detaches the children; the returned future completes when the detach was
     * acknowledged. Every call returns the same future, so a repeated stop cannot discard a pending
     * one. The future that is stored and returned is a dependent one: its bookkeeping (ownership,
     * acknowledgement, failure) finishes before a reader of it resumes, so no reader can observe a
     * completed teardown whose outcome was not yet recorded.
     */
    CompletableFuture<Void> stopRun(String reason) {
        stopLoop(reason);
        if (!RunConfig.MODE_SF.equals(mode)) {
            return stopModeRun(reason);
        }
        CompletableFuture<Void> pending = teardown;
        if (pending != null) {
            return pending;
        }
        teardownReason = reason;
        LayerScene current = scene.get();
        if (current == null) {
            if (destroyedWithOwnedScene) {
                // The scene was released locally by destruction: an owned scene ended without a
                // detach ever being acknowledged. Reporting this as a completed teardown would let a
                // destroyed activity close a scene the compositor may still be showing, and the
                // campaign could then call that repetition, and the campaign, a success.
                CompletableFuture<Void> released = new CompletableFuture<>();
                released.completeExceptionally(new IllegalStateException(teardownFailure != null
                        ? teardownFailure
                        : "the scene was released by activity destruction and the detach was "
                                + "never acknowledged"));
                teardownFailure = teardownFailure != null ? teardownFailure
                        : "the scene was released by activity destruction and the detach was "
                                + "never acknowledged";
                teardownAcknowledged = false;
                teardown = released;
                return released;
            }
            // Nothing is owned and nothing was lost to destruction, so nothing is outstanding; that
            // is an acknowledged teardown.
            teardownAcknowledged = true;
            return CompletableFuture.completedFuture(null);
        }
        unregisterDisplayListener();
        CompletableFuture<Void> detaching = current.detach(getMainExecutor());
        CompletableFuture<Void> reported = detaching.whenComplete((ignored, error) -> {
            if (error == null) {
                scene.compareAndSet(current, null);
                teardownAcknowledged = true;
                teardownFailure = null;
            } else {
                // The scene stays owned by the activity: an unresolved teardown must stay visible
                // and must not be papered over by releasing what may still be composed.
                teardownAcknowledged = false;
                teardownFailure = String.valueOf(error);
            }
        });
        teardown = reported;
        return reported;
    }

    boolean isRunning() {
        VsyncLoop current = loop;
        if (current != null && current.isRunning()) {
            return true;
        }
        ModeRun modeCurrent = modeRun;
        return modeCurrent != null && modeCurrent.isRunning();
    }

    private CompletableFuture<Void> stopModeRun(String reason) {
        CompletableFuture<Void> pending = modeTeardown;
        if (pending != null) {
            return pending;
        }
        teardownReason = reason;
        if (destroyedWithOwnedScene) {
            CompletableFuture<Void> released = new CompletableFuture<>();
            String failure = teardownFailure != null ? teardownFailure
                    : "mode run was destroyed before its teardown was acknowledged";
            teardownFailure = failure;
            teardownAcknowledged = false;
            released.completeExceptionally(new IllegalStateException(failure));
            modeTeardown = released;
            return released;
        }
        ModeRun run = modeRun;
        if (run == null) {
            teardownAcknowledged = true;
            return CompletableFuture.completedFuture(null);
        }
        unregisterDisplayListener();
        CompletableFuture<Void> stopping = run.stopForTeardown(reason);
        CompletableFuture<Void> reported = stopping.whenComplete((ignored, error) -> {
            if (error == null) {
                teardownAcknowledged = true;
                teardownFailure = null;
            } else {
                teardownAcknowledged = false;
                teardownFailure = String.valueOf(error.getCause() == null ? error
                        : error.getCause());
            }
        });
        modeTeardown = reported;
        return reported;
    }

    private void stopLoop(String reason) {
        VsyncLoop current = loop;
        if (current != null && current.isRunning()) {
            current.stop(reason);
        }
        ModeRun modeCurrent = modeRun;
        if (modeCurrent != null && modeCurrent.isRunning()) {
            modeCurrent.stopFromActivity(reason);
        }
    }

    private void unregisterDisplayListener() {
        DisplayManager manager = displayManager;
        if (manager != null) {
            manager.unregisterDisplayListener(this);
            displayManager = null;
        }
    }

    private String preconditionFailure(RunConfig config) {
        PowerManager power = getSystemService(PowerManager.class);
        if (power == null || !power.isInteractive()) {
            return "display is not interactive; screen-on is a precondition of the run";
        }
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        if (keyguard != null && keyguard.isKeyguardLocked()) {
            return "keyguard is locked; the driver never unlocks the phone, so this run is invalid";
        }
        Display display = getDisplay();
        if (display == null) {
            return "no display attached to the activity";
        }
        if (display.getState() != Display.STATE_ON) {
            return "display state is " + display.getState() + ", not STATE_ON";
        }
        if (config.layerCount() < 1) {
            return "configuration has no layers";
        }
        String required = checkRequired(config, display,
                RunConfig.MODE_SF.equals(config.mode()) || config.isEngineGles());
        if (required != null) {
            return required;
        }
        if (RunConfig.MODE_SF.equals(config.mode())) {
            Rect frame = surfaceView.getHolder().getSurfaceFrame();
            return config.boundsViolation(frame.width(), frame.height());
        }
        if (config.isEngineGles()) {
            SurfaceView view = surfaceView;
            if (view == null) {
                return "the engine SurfaceView is not created";
            }
            if (!view.isAttachedToWindow()
                    || view.getHolder().getSurfaceFrame().width() <= 0
                    || view.getHolder().getSurfaceFrame().height() <= 0) {
                return "the engine SurfaceView is not attached or has not been laid out";
            }
            Surface surface = view.getHolder().getSurface();
            if (surface == null || !surface.isValid()) {
                return "the engine SurfaceView has no valid Surface";
            }
            return null;
        }
        if (modeView == null) {
            return "the mode workload view is not created";
        }
        if (!modeView.isAttachedToWindow() || modeView.getWidth() <= 0 || modeView.getHeight() <= 0) {
            return "the mode workload view is not attached or has not been laid out";
        }
        return null;
    }

    private String checkRequired(RunConfig config, Display display, boolean isSurfaceMode) {
        if (config.requiredDisplayId() != null
                && config.requiredDisplayId() != display.getDisplayId()) {
            return "display " + display.getDisplayId() + " is not the required "
                    + config.requiredDisplayId();
        }
        Display.Mode mode = display.getMode();
        if (config.requiredModeId() != null
                && (mode == null || config.requiredModeId() != mode.getModeId())) {
            return "mode " + (mode == null ? "none" : mode.getModeId())
                    + " is not the required " + config.requiredModeId();
        }
        if (config.requiredRefreshHz() != null
                && Math.abs(display.getRefreshRate() - config.requiredRefreshHz())
                        > config.refreshHzTolerance()) {
            return "refresh " + display.getRefreshRate() + " Hz is not the required "
                    + config.requiredRefreshHz() + " Hz";
        }
        if (config.requiredRotation() != null
                && display.getRotation() != config.requiredRotation()) {
            return "rotation " + display.getRotation() + " is not the required "
                    + config.requiredRotation();
        }
        if (config.requiredBrightness() != null) {
            int brightness = Settings.System.getInt(getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, -1);
            if (brightness != config.requiredBrightness()) {
                return "screen brightness setting " + brightness + " is not the required "
                        + config.requiredBrightness()
                        + " (the setting is checked, not the emitted panel luminance)";
            }
        }
        if (isSurfaceMode) {
            if (!surfaceReady.get()) {
                return "the SurfaceView surface is not ready yet";
            }
            SurfaceControl parent = surfaceView.getSurfaceControl();
            if (parent == null || !parent.isValid()) {
                return "the SurfaceView has no valid SurfaceControl";
            }
        }
        return null;
    }
}
