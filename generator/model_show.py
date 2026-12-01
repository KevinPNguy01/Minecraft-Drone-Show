"""A short show built from real 3D models: the Stanford Dragon turning in the sky under a traveling light wave,
then Khronos' animated Fox running. Tests the pipeline a pro designer uses (formations are points on a model's
surface, so they're 3D from every side; animation comes from the model's own skeleton).

Sample the models first with Blender (generator/mesh_points.py), then:

    python generator/model_show.py shows/source/models/work shows/converted/model_test.dshow --preview DIR

Models (not in this repository):
- Stanford Dragon, Stanford 3D Scanning Repository (graphics.stanford.edu/data/3Dscanrep), dragon_vrip_res2.ply
- Fox, Khronos glTF Sample Assets (CC0 model by PixelMannen, CC-BY 4.0 rigging and animation by @tomkranis)
"""
import argparse
import math
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).parent))
import dronegen as g  # noqa: E402

N = 1500
CENTER_Y = 75.0  # middle of each formation, blocks above the ground
SIZE = 110.0  # length of each model, blocks
GRID = 3.0  # takeoff grid spacing
VIEW_DISTANCE = 140


def to_show(p):
    """Blender (x, y, z), Z up, audience on -Y -> show (x, y, z), Y up, audience on +Z."""
    return np.stack([p[..., 0], p[..., 2], -p[..., 1]], axis=-1)


def fit(points, length, center_y, axis=0):
    """Scales so the model is `length` blocks long along `axis` and centers it at (0, center_y, 0). Works on
    one formation (n x 3) or a whole animation (frames x n x 3), sized by its first frame."""
    first = points[0] if points.ndim == 3 else points
    lo, hi = first.min(axis=0), first.max(axis=0)
    s = length / (hi[axis] - lo[axis])
    mid = (lo + hi) / 2
    out = (points - mid) * s
    out[..., 1] += center_y
    return out


def yaw(points, degrees, center_y=CENTER_Y):
    """Turns points around the vertical axis through (0, center_y, 0); positive turns +X toward -Z."""
    a = math.radians(degrees)
    x, z = points[..., 0], points[..., 2]
    out = points.copy()
    out[..., 0] = x * math.cos(a) + z * math.sin(a)
    out[..., 2] = -x * math.sin(a) + z * math.cos(a)
    return out


def mix(a, b, t):
    """Blends 0xRRGGBB colors a -> b by t (arrays)."""
    t = np.asarray(t)[..., None]
    ca = np.stack([(a >> 16) & 255, (a >> 8) & 255, a & 255], axis=-1)
    cb = np.stack([(b >> 16) & 255, (b >> 8) & 255, b & 255], axis=-1)
    c = np.round(ca + (cb - ca) * t).astype(np.int64)
    return (c[..., 0] << 16) | (c[..., 1] << 8) | c[..., 2]


def scale(colors, k):
    k = np.asarray(k)[..., None]
    c = np.stack([(colors >> 16) & 255, (colors >> 8) & 255, colors & 255], axis=-1)
    c = np.clip(np.round(c * k), 0, 255).astype(np.int64)
    return (c[..., 0] << 16) | (c[..., 1] << 8) | c[..., 2]


def led_colors(colors, floor=170):
    """Texture colors as LED colors: dark ones (a fox's brown legs) brightened so their brightest channel is at
    least `floor`, keeping their hue. Drones can't show dark colors; they just look missing."""
    c = np.stack([(colors >> 16) & 255, (colors >> 8) & 255, colors & 255], axis=-1).astype(float)
    peak = np.maximum(c.max(axis=-1, keepdims=True), 1)
    c = np.where(peak < floor, c * (floor / peak), c)
    c = np.clip(np.round(c), 0, 255).astype(np.int64)
    return (c[..., 0] << 16) | (c[..., 1] << 8) | c[..., 2]


