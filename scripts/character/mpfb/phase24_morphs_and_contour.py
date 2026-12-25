#!/usr/bin/env python3
"""Phase 2.4 asset pass: shoulder contour + corrective/active PSD morph targets.

Operates append-only on the shipped GLBs (same approach as add_twist_bones.py) so the
body meshes are never regenerated: new morph targets are appended accessors, changed
skin weights are new JOINTS_0/WEIGHTS_0 accessors, and the relaxed monk robe shoulder
cap is a new POSITION/NORMAL accessor. Existing vertex order, indices and base buffers
stay byte-identical for anything not explicitly touched.

Usage: python3 scripts/character/mpfb/phase24_morphs_and_contour.py [--check]
"""
from __future__ import annotations

import json
import math
import struct
import sys
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parents[3]
ASSETS = ROOT / "app/src/main/assets/characters"

sys.path.insert(0, str(Path(__file__).resolve().parent))
from seam_sync import (  # noqa: E402
    coincident_groups,
    normalize_top4_float32,
    sync_deltas as sync_seam_deltas,
    sync_primitive as sync_seam_primitive,
    welded_index,
)

NEW_TARGETS = [
    "arm_lowered",
    "joint_elbow_flex",
    "joint_knee_hip_flex",
    "muscle_biceps_triceps",
    "muscle_quads_calves_glutes",
    "muscle_abs_core",
]

PRESETS = {
    "humanoid_athletic": dict(
        body="humanoid_athletic.glb",
        appearance="appearance_athletic.glb",
        shoulder_x=0.186, upper=0.2911, lower=0.2426,
        mesh_arm_abduction=0.0),
    "humanoid_female_athletic": dict(
        body="humanoid_female_athletic.glb",
        appearance="appearance_female_athletic.glb",
        shoulder_x=0.165, upper=0.2749, lower=0.2264,
        mesh_arm_abduction=0.0),
    "humanoid_monk": dict(
        body="humanoid_monk.glb",
        appearance="appearance_monk.glb",
        shoulder_x=0.186, upper=0.3234, lower=0.2668,
        mesh_arm_abduction=41.1247),
}

SHOULDER_Y = 1.4351
PELVIS_Y = 0.95
KNEE_Y = 0.4972
ANKLE_Y = 0.1011
LEG_X = 0.0889


# ---------------------------------------------------------------- GLB plumbing

def read_glb(path: Path):
    raw = path.read_bytes()
    magic, version, length = struct.unpack("<III", raw[:12])
    assert magic == 0x46546C67 and version == 2
    off = 12
    chunks = []
    while off < length:
        clen, ctype = struct.unpack("<II", raw[off:off + 8])
        chunks.append((ctype, raw[off + 8:off + 8 + clen]))
        off += 8 + clen
    return json.loads(chunks[0][1].decode("utf-8")), chunks[1][1]


def write_glb(path: Path, doc: dict, blob: bytes):
    jb = json.dumps(doc, separators=(",", ":")).encode("utf-8")
    jb += b" " * ((4 - len(jb) % 4) % 4)
    bb = blob + b"\x00" * ((4 - len(blob) % 4) % 4)
    total = 12 + 8 + len(jb) + 8 + len(bb)
    with path.open("wb") as f:
        f.write(struct.pack("<III", 0x46546C67, 2, total))
        f.write(struct.pack("<II", len(jb), 0x4E4F534A))
        f.write(jb)
        f.write(struct.pack("<II", len(bb), 0x004E4942))
        f.write(bb)


class Glb:
    def __init__(self, path: Path):
        self.path = path
        self.doc, self.bin = read_glb(path)
        self.doc["buffers"][0]["byteLength"] = len(self.bin)

    def add_view(self, payload: bytes, stride: int | None = None, target: int | None = None) -> int:
        while len(self.bin) % 4:
            self.bin += b"\x00"
        off = len(self.bin)
        self.bin += payload
        view = {"buffer": 0, "byteOffset": off, "byteLength": len(payload)}
        if stride is not None:
            view["byteStride"] = stride
        if target is not None:
            view["target"] = target
        self.doc["bufferViews"].append(view)
        self.doc["buffers"][0]["byteLength"] = len(self.bin)
        self.bin += b"\x00" * ((4 - len(self.bin) % 4) % 4)
        self.doc["buffers"][0]["byteLength"] = len(self.bin)
        return len(self.doc["bufferViews"]) - 1

    def add_accessor(self, view: int, comp_type: int, count: int, atype: str,
                     minmax: np.ndarray | None = None, normalized: bool = False) -> int:
        acc = {"bufferView": view, "componentType": comp_type, "count": int(count), "type": atype}
        if minmax is not None:
            arr = np.asarray(minmax)
            acc["min"] = [float(v) for v in arr.min(axis=0)]
            acc["max"] = [float(v) for v in arr.max(axis=0)]
        if normalized:
            acc["normalized"] = True
        self.doc["accessors"].append(acc)
        return len(self.doc["accessors"]) - 1

    def read_accessor(self, idx: int) -> np.ndarray:
        a = self.doc["accessors"][idx]
        v = self.doc["bufferViews"][a["bufferView"]]
        n = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}[a["type"]]
        dt = {5126: "<f4", 5123: "<u2", 5125: "<u4", 5121: "<u1"}[a["componentType"]]
        start = v.get("byteOffset", 0) + a.get("byteOffset", 0)
        itemsize = np.dtype(dt).itemsize
        stride = v.get("byteStride", n * itemsize)
        raw = self.bin
        if stride == n * itemsize:
            arr = np.frombuffer(raw[start:start + a["count"] * stride], dtype=dt).reshape(a["count"], n).astype(np.float64)
        else:
            arr = np.zeros((a["count"], n))
            for i in range(a["count"]):
                arr[i] = np.frombuffer(raw[start + i * stride:start + i * stride + n * itemsize], dtype=dt)
        if a.get("normalized"):
            arr /= {5123: 65535.0, 5125: 4294967295.0, 5121: 255.0}[a["componentType"]]
        return arr

    def replace_vec(self, attr_index: int, data: np.ndarray, comp_type: int | None = None):
        """Append a fresh bufferView+accessor and repoint an existing accessor's data."""
        a = self.doc["accessors"][attr_index]
        ct = comp_type if comp_type is not None else a["componentType"]
        dt = {5126: "<f4", 5123: "<u2", 5125: "<u4", 5121: "<u1"}[ct]
        payload = np.ascontiguousarray(data, dtype=dt).tobytes()
        view = self.add_view(payload)
        new_idx = self.add_accessor(
            view, ct, a["count"], a["type"],
            minmax=data if a["type"] == "VEC3" and a.get("min") is not None else None,
            normalized=bool(a.get("normalized")),
        )
        # copy any min/max fields the spec requires, preserving declared data
        if "min" in a:
            self.doc["accessors"][new_idx]["min"] = a["min"]
        if "max" in a:
            self.doc["accessors"][new_idx]["max"] = a["max"]
        return new_idx

    def write(self):
        self.doc["buffers"][0]["byteLength"] = len(self.bin)
        write_glb(self.path, self.doc, self.bin)


