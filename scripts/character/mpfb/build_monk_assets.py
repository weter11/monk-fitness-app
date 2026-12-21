#!/usr/bin/env python3
"""Author the Shaolin monk: body textures, robe, eyes and both GLBs, from the MPFB body dump.

The body surface is `generate_body.py`'s athletic male (MakeHuman base mesh, Monk's 52-bone rig), so
the muscle layers already sculpted to that skin stay inside it. What this script adds is what makes
the preset a monk rather than a mannequin:

* PBR skin — base colour, micro-normal and roughness, 2048x2048, authored in the MakeHuman UV layout.
  MPFB2's own CC0 region masks (face, lips, eyelids, ears, nails — `dump_cc0_masks.py`) place the
  face features on the texels that actually belong to the head, and the brow, socket shadow and
  shaved-scalp stubble are painted from the mesh's own 3-D coordinates, not guessed in UV space.
* A loose sleeveless tunic, training trousers and a hanging waist sash — lofted from the body's own
  cross-sections, with a tileable linen weave baked to a normal map and a roughness map.
* Ten cloth bones (`Sash_L1..3`, `Sash_R1..3`, `Hem_F1..2`, `Hem_B1..2`) appended after the 52 rig
  joints. They carry no body weight; the robe's hem and sash ends are skinned to them, and the
  runtime's spring solver drives them.

    python3 scripts/character/mpfb/build_monk_assets.py --body-npz /tmp/monk_body.npz \
        --masks /tmp/mpfb_masks.npz --out-dir app/src/main/assets/characters --report /tmp/monk.json
"""

import argparse
import json
import math
import os
import struct
import sys
import zlib

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))
sys.path.insert(0, HERE)

from export_glb import (SKIN_ORDER, Buffer, joint_positions, smooth_weights,  # noqa: E402
                        trunk_resmooth, ARM_ABDUCTION_DEGREES, SHOULDER_METRES, table_for, bones_for)
from export_appearance import tangents_from_uv  # noqa: E402
from character_constants import (APPAREL_METALLIC, APPAREL_ROUGHNESS,  # noqa: E402
                                 SKIN_ROUGHNESS, SHEEN_ROUGHNESS, SHEEN)

# The monk's exported skeleton carries its own neck/head pivots (export_glb.NECK_PIVOTS["monk"]).
BONES = bones_for(ARM_ABDUCTION_DEGREES, table_for("monk"), shoulder=SHOULDER_METRES["monk"])

# Ten bones after the rig's 52. Rest offsets are metres in glTF space (Y up, +Z forward), measured
# from the parent. The sash hangs in front of the hips, the hem bones sit at the tunic's front and
# back seam so a squat swings the hem rather than the whole skirt.
CLOTH_BONES = [
    ("Sash_L1", "Hips", (0.062, -0.020, 0.098)),
    ("Sash_L2", "Sash_L1", (0.004, -0.140, 0.006)),
    ("Sash_L3", "Sash_L2", (0.004, -0.135, 0.004)),
    ("Sash_R1", "Hips", (-0.062, -0.020, 0.098)),
    ("Sash_R2", "Sash_R1", (-0.004, -0.140, 0.006)),
    ("Sash_R3", "Sash_R2", (-0.004, -0.135, 0.004)),
    ("Hem_F1", "Hips", (0.0, -0.020, 0.120)),
    ("Hem_F2", "Hem_F1", (0.0, -0.115, 0.010)),
    ("Hem_B1", "Hips", (0.0, -0.020, -0.120)),
    ("Hem_B2", "Hem_B1", (0.0, -0.115, -0.010)),
]
CLOTH_ORDER = [b[0] for b in CLOTH_BONES]

# A stationary root at the asset's origin. The floor is skinned to it, so the ground is a primitive of
# the body's own renderable instead of a second entity: one more entity beside the figure is what faults
# this driver's render pass, while one more primitive costs a draw range.
GROUND_BONE = "Ground"
SKIN_JOINTS = SKIN_ORDER + CLOTH_ORDER + [GROUND_BONE]
GROUND_JOINT = SKIN_JOINTS.index(GROUND_BONE)

# Half extent of the floor quad, metres. The camera stands up to six metres out, so the ground has to
# reach past it or the figure reads as floating at the frame's lower edge.
FLOOR_HALF_EXTENT = 8.0
FLOOR_HALF_EXTENT_METRES_PER_TILE = 2.0
STONE_SIZE = 256

TEXTURE_SIZE = 2048
EYE_TEXTURE_SIZE = 1024
LINEN_SIZE = 1024


# --------------------------------------------------------------------------- small utilities
def srgb(value):
    """8-bit display channel from a 0..1 authoring value."""
    return np.clip(value * 255.0 + 0.5, 0, 255).astype(np.uint8)


def linear(value):
    """An sRGB authoring value as the linear channel glTF COLOR_0 carries."""
    v = np.clip(np.asarray(value, np.float64), 0.0, 1.0)
    return np.where(v <= 0.04045, v / 12.92, ((v + 0.055) / 1.055) ** 2.4)


def png_bytes(image, gray=False):
    """An 8-bit PNG with Paeth row filtering — the only decoder the app has to carry.

    Filter 0 was the first draft and cost 12 MB per 2048 map: pore noise is exactly what zlib cannot
    predict, and Paeth's left/up/up-left predictor is what turns it back into a delta stream.
    """
    if gray:
        data = np.ascontiguousarray(image[:, :, 0] if image.ndim == 3 else image, dtype=np.uint8)
    else:
        data = np.ascontiguousarray(image, dtype=np.uint8)
    height, width = data.shape[0], data.shape[1]
    bpp = 1 if gray else 3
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
    header = struct.pack(">IIBBBBB", width, height, 8, 0 if gray else 2, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) +
            chunk(b"IDAT", zlib.compress(bytes(out), 9)) + chunk(b"IEND", b""))


