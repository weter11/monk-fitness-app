"""Fair the compression garment's open boundary hems.

The compression set comes out of MPFB's decimated garment meshes with sawtooth
hem boundaries, collapsed strap shoulders and a handful of decimation pinholes.
This stage works on the exported GLB in four passes:

  1. Short-edge cleanups along the boundary (and tiny sliver triangles on the
     trim) collapse micro-spurs and free the triangle budget spent later.
  2. Decimation pinholes (small closed boundary loops that are not the centre
     crotch bridge) are triangulated shut.
  3. Open hem chains are faired with tangential Laplacian smoothing: each move
     is projected onto the body tangent plane and then re-seated on the body
     offset surface at >= 4 mm normal clearance (6 mm in the documented acute
     creases), rejecting any step that would break standing/full-body
     clearance.  The 1-ring of interior vertices is relaxed the same way.
  4. Border sliver triangles are flipped in place and over-long hem edges are
     split, staying inside the 3,000-triangle compression budget.  Skin
     weights are then re-transferred barycentrically from the closest body
     triangles plus the 0.15 Laplacian smoothing.

Run with --apply to rewrite the appearance GLB.
"""

from __future__ import annotations

import argparse
import sys
from collections import defaultdict
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "qa"))
sys.path.insert(0, str(HERE))

import measure_garment as mg  # noqa: E402
import dynamic_garment_fix as dgf  # noqa: E402

BASE_CLEARANCE = dgf.BASE_CLEARANCE
ACUTE_CLEARANCE = dgf.ACUTE_CLEARANCE
MAX_REACH = dgf.MAX_REACH
MODE = "compression"

CLUSTER_TOL = 0.0005       # 0.5 mm: UV seam copies and decimation micro-duplicates
SHORT_BOUNDARY_EDGE = 0.0025
SHORT_BORDER_SLIVER = 0.004
LONG_BOUNDARY_EDGE = 0.030
SMOOTH_ITERS = 15
SMOOTH_LAMBDA = 0.5
INTERIOR_ITERS = 3
INTERIOR_LAMBDA = 0.30
PINHOLE_MAX_VERTS = 10
CROTCH_BOX = (0.02, 0.83, 0.87)  # |x| half-width, y range: documented crotch bridge



def boundary_map(faces):
    """Return edge->faces map and undirected boundary edges (face count == 1)."""
    ed = defaultdict(list)
    for fi, (a, b, c) in enumerate(faces):
        a, b, c = int(a), int(b), int(c)
        for u, v in ((a, b), (b, c), (c, a)):
            ed[(min(u, v), max(u, v))].append(fi)
    bnd = [e for e, fs in ed.items() if len(fs) == 1]
    return ed, bnd


def cluster_positions(pos, tol):
    """Canonical clusters for near-coincident vertices (brute force, N ~ 1.8k)."""
    n = len(pos)
    d2 = ((pos[:, None, :] - pos[None, :, :]) ** 2).sum(-1)
    parent = np.arange(n)

    def find(x):
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    ii, jj = np.where(np.triu(d2 < tol * tol, 1))
    for a, b in zip(ii, jj):
        ra, rb = find(int(a)), find(int(b))
        if ra != rb:
            parent[ra] = rb
    roots = np.array([find(i) for i in range(n)])
    _, inv = np.unique(roots, return_inverse=True)
    return inv


def crotch_bridge_vertices(pos, faces):
    """Raw vertex ids of the documented tiny centre-crotch bridge loop."""
    out = set()
    loops, _ = oriented_boundary_loops(faces)
    for chain, ok in loops:
        if not ok:
            continue
        ids = chain[:-1] if chain[0] == chain[-1] else chain
        if len(ids) >= 3 and is_crotch_bridge(pos, ids):
            out.update(int(x) for x in ids)
    return out


def fix_inward_morph_targets(arrays, verbose=True):
    """Keep every morph target delta outward (AppearanceAssetTest invariant)."""
    pos = arrays["pos"]
    x = pos[:, 0]
    z = pos[:, 2]
    r2 = x * x + z * z
    fixed = 0
    for t in arrays["targets"]:
        radial = t[:, 0] * x + t[:, 2] * z
        bad = radial < -1e-6
        if not bad.any():
            continue
        need = (1e-5 - radial[bad]) / np.maximum(r2[bad], 1e-9)
        t[bad, 0] += need * x[bad]
        t[bad, 2] += need * z[bad]
        fixed += int(bad.sum())
    if verbose and fixed:
        print(f"  morph targets: nudged {fixed} inward vertex deltas outward")
    return arrays, fixed


def oriented_boundary_loops(faces):
    """Trace boundary loops with consistent face winding (handles pinches).

    A boundary-directed half-edge (u, v) lies in exactly one face; crossing the
    face fan around v yields the next boundary half-edge.  This keeps loops
    separate at self-touching pinch vertices.  Returns (loops, failures).
    """
    directed = defaultdict(list)
    for fi, (a, b, c) in enumerate(faces):
        a, b, c = int(a), int(b), int(c)
        for u, v in ((a, b), (b, c), (c, a)):
            directed[(u, v)].append(fi)
    bnd = [e for e, fs in directed.items() if len(fs) == 1 and (e[1], e[0]) not in directed]

    def next_boundary(u, v):
        for _ in range(64):
            fs = directed.get((u, v))
            if not fs:
                return None
            f = faces[fs[0]]
            i = int(np.where(f == u)[0][0])
            if int(f[(i + 1) % 3]) != v:
                return None
            w = int(f[(i + 2) % 3])
            if (w, v) not in directed:
                return v, w
            u, v = w, v
        return None

    seen = set()
    loops = []
    failures = 0
    for e in bnd:
        if e in seen:
            continue
        chain = [e[0]]
        cur = e
        seen.add(cur)
        ok = True
        while True:
            ne = next_boundary(*cur)
            if ne is None:
                failures += 1
                ok = False
                break
            if ne in seen:
                chain.append(ne[0])
                break
            seen.add(ne)
            cur = ne
            chain.append(cur[0])
        loops.append((chain, ok))
    return loops, failures


def is_crotch_bridge(pos, ids):
    pts = pos[ids]
    ctr = pts.mean(axis=0)
    return (len(ids) <= PINHOLE_MAX_VERTS and ctr[1] < 0.90 and
            abs(ctr[0]) < CROTCH_BOX[0] and ctr[2] < 0.0)


def in_crotch_box(p):
    return (abs(p[0]) <= CROTCH_BOX[0] and CROTCH_BOX[1] <= p[1] <= CROTCH_BOX[2]
            and -0.035 <= p[2] <= -0.010)