def skin_names(doc) -> list[str]:
    names = [n.get("name", "") for n in doc["nodes"]]
    return [names[i] for i in doc["skins"][0]["joints"]]


def dense_weights(joints: np.ndarray, weights: np.ndarray, nj: int) -> np.ndarray:
    dens = np.zeros((len(joints), nj))
    rows = np.arange(len(joints))
    for q in range(joints.shape[1]):
        np.add.at(dens, (rows, joints[:, q].astype(int)), weights[:, q])
    return dens


def top4(dens: np.ndarray):
    order = np.argsort(-dens, axis=1, kind="stable")[:, :4]
    vals = np.take_along_axis(dens, order, axis=1)
    vals = np.clip(vals, 0, None)
    s = vals.sum(axis=1, keepdims=True)
    vals = np.divide(vals, s, out=np.zeros_like(vals), where=s > 1e-12)
    return order.astype(np.int64), vals


def smoothstep(e0, e1, x):
    t = np.clip((x - e0) / (e1 - e0), 0.0, 1.0)
    return t * t * (3 - 2 * t)


def edges_from_faces(faces: np.ndarray):
    f = faces.reshape(-1, 3)
    e = np.concatenate([f[:, [0, 1]], f[:, [1, 2]], f[:, [2, 0]]], axis=0)
    e = np.sort(e, axis=1)
    e = np.unique(e, axis=0)
    return e


def smooth_skin_weights(glb: Glb, prim: dict, joint_names: list[str], preset: str):
    """Smooth the scapula (clavicle) <-> arm transition on the shoulder girdle.

    The mask stops at the torso back (normal.z < -0.08) so the upper-back skin never
    picks up an arm weight (the SquatBackDeformation 0/0 invariant).
    """
    at = prim["attributes"]
    pos = glb.read_accessor(at["POSITION"])
    nrm = glb.read_accessor(at["NORMAL"])
    joints = glb.read_accessor(at["JOINTS_0"]).astype(int)
    weights = glb.read_accessor(at["WEIGHTS_0"])
    nj = len(joint_names)
    dens_v = dense_weights(joints, weights, nj)
    faces = glb.read_accessor(prim["indices"]).astype(int)
    groups = coincident_groups(pos)
    node, sizes = welded_index(groups, len(pos))
    # Smooth on the welded graph shared by all UV copies, otherwise seam duplicates with
    # different neighbour rings end up with different weights (the 4-6 mm shoulder cracks).
    pos_n = np.zeros((len(sizes), 3))
    nrm_n = np.zeros((len(sizes), 3))
    dens = np.zeros((len(sizes), nj))
    np.add.at(pos_n, node, pos)
    np.add.at(nrm_n, node, nrm)
    np.add.at(dens, node, dens_v)
    pos_n /= sizes[:, None]
    nrm_n /= sizes[:, None]
    dens /= sizes[:, None]
    fw = node[faces.reshape(-1, 3)]
    edges_w = edges_from_faces(fw)
    adj = [[] for _ in range(len(sizes))]
    for a, b in edges_w:
        adj[a].append(b)
        adj[b].append(a)

    ni = {n: i for i, n in enumerate(joint_names)}
    shoulder_x = PRESETS[preset]["shoulder_x"]
    xabs = np.abs(pos_n[:, 0])
    y = pos_n[:, 1]
    arm_w = sum(dens[:, ni[n]] for n in ("LeftArm", "RightArm") if n in ni)
    torso_w = sum(dens[:, ni[n]] for n in ("Chest", "Spine", "LeftScapula", "RightScapula") if n in ni)
    mask = (
        (xabs > 0.75 * shoulder_x) & (xabs < shoulder_x + 0.11) &
        (y > 1.27) & (y < 1.555) &
        (nrm_n[:, 2] > -0.08) &
        (arm_w > 0.05) &
        ((arm_w + torso_w) > 0.6)
    )
    idx = np.where(mask)[0]
    if len(idx) == 0:
        return False
    orig = dens.copy()
    for _ in range(7):
        nxt = dens.copy()
        for v in idx:
            ns = adj[v]
            if not ns:
                continue
            nxt[v] = 0.45 * dens[v] + 0.55 * dens[ns].mean(axis=0)
        dens = nxt
        # keep the same joint support as the original vertex to avoid spurious influences
        for v in idx:
            support = orig[v] > 1e-5
            dens[v] *= support
    if np.max(np.abs(dens - orig)) < 1e-5:
        return False
    dens_out = dens[node]
    j_out, w_out = top4(dens_out)
    jt_old = glb.doc["accessors"][at["JOINTS_0"]]["componentType"]
    # re-encode using a fresh accessor but keep the primitive's original joint type
    j_arr = j_out.astype({5121: np.uint8, 5123: np.uint16, 5125: np.uint32}[jt_old])
    j_view = glb.add_view(np.ascontiguousarray(j_arr).tobytes())
    j_acc = glb.add_accessor(j_view, jt_old, len(pos), "VEC4")
    w32 = np.vstack([normalize_top4_float32(row) for row in w_out])
    # preserve original accessor min/max-free (JOINTS has none)
    w_view = glb.add_view(np.ascontiguousarray(w32).tobytes())
    w_acc = glb.add_accessor(w_view, 5126, len(pos), "VEC4")
    # Reuse the existing accessor slots so neither targetNames nor other readers change.
    old_j = glb.doc["accessors"][at["JOINTS_0"]]
    old_w = glb.doc["accessors"][at["WEIGHTS_0"]]
    old_j["bufferView"] = j_view; old_j["componentType"] = jt_old; old_j["count"] = int(len(pos)); old_j["type"] = "VEC4"
    old_w["bufferView"] = w_view; old_w["componentType"] = 5126; old_w["count"] = int(len(pos)); old_w["type"] = "VEC4"
    old_w.pop("normalized", None)
    del j_acc, w_acc
    return True, j_out, w32


