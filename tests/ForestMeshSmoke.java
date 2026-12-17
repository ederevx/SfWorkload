/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Host smoke test for forest geometry and shader sources (not packaged in the APK). */
public final class ForestMeshSmoke {

    private ForestMeshSmoke() {
    }

    public static void main(String[] args) throws IOException {
        int[] grids = {4, 48, 96, 128};
        int[] branches = {2, 4, 6, 8};
        int[] seeds = {0, 1, 12345};
        for (int grid : grids) {
            for (int branch : branches) {
                for (int seed : seeds) {
                    ForestMesh mesh = ForestMesh.build(grid, branch, seed);
                    check(mesh.grid == grid && mesh.branches == branch, "grid/branches fields");
                    check(mesh.terrainVertexCount == ForestMesh.terrainVertexCount(grid),
                            "terrain vertex formula");
                    check(mesh.terrainIndexCount == ForestMesh.terrainIndexCount(grid),
                            "terrain index formula");
                    check(mesh.woodVertexCount == ForestMesh.woodVertexCount(branch),
                            "wood vertex formula");
                    check(mesh.woodIndexCount == ForestMesh.woodIndexCount(branch),
                            "wood index formula");
                    check(mesh.foliageVertexCount == ForestMesh.foliageVertexCount(branch),
                            "foliage vertex formula");
                    check(mesh.foliageIndexCount == ForestMesh.foliageIndexCount(branch),
                            "foliage index formula");
                    validateMesh(mesh);
                    ForestMesh again = ForestMesh.build(grid, branch, seed);
                    checkSame(mesh, again, "build determinism");
                }
            }
        }

        float[] samples = {-24f, -3.5f, 0f, 7.25f, 24f};
        for (float x : samples) {
            for (float z : samples) {
                float h1 = ForestMesh.heightAt(x, z, 12345);
                float h2 = ForestMesh.heightAt(x, z, 12345);
                check(Float.floatToIntBits(h1) == Float.floatToIntBits(h2),
                        "heightAt determinism");
                check(Float.isFinite(h1), "heightAt finite");
            }
        }

        int[] treeCounts = {4, 48, 128, 256};
        for (int n : treeCounts) {
            float[] first = new float[n * ForestMesh.INSTANCE_FLOATS];
            float[] second = new float[n * ForestMesh.INSTANCE_FLOATS];
            for (int i = 0; i < n; i++) {
                ForestMesh.fillTree(first, i, n, 12345, 1L);
                ForestMesh.fillTree(second, i, n, 12345, 2L);
            }
            int cols = (int) Math.ceil(Math.sqrt(n));
            float cell = 2f * ForestMesh.TERRAIN_HALF_EXTENT * 0.86f / cols;
            for (int i = 0; i < n; i++) {
                int o = i * ForestMesh.INSTANCE_FLOATS;
                float x = first[o];
                float z = first[o + 2];
                check(Math.abs(x) <= ForestMesh.TERRAIN_HALF_EXTENT,
                        "tree x within bounds: " + x);
                check(Math.abs(z) <= ForestMesh.TERRAIN_HALF_EXTENT,
                        "tree z within bounds: " + z);
                check(Float.floatToIntBits(first[o + 1])
                                == Float.floatToIntBits(ForestMesh.heightAt(x, z, 12345)),
                        "tree root height matches heightAt");
                for (int j = 0; j < ForestMesh.INSTANCE_FLOATS; j++) {
                    if (j == 6) {
                        continue;
                    }
                    check(Float.floatToIntBits(first[o + j])
                                    == Float.floatToIntBits(second[o + j]),
                            "only wind phase changes with sequence (index " + j + ")");
                }
                check(Float.isFinite(first[o + 6]), "wind phase finite");
            }
            for (int i = 0; i < n; i++) {
                for (int j = i + 1; j < n; j++) {
                    float dx = first[i * ForestMesh.INSTANCE_FLOATS]
                            - first[j * ForestMesh.INSTANCE_FLOATS];
                    float dz = first[i * ForestMesh.INSTANCE_FLOATS + 2]
                            - first[j * ForestMesh.INSTANCE_FLOATS + 2];
                    float dist = (float) Math.sqrt(dx * dx + dz * dz);
                    check(dist >= 0.15f * cell,
                            "tree spacing " + dist + " < " + 0.15f * cell);
                }
            }
        }

        String[][] shaderList = {
                {"shadow_terrain.vert", ForestShaders.SHADOW_TERRAIN_VERTEX},
                {"shadow_terrain.frag", ForestShaders.SHADOW_TERRAIN_FRAGMENT},
                {"shadow_tree.vert", ForestShaders.SHADOW_TREE_VERTEX},
                {"shadow_tree.frag", ForestShaders.SHADOW_TREE_FRAGMENT},
                {"terrain.vert", ForestShaders.TERRAIN_VERTEX},
                {"terrain.frag", ForestShaders.TERRAIN_FRAGMENT},
                {"tree.vert", ForestShaders.TREE_VERTEX},
                {"tree.frag", ForestShaders.TREE_FRAGMENT},
                {"sky.vert", ForestShaders.SKY_VERTEX},
                {"sky.frag", ForestShaders.SKY_FRAGMENT},
                {"post.vert", ForestShaders.POST_VERTEX},
                {"post.frag", ForestShaders.POST_FRAGMENT},
        };
        String hashes = ForestShaders.hashes();
        check(hashes.equals(ForestShaders.hashes()), "shader hash determinism");
        String[] entries = hashes.split(";");
        check(entries.length == 12, "shader hash entry count " + entries.length);
        for (int i = 0; i < shaderList.length; i++) {
            String source = shaderList[i][1];
            check(source.startsWith("#version 300 es\n"),
                    shaderList[i][0] + " must begin with #version 300 es");
            check(entries[i].contains("="), "shader hash name=value");
            if (args.length > 0) {
                Path out = Paths.get(args[0], shaderList[i][0]);
                Files.createDirectories(out.getParent());
                Files.write(out, source.getBytes(StandardCharsets.UTF_8));
            }
        }

        System.out.println("OK: forest mesh/shader smoke (" + grids.length * branches.length
                * seeds.length + " meshes, " + treeCounts.length + " tree counts, "
                + shaderList.length + " shader sources)");
    }

