#!/usr/bin/env python3
"""Generate a continuous anatomical body from the MPFB2 base mesh, bound to Monk's 52-bone rig.

Run headless,
    blender --background --factory-startup --python scripts/character/mpfb/generate_body.py -- \
        --gender male --out app/src/main/assets/characters/humanoid_athletic.glb --report /tmp/male.json

What is replaced is only the surface: a MakeHuman/MPFB single-manifold skin instead of the union of
elliptical tubes. Every joint, parent and rest offset is the frozen table below (copied from
`generate_humanoid_v2`, asserted against the shipped asset) — no second rig is introduced.

The transfer is linear blend skinning written out, not a Blender operator:

    v' = sum_i w_i * T_i(v),   T_i = our frame_i o (mh frame_i)^-1

with the axial part of each residual scaled by (our length / MH length), so joint centres land exactly
on our rig while limb cross-sections are untouched. Weights merge many-to-one where the MH rig is finer
than ours (Spine+Spine1 -> Spine, Spine2 -> Chest, three finger segments -> one bone), then prune to the
four largest and renormalise — the validator's contract.
"""

import argparse
import collections
import json
import math
import os
import sys
import tempfile

import bpy
import numpy as np
from mathutils import Quaternion, Vector

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))
sys.path.insert(0, HERE)

# The bind stance comes from the writer, not a second copy of it: `bones_for` re-expresses the joint
# table below at the arm abduction this body is bound in, so the mesh's warp targets and the exported
# nodes cannot drift apart.
from export_glb import SHOULDER_METRES, bones_for, repair_surface  # noqa: E402
from character_constants import ARM_ABDUCTION_DEGREES  # noqa: E402

