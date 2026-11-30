"""Bake a drone show made in Blender or any other 3D program into a .dshow file for the Drone Show mod.

Run it with Blender in the background (scripts inside the .blend stay disabled):

    blender -b --factory-startup --disable-autoexec show.blend --python blend_to_dshow.py -- out.dshow [options]

For a show from another program (Cinema 4D, 3ds Max, Maya, Houdini, Unreal...), export the animated objects as FBX, glTF,
Alembic or USD and pass that file instead of a .blend:

    blender -b --factory-startup --python blend_to_dshow.py -- show.fbx out.dshow [options]

A drone is an object that moves: the largest group of moving meshes with the same shape, or else of lights, or else of
empties (locators, nulls). --include picks them by name instead.

Options:
    --name "Pretty name"     show name (default: the .blend file name)
    --rate 20                samples per second (default 20 = one per Minecraft tick)
    --include REGEX          only treat objects whose name matches REGEX as drones
    --credit "text"          author / license note stored in the file
    --color SOURCE           where a drone's color is: auto (default: whichever changes during the show), viewport (the
                             material's viewport display color: UgCS, clever-show), object (the object's color: Skybrush),
                             emission or base (the material's nodes), light (a light's color), or white
    --scale 1                blocks per meter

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
import math
import os
import re
import sys


def parse_args():
    argv = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else []
    source = argv.pop(0) if argv and argv[0].lower().endswith(tuple(IMPORTERS)) else None
    if not argv:
        sys.exit("usage: ... --python blend_to_dshow.py -- [show.fbx|.glb|.gltf|.abc|.usd] out.dshow [--name N] [--rate R] "
                 "[--include REGEX] [--credit C] [--color SOURCE] [--scale S]")
    opts = {"out": argv[0], "name": None, "rate": 20, "include": None, "credit": "", "color": "auto", "scale": 1.0}
    i = 1
    while i < len(argv):
        key = argv[i].lstrip("-")
        if key not in opts or key == "out" or i + 1 >= len(argv):
            sys.exit(f"unknown or incomplete option: {argv[i]}")
        opts[key] = argv[i + 1]
        i += 2
    # The mod passes the options in a file next to the output.
    parameters = os.path.join(os.path.dirname(os.path.abspath(opts["out"])), "parameters.json")
    if os.path.exists(parameters):
        with open(parameters, encoding="utf-8") as f:
            opts.update({k: v for k, v in json.load(f).items() if k in ("name", "include", "color")})
    opts["rate"], opts["scale"], opts["source"] = int(opts["rate"]), float(opts["scale"]), source
    if opts["color"] not in ("auto", "white", *COLORS):
        sys.exit(f"--color has to be auto, white, {', '.join(COLORS)}")
    return opts


def import_scene(path):
    """Replaces the default scene with another program's file, and its frame range with the animation's."""
    path = os.path.abspath(path)
    if not os.path.exists(path):
        sys.exit(f"{path} doesn't exist")
    for o in list(bpy.data.objects):
        bpy.data.objects.remove(o)
    ext = os.path.splitext(path)[1].lower()
    scene = bpy.context.scene
    scene.frame_start, scene.frame_end = 1, 1  # importers that set the range only ever widen it
    IMPORTERS[ext](path)
    use_own_animations(scene)
    spans = [tuple(a.frame_range) for a in bpy.data.actions if a.frame_range[1] > a.frame_range[0]]
    if spans:  # Alembic and USD have no actions: their importers set the scene's range
        scene.frame_start = math.floor(min(s[0] for s in spans))
        scene.frame_end = math.ceil(max(s[1] for s in spans))


def use_own_animations(scene):
    """Files can hold several animations, and the importers only start the first. glTF files often have one per object:
    start each object's own. Blender's FBX exporter saves every object's animation for every object: use its own."""
    takes = collections.defaultdict(set)
    for o in scene.objects:
        data = o.animation_data
        if data is None:
            continue
        action = data.action
        strips = [s for t in data.nla_tracks for s in t.strips if s.action]
        if action is None and strips:
            action = strips[0].action
        mine = [a for a in bpy.data.actions if a.name.startswith(o.name + "|")]
        own = [a for a in mine if re.match(re.escape(o.name) + r"(?!\.?\d)", a.name.rsplit("|", 1)[-1])]
        own.sort(key=lambda a: a.name.rsplit("|", 1)[-1] != o.name + "Action")
        if action in mine and len(mine) > 1 and own:
            action = own[0]
        elif len(mine) > 1:
            takes[o.name] = {a.name for a in mine}
        if action is not None and action != data.action:
            data.action = action
            if action.slots and data.action_slot is None:
                data.action_slot = action.slots[0]
    if takes:
        print(f"[dshow] {len(takes)} objects have several animations; only the first plays")


