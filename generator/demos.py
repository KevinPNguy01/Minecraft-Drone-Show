"""The three demo shows that come with the mod, made from math alone (no models or pictures):

- demo_shapes: 100 drones; a sphere, a cube and a heart
- demo_galaxy: 500 drones; a turning spiral galaxy that falls in on itself and bursts like a firework
- demo_whale: 1,360 drones; a whale swimming in a circle

    python generator/demos.py shows/demos [--preview DIR]
"""
import argparse
import math
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).parent))
import dronegen as g  # noqa: E402
from model_show import mix, scale, takeoff_grid  # noqa: E402

SPACING = 2.0  # blocks between drones on the ground
CREDIT = "KNKevin"
TAU = 2 * math.pi
WHITE, BLUE = np.int64(0xFFFFFF), np.int64(0x6FB8FF)


def smooth(x):
    x = np.clip(x, 0, 1)
    return x * x * (3 - 2 * x)


def hue(h):
    """Fully saturated colors around the rainbow (h from 0 to 1, and around again)."""
    h = np.asarray(h, dtype=np.float64)[..., None] * 6
    c = np.clip(np.abs((h + np.array([0.0, 4.0, 2.0])) % 6 - 3) - 1, 0, 1)
    c = np.round(c * 255).astype(np.int64)
    return (c[..., 0] << 16) | (c[..., 1] << 8) | c[..., 2]


def turn(p, degrees, center):
    """Turns points around the vertical axis through `center`; positive takes what's in front to the right."""
    a = math.radians(degrees)
    q = p - center
    return np.stack([q[:, 0] * math.cos(a) + q[:, 2] * math.sin(a), q[:, 1],
                     -q[:, 0] * math.sin(a) + q[:, 2] * math.cos(a)], axis=1) + center


def fibonacci(n):
    """n points spread evenly over a ball's surface."""
    y = 1 - 2 * (np.arange(n) + 0.5) / n
    a = np.arange(n) * math.pi * (3 - math.sqrt(5))
    r = np.sqrt(1 - y * y)
    return np.stack([r * np.cos(a), y, r * np.sin(a)], axis=1)


def thin(points, n):
    """n of the points, as far from each other as can be (each the farthest from all before it)."""
    picked = np.empty(n, dtype=np.int64)
    far = np.full(len(points), np.inf)
    at = 0
    for i in range(n):
        picked[i] = at
        far = np.minimum(far, ((points - points[at]) ** 2).sum(axis=1))
        at = int(far.argmax())
    return picked


def start(n, height, seconds):
    """On the ground, then up to a flat layer."""
    ground = takeoff_grid(n, SPACING)
    tl = g.Timeline(ground, np.zeros(n, dtype=np.int64))
    tl.key(0.6, colors=np.full(n, scale(WHITE, 0.35)), ease=g.EASE_LINEAR)
    tl.hold(0.6)
    tl.key(seconds, ground + [0, height, 0], np.full(n, BLUE))
    tl.hold(0.4)
    return tl, ground


def land(tl, ground, height, across, down):
    """Back over the ground, down, and off."""
    n = len(ground)
    layer = ground + [0, height, 0]
    perm = g.assign(tl.pos, layer)
    tl.key(across, layer[perm], np.full(n, BLUE))
    tl.hold(0.4)
    tl.key(down, ground[perm], np.full(n, scale(WHITE, 0.35)))
    tl.key(0.6, colors=np.zeros(n, dtype=np.int64), ease=g.EASE_LINEAR)
    tl.hold(0.5)


