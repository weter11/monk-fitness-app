#!/usr/bin/env python3
"""Build the appearance GLB (eyes, three haircuts, garment) from what generate_appearance.py dumped.

One skin, five sibling mesh nodes — the shape the app already reads: every part binds the body's own
thirty-four joint palette, so a style change is a visibility swap inside one asset, never a second rig.
"""

import argparse
import json
import os
import struct
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from export_glb import (SHOULDER_METRES, SKIN_ORDER, Buffer, bones_for,  # noqa: E402
                        joint_positions, table_for)

from character_constants import ARM_ABDUCTION_DEGREES, APPAREL, CORNEA, EYE, HAIR, SHEEN  # noqa: E402
from knit_texture import TEX_SIZE, hem_bands, knit_maps, png_bytes as knit_png  # noqa: E402

# The eye chart's v axis starts at the pupil (0.0) and reaches the white sclera at 1.0. Everything
# forward of the limbus uses the first 0.231 of the chart, so those faces belong to the textured
# sclera primitive; the cornea may only duplicate them as a clear shell.
CORNEA_UV_LIMIT = 0.231
CORNEA_ALPHA = 0.15
# Where the cornea's own UVs point once it is a shell: the white back of the chart, never the iris.
CORNEA_BLANK_UV = (0.5, 0.98)

# Every factor below is stated once in character_materials.json and read through
# character_constants.py. The Kotlin runtime reads the same factors back off the authored GLB.
MATERIALS = {
    "Eye": {**EYE, "texture": True},
    "Cornea": {**CORNEA, "texture": False, "alphaMode": "BLEND",
               "clearcoat": {"clearCoatFactor": CORNEA["clearcoat"]},
               "baseColor": [*CORNEA["baseColor"][:3], CORNEA_ALPHA]},
    "Hair": dict(HAIR),
    "Apparel": dict(APPAREL),
}


def appearance_bones(gender):
    """The body's own bind: the same arm abduction, shoulder, neck and head pivots as
    `humanoid_{gender}_athletic.glb`, so the runtime's body palette answers the appearance skin
    exactly — every rest joint coincides, with no forearm or hand offset to absorb.
    """
    return bones_for(ARM_ABDUCTION_DEGREES, table_for(gender), shoulder=SHOULDER_METRES[gender])


# 512 is enough for an iris that covers 13% of the chart and keeps the asset under a megabyte.
EYE_SIZE = 512


def eyeball_uv(positions):
    """The spherical chart the iris atlas is painted in, one chart per eyeball.

    The two eyes are separated by which side of the midline they sit on, and each gets the pole at its
    own centre, so neither is stretched by a shared origin.
    """
    from build_monk_assets import sphere_uv
    uv = np.zeros((len(positions), 2), np.float32)
    for side in (-1.0, 1.0):
        mask = positions[:, 0] * side > 0.0
        if not mask.any():
            continue
        centre = positions[mask].mean(axis=0)
        uv[mask] = sphere_uv(positions[mask].astype(np.float64), centre)[0]
    return uv


