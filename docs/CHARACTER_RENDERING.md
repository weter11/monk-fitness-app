# Filament character presentation — Stage 2

Status: production integration behind a disabled-by-default flag, plus device-validation tooling.
No final character art, no complete humanoid framework, no change to workout/session/program logic.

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
lists, thumbnails and the inline session preview keep the 2D renderer.

The character consumes `SkeletonPose` before any 2D projection: there is no `ProjectedSkeleton`,
`CameraFraming`, `ScreenSpaceCompensation` or `SkeletonStyle` on this path. The pose is produced by
the same `rememberAnimationController` and pose builder the 2D renderer reads, so the two
presentations cannot drift apart and the 3D path owns no clock of its own.

## 3. Feature flag

`BuildConfig.FILAMENT_CHARACTER_ENABLED` is a Boolean build-config field, `false` unless the build
passes the Gradle property:

```bash
./gradlew :app:assembleDebug -Pmonk.filamentCharacter=true
```

The flag gates only the presentation choice. With it off (every checked-in configuration and CI),
`ExerciseVisualContent` takes the original branch and no Filament class is loaded, no engine is
created and no asset is read. `CharacterFeatureTest` asserts the default.

Shipping the native libraries and the 2.0 MB test asset in `:app` does change APK size (see §9);
splitting them into a dynamic feature or product flavor is a later, separate change.

## 4. Ownership and lifecycle

- `CharacterSession` owns everything it creates: `Engine`, `Renderer`, `Scene`, `View`, `Camera`,
  `SwapChain` (through `UiHelper`), `AssetLoader`, the asset and the light. `destroy()` is
  idempotent and is the only teardown path.
- `ActiveCharacter` / `CharacterSlot` is a process-wide single-owner guard. A second view that asks
  for the character is refused and renders 2D; releasing is identity-checked, so a disposed view
  cannot release a slot another view now holds.
- The frame loop is a `Choreographer` callback started on `ON_RESUME` and stopped on
  `ON_PAUSE`/`ON_STOP`, and `UiHelper.onDetachedFromSurface` also stops it: a `beginFrame` on a dead
  swap chain is a crash, not a dropped frame.
- Engine and asset are created once per composition, destroyed in `onDispose`. Activity recreation
  (rotation, backend change, the diagnostics "Recreate activity" button) is therefore a full engine
  shutdown and recreation, which is one of the validation cases.
- Engine creation is synchronous on the main thread for this stage. That costs a frame or two on a
  cold screen entry; moving it to a worker with a 2D placeholder is a later change, not a bug.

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

## 6. Morphology and body presets

Two things move the body, and they are deliberately different mechanisms.

**A preset is an asset pair.** `CharacterPreset` (`character/CharacterPreset.kt`) names a body and
its two muscle GLBs:

| Preset | Body | Superficial / deep muscle layers |
| --- | --- | --- |
| `male_athletic` (default) | `characters/humanoid_athletic.glb` | `muscles_sup.glb` / `muscles_deep.glb` |
| `female_athletic` | `characters/humanoid_female_athletic.glb` | `muscles_sup_female.glb` / `muscles_deep_female.glb` |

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


## 9. Performance policy

Measured on device, through the diagnostics overlay: successful frames, frame count, smoothed FPS,
p95 CPU frame time (last 120 frames), and whether a surface is attached. No milliwatt or battery
criteria. 30 FPS is the floor and 60 FPS the preference, but this document claims neither: there is
no device in the build environment.

## 10. Known costs and risks

1. **APK size.** Filament JNI adds ~6.0 MB of arm64 native code and the generated GLBs 4.1 MB — the
   athletic skin plus the `humanoid_v2` baseline the rig tests read. Disabled by default but still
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
7. **Toolchain.** Filament 1.76+ requires `compileSdk 37`; the app is on 34 / AGP 8.5, so the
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
  largest requirement of any sampled point divided by the lens, times `1.13`, so the body fills `88%`
  of the limiting axis and nothing touches an edge.
- **When it is derived.** Once per exercise in `CharacterSession`, and again only when the surface
  resizes (`UiHelper.onResized`). The phase is not an input, so the camera cannot breathe within a
  rep; `CharacterStage` builds a new session per exercise, so changing the exercise re-derives it.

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
4. Only then: animation state (idle ↔ set ↔ rest, cross-fade), quality tiers and packaging split.
