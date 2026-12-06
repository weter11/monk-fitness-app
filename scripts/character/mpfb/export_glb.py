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
from character_constants import ARM_ABDUCTION_DEGREES  # noqa: E402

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

# Roughness 0.74, not 0.55: at 0.55 the key light laid a white sheen across the chest and the face
# flattened into it. The albedo is a shade deeper so the lit skin keeps its form under that key.
from character_constants import SKIN  # noqa: E402  # rgba, written as-is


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


def _smoothstep(x, low, high):
    t = np.clip((np.asarray(x, dtype=np.float64) - low) / (high - low), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def spine_ramp(weights, positions, names, low=1.10, top=1.45, rise=0.22):
    """Spend the trunk's hand-over along the whole back instead of across one edge.

    A squat tilts the pelvis 26 degrees and holds the chest up, so `Hips` and `Spine` turn together
    and the entire bend has to happen between `Spine` and `Chest`. Measured on the shipped male the
    two bones step 0.38 of weight between neighbouring vertices, which stretches that edge 6.2x at
    the bottom of the squat. A monotone ramp from the hips to the chest, sampled over half a metre of
    back, keeps every step small enough that the surface bends instead of tearing.
    """
    columns = [names.index(name) for name in SPINE_CHAIN if name in names]
    if len(columns) < 3:
        return weights
    y = np.asarray(positions, dtype=np.float64)[:, 1]
    chest = _smoothstep(y, low, top)
    spine = _smoothstep(y, low - rise, low + 0.02) * (1.0 - chest)
    hips = np.clip(1.0 - chest - spine, 0.0, 1.0)
    total = chest + spine + hips
    chain = weights[:, columns].sum(axis=1)
    out = weights.copy()
    for column, share in zip(columns, (hips / total, spine / total, chest / total)):
        out[:, column] = chain * share
    return out


def _joint_centres(document, names):
    """Every skin joint's rest position; the rig is translation-only, so the offsets accumulate."""
    nodes = document["nodes"]
    centres = {}

    def walk(index, base):
        node = nodes[index]
        here = base + np.asarray(node.get("translation", [0.0, 0.0, 0.0]), dtype=np.float64)
        centres[index] = here
        for child in node.get("children", []):
            walk(child, here)

    for root in document["scenes"][document.get("scene", 0)]["nodes"]:
        walk(root, np.zeros(3))
    return np.array([centres[index] for index in document["skins"][0]["joints"]])


def joint_band(positions, centres, radius=None):
    """Vertices close enough to a tearing joint that its hand-over belongs to them."""
    points = np.asarray(positions, dtype=np.float64)
    gaps = np.linalg.norm(points[:, None, :] - centres[None, :, :], axis=2)
    return gaps.min(axis=1) < (TRUNK_JOINT_RADIUS if radius is None else radius)


def trunk_resmooth(weights, faces, positions, names, centres):
    """The body's back under flexion: relax the trunk, ramp the spine, then spend the joints.

    20 global passes spread the inherited steps, the ramp monotones the spine chain, and 40 more
    passes inside 16 cm of each tearing joint spend the gradient where the mesh actually shears.
    Returns weights in the same (vertex, joint) layout it was given.
    """
    tips = np.zeros(len(positions), dtype=bool)
    for name in TRUNK_TIPS:
        if name in names:
            tips |= weights[:, names.index(name)] > 0.02
    weight = smooth_weights(weights, faces, positions, iterations=20, blend=0.5, threshold=0.0,
                            band=~tips)
    weight = spine_ramp(weight, positions, names)
    band = np.zeros(len(positions), dtype=bool)
    for name in TRUNK_JOINTS:
        if name in names:
            band |= joint_band(positions, centres[[names.index(name)]])
    return smooth_weights(weight, faces, positions, iterations=40, blend=0.5, threshold=0.0, band=band)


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



def smooth_weights(weights, faces, positions, iterations=4, blend=0.5, threshold=0.30, band=None):
    """Diffuse the weight field where it steps, over the mesh's own edges.

    A Laplacian average is the identity on a constant field, so a surface one bone owns is untouched
    and only the hand-overs move — neck/head, the groin, the ankles and toes, the spine's midline and
    the deltoid. Vertices whose worst edge step is already below `threshold` keep their bytes; the
    weld matters because two corners of one UV seam are the same surface, and diffusing them apart is
    what tears a chart open.

    `band` restricts the diffusion to a set of vertices and freezes the rest: the neighbours outside
    carry the boundary value, so a shoulder that has to hand over to the chest and the arm relaxes
    across the whole girdle instead of stopping at the first edge that was already under threshold.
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
    if band is not None:
        # The mask arrives per vertex, but the diffusion runs on welded corners.
        corners = np.bincount(inverse[band.astype(bool)], minlength=canon_count)
        band = corners > 0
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
        hot = band if band is not None else step > threshold
        if not hot.any():
            break
        # One ring out, so the shoulder of a step relaxes with its crest instead of leaving a new
        # corner one edge away from it. The ring is deliberately allowed to cross the band: clipping
        # it back to the band froze the crest against the surrounding field, which is why the girdle
        # pass only moved the worst step from 0.275 to 0.246 while the deltoid still creased at 90°.
        ring = hot.copy()
        ring[edges[hot[edges[:, 0]], 1]] = True
        ring[edges[hot[edges[:, 1]], 0]] = True
        previous = field[ring]
        field[ring] = (1.0 - blend) * previous + blend * average[ring]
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
                                                     "metallicFactor": SKIN["metallic"],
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


SHOULDER_GIRDLE = ("Chest", "Neck", "LeftShoulder", "RightShoulder", "LeftScapula", "RightScapula",
                   "LeftArm", "RightArm")
ARM_HINGES = ("LeftArm", "RightArm", "LeftForeArm", "RightForeArm")
LEG_HINGES = ("LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg")
# The spine hands the whole lumbar to `Spine` in one edge (0.87 Spine next to 0.50/0.50 Spine/Chest),
# and the crotch centreline carries a share of both thighs; both need more than the global pass.
TORSO_MIDLINE = ("Spine", "Chest")
PELVIS_GIRDLE = ("Hips", "LeftUpLeg", "RightUpLeg")
SPINE_CHAIN = ("Hips", "Spine", "Chest")
# Hands, feet and the skull take no part in the trunk's hand-overs; letting diffusion reach them
# blurs the fingers and the face for nothing.
TRUNK_TIPS = ("LeftHand", "RightHand", "LeftFoot", "RightFoot", "LeftToeBase", "RightToeBase", "Head")
# The joints whose relative rotation tears the back: 26 degrees at the lumbar, 63 at the hip, 82 at
# the shoulder in a full squat. Each gets its own relaxation inside this radius.
TRUNK_JOINTS = ("Spine", "LeftArm", "RightArm", "LeftUpLeg", "RightUpLeg")
TRUNK_JOINT_RADIUS = 0.16
COMPONENT_OF = {5121: "u1", 5123: "<u2", 5125: "<u4", 5126: "<f4"}
WIDTH_OF = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}


def _read_glb(path):
    raw = open(path, "rb").read()
    magic, _version, length = struct.unpack_from("<III", raw, 0)
    if magic != 0x46546C67:
        raise SystemExit("%s is not a GLB" % path)
    offset, document, binary = 12, None, None
    while offset < length:
        size, kind = struct.unpack_from("<II", raw, offset)
        chunk = raw[offset + 8: offset + 8 + size]
        if kind == 0x4E4F534A:
            document = json.loads(chunk)
        elif kind == 0x004E4942:
            binary = chunk
        offset += 8 + size
    return document, binary


def _write_glb(path, document, binary):
    text = json.dumps(document, separators=(",", ":")).encode()
    while len(text) % 4:
        text += b" "
    body = binary + b"\x00" * (-len(binary) % 4)
    total = 12 + 8 + len(text) + 8 + len(body)
    with open(path, "wb") as fh:
        fh.write(struct.pack("<III", 0x46546C67, 2, total))
        fh.write(struct.pack("<II", len(text), 0x4E4F534A))
        fh.write(text)
        fh.write(struct.pack("<II", len(body), 0x004E4942))
        fh.write(body)


def _accessor(document, binary, index):
    item = document["accessors"][index]
    view = document["bufferViews"][item["bufferView"]]
    dtype = COMPONENT_OF[item["componentType"]]
    width = WIDTH_OF[item["type"]]
    start = view.get("byteOffset", 0) + item.get("byteOffset", 0)
    stride = view.get("byteStride", 0) or np.dtype(dtype).itemsize * width
    rows = np.empty((item["count"], width), dtype=dtype)
    if stride == np.dtype(dtype).itemsize * width:
        rows[:] = np.frombuffer(binary, dtype=dtype, count=item["count"] * width,
                                offset=start).reshape(-1, width)
    else:
        for row in range(item["count"]):
            rows[row] = np.frombuffer(binary, dtype=dtype, count=width, offset=start + row * stride)
    return rows


def _store(document, binary, index, rows):
    item = document["accessors"][index]
    view = document["bufferViews"][item["bufferView"]]
    dtype = COMPONENT_OF[item["componentType"]]
    width = WIDTH_OF[item["type"]]
    start = view.get("byteOffset", 0) + item.get("byteOffset", 0)
    stride = view.get("byteStride", 0) or np.dtype(dtype).itemsize * width
    flat = np.ascontiguousarray(rows, dtype=dtype)
    if stride == np.dtype(dtype).itemsize * width:
        binary[start:start + flat.nbytes] = flat.tobytes()
    else:
        for row in range(len(flat)):
            binary[start + row * stride: start + row * stride + flat[row].nbytes] = flat[row].tobytes()


def _skinned_primitive(document):
    for mesh in document["meshes"]:
        if "HumanoidBody" not in mesh["name"]:
            continue
        for primitive in mesh["primitives"]:
            if "JOINTS_0" in primitive["attributes"]:
                return primitive
    raise SystemExit("no skinned body primitive in the asset")


def _worst_edge_step(weights, faces, mask):
    """Half the L1 distance between the two weight vectors of the most disagreeing band edge."""
    pairs = np.concatenate([faces[:, [0, 1]], faces[:, [1, 2]], faces[:, [2, 0]]], axis=0)
    pairs = np.unique(np.sort(pairs, axis=1), axis=0)
    pairs = pairs[pairs[:, 0] != pairs[:, 1]]
    keep = mask[pairs[:, 0]] | mask[pairs[:, 1]]
    pairs = pairs[keep]
    if not len(pairs):
        return 0.0
    return float((0.5 * np.abs(weights[pairs[:, 0]] - weights[pairs[:, 1]]).sum(axis=1)).max())


def resmooth_glb(src, out, layer1=True, trunk=True):
    """Re-diffuse the skin weights of a shipped body without touching a single vertex.

    Layer 1's shoulder problem is a weight problem, not a geometry problem: the trapezius hands the
    whole deltoid to `Arm` in one edge, so at ninety degrees of abduction the shoulder creases like a
    box. The GLB is therefore rewritten in place — only `JOINTS_0` and `WEIGHTS_0` change — which
    keeps the bind vertices bit-identical and the muscle meshes contained.
    """
    document, binary = _read_glb(src)
    binary = bytearray(binary)
    primitive = _skinned_primitive(document)
    attributes = primitive["attributes"]
    names = [document["nodes"][i]["name"] for i in document["skins"][0]["joints"]]
    positions = _accessor(document, binary, attributes["POSITION"]).astype(np.float64)
    joints = _accessor(document, binary, attributes["JOINTS_0"]).astype(np.int64)
    weights = _accessor(document, binary, attributes["WEIGHTS_0"]).astype(np.float64)
    faces = _accessor(document, binary, primitive["indices"]).reshape(-1, 3).astype(np.int64)

    dense = np.zeros((len(positions), len(names)), dtype=np.float64)
    np.add.at(dense, (np.repeat(np.arange(len(positions)), 4), joints.reshape(-1)), weights.reshape(-1))
    # A slot the exporter padded with a duplicate of joint 0 must not double-count its weight.
    total = dense.sum(axis=1, keepdims=True)
    dense = np.divide(dense, total, out=np.zeros_like(dense), where=total > 1e-12)

    def band(joint_names, floor=0.02):
        columns = [names.index(name) for name in joint_names if name in names]
        if not columns:
            return np.zeros(len(positions), dtype=bool)
        return dense[:, columns].sum(axis=1) > floor

    girdle = band(SHOULDER_GIRDLE)
    hinges = band(ARM_HINGES + LEG_HINGES)
    lumbar = band(TORSO_MIDLINE)
    pelvis = band(PELVIS_GIRDLE)
    before = _worst_edge_step(dense, faces, girdle)

    if layer1:
        smoothed = smooth_weights(dense, faces, positions, iterations=4, blend=0.5, threshold=0.30)
        smoothed = smooth_weights(smoothed, faces, positions, iterations=24, blend=0.60,
                                  threshold=0.0, band=girdle)
        smoothed = smooth_weights(smoothed, faces, positions, iterations=8, blend=0.45,
                                  threshold=0.0, band=hinges)
        smoothed = smooth_weights(smoothed, faces, positions, iterations=20, blend=0.55,
                                  threshold=0.0, band=lumbar)
        smoothed = smooth_weights(smoothed, faces, positions, iterations=16, blend=0.55,
                                  threshold=0.0, band=pelvis)
    else:
        smoothed = dense
    if trunk:
        smoothed = trunk_resmooth(smoothed, faces, positions, names, _joint_centres(document, names))
    after = _worst_edge_step(smoothed, faces, girdle)

    # Top four, then renormalise: the contract the validator enforces on the drawn asset.
    order = np.argsort(-smoothed, axis=1)[:, :MAX_INFLUENCES]
    picked = np.take_along_axis(smoothed, order, axis=1)
    picked[picked < 1e-4] = 0.0
    picked /= picked.sum(axis=1, keepdims=True)
    # Keep the slots in descending weight order, which is the order the exporter writes.
    rank = np.argsort(-picked, axis=1)
    picked = np.take_along_axis(picked, rank, axis=1)
    order = np.take_along_axis(order, rank, axis=1)

    _store(document, binary, attributes["JOINTS_0"], order.astype(np.uint8))
    _store(document, binary, attributes["WEIGHTS_0"], picked.astype(np.float32))
    _write_glb(out, document, binary)

    after_dense = np.zeros_like(dense)
    np.add.at(after_dense, (np.repeat(np.arange(len(picked)), MAX_INFLUENCES), order.reshape(-1)),
              picked.reshape(-1))
    moved = float(np.abs(after_dense - dense).sum(axis=1).max())
    return {
        "asset": os.path.basename(out),
        "vertices": int(len(positions)),
        "joints": len(names),
        "girdle_vertices": int(girdle.sum()),
        "hinge_vertices": int(hinges.sum()),
        "shoulder_edge_step_before": round(before, 4),
        "shoulder_edge_step_after": round(after, 4),
        "largest_vertex_weight_change": round(moved, 4),
        "influences_max": int((picked > 1e-5).sum(axis=1).max()),
        "weights_sum_min": round(float(picked.sum(axis=1).min()), 6),
        "weights_sum_max": round(float(picked.sum(axis=1).max()), 6),
        "bytes": os.path.getsize(out),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--npz", default=None)
    ap.add_argument("--out", required=True)
    ap.add_argument("--gender", default="male")
    ap.add_argument("--report", default=None)
    ap.add_argument("--check", action="store_true")
    ap.add_argument("--arm-abduction", type=float, default=ARM_ABDUCTION_DEGREES,
                    help="bind-stance arm abduction in degrees; 0 reproduces the arms-down stance")
    ap.add_argument("--resmooth", default=None,
                    help="rewrite a shipped body GLB's skin weights in place instead of building from npz")
    ap.add_argument("--trunk-only", action="store_true",
                    help="with --resmooth, run only the trunk pass on an already resmoothed body")
    a = ap.parse_args()
    if a.resmooth:
        report = resmooth_glb(a.resmooth, a.out, layer1=not a.trunk_only)
        if a.report:
            with open(a.report, "w") as fh:
                json.dump(report, fh, indent=1)
        print("RESMOOTH " + json.dumps(report))
        return
    if not a.npz or not a.report:
        raise SystemExit("--npz and --report are required unless --resmooth is given")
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
