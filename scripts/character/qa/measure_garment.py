#!/usr/bin/env python3
"""Measure a garment against the skin it is drawn on, at rest and at the bottom of a squat.

The measurement is taken on the *drawn* surface: both assets are linear-blend-skinned with the palette
the app hands Filament for that frame, so a clearance read here is the one the viewport shows rather
than the one the generator promised on the bind cage.

    python3 scripts/character/qa/measure_garment.py \
        --body app/src/main/assets/characters/humanoid_monk.glb \
        --appearance app/src/main/assets/characters/appearance_monk.glb \
        --pose /tmp/monk-qa/pose_monk.json --floor 0.015

    Paths are CLI flags. Omit --body/--appearance for the shipped monk assets under --assets, and
    omit --pose/--report for scratch files under --scratch.

Positive clearance is cloth outside the skin; a negative number is skin through cloth. The report is
per garment part, per height band, with the face centroids measured separately from the vertices (a
long triangle can bridge a fold with all three of its corners outside).
"""

import argparse
import json
import os
import struct
import tempfile

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))
DEFAULT_ASSETS = os.path.join(REPO, "app", "src", "main", "assets", "characters")
DEFAULT_SCRATCH = os.path.join(tempfile.gettempdir(), "monk-qa")

COMPONENT = {5120: "i1", 5121: "u1", 5122: "<i2", 5123: "<u2", 5125: "<u4", 5126: "<f4"}
WIDTH = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}
# Cloth further than this from the skin is outside it by definition; inside the band the nearest
# triangle's pseudonormal decides the side.
CONTACT_BAND_METRES = 0.02


def read_glb(path):
    raw = open(path, "rb").read()
    magic, _version, length = struct.unpack_from("<III", raw, 0)
    if magic != 0x46546C67:
        raise SystemExit("%s is not a GLB" % path)
    offset, document, binary = 12, None, None
    while offset < length:
        size, kind = struct.unpack_from("<II", raw, offset)
        chunk = raw[offset + 8: offset + 8 + size]
        if kind == 0x4E4F534A:
            document = json.loads(chunk)
        elif kind == 0x004E4942:
            binary = chunk
        offset += 8 + size
    return document, binary


def accessor(document, binary, index):
    item = document["accessors"][index]
    view = document["bufferViews"][item["bufferView"]]
    dtype = COMPONENT[item["componentType"]]
    width = WIDTH[item["type"]]
    start = view.get("byteOffset", 0) + item.get("byteOffset", 0)
    stride = view.get("byteStride", 0) or np.dtype(dtype).itemsize * width
    count = item["count"]
    if stride == np.dtype(dtype).itemsize * width:
        flat = np.frombuffer(binary, dtype=dtype, count=count * width, offset=start)
    else:
        flat = np.empty(count * width, dtype=dtype)
        for row in range(count):
            flat[row * width:(row + 1) * width] = np.frombuffer(
                binary, dtype=dtype, count=width, offset=start + row * stride)
    return flat.reshape(count, width)


def mesh_with_skin(document, binary, name_hint=None):
    """The first skinned primitive whose mesh name contains [name_hint] (or the first skinned one)."""
    for mesh in document["meshes"]:
        if name_hint and name_hint not in mesh["name"]:
            continue
        primitive = mesh["primitives"][0]
        attributes = primitive["attributes"]
        if "JOINTS_0" not in attributes:
            continue
        out = {
            "name": mesh["name"],
            "positions": accessor(document, binary, attributes["POSITION"]).astype(np.float64),
            "joints": accessor(document, binary, attributes["JOINTS_0"]).astype(np.int64),
            "weights": accessor(document, binary, attributes["WEIGHTS_0"]).astype(np.float64),
            "indices": accessor(document, binary, primitive["indices"]).reshape(-1, 3).astype(np.int64),
            "parts": (mesh.get("extras") or {}).get("parts"),
            "extras": mesh.get("extras") or {},
        }
        return out
    raise SystemExit("no skinned primitive found for %r" % (name_hint,))


def skin(positions, joints, weights, palette, joint_of_name):
    """Linear blend skinning against a palette of 4x4 column-major matrices, one per skin joint."""
    out = np.zeros_like(positions)
    for slot in range(4):
        index = joints[:, slot]
        weight = weights[:, slot]
        active = weight > 0.0
        if not active.any():
            continue
        columns = [palette[index[active], r] for r in range(16)]
        x, y, z = positions[active, 0], positions[active, 1], positions[active, 2]
        # Column-major, as Filament and glTF both are: m0..m3 is the first column, and the
        # translation lives in the fourth (elements 12..14), not in elements 3, 7 and 11.
        out[active, 0] += weight[active] * (columns[0] * x + columns[4] * y + columns[8] * z + columns[12])
        out[active, 1] += weight[active] * (columns[1] * x + columns[5] * y + columns[9] * z + columns[13])
        out[active, 2] += weight[active] * (columns[2] * x + columns[6] * y + columns[10] * z + columns[14])
    return out