def shapes():
    n, center = 100, np.array([0.0, 20.0, 0.0])
    tl, ground = start(n, 6.0, 2.4)

    def show(points, colors, fly, spin, degrees, axis_colors):
        perm = g.assign(tl.pos, points)
        p = points[perm]
        tl.key(fly, p, colors(p, 0.0))
        steps = int(round(spin / 0.2))
        for k in range(1, steps + 1):
            u = k / steps
            tl.key(spin / steps, turn(p, degrees * float(smooth(u)), center), colors(p, u), ease=g.EASE_LINEAR)

    # A ball, with a rainbow running over it.
    show(center + fibonacci(n) * 9, lambda p, u: hue((p[:, 1] - 11) / 24 + u), 3.4, 4.0, 180, None)

    # A cube, tipped toward the audience: its corners, and drones along its edges.
    e = np.array([[x, y, z] for x in (-1, 1) for y in (-1, 1) for z in (-1, 1)], dtype=float)
    pts = [e]
    edges = [(a, b) for a in range(8) for b in range(a + 1, 8) if np.abs(e[a] - e[b]).sum() == 2]
    for i, (a, b) in enumerate(edges):
        m = 8 if i < 8 else 7
        f = (np.arange(m) + 1)[:, None] / (m + 1)
        pts.append(e[a] * (1 - f) + e[b] * f)
    cube = np.concatenate(pts) * 7.5
    t = math.radians(22)
    cube = np.stack([cube[:, 0], cube[:, 1] * math.cos(t) - cube[:, 2] * math.sin(t),
                     cube[:, 1] * math.sin(t) + cube[:, 2] * math.cos(t)], axis=1)
    cube = turn(cube + center, 25, center)
    show(cube, lambda p, u: mix(np.int64(0x00E5FF), np.int64(0x7A3CFF), 0.5 + 0.5 * np.sin(p[:, 0] / 5 + TAU * u)), 3.2, 4.0, 180, None)

    # A heart, beating: two outlines, one in front of the other.
    a = np.linspace(0, TAU, 4001)
    line = np.stack([16 * np.sin(a) ** 3, 13 * np.cos(a) - 5 * np.cos(2 * a) - 2 * np.cos(3 * a) - np.cos(4 * a)], axis=1)
    length = np.concatenate([[0], np.cumsum(np.linalg.norm(np.diff(line, axis=0), axis=1))])
    at = np.arange(50) / 50 * length[-1]
    line = np.stack([np.interp(at, length, line[:, 0]), np.interp(at, length, line[:, 1])], axis=1) * 0.62
    heart = np.concatenate([np.column_stack([line, np.full(50, z)]) for z in (-1.3, 1.3)]) + center + [0, 1.5, 0]
    perm = g.assign(tl.pos, heart)
    p = heart[perm]
    red = np.int64(0xFF1437)
    tl.key(3.2, p, np.full(n, red))
    for _ in range(3):
        for size, color, seconds in ((1.13, 0xFF7088, 0.22), (1.0, red, 0.3), (1.09, 0xFF5070, 0.2), (1.0, red, 0.55)):
            tl.key(seconds, center + (p - center) * [size, size, 1], np.full(n, np.int64(color)))
    land(tl, ground, 6.0, 3.4, 2.4)
    return tl, "Demo: Shapes", 36


