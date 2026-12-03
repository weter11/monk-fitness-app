"""Sew the Lai-Shan robe on the 52-bone body with Blender's own cloth solver.

This is the drafting room, not a geometry generator. The pipeline is:

    measure    the body's real cross-sections by ray casting, so the pattern is cut for this torso
    draft      flat quad panels (cloth_patterns.py) carrying their (u, v) parameter as UV
    subdivide  a Subdivision modifier, applied, so the solve runs on clean quads
    sew        wire edges between matching boundary loops; Blender turns an edge with no face into a
               sewing spring and closes the seam itself (use_sewing_springs)
    collide    the body gets a Collision modifier at 4 mm outer thickness, cloth self-collision on
    bake       35-45 frames of Cotton cloth, then apply the modifier to freeze the folds
    weld       collapse each sewing pair, drop the sewing edges, rebuild outward normals
    skin       DataTransfer the body's own bone weights (nearest face, interpolated), 4 influences
    verify     seam closure, body penetration, fold relief, area ratio, outward facing

    blender -b --factory-startup --python cloth_sew_laishan.py -- \
        --asset app/src/main/assets/characters/humanoid_monk.glb \
        --out /tmp/garment_cloth.npz --report /tmp/garment_cloth.json --frames 45 --subdiv 2

Part identity survives the Subdivision modifier as a vertex group per part (weights interpolate;
a corner between two disconnected panels cannot bleed), and is removed again before the body's bone
weights are transferred.
"""

import argparse
import json
import math
import os
import sys
import time

import bmesh
import bpy
import numpy as np
from mathutils import Vector
from mathutils.bvhtree import BVHTree

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import cloth_patterns as patterns  # noqa: E402
from build_monk_assets import SKIN_JOINTS  # noqa: E402

PALETTE = {name: index for index, name in enumerate(SKIN_JOINTS)}

argv = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else []
ap = argparse.ArgumentParser()
ap.add_argument("--asset", required=True)
ap.add_argument("--out", required=True)
ap.add_argument("--report", required=True)
ap.add_argument("--frames", type=int, default=45)
ap.add_argument("--subdiv", type=int, default=2)
ap.add_argument("--subdiv-preview", type=int, default=-1,
                help="override the subdivision level for a fast plumbing pass; 0 disables it")
ap.add_argument("--rows", type=float, default=1.0, help="scale every panel's row count")
ap.add_argument("--render", default="")
ap.add_argument("--res", default="1000x1500")
ap.add_argument("--samples", type=int, default=24)
ap.add_argument("--no-self-collision", action="store_true")
ap.add_argument("--verbose", action="store_true", help="log every pattern and seam measurement")
ap.add_argument("--keep", default="", help="write the .blend here for inspection")
a = ap.parse_args(argv)

SUBDIV = a.subdiv if a.subdiv_preview < 0 else a.subdiv_preview


def log(message):
    print(f"[cloth] {message}", flush=True)


# --------------------------------------------------------------------------- scene & body
bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
scene.render.fps = 24
scene.frame_start, scene.frame_end = 1, a.frames
scene.unit_settings.system = "METRIC"

bpy.ops.import_scene.gltf(filepath=os.path.abspath(a.asset))
body = max((o for o in bpy.data.objects if o.type == "MESH" and len(o.vertex_groups) > 20),
           key=lambda o: len(o.data.vertices))
log(f"body={body.name} verts={len(body.data.vertices)} groups={len(body.vertex_groups)}")

# The asset carries the Ground quad inside the body mesh; a ray from inside the figure must not hit it.
ground = [i for i, m in enumerate(body.data.materials) if "ground" in m.name.lower()]
if ground:
    bm = bmesh.new()
    bm.from_mesh(body.data)
    dead = [f for f in bm.faces if f.material_index in ground]
    bmesh.ops.delete(bm, geom=dead, context="FACES")
    bm.to_mesh(body.data)
    bm.free()
    log(f"dropped ground faces={len(dead)}")

depsgraph = bpy.context.evaluated_depsgraph_get()
bvh = BVHTree.FromObject(body, depsgraph)

# A nearest-point test against the whole body finds the *arm* for a chest vertex, because a hanging
# arm sits beside the ribs. The torso gets its own tree so a robe point is measured against the
# surface it is actually meant to clear.
GROUP_NAMES = [g.name for g in body.vertex_groups]
TORSO_BONES = {"Hips", "Spine", "Chest", "Neck", "LeftShoulder", "RightShoulder",
               "LeftScapula", "RightScapula"}
torso_ids = {i for i, name in enumerate(GROUP_NAMES) if name in TORSO_BONES}
dominant = []
for vertex in body.data.vertices:
    best, best_name = -1.0, None
    for g in vertex.groups:
        if g.weight > best:
            best, best_name = g.weight, GROUP_NAMES[g.group]
    dominant.append(best_name)
body_points = [body.matrix_world @ v.co for v in body.data.vertices]
torso_faces = [tuple(p.vertices) for p in body.data.polygons
               if all(dominant[i] in TORSO_BONES for i in p.vertices)]
