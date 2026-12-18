#!/usr/bin/env python3
"""Dynamic garment fit for the Phase 1 character rigs.

The body skinning is fixed; garments must stay outside it through the full
squat range.  Three local, budgeted changes fix poke-through:

  1. Conforming edge subdivision.  Long edges spanning flexion creases cut
     chords through the curved body surface; splitting the worst edges (both
     adjacent faces at once) keeps the fabric on the surface without cracks.
  2. Barycentric weight transfer.  Every near-body garment vertex takes the
     body's barycentric JOINTS_0/WEIGHTS_0 from the closest underlying body
     triangle, then one light Laplacian pass smooths interior garment vertices
     so the cloth deforms 1:1 with the skin it covers.
  3. Minimum radial clearance.  6.0 mm in acute flexion zones (hip/glute
     fold, underbust, shoulder straps, robe skirt/knee/sleeves), 4.0 mm
     elsewhere, plus seat the compression set against both the bind and the
     A-pose standing skin (with a small arm-influence band) so torso skin
     pulled by the arm bind correction stays inside the cloth.  Vertices
     already farther from the skin keep their drape, and the seated cloth is
     kept out of the full body (including arms hanging beside the torso).

Only the named garment primitive is rewritten; the rest of the appearance
file is left untouched.  Monk robe extras.parts vertex ranges are preserved.

Usage:
  python3 scripts/character/mpfb/dynamic_garment_fix.py --mode compression \
      --body app/src/main/assets/characters/humanoid_female_athletic.glb \
      --appearance app/src/main/assets/characters/appearance_female_athletic.glb \
      --garment Apparel_CompressionSet --apply
  python3 scripts/character/mpfb/dynamic_garment_fix.py --mode robe \
      --body app/src/main/assets/characters/humanoid_monk.glb \
      --appearance app/src/main/assets/characters/appearance_monk.glb \
      --garment Apparel_ShaolinRobe --apply
"""
from __future__ import annotations

import argparse
import json
import struct
import sys
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
QA = HERE.parent / "qa"
if str(QA) not in sys.path:
    sys.path.insert(0, str(QA))
import measure_garment as mg  # noqa: E402

COMPRESSION_BONES = {
    "Hips", "Spine", "Chest", "Neck",
    "LeftShoulder", "RightShoulder",
    "LeftScapula", "RightScapula",
    "LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg",
    "LeftFoot", "RightFoot", "LeftToeBase", "RightToeBase",
}
ROBE_LEGAL = COMPRESSION_BONES | {
    "LeftArm", "RightArm", "LeftForeArm", "RightForeArm",
    "Sash_L1", "Sash_L2", "Sash_L3", "Sash_R1", "Sash_R2", "Sash_R3",
    "Hem_F1", "Hem_F2", "Hem_B1", "Hem_B2",
}
CLOTH_BONES = {
    "Sash_L1", "Sash_L2", "Sash_L3", "Sash_R1", "Sash_R2", "Sash_R3",
    "Hem_F1", "Hem_F2", "Hem_B1", "Hem_B2",
}

ACUTE_CLEARANCE = 0.0060   # 6.0 mm in flexion creases (spec 4.5-6.0)
BASE_CLEARANCE = 0.0040    # 4.0 mm elsewhere (spec >= 3.5)
MAX_REACH = 0.060
SMOOTH_LAMBDA = 0.15
SPLIT_ROUNDS = 3
HOLE_REACH = 0.060


# ----------------------------------------------------------------------------
# Geometry helpers
# ----------------------------------------------------------------------------

def closest_paired(p: np.ndarray, a: np.ndarray, b: np.ndarray, c: np.ndarray) -> np.ndarray:
    """Closest point on matched triangles (P,3) for points P (Ericson, vectorized)."""
    ab = b - a
    ac = c - a
    ap = p - a
    d1 = np.einsum("ij,ij->i", ap, ab)
    d2 = np.einsum("ij,ij->i", ap, ac)
    bp = p - b
    d3 = np.einsum("ij,ij->i", bp, ab)
    d4 = np.einsum("ij,ij->i", bp, ac)
    cp = p - c
    d5 = np.einsum("ij,ij->i", cp, ab)
    d6 = np.einsum("ij,ij->i", cp, ac)
    va = d3 * d6 - d5 * d4
    vb = d5 * d2 - d1 * d6
    vc = d1 * d4 - d3 * d2
    den = va + vb + vc
    den = np.where(np.abs(den) < 1e-14, 1e-14, den)
    v = np.clip(vb / den, 0.0, 1.0)
    w = np.clip(vc / den, 0.0, 1.0)
    over = v + w > 1.0
    s = np.where(over, v + w, 1.0)
    s = np.where(np.abs(s) < 1e-14, 1.0, s)
    v = np.where(over, v / s, v)
    w = np.where(over, w / s, w)
    out = a + v[:, None] * ab + w[:, None] * ac
    # Edge regions, in Ericson order.
    out = np.where((d1 <= 0.0)[:, None], a, out)
    out = np.where(((d3 >= 0.0) & (d4 <= d3))[:, None], b, out)
    out = np.where(((d6 >= 0.0) & (d5 <= d6))[:, None], c, out)
    return out


def barycentric_paired(p: np.ndarray, a: np.ndarray, b: np.ndarray, c: np.ndarray) -> np.ndarray:
    v0 = b - a
    v1 = c - a
    v2 = p - a
    d00 = np.einsum("ij,ij->i", v0, v0)
    d01 = np.einsum("ij,ij->i", v0, v1)
    d11 = np.einsum("ij,ij->i", v1, v1)
    d20 = np.einsum("ij,ij->i", v2, v0)
    d21 = np.einsum("ij,ij->i", v2, v1)
    den = d00 * d11 - d01 * d01
    den = np.where(np.abs(den) < 1e-18, 1e-18, den)
    v = (d11 * d20 - d01 * d21) / den
    w = (d00 * d21 - d01 * d20) / den
    u = 1.0 - v - w
    bary = np.stack([u, v, w], axis=1)
    bary = np.clip(bary, 0.0, 1.0)
    s = bary.sum(axis=1, keepdims=True)
    return bary / np.where(s < 1e-12, 1.0, s)


