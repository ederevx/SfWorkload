# SfWorkload extended configuration schema

The configuration remains the existing `config_json` instrumentation argument
(`am instrument -w -r -e config_json '<json object>' ...`). The object is merged
on top of `assets/default-run.json`: each supplied top-level field replaces the
asset value as a whole (arrays are replaced, never merged). Unknown fields are
rejected in both the asset and the override. Integer fields must be whole JSON
numbers. `schema_version` must be `1`.

## Mode and package validation

`mode=sf|hwui|app|game` selects the primary producer. The running package and
its installed `ApplicationInfo.category` are checked before any run starts:

| mode | accepted package | application category | primary producer |
|---|---|---|---|
| `sf` | `org.lineageos.sfworkload` | non-game | SurfaceFlinger composition via direct `SurfaceControl` children |
| `hwui` | `org.lineageos.sfworkload` | non-game | framework HWUI RenderThread View/Canvas drawing |
| `app` | `org.lineageos.sfworkload` | non-game | public `PerformanceHintManager.createHintSession` (APP remap) |
| `game` | `org.lineageos.sfworkload.game` | `CATEGORY_GAME` (`android:appCategory="game"`) | same explicit session implementation (GAME remap) |

Any other package/mode combination is rejected with `config_error` before the
Activity is launched. The two APKs share the same source and implementation;
the game APK differs only by its package identity and `appCategory`.

## Fields, ranges and defaults

Defaults apply when the field is absent from both the asset and override.
The asset itself carries the existing defaults shown below.

| field | type | accepted range | default |
|---|---|---|---|
| `schema_version` | int | exactly 1 | required |
| `run_id` | string/null | `[A-Za-z0-9._-]{1,...}`, fits evidence filename bound | generated `run-<uuid>` |
| `mode` | string | `sf`, `hwui`, `app`, `game` | `sf` |
| `payload` | string | mode-dependent: `sf` allows `legacy`/`sf_composite`; `hwui` allows `legacy`/`hwui_agsl`; `app`/`game` allow `legacy`/`engine_gles3`/`forest_gles3` | `legacy` |
| `coverage_permille` | int | 100..1000 | `1000` |
| `mesh_grid` | int | 4..128 | `32` |
| `instance_count` | int | 1..256 | `16` |
| `shader_iterations` | int | 1..64 | `4` |
| `render_passes` | int | 1..8 | `1` |
| `render_scale_permille` | int | 250..1000 | `1000` |
| `animate_transform` | boolean | true/false | `false` |
| `forest_branch_count` | int | 2..8 (`forest_gles3` only; must be 4 otherwise) | `4` |
| `forest_shadow_map_px` | int | 256..2048, power of two (`forest_gles3` only; must be 1024 otherwise) | `1024` |
| `forest_leaf_physics_version` | int | 0..1; 0 disables falling leaves, 1 enables deterministic leaf physics (`forest_gles3` only; must be 0 otherwise) | `0` |
| `forest_leaf_count` | int | 0..16384; must be 0 when physics version is 0 and >0 when version is 1 | `0` |
| `forest_leaf_substeps` | int | 0..8; must be 0 when physics version is 0 and >0 when version is 1 | `0` |
| `seed` | int | 0..2147483647 | `1` |
| `work_units` | int | 1..10000000 | `20000` |
| `target_duration_ms` | int | 1..1000 | `16` |
| `worker_count` | int | 1..4, and <= `work_units` for app/game | `1` |
| `burst_period_cycles` | int | 0..100000 | `0` |
| `burst_length_cycles` | int | 0..100000 | `0` |
| `burst_work_units` | int | 0..10000000 | `0` |
| `hwui_draw_ops` | int | 1..20000 | `600` |
| `width_px`, `height_px` | int | >=1 | `128` (asset) |
| `positions` | array | `[period][layers][2]`, period/layers >=1, total entries <= `max_position_entries` | asset 1 layer, 2 frames |
| `colors_argb` | array of `#AARRGGBB` | count >=1 and divisible by layer count | asset 2 colors |
| `alpha` | number | finite, `(0, 1]` | `1.0` |
| `opaque` | boolean | true/false | required/asset |
| `z_order` | array of int | length = layer count | asset |
| `allow_overlap` | boolean | true/false | asset |
| `warmup_ms` | int | >=0 | `2000` (qualification presets use `5000`) |
| `duration_ms` | int | >=1 | `10000` (qualification presets use `30000`) |
| `repetitions` | int | >=1 | `3` (qualification presets use `1`) |
| `prepare_timeout_ms` | int | >=1 | `10000` |
| `callback_timeout_ms` | int | >=1 | `2000` |
| `drain_timeout_ms` | int | >=1 | `2000` |
| `reset_settle_ms` | int | >=0 | `1000` |
| `evidence_timeout_ms` | int | >=1 | `10000` |
| `destruction_timeout_ms` | int | >=1 | `20000` |
| `max_inline_text` | int | >=32 | `1024` |
| `max_callbacks` | int | 1..20000 (bounds per-callback evidence memory; row budget = 4*max_callbacks+128) | `10000` |
| `phase_slack_ms` | int | >=0 | `5000` |
| `liveness_period_divisor` | int | >=1 | `4` |
| `liveness_min_period_ms` | int | >=1 | `50` |
| `refresh_hz_tolerance` | number | >=0 | `0.5` |
| `max_total_buffer_bytes` | int | >=1 | `268435456` |
| `max_position_entries` | int | >=1 | `65536` |
| `max_campaign_ms` | int | >=1 | `3600000` |
| `required_display_id` | int/null | >=0 | null |
| `required_mode_id` | int/null | >=0 | null |
| `required_refresh_hz` | number/null | finite `> 0` | null |
| `required_rotation` | int/null | 0..3 | null |
| `required_brightness` | int/null | 0..255 | null |

