/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** GLSL ES 3.00 forest scene sources and deterministic hashes for the forest_gles3 payload. */
final class ForestShaders {

    private ForestShaders() {
    }

    private static final String FRAG_PRECISION =
            "precision highp float;\n"
            + "precision highp int;\n"
            + "precision highp sampler2DShadow;   // REQUIRED: no default precision in ES 3.00\n";

    private static final String NOISE =
            "float hash13(vec3 p) {\n"
            + "  p = fract(p * 0.1031);\n"
            + "  p += dot(p, p.zyx + 31.32);\n"
            + "  return fract((p.x + p.y) * p.z);\n"
            + "}\n"
            + "float vnoise(vec3 p) {\n"
            + "  vec3 i = floor(p);\n"
            + "  vec3 f = fract(p);\n"
            + "  f = f * f * (3.0 - 2.0 * f);\n"
            + "  float a = hash13(i);\n"
            + "  float b = hash13(i + vec3(1.0, 0.0, 0.0));\n"
            + "  float c = hash13(i + vec3(0.0, 1.0, 0.0));\n"
            + "  float d = hash13(i + vec3(1.0, 1.0, 0.0));\n"
            + "  float e = hash13(i + vec3(0.0, 0.0, 1.0));\n"
            + "  float g = hash13(i + vec3(1.0, 0.0, 1.0));\n"
            + "  float h = hash13(i + vec3(0.0, 1.0, 1.0));\n"
            + "  float k = hash13(i + vec3(1.0, 1.0, 1.0));\n"
            + "  return mix(mix(mix(a, b, f.x), mix(c, d, f.x), f.y),\n"
            + "             mix(mix(e, g, f.x), mix(h, k, f.x), f.y), f.z);\n"
            + "}\n";

    private static final String TONEMAP =
            "vec3 tonemap(vec3 x) {\n"
            + "  return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14),\n"
            + "               0.0, 1.0);\n"
            + "}\n";

    private static final String PBR =
            "const float PI = 3.14159265;\n"
            + "const vec3 SUN_COLOR = vec3(3.2, 2.9, 2.5);\n"
            + "const vec3 SKY_COLOR = vec3(0.42, 0.58, 0.85);\n"
            + "const vec3 GROUND_COLOR = vec3(0.16, 0.13, 0.09);\n"
            + "const vec3 FOG_COLOR = vec3(0.60, 0.68, 0.74);\n"
            + "uniform vec3 uSunDir;\n"
            + "uniform vec3 uCameraPos;\n"
            + "uniform int uIterations;\n"
            + "uniform float uSequence;\n"
            + "uniform float uChecksum;\n"
            + "uniform float uTime;\n"
            + "uniform float uFogDensity;\n"
            + "uniform float uShadowTexel;\n"
            + "uniform sampler2DShadow uShadowMap;\n"
            + "float dGgx(float nh, float a) {\n"
            + "  float a2 = a * a;\n"
            + "  float d = nh * nh * (a2 - 1.0) + 1.0;\n"
            + "  return a2 / (PI * d * d + 1e-5);\n"
            + "}\n"
            + "float gSmith(float nv, float nl, float r) {\n"
            + "  float k = (r + 1.0) * (r + 1.0) * 0.125;\n"
            + "  return (nv / (nv * (1.0 - k) + k)) * (nl / (nl * (1.0 - k) + k));\n"
            + "}\n"
            + "vec3 fSchlick(float vh, vec3 f0) {\n"
            + "  return f0 + (1.0 - f0) * pow(1.0 - vh, 5.0);\n"
            + "}\n"
            + "vec3 brdf(vec3 n, vec3 v, vec3 l, vec3 albedo, float metallic, float roughness) {\n"
            + "  vec3 h = normalize(v + l);\n"
            + "  float nl = max(dot(n, l), 0.0);\n"
            + "  float nv = max(dot(n, v), 1e-4);\n"
            + "  float nh = max(dot(n, h), 0.0);\n"
            + "  float vh = max(dot(v, h), 0.0);\n"
            + "  vec3 f = fSchlick(vh, mix(vec3(0.04), albedo, metallic));\n"
            + "  vec3 spec = dGgx(nh, roughness * roughness) * gSmith(nv, nl, roughness) * f\n"
            + "              / (4.0 * nv * max(nl, 1e-4) + 1e-4);\n"
            + "  return ((1.0 - f) * (1.0 - metallic) * albedo / PI + spec) * nl;\n"
            + "}\n"
            + "float shadowPcf(vec4 sc) {\n"
            + "  vec3 p = sc.xyz / sc.w;\n"
            + "  if (p.x <= 0.0 || p.x >= 1.0 || p.y <= 0.0 || p.y >= 1.0 || p.z >= 1.0) {\n"
            + "    return 1.0;\n"
            + "  }\n"
            + "  float s = texture(uShadowMap, vec3(p.xy + vec2(-0.5, -0.5) * uShadowTexel, p.z));\n"
            + "  s += texture(uShadowMap, vec3(p.xy + vec2(0.5, -0.5) * uShadowTexel, p.z));\n"
            + "  s += texture(uShadowMap, vec3(p.xy + vec2(-0.5, 0.5) * uShadowTexel, p.z));\n"
            + "  s += texture(uShadowMap, vec3(p.xy + vec2(0.5, 0.5) * uShadowTexel, p.z));\n"
            + "  return s * 0.25;\n"
            + "}\n"
            + "vec3 shadePbr(vec3 p, vec3 n, vec3 albedo, float metallic, float roughness,\n"
            + "              float shadow, float translucency) {\n"
            + "  vec3 v = normalize(uCameraPos - p);\n"
            + "  vec3 c = brdf(n, v, uSunDir, albedo, metallic, roughness) * SUN_COLOR * shadow;\n"
            + "  c += albedo * translucency * max(dot(-n, uSunDir), 0.0) * SUN_COLOR * 0.25 * shadow;\n"
            + "  float w = 0.7 / float(max(uIterations, 1));\n"
            + "  for (int i = 1; i < 64; ++i) {\n"
            + "    if (i >= uIterations) break;\n"
            + "    float k = float(i) * 2.39996 + uSequence * 0.0005;\n"
            + "    vec3 l = normalize(vec3(cos(k) * 0.7, 0.45 + 0.5 * fract(float(i) * 0.618),\n"
            + "                           sin(k) * 0.7));\n"
            + "    c += brdf(n, v, l, albedo, metallic, roughness) * SKY_COLOR * w;\n"
            + "  }\n"
            + "  return c + albedo * (1.0 - metallic)\n"
            + "         * mix(GROUND_COLOR, SKY_COLOR, n.y * 0.5 + 0.5) * 0.30;\n"
            + "}\n"
            + "vec3 applyFog(vec3 c, vec3 p) {\n"
            + "  float d = length(p - uCameraPos);\n"
            + "  return mix(c, FOG_COLOR, clamp(1.0 - exp(-d * uFogDensity * exp(-max(p.y, 0.0) * 0.06)),\n"
            + "                                0.0, 1.0));\n"
            + "}\n";