    private static void validateMesh(ForestMesh mesh) {
        checkFinite(mesh.terrainVertices, "terrain vertices");
        checkFinite(mesh.woodVertices, "wood vertices");
        checkFinite(mesh.foliageVertices, "foliage vertices");
        checkNormals(mesh.terrainVertices, ForestMesh.TERRAIN_FLOATS,
                mesh.terrainVertexCount, "terrain normals");
        checkNormals(mesh.woodVertices, ForestMesh.TREE_FLOATS,
                mesh.woodVertexCount, "wood normals");
        checkNormals(mesh.foliageVertices, ForestMesh.TREE_FLOATS,
                mesh.foliageVertexCount, "foliage normals");
        checkIndices(mesh.terrainIndices, mesh.terrainVertexCount, "terrain indices");
        checkIndices(mesh.woodIndices, mesh.woodVertexCount, "wood indices");
        checkIndices(mesh.foliageIndices, mesh.foliageVertexCount, "foliage indices");
    }

    private static void checkFinite(FloatBuffer buffer, String label) {
        FloatBuffer copy = buffer.duplicate();
        copy.position(0);
        while (copy.hasRemaining()) {
            float value = copy.get();
            check(Float.isFinite(value), label + " non-finite value " + value);
        }
    }

    private static void checkNormals(FloatBuffer buffer, int stride, int vertexCount,
            String label) {
        FloatBuffer copy = buffer.duplicate();
        copy.position(0);
        for (int i = 0; i < vertexCount; i++) {
            int base = i * stride;
            float nx = copy.get(base + 3);
            float ny = copy.get(base + 4);
            float nz = copy.get(base + 5);
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            check(Math.abs(len - 1f) < 1e-3f, label + " length " + len + " at " + i);
        }
    }

    private static void checkIndices(ShortBuffer buffer, int vertexCount, String label) {
        ShortBuffer copy = buffer.duplicate();
        copy.position(0);
        while (copy.hasRemaining()) {
            int index = copy.get() & 0xffff;
            check(index < vertexCount, label + " index " + index + " >= " + vertexCount);
            check(index <= 65535, label + " index exceeds 16-bit range");
        }
    }

    private static void checkSame(ForestMesh a, ForestMesh b, String label) {
        checkBuffers(a.terrainVertices, b.terrainVertices, label + " terrain vertices");
        checkBuffers(a.terrainIndices, b.terrainIndices, label + " terrain indices");
        checkBuffers(a.woodVertices, b.woodVertices, label + " wood vertices");
        checkBuffers(a.woodIndices, b.woodIndices, label + " wood indices");
        checkBuffers(a.foliageVertices, b.foliageVertices, label + " foliage vertices");
        checkBuffers(a.foliageIndices, b.foliageIndices, label + " foliage indices");
    }

    private static void checkBuffers(FloatBuffer a, FloatBuffer b, String label) {
        check(a.capacity() == b.capacity(), label + " capacity");
        FloatBuffer ca = a.duplicate();
        FloatBuffer cb = b.duplicate();
        ca.position(0);
        cb.position(0);
        for (int i = 0; i < ca.capacity(); i++) {
            check(Float.floatToIntBits(ca.get(i)) == Float.floatToIntBits(cb.get(i)),
                    label + " differs at " + i);
        }
    }

    private static void checkBuffers(ShortBuffer a, ShortBuffer b, String label) {
        check(a.capacity() == b.capacity(), label + " capacity");
        ShortBuffer ca = a.duplicate();
        ShortBuffer cb = b.duplicate();
        ca.position(0);
        cb.position(0);
        for (int i = 0; i < ca.capacity(); i++) {
            check(ca.get(i) == cb.get(i), label + " differs at " + i);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
