#!/usr/bin/env python3
"""Rewrite the compression-set (briefs) skin weights against the body they sit on.

The fitted briefs borrowed the nearest skin's weights, which give the crotch one leg and the other
leg's zero; the panel then tears along the back midline when the thighs separate. This pass keeps
the nearest-skin field on the sides, fades it into a symmetric 50/25/25 pelvis share at the midline,
and diffuses the result until the field has no step a fold can pull apart. Geometry is untouched.
"""
import argparse
import json
import os
import sys
import tempfile

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))
MPFB = os.path.join(REPO, "scripts", "character", "mpfb")
sys.path.insert(0, MPFB)
import export_glb as eg  # noqa: E402

MAX_INFLUENCES = 4
GARMENT_BONES = ("Hips", "Spine", "Chest", "LeftShoulder", "RightShoulder", "LeftScapula",
                 "RightScapula", "LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg")
PART = "Apparel_CompressionSet"


def _dense(glb):
    document, binary = eg._read_glb(glb)
    primitive = eg._skinned_primitive(document)
    attributes = primitive["attributes"]
    names = [document["nodes"][i]["name"] for i in document["skins"][0]["joints"]]
    joints = eg._accessor(document, binary, attributes["JOINTS_0"]).astype(np.int64)
    weights = eg._accessor(document, binary, attributes["WEIGHTS_0"]).astype(np.float64)
    dense = np.zeros((len(joints), len(names)))
    np.add.at(dense, (np.repeat(np.arange(len(joints)), weights.shape[1]), joints.reshape(-1)),
              weights.reshape(-1))
    dense /= np.maximum(dense.sum(axis=1, keepdims=True), 1e-12)
    positions = eg._accessor(document, binary, attributes["POSITION"]).astype(np.float64)
    return document, binary, names, positions, dense


