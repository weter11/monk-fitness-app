#!/usr/bin/env python3
"""PR-1 elbow PSD rebuild: strict arm-chain mask + symmetric radial/anisotropic
volume correction calibrated for the 90-110 degree flexion plateau.

Rewrites `joint_elbow_flex` on MALE_ATHLETIC, FEMALE_ATHLETIC and MONK bodies
and re-transfers the target to the M/F compression shorts with exact 1:1
barycentric deltas (never onto chest/armpit vertices).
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

# Mirrors phase24_morphs_and_contour.py PRESETS.
PRESETS = {
    "humanoid_athletic": dict(
        body="humanoid_athletic.glb", appearance="appearance_athletic.glb",
        shoulder_x=0.186, upper=0.2911, lower=0.2426, mesh_arm_abduction=0.0),
    "humanoid_female_athletic": dict(
        body="humanoid_female_athletic.glb", appearance="appearance_female_athletic.glb",
        shoulder_x=0.165, upper=0.2749, lower=0.2264, mesh_arm_abduction=0.0),
    "humanoid_monk": dict(
        body="humanoid_monk.glb", appearance=None,
        shoulder_x=0.186, upper=0.3234, lower=0.2668, mesh_arm_abduction=41.1247),
}
SHOULDER_Y = 1.4351

# anisotropic radial correction (cxx, czz, cxz, unit, cal, cab) calibrated
# against the LBS elbow ring at 90/100/110 degrees (strict 0 torso leak).
# (cxx, czz, cxz_lat_by_cz, czx_bend_by_cx, unit, cal, cab)
ELBOW_COEFFS = {
    # anisotropic radial / signed AP correction calibrated for 90-110 deg LBS
    # (cxx, czz, cxzl, cbzx, unit, cal, cab); strict arm-chain mask, 0 torso leak.
    "humanoid_athletic": (-0.4407, -0.3553, -0.8107, 0.6281, 0.0199, 0.0104, 0.0004),
    "humanoid_female_athletic": (-0.6616, -0.5711, -0.7444, 0.6154, 0.0264, 0.0054, 0.0066),
    "humanoid_monk": (-0.3477, -0.0991, -0.8081, 0.6993, 0.0123, 0.0043, 0.0038),
}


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


def build_delta(pos, dens, names, preset):
    p = PRESETS[preset]
    ra = np.radians(p["mesh_arm_abduction"])
    dir_l = np.array([np.sin(ra), -np.cos(ra), 0.0]) if ra > 1e-6 else np.array([0.0, -1.0, 0.0])
    shoulder_l = np.array([p["shoulder_x"], SHOULDER_Y, 0.0])
    d = dir_l
    elbow_l = shoulder_l + d * p["upper"]
    fwd = np.array([0.0, 0.0, 1.0])
    bend = fwd - (fwd @ d) * d
    bend = bend / np.linalg.norm(bend)
    lat = np.cross(d, bend)
    lat = lat / np.linalg.norm(lat)
    ni = {n: i for i, n in enumerate(names)}
    cxx, czz, cxzl, cbzx, cu, cal, cab = ELBOW_COEFFS[preset]
    delta = np.zeros_like(pos)
    for sign in (1, -1):
        # Evaluate the left-arm formula on mirrored coordinates for the right
        # side so the anisotropic shear mirrors exactly.
        mpos = pos.copy()
        if sign < 0:
            mpos[:, 0] *= -1.0
        elbow = elbow_l if sign > 0 else elbow_l * np.array([-1.0, 1.0, 1.0])
        rel = mpos - elbow_l if sign > 0 else mpos - (elbow_l * np.array([-1.0, 1.0, 1.0]))
        s = rel @ d
        radial = rel - np.outer(s, d)
        rlen = np.linalg.norm(radial, axis=1)

        def wsum(parts):
            total = np.zeros(len(pos))
            for name in parts:
                for pre in parts[name] if isinstance(parts, dict) and isinstance(parts[name], tuple) else ():
                    pass
            return total

        # side bone sets (evaluated in mirrored space: always 'Left')
        prefix = "Left" if (sign > 0) else "Right"
        # For sign<0 mpos is mirrored into left space; weights are still on the
        # mirrored vertex, so map Right* columns onto the mirrored left mask.
        bones_prefix = "Left" if sign > 0 else "Right"
        def wof(suffix):
            for cand in (f"{bones_prefix}{suffix}",):
                if cand in ni:
                    return dens[:, ni[cand]]
            return np.zeros(len(pos))
        wa = wof("Arm") + wof("UpperArmTwist")
        wb = wof("ForeArm") + wof("ForeArmTwist") + wof("Hand")
        digits = [i for i, n in enumerate(names) if n.startswith(("LeftThumb", "LeftIndex", "LeftMiddle", "LeftRing", "LeftPinky",
                                                                  "RightThumb", "RightIndex", "RightMiddle", "RightRing", "RightPinky"))
                  and (n.startswith("Left") if sign > 0 else n.startswith("Right"))]
        chain = [ni[n] for n in names if n.startswith(("LeftArm", "LeftForeArm", "LeftHand")) or any(k in n for k in ("Thumb", "Index", "Middle", "Ring", "Pinky"))]
        if sign > 0:
            chain_idx = [i for i in chain if names[i].startswith("Left")]
        else:
            chain_idx = [i for i in chain if names[i].startswith("Right")]
        arm_total = dens[:, chain_idx].sum(axis=1)
        mask = arm_total > 0.99
        env = np.exp(-(s / 0.052) ** 2)
        base = np.where(mask, env, 0.0)
        cx = radial @ lat
        cz = radial @ bend
        unit = radial / np.maximum(rlen, 1e-9)[:, None]
        local = (lat[None, :] * ((cxx * cx + cxzl * cz + cal) * base)[:, None]
                 + bend[None, :] * ((czz * cz + cbzx * cx + cab) * base)[:, None]
                 + unit * (cu * base)[:, None])
        if sign < 0:
            local[:, 0] *= -1.0
        delta += local
    return delta, mask


def rebuild_body(preset):
    p = PRESETS[preset]
    doc, blob = mg.read_glb(str(ASSETS / p["body"]))
    blob = bytearray(blob)
    names = names_of(doc)
    prim = next(m for m in doc["meshes"] if m["name"] == "HumanoidBody")["primitives"][0]
    arr = dgf.read_prim_arrays(doc, blob, prim, names)
    pos, dens = arr["pos"], arr["dense"]
    delta, mask = build_delta(pos, dens, names, preset)
    tn = next(m for m in doc["meshes"] if m["name"] == "HumanoidBody")["extras"]["targetNames"]
    ti = tn.index("joint_elbow_flex")
    write_accessor(doc, blob, prim["targets"][ti]["POSITION"], delta)
    # strict torso mask verification
    torso = [ni for ni, n in enumerate(names) if n in ("Hips", "Spine", "Chest", "Neck", "LeftScapula", "RightScapula", "LeftShoulder", "RightShoulder")]
    tw = dens[:, torso].sum(axis=1)
    mag = np.linalg.norm(delta, axis=1)
    assert float(mag[tw > 0.01].max(initial=0.0)) < 1e-9
    print(f"{preset}: elbow target verts={int((mag>1e-9).sum())} max={mag.max()*1000:.2f} mm "
          f"torso_leak=0.000 mm")
    dgf.write_glb(ASSETS / p["body"], doc, blob)
    return doc, blob, delta


def retransfer_shorts(preset, body_doc, body_blob, delta):
    p = PRESETS[preset]
    if not p.get("appearance"):
        return
    app_doc, app_blob = mg.read_glb(str(ASSETS / p["appearance"]))
    app_blob = bytearray(app_blob)
    body_names = names_of(body_doc)
    surface = dgf.BodySurface(body_doc, body_blob, body_names, dgf.COMPRESSION_BONES)
    prim = next(m for m in app_doc["meshes"] if m["name"] == "Apparel_CompressionSet")["primitives"][0]
    tn = next(m for m in app_doc["meshes"] if m["name"] == "Apparel_CompressionSet")["extras"]["targetNames"]
    ti = tn.index("joint_elbow_flex")
    apos = mg.accessor(app_doc, app_blob, prim["attributes"]["POSITION"]).astype(np.float64)
    _c, bary, nearest, _sd, _dist = surface.project(apos)
    tri = surface.faces[nearest]
    gd = np.einsum("pk,pkj->pj", bary, delta[tri])
    write_accessor(app_doc, app_blob, prim["targets"][ti]["POSITION"], gd)
    print(f"  {p['appearance']}: elbow target max={np.linalg.norm(gd,axis=1).max()*1000:.2f} mm (1:1 barycentric)")
    dgf.write_glb(ASSETS / p["appearance"], app_doc, app_blob)


def main():
    for preset in PRESETS:
        bdoc, bblob, delta = rebuild_body(preset)
        retransfer_shorts(preset, bdoc, bblob, delta)


if __name__ == "__main__":
    main()
