#!/usr/bin/env python3
"""Generate the terrace's seamless PBR texture sets (albedo / roughness / normal).

Deterministic and offline: the app ships the PNGs under assets/environments/. Tiles and plaster are
periodic by construction (integer-frequency waves and a tile grid that divides the image), so the
maps tile without a seam in either axis.
"""
import struct
import zlib
from pathlib import Path

import numpy as np

SIZE = 1024
OUT = Path(__file__).resolve().parents[2] / "app/src/main/assets/environments"


def write_png(path, rgba):
    """Write an HxWx4 uint8 array as an RGBA PNG using only the standard library."""
    h, w, _ = rgba.shape
    raw = b"".join(b"\x00" + rgba[y].tobytes() for y in range(h))

    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    path.write_bytes(
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0))
        + chunk(b"IDAT", zlib.compress(raw, 9))
        + chunk(b"IEND", b"")
    )


def srgb(linear):
    c = np.clip(linear, 0.0, 1.0)
    return np.where(c <= 0.0031308, c * 12.92, 1.055 * np.power(c, 1 / 2.4) - 0.055)


def periodic_noise(ys, xs, terms):
    """Integer-frequency waves: always periodic over the full image."""
    out = np.zeros((ys.size, xs.size), dtype=np.float64)
    total = 0.0
    for fx, fy, amp, phase in terms:
        out += amp * np.sin(2 * np.pi * (fx * xs[None, :] + fy * ys[:, None]) + phase)
        total += abs(amp)
    return out / total


def normal_from_height(height, strength):
    dx = (np.roll(height, -1, axis=1) - np.roll(height, 1, axis=1)) * strength
    dy = (np.roll(height, -1, axis=0) - np.roll(height, 1, axis=0)) * strength
    nz = np.ones_like(height)
    length = np.sqrt(dx * dx + dy * dy + nz * nz)
    nx = -dx / length
    ny = -dy / length
    nz = nz / length
    return np.stack([nx * 0.5 + 0.5, ny * 0.5 + 0.5, nz * 0.5 + 0.5], axis=-1)


def split_metallic_roughness(roughness):
    out = np.zeros((SIZE, SIZE, 4), dtype=np.uint8)
    out[..., 1] = np.clip(roughness * 255.0, 0, 255).astype(np.uint8)
    out[..., 3] = 255
    return out


def write_normal(path, height, strength):
    normal = normal_from_height(height, strength)
    rgba = np.zeros((SIZE, SIZE, 4), dtype=np.uint8)
    rgba[..., :3] = np.clip(normal * 255.0, 0, 255).astype(np.uint8)
    rgba[..., 3] = 255
    write_png(path, rgba)


def write_albedo(path, linear_rgb):
    rgba = np.zeros((SIZE, SIZE, 4), dtype=np.uint8)
    rgba[..., :3] = np.clip(srgb(linear_rgb) * 255.0, 0, 255).astype(np.uint8)
    rgba[..., 3] = 255
    write_png(path, rgba)


