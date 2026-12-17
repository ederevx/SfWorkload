# Verification and handoff

Module and APK names were later genericized from `OnePlusSfWorkload`/
`OnePlusSfWorkloadGame` to `SfWorkload`/`SfWorkloadGame`; historical build
sections below keep the module names that were built at the time. The source
repository was also renamed from `ederevx/OnePlusSfWorkload` to
`ederevx/SfWorkload` (remote `git@github.com:ederevx/SfWorkload.git`) with
its commit history unchanged.

## Actual build, static and host verification results (2026-12-17, build15 / forest3d-hq2)

The genericization commit `afb0f882f5006f19beaafae4bd01f41d245d1826` renames the
app modules and documented targets to `SfWorkload`/`SfWorkloadGame` and keeps
the Android package identities unchanged. It is followed by the HQ2
falling-leaf implementation commit `b6f28afdaa4a4f0a68033dbf2f02ddf2a22e7033`
(tree `063f4c5db3d3564487eeeb14b66e80e4f69a86c8`) and the audit-corrective
commits `98365a163a2d717dc257675820570c1b7efb97b5`,
`9767471f24b010eb10c3cc1fff0e623b0ace2192`,
`c6d5af744b6d2c7133747695199ee468102dc7e5`,
`178b92d654c0b7632e353a435360cafc0762f151` and
`f89a0c7d0498d6a1c739b4cba08b98c7e2cb19dd`. The code/build HEAD for build15 is
`f89a0c7d0498d6a1c739b4cba08b98c7e2cb19dd` (tree
`dc8d6f6a1edab649658d33962fce10d65c7b8f55`); a later documentation-only
commit adds this verification section. The patch baseline is
`92ad5ad6866cdd404539bfeb0452c248aad8b906` and the final tree includes all
commits. Build12 staging is retained unchanged. Build13 was withdrawn after
audit found the leaf fragment fog uniform defect, malformed-configuration
verifier gap, repeated invariant computation, and build-provenance/harness
issues. Build14 was superseded by build15 after audit found the per-cycle
capturing cancellation lambda allocated inside the leaf work path; build15
reuses the existing `Cycle` as `BooleanSupplier` and adds static/DEX and
cancellation regressions.

HQ2 extends `forest_gles3` with opt-in falling-leaf physics
(`forest_leaf_physics_version=1`, `forest_leaf_count`, `forest_leaf_substeps`):
8192 seeded particles per HQ2 preset integrated over one 1/60-second simulated
interval per callback, subdivided into equal substeps on contiguous slices of
the existing hint workers, direct rendered-heightfield collision and
deterministic respawn, packed instance upload once per callback, and one
dedicated instanced cutout leaf draw per color pass (excluded from the shadow
pass). The leaf fragment shader shares the vertex stage's camera uniform for
fog; terrain grid geometry and per-substep time are hoisted out of the particle
loop; leaf slices check cancellation at bounded block boundaries and reuse the
worker `Cycle` object as the cancellation supplier without allocating a per-cycle
lambda. The evidence verifier requires whole JSON numbers for leaf fields and the `forest_gles3`
payload. The three leaf fields are appended to canonical configuration text
only when leaf physics is enabled, preserving legacy configuration hashes;
leaf-enabled draw and completed-instance formulas are
`5*render_passes - 1 + (render_passes - 1)` and
`instance_count * render_passes + forest_leaf_count * (render_passes - 1)`.
Legacy formulas remain `5*render_passes - 1` and
`instance_count * render_passes`. New APP-only presets at HQ875 are
`app-forest-hq2-p2`, `app-forest-hq2-p4` and `app-forest-hq2-p8`
(`forest_leaf_count=8192`, `forest_leaf_substeps=2/4/8`, otherwise identical to
`app-forest-hq-875`). Both manifests are versionCode 41 / versionName 21. No
device execution or device configuration change was performed.

Build provenance: the host build and APK build ran from the published
code/build HEAD `f89a0c7d0498d6a1c739b4cba08b98c7e2cb19dd` after
`git ls-remote origin refs/heads/master` confirmed the same commit. Each build
ran through a Makefile whose `clean` prerequisite removed the relevant output
directory first; the APK build clean removed
`out/soong/.intermediates/adpf-workload-temp`, the two installed workload app
directories and the temporary module copy, then synchronized the module copy,
verified pre-build source/module parity, and ran the build. Post-build parity
was checked read-only and matched. Build command (successful, exit 0, 02:10;
log `/home/ederevx/roms/lineage-24-4-19/logs/build15.log`, 12999 bytes, sha256
`a19d33260c2d60ce31737d90e07d71e00c9406e404e97f6a2dcb5a6ed236d5bf`): the
Makefile's final step ran `cd /home/ederevx/roms/lineage-24-4-19 && source build/envsetup.sh && lunch lineage_dumpling-cp2a-user && m SfWorkload SfWorkloadGame -j32`

