#!/usr/bin/env python3
"""Replace the compression garment's lingering nearest-vertex skin weights with
exact barycentric body-surface skin weights.

The garment vertices are projected onto the body's compression-bone surface and
receive the interpolated body weights, so deep-squat LBS + PSD morphs keep the
fabric matched to the skin (the previous nearest-vertex projection left 6.5% of
garment vertices with a different dominant bone and up to 1.5 L1 weight error,
which let the glutes/back poke through in deep flexion).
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
PAIRS = [("humanoid_athletic.glb", "appearance_athletic.glb"),
         ("humanoid_female_athletic.glb", "appearance_female_athletic.glb")]


def names_of(doc):
    return [doc["nodes"][k].get("name") for k in doc["skins"][0]["joints"]]


def write_accessor(doc, blob, index, values):
    acc = doc["accessors"][index]
    view = doc["bufferViews"][acc["bufferView"]]
    width = dgf.glb_components(acc)
    encoded = dgf.encode_component(np.asarray(values), acc["componentType"], acc.get("normalized", False)).reshape(-1)
    dtype = {5120: np.int8, 5121: np.uint8, 5122: np.int16, 5123: np.uint16,
             5125: np.uint32, 5126: np.float32}[acc["componentType"]]
    start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
    stride = view.get("byteStride", 0) or (np.dtype(dtype).itemsize * width)
    if stride != np.dtype(dtype).itemsize * width:
        for row in range(acc["count"]):
            chunk = encoded[row * width:(row + 1) * width].astype(dtype).tobytes()
            at = start + row * stride
            blob[at:at + len(chunk)] = chunk
    else:
        blob[start:start + encoded.astype(dtype).nbytes] = encoded.astype(dtype).tobytes()


def fix_pair(body_name, app_name):
    bdoc, bblob = mg.read_glb(str(ASSETS / body_name))
    adoc, ablob = mg.read_glb(str(ASSETS / app_name))
    ablob = bytearray(ablob)
    bnames = names_of(bdoc)
    anames = names_of(adoc)
    assert bnames == anames, "body/appearance joint order mismatch"
    bprim = next(m for m in bdoc["meshes"] if m["name"] == "HumanoidBody")["primitives"][0]
    aprim = next(m for m in adoc["meshes"] if m["name"] == "Apparel_CompressionSet")["primitives"][0]
    bpos = mg.accessor(bdoc, bblob, bprim["attributes"]["POSITION"]).astype(np.float64)
    bj = mg.accessor(bdoc, bblob, bprim["attributes"]["JOINTS_0"]).astype(np.int64)
    bw = mg.accessor(bdoc, bblob, bprim["attributes"]["WEIGHTS_0"]).astype(np.float64)
    if bw.max() > 1.5:
        bw /= 65535.0
    dense = np.zeros((len(bpos), len(bnames)))
    np.add.at(dense, (np.repeat(np.arange(len(bpos)), 4), bj.reshape(-1)), bw.reshape(-1))
    surface = dgf.BodySurface(bdoc, bblob, bnames, dgf.COMPRESSION_BONES)
    apos = mg.accessor(adoc, ablob, aprim["attributes"]["POSITION"]).astype(np.float64)
    _c, bary, nearest, _signed, _dist = surface.project(apos)
    shorts = apos[:, 1] < 1.10
    sh = np.flatnonzero(shorts)
    tri = surface.faces[nearest[sh]]
    # Extra smooth saturation clearance on the shorts only, over concavities
    # (glutes/lower back/waist/hips) so body triangle interiors cannot bridge
    # through the cloth during flexion; female top retains its authored fit.
    nrm = surface.normals_at(nearest[sh], bary[sh])
    pos_new = apos.copy()
    pos_new[sh] += nrm * 0.0025
    write_accessor(adoc, ablob, aprim["attributes"]["POSITION"], pos_new)
    # keep the 4 strongest influences, renormalize, drop tiny
    exp = np.einsum("pk,pkj->pj", bary[sh], dense[tri])
    order = np.argsort(-exp, axis=1)[:, :4]
    w4 = np.take_along_axis(exp, order, axis=1)
    w4[w4 < 1e-5] = 0.0
    w4 /= np.maximum(w4.sum(axis=1, keepdims=True), 1e-12)
    joints_cur = mg.accessor(adoc, ablob, aprim["attributes"]["JOINTS_0"]).astype(np.int64).copy()
    weights_cur = mg.accessor(adoc, ablob, aprim["attributes"]["WEIGHTS_0"]).astype(np.float64).copy()
    joints_cur[sh] = order
    weights_cur[sh] = w4
    write_accessor(adoc, ablob, aprim["attributes"]["JOINTS_0"], joints_cur)
    write_accessor(adoc, ablob, aprim["attributes"]["WEIGHTS_0"], weights_cur)
    # clear stale weights? JOINTS_1/WEIGHTS_1 not present in appearance skin
    assert "JOINTS_1" not in aprim["attributes"]
    dgf.write_glb(ASSETS / app_name, adoc, ablob)
    oldj = mg.accessor(adoc, ablob, aprim["attributes"]["JOINTS_0"]).astype(np.int64)
    oldw = mg.accessor(adoc, ablob, aprim["attributes"]["WEIGHTS_0"]).astype(np.float64)
    print(f"{app_name}: barycentric weights written for {int(shorts.sum())} shorts vertices")


if __name__ == "__main__":
    for b, a in PAIRS:
        fix_pair(b, a)