torso_bvh = BVHTree.FromPolygons(body_points, torso_faces, all_triangles=False)
log(f"torso collision tree faces={len(torso_faces)}")
armatures = [o for o in bpy.data.objects if o.type == "ARMATURE"]
joints = {b.name: armatures[0].matrix_world @ b.head_local for b in armatures[0].data.bones}
bbox = [body.matrix_world @ Vector(c) for c in body.bound_box]
log(f"joints={len(joints)} height={max(v.z for v in bbox):.3f} "
    f"width={max(v.x for v in bbox) - min(v.x for v in bbox):.3f}")


def cast(origin, direction):
    hit, _normal, _index, _distance = bvh.ray_cast(Vector(origin), Vector(direction), 1.2)
    return hit


def smooth(values, window=9):
    values = np.asarray(values, float)
    if len(values) < window:
        return values
    kernel = np.ones(window) / window
    padded = np.concatenate([values[:window][::-1], values, values[-window:][::-1]])
    return np.convolve(padded, kernel, mode="same")[window:-window]


def measure(centre_of_z, z_lo, z_hi, samples=170):
    """Lateral half width and front/back depths per height, from the real surface."""
    zs = np.linspace(z_lo, z_hi, samples)
    cx = np.zeros(samples)
    cy = np.zeros(samples)
    ax = np.zeros(samples)
    ayf = np.zeros(samples)
    ayb = np.zeros(samples)
    previous = None
    for i, z in enumerate(zs):
        x_c, y_c = centre_of_z(float(z))
        origin = (x_c, y_c, float(z))
        right, left = cast(origin, (1, 0, 0)), cast(origin, (-1, 0, 0))
        front, back = cast(origin, (0, -1, 0)), cast(origin, (0, 1, 0))
        half_w, d_f, d_b = previous if previous else (0.14, 0.10, 0.10)
        if right is not None and left is not None:
            half_w = max(0.02, (right.x - left.x) / 2)
        if front is not None:
            d_f = max(0.02, y_c - front.y)
        if back is not None:
            d_b = max(0.02, back.y - y_c)
        previous = (half_w, d_f, d_b)
        cx[i], cy[i], ax[i], ayf[i], ayb[i] = x_c, y_c, half_w, d_f, d_b
    return patterns.Section(zs, smooth(cx), smooth(cy), smooth(ax), smooth(ayf), smooth(ayb))


torso = measure(lambda z: (0.0, -0.02), 0.88, 1.50)


def extend_below(section, z_min):
    """Carry the lowest measured section down: below the crotch a lateral ray leaves the figure."""
    return patterns.Section(np.concatenate([[z_min], section.z]),
                             np.concatenate([[section.cx[0]], section.cx]),
                             np.concatenate([[section.cy[0]], section.cy]),
                             np.concatenate([[section.ax[0]], section.ax]),
                             np.concatenate([[section.ay_front[0]], section.ay_front]),
                             np.concatenate([[section.ay_back[0]], section.ay_back]))


torso = extend_below(torso, 0.62)
arm_l = measure(lambda z: (joints["LeftArm"].x, joints["LeftArm"].y), 1.00, 1.47)
arm_r = measure(lambda z: (joints["RightArm"].x, joints["RightArm"].y), 1.00, 1.47)
leg_l = measure(lambda z: (joints["LeftUpLeg"].x, joints["LeftUpLeg"].y), 0.11, 1.02)
leg_r = measure(lambda z: (joints["RightUpLeg"].x, joints["RightUpLeg"].y), 0.11, 1.02)
log(f"torso hem={torso.at(0.70)[2]:.3f} waist={torso.at(1.02)[2]:.3f} chest={torso.at(1.30)[2]:.3f} "
    f"arm={arm_l.at(1.20)[2]:.3f} leg={leg_l.at(0.50)[2]:.3f}")

def surface_offset(point, offset):
    """Push a point onto the body surface plus an offset along its own normal."""
    hit, normal, _index, _distance = bvh.find_nearest(Vector(point), 0.30)
    if hit is None:
        return np.asarray(point, float)
    return np.asarray(hit + normal * offset, float)


rows = a.rows
laishan = patterns.Laishan(torso, arm_l, arm_r, leg_l, leg_r, surface=surface_offset, params={
    "rows_body": max(8, int(round(26 * rows))),
    "rows_sleeve": max(6, int(round(16 * rows))),
    "rows_leg": max(8, int(round(20 * rows))),
})
def ensure_clearance(panel, minimum):
    """Lift only the vertices that are inside the body (or closer than the ease) onto its offset.

    A coarse quad can pass through the sternum between two vertices that are both outside it, so a
    vertex-only clearance test is not enough; this keeps the drafted volume and corrects the pokes
    instead of shrink-wrapping the whole panel onto the skin.
    """
    grid = panel.grid.reshape(-1, 3).copy()
    lifted = 0
    for i, point in enumerate(grid):
        hit, normal, _index, _distance = torso_bvh.find_nearest(Vector(point), 0.35)
        if hit is None:
            continue
        deficit = minimum - (Vector(point) - hit).dot(normal)
        if deficit > 0.0:
            # A bounded push along the surface normal: snapping to the nearest surface point would
            # jump a vertex to whatever body part happens to be closest and tear the panel apart.
            grid[i] = point + np.array(normal) * min(deficit, 0.025)
            lifted += 1
    panel.grid = grid.reshape(panel.grid.shape)
    return lifted


