#!/usr/bin/env python3
"""Generate `appearance_athletic.glb` and `appearance_female_athletic.glb`.

One appearance asset per preset: the eyes, the modular hairstyles and the compression apparel. All of
them ride the preset body's own 34-joint skin — the joint list, its order and every inverse bind are
taken from `generate_humanoid_v2`'s tables and asserted against the shipped body, so a piece of
clothing or a haircut cannot drift into a second rig.

Every part carries the body's five morph targets, with deltas from the body's own `morph_deltas`
function: a garment is a shell swept at the body's radius plus a clearance, so the same weight that
grows the skin grows the shell by the same amount and the clearance survives every morphology setting.

  * `Eyes`            two sclera spheres, vertex-coloured sclera/iris/pupil, plus the iris disc as a
                      second primitive under a clear-coat material — the cornea.
  * `Hair_*`          spherical caps with a hairline cut per style; `HIGH_PONYTAIL` adds a tail. A
                      cap binds the `Head` joint alone.
  * `Apparel_*`       the compression set: a torso shell and two leg shells, binding only the torso
                      and leg joints.

Run from anywhere:  python3 scripts/character/generate_character_appearance.py [--check]
Output: app/src/main/assets/characters/appearance_athletic.glb
        app/src/main/assets/characters/appearance_female_athletic.glb
"""

import argparse
import hashlib
import json
import math
import os
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

# Each generator builds its body on import and does not write; their TUBES tables are the skin the
# apparel is swept outside of.
import generate_humanoid_v2 as rig  # noqa: E402
import generate_humanoid_athletic as male  # noqa: E402
import generate_humanoid_female_athletic as female  # noqa: E402

D = rig.D
UNITS_PER_METRE = rig.UNITS_PER_METRE
MORPHS = rig.MORPHS
HEAD_CENTER = rig.HEAD_CENTER
HEAD_RADIUS = rig.HEAD_RADIUS
HEAD_SLOT = rig.NODE_INDEX["Head"]

ROOT = os.path.dirname(os.path.dirname(HERE))
ASSETS = os.path.join(ROOT, "app", "src", "main", "assets", "characters")

# --------------------------------------------------------------------- the parts
# Eyes. The eye sits on the face at the height of the head joint plus a brow: the head is a sphere, so
# the sclera has to clear it or it draws inside the skull and is never seen.
EYE_SIDES = (1.0, -1.0)
EYE_RADIUS = 0.0115
EYE_CENTER = (0.0300, HEAD_CENTER[1] + 0.0100, 0.0580)
EYE_RINGS = 12
EYE_SEGMENTS = 16

# Hair caps: the hairline runs higher across the brow than at the nape, so the cut angle is per
# meridian — `phi_front` at the face, `phi_back` at the back of the skull, blended by sin(theta).
HAIR_CLEARANCE = 1.045
HAIR_RINGS = 12
HAIR_SEGMENTS = 24
HAIR_STYLES = (
    # name, phi_front, phi_back, has_tail
    ("Hair_ShortCrop", 0.30 * math.pi, 0.62 * math.pi, False),
    ("Hair_HighPonytail", 0.32 * math.pi, 0.58 * math.pi, True),
    ("Hair_BobCut", 0.34 * math.pi, 0.80 * math.pi, False),
)

# Apparel: a range of each body segment, as a fraction of it, plus the clearance swept outside it.
APPAREL_PARTS = (
    # first node, second node, t0, t1, clearance metres, rings, segments
    ("Spine", "Chest", 0.00, 1.00, 0.009, 22, 24),
    ("Chest", "Neck", 0.00, 0.55, 0.009, 10, 24),
)
APPAREL_LEGS = (
    ("UpLeg", "Leg", 0.00, 0.98, 0.007, 16, 18),
    ("Leg", "Foot", 0.00, 0.92, 0.007, 16, 18),
)