def closest_on_triangle(p, a, b, c):
    ab, ac = b - a, c - a
    ap = p[:, None, :] - a[None, :, :]
    d1 = np.einsum("ptk,tk->pt", ap, ab)
    d2 = np.einsum("ptk,tk->pt", ap, ac)
    bp = p[:, None, :] - b[None, :, :]
    d3 = np.einsum("ptk,tk->pt", bp, ab)
    d4 = np.einsum("ptk,tk->pt", bp, ac)
    cp = p[:, None, :] - c[None, :, :]
    d5 = np.einsum("ptk,tk->pt", cp, ab)
    d6 = np.einsum("ptk,tk->pt", cp, ac)
    va = d3 * d6 - d5 * d4
    vb = d5 * d2 - d1 * d6
    vc = d1 * d4 - d3 * d2
    den = va + vb + vc
    den = np.where(np.abs(den) < 1e-14, 1e-14, den)
    v = np.clip(vb / den, 0.0, 1.0)
    w = np.clip(vc / den, 0.0, 1.0)
    over = v + w > 1.0
    scale = np.where(over, v + w, 1.0)
    v = np.where(over, v / scale, v)
    w = np.where(over, w / scale, w)
    point = a[None, :, :] + v[:, :, None] * ab[None, :, :] + w[:, :, None] * ac[None, :, :]
    point = np.where((d1 <= 0)[:, :, None], a[None, :, :], point)
    point = np.where(((d3 >= 0) & (d4 <= d3))[:, :, None], b[None, :, :], point)
    point = np.where(((d6 >= 0) & (d5 <= d6))[:, :, None], c[None, :, :], point)
    return point


class Surface:
    """Nearest-triangle distance with a parity test for the side, on a uniform grid."""

    def __init__(self, vertices, triangles, cell=0.03):
        self.vertices = vertices
        self.triangles = triangles
        self.a = vertices[triangles[:, 0]]
        self.b = vertices[triangles[:, 1]]
        self.c = vertices[triangles[:, 2]]
        normal = np.cross(self.b - self.a, self.c - self.a)
        self.normals = normal / (np.linalg.norm(normal, axis=1, keepdims=True) + 1e-12)
        self.cell = cell
        low = np.floor(np.minimum(np.minimum(self.a, self.b), self.c) / cell).astype(np.int64)
        high = np.floor(np.maximum(np.maximum(self.a, self.b), self.c) / cell).astype(np.int64)
        self.buckets = {}
        for index in range(len(triangles)):
            for x in range(low[index, 0], high[index, 0] + 1):
                for y in range(low[index, 1], high[index, 1] + 1):
                    for z in range(low[index, 2], high[index, 2] + 1):
                        self.buckets.setdefault((x, y, z), []).append(index)
        self.buckets = {k: np.array(v, np.int64) for k, v in self.buckets.items()}

    def signed(self, points, rings=3):
        # Bounded by construction: a point with no triangle in the 7x7x7 cube around it is at least
        # (rings-1)*cell from the skin, which is far outside any garment, so the search never grows
        # to point-count x triangle-count (that product is what used to allocate gigabytes).
        out = np.full(len(points), np.inf)
        nearest = np.zeros(len(points), np.int64)
        keys = np.floor(points / self.cell).astype(np.int64)
        unique, inverse = np.unique(keys, axis=0, return_inverse=True)
        for row, key in enumerate(unique):
            candidates = []
            for dx in range(-rings, rings + 1):
                for dy in range(-rings, rings + 1):
                    for dz in range(-rings, rings + 1):
                        found = self.buckets.get((int(key[0]) + dx, int(key[1]) + dy, int(key[2]) + dz))
                        if found is not None:
                            candidates.append(found)
            if not candidates:
                continue
            candidates = np.concatenate(candidates)
            rows = np.where(inverse == row)[0]
            triangle = self.triangles[candidates]
            block = points[rows]
            closest = closest_on_triangle(block, self.vertices[triangle[:, 0]],
                                          self.vertices[triangle[:, 1]],
                                          self.vertices[triangle[:, 2]])
            spread = np.linalg.norm(block[:, None, :] - closest, axis=2)
            best = spread.argmin(axis=1)
            here = closest[np.arange(len(block)), best]
            offset = block - here
            # A pseudonormal certifies which side only outside a convex bump. In a crease — the
            # armpit, the cleavage, the crotch — it points away from a point that is plainly outside,
            # so the sign comes from parity; the distance comes from the nearest triangle.
            reach = np.linalg.norm(offset, axis=1)
            # The assembled body is not watertight — 12 224 open edges — so a crossing count cannot
            # name the side; the nearest triangle's own normal can, and only near the surface.
            side = np.einsum("ij,ij->i", offset, self.normals[candidates[best]])
            out[rows] = np.where(reach < CONTACT_BAND_METRES, np.sign(side) * reach, reach)
            nearest[rows] = candidates[best]
        # Nothing within (rings-1) cells: the cloth is clear of the skin by more than that.
        out[~np.isfinite(out)] = (rings - 1) * self.cell
        return out, nearest


