# Filament character presentation — Stage 2

Status: production integration, enabled by default. No final character art, no complete humanoid
framework, no change to workout/session/program logic.

Baseline: `main` at `566865e` (the base of PR #384, whose head `fd549bd` carried the Stage-1 spike).

---

## 1. What was promoted, and what was not

The Stage-1 spike lived in a second application module (`spike-humanoid`) that compiled the engine
by pointing `sourceSets` at `app/src/main/java/.../animation` and `.../poses`. That module is not
part of this branch; its runtime code was promoted into `:app` instead, so the repository has one
application module, one Filament dependency and one copy of every engine source.

| Stage-1 spike | Stage 2 |
| --- | --- |
| `spike-humanoid` app module, `com.monkfitness.spike` | `:app`, package `com.monkfitness.app.character` |
| engine sources re-compiled via `srcDir` | engine consumed as ordinary `:app` sources |
| `HumanoidScene` (one screen, no ownership rules) | `CharacterSession` + `ActiveCharacter` slot |
| `MonkMotionDriver` (its own clock) | the 2D `AnimationController` and pose builders (one clock) |
| no backend choice | `BackendRequest` + real attempt/fallback + diagnostics screen |
| asset `humanoid_spike.glb` | `app/src/main/assets/characters/humanoid_v1.glb` |
| generator in the spike module | `scripts/character/generate_humanoid_v1.py` |

Nothing under `animation/`, `poses/`, `domain/`, `data/`, `viewmodel/` or the existing 2D
`SkeletonRenderer` changed. The character package is the only new consumer of Filament.

Four spike shortcuts did not survive promotion:

- `MonkMotionDriver` had its own clock and its own loop-mode interpretation; the presenter reads the
  app's `AnimationController` instead, so the character cannot drift from the 2D demo.
- `HumanoidScene` excluded the ground mesh by name; the presenter reads the glTF node's `skin`
  reference (`GltfRig.skinnedNodes`) and never depends on an authored name.
- Unit scale was calibrated from the displayed exercise's first frame; it now comes from a standing
  reference frame, so a plank is not scaled up like a squat.
- The spike printed capability flags; the presenter attempts the backend it was asked for, records
  the failure, falls back, and reports `Engine.getBackend()`.

## 2. Integration seam

```
PoseBuilder.build(PoseContext)                  unchanged
  → SkeletonPipeline.produceFrame(...)          unchanged (solver → finalizer)
    → SkeletonPose                              unchanged, reused carrier
        ├── SkeletonRenderer (2D)               unchanged, still the default and the fallback
        └── CharacterStage → CharacterSession    new
              → PoseRetargeter → bone matrices → RenderableManager.setBonesAsMatrices
```

`ExerciseVisualContent` in `ui/components/CommonComponents.kt` stays the application-level seam. It
gains one parameter, `liveCharacter`, which defaults to `false`; `ExerciseHeroMedia` forwards it.
Only two call sites pass `true`: the exercise detail hero and the expanded session demo. Exercise
lists, thumbnails and the inline session preview keep the 2D renderer. The validation pose viewer
draws the same stage directly, from a `PoseConfig` it builds itself — its poses are not in
`PoseRegistry`, and its builder ignores progress, so the figure stays the frozen stance the 2D viewer
showed. It passes `controls = false`: the strip is the workout viewport's, and a 320 dp diagnostic
surface has no room for it.

The character consumes `SkeletonPose` before any 2D projection: there is no `ProjectedSkeleton`,
`CameraFraming`, `ScreenSpaceCompensation` or `SkeletonStyle` on this path. The pose is produced by
the same `rememberAnimationController` and pose builder the 2D renderer reads, so the two
presentations cannot drift apart and the 3D path owns no clock of its own.

## 3. Feature flag

`BuildConfig.FILAMENT_CHARACTER_ENABLED` is a Boolean build-config field, `true` in the checked-in
configuration (`gradle.properties` sets `monk.filamentCharacter=true`), so a plain `assembleDebug`
and every CI APK ship the character. The opt-out builds the 2D renderer, which is the legacy control
run:

```bash
./gradlew :app:assembleDebug -Pmonk.filamentCharacter=false
```

The flag gates only the presentation choice. With it off, `ExerciseVisualContent` takes the original
branch and no Filament class is loaded, no engine is created and no asset is read.

Shipping the native libraries and the 2.0 MB test asset in `:app` does change APK size (see §9);
splitting them into a dynamic feature or product flavor is a later, separate change.

## 4. Ownership and lifecycle

- `CharacterSession` owns every Filament object it creates: `Engine`, `Renderer`, `Scene`, `View`,
  `Camera`, `SwapChain` (through `UiHelper`), `AssetLoader`, the asset and the lights. The **engine,
  renderer, scene, view, camera and swap chain are built once and lived for the viewport's whole
  life**; `destroy()` is idempotent and is the only teardown path.
- **The body is swappable; the session is not.** `Male`/`Female`, another exercise, a camera preset,
  a morphology weight and the highlight plan all arrive through `StageCommandQueue` — a thread-safe,
  latest-wins hand-off that the frame loop drains in one atomic step at the top of `doFrame()`, before
  `renderer.beginFrame()`. The previous design keyed the session on `(preset, exerciseId)`, so each
  switch built a second `Engine` and destroyed the outgoing one while the incoming one bound its first
  swap chain; the Adreno 735 reported that as a native crash on the second toggle.
- **A body is built once and kept.** Every preset a viewport has drawn stays loaded for the session's
  life. A `Male`/`Female` toggle takes the outgoing body's entities out of the scene and puts the
  incoming body's in — `Scene.addEntities`/`removeEntities` for the glTF, plus each stage's own
  `attach`/`detach` for the wardrobe, the tube layer and the muscle partitions — so a swap reads no
  asset, rebuilds no provider and frees nothing. The material provider, the room's geometry and the
  lights are the session's, not a body's. A body is freed only by `destroy()`, which is what removes
  the repeated-toggle crash in `SkinMaterialSurface.destroy`: that instance was being freed while its
  provider had already gone with the previous swap.
- **A rig is a generation.** `RigGenerations` issues an id per loaded body and refuses to retire an id
  that was never issued or was already retired; several ids are live at once now, which is the point.
  `RigBody.release()` frees in one order: leave the scene, the stages that own instances, the asset,
  then the loader — and the provider last, from the session, because the room holds instances of it too.
- **Nothing mutates Filament from a callback.** `LaunchedEffect`s, chips and lifecycle observers only
  publish requests; the frame thread applies them. A steady frame writes nothing.
- `ActiveCharacter` / `CharacterSlot` is a process-wide single-owner guard. A second view that asks
  for the character is refused and renders 2D; releasing is identity-checked, so a disposed view
  cannot release a slot another view now holds.
- The frame loop is a `Choreographer` callback started on `ON_RESUME` and stopped on
  `ON_PAUSE`/`ON_STOP`. Both a pause and `UiHelper.onDetachedFromSurface` stop the callback, mark the
  surface not-ready, clear the field (**before** the destroy, so the field never names a freed handle),
  `flushAndWait()` and only then destroy the chain. The frame itself re-reads the chain immediately
  before `renderer.beginFrame`: the work between the top of the frame and that call takes milliseconds,
  and a surface torn down in that window used to reach `beginFrame` with a freed `SwapChain`.
- Engine and asset are created once per viewport, destroyed in `onDispose`. Activity recreation
  (rotation, backend change, the diagnostics "Recreate activity" button) is therefore a full engine
  shutdown and recreation, which is one of the validation cases.
- Engine creation is synchronous on the main thread for this stage. That costs a frame or two on a
  cold screen entry; moving it to a worker with a 2D placeholder is a later change, not a bug.
- **Fullscreen moves the stage, it does not build one.** The exercise screen keeps `isFullscreen` in
  `rememberSaveable` and passes the stage through one `movableContentOf` slot, composed by exactly one
  layout at a time (`HeroFullscreen.layoutOf`). The viewport's camera, rep and engine survive the move;
  the `TextureView` re-attaches, so `UiHelper` re-acquires a chain from the same session.

## 5. Backend selection

`BackendRequest` has three values, used by the diagnostics screen and by tests:

| Request | Attempts, in order |
| --- | --- |
| `AUTO` (production) | `DEFAULT` (Filament chooses) |
| `VULKAN` | `VULKAN`, then `OPENGL` |
| `OPENGL` | `OPENGL`, then `DEFAULT` |

Rules:

- Capability probes (`FEATURE_VULKAN_HARDWARE_VERSION`, `FEATURE_VULKAN_HARDWARE_LEVEL` on API 29+,
  `reqGlEsVersion`) are reported, never trusted to decide. An API level does not prove a Vulkan
  driver works.
- An explicit Vulkan request is always attempted. A thrown initialisation (missing JNI, rejected
  driver) is recorded verbatim and the next attempt runs; that is the GLES fallback.
- The backend reported as active is `Engine.getBackend()` — Filament's own answer for the engine it
  built — not the request. A device that advertises Vulkan but falls back will show the fallback.
- Vulkan is never mandatory. `AUTO` is the production default.

`CharacterBackendTest` proves the attempt order, the fallback, and that only a real Vulkan engine is
reported as Vulkan; a physical device is still required to know what a given driver does.

## 5.1 What the engine is drawing through

`DriverRuntime` records one reading, after `Engine.create`, and every telemetry line after it carries
the result:

```
driver=system backend=vulkan gpu=Adreno_(TM)_735 vk_api=1.3.0 vk_level=1
```

- `backend=` is `Engine.getBackend()` — what answered, not what was asked for.
- `gpu=` is the GL renderer string, read from a 1×1 EGL context. It names the GPU rather than the
  Vulkan driver build, because `VkPhysicalDeviceDriverProperties` has no Java binding and this build
  ships no native code.
- `vk_api=` / `vk_level=` are the platform's advertised Vulkan version and hardware level
  (`GraphicsProbe`), and they are reported, never used to decide a backend.
- The reading is process-wide: a second session on the same engine cannot disagree with the first.

There is deliberately no driver *selection*. Mesa Turnip was integrated through libadrenotools and
measured; the engine never took it, because it resolves `libvulkan.so` by name while the hook owns
`android_dlopen_ext`, and the platform owns that public library name. `docs/qa/turnip-driver-benchmark.md`
records the evidence, the size cost and what a real A/B would need. The integration was removed rather
than shipped: 17.6 MB of blob bought nothing the engine would draw with.

`RoomProbe` is the surviving diagnostic from that work: the generated location parts stay out of the
scene (`DRAWS_ROOM = false`) unless a device run switches them on, so the question "does this build
survive a static renderable beside the skinned body" is one `am start` away — and it is how the
2,900-frame no-fault reading in that report was taken.

## 6. Morphology and body presets

Two things move the body, and they are deliberately different mechanisms.

**A preset is an asset pair.** `CharacterPreset` (`character/CharacterPreset.kt`) names a body and
its two muscle GLBs:

| Preset | Body | Superficial / deep muscle layers | Appearance (eyes, hair, cloth) |
| --- | --- | --- | --- |
| `male_athletic` (default) | `characters/humanoid_athletic.glb` | `muscles_sup.glb` / `muscles_deep.glb` | `appearance_athletic.glb` |
| `female_athletic` | `characters/humanoid_female_athletic.glb` | `muscles_sup_female.glb` / `muscles_deep_female.glb` | `appearance_female_athletic.glb` |

The two bodies are calibrated, not two radii of one mannequin: MPFB's `gender` macro is `1.0` for the
male preset and `0.0` for the female one — the presets used to carry it inverted, so the asset named
`humanoid_athletic` was a female body and `humanoid_female_athletic` a male one. Muscle is `0.80`/`0.65`
and weight `0.45` on both; measurement targets on top of the macro blend give the male broader
shoulders, a narrower pelvis, a tighter waist and flatter pectorals, and the female a narrower ribcage,
a defined waist, a bust and a wider pelvis. Measured on the shipped GLBs over torso vertices only:

| Body | Shoulder width | Chest depth | Hip width | Waist ÷ hip |
| --- | --- | --- | --- | --- |
| `humanoid_athletic` (male) | 0.308 m | 0.229 m | 0.297 m | 0.980 |
| `humanoid_female_athletic` | 0.262 m | 0.206 m | 0.346 m | 0.901 |

Both bodies ride the **same 34-joint skeleton**, with the same joint order, rest translations, parent
chain and inverse binds as `humanoid_v2.glb`, so a preset switch changes no bone, no retarget and no
pose: it is a load of a different asset, and `CharacterStage` keys the session on it so the switch
rebuilds rather than mutating a live rig. `PresetRigTest` measures that identity per preset against
the baseline, and `HelperBindTest` runs every geometry gate over **all four** muscle assets (two
presets × two layers) — a gate that read only the pair the runtime happens to load first would leave
the other preset's enclosure unmeasured.

**Morphology is a weight vector, never a rebuild.** `Morphology(muscleMass, bodyFat, build)` is three
`0..1` fractions of the skin's own authored morph amplitudes, written by slot into the asset's five
targets (`ShoulderWidth`, `ChestVolume`, `WaistWidth`, `LimbThickness`, `HeadScale`) and applied with
`RenderableManager.setMorphWeights` to each skinned renderable. The renderable's target count is read
from gltfio, so a shorter asset takes the prefix and cannot be overrun. It never rebuilds the engine,
never touches bone matrices and never changes the rig: a 100° knee is 100° on every preset.

Three consequences hold the design together, and each is gated:

- **Zero is the authored build.** Every preset's muscle pair is exported against its own body at zero
  weights, so the sculpted sections are enclosed at rest by construction, not by a runtime correction.
- **No control can shrink the body.** Every weight is `>= 0` and every authored morph delta points
  outward, so any morphology only moves the skin away from the muscle layer it encloses
  (`MorphologyTest.noControlEverShrinksTheBody`, `MorphologyTest.noSettingLeavesTheZeroToOneBand`).
  This is why "slim" is the preset's own baseline rather than a negative weight.
- **A change is one upload.** `CharacterSession.setMorphology` returns immediately when the setting is
  the one already applied, and otherwise rewrites a buffer allocated at load and re-uploads it — no
  per-frame allocation, and a steady frame writes nothing.

The debug overlay (`CharacterStage.MuscleDebugOverlay`) carries both: a preset chip per archetype,
which rebuilds the session with the new asset pair, and a `mass` / `fat` / `build` slider each, which
moves the live session's weights. Accordion-free and event-driven: no ticker polls the sliders.

Joint-level correctness is proven on the JVM (rest invariant, squat movement, joint mapping, preset
rig identity, muscle enclosure per preset). Shoulder/elbow/hip/knee *surface* deformation, penetration
under load and anatomical plausibility are **not** proven by those tests and still require the device
checklist in `docs/CHARACTER_DEVICE_VALIDATION.md`.

## 7. Thumbnails

Implemented now: lists and thumbnails keep the existing 2D renderer. No Filament engine, asset or
bitmap is created for a row.

Proposed for the next stage (`CharacterThumbnails` carries the key and budget):

- One process-wide, non-animated engine renders a single frame per key offscreen
  (`Engine.createSwapChain(w, h, SwapChainFlags.CONFIG_READABLE)` + `Renderer.readPixels`) on a
  worker thread, once, then the bitmap goes into an LRU cache.
- Key: `characterId`, `morphology`, `animationId`, `qualityTier`, quantised `poseProgress`, and
  `assetVersion`. Changing any of them is a miss; bumping `ASSET_VERSION` invalidates the set.
- Budget: 192 px RGBA (147 KB) × 24 entries ≈ 3.5 MB, under a 4 MB cap.
- Any failure falls back to the 2D thumbnail. No per-row engine, no animated thumbnails, no
  multi-character scheduler.

## 8. Rig assets: `humanoid_athletic` on the `humanoid_v2` skeleton

`app/src/main/assets/characters/humanoid_v2.glb` is the first rig **generated from
`SkeletonDefinition`** rather than authored by hand. `scripts/character/generate_humanoid_v2.py`
derives the X1 canonical A-pose from one `DEFINITION` block, writes every joint in metres at
`position / s`, and computes each inverse bind from the same positions in the same pass, so a bind
cannot drift from a pivot.

| Property | Value |
| --- | --- |
| Skin joints | 34 = 23 mapped + 11 visual-only (crown, ten single-segment fingers) |
| Rest rotations | identity on all 34, so `B⁻¹ · I · B = I`; TRS nodes only, no raw `matrix` |
| Bind frame | X1 A-pose: arms down, limbs straightened — not a T-pose, not an engine pose |
| Scale | `s = restPelvisHeight / 0.95 m` = 247.3684 u/m (one unit is 4.043 mm) |
| Triangles / morphs | 31,872 character triangles; five targets in v1's names and order |
| Girdle | `Shoulder`/`Scapula` are coincident with `Chest`; both are skin joints with inverse binds and **no** zero-length segment |
| Torso clearance | 17.96 mm between the chest surface and each upper arm at bind |

`X1Bind` (`character/X1Bind.kt`) is the single Kotlin source of that frame: the generator's
`DEFINITION`, the anatomy tests' fixture and `RigLandmarkAlignmentTest` all read it, and
`GeneratorDefinitionAgreementTest` fails if the Python constants drift from `HumanSkeletonDefinition`.
`RigAssetValidator.audit(rig)` is a pure-JVM audit of the parsed GLB — required mapped bones, duplicate
names, TRS-only nodes, `IBM · rest_world ≈ I` over all 34 joints, finite inverse binds, at most four
skin influences, one skinned renderable, the 30k–40k triangle budget — and reports the 11 visual-only
joints without failing on them. CI regenerates the asset in memory and requires a byte-identical
`sha256` (`generate_humanoid_v2.py --check`), so a hand-edited GLB fails the build.

`humanoid_v2.glb` is the baseline: `RigAssetContractTest`, the retarget fixtures and
`HelperBindTest` read it, and every preset's skin is checked against it. `humanoid_athletic.glb` is
the default preset's body (`CharacterPreset.DEFAULT`), and it is a **reskin, not a second rig**.

`scripts/character/generate_humanoid_athletic.py` imports the v2 generator's joint tables and, before
it writes anything, asserts against the shipped `humanoid_v2.glb` that the 34 node names, their
order, every rest translation, the parent chain, the skin's joint list and all 34 inverse binds are
identical. Only the tube radii differ: a deeper chest, a narrower waist, heavier deltoid, arm, thigh
and calf masses — 31,872 triangles, the same five morph targets, 16,875 of 17,300 vertices moved
(mean 5.4 mm, max 24.0 mm). The script also measures all 288 atlas helper centre lines from
`anatomy/helpers_v1.json` against the body's own elliptical tubes and refuses a silhouette that lets
a muscle within 15 % of the skin; the worst station (rectus femoris, 0.3 m down the thigh) sits at
29 % clear. The torso/arm clearance stays 11.96 mm and CI can pin the asset with `--check`.

`scripts/character/generate_humanoid_female_athletic.py` writes the female skin the same way and is
gated harder, because it is the asset most likely to be re-authored by hand: it asserts the 34 node
names, order, rest translations, parent chain, skin joint list and inverse binds against **both**
`humanoid_v2.glb` and `humanoid_athletic.glb`, and it asserts that its index buffer is byte-identical
to the athletic mesh's — the female body is the athletic topology re-radiused, so the two presets share
every vertex index and every joint weight and differ only in `POSITION` (16,875 of 17,300 vertices
moved; mean 4.2 mm, max 19.4 mm). The silhouette is measured against the athletic asset rather than
asserted absolutely, because a linear tube cannot be concave: the female torso is wider at the hip
(99 mm vs 89 mm half-width), narrower at the waist (94 vs 99) and narrower at the chest (86 vs 104),
and the worst atlas station still sits at 77 % of its own skin. Triangle and morph-target counts are
the athletic asset's own, and CI pins the file with `--check`.

## 8.1 The X-ray skin pass

The body ships opaque and stays that way whenever no muscle layer draws: `MuscleSelection.skinMode()`
is `XRAY` when either `SUPERFICIAL` or `DEEP` is shown under either view (meshes or the diagnostic
tubes), and `OPAQUE` otherwise. The asset's own material instance is never modified — X-ray is a
second instance built once at load from the same ubershader permutation with `alphaMode = BLEND`
(`SkinMaterialSurface`), swapped onto the body's primitive for as long as a layer is visible.

The translucent instance culls back faces and writes no depth, so the opaque muscle renderables
inside the silhouette are already resolved in the frame buffer when the skin blends over them: there
is no depth sort against the partitions to get wrong, and the highlight tint stays legible. Alpha is
0.30 with a higher roughness than the opaque skin, so the grazing angle carries the outline. The
permitted attribute set of the blend permutation is compared with the body's own instance before it
is adopted — a mismatch refuses X-ray and leaves the body opaque rather than drawing garbage.

`SkinSurfaceSwitch` applies a mode only when it changes. The render loop asks for the mode every
frame and the steady frame therefore performs no material write: a toggle costs one transition, and
the 120 frames after it cost none (`SkinSurfaceTest`). `destroy` restores the asset's instance before
the translucent one is freed.

The runtime retargets it position-driven: a bone's world rotation is the correction that turns its parent-carried
bind direction onto the published segment, with `B = Ry(+90°)` supplied once at construction from
`BoneMap.basis`. The crown and the ten finger bones are unmapped and inherit their parent's world
rotation with an identity local rotation; no twist policy is applied to them.

The root translation is `B⁻¹ · Δp / s`, never a multiply by a measured height ratio. `s` is
`X1Bind.unitsPerMetre(definition)` = **247.3684 u/m**; `CharacterCalibration` and its 0.004294 m/u
reading were removed with this cutover because they were 6.2 % above the scale the rig was generated at.

## 8.2 The sculpted muscle layer

The 66 sections are no longer tubes of a constant radius. `MuscleMeshBuild` (in `character/`, so the
export and the check that guards it are one body of code) sweeps each head's solved rest path with
17 rings of 12 vertices, and shapes all three of them from what the atlas already authors:

| Authored input | What it sculpts |
| --- | --- |
| `radiusKnots` | the radius profile, eased with a cosine between knots rather than drawn straight, so the belly leaves each knot without a crease |
| `widthMetres` / `thicknessMetres` | the cross-section's two semi-axes: the ring is an ellipse, and which axis carries the minor one is measured per ring as the direction with less room to the skin |
| `tendon.originFraction` / `insertionFraction` | where the belly ends: the tendon taper, the pale vertex colour, and the triangle range drawn under the glossier material |

Alternating ring vertices are pulled in by 5 % of the ring's major semi-axis, scaled by how full the
belly is at that station, which carves the longitudinal fibre grooves that make the contour read under
a moving light. Normals are the sculpted surface's own — the cross product of the along-path and
around-ring differences, flipped to point away from the ring's centre — and the tangent frame is the
path direction made perpendicular to it, so the lit material gets an orthonormal TANGENT frame rather
than a radial guess.

The budget moves with the resolution: 10,608 vertices and 21,216 triangles superficial (was 5,512 and
10,816), 4,080 and 8,160 deep (was 2,120 and 4,160), and 1.12 MB + 0.44 MB of asset against 0.58 MB +
0.23 MB. A section still cannot be wider than the bend it is swept round: a ring's major radius is
capped at `0.9 · (s / 2) / tan(θ / 2)` for the turn `θ` between its neighbours `s` apart, which is what
keeps gluteus maximus's 125° hairpin to 19 folded triangles of 1.7e-5 m² instead of folding through
itself.

**Every ring vertex is then held short of the skin.** A ring vertex is clamped along its own ray from
the ring's centre line to the body's surface, and the ring's radii are capped per axis first, so a
muscle that runs against the skin flattens into the room it has instead of pinching. `MuscleSkinSurface`
answers "how far does the body still extend in this direction": the body is a stack of overlapping
tube shells, so a ray from inside crosses an interior wall before the skin, and the bound is the far
side of the first run of crossings (surfaces closer together than the parts overlap are one wall).
Winding and watertightness never enter, which is what makes it usable on a body assembled from parts.

Before this change the sections were tubes swept at the authored width and nothing held them inside the
body: measured with the same rule, 236 of 5,408 superficial ring vertices stood beyond the skin, the
worst by 20.4 mm (and 66 of 2,080 deep, worst 11.4 mm). Every exported section now stands inside it —
`HelperBindTest.everyMuscleVertexStaysShortOfTheSkin` re-derives the measurement from the GLB and the
athletic skin and reports a worst breach of 0.00 mm, with 18 of 10,608 superficial and 8 of 4,080 deep
vertices sitting at the 0.6 mm floor the export collapses a ring to where a path grazes the skin and no
finite section fits. It also prints the rings that look out through a gap between two body parts
(41 of 884 superficial, 16 of 340 deep), where no skin stands in the way and the gate can say nothing.

### 8.2.1 Two materials, two primitives, one renderable

A section's belly and its tendon ends are the same vertices under two index ranges, so each partition
still draws **one** skinned renderable — the Adreno 735 driver boundary that killed 66 live skinned
renderables is unchanged — but that renderable carries two primitives: the belly under `Muscle`
(roughness 0.62) and the tendon ends under `Tendon` (roughness 0.28). The pale, glossier ends are what
makes the belly/tendon boundary read at arm's length, and they read through the 0.30-alpha X-ray pass
because the difference is in the surface response rather than in brightness.

`COLOR_0` carries the authored appearance per vertex: crimson in the belly (darker in a groove),
fading into pale fibre across the tendon. The selection tint is still a vertex-colour write on the two
affected sections, and `MuscleSectionColors` keeps the authored bytes so clearing the selection
restores them exactly — a mask or selection change is still the only thing that writes a stream, so a
steady frame uploads nothing.

### 8.2.2 The asset is checked, not assumed

`MuscleMeshExport --check` (Gradle: `:tools:anatomy-export:checkMuscles`) rebuilds every preset's
two layers in memory and compares them with the files on disk — four assets, each built against its
own preset's body, so the file and the skin it was clamped to cannot drift apart.
`MuscleMeshReproductionTest` does the same inside `:app:testDebugUnitTest`, so CI fails on a stale
asset without a second toolchain, and a change to the atlas, the radius model or a preset's skin clamp
that is not re-exported fails on the commit that made it.

### 8.2.3 Why this layer, and not Z-Anatomy

Stage 4B was briefed to source musculoskeletal meshes from Z-Anatomy as CC0. They are not CC0:
`Z-Anatomy/Models-of-human-anatomy` ships a `License.txt` granting **CC BY-SA 4.0**, requires
attribution to **BodyParts3D (CC BY-SA 2.1 Japan)**, and includes models under **non-commercial**
terms (the inner ear is CC BY-NC-SA 4.0, the kidney CC BY-NC 4.0); GitHub reports the repository's
licence as `NOASSERTION`. Baking skinned, colour-baked derivatives of that library into the app would
make those meshes share-alike derivatives, and the NC parts could not ship at all.

**Decision: the in-house 66-section layer is the canonical Stage 4B asset set.** It is generated from
`anatomy_v1.json` by code in this repository, carries no third-party licence, and is already the layer
the tendon gradient, the two-primitive split and the contraction channel below are authored against.
A future asset stage starts from a source with a verifiable CC0 or permissive grant, not from this one.

### 8.2.4 Pose-space contraction

Nine joint channels — elbow, shoulder, hip, knee and trunk, each with its antagonist — are read from
`BiomechanicsSolver.contractionAngles()`, which measures the **corrected** frame the skin is drawn in,
so a weight can never describe a pose the body is not in. The weight is

```
w = gain · smoothstep((angle − restDegrees) / spanDegrees)   clamped to [0, 1]
```

with `restDegrees` the bind stance's own angle: 0.0 at full extension, 1.0 at peak concentric flexion,
monotone in between, and 0 for any `NaN`/`∞` angle, which is what an unnamed bone answers. The
antagonist carries a smaller gain (0.45–0.6 of its agonist), so a bent limb reads as *bent* rather
than pumped on both sides — the co-contraction an EMG of a graded flexion shows.

A section's vertices move along their authored normals by
`w · bellyness · min(clearance, 1.5 mm)`. The 1.5 mm ceiling is the gap the export leaves between a
section and the skin it was clamped to in §8.2, so the bulge closes that gap and **cannot** cross it:
no-poke-through is a property of the arithmetic, not of the pose. `bellyness` is recovered from the
vertex's own `COLOR_0` (green 0.20 crimson → 0.80 ivory), so tendon ends never thicken against the
joint they cross and the baked gradient still reads as one belly. The consequence, stated plainly:
this is a surface detail that reads in `skin=xray`; a change to the silhouette needs a body morph
target, which is the body asset's business, not the muscle layer's.

`MuscleContractionMap` holds the muscle→channel join at the composition root, so `MuscleLayerStage`
is still handed numbers. One position upload per partition per changed frame, none on a held pose,
and clearing a weight restores the exported bytes exactly.

## 8.3 Exercise-driven highlighting and tap picking

The layers now answer two questions the reviewer used to answer by hand: which muscles does *this*
exercise train, and which muscle is under my finger.

**The join lives above the renderer.** `ui/character/ExerciseMuscleMap` holds one row per motion the
character can play — the animation id, its movers and its synergists, in the atlas' own muscle ids —
and resolves a row against the section order the frame carries. It is keyed by the motion and by
nothing else: no day, phase or schedule mode is an input, so the same exercise lights the same
sections in the 56-day program and in a generated workout. `character/` receives the result as
`MuscleHighlightPlan`, which is section indices and nothing more, so `MuscleId` and `PathStatus` do not
cross that seam and no muscle name reaches a Filament call. `CharacterStage` takes the
resolution as a caller-supplied function (`highlightFor`) rather than importing the table, which is
what keeps the arrow pointing one way.

**Two roles, two tints, one stream.** `MuscleHighlightLevel` carries the three states a section can be
in — unlit, `PRIMARY` (the amber a manual pick always used) and `SECONDARY` (a cooler tint) — and
`MuscleSectionColors` writes them into the same `COLOR` vertex stream the authored belly-to-tendon
blend lives in. A role is therefore still a tint on the two merged renderables: no third draw, no
material instance per section, and the renderable count stays 2. A role that changed rewrites that
section's slice; a plan that changed uploads each partition's colours once; a frame that changed
nothing writes nothing, which is what keeps the steady-state cost at zero.

**A mode instead of a hidden rule.** `MuscleHighlightMode` picks the source of the plan: `EXERCISE`
draws the active exercise's movers and synergists, `MANUAL` draws the one section a pick moved. The
readout carries both as chips and prints which is live, so a highlighted section is never ambiguous.
Switching to `MANUAL` does not forget the exercise's plan; switching back restores it, because the plan
and the pick are separate state.

**A tap is a ray against the pose, not against the bind pose.** `PickRay.through` turns a viewport
pixel into a ray from the framing the session already solved (eye, target, up and the lens — never a
new frame), and `MuscleSectionPicker` resolves it against the partition's own merged triangles, skinning
each vertex with `Σ wᵢ · Mᵢ · p` from the same palette the GPU is reading. Picking the bind pose instead
would answer where a section stood before the exercise moved it. The nearest hit wins across both
partitions; the mask, not the picker, decides what exists: a hidden section is a zero-weight section,
so a tap cannot see through a layer that was toggled off. The result reaches the readout as a section
index, and the layer above turns it into a muscle, a side and a role — the renderer never learns which.

Two limits are deliberate. The muscle layer is still shown through the readout's `meshes` toggle, so
automatic highlighting is visible only where the layer is; turning the layer on for every hero is a
performance decision this change does not make. And a pick skins a partition on the frame thread
(~15k vertices superficial), so it is a tap-time cost and never a per-frame one.


## 8.4 The appearance asset: eyes, hair and sportswear

One GLB per preset carries everything worn on the body — the eyes, three haircuts and the compression
set. It is cut on the preset's own skin: its `skins[0].joints` is the body's 34 joints in the body's
order with the body's inverse binds, and `AppearanceAsset` refuses an asset whose joint names differ
before a vertex reaches the GPU. Only the torso and leg joints carry weight on the garment and only
`Head` carries weight on the hair and eyes, so a haircut or a garment cannot move a bone.

| Part | Triangles | Vertices | Material | Bound to |
| --- | --- | --- | --- | --- |
| `Eyes` | 768 (736 sclera + 32 cornea) | 442 | `Eye`, `Cornea` | `Head` |
| `Hair_ShortCrop` | 576 | 325 | `Hair` | `Head` |
| `Hair_HighPonytail` | 1008 | 585 | `Hair` | `Head` |
| `Hair_BobCut` | 576 | 325 | `Hair` | `Head` |
| `Apparel_CompressionSet` | male 2,000 / female 3,000 | male 1,132 / female 1,706 | `Apparel` | `Hips`/`Spine`/`Chest`, both `Shoulder`/`Scapula`, both `UpLeg`/`Leg` |

8,398 triangles (807,792 bytes) for the male preset and 9,400 (881,136 bytes) for the female one.
`scripts/character/mpfb/generate_appearance.py` writes the geometry and `export_appearance.py` writes
the GLB; the checked-in assets are measured by `AppearanceAssetTest`, which asserts the skeleton
against the shipped body, that hair and eyes weight `Head` and nothing else, that the garment weights
no arm, finger or foot joint, that every part declares the body's five morph targets in the body's
order, and that every garment vertex stands outside the body it is drawn on.

The garment is genuine `.mhclo` cloth, not a shell cut from the body: `HumanService.add_mhclo_asset`
conforms each CC0 asset to the calibrated body, the piece is carried through the same pose change and
joint offsets the body gets, and the two pieces are merged into one mesh so the set is one renderable.
The assets and their hashes are pinned in `fetch_cc0_garments.py`. Measured clearance on the shipped
GLBs: male vertices 1.0–9.7 mm off the skin (median 3.0), female 0.1–36.5 mm (median 3.2); no garment
vertex is inside the body. Cloth *faces* are coarser than the 38,000-triangle skin, so a face that
spans the armpit or hip crease can sit behind the nearest skin triangle — 1.2 % of the male faces
(worst 8.7 mm) and 1.7 % of the female ones (worst 23.3 mm). The generator reports both numbers and
fails above 5 %; going lower needs more cloth triangles than the 3,000-triangle budget allows.

**Eyes.** The sclera is a vertex-coloured sphere pair: white sclera, a dark iris ring, a black pupil,
written into `COLOR_0` so the iris costs no texture and no second draw. The iris disc is cut out of
that range and drawn as a second primitive under `Cornea`, a clear-coat instance
(`clearCoatFactor = 1.0`, `clearCoatRoughnessFactor = 0.03`, roughness 0.06) — the glossy highlight
sits on the iris, not on the whole eyeball, and the two materials differ in surface response rather
than in colour, so the eye reads at arm's length the way the tendon ends do.

**Hair.** A style is a mesh swap inside one asset. The caps are spherical shells at `1.045 ×` the head
radius whose hairline runs higher across the brow than at the nape (the cut angle is per meridian), so
no hair crosses the face; `HIGH_PONYTAIL` adds two sweeps from the crown, bound to `Head` like the cap.
The `Hair` material is the provider's **sheen** permutation (`hasSheen`), with a sheen colour and a
sheen roughness per preset colour: blonde, brunette, black and auburn each carry their own base colour,
sheen colour and roughness, so the light catches strands instead of a painted shell. `HairColor` is a
value, and a colour change is four instance swaps' worth of nothing new — the four instances are built
at load and a style or colour change selects between them.

**The compression set.** Two CC0 garments per body: the male preset wears the shorts alone, so the
torso and its muscle layers stay bare, and the female preset wears the sports bra over the same
shorts, which leaves the midriff between them. Both are authored cloth with their own hems, fitted by
MPFB rather than cut from the body's surface, and merged into one skinned mesh — one renderable, one
matte `Apparel` material. What it is not is cloth simulation: no drape, no contact, and the
`armpit/hip` faces noted above are the price of 3,000 triangles over a 38,000-triangle body.

**Morphology is shared, not compensated.** Every part carries the body's five morph targets and the
same delta field (`morph_deltas` is a function of position), so `setMorphWeights` grows the cloth by
the same amount it grows the skin: a shoulder that moves 5.6 cm at `muscleMass = 1` takes the seam with
it, and no corrective target is needed. The garment's target deltas never have an inward component
(`AppearanceAssetTest.noMorphTargetPullsTheGarmentIntoTheBody`), and the head target moves no vertex
of the garment.

**X-ray.** `apparelDraw(set, mode)` is the rule: no set draws nothing, an opaque body wears an opaque
garment, and X-ray hides the garment entirely. The mode is an anatomy view — translucent skin, the
muscle layers and the skeleton — so cloth never stands between the eye and the layers it was opened to
inspect, and the live skinned renderable count drops by one while the mode is on. There is no blended
garment instance: the only garment material is the opaque one.

**Skin tone.** `SkinTone` is four presets plus `NATIVE`, which is the body's own authored colour and
writes nothing. A preset is an opaque instance of the body's own permutation, built on first use and
rewritten in place: colour and roughness move together, because a tone that only moved the colour
would still read as the same plastic shell — the deepest preset is also the glossiest
(roughness 0.48 against the fairest 0.62). Per-vertex micro-roughness is **not** in this stage: the
body's attribute set is frozen by the X-ray contract (`POSITION`, `NORMAL`, `TEXCOORD_0`, `JOINTS_0`,
`WEIGHTS_0`) and there is no texture pipeline in the character package, so a `COLOR_0` or a normal map
on the skin would need a body re-export and a texture loader. The variation this stage ships is at the
preset level.

