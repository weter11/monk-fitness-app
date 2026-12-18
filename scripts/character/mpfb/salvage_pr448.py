#!/usr/bin/env python3
"""PR-1a clean salvage from PR #448: the three audited-safe character repairs.

Applies only, on top of the current shipped GLBs:
  1. Restore the 512x512 iris PNG into a dedicated (accessor-disjoint)
     bufferView of appearance_athletic.glb and appearance_female_athletic.glb.
  2. Recompute smooth welded-position NORMALs on the arm chain
     (arm_chain > 0.5) of humanoid_athletic.glb and humanoid_female_athletic.glb.
     `recompute_arm_normals` is reusable: run `--arm-normals-only` after any
     arm-mesh rescale so the normals never go stale again.
  3. Close the small shorts holes, transfer the shared body morph deltas 1:1 by
     barycentric projection (shorts rows only), seat the shorts with a smooth
     base clearance and port the barycentric compression-bone skin weights.

Explicitly excluded (kept identical to main): hair geometry / material
doubleSided, twist-bone splits, body skin weights, joint_elbow_flex and every
other body morph target, MONK assets, female top garment rows.

Usage:
  python3 scripts/character/mpfb/salvage_pr448.py [--arm-normals-only]
"""
from __future__ import annotations

import sys
from collections import defaultdict
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
QA = HERE.parent / "qa"
for p in (str(QA), str(HERE)):
    if p not in sys.path:
        sys.path.insert(0, p)

import measure_garment as mg  # noqa: E402
import dynamic_garment_fix as dgf  # noqa: E402

ASSETS = HERE.parent.parent.parent / "app" / "src" / "main" / "assets" / "characters"
EYE_PNG = HERE / "fixtures" / "eye_iris_512.png"
EYE_SOURCE_COMMIT = "095487a9"
EYE_SOURCE_GLB = "app/src/main/assets/characters/appearance_athletic.glb"
PAIRS = [
    ("humanoid_athletic.glb", "appearance_athletic.glb"),
    ("humanoid_female_athletic.glb", "appearance_female_athletic.glb"),
]
MORPH_TARGETS = [
    "arm_lowered", "joint_elbow_flex", "joint_knee_hip_flex",
    "muscle_biceps_triceps", "muscle_quads_calves_glutes", "muscle_abs_core",
]
SHORTS_Y_MAX = 1.10
SHORTS_LIFT = 0.0025
SHORTS_FLOOR = 0.0018
HOLE_SEAT = 0.003
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"


def names_of(doc):
    return [doc["nodes"][k].get("name") for k in doc["skins"][0]["joints"]]


def prim_of(doc, name):
    return next(m for m in doc["meshes"] if m.get("name") == name)["primitives"][0]


def write_accessor(doc, blob, index, values):
    acc = doc["accessors"][index]
    view = doc["bufferViews"][acc["bufferView"]]
    ct = acc["componentType"]
    width = dgf.glb_components(acc)
    dtype = {5120: np.int8, 5121: np.uint8, 5122: np.int16, 5123: np.uint16,
             5125: np.uint32, 5126: np.float32}[ct]
    encoded = dgf.encode_component(np.asarray(values), ct, acc.get("normalized", False)).reshape(-1)
    start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
    stride = view.get("byteStride", 0) or (np.dtype(dtype).itemsize * width)
    if stride != np.dtype(dtype).itemsize * width:
        for row in range(acc["count"]):
            chunk = encoded[row * width:(row + 1) * width].astype(dtype).tobytes()
            at = start + row * stride
            blob[at:at + len(chunk)] = chunk
    else:
        blob[start:start + encoded.astype(dtype).nbytes] = encoded.astype(dtype).tobytes()


def orphan_accessors(doc):
    used = set()
    for m in doc["meshes"]:
        for p in m["primitives"]:
            used.update(p.get("attributes", {}).values())
            if "indices" in p:
                used.add(p["indices"])
            for t in p.get("targets", []):
                used.update(t.values())
    for s in doc.get("skins", []):
        if "inverseBindMatrices" in s:
            used.add(s["inverseBindMatrices"])
    return sorted(set(range(len(doc["accessors"]))) - used)


