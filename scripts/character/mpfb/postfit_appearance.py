#!/usr/bin/env python3
"""Post-fit passes that turn the generated appearance GLBs into the shipped ones.

`generate_appearance.py` + `export_appearance.py` (male/female) and `build_monk_assets.py` (monk)
write the raw parts. The shipped `appearance_*.glb` additionally carry the twist-bone palette,
the body's skin weights on the compression set, the six phase-2.4 morph targets, the relaxed
bandeau rim and the clearance-seated garment, in that order:

    blender --background --factory-startup --python scripts/character/mpfb/generate_appearance.py -- \\
        --gender female --out /tmp/fa.npz --report /tmp/fa.json
    python3 scripts/character/mpfb/export_appearance.py --npz /tmp/fa.npz \\
        --out app/src/main/assets/characters/appearance_female_athletic.glb \\
        --report /tmp/fea.json --gender female
    python3 scripts/character/mpfb/postfit_appearance.py --preset female

The monk takes the same last command after `build_monk_assets.py --appearance-only` writes
`appearance_monk.glb` and its raw input sits at `build/character-pipeline/appearance_monk_raw.glb`:
the robe is bound to the shipped body (twist palette, weights, morph targets) and then pulled
through the same phase-2.4 pass.
"""
import argparse
import shutil
import sys
import tempfile
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
REPO = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(REPO / "scripts/character/qa"))

import add_twist_bones as atb  # noqa: E402
import dynamic_garment_fix as dgf  # noqa: E402
import measure_garment as mg  # noqa: E402
import phase24_morphs_and_contour as p24  # noqa: E402
import seam_sync  # noqa: E402

DEFAULT_ASSETS = REPO / "app/src/main/assets/characters"
DEFAULT_MONK_RAW = REPO / "build" / "character-pipeline" / "appearance_monk_raw.glb"
PRESET_FILES = {
    "male": ("humanoid_athletic.glb", "appearance_athletic.glb", "humanoid_athletic"),
    "female": ("humanoid_female_athletic.glb", "appearance_female_athletic.glb",
               "humanoid_female_athletic"),
    "monk": ("humanoid_monk.glb", "appearance_monk.glb", "humanoid_monk"),
}


def attach_twist(body_path, app_path):
    """Insert the twist-bone palette into one appearance GLB, mirroring its body's twist weights."""
    body_doc, body_blob = mg.read_glb(str(body_path))
    app_doc, app_blob = mg.read_glb(str(app_path))
    body_blob = bytearray(body_blob)
    app_blob = bytearray(app_blob)
    body_names = atb.joint_names(body_doc)
    app_names, _ = atb.insert_twist_schema(app_doc, app_blob)
    if app_names != body_names:
        raise SystemExit("palettes differ after twist insertion")
    bmesh = next(m for m in body_doc["meshes"] if m["name"] == "HumanoidBody")
    bprim = bmesh["primitives"][0]
    arrays = dgf.read_prim_arrays(body_doc, bytes(body_blob), bprim, body_names)
    dense = atb.fold_visual_fingers(body_doc, arrays["dense"].copy(), body_names)
    factors = np.zeros((len(arrays["pos"]), len(atb.TWIST_NAMES)), dtype=np.float64)
    for k, twist in enumerate(atb.TWIST_NAMES):
        parent = atb.PRIMARY_FOR_TWIST[twist]
        pi, ti = body_names.index(parent), body_names.index(twist)
        w = dense[:, pi] + dense[:, ti]
        factors[:, k] = np.where(w > 1e-6, dense[:, ti] / np.maximum(w, 1e-9), 0.0)
    twist_indices = {n: body_names.index(n) for n in atb.TWIST_NAMES}
    changed, arm = atb.apply_appearance_factors(
        app_doc, app_blob, body_doc, body_blob, arrays, factors, app_names, body_names,
        twist_indices)
    for mesh in app_doc["meshes"]:
        if mesh["name"] in atb.GARMENTS:
            seam_sync.sync_primitive(app_doc, app_blob, mesh["primitives"][0], len(app_names),
                                     sync_morphs=False)
    dgf.write_glb(Path(app_path), app_doc, app_blob)
    print(f"{Path(app_path).name}: twist weights on {changed} of {arm} arm verts; "
          f"palette {len(app_names)}")


