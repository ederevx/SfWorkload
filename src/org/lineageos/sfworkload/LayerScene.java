/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.sfworkload;

import android.graphics.PixelFormat;
import android.hardware.DataSpace;
import android.view.SurfaceControl;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * The child layers of one repetition and the transactions that drive them.
 *
 * <p>The scene only ever owns the children it created; the parent belongs to the {@link
 * android.view.SurfaceView} and is never mutated or released here. Ownership is tracked per child,
 * so a scene whose construction failed half-way still cleans up everything that exists.
 *
 * <p>Frame timing is submitted through the single public call {@link
 * SurfaceControl.Transaction#setFrameTimeline(long)}. That call is gated by the build-time flag
 * {@code com.android.window.flags.sdk_desired_present_time}: when the flag is off it logs and
 * returns without installing a token (this tree: frameworks/base/core/java/android/view/
 * SurfaceControl.java, the gate at the head of setFrameTimeline), so neither a returned call nor a
 * returned {@code apply()} proves a token was installed. There is deliberately no fallback here.
 *
 * <p>Teardown is acknowledged by the transaction commit, not by the returned {@code apply()}: a
 * returned call only means the transaction was handed over, and a commit proves the children left
 * the hierarchy — it says nothing about presentation.
 */
final class LayerScene implements AutoCloseable {

    private final RunConfig config;
    private final BufferBank bank;
    private final int displayWidth;
    private final int displayHeight;
    private final SurfaceControl[] layers;

    private boolean created;
    private boolean released;
    private CompletableFuture<Void> detach;

    LayerScene(RunConfig config, BufferBank bank, int displayWidth, int displayHeight) {
        this.config = config;
        this.bank = bank;
        this.displayWidth = displayWidth;
        this.displayHeight = displayHeight;
        this.layers = new SurfaceControl[config.layerCount()];
    }

    /** Builds the children under {@code parent} and presents the first frame of the run. */
    void create(SurfaceControl parent) {
        if (created) {
            throw new IllegalStateException("scene is already created");
        }
        if (parent == null || !parent.isValid()) {
            throw new IllegalStateException("parent SurfaceControl is not valid");
        }
        SurfaceControl.Transaction transaction = new SurfaceControl.Transaction();
        try {
            for (int layer = 0; layer < config.layerCount(); layer++) {
                // Each child is registered as soon as it exists, so a later failure in this loop
                // still releases the children built before it.
                SurfaceControl child = new SurfaceControl.Builder()
                        .setName(layerName(layer))
                        .setParent(parent)
                        .setBufferSize(config.widthPx(), config.heightPx())
                        .setFormat(PixelFormat.RGBA_8888)
                        .setOpaque(config.opaque())
                        .build();
                layers[layer] = child;
                transaction.setLayer(child, config.zOrder()[layer]);
                transaction.setVisibility(child, true);
                transaction.setDataSpace(child, DataSpace.DATASPACE_SRGB);
                transaction.setAlpha(child, config.alpha());
                transaction.setPosition(child, config.positionX(0L, layer),
                        config.positionY(0L, layer));
                transaction.setBuffer(child, bank.buffer(0L, layer));
            }
            if (config.isSfComposite()) {
                applyCompositeFrame(transaction, 0L, displayWidth, displayHeight);
            }
            transaction.apply();
        } finally {
            transaction.close();
        }
        created = true;
    }

    /**
     * Builds the transaction for one callback: every child's position and buffer, then the frame
     * timeline token. The caller adds its commit listener, applies once and closes it.
     */
    SurfaceControl.Transaction transaction(long frameIndex, long vsyncId) {
        if (!created) {
            throw new IllegalStateException("scene is not created");
        }
        SurfaceControl.Transaction transaction = new SurfaceControl.Transaction();
        try {
            if (config.isSfComposite()) {
                applyCompositeFrame(transaction, frameIndex, displayWidth, displayHeight);
            } else {
                for (int layer = 0; layer < layers.length; layer++) {
                    transaction.setPosition(layers[layer], config.positionX(frameIndex, layer),
                            config.positionY(frameIndex, layer));
                    transaction.setBuffer(layers[layer], bank.buffer(frameIndex, layer));
                }
            }
            transaction.setFrameTimeline(vsyncId);
        } catch (RuntimeException e) {
            transaction.close();
            throw e;
        }
        return transaction;
    }

    /**
     * Applies the sf_composite geometry: coverage-scaled layers, bounded deterministic movement,
     * alpha, and alternating prepared buffers. Display dimensions are those resolved at run start.
     */
    void applyCompositeFrame(SurfaceControl.Transaction transaction, long sequence,
            int displayWidth, int displayHeight) {
        if (displayWidth <= 0 || displayHeight <= 0) {
            throw new IllegalStateException("composite display size is invalid: "
                    + displayWidth + "x" + displayHeight);
        }
        float coverage = config.coveragePermille() / 1000f;
        float scaleX = (float) displayWidth * coverage / config.widthPx();
        float scaleY = (float) displayHeight * coverage / config.heightPx();
        float destinationWidth = config.widthPx() * scaleX;
        float destinationHeight = config.heightPx() * scaleY;
        float spanX = Math.max(0f, displayWidth - destinationWidth);
        float spanY = Math.max(0f, displayHeight - destinationHeight);
        for (int layer = 0; layer < layers.length; layer++) {
            transaction.setScale(layers[layer], scaleX, scaleY);
            transaction.setAlpha(layers[layer], config.alpha());
            float x = 0f;
            float y = 0f;
            if (config.animateTransform()) {
                int phaseX = (int) Math.floorMod(sequence + (long) layer * 7L, 64L);
                int phaseY = (int) Math.floorMod(sequence * 3L + (long) layer * 11L, 64L);
                x = spanX * phaseX / 63f;
                y = spanY * phaseY / 63f;
            }
            transaction.setPosition(layers[layer], x, y);
            long bufferFrame = config.animateTransform() ? sequence : 0L;
            transaction.setBuffer(layers[layer], bank.buffer(bufferFrame, layer));
        }
    }

    /**
     * Detaches the children and completes when the detach was committed. The same future is
     * returned by every call, so a repeated stop cannot lose a pending teardown; on failure the
     * scene keeps ownership and nothing is released implicitly.
     */
    CompletableFuture<Void> detach(Executor executor) {
        if (detach != null) {
            return detach;
        }
        CompletableFuture<Void> pending = new CompletableFuture<>();
        detach = pending;
        executor.execute(() -> {
            SurfaceControl[] children = layers.clone();
            boolean any = false;
            for (SurfaceControl child : children) {
                if (child != null) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                created = false;
                pending.complete(null);
                return;
            }
            SurfaceControl.Transaction transaction = new SurfaceControl.Transaction();
            try {
                transaction.addTransactionCommittedListener(executor, () -> {
                    try {
                        releaseLayers();
                        created = false;
                        pending.complete(null);
                    } catch (RuntimeException e) {
                        pending.completeExceptionally(e);
                    }
                });
                for (SurfaceControl child : children) {
                    if (child != null) {
                        transaction.reparent(child, null);
                    }
                }
                transaction.apply();
            } catch (RuntimeException e) {
                pending.completeExceptionally(e);
            } finally {
                transaction.close();
            }
        });
        return pending;
    }

    boolean isCreated() {
        return created;
    }

    String layerName(int layerIndex) {
        return "org.lineageos.sfworkload/" + config.nameRunId() + "/r" + config.repetition()
                + "/l" + layerIndex;
    }

    @Override
    public void close() {
        releaseLayers();
        created = false;
    }

    private void releaseLayers() {
        if (released) {
            return;
        }
        released = true;
        for (SurfaceControl child : layers) {
            if (child != null) {
                child.release();
            }
        }
    }
}
