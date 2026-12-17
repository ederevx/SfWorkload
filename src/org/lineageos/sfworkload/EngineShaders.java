/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** GLSL ES 3.00 sources and deterministic hashes for the engine_gles3 payload. */
final class EngineShaders {

    private EngineShaders() {
    }

    static final String SCENE_VERTEX =
            "#version 300 es\n"
            + "uniform mat4 uMvp;\n"
            + "uniform vec4 uInstance;\n"
            + "uniform float uTime;\n"
            + "uniform float uSequence;\n"
            + "layout(location = 0) in vec3 aPosition;\n"
            + "layout(location = 1) in vec3 aNormal;\n"
            + "out vec3 vNormal;\n"
            + "out vec3 vPosition;\n"
            + "void main() {\n"
            + "  float c = cos(uInstance.w);\n"
            + "  float s = sin(uInstance.w);\n"
            + "  vec3 p = vec3(aPosition.x * c - aPosition.z * s, aPosition.y,\n"
            + "                aPosition.x * s + aPosition.z * c);\n"
            + "  p = p * 0.32 + vec3(uInstance.x * 1.1, uInstance.y * 1.1, uInstance.z * 0.8);\n"
            + "  vec3 n = vec3(aNormal.x * c - aNormal.z * s, aNormal.y,\n"
            + "                aNormal.x * s + aNormal.z * c);\n"
            + "  float wave = sin(uTime * 1.7 + uSequence * 0.013\n"
            + "                   + aPosition.x * 3.0 + aPosition.y * 2.3);\n"
            + "  p += normalize(n) * (0.06 * wave);\n"
            + "  gl_Position = uMvp * vec4(p, 1.0);\n"
            + "  vPosition = p;\n"
            + "  vNormal = normalize(n);\n"
            + "}\n";

    static final String SCENE_FRAGMENT =
            "#version 300 es\n"
            + "precision highp float;\n"
            + "in vec3 vNormal;\n"
            + "in vec3 vPosition;\n"
            + "uniform float uTime;\n"
            + "uniform int uIterations;\n"
            + "uniform float uSequence;\n"
            + "uniform float uChecksum;\n"
            + "out vec4 outColor;\n"
            + "float noise3(vec3 p) {\n"
            + "  p = fract(p * 0.3183099 + 0.1);\n"
            + "  p *= 17.0;\n"
            + "  return fract(p.x * p.y * p.z * (p.x + p.y + p.z));\n"
            + "}\n"
            + "void main() {\n"
            + "  vec3 n = normalize(vNormal);\n"
            + "  vec3 c = vec3(0.0);\n"
            + "  for (int i = 0; i < 64; ++i) {\n"
            + "    if (i >= uIterations) break;\n"
            + "    float k = float(i) + uTime + uSequence * 0.001;\n"
            + "    vec3 l = normalize(vec3(sin(k * 0.71), cos(k * 0.53), 1.0 + 0.25 * sin(k)));\n"
            + "    float diff = max(dot(n, l), 0.0);\n"
            + "    float spec = pow(max(dot(reflect(-l, n),\n"
            + "                 normalize(vec3(0.0, 0.0, 4.0) - vPosition)), 0.0), 16.0);\n"
            + "    c += vec3(diff, spec, diff * spec);\n"
            + "    n = normalize(n + 0.012 * l);\n"
            + "  }\n"
            + "  float noise = noise3(vec3(vPosition.xy * 4.0 + vPosition.z,\n"
            + "                      uTime * 0.31 + uSequence * 0.017));\n"
            + "  c += vec3(noise * 0.18);\n"
            + "  c *= 0.9 + 0.1 * sin(uChecksum * 0.001 + uSequence * 0.01);\n"
            + "  outColor = vec4(c / float(max(uIterations, 1)), 1.0);\n"
            + "}\n";

    static final String FINAL_VERTEX =
            "#version 300 es\n"
            + "layout(location = 0) in vec2 aPos;\n"
            + "out vec2 vUv;\n"
            + "void main() {\n"
            + "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
            + "  vUv = aPos * 0.5 + 0.5;\n"
            + "}\n";

    static final String FINAL_FRAGMENT =
            "#version 300 es\n"
            + "precision highp float;\n"
            + "in vec2 vUv;\n"
            + "uniform sampler2D uTex;\n"
            + "uniform float uTime;\n"
            + "uniform float uChecksum;\n"
            + "out vec4 outColor;\n"
            + "void main() {\n"
            + "  vec3 c = texture(uTex, vUv).rgb;\n"
            + "  float pulse = 0.9 + 0.1 * sin(uTime * 0.7 + uChecksum * 0.001);\n"
            + "  outColor = vec4(c * pulse, 1.0);\n"
            + "}\n";

    static String hashes() {
        return "scene_vertex=" + sha256(SCENE_VERTEX)
                + ";scene_fragment=" + sha256(SCENE_FRAGMENT)
                + ";final_vertex=" + sha256(FINAL_VERTEX)
                + ";final_fragment=" + sha256(FINAL_FRAGMENT);
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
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
}