CLEARANCE = {"Tunic": 0.030, "Sleeve": 0.022, "Trousers": 0.040, "ShinWrap": 0.014,
             "Sash": 0.030}
lifted = {}
for name, panel in laishan.panels.items():
    key = ("Tunic" if name.startswith(("Tunic_", "Sleeve_")) else
           "Trousers" if name.startswith("Trousers") else
           "ShinWrap" if name.startswith("ShinWrap") else "Sash")
    lifted[name] = ensure_clearance(panel, CLEARANCE[key])
log("clearance lifted " + json.dumps({k: v for k, v in lifted.items() if v}))
log(f"draft vertices={laishan.summary()['total_vertices']} seams={len(laishan.seams)}")
if a.verbose:
    for _name, _panel in list(laishan.panels.items())[:4]:
        _uv, _co = _panel.texcoords, _panel.vertices
        _u0, _u1 = _uv[:, 0] < 1e-9, _uv[:, 0] > 1 - 1e-9
        _t = _uv[:, 1] > 1 - 1e-9
        log(f"PATTERN {_name}: u0={_co[_u0][:1].round(3).tolist()} "
            f"u1top={_co[_u1 & _t][:1].round(3).tolist()}")

# --------------------------------------------------------------------------- panels -> objects
GROUPS = {
    "tunic": ["Tunic_Back", "Tunic_FrontR", "Tunic_FrontL", "Sleeve_L", "Sleeve_R"],
    "trousers": ["Trousers_L", "Trousers_R"],
    "wraps": ["ShinWrap_L", "ShinWrap_R"],
    "sash": ["Sash_Band", "Sash_Tail_L", "Sash_Tail_R"],
}


def part_of(panel_name):
    if panel_name.startswith(("Tunic_", "Sleeve_")):
        return "Tunic"
    if panel_name.startswith("Trousers_"):
        return "Trousers"
    if panel_name.startswith("ShinWrap_"):
        return panel_name
    return panel_name


def new_object(name, panels):
    verts, faces = [], []
    base = 0
    for panel in panels:
        verts.append(panel.vertices)
        faces.extend(tuple(index + base for index in face) for face in panel.faces)
        base += len(panel.vertices)
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata(np.concatenate(verts).tolist(), [], faces)

    # Two charts: "pattern" keeps each panel's own (u, v) so a seam can be ranked along it, and
    # "UVMap" packs the panels into an atlas so the shipped garment has a non-overlapping chart.
    local = np.concatenate([p.texcoords for p in panels])
    cols = 4
    rows = int(math.ceil(len(panels) / cols))
    margin = 0.03
    atlas = np.zeros_like(local)
    for k, panel in enumerate(panels):
        col, row = k % cols, k // cols
        first = sum(len(other.vertices) for other in panels[:k])
        count = len(panel.vertices)
        atlas[first:first + count, 0] = (col + margin + local[first:first + count, 0]
                                         * (1 - 2 * margin)) / cols
        atlas[first:first + count, 1] = (row + margin + local[first:first + count, 1]
                                         * (1 - 2 * margin)) / rows

    uv_map = mesh.uv_layers.new(name="UVMap")
    uv_pattern = mesh.uv_layers.new(name="pattern")
    for loop in mesh.loops:
        index = loop.vertex_index
        uv_map.data[loop.index].uv = atlas[index]
        uv_pattern.data[loop.index].uv = local[index]
    mesh.update()

    ob = bpy.data.objects.new(name, mesh)
    scene.collection.objects.link(ob)
    base = 0
    for panel in panels:
        for prefix, label in (("P_", part_of(panel.name)), ("A_", panel.name)):
            vg = ob.vertex_groups.get(prefix + label) or ob.vertex_groups.new(name=prefix + label)
            vg.add(list(range(base, base + len(panel.vertices))), 1.0, "REPLACE")
        base += len(panel.vertices)
    return ob


objects = {key: new_object(key, [laishan.panels[n] for n in names]) for key, names in GROUPS.items()}


def apply_subdivision(ob):
    if SUBDIV <= 0:
        return
    bpy.context.view_layer.objects.active = ob
    mod = ob.modifiers.new("Subdivision", "SUBSURF")
    mod.levels = SUBDIV
    mod.render_levels = SUBDIV
    mod.uv_smooth = "PRESERVE_BOUNDARIES"
    mod.use_limit_surface = False
    bpy.ops.object.modifier_apply(modifier=mod.name)


for ob in objects.values():
    apply_subdivision(ob)
    log(f"{ob.name}: verts={len(ob.data.vertices)} quads={len(ob.data.polygons)}")


def vertex_uv(mesh, layer_name="pattern"):
    uv = np.zeros((len(mesh.vertices), 2))
    layer = mesh.uv_layers[layer_name].data
    for loop, l in enumerate(mesh.loops):
        uv[l.vertex_index] = layer[loop].uv
    return uv