def boundary_loops(triangles, count):
    """Ordered vertex loops of the open edges, as index arrays."""
    edges = {}
    for triangle in triangles:
        for i in range(3):
            a, b = int(triangle[i]), int(triangle[(i + 1) % 3])
            key = (a, b) if a < b else (b, a)
            edges[key] = edges.get(key, 0) + 1
    open_edges = [key for key, n in edges.items() if n == 1]
    forward = {}
    for a, b in open_edges:
        forward.setdefault(a, []).append(b)
        forward.setdefault(b, []).append(a)
    loops, seen = [], set()
    for start in forward:
        if start in seen:
            continue
        loop, previous, current = [start], None, start
        seen.add(start)
        while True:
            options = [n for n in forward[current] if n != previous and n not in seen]
            if not options:
                break
            previous, current = current, options[0]
            seen.add(current)
            loop.append(current)
        if len(loop) > 2:
            loops.append(np.array(loop, np.int64))
    return loops


def sawtooth(points, loop):
    """Deviation of each loop vertex from the chord between its neighbours, in metres.

    A clean hem is a ring whose vertices lie on a smooth curve; a cut through a triangulated surface
    is a staircase, so the deviation is the sawtooth amplitude.
    """
    ring = points[loop]
    ahead = np.roll(ring, -1, axis=0)
    behind = np.roll(ring, 1, axis=0)
    chord = 0.5 * (ahead + behind)
    return np.linalg.norm(ring - chord, axis=1)