def boundary_hem_edges(faces, inv):
    """Boundary edges on canonical positions, dropping zero-width seam cracks.

    A seam crack shows up as two boundary edges with the same canonical
    endpoint pair; both are dropped (geometrically they are interior seams).
    """
    _, bnd = boundary_map(faces)
    counts = defaultdict(int)
    for u, v in bnd:
        cu, cv = int(inv[u]), int(inv[v])
        if cu == cv:
            continue
        counts[(min(cu, cv), max(cu, cv))] += 1
    return [e for e, c in counts.items() if c == 1]


def loop_turns(P, adj, exclude=()):
    turns = []
    lengths = []
    for v in adj:
        if v in exclude:
            continue
        nb = [x for x in adj[v] if x not in exclude]
        if len(nb) != 2:
            continue
        a, b = nb
        e1 = P[v] - P[a]
        e2 = P[b] - P[v]
        n1 = np.linalg.norm(e1)
        n2 = np.linalg.norm(e2)
        if n1 < 1e-9 or n2 < 1e-9:
            continue
        turns.append(np.degrees(np.arccos(np.clip(np.dot(e1, e2) / (n1 * n2), -1.0, 1.0))))
        lengths.extend((n1, n2))
    return np.array(turns), np.array(lengths)


def report_turns(P, adj, exclude, label):
    t, el = loop_turns(P, adj, exclude)
    if not len(t):
        print(f"  {label}: no degree-2 hem vertices")
        return
    print(
        f"  {label}: turn med {np.median(t):.1f} p90 {np.percentile(t, 90):.1f} "
        f"p95 {np.percentile(t, 95):.1f} max {t.max():.0f} deg "
        f"(>35 {int((t > 35).sum())}, >60 {int((t > 60).sum())}, >90 {int((t > 90).sum())}) | "
        f"edge med {np.median(el) * 1000:.1f} max {el.max() * 1000:.1f} mm (n={len(t)})"
    )



def face_normals(pos, faces):
    a = pos[faces[:, 0]]
    b = pos[faces[:, 1]]
    c = pos[faces[:, 2]]
    n = np.cross(b - a, c - a)
    ln = np.linalg.norm(n, axis=1, keepdims=True)
    return n / np.maximum(ln, 1e-12), 0.5 * ln[:, 0]


def compact_arrays(arrays, alive=None):
    """Drop unused/dead vertices and remap faces."""
    faces = arrays["faces"]
    used = np.zeros(len(arrays["pos"]), bool)
    used[faces.ravel()] = True
    if alive is not None:
        used &= alive
    remap = np.full(len(arrays["pos"]), -1, dtype=np.int64)
    remap[used] = np.arange(int(used.sum()))
    out = dict(arrays)
    out["pos"] = arrays["pos"][used]
    out["nrm"] = arrays["nrm"][used]
    if arrays.get("uv") is not None:
        out["uv"] = arrays["uv"][used]
    if arrays.get("tan") is not None:
        out["tan"] = arrays["tan"][used]
    if arrays.get("color") is not None:
        out["color"] = arrays["color"][used]
    out["dense"] = arrays["dense"][used]
    out["targets"] = [t[used] for t in arrays["targets"]]
    out["faces"] = remap[faces]
    return out


def collapse_edge(arrays, alive, u, v, new_pos, canon_single):
    """Collapse edge (u,v) into u; returns True on success."""
    pos = arrays["pos"]
    faces = arrays["faces"]
    u, v = int(u), int(v)
    if not (alive[u] and alive[v]):
        return False
    has_uv = ((faces[:, 0] == u) | (faces[:, 1] == u) | (faces[:, 2] == u)) & \
             ((faces[:, 0] == v) | (faces[:, 1] == v) | (faces[:, 2] == v))
    uv_faces = np.flatnonzero(has_uv)
    if len(uv_faces) not in (1, 2):
        return False
    # A boundary-edge collapse must not pinch the boundary loop into a new
    # closed hole: refuse when the endpoints already share a boundary neighbour.
    if len(uv_faces) == 1:
        _, bnd_here = boundary_map(faces)
        badj = defaultdict(set)
        for a, b in bnd_here:
            badj[int(a)].add(int(b))
            badj[int(b)].add(int(a))
        if (badj[u] & badj[v]) - {u, v}:
            return False
    # Link condition: common neighbours are exactly the opposite vertices.
    nu = set()
    nv = set()
    for f in faces:
        if u in f:
            nu.update(int(x) for x in f if x != u)
        if v in f:
            nv.update(int(x) for x in f if x != v)
    nu.discard(v)
    nv.discard(u)
    common = nu & nv
    opp = set()
    for fi in uv_faces:
        opp.update(int(x) for x in faces[fi] if x not in (u, v))
    if common != opp:
        return False
    # Test face quality after replacing v by u at new_pos.
    old_n, old_area = face_normals(pos, faces)
    p2 = pos.copy()
    p2[u] = new_pos
    touched = set(np.flatnonzero((faces == u).any(1)).tolist()) | \
              set(np.flatnonzero((faces == v).any(1)).tolist())
    new_faces = faces.copy()
    new_faces[new_faces == v] = u
    keep = []
    for fi in range(len(new_faces)):
        f = new_faces[fi]
        if f[0] == f[1] or f[1] == f[2] or f[0] == f[2]:
            if fi not in touched:
                return False
            continue
        keep.append(fi)
    # Reject duplicate faces created by the collapse (existing duplicates
    # elsewhere in the decimated mesh are allowed to remain).
    key_of = lambda f: tuple(sorted(map(int, f)))
    untouched = {key_of(new_faces[fi]) for fi in keep if fi not in touched}
    seen_touched = set()
    for fi in keep:
        if fi not in touched:
            continue
        key = key_of(new_faces[fi])
        if key in untouched or key in seen_touched:
            return False
        seen_touched.add(key)
    # Check touched faces for flips / degeneracy.
    new_n, new_area = face_normals(p2, new_faces)
    for fi in keep:
        if fi not in touched:
            continue
        if new_area[fi] < 1e-11:
            return False
        if float(np.dot(old_n[fi], new_n[fi])) < 0.2:
            return False
    # Commit.
    old = arrays["pos"][v]
    arrays["pos"][u] = new_pos
    for key in ("nrm", "dense"):
        arrays[key][u] = 0.5 * (arrays[key][u] + arrays[key][v])
    if arrays.get("uv") is not None:
        arrays["uv"][u] = 0.5 * (arrays["uv"][u] + arrays["uv"][v])
    if arrays.get("tan") is not None:
        arrays["tan"][u] = 0.5 * (arrays["tan"][u] + arrays["tan"][v])
    if arrays.get("color") is not None:
        arrays["color"][u] = 0.5 * (arrays["color"][u] + arrays["color"][v])
    for k in range(len(arrays["targets"])):
        arrays["targets"][k][u] = 0.5 * (arrays["targets"][k][u] + arrays["targets"][k][v])
    arrays["faces"] = new_faces[np.array(keep, dtype=np.int64)]
    alive[v] = False
    return True


