#!/usr/bin/env python3
"""Re-attach the shipped rig, skin weights and morph targets to a freshly exported body.

PR-2a regenerates the base body surface straight from MPFB2 (legacy shaping off), so the
vertex stream no longer matches the shipped GLB.  Both meshes keep the same welded
topology and face order, which gives a bijection between the new and old welded vertices:
walk every triangle pair once, then carry JOINTS_0, WEIGHTS_0, the 56-bone skeleton (with
its four twist bones at main's safe weights) and the 11 PSD morph targets over to the new
vertex order.  The reference skin weights are copied verbatim, never re-derived.
"""
import argparse
import json
import struct
import sys

import numpy as np

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import export_glb as eg  # noqa: E402
import seam_sync  # noqa: E402


def read_glb(path):
    raw = open(path, "rb").read()
    magic, version, total = struct.unpack_from("<III", raw, 0)
    assert magic == 0x46546C67, path
    offset = 12
    doc = None
    blob = bytearray()
    while offset < total:
        length, kind = struct.unpack_from("<II", raw, offset)
        payload = raw[offset + 8:offset + 8 + length]
        if kind == 0x4E4F534A:
            doc = json.loads(payload)
        elif kind == 0x004E4942:
            blob = bytearray(payload)
        offset += 8 + length
    return doc, blob


def write_glb(path, doc, blob):
    while len(blob) % 4:
        blob.append(0)
    doc["buffers"] = [{"byteLength": len(blob)}]
    js = json.dumps(doc, separators=(",", ":")).encode()
    while len(js) % 4:
        js += b" "
    total = 12 + 8 + len(js) + 8 + len(blob)
    with open(path, "wb") as fh:
        fh.write(struct.pack("<III", 0x46546C67, 2, total))
        fh.write(struct.pack("<II", len(js), 0x4E4F534A))
        fh.write(js)
        fh.write(struct.pack("<II", len(blob), 0x004E4942))
        fh.write(blob)


DTYPE = {5126: np.float32, 5123: np.uint16, 5125: np.uint32, 5121: np.uint8}
WIDTH = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}


def read_accessor(doc, blob, index):
    acc = doc["accessors"][index]
    view = doc["bufferViews"][acc["bufferView"]]
    dtype = DTYPE[acc["componentType"]]
    width = WIDTH[acc["type"]]
    start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
    return np.frombuffer(blob, dtype=dtype, count=acc["count"] * width, offset=start).reshape(
        acc["count"], width).copy()


def append_store_in_place(doc, blob, accessor_index, arr):
    """Overwrite an existing accessor's bytes (same count/type/component type)."""
    acc = doc["accessors"][accessor_index]
    view = doc["bufferViews"][acc["bufferView"]]
    start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
    raw = arr.tobytes()
    assert len(raw) == view["byteLength"] - acc.get("byteOffset", 0), \
        (len(raw), view["byteLength"], acc.get("byteOffset", 0))
    blob[start:start + len(raw)] = raw


def append_accessor(doc, blob, array, comp_type, type_, minmax=None, target=None):
    dtype = DTYPE[comp_type]
    width = WIDTH[type_]
    arr = np.ascontiguousarray(array, dtype=dtype).reshape(-1, width)
    while len(blob) % 4:
        blob.append(0)
    offset = len(blob)
    blob.extend(arr.tobytes())
    view = {"buffer": 0, "byteOffset": offset, "byteLength": arr.nbytes}
    if target is not None:
        view["target"] = int(target)
    doc.setdefault("bufferViews", []).append(view)
    acc = {"bufferView": len(doc["bufferViews"]) - 1, "componentType": comp_type,
           "count": int(len(arr)), "type": type_}
    if minmax is not None:
        acc["min"] = minmax[0]
        acc["max"] = minmax[1]
    doc.setdefault("accessors", []).append(acc)
    return len(doc["accessors"]) - 1


def welded(pos, indices):
    key = np.round(pos.astype(np.float64), 5)
    uniq, inv = np.unique(key, axis=0, return_inverse=True)
    return inv, uniq