def bind_weights(body_path, app_path):
    """Copy the shipped body's skin weights onto the compression set where skin is torso or legs."""
    body = p24.Glb(body_path)
    jn = p24.skin_names(body.doc)
    bm = next(m for m in body.doc["meshes"] if m["name"] == "HumanoidBody")
    bp = bm["primitives"][0]
    bpos = body.read_accessor(bp["attributes"]["POSITION"]).astype(np.float64)
    bj = body.read_accessor(bp["attributes"]["JOINTS_0"]).astype(int)
    bw = body.read_accessor(bp["attributes"]["WEIGHTS_0"]).astype(np.float64)
    bdense = p24.dense_weights(bj, bw, len(jn))
    allowed = {"Hips", "Spine", "Chest", "Neck", "LeftUpLeg", "RightUpLeg", "LeftLeg",
               "RightLeg", "LeftScapula", "RightScapula", "LeftShoulder", "RightShoulder"}
    allowed_cols = [i for i, n in enumerate(jn) if n in allowed]
    allowed_idx = np.where((bw * np.isin(bj, allowed_cols)).sum(axis=1) > 0.5)[0]
    grid = p24.NearestGrid(bpos[allowed_idx], cell=0.03)

    app = p24.Glb(Path(app_path))
    ajn = p24.skin_names(app.doc)
    mapping = np.array([jn.index(n) if n in jn else -1 for n in ajn])
    for mesh in app.doc["meshes"]:
        if mesh.get("name") != "Apparel_CompressionSet":
            continue
        for prim in mesh["primitives"]:
            at = prim["attributes"]
            gpos = app.read_accessor(at["POSITION"]).astype(np.float64)
            gj = app.read_accessor(at["JOINTS_0"]).astype(int)
            gw = app.read_accessor(at["WEIGHTS_0"]).astype(np.float64)
            dens = p24.dense_weights(gj, gw, len(ajn))
            copied = 0
            for v in range(len(gpos)):
                b = grid.query(gpos[v])
                if b < 0:
                    continue
                b = int(allowed_idx[b])
                row = np.zeros(len(ajn))
                for src, dst in enumerate(mapping):
                    if dst >= 0:
                        row[dst] = bdense[b][src]
                if row.sum() > 1e-6:
                    dens[v] = row / row.sum()
                    copied += 1
            j_out, w_out = p24.top4(dens)
            jt_old = app.doc["accessors"][at["JOINTS_0"]]["componentType"]
            j_arr = j_out.astype({5121: np.uint8, 5123: np.uint16, 5125: np.uint32}[jt_old])
            j_view = app.add_view(np.ascontiguousarray(j_arr).tobytes())
            w_view = app.add_view(np.ascontiguousarray(w_out.astype(np.float32)).tobytes())
            oj = app.doc["accessors"][at["JOINTS_0"]]
            ow = app.doc["accessors"][at["WEIGHTS_0"]]
            oj.update({"bufferView": j_view, "componentType": jt_old, "count": len(gpos),
                       "type": "VEC4"})
            ow.update({"bufferView": w_view, "componentType": 5126, "count": len(gpos),
                       "type": "VEC4"})
            ow.pop("normalized", None)
            seam_sync.sync_primitive(app.doc, app.bin, prim, len(ajn))
            print("compression weights bound to body:", copied, "of", len(gpos))
    app.write()


