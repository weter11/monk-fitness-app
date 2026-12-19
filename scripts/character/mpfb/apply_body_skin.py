#!/usr/bin/env python3
"""Embed MakeHuman 2K PBR skin maps into a shipped body GLB.

The MakeHuman system skin ships a single 2048x2048 albedo; the tangent-space normal map
and roughness map are derived from its luminance so the body picks up real dermal detail
instead of a flat colour.  Albedo is normalised in linear light to a warm neutral skin
mean so the runtime skin-tone presets multiply it without going chalk-white or muddy.
"""
import argparse
import json
import struct
import zlib

import numpy as np

SKIN_SOURCES = {
    "male": "/root/.config/blender/4.3/extensions/.user/user_default/mpfb/data/skins/"
            "young_caucasian_male/young_lightskinned_male_diffuse.png",
    "female": "/root/.config/blender/4.3/extensions/.user/user_default/mpfb/data/skins/"
              "young_caucasian_female/young_lightskinned_female_diffuse.png",
}
# mean sRGB of the normalised albedo (0.62, 0.42, 0.32 linear) is what the runtime divides
# a skin-tone preset by to get the baseColorFactor multiplier.
REFERENCE_LINEAR_MEAN = np.array([0.62, 0.42, 0.32], dtype=np.float64)
# Olive (the default UI tone) expressed as a multiplier over the normalised albedo: linear
# input ~(0.45, 0.21, 0.11), the same warm band the monk PBR skin renders in on the terrace.
BASE_COLOR_FACTOR = [0.72, 0.49, 0.33, 1.0]
SHA256_MARKER = None


def read_png_rgb(path):
    data = open(path, "rb").read()
    assert data[:8] == b"\x89PNG\r\n\x1a\n", path
    pos = 8
    chunks = []
    width = height = bit = ctype = None
    idat = bytearray()
    while pos < len(data):
        length = struct.unpack_from(">I", data, pos)[0]
        kind = data[pos + 4:pos + 8]
        payload = data[pos + 8:pos + 8 + length]
        if kind == b"IHDR":
            width, height, bit, ctype, _, _, interlace = struct.unpack(">IIBBBBB", payload)
            assert bit == 8 and interlace == 0, (bit, interlace)
        elif kind == b"IDAT":
            idat.extend(payload)
        elif kind == b"IEND":
            break
        pos += 12 + length
    channels = {0: 1, 2: 3, 4: 2, 6: 4}[ctype]
    raw = zlib.decompress(bytes(idat))
    stride = width * channels
    out = np.zeros((height, stride), dtype=np.uint8)
    prev = np.zeros(stride, dtype=np.int32)
    off = 0
    for y in range(height):
        ftype = raw[off]
        off += 1
        line = np.frombuffer(raw, dtype=np.uint8, count=stride, offset=off).astype(np.int32)
        off += stride
        if ftype == 0:
            cur = line
        elif ftype == 1:
            cur = line.copy()
            for x in range(channels, stride):
                cur[x] = (cur[x] + cur[x - channels]) & 0xFF
        elif ftype == 2:
            cur = (line + prev) & 0xFF
        elif ftype == 3:
            cur = line.copy()
            for x in range(stride):
                left = cur[x - channels] if x >= channels else 0
                cur[x] = (cur[x] + ((left + prev[x]) >> 1)) & 0xFF
        elif ftype == 4:
            cur = line.copy()
            for x in range(stride):
                a = cur[x - channels] if x >= channels else 0
                b = prev[x]
                c = prev[x - channels] if x >= channels else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                cur[x] = (cur[x] + pr) & 0xFF
        else:
            raise ValueError(f"bad PNG filter {ftype}")
        out[y] = cur
        prev = cur
    img = out.reshape(height, width, channels)
    if channels == 1:
        img = np.repeat(img, 3, axis=2)
    elif channels == 2:
        img = np.repeat(img[:, :, :1], 3, axis=2)
    elif channels == 4:
        img = img[:, :, :3]
    return img.astype(np.float32) / 255.0