def assert_glb_sound(doc, blob, *, expect_png=False, allowed_orphans=()):
    """Image views must be disjoint from accessor views and hold a real PNG;
    accessor views must not overlap each other and no accessor may overrun its
    view; every accessor must be referenced by a primitive or a skin."""
    views = doc["bufferViews"]
    acc_views = {a["bufferView"] for a in doc.get("accessors", []) if "bufferView" in a}
    img_views = {im["bufferView"] for im in doc.get("images", []) if "bufferView" in im}
    assert not (acc_views & img_views), f"image view aliases accessor view: {acc_views & img_views}"

    spans = []
    for i, a in enumerate(doc["accessors"]):
        assert "bufferView" in a, f"accessor {i} has no bufferView"
        bv = views[a["bufferView"]]
        width = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}[a["type"]]
        dtype = {5120: 1, 5121: 1, 5122: 2, 5123: 2, 5125: 4, 5126: 4}[a["componentType"]]
        stride = bv.get("byteStride") or dtype * width
        size = (stride * (a["count"] - 1) + dtype * width) if a["count"] else 0
        start = a.get("byteOffset", 0)
        assert start + size <= bv["byteLength"], (
            f"accessor {i} overruns bufferView {a['bufferView']}: {start + size} > {bv['byteLength']}")
        spans.append((i, a["bufferView"], bv.get("byteOffset", 0) + a.get("byteOffset", 0),
                      bv.get("byteOffset", 0) + a.get("byteOffset", 0) + size))
    spans.sort(key=lambda s: s[2])
    for prev, cur in zip(spans, spans[1:]):
        assert prev[3] <= cur[2] or prev[1] == cur[1], f"accessor views {prev[0]} and {cur[0]} overlap"

    orphan = orphan_accessors(doc)
    extra = sorted(set(orphan) - set(allowed_orphans))
    assert not extra, f"new orphan unreferenced accessors: {extra}"

    if expect_png:
        for im in doc.get("images", []):
            assert im.get("mimeType") == "image/png", "eye image must be image/png"
            bv = views[im["bufferView"]]
            off = bv.get("byteOffset", 0)
            assert bytes(blob[off:off + 8]) == PNG_MAGIC, "image view does not hold a PNG"


def load_eye_png():
    """Pristine 512x512 iris PNG from the checked-in fixture, else from the
    pre-regression git blob."""
    if EYE_PNG.exists():
        png = EYE_PNG.read_bytes()
    else:
        import json
        import struct
        import subprocess
        raw = subprocess.check_output(["git", "show", f"{EYE_SOURCE_COMMIT}:{EYE_SOURCE_GLB}"])
        clen, _ = struct.unpack("<II", raw[12:20])
        doc = json.loads(raw[20:20 + clen])
        boff = 20 + clen
        orf = boff + 8
        view = doc["bufferViews"][doc["images"][0]["bufferView"]]
        png = raw[orf + view.get("byteOffset", 0):orf + view.get("byteOffset", 0) + view["byteLength"]]
    assert png[:8] == PNG_MAGIC, "eye source is not a PNG"
    return png


def restore_eye_png(doc, blob):
    png = load_eye_png()
    im = doc["images"][0]
    cur = doc["bufferViews"][im["bufferView"]]
    if bytes(blob[cur.get("byteOffset", 0):cur.get("byteOffset", 0) + 8]) == PNG_MAGIC:
        return f"already valid PNG ({cur['byteLength']} B)"
    while len(blob) % 4:
        blob.append(0)
    offset = len(blob)
    blob.extend(png)
    bv = len(doc["bufferViews"])
    assert bv not in {a["bufferView"] for a in doc["accessors"]}
    doc["bufferViews"].append({"buffer": 0, "byteOffset": offset, "byteLength": len(png)})
    im["bufferView"] = bv
    im["mimeType"] = "image/png"
    return f"restored 512x512 PNG ({len(png)} B) in dedicated bufferView {bv}"


