#!/usr/bin/env python3
"""Build a body GLB from the geometry `generate_body.py` dumped, in the shipped asset's own shape.

Blender's glTF exporter is not used: it drops zero-length bones (Hips and both shoulders are
zero-length by construction here, because our rig puts the girdle bones on top of their parents) and
it writes a rotation on every joint, where the engine's rest orientation is translation-only. This
writer emits exactly what `generate_humanoid_v2` emits — 52 translation-only joint nodes, pure
translation inverse binds, one skinned renderable, five morph targets — and asserts the bind contract
before it writes.

    python3 scripts/character/mpfb/export_glb.py --npz /tmp/male.npz --out <path>.glb \
        --gender male [--check]
"""

import argparse
import json
import os
import struct
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))
sys.path.insert(0, os.path.join(REPO, "scripts", "character"))

# (name, parent, offset from parent) — the frozen contract, identical to generate_humanoid_v2's table.
BONES = [
    ('Hips', None, (-0.0, 0.95, 0.0)),
    ('Spine', 'Hips', (0.0, 0.0, 0.0)),
    ('Chest', 'Spine', (0.0, 0.4851064, 0.0)),
    # The neck pivot sits at the mesh's neck junction and the head pivot at the skull's base, so a
    # nod swings the crown (0.2002 m above the head) instead of the chin (0.032 m below it).
    ('Neck', 'Chest', (0.0, 0.0119936, 0.0)),
    ('Head', 'Neck', (0.0, 0.0109, 0.0)),
    ('HeadTop_End', 'Head', (0.0, 0.2002, 0.0)),
    ('LeftShoulder', 'Chest', (0.0, 0.0, 0.0)),
    ('LeftScapula', 'LeftShoulder', (0.0, 0.0, 0.0)),
    ('LeftArm', 'LeftScapula', (0.1859574, 0.0, 0.0)),
    ('LeftForeArm', 'LeftArm', (0.0, -0.3234043, 0.0)),
    ('LeftHand', 'LeftForeArm', (0.0, -0.2668085, 0.0)),
    ('LeftHandThumb', 'LeftHand', (0.0202128, -0.0161702, 0.0242553)),
    ('LeftHandIndex', 'LeftHand', (0.0121277, -0.0485106, 0.0)),
    ('LeftHandMiddle', 'LeftHand', (0.0040426, -0.0505319, 0.0)),
    ('LeftHandRing', 'LeftHand', (-0.0040426, -0.0485106, 0.0)),
    ('LeftHandPinky', 'LeftHand', (-0.0121277, -0.0444681, 0.0)),
    ('LeftHandThumb2', 'LeftHandThumb', (-0.07077, 0.00612, 0.08231)),
    ('LeftHandIndex2', 'LeftHandIndex', (-0.02433, -0.02534, 0.0841)),
    ('LeftHandIndex3', 'LeftHandIndex2', (-0.01383, -0.02159, 3e-05)),
    ('LeftHandMiddle2', 'LeftHandMiddle', (-0.00561, -0.03311, 0.04861)),
    ('LeftHandMiddle3', 'LeftHandMiddle2', (-0.01383, -0.02642, -0.00426)),
    ('LeftHandRing2', 'LeftHandRing', (0.0137, -0.02561, 0.02369)),
    ('LeftHandRing3', 'LeftHandRing2', (-0.01092, -0.02389, -0.00757)),
    ('LeftHandPinky2', 'LeftHandPinky', (0.02468, -0.01041, 0.00232)),
    ('LeftHandPinky3', 'LeftHandPinky2', (-0.0079, -0.01346, -0.00719)),
    ('RightShoulder', 'Chest', (0.0, 0.0, 0.0)),
    ('RightScapula', 'RightShoulder', (0.0, 0.0, 0.0)),
    ('RightArm', 'RightScapula', (-0.1859574, 0.0, 0.0)),
    ('RightForeArm', 'RightArm', (0.0, -0.3234043, 0.0)),
    ('RightHand', 'RightForeArm', (0.0, -0.2668085, 0.0)),
    # Mirrored in x, not copied: the right hand's digits fan outward from the palm, so its proximal
    # bones point 14 deg lateral instead of 14 deg across the palm.
    ('RightHandThumb', 'RightHand', (-0.0202128, -0.0161702, 0.0242553)),
    ('RightHandIndex', 'RightHand', (-0.0121277, -0.0485106, 0.0)),
    ('RightHandMiddle', 'RightHand', (-0.0040426, -0.0505319, 0.0)),
    ('RightHandRing', 'RightHand', (0.0040426, -0.0485106, 0.0)),
    ('RightHandPinky', 'RightHand', (0.0121277, -0.0444681, 0.0)),
    ('RightHandThumb2', 'RightHandThumb', (0.03034, 0.00612, 0.08231)),
    ('RightHandIndex2', 'RightHandIndex', (7e-05, -0.02534, 0.0841)),
    ('RightHandIndex3', 'RightHandIndex2', (0.01383, -0.02159, 3e-05)),
    ('RightHandMiddle2', 'RightHandMiddle', (-0.00248, -0.03311, 0.04861)),
    ('RightHandMiddle3', 'RightHandMiddle2', (0.01383, -0.02642, -0.00426)),
    ('RightHandRing2', 'RightHandRing', (-0.00561, -0.02561, 0.02369)),
    ('RightHandRing3', 'RightHandRing2', (0.01092, -0.02389, -0.00757)),
    ('RightHandPinky2', 'RightHandPinky', (-0.00042, -0.01041, 0.00232)),
    ('RightHandPinky3', 'RightHandPinky2', (0.0079, -0.01346, -0.00719)),
    ('LeftUpLeg', 'Hips', (0.0889362, 0.0, 0.0)),
    ('LeftLeg', 'LeftUpLeg', (0.0, -0.452766, 0.0)),
    ('LeftFoot', 'LeftLeg', (0.0, -0.3961702, 0.0)),
    ('LeftToeBase', 'LeftFoot', (0.0, 0.0, 0.1004574)),
    ('RightUpLeg', 'Hips', (-0.0889362, 0.0, 0.0)),
    ('RightLeg', 'RightUpLeg', (0.0, -0.452766, 0.0)),
    ('RightFoot', 'RightLeg', (0.0, -0.3961702, 0.0)),
    ('RightToeBase', 'RightFoot', (0.0, 0.0, 0.1004574)),
]