def normalize_rows(x: np.ndarray) -> np.ndarray:
    n = np.linalg.norm(x, axis=1, keepdims=True)
    return x / np.where(n < 1e-12, 1.0, n)


def dense_weights(joints: np.ndarray, weights: np.ndarray, n_joints: int) -> np.ndarray:
    dense = np.zeros((len(joints), n_joints), dtype=np.float64)
    rows = np.arange(len(joints))[:, None]
    np.add.at(dense, (rows, joints.astype(int)), weights.astype(np.float64))
    return dense


def top_four(dense: np.ndarray, legal_mask: np.ndarray, fallback_slot: int) -> tuple[np.ndarray, np.ndarray]:
    masked = np.where(legal_mask[None, :], dense, 0.0)
    order = np.argsort(-masked, axis=1, kind="stable")[:, :4]
    picked = np.take_along_axis(masked, order, axis=1)
    total = picked.sum(axis=1, keepdims=True)
    zero = total[:, 0] <= 1e-9
    if zero.any():
        order[zero] = fallback_slot
        picked[zero] = 0.0
        picked[zero, 0] = 1.0
        total = picked.sum(axis=1, keepdims=True)
    picked = picked / total
    joints = order.astype(np.uint16)
    return joints, picked


def read_index_accessor(doc, blob, prim) -> np.ndarray:
    arr = mg.accessor(doc, blob, prim["indices"])
    return np.asarray(arr, dtype=np.int64).reshape(-1, 3)


def read_prim_arrays(doc, blob, prim, names: list[str]):
    def attr(name):
        if name not in prim["attributes"]:
            return None
        acc = doc["accessors"][prim["attributes"][name]]
        arr = np.asarray(mg.accessor(doc, blob, prim["attributes"][name]))
        if acc.get("normalized"):
            comp = acc["componentType"]
            scale = {5121: 255.0, 5123: 65535.0}.get(comp, 1.0)
            arr = arr.astype(np.float64) / scale
        return arr

    pos = attr("POSITION").astype(np.float64)
    nrm = normalize_rows(attr("NORMAL").astype(np.float64))
    uv = attr("TEXCOORD_0")
    tan = attr("TANGENT")
    color = attr("COLOR_0")
    joints = attr("JOINTS_0").astype(np.int64)
    weights = attr("WEIGHTS_0").astype(np.float64)
    wsum = weights.sum(axis=1, keepdims=True)
    weights = weights / np.where(wsum < 1e-9, 1.0, wsum)
    faces = read_index_accessor(doc, blob, prim)
    targets = []
    for tgt in prim.get("targets", []):
        targets.append(np.asarray(mg.accessor(doc, blob, tgt["POSITION"]), dtype=np.float64))
    dense = dense_weights(joints, weights, len(names))
    return {
        "pos": pos, "nrm": nrm, "uv": uv, "tan": tan, "color": color,
        "joints": joints, "weights": weights, "dense": dense,
        "faces": faces, "targets": targets,
    }


