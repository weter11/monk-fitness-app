"""Render the sewn garment on the rig: front, three-quarter, and a squat with the arms up.

Called from cloth_sew_laishan.py so the preview always shows the *baked* asset that was measured.
Cycles on CPU: this handset has no working GL context for EEVEE or Workbench.
"""

import math
import os

import bpy
from mathutils import Matrix, Vector

TINT = {
    "tunic": (0.55, 0.12, 0.006, 1.0),
    "trousers": (0.020, 0.020, 0.023, 1.0),
    "wraps": (0.013, 0.012, 0.011, 1.0),
    "sash": (0.050, 0.022, 0.008, 1.0),
}

POSE = {
    "LeftUpLeg": ("X", -1.30), "RightUpLeg": ("X", -1.30),
    "LeftLeg": ("X", 1.62), "RightLeg": ("X", 1.62),
    "LeftFoot": ("X", -0.32), "RightFoot": ("X", -0.32),
    "Spine": ("X", 0.30), "Chest": ("X", 0.18), "Neck": ("X", -0.24),
    # The bind pose hangs the arms beside the ribs, so lifting one is a rotation about the
    # fore-aft axis; about Z it would only twist the shoulder.
    "LeftArm": ("Y", -1.35), "RightArm": ("Y", 1.35),
    "LeftForeArm": ("Y", -0.55), "RightForeArm": ("Y", 0.55),
}
AXES = {"X": (1.0, 0.0, 0.0), "Y": (0.0, 1.0, 0.0), "Z": (0.0, 0.0, 1.0)}


def build_scene(res, samples):
    scene = bpy.context.scene
    scene.render.engine = "CYCLES"
    scene.cycles.device = "CPU"
    scene.cycles.samples = samples
    scene.cycles.use_denoising = False
    scene.render.film_transparent = False
    scene.render.resolution_x, scene.render.resolution_y = (int(v) for v in res.split("x"))
    scene.render.resolution_percentage = 100
    scene.view_settings.view_transform = "Standard"

    world = bpy.data.worlds.get("W") or bpy.data.worlds.new("W")
    world.use_nodes = True
    world.node_tree.nodes["Background"].inputs[0].default_value = (0.055, 0.060, 0.075, 1.0)
    world.node_tree.nodes["Background"].inputs[1].default_value = 0.32
    scene.world = world

    for name, (energy, location, size) in {
        "key": (220, (1.9, -2.5, 2.7), 1.6),
        "fill": (70, (-2.7, -1.5, 1.2), 2.0),
        "rim": (150, (0.9, 2.9, 2.5), 1.6),
    }.items():
        if name in bpy.data.objects:
            continue
        light = bpy.data.lights.new(name, "AREA")
        light.energy = energy
        light.size = size
        ob = bpy.data.objects.new(name, light)
        ob.location = location
        ob.rotation_euler = (Vector((0, 0, 1.0)) - Vector(location)) \
            .to_track_quat("-Z", "Y").to_euler()
        scene.collection.objects.link(ob)

    cam_data = bpy.data.cameras.new("Cam")
    cam_data.type = "ORTHO"
    cam_data.ortho_scale = 2.0
    cam = bpy.data.objects.new("Cam", cam_data)
    scene.collection.objects.link(cam)
    scene.camera = cam
    return scene, cam, cam_data


def materials(objects):
    for key, ob in objects.items():
        if ob.data.materials:
            continue
        material = bpy.data.materials.new("M_" + key)
        material.use_nodes = True
        bsdf = material.node_tree.nodes["Principled BSDF"]
        bsdf.inputs["Base Color"].default_value = TINT.get(key, (0.4, 0.4, 0.4, 1.0))
        bsdf.inputs["Roughness"].default_value = 0.93
        bsdf.inputs["Metallic"].default_value = 0.0
        if "Sheen Weight" in bsdf.inputs:
            bsdf.inputs["Sheen Weight"].default_value = 0.25
        ob.data.materials.append(material)


def apply_pose(armature, pose):
    for bone_name, (axis, angle) in pose.items():
        bone = armature.pose.bones.get(bone_name)
        if bone is None:
            continue
        rest = bone.bone.matrix_local.to_3x3()
        world_rotation = Matrix.Rotation(angle, 3, AXES[axis])
        bone.rotation_mode = "QUATERNION"
        bone.rotation_quaternion = (rest.inverted() @ world_rotation @ rest).to_quaternion()


def settle_on_floor(armature):
    """Drop the posed rig so the lowest foot joint touches the floor again."""
    low = min((armature.matrix_world @ armature.pose.bones[n].head).z
              for n in ("LeftToeBase", "RightToeBase") if n in armature.pose.bones)
    armature.location.z -= low


def shoot_all(directory, res, samples, objects, body):
    os.makedirs(directory, exist_ok=True)
    scene, cam, cam_data = build_scene(res, samples)
    materials(objects)
    armature = next((o for o in bpy.data.objects if o.type == "ARMATURE"), None)
    target = Vector((0.0, 0.0, 0.92))

    def shoot(tag, location, scale, aim=None):
        cam.location = Vector(location)
        cam_data.ortho_scale = scale
        cam.rotation_euler = (Vector(aim or target) - cam.location) \
            .to_track_quat("-Z", "Y").to_euler()
        scene.render.filepath = os.path.join(directory, f"{tag}.png")
        bpy.context.view_layer.update()
        bpy.ops.render.render(write_still=True)
        print(f"[render] {scene.render.filepath}", flush=True)

    shoot("cloth-front", (0.0, -4.0, 0.92), 2.0)
    shoot("cloth-three-quarter", (2.55, -2.75, 1.25), 2.0, Vector((0.0, 0.0, 0.86)))

    if armature is not None:
        apply_pose(armature, POSE)
        bpy.context.view_layer.update()
        settle_on_floor(armature)
        bpy.context.view_layer.update()
        shoot("cloth-squat", (1.95, -3.10, 1.05), 1.85, Vector((0.0, 0.0, 0.78)))
    print("[render] done", flush=True)
