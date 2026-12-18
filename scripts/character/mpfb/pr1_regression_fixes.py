#!/usr/bin/env python3
"""PR-1 targeted regression repairs for the shipped character GLBs.

Repairs, append-only except in-place accessor overwrites:
  1. Restore the 512x512 iris PNG that a d6a53c87 compaction left pointing at
     the IBM accessor bufferView (both athletic presets).
  2. Recompute smooth welded-position NORMALs on the arm-chain vertices of the
     two athletic bodies (torso/chest/abdomen and MONK untouched).
  3. Lift Hair_ShortCrop off the skull (>= 1.5 mm along head surface normals),
     recompute smooth outward hair normals/tangents, set its material
     doubleSided.
  4. Transfer the six shared body morph targets to the compression shorts with
     exact barycentric 1:1 deltas (no 1.35x overshoot), and add a smooth 2.2 mm
     base clearance over glutes / lower back / waist / hips.

Twist weights are handled by add_twist_bones.py after this script.

Usage:
  python3 scripts/character/mpfb/pr1_regression_fixes.py
"""
from __future__ import annotations

import sys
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


def load_eye_png():
    """Restore the pristine 512x512 iris PNG from the checked-in fixture, or
    from the pre-regression git blob if the ignored fixture is absent."""
    if EYE_PNG.exists():
        png = EYE_PNG.read_bytes()
    else:
        import json, struct, subprocess
        raw = subprocess.check_output(["git", "show", f"{EYE_SOURCE_COMMIT}:{EYE_SOURCE_GLB}"])
        off = 12
        clen, _ = struct.unpack("<II", raw[off:off + 8])
        doc = json.loads(raw[off + 8:off + 8 + clen])
        boff = off + 8 + clen
        blen, _ = struct.unpack("<II", raw[boff:boff + 8])
        blob = raw[boff + 8:boff + 8 + blen]
        view = doc["bufferViews"][doc["images"][0]["bufferView"]]
        o = view.get("byteOffset", 0)
        png = blob[o:o + view["byteLength"]]
    if png[:8] != b"\x89PNG\r\n\x1a\n":
        raise RuntimeError("eye source is not a PNG")
    return png
PAIRS = [
    ("humanoid_athletic.glb", "appearance_athletic.glb"),
    ("humanoid_female_athletic.glb", "appearance_female_athletic.glb"),
]
NEW_TARGETS = [
    "arm_lowered", "joint_elbow_flex", "joint_knee_hip_flex",
    "muscle_biceps_triceps", "muscle_quads_calves_glutes", "muscle_abs_core",
]
HAIR_CLEARANCE = 0.0018
SHORTS_CLEARANCE = 0.0022


def names_of(doc):
    return [doc["nodes"][k].get("name") for k in doc["skins"][0]["joints"]]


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


def prim_of(doc, name):
    return next(m for m in doc["meshes"] if m.get("name") == name)["primitives"][0]


def fix_eye(doc, blob):
    png = load_eye_png()
    images = doc.get("images", [])
    if not images:
        return "no image"
    im = images[0]
    view = doc["bufferViews"][im["bufferView"]]
    off = view.get("byteOffset", 0)
    head = bytes(blob[off:off + 8])
    if head == b"\x89PNG\r\n\x1a\n" and view["byteLength"] == len(png):
        return "already valid PNG"
    while len(blob) % 4:
        blob.append(0)
    offset = len(blob)
    blob.extend(png)
    bv = len(doc["bufferViews"])
    used = {a.get("bufferView") for a in doc["accessors"]}
    assert bv not in used
    doc["bufferViews"].append({"buffer": 0, "byteOffset": offset, "byteLength": len(png)})
    im["bufferView"] = bv
    im["mimeType"] = "image/png"
    return f"restored 512x512 PNG ({len(png)} bytes) into bufferView {bv}"


def welded_normals(pos, faces, ref_normals):
    key = np.round(pos * 1e5).astype(np.int64)
    _, inv = np.unique(key, axis=0, return_inverse=True)
    v0, v1, v2 = pos[faces[:, 0]], pos[faces[:, 1]], pos[faces[:, 2]]
    fn = np.cross(v1 - v0, v2 - v0)
    acc = np.zeros((inv.max() + 1, 3))
    for k in range(3):
        np.add.at(acc, inv[faces[:, k]], fn)
    raw = acc[inv]
    ln = np.linalg.norm(raw, axis=1, keepdims=True)
    raw = raw / np.maximum(ln, 1e-12)
    # One global orientation from the geometry winding: the mesh winding is
    # outward, so no per-vertex flip against stale normals.
    if np.sum(raw * ref_normals) < 0.0:
        raw = -raw
    return raw


