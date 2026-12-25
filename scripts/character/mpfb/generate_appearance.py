#!/usr/bin/env python3
"""Build the appearance parts (eyes, three haircuts, one merged garment set) on the MPFB body.

The parts are MakeHuman's own CC0 assets, loaded through MPFB's MHCLO loader so they are fitted to
the same base mesh the body came from, then carried through the identical pose change and joint
offsets the body got. A part that skipped those steps would keep the A-pose's arm and hip positions
while the body moved, which is how a garment ends up hanging off a shoulder.

The garment is a real `.mhclo` asset, not a shell cut out of the body: the bra and the shorts are
authored cloth with their own hems and edge flow, and MPFB's own fitting puts them on the body.

    blender --background --factory-startup --python scripts/character/mpfb/generate_appearance.py -- \
        --gender female --out /tmp/female_appearance.npz --report /tmp/fa.json

`--out` is an intermediate that `export_appearance.py` reads; point it at a temporary path, never at
`app/src/main/assets`, or the APK will package it.
"""

import argparse
import json
import os
import struct
import sys

import bpy
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import generate_body as gb  # noqa: E402
from knit_texture import atlas_uv  # noqa: E402
from export_glb import smooth_weights  # noqa: E402
from character_constants import (STANDING_ABDUCTION_DEGREES,  # noqa: E402
                                 TOE_OUT_DEGREES, APPAREL_ROUGHNESS)

PARTS = [
    ("Eyes", "eyes/high-poly/high-poly.mhclo", "Eye"),
    ("Hair_ShortCrop", "hair/short02/short02.mhclo", "Hair"),
    ("Hair_HighPonytail", "hair/ponytail01/ponytail01.mhclo", "Hair"),
    ("Hair_BobCut", "hair/bob01/bob01.mhclo", "Hair"),
]

# The clothes, by gender: a bare torso for the male, a bra over the same shorts for the female. Both
# files are CC0 from the MakeHuman asset repository and are fetched by
# `scripts/character/mpfb/fetch_cc0_garments.py`, which records the URL and sha256 of each.
GARMENTS = {
    "male": (("shorts", "jeanshorts/jeanshorts.mhclo"),),
    "female": (("bra", "sportsbra01/sportsbra01.mhclo"),
               ("shorts", "jeanshorts/jeanshorts.mhclo")),
}
GARMENT_ROOT = os.path.join(HERE, "cc0")
# One merged mesh per body: the two pieces become one renderable, which is the count the scene
# budget was written for (body 1 + muscles 2 + eyes 1 + hair 1 + garment 1 = 6).
GARMENT_BUDGET = 3000
# The strapless bandeau is the bra asset cut at the top of the bust band: below the Chest joint
# (1.4351 m) and clear of the shoulders, leaving the midriff above the shorts.
BANDEAU_TOP_M = 1.353
# The shorts asset is authored coarse (500 triangles); one subdivision carries its hems and waistband
# before the budget cut. The bra arrives dense, so it is cut straight down.
GARMENT_SHARE = {"bra": 1000, "shorts": 2000}
# A cloth vertex may sit this far from the skin and no further: closer than the clearance is a
# poke-through, further is a parachute. The floor is region dependent — a cup, a waistband and a
# glute each swing further from the skin than a calf does when the pose folds, so the same 2.5 mm
# that is right for a shin guard leaves the chest and the seat open at the bottom of a squat.
GARMENT_CLEARANCE_M = 0.005
# (low y, high y, clearance) over the drawn body, highest band first.
CLEARANCE_BANDS = {
    "male": ((0.86, 1.02, 0.014), (0.56, 0.86, 0.016), (0.0, 0.56, 0.008)),
    # The hip crease folds cloth onto itself at squat bottom: the pelvis and the rising thigh swell
    # into the same 20 mm, so a 6 mm waistband is inside the skin before the knee is halfway down.
    # The chest and waist bands were raised a second time: at the top of the rep the ribcage swings
    # into the bra cup and the hip skin overtakes the shorts' side seam by ~2 mm.
    "female": ((1.18, 1.44, 0.010), (1.02, 1.18, 0.008), (0.86, 1.02, 0.018),
               (0.56, 0.86, 0.012), (0.0, 0.56, 0.008)),
}
# No cloth vertex may be moved further than this from where MPFB fitted it.
GARMENT_LIFT_MAX_M = 0.018
GARMENT_PROUD_MAX_M = 0.050
# A face centroid within this of the skin is grazing it, not through it: the cloth's own vertices are
# outside, and half a millimetre is below anything the renderer can show.
# The shorts' crotch panel bridges the body's crotch V, and no amount of lifting moves a straight face
# out of a concave run: those faces are reported, not hidden. The guard is on the share of the set they
# make up, so a garment that has come apart fails while a panel in one fold is a measured number.
GARMENT_FACE_TOLERANCE_M = 0.003
GARMENT_FACE_INSIDE_SHARE = 0.05


def asset_root():
    from bl_ext.user_default.mpfb.services.locationservice import LocationService
    return LocationService.get_user_data()


def object_arrays(obj):
    mesh = obj.data
    n = len(mesh.vertices)
    co = np.empty(n * 3)
    mesh.vertices.foreach_get("co", co)
    mw = np.array(obj.matrix_world, dtype=np.float64)
    co = co.reshape(n, 3) @ mw[:3, :3].T + mw[:3, 3]
    faces = [list(p.vertices) for p in mesh.polygons]
    uv_layer = mesh.uv_layers.active
    uv = np.zeros((n, 2))
    if uv_layer is not None:
        seen = np.zeros(n, dtype=bool)
        for poly in mesh.polygons:
            for li in poly.loop_indices:
                vi = mesh.loops[li].vertex_index
                if not seen[vi]:
                    uv[vi] = uv_layer.data[li].uv
                    seen[vi] = True
    normals = np.array([v.normal for v in mesh.vertices], dtype=np.float64)
    return co, faces, uv, normals


def weights_for(obj):
    """MPFB interpolated the part's weights onto the rig; fold them into our 34 bones."""
    W = np.zeros((len(obj.data.vertices), len(gb.OUR_BONES)), dtype=np.float64)
    our_index = {n: i for i, n in enumerate(gb.OUR_BONES)}
    source = {s: ours for ours, sources in gb.MH_SOURCES.items() for s in sources}
    groups = {g.index: g.name.split(":")[-1] for g in obj.vertex_groups}
    for v in obj.data.vertices:
        for g in v.groups:
            bone = groups.get(g.group)
            ours = source.get(bone) if bone else None
            if ours:
                W[v.index, our_index[ours]] += g.weight
    return W


HEAD_ONLY = ("Eyes", "Hair_ShortCrop", "Hair_HighPonytail", "Hair_BobCut")

