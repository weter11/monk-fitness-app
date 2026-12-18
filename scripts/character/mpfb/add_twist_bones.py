#!/usr/bin/env python3
"""Add swing-twist helper bones to the shipped Phase 2 character GLBs.

Stage 2.3 adds a proximal upper-arm twist bone and a forearm twist bone per
side.  They are inserted right after the shared 52-joint humanoid prefix so
the cloth bones and Ground keep their relative order (and Ground stays last).

  * Existing nodes, their translations and their inverse bind matrices are
    copied byte-for-byte: arm bone lengths stay identical (0.0 mm change).
  * The twist nodes are zero-offset children of LeftArm / LeftForeArm and
    RightArm / RightForeArm, with the same inverse bind as their parent.
  * Body skinning receives a linear twist gradient: forearm 0% at the elbow to
    95% at the wrist, upper arm 95% at the deltoid tapering to 0% at the elbow.
    The primary arm/forearm bones carry the complementary axial twist in the
    retargeter so the authored rotation reaches 100% at the hand/shoulder.
  * Garment weights take the twist fraction field from the body via
    barycentric projection on the closest body triangle, then move the same
    fraction of the dominant arm weight onto the matching twist bone.
  * Appearance and body share the exact same joint palette order.

Usage:
  python3 scripts/character/mpfb/add_twist_bones.py --apply
"""
from __future__ import annotations

import argparse
import copy
import sys
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
QA = HERE.parent / "qa"
if str(QA) not in sys.path:
    sys.path.insert(0, str(QA))
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))
import measure_garment as mg  # noqa: E402
import dynamic_garment_fix as dgf  # noqa: E402

ASSETS = HERE.parent.parent.parent / "app" / "src" / "main" / "assets" / "characters"

BASE_PREFIX = 52
TWIST_NAMES = [
    "LeftUpperArmTwist",
    "RightUpperArmTwist",
    "LeftForeArmTwist",
    "RightForeArmTwist",
]
TWIST_PARENT = {
    "LeftUpperArmTwist": "LeftArm",
    "RightUpperArmTwist": "RightArm",
    "LeftForeArmTwist": "LeftForeArm",
    "RightForeArmTwist": "RightForeArm",
}
PRIMARY_FOR_TWIST = {
    "LeftUpperArmTwist": "LeftArm",
    "RightUpperArmTwist": "RightArm",
    "LeftForeArmTwist": "LeftForeArm",
    "RightForeArmTwist": "RightForeArm",
}
# Fraction of the remaining arm-bone weight moved to the twist bone.
UPPER_DELTOID_FACTOR = 0.95
FOREARM_WRIST_FACTOR = 1.0

BODIES = [
    ("humanoid_athletic.glb", "appearance_athletic.glb"),
    ("humanoid_female_athletic.glb", "appearance_female_athletic.glb"),
    ("humanoid_monk.glb", "appearance_monk.glb"),
]
GARMENTS = ["Apparel_CompressionSet", "Apparel_ShaolinRobe"]
# Mesh bind stance vs node bind stance (CharacterPreset.meshArmAbductionDegrees).
MESH_ABDUCTION = {
    "humanoid_athletic.glb": 0.0,
    "humanoid_female_athletic.glb": 0.0,
    "humanoid_monk.glb": 41.1247,
}
NODE_ABDUCTION_DEGREES = 41.1247


def write_accessor(doc: dict, blob: bytearray, index: int, values: np.ndarray) -> None:
    """Write back an existing (non-interleaved or interleaved) accessor."""
    acc = doc["accessors"][index]
    view = doc["bufferViews"][acc["bufferView"]]
    ct = acc["componentType"]
    width = dgf.glb_components(acc)
    dtype = {5120: np.int8, 5121: np.uint8, 5122: np.int16, 5123: np.uint16,
             5125: np.uint32, 5126: np.float32}[ct]
    normalized = acc.get("normalized", False)
    encoded = dgf.encode_component(np.asarray(values), ct, normalized).reshape(-1)
    start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
    stride = view.get("byteStride", 0) or (np.dtype(dtype).itemsize * width)
    raw = encoded.astype(dtype).tobytes()
    if strided := stride != np.dtype(dtype).itemsize * width:
        for row in range(acc["count"]):
            chunk = encoded[row * width:(row + 1) * width].astype(dtype).tobytes()
            at = start + row * stride
            blob[at:at + len(chunk)] = chunk
    if not strided:
        blob[start:start + len(raw)] = raw