Output APKs:

- normal: `/home/ederevx/roms/lineage-24-4-19/out/target/product/dumpling/system_ext/app/SfWorkload/SfWorkload.apk`
  - size 233764 bytes
  - SHA-256 `03aee92a8dd3ccf34abd2954d5fa4f9cf93e7c0f80f65af18bc9a6678a63329e`
- game: `/home/ederevx/roms/lineage-24-4-19/out/target/product/dumpling/system_ext/app/SfWorkloadGame/SfWorkloadGame.apk`
  - size 233764 bytes
  - SHA-256 `2b86b68262a51c95ea3d1cede8881cf008fc3cb0082c9f5ec350e2971bacc157`

Verified via `aapt2 dump badging` / `dump xmltree`, `apksigner verify
--print-certs`, and zip/DEX inspection (transcript
`/home/ederevx/roms/lineage-24-4-19/logs/build15-verify.txt`, 9673 bytes,
sha256 `c3a7468898489bc07d62e1076b6895f2b9591618665d8d214977f3dee73f2db7`):

- packages `org.lineageos.sfworkload` and `org.lineageos.sfworkload.game`,
  versionCode 41, versionName 21, minSdkVersion 37, no `uses-permission`,
  normal manifest has no `appCategory`, game manifest has
  `android:appCategory=0` (`CATEGORY_GAME`), Activity and instrumentation
  targets preserved.
- Both APKs are V3.0-signed with the unchanged certificate SHA-256
  `ae92b1f0ec7d317cf923b48c9965f0f580019e0605f55ddc65c33ac21460bf37` and
  SHA-1 `14d6d51b55b1f74a4c7aae9a654d160938d5aab1`.
- Each APK contains 4 entries; `assets/default-run.json` byte-matches the source
  asset; `classes.dex` files are byte-identical, 224236 bytes, SHA-256
  `e0be1483b999c12a7ca5f1e52c3dcce19f603452e9ce4c73975d608f84f079ce`.
  DEX strings contain `forest_gles3`, `ForestRenderer`, `ForestLeaves`,
  `forest_leaf_physics_version`, `forest_leaf_count`, `forest_leaf_substeps`,
  `glDrawElementsInstanced`, `glDrawArraysInstanced`,
  `glVertexAttribDivisor`, and `sampler2DShadow`, and contain neither
  `glReadPixels` nor `glFinish` nor
  `HintWorkerPool$$ExternalSyntheticLambda`.

Static and host verification (all in the build15 verify transcript):

- `python3 -I tests/static_verify.py` → `OK: 35 presets, render schema, AGSL,
  engine, forest, worker ownership, allowlists` (source and module copy),
  including a regression that `HintWorkerPool` passes its `Cycle` supplier
  without a capturing lambda.
- `python3 -I tests/verify_forest_render.py --self-test` → `OK: forest render
  verifier self-test (positives and negatives)`, including legacy and
  leaf-enabled draw/instance fixtures, shadow-pass overcount, partial
  population, unknown physics version and disabled-with-particles rejection,
  plus boolean version, string count, fractional substeps and incompatible
  payload rejection.
- `tests/ForestMeshSmoke.java` → `OK: leaf physics full-run stateHash=
  add0e9067a94e032 integrations=34406400 respawnGenerationSum=89553` (the P2
  configuration: 8192 particles, 2 substeps) and `OK: forest mesh/shader/texture
  smoke (60 meshes, 4 tree counts, 14 shader sources, 3 material textures)`.
  Leaf physics checks cover independent determinism, different-seed divergence,
  1/2/4-worker partitions, reverse worker order, odd population 8191 coverage,
  terrain vertex and both triangle interiors, deterministic respawn generations,
  warmup-boundary continuity, equal simulated time across 2/4/8 substeps,
  maximum count/substeps allocation, cancellation at a bounded block boundary
  returning zero checksum, and legacy/enabled shader hash list separation. The
  P4 projection run is a separate configuration and reports stateHash
  `454be5f76d2985d5` at sequence 2100.
- All 14 GLSL ES 3.00 sources passed `glslangValidator` 11.0.0 validation and
  the leaf vertex/fragment pair linked (`-l`).
- The clean-controlled host build compiled the host smoke and
  `tests/LeafProjectionExport.java`, regenerated the leaf projection PGMs and
  PNGs, and compiled all Android source files (36 classes) against
  `prebuilts/sdk/current/public/android.jar`; its transcript is included in the
  verification transcript.
