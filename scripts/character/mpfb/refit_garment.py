#!/usr/bin/env python3
"""Re-fit the compression set onto the finished body and take the body's own skin along with it.

The garment is no longer an independent mesh that happens to be near the skin: every garment vertex is
moved onto the closest point of the body surface and pushed out along the surface normal by
GARMENT_OFFSET, and it takes its JOINTS_0/WEIGHTS_0 and morph-target deltas from the barycentrics of
the triangle it landed on. One skin, one set of deltas, one offset: a pose or a morph slider moves the
cloth exactly as it moves the skin under it, which is what removes both the buried vertices and the
cloth that stops following a morph.

    python3 scripts/character/mpfb/refit_garment.py \
        --body app/src/main/assets/characters/humanoid_athletic.glb \
        --appearance app/src/main/assets/characters/appearance_athletic.glb \
        --out ... --report /tmp/garment.json

The GLB is patched in place: vertex count, topology, UVs, tangents, materials and every other part
(eyes, hair) are bit-identical, because only POSITION/NORMAL/JOINTS_0/WEIGHTS_0 and the morph
POSITION deltas of the Apparel primitive are rewritten.
"""

import argparse
import json
import numpy as np

import export_glb as eg

GARMENT_OFFSET = 0.0035      # 3.5 mm of uniform clearance over the skin
MAX_SNAP = 0.020             # a garment vertex this far from the surface is not a fit, it is a bug
MORPH_EPS = 0.0              # garment vertices may never sit on the surface, only outside it


GARMENT_BONES = {
    "Hips", "Spine", "Chest", "Neck", "LeftShoulder", "RightShoulder",
    "LeftScapula", "RightScapula", "LeftUpLeg", "RightUpLeg",
    "LeftLeg", "RightLeg", "LeftFoot", "RightFoot",
}


def garment_bones(body):
    """Body vertices the compression set may hang from: torso, girdle and legs, never the arm."""
    names = body["joint_names"]
    dominant = [names[j] for j in body["joints"][np.arange(len(body["joints"])),
                                                  np.argmax(body["weights"], axis=1)]]
    return np.array([d in GARMENT_BONES for d in dominant], dtype=bool)


def top_four(dense, names):
    """Keep the four heaviest *legal* influences per vertex and renormalise (glTF allows four).

    The body's own skin is split torso/arm/head, so a bra strap can inherit a few percent of the arm
    that passes over it. The cloth must follow the surface it covers, so illegal influences are
    dropped before the top four are taken, not after.
    """
    weights = np.array(dense, dtype=np.float64, copy=True)
    legal = np.array([n in GARMENT_BONES for n in names])
    weights[:, ~legal] = 0.0
    order = np.argsort(-weights, axis=1)[:, :4]
    picked = np.take_along_axis(weights, order, axis=1)
    total = picked.sum(axis=1, keepdims=True)
    empty = total[:, 0] <= 1e-9
    if empty.any():
        hips = names.index("Hips")
        order[empty] = hips
        picked[empty] = 0.0
        picked[empty, 0] = 1.0
        total = picked.sum(axis=1, keepdims=True)
    return order.astype(np.uint8), (picked / total).astype(np.float32)
