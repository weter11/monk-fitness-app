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

from export_glb import BONES, SKIN_ORDER, Buffer, joint_positions  # noqa: E402
from export_appearance import tangents_from_uv  # noqa: E402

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

    albedo = srgb(np.clip(tone, 0, 1))
    albedo[~covered] = np.array([200, 160, 140], np.uint8)

    # Pore relief: two noise octaves at texel scale plus a fine wrinkle field on the whole body.
    pores = smooth_noise((normal_size, normal_size), 3.0, rng, 2) - 0.5
    fine = smooth_noise((normal_size, normal_size), 5.0, rng, 2) - 0.5
    height = 0.6 * pores + 0.4 * fine
    gy, gx = np.gradient(height * 0.7)
    length = np.sqrt(gx * gx + gy * gy + 1.0)
    normal = np.stack([-gx / length, -gy / length, 1.0 / length], axis=-1)
    normal_rgb = srgb(normal * 0.5 + 0.5)

    rough_small = smooth_noise((rough_size, rough_size), 48, rng, 2)
    roughness = 0.56 + 0.06 * (rough_small - 0.5)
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
    # 32 threads across the tile: one tile is five centimetres, so a thread is ~1.5 mm.
    threads = 32.0
    warp = np.sin(2 * math.pi * xx * threads / size)
    weft = np.sin(2 * math.pi * yy * threads / size)
    over = ((np.floor(xx * threads / size) + np.floor(yy * threads / size)) % 2.0) * 2.0 - 1.0
    height = 0.55 * warp * over + 0.55 * weft * -over
    rng = np.random.default_rng(31)
    slub = smooth_noise((size, size), 6, rng, 3) - 0.5
    height += 0.35 * slub
    gy, gx = np.gradient(height * 3.0)
    length = np.sqrt(gx * gx + gy * gy + 1.0)
    normal = np.stack([-gx / length, -gy / length, 1.0 / length], axis=-1)

    dye = np.array([0.285, 0.300, 0.360], np.float32)       # indigo, the training tunic's colour
    bath = smooth_noise((size, size), 40, rng, 3)[..., None]
    tone = dye * (0.86 + 0.30 * bath)
    tone *= (0.92 + 0.16 * (height[..., None] * 0.5 + 0.5))
    albedo = srgb(np.clip(tone, 0, 1))

    roughness = np.clip(0.80 + 0.10 * (smooth_noise((size, size), 24, rng, 2) - 0.5) +
                        0.06 * (height * 0.5), 0, 1)
    return albedo, srgb(normal * 0.5 + 0.5), srgb(roughness)[..., None]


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


def normals_of(vertices, faces):
    normals = np.zeros_like(vertices, dtype=np.float64)
    tri = vertices[faces]
    face_normals = np.cross(tri[:, 1] - tri[:, 0], tri[:, 2] - tri[:, 0])
    for corner in range(3):
        np.add.at(normals, faces[:, corner], face_normals)
    normals /= np.maximum(np.linalg.norm(normals, axis=1, keepdims=True), 1e-9)
    return normals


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
    normals = normals_of(vertices, faces)
    # A ring lofted the other way round puts every face inward and the garment draws as a hole.
    centre = vertices.mean(axis=0)
    if float(((vertices - centre) * normals).sum()) < 0.0:
        faces = faces[:, ::-1].copy()
        normals = normals_of(vertices, faces)
    return vertices, normals, faces, np.array(uvs, np.float64).reshape(-1, 2)


def ring_at(centre, radii, angles, axes):
    a_axis, b_axis = axes
    return np.array([centre + a_axis * math.cos(t) * radii[0] + b_axis * math.sin(t) * radii[1]
                     for t in angles])


