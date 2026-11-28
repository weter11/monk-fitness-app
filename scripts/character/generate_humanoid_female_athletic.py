#!/usr/bin/env python3
"""Generate `humanoid_female_athletic.glb`: the female athletic skin, on the frozen `humanoid_v2` skeleton.

The skeleton is not re-authored here. Every joint, its parent, its index, its rest translation and
its inverse bind are taken from `generate_humanoid_v2`'s tables, so this asset cannot drift into a
second rig: the script asserts, against the shipped `humanoid_v2.glb` **and** the shipped
`humanoid_athletic.glb`, that the 34 node names, their order, their rest translations, the skin's
joint list and the inverse binds are identical. Only the skin's surface differs — and it is the
athletic mesh's own topology with different radii, so the two bodies share every vertex index and
every joint weight and differ only in `POSITION`.

What the female surface changes, all of it radii — never a bone length or a joint position:

  * the chest is shallower and the girdle narrower, so the shoulder line reads slimmer;
  * the waist narrows above a fuller pelvis, so the coronal silhouette is a hip-to-chest taper
    rather than the athletic asset's V;
  * upper arm, forearm and shin carry less mass; the thigh keeps enough to hold its own muscle
    envelope;
  * the hand and foot keep their v2 proportions apart from a small narrowing.

The muscle atlas must stay under that surface: the script measures all 288 helper-point centre lines
from `anatomy/helpers_v1.json` against the union of the body's own elliptical tubes and refuses to
write an asset where any of them lands within 15 % of the skin. The sculpted muscle sections are
clamped to each preset's own skin by the exporter, which is why this asset needs no relaxation here.

Run from anywhere:  python3 scripts/character/generate_humanoid_female_athletic.py [--check]
Output: app/src/main/assets/characters/humanoid_female_athletic.glb
"""

import argparse
import hashlib
import json
import os
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

# The rig module builds (and does not write) humanoid_v2 on import; its tables are the skeleton.
import generate_humanoid_v2 as rig  # noqa: E402

D = rig.D
UNITS_PER_METRE = rig.UNITS_PER_METRE
MORPHS = rig.MORPHS

ROOT = os.path.dirname(os.path.dirname(HERE))
OUT = os.path.join(ROOT, "app", "src", "main", "assets", "characters", "humanoid_female_athletic.glb")
BASELINES = (
    os.path.join(ROOT, "app", "src", "main", "assets", "characters", "humanoid_v2.glb"),
    os.path.join(ROOT, "app", "src", "main", "assets", "characters", "humanoid_athletic.glb"),
)
HELPERS = os.path.join(ROOT, "app", "src", "main", "assets", "anatomy", "helpers_v1.json")

# --------------------------------------------------------------------- the surface
# (kind, first node, second node / limb drop in units, ra, rb, sx_a, sx_b, sz_a, sz_b, label)
# `sx` is the front-to-back half-axis and `sz` the side-to-side one for a vertical tube. Every radius
# below is smaller than its athletic counterpart except the pelvis end of the torso, which is wider:
# that single inversion is what turns the athletic V into a hip-to-chest taper.
TUBES = [
    ("between", "Spine", "Chest", 0.124, 0.090, 1.06, 1.22, 0.80, 0.94, "torso"),
    ("between", "Chest", "Neck", 0.090, 0.050, 1.22, 0.96, 0.94, 0.80, "torso"),
    ("between", "Neck", "Head", 0.048, 0.046, 1.00, 1.00, 1.00, 1.00, "neck"),
]
for _side in ("Left", "Right"):
    TUBES += [
        ("between", _side + "Scapula", _side + "Arm", 0.066, 0.060, 1.0, 1.0, 1.0, 1.0, "girdle"),
        ("between", _side + "Arm", _side + "ForeArm", 0.060, 0.048, 1.0, 1.0, 1.0, 1.0, "arm:" + _side),
        ("between", _side + "ForeArm", _side + "Hand", 0.048, 0.030, 1.0, 1.0, 1.0, 1.0, "arm:" + _side),
        ("limb", _side + "Hand", D["palmLength"], 0.028, 0.026, 1.30, 1.30, 1.0, 1.0, "palm"),
    ]
    for _finger, _, _drop, _tube_units, _ in rig.FINGERS:
        TUBES.append(("limb", _side + "Hand" + _finger, _tube_units, 0.0105, 0.0078, 1.0, 1.0, 1.0, 1.0, "finger"))
    TUBES += [
        ("between", _side + "UpLeg", _side + "Leg", 0.104, 0.070, 1.0, 1.0, 1.0, 1.0, "leg"),
        ("between", _side + "Leg", _side + "Foot", 0.072, 0.048, 1.0, 1.0, 1.0, 1.0, "leg"),
        ("between", _side + "Foot", _side + "ToeBase", 0.047, 0.031, 1.12, 1.00, 1.0, 1.0, "foot"),
    ]