### 8.4.1 The budget: one skinning buffer, six renderables, no steady frame writes

- **Renderables.** Body 1, muscle partitions 2, eyes 1, and at most one haircut and one garment — 6
  live skinned renderables at the extreme, against the 14–16 that crashed the Adreno 735 in §8.9 of
  the device log. The two haircuts and the garment that are not worn are **not in the scene**, so the
  opening look (§8.4.2) — one haircut and the garment beside the eyes and the body — costs 4 with the
  muscle layers off and reaches the same 6 with both partitions on. Dressing the default therefore
  moves no ceiling: it spends budget the idle scene was holding, not new budget.
- **Palette.** Every part reads one `SkinningBuffer` that `CharacterSession` fills once per frame with
  the matrix buffer it already computed for the body — hair and cloth are the same skin, so the
  wardrobe costs one extra upload per frame, not one per part. Nothing is re-retargeted.
- **Writes.** `AppearanceSwitch` applies an axis only when it moved, so a steady frame writes no
  material instance, no scene entity and no morph weight. `AppearanceStage` counts each of the three
  (`materialWrites`, `visibilityChanges`, `morphWrites`) and the readout prints them beside the live
  part count, so a device run can prove the steady frame instead of assuming it.
- **Morph.** Every part with targets gets one `MorphTargetBuffer` sized at load; a morphology change
  rewrites the weights once, and the same `MorphologySwitch` that guards the body guards the cloth.

