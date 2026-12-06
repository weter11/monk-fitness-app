#!/usr/bin/env python3
"""Cut the monk's Lai-Shan robe, trousers, wraps and shoes out of the body's own surface.

A garment is not a sweep around the torso. Cutting the panels from the skin keeps three things a
mathematical tube cannot: the cloth follows the body's real cross-section (chest, waist, deltoid,
calf), every vertex already carries the weights of the skin it sits on, so a sleeve bends with the
arm instead of tearing, and the hem can be opened and folded like cloth.

Each part is exported with its own vertices, triangles, normals, UVs and four-bone weights in the
appearance GLB's joint order:

    python3 scripts/character/mpfb/build_monk_garment.py --body-npz /tmp/monk_body.npz \
        --out /tmp/monk_garment.npz --report /tmp/monk_garment.json

The shell is dense because the body is (25k vertices): no subdivision pass is needed to make it
smooth, and Laplacian smoothing removes the skin's small anatomy without losing its silhouette.
"""

import argparse
import json
import math
import os
import sys
import tempfile

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from build_monk_assets import SKIN_JOINTS  # noqa: E402
from export_glb import SKIN_ORDER  # noqa: E402
from character_constants import (STANDING_ABDUCTION_DEGREES,  # noqa: E402
                                 TOE_OUT_DEGREES, APPAREL_ROUGHNESS, SKIN_ROUGHNESS)

# ----------------------------------------------------------------------------- config block
# Every authored magic number for the garment lives here. Material/pose constants come from the
# shared config; the geometric cuts below are the robe's own measurements in metres.
DEFAULT_SCRATCH = os.path.join(tempfile.gettempdir(), "monk-qa")

# The body hangs its arms beside the ribs, so a panel is selected by the joint that owns the skin,
# never by a box around the torso: a box takes the arm for chest, and a sleeve that owns the chest
# tears away from the shoulder the moment the arm lifts.
TORSO = ("Hips", "Spine", "Chest", "Neck", "LeftShoulder", "RightShoulder",
         "LeftScapula", "RightScapula")
ARM = ("LeftArm", "LeftForeArm", "RightArm", "RightForeArm")
LEG = ("LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg")
FOOT = ("LeftFoot", "LeftToeBase", "RightFoot", "RightToeBase")

SLEEVE_CUFF = 1.055           # past the elbow at 1.157: a three-quarter sleeve
TUNIC_HEM = 0.700
WAIST_CUT = 0.958             # the skirt takes over here; the body owns nothing wider below it
TROUSER_CUFF = 0.430
WRAP_TOP, WRAP_BOTTOM = 0.478, 0.070
SHOE_CUFF = 0.130             # raised 12 mm into the shin wraps: a cuff at 118 mm left a bare gap
SHOE_TOE_LIFT = 0.008         # extra toe-box room over the five lobes and their crevices
SHOE_STANDOFF = 0.020         # the shoe never comes closer than this to the foot it covers
TAIL_DROP = 0.215             # measured, not estimated: at 345 mm the tails still hung 110 mm under
                              # the sole at squat bottom, because the spring swing adds to the drop
SASH_BOTTOM, SASH_TOP = 0.952, 1.032   # the brief's belt band, under the ribs and over the hip
CENTRE_Z = 0.010
# -------------------------------------------------------------------------------------------


