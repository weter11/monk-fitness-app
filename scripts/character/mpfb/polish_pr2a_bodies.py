#!/usr/bin/env python3
"""Targeted PR-2a body polish after the rig/morphs are projected onto the clean MPFB2 surface.

1. Zero humerus / forearm / hand weights on the posterior upper-back band (dominant torso
   vertex, y between hips+0.08 and neck+0.02, back-facing normal) and renormalise to the
   torso bones, so the clean body keeps main's 0/0 arm-to-back bleed invariant.
2. Optionally rescale one PSD morph target's deltas (used for the female elbow flex target
   so its 90-degree ring thickness lands back inside the 95-105% band on the new elbow).
"""
import argparse
import json
import sys

import numpy as np

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import export_glb as eg  # noqa: E402
import reproject_rig as rr  # noqa: E402
import seam_sync  # noqa: E402

TORSO = {"Hips", "Spine", "Chest", "Neck", "LeftShoulder", "RightShoulder",
         "LeftScapula", "RightScapula"}
ARMS = {"LeftArm", "RightArm", "LeftForeArm", "RightForeArm", "LeftHand", "RightHand"}


def world_translations(doc):
    nodes = doc["nodes"]
    parent = {}
    for i, n in enumerate(nodes):
        for c in n.get("children", []):
            parent[c] = i

    def quat_mat(q):
        x, y, z, w = q
        return np.array([
            [1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
            [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
            [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)]])

    def local(i):
        n = nodes[i]
        m = quat_mat(n.get("rotation", [0, 0, 0, 1]))
        if "scale" in n:
            m = m @ np.diag(n["scale"])
        return m, np.array(n.get("translation", [0, 0, 0]), dtype=np.float64)

    cache = {}

    def world(i):
        if i in cache:
            return cache[i]
        rm, t = local(i)
        if i in parent:
            pr, pt = world(parent[i])
            res = (pr @ rm, pr @ t + pt)
        else:
            res = (rm, t)
        cache[i] = res
        return res

    return {n.get("name"): world(i)[1] for i, n in enumerate(nodes)}


def zero_upper_back_bleed(doc, blob, prim):
    attrs = prim["attributes"]
    pos = rr.read_accessor(doc, blob, attrs["POSITION"]).astype(np.float64)
    nrm = rr.read_accessor(doc, blob, attrs["NORMAL"]).astype(np.float64)
    joints = rr.read_accessor(doc, blob, attrs["JOINTS_0"]).astype(np.int64)
    weights = rr.read_accessor(doc, blob, attrs["WEIGHTS_0"]).astype(np.float64)
    names = [doc["nodes"][j]["name"] for j in doc["skins"][0]["joints"]]
    joints_by_name = {n: i for i, n in enumerate(names)}
    wt = world_translations(doc)
    low = wt["Hips"][1] + 0.08
    high = wt["Neck"][1] + 0.02
    torso_ids = {joints_by_name[n] for n in TORSO if n in joints_by_name}
    arm_ids = {joints_by_name[n] for n in ARMS if n in joints_by_name}
    dom = joints[np.arange(len(joints)), weights.argmax(1)]
    fixed = 0
    for v in range(len(pos)):
        if not (low <= pos[v, 1] <= high and nrm[v, 2] < -0.15 and int(dom[v]) in torso_ids):
            continue
        has_arm = any(int(joints[v, k]) in arm_ids and weights[v, k] > 0.001 for k in range(4))
        if not has_arm:
            continue
        for k in range(4):
            if int(joints[v, k]) in arm_ids:
                weights[v, k] = 0.0
        total = weights[v].sum()
        if total <= 1e-9:
            weights[v] = 0.0
            weights[v, 0] = 1.0
            joints[v, 0] = int(dom[v])
        else:
            weights[v] /= total
        fixed += 1
    comp = doc["accessors"][attrs["JOINTS_0"]]["componentType"]
    rr.append_store_in_place(doc, blob, attrs["WEIGHTS_0"], weights.astype(np.float32))
    rr.append_store_in_place(doc, blob, attrs["JOINTS_0"],
                             joints.astype(np.uint8 if comp == 5121 else np.uint16))
    return fixed


def scale_morph_target(doc, blob, prim, target_name, scale):
    names = doc["meshes"][0].get("extras", {}).get("targetNames", [])
    if target_name not in names:
        raise KeyError(target_name)
    slot = names.index(target_name)
    targets = prim.get("targets", [])
    if slot >= len(targets):
        return 0
    acc_index = targets[slot].get("POSITION")
    if acc_index is None:
        return 0
    arr = rr.read_accessor(doc, blob, acc_index).astype(np.float64) * scale
    rr.append_store_in_place(doc, blob, acc_index, arr.astype(np.float32))
    return slot


def orient_faces_with_normals(doc, blob, prim):
    pos = rr.read_accessor(doc, blob, prim["attributes"]["POSITION"]).astype(np.float64)
    nrm = rr.read_accessor(doc, blob, prim["attributes"]["NORMAL"]).astype(np.float64)
    idx = rr.read_accessor(doc, blob, prim["indices"]).reshape(-1, 3).astype(np.int64)
    tri = pos[idx]
    fn = np.cross(tri[:, 1] - tri[:, 0], tri[:, 2] - tri[:, 0])
    ln = np.linalg.norm(fn, axis=1, keepdims=True)
    fn = fn / np.maximum(ln, 1e-12)
    opposed = np.stack([(fn * nrm[idx[:, k]]).sum(1) for k in range(3)], axis=1) < 0.0
    flip = opposed.all(1) & (ln[:, 0] > 1e-12)
    idx[flip] = idx[flip][:, [0, 2, 1]]
    rr.append_store_in_place(doc, blob, prim["indices"], idx.reshape(-1).astype(np.uint16))
    return int(flip.sum())


def fix_inverted_normals(doc, blob, prim):
    pos = rr.read_accessor(doc, blob, prim["attributes"]["POSITION"]).astype(np.float64)
    nrm = rr.read_accessor(doc, blob, prim["attributes"]["NORMAL"]).astype(np.float64)
    idx = rr.read_accessor(doc, blob, prim["indices"]).reshape(-1, 3).astype(np.int64)
    cross = np.cross(pos[idx[:, 1]] - pos[idx[:, 0]], pos[idx[:, 2]] - pos[idx[:, 0]])
    ref = np.zeros_like(pos)
    for k in range(3):
        np.add.at(ref, idx[:, k], cross)
    # Coincident grouping, not a rounded lattice: seam copies sit up to a few microns apart and can
    # straddle a lattice cell boundary, which left their normals unwelded.
    node, sizes = seam_sync.welded_index(seam_sync.coincident_groups(pos), len(pos))
    group = np.zeros((sizes.size, 3))
    np.add.at(group, node, ref)
    ref = group[node]
    ref /= np.maximum(np.linalg.norm(ref, axis=1, keepdims=True), 1e-12)
    stored = nrm / np.maximum(np.linalg.norm(nrm, axis=1, keepdims=True), 1e-12)
    ang = np.degrees(np.arccos(np.clip((ref * stored).sum(1), -1, 1)))
    bad = ang > 90.0
    nrm[bad] = ref[bad]
    rr.append_store_in_place(doc, blob, prim["attributes"]["NORMAL"], nrm.astype(np.float32))
    return int(bad.sum())


def run(src, out, elbow_scale=None, orient_faces=False, fix_inverted=False):
    doc, blob = eg._read_glb(src)
    blob = bytearray(blob)
    prim = doc["meshes"][0]["primitives"][0]
    fixed = zero_upper_back_bleed(doc, blob, prim)
    flipped = orient_faces_with_normals(doc, blob, prim) if orient_faces else 0
    fixed_normals = fix_inverted_normals(doc, blob, prim) if fix_inverted else 0
    scaled = None
    if elbow_scale is not None and abs(elbow_scale - 1.0) > 1e-6:
        scaled = scale_morph_target(doc, blob, prim, "joint_elbow_flex", elbow_scale)
    seam_stats = seam_sync.sync_primitive(
        doc, blob, prim, len(doc["skins"][0]["joints"]))
    rr.write_glb(out, doc, blob)
    return {"out": out, "upper_back_arm_bleed_zeroed": fixed, "faces_flipped": flipped, "inverted_normals_fixed": fixed_normals,
            "elbow_target_scaled": scaled, "elbow_scale": elbow_scale,
            "seam_weight_groups_fixed": seam_stats.get("groups_fixed", 0),
            "seam_weight_max_l1_before": round(float(seam_stats.get("max_l1_before", 0.0)), 6)}


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="src", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--elbow-scale", type=float, default=None)
    ap.add_argument("--orient-faces", action="store_true")
    ap.add_argument("--fix-inverted-normals", action="store_true")
    a = ap.parse_args()
    print("POLISH " + json.dumps(run(a.src, a.out, a.elbow_scale, a.orient_faces, a.fix_inverted_normals)))