**What is not proven here.** There is no GPU in the build environment, so the sheen and clear-coat
permutations and the morphing path are compiled and their assets measured, but never drawn. In particular `hasSheen`/`hasClearCoat` produce permutations whose parameter sets are
asserted at load (`hasParameter`) and whose required attributes are compared with the part's own
streams. A provider that ships no sheen lobe falls back to a plain lit hair material and a provider
without a clear coat falls back to the glossiest plain cornea — both named in the readout's `wardrobe:`
line rather than left as a silent downgrade. The device checklist in
`docs/CHARACTER_DEVICE_VALIDATION.md` carries the rows that settle it.

### 8.4.2 The opening look, and the strip that changes it

The first frame is dressed. `AppearanceDefaults.forPreset` gives a session a haircut cut for its own
body (`SHORT_CROP` on `male_athletic`, `HIGH_PONYTAIL` on `female_athletic`), `BRUNETTE`,
`COMPRESSION_SET` and the `OLIVE` tone, and the location opens on the Shaolin `terrace` (§8.5). The empty look is one
tap away — `none` and `native` are ordinary chip values, because inspecting the asset under the
wardrobe is what the chips exist for — but it is no longer what a user sees first. A bare head, no
garment and the body's own flat tone read on a phone as an untextured grey mannequin, and a figure on
the renderer's clear colour reads as having no room at all; both were the shipped start state.