def welded_map(fresh_pos, fresh_idx, main_pos, main_idx):
    """Bijection fresh welded vertex -> main welded vertex from matching triangles.

    Triangles are matched by vertex set, not by corner order: `repair_surface` flips opposed-normal
    triangles, so the rebuilt mesh and the reference can wind a few dozen faces the other way
    round. Each welded vertex takes the reference vertex most of its triangle corners vote for,
    and then every triangle must map onto the reference triangle with the same vertex set — a
    topology that really differs still fails there.
    """
    wa, ua = welded(fresh_pos, fresh_idx)
    wb, ub = welded(main_pos, main_idx)
    assert len(ua) == len(ub), (len(ua), len(ub))
    assert fresh_idx.shape == main_idx.shape, (fresh_idx.shape, main_idx.shape)
    fa = wa[fresh_idx]
    fb = wb[main_idx]
    pairs = np.stack([fa.ravel(), fb.ravel()], 1)
    uniq, counts = np.unique(pairs, axis=0, return_counts=True)
    order = np.lexsort((uniq[:, 1], -counts, uniq[:, 0]))
    first = np.r_[True, uniq[order[1:], 0] != uniq[order[:-1], 0]]
    mapping = np.full(len(ua), -1, dtype=np.int64)
    mapping[uniq[order[first], 0]] = uniq[order[first], 1]
    assert (mapping >= 0).all(), "some welded vertices never appear in a triangle"
    assert len(np.unique(mapping)) == len(mapping), "welded correspondence is not one-to-one"
    mismatched = (np.sort(mapping[fa], axis=1) != np.sort(fb, axis=1)).any(axis=1)
    assert not mismatched.any(), (
        f"triangle correspondence clash on {int(mismatched.sum())} triangle(s), first {int(np.where(mismatched)[0][0])}")
    return wa, wb, mapping


def remap_vertex_order(fresh_prim, main_prim, fresh_doc, fresh_blob, main_doc, main_blob):
    fresh_pos = read_accessor(fresh_doc, fresh_blob, fresh_prim["attributes"]["POSITION"])
    fresh_idx = read_accessor(fresh_doc, fresh_blob, fresh_prim["indices"]).reshape(-1, 3)
    main_pos = read_accessor(main_doc, main_blob, main_prim["attributes"]["POSITION"])
    main_idx = read_accessor(main_doc, main_blob, main_prim["indices"]).reshape(-1, 3).astype(np.int64)
    wa, wb, wmap = welded_map(fresh_pos, fresh_idx.astype(np.int64), main_pos, main_idx)
    # map the k-th UV copy of a welded vertex to the k-th copy on the reference, so seam
    # copies keep their own JOINTS/WEIGHTS instead of collapsing into one neighbour
    fresh_groups = {}
    for v, w in enumerate(wa):
        fresh_groups.setdefault(int(w), []).append(v)
    main_groups = {}
    for v, w in enumerate(wb):
        main_groups.setdefault(int(w), []).append(v)
    vmap = np.full(len(wa), -1, dtype=np.int64)
    for fw, fverts in fresh_groups.items():
        mverts = main_groups[int(wmap[fw])]
        for i, fv in enumerate(fverts):
            vmap[fv] = mverts[i] if i < len(mverts) else mverts[0]
    assert (vmap >= 0).all()
    move = np.linalg.norm(fresh_pos.astype(np.float64) - main_pos[vmap].astype(np.float64), axis=1)
    return vmap, move


def rescale_mesh_arms(fresh_doc, fresh_blob, fresh_prim, joints_arr, weights_arr, ref_doc, gender):
    """Re-express the mesh arm chain at the reference skeleton's proportions (mesh bind space).

    The reference athletic/female rigs carry shorter 291/243 mm (M) and 275/226 mm (F) arm
    chains than the raw MPFB2 export (323/267).  Piecewise along the vertical arms-down axis,
    blended by each side's chain weight, leaves torso/back vertices untouched.
    """
    import export_glb as eg_mod
    old_upper = 0.3234043
    old_fore = 0.2668085
    ref_nodes = {n.get("name"): n for n in ref_doc["nodes"]}
    new_upper = float(np.linalg.norm(ref_nodes["LeftForeArm"]["translation"]))
    new_fore = float(np.linalg.norm(ref_nodes["LeftHand"]["translation"]))
    if abs(new_upper - old_upper) < 1e-5 and abs(new_fore - old_fore) < 1e-5:
        return 0.0
    s_upper, s_fore = new_upper / old_upper, new_fore / old_fore
    pos = read_accessor(fresh_doc, fresh_blob, fresh_prim["attributes"]["POSITION"]).astype(np.float64)
    joint_names = [fresh_doc["nodes"][j]["name"] for j in fresh_doc["skins"][0]["joints"]]
    table = eg_mod.bones_for(0.0, eg_mod.table_for(gender),
                             shoulder=eg_mod.SHOULDER_METRES.get(gender))
    jp = eg_mod.joint_positions(table)
    moved = np.zeros(len(pos))
    for side, sign in (("Left", 1.0), ("Right", -1.0)):
        bones = [i for i, n in enumerate(joint_names)
                 if n.startswith(side) and ("Arm" in n or "Hand" in n) and "Shoulder" not in n
                 and "Scapula" not in n]
        w_side = np.zeros(len(pos))
        for k in range(4):
            for j in bones:
                w_side += np.where(joints_arr[:, k] == j, weights_arr[:, k], 0.0)
        shoulder_y = jp[f"{side}Arm"][1]
        dy = shoulder_y - pos[:, 1]
        new_dy = np.where(dy <= 0.0, dy,
                          np.where(dy <= old_upper, dy * s_upper,
                                   new_upper + (dy - old_upper) * s_fore))
        new_y = shoulder_y - new_dy
        delta = w_side * (new_y - pos[:, 1])
        pos[:, 1] += delta
        moved += np.abs(delta)
    # write positions back in place
    pos_acc = fresh_doc["accessors"][fresh_prim["attributes"]["POSITION"]]
    view = fresh_doc["bufferViews"][pos_acc["bufferView"]]
    start = view.get("byteOffset", 0) + pos_acc.get("byteOffset", 0)
    fresh_blob[start:start + pos.astype(np.float32).nbytes] = pos.astype(np.float32).tobytes()
    return float(moved.max())


