/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import android.opengl.GLES20;
import android.opengl.GLES30;
import android.opengl.Matrix;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.function.BooleanSupplier;

/**
 * GLES3 forest renderer for the forest_gles3 payload. Created on worker 0 and called only from
 * EngineRenderer. All GL objects are allocated in initialize(); renderFrame() performs no
 * allocation, compilation, readback or forced synchronization.
 */
final class ForestRenderer {

    private static final float FOG_DENSITY = 0.018f;
    private static final float WIND = 1.0f;
    private static final float PROJ_TAN = (float) StrictMath.tan(StrictMath.toRadians(27.5));
    private static final float[] SUN_DIR = unitVector(0.42f, 0.78f, 0.46f);
    private static final float[] QUAD_DATA = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};

    private final RunConfig config;
    private final float[] instanceData;
    private ForestMesh mesh;
    private ForestLeaves leaves;
    private FloatBuffer instanceUpload;
    private FloatBuffer leafUpload;

    private int shadowTerrainProg;
    private int shadowTreeProg;
    private int terrainProg;
    private int treeProg;
    private int skyProg;
    private int postProg;
    private int leafProg;

    private int terrainVao;
    private int woodVao;
    private int foliageVao;
    private int quadVao;
    private int leafVao;
    /** 0 terrain vbo, 1 terrain ibo, 2 wood vbo, 3 wood ibo, 4 foliage vbo, 5 foliage ibo,
     *  6 instance vbo, 7 quad vbo. */
    private final int[] vbo = new int[8];
    private int leafVbo;
    private final int[] materialTextures = new int[3];
    private int shadowFbo;
    private int shadowTex;
    private int shadowPx;
    private int fboW;
    private int fboH;
    private int dispW;
    private int dispH;

    private int stLightViewProj;
    private int shtLightViewProj;
    private int shtTime;
    private int shtWind;
    private int shtMaterialPass;
    private int shtCameraPos;
    private int shtFoliage;

    private int terViewProj;
    private int terShadowMatrix;
    private int terSunDir;
    private int terCameraPos;
    private int terIterations;
    private int terSequence;
    private int terChecksum;
    private int terTime;
    private int terFogDensity;
    private int terShadowTexel;
    private int terShadowMap;
    private int terGround;

    private int treeViewProj;
    private int treeShadowMatrix;
    private int treeSunDir;
    private int treeCameraPos;
    private int treeIterations;
    private int treeSequence;
    private int treeChecksum;
    private int treeTime;
    private int treeFogDensity;
    private int treeShadowTexel;
    private int treeShadowMap;
    private int treeWind;
    private int treeMaterialPass;
    private int treeBark;
    private int treeFoliage;

    private int leafViewProj;
    private int leafCamRight;
    private int leafCamUp;
    private int leafCamForward;
    private int leafCamPos;
    private int leafSunDir;
    private int leafTime;
    private int leafChecksum;
    private int leafFogDensity;
    private int leafFoliage;

    private int skyCamRight;
    private int skyCamUp;
    private int skyCamForward;
    private int skyProjScale;
    private int skySunDir;
    private int skyTime;
    private int skyFogDensity;

    private int postSceneA;
    private int postSceneB;
    private int postBlend;
    private int postTime;
    private int postChecksum;
    private final float[] view = new float[16];
    private final float[] proj = new float[16];
    private final float[] projJ = new float[16];
    private final float[] viewProj = new float[16];
    private final float[] lightView = new float[16];
    private final float[] lightProj = new float[16];
    private final float[] lightViewProj = new float[16];
    private final float[] bias = new float[16];
    private final float[] shadowMatrix = new float[16];
    private final float[] eye = new float[3];
    private final float[] right = new float[3];
    private final float[] up = new float[3];
    private final float[] fwd = new float[3];

    ForestRenderer(RunConfig config) {
        this.config = config;
        this.instanceData = new float[config.instanceCount() * ForestMesh.INSTANCE_FLOATS];
    }

    void initialize(int fboWidth, int fboHeight, int displayWidth, int displayHeight) {
        this.fboW = fboWidth;
        this.fboH = fboHeight;
        this.dispW = displayWidth;
        this.dispH = displayHeight;
        this.shadowPx = config.forestShadowMapPx();

        int[] maxTexture = new int[1];
        GLES30.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTexture, 0);
        if (maxTexture[0] < shadowPx) {
            throw new IllegalStateException("shadow map " + shadowPx
                    + " exceeds GL_MAX_TEXTURE_SIZE " + maxTexture[0]);
        }

        shadowTerrainProg = EngineRenderer.linkProgram(
                ForestShaders.SHADOW_TERRAIN_VERTEX, ForestShaders.SHADOW_TERRAIN_FRAGMENT);
        shadowTreeProg = EngineRenderer.linkProgram(
                ForestShaders.SHADOW_TREE_VERTEX, ForestShaders.SHADOW_TREE_FRAGMENT);
        terrainProg = EngineRenderer.linkProgram(
                ForestShaders.TERRAIN_VERTEX, ForestShaders.TERRAIN_FRAGMENT);
        treeProg = EngineRenderer.linkProgram(
                ForestShaders.TREE_VERTEX, ForestShaders.TREE_FRAGMENT);
        skyProg = EngineRenderer.linkProgram(
                ForestShaders.SKY_VERTEX, ForestShaders.SKY_FRAGMENT);
        postProg = EngineRenderer.linkProgram(
                ForestShaders.POST_VERTEX, ForestShaders.POST_FRAGMENT);
        if (config.hasForestLeaves()) {
            leafProg = EngineRenderer.linkProgram(
                    ForestShaders.LEAF_VERTEX, ForestShaders.LEAF_FRAGMENT);
        }

        stLightViewProj = uniform(shadowTerrainProg, "uLightViewProj");
        shtLightViewProj = uniform(shadowTreeProg, "uLightViewProj");
        shtTime = uniform(shadowTreeProg, "uTime");
        shtWind = uniform(shadowTreeProg, "uWind");
        shtMaterialPass = uniform(shadowTreeProg, "uMaterialPass");
        shtCameraPos = uniform(shadowTreeProg, "uCameraPos");
        shtFoliage = uniform(shadowTreeProg, "uFoliage");

        terViewProj = uniform(terrainProg, "uViewProj");
        terShadowMatrix = uniform(terrainProg, "uShadowMatrix");
        terSunDir = uniform(terrainProg, "uSunDir");
        terCameraPos = uniform(terrainProg, "uCameraPos");
        terIterations = uniform(terrainProg, "uIterations");
        terSequence = uniform(terrainProg, "uSequence");
        terChecksum = uniform(terrainProg, "uChecksum");
        terTime = uniform(terrainProg, "uTime");
        terFogDensity = uniform(terrainProg, "uFogDensity");
        terShadowTexel = uniform(terrainProg, "uShadowTexel");
        terShadowMap = uniform(terrainProg, "uShadowMap");
        terGround = uniform(terrainProg, "uGround");

        treeViewProj = uniform(treeProg, "uViewProj");
        treeShadowMatrix = uniform(treeProg, "uShadowMatrix");
        treeSunDir = uniform(treeProg, "uSunDir");
        treeCameraPos = uniform(treeProg, "uCameraPos");
        treeIterations = uniform(treeProg, "uIterations");
        treeSequence = uniform(treeProg, "uSequence");
        treeChecksum = uniform(treeProg, "uChecksum");
        treeTime = uniform(treeProg, "uTime");
        treeFogDensity = uniform(treeProg, "uFogDensity");
        treeShadowTexel = uniform(treeProg, "uShadowTexel");
        treeShadowMap = uniform(treeProg, "uShadowMap");
        treeWind = uniform(treeProg, "uWind");
        treeMaterialPass = uniform(treeProg, "uMaterialPass");
        treeBark = uniform(treeProg, "uBark");
        treeFoliage = uniform(treeProg, "uFoliage");

        skyCamRight = uniform(skyProg, "uCamRight");
        skyCamUp = uniform(skyProg, "uCamUp");
        skyCamForward = uniform(skyProg, "uCamForward");
        skyProjScale = uniform(skyProg, "uProjScale");
        skySunDir = uniform(skyProg, "uSunDir");
        skyTime = uniform(skyProg, "uTime");
        skyFogDensity = uniform(skyProg, "uFogDensity");

        postSceneA = uniform(postProg, "uSceneA");
        postSceneB = uniform(postProg, "uSceneB");
        postBlend = uniform(postProg, "uBlend");
        postTime = uniform(postProg, "uTime");
        postChecksum = uniform(postProg, "uChecksum");

        if (config.hasForestLeaves()) {
            leafViewProj = uniform(leafProg, "uViewProj");
            leafCamRight = uniform(leafProg, "uCamRight");
            leafCamUp = uniform(leafProg, "uCamUp");
            leafCamForward = uniform(leafProg, "uCamForward");
            leafCamPos = uniform(leafProg, "uCamPos");
            leafSunDir = uniform(leafProg, "uSunDir");
            leafTime = uniform(leafProg, "uTime");
            leafChecksum = uniform(leafProg, "uChecksum");
            leafFogDensity = uniform(leafProg, "uFogDensity");
            leafFoliage = uniform(leafProg, "uFoliage");
        }

        GLES30.glUseProgram(shadowTreeProg);
        GLES30.glUniform1i(shtFoliage, 5);
        GLES30.glUseProgram(terrainProg);
        GLES30.glUniform1i(terShadowMap, 1);
        GLES30.glUniform1i(terGround, 4);
        GLES30.glUseProgram(treeProg);
        GLES30.glUniform1i(treeShadowMap, 1);
        GLES30.glUniform1i(treeBark, 3);
        GLES30.glUniform1i(treeFoliage, 5);
        GLES30.glUseProgram(postProg);
        GLES30.glUniform1i(postSceneA, 0);
        GLES30.glUniform1i(postSceneB, 2);
        if (config.hasForestLeaves()) {
            GLES30.glUseProgram(leafProg);
            GLES30.glUniform1i(leafFoliage, 5);
        }
        GLES30.glUseProgram(0);

        mesh = ForestMesh.build(config.meshGrid(), config.forestBranchCount(), config.seed());
        if (config.hasForestLeaves()) {
            leaves = new ForestLeaves(config.forestLeafCount(),
                    config.forestLeafSubsteps(), config.seed(), mesh,
                    config.instanceCount());
        }
        createGeometry();
        if (leaves != null) {
            createLeafGeometry();
        }
        createMaterialTextures();
        createShadowMap();
        setupLightMatrices();
        instanceUpload = ByteBuffer.allocateDirect(
                instanceData.length * Float.BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer();
        EngineRenderer.checkGl("forest initialize");
    }

    private void createGeometry() {
        int[] vaos = new int[4];
        GLES30.glGenVertexArrays(4, vaos, 0);
        terrainVao = vaos[0];
        woodVao = vaos[1];
        foliageVao = vaos[2];
        quadVao = vaos[3];
        GLES30.glGenBuffers(8, vbo, 0);

        GLES30.glBindVertexArray(terrainVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[0]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER,
                mesh.terrainVertexCount * ForestMesh.TERRAIN_FLOATS * Float.BYTES,
                mesh.terrainVertices, GLES30.GL_STATIC_DRAW);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, vbo[1]);
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER,
                mesh.terrainIndexCount * Short.BYTES, mesh.terrainIndices,
                GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false,
                ForestMesh.TERRAIN_FLOATS * Float.BYTES, 0);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false,
                ForestMesh.TERRAIN_FLOATS * Float.BYTES, 3 * Float.BYTES);

        int treeStride = ForestMesh.TREE_FLOATS * Float.BYTES;
        GLES30.glBindVertexArray(woodVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[2]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER,
                mesh.woodVertexCount * ForestMesh.TREE_FLOATS * Float.BYTES,
                mesh.woodVertices, GLES30.GL_STATIC_DRAW);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, vbo[3]);
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER,
                mesh.woodIndexCount * Short.BYTES, mesh.woodIndices, GLES30.GL_STATIC_DRAW);
        bindTreeAttributes(treeStride);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[6]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER,
                instanceData.length * Float.BYTES, null, GLES30.GL_DYNAMIC_DRAW);
        bindInstanceAttributes();

        GLES30.glBindVertexArray(foliageVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[4]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER,
                mesh.foliageVertexCount * ForestMesh.TREE_FLOATS * Float.BYTES,
                mesh.foliageVertices, GLES30.GL_STATIC_DRAW);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, vbo[5]);
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER,
                mesh.foliageIndexCount * Short.BYTES, mesh.foliageIndices,
                GLES30.GL_STATIC_DRAW);
        bindTreeAttributes(treeStride);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[6]);
        bindInstanceAttributes();

        GLES30.glBindVertexArray(quadVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[7]);
        FloatBuffer quadBuffer = ByteBuffer.allocateDirect(QUAD_DATA.length * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        quadBuffer.put(QUAD_DATA).position(0);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, QUAD_DATA.length * Float.BYTES,
                quadBuffer, GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 2 * Float.BYTES, 0);
        GLES30.glBindVertexArray(0);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0);
    }

    private void createLeafGeometry() {
        int[] vaos = new int[1];
        GLES30.glGenVertexArrays(1, vaos, 0);
        leafVao = vaos[0];
        int[] buffers = new int[1];
        GLES30.glGenBuffers(1, buffers, 0);
        leafVbo = buffers[0];
        GLES30.glBindVertexArray(leafVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[7]);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 2 * Float.BYTES, 0);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, leafVbo);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER,
                config.forestLeafCount() * ForestLeaves.INSTANCE_FLOATS * Float.BYTES,
                null, GLES30.GL_DYNAMIC_DRAW);
        int stride = ForestLeaves.INSTANCE_FLOATS * Float.BYTES;
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glVertexAttribPointer(1, 4, GLES30.GL_FLOAT, false, stride, 0);
        GLES30.glVertexAttribDivisor(1, 1);
        GLES30.glEnableVertexAttribArray(2);
        GLES30.glVertexAttribPointer(2, 4, GLES30.GL_FLOAT, false, stride, 4 * Float.BYTES);
        GLES30.glVertexAttribDivisor(2, 1);
        GLES30.glBindVertexArray(0);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
        leafUpload = ByteBuffer.allocateDirect(
                config.forestLeafCount() * ForestLeaves.INSTANCE_FLOATS * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    private static void bindTreeAttributes(int treeStride) {
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, treeStride, 0);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, treeStride, 3 * Float.BYTES);
        GLES30.glEnableVertexAttribArray(2);
        GLES30.glVertexAttribPointer(2, 2, GLES30.GL_FLOAT, false, treeStride, 6 * Float.BYTES);
        GLES30.glEnableVertexAttribArray(6);
        GLES30.glVertexAttribPointer(6, 2, GLES30.GL_FLOAT, false, treeStride, 8 * Float.BYTES);
        GLES30.glEnableVertexAttribArray(7);
        GLES30.glVertexAttribPointer(7, 3, GLES30.GL_FLOAT, false, treeStride, 10 * Float.BYTES);
    }

    private void bindInstanceAttributes() {
        int stride = ForestMesh.INSTANCE_FLOATS * Float.BYTES;
        GLES30.glEnableVertexAttribArray(3);
        GLES30.glVertexAttribPointer(3, 4, GLES30.GL_FLOAT, false, stride, 0);
        GLES30.glVertexAttribDivisor(3, 1);
        GLES30.glEnableVertexAttribArray(4);
        GLES30.glVertexAttribPointer(4, 4, GLES30.GL_FLOAT, false, stride, 4 * Float.BYTES);
        GLES30.glVertexAttribDivisor(4, 1);
        GLES30.glEnableVertexAttribArray(5);
        GLES30.glVertexAttribPointer(5, 4, GLES30.GL_FLOAT, false, stride, 8 * Float.BYTES);
        GLES30.glVertexAttribDivisor(5, 1);
    }

    private void createMaterialTextures() {
        int[] textures = new int[3];
        GLES30.glGenTextures(3, textures, 0);
        System.arraycopy(textures, 0, materialTextures, 0, 3);
        uploadMaterial(materialTextures[0], ForestTextures.bark(config.seed()));
        uploadMaterial(materialTextures[1], ForestTextures.ground(config.seed()));
        uploadMaterial(materialTextures[2], ForestTextures.foliage(config.seed()));
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0);
    }

    private static void uploadMaterial(int texture, ForestTextures.Texture data) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture);
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, data.levels.length,
                GLES30.GL_RGBA8, data.width, data.height);
        for (int level = 0; level < data.levels.length; level++) {
            int width = Math.max(1, data.width >> level);
            int height = Math.max(1, data.height >> level);
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, level, 0, 0, width, height,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, data.levels[level]);
        }
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER,
                GLES30.GL_LINEAR_MIPMAP_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER,
                GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S,
                GLES30.GL_REPEAT);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T,
                GLES30.GL_REPEAT);
    }

    private void createShadowMap() {
        int[] textures = new int[1];
        GLES30.glGenTextures(1, textures, 0);
        shadowTex = textures[0];
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadowTex);
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_DEPTH_COMPONENT24,
                shadowPx, shadowPx, 0, GLES30.GL_DEPTH_COMPONENT, GLES30.GL_UNSIGNED_INT, null);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER,
                GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER,
                GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S,
                GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T,
                GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_COMPARE_MODE,
                GLES30.GL_COMPARE_REF_TO_TEXTURE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_COMPARE_FUNC,
                GLES30.GL_LEQUAL);
        int[] framebuffers = new int[1];
        GLES30.glGenFramebuffers(1, framebuffers, 0);
        shadowFbo = framebuffers[0];
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, shadowFbo);
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
                GLES30.GL_TEXTURE_2D, shadowTex, 0);
        int[] drawBuffers = {GLES30.GL_NONE};
        GLES30.glDrawBuffers(1, drawBuffers, 0);
        GLES30.glReadBuffer(GLES30.GL_NONE);
        int status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER);
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("forest shadow FBO incomplete: 0x"
                    + Integer.toHexString(status));
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0);
    }

    private void setupLightMatrices() {
        Matrix.setLookAtM(lightView, 0,
                SUN_DIR[0] * 45f, SUN_DIR[1] * 45f, SUN_DIR[2] * 45f,
                0f, 0f, 0f, 0f, 1f, 0f);
        Matrix.orthoM(lightProj, 0, -30f, 30f, -30f, 30f, 1f, 100f);
        Matrix.multiplyMM(lightViewProj, 0, lightProj, 0, lightView, 0);
        Matrix.setIdentityM(bias, 0);
        bias[0] = 0.5f;
        bias[5] = 0.5f;
        bias[10] = 0.5f;
        bias[12] = 0.5f;
        bias[13] = 0.5f;
        bias[14] = 0.5f;
        Matrix.multiplyMM(shadowMatrix, 0, bias, 0, lightViewProj, 0);
    }

    private static int uniform(int program, String name) {
        int location = GLES30.glGetUniformLocation(program, name);
        EngineRenderer.requireUniform(location, name);
        return location;
    }

    private static float[] unitVector(float x, float y, float z) {
        float len = (float) StrictMath.sqrt(x * x + y * y + z * z);
        return new float[] {x / len, y / len, z / len};
    }

    long fillInstanceSlice(int workerIndex, int workerCount, long sequence,
            BooleanSupplier cancelled) {
        int n = config.instanceCount();
        if (workerCount <= 0) {
            return 0L;
        }
        for (int i = Math.max(0, workerIndex); i < n; i += workerCount) {
            ForestMesh.fillTree(instanceData, i, n, config.seed(), sequence);
        }
        if (leaves != null) {
            return leaves.stepSlice(workerIndex, workerCount, sequence, cancelled);
        }
        return 0L;
    }

    private void computeCamera(long frameIndex) {
        float angle = config.animateTransform()
                ? 0.6f + (float) ((frameIndex & 0xfffffL) * 0.0035) : 0.6f;
        float eyeX = 22f * (float) StrictMath.cos(angle);
        float eyeZ = 22f * (float) StrictMath.sin(angle);
        float eyeY = ForestMesh.heightAt(eyeX, eyeZ, config.seed()) + 7.5f;
        eye[0] = eyeX;
        eye[1] = eyeY;
        eye[2] = eyeZ;
        float targetY = ForestMesh.heightAt(0f, 0f, config.seed()) + 3f;
        Matrix.setLookAtM(view, 0, eyeX, eyeY, eyeZ, 0f, targetY, 0f, 0f, 1f, 0f);
        float aspect = (float) fboW / Math.max(1, fboH);
        Matrix.perspectiveM(proj, 0, 55f, aspect, 0.3f, 90f);
        float fx = -eyeX;
        float fy = targetY - eyeY;
        float fz = -eyeZ;
        float flen = (float) StrictMath.sqrt(fx * fx + fy * fy + fz * fz);
        fwd[0] = fx / flen;
        fwd[1] = fy / flen;
        fwd[2] = fz / flen;
        float rx = -fwd[2];
        float rz = fwd[0];
        float rlen = (float) StrictMath.sqrt(rx * rx + rz * rz);
        if (rlen < 1e-6f) {
            right[0] = 1f;
            right[1] = 0f;
            right[2] = 0f;
        } else {
            right[0] = rx / rlen;
            right[1] = 0f;
            right[2] = rz / rlen;
        }
        float ux = -right[2] * fwd[1];
        float uy = right[2] * fwd[0] - right[0] * fwd[2];
        float uz = right[0] * fwd[1];
        float ulen = (float) StrictMath.sqrt(ux * ux + uy * uy + uz * uz);
        up[0] = ux / ulen;
        up[1] = uy / ulen;
        up[2] = uz / ulen;
    }

    private void jitteredViewProj(int pass) {
        System.arraycopy(proj, 0, projJ, 0, 16);
        float jx = pass * 0.618f;
        jx = jx - (float) Math.floor(jx) - 0.5f;
        float jy = pass * 0.382f;
        jy = jy - (float) Math.floor(jy) - 0.5f;
        projJ[8] += jx * 2f / fboW;
        projJ[9] += jy * 2f / fboH;
        Matrix.multiplyMM(viewProj, 0, projJ, 0, view, 0);
    }

    private void setTerrainSceneUniforms(float time, long frameIndex, long checksum) {
        GLES30.glUniformMatrix4fv(terViewProj, 1, false, viewProj, 0);
        GLES30.glUniformMatrix4fv(terShadowMatrix, 1, false, shadowMatrix, 0);
        GLES30.glUniform3f(terSunDir, SUN_DIR[0], SUN_DIR[1], SUN_DIR[2]);
        GLES30.glUniform3f(terCameraPos, eye[0], eye[1], eye[2]);
        GLES30.glUniform1i(terIterations, config.shaderIterations());
        GLES30.glUniform1f(terSequence, (float) (frameIndex & 0xffffL));
        GLES30.glUniform1f(terChecksum, (float) (checksum & 0xffffffL));
        GLES30.glUniform1f(terTime, time);
        GLES30.glUniform1f(terFogDensity, FOG_DENSITY);
        GLES30.glUniform1f(terShadowTexel, 1f / shadowPx);
    }

    private void setTreeSceneUniforms(float time, long frameIndex, long checksum) {
        GLES30.glUniformMatrix4fv(treeViewProj, 1, false, viewProj, 0);
        GLES30.glUniformMatrix4fv(treeShadowMatrix, 1, false, shadowMatrix, 0);
        GLES30.glUniform3f(treeSunDir, SUN_DIR[0], SUN_DIR[1], SUN_DIR[2]);
        GLES30.glUniform3f(treeCameraPos, eye[0], eye[1], eye[2]);
        GLES30.glUniform1i(treeIterations, config.shaderIterations());
        GLES30.glUniform1f(treeSequence, (float) (frameIndex & 0xffffL));
        GLES30.glUniform1f(treeChecksum, (float) (checksum & 0xffffffL));
        GLES30.glUniform1f(treeTime, time);
        GLES30.glUniform1f(treeFogDensity, FOG_DENSITY);
        GLES30.glUniform1f(treeShadowTexel, 1f / shadowPx);
        GLES30.glUniform1f(treeWind, WIND);
    }

    void renderFrame(EngineRenderer.RenderResult r, long frameIndex, long checksum,
            int[] fbo, int[] tex) {
        int n = config.instanceCount();
        int passes = config.renderPasses();
        instanceUpload.clear();
        instanceUpload.put(instanceData, 0, n * ForestMesh.INSTANCE_FLOATS);
        instanceUpload.flip();
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[6]);
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0,
                n * ForestMesh.INSTANCE_FLOATS * Float.BYTES, instanceUpload);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
        if (leaves != null) {
            leafUpload.clear();
            leafUpload.put(leaves.instanceData(), 0,
                    leaves.count() * ForestLeaves.INSTANCE_FLOATS);
            leafUpload.flip();
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, leafVbo);
            GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0,
                    leaves.count() * ForestLeaves.INSTANCE_FLOATS * Float.BYTES, leafUpload);
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
        }

        float time = (float) (frameIndex & 0xffffL) * 0.016f;
        computeCamera(frameIndex);

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, materialTextures[0]);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE4);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, materialTextures[1]);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE5);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, materialTextures[2]);

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, shadowFbo);
        GLES30.glViewport(0, 0, shadowPx, shadowPx);
        GLES30.glEnable(GLES30.GL_DEPTH_TEST);
        GLES30.glDepthFunc(GLES30.GL_LEQUAL);
        GLES30.glDepthMask(true);
        GLES30.glDisable(GLES30.GL_BLEND);
        GLES30.glDisable(GLES30.GL_CULL_FACE);
        GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT);
        GLES30.glEnable(GLES30.GL_POLYGON_OFFSET_FILL);
        GLES30.glPolygonOffset(1f, 2f);

        GLES30.glUseProgram(shadowTerrainProg);
        GLES30.glUniformMatrix4fv(stLightViewProj, 1, false, lightViewProj, 0);
        GLES30.glBindVertexArray(terrainVao);
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, mesh.terrainIndexCount,
                GLES30.GL_UNSIGNED_SHORT, 0);
        r.drawCalls++;

        GLES30.glUseProgram(shadowTreeProg);
        GLES30.glUniformMatrix4fv(shtLightViewProj, 1, false, lightViewProj, 0);
        GLES30.glUniform1f(shtTime, time);
        GLES30.glUniform1f(shtWind, WIND);
        GLES30.glUniform3f(shtCameraPos, eye[0], eye[1], eye[2]);
        GLES30.glUniform1i(shtMaterialPass, 0);
        GLES30.glBindVertexArray(woodVao);
        GLES30.glDrawElementsInstanced(GLES30.GL_TRIANGLES, mesh.woodIndexCount,
                GLES30.GL_UNSIGNED_SHORT, 0, n);
        r.drawCalls++;
        GLES30.glUniform1i(shtMaterialPass, 1);
        GLES30.glBindVertexArray(foliageVao);
        GLES30.glDrawElementsInstanced(GLES30.GL_TRIANGLES, mesh.foliageIndexCount,
                GLES30.GL_UNSIGNED_SHORT, 0, n);
        r.drawCalls++;
        GLES30.glDisable(GLES30.GL_POLYGON_OFFSET_FILL);
        r.completedInstances += n;
        EngineRenderer.checkGl("forest shadow pass");

        for (int pass = 1; pass < passes; pass++) {
            int target = (pass - 1) & 1;
            jitteredViewProj(pass);
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[target]);
            GLES30.glViewport(0, 0, fboW, fboH);
            GLES30.glDepthMask(true);
            GLES30.glClearColor(0.6f, 0.68f, 0.74f, 1f);
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT | GLES30.GL_DEPTH_BUFFER_BIT);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadowTex);

            GLES30.glEnable(GLES30.GL_CULL_FACE);
            GLES30.glUseProgram(terrainProg);
            setTerrainSceneUniforms(time, frameIndex, checksum);
            GLES30.glBindVertexArray(terrainVao);
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, mesh.terrainIndexCount,
                    GLES30.GL_UNSIGNED_SHORT, 0);
            r.drawCalls++;

            GLES30.glUseProgram(treeProg);
            setTreeSceneUniforms(time, frameIndex, checksum);
            GLES30.glUniform1i(treeMaterialPass, 0);
            GLES30.glBindVertexArray(woodVao);
            GLES30.glDrawElementsInstanced(GLES30.GL_TRIANGLES, mesh.woodIndexCount,
                    GLES30.GL_UNSIGNED_SHORT, 0, n);
            r.drawCalls++;

            GLES30.glDisable(GLES30.GL_CULL_FACE);
            GLES30.glUniform1i(treeMaterialPass, 1);
            GLES30.glBindVertexArray(foliageVao);
            GLES30.glDrawElementsInstanced(GLES30.GL_TRIANGLES, mesh.foliageIndexCount,
                    GLES30.GL_UNSIGNED_SHORT, 0, n);
            r.drawCalls++;

            if (leaves != null) {
                GLES30.glUseProgram(leafProg);
                GLES30.glUniformMatrix4fv(leafViewProj, 1, false, viewProj, 0);
                GLES30.glUniform3f(leafCamRight, right[0], right[1], right[2]);
                GLES30.glUniform3f(leafCamUp, up[0], up[1], up[2]);
                GLES30.glUniform3f(leafCamForward, fwd[0], fwd[1], fwd[2]);
                GLES30.glUniform3f(leafCamPos, eye[0], eye[1], eye[2]);
                GLES30.glUniform3f(leafSunDir, SUN_DIR[0], SUN_DIR[1], SUN_DIR[2]);
                GLES30.glUniform1f(leafTime, time);
                GLES30.glUniform1f(leafChecksum, (float) (checksum & 0xffffffL));
                GLES30.glUniform1f(leafFogDensity, FOG_DENSITY);
                GLES30.glBindVertexArray(leafVao);
                GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4,
                        leaves.count());
                r.drawCalls++;
                r.completedInstances += leaves.count();
            }

            GLES30.glDepthMask(false);
            GLES30.glUseProgram(skyProg);
            GLES30.glUniform3f(skyCamRight, right[0], right[1], right[2]);
            GLES30.glUniform3f(skyCamUp, up[0], up[1], up[2]);
            GLES30.glUniform3f(skyCamForward, fwd[0], fwd[1], fwd[2]);
            GLES30.glUniform2f(skyProjScale,
                    PROJ_TAN * ((float) fboW / Math.max(1, fboH)), PROJ_TAN);
            GLES30.glUniform3f(skySunDir, SUN_DIR[0], SUN_DIR[1], SUN_DIR[2]);
            GLES30.glUniform1f(skyTime, time);
            GLES30.glUniform1f(skyFogDensity, FOG_DENSITY);
            GLES30.glBindVertexArray(quadVao);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
            r.drawCalls++;

            GLES30.glEnable(GLES30.GL_BLEND);
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA);
            GLES30.glUseProgram(treeProg);
            GLES30.glUniform1i(treeMaterialPass, 2);
            GLES30.glBindVertexArray(foliageVao);
            GLES30.glDrawElementsInstanced(GLES30.GL_TRIANGLES, mesh.foliageIndexCount,
                    GLES30.GL_UNSIGNED_SHORT, 0, n);
            r.drawCalls++;
            GLES30.glDisable(GLES30.GL_BLEND);
            GLES30.glDepthMask(true);
            r.completedInstances += n;
            EngineRenderer.checkGl("forest color pass");
        }

        int last = (passes - 2) & 1;
        int prev = passes >= 3 ? (last ^ 1) : last;
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        GLES30.glViewport(0, 0, dispW, dispH);
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDisable(GLES30.GL_CULL_FACE);
        GLES30.glClearColor(0f, 0f, 0f, 1f);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
        GLES30.glUseProgram(postProg);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[last]);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[prev]);
        GLES30.glUniform1f(postBlend, passes >= 3 ? 0.5f : 0f);
        GLES30.glUniform1f(postTime, time);
        GLES30.glUniform1f(postChecksum, (float) (checksum & 0xffffffL));
        GLES30.glBindVertexArray(quadVao);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
        r.drawCalls++;
    }

    void releaseGl() {
        if (shadowTerrainProg != 0) {
            GLES30.glDeleteProgram(shadowTerrainProg);
            shadowTerrainProg = 0;
        }
        if (shadowTreeProg != 0) {
            GLES30.glDeleteProgram(shadowTreeProg);
            shadowTreeProg = 0;
        }
        if (terrainProg != 0) {
            GLES30.glDeleteProgram(terrainProg);
            terrainProg = 0;
        }
        if (treeProg != 0) {
            GLES30.glDeleteProgram(treeProg);
            treeProg = 0;
        }
        if (skyProg != 0) {
            GLES30.glDeleteProgram(skyProg);
            skyProg = 0;
        }
        if (postProg != 0) {
            GLES30.glDeleteProgram(postProg);
            postProg = 0;
        }
        if (leafProg != 0) {
            GLES30.glDeleteProgram(leafProg);
            leafProg = 0;
        }
        if (vbo[0] != 0) {
            GLES30.glDeleteBuffers(8, vbo, 0);
            for (int i = 0; i < vbo.length; i++) {
                vbo[i] = 0;
            }
        }
        if (terrainVao != 0 || woodVao != 0 || foliageVao != 0 || quadVao != 0) {
            int[] vaos = {terrainVao, woodVao, foliageVao, quadVao};
            GLES30.glDeleteVertexArrays(4, vaos, 0);
            terrainVao = 0;
            woodVao = 0;
            foliageVao = 0;
            quadVao = 0;
        }
        if (shadowTex != 0) {
            int[] textures = {shadowTex};
            GLES30.glDeleteTextures(1, textures, 0);
            shadowTex = 0;
        }
        if (shadowFbo != 0) {
            int[] framebuffers = {shadowFbo};
            GLES30.glDeleteFramebuffers(1, framebuffers, 0);
            shadowFbo = 0;
        }
        if (materialTextures[0] != 0 || materialTextures[1] != 0 || materialTextures[2] != 0) {
            GLES30.glDeleteTextures(3, materialTextures, 0);
            materialTextures[0] = 0;
            materialTextures[1] = 0;
            materialTextures[2] = 0;
        }
        if (leafVbo != 0) {
            GLES30.glDeleteBuffers(1, new int[] {leafVbo}, 0);
            leafVbo = 0;
        }
        if (leafVao != 0) {
            GLES30.glDeleteVertexArrays(1, new int[] {leafVao}, 0);
            leafVao = 0;
        }
    }

    ForestMesh mesh() {
        return mesh;
    }
}