def welded_normals(pos, faces, ref):
    key = np.round(pos * 1e5).astype(np.int64)
    _, inv = np.unique(key, axis=0, return_inverse=True)
    v0, v1, v2 = pos[faces[:, 0]], pos[faces[:, 1]], pos[faces[:, 2]]
    fn = np.cross(v1 - v0, v2 - v0)
    acc = np.zeros((inv.max() + 1, 3))
    for k in range(3):
        np.add.at(acc, inv[faces[:, k]], fn)
    raw = acc[inv]
    raw /= np.maximum(np.linalg.norm(raw, axis=1, keepdims=True), 1e-12)
    if np.sum(raw * ref) < 0.0:
        raw = -raw
    return raw


def arm_mask(names, dense):
    chain = sorted(i for i, n in enumerate(names) if n.startswith((
        "LeftArm", "RightArm", "LeftForeArm", "RightForeArm", "LeftHand", "RightHand"))
        or any(k in n for k in ("Thumb", "Index", "Middle", "Ring", "Pinky")))
    return dense[:, chain].sum(axis=1) > 0.5


def recompute_arm_normals(doc, blob):
    names = names_of(doc)
    prim = prim_of(doc, "HumanoidBody")
    arrays = dgf.read_prim_arrays(doc, blob, prim, names)
    pos, nrm, faces = arrays["pos"], arrays["nrm"], arrays["faces"]
    assert "TANGENT" not in prim["attributes"], "body TANGENT present: recompute its frame too"
    mask = arm_mask(names, arrays["dense"])
    est = welded_normals(pos, faces, nrm)
    ang = np.degrees(np.arccos(np.clip((est * nrm).sum(axis=1), -1.0, 1.0)))
    before = ang.copy()
    # Start from the stored bytes, not the renormalised read: rows outside the mask must stay exact.
    out = mg.accessor(doc, blob, prim["attributes"]["NORMAL"]).astype(np.float32).copy()
    out[mask] = est[mask]
    write_accessor(doc, blob, prim["attributes"]["NORMAL"], out)
    after = np.degrees(np.arccos(np.clip((est * out).sum(axis=1), -1.0, 1.0)))
    return (f"arm verts={int(mask.sum())}/{len(pos)} before mean={before[mask].mean():.2f} "
            f"p95={np.percentile(before[mask], 95):.2f} max={before[mask].max():.2f} "
            f"inv={(before[mask] > 90).sum()} -> after mean={after[mask].mean():.2f} "
            f"p95={np.percentile(after[mask], 95):.2f} inv={(after[mask] > 90).sum()}; "
            f"other {int((~mask).sum())} normals untouched")


def small_hole_loops(faces):
    edges = defaultdict(int)
    directed = {}
    for fi, (a, b, c) in enumerate(faces):
        for u, v in ((int(a), int(b)), (int(b), int(c)), (int(c), int(a))):
            edges[tuple(sorted((u, v)))] += 1
            directed[(u, v)] = fi
    boundary = [(u, v) for (u, v) in directed if edges[tuple(sorted((u, v)))] == 1]
    nxt = defaultdict(list)
    for u, v in boundary:
        nxt[v].append(u)
    used, loops = set(), []
    for u, v in boundary:
        if (u, v) in used:
            continue
        used.add((u, v))
        cyc, cur = [v, u], u
        while len(cyc) < 24:
            cand = [x for x in nxt[cur] if (cur, x) not in used]
            if not cand:
                break
            n = cand[0]
            used.add((cur, n))
            cyc.append(n)
            cur = n
            if cur == cyc[0]:
                break
        if cyc[-1] == cyc[0] and 4 <= len(cyc) <= 20:
            loops.append(cyc[:-1])
    return loops


