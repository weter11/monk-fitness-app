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
import math
import os
import struct
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))
sys.path.insert(0, os.path.join(REPO, "scripts", "character"))

# (name, parent, offset from parent) — the frozen contract, identical to generate_humanoid_v2's table,
# stated in the arms-down stance. `bones_for` re-expresses it at the preset's own abduction.
REST_BONES = [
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

# The MPFB base mesh's own A-pose: 41.12 degrees of abduction about the forward axis, measured from
# its `l-shoulder`/`l-elbow` markers (`generate_body.read_joint_markers`). Arms-down is what the
# athletic bodies shipped in, so the stance is a parameter of the table, not of the writer.
ARM_ABDUCTION_DEGREES = 41.12474284

# The one row a body may re-place. Every other joint is the frozen table, but the humeral head is a
# property of the frame: MPFB's female shoulder markers sit 26 mm inboard per side of the male ones,
# and `warp_to_rig` pins this joint, so leaving it at the male value drags a female deltoid out to a
# male span (measured: 0.2075 m of its own shoulder, 0.2725 m after the pin). The male and the monk
# keep the historical value, which is what makes their assets byte-reproducible.
SHOULDER_METRES = {"male": 0.1859574, "female": 0.1650, "monk": 0.1859574}

# The neck/head pivots are the one pair of rows a body states for itself. The monk's head bone is the
# whole skull, so its pivots sit at the mesh's own neck junction (1.4471 m) and skull base (1.4580 m);
# the athletic bodies keep the older convention, where the head bone is the brow (1.5079 / 1.5806),
# because their bind — and the appearance cut on it — is built there.
NECK_PIVOTS = {
    "male": {"Neck": 0.072766, "Head": 0.072766, "HeadTop_End": 0.072766},
    "female": {"Neck": 0.072766, "Head": 0.072766, "HeadTop_End": 0.072766},
    "monk": {"Neck": 0.0119936, "Head": 0.0109, "HeadTop_End": 0.2002},
}


def table_for(gender):
    """The frozen table with this body's neck/head pivots, which REST_BONES states for the monk."""
    pivots = NECK_PIVOTS.get(gender, {})
    return [(name, parent, (offset[0], pivots[name], offset[2]) if name in pivots else offset)
            for name, parent, offset in REST_BONES]


# Every row below a shoulder: its offset is stated in the parent's frame, which the abduction rotates,
# so the elbow, the hand and each digit swing with the arm instead of shearing off it.
ARM_ROWS = frozenset([
    "LeftForeArm", "LeftHand", "LeftHandThumb", "LeftHandIndex", "LeftHandMiddle", "LeftHandRing",
    "LeftHandPinky", "LeftHandThumb2", "LeftHandIndex2", "LeftHandIndex3", "LeftHandMiddle2",
    "LeftHandMiddle3", "LeftHandRing2", "LeftHandRing3", "LeftHandPinky2", "LeftHandPinky3",
    "RightForeArm", "RightHand", "RightHandThumb", "RightHandIndex", "RightHandMiddle",
    "RightHandRing", "RightHandPinky", "RightHandThumb2", "RightHandIndex2", "RightHandIndex3",
    "RightHandMiddle2", "RightHandMiddle3", "RightHandRing2", "RightHandRing3", "RightHandPinky2",
    "RightHandPinky3",
])


def bones_for(abduction_degrees, table=None, shoulder=None):
    """`table` re-expressed at an arm abduction: every arm row rotates about its shoulder.

    `shoulder` re-places the humeral head laterally (metres, unsigned). The arm rows below it hang in
    its frame, so the elbow, hand and digits follow without a second offset.
    """
    table = REST_BONES if table is None else table
    if abduction_degrees == 0.0 and shoulder is None:
        return list(table)
    theta = math.radians(abduction_degrees)
    cos, sin = math.cos(theta), math.sin(theta)
    out = []
    for name, parent, (x, y, z) in table:
        if shoulder is not None and name in ("LeftArm", "RightArm"):
            x = shoulder if name.startswith("Left") else -shoulder
        if name in ARM_ROWS and abduction_degrees != 0.0:
            sign = 1.0 if name.startswith("Left") else -1.0
            x, y = x * cos - sign * y * sin, sign * x * sin + y * cos
        out.append((name, parent, (x, y, z)))
    return out


BONES = bones_for(ARM_ABDUCTION_DEGREES)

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


def joint_positions(bones=None):
    pos = {}
    for name, parent, offset in (BONES if bones is None else bones):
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


def _weld_positions(positions, quantum=1e-4):
    """Canonical id per vertex by position: the chart corners split off one another rejoin."""
    keys = np.round(np.asarray(positions, dtype=np.float64) / quantum).astype(np.int64)
    _, inverse = np.unique(keys, axis=0, return_inverse=True)
    return inverse.reshape(-1)


# How far a collinear sliver's tip moves off its own line: far enough for real area, invisible at any
# viewing scale.
SLIVER_NUDGE_METRES = 2e-5


def repair_surface(positions, normals, faces, weld=1e-5, min_area=1e-12):
    """Smooth the normals across UV-seam copies and open faces that enclose no area.

    A body is unwrapped by splitting it along its chart boundaries, which duplicates every seam
    vertex: each copy then shades only its own chart, so the seam draws as a hard crease even though
    the surface is continuous. The welded copies are one point on the skin, so they must carry one
    normal. It is the area-weighted sum of every triple that meets there, which is the usual smooth
    vertex normal; the split itself is kept, because the UVs live on the copies and not the weld.

    Winding is repaired against the authored normals before they are replaced: a triangle whose
    geometric normal faces away from the normals it was authored with is wound the wrong way. A
    collinear triangle has no normal to contribute, but it still joins the surface, so its tip is
    opened off the line rather than deleted. Vertex count, index width and every per-vertex channel
    are untouched; only the normal stream, the triangle list and that sliver tip change.
    """
    positions = np.asarray(positions, dtype=np.float64)
    normals = np.asarray(normals, dtype=np.float64)
    faces = np.asarray(faces, dtype=np.int64).reshape(-1, 3)
    if len(faces) == 0:
        return faces, normals.astype(np.float32)

    a, b, c = positions[faces[:, 0]], positions[faces[:, 1]], positions[faces[:, 2]]
    cross = np.cross(b - a, c - a)
    area = np.linalg.norm(cross, axis=1) * 0.5
    repeated = (faces[:, 0] == faces[:, 1]) | (faces[:, 1] == faces[:, 2]) | (faces[:, 2] == faces[:, 0])
    keep = np.isfinite(area) & ~repeated
    faces = faces[keep]
    area = area[keep]
    cross = cross[keep]
    if len(faces) == 0:
        return faces, normals.astype(np.float32)

    # A collinear sliver encloses nothing, but it still joins two edges of the surface: dropping it
    # tears a three-edge hole in a closed body. It is opened instead — the vertex opposite its longest
    # edge moves a hundredth of a millimetre off the line, which is invisible and gives the triangle
    # the area that keeps the edge census closed. Every copy of that vertex moves with it, or the seam
    # it belongs to would tear.
    welded = _weld_positions(positions, weld)
    flat = np.where(area <= min_area)[0]
    for triangle in flat:
        corners = faces[triangle]
        points = positions[corners]
        edges = np.array([
            np.linalg.norm(points[1] - points[2]),
            np.linalg.norm(points[2] - points[0]),
            np.linalg.norm(points[0] - points[1]),
        ])
        opposite = int(np.argmax(edges))
        tip = corners[opposite]
        other = [corners[(opposite + 1) % 3], corners[(opposite + 2) % 3]]
        along = positions[other[1]] - positions[other[0]]
        along /= max(np.linalg.norm(along), 1e-12)
        normal = normals[tip]
        normal = normal - along * float(np.dot(normal, along))
        length = np.linalg.norm(normal)
        if not length > 1e-6:
            normal = np.cross(along, [1.0, 0.0, 0.0])
            if np.linalg.norm(normal) < 1e-6:
                normal = np.cross(along, [0.0, 1.0, 0.0])
            length = np.linalg.norm(normal)
        shift = normal / length * SLIVER_NUDGE_METRES
        for copy in np.where(welded == welded[tip])[0]:
            positions[copy] = positions[copy] + shift
        cross[triangle] = np.cross(
            positions[corners[1]] - positions[corners[0]],
            positions[corners[2]] - positions[corners[0]]
        )
        area[triangle] = np.linalg.norm(cross[triangle]) * 0.5
    still_flat = area <= min_area
    if still_flat.any():
        faces = faces[~still_flat]
        area = area[~still_flat]
        cross = cross[~still_flat]

    # The authored normals say which side is out; a triple that disagrees is reversed, not dropped.
    face_normal = cross / (2.0 * area[:, None])
    authored = normals[faces[:, 0]] + normals[faces[:, 1]] + normals[faces[:, 2]]
    flipped = (face_normal * authored).sum(axis=1) < 0.0
    if flipped.any():
        faces[flipped] = faces[flipped][:, [0, 2, 1]]

    welded = _weld_positions(positions, weld)
    group_count = int(welded.max()) + 1
    accumulated = np.zeros((group_count, 3), dtype=np.float64)
    for corner in range(3):
        np.add.at(accumulated, welded[faces[:, corner]], cross)
    length = np.linalg.norm(accumulated, axis=1)
    smooth = np.zeros_like(accumulated)
    valid = length > 1e-20
    smooth[valid] = accumulated[valid] / length[valid, None]
    out = normals.copy()
    out[:] = smooth[welded]
    # A vertex whose whole fan cancelled (two sheets pressed face to face) keeps the authored
    # normal rather than a zero, so a degenerate patch cannot shade black.
    missing = ~valid[welded]
    out[missing] = normals[missing]
    unit = np.linalg.norm(out, axis=1)
    unit[unit < 1e-9] = 1.0
    out /= unit[:, None]

    # Last, wind every triple with the normal it will actually shade with. Welding across a fold can
    # turn the averaged normal away from a triangle that was correct against its own chart's normal, so
    # the drawn facing is settled against the drawn normal rather than only against the authored one.
    a, b, c = positions[faces[:, 0]], positions[faces[:, 1]], positions[faces[:, 2]]
    cross = np.cross(b - a, c - a)
    shaded = out[faces[:, 0]] + out[faces[:, 1]] + out[faces[:, 2]]
    reversed_by_shading = (cross * shaded).sum(axis=1) < 0.0
    if reversed_by_shading.any():
        faces[reversed_by_shading] = faces[reversed_by_shading][:, [0, 2, 1]]
    return faces.astype(np.int64), out.astype(np.float32)



def smooth_weights(weights, faces, positions, iterations=4, blend=0.5, threshold=0.30):
    """Diffuse the weight field where it steps, over the mesh's own edges.

    A Laplacian average is the identity on a constant field, so a surface one bone owns is untouched
    and only the hand-overs move — neck/head, the groin, the ankles and toes, the spine's midline and
    the deltoid. Vertices whose worst edge step is already below `threshold` keep their bytes; the
    weld matters because two corners of one UV seam are the same surface, and diffusing them apart is
    what tears a chart open.
    """
    positions = np.asarray(positions, dtype=np.float64)
    faces = np.asarray(faces, dtype=np.int64)
    inverse = _weld_positions(positions)
    canon_count = int(inverse.max()) + 1
    mapped = inverse[faces]
    edges = np.concatenate([mapped[:, [0, 1]], mapped[:, [1, 2]], mapped[:, [2, 0]]], axis=0)
    edges = np.unique(np.sort(edges, axis=1), axis=0)
    edges = edges[edges[:, 0] != edges[:, 1]]

    count = np.ones(canon_count, dtype=np.float64)
    np.add.at(count, edges[:, 0], 1.0)
    np.add.at(count, edges[:, 1], 1.0)
    field = np.zeros((canon_count, np.asarray(weights).shape[1]), dtype=np.float64)
    np.add.at(field, inverse, np.asarray(weights, dtype=np.float64))
    field /= np.bincount(inverse, minlength=canon_count)[:, None]

    for _ in range(iterations):
        total = field.copy()
        np.add.at(total, edges[:, 0], field[edges[:, 1]])
        np.add.at(total, edges[:, 1], field[edges[:, 0]])
        average = total / count[:, None]
        delta = 0.5 * np.abs(field[edges[:, 0]] - field[edges[:, 1]]).sum(axis=1)
        step = np.zeros(canon_count, dtype=np.float64)
        np.maximum.at(step, edges[:, 0], delta)
        np.maximum.at(step, edges[:, 1], delta)
        hot = step > threshold
        if not hot.any():
            break
        # One ring out, so the shoulder of a step relaxes with its crest instead of leaving a new
        # corner one edge away from it.
        ring = hot.copy()
        ring[edges[hot[edges[:, 0]], 1]] = True
        ring[edges[hot[edges[:, 1]], 0]] = True
        field[ring] = (1.0 - blend) * field[ring] + blend * average[ring]
    return field[inverse]


def build(npz_path, out_path, gender, check, bones=None):
    bones = BONES if bones is None else bones
    d = np.load(npz_path, allow_pickle=True)
    names = list(d["bone_names"])
    positions = d["positions"].astype(np.float32)
    normals = d["normals"].astype(np.float32)
    uv = d["uv"].astype(np.float32)
    faces = d["faces"].astype(np.int64)
    weights = d["weights"].astype(np.float64)
    targets = d["targets"].astype(np.float32)
    morph_names = [str(x) for x in d["morph_names"]]

    # Seam copies are welded for shading and microless triangles dropped before anything is written,
    # so the index and normal streams agree with the surface the skin is drawn on.
    faces, normals = repair_surface(positions, normals, faces)

    assert names == [b[0] for b in bones], "bone order drifted from the contract"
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

    pos_of = joint_positions(bones)
    nodes = []
    index_of = {}

    def add_joint(i, parent_xyz):
        name, parent, offset = bones[i]
        x, y, z = pos_of[name]
        # The table's own offset, verbatim: differencing accumulated absolutes costs an ulp per
        # level, and downstream builders compare these bytes against the baseline rig.
        node = {"name": name, "translation": [float(offset[0]), float(offset[1]), float(offset[2])]}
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
        "joints": len(bones),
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
    ap.add_argument("--arm-abduction", type=float, default=ARM_ABDUCTION_DEGREES,
                    help="bind-stance arm abduction in degrees; 0 reproduces the arms-down stance")
    a = ap.parse_args()
    report = build(a.npz, a.out, a.gender, a.check,
                   bones_for(a.arm_abduction, table_for(a.gender),
                             shoulder=SHOULDER_METRES.get(a.gender)))
    with open(a.report, "w") as fh:
        json.dump(report, fh, indent=1)
    print("GLB " + json.dumps(report))
    if a.check and report["problems"]:
        raise SystemExit("; ".join(report["problems"]))


if __name__ == "__main__":
    main()