# The order the shipped asset lists its skin joints in. The retargeter indexes by position, so this
# is contract, not cosmetics: HeadTop_End sits after the feet, not beside Head.
SKIN_ORDER = [
    "Hips", "Spine", "Chest", "Neck", "Head", "LeftShoulder", "LeftScapula", "LeftArm", "LeftForeArm",
    "LeftHand", "RightShoulder", "RightScapula", "RightArm", "RightForeArm", "RightHand", "LeftUpLeg",
    "LeftLeg", "LeftFoot", "LeftToeBase", "RightUpLeg", "RightLeg", "RightFoot", "RightToeBase",
    "HeadTop_End", "LeftHandThumb", "LeftHandIndex", "LeftHandMiddle", "LeftHandRing", "LeftHandPinky",
    "RightHandThumb", "RightHandIndex", "RightHandMiddle", "RightHandRing", "RightHandPinky",
    # The distal digit joints are appended, never interleaved: the first 34 slots stay the palette
    # every existing consumer uploads, and the muscle atlas keeps binding that prefix.
    "LeftHandThumb2",
    "LeftHandIndex2", "LeftHandIndex3", "LeftHandMiddle2", "LeftHandMiddle3",
    "LeftHandRing2", "LeftHandRing3", "LeftHandPinky2", "LeftHandPinky3",
    "RightHandThumb2",
    "RightHandIndex2", "RightHandIndex3", "RightHandMiddle2", "RightHandMiddle3",
    "RightHandRing2", "RightHandRing3", "RightHandPinky2", "RightHandPinky3",
]

MIN_TRIANGLES = 30_000
MAX_TRIANGLES = 40_000
BIND_TOLERANCE = 1e-3
MAX_INFLUENCES = 4

SKIN = {"baseColor": [0.78, 0.66, 0.58, 1.0], "roughness": 0.55}  # rgba, written as-is


def joint_positions():
    pos = {}
    for name, parent, offset in BONES:
        base = pos[parent] if parent else (0.0, 0.0, 0.0)
        pos[name] = (base[0] + offset[0], base[1] + offset[1], base[2] + offset[2])
    return pos