# --------------------------------------------------------------------------- the frozen skeleton
# (name, parent, rest offset from the parent) in glTF space: Y up, metres, +Z forward.
MESH_BONES = [
    ('Hips', None, (-0.0, 0.95, 0.0)),
    ('Spine', 'Hips', (0.0, 0.0, 0.0)),
    ('Chest', 'Spine', (0.0, 0.4851064, 0.0)),
    # Mesh-space pivots. `warp_to_rig` slides each bone region onto these points, so this table is
    # what authored the surface's height; the runtime rig's neck/head pivots are written by
    # export_glb.py at the mesh's own landmarks (1.5199 / 1.5308 for the monk, 1.5079 / 1.5806 for the
    # athletic bodies). Following them here would drag the head down and re-cut the subdivision
    # threshold.
    ('Neck', 'Chest', (0.0, 0.072766, 0.0)),
    ('Head', 'Neck', (0.0, 0.072766, 0.0)),
    ('HeadTop_End', 'Head', (0.0, 0.072766, 0.0)),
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

# The arms-down rows above are the writer's own table; the stance is applied once, here.
BONES = bones_for(ARM_ABDUCTION_DEGREES, MESH_BONES, shoulder=SHOULDER_METRES["male"])

# Which MPFB/Mixamo bones feed which of ours, proximal first. An empty list is a bone the engine
# drives but no skin follows — legal, and what the mannequin also shipped.
MH_SOURCES = {
    "Hips": ["Hips"],
    "Spine": ["Spine", "Spine1"],
    "Chest": ["Spine2"],
    "Neck": ["Neck"],
    "Head": ["Head"],
    "HeadTop_End": [],
    "LeftShoulder": [],
    "LeftScapula": ["LeftShoulder"],
    "LeftArm": ["LeftArm"],
    "LeftForeArm": ["LeftForeArm"],
    "LeftHand": ["LeftHand"],
    "LeftHandThumb": ["LeftHandThumb1"],
    "LeftHandIndex": ["LeftHandIndex1"],
    "LeftHandMiddle": ["LeftHandMiddle1"],
    "LeftHandRing": ["LeftHandRing1"],
    "LeftHandPinky": ["LeftHandPinky1"],
    "LeftHandThumb2": ["LeftHandThumb2", "LeftHandThumb3"],
    "LeftHandIndex2": ["LeftHandIndex2"],
    "LeftHandIndex3": ["LeftHandIndex3"],
    "LeftHandMiddle2": ["LeftHandMiddle2"],
    "LeftHandMiddle3": ["LeftHandMiddle3"],
    "LeftHandRing2": ["LeftHandRing2"],
    "LeftHandRing3": ["LeftHandRing3"],
    "LeftHandPinky2": ["LeftHandPinky2"],
    "LeftHandPinky3": ["LeftHandPinky3"],
    "RightShoulder": [],
    "RightScapula": ["RightShoulder"],
    "RightArm": ["RightArm"],
    "RightForeArm": ["RightForeArm"],
    "RightHand": ["RightHand"],
    "RightHandThumb": ["RightHandThumb1"],
    "RightHandIndex": ["RightHandIndex1"],
    "RightHandMiddle": ["RightHandMiddle1"],
    "RightHandRing": ["RightHandRing1"],
    "RightHandPinky": ["RightHandPinky1"],
    "RightHandThumb2": ["RightHandThumb2", "RightHandThumb3"],
    "RightHandIndex2": ["RightHandIndex2"],
    "RightHandIndex3": ["RightHandIndex3"],
    "RightHandMiddle2": ["RightHandMiddle2"],
    "RightHandMiddle3": ["RightHandMiddle3"],
    "RightHandRing2": ["RightHandRing2"],
    "RightHandRing3": ["RightHandRing3"],
    "RightHandPinky2": ["RightHandPinky2"],
    "RightHandPinky3": ["RightHandPinky3"],
    "LeftUpLeg": ["LeftUpLeg"],
    "LeftLeg": ["LeftLeg"],
    "LeftFoot": ["LeftFoot"],
    "LeftToeBase": ["LeftToeBase"],
    "RightUpLeg": ["RightUpLeg"],
    "RightLeg": ["RightLeg"],
    "RightFoot": ["RightFoot"],
    "RightToeBase": ["RightToeBase"],
}

OUR_BONES = list(MH_SOURCES.keys())
MAX_INFLUENCES = 4

# Per-bone axis masks on the offset. The clavicle is the one joint our skeleton puts 7 cm behind the
# real one (every other joint lies within 2 cm of the y=0 plane), so it rises with the shoulder
# girdle but does not drag the chest backwards.
OFFSET_AXES = {"LeftScapula": (1.0, 0.0, 1.0), "RightScapula": (1.0, 0.0, 1.0)}

# Athletic presets: the macro targets the app's skins are cut for.
#
# `gender` is MPFB's own scale — 0.0 female, 1.0 male. The presets used to carry it inverted, so the
# asset named `humanoid_athletic` was a female body and `humanoid_female_athletic` a male one; the two
# differed by a whole silhouette, not by the muscle slider. `cupsize` is inert on a male body and
# carries the bust on a female one, which is what the muscle atlas is clamped against.
#
# The monk is his own row rather than the male's: a figure is identified by its frame, and the two
# people the app draws are an athletic adult and a lean, long-necked ascetic, not one body twice.
PRESETS = {
    "male": dict(gender=1.0, muscle=0.80, weight=0.45, height=0.52, proportions=0.55, cupsize=0.0),
    "female": dict(gender=0.0, muscle=0.62, weight=0.42, height=0.50, proportions=0.40, cupsize=0.82, firmness=1.0),
    "monk": dict(gender=1.0, muscle=0.70, weight=0.40, height=0.52, proportions=0.55, cupsize=0.0),
}

# Beyond the macro blend, per-gender measurement targets. A macro preset alone still leaves both
# bodies near the average silhouette; these move the measurements the brief names (shoulder span,
# hip circumference, waist, pectoral mass, bust) and are the reason the two read as two people.
# `TargetService.set_target_value` only rewrites an existing shape key, so each is loaded as one.
TARGETS = {
    "male": (
        ("measure-shoulder-dist-incr", 0.55),
        ("measure-hips-circ-decr", 0.40),
        ("torso-muscle-pectoral-decr", 0.60),
        # Front-chest depth and torso depth come down together so the clavicle-to-navel line is one
        # continuous fall. 0.95 clamped the sternum so hard against 0.85 of the torso depth that the
        # surface folded where the clamp ran out — a horizontal crease under the pectoral. At 0.60 the
        # fold moved but stayed legible, so the pinch is now 0.30 and the crease is smoothed at the
        # surface as well: the pectoral mass needs to sit on the ribcage, not on a shelf.
        ("measure-frontchest-dist-decr", 0.30),
        ("torso-scale-depth-decr", 0.72),
        ("measure-waist-circ-decr", 0.30),
    ),
    # The female frame is tuned to 96 × 64 × 94 cm (bust × waist × hips) with a 71 cm underbust.
    # The shoulders are re-placed by `SHOULDER_METRES`; the rest of the frame is tuned here.
    "female": (
        ("measure-shoulder-dist-decr", 0.70),
        ("measure-underbust-circ-decr", 0.05),
        ("torso-vshape-decr", 0.0),
        ("torso-scale-horiz-decr", 0.0),
        # The cage stays round enough to carry a ribcage; 1.0 flattened it to a plate and left the
        # bust sitting on a board. The bust and waist targets below are what make her athletic,
        # not a collapsed chest wall.
        ("measure-frontchest-dist-decr", 0.35),
        ("torso-scale-depth-decr", 0.20),
        ("measure-waist-circ-decr", 0.05),
        # Bust circumference is loaded on the breast shape keys, not the measurement target: a
        # `measure-bust-circ-incr` large enough to reach 96 cm also expands the ribcage, lats and
        # upper back, which turns the torso into a swimmer's V. Keep the measurement target low so
        # the ribcage keeps the waist's slender line, and let the breast keys (volume, lift,
        # projection) carry the extra ~25 cm of bust over the 71 cm underbust.
        ("measure-bust-circ-incr", 0.35),
        # `breast-dist-incr` moves the bust apart along the outward normal — at 1.0 it splayed the
        # breasts to the armpits (25 cm between apexes). `breast-dist-decr` pulls the bases back
        # toward the sternum (~20 cm apart); the point key carries the rest of the projection —
        # dropping it to 0.5 caps the bust at ~93 cm, and more cup instead drags the fold below
        # the 1.22 underbust slice.
        ("breast-trans-up", 1.0),
        ("breast-point-incr", 0.85),
        ("breast-dist-decr", 0.55),
        ("measure-hips-circ-incr", 0.32),
        # Default MakeHuman glutes sit low and flat; the tone key lifts the peak and firms the
        # upper glute, a touch of volume rounds it, and the upper-leg muscle keys tone the
        # hamstrings/quads without widening the hips.
        ("pelvis-tone-incr", 0.5),
        ("buttocks-volume-incr", 0.3),
        ("l-upperleg-muscle-incr", 0.4),
        ("r-upperleg-muscle-incr", 0.4),
    ),
    # The monk is lean and long: the trapezius shelf that reached his jaw comes down with the muscle
    # macro, a narrower neck and a slimmer upper arm; the skull shrinks so the figure reads ~7.5 heads
    # instead of 7.0. Lengthening the neck itself is not used — it stretches the head's own skin region
    # rather than opening the gap a viewer reads.
    "monk": (
        ("measure-neck-circ-decr", 0.45),
        ("torso-muscle-dorsi-decr", 0.80),
        ("torso-muscle-pectoral-decr", 0.55),
        ("measure-underbust-circ-decr", 0.45),
        ("head-scale-vert-decr", 0.45),
        ("head-scale-horiz-decr", 0.05),
        ("measure-shoulder-dist-decr", 0.15),
        ("measure-waist-circ-decr", 0.35),
        ("measure-hips-circ-decr", 0.30),
        ("l-upperarm-scale-horiz-decr", 0.15),
        ("r-upperarm-scale-horiz-decr", 0.15),
    ),
}


def gltf_to_blender(v):
    """glTF (x, y, z) -> Blender (x, -z, y): the exporter's Y-up conversion, inverted."""
    return Vector((v[0], -v[2], v[1]))


def blender_to_gltf(v):
    return (v[0], v[2], -v[1])


def joint_positions():
    """Absolute rest position of every bone, in glTF space."""
    pos = {}
    for name, parent, offset in BONES:
        base = pos[parent] if parent else (0.0, 0.0, 0.0)
        pos[name] = (base[0] + offset[0], base[1] + offset[1], base[2] + offset[2])
    return pos


def child_of(name):
    """The bone whose head is this bone's tail, or None for a leaf."""
    return next((b[0] for b in BONES if b[1] == name), None)


# --------------------------------------------------------------------------- geometry
def mesh_world_coords(obj):
    """Evaluated positions, not the basis shape.

    MPFB bakes the macro targets (gender, muscle, weight, height) into shape keys, so `obj.data`
    still holds the average body: reading it would give a male and a female mesh that differ by
    less than a tenth of a millimetre. The MASK modifier is switched off for the read so the vertex
    order keeps matching the vertex groups the weights come from.
    """
    hidden = [(m, m.show_viewport) for m in obj.modifiers if m.type == "MASK"]
    for m, _ in hidden:
        m.show_viewport = False
    depsgraph = bpy.context.evaluated_depsgraph_get()
    evaluated = obj.evaluated_get(depsgraph)
    mesh = evaluated.to_mesh()
    n = len(mesh.vertices)
    co = np.empty(n * 3, dtype=np.float64)
    mesh.vertices.foreach_get("co", co)
    evaluated.to_mesh_clear()
    for m, state in hidden:
        m.show_viewport = state
    mw = np.array(obj.matrix_world, dtype=np.float64)
    return co.reshape(n, 3) @ mw[:3, :3].T + mw[:3, 3]


def body_vertex_mask(obj, group_name="body"):
    """The base mesh carries helper geometry the MASK modifier hides; keep the skin only."""
    group = obj.vertex_groups.get(group_name)
    if group is None:
        return np.ones(len(obj.data.vertices), dtype=bool)
    keep = np.zeros(len(obj.data.vertices), dtype=bool)
    for v in obj.data.vertices:
        for g in v.groups:
            if g.group == group.index and g.weight > 0.5:
                keep[v.index] = True
                break
    return keep


def compact_geometry(co, polys, keep):
    remap = -np.ones(len(co), dtype=np.int64)
    remap[np.where(keep)[0]] = np.arange(int(keep.sum()))
    faces = [[int(remap[i]) for i in p] for p in polys if all(keep[i] for i in p)]
    return co[keep], faces


def largest_component_mask(n_verts, faces):
    """Vertices of the largest edge-connected patch; a body split into patches would tear."""
    adj = collections.defaultdict(set)
    for f in faces:
        for i, a in enumerate(f):
            b = f[(i + 1) % len(f)]
            adj[a].add(b)
            adj[b].add(a)
    best = set()
    seen = set()
    for start in adj:
        if start in seen:
            continue
        comp, stack = set(), [start]
        while stack:
            v = stack.pop()
            if v in comp:
                continue
            comp.add(v)
            stack.extend(adj[v] - comp)
        seen |= comp
        best = comp if len(comp) > len(best) else best
    keep = np.zeros(n_verts, dtype=bool)
    keep[sorted(best)] = True
    return keep


# --------------------------------------------------------------------------- weights
def weights_into_our_bones(obj, compact_of):
    """MH bone weights summed into our 52, on the compacted vertex order."""
    our_index = {n: i for i, n in enumerate(OUR_BONES)}
    source = {s: ours for ours, sources in MH_SOURCES.items() for s in sources}
    groups = {g.index: g.name.split(":")[-1] for g in obj.vertex_groups}
    W = np.zeros((len(compact_of), len(OUR_BONES)), dtype=np.float64)
    unmapped = collections.Counter()
    for v in obj.data.vertices:
        r = compact_of.get(v.index)
        if r is None:
            continue
        for g in v.groups:
            bone = groups.get(g.group)
            ours = source.get(bone) if bone else None
            if ours is None:
                if g.weight > 0.01:
                    unmapped[bone] += 1
                continue
            W[r, our_index[ours]] += g.weight
    return W, unmapped


def full_body_weights(obj):
    """Weights for every vertex of a mesh, no compaction — the shape pose_change wants."""
    n = len(obj.data.vertices)
    W, _ = weights_into_our_bones(obj, {v.index: v.index for v in obj.data.vertices})
    return prune_and_normalise(grow_unweighted(W, np.zeros((n, 3)), joint_positions())[0])


def grow_unweighted(W, co, ours_pos):
    """Vertex the MH rig left unweighted: bind to the nearest joint rather than dropping it."""
    total = W.sum(axis=1)
    empty = np.where(total <= 1e-9)[0]
    if not len(empty):
        return W, 0
    heads = np.array([np.array(gltf_to_blender(ours_pos[n])) for n in OUR_BONES])
    for r in empty:
        d = np.linalg.norm(heads - co[r], axis=1)
        W[r, int(np.argmin(d))] = 1.0
    return W, int(len(empty))


def prune_and_normalise(W, limit=MAX_INFLUENCES):
    if W.shape[1] > limit:
        cut = np.partition(W, -limit, axis=1)[:, -limit][:, None]
        W = np.where(W >= cut, W, 0.0)
    total = W.sum(axis=1, keepdims=True)
    total[total <= 1e-12] = 1.0
    return W / total


# --------------------------------------------------------------------------- skinning transfer
def tps_fit(centres, values, lam=0.05):
    """Thin-plate spline: displacements that are C2-smooth, so neighbours never tear apart."""
    n = len(centres)
    K = np.linalg.norm(centres[:, None, :] - centres[None, :, :], axis=2)
    K = np.where(K > 0, K, 1e-9)
    P = np.hstack([np.ones((n, 1)), centres])
    A = np.zeros((n + 4, n + 4))
    A[:n, :n] = K + lam * np.eye(n) * K.mean()
    A[:n, n:] = P
    A[n:, :n] = P.T
    rhs = np.zeros((n + 4, 3))
    rhs[:n] = values
    sol = np.linalg.solve(A, rhs)
    return sol[:n], sol[n:]


def tps_eval(points, centres, weights, affine):
    d = np.linalg.norm(points[:, None, :] - centres[None, :, :], axis=2)
    P = np.hstack([np.ones((len(points), 1)), points])
    return P @ affine + d @ weights


def bone_direction(head, tail):
    v = np.asarray(tail, dtype=np.float64) - np.asarray(head, dtype=np.float64)
    n = np.linalg.norm(v)
    return v / n if n > 1e-9 else np.array([0.0, 0.0, 1.0])


def shortest_arc(a, b):
    a = a / np.linalg.norm(a)
    b = b / np.linalg.norm(b)
    v = np.cross(a, b)
    c = float(np.dot(a, b))
    if c < -0.999999:
        axis = np.cross(a, [1.0, 0.0, 0.0])
        if np.linalg.norm(axis) < 1e-6:
            axis = np.cross(a, [0.0, 1.0, 0.0])
        axis /= np.linalg.norm(axis)
        return np.array(Quaternion(axis, math.pi).to_matrix())
    vx = np.array([[0.0, -v[2], v[1]], [v[2], 0.0, -v[0]], [-v[1], v[0], 0.0]])
    return np.eye(3) + vx + vx @ vx / (1.0 + c)


def marker_map(markers):
    """Mesh joint markers -> our bones.

    Only one source per target: the clavicle and scapula markers are 9 cm apart but our LeftShoulder
    and LeftScapula sit at the same point, so pinning both would collapse the difference into a tear.
    """
    m = {
        # Spine and Chest are deliberately unconstrained: they inherit Hips' offset. The old map
        # pinned Chest to the neck marker and Neck to the head marker, which dragged the neck and
        # head down with the chest and left the shoulder crest a hump under a low crown.
        "Hips": "pelvis", "Neck": "neck", "Head": "head",
        "LeftScapula": "l-clavicle", "LeftArm": "l-shoulder", "LeftForeArm": "l-elbow", "LeftHand": "l-hand",
        "LeftUpLeg": "l-upper-leg", "LeftLeg": "l-knee", "LeftFoot": "l-ankle",
        "RightScapula": "r-clavicle", "RightArm": "r-shoulder", "RightForeArm": "r-elbow", "RightHand": "r-hand",
        "RightUpLeg": "r-upper-leg", "RightLeg": "r-knee", "RightFoot": "r-ankle",
    }
    # Fingers and toes are not landmarks: the frozen table puts each toe bone 13 cm medial to the
    # real toe and mirrors the right thumb inward, so pinning them drags the digits across the foot
    # and palm. Both chains ride the bone above them instead.
    return m


def pose_change(co, W, markers, ours_pos, frames=None):
    """MPFB's A-pose -> our bind stance, propagated down the chain.

    Each bone rotates about the mesh's own joint marker and inherits its parent's rotation, so the
    hand follows the forearm instead of spinning in place. Our bind carries the abduction the mesh was
    modelled in, so the arm chain barely rotates here and the armpit keeps the surface it was cut
    with. A bone whose rest direction is degenerate in our rig (Shoulder and Scapula share a position,
    so their lengths are zero) gets no rotation at all: inventing one is what tears the armpit.
    """
    mm = marker_map(markers)
    parent_of = {name: parent for name, parent, _ in BONES}
    if frames is not None:
        return _apply_frames(co, W, frames)

    # Each bone's own world rotation, from its rest direction to ours. Composing locals instead
    # would double-rotate every child of a rotated bone and fling the hands outward.
    world = {}
    for name in OUR_BONES:
        src = markers.get(mm.get(name))
        if src is None:
            world[name] = np.eye(3)
            continue
        kid = child_of(name)
        src_kid = markers.get(mm.get(kid)) if kid else None
        our_head = np.array(gltf_to_blender(ours_pos[name]))
        our_tail = (np.array(gltf_to_blender(ours_pos[kid])) if kid
                    else our_head + np.array([0.0, 0.0, 1.0]))
        if src_kid is None or np.linalg.norm(our_tail - our_head) < 1e-6:
            # A leaf has no second joint to define a direction, so it can only ride its parent.
            parent_of_name = parent_of.get(name)
            world[name] = world.get(parent_of_name, np.eye(3))
            continue
        world[name] = shortest_arc(bone_direction(src["point"], src_kid["point"]),
                                   bone_direction(our_head, our_tail))

    # Joints ride the chain: a child's joint moves by its parent's rotation about the parent's
    # joint. A bone with no marker of its own (the fingers) is rigidly attached to its parent —
    # leaving it at identity is what tore every knuckle open.
    frames = {}
    for name in OUR_BONES:
        src = markers.get(mm.get(name))
        parent = parent_of.get(name)
        if src is None:
            if parent and parent in frames:
                A_p, joint_p, pivot_p = frames[parent]
                frames[name] = (A_p, joint_p, pivot_p)
            else:
                frames[name] = (np.eye(3), np.zeros(3), np.zeros(3))
            continue
        p = np.asarray(src["point"], dtype=np.float64)
        if parent and parent in frames:
            A_p, joint_p, pivot_p = frames[parent]
            # Offset from the parent's own pivot, which is inherited when the parent has no marker.
            frames[name] = (world[name], joint_p + A_p @ (p - pivot_p), p)
        else:
            frames[name] = (world[name], p, p)

    moved, uncovered = _apply_frames(co, W, frames)
    return moved, frames, uncovered


def _apply_frames(co, W, frames):
    """Blend the per-bone rest frames over one vertex set; shared by the body and every part."""
    moved = np.zeros_like(co)
    covered = np.zeros(len(co))
    for j, name in enumerate(OUR_BONES):
        w = W[:, j]
        sel = w > 1e-6
        if not sel.any():
            continue
        if name not in frames:
            moved[sel] += w[sel, None] * co[sel]
            covered[sel] += w[sel]
            continue
        A, joint, pivot = frames[name]
        moved[sel] += w[sel, None] * (joint + (co[sel] - pivot) @ A.T)
        covered[sel] += w[sel]
    ok = covered > 1e-6
    moved[ok] /= covered[ok, None]
    return moved, int((~ok).sum())


def warp_to_rig(co, W, frames, constrained, ours_pos, report):
    """Move each posed bone region onto our joints, blended by the same weights.

    A per-bone offset rather than a global spline: a spline through nineteen landmarks oscillates
    between the clustered hand/elbow/shoulder joints and shredded the fingers, while a blend of
    per-bone offsets stays local. Bones without a marker of their own get no offset, so the fingers
    ride the hand instead of being dragged onto the frozen table's (mirrored) finger positions.
    """
    offsets = {}
    knobs = []
    parent_of = {name: parent for name, parent, _ in BONES}
    for name in OUR_BONES:
        if name not in frames or name not in constrained:
            # An inherited bone takes its parent's offset too, or a 50/50 toe or knuckle edge
            # splits in half between a translated bone and an untranslated one.
            parent = parent_of.get(name)
            offsets[name] = offsets.get(parent, np.zeros(3))
            continue
        joint = frames[name][1]
        target = np.array(gltf_to_blender(ours_pos[name]))
        mask = np.array(OFFSET_AXES.get(name, (1.0, 1.0, 1.0)))
        offsets[name] = (target - joint) * mask
        knobs.append({"bone": name, "shift_m": round(float(np.linalg.norm(offsets[name])), 4)})

    out = np.zeros_like(co)
    covered = np.zeros(len(co))
    for j, name in enumerate(OUR_BONES):
        w = W[:, j]
        sel = w > 1e-6
        if not sel.any():
            continue
        # The rotation is already baked in by pose_change; this stage only slides each region
        # onto its joint. Re-applying the frame here would rotate the arms twice.
        out[sel] += w[sel, None] * (co[sel] + offsets[name])
        covered[sel] += w[sel]
    ok = covered > 1e-6
    out[ok] /= covered[ok, None]
    report["warp"] = sorted(knobs, key=lambda k: -k["shift_m"])
    report["landmarks"] = len(knobs)
    return out


# --------------------------------------------------------------------------- muscle clearance
def _ramp(values, low, high):
    t = np.clip((values - low) / (high - low), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def smooth_lower_chest(positions, faces, low=1.185, high=1.300, iterations=3, blend=0.45):
    """Blend the lower pectoral wall into the abdomen so the front chest has no horizontal groove.

    The measurement target still defines the ribcage depth, but the clamp at the bottom of the target
    leaves a line where the compression ends. A short Laplacian pass weighted to the front of the
    chest, tapering to zero at both ends of the band, softens that line without moving the pec mass
    above it or the abdomen below it.
    """
    p = np.array(positions, dtype=np.float64, copy=True)
    if len(p) == 0:
        return p
    edges = []
    for poly in faces:
        n = len(poly)
        edges.extend((poly[i], poly[(i + 1) % n]) for i in range(n))
    e = np.unique(np.sort(np.array(edges, dtype=np.int64), axis=1), axis=0)
    src = np.concatenate([e[:, 0], e[:, 1]])
    dst = np.concatenate([e[:, 1], e[:, 0]])
    count = np.bincount(src, minlength=len(p)).astype(np.float64)
    y = p[:, 1]
    weight = _ramp(y, low - 0.02, low + 0.02) * (1.0 - _ramp(y, high - 0.02, high + 0.02))
    weight *= _ramp(-y, 0.02, 0.10)  # front half only: the body faces -Y in Blender
    moving = weight > 1e-4
    for _ in range(iterations):
        average = np.empty_like(p)
        for axis in range(3):
            average[:, axis] = np.bincount(src, weights=p[dst, axis], minlength=len(p)) \
                / np.maximum(count, 1.0)
        p[moving] += blend * weight[moving, None] * (average[moving] - p[moving])
    return p


def surface_distance(co, faces, points):
    """Unsigned distance from each point to the triangle soup, chunked over triangles.

    Clamped barycentrics keep the projection stable on the sliver triangles a fan-triangulated
    subdivided quad produces; unclamped they shoot off to infinity on a near-degenerate face.
    """
    tris = np.array([[f[0], f[i], f[i + 1]] for f in faces for i in range(1, len(f) - 1)],
                    dtype=np.int64)
    A, B, C = co[tris[:, 0]], co[tris[:, 1]], co[tris[:, 2]]
    AB, AC = B - A, C - A
    Q = np.asarray(points, dtype=np.float64)
    best = np.full(len(Q), np.inf)
    for start in range(0, len(tris), 2048):
        sl = slice(start, start + 2048)
        a, ab, ac, b, c = A[sl], AB[sl], AC[sl], B[sl], C[sl]
        ap = Q[:, None, :] - a[None, :, :]
        bp = Q[:, None, :] - b[None, :, :]
        cp = Q[:, None, :] - c[None, :, :]
        d1 = np.einsum("ptk,tk->pt", ap, ab)
        d2 = np.einsum("ptk,tk->pt", ap, ac)
        d3 = np.einsum("ptk,tk->pt", bp, ab)
        d4 = np.einsum("ptk,tk->pt", bp, ac)
        d5 = np.einsum("ptk,tk->pt", cp, ab)
        d6 = np.einsum("ptk,tk->pt", cp, ac)
        va = d3 * d6 - d5 * d4
        vb = d5 * d2 - d1 * d6
        vc = d1 * d4 - d3 * d2
        den = va + vb + vc
        den = np.where(np.abs(den) < 1e-14, 1e-14, den)
        v = np.clip(vb / den, 0.0, 1.0)
        w = np.clip(vc / den, 0.0, 1.0)
        over = v + w > 1.0
        scale = np.where(over, v + w, 1.0)
        v = np.where(over, v / scale, v)
        w = np.where(over, w / scale, w)
        proj = a[None, :, :] + v[:, :, None] * ab[None, :, :] + w[:, :, None] * ac[None, :, :]
        proj = np.where((d1 <= 0)[:, :, None], a[None, :, :], proj)
        proj = np.where(((d3 >= 0) & (d4 <= d3))[:, :, None], b[None, :, :], proj)
        proj = np.where(((d6 >= 0) & (d5 <= d6))[:, :, None], c[None, :, :], proj)
        dist = np.linalg.norm(proj - Q[:, None, :], axis=2)
        best = np.minimum(best, np.nanmin(dist, axis=1))
    return best


def load_clearance():
    path = os.path.join(HERE, "muscle_clearance.json")
    if not os.path.exists(path):
        return None, None
    d = json.load(open(path))
    return d["names"], np.array(d["clearance"], dtype=np.float64)


# --------------------------------------------------------------------------- morph targets
def morph_source():
    """The five target deltas, from the same function the mannequin was generated with."""
    sys.path.insert(0, os.path.join(REPO, "scripts", "character"))
    import generate_humanoid_v2 as rig  # noqa: E402
    return rig.MORPHS, rig.morph_deltas


def morph_targets(co_gltf, names, delta_fn):
    out = [[None] * len(co_gltf) for _ in names]
    for i, p in enumerate(co_gltf):
        d = delta_fn((float(p[0]), float(p[1]), float(p[2])))
        for k in range(len(names)):
            out[k][i] = d[k] if k < len(d) else (0.0, 0.0, 0.0)
    return out


# --------------------------------------------------------------------------- scene
def create_human(preset, targets=()):
    from bl_ext.user_default.mpfb.services.humanservice import HumanService
    from bl_ext.user_default.mpfb.services.targetservice import TargetService
    md = dict(preset)
    md.update({"age": 0.5, "cupsize": preset.get("cupsize", 0.5), "firmness": preset.get("firmness", 0.5),
               "race": {"asian": 0.25, "caucasian": 0.5, "african": 0.25}})
    human = HumanService.create_human(macro_detail_dict=md)
    # Measurement targets are shape keys, not properties: the value has to be loaded with the target
    # data or it silently reads back zero and the body stays on the average silhouette.
    for name, value in targets:
        path = TargetService.target_full_path(name)
        if path is None:
            raise RuntimeError("MPFB has no target named " + name)
        TargetService.load_target(human, path, weight=value)
    bpy.context.view_layer.update()
    return human


def add_rig(human):
    from bl_ext.user_default.mpfb.services.humanservice import HumanService
    arm = HumanService.add_builtin_rig(human, "mixamo", import_weights=True)
    if arm is None:
        raise RuntimeError("MPFB could not add the mixamo rig")
    return arm


def build_armature(ours_pos, report):
    data = bpy.data.armatures.new("MonkArmature")
    obj = bpy.data.objects.new("Armature", data)
    bpy.context.collection.objects.link(obj)
    bpy.context.view_layer.objects.active = obj
    bpy.ops.object.mode_set(mode="EDIT")
    made = {}
    for name, parent, _off in BONES:
        eb = data.edit_bones.new(name)
        eb.head = gltf_to_blender(ours_pos[name])
        kid = child_of(name)
        eb.tail = gltf_to_blender(ours_pos[kid]) if kid else eb.head + Vector((0.0, 0.0, 0.05))
        eb.roll = 0.0
        made[name] = eb
    for name, parent, _off in BONES:
        if parent:
            made[name].parent = made[parent]
    bpy.ops.object.mode_set(mode="OBJECT")
    report["armature_bones"] = len(data.bones)
    return obj


def split_by_uv(mesh, co, faces, W, uv):
    """Rebuild the surface with one vertex per UV corner, so a chart seam stays a seam.

    Averaging a seam vertex's two UVs tears the texture across the head: the atlas' frame and the
    face's do not meet, and every feature painted near the seam smears. Duplicating the vertex at the
    seam costs vertices and changes nothing about the surface — the copies sit on the same point.
    """
    if uv is None:
        return co, faces, W, None
    layer = mesh.uv_layers.active
    corners = {}
    out_co, out_uv, out_w, out_faces = [], [], [], []
    for poly in mesh.polygons:
        face_verts = []
        for loop_index in poly.loop_indices:
            source = mesh.loops[loop_index].vertex_index
            u, v = layer.data[loop_index].uv
            key = (source, round(u, 5), round(v, 5))
            index = corners.get(key)
            if index is None:
                index = len(out_co)
                corners[key] = index
                out_co.append(co[source])
                out_uv.append((u, v))
                out_w.append(W[source])
            face_verts.append(index)
        out_faces.append(face_verts)
    return np.array(out_co), out_faces, np.array(out_w), np.array(out_uv)


def preserve_chart_uv(obj, name="MHUV"):
    """Keep the MakeHuman chart on a second UV layer before smart_project overwrites the active one."""
    active = obj.data.uv_layers.active
    layer = obj.data.uv_layers.new(name=name)
    for loop_index in range(len(obj.data.loops)):
        layer.data[loop_index].uv = active.data[loop_index].uv
    obj.data.uv_layers.active = active


def build_mesh(co, faces, W, arm_obj, uv_faces=None):
    mesh = bpy.data.meshes.new("HumanoidBody")
    mesh.from_pydata([tuple(v) for v in co], [], faces)
    mesh.update()
    if uv_faces is not None:
        # Per-corner, not per-vertex: the atlas is only meaningful at the seam, and collapsing it
        # to one coordinate per vertex before the bake is what tore the chart across the face.
        layer = mesh.uv_layers.new(name="UVMap")
        for poly, corners in zip(mesh.polygons, uv_faces):
            for loop_index, (u, v) in zip(poly.loop_indices, corners):
                layer.data[loop_index].uv = (float(u), float(v))
    obj = bpy.data.objects.new("HumanoidBody", mesh)
    bpy.context.collection.objects.link(obj)
    for j, name in enumerate(OUR_BONES):
        vg = obj.vertex_groups.new(name=name)
        for i in np.where(W[:, j] > 1e-5)[0]:
            vg.add([int(i)], float(W[i, j]), "REPLACE")
    for p in mesh.polygons:
        p.use_smooth = True
    mat = bpy.data.materials.new("Skin")
    mat.use_nodes = True
    bsdf = mat.node_tree.nodes.get("Principled BSDF")
    if bsdf:
        bsdf.inputs["Base Color"].default_value = (0.78, 0.66, 0.58, 1.0)
        bsdf.inputs["Metallic"].default_value = 0.0
        bsdf.inputs["Roughness"].default_value = 0.55
    mesh.materials.append(mat)
    obj.parent = arm_obj
    mod = obj.modifiers.new("Armature", "ARMATURE")
    mod.object = arm_obj
    mod.use_vertex_groups = True
    return obj


def add_shape_keys(obj, names, targets):
    obj.shape_key_add(name="Basis", from_mix=False)
    for k, name in enumerate(names):
        key = obj.shape_key_add(name=name, from_mix=False)
        co = np.empty(len(obj.data.vertices) * 3, dtype=np.float64)
        obj.data.vertices.foreach_get("co", co)
        co = co.reshape(-1, 3)
        delta = np.array([gltf_to_blender(d) for d in targets[k]])
        key.data.foreach_set("co", (co + delta).reshape(-1).astype(np.float32))
    obj.data.update()


def export(path, body, arm_obj):
    bpy.ops.object.select_all(action="DESELECT")
    body.select_set(True)
    arm_obj.select_set(True)
    bpy.context.view_layer.objects.active = arm_obj
    bpy.ops.export_scene.gltf(
        filepath=path, export_format="GLB", use_selection=True, export_yup=True,
        export_apply=False, export_skins=True, export_morph=True, export_morph_normal=False,
        export_tangents=False, export_normals=True, export_texcoords=True,
        export_materials="EXPORT", export_cameras=False, export_lights=False, export_extras=False,
    )


# --------------------------------------------------------------------------- markers and topology
def arm_abduction(markers, side="l", shoulder="shoulder", elbow="elbow"):
    """MPFB's own A-pose, in degrees: the frontal-plane swing of the shoulder -> elbow segment.

    Read off the mesh's `joint-l-shoulder` / `joint-l-elbow` helper vertices rather than assumed, so a
    base mesh that changes stance fails the check in `main` instead of quietly shearing the armpit.
    """
    head = np.asarray(markers["%s-%s" % (side, shoulder)]["point"], dtype=np.float64)
    tail = np.asarray(markers["%s-%s" % (side, elbow)]["point"], dtype=np.float64)
    delta = tail - head
    # Blender is Z-up: down is -Z and the frontal plane is X/Z, so the swing is atan2(|dx|, -dz).
    return math.degrees(math.atan2(abs(delta[0]), -delta[2]))


def read_joint_markers(obj, co_world):
    """The base mesh author's own joint positions: 8 helper vertices per `joint-*` group."""
    out = {}
    for g in obj.vertex_groups:
        if not g.name.startswith("joint-"):
            continue
        idx = [v.index for v in obj.data.vertices
               if any(x.group == g.index and x.weight > 0.5 for x in v.groups)]
        if idx:
            out[g.name[len("joint-"):]] = {"name": g.name,
                                           "point": co_world[idx].mean(axis=0)}
    return out


# The head cut for `subdivide_to_budget`, as a height on the posed body (after pose_change, before
# warp_to_rig). The shipped warped-z 1.545 cut was a fixed height in the warped frame, so lifting
# the neck and head slid it down the face and subdivided thousands more quads — and the quad set
# decides the vertex order the reference rig, its weights and the morph targets are transferred
# onto. On the baseline bodies these heights select the shipped quad sets (1842 M / 1780 F / 1776
# Monk), which `head_cut_faces` pins so later shape edits cannot slide them.
HEAD_CUT_Z = {"male": 1.63388, "female": 1.49840, "monk": 1.63282}


# Pinned head quad sets (packed: zlib + base85 of 13378 bits per gender, order male/female/monk).
# `HEAD_CUT_Z` reproduces them on the baseline body, but shape morphs move the neck by a millimetre
# and shuffle a few quads across any height cut. The quad set fixes the vertex order the reference
# rig transfers onto, so it is pinned to the base mesh topology instead of the shaped body.
_HEAD_CUT_PACKED = (
    "c-rk(J#5oJ6n>X;<5WuJh=7EkiUUZrY#Bg8{Mj2FI#etypo)Qk0m%yji55E&QpRLtKuU)WbYh_r3#}uD3KkeD6`@L4bO0gRCQyi*I6m&&#)%^vw^Kai4X4~Y%jfsL_kHh$5I>s(h(Wkz-9>n(ON8k3*L?t<lohyqTT$rQr4k9XU82Fjdd!;=!R+hD@D5JK{w}>`a_ZtX^)yNV;-?c3UzWZ?4*$tj@6M#?6DX#xxbSvfL&&<STiOeNqgmHk$A0K1kUTD*O93KQH1P?n<{f${9}r(>k;Y&zOXwBNrah~}=7Wlk0Ie3nx%0sqP^H&Wo*l9y^l4rq4cBL4(&sw$v?eIWe~tj2F4rK(|F~nkH(3!S(zeuwx+4JsX%<bfbd0L>Q`ea>6rT$bj1MJ-PSYxjs>q5oG>wydtNS~R@Bp8ka2Nbbp((C1k)pAaZ|e|WyERJB;`34{mu%G-kf+yjY&q`cx4&dU9wKnfC9G~fX2{L+!0*I0R4AHS60FH9!_%DeOtI#|t9S7S#Hs{Y&%3Ycf#|bY2$N{y6Ij+QdN_5+8BW~G(&YXOcaqI;GF&(n-iLmZ0abb}?l8s?VP<NC1lUWY*z6ay{PzuW-M|`dU>V-7SaK4X&mJ9Fa@r}U7G0U_8iEXL^9JW_aj!=MuVpPQsv^r;vw;NP>Ta|-@_&oD3s}!FaYk2;5=z~z16o|;=^0uO!pT%N2jubX@m-bIUoxrPL_pWJwd>6cb1l$a3(dj34LgfLN(=Fu6=x(Jv(z@a)vl7O6f8mah9)Q%1M4f#BG)5{PjFdN(sPHL;RK%<E(IeKYAAKAh^D8nV&5}xM@fJ^M1t}|{Y<OKe5;h-w)PRu*GLM(le3xROXsgnUfOW6?nr=Y=1AW3#)-E0z+0!Nn2Qk=S>!Zk`5*ARo3j"
)
_HEAD_CUT_GENDERS = ("male", "female", "monk")


def head_cut_faces(gender):
    if gender not in _HEAD_CUT_GENDERS:
        return None
    import base64
    import zlib
    raw = zlib.decompress(base64.b85decode(_HEAD_CUT_PACKED))
    bits = np.unpackbits(np.frombuffer(raw, np.uint8), count=13378 * len(_HEAD_CUT_GENDERS))
    return bits.reshape(len(_HEAD_CUT_GENDERS), 13378)[_HEAD_CUT_GENDERS.index(gender)].astype(bool)


def subdivide_to_budget(obj, z_threshold, cut_z=None, cut_faces=None):
    """Our validator wants 30k-40k triangles; the MPFB body is ~26.7k. One cut over the head buys
    the triangles where a body is actually looked at — the face — and nowhere else.

    `cut_z` is the height of each vertex to compare with `z_threshold`, in vertex order (the
    caller passes the posed body, the frame `warp_to_rig` does not move). The cut picks which
    quads subdivide, i.e. the vertex order the reference rig's weights and morph targets are
    indexed by, so it must not slide when the warp lifts or drops the head.
    """
    import bmesh
    bpy.context.view_layer.objects.active = obj
    obj.data.uv_layers.active = obj.data.uv_layers[0]
    obj.data.uv_layers[0].active_render = True
    obj.select_set(True)
    bpy.ops.object.mode_set(mode="EDIT")
    bm = bmesh.from_edit_mesh(obj.data)
    bm.faces.ensure_lookup_table()
    for f in bm.faces:
        if cut_faces is not None:
            f.select = bool(cut_faces[f.index])
        elif cut_z is None:
            f.select = all((obj.matrix_world @ v.co).z > z_threshold for v in f.verts)
        else:
            f.select = all(cut_z[v.index] > z_threshold for v in f.verts)
    bmesh.update_edit_mesh(obj.data)
    bpy.ops.mesh.subdivide(number_cuts=1, smoothness=0.0)
    bpy.ops.object.mode_set(mode="OBJECT")
    return len(obj.data.polygons)


def unwrap_body(obj, island_margin=0.004, angle_limit=66.0):
    """Cut one coherent atlas for the finished surface.

    MPFB's own chart is a patchwork of hundreds of tiny islands: a face vertex's texels can land
    anywhere in the atlas, so a bake has no neighbourhood to filter against and every island edge
    pulls in an unrelated colour. A smart projection at this resolution gives the face a single
    chart with a real margin, which is what a 2048 skin map needs.
    """
    bpy.context.view_layer.objects.active = obj
    obj.data.uv_layers.active = obj.data.uv_layers[0]
    obj.data.uv_layers[0].active_render = True
    obj.select_set(True)
    bpy.ops.object.mode_set(mode="EDIT")
    bpy.ops.mesh.select_all(action="SELECT")
    bpy.ops.uv.smart_project(
        angle_limit=math.radians(angle_limit),
        island_margin=island_margin,
        area_weight=0.0,
        correct_aspect=True,
        scale_to_bounds=False,
    )
    bpy.ops.object.mode_set(mode="OBJECT")
    return len(obj.data.uv_layers)


def split_uv_seams(obj, tolerance=1e-5):
    """Duplicate every vertex that sits on a UV chart seam.

    A glTF vertex carries one texture coordinate, so a vertex shared by two atlas charts has to be
    split there or a triangle crossing the seam interpolates between two unrelated islands. The
    averaged per-vertex UV used to leave exactly that: the bake and the sampled chart disagreed,
    which read as dark streaks up the forehead and pale texels between the triangles on the nose.
    """
    import bmesh
    bm = bmesh.new()
    bm.from_mesh(obj.data)
    try:
        layers = [l for l in (bm.loops.layers.uv.active, bm.loops.layers.uv.get("MHUV"))
                  if l is not None]
        if not layers:
            return len(bm.verts)
        seams = []
        uv_of = {}
        for face in bm.faces:
            for loop in face.loops:
                uv_of[(face.index, loop.vert.index)] = [loop[l].uv.copy() for l in layers]
        for edge in bm.edges:
            if len(edge.link_faces) != 2:
                continue
            first, second = edge.link_faces
            for vert in edge.verts:
                a = uv_of[(first.index, vert.index)]
                b = uv_of[(second.index, vert.index)]
                if any((x - y).length > tolerance for x, y in zip(a, b)):
                    seams.append(edge)
                    break
        if seams:
            bmesh.ops.split_edges(bm, edges=seams)
        count = len(bm.verts)
        bm.to_mesh(obj.data)
        obj.data.update()
        return count
    finally:
        bm.free()


def triangulate(faces):
    """Fan-triangulate; the GLB writer takes triangles only."""
    out = []
    for f in faces:
        for i in range(1, len(f) - 1):
            out.append([f[0], f[i], f[i + 1]])
    return out


def weights_from_groups(obj):
    """Blender interpolated the vertex groups across the subdivision; read them back."""
    n = len(obj.data.vertices)
    W = np.zeros((n, len(OUR_BONES)), dtype=np.float64)
    index = {g.index: i for i, g in enumerate(obj.vertex_groups) if g.name in OUR_BONES}
    for v in obj.data.vertices:
        for g in v.groups:
            j = index.get(g.group)
            if j is not None:
                W[v.index, j] = g.weight
    return prune_and_normalise(W)


def reread(obj):
    n = len(obj.data.vertices)
    co = np.empty(n * 3)
    obj.data.vertices.foreach_get("co", co)
    mw = np.array(obj.matrix_world, dtype=np.float64)
    co = co.reshape(n, 3) @ mw[:3, :3].T + mw[:3, 3]
    faces = [list(p.vertices) for p in obj.data.polygons]
    uv_layer = obj.data.uv_layers.active
    mh_layer = obj.data.uv_layers.get("MHUV")
    uv = np.zeros((n, 2), dtype=np.float64)
    mh_uv = np.zeros((n, 2), dtype=np.float64)
    seen = np.zeros(n, dtype=bool)
    if uv_layer is not None:
        for poly in obj.data.polygons:
            for li in poly.loop_indices:
                vi = obj.data.loops[li].vertex_index
                if not seen[vi]:
                    uv[vi] = uv_layer.data[li].uv
                    if mh_layer is not None:
                        mh_uv[vi] = mh_layer.data[li].uv
                    seen[vi] = True
    normals = np.array([v.normal for v in obj.data.vertices], dtype=np.float64)
    return faces, co, uv, normals, mh_uv


# --------------------------------------------------------------------------- verification
def surface_stats(co, faces):
    """Closed-surface census that survives mixed quads and triangles after subdivision."""
    edges = collections.Counter()
    tris = 0
    for f in faces:
        n = len(f)
        tris += max(0, n - 2)
        for i in range(n):
            a, b = f[i], f[(i + 1) % n]
            edges[(a, b) if a < b else (b, a)] += 1
    return {
        "verts": int(len(co)),
        "faces": int(len(faces)),
        "triangles": int(tris),
        "boundary_edges": int(sum(1 for c in edges.values() if c == 1)),
        "nonmanifold_edges": int(sum(1 for c in edges.values() if c > 2)),
        "bbox_min": [round(float(x), 4) for x in co.min(axis=0)],
        "bbox_max": [round(float(x), 4) for x in co.max(axis=0)],
        "height_m": round(float(co[:, 2].max() - co[:, 2].min()), 4),
    }


def edge_stretch(before, after, faces):
    """How far the transfer pulled neighbours apart: the tearing/pinching measure."""
    pairs = set()
    for f in faces:
        for i in range(len(f)):
            a, b = f[i], f[(i + 1) % len(f)]
            pairs.add((a, b) if a < b else (b, a))
    idx = np.array(sorted(pairs), dtype=np.int64)
    a, b = idx[:, 0], idx[:, 1]
    old = np.linalg.norm(before[a] - before[b], axis=1)
    new = np.linalg.norm(after[a] - after[b], axis=1)
    ok = old > 1e-6
    r = new[ok] / old[ok]
    return {"max": round(float(r.max()), 3), "p999": round(float(np.percentile(r, 99.9)), 3),
            "p99": round(float(np.percentile(r, 99)), 3), "min": round(float(r.min()), 4)}


def main():
    argv = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else []
    ap = argparse.ArgumentParser()
    ap.add_argument("--gender", choices=["male", "female", "monk"], required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--report", required=True)
    ap.add_argument("--subdiv-z", type=float, default=1.545,
                    help="fallback head-cut height on the warped mesh; the default per-gender cut "
                         "is measured on the posed body (HEAD_CUT_Z)")
    # The geometry dump is an intermediate: `export_glb.py` reads it and nothing ships it. It defaults
    # to a temporary directory so a run can never leave 600 kB of it inside the app's asset tree, where
    # the APK would package it.
    ap.add_argument("--npz", default=None)
    ap.add_argument("--arm-abduction", type=float, default=ARM_ABDUCTION_DEGREES,
                    help="bind-stance arm abduction in degrees; 0 reproduces the arms-down stance")
    ap.add_argument("--legacy-shaping", action="store_true",
                    help="run the legacy lower-chest smoothing pass; the clean PR-2a export leaves it off")
    args = ap.parse_args(argv)
    global BONES
    BONES = bones_for(args.arm_abduction, MESH_BONES, shoulder=SHOULDER_METRES[args.gender])

    report = {"gender": args.gender, "shoulder_m": SHOULDER_METRES[args.gender]}
    # factory settings first: it unregisters add-ons, and an add-on enabled before it loses its
    # property groups — which silently leaves gender/muscle/weight at their defaults.
    bpy.ops.wm.read_factory_settings(use_empty=True)
    bpy.ops.preferences.addon_enable(module="bl_ext.user_default.mpfb")

    human = create_human(PRESETS[args.gender], TARGETS[args.gender])
    report["phenotype"] = {k: v for k, v in PRESETS[args.gender].items()}
    report["targets"] = {name: value for name, value in TARGETS[args.gender]}
    add_rig(human)  # weights only; the MPFB bone positions are not trustworthy enough to warp to
    mesh = human.data
    co = mesh_world_coords(human)
    markers = read_joint_markers(human, co)
    measured = arm_abduction(markers)
    report["arm_abduction_deg"] = round(measured, 4)
    # The warp re-expresses the surface at the requested stance whatever the base mesh measures, so a
    # small A-pose difference is a shear on the arm, not a bind error. The female base measures 42.32
    # against the shared 41.12 stance; refusing it made the female body unbuildable, so the delta is
    # recorded and only a real stance change (over 2 deg) stops the build.
    report["arm_abduction_delta_deg"] = round(measured - (args.arm_abduction or measured), 4)
    if args.arm_abduction and abs(measured - args.arm_abduction) > 2.0:
        raise SystemExit("the base mesh's A-pose is %.2f deg, not the %.2f requested"
                         % (measured, args.arm_abduction))
    polys = [list(p.vertices) for p in mesh.polygons]
    uv_layer = mesh.uv_layers.active
    corner_uvs = ([[tuple(uv_layer.data[li].uv) for li in p.loop_indices] for p in mesh.polygons]
                  if uv_layer is not None else None)
    keep = body_vertex_mask(human)
    kept_faces = [i for i, p in enumerate(polys) if all(keep[v] for v in p)]
    co_body, faces = compact_geometry(co, polys, keep)
    comp = largest_component_mask(len(co_body), faces)
    component_faces = [kept_faces[i] for i, p in enumerate(faces) if all(comp[v] for v in p)]
    co_body, faces = compact_geometry(co_body, faces, comp)
    report["source"] = {"verts_all": int(len(co)), "verts_body": int(len(co_body)),
                        "dropped_helpers": int(len(co) - int(keep.sum())),
                        "dropped_islands": int(comp.size - int(comp.sum()))}
    report["source"].update(surface_stats(co_body, faces))

    # one index from the original base mesh to the final surface, through both compactions
    step1 = np.where(keep)[0][np.where(comp)[0]]
    compact_of = {int(v): i for i, v in enumerate(step1)}
    W, unmapped = weights_into_our_bones(human, compact_of)
    report["unmapped_source_bones"] = dict(unmapped)

    uv_faces = ([corner_uvs[i] for i in component_faces]
                if corner_uvs is not None and len(component_faces) == len(faces) else None)

    ours_pos = joint_positions()
    W, adopted = grow_unweighted(W, co_body, ours_pos)
    report["vertices_bound_to_nearest_joint"] = adopted
    # The clavicle bones used to be seeded with a 2 % share of their eight nearest vertices to keep
    # them in the skin; at the midline those eight sit behind the sternum, so the seed dented the chest
    # for a joint that only ever duplicates Chest's frame. The writer lists all 52 joints regardless,
    # so a bone nothing is weighted to costs nothing.
    W = prune_and_normalise(W)
    report["influences_max"] = int((W > 1e-5).sum(axis=1).max())

    posed, frames, uncovered = pose_change(co_body, W, markers, ours_pos)
    report["uncovered_vertices"] = uncovered
    constrained = {n for n in OUR_BONES if markers.get(marker_map(markers).get(n))}
    warped = warp_to_rig(posed, W, frames, constrained, ours_pos, report)
    report["legacy_shaping"] = bool(args.legacy_shaping)
    if args.legacy_shaping:
        warped = smooth_lower_chest(warped, faces)
    # The deltoid is shaped at export (export_glb.round_deltoid_peaks) on the pristine warped
    # surface, not here: shaping before the npz dump baked the step into the mesh and the exporter
    # then measured its own flattening as "needs no fix".

    # The muscle atlas is regenerated against this body (tools/anatomy-export), so the skin keeps its
    # anatomical proportions instead of inflating to reach the old tube mannequin's anchors. The
    # clearance is measured and reported, not corrected here.
    names_c, required = load_clearance()
    if names_c is not None:
        helper_file = json.load(open(os.path.join(
            REPO, "app", "src", "main", "assets", "anatomy", "helpers_v1.json")))
        helpers = np.array([gltf_to_blender(p["position"]) for p in helper_file["helpers"]],
                           dtype=np.float64)
        achieved = surface_distance(warped, faces, helpers)
        order = {n: i for i, n in enumerate(names_c)}
        need = np.array([required[order[p["name"]]] for p in helper_file["helpers"]])
        report["muscle_clearance"] = {
            "min_mm": round(float(achieved.min()) * 1000, 2),
            "median_mm": round(float(np.median(achieved)) * 1000, 2),
            "under_baseline": int((achieved < need - 1e-4).sum()),
        }

    names, delta_fn = morph_source()
    co_gltf = np.array([blender_to_gltf(v) for v in warped])
    targets = morph_targets(co_gltf, names, delta_fn)
    report["morphs"] = [{"name": n,
                         "max_m": round(max(math.sqrt(sum(c * c for c in d)) for d in targets[k]), 4)}
                        for k, n in enumerate(names)]

    arm_obj = build_armature(ours_pos, report)
    obj = build_mesh(warped, faces, W, arm_obj, uv_faces)
    report["pre_subdiv"] = surface_stats(warped, faces)
    cut_z = HEAD_CUT_Z.get(args.gender)
    cut_faces = head_cut_faces(args.gender)
    if cut_faces is not None:
        report["subdivided_faces"] = subdivide_to_budget(obj, None, None, cut_faces)
    else:
        report["subdivided_faces"] = subdivide_to_budget(
            obj,
            cut_z if cut_z is not None else args.subdiv_z,
            posed[:, 2] if cut_z is not None else None,
        )
    preserve_chart_uv(obj)
    report["uv_layers"] = unwrap_body(obj)
    report["uv_split_verts"] = split_uv_seams(obj)

    faces, warped, uv, normals, mh_uv = reread(obj)
    names, delta_fn = morph_source()
    # The unwrap split every chart boundary, so the seam copies shade only their own chart and draw
    # a crease along a surface that is continuous. They are welded for shading here, and microless
    # triples are dropped, before the geometry is handed to the writer.
    faces_tri = triangulate(faces)
    positions_gltf = np.array([blender_to_gltf(v) for v in warped])
    normals_gltf = np.array([blender_to_gltf(n) for n in normals])
    faces_tri, normals_gltf = repair_surface(positions_gltf, normals_gltf, faces_tri)
    targets = morph_targets(positions_gltf, names, delta_fn)
    W_final = weights_from_groups(obj)
    report["output"] = surface_stats(warped, faces)
    report["influences_max"] = int((W_final > 1e-5).sum(axis=1).max())
    report["morphs"] = [{"name": n,
                         "max_m": round(max(math.sqrt(sum(c * c for c in d)) for d in targets[k]), 4)}
                        for k, n in enumerate(names)]

    npz = args.npz or os.path.join(
        tempfile.mkdtemp(prefix="monk-body-"), os.path.basename(args.out).replace(".glb", ".npz"))
    np.savez_compressed(
        npz,
        positions=positions_gltf.astype(np.float32),
        normals=normals_gltf.astype(np.float32),
        uv=np.array(uv, dtype=np.float32),
        mh_uv=np.array(mh_uv, dtype=np.float32),
        faces=faces_tri.astype(np.int64),
        weights=W_final.astype(np.float32),
        targets=np.array(targets, dtype=np.float32),
        bone_names=np.array(OUR_BONES),
        morph_names=np.array(names),
    )
    report["bytes"] = int(os.path.getsize(npz))
    report["npz"] = npz
    with open(args.report, "w") as fh:
        json.dump(report, fh, indent=1)
    print("REPORT " + json.dumps({k: report[k] for k in ("source", "output", "bytes")}))
    print("STATS " + json.dumps({k: report[k] for k in ("output", "pre_subdiv")}))


if __name__ == "__main__":
    main()