def close_shorts_holes(doc, blob, surface):
    prim = prim_of(doc, "Apparel_CompressionSet")
    pos, faces = dgf.read_prim_arrays(doc, blob, prim, names_of(doc))["pos"].copy(), \
        mg.accessor(doc, blob, prim["indices"]).astype(np.int64).reshape(-1, 3)
    moved = []
    for cyc in small_hole_loops(faces):
        center = pos[cyc].mean(axis=0)
        if center[1] >= SHORTS_Y_MAX:
            continue  # female top keeps its authored fit
        cc, bary, nearest, signed, _d = surface.project(center[None, :])
        nn = surface.normals_at(nearest, bary)[0]
        seat = cc[0] + nn * HOLE_SEAT if signed[0] < HOLE_SEAT else center
        moved.append((len(cyc), cyc, pos[cyc].copy(), seat.copy(), float(signed[0])))
        pos[cyc] = seat
    write_accessor(doc, blob, prim["attributes"]["POSITION"], pos)
    worst = max((np.linalg.norm(d - seat, axis=1).max() for _n, _c, d, seat, _s in moved), default=0.0)
    return pos, moved, worst


def fix_shorts(doc, blob, body_doc, body_blob, surface, pos_after_holes):
    names = names_of(doc)
    bnames = names_of(body_doc)
    prim = prim_of(doc, "Apparel_CompressionSet")
    bprim = prim_of(body_doc, "HumanoidBody")
    pos = pos_after_holes.copy()
    shorts = pos[:, 1] < SHORTS_Y_MAX
    sh = np.flatnonzero(shorts)

    # -- smooth shorts-only base clearance ------------------------------------
    _c, bary, nearest, signed, _d = surface.project(pos[sh])
    pos[sh] += surface.normals_at(nearest, bary) * SHORTS_LIFT
    for _ in range(6):
        c2, b2, n2, s2, _d = surface.project(pos[sh])
        need = s2 < SHORTS_FLOOR
        if not need.any():
            break
        pos[sh[need]] = c2[need] + surface.normals_at(n2[need], b2[need]) * (SHORTS_FLOOR + 0.0005)
    c2, b2, n2, s2, _d = surface.project(pos[sh])
    assert (s2 >= SHORTS_FLOOR - 2e-4).all(), f"shorts clearance too low: {s2.min()*1000:.2f} mm"
    write_accessor(doc, blob, prim["attributes"]["POSITION"], pos)

    # -- barycentric 1:1 morph-delta transfer (shorts rows only) --------------
    _c, bary, nearest, _s, _d = surface.project(pos)
    tri = surface.faces[nearest]
    bt = next(m for m in body_doc["meshes"] if m["name"] == "HumanoidBody")["extras"]["targetNames"]
    at = next(m for m in doc["meshes"] if m["name"] == "Apparel_CompressionSet")["extras"]["targetNames"]
    ratios = {}
    for name in MORPH_TARGETS:
        if name not in at or name not in bt:
            continue
        bd = mg.accessor(body_doc, body_blob, bprim["targets"][bt.index(name)]["POSITION"]).astype(np.float64)
        delta = np.einsum("pk,pkj->pj", bary, bd[tri])
        tacc = prim["targets"][at.index(name)]["POSITION"]
        old = mg.accessor(doc, blob, tacc).astype(np.float64).copy()
        new = old.copy()
        new[sh] = delta[sh]
        write_accessor(doc, blob, tacc, new)
        gn, en = np.linalg.norm(old[sh], axis=1).max(), np.linalg.norm(delta[sh], axis=1).max()
        ratios[name] = (gn * 1000, en * 1000, gn / max(en, 1e-9))

    # -- barycentric compression-bone weights (shorts rows only) -------------
    bnames = names_of(body_doc)
    bary_arr = dgf.read_prim_arrays(body_doc, body_blob, bprim, bnames)
    dense = bary_arr["dense"]
    tri = surface.faces[nearest[sh]]
    exp = np.einsum("pk,pkj->pj", bary[sh], dense[tri])
    order = np.argsort(-exp, axis=1)[:, :4]
    w4 = np.take_along_axis(exp, order, axis=1)
    w4[w4 < 1e-5] = 0.0
    w4 /= np.maximum(w4.sum(axis=1, keepdims=True), 1e-12)
    joints = mg.accessor(doc, blob, prim["attributes"]["JOINTS_0"]).astype(np.int64).copy()
    weights = mg.accessor(doc, blob, prim["attributes"]["WEIGHTS_0"]).astype(np.float64).copy()
    joints[sh] = order
    weights[sh] = w4
    write_accessor(doc, blob, prim["attributes"]["JOINTS_0"], joints)
    write_accessor(doc, blob, prim["attributes"]["WEIGHTS_0"], weights)

    return (f"shorts n={len(sh)} clearance min={s2.min()*1000:.2f} median={np.median(s2)*1000:.2f} "
            f"max={s2.max()*1000:.2f} mm; morph ratios (main max -> 1:1 max): "
            + ", ".join(f"{k} {v[0]:.2f}->{v[1]:.2f}mm r={v[2]:.2f}" for k, v in ratios.items()))


