"""Render orthographic views of a GLB with Cycles (CPU) for eyeball verification.

blender --background --factory-startup --python scripts/character/mpfb/render_views.py -- \
    --glb /tmp/x.glb --out /tmp/render --tag male [--views front,side,back,head,torso,hands]
"""
import argparse
import math
import os
import sys

import bpy
from mathutils import Vector

argv = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else []
ap = argparse.ArgumentParser()
ap.add_argument("--glb", required=True)
ap.add_argument("--out", required=True)
ap.add_argument("--tag", default="view")
ap.add_argument("--views", default="front,side,back,head,torso,hands")
ap.add_argument("--samples", type=int, default=24)
ap.add_argument("--res", default="420x700")
ap.add_argument("--materials", choices=["preview", "native"], default="preview")
a = ap.parse_args(argv)

bpy.ops.wm.read_factory_settings(use_empty=True)
bpy.ops.import_scene.gltf(filepath=a.glb)
os.makedirs(a.out, exist_ok=True)

meshes = [o for o in bpy.context.scene.objects if o.type == "MESH" and len(o.data.vertices) > 200]
lo = Vector((1e9,) * 3)
hi = Vector((-1e9,) * 3)
for o in meshes:
    for c in o.bound_box:
        w = o.matrix_world @ Vector(c)
        lo = Vector((min(lo[i], w[i]) for i in range(3)))
        hi = Vector((max(hi[i], w[i]) for i in range(3)))
centre = (lo + hi) / 2
size = max(hi - lo)
print("BOUNDS", tuple(round(v, 3) for v in lo), tuple(round(v, 3) for v in hi))

scene = bpy.context.scene
scene.render.engine = "CYCLES"
scene.cycles.device = "CPU"
scene.cycles.samples = a.samples
scene.cycles.use_denoising = False  # this Blender build has no OpenImageDenoise
scene.render.film_transparent = False
scene.render.resolution_x, scene.render.resolution_y = (int(v) for v in a.res.split("x"))
world = bpy.data.worlds.new("W")
world.use_nodes = True
world.node_tree.nodes["Background"].inputs[0].default_value = (0.05, 0.055, 0.07, 1.0)
world.node_tree.nodes["Background"].inputs[1].default_value = 0.35
scene.world = world

for o in meshes:
    if o.name.startswith("Ground") or a.materials == "native":
        continue
    mat = bpy.data.materials.new("Preview_" + o.name)
    mat.use_nodes = True
    b = mat.node_tree.nodes["Principled BSDF"]
    b.inputs["Base Color"].default_value = (0.66, 0.48, 0.38, 1.0)
    b.inputs["Roughness"].default_value = 0.55
    o.data.materials.clear()
    o.data.materials.append(mat)

for name, (energy, loc) in {
    "key": (700, (1.6, -2.2, 2.4)),
    "fill": (230, (-2.4, -1.2, 1.1)),
    "rim": (420, (0.6, 2.6, 2.2)),
}.items():
    light = bpy.data.lights.new(name, "AREA")
    light.energy = energy
    light.size = 2.0
    obj = bpy.data.objects.new(name, light)
    obj.location = loc
    obj.rotation_euler = (Vector((0, 0, 1.0)) - Vector(loc)).to_track_quat("-Z", "Y").to_euler()
    scene.collection.objects.link(obj)

cam_data = bpy.data.cameras.new("Cam")
cam_data.type = "ORTHO"
cam = bpy.data.objects.new("Cam", cam_data)
scene.collection.objects.link(cam)
scene.camera = cam

FRONT = (math.radians(90), 0, 0)
SIDE = (math.radians(90), 0, math.radians(90))
BACK = (math.radians(90), 0, math.radians(180))


def shoot(name, offset, rot, ortho, resolution=None):
    cam.rotation_euler = rot
    cam.location = Vector(offset)
    cam_data.ortho_scale = ortho
    if resolution:
        scene.render.resolution_x, scene.render.resolution_y = resolution
    scene.render.filepath = os.path.join(a.out, f"{a.tag}_{name}.png")
    bpy.ops.render.render(write_still=True)
    print("WROTE", scene.render.filepath)


views = set(a.views.split(","))
if "front" in views:
    shoot("front", (0, -4, centre.z), FRONT, size * 1.06)
if "side" in views:
    shoot("side", (4, 0, centre.z), SIDE, size * 1.06)
if "back" in views:
    shoot("back", (0, 4, centre.z), BACK, size * 1.06)
if "head" in views:
    shoot("head", (0, -4, hi.z - 0.115), FRONT, 0.34, (420, 420))
if "torso" in views:
    shoot("torso", (0, -4, centre.z + 0.26), FRONT, 0.95)
if "shoulder" in views:
    shoot("shoulder", (0.10, -4, 1.28), FRONT, 0.50, (420, 420))
if "hands" in views:
    shoot("hands", (0.16, -4, 0.78), FRONT, 0.30, (420, 420))