def copy_shoulder_weights_from_body(glb: Glb, prim: dict, garment_joints: list[str],
                                    body_joints: list[str], body_dens: np.ndarray,
                                    body_grid: "NearestGrid", preset: str):
    """Match robe shoulder-girdle weights to the body's smoothed transition.

    The collar and sleeve seams sit a few millimetres off the skin; if their clavicle/arm blend
    differs from the body at all, a forward arm swing feeds cloth through the sleeve. Copying the
    body's nearest smoothed weights in the same shoulder band keeps the two in lockstep while the
    rest of the robe keeps its own drape.
    """
    at = prim["attributes"]
    pos = glb.read_accessor(at["POSITION"])
    nrm = glb.read_accessor(at["NORMAL"])
    joints = glb.read_accessor(at["JOINTS_0"]).astype(int)
    weights = glb.read_accessor(at["WEIGHTS_0"])
    nj = len(garment_joints)
    dens = dense_weights(joints, weights, nj)
    sx = PRESETS[preset]["shoulder_x"]
    xabs = np.abs(pos[:, 0]); y = pos[:, 1]
    mask = (
        (xabs > 0.75 * sx) & (xabs < sx + 0.11) &
        (y > 1.27) & (y < 1.555) &
        (nrm[:, 2] > -0.08)
    )
    idx = np.where(mask)[0]
    if len(idx) == 0:
        return False
    body_idx = {n: i for i, n in enumerate(body_joints)}
    mapping = np.array([body_idx.get(n, -1) for n in garment_joints])
    valid = mapping >= 0
    arm_cols = [body_idx[n] for n in ("LeftArm", "RightArm") if n in body_idx]
    for v in idx:
        b = body_grid.query(pos[v])
        if not arm_cols or body_dens[b][arm_cols].sum() <= 0.05:
            continue
        mapped = np.zeros(nj)
        mapped[mapping[valid]] = body_dens[b][mapping[valid]]
        dens[v] = mapped
    j_out, w_out = top4(dens)
    jt_old = glb.doc["accessors"][at["JOINTS_0"]]["componentType"]
    j_arr = j_out.astype({5121: np.uint8, 5123: np.uint16, 5125: np.uint32}[jt_old])
    j_view = glb.add_view(np.ascontiguousarray(j_arr).tobytes())
    w_view = glb.add_view(np.ascontiguousarray(w_out.astype(np.float32)).tobytes())
    old_j = glb.doc["accessors"][at["JOINTS_0"]]
    old_w = glb.doc["accessors"][at["WEIGHTS_0"]]
    old_j["bufferView"] = j_view; old_j["componentType"] = jt_old
    old_j["count"] = int(len(pos)); old_j["type"] = "VEC4"
    old_w["bufferView"] = w_view; old_w["componentType"] = 5126
    old_w["count"] = int(len(pos)); old_w["type"] = "VEC4"
    old_w.pop("normalized", None)
    return True


def strip_arm_from_torso(pos, nrm, dens, joint_names, preset):
    """Re-weight chest/shoulder-girdle skin off the arm onto Chest/Scapula.

    MPFB's automatic weights leave 30-80% Arm on the front/lateral chest skin at the armpit seam
    (x ~0.12-0.13). When the arm lowers, that skin follows the humerus while the compression top
    (which binds torso bones only) stays put and skin triangles poke through the side of the bra.
    Covered chest skin ramps smoothly to zero arm influence by x=sx-0.04 and hands it to its
    existing torso bones; past x=sx-0.01 the deltoid/arm keeps full arm weight. Back-facing skin
    is untouched so the 0/0 back-bleed invariant holds.
    """
    ni = {n: i for i, n in enumerate(joint_names)}
    sx = PRESETS[preset]["shoulder_x"]
    arm_cols = [ni[n] for n in ("LeftArm", "RightArm", "LeftForeArm", "RightForeArm", "LeftHand", "RightHand")
                if n in ni]
    torso_cols = [ni[n] for n in ("Hips", "Spine", "Chest", "Neck", "LeftScapula", "RightScapula",
                                  "LeftShoulder", "RightShoulder") if n in ni]
    if not arm_cols or not torso_cols:
        return dens
    arm_w = dens[:, arm_cols].sum(axis=1)
    torso_w = dens[:, torso_cols].sum(axis=1)
    xabs = np.abs(pos[:, 0])
    y = pos[:, 1]
    outward = nrm[:, 0] * pos[:, 0] + nrm[:, 2] * pos[:, 2]
    region = (
        (y > 1.08) & (y < 1.45) &
        (xabs < sx - 0.01) &
        (nrm[:, 2] > -0.05) &
        (outward > 0.0) &
        (torso_w > 0.25) &
        (arm_w > 1e-4)
    )
    idx = np.where(region)[0]
    if len(idx) == 0:
        return dens
    # Extend the cleanup to every UV copy of a gated vertex so the seam cannot split.
    groups = coincident_groups(pos)
    node, sizes = welded_index(groups, len(pos))
    reg_node = np.zeros(len(sizes), dtype=bool)
    np.logical_or.at(reg_node, node, region)
    region = reg_node[node]
    idx = np.where(region)[0]
    out = dens.copy()
    for v in idx:
        keep = smoothstep(sx - 0.04, sx - 0.01, float(xabs[v]))
        if keep >= 0.999:
            continue
        removed = dens[v, arm_cols].sum() * (1.0 - keep)
        if removed <= 1e-6:
            continue
        out[v, arm_cols] *= keep
        base = out[v, torso_cols].sum()
        if base > 1e-6:
            out[v, torso_cols] += out[v, torso_cols] / base * removed
        else:
            out[v, ni["Chest"]] += removed
    return out


# ---------------------------------------------------------------- nearest transfer

class NearestGrid:
    def __init__(self, pts: np.ndarray, cell: float = 0.03):
        self.pts = pts
        self.cell = cell
        self.buckets: dict[tuple[int, int, int], list[int]] = {}
        keys = np.floor(pts / cell).astype(int)
        for i, k in enumerate(keys):
            self.buckets.setdefault(tuple(k), []).append(i)

    def query(self, p: np.ndarray) -> int:
        c = np.floor(p / self.cell).astype(int)
        best = -1
        bestd = 1e30
        for r in range(0, 5):
            if best >= 0 and r > 0:
                # any cell at radius r is at least (r-1)*cell away; stop when that beats best
                if ((r - 1) * self.cell) ** 2 > bestd:
                    break
            for dx in range(-r, r + 1):
                for dy in range(-r, r + 1):
                    for dz in range(-r, r + 1):
                        if max(abs(dx), abs(dy), abs(dz)) != r:
                            continue
                        for i in self.buckets.get((c[0] + dx, c[1] + dy, c[2] + dz), ()):
                            d = ((self.pts[i] - p) ** 2).sum()
                            if d < bestd:
                                bestd = d
                                best = i
        return best


# ---------------------------------------------------------------- body deltas