def build_robe(npz):
    positions = npz["positions"].astype(np.float64)
    parts = {}

    angles = np.linspace(0.0, 2 * math.pi, 24, endpoint=False)
    axes = (np.array([1.0, 0, 0]), np.array([0, 0, 1.0]))

    # ---- tunic: a loose vest over the shoulders, flaring to mid-thigh
    #
    # The profile is the body's own anatomy with a clearance, sampled off this mesh: measuring a band
    # instead (biggest lateral gap = the torso) reads the arms whenever the gap is the local maximum,
    # which is what made the first tunic a barrel around the elbows.
    hem, shoulder = 0.735, 1.452
    # Measured off the torso alone: a band's widest point among vertices inside |x| < 0.16 is the
    # chest, not the arm that hangs beside it, and the depth is measured where the spine is.
    profile = []
    for knot in (0.735, 0.880, 1.000, 1.100, 1.250, 1.350, 1.420, 1.452):
        window = positions[np.abs(positions[:, 1] - knot) < 0.025]
        torso = window[np.abs(window[:, 0]) < 0.165]
        if len(torso) < 20:
            torso = window
        half_width = float(np.percentile(np.abs(torso[:, 0]), 97)) if len(torso) else 0.14
        half_depth = float(np.percentile(np.abs(torso[:, 2]), 97)) if len(torso) else 0.10
        clearance = 0.034 if knot < 1.30 else 0.026
        profile.append((knot, half_width + clearance, half_depth + clearance))
    # The skirt has to be deeper than the trouser legs it covers: a window measured between the
    # shoulders and the hem reads the torso, and the legs are what set the depth down there.
    profile = [
        (knot, half_width, max(half_depth, 0.146) if knot <= 0.90 else half_depth)
        for (knot, half_width, half_depth) in profile
    ]
    count = 20
    rings = []
    for i in range(count):
        t = i / (count - 1)
        y = hem + (shoulder - hem) * t
        a, b = profile_at(profile, y)
        rings.append(ring_at(np.array([0.0, y, 0.004]), (a, b), angles, axes))
    rings = np.array(rings)
    # Armholes: the top edge dips at the sides and stays high at the front and back, so the tunic
    # reads as sleeveless instead of swallowing the deltoids.
    for i in range(count - 4, count):
        blend = (i - (count - 5)) / 4.0
        for k, angle in enumerate(angles):
            dip = 1.315 + 0.13 * (1.0 - abs(math.cos(angle)) ** 2.5)
            uniform = hem + (shoulder - hem) * (i / (count - 1))
            rings[i, k, 1] = uniform + (dip - uniform) * blend
    tunic = loft(rings, True, 1.35, 0.10)

    # ---- trousers: one tapered tube per leg, off the leg's own measured radius
    #
    # The axis is the middle of the leg's own x extent, not the median of a window: the median sits on
    # the outer side of the leg, which pushed each tube 40 mm past the tunic and left the tube's open
    # top edge exposed under the sash. The waist reaches to 1.010, inside the sash band, so the top edge
    # is under the wrap and the hem of the tunic covers the hip.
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
            # midline: a tube whose inner wall passes x = 0 draws through the other leg.
            half_x = min(0.090, 0.5 * float(window[:, 0].max() - window[:, 0].min()))
            half_z = min(0.105, 0.5 * float(window[:, 2].max() - window[:, 2].min()))
            knots.append((y, min(half_x, axis_x - 0.008), half_z))
        knots.sort(key=lambda k: k[0])
        rings = []
        steps = 15
        waist_top = 1.010
        for i in range(steps):
            y = waist_top - (waist_top - 0.070) * i / (steps - 1)
            a, b = profile_at(knots, y)
            t = i / (steps - 1)
            clearance = 0.020 + 0.026 * max(0.0, (0.905 - y) / 0.835)
            if y > 0.905:
                # The waistband folds in to sit inside the sash rather than flaring over it.
                fold = min(1.0, (y - 0.905) / 0.050)
                a = a * (1.0 - fold) + 0.066 * fold
                b = b * (1.0 - fold) + 0.086 * fold
            rings.append(ring_at(np.array([axis_x, y, 0.0]), (a + clearance, b + clearance), angles, axes))
        parts["Trousers_" + side] = loft(rings, True, 0.62, 0.095)

    # ---- sash: a banded wrap over the tunic, then two hanging ends
    # The band starts below the tunic's waist knot so it visibly overlaps the trouser waist it covers.
    sash_rings = []
    for i in range(6):
        y = 0.955 + 0.030 * i
        a, b = profile_at(profile, y)
        sash_rings.append(ring_at(np.array([0.0, y, 0.004]),
                                  (a + 0.010 + 0.002 * i, b + 0.014 + 0.002 * i), angles, axes))
    parts["Sash_Band"] = loft(sash_rings, True, 1.2, 0.03)

    for side, sign in (("L", 1.0), ("R", -1.0)):
        theta = 0.40 * sign
        a, b = profile_at(profile, 1.00)
        base = np.array([math.sin(theta) * a * 0.62, 0.985, math.cos(theta) * b])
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
        normals = normals_of(vertices, faces)
        radial = vertices.copy()
        radial[:, 1] = 0.0
        if float((radial * normals).sum()) < 0.0:
            faces = faces[:, ::-1].copy()
            normals = normals_of(vertices, faces)
        parts["Sash_Tail_" + side] = (vertices, normals, faces, np.array(uvs).reshape(-1, 2))

    parts["Tunic"] = tunic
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
            hem = 0.60
            if y > 1.30:
                put(i, [("Chest", 1.0)])
            elif y > 1.12:
                t = (y - 1.12) / 0.18
                put(i, [("Chest", t), ("Spine", 1 - t)])
            elif y > 0.96:
                t = (y - 0.96) / 0.16
                put(i, [("Spine", t), ("Hips", 1 - t)])
            else:
                # Below the waist the cloth is the hem: it hands over to the spring bones so a squat
                # swings it, and keeps just enough pelvis weight that it cannot detach.
                t = min(1.0, (0.96 - y) / 0.20)
                hem_bone = ("Hem_F1" if z >= 0 else "Hem_B1")
                put(i, [(hem_bone, 0.85 * t), ("Hips", 1 - 0.85 * t)])
        elif name.startswith("Trousers"):
            side = name[-1]
            if y > 0.90:
                put(i, [("Hips", 1.0)])
            elif y > 0.72:
                t = (0.90 - y) / 0.18
                put(i, [("LeftUpLeg" if side == "L" else "RightUpLeg", t), ("Hips", 1 - t)])
            elif y > 0.46:
                put(i, [("LeftUpLeg" if side == "L" else "RightUpLeg", 1.0)])
            elif y > 0.35:
                t = (0.46 - y) / 0.11
                put(i, [("LeftLeg" if side == "L" else "RightLeg", t),
                        ("LeftUpLeg" if side == "L" else "RightUpLeg", 1 - t)])
            else:
                put(i, [("LeftLeg" if side == "L" else "RightLeg", 1.0)])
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
    pos_of = joint_positions()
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
                "metallicFactor": 0.0,
                "roughnessFactor": 1.0,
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
    merged = {"vertices": [], "normals": [], "faces": [], "uvs": [], "joints": [], "weights": []}
    ranges = {}
    base = 0
    for name, (vertices, normals, faces, uvs) in robe_parts.items():
        joints, weights = robe_weights(name, vertices, joint_index)
        merged["vertices"].append(vertices)
        merged["normals"].append(normals)
        merged["uvs"].append(uvs)
        merged["faces"].append(faces + base)
        merged["joints"].append(joints)
        merged["weights"].append(weights)
        ranges[name] = [base, len(vertices)]
        base += len(vertices)
    garment = (np.concatenate(merged["vertices"]), np.concatenate(merged["normals"]),
               np.concatenate(merged["faces"]), np.concatenate(merged["uvs"]),
               np.concatenate(merged["joints"]), np.concatenate(merged["weights"]))
    for name, (vertices, normals, faces, uvs, joints, weights) in (
            ("Apparel_ShaolinRobe", garment),):
        tangent, handed = tangents_from_uv(vertices.astype(np.float32), normals.astype(np.float32),
                                           uvs.astype(np.float32), faces)
        attributes = {
            "POSITION": buf.add(vertices.astype(np.float32), 5126, "VEC3", len(vertices), 34962,
                                vertices.min(axis=0), vertices.max(axis=0)),
            "NORMAL": buf.add(normals.astype(np.float32), 5126, "VEC3", len(vertices), 34962),
            "TEXCOORD_0": buf.add(uvs.astype(np.float32), 5126, "VEC2", len(vertices), 34962),
            "TANGENT": buf.add(np.column_stack([tangent, handed]).astype(np.float32),
                               5126, "VEC4", len(vertices), 34962),
            "JOINTS_0": buf.add(joints, 5121, "VEC4", len(vertices), 34962),
            "WEIGHTS_0": buf.add(weights, 5126, "VEC4", len(vertices), 34962),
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
    pos_of = joint_positions()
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
                                                         "metallicFactor": 0.0, "roughnessFactor": 1.0},
             "normalTexture": {"index": 2}},
        ],
        "textures": [{"sampler": 0, "source": i} for i in range(4)],
        "samplers": [{"magFilter": 9729, "minFilter": 9987, "wrapS": 10497, "wrapT": 10497}],
        "images": [{"bufferView": a, "mimeType": "image/png"} for a in images],
        "extensionsUsed": ["KHR_materials_clearcoat"],
        "accessors": buf.accessors,
        "bufferViews": buf.views,
        "buffers": [{"byteLength": len(buf.data)}],
    }
    return write_glb(doc, buf, out_path)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--body-npz", required=True)
    ap.add_argument("--masks", required=True)
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--eyes-from", default=os.path.join(
        REPO, "app", "src", "main", "assets", "characters", "appearance_athletic.glb"))
    ap.add_argument("--report", required=True)
    args = ap.parse_args()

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

    albedo, normal_map, rough_gray, covered = build_skin_textures(npz, masks)
    iris = build_eye_texture()
    linen = build_linen_textures()
    stone = build_stone_texture()

    robe = build_robe(npz)

    os.makedirs(args.out_dir, exist_ok=True)
    body_path = os.path.join(args.out_dir, "humanoid_monk.glb")
    appearance_path = os.path.join(args.out_dir, "appearance_monk.glb")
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
