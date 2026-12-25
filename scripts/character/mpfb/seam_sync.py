#!/usr/bin/env python3
"""Coincident-vertex (UV seam) weight and morph-delta synchronization.

The body meshes split vertices along UV seams.  Every copy of a welded position must carry the
same skin weights and morph deltas, otherwise the two sides of a seam pull apart when posed.
Welds used to round coordinates to a lattice, which misses pairs that straddle a cell boundary;
this module builds the groups with an exact Euclidean tolerance search and union-find instead.

The search uses ``scipy.spatial.cKDTree`` when scipy is installed and falls back to an exact
uniform grid (cell size = tolerance, 27-neighbour scan) that cannot miss a pair closer than the
tolerance either way.
"""
from __future__ import annotations

import numpy as np

SEAM_TOL = 1e-5
WEIGHT_L1_TOL = 1e-6


def _pairs_ckdtree(pos: np.ndarray, tol: float):
    try:
        from scipy.spatial import cKDTree
    except Exception:
        return None
    pairs = cKDTree(pos).query_pairs(tol, output_type="ndarray")
    if len(pairs) == 0:
        return pairs.reshape(0, 2)
    keep = np.linalg.norm(pos[pairs[:, 0]] - pos[pairs[:, 1]], axis=1) < tol
    return pairs[keep]


def _pairs_grid(pos: np.ndarray, tol: float):
    cell = tol
    keys = np.floor(pos / cell).astype(np.int64)
    buckets: dict[tuple[int, int, int], list[int]] = {}
    for i, k in enumerate(map(tuple, keys)):
        buckets.setdefault(k, []).append(i)
    out = []
    for k, ids in buckets.items():
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for dz in (-1, 0, 1):
                    nk = (k[0] + dx, k[1] + dy, k[2] + dz)
                    if nk not in buckets or nk < k:
                        continue
                    other = buckets[nk]
                    if nk == k:
                        for ai in range(len(ids)):
                            for bi in range(ai + 1, len(ids)):
                                a, b = ids[ai], ids[bi]
                                if np.linalg.norm(pos[a] - pos[b]) < cell:
                                    out.append((a, b))
                    else:
                        for a in ids:
                            for b in other:
                                if np.linalg.norm(pos[a] - pos[b]) < cell:
                                    out.append((a, b))
    return np.asarray(out, dtype=np.int64).reshape(-1, 2)


def coincident_groups(positions, tol: float = SEAM_TOL):
    """Return vertex lists (len > 1) for all groups whose positions are within ``tol``."""
    pos = np.asarray(positions, dtype=np.float64)
    n = len(pos)
    if n == 0:
        return []
    pairs = _pairs_ckdtree(pos, tol)
    if pairs is None:
        pairs = _pairs_grid(pos, tol)
    parent = list(range(n))

    def find(x: int) -> int:
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    for a, b in pairs:
        ra, rb = find(int(a)), find(int(b))
        if ra != rb:
            if ra < rb:
                parent[rb] = ra
            else:
                parent[ra] = rb
    groups: dict[int, list[int]] = {}
    for i in range(n):
        groups.setdefault(find(i), []).append(i)
    return [g for g in groups.values() if len(g) > 1]


def welded_index(groups, count: int):
    """Map every vertex to a welded node id (0..nodes-1) and return (node_of_vertex, sizes)."""
    node = np.arange(count, dtype=np.int64)
    # union-find again so the helper also accepts arbitrary group lists
    parent = list(range(count))

    def find(x: int) -> int:
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    for grp in groups:
        r = find(grp[0])
        for v in grp[1:]:
            a = find(v)
            if a != r:
                parent[a] = r
    canon = np.array([find(i) for i in range(count)], dtype=np.int64)
    _, inv = np.unique(canon, return_inverse=True)
    sizes = np.bincount(inv, minlength=int(inv.max()) + 1)
    return inv.astype(np.int64), sizes


def normalize_top4_float32(vals: np.ndarray) -> np.ndarray:
    """Normalize non-negative top-k values so their float32 sum lands on 1.0."""
    v = np.clip(np.asarray(vals, dtype=np.float64), 0.0, None)
    total = float(v.sum())
    if total <= 0.0:
        v = np.zeros_like(v)
        v[0] = 1.0
        return v.astype(np.float32)
    v = v / total
    v32 = v.astype(np.float32)
    for _ in range(4):
        residual = 1.0 - float(v32.astype(np.float64).sum())
        if abs(residual) <= 1e-9:
            break
        i = int(np.argmax(v32))
        v32[i] = np.float32(float(v32[i]) + residual)
    return v32


def dense_weights(joints: np.ndarray, weights: np.ndarray, joint_count: int) -> np.ndarray:
    j = np.asarray(joints, dtype=np.int64)
    w = np.asarray(weights, dtype=np.float64)
    dense = np.zeros((len(j), joint_count), dtype=np.float64)
    rows = np.arange(len(j))
    for slot in range(j.shape[1]):
        np.add.at(dense, (rows, j[:, slot]), w[:, slot])
    return dense


