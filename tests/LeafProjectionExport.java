/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Host-side falling-leaf position density diagnostic (not a device render). */
public final class LeafProjectionExport {

    private static final int SIZE = 512;

    private LeafProjectionExport() {
    }

    public static void main(String[] args) throws IOException {
        Path out = Paths.get(args[0]);
        Files.createDirectories(out);
        ForestMesh mesh = ForestMesh.build(32, 4, 1);
        ForestLeaves leaves = new ForestLeaves(8192, 4, 1, mesh, 32);
        for (long seq = 1; seq <= 2100; seq++) {
            leaves.stepSlice(0, 2, seq);
            leaves.stepSlice(1, 2, seq);
            if (seq == 300 || seq == 2100) {
                Path path = out.resolve("leaf-projection-p4-seq" + seq + ".pgm");
                writeProjection(path, leaves);
                System.out.println("leaf projection seq=" + seq
                        + " stateHash=" + Long.toHexString(leaves.stateHash())
                        + " respawnGenerationSum=" + generationSum(leaves));
            }
        }
    }

    private static void writeProjection(Path path, ForestLeaves leaves) throws IOException {
        int[] bins = new int[SIZE * SIZE];
        float[] data = leaves.instanceData();
        float extent = ForestMesh.TERRAIN_HALF_EXTENT;
        for (int i = 0; i < leaves.count(); i++) {
            int o = i * ForestLeaves.INSTANCE_FLOATS;
            int px = (int) ((data[o] + extent) / (2f * extent) * (SIZE - 1));
            int py = (int) ((data[o + 2] + extent) / (2f * extent) * (SIZE - 1));
            if (px < 0) {
                px = 0;
            } else if (px >= SIZE) {
                px = SIZE - 1;
            }
            if (py < 0) {
                py = 0;
            } else if (py >= SIZE) {
                py = SIZE - 1;
            }
            bins[py * SIZE + px]++;
        }
        int max = 0;
        for (int bin : bins) {
            if (bin > max) {
                max = bin;
            }
        }
        byte[] body = new byte[SIZE * SIZE];
        double denom = Math.log1p(max);
        for (int i = 0; i < bins.length; i++) {
            double v = Math.log1p(bins[i]) / denom;
            body[i] = (byte) Math.round(v * 255.0);
        }
        byte[] header = ("P5\n" + SIZE + " " + SIZE + "\n255\n")
                .getBytes(StandardCharsets.US_ASCII);
        byte[] all = new byte[header.length + body.length];
        System.arraycopy(header, 0, all, 0, header.length);
        System.arraycopy(body, 0, all, header.length, body.length);
        Files.write(path, all);
    }

    private static long generationSum(ForestLeaves leaves) {
        long total = 0L;
        for (int i = 0; i < leaves.count(); i++) {
            total += leaves.generation(i);
        }
        return total;
    }
}