def build_mesh():
    mesh = rig.Mesh()
    for kind, first, second, ra, rb, sxa, sxb, sza, szb, label in TUBES:
        if kind == "between":
            mesh.tube_between(first, second, ra, rb, sxa, sxb, sza, szb, label)
        else:
            mesh.limb(first, second, ra, rb, sxa, sxb, sza, szb, label)
    mesh.sphere(rig.HEAD_CENTER, rig.HEAD_RADIUS, "Head")
    return mesh


M = build_mesh()
TRIANGLES = len(M.indices) // 3
MORPH_DELTAS = [rig.morph_deltas(p) for p in M.positions]

# --------------------------------------------------------------------- checks
def tube_ratio(point, tube):
    """Where `point` sits across the tube's elliptical section: 0 on the axis, 1 on the surface."""
    _, first, second, ra, rb, sxa, sxb, sza, szb, _ = tube
    if tube[0] == "limb":
        head = rig.POS_BY_NAME[first]
        start = head
        end = (head[0], head[1] - second / UNITS_PER_METRE, head[2])
    else:
        start, end = rig.POS_BY_NAME[first], rig.POS_BY_NAME[second]
    axis = rig.normalize(rig.sub(end, start))
    span = rig.dot(rig.sub(end, start), axis)
    t = max(0.0, min(1.0, rig.dot(rig.sub(point, start), axis) / span)) if span > 0 else 0.0
    centre = rig.add(start, rig.mul(rig.sub(end, start), t))
    radius = ra + (rb - ra) * t
    helper_axis = (0.0, 1.0, 0.0) if abs(axis[1]) < 0.9 else (1.0, 0.0, 0.0)
    u = rig.normalize(rig.cross(axis, helper_axis))
    v = rig.normalize(rig.cross(axis, u))
    q = rig.sub(point, centre)
    gx = radius * (sxa + (sxb - sxa) * t)
    gz = radius * (sza + (szb - sza) * t)
    return ((rig.dot(q, u) / gx) ** 2 + (rig.dot(q, v) / gz) ** 2) ** 0.5


def muscle_enclosure():
    """The worst centre-line ratio over the atlas: every helper must sit well inside the surface."""
    with open(HELPERS) as f:
        helpers = json.load(f)["helpers"]
    worst = (0.0, "")
    for helper in helpers:
        point = tuple(helper["position"])
        ratio = min(tube_ratio(point, tube) for tube in TUBES)
        if ratio > worst[0]:
            worst = (ratio, helper["name"])
    return worst[0], worst[1], len(helpers)


def torso_arm_clearance():
    """Coronal gap between the torso surface and an arm's inner surface at the shoulder band."""
    torso_x, arm_x = {}, {"Left": {}, "Right": {}}
    bin_m = 0.004
    for label, lo, hi in M.groups:
        if label == "torso":
            target = torso_x
        elif label.startswith("arm:"):
            target = arm_x[label.split(":", 1)[1]]
        else:
            continue
        for p in M.positions[lo:hi + 1]:
            k = int(p[1] / bin_m)
            if target is torso_x:
                target[k] = max(target.get(k, 0.0), abs(p[0]))
            else:
                target[k] = min(target.get(k, 1e9), abs(p[0]))
    chest_y = rig.x1_metres("CHEST")[1]
    worst = None
    for side in ("Left", "Right"):
        for k in range(int((chest_y - 0.03) / bin_m), int((chest_y + 0.02) / bin_m) + 1):
            if k in torso_x and k in arm_x[side]:
                gap = arm_x[side][k] - torso_x[k]
                worst = gap if worst is None else min(worst, gap)
    return worst


