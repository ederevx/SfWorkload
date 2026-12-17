# SfWorkload

A small Android instrumentation workload for measuring SurfaceFlinger, HWUI,
and public `PerformanceHintManager` behavior on Android devices. It is
used for local performance experiments; it does not request root or privileged
permissions.

## Modes and payloads

- `sf` — SurfaceView + direct `SurfaceControl` layers. `payload=sf_composite`
  uses patterned 512×512 buffers, coverage scaling, alpha, and bounded motion.
- `hwui` — hardware-accelerated View drawing controlled by `hwui_draw_ops`.
  `payload=hwui_agsl` caches an AGSL `RuntimeShader` and updates its uniforms
  per frame; shader compilation failure is an explicit error.
- `app` / `game` — explicit public `PerformanceHintManager.createHintSession`
  on persistent owned worker threads. `payload=engine_gles3` runs an
  EGL/GLES3 renderer owned by worker 0 with worker-generated instance data,
  depth-tested indexed draws, two reusable RGBA8 FBOs, and a final window pass.
  `payload=forest_gles3` adds a genuine 3D forest workload: heightfield terrain,
  instanced trees with detailed trunks/branches and foliage clusters/cards,
  deterministic procedural bark/ground/foliage textures with filtered mip
  chains and alpha cutout, directional diffuse lighting for
  `shader_iterations=1` (metallic/roughness PBR for higher iteration counts),
  a shadow-map depth pass with corrected bias and PCF, depth-dependent height
  fog, procedural sky, and simplified vignette/gamma post-processing.
  Medium/heavy presets cover app and game; APP-only HQ presets are
  `app-forest-hq-750`, `app-forest-hq-800` and `app-forest-hq-875`.
  Opt-in falling-leaf physics (`forest_leaf_physics_version=1`) adds 8192
  seeded particles integrated over one 1/60-second simulated interval per
  callback, subdivided into equal substeps across the existing hint-session
  workers and drawn once per color pass with a dedicated instanced leaf
  shader; the `app-forest-hq2-p2`, `app-forest-hq2-p4` and
  `app-forest-hq2-p8` presets keep HQ875 rendering fixed while varying
  `forest_leaf_substeps` across 2, 4 and 8.

`game` uses the separate `org.lineageos.sfworkload.game` package with
`android:appCategory="game"`; the two APKs share the same DEX and assets and
differ only in package/category/instrumentation target.

## Configuration and evidence

Run through instrumentation with `config_json`; `assets/default-run.json`
documents the defaults and `SCHEMA.md` lists all fields, ranges, modes, and
payload limits. Validation rejects unknown keys, incompatible payloads,
overflow, invalid ranges, and visually static SF configurations before the
Activity launches.

Presets live in `presets/`. Evidence is written under the app's external
files directory (`sfworkload/`): callback ledger, config, campaign record,
mode/session CSVs, and `render.csv` for the new payloads. The render file
records per-callback render observations (`render_start_ns`, `geometry_end_ns`,
`draw_end_ns`, `swap_start_ns`, `swap_end_ns`, draw counts, checksum, success,
and error), with explicit unavailable values for irrelevant operations.

## Build

Place the module directory at `adpf-workload-temp` inside an Android or
LineageOS source tree. Select a product providing the required current
public Android SDK and build both application modules.

The build-host configuration used for this revision is:

```sh
source build/envsetup.sh
lunch lineage_dumpling-cp2a-user
m SfWorkload SfWorkloadGame -j32
```

For another compatible product, select its corresponding lunch target.
The module names and Android package identities remain unchanged.

Static checks:

```sh
python3 tests/static_verify.py
python3 tests/verify_forest_render.py --self-test
```

## Documentation

See `SCHEMA.md` for the full configuration/evidence schema and `VERIFICATION.md`
for build and validation history. Device measurements are intentionally not
included in the source repository.

## License

MIT — see [LICENSE](LICENSE).
