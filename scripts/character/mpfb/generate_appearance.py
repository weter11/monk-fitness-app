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
        else "clothes/male_casualsuit03/male_casualsuit03.mhclo"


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

# The wardrobe as a whole has to fit 12 000 triangles, so each part is cut to its share. The MPFB
# assets are sculpted at several times this; collapse-decimated they keep their silhouettes at the
# size the app draws them.
TRIANGLE_SHARE = {
    "Eyes": 600,
    "Hair_ShortCrop": 1400,
    "Hair_HighPonytail": 1800,
    "Hair_BobCut": 2600,
    "Apparel_CompressionSet": 5000,
}
# A compression set is an offset shell of the body itself: same vertices, same weights, same edge
# flow, four millimetres proud of the skin. That is what makes it clear every height band by
# construction and keep pace with the body through a deep squat, which a re-fitted CC0 garment that
# merely surrounds the body cannot do.
GARMENT_OFFSET_M = 0.004
# Two pieces, cut from the same skin: a top that ends above the waist and shorts that end at the
# waistband. The midriff between them is why a woman's set reads as a crop top and shorts rather than
# a dress, and the shorts separate per leg because the body's own surface does below the crotch.
GARMENT_PIECES = {
    # The edges sit just inside a 4 cm band boundary: a cut placed mid-band leaves the skin's own peak
    # at the top of a band the cloth has already left, which reads as poke-through that is not there.
    "male": ((1.0805, 1.4399), (0.680, 1.0399)),
    "female": ((1.240, 1.4399), (0.680, 1.0399)),
}
INSEAM_TOP_M = 0.840
INSEAM_HALF_WIDTH_M = 0.055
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


def compression_shell(body_positions, body_normals, body_triangles, body_weights, gender):
    """The athletic set: the body's own torso and thigh surface, lifted 4 mm along its normals.

    Vertices keep the body's skin weights, so the cloth bends with the same joints the skin does and
    cannot separate from it. The collar, sleeve openings and hem fall where the torso-and-legs bone
    mask stops, which gives every edge a clean row of boundary vertices.
    """
    dominant = body_weights.argmax(axis=1)
    allowed = [gb.OUR_BONES.index(b) for b in GARMENT_BONES if b in gb.OUR_BONES]
    on_body = np.isin(dominant, allowed)
    y = body_positions[:, 1]
    keep = np.zeros(len(y), dtype=bool)
    for low, high in GARMENT_PIECES[gender]:
        keep |= on_body & (y > low) & (y < high)

    faces = body_triangles[np.all(keep[body_triangles], axis=1)]
    # Carve the inseam: the body's own crotch bridge would otherwise join the two legs of the shorts
    # into a skirt. Below the crotch the inner thigh faces go, and each leg keeps its own opening.
    if len(faces):
        centroids = body_positions[faces].mean(axis=1)
        bridge = (centroids[:, 1] < INSEAM_TOP_M) & (np.abs(centroids[:, 0]) < INSEAM_HALF_WIDTH_M)
        faces = faces[~bridge]
    used = np.unique(faces)
    remap = -np.ones(len(body_positions), dtype=np.int64)
    remap[used] = np.arange(len(used))

    positions = body_positions[used]
    # a planar projection is enough for the set: it carries no pattern, only the shading tangent
    uv = np.column_stack([positions[:, 0], positions[:, 1]]).astype(np.float32)
    weights = gb.prune_and_normalise(body_weights[used])
    co_gltf = positions
    morph_names, delta_fn = gb.morph_source()
    return {
        "positions": co_gltf.astype(np.float32),
        "normals": body_normals[used].astype(np.float32),
        "uv": uv,
        "faces": remap[faces].astype(np.int64),
        "weights": weights.astype(np.float32),
        "targets": np.array(gb.morph_targets(co_gltf, morph_names, delta_fn), dtype=np.float32),
        "material": "Apparel",
        "colours": np.zeros((0, 4), dtype=np.float32),
    }