def torso_half_widths(positions, groups):
    """Torso half-width at the hip, waist and chest bands, read off the vertices themselves.

    Binned by height rather than taken from the tube table, so the number is the surface the asset
    actually emits. The band edges are the pelvis, the torso's midpoint and the chest joint, which
    every preset on this rig shares.
    """
    bands = (
        ("hip", rig.x1_metres("PELVIS")[1], rig.x1_metres("PELVIS")[1] + 0.05),
        ("waist", rig.x1_metres("PELVIS")[1] + 0.20, rig.x1_metres("PELVIS")[1] + 0.30),
        ("chest", rig.x1_metres("CHEST")[1] - 0.05, rig.x1_metres("CHEST")[1]),
    )
    out = {}
    for label, lo, hi in bands:
        widest = 0.0
        for group, first, last in groups:
            if group != "torso":
                continue
            for p in positions[first:last + 1]:
                if lo <= p[1] <= hi:
                    widest = max(widest, abs(p[0]))
        out[label] = widest
    return out


ENCLOSURE_WORST, ENCLOSURE_NAME, ENCLOSURE_COUNT = muscle_enclosure()
CLEARANCE = torso_arm_clearance()
FEMALE_WIDTHS = torso_half_widths(M.positions, M.groups)

# --------------------------------------------------------------------- binary buffer
class GlbBuffer:
    def __init__(self):
        self.data = bytearray()
        self.views = []
        self.accessors = []

    def _align(self):
        while len(self.data) % 4:
            self.data.append(0)

    def view(self, payload, target=None):
        self._align()
        offset = len(self.data)
        self.data.extend(payload)
        view = {"buffer": 0, "byteOffset": offset, "byteLength": len(payload)}
        if target is not None:
            view["target"] = target
        self.views.append(view)
        return len(self.views) - 1

    def accessor(self, view, component_type, count, type_, min_=None, max_=None):
        accessor = {"bufferView": view, "componentType": component_type, "count": count, "type": type_}
        if min_ is not None:
            accessor["min"] = min_
        if max_ is not None:
            accessor["max"] = max_
        self.accessors.append(accessor)
        return len(self.accessors) - 1


def pack(fmt, values):
    return struct.pack("<" + fmt * len(values), *values)


buf = GlbBuffer()

index_accessor = buf.accessor(buf.view(pack("H", M.indices), 34963), 5123, len(M.indices), "SCALAR")
position_accessor = buf.accessor(
    buf.view(pack("f", [c for p in M.positions for c in p]), 34962), 5126, len(M.positions), "VEC3",
    [min(p[i] for p in M.positions) for i in range(3)],
    [max(p[i] for p in M.positions) for i in range(3)],
)
normal_accessor = buf.accessor(
    buf.view(pack("f", [c for n in M.normals for c in n]), 34962), 5126, len(M.normals), "VEC3")
uv_accessor = buf.accessor(
    buf.view(pack("f", [c for uv in M.uvs for c in uv]), 34962), 5126, len(M.uvs), "VEC2")
joints_accessor = buf.accessor(
    buf.view(bytes(b for j in M.joints for b in j), 34962), 5121, len(M.joints), "VEC4")
weights_accessor = buf.accessor(
    buf.view(pack("f", [w for ws in M.weights for w in ws]), 34962), 5126, len(M.weights), "VEC4")

morph_accessors = []
for m in range(len(MORPHS)):
    flat = []
    for deltas in MORPH_DELTAS:
        flat.extend(deltas[m])
    accessor = buf.accessor(
        buf.view(pack("f", flat), 34962), 5126, len(M.positions), "VEC3",
        [min(deltas[m][i] for deltas in MORPH_DELTAS) for i in range(3)],
        [max(deltas[m][i] for deltas in MORPH_DELTAS) for i in range(3)],
    )
    morph_accessors.append(accessor)

# The ground plane sits on the mesh's own lowest vertex: the engine's ankle is above its ground.
GROUND_Y = min(p[1] for p in M.positions)
GROUND_HALF = 8.0
ground_positions = [
    (-GROUND_HALF, GROUND_Y, -GROUND_HALF), (GROUND_HALF, GROUND_Y, -GROUND_HALF),
    (GROUND_HALF, GROUND_Y, GROUND_HALF), (-GROUND_HALF, GROUND_Y, GROUND_HALF),
]
ground_indices = [0, 2, 1, 0, 3, 2]
ground_index_accessor = buf.accessor(
    buf.view(pack("H", ground_indices), 34963), 5123, len(ground_indices), "SCALAR")
ground_position_accessor = buf.accessor(
    buf.view(pack("f", [c for p in ground_positions for c in p]), 34962), 5126, 4, "VEC3",
    [min(p[i] for p in ground_positions) for i in range(3)],
    [max(p[i] for p in ground_positions) for i in range(3)],
)
ground_normal_accessor = buf.accessor(
    buf.view(pack("f", [0.0, 1.0, 0.0] * 4), 34962), 5126, 4, "VEC3")