def group_ids(ob, prefix):
    """Each vertex's strongest group whose name starts with the prefix (subdivision interpolates)."""
    groups = [(g.index, g.name[len(prefix):]) for g in ob.vertex_groups if g.name.startswith(prefix)]
    best = np.zeros(len(ob.data.vertices))
    ids = np.zeros(len(ob.data.vertices), dtype=object)
    for v in ob.data.vertices:
        for g in v.groups:
            for index, name in groups:
                if g.group == index and g.weight >= best[v.index]:
                    best[v.index] = g.weight
                    ids[v.index] = name
    return list(ids)


def part_ids(ob):
    return group_ids(ob, "P_")


def panel_ids(ob):
    return group_ids(ob, "A_")


# --------------------------------------------------------------------------- seams
def edge_vertices(ob, panel_name, side, span):
    """One panel's boundary vertices on one side, ordered along the edge and clipped to a span."""
    uv = vertex_uv(ob.data)
    tol = 2e-4
    owner = np.array([name == panel_name for name in panel_ids(ob)])
    if side in ("left", "right"):
        mask = owner & (np.abs(uv[:, 0] - (0.0 if side == "left" else 1.0)) < tol)
        param = uv[:, 1]
    else:
        mask = owner & (np.abs(uv[:, 1] - (0.0 if side == "bottom" else 1.0)) < tol)
        param = uv[:, 0]
    lo, hi = min(span), max(span)
    index = np.nonzero(mask & (param >= lo - tol) & (param <= hi + tol))[0]
    index = index[np.argsort(param[index])]
    return index[::-1] if span[0] > span[1] else index


def sew_pairs(panels, seams):
    where = {name: key for key, names in GROUPS.items() for name in names}
    out = []
    seen = set()
    for seam in seams:
        (a_panel, a_edge, a_span, a_rev), (b_panel, b_edge, b_span, b_rev) = seam.sides()
        ob = objects[where[a_panel.name]]
        if objects[where[b_panel.name]] is not ob:
            raise SystemExit(f"seam {seam.label} crosses objects; the solver needs one mesh")
        idx_a = edge_vertices(ob, a_panel.name, a_edge, a_span)
        idx_b = edge_vertices(ob, b_panel.name, b_edge, b_span)
        if len(idx_a) != len(idx_b):
            raise SystemExit(f"seam {seam.label}: {len(idx_a)} vs {len(idx_b)} boundary vertices")
        if a_rev:
            idx_a = idx_a[::-1]
        if b_rev:
            idx_b = idx_b[::-1]
        # Two spans that meet at a row (the armpit) both claim the vertex pair on it; a pair only
        # needs one sewing spring, and welding it twice would merge a vertex that is already gone.
        keep_a, keep_b = [], []
        for i, j in zip(idx_a, idx_b):
            key = (ob.name, min(int(i), int(j)), max(int(i), int(j)))
            if key in seen:
                continue
            seen.add(key)
            keep_a.append(int(i))
            keep_b.append(int(j))
        out.append((ob, seam.label, np.array(keep_a, int), np.array(keep_b, int)))
    return out


seams = sew_pairs(laishan.panels, laishan.seams)
log("seam counts " + json.dumps({label: int(len(idx)) for _, label, idx, _ in seams}))

for ob, label, idx_a, idx_b in seams:
    bm = bmesh.new()
    bm.from_mesh(ob.data)
    bm.verts.ensure_lookup_table()
    for i, j in zip(idx_a, idx_b):
        bm.edges.new((bm.verts[int(i)], bm.verts[int(j)]))
    bm.to_mesh(ob.data)
    bm.free()
    ob.data.update()
log(f"sewing springs={sum(len(idx) for _, _, idx, _ in seams)}")
if a.verbose:
    for ob, label, ia, ib in seams:
        co = np.array([v.co[:] for v in ob.data.vertices])
        gap = np.linalg.norm(co[ia] - co[ib], axis=1)
        log(f"  rest {label}: n={len(gap)} max={gap.max()*1000:.1f}mm "
            f"mean={gap.mean()*1000:.1f}mm")

# --------------------------------------------------------------------------- pins, cinch, collision
def group(ob, name, weights):
    vg = ob.vertex_groups.get(name) or ob.vertex_groups.new(name=name)
    for index, weight in weights:
        vg.add([int(index)], float(weight), "REPLACE")
    return vg


def z_of(ob):
    return np.array([v.co[2] for v in ob.data.vertices])


tunic = objects["tunic"]
uv_t = vertex_uv(tunic.data)
owner = panel_ids(tunic)
# A robe is carried by its yoke, and only the body panels have one: a pinned sleeve row would weld
# the armpit seam open, since both ends of a sewing pair would then be immovable.
body_panels = {"Tunic_Back", "Tunic_FrontR", "Tunic_FrontL"}
group(tunic, "pin", [(i, 0.75 if v > 0.94 else 0.4) for i, (u, v) in enumerate(uv_t)
                     if v > 0.88 and owner[i] in body_panels])
z_t = z_of(tunic)
group(tunic, "cinch", [(i, float(np.clip(1.0 - abs(z - 1.015) / 0.055, 0.0, 1.0)))
                       for i, z in enumerate(z_t) if 0.96 <= z <= 1.07])

