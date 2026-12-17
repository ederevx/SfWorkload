/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.opengl.Matrix;
import android.os.SystemClock;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.function.BooleanSupplier;

/**
 * EGL/GLES3 renderer owned by persistent worker 0 for the engine_gles3 payload.
 *
 * <p>All GL objects, shaders, buffers and textures are created during {@link #initialize} and
 * reused; the measured path performs no GL object/buffer allocation, shader compilation, readback
 * or forced sync.
 */
final class EngineRenderer implements AutoCloseable {

    static final class RenderResult {
        long renderStartNs = -1L;
        long drawEndNs = -1L;
        long swapStartNs = -1L;
        long swapEndNs = -1L;
        int drawCalls;
        int passes;
        int completedInstances;
        long checksum;
        boolean success;
        String error;
    }

    private static final int EGL_OPENGL_ES3_BIT = 0x40;

    private final RunConfig config;
    private int ownerTid = -1;
    private boolean initialized;
    private boolean closed;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private Surface surface;

    private String eglVendor = "";
    private String eglRenderer = "";
    private String eglVersion = "";
    private String shaderCompileStatus = "not_compiled";
    private int displayWidth;
    private int displayHeight;
    private int fboWidth;
    private int fboHeight;

    private EngineMesh mesh;
    private float[] instanceData;
    private int sceneProgram;
    private int finalProgram;
    private int meshVao;
    private int meshVbo;
    private int meshIbo;
    private int quadVao;
    private int quadVbo;
    private final int[] fbo = new int[2];
    private final int[] tex = new int[2];
    private final int[] depthRb = new int[2];

    private int sceneMvp;
    private int sceneInstance;
    private int sceneTime;
    private int sceneIterations;
    private int sceneSequence;
    private int sceneChecksum;
    private int finalTex;
    private int finalTime;
    private int finalChecksum;

    private final float[] mvp = new float[16];
    private final float[] quadData = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
    private final RenderResult renderResult = new RenderResult();
    private final ForestRenderer forest;

    EngineRenderer(RunConfig config) {
        this.config = config;
        this.forest = config.isForestGles() ? new ForestRenderer(config) : null;
    }