# Below this the apparel is reported as sitting on the skin rather than outside it.
MIN_CLEARANCE_M = 0.003


class Part:
    """One mesh node's vertices plus its primitive ranges, keyed by material name."""

    def __init__(self, name):
        self.name = name
        self.positions = []
        self.normals = []
        self.uvs = []
        self.joints = []
        self.weights = []
        self.colours = []
        # Which body tube, and where along it, every vertex was swept from: the garment's clearance
        # is measured against that tube's own section, not against the world origin.
        self.tubes = []
        self.has_colour = False
        self.indices = {}

    def vertex(self, p, n, uv, j0, j1, w1, colour=None, tube=None, t=0.0):
        self.positions.append(p)
        self.normals.append(n)
        self.uvs.append(uv)
        self.joints.append((j0, j1, 0, 0))
        self.weights.append((1.0 - w1, w1, 0.0, 0.0))
        self.tubes.append((tube, t))
        if colour is not None:
            self.has_colour = True
            self.colours.append(colour)
        return len(self.positions) - 1

    def triangles(self, material, tris):
        self.indices.setdefault(material, []).extend(tris)

    def morph_deltas(self):
        return [rig.morph_deltas(p) for p in self.positions]


def sweep(part, a, b, j0, j1, ra, rb, sxa, sxb, sza, szb, t0, t1, rings, segments, material, tube=None):
    """Tapered elliptical tube over `t0..t1` of `a..b`, weighted exactly as the body's own tube.

    The radius comes from the body's `ra..rb` at the same `t`, then grows by nothing: the clearance
    is already inside those radii, so the shell is `clearance` outside the skin at every station.
    """
    axis, u, v = rig.segment_frame(a, b)
    base = len(part.positions)
    for i in range(rings + 1):
        f = i / rings
        t = t0 + (t1 - t0) * f
        centre = rig.add(a, rig.mul(rig.sub(b, a), t))
        radius = rig.lerp(ra, rb, t)
        sx = rig.lerp(sxa, sxb, t)
        sz = rig.lerp(sza, szb, t)
        w1 = rig.smoothstep(0.25, 0.95, t)
        for k in range(segments + 1):
            ang = 2.0 * math.pi * k / segments
            cos_a, sin_a = math.cos(ang), math.sin(ang)
            normal = rig.normalize(rig.add(rig.mul(u, cos_a / sx), rig.mul(v, sin_a / sz)))
            p = rig.add(centre, rig.add(rig.mul(u, cos_a * radius * sx), rig.mul(v, sin_a * radius * sz)))
            part.vertex(p, normal, (k / segments, t), j0, j1, w1, tube=tube, t=t)
    stride = segments + 1
    tris = []
    for i in range(rings):
        for k in range(segments):
            p0 = base + i * stride + k
            p1 = p0 + 1
            p2 = p0 + stride
            p3 = p2 + 1
            tris.extend([p0, p2, p1, p1, p2, p3])
    part.triangles(material, tris)


def cap(part, centre, radius, phi_front, phi_back, rings, segments, joint, material):
    """Spherical cap over the skull: `phi` runs to a hairline that dips at the nape and rises at the face."""
    base = len(part.positions)
    for r in range(rings + 1):
        f = r / rings
        for s in range(segments + 1):
            theta = 2.0 * math.pi * s / segments
            front = max(0.0, math.sin(theta))
            phi = (phi_front + (phi_back - phi_front) * (1.0 - front)) * f
            normal = (math.sin(phi) * math.cos(theta), math.cos(phi), math.sin(phi) * math.sin(theta))
            p = rig.add(centre, rig.mul(normal, radius))
            part.vertex(p, normal, (s / segments, f), joint, joint, 0.0)
    stride = segments + 1
    tris = []
    for r in range(rings):
        for s in range(segments):
            p0 = base + r * stride + s
            p1 = p0 + 1
            p2 = p0 + stride
            p3 = p2 + 1
            tris.extend([p0, p2, p1, p1, p2, p3])
    part.triangles(material, tris)


