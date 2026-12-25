#!/usr/bin/env python3
"""Minimal clearance re-projection of the compression set onto a rebuilt body.

Only garment POSITION is lifted where the new body surface sits closer than the target
clearance; JOINTS_0, WEIGHTS_0, morph targets, UVs, eyes, hair and materials stay
bit-identical.  Used after PR-2a swaps the raw MPFB2 body under the shipped garment.
"""
import argparse
import json
import sys

import numpy as np

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import export_glb as eg  # noqa: E402
import refit_garment as rg  # noqa: E402


def fast_inside(points, positions, faces):
    """Vectorised three-ray parity, same rule as refit_garment.inside_parity (no grid rebuild)."""
    tri = np.asarray(positions, dtype=np.float64)[faces]
    v0 = tri[:, 0]
    e1 = tri[:, 1] - v0
    e2 = tri[:, 2] - v0

    def along(points_, axis):
        n = len(points_)
        hits = np.zeros(n, dtype=np.int64)
        origin = np.zeros(3)
        direction = np.zeros(3)
        direction[axis] = 1.0
        pv = np.cross(direction, e2)
        det = (e1 * pv).sum(1)
        ok = np.abs(det) > 1e-12
        inv = np.where(ok, 1.0 / np.where(ok, det, 1.0), 0.0)
        e1e1 = (e1 * e1).sum(1)
        for i, p in enumerate(points_):
            t0 = p - v0
            u = (t0 * pv).sum(1) * inv
            qv = np.cross(t0, e1)
            v = (direction * qv).sum() * inv  # broadcast-checked below
            v = (qv @ direction) * inv
            t = (e2 * qv).sum(1) * inv
            hit = ok & (u >= 0) & (v >= 0) & (u + v <= 1) & (t > 0)
            hits[i] = int(hit.sum())
        return (hits % 2) == 1

    if len(points) == 0:
        return np.zeros(0, dtype=bool)
    along_y = along(points, 1)
    if not along_y.any():
        return along_y
    subset = np.flatnonzero(along_y)
    along_x = along(points[subset], 0)
    along_z = along(points[subset], 2)
    out = np.zeros(len(points), dtype=bool)
    out[subset] = along_x | along_z
    return out