def collapse_short_edges(surface, stand, full, arrays, inv, verbose=True):
    """Collapse micro boundary spurs and tiny interior sliver edges."""
    alive = np.ones(len(arrays["pos"]), bool)
    counts = np.bincount(inv, minlength=int(inv.max()) + 1)
    canon_single = counts[inv] == 1
    collapsed = 0

    # Micro spurs on the trim are collapsed first; each also frees a triangle.
    for _round in range(80):
        _, bnd = boundary_map(arrays["faces"])
        cand = []
        for u, v in bnd:
            if not (alive[u] and alive[v]):
                continue
            d = np.linalg.norm(arrays["pos"][u] - arrays["pos"][v])
            if d < SHORT_BOUNDARY_EDGE:
                cand.append((d, u, v))
        if not cand:
            break
        cand.sort()
        changed = False
        for d, u, v in cand:
            mid = 0.5 * (arrays["pos"][u] + arrays["pos"][v])
            # Never collapse the boundary inward: keep at least the thinner
            # endpoint's standoff from the body.
            _, _, near, s_uv, _ = surface.project(np.stack([arrays["pos"][u], arrays["pos"][v]]))
            s_mid = surface.project(mid[None, :])[3][0]
            floor = min(s_uv[0], s_uv[1])
            if s_mid < floor:
                cl, b, nr, _, _ = surface.project(mid[None, :])
                mid = cl[0] + surface.normals_at(nr, b)[0] * floor
            if collapse_edge(arrays, alive, u, v, mid, canon_single):
                collapsed += 1
                changed = True
                break
        if not changed:
            break

    # Interior sliver edges away from the trim free the budget used by the later splits.
    freed = 0
    for _round in range(80):
        ed, bnd = boundary_map(arrays["faces"])
        bverts = {int(x) for e in bnd for x in e}
        fn, fa = face_normals(arrays["pos"], arrays["faces"])
        cand = []
        for fi, f in enumerate(arrays["faces"]):
            if fa[fi] <= 1e-10:
                continue
            e = np.stack([f, np.roll(f, -1)], axis=1)
            lens = np.linalg.norm(arrays["pos"][e[:, 0]] - arrays["pos"][e[:, 1]], axis=1)
            ratio = lens.min() / max(lens.max(), 1e-12)
            if ratio > 0.1:
                continue
            k = int(np.argmin(lens))
            u, v = int(e[k, 0]), int(e[k, 1])
            key = (min(u, v), max(u, v))
            if len(ed[key]) != 2 or u in bverts or v in bverts:
                continue
            if not (canon_single[u] and canon_single[v]):
                continue
            if lens[k] > SHORT_BORDER_SLIVER:
                continue
            cand.append((lens[k], u, v))
        if not cand:
            break
        cand.sort()
        changed = False
        for d, u, v in cand:
            if collapse_edge(arrays, alive, u, v, 0.5 * (arrays["pos"][u] + arrays["pos"][v]), canon_single):
                collapsed += 1
                freed += 2
                changed = True
                break
        if not changed:
            break
    arrays = compact_arrays(arrays, alive)
    if verbose:
        print(f"  edge collapses: {collapsed} (interior slivers freed ~{freed} tris)")
    return arrays, collapsed


def ear_clip_fill(pos, ids):
    """Triangulate a small 3D boundary loop; returns faces or None."""
    pts = pos[ids]
    nrm = np.zeros(3)
    for k in range(len(ids)):
        a, b = pts[k], pts[(k + 1) % len(ids)]
        nrm += np.cross(a, b)
    ln = np.linalg.norm(nrm)
    if ln < 1e-14:
        return None
    nrm /= ln
    ref = np.array([1.0, 0.0, 0.0])
    if abs(np.dot(ref, nrm)) > 0.9:
        ref = np.array([0.0, 1.0, 0.0])
    u_ax = np.cross(nrm, ref)
    u_ax /= np.linalg.norm(u_ax)
    v_ax = np.cross(nrm, u_ax)
    p2 = np.stack([(pts - pts.mean(0)) @ u_ax, (pts - pts.mean(0)) @ v_ax], axis=1)
    idx = list(range(len(ids)))
    out = []
    guard = 0
    while len(idx) > 3 and guard < 200:
        guard += 1
        ear = False
        for k in range(len(idx)):
            i0, i1, i2 = idx[(k - 1) % len(idx)], idx[k], idx[(k + 1) % len(idx)]
            a, b, c = p2[i0], p2[i1], p2[i2]
            cross = (b[0] - a[0]) * (c[1] - b[1]) - (b[1] - a[1]) * (c[0] - b[0])
            if cross <= 1e-12:
                continue
            inside = False
            for j in idx:
                if j in (i0, i1, i2):
                    continue
                p = p2[j]
                d1 = (b[0] - a[0]) * (p[1] - a[1]) - (b[1] - a[1]) * (p[0] - a[0])
                d2 = (c[0] - b[0]) * (p[1] - b[1]) - (c[1] - b[1]) * (p[0] - b[0])
                d3 = (a[0] - c[0]) * (p[1] - c[1]) - (a[1] - c[1]) * (p[0] - c[0])
                if d1 >= -1e-12 and d2 >= -1e-12 and d3 >= -1e-12:
                    inside = True
                    break
            if inside:
                continue
            out.append((int(ids[i0]), int(ids[i2]), int(ids[i1])))
            idx.pop(k)
            ear = True
            break
        if not ear:
            return None
    if len(idx) == 3:
        out.append((int(ids[idx[0]]), int(ids[idx[2]]), int(ids[idx[1]])))
        return out
    return None


def _raw_cycle_from_canon(cyc, ce, inv, pos):
    raw = []
    for i in range(len(cyc)):
        cu, cv = cyc[i], cyc[(i + 1) % len(cyc)]
        key = (min(cu, cv), max(cu, cv))
        if len(ce.get(key, [])) != 1:
            return None
        u, v = ce[key][0]
        if int(inv[u]) == cu and int(inv[v]) == cv:
            a, b = u, v
        elif int(inv[u]) == cv and int(inv[v]) == cu:
            a, b = v, u
        else:
            return None
        if i == 0:
            raw = [a, b]
        else:
            if raw[-1] != a:
                return None
            raw.append(b)
    if raw[0] != raw[-1]:
        return None
    ids = raw[:-1]
    if len(ids) < 3 or len(set(ids)) != len(ids):
        return None
    return ids