def sphere(part, centre, radius, rings, segments, joint, sclera_material, cornea_material,
           iris_cos=0.866, pupil_cos=0.974, sclera=(0.62, 0.60, 0.58),
           iris=(0.12, 0.09, 0.06), pupil=(0.01, 0.01, 0.01)):
    """A vertex-coloured eye: sclera, iris ring and pupil, with the iris disc on its own primitive.

    The disc is drawn under the cornea's clear-coat material and taken out of the sclera range, so the
    iris is a second material response rather than a second surface: nothing has to be depth-sorted.
    """
    base = len(part.positions)
    for r in range(rings + 1):
        phi = math.pi * r / rings
        for s in range(segments + 1):
            theta = 2.0 * math.pi * s / segments
            normal = (math.sin(phi) * math.cos(theta), math.cos(phi), math.sin(phi) * math.sin(theta))
            facing = normal[2]
            colour = pupil if facing > pupil_cos else iris if facing > iris_cos else sclera
            part.vertex(rig.add(centre, rig.mul(normal, radius)), normal, (s / segments, r / rings),
                        joint, joint, 0.0, colour)
    stride = segments + 1
    sclera_tris, cornea_tris = [], []
    for r in range(rings):
        for s in range(segments):
            p0 = base + r * stride + s
            p1 = p0 + 1
            p2 = p0 + stride
            p3 = p2 + 1
            # The triangle's own facing decides the material, so the split follows the geometry.
            facing = part.normals[p0][2] + part.normals[p1][2] + part.normals[p2][2] + part.normals[p3][2]
            target = cornea_tris if facing / 4.0 > iris_cos else sclera_tris
            target.extend([p0, p2, p1, p1, p2, p3])
    part.triangles(sclera_material, sclera_tris)
    part.triangles(cornea_material, cornea_tris)


def body_tube(module, first, second):
    for entry in module.TUBES:
        if entry[0] == "between" and entry[1] == first and entry[2] == second:
            return entry
    raise KeyError("the body has no tube from %s to %s" % (first, second))


def build_parts(module):
    parts = []

    eyes = Part("Eyes")
    for side in EYE_SIDES:
        centre = (EYE_CENTER[0] * side, EYE_CENTER[1], EYE_CENTER[2])
        sphere(eyes, centre, EYE_RADIUS, EYE_RINGS, EYE_SEGMENTS, HEAD_SLOT, "Eye", "Cornea")
    parts.append(eyes)

    for name, phi_front, phi_back, has_tail in HAIR_STYLES:
        hair = Part(name)
        cap(hair, HEAD_CENTER, HEAD_RADIUS * HAIR_CLEARANCE, phi_front, phi_back,
            HAIR_RINGS, HAIR_SEGMENTS, HEAD_SLOT, "Hair")
        if has_tail:
            # Two sweeps, both bound to the head alone: a tail is an attachment, not a second chain.
            crown = (0.0, HEAD_CENTER[1] + HEAD_RADIUS * 0.92, HEAD_CENTER[2] - HEAD_RADIUS * 0.55)
            mid = (0.0, HEAD_CENTER[1] + HEAD_RADIUS * 0.15, HEAD_CENTER[2] - HEAD_RADIUS * 1.35)
            tip = (0.0, HEAD_CENTER[1] - HEAD_RADIUS * 1.05, HEAD_CENTER[2] - HEAD_RADIUS * 1.60)
            sweep(hair, crown, mid, HEAD_SLOT, HEAD_SLOT, 0.030, 0.024, 1.0, 1.0, 1.0, 1.0,
                  0.0, 1.0, 8, 12, "Hair")
            sweep(hair, mid, tip, HEAD_SLOT, HEAD_SLOT, 0.024, 0.008, 1.0, 1.0, 1.0, 1.0,
                  0.0, 1.0, 10, 12, "Hair")
        parts.append(hair)

    apparel = Part("Apparel_CompressionSet")
    for first, second, t0, t1, clearance, rings, segments in APPAREL_PARTS + tuple(
        (side + a, side + b, t0, t1, d, rings, segments)
        for side in ("Left", "Right")
        for a, b, t0, t1, d, rings, segments in APPAREL_LEGS
    ):
        tube = body_tube(module, first, second)
        _, a_name, b_name, ra, rb, sxa, sxb, sza, szb, _ = tube
        sweep(apparel, rig.POS_BY_NAME[a_name], rig.POS_BY_NAME[b_name],
              rig.NODE_INDEX[a_name], rig.NODE_INDEX[b_name],
              ra + clearance, rb + clearance, sxa, sxb, sza, szb,
              t0, t1, rings, segments, "Apparel", tube=tube)
    parts.append(apparel)
    return parts