trousers = objects["trousers"]
z_p = z_of(trousers)
# The tubes start below the crotch: at hip height the legs are one pelvis, and a leg-sized ring
# there is inside the body, which is what threw the trousers apart in the first place.
group(trousers, "pin", [(i, 0.9) for i, z in enumerate(z_p) if z > 0.925])
# Only the ankle gathers: the waist is carried on the hips, and shrinking it pulled the tubes into
# the pelvis until the solver threw them apart.
group(trousers, "cinch", [(i, float(np.clip(1.0 - abs(z - 0.185) / 0.065, 0.0, 1.0)))
                          for i, z in enumerate(z_p) if 0.12 <= z <= 0.25])

sash = objects["sash"]
uv_s = vertex_uv(sash.data)
group(sash, "pin", [(i, 1.0 if v > 0.97 and u > 0.5 else 0.6)
                    for i, (u, v) in enumerate(uv_s) if v > 0.90])

body.modifiers.new("Collision", "COLLISION")
collision = body.collision
collision.thickness_outer = 0.004
collision.thickness_inner = 0.004
collision.cloth_friction = 1.0
collision.damping = 0.15

COTTON = dict(quality=10, mass=0.240, tension_stiffness=15.0, compression_stiffness=15.0,
              shear_stiffness=15.0, bending_stiffness=0.5, tension_damping=5.0,
              compression_damping=5.0, shear_damping=5.0, air_damping=1.0,
              bending_damping=0.5)

for key, ob in objects.items():
    bpy.context.view_layer.objects.active = ob
    mod = ob.modifiers.new("Cloth", "CLOTH")
    settings = mod.settings
    for name, value in COTTON.items():
        setattr(settings, name, value)
    settings.use_sewing_springs = True
    settings.sewing_force_max = 12.0
    settings.vertex_group_mass = "pin"
    settings.pin_stiffness = 1.0
    settings.vertex_group_shrink = "cinch" if ob.vertex_groups.get("cinch") else ""
    settings.shrink_min = 0.0
    cs = mod.collision_settings
    # The trouser tubes hang outside the legs with clearance; letting the body push on them only
    # inflated the seam, because a wide leg tube cannot slide over a narrowing thigh.
    cs.use_collision = key != "trousers"
    cs.distance_min = 0.004
    cs.friction = 1.0
    cs.collision_quality = 4
    cs.use_self_collision = not a.no_self_collision
    cs.self_distance_min = 0.004
    cs.self_friction = 1.0
    log(f"{key}: pin={settings.vertex_group_mass} shrink={settings.vertex_group_shrink or '-'} "
        f"self_collision={cs.use_self_collision}")

initial = {key: np.array([v.co[:] for v in ob.data.vertices]) for key, ob in objects.items()}

# --------------------------------------------------------------------------- bake
def evaluated_vertices(ob):
    deps = bpy.context.evaluated_depsgraph_get()
    evaluated = ob.evaluated_get(deps)
    mesh = evaluated.to_mesh()
    co = np.empty(len(mesh.vertices) * 3)
    mesh.vertices.foreach_get("co", co)
    evaluated.to_mesh_clear()
    return co.reshape(-1, 3)


def seam_gaps():
    gaps = []
    for ob, label, idx_a, idx_b in seams:
        co = evaluated_vertices(ob)
        gap = np.linalg.norm(co[idx_a] - co[idx_b], axis=1)
        gaps.append((label, float(gap.max()), float(gap.mean())))
    return gaps


start = time.time()
closure_log = []
for frame in range(1, a.frames + 1):
    # Settle under a fraction of gravity first: dropped straight into 9.81 the panels can lock into a
    # collapsed basin (folded inside the chest) that no later frame recovers from.
    stage = 0.25 if frame <= 12 else 1.0
    for ob in objects.values():
        ob.modifiers["Cloth"].settings.gravity = (0.0, 0.0, -9.81 * stage)
    scene.frame_set(frame)
    if frame == 1 or frame % 5 == 0 or frame == a.frames:
        gaps = seam_gaps()
        entry = {"frame": frame,
                 "max_mm": round(max(g[1] for g in gaps) * 1000, 2),
                 "mean_mm": round(float(np.mean([g[2] for g in gaps])) * 1000, 2)}
        closure_log.append(entry)
        log(f"frame {frame}: seam max={entry['max_mm']}mm mean={entry['mean_mm']}mm")
        if frame == 1:
            for ob, label, ia, ib in seams:
                co = evaluated_vertices(ob)
                gap = np.linalg.norm(co[ia] - co[ib], axis=1)
                worst = int(np.argmax(gap))
                log(f"  {label}: n={len(gap)} max={gap.max()*1000:.1f}mm at rank {worst} "
                    f"a={np.round(co[ia[worst]], 3).tolist()} b={np.round(co[ib[worst]], 3).tolist()}")
bake_seconds = time.time() - start
log(f"baked {a.frames} frames in {bake_seconds:.1f}s")

