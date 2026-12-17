/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Deterministic procedural material textures for the forest_gles3 payload: bark, ground and
 * foliage, each with a manually filtered RGBA8 mip chain. Uses only java.nio and StrictMath so it
 * can be smoke-tested on the host; no Android types or static mutable state.
 */
final class ForestTextures {

    static final class Texture {
        final int width;
        final int height;
        final ByteBuffer[] levels;

        Texture(int width, int height, ByteBuffer[] levels) {
            this.width = width;
            this.height = height;
            this.levels = levels;
        }
    }

    static final float LEAF_CUTOFF = 0.48f;
    private static final int LEAF_CELLS = 10;

    private ForestTextures() {
    }

    static Texture bark(int seed) {
        int width = 128;
        int height = 256;
        ByteBuffer base = rgba(width, height);
        for (int y = 0; y < height; y++) {
            double v = (y + 0.5) / height;
            for (int x = 0; x < width; x++) {
                double u = (x + 0.5) / width;
                double warp = 0.045 * (noise(seed ^ 0x1B4B, u, v, 5, 4) - 0.5);
                double ridges = noise(seed ^ 0x2B7A, u + warp, v, 30, 5);
                double grain = noise(seed ^ 0x3B9C, u + warp, v, 72, 18);
                double broad = noise(seed ^ 0x4B1D, u, v, 9, 3);
                double groove = smoothstep(0.58, 0.84, ridges);
                double ridge = clamp(0.25 + 0.55 * ridges + 0.25 * broad);
                double occlusion = 1.0 - 0.32 * groove;
                putByte(base, clamp(ridge), clamp(groove), clamp(grain), clamp(occlusion));
            }
        }
        base.position(0);
        return new Texture(width, height,
                mipmaps(width, height, base, false, false, LEAF_CUTOFF));
    }

    static Texture ground(int seed) {
        int width = 256;
        int height = 256;
        ByteBuffer base = rgba(width, height);
        for (int y = 0; y < height; y++) {
            double v = (y + 0.5) / height;
            for (int x = 0; x < width; x++) {
                double u = (x + 0.5) / width;
                double broad = noise(seed ^ 0x5111, u, v, 5, 5);
                double middle = noise(seed ^ 0x6222, u, v, 18, 18);
                double small = noise(seed ^ 0x7333, u, v, 48, 48);
                double fine = noise(seed ^ 0x8444, u, v, 96, 96);
                double vegetation = clamp(0.55 * broad + 0.45 * middle);
                double stones = Math.max(0.0, small - 0.65) * 0.6;
                double soil = clamp(0.30 + 0.30 * (middle - 0.5)
                        + 0.20 * (small - 0.5) + 0.15 * (fine - 0.5) + stones);
                double occlusion = 0.78 + 0.22 * clamp(0.5 * middle + 0.5 * small);
                putByte(base, vegetation, soil, fine, occlusion);
            }
        }
        base.position(0);
        return new Texture(width, height,
                mipmaps(width, height, base, false, false, LEAF_CUTOFF));
    }

    static Texture foliage(int seed) {
        int width = 128;
        int height = 128;
        ByteBuffer base = rgba(width, height);
        for (int y = 0; y < height; y++) {
            double v = (y + 0.5) / height;
            for (int x = 0; x < width; x++) {
                double u = (x + 0.5) / width;
                int cellX = (int) StrictMath.floor(u * LEAF_CELLS);
                int cellY = (int) StrictMath.floor(v * LEAF_CELLS);
                double bestAlpha = 0.0;
                double red = 0.12;
                double green = 0.23;
                double blue = 0.06;
                for (int dj = -1; dj <= 1; dj++) {
                    for (int di = -1; di <= 1; di++) {
                        int ix = cellX + di;
                        int iy = cellY + dj;
                        long h = leafHash(seed, Math.floorMod(ix, LEAF_CELLS),
                                Math.floorMod(iy, LEAF_CELLS));
                        long h2 = ForestMesh.mix64(h ^ 0x9E3779B97F4A7C15L);
                        double centerU = (ix + 0.15 + 0.70 * unit(h))
                                / LEAF_CELLS;
                        double centerV = (iy + 0.15 + 0.70 * unit(h2))
                                / LEAF_CELLS;
                        double angle = 6.283185307179586 * unit(ForestMesh.mix64(
                                h2 ^ 0xD1B54A32D192ED03L));
                        double du = u - centerU;
                        double dv = v - centerV;
                        double cos = StrictMath.cos(angle);
                        double sin = StrictMath.sin(angle);
                        double lx = du * cos + dv * sin;
                        double ly = -du * sin + dv * cos;
                        double halfLength = (6.5 + 5.0 * unit(ForestMesh.mix64(
                                h ^ 0x94D049BB133111EBL))) / width;
                        double halfWidth = (3.5 + 2.5 * unit(ForestMesh.mix64(
                                h2 ^ 0xBF58476D1CE4E5B9L))) / width;
                        double s = lx / halfLength;
                        if (Math.abs(s) >= 1.0) {
                            continue;
                        }
                        double envelope = 1.0 - StrictMath.pow(Math.abs(s), 1.5);
                        double widthHere = halfWidth * envelope;
                        double aa = 0.75 / width;
                        double alpha = smoothstep(-aa, aa, widthHere - Math.abs(ly));
                        if (alpha > bestAlpha) {
                            long tint = ForestMesh.mix64(h2 ^ 0x2545F4914F6CDD1DL);
                            double hue = unit(tint);
                            double vein = 1.0 - smoothstep(0.0, 0.22 * halfWidth + 1e-6,
                                    Math.abs(ly));
                            red = (0.055 + 0.075 * unit(ForestMesh.mix64(
                                    tint ^ 0xA5A5A5A5A5A5A5A5L))) * (0.85 + 0.30 * hue)
                                    * (1.0 - 0.18 * vein);
                            green = (0.150 + 0.140 * unit(ForestMesh.mix64(
                                    tint ^ 0x5A5A5A5A5A5A5A5AL))) * (1.0 - 0.18 * vein);
                            blue = (0.030 + 0.035 * unit(ForestMesh.mix64(
                                    tint ^ 0x3C3C3C3C3C3C3C3CL))) * (1.0 - 0.18 * vein);
                            bestAlpha = alpha;
                        }
                    }
                }
                putByte(base, clamp(red), clamp(green), clamp(blue), clamp(bestAlpha));
            }
        }
        base.position(0);
        return new Texture(width, height,
                mipmaps(width, height, base, true, true, LEAF_CUTOFF));
    }