def audit_max_delta(path_before, path_after):
    """Print the max-displaced shorts vertex: index, bind coords, delta."""
    d0, b0 = mg.read_glb(str(path_before))
    d1, b1 = mg.read_glb(str(path_after))
    p0 = mg.accessor(d0, b0, prim_of(d0, "Apparel_CompressionSet")["attributes"]["POSITION"]).astype(np.float64)
    p1 = mg.accessor(d1, b1, prim_of(d1, "Apparel_CompressionSet")["attributes"]["POSITION"]).astype(np.float64)
    d = np.linalg.norm(p1 - p0, axis=1)
    sh = p0[:, 1] < SHORTS_Y_MAX
    cand = np.flatnonzero(sh)[np.argmax(d[sh])]
    return (f"max shorts delta {d[cand]*1000:.2f} mm at v{cand} bind=({p0[cand,0]:.4f},{p0[cand,1]:.4f},"
            f"{p0[cand,2]:.4f}) delta=({(p1[cand,0]-p0[cand,0])*1000:+.2f},"
            f"{(p1[cand,1]-p0[cand,1])*1000:+.2f},{(p1[cand,2]-p0[cand,2])*1000:+.2f}) mm")


def run_pair(body_name, app_name):
    body_path, app_path = ASSETS / body_name, ASSETS / app_name
    bdoc, bblob = mg.read_glb(str(body_path))
    adoc, ablob = mg.read_glb(str(app_path))
    bblob, ablob = bytearray(bblob), bytearray(ablob)
    body_orphans, app_orphans = orphan_accessors(bdoc), orphan_accessors(adoc)
    print(f"== {body_name} + {app_name} (main orphans body={body_orphans} app={app_orphans}")
    print("  normals:", recompute_arm_normals(bdoc, bblob))
    print("  eye:", restore_eye_png(adoc, ablob))
    bnames = names_of(bdoc)
    surface = dgf.BodySurface(bdoc, bblob, bnames, dgf.COMPRESSION_BONES)
    pos, moved, worst = close_shorts_holes(adoc, ablob, surface)
    print(f"  holes: collapsed {len(moved)} loops (max move {worst*1000:.2f} mm): "
          + ", ".join(f"n={n} span-y={((d[:,1].max()-d[:,1].min())*1000):.0f}mm" for n, _c, d, _s, _sg in moved))
    print("  shorts:", fix_shorts(adoc, ablob, bdoc, bblob, surface, pos))
    assert_glb_sound(bdoc, bblob, allowed_orphans=body_orphans)
    assert_glb_sound(adoc, ablob, expect_png=True, allowed_orphans=app_orphans)
    assert orphan_accessors(adoc) == app_orphans and orphan_accessors(bdoc) == body_orphans
    dgf.write_glb(body_path, bdoc, bblob)
    dgf.write_glb(app_path, adoc, ablob)
    return moved


def main():
    only_normals = "--arm-normals-only" in sys.argv
    for body_name, app_name in PAIRS:
        if only_normals:
            body_path = ASSETS / body_name
            bdoc, bblob = mg.read_glb(str(body_path))
            bblob = bytearray(bblob)
            print(f"== {body_name}")
            before_orphans = orphan_accessors(bdoc)
            print("  normals:", recompute_arm_normals(bdoc, bblob))
            assert_glb_sound(bdoc, bblob, allowed_orphans=before_orphans)
            dgf.write_glb(body_path, bdoc, bblob)
            continue
        run_pair(body_name, app_name)
    print("PR-1a salvage written")


if __name__ == "__main__":
    main()