def fill_hem_eye_holes(surface, arrays, inv, verbose=True):
    """Fill small closed pockets exposed by seam-crack removal and pinch petals."""
    pos = arrays["pos"]
    _, bnd = boundary_map(arrays["faces"])
    ce = defaultdict(list)
    for u, v in bnd:
        cu, cv = int(inv[u]), int(inv[v])
        if cu == cv:
            continue
        ce[(min(cu, cv), max(cu, cv))].append((int(u), int(v)))
    hem = [e for e, lst in ce.items() if len(lst) == 1]
    adj = defaultdict(set)
    for u, v in hem:
        adj[u].add(v)
        adj[v].add(u)

    cycles = []
    # Isolated small closed loops.
    seen = set()
    for s in list(adj):
        if s in seen:
            continue
        st = [s]
        seen.add(s)
        comp = []
        while st:
            x = st.pop()
            comp.append(x)
            for y in adj[x]:
                if y not in seen:
                    seen.add(y)
                    st.append(y)
        if not (3 <= len(comp) <= 24):
            continue
        if any(len(adj[v]) != 2 for v in comp):
            continue
        start = comp[0]
        cyc = [start]
        prev, cur = None, start
        while True:
            nxt = [x for x in adj[cur] if x != prev]
            if not nxt or nxt[0] == start:
                break
            prev, cur = cur, nxt[0]
            cyc.append(cur)
        if len(cyc) == len(comp):
            cycles.append(cyc)
    # Small "petal" loops attached to a branch vertex (e.g. a pinhole that
    # touches the main hem at one pinch point).
    tested = set()
    for b in [v for v in adj if len(adj[v]) > 2]:
        for first in list(adj[b]):
            if (min(b, first), max(b, first)) in tested:
                continue
            chain = [b, first]
            edges = [(min(b, first), max(b, first))]
            prev, cur = b, first
            while len(chain) <= 26 and cur != b and len(adj[cur]) == 2:
                nxt = [x for x in adj[cur] if x != prev]
                if not nxt:
                    break
                prev, cur = cur, nxt[0]
                chain.append(cur)
                edges.append((min(prev, cur), max(prev, cur)))
            for e in edges:
                tested.add(e)
            if cur == b and 3 <= len(chain) <= 25:
                cycles.append(chain[:-1])

    new_faces = [tuple(int(x) for x in f) for f in arrays["faces"]]
    added = 0
    filled = 0
    seen_cycles = set()
    for cyc in cycles:
        sig = frozenset((min(cyc[i], cyc[(i + 1) % len(cyc)]),
                         max(cyc[i], cyc[(i + 1) % len(cyc)])) for i in range(len(cyc)))
        if sig in seen_cycles:
            continue
        seen_cycles.add(sig)
        raw_ids = _raw_cycle_from_canon(cyc, ce, inv, pos)
        if raw_ids is None:
            continue
        pts = pos[raw_ids]
        if any(in_crotch_box(pt) for pt in pts):
            continue
        if float(np.linalg.norm(np.roll(pts, -1, axis=0) - pts, axis=1).sum()) > 0.30:
            continue
        tris = ear_clip_fill(pos, raw_ids)
        if not tris:
            continue
        new_faces.extend(tris)
        added += len(tris)
        filled += 1
    arrays["faces"] = np.array(new_faces, dtype=np.int64)
    if verbose:
        print(f"  seam-eye holes filled: {filled} loops, +{added} tris")
    return arrays, filled, added


def fill_pinholes(surface, arrays, verbose=True):
    """Triangulate small closed boundary loops except the crotch bridge."""
    pos = arrays["pos"]
    loops, fails = oriented_boundary_loops(arrays["faces"])
    filled = 0
    added = 0
    new_faces = [tuple(int(x) for x in f) for f in arrays["faces"]]
    for chain, ok in loops:
        if not ok:
            continue
        ids = chain[:-1] if chain[0] == chain[-1] else chain
        if len(ids) < 3 or len(ids) > PINHOLE_MAX_VERTS:
            continue
        if is_crotch_bridge(pos, ids):
            continue
        if len({int(id_) for id_ in ids}) != len(ids):
            continue
        tris = ear_clip_fill(pos, ids)
        if not tris:
            continue
        new_faces.extend(tris)
        added += len(tris)
        filled += 1
    arrays["faces"] = np.array(new_faces, dtype=np.int64)
    if verbose:
        print(f"  pinholes filled: {filled} loops, +{added} tris")
    return arrays, filled, added


def flip_border_slivers(arrays, boundary_verts, verbose=True):
    """Flip interior edges near the hem when the minimum triangle angle rises."""
    pos = arrays["pos"]
    faces = arrays["faces"].copy()

    def min_angle(p0, p1, p2):
        e = np.array([np.linalg.norm(p1 - p0), np.linalg.norm(p2 - p1),
                      np.linalg.norm(p0 - p2)])
        if e.min() < 1e-9:
            return 0.0
        x = np.clip((e[1] ** 2 + e[2] ** 2 - e[0] ** 2) / (2 * e[1] * e[2]), -1, 1)
        y = np.clip((e[0] ** 2 + e[2] ** 2 - e[1] ** 2) / (2 * e[0] * e[2]), -1, 1)
        z = np.clip((e[0] ** 2 + e[1] ** 2 - e[2] ** 2) / (2 * e[0] * e[1]), -1, 1)
        return float(np.degrees(np.arccos(np.array([x, y, z]))).min())

    edge_faces = defaultdict(list)
    for fi, (a, b, c) in enumerate(faces):
        for u, v in ((a, b), (b, c), (c, a)):
            edge_faces[(min(int(u), int(v)), max(int(u), int(v)))].append(fi)
    _, bnd_edges = boundary_map(faces)
    boundary_edge_set = set(bnd_edges)
    edge_set = set(edge_faces.keys())
    flips = 0
    for _ in range(4):
        changed = False
        for (u, v), fs in list(edge_faces.items()):
            if len(fs) != 2:
                continue
            if (min(u, v), max(u, v)) in boundary_edge_set:
                continue
            f1 = faces[fs[0]]
            f2 = faces[fs[1]]
            if u not in f1 or v not in f1 or u not in f2 or v not in f2:
                continue
            a = int([x for x in f1 if x not in (u, v)][0])
            b = int([x for x in f2 if x not in (u, v)][0])
            if a == b:
                continue
            if not any(int(x) in boundary_verts for x in (u, v, a, b)):
                continue
            if len(edge_faces.get((min(a, b), max(a, b)), [])) > 0:
                continue
            before = min(min_angle(pos[f1[0]].astype(float), pos[f1[1]].astype(float), pos[f1[2]].astype(float)),
                         min_angle(pos[f2[0]].astype(float), pos[f2[1]].astype(float), pos[f2[2]].astype(float)))
            if before > 25:
                continue
            new1 = (a, b, u)
            new2 = (a, v, b)
            # Preserve winding: opposite vertices a/b are on opposite sides.
            area1 = 0.5 * np.linalg.norm(np.cross(pos[new1[1]] - pos[new1[0]], pos[new1[2]] - pos[new1[0]]))
            area2 = 0.5 * np.linalg.norm(np.cross(pos[new2[1]] - pos[new2[0]], pos[new2[2]] - pos[new2[0]]))
            area_old = min(0.5 * np.linalg.norm(np.cross(pos[f1[1]] - pos[f1[0]], pos[f1[2]] - pos[f1[0]])),
                           0.5 * np.linalg.norm(np.cross(pos[f2[1]] - pos[f2[0]], pos[f2[2]] - pos[f2[0]])))
            if min(area1, area2) < max(area_old, 1e-8):
                continue
            area_f1 = 0.5 * np.linalg.norm(np.cross(pos[f1[1]] - pos[f1[0]], pos[f1[2]] - pos[f1[0]]))
            area_f2 = 0.5 * np.linalg.norm(np.cross(pos[f2[1]] - pos[f2[0]], pos[f2[2]] - pos[f2[0]]))
            if min(area_f1, area_f2) < 1e-8:
                continue
            n_old = np.cross(pos[f1[1]] - pos[f1[0]], pos[f1[2]] - pos[f1[0]]) + \
                    np.cross(pos[f2[1]] - pos[f2[0]], pos[f2[2]] - pos[f2[0]])
            n_new = np.cross(pos[new1[1]] - pos[new1[0]], pos[new1[2]] - pos[new1[0]]) + \
                    np.cross(pos[new2[1]] - pos[new2[0]], pos[new2[2]] - pos[new2[0]])
            if np.linalg.norm(n_new) < 1e-12 or np.dot(n_old, n_new) <= 0:
                continue
            after = min(min_angle(pos[new1[0]].astype(float), pos[new1[1]].astype(float), pos[new1[2]].astype(float)),
                        min_angle(pos[new2[0]].astype(float), pos[new2[1]].astype(float), pos[new2[2]].astype(float)))
            if after <= before + 3.0:
                continue
            # Apply flip if the new edge does not exist elsewhere.
            faces[fs[0]] = new1
            faces[fs[1]] = new2
            edge_faces[(min(a, b), max(a, b))] = [fs[0], fs[1]]
            edge_faces[(u, v)] = []
            flips += 1
            changed = True
        if not changed:
            break
    arrays["faces"] = faces
    if verbose:
        print(f"  border edge flips: {flips}")
    return arrays, flips