- Host-side deterministic P4 position-density diagnostic (not a device render)
  from `tests/LeafProjectionExport.java` (8192 particles, 4 substeps, two
  workers) at sequence 300: stateHash `d9af10af19d28878`, respawnGenerationSum
  12202; at sequence 2100: stateHash `454be5f76d2985d5`, respawnGenerationSum
  89536. The regenerated PNG SHA-256 values are
  `b853e8408820dd41f361c4b308215bc2816908ab08608e1ed16e6de5688a38e7` (seq300)
  and
  `40cd579efb2d8cb0b1055578134ca74cd14245b7b62b37437384e07e6347646a` (seq2100).
- Material reference exports under `references/` are unchanged from build12
  because `ForestTextures.java` is unchanged; falling leaf cards reuse the
  deterministic foliage cutout material by selecting one of its 10x10 lattice
  cells. `references/` remains host material/diagnostic exports, not device
  screenshots.

## Actual build and static verification results (2026-12-17, build12 / forest3d-hq; supersedes build11)

High-detail forest revision (commits `ae81084` through `51281e7`, code/build
HEAD `51281e7166427f049415e98981ef64fcf8efb4f6`; the verification documentation
update is a later docs-only commit): heightfield/trunk/branch/foliage
geometry refinement plus cluster cards, deterministic procedural bark/ground/
foliage textures with manual alpha-weighted mip chains, filtered material
sampling, revised shadow bias/PCF, fast single-iteration lighting path with
PBR retained for higher iterations, and three higher-detail APP-only presets
(`app-forest-hq-750`, `app-forest-hq-800`, `app-forest-hq-875` with
`mesh_grid=32`, 32 instances, 4 branches, 512 px shadow map, 2 render passes,
1 shader iteration, 5 s warmup, 30 s measured, 1 repetition, differing only in
`render_scale_permille`). VersionCode 40 / versionName 20. No device execution
was performed.

The audit-corrected build fixes foliage mipmap RGB accumulation to be
alpha-weighted (the earlier build11 unweighted accumulation saturated mip RGB
toward white), adds mip color/extrema regression coverage, permits
zero-duration swaps and restricts ledger reconciliation to frame rows in the
render verifier, corrects the forest documentation, and adds MIT SPDX headers
to the Python tests. Build11 and its APKs/reference images are superseded by
build12.

Build command (successful, exit 0, 02:12; log
`/home/ederevx/roms/lineage-24-4-19/logs/build12.log`, sha256
`0307503a6753ad4b4771dc890093f5e6f198259cb61ba761d666f28f373ea039`):
`cd /home/ederevx/roms/lineage-24-4-19 && source build/envsetup.sh && lunch lineage_dumpling-cp2a-user && m OnePlusSfWorkload OnePlusSfWorkloadGame -j32`

Output APKs:

- normal: `/home/ederevx/roms/lineage-24-4-19/out/target/product/dumpling/system_ext/app/OnePlusSfWorkload/OnePlusSfWorkload.apk`
  - size 221476 bytes
  - SHA-256 `1c93295bcc6280c5735afe233f91f95d150c87e02513e9105ac8104498392f70`
- game: `/home/ederevx/roms/lineage-24-4-19/out/target/product/dumpling/system_ext/app/OnePlusSfWorkloadGame/OnePlusSfWorkloadGame.apk`
  - size 221476 bytes
  - SHA-256 `bef87de7800e9afb3b3293d59849ed96f01907dfeda810cacd7750de068173f9`

Verified via `aapt2 dump badging` / `dump xmltree`, `apksigner verify
--print-certs`, and Python zip inspection (transcript
`/home/ederevx/roms/lineage-24-4-19/logs/build12-verify.txt`):

- packages `org.lineageos.sfworkload` and `org.lineageos.sfworkload.game`,
  versionCode 40, versionName 20, no `uses-permission`, normal manifest has no
  `appCategory`, game manifest has `android:appCategory=0` (`CATEGORY_GAME`),
  hardware-accelerated Activity and instrumentation targets preserved.
- Both V3.0-signed APKs share certificate SHA-256
  `ae92b1f0ec7d317cf923b48c9965f0f580019e0605f55ddc65c33ac21460bf37`,
  SHA-1 `14d6d51b55b1f74a4c7aae9a654d160938d5aab1`.
- Each APK contains 4 entries; `assets/default-run.json` byte-matches the source
  asset; `classes.dex` files are byte-identical, 214056 bytes, SHA-256
  `41ba3b92007665513f85c468f3efcae57a21e1dd5f5c093923dab0ae2e72abca`.
  DEX strings contain `forest_gles3`, `ForestRenderer`,
  `glDrawElementsInstanced`, `glVertexAttribDivisor`, and `sampler2DShadow`,
  and contain neither `glReadPixels` nor `glFinish`.

