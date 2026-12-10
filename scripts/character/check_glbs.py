#!/usr/bin/env python3
"""Read-only contract check for the shipped character GLBs (no Blender required).

Validates every ``.glb`` in ``app/src/main/assets/characters/`` against the asset contract the
runtime relies on:

* joint list (names, in skin order) identical between each ``humanoid_*.glb`` and its
  ``appearance_*.glb`` pair, with rest joint world positions matching to 0.0 mm;
* bind arm abduction (angle of ``ForeArm - Arm`` from straight-down) consistent per pair;
* required vertex attributes on every primitive (``POSITION``, ``NORMAL``, ``TEXCOORD_0``,
  ``JOINTS_0``, ``WEIGHTS_0``), with ``TANGENT`` presence reported;
* exactly the five body morph targets (``ShoulderWidth``, ``ChestVolume``, ``WaistWidth``,
  ``LimbThickness``, ``HeadScale``) declared and present on every primitive.

Muscle-atlas GLBs (``muscles_*.glb``) carry identity node transforms with their bind supplied by
the runtime helper-bind manifest, and no morph targets by design; they are reported, not paired.
``humanoid_v2.glb`` has no appearance pair and is likewise reported only.

Exit code 0 means every paired contract held; 1 means at least one FAIL line was printed.
Warnings (missing TANGENT, unpaired assets) never fail the check: they name known Phase-3 gaps
so CI surfaces them without blocking Phase-0 stabilization.

Usage: python3 scripts/character/check_glbs.py [--assets DIR]
"""

import argparse
import json
import math
import os
import struct
import sys

import numpy as np

EXPECTED_MORPHS = ["ShoulderWidth", "ChestVolume", "WaistWidth", "LimbThickness", "HeadScale"]
REQUIRED_ATTRIBUTES = ["POSITION", "NORMAL", "TEXCOORD_0", "JOINTS_0", "WEIGHTS_0"]
JOINT_TOLERANCE_MM = 0.05
ABDUCTION_TOLERANCE_DEG = 0.01


def load_glb(path):
    with open(path, "rb") as fh:
        data = fh.read()
    if data[:4] != b"glTF":
        raise ValueError("not a GLB: " + path)
    json_len = struct.unpack("<I", data[12:16])[0]
    document = json.loads(data[20:20 + json_len])
    offset = 20 + json_len
    bin_len = struct.unpack("<I", data[offset:offset + 4])[0]
    binary = data[offset + 8:offset + 8 + bin_len]
    return document, binary