### Burst semantics

A cycle number is the global 1-based Choreographer callback sequence, including
warmup and measured callbacks. If all three burst fields are zero, bursts are
disabled. Otherwise `burst_period_cycles` must be 1..100000,
`burst_length_cycles` must be 1..`burst_period_cycles`, and `burst_work_units`
must be 1..10000000. For cycle `n`, `pos = floorMod(n, burst_period_cycles)`;
cycles with `pos < burst_length_cycles` use `burst_work_units`, all other cycles
use `work_units`. `work_units` and `burst_work_units` are distributed across
the `worker_count` stable workers (floor plus one for the first remainder
workers). `target_duration_ms` is constant for the whole session and is passed to `createHintSession` as nanoseconds. If `burst_work_units < worker_count`, some workers receive zero assigned units for a burst cycle; base `work_units` is required to be at least `worker_count` for app/game.

### Mode behavior

- **sf:** preserves the SurfaceView + direct SurfaceControl composition path.
  Every callback builds one transaction changing positions/buffers and applies
  it; layer names include run ID, repetition and layer index. No explicit
  session is created. Existing `records.csv`, `config.txt`, `campaign.txt`
  evidence is preserved. 11-layer opaque, 12-layer alpha-0.5 overlapping and 16-layer alpha-0.5 higher-cost presets are supplied under `presets/`. A configuration whose positions and buffers produce no visible change on any cyclic consecutive frame is rejected as visually static.
  With `payload=sf_composite`, `BufferBank` prepares textured 512x512 RGBA buffers (at least two distinct variants per layer), and `LayerScene` scales each layer to `display * coverage_permille / 1000` using `setScale`, applies deterministic bounded motion/alternating buffers when `animate_transform` is true, and still submits via one `setFrameTimeline(vsyncId)` transaction per callback. New presets: `sf-compose-12-c750`, `sf-compose-16-c850`, `sf-compose-16-c1000`, `sf-compose-24-c1000`.