# The wardrobe as a whole has to fit 12 000 triangles, so each part is cut to its share. The MPFB
# assets are sculpted at several times this; collapse-decimated they keep their silhouettes at the
# size the app draws them.
TRIANGLE_SHARE = {
    "Eyes": 600,
    "Hair_ShortCrop": 1400,
    "Hair_HighPonytail": 1800,
    "Hair_BobCut": 2600,
}
GARMENT_BONES = ("Hips", "Spine", "Chest", "LeftShoulder", "RightShoulder",
                 "LeftScapula", "RightScapula",
                 "LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg")


def bind_policy(part, W, co, ours_pos):
    """What each part is allowed to ride.

    Hair and eyes bind the Head joint alone — a style that bent with the neck would shear on every
    nodding pose. The garment rides the torso and the legs only: an arm-weighted sleeve swings with
    the arm it was cut for, which on this body is not the arm it hangs beside.
    """
    if part in HEAD_ONLY:
        W = np.zeros_like(W)
        W[:, gb.OUR_BONES.index("Head")] = 1.0
        return W
    allowed = [gb.OUR_BONES.index(b) for b in GARMENT_BONES if b in gb.OUR_BONES]
    mask = np.zeros(W.shape[1])
    mask[allowed] = 1.0
    W = W * mask
    empty = np.where(W.sum(axis=1) <= 1e-9)[0]
    if len(empty):
        heads = np.array([np.array(gb.gltf_to_blender(ours_pos[b])) for b in GARMENT_BONES])
        for r in empty:
            W[r, allowed[int(np.argmin(np.linalg.norm(heads - co[r], axis=1)))]] = 1.0
    return W


def skin_weights(cloth, skin, skin_weights_matrix, allowed):
    """Give every cloth vertex the weights of the skin it covers.

    MPFB interpolates a garment's weights from the base mesh, and the interpolation drifts where the
    cloth stands away from the body — at an armpit, under a cup. Copying the nearest skin vertex's own
    weights instead makes the cloth deform exactly as the skin under it does, so the two cannot move
    relative to each other and a fold cannot open between them. Only the bones [allowed] carries are
    kept; a garment never rides an arm.
    """
    n = len(cloth)
    out = np.zeros((n, len(allowed)), dtype=np.float64)
    columns = [i for i, keep in enumerate(allowed) if keep]
    for start in range(0, n, 256):
        block = cloth[start:start + 256]
        distance = ((block[:, None, :] - skin[None, :, :]) ** 2).sum(axis=2)
        nearest = distance.argmin(axis=1)
        rows = skin_weights_matrix[nearest][:, columns]
        total = rows.sum(axis=1, keepdims=True)
        empty = (total[:, 0] <= 1e-9)
        if empty.any():
            # A vestige of skin no allowed bone drives: bind it to the nearest allowed head instead.
            heads = skin_weights_matrix[:, columns].sum(axis=0) > 0
            rows[empty] = heads.astype(np.float64)
            total = rows.sum(axis=1, keepdims=True)
        full = np.zeros((len(block), len(allowed)), dtype=np.float64)
        full[:, columns] = rows / np.maximum(total, 1e-9)
        out[start:start + 256, :] = full
    return out


def garment_pieces(gender):
    """The CC0 clothes this body wears: (piece name, path under the fetched asset root)."""
    return GARMENTS[gender]


def load_garment(human, rel, budget):
    """Fit one MHCLO garment to this body with MPFB's own loader.

    The loader conforms the garment to the base mesh and interpolates the rig's weights onto it, so
    a garment arrives with authored hems and real skin weights instead of a shell cut out of the
    body's surface.
    """
    from bl_ext.user_default.mpfb.services.humanservice import HumanService
    path = os.path.join(GARMENT_ROOT, rel)
    if not os.path.exists(path):
        raise FileNotFoundError("garment asset missing: %s (run fetch_cc0_garments.py)" % path)
    bpy.ops.object.select_all(action="DESELECT")
    bpy.context.view_layer.objects.active = human
    human.select_set(True)
    obj = HumanService.add_mhclo_asset(path, human, subdiv_levels=1)
    if obj is None:
        raise RuntimeError("MPFB could not add " + path)
    # The loader adds a preview subdivision, disabled. It is worth a factor of four in triangles only
    # when the result still fits the piece's share — true for the coarse shorts, not for the dense
    # bra. Applying the modifier through the operator is refused while it is disabled, so the stack
    # is baked from the evaluated mesh instead, which is the surface the file would have drawn.
    triangles = sum(len(p.vertices) - 2 for p in obj.data.polygons)
    if any(m.type == "SUBSURF" for m in obj.modifiers):
        if triangles * 4 <= budget:
            for modifier in [m for m in obj.modifiers if m.type == "SUBSURF"]:
                # The loader leaves the preview level at 0 and only raises the render level; the
                # viewport evaluation this bakes from would then return the cage unchanged.
                modifier.levels = max(modifier.levels, 1)
            depsgraph = bpy.context.evaluated_depsgraph_get()
            baked = bpy.data.meshes.new_from_object(
                obj.evaluated_get(depsgraph), preserve_all_data_layers=True, depsgraph=depsgraph)
            previous = obj.data
            obj.modifiers.clear()
            obj.data = baked
            bpy.data.meshes.remove(previous)
        else:
            for modifier in [m for m in obj.modifiers if m.type == "SUBSURF"]:
                obj.modifiers.remove(modifier)
    decimate_to(obj, budget)
    return obj