    private static long leafHash(int seed, int cellX, int cellY) {
        return ForestMesh.mix64(((long) seed << 32)
                ^ ((long) cellX * 0x9E3779B97F4A7C15L)
                ^ ((long) cellY * 0xD1B54A32D192ED03L) ^ 0x6C8E9CF570932BD5L);
    }

    private static double unit(long value) {
        return ((value >>> 40) & 0xffffffL) / 16777216.0;
    }

    private static ByteBuffer rgba(int width, int height) {
        return ByteBuffer.allocateDirect(width * height * 4)
                .order(ByteOrder.nativeOrder());
    }

    private static void putByte(ByteBuffer buffer, double r, double g, double b, double a) {
        buffer.put((byte) Math.round(clamp(r) * 255.0));
        buffer.put((byte) Math.round(clamp(g) * 255.0));
        buffer.put((byte) Math.round(clamp(b) * 255.0));
        buffer.put((byte) Math.round(clamp(a) * 255.0));
    }

    private static double noise(int seed, double u, double v, int cellsX, int cellsY) {
        double x = u * cellsX;
        double y = v * cellsY;
        int x0 = (int) StrictMath.floor(x);
        int y0 = (int) StrictMath.floor(y);
        double fx = x - x0;
        double fy = y - y0;
        double sx = fx * fx * (3.0 - 2.0 * fx);
        double sy = fy * fy * (3.0 - 2.0 * fy);
        int ax = Math.floorMod(x0, cellsX);
        int ay = Math.floorMod(y0, cellsY);
        int bx = Math.floorMod(x0 + 1, cellsX);
        int by = Math.floorMod(y0 + 1, cellsY);
        double a = lattice(seed, ax, ay);
        double b = lattice(seed, bx, ay);
        double c = lattice(seed, ax, by);
        double d = lattice(seed, bx, by);
        double top = a + (b - a) * sx;
        double bottom = c + (d - c) * sx;
        return top + (bottom - top) * sy;
    }

    private static double lattice(int seed, int x, int y) {
        long h = ForestMesh.mix64(((long) seed << 32)
                ^ ((long) x * 0x9E3779B97F4A7C15L)
                ^ ((long) y * 0xD1B54A32D192ED03L) ^ 0xA5A5A5A5A5A5A5A5L);
        return unit(h);
    }

