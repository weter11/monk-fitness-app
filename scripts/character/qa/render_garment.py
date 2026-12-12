"""Render the monk's cut garment on the body, in a pose, from the palettes the runtime publishes.

    blender --background --factory-startup --python scripts/character/qa/render_garment.py -- \
        --body-npz /tmp/monk-qa/monk_body.npz --garment-npz /tmp/monk-qa/garment.npz \
        --poses /tmp/monk-qa/poses --out /tmp/monk-qa/renders --views front,q34,side

    Every path is a CLI flag with a scratch default; --scratch sets the base for all of them.

The deformation is linear blend skinning over `poses/<label>.json`'s `bones` array — the same 63
4x4 blocks the runtime hands Filament — so a sleeve that tears here tears on the handset. The
garment colours come from the exporter's own albedo table, so the render cannot drift from the asset.
"""
import argparse
import json
import os
import sys
import tempfile

import bpy
import numpy as np
from mathutils import Vector

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))
MPFB = os.path.join(REPO, "scripts", "character", "mpfb")
sys.path.insert(0, MPFB)
from build_monk_assets import GARMENT_ALBEDO, SKIN_JOINTS, linear  # noqa: E402

argv = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else []
ap = argparse.ArgumentParser()
default_scratch = os.path.join(tempfile.gettempdir(), "monk-qa")
ap.add_argument("--scratch", default=default_scratch, help="base directory for npz, poses and renders")
ap.add_argument("--body-npz", default=None)
ap.add_argument("--garment-npz", default=None)
ap.add_argument("--poses", default=None)
ap.add_argument("--out", default=None)
ap.add_argument("--labels", default="bind,idle,squat,jack")
ap.add_argument("--views", default="front,q34,side")
ap.add_argument("--res", default="760x1180")
ap.add_argument("--samples", type=int, default=24)
a = ap.parse_args(argv)
a.body_npz = a.body_npz or os.path.join(a.scratch, "monk_body.npz")
a.garment_npz = a.garment_npz or os.path.join(a.scratch, "garment.npz")
a.poses = a.poses or os.path.join(a.scratch, "poses")
a.out = a.out or os.path.join(a.scratch, "renders")

body = np.load(a.body_npz, allow_pickle=True)
garment = np.load(a.garment_npz, allow_pickle=True)
parts = [str(name) for name in garment["parts"]]
body_pos = body["positions"].astype(np.float64)
body_faces = body["faces"].astype(np.int64)


def palette(label):
    data = json.load(open(os.path.join(a.poses, label + ".json")))
    flat = np.array(data["bones"], np.float64).reshape(-1, 4, 4)
    return np.transpose(flat, (0, 2, 1))


def skin(positions, joints, weights, matrices):
    hom = np.concatenate([positions, np.ones((len(positions), 1))], axis=1)
    out = np.zeros((len(positions), 3))
    for slot in range(joints.shape[1]):
        w = weights[:, slot]
        sel = w > 1e-6
        if not sel.any():
            continue
        m = matrices[joints[sel, slot].astype(np.int64)]
        out[sel] += w[sel, None] * np.einsum("nij,nj->ni", m, hom[sel])[:, :3]
    return out


def to_blender(points):
    """glTF is Y-up and faces +Z; the preview scene is Z-up and the figure should face -Y."""
    return np.column_stack([points[:, 0], -points[:, 2], points[:, 1]])


bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
scene.render.engine = "CYCLES"
scene.cycles.device = "CPU"
scene.cycles.samples = a.samples
scene.cycles.use_denoising = False
scene.render.film_transparent = False
scene.render.resolution_x, scene.render.resolution_y = (int(v) for v in a.res.split("x"))
world = bpy.data.worlds.new("W")
world.use_nodes = True
world.node_tree.nodes["Background"].inputs[0].default_value = (0.05, 0.06, 0.08, 1.0)
world.node_tree.nodes["Background"].inputs[1].default_value = 0.55
scene.view_settings.view_transform = "Standard"
scene.world = world