class BodySurface:
    """The shipped body as a triangle soup, indexed so the clearance passes stay linearithmic.

    A garment vertex only has to be measured against the ring of the body it can reach, and a +Y ray
    only meets triangles over its own footprint. Both indexes are built once per body.
    """

    def __init__(self, skin, triangles, cell=0.04):
        self.skin = skin
        self.triangles = triangles
        self.a = skin[triangles[:, 0]]
        self.b = skin[triangles[:, 1]]
        self.c = skin[triangles[:, 2]]
        normal = np.cross(self.b - self.a, self.c - self.a)
        self.normals = normal / (np.linalg.norm(normal, axis=1, keepdims=True) + 1e-12)
        self.cell = cell
        self.bands = {}
        self.columns = {}
        self._column_index = {}
        mid = (self.a + self.b + self.c) / 3.0
        for index in range(len(triangles)):
            self.bands.setdefault(int(mid[index, 1] / cell), []).append(index)
            low = np.floor(np.minimum(np.minimum(self.a[index], self.b[index]), self.c[index]) / cell)
            high = np.floor(np.maximum(np.maximum(self.a[index], self.b[index]), self.c[index]) / cell)
            for xi in range(int(low[0]), int(high[0]) + 1):
                for zi in range(int(low[2]), int(high[2]) + 1):
                    self.columns.setdefault((xi, zi), []).append(index)
        self.bands = {key: np.array(value, dtype=np.int64) for key, value in self.bands.items()}
        self.columns = {key: np.array(value, dtype=np.int64) for key, value in self.columns.items()}

    def distance(self, points):
        """Unsigned distance to the nearest triangle, and the index of that triangle."""
        out = np.empty(len(points))
        nearest = np.empty(len(points), dtype=np.int64)
        keys = np.floor(points[:, 1] / self.cell).astype(np.int64)
        for band in np.unique(keys):
            rows = np.where(keys == band)[0]
            candidates = np.concatenate([self.bands.get(int(band) + o, np.empty(0, np.int64))
                                         for o in (-1, 0, 1)])
            if not len(candidates):
                continue
            tri = self.triangles[candidates]
            for start in range(0, len(rows), 256):
                block = points[rows[start:start + 256]]
                closest = closest_on_triangle(block, self.skin[tri[:, 0]], self.skin[tri[:, 1]],
                                              self.skin[tri[:, 2]])
                spread = np.linalg.norm(block[:, None, :] - closest, axis=2)
                best = spread.argmin(axis=1)
                nearest[rows[start:start + 256]] = candidates[best]
                out[rows[start:start + 256]] = spread[np.arange(len(block)), best]
        return out, nearest

    def signed(self, points):
        """Signed distance to the nearest triangle: positive outside the skin, negative embedded.

        This is the local test that matters for a poke-through, and it is immune to what else stands
        between the point and the sky: a ray-parity verdict near a hanging hand counts the arm as the
        body and calls cloth outside the hip "inside".
        """
        distance, nearest = self.distance(points)
        tri = self.triangles[nearest]
        closest = closest_on_triangle(points, self.skin[tri[:, 0]], self.skin[tri[:, 1]],
                                      self.skin[tri[:, 2]])
        rows = np.arange(len(points))
        offset = points - closest[rows, rows]
        return np.einsum("ij,ij->i", offset, self.normals[nearest])

    def _columns_for(self, axis):
        if axis not in self._column_index:
            other = [i for i in (0, 1, 2) if i != axis]
            index = {}
            low = np.floor(np.minimum(np.minimum(self.a, self.b), self.c) / self.cell)
            high = np.floor(np.maximum(np.maximum(self.a, self.b), self.c) / self.cell)
            for triangle in range(len(self.triangles)):
                for first in range(int(low[triangle, other[0]]), int(high[triangle, other[0]]) + 1):
                    for second in range(int(low[triangle, other[1]]),
                                        int(high[triangle, other[1]]) + 1):
                        index.setdefault((first, second), []).append(triangle)
            self._column_index[axis] = {key: np.array(value, dtype=np.int64)
                                        for key, value in index.items()}
        return self._column_index[axis]

    def _parity(self, point, axis):
        others = [i for i in (0, 1, 2) if i != axis]
        index = self._columns_for(axis)
        column = index.get((int(np.floor(point[others[0]] / self.cell)),
                            int(np.floor(point[others[1]] / self.cell))))
        if column is None:
            return False
        direction = np.zeros(3)
        direction[axis] = 1.0
        edge1 = self.b - self.a
        edge2 = self.c - self.a
        pvec = np.cross(direction, edge2[column])
        det = np.einsum("tk,tk->t", edge1[column], pvec)
        usable = np.abs(det) > 1e-12
        if not usable.any():
            return False
        inverse = np.zeros(len(column))
        inverse[usable] = 1.0 / det[usable]
        tvec = point - self.a[column]
        u = np.einsum("tk,tk->t", tvec, pvec) * inverse
        qvec = np.cross(tvec, edge1[column])
        v = np.einsum("tk,k->t", qvec, direction) * inverse
        along = np.einsum("tk,tk->t", qvec, edge2[column]) * inverse
        hit = usable & (u >= 0) & (u <= 1) & (v >= 0) & (u + v <= 1) & (along > 1e-9)
        return (int(hit.sum()) % 2) == 1

    def inside(self, points):
        """Majority ray parity over the three axes.

        One ray is not enough: at a fold — an inseam, an armpit — a +Y ray can leave and re-enter the
        surface and come back with an even count while the point is inside it. A vertex needs two of
        the three axes to agree before it counts as buried.
        """
        out = np.zeros(len(points), dtype=bool)
        for row, point in enumerate(points):
            votes = sum(1 for axis in (0, 1, 2) if self._parity(point, axis))
            out[row] = votes >= 2
        return out


def lift_faces_clear(cloth, faces, surface, clearance, passes=10):
    """A cloth *triangle* can sink into the skin while all three of its vertices stay outside.

    A strap crossing the trapezius is the case that shows it: 2000 triangles of cloth over a 38 000
    triangle shoulder leaves each face long enough to span the curve. The face centroids are measured
    too, and a face that is inside or too close lifts its own vertices along the body normal.
    """
    target_of = np.broadcast_to(np.asarray(clearance, dtype=np.float64), (len(cloth),))
    for _ in range(passes):
        centroids = cloth[faces].mean(axis=1)
        distance, nearest = surface.distance(centroids)
        buried = surface.inside(centroids)
        need = target_of[faces].mean(axis=1)
        bad = buried | (distance < need)
        if not bad.any():
            return 0
        raised = np.zeros(len(cloth), dtype=bool)
        for face in np.where(bad)[0]:
            amount = max(need[face] - distance[face], 0.0) + (0.003 if buried[face] else 0.0)
            normal = surface.normals[nearest[face]]
            for vertex in faces[face]:
                if raised[vertex]:
                    continue
                cloth[vertex] += normal * amount
                raised[vertex] = True
    # Anything still inside gets its vertices re-seated on the skin's own offset surface. The crotch is
    # the case that needs it: its faces bridge the two legs across a concave run of skin, where lifting
    # each vertex a little never moves the face plane out.
    loose = np.array([], dtype=np.int64)
    for _ in range(4):
        centroids = cloth[faces].mean(axis=1)
        depth, _nearest = surface.distance(centroids)
        buried = surface.inside(centroids)
        loose = np.where(buried & (depth > 0))[0]
        if not len(loose):
            break
        vertices = np.unique(faces[loose])
        distance, nearest = surface.distance(cloth[vertices])
        tri = surface.triangles[nearest]
        closest = closest_on_triangle(cloth[vertices], surface.skin[tri[:, 0]],
                                      surface.skin[tri[:, 1]], surface.skin[tri[:, 2]])
        rows = np.arange(len(vertices))
        cloth[vertices] = closest[rows, rows] + surface.normals[nearest] * target_of[vertices, None]
    return int(len(loose))


