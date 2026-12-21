#!/usr/bin/env python3
"""Procedural ribbed-knit PBR atlas for the athlete compression set.

The garment is re-UV'd into one cylindrical atlas (angular u around the body, v by height from the
piece's mapping), so the vertical wales stay vertical on every panel. This module owns both the
mapping constants (shared with generate_appearance.py) and the painter that turns a 1024x1024 grid
into albedo, tangent-space normal and ORM (AO in red, roughness in green, metallic in blue).
"""

import struct
import zlib

import numpy as np

TEX_SIZE = 1024

# Atlas bands. The bandeau sits at the top of the image, the shorts below it with a gap between.
BANDEAU_Y_TOP, BANDEAU_Y_BOTTOM = 1.355, 1.150
BANDEAU_V_TOP, BANDEAU_V_BOTTOM = 0.015, 0.355
SHORTS_Y_TOP, SHORTS_Y_BOTTOM = 1.075, 0.825
SHORTS_V_TOP, SHORTS_V_BOTTOM = 0.420, 0.985

# One torso turn of fabric in millimetres; drives rib spacing and texel density.
TORSO_CIRCUMFERENCE_MM = 900.0
WALES = 88


def v_of_y(piece, y):
    """Atlas v for a physical height on one piece (glTF: v=0 is the top row of the image)."""
    if piece == "bra":
        span = BANDEAU_Y_TOP - BANDEAU_Y_BOTTOM
        t = (BANDEAU_Y_TOP - y) / span
        return BANDEAU_V_TOP + t * (BANDEAU_V_BOTTOM - BANDEAU_V_TOP)
    span = SHORTS_Y_TOP - SHORTS_Y_BOTTOM
    t = (SHORTS_Y_TOP - y) / span
    return SHORTS_V_TOP + t * (SHORTS_V_BOTTOM - SHORTS_V_TOP)


def atlas_uv(piece, positions):
    """Cylindrical garment UVs: u wraps the body (front at 0.5, seam at the back), v runs by height."""
    x = positions[:, 0]
    z = positions[:, 2]
    angle = np.arctan2(x, z)
    u = 0.5 + angle / (2.0 * np.pi)
    v = v_of_y(piece, positions[:, 1])
    v = np.clip(v, 0.002, 0.998)
    return u.astype(np.float64), v.astype(np.float64)


def png_bytes(image):
    """An 8-bit RGB PNG with Paeth row filtering."""
    data = np.ascontiguousarray(image, dtype=np.uint8)
    height, width = data.shape[0], data.shape[1]
    bpp = 3
    rows = data.reshape(height, width * bpp).astype(np.int16)
    previous = np.zeros(width * bpp, np.int16)
    out = bytearray()
    for y in range(height):
        row = rows[y]
        left = np.concatenate(([0] * bpp, row[:-bpp]))
        up = previous
        upleft = np.concatenate(([0] * bpp, up[:-bpp]))
        p = left + up - upleft
        pa, pb, pc = np.abs(p - left), np.abs(p - up), np.abs(p - upleft)
        predictor = np.where((pa <= pb) & (pa <= pc), left, np.where(pb <= pc, up, upleft))
        out.append(4)
        out.extend(((row - predictor) & 0xFF).astype(np.uint8).tobytes())
        previous = row

    def chunk(kind, payload):
        body = kind + payload
        return struct.pack(">I", len(payload)) + body + struct.pack(">I", zlib.crc32(body) & 0xFFFFFFFF)

    header = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) +
            chunk(b"IDAT", zlib.compress(bytes(out), 9)) + chunk(b"IEND", b""))


def _lin_to_srgb(c):
    c = np.asarray(c, dtype=np.float64)
    return np.where(c <= 0.0031308, 12.92 * c, 1.055 * np.power(c, 1.0 / 2.4) - 0.055)