def galaxy():
    n, radius = 500, 33.0
    center = np.array([0.0, 44.0, 0.0])
    rng = np.random.default_rng(11)
    tl, ground = start(n, 8.0, 2.8)

    # A bright ball in the middle and two arms, which get wider and thinner outward.
    many = 9000
    r = radius * rng.random(many) ** 0.62
    arm = rng.integers(0, 2, many) * math.pi
    wind = 2.5 * np.log(np.maximum(r, 2.5) / 2.5)
    spread = rng.normal(size=many) * 0.2 * (1 + 1.2 * np.exp(-r / 7))
    a = arm + wind + spread
    disc = np.stack([r * np.cos(a), rng.normal(size=many) * 0.9, r * np.sin(a)], axis=1)
    ball = rng.normal(size=(1500, 3)) * [2.9, 2.0, 2.9]
    ball = ball[np.linalg.norm(ball, axis=1) < 7]
    disc = disc[r > 5]
    pts = np.concatenate([ball[thin(ball, 110)], disc[thin(disc, n - 110)]])
    away = np.hypot(pts[:, 0], pts[:, 2])
    tip = math.radians(48)

    def at(p, angle, size=1.0):
        """The galaxy turned by `angle` (radians), shrunk, and tipped toward the audience."""
        x = p[:, 0] * math.cos(angle) - p[:, 2] * math.sin(angle)
        z = p[:, 0] * math.sin(angle) + p[:, 2] * math.cos(angle)
        y = p[:, 1]
        return center + size * np.stack([x, y * math.cos(tip) - z * math.sin(tip), y * math.sin(tip) + z * math.cos(tip)], axis=1)

    u = np.clip(away / radius, 0, 1)
    stars = np.where(u < 0.25, mix(np.int64(0xFFF1C8), np.int64(0xFFB060), u * 4),
                     np.where(u < 0.6, mix(np.int64(0xFF7AB8), np.int64(0x9A5CFF), (u - 0.25) / 0.35),
                              mix(np.int64(0x6A7CFF), np.int64(0x35C8FF), (u - 0.6) / 0.4)))
    phase = rng.random(n)

    def lights(t):
        return scale(stars, 0.72 + 0.28 * np.sin(TAU * (t * 0.45 + phase)))

    spot = at(pts, 0.0)
    perm = g.assign(tl.pos, spot)  # drone d is star perm[d]
    tl.key(6.0, spot[perm], lights(0.0)[perm])
    spin, dt, swing = 13.0, 0.25, 1.35 * math.pi
    for k in range(1, int(spin / dt) + 1):
        x = k / (spin / dt)
        # Speeds up, and doesn't slow down again: it goes on turning as it falls in.
        angle = -swing * (x ** 1.6)
        tl.key(dt, at(pts, angle)[perm], lights(k * dt)[perm], ease=g.EASE_LINEAR)
    fall, rate = 2.4, 1.6 * swing / spin
    for k in range(1, 13):
        x = k / 12
        tl.key(fall / 12, at(pts, -swing - rate * fall * x * (1 + 0.8 * x), 1 - 0.8 * float(smooth(x)))[perm],
               mix(lights(spin + fall * x), WHITE, np.full(n, 0.85 * x))[perm], ease=g.EASE_LINEAR)
    # Held together for a moment, glowing.
    shell = np.concatenate([fibonacci(340) * 5.0, fibonacci(160) * 3.2])
    p = g.assign(tl.pos, center + shell)
    tl.key(0.9, center + shell[p], np.full(n, WHITE))
    tl.key(0.35, colors=np.full(n, np.int64(0xFFE9A0)), ease=g.EASE_LINEAR)
    outer = p < 340
    way = shell[p] / np.linalg.norm(shell[p], axis=1, keepdims=True)
    reach = np.where(outer, 30.0, 17.0) * rng.uniform(0.93, 1.07, n)
    begin = np.linalg.norm(shell[p], axis=1)
    burst, dt = 4.4, 0.2
    for k in range(1, int(round(burst / dt)) + 1):
        t = k * dt
        out = begin + (reach - begin) * (1 - math.exp(-1.5 * t)) / (1 - math.exp(-1.5 * burst))
        pos = center + way * out[:, None]
        pos[:, 1] -= 0.45 * t * t
        heat = np.where(outer, t / 2.2, t / 2.6)
        col = np.where(outer, mix(np.int64(0xFFE9A0), np.int64(0xFF5A1E), np.clip(heat, 0, 1)),
                       mix(np.int64(0xFFFFFF), np.int64(0x30D8FF), np.clip(heat, 0, 1)))
        dim = np.clip(1.25 - t / burst * 1.2, 0, 1) * np.where(t > 2.0, 0.55 + 0.45 * np.sin(TAU * (t * 1.6 + phase)), 1.0)
        tl.key(dt, pos, scale(col, np.maximum(dim, 0.0)), ease=g.EASE_LINEAR)
    tl.key(0.6, colors=np.zeros(n, dtype=np.int64), ease=g.EASE_LINEAR)
    land(tl, ground, 8.0, 5.0, 2.8)
    return tl, "Demo: Galaxy", 74


# The whale, head to tail: how high, how wide, and how far up its middle is.
WHALE_S = [0, 0.03, 0.08, 0.16, 0.3, 0.45, 0.6, 0.75, 0.88, 1.0]
WHALE_H = [0.8, 3.4, 5.6, 8.0, 10.0, 9.4, 7.2, 4.6, 2.6, 1.5]
WHALE_W = [0.9, 3.8, 6.2, 8.4, 9.8, 9.0, 6.6, 3.8, 1.9, 1.0]
WHALE_C = [-1.5, -1.0, -0.4, 0, 0, 0.3, 1.0, 1.8, 2.3, 2.5]
LENGTH = 80.0