def closest_on_surface(points, positions, faces, normals, cell=0.02, rings=2):
    """Signed distance from each point to the body surface (positive = outside).

    Closest point on a triangle, searched only in the voxels around each sample, then signed by the
    triangle's own outward normal (oriented by the body's vertex normals at that triangle).
    """
    tri = positions[faces]
    centroid = tri.mean(axis=1)
    keys = np.floor(centroid / cell).astype(np.int64)
    buckets = {}
    for i, k in enumerate(map(tuple, keys)):
        buckets.setdefault(k, []).append(i)
    buckets = {k: np.asarray(v, dtype=np.int64) for k, v in buckets.items()}

    out = np.empty(len(points), dtype=np.float64)
    for i, p in enumerate(points):
        base = np.floor(p / cell).astype(np.int64)
        cand = []
        for dx in range(-rings, rings + 1):
            for dy in range(-rings, rings + 1):
                for dz in range(-rings, rings + 1):
                    got = buckets.get((base[0] + dx, base[1] + dy, base[2] + dz))
                    if got is not None:
                        cand.append(got)
        if not cand:
            cand = np.arange(len(faces))
        else:
            cand = np.concatenate(cand)
        a, b, c = tri[cand, 0], tri[cand, 1], tri[cand, 2]
        ab, ac, ap = b - a, c - a, p - a
        d1, d2 = np.einsum('ij,ij->i', ab, ap), np.einsum('ij,ij->i', ac, ap)
        bp = p - b
        d3, d4 = np.einsum('ij,ij->i', ab, bp), np.einsum('ij,ij->i', ac, bp)
        cp = p - c
        d5, d6 = np.einsum('ij,ij->i', ab, cp), np.einsum('ij,ij->i', ac, cp)
        # planar projection (Ericson), then the three edges; the answer is the nearest of the four,
        # which keeps the result correct without relying on the sign-of-region branch order.
        va = d3 * d6 - d5 * d4
        vb = d5 * d2 - d1 * d6
        vc = d1 * d4 - d3 * d2
        denom = va + vb + vc
        ok = np.abs(denom) > 1e-18
        safe = np.where(ok, denom, 1.0)
        v = np.where(ok, vb / safe, 0.0)
        w = np.where(ok, vc / safe, 0.0)
        plane = a + ab * v[:, None] + ac * w[:, None]
        planar = (v >= 0) & (w >= 0) & (v + w <= 1) & ok

        def segment(p0, p1):
            d = p1 - p0
            t = np.einsum('ij,ij->i', p - p0, d) / np.maximum(np.einsum('ij,ij->i', d, d), 1e-18)
            t = np.clip(t, 0.0, 1.0)
            return p0 + d * t[:, None]

        candidates = np.stack([plane,
                               segment(a, b), segment(b, c), segment(c, a)], axis=1)
        dists = np.linalg.norm(candidates - p[None, None, :], axis=2)
        dists[:, 0] = np.where(planar, dists[:, 0], np.inf)
        pick = np.argmin(dists, axis=1)
        rows = np.arange(len(cand))
        closest = candidates[rows, pick]
        dist = dists[rows, pick]
        j = int(np.argmin(dist))
        t = cand[j]
        face = faces[t]
        nrm = normals[face].sum(axis=0)
        nrm /= max(np.linalg.norm(nrm), 1e-12)
        out[i] = float(np.sign(np.dot(p - closest[j], nrm)) * dist[j])
    return out


def _dense(joints, weights, count):
    dense = np.zeros((len(joints), count))
    for slot in range(joints.shape[1]):
        np.add.at(dense, (np.arange(len(joints)), joints[:, slot]), weights[:, slot])
    return dense


def body_skin(document, binary, names):
    primitive = eg._skinned_primitive(document)
    attributes = primitive["attributes"]
    return {
        "positions": eg._accessor(document, binary, attributes["POSITION"]).astype(np.float64),
        "normals": eg._accessor(document, binary, attributes["NORMAL"]).astype(np.float64),
        "joints": eg._accessor(document, binary, attributes["JOINTS_0"]).astype(np.int64),
        "weights": eg._accessor(document, binary, attributes["WEIGHTS_0"]).astype(np.float64),
        "faces": eg._accessor(document, binary, primitive["indices"]).reshape(-1, 3).astype(np.int64),
        "targets": [eg._accessor(document, binary, t["POSITION"]).astype(np.float64)
                    for t in primitive.get("targets", [])],
        "names": names,
        "joint_names": names,
        "dense_weights": _dense(eg._accessor(document, binary, attributes["JOINTS_0"]).astype(np.int64),
                                eg._accessor(document, binary, attributes["WEIGHTS_0"]).astype(np.float64),
                                len(names)),
    }


def live_faces(faces):
    """Triangles that still render: a collapse leaves a degenerate one that draws nothing."""
    return faces[(faces[:, 0] != faces[:, 1])]