Static and host verification (all in the build12 verify transcript):

- `python3 -I tests/static_verify.py` → `OK: 32 presets, render schema, AGSL,
  engine, forest, worker ownership, allowlists` (source and module copy).
- `python3 -I tests/verify_forest_render.py --self-test` → `OK: forest render
  verifier self-test (positives and negatives)`, including equal-timestamp swap
  success and frame-only ledger reconciliation.
- `tests/ForestMeshSmoke.java` → `OK: forest mesh/shader/texture smoke (60
  meshes, 4 tree counts, 12 shader sources, 3 material textures)`, including
  independent mip1 alpha-weighted RGB reconstruction (one-byte tolerance),
  zero-alpha fallback and base-channel extrema checks across every mip.
- All 12 GLSL ES 3.00 sources passed `glslangValidator` 11.0.0 validation.
- Full host `javac` against `prebuilts/sdk/current/public/android.jar` compiled
  all source files (35 classes) with no errors.
- HQ geometry at `mesh_grid=32`, 4 branches, seed 1: terrain 1089 vertices /
  6144 indices (2048 triangles), wood 289 vertices / 1320 indices (440
  triangles), foliage 330 vertices / 1050 indices (350 triangles), total 2838
  triangles. Determinism, seam, winding, card-attachment, spacing and
  heightAt checks passed for 60 mesh configurations.
- Deterministic material textures: bark 128x256 with 9 levels, ground 256x256
  with 9 levels, foliage 128x128 with 8 levels and periodic 10x10 leaf lattice.
  Foliage cutout coverage (`alpha >= 0.48`) is 0.5841 at base, 0.5833 at mip1,
  0.5879 at mip2, 0.5781 at mip3 and 0.5313 at 8x8 mip4 (within the ±0.08
  mip coverage bound). Foliage alpha-weighted mean RGB is (26.5, 55.6, 12.9) at
  base, (25.9, 55.1, 12.6) at mip1 and (25.1, 54.4, 12.2) at mip2, with 0 white
  pixels at each level (the corrected filtering removes the earlier saturation).
- Host reference texture contact sheets (bark/ground/foliage mip strips,
  explicitly deterministic procedural material output, **not** device or GPU
  screenshots) are at
  `/home/ederevx/.tmp/adpf-workload-20261216/forest-hq-verify/references/`
  (`texture-contact-sheet.png`, 303542 bytes, plus individual strips:
  bark 64786, ground 175756, foliage 59520 bytes), regenerated from build12.
- Matched-view visual comparison status: no baseline or revised device captures
  were available, and the build host has Mesa EGL/GLES libraries but no
  faithful headless harness for the Android renderer, so a matched-device
  screenshot comparison was not performed. Geometry/texture/shader checks and
  the reference contact sheets above are the host-side substitutes; on-device
  capture remains required for visual comparison.
- Full host/static results do not establish on-device rendering correctness or
  performance.

## Actual build and static verification results (2026-12-17, build10 / forest3d-revise-20261217-1)

Added the `forest_gles3` payload for `app`/`game` with bounded
`forest_branch_count` (2..8, default 4) and `forest_shadow_map_px` (256..2048
power of two, default 1024), four presets (`app/game-forest-medium/heavy`),
versionCode 39 / versionName 19, forest campaign summary keys, exact forest
draw/instance validation, and static/geometry/shader checks. No device
execution was performed.

Build command (successful, exit 0; log `/home/ederevx/roms/lineage-24-4-19/logs/build10.log`,
sha256 `c1abdf58133f8b1997501a1032159817e55597056946d2d04a7ca7421b0195ec`):
`cd /home/ederevx/roms/lineage-24-4-19 && source build/envsetup.sh && lunch lineage_dumpling-cp2a-user && m OnePlusSfWorkload OnePlusSfWorkloadGame -j32`

Output APKs:

- normal: `/home/ederevx/roms/lineage-24-4-19/out/target/product/dumpling/system_ext/app/OnePlusSfWorkload/OnePlusSfWorkload.apk`
  - size 209188 bytes
  - SHA-256 `bf56c1b04ac13a69004236564f521e6bffcd5a1b459e58923735758e553abfad`
- game: `/home/ederevx/roms/lineage-24-4-19/out/target/product/dumpling/system_ext/app/OnePlusSfWorkloadGame/OnePlusSfWorkloadGame.apk`
  - size 209188 bytes
  - SHA-256 `6d9e2b209838da33415189d4e3f1bc76d0ad25bc027e99af34bbad046ab9ca28`

Verified via `aapt2 dump badging` / `dump xmltree`, `apksigner verify --print-certs`,
and Python zip inspection (transcript `/home/ederevx/roms/lineage-24-4-19/logs/build10-verify.txt`):