def body_arm_axes(preset: str):
    p = PRESETS[preset]
    a = math.radians(p["mesh_arm_abduction"])
    dir_l = np.array([math.sin(a), -math.cos(a), 0.0]) if a > 1e-6 else np.array([0.0, -1.0, 0.0])
    axes = {}
    for sign, side in ((1, "Left"), (-1, "Right")):
        d = dir_l * np.array([sign, 1.0, 1.0])
        shoulder = np.array([sign * p["shoulder_x"], SHOULDER_Y, 0.0])
        elbow = shoulder + d * p["upper"]
        wrist = elbow + d * p["lower"]
        axes[side] = (shoulder, elbow, wrist, d)
    return axes


def limit_muscle_abs_core(pos: np.ndarray, faces: np.ndarray, delta: np.ndarray,
                          short_edge: float = 0.003, strain_cap: float = 0.5,
                          iterations: int = 10, blend: float = 0.5) -> np.ndarray:
    """Dampen extreme deformation gradients of muscle_abs_core on the welded graph.

    The abs morph adds a few millimetres but must not jump that much across the 1-2 mm
    triangles at the under-pec crease, where such a jump folds the triangle inside out.
    Only vertices touching a short edge or a high-strain (``|Δd| / max(edge, 1e-4)``)
    edge are relaxed, so the broad chest/ab form stays intact.
    """
    groups = coincident_groups(pos)
    node, sizes = welded_index(groups, len(pos))
    pw = np.zeros((len(sizes), 3))
    dw = np.zeros((len(sizes), 3))
    np.add.at(pw, node, pos)
    np.add.at(dw, node, delta)
    pw /= sizes[:, None]
    dw /= sizes[:, None]
    f = node[np.asarray(faces, dtype=np.int64).reshape(-1, 3)]
    e = edges_from_faces(f)
    adj = [[] for _ in range(len(sizes))]
    for a, b in e:
        adj[a].append(b)
        adj[b].append(a)
    el = np.linalg.norm(pw[e[:, 1]] - pw[e[:, 0]], axis=1)
    dd = np.linalg.norm(dw[e[:, 1]] - dw[e[:, 0]], axis=1)
    strain = dd / np.maximum(el, 1e-4)
    bad = (el < short_edge) | (strain > strain_cap)
    mark = np.zeros(len(sizes), dtype=bool)
    mark[e[bad].ravel()] = True
    # include one ring so the relaxed patch blends back into the untouched torso field
    ring = mark.copy()
    for a, b in e[mark[e[:, 0]] | mark[e[:, 1]]]:
        ring[a] = True
        ring[b] = True
    mark = ring
    for _ in range(iterations):
        nxt = dw.copy()
        for v in np.where(mark)[0]:
            if adj[v]:
                nxt[v] = (1.0 - blend) * dw[v] + blend * dw[adj[v]].mean(axis=0)
        dw = nxt
    return dw[node]