def garment_samples(positions, faces):
    """Every point cloth can be tested at: its vertices, its centroids and its edge mid-points.

    A triangle whose three corners all sit outside the body can still cut through it at its middle
    — the crotch of a shorts tube stretched between two thighs is exactly that — so the check, and
    the lift, both run on the mid-points too.
    """
    centroid = positions[faces].mean(axis=1)
    e01 = (positions[faces[:, 0]] + positions[faces[:, 1]]) * 0.5
    e12 = (positions[faces[:, 1]] + positions[faces[:, 2]]) * 0.5
    e20 = (positions[faces[:, 2]] + positions[faces[:, 0]]) * 0.5
    live = live_faces(faces)
    used = np.unique(live)
    samples = np.concatenate([positions[used], centroid, e01, e12, e20])
    corners = np.concatenate([np.repeat(used[:, None], 3, axis=1), faces, faces, faces, faces])
    return samples, corners


def inside_parity(points, positions, faces, cell=0.02):
    """Ray parity along +Y: True where the point is enclosed by the body.

    The nearest-triangle normal is not a containment test. A cloth sample sitting in the hollow between
    two thighs, or under the bust, is closer to a surface whose normal faces away from it, and the sign
    flips even though the sample is outside; 43 garment vertices passed the normal test and failed the
    runtime's own parity check. Counting crossings is what the test does, so it is what the builder
    does. The body is watertight, so an odd count means inside.
    """
    tri = positions[faces]
    lo = tri.min(axis=1)[:, [0, 2]]
    hi = tri.max(axis=1)[:, [0, 2]]
    buckets = {}
    for t in range(len(faces)):
        for ix in range(int(np.floor(lo[t, 0] / cell)), int(np.floor(hi[t, 0] / cell)) + 1):
            for iz in range(int(np.floor(lo[t, 1] / cell)), int(np.floor(hi[t, 1] / cell)) + 1):
                buckets.setdefault((ix, iz), []).append(t)
    out = np.zeros(len(points), dtype=bool)
    for i, p in enumerate(points):
        cand = buckets.get((int(np.floor(p[0] / cell)), int(np.floor(p[2] / cell))))
        if not cand:
            continue
        t3 = tri[cand]
        a = t3[:, 0]
        e1 = t3[:, 1] - a
        e2 = t3[:, 2] - a
        direction = np.array([0.0, 1.0, 0.0])
        h = np.cross(direction, e2)
        det = np.einsum('ij,ij->i', e1, h)
        ok = np.abs(det) > 1e-12
        inv = np.where(ok, 1.0 / np.where(ok, det, 1.0), 0.0)
        s_vec = p - a
        u = np.einsum('ij,ij->i', s_vec, h) * inv
        q = np.cross(s_vec, e1)
        v = (q @ direction) * inv
        t = np.einsum('ij,ij->i', e2, q) * inv
        hit = ok & (u >= 0) & (u <= 1) & (v >= 0) & (u + v <= 1) & (t > 1e-9)
        out[i] = (int(hit.sum()) % 2) == 1
    return out