def whale_points(rng):
    """Positions (nose toward +X), how far out on a flipper each is (0 on the body), and its color."""
    many = 24000
    s, a = rng.random(many), rng.random(many) * TAU
    h, w, c = np.interp(s, WHALE_S, WHALE_H), np.interp(s, WHALE_S, WHALE_W), np.interp(s, WHALE_S, WHALE_C)
    keep = rng.random(many) < (h + w) / 20  # the body is thinner toward its ends: fewer points there
    s, a, h, w, c = s[keep], a[keep], h[keep], w[keep], c[keep]
    body = np.stack([LENGTH * (0.5 - s), c + h * np.sin(a), w * np.cos(a)], axis=1)
    pick = thin(body, 900)
    body, up = body[pick], np.sin(a[pick])
    base = np.where(up > -0.15, mix(np.int64(0x2E7BFF), np.int64(0x1440FF), np.clip(up, 0, 1)),
                    mix(np.int64(0x58B4FF), np.int64(0xD8F6FF), np.clip(-up * 1.3 - 0.1, 0, 1)))
    pts, out, col = [body], [np.zeros(len(body))], [base]
    for side in (-1, 1):
        u, v = rng.random(5000), rng.random(5000) - 0.5
        wide = 6.5 * (1 - 0.75 * u)
        fin = np.stack([15 - 13 * u - wide * v, -5 - 7 * u, side * (8.2 + 20 * u)], axis=1)
        k = thin(fin, 85)
        pts.append(fin[k])
        out.append(u[k])
        col.append(mix(np.int64(0x2E7BFF), np.int64(0xE8FAFF), smooth(u[k])))
        u, v = rng.random(5000), rng.random(5000)
        back = -LENGTH / 2 - 1 - 7 * u ** 1.5
        fluke = np.stack([back - 7.5 * (1 - 0.85 * u) * (v - 0.35), np.full(5000, 2.6), side * (0.8 + 15 * u)], axis=1)
        k = thin(fluke, 80)
        pts.append(fluke[k])
        out.append(np.zeros(80))
        col.append(mix(np.int64(0x1440FF), np.int64(0x58C8FF), u[k]))
        pts.append(np.array([[LENGTH * 0.36, -0.6, side * 8.0]]))  # an eye
        out.append(np.zeros(1))
        col.append(np.array([0xFFE7A8]))
    u, v = rng.random(2000), rng.random(2000)
    dorsal = np.stack([-13 - 5 * v * (1 - u) - 3.5 * u, 7.6 + 4.2 * u, np.zeros(2000)], axis=1)
    k = thin(dorsal, 18)
    pts.append(dorsal[k])
    out.append(np.zeros(18))
    col.append(np.full(18, 0x2E7BFF))
    return np.concatenate(pts), np.concatenate(out), np.concatenate(col).astype(np.int64)