mesh = bpy.data.meshes.new("Body")
mesh.from_pydata(to_blender(body_pos).tolist(), [], body_faces.tolist())
mesh.update()
body_obj = bpy.data.objects.new("Body", mesh)
skin_mat = bpy.data.materials.new("Skin")
skin_mat.use_nodes = True
skin_bsdf = skin_mat.node_tree.nodes["Principled BSDF"]
skin_bsdf.inputs["Base Color"].default_value = (0.36, 0.20, 0.12, 1.0)
skin_bsdf.inputs["Roughness"].default_value = 0.55
mesh.materials.append(skin_mat)
scene.collection.objects.link(body_obj)

garment_objects = {}
for name in parts:
    v = garment[name + "/vertices"]
    f = garment[name + "/faces"]
    m = bpy.data.meshes.new(name)
    m.from_pydata(to_blender(v).tolist(), [], f.tolist())
    m.update()
    o = bpy.data.objects.new(name, m)
    material = bpy.data.materials.new("M_" + name)
    material.use_nodes = True
    node = material.node_tree.nodes["Principled BSDF"]
    albedo = GARMENT_ALBEDO.get(name, (0.5, 0.4, 0.3))
    node.inputs["Base Color"].default_value = (*[float(c) for c in linear(albedo)], 1.0)
    node.inputs["Roughness"].default_value = 0.85
    node.inputs["Metallic"].default_value = 0.0
    m.materials.append(material)
    scene.collection.objects.link(o)
    garment_objects[name] = o


for name, (energy, location, size) in {
    "key": (220, (1.8, -2.4, 2.6), 1.6),
    "fill": (70, (-2.6, -1.4, 1.2), 2.0),
    "rim": (140, (0.8, 2.8, 2.4), 1.6),
}.items():
    light = bpy.data.lights.new(name, "AREA")
    light.energy = energy
    light.size = size
    obj = bpy.data.objects.new(name, light)
    obj.location = location
    obj.rotation_euler = (Vector((0, 0, 1.0)) - Vector(location)).to_track_quat("-Z", "Y").to_euler()
    scene.collection.objects.link(obj)

cam_data = bpy.data.cameras.new("Cam")
cam_data.type = "ORTHO"
cam = bpy.data.objects.new("Cam", cam_data)
scene.collection.objects.link(cam)
scene.camera = cam
os.makedirs(a.out, exist_ok=True)

VIEWS = {
    "front": (0.0, -4.4, 1.05),
    "q34": (2.9, -3.2, 1.15),
    "side": (4.4, -0.4, 1.05),
}


def shoot(tag, view, target, scale):
    cam.location = Vector(VIEWS[view])
    cam_data.ortho_scale = scale
    cam.rotation_euler = (Vector(target) - Vector(VIEWS[view])).to_track_quat("-Z", "Y").to_euler()
    cam.location = Vector(VIEWS[view])
    scene.render.filepath = os.path.join(a.out, tag + ".png")
    bpy.ops.render.render(write_still=True)
    print("WROTE", scene.render.filepath, flush=True)


slot = {name: i for i, name in enumerate(SKIN_JOINTS)}
full = np.array([slot[str(n)] for n in body["bone_names"]])

for label in a.labels.split(","):
    matrices = palette(label)
    posed_body = skin(body_pos, np.tile(full, (len(body_pos), 1)),
                      body["weights"].astype(np.float64), matrices)
    body_obj.data.vertices.foreach_set("co", to_blender(posed_body).reshape(-1).tolist())
    body_obj.data.update()
    for name in parts:
        posed = skin(garment[name + "/vertices"].astype(np.float64),
                     garment[name + "/joints"].astype(np.int64),
                     garment[name + "/weights"].astype(np.float64), matrices)
        obj = garment_objects[name]
        obj.data.vertices.foreach_set("co", to_blender(posed).reshape(-1).tolist())
        obj.data.update()
    low = float(posed_body[:, 1].min())
    tall = float(posed_body[:, 1].max()) - low
    for view in a.views.split(","):
        shoot("%s_%s" % (label, view), view, (0.0, 0.0, low + tall * 0.52), tall * 1.18)