def gusset_weights(positions, weights, names):
    """The crotch of the shorts is shared cloth: half the pelvis, a quarter of each thigh.

    Copied nearest-skin weights give the gusset one leg's influence and the other leg's zero, so the
    panel tears at the midline the moment the thighs separate. A fixed half-and-half split keeps the
    panel one piece and lets it bridge the fold.
    """
    if not all(n in names for n in ("Hips", "LeftUpLeg", "RightUpLeg")):
        return weights
    midline = (np.abs(positions[:, 0]) < 0.035) & (positions[:, 1] > 0.78) & (positions[:, 1] < 0.96)
    if not midline.any():
        return weights
    rows = np.where(midline)[0]
    share = {"Hips": 0.5, "LeftUpLeg": 0.25, "RightUpLeg": 0.25}
    weights[rows] = 0.0
    for name, value in share.items():
        weights[rows, names.index(name)] = value
    return weights


def merge_garments(parts, body, body_triangles, gender="male"):
    """The fitted pieces become one skinned mesh: one renderable, one matte fabric material."""
    positions = np.concatenate([p["positions"] for p in parts])
    normals = np.concatenate([p["normals"] for p in parts])
    uv = np.concatenate([p["uv"] for p in parts])
    weights = np.concatenate([p["weights"] for p in parts])
    targets = np.concatenate([p["targets"] for p in parts], axis=1)
    faces, offset = [], 0
    for part in parts:
        faces.append(part["faces"] + offset)
        offset += len(part["positions"])
    faces = np.concatenate(faces) if isinstance(faces, list) else faces
    if gender == "male":
        weights = gusset_weights(positions, weights, list(gb.OUR_BONES))
    # The pieces are welded at the seams before the weights are diffused, or the same surface point
    # would be averaged over half a neighbourhood on each side of the cut and step straight back.
    # Diffuse the copy, but only a quarter of the way: the transfer is what keeps the cloth on the
    # skin it was fitted to, and a full Laplacian walks the hem off the thigh it covers. A quarter is
    # enough to take the seam's step out and leaves the field anchored.
    diffused = smooth_weights(weights, faces, positions, iterations=2, blend=0.45, threshold=0.25)
    weights = prune_influences(0.75 * weights + 0.25 * diffused)
    positions = positions.astype(np.float64)
    fitted = positions.copy()
    surface = BodySurface(body, body_triangles)
    clearance = clearance_targets(positions, gender)
    positions, lifted = lift_clear_of_skin(positions, surface, clearance)
    stubborn = lift_faces_clear(positions, faces, surface, clearance)
    # The face pass moves vertices in groups, which can bury a neighbour: settle the vertices again.
    positions, lifted_again = lift_clear_of_skin(positions, surface, clearance)
    lifted += lifted_again
    # The corrections are bounded: a garment that has been pushed a centimetre away from where it was
    # fitted is no longer that garment, and a panel that keeps walking out of a fold would end up wider
    # than the body it is worn on.
    offset = positions - fitted
    length = np.linalg.norm(offset, axis=1, keepdims=True)
    over = (length > GARMENT_LIFT_MAX_M)[:, 0]
    positions[over] = fitted[over] + offset[over] / length[over] * GARMENT_LIFT_MAX_M
    # The cap can bring a vertex back inside a fold; that correction is worth more than the bound.
    positions, _final = lift_clear_of_skin(positions, surface, GARMENT_CLEARANCE_M)
    distance, _nearest = surface.distance(positions)
    buried = surface.inside(positions)
    centroids = positions[faces].mean(axis=1)
    face_signed = surface.signed(centroids)
    faces_buried = face_signed < -GARMENT_FACE_TOLERANCE_M
    uv_new, faces_new, order = union_atlas_uv(parts, positions, faces)
    return {
        "positions": positions[order].astype(np.float32),
        "normals": normals[order].astype(np.float32),
        "uv": uv_new.astype(np.float32),
        "faces": faces_new.astype(np.int64),
        "weights": weights[order].astype(np.float32),
        "targets": targets[:, order, :].astype(np.float32),
        "material": "Apparel",
        "colours": np.zeros((0, 4), dtype=np.float32),
    }, {"lifted": lifted, "inside_body": int(buried.sum()),
        "faces_inside": int(faces_buried.sum()),
        "face_inside_depth_max": round(float(-face_signed.min()), 5)
        if faces_buried.any() else 0.0,
        "face_inside_share": round(float(faces_buried.sum()) / max(len(faces), 1), 5),
        "face_signed_min": round(float(face_signed.min()), 5),
        "stubborn_faces": stubborn,
        "separation_min": round(float(distance.min()), 5),
        "separation_median": round(float(np.median(distance)), 5),
        "separation_p99": round(float(np.percentile(distance, 99)), 5),
        "separation_max": round(float(distance.max()), 5),
        "proud_over_limit": int((distance > GARMENT_PROUD_MAX_M).sum())}


def read_shipped_body(path):
    """The body the app draws: the exported GLB, not the pre-subdivision mesh it was built from.

    Subdivision moves the surface, so a garment measured against the source cage can still sit a few
    millimetres inside the mesh that ships. The separation is taken against the shipped triangles.
    """
    raw = open(path, "rb").read()
    magic, _version, length = struct.unpack_from("<III", raw, 0)
    if magic != 0x46546C67:
        raise RuntimeError("%s is not a GLB" % path)
    offset, document, binary = 12, None, None
    while offset < length:
        chunk_length, chunk_type = struct.unpack_from("<II", raw, offset)
        chunk = raw[offset + 8: offset + 8 + chunk_length]
        if chunk_type == 0x4E4F534A:
            document = json.loads(chunk)
        elif chunk_type == 0x004E4942:
            binary = chunk
        offset += 8 + chunk_length
    primitive = document["meshes"][0]["primitives"][0]

    def read(index, width, dtype):
        accessor = document["accessors"][index]
        view = document["bufferViews"][accessor["bufferView"]]
        start = view.get("byteOffset", 0) + accessor.get("byteOffset", 0)
        return np.frombuffer(binary, dtype=dtype, count=accessor["count"] * width,
                             offset=start).reshape(-1, width)

    positions = read(primitive["attributes"]["POSITION"], 3, "<f4")
    index_accessor = document["accessors"][primitive["indices"]]
    indices = read(primitive["indices"], 1,
                   "<u2" if index_accessor["componentType"] == 5123 else "<u4").reshape(-1, 3)
    return positions.astype(np.float64), indices.astype(np.int64)