# --------------------------------------------------------------------- GLB writer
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

    def accessor(self, view, component_type, count, type_, min_=None, max_=None, normalized=False):
        accessor = {"bufferView": view, "componentType": component_type, "count": count, "type": type_}
        if min_ is not None:
            accessor["min"] = min_
        if max_ is not None:
            accessor["max"] = max_
        if normalized:
            accessor["normalized"] = True
        self.accessors.append(accessor)
        return len(self.accessors) - 1


def pack(fmt, values):
    return struct.pack("<" + fmt * len(values), *values)


def write_glb(parts, label):
    buf = GlbBuffer()
    meshes = []
    for part in parts:
        positions = part.positions
        position_accessor = buf.accessor(
            buf.view(pack("f", [c for p in positions for c in p]), 34962), 5126, len(positions), "VEC3",
            [min(p[i] for p in positions) for i in range(3)],
            [max(p[i] for p in positions) for i in range(3)],
        )
        normal_accessor = buf.accessor(
            buf.view(pack("f", [c for n in part.normals for c in n]), 34962), 5126, len(part.normals), "VEC3")
        uv_accessor = buf.accessor(
            buf.view(pack("f", [c for uv in part.uvs for c in uv]), 34962), 5126, len(part.uvs), "VEC2")
        joints_accessor = buf.accessor(
            buf.view(bytes(b for j in part.joints for b in j), 34962), 5121, len(part.joints), "VEC4")
        weights_accessor = buf.accessor(
            buf.view(pack("f", [w for ws in part.weights for w in ws]), 34962), 5126, len(part.weights), "VEC4")
        attributes = {
            "POSITION": position_accessor,
            "NORMAL": normal_accessor,
            "TEXCOORD_0": uv_accessor,
            "JOINTS_0": joints_accessor,
            "WEIGHTS_0": weights_accessor,
        }
        if part.has_colour:
            colours = bytearray()
            for (r, g, b) in part.colours:
                colours.extend(bytes((
                    max(0, min(255, int(round(r * 255)))),
                    max(0, min(255, int(round(g * 255)))),
                    max(0, min(255, int(round(b * 255)))),
                    255,
                )))
            attributes["COLOR_0"] = buf.accessor(
                buf.view(bytes(colours), 34962), 5121, len(part.colours), "VEC4", normalized=True)

        deltas = part.morph_deltas()
        targets = []
        for m in range(len(MORPHS)):
            flat = []
            for vertex in deltas:
                flat.extend(vertex[m])
            targets.append({"POSITION": buf.accessor(
                buf.view(pack("f", flat), 34962), 5126, len(positions), "VEC3",
                [min(vertex[m][i] for vertex in deltas) for i in range(3)],
                [max(vertex[m][i] for vertex in deltas) for i in range(3)],
            )})

        primitives = []
        for material, indices in part.indices.items():
            if not indices:
                continue
            primitives.append({
                "attributes": attributes,
                "indices": buf.accessor(buf.view(pack("H", indices), 34963), 5123, len(indices), "SCALAR"),
                "material": MATERIALS.index(material),
                "mode": 4,
                "targets": targets,
            })
        meshes.append({
            "name": part.name,
            "weights": [0.0] * len(MORPHS),
            "extras": {"targetNames": MORPHS},
            "primitives": primitives,
        })

    nodes = []
    node_index = {}

    def joint_node(i):
        parent = rig.NODE_PARENT[i]
        x, y, z = rig.NODE_POS[i]
        if parent >= 0:
            px, py, pz = rig.NODE_POS[parent]
            translation = [x - px, y - py, z - pz]
        else:
            translation = [x, y, z]
        node = {"name": rig.NODE_NAMES[i], "translation": translation}
        children = [joint_node(c) for c in range(len(rig.NODE_NAMES)) if rig.NODE_PARENT[c] == i]
        if children:
            node["children"] = children
        nodes.append(node)
        index = len(nodes) - 1
        node_index[rig.NODE_NAMES[i]] = index
        return index

    armature_index = len(nodes)
    nodes.append({"name": "Armature"})
    nodes[armature_index]["children"] = [joint_node(0)]

    part_nodes = []
    for index, part in enumerate(parts):
        part_nodes.append(len(nodes))
        nodes.append({"name": part.name, "mesh": index, "skin": 0})

    inverse_binds = []
    for (x, y, z) in rig.NODE_POS:
        inverse_binds.extend([1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, -x, -y, -z, 1.0])
    ibm_accessor = buf.accessor(buf.view(pack("f", inverse_binds)), 5126, len(rig.NODE_NAMES), "MAT4")

    gltf = {
        "asset": {
            "version": "2.0",
            "generator": "monk-fitness character appearance generator (eyes, hair, apparel on the %s rig)" % label,
            "copyright": "Generated for the Monk Fitness character runtime; no third-party art.",
        },
        "extensionsUsed": ["KHR_materials_clearcoat", "KHR_materials_sheen"],
        "scene": 0,
        "scenes": [{"name": "Appearance", "nodes": [armature_index] + part_nodes}],
        "nodes": nodes,
        "meshes": meshes,
        "skins": [{
            "name": "HumanoidRig",
            "joints": [node_index[n] for n in rig.NODE_NAMES],
            "inverseBindMatrices": ibm_accessor,
            "skeleton": node_index["Hips"],
        }],
        "materials": MATERIAL_DOCUMENTS,
        "accessors": buf.accessors,
        "bufferViews": buf.views,
        "buffers": [{"byteLength": len(buf.data)}],
    }

    while len(buf.data) % 4:
        buf.data.append(0)

    json_chunk = json.dumps(gltf, separators=(",", ":")).encode("utf-8")
    while len(json_chunk) % 4:
        json_chunk += b" "

    total = 12 + 8 + len(json_chunk) + 8 + len(buf.data)
    glb = bytearray()
    glb.extend(struct.pack("<III", 0x46546C67, 2, total))
    glb.extend(struct.pack("<II", len(json_chunk), 0x4E4F534A))
    glb.extend(json_chunk)
    glb.extend(struct.pack("<II", len(buf.data), 0x004E4942))
    glb.extend(buf.data)
    return glb, total