def joint_names(doc: dict) -> list[str]:
    nodes = doc["nodes"]
    return [nodes[k].get("name") for k in doc["skins"][0]["joints"]]


def ibm_array(doc: dict, blob: bytes) -> np.ndarray:
    return np.array(mg.accessor(doc, blob, doc["skins"][0]["inverseBindMatrices"]), dtype=np.float32, copy=True)


def insert_twist_schema(doc: dict, blob: bytearray) -> tuple[list[str], dict[str, int]]:
    """Append twist nodes, splice them into the skin at index 52 and remap weights."""
    names = joint_names(doc)
    if all(n in names for n in TWIST_NAMES):
        return names, {n: names.index(n) for n in TWIST_NAMES}
    if len(names) < BASE_PREFIX:
        raise RuntimeError(f"unexpected skeleton palette length {len(names)}")
    if names[0] != "Hips":
        raise RuntimeError("skeleton palette does not start at Hips")

    old_ibm = ibm_array(doc, blob)
    old_joints = list(doc["skins"][0]["joints"])
    nodes = doc["nodes"]
    node_index = {n.get("name"): i for i, n in enumerate(nodes)}

    new_node_ids = []
    for twist, parent_name in TWIST_PARENT.items():
        parent = node_index[parent_name]
        idx = len(nodes)
        nodes.append({
            "name": twist,
            "translation": [0.0, 0.0, 0.0],
        })
        nodes[parent].setdefault("children", []).append(idx)
        new_node_ids.append(idx)

    # Splice into the skin palette right after the shared humanoid prefix.
    doc["skins"][0]["joints"] = old_joints[:BASE_PREFIX] + new_node_ids + old_joints[BASE_PREFIX:]
    # Inverse bind matrices: the 4 twist rows copy their parent's exact bytes.
    old_index = {i: k for k, i in enumerate(old_joints)}
    new_rows = list(old_ibm[:BASE_PREFIX])
    for twist in TWIST_NAMES:
        parent = node_index[TWIST_PARENT[twist]]
        new_rows.append(old_ibm[old_index[parent]])
    new_rows.extend(list(old_ibm[BASE_PREFIX:]))
    new_ibm = np.asarray(new_rows, dtype=np.float32)
    acc_idx = dgf.append_accessor(
        doc, blob, new_ibm.reshape(-1, 16), component_type=5126, type_="MAT4"
    )
    doc["skins"][0]["inverseBindMatrices"] = acc_idx

    # Remap existing JOINTS_0 references past the insertion point.
    for mesh in doc.get("meshes", []):
        for prim in mesh.get("primitives", []):
            att = prim.get("attributes", {})
            if "JOINTS_0" not in att:
                continue
            acc = doc["accessors"][att["JOINTS_0"]]
            arr = np.asarray(mg.accessor(doc, blob, att["JOINTS_0"]), dtype=np.int64)
            arr = np.where(arr >= BASE_PREFIX, arr + len(TWIST_NAMES), arr)
            write_accessor(doc, blob, att["JOINTS_0"], arr)

    new_names = joint_names(doc)
    return new_names, {n: new_names.index(n) for n in TWIST_NAMES}



