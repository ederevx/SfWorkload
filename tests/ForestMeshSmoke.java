/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Host smoke test for forest geometry, textures and shader sources (not packaged in the APK). */
public final class ForestMeshSmoke {

    private ForestMeshSmoke() {
    }

    public static void main(String[] args) throws IOException {
        int[] grids = {4, 32, 48, 96, 128};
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
                    checkTreeSeams(mesh);
                    checkTreeTriangles(mesh);
                    checkDetailGeometry(mesh);
                    ForestMesh again = ForestMesh.build(grid, branch, seed);
                    checkSame(mesh, again, "build determinism");
                }
            }
        }

        ForestMesh hq = ForestMesh.build(32, 4, 1);
        check(hq.terrainVertexCount == 1089, "HQ terrain vertices");
        check(hq.terrainIndexCount == 6144, "HQ terrain indices");
        check(hq.woodVertexCount == 289, "HQ wood vertices");
        check(hq.woodIndexCount == 1320, "HQ wood indices");
        check(hq.foliageVertexCount == 330, "HQ foliage vertices");
        check(hq.foliageIndexCount == 1050, "HQ foliage indices");

        ForestTextures.Texture bark = ForestTextures.bark(1);
        ForestTextures.Texture ground = ForestTextures.ground(1);
        ForestTextures.Texture foliage = ForestTextures.foliage(1);
        checkTexture(bark, 128, 256, 9);
        checkTexture(ground, 256, 256, 9);
        checkTexture(foliage, 128, 128, 8);
        checkCoverage(foliage);
        checkFoliageMipColors(foliage);
        checkTextureDeterminism(1, 2);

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
                {"leaf.vert", ForestShaders.LEAF_VERTEX},
                {"leaf.frag", ForestShaders.LEAF_FRAGMENT},
        };
        String legacyHashes = ForestShaders.hashes();
        check(legacyHashes.equals(ForestShaders.hashes(false)), "legacy shader hash determinism");
        check(legacyHashes.equals(ForestShaders.hashes()), "legacy shader hash list");
        String enabledHashes = ForestShaders.hashes(true);
        check(enabledHashes.startsWith(legacyHashes + ";"),
                "enabled shader hashes extend legacy list");
        String[] legacyEntries = legacyHashes.split(";");
        check(legacyEntries.length == 12,
                "legacy shader hash entry count " + legacyEntries.length);
        validateShaderEntries(legacyEntries);
        String[] enabledEntries = enabledHashes.split(";");
        check(enabledEntries.length == 14,
                "enabled shader hash entry count " + enabledEntries.length);
        validateShaderEntries(enabledEntries);
        for (String[] shader : shaderList) {
            check(shader[1].startsWith("#version 300 es\n"),
                    shader[0] + " must begin with #version 300 es");
            if (args.length > 0) {
                Path out = Paths.get(args[0], shader[0]);
                Files.createDirectories(out.getParent());
                Files.write(out, shader[1].getBytes(StandardCharsets.UTF_8));
            }
        }

        checkLeafPhysics();

        System.out.println("OK: forest mesh/shader/texture smoke ("
                + grids.length * branches.length * seeds.length + " meshes, "
                + treeCounts.length + " tree counts, " + shaderList.length
                + " shader sources, 3 material textures)");
    }

    private static void validateShaderEntries(String[] entries) {
        for (String entry : entries) {
            String[] pair = entry.split("=");
            check(pair.length == 2 && pair[1].matches("[0-9a-f]{64}"),
                    "shader hash entry format: " + entry);
        }
    }

    private static void checkLeafPhysics() {
        ForestMesh mesh = ForestMesh.build(32, 4, 1);
        int trees = 32;

        ForestLeaves a = new ForestLeaves(512, 2, 12345, mesh, trees);
        ForestLeaves b = new ForestLeaves(512, 2, 12345, mesh, trees);
        stepLeavesRange(a, 1, 60, 2);
        stepLeavesRange(b, 1, 60, 2);
        checkSamePacked(a, b, "independent determinism");
        check(a.stateHash() == b.stateHash(), "independent state hash determinism");
        check(a.stateFinite(), "independent state finite");

        ForestLeaves otherSeed = new ForestLeaves(512, 2, 12346, mesh, trees);
        stepLeavesRange(otherSeed, 1, 60, 2);
        check(a.stateHash() != otherSeed.stateHash(), "different seed must change state");

        for (int count : new int[] {512, 8191}) {
            ForestLeaves one = new ForestLeaves(count, 2, 7, mesh, trees);
            ForestLeaves two = new ForestLeaves(count, 2, 7, mesh, trees);
            ForestLeaves four = new ForestLeaves(count, 2, 7, mesh, trees);
            ForestLeaves reverse = new ForestLeaves(count, 2, 7, mesh, trees);
            for (long seq = 1; seq <= 24; seq++) {
                one.stepSlice(0, 1, seq);
                two.stepSlice(0, 2, seq);
                two.stepSlice(1, 2, seq);
                for (int w = 0; w < 4; w++) {
                    four.stepSlice(w, 4, seq);
                }
                for (int w = 3; w >= 0; w--) {
                    reverse.stepSlice(w, 4, seq);
                }
            }
            checkSamePacked(one, two, "two-worker partition " + count);
            checkSamePacked(one, four, "four-worker partition " + count);
            checkSamePacked(one, reverse, "reverse worker order " + count);
            check(one.stateHash() == two.stateHash()
                            && one.stateHash() == four.stateHash()
                            && one.stateHash() == reverse.stateHash(),
                    "partition state hash " + count);
            check(one.stateFinite(), "partition state finite " + count);
        }

        ForestMesh smallMesh = ForestMesh.build(4, 4, 1);
        ForestLeaves terrain = new ForestLeaves(64, 2, 1, smallMesh, 4);
        checkTerrainInterpolation(terrain, smallMesh);

        ForestLeaves cancelled = new ForestLeaves(512, 2, 1, mesh, trees);
        int[] checks = {0};
        long cancelledHash = cancelled.stepSlice(0, 1, 1, () -> ++checks[0] > 1);
        check(cancelledHash == 0L, "cancelled leaf slice returns zero");
        check(checks[0] >= 2, "cancelled leaf slice checked at a block boundary");

        ForestLeaves fallA = new ForestLeaves(64, 4, 99, mesh, trees);
        ForestLeaves fallB = new ForestLeaves(64, 4, 99, mesh, trees);
        stepLeavesRange(fallA, 1, 600, 2);
        stepLeavesRange(fallB, 1, 600, 2);
        int respawned = 0;
        for (int i = 0; i < 64; i++) {
            check(fallA.generation(i) == fallB.generation(i), "respawn determinism " + i);
            if (fallA.generation(i) > 0) {
                respawned++;
            }
        }
        check(respawned > 0, "expected at least one respawn within 600 callbacks");
        check(fallA.stateHash() == fallB.stateHash(), "respawn state hash determinism");

        ForestLeaves boundary = new ForestLeaves(256, 2, 3, mesh, trees);
        ForestLeaves oneShot = new ForestLeaves(256, 2, 3, mesh, trees);
        stepLeavesRange(boundary, 1, 300, 2);
        stepLeavesRange(boundary, 301, 600, 2);
        stepLeavesRange(oneShot, 1, 600, 2);
        checkSamePacked(boundary, oneShot, "warmup boundary continuity");
        check(boundary.stateHash() == oneShot.stateHash(), "warmup boundary state hash");

        int[] substepList = {2, 4, 8};
        long[] substepHashes = new long[substepList.length];
        for (int idx = 0; idx < substepList.length; idx++) {
            int substeps = substepList[idx];
            ForestLeaves sim = new ForestLeaves(128, substeps, 5, mesh, trees);
            float expectedInterval = 1f / ForestLeaves.SIMULATION_HZ;
            check(Math.abs(sim.testStepDt() * substeps - expectedInterval) < 1e-7f,
                    "substeps advance one 60 Hz interval: " + substeps);
            stepLeavesRange(sim, 1, 20, 2);
            check(sim.stateFinite(), "substep state finite " + substeps);
            substepHashes[idx] = sim.stateHash();
        }
        check(substepHashes[0] != substepHashes[1]
                        && substepHashes[1] != substepHashes[2]
                        && substepHashes[0] != substepHashes[2],
                "different substep resolutions produce distinct state");

        ForestLeaves max = new ForestLeaves(16384, 8, 1, mesh, trees);
        check(max.count() == 16384, "maximum leaf count");
        check(max.instanceData().length == 16384 * ForestLeaves.INSTANCE_FLOATS,
                "maximum leaf instance array");
        stepLeaves(max, 4, 1);
        check(max.stateFinite(), "maximum leaf state finite");

        final int fullCount = 8192;
        final int fullSubsteps = 2;
        ForestLeaves full = new ForestLeaves(fullCount, fullSubsteps, 1, mesh, trees);
        stepLeavesRange(full, 1, 2100, 2);
        check(full.stateFinite(), "full 2100-callback state finite");
        long integrations = (long) fullCount * fullSubsteps * 2100L;
        System.out.println("OK: leaf physics full-run stateHash="
                + Long.toHexString(full.stateHash()) + " integrations=" + integrations
                + " respawnGenerationSum=" + generationSum(full));
    }

    private static void stepLeaves(ForestLeaves leaves, int workers, long sequence) {
        for (int w = 0; w < workers; w++) {
            leaves.stepSlice(w, workers, sequence);
        }
    }

    private static void stepLeavesRange(ForestLeaves leaves, long firstSequence,
            long lastSequence, int workers) {
        for (long seq = firstSequence; seq <= lastSequence; seq++) {
            stepLeaves(leaves, workers, seq);
        }
    }

    private static void checkSamePacked(ForestLeaves a, ForestLeaves b, String label) {
        float[] pa = a.instanceData();
        float[] pb = b.instanceData();
        check(pa.length == pb.length, label + " packed length");
        for (int i = 0; i < pa.length; i++) {
            check(Float.floatToIntBits(pa[i]) == Float.floatToIntBits(pb[i]),
                    label + " packed differs at " + i);
        }
    }

    private static long generationSum(ForestLeaves leaves) {
        long total = 0L;
        for (int i = 0; i < leaves.count(); i++) {
            total += leaves.generation(i);
        }
        return total;
    }

    private static void checkTerrainInterpolation(ForestLeaves sim, ForestMesh mesh) {
        int grid = mesh.grid;
        float extent = ForestMesh.TERRAIN_HALF_EXTENT;
        float cell = 2f * extent / grid;
        int side = grid + 1;
        for (int iz = 0; iz <= grid; iz++) {
            for (int ix = 0; ix <= grid; ix++) {
                float x = -extent + ix * cell;
                float z = -extent + iz * cell;
                float expected = mesh.terrainVertices.get(
                        (iz * side + ix) * ForestMesh.TERRAIN_FLOATS + 1);
                check(Math.abs(sim.terrainHeight(x, z) - expected) <= 1e-5f,
                        "terrain vertex height mismatch at " + ix + "," + iz);
            }
        }
        int ix = 1;
        int iz = 2;
        float a = mesh.terrainVertices.get(
                (iz * side + ix) * ForestMesh.TERRAIN_FLOATS + 1);
        float b = mesh.terrainVertices.get(
                (iz * side + ix + 1) * ForestMesh.TERRAIN_FLOATS + 1);
        float c = mesh.terrainVertices.get(
                ((iz + 1) * side + ix) * ForestMesh.TERRAIN_FLOATS + 1);
        float d = mesh.terrainVertices.get(
                ((iz + 1) * side + ix + 1) * ForestMesh.TERRAIN_FLOATS + 1);
        float x0 = -extent + ix * cell;
        float z0 = -extent + iz * cell;
        float u = 0.25f;
        float v = 0.25f;
        float expectedLow = a + u * (b - a) + v * (c - a);
        check(Math.abs(sim.terrainHeight(x0 + u * cell, z0 + v * cell) - expectedLow)
                <= 1e-4f, "terrain lower triangle interior");
        u = 0.7f;
        v = 0.6f;
        float expectedHigh = d + (1f - u) * (c - d) + (1f - v) * (b - d);
        check(Math.abs(sim.terrainHeight(x0 + u * cell, z0 + v * cell) - expectedHigh)
                <= 1e-4f, "terrain upper triangle interior");
    }

    private static void checkTreeSeams(ForestMesh mesh) {
        int treeStride = ForestMesh.TREE_FLOATS;
        for (int r = 0; r <= ForestMesh.TRUNK_RINGS; r++) {
            int a = r * (ForestMesh.TRUNK_RADIAL + 1);
            int b = a + ForestMesh.TRUNK_RADIAL;
            checkSameVertex(mesh.woodVertices, treeStride, a, b, "trunk seam r=" + r);
        }
        int trunkVertices = (ForestMesh.TRUNK_RINGS + 1) * (ForestMesh.TRUNK_RADIAL + 1);
        for (int branch = 0; branch < mesh.branches; branch++) {
            for (int r = 0; r <= ForestMesh.BRANCH_RINGS; r++) {
                int a = trunkVertices
                        + branch * (ForestMesh.BRANCH_RINGS + 1) * (ForestMesh.BRANCH_RADIAL + 1)
                        + r * (ForestMesh.BRANCH_RADIAL + 1);
                int b = a + ForestMesh.BRANCH_RADIAL;
                checkSameVertex(mesh.woodVertices, treeStride, a, b,
                        "branch seam b=" + branch + " r=" + r);
            }
        }
        int coreVertices = (ForestMesh.CLUSTER_STACKS + 1) * (ForestMesh.CLUSTER_SLICES + 1);
        int clusterVertices = coreVertices + ForestMesh.CARDS_PER_CLUSTER * 4;
        for (int c = 0; c <= mesh.branches; c++) {
            int base = c * clusterVertices;
            for (int s = 0; s <= ForestMesh.CLUSTER_STACKS; s++) {
                int a = base + s * (ForestMesh.CLUSTER_SLICES + 1);
                int b = a + ForestMesh.CLUSTER_SLICES;
                checkSameVertex(mesh.foliageVertices, treeStride, a, b,
                        "core seam c=" + c + " s=" + s);
                if (s == 0 || s == ForestMesh.CLUSTER_STACKS) {
                    for (int k = 1; k <= ForestMesh.CLUSTER_SLICES; k++) {
                        checkSameVertex(mesh.foliageVertices, treeStride, a, a + k,
                                "pole coincidence c=" + c + " s=" + s + " k=" + k);
                    }
                }
            }
        }
    }

    private static void checkSameVertex(FloatBuffer vertices, int stride, int a, int b,
            String label) {
        for (int i = 0; i < 6; i++) {
            float va = vertices.get(a * stride + i);
            float vb = vertices.get(b * stride + i);
            check(Math.abs(va - vb) <= 1e-6f,
                    label + " component " + i + " differs: " + va + " vs " + vb);
        }
    }

    private static void checkTreeTriangles(ForestMesh mesh) {
        checkBufferTriangles(mesh.woodVertices, mesh.woodIndices, "wood");
        checkBufferTriangles(mesh.foliageVertices, mesh.foliageIndices, "foliage");
    }

    private static void checkBufferTriangles(FloatBuffer vertices, ShortBuffer indices,
            String label) {
        int stride = ForestMesh.TREE_FLOATS;
        ShortBuffer copy = indices.duplicate();
        copy.position(0);
        check(copy.capacity() % 3 == 0, label + " triangle index count");
        while (copy.hasRemaining()) {
            int a = copy.get() & 0xffff;
            int b = copy.get() & 0xffff;
            int c = copy.get() & 0xffff;
            float material = vertices.get(a * stride + 7);
            check(material == vertices.get(b * stride + 7)
                            && material == vertices.get(c * stride + 7),
                    label + " triangle material mismatch");
            double ax = vertices.get(a * stride) - vertices.get(b * stride);
            double ay = vertices.get(a * stride + 1) - vertices.get(b * stride + 1);
            double az = vertices.get(a * stride + 2) - vertices.get(b * stride + 2);
            double bx = vertices.get(a * stride) - vertices.get(c * stride);
            double by = vertices.get(a * stride + 1) - vertices.get(c * stride + 1);
            double bz = vertices.get(a * stride + 2) - vertices.get(c * stride + 2);
            double nx = ay * bz - az * by;
            double ny = az * bx - ax * bz;
            double nz = ax * by - ay * bx;
            double area2 = StrictMath.sqrt(nx * nx + ny * ny + nz * nz);
            check(area2 > 1e-12, label + " degenerate triangle");
            double vnx = nx / area2;
            double vny = ny / area2;
            double vnz = nz / area2;
            for (int id : new int[] {a, b, c}) {
                double dot = vnx * vertices.get(id * stride + 3)
                        + vny * vertices.get(id * stride + 4)
                        + vnz * vertices.get(id * stride + 5);
                check(dot > 0.0, label + " triangle winding against normal dot=" + dot);
            }
        }
    }

    private static void checkDetailGeometry(ForestMesh mesh) {
        int stride = ForestMesh.TREE_FLOATS;
        FloatBuffer wood = mesh.woodVertices;
        for (int i = 0; i < mesh.woodVertexCount; i++) {
            check(wood.get(i * stride + 7) == 0f, "wood material id");
            check(wood.get(i * stride + 10) == 0f && wood.get(i * stride + 11) == 0f
                    && wood.get(i * stride + 12) == 0f, "wood detail delta");
        }
        int coreVertices = (ForestMesh.CLUSTER_STACKS + 1) * (ForestMesh.CLUSTER_SLICES + 1);
        int clusterVertices = coreVertices + ForestMesh.CARDS_PER_CLUSTER * 4;
        FloatBuffer foliage = mesh.foliageVertices;
        for (int c = 0; c <= mesh.branches; c++) {
            int base = c * clusterVertices;
            for (int i = 0; i < coreVertices; i++) {
                int o = (base + i) * stride;
                check(foliage.get(o + 7) == 1f + c, "core material id cluster " + c);
                check(foliage.get(o + 10) == 0f && foliage.get(o + 11) == 0f
                        && foliage.get(o + 12) == 0f, "core detail delta cluster " + c);
            }
            for (int card = 0; card < ForestMesh.CARDS_PER_CLUSTER; card++) {
                int cardBase = base + coreVertices + card * 4;
                float attachX = Float.NaN;
                float attachY = Float.NaN;
                float attachZ = Float.NaN;
                for (int corner = 0; corner < 4; corner++) {
                    int o = (cardBase + corner) * stride;
                    check(foliage.get(o + 7) == -(1f + c),
                            "card material id cluster " + c + " card " + card);
                    float px = foliage.get(o) - foliage.get(o + 10);
                    float py = foliage.get(o + 1) - foliage.get(o + 11);
                    float pz = foliage.get(o + 2) - foliage.get(o + 12);
                    if (corner == 0) {
                        attachX = px;
                        attachY = py;
                        attachZ = pz;
                    } else {
                        check(Math.abs(px - attachX) <= 1e-5f
                                        && Math.abs(py - attachY) <= 1e-5f
                                        && Math.abs(pz - attachZ) <= 1e-5f,
                                "card attachment reconstruction");
                    }
                }
                double dx = foliage.get((cardBase + 1) * stride) - attachX;
                double dy = foliage.get((cardBase + 1) * stride + 1) - attachY;
                double dz = foliage.get((cardBase + 1) * stride + 2) - attachZ;
                check(dx * dx + dy * dy + dz * dz > 1e-12, "card detail delta nonzero");
            }
        }
    }

    private static void checkTexture(ForestTextures.Texture texture, int width, int height,
            int levels) {
        check(texture.width == width && texture.height == height, "texture dimensions");
        check(texture.levels.length == levels,
                "texture mip levels " + texture.levels.length + " != " + levels);
        for (int level = 0; level < levels; level++) {
            int w = Math.max(1, width >> level);
            int h = Math.max(1, height >> level);
            ByteBuffer buffer = texture.levels[level];
            check(buffer.isDirect(), "texture level direct");
            check(buffer.position() == 0, "texture level position");
            check(buffer.capacity() == w * h * 4,
                    "texture level capacity " + buffer.capacity() + " != " + (w * h * 4));
        }
    }

    private static void checkCoverage(ForestTextures.Texture texture) {
        double base = coverage(texture.levels[0]);
        check(base > 0.20 && base < 0.90, "foliage base coverage outside bounds: " + base);
        int baseWidth = texture.width;
        int baseHeight = texture.height;
        for (int level = 1; level < texture.levels.length; level++) {
            int w = Math.max(1, baseWidth >> level);
            int h = Math.max(1, baseHeight >> level);
            if (w >= 8 && h >= 8) {
                double here = coverage(texture.levels[level]);
                check(Math.abs(here - base) <= 0.08,
                        "foliage mip coverage level " + level + ": " + here + " vs " + base);
            }
        }
    }

    private static void checkFoliageMipColors(ForestTextures.Texture texture) {
        int width = texture.width;
        int height = texture.height;
        ByteBuffer base = texture.levels[0];
        ByteBuffer mip1 = texture.levels[1];
        int mipWidth = Math.max(1, width >> 1);
        int mipHeight = Math.max(1, height >> 1);
        for (int y = 0; y < mipHeight; y++) {
            for (int x = 0; x < mipWidth; x++) {
                int x0 = Math.min(width - 1, x * 2);
                int x1 = Math.min(width - 1, x * 2 + 1);
                int y0 = Math.min(height - 1, y * 2);
                int y1 = Math.min(height - 1, y * 2 + 1);
                int[] xs = {x0, x1};
                int[] ys = {y0, y1};
                double wr = 0.0;
                double wg = 0.0;
                double wb = 0.0;
                double wa = 0.0;
                double ur = 0.0;
                double ug = 0.0;
                double ub = 0.0;
                for (int yi = 0; yi < 2; yi++) {
                    for (int xi = 0; xi < 2; xi++) {
                        int o = (ys[yi] * width + xs[xi]) * 4;
                        int r = base.get(o) & 0xff;
                        int g = base.get(o + 1) & 0xff;
                        int b = base.get(o + 2) & 0xff;
                        int a = base.get(o + 3) & 0xff;
                        wr += r * (double) a;
                        wg += g * (double) a;
                        wb += b * (double) a;
                        ur += r;
                        ug += g;
                        ub += b;
                        wa += a;
                    }
                }
                int out = (y * mipWidth + x) * 4;
                int mr = mip1.get(out) & 0xff;
                int mg = mip1.get(out + 1) & 0xff;
                int mb = mip1.get(out + 2) & 0xff;
                double er = wa > 0.0 ? wr / wa : ur * 0.25;
                double eg = wa > 0.0 ? wg / wa : ug * 0.25;
                double eb = wa > 0.0 ? wb / wa : ub * 0.25;
                check(Math.abs(mr - er) <= 1.0,
                        "foliage mip1 red mismatch at " + x + "," + y + ": " + mr + " vs " + er);
                check(Math.abs(mg - eg) <= 1.0,
                        "foliage mip1 green mismatch at " + x + "," + y + ": " + mg + " vs " + eg);
                check(Math.abs(mb - eb) <= 1.0,
                        "foliage mip1 blue mismatch at " + x + "," + y + ": " + mb + " vs " + eb);
            }
        }
        int[] min = {255, 255, 255};
        int[] max = {0, 0, 0};
        for (int i = 0; i < width * height; i++) {
            int o = i * 4;
            for (int c = 0; c < 3; c++) {
                int v = base.get(o + c) & 0xff;
                min[c] = Math.min(min[c], v);
                max[c] = Math.max(max[c], v);
            }
        }
        for (int level = 1; level < texture.levels.length; level++) {
            int w = Math.max(1, width >> level);
            int h = Math.max(1, height >> level);
            ByteBuffer levelBuffer = texture.levels[level];
            for (int i = 0; i < w * h; i++) {
                int o = i * 4;
                for (int c = 0; c < 3; c++) {
                    int v = levelBuffer.get(o + c) & 0xff;
                    check(v >= min[c] - 1 && v <= max[c] + 1,
                            "foliage mip" + level + " channel " + c + " outside base extrema: "
                                    + v + " not in [" + min[c] + "," + max[c] + "]");
                }
            }
        }
    }

    private static double coverage(ByteBuffer buffer) {
        int pixels = buffer.capacity() / 4;
        int count = 0;
        ByteBuffer copy = buffer.duplicate();
        copy.position(0);
        for (int i = 0; i < pixels; i++) {
            copy.get();
            copy.get();
            copy.get();
            int alpha = copy.get() & 0xff;
            if (alpha / 255f >= ForestTextures.LEAF_CUTOFF) {
                count++;
            }
        }
        return (double) count / pixels;
    }

    private static void checkTextureDeterminism(int seed, int otherSeed) {
        checkSameTexture(ForestTextures.bark(seed), ForestTextures.bark(seed), "bark determinism");
        checkSameTexture(ForestTextures.ground(seed), ForestTextures.ground(seed),
                "ground determinism");
        checkSameTexture(ForestTextures.foliage(seed), ForestTextures.foliage(seed),
                "foliage determinism");
        checkDifferentTexture(ForestTextures.bark(seed), ForestTextures.bark(otherSeed), "bark");
        checkDifferentTexture(ForestTextures.ground(seed), ForestTextures.ground(otherSeed),
                "ground");
        checkDifferentTexture(ForestTextures.foliage(seed), ForestTextures.foliage(otherSeed),
                "foliage");
    }

    private static void checkSameTexture(ForestTextures.Texture a, ForestTextures.Texture b,
            String label) {
        check(a.levels.length == b.levels.length, label + " level count");
        for (int level = 0; level < a.levels.length; level++) {
            ByteBuffer ca = a.levels[level].duplicate();
            ByteBuffer cb = b.levels[level].duplicate();
            ca.position(0);
            cb.position(0);
            check(ca.capacity() == cb.capacity(), label + " capacity level " + level);
            while (ca.hasRemaining()) {
                check(ca.get() == cb.get(), label + " differs at level " + level);
            }
        }
    }

    private static void checkDifferentTexture(ForestTextures.Texture a, ForestTextures.Texture b,
            String label) {
        ByteBuffer ca = a.levels[0].duplicate();
        ByteBuffer cb = b.levels[0].duplicate();
        ca.position(0);
        cb.position(0);
        boolean differs = false;
        while (ca.hasRemaining()) {
            if (ca.get() != cb.get()) {
                differs = true;
                break;
            }
        }
        check(differs, label + " ignores seed");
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