def enforce_bind_floor(surface, pts, floor):
    """Push points along the body normal until signed clearance >= floor."""
    out = pts.copy()
    for _ in range(4):
        cl, b, near, signed, dist = surface.project(out)
        low = signed < floor + 0.0002
        if not low.any():
            break
        nrm = surface.normals_at(near, b)
        out[low] += nrm[low] * (floor[low] - signed[low] + 0.0004)[:, None]
    return out


def split_long_boundary_edges(surface, stand, full, arrays, budget, exclude_raw, hem_counts, inv,
                              verbose=True):
    """Split over-long hem edges, inserting projected midpoint vertices."""
    pos = arrays["pos"]
    faces = arrays["faces"]
    added = 0
    attempts = 0
    inv = inv.copy()
    while len(arrays["faces"]) < budget and attempts < 300:
        attempts += 1
        ed, bnd = boundary_map(arrays["faces"])
        cand = []
        for u, v in bnd:
            if u in exclude_raw or v in exclude_raw:
                continue
            cu, cv = int(inv[u]), int(inv[v])
            if cu == cv:
                continue
            if hem_counts.get((min(cu, cv), max(cu, cv)), 0) != 1:
                continue  # seam crack, not an open hem edge
            d = np.linalg.norm(pos[u] - pos[v])
            if d > LONG_BOUNDARY_EDGE:
                cand.append((d, u, v))
        if not cand:
            break
        cand.sort(reverse=True)
        split_done = False
        for d, u, v in cand:
            mid = 0.5 * (pos[u] + pos[v])
            cl, bary, near, signed, _ = surface.project(mid[None, :])
            nrm = surface.normals_at(near, bary)[0]
            dom = surface.dominant_names(surface.dense_weights_at(near, bary))
            base = dgf.target_clearance(dom, cl, MODE)[0]
            _, _b_uv, _n_uv, s_uv, _ = surface.project(np.stack([pos[u], pos[v]]))
            clear = max(base, 0.5 * (s_uv[0] + s_uv[1]))
            pm = cl[0] + nrm * clear
            pm = enforce_bind_floor(surface, pm[None, :], np.array([base]))[0]
            # Never let the inserted midpoint jump across a lobe.
            if np.linalg.norm(pm - mid) > min(0.012, 0.35 * d):
                continue
            if surface.project(pm[None, :])[3][0] < base - 0.0002:
                continue
            if stand.project(pm[None, :])[3][0] < BASE_CLEARANCE - 0.0002:
                continue
            if full.project(pm[None, :])[3][0] < 0.0011:
                continue
            # Find the single face using edge (u, v) and split it.
            fs = ed[(min(u, v), max(u, v))]
            if len(fs) != 1:
                continue
            fi = fs[0]
            f = [int(x) for x in faces[fi]]
            a_old, b_old, c_old = pos[f[0]], pos[f[1]], pos[f[2]]
            old_area = 0.5 * np.linalg.norm(np.cross(b_old - a_old, c_old - a_old))
            if old_area < 1e-8:
                continue  # never split degenerate seam-stitch faces
            k = None
            for i in range(3):
                a, b = f[i], f[(i + 1) % 3]
                if (a, b) == (u, v) or (a, b) == (v, u):
                    k = i
                    break
            if k is None:
                continue
            x, y, z = f[k], f[(k + 1) % 3], f[(k + 2) % 3]
            area1 = 0.5 * np.linalg.norm(np.cross(pm - pos[x], pos[z] - pos[x]))
            area2 = 0.5 * np.linalg.norm(np.cross(pos[y] - pm, pos[z] - pm))
            if min(area1, area2) < 0.2 * old_area:
                continue
            m = len(pos)
            cu, cv = int(inv[u]), int(inv[v])
            hem_counts[(min(cu, cv), max(cu, cv))] = 0
            new_can = int(inv.max()) + 1
            inv = np.append(inv, new_can)
            hem_counts[(min(cu, new_can), max(cu, new_can))] = 1
            hem_counts[(min(cv, new_can), max(cv, new_can))] = 1
            arrays["pos"] = np.vstack([arrays["pos"], pm[None, :]])
            arrays["nrm"] = np.vstack([arrays["nrm"], 0.5 * (arrays["nrm"][u] + arrays["nrm"][v])])
            if arrays.get("uv") is not None:
                arrays["uv"] = np.vstack([arrays["uv"], 0.5 * (arrays["uv"][u] + arrays["uv"][v])])
            if arrays.get("tan") is not None:
                arrays["tan"] = np.vstack([arrays["tan"], 0.5 * (arrays["tan"][u] + arrays["tan"][v])])
            if arrays.get("color") is not None:
                arrays["color"] = np.vstack([arrays["color"], 0.5 * (arrays["color"][u] + arrays["color"][v])])
            arrays["dense"] = np.vstack([arrays["dense"], 0.5 * (arrays["dense"][u] + arrays["dense"][v])])
            arrays["targets"] = [np.vstack([t, 0.5 * (t[u] + t[v])[None, :]]) for t in arrays["targets"]]
            faces = np.delete(faces, fi, axis=0)
            faces = np.vstack([faces, [[x, m, z], [m, y, z]]])
            arrays["faces"] = faces
            pos = arrays["pos"]
            added += 1
            split_done = True
            break
        if not split_done:
            break
        if added > 80:
            break
    arrays["faces"] = np.array(arrays["faces"], dtype=np.int64)
    if verbose:
        print(f"  boundary edges split: {added} (+{added} tris)")
    return arrays, inv, added