def compact_glb(doc, blob):
    """Drop accessors/bufferViews no mesh, skin or image references any more."""
    used_accessors = set()
    for mesh in doc.get("meshes", []):
        for prim in mesh["primitives"]:
            used_accessors.update(prim["attributes"].values())
            if "indices" in prim:
                used_accessors.add(prim["indices"])
            for target in prim.get("targets", []):
                used_accessors.update(target.values())
    for skin in doc.get("skins", []):
        if "inverseBindMatrices" in skin:
            used_accessors.add(skin["inverseBindMatrices"])
    for anim in doc.get("animations", []):
        for sampler in anim.get("samplers", []):
            used_accessors.add(sampler["input"])
            used_accessors.add(sampler["output"])
    acc_map = {}
    new_accessors = []
    used_views = set()
    for old, a in enumerate(doc.get("accessors", [])):
        if old in used_accessors:
            acc_map[old] = len(new_accessors)
            used_views.add(a["bufferView"])
            new_accessors.append(a)
    for image in doc.get("images", []):
        if "bufferView" in image:
            used_views.add(image["bufferView"])
    view_map = {}
    new_views = []
    new_blob = bytearray()
    for old, v in enumerate(doc.get("bufferViews", [])):
        if old not in used_views:
            continue
        start = v.get("byteOffset", 0)
        length = v["byteLength"]
        while len(new_blob) % 4:
            new_blob.append(0)
        nv = dict(v)
        nv["byteOffset"] = len(new_blob)
        nv["buffer"] = 0
        new_blob.extend(blob[start:start + length])
        view_map[old] = len(new_views)
        new_views.append(nv)
    for a in new_accessors:
        a["bufferView"] = view_map[a["bufferView"]]
    for mesh in doc.get("meshes", []):
        for prim in mesh["primitives"]:
            prim["attributes"] = {k: acc_map[v] for k, v in prim["attributes"].items()}
            if "indices" in prim:
                prim["indices"] = acc_map[prim["indices"]]
            for target in prim.get("targets", []):
                for k in list(target):
                    target[k] = acc_map[target[k]]
    for skin in doc.get("skins", []):
        if "inverseBindMatrices" in skin:
            skin["inverseBindMatrices"] = acc_map[skin["inverseBindMatrices"]]
    for anim in doc.get("animations", []):
        for sampler in anim.get("samplers", []):
            sampler["input"] = acc_map[sampler["input"]]
            sampler["output"] = acc_map[sampler["output"]]
    for image in doc.get("images", []):
        if "bufferView" in image:
            image["bufferView"] = view_map[image["bufferView"]]
    doc["accessors"] = new_accessors
    doc["bufferViews"] = new_views
    return doc, new_blob


def rest_globals(doc):
    """World rest translation per node name (nodes here carry translations only)."""
    nodes = doc["nodes"]
    parent = {}
    for i, n in enumerate(nodes):
        for c in n.get("children", []):
            parent[c] = i
    cache = {}

    def world(i):
        if i not in cache:
            t = np.array(nodes[i].get("translation", [0.0, 0.0, 0.0]), dtype=np.float64)
            p = parent.get(i)
            cache[i] = t if p is None else world(p) + t
        return cache[i]

    return {nodes[i].get("name"): world(i) for i in range(len(nodes))}