def build_body_deltas(pos, nrm, dens, joint_names, preset, faces=None):
    ni = {n: i for i, n in enumerate(joint_names)}
    def w(name, cols=("Left", "Right")):
        if name == "Arm":
            return sum(dens[:, ni[c + "Arm"]] for c in cols if c + "Arm" in ni)
        if name == "ForeArm":
            return sum(dens[:, ni[c + "ForeArm"]] for c in cols if c + "ForeArm" in ni)
        if name == "UpLeg":
            return sum(dens[:, ni[c + "UpLeg"]] for c in cols if c + "UpLeg" in ni)
        if name == "Leg":
            return sum(dens[:, ni[c + "Leg"]] for c in cols if c + "Leg" in ni)
        if name == "Hand":
            return sum(dens[:, ni[c + "Hand"]] for c in cols if c + "Hand" in ni)
        return dens[:, ni[name]] if name in ni else np.zeros(len(pos))
    arm = w("Arm"); fore = w("ForeArm"); hand = w("Hand")
    upleg = w("UpLeg"); leg = w("Leg")
    chest = w("Chest"); spine = w("Spine"); hips = dens[:, ni["Hips"]]

    p = PRESETS[preset]
    sx = p["shoulder_x"]
    x = pos[:, 0]; y = pos[:, 1]; z = pos[:, 2]
    xabs = np.abs(x); sign = np.sign(x)
    n = len(pos)
    deltas = np.zeros((6, n, 3))

    # ---- arm_lowered: slope/lower trapezius + deltoid when arms hang at the sides
    t = smoothstep(0.055, sx, xabs)
    h = smoothstep(SHOULDER_Y - 0.135, SHOULDER_Y - 0.03, y) * (1.0 - smoothstep(SHOULDER_Y + 0.075, SHOULDER_Y + 0.115, y))
    # only the shoulder girdle, not hands/head
    m = t * h * (1.0 - smoothstep(SHOULDER_Y - 0.10, SHOULDER_Y - 0.02, -np.abs(z) + 0.0) * 0.0)
    deltas[0, :, 1] = -0.014 * m
    deltas[0, :, 0] = -sign * 0.0045 * m
    deltas[0, :, 2] = 0.0025 * m * np.sign(z) * smoothstep(0.02, 0.09, np.abs(z))

    # ---- joint_elbow_flex: radial compensation around elbow, only where blends both bones
    axes = body_arm_axes(preset)
    for side in ("Left", "Right"):
        shoulder, elbow, wrist, d = axes[side]
        sel = (arm > 0.02) & (fore > 0.02) if False else np.ones(n, bool)
        rel = pos - elbow
        s = rel @ d
        radial = rel - s[:, None] * d[None, :]
        r = np.linalg.norm(radial, axis=1)
        ok = (np.abs(s) < 0.085) & (r > 0.005) & (r < 0.11)
        # blend uses this side's bones
        if side == "Left":
            wa = dens[:, ni["LeftArm"]] + (dens[:, ni["LeftUpperArmTwist"]] if "LeftUpperArmTwist" in ni else 0)
            wb = dens[:, ni["LeftForeArm"]] + (dens[:, ni["LeftForeArmTwist"]] if "LeftForeArmTwist" in ni else 0) + dens[:, ni["LeftHand"]]
        else:
            wa = dens[:, ni["RightArm"]] + (dens[:, ni["RightUpperArmTwist"]] if "RightUpperArmTwist" in ni else 0)
            wb = dens[:, ni["RightForeArm"]] + (dens[:, ni["RightForeArmTwist"]] if "RightForeArmTwist" in ni else 0) + dens[:, ni["RightHand"]]
        cross = 4.0 * wa * wb
        mask = ok & (cross > 0.01)
        env = np.exp(-(s / 0.052) ** 2)
        # K_MAX 1.36 matches the 130-degree LBS loss; the runtime weight picks 90..130.
        # Expand only the bending-plane (forward) radial component: the elbow hinge axis leaves the
        # lateral width untouched, so compensating it as well would balloon the joint sideways.
        fwd = np.array([0.0, 0.0, 1.0])
        bend = fwd - (fwd @ d) * d
        bend = bend / (np.linalg.norm(bend) + 1e-12)
        rb = radial @ bend
        scale = 1.36 * np.clip(cross, 0, 1) * env
        deltas[1] += np.where(mask[:, None], (bend[None, :] * (rb * scale)[:, None]), 0.0)

    # ---- joint_knee_hip_flex: knee radial compensation + hip-crease radial compensation
    for side, sgn in (("Left", 1.0), ("Right", -1.0)):
        knee = np.array([sgn * LEG_X, KNEE_Y, 0.0])
        hip = np.array([sgn * LEG_X, PELVIS_Y, 0.0])
        d = np.array([0.0, -1.0, 0.0])
        if side == "Left":
            wup = dens[:, ni["LeftUpLeg"]]
            wlo = dens[:, ni["LeftLeg"]] + dens[:, ni["LeftFoot"]]
        else:
            wup = dens[:, ni["RightUpLeg"]]
            wlo = dens[:, ni["RightLeg"]] + dens[:, ni["RightFoot"]]
        # knee
        rel = pos - knee; s = rel @ d; radial = rel - s[:, None] * d
        r = np.linalg.norm(radial, axis=1)
        cross = 4.0 * wup * wlo
        ok = (np.abs(s) < 0.10) & (r > 0.01) & (r < 0.16) & (cross > 0.01)
        env = np.exp(-(s / 0.065) ** 2)
        rb = radial[:, 2]
        scale = 1.36 * np.clip(cross, 0, 1) * env
        bend = np.array([0.0, 0.0, 1.0])
        deltas[2] += np.where(ok[:, None], bend[None, :] * (rb * scale)[:, None], 0.0)
        # hip crease (thigh x pelvis blend)
        wh = dens[:, ni["Hips"]]
        rel = pos - hip; s2 = rel @ d; radial2 = rel - s2[:, None] * d
        r2 = np.linalg.norm(radial2, axis=1)
        cross2 = 4.0 * wh * wup
        ok2 = (np.abs(s2) < 0.11) & (r2 > 0.01) & (r2 < 0.18) & (cross2 > 0.01)
        env2 = np.exp(-(s2 / 0.075) ** 2)
        rb2 = radial2[:, 2]
        scale2 = 0.85 * np.clip(cross2, 0, 1) * env2
        deltas[2] += np.where(ok2[:, None], bend[None, :] * (rb2 * scale2)[:, None], 0.0)

    # ---- muscle_biceps_triceps: front biceps belly + back/lateral triceps
    front = np.array([0.0, 0.0, 1.0])
    for side in ("Left", "Right"):
        shoulder, elbow, wrist, d = axes[side]
        rel = pos - shoulder
        s = rel @ d
        radial = rel - s[:, None] * d
        r = np.linalg.norm(radial, axis=1)
        su = PRESETS[preset]["upper"]
        s01 = s / su
        if side == "Left":
            wa = dens[:, ni["LeftArm"]] + (dens[:, ni["LeftUpperArmTwist"]] if "LeftUpperArmTwist" in ni else 0)
        else:
            wa = dens[:, ni["RightArm"]] + (dens[:, ni["RightUpperArmTwist"]] if "RightUpperArmTwist" in ni else 0)
        in_arm = (wa > 0.35) & (r < 0.095) & (s01 > 0.10) & (s01 < 0.95)
        nz = nrm[:, 2] * np.sign(nrm @ front + 1e-9)
        # Use geometric normal z directly; both sides have anterior +z.
        nz = nrm[:, 2]
        front_w = np.clip(nz, 0, 1) ** 1.3
        back_w = np.clip(-nz, 0, 1) ** 1.1
        lat_w = np.clip(1.0 - np.abs(nz), 0, 1) * 0.55
        g_bi = np.exp(-((s01 - 0.48) / 0.20) ** 2)
        g_tri = np.exp(-((s01 - 0.42) / 0.25) ** 2)
        prof_bi = g_bi * front_w
        prof_tri = g_tri * np.clip(back_w + lat_w * back_w, 0, 1)
        # triceps also gets lateral head definition where arms are straight
        prof_tri += g_tri * lat_w * 0.35
        delta = nrm * (0.014 * prof_bi + 0.009 * prof_tri)[:, None]
        deltas[3] += np.where(in_arm[:, None], delta, 0.0)

    # ---- muscle_quads_calves_glutes
    for side, sgn in (("Left", 1.0), ("Right", -1.0)):
        if side == "Left":
            wu = dens[:, ni["LeftUpLeg"]]; wl = dens[:, ni["LeftLeg"]]
        else:
            wu = dens[:, ni["RightUpLeg"]]; wl = dens[:, ni["RightLeg"]]
        # quadriceps: front/lateral thigh belly
        s = (PELVIS_Y - y)  # distance below hip
        quad_len = PELVIS_Y - KNEE_Y
        s01 = s / quad_len
        in_thigh = (wu > 0.35) & (s01 > 0.10) & (s01 < 0.90) & (np.abs(xabs - LEG_X) < 0.16)
        front_w = np.clip(nrm[:, 2], 0, 1) ** 1.2
        lat_w = np.clip(-sign * nrm[:, 0] * 1.0, 0, 1) ** 1.1  # vastus lateralis outer face
        g_q = np.exp(-((s01 - 0.42) / 0.24) ** 2)
        prof_q = g_q * np.clip(0.85 * front_w + 0.55 * lat_w, 0, 1.3)
        deltas[4] += np.where(in_thigh[:, None], nrm * (0.014 * prof_q)[:, None], 0.0)
        # calves: posterior shin belly
        sc = (KNEE_Y - y) / (KNEE_Y - ANKLE_Y)
        in_shin = (wl > 0.35) & (sc > 0.08) & (sc < 0.70) & (np.abs(xabs - LEG_X) < 0.12)
        back_w = np.clip(-nrm[:, 2], 0, 1) ** 1.1
        g_c = np.exp(-((sc - 0.32) / 0.22) ** 2)
        deltas[4] += np.where(in_shin[:, None], nrm * (0.011 * g_c * back_w)[:, None], 0.0)
    # glutes: posterior pelvis/upper thigh
    glute_mask = (hips + upleg > 0.55) & (y > PELVIS_Y - 0.14) & (y < PELVIS_Y + 0.03) & (z < -0.01) & (xabs < 0.19)
    gl = np.clip(-nrm[:, 2], 0, 1) ** 1.1
    deltas[4] += np.where(glute_mask[:, None], nrm * (0.009 * gl)[:, None], 0.0)

    # ---- muscle_abs_core: rectus/oblique tension + midline and tendinous definition
    abs_mask = (
        (chest + spine > 0.55) & (y > PELVIS_Y + 0.03) & (y < 1.33) &
        (np.abs(x) < 0.135) & (z > 0.025) & (nrm[:, 2] > 0.15)
    )
    front_out = np.clip(nrm[:, 2], 0, 1) ** 0.9
    deltas[5] += np.where(abs_mask[:, None], nrm * (0.0065 * front_out)[:, None], 0.0)
    # linea alba + tendinous intersections (inward definition) only on the abdominal front
    if np.any(abs_mask):
        groove = np.exp(-(x / 0.011) ** 2) * 0.0030
        for gy in (1.13, 1.22):
            groove += np.exp(-((y - gy) / 0.012) ** 2) * 0.0022
        obl = smoothstep(0.075, 0.13, xabs) * 0.0018
        inward = (groove + obl) * front_out
        deltas[5] += np.where(abs_mask[:, None], -nrm * inward[:, None], 0.0)

    # Every UV copy of a welded vertex must carry the same morph delta, and the abs morph
    # gradient across micro-triangles must stay below the folding strain.
    seam_groups = coincident_groups(pos)
    deltas, _ = sync_seam_deltas(deltas, seam_groups)
    if faces is not None:
        deltas[5] = limit_muscle_abs_core(pos, faces, deltas[5])
    return deltas