**The haircut follows the body until the user picks one.** `AppearanceDefaults.afterPresetChange`
re-homes the style on a body switch and leaves the shade, garment and tone alone; a hair chip marks the
style as the user's, after which a body switch keeps it. That is a pure function, so "a chosen haircut
survives a body switch" and "a body switch keeps the user's shade and garment" are unit tests rather
than device observations.

**The controls live in the viewport, not in the debug host.** `character/CharacterControls.kt` draws a
three-row strip over the lower edge of every live 3D stage: body and room, haircut and shade, tone,
garment, and the `skin` / `muscles` X-ray switch, with the current look named in the header and a
header tap that folds the rows away. It is mounted by `CharacterStage` itself (`controls = true` by
default), so the exercise hero, the expanded demo and the diagnostics host all get it — the strip is
not behind the debug overlay's flag, which is where the previous chips lived and why a device build
showed none of them. The diagnostics host swaps the strip for its own richer panel while that panel is
open, so one of the two is always on screen. The state the strip edits is the stage's: the chips and
the overlay cannot disagree.

**One switch for the X-ray layer.** `CharacterLayerController.setMusclesVisible` turns both partitions'
sculpted meshes on (66 sections) and off again in one call, because a view that makes the body
translucent without showing its mesh draws nothing while looking broken. Under X-ray the garment leaves
the scene per §8.4's rule, so the sportswear the opening look puts on never hides the layer the mode was
turned on to inspect and the live skinned renderable count drops from six to five.


