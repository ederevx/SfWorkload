/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/**
 * Deterministic CPU geometry for the forest_gles3 payload: heightfield terrain, a reusable
 * trunk/branch wood mesh, reusable foliage canopy clusters, and per-tree instance transforms.
 * Uses only java.nio and StrictMath so it can be smoke-tested on the host.
 */
final class ForestMesh {

    static final float TERRAIN_HALF_EXTENT = 24f;
    static final int TERRAIN_FLOATS = 6;        // pos3, normal3 (stride 24)
    static final int TREE_FLOATS = 8;           // pos3, normal3, params2 (stride 32)
    static final int INSTANCE_FLOATS = 12;      // 3 x vec4 per tree (stride 48)
    static final int TRUNK_RADIAL = 8;
    static final int TRUNK_RINGS = 8;
    static final int BRANCH_RADIAL = 6;
    static final int BRANCH_RINGS = 4;
    static final int CLUSTER_STACKS = 5;
    static final int CLUSTER_SLICES = 8;

    final int grid;
    final int branches;
    final int terrainVertexCount;
    final int terrainIndexCount;
    final int woodVertexCount;
    final int woodIndexCount;
    final int foliageVertexCount;
    final int foliageIndexCount;
    final FloatBuffer terrainVertices;
    final ShortBuffer terrainIndices;
    final FloatBuffer woodVertices;
    final ShortBuffer woodIndices;
    final FloatBuffer foliageVertices;
    final ShortBuffer foliageIndices;

    private ForestMesh(int grid, int branches, int terrainVertexCount, int terrainIndexCount,
            int woodVertexCount, int woodIndexCount, int foliageVertexCount,
            int foliageIndexCount, FloatBuffer terrainVertices, ShortBuffer terrainIndices,
            FloatBuffer woodVertices, ShortBuffer woodIndices, FloatBuffer foliageVertices,
            ShortBuffer foliageIndices) {
        this.grid = grid;
        this.branches = branches;
        this.terrainVertexCount = terrainVertexCount;
        this.terrainIndexCount = terrainIndexCount;
        this.woodVertexCount = woodVertexCount;
        this.woodIndexCount = woodIndexCount;
        this.foliageVertexCount = foliageVertexCount;
        this.foliageIndexCount = foliageIndexCount;
        this.terrainVertices = terrainVertices;
        this.terrainIndices = terrainIndices;
        this.woodVertices = woodVertices;
        this.woodIndices = woodIndices;
        this.foliageVertices = foliageVertices;
        this.foliageIndices = foliageIndices;
    }

    static int terrainVertexCount(int g) {
        return (g + 1) * (g + 1);
    }

    static int terrainIndexCount(int g) {
        return g * g * 6;
    }

    static int woodVertexCount(int b) {
        return (TRUNK_RINGS + 1) * (TRUNK_RADIAL + 1)
                + b * (BRANCH_RINGS + 1) * (BRANCH_RADIAL + 1);
    }

    static int woodIndexCount(int b) {
        return TRUNK_RINGS * TRUNK_RADIAL * 6
                + b * BRANCH_RINGS * BRANCH_RADIAL * 6;
    }

    static int foliageVertexCount(int b) {
        return (b + 1) * (CLUSTER_STACKS + 1) * (CLUSTER_SLICES + 1);
    }

    static int foliageIndexCount(int b) {
        return (b + 1) * CLUSTER_STACKS * CLUSTER_SLICES * 6;
    }

    static ForestMesh build(int grid, int branches, int seed) {
        if (grid < 2 || grid > 128) {
            throw new IllegalArgumentException("mesh_grid out of supported range: " + grid);
        }
        if (branches < 2 || branches > 8) {
            throw new IllegalArgumentException("forest_branch_count out of range: " + branches);
        }
        int terrainVerticesCount = terrainVertexCount(grid);
        int terrainIndicesCount = terrainIndexCount(grid);
        int woodVerticesCount = woodVertexCount(branches);
        int woodIndicesCount = woodIndexCount(branches);
        int foliageVerticesCount = foliageVertexCount(branches);
        int foliageIndicesCount = foliageIndexCount(branches);
        if (terrainVerticesCount > 65535 || woodVerticesCount > 65535
                || foliageVerticesCount > 65535) {
            throw new IllegalArgumentException("mesh vertex count exceeds 16-bit indices");
        }

        FloatBuffer terrainVertices = directFloat(terrainVerticesCount * TERRAIN_FLOATS);
        ShortBuffer terrainIndices = directShort(terrainIndicesCount);
        buildTerrain(grid, seed, terrainVertices, terrainIndices);
        terrainVertices.position(0);
        terrainIndices.position(0);

        FloatBuffer woodVertices = directFloat(woodVerticesCount * TREE_FLOATS);
        ShortBuffer woodIndices = directShort(woodIndicesCount);
        buildWood(branches, woodVertices, woodIndices);
        woodVertices.position(0);
        woodIndices.position(0);

        FloatBuffer foliageVertices = directFloat(foliageVerticesCount * TREE_FLOATS);
        ShortBuffer foliageIndices = directShort(foliageIndicesCount);
        buildFoliage(branches, foliageVertices, foliageIndices);
        foliageVertices.position(0);
        foliageIndices.position(0);

        return new ForestMesh(grid, branches, terrainVerticesCount, terrainIndicesCount,
                woodVerticesCount, woodIndicesCount, foliageVerticesCount, foliageIndicesCount,
                terrainVertices, terrainIndices, woodVertices, woodIndices, foliageVertices,
                foliageIndices);
    }