def closest_on_triangle(p, a, b, c):
    """Vectorised closest point on each triangle, Ericson's region test with clamping."""
    ab, ac = b - a, c - a
    ap = p[:, None, :] - a[None, :, :]
    d1 = np.einsum("ptk,tk->pt", ap, ab)
    d2 = np.einsum("ptk,tk->pt", ap, ac)
    bp = p[:, None, :] - b[None, :, :]
    d3 = np.einsum("ptk,tk->pt", bp, ab)
    d4 = np.einsum("ptk,tk->pt", bp, ac)
    cp = p[:, None, :] - c[None, :, :]
    d5 = np.einsum("ptk,tk->pt", cp, ab)
    d6 = np.einsum("ptk,tk->pt", cp, ac)
    va = d3 * d6 - d5 * d4
    vb = d5 * d2 - d1 * d6
    vc = d1 * d4 - d3 * d2
    den = va + vb + vc
    den = np.where(np.abs(den) < 1e-14, 1e-14, den)
    v = np.clip(vb / den, 0.0, 1.0)
    w = np.clip(vc / den, 0.0, 1.0)
    over = v + w > 1.0
    scale = np.where(over, v + w, 1.0)
    v = np.where(over, v / scale, v)
    w = np.where(over, w / scale, w)
    point = a[None, :, :] + v[:, :, None] * ab[None, :, :] + w[:, :, None] * ac[None, :, :]
    point = np.where((d1 <= 0)[:, :, None], a[None, :, :], point)
    point = np.where(((d3 >= 0) & (d4 <= d3))[:, :, None], b[None, :, :], point)
    point = np.where(((d6 >= 0) & (d5 <= d6))[:, :, None], c[None, :, :], point)
    return point


def prune_influences(weights, limit=4):
    """Keep the heaviest `limit` influences per vertex and renormalise the row back to one."""
    order = np.argsort(-weights, axis=1)[:, :limit]
    picked = np.take_along_axis(weights, order, axis=1)
    picked[picked < 1e-4] = 0.0
    total = picked.sum(axis=1, keepdims=True)
    picked = np.divide(picked, total, out=np.zeros_like(picked), where=total > 1e-12)
    out = np.zeros_like(weights)
    np.put_along_axis(out, order, picked, axis=1)
    return out


def clearance_targets(cloth, gender):
    """Per-vertex clearance floor, in the asset's own metres, by the height band the vertex sits in."""
    bands = CLEARANCE_BANDS.get(gender, ())
    target = np.full(len(cloth), GARMENT_CLEARANCE_M, dtype=np.float64)
    height = cloth[:, 1]
    for low, high, value in bands:
        band = (height >= low) & (height < high)
        target[band] = np.maximum(target[band], value)
    return target


def lift_clear_of_skin(cloth, surface, clearance):
    """Move only the cloth that ended up inside the body — or closer than `clearance` — back out.

    A vertex found inside is placed on the far side of the nearest skin point; one that is outside but
    too close is pushed out along the same direction. Nothing else moves, so the fitted garment keeps
    its authored shape. `clearance` may be one number or a per-vertex floor.
    """
    target_of = np.broadcast_to(np.asarray(clearance, dtype=np.float64), (len(cloth),))
    moved = 0
    for _ in range(8):
        distance, nearest = surface.distance(cloth)
        buried = surface.inside(cloth)
        too_close = (~buried) & (distance < target_of)
        loose = np.where(buried | too_close)[0]
        if not len(loose):
            break
        moved += int(len(loose))
        target = target_of[loose]
        tri = surface.triangles[nearest[loose]]
        closest = closest_on_triangle(cloth[loose], surface.skin[tri[:, 0]],
                                      surface.skin[tri[:, 1]], surface.skin[tri[:, 2]])
        rows = np.arange(len(loose))
        here = closest[rows, rows]
        offset = cloth[loose] - here
        length = np.linalg.norm(offset, axis=1, keepdims=True)
        unit = np.where(length > 1e-9, offset / np.maximum(length, 1e-9),
                        surface.normals[nearest[loose]])
        # A buried vertex keeps travelling in its own direction, which is now out through the surface.
        decision = here + unit * target[:, None]
        buried_rows = buried[loose]
        if buried_rows.any():
            decision[buried_rows] = here[buried_rows] - unit[buried_rows] * target[buried_rows, None]
        cloth[loose] = decision
    # A concavity can leave a vertex behind whichever wall is nearest, so anything still buried walks
    # out along the nearest triangle's own normal until parity agrees it is outside.
    walk = float(np.max(target_of))
    for index in np.where(surface.inside(cloth))[0]:
        _distance, nearest = surface.distance(cloth[index:index + 1])
        outward = surface.normals[nearest[0]]
        origin = cloth[index].copy()
        for direction in (outward, -outward):
            for step in (1, 2, 4, 8, 16, 32):
                candidate = origin + direction * walk * step
                if not surface.inside(candidate[None, :])[0]:
                    cloth[index] = candidate
                    break
            else:
                continue
            break
    return cloth, moved


def decimate_to(obj, target_triangles):
    """Collapse-decimate to a triangle budget; the app draws these at a few hundred pixels."""
    faces = sum(len(p.vertices) - 2 for p in obj.data.polygons)
    if faces <= target_triangles:
        return
    bpy.context.view_layer.objects.active = obj
    modifier = obj.modifiers.new("Budget", "DECIMATE")
    modifier.decimate_type = "COLLAPSE"
    modifier.ratio = target_triangles / float(faces)
    bpy.ops.object.modifier_apply(modifier=modifier.name)


def seat_hair(co, faces, ours_pos, radius, crop=False):
    """Trim a crop, refit the cap to the V1 skull, then pull a long tail back inside its envelope.

    The MakeHuman caps carry an inner shell buried inside the skull; below the brow that shell sits
    inside the skull's core sphere and reads as a dark band through the skin. Dropping the faces
    that touch the core, puffing the cap 2% off the head and pushing the front fringe clear makes
    the hair sit on the skull rather than inside it. Returns (positions, faces, kept_vertex_indices).
    """
    head = np.array(ours_pos["Head"], dtype=np.float64)
    rel = co - head
    dist = np.linalg.norm(rel, axis=1)
    keep_face = np.all(dist[faces] > radius * 0.61, axis=1)
    faces = faces[keep_face]
    used = np.unique(faces)
    remap = np.full(len(co), -1, dtype=np.int64)
    remap[used] = np.arange(len(used))
    out = co[used].copy()
    faces = remap[faces]
    out = head + (out - head) * 1.02
    floor = head[1] - 0.030
    if crop:
        out[out[:, 1] < floor, 1] = floor
    rel = out - head
    dist = np.linalg.norm(rel, axis=1)
    crossing = (rel[:, 2] > 0) & (dist <= radius * 1.01)
    target = radius * 1.02
    if crossing.any():
        if crop:
            # Keep the fringe above the crop floor: push those vertices forward, not downward.
            fixed = crossing & (out[:, 1] <= floor + 1e-9)
            other = crossing & ~fixed
            if other.any():
                out[other] = head + rel[other] / np.maximum(dist[other, None], 1e-9) * target
            if fixed.any():
                dy = out[fixed, 1] - head[1]
                dx = out[fixed, 0] - head[0]
                rest = target * target - dy * dy - dx * dx
                out[fixed, 2] = head[2] + np.sqrt(np.maximum(rest, 1e-6))
        else:
            out[crossing] = head + rel[crossing] / np.maximum(dist[crossing, None], 1e-9) * target
    rel = out - head
    dist = np.linalg.norm(rel, axis=1)
    far = dist > radius * 2.15
    if far.any():
        out[far] = head + rel[far] / np.maximum(dist[far, None], 1e-9) * (radius * 2.15)
    return out, faces, used