def takeoff_grid(n, spacing=GRID):
    side = math.ceil(math.sqrt(n))
    i = np.arange(n)
    x = (i % side - (side - 1) / 2) * spacing
    z = (i // side - (side - 1) / 2) * spacing
    return np.stack([x, np.zeros(n), z], axis=1)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("work", type=Path, help="folder with dragon_1500.npz and fox_1500.npz from mesh_points.py")
    ap.add_argument("out", type=Path)
    ap.add_argument("--preview", type=Path)
    args = ap.parse_args()

    # The Stanford Dragon is stored Y up, so its file coordinates are already show coordinates.
    dragon = np.load(args.work / f"dragon_{N}.npz")["pos"][0]
    dragon = fit(dragon, SIZE, CENTER_Y)
    fox_file = np.load(args.work / f"fox_{N}.npz")
    fox = to_show(fox_file["pos"])  # frames x n x 3; the fox faces +Z
    fox = fit(fox, SIZE, CENTER_Y, axis=2)
    fox = yaw(fox, 90)  # nose toward +X: the audience sees it run left to right, side on
    fox_colors = led_colors(fox_file["color"])
    fox_fps = float(fox_file["fps"])

    ground = takeoff_grid(N)
    white = np.full(N, 0xFFFFFF, dtype=np.int64)
    tl = g.Timeline(ground, scale(white, 0.35))

    # Takeoff: straight up to a flat layer, lights brightening to an icy blue.
    tl.hold(2.0)
    layer = ground + [0, 35, 0]
    tl.key(8.0, layer, np.full(N, 0x9FD8FF))
    tl.hold(1.5)
    print(f"dragon from {tl.now:.1f} s")

    # Dragon: jade at the tail to gold at the head, with a bright band sweeping along the body while it turns.
    along = (dragon[:, 0] - dragon[:, 0].min()) / np.ptp(dragon[:, 0])
    height = (dragon[:, 1] - dragon[:, 1].min()) / np.ptp(dragon[:, 1])
    u = np.clip(along * 0.8 + height * 0.35, 0, 1)
    base = np.where(u < 0.5, mix(np.int64(0x00FFA0), np.int64(0x30E0FF), u * 2),
                    mix(np.int64(0x30E0FF), np.int64(0xFFC030), u * 2 - 1))

    def dragon_lights(t):
        wave = 0.5 + 0.5 * np.cos(2 * math.pi * (along * 1.6 - t / 2.5))
        lit = scale(base, 0.6 + 0.4 * wave ** 2)
        return mix(lit, np.int64(0xFFFFFF), 0.6 * wave ** 10)

    perm = tl.fly_to(dragon, dragon_lights(0.0), speed=9.0, min_time=8.0)
    place = dragon[perm]  # place[d]: drone d's spot on the dragon

    def dragon_lights_d(t):
        return dragon_lights(t)[perm]

    tl.key(1.0, colors=dragon_lights_d(1.0), ease=g.EASE_LINEAR)
    # One full turn in 24 s, easing in and out, keyed every half second.
    spin, step = 24.0, 0.5
    t0 = tl.now
    for k in range(1, int(spin / step) + 1):
        u = k * step / spin
        angle = 360.0 * (u * u * (3 - 2 * u))
        tl.key(step, yaw(place, angle), dragon_lights_d(tl.now + step - t0), ease=g.EASE_LINEAR)
    for k in range(4):
        tl.key(step, colors=dragon_lights_d(tl.now + step - t0), ease=g.EASE_LINEAR)

    print(f"fox from {tl.now:.1f} s")
    # Fox: lands on the first frame of its run in its own colors, then runs.
    frames = len(fox)
    perm = tl.fly_to(fox[0], fox_colors, speed=9.0, min_time=8.0)
    tl.hold(1.0)
    run = fox[:, perm]
    cycles = 6
    dt = 1.0 / fox_fps
    for c in range(cycles):
        for f in range(1, frames + 1):
            # The run is a loop: the last frame leads back into the first.
            tl.key(dt, run[f % frames], ease=g.EASE_LINEAR)
    tl.hold(1.5)

    print(f"landing from {tl.now:.1f} s")
    # Landing: back to the flat layer, then down, fading out.
    perm = tl.fly_to(layer, np.full(N, 0x9FD8FF), speed=9.0, min_time=8.0)
    tl.hold(1.0)
    landing = tl.pos.copy()
    landing[:, 1] = 0
    tl.key(9.0, landing, scale(white, 0.3))
    tl.key(1.5, colors=np.zeros(N, dtype=np.int64))

    size = tl.write(args.out, "3D Model Test: Stanford Dragon and Fox",
                    "Stanford Dragon (Stanford 3D Scanning Repository); Fox (Khronos glTF Sample Assets: CC0 model by "
                    "PixelMannen, CC-BY 4.0 rig and animation by @tomkranis)", view_distance=VIEW_DISTANCE)
    print(f"{args.out}: {N} drones, {len(tl.times)} keys, {tl.now:.0f} s, {size / 1e6:.1f} MB JSON")

    if args.preview:
        args.preview.mkdir(parents=True, exist_ok=True)
        P = np.stack(tl.keys_pos, axis=1)
        C = np.stack(tl.keys_col, axis=1)
        times = np.array(tl.times)
        for t in [10, 25, 35, 45, 60, 66, 70]:
            k = int(np.searchsorted(times, t))
            for y in (0, 60):
                g.render_preview(P[:, k], C[:, k], args.preview / f"t{t:03d}-yaw{y}.png",
                                 bounds=(-90, -10, 90, 150), yaw=y)
        print("previews in", args.preview)


if __name__ == "__main__":
    main()