def smoothstep(edge0, edge1, x):
    """Hermite ramp from 0 at [edge0] to 1 at [edge1], clamped outside."""
    t = np.clip((x - edge0) / (edge1 - edge0), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def smooth_noise(shape, cell, rng, octaves=3):
    """Value noise: a random lattice per octave, bilinearly upsampled and summed. Tileable."""
    height, width = shape
    total = np.zeros(shape, np.float32)
    weight = 0.0
    amplitude = 1.0
    c = cell
    for _ in range(octaves):
        gh, gw = max(1, int(height / c)), max(1, int(width / c))
        lattice = rng.random((gh + 1, gw + 1)).astype(np.float32)
        lattice[-1, :] = lattice[0, :]
        lattice[:, -1] = lattice[:, 0]
        ys = np.linspace(0, gh, height, endpoint=False)
        xs = np.linspace(0, gw, width, endpoint=False)
        y0 = np.floor(ys).astype(int); x0 = np.floor(xs).astype(int)
        fy = (ys - y0)[:, None]; fx = (xs - x0)[None, :]
        fy = fy * fy * (3 - 2 * fy); fx = fx * fx * (3 - 2 * fx)
        a = lattice[np.ix_(y0, x0)]; b = lattice[np.ix_(y0, x0 + 1)]
        c2 = lattice[np.ix_(y0 + 1, x0)]; d = lattice[np.ix_(y0 + 1, x0 + 1)]
        top = a * (1 - fx) + b * fx
        bottom = c2 * (1 - fx) + d * fx
        total += amplitude * (top * (1 - fy) + bottom * fy)
        weight += amplitude
        amplitude *= 0.5
        c = max(2.0, c / 2.0)
    return total / weight


def fill_gaps(image, covered, rounds=4):
    """Push painted texels outward over the gaps between triangles.

    Texel centres miss the thin triangles a body atlas is made of, and the flat fallback behind
    them is what read as a white grid of dots across the nose and cheeks. Dilating the paint into
    the gaps (and giving every island a small gutter, which also stops mip bleed at a seam) fixes
    both; whatever is left is far from any chart and gets the painted mean, never a pale placeholder.
    """
    out = image.astype(np.float64).copy()
    mask = covered.copy()
    for _ in range(rounds):
        acc = np.zeros_like(out)
        count = np.zeros(mask.shape, np.float64)
        for dy in (-1, 0, 1):
            for dx in (-1, 0, 1):
                if dy == 0 and dx == 0:
                    continue
                moved = np.roll(np.roll(out, dy, axis=0), dx, axis=1)
                near = np.roll(np.roll(mask, dy, axis=0), dx, axis=1)
                acc += moved * near[..., None]
                count += near
        grow = (~mask) & (count > 0)
        out[grow] = acc[grow] / count[grow][:, None]
        mask |= grow
    if (~mask).any():
        fill = out[mask].mean(axis=0) if mask.any() else np.zeros(out.shape[2])
        out[~mask] = fill
    return out


def rasterise(uv, faces, positions, size):
    """Bake a mesh's 3-D position per texel of its own UV chart.

    The body's UV islands tile the atlas, so a texel belongs to at most one triangle; texels no
    triangle covers stay zero and are masked out by the caller. Positions are what lets the face be
    painted from geometry (a brow above an eye) instead of from a hand-measured UV rectangle.
    """
    pos = np.zeros((size, size, 3), np.float32)
    cov = np.zeros((size, size), bool)
    uvp = uv * size - 0.5
    for face in faces:
        t = uvp[face]
        x0, y0 = np.floor(t.min(axis=0)).astype(int)
        x1, y1 = np.ceil(t.max(axis=0)).astype(int)
        x0 = max(x0, 0); y0 = max(y0, 0); x1 = min(x1, size - 1); y1 = min(y1, size - 1)
        if x1 < x0 or y1 < y0:
            continue
        ys, xs = np.mgrid[y0:y1 + 1, x0:x1 + 1]
        det = (t[1, 1] - t[2, 1]) * (t[0, 0] - t[2, 0]) + (t[2, 0] - t[1, 0]) * (t[0, 1] - t[2, 1])
        if abs(det) < 1e-12:
            continue
        w0 = ((t[1, 1] - t[2, 1]) * (xs - t[2, 0]) + (t[2, 0] - t[1, 0]) * (ys - t[2, 1])) / det
        w1 = ((t[2, 1] - t[0, 1]) * (xs - t[2, 0]) + (t[0, 0] - t[2, 0]) * (ys - t[2, 1])) / det
        w2 = 1.0 - w0 - w1
        inside = (w0 >= -1e-4) & (w1 >= -1e-4) & (w2 >= -1e-4)
        if not inside.any():
            continue
        blend = (w0[..., None] * positions[face[0]] + w1[..., None] * positions[face[1]] +
                 w2[..., None] * positions[face[2]])
        pos[ys[inside], xs[inside]] = blend[inside]
        cov[ys[inside], xs[inside]] = True
    return pos, cov


# --------------------------------------------------------------------------- skin
SKIN_TONE = np.array([0.78, 0.585, 0.455], np.float32)     # sRGB authoring value, mid-tone
LIP_TONE = np.array([0.60, 0.34, 0.32], np.float32)
BROW_TONE = np.array([0.075, 0.055, 0.045], np.float32)
SCALP_TONE = np.array([0.70, 0.525, 0.415], np.float32)

# sRGB albedo for the wardrobe, one entry per cut panel. A robe has to read as cloth at arm's length
# under a single key light: the whole garment used to sit below 0.06 linear (a black silhouette with a
# saffron bib), because these numbers were written in the linear space COLOR_0 needs and read as if
# they were sRGB. The table is authored in the space a designer picks colours in, and converted once.
GARMENT_ALBEDO = {
    "Tunic": (0.38, 0.33, 0.26),        # warm ochre-slate monastic cloth
    "Collar_L": (0.35, 0.30, 0.23),     # the crossed wrap, a shade deeper than the body of the robe
    "Collar_R": (0.33, 0.28, 0.21),
    "Trim": (0.30, 0.25, 0.19),         # hem, cuff and neckline bands
    "Trousers": (0.30, 0.31, 0.34),     # muted indigo-grey: reads as cloth, not as a silhouette
    "ShinWrap_L": (0.55, 0.52, 0.45),   # off-white calf bindings, lighter than everything above them
    "ShinWrap_R": (0.55, 0.52, 0.45),
    "Shoe_L": (0.22, 0.19, 0.16),       # dark brown cloth shoes
    "Shoe_R": (0.22, 0.19, 0.16),
    "Sash_Band": (0.18, 0.15, 0.12),    # dark charcoal-brown belt, the darkest thing worn
    "Sash_Knot": (0.18, 0.15, 0.12),
    "Sash_Tail_L": (0.18, 0.15, 0.12),
    "Sash_Tail_R": (0.18, 0.15, 0.12),
}
GARMENT_TINTS = {name: tuple(float(c) for c in linear(rgb)) + (1.0,)
                 for name, rgb in GARMENT_ALBEDO.items()}


def build_skin_textures(npz, masks, size=TEXTURE_SIZE, normal_size=1024, rough_size=512):
    """Skin base colour, micro-normal and roughness, authored in the body's own UV chart.

    The paint is deliberately low-frequency: the body's UV corners are shared between charts, so a
    seam vertex carries an averaged coordinate and anything painted with a hard edge (a brow arc, a
    lip line) smears across it. Tone, mottling, scalp shading and pore relief do not.
    """
    positions = npz["positions"].astype(np.float32)
    uv = npz["uv"].astype(np.float32)
    faces = npz["faces"].astype(np.int64)
    pos_map, covered = rasterise(uv, faces, positions, size)

    rng = np.random.default_rng(20261202)
    tone = np.broadcast_to(SKIN_TONE, (size, size, 3)).copy()
    mottle = smooth_noise((size, size), 96, rng, 3)[..., None]
    tone *= 0.93 + 0.14 * mottle

    y = pos_map[..., 1]
    top = float(positions[:, 1].max())
    # Shaved scalp: a shade darker over the crown, easing in over the top of the skull.
    scalp = np.clip((y - (top - 0.22)) / 0.06, 0.0, 1.0)[..., None]
    tone = tone * (1 - scalp) + SCALP_TONE * scalp
    # Warmth along the neck and shoulders where the sun and the robe sit, and a cool cast at the shins.
    warmth = np.clip((y - 1.20) / 0.30, 0.0, 1.0)[..., None]
    tone += np.array([0.020, 0.004, -0.006], np.float32) * warmth
    tone -= np.array([0.014, 0.006, 0.0], np.float32) * np.clip((0.55 - y) / 0.45, 0, 1)[..., None]

    # Brow and eye socket: painted from the head's 3-D coordinates, so the two eyes are distinct and
    # the marks land on the face whatever the UV chart's islands do. Kept low-frequency and dark
    # enough to survive the seam averaging that a hard-edged brow arc does not.
    centres = npz.get("eye_centres")
    if centres is not None:
        for centre in np.asarray(centres):
            dx = pos_map[..., 0] - float(centre[0])
            dy_eye = pos_map[..., 1] - float(centre[1])
            dz = pos_map[..., 2] - float(centre[2])
            front = smoothstep(-0.012, 0.018, dz)
            # A shallow arch over the brow ridge, narrower than a forehead band: a wide soft gaussian
            # reads as a smear across the whole lower forehead rather than as an eyebrow.
            arch = 0.017 + 0.006 * (1.0 - np.clip((dx / 0.022) ** 2, 0.0, 1.0))
            brow = np.exp(-((dx / 0.024) ** 2 + ((dy_eye - arch) / 0.0056) ** 2)) * front
            socket = np.exp(-((dx / 0.044) ** 2 + (dy_eye / 0.032) ** 2)) * front
            lid = np.exp(-((dx / 0.036) ** 2 + ((dy_eye - 0.004) / 0.012) ** 2)) * front
            tone = tone * (1.0 - 0.90 * brow[..., None]) + BROW_TONE * (0.90 * brow[..., None])
            tone *= (1.0 - 0.16 * socket[..., None])
            tone *= (1.0 - 0.10 * lid[..., None])

    albedo = srgb(np.clip(tone, 0, 1))
    albedo = fill_gaps(albedo, covered, rounds=4).astype(np.uint8)

    # Pore relief: a soft field at a few millimetres, not at texel scale — a 1-px gradient is a
    # mirror-sharp normal and sparkles white under a broad key, which read as speckles on the face.
    pores = smooth_noise((normal_size, normal_size), 6.0, rng, 2) - 0.5
    fine = smooth_noise((normal_size, normal_size), 12.0, rng, 2) - 0.5
    height = 0.6 * pores + 0.4 * fine
    gy, gx = np.gradient(height * 0.35)
    length = np.sqrt(gx * gx + gy * gy + 1.0)
    normal = np.stack([-gx / length, -gy / length, 1.0 / length], axis=-1)
    normal_rgb = srgb(normal * 0.5 + 0.5)

    rough_small = smooth_noise((rough_size, rough_size), 48, rng, 2)
    # A matte skin: 0.56 put a broad white highlight on the forehead and the shoulder that erased
    # the form underneath it.
    roughness = 0.72 + 0.05 * (rough_small - 0.5)
    rough_gray = srgb(np.clip(roughness, 0, 1))[..., None]
    return albedo, normal_rgb, rough_gray, covered


# --------------------------------------------------------------------------- eyes
def sphere_uv(positions, centre):
    """A spherical UV for an eyeball, pole at +Z.

    The MakeHuman eye atlas paints the iris into a small island; authoring our own iris needs the
    whole texture, so the eye's UVs are re-cut here: u is longitude, v is the angle from the forward
    pole, and the pupil is the pole row.
    """
    direction = positions - centre
    norm = np.linalg.norm(direction, axis=1, keepdims=True)
    norm[norm < 1e-9] = 1.0
    unit = direction / norm
    u = np.arctan2(unit[:, 1], unit[:, 0]) / (2 * math.pi) + 0.5
    v = np.arccos(np.clip(unit[:, 2], -1.0, 1.0)) / math.pi
    return np.stack([u, v], axis=1).astype(np.float32), unit


def build_eye_texture(size=EYE_TEXTURE_SIZE):
    """Iris, pupil, limbal ring and sclera, authored straight into the spherical UV.

    v = 0 is the forward pole, so the pupil is the top band of the image, the iris the band under it,
    and the sclera runs to the back of the eye.
    """
    yy, xx = np.mgrid[0:size, 0:size].astype(np.float32)
    v = (yy + 0.5) / size
    u = (xx + 0.5) / size

    sclera = np.array([0.905, 0.870, 0.845], np.float32)
    iris_tone = np.array([0.315, 0.185, 0.100], np.float32)
    limbal = np.array([0.050, 0.032, 0.024], np.float32)
    pupil = np.array([0.012, 0.010, 0.010], np.float32)

    rng = np.random.default_rng(11)
    out = np.broadcast_to(sclera, (size, size, 3)).copy()
    # Sclera: two faint vessel washes so the white is not a plastic sphere.
    wash = smooth_noise((size, size), 90, rng, 3)
    vessels = np.clip(smooth_noise((size, size), 12, rng, 3) - 0.62, 0, 0.4) * 2.4
    out = out * (0.97 + 0.05 * wash[..., None]) - np.array([0.03, 0.10, 0.10], np.float32) * vessels[..., None]

    # Iris fibres run radially: the streak is a function of u at a fixed ring.
    fibres = 0.80 + 0.34 * smooth_noise((size, size), 2.5, rng, 2)
    streak = 0.5 + 0.5 * np.cos((u * 64.0 + 0.35 * np.sin(v * 90.0)) * 2 * math.pi)
    iris_band = (v > 0.082) & (v < 0.158)
    limbal_band = (v >= 0.158) & (v < 0.172)
    pupil_band = v <= 0.082
    out = np.where(iris_band[..., None], np.clip(iris_tone * fibres[..., None] * (0.88 + 0.18 * streak[..., None]), 0, 1), out)
    out = np.where(limbal_band[..., None], limbal, out)
    out = np.where(pupil_band[..., None], pupil, out)
    return srgb(np.clip(out, 0, 1))


# --------------------------------------------------------------------------- linen
def build_linen_textures(size=LINEN_SIZE):
    """A plain-weave linen: warp over weft, slub irregularity, and the dye bath's blotches."""
    yy, xx = np.mgrid[0:size, 0:size].astype(np.float32)
    # 88 threads across the tile: one tile is five centimetres, so a thread is ~0.57 mm. At 32 the
    # plain weave's over/under alternation was the size of a pixel group and read as a checkerboard.
    threads = 88.0
    warp = np.sin(2 * math.pi * xx * threads / size)
    weft = np.sin(2 * math.pi * yy * threads / size)
    over = ((np.floor(xx * threads / size) + np.floor(yy * threads / size)) % 2.0) * 2.0 - 1.0
    height = 0.55 * warp * over + 0.55 * weft * -over
    rng = np.random.default_rng(31)
    slub = smooth_noise((size, size), 24, rng, 3) - 0.5
    height += 0.18 * slub
    # A shallow relief: a steep normal map turns every thread into a specular facet, which is the
    # sparkle the cloth showed under the key light.
    gy, gx = np.gradient(height * 1.3)
    length = np.sqrt(gx * gx + gy * gy + 1.0)
    normal = np.stack([-gx / length, -gy / length, 1.0 / length], axis=-1)

    dye = np.array([0.64, 0.59, 0.50], np.float32)       # unbleached linen; the garment's colour is a vertex tint
    bath = smooth_noise((size, size), 40, rng, 3)[..., None]
    tone = dye * (0.88 + 0.26 * bath)
    tone *= (0.92 + 0.16 * (height[..., None] * 0.5 + 0.5))
    albedo = srgb(np.clip(tone, 0, 1))

    # Metallic-roughness is a linear map in glTF: encoding it as sRGB made every texel read about
    # 0.07 rougher than authored, and the weave's highlights sat just off the cloth's own value.
    # True matte: linen is a diffuse fibre, and 0.85 still left a broad hotspot on the chest wrap.
    roughness = np.clip(0.965 + 0.02 * (smooth_noise((size, size), 24, rng, 2) - 0.5) +
                        0.01 * (height * 0.5), 0, 1)
    return (albedo, srgb(normal * 0.5 + 0.5),
            np.clip(roughness * 255.0 + 0.5, 0, 255).astype(np.uint8)[..., None])


def build_stone_texture(size=STONE_SIZE):
    """A grey flagstone tile: mottled face, darker grout at the tile edge, one texture reused at 2 m."""
    yy, xx = np.mgrid[0:size, 0:size].astype(np.float32)
    rng = np.random.default_rng(53)
    mottle = smooth_noise((size, size), 10, rng, 3)
    grain = smooth_noise((size, size), 3, rng, 2)
    # Grout: the tile edge, wrapped so the seam tiles without a visible repeat.
    edge = np.minimum(np.minimum(xx, size - 1 - xx), np.minimum(yy, size - 1 - yy))
    grout = np.clip(1.0 - edge / (size * 0.035), 0, 1)
    tone = 0.42 + 0.20 * mottle + 0.06 * grain - 0.16 * grout
    rgb = np.stack([tone * 0.98, tone * 0.97, tone * 0.94], axis=-1)
    return srgb(np.clip(rgb, 0, 1))


def build_floor():
    """The shadow catcher: one quad at y = 0, skinned rigidly to the stationary root.

    Two triangles and four vertices, so the floor costs one primitive's worth of draw and no vertex
    budget worth counting, and it rides the body's own skinned renderable rather than a second one.
    """
    half = FLOOR_HALF_EXTENT
    vertices = np.array([[-half, 0.0, -half], [half, 0.0, -half],
                         [half, 0.0, half], [-half, 0.0, half]], np.float32)
    normals = np.tile(np.array([[0.0, 1.0, 0.0]], np.float32), (4, 1))
    uv = vertices[:, [0, 2]] / FLOOR_HALF_EXTENT_METRES_PER_TILE
    tangent = np.tile(np.array([[1.0, 0.0, 0.0, 1.0]], np.float32), (4, 1))
    joints = np.zeros((4, 4), np.uint8)
    joints[:, 0] = GROUND_JOINT
    weights = np.tile(np.array([[1.0, 0.0, 0.0, 0.0]], np.float32), (4, 1))
    # Counter-clockwise seen from +Y, so the face points at the sky and the shadow lands on it.
    indices = np.array([0, 2, 1, 0, 3, 2], np.uint16)
    return vertices, normals, uv, tangent, joints, weights, indices


# --------------------------------------------------------------------------- robe geometry
def profile_at(points, y):
    """Interpolate a `(height, half_width, half_depth)` profile at [y]."""
    ys = [p[0] for p in points]
    if y <= ys[0]:
        return points[0][1], points[0][2]
    if y >= ys[-1]:
        return points[-1][1], points[-1][2]
    for i in range(len(points) - 1):
        if ys[i] <= y <= ys[i + 1]:
            t = (y - ys[i]) / (ys[i + 1] - ys[i])
            t = t * t * (3 - 2 * t)          # smoothstep: no corner at a profile knot
            return (points[i][1] + (points[i + 1][1] - points[i][1]) * t,
                    points[i][2] + (points[i + 1][2] - points[i][2]) * t)
    return points[-1][1], points[-1][2]


def profile_at4(points, y):
    """Interpolate a `(height, half_width, half_depth, centre_z)` profile at [y]."""
    ys = [p[0] for p in points]
    if y <= ys[0]:
        return points[0][1], points[0][2], points[0][3]
    if y >= ys[-1]:
        return points[-1][1], points[-1][2], points[-1][3]
    for i in range(len(points) - 1):
        if ys[i] <= y <= ys[i + 1]:
            t = (y - ys[i]) / (ys[i + 1] - ys[i])
            t = t * t * (3 - 2 * t)
            return (points[i][1] + (points[i + 1][1] - points[i][1]) * t,
                    points[i][2] + (points[i + 1][2] - points[i][2]) * t,
                    points[i][3] + (points[i + 1][3] - points[i][3]) * t)
    return points[-1][1], points[-1][2], points[-1][3]


def normals_of(vertices, faces):
    normals = np.zeros_like(vertices, dtype=np.float64)
    tri = vertices[faces]
    face_normals = np.cross(tri[:, 1] - tri[:, 0], tri[:, 2] - tri[:, 0])
    for corner in range(3):
        np.add.at(normals, faces[:, corner], face_normals)
    normals /= np.maximum(np.linalg.norm(normals, axis=1, keepdims=True), 1e-9)
    return normals


def _cyclic_equal(a, b):
    """Whether two index rings are the same cycle, ignoring where the cycle starts."""
    if len(a) != len(b) or sorted(a) != sorted(b):
        return False
    n = len(a)
    for shift in range(n):
        if all(a[(i + shift) % n] == b[i] for i in range(n)):
            return True
    return False


def _bmesh_flip_mask(vertices, faces):
    """Per-face flip needed for a consistent winding, through Blender's own recalculator.

    Returns None when `bmesh` is unavailable (the generator also runs under plain CPython), so the
    caller can fall back to the same rule implemented in numpy. Blender's `recalc_face_normals`
    propagates one winding across shared edges and then picks the side its volume heuristic calls
    outside; the per-face mask is all this module needs, because UV corners travel with the winding.
    """
    try:
        import bmesh  # Blender's extension module; absent under CPython
    except Exception:
        return None
    bm = bmesh.new()
    try:
        verts = [bm.verts.new((float(v[0]), float(v[1]), float(v[2]))) for v in vertices]
        bm.verts.ensure_lookup_table()
        created = []
        for index, face in enumerate(faces):
            try:
                item = bm.faces.new([verts[int(i)] for i in face])
            except ValueError:
                item = None
            if item is not None:
                item.index = index
            created.append(item)
        bmesh.ops.recalc_face_normals(bm, faces=[f for f in created if f is not None])
        flips = np.zeros(len(faces), dtype=bool)
        for index, item in enumerate(created):
            if item is None:
                continue
            original = [int(i) for i in faces[index]]
            current = [v.index for v in item.verts]
            if _cyclic_equal(current, original):
                continue
            if _cyclic_equal(current, original[::-1]):
                flips[index] = True
            else:
                # A topology the recalculator did not touch in place: leave it to the numpy pass.
                return None
        return flips
    finally:
        bm.free()


def _numpy_flip_mask(faces):
    """Breadth-first consistent winding over shared edges, the rule bmesh's recalc implements."""
    edge_faces = {}
    for index, face in enumerate(faces):
        for k in range(3):
            a, b = int(face[k]), int(face[(k + 1) % 3])
            key = (a, b) if a < b else (b, a)
            edge_faces.setdefault(key, []).append((index, 1 if a < b else -1))
    flips = np.zeros(len(faces), dtype=bool)
    seen = np.zeros(len(faces), dtype=bool)
    for seed in range(len(faces)):
        if seen[seed]:
            continue
        seen[seed] = True
        queue = [seed]
        while queue:
            here = queue.pop()
            face = faces[here]
            for k in range(3):
                a, b = int(face[k]), int(face[(k + 1) % 3])
                key = (a, b) if a < b else (b, a)
                direction = 1 if a < b else -1
                for other, other_direction in edge_faces.get(key, ()):
                    if seen[other]:
                        continue
                    seen[other] = True
                    # Two faces sharing an edge wound consistently traverse it in opposite directions.
                    flips[other] = flips[here] ^ (direction == other_direction)
                    queue.append(other)
    return flips


def consistent_outward_faces(vertices, faces, uvs, reference):
    """Orient every face consistently, then flip the whole shell so it points along [reference].

    [reference] is a per-vertex outward hint (a radial vector for a loft, the front direction for a
    sash ribbon). The generator accepts inverted patches in the source rings; a material that culls
    back faces turns those into holes, which is exactly the wardrobe defect this pass removes.
    """
    faces = np.asarray(faces, np.int64)
    uvs = None if uvs is None else np.asarray(uvs, np.float64)
    flips = _bmesh_flip_mask(vertices, faces)
    if flips is None:
        flips = _numpy_flip_mask(faces)
    if flips.any():
        faces = faces.copy()
        faces[flips] = faces[flips][:, ::-1]
        if uvs is not None and len(uvs):
            uvs = uvs.copy()
            uvs[flips] = uvs[flips][:, ::-1]
    normals = normals_of(vertices, faces)
    tri = vertices[faces]
    face_normal = np.cross(tri[:, 1] - tri[:, 0], tri[:, 2] - tri[:, 0])
    hint = reference if np.ndim(reference) == 2 else np.broadcast_to(reference, vertices.shape)
    face_hint = hint[faces[:, 0]] + hint[faces[:, 1]] + hint[faces[:, 2]]
    if float((face_normal * face_hint).sum()) < 0.0:
        faces = faces[:, ::-1].copy()
        if uvs is not None and len(uvs):
            uvs = uvs[:, ::-1].copy()
        normals = normals_of(vertices, faces)
    # The armhole rim is a near-horizontal fold: its averaged vertex normals can still lean into the
    # garment even though every face is wound outward. `dot < 0` is the culled/black vertex.
    align = np.einsum("ij,ij->i", normals, hint)
    inward = align < 0.0
    if inward.any():
        normals = normals.copy()
        normals[inward] *= -1.0
    return faces, uvs, normals


def loft(rings, close, u_scale, v_span):
    """Rings of equal length -> quads -> triangles, with per-quad UVs in metres and outward normals."""
    rings = np.asarray(rings, np.float64)
    ring_count, ring_len, _ = rings.shape
    vertices = rings.reshape(-1, 3)
    faces = []
    uvs = []
    for r in range(ring_count - 1):
        for k in range(ring_len if close else ring_len - 1):
            k2 = (k + 1) % ring_len
            a = r * ring_len + k
            b = r * ring_len + k2
            c = (r + 1) * ring_len + k2
            d = (r + 1) * ring_len + k
            faces.append([a, b, c])
            faces.append([a, c, d])
            u0, u1 = k / ring_len * u_scale, (k + 1) / ring_len * u_scale
            v0, v1 = r * v_span, (r + 1) * v_span
            uvs.append([(u0, v0), (u1, v0), (u1, v1)])
            uvs.append([(u0, v0), (u1, v1), (u0, v1)])
    faces = np.array(faces, np.int64)
    uvs = np.array(uvs, np.float64)
    # The ring's own axis is the outward hint: for a tube, "out" is away from the centre of its ring.
    centres = np.repeat(rings.mean(axis=1), ring_len, axis=0)
    radial = vertices - centres
    faces, uvs, normals = consistent_outward_faces(vertices, faces, uvs, radial)
    return vertices, normals, faces, uvs.reshape(-1, 2)


def ring_at(centre, radii, angles, axes):
    a_axis, b_axis = axes
    return np.array([centre + a_axis * math.cos(t) * radii[0] + b_axis * math.sin(t) * radii[1]
                     for t in angles])


def build_robe(npz):
    positions = npz["positions"].astype(np.float64)
    parts = {}

    angles = np.linspace(0.0, 2 * math.pi, 32, endpoint=False)
    axes = (np.array([1.0, 0, 0]), np.array([0, 0, 1.0]))

    # ---- trousers: one tapered tube per leg, off the leg's own measured radius
    #
    # The axis is the middle of the leg's own x extent, not the median of a window: the median sits on
    # the outer side of the leg, which pushed each tube 40 mm past the tunic and left the tube's open
    # top edge exposed under the sash. The waist reaches to 1.010, inside the sash band, so the top edge
    # is under the wrap and the hem of the tunic covers the hip.
    trouser_legs = {}
    for side, sign in (("L", 1.0), ("R", -1.0)):
        leg = positions[(positions[:, 0] * sign > 0.02) & (np.abs(positions[:, 0]) < 0.16) &
                        (positions[:, 1] < 0.905) & (positions[:, 1] > 0.06)]
        if len(leg) < 50:
            continue
        axis_x = 0.5 * float(leg[:, 0].min() + leg[:, 0].max())
        knots = []
        for y in (0.905, 0.80, 0.70, 0.55, 0.45, 0.30, 0.12, 0.075):
            window = leg[np.abs(leg[:, 1] - y) < 0.045]
            if len(window) < 12:
                continue
            # Half of the leg's own extent, plus clearance, capped so the two tubes cannot cross the
            # midline: a tube whose inner wall passes x = 0 draws through the other leg. The cap is
            # measured on the leg's distance from the midline, never on its signed coordinate — a
            # negative cap mirrors the right leg's ring and reverses every normal below the waist.
            half_x = min(0.090, 0.5 * float(window[:, 0].max() - window[:, 0].min()))
            half_z = min(0.105, 0.5 * float(window[:, 2].max() - window[:, 2].min()))
            knots.append((y, min(half_x, abs(axis_x) - 0.008), half_z))
        knots.sort(key=lambda k: k[0])
        trouser_legs[side] = (sign, axis_x, knots)

    def trouser_ring(side, y):
        sign, axis_x, knots = trouser_legs[side]
        a, b = profile_at(knots, y)
        # Radial clearance grows through the hip: 18 mm at the waist, more across the thigh, with
        # another 10 mm where the glute and hamstring carry the squat. The extra radius is applied
        # symmetrically; the inner walls meet under the tunic, where the overlap cannot be seen.
        hip = float(smoothstep(0.50, 0.905, y))
        clearance = 0.018 + 0.026 * max(0.0, (0.905 - y) / 0.835) + 0.010 * hip
        clearance += 0.012 * float(smoothstep(0.75, 0.95, y))
        # Above the sash's bottom edge the trouser waist is hidden under the wrap, so it can be snug
        # again: the loose hip clearance is what a deep squat needs, and carrying it up to the
        # waistband pushed the trouser corner outside the sash ellipse.
        if y > 0.94:
            snug = float(smoothstep(0.94, 1.01, y))
            clearance = clearance * (1.0 - snug) + 0.004 * snug
        if y > 0.905:
            # The waistband folds in to sit inside the sash rather than flaring over it.
            fold = min(1.0, (y - 0.905) / 0.050)
            a = a * (1.0 - fold) + 0.066 * fold
            b = b * (1.0 - fold) + 0.086 * fold
        # Deep-squat clearance: the hip rolls the thigh forward through ~90 degrees, so the front of
        # the trouser needs its own 15 mm on top of the radial margin. Applied only on the front half
        # (sin > 0): shifting the whole tube would take the same clearance off the back.
        front = 0.015 * float(smoothstep(0.78, 0.98, y))
        ring = ring_at(
            np.array([axis_x, y, 0.0]),
            (a + clearance, b + clearance + 0.010 * hip + 0.35 * front),
            angles,
            axes
        )
        ring[:, 2] += front * np.maximum(0.0, np.sin(angles))
        # The two tubes overlap under the tunic; without a flat inner wall the left tube reaches
        # x < 0 inside the right thigh, and the skin shows through the other leg's cloth at the
        # bottom of a squat. Clamp the inner half at the midline instead: the seam is hidden.
        if sign > 0:
            ring[:, 0] = np.maximum(ring[:, 0], 0.0)
        else:
            ring[:, 0] = np.minimum(ring[:, 0], 0.0)
        return ring

    def trouser_envelope(y):
        """The trousers' section at [y]: widest |x|, centre z and the depth an ellipse needs.

        Two side-by-side leg tubes are a rectangle at their outer back corner while the tunic's
        section is an ellipse, so the depth is solved from the corner rather than from the tubes'
        own z extent: a b taken from min/max z still hangs the cloth inside that corner.
        """
        points = np.vstack([trouser_ring(side, y) for side in trouser_legs])
        widest = float(np.abs(points[:, 0]).max())
        centre = 0.5 * (float(points[:, 2].min()) + float(points[:, 2].max()))
        reach = np.sqrt(np.maximum(0.05, 1.0 - (points[:, 0] / (widest + 0.012)) ** 2))
        depth = float(np.max(np.abs(points[:, 2] - centre) / reach))
        return widest, centre, depth

    # ---- tunic: a fitted Shaolin cross-collar vest, flaring below the belt
    #
    # The profile is the body's own cross-section, not a cylinder: width and depth are each measured
    # as a half extent around the torso's own centre line. Taking |z| instead read the chest's front
    # as a symmetric radius and pushed the whole garment forward, which is the barrel the first cut
    # looked like. The arms are excluded by the |x| window; at shoulder height they sit inside it, so
    # the cap over the deltoid is added deliberately in the top rings rather than measured in. Below
    # the belt the profile follows the trousers themselves, so the skirt cannot hang inside them.
    hem, top = 0.735, 1.462
    profile = []
    for knot in (0.735, 0.800, 0.900, 0.980, 1.020, 1.100, 1.200, 1.280, 1.340, 1.390, 1.430):
        window = positions[np.abs(positions[:, 1] - knot) < 0.025]
        torso = window[np.abs(window[:, 0]) < 0.21]
        if len(torso) < 20:
            torso = window
        # Clamped to the torso's own 0.20 m: above the armpit the window admits the deltoid, and a
        # half width read from the arm is what rebuilt the barrel at shoulder height.
        half_width = min(0.200, 0.5 * float(torso[:, 0].max() - torso[:, 0].min())) if len(torso) else 0.16
        half_depth = 0.5 * float(torso[:, 2].max() - torso[:, 2].min()) if len(torso) else 0.10
        centre_z = 0.5 * float(torso[:, 2].max() + torso[:, 2].min()) if len(torso) else 0.02
        if knot <= 1.02 and trouser_legs:
            # The widest section within the band, not just at the knot: the trousers bulge between
            # two tunic rows, and a radius sampled only at the knots hangs the cloth inside it.
            band = [trouser_envelope(yy) for yy in np.linspace(knot - 0.03, knot + 0.03, 7)]
            half_width = max(half_width, max(item[0] for item in band))
            half_depth = max(half_depth, max(item[2] for item in band))
            centre_z = sum(item[1] for item in band) / len(band)
        # The skirt's own room is the trousers' room plus a cloth gap: the envelope below the belt is
        # measured from the garment it covers, so there is nothing to add for an A-line.
        covered = knot <= 1.02 and bool(trouser_legs)
        # 22 mm through the chest: the V edge sits close to the sternum, and a bent or twisted torso
        # reaches through a closer fit at the neckline (a sleeve that stays put cannot follow it).
        clearance = 0.012 if covered else (0.022 if knot > 1.02 else 0.014)
        profile.append((knot, half_width + clearance, half_depth + clearance, centre_z))

    def top_edge(theta):
        """The cut edge: a cross-collar V in front, a strap over each deltoid, high at the back.

        The collar bones sit at 1.44 m, so the front edge only dips to 1.394: a deeper scoop leaves
        the sternum bare between two narrow straps, which reads as flesh spikes at preview scale.
        """
        c, s = math.cos(theta), math.sin(theta)
        if s >= 0.0:
            edge = 1.394 + 0.048 * (abs(c) ** 0.8)
        else:
            edge = 1.442 + (1.462 - 1.442) * (abs(s) ** 1.2)
        # Open armhole: at the sides the garment stops at the armpit, so a lifted arm leaves through
        # an edge instead of pushing the deltoid through the cloth it cannot follow.
        return edge - (edge - 1.345) * smoothstep(0.74, 0.995, abs(c))

    count = 20
    rings = []
    for i in range(count):
        # Rows bunch toward the cut edge: the neckline V and the shoulder cap are what the top two
        # centimetres describe, and the skirt only needs a few long bands.
        t = (i / (count - 1)) ** 1.35
        ring = []
        for angle in angles:
            c, s = math.cos(angle), math.sin(angle)
            # Every row is a fraction of the way from the hem to that angle's own cut edge. Scaling
            # the height rather than adding a blend keeps the rows from crossing: the first cut let
            # the ring below the V sit *above* the edge, so the neckline folded over itself.
            y = hem + (top_edge(angle) - hem) * t
            a, b, cz = profile_at4(profile, y)
            # A short cap over the deltoid: the torso ellipse is narrower than the shoulder, so the
            # top rows widen at the sides only, where the arm leaves the garment. The bulge peaks
            # below the cut edge and eases off at it, so the silhouette is a rounded cap rather than
            # a point at the widest vertex.
            cap = (smoothstep(1.36, 1.43, y) * (1.0 - 0.35 * smoothstep(1.44, 1.462, y))
                   * (abs(c) ** 2))
            # Under the arm the side wall tucks inside the upper arm: the chest ellipse is as wide as
            # the arm's inner edge, so an untucked wall runs through the biceps and the skin shows
            # through it as spikes at the armpit.
            tuck = (smoothstep(1.28, 1.36, y) * (1.0 - smoothstep(1.41, 1.452, y))
                    * smoothstep(0.86, 0.995, abs(c)))
            ring.append([c * a * (1.0 + 0.10 * cap) * (1.0 - 0.20 * tuck),
                         y, cz + s * b * (1.0 + 0.03 * cap)])
        rings.append(ring)
    tunic = loft(np.array(rings), True, 1.35, 0.10)

    for side in trouser_legs:
        rings = [trouser_ring(side, 1.010 - (1.010 - 0.070) * i / 9.0) for i in range(10)]
        parts["Trousers_" + side] = loft(rings, True, 0.62, 0.095)

    # ---- sash: a banded wrap over the tunic, then two hanging ends
    # The band starts below the tunic's waist knot so it visibly overlaps the trouser waist it covers.
    sash_rings = []
    for i in range(4):
        y = 0.960 + 0.036 * i
        a, b, cz = profile_at4(profile, y)
        # Deeper than the tunic by the waistband's own corner: the trouser tube folds to a small
        # circle at each hip, and its back corner is what the belt has to cover.
        sash_rings.append(ring_at(np.array([0.0, y, cz + 0.004]),
                                  (a + 0.006 + 0.001 * i, b + 0.022 + 0.001 * i), angles, axes))
    parts["Sash_Band"] = loft(sash_rings, True, 1.2, 0.03)

    for side, sign in (("L", 1.0), ("R", -1.0)):
        theta = 0.40 * sign
        a, b, cz = profile_at4(profile, 1.00)
        base = np.array([math.sin(theta) * a * 0.62, 0.985, cz + math.cos(theta) * b])
        rows = []
        steps = 9
        for i in range(steps):
            t = i / (steps - 1)
            centre = np.array([
                base[0] + sign * 0.004 * t,
                base[1] - 0.395 * t,
                base[2] + 0.020 * math.sin(t * 1.4),
            ])
            row = []
            for k in range(3):
                across = (k - 1) * 0.022
                row.append(centre + np.array([math.cos(theta) * across, 0.0,
                                              -math.sin(theta) * across * 0.25]))
            rows.append(row)
        ribbon = np.array(rows)
        ring_count, ring_len, _ = ribbon.shape
        vertices = ribbon.reshape(-1, 3)
        faces, uvs = [], []
        for r in range(ring_count - 1):
            for k in range(ring_len - 1):
                a0 = r * ring_len + k
                b0 = r * ring_len + k + 1
                c0 = (r + 1) * ring_len + k + 1
                d0 = (r + 1) * ring_len + k
                faces += [[a0, b0, c0], [a0, c0, d0]]
                uvs += [[(k / 2 * 0.5, r * 0.05), ((k + 1) / 2 * 0.5, r * 0.05), ((k + 1) / 2 * 0.5, (r + 1) * 0.05)],
                        [(k / 2 * 0.5, r * 0.05), ((k + 1) / 2 * 0.5, (r + 1) * 0.05), (k / 2 * 0.5, (r + 1) * 0.05)]]
        faces = np.array(faces, np.int64)
        uvs = np.array(uvs, np.float64)
        # The tails hang in front of the hips: their outside is +Z, not a radial direction.
        faces, uvs, normals = consistent_outward_faces(
            vertices, faces, uvs, np.array([0.0, 0.0, 1.0], dtype=np.float64)
        )
        parts["Sash_Tail_" + side] = (vertices, normals, faces, uvs.reshape(-1, 2))

    parts["Tunic"] = tunic
    return parts


def load_garment(path):
    """The panels cut by build_monk_garment.py, with the skin weights they were cut with."""
    archive = np.load(path, allow_pickle=True)
    parts = {}
    for name in (str(value) for value in archive["parts"]):
        parts[name] = (archive[name + "/vertices"].astype(np.float64),
                       archive[name + "/normals"].astype(np.float64),
                       archive[name + "/faces"].astype(np.int64),
                       archive[name + "/uv"].astype(np.float64),
                       archive[name + "/joints"].astype(np.uint8),
                       archive[name + "/weights"].astype(np.float32))
    return parts


def morph_deltas_for(vertices, body):
    """The body's own morph deltas carried onto a garment vertex by nearest surface point.

    The robe is swept around the body, so the vertex it sits nearest to is the skin it follows; a
    zero delta would leave the cloth where the bare body was before the morphology moved.
    """
    source = np.asarray(body["positions"], np.float32)
    targets = np.asarray(body["targets"], np.float32)
    count = len(vertices)
    nearest = np.zeros(count, np.int64)
    chunk = 256
    for start in range(0, count, chunk):
        block = np.asarray(vertices[start:start + chunk], np.float32)[:, None, :]
        distances = ((source[None, :, :] - block) ** 2).sum(axis=2)
        nearest[start:start + chunk] = distances.argmin(axis=1)
    return [targets[k][nearest].astype(np.float32) for k in range(targets.shape[0])]


def robe_weights(name, positions, joint_index):
    """Four influences per vertex, in the skin's own joint slots."""
    count = len(positions)
    weights = np.zeros((count, 4), np.float32)
    joints = np.zeros((count, 4), np.uint8)

    def put(i, pairs):
        pairs = sorted(pairs, key=lambda p: -p[1])[:4]
        total = sum(w for _, w in pairs) or 1.0
        for slot, (bone, w) in enumerate(pairs):
            joints[i, slot] = joint_index[bone]
            weights[i, slot] = w / total

    for i, (x, y, z) in enumerate(positions):
        if name == "Tunic":
            side = "Left" if x >= 0 else "Right"
            if y > 1.30:
                # Upper tunic: Chest and the clavicle only. Weighting the shoulder cap to the scapula
                # or the arm is what lifted two strap-like spikes toward the forearms whenever the
                # arms came up, and it left the chest itself uncovered.
                # Wide, shallow blend: a steep hand-over to the clavicle over two vertices is what
                # tears the collar into spikes when the arm goes overhead.
                grip = 0.45 * float(smoothstep(0.02, 0.19, abs(x)) * smoothstep(1.28, 1.43, y))
                put(i, [("Chest", 1.0 - grip), (side + "Shoulder", grip)])
            elif y > 1.10:
                # Smooth ramps, not piecewise bands: a hard hand-over between Chest and Spine
                # creases the tunic across the shoulder blades when the arms come forward.
                t = float(smoothstep(1.10, 1.30, y))
                grip = float(smoothstep(0.08, 0.18, abs(x)) * smoothstep(1.10, 1.28, y) * 0.35)
                put(i, [("Chest", t * (1 - grip)), ("Spine", (1 - t) * (1 - grip)),
                        (side + "Shoulder", grip)])
            elif y > 0.90:
                t = float(smoothstep(0.90, 1.10, y))
                put(i, [("Spine", t), ("Hips", 1 - t)])
            else:
                # Below the waist the cloth is the hem: it hands over to the spring bones so a squat
                # swings it, and keeps just enough pelvis weight that it cannot detach.
                t = float(smoothstep(0.90, 0.66, y))
                hem_bone = ("Hem_F1" if z >= 0 else "Hem_B1")
                put(i, [(hem_bone, 0.78 * t), ("Hips", 1 - 0.78 * t)])
        elif name.startswith("Trousers"):
            side = name[-1]
            up_leg = "LeftUpLeg" if side == "L" else "RightUpLeg"
            leg = "LeftLeg" if side == "L" else "RightLeg"
            if y > 1.00:
                put(i, [("Hips", 1.0)])
            elif y > 0.70:
                # One ramp from the thigh into the pelvis, wide enough that the crease hands over
                # gradually: a hard boundary at the hip joint is what let the front of the trouser
                # lag the thigh at the bottom of a deep squat.
                t = float(smoothstep(0.70, 1.00, y))
                put(i, [(up_leg, 1 - t), ("Hips", t)])
            elif y > 0.52:
                put(i, [(up_leg, 1.0)])
            elif y > 0.34:
                t = float(smoothstep(0.34, 0.54, y))
                put(i, [(up_leg, t), (leg, 1 - t)])
            else:
                put(i, [(leg, 1.0)])
        elif name == "Sash_Band":
            put(i, [("Hips", 1.0)])
        else:  # a sash tail: root -> tip down the three bones
            side = name[-1]
            t = min(1.0, max(0.0, (0.985 - y) / 0.39))
            seg = t * 3.0
            if seg < 1.0:
                put(i, [("Sash_%s1" % side, 1.0 - seg * 0.5), ("Hips", seg * 0.5)])
            elif seg < 2.0:
                u = seg - 1.0
                put(i, [("Sash_%s2" % side, u), ("Sash_%s1" % side, 1 - u)])
            else:
                u = min(1.0, seg - 2.0)
                put(i, [("Sash_%s3" % side, u), ("Sash_%s2" % side, 1 - u)])
    return joints, weights


# --------------------------------------------------------------------------- glb writing
def read_glb(path):
    data = open(path, "rb").read()
    length = struct.unpack("<I", data[12:16])[0]
    doc = json.loads(data[20:20 + length])
    binary = bytearray()
    offset = 20 + length
    while offset < len(data):
        chunk_len, chunk_type = struct.unpack("<II", data[offset:offset + 8])
        if chunk_type == 0x004E4942:
            binary = data[offset + 8:offset + 8 + chunk_len]
        offset += 8 + chunk_len
    return doc, bytes(binary)


def accessor_array(doc, binary, index):
    entry = doc["accessors"][index]
    view = doc["bufferViews"][entry["bufferView"]]
    components = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}[entry["type"]]
    dtype = {5126: np.float32, 5121: np.uint8, 5123: np.uint16, 5125: np.uint32}[entry["componentType"]]
    base = view.get("byteOffset", 0) + entry.get("byteOffset", 0)
    stride = view.get("byteStride", components * np.dtype(dtype).itemsize)
    rows = np.ndarray((entry["count"], components), dtype=dtype, buffer=binary,
                      offset=base, strides=(stride, np.dtype(dtype).itemsize))
    return np.array(rows)