## 8.5 The training locations: generated, not shipped

A location is a `CharacterEnvironment` preset — `STUDIO`, `TRAINING_LOFT`, `OUTDOOR_TERRACE` — and it
owns no asset. `EnvironmentGeometry` generates its parts in pure Kotlin from constants and
deterministic lattice noise, and `EnvironmentStage` uploads them once at load. The APK gains **0 bytes**
of geometry and **0 textures** for all three locations together.

| Location | Parts | Vertices | Triangles | What it is |
| --- | --- | --- | --- | --- |
| `studio` | 3 | 4,176 | 2,032 | A 10 m floor disc with a radial vignette, closed by a 6 m cove cylinder and a lid |
| `loft` | 8 | 3,664 | 1,832 | 15 × 15 m tiled floor with the 3 × 2 m mat cut out of it, four walls, baseboards, ceiling, a skylight strip and two softboxes |
| `terrace` | 4 | 11,368 | 5,636 | 14 × 14 m plank deck, stone curb, a 96 × 12 noise terrain ring from 7.4 m to 34 m, and a 45 m sky sphere |

19,208 vertices and 9,500 triangles in total, against the 6,768 triangles one appearance asset ships
per preset. Every part is **rigid static geometry**: no skin, no morph target, no bone upload, so the
live skinned renderable count the Adreno 735 cares about (§8.4.1, six) is unchanged. The parts ask for
`POSITION`, `UV0`, `UV1` and `COLOR`, plus `TANGENTS` on the lit surfaces — the attribute set an unlit
or lit glTF ubershader declares — and every part's required set is compared with the set it supplies
before the renderable is built, so a permutation that wants something else is refused by name.