ground_uv_accessor = buf.accessor(
    buf.view(pack("f", [0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0]), 34962), 5126, 4, "VEC2")

# --------------------------------------------------------------------- nodes, skin, scene
NODE_NAMES = rig.NODE_NAMES
NODE_PARENT = rig.NODE_PARENT
NODE_POS = rig.NODE_POS

nodes = []
node_index = {}


def joint_node(i):
    parent = NODE_PARENT[i]
    x, y, z = NODE_POS[i]
    if parent >= 0:
        px, py, pz = NODE_POS[parent]
        translation = [x - px, y - py, z - pz]
    else:
        translation = [x, y, z]
    node = {"name": NODE_NAMES[i], "translation": translation}
    children = [joint_node(c) for c in range(len(NODE_NAMES)) if NODE_PARENT[c] == i]
    if children:
        node["children"] = children
    nodes.append(node)
    index = len(nodes) - 1
    node_index[NODE_NAMES[i]] = index
    return index


armature_index = len(nodes)
nodes.append({"name": "Armature"})
nodes[armature_index]["children"] = [joint_node(0)]

mesh_node = len(nodes)
nodes.append({"name": "HumanoidMesh", "mesh": 0, "skin": 0})

ground_node = len(nodes)
nodes.append({"name": "Ground", "mesh": 1})

inverse_binds = []
for (x, y, z) in NODE_POS:
    inverse_binds.extend([1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, -x, -y, -z, 1.0])
ibm_accessor = buf.accessor(buf.view(pack("f", inverse_binds)), 5126, len(NODE_NAMES), "MAT4")

gltf = {
    "asset": {
        "version": "2.0",
        "generator": "monk-fitness humanoid_female_athletic generator (female radii on the humanoid_v2 rig)",
        "copyright": "Generated for the Monk Fitness character runtime; no third-party art.",
    },
    "scene": 0,
    "scenes": [{"name": "Humanoid", "nodes": [armature_index, mesh_node, ground_node]}],
    "nodes": nodes,
    "meshes": [{
        "name": "HumanoidBody",
        "weights": [0.0] * len(MORPHS),
        "extras": {"targetNames": MORPHS},
        "primitives": [{
            "attributes": {
                "POSITION": position_accessor,
                "NORMAL": normal_accessor,
                "TEXCOORD_0": uv_accessor,
                "JOINTS_0": joints_accessor,
                "WEIGHTS_0": weights_accessor,
            },
            "indices": index_accessor,
            "material": 0,
            "mode": 4,
            "targets": [{"POSITION": a} for a in morph_accessors],
        }],
    }, {
        "name": "Ground",
        "primitives": [{
            "attributes": {
                "POSITION": ground_position_accessor,
                "NORMAL": ground_normal_accessor,
                "TEXCOORD_0": ground_uv_accessor,
            },
            "indices": ground_index_accessor,
            "material": 1,
            "mode": 4,
        }],
    }],
    "skins": [{
        "name": "HumanoidRig",
        "joints": [node_index[n] for n in NODE_NAMES],
        "inverseBindMatrices": ibm_accessor,
        "skeleton": node_index["Hips"],
    }],
    "materials": [{
        # Opaque on purpose: the translucent X-ray pass is a runtime material instance, so the
        # default body keeps the opaque pass, its depth write and its shadow.
        "name": "Skin",
        "pbrMetallicRoughness": {
            "baseColorFactor": [0.80, 0.68, 0.60, 1.0],
            "metallicFactor": 0.0,
            "roughnessFactor": 0.52,
        },
    }, {
        "name": "Ground",
        "doubleSided": True,
        "pbrMetallicRoughness": {
            "baseColorFactor": [0.16, 0.17, 0.19, 1.0],
            "metallicFactor": 0.0,
            "roughnessFactor": 0.95,
        },
    }],
    "accessors": buf.accessors,
    "bufferViews": buf.views,
    "buffers": [{"byteLength": len(buf.data)}],
}

while len(buf.data) % 4:
    buf.data.append(0)

json_chunk = json.dumps(gltf, separators=(",", ":"), sort_keys=False).encode("utf-8")
while len(json_chunk) % 4:
    json_chunk += b" "

total = 12 + 8 + len(json_chunk) + 8 + len(buf.data)
glb = bytearray()
glb.extend(struct.pack("<III", 0x46546C67, 2, total))
glb.extend(struct.pack("<II", len(json_chunk), 0x4E4F534A))
glb.extend(json_chunk)
glb.extend(struct.pack("<II", len(buf.data), 0x004E4942))
glb.extend(buf.data)