- **hwui:** hardware-accelerated Activity with a full-screen changing View.
  Each Choreographer callback updates the frame state, requests layout and
  calls `postInvalidateOnAnimation()` (and `invalidate()`) so the framework
  RenderThread draws and reports its own HWUI session. Drawing work is
  `hwui_draw_ops` deterministic shapes; frame callbacks are recorded and
  `Window.OnFrameMetricsAvailableListener` records supported FrameMetrics
  (total/layout/draw/sync/command/swap/GPU/intended vsync/vsync/deadline). No
  explicit PerformanceHintManager session is created. With `payload=hwui_agsl`,
  the same View caches a `RuntimeShader` (AGSL) and updates its uniforms per
  frame with `shader_iterations`; compilation failure is an explicit error.
  Presets: `hwui-agsl-medium` (600 draw ops, 4 iterations) and
  `hwui-agsl-heavy` (1200 draw ops, 8 iterations).
- **app/game:** the View consumes a deterministic worker checksum in the
  displayed frame. One persistent named worker per configured worker
  (`sfworkload-worker-<i>`, excluding UI and RenderThread) is created before
  the session; the session is created through public
  `PerformanceHintManager.createHintSession(tids, targetNs)`. Each intended
  frame waits for one completed cycle, then invalidates the View with that
  cycle's checksum. Worker 0 measures the actual monotonic cycle interval (`cycle_start_ns`/`cycle_end_ns`; invariant `actual_duration_ns == cycle_end_ns - cycle_start_ns`), records per-worker start/end, and calls `reportActualWorkDuration(actual)` at most once per completed cycle, after checking all workers completed their assigned units and before any cancellation can win. A session report and session closure are serialized by one lock. Null/unsupported session, worker failure/timeout, incomplete work or report exception fails the repetition explicitly. No hidden tag selection is used; APP/GAME depends on package category remapping in HintManagerService. A successful Java call proves the public API returned without throwing; vendor HAL processing is a device-side verification question.
  With `payload=engine_gles3`, a visible SurfaceView is rendered by an EGL
  context owned by persistent worker 0 (included once in `createHintSession`),
  while workers 1..3 produce deterministic geometry/instance data; worker 0
  waits the geometry barrier, submits GLES3 indexed draws (one indexed draw per instance) with
  `shader_iterations` and `render_passes` alternating two RGBA8 FBO textures,
  swaps, and only then completes the cycle/report. Presets: `app-gles3-medium`,
  `app-gles3-heavy`, `game-gles3-medium`, `game-gles3-heavy`.
  With `payload=forest_gles3`, the same worker-0 EGL/SurfaceView path renders a
  genuine deterministic 3D forest: a heightfield terrain (`mesh_grid` cells per
  side; at the default grid 32: 1089 vertices, 6144 indices, 2048 triangles),
  instanced trees with trunks and branches (289 vertices, 440 triangles at
  `forest_branch_count=4`), instanced foliage canopy clusters with closed cores
  and cross cards (330 vertices, 350 triangles at 4 branches), deterministic
  procedural bark (128x256, 9 mip levels), ground (256x256, 9 levels) and
  foliage (128x128, 8 levels; periodic 10x10 leaf lattice, cutout 0.48,
  alpha-weighted mips, about 58% base coverage and 53% at 8x8) RGBA8 textures
  sampled with `GL_LINEAR_MIPMAP_LINEAR`, a procedural sky with
  sun/clouds/haze and height fog, and a `GL_DEPTH_COMPONENT24` shadow-map depth
  pass with polygon-offset bias and PCF. Distance-dependent leaf-card
  contraction fades card detail as trees leave the near field (squared camera
  distance 100..400). Directional diffuse lighting is used for
  `shader_iterations=1`, and metallic/roughness PBR lighting
  (GGX/Smith/Schlick) for higher iteration counts. Jittered color rendering
  alternates the two RGBA8 FBOs, and a post pass applies resolve, vignette and
  gamma. Pass 0 is the shadow depth pass; passes 1..N-1 are color passes; the
  post pass samples the last color target and blends the previous target when
  at least two color passes were rendered. `forest_gles3`
  requires `render_passes >= 2` and `instance_count >= 4` trees; each frame
  performs exactly `5*render_passes - 1` draw calls (3 shadow, 5 per color pass,
  1 post) and completes `instance_count * render_passes` instances. Instanced
  draws are used for wood and foliage, in contrast with `engine_gles3`'s one
  draw per instance. Presets: `app-forest-medium`, `app-forest-heavy`,
  `game-forest-medium`, `game-forest-heavy`, plus the higher-detail
  `app-forest-hq-750`, `app-forest-hq-800` and `app-forest-hq-875`
  (`mesh_grid=32`, 32 instances, 4 branches, 512 px shadow map, 2 render passes,
  1 shader iteration, 5 s warmup, 30 s measured, 1 repetition, differing in
  `render_scale_permille`).
  With `forest_leaf_physics_version=1`, the payload additionally integrates
  `forest_leaf_count` seeded particles per callback over one 1/60-second
  simulated interval with `forest_leaf_substeps` equal substeps
  (`1 / (60 * forest_leaf_substeps)` s each, using continuous callback
  sequence). Particle state lives in primitive
  arrays; `spawn()` seeds each particle's tree anchor, canopy position, phase,
  spin and size from the configured seed and particle generation, and
  deterministic respawn occurs on ground contact or terrain-bound exit using the
  actual rendered heightfield triangles. Contiguous particle slices are
  stepped by the existing hint workers before the cycle geometry barrier, and
  their packed instance data is uploaded once per callback. A dedicated
  instanced leaf program draws the whole leaf population once per color pass
  after opaque foliage cutout and before the sky pass; leaves are excluded from
  the shadow pass. A leaf-enabled configuration performs exactly
  `5*render_passes - 1 + (render_passes - 1)` draw calls and completes
  `instance_count * render_passes + forest_leaf_count * (render_passes - 1)`
  instances. The three leaf fields are appended to the canonical
  configuration text only when `forest_leaf_physics_version != 0`, preserving
  every legacy configuration hash. Leaf-enabled presets:
  `app-forest-hq2-p2`, `app-forest-hq2-p4` and `app-forest-hq2-p8`
  (`forest_leaf_count=8192`, `render_scale_permille=875`, differing only in
  `forest_leaf_substeps` 2, 4 and 8).
  With `payload=hwui_agsl`, the accelerated View caches a `RuntimeShader`, sets
  changing uniforms and performs `hwui_draw_ops` bounded repeated Canvas draws;
  a missing or uncompilable RuntimeShader is an explicit failure, never a
  silent fallback. Presets: `hwui-agsl-medium`, `hwui-agsl-heavy`.