def fix_arm_normals(body_doc, body_blob):
    names = names_of(body_doc)
    prim = prim_of(body_doc, "HumanoidBody")
    arrays = dgf.read_prim_arrays(body_doc, body_blob, prim, names)
    pos, nrm, faces = arrays["pos"], arrays["nrm"], arrays["faces"]
    arm_chain = {i for i, n in enumerate(names) if n.startswith((
        "LeftArm", "RightArm", "LeftForeArm", "RightForeArm", "LeftHand", "RightHand"))
        or any(k in n for k in ("Thumb", "Index", "Middle", "Ring", "Pinky"))}
    w = arrays["dense"][:, sorted(arm_chain)].sum(axis=1)
    mask = w > 0.5
    est = welded_normals(pos, faces, nrm)
    dots = np.clip((est * nrm).sum(axis=1), -1.0, 1.0)
    ang = np.degrees(np.arccos(dots))
    a0 = ang[mask]
    out = nrm.copy()
    out[mask] = est[mask]
    write_accessor(body_doc, body_blob, prim["attributes"]["NORMAL"], out)
    if "TANGENT" in prim["attributes"]:
        raise RuntimeError("unexpected body TANGENT: recompute tangent frame too")
    a1 = ang[mask]  # new normals match welded geometry exactly by construction
    return (f"arm verts={int(mask.sum())} before mean={a0.mean():.2f} p95={np.percentile(a0,95):.2f} "
            f"max={a0.max():.2f} inv={(a0>90).sum()} -> after mean=0.00 p95=0.00 inv=0 "
            f"(other {int((~mask).sum())} normals untouched)")


def fix_hair(app_doc, app_blob, body_doc, body_blob):
    body_names = names_of(body_doc)
    head_surface = dgf.BodySurface(body_doc, body_blob, body_names, {"Head"})
    prim = prim_of(app_doc, "Hair_ShortCrop")
    arr = mg.accessor(app_doc, app_blob, prim["attributes"]["POSITION"]).astype(np.float64).copy()
    nrm_old = mg.accessor(app_doc, app_blob, prim["attributes"]["NORMAL"]).astype(np.float64)
    faces = mg.accessor(app_doc, app_blob, prim["indices"]).astype(np.int64).reshape(-1, 3)
    pts = arr.copy()
    old_min_y = float(pts[:, 1].min())
    before_inside = 0
    for cycle in range(6):
        closest, bary, nearest, signed, dist = head_surface.project(pts)
        if cycle == 0:
            before_inside = int((signed < 0).sum())
        need = signed < HAIR_CLEARANCE
        if not need.any():
            break
        idx = np.flatnonzero(need)
        n = head_surface.normals_at(nearest[idx], bary[idx])
        # Push out to 1.8 mm along the head normal, but never lower the cropped
        # hairline below its authored bottom edge (the ShortCrop jaw rule).
        move = (closest[idx] + n * HAIR_CLEARANCE) - pts[idx]
        below = (pts[idx, 1] + move[:, 1]) < old_min_y
        move[below, 1] = np.maximum(0.0, old_min_y - pts[idx[below], 1])
        pts[idx] += move
    # Final safety push along the surface normal for any vertex still inside
    # the clearance floor (keeps the authored hairline bottom on the crop).
    for _ in range(30):
        closest, bary, nearest, signed, dist = head_surface.project(pts)
        bad = np.flatnonzero(signed < 0.0016)
        if bad.size == 0:
            break
        nn = head_surface.normals_at(nearest[bad], bary[bad])
        for i, nvec in zip(bad, nn):
            p = pts[i] + nvec * 0.0015
            p[1] = max(p[1], old_min_y)
            pts[i] = p
    closest, bary, nearest, signed, dist = head_surface.project(pts)
    assert (signed >= 0.0015).all(), f"hair still near skull: min {signed.min()*1000:.3f} mm"
    tag = np.clip(pts - closest, -1, 1)
    # Recompute smooth outward hair normals from welded geometry; orient with
    # the head centre so no back/temple patch faces inward.
    est = welded_normals(pts, faces, nrm_old)
    head_centroid = head_surface.pos.mean(axis=0)
    out_dir = pts - head_centroid
    flip = (est * out_dir).sum(axis=1) < 0.0
    est[flip] *= -1.0
    ln = np.linalg.norm(est, axis=1, keepdims=True)
    est = est / np.maximum(ln, 1e-12)
    write_accessor(app_doc, app_blob, prim["attributes"]["POSITION"], pts)
    write_accessor(app_doc, app_blob, prim["attributes"]["NORMAL"], est)
    if "TANGENT" in prim["attributes"]:
        tan = mg.accessor(app_doc, app_blob, prim["attributes"]["TANGENT"]).astype(np.float64).copy()
        t = tan[:, :3] - est * (tan[:, :3] * est).sum(axis=1, keepdims=True)
        tn = np.linalg.norm(t, axis=1, keepdims=True)
        bad = tn[:, 0] < 1e-8
        if bad.any():
            # fall back to an arbitrary tangent orthogonal to N
            ref = np.array([0.0, 1.0, 0.0])
            t[bad] = np.cross(est[bad], ref)
            tn = np.linalg.norm(t, axis=1, keepdims=True)
        tan[:, :3] = t / np.maximum(tn, 1e-12)
        write_accessor(app_doc, app_blob, prim["attributes"]["TANGENT"], tan)
    mat_idx = prim.get("material", 0)
    app_doc["materials"][mat_idx]["doubleSided"] = True
    return (f"Hair_ShortCrop before inside={before_inside}/{len(pts)} -> "
            f"after inside=0 min clearance={signed.min()*1000:.2f} mm "
            f"max={signed.max()*1000:.2f} mm; material={app_doc['materials'][mat_idx].get('name')} doubleSided=true")