def read_eyes(path):
    doc, binary = read_glb(path)
    mesh = next(m for m in doc["meshes"] if m["name"] == "Eyes")
    first = mesh["primitives"][0]["attributes"]
    positions = accessor_array(doc, binary, first["POSITION"]).astype(np.float32)
    normals = accessor_array(doc, binary, first["NORMAL"]).astype(np.float32)
    uv = accessor_array(doc, binary, first["TEXCOORD_0"]).astype(np.float32)
    joints = accessor_array(doc, binary, first["JOINTS_0"]).astype(np.uint8)
    weights = accessor_array(doc, binary, first["WEIGHTS_0"]).astype(np.float32)
    primitives = []
    for primitive in mesh["primitives"]:
        indices = accessor_array(doc, binary, primitive["indices"]).astype(np.int64).reshape(-1)
        material = doc["materials"][primitive["material"]]["name"]
        primitives.append((material, indices))
    return positions, normals, uv, joints, weights, primitives


def write_glb(doc, buf, path):
    gltf_bytes = json.dumps(doc, separators=(",", ":")).encode()
    while len(gltf_bytes) % 4:
        gltf_bytes += b" "
    total = 12 + 8 + len(gltf_bytes) + 8 + len(buf.data)
    with open(path, "wb") as handle:
        handle.write(struct.pack("<III", 0x46546C67, 2, total))
        handle.write(struct.pack("<II", len(gltf_bytes), 0x4E4F534A))
        handle.write(gltf_bytes)
        handle.write(struct.pack("<II", len(buf.data), 0x004E4942))
        handle.write(bytes(buf.data))
    return total


