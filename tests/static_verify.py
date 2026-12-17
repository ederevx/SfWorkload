#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Static checks for the sfworkload v3 payloads, presets and render evidence."""
import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT = json.loads((ROOT / "assets/default-run.json").read_text())
KNOWN = set(DEFAULT)

PAYLOAD_MATRIX = {
    "sf": {"legacy", "sf_composite"},
    "hwui": {"legacy", "hwui_agsl"},
    "app": {"legacy", "engine_gles3", "forest_gles3"},
    "game": {"legacy", "engine_gles3", "forest_gles3"},
}
RANGES = {
    "coverage_permille": (100, 1000),
    "mesh_grid": (4, 128),
    "instance_count": (1, 256),
    "shader_iterations": (1, 64),
    "render_passes": (1, 8),
    "render_scale_permille": (250, 1000),
    "worker_count": (1, 4),
    "max_callbacks": (1, 20000),
    "forest_branch_count": (2, 8),
    "forest_shadow_map_px": (256, 2048),
    "forest_leaf_physics_version": (0, 1),
    "forest_leaf_count": (0, 16384),
    "forest_leaf_substeps": (0, 8),
}
RENDER_HEADER = (
    "sequence,phase,measured,payload,producer_tid,surface_generation,render_start_ns,"
    "geometry_end_ns,draw_end_ns,swap_start_ns,swap_end_ns,draw_calls,passes,"
    "completed_instances,checksum,success,error"
)
EXPECTED_PRESETS = {
    "hwui-agsl-medium.json": ("hwui", "hwui_agsl", {"hwui_draw_ops": 600, "shader_iterations": 4}),
    "hwui-agsl-heavy.json": ("hwui", "hwui_agsl", {"hwui_draw_ops": 1200, "shader_iterations": 8}),
    "app-gles3-medium.json": ("app", "engine_gles3", {
        "worker_count": 2, "mesh_grid": 32, "instance_count": 16,
        "shader_iterations": 4, "render_passes": 2, "render_scale_permille": 750,
    }),
    "app-gles3-heavy.json": ("app", "engine_gles3", {
        "worker_count": 3, "mesh_grid": 64, "instance_count": 32,
        "shader_iterations": 8, "render_passes": 3, "render_scale_permille": 1000,
    }),
    "game-gles3-medium.json": ("game", "engine_gles3", {
        "worker_count": 2, "mesh_grid": 32, "instance_count": 16,
        "shader_iterations": 4, "render_passes": 2, "render_scale_permille": 750,
    }),
    "game-gles3-heavy.json": ("game", "engine_gles3", {
        "worker_count": 3, "mesh_grid": 64, "instance_count": 32,
        "shader_iterations": 8, "render_passes": 3, "render_scale_permille": 1000,
    }),
    "app-forest-medium.json": ("app", "forest_gles3", {
        "worker_count": 2, "mesh_grid": 48, "instance_count": 48,
        "shader_iterations": 4, "render_passes": 3, "render_scale_permille": 750,
        "forest_branch_count": 4, "forest_shadow_map_px": 1024,
        "animate_transform": True, "coverage_permille": 1000, "work_units": 20000,
    }),
    "app-forest-heavy.json": ("app", "forest_gles3", {
        "worker_count": 3, "mesh_grid": 96, "instance_count": 128,
        "shader_iterations": 8, "render_passes": 4, "render_scale_permille": 1000,
        "forest_branch_count": 6, "forest_shadow_map_px": 2048,
        "animate_transform": True, "coverage_permille": 1000, "work_units": 20000,
    }),
    "game-forest-medium.json": ("game", "forest_gles3", {
        "worker_count": 2, "mesh_grid": 48, "instance_count": 48,
        "shader_iterations": 4, "render_passes": 3, "render_scale_permille": 750,
        "forest_branch_count": 4, "forest_shadow_map_px": 1024,
        "animate_transform": True, "coverage_permille": 1000, "work_units": 20000,
    }),
    "game-forest-heavy.json": ("game", "forest_gles3", {
        "worker_count": 3, "mesh_grid": 96, "instance_count": 128,
        "shader_iterations": 8, "render_passes": 4, "render_scale_permille": 1000,
        "forest_branch_count": 6, "forest_shadow_map_px": 2048,
        "animate_transform": True, "coverage_permille": 1000, "work_units": 20000,
    }),
    "app-forest-hq-750.json": ("app", "forest_gles3", {
        "seed": 1, "worker_count": 2, "work_units": 20000, "target_duration_ms": 16,
        "warmup_ms": 5000, "duration_ms": 30000, "repetitions": 1,
        "mesh_grid": 32, "instance_count": 32, "shader_iterations": 1,
        "render_passes": 2, "render_scale_permille": 750,
        "forest_branch_count": 4, "forest_shadow_map_px": 512,
        "coverage_permille": 1000, "animate_transform": True,
    }),
    "app-forest-hq-800.json": ("app", "forest_gles3", {
        "seed": 1, "worker_count": 2, "work_units": 20000, "target_duration_ms": 16,
        "warmup_ms": 5000, "duration_ms": 30000, "repetitions": 1,
        "mesh_grid": 32, "instance_count": 32, "shader_iterations": 1,
        "render_passes": 2, "render_scale_permille": 800,
        "forest_branch_count": 4, "forest_shadow_map_px": 512,
        "coverage_permille": 1000, "animate_transform": True,
    }),
    "app-forest-hq-875.json": ("app", "forest_gles3", {
        "seed": 1, "worker_count": 2, "work_units": 20000, "target_duration_ms": 16,
        "warmup_ms": 5000, "duration_ms": 30000, "repetitions": 1,
        "mesh_grid": 32, "instance_count": 32, "shader_iterations": 1,
        "render_passes": 2, "render_scale_permille": 875,
        "forest_branch_count": 4, "forest_shadow_map_px": 512,
        "coverage_permille": 1000, "animate_transform": True,
    }),
    "app-forest-hq2-p2.json": ("app", "forest_gles3", {
        "seed": 1, "worker_count": 2, "work_units": 20000, "target_duration_ms": 16,
        "warmup_ms": 5000, "duration_ms": 30000, "repetitions": 1,
        "mesh_grid": 32, "instance_count": 32, "shader_iterations": 1,
        "render_passes": 2, "render_scale_permille": 875,
        "forest_branch_count": 4, "forest_shadow_map_px": 512,
        "coverage_permille": 1000, "animate_transform": True,
        "forest_leaf_physics_version": 1, "forest_leaf_count": 8192,
        "forest_leaf_substeps": 2,
    }),
    "app-forest-hq2-p4.json": ("app", "forest_gles3", {
        "seed": 1, "worker_count": 2, "work_units": 20000, "target_duration_ms": 16,
        "warmup_ms": 5000, "duration_ms": 30000, "repetitions": 1,
        "mesh_grid": 32, "instance_count": 32, "shader_iterations": 1,
        "render_passes": 2, "render_scale_permille": 875,
        "forest_branch_count": 4, "forest_shadow_map_px": 512,
        "coverage_permille": 1000, "animate_transform": True,
        "forest_leaf_physics_version": 1, "forest_leaf_count": 8192,
        "forest_leaf_substeps": 4,
    }),
    "app-forest-hq2-p8.json": ("app", "forest_gles3", {
        "seed": 1, "worker_count": 2, "work_units": 20000, "target_duration_ms": 16,
        "warmup_ms": 5000, "duration_ms": 30000, "repetitions": 1,
        "mesh_grid": 32, "instance_count": 32, "shader_iterations": 1,
        "render_passes": 2, "render_scale_permille": 875,
        "forest_branch_count": 4, "forest_shadow_map_px": 512,
        "coverage_permille": 1000, "animate_transform": True,
        "forest_leaf_physics_version": 1, "forest_leaf_count": 8192,
        "forest_leaf_substeps": 8,
    }),
}