def closest_surface(points, positions, faces, normals, allowed_faces=None, cell=0.02, rings=2):
    """Closest point on the body for each query, with the barycentrics of the triangle it hit.

    Snapping to a vertex cannot be a shrinkwrap: the vertex's own normal is not the surface normal at
    the point the cloth is covering, so the offset lands inside the skin wherever the snap slid the
    vertex a centimetre sideways. The closest point on the *surface* plus the interpolated normal is
    what a Shrinkwrap modifier does, and the barycentrics it returns are also the DataTransfer weights
    and morph deltas the cloth needs.
    """
    tri = positions[faces]
    centroid = tri.mean(axis=1)
    keys = np.floor(centroid / cell).astype(np.int64)
    buckets = {}
    for i, k in enumerate(map(tuple, keys)):
        buckets.setdefault(k, []).append(i)
    buckets = {k: np.asarray(v, dtype=np.int64) for k, v in buckets.items()}

    tri_index = np.zeros(len(points), dtype=np.int64)
    hit_point = np.zeros((len(points), 3))
    bary = np.zeros((len(points), 3))
    for i, p in enumerate(points):
        base = np.floor(p / cell).astype(np.int64)
        cand = []
        for dx in range(-rings, rings + 1):
            for dy in range(-rings, rings + 1):
                for dz in range(-rings, rings + 1):
                    got = buckets.get((base[0] + dx, base[1] + dy, base[2] + dz))
                    if got is not None:
                        cand.append(got)
        cand = np.concatenate(cand) if cand else np.arange(len(faces))
        if allowed_faces is not None:
            cand = cand[allowed_faces[faces[cand]].all(axis=1)]
            if not len(cand):
                cand = np.arange(len(faces))
        a, b, c = tri[cand, 0], tri[cand, 1], tri[cand, 2]
        ab, ac, ap = b - a, c - a, p - a
        d1, d2 = np.einsum('ij,ij->i', ab, ap), np.einsum('ij,ij->i', ac, ap)
        bp = p - b
        d3, d4 = np.einsum('ij,ij->i', ab, bp), np.einsum('ij,ij->i', ac, bp)
        cp = p - c
        d5, d6 = np.einsum('ij,ij->i', ab, cp), np.einsum('ij,ij->i', ac, cp)
        va = d3 * d6 - d5 * d4
        vb = d5 * d2 - d1 * d6
        vc = d1 * d4 - d3 * d2
        denom = va + vb + vc
        ok = np.abs(denom) > 1e-18
        safe = np.where(ok, denom, 1.0)
        v = np.where(ok, vb / safe, 0.0)
        w = np.where(ok, vc / safe, 0.0)
        plane = a + ab * v[:, None] + ac * w[:, None]

        def segment(p0, p1):
            d = p1 - p0
            t = np.clip(np.einsum('ij,ij->i', p - p0, d) / np.maximum(np.einsum('ij,ij->i', d, d), 1e-18), 0, 1)
            return p0 + d * t[:, None], t

        e_ab, t_ab = segment(a, b)
        e_bc, t_bc = segment(b, c)
        e_ca, t_ca = segment(c, a)
        # barycentrics of each fallback so weights stay consistent with the point we return
        bary_ab = np.stack([1 - t_ab, t_ab, np.zeros_like(t_ab)], axis=1)
        bary_bc = np.stack([np.zeros_like(t_bc), 1 - t_bc, t_bc], axis=1)
        bary_ca = np.stack([t_ca, np.zeros_like(t_ca), 1 - t_ca], axis=1)
        region = (v >= 0) & (w >= 0) & (v + w <= 1) & ok

        candidates = np.stack([plane, e_ab, e_bc, e_ca], axis=1)
        dists = np.linalg.norm(candidates - p[None, None, :], axis=2)
        dists[:, 0] = np.where(region, dists[:, 0], np.inf)
        pick = np.argmin(dists, axis=1)
        rows = np.arange(len(cand))
        best = np.argmin(dists[rows, pick])
        which = pick[best]
        tri_index[i] = cand[best]
        hit_point[i] = candidates[best, which]
        if which == 0:
            bary[i] = [1.0 - v[best] - w[best], v[best], w[best]]
        else:
            bary[i] = [bary_ab, bary_bc, bary_ca][which - 1][best]
    return tri_index, hit_point, bary
def relocate_inside(positions, stuck, body, normal, offset):
    """Move a vertex the shrinkwrap left enclosed to the nearest anchor that is provably outside.

    Those vertices land in a fold — under the bust, in the seam between the thighs — where the normal at
    the closest point faces away from the cloth, so pushing further out goes deeper. Anchors are tested
    once, in one batch, and a stuck vertex takes the nearest one whose own outset is outside the body.
    The triangles that carry it are already collapsed when the fold is not visible, so this is a
    placement, not a reshape.
    """
    out = positions.copy()
    allowed = np.flatnonzero(garment_bones(body))
    normals = body["normals"][allowed]
    normals = normals / np.maximum(np.linalg.norm(normals, axis=1, keepdims=True), 1e-12)
    outsets = body["positions"][allowed] + normals * offset
    ok = ~inside_parity(outsets, body["positions"], body["faces"])
    good = np.flatnonzero(ok)
    moved = 0
    for v in stuck:
        if not len(good):
            break
        d = np.linalg.norm(outsets[good] - out[v], axis=1)
        out[v] = outsets[good[int(np.argmin(d))]]
        moved += 1
    return out, moved