def add_png(buf, image):
    return buf.add(np.frombuffer(image, dtype=np.uint8), 5121, "SCALAR", len(image))


def build_body(npz, textures, out_path):
    positions = npz["positions"].astype(np.float32)
    normals = npz["normals"].astype(np.float32)
    uv = npz["uv"].astype(np.float32)
    faces = npz["faces"].astype(np.int64)
    weights = npz["weights"].astype(np.float64)
    targets = npz["targets"].astype(np.float32)
    morph_names = [str(x) for x in npz["morph_names"]]
    names = list(npz["bone_names"])
    assert names == [b[0] for b in BONES], "bone order drifted from the contract"
    # The hand-overs diffuse over the welded surface: the neck/head junction, the groin, the
    # ankles and toes and the spine's midline all step as hard as the deltoid did.
    weights = smooth_weights(weights, faces, positions)
    # The trunk's own hand-over: 26 degrees of pelvis tilt have to land on the whole back, not on
    # one edge between `Spine` and `Chest` (see `trunk_resmooth`).
    weights = trunk_resmooth(weights, faces, positions, names,
                             np.array([joint_positions(BONES)[n] for n in names]))

    buf = Buffer()
    remap = np.array([SKIN_JOINTS.index(n) for n in names])
    order = np.argsort(-weights, axis=1)[:, :4]
    trimmed = np.zeros((len(positions), 4))
    joints = np.zeros((len(positions), 4), np.uint8)
    for k in range(4):
        joints[:, k] = remap[order[:, k]]
        trimmed[:, k] = np.take_along_axis(weights, order[:, k:k + 1], axis=1)[:, 0]
    trimmed /= trimmed.sum(axis=1, keepdims=True)

    tangent, handedness = tangents_from_uv(positions, normals, uv, faces)
    attributes = {
        "POSITION": buf.add(positions, 5126, "VEC3", len(positions), 34962,
                            positions.min(axis=0), positions.max(axis=0)),
        "NORMAL": buf.add(normals, 5126, "VEC3", len(positions), 34962),
        "TEXCOORD_0": buf.add(uv, 5126, "VEC2", len(positions), 34962),
        "TANGENT": buf.add(np.column_stack([tangent, handedness]).astype(np.float32),
                           5126, "VEC4", len(positions), 34962),
        "JOINTS_0": buf.add(joints, 5121, "VEC4", len(positions), 34962),
        "WEIGHTS_0": buf.add(trimmed.astype(np.float32), 5126, "VEC4", len(positions), 34962),
    }
    # uint16 where it fits: the shipped body's index bytes stay comparable with this one.
    index_type = np.uint16 if len(positions) < 65536 else np.uint32
    index_component = 5123 if index_type is np.uint16 else 5125
    indices = buf.add(faces.reshape(-1).astype(index_type), index_component, "SCALAR", faces.size, 34963)
    target_list = []
    for k in range(len(morph_names)):
        delta = targets[k].astype(np.float32)
        target_list.append({"POSITION": buf.add(delta, 5126, "VEC3", len(positions), 34962,
                                                delta.min(axis=0), delta.max(axis=0))})

    albedo, normal_map, rough_gray, stone = textures
    image_accessors = [add_png(buf, png_bytes(albedo)),
                       add_png(buf, png_bytes(normal_map)),
                       add_png(buf, png_bytes(rough_gray, gray=True)),
                       add_png(buf, png_bytes(stone))]

    offsets = {}
    pos_of = joint_positions(BONES)
    for name in SKIN_ORDER:
        offsets[name] = pos_of[name]
    for name, parent, offset in CLOTH_BONES:
        base = offsets[parent]
        offsets[name] = (base[0] + offset[0], base[1] + offset[1], base[2] + offset[2])
    # The stationary root: at the asset's origin, outside the pelvis subtree, so the retargeter's walk
    # never moves it and the floor keeps its authored height through every squat.
    offsets[GROUND_BONE] = (0.0, 0.0, 0.0)

    parent_of = {b[0]: b[1] for b in BONES}
    parent_of.update({b[0]: b[1] for b in CLOTH_BONES})
    parent_of[GROUND_BONE] = None

    nodes, index_of = [], {}
    nodes.append({"name": "Armature"})
    by_name = {}
    for name in SKIN_JOINTS:
        parent = parent_of[name]
        local = offsets[name] if parent is None else tuple(
            offsets[name][i] - offsets[parent][i] for i in range(3))
        node = {"name": name, "translation": [float(v) for v in local]}
        nodes.append(node)
        by_name[name] = len(nodes) - 1
    for name in SKIN_JOINTS:
        parent = parent_of[name]
        if parent is None:
            nodes[0].setdefault("children", []).append(by_name[name])
        else:
            nodes[by_name[parent]].setdefault("children", []).append(by_name[name])

    mesh_node = len(nodes)
    nodes.append({"name": "HumanoidMesh", "mesh": 0, "skin": 0})

    ibm = []
    for name in SKIN_JOINTS:
        x, y, z = offsets[name]
        ibm.extend([1.0, 0, 0, 0, 0, 1.0, 0, 0, 0, 0, 1.0, 0, -x, -y, -z, 1.0])
    ibm_accessor = buf.add(np.array(ibm, np.float32), 5126, "MAT4", len(SKIN_JOINTS))

    # The floor rides the body's mesh: a primitive, never a second entity, and every morph target is
    # declared so gltfio sees one target count across the renderable.
    floor_v, floor_n, floor_uv, floor_t, floor_j, floor_w, floor_i = build_floor()
    floor_attributes = {
        "POSITION": buf.add(floor_v, 5126, "VEC3", len(floor_v), 34962,
                            floor_v.min(axis=0), floor_v.max(axis=0)),
        "NORMAL": buf.add(floor_n, 5126, "VEC3", len(floor_n), 34962),
        "TEXCOORD_0": buf.add(floor_uv, 5126, "VEC2", len(floor_uv), 34962),
        "TANGENT": buf.add(floor_t, 5126, "VEC4", len(floor_t), 34962),
        "JOINTS_0": buf.add(floor_j, 5121, "VEC4", len(floor_j), 34962),
        "WEIGHTS_0": buf.add(floor_w, 5126, "VEC4", len(floor_w), 34962),
    }
    floor_indices = buf.add(floor_i, 5123, "SCALAR", floor_i.size, 34963)
    floor_targets = []
    for _ in range(len(morph_names)):
        delta = np.zeros((len(floor_v), 3), np.float32)
        floor_targets.append({"POSITION": buf.add(delta, 5126, "VEC3", len(floor_v), 34962,
                                                 delta.min(axis=0), delta.max(axis=0))})

    while len(buf.data) % 4:
        buf.data.append(0)

    doc = {
        "asset": {"version": "2.0",
                  "generator": "monk-fitness mpfb monk generator (MPFB2 base mesh, 52 rig joints + 10 cloth bones + ground)",
                  "copyright": "MPFB2/MakeHuman CC0 base mesh and CC0 skin masks; generated for the Monk Fitness runtime."},
        "scene": 0,
        "scenes": [{"name": "Humanoid", "nodes": [0, mesh_node]}],
        "nodes": nodes,
        "skins": [{"name": "MonkSkin", "joints": [by_name[n] for n in SKIN_JOINTS],
                   "inverseBindMatrices": ibm_accessor, "skeleton": by_name["Hips"]}],
        "meshes": [{"name": "HumanoidBody", "weights": [0.0] * len(morph_names),
                    "extras": {"targetNames": morph_names},
                    "primitives": [
                        {"attributes": attributes, "indices": indices,
                         "material": 0, "mode": 4, "targets": target_list},
                        {"attributes": floor_attributes, "indices": floor_indices,
                         "material": 1, "mode": 4, "targets": floor_targets},
                    ]}],
        "materials": [{
            "name": "Skin",
            "pbrMetallicRoughness": {
                "baseColorTexture": {"index": 0},
                "metallicRoughnessTexture": {"index": 2},
                "metallicFactor": APPAREL_METALLIC,
                "roughnessFactor": SKIN_ROUGHNESS,
            },
            "normalTexture": {"index": 1},
        }, {
            "name": "Ground",
            "pbrMetallicRoughness": {
                "baseColorTexture": {"index": 3},
                "metallicFactor": 0.0,
                "roughnessFactor": 0.92,
            },
        }],
        "textures": [{"sampler": 0, "source": i} for i in range(4)],
        "samplers": [{"magFilter": 9729, "minFilter": 9987, "wrapS": 10497, "wrapT": 10497}],
        "images": [{"bufferView": image_accessors[i], "mimeType": "image/png"} for i in range(4)],
        "accessors": buf.accessors,
        "bufferViews": buf.views,
        "buffers": [{"byteLength": len(buf.data)}],
    }
    return write_glb(doc, buf, out_path), len(SKIN_JOINTS)


