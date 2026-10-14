"""Bake a Blender drone show into a .dshow file for the Drone Show mod.

Run it with Blender in the background (scripts inside the .blend stay disabled):

    blender -b --factory-startup --disable-autoexec show.blend --python blend_to_dshow.py -- out.dshow [options]

Options:
    --name "Pretty name"     show name (default: the .blend file name)
    --rate 20                samples per second (default 20 = one per Minecraft tick)
    --include REGEX          only treat objects whose name matches REGEX as drones
    --credit "text"          author / license note stored in the file

A .dshow file is gzipped JSON:
    {
      "format": "dshow/1", "name": str, "credit": str, "rate": int, "samples": int,
      "drones": [ {"name": str,
                   "pos": [x0, y0, z0, x1, y1, z1, ...],   # Minecraft axes (Y up), blocks
                   "color": [0xRRGGBB, ...]} ]             # one per sample
    }
Blender is Z-up, Minecraft is Y-up, so (x, y, z) in Blender becomes (x, z, -y).
"""
import bpy
import collections
import gzip
import json
import os
import re
import sys


def parse_args():
    argv = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else []
    if not argv:
        sys.exit("usage: ... --python blend_to_dshow.py -- out.dshow [--name N] [--rate R] [--include REGEX] [--credit C]")
    opts = {"out": argv[0], "name": None, "rate": 20, "include": None, "credit": ""}
    i = 1
    while i < len(argv):
        key = argv[i].lstrip("-")
        if key not in opts or i + 1 >= len(argv):
            sys.exit(f"unknown or incomplete option: {argv[i]}")
        opts[key] = argv[i + 1]
        i += 2
    opts["rate"] = int(opts["rate"])
    return opts


def action_fcurves(action):
    """All F-curves of an action (Blender 4.4+ layered actions, with a fallback for older builds)."""
    if hasattr(action, "layers"):
        return [fc for layer in action.layers for strip in layer.strips
                for bag in strip.channelbags for fc in bag.fcurves]
    return list(action.fcurves)


def color_sampler(obj):
    """Returns f(frame) -> (r, g, b) in 0..1 for the drone's first material."""
    mat = obj.material_slots[0].material if obj.material_slots and obj.material_slots[0].material else None
    if mat is None:
        return lambda frame: (1.0, 1.0, 1.0)
    curves = {}
    if mat.animation_data and mat.animation_data.action:
        for fc in action_fcurves(mat.animation_data.action):
            if fc.data_path == "diffuse_color" and fc.array_index < 3:
                curves[fc.array_index] = fc
    base = tuple(mat.diffuse_color[:3])

    def sample(frame):
        return tuple(curves[i].evaluate(frame) if i in curves else base[i] for i in range(3))
    return sample


def pack_rgb(rgb):
    r, g, b = (max(0, min(255, round(c * 255))) for c in rgb)
    return (r << 16) | (g << 8) | b


def find_drones(scene, include):
    meshes = [o for o in scene.objects if o.type == "MESH" and not o.hide_render]
    if include:
        rx = re.compile(include)
        return [o for o in meshes if rx.search(o.name)]
    # A drone is a mesh that moves during the show. Guide meshes (planes, circles) also move,
    # so keep the largest group of moving meshes that share the same mesh shape.
    probe = [scene.frame_start + (scene.frame_end - scene.frame_start) * k // 8 for k in range(9)]
    tracks = collections.defaultdict(list)
    for f in probe:
        scene.frame_set(f)
        for o in meshes:
            tracks[o.name].append(o.matrix_world.translation.copy())
    moving = [o for o in meshes if max((p - tracks[o.name][0]).length for p in tracks[o.name]) > 0.5]
    groups = collections.defaultdict(list)
    for o in moving:
        groups[len(o.data.vertices)].append(o)
    if not groups:
        sys.exit("no moving meshes found; pass --include REGEX to pick the drones")
    return max(groups.values(), key=len)


def natural_key(name):
    return [int(t) if t.isdigit() else t for t in re.split(r"(\d+)", name)]


def main():
    opts = parse_args()
    scene = bpy.context.scene
    fps = scene.render.fps / scene.render.fps_base
    drones = sorted(find_drones(scene, opts["include"]), key=lambda o: natural_key(o.name))
    duration = (scene.frame_end - scene.frame_start) / fps
    samples = int(duration * opts["rate"]) + 1
    print(f"[dshow] {len(drones)} drones, {duration:.1f}s at {fps:g} fps -> {samples} samples @ {opts['rate']}/s")

    colors = [color_sampler(o) for o in drones]
    pos = [[] for _ in drones]
    col = [[] for _ in drones]
    for s in range(samples):
        frame = scene.frame_start + s * fps / opts["rate"]
        whole = int(frame)
        scene.frame_set(whole, subframe=frame - whole)
        for i, o in enumerate(drones):
            t = o.matrix_world.translation
            pos[i] += (round(t.x, 3), round(t.z, 3), round(-t.y, 3))
            col[i].append(pack_rgb(colors[i](frame)))
        if s % 1000 == 0:
            print(f"[dshow] sample {s}/{samples}")

    # Put the lowest point of the show on the ground (y = 0).
    floor = min(min(p[1::3]) for p in pos)
    for p in pos:
        p[1::3] = [round(y - floor, 3) for y in p[1::3]]

    name = opts["name"] or os.path.splitext(os.path.basename(bpy.data.filepath))[0].replace("_", " ")
    doc = {
        "format": "dshow/1",
        "name": name,
        "credit": opts["credit"],
        "rate": opts["rate"],
        "samples": samples,
        "drones": [{"name": o.name, "pos": pos[i], "color": col[i]} for i, o in enumerate(drones)],
    }
    os.makedirs(os.path.dirname(os.path.abspath(opts["out"])), exist_ok=True)
    with gzip.open(opts["out"], "wt", encoding="utf-8") as f:
        json.dump(doc, f, separators=(",", ":"))
    print(f"[dshow] wrote {opts['out']} ({os.path.getsize(opts['out']) / 1e6:.2f} MB), drones: {[o.name for o in drones][:6]}...")


main()