    void initialize(Surface targetSurface, int ownerTid) throws Exception {
        if (initialized) {
            throw new IllegalStateException("engine renderer is already initialized");
        }
        if (closed) {
            throw new IllegalStateException("engine renderer is closed");
        }
        if (targetSurface == null || !targetSurface.isValid()) {
            throw new IllegalStateException("engine surface is null or invalid");
        }
        this.surface = targetSurface;
        this.ownerTid = ownerTid;
        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                throw new IllegalStateException("eglGetDisplay failed");
            }
            int[] major = new int[1];
            int[] minor = new int[1];
            if (!EGL14.eglInitialize(eglDisplay, major, 0, minor, 0)) {
                throw new IllegalStateException("eglInitialize failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError()));
            }
            int[] configAttribs = {
                    EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 16,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numConfigs = new int[1];
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1,
                    numConfigs, 0) || numConfigs[0] < 1) {
                throw new IllegalStateException("eglChooseConfig failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError()));
            }
            int[] surfaceAttribs = {EGL14.EGL_NONE};
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], targetSurface,
                    surfaceAttribs, 0);
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                throw new IllegalStateException("eglCreateWindowSurface failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError()));
            }
            int[] contextAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE};
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                    contextAttribs, 0);
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                throw new IllegalStateException("eglCreateContext failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError()));
            }
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw new IllegalStateException("eglMakeCurrent failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError()));
            }
            eglVendor = nullToEmpty(GLES20.glGetString(GLES20.GL_VENDOR));
            eglRenderer = nullToEmpty(GLES20.glGetString(GLES20.GL_RENDERER));
            eglVersion = nullToEmpty(GLES20.glGetString(GLES20.GL_VERSION));
            int[] width = new int[1];
            int[] height = new int[1];
            if (!EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, width, 0)
                    || !EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, height, 0)
                    || width[0] <= 0 || height[0] <= 0) {
                throw new IllegalStateException("eglQuerySurface returned invalid size");
            }
            displayWidth = width[0];
            displayHeight = height[0];
            fboWidth = Math.max(1, (int) Math.round((double) displayWidth
                    * config.renderScalePermille() / 1000.0));
            fboHeight = Math.max(1, (int) Math.round((double) displayHeight
                    * config.renderScalePermille() / 1000.0));

            if (forest != null) {
                createFramebuffers();
                forest.initialize(fboWidth, fboHeight, displayWidth, displayHeight);
                shaderCompileStatus = "ok";
            } else {
                sceneProgram = linkProgram(EngineShaders.SCENE_VERTEX, EngineShaders.SCENE_FRAGMENT);
                finalProgram = linkProgram(EngineShaders.FINAL_VERTEX, EngineShaders.FINAL_FRAGMENT);
                sceneMvp = GLES30.glGetUniformLocation(sceneProgram, "uMvp");
                sceneInstance = GLES30.glGetUniformLocation(sceneProgram, "uInstance");
                sceneTime = GLES30.glGetUniformLocation(sceneProgram, "uTime");
                sceneIterations = GLES30.glGetUniformLocation(sceneProgram, "uIterations");
                sceneSequence = GLES30.glGetUniformLocation(sceneProgram, "uSequence");
                sceneChecksum = GLES30.glGetUniformLocation(sceneProgram, "uChecksum");
                finalTex = GLES30.glGetUniformLocation(finalProgram, "uTex");
                finalTime = GLES30.glGetUniformLocation(finalProgram, "uTime");
                finalChecksum = GLES30.glGetUniformLocation(finalProgram, "uChecksum");
                requireUniform(sceneMvp, "uMvp");
                requireUniform(sceneInstance, "uInstance");
                requireUniform(sceneTime, "uTime");
                requireUniform(sceneIterations, "uIterations");
                requireUniform(sceneSequence, "uSequence");
                requireUniform(sceneChecksum, "uChecksum");
                requireUniform(finalTex, "uTex");
                requireUniform(finalTime, "uTime");
                requireUniform(finalChecksum, "uChecksum");
                shaderCompileStatus = "ok";

                mesh = EngineMesh.build(config.meshGrid());
                instanceData = new float[config.instanceCount() * 4];
                createMeshBuffers();
                createQuadBuffer();
                createFramebuffers();
            }
            initialized = true;
        } catch (Exception e) {
            shaderCompileStatus = shaderCompileStatus.startsWith("error")
                    ? shaderCompileStatus : "error: " + e.getMessage();
            close();
            throw e;
        }
    }

    private void createMeshBuffers() {
        int[] handles = new int[3];
        GLES30.glGenVertexArrays(1, handles, 0);
        meshVao = handles[0];
        GLES30.glBindVertexArray(meshVao);
        int[] buffers = new int[2];
        GLES30.glGenBuffers(2, buffers, 0);
        meshVbo = buffers[0];
        meshIbo = buffers[1];
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, meshVbo);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, mesh.vertexCount * 6 * Float.BYTES,
                mesh.vertices, GLES30.GL_STATIC_DRAW);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, meshIbo);
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, mesh.indexCount * Short.BYTES,
                mesh.indices, GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 6 * Float.BYTES, 0);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 6 * Float.BYTES, 3 * Float.BYTES);
        GLES30.glBindVertexArray(0);
        checkGl("createMeshBuffers");
    }

    private void createQuadBuffer() {
        int[] handlers = new int[2];
        GLES30.glGenVertexArrays(1, handlers, 0);
        quadVao = handlers[0];
        int[] buffers = new int[1];
        GLES30.glGenBuffers(1, buffers, 0);
        quadVbo = buffers[0];
        FloatBuffer buffer = ByteBuffer.allocateDirect(quadData.length * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        buffer.put(quadData).position(0);
        GLES30.glBindVertexArray(quadVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quadData.length * Float.BYTES, buffer,
                GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 2 * Float.BYTES, 0);
        GLES30.glBindVertexArray(0);
        checkGl("createQuadBuffer");
    }

    private void createFramebuffers() {
        GLES30.glGenFramebuffers(2, fbo, 0);
        GLES30.glGenTextures(2, tex, 0);
        GLES30.glGenRenderbuffers(2, depthRb, 0);
        for (int i = 0; i < 2; i++) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[i]);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, fboWidth, fboHeight,
                    0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER,
                    GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER,
                    GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S,
                    GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T,
                    GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[i]);
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D, tex[i], 0);
            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, depthRb[i]);
            GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES20.GL_DEPTH_COMPONENT16,
                    fboWidth, fboHeight);
            GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER,
                    GLES30.GL_DEPTH_ATTACHMENT, GLES30.GL_RENDERBUFFER, depthRb[i]);
            int status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER);
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("FBO " + i + " incomplete: 0x"
                        + Integer.toHexString(status));
            }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, 0);
        checkGl("createFramebuffers");
    }

    static int linkProgram(String vertexSource, String fragmentSource) {
        int vertex = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource);
        int fragment = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES30.glCreateProgram();
        GLES30.glAttachShader(program, vertex);
        GLES30.glAttachShader(program, fragment);
        GLES30.glLinkProgram(program);
        int[] status = new int[1];
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0);
        if (status[0] == 0) {
            String log = GLES30.glGetProgramInfoLog(program);
            GLES30.glDeleteShader(vertex);
            GLES30.glDeleteShader(fragment);
            GLES30.glDeleteProgram(program);
            throw new IllegalStateException("shader link failed: " + log);
        }
        GLES30.glDeleteShader(vertex);
        GLES30.glDeleteShader(fragment);
        return program;
    }

    private static int compileShader(int type, String source) {
        int shader = GLES30.glCreateShader(type);
        if (shader == 0) {
            throw new IllegalStateException("glCreateShader failed");
        }
        GLES30.glShaderSource(shader, source);
        GLES30.glCompileShader(shader);
        int[] status = new int[1];
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            String log = GLES30.glGetShaderInfoLog(shader);
            GLES30.glDeleteShader(shader);
            throw new IllegalStateException("shader compile failed: " + log);
        }
        return shader;
    }

    static void requireUniform(int location, String name) {
        if (location < 0) {
            throw new IllegalStateException("shader uniform missing or optimized out: " + name);
        }
    }

    static void checkGl(String step) {
        int error = GLES20.glGetError();
        if (error != GLES20.GL_NO_ERROR) {
            throw new IllegalStateException(step + " GL error 0x" + Integer.toHexString(error));
        }
    }

    private static void checkGl(int pass) {
        int error = GLES20.glGetError();
        if (error != GLES20.GL_NO_ERROR) {
            throw new IllegalStateException("scene pass " + pass + " GL error 0x"
                    + Integer.toHexString(error));
        }
    }

    /** Fills this worker's deterministic slice of the preallocated instance transform array. */
    long fillInstanceSlice(int workerIndex, int workerCount, long sequence, long seed,
            long checksum, BooleanSupplier cancelled) {
        if (forest != null) {
            if (workerCount > 0) {
                return forest.fillInstanceSlice(workerIndex, workerCount, sequence, cancelled);
            }
            return 0L;
        }
        float[] data = instanceData;
        if (data == null || workerCount <= 0) {
            return 0L;
        }
        for (int i = Math.max(0, workerIndex); i < config.instanceCount(); i += workerCount) {
            long state = mix64(seed ^ sequence * 0xD1B54A32D192ED03L
                    ^ ((long) i * 0x94D049BB133111EBL) ^ checksum);
            float x = ((float) ((state >>> 8) & 0xffff) / 32767.5f - 1f) * 0.92f;
            float y = ((float) ((state >>> 24) & 0xffff) / 32767.5f - 1f) * 0.92f;
            float z = ((float) ((state >>> 40) & 0xffff) / 32767.5f - 1f) * 0.5f;
            float rotation = (float) ((state >>> 17) & 0xffff) / 65535f * 6.2831853f;
            int offset = i * 4;
            data[offset] = x;
            data[offset + 1] = y;
            data[offset + 2] = z;
            data[offset + 3] = rotation;
        }
        return 0L;
    }

    /** Renders one measured cycle; only a successful swap sets {@link RenderResult#success}. */
    RenderResult render(long frameIndex, long seed, long checksum, long deadlineNs) {
        RenderResult result = renderResult;
        result.renderStartNs = SystemClock.uptimeNanos();
        result.drawEndNs = -1L;
        result.swapStartNs = -1L;
        result.swapEndNs = -1L;
        result.drawCalls = 0;
        result.passes = config.renderPasses();
        result.completedInstances = 0;
        result.checksum = checksum;
        result.success = false;
        result.error = null;
        if (!initialized) {
            result.error = "engine renderer is not initialized";
            return result;
        }
        if (closed) {
            result.error = "engine renderer is closed";
            return result;
        }
        if (surface == null || !surface.isValid()) {
            result.error = "engine surface was lost";
            return result;
        }
        if (result.renderStartNs >= deadlineNs) {
            result.error = "engine render deadline exceeded before draw";
            return result;
        }
        try {
            if (forest != null) {
                forest.renderFrame(result, frameIndex, checksum, fbo, tex);
            } else {
                int passes = Math.max(1, config.renderPasses());
                float aspect = (float) fboWidth / Math.max(1, fboHeight);
                for (int pass = 0; pass < passes; pass++) {
                    int target = pass % 2;
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[target]);
                    GLES30.glViewport(0, 0, fboWidth, fboHeight);
                    GLES30.glEnable(GLES30.GL_DEPTH_TEST);
                    GLES30.glDepthFunc(GLES30.GL_LEQUAL);
                    GLES30.glClearColor(0.02f, 0.03f, 0.05f, 1f);
                    GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT | GLES30.GL_DEPTH_BUFFER_BIT);
                    GLES30.glUseProgram(sceneProgram);
                    Matrix.setIdentityM(mvp, 0);
                    Matrix.perspectiveM(mvp, 0, 52f, aspect, 0.1f, 30f);
                    Matrix.translateM(mvp, 0, 0f, 0f, -4.2f);
                    Matrix.rotateM(mvp, 0,
                            (float) ((frameIndex * 2.3 + pass * 17.0) % 360.0), 0.35f, 1f, 0.12f);
                    GLES30.glUniformMatrix4fv(sceneMvp, 1, false, mvp, 0);
                    GLES30.glUniform1f(sceneTime, (float) (frameIndex & 0xffff) * 0.016f
                            + pass * 0.37f);
                    GLES30.glUniform1i(sceneIterations, config.shaderIterations());
                    GLES30.glUniform1f(sceneSequence, (float) (frameIndex & 0xffff));
                    GLES30.glUniform1f(sceneChecksum, (float) (checksum & 0xffffffL));
                    GLES30.glBindVertexArray(meshVao);
                    int instances = config.instanceCount();
                    for (int i = 0; i < instances; i++) {
                        int offset = i * 4;
                        GLES30.glUniform4f(sceneInstance, instanceData[offset],
                                instanceData[offset + 1], instanceData[offset + 2],
                                instanceData[offset + 3]);
                        GLES30.glDrawElements(GLES30.GL_TRIANGLES, mesh.indexCount,
                                GLES30.GL_UNSIGNED_SHORT, 0);
                        result.drawCalls++;
                        result.completedInstances++;
                    }
                    checkGl(pass);
                }
                int last = (passes - 1) % 2;
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
                GLES30.glViewport(0, 0, displayWidth, displayHeight);
                GLES30.glDisable(GLES30.GL_DEPTH_TEST);
                GLES30.glClearColor(0f, 0f, 0f, 1f);
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
                GLES30.glUseProgram(finalProgram);
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[last]);
                GLES30.glUniform1i(finalTex, 0);
                GLES30.glUniform1f(finalTime, (float) (frameIndex & 0xffff) * 0.016f);
                GLES30.glUniform1f(finalChecksum, (float) (checksum & 0xffffffL));
                GLES30.glBindVertexArray(quadVao);
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
                result.drawCalls++;
            }
            result.drawEndNs = SystemClock.uptimeNanos();
            checkGl("final pass");
            result.swapStartNs = SystemClock.uptimeNanos();
            boolean swapped = EGL14.eglSwapBuffers(eglDisplay, eglSurface);
            result.swapEndNs = SystemClock.uptimeNanos();
            if (!swapped) {
                result.error = "eglSwapBuffers failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError());
                result.success = false;
                return result;
            }
            result.success = true;
        } catch (RuntimeException e) {
            result.success = false;
            result.error = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        return result;
    }

    String eglVendor() {
        return eglVendor;
    }

    String eglRenderer() {
        return eglRenderer;
    }

    String eglVersion() {
        return eglVersion;
    }

    String shaderHashes() {
        return forest != null ? ForestShaders.hashes(config.hasForestLeaves())
                : EngineShaders.hashes();
    }

    String shaderCompileStatus() {
        return shaderCompileStatus;
    }

    int displayWidth() {
        return displayWidth;
    }

    int displayHeight() {
        return displayHeight;
    }

    int fboWidth() {
        return fboWidth;
    }

    int fboHeight() {
        return fboHeight;
    }

    int ownerTid() {
        return ownerTid;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        initialized = false;
        try {
            if (eglDisplay != null && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                releaseGl();
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                }
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface);
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext);
                }
                EGL14.eglTerminate(eglDisplay);
            }
        } catch (RuntimeException ignored) {
            // Cleanup continues; the worker is exiting.
        } finally {
            eglDisplay = EGL14.EGL_NO_DISPLAY;
            eglContext = EGL14.EGL_NO_CONTEXT;
            eglSurface = EGL14.EGL_NO_SURFACE;
            surface = null;
        }
    }

    private void releaseGl() {
        if (forest != null) {
            forest.releaseGl();
        }
        if (sceneProgram != 0) {
            GLES30.glDeleteProgram(sceneProgram);
            sceneProgram = 0;
        }
        if (finalProgram != 0) {
            GLES30.glDeleteProgram(finalProgram);
            finalProgram = 0;
        }
        if (meshVbo != 0 || meshIbo != 0) {
            GLES30.glDeleteBuffers(2, new int[] {meshVbo, meshIbo}, 0);
            meshVbo = 0;
            meshIbo = 0;
        }
        if (quadVbo != 0) {
            GLES30.glDeleteBuffers(1, new int[] {quadVbo}, 0);
            quadVbo = 0;
        }
        if (meshVao != 0) {
            GLES30.glDeleteVertexArrays(1, new int[] {meshVao}, 0);
            meshVao = 0;
        }
        if (quadVao != 0) {
            GLES30.glDeleteVertexArrays(1, new int[] {quadVao}, 0);
            quadVao = 0;
        }
        GLES30.glDeleteTextures(2, tex, 0);
        GLES30.glDeleteRenderbuffers(2, depthRb, 0);
        GLES30.glDeleteFramebuffers(2, fbo, 0);
        tex[0] = tex[1] = 0;
        depthRb[0] = depthRb[1] = 0;
        fbo[0] = fbo[1] = 0;
    }

    private static long mix64(long value) {
        value ^= value >>> 30;
        value *= 0xBF58476D1CE4E5B9L;
        value ^= value >>> 27;
        value *= 0x94D049BB133111EBL;
        value ^= value >>> 31;
        return value;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
