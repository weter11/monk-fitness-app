# Mesa Turnip through libadrenotools — experiment record

**This branch ships none of the code this document is about.** Mesa Turnip, libadrenotools, the JNI
bridge and the bundled 17.6 MB driver were integrated, measured on the device and then removed; what
survives is the diagnostic readout in §6 and the `RoomProbe` switch. This document is the record of
why, kept so the question is not re-opened from scratch.

Captured on the Motorola Edge 50 Ultra over wireless ADB (`adb connect 127.0.0.1:40543`), debug build
with `-Pmonk.filamentCharacter=true`, from `origin/main` `b461d3c7` (PR #437 merged).

| Field | Value |
| --- | --- |
| Device | `motorola edge 50 ultra`, Android 16 (`ro.build.version.sdk=36`), `pineapple` |
| GPU | `Adreno (TM) 735` (GLES 3.2, 1220×2712 portrait) |
| Engine | Filament 1.81, `backend=vulkan` |
| Driver the engine drew on, every run | `Qualcomm Technologies Inc. Adreno Vulkan Driver`, build `8924aaec70, I7b07ce2793, 1752657656`, date `07/16/25`, compiler `E031.45.02.26`, Vulkan **1.3.128** |
| Turnip that was opened and rejected | `turnip Mesa driver`, `Mesa 26.3.1-lto`, device `Turnip Adreno (TM) 735`, Vulkan **1.4.363** |
| Turnip binary (removed) | `libvulkan_freedreno.so`, 17,603,072 B, `sha256 51359de97f41ef18d6c137a99e26b059cd115e45ee35f09030fa9c20af3bef8f`, from `nihui/mesa-turnip-android-driver` release `26.3.1` (Mesa, MIT) |
| libadrenotools (removed) | `bylaws/libadrenotools` `8fae8ce2` + `liblinkernsbypass` `aa397589` (MIT), vendored |
| Harness (kept) | `scripts/qa/driver_ab_run.py`, one reading per ~0.5 s from the app's own `CharacterDevice` telemetry |

## 1. What was tried

- `libadrenotools` vendored under `app/src/main/cpp/third_party/`, built by a CMake target as shared
  libraries, with `libvulkan_freedreno.so` in `jniLibs/arm64-v8a/` and
  `jniLibs.useLegacyPackaging = true` so the hook libraries existed on disk.
- A JNI bridge opened the bundled driver through
  `adrenotools_open_libvulkan(RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM, …)` and read
  `VkPhysicalDeviceDriverProperties` through the library it opened.
- A persisted switch in the diagnostics host chose between it and the platform driver, guarded to
  Adreno 6xx/7xx by the GL renderer string.

All of that worked, up to the point that mattered — §2.

## 2. The finding: the engine never received it

```
I AdrenotoolsJNI: custom Vulkan driver opened: /data/user/0/com.monkfitness.app/files/
                  gpu-driver/turnip-26.3.1//libvulkan_freedreno.so (hook …/lib/arm64)
I AdrenotoolsJNI: driver properties: name=turnip Mesa driver info=Mesa 26.3.1-lto
                  device=Turnip Adreno (TM) 735 api=1.4.363
I Filament:       Vulkan device driver: Qualcomm Technologies Inc. Adreno Vulkan Driver …
I Filament:       Selected physical device 'Adreno (TM) 735' … api 1.3
I CharacterDriver: engine backend=VULKAN driver=system
                  driver_fallback=the_engine_drew_on_Qualcomm_Technologies_Inc._Adreno_Vulkan_Driver
```

Two independent statements in the same process, 30 ms apart: the bridge opened Turnip, the engine
selected the proprietary driver. The mechanism:

- Filament resolves the Vulkan loader **by name** — `dlopen("libvulkan.so")` — inside
  `libfilament-jni.so`, which runs in the app's own classloader namespace.
- libadrenotools' hook interposes `android_dlopen_ext` and `android_load_sphal_library`, not `dlopen`.
  The patched library is returned to *its* caller — the bridge — which is why a probe through
  adrenotools' handle saw Turnip while the engine did not.
- An APK-local `libvulkan.so` that would serve that by-name lookup is not honoured either:
  `libvulkan.so` is a public NDK library name and the linker resolves it from the platform. This was
  tried — a forwarding shim built as `libvulkan.so`, packaged in `jniLibs`, loaded before anything
  else touched Vulkan — and `dlopen("libvulkan.so")` still returned the platform library.

**So there was no A/B.** Every measurement below executed on the proprietary driver on both sides of
the switch. An earlier revision recorded `driver=turnip` from the probe's answer alone; that bug is
why the readout in §6 reads the engine back instead of trusting the request.

## 3. What the experiment cost (the revision that carried it)

| APK | Bytes | Δ vs `origin/main` |
| --- | --- | --- |
| `origin/main` (`b461d3c7`) | 54,279,771 | — |
| experiment revision (blob + hooks) | 55,078,848 | +799,077 (+1.5 %) |

`useLegacyPackaging = true` deflated the libraries the app already shipped, which paid back most of
what the driver added to the download; the **installed** payload grew from 5,816,000 to 22,445,648 B
raw (+16.6 MB, almost all of it the blob).

This branch: APK **54,296,159 B**, +16,388 B over `origin/main` — the Kotlin in §6 — carrying the same
three native libraries it always did (Filament, gltfio, datastore) with no NDK in the build.

## 4. What the device runs did establish

Harness repeatability, 7 runs per side (same driver, so not a comparison): ±2 % on mean fps, ±5 % on
the X-ray `p95`. Normal mode sat on the 60 Hz ceiling at 59.6 fps / `p95` 2.22 ms; X-ray at 33.8 fps /
`p95` 17.16 ms with the muscle solve running (`mesh=66/66`, `solved=true`, `lit=10` sections).

The tendon `COLOR_0` gradient was **not** verified visually: the x-ray screenshots through the
diagnostics panel are too dark to judge colour, and no per-pixel comparison was attempted.

## 5. Static-renderable probe — the result worth keeping

`RoomProbe.enabled` (`--es room true`) puts the generated location geometry into the scene: `parts=10`
in `loft`, visibly rasterised — the studio location drops the frame's mean luma from 52.9 to 29.2 in
the lower band, so the cove and floor are drawn behind the body.

| Driver | Room parts | Skinned renderables | Window | Frames | Faults |
| --- | --- | --- | --- | --- | --- |
| Qualcomm (the only one that ran) | 10 | 6 | 49 s | ~2,900 | **none** |
| Qualcomm, second run | 10 | 6 | 25 s | ~1,480 | **none** |

`logcat -b crash` empty, `dumpsys activity exit-info` with no `reason=5 (APP CRASH(NATIVE))`, and no
`nRender` anywhere in the log.

**This contradicts the note the code carried.** `DRAWS_ROOM` recorded a fault (`Renderer.nRender`,
fault `0x4`) as soon as one static renderable shared the scene with the gltfio body. On this build the
same scene ran 2,900 frames beside up to six skinned renderables with zero faults, on the proprietary
driver. The flag keeps its value — the probe ran the diagnostics host, not the workout viewport — but
the reason is stale, and `RoomProbe`'s KDoc now records what was measured.

## 6. Stability — 20 `male ↔ female` swaps

Queued inside the live session (`--es action presetSequence --es instance 20`); logcat shows every
step alternating: `step=19 … preset=female_athletic`, `step=20 … preset=male_athletic`.

| Reading | Result (Qualcomm) |
| --- | --- |
| Swaps completed | 20/20 |
| Mean FPS across the swap window | 56.7 |
| `p95` frame time | 2.14 ms |
| `logcat -b crash` tombstones | **0** |
| Native crash exit reasons | none |

## 7. What this branch ships instead

- `DriverRuntime` records one reading after `Engine.create`, and every telemetry line carries it:
  `driver=system backend=vulkan gpu=Adreno_(TM)_735 vk_api=1.3.0 vk_level=1`. `backend=` is
  `Engine.getBackend()`; `gpu=` is the GL renderer string from a 1×1 EGL context, because
  `VkPhysicalDeviceDriverProperties` has no Java binding and nothing native ships any more.
- `RoomProbe` with the `room` and `muscles` debug verbs, so the probe above and the X-ray state are
  reproducible with one `am start`.
- `scripts/qa/driver_ab_run.py`, the harness that produced every number here.

No native code, no NDK, no driver binary, no `useLegacyPackaging`.

## 8. What a real A/B would need

1. **Interpose `dlopen`** in the process before `libfilament-jni.so` binds it. Fragile, and the app
   does not control when that library is bound.
2. **Patch Filament's `VulkanPlatformAndroid`** to take libadrenotools' handle and build/host
   `libfilament-jni.so` ourselves. Correct, but the app stops consuming Filament as an artifact.
3. **Ask upstream for a hook** — a way to hand Filament an already-open Vulkan library, which is what
   `adrenotools_open_libvulkan` already returns.
4. Re-test on an older platform before assuming the by-name rule behaves the same everywhere.

None of those justifies a 17.6 MB blob before the engine can use it.
