#!/usr/bin/env python3
"""PR-2a asset verification: embedded skin PBR maps, buffer integrity, normals and rig parity."""
import json
import struct
import sys

import numpy as np

DTYPE = {5126: np.float32, 5123: np.uint16, 5125: np.uint32, 5121: np.uint8}
WIDTH = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}


def load(path):
    raw = open(path, "rb").read()
    assert struct.unpack_from("<I", raw, 0)[0] == 0x46546C67
    total = struct.unpack_from("<I", raw, 8)[0]
    doc, blob = None, None
    off = 12
    while off < total:
        length, kind = struct.unpack_from("<II", raw, off)
        payload = raw[off + 8:off + 8 + length]
        if kind == 0x4E4F534A:
            doc = json.loads(payload)
        else:
            blob = bytearray(payload)
        off += 8 + length
    return doc, blob


def acc(doc, blob, i):
    a = doc["accessors"][i]
    v = doc["bufferViews"][a["bufferView"]]
    dt = DTYPE[a["componentType"]]
    w = WIDTH[a["type"]]
    start = v.get("byteOffset", 0) + a.get("byteOffset", 0)
    return np.frombuffer(blob, dt, a["count"] * w, start).reshape(a["count"], w)


def png_size(payload):
    assert payload[:8] == b"\x89PNG\r\n\x1a\n"
    return struct.unpack_from(">II", payload, 16)


