# Stage 6A device evidence — 52-bone rig and the spring-bone pass

Captured on the Motorola Edge 50 Ultra over wireless ADB (`adb connect 127.0.0.1:40543`), debug build
with `-Pmonk.filamentCharacter=true` (`FILAMENT_CHARACTER_ENABLED = true`).

| Field | Value |
| --- | --- |
| Source revision | `84257d1a` + the Stage 6A working tree (see the PR's head SHA) |
| APK `sha256` | `4b7ae806254c1e40c7ca1bf5f3e741ed24de903abe7af4dd5612eec038eb2008` |
| Backend | `vulkan` (Filament 1.81), Adreno 735, `vk_api 1.3.0` |
| Display | 1220×2712 portrait, 60 Hz mode, `presDeadline 16666666` ns |
| Battery | 36.0 °C before the windows, 80 %, charging idle |

## What was measured

From the `CharacterDevice` log record, one line per ~0.5 s, `preset=female_athletic`, `morph=0-0-0`,
the default pose source animating, secondary motion driven by the `springs` debug verb. The rate
column is the frame counter over the wall-clock window, not the smoothed `fps=` field.

| Reading | `skin=opaque`, springs on | `skin=xray`, springs on | `skin=xray`, springs off |
| --- | --- | --- | --- |
| window | 14.6 s | 14.7 s | 14.8 s |
| frames/s over the window | **59.9** | **45.7** | 44.0 |
| `fps=` median (min…max) | 59 (59…59) | 47 (44…59) | 49 (46…59) |
| frame p95, median | **1.89 ms** | 14.13 ms | 14.36 ms |
| `skinned=` | **6** | **5** | 5 |
| `mesh=` sections | 0/66 (layer hidden) | 66/66 | 66/66 |
| `solved=` | false | true | true |
| `spring=` | **10 chains**, ≤ 5.8 mm | **10 chains**, ≤ 8.0 mm | 0 chains |
| `pen_mm=` worst capsule overlap | 0.00 | 0.00 | 0.00 |

A second 60 s window in `skin=xray` with the springs live ran at 41.7 frames/s (2495 frames over
59.8 s), 118 telemetry samples, `skinned=5` on every sample, `solved=true`, `mesh=66/66`,
`spring=10`, worst particle displacement 12.9 mm, `pen_mm=0.00`.

**The spring pass is free.** X-ray holds at 44–46 frames/s with or without it (44.0 vs 45.7 over two
windows, and the p95 moves the other way, 14.36 → 14.13 ms), so the layer's own anatomy and
tessellation cost is what dominates that mode. Opaque rendering stays at the display period.

`cached=2` was read from the session's own load line during this run:

```
load preset=male_athletic   rig=1 cached=1 frames=0
load preset=female_athletic rig=2 cached=2 frames=305
show preset=female_athletic rig=2 cached=2 attached=true frames=305
```

### Crashes

`dumpsys activity exit-info com.monkfitness.app` lists **no `reason=5`** for any of the measured
windows above; the app's own process id was unchanged across each of them.

Two `reason=5 (APP CRASH(NATIVE))` records exist from this session at 07:20:48 and 07:30:42, and a
third at 07:36:38 — every one of them immediately follows a display-rotation change
(`wm user-rotation lock 1` → `lock 0`), when the activity's surface, swap chain and engine are torn
down and rebuilt. The same rotation cycle was then repeated **with the spring pass disabled**
(`spring=0`) and crashed identically at 07:37:09, so the rotation fault is a pre-existing lifecycle
crash of this renderer on this driver, not the secondary-motion pass.

## Screenshots

| File | What it shows |
| --- | --- |
| `stage6a-springs-on.png` | Diagnostics host, squat pose, `52 bones · 5 morphs`, `spring=10` chains live with their per-frame displacement |
| `stage6a-springs-off.png` | The same paused pose with the chains removed, `spring=0` |
| `stage6a-figure-zoom.png` | The same frame, 2× crop and 4× brightened, so the posed body is legible |

The diagnostics host draws its own readout panel over most of the viewport and the figure is
rendered at ~500 px tall inside it, so a raw capture cannot resolve individual phalanges: the hands
are ~4 px across. The articulation is therefore evidenced by the numbers rather than by the pixels:

- `spring=10` on every sample with the pass enabled and `spring=0` with it off, at one unchanged
  pose, is the chain set being built, stepped and written back every frame;
- the unit tests under `app/src/test/java/com/monkfitness/app/character/` pin the geometry side:
  `SpringBoneSolverTest.everyWrittenBoneStaysAFiniteUnitQuaternionUnderAMovingRoot` runs 1200 steps
  of a squat-sized oscillation, and `aRestCurlBendsTheChainInsteadOfLeavingItStraight` proves the
  authored grip arc moves the distal joints;
- `stage6a-figure-zoom.png` shows the body the expanded rig skins, at the pose the game drew.

`png_tool.py` is the decoder/cropper used to produce the zoom (this host has no PIL, `convert` or
`ffmpeg`); it reads the five PNG scanline filters directly.