# --------------------------------------------------------------------- agreement with the baselines
def read_glb(path):
    with open(path, "rb") as f:
        raw = f.read()
    _, _, _ = struct.unpack("<III", raw[:12])
    json_length, json_type = struct.unpack("<II", raw[12:20])
    assert json_type == 0x4E4F534A, "not a JSON chunk"
    document = json.loads(raw[20:20 + json_length].decode("utf-8"))
    binary_offset = 20 + json_length
    bin_length, bin_type = struct.unpack("<II", raw[binary_offset:binary_offset + 8])
    assert bin_type == 0x004E4942, "not a BIN chunk"
    return document, raw[binary_offset + 8:binary_offset + 8 + bin_length]


def positions_of(document, blob):
    primitive = document["meshes"][0]["primitives"][0]
    accessor = document["accessors"][primitive["attributes"]["POSITION"]]
    view = document["bufferViews"][accessor["bufferView"]]
    start = view.get("byteOffset", 0) + accessor.get("byteOffset", 0)
    count = accessor["count"] * 3
    return struct.unpack_from("<" + "f" * count, blob, start), count


def indices_of(document, blob):
    primitive = document["meshes"][0]["primitives"][0]
    accessor = document["accessors"][primitive["indices"]]
    view = document["bufferViews"][accessor["bufferView"]]
    start = view.get("byteOffset", 0) + accessor.get("byteOffset", 0)
    return struct.unpack_from("<" + "H" * accessor["count"], blob, start)


def skeleton_of(document):
    names = [n.get("name") for n in document["nodes"]]
    translations = {n.get("name"): n.get("translation", [0.0, 0.0, 0.0]) for n in document["nodes"]}
    parents = {}
    for node in document["nodes"]:
        for child in node.get("children", []):
            parents[document["nodes"][child].get("name")] = node.get("name")
    return names, translations, parents


def inverse_binds_of(document, blob):
    accessor = document["accessors"][document["skins"][0]["inverseBindMatrices"]]
    view = document["bufferViews"][accessor["bufferView"]]
    start = view.get("byteOffset", 0) + accessor.get("byteOffset", 0)
    return struct.unpack_from("<" + "f" * (16 * accessor["count"]), blob, start)


def skeleton_agreement():
    problems = []
    mine_names, mine_pos, mine_parent = skeleton_of(gltf)
    for baseline_path in BASELINES:
        baseline, baseline_blob = read_glb(baseline_path)
        label = os.path.basename(baseline_path)
        base_names, base_pos, base_parent = skeleton_of(baseline)
        if mine_names != base_names:
            problems.append("node list differs from %s" % label)
        for name in mine_names:
            if name == "HumanoidMesh":
                continue
            if mine_pos.get(name) != base_pos.get(name):
                problems.append("rest translation of %s moved off %s" % (name, label))
            if mine_parent.get(name) != base_parent.get(name):
                problems.append("parent of %s moved off %s" % (name, label))
        base_joints = [base_names[i] for i in baseline["skins"][0]["joints"]]
        mine_joints = [mine_names[i] for i in gltf["skins"][0]["joints"]]
        if mine_joints != base_joints:
            problems.append("skin joint list differs from %s" % label)
        if inverse_binds_of(baseline, baseline_blob) != inverse_binds_of(gltf, buf.data):
            problems.append("inverse binds differ from %s" % label)
    return problems