IMPORTERS = {
    ".fbx": lambda p: bpy.ops.import_scene.fbx(filepath=p),
    ".glb": lambda p: bpy.ops.import_scene.gltf(filepath=p),
    ".gltf": lambda p: bpy.ops.import_scene.gltf(filepath=p),
    ".abc": lambda p: bpy.ops.wm.alembic_import(filepath=p, set_frame_range=True, as_background_job=False),
    ".usd": lambda p: bpy.ops.wm.usd_import(filepath=p, set_frame_range=True),
    ".usda": lambda p: bpy.ops.wm.usd_import(filepath=p, set_frame_range=True),
    ".usdc": lambda p: bpy.ops.wm.usd_import(filepath=p, set_frame_range=True),
    ".usdz": lambda p: bpy.ops.wm.usd_import(filepath=p, set_frame_range=True),
}


def action_fcurves(action):
    """All F-curves of an action (Blender 4.4+ layered actions, with a fallback for older builds)."""
    if hasattr(action, "layers"):
        return [fc for layer in action.layers for strip in layer.strips
                for bag in strip.channelbags for fc in bag.fcurves]
    return list(action.fcurves)


def material_of(obj):
    return next((s.material for s in getattr(obj, "material_slots", ()) if s.material), None)


def viewport_color(obj):
    """Returns f(frame) -> (r, g, b) in 0..1 for the drone's material's viewport display color, or None."""
    mat = material_of(obj)
    if mat is None:
        return None
    curves = {}
    if mat.animation_data and mat.animation_data.action:
        for fc in action_fcurves(mat.animation_data.action):
            if fc.data_path == "diffuse_color" and fc.array_index < 3:
                curves[fc.array_index] = fc
    base = tuple(mat.diffuse_color[:3])

    def sample(frame):
        return tuple(curves[i].evaluate(frame) if i in curves else base[i] for i in range(3))
    return sample


def node_color(kind):
    """The color a material's emission (with its strength) or base color has; nodes that pass the object's color on
    count as that."""
    def find(obj):
        mat = material_of(obj)
        if mat is None or mat.node_tree is None:
            return None
        color = strength = None
        for node in mat.node_tree.nodes:
            if kind == "emission" and node.type == "EMISSION":
                color, strength = node.inputs["Color"], node.inputs["Strength"]
                break
            if node.type == "BSDF_PRINCIPLED":
                if kind == "base":
                    color = node.inputs["Base Color"]
                else:
                    color, strength = node.inputs["Emission Color"], node.inputs["Emission Strength"]
            elif kind == "base" and node.type == "BSDF_DIFFUSE":
                color = node.inputs["Color"]
        if color is None:
            return None
        if color.is_linked:
            source = color.links[0].from_node
            if source.type == "OBJECT_INFO":
                return object_color(obj)
            if source.type != "RGB":
                return None
            color = source.outputs[0]

        def sample(frame):
            # A strength below 1 dims the light; above 1 only makes it glow more in renders.
            k = 1.0 if strength is None or strength.is_linked else min(1.0, max(0.0, strength.default_value))
            return tuple(c * k for c in color.default_value[:3])
        return sample
    return find


def object_color(obj):
    return lambda frame: tuple(obj.color[:3])


def light_color(obj):
    if obj.type != "LIGHT":
        return None
    return lambda frame: tuple(obj.data.color[:3]) if obj.data.energy > 0 else (0.0, 0.0, 0.0)


COLORS = {"viewport": viewport_color, "object": object_color, "emission": node_color("emission"),
          "base": node_color("base"), "light": light_color}