    private static final String TREE_TRANSFORM =
            "layout(location = 0) in vec3 aPosition;\n"
            + "layout(location = 1) in vec3 aNormal;\n"
            + "layout(location = 2) in vec2 aParams;\n"
            + "layout(location = 3) in vec4 iPosHeight;\n"
            + "layout(location = 4) in vec4 iParams;\n"
            + "layout(location = 5) in vec4 iShape;\n"
            + "uniform float uTime;\n"
            + "uniform float uWind;\n"
            + "void treeTransform(out vec3 wp, out vec3 wn) {\n"
            + "  float foliage = step(0.5, aParams.y);\n"
            + "  float widen = mix(iShape.y, iShape.x, foliage);\n"
            + "  vec3 p = vec3(aPosition.x * widen, aPosition.y, aPosition.z * widen)\n"
            + "           * iPosHeight.w;\n"
            + "  float h = aParams.x;\n"
            + "  float sway = uWind * h * h * (0.55 * sin(uTime * 1.3 + iParams.z)\n"
            + "             + 0.25 * foliage * sin(uTime * 2.9 + iParams.z * 1.7\n"
            + "                                    + aPosition.y * 3.0));\n"
            + "  p.x += (iShape.z * h + sway * 0.06) * iPosHeight.w;\n"
            + "  p.z += (iShape.w * h + sway * 0.03) * iPosHeight.w;\n"
            + "  float c = cos(iParams.x);\n"
            + "  float s = sin(iParams.x);\n"
            + "  wp = vec3(p.x * c - p.z * s, p.y, p.x * s + p.z * c) + iPosHeight.xyz;\n"
            + "  vec3 n = vec3(aNormal.x / max(widen, 0.01), aNormal.y,\n"
            + "               aNormal.z / max(widen, 0.01));\n"
            + "  wn = normalize(vec3(n.x * c - n.z * s, n.y, n.x * s + n.z * c));\n"
            + "}\n";