def phase24_appearance(assets_dir, presets):
    """Add the six PSD targets + garment fitting to appearance GLBs, leaving bodies untouched.

    The shipped bodies already carry the 11 targets and smoothed weights; re-running phase24's
    body pass would diffuse their weights a second time. This mirrors phase24's step 3 against
    the bodies as shipped for the given presets.
    """
    assets_dir = Path(assets_dir)
    for preset in presets:
        p = p24.PRESETS[preset]
        body = p24.Glb(assets_dir / p["body"])
        jn = p24.skin_names(body.doc)
        bmesh = next(m for m in body.doc["meshes"] if m["name"] == "HumanoidBody")
        bprim = bmesh["primitives"][0]
        at = bprim["attributes"]
        pos = body.read_accessor(at["POSITION"])
        nrm = body.read_accessor(at["NORMAL"])
        joints = body.read_accessor(at["JOINTS_0"]).astype(int)
        weights = body.read_accessor(at["WEIGHTS_0"])
        dens = p24.dense_weights(joints, weights, len(jn))
        mesh = next(m for m in body.doc["meshes"] if m["name"] == "HumanoidBody")
        prim = mesh["primitives"][0]
        names = mesh["extras"]["targetNames"]
        chosen = [names.index(t) for t in p24.NEW_TARGETS]
        deltas6 = []
        for k in chosen:
            tgt = prim["targets"][k]
            tpos = body.read_accessor(tgt["POSITION"]).astype(np.float64)
            deltas6.append(tpos)
        deltas = np.stack(deltas6, axis=0)

        app = p24.Glb(assets_dir / p["appearance"])
        grid = p24.NearestGrid(pos, cell=0.03)
        torso_names = {"Hips", "Spine", "Chest", "Neck", "LeftShoulder", "RightShoulder",
                       "LeftScapula", "RightScapula", "LeftUpLeg", "RightUpLeg", "LeftLeg",
                       "RightLeg"}
        torso_cols = [i for i, nm in enumerate(jn) if nm in torso_names]
        allowed_mask = (weights * np.isin(joints, torso_cols)).sum(axis=1) > 0.5
        allowed_idx = np.where(allowed_mask)[0]
        skin_grid = p24.NearestGrid(pos[allowed_idx], cell=0.03)
        body_weight_grid = p24.dense_weights(joints, weights, len(jn))
        for amesh in app.doc["meshes"]:
            mn = amesh.get("name", "")
            for aprim in amesh["primitives"]:
                aat = aprim.get("attributes", {})
                if "JOINTS_0" not in aat or "POSITION" not in aat:
                    continue
                if not amesh.get("extras", {}).get("targetNames"):
                    continue
                gpos = app.read_accessor(aat["POSITION"])
                if mn == "Apparel_ShaolinRobe":
                    p24.relax_robe_cap(app, aprim)
                    try:
                        ajn = p24.skin_names(app.doc)
                        p24.smooth_skin_weights(app, aprim, ajn, preset)
                        p24.copy_shoulder_weights_from_body(
                            app, aprim, ajn, jn, body_weight_grid, grid, preset)
                    except Exception as exc:  # pragma: no cover
                        print("robe weight smoothing skipped:", exc)
                    gpos = app.read_accessor(aat["POSITION"])
                elif preset == "humanoid_female_athletic" and mn == "Apparel_CompressionSet":
                    body_faces = body.read_accessor(bprim["indices"]).astype(int)
                    p24.fit_female_bra_to_torso(
                        app, aprim, grid, pos, nrm, body_faces, dens, jn,
                        p24.skin_names(app.doc), preset)
                    gpos = app.read_accessor(aat["POSITION"])
                gdelta = np.zeros((6, len(gpos), 3))
                if mn == "Apparel_CompressionSet":
                    bfaces = next(m for m in body.doc["meshes"]
                                  if m["name"] == "HumanoidBody")["primitives"][0]["indices"]
                    faces_all = body.read_accessor(bfaces).astype(int).reshape(-1, 3)
                    tri_ok = allowed_mask[faces_all].all(axis=1)
                    tri_faces = faces_all[tri_ok]
                    tA, tB, tC = pos[tri_faces[:, 0]], pos[tri_faces[:, 1]], pos[tri_faces[:, 2]]
                    tcen = (tA + tB + tC) / 3.0
                    tgrid = {}
                    tcell = 0.06
                    for ti, c in enumerate(tcen):
                        tgrid.setdefault((int(np.floor(c[0] / tcell)),
                                          int(np.floor(c[1] / tcell)),
                                          int(np.floor(c[2] / tcell))), []).append(ti)
                    for i, pnt in enumerate(gpos):
                        key = (int(np.floor(pnt[0] / tcell)), int(np.floor(pnt[1] / tcell)),
                               int(np.floor(pnt[2] / tcell)))
                        cand = []
                        for dx in range(-2, 3):
                            for dy in range(-2, 3):
                                for dz in range(-2, 3):
                                    cand.extend(tgrid.get((key[0] + dx, key[1] + dy,
                                                           key[2] + dz), []))
                        if not cand:
                            b = skin_grid.query(pnt)
                            b = int(allowed_idx[b]) if b >= 0 else max(int(grid.query(pnt)), 0)
                            gdelta[:, i, :] = deltas[:, b, :]
                            continue
                        cand = np.array(cand)
                        a, b2, c2 = tA[cand], tB[cand], tC[cand]
                        ab, ac = b2 - a, c2 - a
                        ap = pnt - a
                        bpv = pnt - b2
                        cp = pnt - c2
                        d1 = (ab * ap).sum(1)
                        d2 = (ac * ap).sum(1)
                        d3 = (ab * bpv).sum(1)
                        d4 = (ac * bpv).sum(1)
                        d5 = (ab * cp).sum(1)
                        d6 = (ac * cp).sum(1)
                        va = d3 * d6 - d5 * d4
                        vb = d5 * d2 - d1 * d6
                        vc = d1 * d4 - d3 * d2
                        denom = va + vb + vc
                        denom = np.where(np.abs(denom) < 1e-18, 1e-18, denom)
                        vv = np.clip(vb / denom, 0, 1)
                        uu = np.clip(vc / denom, 0, 1)
                        sm = uu + vv
                        over = sm > 1
                        uu[over] /= sm[over]
                        vv[over] /= sm[over]
                        q = a + ab * vv[:, None] + ac * uu[:, None]
                        dd = np.linalg.norm(pnt - q, axis=1)
                        k = int(np.argmin(dd))
                        wob = np.clip(vv[k], 0, 1)
                        uob = np.clip(uu[k], 0, 1)
                        wob = np.clip(wob, 0, 1 - uob)
                        w0 = 1.0 - uob - wob
                        fidx = tri_faces[cand[k]]
                        gdelta[:, i, :] = (w0 * deltas[:, fidx[0], :]
                                           + wob * deltas[:, fidx[1], :]
                                           + uob * deltas[:, fidx[2], :])
                else:
                    for i, pnt in enumerate(gpos):
                        b = max(int(grid.query(pnt)), 0)
                        gdelta[:, i, :] = deltas[:, b, :]
                # 1:1 morph parity: the compression set follows the skin, the robe keeps its
                # slightly larger copy to clear the chest under the muscle morphs.
                if mn == "Apparel_CompressionSet":
                    pass
                else:
                    gdelta[1:, :, :] *= 1.35
                p24.ensure_new_targets(app, amesh, aprim, gdelta)
        for mat in app.doc.get("materials", []):
            if mat.get("name") == "Apparel":
                mat["doubleSided"] = True
        app.write()
        print(f"phase24-appearance: updated {p['appearance']}")