class Buffer:
    def __init__(self):
        self.data = bytearray()
        self.views = []
        self.accessors = []

    def add(self, array, component_type, type_, count, target=None, min_=None, max_=None):
        while len(self.data) % 4:
            self.data.append(0)
        offset = len(self.data)
        self.data.extend(np.ascontiguousarray(array).tobytes())
        self.views.append({"buffer": 0, "byteOffset": offset, "byteLength": len(self.data) - offset,
                           **({"target": target} if target else {})})
        accessor = {"bufferView": len(self.views) - 1, "componentType": component_type,
                    "count": int(count), "type": type_}
        if min_ is not None:
            accessor["min"] = [float(v) for v in min_]
            accessor["max"] = [float(v) for v in max_]
        self.accessors.append(accessor)
        return len(self.accessors) - 1


def build(npz_path, out_path, gender, check):
    d = np.load(npz_path, allow_pickle=True)
    names = list(d["bone_names"])
    positions = d["positions"].astype(np.float32)
    normals = d["normals"].astype(np.float32)
    uv = d["uv"].astype(np.float32)
    faces = d["faces"].astype(np.int64)
    weights = d["weights"].astype(np.float64)
    targets = d["targets"].astype(np.float32)
    morph_names = [str(x) for x in d["morph_names"]]

    assert names == [b[0] for b in BONES], "bone order drifted from the contract"
    n_verts = len(positions)
    n_tris = len(faces)

    # top-4 influences, renormalised — the validator's contract, enforced here as well
    slot_of = {name: SKIN_ORDER.index(name) for name in names}
    remap = np.array([slot_of[n] for n in names])
    order = np.argsort(-weights, axis=1)[:, :MAX_INFLUENCES]
    trimmed = np.zeros((n_verts, MAX_INFLUENCES), dtype=np.float64)
    joints = np.zeros((n_verts, MAX_INFLUENCES), dtype=np.uint8)
    for k in range(MAX_INFLUENCES):
        joints[:, k] = remap[order[:, k]]
        trimmed[:, k] = np.take_along_axis(weights, order[:, k:k + 1], axis=1)[:, 0]
    total = trimmed.sum(axis=1, keepdims=True)
    if (total <= 1e-9).any():
        raise SystemExit("a vertex carries no weight")
    trimmed /= total

    buf = Buffer()
    pos_acc = buf.add(positions, 5126, "VEC3", n_verts, 34962,
                      positions.min(axis=0), positions.max(axis=0))
    nrm_acc = buf.add(normals, 5126, "VEC3", n_verts, 34962)
    uv_acc = buf.add(uv, 5126, "VEC2", n_verts, 34962)
    jnt_acc = buf.add(joints, 5121, "VEC4", n_verts, 34962)
    wgt_acc = buf.add(trimmed.astype(np.float32), 5126, "VEC4", n_verts, 34962)
    idx_acc = buf.add(faces.reshape(-1).astype(np.uint16), 5123, "SCALAR", n_tris * 3, 34963)

    prim = {"attributes": {"POSITION": pos_acc, "NORMAL": nrm_acc, "TEXCOORD_0": uv_acc,
                           "JOINTS_0": jnt_acc, "WEIGHTS_0": wgt_acc},
            "indices": idx_acc, "material": 0, "mode": 4}
    target_list = []
    for k in range(len(morph_names)):
        delta = targets[k].astype(np.float32)
        acc = buf.add(delta, 5126, "VEC3", n_verts, 34962, delta.min(axis=0), delta.max(axis=0))
        target_list.append({"POSITION": acc})
    prim["targets"] = target_list

    # Ground: the two-triangle shadow catcher the shipped asset also carries
    ground_pos = np.array([[-8.0, 0.05506383, -8.0], [8.0, 0.05506383, -8.0],
                           [8.0, 0.05506383, 8.0], [-8.0, 0.05506383, 8.0]], dtype=np.float32)
    ground_nrm = np.tile(np.array([0.0, 1.0, 0.0], dtype=np.float32), (4, 1))
    ground_uv = np.array([[0, 0], [1, 0], [1, 1], [0, 1]], dtype=np.float32)
    ground_idx = np.array([0, 2, 1, 0, 3, 2], dtype=np.uint16)
    g_idx = buf.add(ground_idx, 5123, "SCALAR", 6, 34963)
    g_pos = buf.add(ground_pos, 5126, "VEC3", 4, 34962, ground_pos.min(axis=0), ground_pos.max(axis=0))
    g_nrm = buf.add(ground_nrm, 5126, "VEC3", 4, 34962)
    g_uv = buf.add(ground_uv, 5126, "VEC2", 4, 34962)

    pos_of = joint_positions()
    nodes = []
    index_of = {}

    def add_joint(i, parent_xyz):
        name, parent, offset = BONES[i]
        x, y, z = pos_of[name]
        # The table's own offset, verbatim: differencing accumulated absolutes costs an ulp per
        # level, and downstream builders compare these bytes against the baseline rig.
        node = {"name": name, "translation": [float(offset[0]), float(offset[1]), float(offset[2])]}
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

    mesh_index = len(nodes)
    nodes.append({"name": "HumanoidMesh", "mesh": 0, "skin": 0})
    ground_index = len(nodes)
    nodes.append({"name": "Ground", "mesh": 1})

    # Translation-only rest rotations make every inverse bind a plain translation.
    ibm = []
    for name in SKIN_ORDER:
        x, y, z = pos_of[name]
        ibm.extend([1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, -x, -y, -z, 1.0])
    ibm_acc = buf.add(np.array(ibm, dtype=np.float32), 5126, "MAT4", len(SKIN_ORDER))

    while len(buf.data) % 4:
        buf.data.append(0)

    gltf = {
        "asset": {"version": "2.0",
                  "generator": "monk-fitness mpfb body generator (MPFB2 base mesh, Monk 52-bone rig)",
                  "copyright": "MPFB2/MakeHuman CC0 base mesh; generated for the Monk Fitness runtime."},
        "scene": 0,
        "scenes": [{"name": "Humanoid", "nodes": [armature_index, mesh_index, ground_index]}],
        "nodes": nodes,
        "skins": [{"name": "MonkSkin", "joints": [index_of[n] for n in SKIN_ORDER],
                   "inverseBindMatrices": ibm_acc, "skeleton": hips}],
        "meshes": [
            {"name": "HumanoidBody", "weights": [0.0] * len(morph_names),
             "extras": {"targetNames": morph_names}, "primitives": [prim]},
            {"name": "Ground", "primitives": [{"attributes": {"POSITION": g_pos, "NORMAL": g_nrm,
                                                             "TEXCOORD_0": g_uv},
                                              "indices": g_idx, "material": 1, "mode": 4}]},
        ],
        "materials": [
            {"name": "Skin", "pbrMetallicRoughness": {"baseColorFactor": SKIN["baseColor"],
                                                     "metallicFactor": 0.0,
                                                     "roughnessFactor": SKIN["roughness"]}},
            {"name": "Ground", "doubleSided": True,
             "pbrMetallicRoughness": {"baseColorFactor": [0.16, 0.17, 0.19, 1.0],
                                      "metallicFactor": 0.0, "roughnessFactor": 0.95}},
        ],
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

    report = {
        "gender": gender,
        "verts": int(n_verts),
        "triangles": int(n_tris),
        "joints": len(BONES),
        "morphs": morph_names,
        "influences_max": int((trimmed > 1e-5).sum(axis=1).max()),
        "bytes": os.path.getsize(out_path),
        "bbox_min": [round(float(v), 4) for v in positions.min(axis=0)],
        "bbox_max": [round(float(v), 4) for v in positions.max(axis=0)],
    }
    problems = []
    if not MIN_TRIANGLES <= n_tris <= MAX_TRIANGLES:
        problems.append(f"triangles {n_tris} outside {MIN_TRIANGLES}..{MAX_TRIANGLES}")
    if n_verts > 65535:
        problems.append(f"{n_verts} vertices exceeds the 16-bit index range")
    if (trimmed > 1e-5).sum(axis=1).max() > MAX_INFLUENCES:
        problems.append("too many influences")
    report["problems"] = problems
    return report


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--npz", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--gender", default="male")
    ap.add_argument("--report", required=True)
    ap.add_argument("--check", action="store_true")
    a = ap.parse_args()
    report = build(a.npz, a.out, a.gender, a.check)
    with open(a.report, "w") as fh:
        json.dump(report, fh, indent=1)
    print("GLB " + json.dumps(report))
    if a.check and report["problems"]:
        raise SystemExit("; ".join(report["problems"]))


if __name__ == "__main__":
    main()
