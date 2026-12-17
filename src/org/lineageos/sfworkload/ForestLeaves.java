/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import java.util.function.BooleanSupplier;

/**
 * Deterministic falling-leaf simulation for the leaf-enabled forest_gles3 payload. Uses only
 * primitive arrays and StrictMath so it can be smoke-tested on the host. Each particle owns its
 * seeded state and a contiguous worker partition, so packed output is identical regardless of
 * worker partition count or execution order.
 */
final class ForestLeaves {

    static final int INSTANCE_FLOATS = 8;
    static final int SIMULATION_HZ = 60;

    private static final float TWO_PI = 6.2831853f;
    private static final float CANOPY_RADIUS_RATIO = 0.34f;
    private static final float CANOPY_Y_RATIO = 0.85f;
    private static final int LEAF_BLOCK_SIZE = 256;

    private final int count;
    private final int substeps;
    private final int seed;
    private final ForestMesh mesh;
    private final int treeCount;
    private final float dt;
    private final float terrainCell;
    private final int terrainSide;
    private final float[] heights;
    private final float[] treeData;

    private final float[] x;
    private final float[] y;
    private final float[] z;
    private final float[] vx;
    private final float[] vy;
    private final float[] vz;
    private final float[] angle;
    private final float[] spin;
    private final float[] phase;
    private final float[] size;
    private final int[] generation;
    private final float[] instanceData;

    ForestLeaves(int count, int substeps, int seed, ForestMesh mesh, int treeCount) {
        if (count <= 0) {
            throw new IllegalArgumentException("leaf count must be positive: " + count);
        }
        if (substeps <= 0) {
            throw new IllegalArgumentException("leaf substeps must be positive: " + substeps);
        }
        if (mesh == null) {
            throw new IllegalArgumentException("mesh is required");
        }
        if (treeCount <= 0) {
            throw new IllegalArgumentException("treeCount must be positive: " + treeCount);
        }
        this.count = count;
        this.substeps = substeps;
        this.seed = seed;
        this.mesh = mesh;
        this.treeCount = treeCount;
        this.dt = 1.0f / (SIMULATION_HZ * substeps);
        this.terrainCell = 2f * ForestMesh.TERRAIN_HALF_EXTENT / mesh.grid;
        this.terrainSide = mesh.grid + 1;

        heights = new float[terrainSide * terrainSide];
        for (int i = 0; i < heights.length; i++) {
            heights[i] = mesh.terrainVertices.get(i * ForestMesh.TERRAIN_FLOATS + 1);
        }
        treeData = new float[treeCount * ForestMesh.INSTANCE_FLOATS];
        for (int t = 0; t < treeCount; t++) {
            ForestMesh.fillTree(treeData, t, treeCount, seed, 0L);
        }

        x = new float[count];
        y = new float[count];
        z = new float[count];
        vx = new float[count];
        vy = new float[count];
        vz = new float[count];
        angle = new float[count];
        spin = new float[count];
        phase = new float[count];
        size = new float[count];
        generation = new int[count];
        instanceData = new float[count * INSTANCE_FLOATS];
        for (int i = 0; i < count; i++) {
            spawn(i, true);
        }
    }

    /**
     * Advances one contiguous worker slice by the fixed simulated interval of {@code sequence} and
     * packs its instance records. Returns a nonzero per-slice state contribution for leaf-enabled
     * configurations; an empty slice returns zero so worker checksums stay unchanged.
     */
    long stepSlice(int workerIndex, int workerCount, long sequence) {
        return stepSlice(workerIndex, workerCount, sequence, null);
    }

    long stepSlice(int workerIndex, int workerCount, long sequence,
            BooleanSupplier cancelled) {
        if (workerCount <= 0 || workerIndex < 0 || workerIndex >= workerCount) {
            return 0L;
        }
        int first = count * workerIndex / workerCount;
        int end = count * (workerIndex + 1) / workerCount;
        if (first >= end) {
            return 0L;
        }
        long firstTick = (sequence - 1L) * substeps;
        for (int s = 0; s < substeps; s++) {
            float time = (firstTick + s) * dt;
            for (int block = first; block < end; block += LEAF_BLOCK_SIZE) {
                if (cancelled != null && cancelled.getAsBoolean()) {
                    return 0L;
                }
                int blockEnd = Math.min(end, block + LEAF_BLOCK_SIZE);
                for (int i = block; i < blockEnd; i++) {
                    integrate(i, time, dt);
                }
            }
        }
        if (cancelled != null && cancelled.getAsBoolean()) {
            return 0L;
        }
        long hash = 0x9E3779B97F4A7C15L;
        for (int i = first; i < end; i++) {
            pack(i);
            long position = ((long) Float.floatToIntBits(x[i]) << 32)
                    | (Float.floatToIntBits(y[i]) & 0xffffffffL);
            long orientation = ((long) Float.floatToIntBits(z[i]) << 32)
                    | (Float.floatToIntBits(angle[i]) & 0xffffffffL);
            hash = ForestMesh.mix64(hash ^ ((long) i * 0x94D049BB133111EBL) ^ position);
            hash = ForestMesh.mix64(hash ^ orientation);
        }
        return hash | 1L;
    }