def body_info(surface, pts):
    closest, bary, nearest, signed, dist = surface.project(pts)
    nrm = surface.normals_at(nearest, bary)
    return closest, nrm, signed, dist, bary, nearest


def smooth_stage(surface, stand, full, arrays, inv, verbose=True, iters=SMOOTH_ITERS,
                 interior_iters=INTERIOR_ITERS):
    """Tangential boundary smoothing + 1-ring relax with clearance rejection."""
    P = np.zeros((int(inv.max()) + 1, 3))
    cnt = np.bincount(inv, minlength=len(P)).astype(float)
    np.add.at(P, inv, arrays["pos"])
    P /= np.maximum(cnt[:, None], 1)
    P_start = P.copy()

    # The documented crotch bridge loop plus its hem attachment (all vertices
    # inside the small centre-crotch box) are left as they are.
    crotch_raw = set()
    loops, _fails = oriented_boundary_loops(arrays["faces"])
    for chain, ok in loops:
        if not ok:
            continue
        ids = chain[:-1] if chain[0] == chain[-1] else chain
        if len(ids) >= 3 and is_crotch_bridge(arrays["pos"], ids):
            crotch_raw.update(int(x) for x in ids)
    for i, p in enumerate(arrays["pos"]):
        if in_crotch_box(p):
            crotch_raw.add(i)
    exclude = set(int(inv[i]) for i in crotch_raw)

    # Hem adjacency graph on canonical vertices.
    hem = boundary_hem_edges(arrays["faces"], inv)
    adj = defaultdict(set)
    for u, v in hem:
        adj[u].add(v)
        adj[v].add(u)
    bverts = np.array(sorted(v for v in adj if v not in exclude))
    bset = set(int(x) for x in bverts)
    idxmap = {int(v): i for i, v in enumerate(bverts)}
    nbr_idx = [
        np.array([idxmap[int(x)] for x in adj[int(v)] if int(x) in idxmap], dtype=int)
        for v in bverts
    ]

    # Per-vertex clearance floors and current standoff.
    cl0, nr0, sb0, db0, bary0, near0 = body_info(surface, P[bverts])
    dom0 = surface.dominant_names(surface.dense_weights_at(near0, bary0))
    base = dgf.target_clearance(dom0, cl0, MODE)
    P[bverts] = enforce_bind_floor(surface, P[bverts], base)
    cl0, nr0, sb0, db0, bary0, near0 = body_info(surface, P[bverts])
    ss0 = stand.project(P[bverts])[3]
    sf0 = full.project(P[bverts])[3]
    d = np.maximum(sb0, base)
    floor_stand = np.maximum(ss0, base)
    floor_full = np.maximum(sf0, 0.0012)
    floor_bind = base.copy()
    if verbose:
        print(
            f"  boundary verts: {len(bverts)} (excluded {len(exclude)} crotch-bridge verts) | "
            f"bind floor max {base.max() * 1000:.1f} mm, min signed {sb0.min() * 1000:.2f} mm"
        )
    report_turns(P, adj, exclude, "before")

    def constrained_move(cand, idxs):
        cand = enforce_bind_floor(surface, cand, floor_bind[idxs])
        cl, b, near, sd, di = surface.project(cand)
        nrm = surface.normals_at(near, b)
        proj = cl + nrm * d[idxs][:, None]
        sb = surface.project(proj)[3]
        ss = stand.project(proj)[3]
        sf = full.project(proj)[3]
        ok = ((sb >= floor_bind[idxs] - 0.0001) &
              (ss >= floor_stand[idxs] - 0.0008) &
              (sf >= floor_full[idxs] - 0.0005))
        return proj, ok

    for it in range(iters):
        if len(bverts) == 0:
            break
        target = np.array([P[bverts[nbr_idx[i]]].mean(axis=0) for i in range(len(bverts))])
        disp = target - P[bverts]
        cl, b, near, sd, di = surface.project(P[bverts])
        nrm = surface.normals_at(near, b)
        disp_t = disp - (disp * nrm).sum(1, keepdims=True) * nrm
        accepted = np.zeros(len(bverts), bool)
        acc_frac = np.ones(len(bverts))
        cand1, ok1 = constrained_move(P[bverts] + SMOOTH_LAMBDA * disp_t, np.arange(len(bverts)))
        cand2, ok2 = constrained_move(P[bverts] + 0.25 * SMOOTH_LAMBDA * disp_t, np.arange(len(bverts)))
        newP = P[bverts].copy()
        newP[ok1] = cand1[ok1]
        newP[~ok1 & ok2] = cand2[~ok1 & ok2]
        accepted = ok1 | ok2
        P[bverts] = newP
        if verbose and it in (0, 3, 7, iters - 1):
            report_turns(P, adj, exclude, f"iter {it + 1} (moved {int(accepted.sum())}/{len(bverts)})")

    # 1-ring interior relaxation.
    # Canonical mesh neighbour sets from faces.
    nbrs = defaultdict(set)
    for a, b, c in arrays["faces"]:
        ca, cb, cc = int(inv[a]), int(inv[b]), int(inv[c])
        for u, v in ((ca, cb), (cb, cc), (cc, ca)):
            if u != v:
                nbrs[u].add(v)
                nbrs[v].add(u)
    interior = sorted({int(x) for v in bverts for x in nbrs[int(v)]
                       if int(x) not in bset and int(x) not in exclude})
    if interior:
        iv = np.array(interior)
        cl_i, nr_i, sb_i, db_i, bary_i, near_i = body_info(surface, P[iv])
        dom_i = surface.dominant_names(surface.dense_weights_at(near_i, bary_i))
        base_i = dgf.target_clearance(dom_i, cl_i, MODE)
        di = np.maximum(sb_i, base_i)
        fs_stand = np.maximum(stand.project(P[iv])[3], base_i)
        fs_full = np.maximum(full.project(P[iv])[3], 0.0012)
        fbind = base_i.copy()
        for it in range(interior_iters):
            target = np.array([P[list(nbrs[int(v)])].mean(axis=0) for v in iv])
            disp = target - P[iv]
            cl, b, near, sd, dist = surface.project(P[iv])
            nrm = surface.normals_at(near, b)
            disp_t = disp - (disp * nrm).sum(1, keepdims=True) * nrm
            cand = P[iv] + INTERIOR_LAMBDA * disp_t
            cand = enforce_bind_floor(surface, cand, fbind)
            cl2, b2, near2, sd2, di2 = surface.project(cand)
            nrm2 = surface.normals_at(near2, b2)
            proj = cl2 + nrm2 * di[:, None]
            sb = surface.project(proj)[3]
            ss = stand.project(proj)[3]
            sf = full.project(proj)[3]
            ok = ((sb >= fbind - 0.0008) & (ss >= fs_stand - 0.0008) & (sf >= fs_full - 0.0005))
            P[iv[ok]] = proj[ok]
        if verbose:
            report_turns(P, adj, exclude, "after 1-ring relax")

    # Write canonical displacement back to raw copies, preserving each copy's
    # sub-cluster offset so near-duplicate slivers do not snap to zero area.
    arrays["pos"] = arrays["pos"] + (P[inv] - P_start[inv])
    return arrays, hem, adj, exclude, crotch_raw