**A session opens on `terrace`.** `CharacterEnvironment.DEFAULT` is the Shaolin terrace: its painted
`ShaolinTerracePanorama` skybox costs no renderable (the one backdrop this driver can hold beside the
skinned body) and its generated deck, curb and hills give the first frame a place the eye can locate,
where `studio`'s seamless cove and the renderer's clear colour both read as a figure with nothing
around it. `EnvironmentSwitchTest` holds that by requiring the default to name the panorama and draw
deck, hills and sky with no ceiling, so a default that quietly became "no backdrop" fails the suite
instead of the screenshot.

**The floor is exactly `y = 0`, and it has to be.** The corpus is authored against that plane, and the
whole point of a floor in the preview is that the figure stands on it. `EnvironmentGeometryTest`
asserts the walkable part's minimum *and* maximum `y` are `0f` with zero tolerance, that the part
reaches past the figure in both horizontal axes, and that no other part has a vertex inside the volume
the body sweeps (|x| ≤ 1.0 m, |z| ≤ 1.5 m, 0.02 < y ≤ 2.4 m).

**Winding is decided by the surface, not by the caller.** `MeshBuilder.quad` computes the triangle's
geometric normal and reverses the cycle when it disagrees with the vertex normal it was given, so a
wall, a plank or a sky panel can never be emitted inside-out by listing its corners the other way
round. The test then re-derives the face normal of every triangle in all three locations and requires
it to agree with the vertex normals and the triangle to have a non-zero area — the pole rings of the
sky sphere are triangle fans for exactly that reason, because a ring of quads at a pole collapses two
corners onto the same point and emits a zero-area face no winding test can read.

