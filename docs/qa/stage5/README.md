# Stage 5 device evidence

Captured on the Motorola Edge 50 Ultra over wireless ADB (`adb connect 127.0.0.1:40543`), debug build
with `-Pmonk.filamentCharacter=true` (`FILAMENT_CHARACTER_ENABLED = true`).

| Field | Value |
| --- | --- |
| Source revision | `9b7eb1e1` |
| APK `sha256` | `761c87decca4d554b5a5ee85f13b3a0138203cbd041b742da1ab637e29757f3b` |
| Backend | `vulkan` (Filament 1.81) |
| Display | 1220×2712, 60 Hz mode, `presDeadline 16666666` ns |
| Battery | 32.0 °C before the windows; the device was idle, not heat-soaked |

## What was measured

From the `CharacterDevice` log record, one line per ~0.5 s, `preset=male_athletic`,
`morph=0-0-0`, `role=exercise` highlighting on, the default pose source animating (the contraction
counter rises through the window, so the solve runs every frame):

| Reading | `skin=xray` (both partitions) | normal |
| --- | --- | --- |
| window | 24.2 s | 14.5 s |
| frames/s over the window | **55.1** | 59.8 |
| `fps=` (smoothed) | median 57, min 51 | 59 on every sample |
| frame p95 | **14.83 ms** median (max 16.42) | 1.41–1.56 ms |
| `skinned=` | **5** | **6** |
| `mesh=` sections | 66/66 | 0/66 (layer off) |
| `solved=` | true | false (no layer shown) |
| `anatomyPaths` p50 / p95 | 8.8 / 12.4 ms (medians) | 0.00 / 0.00 |
| `muscleSkin` p50 / p95 | 1.08 / 1.36 ms (medians) | 0.00 / 0.00 |
| `pen_mm=` worst capsule overlap | 0.00 | 0.00 |

`dumpsys activity exit-info com.monkfitness.app` lists only `reason=16 (PACKAGE UPDATED)`,
`reason=13 (TOO MANY EMPTY PROCS)` and `reason=10 (FORCE STOP)` from this session's own install and
restart: **no `reason=5 (APP CRASH(NATIVE))`**, and no `nRender` fault in the log buffer.

### The location switch

`am start --activity-single-top … --es action environment --es instance himalayas` applied, and the
overlay reads:

```
env himalayas · 0 parts · 4458 triangles · 1 writes · skinned 6/6
```

`4458` triangles is the same number the JVM ledger reports for the new location
(`himalayas=9012v/4458t`), so the device built exactly the geometry the tests measure, and `0 parts`
is the shipped decision (`EnvironmentStage.DRAWS_ROOM = false`) — the location is generated, lit and
lit by, but not in the scene. No `location:` error line was printed.

### Resident geometry ledger (JVM, `EnvironmentGeometryTest`)

| Location | Vertices | Triangles |
| --- | --- | --- |
| studio | 4,176 | 2,032 |
| loft | 3,688 | 1,844 |
| terrace | 11,368 | 5,636 |
| himalayas | 9,012 | 4,458 |
| **total** | **28,244** | **13,970** |

## What these numbers do not say

- **The frame rate is not comparable with Stage 4B's.** That run pinned `exercise=deep_squat_hold`
  (peak knee/hip flexion, `anatomyPaths` 11–16 ms, 34–46 fps at 37 °C); this one ran the default pose
  source (`anatomyPaths` 8.8 / 12.4 ms, 55 fps at 32 °C). The path solve is unchanged on this branch —
  `app/src/main/java/com/monkfitness/app/anatomy/` has a zero-line diff against `origin/main` — so the
  difference is the pose and the device state, not a fix. A like-for-like comparison needs the same
  exercise on both builds.
- **The x-ray pass fits the deadline but does not have headroom.** p95 is 14.83 ms of a 16.67 ms
  deadline with the layer on: the three slowest samples reach 16.4 ms, i.e. the tail is at the vsync
  boundary, and `anatomyPaths` owns 12.4 ms of it.
- **The ceiling counters are the branch's own new evidence**: `skinned=` read 6 in normal mode and 5 in
  `skin=xray` on every sample, which is the same pair `SceneBudgetTest` sweeps on the JVM.

## Screenshots: not committed, and why

No image in this directory. `adb exec-out screencap -p` returns 1220×2712 and the viewport region does
respond, but on this build the capture is the diagnostics host's own dark panel over the viewport:

- sampled every third pixel in the figure band: luma p50 **18**, p90 35, p99 227 — the bright tail is
  the readout text, and the brightest non-text pixel is 227;
- **max red-minus-luma is 5** anywhere in the frame, and **0 of 132,682** sampled pixels are reddish
  (`r > g+25` and `r > b+25`), while `mesh=66/66 solved=true` says the layer is drawn;
- the environment is not in the frame at all (`DRAWS_ROOM = false`), so there are no shadows, no
  reflections and no fog haze to photograph — the backdrop is the renderer's clear colour.

Committing a near-black capture captioned "tendon gradients visible" or "shadows on the terrace" would
be evidence I do not have. Both rows are recorded as **blocked**, with the numbers above as what the
device actually reported.