    int count() {
        return count;
    }

    float[] instanceData() {
        return instanceData;
    }

    /** Full-state hash for host validation and optional diagnostics; not called per frame. */
    long stateHash() {
        long hash = 0x243F2B8885A308D3L;
        for (int i = 0; i < count; i++) {
            long a = ((long) Float.floatToIntBits(x[i]) << 32)
                    | (Float.floatToIntBits(y[i]) & 0xffffffffL);
            long b = ((long) Float.floatToIntBits(z[i]) << 32)
                    | (Float.floatToIntBits(vx[i]) & 0xffffffffL);
            long c = ((long) Float.floatToIntBits(vy[i]) << 32)
                    | (Float.floatToIntBits(vz[i]) & 0xffffffffL);
            long d = ((long) Float.floatToIntBits(angle[i]) << 32)
                    | (Float.floatToIntBits(spin[i]) & 0xffffffffL);
            long e = ((long) Float.floatToIntBits(phase[i]) << 32)
                    | (Float.floatToIntBits(size[i]) & 0xffffffffL);
            hash = ForestMesh.mix64(hash ^ ((long) i * 0x9E3779B97F4A7C15L) ^ a);
            hash = ForestMesh.mix64(hash ^ b);
            hash = ForestMesh.mix64(hash ^ c);
            hash = ForestMesh.mix64(hash ^ d);
            hash = ForestMesh.mix64(hash ^ e ^ ((long) generation[i] * 0xD1B54A32D192ED03L));
        }
        return hash;
    }

    boolean stateFinite() {
        for (int i = 0; i < count; i++) {
            if (!Float.isFinite(x[i]) || !Float.isFinite(y[i]) || !Float.isFinite(z[i])
                    || !Float.isFinite(vx[i]) || !Float.isFinite(vy[i])
                    || !Float.isFinite(vz[i]) || !Float.isFinite(angle[i])
                    || !Float.isFinite(spin[i]) || !Float.isFinite(phase[i])
                    || !Float.isFinite(size[i]) || generation[i] < 0) {
                return false;
            }
        }
        for (int i = 0; i < instanceData.length; i++) {
            if (!Float.isFinite(instanceData[i])) {
                return false;
            }
        }
        return true;
    }

    int generation(int index) {
        return generation[index];
    }

    float testStepDt() {
        return dt;
    }

    /**
     * Height of the rendered heightfield triangle at world (x, z), matching the topology emitted by
     * ForestMesh.buildTerrain rather than re-evaluating the multi-octave noise.
     */
    float terrainHeight(float wx, float wz) {
        float u = (wx + ForestMesh.TERRAIN_HALF_EXTENT) / terrainCell;
        float v = (wz + ForestMesh.TERRAIN_HALF_EXTENT) / terrainCell;
        int ix = (int) StrictMath.floor(u);
        int iz = (int) StrictMath.floor(v);
        if (ix < 0) {
            ix = 0;
        } else if (ix >= mesh.grid) {
            ix = mesh.grid - 1;
        }
        if (iz < 0) {
            iz = 0;
        } else if (iz >= mesh.grid) {
            iz = mesh.grid - 1;
        }
        float fu = clamp01(u - ix);
        float fv = clamp01(v - iz);
        float a = heights[iz * terrainSide + ix];
        float b = heights[iz * terrainSide + ix + 1];
        float c = heights[(iz + 1) * terrainSide + ix];
        float d = heights[(iz + 1) * terrainSide + ix + 1];
        if (fu + fv <= 1f) {
            return a + fu * (b - a) + fv * (c - a);
        }
        return d + (1f - fu) * (c - d) + (1f - fv) * (b - d);
    }

