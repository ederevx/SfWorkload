/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.sfworkload;

import android.graphics.ColorSpace;
import android.graphics.HardwareBufferRenderer;
import android.graphics.RecordingCanvas;
import android.graphics.RenderNode;
import android.hardware.HardwareBuffer;
import android.hardware.SyncFence;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Owns every hardware buffer of a run: each layer owns its own buffers, and each buffer is rendered
 * once here, before warm-up, and is immutable for the rest of the run.
 *
 * <p>A buffer is only handed to a scene after its render request reported success and its fence
 * signalled, so composition never consumes a partially written image.
 */
final class BufferBank implements AutoCloseable {

    /**
     * Usage the workload renders into and the compositor samples from. All three are required:
     * GPU colour output to render, GPU sampled image so the compositor may sample it, and composer
     * overlay because the layer is used as an overlay.
     */
    private static final long USAGE = HardwareBuffer.USAGE_GPU_COLOR_OUTPUT
            | HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
            | HardwareBuffer.USAGE_COMPOSER_OVERLAY;

    /** One image per buffer: HardwareBuffer.create's layer count. */
    private static final int IMAGE_LAYERS = 1;

    private final RunConfig config;
    private final HardwareBuffer[][] buffers;
    private final HardwareBufferRenderer[][] renderers;
    private final RenderNode[][] nodes;

    private boolean prepared;
    private boolean closed;

    BufferBank(RunConfig config) {
        this.config = config;
        int layerCount = config.layerCount();
        int buffersPerLayer = config.buffersPerLayer();
        this.buffers = new HardwareBuffer[layerCount][buffersPerLayer];
        this.renderers = new HardwareBufferRenderer[layerCount][buffersPerLayer];
        this.nodes = new RenderNode[layerCount][buffersPerLayer];
    }

    /** Asks the preparer whether the campaign was cancelled while buffers were being prepared. */
    interface Cancellation {
        boolean cancelled();
    }

    /**
     * Allocates and renders every buffer off the caller's looper, then waits for each render fence,
     * all inside one absolute allowance.
     *
     * <p>The whole bank shares a single monotonic deadline: a fresh full timeout for every buffer
     * would let a many-buffer configuration spend a multiple of the declared preparation allowance,
     * whose single occurrence is what {@code campaign_budget_ms} accounts for. The deadline is
     * checked immediately before each allocation and immediately before each render is submitted,
     * each wait is bounded by the remaining allowance, and a cancelled campaign stops preparing
     * further buffers at the next check.
     *
     * <p>Neither {@code HardwareBuffer.create} nor the render callback is interruptible: a native
     * allocation that blocks is waited for and then reported, never described as cancellable.
     */
    void prepare(Executor renderExecutor, long deadlineNanos, Cancellation cancellation)
            throws InterruptedException, ExecutionException, TimeoutException, PreparationAborted {
        if (prepared) {
            throw new IllegalStateException("buffers are already prepared");
        }
        int layerCount = config.layerCount();
        int buffersPerLayer = config.buffersPerLayer();
        try {
            for (int layer = 0; layer < layerCount; layer++) {
                for (int index = 0; index < buffersPerLayer; index++) {
                    prepareOne(layer, index, renderExecutor, deadlineNanos, cancellation);
                }
            }
        } catch (InterruptedException | ExecutionException | TimeoutException
                | PreparationAborted | RuntimeException e) {
            close();
            throw e;
        }
        prepared = true;
    }

