#!/usr/bin/env python3
"""Re-fit the five appearance parts (eyes, three haircuts, garment) onto the new MPFB body.

The parts are MakeHuman's own CC0 assets, loaded through MPFB's MHCLO loader so they are fitted to
the same base mesh the body came from, then carried through the identical pose change and joint
offsets the body got. A part that skipped those steps would keep the A-pose's arm and hip positions
while the body moved, which is how a garment ends up hanging off a shoulder.

    blender --background --factory-startup --python scripts/character/mpfb/generate_appearance.py -- \
        --gender female --out /tmp/female_appearance.npz --report /tmp/fa.json
"""

import argparse
import json
import os
import sys

import bpy
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import generate_body as gb  # noqa: E402

PARTS = [
    ("Eyes", "eyes/high-poly/high-poly.mhclo", "Eye"),
    ("Hair_ShortCrop", "hair/short02/short02.mhclo", "Hair"),
    ("Hair_HighPonytail", "hair/ponytail01/ponytail01.mhclo", "Hair"),
    ("Hair_BobCut", "hair/bob01/bob01.mhclo", "Hair"),
]


def asset_root():
    from bl_ext.user_default.mpfb.services.locationservice import LocationService
    return LocationService.get_user_data()


def garment_for(gender):
    # A fitted athletic set per body: MPFB's only sports cut is the female one, so the male uses the
    # tightest casual set the CC0 pack carries rather than wearing a female silhouette.
    return "clothes/female_sportsuit01/female_sportsuit01.mhclo" if gender == "female" \
        else "clothes/male_casualsuit01/male_casualsuit01.mhclo"


def object_arrays(obj):
    mesh = obj.data
    n = len(mesh.vertices)
    co = np.empty(n * 3)
    mesh.vertices.foreach_get("co", co)
    mw = np.array(obj.matrix_world, dtype=np.float64)
    co = co.reshape(n, 3) @ mw[:3, :3].T + mw[:3, 3]
    faces = [list(p.vertices) for p in mesh.polygons]
    uv_layer = mesh.uv_layers.active
    uv = np.zeros((n, 2))
    if uv_layer is not None:
        seen = np.zeros(n, dtype=bool)
        for poly in mesh.polygons:
            for li in poly.loop_indices:
                vi = mesh.loops[li].vertex_index
                if not seen[vi]:
                    uv[vi] = uv_layer.data[li].uv
                    seen[vi] = True
    normals = np.array([v.normal for v in mesh.vertices], dtype=np.float64)
    return co, faces, uv, normals


def weights_for(obj):
    """MPFB interpolated the part's weights onto the rig; fold them into our 34 bones."""
    W = np.zeros((len(obj.data.vertices), len(gb.OUR_BONES)), dtype=np.float64)
    our_index = {n: i for i, n in enumerate(gb.OUR_BONES)}
    source = {s: ours for ours, sources in gb.MH_SOURCES.items() for s in sources}
    groups = {g.index: g.name.split(":")[-1] for g in obj.vertex_groups}
    for v in obj.data.vertices:
        for g in v.groups:
            bone = groups.get(g.group)
            ours = source.get(bone) if bone else None
            if ours:
                W[v.index, our_index[ours]] += g.weight
    return W


HEAD_ONLY = ("Eyes", "Hair_ShortCrop", "Hair_HighPonytail", "Hair_BobCut")
GARMENT_BONES = ("Hips", "Spine", "Chest", "Neck",
                 "LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg")


def bind_policy(part, W, co, ours_pos):
    """What each part is allowed to ride.

    Hair and eyes bind the Head joint alone — a style that bent with the neck would shear on every
    nodding pose. The garment rides the torso and the legs only: an arm-weighted sleeve swings with
    the arm it was cut for, which on this body is not the arm it hangs beside.
    """
    if part in HEAD_ONLY:
        W = np.zeros_like(W)
        W[:, gb.OUR_BONES.index("Head")] = 1.0
        return W
    allowed = [gb.OUR_BONES.index(b) for b in GARMENT_BONES if b in gb.OUR_BONES]
    mask = np.zeros(W.shape[1])
    mask[allowed] = 1.0
    W = W * mask
    empty = np.where(W.sum(axis=1) <= 1e-9)[0]
    if len(empty):
        heads = np.array([np.array(gb.gltf_to_blender(ours_pos[b])) for b in GARMENT_BONES])
        for r in empty:
            W[r, allowed[int(np.argmin(np.linalg.norm(heads - co[r], axis=1)))]] = 1.0
    return W