# The neck/head rows a body states for itself in export_glb.NECK_PIVOTS; reprojecting against an
# older reference keeps the reference's pivots unless the fresh body's are carried over.
PIVOT_CARRY = ("Neck", "Head", "HeadTop_End")


def pivot_carries(fresh_doc, ref_doc):
    fresh_nodes = {n.get("name"): n for n in fresh_doc["nodes"]}
    ref_nodes = {n.get("name"): n for n in ref_doc["nodes"]}
    fresh_g = rest_globals(fresh_doc)
    ref_g = rest_globals(ref_doc)
    carries = {}
    for name in PIVOT_CARRY:
        if name not in fresh_nodes or name not in ref_nodes:
            continue
        delta = fresh_g[name] - ref_g[name]
        if float(np.abs(delta).max()) > 1e-6:
            carries[name] = (list(fresh_nodes[name]["translation"]), delta)
    return carries


def apply_ibm_carries(ibm, skin_joints, ref_nodes, carries):
    """IBM' = IBM @ T(-delta) so the lifted pivots still bind the unmoved mesh identically."""
    out = np.array(ibm, dtype=np.float64)
    for j, node_index in enumerate(skin_joints):
        name = ref_nodes[node_index].get("name")
        if name not in carries:
            continue
        dx, dy, dz = carries[name][1]
        m = out[j].reshape(4, 4).T
        t = np.array([-dx, -dy, -dz], dtype=np.float64)
        m[:3, 3] = m[:3, 3] + m[:3, :3] @ t
        out[j] = m.T.reshape(16)
    return out.astype(np.float32)