def build_appearance(robe_parts, eyes, textures, morph_names, body, out_path):
    linen_albedo, linen_normal, linen_rough, iris = textures
    buf = Buffer()
    meshes = []

    eyes_positions, eyes_normals, eyes_uv, eyes_joints, eyes_weights, eye_primitives = eyes
    eye_tangent, eye_handed = tangents_from_uv(eyes_positions, eyes_normals, eyes_uv,
                                               eye_primitives[0][1].reshape(-1, 3))
    eye_attributes = {
        "POSITION": buf.add(eyes_positions, 5126, "VEC3", len(eyes_positions), 34962,
                            eyes_positions.min(axis=0), eyes_positions.max(axis=0)),
        "NORMAL": buf.add(eyes_normals, 5126, "VEC3", len(eyes_positions), 34962),
        "TEXCOORD_0": buf.add(eyes_uv, 5126, "VEC2", len(eyes_positions), 34962),
        "TANGENT": buf.add(np.column_stack([eye_tangent, eye_handed]).astype(np.float32),
                           5126, "VEC4", len(eyes_positions), 34962),
        "JOINTS_0": buf.add(eyes_joints, 5121, "VEC4", len(eyes_positions), 34962),
        "WEIGHTS_0": buf.add(eyes_weights, 5126, "VEC4", len(eyes_positions), 34962),
    }
    # One primitive: the wardrobe draws a cornea as an opaque clear-coat shell, which over an iris
    # reads as a blank white eye. The iris texture carries the gloss instead.
    all_indices = np.concatenate([indices for _, indices in eye_primitives])
    acc = buf.add(all_indices.astype(np.uint32), 5125, "SCALAR", all_indices.size, 34963)
    eye_prims = [{"attributes": eye_attributes, "indices": acc, "material": 0, "mode": 4}]
    eye_targets = []
    for deltas in morph_deltas_for(eyes_positions, body):
        eye_targets.append({"POSITION": buf.add(deltas, 5126, "VEC3", len(eyes_positions), 34962,
                                                deltas.min(axis=0), deltas.max(axis=0))})
    for primitive in eye_prims:
        primitive["targets"] = eye_targets
    meshes.append({"name": "Eyes", "weights": [0.0] * len(morph_names),
                   "extras": {"targetNames": morph_names},
                   "primitives": eye_prims})

    joint_index = {name: i for i, name in enumerate(SKIN_JOINTS)}
    merged = {"vertices": [], "normals": [], "faces": [], "uvs": [], "joints": [], "weights": [],
              "colours": []}
    ranges = {}
    base = 0
    for name, part in robe_parts.items():
        vertices, normals, faces, uvs = part[:4]
        if len(part) > 4:
            joints, weights = part[4], part[5]
        else:
            joints, weights = robe_weights(name, vertices, joint_index)
        tint = np.array(GARMENT_TINTS.get(name, (1.0, 1.0, 1.0, 1.0)), np.float32)
        merged["vertices"].append(vertices)
        merged["normals"].append(normals)
        merged["uvs"].append(uvs)
        merged["faces"].append(faces + base)
        merged["joints"].append(joints)
        merged["weights"].append(weights)
        merged["colours"].append(np.tile(tint, (len(vertices), 1)))
        ranges[name] = [base, len(vertices)]
        base += len(vertices)
    garment = (np.concatenate(merged["vertices"]), np.concatenate(merged["normals"]),
               np.concatenate(merged["faces"]), np.concatenate(merged["uvs"]),
               np.concatenate(merged["joints"]), np.concatenate(merged["weights"]),
               np.concatenate(merged["colours"]))
    for name, (vertices, normals, faces, uvs, joints, weights, colours) in (
            ("Apparel_ShaolinRobe", garment),):
        tangent, handed = tangents_from_uv(vertices.astype(np.float32), normals.astype(np.float32),
                                           uvs.astype(np.float32), faces)
        colour_accessor = buf.add(
            np.clip(colours * 255.0 + 0.5, 0, 255).astype(np.uint8),
            5121, "VEC4", len(vertices), 34962
        )
        buf.accessors[colour_accessor]["normalized"] = True
        attributes = {
            "POSITION": buf.add(vertices.astype(np.float32), 5126, "VEC3", len(vertices), 34962,
                                vertices.min(axis=0), vertices.max(axis=0)),
            "NORMAL": buf.add(normals.astype(np.float32), 5126, "VEC3", len(vertices), 34962),
            "TEXCOORD_0": buf.add(uvs.astype(np.float32), 5126, "VEC2", len(vertices), 34962),
            "TANGENT": buf.add(np.column_stack([tangent, handed]).astype(np.float32),
                               5126, "VEC4", len(vertices), 34962),
            "JOINTS_0": buf.add(joints, 5121, "VEC4", len(vertices), 34962),
            "WEIGHTS_0": buf.add(weights, 5126, "VEC4", len(vertices), 34962),
            "COLOR_0": colour_accessor,
        }
        indices = buf.add(faces.reshape(-1).astype(np.uint32), 5125, "SCALAR", faces.size, 34963)
        garment_targets = []
        for deltas in morph_deltas_for(vertices, body):
            acc = buf.add(deltas, 5126, "VEC3", len(vertices), 34962,
                          deltas.min(axis=0), deltas.max(axis=0))
            garment_targets.append({"POSITION": acc})
        meshes.append({"name": name, "weights": [0.0] * len(morph_names),
                       "extras": {"targetNames": morph_names, "parts": ranges},
                       "primitives": [{"attributes": attributes, "indices": indices,
                                       "material": 2, "mode": 4, "targets": garment_targets}]})

    offsets = {}
    pos_of = joint_positions(BONES)
    for name in SKIN_ORDER:
        offsets[name] = pos_of[name]
    for name, parent, offset in CLOTH_BONES:
        base = offsets[parent]
        offsets[name] = (base[0] + offset[0], base[1] + offset[1], base[2] + offset[2])
    offsets[GROUND_BONE] = (0.0, 0.0, 0.0)
    parent_of = {b[0]: b[1] for b in BONES}
    parent_of.update({b[0]: b[1] for b in CLOTH_BONES})
    parent_of[GROUND_BONE] = None

    nodes = [{"name": "Armature"}]
    by_name = {}
    for name in SKIN_JOINTS:
        parent = parent_of[name]
        local = offsets[name] if parent is None else tuple(
            offsets[name][i] - offsets[parent][i] for i in range(3))
        nodes.append({"name": name, "translation": [float(v) for v in local]})
        by_name[name] = len(nodes) - 1
    for name in SKIN_JOINTS:
        parent = parent_of[name]
        if parent is None:
            nodes[0].setdefault("children", []).append(by_name[name])
        else:
            nodes[by_name[parent]].setdefault("children", []).append(by_name[name])
    for index, mesh in enumerate(meshes):
        nodes.append({"name": mesh["name"], "mesh": index, "skin": 0})

    ibm = []
    for name in SKIN_JOINTS:
        x, y, z = offsets[name]
        ibm.extend([1.0, 0, 0, 0, 0, 1.0, 0, 0, 0, 0, 1.0, 0, -x, -y, -z, 1.0])
    ibm_accessor = buf.add(np.array(ibm, np.float32), 5126, "MAT4", len(SKIN_JOINTS))

    images = [add_png(buf, png_bytes(iris)), add_png(buf, png_bytes(linen_albedo)),
              add_png(buf, png_bytes(linen_normal)), add_png(buf, png_bytes(linen_rough, gray=True))]
    while len(buf.data) % 4:
        buf.data.append(0)

    doc = {
        "asset": {"version": "2.0",
                  "generator": "monk-fitness shaolin robe generator (lofted from the MPFB body sections)",
                  "copyright": "MPFB2/MakeHuman CC0 eye mesh; robe geometry and linen maps generated for the Monk Fitness runtime."},
        "scene": 0,
        "scenes": [{"name": "MonkWardrobe", "nodes": [0] + [len(nodes) - len(meshes) + i for i in range(len(meshes))]}],
        "nodes": nodes,
        "skins": [{"name": "MonkSkin", "joints": [by_name[n] for n in SKIN_JOINTS],
                   "inverseBindMatrices": ibm_accessor, "skeleton": by_name["Hips"]}],
        "meshes": meshes,
        "materials": [
            {"name": "Eye", "pbrMetallicRoughness": {"baseColorTexture": {"index": 0},
                                                     "metallicFactor": 0.0, "roughnessFactor": 0.28}},
            {"name": "Cornea", "pbrMetallicRoughness": {"baseColorFactor": [0.96, 0.96, 0.97, 1.0],
                                                        "metallicFactor": 0.0, "roughnessFactor": 0.06},
             "extensions": {"KHR_materials_clearcoat": {"clearCoatFactor": 1.0}}},
            {"name": "Apparel", "pbrMetallicRoughness": {"baseColorTexture": {"index": 1},
                                                         "metallicRoughnessTexture": {"index": 3},
                                                         "metallicFactor": APPAREL_METALLIC,
                                                         "roughnessFactor": APPAREL_ROUGHNESS},
             "normalTexture": {"index": 2},
             "extensions": {"KHR_materials_sheen": {
                 "sheenColorFactor": SHEEN["color"],
                 "sheenRoughnessFactor": SHEEN_ROUGHNESS}}},
        ],
        "textures": [{"sampler": 0, "source": i} for i in range(4)],
        "samplers": [{"magFilter": 9729, "minFilter": 9987, "wrapS": 10497, "wrapT": 10497}],
        "images": [{"bufferView": a, "mimeType": "image/png"} for a in images],
        "extensionsUsed": ["KHR_materials_clearcoat", "KHR_materials_sheen"],
        "accessors": buf.accessors,
        "bufferViews": buf.views,
        "buffers": [{"byteLength": len(buf.data)}],
    }
    return write_glb(doc, buf, out_path)