def clip_below(part, cut_y):
    """Cut a fitted garment at the bandeau's top curve, keeping the part below it.

    The cut dips under the arms (a steep lateral profile): the strapless top stays a straight band
    across the bust and back and scoops down at the sides, where the arm rests against the ribcage.
    The new rim is relaxed along its loop so the decimated mesh does not leave a sawtooth edge.
    """
    side_dip = 0.165
    side_power = 8

    def eff_y(p):
        r = np.hypot(p[..., 0], p[..., 2])
        lat = np.divide(np.abs(p[..., 0]), r, out=np.zeros_like(r), where=r > 1e-9)
        return p[..., 1] + side_dip * np.power(lat, side_power)

    pos = part["positions"].astype(np.float64)
    nrm = part["normals"].astype(np.float64)
    uv = part["uv"].astype(np.float64)
    wgt = part["weights"].astype(np.float64)
    tgt = part["targets"].astype(np.float64)
    n_targets = tgt.shape[0]
    attrs = np.concatenate([
        pos, nrm, uv, wgt, tgt.transpose(1, 0, 2).reshape(len(pos), n_targets * 3)], axis=1)
    tris = part["faces"].reshape(-1, 3)
    above = eff_y(pos) > cut_y + 1e-9

    new_rows = []
    row_of = {}
    new_tris = []

    def row_for(index):
        if index not in row_of:
            row_of[index] = len(new_rows)
            new_rows.append(attrs[index])
        return row_of[index]

    def crossing_row(a, b):
        ea, eb = eff_y(pos[a]), eff_y(pos[b])
        t = (cut_y - ea) / (eb - ea) if abs(eb - ea) > 1e-15 else 0.0
        row = attrs[a] + (attrs[b] - attrs[a]) * t
        x, z = row[0], row[2]
        r = np.hypot(x, z)
        lat = abs(x) / r if r > 1e-9 else 0.0
        row[1] = cut_y - side_dip * lat ** side_power
        row_of_key = ("e", min(a, b), max(a, b))
        if row_of_key not in row_of:
            row_of[row_of_key] = len(new_rows)
            new_rows.append(row)
        return row_of[row_of_key]

    for tri in tris:
        flags = above[tri]
        if flags.all():
            continue
        if not flags.any():
            new_tris.append([row_for(int(i)) for i in tri])
            continue
        # Sutherland-Hodgman against y <= cut_y keeps the winding of the source triangle.
        poly = []
        for k in range(3):
            a = int(tri[k])
            b = int(tri[(k + 1) % 3])
            if not above[a]:
                poly.append(row_for(a))
            if above[a] != above[b]:
                poly.append(crossing_row(a, b))
        for k in range(1, len(poly) - 1):
            new_tris.append([poly[0], poly[k], poly[k + 1]])

    # Drop zero-area slivers left where snapped vertices made a triangle flat on the cut.
    clean = []
    for tri in new_tris:
        a, b, c = new_rows[tri[0]][0:3], new_rows[tri[1]][0:3], new_rows[tri[2]][0:3]
        if np.linalg.norm(np.cross(b - a, c - a)) > 1e-12:
            clean.append(tri)
    new_tris = clean
    new_attrs = np.array(new_rows, dtype=np.float64)

    # Relax the cut rim: average each top-boundary vertex with its neighbours along the loop.
    n_verts = len(new_attrs)
    edge_count = {}
    for tri in new_tris:
        for k in range(3):
            a, b = tri[k], tri[(k + 1) % 3]
            key = (a, b) if a < b else (b, a)
            edge_count[key] = edge_count.get(key, 0) + 1
    ring_adj = {}
    for (a, b), count in edge_count.items():
        if count != 1:
            continue
        if abs(eff_y(new_attrs[a, 0:3]) - cut_y) < 1e-6 and abs(eff_y(new_attrs[b, 0:3]) - cut_y) < 1e-6:
            ring_adj.setdefault(a, []).append(b)
            ring_adj.setdefault(b, []).append(a)
    for _ in range(12):
        updated = new_attrs.copy()
        for v, nb in ring_adj.items():
            if len(nb) != 2:
                continue
            updated[v, 0] = 0.5 * new_attrs[v, 0] + 0.25 * (new_attrs[nb[0], 0] + new_attrs[nb[1], 0])
            updated[v, 2] = 0.5 * new_attrs[v, 2] + 0.25 * (new_attrs[nb[0], 2] + new_attrs[nb[1], 2])
        new_attrs = updated
    for v in ring_adj:
        x, z = new_attrs[v, 0], new_attrs[v, 2]
        r = np.hypot(x, z)
        lat = abs(x) / r if r > 1e-9 else 0.0
        new_attrs[v, 1] = cut_y - side_dip * lat ** side_power
    # Recompute vertex normals for the clipped mesh; keep the original outward sign.
    vn = np.zeros((n_verts, 3), dtype=np.float64)
    for tri in new_tris:
        a, b, c = new_attrs[tri[0], 0:3], new_attrs[tri[1], 0:3], new_attrs[tri[2], 0:3]
        fn = np.cross(b - a, c - a)
        for v in tri:
            vn[v] += fn
    ln = np.linalg.norm(vn, axis=1, keepdims=True)
    vn = np.divide(vn, ln, out=np.zeros_like(vn), where=ln > 1e-12)
    old = new_attrs[:, 3:6]
    flip = (vn * old).sum(axis=1)
    vn[flip < 0] *= -1
    new_attrs[:, 3:6] = vn
    out_pos = new_attrs[:, 0:3]
    out_nrm = new_attrs[:, 3:6]
    out_uv = new_attrs[:, 6:8]
    out_wgt = new_attrs[:, 8:8 + wgt.shape[1]]
    flat_tgt = new_attrs[:, 8 + wgt.shape[1]:]
    out_tgt = flat_tgt.reshape(len(new_attrs), n_targets, 3).transpose(1, 0, 2)
    return {
        "positions": out_pos.astype(np.float32),
        "normals": out_nrm.astype(np.float32),
        "uv": out_uv.astype(np.float32),
        "weights": out_wgt.astype(np.float32),
        "targets": out_tgt.astype(np.float32),
        "faces": np.array(new_tris, dtype=np.int64),
        "piece": part.get("piece", "shorts"),
    }