def run(fresh_path, ref_path, out_path, gender=None, keep_ref_normals=False, keep_fresh_normals=False):
    fresh_doc, fresh_blob = read_glb(fresh_path)
    ref_doc, ref_blob = read_glb(ref_path)
    report = {"fresh": fresh_path, "ref": ref_path, "prims": []}
    carries = pivot_carries(fresh_doc, ref_doc)
    if carries:
        report["pivot_carry_mm"] = {k: round(float(v[1][1]) * 1000.0, 3) for k, v in carries.items()}
    for p_index, (fp, rp) in enumerate(zip(fresh_doc["meshes"][0]["primitives"],
                                            ref_doc["meshes"][0]["primitives"])):
        vmap, move = remap_vertex_order(fp, rp, fresh_doc, fresh_blob, ref_doc, ref_blob)
        joints_arr = weights_arr = None
        for attr in ("JOINTS_0", "WEIGHTS_0"):
            if attr not in rp["attributes"]:
                continue
            ref_arr = read_accessor(ref_doc, ref_blob, rp["attributes"][attr])
            new_arr = ref_arr[vmap]
            ref_acc = ref_doc["accessors"][rp["attributes"][attr]]
            ref_view = ref_doc["bufferViews"][ref_acc["bufferView"]]
            fp["attributes"][attr] = append_accessor(
                fresh_doc, fresh_blob, new_arr, ref_acc["componentType"], ref_acc["type"],
                target=ref_view.get("target", 34962))
            if attr == "JOINTS_0":
                joints_arr = new_arr.astype(np.int64)
            else:
                weights_arr = new_arr.astype(np.float64)
        if gender in ("male", "female") and joints_arr is not None:
            report["arm_rescale_max_m"] = round(
                rescale_mesh_arms(fresh_doc, fresh_blob, fp, joints_arr, weights_arr,
                                  ref_doc, gender), 4)
        # morph targets: carry every reference target over in the new vertex order
        ref_targets = rp.get("targets", [])
        new_targets = []
        for target in ref_targets:
            entry = {}
            for name, accessor in target.items():
                ref_arr = read_accessor(ref_doc, ref_blob, accessor)
                new_arr = ref_arr[vmap]
                acc_ref = ref_doc["accessors"][accessor]
                ref_view = ref_doc["bufferViews"][acc_ref["bufferView"]]
                entry[name] = append_accessor(
                    fresh_doc, fresh_blob, new_arr, acc_ref["componentType"], acc_ref["type"],
                    minmax=None if name != "POSITION" else (
                        new_arr.min(0).tolist(), new_arr.max(0).tolist()),
                    target=ref_view.get("target", 34962))
            new_targets.append(entry)
        fp["targets"] = new_targets
        # full-body smooth normals: one welded normal field over the whole surface
        pos = read_accessor(fresh_doc, fresh_blob, fp["attributes"]["POSITION"]).astype(np.float64)
        faces = read_accessor(fresh_doc, fresh_blob, fp["indices"]).reshape(-1, 3).astype(np.int64)
        if keep_ref_normals and "NORMAL" in rp["attributes"]:
            normals = read_accessor(ref_doc, ref_blob, rp["attributes"]["NORMAL"])[vmap]
        elif keep_fresh_normals and "NORMAL" in fp["attributes"]:
            normals = read_accessor(fresh_doc, fresh_blob, fp["attributes"]["NORMAL"])
        else:
            normals = eg.smooth_vertex_normals(pos, faces, weld=True).astype(np.float32)
        ref_normal_target = 34962
        if "NORMAL" in rp["attributes"]:
            ref_normal_acc = ref_doc["accessors"][rp["attributes"]["NORMAL"]]
            ref_normal_target = ref_doc["bufferViews"][ref_normal_acc["bufferView"]].get("target", 34962)
        fp["attributes"]["NORMAL"] = append_accessor(
            fresh_doc, fresh_blob, normals, 5126, "VEC3",
            minmax=(normals.min(0).tolist(), normals.max(0).tolist()),
            target=ref_normal_target)
        report["prims"].append({
            "prim": p_index, "verts": int(len(pos)), "tris": int(len(faces)),
            "targets": len(new_targets), "map_move_mm_mean": round(float(move.mean() * 1000), 1),
            "map_move_mm_max": round(float(move.max() * 1000), 1)})
    # The copied reference weights/deltas can still differ across UV seam copies; synchronize
    # the body primitive once before the rig is written so both sides of every seam agree.
    body_prim = fresh_doc["meshes"][0]["primitives"][0]
    report["seam_sync"] = seam_sync.sync_primitive(
        fresh_doc, fresh_blob, body_prim, len(ref_doc["skins"][0]["joints"]))
    # rig parity: nodes, skins and scene nodes come from the reference; the inverse bind
    # matrices are copied as a fresh accessor because accessor indices are per-document.
    fresh_doc["nodes"] = ref_doc["nodes"]
    fresh_doc["skins"] = ref_doc["skins"]
    fresh_doc["scenes"] = ref_doc["scenes"]
    fresh_doc["scene"] = ref_doc.get("scene", 0)
    for name, (translation, _delta) in carries.items():
        for n in fresh_doc["nodes"]:
            if n.get("name") == name:
                n["translation"] = translation
    for skin in fresh_doc["skins"]:
        if "inverseBindMatrices" in skin:
            ref_ibm = ref_doc["accessors"][skin["inverseBindMatrices"]]
            ref_ibm_view = ref_doc["bufferViews"][ref_ibm["bufferView"]]
            ibm = read_accessor(ref_doc, ref_blob, skin["inverseBindMatrices"])
            if carries:
                ibm = apply_ibm_carries(ibm, skin["joints"], ref_doc["nodes"], carries)
            skin["inverseBindMatrices"] = append_accessor(
                fresh_doc, fresh_blob, ibm, ref_ibm["componentType"], ref_ibm["type"],
                target=ref_ibm_view.get("target"))
    if "extras" in ref_doc["meshes"][0]:
        fresh_doc["meshes"][0]["extras"] = ref_doc["meshes"][0]["extras"]
    if "weights" in ref_doc["meshes"][0]:
        fresh_doc["meshes"][0]["weights"] = ref_doc["meshes"][0]["weights"]
    report["joints"] = len(ref_doc["skins"][0]["joints"])
    report["ibm_count"] = int(len(read_accessor(fresh_doc, fresh_blob,
                                                fresh_doc["skins"][0]["inverseBindMatrices"])))
    report["target_names"] = fresh_doc["meshes"][0].get("extras", {}).get("targetNames")
    fresh_doc, fresh_blob = compact_glb(fresh_doc, fresh_blob)
    write_glb(out_path, fresh_doc, fresh_blob)
    return report


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--fresh", required=True)
    ap.add_argument("--ref", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--gender", choices=["male", "female", "monk"], default=None)
    ap.add_argument("--keep-ref-normals", action="store_true")
    ap.add_argument("--keep-fresh-normals", action="store_true",
                    help="keep the fresh mesh's own normals (and its TANGENT); welded re-smoothing "
                         "averages across the sole and collar seam copies and cancels those normals")
    a = ap.parse_args()
    print(json.dumps(run(a.fresh, a.ref, a.out, a.gender, a.keep_ref_normals, a.keep_fresh_normals), indent=1))