def fail(message):
    print("FAIL:", message)
    sys.exit(1)


def check_preset(path, require_new):
    try:
        obj = json.loads(path.read_text())
    except Exception as exc:
        fail(f"{path.name}: invalid JSON: {exc}")
    unknown = set(obj) - KNOWN
    if unknown:
        fail(f"{path.name}: unknown keys {sorted(unknown)}")
    merged = dict(DEFAULT)
    merged.update(obj)
    mode = merged.get("mode")
    payload = merged.get("payload")
    if merged.get("schema_version") != 1:
        fail(f"{path.name}: schema_version must be 1")
    if mode not in PAYLOAD_MATRIX:
        fail(f"{path.name}: invalid mode {mode}")
    if payload not in PAYLOAD_MATRIX[mode]:
        fail(f"{path.name}: payload {payload} not allowed for mode {mode}")
    for key, (lo, hi) in RANGES.items():
        value = merged.get(key)
        if not isinstance(value, int) or isinstance(value, bool) or not (lo <= value <= hi):
            fail(f"{path.name}: {key}={value!r} not in [{lo},{hi}]")
    if not isinstance(merged.get("animate_transform"), bool):
        fail(f"{path.name}: animate_transform must be boolean")
    px = merged["forest_shadow_map_px"]
    if px & (px - 1):
        fail(f"{path.name}: forest_shadow_map_px must be a power of two")
    leaf_version = merged["forest_leaf_physics_version"]
    leaf_count = merged["forest_leaf_count"]
    leaf_substeps = merged["forest_leaf_substeps"]
    if leaf_version == 0:
        if leaf_count != 0 or leaf_substeps != 0:
            fail(f"{path.name}: disabled forest leaf physics requires zero count and substeps")
    elif leaf_count == 0 or leaf_substeps == 0:
        fail(f"{path.name}: forest leaf physics requires positive count and substeps")
    if payload == "forest_gles3":
        if merged["render_passes"] < 2:
            fail(f"{path.name}: forest needs render_passes >= 2")
        if merged["instance_count"] < 4:
            fail(f"{path.name}: forest needs instance_count >= 4")
    else:
        if (merged["forest_branch_count"], px) != (4, 1024):
            fail(f"{path.name}: forest fields must stay default for payload {payload}")
        if (leaf_version, leaf_count, leaf_substeps) != (0, 0, 0):
            fail(f"{path.name}: leaf fields must stay default for payload {payload}")
    if leaf_version == 1 and payload != "forest_gles3":
        fail(f"{path.name}: leaf physics requires forest_gles3")
    if mode in ("app", "game") and merged["worker_count"] > merged["work_units"]:
        fail(f"{path.name}: worker_count > work_units")
    if require_new:
        if payload == "legacy":
            fail(f"{path.name}: new preset must select a new payload")
        if merged.get("warmup_ms") != 5000 or merged.get("duration_ms") != 30000:
            fail(f"{path.name}: qualification preset must use 5000/30000 ms")
        if merged.get("repetitions") != 1:
            fail(f"{path.name}: qualification preset must use one repetition")
    return merged