    static final String SHADOW_TERRAIN_VERTEX =
            "#version 300 es\n"
            + "layout(location = 0) in vec3 aPosition;\n"
            + "uniform mat4 uLightViewProj;\n"
            + "void main() {\n"
            + "  gl_Position = uLightViewProj * vec4(aPosition, 1.0);\n"
            + "}\n";

    static final String SHADOW_TERRAIN_FRAGMENT =
            "#version 300 es\n"
            + "precision mediump float;\n"
            + "void main() {\n"
            + "}\n";

    static final String SHADOW_TREE_VERTEX =
            "#version 300 es\n"
            + TREE_TRANSFORM
            + "uniform mat4 uLightViewProj;\n"
            + "out vec3 vLocal;\n"
            + "out vec4 vVariation;\n"
            + "void main() {\n"
            + "  vec3 wp;\n"
            + "  vec3 wn;\n"
            + "  treeTransform(wp, wn);\n"
            + "  vLocal = aPosition;\n"
            + "  vVariation = vec4(iParams.y, iParams.w, aParams.y, aParams.x + wn.y * 0.0);\n"
            + "  gl_Position = uLightViewProj * vec4(wp, 1.0);\n"
            + "}\n";

    static final String SHADOW_TREE_FRAGMENT =
            "#version 300 es\n"
            + "precision highp float;\n"
            + "precision highp int;\n"
            + NOISE
            + "uniform int uMaterialPass;\n"
            + "in vec3 vLocal;\n"
            + "in vec4 vVariation;\n"
            + "void main() {\n"
            + "  if (uMaterialPass == 1\n"
            + "      && vnoise(vLocal * 38.0 + vVariation.z * 5.0) < 0.38) {\n"
            + "    discard;\n"
            + "  }\n"
            + "}\n";

    static final String TERRAIN_VERTEX =
            "#version 300 es\n"
            + "layout(location = 0) in vec3 aPosition;\n"
            + "layout(location = 1) in vec3 aNormal;\n"
            + "uniform mat4 uViewProj;\n"
            + "uniform mat4 uShadowMatrix;\n"
            + "out vec3 vWorldPos;\n"
            + "out vec3 vNormal;\n"
            + "out vec4 vShadowCoord;\n"
            + "void main() {\n"
            + "  vWorldPos = aPosition;\n"
            + "  vNormal = aNormal;\n"
            + "  vShadowCoord = uShadowMatrix * vec4(aPosition, 1.0);\n"
            + "  gl_Position = uViewProj * vec4(aPosition, 1.0);\n"
            + "}\n";

    static final String TERRAIN_FRAGMENT =
            "#version 300 es\n"
            + FRAG_PRECISION
            + NOISE
            + TONEMAP
            + PBR
            + "in vec3 vWorldPos;\n"
            + "in vec3 vNormal;\n"
            + "in vec4 vShadowCoord;\n"
            + "out vec4 outColor;\n"
            + "void main() {\n"
            + "  vec3 p = vWorldPos;\n"
            + "  float n1 = vnoise(p * 0.35);\n"
            + "  float n2 = vnoise(p * 2.1);\n"
            + "  vec3 n = normalize(vNormal + vec3(n2 - 0.5, 0.0,\n"
            + "                                     vnoise(p * 2.1 + 7.0) - 0.5) * 0.35);\n"
            + "  float slope = 1.0 - clamp(n.y, 0.0, 1.0);\n"
            + "  float rock = smoothstep(0.5, 0.7, slope);\n"
            + "  vec3 grass = mix(vec3(0.10, 0.22, 0.06), vec3(0.20, 0.30, 0.08), n1);\n"
            + "  vec3 albedo = mix(mix(grass, vec3(0.24, 0.18, 0.12),\n"
            + "                        smoothstep(0.25, 0.45, slope + n2 * 0.1)),\n"
            + "                    vec3(0.38, 0.37, 0.35), rock);\n"
            + "  float metallic = rock * 0.15 * n2;\n"
            + "  float roughness = clamp(mix(0.9, 0.55, rock) - 0.1 * n2, 0.05, 1.0);\n"
            + "  vec3 c = applyFog(shadePbr(p, n, albedo, metallic, roughness,\n"
            + "                             shadowPcf(vShadowCoord), 0.0), p);\n"
            + "  c *= 0.985 + 0.015 * sin(uChecksum * 0.001 + uTime);\n"
            + "  outColor = vec4(tonemap(c), 1.0);\n"
            + "}\n";