# ---------------------------------------------------------------- monk robe repairs

def relax_robe_cap(glb: Glb, prim: dict):
    """Lower the squared, upward-flaring shoulder cap of the monk robe onto a natural slope."""
    at = prim["attributes"]
    pos = glb.read_accessor(at["POSITION"])
    nrm_old = glb.read_accessor(at["NORMAL"])
    x = pos[:, 0]; y = pos[:, 1]; z = pos[:, 2]
    xabs = np.abs(x)
    target = 1.486 - 0.26 * (xabs - 0.08)
    taper = smoothstep(0.070, 0.095, xabs) * (1.0 - smoothstep(0.27, 0.31, xabs))
    band = smoothstep(1.36, 1.43, y) * (1.0 - smoothstep(1.52, 1.56, y))
    m = taper * band * (np.abs(z) < 0.18)
    excess = y - target
    newpos = pos.copy()
    drop = m * np.maximum(excess, 0.0) * 0.94
    newpos[:, 1] -= drop
    newpos[:, 0] -= m * np.maximum(excess, 0.0) * 0.30 * smoothstep(0.14, 0.25, xabs) * np.sign(x)
    if np.max(np.abs(newpos - pos)) < 1e-6:
        return False
    faces = glb.read_accessor(prim["indices"]).astype(int)
    f = faces.reshape(-1, 3)
    fn = np.cross(newpos[f[:, 1]] - newpos[f[:, 0]], newpos[f[:, 2]] - newpos[f[:, 0]])
    vn = np.zeros_like(newpos)
    for k in range(3):
        np.add.at(vn, f[:, k], fn)
    ln = np.linalg.norm(vn, axis=1, keepdims=True)
    vn = np.divide(vn, ln, out=np.zeros_like(vn), where=ln > 1e-12)
    flip = (vn * nrm_old).sum(axis=1)
    vn[flip < 0] *= -1
    at["POSITION"] = glb.replace_vec(at["POSITION"], newpos)
    at["NORMAL"] = glb.replace_vec(at["NORMAL"], vn)
    return True