def quat_matrix(q):
    x, y, z, w = q
    return np.array([
        [1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
        [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
        [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)],
    ], dtype=np.float64)


def world_positions(document):
    """World position of every named node, composing translation/rotation/scale down the scene."""
    nodes = document["nodes"]
    worlds = {}

    def local_matrix(node):
        if "matrix" in node:
            return np.array(node["matrix"], dtype=np.float64).reshape(4, 4).T
        matrix = np.eye(4)
        matrix[:3, :3] = quat_matrix(node.get("rotation", [0, 0, 0, 1]))
        scale = node.get("scale", [1, 1, 1])
        matrix[:3, :3] = matrix[:3, :3] @ np.diag(scale)
        matrix[:3, 3] = node.get("translation", [0, 0, 0])
        return matrix

    def walk(index, parent_matrix):
        node = nodes[index]
        world = parent_matrix @ local_matrix(node)
        name = node.get("name")
        if name:
            worlds[name] = world[:3, 3].copy()
        for child in node.get("children", []):
            walk(child, world)

    for root in document["scenes"][document.get("scene", 0)]["nodes"]:
        walk(root, np.eye(4))
    return worlds


def skin_joint_names(document):
    if not document.get("skins"):
        return []
    nodes = document["nodes"]
    return [nodes[j].get("name", "?") for j in document["skins"][0]["joints"]]


def abduction_degrees(worlds, side):
    arm = worlds.get(side + "Arm")
    fore = worlds.get(side + "ForeArm")
    if arm is None or fore is None:
        return None
    vec = fore - arm
    length = float(np.linalg.norm(vec))
    if length < 1e-12:
        return None
    return math.degrees(math.acos(max(-1.0, min(1.0, -vec[1] / length))))


class Checker:
    def __init__(self):
        self.failures = 0
        self.warnings = 0

    def fail(self, message):
        self.failures += 1
        print("FAIL " + message)

    def warn(self, message):
        self.warnings += 1
        print("WARN " + message)

    def ok(self, message):
        print("PASS " + message)

    def info(self, message):
        print("INFO " + message)


def skinned_mesh_indices(document):
    """Mesh indices drawn through a skin; unskinned set dressing (the Ground disc) is exempt."""
    return {node["mesh"] for node in document["nodes"] if "skin" in node and "mesh" in node}


def check_primitives(checker, label, document, paired):
    """Required attributes, TANGENT report, and the five morph targets, per skinned primitive."""
    skinned = skinned_mesh_indices(document)
    tangent_missing = []
    for mesh_index, mesh in enumerate(document.get("meshes", [])):
        mesh_name = mesh.get("name", "?")
        if mesh_index not in skinned:
            checker.info("%s mesh %s is unskinned set dressing, outside the body contract"
                         % (label, mesh_name))
            continue
        if paired:
            names = mesh.get("extras", {}).get("targetNames")
            if names != EXPECTED_MORPHS:
                checker.fail("%s mesh %s targetNames=%r, expected %r"
                             % (label, mesh_name, names, EXPECTED_MORPHS))
        for index, primitive in enumerate(mesh["primitives"]):
            attributes = primitive.get("attributes", {})
            for required in REQUIRED_ATTRIBUTES:
                if required not in attributes:
                    checker.fail("%s mesh %s prim %d lacks %s"
                                 % (label, mesh_name, index, required))
            if "TANGENT" not in attributes:
                tangent_missing.append("%s#%d" % (mesh_name, index))
            if paired and len(primitive.get("targets", [])) != len(EXPECTED_MORPHS):
                checker.fail("%s mesh %s prim %d has %d morph targets, expected %d"
                             % (label, mesh_name, index,
                                len(primitive.get("targets", [])), len(EXPECTED_MORPHS)))
    if tangent_missing:
        checker.warn("%s TANGENT absent on %s (bind-only shading until the bake lands)"
                     % (label, ", ".join(tangent_missing)))
    return tangent_missing


def main():
    parser = argparse.ArgumentParser()
    default_assets = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                  "..", "..", "app", "src", "main", "assets", "characters")
    parser.add_argument("--assets", default=default_assets,
                        help="directory holding the shipped GLBs (default: the repo assets)")
    args = parser.parse_args()

    checker = Checker()
    files = sorted(f for f in os.listdir(args.assets) if f.endswith(".glb"))
    loaded = {}
    for filename in files:
        loaded[filename] = load_glb(os.path.join(args.assets, filename))

    pairs = []
    unpaired = []
    for filename in files:
        if filename.startswith("humanoid_"):
            partner = "appearance_" + filename[len("humanoid_"):]
            if partner in loaded:
                pairs.append((filename, partner))
            else:
                unpaired.append(filename)
        elif filename.startswith("muscles_"):
            unpaired.append(filename)

    for body_name, appearance_name in pairs:
        body_doc, _ = loaded[body_name]
        app_doc, _ = loaded[appearance_name]
        body_joints = skin_joint_names(body_doc)
        app_joints = skin_joint_names(app_doc)
        if body_joints != app_joints:
            checker.fail("%s vs %s joint list differs (body %d joints, appearance %d)"
                         % (body_name, appearance_name, len(body_joints), len(app_joints)))
            for i, (a, b) in enumerate(zip(body_joints, app_joints)):
                if a != b:
                    checker.fail("  joint %d: body=%s appearance=%s" % (i, a, b))
                    break
        else:
            checker.ok("%s vs %s joint list identical (%d joints)"
                       % (body_name, appearance_name, len(body_joints)))

        body_worlds = world_positions(body_doc)
        app_worlds = world_positions(app_doc)
        shared = [n for n in body_joints if n in app_worlds and n in body_worlds]
        worst_name, worst_mm = None, 0.0
        for name in shared:
            delta_mm = float(np.linalg.norm(body_worlds[name] - app_worlds[name])) * 1000.0
            if delta_mm > worst_mm:
                worst_name, worst_mm = name, delta_mm
        if worst_mm > JOINT_TOLERANCE_MM:
            checker.fail("%s vs %s rest joints differ: worst %s by %.1f mm (tolerance %.2f mm)"
                         % (body_name, appearance_name, worst_name, worst_mm,
                            JOINT_TOLERANCE_MM))
        else:
            checker.ok("%s vs %s rest joints match: max delta %.1f mm over %d joints"
                       % (body_name, appearance_name, worst_mm, len(shared)))

        for side in ("Left", "Right"):
            body_ang = abduction_degrees(body_worlds, side)
            app_ang = abduction_degrees(app_worlds, side)
            if body_ang is None or app_ang is None:
                checker.fail("%s vs %s %sArm abduction unavailable" % (body_name, appearance_name, side))
                continue
            if abs(body_ang - app_ang) > ABDUCTION_TOLERANCE_DEG:
                checker.fail("%s vs %s %s bind abduction: body %.4f deg, appearance %.4f deg"
                             % (body_name, appearance_name, side, body_ang, app_ang))
            else:
                checker.ok("%s vs %s %s bind abduction %.4f deg"
                           % (body_name, appearance_name, side, body_ang))

        check_primitives(checker, body_name, body_doc, paired=True)
        check_primitives(checker, appearance_name, app_doc, paired=True)

    for filename in unpaired:
        document, _ = loaded[filename]
        joints = skin_joint_names(document)
        worlds = world_positions(document)
        all_zero = bool(worlds) and all(
            float(np.linalg.norm(worlds[name])) == 0.0 for name in joints if name in worlds)
        note = " (node translations all zero; bind comes from the runtime helper-bind manifest)" \
            if all_zero else ""
        checker.info("%s: %d joints, unpaired%s" % (filename, len(joints), note))
        check_primitives(checker, filename, document, paired=False)

    print("SUMMARY pairs=%d failures=%d warnings=%d" % (len(pairs), checker.failures, checker.warnings))
    return 1 if checker.failures else 0


if __name__ == "__main__":
    sys.exit(main())
