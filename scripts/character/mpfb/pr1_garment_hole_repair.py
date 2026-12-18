#!/usr/bin/env python3
"""Close the small missing-face holes in Apparel_CompressionSet by collapsing
each tiny boundary loop onto one point seated 3 mm outside the body surface.
This removes the visible skin patches through the shorts without adding
triangles (the wardrobe triangle budget is exactly the body's cost), while
leaving the waist, leg, neck and armhole openings untouched."""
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
PAIRS = [("humanoid_athletic.glb", "appearance_athletic.glb"),
         ("humanoid_female_athletic.glb", "appearance_female_athletic.glb")]


def collapse_small_holes(app_name, body_name):
    adoc, ablob = mg.read_glb(str(ASSETS / app_name))
    ablob = bytearray(ablob)
    mesh = next(x for x in adoc["meshes"] if x["name"] == "Apparel_CompressionSet")
    prim = mesh["primitives"][0]
    pos = mg.accessor(adoc, ablob, prim["attributes"]["POSITION"]).astype(np.float64)
    faces = mg.accessor(adoc, ablob, prim["indices"]).astype(np.int64).reshape(-1, 3)
    edges = defaultdict(int)
    directed = {}
    for fi, (a, b, c) in enumerate(faces):
        for u, v in ((int(a), int(b)), (int(b), int(c)), (int(c), int(a))):
            edges[tuple(sorted((u, v)))] += 1
            directed[(u, v)] = fi
    be = [(u, v) for (u, v) in directed if edges[tuple(sorted((u, v)))] == 1]
    nxt = defaultdict(list)
    for u, v in be:
        nxt[v].append(u)
    used = set()
    loops = []
    for u, v in be:
        if (u, v) in used:
            continue
        used.add((u, v))
        cyc = [v, u]
        cur = u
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
    bdoc, bblob = mg.read_glb(str(ASSETS / body_name))
    names = [bdoc["nodes"][k].get("name") for k in bdoc["skins"][0]["joints"]]
    surface = dgf.BodySurface(bdoc, bblob, names, dgf.COMPRESSION_BONES)
    for cyc in loops:
        center = pos[cyc].mean(axis=0)
        if center[1] >= 1.10:
            continue  # female top keeps its authored fit/clearance
        cc, bary, nearest, signed, _dist = surface.project(center[None, :])
        nn = surface.normals_at(nearest, bary)[0]
        if signed[0] < 0.003:
            center = cc[0] + nn * 0.003
        pos[cyc] = center
    acc = adoc["accessors"][prim["attributes"]["POSITION"]]
    view = adoc["bufferViews"][acc["bufferView"]]
    arr = dgf.encode_component(pos, acc["componentType"], acc.get("normalized", False))
    start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
    ablob[start:start + arr.astype(np.float32).nbytes] = arr.astype(np.float32).tobytes()
    dgf.write_glb(ASSETS / app_name, adoc, ablob)
    print(f"{app_name}: collapsed {len(loops)} small garment holes")


if __name__ == "__main__":
    for b, a in PAIRS:
        collapse_small_holes(a, b)