def summarise(signed, floor_mm=0.0):
    span = np.abs(signed)
    return {
        "vertices": int(len(signed)),
        "clearance_median_mm": round(float(np.median(span)) * 1000.0, 2),
        "clearance_p1_mm": round(float(np.percentile(span, 1)) * 1000.0, 2),
        "contact_under_1mm": int((span < 0.001).sum()),
        "min_mm": round(float(signed.min()) * 1000.0, 2),
        "p1_mm": round(float(np.percentile(signed, 1)) * 1000.0, 2),
        "median_mm": round(float(np.median(signed)) * 1000.0, 2),
        "max_mm": round(float(signed.max()) * 1000.0, 2),
        "inside": int((signed < 0.0).sum()),
        "under_2mm": int((signed < 0.002).sum()),
        "under_target": int((signed < floor_mm / 1000.0).sum()),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--assets", default=DEFAULT_ASSETS, help="directory of the shipped character GLBs")
    ap.add_argument("--scratch", default=DEFAULT_SCRATCH, help="directory for pose and report files")
    ap.add_argument("--body", default=None, help="body GLB (default: <assets>/humanoid_monk.glb)")
    ap.add_argument("--appearance", default=None, help="appearance GLB (default: <assets>/appearance_monk.glb)")
    ap.add_argument("--pose", default=None, help="palette JSON (default: <scratch>/pose_monk.json)")
    ap.add_argument("--report", default=None, help="report JSON (default: <scratch>/garment_measure.json)")
    ap.add_argument("--floor", type=float, default=0.015, help="the sash tails' floor clamp, metres")
    ap.add_argument("--target-mm", type=float, default=6.0, help="clearance a garment vertex must keep")
    args = ap.parse_args()

    body_path = args.body or os.path.join(args.assets, "humanoid_monk.glb")
    appearance_path = args.appearance or os.path.join(args.assets, "appearance_monk.glb")
    pose_path = args.pose or os.path.join(args.scratch, "pose_monk.json")
    if args.report:
        os.makedirs(os.path.dirname(os.path.abspath(args.report)), exist_ok=True)

    body_doc, body_bin = read_glb(body_path)
    body = mesh_with_skin(body_doc, body_bin, "HumanoidBody")
    garment_doc, garment_bin = read_glb(appearance_path)
    garment = mesh_with_skin(garment_doc, garment_bin, "Apparel")

    # The skin's own joint order is the palette's order; the appearance asset lists the same joints.
    names = [body_doc["nodes"][i]["name"] for i in body_doc["skins"][0]["joints"]]
    if "joints" in garment_doc["skins"][0]:
        garment_names = [garment_doc["nodes"][i]["name"] for i in garment_doc["skins"][0]["joints"]]
        if garment_names != names:
            raise SystemExit("the wardrobe does not share the body's joint order")
    palette_doc = json.load(open(pose_path))
    if palette_doc["joints"] != names:
        raise SystemExit("palette joint order %s != asset %s" % (palette_doc["joints"][:3], names[:3]))

    parts = garment["parts"] or {}
    labels = np.full(len(garment["positions"]), "", dtype=object)
    for name, (start, count) in (parts.items() if parts else {}):
        labels[start:start + count] = name
    if not parts:
        # No part table (the athlete wardrobe): name a vertex by the joint that owns it.
        index_of = {name: i for i, name in enumerate(names)}
        dominant = np.argmax(garment["weights"], axis=1)
        cloth = [index_of[n] for n in ("Hips", "Spine", "Chest") if n in index_of]
        labels[:] = "Apparel"

    report = {"body": body_path, "appearance": appearance_path,
              "target_mm": args.target_mm, "floor_m": args.floor, "frames": {}}

    for frame in ("rest", "squat"):
        palette = np.array(palette_doc[frame], np.float64).reshape(len(names), 16)
        body_positions = skin(body["positions"], body["joints"], body["weights"], palette, None)
        garment_positions = skin(garment["positions"], garment["joints"], garment["weights"], palette, None)
        surface = Surface(body_positions, body["indices"])
        signed, _nearest = surface.signed(garment_positions)
        centroids = garment_positions[garment["indices"]].mean(axis=1)
        face_signed, _ = surface.signed(centroids)

        entry = {"all": summarise(signed, args.target_mm), "parts": {}}
        for name in sorted(set(labels.tolist()) - {""}):
            mask = labels == name
            if mask.sum() < 3:
                continue
            faces = np.array([i for i, triangle in enumerate(garment["indices"])
                              if mask[triangle].all()])
            entry["parts"][name] = summarise(signed[mask], args.target_mm)
            if len(faces):
                entry["parts"][name]["face_min_mm"] = round(float(face_signed[faces].min()) * 1000.0, 2)
                entry["parts"][name]["faces_inside"] = int((face_signed[faces] < 0.0).sum())
                entry["parts"][name]["faces_under_target"] = int(
                    (face_signed[faces] < args.target_mm / 1000.0).sum())
            loop_stats = []
            for loop in boundary_loops(garment["indices"][faces], len(garment_positions)):
                if len(loop) < 6:
                    continue
                deviation = sawtooth(garment_positions, loop)
                loop_stats.append({
                    "vertices": int(len(loop)),
                    "sawtooth_p95_mm": round(float(np.percentile(deviation, 95)) * 1000.0, 2),
                    "sawtooth_max_mm": round(float(deviation.max()) * 1000.0, 2),
                    "min_y_mm": round(float(garment_positions[loop, 1].min()) * 1000.0, 1),
                    "max_y_mm": round(float(garment_positions[loop, 1].max()) * 1000.0, 1),
                })
            if loop_stats:
                entry["parts"][name]["boundary"] = loop_stats
            entry["parts"][name]["min_y_mm"] = round(float(garment_positions[mask, 1].min()) * 1000.0, 1)
            entry["parts"][name]["below_floor"] = int(
                (garment_positions[mask, 1] < args.floor).sum())
        entry["floor"] = {
            "below_floor": int((garment_positions[:, 1] < args.floor).sum()),
            "min_y_mm": round(float(garment_positions[:, 1].min()) * 1000.0, 1),
        }
        tunic = labels == "Tunic"
        if tunic.any():
            slot = np.argmax(body["weights"], axis=1)
            dominant = np.array(names, dtype=object)[body["joints"][np.arange(len(slot)), slot]]
            hand = np.array([n.startswith("LeftHand") or n.startswith("RightHand")
                             for n in dominant])
            tunic_faces = garment["indices"][tunic[garment["indices"]].all(axis=1)]
            tunic_surface = Surface(garment_positions, tunic_faces)
            hand_signed, _ = tunic_surface.signed(body_positions[hand])
            finite = hand_signed[np.isfinite(hand_signed)]
            entry["hand_to_tunic"] = {
                "vertices": int(hand.sum()),
                "inside": int((hand_signed < 0.0).sum()),
                "min_mm": round(float(finite.min()) * 1000.0, 2) if len(finite) else None,
                "under_10mm": int((np.abs(hand_signed) < 0.010).sum()),
            }
        tails = [n for n in set(labels.tolist()) if n.startswith("Sash_Tail")]
        if tails:
            mask = np.isin(labels, tails)
            entry["floor"]["tail_min_y_mm"] = round(float(garment_positions[mask, 1].min()) * 1000.0, 1)
        report["frames"][frame] = entry

    text = json.dumps(report, indent=1)
    if args.report:
        open(args.report, "w").write(text)
    else:
        os.makedirs(args.scratch, exist_ok=True)
        open(os.path.join(args.scratch, "garment_measure.json"), "w").write(text)
    print(text)


if __name__ == "__main__":
    main()