def check_glb(path, expect_pbr, expect_joints=56):
    doc, blob = load(path)
    problems = []
    views = doc.get("bufferViews", [])
    spans = []
    for v in views:
        s = v.get("byteOffset", 0)
        e = s + v.get("byteLength", 0)
        if e > len(blob):
            problems.append(f"view overrun {s}:{e}>{len(blob)}")
        spans.append((s, e))
    spans.sort()
    for (a0, a1), (b0, b1) in zip(spans, spans[1:]):
        if b0 < a1:
            problems.append(f"view overlap {a0}:{a1} vs {b0}:{b1}")
    for i, a in enumerate(doc.get("accessors", [])):
        v = views[a["bufferView"]]
        need = a.get("byteOffset", 0) + a["count"] * WIDTH[a["type"]] * np.dtype(DTYPE[a["componentType"]]).itemsize
        if need > v.get("byteLength", 0):
            problems.append(f"accessor {i} overruns view")
    used_views = set()
    for m in doc.get("meshes", []):
        for p in m["primitives"]:
            for a in p["attributes"].values():
                used_views.add(doc["accessors"][a]["bufferView"])
            used_views.add(doc["accessors"][p["indices"]]["bufferView"])
            for t in p.get("targets", []):
                for a in t.values():
                    used_views.add(doc["accessors"][a]["bufferView"])
    for s in doc.get("skins", []):
        if "inverseBindMatrices" in s:
            used_views.add(doc["accessors"][s["inverseBindMatrices"]]["bufferView"])
    orphan_accessors = 0
    for i, a in enumerate(doc.get("accessors", [])):
        if a["bufferView"] not in used_views:
            orphan_accessors += 1
    problems.append(f"orphan_accessors={orphan_accessors}") if orphan_accessors else None

    prim = doc["meshes"][0]["primitives"][0]
    pos = acc(doc, blob, prim["attributes"]["POSITION"]).astype(np.float64)
    nrm = acc(doc, blob, prim["attributes"]["NORMAL"]).astype(np.float64)
    idx = acc(doc, blob, prim["indices"]).reshape(-1, 3).astype(np.int64)
    tris = len(idx)
    joints = len(doc["skins"][0]["joints"])
    targets = len(prim.get("targets", []))
    names = doc["meshes"][0].get("extras", {}).get("targetNames", [])

    # welded smooth normal reference vs stored normal
    tri = pos[idx]
    fn = np.cross(tri[:, 1] - tri[:, 0], tri[:, 2] - tri[:, 0])
    ref = np.zeros_like(pos)
    for k in range(3):
        np.add.at(ref, idx[:, k], fn)
    key = np.round(pos, 6)
    uniq, inv = np.unique(key, axis=0, return_inverse=True)
    grouped = np.zeros((len(uniq), 3))
    np.add.at(grouped, inv, ref)
    lengths = np.linalg.norm(grouped, axis=1)
    # vertices whose welded area sum is numerical sliver noise (<1e-4 in doubled-area units)
    # carry no reliable reference normal; the shipped monk keeps seven such sub-mm corners.
    valid = lengths > 1e-4
    ref = grouped[inv]
    ref /= np.maximum(lengths[inv, None], 1e-12)
    stored = nrm / np.maximum(np.linalg.norm(nrm, axis=1, keepdims=True), 1e-12)
    cos = np.clip((ref * stored).sum(1), -1, 1)
    ang = np.degrees(np.arccos(cos))
    ang[~valid[inv]] = 0.0
    # inverted = triangle wound against every corner normal (same rule as MonkSeamNormalsTest)
    tri_n = fn / np.maximum(np.linalg.norm(fn, axis=1, keepdims=True), 1e-12)
    best = np.max(np.stack([(tri_n * stored[idx[:, k]]).sum(1) for k in range(3)], axis=1), axis=1)
    reversed_tris = int((best < 0).sum())
    # seam copy pairs: welded groups with >1 copy
    order = np.argsort(inv)
    inv_sorted = inv[order]
    bounds = np.flatnonzero(np.diff(inv_sorted)) + 1
    groups = np.split(order, bounds)
    deltas = []
    for g in groups:
        if len(g) > 1:
            deltas.append(float(np.abs(stored[g] - stored[g[0]]).max()))
    seam_max = max(deltas) if deltas else 0.0

    images = []
    tex_by_material = {}
    for m in doc.get("materials", []):
        if m.get("name") == "Skin":
            pbr = m.get("pbrMetallicRoughness", {})
            for k in ("baseColorTexture", "metallicRoughnessTexture"):
                if k in pbr:
                    tex_by_material[k] = pbr[k]["index"]
            if "normalTexture" in m:
                tex_by_material["normalTexture"] = m["normalTexture"]["index"]
    for t in doc.get("textures", []):
        img = doc["images"][t["source"]]
        payload = bytes(blob[views[img["bufferView"]].get("byteOffset", 0):
                              views[img["bufferView"]].get("byteOffset", 0) + views[img["bufferView"]]["byteLength"]])
        w, h = png_size(payload)
        images.append((img["bufferView"], w, h))
    img_views = {i[0] for i in images}
    accessor_views = {a["bufferView"] for a in doc.get("accessors", [])}
    disjoint = len(img_views & accessor_views) == 0
    ink = any(n == "ink" or "iris" in n.lower() for n in [i.get("name") or "" for i in doc.get("images", [])])
    report = {
        "file": path.split("/")[-1],
        "tris": tris, "verts": len(pos), "joints": joints, "targets": targets,
        "mesh_weights": len(doc["meshes"][0].get("weights", [])),
        "target_names": len(names),
        "normal_mean_deg": round(float(ang.mean()), 3),
        "normal_p95_deg": round(float(np.percentile(ang, 95)), 3),
        "normal_inverted_gt90": reversed_tris,
        "seam_normal_delta_max": round(seam_max, 4),
        "orphan_accessors": orphan_accessors,
        "problems": problems,
        "skin_images": images,
        "skin_material_textures": tex_by_material,
        "image_views_disjoint_from_accessors": disjoint,
    }
    if expect_pbr:
        assert "baseColorTexture" in tex_by_material and "normalTexture" in tex_by_material \
            and "metallicRoughnessTexture" in tex_by_material, "missing PBR texture binding"
        sizes = {i[1]: i[2] for i in images}
        assert 2048 in sizes, "no 2K albedo"
    return report


def main(root):
    out = {}
    for name in ("humanoid_athletic.glb", "humanoid_female_athletic.glb", "humanoid_monk.glb"):
        out[name] = check_glb(f"{root}/{name}", expect_pbr=True)
    for name in ("appearance_athletic.glb", "appearance_female_athletic.glb", "appearance_monk.glb"):
        doc, blob = load(f"{root}/{name}")
        views = doc.get("bufferViews", [])
        sizes = []
        for img in doc.get("images", []):
            v = views[img["bufferView"]]
            payload = bytes(blob[v.get("byteOffset", 0):v.get("byteOffset", 0) + v["byteLength"]])
            if payload[:8] == b"\x89PNG\r\n\x1a\n":
                sizes.append(list(png_size(payload)))
        out[name] = {"images": sizes, "png_512": any(s == [512, 512] for s in sizes)}
    print(json.dumps(out, indent=1))


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "app/src/main/assets/characters")