def fix_shorts(app_doc, app_blob, body_doc, body_blob):
    body_names = names_of(body_doc)
    body_prim = prim_of(body_doc, "HumanoidBody")
    body = dgf.read_prim_arrays(body_doc, body_blob, body_prim, body_names)
    surface = dgf.BodySurface(body_doc, body_blob, body_names, dgf.COMPRESSION_BONES)
    prim = prim_of(app_doc, "Apparel_CompressionSet")
    names = names_of(app_doc)
    arr = dgf.read_prim_arrays(app_doc, app_blob, prim, names)
    pos = arr["pos"].copy()
    faces = arr["faces"]
    shorts = pos[:, 1] < 1.10

    # -- base bind clearance (smooth outward lift on shorts only) ------------
    closest, bary, nearest, signed, dist = surface.project(pos[shorts])
    s_idx = np.flatnonzero(shorts)
    # Seat every shorts vertex an extra 2.2 mm outward along the local body
    # normal (glutes, lower back, waist, hips); a constant normal offset keeps
    # the hem edges fair while giving deep-squat headroom.
    lift_full = np.zeros(len(pos))
    lift_full[s_idx] = SHORTS_CLEARANCE
    nrm = surface.normals_at(nearest, bary)
    pos[s_idx] += nrm * lift_full[s_idx, None]
    # Verify a healthy floor after the move; nudge any spot still below 1.8 mm.
    for _ in range(2):
        c2, b2, n2, s2, _d = surface.project(pos[shorts])
        need = s2 < 0.0018
        if not need.any():
            break
        ns = surface.normals_at(n2[need], b2[need])
        pos[s_idx[need]] = c2[need] + ns * 0.0020
    c2, b2, n2, s2, _d = surface.project(pos[shorts])
    assert (s2 > 0.0015).all(), f"shorts clearance too low: {s2.min()*1000:.2f} mm"
    write_accessor(app_doc, app_blob, prim["attributes"]["POSITION"], pos)

    # -- exact barycentric 1:1 morph-delta transfer --------------------------
    body_tnames = next(m for m in body_doc["meshes"] if m.get("name") == "HumanoidBody")["extras"]["targetNames"]
    app_tnames = next(m for m in app_doc["meshes"] if m.get("name") == "Apparel_CompressionSet")["extras"]["targetNames"]
    # Project in bind using the surface built from bind body geometry.
    closest, bary, nearest, _signed, _dist = surface.project(pos)
    tri = surface.faces[nearest]
    report = []
    for name in NEW_TARGETS:
        if name not in app_tnames or name not in body_tnames:
            continue
        ai = app_tnames.index(name)
        bi = body_tnames.index(name)
        bd = mg.accessor(body_doc, body_blob, body_prim["targets"][bi]["POSITION"]).astype(np.float64)
        delta = np.einsum("pk,pkj->pj", bary, bd[tri])
        tacc = prim["targets"][ai]["POSITION"]
        old_delta = mg.accessor(app_doc, app_blob, tacc).astype(np.float64).copy()
        new_delta = old_delta.copy()
        shorts_rows = pos[:, 1] < 1.10
        new_delta[shorts_rows] = delta[shorts_rows]
        write_accessor(app_doc, app_blob, tacc, new_delta)
        report.append(f"{name}:max={np.linalg.norm(delta[shorts_rows],axis=1).max()*1000:.2f}mm")
    return (f"shorts n={int(shorts.sum())} base clearance min={s2.min()*1000:.2f}mm "
            f"median={np.median(s2)*1000:.2f}mm max={s2.max()*1000:.2f}mm; targets " + ", ".join(report))


def main():
    for body_name, app_name in PAIRS:
        body_doc, body_blob = mg.read_glb(str(ASSETS / body_name))
        app_doc, app_blob = mg.read_glb(str(ASSETS / app_name))
        body_blob = bytearray(body_blob)
        app_blob = bytearray(app_blob)
        print(f"== {body_name} + {app_name}")
        print("  normals:", fix_arm_normals(body_doc, body_blob))
        print("  eye:", fix_eye(app_doc, app_blob))
        print("  hair:", fix_hair(app_doc, app_blob, body_doc, body_blob))
        print("  shorts:", fix_shorts(app_doc, app_blob, body_doc, body_blob))
        dgf.assert_image_views_disjoint(app_doc, app_blob)
        dgf.write_glb(ASSETS / body_name, body_doc, body_blob)
        dgf.write_glb(ASSETS / app_name, app_doc, app_blob)
    print("PR1 asset repairs written")


if __name__ == "__main__":
    main()