def tiles():
    """Four by four warm sandstone tiles with recessed mortar and bevelled edges."""
    ys = (np.arange(SIZE) + 0.5) / SIZE
    xs = (np.arange(SIZE) + 0.5) / SIZE
    grid = 4
    tile = SIZE // grid
    px = np.arange(SIZE)
    iy, ix = np.meshgrid(px // tile, px // tile, indexing="ij")
    ly = (px % tile)[:, None]
    lx = (px % tile)[None, :]
    edge = np.minimum(np.minimum(lx, tile - 1 - lx), np.minimum(ly, tile - 1 - ly))
    mortar = edge < 3
    bevel = np.clip((edge - 3) / 6.0, 0.0, 1.0)

    # Deterministic per-tile tone: a warm sandstone family, slight variation tile to tile so the
    # floor reads as laid stone rather than one flat colour.
    rng = np.random.default_rng(20261217)
    # Two laid-stone families alternating by tile: a cooler sandstone and a warmer terracotta.
    tile_mix = rng.uniform(0.0, 1.0, size=(grid, grid))
    mix = tile_mix[iy, ix]
    sandstone = np.array([0.62, 0.49, 0.34])
    terracotta = np.array([0.54, 0.32, 0.19])
    tile_colour = sandstone[None, None, :] * (1 - mix[..., None]) + terracotta[None, None, :] * mix[..., None]
    tile_tone = rng.uniform(0.88, 1.08, size=(grid, grid))[iy, ix]

    grain = periodic_noise(ys, xs, [(1, 0, 0.25, 0.4), (0, 2, 0.2, 1.3), (3, 1, 0.12, 2.2), (7, 9, 0.08, 0.1)])
    speck = rng.normal(0.0, 0.032, size=(SIZE, SIZE))
    mottle = grain * 0.05 + speck * (1.0 - 0.6 * bevel)
    shadow = 0.68 + 0.32 * bevel
    base = tile_colour * tile_tone[..., None] + mottle[..., None] * np.array([1.0, 0.9, 0.78]) * shadow[..., None]
    base *= shadow[..., None]
    mortar_colour = np.array([0.30, 0.27, 0.22]) + (grain * 0.03)[..., None]
    base[mortar] = mortar_colour[mortar]

    height = np.where(mortar, 0.0, 0.35 + 0.65 * bevel) + grain * 0.04
    roughness = np.where(mortar, 0.93, 0.58 + 0.10 * grain + 0.05 * (1.0 - bevel))
    roughness = np.clip(roughness + rng.normal(0.0, 0.02, size=(SIZE, SIZE)), 0.0, 1.0)

    OUT.mkdir(parents=True, exist_ok=True)
    write_albedo(OUT / "terrace_tile_albedo.png", base)
    write_png(OUT / "terrace_tile_roughness.png", split_metallic_roughness(roughness))
    write_normal(OUT / "terrace_tile_normal.png", height, 9.0)


def plaster():
    """Warm lime plaster blocks for the parapet: subtle joints, mottled surface, fine relief."""
    ys = (np.arange(SIZE) + 0.5) / SIZE
    xs = (np.arange(SIZE) + 0.5) / SIZE
    rng = np.random.default_rng(131719)
    px = np.arange(SIZE)
    iy, ix = np.meshgrid(px // (SIZE // 2), px // (SIZE // 4), indexing="ij")
    ly = (px % (SIZE // 4))[:, None]
    lx = (px % (SIZE // 2))[None, :]
    edge_y = np.minimum(ly, SIZE // 4 - 1 - ly)
    edge_x = np.minimum(lx, SIZE // 2 - 1 - lx)
    joint = (edge_y < 2) | (edge_x < 2)
    bevel = np.clip(np.minimum(edge_x, edge_y) / 4.0, 0.0, 1.0)

    block_tone = rng.uniform(0.94, 1.04, size=(2, 4))[iy, ix]
    grain = periodic_noise(ys, xs, [(1, 1, 0.3, 0.2), (3, 2, 0.2, 1.7), (7, 5, 0.14, 2.9)])
    fine = rng.normal(0.0, 0.020, size=(SIZE, SIZE))
    mottle = grain * 0.045 + fine
    height = periodic_noise(ys, xs, [(2, 1, 0.35, 0.6), (5, 3, 0.2, 2.1), (11, 7, 0.1, 1.1)])
    height = 0.55 + 0.18 * height + 0.12 * bevel

    base = np.stack(
        [
            0.78 * block_tone + mottle,
            0.66 * block_tone + mottle * 0.92,
            0.50 * block_tone + mottle * 0.78,
        ],
        axis=-1,
    )
    joint_colour = np.array([0.38, 0.34, 0.27]) + (grain * 0.03)[..., None]
    base[joint] = joint_colour[joint]
    height = np.where(joint, 0.30 + 0.05 * grain, height)
    roughness = np.clip(
        np.where(joint, 0.90, 0.78 + 0.08 * grain) + rng.normal(0.0, 0.02, size=(SIZE, SIZE)), 0.0, 1.0
    )

    write_albedo(OUT / "terrace_stone_albedo.png", base)
    write_png(OUT / "terrace_stone_roughness.png", split_metallic_roughness(roughness))
    write_normal(OUT / "terrace_stone_normal.png", height, 6.0)


def foliage():
    """Dense evergreen leaf clumps for the planter bushes (512 px, periodic, matte).

    The albedo is a mid-green leaf pattern that the mesh's per-vertex colour modulates from dark
    interior core to sunlit olive/sage tips. Roughness is stored as 0.86-1.0 and the bush material
    scales it by 0.90, landing the effective roughness in the 0.78-0.90 matte range.
    """
    n = 512
    ys = (np.arange(n) + 0.5) / n
    xs = (np.arange(n) + 0.5) / n
    rng = np.random.default_rng(884210)

    clumps = periodic_noise(
        ys, xs,
        [(3, 2, 0.34, 0.4), (5, 7, 0.27, 1.2), (9, 4, 0.20, 2.3), (13, 11, 0.12, 0.7), (17, 19, 0.07, 1.9)],
    )
    leaves = periodic_noise(
        ys, xs,
        [(23, 19, 0.30, 0.5), (31, 29, 0.25, 1.4), (41, 37, 0.20, 2.7), (53, 47, 0.15, 0.9), (67, 59, 0.10, 2.0)],
    )
    speck = rng.normal(0.0, 0.045, size=(n, n))
    t = np.clip(0.52 + 0.95 * clumps + 0.62 * leaves + speck, 0.0, 1.0)

    dark_gap = np.array([0.085, 0.135, 0.055])
    mid_leaf = np.array([0.255, 0.345, 0.145])
    sun_tip = np.array([0.470, 0.545, 0.245])
    low = t[..., None]
    albedo = dark_gap * (1.0 - low) ** 1.4 + mid_leaf * (1.0 - (1.0 - low) ** 1.4)
    tip = np.clip((t - 0.62) / 0.38, 0.0, 1.0)[..., None]
    albedo = albedo * (1.0 - 0.75 * tip) + sun_tip * (0.75 * tip)

    height = 0.50 + 0.34 * clumps + 0.26 * leaves + speck * 0.35
    rough = np.clip(0.86 + 0.14 * (0.5 + 0.5 * leaves) + rng.normal(0.0, 0.015, size=(n, n)), 0.86, 1.0)

    OUT.mkdir(parents=True, exist_ok=True)
    rgba = np.zeros((n, n, 4), dtype=np.uint8)
    rgba[..., :3] = np.clip(srgb(albedo) * 255.0, 0, 255).astype(np.uint8)
    rgba[..., 3] = 255
    write_png(OUT / "terrace_foliage_albedo.png", rgba)

    rough_rgba = np.zeros((n, n, 4), dtype=np.uint8)
    rough_rgba[..., 1] = np.clip(rough * 255.0, 0, 255).astype(np.uint8)
    rough_rgba[..., 3] = 255
    write_png(OUT / "terrace_foliage_roughness.png", rough_rgba)

    normal = normal_from_height(height, 8.0)
    normal_rgba = np.zeros((n, n, 4), dtype=np.uint8)
    normal_rgba[..., :3] = np.clip(normal * 255.0, 0, 255).astype(np.uint8)
    normal_rgba[..., 3] = 255
    write_png(OUT / "terrace_foliage_normal.png", normal_rgba)


if __name__ == "__main__":
    tiles()
    plaster()
    foliage()
    for path in sorted(OUT.glob("terrace_*.png")):
        print(path.name, path.stat().st_size)