    private void integrate(int i, float time, float delta) {
        float a = angle[i];
        float p = phase[i];
        float windX = 0.9f + 0.55f * (float) StrictMath.sin(
                0.31f * z[i] + 1.7f * time + p);
        float windZ = 0.65f * (float) StrictMath.cos(
                0.27f * x[i] - 1.3f * time + p);
        float flutter = (float) StrictMath.sin(2.0f * a + 3.1f * time + p);
        float ax = 1.8f * (windX - vx[i]) + 0.65f * flutter;
        float ay = -3.2f - 1.7f * vy[i] + 0.55f * flutter;
        float az = 1.8f * (windZ - vz[i]) - 0.45f * flutter;
        vx[i] += ax * delta;
        vy[i] += ay * delta;
        vz[i] += az * delta;
        spin[i] += (1.1f * flutter - 0.35f * spin[i]) * delta;
        x[i] += vx[i] * delta;
        y[i] += vy[i] * delta;
        z[i] += vz[i] * delta;
        angle[i] += spin[i] * delta;
        angle[i] -= TWO_PI * (float) StrictMath.floor(angle[i] / TWO_PI);
        if (x[i] <= -ForestMesh.TERRAIN_HALF_EXTENT
                || x[i] >= ForestMesh.TERRAIN_HALF_EXTENT
                || z[i] <= -ForestMesh.TERRAIN_HALF_EXTENT
                || z[i] >= ForestMesh.TERRAIN_HALF_EXTENT
                || y[i] <= terrainHeight(x[i], z[i])) {
            generation[i]++;
            spawn(i, false);
        }
    }

    private void pack(int i) {
        int o = i * INSTANCE_FLOATS;
        float a = angle[i];
        float p = phase[i];
        instanceData[o] = x[i];
        instanceData[o + 1] = y[i];
        instanceData[o + 2] = z[i];
        instanceData[o + 3] = size[i];
        instanceData[o + 4] = a;
        instanceData[o + 5] = 1.35f * (float) StrictMath.sin(a + p);
    }

    private void spawn(int i, boolean initial) {
        long key = ForestMesh.mix64(((long) seed << 32)
                ^ ((long) i * 0x9E3779B97F4A7C15L)
                ^ ((long) generation[i] * 0xD1B54A32D192ED03L));
        long a = ForestMesh.mix64(key ^ 0x243F6A8885A308D3L);
        long b = ForestMesh.mix64(a ^ 0x13198A2E03707344L);
        long c = ForestMesh.mix64(b ^ 0xA4093822299F31D0L);
        long d = ForestMesh.mix64(c ^ 0x082EFA98EC4E6C89L);
        long e = ForestMesh.mix64(d ^ 0x452821E638D01377L);
        long f = ForestMesh.mix64(e ^ 0xBE5466CF34E90C6CL);
        long g = ForestMesh.mix64(f ^ 0xC0AC29B7C97C50DDL);
        long h = ForestMesh.mix64(g ^ 0x3F84D5B5B5470917L);
        long k = ForestMesh.mix64(h ^ 0x9216D5D98979FB1BL);

        int tree = (int) Long.remainderUnsigned(a, treeCount);
        int to = tree * ForestMesh.INSTANCE_FLOATS;
        float rootX = treeData[to];
        float rootY = treeData[to + 1];
        float rootZ = treeData[to + 2];
        float treeHeight = treeData[to + 3];
        float theta = unit(b) * TWO_PI;
        float radius = CANOPY_RADIUS_RATIO * treeHeight
                * (float) StrictMath.sqrt(unit(c));
        float px = rootX + radius * (float) StrictMath.cos(theta);
        float pz = rootZ + radius * (float) StrictMath.sin(theta);
        float canopyY = rootY + CANOPY_Y_RATIO * treeHeight;
        float groundY = terrainHeight(px, pz);
        float span = Math.max(0.1f, canopyY - groundY);
        x[i] = px;
        z[i] = pz;
        vx[i] = 0f;
        vz[i] = 0f;
        if (initial) {
            y[i] = groundY + (0.20f + 0.75f * unit(d)) * span;
            vy[i] = -(0.7f + 0.7f * unit(e));
        } else {
            y[i] = canopyY - 0.05f * treeHeight + 0.10f * treeHeight * unit(d);
            vy[i] = -(0.5f + 0.5f * unit(e));
        }
        angle[i] = unit(f) * TWO_PI;
        spin[i] = (unit(g) * 2f - 1f) * 2.2f;
        phase[i] = unit(h) * TWO_PI;
        size[i] = 0.09f + 0.11f * unit(k);
        int o = i * INSTANCE_FLOATS;
        instanceData[o + 6] = 0.5f + 0.5f * (float) StrictMath.sin(phase[i] * 1.3f + 0.5f);
        instanceData[o + 7] = (float) ((int) ((phase[i] / TWO_PI) * 100f) % 100);
    }

    private static float unit(long value) {
        return ((value >>> 40) & 0xffffffL) / 16777216f;
    }

    private static float clamp01(float value) {
        if (value < 0f) {
            return 0f;
        }
        return value > 1f ? 1f : value;
    }
}