    private static ByteBuffer[] mipmaps(int width, int height, ByteBuffer base,
            boolean alphaWeighted, boolean preserveCoverage, double cutoff) {
        int levels = 1;
        int w = width;
        int h = height;
        while (w > 1 || h > 1) {
            w = Math.max(1, w / 2);
            h = Math.max(1, h / 2);
            levels++;
        }
        ByteBuffer[] out = new ByteBuffer[levels];
        out[0] = base;
        float[] raw = toFloatRgba(base, width, height);
        double targetCoverage = preserveCoverage ? coverage(raw, cutoff) : 0.0;
        int prevW = width;
        int prevH = height;
        for (int level = 1; level < levels; level++) {
            int nextW = Math.max(1, prevW / 2);
            int nextH = Math.max(1, prevH / 2);
            float[] next = new float[nextW * nextH * 4];
            for (int y = 0; y < nextH; y++) {
                for (int x = 0; x < nextW; x++) {
                    int x0 = Math.min(prevW - 1, x * 2);
                    int y0 = Math.min(prevH - 1, y * 2);
                    int x1 = Math.min(prevW - 1, x * 2 + 1);
                    int y1 = Math.min(prevH - 1, y * 2 + 1);
                    averageBlock(raw, prevW, x0, y0, x1, y1, alphaWeighted,
                            next, (y * nextW + x) * 4);
                }
            }
            ByteBuffer levelBuffer = rgba(nextW, nextH);
            double alphaScale = 1.0;
            if (preserveCoverage && nextW >= 4 && nextH >= 4) {
                alphaScale = coverageMultiplier(next, cutoff, targetCoverage);
            }
            for (int i = 0; i < nextW * nextH; i++) {
                int o = i * 4;
                double alpha = next[o + 3];
                if (preserveCoverage) {
                    if (nextW >= 4 && nextH >= 4) {
                        alpha *= alphaScale;
                    } else {
                        alpha = Math.max(alpha, targetCoverage);
                    }
                }
                putByte(levelBuffer, clamp(next[o]), clamp(next[o + 1]),
                        clamp(next[o + 2]), clamp(alpha));
            }
            levelBuffer.position(0);
            out[level] = levelBuffer;
            raw = next;
            prevW = nextW;
            prevH = nextH;
        }
        return out;
    }

    private static void averageBlock(float[] raw, int width, int x0, int y0, int x1, int y1,
            boolean alphaWeighted, float[] out, int outOffset) {
        int[] xs = {x0, x1};
        int[] ys = {y0, y1};
        double r = 0.0;
        double g = 0.0;
        double b = 0.0;
        double a = 0.0;
        double weight = 0.0;
        double sr = 0.0;
        double sg = 0.0;
        double sb = 0.0;
        for (int yi = 0; yi < 2; yi++) {
            for (int xi = 0; xi < 2; xi++) {
                int o = (ys[yi] * width + xs[xi]) * 4;
                double alpha = raw[o + 3];
                r += raw[o] * alpha;
                g += raw[o + 1] * alpha;
                b += raw[o + 2] * alpha;
                a += alpha;
                sr += raw[o];
                sg += raw[o + 1];
                sb += raw[o + 2];
                weight += alphaWeighted ? alpha : 1.0;
            }
        }
        if (alphaWeighted && weight > 1e-6) {
            out[outOffset] = (float) (r / weight);
            out[outOffset + 1] = (float) (g / weight);
            out[outOffset + 2] = (float) (b / weight);
        } else {
            out[outOffset] = (float) (sr * 0.25);
            out[outOffset + 1] = (float) (sg * 0.25);
            out[outOffset + 2] = (float) (sb * 0.25);
        }
        out[outOffset + 3] = (float) (a * 0.25);
    }

    private static double coverageMultiplier(float[] rgba, double cutoff,
            double targetCoverage) {
        // Single-pixel coverage decision is binary; search the global multiplier that best
        // preserves the base coverage fraction.
        double lo = 0.25;
        double hi = 4.0;
        for (int i = 0; i < 8; i++) {
            double mid = 0.5 * (lo + hi);
            double coverageHere = coverageScaled(rgba, cutoff / mid);
            if (coverageHere < targetCoverage) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return 0.5 * (lo + hi);
    }

    private static double coverageScaled(float[] rgba, double threshold) {
        int count = 0;
        int pixels = rgba.length / 4;
        for (int i = 0; i < pixels; i++) {
            if (rgba[i * 4 + 3] >= threshold) {
                count++;
            }
        }
        return (double) count / pixels;
    }

    private static double coverage(float[] rgba, double cutoff) {
        int count = 0;
        int pixels = rgba.length / 4;
        for (int i = 0; i < pixels; i++) {
            if (rgba[i * 4 + 3] >= cutoff) {
                count++;
            }
        }
        return (double) count / pixels;
    }

    private static float[] toFloatRgba(ByteBuffer base, int width, int height) {
        float[] out = new float[width * height * 4];
        ByteBuffer copy = base.duplicate();
        copy.position(0);
        for (int i = 0; i < out.length; i++) {
            out[i] = (copy.get() & 0xff) / 255f;
        }
        return out;
    }

    private static double smoothstep(double edge0, double edge1, double x) {
        if (edge0 == edge1) {
            return x < edge0 ? 0.0 : 1.0;
        }
        double t = clamp((x - edge0) / (edge1 - edge0));
        return t * t * (3.0 - 2.0 * t);
    }

    private static double clamp(double value) {
        return value < 0.0 ? 0.0 : (value > 1.0 ? 1.0 : value);
    }
}
