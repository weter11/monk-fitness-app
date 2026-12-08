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


def _parity_axis(points, tri, axis, cell=0.02):
    """Odd crossing count along +axis, bucketed on the two remaining axes."""
    keep = [0, 1, 2]
    keep.remove(axis)
    u_axis, v_axis = keep
    lo = tri.min(axis=1)[:, keep]
    hi = tri.max(axis=1)[:, keep]
    buckets = {}
    for t in range(len(tri)):
        for iu in range(int(np.floor(lo[t, 0] / cell)), int(np.floor(hi[t, 0] / cell)) + 1):
            for iv in range(int(np.floor(lo[t, 1] / cell)), int(np.floor(hi[t, 1] / cell)) + 1):
                buckets.setdefault((iu, iv), []).append(t)
    direction = np.zeros(3)
    direction[axis] = 1.0
    out = np.zeros(len(points), dtype=bool)
    for i, p in enumerate(points):
        cand = buckets.get((int(np.floor(p[u_axis] / cell)), int(np.floor(p[v_axis] / cell))))
        if not cand:
            continue
        t3 = tri[cand]
        a = t3[:, 0]
        e1 = t3[:, 1] - a
        e2 = t3[:, 2] - a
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


def inside_parity(points, positions, faces, cell=0.02):
    """Containment voted over three rays, matching the runtime's own burial test.

    The nearest-triangle normal is not a containment test: cloth in the hollow between two thighs sits
    closer to a surface whose normal faces away from it. A single +Y ray is not enough either once the
    crotch is bridged — a gusset point between the legs sees the pelvis overhead and counts one
    crossing, although it is outside. The runtime asks +Y first and then requires a majority over +X
    and +Z, so this does the same, and only pays for the extra rays where +Y already says inside.
    """
    tri = np.asarray(positions, dtype=np.float64)[faces]
    along_y = _parity_axis(points, tri, 1, cell)
    if not along_y.any():
        return along_y
    subset = np.flatnonzero(along_y)
    along_x = _parity_axis(points[subset], tri, 0, cell)
    along_z = _parity_axis(points[subset], tri, 2, cell)
    out = np.zeros(len(points), dtype=bool)
    out[subset] = along_x | along_z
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


def mesh_edges(faces, n_verts):
    """Undirected adjacency and the boundary edges, in one pass.

    UV seams duplicate a vertex per chart, so the table is built on welded ids: two chart copies of one
    hem vertex are one point of the cloth, and treating them as two would split the mesh into charts
    the relaxation cannot see across.
    """
    tri = np.asarray(faces, dtype=np.int64).reshape(-1, 3)
    e = np.concatenate([tri[:, [0, 1]], tri[:, [1, 2]], tri[:, [2, 0]]], axis=0)
    uk, counts = np.unique(np.sort(e, axis=1), axis=0, return_counts=True)
    src = np.concatenate([uk[:, 0], uk[:, 1]])
    dst = np.concatenate([uk[:, 1], uk[:, 0]])
    order = np.argsort(src, kind="stable")
    src, dst = src[order], dst[order]
    count = np.bincount(src, minlength=n_verts).astype(np.float64)
    border = uk[counts == 1]
    bsrc = np.concatenate([border[:, 0], border[:, 1]]) if len(border) else np.zeros(0, np.int64)
    bdst = np.concatenate([border[:, 1], border[:, 0]]) if len(border) else np.zeros(0, np.int64)
    bcount = np.bincount(bsrc, minlength=n_verts).astype(np.float64)
    return src, dst, count, bsrc, bdst, bcount


def neighbour_average(values, src, dst, count):
    out = np.empty_like(values, dtype=np.float64)
    for k in range(values.shape[1]):
        out[:, k] = np.bincount(src, weights=values[dst, k], minlength=len(values))
    return out / np.maximum(count, 1.0)[:, None]