def build(npz_path, out_path, gender="male"):
    # Imported here, not at module scope: build_monk_assets imports this module for its tangent
    # helper, and the iris painter lives there.
    from build_monk_assets import build_eye_texture, png_bytes, sphere_uv
    d = np.load(npz_path, allow_pickle=True)
    names = list(d["bone_names"])
    bones = appearance_bones(gender)
    contract = [b[0] for b in bones]
    assert set(names) <= set(contract), "bone order drifted from the contract"
    assert names == [n for n in contract if n in set(names)], "bone order drifted from the contract"
    morph_names = [str(x) for x in d["morph_names"]]

    parts = []
    for key in d.files:
        if "__" not in key or not key.endswith("__positions"):
            continue
        parts.append(key.split("__")[0])
    parts = sorted(set(parts))

    buf = Buffer()
    meshes = []
    eye_stats = {}
    for part in parts:
        pos = d[f"{part}__positions"].astype(np.float32)
        nrm = d[f"{part}__normals"].astype(np.float32)
        uv = d[f"{part}__uv"].astype(np.float32)
        faces = d[f"{part}__faces"].astype(np.int64)
        weights = d[f"{part}__weights"].astype(np.float64)
        targets = d[f"{part}__targets"].astype(np.float32)
        material = str(d[f"{part}__material"])
        if part == "Eyes":
            # A blank white sphere reads as a marble. The eyeball is re-cut onto the spherical chart
            # the iris atlas is painted in: u is longitude, v runs from the forward pole back.
            uv = eyeball_uv(pos)

        remap = np.array([SKIN_ORDER.index(n) for n in names])
        order = np.argsort(-weights, axis=1)[:, :4]
        joints = np.zeros((len(pos), 4), dtype=np.uint8)
        trimmed = np.zeros((len(pos), 4))
        for k in range(4):
            joints[:, k] = remap[order[:, k]]
            trimmed[:, k] = np.take_along_axis(weights, order[:, k:k + 1], axis=1)[:, 0]
        total = trimmed.sum(axis=1, keepdims=True)
        total[total <= 1e-9] = 1.0
        trimmed /= total

        tangent, handedness = tangents_from_uv(pos, nrm, uv, faces)
        pos_acc = buf.add(pos, 5126, "VEC3", len(pos), 34962, pos.min(axis=0), pos.max(axis=0))
        nrm_acc = buf.add(nrm, 5126, "VEC3", len(pos), 34962)
        uv_acc = buf.add(uv, 5126, "VEC2", len(pos), 34962)
        jnt_acc = buf.add(joints, 5121, "VEC4", len(pos), 34962)
        wgt_acc = buf.add(trimmed.astype(np.float32), 5126, "VEC4", len(pos), 34962)
        idx_acc = buf.add(faces.reshape(-1).astype(np.uint16), 5123, "SCALAR", len(faces) * 3, 34963)
        tan_acc = buf.add(np.column_stack([tangent, handedness]).astype(np.float32),
                          5126, "VEC4", len(pos), 34962)
        attributes = {"POSITION": pos_acc, "NORMAL": nrm_acc, "TEXCOORD_0": uv_acc,
                      "TANGENT": tan_acc, "JOINTS_0": jnt_acc, "WEIGHTS_0": wgt_acc}
        colours = d[f"{part}__colours"]
        if colours.size:
            attributes["COLOR_0"] = buf.add(np.clip(colours * 255.0, 0, 255).astype(np.uint8),
                                            5121, "VEC4", len(pos), 34962)
            buf.accessors[-1]["normalized"] = True
        primitives = []
        if part == "Eyes":
            # The painted iris lives at the forward pole of this chart, so the textured primitive
            # owns EVERY face and the cornea only duplicates the forward cap as a clear shell. A
            # cornea that owned the cap was opaque and drew a white eye over the iris.
            tris = faces.reshape(-1, 3)
            tri_v = uv[tris][:, :, 1].mean(axis=1) if tris.size else np.zeros(0, np.float32)
            for material_name, mask in (("Eye", np.ones(len(tris), bool)),
                                        ("Cornea", tri_v < CORNEA_UV_LIMIT)):
                chosen = tris[mask]
                if not len(chosen):
                    continue
                prim_attributes = attributes
                if material_name == "Cornea":
                    blank = np.tile(np.array(CORNEA_BLANK_UV, np.float32), (len(pos), 1))
                    blank_acc = buf.add(blank, 5126, "VEC2", len(pos), 34962)
                    prim_attributes = {**attributes, "TEXCOORD_0": blank_acc}
                acc = buf.add(chosen.reshape(-1).astype(np.uint16), 5123, "SCALAR",
                              chosen.reshape(-1).size, 34963)
                primitives.append({"attributes": prim_attributes, "indices": acc,
                                   "material": list(MATERIALS).index(material_name), "mode": 4})
            eye_stats = {"irisTriangles": int((tri_v < 0.158).sum()),
                         "irisOnTexturedEye": int((tri_v < 0.158).sum()),
                         "corneaTriangles": int((tri_v < CORNEA_UV_LIMIT).sum())}
        else:
            primitives.append({"attributes": attributes, "indices": idx_acc,
                               "material": list(MATERIALS).index(material), "mode": 4})
        targets_out = []
        for k in range(len(morph_names)):
            delta = targets[k].astype(np.float32)
            acc = buf.add(delta, 5126, "VEC3", len(pos), 34962, delta.min(axis=0), delta.max(axis=0))
            targets_out.append({"POSITION": acc})
        for prim in primitives:
            prim["targets"] = targets_out
        meshes.append({"name": part, "weights": [0.0] * len(morph_names),
                       "extras": {"targetNames": morph_names}, "primitives": primitives})

    # The iris atlas, embedded once and referenced by the Eye material.
    iris_png = png_bytes(build_eye_texture(EYE_SIZE))
    while len(buf.data) % 4:
        buf.data.append(0)
    iris_offset = len(buf.data)
    buf.data.extend(iris_png)
    iris_view = len(buf.views)
    buf.views.append({"buffer": 0, "byteOffset": iris_offset, "byteLength": len(iris_png)})

    # The ribbed-knit atlas: albedo, tangent-space normal and ORM for the compression set.
    knit_views = []
    knit_stats = {}
    if "Apparel_CompressionSet" in parts:
        garment_pos = d["Apparel_CompressionSet__positions"].astype(np.float64)
        garment_uv = d["Apparel_CompressionSet__uv"].astype(np.float64)
        bands = hem_bands(garment_pos, garment_uv)
        albedo_img, normal_img, orm_img = knit_maps(TEX_SIZE, bands)
        for img in (albedo_img, normal_img, orm_img):
            payload = knit_png(img)
            while len(buf.data) % 4:
                buf.data.append(0)
            offset = len(buf.data)
            buf.data.extend(payload)
            view_index = len(buf.views)
            buf.views.append({"buffer": 0, "byteOffset": offset, "byteLength": len(payload)})
            knit_views.append(view_index)
        knit_stats = {"knitTextures": [TEX_SIZE, TEX_SIZE], "knitHemBands": len(bands)}

    pos_of = joint_positions(bones)
    nodes = []
    index_of = {}

    def add_joint(i, parent_xyz):
        name, _parent, _off = bones[i]
        x, y, z = pos_of[name]
        node = {"name": name, "translation": [round(x - parent_xyz[0], 6),
                                              round(y - parent_xyz[1], 6),
                                              round(z - parent_xyz[2], 6)]}
        nodes.append(node)
        here = len(nodes) - 1
        index_of[name] = here
        kids = [add_joint(c, (x, y, z)) for c in range(len(bones)) if bones[c][1] == name]
        if kids:
            node["children"] = kids
        return here

    armature_index = len(nodes)
    nodes.append({"name": "Armature"})
    hips = add_joint(0, (0.0, 0.0, 0.0))
    nodes[armature_index]["children"] = [hips]

    part_nodes = []
    for i, mesh in enumerate(meshes):
        part_nodes.append(len(nodes))
        nodes.append({"name": mesh["name"], "mesh": i, "skin": 0})

    ibm = []
    for name in SKIN_ORDER:
        x, y, z = pos_of[name]
        ibm.extend([1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, -x, -y, -z, 1.0])
    ibm_acc = buf.add(np.array(ibm, dtype=np.float32), 5126, "MAT4", len(SKIN_ORDER))

    while len(buf.data) % 4:
        buf.data.append(0)

    def material_json(k, v):
        if k == "Apparel" and knit_views:
            pbr = {"baseColorTexture": {"index": 1},
                   "metallicRoughnessTexture": {"index": 3},
                   "metallicFactor": 0.0,
                   "roughnessFactor": v["roughness"]}
        else:
            pbr = {**(v["baseColor"] and {"baseColorFactor": v["baseColor"]}),
                   **({"baseColorTexture": {"index": 0}} if v.get("texture") else {}),
                   "metallicFactor": v["metallic"],
                   "roughnessFactor": v["roughness"]}
        extensions = {}
        if "clearcoat" in v:
            extensions["KHR_materials_clearcoat"] = v["clearcoat"]
        if k == "Apparel":
            extensions["KHR_materials_sheen"] = {
                "sheenColorFactor": SHEEN["color"],
                "sheenRoughnessFactor": SHEEN["roughness"]}
        out = {"name": k, "pbrMetallicRoughness": pbr, "extensions": extensions}
        if k == "Apparel" and knit_views:
            out["doubleSided"] = True
            # glTF 2.0 places normalTexture at material top level; AppearanceAsset reads it there.
            out["normalTexture"] = {"index": 2}
        if v.get("alphaMode"):
            out["alphaMode"] = v["alphaMode"]
        return out

    gltf = {
        "asset": {"version": "2.0",
                  "generator": "monk-fitness mpfb appearance generator (MPFB2 CC0 assets)",
                  "copyright": "MPFB2/MakeHuman CC0 assets; generated for the Monk Fitness runtime."},
        "scene": 0,
        "scenes": [{"name": "Appearance", "nodes": [armature_index] + part_nodes}],
        "nodes": nodes,
        "skins": [{"name": "MonkSkin", "joints": [index_of[n] for n in SKIN_ORDER],
                   "inverseBindMatrices": ibm_acc, "skeleton": hips}],
        "meshes": meshes,
        "materials": [material_json(k, v) for k, v in MATERIALS.items()],
        "textures": [{"sampler": 0, "source": 0},
                     *([{"sampler": 0, "source": i + 1} for i in range(len(knit_views))])],
        "samplers": [{"magFilter": 9729, "minFilter": 9987, "wrapS": 10497, "wrapT": 33071}],
        "images": [{"bufferView": iris_view, "mimeType": "image/png"},
                   *[{"bufferView": view, "mimeType": "image/png"} for view in knit_views]],
        "extensionsUsed": ["KHR_materials_clearcoat", "KHR_materials_sheen"],
        "accessors": buf.accessors,
        "bufferViews": buf.views,
        "buffers": [{"byteLength": len(buf.data)}],
    }

    # Dedicated image views must never alias an accessor view (PR-1 eye regression).
    _acc_views = {a.get("bufferView") for a in gltf.get("accessors", []) if "bufferView" in a}
    for _image in gltf.get("images", []):
        assert _image["bufferView"] not in _acc_views, "image bufferView aliases an accessor"
    gltf_bytes = json.dumps(gltf, separators=(",", ":")).encode()
    while len(gltf_bytes) % 4:
        gltf_bytes += b" "
    total = 12 + 8 + len(gltf_bytes) + 8 + len(buf.data)
    with open(out_path, "wb") as fh:
        fh.write(struct.pack("<III", 0x46546C67, 2, total))
        fh.write(struct.pack("<II", len(gltf_bytes), 0x4E4F534A))
        fh.write(gltf_bytes)
        fh.write(struct.pack("<II", len(buf.data), 0x004E4942))
        fh.write(buf.data)

    return {"parts": [m["name"] for m in meshes],
            "triangles": int(sum(len(d[f"{p}__faces"]) for p in parts)),
            "joints": len(bones),
            "pivots": {n: [round(c, 4) for c in pos_of[n]] for n in ("LeftArm", "Neck", "Head")},
            **eye_stats, **knit_stats,
            "bytes": os.path.getsize(out_path)}