displacement = {}
for key, ob in objects.items():
    bpy.context.view_layer.objects.active = ob
    bpy.ops.object.modifier_apply(modifier="Cloth")
    co = np.array([v.co[:] for v in ob.data.vertices])
    displacement[key] = round(float(np.percentile(
        np.linalg.norm(co - initial[key], axis=1), 95)) * 1000, 2)

closure = {}
for ob, label, idx_a, idx_b in seams:
    co = np.array([v.co[:] for v in ob.data.vertices])
    gap = np.linalg.norm(co[idx_a] - co[idx_b], axis=1)
    closure[label] = {"max_mm": round(float(gap.max()) * 1000, 3),
                      "mean_mm": round(float(gap.mean()) * 1000, 3), "pairs": int(len(gap))}
log("closure max " + json.dumps({k: v["max_mm"] for k, v in closure.items()}))
if a.verbose:
    for ob, label, idx_a, idx_b in seams:
        co = np.array([v.co[:] for v in ob.data.vertices])
        gap = np.linalg.norm(co[idx_a] - co[idx_b], axis=1)
        worst = int(np.argmax(gap))
        log(f"  final {label}: max={gap.max()*1000:.1f}mm rank={worst} "
            f"a={np.round(co[idx_a[worst]], 3).tolist()} "
            f"b={np.round(co[idx_b[worst]], 3).tolist()}")

def orient_outward(ob):
    """Flip faces whose normal points into the body.

    Mirrored panels wind the opposite way, and `recalc_face_normals` only makes an open surface
    *consistent*: on its own it can settle inside-out, which is what a mirrored leg does.
    """
    flipped = 0
    for polygon in ob.data.polygons:
        centre = ob.matrix_world @ polygon.center
        hit, normal, _index, _distance = bvh.find_nearest(centre, 0.4)
        if hit is None:
            continue
        if polygon.normal.dot(normal) < 0.0:
            polygon.flip()
            flipped += 1
    ob.data.update()
    return flipped


# --------------------------------------------------------------------------- weld & normals
def weld(ob, pairs, threshold=0.0025):
    """Collapse each sewing pair, then drop the wire edges the solver needed."""
    ids = part_ids(ob)
    panels_of = panel_ids(ob)
    bm = bmesh.new()
    bm.from_mesh(ob.data)
    bm.verts.ensure_lookup_table()
    # BMVert addresses are captured before any merge: pointmerge shortens the sequence, so a later
    # positional lookup would address the wrong vertex (or run off the end).
    ordered = list(bm.verts)
    part_by_vert = {v: ids[v.index] for v in ordered}
    panel_by_vert = {v: panels_of[v.index] for v in ordered}
    merged = 0
    for i, j in pairs:
        va, vb = ordered[int(i)], ordered[int(j)]
        if not (va.is_valid and vb.is_valid):
            continue
        if (va.co - vb.co).length > threshold:
            continue
        bmesh.ops.pointmerge(bm, verts=[va, vb], merge_co=(va.co + vb.co) / 2)
        merged += 1
    loose = [e for e in bm.edges if not e.link_faces]
    if loose:
        bmesh.ops.delete(bm, geom=loose, context="EDGES")
    bmesh.ops.recalc_face_normals(bm, faces=bm.faces)
    bm.verts.index_update()
    survivors = [part_by_vert[v] for v in bm.verts]
    surviving_panels = [panel_by_vert[v] for v in bm.verts]
    bm.to_mesh(ob.data)
    bm.free()
    ob.data.update()
    ob["panel_ids"] = surviving_panels
    log(f"{ob.name}: welded {merged}/{len(pairs)} pairs, verts={len(ob.data.vertices)}, "
        f"tris={len(ob.data.polygons) * 2}")
    return survivors, merged, len(pairs)


welded = {}
for key, ob in objects.items():
    pairs = [(int(i), int(j)) for target, _, ia, ib in seams if target is ob
             for i, j in zip(ia, ib)]
    surviving, merged, tagged = weld(ob, pairs)
    welded[ob.name] = {"welded": int(merged), "pairs": int(tagged)}
    flipped = orient_outward(ob)
    if flipped:
        log(f"{ob.name}: flipped {flipped} inward faces")
    for vg in [g for g in ob.vertex_groups if g.name.startswith(("P_", "A_"))]:
        ob.vertex_groups.remove(vg)
    ob["part_ids"] = surviving


def mesh_health(ob):
    bm = bmesh.new()
    bm.from_mesh(ob.data)
    non_manifold = sum(1 for e in bm.edges if len(e.link_faces) > 2)
    boundary = sum(1 for e in bm.edges if len(e.link_faces) == 1)
    bm.free()
    return {"non_manifold": non_manifold, "boundary": boundary}


health = {key: mesh_health(ob) for key, ob in objects.items()}
log("mesh " + json.dumps(health))