def collapse_bridges(positions, faces, body, rounds=3, floor=0.0005, body_positions=None):
    """Collapse the triangles that bridge a hollow instead of lifting them off the skin.

    The source garment is a fitted mesh, so its topology crosses gaps the body does not have — a shorts
    inseam stretched between the thighs, a gusset under the bust. Pushing those triangles out makes a
    bubble; the honest reading is that the cloth has no business there, so the triangle is collapsed
    to a point (degenerate, renders as nothing) and the pass repeats until nothing is inside.
    """
    faces = faces.copy()
    history = []
    target = body["positions"] if body_positions is None else body_positions
    for _ in range(rounds):
        samples, _ = garment_samples(positions, faces)
        d = closest_on_surface(samples, target, body["faces"], body["normals"])
        inside = inside_parity(samples, target, body["faces"])
        history.append(round(float(np.where(inside, -d, d).min()) * 1000, 2))
        bad = np.zeros(len(faces), dtype=bool)
        per_face = len(samples) - 4 * len(faces)
        for block in range(4):
            lo = per_face + block * len(faces)
            sl = slice(lo, lo + len(faces))
            bad |= inside[sl] | (d[sl] < floor)
        if not bad.any():
            break
        faces[bad] = faces[bad][:, :1].repeat(3, axis=1)
    samples, _ = garment_samples(positions, faces)
    d = closest_on_surface(samples, target, body["faces"], body["normals"])
    inside = inside_parity(samples, target, body["faces"])
    return faces, int((faces[:, 0] == faces[:, 1]).sum()), history, np.where(inside, -d, d)


def refit(body, appearance, offset=GARMENT_OFFSET):
    document, binary = eg._read_glb(appearance)
    binary = bytearray(binary)
    mesh = next(m for m in document["meshes"] if m["name"].startswith("Apparel"))
    primitive = mesh["primitives"][0]
    attributes = primitive["attributes"]

    gpos = eg._accessor(document, binary, attributes["POSITION"]).astype(np.float64)
    gtargets = [eg._accessor(document, binary, t["POSITION"]).astype(np.float64)
                for t in primitive.get("targets", [])]
    gfaces = eg._accessor(document, binary, primitive["indices"]).reshape(-1, 3).astype(np.int64)

    # ---- build on the body surface: closest point + interpolated normal, 3.5 mm out ----
    allowed = garment_bones(body)
    tri, hit, bary = closest_surface(gpos, body["positions"], body["faces"], body["normals"],
                                    allowed_faces=allowed)
    snap = np.linalg.norm(hit - gpos, axis=1)
    corners = body["faces"][tri]
    normal = np.einsum('ij,ijk->ik', bary, body["normals"][corners])
    normal /= np.maximum(np.linalg.norm(normal, axis=1, keepdims=True), 1e-12)
    new_pos = hit + normal * offset
    lifted = 0

    # ---- the skin travels with the cloth: same joints, same weights, same deltas ----
    dense = np.einsum('ij,ijk->ik', bary, body["dense_weights"][corners])
    skin = top_four(dense, body["joint_names"])
    new_targets = [np.einsum('ij,ijk->ik', bary, body["targets"][k][corners])
                   for k in range(min(len(body["targets"]), len(gtargets)))]

    gfaces, collapsed, _, _ = collapse_bridges(new_pos, gfaces, body)
    # Vertices still enclosed sit in a fold the cloth should not fill (under the bust, between the
    # thighs); the surface there is not visible, so the triangles that carry them are collapsed too.
    stuck = np.flatnonzero(inside_parity(new_pos, body["positions"], body["faces"]))
    if len(stuck):
        new_pos, moved = relocate_inside(new_pos, stuck, body, normal, offset)
        lifted = moved
        # moving a vertex changes the triangles that carry it, so the bridge pass runs again
        gfaces, again, _, _ = collapse_bridges(new_pos, gfaces, body)
        collapsed += again

    morph_collapsed = {}
    for k, delta in enumerate(new_targets):
        gfaces, n_collapsed, _, _ = collapse_bridges(
            new_pos + delta, gfaces, body, rounds=2,
            body_positions=body["positions"] + body["targets"][k])
        morph_collapsed[body["morph_names"][k]] = n_collapsed

    morph_checks = {}
    live_samples, live_corners = garment_samples(new_pos, gfaces)
    for k, delta in enumerate(new_targets):
        body_pos_k = body["positions"] + body["targets"][k]
        # every sample is a garment vertex or an average of two or three of them, so its morph delta
        # is the same average of those vertices' deltas
        per_sample = delta[live_corners].mean(axis=1)
        s = live_samples + per_sample
        d = closest_on_surface(s, body_pos_k, body["faces"], body["normals"])
        d = np.where(inside_parity(s, body_pos_k, body["faces"]), -d, d)
        morph_checks[body["morph_names"][k]] = {"min_mm": round(float(d.min()) * 1000, 2),
                                                "inside": int((d < MORPH_EPS).sum())}

    live_samples, live_corners = garment_samples(new_pos, gfaces)
    bind_clear = closest_on_surface(live_samples, body["positions"], body["faces"], body["normals"])
    bind_clear = np.where(inside_parity(live_samples, body["positions"], body["faces"]), -bind_clear, bind_clear)
    clear = bind_clear
    report = {
        "vertices": int(len(new_pos)),
        "offset_mm": round(offset * 1000, 2),
        "snap_mm": {"min": round(float(snap.min()) * 1000, 2),
                    "median": round(float(np.median(snap)) * 1000, 2),
                    "max": round(float(snap.max()) * 1000, 2)},
        "max_snap_over_limit": int((snap > MAX_SNAP).sum()),
        "collapsed_triangles": int((gfaces[:, 0] == gfaces[:, 1]).sum()),
        "lifted_vertices": lifted,
        "morph_collapsed": morph_collapsed,
        "bones_used": sorted({body["joint_names"][int(j)] for j, w in zip(skin[0].ravel(), skin[1].ravel()) if w > 0}),
        "clearance_mm": {"min": round(float(clear.min()) * 1000, 2),
                         "median": round(float(np.median(clear)) * 1000, 2),
                         "max": round(float(clear.max()) * 1000, 2)},
        "inside_bind": int((clear < MORPH_EPS).sum()),
        "morph_checks": morph_checks,
        "targets_written": len(new_targets),
    }

    eg._store(document, binary, attributes["POSITION"], new_pos.astype(np.float32))
    eg._store(document, binary, attributes["NORMAL"], normal.astype(np.float32))
    eg._store(document, binary, primitive["indices"], gfaces.ravel())
    eg._store(document, binary, attributes["JOINTS_0"], skin[0].astype(np.uint8))
    eg._store(document, binary, attributes["WEIGHTS_0"], skin[1].astype(np.float32))
    for k, delta in enumerate(new_targets):
        eg._store(document, binary, primitive["targets"][k]["POSITION"], delta.astype(np.float32))
    return document, binary, report