def knit_maps(size=TEX_SIZE, bands=()):
    """Paint the atlas: bands is a list of (v0, v1, kind) hem/stitch overlays in atlas space."""
    u = (np.arange(size) + 0.5) / size
    v = (np.arange(size) + 0.5) / size
    U, V = np.meshgrid(u, v)  # row-major: row = v (top of image is v=0), column = u

    in_bandeau = (V >= BANDEAU_V_TOP - 0.01) & (V <= BANDEAU_V_BOTTOM + 0.01)
    in_shorts = (V >= SHORTS_V_TOP - 0.01) & (V <= SHORTS_V_BOTTOM + 0.01)
    garment = in_bandeau | in_shorts

    # Physical vertical texel size differs between the two pieces.
    y_bandeau = BANDEAU_Y_TOP - (V - BANDEAU_V_TOP) / (BANDEAU_V_BOTTOM - BANDEAU_V_TOP) * (BANDEAU_Y_TOP - BANDEAU_Y_BOTTOM)
    y_shorts = SHORTS_Y_TOP - (V - SHORTS_V_TOP) / (SHORTS_V_BOTTOM - SHORTS_V_TOP) * (SHORTS_Y_TOP - SHORTS_Y_BOTTOM)
    dv_mm = np.where(in_bandeau,
                     (BANDEAU_Y_TOP - BANDEAU_Y_BOTTOM) / ((BANDEAU_V_BOTTOM - BANDEAU_V_TOP) * size) * 1000.0,
                     (SHORTS_Y_TOP - SHORTS_Y_BOTTOM) / ((SHORTS_V_BOTTOM - SHORTS_V_TOP) * size) * 1000.0)
    du_mm = TORSO_CIRCUMFERENCE_MM / size

    # Vertical rib wales: rounded ridges periodic in u (integer count, so the seam wraps cleanly).
    phase = 2.0 * np.pi * WALES * U
    wale = 0.5 + 0.5 * np.cos(phase)
    wale_h = 0.55 * np.power(wale, 1.35)

    # Yarn noise: integer u frequencies keep it periodic across the back seam.
    rng = np.random.default_rng(7)
    yarn = np.zeros((size, size), dtype=np.float64)
    for _ in range(10):
        ku = float(rng.integers(11, 95))
        kv = float(rng.integers(140, 420))
        pu = rng.uniform(0, 2.0 * np.pi)
        pv = rng.uniform(0, 2.0 * np.pi)
        yarn += np.sin(2.0 * np.pi * (ku * U + pu)) * np.sin(2.0 * np.pi * (kv * V + pv))
    yarn /= 10.0

    height = wale_h + 0.08 * yarn

    # Flatlock seams: twin raised stitch lines down the sides and the back, seam ridges in the normal.
    seam_mm = np.zeros((size, size), dtype=np.float64)
    arc_mm = U * TORSO_CIRCUMFERENCE_MM
    for frac in (0.0, 0.25, 0.75):
        centre = frac * TORSO_CIRCUMFERENCE_MM
        d = np.abs(arc_mm - centre)
        d = np.minimum(d, TORSO_CIRCUMFERENCE_MM - d)
        for off in (-1.1, 1.1):
            seam_mm += 0.40 * np.exp(-(((d - off) / 0.85) ** 2))
    height += seam_mm

    # Hem overlays: 2-3 cm darker elastic bands and stitched line pairs painted in atlas space.
    elastic = np.zeros((size, size), dtype=np.float64)
    stitch = np.zeros((size, size), dtype=np.float64)
    ring_seam = np.zeros((size, size), dtype=np.float64)
    for v0, v1, kind in bands:
        if kind == "elastic":
            lo, hi = min(v0, v1), max(v0, v1)
            band = (V >= lo) & (V <= hi)
            # Narrower elastic ribs inside the darker band.
            erib = 0.5 + 0.5 * np.cos(2.0 * np.pi * 150.0 * U)
            elastic = np.maximum(elastic, np.where(band, 1.0, 0.0))
            height += np.where(band, 0.32 + 0.18 * erib, 0.0)
            # Elastic band edges are a stitched seam: a raised lip on both borders.
            for edge in (lo, hi):
                ring_seam += 0.50 * np.exp(-(((V - edge) / (0.8 / size * 3.0)) ** 2)) * in_bandeau_or_shorts(V)
        elif kind == "stitch":
            line = np.abs(V - v0) < (0.7 / size * 3.0)
            dashes = (np.mod(U * 110.0, 1.0) < 0.58)
            mark = line & dashes
            stitch = np.maximum(stitch, np.where(mark, 1.0, 0.0))
            height += np.where(mark, 0.35, 0.0)
    height += ring_seam
    height = np.where(garment, height, 0.0)

    # Tangent-space normal from the height field.
    dh_du = np.gradient(height, axis=1) / du_mm
    dh_dv = np.gradient(height, axis=0) / dv_mm
    nx = -dh_du
    ny = -dh_dv
    nz = np.ones_like(nx)
    norm = np.sqrt(nx * nx + ny * ny + nz * nz)
    normal = np.stack([nx / norm, ny / norm, nz / norm], axis=-1)
    normal_img = np.clip((normal * 0.5 + 0.5) * 255.0 + 0.5, 0, 255).astype(np.uint8)
    normal_img = np.where(garment[..., None], normal_img, np.array([128, 128, 255], dtype=np.uint8))

    # Base albedo: charcoal-blue fabric (the old flat colour), rib shaded, elastic darker.
    base_lin = np.array([0.130, 0.140, 0.160])
    base_srgb = _lin_to_srgb(base_lin) * 255.0
    elastic_srgb = base_srgb * 0.68
    thread_srgb = np.array([150.0, 152.0, 158.0])

    wale_norm = wale  # 0 valley .. 1 ridge
    shade = 0.82 + 0.22 * wale_norm + 0.06 * yarn
    albedo = np.zeros((size, size, 3), dtype=np.float64)
    albedo[..., :] = base_srgb
    albedo *= shade[..., None]
    elastic_rgb = elastic_srgb[None, None, :] * (0.88 + 0.18 * (0.5 + 0.5 * np.cos(2.0 * np.pi * 150.0 * U)))[..., None]
    albedo = albedo * (1.0 - elastic[..., None]) + elastic_rgb * elastic[..., None]
    albedo = albedo * (1.0 - stitch[..., None]) + thread_srgb[None, None, :] * stitch[..., None]
    # Seam ridges catch a touch of shadow in the groove next to the ridge.
    albedo *= (1.0 - 0.10 * np.clip(seam_mm - 0.05, 0.0, 1.0))[..., None]
    albedo_img = np.clip(albedo, 0, 255).astype(np.uint8)
    filler = np.tile(base_srgb[None, None, :], (size, size, 1)).astype(np.uint8)
    albedo_img = np.where(garment[..., None], albedo_img, filler)

    # ORM: R = AO (wale valleys, seams), G = roughness, B = metallic.
    ao = 0.68 + 0.32 * wale_norm - 0.10 * np.clip(seam_mm - 0.1, 0.0, 1.0)
    ao = ao + 0.10 * elastic
    ao = np.clip(ao, 0.0, 1.0)
    fabric_rough = 0.85 + 0.03 * yarn
    rough = fabric_rough * (1.0 - elastic) + 0.65 * elastic
    rough = rough * (1.0 - stitch) + 0.72 * stitch
    rough = np.clip(rough, 0.0, 1.0)
    orm = np.stack([ao, rough, np.zeros_like(ao)], axis=-1)
    orm_img = np.clip(orm * 255.0 + 0.5, 0, 255).astype(np.uint8)
    orm_img = np.where(garment[..., None], orm_img, np.array([220, 217, 0], dtype=np.uint8))

    return albedo_img, normal_img, orm_img