def topology_agreement():
    """The female skin is the athletic mesh re-radiused: same indices, same weights, new positions."""
    athletic, athletic_blob = read_glb(BASELINES[1])
    problems = []
    if indices_of(athletic, athletic_blob) != tuple(M.indices):
        problems.append("index buffer differs from humanoid_athletic")
    _, count = positions_of(athletic, athletic_blob)
    if count != len(M.positions) * 3:
        problems.append("vertex count %d differs from humanoid_athletic's %d"
                        % (len(M.positions), count // 3))
        return problems, 0.0, 0.0, 0, []
    flat, _ = positions_of(athletic, athletic_blob)
    base_positions = [(flat[i], flat[i + 1], flat[i + 2]) for i in range(0, count, 3)]
    deltas = []
    for i in range(0, count, 3):
        dx = M.positions[i // 3][0] - flat[i]
        dy = M.positions[i // 3][1] - flat[i + 1]
        dz = M.positions[i // 3][2] - flat[i + 2]
        deltas.append((dx * dx + dy * dy + dz * dz) ** 0.5)
    moved = sum(1 for d in deltas if d > 1e-4)
    return problems, sum(deltas) / len(deltas), max(deltas), moved, base_positions


AGREEMENT = skeleton_agreement()
TOPOLOGY, MEAN_SHIFT, MAX_SHIFT, MOVED, ATHLETIC_POSITIONS = topology_agreement()
ATHLETIC_WIDTHS = torso_half_widths(ATHLETIC_POSITIONS, M.groups) if ATHLETIC_POSITIONS else {}

CHECKS = list(AGREEMENT) + list(TOPOLOGY)
if not 30_000 <= TRIANGLES <= 40_000:
    CHECKS.append("triangle count %d outside 30000..40000" % TRIANGLES)
if CLEARANCE is None or CLEARANCE < 0.010:
    CHECKS.append("torso/arm clearance %s below 10 mm" % CLEARANCE)
if ENCLOSURE_WORST > 0.85:
    CHECKS.append("muscle %s sits at %.2f of the skin surface" % (ENCLOSURE_NAME, ENCLOSURE_WORST))
if MOVED < len(M.positions) // 2:
    CHECKS.append("only %d of %d vertices moved off the athletic skin" % (MOVED, len(M.positions)))
# The read is relative to the athletic asset, not an absolute taper: a linear tube cannot be concave,
# so what a preset can promise is a fuller pelvis and a narrower waist and chest than the V.
for band in ("hip", "waist", "chest"):
    mine, base = FEMALE_WIDTHS[band], ATHLETIC_WIDTHS.get(band, 0.0)
    wrong = mine <= base if band == "hip" else mine >= base
    if base and wrong:
        CHECKS.append("%s half-width %.0f mm is not %s the athletic asset's %.0f mm"
                      % (band, mine * 1000.0, "wider than" if band == "hip" else "narrower than",
                         base * 1000.0))


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true",
                        help="regenerate in memory and require a byte-identical sha256 against the committed asset")
    args = parser.parse_args(argv)

    digest = hashlib.sha256(glb).hexdigest()
    print("humanoid_female_athletic  joints %d  triangles %d  vertices %d  morphs %d"
          % (len(NODE_NAMES), TRIANGLES, len(M.positions), len(MORPHS)))
    print("  skeleton             %s" % ("identical to humanoid_v2 and humanoid_athletic"
                                         if not AGREEMENT else "DIFFERS"))
    print("  topology             %s" % ("identical to humanoid_athletic"
                                         if not TOPOLOGY else "DIFFERS"))
    print("  surface              mean move %.1f mm, max %.1f mm, %d of %d vertices"
          % (MEAN_SHIFT * 1000.0, MAX_SHIFT * 1000.0, MOVED, len(M.positions)))
    print("  silhouette           hip %.0f / waist %.0f / chest %.0f mm  (athletic %.0f / %.0f / %.0f)"
          % (FEMALE_WIDTHS["hip"] * 1000.0, FEMALE_WIDTHS["waist"] * 1000.0, FEMALE_WIDTHS["chest"] * 1000.0,
             ATHLETIC_WIDTHS.get("hip", 0.0) * 1000.0, ATHLETIC_WIDTHS.get("waist", 0.0) * 1000.0,
             ATHLETIC_WIDTHS.get("chest", 0.0) * 1000.0))
    print("  torso/arm clearance  %s" % ("n/a" if CLEARANCE is None else "%.2f mm" % (CLEARANCE * 1000.0)))
    print("  muscle enclosure     worst %.2f of the surface (%s), %d helper points"
          % (ENCLOSURE_WORST, ENCLOSURE_NAME, ENCLOSURE_COUNT))
    print("  sha256               %s" % digest)

    if CHECKS:
        print("FAIL: " + "; ".join(CHECKS))
        return 1

    if args.check:
        if not os.path.exists(OUT):
            print("FAIL: %s is missing" % OUT)
            return 1
        with open(OUT, "rb") as f:
            on_disk = hashlib.sha256(f.read()).hexdigest()
        if on_disk != digest:
            print("FAIL: %s is stale (on disk %s, generator writes %s)" % (OUT, on_disk, digest))
            return 1
        print("OK: %s matches the generator byte for byte" % os.path.basename(OUT))
        return 0

    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "wb") as f:
        f.write(glb)
    print("wrote %s (%d bytes, %.2f MB)" % (OUT, total, total / 1024.0 / 1024.0))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