def pelvic_envelope(body, low=0.54, high=1.18, iterations=36, blend=0.5):
    """The skin's own pelvis with its hollows filled in: the surface the cloth should bridge.

    A fitted garment source has no fabric inside the groin crease or the hollow under the iliac crest,
    so a closest-surface snap pulls those vertices into the fold and a triangle that spans the fold
    ends up inside the body. Uniform Laplacian smoothing on the body moves a concave vertex towards
    the average of its neighbours, which is outward: the crease opens into a bridge and the hip notch
    flattens. Convex areas shrink slightly, and the caller lifts the cloth back off the real skin after
    the snap, so the bridge is only ever used where the body is concave.
    """
    pos = np.asarray(body["positions"], dtype=np.float64).copy()
    names = body["joint_names"]
    dominant = np.array([names[j] for j in body["joints"][np.arange(len(body["joints"])),
                                                            np.argmax(body["weights"], axis=1)]])
    moving = np.isin(dominant, ["Hips", "Spine", "LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg"])
    moving &= (pos[:, 1] >= low) & (pos[:, 1] <= high)
    src, dst, count, _, _, _ = mesh_edges(body["faces"], len(pos))
    for _ in range(iterations):
        average = neighbour_average(pos, src, dst, count)
        pos[moving] = (1.0 - blend) * pos[moving] + blend * average[moving]
    return pos


def tangential_relax(positions, faces, normals, iterations=14, blend=0.5):
    """Laplacian relaxation with the normal component removed, so the cloth slides but never sinks.

    Interior vertices follow their neighbours across the crease; a hem vertex averages only its two
    neighbours along the loop, which is what makes a waistband straight instead of scalloped.
    """
    pos = np.asarray(positions, dtype=np.float64).copy()
    src, dst, count, bsrc, bdst, bcount = mesh_edges(faces, len(pos))
    border = bcount > 0
    for _ in range(iterations):
        delta = neighbour_average(pos, src, dst, count) - pos
        delta -= np.einsum("ij,ij->i", delta, normals)[:, None] * normals
        pos += blend * delta
        if border.any():
            delta = neighbour_average(pos, bsrc, bdst, bcount) - pos
            delta -= np.einsum("ij,ij->i", delta, normals)[:, None] * normals
            pos[border] += 0.45 * delta[border]
    return pos


def seat_on_body(positions, body, allowed, offset):
    """Put every vertex at exactly `offset` off the real skin, along an outward surface normal.

    A nearest-triangle normal is ambiguous in a fold: an inseam vertex can sit inside one thigh while
    the closest patch's normal points the other way, and the signed distance then reads positive even
    though the runtime's parity test calls it buried. Containment is therefore asked directly, and the
    normal is oriented away from the body's medial axis before it is used. Two passes catch the few
    vertices whose first snap lands on the far wall of a crease.
    """
    pos = np.asarray(positions, dtype=np.float64).copy()
    for attempt in range(2):
        gap = closest_on_surface(pos, body["positions"], body["faces"], body["normals"])
        inside = inside_parity(pos, body["positions"], body["faces"])
        loose = inside | (gap < offset)
        if not loose.any():
            break
        tri, hit, bary = closest_surface(pos[loose], body["positions"], body["faces"],
                                         body["normals"], allowed_faces=allowed)
        normal = np.einsum('ij,ijk->ik', bary, body["normals"][body["faces"][tri]])
        normal /= np.maximum(np.linalg.norm(normal, axis=1, keepdims=True), 1e-12)
        # The escape direction is the vector from the nearest skin point to the vertex, flipped when
        # the vertex is inside: for a point buried in an inseam that points through the gap and out,
        # while a triangle normal there can face either way.
        away = pos[loose] - hit
        length = np.linalg.norm(away, axis=1, keepdims=True)
        usable = length[:, 0] > 1e-6
        away = np.where(usable[:, None], away / np.maximum(length, 1e-12), normal)
        away[inside[loose]] *= -1.0
        pos[loose] = hit + away * (offset + 0.004 * attempt)
    return pos


def convex_hull_xz(points):
    """Andrew's monotone chain, in the horizontal plane."""
    pts = sorted(map(tuple, np.round(np.asarray(points), 6)))
    if len(pts) < 3:
        return np.array(pts)

    def cross(o, a, b):
        return (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])

    lower = []
    for p in pts:
        while len(lower) >= 2 and cross(lower[-2], lower[-1], p) <= 0:
            lower.pop()
        lower.append(p)
    upper = []
    for p in reversed(pts):
        while len(upper) >= 2 and cross(upper[-2], upper[-1], p) <= 0:
            upper.pop()
        upper.append(p)
    return np.array(lower[:-1] + upper[:-1])