    private static FloatBuffer directFloat(int floats) {
        return ByteBuffer.allocateDirect(floats * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    private static ShortBuffer directShort(int shorts) {
        return ByteBuffer.allocateDirect(shorts * Short.BYTES)
                .order(ByteOrder.nativeOrder()).asShortBuffer();
    }

    private static void buildTerrain(int grid, int seed, FloatBuffer vertices,
            ShortBuffer indices) {
        int side = grid + 1;
        float extent = TERRAIN_HALF_EXTENT;
        float step = 2f * extent / grid;
        float h = 0.05f;
        for (int iz = 0; iz <= grid; iz++) {
            float z = -extent + step * iz;
            for (int ix = 0; ix <= grid; ix++) {
                float x = -extent + step * ix;
                float y = heightAt(x, z, seed);
                float dx = (heightAt(x + h, z, seed) - heightAt(x - h, z, seed)) / (2f * h);
                float dz = (heightAt(x, z + h, seed) - heightAt(x, z - h, seed)) / (2f * h);
                float nx = -dx;
                float ny = 1f;
                float nz = -dz;
                float len = (float) StrictMath.sqrt(nx * nx + ny * ny + nz * nz);
                vertices.put(x).put(y).put(z).put(nx / len).put(ny / len).put(nz / len);
            }
        }
        for (int iz = 0; iz < grid; iz++) {
            for (int ix = 0; ix < grid; ix++) {
                short a = (short) (iz * side + ix);
                short b = (short) (iz * side + ix + 1);
                short c = (short) ((iz + 1) * side + ix);
                short d = (short) ((iz + 1) * side + ix + 1);
                indices.put(a).put(c).put(b);
                indices.put(b).put(c).put(d);
            }
        }
    }

    private static void buildWood(int branches, FloatBuffer vertices, ShortBuffer indices) {
        int v = 0;
        double pi = StrictMath.PI;
        double trunkHeight = 0.72;
        double trunkR0 = 0.05;
        double trunkR1 = 0.015;
        double trunkSlope = (trunkR1 - trunkR0) / trunkHeight;
        for (int r = 0; r <= TRUNK_RINGS; r++) {
            double t = (double) r / TRUNK_RINGS;
            double y = trunkHeight * t;
            double radius = trunkR0 + (trunkR1 - trunkR0) * t;
            for (int j = 0; j <= TRUNK_RADIAL; j++) {
                double theta = 2.0 * pi * j / TRUNK_RADIAL;
                double cos = StrictMath.cos(theta);
                double sin = StrictMath.sin(theta);
                float px = (float) (cos * radius);
                float py = (float) y;
                float pz = (float) (sin * radius);
                float nx = (float) cos;
                float ny = (float) (-trunkSlope);
                float nz = (float) sin;
                float nlen = (float) StrictMath.sqrt(nx * nx + ny * ny + nz * nz);
                vertices.put(px).put(py).put(pz)
                        .put(nx / nlen).put(ny / nlen).put(nz / nlen)
                        .put(py).put(0f);
                v++;
            }
        }
        for (int r = 0; r < TRUNK_RINGS; r++) {
            for (int j = 0; j < TRUNK_RADIAL; j++) {
                int a = r * (TRUNK_RADIAL + 1) + j;
                int b = a + 1;
                int c = (r + 1) * (TRUNK_RADIAL + 1) + j;
                int d = c + 1;
                indices.put((short) a).put((short) c).put((short) b);
                indices.put((short) b).put((short) c).put((short) d);
            }
        }

        int trunkVertices = (TRUNK_RINGS + 1) * (TRUNK_RADIAL + 1);
        double pitch = 50.0 * pi / 180.0;
        double sinPitch = StrictMath.sin(pitch);
        double cosPitch = StrictMath.cos(pitch);
        for (int b = 0; b < branches; b++) {
            double bt = branches > 1 ? (double) b / (branches - 1) : 0.0;
            double originY = 0.30 + 0.40 * bt;
            double yaw = b * 2.39996;
            double cosYaw = StrictMath.cos(yaw);
            double sinYaw = StrictMath.sin(yaw);
            double length = 0.28 * (1.0 - 0.4 * bt);
            double r0 = 0.018;
            double r1 = 0.006;
            double slope = (r1 - r0) / length;
            double dx = sinPitch * cosYaw;
            double dy = cosPitch;
            double dz = sinPitch * sinYaw;
            double e1x = -sinYaw;
            double e1y = 0.0;
            double e1z = cosYaw;
            double e2x = cosPitch * cosYaw;
            double e2y = -sinPitch;
            double e2z = cosPitch * sinYaw;
            int base = trunkVertices
                    + b * (BRANCH_RINGS + 1) * (BRANCH_RADIAL + 1);
            for (int r = 0; r <= BRANCH_RINGS; r++) {
                double t = (double) r / BRANCH_RINGS;
                double along = length * t;
                double radius = r0 + (r1 - r0) * t;
                double cx = dx * along;
                double cy = originY + dy * along;
                double cz = dz * along;
                for (int j = 0; j <= BRANCH_RADIAL; j++) {
                    double theta = 2.0 * pi * j / BRANCH_RADIAL;
                    double ct = StrictMath.cos(theta);
                    double st = StrictMath.sin(theta);
                    double rx = ct * e1x + st * e2x;
                    double ry = ct * e1y + st * e2y;
                    double rz = ct * e1z + st * e2z;
                    float px = (float) (cx + rx * radius);
                    float py = (float) (cy + ry * radius);
                    float pz = (float) (cz + rz * radius);
                    float nx = (float) (rx - slope * dx);
                    float ny = (float) (ry - slope * dy);
                    float nz = (float) (rz - slope * dz);
                    float nlen = (float) StrictMath.sqrt(nx * nx + ny * ny + nz * nz);
                    float heightFraction = Math.max(0f, Math.min(1f, py));
                    vertices.put(px).put(py).put(pz)
                            .put(nx / nlen).put(ny / nlen).put(nz / nlen)
                            .put(heightFraction).put(0f);
                    v++;
                }
            }
            for (int r = 0; r < BRANCH_RINGS; r++) {
                for (int j = 0; j < BRANCH_RADIAL; j++) {
                    int a = base + r * (BRANCH_RADIAL + 1) + j;
                    int bb = a + 1;
                    int c = base + (r + 1) * (BRANCH_RADIAL + 1) + j;
                    int d = c + 1;
                    indices.put((short) a).put((short) bb).put((short) c);
                    indices.put((short) bb).put((short) d).put((short) c);
                }
            }
        }
    }

    private static void buildFoliage(int branches, FloatBuffer vertices, ShortBuffer indices) {
        double pi = StrictMath.PI;
        double pitch = 50.0 * pi / 180.0;
        double sinPitch = StrictMath.sin(pitch);
        double cosPitch = StrictMath.cos(pitch);
        int clusters = branches + 1;
        int clusterVertices = (CLUSTER_STACKS + 1) * (CLUSTER_SLICES + 1);
        for (int c = 0; c < clusters; c++) {
            double cx;
            double cy;
            double cz;
            double clusterRadius;
            if (c < branches) {
                double bt = branches > 1 ? (double) c / (branches - 1) : 0.0;
                double originY = 0.30 + 0.40 * bt;
                double yaw = c * 2.39996;
                double cosYaw = StrictMath.cos(yaw);
                double sinYaw = StrictMath.sin(yaw);
                double length = 0.28 * (1.0 - 0.4 * bt);
                double dx = sinPitch * cosYaw;
                double dy = cosPitch;
                double dz = sinPitch * sinYaw;
                cx = dx * length;
                cy = originY + dy * length;
                cz = dz * length;
                clusterRadius = 0.15 - 0.04 * bt;
            } else {
                cx = 0.0;
                cy = 0.85;
                cz = 0.0;
                clusterRadius = 0.22;
            }
            int base = c * clusterVertices;
            int v = 0;
            for (int s = 0; s <= CLUSTER_STACKS; s++) {
                double phi = pi * s / CLUSTER_STACKS;
                double sinPhi = StrictMath.sin(phi);
                double cosPhi = StrictMath.cos(phi);
                for (int k = 0; k <= CLUSTER_SLICES; k++) {
                    double theta = 2.0 * pi * k / CLUSTER_SLICES;
                    double ux = sinPhi * StrictMath.cos(theta);
                    double uy = cosPhi;
                    double uz = sinPhi * StrictMath.sin(theta);
                    float jitter = 0.85f + 0.30f * hash01(c, v);
                    double radius = clusterRadius * jitter;
                    float px = (float) (cx + ux * radius);
                    float py = (float) (cy + uy * radius);
                    float pz = (float) (cz + uz * radius);
                    float nx = (float) ux;
                    float ny = (float) uy;
                    float nz = (float) uz;
                    float nlen = (float) StrictMath.sqrt(nx * nx + ny * ny + nz * nz);
                    vertices.put(px).put(py).put(pz)
                            .put(nx / nlen).put(ny / nlen).put(nz / nlen)
                            .put(py).put(1f + c);
                    v++;
                }
            }
            for (int s = 0; s < CLUSTER_STACKS; s++) {
                for (int k = 0; k < CLUSTER_SLICES; k++) {
                    int a = base + s * (CLUSTER_SLICES + 1) + k;
                    int b = a + 1;
                    int cc = base + (s + 1) * (CLUSTER_SLICES + 1) + k;
                    int d = cc + 1;
                    indices.put((short) a).put((short) b).put((short) cc);
                    indices.put((short) b).put((short) d).put((short) cc);
                }
            }
        }
    }

    /** Deterministic multi-octave height at world (x, z). */
    static float heightAt(float x, float z, int seed) {
        long h = mix64(0x5EEDF0E5L ^ ((long) seed * 0x9E3779B97F4A7C15L));
        double p1 = ((h & 0xffffL) / 65535.0) * 6.2831853;
        double p2 = (((h >>> 16) & 0xffffL) / 65535.0) * 6.2831853;
        double p3 = (((h >>> 32) & 0xffffL) / 65535.0) * 6.2831853;
        double p4 = (((h >>> 48) & 0xffffL) / 65535.0) * 6.2831853;
        double y = 1.6 * StrictMath.sin(0.11 * x + p1) * StrictMath.cos(0.13 * z + p2)
                + 0.7 * StrictMath.sin(0.23 * x + 0.19 * z + p3)
                + 0.3 * StrictMath.sin(0.51 * x - 0.47 * z + p4)
                + 0.12 * StrictMath.sin(1.1 * x + 0.9 * z);
        return (float) y;
    }

    /**
     * Fills one tree's 12-float instance record. Position, height, yaw, hue, shape and lean depend
     * only on seed and tree index; only the wind phase (index 6) advances with sequence.
     */
    static void fillTree(float[] out, int i, int n, int seed, long sequence) {
        int cols = (int) StrictMath.ceil(StrictMath.sqrt(n));
        float span = 2f * TERRAIN_HALF_EXTENT * 0.86f;
        float cell = span / cols;
        long a = mix64(((long) seed << 32) ^ (i * 0x9E3779B97F4A7C15L));
        long b = mix64(a ^ 0xD1B54A32D192ED03L);
        float u0 = (a & 0xffffL) / 65535f;
        float u1 = ((a >>> 16) & 0xffffL) / 65535f;
        float u2 = ((a >>> 32) & 0xffffL) / 65535f;
        float u3 = ((a >>> 48) & 0xffffL) / 65535f;
        float u4 = (b & 0xffffL) / 65535f;
        float u5 = ((b >>> 16) & 0xffffL) / 65535f;
        float u6 = ((b >>> 32) & 0xffffL) / 65535f;
        float u7 = ((b >>> 48) & 0xffffL) / 65535f;
        float x = -span / 2f + ((i % cols) + 0.5f) * cell + (u0 - 0.5f) * 0.7f * cell;
        float z = -span / 2f + ((i / cols) + 0.5f) * cell + (u1 - 0.5f) * 0.7f * cell;
        float phase = (float) StrictMath.IEEEremainder(
                u5 * 6.2831853 + (sequence & 0xffffL) * 0.035, 6.2831853);
        int o = i * INSTANCE_FLOATS;
        out[o] = x;
        out[o + 1] = heightAt(x, z, seed);
        out[o + 2] = z;
        out[o + 3] = 4.5f + 4f * u2;
        out[o + 4] = u3 * 6.2831853f;
        out[o + 5] = u4;
        out[o + 6] = phase;
        out[o + 7] = u6;
        out[o + 8] = 0.8f + 0.5f * u7;
        out[o + 9] = 0.8f + 0.4f * u0;
        out[o + 10] = (u1 - 0.5f) * 0.12f;
        out[o + 11] = (u3 - 0.5f) * 0.12f;
    }

    private static float hash01(int cluster, int vertex) {
        long value = mix64(((long) cluster << 32)
                ^ ((long) vertex * 0x9E3779B97F4A7C15L) ^ 0xA5A5A5A5A5A5A5A5L);
        return (((value >>> 40) & 0xffffffL) / 16777216f);
    }

    static long mix64(long value) {
        value ^= value >>> 30;
        value *= 0xBF58476D1CE4E5B9L;
        value ^= value >>> 27;
        value *= 0x94D049BB133111EBL;
        value ^= value >>> 31;
        return value;
    }
}