# --------------------------------------------------------------------------- weights
body_groups = [g.name for g in body.vertex_groups]
armature = armatures[0] if armatures else None
for key, ob in objects.items():
    for name in body_groups:
        if ob.vertex_groups.get(name) is None:
            ob.vertex_groups.new(name=name)
    bpy.context.view_layer.objects.active = ob
    transfer = ob.modifiers.new("Weights", "DATA_TRANSFER")
    transfer.object = body
    transfer.use_vert_data = True
    transfer.data_types_verts = {"VGROUP_WEIGHTS"}
    transfer.vert_mapping = "POLYINTERP_NEAREST"
    transfer.layers_vgroup_select_src = "ALL"
    transfer.layers_vgroup_select_dst = "NAME"
    transfer.mix_mode = "REPLACE"
    bpy.ops.object.datalayout_transfer(modifier=transfer.name)
    bpy.ops.object.modifier_apply(modifier=transfer.name)
    if armature is not None:
        skin = ob.modifiers.new("Armature", "ARMATURE")
        skin.object = armature
        skin.use_vertex_groups = True
    log(f"{ob.name}: skin groups={len(ob.vertex_groups)}")

ARM_BONES = {"LeftArm", "LeftForeArm", "LeftHand", "RightArm", "RightForeArm", "RightHand",
             "LeftHandThumb", "LeftHandIndex", "LeftHandMiddle", "LeftHandRing", "LeftHandPinky",
             "RightHandThumb", "RightHandIndex", "RightHandMiddle", "RightHandRing", "RightHandPinky"}
TORSO_ONLY = {"Hips", "Spine", "Chest", "Neck", "Head"}
if "panel_ids" in ob:
    panels_of = list(ob["panel_ids"])
    index_of = {g.index: g.name for g in ob.vertex_groups}
    for v in ob.data.vertices:
        panel = panels_of[v.index]
        banned = ARM_BONES if panel.startswith(("Tunic_Back", "Tunic_Front")) else (
            TORSO_ONLY if panel.startswith("Sleeve_") else set())
        if not banned:
            continue
        kept = [(g.group, g.weight) for g in v.groups if index_of.get(g.group) not in banned]
        total = sum(weight for _, weight in kept)
        for g in list(v.groups):
            if index_of.get(g.group) in banned:
                ob.vertex_groups[g.group].remove([v.index])
        if total > 1e-6:
            for group, weight in kept:
                ob.vertex_groups[group].add([v.index], weight / total, "REPLACE")
        else:
            fallback = "Chest" if not panel.startswith("Sleeve_") else (
                "LeftArm" if "_L" in panel else "RightArm")
            group = ob.vertex_groups.get(fallback)
            if group is not None:
                group.add([v.index], 1.0, "REPLACE")
    log(f"{ob.name}: cross-part influences removed by panel")