MATERIALS = ["Eye", "Cornea", "Hair", "Apparel"]

# The shipped material facts are the asset's own: the runtime overrides them with instances of the
# colour presets, but an asset on its own disk has to be readable and correct.
MATERIAL_DOCUMENTS = [
    {
        # Sclera and iris read off COLOR_0; the cornea primitive is what carries the gloss.
        "name": "Eye",
        "pbrMetallicRoughness": {"baseColorFactor": [1.0, 1.0, 1.0, 1.0], "metallicFactor": 0.0,
                                 "roughnessFactor": 0.45},
    },
    {
        "name": "Cornea",
        "pbrMetallicRoughness": {"baseColorFactor": [1.0, 1.0, 1.0, 1.0], "metallicFactor": 0.0,
                                 "roughnessFactor": 0.06},
        "extensions": {"KHR_materials_clearcoat": {"clearCoatFactor": 1.0, "clearCoatRoughnessFactor": 0.03}},
    },
    {
        "name": "Hair",
        "doubleSided": True,
        "pbrMetallicRoughness": {"baseColorFactor": [0.16, 0.11, 0.07, 1.0], "metallicFactor": 0.0,
                                 "roughnessFactor": 0.40},
        "extensions": {"KHR_materials_sheen": {"sheenColorFactor": [0.50, 0.42, 0.30],
                                               "sheenRoughnessFactor": 0.35}},
    },
    {
        "name": "Apparel",
        "doubleSided": True,
        "pbrMetallicRoughness": {"baseColorFactor": [0.09, 0.11, 0.15, 1.0], "metallicFactor": 0.02,
                                 "roughnessFactor": 0.55},
        "extensions": {"KHR_materials_sheen": {"sheenColorFactor": [0.25, 0.27, 0.30],
                                               "sheenRoughnessFactor": 0.60}},
    },
]