def fit_female_bra_to_torso(glb: Glb, prim: dict, grid: "NearestGrid",
                              body_pos: np.ndarray, body_normals: np.ndarray,
                              body_faces: np.ndarray, body_dens: np.ndarray,
                              body_names: list[str], garment_names: list[str], preset: str):
    """Wrap the balloony female compression top onto the torso cross-section at +10.5 mm.

    The MPFB-cut top sits 2-4 cm outside the female torso at bust height (x 0.154 vs 0.117), so
    its side panels swallow the lowered arm and skin triangles poke through. Each top vertex is
    reprojected radially, at its own y and angle, onto the torso's surface radius for that slice
    plus clearance, then nudged out if it landed within 4 mm of a torso normal. Barycentric body
    weights are transferred so the cloth deforms exactly like the torso skin it covers.
    """
    at = prim["attributes"]
    pos = glb.read_accessor(at["POSITION"])
    nrm = glb.read_accessor(at["NORMAL"])
    joints = glb.read_accessor(at["JOINTS_0"]).astype(int)
    weights = glb.read_accessor(at["WEIGHTS_0"])
    faces = glb.read_accessor(prim["indices"]).astype(int)
    ni_b = {n: i for i, n in enumerate(body_names)}
    torso_cols = [ni_b[n] for n in ("Hips", "Spine", "Chest", "Neck", "LeftScapula", "RightScapula",
                                    "LeftShoulder", "RightShoulder") if n in ni_b]
    body_torso = (body_dens[:, torso_cols].sum(axis=1) > 0.5) & (body_pos[:, 1] > 1.0)
    bsel = np.where(body_torso)[0]
    bpts = body_pos[bsel]
    torso_grid = NearestGrid(bpts, cell=0.03)
    bf = body_faces.reshape(-1, 3)
    tri_ok = body_torso[bf].all(axis=1)
    tris_idx = bf[tri_ok]
    inc = [[] for _ in range(len(body_pos))]
    for ti, tri in enumerate(tris_idx):
        for v in tri:
            inc[v].append(ti)

    def closest_on_tri(p, a, b, c):
        ab = b - a; ac = c - a; ap = p - a
        d1 = ab @ ap; d2 = ac @ ap
        if d1 <= 0 and d2 <= 0: return a, 1.0, 0.0, 0.0
        bp = p - b; d3 = ab @ bp; d4 = ac @ bp
        if d3 >= 0 and d4 <= d3: return b, 0.0, 1.0, 0.0
        vc = d1 * d4 - d3 * d2
        if vc <= 0 and d1 >= 0 and d3 <= 0:
            den = d1 - d3; t = d1 / den if abs(den) > 1e-12 else 0.0
            return a + ab * t, 1 - t, t, 0.0
        cp = p - c; d5 = ab @ cp; d6 = ac @ cp
        if d6 >= 0 and d5 <= d6: return c, 0.0, 0.0, 1.0
        vb = d5 * d2 - d1 * d6
        if vb <= 0 and d2 >= 0 and d6 <= 0:
            den = d2 - d6; t = d2 / den if abs(den) > 1e-12 else 0.0
            return a + ac * t, 1 - t, 0.0, t
        va = d3 * d6 - d5 * d4
        if va <= 0 and (d4 - d3) >= 0 and (d5 - d6) >= 0:
            s = (d4 - d3) + (d5 - d6)
            t = (d4 - d3) / s if abs(s) > 1e-12 else 0.0
            return b + (c - b) * t, 0.0, 1 - t, t
        denom = 1.0 / (va + vb + vc)
        v = vb * denom; w = vc * denom
        return a + ab * v + ac * w, 1 - v - w, v, w

    newpos = pos.copy()
    for i in range(len(pos)):
        y = pos[i, 1]
        if y <= 1.05 or y >= 1.44:
            continue
        ky_b = np.abs(bpts[:, 1] - y) < 0.025
        if not np.any(ky_b):
            continue
        zb = float(np.clip(bpts[ky_b, 2].mean(), -0.05, 0.05))
        vx = pos[i, 0]
        vz = pos[i, 2] - zb
        r_v = math.hypot(vx, vz)
        if r_v < 1e-5:
            continue
        ang = math.atan2(vz, vx)
        bx = bpts[ky_b, 0]
        bz = bpts[ky_b, 2] - zb
        b_ang = np.arctan2(bz, bx)
        diff = np.abs(np.arctan2(np.sin(b_ang - ang), np.cos(b_ang - ang)))
        near = diff < 0.10
        if not np.any(near):
            near = diff < 0.22
        if not np.any(near):
            continue
        br = np.hypot(bx[near], bz[near])
        r_target = float(np.max(br)) + 0.0065
        cand = np.array([math.cos(ang) * r_target, y, zb + math.sin(ang) * r_target])
        # keep outside the nearest torso skin plane with 4 mm margin
        lb = torso_grid.query(cand)
        gb = int(bsel[lb])
        n_out = body_normals[gb]
        ln = float(np.linalg.norm(n_out))
        if ln > 1e-6:
            n_out = n_out / ln
            sd = float((cand - body_pos[gb]) @ n_out)
            if sd < 0.004:
                cand = cand + n_out * (0.004 - sd)
        newpos[i] = cand

    nj = len(garment_names)
    mapping = np.array([ni_b.get(n, -1) for n in garment_names])
    allowed = {ni_b[n] for n in ("Hips", "Spine", "Chest", "Neck", "LeftScapula", "RightScapula",
                                 "LeftShoulder", "RightShoulder") if n in ni_b}
    dens = dense_weights(joints, weights, nj)
    for i in range(len(pos)):
        if pos[i, 1] < 1.05 or pos[i, 1] > 1.50 or abs(pos[i, 0]) > 0.18:
            continue
        lb = torso_grid.query(newpos[i])
        gb = int(bsel[lb])
        best = None; bestd = 1e30; best_b = None
        for ti in inc[gb]:
            tri = tris_idx[ti]
            cp, w0, w1, w2 = closest_on_tri(
                newpos[i], body_pos[tri[0]], body_pos[tri[1]], body_pos[tri[2]]
            )
            dd = float(((cp - newpos[i]) ** 2).sum())
            if dd < bestd:
                bestd = dd; best_b = (tri, w0, w1, w2)
        if best_b is None:
            bweights = body_dens[gb]
        else:
            tri, w0, w1, w2 = best_b
            bweights = (body_dens[tri[0]] * w0 + body_dens[tri[1]] * w1 + body_dens[tri[2]] * w2)
        mapped = np.zeros(nj)
        for gc in range(nj):
            bc = mapping[gc]
            if bc >= 0 and bc in allowed:
                mapped[gc] = bweights[bc]
        ssum = mapped.sum()
        if ssum < 1e-6:
            mapped[g_idx := ni_b.get("Chest", 0)] = 1.0
        else:
            mapped /= ssum
        dens[i] = mapped

    at["POSITION"] = glb.replace_vec(at["POSITION"], newpos)
    f = faces.reshape(-1, 3)
    fn = np.cross(newpos[f[:, 1]] - newpos[f[:, 0]], newpos[f[:, 2]] - newpos[f[:, 0]])
    vn = np.zeros_like(newpos)
    for k in range(3):
        np.add.at(vn, f[:, k], fn)
    ln = np.linalg.norm(vn, axis=1, keepdims=True)
    vn = np.divide(vn, ln, out=np.zeros_like(vn), where=ln > 1e-12)
    flip = (vn * nrm).sum(axis=1)
    vn[flip < 0] *= -1
    at["NORMAL"] = glb.replace_vec(at["NORMAL"], vn)
    j_out, w_out = top4(dens)
    jt_old = glb.doc["accessors"][at["JOINTS_0"]]["componentType"]
    j_arr = j_out.astype({5121: np.uint8, 5123: np.uint16, 5125: np.uint32}[jt_old])
    jv = glb.add_view(np.ascontiguousarray(j_arr).tobytes())
    wv = glb.add_view(np.ascontiguousarray(w_out.astype(np.float32)).tobytes())
    oj = glb.doc["accessors"][at["JOINTS_0"]]
    ow = glb.doc["accessors"][at["WEIGHTS_0"]]
    oj["bufferView"] = jv; oj["componentType"] = jt_old; oj["count"] = int(len(pos)); oj["type"] = "VEC4"
    ow["bufferView"] = wv; ow["componentType"] = 5126; ow["count"] = int(len(pos)); ow["type"] = "VEC4"
    ow.pop("normalized", None)
    _ = (preset,)
    return True


# ---------------------------------------------------------------- morph target append

def ensure_new_targets(glb: Glb, mesh: dict, primitive: dict, delta: np.ndarray):
    names = mesh.setdefault("extras", {}).setdefault("targetNames", [])
    if not names:
        names.extend(["ShoulderWidth", "ChestVolume", "WaistWidth", "LimbThickness", "HeadScale"])
    # New targets are identified by name; never double-append.
    if not all(n in names for n in NEW_TARGETS):
        for name in NEW_TARGETS:
            names.append(name)
    targets = primitive.setdefault("targets", [])
    existing = len(targets)
    for k in range(6):
        if existing + k < len(targets) + 0 and False:
            pass
    # append a target accessor for each new target (indices existing..existing+5)
    if len(targets) < 5 + len(NEW_TARGETS):
        # fill any missing with zeros to the full count first
        while len(targets) < 5 + len(NEW_TARGETS):
            k = len(targets) - 5
            d = delta[k] if 0 <= k < 6 else np.zeros((len(delta[0]), 3))
            payload = np.ascontiguousarray(d.astype(np.float32)).tobytes()
            view = glb.add_view(payload)
            acc = glb.add_accessor(view, 5126, len(d), "VEC3", minmax=d)
            targets.append({"POSITION": acc})
    if "weights" in mesh:
        while len(mesh["weights"]) < 5 + len(NEW_TARGETS):
            mesh["weights"].append(0.0)