# --------------------------------------------------------------------------- measurements
def body_signed_distance(points, limit=4000):
    """Negative when a point sits inside the body surface. Sampled when the mesh is dense."""
    step = max(1, len(points) // limit)
    sample = points[::step]
    out = np.zeros(len(points))
    values = []
    for p in sample:
        hit, normal, _index, _distance = bvh.find_nearest(Vector(p), 0.35)
        values.append(0.05 if hit is None else (Vector(p) - hit).dot(normal))
    values = np.array(values)
    out[::step] = values[:len(out[::step])]
    return out[::step]


def laplacian_relief(ob, iterations=6):
    """High-frequency relief: how far each vertex sits from its smoothed neighbourhood."""
    mesh = ob.data
    co = np.array([v.co[:] for v in mesh.vertices])
    edges = np.array([e.vertices[:] for e in mesh.edges]) if len(mesh.edges) else np.zeros((0, 2), int)
    if len(edges) == 0:
        return np.zeros(len(co))
    src = np.concatenate([edges[:, 0], edges[:, 1]])
    dst = np.concatenate([edges[:, 1], edges[:, 0]])
    order = np.argsort(src, kind="stable")
    src, dst = src[order], dst[order]
    start = np.searchsorted(src, np.arange(len(co) + 1))
    counts = np.maximum(np.diff(start), 1)[:, None]
    smoothed = co.copy()
    for _ in range(iterations):
        smoothed = np.add.reduceat(smoothed[dst], start[:-1], axis=0) / counts
    return np.linalg.norm(co - smoothed, axis=1)


def outward_share(ob, limit=1600):
    polygons = ob.data.polygons
    step = max(1, len(polygons) // limit)
    good = total = 0
    for index in range(0, len(polygons), step):
        polygon = polygons[index]
        centre = ob.matrix_world @ polygon.center
        hit, normal, _i, _d = bvh.find_nearest(centre, 0.4)
        total += 1
        if hit is None or polygon.normal.dot(normal) > 0.0:
            good += 1
    return good / max(1, total)


def coverage(ob, z_lo, z_hi, x_lo, x_hi, steps=18):
    """Share of a frontal probe grid where the garment is the *outermost* surface.

    A garment that exists but sits behind the skin is a hole you can see; counting garment hits
    alone would call that covered, so each probe compares the garment's first hit with the body's.
    """
    deps = bpy.context.evaluated_depsgraph_get()
    tree = BVHTree.FromObject(ob, deps)
    visible = total = 0
    front = min((ob.matrix_world @ v.co).y for v in ob.data.vertices) - 0.05
    for zi in range(steps):
        z = z_lo + (z_hi - z_lo) * (zi + 0.5) / steps
        for xi in range(steps):
            x = x_lo + (x_hi - x_lo) * (xi + 0.5) / steps
            total += 1
            cloth = tree.ray_cast(Vector((x, front, z)), Vector((0, 1, 0)), 1.0)
            skin = bvh.ray_cast(Vector((x, front, z)), Vector((0, 1, 0)), 1.0)
            if cloth[0] is not None and (skin[0] is None or cloth[3] < skin[3]):
                visible += 1
    return visible / max(1, total)


metrics = {}
for key, ob in objects.items():
    co = np.array([v.co[:] for v in ob.data.vertices])
    signed = body_signed_distance(co)
    relief = laplacian_relief(ob)
    metrics[key] = {
        "vertices": int(len(co)),
        "triangles": int(len(ob.data.polygons) * 2),
        "inside_body_mm": round(float(signed.min()) * 1000, 2),
        "inside_body_samples_under_2mm": round(float((signed < -0.002).mean()), 4),
        "relief_p95_mm": round(float(np.percentile(relief, 95)) * 1000, 2),
        "relief_max_mm": round(float(relief.max()) * 1000, 2),
        "area_m2": round(float(sum(p.area for p in ob.data.polygons)), 4),
        "outward_share": round(outward_share(ob), 4),
        "displacement_p95_mm": displacement[key],
        "mesh": health[key],
    }
    if key == "tunic":
        metrics[key]["chest_coverage"] = round(coverage(ob, 0.78, 1.38, -0.14, 0.14), 3)
        metrics[key]["back_coverage"] = round(coverage(ob, 0.78, 1.38, -0.14, 0.14), 3)
log("metrics " + json.dumps(metrics))

# --------------------------------------------------------------------------- export
def prune(weights, limit=4):
    order = np.argsort(-weights, axis=1)[:, :limit]
    joints_out = order.astype(np.uint8)
    values = np.take_along_axis(weights, order, axis=1)
    values /= np.maximum(values.sum(axis=1, keepdims=True), 1e-9)
    return joints_out, values.astype(np.float32)


payload = {}
summary_parts = {}
for key, ob in objects.items():
    mesh = ob.data
    co = np.array([v.co[:] for v in mesh.vertices])
    normals = np.array([tuple(v.normal) for v in mesh.vertices])
    uv = vertex_uv(mesh, "UVMap")
    group_index = {g.index: g.name for g in ob.vertex_groups}
    full = np.zeros((len(co), len(SKIN_JOINTS)), np.float32)
    for v in mesh.vertices:
        for g in v.groups:
            name = group_index.get(g.group)
            if name in PALETTE:
                full[v.index, PALETTE[name]] = g.weight
    totals = full.sum(axis=1, keepdims=True)
    orphans = int((totals[:, 0] <= 1e-6).sum())
    full /= np.maximum(totals, 1e-9)
    joint_slots, weight_slots = prune(full)

    triangles = []
    for polygon in mesh.polygons:
        vertices = list(polygon.vertices)
        for k in range(1, len(vertices) - 1):
            triangles.append((vertices[0], vertices[k], vertices[k + 1]))
    triangles = np.array(triangles, np.int64)

    ids = list(ob["part_ids"])
    for part in sorted(set(ids)):
        mask = np.array([p == part for p in ids])
        vertex_ids = np.nonzero(mask)[0]
        remap = -np.ones(len(mask), np.int64)
        remap[vertex_ids] = np.arange(len(vertex_ids))
        faces = triangles[np.all(mask[triangles], axis=1)]
        payload[f"{part}/vertices"] = co[vertex_ids].astype(np.float32)
        payload[f"{part}/normals"] = normals[vertex_ids].astype(np.float32)
        payload[f"{part}/uv"] = uv[vertex_ids].astype(np.float32)
        payload[f"{part}/faces"] = remap[faces].astype(np.int64)
        payload[f"{part}/joints"] = joint_slots[vertex_ids]
        payload[f"{part}/weights"] = weight_slots[vertex_ids]
        summary_parts[part] = {"vertices": int(len(vertex_ids)), "triangles": int(len(faces)),
                               "orphan_weights": orphans}
payload["parts"] = np.array(sorted(summary_parts), dtype=object)
np.savez_compressed(a.out, **payload)

report = {
    "asset": os.path.abspath(a.asset),
    "subdivision": SUBDIV,
    "frames": a.frames,
    "sewing_force_max": 12.0,
    "collision_outer_mm": 4.0,
    "self_collision": not a.no_self_collision,
    "bake_seconds": round(bake_seconds, 1),
    "pattern": laishan.summary(),
    "seam_pairs": {label: int(len(idx)) for _, label, idx, _ in seams},
    "closure": closure,
    "welded": welded,
    "closure_log": closure_log,
    "metrics": metrics,
    "parts": summary_parts,
}
with open(a.report, "w") as handle:
    json.dump(report, handle, indent=1)
log("wrote " + a.out)

if a.keep:
    bpy.ops.wm.save_as_mainfile(filepath=a.keep)
    log("saved " + a.keep)

if a.render:
    import render_cloth as preview  # noqa: E402
    preview.shoot_all(a.render, a.res, a.samples, objects, body)