def tangents_from_uv(pos, nrm, uv, faces):
    """Per-vertex tangents for the wardrobe's textured materials.

    The skin ships none: the body's attribute set is frozen by the X-ray contract. Hair, eyes and the
    garment are shaded with a normal map, so their materials ask Filament for TANGENT and a part that
    arrives without one cannot be bound at all.
    """
    tangent = np.zeros_like(pos)
    bitangent = np.zeros_like(pos)
    for tri in faces:
        i, j, k = int(tri[0]), int(tri[1]), int(tri[2])
        edge1 = pos[j] - pos[i]
        edge2 = pos[k] - pos[i]
        duv1 = uv[j] - uv[i]
        duv2 = uv[k] - uv[i]
        determinant = duv1[0] * duv2[1] - duv1[1] * duv2[0]
        if abs(determinant) < 1e-12:
            continue
        scale = 1.0 / determinant
        delta = (edge1 * duv2[1] - edge2 * duv1[1]) * scale
        tangent[i] += delta
        tangent[j] += delta
        tangent[k] += delta
        side = (edge2 * duv1[0] - edge1 * duv2[0]) * scale
        bitangent[i] += side
        bitangent[j] += side
        bitangent[k] += side

    length = np.linalg.norm(tangent, axis=1, keepdims=True)
    degenerate = length[:, 0] < 1e-9
    tangent = np.divide(tangent, np.where(length < 1e-9, 1.0, length))
    if degenerate.any():
        # no usable UV gradient there: any vector square to the normal will shade the same
        fallback = np.cross(nrm[degenerate], np.array([0.0, 0.0, 1.0]))
        weak = np.linalg.norm(fallback, axis=1) < 1e-6
        fallback[weak] = np.cross(nrm[degenerate][weak], np.array([0.0, 1.0, 0.0]))
        tangent[degenerate] = fallback / np.maximum(np.linalg.norm(fallback, axis=1, keepdims=True), 1e-9)

    tangent -= nrm * np.sum(tangent * nrm, axis=1, keepdims=True)
    tangent /= np.maximum(np.linalg.norm(tangent, axis=1, keepdims=True), 1e-9)
    handedness = np.where(np.sum(np.cross(nrm, tangent) * bitangent, axis=1) < 0.0, -1.0, 1.0)
    return tangent, handedness


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--npz", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--report", required=True)
    ap.add_argument("--gender", choices=("male", "female"), default="male")
    a = ap.parse_args()
    report = build(a.npz, a.out, a.gender)
    with open(a.report, "w") as fh:
        json.dump(report, fh, indent=1)
    print("APPEARANCE_GLB " + json.dumps(report))


if __name__ == "__main__":
    main()