def update_appearance(appearance_path, body_path, garment_name, apply, verbose=True):
    doc_a, blob_a = mg.read_glb(str(appearance_path))
    doc_b, blob_b = mg.read_glb(str(body_path))
    names = [doc_b["nodes"][k].get("name") for k in doc_b["skins"][0]["joints"]]
    mesh = next(m for m in doc_a["meshes"] if m.get("name") == garment_name)
    prim = mesh["primitives"][0]
    arrays = dgf.read_prim_arrays(doc_a, blob_a, prim, names)
    for key in ("pos", "nrm", "uv", "tan", "color", "dense", "faces"):
        if arrays.get(key) is not None:
            arrays[key] = np.array(arrays[key], copy=True)
    arrays["targets"] = [np.array(t, copy=True) for t in arrays["targets"]]
    f0 = len(arrays["faces"])
    v0 = len(arrays["pos"])
    a0 = 0.5 * np.linalg.norm(np.cross(
        arrays["pos"][arrays["faces"][:, 1]] - arrays["pos"][arrays["faces"][:, 0]],
        arrays["pos"][arrays["faces"][:, 2]] - arrays["pos"][arrays["faces"][:, 0]]), axis=1)
    zero0 = int((a0 < 1e-12).sum())
    print(f"{garment_name}: start {v0} verts, {f0} tris, {zero0} degenerate seam triangles")
    assert f0 <= 3000, f"compression garment over budget: {f0}"

    allowed = dgf.COMPRESSION_BONES
    surface = dgf.BodySurface(doc_b, blob_b, names, allowed)
    stand = dgf.BodySurface(doc_b, blob_b, names, allowed, pose_arm_deg=41.1247)
    full = dgf.BodySurface(doc_b, blob_b, names, set(names))

    inv = cluster_positions(arrays["pos"], CLUSTER_TOL)
    arrays, n_col = collapse_short_edges(surface, stand, full, arrays, inv, verbose)
    # Recompute canonical ids after compaction.
    inv = cluster_positions(arrays["pos"], CLUSTER_TOL)
    arrays, n_fill, n_fill_tris = fill_pinholes(surface, arrays, verbose)
    inv = cluster_positions(arrays["pos"], CLUSTER_TOL)
    arrays, n_eye, n_eye_tris = fill_hem_eye_holes(surface, arrays, inv, verbose)
    inv = cluster_positions(arrays["pos"], CLUSTER_TOL)
    if len(arrays["faces"]) > 3000:
        raise RuntimeError(f"pinhole fill over budget: {len(arrays['faces'])}")

    crotch_raw = crotch_bridge_vertices(arrays["pos"], arrays["faces"])

    # Split over-long open hem edges before smoothing (the new midpoints then
    # participate in the tangential fairing pass).
    hem_counts = defaultdict(int)
    _, bnd0 = boundary_map(arrays["faces"])
    for u, v in bnd0:
        cu, cv = int(inv[u]), int(inv[v])
        if cu != cv:
            hem_counts[(min(cu, cv), max(cu, cv))] += 1
    arrays, inv_unused, n_splits = split_long_boundary_edges(
        surface, stand, full, arrays, 3000, crotch_raw, hem_counts, inv, verbose
    )
    inv = cluster_positions(arrays["pos"], CLUSTER_TOL)

    # Flip sliver triangles on the trim before fairing the hem chains.
    _, bnd_now = boundary_map(arrays["faces"])
    boundary_raw = {int(x) for e in bnd_now for x in e}
    arrays, n_flips = flip_border_slivers(arrays, boundary_raw, verbose)
    inv = cluster_positions(arrays["pos"], CLUSTER_TOL)

    arrays, hem0, adj0, exclude, crotch_raw = smooth_stage(
        surface, stand, full, arrays, inv, verbose
    )
    # Smoothing can pull neighbouring hairpins together into new sub-2.5 mm
    # boundary edges; collapse those, then do a short second fairing pass.
    inv = cluster_positions(arrays["pos"], CLUSTER_TOL)
    arrays, n_col2 = collapse_short_edges(surface, stand, full, arrays, inv, verbose)
    inv = cluster_positions(arrays["pos"], CLUSTER_TOL)
    arrays, hem1, adj1, exclude, crotch_raw = smooth_stage(
        surface, stand, full, arrays, inv, verbose, iters=6, interior_iters=2
    )
    arrays["nrm"] = dgf.normalize_rows(arrays["nrm"])
    arrays, n_fixed = fix_inward_morph_targets(arrays, verbose)
    # Recompute canonical ids & clearance report.
    inv = cluster_positions(arrays["pos"], CLUSTER_TOL)
    hem_final = boundary_hem_edges(arrays["faces"], inv)
    adj_final = defaultdict(set)
    for u, v in hem_final:
        adj_final[u].add(v)
        adj_final[v].add(u)
    exclude_final = {int(inv[r]) for r in crotch_raw if r < len(inv)}
    Pcanon = np.zeros((int(inv.max()) + 1, 3))
    cn = np.bincount(inv, minlength=len(Pcanon)).astype(float)
    np.add.at(Pcanon, inv, arrays["pos"])
    Pcanon /= np.maximum(cn[:, None], 1)
    report_turns(Pcanon, adj_final, exclude_final, "after stage 2.1")
    # Weights: barycentric transfer + 0.15 Laplacian smoothing.
    joints, weights, near, n_interior, changed = dgf.transfer_weights(
        surface, arrays, names, MODE, arrays["faces"], None
    )
    # Seam copies at one position must get identical weights or they drift apart
    # under skinning and open slivers along the UV seams.
    inv_w = cluster_positions(arrays["pos"], CLUSTER_TOL)
    n_clusters = int(inv_w.max()) + 1
    dense_w = np.zeros((len(arrays["pos"]), int(joints.max()) + 1))
    for k in range(4):
        np.add.at(dense_w, (np.arange(len(arrays["pos"])), joints[:, k]), weights[:, k])
    sum_w = np.zeros((n_clusters, dense_w.shape[1]))
    np.add.at(sum_w, inv_w, dense_w)
    cnt_w = np.bincount(inv_w, minlength=n_clusters).astype(float)
    mean_w = (sum_w / cnt_w[:, None])[inv_w]
    top = np.argsort(-mean_w, axis=1)[:, :4]
    w_top = np.take_along_axis(mean_w, top, axis=1)
    w_top[w_top < 1e-4] = 0.0
    w_top /= np.maximum(w_top.sum(axis=1, keepdims=True), 1e-12)
    joints = top.astype(joints.dtype)
    weights = w_top.astype(weights.dtype)
    print(f"  weights: {int(near.sum())} near-body transferred, {n_interior} smoothed, {changed} changed, "
          f"seam copies unified")

    # Clearance checks.
    closest, _b, _n, signed, dist = surface.project(arrays["pos"])
    near_mask = dist <= MAX_REACH
    low = int((signed[near_mask] < BASE_CLEARANCE - 0.0005).sum())
    print(f"  clearance: min {signed[near_mask].min() * 1000:.2f} mm, "
          f"p05 {np.percentile(signed[near_mask] * 1000, 5):.2f} mm, {low} below floor")
    _c, _b, _n, s_stand, d_stand = stand.project(arrays["pos"])
    near_s = d_stand <= MAX_REACH
    low_s = int((s_stand[near_s] < BASE_CLEARANCE - 0.0005).sum())
    print(f"  standing clearance: min {s_stand[near_s].min() * 1000:.2f} mm, {low_s} below floor")
    _c, _b, _n, s_full, _d = full.project(arrays["pos"])
    print(f"  full-body clearance: min {s_full.min() * 1000:.2f} mm")

    # Morph target outward check (same invariant as AppearanceAssetTest).
    bad = 0
    for t in arrays["targets"]:
        dx = t[:, 0] * arrays["pos"][:, 0]
        dz = t[:, 2] * arrays["pos"][:, 2]
        bad += int(((dx + dz) < -1e-6).sum())
    print(f"  morph targets: {bad} inward vertices")

    af = 0.5 * np.linalg.norm(np.cross(
        arrays["pos"][arrays["faces"][:, 1]] - arrays["pos"][arrays["faces"][:, 0]],
        arrays["pos"][arrays["faces"][:, 2]] - arrays["pos"][arrays["faces"][:, 0]]), axis=1)
    print(f"  degenerate seam triangles: {zero0} -> {int((af < 1e-12).sum())}")
    print(f"  output: {len(arrays['pos'])} verts, {len(arrays['faces'])} tris "
          f"({len(arrays['faces']) - f0:+d})")

    if not apply:
        print("  dry run (pass --apply to write)")
        return
    if len(arrays["faces"]) > 3000:
        raise RuntimeError("compression triangle budget exceeded")

    bin_bytes = bytearray(blob_a)
    attrs = prim["attributes"]

    def replace_attr(attr_name, array, *, with_minmax=False):
        old_acc = doc_a["accessors"][attrs[attr_name]]
        ct, ty = old_acc["componentType"], old_acc["type"]
        norm = bool(old_acc.get("normalized", False))
        data = dgf.encode_component(array, ct, norm)
        attrs[attr_name] = dgf.append_accessor(doc_a, bin_bytes, data, component_type=ct,
                                               type_=ty, normalized=norm, with_minmax=with_minmax)

    replace_attr("POSITION", arrays["pos"], with_minmax=True)
    replace_attr("NORMAL", arrays["nrm"])
    if "TEXCOORD_0" in attrs:
        replace_attr("TEXCOORD_0", arrays["uv"])
    if "TANGENT" in attrs:
        replace_attr("TANGENT", arrays["tan"])
    if "COLOR_0" in attrs:
        replace_attr("COLOR_0", arrays["color"])
    old_j = doc_a["accessors"][attrs["JOINTS_0"]]
    prim["attributes"]["JOINTS_0"] = dgf.append_accessor(
        doc_a, bin_bytes, joints.astype({5121: np.uint8, 5123: np.uint16}[old_j["componentType"]]),
        component_type=old_j["componentType"], type_="VEC4")
    old_w = doc_a["accessors"][attrs["WEIGHTS_0"]]
    prim["attributes"]["WEIGHTS_0"] = dgf.append_accessor(
        doc_a, bin_bytes, dgf.encode_component(weights, old_w["componentType"],
                                               bool(old_w.get("normalized", False))),
        component_type=old_w["componentType"], type_="VEC4",
        normalized=bool(old_w.get("normalized", False)))
    if "targets" in prim:
        new_targets = []
        for tgt, delta in zip(prim["targets"], arrays["targets"]):
            acc = dgf.append_accessor(doc_a, bin_bytes, delta.astype(np.float32),
                                      component_type=5126, type_="VEC3", with_minmax=True)
            t = dict(tgt)
            t["POSITION"] = acc
            new_targets.append(t)
        prim["targets"] = new_targets
    idx_ct = 5123 if len(arrays["pos"]) <= 65535 else 5125
    idx_dtype = np.uint16 if idx_ct == 5123 else np.uint32
    prim["indices"] = dgf.append_accessor(
        doc_a, bin_bytes, arrays["faces"].astype(idx_dtype).reshape(-1),
        component_type=idx_ct, type_="SCALAR")
    dgf.write_glb(appearance_path, doc_a, bin_bytes)
    check_doc, _ = mg.read_glb(str(appearance_path))
    cm = next(m for m in check_doc["meshes"] if m.get("name") == garment_name)
    cp = cm["primitives"][0]
    v_check = check_doc["accessors"][cp["attributes"]["POSITION"]]["count"]
    t_check = check_doc["accessors"][cp["indices"]]["count"] // 3
    assert v_check == len(arrays["pos"]) and t_check == len(arrays["faces"])
    print(f"  wrote {appearance_path.name}: {v_check} verts, {t_check} tris")


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--appearance", required=True, type=Path)
    ap.add_argument("--body", required=True, type=Path)
    ap.add_argument("--garment", default="Apparel_CompressionSet")
    ap.add_argument("--apply", action="store_true")
    args = ap.parse_args()
    update_appearance(args.appearance, args.body, args.garment, args.apply)


if __name__ == "__main__":
    main()