# --------------------------------------------------------------------------- small geometry kit
def smoothstep(edge0, edge1, x):
    t = np.clip((x - edge0) / (edge1 - edge0), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def vertex_normals(positions, faces):
    normals = np.zeros_like(positions)
    tri = positions[faces]
    face = np.cross(tri[:, 1] - tri[:, 0], tri[:, 2] - tri[:, 0])
    for corner in range(3):
        np.add.at(normals, faces[:, corner], face)
    length = np.linalg.norm(normals, axis=1, keepdims=True)
    return normals / np.maximum(length, 1e-12)


def adjacency(faces, count):
    """Vertex -> neighbours, deduplicated, as a CSR pair for the Laplacian passes."""
    edges = np.concatenate([faces[:, [0, 1]], faces[:, [1, 2]], faces[:, [2, 0]]], axis=0)
    edges = np.unique(np.sort(edges, axis=1), axis=0)
    rows = np.concatenate([edges[:, 0], edges[:, 1]])
    cols = np.concatenate([edges[:, 1], edges[:, 0]])
    order = np.argsort(rows, kind="stable")
    return np.searchsorted(rows[order], np.arange(count + 1)), cols[order]


def weld(positions, weights, faces, tolerance=1e-4):
    """One vertex per position. The body carries a copy of every chart-seam vertex, so an unwelded
    cut is a pile of open patches: the boundary walk finds a seam stub instead of the waist ring, the
    Laplacian pass cannot smooth across a seam, and the hem is welded to whichever stub it picked.
    """
    key = np.round(np.asarray(positions, np.float64) / tolerance).astype(np.int64)
    _, first, inverse = np.unique(key, axis=0, return_index=True, return_inverse=True)
    inverse = inverse.reshape(-1)
    count = len(first)
    out_positions = np.zeros((count, 3))
    out_weights = np.zeros((count, weights.shape[1]))
    hits = np.zeros(count)
    np.add.at(out_positions, inverse, positions)
    np.add.at(out_weights, inverse, weights)
    np.add.at(hits, inverse, 1.0)
    out_positions /= hits[:, None]
    out_weights /= hits[:, None]
    out_faces = inverse[faces]
    keep = ((out_faces[:, 0] != out_faces[:, 1]) & (out_faces[:, 1] != out_faces[:, 2]) &
            (out_faces[:, 0] != out_faces[:, 2]))
    return out_positions, out_weights, out_faces[keep]


def taubin(positions, faces, iterations=5, lam=0.55, mu=-0.58):
    """Smooth the shell without the volume loss plain Laplacian smoothing puts on a torso."""
    start, neighbours = adjacency(faces, len(positions))
    counts = np.diff(start).astype(np.float64)
    counts[counts == 0] = 1.0
    out = positions.copy()
    for _ in range(iterations):
        for factor in (lam, mu):
            sums = np.add.reduceat(out[neighbours], start[:-1], axis=0)
            out += factor * (sums / counts[:, None] - out)
    return out


def boundary_loops(faces):
    """Ordered boundary loops of an open shell."""
    edges = np.concatenate([faces[:, [0, 1]], faces[:, [1, 2]], faces[:, [2, 0]]], axis=0)
    unique, counts = np.unique(np.sort(edges, axis=1), axis=0, return_counts=True)
    boundary = unique[counts == 1]
    if not len(boundary):
        return []
    incident = {}
    for a, b in boundary:
        incident.setdefault(int(a), []).append(int(b))
        incident.setdefault(int(b), []).append(int(a))
    loops, seen = [], set()
    for seed in sorted(incident):
        if seed in seen:
            continue
        loop, previous, current, seen_seed = [seed], None, seed, seed
        seen.add(seed)
        while True:
            options = [n for n in incident[current] if n != previous]
            if not options:
                break
            nxt = options[0]
            if nxt == seen_seed and len(loop) > 2:
                break
            if nxt in seen:
                break
            loop.append(nxt)
            seen.add(nxt)
            previous, current = current, nxt
        if len(loop) > 6:
            loops.append(loop)
    loops.sort(key=len, reverse=True)
    return loops


def fair_boundaries(positions, faces, passes=3, blend=0.5):
    """Even out the free edge loops: a hem cut through triangles reads as a sawtooth silhouette.

    A Laplacian along the loop only — the neighbours off the loop are not in the graph — moves the
    staircase back onto the curve the hem is meant to follow without pulling the panel's body in.
    """
    out = positions.copy()
    for loop in boundary_loops(faces):
        if len(loop) < 6:
            continue
        ring = out[loop]
        for _ in range(passes):
            ahead = np.roll(ring, -1, axis=0)
            behind = np.roll(ring, 1, axis=0)
            ring = (1.0 - blend) * ring + blend * 0.5 * (ahead + behind)
        out[loop] = ring
    return out


def trim_band(loop, positions, normals, width, lift=0.004):
    """A folded band hanging off a cut edge: the collar, cuff and hem trim share one shape.

    Rows run from the cut edge outward to the band's free edge, bulging in the middle so the fold
    catches a highlight instead of reading as a painted stripe.
    """
    p, n = positions[loop], normals[loop]
    down = np.array([0.0, -1.0, 0.0])
    tangent = down - n * (n @ down)[:, None]
    tangent /= np.maximum(np.linalg.norm(tangent, axis=1, keepdims=True), 1e-9)
    # The free edge is pushed further out than the seam: at the base of the neck the surface turns
    # horizontal, and a band that only follows "down" there buries its outer edge in the skin.
    rows = [p + n * lift,
            p + tangent * (0.45 * width) + n * (lift + 0.010),
            p + tangent * width + n * (lift + 0.016)]
    vertices = np.concatenate(rows)
    count = len(loop)
    faces = []
    for row in range(2):
        for k in range(count):
            k2 = (k + 1) % count
            a, b = row * count + k, row * count + k2
            c, d = (row + 1) * count + k2, (row + 1) * count + k
            faces += [[a, b, c], [a, c, d]]
    return vertices, np.array(faces, np.int64)


def consistent_winding(faces):
    """Flip faces until every shared edge is traversed in opposite directions by its two faces."""
    edge_faces = {}
    for index, face in enumerate(faces):
        for k in range(3):
            a, b = int(face[k]), int(face[(k + 1) % 3])
            key = (a, b) if a < b else (b, a)
            edge_faces.setdefault(key, []).append((index, 1 if a < b else -1))
    flips = np.zeros(len(faces), bool)
    seen = np.zeros(len(faces), bool)
    for seed in range(len(faces)):
        if seen[seed]:
            continue
        seen[seed] = True
        queue = [seed]
        while queue:
            here = queue.pop()
            face = faces[here]
            for k in range(3):
                a, b = int(face[k]), int(face[(k + 1) % 3])
                key = (a, b) if a < b else (b, a)
                direction = 1 if a < b else -1
                for other, other_direction in edge_faces.get(key, ()):
                    if seen[other]:
                        continue
                    seen[other] = True
                    flips[other] = flips[here] ^ (direction == other_direction)
                    queue.append(other)
    out = faces.copy()
    out[flips] = out[flips][:, ::-1]
    return out


def harmonise(vertices, faces):
    """Make every face agree with its neighbours, then turn each closed shell outward.

    The body's own surface is rewound per triple (each face is wound with the normal it shades with),
    which is right for shading and leaves neighbours disagreeing along a UV seam; a panel cut from it
    inherits those flips, and a flipped face is a hole. Flipping a component is decided from its own
    signed area moment, so a ribbon (no enclosed volume) is left as it was drawn.
    """
    faces = consistent_winding(faces)
    edge_faces = {}
    for index, face in enumerate(faces):
        for k in range(3):
            a, b = int(face[k]), int(face[(k + 1) % 3])
            edge_faces.setdefault((a, b) if a < b else (b, a), []).append(index)
    label = np.full(len(faces), -1, np.int64)
    shells = 0
    for seed in range(len(faces)):
        if label[seed] >= 0:
            continue
        label[seed] = shells
        stack = [seed]
        while stack:
            here = stack.pop()
            face = faces[here]
            for k in range(3):
                a, b = int(face[k]), int(face[(k + 1) % 3])
                for other in edge_faces[(a, b) if a < b else (b, a)]:
                    if label[other] < 0:
                        label[other] = shells
                        stack.append(other)
        shells += 1
    tri = vertices[faces]
    normal = np.cross(tri[:, 1] - tri[:, 0], tri[:, 2] - tri[:, 0])
    centre = tri.mean(axis=1)
    out = faces.copy()
    for shell in range(shells):
        mask = label == shell
        origin = centre[mask].mean(axis=0)
        moment = float((normal[mask] * (centre[mask] - origin)).sum())
        scale = float(np.linalg.norm(normal[mask]).sum())
        if scale > 0.0 and moment < -0.10 * scale:
            out[mask] = out[mask][:, ::-1]
    return out


def orient(vertices, faces, reference):
    """Turn a whole shell outward against [reference]; one decision, so the shell stays coherent.

    Per-face flipping would fix a facet that disagrees with the hint by tearing its neighbours'
    winding, which is the very defect this pass exists to avoid.
    """
    tri = vertices[faces]
    normal = np.cross(tri[:, 1] - tri[:, 0], tri[:, 2] - tri[:, 0])
    hint = reference[faces].sum(axis=1)
    if float((normal * hint).sum()) < 0.0:
        return faces[:, ::-1].copy()
    return faces


class Grid:
    """Uniform-grid nearest lookup: the body is 25k vertices and the queries are a few thousand."""

    def __init__(self, points, cell=0.04):
        self.points = points
        self.cell = cell
        self.buckets = {}
        for index, key in enumerate(np.floor(points / cell).astype(np.int64)):
            self.buckets.setdefault(tuple(key), []).append(index)

    def nearest(self, query):
        """Index of the nearest point, or -1 when nothing lies within the search radius (the grid
        covers about 9 cm). Returning 0 instead handed a hanging hem vertex the pelvis normal and
        moved it half a metre."""
        best, best_distance = -1, np.inf
        key = np.floor(np.asarray(query) / self.cell).astype(np.int64)
        for radius in range(4):
            found = False
            for dx in range(-radius, radius + 1):
                for dy in range(-radius, radius + 1):
                    for dz in range(-radius, radius + 1):
                        if max(abs(dx), abs(dy), abs(dz)) != radius:
                            continue
                        for index in self.buckets.get((key[0] + dx, key[1] + dy,
                                                       key[2] + dz), ()):
                            found = True
                            distance = float(np.sum((self.points[index] - query) ** 2))
                            if distance < best_distance:
                                best, best_distance = index, distance
            if found and radius >= 1:
                break
        return best


def subdivide(vertices, faces, weights=None):
    """Midpoint split: the cut rings need more vertices than the body's own boundary carries.

    A 43-segment waist ring cannot hold a fold pattern; one split doubles it, and the midpoint
    weights are the exact average of the two skin weights the edge joins.
    """
    edges = np.sort(np.concatenate([faces[:, [0, 1]], faces[:, [1, 2]], faces[:, [2, 0]]]), axis=1)
    unique, inverse = np.unique(edges, axis=0, return_inverse=True)
    midpoints = 0.5 * (vertices[unique[:, 0]] + vertices[unique[:, 1]])
    count = len(vertices)
    faces_count = len(faces)
    # The edge array is block-ordered (every (a,b), then every (b,c), then every (c,a)); reshaping
    # it per face would scramble the midpoints and tear the shell.
    edge_index = np.stack([inverse[:faces_count], inverse[faces_count:2 * faces_count],
                           inverse[2 * faces_count:]], axis=1) + count

    a, b, c = faces[:, 0], faces[:, 1], faces[:, 2]
    m0, m1, m2 = edge_index[:, 0], edge_index[:, 1], edge_index[:, 2]
    faces_out = np.concatenate([
        np.stack([a, m0, m2], axis=1),
        np.stack([m0, b, m1], axis=1),
        np.stack([m2, m1, c], axis=1),
        np.stack([m0, m1, m2], axis=1),
    ])
    out_vertices = np.concatenate([vertices, midpoints])
    if weights is None:
        return out_vertices, faces_out, None
    out_weights = np.concatenate([weights, 0.5 * (weights[unique[:, 0]] + weights[unique[:, 1]])])
    return out_vertices, faces_out, out_weights


def subset(faces, keep):
    """Faces whose every corner survives the cut, compacted to a fresh vertex table."""
    picked = faces[np.all(keep[faces], axis=1)]
    used = np.unique(picked)
    remap = np.full(len(keep), -1, np.int64)
    remap[used] = np.arange(len(used))
    return used, remap[picked]


def planar_uv(points):
    """A one-metre-per-UV-unit chart: the linen tile is authored as five centimetres.

    A seam does not read on an isotropic weave, so a planar chart beats an unwrap here; scaling it
    away from metres is what turned the weave into a quilt.
    """
    return np.column_stack([points[:, 0] + 0.30 * points[:, 2], points[:, 1]])


def finalise(part, hint=None):
    """Compute normals for a finished panel. A caller that knows the outward side passes it as a hint;
    either way the faces are then made to agree with their neighbours, because the skin they were cut
    from does not."""
    faces = part["faces"] if hint is None else orient(part["vertices"], part["faces"], hint)
    part["faces"] = harmonise(part["vertices"], faces)
    part["normals"] = vertex_normals(part["vertices"], faces)
    part["uv"] = planar_uv(part["vertices"])
    return part


# --------------------------------------------------------------------------- panels
class Envelope:
    """Widest radius of a garment section, binned by height and angle.

    The skirt must clear the trousers it covers; measuring that on the finished trousers is the only
    way to know it, because the trouser's widest point is a corner of a two-lobe section, not a
    radius anyone can predict from the hip width.
    """

    def __init__(self, points, centre_z=CENTRE_Z, y_step=0.015, angle_step=0.12):
        self.centre_z = centre_z
        self.y_step, self.angle_step = y_step, angle_step
        self.buckets = {}
        radius = np.hypot(points[:, 0], points[:, 2] - centre_z)
        angle = np.arctan2(points[:, 0], points[:, 2] - centre_z)
        keys = np.stack([np.floor(points[:, 1] / y_step).astype(int),
                         np.floor(angle / angle_step).astype(int)], axis=1)
        for key, value in zip(map(tuple, keys), radius):
            self.buckets[key] = max(self.buckets.get(key, 0.0), float(value))

    def at(self, angle, y):
        key = (int(math.floor(y / self.y_step)), int(math.floor(angle / self.angle_step)))
        best = 0.0
        for dy in range(-1, 2):
            for da in range(-1, 2):
                best = max(best, self.buckets.get((key[0] + dy, key[1] + da), 0.0))
        return best



def torso_gap(y):
    """How far the robe stands off the trunk at height [y].

    The trapezius shelf is almost horizontal, so the cloth needs more room there than over the ribs:
    a 13 mm offset along a horizontal normal still leaves the robe inside the shoulder once the
    Laplacian pass has taken the curvature out of the shell.
    """
    return 0.013 + 0.006 * smoothstep(1.24, 1.42, y)


def close_small_holes(positions, faces, weights=None, min_y=1.35, min_size=8, max_size=44):
    """Cap the small open rings left where the sleeve cut meets the shoulder.

    Only the neckline (a long loop) is intentional above the chest; a ring of a few dozen vertices
    at the acromion is the sleeve's open top and shows straight through to the background.
    """
    loops = boundary_loops(faces)
    new_positions, new_faces, new_weights = [], [], []
    for loop in loops:
        if not (min_size <= len(loop) <= max_size):
            continue
        if float(positions[loop, 1].mean()) < min_y:
            continue
        centre = positions[loop].mean(axis=0)
        index = len(positions) + len(new_positions)
        new_positions.append(centre)
        if weights is not None:
            new_weights.append(weights[loop].mean(axis=0))
        for i in range(len(loop)):
            new_faces.append([loop[i], loop[(i + 1) % len(loop)], index])
    if not new_faces:
        return positions, faces, weights
    out = np.vstack([positions, np.asarray(new_positions)])
    out_faces = np.vstack([faces, np.asarray(new_faces, np.int64)])
    if weights is not None:
        weights = np.vstack([weights, np.asarray(new_weights)])
    return out, out_faces, weights


def build_tunic(body, trousers=None):
    positions, normals, faces = body["positions"], body["normals"], body["faces"]
    dom, y = body["dominant"], positions[:, 1]
    theta = np.arctan2(positions[:, 0], positions[:, 2] + 1e-9)

    # The collar sits at the base of the neck and dips only to the collarbone: a deeper scoop leaves
    # the sternum bare between two straps, which is the silhouette this garment replaces.
    # The opening is high and closed — chest covered, nape covered — and the wrap is carried by the
    # two collar bands crossing in front, not by a scoop cut out of the shell.
    neckline = 1.470 - 0.004 * np.cos(theta)
    torso = np.isin(dom, [body["index"][n] for n in TORSO])
    arm = np.isin(dom, [body["index"][n] for n in ARM])
    keep = (torso & (y <= neckline) & (y > WAIST_CUT)) | (arm & (y > SLEEVE_CUFF))

    used, panel = subset(faces, keep)
    p, n = positions[used], normals[used]
    ty = p[:, 1]
    ttheta = np.arctan2(p[:, 0], p[:, 2] + 1e-9)
    on_arm = np.isin(dom[used], [body["index"][k] for k in ARM])

    clearance = np.where(on_arm, 0.009 + 0.030 * smoothstep(1.36, SLEEVE_CUFF, ty),
                         torso_gap(ty))
    # The sleeve's inner wall faces the ribs; a loose sleeve there crosses the tunic side, so that
    # half is pulled back onto the body.
    axis_x = np.where(p[:, 0] >= 0.0, 0.186, -0.186)
    radial = p - np.stack([axis_x, np.zeros(len(p)), np.full(len(p), CENTRE_Z)], axis=1)
    inward = on_arm & ((radial[:, 0] * n[:, 0] + radial[:, 2] * n[:, 2]) < 0.0)
    clearance = np.where(inward, np.minimum(clearance, 0.011), clearance)

    out = taubin(p + n * clearance[:, None], panel, iterations=4)
    out = enforce_clearance(out, body, 0.010)

    # A cuff that widens reads as loose cloth; a straight tube reads as a sleeve the arm outgrew.
    cuff = on_arm & (out[:, 1] < SLEEVE_CUFF + 0.035)
    out[cuff] += n[cuff] * (0.012 * smoothstep(SLEEVE_CUFF + 0.035, SLEEVE_CUFF, out[cuff, 1]))[:, None]

    out, panel, panel_weights = subdivide(out, panel, body["weights"][used])
    out = taubin(out, panel, iterations=4)
    # The cut leaves the sleeve tops as open rings at the acromion: through them the camera sees the
    # room behind the character, which reads as a gap under the arm. Cap each small shoulder loop
    # before the neckline snap, while its ring is still a boundary to close.
    out, panel, panel_weights = close_small_holes(out, panel, panel_weights)
    out = taubin(out, panel, iterations=2)
    out = snap_cut_edges(out, panel)

    # The panel inherits the body's winding and subdivision preserves it: re-orienting face by face
    # against an averaged normal flips isolated facets and leaves the shell self-disagreeing.
    faces_out = panel
    envelope = Envelope(trousers["vertices"]) if trousers is not None else None
    out, faces_out = add_skirt(out, faces_out, envelope)
    # The neckline snap and the skirt both move the surface after the first correction, and the snap
    # is measured about the body axis rather than the neck's.
    out = enforce_clearance(out, body, 0.010)
    # The hem is the longest free edge in the outfit and the one nearest the floor: it is faired last,
    # after the skirt has been welded on, so the smoothing cannot pull the seam open.
    out = fair_boundaries(out, faces_out, passes=3, blend=0.5)

    weights = np.zeros((len(out), body["weights"].shape[1]))
    weights[:len(panel_weights)] = panel_weights
    weights[len(panel_weights):, body["index"]["Hips"]] = 1.0
    part = finalise({"vertices": out, "faces": faces_out, "source": None,
                     "body_weights": weights, "skirt_from": len(panel_weights)})
    return part


def snap_cut_edges(positions, faces):
    """Flatten the waist and cuff cuts: a cut through a triangulated body is a staircase.

    Snapping the ring onto its own plane is what makes the edge read as a cut edge rather than as a
    torn one; the hem is welded to the skirt and needs no snap.
    """
    out = positions.copy()
    waist_loops, cuff_loops = [], []
    for loop in boundary_loops(faces):
        mean_y = float(out[loop, 1].mean())
        mean_x = float(np.abs(out[loop, 0]).mean())
        if abs(mean_y - WAIST_CUT) < 0.05 and mean_x < 0.13:
            waist_loops.append(loop)
        elif mean_y < 1.12 and mean_x > 0.14:
            cuff_loops.append(loop)
    for loop in waist_loops:
        out[loop, 1] = WAIST_CUT
    for loop in cuff_loops:
        out[loop, 1] = SLEEVE_CUFF + 0.004
    for loop in boundary_loops(faces):
        if float(out[loop, 1].mean()) > 1.35 and len(loop) > 50:
            # Only the neckline is a free edge up here now; the sleeve tops are capped before this
            # pass. The collar covers the seam, so the edge is pushed clear of the neck along the
            # cloth's own normal.
            out[loop] += vertex_normals(out, faces)[loop] * 0.010
    # The rim crosses the trapezius and the V-lapel crosses the sternum: both are cut edges through a
    # triangulated surface, and both read as a staircase until the loop is faired.
    return fair_boundaries(out, faces, passes=4, blend=0.55)


def add_skirt(positions, faces, envelope=None, rows=20):
    """Weld a skirt to the waist ring and hang it: flare plus sculpted vertical folds.

    The body has no cloth between the legs, so the skirt cannot be cut from skin — it is a panel
    sewn to the tunic's own waist edge, which is also the only way to keep the two continuous.
    """
    loops = boundary_loops(faces)
    waist = min(loops, key=lambda loop: abs(positions[loop, 1].mean() - WAIST_CUT))
    ring = positions[waist]
    centre = ring.mean(axis=0)
    centre_z = 0.5 * (ring[:, 2].min() + ring[:, 2].max())
    theta = np.arctan2(ring[:, 0], ring[:, 2] - centre_z + 1e-9)
    count = len(waist)

    vertices = [positions]
    base = len(positions)
    previous = np.asarray(waist, np.int64)
    faces_out = [faces]
    for row in range(1, rows + 1):
        t = row / rows
        y = WAIST_CUT - (WAIST_CUT - TUNIC_HEM) * t
        # The skirt keeps its front/back sweep but is pinched at the sides, where the hanging hands
        # pass: a full 36% flare there is wider than the wrist line and swallows the hands. The flare
        # itself has to keep opening all the way to the hem — the skirt's own test measures a 10 mm
        # gain from the hip band down to the hem, and 30% spent most of the reach above the hip band.
        side_pinch = 1.0 - 0.82 * np.abs(np.sin(theta))
        flare = 1.0 + 0.360 * t ** 1.30 * side_pinch
        # Folds deepen as the cloth hangs free: an even taper is the barrel this replaces.
        fold = (0.006 + 0.011 * t ** 1.2) * (0.55 + 0.45 * np.cos(9.0 * theta + 0.9)
                                             ) + 0.003 * t * np.cos(15.0 * theta - 0.4)
        radial = np.stack([ring[:, 0] - centre[0], np.zeros(count), ring[:, 2] - centre_z], axis=1)
        reach = np.linalg.norm(radial[:, [0, 2]], axis=1, keepdims=True)
        # A waist-ring vertex on the ring's own axis has no radial direction; dividing by its
        # epsilon-length radius sends the fold 60 cm out and drags a sliver across the frame.
        flat = (reach[:, 0] < 1e-4)
        radial[:, 0] = np.where(flat, np.sin(theta), radial[:, 0])
        radial[:, 2] = np.where(flat, np.cos(theta), radial[:, 2])
        direction = radial / np.maximum(reach, 1.0 if flat.any() else 1e-9)
        direction[flat, 0] = np.sin(theta[flat])
        direction[flat, 2] = np.cos(theta[flat])
        row_positions = np.stack([
            centre[0] + (ring[:, 0] - centre[0]) * flare + direction[:, 0] * fold,
            np.full(count, y) + (0.010 * (0.5 + 0.5 * np.cos(5.0 * theta + 0.7)) if row == rows else 0.0),
            centre_z + (ring[:, 2] - centre_z) * flare + direction[:, 2] * fold,
        ], axis=1)
        if envelope is not None:
            for index in range(count):
                angle = math.atan2(row_positions[index, 0] - centre[0],
                                   row_positions[index, 2] - centre_z)
                # A 14 mm stand-off is enough at rest but folds away under the quadriceps in a deep
                # squat; the body's own surface passes through it at the knee. Keep a looser robe
                # (26 mm at the sash, opening to 42 mm by the hem) so the thigh never reaches the
                # cloth at the bottom of the rep, and the hem keeps opening below the hip band
                # instead of being held to the thigh's own width.
                wanted = envelope.at(angle, y) + 0.026 + 0.016 * t
                dx = row_positions[index, 0] - centre[0]
                dz = row_positions[index, 2] - centre_z
                have = math.hypot(dx, dz)
                if have < wanted:
                    # Scale about the centre, never divide by a radius that is ~0: one waist vertex
                    # that sits on the ring's own axis is otherwise thrown 60 cm out and drags a
                    # sliver of cloth across the frame.
                    if have < 1e-4:
                        dx, dz, have = math.sin(angle), math.cos(angle), 1.0
                    row_positions[index, 0] = centre[0] + dx * (wanted / have)
                    row_positions[index, 2] = centre_z + dz * (wanted / have)
        vertices.append(row_positions)
        current = np.arange(count) + base + (row - 1) * count
        quad = np.stack([previous, np.roll(previous, -1), np.roll(current, -1), current], axis=1)
        faces_out.append(np.stack([quad[:, [0, 1, 2]], quad[:, [0, 2, 3]]], axis=1).reshape(-1, 3))
        previous = current

    out = np.concatenate(vertices)
    faces_all = np.concatenate(faces_out)
    skirt = np.arange(len(faces), len(faces_all))
    # One winding for the whole skirt, decided from the waist ring the torso already owns. Flipping
    # per face splits neighbouring quads against each other, and the seam then reads as black slivers.
    tri = out[faces_all[skirt]]
    normal = np.cross(tri[0, 1] - tri[0, 0], tri[0, 2] - tri[0, 0])
    centroid = tri[0].mean(axis=0)
    radial = np.array([centroid[0] - centre[0], 0.0, centroid[2] - centre_z])
    if float(normal @ radial) < 0.0:
        faces_all[skirt] = faces_all[skirt][:, ::-1]
    return out, faces_all


def enforce_clearance(vertices, body, minimum, source=None):
    """Lift any vertex that smoothing pulled inside the skin back out along the skin's normal.

    Smoothing a dense shell over a narrow shoulder reaches into the deltoid, and the thigh gap in an
    A-pose is 2 mm wide, so a pass that finds the *nearest* vertex measures the other leg's inner
    wall there and pushes the cloth deeper. A panel that knows which skin it was cut from passes
    `source`, and the standoff is measured on the surface it belongs to.
    """
    grid = Grid(body["positions"], cell=0.03)
    out = vertices.copy()
    for index, point in enumerate(out):
        at = int(source[index]) if source is not None else grid.nearest(point)
        if at < 0:
            continue
        normal = body["normals"][at]
        distance = float((point - body["positions"][at]) @ normal)
        if distance < minimum:
            out[index] = point + normal * (minimum - distance)
    return out


def build_trousers(body):
    positions, normals, faces = body["positions"], body["normals"], body["faces"]
    dom, y = body["dominant"], positions[:, 1]
    legs = np.isin(dom, [body["index"][n] for n in LEG])
    seat = (dom == body["index"]["Hips"]) & (y < 1.012)
    keep = (legs | seat) & (y > TROUSER_CUFF - 0.012) & (y < 1.014)

    used, panel = subset(faces, keep)
    p, n = positions[used], normals[used]
    ty = p[:, 1]
    # Baggy through the thigh, gathered at the calf: a trouser narrower than the leg it covers
    # reads as leggings and shows every glute at the bottom of a squat.
    clearance = 0.024 + 0.022 * smoothstep(0.92, 0.62, ty) + 0.008 * smoothstep(0.70, 0.50, ty)
    clearance = np.where(ty < 0.52, 0.010 + (clearance - 0.010) * smoothstep(0.44, 0.56, ty), clearance)
    offset = p + n * clearance[:, None]
    # The perineum's own normals point sideways, into the two thighs: offsetting along them buries the
    # crotch 35 mm inside a leg. Trousers do not do that — the crotch seam hangs below the perineum,
    # on the midline, which is the only space both legs leave. Gusset it there.
    gusset = ((dom[used] == body["index"]["Hips"]) & (ty > 0.80) & (ty < 0.92) &
              (np.abs(p[:, 0]) < 0.055) & (np.abs(p[:, 2] - CENTRE_Z) < 0.065))
    offset[gusset, 1] -= 0.026
    offset[gusset, 0] = np.clip(offset[gusset, 0], -0.006, 0.006)
    # The body's own crotch is a narrow fin between the thighs, about 12 mm wide, sealed front and
    # back. Cloth cut from the fin belongs in that slot: pushed out along the fin's normal it lands
    # 35 mm inside a thigh, and neither the Laplacian pass nor the standoff pass may move it back out.
    midline = np.abs(p[:, 0]) < 0.022
    # The perineum itself: cloth cut from it has to hang under it, not through it.
    offset[midline, 1] -= np.where(ty[midline] > 0.90, 0.050, np.where(ty[midline] > 0.86, 0.034, 0.012))
    offset[midline, 0] = np.clip(offset[midline, 0], -0.006, 0.006)
    out = taubin(inner_wall(offset, positions[used]), panel, iterations=3)

    theta = np.arctan2(out[:, 0], out[:, 2] + 1e-9)
    gather = smoothstep(0.68, 0.46, out[:, 1])
    ripple = 0.008 * gather * np.cos(9.0 * theta + 0.8)
    out[:, 0] += np.cos(theta) * ripple
    out[:, 2] += np.sin(theta) * ripple
    cuff = out[:, 1] < TROUSER_CUFF + 0.022
    # A level cut, not a scallop: the cosine that made the cuff "gathered" also made it a sawtooth.
    out[cuff, 1] = TROUSER_CUFF
    out = enforce_clearance(inner_wall(out, positions[used]), body, 0.010, used)
    out[midline, 0] = np.clip(out[midline, 0], -0.006, 0.006)
    out = fair_boundaries(out, panel, passes=4, blend=0.55)
    return finalise({"vertices": out, "faces": panel, "source": used, "midline": midline})



def inner_wall(vertices, skin):
    """Keep each leg's inner wall on its own side of the midline.

    The A-pose leaves about 18 mm between the two thighs. Offsetting both by the trouser's own
    clearance moves the left wall a few millimetres past x = 0 and the right wall the other way, so
    the two sheets swap sides; smoothing then hands each leg cloth that belongs to the other one, and
    it finishes 40 mm inside the thigh. The wall is flat at the midline instead — the gap the pose
    leaves is the only place both legs can be covered at once.
    """
    out = vertices.copy()
    side = np.sign(skin[:, 0])
    out[:, 0] = np.where(side >= 0.0, np.maximum(out[:, 0], 0.0005),
                         np.minimum(out[:, 0], -0.0005))
    return out


def build_wraps(body, side):
    positions, normals, faces = body["positions"], body["normals"], body["faces"]
    dom, y = body["dominant"], positions[:, 1]
    keep = (dom == body["index"]["LeftLeg" if side == "L" else "RightLeg"]) & \
        (y > WRAP_BOTTOM) & (y < WRAP_TOP)
    used, panel = subset(faces, keep)
    p, n = positions[used], normals[used]
    clearance = 0.010 + 0.008 * smoothstep(0.42, 0.478, p[:, 1])
    out = taubin(p + n * clearance[:, None], panel, iterations=2)
    out += vertex_normals(out, panel) * 0.004
    out = enforce_clearance(out, body, 0.006, used)
    # A spiral ridge: a wrap reads as a band only where its turns catch the light.
    theta = np.arctan2(out[:, 0], out[:, 2] + 1e-9)
    ridge = 0.0018 * np.sin(32.0 * out[:, 1] + 2.0 * theta)
    out[:, 0] += np.cos(theta) * ridge
    out[:, 2] += np.sin(theta) * ridge
    out = fair_boundaries(out, panel, passes=3, blend=0.5)
    return finalise({"vertices": out, "faces": panel, "source": used})


def build_shoe(body, side):
    positions, normals, faces = body["positions"], body["normals"], body["faces"]
    dom, y = body["dominant"], positions[:, 1]
    allowed = ("LeftFoot", "LeftToeBase") if side == "L" else ("RightFoot", "RightToeBase")
    keep = np.isin(dom, [body["index"][n] for n in allowed]) & (y < SHOE_CUFF)
    used, panel = subset(faces, keep)
    p, n = positions[used], normals[used]
    # A shoe is not the foot's surface pushed out: the toes are five lobes with crevices between them,
    # and a normal offset folded into a crevice turns back through the skin. The last is smoothed into
    # one form first, then offset — which is what a cloth shoe over a foot actually looks like.
    form = taubin(p, panel, iterations=12)
    # Directions from the smoothed form, positions from the foot: smoothing the *positions* would
    # shorten the toe and leave the toes outside their own shoe.
    n_form = vertex_normals(form, panel)
    out = p + n_form * 0.024
    # The toe box is the end the foot pushes hardest: five lobes and four crevices in 60 mm, so a
    # single offset leaves the crest of each toe 6 mm inside its own shoe.
    toe = np.isin(dom[used], [body["index"]["LeftToeBase"], body["index"]["RightToeBase"]])
    out[toe] += n_form[toe] * SHOE_TOE_LIFT
    out = enforce_clearance(out, body, 0.008)
    rim = positions[used, 1] > SHOE_CUFF - 0.030
    out[rim, 1] = np.maximum(out[rim, 1], SHOE_CUFF + 0.004)
    # A cloth shoe has a flat sole; the foot's own underside curves up at the arch.
    sole = positions[used, 1] < 0.040
    out[sole, 1] = 0.012 + 0.28 * np.maximum(positions[used, 1][sole] - 0.030, 0.0)
    edge = positions[used, 1] < 0.026
    out[edge, 0] *= 1.04
    out[edge, 2] = CENTRE_Z + (out[edge, 2] - CENTRE_Z) * 1.04
    # The sole and the rim are built after the offset and both move vertices off the shoe's own
    # outward direction, so the last word is the construction itself: every vertex keeps at least
    # the shoe's standoff measured along the foot's smoothed normal.
    along = np.einsum("ij,ij->i", out - p, n_form)
    out += n_form * np.maximum(SHOE_STANDOFF - along, 0.0)[:, None]
    out = enforce_clearance(out, body, 0.012)
    out = fair_boundaries(out, panel, passes=3, blend=0.5)
    return finalise({"vertices": out, "faces": panel, "source": used})


def build_lapel(body, path, width):
    """A ribbon laid on the robe along [path]: the crossed band of a Lai-Shan collar.

    The path is measured on the *skin* with the robe's own standoff plus a margin, so the band stays
    proud of the cloth wherever the tunic's smoothing has moved it, and cannot inherit the tunic's
    own small errors.
    """
    grid = Grid(body["positions"], cell=0.03)
    rows, hints = [], []
    for index in range(len(path) - 1):
        a, b = np.array(path[index]), np.array(path[index + 1])
        steps = max(2, int(np.linalg.norm(b - a) / 0.012))
        for step in range(steps):
            point = a + (b - a) * (step / steps)
            at = grid.nearest(point)
            surface, normal = body["positions"][at], body["normals"][at]
            lift = torso_gap(float(surface[1])) + 0.010
            tangent = (b - a) / max(np.linalg.norm(b - a), 1e-9)
            across = np.cross(normal, tangent)
            across /= max(np.linalg.norm(across), 1e-9)
            base = surface + normal * lift
            rows.append([base + across * width * 0.5, base + normal * 0.005,
                         base - across * width * 0.5])
            hints += [normal, normal, normal]
    vertices = np.array(rows).reshape(-1, 3)
    count = len(rows)
    faces = []
    for i in range(count - 1):
        a, b, c = i * 3, i * 3 + 1, i * 3 + 2
        d, e, f = (i + 1) * 3, (i + 1) * 3 + 1, (i + 1) * 3 + 2
        faces += [[a, b, e], [a, e, d], [b, c, f], [b, f, e]]
    faces = consistent_winding(np.array(faces, np.int64))
    # The band's free edge crosses onto the throat and the clavicle, which stand closer than the
    # chest the path was measured on; the ribbon is square and does not follow them.
    vertices = enforce_clearance(vertices, body, 0.012)
    vertices = fair_boundaries(vertices, faces, passes=3, blend=0.5)
    return finalise({"vertices": vertices, "faces": faces, "source": None}, np.array(hints))


def build_sash(body, tunic):
    """A wide wrapped band over the cinched waist, with a knot and two hanging ends.

    The band is measured on the *tunic*, not on the body: the belt is worn over the robe, so a radius
    read from the skin (or from the body's waist) puts the band 1 mm inside the cloth it is meant to
    hold, and every fold of the tunic surfaces through it.
    """
    envelope = Envelope(tunic["vertices"])
    waist = body["positions"][(body["positions"][:, 1] > SASH_BOTTOM - 0.03) &
                              (body["positions"][:, 1] < SASH_TOP + 0.03) &
                              (np.abs(body["positions"][:, 0]) < 0.21)]
    radius_of = np.linalg.norm(waist[:, [0, 2]] - np.array([0.0, CENTRE_Z]), axis=1)
    waist_angle = np.arctan2(waist[:, 0], waist[:, 2] + 1e-9)
    angles = np.linspace(0.0, 2.0 * math.pi, 64, endpoint=False)
    radii = np.zeros(len(angles))
    rings = []
    for row in range(10):
        t = row / 9.0
        ring = []
        for index, angle in enumerate(angles):
            reach = radius_of[np.abs(np.angle(np.exp(1j * (waist_angle - angle)))) < 0.13]
            skin = (float(np.max(reach)) if len(reach) > 6 else 0.160) + 0.018
            # The wrap climbs at the left hip and dips at the right: a level band is a belt.
            y = (SASH_BOTTOM + (SASH_TOP - SASH_BOTTOM) * t
                 + 0.006 * math.sin(angle + 0.5) * (1 - 0.5 * t))
            radius = max(skin, envelope.at(angle, y) + 0.016)
            radii[index] = max(radii[index], radius)
            ring.append([math.sin(angle) * radius, y, CENTRE_Z + math.cos(angle) * radius])
        rings.append(ring)
    vertices = np.array(rings).reshape(-1, 3)
    faces = []
    for row in range(len(rings) - 1):
        for k in range(len(angles)):
            k2 = (k + 1) % len(angles)
            a, b = row * 64 + k, row * 64 + k2
            c, d = (row + 1) * 64 + k2, (row + 1) * 64 + k
            faces += [[a, b, c], [a, c, d]]
    faces = np.array(faces, np.int64)
    hint = np.stack([vertices[:, 0], np.zeros(len(vertices)), vertices[:, 2] - CENTRE_Z], axis=1)
    # The band's two free edges are cut through 64 quads and step at every one of them.
    vertices = fair_boundaries(vertices, faces, passes=3, blend=0.5)
    parts = {"Sash_Band": finalise({"vertices": vertices, "faces": faces, "source": None}, hint)}
    # Knot: a band folded back over the sash at the left front hip, standing proud of the wrap.
    front = CENTRE_Z + float(radii[0])
    # The knot sits on the left hip, clear of the crease the thigh closes on in a deep squat: at the
    # front of the belt it is the first thing the thigh rises through.
    knot_path = [(0.150, 1.034, front - 0.020), (0.128, 1.016, front + 0.014),
                 (0.086, 0.996, front + 0.030), (0.040, 0.976, front + 0.024)]
    rows = []
    for index in range(len(knot_path) - 1):
        a, b = np.array(knot_path[index]), np.array(knot_path[index + 1])
        for step in range(5):
            point = a + (b - a) * (step / 5.0)
            tangent = (b - a) / np.linalg.norm(b - a)
            across = np.cross(np.array([0.0, 0.0, 1.0]), tangent)
            across /= max(np.linalg.norm(across), 1e-9)
            rows.append([point + across * 0.048, point + np.array([0.0, 0.0, 0.016]),
                         point - across * 0.048])
    kv = np.array(rows).reshape(-1, 3)
    kf = []
    for i in range(len(rows) - 1):
        a, b, c = i * 3, i * 3 + 1, i * 3 + 2
        d, e, f = (i + 1) * 3, (i + 1) * 3 + 1, (i + 1) * 3 + 2
        kf += [[a, b, e], [a, e, d], [b, c, f], [b, f, e]]
    kf = np.array(kf, np.int64)
    parts["Sash_Knot"] = finalise({"vertices": kv, "faces": kf, "source": None},
                                  np.tile(np.array([0.0, 0.0, 1.0]), (len(kv), 1)))

    for side, sign in (("L", 1.0), ("R", -1.0)):
        root = np.array([0.048 * sign, 0.962, front + 0.006])
        rows = []
        for i in range(19):
            t = i / 18.0
            # The drop is measured against the squat: the pelvis falls 557 mm at the bottom and a
            # 405 mm tail put its tip 2 mm through the floor. 345 mm leaves the tip 60 mm clear.
            centre = root + np.array([0.020 * sign * t + 0.010 * sign * math.sin(t * 2.4),
                                      -TAIL_DROP * t,
                                      0.040 * math.sin(t * 1.2) + 0.040 * t * t])
            half = 0.038 - 0.010 * t
            twist = 0.35 * math.sin(t * 2.2)
            across = np.array([math.cos(twist) * sign, 0.0, math.sin(twist)])
            rows.append([centre + across * half,
                         centre + np.array([0.0, 0.0, 0.010]),
                         centre - across * half])
        v = np.array(rows).reshape(-1, 3)
        f = []
        for i in range(len(rows) - 1):
            a, b, c = i * 3, i * 3 + 1, i * 3 + 2
            d, e, g = (i + 1) * 3, (i + 1) * 3 + 1, (i + 1) * 3 + 2
            f += [[a, b, e], [a, e, d], [b, c, g], [b, g, e]]
        f = np.array(f, np.int64)
        v = fair_boundaries(v, f, passes=3, blend=0.5)
        parts["Sash_Tail_" + side] = finalise({"vertices": v, "faces": f, "source": None},
                                              np.tile(np.array([0.0, 0.0, 1.0]), (len(v), 1)))
    return parts


def merge(parts):
    vertices, faces, normals, uvs, base = [], [], [], [], 0
    for part in parts:
        vertices.append(part["vertices"])
        normals.append(part["normals"])
        uvs.append(part["uv"])
        faces.append(part["faces"] + base)
        base += len(part["vertices"])
    return {"vertices": np.concatenate(vertices), "normals": np.concatenate(normals),
            "uv": np.concatenate(uvs), "faces": np.concatenate(faces), "source": None}


# --------------------------------------------------------------------------- weights
COLOURS = {name: i for i, name in enumerate(SKIN_JOINTS)}
BODY_TO_FULL = np.array([COLOURS[name] for name in SKIN_ORDER])


def full_weights(body, used):
    """The skin's 52 channels widened into the appearance palette (52 rig + 10 cloth + ground).

    The mapping is by bone name: the body's own palette groups each limb's finger bones together,
    while the export table interleaves the two hands, so a positional copy skins the arms to the
    fingers and tears the garment apart on the first pose.
    """
    out = np.zeros((len(used), len(SKIN_JOINTS)), np.float64)
    out[:, body["to_full"]] = body["weights"][used]
    return out


def weights_nearest(body, points, allowed=None):
    """Nearest skin vertex, optionally only among the bones that could own this panel.

    A sash ring stands off the waist far enough that its nearest skin is the forearm hanging beside
    it; restricting the search to the joints the panel belongs to is what keeps a belt on the pelvis.
    """
    candidates = body["positions"]
    if allowed is not None:
        mask = np.isin(body["dominant"], [body["index"][name] for name in allowed])
        candidates = body["positions"][mask]
        index = np.flatnonzero(mask)
    else:
        index = np.arange(len(body["positions"]))
    grid = Grid(candidates, cell=0.03)
    picked = np.array([grid.nearest(point) for point in points], np.int64)
    if (picked < 0).any():
        # A panel vertex further out than the grid reaches follows the nearest skin it can see.
        missing = np.flatnonzero(picked < 0)
        far = np.asarray(points, np.float64)[missing]
        distance = ((far[:, None, :] - np.asarray(candidates)[None, :, :]) ** 2).sum(axis=2)
        picked[missing] = np.argmin(distance, axis=1)
    used = index[picked]
    return full_weights(body, used)


def smooth_weights(weights, faces, iterations=2, blend=0.5):
    start, neighbours = adjacency(faces, len(weights))
    counts = np.diff(start).astype(np.float64)
    counts[counts == 0] = 1.0
    out = weights.copy()
    for _ in range(iterations):
        sums = np.add.reduceat(out[neighbours], start[:-1], axis=0)
        out = (1.0 - blend) * out + blend * (sums / counts[:, None])
    out /= np.maximum(out.sum(axis=1, keepdims=True), 1e-9)
    return out


def rule_weights(name, positions):
    """The hanging sash ends, skinned by construction: three cloth bones each, hips at the root."""
    count = len(positions)
    weights = np.zeros((count, len(SKIN_JOINTS)))
    y = positions[:, 1]
    for index in range(count):
        if name in ("Sash_Band", "Sash_Knot"):
            weights[index, COLOURS["Hips"]] = 1.0
        elif name.startswith("Sash_Tail"):
            side = name[-1]
            t = min(1.0, max(0.0, (0.962 - y[index]) / 0.405))
            segment = t * 3.0
            if segment < 1.0:
                weights[index, COLOURS["Sash_%s1" % side]] = 1.0 - 0.5 * segment
                weights[index, COLOURS["Hips"]] = 0.5 * segment
            elif segment < 2.0:
                u = segment - 1.0
                weights[index, COLOURS["Sash_%s2" % side]] = u
                weights[index, COLOURS["Sash_%s1" % side]] = 1.0 - u
            else:
                u = min(1.0, segment - 2.0)
                weights[index, COLOURS["Sash_%s3" % side]] = u
                weights[index, COLOURS["Sash_%s2" % side]] = 1.0 - u
    return weights


def prune(weights, limit=4):
    """Four heaviest influences, renormalised, in the palette's own joint slots."""
    order = np.argsort(-weights, axis=1)[:, :limit]
    joints = order.astype(np.uint8)
    values = np.take_along_axis(weights, order, axis=1).astype(np.float32)
    values /= np.maximum(values.sum(axis=1, keepdims=True), 1e-9)
    return joints, values


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--scratch", default=DEFAULT_SCRATCH,
                    help="base directory for scratch npz and report files")
    ap.add_argument("--body-npz", default=None,
                    help="body npz (default: <scratch>/monk_body.npz)")
    ap.add_argument("--out", default=None, help="output npz (default: <scratch>/monk_garment.npz)")
    ap.add_argument("--report", default=None,
                    help="report JSON (default: <scratch>/monk_garment_report.json)")
    args = ap.parse_args()
    args.body_npz = args.body_npz or os.path.join(args.scratch, "monk_body.npz")
    args.out = args.out or os.path.join(args.scratch, "monk_garment.npz")
    args.report = args.report or os.path.join(args.scratch, "monk_garment_report.json")
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    os.makedirs(os.path.dirname(os.path.abspath(args.report)), exist_ok=True)

    z = np.load(args.body_npz, allow_pickle=True)
    positions, weights, faces = weld(z["positions"].astype(np.float64),
                                     z["weights"].astype(np.float64),
                                     z["faces"].astype(np.int64))
    body = {
        "positions": positions,
        "normals": vertex_normals(positions, faces),
        "faces": faces,
        "weights": weights,
        "bone_names": [str(s) for s in z["bone_names"]],
    }
    body["index"] = {name: i for i, name in enumerate(body["bone_names"])}
    body["to_full"] = np.array([COLOURS[name] for name in body["bone_names"]])
    body["dominant"] = body["weights"].argmax(axis=1)

    trousers = build_trousers(body)
    tunic = build_tunic(body, trousers)
    parts = {"Tunic": tunic, "Trousers": trousers}
    for side in ("L", "R"):
        parts["ShinWrap_" + side] = build_wraps(body, side)
        parts["Shoe_" + side] = build_shoe(body, side)

    # Crossed collar: the wearer's left panel crosses the chest and ends at the right hip.
    parts["Collar_R"] = build_lapel(body, [(-0.070, 1.452, 0.050), (-0.040, 1.380, 0.118),
                                          (-0.002, 1.302, 0.146), (0.045, 1.222, 0.146),
                                          (0.090, 1.138, 0.124), (0.115, 1.055, 0.104)], 0.086)
    parts["Collar_L"] = build_lapel(body, [(0.070, 1.452, 0.050), (0.048, 1.390, 0.112),
                                          (0.014, 1.312, 0.142), (-0.032, 1.228, 0.144),
                                          (-0.080, 1.136, 0.122), (-0.108, 1.048, 0.100)], 0.094)
    parts.update(build_sash(body, tunic))

    tunic_grid = Grid(tunic["vertices"], cell=0.03)

    def on_tunic(points):
        """The panel underneath: a collar or a belt moves exactly as the cloth it is sewn to."""
        picked = np.array([tunic_grid.nearest(point) for point in points], np.int64)
        out = np.zeros((len(points), len(SKIN_JOINTS)))
        out[np.arange(len(points))[:, None], tunic["joints"][picked]] = tunic["weights"][picked]
        return out

    for name, part in parts.items():
        if name == "Tunic":
            weights = np.zeros((len(part["vertices"]), len(SKIN_JOINTS)))
            weights[:, body["to_full"]] = part["body_weights"]
            # The skirt hangs free of the skin, so the skin nearest it is the pelvis and the thigh
            # below. Measuring it on the pelvis alone lets the thighs pass straight through the cloth
            # at the bottom of a squat, which is the one pose a robe is worn for.
            skirt = np.arange(part["skirt_from"], len(part["vertices"]))
            if len(skirt):
                points = part["vertices"][skirt]
                hips = weights_nearest(body, points, ("Hips", "LeftUpLeg", "RightUpLeg"))
                # A skirt that only rides the pelvis is a curtain the thighs walk through. Below the
                # hip it rides the thigh it hangs over, blended across the midline so the front of the
                # hem is carried by both legs rather than snapping to one as the wearer turns.
                left = weights_nearest(body, points, ("LeftUpLeg",))
                right = weights_nearest(body, points, ("RightUpLeg",))
                across = 0.5 + 0.5 * np.tanh(points[:, 0] / 0.030)
                legs = across[:, None] * left + (1.0 - across)[:, None] * right
                ride = smoothstep(0.99, 0.90, points[:, 1])[:, None]
                weights[skirt] = (1.0 - ride) * hips + ride * legs
                # The hem cloth bones keep a share, so the runtime's spring still has cloth to swing.
                # That share is a fixed bind-space transform in the static palette and in the
                # measurement, though: at 25 % the skirt lags the thighs by enough to let a squatting
                # knee through it. Keep only a token share so the spring still has a handle.
                share = 0.04 * smoothstep(0.93, 0.74, part["vertices"][skirt, 1])
                hem = np.where(part["vertices"][skirt, 2] >= 0.0,
                               COLOURS["Hem_F1"], COLOURS["Hem_B1"])
                weights[skirt] *= (1.0 - share)[:, None]
                weights[skirt[np.arange(len(skirt))], hem] += share
        elif part.get("source") is not None:
            weights = full_weights(body, part["source"])
        elif name.startswith("Collar") or name in ("Sash_Band", "Sash_Knot"):
            # Sewn-on trim inherits the weight of the cloth it lies on: a belt weighted to the pelvis
            # while the tunic over the waist bends with the spine slides off the robe when he squats.
            weights = on_tunic(part["vertices"])
        elif name.startswith("Sash"):
            weights = rule_weights(name, part["vertices"])
        elif name.startswith("Shoe"):
            side = "Left" if name.endswith("L") else "Right"
            weights = weights_nearest(body, part["vertices"],
                                      (side + "Foot", side + "ToeBase"))
        elif name.startswith("ShinWrap"):
            side = "Left" if name.endswith("L") else "Right"
            weights = weights_nearest(body, part["vertices"], (side + "Leg", side + "Foot"))
        else:
            weights = weights_nearest(body, part["vertices"])
        # Nothing in a wardrobe may ride the skull: a collar vertex nearest to the chin would turn
        # with the head and peel the collar open.
        for bone in ("Head", "HeadTop_End"):
            weights[:, COLOURS[bone]] = 0.0
        # A vertex whose only influence was the skull is a collar point at the jaw: the neck owns it.
        dead = weights.sum(axis=1) < 1e-6
        if dead.any():
            weights[dead, COLOURS["Neck"]] = 1.0
        midline = part.get("midline")
        if midline is not None and midline.any():
            # The crotch seam is anchored to the pelvis: skinned to whichever thigh is nearer, it
            # follows that leg and the gusset tears open between the thighs as soon as the legs
            # spread, which is exactly the patch that shows at the bottom of a deep squat.
            weights[midline] = 0.0
            weights[midline, COLOURS["Hips"]] = 0.50
            weights[midline, COLOURS["LeftUpLeg"]] = 0.25
            weights[midline, COLOURS["RightUpLeg"]] = 0.25
        # Diffuse the hand-over across the mesh: MPFB's own weights step from Chest to Arm over a
        # couple of vertices, and a sleeve that steps with them creases at the shoulder.
        weights = smooth_weights(weights, part["faces"], iterations=2)
        part["joints"], part["weights"] = prune(weights)

    report = {"parts": {name: int(len(part["vertices"])) for name, part in parts.items()},
              "triangles": {name: int(len(part["faces"])) for name, part in parts.items()},
              "total_vertices": int(sum(len(p["vertices"]) for p in parts.values())),
              "total_triangles": int(sum(len(p["faces"]) for p in parts.values()))}
    payload = {}
    for name, part in parts.items():
        for key in ("vertices", "faces", "normals", "uv", "joints", "weights"):
            payload[f"{name}/{key}"] = part[key]
    np.savez_compressed(args.out, parts=np.array(list(parts), dtype=object), **payload)
    with open(args.report, "w") as handle:
        json.dump(report, handle, indent=1)
    print("GARMENT " + json.dumps(report))


if __name__ == "__main__":
    main()