- packages `org.lineageos.sfworkload` and `org.lineageos.sfworkload.game`,
  versionCode 39, versionName 19, no `uses-permission`, game
  `android:appCategory=0` (`CATEGORY_GAME`), hardware accelerated Activity
  and instrumentation targets preserved.
- Both V3.0-signed APKs share certificate SHA-256
  `ae92b1f0ec7d317cf923b48c9965f0f580019e0605f55ddc65c33ac21460bf37`.
- Both packaged `assets/default-run.json` files byte-match the source asset.
- Both `classes.dex` files are byte-identical, SHA-256
  `ad8fe7cc2f69b63c3896972de85f3205c3f26e83d7298c1a04f74f60527dec33`; DEX
  strings contain `forest_gles3`, `ForestRenderer`, `glDrawElementsInstanced`,
  `glVertexAttribDivisor`, and `sampler2DShadow`, and contain neither
  `glReadPixels` nor `glFinish`.

Static and host verification:

- `python3 -I tests/static_verify.py` → `OK: 29 presets, render schema, AGSL,
  engine, forest, worker ownership, allowlists` (source and module copy).
- `tests/ForestMeshSmoke.java` → `OK: forest mesh/shader smoke (48 meshes, 4
  tree counts, 12 shader sources)`.
- All 12 GLSL ES 3.00 sources passed `glslangValidator` 11.0.0 validation
  (prebuilt at `prebuilts/android-emulator/linux-x86_64/lib64/vulkan/glslangValidator`,
  copied to `/tmp/forest-smoke/glslangValidator` and made executable).
- Full host `javac` against `prebuilts/sdk/current/public/android.jar` compiled
  all source files (33 classes) with no errors.
- `adpf-workload-temp` module copy reconciled with source (`diff -qr -x .git`
  empty before build).

## Actual build and static verification results (2026-12-16, build9)

Build command (successful, exit 0; log .tmp/adpf-workload-20261216/build-logs/build9.log, sha256 36a1dea0d6957628f492d6ab0de6bd1a1b166f2968ccee7fc776080f83450f86):
`cd /home/ederevx/roms/lineage-24-4-19 && source build/envsetup.sh && lunch lineage_dumpling-cp2a-user && m OnePlusSfWorkload OnePlusSfWorkloadGame -j32`

Output APKs:

- normal: `/home/ederevx/roms/lineage-24-4-19/out/target/product/dumpling/system_ext/app/OnePlusSfWorkload/OnePlusSfWorkload.apk`
  - size 139556 bytes
  - SHA-256 `02e73e4c4927d64a9865810bc7a1a1f83d1487c43902a482247e11de4d6962ab`
- game: `/home/ederevx/roms/lineage-24-4-19/out/target/product/dumpling/system_ext/app/OnePlusSfWorkloadGame/OnePlusSfWorkloadGame.apk`
  - size 139556 bytes
  - SHA-256 `1ccb480be14400fd8bce46bae2135c9da67cb3b397db55e5cebdcb9a0ac7988d`

`aapt2 dump badging` / `xmltree` verified:

- normal package `org.lineageos.sfworkload`, versionCode 37, versionName 17,
  minSdk 37, targetSdk 37, no `uses-permission`, application category
  undefined (no `appCategory`), `hardwareAccelerated=true`, Activity
  `.WorkloadActivity` exported false, instrumentation `.WorkloadInstrumentation`
  targeting `org.lineageos.sfworkload`.
- game package `org.lineageos.sfworkload.game`, same version/SDK, no
  `uses-permission`, `android:appCategory=0` (`ApplicationInfo.CATEGORY_GAME`
  is 0 in this tree; `attrs_manifest.xml` enum `game=0`), Activity fully
  qualified `org.lineageos.sfworkload.WorkloadActivity` exported false,
  instrumentation `org.lineageos.sfworkload.WorkloadInstrumentation` targeting
  `org.lineageos.sfworkload.game`.
- Both APKs contain `classes.dex`, `resources.arsc`, `AndroidManifest.xml`, and
  `assets/default-run.json`; both default-run assets byte-match the source
  asset. Both `classes.dex` files are byte-identical (SHA-256
  `80673e46a06bab18299caee92c96fe6c830831bd4e91b7f56b297f025f791125`);
  they differ only in manifest package/category and instrumentation target.
- Both are valid V3.0-signed APKs with the same signer certificate:
  `EMAILADDRESS=evcsinsuan@gmail.com, CN=Edrick Sinsuan, OU=Edrick Sinsuan, O=Edrick Sinsuan, L=Tallahassee, ST=Florida, C=US`;
  certificate SHA-256 `ae92b1f0ec7d317cf923b48c9965f0f580019e0605f55ddc65c33ac21460bf37`,
  SHA-1 `14d6d51b55b1f74a4c7aae9a654d160938d5aab1`.