    static final String TREE_VERTEX =
            "#version 300 es\n"
            + TREE_TRANSFORM
            + "uniform mat4 uViewProj;\n"
            + "uniform mat4 uShadowMatrix;\n"
            + "out vec3 vWorldPos;\n"
            + "out vec3 vNormal;\n"
            + "out vec4 vShadowCoord;\n"
            + "out vec3 vLocal;\n"
            + "out vec4 vVariation;\n"
            + "void main() {\n"
            + "  vec3 wp;\n"
            + "  vec3 wn;\n"
            + "  treeTransform(wp, wn);\n"
            + "  vWorldPos = wp;\n"
            + "  vNormal = wn;\n"
            + "  vShadowCoord = uShadowMatrix * vec4(wp, 1.0);\n"
            + "  vLocal = aPosition;\n"
            + "  vVariation = vec4(iParams.y, iParams.w, aParams.y, aParams.x);\n"
            + "  gl_Position = uViewProj * vec4(wp, 1.0);\n"
            + "}\n";

    static final String TREE_FRAGMENT =
            "#version 300 es\n"
            + FRAG_PRECISION
            + NOISE
            + TONEMAP
            + PBR
            + "uniform int uMaterialPass;\n"
            + "in vec3 vWorldPos;\n"
            + "in vec3 vNormal;\n"
            + "in vec4 vShadowCoord;\n"
            + "in vec3 vLocal;\n"
            + "in vec4 vVariation;\n"
            + "out vec4 outColor;\n"
            + "void main() {\n"
            + "  vec3 n = normalize(vNormal);\n"
            + "  if (!gl_FrontFacing) n = -n;\n"
            + "  vec3 albedo;\n"
            + "  float metallic = 0.0;\n"
            + "  float roughness;\n"
            + "  float translucency = 0.0;\n"
            + "  float alpha = 1.0;\n"
            + "  if (uMaterialPass == 0) {\n"
            + "    vec3 q = vLocal * vec3(60.0, 9.0, 60.0);\n"
            + "    float g = vnoise(q);\n"
            + "    n = normalize(n + vec3(g - 0.5, 0.0, vnoise(q + 3.1) - 0.5) * 0.6);\n"
            + "    albedo = mix(vec3(0.20, 0.13, 0.08), vec3(0.32, 0.24, 0.16), g)\n"
            + "             * (0.85 + 0.3 * vVariation.x);\n"
            + "    metallic = 0.02 * vVariation.y;\n"
            + "    roughness = clamp(0.78 + 0.2 * g - 0.1 * vVariation.y, 0.05, 1.0);\n"
            + "  } else {\n"
            + "    float leaf = vnoise(vLocal * 38.0 + vVariation.z * 5.0);\n"
            + "    if (uMaterialPass == 1 && leaf < 0.38) discard;\n"
            + "    if (uMaterialPass == 2 && leaf >= 0.38) discard;\n"
            + "    alpha = uMaterialPass == 2 ? smoothstep(0.12, 0.38, leaf) * 0.65 : 1.0;\n"
            + "    albedo = mix(vec3(0.05, 0.16, 0.04), vec3(0.18, 0.32, 0.07),\n"
            + "                 vVariation.x) * (0.8 + 0.4 * leaf);\n"
            + "    roughness = clamp(0.5 + 0.3 * vVariation.y, 0.05, 1.0);\n"
            + "    translucency = 0.6;\n"
            + "    vec3 q = vLocal * 70.0;\n"
            + "    n = normalize(n + (vec3(vnoise(q), vnoise(q + 1.7), vnoise(q + 3.4))\n"
            + "                      - 0.5) * 0.8);\n"
            + "  }\n"
            + "  float ao = mix(0.55, 1.0, clamp(vVariation.w, 0.0, 1.0));\n"
            + "  vec3 c = applyFog(shadePbr(vWorldPos, n, albedo, metallic, roughness,\n"
            + "                              shadowPcf(vShadowCoord), translucency) * ao, vWorldPos);\n"
            + "  c *= 0.985 + 0.015 * sin(uChecksum * 0.001 + uTime);\n"
            + "  outColor = vec4(tonemap(c), alpha);\n"
            + "}\n";

    static final String SKY_VERTEX =
            "#version 300 es\n"
            + "layout(location = 0) in vec2 aPos;\n"
            + "uniform vec3 uCamRight;\n"
            + "uniform vec3 uCamUp;\n"
            + "uniform vec3 uCamForward;\n"
            + "uniform vec2 uProjScale;\n"
            + "out vec3 vRay;\n"
            + "void main() {\n"
            + "  vRay = uCamForward + aPos.x * uProjScale.x * uCamRight\n"
            + "         + aPos.y * uProjScale.y * uCamUp;\n"
            + "  gl_Position = vec4(aPos, 1.0, 1.0);\n"
            + "}\n";