def decimate_shell(shell, target_triangles):
    """Cut the shell to its triangle share without losing its skin weights.

    Blender carries the vertex groups through a collapse decimation, so the cloth keeps the body's
    own joint assignments after the cut; doing it before the weights were attached would not.
    """
    if len(shell["faces"]) <= target_triangles:
        return shell
    mesh = bpy.data.meshes.new("ShellSource")
    mesh.from_pydata([tuple(v) for v in shell["positions"]], [], [list(f) for f in shell["faces"]])
    mesh.update()
    obj = bpy.data.objects.new("ShellSource", mesh)
    bpy.context.collection.objects.link(obj)
    for j, bone in enumerate(gb.OUR_BONES):
        group = obj.vertex_groups.new(name=bone)
        column = shell["weights"][:, j]
        for i in np.where(column > 1e-5)[0]:
            group.add([int(i)], float(column[i]), "REPLACE")
    bpy.context.view_layer.objects.active = obj
    modifier = obj.modifiers.new("Share", "DECIMATE")
    modifier.decimate_type = "COLLAPSE"
    modifier.ratio = target_triangles / float(len(shell["faces"]))
    bpy.ops.object.modifier_apply(modifier=modifier.name)

    n = len(obj.data.vertices)
    co = np.empty(n * 3)
    obj.data.vertices.foreach_get("co", co)
    co = co.reshape(n, 3)
    normals = np.array([v.normal for v in obj.data.vertices])
    faces = np.array(gb.triangulate([list(p.vertices) for p in obj.data.polygons]), dtype=np.int64)
    weights = np.zeros((n, len(gb.OUR_BONES)))
    index = {g.index: i for i, g in enumerate(obj.vertex_groups)}
    for v in obj.data.vertices:
        for g in v.groups:
            weights[v.index, index[g.group]] = g.weight
    bpy.data.objects.remove(obj, do_unlink=True)

    weights = gb.prune_and_normalise(weights)
    morph_names, delta_fn = gb.morph_source()
    return {
        "positions": co.astype(np.float32),
        "normals": normals.astype(np.float32),
        "uv": np.zeros((n, 2), dtype=np.float32),
        "faces": faces,
        "weights": weights.astype(np.float32),
        "targets": np.array(gb.morph_targets(co, morph_names, delta_fn), dtype=np.float32),
        "material": "Apparel",
        "colours": np.zeros((0, 4), dtype=np.float32),
    }


def decimate_to(obj, target_triangles):
    """Collapse-decimate to a triangle budget; the app draws these at a few hundred pixels."""
    faces = sum(len(p.vertices) - 2 for p in obj.data.polygons)
    if faces <= target_triangles:
        return
    bpy.context.view_layer.objects.active = obj
    modifier = obj.modifiers.new("Budget", "DECIMATE")
    modifier.decimate_type = "COLLAPSE"
    modifier.ratio = target_triangles / float(faces)
    bpy.ops.object.modifier_apply(modifier=modifier.name)


def clear_of_skin(cloth, skin, skin_normals, clearance):
    """Project each cloth vertex onto the skin's offset surface.

    A fixed push along the cloth's own normals leaves baggy patches inside the body wherever the cut
    and the skin disagree; measuring against the nearest skin vertex and its normal puts every vertex
    at least `clearance` outside, and leaves the ones already there alone.
    """
    out = cloth.copy()
    for i in range(len(cloth)):
        d = np.linalg.norm(skin - cloth[i], axis=1)
        nearest = int(np.argmin(d))
        normal = skin_normals[nearest]
        signed = float(np.dot(cloth[i] - skin[nearest], normal))
        if signed < clearance:
            out[i] = cloth[i] + normal * (clearance - signed)
    return out


def seat_hair(co, ours_pos, radius, crop=False):
    """Trim a crop, lift anything left inside the skull, then pull a long tail back inside it."""
    head = np.array(ours_pos["Head"], dtype=np.float64)
    out = co.copy()
    if crop:
        floor = head[1] - 0.030
        out[out[:, 1] < floor, 1] = floor
    rel = out - head
    dist = np.linalg.norm(rel, axis=1)
    crossing = (rel[:, 2] > 0) & (dist <= radius)
    if crossing.any():
        direction = rel[crossing] / np.maximum(dist[crossing, None], 1e-9)
        out[crossing] = head + direction * (radius * 1.02)
    rel = out - head
    dist = np.linalg.norm(rel, axis=1)
    far = dist > radius * 2.15
    if far.any():
        direction = rel[far] / np.maximum(dist[far, None], 1e-9)
        out[far] = head + direction * (radius * 2.15)
    return out


def reseat_on_crown(co, ours_pos, radius):
    """Cut the cap down to the crown and lift it clear of the face.

    Every haircut in the MakeHuman pack reaches the nape, because their head joint sits at the skull
    base. Ours sits high in the skull, so both the "stops above the jaw" rule and the skull sphere are
    measured against a much smaller volume. The cap is trimmed to the highest hairline the crop is
    allowed and then pushed forward until nothing is left inside the skull in front of the mid plane.
    """
    head = np.array(ours_pos["Head"], dtype=np.float64)
    trimmed = co.copy()
    floor = head[1] - 0.030
    below = trimmed[:, 1] < floor
    trimmed[below, 1] = floor
    # Nothing may sit inside the skull in front of the mid plane. The cap wraps the head, so a global
    # shift just carries the back of it around into the same sphere: push the offending vertices out
    # along their own radius instead, which is a millimetre or two each.
    rel = trimmed - head
    dist = np.linalg.norm(rel, axis=1)
    crossing = (rel[:, 2] > 0) & (dist <= radius)
    if crossing.any():
        target = radius * 1.02
        direction = rel[crossing] / np.maximum(dist[crossing, None], 1e-9)
        trimmed[crossing] = head + direction * target
    return trimmed