## Evidence files

Written under the app's external files directory `sfworkload/`:

- `sfworkload-<runid>-r<rep>.csv`: existing per-callback/submission/commit
  ledger (all modes; hwui/app/game have callback rows and no SF submissions).
- `sfworkload-<runid>-config.txt`: exact canonical effective config, SHA-256 =
  `config_hash`.
- `sfworkload-<runid>-campaign.txt`: campaign scalars, repetition summaries,
  file links/digests.
- `sfworkload-<runid>-r<rep>-mode.csv`: hwui/app/game frame callback rows and
  FrameMetrics rows (`row_type=frame` / `frame_metrics`), including clock
  domains, vsync ID, intended deadline, callback/invalidation/draw timestamps
  (`invalidation_ns` is the View invalidation time, not an SF submission),
  rendered sequence/checksum, work units, target/actual duration, report
  outcome, worker TIDs, result checksum, metric values, `metric_association`
  (`vsync_id`, `intended_vsync` or `none`) and errors. FrameMetrics are
  attributed to the original callback's sequence/phase/measured flag; missing
  measured draws or (for HWUI) missing associated measured FrameMetrics make
  the repetition invalid. `measured_callbacks` is a Bundle int (same type as
  the ledger summary it replaces), never a Long.
- `sfworkload-<runid>-r<rep>-sess.csv` (app/game only): per-cycle worker TIDs,
  target/preferred update rate, work units, worker count, per-worker start/end/
  duration, `cycle_start_ns`, `cycle_end_ns`, `actual_duration_ns`,
  `report_attempted`, report sequence/start/end/outcome/error, completed work
  units, result checksum and error. Every completed or failed cycle gets a row.
