#!/usr/bin/env python3
"""Check the two appearance GLBs against their body GLBs, without loading the runtime.

Assertions:
  * 100% of iris/pupil triangles (mean UV v < 0.158) sit on the textured `Eye` primitive;
  * the `Cornea` primitive, when present, is a BLEND shell with a low alpha;
  * `LeftArm`, `Neck` and `Head` rest pivots agree with the body within 0.1 mm.

Run from the repository root after exporting both appearances.
"""
import json
import struct
import sys

TOLERANCE_M = 0.0001
IRIS_V = 0.158


def load(path):
    data = open(path, "rb").read()
    json_len, = struct.unpack("<I", data[12:16])
    doc = json.loads(data[20:20 + json_len])
    off = 20 + json_len
    bin_len, _bin_type = struct.unpack("<II", data[off:off + 8])
    binary = data[off + 8:off + 8 + bin_len]
    return doc, binary


def accessor(doc, binary, index, dtype="<f4", comps=1):
    acc = doc["accessors"][index]
    view = doc["bufferViews"][acc["bufferView"]]
    start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
    return list(struct.unpack_from("<" + "f" * (acc["count"] * comps), binary, start)) \
        if dtype == "<f4" else None


def floats(doc, binary, index, comps):
    acc = doc["accessors"][index]
    view = doc["bufferViews"][acc["bufferView"]]
    start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
    values = struct.unpack_from("<" + "f" * (acc["count"] * comps), binary, start)
    return values


def indices(doc, binary, index):
    acc = doc["accessors"][index]
    view = doc["bufferViews"][acc["bufferView"]]
    start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
    kind = {5123: "H", 5125: "I"}[acc["componentType"]]
    return struct.unpack_from("<" + kind * acc["count"], binary, start)


def pivots(doc):
    pos = {}
    names = [n.get("name") for n in doc["nodes"]]

    def walk(i, base):
        node = doc["nodes"][i]
        t = node.get("translation", [0.0, 0.0, 0.0])
        here = (base[0] + t[0], base[1] + t[1], base[2] + t[2])
        if names[i]:
            pos[names[i]] = here
        for child in node.get("children", []):
            walk(child, here)

    roots = [i for i, n in enumerate(doc["nodes"]) if n.get("name") in ("Armature", "RootNode")]
    if not roots:
        roots = [i for i, n in enumerate(doc["nodes"]) if not any(i in m.get("children", []) for m in doc["nodes"])]
    for root in roots:
        walk(root, (0.0, 0.0, 0.0))
    return pos


def main():
    pairs = [("male", "app/src/main/assets/characters/appearance_athletic.glb",
              "app/src/main/assets/characters/humanoid_athletic.glb"),
             ("female", "app/src/main/assets/characters/appearance_female_athletic.glb",
              "app/src/main/assets/characters/humanoid_female_athletic.glb")]
    failures = []
    for gender, appearance_path, body_path in pairs:
        adoc, abin = load(appearance_path)
        bdoc, _bbin = load(body_path)
        materials = [m.get("name") for m in adoc["materials"]]
        iris_by_material = {name: 0 for name in materials}
        triangles_by_material = {name: 0 for name in materials}
        for mesh in adoc["meshes"]:
            if mesh.get("name") != "Eyes":
                continue
            for prim in mesh["primitives"]:
                material = materials[prim["material"]]
                verts = accessor(adoc, abin, prim["attributes"]["POSITION"], comps=3)
                uvs = floats(adoc, abin, prim["attributes"]["TEXCOORD_0"], 2)
                tri = indices(adoc, abin, prim["indices"])
                iris = 0
                for t in range(0, len(tri), 3):
                    v = (uvs[tri[t] * 2 + 1] + uvs[tri[t + 1] * 2 + 1] + uvs[tri[t + 2] * 2 + 1]) / 3.0
                    if v < IRIS_V:
                        iris += 1
                iris_by_material[material] += iris
                triangles_by_material[material] += len(tri) // 3

        total_iris = sum(iris_by_material.values())
        off_iris = sum(v for k, v in iris_by_material.items() if k != "Eye")
        if total_iris == 0:
            failures.append(f"{gender}: no iris triangles found")
        if off_iris:
            failures.append(f"{gender}: {off_iris} iris triangles off the Eye primitive: {iris_by_material}")
        eye = next(m for m in adoc["materials"] if m.get("name") == "Eye")
        if "baseColorTexture" not in eye["pbrMetallicRoughness"]:
            failures.append(f"{gender}: Eye material has no baseColorTexture")
        cornea = next((m for m in adoc["materials"] if m.get("name") == "Cornea"), None)
        if cornea is not None:
            if cornea.get("alphaMode") != "BLEND":
                failures.append(f"{gender}: Cornea alphaMode is {cornea.get('alphaMode')!r}, not BLEND")
            alpha = cornea["pbrMetallicRoughness"].get("baseColorFactor", [1, 1, 1, 1])[3]
            if alpha > 0.5:
                failures.append(f"{gender}: Cornea alpha {alpha} is not a clear shell")

        apiv = pivots(adoc)
        bpiv = pivots(bdoc)
        for joint in ("LeftArm", "Neck", "Head"):
            delta = max(abs(a - b) for a, b in zip(apiv[joint], bpiv[joint]))
            if delta > TOLERANCE_M:
                failures.append(f"{gender}: {joint} pivot differs by {delta * 1000:.3f} mm")
        print(f"{gender}: iris {total_iris} on Eye {iris_by_material.get('Eye')}, "
              f"primitives {triangles_by_material}, "
              + ", ".join(f"{j} {max(abs(a - b) for a, b in zip(apiv[j], bpiv[j])) * 1000:.3f} mm"
                          for j in ("LeftArm", "Neck", "Head")))

    if failures:
        print("FAIL")
        for line in failures:
            print(" -", line)
        return 1
    print("PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