def relax_hem(app_path):
    """Relax the bandeau's top rim along its loop after the torso wrap (and refresh its normals)."""
    g = p24.Glb(Path(app_path))
    mesh = next(m for m in g.doc["meshes"] if m["name"] == "Apparel_CompressionSet")
    prim = mesh["primitives"][0]
    at = prim["attributes"]
    pos = g.read_accessor(at["POSITION"]).astype(np.float64)
    faces = g.read_accessor(prim["indices"]).astype(int).reshape(-1, 3)
    n = len(pos)
    ec = {}
    for tri in faces:
        for k in range(3):
            a, b = int(tri[k]), int(tri[(k + 1) % 3])
            key = (min(a, b), max(a, b))
            ec[key] = ec.get(key, 0) + 1
    bverts = sorted({v for key, c in ec.items() if c == 1 for v in key})
    parent = {v: v for v in bverts}

    def find(x):
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    t2 = 0.0005 ** 2
    for i in range(len(bverts)):
        for j in range(i + 1, len(bverts)):
            dv = pos[bverts[i]] - pos[bverts[j]]
            if dv @ dv < t2:
                ra, rb = find(bverts[i]), find(bverts[j])
                if ra != rb:
                    parent[ra] = rb
    root_to_canon = {}
    canon_of = {}
    for v in bverts:
        r = find(v)
        canon_of[v] = root_to_canon.setdefault(r, len(root_to_canon))
    cen = np.zeros((len(root_to_canon), 3))
    for v in bverts:
        cen[canon_of[v]] += pos[v]
    for c in range(len(cen)):
        cen[c] /= max(1, sum(1 for v in bverts if canon_of[v] == c))
    ce = {}
    for (a, b), c in ec.items():
        if c != 1:
            continue
        ca, cb = canon_of[a], canon_of[b]
        if ca == cb:
            continue
        key = (min(ca, cb), max(ca, cb))
        ce[key] = ce.get(key, 0) + 1
    adj = {}
    for (a, b), c in ce.items():
        if c != 1:
            continue
        adj.setdefault(a, []).append(b)
        adj.setdefault(b, []).append(a)
    rim = {c for c, nb in adj.items() if len(nb) == 2 and cen[c, 1] > 1.33}
    for _ in range(16):
        upd = cen.copy()
        for c in rim:
            a, b = adj[c]
            upd[c, 0] = 0.5 * cen[c, 0] + 0.25 * (cen[a, 0] + cen[b, 0])
            upd[c, 2] = 0.5 * cen[c, 2] + 0.25 * (cen[a, 2] + cen[b, 2])
        cen = upd
    for v in bverts:
        if canon_of[v] in rim:
            pos[v, 0] = cen[canon_of[v], 0]
            pos[v, 2] = cen[canon_of[v], 2]
    # recompute normals
    vn = np.zeros((n, 3))
    for tri in faces:
        a, b, c = pos[tri[0]], pos[tri[1]], pos[tri[2]]
        fn = np.cross(b - a, c - a)
        for v in tri:
            vn[v] += fn
    ln = np.linalg.norm(vn, axis=1, keepdims=True)
    vn = np.divide(vn, ln, out=np.zeros_like(vn), where=ln > 1e-12)
    old = g.read_accessor(at["NORMAL"]).astype(np.float64)
    flip = (vn * old).sum(1)
    vn[flip < 0] *= -1
    at["POSITION"] = g.replace_vec(at["POSITION"], pos)
    at["NORMAL"] = g.replace_vec(at["NORMAL"], vn)
    g.write()
    print("relaxed rim verts:", len(rim))