DEX strings confirm the public API classes/methods (`PerformanceHintManager`,
`createHintSession`, `getPreferredUpdateRateNanos`, `reportActualWorkDuration`),
plus `FrameMetrics`, `Window$OnFrameMetricsAvailableListener`,
`addOnFrameMetricsAvailableListener`, `View$OnDrawListener` (`setDrawListener`),
`SurfaceControl`, `Canvas`, and `Paint`. No hidden `SessionTag`, config creation
API, `setSustainedPerformanceMode`, `Runtime`/`ProcessBuilder`, `/system/bin`,
or shell/settings command strings were found in source or normal DEX.

All 15 preset JSON files passed static validation: exact key set matching
`assets/default-run.json`, schema version 1, warmup 5000 ms, duration 30000 ms,
repetitions 1, valid layer/position/color/z-order dimensions, valid alpha and
worker/burst ranges. Presets include SF 11-layer opaque, SF 12-layer alpha 0.5
overlapping, SF 16-layer alpha 0.5 higher-cost, HWUI, APP/GAME 30 s, and
APP/GAME under/near/over plus burst examples.

Still not done here: on-device install/run validation (intentionally out of
scope for this task) and verifying device vendor Power HAL behavior/category
remap with the installed APKs.

## Scope of validation performed here

This task builds **no ROM image and installs nothing on a device**. Validation
in the build host is limited to:

1. `m SfWorkload SfWorkloadGame` in the lineage-24.4.19 tree
   (compile/package/manifest/Soong validation).
2. APK metadata inspection (`aapt2 dump badging` / `aapt dump xmltree`,
   `apksigner verify --print-certs` or equivalent) for package names, version,
   SDK levels, app category, declared permissions, instrumentation
   targetPackage/class, and signing certificate.
3. DEX/source inspection: public API calls, session creation/reporting sites,
   absence of hidden tag/knob selection, no shell/`Runtime.exec` or privileged
   permissions, no `setSustainedPerformanceMode`.
4. Static validation of the schema and preset JSON files, including exact key
   sets, ranges and layer/position consistency.
5. Checking that the `config_json` override merge rejects unknown keys and
   invalid ranges before Activity launch.

Real device validation is explicitly outstanding: installing these APKs and
confirming package-category remapping, HWUI RenderThread session creation,
FrameMetrics availability, SurfaceFlinger sessions, and on-device evidence
requires a device run. This task does not claim those device results.

## Why the instrumentation wall interval is longer than 30 s measured time

The 91.12 s instrumentation interval recorded in the earlier `adpf-open`
qualification (`b01-B`) is not the measured workload interval. The instrumentation
`am instrument` process lifetime includes:

- app process creation and instrumentation startup;
- Activity launch and `waitForIdleSync()`;
- SF layer/buffer preparation (when `mode=sf`);
- configured **warmup** (`warmup_ms`), which precedes the measured window;
- the measured `duration_ms` (30 s in the qualification preset);
- drain timeout / final in-flight callback completion;
- SF detach and Activity finish/destroy wait;
- reset settle (`reset_settle_ms`);
- evidence flush and result bundle emission, including file digests.

Historical leg `b01-B` recorded a 91.12 s instrumentation interval and one
configured 30 s measurement (`leg-results.csv`: `8550.91,8642.03,91.12`;
`workload.json`: `duration_ms=30000`, `repetitions=1`). The remaining 61.12 s
cannot be attributed from the retained workload summary; the historical
qualification record explicitly notes that these intervals exceeded the frozen
75 s instrument timeout and that harness deadline enforcement was corrected
prospectively. Attribution requires the original resolved configuration, phase
timestamps and runner events. Instrumentation timing includes preparation,
warmup, measurement, drain, teardown and reporting. Each new qualification
preset requests one 5 s warmup and one 30 s measurement per invocation; if a
4-repetition campaign is intended, it is four separate instrumentation
invocations (a campaign procedure), not a single 120 s run. The ledger's own
measured interval is always reported separately and never confused with the
instrumentation wall interval.

## Mode-specific checks to perform after the APKs are available

Run these only on a test device; do not install globally on a daily driver.

