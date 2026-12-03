# Cloth-sewn Lai-Shan wardrobe — experiment evidence

The monk's robe is normally *cut* from the body surface (`build_monk_garment.py`). This experiment
sews it instead: flat pattern panels, wire edges between matching boundary loops, and Blender's own
cloth solver closing those seams under gravity. Every number below is read off the baked mesh, not
off the plan.

```
blender -b --factory-startup --python scripts/character/mpfb/cloth_sew_laishan.py -- \
    --asset app/src/main/assets/characters/humanoid_monk.glb \
    --out /tmp/cloth/ship.npz --report /tmp/cloth/ship.json \
    --subdiv-preview 1 --rows 1.0 --frames 45 \
    --render /tmp/cloth/ship-shots --res 1100x1600 --samples 32 --keep /tmp/cloth/ship.blend

python3 scripts/character/mpfb/build_monk_assets.py --body-npz /tmp/monk_body_uv.npz \
    --garment-npz /tmp/cloth/ship.npz --masks /tmp/mpfb_masks.npz \
    --out-dir /tmp/cloth/out --report /tmp/cloth/build.json --cloth-report /tmp/cloth/ship.json
```

`appearance_monk_cloth.glb` is that second command's appearance asset. It is selected only by
`-Pmonk.clothCharacter=true`; the shipped monk is unchanged.

## What the bake actually did

| | cut wardrobe (shipped) | cloth-sewn (this branch) |
| --- | --- | --- |
| garment vertices | 1 462 | 13 572 |
| garment triangles | — (quads cut from the body) | 25 920 |
| parts | 6 | 7 (`Tunic`, `Trousers`, 2 wraps, sash band + 2 tails) |
| seams closed by physics | none — panels are cut in place | 15 declared, 11 within 45 mm |
| simulation | none | 45 frames, Cotton, `sewing_force_max 12.0` |
| bake time | — | 6.3 s (level 1) / ≈ 18 s per frame at level 2 on this host |

Seam closure after the bake, worst pair per seam (mm):

| seam | max | seam | max |
| --- | --- | --- | --- |
| side-left | 5.6 | armhole-R-front | 30.2 |
| side-right | 5.5 | armhole-R-back | 38.5 |
| shoulder-left | 7.5 | underarm-L | **98.7** |
| shoulder-right | 10.5 | underarm-R | **95.3** |
| armhole-L-front | 23.7 | trouser seams | 4.0 / 5.6 |
| armhole-L-back | 32.9 | shin wraps | 0.9 / 1.1 |
| sash | 22.8 | | |

Weld (pairs within 2.5 mm, collapsed after the bake): tunic 65/224, trousers 76/82, wraps 42/42,
sash 13/17 — **196 of 365 pairs**.

Other measured properties of the baked garment:

- chest coverage **1.00** — a frontal probe grid where the robe, not the skin, is the outermost surface
- outward-facing share **1.00** on all four objects (mirrored panels are flipped back after the bake)
- non-manifold edges **0**; the open edges are the hems, cuffs, neckline and the armpit gather
- fold relief p95: tunic 17.1 mm, trousers 14.8 mm, wraps 12.4 mm, sash 14.5 mm
- surface area: tunic 1.17 m², trousers 1.06 m²
- body surface: 25 346 vertices, 63 joints, 0 boundary and 0 non-manifold edges once the exporter's
  UV-seam vertex splits are welded by position (18 988 welded vertices; index adjacency alone reports
  12 046 rims, which are chart seams, not holes)

## Known defects (do not read this as a finished garment)

1. **The armpit does not close.** Both underarm seams stay ~95–99 mm open. The sleeve cap wraps 170°
   and is sewn to a 0.14 m armhole, so the leftover fabric gathers under a hanging arm where the
   solver cannot pull it in. It is inside the armpit and mostly hidden, but it is an open seam.
2. **The deltoid cap is exposed.** The tunic's top edge sits at the shoulder line (z = 1.405 m) and
   the shoulder itself reaches 1.42 m, so ~15 mm of skin shows above the sleeve seam.
3. **The squat pose distorts the robe.** In `cloth-squat.png` the yoke rides up over the head. The
   skinned deformation itself works (posing `LeftArm` by 1 rad moves the garment 0.70 m), so this is
   the pose/bind interaction, not a torn mesh — but the render is not shippable and is included
   because hiding it would misrepresent the experiment.
4. **The trousers penetrate the legs by up to 56 mm** at the crotch, where a leg tube has to overlap
   the pelvis. They are covered by the tunic there.
5. **The shipped bake is level 1, and level 2 measures worse.** The brief asks for level 2, so it was
   baked: 45 frames in 25 s (26 686 tunic vertices). Its seam closure is the worse of the two — 11 of
   15 seams within 45 mm, and **0 of 82 wrap pairs and 0 of 33 sash pairs welded** (level 1: 13 of 15,
    wraps 42/42 and sash 13/17 welded) at the same force cap, because the finer mesh carries more
   sewing springs per seam. Coverage is 1.00 either way. The shipped asset is the level-1 bake; run
   `--subdiv 2` to reproduce the comparison.

## Device check (Adreno 735 handset, debug host)

Built with `-Pmonk.filamentCharacter=true -Pmonk.clothCharacter=true`, installed, and driven to the
monk preset with `--es action preset --es instance monk`:

```
preset=monk skinned=5 fps=59 p95=1.61ms pen_mm=0.00 spring=4/3.03..12.94mm
frames 2580 -> 3752 over 19.5 s = 60.1 fps measured from the counter
```

`monk.clothCharacter=true` resolves the wardrobe to `appearance_monk_cloth.glb`; the installed APK
carries that entry at 5 076 464 bytes and its `BuildConfig.MONK_CLOTH_CHARACTER` is `true`, and no
appearance error was logged. The four spring chains are live on the sewn garment (3–13 mm of sash and
hem displacement). `device-readout.png` is the readout, not the garment: the debug panel covers the
figure, so this is a performance claim, not a look claim.

## Files

- `scripts/character/mpfb/cloth_patterns.py` — pattern drafting: measured sections, panels, seam table
- `scripts/character/mpfb/cloth_sew_laishan.py` — body measurement, sewing springs, bake, weld,
  weight transfer, export
- `scripts/character/mpfb/render_cloth.py` — the three preview poses
- `app/src/test/java/com/monkfitness/app/character/ClothGarmentTest.kt` — assertions on the shipped bytes