def write_png_rgb(path, img):
    """img: uint8 HxWx3"""
    img = np.ascontiguousarray(img, dtype=np.uint8)
    h, w, _ = img.shape
    raw = b"".join(b"\x00" + img[y].tobytes() for y in range(h))

    def chunk(kind, payload):
        crc = zlib.crc32(kind + payload) & 0xFFFFFFFF
        return struct.pack(">I", len(payload)) + kind + payload + struct.pack(">I", crc)

    out = b"\x89PNG\r\n\x1a\n"
    out += chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
    out += chunk(b"IDAT", zlib.compress(raw, 9))
    out += chunk(b"IEND", b"")
    open(path, "wb").write(out)


def srgb_to_linear(c):
    return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)


def linear_to_srgb(c):
    c = np.clip(c, 0.0, 1.0)
    return np.where(c <= 0.0031308, c * 12.92, 1.055 * (c ** (1 / 2.4)) - 0.055)


def box_blur(gray, radius):
    k = 2 * radius + 1
    out = gray.astype(np.float64)
    for axis in (0, 1):
        pad = [(radius, radius) if a == axis else (0, 0) for a in range(2)]
        p = np.pad(out, pad, mode="edge")
        cs = np.cumsum(p, axis=axis)
        if axis == 0:
            cs = np.vstack([np.zeros((1, cs.shape[1])), cs])
            out = (cs[k:] - cs[:-k]) / k
        else:
            cs = np.hstack([np.zeros((cs.shape[0], 1)), cs])
            out = (cs[:, k:] - cs[:, :-k]) / k
    return out


def downsample2(img):
    h, w = img.shape[:2]
    return img.reshape(h // 2, 2, w // 2, 2, *img.shape[2:]).mean(axis=(1, 3))


def build_maps(source_path, work_dir, npz_path=None):
    if npz_path:
        from bake_skin_texture import bake_from_npz
        baked, bake_stats = bake_from_npz(npz_path, read_png_rgb(source_path))
        albedo_srgb = baked.astype(np.float32) / 255.0
        print("BAKE " + json.dumps(bake_stats))
    else:
        albedo_srgb = read_png_rgb(source_path)
    assert albedo_srgb.shape[:2] == (2048, 2048), albedo_srgb.shape
    linear = srgb_to_linear(albedo_srgb)
    # skin pixels only: ignore near-black/bright outliers (eyes, teeth, shadows)
    lum = linear.mean(axis=2)
    mask = (lum > 0.08) & (lum < 0.92)
    mean = linear[mask].mean(axis=0)
    linear *= (REFERENCE_LINEAR_MEAN / mean)[None, None, :]
    albedo = (linear_to_srgb(linear) * 255.0 + 0.5).astype(np.uint8)
    write_png_rgb(f"{work_dir}/albedo.png", albedo)

    # tangent-space normal from the luminance micro-relief
    gray = albedo.astype(np.float64).mean(axis=2) / 255.0
    g1024 = downsample2(gray)
    lum1024 = downsample2(downsample2(gray))  # 512 for roughness
    detail = g1024 - box_blur(g1024, 4)
    gy, gx = np.gradient(detail * 18.0)
    nz = np.ones_like(gx)
    ln = np.sqrt(gx * gx + gy * gy + nz * nz)
    normal = np.stack([-gx / ln, gy / ln, nz / ln], axis=-1)
    normal_u8 = np.clip((normal * 0.5 + 0.5) * 255.0 + 0.5, 0, 255).astype(np.uint8)
    write_png_rgb(f"{work_dir}/normal.png", normal_u8)

    # roughness calibrated around matte-natural skin 0.48-0.65 (linear map, grey RGB)
    vary = lum1024 - box_blur(lum1024, 12)
    rough = np.clip(0.56 + (vary * 1.6) + (box_blur(lum1024, 6) - 0.55) * 0.12, 0.48, 0.65)
    rough_u8 = np.repeat((rough * 255.0 + 0.5).astype(np.uint8)[:, :, None], 3, axis=2)
    write_png_rgb(f"{work_dir}/roughness.png", rough_u8)
    return {
        "albedo_mean_linear": [round(float(v), 3) for v in REFERENCE_LINEAR_MEAN],
        "reference_mean_linear": [round(float(v), 3) for v in linear.mean(axis=(0, 1))],
        "normal_mean_tilt_deg": round(float(np.degrees(np.arccos(normal[..., 2].mean()))), 2),
        "roughness_min": round(float(rough.min()), 3),
        "roughness_max": round(float(rough.max()), 3),
        "roughness_mean": round(float(rough.mean()), 3),
    }


DTYPE = {5126: np.float32, 5123: np.uint16, 5125: np.uint32, 5121: np.uint8}
WIDTH = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}