def rebuild(appearance, body, out, iterations=14):
    document, binary = eg._read_glb(appearance)
    if binary is None:
        raise SystemExit("appearance asset has no binary chunk")
    binary = bytearray(binary)
    mesh = next(m for m in document["meshes"] if m.get("name") == PART)
    primitive = next(p for p in mesh["primitives"] if "JOINTS_0" in p["attributes"])
    attributes = primitive["attributes"]
    names = [document["nodes"][i]["name"] for i in document["skins"][0]["joints"]]
    positions = eg._accessor(document, binary, attributes["POSITION"]).astype(np.float64)
    packed = eg._accessor(document, binary, attributes["JOINTS_0"]).astype(np.int64)
    dense = np.zeros((len(positions), len(names)))
    np.add.at(dense, (np.repeat(np.arange(len(positions)), packed.shape[1]), packed.reshape(-1)),
              eg._accessor(document, binary, attributes["WEIGHTS_0"]).reshape(-1))
    dense /= np.maximum(dense.sum(axis=1, keepdims=True), 1e-12)
    faces = eg._accessor(document, binary, primitive["indices"]).astype(np.int64).reshape(-1, 3)

    _, _, body_names, body_positions, body_weights = _dense(body)
    shared = [n for n in GARMENT_BONES if n in names and n in body_names]
    columns = [names.index(n) for n in shared]
    body_columns = [body_names.index(n) for n in shared]

    nearest = np.zeros(len(positions), dtype=np.int64)
    for start in range(0, len(positions), 64):
        rows = np.arange(start, min(start + 64, len(positions)))
        gap = ((positions[rows, None, :] - body_positions[None, :, :]) ** 2).sum(axis=2)
        nearest[rows] = gap.argmin(axis=1)
    field = np.zeros_like(dense)
    field[:, columns] = body_weights[nearest][:, body_columns]
    total = field.sum(axis=1, keepdims=True)
    field = np.divide(field, total, out=np.zeros_like(field), where=total > 1e-9)
    field[total[:, 0] <= 1e-9, names.index("Hips")] = 1.0

    x = np.abs(positions[:, 0])
    y = positions[:, 1]
    fade = (np.clip((0.045 - x) / 0.020, 0.0, 1.0)
            * np.clip((y - 0.760) / 0.020, 0.0, 1.0)
            * np.clip((0.980 - y) / 0.020, 0.0, 1.0))
    fade = fade * fade * (3.0 - 2.0 * fade)
    # The pelvis share is for the crotch, which has to stay one surface when the thighs split. Above
    # the hip crease it is wrong: a waistband pinned 50/50 to the pelvis holds still while the belly,
    # which the spine carries, swings through it at the bottom of a squat. Hand the band back to the
    # skin's own field from 0.90 m up, so it rides the abdomen instead of the hip.
    abdomen = np.clip((y - 0.840) / 0.040, 0.0, 1.0)
    fade = fade * (1.0 - abdomen)
    share = np.zeros_like(field)
    share[:, names.index("Hips")] = 0.5
    share[:, names.index("LeftUpLeg")] = 0.25
    share[:, names.index("RightUpLeg")] = 0.25
    field = (1.0 - fade[:, None]) * field + fade[:, None] * share
    field /= np.maximum(field.sum(axis=1, keepdims=True), 1e-12)
    field = eg.smooth_weights(field, faces, positions, iterations=iterations, blend=0.5,
                              threshold=0.0)
    field /= np.maximum(field.sum(axis=1, keepdims=True), 1e-12)

    order = np.argsort(-field, axis=1)[:, :MAX_INFLUENCES]
    picked = np.take_along_axis(field, order, axis=1)
    picked[picked < 1e-4] = 0.0
    picked /= picked.sum(axis=1, keepdims=True)
    rank = np.argsort(-picked, axis=1)
    picked = np.take_along_axis(picked, rank, axis=1)
    order = np.take_along_axis(order, rank, axis=1)

    eg._store(document, binary, attributes["JOINTS_0"], order.astype(np.uint8))
    eg._store(document, binary, attributes["WEIGHTS_0"], picked.astype(np.float32))
    eg._write_glb(out, document, binary)
    return {
        "asset": os.path.basename(out),
        "vertices": int(len(positions)),
        "symmetrised": int((fade > 0.99).sum()),
        "blended": int(((fade >= 0.01) & (fade <= 0.99)).sum()),
        "iterations": iterations,
        "influences_max": int((picked > 1e-5).sum(axis=1).max()),
        "weights_sum_min": round(float(picked.sum(axis=1).min()), 6),
        "bytes": os.path.getsize(out),
    }


def main():
    parser = argparse.ArgumentParser()
    default_assets = os.path.join(REPO, "app", "src", "main", "assets", "characters")
    default_scratch = os.path.join(tempfile.gettempdir(), "monk-qa")
    parser.add_argument("--assets", default=default_assets, help="directory of the shipped character GLBs")
    parser.add_argument("--scratch", default=default_scratch, help="directory for the rewritten GLB")
    parser.add_argument("--appearance", default=None,
                        help="appearance GLB (default: <assets>/appearance_female_athletic.glb)")
    parser.add_argument("--body", default=None,
                        help="body GLB (default: <assets>/humanoid_female_athletic.glb)")
    parser.add_argument("--out", default=None, help="output GLB (default: <scratch>/briefs_reweighted.glb)")
    parser.add_argument("--iterations", type=int, default=14)
    args = parser.parse_args()
    appearance = args.appearance or os.path.join(args.assets, "appearance_female_athletic.glb")
    body = args.body or os.path.join(args.assets, "humanoid_female_athletic.glb")
    out = args.out or os.path.join(args.scratch, "briefs_reweighted.glb")
    os.makedirs(os.path.dirname(os.path.abspath(out)), exist_ok=True)
    report = rebuild(appearance, body, out, args.iterations)
    print("BRIEFS " + json.dumps(report))


if __name__ == "__main__":
    main()