def run(body_path, appearance_in, appearance_out, offset_mm=5.0, chest_extra_mm=0.0, chest_y_min=1.10, chest_y_max=9.0):
    bdoc, bbin = eg._read_glb(body_path)
    names = [bdoc["nodes"][i]["name"] for i in bdoc["skins"][0]["joints"]]
    body = rg.body_skin(bdoc, bbin, names)
    allowed = rg.garment_bones(body)
    doc, binary = eg._read_glb(appearance_in)
    binary = bytearray(binary)
    mesh = next(m for m in doc["meshes"] if m["name"].startswith("Apparel"))
    prim = mesh["primitives"][0]
    attrs = prim["attributes"]
    pos = eg._accessor(doc, binary, attrs["POSITION"]).astype(np.float64)
    faces = eg._accessor(doc, binary, prim["indices"]).reshape(-1, 3).astype(np.int64)
    target = offset_mm / 1000.0
    total_moved = 0
    max_lift = 0.0
    for _ in range(12):
        tri, hit, bary = rg.closest_surface(pos, body["positions"], body["faces"],
                                            body["normals"], allowed_faces=allowed)
        corners = body["faces"][tri]
        normal = np.einsum("ij,ijk->ik", bary, body["normals"][corners])
        normal /= np.maximum(np.linalg.norm(normal, axis=1, keepdims=True), 1e-12)
        gap = ((pos - hit) * normal).sum(1)
        need = gap < target
        if not need.any():
            break
        lift = np.where(need, target - gap, 0.0)
        pos += normal * lift[:, None]
        total_moved = int(need.sum())
        max_lift = max(max_lift, float(lift.max()))
    for _outer in range(3):
        # one more seat pass keeps the nearest-surface gap above the target after parity nudges
        for _ in range(4):
            tri, hit, bary = rg.closest_surface(pos, body["positions"], body["faces"],
                                                body["normals"], allowed_faces=allowed)
            corners = body["faces"][tri]
            normal = np.einsum("ij,ijk->ik", bary, body["normals"][corners])
            normal /= np.maximum(np.linalg.norm(normal, axis=1, keepdims=True), 1e-12)
            gap = ((pos - hit) * normal).sum(1)
            need = gap < target
            if not need.any():
                break
            pos += normal * np.where(need, target - gap, 0.0)[:, None]
        # Ray parity can still call a point inside where the nearest patch is a fold; step those out
        # along the direction that both clears parity and grows the clearance the most.
        dirs = []
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for dz in (-1, 0, 1):
                    if dx or dy or dz:
                        v = np.array([dx, dy, dz], dtype=np.float64)
                        dirs.append(v / np.linalg.norm(v))
        for step in range(1, 15):
            parity = fast_inside(pos, body["positions"], body["faces"])
            if not parity.any():
                break
            tri, hit, bary = rg.closest_surface(pos, body["positions"], body["faces"],
                                                body["normals"], allowed_faces=allowed)
            corners = body["faces"][tri]
            normal = np.einsum("ij,ijk->ik", bary, body["normals"][corners])
            normal /= np.maximum(np.linalg.norm(normal, axis=1, keepdims=True), 1e-12)
            for i in np.flatnonzero(parity):
                best = None
                for d in dirs:
                    q = pos[i] + d * (step * 0.001)
                    if bool(fast_inside(q[None], body["positions"], body["faces"])[0]):
                        continue
                    gain = float((q - hit[i]) @ normal[i])
                    if best is None or gain > best[0]:
                        best = (gain, q)
                if best is not None:
                    pos[i] = best[1]
                    max_lift = max(max_lift, step * 0.001)
        tri, hit, bary = rg.closest_surface(pos, body["positions"], body["faces"],
                                            body["normals"], allowed_faces=allowed)
        corners = body["faces"][tri]
        normal = np.einsum("ij,ijk->ik", bary, body["normals"][corners])
        normal /= np.maximum(np.linalg.norm(normal, axis=1, keepdims=True), 1e-12)
        gap = ((pos - hit) * normal).sum(1)
        parity = fast_inside(pos, body["positions"], body["faces"])
        if not parity.any() and float(gap.min()) >= 0.001:
            break
    if chest_extra_mm > 0.0:
        sel = (pos[:, 1] >= chest_y_min) & (pos[:, 1] <= chest_y_max)
        radial = pos[sel][:, [0, 2]]
        rlen = np.maximum(np.linalg.norm(radial, axis=1, keepdims=True), 1e-9)
        pos[sel][:, [0, 2]]  # view copy guard
        pos[sel, 0] += radial[:, 0] / rlen[:, 0] * (chest_extra_mm / 1000.0)
        pos[sel, 2] += radial[:, 1] / rlen[:, 0] * (chest_extra_mm / 1000.0)
    eg._store(doc, binary, attrs["POSITION"], pos.astype(np.float32))
    rg.write_glb(doc, binary, appearance_out)
    # measure final clearance
    tri, hit, bary = rg.closest_surface(pos, body["positions"], body["faces"],
                                        body["normals"], allowed_faces=allowed)
    corners = body["faces"][tri]
    normal = np.einsum("ij,ijk->ik", bary, body["normals"][corners])
    normal /= np.maximum(np.linalg.norm(normal, axis=1, keepdims=True), 1e-12)
    gap = ((pos - hit) * normal).sum(1)
    parity_inside = fast_inside(pos, body["positions"], body["faces"])
    return {
        "offset_mm": offset_mm,
        "lifted_last_round": total_moved,
        "max_lift_mm": round(max_lift * 1000, 2),
        "clearance_mm_min": round(float(gap.min()) * 1000, 2),
        "clearance_mm_median": round(float(np.median(gap)) * 1000, 2),
        "parity_inside_deeper_than_half_mm": int((parity_inside & (gap > 0.0005)).sum()),
        "out": appearance_out,
    }


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--body", required=True)
    ap.add_argument("--appearance", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--offset-mm", type=float, default=5.0)
    ap.add_argument("--chest-extra-mm", type=float, default=0.0)
    ap.add_argument("--chest-y-min", type=float, default=1.10)
    ap.add_argument("--chest-y-max", type=float, default=9.0)
    a = ap.parse_args()
    print("CLEARANCE " + json.dumps(run(a.body, a.appearance, a.out, a.offset_mm, a.chest_extra_mm, a.chest_y_min, a.chest_y_max)))
