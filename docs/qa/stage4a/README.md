# Stage 4A device evidence

Captured on the Motorola Edge 50 Ultra through wireless ADB (`adb connect 127.0.0.1:43519`), debug
build with `-Pmonk.filamentCharacter=true` (BuildConfig `FILAMENT_CHARACTER_ENABLED = true`, 54 MB APK).

The captures come from the debug host (`CharacterDiagnosticsActivity`), which always draws its own
readout panel over the top third of the viewport — the panel is where the numbers in these images come
from. The figure is fully visible below it, and each pose was captured paused, so a frame is one pose
rather than a moving average.

Poses: `squat_standard`, `deep_squat_hold` (deep squat), `wall_slide_standard` (overhead reach — the
corpus has no barbell press), `lunge_forward`, `thoracic_rotations_reps` (cross-body reach), on both
presets.

| File | What it shows |
| --- | --- |
| `male_athletic-*.png` | the male athletic rig, the five poses |
| `female_athletic-*.png` | the female athletic rig, the same five |
| `session-log.txt` | the session's own log for the run |

## Session numbers from this run

- backend `VULKAN`, `session start backend=VULKAN preset=male_athletic room=loft`
- `59 fps` steady, frame p95 `3.4–5.8 ms` across the sweep (display deadline 16.7 ms)
- presets: `load preset=male_athletic rig=1 cached=1`, `load preset=female_athletic rig=2 cached=2`,
  `show preset=female_athletic rig=2 cached=2 attached=true` — the second body is cached, not reloaded
- muscle layer off for these captures (`mesh=0/66`, `solved=false`, "muscle layers hidden — solve
  skipped"), so the figure drawn is the body plus wardrobe only
- crashes: none. `dumpsys activity exit-info` lists only `reason=10 (USER REQUESTED) FORCE STOP` from
  this run's own `am force-stop` and `reason=16 (PACKAGE UPDATED)` from the install.
