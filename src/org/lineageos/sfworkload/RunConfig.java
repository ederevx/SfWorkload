/*
 * Copyright (c) 2026 Edrick Sinsuan
 *
 * SPDX-License-Identifier: MIT
 */
package org.lineageos.sfworkload;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.res.AssetManager;
import android.os.Bundle;
import android.os.IBinder;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Effective, immutable description of one workload run.
 *
 * <p>The configuration is read from {@code assets/default-run.json} and every field supplied in the
 * instrumentation argument {@code config_json} replaces the asset value as a whole; arrays are
 * replaced, never merged, so the derived layer count, position period and buffers-per-layer always
 * follow the arrays that were actually supplied.
 *
 * <p>Nothing is accepted by coercion: every integer field must be a whole JSON number, so a
 * fractional value is rejected instead of being truncated into a different configuration.
 *
 * <p>Size and pace are bounded by explicit resource budgets that the configuration carries
 * ({@code max_total_buffer_bytes}, {@code max_position_entries}, {@code max_campaign_ms}). Edge
 * length, layer count, period and repetition count are derived from those budgets rather than from
 * fixed numbers, so a larger budget is a configuration change, not a code change. Only arithmetic
 * guards (int and long overflow, addressable buffer size) remain as constants.
 *
 * <p>The instance carries the repetition index as well, because layer debug names embed it; it is
 * not a JSON field and {@link #withRepetition(int)} is the only way to set it. The run identity is
 * frozen here too: a configuration without {@code run_id} gets one generated before the hash is
 * taken, so the hash, the layer names and the ledger all name the same run.
 */
final class RunConfig {

    /** Asset holding the baseline configuration. */
    private static final String ASSET_NAME = "default-run.json";

    /** Instrumentation argument carrying the override object. */
    static final String EXTRA_CONFIG_JSON = "config_json";

    /**
     * Protocol-owned sentinel for a vsyncId that carries no frame timeline. It is not a tunable:
     * the platform hands it out when a callback has no usable timeline, and a repetition that sees
     * it cannot attribute frames.
     */
    static final long NO_VSYNC_ID = -1L;

    private static final Set<String> KNOWN_FIELDS = new TreeSet<>(Arrays.asList(
            "schema_version",
            "run_id",
            "width_px",
            "height_px",
            "positions",
            "colors_argb",
            "alpha",
            "opaque",
            "z_order",
            "allow_overlap",
            "warmup_ms",
            "duration_ms",
            "repetitions",
            "prepare_timeout_ms",
            "callback_timeout_ms",
            "drain_timeout_ms",
            "reset_settle_ms",
            "evidence_timeout_ms",
            "destruction_timeout_ms",
            "max_callbacks",
            "phase_slack_ms",
            "liveness_min_period_ms",
            "liveness_period_divisor",
            "refresh_hz_tolerance",
            "max_total_buffer_bytes",
            "max_position_entries",
            "max_campaign_ms",
            "max_inline_text",
            "required_display_id",
            "required_mode_id",
            "required_refresh_hz",
            "required_rotation",
            "required_brightness",
            "mode",
            "seed",
            "work_units",
            "target_duration_ms",
            "worker_count",
            "burst_period_cycles",
            "burst_length_cycles",
            "burst_work_units",
            "hwui_draw_ops",
            "payload",
            "coverage_permille",
            "mesh_grid",
            "instance_count",
            "shader_iterations",
            "render_passes",
            "render_scale_permille",
            "animate_transform",
            "forest_branch_count",
            "forest_shadow_map_px",
            "forest_leaf_physics_version",
            "forest_leaf_count",
            "forest_leaf_substeps"));

    static final String MODE_SF = "sf";
    static final String MODE_HWUI = "hwui";
    static final String MODE_APP = "app";
    static final String MODE_GAME = "game";
    static final String PAYLOAD_LEGACY = "legacy";
    static final String PAYLOAD_SF_COMPOSITE = "sf_composite";
    static final String PAYLOAD_HWUI_AGSL = "hwui_agsl";
    static final String PAYLOAD_ENGINE_GLES3 = "engine_gles3";
    static final String PAYLOAD_FOREST_GLES3 = "forest_gles3";
    private static final Set<String> KNOWN_PAYLOADS = Set.of(PAYLOAD_LEGACY,
            PAYLOAD_SF_COMPOSITE, PAYLOAD_HWUI_AGSL, PAYLOAD_ENGINE_GLES3,
            PAYLOAD_FOREST_GLES3);
    static final String PACKAGE_NORMAL = "org.lineageos.sfworkload";
    static final String PACKAGE_GAME = "org.lineageos.sfworkload.game";

    private static final int DEFAULT_SEED = 1;
    private static final int DEFAULT_WORK_UNITS = 20000;
    private static final int DEFAULT_TARGET_DURATION_MS = 16;
    private static final int DEFAULT_WORKER_COUNT = 1;
    private static final int DEFAULT_HWUI_DRAW_OPS = 600;
    private static final int MAX_WORK_UNITS = 10000000;
    private static final int MAX_HWUI_DRAW_OPS = 20000;
    private static final int MAX_TARGET_DURATION_MS = 1000;
    private static final int MAX_WORKER_COUNT = 4;
    private static final int MAX_BURST_PERIOD_CYCLES = 100000;
    private static final int DEFAULT_COVERAGE_PERMILLE = 1000;
    private static final int DEFAULT_MESH_GRID = 32;
    private static final int DEFAULT_INSTANCE_COUNT = 16;
    private static final int DEFAULT_SHADER_ITERATIONS = 4;
    private static final int DEFAULT_RENDER_PASSES = 1;
    private static final int DEFAULT_RENDER_SCALE_PERMILLE = 1000;
    private static final int MIN_COVERAGE_PERMILLE = 100;
    private static final int MAX_COVERAGE_PERMILLE = 1000;
    private static final int MIN_MESH_GRID = 4;
    private static final int MAX_MESH_GRID = 128;
    private static final int MIN_INSTANCE_COUNT = 1;
    private static final int MAX_INSTANCE_COUNT = 256;
    private static final int MIN_SHADER_ITERATIONS = 1;
    private static final int MAX_SHADER_ITERATIONS = 64;
    private static final int MIN_RENDER_PASSES = 1;
    private static final int MAX_RENDER_PASSES = 8;
    private static final int MIN_RENDER_SCALE_PERMILLE = 250;
    private static final int MAX_RENDER_SCALE_PERMILLE = 1000;
    private static final int DEFAULT_FOREST_BRANCH_COUNT = 4;
    private static final int MIN_FOREST_BRANCH_COUNT = 2;
    private static final int MAX_FOREST_BRANCH_COUNT = 8;
    private static final int DEFAULT_FOREST_SHADOW_MAP_PX = 1024;
    private static final int MIN_FOREST_SHADOW_MAP_PX = 256;
    private static final int MAX_FOREST_SHADOW_MAP_PX = 2048;
    private static final int DEFAULT_FOREST_LEAF_PHYSICS_VERSION = 0;
    private static final int MIN_FOREST_LEAF_PHYSICS_VERSION = 0;
    private static final int MAX_FOREST_LEAF_PHYSICS_VERSION = 1;
    private static final int DEFAULT_FOREST_LEAF_COUNT = 0;
    private static final int MIN_FOREST_LEAF_COUNT = 0;
    private static final int MAX_FOREST_LEAF_COUNT = 16384;
    private static final int DEFAULT_FOREST_LEAF_SUBSTEPS = 0;
    private static final int MIN_FOREST_LEAF_SUBSTEPS = 0;
    private static final int MAX_FOREST_LEAF_SUBSTEPS = 8;
    private static final int MIN_FOREST_RENDER_PASSES = 2;
    private static final int MIN_FOREST_INSTANCE_COUNT = 4;
    /** Draws per frame: shadow (terrain, wood, foliage) + per color pass (terrain, wood,
     *  foliage cutout, sky, foliage fringe) + post. */
    static final int FOREST_SHADOW_DRAWS = 3;
    static final int FOREST_COLOR_DRAWS = 5;
    static final int FOREST_POST_DRAWS = 1;

    static int forestDrawCallsPerFrame(int renderPasses) {
        return FOREST_SHADOW_DRAWS + FOREST_COLOR_DRAWS * (renderPasses - 1)
                + FOREST_POST_DRAWS;
    }

    int forestDrawCallsPerFrame() {
        return forestDrawCallsPerFrame(renderPasses)
                + (hasForestLeaves() ? renderPasses - 1 : 0);
    }

    int forestCompletedInstancesPerFrame() {
        return instanceCount * renderPasses + forestLeafCount * (renderPasses - 1);
    }
    /** Upper bound for per-callback evidence rows; keeps frame+metric+session buffers bounded. */
    private static final int MAX_MODE_CALLBACKS = 20000;
    private static final int MAX_EVIDENCE_SUFFIX_BYTES = Math.max(
            Math.max("-mode.csv".length(), "-sess.csv".length()),
            Math.max("-render.csv".length(),
                    Math.max("-config.txt".length(), "-campaign.txt".length())));

    private static final int SCHEMA_VERSION = 1;

    /** RGBA_8888: four bytes per pixel, the only format this workload uses. */
    private static final long BYTES_PER_PIXEL = 4L;

    /**
     * The run identity is part of the evidence file name. The length bound is derived from the
     * kernel's file-name limit ({@code NAME_MAX} = 255 bytes on ext4 and f2fs) minus everything the
     * name carries besides the identity, so a configuration cannot name a file the filesystem
     * refuses.
     */
    private static final int MAX_FILE_NAME_BYTES = 255;

    private static final String RECORDS_FILE_PREFIX = "sfworkload-";

    private static final String RECORDS_FILE_SUFFIX = ".csv";

    private static final String CONFIG_FILE_SUFFIX = "-config.txt";

    private static final String CAMPAIGN_FILE_SUFFIX = "-campaign.txt";

    /** {@code -r} between the identity and the repetition number. */
    private static final int REPETITION_MARKER_BYTES = 2;

    /**
     * Digits the repetition number can occupy. Derived, not reserved: a fixed five-digit allowance
     * was wrong for a configuration whose repetitions exceed 99999, and the bound below is the one
     * the longest evidence name actually needs.
     */
    static int repetitionDigits(int repetitions) {
        return repetitions <= 1 ? 1 : Integer.toString(repetitions - 1).length();
    }

    /** Widest tail any evidence name carries besides the identity, in bytes. */
    static int evidenceTailBytes(int repetitions) {
        int digits = repetitionDigits(repetitions);
        int rowTail = REPETITION_MARKER_BYTES + digits + MAX_EVIDENCE_SUFFIX_BYTES;
        return Math.max(rowTail, Math.max(CONFIG_FILE_SUFFIX.length(),
                CAMPAIGN_FILE_SUFFIX.length()));
    }

    private static final int MAX_RUN_ID_LENGTH = MAX_FILE_NAME_BYTES
            - RECORDS_FILE_PREFIX.length()
            - MAX_EVIDENCE_SUFFIX_BYTES - REPETITION_MARKER_BYTES - 10;

    private static final String RUN_ID_PATTERN = "[A-Za-z0-9._-]{1," + MAX_RUN_ID_LENGTH + "}";

    /**
     * Every string-valued key the terminal result may carry, each cut to {@code max_inline_text}
     * when a candidate result is built. A terminal-result key listed neither here nor in
     * {@link #RESULT_LINK_KEYS} must carry a number or a boolean: {@code buildCandidate} enforces
     * that per key and replaces a violating result with the {@code result_invalid} fallback, so an
     * omission here is reported rather than shipped unbounded.
     *
     * <p>{@code build_fingerprint} is here even though build properties often look bounded: for
     * {@code ro.*} properties {@code PROP_VALUE_MAX} is a setter limit, not a platform guarantee,
     * so a fingerprint is cut like any other free text.
     */
    static final String[] RESULT_TEXT_KEYS = {
            "status", "producer_status", "abort_reason", "config_error", "error",
            "config_file_error", "campaign_file_error",
            "mode_file_error", "session_file_error", "render_file_error",
            "shader_error",
            "last_ledger_failure_stages", "last_ledger_failure_reasons",
            "last_ledger_failure_timestamps_ns",
            "last_cleanup_reason", "last_cleanup_teardown_failure",
            "build_fingerprint", "build_display", "build_id", "build_incremental",
            "result_error"};

    /**
     * Terminal-result keys that identify a campaign-level file by absolute path or SHA-256 digest.
     * They are never cut, because a cut path breaks the evidence link. Their length is whatever the
     * device's external files directory makes it, so it is not bounded here: it is measured, with
     * the rest of the result, by {@code WorkloadInstrumentation.emitResults}.
     */
    static final String[] RESULT_LINK_KEYS = {
            "config_file", "config_file_sha256", "campaign_file", "campaign_file_sha256",
            "mode_file", "mode_file_sha256", "session_file", "session_file_sha256",
            "render_file", "render_file_sha256"};

    private static final Set<String> RESULT_TEXT_KEY_SET = Set.of(RESULT_TEXT_KEYS);
    private static final Set<String> RESULT_LINK_KEY_SET = Set.of(RESULT_LINK_KEYS);

    /** Whether {@code key} is declared free text of the terminal result. Never throws on null. */
    static boolean isResultTextKey(String key) {
        return key != null && RESULT_TEXT_KEY_SET.contains(key);
    }

    /** Whether {@code key} is declared an evidence link of the terminal result. Never throws. */
    static boolean isResultLinkKey(String key) {
        return key != null && RESULT_LINK_KEY_SET.contains(key);
    }

    /** Lower bound of {@code max_inline_text}: the truncation marker alone can reach 22 characters. */
    static final int MIN_MAX_INLINE_TEXT = 32;

    /**
     * Used only when no configuration parsed - the configuration may be exactly what failed - so it
     * is a source-owned default of {@code max_inline_text}, not a second tunable.
     */
    static final int FALLBACK_MAX_INLINE_TEXT = 1024;

    private final int schemaVersion;
    private final String runId;
    private final int widthPx;
    private final int heightPx;
    private final int[][][] positions;
    private final int[] colors;
    private final float alpha;
    private final boolean opaque;
    private final int[] zOrder;
    private final boolean allowOverlap;
    private final int warmupMs;
    private final int durationMs;
    private final int repetitions;
    private final int prepareTimeoutMs;
    private final int callbackTimeoutMs;
    private final int drainTimeoutMs;
    private final int resetSettleMs;
    private final int evidenceTimeoutMs;
    private final int destructionTimeoutMs;
    private final int maxCallbacks;
    private final int phaseSlackMs;
    private final int livenessPeriodDivisor;
    private final int livenessMinPeriodMs;
    private final double refreshHzTolerance;
    private final int maxTotalBufferBytes;
    private final int maxPositionEntries;
    private final int maxCampaignMs;
    private final int maxInlineText;
    private final long campaignBudgetMs;
    private final Integer requiredDisplayId;
    private final Integer requiredModeId;
    private final Double requiredRefreshHz;
    private final Integer requiredRotation;
    private final Integer requiredBrightness;
    private final int repetition;
    private final String configHash;
    private final String mode;
    private final int seed;
    private final int workUnits;
    private final int targetDurationMs;
    private final int workerCount;
    private final int burstPeriodCycles;
    private final int burstLengthCycles;
    private final int burstWorkUnits;
    private final int hwuiDrawOps;
    private final String payload;
    private final int coveragePermille;
    private final int meshGrid;
    private final int instanceCount;
    private final int shaderIterations;
    private final int renderPasses;
    private final int renderScalePermille;
    private final boolean animateTransform;
    private final int forestBranchCount;
    private final int forestShadowMapPx;
    private final int forestLeafPhysicsVersion;
    private final int forestLeafCount;
    private final int forestLeafSubsteps;

    private RunConfig(int schemaVersion, String runId, int widthPx, int heightPx,
            int[][][] positions, int[] colors, float alpha, boolean opaque, int[] zOrder,
            boolean allowOverlap, int warmupMs, int durationMs, int repetitions,
            int prepareTimeoutMs, int callbackTimeoutMs, int drainTimeoutMs, int resetSettleMs,
            int evidenceTimeoutMs, int destructionTimeoutMs,
            int maxCallbacks, int phaseSlackMs, int livenessPeriodDivisor, int livenessMinPeriodMs,
            double refreshHzTolerance, int maxTotalBufferBytes, int maxPositionEntries,
            int maxCampaignMs, int maxInlineText, Integer requiredDisplayId, Integer requiredModeId,
            Double requiredRefreshHz, Integer requiredRotation, Integer requiredBrightness,
            int repetition, String mode, int seed, int workUnits, int targetDurationMs,
            int workerCount, int burstPeriodCycles, int burstLengthCycles, int burstWorkUnits,
            int hwuiDrawOps, String payload, int coveragePermille, int meshGrid, int instanceCount,
            int shaderIterations, int renderPasses, int renderScalePermille,
            boolean animateTransform, int forestBranchCount, int forestShadowMapPx,
            int forestLeafPhysicsVersion, int forestLeafCount, int forestLeafSubsteps) {
        this.schemaVersion = schemaVersion;
        this.runId = runId;
        this.widthPx = widthPx;
        this.heightPx = heightPx;
        this.positions = positions;
        this.colors = colors;
        this.alpha = alpha;
        this.opaque = opaque;
        this.zOrder = zOrder;
        this.allowOverlap = allowOverlap;
        this.warmupMs = warmupMs;
        this.durationMs = durationMs;
        this.repetitions = repetitions;
        this.prepareTimeoutMs = prepareTimeoutMs;
        this.callbackTimeoutMs = callbackTimeoutMs;
        this.drainTimeoutMs = drainTimeoutMs;
        this.resetSettleMs = resetSettleMs;
        this.evidenceTimeoutMs = evidenceTimeoutMs;
        this.destructionTimeoutMs = destructionTimeoutMs;
        this.maxCallbacks = maxCallbacks;
        this.phaseSlackMs = phaseSlackMs;
        this.livenessPeriodDivisor = livenessPeriodDivisor;
        this.livenessMinPeriodMs = livenessMinPeriodMs;
        this.refreshHzTolerance = refreshHzTolerance;
        this.maxTotalBufferBytes = maxTotalBufferBytes;
        this.maxPositionEntries = maxPositionEntries;
        this.maxCampaignMs = maxCampaignMs;
        this.maxInlineText = maxInlineText;
        this.requiredDisplayId = requiredDisplayId;
        this.requiredModeId = requiredModeId;
        this.requiredRefreshHz = requiredRefreshHz;
        this.requiredRotation = requiredRotation;
        this.requiredBrightness = requiredBrightness;
        this.repetition = repetition;
        this.mode = mode;
        this.seed = seed;
        this.workUnits = workUnits;
        this.targetDurationMs = targetDurationMs;
        this.workerCount = workerCount;
        this.burstPeriodCycles = burstPeriodCycles;
        this.burstLengthCycles = burstLengthCycles;
        this.burstWorkUnits = burstWorkUnits;
        this.hwuiDrawOps = hwuiDrawOps;
        this.payload = payload;
        this.coveragePermille = coveragePermille;
        this.meshGrid = meshGrid;
        this.instanceCount = instanceCount;
        this.shaderIterations = shaderIterations;
        this.renderPasses = renderPasses;
        this.renderScalePermille = renderScalePermille;
        this.animateTransform = animateTransform;
        this.forestBranchCount = forestBranchCount;
        this.forestShadowMapPx = forestShadowMapPx;
        this.forestLeafPhysicsVersion = forestLeafPhysicsVersion;
        this.forestLeafCount = forestLeafCount;
        this.forestLeafSubsteps = forestLeafSubsteps;
        // Before the hash: the bound is part of the canonical text, so a value computed later would
        // be hashed as zero while being reported as its real value.
        this.campaignBudgetMs = campaignBudgetOrOverflow();
        this.configHash = sha256(canonical());
    }

    /**
     * Reads the asset baseline, applies the {@code config_json} override object, validates the
     * result and freezes it.
     */
    static RunConfig parse(Context context, Bundle arguments) throws IOException, JSONException {
        JSONObject merged = new JSONObject(readAsset(context));
        rejectUnknownFields(merged, "asset " + ASSET_NAME);

        String overrides = arguments == null ? null : arguments.getString(EXTRA_CONFIG_JSON);
        if (overrides != null && !overrides.trim().isEmpty()) {
            JSONObject override = new JSONObject(overrides);
            rejectUnknownFields(override, "override " + EXTRA_CONFIG_JSON);
            Iterator<String> keys = override.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                merged.put(key, override.get(key));
            }
        }
        RunConfig config = fromJson(merged);
        config.validatePackageMode(context);
        return config;
    }

    private void validatePackageMode(Context context) throws JSONException {
        String packageName = context.getPackageName();
        ApplicationInfo info = context.getApplicationInfo();
        int category = info == null ? ApplicationInfo.CATEGORY_UNDEFINED : info.category;
        boolean gameCategory = category == ApplicationInfo.CATEGORY_GAME;
        if (MODE_GAME.equals(mode)) {
            if (!PACKAGE_GAME.equals(packageName) || !gameCategory) {
                throw new JSONException("mode=game requires package " + PACKAGE_GAME
                        + " with application category CATEGORY_GAME; this package is "
                        + packageName + " category=" + category);
            }
        } else if (MODE_APP.equals(mode)) {
            if (!PACKAGE_NORMAL.equals(packageName) || gameCategory) {
                throw new JSONException("mode=app requires non-game package " + PACKAGE_NORMAL
                        + "; this package is " + packageName + " category=" + category);
            }
        } else if (MODE_SF.equals(mode) || MODE_HWUI.equals(mode)) {
            if (!PACKAGE_NORMAL.equals(packageName) || gameCategory) {
                throw new JSONException("mode=" + mode + " requires non-game package "
                        + PACKAGE_NORMAL + "; this package is " + packageName
                        + " category=" + category);
            }
        } else {
            throw new JSONException("unsupported mode " + bounded(mode, 64)
                    + "; expected sf, hwui, app or game");
        }
    }

    private static RunConfig fromJson(JSONObject o) throws JSONException {
        int schemaVersion = strictInt(o, "schema_version");
        if (schemaVersion != SCHEMA_VERSION) {
            throw new JSONException("unsupported schema_version " + schemaVersion
                    + ", expected " + SCHEMA_VERSION);
        }

        // One run identity is frozen before the hash is taken; a layer name, a ledger record and a
        // capture can therefore always be joined on it.
        String runId = o.isNull("run_id") ? null : strictString(o, "run_id");
        if (runId == null) {
            runId = "run-" + UUID.randomUUID();
        } else if (!runId.matches(RUN_ID_PATTERN)) {
            // A rejected identity is echoed truncated: the input is untrusted and its length is not
            // bounded by the pattern it failed.
            throw new JSONException("run_id must match " + RUN_ID_PATTERN + ": "
                    + bounded(runId, MAX_RUN_ID_LENGTH));
        }

        int widthPx = intField(o, "width_px", 1, Integer.MAX_VALUE);
        int heightPx = intField(o, "height_px", 1, Integer.MAX_VALUE);

        JSONArray positionTable = o.getJSONArray("positions");
        int period = positionTable.length();
        if (period < 1) {
            throw new JSONException("positions needs at least one frame entry");
        }
        int[][][] positions = new int[period][][];
        int layerCount = -1;
        for (int frame = 0; frame < period; frame++) {
            JSONArray perLayer = positionTable.getJSONArray(frame);
            if (layerCount < 0) {
                layerCount = perLayer.length();
                if (layerCount < 1) {
                    throw new JSONException("positions[" + frame + "] needs at least one layer");
                }
                // The position budget is enforced before the expanded arrays are allocated: a
                // table that would be rejected must not be materialised first.
                long entries = (long) period * layerCount;
                long budget = strictInt(o, "max_position_entries");
                if (budget < 1) {
                    throw new JSONException("max_position_entries must be at least 1: " + budget);
                }
                if (entries > budget) {
                    throw new JSONException("positions x layers = " + entries
                            + " entries exceed max_position_entries " + budget
                            + "; the table was rejected before it was allocated");
                }
            } else if (perLayer.length() != layerCount) {
                throw new JSONException("conflicting layer counts: positions[0] has " + layerCount
                        + ", positions[" + frame + "] has " + perLayer.length());
            }
            positions[frame] = new int[layerCount][2];
            for (int layer = 0; layer < layerCount; layer++) {
                JSONArray xy = perLayer.getJSONArray(layer);
                if (xy.length() != 2) {
                    throw new JSONException("positions[" + frame + "][" + layer
                            + "] must be [x, y]");
                }
                positions[frame][layer][0] =
                        strictInt(xy.get(0), "positions[" + frame + "][" + layer + "][0]");
                positions[frame][layer][1] =
                        strictInt(xy.get(1), "positions[" + frame + "][" + layer + "][1]");
            }
        }

        JSONArray colorTable = o.getJSONArray("colors_argb");
        if (colorTable.length() < 1 || colorTable.length() % layerCount != 0) {
            throw new JSONException("colors_argb needs a whole number of buffers per layer: "
                    + colorTable.length() + " colours for " + layerCount + " layers");
        }
        int buffersPerLayer = colorTable.length() / layerCount;
        int[] colors = new int[colorTable.length()];
        for (int i = 0; i < colorTable.length(); i++) {
            colors[i] = parseArgb(colorTable.getString(i), i);
        }

        double alphaValue = strictDouble(o, "alpha");
        if (!Double.isFinite(alphaValue) || alphaValue <= 0.0d || alphaValue > 1.0d) {
            throw new JSONException("alpha must be finite and within (0, 1]: an invisible "
                    + "qualification configuration measures nothing: " + alphaValue);
        }
        // The value that is actually used is the float, and a positive double can round to a float
        // zero; the effective value is what has to be visible.
        float alphaFloat = (float) alphaValue;
        if (!Float.isFinite(alphaFloat) || !(alphaFloat > 0.0f) || alphaFloat > 1.0f) {
            throw new JSONException("alpha " + alphaValue + " is not representable as a visible "
                    + "float (effective value " + alphaFloat + "): an invisible qualification "
                    + "configuration measures nothing");
        }

        JSONArray zTable = o.getJSONArray("z_order");
        if (zTable.length() != layerCount) {
            throw new JSONException("conflicting layer counts: z_order has " + zTable.length()
                    + ", positions have " + layerCount);
        }
        int[] zOrder = new int[layerCount];
        for (int layer = 0; layer < layerCount; layer++) {
            zOrder[layer] = strictInt(zTable.get(layer), "z_order[" + layer + "]");
        }

        RunConfig config = new RunConfig(
                schemaVersion,
                runId,
                widthPx,
                heightPx,
                positions,
                colors,
                (float) alphaValue,
                strictBoolean(o, "opaque"),
                zOrder,
                strictBoolean(o, "allow_overlap"),
                intField(o, "warmup_ms", 0, Integer.MAX_VALUE),
                intField(o, "duration_ms", 1, Integer.MAX_VALUE),
                intField(o, "repetitions", 1, Integer.MAX_VALUE),
                intField(o, "prepare_timeout_ms", 1, Integer.MAX_VALUE),
                intField(o, "callback_timeout_ms", 1, Integer.MAX_VALUE),
                intField(o, "drain_timeout_ms", 1, Integer.MAX_VALUE),
                intField(o, "reset_settle_ms", 0, Integer.MAX_VALUE),
                // The evidence write is synchronous and not interruptible, so its budget is the
                // wait the campaign is willing to spend on it, not a promise that the write stops.
                intField(o, "evidence_timeout_ms", 1, Integer.MAX_VALUE),
                // The system defers a finished activity's destroy until the next activity reports
                // idle (IDLE_TIMEOUT = 10 s x HW_TIMEOUT_MULTIPLIER) and then allows DESTROY_TIMEOUT
                // (10 s) more, so a bound of a few seconds would abort campaigns on a healthy device.
                intField(o, "destruction_timeout_ms", 1, Integer.MAX_VALUE),
                // The ledger holds the callback that exceeds the limit, so the capacity is one
                // more; the last int is reserved for that increment rather than wrapping.
                intField(o, "max_callbacks", 1, MAX_MODE_CALLBACKS),
                intField(o, "phase_slack_ms", 0, Integer.MAX_VALUE),
                // Liveness sampling needs a positive divisor and nothing more; there is no
                // supported upper bound to enforce.
                intField(o, "liveness_period_divisor", 1, Integer.MAX_VALUE),
                intField(o, "liveness_min_period_ms", 1, Integer.MAX_VALUE),
                doubleField(o, "refresh_hz_tolerance", 0.0d, Double.MAX_VALUE),
                intField(o, "max_total_buffer_bytes", 1, Integer.MAX_VALUE),
                intField(o, "max_position_entries", 1, Integer.MAX_VALUE),
                intField(o, "max_campaign_ms", 1, Integer.MAX_VALUE),
                // Inline text starts at this length in the terminal result; the upper bound below
                // is only a lower-bound sanity check, and delivery is measured at run time.
                intField(o, "max_inline_text", MIN_MAX_INLINE_TEXT, Integer.MAX_VALUE),
                nullableInt(o, "required_display_id", 0, Integer.MAX_VALUE),
                nullableInt(o, "required_mode_id", 0, Integer.MAX_VALUE),
                nullableRefresh(o, "required_refresh_hz"),
                nullableInt(o, "required_rotation", 0, 3),
                nullableInt(o, "required_brightness", 0, 255),
                0,
                stringField(o, "mode", MODE_SF),
                intFieldDefault(o, "seed", DEFAULT_SEED, 0, Integer.MAX_VALUE),
                intFieldDefault(o, "work_units", DEFAULT_WORK_UNITS, 1, MAX_WORK_UNITS),
                intFieldDefault(o, "target_duration_ms", DEFAULT_TARGET_DURATION_MS, 1,
                        MAX_TARGET_DURATION_MS),
                intFieldDefault(o, "worker_count", DEFAULT_WORKER_COUNT, 1, MAX_WORKER_COUNT),
                intFieldDefault(o, "burst_period_cycles", 0, 0, MAX_BURST_PERIOD_CYCLES),
                intFieldDefault(o, "burst_length_cycles", 0, 0, MAX_BURST_PERIOD_CYCLES),
                intFieldDefault(o, "burst_work_units", 0, 0, MAX_WORK_UNITS),
                intFieldDefault(o, "hwui_draw_ops", DEFAULT_HWUI_DRAW_OPS, 1, MAX_HWUI_DRAW_OPS),
                stringField(o, "payload", PAYLOAD_LEGACY),
                intFieldDefault(o, "coverage_permille", DEFAULT_COVERAGE_PERMILLE,
                        MIN_COVERAGE_PERMILLE, MAX_COVERAGE_PERMILLE),
                intFieldDefault(o, "mesh_grid", DEFAULT_MESH_GRID,
                        MIN_MESH_GRID, MAX_MESH_GRID),
                intFieldDefault(o, "instance_count", DEFAULT_INSTANCE_COUNT,
                        MIN_INSTANCE_COUNT, MAX_INSTANCE_COUNT),
                intFieldDefault(o, "shader_iterations", DEFAULT_SHADER_ITERATIONS,
                        MIN_SHADER_ITERATIONS, MAX_SHADER_ITERATIONS),
                intFieldDefault(o, "render_passes", DEFAULT_RENDER_PASSES,
                        MIN_RENDER_PASSES, MAX_RENDER_PASSES),
                intFieldDefault(o, "render_scale_permille", DEFAULT_RENDER_SCALE_PERMILLE,
                        MIN_RENDER_SCALE_PERMILLE, MAX_RENDER_SCALE_PERMILLE),
                booleanFieldDefault(o, "animate_transform", false),
                intFieldDefault(o, "forest_branch_count", DEFAULT_FOREST_BRANCH_COUNT,
                        MIN_FOREST_BRANCH_COUNT, MAX_FOREST_BRANCH_COUNT),
                intFieldDefault(o, "forest_shadow_map_px", DEFAULT_FOREST_SHADOW_MAP_PX,
                        MIN_FOREST_SHADOW_MAP_PX, MAX_FOREST_SHADOW_MAP_PX),
                intFieldDefault(o, "forest_leaf_physics_version",
                        DEFAULT_FOREST_LEAF_PHYSICS_VERSION, MIN_FOREST_LEAF_PHYSICS_VERSION,
                        MAX_FOREST_LEAF_PHYSICS_VERSION),
                intFieldDefault(o, "forest_leaf_count", DEFAULT_FOREST_LEAF_COUNT,
                        MIN_FOREST_LEAF_COUNT, MAX_FOREST_LEAF_COUNT),
                intFieldDefault(o, "forest_leaf_substeps", DEFAULT_FOREST_LEAF_SUBSTEPS,
                        MIN_FOREST_LEAF_SUBSTEPS, MAX_FOREST_LEAF_SUBSTEPS));
        config.validate(buffersPerLayer);
        config.validateModeFields();
        return config;
    }

    /**
     * Enforces the arithmetic guards and the configured budgets; called by {@link #parse}. The
     * derived campaign bound itself is computed in the constructor, because it is part of the
     * hashed canonical text; here it is only checked against {@code max_campaign_ms}.
     */
    void validate(int buffersPerLayer) throws JSONException {
        int layerCount = layerCount();
        if (MODE_SF.equals(mode)) {
            int period = positions.length;
            boolean positionEveryFrame = period > 1;
            if (period > 1) {
                for (int frame = 0; frame < period; frame++) {
                    int next = (frame + 1) % period;
                    boolean changed = false;
                    for (int layer = 0; layer < layerCount; layer++) {
                        if (positions[frame][layer][0] != positions[next][layer][0]
                                || positions[frame][layer][1] != positions[next][layer][1]) {
                            changed = true;
                            break;
                        }
                    }
                    if (!changed) {
                        positionEveryFrame = false;
                        break;
                    }
                }
            }
            boolean colorEveryFrame = buffersPerLayer > 1;
            if (colorEveryFrame) {
                for (int layer = 0; layer < layerCount && colorEveryFrame; layer++) {
                    for (int buffer = 0; buffer < buffersPerLayer; buffer++) {
                        int current = colors[layer * buffersPerLayer + buffer];
                        int next = colors[layer * buffersPerLayer
                                + (buffer + 1) % buffersPerLayer];
                        if (current == next) {
                            colorEveryFrame = false;
                            break;
                        }
                    }
                }
            }
            if (!positionEveryFrame && !colorEveryFrame) {
                throw new JSONException("sf configuration is visually static: positions and buffers "
                        + "must produce a visible change every vsync (including wraparound)");
            }
        }
        // The evidence names carry the identity plus a tail whose width depends on the repetition
        // count, so the bound is derived from that count instead of reserving a fixed number of
        // digits the configuration is then free to exceed.
        int runIdLimit = MAX_FILE_NAME_BYTES - RECORDS_FILE_PREFIX.length()
                - evidenceTailBytes(repetitions);
        if (runId.length() > runIdLimit) {
            throw new JSONException("run_id is " + runId.length() + " bytes but "
                    + repetitions + " repetitions leave at most " + runIdLimit
                    + " bytes in a file name of " + MAX_FILE_NAME_BYTES + " bytes");
        }
        if (positions.length < 1 || layerCount < 1) {
            throw new JSONException("positions needs at least one frame and one layer");
        }
        if (zOrder.length != layerCount) {
            throw new JSONException("z_order length " + zOrder.length + " != layer count "
                    + layerCount);
        }
        if (buffersPerLayer < 1 || colors.length != layerCount * buffersPerLayer) {
            throw new JSONException("colors_argb does not divide into " + layerCount
                    + " layers with " + buffersPerLayer + " buffers each");
        }
        if (PAYLOAD_SF_COMPOSITE.equals(payload)) {
            if (buffersPerLayer < 2) {
                throw new JSONException("sf_composite requires at least 2 buffers per layer");
            }
            for (int layer = 0; layer < layerCount; layer++) {
                boolean varied = false;
                int first = colors[layer * buffersPerLayer];
                for (int b = 1; b < buffersPerLayer; b++) {
                    if (colors[layer * buffersPerLayer + b] != first) {
                        varied = true;
                        break;
                    }
                }
                if (!varied) {
                    throw new JSONException("sf_composite layer " + layer
                            + " needs at least two visibly different buffers");
                }
            }
        }

        long entries = (long) positions.length * layerCount;
        if (entries > maxPositionEntries) {
            throw new JSONException("positions x layers = " + entries
                    + " entries exceed max_position_entries " + maxPositionEntries);
        }
        if (!MODE_SF.equals(mode) && !MODE_HWUI.equals(mode)
                && !MODE_APP.equals(mode) && !MODE_GAME.equals(mode)) {
            throw new JSONException("unsupported mode " + bounded(mode, 64));
        }

        // Checked arithmetic: a product that wraps is not a large buffer, it is a rejected one.
        long bufferBytes;
        long totalBytes;
        try {
            bufferBytes = Math.multiplyExact(
                    Math.multiplyExact((long) widthPx, (long) heightPx), BYTES_PER_PIXEL);
            totalBytes = Math.multiplyExact(bufferBytes, (long) colors.length);
        } catch (ArithmeticException e) {
            throw new JSONException("buffer geometry " + widthPx + "x" + heightPx + " x "
                    + colors.length + " buffers overflows the byte count: " + e.getMessage());
        }
        if (totalBytes > maxTotalBufferBytes) {
            throw new JSONException("total buffer allocation of " + colors.length + " buffers x "
                    + bufferBytes + " bytes exceeds max_total_buffer_bytes "
                    + maxTotalBufferBytes);
        }

        if (campaignBudgetMs == Long.MAX_VALUE) {
            throw new JSONException("campaign budget overflows the millisecond count");
        }
        if (campaignBudgetMs > maxCampaignMs) {
            throw new JSONException("campaign budget " + campaignBudgetMs
                    + " ms exceeds max_campaign_ms " + maxCampaignMs);
        }

        // A necessary condition, not a size estimate. Each RESULT_TEXT_KEYS value may legitimately
        // reach max_inline_text UTF-16 units; if those characters alone - no keys, no other
        // entries, no framing, no links, no call overhead - would exceed the suggested IPC size,
        // then no result of this configuration can carry its text at the configured bound. Passing
        // this check proves nothing about delivery: the terminal result is built, parceled and
        // measured in WorkloadInstrumentation.emitResults, and is shrunk or replaced there.
        int suggestedIpc = IBinder.getSuggestedMaxIpcSizeBytes();
        long textLowerBound = (long) maxInlineText * Character.BYTES * RESULT_TEXT_KEYS.length;
        if (textLowerBound > suggestedIpc) {
            throw new JSONException("max_inline_text " + maxInlineText + " x "
                    + RESULT_TEXT_KEYS.length + " result text keys x " + Character.BYTES
                    + " bytes = " + textLowerBound + " bytes of text alone, more than the "
                    + "suggested IPC size of " + suggestedIpc + " bytes (a lower bound; the "
                    + "delivered result is measured at run time)");
        }

        for (int frame = 0; frame < positions.length; frame++) {
            if (positions[frame].length != layerCount) {
                throw new JSONException("positions[" + frame + "] has "
                        + positions[frame].length + " layers, expected " + layerCount);
            }
            for (int layer = 0; layer < layerCount; layer++) {
                int x = positions[frame][layer][0];
                int y = positions[frame][layer][1];
                if (x < 0 || y < 0) {
                    throw new JSONException("positions[" + frame + "][" + layer + "] = [" + x
                            + ", " + y + "] is negative");
                }
                if ((long) x + widthPx > Integer.MAX_VALUE
                        || (long) y + heightPx > Integer.MAX_VALUE) {
                    throw new JSONException("positions[" + frame + "][" + layer
                            + "] overflows the composition surface");
                }
            }
        }
        if (!allowOverlap) {
            // Overlap is a geometric property of the placed rectangles; stacking order does not
            // exempt it, and the check therefore ignores z_order entirely.
            for (int frame = 0; frame < positions.length; frame++) {
                for (int a = 0; a < layerCount; a++) {
                    for (int b = a + 1; b < layerCount; b++) {
                        if (overlaps(positions[frame][a], positions[frame][b])) {
                            throw new JSONException("layers " + a + " and " + b + " overlap at "
                                    + "positions frame " + frame
                                    + " while allow_overlap is false");
                        }
                    }
                }
            }
        }
        for (int i = 0; i < colors.length; i++) {
            if ((colors[i] >>> 24) == 0) {
                throw new JSONException("colors_argb[" + i + "] is fully transparent: an "
                        + "invisible qualification configuration measures nothing");
            }
        }
    }

    /** The derived bound, saturating instead of throwing so {@link #validate} can reject it. */
    private long campaignBudgetOrOverflow() {
        try {
            return campaignBudgetMs();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Wall-clock budget one campaign of this configuration implies, derived from every wait a
     * repetition actually performs, in the order it performs them: one preparation allowance for the
     * whole bank (an absolute deadline, not one per buffer), the launch watchdog, the posted start,
     * the measured interval (whose own budget already includes a preparation timeout, the warm-up,
     * the duration, the drain and the phase slack), the teardown that ends the measurement, the
     * second teardown the reset performs (each of those two bounds its posting and its completion
     * together, not one wait of each), the bounded activity finish, the bounded wait for the
     * activity's destruction, the settle between repetitions and the repetition's own evidence
     * write — once per repetition — plus, once for the campaign, the terminal write of the
     * configuration and campaign records. Every term is one of the bounds the instrumentation arms,
     * so no phase is left out and none is counted optimistically.
     *
     * @throws ArithmeticException when the millisecond count does not fit a {@code long}
     */
    private long campaignBudgetMs() {
        long preparation = prepareTimeoutMs;
        long launch = prepareTimeoutMs;
        long startPost = phaseSlackMs;
        long measured = Math.addExact(
                Math.addExact((long) prepareTimeoutMs, warmupMs),
                Math.addExact(
                        Math.addExact((long) durationMs, drainTimeoutMs), phaseSlackMs));
        long teardown = Math.addExact((long) drainTimeoutMs, phaseSlackMs);
        long reset = teardown;
        long finish = phaseSlackMs;
        // Destruction of the activity is awaited with its own configured wait, because the platform
        // defers it, and the terminal evidence write has its own configured wait.
        long destruction = destructionTimeoutMs;
        long evidence = evidenceTimeoutMs;
        long perRepetition = preparation;
        perRepetition = Math.addExact(perRepetition, launch);
        perRepetition = Math.addExact(perRepetition, startPost);
        perRepetition = Math.addExact(perRepetition, measured);
        perRepetition = Math.addExact(perRepetition, teardown);
        perRepetition = Math.addExact(perRepetition, reset);
        perRepetition = Math.addExact(perRepetition, finish);
        perRepetition = Math.addExact(perRepetition, destruction);
        perRepetition = Math.addExact(perRepetition, (long) resetSettleMs);
        perRepetition = Math.addExact(perRepetition, evidence);
        // The campaign-level records are written once, after the last repetition, under the same
        // timeout, so they are one more evidence write on top of the per-repetition sum.
        long campaign = Math.multiplyExact(perRepetition, (long) repetitions);
        return Math.addExact(campaign, evidence);
    }

    private boolean overlaps(int[] a, int[] b) {
        return a[0] < b[0] + widthPx && b[0] < a[0] + widthPx
                && a[1] < b[1] + heightPx && b[1] < a[1] + heightPx;
    }

    /**
     * Placement that does not fit the actual parent surface, checked against live dimensions
     * because the configuration alone cannot know the window size.
     */
    String boundsViolation(int parentWidthPx, int parentHeightPx) {
        if (PAYLOAD_SF_COMPOSITE.equals(payload)) {
            if (parentWidthPx <= 0 || parentHeightPx <= 0) {
                return "parent surface has no size: " + parentWidthPx + "x" + parentHeightPx;
            }
            long destinationWidth = Math.round((double) parentWidthPx * coveragePermille / 1000.0);
            long destinationHeight = Math.round((double) parentHeightPx * coveragePermille / 1000.0);
            if (destinationWidth < 1L || destinationHeight < 1L
                    || destinationWidth > parentWidthPx
                    || destinationHeight > parentHeightPx) {
                return "composite destination " + destinationWidth + "x" + destinationHeight
                        + " does not fit parent surface " + parentWidthPx + "x"
                        + parentHeightPx;
            }
            return null;
        }
        for (int frame = 0; frame < positions.length; frame++) {
            for (int layer = 0; layer < layerCount(); layer++) {
                int x = positions[frame][layer][0];
                int y = positions[frame][layer][1];
                if ((long) x + widthPx > parentWidthPx || (long) y + heightPx > parentHeightPx) {
                    return "positions[" + frame + "][" + layer + "] = [" + x + ", " + y
                            + "] with " + widthPx + "x" + heightPx
                            + " does not fit the parent surface " + parentWidthPx + "x"
                            + parentHeightPx;
                }
            }
        }
        return null;
    }

    /** Copy carrying the repetition index used by layer debug names. */
    RunConfig withRepetition(int newRepetition) {
        return new RunConfig(schemaVersion, runId, widthPx, heightPx, positions, colors, alpha,
                opaque, zOrder, allowOverlap, warmupMs, durationMs, repetitions, prepareTimeoutMs,
                callbackTimeoutMs, drainTimeoutMs, resetSettleMs, evidenceTimeoutMs,
                destructionTimeoutMs, maxCallbacks, phaseSlackMs,
                livenessPeriodDivisor, livenessMinPeriodMs, refreshHzTolerance, maxTotalBufferBytes,
                maxPositionEntries, maxCampaignMs, maxInlineText, requiredDisplayId, requiredModeId,
                requiredRefreshHz, requiredRotation, requiredBrightness, newRepetition, mode, seed,
                workUnits, targetDurationMs, workerCount, burstPeriodCycles, burstLengthCycles,
                burstWorkUnits, hwuiDrawOps, payload, coveragePermille, meshGrid, instanceCount,
                shaderIterations, renderPasses, renderScalePermille, animateTransform,
                forestBranchCount, forestShadowMapPx, forestLeafPhysicsVersion,
                forestLeafCount, forestLeafSubsteps);
    }

    private void validateModeFields() throws JSONException {
        if (!KNOWN_PAYLOADS.contains(payload)) {
            throw new JSONException("unknown payload '" + bounded(payload, 64) + "'");
        }
        boolean payloadAllowed;
        if (MODE_SF.equals(mode)) {
            payloadAllowed = PAYLOAD_LEGACY.equals(payload)
                    || PAYLOAD_SF_COMPOSITE.equals(payload);
        } else if (MODE_HWUI.equals(mode)) {
            payloadAllowed = PAYLOAD_LEGACY.equals(payload)
                    || PAYLOAD_HWUI_AGSL.equals(payload);
        } else if (MODE_APP.equals(mode) || MODE_GAME.equals(mode)) {
            payloadAllowed = PAYLOAD_LEGACY.equals(payload)
                    || PAYLOAD_ENGINE_GLES3.equals(payload)
                    || PAYLOAD_FOREST_GLES3.equals(payload);
        } else {
            payloadAllowed = PAYLOAD_LEGACY.equals(payload);
        }
        if (!payloadAllowed) {
            throw new JSONException("payload '" + payload + "' is not allowed in mode '"
                    + bounded(mode, 64) + "'");
        }
        if (PAYLOAD_FOREST_GLES3.equals(payload)) {
            if (renderPasses < MIN_FOREST_RENDER_PASSES) {
                throw new JSONException("forest_gles3 requires render_passes >= "
                        + MIN_FOREST_RENDER_PASSES + " (shadow pass + color pass): "
                        + renderPasses);
            }
            if (instanceCount < MIN_FOREST_INSTANCE_COUNT) {
                throw new JSONException("forest_gles3 requires instance_count >= "
                        + MIN_FOREST_INSTANCE_COUNT + " trees: " + instanceCount);
            }
            if (Integer.bitCount(forestShadowMapPx) != 1) {
                throw new JSONException("forest_shadow_map_px must be a power of two: "
                        + forestShadowMapPx);
            }
        } else if (forestBranchCount != DEFAULT_FOREST_BRANCH_COUNT
                || forestShadowMapPx != DEFAULT_FOREST_SHADOW_MAP_PX) {
            // Not part of the canonical text for other payloads, so a non-default value would be an
            // unhashed, ineffective setting; reject instead of ignoring it.
            throw new JSONException("forest_branch_count/forest_shadow_map_px apply only to payload "
                    + PAYLOAD_FOREST_GLES3 + " and must keep their defaults ("
                    + DEFAULT_FOREST_BRANCH_COUNT + ", " + DEFAULT_FOREST_SHADOW_MAP_PX + ")");
        }
        if (forestLeafPhysicsVersion == 0) {
            if (forestLeafCount != 0 || forestLeafSubsteps != 0) {
                throw new JSONException(
                        "disabled forest leaf physics requires zero count and substeps");
            }
        } else if (!PAYLOAD_FOREST_GLES3.equals(payload) || forestLeafCount == 0
                || forestLeafSubsteps == 0) {
            throw new JSONException(
                    "forest leaf physics requires forest_gles3, positive count and substeps");
        }
        if (workerCount < 1 || workerCount > MAX_WORKER_COUNT) {
            throw new JSONException("worker_count must be in [1, " + MAX_WORKER_COUNT + "]: "
                    + workerCount);
        }
        if ((MODE_APP.equals(mode) || MODE_GAME.equals(mode)) && workerCount > workUnits) {
            throw new JSONException("worker_count " + workerCount
                    + " exceeds work_units " + workUnits);
        }
        boolean burstDisabled = burstPeriodCycles == 0 && burstLengthCycles == 0
                && burstWorkUnits == 0;
        if (!burstDisabled) {
            if (burstPeriodCycles < 1 || burstPeriodCycles > MAX_BURST_PERIOD_CYCLES) {
                throw new JSONException("burst_period_cycles must be 0 (disabled) or in [1, "
                        + MAX_BURST_PERIOD_CYCLES + "]: " + burstPeriodCycles);
            }
            if (burstLengthCycles < 1 || burstLengthCycles > burstPeriodCycles) {
                throw new JSONException("burst_length_cycles must be in [1, burst_period_cycles="
                        + burstPeriodCycles + "]: " + burstLengthCycles);
            }
            if (burstWorkUnits < 1 || burstWorkUnits > MAX_WORK_UNITS) {
                throw new JSONException("burst_work_units must be in [1, " + MAX_WORK_UNITS
                        + "] when burst is enabled: " + burstWorkUnits);
            }
        }
    }

    int workerCount() {
        return workerCount;
    }

    String mode() {
        return mode;
    }

    int seed() {
        return seed;
    }

    int workUnits() {
        return workUnits;
    }

    int targetDurationMs() {
        return targetDurationMs;
    }

    long targetDurationNanos() {
        return (long) targetDurationMs * 1000000L;
    }

    int burstPeriodCycles() {
        return burstPeriodCycles;
    }

    int burstLengthCycles() {
        return burstLengthCycles;
    }

    int burstWorkUnits() {
        return burstWorkUnits;
    }

    int hwuiDrawOps() {
        return hwuiDrawOps;
    }

    String payload() {
        return payload;
    }

    int coveragePermille() {
        return coveragePermille;
    }

    int meshGrid() {
        return meshGrid;
    }

    int instanceCount() {
        return instanceCount;
    }

    int shaderIterations() {
        return shaderIterations;
    }

    int renderPasses() {
        return renderPasses;
    }

    int renderScalePermille() {
        return renderScalePermille;
    }

    boolean animateTransform() {
        return animateTransform;
    }

    int forestBranchCount() {
        return forestBranchCount;
    }

    int forestShadowMapPx() {
        return forestShadowMapPx;
    }

    int forestLeafPhysicsVersion() {
        return forestLeafPhysicsVersion;
    }

    int forestLeafCount() {
        return forestLeafCount;
    }

    int forestLeafSubsteps() {
        return forestLeafSubsteps;
    }

    boolean hasForestLeaves() {
        return isForestGles() && forestLeafPhysicsVersion == 1;
    }

    boolean isSfComposite() {
        return PAYLOAD_SF_COMPOSITE.equals(payload);
    }

    boolean isHwuiAgs() {
        return PAYLOAD_HWUI_AGSL.equals(payload);
    }

    boolean isEngineGles() {
        return PAYLOAD_ENGINE_GLES3.equals(payload);
    }

    boolean isForestGles() {
        return PAYLOAD_FOREST_GLES3.equals(payload);
    }

    /** Payloads rendered by the worker-0 EGL engine path (SurfaceView, geometry barrier, swap). */
    boolean isEnginePayload() {
        return isEngineGles() || isForestGles();
    }

    static boolean isEnginePayloadName(String payload) {
        return PAYLOAD_ENGINE_GLES3.equals(payload) || PAYLOAD_FOREST_GLES3.equals(payload);
    }

    boolean requiresRenderEvidence() {
        return !PAYLOAD_LEGACY.equals(payload);
    }

    /** Work units for cycle {@code sequence}: base work, with the bounded periodic burst pattern. */
    int workUnitsForCycle(long sequence) {
        if (burstPeriodCycles <= 0) {
            return workUnits;
        }
        long position = Math.floorMod(sequence, (long) burstPeriodCycles);
        if (position < (long) burstLengthCycles) {
            return burstWorkUnits;
        }
        return workUnits;
    }

    int schemaVersion() {
        return schemaVersion;
    }

    String runId() {
        return runId;
    }

    /** Run identity used in layer debug names; always set, generated when the asset omits it. */
    String nameRunId() {
        return runId;
    }

    int widthPx() {
        return widthPx;
    }

    int heightPx() {
        return heightPx;
    }

    int layerCount() {
        return positions[0].length;
    }

    int period() {
        return positions.length;
    }

    int buffersPerLayer() {
        return colors.length / layerCount();
    }

    float alpha() {
        return alpha;
    }

    boolean opaque() {
        return opaque;
    }

    int[] zOrder() {
        return zOrder.clone();
    }

    boolean allowOverlap() {
        return allowOverlap;
    }

    int warmupMs() {
        return warmupMs;
    }

    int durationMs() {
        return durationMs;
    }

    int repetitions() {
        return repetitions;
    }

    int prepareTimeoutMs() {
        return prepareTimeoutMs;
    }

    int callbackTimeoutMs() {
        return callbackTimeoutMs;
    }

    int drainTimeoutMs() {
        return drainTimeoutMs;
    }

    int resetSettleMs() {
        return resetSettleMs;
    }

    /**
     * How long the campaign waits for the terminal evidence write to return. The write itself is
     * synchronous and not interruptible: this is the wait, not a promise that the write stops.
     */
    int evidenceTimeoutMs() {
        return evidenceTimeoutMs;
    }

    /**
     * How long the campaign waits for the finished activity to be destroyed. Bounded by the
     * platform's own deferral, not by a guess: the destroy is deferred until the next activity
     * reports idle (IDLE_TIMEOUT) and then allowed DESTROY_TIMEOUT more.
     */
    int destructionTimeoutMs() {
        return destructionTimeoutMs;
    }

    int maxCallbacks() {
        return maxCallbacks;
    }

    /** Budget added on top of every phase so that the watchdog, not a blocking wait, reports it. */
    int phaseSlackMs() {
        return phaseSlackMs;
    }

    /** Liveness is sampled this many times per callback timeout. */
    int livenessPeriodDivisor() {
        return livenessPeriodDivisor;
    }

    int livenessMinPeriodMs() {
        return livenessMinPeriodMs;
    }

    /**
     * Allowed distance between the required and the reported refresh rate, in Hz. The display stack
     * reports the rate as a {@code float} rather than the nominal integer rate, so this comparison
     * has a tolerance instead of an equality.
     */
    double refreshHzTolerance() {
        return refreshHzTolerance;
    }

    int maxTotalBufferBytes() {
        return maxTotalBufferBytes;
    }

    int maxPositionEntries() {
        return maxPositionEntries;
    }

    int maxCampaignMs() {
        return maxCampaignMs;
    }

    /**
     * Longest free text one terminal-result value starts from. It is a starting limit, not a
     * delivery guarantee: {@code emitResults} halves it until the parceled result fits the
     * suggested IPC size and reports the limit it used as {@code result_inline_limit}.
     */
    int maxInlineText() {
        return maxInlineText;
    }

    Integer requiredDisplayId() {
        return requiredDisplayId;
    }

    Integer requiredModeId() {
        return requiredModeId;
    }

    Double requiredRefreshHz() {
        return requiredRefreshHz;
    }

    Integer requiredRotation() {
        return requiredRotation;
    }

    Integer requiredBrightness() {
        return requiredBrightness;
    }

    int repetition() {
        return repetition;
    }

    String configHash() {
        return configHash;
    }

    int positionX(long frameIndex, int layerIndex) {
        return positions[(int) Math.floorMod(frameIndex, (long) period())][layerIndex][0];
    }

    int positionY(long frameIndex, int layerIndex) {
        return positions[(int) Math.floorMod(frameIndex, (long) period())][layerIndex][1];
    }

    /** Colour of one buffer of one layer, indexed as {@code layer * buffersPerLayer + buffer}. */
    int color(int layerIndex, int bufferIndex) {
        return colors[layerIndex * buffersPerLayer() + bufferIndex];
    }

    /**
     * The complete effective configuration as the exact text the hash is taken over.
     *
     * <p>This is what the declaration quotes instead of a bundle: the position table alone can be
     * 393,215 characters for an accepted 65,536-row configuration, and a result bundle would have to
     * carry it once per repetition, so a configuration inside the terminal result is unbounded by
     * construction. The bytes written to the configuration file are exactly these bytes, so that
     * file's SHA-256 equals {@link #configHash()} and a reader can verify the two against each
     * other.
     */
    String configText() {
        return canonical();
    }

    /** Name stem shared by every evidence file of this run. */
    String evidenceStem() {
        return RECORDS_FILE_PREFIX + runId;
    }

    /** Accounting rows of one repetition. */
    static String recordsFileName(String stem, int repetition) {
        return stem + "-r" + repetition + RECORDS_FILE_SUFFIX;
    }

    /** The complete configuration, once per run. */
    static String configFileName(String stem) {
        return stem + CONFIG_FILE_SUFFIX;
    }

    /** Campaign-level detail: status, counts, per-repetition verdicts and file identities. */
    static String campaignFileName(String stem) {
        return stem + CAMPAIGN_FILE_SUFFIX;
    }

    /** Per-frame mode evidence rows (hwui/app/game); sf keeps the existing records file. */
    static String modeFileName(String stem, int repetition) {
        return stem + "-r" + repetition + "-mode.csv";
    }

    /** Per-cycle explicit-session rows (app/game). */
    static String sessionFileName(String stem, int repetition) {
        return stem + "-r" + repetition + "-sess.csv";
    }

    /** Per-callback render evidence for the new payloads. */
    static String renderFileName(String stem, int repetition) {
        return stem + "-r" + repetition + "-render.csv";
    }

    /** Deterministic text form the hash is taken over; it carries every effective field. */
    private String canonical() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("schema_version=").append(schemaVersion);
        sb.append(";run_id=").append(runId);
        sb.append(";width_px=").append(widthPx);
        sb.append(";height_px=").append(heightPx);
        sb.append(";period=").append(positions.length);
        sb.append(";layer_count=").append(positions[0].length);
        sb.append(";positions=").append(positionsText());
        sb.append(";colors_argb=");
        for (int color : colors) {
            sb.append(String.format(Locale.ROOT, "%08x", color)).append(',');
        }
        // Float.toHexString is exact: a rounding format would let two different alphas share a hash.
        sb.append(";alpha=").append(Float.toHexString(alpha));
        sb.append(";opaque=").append(opaque);
        sb.append(";z_order=");
        for (int z : zOrder) {
            sb.append(z).append(',');
        }
        sb.append(";allow_overlap=").append(allowOverlap);
        sb.append(";warmup_ms=").append(warmupMs);
        sb.append(";duration_ms=").append(durationMs);
        sb.append(";repetitions=").append(repetitions);
        sb.append(";prepare_timeout_ms=").append(prepareTimeoutMs);
        sb.append(";callback_timeout_ms=").append(callbackTimeoutMs);
        sb.append(";drain_timeout_ms=").append(drainTimeoutMs);
        sb.append(";reset_settle_ms=").append(resetSettleMs);
        sb.append(";evidence_timeout_ms=").append(evidenceTimeoutMs);
        sb.append(";destruction_timeout_ms=").append(destructionTimeoutMs);
        sb.append(";max_callbacks=").append(maxCallbacks);
        sb.append(";phase_slack_ms=").append(phaseSlackMs);
        sb.append(";liveness_period_divisor=").append(livenessPeriodDivisor);
        sb.append(";liveness_min_period_ms=").append(livenessMinPeriodMs);
        sb.append(";refresh_hz_tolerance=").append(refreshHzTolerance);
        sb.append(";max_total_buffer_bytes=").append(maxTotalBufferBytes);
        sb.append(";max_position_entries=").append(maxPositionEntries);
        sb.append(";max_campaign_ms=").append(maxCampaignMs);
        sb.append(";max_inline_text=").append(maxInlineText);
        sb.append(";campaign_budget_ms=").append(campaignBudgetMs);
        sb.append(";required_display_id=").append(requiredDisplayId);
        sb.append(";required_mode_id=").append(requiredModeId);
        sb.append(";required_refresh_hz=").append(requiredRefreshHz);
        sb.append(";required_rotation=").append(requiredRotation);
        sb.append(";required_brightness=").append(requiredBrightness);
        sb.append(";mode=").append(mode);
        sb.append(";seed=").append(seed);
        sb.append(";work_units=").append(workUnits);
        sb.append(";target_duration_ms=").append(targetDurationMs);
        sb.append(";worker_count=").append(workerCount);
        sb.append(";burst_period_cycles=").append(burstPeriodCycles);
        sb.append(";burst_length_cycles=").append(burstLengthCycles);
        sb.append(";burst_work_units=").append(burstWorkUnits);
        sb.append(";hwui_draw_ops=").append(hwuiDrawOps);
        sb.append(";payload=").append(payload);
        sb.append(";coverage_permille=").append(coveragePermille);
        sb.append(";mesh_grid=").append(meshGrid);
        sb.append(";instance_count=").append(instanceCount);
        sb.append(";shader_iterations=").append(shaderIterations);
        sb.append(";render_passes=").append(renderPasses);
        sb.append(";render_scale_permille=").append(renderScalePermille);
        sb.append(";animate_transform=").append(animateTransform);
        if (PAYLOAD_FOREST_GLES3.equals(payload)) {
            // Appended only for the forest payload so every pre-existing configuration keeps its
            // exact canonical text and config_hash; other payloads are forced to the defaults.
            sb.append(";forest_branch_count=").append(forestBranchCount);
            sb.append(";forest_shadow_map_px=").append(forestShadowMapPx);
            if (forestLeafPhysicsVersion != 0) {
                sb.append(";forest_leaf_physics_version=").append(forestLeafPhysicsVersion);
                sb.append(";forest_leaf_count=").append(forestLeafCount);
                sb.append(";forest_leaf_substeps=").append(forestLeafSubsteps);
            }
        }
        return sb.toString();
    }

    /**
     * Truncates free text to at most {@code max} characters, marker included, without splitting a
     * surrogate pair. The marker states how much was removed, so a truncated value never reads as a
     * complete one.
     */
    static String bounded(String text, int max) {
        if (text == null || text.length() <= max) {
            return text;
        }
        String marker = "...(+" + text.length() + " chars)";
        int cut = Math.max(0, max - marker.length());
        if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        return text.substring(0, cut) + marker;
    }

    /** {@code [x:y,x:y]|[x:y]} — the position table in one machine-readable token. */
    private String positionsText() {
        StringBuilder sb = new StringBuilder(64);
        for (int frame = 0; frame < positions.length; frame++) {
            if (frame > 0) {
                sb.append('|');
            }
            sb.append('[');
            for (int layer = 0; layer < positions[frame].length; layer++) {
                if (layer > 0) {
                    sb.append(',');
                }
                sb.append(positions[frame][layer][0]).append(':')
                        .append(positions[frame][layer][1]);
            }
            sb.append(']');
        }
        return sb.toString();
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] out = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(out.length * 2);
            for (byte b : out) {
                hex.append(String.format(Locale.ROOT, "%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void rejectUnknownFields(JSONObject o, String source) throws JSONException {
        Iterator<String> keys = o.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!KNOWN_FIELDS.contains(key)) {
                throw new JSONException("unknown field '" + key + "' in " + source);
            }
        }
    }

    private static boolean booleanFieldDefault(JSONObject o, String key, boolean defaultValue)
            throws JSONException {
        if (!o.has(key)) {
            return defaultValue;
        }
        return strictBoolean(o, key);
    }

    private static int intFieldDefault(JSONObject o, String key, int defaultValue, int min,
            int max) throws JSONException {
        if (!o.has(key)) {
            return defaultValue;
        }
        int value = strictInt(o, key);
        if (value < min || value > max) {
            throw new JSONException(key + " must be within [" + min + ", " + max + "]: " + value);
        }
        return value;
    }

    private static String stringField(JSONObject o, String key, String defaultValue)
            throws JSONException {
        if (!o.has(key)) {
            return defaultValue;
        }
        Object value = o.get(key);
        if (!(value instanceof String)) {
            throw new JSONException(key + " must be a string");
        }
        return (String) value;
    }

    private static int intField(JSONObject o, String key, int min, int max) throws JSONException {
        int value = strictInt(o, key);
        if (value < min || value > max) {
            throw new JSONException(key + " = " + value + " outside [" + min + ", " + max + "]");
        }
        return value;
    }

    private static Integer nullableInt(JSONObject o, String key, int min, int max)
            throws JSONException {
        if (o.isNull(key)) {
            return null;
        }
        int value = strictInt(o, key);
        if (value < min || value > max) {
            throw new JSONException(key + " = " + value + " outside [" + min + ", " + max + "]");
        }
        return value;
    }

    private static int strictInt(JSONObject o, String key) throws JSONException {
        return strictInt(o.get(key), key);
    }

    /**
     * A field must already be a whole JSON number. {@code JSONObject.getInt} would truncate 1.9 to
     * 1 and silently change the configuration, so the value is checked before it is converted.
     */
    private static int strictInt(Object value, String label) throws JSONException {
        if (!(value instanceof Number)) {
            throw new JSONException(label + " must be a number: " + value);
        }
        double number = ((Number) value).doubleValue();
        if (!Double.isFinite(number) || number != Math.rint(number)) {
            throw new JSONException(label + " must be a whole number: " + value);
        }
        if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new JSONException(label + " is outside the integer range: " + value);
        }
        return (int) number;
    }

    private static Double nullableRefresh(JSONObject o, String key) throws JSONException {
        if (o.isNull(key)) {
            return null;
        }
        double value = strictDouble(o, key);
        // A display rate is a positive finite number; no supported upper bound is enforced here.
        if (!Double.isFinite(value) || value <= 0.0d) {
            throw new JSONException(key + " must be a positive finite rate: " + value);
        }
        return value;
    }

    private static double doubleField(JSONObject o, String key, double min, double max)
            throws JSONException {
        double value = strictDouble(o, key);
        if (!Double.isFinite(value) || value < min || value > max) {
            throw new JSONException(key + " = " + value + " outside [" + min + ", " + max + "]");
        }
        return value;
    }

    private static String strictString(JSONObject o, String key) throws JSONException {
        Object value = o.get(key);
        if (!(value instanceof String)) {
            throw new JSONException(key + " must be a string");
        }
        return (String) value;
    }

    private static boolean strictBoolean(JSONObject o, String key) throws JSONException {
        Object value = o.get(key);
        if (!(value instanceof Boolean)) {
            throw new JSONException(key + " must be a boolean");
        }
        return (Boolean) value;
    }

    private static double strictDouble(JSONObject o, String key) throws JSONException {
        Object value = o.get(key);
        if (!(value instanceof Number)) {
            throw new JSONException(key + " must be a number: " + value);
        }
        return ((Number) value).doubleValue();
    }

    private static int parseArgb(String value, int index) throws JSONException {
        if (value == null || !value.matches("#[0-9a-fA-F]{8}")) {
            throw new JSONException("colors_argb[" + index + "] must be #AARRGGBB: " + value);
        }
        return (int) Long.parseLong(value.substring(1), 16);
    }

    private static String readAsset(Context context) throws IOException {
        AssetManager assets = context.getAssets();
        try (InputStream in = assets.open(ASSET_NAME)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            byte[] chunk = new byte[4096];
            int read;
            while ((read = in.read(chunk)) > 0) {
                out.write(chunk, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }
}
