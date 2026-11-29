"""Spreads drones evenly over a 3D model's surface and follows them through the model's animation.

Runs inside Blender, which imports the model (.ply, .glb/.gltf, .obj, .fbx) and plays its skeleton:

    blender -b --factory-startup --python generator/mesh_points.py -- MODEL OUT.npz --count 1500
        [--action Run] [--frames START END STEP]

Each drone sits at a fixed spot on a fixed triangle (picked at the first frame so they're evenly spaced on the
surface, like a show designer's formation markers), so it moves with the surface when the model animates.
Writes `pos` (frames x count x 3, Blender's Z-up coordinates, model units), `color` (0xRRGGBB from the model's
base color texture or vertex colors, -1 where it has none) and `fps`.
"""
import argparse
import sys
from pathlib import Path

import bpy
import numpy as np


def import_model(path):
    before = set(bpy.data.objects)
    ext = path.suffix.lower()
    if ext == ".ply":
        bpy.ops.wm.ply_import(filepath=str(path))
    elif ext in (".glb", ".gltf"):
        bpy.ops.import_scene.gltf(filepath=str(path))
    elif ext == ".obj":
        bpy.ops.wm.obj_import(filepath=str(path))
    elif ext == ".fbx":
        bpy.ops.import_scene.fbx(filepath=str(path))
    else:
        raise SystemExit(f"can't import {ext} files")
    return [o for o in bpy.data.objects if o not in before]


def set_action(objects, name):
    action = bpy.data.actions.get(name)
    if action is None:
        raise SystemExit(f"no animation named {name!r}; the model has {[a.name for a in bpy.data.actions]}")
    for o in objects:
        if o.type == "ARMATURE":
            o.animation_data_create()
            for track in o.animation_data.nla_tracks:
                track.mute = True
            o.animation_data.action = action
            if hasattr(o.animation_data, "action_suitable_slots") and o.animation_data.action_suitable_slots:
                o.animation_data.action_slot = o.animation_data.action_suitable_slots[0]
    return action


def triangles(obj, depsgraph):
    """World-space triangle corners (T x 3 x 3) and the loop indices of each corner, from the evaluated mesh."""
    ev = obj.evaluated_get(depsgraph)
    mesh = ev.to_mesh()
    mesh.calc_loop_triangles()
    nv, nt = len(mesh.vertices), len(mesh.loop_triangles)
    co = np.empty(nv * 3)
    mesh.vertices.foreach_get("co", co)
    co = co.reshape(nv, 3)
    m = np.array(ev.matrix_world)
    co = co @ m[:3, :3].T + m[:3, 3]
    verts = np.empty(nt * 3, dtype=np.int64)
    mesh.loop_triangles.foreach_get("vertices", verts)
    loops = np.empty(nt * 3, dtype=np.int64)
    mesh.loop_triangles.foreach_get("loops", loops)
    corners = co[verts.reshape(nt, 3)]
    ev.to_mesh_clear()
    return corners, loops.reshape(nt, 3)


def even_points(corners, count, rng, oversample=30):
    """Picks `count` spots spread evenly over the surface: many random candidates weighted by triangle area,
    then a greedy pass that keeps a candidate only if no kept one lies within radius r, with r searched so
    about `count` survive. Returns (triangle index, barycentric weights)."""
    a, b, c = corners[:, 0], corners[:, 1], corners[:, 2]
    area = np.linalg.norm(np.cross(b - a, c - a), axis=1) / 2
    m = count * oversample
    tri = rng.choice(len(corners), size=m, p=area / area.sum())
    u, v = rng.random(m), rng.random(m)
    flip = u + v > 1
    u[flip], v[flip] = 1 - u[flip], 1 - v[flip]
    bary = np.stack([1 - u - v, u, v], axis=1)
    pts = np.einsum("ij,ijk->ik", bary, corners[tri])

    def thin(r):
        cells = {}
        keep = []
        key = np.floor(pts / r).astype(np.int64)
        r2 = r * r
        for i in range(m):
            kx, ky, kz = key[i]
            p = pts[i]
            ok = True
            for dx in (-1, 0, 1):
                for dy in (-1, 0, 1):
                    for dz in (-1, 0, 1):
                        for j in cells.get((kx + dx, ky + dy, kz + dz), ()):
                            d = pts[j] - p
                            if d @ d < r2:
                                ok = False
                                break
                        if not ok:
                            break
                    if not ok:
                        break
                if not ok:
                    break
            if ok:
                keep.append(i)
                cells.setdefault((kx, ky, kz), []).append(i)
        return keep

    # Area per drone gives the starting guess: an evenly packed point owns about 0.87 r^2.
    lo, hi = 0.0, float(np.sqrt(area.sum() / count) * 2.5)
    best = None
    for _ in range(18):
        r = (lo + hi) / 2
        keep = thin(r)
        if len(keep) >= count:
            lo, best = r, keep
        else:
            hi = r
    if best is None:
        best = thin(lo)
    best = np.array(best[:count])
    print(f"spacing {lo:.4f} model units, {len(best)} drones")
    return tri[best], bary[best]