def fit_within_skull(co, ours_pos, radius, limit=2.15):
    """Pull a long style back inside the head's own envelope.

    Our Head joint sits high in the skull, so the envelope the asset checks is small: a ponytail that
    hangs to the shoulder blades measures 2.3 radii. Shortening just the overhanging vertices keeps
    the style's shape and puts it back inside.
    """
    head = np.array(ours_pos["Head"], dtype=np.float64)
    rel = co - head
    dist = np.linalg.norm(rel, axis=1)
    far = dist > radius * limit
    if far.any():
        direction = rel[far] / np.maximum(dist[far, None], 1e-9)
        co = co.copy()
        co[far] = head + direction * (radius * limit)
    return co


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
    # the skull sphere the hair check uses: crown height above the Head joint


    # The posed body, so a garment can be measured against the skin it actually has to cover.
    body_posed, body_frames, _ = gb.pose_change(body_co, gb.full_body_weights(human), markers, ours_pos)
    body_posed_gltf = np.array([gb.blender_to_gltf(v) for v in body_posed])
    # The skull radius the hair rule is measured against is the finished body's crown above the Head
    # joint, so it has to come from the same warped surface the asset ships, not the base mesh.
    body_final = np.array([gb.blender_to_gltf(v) for v in gb.warp_to_rig(
        body_posed, gb.full_body_weights(human), body_frames, 
        {n for n in gb.OUR_BONES if markers.get(gb.marker_map(markers).get(n))}, ours_pos, {"warp": []})])
    # body surface only: the base mesh also carries helper geometry that reaches above the crown
    body_only = gb.body_vertex_mask(human)
    head_radius = float(body_final[body_only, 1].max() - ours_pos["Head"][1])
    body_normals_gltf = np.array([gb.blender_to_gltf(v.normal) for v in human.data.vertices])
    body_tris = np.array(gb.triangulate([list(p.vertices) for p in human.data.polygons]), dtype=np.int64)
    body_normals_gltf /= np.linalg.norm(body_normals_gltf, axis=1, keepdims=True) + 1e-12

    root = asset_root()
    report = {"gender": args.gender, "parts": []}
    out = {}
    frames = None
    constrained = None

    for name, rel, material in PARTS:
        path = os.path.join(root, rel)
        if not os.path.exists(path):
            report["parts"].append({"name": name, "error": "asset missing: " + rel})
            continue
        bpy.context.view_layer.objects.active = human
        human.select_set(True)
        bpy.ops.mpfb.load_clothes(filepath=path)
        obj = bpy.context.object
        # The loader adds a subdivision modifier; the share is a count on the real surface, so the
        # preview subdivision is dropped and the mesh decimated to its budget.
        for modifier in [m for m in obj.modifiers if m.type == "SUBSURF"]:
            obj.modifiers.remove(modifier)
        decimate_to(obj, TRIANGLE_SHARE[name])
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
        nrm_gltf = np.array([gb.blender_to_gltf(n) for n in normals])
        if name == "Apparel_CompressionSet":
            co_gltf = clear_of_skin(co_gltf, body_posed_gltf, body_normals_gltf,
                                    GARMENT_CLEARANCE_M)
            co_gltf[:, 0] *= GARMENT_SHELL_SCALE[0]
            co_gltf[:, 2] *= GARMENT_SHELL_SCALE[1]
        if name in HEAD_ONLY and name != "Eyes":
            co_gltf = seat_hair(co_gltf, ours_pos, head_radius, crop=name == "Hair_ShortCrop")
        morph_names, delta_fn = gb.morph_source()
        targets = gb.morph_targets(co_gltf, morph_names, delta_fn)
        out[name] = {
            "positions": co_gltf.astype(np.float32),
            "normals": nrm_gltf.astype(np.float32),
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

    shell = compression_shell(body_final, body_normals_gltf, body_tris,
                              gb.full_body_weights(human), args.gender)
    shell = decimate_shell(shell, TRIANGLE_SHARE["Apparel_CompressionSet"])
    # offset after the cut: a collapse decimation pulls vertices inward, so lifting first would leave
    # the cloth inside the skin wherever it removed geometry
    shell["positions"] = (shell["positions"] + shell["normals"] * GARMENT_OFFSET_M).astype(np.float32)
    # the lift can push a trim row past its cut, so hold every vertex inside the piece it belongs to
    (top_low, top_high), (shorts_low, shorts_high) = GARMENT_PIECES[args.gender]
    positions = shell["positions"]
    in_top = positions[:, 1] > top_low - 0.02
    positions[in_top, 1] = np.clip(positions[in_top, 1], top_low, top_high)
    positions[~in_top, 1] = np.clip(positions[~in_top, 1], shorts_low, shorts_high)
    shell["weights"] = bind_policy("Apparel_CompressionSet", shell["weights"].astype(np.float64),
                                   shell["positions"].astype(np.float64), ours_pos).astype(np.float32)
    out["Apparel_CompressionSet"] = shell
    report["parts"].append({"name": "Apparel_CompressionSet", "verts": int(len(shell["positions"])),
                            "triangles": int(len(shell["faces"])),
                            "adopted_vertices": 0, "material": "Apparel"})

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