def main():
    check_only = "--check" in sys.argv
    for preset, p in PRESETS.items():
        body_path = ASSETS / p["body"]
        app_path = ASSETS / p["appearance"]
        for path in (body_path, app_path):
            if not path.exists():
                raise SystemExit(f"missing asset {path}")
        body = Glb(body_path)
        jn = skin_names(body.doc)
        bmesh = next(m for m in body.doc["meshes"] if m["name"] == "HumanoidBody")
        bprim = bmesh["primitives"][0]
        at = bprim["attributes"]
        pos = body.read_accessor(at["POSITION"])
        nrm = body.read_accessor(at["NORMAL"])
        joints = body.read_accessor(at["JOINTS_0"]).astype(int)
        weights = body.read_accessor(at["WEIGHTS_0"])
        dens = dense_weights(joints, weights, len(jn))

        # 1. shoulder weight smoothing (body)
        smoothed = smooth_skin_weights(body, bprim, jn, preset)
        # refresh weights/joints (smoothing replaced the accessors in place)
        joints2 = body.read_accessor(bprim["attributes"]["JOINTS_0"]).astype(int)
        weights2 = body.read_accessor(bprim["attributes"]["WEIGHTS_0"])
        dens = dense_weights(joints2, weights2, len(jn))
        stripped = strip_arm_from_torso(pos, nrm, dens, jn, preset) if preset != "humanoid_monk" else dens
        if np.max(np.abs(stripped - dens)) > 1e-6:
            j_out, w_out = top4(stripped)
            jt_old = body.doc["accessors"][bprim["attributes"]["JOINTS_0"]]["componentType"]
            j_arr = j_out.astype({5121: np.uint8, 5123: np.uint16, 5125: np.uint32}[jt_old])
            jv = body.add_view(np.ascontiguousarray(j_arr).tobytes())
            wv = body.add_view(np.ascontiguousarray(w_out.astype(np.float32)).tobytes())
            oj = body.doc["accessors"][bprim["attributes"]["JOINTS_0"]]
            ow = body.doc["accessors"][bprim["attributes"]["WEIGHTS_0"]]
            oj["bufferView"] = jv; oj["componentType"] = jt_old; oj["count"] = int(len(pos)); oj["type"] = "VEC4"
            ow["bufferView"] = wv; ow["componentType"] = 5126; ow["count"] = int(len(pos)); ow["type"] = "VEC4"
            ow.pop("normalized", None)
            dens = dense_weights(j_out, w_out, len(jn))

        # 2. body morph deltas
        faces_idx = body.read_accessor(bprim["indices"]).astype(int)
        # final deterministic seam synchronization after the last weight pass (strip/top4)
        blob = bytearray(body.bin)
        seam_stats = sync_seam_primitive(body.doc, blob, bprim, len(jn), sync_morphs=False)
        if seam_stats.get("groups_fixed", 0):
            body.bin = bytes(blob)
            joints2 = body.read_accessor(bprim["attributes"]["JOINTS_0"]).astype(int)
            weights2 = body.read_accessor(bprim["attributes"]["WEIGHTS_0"])
            dens = dense_weights(joints2, weights2, len(jn))
        deltas = build_body_deltas(pos, nrm, dens, jn, preset, faces=faces_idx)
        ensure_new_targets(body, bmesh, bprim, deltas)
        # Secondary body primitives (monk's ground) share the mesh target list and must carry the
        # same target count so gltfio accepts the mesh.
        for extra_prim in bmesh["primitives"][1:]:
            if "POSITION" not in extra_prim.get("attributes", {}):
                continue
            zero = np.zeros((6, body.doc["accessors"][extra_prim["attributes"]["POSITION"]]["count"], 3))
            ensure_new_targets(body, bmesh, extra_prim, zero)
        body.write()

        # 3. appearance
        app = Glb(app_path)
        grid = NearestGrid(pos, cell=0.03)
        body_weight_grid = dense_weights(joints2, weights2, len(jn))
        # garment targets are evaluated against the UPDATED body weights/deltas
        for mesh in app.doc["meshes"]:
            mn = mesh.get("name", "")
            for prim in mesh["primitives"]:
                aat = prim.get("attributes", {})
                if "JOINTS_0" not in aat or "POSITION" not in aat:
                    continue
                # every appearance primitive with an existing target set gets the new targets
                if not mesh.get("extras", {}).get("targetNames"):
                    continue
                gpos = app.read_accessor(aat["POSITION"])
                if mn == "Apparel_ShaolinRobe":
                    relax_robe_cap(app, prim)
                    try:
                        ajn = skin_names(app.doc)
                        smooth_skin_weights(app, prim, ajn, preset)
                        copy_shoulder_weights_from_body(
                            app, prim, ajn, jn, body_weight_grid, grid, preset
                        )
                    except Exception as exc:  # pragma: no cover - diagnostic
                        print("robe weight smoothing skipped:", exc)
                    gpos = app.read_accessor(aat["POSITION"])
                elif preset == "humanoid_female_athletic" and mn == "Apparel_CompressionSet":
                    body_faces = body.read_accessor(bprim["indices"]).astype(int)
                    fit_female_bra_to_torso(
                        app, prim, grid, pos, nrm, body_faces, dens, jn,
                        skin_names(app.doc), preset
                    )
                    gpos = app.read_accessor(aat["POSITION"])
                # transfer body morph deltas to the garment vertex
                gdelta = np.zeros((6, len(gpos), 3))
                # voice: garment vertices are far fewer; nearest body vertex is exact enough
                for i, pnt in enumerate(gpos):
                    b = grid.query(pnt)
                    gdelta[:, i, :] = deltas[:, b, :]
                # Muscle/joint targets press outward slightly harder on cloth than skin so a
                # vertex whose nearest body vertex has a different skirt blend never lets skin
                # through; arm_lowered keeps 1:1 so straps stay seated on the clavicle.
                gdelta[1:, :, :] *= 1.35
                ensure_new_targets(app, mesh, prim, gdelta)
        for mat in app.doc.get('materials', []):
            if mat.get('name') == 'Apparel':
                mat['doubleSided'] = True
        app.write()
        print(f"phase24: updated {p['body']} and {p['appearance']}"
              f"{' (body weights smoothed)' if smoothed else ''}")


if __name__ == "__main__":
    main()
