# Stage 6B device evidence — the monk, his cloth, and the terrace probe

Captured on the Motorola Edge 50 Ultra over wireless ADB (`adb connect 127.0.0.1:40543`), debug build
with the character on (`FILAMENT_CHARACTER_ENABLED = true`), `-Pmonk.filamentCharacter` untouched.

| Field | Value |
| --- | --- |
| APK `sha256` | `e56b655f02aac3a891451fd6a49e1271ad8d898767b2feaf1f27ce6ed2e3c374` (floor probe build; the shipped build differs only in the probe gate) |
| Backend | `vulkan` (Filament 1.81), Adreno 735, `vk_api 1.3.0` |
| Display | 1220×2712 portrait, `presDeadline 16666666` ns |
| Battery | 30 °C before the windows, 73 %, charging idle |

## What the monk draws

`preset=monk`, `skin=opaque`, one 24-sample window (frames 878 → 1571, ~11.9 s):

| Reading | Value |
| --- | --- |
| frames/s over the window | **58.2** (693 frames / 11.9 s) |
| `fps=` on every sample (24 of 24) | **59** |
| frame p95, median | **2.18 ms** |
| `skinned=` | **5** (body, two muscle partitions, eyes, robe) |
| `spring=` | **4 chains**, worst particle displacement 11.1 mm |
| `pen_mm=` worst capsule overlap | **0.00** |
| capsule pushes observed | 0–2 per sample (a squat swings the hem into the thigh once) |
| `drawn=62 bones · 5 morphs` | readout confirms the 52 rig joints + 10 cloth bones |

The robe is one merged skinned renderable (`Apparel_ShaolinRobe`) holding the tunic, both trouser
legs, the sash band and both sash tails, so the wardrobe costs one draw of the renderable budget.

## The terrace floor: a fault, and what it rules out

PR #438's `RoomProbe` recorded static geometry beside up to six skinned renderables running clean.
With the monk dressed, the same scene does **not** survive: switching the location to `terrace` with
the deck in the scene kills the process 9 ms after the location is applied.

```
Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x4
#04 pc … libfilament-jni.so (Java_com_google_android_filament_Renderer_nRender+24)
BuildId 831f673f590c30fce635baf49cd029339febce3c
dumpsys activity exit-info → reason=5 (APP CRASH(NATIVE)), pid unchanged until the fault
```

Two builds were measured:

| Build | Floor part | `receiveShadows` | Result |
| --- | --- | --- | --- |
| A | `Deck`, 5 636 tris, in the scene | true | crash in `nRender`, fault `0x4`, 9 ms after apply |
| B | `Deck`, in the scene | **false** | crash in `nRender`, fault `0x4`, 9 ms after apply |

So the trigger is the static part's presence beside five skinned renderables, not the shadow pass:
the shadow-receiving variant is not what fails. The floor therefore ships **behind the probe**
(`RoomProbe.enabled`), and `EnvironmentStage` draws the location's floor part only when the probe is
on. The probe flag stays off, as it was before this stage.

What *is* enabled in the product build: `View.setShadowingEnabled(true)` with PCF and soft-shadow
options, `castShadows` on the body's own skinned renderables, and the key light as the only caster.
The body's own asset carries no ground quad on the monk (the athletic bodies do), so nothing in the
default scene receives a shadow yet — the catcher the shadow needs is the part that faults.

## Screenshots

| File | What it shows |
| --- | --- |
| `stage6b-monk-terrace.png` | The diagnostics host on the terrace, `preset=monk`, `spring=4`, 59 fps, p95 2.18 ms |
| `stage6b-monk-portrait.png` | Authored asset, upper body: skin shade, shaved scalp, brown iris and pupil, linen tunic and sash |
| `stage6b-monk-fullbody.png` | Authored asset, full body: tunic, waist sash with two hanging tails, two wide trouser legs |

The diagnostics host covers most of its viewport with its own readout, and it has no camera preset
that frames a face, so the close-ups are Blender renders of the shipped `.glb` (Cycles, CPU) rather
than device captures. They show the asset; the numbers above are the runtime.

## What the robe is, and what it is not

The tunic is a sleeveless loft from the hem at 0.735 m to the shoulder at 1.452 m with armholes that
dip at the sides; the sash is a five-ring band with two three-joint tails; the trousers are two
tapered tubes. Between the sash band and the trouser legs there are open gaps at the hip and the
crotch: the leg tubes are separate lofts, so the cloth reads as a robe over wide trousers rather than
as a fitted garment. The weave, its normal map and its roughness map are real (baked 1 024², packed
in the `.glb`), but the silhouette is coarse at arm's length and a further pass is needed before it
reads as cloth rather than as panels.