def fold_visual_fingers(doc: dict, dense: np.ndarray, names: list[str]) -> np.ndarray:
    """Fold visual-only digit weights into their hand; they ride the hand rigidly anyway."""
    if len(names) < BASE_PREFIX:
        return dense
    visual = set(n for n in names if any(
        part in n for part in ("Thumb", "Index", "Middle", "Ring", "Pinky")
    ))
    nodes = doc["nodes"]
    parents = {}
    for i, n in enumerate(nodes):
        for c in n.get("children", []):
            parents[c] = i
    node_by_name = {n.get("name"): i for i, n in enumerate(nodes)}
    for bone in visual:
        node = node_by_name.get(bone)
        if node is None:
            continue
        target = None
        cur = parents.get(node)
        while cur is not None:
            cname = nodes[cur].get("name")
            if cname not in visual and cname in names:
                target = cname
                break
            cur = parents.get(cur)
        if target is None or target not in names:
            continue
        f = names.index(bone)
        h = names.index(target)
        dense[:, h] += dense[:, f]
        dense[:, f] = 0.0
    return dense


def body_arm_factors(doc: dict, blob: bytearray, names: list[str], node_pos: dict[str, np.ndarray], body_name: str):
    """Modify HumanoidBody weights and return the per-vertex twist fraction fields."""
    mesh = next(m for m in doc["meshes"] if m.get("name") == "HumanoidBody")
    prim = mesh["primitives"][0]
    arrays = dgf.read_prim_arrays(doc, blob, prim, names)
    n = len(arrays["pos"])
    indices = {name: i for i, name in enumerate(names)}
    dense = arrays["dense"].copy()
    dense = fold_visual_fingers(doc, dense, names)
    # Re-runs start from the un-twisted primary weights: collapse any existing
    # helper influence back into its parent bone before writing a fresh field.
    for twist_name in TWIST_NAMES:
        if twist_name in indices and PRIMARY_FOR_TWIST[twist_name] in indices:
            ti = indices[twist_name]; pi = indices[PRIMARY_FOR_TWIST[twist_name]]
            dense[:, pi] += dense[:, ti]
            dense[:, ti] = 0.0
    factors = np.zeros((n, len(TWIST_NAMES)), dtype=np.float64)
    original_dominant = np.argmax(arrays["dense"], axis=1)
    modified = 0

    pos = arrays["pos"]
    for side in ("Left", "Right"):
        arm = f"{side}Arm"
        fore = f"{side}ForeArm"
        hand = f"{side}Hand"
        if not all(b in indices for b in (arm, fore, hand)):
            continue
        shoulder = node_pos[arm].copy()
        elbow = node_pos[fore].copy()
        wrist = node_pos[hand].copy()
        # The body mesh may bind arms-down under A-pose nodes; the arm chain is then the node
        # offsets rotated about the shoulder pivot onto the mesh stance.
        delta = np.radians(NODE_ABDUCTION_DEGREES - MESH_ABDUCTION[body_name])
        if abs(delta) > 1e-5:
            sign = 1.0 if side == "Left" else -1.0
            ang = -sign * delta
            c, s_ = np.cos(ang), np.sin(ang)
            def to_mesh(p):
                v = p - shoulder
                return shoulder + np.array([v[0]*c - v[1]*s_, v[0]*s_ + v[1]*c, v[2]])
            elbow = to_mesh(elbow)
            wrist = to_mesh(wrist)
        upper_axis = elbow - shoulder
        fore_axis = wrist - elbow
        upper_len = np.linalg.norm(upper_axis)
        fore_len = np.linalg.norm(fore_axis)
        if upper_len < 1e-6 or fore_len < 1e-6:
            raise RuntimeError(f"{side} arm has zero bone length")
        upper_axis /= upper_len
        fore_axis /= fore_len

        # Dominant original bone determines the segment being twisted.
        dominant = np.argmax(arrays["dense"], axis=1)
        for twist_name, primary_name, axis, p0, length, factor_fn in (
            (f"{side}UpperArmTwist", arm, upper_axis, shoulder, upper_len,
             lambda t: UPPER_DELTOID_FACTOR * (1.0 - t)),
            (f"{side}ForeArmTwist", fore, fore_axis, elbow, fore_len,
             lambda t: FOREARM_WRIST_FACTOR * t),
        ):
            ti = indices[twist_name]
            pi = indices[primary_name]
            primary_mask = (dominant == pi) & (arrays["dense"][:, pi] > 1e-5)
            candidates = np.flatnonzero(primary_mask)
            if len(candidates) == 0:
                continue
            rel = pos[candidates] - p0
            along = rel @ axis
            t = np.clip(along / length, 0.0, 1.0)
            radial = np.linalg.norm(rel - along[:, None] * axis[None, :], axis=1)
            # Keep the twist gradient on the limb cylinder, never on the blended shoulder/upper-back
            # seam where the arm weight is only a minority share of a torso vertex.
            torso_idx = [indices[b] for b in ("Hips", "Spine", "Chest", "Neck") if b in indices]
            torso_mass = dense[candidates][:, torso_idx].sum(axis=1) if torso_idx else np.zeros(len(candidates))
            # A 4-influence vertex cannot take a 5th bone without dropping another real
            # influence; leave those alone so adding twist never changes the existing blend.
            fourth = np.sort(dense[candidates], axis=1)[:, -4]
            # Keep the destination vertex's primary bone dominant over its torso blend after the
            # transfer, so increasing helper weights can never pull a torso/back vertex off the
            # body (the SquatBackDeformationTest 0/0 bleed invariant).
            primary = dense[candidates, pi]
            valid = (
                (along >= -0.01 * length) & (along <= 1.01 * length) &
                (radial < 0.10) & (primary >= 0.50) & (torso_mass < primary) &
                (fourth < 0.005)
            )
            for row, (v, tt, ok) in enumerate(zip(candidates, t, valid)):
                if not ok:
                    continue
                f = float(np.clip(factor_fn(float(tt)), 0.0, 0.95))
                w_primary = float(dense[v, pi])
                tm = float(torso_mass[row])
                f = min(f, max(0.0, (w_primary - max(tm, 0.01)) / max(w_primary, 1e-9)))
                if f <= 1e-5:
                    continue
                w_primary = float(dense[v, pi])
                delta = f * w_primary
                if delta <= 1e-7:
                    continue
                dense[v, pi] -= delta
                dense[v, ti] += delta
                factors[v, TWIST_NAMES.index(twist_name)] = f
                modified += 1

    legal = np.ones(len(names), dtype=bool)
    fallback = indices["Hips"]
    joints, weights = dgf.top_four(dense, legal, fallback)
    write_accessor(doc, blob, prim["attributes"]["JOINTS_0"], joints)
    write_accessor(doc, blob, prim["attributes"]["WEIGHTS_0"], weights)
    return arrays, factors, modified, original_dominant


