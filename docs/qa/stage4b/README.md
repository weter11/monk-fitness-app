# Stage 4B device evidence

Captured on the Motorola Edge 50 Ultra over wireless ADB (`adb connect 127.0.0.1:40543`), debug build
with `-Pmonk.filamentCharacter=true` (`FILAMENT_CHARACTER_ENABLED = true`).

| Field | Value |
| --- | --- |
| Source revision | `97a688c4` + the contraction upload fix in this directory's commit |
| APK `sha256` | `c1b238644ea45e71a3b9e901381e81d6a38a71d69916ed28b4754f66f25dbbfb` (54,279,771 bytes) |
| Backend | `vulkan` (Filament 1.81) |
| Display | 1220×2712, 60 Hz mode, `presDeadline 16666666` ns |
| Battery | 37.0 °C at the last window; the device was idle-throttled, not heat-soaked |

## What was measured

From the `CharacterDevice` log record, one line per ~0.5 s, `skin=xray`, both muscle partitions on,
`exercise=deep_squat_hold` (peak knee/hip flexion), `role=exercise` highlighting on:

| Reading | male_athletic | female_athletic |
| --- | --- | --- |
| `mesh=` sections drawn | `66/66` | `66/66` |
| `layers=` | `superficial,deep` | `superficial,deep` |
| `solved=` | `true` | `true` |
| `rom=` range corrections / frame | 6–10 | 6–10 |
| `caps=` capsule passes / frame | 1–2 | 1–2 |
| `pen_mm=` worst capsule overlap | `0.00` | `0.00` |
| `contract=` sections carrying a weight | 52 | 52 |
| `contract_writes=` | frozen at 408 on a held pose | frozen at 2 on a held pose |
| `fps=` (smoothed) | 38 | 46 |
| `frames`/s over a 12 s window | 34 | 39 |
| frame p95 | 19.6 ms | 19.0 ms |
| `anatomyPaths` p50/p95 | 11.7 / 16.2 ms | 10.9 / 16.4 ms |
| `muscleSkin` p50/p95 (animating) | 1.79 / 2.39 ms | 1.45 / 1.89 ms |
| `muscleSkin` p50/p95 (paused) | 0.53 / 0.61 ms | 0.60 / 0.70 ms |
| native crashes | none | none |

`dumpsys activity exit-info com.monkfitness.app` lists only `reason=10 (USER REQUESTED) FORCE STOP`
from this run's own `am force-stop` and `reason=16 (PACKAGE UPDATED)` from the install: no
`reason=5 (APP CRASH(NATIVE))` and no `nRender` fault since the APK above was installed.

## Renderable budget

`6` skinned renderables in normal mode, `5` in `skin=xray`:

| Part | normal | xray |
| --- | --- | --- |
| body (gltfio) | 1 | 1 |
| muscle partitions (`muscles_sup`, `muscles_deep`) | 2 | 2 |
| eyes | 1 | 1 |
| hair | 1 | 1 |
| garment | 1 | 0 — `apparelDraw` leaves the scene in xray, so the count drops by one |
| **total** | **6** | **5** |

`mesh=66/66` is sections, not renderables: each partition is one merged skinned renderable drawing its
sections as two primitives (belly, tendon ends).

## What these numbers say about the frame

- **≥ 50 fps is not met while the layer animates**: 34–46 fps with p95 19 ms. Of the 19 ms,
  `anatomyPaths` owns 11–16 ms (the Stage-3 path solve, unchanged by this stage) and `muscleSkin`
  1.5–2.4 ms, of which ~1.2 ms is the contraction position upload (the paused column shows the same
  pose at 0.5–0.7 ms).
- The layer holds 51–59 fps with p95 12.0 ms whenever the pose is held, i.e. when the contraction
  writes nothing.
- The contraction upload is bounded: it copies and re-uploads only the sections whose weight moved,
  into a three-slot ring, and uploads nothing at all on a held pose.

## Screenshots: not committed, and why

No image in this directory, because none of the captures show what the brief asks for. On this build
`adb exec-out screencap` returns the Compose layer faithfully (the readout panel, the chips, the
`solver rom=… caps=… pen=…` line) and the viewport region *does* change when the muscle layer is
toggled (808,553 of 1,647,000 pixels in the figure band differ between `meshes` on and off), but:

- the brightest non-text pixels in the figure band are dark and neutral — **no pixel anywhere in the
  frame has a red-minus-luma above 15**, in any of nine captures across both presets, while
  `mesh=66/66 solved=true` says the layer is drawn;
- two captures 2 s apart differ in 11,421 of 3,308,640 pixels (0.35 % — the panel's own timers), so the
  body is not visibly animating in the captured pixels either.

Either the layer draws far darker than the crimson the asset carries under the x-ray pass on this
driver, or the capture path does not reproduce it. Committing a near-black frame captioned "tendon
gradients visible" would be evidence I do not have, so the row is recorded as **blocked**, with the
numbers above as what the device actually reported.