def main():
    # Blender passes its own arguments before `--`; CPython passes only ours.
    argv = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else None
    ap = argparse.ArgumentParser()
    ap.add_argument("--body-npz", required=True)
    ap.add_argument("--garment-npz", required=True)
    ap.add_argument("--masks", required=True)
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--eyes-from", default=os.path.join(
        REPO, "app", "src", "main", "assets", "characters", "appearance_athletic.glb"))
    ap.add_argument("--report", required=True)
    ap.add_argument("--appearance-only", action="store_true",
                    help="rebuild appearance_monk.glb alone; the body GLB and its baked skin maps "
                         "are untouched, so the bind vertices and the muscle containment survive")
    args = ap.parse_args(argv)

    npz = np.load(args.body_npz, allow_pickle=True)
    masks = np.load(args.masks, allow_pickle=True)

    eyes_positions, eyes_normals, eyes_uv, eyes_joints, eyes_weights, eye_primitives = read_eyes(args.eyes_from)
    npz = dict(npz)
    centres = []
    for sign in (1.0, -1.0):
        side = eyes_positions[:, 0] * sign > 0
        centres.append(eyes_positions[side].mean(axis=0))
    npz["eye_centres"] = np.array(centres)
    # Re-cut the eyes' UVs to the spherical chart the iris texture is authored in.
    left_uv, _ = sphere_uv(eyes_positions, centres[0])
    right_uv, _ = sphere_uv(eyes_positions, centres[1])
    eyes_uv = np.where((eyes_positions[:, :1] > 0), left_uv, right_uv).astype(np.float32)

    iris = build_eye_texture()
    linen = build_linen_textures()
    stone = build_stone_texture()

    robe = load_garment(args.garment_npz)

    os.makedirs(args.out_dir, exist_ok=True)
    body_path = os.path.join(args.out_dir, "humanoid_monk.glb")
    appearance_path = os.path.join(args.out_dir, "appearance_monk.glb")
    if args.appearance_only:
        albedo = np.zeros((1, 1, 3), np.uint8)
        body_bytes, joint_count = 0, len(SKIN_JOINTS)
    else:
        albedo, normal_map, rough_gray, covered = build_skin_textures(npz, masks)
        body_bytes, joint_count = build_body(npz, (albedo, normal_map, rough_gray, stone), body_path)
    appearance_bytes = build_appearance(robe, (eyes_positions, eyes_normals, eyes_uv, eyes_joints,
                                               eyes_weights, eye_primitives),
                                        (linen[0], linen[1], linen[2], iris),
                                        [str(x) for x in npz["morph_names"]], npz, appearance_path)

    report = {
        "body": {"bytes": body_bytes, "joints": joint_count, "ground": GROUND_BONE,
                 "floor_half_extent_m": FLOOR_HALF_EXTENT},
        "appearance": {"bytes": appearance_bytes,
                       "parts": {name: int(len(part[0])) for name, part in robe.items()}},
        "textures": {"skin": int(albedo.nbytes), "linen": int(linen[0].nbytes),
                     "stone": int(stone.nbytes)},
    }
    with open(args.report, "w") as handle:
        json.dump(report, handle, indent=1)
    print("REPORT " + json.dumps(report))


if __name__ == "__main__":
    main()