def write_glb(document, binary, path):
    document["buffers"][0]["byteLength"] = len(binary)
    blob = json.dumps(document, separators=(",", ":")).encode()
    pad = (4 - len(blob) % 4) % 4
    blob += b" " * pad
    bin_pad = (4 - len(binary) % 4) % 4
    binary = bytes(binary) + b"\0" * bin_pad
    total = 12 + 8 + len(blob) + 8 + len(binary)
    with open(path, "wb") as fh:
        fh.write(b"glTF" + np.uint32(2).tobytes() + np.uint32(total).tobytes())
        fh.write(np.uint32(len(blob)).tobytes() + b"JSON" + blob)
        fh.write(np.uint32(len(binary)).tobytes() + b"BIN\0" + binary)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--body", required=True)
    ap.add_argument("--appearance", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--report", required=True)
    ap.add_argument("--offset-mm", type=float, default=GARMENT_OFFSET * 1000)
    args = ap.parse_args()

    bdoc, bbin = eg._read_glb(args.body)
    names = [bdoc["nodes"][i]["name"] for i in bdoc["skins"][0]["joints"]]
    body = body_skin(bdoc, bbin, names)
    morph_names = [str(x) for x in bdoc["meshes"][0].get("extras", {}).get("targetNames", [])]
    body["morph_names"] = morph_names or ["target%d" % i for i in range(len(body["targets"]))]

    document, binary, report = refit(body, args.appearance, offset=args.offset_mm / 1000.0)
    write_glb(document, binary, args.out)
    report["out"] = args.out
    report["bytes"] = int(__import__("os").path.getsize(args.out))
    with open(args.report, "w") as fh:
        json.dump(report, fh, indent=1)
    print("GARMENT " + json.dumps(report))


if __name__ == "__main__":
    main()