def in_bandeau_or_shorts(V):
    return ((V >= BANDEAU_V_TOP - 0.01) & (V <= BANDEAU_V_BOTTOM + 0.01)) | \
           ((V >= SHORTS_V_TOP - 0.01) & (V <= SHORTS_V_BOTTOM + 0.01))


def hem_bands(positions, uv):
    """Atlas-space hem elastic bands and stitch lines measured off the fitted garment's heights."""
    v = uv[:, 1]
    y = positions[:, 1]
    bandeau = v < 0.40
    shorts = ~bandeau
    bands = []
    if bandeau.any():
        top = float(y[bandeau].max())
        bottom = float(y[bandeau].min())
        bands.append((v_of_y("bra", bottom + 0.028), v_of_y("bra", bottom), "elastic"))
        bands.append((v_of_y("bra", bottom + 0.034), v_of_y("bra", bottom + 0.034), "stitch"))
        bands.append((v_of_y("bra", bottom + 0.041), v_of_y("bra", bottom + 0.041), "stitch"))
        bands.append((v_of_y("bra", top - 0.004), v_of_y("bra", top - 0.004), "stitch"))
    if shorts.any():
        top = float(y[shorts].max())
        bottom = float(y[shorts].min())
        bands.append((v_of_y("shorts", top - 0.028), v_of_y("shorts", top), "elastic"))
        bands.append((v_of_y("shorts", top - 0.034), v_of_y("shorts", top - 0.034), "stitch"))
        bands.append((v_of_y("shorts", bottom), v_of_y("shorts", bottom + 0.026), "elastic"))
        bands.append((v_of_y("shorts", bottom + 0.032), v_of_y("shorts", bottom + 0.032), "stitch"))
        bands.append((v_of_y("shorts", bottom + 0.039), v_of_y("shorts", bottom + 0.039), "stitch"))
    return bands