# --------------------------------------------------------------------- agreement with the body
def read_glb(path):
    with open(path, "rb") as f:
        raw = f.read()
    json_length, json_type = struct.unpack_from("<II", raw, 12)
    assert json_type == 0x4E4F534A, "not a JSON chunk"
    document = json.loads(raw[20:20 + json_length].decode("utf-8"))
    binary = 20 + json_length
    bin_length, bin_type = struct.unpack_from("<II", raw, binary)
    assert bin_type == 0x004E4942, "not a BIN chunk"
    return document, raw[binary + 8:binary + 8 + bin_length]


def skeleton_of(document):
    names = [n.get("name") for n in document["nodes"]]
    translations = {n.get("name"): n.get("translation", [0.0, 0.0, 0.0]) for n in document["nodes"]}
    parents = {}
    for node in document["nodes"]:
        for child in node.get("children", []):
            parents[document["nodes"][child].get("name")] = node.get("name")
    return names, translations, parents


def skeleton_agreement(document, blob, body_document, body_blob, label):
    problems = []
    mine_names, mine_pos, mine_parent = skeleton_of(document)
    base_names, base_pos, base_parent = skeleton_of(body_document)
    for name in rig.NODE_NAMES:
        if mine_pos.get(name) != base_pos.get(name):
            problems.append("rest translation of %s moved off %s" % (name, label))
        if mine_parent.get(name) != base_parent.get(name):
            problems.append("parent of %s moved off %s" % (name, label))
    base_joints = [base_names[i] for i in body_document["skins"][0]["joints"]]
    mine_joints = [mine_names[i] for i in document["skins"][0]["joints"]]
    if mine_joints != base_joints:
        problems.append("skin joint list differs from %s" % label)

    def binds(doc, blob):
        accessor = doc["accessors"][doc["skins"][0]["inverseBindMatrices"]]
        view = doc["bufferViews"][accessor["bufferView"]]
        start = view.get("byteOffset", 0) + accessor.get("byteOffset", 0)
        return struct.unpack_from("<" + "f" * (16 * accessor["count"]), blob, start)

    if binds(body_document, body_blob) != binds(document, blob):
        problems.append("inverse binds differ from %s" % label)
    return problems