```sh
# Metadata
aapt2 dump badging /home/ederevx/roms/lineage-24-4-19/out/target/product/dumpling/system_ext/app/SfWorkload/SfWorkload.apk
aapt2 dump badging /home/ederevx/roms/lineage-24-4-19/out/target/product/dumpling/system_ext/app/SfWorkloadGame/SfWorkloadGame.apk
unzip -l /home/ederevx/roms/lineage-24-4-19/out/target/product/dumpling/system_ext/app/SfWorkload/SfWorkload.apk

# Quote config_json safely across host and device shells; use unique run_id values.
config=$(jq -c . presets/sf-12-layer-alpha-0.5.json)
adb shell "am instrument -w -r -e config_json '$config' org.lineageos.sfworkload/org.lineageos.sfworkload.WorkloadInstrumentation"

config=$(jq -c . presets/hwui-30s.json)
adb shell "am instrument -w -r -e config_json '$config' org.lineageos.sfworkload/org.lineageos.sfworkload.WorkloadInstrumentation"

config=$(jq -c . presets/app-30s.json)
adb shell "am instrument -w -r -e config_json '$config' org.lineageos.sfworkload/org.lineageos.sfworkload.WorkloadInstrumentation"

config=$(jq -c . presets/game-30s.json)
adb shell "am instrument -w -r -e config_json '$config' org.lineageos.sfworkload.game/org.lineageos.sfworkload.WorkloadInstrumentation"
```

After each run, collect:

```sh
# Use the app-specific external files path returned in the instrumentation result's
# evidence keys; do not depend on run-as for a non-debuggable user-build APK.
adb shell ls -l /sdcard/Android/data/org.lineageos.sfworkload/files/sfworkload
adb shell ls -l /sdcard/Android/data/org.lineageos.sfworkload.game/files/sfworkload
# Collect live SF/session diagnostics during the workload, since teardown removes resources:
adb shell dumpsys SurfaceFlinger --list
adb shell dumpsys power | sed -n '/PerformanceHint/,/^$/p'
```

Expected evidence per repetition:

- `sfworkload-<runid>-config.txt` with hash matching `config_hash`;
- `sfworkload-<runid>-campaign.txt` listing every repetition file and digest;
- `sfworkload-<runid>-r<n>.csv` ledger callback rows for every mode; SF
  submissions/commits only in sf mode;
- `sfworkload-<runid>-r<n>-mode.csv` for hwui/app/game: `row_type=frame`
  callback rows plus `row_type=frame_metrics` rows with supported FrameMetrics
  (including `metric_vsync_id`/`metric_delivery_ns` etc.);
- `sfworkload-<runid>-r<n>-sess.csv` for app/game: one row per worker cycle
  with worker TIDs, target, preferred update rate, actual cycle duration and
  one `reportActualWorkDuration` outcome.

Explicit negative/unsupported checks:

- Running `mode=app` or `mode=hwui` with the game package must fail with
  package/category validation before launching the Activity.
- Running `mode=game` with the normal package must fail the same way.
- A non-game package must not claim a GAME remap; game mode requires the game
  package's `appCategory=game` and the OS HintManagerService category remap.
- HWUI must not contain an explicit `createHintSession` call; APP/GAME must
  create one through public `PerformanceHintManager` only.
- No root/shell permission or hidden tag injection is requested or used.

## Corrections applied after the first implementation audit

- `measured_callbacks` is now written as a Bundle **int** (not Long), so
  `producerInvalidReason()` reads a positive measured count.
- `WorkloadActivity` passes `this::disarmLiveness` into both non-SF
  `ModeRun` entry points; `ModeRun` calls it exactly once when stopping
  (including startup failure and Activity destruction) before cleanup/drain, and
  the instrumentation does not re-arm liveness after an already-complete
  startup failure. This fixes the HWUI/APP/GAME drain watchdog abort.
- `HintWorkerPool` now has one absolute cycle deadline shared by UI wait and
  worker barrier, atomic cycle state (`pending/reporting/reported/cancelled/
  failed`), cancellation checks between work units, per-worker completed-unit
  accounting, a single lock serializing report admission/report/close,
  configured startup/cleanup budgets, and explicit cleanup failure when a
  worker remains alive. Session CSV adds `cycle_start_ns`, `cycle_end_ns`,
  `report_attempted`, `report_start_ns`, `report_end_ns` (invariant actual =
  cycle_end - cycle_start).
- `ModeRun` now verifies measured frames were actually drawn (and for HWUI
  associated measured FrameMetrics exist), tracks submitted/drawn/missing/
  mismatch counts, attributes FrameMetrics by vsync ID or unique intended
  timestamp (recording `metric_association`), and uses a `LinkedHashMap` for
  deterministic frame order. Evidence capacity is `3*max_callbacks+128` with
  `max_callbacks <= 20000`.
- SF configs whose cyclic positions and buffers are visually static are
  rejected; the 11-layer alpha-0.5 preset is supplied in addition to 11-layer
  opaque, 12-layer alpha-0.5 and 16-layer alpha-0.5 higher-cost.