def apply_appearance_factors(
    appearance_doc: dict,
    appearance_blob: bytearray,
    body_doc: dict,
    body_blob: bytearray,
    body_arrays: dict,
    body_factors: np.ndarray,
    names: list[str],
    body_names: list[str],
    twist_indices: dict[str, int],
) -> tuple[int, int]:
    """Project arm twist fractions from body triangles onto garment vertices."""
    protected = set(body_names)
    surface = dgf.BodySurface(body_doc, body_blob, body_names, protected)
    indices = {name: i for i, name in enumerate(names)}
    body_primary = {
        "LeftArm": indices["LeftUpperArmTwist"],
        "RightArm": indices["RightUpperArmTwist"],
        "LeftForeArm": indices["LeftForeArmTwist"],
        "RightForeArm": indices["RightForeArmTwist"],
    }
    arm_bones = set(body_primary)
    total_changed = 0
    total_verts = 0
    for mesh in appearance_doc.get("meshes", []):
        if mesh.get("name") not in GARMENTS:
            continue
        prim = mesh["primitives"][0]
        arrays = dgf.read_prim_arrays(appearance_doc, appearance_blob, prim, names)
        dense = arrays["dense"].copy()
        dense = fold_visual_fingers(appearance_doc, dense, names)
        for twist_name in TWIST_NAMES:
            if twist_name in indices and PRIMARY_FOR_TWIST[twist_name] in indices:
                ti = indices[twist_name]; pi = indices[PRIMARY_FOR_TWIST[twist_name]]
                dense[:, pi] += dense[:, ti]
                dense[:, ti] = 0.0
        dominant = np.argmax(dense, axis=1)
        arm_verts = np.flatnonzero(
            np.array([names[d] in arm_bones for d in dominant], dtype=bool)
        )
        if len(arm_verts) == 0:
            continue
        _closest, bary, nearest, _signed, _dist = surface.project(arrays["pos"][arm_verts])
        tri = surface.faces[nearest]  # (P,3) body vertex indices
        # Barycentric-interpolate the body per-vertex twist fraction fields.
        proj = np.einsum("pk,pkj->pj", bary, body_factors[tri])
        changed = 0
        for row, v in enumerate(arm_verts):
            primary = body_names[dominant[v]]
            twist_i = body_primary[primary]
            # twist_indices maps name -> global palette index; find matching field column.
            field_col = None
            for k, tn in enumerate(TWIST_NAMES):
                if twist_indices[tn] == twist_i:
                    field_col = k
                    break
            if field_col is None:
                continue
            if np.sort(dense[v])[-4] >= 0.005:
                continue
            f = float(np.clip(proj[row, field_col], 0.0, 0.95))
            if f <= 1e-5:
                continue
            pi = indices[primary]
            w_primary = float(dense[v, pi])
            delta = f * w_primary
            if delta <= 1e-7:
                continue
            ti = indices[TWIST_NAMES[field_col]]
            dense[v, pi] -= delta
            dense[v, ti] += delta
            changed += 1
        if changed:
            legal = np.ones(len(names), dtype=bool)
            joints, weights = dgf.top_four(dense, legal, indices["Hips"])
            write_accessor(appearance_doc, appearance_blob, prim["attributes"]["JOINTS_0"], joints)
            write_accessor(appearance_doc, appearance_blob, prim["attributes"]["WEIGHTS_0"], weights)
            total_changed += changed
            total_verts += len(arm_verts)
    return total_changed, total_verts