- `sfworkload-<runid>-r<rep>-render.csv` (new payloads: `sf_composite`,
  `hwui_agsl`, `engine_gles3`, `forest_gles3`): header
  `sequence,phase,measured,payload,producer_tid,surface_generation,render_start_ns,`
  `geometry_end_ns,draw_end_ns,swap_start_ns,swap_end_ns,draw_calls,passes,`
  `completed_instances,checksum,success,error`. One outcome per applicable
  callback; the row is recorded with
  `success=1` only after the required operation completed (engine requires a
  successful swap; `hwui_agsl` requires the Canvas draw; `sf_composite` requires
  the transaction apply). Irrelevant operations use explicit unavailable values
  (`-1` timestamps, `0` counts) rather than fabricated numbers. The render file
  path and SHA-256 are reported in the repetition evidence bundle and included
  in the campaign record/digest. Campaign summary also records payload,
  `layer_count`, `resolved_coverage_permille`, EGL vendor/renderer/API version,
  shader hashes, actual display/FBO dimensions for the engine payload,
  `agsl_shader_hash` for the AGSL payload, and for `forest_gles3` the
  `forest_tree_count`, `forest_branch_count`, `forest_canopy_clusters`,
  `forest_shadow_map_px`, `forest_terrain_vertices`, `forest_terrain_indices`,
  `forest_wood_vertices`, `forest_wood_indices`, `forest_foliage_vertices`,
  `forest_foliage_indices`, and `forest_draw_calls_per_frame` numeric summary
  keys. When leaf physics is enabled, the summary also records
  `forest_leaf_physics_version`, `forest_leaf_count`, `forest_leaf_substeps`,
  `forest_leaf_simulation_hz`, `forest_leaf_integrations_per_frame`,
  `forest_leaf_draw_calls_per_frame` and
  `forest_completed_instances_per_frame` (configured expectations).

Buffers are in memory and flushed after the measured interval on the evidence
executor. `logcat`/Trace markers use `SFWorkload:Warmup` and
`SFWorkload:Measure` async sections (plus per-frame sections).

## Example commands

Package/instrumentation components:

- normal: `org.lineageos.sfworkload/org.lineageos.sfworkload.WorkloadInstrumentation`
- game: `org.lineageos.sfworkload.game/org.lineageos.sfworkload.WorkloadInstrumentation`

```sh
# Quote config_json safely across host and device shells; use unique run_id values
# for repeated invocations so earlier evidence is not overwritten.
config=$(jq -c . presets/sf-12-layer-alpha-0.5.json)
adb shell "am instrument -w -r -e config_json '$config' org.lineageos.sfworkload/org.lineageos.sfworkload.WorkloadInstrumentation"

config=$(jq -c . presets/hwui-30s.json)
adb shell "am instrument -w -r -e config_json '$config' org.lineageos.sfworkload/org.lineageos.sfworkload.WorkloadInstrumentation"

config=$(jq -c . presets/app-30s.json)
adb shell "am instrument -w -r -e config_json '$config' org.lineageos.sfworkload/org.lineageos.sfworkload.WorkloadInstrumentation"

config=$(jq -c . presets/game-30s.json)
adb shell "am instrument -w -r -e config_json '$config' org.lineageos.sfworkload.game/org.lineageos.sfworkload.WorkloadInstrumentation"

# Burst example (APP): base 20,000 units, one 200,000-unit burst every 60 cycles
config=$(jq -c . presets/app-burst.json)
adb shell "am instrument -w -r -e config_json '$config' org.lineageos.sfworkload/org.lineageos.sfworkload.WorkloadInstrumentation"
```