- RunConfig evidence filename tail accounts for `-mode.csv`/`-sess.csv`;
  strict JSON type checks are used for strings/booleans/doubles;
  `required_refresh_hz` is finite > 0; non-SF modes skip SF BufferBank
  preparation; ModeRun warmup clock/trace starts after preparation.
- Common identity/display/clock facts are added to every mode summary and
  per-repetition evidence bundles are attached to repetition summaries for
  campaign digests. `VERIFICATION.md` replaces the unverified 60 s-warmup claim
  with the actual historical-record statement.

## Illustrative evidence examples (not device measurements)

See `examples/` for clearly labelled synthetic examples of config.txt,
campaign.txt, mode.csv and sess.csv headers/rows. They are format examples only,
never measured results.

## Transfer

- Local shared: `/home/shared/roms/adpf-workload-20261216/`
- Approved OneDrive: `od:Temp/20261216/adpf-workload-20261216/`
- Bundle: `/home/ederevx/.tmp/adpf-workload-20261216.tar.gz` (SHA-256 recorded
  in the transfer directory/notification after packaging).

## Additional corrections after the second audit (build9)

- Added `last_ledger_failure_timestamps_ns` to `RESULT_TEXT_KEYS` so the
  terminal result schema accepts the new ledger summary field.
- `HintWorkerPool.runCycle` retains a completed admitted-report result on
  callback timeout and marks the deadline in evidence; admission checks the
  absolute deadline immediately before `PENDING -> REPORTING`. Lifecycle uses a
  timed `ReentrantLock` with deferred close when a report blocks past the
  cleanup budget.
- `ModeRun` pending-draw guard tests the unresolved pending row; only
  `onDrawComplete()` sets rendered sequence/checksum. Session rows are emitted
  once for completed and failed/excepted cycles. Stop wall/elapsed clocks are
  captured at stop; publication has separate clocks.
- `VsyncLoop` uses a continuous scene index (initial scene frame 0, first
  callback uses 1) while ledger `frame_index` still resets at measured
  boundary; join by `sequence`/`phase`.
- Initial-callback liveness uses watchdog arm time and reports `no first vsync
  callback` distinctly.
- Common thread-identity augmentation preserves the rich `tid:comm` snapshot
  and records publish-time snapshot; illustrative CSVs regenerated with exact
  42/23-column counts validated by Python csv reader.

## Corrections after the third audit (build9)

- `HintWorkerPool.runCycle` now splits `ExecutionException` from grace-timeout:
  execution failures rethrow preserving their cause; a grace timeout returns an
  unresolved `CycleResult` snapshot instead of throwing. The snapshot reports
  `reportAttempted` from the cycle state, worker TIDs/checksums/timestamps,
  cycle start/end and an explicit `report outcome unresolved after callback
  deadline` error, so the row no longer records an attempted report as never
  attempted.
- `ModeRun` counts attempted, successful, failed, unresolved and unattempted
  session reports separately (`session_report_attempted`, `_unresolved`,
  `_unattempted`).
- Deferred native `close()` failures append to `closeError` instead of being
  discarded when deferral was already recorded.
- `VsyncLoop` summary now carries explicit `start_ns`, `warmup_end_ns`,
  `measure_start_ns`, `stop_ns` and `publish_ns` phase boundaries.
- Shared and OneDrive delivery archives are rebuilt from the same canonical
  staging tree so the stale documentation copy no longer differs.

## Corrections after the fourth audit (build9)

- `Cycle` records the attempted-report observation atomically per field:
  `reportAttempted`, `reportSequence`, `reportStartNs`, `reportOk`,
  `reportError`, `reportEndNs` are written immediately before/after the API
  call; timeout snapshots copy them and set `reportUnresolved` from
  `reportAttempted && reportEndNs < 0`. Admission without invocation stays
  `reportAttempted=false`.
- `ModeRun` uses the explicit `reportUnresolved` flag: invariants are
  `attempted = successes + failures + unresolved` and
  `cycles = attempted + unattempted`; exception-generated rows apply the same
  accounting. `submissionNs` is assigned only on successful invalidation.
- `closed` and `sessionClosed` are volatile, fixing visibility between
  `close()` under `stateLock` and the coordinator under `sessionLock`.
- Verification metadata states the exact APK size (139556 bytes) and the
  external manifest records APK and archive digests separately.

## Corrections after the fifth audit (build9)

- `Cycle` publishes one immutable `ReportObservation` through a single volatile
  reference before and after `reportActualWorkDuration`; timeout snapshot reads
  that reference once and derives attempted/sequence/start/end/ok/error/
  unresolved consistently from it.
- `ModeFrame` carries `reportUnresolved`; one `recordSessionRow` helper is the
  sole emission and accounting path (called once in `finally` for non-HWUI),
  guaranteeing cycles == session CSV rows and attempted == successes+failures+unresolved.