def main():
    argv = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else []
    ap = argparse.ArgumentParser()
    ap.add_argument("--gender", choices=["male", "female"], required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--report", required=True)
    args = ap.parse_args(argv)

    # factory settings first: it unregisters add-ons, so enabling MPFB before it would leave the
    # MHCLO loader operators missing.
    bpy.ops.wm.read_factory_settings(use_empty=True)
    bpy.ops.preferences.addon_enable(module="bl_ext.user_default.mpfb")

    human = gb.create_human(gb.PRESETS[args.gender])
    gb.add_rig(human)
    body_co = gb.mesh_world_coords(human)
    markers = gb.read_joint_markers(human, body_co)
    ours_pos = gb.joint_positions()
    bpy.context.view_layer.objects.active = human
    human.select_set(True)

    root = asset_root()
    report = {"gender": args.gender, "parts": []}
    out = {}
    frames = None
    constrained = None

    for name, rel, material in PARTS + [("Apparel_CompressionSet", garment_for(args.gender), "Apparel")]:
        path = os.path.join(root, rel)
        if not os.path.exists(path):
            report["parts"].append({"name": name, "error": "asset missing: " + rel})
            continue
        bpy.context.view_layer.objects.active = human
        human.select_set(True)
        bpy.ops.mpfb.load_clothes(filepath=path)
        obj = bpy.context.object
        co, faces, uv, normals = object_arrays(obj)
        W = weights_for(obj)
        if frames is None:
            # The body's frames define the shared rest pose; every part rides the same one.
            _, frames, _ = gb.pose_change(body_co, gb.full_body_weights(human), markers, ours_pos)
            constrained = {n for n in gb.OUR_BONES if markers.get(gb.marker_map(markers).get(n))}
        W, adopted = gb.grow_unweighted(W, co, ours_pos)
        W = bind_policy(name, W, co, ours_pos)
        W = gb.prune_and_normalise(W)
        posed, _ = gb.pose_change(co, W, markers, ours_pos, frames=frames)
        moved = gb.warp_to_rig(posed, W, frames, constrained, ours_pos, {"warp": []})

        co_gltf = np.array([gb.blender_to_gltf(v) for v in moved])
        morph_names, delta_fn = gb.morph_source()
        targets = gb.morph_targets(co_gltf, morph_names, delta_fn)
        out[name] = {
            "positions": co_gltf.astype(np.float32),
            "normals": np.array([gb.blender_to_gltf(n) for n in normals], dtype=np.float32),
            "uv": uv.astype(np.float32),
            "faces": np.array(gb.triangulate(faces), dtype=np.int64),
            "weights": W.astype(np.float32),
            "targets": np.array(targets, dtype=np.float32),
            "material": material,
            "colours": (np.tile(np.array([1.0, 1.0, 1.0, 1.0], dtype=np.float32), (len(co), 1))
                        if name == "Eyes" else np.zeros((0, 4), dtype=np.float32)),
        }
        report["parts"].append({"name": name, "verts": int(len(co)),
                                "triangles": int(sum(len(f) - 2 for f in faces)),
                                "adopted_vertices": adopted,
                                "material": material})
        bpy.data.objects.remove(obj, do_unlink=True)

    np.savez_compressed(args.out,
                        bone_names=np.array(gb.OUR_BONES),
                        morph_names=np.array(gb.morph_source()[0]),
                        **{f"part_{k}_{f}": v for k, part in out.items() for f, v in part.items()}
                        if False else {},
                        **{f"{k}__{f}": np.array(v) if isinstance(v, str) else v
                           for k, part in out.items() for f, v in part.items()})
    report["bytes"] = int(os.path.getsize(args.out))
    with open(args.report, "w") as fh:
        json.dump(report, fh, indent=1)
    print("APPEARANCE " + json.dumps(report))


if __name__ == "__main__":
    main()
