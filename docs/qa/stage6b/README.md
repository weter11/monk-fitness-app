# Stage 6B device evidence — the monk, his cloth, and the Shaolin terrace

Captured on the Motorola Edge 50 Ultra over wireless ADB (`adb connect 127.0.0.1:40543`), debug build
with the character on (`FILAMENT_CHARACTER_ENABLED = true`).

| Field | Value |
| --- | --- |
| APK `sha256` | `432e707fda1ed4b1fad2ed094289c52f3543883584900148c6324ba42cb1836d` (62 190 924 B) |
| Backend | `vulkan` (Filament 1.81), Adreno 735, `vk_api 1.3.0` |
| Display | 1220×2712 portrait |
| Battery | 79 % at capture |

## Second handset pass — the tunic cut, the face chart and the terrace framing

Captured on the same handset (`adb connect 127.0.0.1:40543`, 1220×2712, Adreno 735, Vulkan), debug APK
with `FILAMENT_CHARACTER_ENABLED = true`.

| Field | Value |
| --- | --- |
| APK | 62 240 632 B |
| APK `sha256` | `cee099dbc58440db857ba264df89360667f653bddb12bb77d6d48132640bc7b3` |
| Targeted suite | `classes=65 tests=398 failed=0 skipped=0` |
| Session | `preset=monk`, `skinned=5`, `fps=59`, `p95 2.24–3.76 ms`, `spring=4 chains`, `pen_mm=0.00` |
| Crashes | 0 (`dumpsys activity exit-info` shows only FORCE STOP / PACKAGE UPDATED; 0 `AndroidRuntime`) |

| Defect (handset) | Cause | Fix | Evidence |
| --- | --- | --- | --- |
| Dark streaks up the forehead, white grid dots on nose and cheeks | The shipped body chart was one averaged UV per vertex, so 2 716 of 37 972 triangles spanned unrelated atlas islands; the bake painted through those stretched triangles and left 1-px holes showing a pale fallback | `generate_body.py` unwraps the finished surface (smart projection, 0.004 island margin) and splits the chart seams; `build_monk_assets.py` bakes per corner and dilates the paint into the gaps; the pore normal is low frequency | `HumanoidBody` max UV triangle fell from 169 226 px² to 1 342 px²; head close-up shows a uniform forehead, brows on the ridge |
| "Barrel with straps", bare chest, arm-pull spikes | The profile read `|z|` as a symmetric radius (pushing the cloth forward) and the top band carried scapula/arm influence | Cross-sections measured as half extents about the torso's own centre line, cross-collar V from 1.394 m (sternum) to 1.442 m (collarbones), a strap over each shoulder with an open armhole, 22 mm chest clearance; weights are `Chest` + clavicle only (0 arm influences in the shipped GLB) | `tunic |x|max 0.222 m` (body 0.238 m), `tunic worst 0.906` waist-coverage ratio; `robe_front.png` |
| Thigh skin through the trousers at the bottom of a squat | 41–50 mm radial hip clearance, but the skirt was a narrower ellipse than the trouser envelope | Trousers gain +15 mm on the front half through the upper thigh; the skirt profile is built from the trousers' own section (solved at the corner, not the z extent) | `clearanceZ=0.021`, `clearanceX=0.031` at y=0.84; `tunic worst 0.906` |
| Grey void where the terrace should be; giant blurry stripes | The faces were painted upside down (`v` ran +1 at the top row) and the scenery sat at the true horizon, which the card's downward lens (`pitch=-12.6°`) puts in the top fifth of the frame | `v` runs −1…+1 down the face; faces 256 → 512; the scenery frame is placed 0.10 rad above the true horizon from the measured `framing pitch=-12.6 fov=45.0` | `stage6b-monk-terrace-card-v2.png`: warm sky, hazy ridge, stone balustrade with posts behind the figure |
| Default location | `CharacterEnvironment.DEFAULT` was `TRAINING_LOFT` | `OUTDOOR_TERRACE`; `EnvironmentSwitchTest` now requires the default to name the panorama and draw deck/hills/sky with no ceiling | `control strip reads … · terrace` on first launch |

Screenshots: `stage6b-monk-terrace-card-v2.png` (card, monk, terrace), `stage6b-monk-terrace-fullscreen-v2.png`
(fullscreen), `stage6b-monk-deep-squat-v2.png` (diagnostics host, `deep_squat_hold`; the host's readout panel
covers the viewport, so this frame is telemetry evidence rather than a clean figure).

What the handset still shows: the tunic's neckline rim is serrated where the strap meets the collarbone when
the arms are raised. The strap follows the clavicle and the skin under it follows the humerus, so the two
separate by a few millimetres at that edge; closing it needs the cap to follow the arm, which the brief
excludes.

## What this pass fixed