def texture_colors(obj, loops, tri, bary):
    """Each spot's color from the base color texture (via UVs) or the vertex colors, or -1."""
    mesh = obj.data
    if mesh.color_attributes:
        attr = mesh.color_attributes.active_color or mesh.color_attributes[0]
        if attr.domain == "CORNER":
            col = np.empty(len(mesh.loops) * 4)
            attr.data.foreach_get("color", col)
            col = col.reshape(-1, 4)[:, :3]
            rgb = np.einsum("ij,ijk->ik", bary, col[loops[tri]])
            return pack(rgb)
        if attr.domain == "POINT":
            col = np.empty(len(mesh.vertices) * 4)
            attr.data.foreach_get("color", col)
            col = col.reshape(-1, 4)[:, :3]
            vi = np.array([l.vertex_index for l in mesh.loops])
            rgb = np.einsum("ij,ijk->ik", bary, col[vi[loops[tri]]])
            return pack(rgb)
    image = None
    for slot in obj.material_slots:
        if slot.material and slot.material.node_tree:
            for node in slot.material.node_tree.nodes:
                if node.type == "BSDF_PRINCIPLED" and node.inputs["Base Color"].is_linked:
                    src = node.inputs["Base Color"].links[0].from_node
                    if src.type == "TEX_IMAGE" and src.image:
                        image = src.image
    if image is None or not mesh.uv_layers:
        return np.full(len(tri), -1, dtype=np.int64)
    uv = np.empty(len(mesh.loops) * 2)
    mesh.uv_layers.active.data.foreach_get("uv", uv)
    uv = np.einsum("ij,ijk->ik", bary, uv.reshape(-1, 2)[loops[tri]])
    w, h = image.size
    px = np.empty(w * h * 4, dtype=np.float32)
    image.pixels.foreach_get(px)
    px = px.reshape(h, w, 4)
    x = np.clip((uv[:, 0] % 1.0 * w).astype(int), 0, w - 1)
    y = np.clip((uv[:, 1] % 1.0 * h).astype(int), 0, h - 1)
    # 8-bit images come back as their stored (display) values, which is what an LED should show.
    return pack(px[y, x, :3])


def pack(rgb):
    c = np.clip(np.round(np.asarray(rgb) * 255), 0, 255).astype(np.int64)
    return (c[:, 0] << 16) | (c[:, 1] << 8) | c[:, 2]


def main():
    argv = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else []
    ap = argparse.ArgumentParser()
    ap.add_argument("model", type=Path)
    ap.add_argument("out", type=Path)
    ap.add_argument("--count", type=int, required=True)
    ap.add_argument("--action")
    ap.add_argument("--frames", type=int, nargs=3, metavar=("START", "END", "STEP"))
    ap.add_argument("--seed", type=int, default=1)
    args = ap.parse_args(argv)

    for o in list(bpy.data.objects):
        bpy.data.objects.remove(o)
    objects = import_model(args.model.resolve())
    scene = bpy.context.scene
    if args.action:
        action = set_action(objects, args.action)
        start, end = (int(v) for v in action.frame_range)
        step = 1
    else:
        start, end, step = scene.frame_current, scene.frame_current, 1
    if args.frames:
        start, end, step = args.frames
    meshes = [o for o in objects if o.type == "MESH"]
    if not meshes:
        raise SystemExit("the model has no mesh")
    # Several meshes: drones go on the one with the most surface. (Models made of parts would need joining.)
    scene.frame_set(start)
    depsgraph = bpy.context.evaluated_depsgraph_get()
    obj = max(meshes, key=lambda o: len(o.data.polygons))
    corners, loops = triangles(obj, depsgraph)
    rng = np.random.default_rng(args.seed)
    tri, bary = even_points(corners, args.count, rng)
    colors = texture_colors(obj, loops, tri, bary)

    frames = list(range(start, end + 1, step))
    pos = np.empty((len(frames), len(tri), 3))
    for i, f in enumerate(frames):
        scene.frame_set(f)
        depsgraph = bpy.context.evaluated_depsgraph_get()
        corners, _ = triangles(obj, depsgraph)
        pos[i] = np.einsum("ij,ijk->ik", bary, corners[tri])
    fps = scene.render.fps / scene.render.fps_base / step
    args.out.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(args.out, pos=pos, color=colors, fps=fps)
    print(f"wrote {args.out}: {len(frames)} frames at {fps:g} fps, {len(tri)} drones")


main()