**The room is sized by the camera, not by taste.** The 3D framer stands up to `5.97 m` from the
subject on a side view (`|z|`), so a 7 m wall would sit between the camera and the figure. The
interiors are `studio` 10 m radius, `loft` 7.5 m half extents and 4.5 m ceiling, `terrace` 7 m half
extents; `EnvironmentClearanceTest` walks every registered exercise at four aspects and requires the
framer's eye to stay inside every room with 0.05 m to spare.

**Haze is baked, because the shader has none.** Filament's fog is a material build flag and the gltfio
ubershader does not enable it, so `fractalNoise` heights and a haze blend into `COLOR` are what make
the terrace's hills fade into the sky's horizon. The far ring of the terrain is the environment's own
`horizonRed/Green/Blue` (within 0.07 per channel, asserted), and the sky sphere starts from the same
three numbers and fades to the preset's zenith colour, so the two cannot drift apart.

**Mood is four writes and one scene swap.** Each preset carries a key, a fill, a rim (colour, lux and
the direction the light travels) and a harmonic ambient term:

| Location | Key | Fill | Rim | Ambient |
| --- | --- | --- | --- | --- |
| `studio` | 90,000 lx neutral, from the camera side | 35,000 lx cool, right | 45,000 lx white, behind | neutral grey, 34,000 |
| `loft` | 85,000 lx warm, from the skylight | 30,000 lx cool, left | 35,000 lx warm, behind | warm dark, 26,000 |
| `terrace` | 140,000 lx low warm sun | 40,000 lx sky blue | 30,000 lx warm, behind | sky bounce, 42,000 |