def pick_colors(scene, drones, choice):
    """The color source to use and, per drone, its f(frame). "auto" takes the first that changes during the show, and
    without one, the first that isn't the same for every drone, white or gray."""
    if choice == "white":
        return choice, [lambda frame: (1.0, 1.0, 1.0) for _ in drones]
    found = {name: [make(o) for o in drones] for name, make in COLORS.items() if choice in ("auto", name)}
    found = {name: samplers for name, samplers in found.items() if any(samplers)}
    white = lambda frame: (1.0, 1.0, 1.0)  # noqa: E731
    found = {name: [s or white for s in samplers] for name, samplers in found.items()}
    if choice != "auto":
        if choice not in found:
            sys.exit(f"the drones have no {choice} color")
        return choice, found[choice]
    span = scene.frame_end - scene.frame_start
    looks = {name: [] for name in found}
    for k in range(61):
        frame = scene.frame_start + span * k / 60
        scene.frame_set(int(frame), subframe=frame - int(frame))
        for name, samplers in found.items():
            looks[name].append([tuple(round(c, 3) for c in s(frame)) for s in samplers])
    for name in found:
        if any(look != looks[name][0] for look in looks[name]):
            return name, found[name]
    for name in found:
        first = looks[name][0]
        if len(set(first)) > 1 or max(first[0]) - min(first[0]) > 0.02:
            return name, found[name]
    print("[dshow] no colors found: every drone is white (--color picks a source)")
    return "white", [white for _ in drones]


def pack_rgb(rgb):
    r, g, b = (max(0, min(255, round(c * 255))) for c in rgb)
    return (r << 16) | (g << 8) | b


def find_drones(scene, include):
    objects = [o for o in scene.objects if o.type in ("MESH", "LIGHT", "EMPTY") and not o.hide_render]
    if include:
        rx = re.compile(include)
        drones = [o for o in objects if rx.search(o.name)]
        if not drones:
            sys.exit(f"no object's name matches {include}")
        return drones
    # A drone is a mesh that moves during the show. Guide meshes (planes, circles) also move,
    # so keep the largest group of moving meshes that share the same mesh shape.
    probe = [scene.frame_start + (scene.frame_end - scene.frame_start) * k // 8 for k in range(9)]
    tracks = collections.defaultdict(list)
    for f in probe:
        scene.frame_set(f)
        for o in objects:
            tracks[o.name].append(o.matrix_world.translation.copy())
    moving = [o for o in objects if max((p - tracks[o.name][0]).length for p in tracks[o.name]) > 0.5]
    for kind in ("MESH", "LIGHT", "EMPTY"):
        groups = collections.defaultdict(list)
        for o in moving:
            if o.type == kind:
                groups[len(o.data.vertices) if kind == "MESH" else 0].append(o)
        if groups:
            drones = max(groups.values(), key=len)
            others = sum(len(g) for g in groups.values()) - len(drones)
            if others:
                print(f"[dshow] {others} other moving objects aren't counted as drones (--include picks by name)")
            return drones
    sys.exit("nothing in the scene moves; pick the drones by name (--include REGEX, or the \"include\" option)")


def natural_key(name):
    return [int(t) if t.isdigit() else t for t in re.split(r"(\d+)", name)]


def main():
    opts = parse_args()
    if opts["source"]:
        import_scene(opts["source"])
    scene = bpy.context.scene
    fps = scene.render.fps / scene.render.fps_base
    drones = sorted(find_drones(scene, opts["include"]), key=lambda o: natural_key(o.name))
    duration = (scene.frame_end - scene.frame_start) / fps
    samples = int(duration * opts["rate"]) + 1
    print(f"[dshow] {len(drones)} drones, {duration:.1f}s at {fps:g} fps -> {samples} samples @ {opts['rate']}/s")

    source, colors = pick_colors(scene, drones, opts["color"])
    print(f"[dshow] colors: {source}")
    k = opts["scale"]
    pos = [[] for _ in drones]
    col = [[] for _ in drones]
    for s in range(samples):
        frame = scene.frame_start + s * fps / opts["rate"]
        whole = int(frame)
        scene.frame_set(whole, subframe=frame - whole)
        for i, o in enumerate(drones):
            t = o.matrix_world.translation
            pos[i] += (round(t.x * k, 3), round(t.z * k, 3), round(-t.y * k, 3))
            col[i].append(pack_rgb(colors[i](frame)))
        if s % 1000 == 0:
            print(f"[dshow] sample {s}/{samples}")

    # Put the lowest point of the show on the ground (y = 0).
    floor = min(min(p[1::3]) for p in pos)
    for p in pos:
        p[1::3] = [round(y - floor, 3) for y in p[1::3]]

    name = opts["name"] or os.path.splitext(os.path.basename(opts["source"] or bpy.data.filepath))[0].replace("_", " ")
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



try:
    main()
except BaseException as e:
    # For the mod, which starts Blender in a folder of its own.
    if os.path.exists("parameters.json"):
        with open("error.txt", "w", encoding="utf-8") as f:
            f.write(str(e) if isinstance(e, (SystemExit, RuntimeError, re.error)) else f"{type(e).__name__}: {e}")
    raise