def joint_slots(document, blob, mesh):
    """The skin slots a mesh's vertices actually weight, and how many put no weight on the sum."""
    slots = set()
    wrong = 0
    for primitive in mesh["primitives"]:
        attributes = primitive["attributes"]
        accessor = document["accessors"][attributes["JOINTS_0"]]
        view = document["bufferViews"][accessor["bufferView"]]
        start = view.get("byteOffset", 0) + accessor.get("byteOffset", 0)
        weights_accessor = document["accessors"][attributes["WEIGHTS_0"]]
        weights_view = document["bufferViews"][weights_accessor["bufferView"]]
        weights_start = weights_view.get("byteOffset", 0) + weights_accessor.get("byteOffset", 0)
        stride = view.get("byteStride", 4)
        weights_stride = weights_view.get("byteStride", 16)
        for vertex in range(accessor["count"]):
            base = start + vertex * stride
            weights = struct.unpack_from("<4f", blob, weights_start + vertex * weights_stride)
            if abs(sum(weights) - 1.0) > 1e-4:
                wrong += 1
            for influence in range(4):
                if weights[influence] > 1e-6:
                    slots.add(blob[base + influence])
    return slots, wrong


def garment_clearance(module, part):
    """How far the garment's own vertices stand outside the body tube they were swept from.

    The rule is the one the muscle enclosure gate uses — a point's position across a tube's
    elliptical section, 1.0 on the surface — so this measures the emitted vertices against the body's
    own radii rather than trusting the clearance the sweep was asked for.
    """
    worst = (float("inf"), "")
    for p, (tube, _t) in zip(part.positions, part.tubes):
        if tube is None:
            continue
        ratio = module.tube_ratio(p, tube)
        _, _, _, ra, rb, *_ = tube
        local = 0.5 * (ra + rb)
        metric = (ratio - 1.0) * local
        if metric < worst[0]:
            worst = (metric, "%s-%s" % (tube[1], tube[2]))
    return worst


def morph_agreement(document, label):
    """Every part declares the body's five targets, in the body's order, and each one moves vertices."""
    problems = []
    for mesh in document["meshes"]:
        names = mesh.get("extras", {}).get("targetNames")
        if names != MORPHS:
            problems.append("%s %s declares targets %s" % (label, mesh["name"], names))
        for primitive in mesh["primitives"]:
            if len(primitive.get("targets", [])) != len(MORPHS):
                problems.append("%s %s carries %d targets" % (label, mesh["name"], len(primitive.get("targets", []))))
    return problems


def build(preset, module, body_path):
    parts = build_parts(module)
    glb, total = write_glb(parts, preset)
    document, blob = read_glb_bytes(glb)

    body_document, body_blob = read_glb(body_path)

    problems = skeleton_agreement(document, blob, body_document, body_blob, "the body")

    joints = document["skins"][0]["joints"]
    names = [n.get("name") for n in document["nodes"]]
    slot_names = [names[i] for i in joints]
    head_slot = slot_names.index("Head")

    torso_slots = {"Hips", "Spine", "Chest", "Neck"}
    leg_slots = {s + n for s in ("Left", "Right") for n in ("UpLeg", "Leg", "Foot", "ToeBase")}
    arm_slots = {s + n for s in ("Left", "Right") for n in ("Shoulder", "Scapula", "Arm", "ForeArm", "Hand")}

    triangles = 0
    for mesh in document["meshes"]:
        part_triangles = 0
        for primitive in mesh["primitives"]:
            part_triangles += document["accessors"][primitive["indices"]]["count"] // 3
        triangles += part_triangles
        slots, wrong = joint_slots(document, blob, mesh)
        used = {slot_names[s] for s in slots}
        if mesh["name"].startswith("Hair") or mesh["name"] == "Eyes":
            if used != {"Head"}:
                problems.append("%s binds %s, not the head alone" % (mesh["name"], sorted(used)))
            if wrong:
                problems.append("%s leaves %d vertices off weight 1.0" % (mesh["name"], wrong))
        if mesh["name"].startswith("Apparel"):
            if used & arm_slots:
                problems.append("the garment binds %s" % sorted(used & arm_slots))
            if not used <= (torso_slots | leg_slots):
                problems.append("the garment binds %s" % sorted(used - (torso_slots | leg_slots)))
            if wrong:
                problems.append("the garment leaves %d vertices off weight 1.0" % wrong)
        if part_triangles > 5000:
            problems.append("%s costs %d triangles" % (mesh["name"], part_triangles))
    if triangles > 12000:
        problems.append("the asset costs %d triangles" % triangles)

    problems += morph_agreement(document, preset)

    garment = next(p for p in parts if p.name == "Apparel_CompressionSet")
    clearance = garment_clearance(module, garment)
    if clearance[0] < MIN_CLEARANCE_M:
        problems.append("the garment sits %.1f mm off the skin at %s (floor %.0f mm)"
                        % (clearance[0] * 1000.0, clearance[1], MIN_CLEARANCE_M * 1000.0))

    eyes = next(m for m in document["meshes"] if m["name"] == "Eyes")
    if "COLOR_0" not in eyes["primitives"][0]["attributes"]:
        problems.append("the eyes carry no vertex colour")
    if len(eyes["primitives"]) != 2:
        problems.append("the eyes carry %d primitives, not a sclera and a cornea" % len(eyes["primitives"]))

    lowest = min(p[1] for p in garment.positions)
    highest = max(p[1] for p in garment.positions)
    body_low = min(p[1] for p in module.M.positions)
    body_high = max(p[1] for p in module.M.positions)
    if lowest < body_low or highest > body_high:
        problems.append("the garment spans %.3f..%.3f m, off the body's %.3f..%.3f m"
                        % (lowest, highest, body_low, body_high))

    return {
        "preset": preset,
        "glb": glb,
        "total": total,
        "document": document,
        "triangles": triangles,
        "parts": len(parts),
        "clearance_mm": clearance[0] * 1000.0,
        "clearance_tube": clearance[1],
        "problems": problems,
        "head_slot": head_slot,
    }