Only the key casts shadows (as the single sun did before); the floor and terrace receive them, the
walls and panels do not. Moving to a location writes nine light parameters, assigns one `IndirectLight`
and one clear colour, and adds/removes one set of parts. `EnvironmentSwitch` is the guard that makes a
frame that asks for the location already drawn cost **nothing**: `environmentWrites` in the readout
counts the transitions that actually wrote, exactly as `writes` does for the wardrobe, and the unit test
applies the same environment for 120 frames and requires one write.

**What is not proven here.** There is no GPU in the build environment: the light parameters, the
`IndirectLight` assignment, the unlit glow permutation and the shadow reception are compiled and their
geometry measured, but never drawn. Whether the loft's skylight reads as a light source, whether the
character's shadow reads at 1024² over a 15 m room, and whether a low terrace sun separates skin from
background are the rows of §13 in `docs/CHARACTER_DEVICE_VALIDATION.md`.

**One measured exception to "no floor clipping".** The corpus itself drives `thoracic_rotations_reps`'
planted hand 86 mm below `y = 0` (fingertips at −0.0865 m, knuckles −0.047, palm −0.024) for part of
its cycle; the feet never go below −9.8 mm. `poses/` is frozen for this work, so the environment cannot
fix the pose. `EnvironmentClearanceTest` therefore allows a below-floor joint only when it is part of a
hand, its wrist is within 0.10 m of the plane, and it is no deeper than −0.09 m — and it fails on any
other joint, on any new exercise, and on any deeper reach. Everything else clears the floor outright.


## 9. Performance policy

Measured on device, through the diagnostics overlay: successful frames, frame count, smoothed FPS,
p95 CPU frame time (last 120 frames), and whether a surface is attached. No milliwatt or battery
criteria. 30 FPS is the floor and 60 FPS the preference, but this document claims neither: there is
no device in the build environment.

## 10. Known costs and risks

1. **APK size.** Filament JNI adds ~6.0 MB of arm64 native code and the generated GLBs 10.2 MB — three
   bodies (the two presets plus the `humanoid_v2` baseline the rig tests read), four muscle layers and
   the two appearance assets at 0.47 MB each. The three training locations add nothing: their 9,500
   triangles are generated at load (§8.5). Disabled by default but still
   packaged. A dynamic feature module or flavor split is the next packaging step; dropping the baseline
   from the packaged set would recover 2.1 MB and is safe for the runtime, which only opens
   `CharacterFeature.ASSET_PATH`.
2. **Two heroes, one slot.** The expanded session demo and the session preview are never live at
   the same time by construction (only the dialog passes `liveCharacter = true`), but a future screen
   that mounts two heroes would leave the second on 2D. That is the intended degradation.
3. **Per-frame allocation.** `PoseRetargeter` keeps its world rotation and position buffers on the
   instance; the matrix `out` buffer is caller-supplied and reused.
4. **Vulkan driver variance.** Unverified. The probe reports, the attempt decides, GLES is the
   fallback, and `AUTO` never forces Vulkan.
5. **Volume plausibility.** Interpenetration and contact with benches/bars/walls are not modelled.
   Morph targets use region masks in the test asset; real art needs corrective targets.
6. **Asset calibration.** `unitsPerMetre` is derived from `SkeletonDefinition`
   (`restPelvisHeight / 0.95`), the same registration the rig was generated at. A production rig must
   keep its bind pose equal to the engine's X1 bind; the all-bone rest invariant is the guard.
7. **Environment shadows.** The key light casts one 1024² shadow map over the whole room. On a 15 m
   loft the character's shadow is coarse; whether that reads as contact or as acne is a device check,
   and the floors are the only receivers.
8. **The corpus floor is not clean.** `thoracic_rotations_reps` plants a hand 86 mm below `y = 0`
   (§8.5). The floor plane shows it; a pose fix is out of scope here.
9. **Toolchain.** Filament 1.76+ requires `compileSdk 37`; the app is on 34 / AGP 8.5, so the
   dependency is pinned to 1.75.1. Upgrading is a separate change.

## 11. Camera framing

The 3D hero is shot by `character/ExerciseCameraFramer3D`: one camera per (exercise, viewport
aspect), derived from the exercise's whole motion cycle, never per frame.

- **What is measured.** The pose is played through a pipeline of the framer's own at 32 phases of
  the rep, both sides when the exercise is alternating; every joint is converted to asset metres
  through `X1Bind` and grown by a `0.12 m` body envelope, so a limb's surface, the crown above the
  head joint and the contact shadow under a foot are inside the measured body — not just the joint
  centres. The envelope is measured on the camera's axes, not on the corners of a world-axis box:
  an obliquely viewed box projects up to its diagonal, which sized a push-up at `14%` of the frame.
- **How the view is solved.** `yaw`/`pitch` from the pose's `PoseMetadata.camera` give the camera
  basis on the same axes the 2D renderer projects with, and the camera stands on the side the
  subject faces. The aim point is the centre of the motion's projected extents; the distance is the
  largest requirement of any sampled point divided by the lens, times `1.26`, so the body fills `79%`
  of the limiting axis and nothing touches an edge. `CameraPreset` rotates that basis by a preset
  offset (`left`/`right`/`side`/`back`, `auto` the authored shot) — a re-frame, never a scene mutation.
- **When it is derived.** Once per exercise in `CharacterSession`, and again only when the surface
  resizes (`UiHelper.onResized`), the exercise changes, or the camera preset changes. The phase is not
  an input, so the camera cannot breathe within a rep.

Measured on `pushup_standard`, `row_standard`, `birddog_reps`, `plank_standard`,
`glute_bridge_standard`, `squat_standard` and `superman_prone` at aspects `0.45`, `0.5625`, `1.0` and
`1.333`: every joint stays inside `±0.72` NDC, and every animation in the registry (`66`) inside
`±0.76`. The fixed view this replaces — eye `(0, 1.05, 3.4)`, target `(0, 1.0, 0)`, `45°` — ran
`superman_prone` `2.1%` of the frame past the bottom edge at every aspect and left `pushup_standard`
`0.31%` above it. `CharacterCompositionBaselineTest` records those numbers;
`ExerciseCameraFramingInvariantTest` holds the new contract.

Known limit: the fit contains the joints plus that envelope, not the skinned triangles. A silhouette
that leaves the `0.12 m` envelope — a wide stance on a thick thigh, a raised barbell — clips before
the measured numbers do.

## 12. Next stage (proposed)

1. Device matrix: record backend, FPS, p95 frame time, memory and defects on at least one GLES and
   one Vulkan device; then decide whether `AUTO` stays GLES-first.
2. Static thumbnails as described in §7, measured against the 2D fallback.
3. Production rig and three body families with corrected morph masks; mesh-level joint inspection.
4. Device runs for the three locations: shadow quality at 1024², the extreme camera aspect inside the
   loft's walls, and whether the loft's skylight and the terrace's low sun read as the model intends.
5. Only then: animation state (idle ↔ set ↔ rest, cross-fade), quality tiers and packaging split.