| Defect | Fix | Evidence |
| --- | --- | --- |
| Inverted / black garment surfaces | Garment winding normalised with `bmesh.ops.recalc_face_normals` (numpy fallback off-Blender); sash tails use the same consistent-outward helper; the one inverted armhole rim is flipped from averaged normals | `MonkCharacterTest.everyGarmentFacePointsAwayFromItsOwnAxis`, 0 inward faces |
| Bare-looking chest | The tunic profile was sampled with `|x| < 0.165`, so it was built *inside* the pectorals (0.19 m cloth vs 0.23 m skin). The window is now `|x| < 0.26` and the cloth clears the chest by 15–19 mm | `theTunicSidesSitOutsideTheChest` prints `tunic=0.242 skin=0.225` at y=1.2 and `tunic=0.257 skin=0.238` at y=1.35 |
| Black garment on device | `CharacterTextures.upload` passed `width*4` as the fourth `PixelBufferDescriptor` argument, which is *alignment*, not stride. All three maps were rejected (`degraded=[baseColorMap, normalMap, metallicRoughnessMap]`); the three-argument constructor defaults the row stride correctly. Device log now reads `apparel degraded=[]` | `AppearanceStage` device log; saffron tunic and charcoal trousers in `stage6b-monk-card.png` |
| Thigh/crotch clipping | Trouser hip clearance 41–50 mm, a flat inner wall clamped at the midline (no left tube inside the right thigh, no midline gap), a snug hidden waistband under the sash, and a `Hips → UpLeg` weight ramp at 0.78–0.985 | `theTrouserHipsClearTheThighsByTheWidenedMargin`: `clearanceX=0.041`, `clearanceZ=0.028` at y=0.84 |
| Head crop | `ExerciseCameraFramer3D.headroomMetres = 0.12 m`, applied to the fit distance and as an aim offset | `theCardLeavesHeadroomAboveThePeakPosture`; `stage6b-monk-card.png` |
| Grey void | Procedural six-face `ShaolinTerracePanorama` (stone balustrade, mountain range, golden-hour haze, sun) uploaded as an `SRGB8_A8` cubemap and bound to `Scene.skybox` when `terrace` is active — **0 additional mesh renderables** | `skybox=true skyboxError=null parts=0` in the session log; `ShaolinTerracePanoramaTest` |

## Device telemetry

`preset=monk`, `skin=opaque`, `env=terrace`, `exercise=deep_squat_hold`:

| Reading | Value |
| --- | --- |
| `skinned=` | **5** (body, two muscle partitions, eyes, robe) |
| `fps=` | **59** on every sampled frame, p95 2.48–2.59 ms |
| `spring=` | 4 chains, 5.11 mm worst particle, `pen_mm=0.00` |
| environment | `room=terrace`, `parts=0`, `triangles=5636`, `skybox=true` |
| crashes | 0 `AndroidRuntime` entries |

## Waist coverage (shipped asset, measured)

The trouser axis is the middle of the leg's own x extent, the waist reaches 1.010 m inside the sash,
the tunic hem is floored at a 0.146 m half depth, and the inner tube walls meet at x = 0.

| Worst trouser vertex | Before | After |
| --- | --- | --- |
| inside the sash (`(x/a)² + (z/b)²`) | below the band | **0.570** |
| inside the tunic above the hem below the sash | **1.372** | **0.987** |

(`MonkCharacterTest.theTrouserWaistIsClosedUnderTheSashAndInsideTheTunic` prints both numbers; the
test now sorts the lofted rings by height before interpolating, which the old descending ring order
read as a single top ring.)

## Garment colours

One neutral linen weave (baked 1 024², with its normal and roughness maps, all RGB) and per-vertex
linear tints carried in `COLOR_0`; one material, one draw:

| Part | Linear tint |
| --- | --- |
| Tunic | `(0.55, 0.12, 0.006)` saffron / ochre |
| Trousers | `(0.020, 0.020, 0.023)` charcoal |
| Sash | `(0.050, 0.022, 0.008)` dark leather-brown |

## Tests

```
./gradlew :app:testDebugUnitTest --tests "com.monkfitness.app.character.*" --tests "*HelperBindTest*" --rerun-tasks
398 tests completed, 0 failed
```

`--rerun-tasks` is required after a GLB regeneration: `src/main/assets` is not a default Gradle test
input, so the task would otherwise report the previous asset's numbers. `app/build.gradle.kts` now
declares `inputs.dir("src/main/assets")` on every `Test` task so this cannot recur silently.

## Screenshots

| File | What it shows |
| --- | --- |
| `stage6b-monk-card.png` | Exercise-detail hero, `monk` + `terrace`, controls folded away: saffron tunic, charcoal trousers, dark sash, clear headroom, stone floor and balustrade |
| `stage6b-monk-nohud.png` | Same clean viewport, eye button only |
| `stage6b-monk-squat.png` | `deep_squat_hold` diagnostic: 90° hip flexion, `skinned=5`, 59 fps, `pen_mm=0.00` |
| `stage6b-monk-fullbody.png` | Authored body + appearance, front (Blender, Cycles CPU): tunic covers the chest, no poke-through |
| `stage6b-monk-portrait.png` | Upper body: scalp, eye/brow paint, linen tunic and sash |
| `stage6b-monk-terrace.png` | The card's terrace viewport: stone balustrade and warm haze behind the figure |

## What the robe is, and what it is not

The tunic is a sleeveless loft from the hem at 0.735 m to the shoulder at 1.452 m with armholes that
dip at the sides; the sash is a six-ring band over the tunic with two three-joint tails; the trousers
are two tapered tubes whose waist reaches up under the sash and whose inner walls meet at the
midline. There is **no open edge** between the sash band and the trouser legs.

The weave, its normal map and its roughness map are real and now bind on device. The silhouette is
still coarse at arm's length. In the card's air-squat cycle the charcoal trousers stay continuous
and no skin shows through. In the deliberately extreme `deep_squat_hold` diagnostic the only
saffron patch between the thighs is the **tunic hem itself**, not skin; a per-limb cloth collision
pass would be needed to keep the hem from folding into that gap, and it is not in this PR.

The card's camera crops at the figure's shins, so the visible skybox band is the stone balustrade
and warm haze; the mountain range and golden sky sit above that crop. The skybox adds no renderable:
it is one cubemap bound to `Scene.skybox`, which is why it cannot revive the Adreno `fault 0x4` that
a static generated mesh in the skinned scene would.