def process_pair(body_path: Path, appearance_path: Path, apply: bool) -> None:
    print(f"== {body_path.name} + {appearance_path.name}")
    body_doc, body_blob = mg.read_glb(str(body_path))
    app_doc, app_blob = mg.read_glb(str(appearance_path))
    body_blob = bytearray(body_blob)
    app_blob = bytearray(app_blob)

    old_body_names = joint_names(body_doc)
    old_app_names = joint_names(app_doc)
    if old_body_names != old_app_names:
        raise RuntimeError(f"body/appearance palettes differ:\n{old_body_names}\n{old_app_names}")
    old_body_transforms = {
        n.get("name"): n for n in copy.deepcopy(body_doc["nodes"])
        if n.get("name") not in TWIST_NAMES
    }
    old_ibm = ibm_array(body_doc, bytes(body_blob))
    old_ibm_app = ibm_array(app_doc, bytes(app_blob))

    body_names, body_twist = insert_twist_schema(body_doc, body_blob)
    app_names, app_twist = insert_twist_schema(app_doc, app_blob)
    if body_names != app_names:
        raise RuntimeError("palettes diverged after twist insertion")
    if body_twist != app_twist:
        raise RuntimeError("twist indices diverged after insertion")

    node_pos = dgf.node_world_positions(body_doc)
    body_arrays, body_factors, modified, original_dominant = body_arm_factors(body_doc, body_blob, body_names, node_pos, body_path.name)
    changed_garment, arm_garment = apply_appearance_factors(
        app_doc, app_blob, body_doc, body_blob, body_arrays, body_factors,
        app_names, body_names, body_twist,
    )

    # Verify the existing skeleton geometry and inverse binds did not move.
    new_body_transforms = {
        n.get("name"): n for n in body_doc["nodes"]
        if n.get("name") not in TWIST_NAMES
    }
    assert new_body_transforms == old_body_transforms, "node transforms changed"
    new_ibm = ibm_array(body_doc, bytes(body_blob))
    assert np.array_equal(new_ibm[:BASE_PREFIX], old_ibm[:BASE_PREFIX]), "prefix IBMs changed"
    if len(old_ibm) == BASE_PREFIX:
        assert np.array_equal(new_ibm[BASE_PREFIX + 4:], old_ibm[BASE_PREFIX:]), "suffix IBMs changed"
    else:
        assert np.array_equal(new_ibm, old_ibm), "existing suffix IBMs changed"
    app_new_ibm = ibm_array(app_doc, bytes(app_blob))
    assert np.array_equal(app_new_ibm[:BASE_PREFIX], old_ibm_app[:BASE_PREFIX]), "appearance prefix IBM changed"
    if len(old_ibm_app) == BASE_PREFIX:
        assert np.array_equal(app_new_ibm[BASE_PREFIX + 4:], old_ibm_app[BASE_PREFIX:]), "appearance suffix IBM changed"
    else:
        assert np.array_equal(app_new_ibm, old_ibm_app), "appearance existing suffix IBM changed"
    # Twist rows copy the parent exactly: 0.0 mm bind offset.
    names = body_names
    for twist, parent in TWIST_PARENT.items():
        ti = names.index(twist)
        pi = names.index(parent)
        assert np.array_equal(new_ibm[ti], new_ibm[pi]), f"{twist} IBM differs from {parent}"
        assert np.array_equal(app_new_ibm[ti], app_new_ibm[pi]), f"appearance {twist} IBM differs"
        node = body_doc["nodes"][body_doc["skins"][0]["joints"][ti]]
        assert node.get("translation", [0, 0, 0]) == [0.0, 0.0, 0.0], f"{twist} not zero-offset"

    print(f"  palette: {len(old_body_names)} -> {len(names)} joints")
    print(f"  body vertices weighted to twist bones: {modified}")
    print(f"  garment vertices taking twist weights: {changed_garment} of {arm_garment} arm verts")
    # Intra-segment twist weight audit: no torso/back vertex may carry twist weight.
    arrays = dgf.read_prim_arrays(body_doc, body_blob,
                                  body_doc["meshes"][0]["primitives"][0], names)
    twist_idx = [names.index(n) for n in TWIST_NAMES]
    twist_mass = arrays["dense"][:, twist_idx].sum(axis=1)
    arm_dominant = np.array([names[d].startswith(("LeftArm", "RightArm", "LeftForeArm", "RightForeArm"))
                             for d in original_dominant], dtype=bool)
    leaked = int(((twist_mass > 1e-5) & ~arm_dominant).sum())
    if leaked:
        raise RuntimeError(f"{leaked} non-arm vertices carry twist weight")
    print(f"  twist weight on non-arm vertices: {leaked}")

    if not apply:
        print("  dry run (pass --apply to write)")
        return
    dgf.write_glb(body_path, body_doc, body_blob)
    dgf.write_glb(appearance_path, app_doc, app_blob)
    print("  written")


def json_copy_nodes(doc: dict, skip_new: bool = False):
    nodes = doc["nodes"]
    limit = len(nodes) - (len(TWIST_NAMES) if skip_new else 0)
    out = []
    for i in range(limit):
        n = copy.deepcopy(nodes[i])
        if skip_new:
            n["children"] = [c for c in n.get("children", []) if c < limit]
            if not n["children"]:
                n.pop("children", None)
        out.append(n)
    return out


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--apply", action="store_true")
    args = ap.parse_args()
    for body, appearance in BODIES:
        process_pair(ASSETS / body, ASSETS / appearance, args.apply)


if __name__ == "__main__":
    main()