def project_out_of_hull(point, polygon, pad):
    """Return the nearest point on (or just outside) a convex polygon in the xz plane."""
    inside = True
    nearest, nearest_d = None, np.inf
    for i in range(len(polygon)):
        a = polygon[i]
        b = polygon[(i + 1) % len(polygon)]
        edge = b - a
        l2 = float(edge @ edge)
        t = 0.0 if l2 == 0.0 else max(0.0, min(1.0, float((point - a) @ edge) / l2))
        q = a + t * edge
        d = float(np.linalg.norm(point - q))
        if d < nearest_d:
            nearest_d, nearest = d, q
        if (b[0] - a[0]) * (point[1] - a[1]) - (b[1] - a[1]) * (point[0] - a[0]) < 0:
            inside = False
    if not inside:
        return point
    direction = nearest - polygon.mean(axis=0)
    direction /= np.linalg.norm(direction) + 1e-12
    return nearest + direction * pad


def clear_to_hull(positions, body, offset, body_positions=None):
    """Put the few vertices still inside the body on the convex pelvic/leg envelope.

    Below the crotch the envelope is taken per leg (split by x, the lateral axis), so an inseam
    vertex is pushed onto the inner face of its own thigh and not through to the other one; above
    it, the envelope is the whole pelvic cross-section, which is what bridges the groin. A point
    outside a convex hull of the body slice is necessarily outside the body, so this is a proof of
    clearance rather than another smoothing pass. Only buried vertices move.
    """
    ref = body["positions"] if body_positions is None else body_positions
    inside = inside_parity(positions, ref, body["faces"])
    if not inside.any():
        return np.asarray(positions, dtype=np.float64).copy()
    crotch = float(ref[(np.abs(ref[:, 2]) < 0.05) & (ref[:, 0] > -0.05) & (ref[:, 0] < 0.10)
                       & (ref[:, 1] > 0.80) & (ref[:, 1] < 0.95), 1].min())
    out = np.asarray(positions, dtype=np.float64).copy()
    for v in np.flatnonzero(inside):
        p = out[v]
        slab = np.abs(ref[:, 1] - p[1]) < 0.03
        if p[1] < crotch + 0.005:
            side = np.sign(p[0]) or 1.0
            split = slab & (np.sign(ref[:, 0]) == side)
            if split.sum() >= 8:
                slab = split
        polygon = convex_hull_xz(ref[slab][:, [0, 2]])
        if len(polygon) < 3:
            continue
        q = project_out_of_hull(np.array([p[0], p[2]]), polygon, offset)
        out[v, 0], out[v, 2] = q[0], q[1]
    return out