def union_atlas_uv(parts, positions, faces):
    """Cylindrical UVs per piece, split across the back seam so no triangle spans u=0..1.

    Returns (uv, faces, order): `order[i]` is the original vertex that new vertex i copies.
    """
    u = np.zeros(len(positions), dtype=np.float64)
    v = np.zeros(len(positions), dtype=np.float64)
    start = 0
    for part in parts:
        count = len(part["positions"])
        piece = part.get("piece", "shorts")
        pu, pv = atlas_uv(piece, positions[start:start + count])
        u[start:start + count] = pu
        v[start:start + count] = pv
        start += count
    tris = faces.reshape(-1, 3)
    cu = u[tris].copy()
    cv = v[tris].copy()
    span = cu.max(axis=1) - cu.min(axis=1)
    wrap = span > 0.5
    cu[wrap[:, None] & (cu < 0.5)] += 1.0
    keys = {}
    rows = []
    keyed = np.empty((len(tris), 3), dtype=np.int64)
    for f in range(len(tris)):
        for k in range(3):
            vid = int(tris[f, k])
            key = (vid, round(float(cu[f, k]), 4), round(float(cv[f, k]), 4))
            if key not in keys:
                keys[key] = len(rows)
                rows.append((vid, cu[f, k], cv[f, k]))
            keyed[f, k] = keys[key]
    order = np.array([r[0] for r in rows], dtype=np.int64)
    uv_new = np.array([[r[1], r[2]] for r in rows], dtype=np.float64)
    return uv_new, keyed, order


def reseat_on_crown(co, ours_pos, radius):
    """Cut the cap down to the crown and lift it clear of the face.

    Every haircut in the MakeHuman pack reaches the nape, because their head joint sits at the skull
    base. Ours sits high in the skull, so both the "stops above the jaw" rule and the skull sphere are
    measured against a much smaller volume. The cap is trimmed to the highest hairline the crop is
    allowed and then pushed forward until nothing is left inside the skull in front of the mid plane.
    """
    head = np.array(ours_pos["Head"], dtype=np.float64)
    trimmed = co.copy()
    floor = head[1] - 0.030
    below = trimmed[:, 1] < floor
    trimmed[below, 1] = floor
    # Nothing may sit inside the skull in front of the mid plane. The cap wraps the head, so a global
    # shift just carries the back of it around into the same sphere: push the offending vertices out
    # along their own radius instead, which is a millimetre or two each.
    rel = trimmed - head
    dist = np.linalg.norm(rel, axis=1)
    crossing = (rel[:, 2] > 0) & (dist <= radius)
    if crossing.any():
        target = radius * 1.02
        direction = rel[crossing] / np.maximum(dist[crossing, None], 1e-9)
        trimmed[crossing] = head + direction * target
    return trimmed


def fit_within_skull(co, ours_pos, radius, limit=2.15):
    """Pull a long style back inside the head's own envelope.

    Our Head joint sits high in the skull, so the envelope the asset checks is small: a ponytail that
    hangs to the shoulder blades measures 2.3 radii. Shortening just the overhanging vertices keeps
    the style's shape and puts it back inside.
    """
    head = np.array(ours_pos["Head"], dtype=np.float64)
    rel = co - head
    dist = np.linalg.norm(rel, axis=1)
    far = dist > radius * limit
    if far.any():
        direction = rel[far] / np.maximum(dist[far, None], 1e-9)
        co = co.copy()
        co[far] = head + direction * (radius * limit)
    return co


