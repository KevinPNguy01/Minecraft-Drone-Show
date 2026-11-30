"""Makes the 3D files FormatChecks reads: its show, as Blender saves and exports it.

    blender -b --factory-startup --python mod/src/gametest/make_3d_samples.py
"""
import math
import os

import bpy
from bpy_extras import anim_utils
from mathutils import Vector

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "resources", "formats")
DRONES, SECONDS, FPS = 12, 12, 24


def at(d, t):
    """FormatChecks.at: right, up, toward the audience."""
    u = min(1, t / 6)
    return d * 3 + 7 * u, 30 * u + 2 * math.sin(t) * u, (d % 4) * 2 + 11 * u * u


def color(d, second):
    return (second * 40 + d * 5) % 256, (second * 90 + d * 20) % 256, 200 - second * 10 - d


bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
scene.frame_start, scene.frame_end, scene.render.fps = 0, SECONDS * FPS, FPS
mesh = bpy.data.meshes.new("Drone")
mesh.from_pydata([(0, 0, 0), (0.3, 0, 0), (0, 0.3, 0), (0, 0, 0.3)], [], [(0, 1, 2), (0, 1, 3), (0, 2, 3), (1, 2, 3)])
# Half of the drones fly under a parent that is moved, turned and twice as big.
parent = bpy.data.objects.new("Group", None)
scene.collection.objects.link(parent)
parent.location, parent.rotation_euler, parent.scale = (5, -3, 2), (0.3, 0.2, 1.1), (2, 2, 2)
bpy.context.view_layer.update()
for d in range(DRONES):
    drone = bpy.data.objects.new(f"Drone {d + 1}", mesh.copy())
    scene.collection.objects.link(drone)
    if d % 2:
        drone.parent = parent
    back = parent.matrix_world.inverted() if d % 2 else None
    for f in range(0, SECONDS * FPS + 1, FPS // 4):
        x, y, z = at(d, f / FPS)
        place = Vector((x, -z, y))
        drone.location = back @ place if back else place
        drone.keyframe_insert("location", frame=f)
    material = bpy.data.materials.new(f"Light {d + 1}")
    drone.data.materials.append(material)
    for second in range(SECONDS + 1):
        material.diffuse_color = [c / 255 for c in color(d, second)] + [1]
        material.keyframe_insert("diffuse_color", frame=second * FPS)
    for owner, kind in ((drone, 'LINEAR'), (material, 'CONSTANT')):
        data = owner.animation_data
        for curve in anim_utils.action_get_channelbag_for_slot(data.action, data.action_slot).fcurves:
            for key in curve.keyframe_points:
                key.interpolation = kind
os.makedirs(OUT, exist_ok=True)
bpy.ops.wm.save_as_mainfile(filepath=os.path.join(OUT, "blender.blend"), compress=True)
bpy.ops.export_scene.fbx(filepath=os.path.join(OUT, "fbx.fbx"), bake_anim=True)
bpy.ops.export_scene.gltf(filepath=os.path.join(OUT, "gltf.glb"), export_format='GLB')
bpy.ops.export_scene.gltf(filepath=os.path.join(OUT, "gltf_parts.gltf"), export_format='GLTF_SEPARATE')
