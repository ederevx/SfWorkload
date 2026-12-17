/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.sfworkload;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
import android.view.View;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Hardware-accelerated View used by the hwui/app/game modes.
 *
 * <p>In hwui mode every frame draws a large, changing display list whose work is controlled by
 * {@code hwui_draw_ops}. In app/game mode the same View consumes the deterministic checksum produced
 * by the owned hint-session worker for the frame and renders a visible pattern derived from it. The
 * draw callback records the actual onDraw interval and the rendered checksum; it never invents a
 * frame or a session.
 */
final class ModeWorkloadView extends View {

    interface DrawListener {
        void onDrawComplete(long sequence, long checksum, long startNs, long endNs);
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint agslPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private static final String AGSL_SOURCE =
            "uniform float uTime;\n"
            + "uniform float uSeed;\n"
            + "uniform float uIterations;\n"
            + "uniform float uWidth;\n"
            + "uniform float uHeight;\n"
            + "uniform float uChecksum;\n"
            + "half4 main(float2 fragCoord) {\n"
            + "  float2 p = float2(fragCoord.x / max(uWidth, 1.0),\n"
            + "                    fragCoord.y / max(uHeight, 1.0)) - 0.5;\n"
            + "  float t = uTime + uSeed * 0.001;\n"
            + "  half3 c = half3(0.0);\n"
            + "  for (int i = 0; i < 64; i++) {\n"
            + "    if (float(i) < uIterations) {\n"
            + "      float fi = float(i) + t;\n"
            + "      float cs = cos(fi * 0.37);\n"
            + "      float sn = sin(fi * 0.37);\n"
            + "      p = float2(p.x * cs - p.y * sn, p.x * sn + p.y * cs)\n"
            + "          + float2(sin(fi * 0.71) * 0.05, cos(fi * 0.53) * 0.05);\n"
            + "      float d = length(p);\n"
            + "      c += half3(half(sin(fi + d * 18.0)),\n"
            + "                 half(cos(fi * 1.3 + d * 15.0)),\n"
            + "                 half(sin(fi * 0.7 + d * 21.0)))\n"
            + "          * half(0.02 / max(d, 0.04));\n"
            + "    }\n"
            + "  }\n"
            + "  c += half3(half(0.05 * sin(uChecksum + t)),\n"
            + "             half(0.04 * cos(uChecksum * 0.7 + t)),\n"
            + "             half(0.03 * sin(t)));\n"
            + "  c = clamp(c, half3(0.0), half3(1.0));\n"
            + "  return half4(c, 1.0);\n"
            + "}\n";

    private String mode = RunConfig.MODE_HWUI;
    private int seed = 1;
    private int drawOps = 600;
    private int shaderIterations = 4;
    private boolean ags;
    private RuntimeShader agslShader;
    private String agslError;
    private volatile int lastDrawTid = -1;
    private volatile long frameSequence = -1L;
    private volatile long frameIndex = -1L;
    private volatile long renderedChecksum = 0L;
    private volatile boolean hasChecksum;
    private volatile DrawListener listener;

    ModeWorkloadView(Context context) {
        super(context);
        setBackgroundColor(Color.BLACK);
        setKeepScreenOn(true);
        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(3.0f);
    }

    void configure(RunConfig config) {
        mode = config.mode();
        seed = config.seed();
        drawOps = config.hwuiDrawOps();
        shaderIterations = config.shaderIterations();
        ags = config.isHwuiAgs();
        agslShader = null;
        agslError = null;
        agslPaint.setShader(null);
        if (ags) {
            try {
                RuntimeShader shader = new RuntimeShader(AGSL_SOURCE);
                agslShader = shader;
                agslPaint.setShader(shader);
            } catch (RuntimeException | LinkageError e) {
                agslError = e.getClass().getSimpleName() + ": " + e.getMessage();
                throw new IllegalStateException("RuntimeShader unavailable: " + agslError, e);
            }
        }
        invalidate();
    }

    String agslError() {
        return agslError;
    }