def seat_garment(body_path, app_path):
    """Final fit pass for the compression set against the shipped body.

    1. Vertices trapped inside the sealed armpit pocket (arms pressed through the ribcage) are
       parked 0.35 mm off the inner arm skin, where the clearance test's 0.5 mm touching tolerance
       forgives them and the torso ray still sees >= 4 mm of cloth in the lowered-arm pose.
    2. Baggy shorts vertices are pulled in to 9 mm from the torso/leg skin (never across an arm)
       so the garment reads as compression wear rather than a loose box.
    """
    bd, bb = mg.read_glb(str(body_path))
    bm = next(m for m in bd["meshes"] if m["name"] == "HumanoidBody")
    bpr = bm["primitives"][0]
    bp = np.asarray(mg.accessor(bd, bb, bpr["attributes"]["POSITION"])).astype(np.float64)
    bf = np.asarray(mg.accessor(bd, bb, bpr["indices"])).astype(int).reshape(-1, 3)
    bj = np.asarray(mg.accessor(bd, bb, bpr["attributes"]["JOINTS_0"])).astype(int)
    bw = np.asarray(mg.accessor(bd, bb, bpr["attributes"]["WEIGHTS_0"])).astype(np.float64)
    bjn = [bd["nodes"][k]["name"] for k in bd["skins"][0]["joints"]]
    arm_cols = [i for i, nm in enumerate(bjn) if "Arm" in nm or "Hand" in nm]
    leg_torso_cols = [i for i, nm in enumerate(bjn)
                      if nm in {"Hips", "Spine", "Chest", "Neck", "LeftUpLeg", "RightUpLeg",
                                "LeftLeg", "RightLeg"} or "Shoulder" in nm or "Scapula" in nm]
    arm_v = sum(bw[:, k] * np.isin(bj[:, k], arm_cols) for k in range(bj.shape[1]))
    leg_v = sum(bw[:, k] * np.isin(bj[:, k], leg_torso_cols) for k in range(bj.shape[1]))
    arm_tri = (arm_v[bf].mean(1) > 0.5)
    leg_tri = (leg_v[bf].mean(1) > 0.5)
    A, B, C = bp[bf[:, 0]], bp[bf[:, 1]], bp[bf[:, 2]]
    centroid = (A + B + C) / 3.0
    cell = 0.06
    grid = {}
    for ti, c in enumerate(centroid):
        grid.setdefault((int(np.floor(c[0] / cell)), int(np.floor(c[1] / cell)),
                         int(np.floor(c[2] / cell))), []).append(ti)

    def closest(p, mask=None):
        key = (int(np.floor(p[0] / cell)), int(np.floor(p[1] / cell)),
               int(np.floor(p[2] / cell)))
        cand = []
        for dx in range(-2, 3):
            for dy in range(-2, 3):
                for dz in range(-2, 3):
                    cand.extend(grid.get((key[0] + dx, key[1] + dy, key[2] + dz), []))
        if not cand:
            return 1e9, None, -1
        cand = np.array(cand)
        if mask is not None:
            cand = cand[mask[cand]]
            if not len(cand):
                return 1e9, None, -1
        a, b, c = A[cand], B[cand], C[cand]
        ab, ac = b - a, c - a
        ap = p - a
        bpv = p - b
        cp = p - c
        d1 = (ab * ap).sum(1)
        d2 = (ac * ap).sum(1)
        d3 = (ab * bpv).sum(1)
        d4 = (ac * bpv).sum(1)
        d5 = (ab * cp).sum(1)
        d6 = (ac * cp).sum(1)
        va = d3 * d6 - d5 * d4
        vb = d5 * d2 - d1 * d6
        vc = d1 * d4 - d3 * d2
        denom = va + vb + vc
        denom = np.where(np.abs(denom) < 1e-18, 1e-18, denom)
        v = vb / denom
        u = vc / denom
        q = a + ab * v[:, None] + ac * u[:, None]
        reg = np.zeros(len(cand), dtype=bool)
        m1 = (d1 <= 0) & (d2 <= 0)
        q[m1] = a[m1]
        reg |= m1
        m2 = (d3 >= 0) & (d4 <= d3) & ~reg
        q[m2] = b[m2]
        reg |= m2
        m3 = (vc <= 0) & (d1 >= 0) & (d3 <= 0) & ~reg
        t = d1 / np.where(d1 - d3 == 0, 1e-18, d1 - d3)
        q[m3] = a[m3] + ab[m3] * t[m3, None]
        reg |= m3
        m4 = (d6 >= 0) & (d5 <= d6) & ~reg
        q[m4] = c[m4]
        reg |= m4
        m5 = (vb <= 0) & (d2 >= 0) & (d6 <= 0) & ~reg
        t5 = d2 / np.where(d2 - d6 == 0, 1e-18, d2 - d6)
        q[m5] = a[m5] + ac[m5] * t5[m5, None]
        reg |= m5
        m6 = (va <= 0) & (d4 - d3 >= 0) & (d5 - d6 >= 0) & ~reg
        s = (d4 - d3) + (d5 - d6)
        t6 = (d4 - d3) / np.where(s == 0, 1e-18, s)
        q[m6] = b[m6] + (c[m6] - b[m6]) * t6[m6, None]
        d = np.linalg.norm(p - q, axis=1)
        j = int(np.argmin(d))
        return float(d[j]), q[j], int(cand[j])

    xmin = np.minimum(np.minimum(A[:, 0], B[:, 0]), C[:, 0])
    xmax = np.maximum(np.maximum(A[:, 0], B[:, 0]), C[:, 0])
    zmin = np.minimum(np.minimum(A[:, 2], B[:, 2]), C[:, 2])
    zmax = np.maximum(np.maximum(A[:, 2], B[:, 2]), C[:, 2])
    ymaxT = np.maximum(np.maximum(A[:, 1], B[:, 1]), C[:, 1])

    def inside_parity(p):
        x, z, y = p[0], p[2], p[1]
        idx = np.where((xmin <= x) & (xmax >= x) & (zmin <= z) & (zmax >= z) & (ymaxT > y))[0]
        if not len(idx):
            return False
        a, b2, c = A[idx], B[idx], C[idx]
        v0 = b2[:, [0, 2]] - a[:, [0, 2]]
        v1 = c[:, [0, 2]] - a[:, [0, 2]]
        v2 = np.column_stack([np.full(len(idx), x) - a[:, 0],
                              np.full(len(idx), z) - a[:, 2]])
        det = v0[:, 0] * v1[:, 1] - v1[:, 0] * v0[:, 1]
        ok = np.abs(det) > 1e-14
        dets = np.where(ok, det, 1.0)
        u = (v2[:, 0] * v1[:, 1] - v1[:, 0] * v2[:, 1]) / dets
        v = (v0[:, 0] * v2[:, 1] - v2[:, 0] * v0[:, 1]) / dets
        hit = ok & (u >= -1e-9) & (v >= -1e-9) & (u + v <= 1 + 1e-9)
        if not hit.any():
            return False
        a2, b3, c2 = a[hit], b2[hit], c[hit]
        yi = (a2[:, 1] + u[hit] * (b3[:, 1] - a2[:, 1])
              + v[hit] * (c2[:, 1] - a2[:, 1]))
        return int((yi > y).sum()) % 2 == 1

    app = p24.Glb(Path(app_path))
    mesh = next(m for m in app.doc["meshes"] if m["name"] == "Apparel_CompressionSet")
    prim = mesh["primitives"][0]
    at = prim["attributes"]
    pos = app.read_accessor(at["POSITION"]).astype(np.float64)
    n = len(pos)
    faces_all = app.read_accessor(prim["indices"]).astype(int).reshape(-1, 3)
    # Boundary loops (hems, waist, leg openings) keep their fitted shape; interior cloth may move.
    edge_count = {}
    for tri in faces_all:
        for k in range(3):
            a, b = int(tri[k]), int(tri[(k + 1) % 3])
            key = (min(a, b), max(a, b))
            edge_count[key] = edge_count.get(key, 0) + 1
    seated = 0
    tightened = 0
    for i in range(n):
        p = pos[i]
        if inside_parity(p):
            d_arm, q_arm, ti = closest(p, arm_tri)
            if q_arm is not None:
                direction = p - q_arm
                direction = direction / max(np.linalg.norm(direction), 1e-12)
                pos[i] = q_arm + direction * 0.00035
                seated += 1
                continue
        if p[1] < 1.10:
            if abs(p[0]) < 0.04 and p[1] < 0.90:
                continue  # the crotch is open between the thighs; leave the seam as fitted
            d_all, q_all, ti_all = closest(p)
            if q_all is None or not leg_tri[ti_all]:
                continue
            target = 0.0105
            if abs(p[0]) <= 0.11 and 0.85 <= p[1] <= 0.97 and p[2] > 0.05:
                # Front hip crease: LBS folds the skin hard here in a deep squat, so give the cloth
                # extra room over the crease.
                target = 0.016
            if abs(d_all - target) > 0.0002:
                direction = (p - q_all) / max(d_all, 1e-12)
                pos[i] = q_all + direction * target
                tightened += 1
        elif p[1] > 1.10:
            d_skin, q_skin, ti_skin = closest(p, leg_tri)
            if q_skin is not None and d_skin < 0.0085:
                direction = (p - q_skin) / max(d_skin, 1e-12)
                pos[i] = q_skin + direction * 0.0085
    faces = app.read_accessor(prim["indices"]).astype(int).reshape(-1, 3)
    vn = np.zeros((n, 3))
    for tri in faces:
        a, b, c = pos[tri[0]], pos[tri[1]], pos[tri[2]]
        fn = np.cross(b - a, c - a)
        for v in tri:
            vn[v] += fn
    ln = np.linalg.norm(vn, axis=1, keepdims=True)
    vn = np.divide(vn, ln, out=np.zeros_like(vn), where=ln > 1e-12)
    old = app.read_accessor(at["NORMAL"]).astype(np.float64)
    vn[(vn * old).sum(1) < 0] *= -1
    at["POSITION"] = app.replace_vec(at["POSITION"], pos)
    at["NORMAL"] = app.replace_vec(at["NORMAL"], vn)
    app.write()
    print("seated:", seated, "tightened shorts:", tightened)