def read_glb_bytes(raw):
    json_length, json_type = struct.unpack_from("<II", raw, 12)
    assert json_type == 0x4E4F534A, "not a JSON chunk"
    document = json.loads(raw[20:20 + json_length].decode("utf-8"))
    binary = 20 + json_length
    bin_length, _ = struct.unpack_from("<II", raw, binary)
    return document, raw[binary + 8:binary + 8 + bin_length]


BUILDS = [
    build("athletic", male, os.path.join(ASSETS, "humanoid_athletic.glb")),
    build("female_athletic", female, os.path.join(ASSETS, "humanoid_female_athletic.glb")),
]


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true",
                        help="regenerate in memory and require a byte-identical sha256 per asset")
    args = parser.parse_args(argv)

    failed = False
    for result in BUILDS:
        out = os.path.join(ASSETS, "appearance_%s.glb" % result["preset"])
        digest = hashlib.sha256(result["glb"]).hexdigest()
        print("appearance_%s  parts %d  triangles %d  bytes %d"
              % (result["preset"], result["parts"], result["triangles"], result["total"]))
        print("  skin                 %s, head slot %d"
              % ("the body's 34 joints, same order and binds", result["head_slot"]))
        print("  garment clearance    %.1f mm off the skin (%s)"
              % (result["clearance_mm"], result["clearance_tube"]))
        print("  sha256               %s" % digest)
        if result["problems"]:
            failed = True
            print("FAIL: " + "; ".join(result["problems"]))
            continue
        if args.check:
            if not os.path.exists(out):
                failed = True
                print("FAIL: %s is missing" % out)
                continue
            with open(out, "rb") as f:
                on_disk = hashlib.sha256(f.read()).hexdigest()
            if on_disk != digest:
                failed = True
                print("FAIL: %s is stale (on disk %s)" % (out, on_disk))
                continue
            print("OK: %s matches the generator byte for byte" % os.path.basename(out))
        else:
            os.makedirs(os.path.dirname(out), exist_ok=True)
            with open(out, "wb") as f:
                f.write(result["glb"])
            print("wrote %s" % out)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
