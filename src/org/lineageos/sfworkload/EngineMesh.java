/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.sfworkload;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/** Indexed grid mesh and its preallocated direct buffers for the engine_gles3 payload. */
final class EngineMesh {

    private static final int FLOATS_PER_VERTEX = 6;

    final int grid;
    final int vertexCount;
    final int indexCount;
    final FloatBuffer vertices;
    final ShortBuffer indices;

    private EngineMesh(int grid, int vertexCount, int indexCount, FloatBuffer vertices,
            ShortBuffer indices) {
        this.grid = grid;
        this.vertexCount = vertexCount;
        this.indexCount = indexCount;
        this.vertices = vertices;
        this.indices = indices;
    }

    static EngineMesh build(int grid) {
        if (grid < 2 || grid > 128) {
            throw new IllegalArgumentException("mesh_grid out of supported range: " + grid);
        }
        int side = grid + 1;
        int vertexCount = side * side;
        int indexCount = grid * grid * 6;
        FloatBuffer vertices = ByteBuffer.allocateDirect(
                vertexCount * FLOATS_PER_VERTEX * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        float[] heights = new float[vertexCount];
        for (int y = 0; y <= grid; y++) {
            float fy = (float) y / grid * 2f - 1f;
            for (int x = 0; x <= grid; x++) {
                float fx = (float) x / grid * 2f - 1f;
                float z = 0.28f * (float) (Math.sin(fx * 3.1f) * Math.cos(fy * 2.7f));
                heights[y * side + x] = z;
            }
        }
        for (int y = 0; y <= grid; y++) {
            float fy = (float) y / grid * 2f - 1f;
            for (int x = 0; x <= grid; x++) {
                float fx = (float) x / grid * 2f - 1f;
                float z = heights[y * side + x];
                float dzdx = (height(heights, side, grid, x + 1, y)
                        - height(heights, side, grid, x - 1, y)) * grid * 0.5f;
                float dzdy = (height(heights, side, grid, x, y + 1)
                        - height(heights, side, grid, x, y - 1)) * grid * 0.5f;
                float nx = -dzdx;
                float ny = -dzdy;
                float nz = 1f;
                float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                vertices.put(fx).put(fy).put(z)
                        .put(nx / length).put(ny / length).put(nz / length);
            }
        }
        vertices.position(0);
        ShortBuffer indices = ByteBuffer.allocateDirect(indexCount * Short.BYTES)
                .order(ByteOrder.nativeOrder()).asShortBuffer();
        for (int y = 0; y < grid; y++) {
            for (int x = 0; x < grid; x++) {
                short a = (short) (y * side + x);
                short b = (short) (y * side + x + 1);
                short c = (short) ((y + 1) * side + x);
                short d = (short) ((y + 1) * side + x + 1);
                indices.put(a).put(c).put(b);
                indices.put(b).put(c).put(d);
            }
        }
        indices.position(0);
        return new EngineMesh(grid, vertexCount, indexCount, vertices, indices);
    }

    private static float height(float[] heights, int side, int grid, int x, int y) {
        int cx = Math.max(0, Math.min(grid, x));
        int cy = Math.max(0, Math.min(grid, y));
        return heights[cy * side + cx];
    }
}