    /**
     * One buffer, from allocation to a signalled render fence. Both decisions the caller cares about
     * are taken inside this method and immediately before the step they guard: a cancellation or a
     * spent allowance is noticed before a native allocation starts and again before a render is
     * submitted, never only between buffers.
     */
    private void prepareOne(int layer, int index, Executor renderExecutor, long deadlineNanos,
            Cancellation cancellation)
            throws InterruptedException, ExecutionException, TimeoutException, PreparationAborted {
        int width = config.widthPx();
        int height = config.heightPx();
        if (!HardwareBuffer.isSupported(width, height, HardwareBuffer.RGBA_8888, IMAGE_LAYERS,
                USAGE)) {
            throw new IllegalStateException("HardwareBuffer.isSupported refused "
                    + width + "x" + height + " RGBA_8888 usage=0x" + Long.toHexString(USAGE));
        }

        // Both checks happen immediately before the allocation: this cannot stop a native call that
        // blocks, but it does keep the campaign from starting work it has already been told to drop
        // and from waiting for it past the allowance it accounted for.
        checkCancelled(cancellation, "allocation of layer " + layer + " buffer " + index);
        remainingMs(deadlineNanos, "allocation of layer " + layer + " buffer " + index);
        HardwareBuffer buffer = HardwareBuffer.create(width, height, HardwareBuffer.RGBA_8888,
                IMAGE_LAYERS, USAGE);
        // Ownership is registered before anything can fail, so close() releases exactly the
        // objects that exist, including a partially prepared layer (nothing here is transactional).
        buffers[layer][index] = buffer;

        RenderNode node = new RenderNode(
                "org.lineageos.sfworkload/buffer/l" + layer + "/b" + index);
        // Node bounds are not implied by the viewport: clipping is on by default, so a completed
        // render fence of an unpositioned node would still prove nothing about the declared fill.
        node.setPosition(0, 0, width, height);
        RecordingCanvas canvas = node.beginRecording(width, height);
        if (config.isSfComposite()) {
            ScenePattern.record(canvas, width, height, layer, index, config.seed(),
                    config.color(layer, index));
        } else {
            canvas.drawColor(config.color(layer, index));
        }
        node.endRecording();
        nodes[layer][index] = node;

        HardwareBufferRenderer renderer = new HardwareBufferRenderer(buffer);
        renderers[layer][index] = renderer;
        renderer.setContentRoot(node);

        CompletableFuture<Void> drawn = new CompletableFuture<>();
        HardwareBufferRenderer.RenderRequest request = renderer.obtainRenderRequest();
        // The buffers are authored and consumed as sRGB; the layer carries the same dataspace.
        request.setColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
        // The same two checks immediately before the render is submitted: this is the last point at
        // which the campaign can still avoid starting a render it no longer wants.
        checkCancelled(cancellation, "render of layer " + layer + " buffer " + index);
        remainingMs(deadlineNanos, "render of layer " + layer + " buffer " + index);
        request.draw(renderExecutor, result -> completeRender(result, drawn, deadlineNanos));
        // A failure here propagates; prepare() closes the bank, which releases the registered
        // buffer, renderer and node of this and every earlier slot.
        drawn.get(remainingMs(deadlineNanos, "render of layer " + layer + " buffer " + index),
                TimeUnit.MILLISECONDS);
    }

    /** Throws when the campaign was cancelled, naming the step that was not started. */
    private static void checkCancelled(Cancellation cancellation, String step)
            throws PreparationAborted {
        if (cancellation.cancelled()) {
            throw new PreparationAborted("preparation was cancelled before the " + step);
        }
    }

    /**
     * Milliseconds left of the bank's allowance, or {@link PreparationAborted} when it is spent. A
     * non-positive remainder is never turned into an unbounded wait.
     */
    private long remainingMs(long deadlineNanos, String waitingFor) throws PreparationAborted {
        long remaining = (deadlineNanos - System.nanoTime()) / 1000000L;
        if (remaining <= 0L) {
            throw new PreparationAborted("the preparation allowance of "
                    + config.prepareTimeoutMs() + " ms was spent before the " + waitingFor);
        }
        return remaining;
    }

    private void completeRender(HardwareBufferRenderer.RenderResult result,
            CompletableFuture<Void> drawn, long deadlineNanos) {
        final int status = result.getStatus();
        SyncFence fence = result.getFence();
        boolean signalled;
        try {
            // SyncFence.await(Duration) reports "signalled" as its return value and throws no
            // checked exception, so a runtime failure is the only non-boolean outcome here.
            long remaining = (deadlineNanos - System.nanoTime()) / 1000000L;
            if (remaining <= 0L) {
                drawn.completeExceptionally(new PreparationAborted(
                        "the preparation allowance of " + config.prepareTimeoutMs()
                                + " ms was spent before the render fence was observed"));
                return;
            }
            signalled = fence.await(Duration.ofMillis(remaining));
        } catch (RuntimeException e) {
            drawn.completeExceptionally(e);
            return;
        } finally {
            closeQuietly(fence);
        }
        if (status != HardwareBufferRenderer.RenderResult.SUCCESS) {
            drawn.completeExceptionally(
                    new IllegalStateException("render request failed, status=" + status));
        } else if (!signalled) {
            drawn.completeExceptionally(
                    new IllegalStateException("render fence did not signal within the remaining "
                            + "part of the " + config.prepareTimeoutMs()
                            + " ms preparation allowance"));
        } else {
            drawn.complete(null);
        }
    }

    /** Buffer to compose for one layer at one frame; the content never changes afterwards. */
    HardwareBuffer buffer(long frameIndex, int layerIndex) {
        if (!prepared) {
            throw new IllegalStateException("buffers are not prepared");
        }
        HardwareBuffer[] perLayer = buffers[layerIndex];
        int index = (int) Math.floorMod(frameIndex, (long) perLayer.length);
        return perLayer[index];
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (HardwareBufferRenderer[] perLayer : renderers) {
            for (HardwareBufferRenderer renderer : perLayer) {
                if (renderer != null) {
                    renderer.close();
                }
            }
        }
        for (HardwareBuffer[] perLayer : buffers) {
            for (HardwareBuffer buffer : perLayer) {
                if (buffer != null) {
                    buffer.close();
                }
            }
        }
    }

    /** The bank's single preparation allowance was spent, or the campaign was cancelled. */
    static final class PreparationAborted extends Exception {
        private static final long serialVersionUID = 1L;

        PreparationAborted(String message) {
            super(message);
        }
    }

    private static void closeQuietly(SyncFence fence) {
        try {
            fence.close();
        } catch (Exception ignored) {
            // The fence is only owned for the duration of the observation.
        }
    }
}
