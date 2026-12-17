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
 * trunk/branch wood mesh with flared junctions, reusable canopy cores with near-field leaf cards,
 * and per-tree instance transforms. Uses only java.nio and StrictMath so it can be smoke-tested on
 * the host.
 */
final class ForestMesh {

    static final float TERRAIN_HALF_EXTENT = 24f;
    static final int TERRAIN_FLOATS = 6;        // pos3, normal3 (stride 24)
    static final int TREE_FLOATS = 13;          // pos3, normal3, height/material2, uv2, delta3
    static final int INSTANCE_FLOATS = 12;      // 3 x vec4 per tree (stride 48)
    static final int TRUNK_RADIAL = 10;
    static final int TRUNK_RINGS = 10;
    static final int BRANCH_RADIAL = 6;
    static final int BRANCH_RINGS = 5;
    static final int CLUSTER_STACKS = 5;
    static final int CLUSTER_SLICES = 8;
    static final int CARDS_PER_CLUSTER = 3;

    private static final double[] BRANCH_RING_T = {0.0, 0.09, 0.24, 0.48, 0.74, 1.0};
    private static final double GOLDEN_ANGLE = 2.399963229728653;
    private static final double[] CARD_ELEVATION = {0.05, 0.55, -0.22};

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
        return (b + 1) * ((CLUSTER_STACKS + 1) * (CLUSTER_SLICES + 1)
                + CARDS_PER_CLUSTER * 4);
    }

    static int foliageIndexCount(int b) {
        return (b + 1) * (6 * CLUSTER_SLICES * (CLUSTER_STACKS - 1)
                + CARDS_PER_CLUSTER * 6);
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
        requireFilled(terrainVertices.position(), terrainVerticesCount * TERRAIN_FLOATS,
                "terrain vertices");
        requireFilled(terrainIndices.position(), terrainIndicesCount, "terrain indices");
        terrainVertices.position(0);
        terrainIndices.position(0);

        FloatBuffer woodVertices = directFloat(woodVerticesCount * TREE_FLOATS);
        ShortBuffer woodIndices = directShort(woodIndicesCount);
        buildWood(branches, woodVertices, woodIndices);
        requireFilled(woodVertices.position(), woodVerticesCount * TREE_FLOATS,
                "wood vertices");
        requireFilled(woodIndices.position(), woodIndicesCount, "wood indices");
        woodVertices.position(0);
        woodIndices.position(0);

        FloatBuffer foliageVertices = directFloat(foliageVerticesCount * TREE_FLOATS);
        ShortBuffer foliageIndices = directShort(foliageIndicesCount);
        buildFoliage(branches, seed, foliageVertices, foliageIndices);
        requireFilled(foliageVertices.position(), foliageVerticesCount * TREE_FLOATS,
                "foliage vertices");
        requireFilled(foliageIndices.position(), foliageIndicesCount, "foliage indices");
        foliageVertices.position(0);
        foliageIndices.position(0);

        return new ForestMesh(grid, branches, terrainVerticesCount, terrainIndicesCount,
                woodVerticesCount, woodIndicesCount, foliageVerticesCount, foliageIndicesCount,
                terrainVertices, terrainIndices, woodVertices, woodIndices, foliageVertices,
                foliageIndices);
    }

    private static void requireFilled(int actual, int expected, String name) {
        if (actual != expected) {
            throw new IllegalStateException(name + ": " + actual + " != " + expected);
        }
    }

    private static FloatBuffer directFloat(int floats) {
        return ByteBuffer.allocateDirect(floats * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    private static ShortBuffer directShort(int shorts) {
        return ByteBuffer.allocateDirect(shorts * Short.BYTES)
                .order(ByteOrder.nativeOrder()).asShortBuffer();
    }

    private static void putTreeVertex(FloatBuffer vertices,
            float x, float y, float z,
            float nx, float ny, float nz,
            float height, float material,
            float u, float v,
            float dx, float dy, float dz) {
        vertices.put(x).put(y).put(z)
                .put(nx).put(ny).put(nz)
                .put(height).put(material)
                .put(u).put(v)
                .put(dx).put(dy).put(dz);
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

    private static void trunkPoint(double t, double theta, double[] out) {
        double q = 1.0 - t;
        double radius = 0.011 + 0.037 * q + 0.015 * q * q * q * q;
        double cx = 0.014 * t * t;
        double cz = 0.009 * StrictMath.sin(StrictMath.PI * t);
        double flute = 1.0 + 0.065 * q
                * StrictMath.cos(5.0 * theta + 0.6 * t);
        double r = radius * flute;
        out[0] = cx + r * StrictMath.cos(theta);
        out[1] = 0.76 * t;
        out[2] = cz + r * StrictMath.sin(theta);
    }

    private static void branchPoint(int branch, int branches, double t, double[] out) {
        double bt = (double) branch / (branches - 1);
        double yaw = branch * GOLDEN_ANGLE;
        double originY = 0.30 + 0.36 * bt;
        double length = 0.29 * (1.0 - 0.35 * bt);
        double pitch = StrictMath.toRadians(56.0 - 12.0 * bt);
        double t0 = originY / 0.76;
        double rootCx = 0.014 * t0 * t0;
        double rootCz = 0.009 * StrictMath.sin(StrictMath.PI * t0);
        double reach = length * StrictMath.sin(pitch) * t;
        double rise = length * (StrictMath.cos(pitch) * t + 0.18 * t * t);
        out[0] = rootCx + reach * StrictMath.cos(yaw);
        out[1] = originY + rise;
        out[2] = rootCz + reach * StrictMath.sin(yaw);
    }

    private static double branchRadius(int branch, int branches, double t) {
        double bt = (double) branch / (branches - 1);
        double q = 1.0 - t;
        return (0.0045 + 0.012 * q + 0.010 * q * q * q * q) * (1.0 - 0.18 * bt);
    }

    private static void branchRingPoint(int branch, int branches, double t, double theta,
            double[] out) {
        branchPoint(branch, branches, t, out);
        double bt = (double) branch / (branches - 1);
        double yaw = branch * GOLDEN_ANGLE;
        double length = 0.29 * (1.0 - 0.35 * bt);
        double pitch = StrictMath.toRadians(56.0 - 12.0 * bt);
        double dx = length * StrictMath.sin(pitch) * StrictMath.cos(yaw);
        double dy = length * (StrictMath.cos(pitch) + 0.36 * t);
        double dz = length * StrictMath.sin(pitch) * StrictMath.sin(yaw);
        double tl = StrictMath.sqrt(dx * dx + dy * dy + dz * dz);
        dx /= tl;
        dy /= tl;
        dz /= tl;
        double e1x = -dz;
        double e1z = dx;
        double e1l = StrictMath.sqrt(e1x * e1x + e1z * e1z);
        if (e1l < 1e-6) {
            e1x = 1.0;
            e1z = 0.0;
            e1l = 1.0;
        }
        e1x /= e1l;
        e1z /= e1l;
        double e2x = dy * e1z;
        double e2y = dz * e1x - dx * e1z;
        double e2z = -dy * e1x;
        double r = branchRadius(branch, branches, t);
        double ct = StrictMath.cos(theta);
        double st = StrictMath.sin(theta);
        out[0] += r * (ct * e1x + st * e2x);
        out[1] += r * (ct * 0.0 + st * e2y);
        out[2] += r * (ct * e1z + st * e2z);
    }

    private static void crossNormal(double ax, double ay, double az, double bx, double by,
            double bz, double[] out) {
        double nx = ay * bz - az * by;
        double ny = az * bx - ax * bz;
        double nz = ax * by - ay * bx;
        double len = StrictMath.sqrt(nx * nx + ny * ny + nz * nz);
        if (len < 1e-12) {
            out[0] = 0.0;
            out[1] = 1.0;
            out[2] = 0.0;
        } else {
            out[0] = nx / len;
            out[1] = ny / len;
            out[2] = nz / len;
        }
    }

    private static void buildWood(int branches, FloatBuffer vertices, ShortBuffer indices) {
        double[] p0 = new double[3];
        double[] p1 = new double[3];
        double[] q0 = new double[3];
        double[] q1 = new double[3];
        double[] n = new double[3];
        double eps = 1e-4;

        for (int r = 0; r <= TRUNK_RINGS; r++) {
            double t = (double) r / TRUNK_RINGS;
            for (int j = 0; j <= TRUNK_RADIAL; j++) {
                double theta = j == TRUNK_RADIAL ? 0.0 : 2.0 * StrictMath.PI * j / TRUNK_RADIAL;
                trunkPoint(t, theta, p1);
                double t0 = StrictMath.max(0.0, t - eps);
                double t1 = StrictMath.min(1.0, t + eps);
                trunkPoint(t0, theta, p0);
                trunkPoint(t1, theta, q1);
                double dtx = (q1[0] - p0[0]) / (t1 - t0);
                double dty = (q1[1] - p0[1]) / (t1 - t0);
                double dtz = (q1[2] - p0[2]) / (t1 - t0);
                trunkPoint(t, theta - eps, p0);
                trunkPoint(t, theta + eps, q0);
                double dthx = (q0[0] - p0[0]) / (2.0 * eps);
                double dthy = (q0[1] - p0[1]) / (2.0 * eps);
                double dthz = (q0[2] - p0[2]) / (2.0 * eps);
                crossNormal(dtx, dty, dtz, dthx, dthy, dthz, n);
                float u = (float) j / TRUNK_RADIAL;
                putTreeVertex(vertices, (float) p1[0], (float) p1[1], (float) p1[2],
                        (float) n[0], (float) n[1], (float) n[2],
                        (float) p1[1], 0f, u, (float) (3.0 * t), 0f, 0f, 0f);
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
        for (int b = 0; b < branches; b++) {
            for (int r = 0; r <= BRANCH_RINGS; r++) {
                double t = BRANCH_RING_T[r];
                for (int j = 0; j <= BRANCH_RADIAL; j++) {
                    double theta = j == BRANCH_RADIAL
                            ? 0.0 : 2.0 * StrictMath.PI * j / BRANCH_RADIAL;
                    branchRingPoint(b, branches, t, theta, p1);
                    double t0 = StrictMath.max(0.0, t - eps);
                    double t1 = StrictMath.min(1.0, t + eps);
                    branchRingPoint(b, branches, t0, theta, p0);
                    branchRingPoint(b, branches, t1, theta, q1);
                    double dtx = (q1[0] - p0[0]) / (t1 - t0);
                    double dty = (q1[1] - p0[1]) / (t1 - t0);
                    double dtz = (q1[2] - p0[2]) / (t1 - t0);
                    branchRingPoint(b, branches, t, theta - eps, p0);
                    branchRingPoint(b, branches, t, theta + eps, q0);
                    double dthx = (q0[0] - p0[0]) / (2.0 * eps);
                    double dthy = (q0[1] - p0[1]) / (2.0 * eps);
                    double dthz = (q0[2] - p0[2]) / (2.0 * eps);
                    crossNormal(dthx, dthy, dthz, dtx, dty, dtz, n);
                    float height = (float) StrictMath.max(0.0,
                            StrictMath.min(1.0, p1[1]));
                    float u = (float) j / BRANCH_RADIAL;
                    putTreeVertex(vertices, (float) p1[0], (float) p1[1], (float) p1[2],
                            (float) n[0], (float) n[1], (float) n[2],
                            height, 0f, u, (float) (1.5 * t), 0f, 0f, 0f);
                }
            }
            int base = trunkVertices
                    + b * (BRANCH_RINGS + 1) * (BRANCH_RADIAL + 1);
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

    private static double clusterPhase(int seed, int cluster) {
        long h = mix64(((long) seed << 32)
                ^ ((long) cluster * 0x9E3779B97F4A7C15L) ^ 0x5EEDF0E5L);
        return 2.0 * StrictMath.PI * (((h >>> 40) & 0xffffffL) / 16777216.0);
    }

    private static void corePoint(double phi, double theta, double cx, double cy, double cz,
            double ax, double ay, double az, double phase, double[] out) {
        double sinPhi = StrictMath.sin(phi);
        double cosPhi = StrictMath.cos(phi);
        double cosTheta = StrictMath.cos(theta);
        double sinTheta = StrictMath.sin(theta);
        double ux = sinPhi * cosTheta;
        double uy = cosPhi;
        double uz = sinPhi * sinTheta;
        double lobe = 1.0 + sinPhi * sinPhi
                * (0.10 * StrictMath.cos(3.0 * theta + phase)
                + 0.065 * StrictMath.sin(5.0 * theta - phase)
                + 0.045 * StrictMath.cos(2.0 * phi + phase));
        out[0] = cx + ax * ux * lobe;
        out[1] = cy + ay * uy * lobe;
        out[2] = cz + az * uz * lobe;
    }

    private static void buildFoliage(int branches, int seed, FloatBuffer vertices,
            ShortBuffer indices) {
        int clusters = branches + 1;
        int clusterVertices = (CLUSTER_STACKS + 1) * (CLUSTER_SLICES + 1)
                + CARDS_PER_CLUSTER * 4;
        int coreVertices = (CLUSTER_STACKS + 1) * (CLUSTER_SLICES + 1);
        double[] center = new double[3];
        double[] p0 = new double[3];
        double[] p1 = new double[3];
        double[] q0 = new double[3];
        double[] q1 = new double[3];
        double[] n = new double[3];
        double[] attach = new double[3];
        double[] dir = new double[3];
        double[] outward = new double[3];
        double[] across = new double[3];
        double[] along = new double[3];
        double[] face = new double[3];
        double[] cardNormal = new double[3];
        double[] corner = new double[3];
        double[] cardCenter = new double[3];
        double eps = 1e-4;

        for (int c = 0; c < clusters; c++) {
            double ax;
            double ay;
            double az;
            double cardR;
            if (c < branches) {
                branchPoint(c, branches, 1.0, center);
                double bt = (double) c / (branches - 1);
                cardR = 0.165 - 0.045 * bt;
                ax = 1.10 * cardR;
                ay = 0.82 * cardR;
                az = 0.95 * cardR;
            } else {
                center[0] = 0.014;
                center[1] = 0.76 + 0.085;
                center[2] = 0.0;
                cardR = 0.195;
                ax = 0.205;
                ay = 0.195;
                az = 0.185;
            }
            double phase = clusterPhase(seed, c);
            int vertexBase = c * clusterVertices;
            for (int s = 0; s <= CLUSTER_STACKS; s++) {
                double phi = StrictMath.PI * s / CLUSTER_STACKS;
                for (int k = 0; k <= CLUSTER_SLICES; k++) {
                    double theta = k == CLUSTER_SLICES
                            ? 0.0 : 2.0 * StrictMath.PI * k / CLUSTER_SLICES;
                    float px;
                    float py;
                    float pz;
                    float nx;
                    float ny;
                    float nz;
                    if (s == 0 || s == CLUSTER_STACKS) {
                        px = (float) center[0];
                        py = (float) (center[1] + (s == 0 ? ay : -ay));
                        pz = (float) center[2];
                        nx = 0f;
                        ny = s == 0 ? 1f : -1f;
                        nz = 0f;
                    } else {
                        corePoint(phi, theta, center[0], center[1], center[2],
                                ax, ay, az, phase, p1);
                        corePoint(phi + eps, theta, center[0], center[1], center[2],
                                ax, ay, az, phase, q1);
                        corePoint(phi - eps, theta, center[0], center[1], center[2],
                                ax, ay, az, phase, p0);
                        double dphix = (q1[0] - p0[0]) / (2.0 * eps);
                        double dphiy = (q1[1] - p0[1]) / (2.0 * eps);
                        double dphiz = (q1[2] - p0[2]) / (2.0 * eps);
                        corePoint(phi, theta - eps, center[0], center[1], center[2],
                                ax, ay, az, phase, p0);
                        corePoint(phi, theta + eps, center[0], center[1], center[2],
                                ax, ay, az, phase, q0);
                        double dthx = (q0[0] - p0[0]) / (2.0 * eps);
                        double dthy = (q0[1] - p0[1]) / (2.0 * eps);
                        double dthz = (q0[2] - p0[2]) / (2.0 * eps);
                        crossNormal(dthx, dthy, dthz, dphix, dphiy, dphiz, n);
                        px = (float) p1[0];
                        py = (float) p1[1];
                        pz = (float) p1[2];
                        nx = (float) n[0];
                        ny = (float) n[1];
                        nz = (float) n[2];
                    }
                    putTreeVertex(vertices, px, py, pz, nx, ny, nz,
                            py, 1f + c,
                            (float) (2.0 * k / CLUSTER_SLICES),
                            (float) ((double) s / CLUSTER_STACKS),
                            0f, 0f, 0f);
                }
            }
            for (int s = 0; s < CLUSTER_STACKS; s++) {
                for (int k = 0; k < CLUSTER_SLICES; k++) {
                    int a = vertexBase + s * (CLUSTER_SLICES + 1) + k;
                    int b = a + 1;
                    int cc = vertexBase + (s + 1) * (CLUSTER_SLICES + 1) + k;
                    int d = cc + 1;
                    if (s != 0) {
                        indices.put((short) a).put((short) b).put((short) cc);
                    }
                    if (s != CLUSTER_STACKS - 1) {
                        indices.put((short) b).put((short) d).put((short) cc);
                    }
                }
            }
            for (int card = 0; card < CARDS_PER_CLUSTER; card++) {
                double azim = phase + card * 2.0 * StrictMath.PI / CARDS_PER_CLUSTER;
                double elev = CARD_ELEVATION[card];
                double cosElev = StrictMath.cos(elev);
                dir[0] = cosElev * StrictMath.cos(azim);
                dir[1] = StrictMath.sin(elev);
                dir[2] = cosElev * StrictMath.sin(azim);
                double ex = ax * dir[0];
                double ey = ay * dir[1];
                double ez = az * dir[2];
                double el = StrictMath.sqrt(ex * ex + ey * ey + ez * ez);
                if (el < 1e-9) {
                    ex = 0.0;
                    ey = 1.0;
                    ez = 0.0;
                    el = 1.0;
                }
                outward[0] = ex / el;
                outward[1] = ey / el;
                outward[2] = ez / el;
                attach[0] = center[0] + ax * dir[0] * 0.80;
                attach[1] = center[1] + ay * dir[1] * 0.80;
                attach[2] = center[2] + az * dir[2] * 0.80;
                double axLen = StrictMath.sqrt(outward[2] * outward[2]
                        + outward[0] * outward[0]);
                if (axLen < 1e-4) {
                    across[0] = 1.0;
                    across[1] = 0.0;
                    across[2] = 0.0;
                } else {
                    across[0] = outward[2] / axLen;
                    across[1] = 0.0;
                    across[2] = -outward[0] / axLen;
                }
                double tilt = StrictMath.toRadians(30.0 + 12.0 * card);
                double cosTilt = StrictMath.cos(tilt);
                double sinTilt = StrictMath.sin(tilt);
                along[0] = outward[0] * cosTilt;
                along[1] = outward[1] * cosTilt + sinTilt;
                along[2] = outward[2] * cosTilt;
                double al = StrictMath.sqrt(along[0] * along[0]
                        + along[1] * along[1] + along[2] * along[2]);
                along[0] /= al;
                along[1] /= al;
                along[2] /= al;
                crossNormal(across[0], across[1], across[2],
                        along[0], along[1], along[2], face);
                double facing = face[0] * outward[0] + face[1] * outward[1]
                        + face[2] * outward[2];
                if (facing < 0.0) {
                    across[0] = -across[0];
                    across[2] = -across[2];
                    face[0] = -face[0];
                    face[1] = -face[1];
                    face[2] = -face[2];
                }
                cardNormal[0] = face[0] * 0.65 + outward[0] * 0.35;
                cardNormal[1] = face[1] * 0.65 + outward[1] * 0.35;
                cardNormal[2] = face[2] * 0.65 + outward[2] * 0.35;
                double cnl = StrictMath.sqrt(cardNormal[0] * cardNormal[0]
                        + cardNormal[1] * cardNormal[1] + cardNormal[2] * cardNormal[2]);
                cardNormal[0] /= cnl;
                cardNormal[1] /= cnl;
                cardNormal[2] /= cnl;
                double halfWidth = 0.42 * cardR;
                double halfLength = 0.325 * cardR;
                cardCenter[0] = attach[0] + along[0] * halfLength;
                cardCenter[1] = attach[1] + along[1] * halfLength;
                cardCenter[2] = attach[2] + along[2] * halfLength;
                float material = -(1f + c);
                int cardBase = vertexBase + coreVertices + card * 4;
                for (int cornerId = 0; cornerId < 4; cornerId++) {
                    double signAcross = (cornerId == 1 || cornerId == 3) ? 1.0 : -1.0;
                    double signAlong = (cornerId == 2 || cornerId == 3) ? 1.0 : -1.0;
                    corner[0] = cardCenter[0] + across[0] * halfWidth * signAcross
                            + along[0] * halfLength * signAlong;
                    corner[1] = cardCenter[1] + across[1] * halfWidth * signAcross
                            + along[1] * halfLength * signAlong;
                    corner[2] = cardCenter[2] + across[2] * halfWidth * signAcross
                            + along[2] * halfLength * signAlong;
                    float u = (cornerId == 1 || cornerId == 3) ? 1f : 0f;
                    float v = (cornerId == 2 || cornerId == 3) ? 1f : 0f;
                    putTreeVertex(vertices,
                            (float) corner[0], (float) corner[1], (float) corner[2],
                            (float) cardNormal[0], (float) cardNormal[1],
                            (float) cardNormal[2],
                            (float) corner[1], material, u, v,
                            (float) (corner[0] - attach[0]),
                            (float) (corner[1] - attach[1]),
                            (float) (corner[2] - attach[2]));
                }
                indices.put((short) cardBase).put((short) (cardBase + 1))
                        .put((short) (cardBase + 2));
                indices.put((short) (cardBase + 1)).put((short) (cardBase + 3))
                        .put((short) (cardBase + 2));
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

    static long mix64(long value) {
        value ^= value >>> 30;
        value *= 0xBF58476D1CE4E5B9L;
        value ^= value >>> 27;
        value *= 0x94D049BB133111EBL;
        value ^= value >>> 31;
        return value;
    }
}