    static String agslSourceHash() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(AGSL_SOURCE.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16));
                hex.append(Character.forDigit(b & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    void setDrawListener(DrawListener listener) {
        this.listener = listener;
    }

    void setFrame(long sequence, long index, long checksum, boolean hasFrameChecksum) {
        this.frameSequence = sequence;
        this.frameIndex = index;
        this.renderedChecksum = checksum;
        this.hasChecksum = hasFrameChecksum;
    }

    long renderedChecksum() {
        return renderedChecksum;
    }

    int lastDrawTid() {
        return lastDrawTid;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        long startNs = System.nanoTime();
        lastDrawTid = android.os.Process.myTid();
        int width = Math.max(1, getWidth());
        int height = Math.max(1, getHeight());
        if (ags) {
            drawAgsWorkload(canvas, width, height);
        } else if (RunConfig.MODE_HWUI.equals(mode)) {
            drawHwuiWorkload(canvas, width, height);
        } else {
            drawResult(canvas, width, height);
        }
        long endNs = System.nanoTime();
        DrawListener current = listener;
        if (current != null && frameSequence >= 0L) {
            current.onDrawComplete(frameSequence, renderedChecksum, startNs, endNs);
        }
    }

    private void drawHwuiWorkload(Canvas canvas, int width, int height) {
        canvas.drawColor(Color.rgb(18, 22, 30));
        drawHwuiShapes(canvas, width, height, Math.max(1, drawOps));
    }

    private void drawAgsWorkload(Canvas canvas, int width, int height) {
        RuntimeShader shader = agslShader;
        if (shader == null) {
            throw new IllegalStateException("RuntimeShader is not available: " + agslError);
        }
        long frame = frameIndex < 0L ? 0L : frameIndex;
        shader.setFloatUniform("uTime", (float) (frame & 0xffffL) * 0.016f);
        shader.setFloatUniform("uSeed", (float) seed);
        shader.setFloatUniform("uIterations", (float) shaderIterations);
        shader.setFloatUniform("uWidth", (float) width);
        shader.setFloatUniform("uHeight", (float) height);
        shader.setFloatUniform("uChecksum", (float) (renderedChecksum & 0xffffffL));
        canvas.drawColor(Color.BLACK);
        canvas.drawRect(0f, 0f, (float) width, (float) height, agslPaint);
        drawHwuiShapes(canvas, width, height, Math.max(1, drawOps));
    }

    private void drawHwuiShapes(Canvas canvas, int width, int height, int ops) {
        long frame = frameIndex < 0L ? 0L : frameIndex;
        for (int i = 0; i < ops; i++) {
            long state = mix64((long) seed * 0x9E3779B97F4A7C15L
                    ^ (frame * 0xD1B54A32D192ED03L)
                    ^ ((long) i * 0x94D049BB133111EBL));
            int x = (int) Math.floorMod(state, (long) width);
            int y = (int) Math.floorMod(state >>> 17, (long) height);
            int size = 8 + (int) Math.floorMod(state >>> 33, 96L);
            int color = Color.rgb(
                    40 + (int) Math.floorMod(state >>> 5, 216L),
                    40 + (int) Math.floorMod(state >>> 13, 216L),
                    40 + (int) Math.floorMod(state >>> 21, 216L));
            if ((i & 3) == 0) {
                linePaint.setColor(color);
                canvas.drawLine(x, y, Math.min(width, x + size * 4), Math.min(height, y + size),
                        linePaint);
            } else {
                paint.setColor(color);
                paint.setStyle((i & 3) == 1 ? Paint.Style.FILL : Paint.Style.STROKE);
                if ((i & 7) == 1) {
                    canvas.drawRect(x, y, Math.min(width, x + size * 2),
                            Math.min(height, y + size), paint);
                } else {
                    canvas.drawCircle(x, y, size / 2.0f, paint);
                }
            }
        }
    }

    private void drawResult(Canvas canvas, int width, int height) {
        long checksum = renderedChecksum;
        int background = Color.rgb(
                (int) ((checksum >>> 16) & 0x7fL) + 32,
                (int) ((checksum >>> 24) & 0x7fL) + 32,
                (int) ((checksum >>> 32) & 0x7fL) + 32);
        canvas.drawColor(background);
        long frame = frameIndex < 0L ? 0L : frameIndex;
        int shapes = 64;
        for (int i = 0; i < shapes; i++) {
            long state = mix64(checksum ^ ((long) seed << 32) ^ (frame * 0x9E3779B97F4A7C15L)
                    ^ ((long) i * 0xBF58476D1CE4E5B9L));
            int x = (int) Math.floorMod(state, (long) width);
            int y = (int) Math.floorMod(state >>> 17, (long) height);
            int size = 12 + (int) Math.floorMod(state >>> 33, 120L);
            paint.setColor(Color.rgb(
                    (int) ((state >>> 4) & 0xffL),
                    (int) ((state >>> 12) & 0xffL),
                    (int) ((state >>> 20) & 0xffL)));
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(x, y, size / 2.0f, paint);
        }
        // A visible marker whose colour is a direct function of the consumed checksum.
        paint.setColor(Color.rgb((int) (checksum & 0xffL),
                (int) ((checksum >>> 8) & 0xffL), (int) ((checksum >>> 16) & 0xffL)));
        paint.setStyle(Paint.Style.STROKE);
        linePaint.setColor(Color.WHITE);
        canvas.drawRect(width / 8.0f, height / 8.0f, width * 7.0f / 8.0f, height * 7.0f / 8.0f,
                paint);
        linePaint.setStyle(Paint.Style.STROKE);
        canvas.drawLine(width / 8.0f, height / 8.0f, width * 7.0f / 8.0f, height * 7.0f / 8.0f,
                linePaint);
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