# ----------------------------------------------------------------------------
# Body surface
# ----------------------------------------------------------------------------
def node_world_positions(doc: dict) -> dict[str, np.ndarray]:
    nodes = doc["nodes"]
    parents = {}
    for i, node in enumerate(nodes):
        for c in node.get("children", []):
            parents[c] = i

    def local_matrix(n):
        if "matrix" in n:
            return np.array(n["matrix"], dtype=np.float64).reshape(4, 4).T
        t = np.array(n.get("translation", [0, 0, 0]), dtype=np.float64)
        x, y, z, w = n.get("rotation", [0, 0, 0, 1])
        s = np.array(n.get("scale", [1, 1, 1]), dtype=np.float64)
        r = np.array([
            [1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
            [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
            [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)],
        ])
        m = np.eye(4)
        m[:3, :3] = r * s
        m[:3, 3] = t
        return m

    cache: dict[int, np.ndarray] = {}

    def world(i):
        if i not in cache:
            p = parents.get(i)
            m = local_matrix(nodes[i])
            cache[i] = (world(p) @ m) if p is not None else m
        return cache[i]

    out = {}
    for i, n in enumerate(nodes):
        if "name" in n:
            out[n["name"]] = world(i)[:3, 3].copy()
    return out


class BodySurface:
    """Filtered body triangle surface with barycentric weight queries.

    ``pose_arm_deg`` builds the surface at the A-pose arm bind correction
    (the standing preview stance) so a garment that cannot bind the arm can
    be checked against the skin it must still cover there.
    """

    def __init__(self, body_doc, body_blob, names: list[str], allowed: set[str],
                 pose_arm_deg: float = 0.0):
        body = read_prim_arrays(body_doc, body_blob, body_doc["meshes"][0]["primitives"][0], names)
        self.names = names
        self.pose_arm_deg = pose_arm_deg
        world = node_world_positions(body_doc)
        self.arm_slots = {}
        self.arm_pivots = {}
        for side, prefix in (("L", "Left"), ("R", "Right")):
            self.arm_slots[side] = [
                i for i, n in enumerate(names)
                if n.startswith((prefix + "Arm", prefix + "ForeArm", prefix + "Hand"))
            ]
            self.arm_pivots[side] = world[prefix + "Arm"]
        self.arm_sign = {"L": 1.0, "R": -1.0}
        pos = body["pos"].copy()
        nrm = body["nrm"].copy()
        if abs(pose_arm_deg) > 1e-4:
            for side in ("L", "R"):
                slots = self.arm_slots[side]
                if not slots:
                    continue
                w = body["dense"][:, slots].sum(axis=1)
                if not (w > 0).any():
                    continue
                theta = self.arm_sign[side] * np.radians(pose_arm_deg)
                c, s = np.cos(theta), np.sin(theta)
                rot = np.array([[c, -s, 0.0], [s, c, 0.0], [0.0, 0.0, 1.0]])
                v = pos - self.arm_pivots[side]
                pos += w[:, None] * (v @ rot.T - v)
                nrm += w[:, None] * (body["nrm"] @ rot.T - body["nrm"])
            nrm = normalize_rows(nrm)
        self.pos = pos
        self.nrm = nrm
        self.joints = body["joints"]
        self.weights = body["weights"]
        self.dense = body["dense"]
        faces = body["faces"]
        # Keep triangles whose averaged weights are dominated by an allowed bone.
        tri_joints = self.joints[faces]            # (T,3,4)
        tri_weights = self.weights[faces]          # (T,3,4)
        dense_t = np.zeros((len(faces), len(names)), dtype=np.float64)
        for k in range(3):
            rows = np.arange(len(faces))[:, None]
            np.add.at(dense_t, (rows, tri_joints[:, k, :]), tri_weights[:, k, :] / 3.0)
        dominant = np.argmax(dense_t, axis=1)
        allowed_mask = np.array([n in allowed for n in names])
        keep = allowed_mask[dominant]
        self.faces = faces[keep]
        self.allowed_mask = allowed_mask
        # Outward triangle normals (body winding runs against vertex normals).
        a, b, c = self.pos[self.faces[:, 0]], self.pos[self.faces[:, 1]], self.pos[self.faces[:, 2]]
        fn = np.cross(b - a, c - a)
        vn = self.nrm[self.faces[:, 0]] + self.nrm[self.faces[:, 1]] + self.nrm[self.faces[:, 2]]
        flip = np.einsum("ij,ij->i", fn, vn) < 0.0
        fn = np.where(flip[:, None], -fn, fn)
        self.outward = normalize_rows(fn)
        self.grid = mg.Surface(self.pos, self.faces)

    def project(self, points: np.ndarray):
        points = np.asarray(points, dtype=np.float64)
        if len(points) == 0:
            return (points[:0], np.zeros((0, 3)), np.zeros(0, int),
                    np.zeros(0), np.zeros(0))
        _raw_signed, nearest = self.grid.signed(points)
        tri = self.pos[self.faces[nearest]]  # (P,3,3)
        closest = closest_paired(points, tri[:, 0], tri[:, 1], tri[:, 2])
        delta = points - closest
        dist = np.linalg.norm(delta, axis=1)
        side = np.einsum("ij,ij->i", delta, self.outward[nearest])
        signed = np.where(side < 0.0, -dist, dist)
        bary = barycentric_paired(closest, tri[:, 0], tri[:, 1], tri[:, 2])
        return closest, bary, nearest, signed, dist

    def normals_at(self, nearest: np.ndarray, bary: np.ndarray) -> np.ndarray:
        vn = self.nrm[self.faces[nearest]]  # (P,3,3)
        return normalize_rows(np.einsum("pk,pkj->pj", bary, vn))

    def dense_weights_at(self, nearest: np.ndarray, bary: np.ndarray) -> np.ndarray:
        tri_joints = self.joints[self.faces[nearest]]   # (P,3,4)
        tri_weights = self.weights[self.faces[nearest]]  # (P,3,4)
        out = np.zeros((len(nearest), len(self.names)), dtype=np.float64)
        rows = np.arange(len(nearest))[:, None]
        for k in range(3):
            w = bary[:, k:k + 1] * tri_weights[:, k, :]
            np.add.at(out, (rows, tri_joints[:, k, :]), w)
        return out

    def dominant_names(self, dense: np.ndarray) -> list[str]:
        idx = np.argmax(dense, axis=1)
        return [self.names[i] for i in idx]


# ----------------------------------------------------------------------------
# Clearance zones
# ----------------------------------------------------------------------------

def target_clearance(dom_names: list[str], closest: np.ndarray, mode: str) -> np.ndarray:
    y = closest[:, 1]
    out = np.full(len(dom_names), BASE_CLEARANCE)
    for i, name in enumerate(dom_names):
        if mode == "compression":
            acute = False
            if name in {"Hips", "LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg"} and y[i] >= 0.68:
                acute = True                                   # hip/glute fold
            elif name in {"Chest", "Spine"} and 1.10 <= y[i] <= 1.40:
                acute = True                                   # underbust / strap
            elif name in {"LeftShoulder", "RightShoulder", "LeftScapula", "RightScapula"}:
                acute = True                                   # shoulder straps
            if acute:
                out[i] = ACUTE_CLEARANCE
        else:
            acute = False
            if y[i] <= 1.06:
                acute = True                                   # hip/knee/robe skirt
            elif 1.10 <= y[i] <= 1.40:
                acute = True                                   # underbust
            elif name in {"LeftArm", "RightArm", "LeftForeArm", "RightForeArm",
                          "LeftShoulder", "RightShoulder", "LeftScapula", "RightScapula"}:
                acute = True                                   # sleeves / straps
            if acute:
                out[i] = ACUTE_CLEARANCE
    return out


def _seat_against(surface: BodySurface, pts: np.ndarray, mode: str,
                  arm_margin: bool = False, fixed_target: float | None = None) -> int:
    """One push-out pass against a body surface; returns how many points moved."""
    closest, bary, nearest, signed, dist = surface.project(pts)
    dense = surface.dense_weights_at(nearest, bary)
    dom = surface.dominant_names(dense)
    if fixed_target is not None:
        target = np.full(len(pts), fixed_target)
    else:
        target = target_clearance(dom, closest, mode)
        if arm_margin:
            # Torso skin carrying arm weight is dragged by the arm chain in the
            # standing A-pose and again through the squat arm swing.  The garment
            # cannot bind the arm, so hold a band of extra standoff wherever the
            # covered skin has arm influence.
            arm_w = dense[:, [i for s in ("L", "R") for i in surface.arm_slots[s]]].sum(axis=1)
            target = target + 0.0060 * np.clip(arm_w / 0.08, 0.0, 1.0)
    nrm = surface.normals_at(nearest, bary)
    take = (dist <= MAX_REACH) & (signed < target)
    if not take.any():
        return 0
    idx = np.flatnonzero(take)
    before = pts[idx].copy()
    pts[idx] = closest[idx] + nrm[idx] * target[idx, None]
    for attempt in range(6):
        c2, b2, n2i, s2, _d = surface.project(pts[idx])
        want = target[idx] - 0.0003
        # A point can be near two lobes (crease); require clearance on the
        # lobe it actually projects to, growing a little each retry.
        bad = s2 < (want - 0.0005 * min(attempt, 6))
        if not bad.any():
            break
        bad_idx = idx[bad]
        n2 = surface.normals_at(n2i[bad], b2[bad])
        margin = 0.0005 * min(attempt, 6)
        pts[bad_idx] = c2[bad] + n2 * (target[bad_idx, None] + margin)
    # Trapped points (crotch seam, armpit) may sit between two lobes where the
    # nearest normal points into the other lobe.  Try a blended local normal
    # and then the cardinal directions from the closest body point.
    c2, _b2, _n2, s2, _d = surface.project(pts[idx])
    stuck = s2 < (target[idx] - 0.0008)
    if stuck.any():
        axes = np.array([
            [0, -1, 0], [0, 1, 0], [0, 0, 1], [0, 0, -1], [1, 0, 0], [-1, 0, 0],
        ], dtype=np.float64)
        for local in np.flatnonzero(stuck):
            i = idx[local]
            p = pts[i]
            d2 = np.einsum("ij,ij->i", surface.pos - p, surface.pos - p)
            near_v = d2 < 0.03 ** 2
            blend = np.zeros(3)
            if near_v.any():
                w = 1.0 / (d2[near_v] + 1e-8)
                blend = (w[:, None] * surface.nrm[near_v]).sum(axis=0)
            dirs = []
            if np.linalg.norm(blend) > 1e-9:
                blend = blend / np.linalg.norm(blend)
                dirs.append(blend)
                dirs.extend(axes[np.argsort(-(axes @ blend))])
            else:
                dirs.extend(axes)
            best_q = p
            best_s = s2[local]
            found = False
            for d in dirs:
                for step in range(1, 13):
                    cand = p + d * (step * 0.0005)
                    _cc, _bb, _nn, ss, _dd = surface.project(cand[None, :])
                    if ss[0] >= target[i] - 0.0008:
                        pts[i] = cand
                        found = True
                        break
                    if ss[0] > best_s + 0.0002:
                        best_s = ss[0]
                        best_q = cand
                if found:
                    break
            if not found and best_s > s2[local] + 0.0002:
                pts[i] = best_q
    return int((np.linalg.norm(pts[idx] - before, axis=1) > 0.0001).sum())


def seat_points(surface: BodySurface, points: np.ndarray, mode: str,
                push_only: bool = True, verbose: bool = False,
                stand_surface: BodySurface | None = None,
                full_surface: BodySurface | None = None):
    """Push points out to the zone clearance against bind and standing skin.

    A compression garment cannot bind the arm, so the chest skin it covers is
    pulled up by the arm bind correction in the A-pose standing preview and by
    the squat arm swing.  Seat the cloth outside both the bind and standing
    body surfaces, plus a small arm-influence band, and keep it out of the
    full body (including the arms that hang beside the torso in bind).
    """
    pts = np.asarray(points, dtype=np.float64).copy()
    arm_margin = mode == "compression"
    for cycle in range(4):
        moved = _seat_against(surface, pts, mode, arm_margin=arm_margin)
        if stand_surface is not None:
            moved += _seat_against(stand_surface, pts, mode, arm_margin=arm_margin)
        if full_surface is not None:
            moved += _seat_against(full_surface, pts, mode, fixed_target=0.0012)
        if moved == 0:
            break
    if verbose:
        _c, _b, _n, s3, d3 = surface.project(pts)
        near = d3 <= MAX_REACH
        msg = f"    seated, min bind signed {s3[near].min()*1000:.2f} mm"
        if stand_surface is not None:
            _c, _b, _n, s4, d4 = stand_surface.project(pts)
            near4 = d4 <= MAX_REACH
            msg += f", min standing signed {s4[near4].min()*1000:.2f} mm"
        print(msg)
    return pts, None, None


# ----------------------------------------------------------------------------
# Subdivision
# ----------------------------------------------------------------------------

def edge_keys(faces: np.ndarray) -> np.ndarray:
    """(T,3) sorted vertex pairs for edges (a,b),(b,c),(c,a)."""
    a = faces
    b = np.roll(faces, -1, axis=1)
    return np.stack([np.minimum(a, b), np.maximum(a, b)], axis=2)


def apply_edge_splits(arrays: dict, faces: np.ndarray, split_edges: dict[tuple[int, int], int],
                      part_of: np.ndarray | None):
    """Conforming midpoint split for every selected edge (both adjacent faces)."""
    new_pos = arrays["pos"]
    new_nrm = arrays["nrm"]
    new_uv = arrays["uv"]
    new_tan = arrays["tan"]
    new_color = arrays["color"]
    new_dense = arrays["dense"]
    new_targets = arrays["targets"]
    new_parts = list(part_of) if part_of is not None else None

    # Create midpoint vertices in deterministic edge order.
    mid_ids = {}
    for (u, v), mid in split_edges.items():
        mid_ids[(u, v)] = mid
    add_pos = np.zeros((len(split_edges), 3))
    add_nrm = np.zeros((len(split_edges), 3))
    add_uv = np.zeros((len(split_edges), 2)) if new_uv is not None else None
    add_tan = np.zeros((len(split_edges), 4)) if new_tan is not None else None
    add_color = None
    if new_color is not None:
        add_color = np.zeros((len(split_edges), new_color.shape[1]))
    add_dense = np.zeros((len(split_edges), len(arrays["dense"][0])))
    add_targets = [np.zeros((len(split_edges), 3)) for _ in new_targets]
    for k, ((u, v), mid) in enumerate(sorted(split_edges.items(), key=lambda kv: kv[1])):
        add_pos[k] = 0.5 * (new_pos[u] + new_pos[v])
        add_nrm[k] = new_nrm[u] + new_nrm[v]
        if add_uv is not None:
            add_uv[k] = 0.5 * (new_uv[u] + new_uv[v])
        if add_tan is not None:
            add_tan[k] = 0.5 * (new_tan[u] + new_tan[v])
        if add_color is not None:
            add_color[k] = 0.5 * (new_color[u] + new_color[v])
        add_dense[k] = 0.5 * (new_dense[u] + new_dense[v])
        for t in range(len(new_targets)):
            add_targets[t][k] = 0.5 * (new_targets[t][u] + new_targets[t][v])
        if new_parts is not None:
            new_parts.append(int(new_parts[u]))
    new_pos = np.vstack([new_pos, add_pos])
    new_nrm = normalize_rows(np.vstack([new_nrm, normalize_rows(add_nrm)]))
    if new_uv is not None:
        new_uv = np.vstack([new_uv, add_uv])
    if new_tan is not None:
        new_tan = np.vstack([new_tan, add_tan])
    if new_color is not None:
        new_color = np.vstack([new_color, add_color])
    new_dense = np.vstack([new_dense, add_dense])
    new_targets = [np.vstack([t, a]) for t, a in zip(new_targets, add_targets)]

    out = []
    for tri in faces:
        a, b, c = int(tri[0]), int(tri[1]), int(tri[2])
        m0 = mid_ids.get((min(a, b), max(a, b)))
        m1 = mid_ids.get((min(b, c), max(b, c)))
        m2 = mid_ids.get((min(c, a), max(c, a)))
        k = (m0 is not None) + (m1 is not None) + (m2 is not None)
        if k == 0:
            out.append((a, b, c))
        elif k == 1:
            if m0 is not None:
                out += [(a, m0, c), (m0, b, c)]
            elif m1 is not None:
                out += [(b, m1, a), (m1, c, a)]
            else:
                out += [(c, m2, b), (m2, a, b)]
        elif k == 2:
            if m0 is not None and m1 is not None:
                out += [(a, m0, m1), (m0, b, m1), (a, m1, c)]
            elif m1 is not None and m2 is not None:
                out += [(b, m1, m2), (m1, c, m2), (b, m2, a)]
            else:  # m0 and m2
                out += [(a, m0, m2), (m0, b, m2), (b, c, m2)]
        else:
            out += [(a, m0, m2), (m0, b, m1), (m2, m1, c), (m0, m1, m2)]
    new_arrays = {
        "pos": new_pos, "nrm": new_nrm, "uv": new_uv, "tan": new_tan,
        "color": new_color, "dense": new_dense, "targets": new_targets,
        "faces": np.array(out, dtype=np.int64),
    }
    if new_parts is not None:
        new_parts = np.asarray(new_parts, dtype=np.int64)
    return new_arrays, new_parts


def subdivide(surface: BodySurface, arrays: dict, mode: str, face_budget: int,
              part_of: np.ndarray | None, verbose: bool = True,
              stand_surface: BodySurface | None = None,
              full_surface: BodySurface | None = None):
    faces = arrays["faces"]
    for rnd in range(1, SPLIT_ROUNDS + 1):
        headroom = face_budget - len(faces)
        if headroom < 2:
            if verbose:
                print(f"  round {rnd}: budget exhausted ({len(faces)}/{face_budget} tris)")
            break
        # Per-edge adjacency.
        ekeys = edge_keys(faces)  # (T,3,2)
        adj: dict[tuple[int, int], list[int]] = {}
        for fi in range(len(faces)):
            for e in ekeys[fi]:
                key = (int(e[0]), int(e[1]))
                adj.setdefault(key, []).append(fi)
        keys = list(adj.keys())
        if not keys:
            break
        U = np.array([k[0] for k in keys], dtype=np.int64)
        V = np.array([k[1] for k in keys], dtype=np.int64)
        pos = arrays["pos"]
        length = np.linalg.norm(pos[U] - pos[V], axis=1)
        mids = 0.5 * (pos[U] + pos[V])
        closest, bary, nearest, signed, dist = surface.project(mids)
        dense = surface.dense_weights_at(nearest, bary)
        dom = surface.dominant_names(dense)
        acute = np.array([t == ACUTE_CLEARANCE for t in target_clearance(dom, closest, mode)])
        near = dist <= MAX_REACH
        cutting = near & (signed < 0.0015)  # chord dives below skin
        # Weight gradient across the edge: high where an edge spans a joint crease
        # and LBS interpolation error (hence skin poke-through) is largest.
        vc, vb, vn, _vs, _vd = surface.project(pos)
        vdense = surface.dense_weights_at(vn, vb)
        legal_mask = np.array([
            n_ in (ROBE_LEGAL if mode == "robe" else COMPRESSION_BONES)
            for n_ in surface.names
        ])
        vdense = vdense * legal_mask[None, :]
        vsum = vdense.sum(axis=1, keepdims=True)
        vdense = vdense / np.where(vsum < 1e-9, 1.0, vsum)
        grad = np.abs(vdense[U] - vdense[V]).sum(axis=1)
        hip_glute = np.array([
            (d in {"Hips", "LeftUpLeg", "RightUpLeg"} and closest[i, 1] >= 0.68)
            for i, d in enumerate(dom)
        ])
        long_thresh = 0.022 if mode == "compression" else 0.045
        long_acute = acute & near & (length > long_thresh)
        crease = acute & near & (length > 0.014) & (grad > 0.12)
        candidates = cutting | long_acute | crease
        if not candidates.any():
            if verbose:
                print(f"  round {rnd}: no candidate edges")
            break
        # Budgeted greedy selection: cutting chords first, then long/high-gradient
        # crease edges (hip/glute crease preferred when budget is tight).
        order_idx = np.flatnonzero(candidates)
        zone_boost = np.where(hip_glute[order_idx], 1.5, 1.0)
        score = length[order_idx] * (0.005 + grad[order_idx]) * zone_boost
        priority = np.where(cutting[order_idx], 1e6 + length[order_idx], score)
        order_idx = order_idx[np.argsort(-priority)]
        selected: dict[tuple[int, int], int] = {}
        cost = 0
        next_id = len(pos)
        for ei in order_idx:
            n_adj = len(adj[keys[ei]])
            if cost + n_adj > headroom:
                continue
            selected[keys[ei]] = next_id
            next_id += 1
            cost += n_adj
        if not selected:
            if verbose:
                print(f"  round {rnd}: no edge fits headroom {headroom}")
            break
        if verbose:
            cutting_keys = {k for k in selected if cutting[keys.index(k)]}
            n_cut = len(cutting_keys)
            print(f"  round {rnd}: split {len(selected)} edges "
                  f"(cutting={n_cut}) -> +{cost} tris, {len(faces)+cost}/{face_budget}")
        arrays, part_of = apply_edge_splits(arrays, faces, selected, part_of)
        # Seat the new vertices (push-only preserves drape).
        n_old = len(pos)
        arrays["pos"][n_old:], _, _ = seat_points(
            surface, arrays["pos"][n_old:], mode, push_only=True,
            stand_surface=stand_surface, full_surface=full_surface)
        faces = arrays["faces"]
    return arrays, part_of


# ----------------------------------------------------------------------------
# Weight transfer + smoothing
# ----------------------------------------------------------------------------

def transfer_weights(surface: BodySurface, arrays: dict, names: list[str], mode: str,
                     faces: np.ndarray, part_of: np.ndarray | None):
    n = len(arrays["pos"])
    pos = arrays["pos"]
    closest, bary, nearest, signed, dist = surface.project(pos)
    near = dist <= MAX_REACH
    body_dense = surface.dense_weights_at(nearest, bary)
    old_dense = arrays["dense"]
    legal = np.array([n_ in (ROBE_LEGAL if mode == "robe" else COMPRESSION_BONES) for n_ in names])
    cloth_mask = np.array([n_ in CLOTH_BONES for n_ in names])
    cloth_w = old_dense[:, cloth_mask].sum(axis=1) if mode == "robe" else np.zeros(n)
    keep = np.clip(cloth_w, 0.0, 1.0)
    final = old_dense.copy()
    take = near
    if mode == "robe":
        blended = old_dense * keep[:, None] + body_dense * (1.0 - keep[:, None])
        final[take] = blended[take]
    else:
        final[take] = body_dense[take]
    # Light Laplacian smoothing over interior garment vertices.
    edges = np.vstack([faces[:, [0, 1]], faces[:, [1, 2]], faces[:, [2, 0]]])
    edges = np.sort(edges, axis=1)
    edges = np.unique(edges, axis=0)
    deg = np.zeros(n, dtype=np.float64)
    np.add.at(deg, edges[:, 0], 1.0)
    np.add.at(deg, edges[:, 1], 1.0)
    nbr_sum = np.zeros_like(final)
    np.add.at(nbr_sum, edges[:, 0], final[edges[:, 1]])
    np.add.at(nbr_sum, edges[:, 1], final[edges[:, 0]])
    interior = deg > 0
    if mode == "robe":
        interior &= cloth_w <= 0.01
    avg = np.zeros_like(final)
    avg[interior] = nbr_sum[interior] / deg[interior, None]
    smoothed = final.copy()
    smoothed[interior] = (1.0 - SMOOTH_LAMBDA) * final[interior] + SMOOTH_LAMBDA * avg[interior]
    fallback = names.index("Hips")
    joints, weights = top_four(smoothed, legal, fallback)
    changed = int((np.abs(old_dense - smoothed).sum(axis=1) > 1e-4).sum())
    return joints, weights, near, int(interior.sum()), changed


# ----------------------------------------------------------------------------
# GLB writing
# ----------------------------------------------------------------------------

def glb_components(acc: dict) -> int:
    return {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4}[acc["type"]]


def append_accessor(doc: dict, bin_bytes: bytearray, array: np.ndarray, *,
                    component_type: int, type_: str, normalized: bool = False,
                    with_minmax: bool = False) -> int:
    array = np.ascontiguousarray(array)
    while len(bin_bytes) % 4:
        bin_bytes.append(0)
    offset = len(bin_bytes)
    raw = array.tobytes()
    bin_bytes.extend(raw)
    bv = len(doc["bufferViews"])
    doc["bufferViews"].append({
        "buffer": 0, "byteOffset": offset, "byteLength": len(raw),
    })
    acc = {"bufferView": bv, "componentType": component_type, "count": int(array.shape[0]),
           "type": type_}
    if normalized:
        acc["normalized"] = True
    if with_minmax:
        acc["min"] = [float(np.min(array[:, i])) for i in range(array.shape[1])]
        acc["max"] = [float(np.max(array[:, i])) for i in range(array.shape[1])]
    idx = len(doc["accessors"])
    doc["accessors"].append(acc)
    return idx


def encode_component(arr: np.ndarray, component_type: int, normalized: bool) -> np.ndarray:
    dtype = {5126: np.float32, 5123: np.uint16, 5121: np.uint8, 5125: np.uint32}[component_type]
    if normalized and component_type in (5121, 5123):
        scale = 255.0 if component_type == 5121 else 65535.0
        return np.clip(np.rint(arr * scale), 0, scale).astype(dtype)
    if component_type == 5126:
        return arr.astype(dtype)
    return np.rint(arr).astype(dtype)


def assert_image_views_disjoint(doc: dict, bin_bytes: bytes | bytearray | None = None) -> None:
    """An image whose buffer no longer holds a PNG must not alias an accessor
    view (the d6a53c87 compaction pointed the iris image at the IBM view)."""
    accessor_views = {a.get("bufferView") for a in doc.get("accessors", []) if "bufferView" in a}
    for image in doc.get("images", []):
        view = image.get("bufferView")
        if view is None:
            continue
        png_ok = False
        if bin_bytes is not None:
            bv = doc["bufferViews"][view]
            off = bv.get("byteOffset", 0)
            png_ok = bytes(bin_bytes[off:off + 8]) == b"\x89PNG\r\n\x1a\n"
        if view in accessor_views and not png_ok:
            raise SystemExit(f"image bufferView {view} is shared with an accessor and is not a PNG")


def write_glb(path: Path, doc: dict, bin_bytes: bytearray) -> None:
    assert_image_views_disjoint(doc, bin_bytes)
    while len(bin_bytes) % 4:
        bin_bytes.append(0)
    doc["buffers"][0]["byteLength"] = len(bin_bytes)
    doc.pop("byteLength", None)
    json_bytes = json.dumps(doc, separators=(",", ":")).encode("utf-8")
    while len(json_bytes) % 4:
        json_bytes += b" "
    total = 12 + 8 + len(json_bytes) + 8 + len(bin_bytes)
    out = bytearray()
    out += struct.pack("<III", 0x46546C67, 2, total)
    out += struct.pack("<II", len(json_bytes), 0x4E4F534A)
    out += json_bytes
    out += struct.pack("<II", len(bin_bytes), 0x004E4942)
    out += bin_bytes
    path.write_bytes(out)


def update_appearance(appearance_path: Path, body_path: Path, garment_name: str,
                      mode: str, face_budget: int, apply: bool) -> None:
    doc_a, blob_a = mg.read_glb(str(appearance_path))
    doc_b, blob_b = mg.read_glb(str(body_path))
    names = [doc_b["nodes"][k].get("name") for k in doc_b["skins"][0]["joints"]]
    allowed = COMPRESSION_BONES if mode == "compression" else (ROBE_LEGAL - CLOTH_BONES)
    surface = BodySurface(doc_b, blob_b, names, allowed)
    stand_surface = None
    full_surface = None
    if mode == "compression":
        # StandingPreviewPose puts the arms in A-pose; the arm bind correction
        # pulls arm-weighted chest skin out from under a torso-bound garment.
        stand_surface = BodySurface(doc_b, blob_b, names, allowed, pose_arm_deg=41.1247)
        # Full body (including arms/hands that hang beside the torso in bind)
        # keeps the seated cloth from entering another body lobe.
        full_surface = BodySurface(doc_b, blob_b, names, set(names))

    mesh = next(m for m in doc_a["meshes"] if m.get("name") == garment_name)
    prim = mesh["primitives"][0]
    arrays = read_prim_arrays(doc_a, blob_a, prim, names)
    faces0 = arrays["faces"]
    n0, f0 = len(arrays["pos"]), len(faces0)
    print(f"== {garment_name} ({mode})")
    print(f"  input: {n0} verts, {f0} tris, budget {face_budget}")

    # 1. Minimum radial clearance in the bind pose (and standing A-pose).
    arrays["pos"], _, _ = seat_points(surface, arrays["pos"], mode, push_only=True,
                                      verbose=True, stand_surface=stand_surface,
                                      full_surface=full_surface)

    # 2. Conforming local edge subdivision in flexion creases / chord cuts.
    part_of = None
    if "extras" in mesh and "parts" in mesh["extras"]:
        part_of = np.full(n0, -1, dtype=np.int64)
        for pid, (_pname, (s, c)) in enumerate(mesh["extras"]["parts"].items()):
            part_of[s:s + c] = pid
    arrays, part_of = subdivide(surface, arrays, mode, face_budget, part_of,
                                stand_surface=stand_surface, full_surface=full_surface)

    # 3. Re-seat after subdivision so new midpoints also meet clearance.
    arrays["pos"], _, _ = seat_points(surface, arrays["pos"], mode, push_only=True,
                                      verbose=True, stand_surface=stand_surface,
                                      full_surface=full_surface)

    # 4. Barycentric weight transfer + light smoothing on the final positions.
    joints, weights, near, n_interior, changed = transfer_weights(
        surface, arrays, names, mode, arrays["faces"], part_of)
    print(f"  weights: {int(near.sum())} near-body verts transferred, "
          f"{n_interior} interior smoothed, {changed} changed")

    # Report clearance after.
    closest, _b, _n_, signed, dist = surface.project(arrays["pos"])
    near_mask = dist <= MAX_REACH
    if near_mask.any():
        low = int((signed[near_mask] < BASE_CLEARANCE - 0.0005).sum())
        print(f"  clearance: min {signed[near_mask].min()*1000:.2f} mm, "
              f"p05 {np.percentile(signed[near_mask]*1000, 5):.2f} mm, "
              f"{low} near verts below {(BASE_CLEARANCE-0.0005)*1000:.1f} mm")
        if low:
            worst = np.argsort(signed[near_mask])[:5]
            nsi = np.flatnonzero(near_mask)[worst]
            for wi in nsi:
                print(f"    low vert {wi}: {signed[wi]*1000:.2f} mm at "
                      f"{np.round(arrays['pos'][wi], 3)}")
    if stand_surface is not None:
        _c, _b, _n, s_stand, d_stand = stand_surface.project(arrays["pos"])
        near_s = d_stand <= MAX_REACH
        if near_s.any():
            low_s = int((s_stand[near_s] < BASE_CLEARANCE - 0.0005).sum())
            print(f"  standing clearance: min {s_stand[near_s].min()*1000:.2f} mm, "
                  f"p05 {np.percentile(s_stand[near_s]*1000, 5):.2f} mm, "
                  f"{low_s} near verts below {BASE_CLEARANCE*1000:.1f} mm")

    # 5. Reorder robe vertices to keep extras.parts contiguous ranges.
    if part_of is not None:
        n_parts = len(mesh["extras"]["parts"])
        order = np.concatenate([np.flatnonzero(part_of == pid) for pid in range(n_parts)])
        inv = np.empty_like(order)
        inv[order] = np.arange(len(order))
        arrays["faces"] = inv[arrays["faces"]]
        arrays["pos"] = arrays["pos"][order]
        arrays["nrm"] = arrays["nrm"][order]
        if arrays["uv"] is not None:
            arrays["uv"] = arrays["uv"][order]
        if arrays["tan"] is not None:
            arrays["tan"] = arrays["tan"][order]
        if arrays["color"] is not None:
            arrays["color"] = arrays["color"][order]
        arrays["targets"] = [t[order] for t in arrays["targets"]]
        joints, weights = joints[order], weights[order]
        # Update ranges.
        new_parts = {}
        cursor = 0
        for pid, pname in enumerate(mesh["extras"]["parts"].keys()):
            cnt = int((part_of == pid).sum())
            new_parts[pname] = [cursor, cnt]
            cursor += cnt
        mesh["extras"]["parts"] = new_parts
        # Verify faces stay inside one part range.
        labels = np.full(len(order), -1)
        for pid, (_pn, (s, c)) in enumerate(new_parts.items()):
            labels[s:s + c] = pid
        cross = 0
        for tri in arrays["faces"]:
            if not (labels[tri[0]] == labels[tri[1]] == labels[tri[2]]):
                cross += 1
        if cross:
            raise RuntimeError(f"subdivision crossed part boundaries ({cross} faces)")

    new_faces = arrays["faces"]
    print(f"  output: {len(arrays['pos'])} verts, {len(new_faces)} tris "
          f"(+{len(new_faces)-f0})")

    if not apply:
        print("  dry run (pass --apply to write)")
        return

    # Append new buffer data and update the garment primitive.
    bin_bytes = bytearray(blob_a)
    attrs = prim["attributes"]

    def replace_attr(attr_name: str, array: np.ndarray, *, with_minmax=False):
        old_acc = doc_a["accessors"][attrs[attr_name]]
        ct, ty = old_acc["componentType"], old_acc["type"]
        norm = bool(old_acc.get("normalized", False))
        data = encode_component(array, ct, norm)
        attrs[attr_name] = append_accessor(doc_a, bin_bytes, data, component_type=ct,
                                           type_=ty, normalized=norm, with_minmax=with_minmax)

    replace_attr("POSITION", arrays["pos"], with_minmax=True)
    replace_attr("NORMAL", arrays["nrm"])
    if "TEXCOORD_0" in attrs:
        replace_attr("TEXCOORD_0", arrays["uv"])
    if "TANGENT" in attrs:
        replace_attr("TANGENT", arrays["tan"])
    if "COLOR_0" in attrs:
        replace_attr("COLOR_0", arrays["color"])
    old_j_acc = doc_a["accessors"][attrs["JOINTS_0"]]
    j_ct = old_j_acc["componentType"]
    prim["attributes"]["JOINTS_0"] = append_accessor(
        doc_a, bin_bytes, joints.astype({5121: np.uint8, 5123: np.uint16}[j_ct]),
        component_type=j_ct, type_="VEC4")
    old_w_acc = doc_a["accessors"][attrs["WEIGHTS_0"]]
    w_ct = old_w_acc["componentType"]
    w_norm = bool(old_w_acc.get("normalized", False))
    prim["attributes"]["WEIGHTS_0"] = append_accessor(
        doc_a, bin_bytes, encode_component(weights, w_ct, w_norm),
        component_type=w_ct, type_="VEC4", normalized=w_norm)
    if "targets" in prim:
        new_targets = []
        for tgt, delta in zip(prim["targets"], arrays["targets"]):
            acc = append_accessor(doc_a, bin_bytes, delta.astype(np.float32),
                                  component_type=5126, type_="VEC3", with_minmax=True)
            t = dict(tgt)
            t["POSITION"] = acc
            new_targets.append(t)
        prim["targets"] = new_targets
    idx_ct = 5123 if len(arrays["pos"]) <= 65535 else 5125
    idx_dtype = np.uint16 if idx_ct == 5123 else np.uint32
    prim["indices"] = append_accessor(
        doc_a, bin_bytes, new_faces.astype(idx_dtype).reshape(-1),
        component_type=idx_ct, type_="SCALAR")
    write_glb(appearance_path, doc_a, bin_bytes)
    # Read back and verify counts.
    check_doc, check_blob = mg.read_glb(str(appearance_path))
    cm = next(m for m in check_doc["meshes"] if m.get("name") == garment_name)
    cp = cm["primitives"][0]
    v_check = check_doc["accessors"][cp["attributes"]["POSITION"]]["count"]
    t_check = check_doc["accessors"][cp["indices"]]["count"] // 3
    assert v_check == len(arrays["pos"]) and t_check == len(new_faces)
    print(f"  wrote {appearance_path.name}: {v_check} verts, {t_check} tris")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--body", required=True, type=Path)
    ap.add_argument("--appearance", required=True, type=Path)
    ap.add_argument("--garment", required=True)
    ap.add_argument("--mode", required=True, choices=["compression", "robe"])
    ap.add_argument("--face-budget", type=int, default=None)
    ap.add_argument("--apply", action="store_true")
    args = ap.parse_args()
    doc_a, blob_a = mg.read_glb(str(args.appearance))
    doc_b, blob_b = mg.read_glb(str(args.body))
    if args.face_budget is None:
        if args.mode == "compression":
            args.face_budget = 3000
        else:
            body_doc, body_blob = mg.read_glb(str(args.body))
            body_mesh = next(m for m in body_doc["meshes"] if m.get("name") == "HumanoidBody")
            body_cost = body_doc["accessors"][body_mesh["primitives"][0]["indices"]]["count"] // 3
            other = 0
            for m in doc_a["meshes"]:
                if m.get("name") != args.garment:
                    other += doc_a["accessors"][m["primitives"][0]["indices"]]["count"] // 3
            args.face_budget = body_cost - other - 1
            print(f"robe face budget from body cost {body_cost} - other {other} - 1 = {args.face_budget}")
    update_appearance(args.appearance, args.body, args.garment, args.mode,
                      args.face_budget, args.apply)


if __name__ == "__main__":
    main()