def main():
    # Default asset: legacy-compatible new fields.
    for key, expected in {
        "payload": "legacy", "coverage_permille": 1000, "mesh_grid": 32,
        "instance_count": 16, "shader_iterations": 4, "render_passes": 1,
        "render_scale_permille": 1000, "animate_transform": False,
        "forest_branch_count": 4, "forest_shadow_map_px": 1024,
        "forest_leaf_physics_version": 0, "forest_leaf_count": 0,
        "forest_leaf_substeps": 0,
    }.items():
        if DEFAULT.get(key) != expected:
            fail(f"default-run {key}={DEFAULT.get(key)!r}, expected {expected!r}")

    presets = sorted((ROOT / "presets").glob("*.json"))
    if len(presets) != 35:
        fail(f"expected 35 presets, found {len(presets)}")
    for path in presets:
        check_preset(path, path.name in EXPECTED_PRESETS)
    for name, (mode, payload, fields) in EXPECTED_PRESETS.items():
        merged = check_preset(ROOT / "presets" / name, True)
        if merged["mode"] != mode or merged["payload"] != payload:
            fail(f"{name}: wrong mode/payload")
        for key, value in fields.items():
            if merged.get(key) != value:
                fail(f"{name}: {key}={merged.get(key)!r}, expected {value!r}")
    hq_objects = []
    for name in ("app-forest-hq-750.json", "app-forest-hq-800.json", "app-forest-hq-875.json"):
        obj = json.loads((ROOT / "presets" / name).read_text())
        obj.pop("render_scale_permille")
        hq_objects.append(obj)
    if not (hq_objects[0] == hq_objects[1] == hq_objects[2]):
        fail("HQ presets must differ only in render_scale_permille")
    hq875 = json.loads((ROOT / "presets/app-forest-hq-875.json").read_text())
    hq2_objects = []
    for name in ("app-forest-hq2-p2.json", "app-forest-hq2-p4.json",
                 "app-forest-hq2-p8.json"):
        obj = json.loads((ROOT / "presets" / name).read_text())
        for key in ("forest_leaf_physics_version", "forest_leaf_count",
                    "forest_leaf_substeps"):
            if key not in obj:
                fail(f"{name}: missing {key}")
            obj.pop(key)
        if obj != hq875:
            fail(f"{name}: must match app-forest-hq-875 apart from leaf fields")
        hq2_objects.append(json.loads((ROOT / "presets" / name).read_text()))
    hq2_base = []
    for obj in hq2_objects:
        obj.pop("forest_leaf_substeps")
        hq2_base.append(obj)
    if not (hq2_base[0] == hq2_base[1] == hq2_base[2]):
        fail("HQ2 presets must differ only in forest_leaf_substeps")

    # Render evidence schema and emission.
    mode_evidence = (ROOT / "src/org/lineageos/sfworkload/ModeEvidence.java").read_text()
    header_match = re.search(r'RENDER_HEADER\s*=\s*(.*?);', mode_evidence, re.S)
    if not header_match:
        fail("ModeEvidence RENDER_HEADER not found")
    header = "".join(re.findall(r'"([^"]*)"', header_match.group(1)))
    if header != RENDER_HEADER:
        fail(f"ModeEvidence RENDER_HEADER mismatch: {header!r}")
    for needle in ('"render_file"', "requiresRenderEvidence()", "addRenderRow"):
        if needle not in mode_evidence:
            fail(f"ModeEvidence missing {needle}")
    run_config = (ROOT / "src/org/lineageos/sfworkload/RunConfig.java").read_text()
    for needle in ('"render_file"', '"render_file_sha256"', '"render_file_error"', '"shader_error"'):
        if needle not in run_config:
            fail(f"RunConfig result allowlist missing {needle}")
    mode_run = (ROOT / "src/org/lineageos/sfworkload/ModeRun.java").read_text()
    for needle in ("renderRow(", "renderSwapped", "isEnginePayload()", "isHwuiAgs()",
                   "isForestGles()", "forestDrawCallsPerFrame",
                   "forestCompletedInstancesPerFrame", "forest_leaf_integrations_per_frame",
                   "forest_completed_instances_per_frame"):
        if needle not in mode_run:
            fail(f"ModeRun missing {needle}")
    vloop = (ROOT / "src/org/lineageos/sfworkload/VsyncLoop.java").read_text()
    for needle in ("recordCompositeRenderRow", "isSfComposite()", "renderEvidence.addRenderRow"):
        if needle not in vloop:
            fail(f"VsyncLoop missing {needle}")

    # AGSL implementation: cached RuntimeShader, explicit failure, bounded draws.
    view = (ROOT / "src/org/lineageos/sfworkload/ModeWorkloadView.java").read_text()
    for needle in ("RuntimeShader", "new RuntimeShader(AGSL_SOURCE)", "setFloatUniform",
                   "throw new IllegalStateException", "agslSourceHash", "RuntimeShader unavailable"):
        if needle not in view:
            fail(f"ModeWorkloadView missing {needle}")
    if "agslShader == null" in view and "return" in view.split("agslShader == null", 1)[1][:200].lower():
        pass  # explicit throw is required and checked below
    if "throw new IllegalStateException(\"RuntimeShader is not available" not in view:
        fail("AGSL null shader must fail explicitly, not fall back")

    # Engine implementation: EGL owner, FBOs, no per-frame compile/readback/forced sync.
    engine = (ROOT / "src/org/lineageos/sfworkload/EngineRenderer.java").read_text()
    for needle in ("EGL14.eglCreateContext", "EGL14.eglCreateWindowSurface", "EGL14.eglSwapBuffers",
                   "GLES30.GL_RGBA8", "glGenFramebuffers", "glGenVertexArrays",
                   "glDrawElements", "glUniform1f", "glUniform4f"):
        if needle not in engine:
            fail(f"EngineRenderer missing {needle}")
    shaders = (ROOT / "src/org/lineageos/sfworkload/EngineShaders.java").read_text()
    if "layout(location = 0) in vec3 aPosition" not in shaders or "layout(location = 1) in vec3 aNormal" not in shaders or "layout(location = 0) in vec2 aPos" not in shaders:
        fail("EngineShaders must bind explicit vertex attribute locations")
    if "glDrawElementsInstanced" in engine:
        fail("engine_gles3 uses one draw per instance; SCHEMA must match")
    if 'RENDER_HEADER' not in mode_evidence:
        fail("render header missing")
    for license_path in (ROOT / "src/org/lineageos/sfworkload/EngineRenderer.java", ROOT / "src/org/lineageos/sfworkload/ModeRun.java"):
        text = license_path.read_text()
        if "SPDX-License-Identifier: MIT" not in text or "Apache-2.0" in text:
            fail(f"{license_path.name}: expected MIT SPDX header")
    for forbidden in ("glReadPixels", "glFinish", "GLSurfaceView"):
        if forbidden in engine:
            fail(f"EngineRenderer contains forbidden {forbidden}")
    render_body = engine.split("RenderResult render(", 1)[1].split("String eglVendor", 1)[0]
    for forbidden in ("glCompileShader", "glLinkProgram", "glBufferData", "glTexImage2D"):
        if forbidden in render_body:
            fail(f"EngineRenderer per-frame render contains forbidden {forbidden}")
    pool = (ROOT / "src/org/lineageos/sfworkload/HintWorkerPool.java").read_text()
    for needle in ("initEngineOnWorker", "closeEngineOnWorker", "engine.fillInstanceSlice",
                   "engine.render(", "geometryEndNs"):
        if needle not in pool:
            fail(f"HintWorkerPool missing {needle}")
    if "implements BooleanSupplier" not in pool or "public boolean getAsBoolean()" not in pool:
        fail("HintWorkerPool must reuse Cycle as its cancellation supplier")
    worker_calls = pool.split("engine.fillInstanceSlice(", 1)
    if len(worker_calls) != 2:
        fail("HintWorkerPool fillInstanceSlice call missing")
    worker_call = worker_calls[1].split(";", 1)[0]
    if "() ->" in worker_call or ", cycle)" not in worker_call:
        fail("HintWorkerPool must pass Cycle without allocating a cancellation lambda")
    if "index == 0" not in pool:
        fail("HintWorkerPool must assign worker 0 as EGL owner")

    # Result/evidence render rows must be wired for every new payload callback path.
    if "isSfComposite()" not in (ROOT / "src/org/lineageos/sfworkload/WorkloadActivity.java").read_text():
        fail("WorkloadActivity must create SF composite render evidence")

    # Forest payload: instanced terrain/tree/foliage, shadow depth, PBR, multi-pass.
    forest = (ROOT / "src/org/lineageos/sfworkload/ForestRenderer.java").read_text()
    fshaders = (ROOT / "src/org/lineageos/sfworkload/ForestShaders.java").read_text()
    fmesh = (ROOT / "src/org/lineageos/sfworkload/ForestMesh.java").read_text()
    for needle in ("glDrawElementsInstanced", "glVertexAttribDivisor",
                   "GL_DEPTH_COMPONENT24", "GL_COMPARE_REF_TO_TEXTURE",
                   "glBufferSubData", "glPolygonOffset", "GL_BLEND", "glDepthMask",
                   "GL_CULL_FACE", "requireUniform", "glDrawArraysInstanced",
                   "leafProg", "leafVao", "leafVbo", "leafUpload", "ForestLeaves",
                   "leaves.stepSlice", "leafCamRight", "leafSunDir", "leafFogDensity",
                   "long fillInstanceSlice"):
        if needle not in forest:
            fail(f"ForestRenderer missing {needle}")
    body = forest.split("void renderFrame(", 1)[1].split("void releaseGl(", 1)[0]
    for bad in ("glCompileShader", "glLinkProgram", "glBufferData", "glTexImage2D",
                "glGen", "glDelete", "allocateDirect", "new "):
        if bad in body:
            fail(f"ForestRenderer per-frame render contains forbidden {bad}")
    for text, name in ((forest, "ForestRenderer"), (fshaders, "ForestShaders"),
                       (fmesh, "ForestMesh")):
        for bad in ("glReadPixels", "glFinish", "GLSurfaceView"):
            if bad in text:
                fail(f"{name} contains forbidden {bad}")
        if "SPDX-License-Identifier: MIT" not in text:
            fail(f"{name}: MIT SPDX header")
    if "import android" in fmesh or "import android" in fshaders:
        fail("ForestMesh/ForestShaders must stay host-testable (no android imports)")
    ftextures_path = ROOT / "src/org/lineageos/sfworkload/ForestTextures.java"
    if not ftextures_path.exists():
        fail("ForestTextures.java missing")
    ftextures = ftextures_path.read_text()
    for needle in ("final class ForestTextures", "static Texture bark", "static Texture ground",
                   "static Texture foliage", "mipmaps(", "LEAF_CUTOFF", "ForestMesh.mix64"):
        if needle not in ftextures:
            fail(f"ForestTextures missing {needle}")
    if "import android" in ftextures:
        fail("ForestTextures must stay host-testable (no android imports)")
    if "SPDX-License-Identifier: MIT" not in ftextures:
        fail("ForestTextures: MIT SPDX header")
    for needle in ("GL_RGBA8", "glTexStorage2D", "glTexSubImage2D",
                   "GL_LINEAR_MIPMAP_LINEAR", "materialTextures[0]", "uBark", "uGround",
                   "uFoliage", "bindTreeAttributes", "glVertexAttribPointer(6, 2",
                   "glVertexAttribPointer(7, 3", "GL_TEXTURE3", "GL_TEXTURE4",
                   "GL_TEXTURE5", "SUN_DIR[0] * 45f"):
        if needle not in forest:
            fail(f"ForestRenderer missing {needle}")
    if "-SUN_DIR[0] * 45f" in forest:
        fail("shadow light camera must face the shading sun direction")
    if "glGenerateMipmap" in forest:
        fail("ForestRenderer must upload generated mip chains, not glGenerateMipmap")
    forest_body = forest.split("void renderFrame(", 1)[1].split("void releaseGl(", 1)[0]
    for bad in ("glTexStorage2D", "glTexSubImage2D", "glGenerateMipmap"):
        if bad in forest_body:
            fail(f"ForestRenderer per-frame render contains forbidden {bad}")
    if forest_body.count("r.drawCalls++") != 10:
        fail("ForestRenderer renderFrame must contain exactly 10 draw call increments")
    if forest_body.count("r.completedInstances += n") != 2:
        fail("ForestRenderer renderFrame must credit instances at both completion points")
    if forest_body.count("r.completedInstances += leaves.count()") != 1:
        fail("ForestRenderer renderFrame must contain one conditional leaf instance increment")
    if "r.drawCalls =" in forest_body or "r.completedInstances =" in forest_body:
        fail("ForestRenderer renderFrame must not assign draw/instance totals from config")
    for needle in ("uniform sampler2D uFoliage", "leafCoverage", "uBark", "uGround",
                   "shadeFast", "layout(location = 6) in vec2 aUv",
                   "layout(location = 7) in vec3 aDetailDelta",
                   "vec3 local = aPosition - (1.0 - detail) * aDetailDelta",
                   "smoothstep(100.0, 400.0, distance2)",
                   "static final String LEAF_VERTEX", "static final String LEAF_FRAGMENT",
                   "hashes(boolean includeLeaves)", "leaf_vertex=", "leaf_fragment="):
        if needle not in fshaders:
            fail(f"ForestShaders missing {needle}")
    leaf_sources = fshaders.split(
        "static final String LEAF_VERTEX =", 1
    )[1].split("static String hashes(", 1)[0]
    declared = set(re.findall(r"uniform\s+\w+\s+(u\w+);", leaf_sources))
    resolved = set(re.findall(r'uniform\(leafProg,\s*"(u\w+)"\)', forest))
    if declared != resolved:
        fail(f"leaf uniform mismatch: unresolved={sorted(declared - resolved)}, "
             f"undeclared={sorted(resolved - declared)}")
    fleaves_path = ROOT / "src/org/lineageos/sfworkload/ForestLeaves.java"
    if not fleaves_path.exists():
        fail("ForestLeaves.java missing")
    fleaves = fleaves_path.read_text()
    for needle in ("final class ForestLeaves", "INSTANCE_FLOATS = 8", "SIMULATION_HZ = 60",
                   "long stepSlice(", "stateHash(", "terrainHeight(", "integrate(",
                   "pack(", "ForestMesh.mix64", "float[] instanceData"):
        if needle not in fleaves:
            fail(f"ForestLeaves missing {needle}")
    if "import android" in fleaves:
        fail("ForestLeaves must stay host-testable (no android imports)")
    if "SPDX-License-Identifier: MIT" not in fleaves:
        fail("ForestLeaves: MIT SPDX header")
    for bad in ("glReadPixels", "glFinish"):
        if bad in fleaves:
            fail(f"ForestLeaves contains forbidden {bad}")
    leaf_hot = fleaves.split("long stepSlice(", 1)[1]
    for bad in ("allocateDirect", "new ", "SystemClock", "currentTimeMillis",
                "nanoTime", "ArrayList", "java.util", "Double", "Integer", "stream("):
        if bad in leaf_hot:
            fail(f"ForestLeaves hot path contains forbidden {bad}")
    post_shader = fshaders.split("static final String POST_FRAGMENT", 1)[1]
    if "uTexel" in post_shader:
        fail("POST_FRAGMENT must not require uTexel")
    for needle in ("precision highp sampler2DShadow", "sampler2DShadow", "dGgx",
                   "gSmith", "fSchlick", "metallic", "roughness",
                   "layout(location = 3) in vec4 iPosHeight",
                   "layout(location = 4) in vec4 iParams",
                   "layout(location = 5) in vec4 iShape", "uFogDensity",
                   "uShadowMatrix", "uLightViewProj", "discard", "gl_FrontFacing"):
        if needle not in fshaders:
            fail(f"ForestShaders missing {needle}")
    canon = run_config.split("private String canonical()", 1)[1].split(
        "static String bounded", 1)[0]
    forest_if = "if (PAYLOAD_FOREST_GLES3.equals(payload)) {"
    if canon.count(forest_if) != 1:
        fail("canonical must contain one forest_gles3 block")
    forest_block = canon.split(forest_if, 1)[1]
    if ('";forest_branch_count="' not in forest_block
            or '";forest_shadow_map_px="' not in forest_block):
        fail("forest_branch_count/forest_shadow_map_px must be appended for forest_gles3")
    nested = re.search(r'if \(forestLeafPhysicsVersion != 0\) \{([^{}]*)\}',
                       forest_block, re.S)
    if not nested:
        fail("leaf fields must be appended only when leaf physics is enabled")
    for key in ("forest_leaf_physics_version", "forest_leaf_count",
                "forest_leaf_substeps"):
        if key not in nested.group(1):
            fail(f"leaf canonical block missing {key}")
        if canon.count(f";{key}=") != 1:
            fail(f"{key} must appear once in canonical text")
    outer = forest_block.split("if (forestLeafPhysicsVersion != 0) {", 1)[0]
    remainder = forest_block.split("if (forestLeafPhysicsVersion != 0) {", 1)[1]
    remainder = remainder.split("}", 1)[1]
    if "forest_leaf_" in outer or "forest_leaf_" in remainder:
        fail("leaf fields appear outside the leaf conditional block")
    wa = (ROOT / "src/org/lineageos/sfworkload/WorkloadActivity.java").read_text()
    if "isEnginePayloadName(requestedPayload)" not in wa:
        fail("WorkloadActivity must create SurfaceView for forest")
    if "isEnginePayload()" not in pool:
        fail("HintWorkerPool must create engine for forest")
    for mf in ("AndroidManifest.xml", "AndroidManifestGame.xml"):
        t = (ROOT / mf).read_text()
        if 'versionCode="41"' not in t or 'versionName="21"' not in t:
            fail(f"{mf}: version 41/21")
        if "uses-permission" in t:
            fail(f"{mf}: no permissions allowed")

    bp = (ROOT / "Android.bp").read_text()
    apps = re.findall(r"android_app\s*\{([^}]*)\}", bp, re.S)
    expected_modules = {
        "SfWorkload": "AndroidManifest.xml",
        "SfWorkloadGame": "AndroidManifestGame.xml",
    }
    modules = {}
    for block in apps:
        name = re.search(r'\bname\s*:\s*"([^"]+)"', block)
        manifest = re.search(r'\bmanifest\s*:\s*"([^"]+)"', block)
        if not name or not manifest:
            fail("Android.bp: missing app name or manifest")
        modules[name.group(1)] = manifest.group(1)
    if len(apps) != 2 or modules != expected_modules:
        fail(f"Android.bp: unexpected app modules {modules}")

    print(f"OK: {len(presets)} presets, render schema, AGSL, engine, forest, worker ownership, "
          "allowlists")


if __name__ == "__main__":
    main()