def whale():
    rng = np.random.default_rng(4)
    pts, out, base = whale_points(rng)
    n_w, n_s = len(pts), 110
    n = n_w + n_s
    tl, ground = start(n, 10.0, 3.4)
    circle, center = 24.0, np.array([0.0, 44.0, 0.0])
    swim, beat = 26.0, 4.2
    s = 0.5 - pts[:, 0] / LENGTH

    def place(q, s_, out_, t):
        """Points of the whale at time t: its body waves up and down, more toward the tail; the flippers beat."""
        x, y, z = q[:, 0].copy(), q[:, 1].copy(), q[:, 2].copy()
        strong = float(smooth(t / 2.5) * smooth((swim - t) / 2.0))
        y += strong * (0.5 + 6.5 * np.maximum(s_, 0) ** 2) * np.sin(TAU * (t / beat - 0.7 * s_))
        y += (strong * 4.5 * math.sin(TAU * t / beat + 1.0) + 1.5) * out_
        # Bent the way it turns, and leaning into it.
        bend = float(smooth(t / 4.0) * smooth((swim - t) / 3.0))
        d = (s_ - 0.4) * LENGTH
        z -= bend * d * d / 190
        lean = -0.22 * bend
        y, z = y * math.cos(lean) - z * math.sin(lean), y * math.sin(lean) + z * math.cos(lean)
        # Once around a circle, speeding up at first and slowing down at the end.
        f = np.clip(t / swim, 0, 1)
        ramp = 0.16
        go = np.where(f < ramp, f * f / (2 * ramp), np.where(f > 1 - ramp, 1 - ramp - (1 - f) ** 2 / (2 * ramp), f - ramp / 2)) / (1 - ramp)
        turned = turn(np.stack([x, y, z + circle], axis=1), 360.0 * float(go), np.zeros(3))
        return turned + center

    def lights(t):
        wave = np.maximum(0, np.cos(TAU * (s * 1.3 - t / 3.2))) ** 6
        col = mix(scale(base, np.full(n_w, 0.85)), np.int64(0x7CFFF0), 0.6 * wave)
        eye = base == 0xFFE7A8
        col[eye] = 0xFFE7A8
        return col

    hole = np.array([[LENGTH * 0.3, np.interp(0.2, WHALE_S, WHALE_H) + 0.6, 0.0]])
    up = rng.uniform(0, 1, n_s)
    side, far = rng.uniform(0, TAU, n_s), rng.uniform(0.3, 1.0, n_s)
    rest = np.stack([rng.uniform(-3, 3, n_s), -2 - 4 * rng.random(n_s), rng.uniform(-3, 3, n_s)], axis=1)

    def spout(t, blows=(3.4, 20.0)):
        """Water blown out of its blowhole twice; the drones wait inside the whale, unlit."""
        inside = place(hole + rest, np.full(n_s, 0.2), np.zeros(n_s), t)
        at = place(hole, np.full(1, 0.2), np.zeros(1), t)[0]
        pos, bright = inside.copy(), np.zeros(n_s)
        for b in blows:
            age = t - b - up * 0.9
            rise = np.clip(age / 2.0, 0, 1)
            on = (age > 0) & (age < 5.6)
            high = 21 * (1 - (1 - rise) ** 2) * (0.6 + 0.4 * far) - 5 * np.maximum(rise - 0.6, 0) ** 2
            wide = 6.5 * far * rise ** 1.5
            blown = at + np.stack([wide * np.cos(side), high, wide * np.sin(side)], axis=1)
            begun = smooth(age / 0.5)
            home = smooth((age - 3.2) / 2.4)
            q = inside + (blown - inside) * (begun * (1 - home))[:, None]
            pos = np.where(on[:, None], q, pos)
            bright = np.where(on, np.clip(age * 4, 0, 1) * np.clip((3.1 - age) / 1.4, 0, 1), bright)
        return pos, scale(np.full(n_s, np.int64(0xC8F4FF)), bright)

    def scene(t):
        sp, sc = spout(t)
        return np.concatenate([place(pts, s, out, t), sp]), np.concatenate([lights(t), sc])

    p0, c0 = scene(0.0)
    perm = g.assign(tl.pos, p0)
    tl.key(7.5, p0[perm], c0[perm])
    dt = 0.2
    for k in range(1, int(round(swim / dt)) + 1):
        p, c = scene(k * dt)
        tl.key(dt, p[perm], c[perm], ease=g.EASE_LINEAR)
    tl.hold(0.5)
    land(tl, ground, 10.0, 7.0, 3.4)
    return tl, "Demo: Whale", 108


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("out", type=Path)
    ap.add_argument("--preview", type=Path)
    args = ap.parse_args()
    for name, make in (("demo_shapes", shapes), ("demo_galaxy", galaxy), ("demo_whale", whale)):
        tl, title, view = make()
        path = args.out / f"{name}.dshow"
        tl.write(path, title, CREDIT, view_distance=view, center=(0, 0))
        P, C, T = np.stack(tl.keys_pos, axis=1), np.stack(tl.keys_col, axis=1), np.array(tl.times)
        speed = np.linalg.norm(np.diff(P, axis=1), axis=2) / np.diff(T) * np.where(np.array(tl.ease) == g.EASE_SMOOTH, 1.5, 1.0)
        close, when = np.inf, 0
        for k in range(len(T)):
            d = ((P[:, None, k] - P[None, :, k]) ** 2).sum(axis=2) if tl.n <= 1400 else np.ones((1, 1))
            np.fill_diagonal(d, np.inf)
            if d.min() < close:
                close, when = d.min(), T[k]
        print(f"{path}: {tl.n} drones, {len(T)} keys, {tl.now:.1f} s, {path.stat().st_size / 1000:.0f} KB, "
              f"top speed {speed.max():.1f} blocks/s, closest {math.sqrt(close):.2f} blocks (at {when:.1f} s), "
              f"x {P[..., 0].min():.0f}..{P[..., 0].max():.0f}, y {P[..., 1].min():.1f}..{P[..., 1].max():.0f}")
        if args.preview:
            args.preview.mkdir(parents=True, exist_ok=True)
            half = np.abs(P[..., 0]).max() * 1.15
            high = P[..., 1].max() * 1.1
            for t in np.linspace(2, tl.now - 2, 16):
                k = min(int(np.searchsorted(T, t)), len(T) - 1)
                g.render_preview(P[:, k], C[:, k], args.preview / f"{name}-{t:05.1f}.png", size=(640, 420), bounds=(-half, -2, half, high))


if __name__ == "__main__":
    main()