def sync_weights(joints, weights, joint_count: int, groups, l1_tol: float = WEIGHT_L1_TOL):
    """Average each seam group's weights, keep deterministic top-4, renormalize and rewrite."""
    j_out = np.array(joints, copy=True)
    w_out = np.asarray(weights, dtype=np.float64).copy()
    dense = dense_weights(j_out, w_out, joint_count)
    fixed = 0
    max_l1 = 0.0
    for grp in groups:
        members = np.asarray(grp, dtype=np.int64)
        d0 = dense[members[0]]
        l1 = float(max(np.abs(dense[v] - d0).sum() for v in members[1:]))
        max_l1 = max(max_l1, l1)
        if l1 <= l1_tol:
            continue
        avg = dense[members].mean(axis=0)
        order = np.lexsort((np.arange(joint_count), -avg))[: j_out.shape[1]]
        vals = normalize_top4_float32(avg[order])
        j_out[members, :] = order
        w_out[members, :] = vals
        fixed += 1
    return j_out, w_out, {"groups_fixed": fixed, "max_l1_before": max_l1}


def sync_deltas(deltas: np.ndarray, groups, tol: float = 1e-9):
    """Average a (n,3) or (k,n,3) delta field over each coincident group."""
    arr = np.asarray(deltas, dtype=np.float64).copy()
    squeeze = arr.ndim == 2
    if squeeze:
        arr = arr[None, ...]
    max_diff = 0.0
    for grp in groups:
        members = np.asarray(grp, dtype=np.int64)
        first = arr[:, members[0], :]
        diff = float(np.abs(arr[:, members, :] - first[:, None, :]).max())
        if diff <= tol:
            continue
        max_diff = max(max_diff, diff)
        mean = arr[:, members, :].mean(axis=1, keepdims=True)
        arr[:, members, :] = mean
    return (arr[0] if squeeze else arr), max_diff


# ------------------------------------------------------------------ GLB accessor helpers
DTYPE = {5120: np.int8, 5121: np.uint8, 5122: np.int16, 5123: np.uint16, 5125: np.uint32, 5126: np.float32}
WIDTH = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}


def read_accessor(doc, blob, index: int) -> np.ndarray:
    acc = doc["accessors"][index]
    view = doc["bufferViews"][acc["bufferView"]]
    dt = np.dtype(DTYPE[acc["componentType"]])
    width = WIDTH[acc["type"]]
    count = acc["count"]
    start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
    stride = view.get("byteStride", 0) or dt.itemsize * width
    if stride == dt.itemsize * width:
        return np.frombuffer(blob, dtype=dt, count=count * width, offset=start).reshape(count, width).copy()
    out = np.empty((count, width), dtype=dt)
    for row in range(count):
        out[row] = np.frombuffer(blob, dtype=dt, count=width, offset=start + row * stride)
    return out


def write_accessor(doc, blob: bytearray, index: int, values: np.ndarray) -> None:
    acc = doc["accessors"][index]
    view = doc["bufferViews"][acc["bufferView"]]
    dt = np.dtype(DTYPE[acc["componentType"]])
    width = WIDTH[acc["type"]]
    arr = np.ascontiguousarray(values).astype(dt).reshape(-1, width)
    start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
    stride = view.get("byteStride", 0) or dt.itemsize * width
    if stride == dt.itemsize * width:
        raw = arr.tobytes()
        blob[start:start + len(raw)] = raw
    else:
        for row in range(len(arr)):
            raw = arr[row].tobytes()
            at = start + row * stride
            blob[at:at + len(raw)] = raw


def sync_primitive(doc, blob: bytearray, prim: dict, joint_count: int,
                   tol: float = SEAM_TOL, sync_morphs: bool = True):
    """Synchronize JOINTS_0/WEIGHTS_0 and all POSITION morph deltas on one primitive."""
    attrs = prim["attributes"]
    pos = read_accessor(doc, blob, attrs["POSITION"]).astype(np.float64)
    groups = coincident_groups(pos, tol)
    stats = {"groups": len(groups)}
    if "JOINTS_0" in attrs and "WEIGHTS_0" in attrs:
        joints = read_accessor(doc, blob, attrs["JOINTS_0"])
        weights = read_accessor(doc, blob, attrs["WEIGHTS_0"])
        j2, w2, wstats = sync_weights(joints, weights, joint_count, groups)
        if wstats["groups_fixed"]:
            jt = doc["accessors"][attrs["JOINTS_0"]]["componentType"]
            write_accessor(doc, blob, attrs["JOINTS_0"], j2.astype(DTYPE[jt]))
            write_accessor(doc, blob, attrs["WEIGHTS_0"], w2.astype(np.float32))
        stats.update(wstats)
    if sync_morphs:
        morph_fixed = 0
        morph_max = 0.0
        for target in prim.get("targets", []):
            acc_index = target.get("POSITION")
            if acc_index is None:
                continue
            arr = read_accessor(doc, blob, acc_index).astype(np.float64)
            arr2, diff = sync_deltas(arr, groups)
            if diff > 0.0:
                write_accessor(doc, blob, acc_index, arr2.astype(np.float32))
                acc = doc["accessors"][acc_index]
                if "min" in acc:
                    acc["min"] = arr2.min(axis=0).astype(np.float32).tolist()
                    acc["max"] = arr2.max(axis=0).astype(np.float32).tolist()
                morph_fixed += 1
                morph_max = max(morph_max, diff)
        stats["morph_targets_fixed"] = morph_fixed
        stats["max_morph_diff_before"] = morph_max
    return stats