def read_glb(path):
    raw = open(path, "rb").read()
    assert struct.unpack_from("<I", raw, 0)[0] == 0x46546C67
    total = struct.unpack_from("<I", raw, 8)[0]
    off = 12
    doc, blob = None, bytearray()
    while off < total:
        length, kind = struct.unpack_from("<II", raw, off)
        payload = raw[off + 8:off + 8 + length]
        if kind == 0x4E4F534A:
            doc = json.loads(payload)
        elif kind == 0x004E4942:
            blob = bytearray(payload)
        off += 8 + length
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


def read_accessor(doc, blob, index):
    acc = doc["accessors"][index]
    view = doc["bufferViews"][acc["bufferView"]]
    dtype = DTYPE[acc["componentType"]]
    width = WIDTH[acc["type"]]
    start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
    return np.frombuffer(blob, dtype=dtype, count=acc["count"] * width, offset=start).reshape(
        acc["count"], width).copy()


def append_bytes(doc, blob, payload):
    while len(blob) % 4:
        blob.append(0)
    offset = len(blob)
    blob.extend(payload)
    doc.setdefault("bufferViews", []).append(
        {"buffer": 0, "byteOffset": offset, "byteLength": len(payload)})
    return len(doc["bufferViews"]) - 1


def append_accessor(doc, blob, arr, comp_type, type_):
    arr = np.ascontiguousarray(arr, dtype=DTYPE[comp_type]).reshape(-1, WIDTH[type_])
    view = append_bytes(doc, blob, arr.tobytes())
    doc.setdefault("accessors", []).append({
        "bufferView": view, "componentType": comp_type, "count": int(len(arr)), "type": type_})
    return len(doc["accessors"]) - 1


def compute_tangents(pos, nrm, uv, idx):
    pos = pos.astype(np.float64)
    nrm = nrm.astype(np.float64)
    uv = uv.astype(np.float64)
    tan = np.zeros_like(pos)
    bitan = np.zeros_like(pos)
    p0, p1, p2 = pos[idx[:, 0]], pos[idx[:, 1]], pos[idx[:, 2]]
    u0, u1, u2 = uv[idx[:, 0]], uv[idx[:, 1]], uv[idx[:, 2]]
    e1, e2 = p1 - p0, p2 - p0
    d1, d2 = u1 - u0, u2 - u0
    det = d1[:, 0] * d2[:, 1] - d2[:, 0] * d1[:, 1]
    safe = np.where(np.abs(det) < 1e-12, 1.0, det)
    r = 1.0 / safe
    t = (e1 * d2[:, 1:2] - e2 * d1[:, 1:2]) * r[:, None]
    b = (e2 * d1[:, 0:1] - e1 * d2[:, 0:1]) * r[:, None]
    for k in range(3):
        np.add.at(tan, idx[:, k], t)
        np.add.at(bitan, idx[:, k], b)
    tan = tan - nrm * (tan * nrm).sum(1, keepdims=True)
    ln = np.linalg.norm(tan, axis=1, keepdims=True)
    fallback = np.cross(nrm, np.array([0.0, 1.0, 0.0]))
    fb_len = np.linalg.norm(fallback, axis=1, keepdims=True)
    fallback = np.where(fb_len < 1e-6, np.cross(nrm, np.array([1.0, 0.0, 0.0])), fallback)
    fallback /= np.maximum(np.linalg.norm(fallback, axis=1, keepdims=True), 1e-12)
    tan = np.where(ln < 1e-8, fallback, tan / np.maximum(ln, 1e-12))
    w = np.where((np.cross(nrm, tan) * bitan).sum(1) < 0.0, -1.0, 1.0)
    return np.concatenate([tan, w[:, None]], axis=1).astype(np.float32)


