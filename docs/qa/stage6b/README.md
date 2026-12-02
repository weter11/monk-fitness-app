# Stage 6B device evidence — the monk, his cloth, and the skinned floor

Captured on the Motorola Edge 50 Ultra over wireless ADB (`adb connect 127.0.0.1:40543`), debug build
with the character on (`FILAMENT_CHARACTER_ENABLED = true`).

| Field | Value |
| --- | --- |
| APK `sha256` | `420350a644222ba4e9c400765244c3fc9015af3c73ef48c8b8ba99c9110c5379` (final; 61 972 868 B, +108 689 B on the pre-change build) |
| Backend | `vulkan` (Filament 1.81), Adreno 735, `vk_api 1.3.0` |
| Display | 1220×2712 portrait, `presDeadline 16666666` ns |
| Battery | 30–34 °C across the windows |

## What the monk draws

`preset=monk`, `skin=opaque`, a 60 s window sampled at 2 Hz (120 telemetry records):

| Reading | Value |
| --- | --- |
| telemetry records over 60 s | **120** (2 per second, none missing) |
| `skinned=` | **5** normal (body, two muscle partitions, eyes, robe) / **4** x-ray |
| `fps=` | 59 on every sample, p95 1.94–2.01 ms |
| `spring=` | 4 chains, 5–10 mm worst particle displacement, `pen_mm=0.00` |

The robe is one merged skinned renderable (`Apparel_ShaolinRobe`) holding the tunic, both trouser
legs, the sash band and both sash tails. The floor is **primitive 1 of the body's own
`HumanoidBody` mesh** — not a second entity — skinned rigidly to a `Ground` root at the origin that
hangs off the `Armature`, so the retargeter's walk (which starts at the pelvis) never moves it.

## Swaps and the render pass

20 in-session body swaps (`presetSequence 20`, one body per 400 ms) followed by the 60 s monk window:

```
presetSequence step=20 of=20 preset=female_athletic rig=1
CharacterDevice … preset=monk … frames=… skinned=5
dumpsys activity exit-info → newest exit is the tester's own force-stop (reason=10)
```

0 crashes, 0 tombstones, no `nRender` in logcat. The pre-change build faulted the render pass as
soon as a *static* generated part shared the scene with the body (PR #438/#440 measurements); the
floor rides the skinned renderable instead, and the deck that used to fault stays behind
`RoomProbe.enabled` (off).

## Waist coverage (shipped asset, measured)

The trouser tubes were centred on the median of a leg window that sits on the outer side of the leg,
so each tube measured 0.238 m from the midline — 40 mm outside the tunic — and its open top edge sat
80 mm below the sash. The axis is now the middle of the leg's own x extent, the waist reaches
1.010 m inside the sash band, and the tunic's hem is floored at a 0.146 m half depth.

| Worst trouser vertex | Before | After |
| --- | --- | --- |
| inside the sash (`(x/a)² + (z/b)²`) | below the band | **0.751** |
| inside the tunic above the hem | **1.372** | **0.920** |

(`MonkCharacterTest.theTrouserWaistIsClosedUnderTheSashAndInsideTheTunic` prints these two numbers
on every run.)

## Screenshots

| File | What it shows |
| --- | --- |
| `stage6b-monk-card.png` | The exercise-detail hero, `monk` selected in one tap from the always-visible preset row; the stone floor and the figure's cast shadow are in frame |
| `stage6b-monk-nohud.png` | The same viewport with the strip and the readout folded away — the eye button in the corner is all that is left |
| `stage6b-monk-fullbody.png` | Authored asset, front: tunic, waist sash, trouser legs, and a closed waist (Blender, Cycles CPU) |
| `stage6b-monk-portrait.png` | Authored asset, upper body: skin shade, shaved scalp, iris and pupil, linen tunic and sash |
| `stage6b-monk-terrace.png` | The diagnostics host on the terrace (`preset=monk`, `spring=4`, 59 fps) — this host's own panel covers most of its viewport, so it is a number capture, not a picture of the lighting |

## What the robe is, and what it is not

The tunic is a sleeveless loft from the hem at 0.735 m to the shoulder at 1.452 m with armholes that
dip at the sides; the sash is a six-ring band over the tunic with two three-joint tails; the trousers
are two tapered tubes whose waist now reaches up under the sash. Between the sash band and the
trouser legs there is **no open edge**: the trouser top is inside the sash where the two overlap and
inside the tunic's hem below it (the table above).

The weave, its normal map and its roughness map are real (baked 1 024², packed in the `.glb`). The
silhouette is still coarse at arm's length, and in the **deepest squat frames the thighs punch
through the skirt**: the robe is skinned to the torso, pelvis and hem bones with no cloth-to-body
collision, so a 90° hip flexion moves skin into the space the cloth occupies. The waist and hip
geometry this change touches is strictly larger (hem depth +40 mm) and tighter (trouser tubes −64 mm
at the hip) than before, which removes clearance violations rather than adding them; the shoulder,
chest and armhole region is untouched. A fitted-garment pass with per-limb collision is the work
that would close it, and it is not in this PR.