    static final String SKY_FRAGMENT =
            "#version 300 es\n"
            + "precision highp float;\n"
            + NOISE
            + TONEMAP
            + "uniform vec3 uSunDir;\n"
            + "uniform float uTime;\n"
            + "uniform float uFogDensity;\n"
            + "in vec3 vRay;\n"
            + "out vec4 outColor;\n"
            + "void main() {\n"
            + "  vec3 d = normalize(vRay);\n"
            + "  float up = clamp(d.y, -0.2, 1.0);\n"
            + "  vec3 horizon = vec3(0.60, 0.68, 0.74);\n"
            + "  vec3 c = mix(horizon, vec3(0.18, 0.36, 0.72), pow(max(up, 0.0), 0.55));\n"
            + "  float sun = max(dot(d, uSunDir), 0.0);\n"
            + "  c += vec3(1.0, 0.85, 0.6) * (pow(sun, 600.0) * 6.0 + pow(sun, 12.0) * 0.25);\n"
            + "  float cloud = vnoise(vec3(d.xz / max(d.y, 0.05) * 1.5 + uTime * 0.02,\n"
            + "                            uTime * 0.01));\n"
            + "  c = mix(c, vec3(0.92), smoothstep(0.55, 0.85, cloud)\n"
            + "                           * smoothstep(0.0, 0.25, up) * 0.7);\n"
            + "  c = mix(c, horizon, clamp(uFogDensity * 30.0, 0.0, 1.0)\n"
            + "                       * (1.0 - smoothstep(0.0, 0.3, up)));\n"
            + "  outColor = vec4(tonemap(c), 1.0);\n"
            + "}\n";

    static final String POST_VERTEX =
            "#version 300 es\n"
            + "layout(location = 0) in vec2 aPos;\n"
            + "out vec2 vUv;\n"
            + "void main() {\n"
            + "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
            + "  vUv = aPos * 0.5 + 0.5;\n"
            + "}\n";

    static final String POST_FRAGMENT =
            "#version 300 es\n"
            + "precision highp float;\n"
            + "in vec2 vUv;\n"
            + "uniform sampler2D uSceneA;\n"
            + "uniform sampler2D uSceneB;\n"
            + "uniform float uBlend;\n"
            + "uniform vec2 uTexel;\n"
            + "uniform float uTime;\n"
            + "uniform float uChecksum;\n"
            + "out vec4 outColor;\n"
            + "void main() {\n"
            + "  vec3 c = mix(texture(uSceneA, vUv).rgb, texture(uSceneB, vUv).rgb, uBlend);\n"
            + "  vec3 g = max(texture(uSceneA, vUv + vec2(2.0, 0.0) * uTexel).rgb - 0.75, 0.0)\n"
            + "         + max(texture(uSceneA, vUv + vec2(-2.0, 0.0) * uTexel).rgb - 0.75, 0.0)\n"
            + "         + max(texture(uSceneA, vUv + vec2(0.0, 2.0) * uTexel).rgb - 0.75, 0.0)\n"
            + "         + max(texture(uSceneA, vUv + vec2(0.0, -2.0) * uTexel).rgb - 0.75, 0.0);\n"
            + "  c += g * 0.35;\n"
            + "  vec2 q = vUv - 0.5;\n"
            + "  c *= 1.0 - dot(q, q) * 0.55;\n"
            + "  c = pow(clamp(c, 0.0, 1.0), vec3(1.0 / 2.2));\n"
            + "  c *= 0.97 + 0.03 * sin(uTime * 0.7 + uChecksum * 0.001);\n"
            + "  outColor = vec4(c, 1.0);\n"
            + "}\n";

    static String hashes() {
        return "shadow_terrain_vertex=" + sha256(SHADOW_TERRAIN_VERTEX)
                + ";shadow_terrain_fragment=" + sha256(SHADOW_TERRAIN_FRAGMENT)
                + ";shadow_tree_vertex=" + sha256(SHADOW_TREE_VERTEX)
                + ";shadow_tree_fragment=" + sha256(SHADOW_TREE_FRAGMENT)
                + ";terrain_vertex=" + sha256(TERRAIN_VERTEX)
                + ";terrain_fragment=" + sha256(TERRAIN_FRAGMENT)
                + ";tree_vertex=" + sha256(TREE_VERTEX)
                + ";tree_fragment=" + sha256(TREE_FRAGMENT)
                + ";sky_vertex=" + sha256(SKY_VERTEX)
                + ";sky_fragment=" + sha256(SKY_FRAGMENT)
                + ";post_vertex=" + sha256(POST_VERTEX)
                + ";post_fragment=" + sha256(POST_FRAGMENT);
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