def main():
    argv = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else []
    ap = argparse.ArgumentParser()
    ap.add_argument("--gender", choices=["male", "female"], required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--report", required=True)
    args = ap.parse_args(argv)

    # factory settings first: it unregisters add-ons, so enabling MPFB before it would leave the
    # MHCLO loader operators missing.
    bpy.ops.wm.read_factory_settings(use_empty=True)
    bpy.ops.preferences.addon_enable(module="bl_ext.user_default.mpfb")

    human = gb.create_human(gb.PRESETS[args.gender], gb.TARGETS[args.gender])
    gb.add_rig(human)
    body_co = gb.mesh_world_coords(human)
    markers = gb.read_joint_markers(human, body_co)
    # The parts are carried onto the same joint table the body was written against, so a frame whose
    # humeral head sits inboard of the shared one gets a garment fitted to its own shoulders.
    # The stone bodies are built arms-down (`--arm-abduction 0` in generate_body) with the A-pose
    # joint table reprojected on afterwards, so their skin is posed in the 0-degree stance here to
    # match; fitting a garment against an abducted copy would ignore the hands hanging beside the
    # hips and let the shorts sit inside the forearms.
    gb.BONES = gb.bones_for(0.0, gb.MESH_BONES,
                            shoulder=gb.SHOULDER_METRES[args.gender])
    ours_pos = gb.joint_positions()
    bpy.context.view_layer.objects.active = human
    human.select_set(True)

    # The posed body, so a garment can be measured against the skin it actually has to cover.
    body_posed, frames, _ = gb.pose_change(body_co, gb.full_body_weights(human), markers, ours_pos)
    constrained = {n for n in gb.OUR_BONES if markers.get(gb.marker_map(markers).get(n))}
    # The skull radius the hair rule is measured against is the finished body's crown above the Head
    # joint, so it has to come from the same warped surface the asset ships, not the base mesh.
    body_final = np.array([gb.blender_to_gltf(v) for v in gb.warp_to_rig(
        body_posed, gb.full_body_weights(human), frames, constrained, ours_pos, {"warp": []})])
    # body surface only: the base mesh also carries helper geometry that reaches above the crown
    body_only = gb.body_vertex_mask(human)
    head_radius = float(body_final[body_only, 1].max() - ours_pos["Head"][1])

    root = asset_root()
    report = {"gender": args.gender, "parts": []}
    out = {}

    for name, rel, material in PARTS:
        path = os.path.join(root, rel)
        if not os.path.exists(path):
            report["parts"].append({"name": name, "error": "asset missing: " + rel})
            continue
        bpy.context.view_layer.objects.active = human
        human.select_set(True)
        bpy.ops.mpfb.load_clothes(filepath=path)
        obj = bpy.context.object
        # The loader adds a subdivision modifier; the share is a count on the real surface, so the
        # preview subdivision is dropped and the mesh decimated to its budget.
        for modifier in [m for m in obj.modifiers if m.type == "SUBSURF"]:
            obj.modifiers.remove(modifier)
        decimate_to(obj, TRIANGLE_SHARE[name])
        co, faces, uv, normals = object_arrays(obj)
        W = weights_for(obj)
        W, adopted = gb.grow_unweighted(W, co, ours_pos)
        W = bind_policy(name, W, co, ours_pos)
        W = gb.prune_and_normalise(W)
        posed, _ = gb.pose_change(co, W, markers, ours_pos, frames=frames)
        moved = gb.warp_to_rig(posed, W, frames, constrained, ours_pos, {"warp": []})
        co_gltf = np.array([gb.blender_to_gltf(v) for v in moved])
        nrm_gltf = np.array([gb.blender_to_gltf(n) for n in normals])
        if name in HEAD_ONLY and name != "Eyes":
            tri = np.array(gb.triangulate(faces), dtype=np.int64)
            co_gltf, tri, keep_hair = seat_hair(co_gltf, tri, ours_pos, head_radius,
                                                crop=name == "Hair_ShortCrop")
            nrm_gltf = nrm_gltf[keep_hair]
            uv = uv[keep_hair]
            W = W[keep_hair]
            coloured = name == "Eyes"
            faces_tris = tri
        else:
            faces_tris = np.array(gb.triangulate(faces), dtype=np.int64)
            coloured = name == "Eyes"
        morph_names, delta_fn = gb.morph_source()
        targets = gb.morph_targets(co_gltf, morph_names, delta_fn)
        out[name] = {
            "positions": co_gltf.astype(np.float32),
            "normals": nrm_gltf.astype(np.float32),
            "uv": uv.astype(np.float32),
            "faces": faces_tris,
            "weights": W.astype(np.float32),
            "targets": np.array(targets, dtype=np.float32),
            "material": material,
            "colours": (np.tile(np.array([1.0, 1.0, 1.0, 1.0], dtype=np.float32), (len(co_gltf), 1))
                        if coloured else np.zeros((0, 4), dtype=np.float32)),
        }
        report["parts"].append({"name": name, "verts": int(len(co_gltf)),
                                "triangles": int(len(faces_tris)),
                                "adopted_vertices": adopted,
                                "material": material})
        bpy.data.objects.remove(obj, do_unlink=True)

    # The clothes: genuine MHCLO assets, fitted by MPFB, then carried through the same pose change
    # and joint offsets the body got, and merged so the set is one renderable.
    garment_parts = []
    body_weights = gb.full_body_weights(human)
    allowed = np.zeros(len(gb.OUR_BONES), dtype=bool)
    allowed[[gb.OUR_BONES.index(b) for b in GARMENT_BONES if b in gb.OUR_BONES]] = True
    for piece, rel in garment_pieces(args.gender):
        obj = load_garment(human, rel, GARMENT_SHARE[piece])
        co, faces, uv, normals = object_arrays(obj)
        W = skin_weights(co, body_co, body_weights, allowed)
        adopted = 0
        W = gb.prune_and_normalise(W)
        posed, _ = gb.pose_change(co, W, markers, ours_pos, frames=frames)
        moved = gb.warp_to_rig(posed, W, frames, constrained, ours_pos, {"warp": []})
        co_gltf = np.array([gb.blender_to_gltf(v) for v in moved])
        nrm_gltf = np.array([gb.blender_to_gltf(n) for n in normals])
        morph_names, delta_fn = gb.morph_source()
        part = {
            "positions": co_gltf.astype(np.float32),
            "normals": nrm_gltf.astype(np.float32),
            "uv": uv.astype(np.float32),
            "faces": np.array(gb.triangulate(faces), dtype=np.int64),
            "weights": W.astype(np.float32),
            "targets": np.array(gb.morph_targets(co_gltf, morph_names, delta_fn), dtype=np.float32),
            "piece": piece,
        }
        if piece == "bra" and args.gender == "female":
            part = clip_below(part, BANDEAU_TOP_M)
        garment_parts.append(part)
        report["parts"].append({"name": "Apparel_" + piece, "source": rel,
                                "verts": int(len(part["positions"])),
                                "triangles": int(len(part["faces"])),
                                "adopted_vertices": adopted, "material": "Apparel"})
        bpy.data.objects.remove(obj, do_unlink=True)

    # The separation is measured against the body asset the app loads, which is the subdivided surface
    # this run's body export wrote — not the warped cage the garment was fitted on.
    body_asset = os.path.join(gb.REPO, "app", "src", "main", "assets", "characters",
                              "humanoid_athletic.glb" if args.gender == "male"
                              else "humanoid_female_athletic.glb")
    shipped, shipped_triangles = read_shipped_body(body_asset)
    merged, cloth_report = merge_garments(garment_parts, shipped, shipped_triangles, args.gender)
    out["Apparel_CompressionSet"] = merged
    report["garment"] = dict(cloth_report, pieces=[p for p, _ in garment_pieces(args.gender)],
                             triangles=int(len(merged["faces"])),
                             budget=GARMENT_BUDGET)
    report["parts"].append({"name": "Apparel_CompressionSet", "verts": int(len(merged["positions"])),
                            "triangles": int(len(merged["faces"])),
                            "adopted_vertices": 0, "material": "Apparel"})
    if len(merged["faces"]) > GARMENT_BUDGET:
        raise RuntimeError("garment set is %d triangles, over the %d budget"
                           % (len(merged["faces"]), GARMENT_BUDGET))
    if cloth_report["proud_over_limit"]:
        raise RuntimeError("%d cloth vertices stand more than %g m off the skin"
                           % (cloth_report["proud_over_limit"], GARMENT_PROUD_MAX_M))
    if cloth_report["inside_body"]:
        raise RuntimeError("%d cloth vertices ended up inside the body" % cloth_report["inside_body"])
    if cloth_report["face_inside_share"] > GARMENT_FACE_INSIDE_SHARE:
        raise RuntimeError("%.1f%% of the cloth faces are inside the body (worst %.1f mm)"
                           % (100.0 * cloth_report["face_inside_share"],
                              1000.0 * cloth_report["face_inside_depth_max"]))

    np.savez_compressed(args.out,
                        bone_names=np.array(gb.OUR_BONES),
                        morph_names=np.array(gb.morph_source()[0]),
                        **{f"part_{k}_{f}": v for k, part in out.items() for f, v in part.items()}
                        if False else {},
                        **{f"{k}__{f}": np.array(v) if isinstance(v, str) else v
                           for k, part in out.items() for f, v in part.items()})
    report["bytes"] = int(os.path.getsize(args.out))
    with open(args.report, "w") as fh:
        json.dump(report, fh, indent=1)
    print("APPEARANCE " + json.dumps(report))


if __name__ == "__main__":
    main()