def run(glb_in, glb_out, gender, work_dir, source=None, npz_path=None):
    import os
    import sys
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from reproject_rig import compact_glb
    source = source or SKIN_SOURCES[gender]
    os.makedirs(work_dir, exist_ok=True)
    stats = build_maps(source, work_dir, npz_path)
    doc, blob = read_glb(glb_in)
    prim = doc["meshes"][0]["primitives"][0]
    attrs = prim["attributes"]
    pos = read_accessor(doc, blob, attrs["POSITION"])
    nrm = read_accessor(doc, blob, attrs["NORMAL"])
    uv = read_accessor(doc, blob, attrs["TEXCOORD_0"])
    idx = read_accessor(doc, blob, prim["indices"]).reshape(-1, 3).astype(np.int64)
    if "TANGENT" not in attrs:
        tangents = compute_tangents(pos, nrm, uv, idx)
        attrs["TANGENT"] = append_accessor(doc, blob, tangents, 5126, "VEC4")

    images = doc.setdefault("images", [])
    textures = doc.setdefault("textures", [])
    samplers = doc.setdefault("samplers", [])
    if not samplers:
        samplers.append({"magFilter": 9729, "minFilter": 9987, "wrapS": 10497, "wrapT": 10497})
    base_tex = len(textures)
    for key, name in (("albedo", "skin_albedo_2k.png"), ("normal", "skin_normal_1k.png"),
                      ("roughness", "skin_roughness_512.png")):
        payload = open(f"{work_dir}/{key}.png", "rb").read()
        view = append_bytes(doc, blob, payload)
        images.append({"bufferView": view, "mimeType": "image/png", "name": name})
        textures.append({"source": len(images) - 1, "sampler": 0})
    material = next(m for m in doc["materials"] if m.get("name") == "Skin")
    pbr = material.setdefault("pbrMetallicRoughness", {})
    pbr["baseColorTexture"] = {"index": base_tex}
    pbr["metallicRoughnessTexture"] = {"index": base_tex + 2}
    pbr["baseColorFactor"] = list(BASE_COLOR_FACTOR)
    pbr["metallicFactor"] = 0.0
    pbr["roughnessFactor"] = 1.0
    material["normalTexture"] = {"index": base_tex + 1}
    doc, blob = compact_glb(doc, blob)
    write_glb(glb_out, doc, blob)
    stats["source"] = source
    stats["images_bytes"] = [len(open(f"{work_dir}/{k}.png", "rb").read())
                             for k in ("albedo", "normal", "roughness")]
    return stats


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--glb", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--gender", choices=["male", "female"], required=True)
    ap.add_argument("--work-dir", default="/tmp/pr2a/skin_work")
    ap.add_argument("--source", default=None)
    ap.add_argument("--npz", default=None, help="generator npz with mh_uv to bake the MakeHuman chart")
    a = ap.parse_args()
    print(json.dumps(run(a.glb, a.out, a.gender, a.work_dir, a.source, a.npz), indent=1))