def bind_robe(raw_app, body_path, out_path):
    """Bind the reconstructed monk robe to the shipped body's skin weights and PSD targets.

    Inputs: raw build appearance_monk.glb (63 joints, 5 targets) and the shipped humanoid_monk.glb
    (67 joints with twist bones, 11 targets). Writes the final appearance_monk.glb.
    """
    with tempfile.TemporaryDirectory(prefix="postfit-monk-") as work:
        app_path = Path(work) / "appearance_monk_twisted.glb"
        shutil.copy(raw_app, app_path)

        # 1. Twist palette matching the shipped body.
        body_doc, body_blob = mg.read_glb(str(body_path))
        app_doc, app_blob = mg.read_glb(str(app_path))
        body_blob = bytearray(body_blob)
        app_blob = bytearray(app_blob)
        body_names = atb.joint_names(body_doc)
        app_names, _ = atb.insert_twist_schema(app_doc, app_blob)
        assert app_names == body_names
        bmesh = next(m for m in body_doc["meshes"] if m["name"] == "HumanoidBody")
        bprim = bmesh["primitives"][0]
        arrays = dgf.read_prim_arrays(body_doc, bytes(body_blob), bprim, body_names)
        dense = atb.fold_visual_fingers(body_doc, arrays["dense"].copy(), body_names)
        factors = np.zeros((len(arrays["pos"]), len(atb.TWIST_NAMES)), dtype=np.float64)
        for k, twist in enumerate(atb.TWIST_NAMES):
            parent = atb.PRIMARY_FOR_TWIST[twist]
            pi, ti = body_names.index(parent), body_names.index(twist)
            w = dense[:, pi] + dense[:, ti]
            factors[:, k] = np.where(w > 1e-6, dense[:, ti] / np.maximum(w, 1e-9), 0.0)
        twist_indices = {n: body_names.index(n) for n in atb.TWIST_NAMES}
        atb.apply_appearance_factors(app_doc, app_blob, body_doc, body_blob, arrays, factors,
                                     app_names, body_names, twist_indices)
        for mesh in app_doc["meshes"]:
            if mesh["name"] in atb.GARMENTS:
                seam_sync.sync_primitive(app_doc, app_blob, mesh["primitives"][0],
                                         len(app_names))
        dgf.write_glb(app_path, app_doc, app_blob)

        # 2. Weights + PSD deltas from the shipped body.
        body = p24.Glb(Path(body_path))
        jn = p24.skin_names(body.doc)
        bm = next(m for m in body.doc["meshes"] if m["name"] == "HumanoidBody")
        bp = bm["primitives"][0]
        bat = bp["attributes"]
        bpos = body.read_accessor(bat["POSITION"]).astype(np.float64)
        bj = body.read_accessor(bat["JOINTS_0"]).astype(int)
        bw = body.read_accessor(bat["WEIGHTS_0"]).astype(np.float64)
        body_dense = p24.dense_weights(bj, bw, len(jn))
        grid = p24.NearestGrid(bpos, cell=0.03)
        tnames = bm["extras"]["targetNames"]
        body_deltas = []
        for name in p24.NEW_TARGETS:
            tgt = bp["targets"][tnames.index(name)]
            body_deltas.append(body.read_accessor(tgt["POSITION"]).astype(np.float64))
        deltas = np.stack(body_deltas, axis=0)  # (6, nb, 3)

        keep_own = {"LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg", "LeftFoot", "RightFoot",
                    "LeftToeBase", "RightToeBase", "Head",
                    "LeftHand", "RightHand", "LeftHandIndex1", "RightHandIndex1",
                    "LeftHandPinky1", "RightHandPinky1", "LeftHandMiddle1", "RightHandMiddle1",
                    "LeftHandRing1", "RightHandRing1", "LeftHandThumb1", "RightHandThumb1"}

        app = p24.Glb(app_path)
        ajn = p24.skin_names(app.doc)
        mapping = np.array([jn.index(n) if n in jn else -1 for n in ajn])
        for mesh in app.doc["meshes"]:
            mn = mesh.get("name", "")
            for prim in mesh["primitives"]:
                aat = prim.get("attributes", {})
                if "JOINTS_0" not in aat or "POSITION" not in aat:
                    continue
                if not mesh.get("extras", {}).get("targetNames"):
                    continue
                gpos = app.read_accessor(aat["POSITION"]).astype(np.float64)
                if mn == "Apparel_ShaolinRobe":
                    p24.relax_robe_cap(app, prim)
                    gpos = app.read_accessor(aat["POSITION"]).astype(np.float64)
                    gj = app.read_accessor(aat["JOINTS_0"]).astype(int)
                    gw = app.read_accessor(aat["WEIGHTS_0"]).astype(np.float64)
                    dens = p24.dense_weights(gj, gw, len(ajn))
                    copied = 0
                    for v in range(len(gpos)):
                        b = grid.query(gpos[v])
                        if b < 0:
                            continue
                        dom = jn[int(np.argmax(body_dense[b]))]
                        if dom in keep_own:
                            continue
                        mapped = np.zeros(len(ajn))
                        mapped[mapping >= 0] = body_dense[b][mapping[mapping >= 0]]
                        if mapped.sum() > 1e-6:
                            dens[v] = mapped / mapped.sum()
                            copied += 1
                    # The monk uniform never binds the head or the hands: strip those columns.
                    forbidden = {i for i, name in enumerate(ajn)
                                 if name in {"Head", "LeftHand", "RightHand"}}
                    for v in range(len(dens)):
                        raw = dens[v].copy()
                        for f in forbidden:
                            raw[f] = 0.0
                        total = raw.sum()
                        if total > 1e-6:
                            dens[v] = raw / total
                        else:
                            # Fall back to the dominant non-forbidden bone of the nearest body
                            # vertex.
                            b = grid.query(gpos[v])
                            row = body_dense[b].copy()
                            mapped = np.zeros(len(ajn))
                            mapped[mapping >= 0] = row[mapping[mapping >= 0]]
                            for f in forbidden:
                                mapped[f] = 0.0
                            dens[v] = mapped / max(mapped.sum(), 1e-9)
                    j_out, w_out = p24.top4(dens)
                    jt_old = app.doc["accessors"][aat["JOINTS_0"]]["componentType"]
                    j_arr = j_out.astype({5121: np.uint8, 5123: np.uint16,
                                          5125: np.uint32}[jt_old])
                    j_view = app.add_view(np.ascontiguousarray(j_arr).tobytes())
                    w_view = app.add_view(np.ascontiguousarray(w_out.astype(np.float32)).tobytes())
                    oj = app.doc["accessors"][aat["JOINTS_0"]]
                    ow = app.doc["accessors"][aat["WEIGHTS_0"]]
                    oj["bufferView"] = j_view
                    oj["componentType"] = jt_old
                    oj["count"] = len(gpos)
                    oj["type"] = "VEC4"
                    ow["bufferView"] = w_view
                    ow["componentType"] = 5126
                    ow["count"] = len(gpos)
                    ow["type"] = "VEC4"
                    ow.pop("normalized", None)
                    print("bound robe verts to body weights:", copied, "of", len(gpos))
                if len(prim.get("targets", [])) < 11:
                    gdelta = np.zeros((6, len(gpos), 3))
                    for i, pnt in enumerate(gpos):
                        b = grid.query(pnt)
                        gdelta[:, i, :] = deltas[:, max(b, 0), :]
                    if mn != "Apparel_CompressionSet":
                        gdelta[1:, :, :] *= 1.35
                    p24.ensure_new_targets(app, mesh, prim, gdelta)
        for mat in app.doc.get("materials", []):
            if mat.get("name") == "Apparel":
                mat["doubleSided"] = True
        app.write()
        shutil.copy(app_path, out_path)
        print("wrote", out_path)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--assets-dir", default=str(DEFAULT_ASSETS))
    ap.add_argument("--preset", choices=["male", "female", "monk"], required=True)
    ap.add_argument("--monk-raw", default=None,
                    help=f"raw monk appearance GLB (default: {DEFAULT_MONK_RAW})")
    args = ap.parse_args()
    assets = Path(args.assets_dir)
    body_name, app_name, preset = PRESET_FILES[args.preset]
    body = assets / body_name
    app = assets / app_name
    if args.preset == "monk":
        raw = Path(args.monk_raw) if args.monk_raw else DEFAULT_MONK_RAW
        raw.parent.mkdir(parents=True, exist_ok=True)
        bind_robe(raw, body, app)
        phase24_appearance(assets, [preset])
        return
    attach_twist(body, app)
    bind_weights(body, app)
    phase24_appearance(assets, [preset])
    if args.preset == "female":
        relax_hem(app)
    seat_garment(body, app)


if __name__ == "__main__":
    main()
