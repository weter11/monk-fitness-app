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
sys.path.insert(0, HERE)
from seam_sync import coincident_groups, welded_index  # noqa: E402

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
# whole skull, so its pivots sit at the mesh's own neck junction (1.5199 m) and skull base (1.5308 m);
# the athletic bodies keep the older convention, where the head bone is the brow (1.5079 / 1.5806),
# because their bind — and the appearance cut on it — is built there. V1 raised the monk's head and
# neck 72.766 mm with the shared marker_map, so its pivots carry the same lift.
NECK_PIVOTS = {
    "male": {"Neck": 0.072766, "Head": 0.072766, "HeadTop_End": 0.072766},
    "female": {"Neck": 0.072766, "Head": 0.072766, "HeadTop_End": 0.072766},
    "monk": {"Neck": 0.0847596, "Head": 0.0109, "HeadTop_End": 0.2002},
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

# Roughness 0.68, not 0.55: at 0.55 the key light laid a white sheen across the chest and the face
# flattened into it. The albedo is a shade deeper so the lit skin keeps its form under that key; ACES
# tone mapping plus the three-band IBL now roll that key off instead of clipping it to white.
from character_constants import SKIN  # noqa: E402  # rgba, written as-is


def joint_positions(bones=None):
    pos = {}
    for name, parent, offset in (BONES if bones is None else bones):
        base = pos[parent] if parent else (0.0, 0.0, 0.0)
        pos[name] = (base[0] + offset[0], base[1] + offset[1], base[2] + offset[2])
    return pos


# The MPFB clavicle shelf caps the deltoid with a flat 1.489 m plateau that ends in a 93 mm
# vertical cliff at |x| = 0.09, and the old band cut left its own step at 0.155 (the crest stayed
# at 1.490 just inboard of the band while the band itself was pressed onto the arm line). Both read
# as a shoulder pad. The ridge is instead fitted as one monotone curve across the whole
# neck-base -> clavicle -> acromion -> outer-deltoid span and the surface is displaced onto it, so
# the silhouette falls continuously with no cliff, no horn and no shelf.
SHOULDER_RIDGE_X0 = 0.065        # neck base, lateral |x|
SHOULDER_RIDGE_X1 = 0.176        # outer deltoid, where the arm takes over
SHOULDER_RIDGE_BIN = 0.008       # ridge sample width; also the audit bin
SHOULDER_RIDGE_FLOOR = 1.300     # nothing below this height moves
SHOULDER_RIDGE_DEPTH = 0.110     # |z| slab the ridge is measured in
SHOULDER_RIDGE_DEGREE = 5        # degree of the ridge fit
SHOULDER_RIDGE_TAPER = 0.012     # C1 fade of the displacement at both ends of the span
SHOULDER_RIDGE_CAP = 1.420       # above this height the displacement is at full weight


def _axis_basis(up_axis):
    """(up, lateral, depth) column indices for a (x, y, z) vertex stream."""
    up = int(up_axis)
    lateral = 0 if up != 0 else 1
    depth = next(i for i in range(3) if i not in (up, lateral))
    return up, lateral, depth


def shoulder_ridge_samples(positions, up_axis=1, x0=SHOULDER_RIDGE_X0, x1=SHOULDER_RIDGE_X1,
                           step=SHOULDER_RIDGE_BIN):
    """Peak height per lateral bin of the shoulder slab: the silhouette the fix shapes."""
    up, lat, dep = _axis_basis(up_axis)
    p = np.asarray(positions, dtype=np.float64)
    ax = np.abs(p[:, lat])
    slab = (p[:, up] > SHOULDER_RIDGE_FLOOR) & (np.abs(p[:, dep]) < SHOULDER_RIDGE_DEPTH)
    slab &= (ax > x0 - 2.0 * step) & (ax < x1 + 2.0 * step)
    q, qx = p[slab], ax[slab]
    edges = np.arange(x0 - step, x1 + step + 1e-9, step)
    xs, ys, ns = [], [], []
    for i in range(len(edges) - 1):
        s = q[(qx >= edges[i]) & (qx < edges[i + 1])]
        if len(s):
            xs.append(0.5 * (edges[i] + edges[i + 1]))
            ys.append(float(s[:, up].max()))
            ns.append(int(len(s)))
    return np.array(xs), np.array(ys), np.array(ns)


def _ridge_fit(xs, ys):
    """Smoothed ridge and its monotone target, both from the same fit.

    Smoothing is what removes bin-to-bin noise from an 8 mm sample of a sparse shoulder; the monotone
    pass is what makes the curve incapable of turning back up, so the report can say "no horn" as a
    property of the curve instead of a tolerance on the measurement."""
    if len(xs) < SHOULDER_RIDGE_DEGREE + 2:
        return ys.copy(), ys.copy()
    centre = xs.mean()
    fit = np.polyval(np.polyfit(xs - centre, ys, SHOULDER_RIDGE_DEGREE), xs - centre)
    smoothed = fit.copy()
    for _ in range(2):
        smoothed[1:-1] = 0.25 * smoothed[:-2] + 0.5 * smoothed[1:-1] + 0.25 * smoothed[2:]
    target = np.minimum.accumulate(smoothed + 1e-9)
    target[0], target[-1] = smoothed[0], smoothed[-1]
    return smoothed, target


def _monotone_ridge(xs, ys):
    """Smooth monotone non-increasing target for the ridge, pinned to the data at both ends."""
    if len(xs) < SHOULDER_RIDGE_DEGREE + 2:
        return ys.copy()
    return _ridge_fit(xs, ys)[1]


def deltoid_peak_excess(positions, up_axis=1):
    """How far the shoulder silhouette departs from its smooth monotone target, in metres."""
    xs, ys, _ = shoulder_ridge_samples(positions, up_axis)
    if len(xs) < 3:
        return 0.0
    return float(np.abs(_monotone_ridge(xs, ys) - ys).max())


def round_deltoid_peaks(positions, up_axis=1, drop=0.55, floor=1.440, ceiling=1.520,
                        x0=0.125, x1=0.155):
    """Round the deltoid cap with a field that is smooth in both directions.

    The cut was a hard-edged vertical compression between y = 1.44 and 1.49, so the compression
    stopped dead at 1.49 and the surface carried a 42 mm step across that line — the "stepped" look.
    The band is now a smoothstep in height and the same smoothstep in |x|, which makes the
    displacement C1 everywhere and leaves no line to see. The drop is 0.55 rather than 0.85 because a
    smooth band's own slope multiplies the drop: above k = 0.66 the map is no longer monotone in
    height and the top of the band overtakes the bottom, which folds the surface. 0.55 keeps the
    map monotone with the same floor and keeps the cap proud of the arm instead of pressing it flat.
    """
    up, lat, _ = _axis_basis(up_axis)
    out = np.array(positions, dtype=np.float64, copy=True)
    y = out[:, up]
    ax = np.abs(out[:, lat])
    band = _smoothstep(y, floor, ceiling)
    lateral = _smoothstep(ax, x0, x1)
    out[:, up] = floor + (y - floor) * (1.0 - drop * lateral * band)
    return out


def smooth_chest_band(positions, faces, iterations=10, blend=0.5):
    """Soften the horizontal line the front-chest compression leaves under the pectorals.

    The measurement target that builds the ribcage ends in a clamp, and the surface keeps a groove
    where the clamp runs out (y ~ 1.22-1.26). A short Laplacian pass over that band, tapered to zero
    at both ends, blends the lower pectoral wall into the abdomen in every direction, so the chest
    reads as one surface instead of a shelf. It is applied after the shoulder pass and only moves the
    surface; weights, joints and morph deltas are untouched.
    """
    p = np.asarray(positions, dtype=np.float64)
    if len(p) == 0:
        return p
    out = p.copy()
    neighbours, weld_id = _surface_adjacency(out, faces)
    n_nodes = len(neighbours)
    node = np.zeros((n_nodes, 3), dtype=np.float64)
    np.add.at(node, weld_id, out)
    node /= np.maximum(np.bincount(weld_id, minlength=n_nodes)[:, None], 1)
    band = np.exp(-(((out[:, 1] - 1.215) / 0.050) ** 2))
    band *= 1.0 - _smoothstep(np.abs(out[:, 1] - 1.215), 0.090, 0.125)
    for _ in range(iterations):
        smoothed = node.copy()
        for i, ring in enumerate(neighbours):
            if ring:
                acc = np.zeros(3)
                for j, _length in ring:
                    acc += node[j]
                smoothed[i] = 0.5 * node[i] + 0.5 * acc / len(ring)
        node = smoothed
    out += band[:, None] * blend * (node[weld_id] - out)
    return out


def slope_shoulder_ridge(positions, faces, up_axis=1, inner=0.080, outer=0.170, drop=0.042):
    """Slope the trapezius and acromion down from the neck base instead of leaving a flat shelf.

    The old cap fixed the outer ridge at 1.48-1.49 while the clavicle sat at 1.47, so the front view
    read two wings. Raising the clavicle made the figure hunched because the defect was the outer
    shoulder, not the inner one. The anchor is now the neck-base ridge at |x| = 0.075, and the ridge
    falls by `drop` over the acromion at |x| = 0.170; the displacement is smoothed over the shoulder
    surface so there is no step where the arm takes over.
    """
    up, lat, _ = _axis_basis(up_axis)
    source = np.asarray(positions, dtype=np.float64)
    out = source.copy()
    y = out[:, up]
    ax = np.abs(out[:, lat])
    xs, ys, _ = shoulder_ridge_samples(out, up_axis)
    if len(xs) < 4:
        return out
    ridge = ys.copy()
    for _ in range(2):
        ridge[1:-1] = 0.25 * ridge[:-2] + 0.5 * ridge[1:-1] + 0.25 * ridge[2:]
    # Anchor on the clavicle/neck-base height, not on the measured ridge: at |x| = 0.075 the measured
    # peak is still the neck, ~1.56, and using it as the anchor asks for a target above the shoulder,
    # which is why the first pass lowered almost nothing.
    anchor = 1.475
    target = anchor - drop * _smoothstep(xs, inner, outer)
    lateral_shift = np.maximum(0.0, ridge - target)
    lateral_shift *= _smoothstep(xs, 0.086, 0.104)
    lateral_shift *= 1.0 - _smoothstep(xs, outer + 0.005, outer + 0.050)
    shift = np.zeros_like(out)
    shift[:, up] = -np.interp(ax, xs, lateral_shift) * _smoothstep(y, 1.335, 1.455)

    neighbours, weld_id = _surface_adjacency(out, faces)
    n_nodes = len(neighbours)
    node = np.zeros((n_nodes, 3), dtype=np.float64)
    np.add.at(node, weld_id, shift)
    node /= np.maximum(np.bincount(weld_id, minlength=n_nodes)[:, None], 1)
    for _ in range(6):
        smoothed = node.copy()
        for i, ring in enumerate(neighbours):
            if ring:
                acc = np.zeros(3)
                for j, _length in ring:
                    acc += node[j]
                smoothed[i] = 0.5 * node[i] + 0.5 * acc / len(ring)
        node = smoothed
    out += node[weld_id]

    # Relax the crest itself: filling the clavicle notch and rounding the cap cannot be done by the
    # one-way drop above, because the notch is lower than its neighbours. A short Laplacian pass on
    # the height of the shoulder band does both — the notch rises, the cap falls — and it is tapered
    # to zero before the neck and the arm so neither is dragged.
    ridge_y = np.zeros(n_nodes, dtype=np.float64)
    np.add.at(ridge_y, weld_id, out[:, up])
    ridge_y /= np.maximum(np.bincount(weld_id, minlength=n_nodes), 1)
    for _ in range(2):
        smoothed = ridge_y.copy()
        for i, ring in enumerate(neighbours):
            if ring:
                smoothed[i] = 0.65 * ridge_y[i] + 0.35 * sum(ridge_y[j] for j, _l in ring) / len(ring)
        ridge_y = smoothed
    ax = np.abs(out[:, lat])
    blend = _smoothstep(ax, 0.081, 0.090) * (1.0 - _smoothstep(ax, 0.178, 0.196))
    blend *= _smoothstep(out[:, up], 1.390, 1.420)
    out[:, up] += blend * (ridge_y[weld_id] - out[:, up])
    return out


def shoulder_ridge_report(positions, up_axis=1, step=SHOULDER_RIDGE_BIN):
    """Numeric audit of the shoulder silhouette: monotonicity, steps and shelves."""
    xs, ys, _ = shoulder_ridge_samples(positions, up_axis, step=step)
    if len(xs) < 4:
        return {"samples": []}
    drops = -np.diff(ys)
    inner = xs[:-1] < SHOULDER_RIDGE_X1 - 0.010
    cliffs = [{"x": round(float(xs[i]), 4), "mm": round(float(drops[i]) * 1000.0, 2)}
              for i in range(len(drops)) if drops[i] * 1000.0 > 32.0 and inner[i]]
    # a shelf is a stretch that falls by less than 2 mm over 16 mm; a dip is one that RISES over the
    # same distance. They are different defects and the old report filed both as "shelf".
    shelves, dips = [], []
    for i in range(len(xs) - 2):
        if xs[i] >= SHOULDER_RIDGE_X1 - 0.020:
            continue
        fall = float(ys[i] - ys[i + 2]) * 1000.0
        if fall < -2.0:
            dips.append({"x": round(float(xs[i]), 4), "mm": round(-fall, 2)})
        elif fall < 2.0:
            shelves.append({"x": round(float(xs[i]), 4), "mm": round(fall, 2)})
    horns = [{"x": round(float(xs[i]), 4), "mm": round(float(ys[i] - max(ys[i - 1], ys[i + 1])) * 1000.0, 2)}
             for i in range(1, len(xs) - 1)
             if ys[i] - max(ys[i - 1], ys[i + 1]) > 0.004 and xs[i] < SHOULDER_RIDGE_X1 - 0.010]
    flat = [1 if (ys[i] - ys[i + 3]) < 0.0015 and xs[i] < SHOULDER_RIDGE_X1 - 0.024 else 0
            for i in range(len(xs) - 3)]
    run = best = 0
    for f in flat:
        run = run + 1 if f else 0
        best = max(best, run)
    return {"samples": [[round(float(x), 4), round(float(y), 4)] for x, y in zip(xs, ys)],
            "monotone_violations": int((np.diff(ys) > 0.002).sum()),
            "max_drop_mm": round(float(drops.max()) * 1000.0, 2),
            "cliffs": cliffs, "shelves": shelves, "dips": dips, "horns": horns,
            "max_horn_mm": round(max([h["mm"] for h in horns], default=0.0), 2),
            "max_dip_mm": round(max([d["mm"] for d in dips], default=0.0), 2),
            "longest_shelf_mm": round(best * (step / 0.008) * 24.0, 1),
            "fall_75_170_mm": round(float(np.interp(0.075, xs, ys) - np.interp(0.170, xs, ys)) * 1000.0, 2)}


def smooth_vertex_normals(positions, faces, weld=True):
    """Area-weighted vertex normals, shared across co-located vertices so seams stay smooth."""
    pos = np.asarray(positions, dtype=np.float64)
    tri = pos[np.asarray(faces, dtype=np.int64).reshape(-1, 3)]
    face_normals = np.cross(tri[:, 1] - tri[:, 0], tri[:, 2] - tri[:, 0])
    normals = np.zeros_like(pos)
    np.add.at(normals, np.asarray(faces).reshape(-1, 3)[:, 0], face_normals)
    np.add.at(normals, np.asarray(faces).reshape(-1, 3)[:, 1], face_normals)
    np.add.at(normals, np.asarray(faces).reshape(-1, 3)[:, 2], face_normals)
    if weld:
        # Coincident grouping, not a rounded lattice: seam copies sit up to a few microns apart
        # and can straddle a lattice cell boundary, which left their normals unwelded.
        groups = coincident_groups(pos)
        node, sizes = welded_index(groups, len(pos))
        grouped = np.zeros((sizes.size, 3))
        np.add.at(grouped, node, normals)
        normals = grouped[node]
    length = np.linalg.norm(normals, axis=1, keepdims=True)
    return np.divide(normals, np.maximum(length, 1e-12))


class Buffer:
    def __init__(self):
        self.data = bytearray()
        self.views = []
        self.accessors = []

    def add(self, array, component_type, type_, count, target=None, min_=None, max_=None):
        # The accessor declares its component width, the buffer is written from the array's own dtype,
        # and nothing downstream re-checks the two agree: a float64 array under a 5126 accessor reads
        # back as garbage in every consumer. Pin the width here instead of trusting the caller.
        item = {5120: 1, 5121: 1, 5122: 2, 5123: 2, 5125: 4, 5126: 4}[component_type]
        array = np.ascontiguousarray(array)
        if array.dtype.itemsize != item:
            raise SystemExit("buffer accessor %d wants %d-byte components, got %s"
                             % (len(self.accessors), item, array.dtype))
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


# The `lat tear` is a weight bleed, not a geometry fold: `LeftArm`/`RightArm` carry 0.15-0.22 of
# the back's latissimus/scapula verts, so an 82 degree forward arm swing drags those back verts
# outward into a sharp spike. The fix removes ONLY that bleed — on the anatomically-fixed posterior
# ribcage — and leaves every outboard arm/deltoid/elbow vertex at its original smooth weight. A
# binary torso/arm cut (the first attempt at this fix) classified inner-arm/elbow verts as torso,
# zeroed their arm weight and produced a hard 1.0 -> 0.0 cliff (L1 step ~1.88) that pinned the
# inner arm to the chest when the arms reach forward in AirSquat.
#
# The cleaned set is the surface strip the back-deformation gate measures: torso-dominant, posterior
# (nz < -0.15), inside the trunk cylinder, from hips+0.08 to neck+0.02 in rest Y. It is computed
# from the AUTHORITATIVE smooth weights (HEAD reference) before any edit, so it cannot grow into the
# arm. Only these joints actually diverge from the trunk under the swing; Scapula/Shoulder translate
# with the chest, so they are torso joints and are never removed.
ARM_FALLOFF_WIDTH = 0.14
ARM_JOINTS = ("LeftArm", "RightArm", "LeftForeArm", "RightForeArm", "LeftHand", "RightHand")
TORSO_JOINTS = ("Hips", "Spine", "Chest", "Neck", "LeftScapula", "RightScapula",
                "LeftShoulder", "RightShoulder")
# Removed arm weight is handed to these spine-chain joints where possible. They are NOT in the seven
# shoulder columns MonkCharacterTest measures (Chest/Scapula/Shoulder/Arm), so the hand-off cannot
# inflate its L1 step; it lands on joints that legitimately own the posterior trunk.
TORSO_HANDOFF = ("Hips", "Spine", "Neck")
# Anatomical posterior-ribcage gate. The Y window / normal threshold mirror the test's back band;
# X stays inside the trunk cylinder so the deltoid and inner upper arm are never eligible.
ARM_SPLIT_Y_LO = 0.60
ARM_SPLIT_Y_HI = 1.52
ARM_SPLIT_X_MAX = 0.19
# A vertex with at least this much arm weight is outboard limb skin and must keep every bit of it.
# 0.40 covers the whole posterior ribcage (its humerus bleed peaks near 0.36) while leaving the
# deltoid/inner-arm/elbow untouched and the shoulder L1 step comfortably below the 0.75 ceiling.
ARM_SPLIT_ARM_SHARE_MAX = 0.40


def _surface_adjacency(positions, faces, weld=1e-5):
    """Undirected surface graph with Euclidean lengths, welded across UV-seam duplicates.

    MakeHuman unwraps by splitting along chart boundaries, so the shipped mesh is ~375 disjoint
    islands and a plain edge flood cannot cross a seam. Welding coincident vertices into one node
    restores the continuous surface the geodesic split has to grow over. Returns the neighbour lists
    over the welded nodes plus the vertex->node map.
    """
    groups = coincident_groups(positions, tol=weld)
    weld_id, counts = welded_index(groups, len(positions))
    n_nodes = len(counts)
    edges = np.concatenate([faces[:, [0, 1]], faces[:, [1, 2]], faces[:, [2, 0]]], axis=0)
    edges = np.unique(np.sort(edges, axis=1), axis=0)
    edges = edges[edges[:, 0] != edges[:, 1]]
    node_edges = np.unique(np.sort(weld_id[edges], axis=1), axis=0)
    node_edges = node_edges[node_edges[:, 0] != node_edges[:, 1]]
    # Node positions are the mean of the welded copies, so edge lengths match the drawn surface.
    node_pos = np.zeros((n_nodes, 3), dtype=np.float64)
    np.add.at(node_pos, weld_id, positions)
    node_pos /= np.maximum(counts[:, None], 1)
    lengths = np.linalg.norm(node_pos[node_edges[:, 0]] - node_pos[node_edges[:, 1]], axis=1)
    neighbours = [[] for _ in range(n_nodes)]
    for (i, j), length in zip(node_edges, lengths):
        neighbours[i].append((j, length))
        neighbours[j].append((i, length))
    return neighbours, weld_id


def _geodesic(neighbours, seeds):
    """Multi-source Dijkstra: the shortest distance along the surface from any seed to every node."""
    import heapq
    dist = np.full(len(neighbours), np.inf, dtype=np.float64)
    heap = []
    for seed in seeds:
        node = int(seed)
        if dist[node] > 0.0:
            dist[node] = 0.0
            heapq.heappush(heap, (0.0, node))
    while heap:
        d, i = heapq.heappop(heap)
        if d > dist[i] + 1e-12:
            continue
        for j, length in neighbours[i]:
            nd = d + length
            if nd < dist[j] - 1e-12:
                dist[j] = nd
                heapq.heappush(heap, (nd, j))
    return dist


def torso_arm_split(weights, faces, positions, normals, names, centres=None):
    """Remove humerus bleed from the posterior ribcage WITHOUT a hard torso/arm cliff.

    The `lat tear` is a weight bleed, not a geometry fold: `LeftArm`/`RightArm` carry 0.15-0.22 of
    the back's latissimus/scapula verts, so an 82 degree forward arm swing drags those back verts
    outward into a sharp spike. The previous fix used a binary torso/arm cut that also classified
    inner upper-arm and elbow verts as torso, zeroed their arm weight, and left a hard 1.0 -> 0.0
    cliff (L1 step ~1.88). That pinned the inner arm/elbow to `Chest`/`Spine` and tented the skin
    whenever the arms reached forward in `AirSquat`.

    This version keeps the original smooth limb weights everywhere outboard of the axilla. It gates
    the bleed removal STRICTLY to the anatomically-fixed posterior ribcage: posterior surface, inside
    the trunk cylinder, arm share below 0.40, and inside the back's rest-Y window (Hips+0.08 ..
    Neck+0.02, mirroring the test). No arm, elbow or deltoid vertex is eligible. Removed arm
    weight is handed to Spine/Neck/Hips where possible (outside the seven L1 shoulder columns), so
    the shoulder ramp stays below the 0.75 strict ceiling. No vertex position, normal, node, or
    rest transform is touched.
    """
    positions = np.asarray(positions, dtype=np.float64)
    faces = np.asarray(faces, dtype=np.int64).reshape(-1, 3)
    normals = np.asarray(normals, dtype=np.float64)
    weights = np.asarray(weights, dtype=np.float64).copy()

    arm_idx = np.asarray([names.index(n) for n in ARM_JOINTS if n in names], dtype=np.int64)
    torso_idx = np.asarray([names.index(n) for n in TORSO_JOINTS if n in names], dtype=np.int64)
    handoff_idx = np.asarray([names.index(n) for n in TORSO_HANDOFF if n in names], dtype=np.int64)
    if not len(arm_idx) or not len(torso_idx):
        return weights

    x, y, _ = positions[:, 0], positions[:, 1], positions[:, 2]
    arm_share = weights[:, arm_idx].sum(axis=1)

    # Fixed anatomical gate, computed BEFORE any edit so it cannot drift into the arm. The Y window
    # and posterior-normal threshold mirror SquatBackDeformationTest's upper-back band exactly;
    # |x| stays inside the trunk cylinder so the deltoid and inner upper arm are never eligible.
    # `arm_share < 0.40` is the user's "arm_weight < 0.25" gate widened just enough to cover every
    # torso-dominant back vertex (their humerus bleed peaks at 0.36). It is a superset of the dynamic
    # band, so cleaning it cannot grow that band into the arm. Outboard limb skin (arm_share >= 0.40)
    # keeps every bit of its smooth HEAD weight.
    if centres is not None:
        low_y = centres["Hips"][1] + 0.08
        high_y = centres["Neck"][1] + 0.02
    else:
        low_y, high_y = ARM_SPLIT_Y_LO, ARM_SPLIT_Y_HI
    posterior = normals[:, 2] < -0.15
    inside_trunk = np.abs(x) < ARM_SPLIT_X_MAX
    in_y = (y >= low_y) & (y <= high_y)
    gate = posterior & inside_trunk & in_y & (arm_share < ARM_SPLIT_ARM_SHARE_MAX)
    # A UV-split copy can differ only by its normal; if one copy enters the gate the cleanup must
    # cover the whole coincident group, otherwise the seam splits.
    groups = coincident_groups(positions)
    if groups:
        node, sizes = welded_index(groups, len(positions))
        gate_node = np.zeros(len(sizes), dtype=bool)
        np.logical_or.at(gate_node, node, gate)
        gate = gate_node[node]
    if not gate.any():
        return weights

    # Re-clean as a fixed point: after each pass no gate vertex may carry arm weight in any of the
    # four stored slots. Top-4 renormalisation can otherwise resurrect a sliver from a neighbour.
    for _ in range(4):
        remove = np.where(gate, arm_share, 0.0)
        if remove.max() <= 1e-9:
            break
        add = np.zeros_like(weights)
        for v in np.flatnonzero(remove > 1e-9):
            hand = weights[v, handoff_idx].sum()
            if hand > 1e-6:
                add[v, handoff_idx] = weights[v, handoff_idx] / hand * remove[v]
            else:
                all_t = weights[v, torso_idx]
                total = all_t.sum()
                if total > 1e-6:
                    add[v, torso_idx] = all_t / total * remove[v]
                else:
                    add[v, torso_idx[0]] = remove[v]
        for c in arm_idx:
            weights[:, c] -= np.where(arm_share > 1e-9,
                                      weights[:, c] / np.maximum(arm_share, 1e-9) * remove, 0.0)
        weights += add
        total = weights.sum(axis=1, keepdims=True)
        weights = np.divide(weights, total, out=np.zeros_like(weights), where=total > 1e-12)
        arm_share = weights[:, arm_idx].sum(axis=1)

    # No diffusion after this point. The gate is the LAST operation: any Laplacian pass over the
    # girdle reaches the cleaned posterior ribcage and re-bleeds humerus weight from the axilla,
    # which resurrects the very `lat tear` spike this split removes. The authoritative HEAD weights
    # are already a smooth shoulder ramp (max L1 step ~0.26), so removing the small bleed on the
    # back leaves a smooth axilla hand-over without a second smoothing pass. No arm vertex is
    # pinned to Chest/Spine and no posterior ribcage vertex is pulled by LeftArm/RightArm.
    total = weights.sum(axis=1, keepdims=True)
    return np.divide(weights, total, out=np.zeros_like(weights), where=total > 1e-12)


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


def build(npz_path, out_path, gender, check, bones=None, legacy_shaping=False):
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

    # Legacy shaping is opt-in for the clean PR-2a export path: the raw MPFB2 surface keeps its own
    # shoulder ridge and chest wall instead of having the deltoid cap rounded and the girdle sloped.
    if legacy_shaping:
        if deltoid_peak_excess(positions) > 0.002:
            positions = round_deltoid_peaks(positions).astype(np.float32)
        positions = slope_shoulder_ridge(positions, faces).astype(np.float32)

    # Seam copies are welded for shading and microless triangles dropped before anything is written,
    # so the index and normal streams agree with the surface the skin is drawn on.
    faces, normals = repair_surface(positions, normals, faces)
    # Full-body smooth normals after every transform: torso, deltoids, arms, hands and fingers all
    # share one welded normal field, so no seam copy or arm subset can draw a hard crease.
    normals = smooth_vertex_normals(positions, faces, weld=True).astype(np.float32)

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


def resmooth_glb(src, out, layer1=True, trunk=True, torso_arm=True, rebake_skin=True):
    """Re-diffuse the skin weights of a shipped body without touching a single vertex.

    Layer 1's shoulder problem is a weight problem, not a geometry problem: the trapezius hands the
    whole deltoid to `Arm` in one edge, so at ninety degrees of abduction the shoulder creases like a
    box. The GLB is therefore rewritten in place — geometry, node graph and every rest transform stay
    bit-identical — which keeps the bind vertices bit-identical and the muscle meshes contained. The
    geodesic torso/arm partition runs LAST so no diffusion pass can re-bleed humerus weight onto the
    posterior ribcage. `rebake_skin` additionally refreshes the Skin material's base colour/roughness
    from the single source of truth (`character_materials.json`), so the darker albedo reaches device.
    """
    document, binary = _read_glb(src)
    binary = bytearray(binary)
    primitive = _skinned_primitive(document)
    attributes = primitive["attributes"]
    names = [document["nodes"][i]["name"] for i in document["skins"][0]["joints"]]
    positions = _accessor(document, binary, attributes["POSITION"]).astype(np.float64)
    normals = _accessor(document, binary, attributes["NORMAL"]).astype(np.float64)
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
    # Final authority: no diffusion above may have re-bled humerus weight onto the back. This is the
    # fix for the `lat tear` spike at p=0.5/1.0 when the arms swing ~82 degrees forward.
    if torso_arm:
        centres_by_index = _joint_centres(document, names)
        centres = {name: centres_by_index[index] for index, name in enumerate(names)}
        smoothed = torso_arm_split(smoothed, faces, positions, normals, names, centres)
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
    if rebake_skin:
        # Mirrors build(): a flat body draws `SKIN["baseColor"]` directly. A textured body already
        # bakes its albedo into baseColorTexture, so an absolute factor would double-darken it;
        # instead apply the same relative darkening the config change made (new/old authored albedo)
        # as a tint. Roughness drops with it so the new specular IBL resolves muscle planes, not sheen.
        # (The old authored albedo is the pre-fix value from character_materials.json.)
        old_albedo = (0.72, 0.60, 0.51)
        tint = [round(SKIN["baseColor"][i] / old_albedo[i], 6) for i in range(3)] + [1.0]
        for material in document.get("materials", []) or []:
            if not isinstance(material, dict) or material.get("name") != "Skin":
                continue
            pbr = material.setdefault("pbrMetallicRoughness", {})
            textured = "baseColorTexture" in pbr
            pbr["baseColorFactor"] = tint if textured else list(SKIN["baseColor"])
            pbr["roughnessFactor"] = SKIN["roughness"]
            pbr["metallicFactor"] = SKIN["metallic"]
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


def smooth_chest_glb(src, out):
    """Run only the lower-chest band on an already-sloped body (the shoulder pass is not idempotent)."""
    document, binary = _read_glb(src)
    binary = bytearray(binary)
    primitive = _skinned_primitive(document)
    attributes = primitive["attributes"]
    positions = _accessor(document, binary, attributes["POSITION"]).astype(np.float64)
    faces = _accessor(document, binary, primitive["indices"]).reshape(-1, 3).astype(np.int64)
    shaped = smooth_chest_band(positions, faces)
    moved = np.linalg.norm(shaped - positions, axis=1)
    normals = smooth_vertex_normals(shaped, faces)
    _store(document, binary, attributes["POSITION"], shaped.astype(np.float32))
    _store(document, binary, attributes["NORMAL"], normals.astype(np.float32))
    _write_glb(out, document, binary)
    return {"asset": os.path.basename(out), "moved_vertices": int((moved > 1e-6).sum()),
            "max_move_mm": round(float(moved.max()) * 1000, 2)}


def slope_shoulders_glb(src, out):
    """Apply only the new shoulder slope and lower-chest band to an already-built body.

    `round_deltoids_glb` also runs `round_deltoid_peaks`, which is not idempotent: running it again on
    an asset that already had it would compress the cap a second time. This entry point is for the
    shipped athletic bodies, which were rounded in the previous pass and now need the slope, not
    another rounding.
    """
    document, binary = _read_glb(src)
    binary = bytearray(binary)
    primitive = _skinned_primitive(document)
    attributes = primitive["attributes"]
    positions = _accessor(document, binary, attributes["POSITION"]).astype(np.float64)
    faces = _accessor(document, binary, primitive["indices"]).reshape(-1, 3).astype(np.int64)
    before_normals = _accessor(document, binary, attributes["NORMAL"]).astype(np.float32)
    shaped = slope_shoulder_ridge(positions, faces)
    shaped = smooth_chest_band(shaped, faces)
    moved = np.linalg.norm(shaped - positions, axis=1)
    normals = before_normals.copy()
    fresh = smooth_vertex_normals(shaped, faces).astype(np.float32)
    normals[moved > 1e-6] = fresh[moved > 1e-6]
    _store(document, binary, attributes["POSITION"], shaped.astype(np.float32))
    _store(document, binary, attributes["NORMAL"], normals)
    _write_glb(out, document, binary)
    return {"asset": os.path.basename(out), "vertices": len(positions),
            "moved_vertices": int((moved > 1e-6).sum()),
            "max_move_mm": round(float(moved.max()) * 1000, 2),
            "ridge": shoulder_ridge_report(shaped)}


def clear_posterior_arm_weight(src, out):
    """Hand the posterior ribcage back to the chest after the shoulder cap has been lowered.

    Dropping the acromion moves the deltoid/scapula boundary down, so a few vertices that the geodesic
    split had classified as arm now sit in the upper-back band. Reassign just those: arm-chain weight
    behind the scapular plane is moved to Chest, everything outboard keeps its arm weights.
    """
    document, binary = _read_glb(src)
    binary = bytearray(binary)
    primitive = _skinned_primitive(document)
    attributes = primitive["attributes"]
    names = [document["nodes"][i]["name"] for i in document["skins"][0]["joints"]]
    positions = _accessor(document, binary, attributes["POSITION"]).astype(np.float64)
    normals = _accessor(document, binary, attributes["NORMAL"]).astype(np.float64)
    joints = _accessor(document, binary, attributes["JOINTS_0"]).astype(np.int64)
    weights = _accessor(document, binary, attributes["WEIGHTS_0"]).astype(np.float64)
    dense = np.zeros((len(positions), len(names)), dtype=np.float64)
    np.add.at(dense, (np.repeat(np.arange(len(positions)), 4), joints.reshape(-1)), weights.reshape(-1))
    arm = [names.index(n) for n in
           ("LeftArm", "RightArm", "LeftForeArm", "RightForeArm", "LeftHand", "RightHand")
           if n in names]
    torso = [names.index(n) for n in
             ("Hips", "Spine", "Chest", "Neck", "LeftShoulder", "RightShoulder",
              "LeftScapula", "RightScapula") if n in names]
    chest = names.index("Chest") if "Chest" in names else names.index("Spine")
    dominant = np.argmax(dense, axis=1)
    torso_owned = np.isin(dominant, torso)
    posterior = torso_owned & (positions[:, 1] > 1.15) & (normals[:, 2] < -0.15)
    handed = posterior & (dense[:, arm].sum(axis=1) > 0.001)
    rows = np.flatnonzero(handed)
    moved_rows = dense[rows][:, arm].sum(axis=1)
    moved = float(moved_rows.sum())
    dense[rows[:, None], np.array(arm)[None, :]] = 0.0
    dense[rows, chest] += moved_rows
    total = dense.sum(axis=1, keepdims=True)
    dense = np.divide(dense, total, out=np.zeros_like(dense), where=total > 1e-12)
    order = np.argsort(-dense, axis=1)[:, :4]
    top = np.take_along_axis(dense, order, axis=1)
    top /= np.maximum(top.sum(axis=1, keepdims=True), 1e-12)
    _store(document, binary, attributes["JOINTS_0"], order.astype(np.uint8))
    _store(document, binary, attributes["WEIGHTS_0"], top.astype(np.float32))
    _write_glb(out, document, binary)
    return {"asset": os.path.basename(out), "vertices_handed_to_chest": int(handed.sum()),
            "weight_moved": round(moved, 4)}


def round_deltoids_glb(src, out, legacy_shaping=False):
    """Shape a shipped body in place: shoulder slope and the lower-chest band.

    The re-export path from npz recomputes the whole skin field, which is how a rebuild can lose the
    smooth upper-back/arm split the lat-tear fix pinned. This path moves only POSITION/NORMAL in the
    shoulder and lower-chest bands: JOINTS_0, WEIGHTS_0, targets, materials and the node graph stay
    byte-identical. With legacy shaping off (the PR-2a clean path) all three passes are skipped and
    only the full-body welded normal stream is refreshed.
    """
    document, binary = _read_glb(src)
    binary = bytearray(binary)
    primitive = _skinned_primitive(document)
    attributes = primitive["attributes"]
    positions = _accessor(document, binary, attributes["POSITION"]).astype(np.float64)
    faces = _accessor(document, binary, primitive["indices"]).reshape(-1, 3).astype(np.int64)
    before = deltoid_peak_excess(positions)
    rounded = positions
    if legacy_shaping:
        rounded = round_deltoid_peaks(positions)
        rounded = slope_shoulder_ridge(rounded, faces)
        rounded = smooth_chest_band(rounded, faces)
    moved = np.linalg.norm(rounded - positions, axis=1)
    normals = smooth_vertex_normals(rounded, faces)
    _store(document, binary, attributes["POSITION"], rounded.astype(np.float32))
    _store(document, binary, attributes["NORMAL"], normals.astype(np.float32))
    _write_glb(out, document, binary)
    report = {"asset": os.path.basename(out), "vertices": len(positions),
              "moved_vertices": int((moved > 1e-6).sum()),
              "max_drop_mm": round(float(moved.max()) * 1000, 2),
              "peak_excess_before_mm": round(before * 1000, 2),
              "peak_excess_after_mm": round(deltoid_peak_excess(rounded) * 1000, 3)}
    return report


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--npz", default=None)
    ap.add_argument("--out", required=True)
    ap.add_argument("--gender", default="male")
    ap.add_argument("--report", default=None)
    ap.add_argument("--check", action="store_true")
    ap.add_argument("--arm-abduction", type=float, default=ARM_ABDUCTION_DEGREES,
                    help="bind-stance arm abduction in degrees; 0 reproduces the arms-down stance")
    ap.add_argument("--legacy-shaping", action="store_true",
                    help="re-enable round_deltoid_peaks / slope_shoulder_ridge / round-deltoids")
    ap.add_argument("--clean-normals-recheck", action="store_true",
                    help="accepted for symmetry with the clean export path; normals are always recomputed")
    ap.add_argument("--resmooth", default=None,
                    help="rewrite a shipped body GLB's skin weights in place instead of building from npz")
    ap.add_argument("--trunk-only", action="store_true",
                    help="with --resmooth, run only the trunk pass on an already resmoothed body")
    ap.add_argument("--geodesic-split", action="store_true",
                    help="with --resmooth, run ONLY the geodesic torso/arm split + skin rebake "
                         "(skips the legacy layer1/trunk diffusion, which re-bleeds humerus weight "
                         "onto the ribcage); this is the sanctioned re-export for the lat-tear fix")
    ap.add_argument("--round-deltoids", default=None,
                    help="round a shipped body GLB's deltoid cap in place; weights and joints are "
                         "left untouched so the pinned upper-back/arm split survives")
    a = ap.parse_args()
    if a.round_deltoids:
        report = round_deltoids_glb(a.round_deltoids, a.out, legacy_shaping=a.legacy_shaping)
        if a.report:
            with open(a.report, "w") as fh:
                json.dump(report, fh, indent=1)
        print("DELTOID " + json.dumps(report))
        return
    if a.resmooth:
        if a.geodesic_split:
            report = resmooth_glb(a.resmooth, a.out, layer1=False, trunk=False,
                                  torso_arm=True, rebake_skin=True)
        else:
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
                             shoulder=SHOULDER_METRES.get(a.gender)),
                   legacy_shaping=a.legacy_shaping)
    with open(a.report, "w") as fh:
        json.dump(report, fh, indent=1)
    print("GLB " + json.dumps(report))
    if a.check and report["problems"]:
        raise SystemExit("; ".join(report["problems"]))


if __name__ == "__main__":
    main()