def lift_inside(positions, faces, body, envelope, env_normals, allowed, offset, rounds=3):
    """Move any cloth vertex or face still enclosed onto the envelope, at the offset.

    The surface is not dropped and no triangle is removed: the cloth keeps its topology and simply
    bulges over the fold. Each round re-tests vertices and face samples because lifting one triangle
    can push a neighbour across a different part of the body.
    """
    pos = np.asarray(positions, dtype=np.float64).copy()
    used = np.unique(live_faces(faces))
    moved = 0
    for r in range(rounds):
        inside_v = inside_parity(pos[used], body["positions"], body["faces"])
        samples, _ = garment_samples(pos, faces)
        per_face = len(samples) - 4 * len(faces)
        inside_s = inside_parity(samples, body["positions"], body["faces"])
        bad = np.zeros(len(faces), dtype=bool)
        for block in range(4):
            lo = per_face + block * len(faces)
            bad |= inside_s[lo:lo + len(faces)]
        verts = np.unique(np.concatenate([used[inside_v], faces[bad].ravel()]))
        if not len(verts):
            break
        if r % 2 == 0:
            reference, ref_normals = body["positions"], body["normals"]
        else:
            reference, ref_normals = envelope, env_normals
        tri, hit, bary = closest_surface(pos[verts], reference, body["faces"], ref_normals,
                                         allowed_faces=allowed)
        normal = np.einsum('ij,ijk->ik', bary, ref_normals[body["faces"][tri]])
        normal /= np.maximum(np.linalg.norm(normal, axis=1, keepdims=True), 1e-12)
        pos[verts] = hit + normal * (offset + 0.002 * r)
        # The gusset spans the gap between the thighs, where the nearest wall is the perineum and
        # every projection lands back inside the pelvis. Drop those vertices just under the crotch
        # floor instead: that is where the fabric of a pair of shorts actually crosses.
        low = (np.abs(pos[verts, 2]) < 0.06) & (pos[verts, 1] > 0.80) & (pos[verts, 1] < 0.95)
        if low.any():
            floor = float(body["positions"][
                (np.abs(body["positions"][:, 2]) < 0.06)
                & (body["positions"][:, 0] > -0.06) & (body["positions"][:, 0] < 0.12)
                & (body["positions"][:, 1] > 0.80) & (body["positions"][:, 1] < 0.95), 1].min())
            pos[verts[low], 1] = np.minimum(pos[verts[low], 1], floor - 0.002 * (r + 1))
        moved = max(moved, len(verts))
    return pos, moved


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

    # ---- build on the pelvic envelope: the skin with its hollows bridged, 3.5 mm out ----
    # Snapping to the raw body pulls the inseam into the groin fold and the hip panel into the notch
    # under the crest; the triangles that span those folds then end up inside the body and the old
    # builder collapsed them, which is what tore the waistband and opened the crotch. The envelope is
    # convex there, so the cloth bridges the fold the way stretch fabric does, and stays topologically
    # intact: no triangle is removed, so the hem loops and the seam order survive.
    allowed = garment_bones(body)
    envelope = pelvic_envelope(body)
    env_normals = eg.smooth_vertex_normals(envelope, body["faces"])
    tri, hit, bary = closest_surface(gpos, envelope, body["faces"], env_normals,
                                     allowed_faces=allowed)
    corners = body["faces"][tri]
    normal = np.einsum('ij,ijk->ik', bary, env_normals[corners])
    normal /= np.maximum(np.linalg.norm(normal, axis=1, keepdims=True), 1e-12)
    new_pos = hit + normal * offset

    # The envelope also shrank slightly over the convex hips and thighs; re-seat the cloth on the real
    # skin there (not just push it along the envelope normal, which does not reach the surface when the
    # envelope is inside the body by more than the offset).
    new_pos = seat_on_body(new_pos, body, allowed, offset)

    # Relaxation runs on welded ids so the UV chart copies of a seam move as one point.
    canon = eg._weld_positions(gpos)
    n_welded = int(canon.max()) + 1
    wpos = np.zeros((n_welded, 3), dtype=np.float64)
    np.add.at(wpos, canon, new_pos)
    wcount = np.bincount(canon, minlength=n_welded).astype(np.float64)
    wpos /= np.maximum(wcount, 1.0)[:, None]
    wfaces = canon[gfaces]
    wnormals = eg.smooth_vertex_normals(wpos, wfaces)
    wpos = tangential_relax(wpos, wfaces, wnormals, iterations=12, blend=0.5)
    wpos = seat_on_body(wpos, body, allowed, offset)
    wpos = tangential_relax(wpos, wfaces, wnormals, iterations=6, blend=0.4)
    wpos = seat_on_body(wpos, body, allowed, offset)
    new_pos = wpos[canon]

    # Whatever still sits in a fold is lifted onto the envelope; nothing is dropped or collapsed.
    new_pos, lifted = lift_inside(new_pos, gfaces, body, envelope, env_normals, allowed, offset)
    new_pos = clear_to_hull(new_pos, body, offset)

    _, body_hit, _ = closest_surface(gpos, body["positions"], body["faces"], body["normals"],
                                     allowed_faces=allowed)
    snap = np.linalg.norm(body_hit - gpos, axis=1)

    gfaces = gfaces  # topology is untouched: every source triangle is still present

    # ---- the skin travels with the cloth: same joints, same weights, same deltas ----
    dense = np.einsum('ij,ijk->ik', bary, body["dense_weights"][corners])
    skin = top_four(dense, body["joint_names"])
    new_targets = [np.einsum('ij,ijk->ik', bary, body["targets"][k][corners])
                   for k in range(min(len(body["targets"]), len(gtargets)))]
    # A chest morph must not reach a garment that ends at the waistband: the shorts are dominant in
    # Hips/legs, and the barycentric copy of the skin delta would otherwise carry a few millimetres
    # of chest growth into their top edge. Only vertices the chest actually owns keep that delta.
    dominant = np.array([body["joint_names"][int(j)] for j in np.argmax(dense, axis=1)])
    chest_owned = np.isin(dominant, ["Chest", "Neck", "Head"])
    for k, name in enumerate(body["morph_names"]):
        if name == "ChestVolume" and k < len(new_targets):
            new_targets[k][~chest_owned] = 0.0
        elif name == "HeadScale" and k < len(new_targets):
            # No garment covers the skull; a neck seam that inherits head growth tears the collar.
            new_targets[k][:] = 0.0
    # The runtime measures the radial direction in the horizontal plane (delta . (x, z)) and forbids
    # any inward component: a waistband must never be pulled into the waist. Project that component
    # out of every delta, leaving the tangential and outward parts untouched.
    def strip_noise(delta):
        radius2 = new_pos[:, 0] ** 2 + new_pos[:, 2] ** 2
        radial = delta[:, 0] * new_pos[:, 0] + delta[:, 2] * new_pos[:, 2]
        small = (radial < 0.0) & (radius2 > 1e-9)
        delta[small, 0] -= radial[small] / radius2[small] * new_pos[small, 0]
        delta[small, 2] -= radial[small] / radius2[small] * new_pos[small, 2]

    for delta in new_targets:
        strip_noise(delta)

    morph_checks = {}
    for k, delta in enumerate(new_targets):
        body_pos_k = body["positions"] + body["targets"][k]
        s = new_pos + delta
        cleared = s if body["morph_names"][k] == "HeadScale" else clear_to_hull(
            s, body, offset, body_positions=body_pos_k)
        delta += cleared - s
        s = cleared
        d = closest_on_surface(s, body_pos_k, body["faces"], body["normals"])
        ins = inside_parity(s, body_pos_k, body["faces"])
        signed = np.where(ins, -np.abs(d), np.abs(d))
        morph_checks[body["morph_names"][k]] = {
            "min_mm": round(float(signed.min()) * 1000, 2),
            "inside": int((ins & (np.abs(d) > 0.0005)).sum())}

    for delta in new_targets:
        strip_noise(delta)

    bind_gap = closest_on_surface(new_pos, body["positions"], body["faces"], body["normals"])
    bind_inside = inside_parity(new_pos, body["positions"], body["faces"])
    clear = np.where(bind_inside, -np.abs(bind_gap), np.abs(bind_gap))
    report = {
        "vertices": int(len(new_pos)),
        "offset_mm": round(offset * 1000, 2),
        "snap_mm": {"min": round(float(snap.min()) * 1000, 2),
                    "median": round(float(np.median(snap)) * 1000, 2),
                    "max": round(float(snap.max()) * 1000, 2)},
        "max_snap_over_limit": int((snap > MAX_SNAP).sum()),
        "collapsed_triangles": int((gfaces[:, 0] == gfaces[:, 1]).sum()),
        "lifted_vertices": lifted,
        "relaxation": {"iterations": 18, "welded_vertices": int(n_welded)},
        "bones_used": sorted({body["joint_names"][int(j)] for j, w in zip(skin[0].ravel(), skin[1].ravel()) if w > 0}),
        "clearance_mm": {"min": round(float(clear.min()) * 1000, 2),
                         "median": round(float(np.median(clear)) * 1000, 2),
                         "max": round(float(clear.max()) * 1000, 2)},
        "inside_bind": int((bind_inside & (np.abs(bind_gap) > 0.0005)).sum()),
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
