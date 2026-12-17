/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.sfworkload;

import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RecordingCanvas;
import android.graphics.Shader;

/**
 * Deterministic spatially varying content for the SF composition payload.
 *
 * <p>Each layer/buffer pair gets content derived from the run seed, layer, buffer and configured
 * base colour, so the compositor samples real textured pixels rather than a flat colour. The
 * pattern is prepared once before measurement and reused through the buffer bank.
 */
final class ScenePattern {

    private ScenePattern() {
    }

    static void record(RecordingCanvas canvas, int width, int height, int layer, int bufferIndex,
            long seed, int baseColor) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        int baseR = (baseColor >>> 16) & 0xff;
        int baseG = (baseColor >>> 8) & 0xff;
        int baseB = baseColor & 0xff;
        int dark = Color.rgb(baseR / 4, baseG / 4, baseB / 4);
        int light = Color.rgb(Math.min(255, baseR + 80), Math.min(255, baseG + 80),
                Math.min(255, baseB + 80));
        paint.setShader(new LinearGradient(0f, 0f, width, height,
                new int[] {light, baseColor, dark, baseColor}, new float[] {0f, 0.35f, 0.7f, 1f},
                Shader.TileMode.CLAMP));
        canvas.drawRect(0f, 0f, width, height, paint);

        long state = mix64(seed ^ ((long) layer * 0xD1B54A32D192ED03L)
                ^ ((long) bufferIndex * 0x94D049BB133111EBL));
        paint.setShader(null);
        int stripes = 12 + (int) Math.floorMod(state, 12L);
        int bandWidth = Math.max(1, width / stripes);
        for (int i = 0; i < stripes; i++) {
            state = mix64(state + i * 0x9E3779B97F4A7C15L);
            int alpha = 28 + (int) Math.floorMod(state >>> 7, 100L);
            int color = Color.argb(alpha,
                    (int) Math.floorMod(state >>> 15, 256L),
                    (int) Math.floorMod(state >>> 23, 256L),
                    (int) Math.floorMod(state >>> 31, 256L));
            paint.setColor(color);
            paint.setStyle((i & 1) == 0 ? Paint.Style.FILL : Paint.Style.STROKE);
            paint.setStrokeWidth(3f + (int) Math.floorMod(state >>> 43, 9L));
            canvas.drawRect(i * bandWidth, 0f, (i + 1) * bandWidth, height, paint);
        }
        for (int i = 0; i < 48; i++) {
            state = mix64(state ^ ((long) i * 0xBF58476D1CE4E5B9L));
            int x = (int) Math.floorMod(state >>> 5, (long) width);
            int y = (int) Math.floorMod(state >>> 19, (long) height);
            int size = 8 + (int) Math.floorMod(state >>> 33, (long) Math.max(8, width / 5));
            int color = Color.argb(60 + (int) Math.floorMod(state >>> 29, 140L),
                    (int) Math.floorMod(state >>> 13, 256L),
                    (int) Math.floorMod(state >>> 21, 256L),
                    (int) Math.floorMod(state >>> 37, 256L));
            paint.setColor(color);
            paint.setStyle((i & 3) == 0 ? Paint.Style.STROKE : Paint.Style.FILL);
            if ((i & 3) == 1) {
                canvas.drawRect(x, y, Math.min(width, x + size * 2),
                        Math.min(height, y + size), paint);
            } else {
                canvas.drawCircle(x, y, size / 2f, paint);
            }
        }
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(Color.argb(160, 255, 255, 255));
        paint.setStrokeWidth(4f);
        canvas.drawRect(8f, 8f, width - 8f, height - 8f, paint);
    }

    private static long mix64(long value) {
        value ^= value >>> 30;
        value *= 0xBF58476D1CE4E5B9L;
        value ^= value >>> 27;
        value *= 0x94D049BB133111EBL;
        value ^= value >>> 31;
        return value;
    }
}
