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
from export_glb import BONES, SKIN_ORDER, Buffer, joint_positions  # noqa: E402

MATERIALS = {
    "Eye": {"baseColor": [0.92, 0.90, 0.88, 1.0], "roughness": 0.28},
    # The cornea is a clear coat over the sclera, so it is glossier and carries the coat extension.
    "Cornea": {"baseColor": [0.96, 0.96, 0.97, 1.0], "roughness": 0.06,
               "clearcoat": {"clearCoatFactor": 1.0}},
    "Hair": {"baseColor": [0.09, 0.06, 0.04, 1.0], "roughness": 0.38},
    "Apparel": {"baseColor": [0.13, 0.14, 0.16, 1.0], "roughness": 0.62},
}


def build(npz_path, out_path):
    d = np.load(npz_path, allow_pickle=True)
    names = list(d["bone_names"])
    assert names == [b[0] for b in BONES], "bone order drifted from the contract"
    morph_names = [str(x) for x in d["morph_names"]]

    parts = []
    for key in d.files:
        if "__" not in key or not key.endswith("__positions"):
            continue
        parts.append(key.split("__")[0])
    parts = sorted(set(parts))

    buf = Buffer()
    meshes = []
    for part in parts:
        pos = d[f"{part}__positions"].astype(np.float32)
        nrm = d[f"{part}__normals"].astype(np.float32)
        uv = d[f"{part}__uv"].astype(np.float32)
        faces = d[f"{part}__faces"].astype(np.int64)
        weights = d[f"{part}__weights"].astype(np.float64)
        targets = d[f"{part}__targets"].astype(np.float32)
        material = str(d[f"{part}__material"])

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

        pos_acc = buf.add(pos, 5126, "VEC3", len(pos), 34962, pos.min(axis=0), pos.max(axis=0))
        nrm_acc = buf.add(nrm, 5126, "VEC3", len(pos), 34962)
        uv_acc = buf.add(uv, 5126, "VEC2", len(pos), 34962)
        jnt_acc = buf.add(joints, 5121, "VEC4", len(pos), 34962)
        wgt_acc = buf.add(trimmed.astype(np.float32), 5126, "VEC4", len(pos), 34962)
        idx_acc = buf.add(faces.reshape(-1).astype(np.uint16), 5123, "SCALAR", len(faces) * 3, 34963)
        attributes = {"POSITION": pos_acc, "NORMAL": nrm_acc, "TEXCOORD_0": uv_acc,
                      "JOINTS_0": jnt_acc, "WEIGHTS_0": wgt_acc}
        colours = d[f"{part}__colours"]
        if colours.size:
            attributes["COLOR_0"] = buf.add(np.clip(colours * 255.0, 0, 255).astype(np.uint8),
                                            5121, "VEC4", len(pos), 34962)
            buf.accessors[-1]["normalized"] = True
        primitives = []
        if part == "Eyes":
            # Two primitives off one vertex buffer: the forward-facing cap is the cornea.
            tris = faces.reshape(-1, 3)
            face_normals = nrm[tris].mean(axis=1) if tris.size else np.zeros((0, 3))
            cornea = face_normals[:, 2] > 0.4
            for material_name, mask in (("Eye", ~cornea), ("Cornea", cornea)):
                chosen = tris[mask]
                if not len(chosen):
                    continue
                acc = buf.add(chosen.reshape(-1).astype(np.uint16), 5123, "SCALAR",
                              chosen.reshape(-1).size, 34963)
                primitives.append({"attributes": attributes, "indices": acc,
                                   "material": list(MATERIALS).index(material_name), "mode": 4})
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

    pos_of = joint_positions()
    nodes = []
    index_of = {}

    def add_joint(i, parent_xyz):
        name, _parent, _off = BONES[i]
        x, y, z = pos_of[name]
        node = {"name": name, "translation": [round(x - parent_xyz[0], 6),
                                              round(y - parent_xyz[1], 6),
                                              round(z - parent_xyz[2], 6)]}
        nodes.append(node)
        here = len(nodes) - 1
        index_of[name] = here
        kids = [add_joint(c, (x, y, z)) for c in range(len(BONES)) if BONES[c][1] == name]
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
        "materials": [{"name": k, "pbrMetallicRoughness": {"baseColorFactor": v["baseColor"],
                                                           "metallicFactor": 0.0,
                                                           "roughnessFactor": v["roughness"]},
                       **({"extensions": {"KHR_materials_clearcoat": v["clearcoat"]}}
                          if "clearcoat" in v else {})}
                      for k, v in MATERIALS.items()],
        "extensionsUsed": ["KHR_materials_clearcoat"],
        "accessors": buf.accessors,
        "bufferViews": buf.views,
        "buffers": [{"byteLength": len(buf.data)}],
    }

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
            "joints": len(BONES),
            "bytes": os.path.getsize(out_path)}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--npz", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--report", required=True)
    a = ap.parse_args()
    report = build(a.npz, a.out)
    with open(a.report, "w") as fh:
        json.dump(report, fh, indent=1)
    print("APPEARANCE_GLB " + json.dumps(report))


if __name__ == "__main__":
    main()
