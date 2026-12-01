"""Building blocks for generating drone shows as .dshow (dshow/2) files.

A show is a list of key moments. At each key every drone has a position (blocks, Y up, audience on +Z looking
toward -Z) and an LED color (0xRRGGBB, 0 = off). The mod interpolates between keys, linearly or with smoothstep
easing, so a formation held for 30 seconds costs two keys.

Pieces:
- image formations: turn a picture of a drone show (or any picture) into drone positions and colors
  (`image_weights`, `sample_points`, `point_colors`)
- text formations (`text_weights`)
- `assign`: which drone flies to which spot, keeping paths short and uncrossed
- `Timeline`: hold, fly to a formation, change colors, then `write` the file

Needs numpy and Pillow only.
"""

import gzip
import json
import math
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont

EASE_LINEAR = 0
EASE_SMOOTH = 1


# ---------------------------------------------------------------- images


def box_blur(a, r):
    """Mean over a (2r+1)^2 window, edges clamped. Works on HxW or HxWxC arrays."""
    if r <= 0:
        return a.astype(np.float64)
    a = a.astype(np.float64)
    pad = [(r + 1, r)] + [(r + 1, r)] + [(0, 0)] * (a.ndim - 2)
    p = np.pad(a, pad, mode="edge")
    c = p.cumsum(0).cumsum(1)
    k = 2 * r + 1
    s = c[k:, k:] - c[:-k, k:] - c[k:, :-k] + c[:-k, :-k]
    return s / (k * k)


def polygon_mask(size, polygons, exclude=()):
    """Boolean HxW mask: inside any of `polygons` and outside all of `exclude` (lists of (x, y) points)."""
    m = Image.new("L", size, 0)
    d = ImageDraw.Draw(m)
    for poly in polygons:
        d.polygon([tuple(p) for p in poly], fill=255)
    for poly in exclude:
        d.polygon([tuple(p) for p in poly], fill=0)
    return np.asarray(m) > 0


def image_weights(rgb, mask, threshold=0.16, color_filter=None):
    """How strongly each pixel looks like a lit drone: brightness above the night sky, inside `mask`.

    rgb: HxWx3 uint8. color_filter(r, g, b) -> bool array keeps only drone-colored pixels (e.g. drop orange
    street lights). Returns HxW float weights in 0..1.
    """
    f = rgb.astype(np.float64) / 255.0
    v = f.max(axis=2)
    w = np.clip((v - threshold) / (1.0 - threshold), 0.0, 1.0)
    w[~mask] = 0.0
    if color_filter is not None:
        w[~color_filter(f[..., 0], f[..., 1], f[..., 2])] = 0.0
    return w


def text_weights(lines, font_path, size, line_gap=1.25, align="left"):
    """Renders text (list of lines) to a weight image. Returns (weights, [(char, x0, y0, x1, y1), ...])."""
    font = ImageFont.truetype(font_path, size)
    widths = [font.getlength(line) for line in lines]
    width = int(max(widths)) + size
    height = int(size * line_gap * len(lines)) + size
    im = Image.new("L", (width, height), 0)
    d = ImageDraw.Draw(im)
    boxes = []
    for li, line in enumerate(lines):
        x = size / 2 + (0 if align == "left" else (max(widths) - widths[li]) / 2)
        y = size / 2 + li * size * line_gap
        for ch in line:
            d.text((x, y), ch, font=font, fill=255)
            bb = d.textbbox((x, y), ch, font=font)
            boxes.append((ch, *bb))
            x += font.getlength(ch)
    return np.asarray(im).astype(np.float64) / 255.0, boxes


def grid_text(text, font_path, rows, spacing=1.0, threshold=0.45):
    """Dot-matrix text, the way drone shows write it: the text rendered `rows` pixels tall, one drone per lit
    pixel, `spacing` blocks apart. Returns m x 3 positions (x right, y up, z 0) centered on the origin."""
    font = ImageFont.truetype(font_path, rows)
    l, t, r, b = font.getbbox(text)
    im = Image.new("L", (r - l + 4, b - t + 4), 0)
    ImageDraw.Draw(im).text((2 - l, 2 - t), text, font=font, fill=255)
    a = np.asarray(im).astype(np.float64) / 255.0
    ys, xs = np.nonzero(a > threshold)
    out = np.zeros((len(xs), 3))
    out[:, 0] = (xs - (xs.min() + xs.max()) / 2) * spacing
    out[:, 1] = ((ys.min() + ys.max()) / 2 - ys) * spacing
    return out


def sample_points(weights, n, rng, iterations=60, min_weight=0.12, min_spacing=0.0, fixed=None):
    """Spreads n points over an image so their density follows `weights`, evenly spaced (blue noise).

    min_spacing (pixels): when the bright area is too small to hold n points that far apart (thin lines), it is
    widened around the lines until they fit, the way a real show thickens strokes rather than stack drones.
    fixed: points already placed (e.g. drones detected in a photo). New points keep clear of them.
    Returns n x 2 float array of (x, y) pixel coordinates (the new points only).
    """
    h, w = weights.shape
    fixed = np.zeros((0, 2)) if fixed is None else np.asarray(fixed, dtype=np.float64)
    valid = weights > min_weight
    if valid.sum() == 0:
        raise ValueError("nothing bright enough to place drones on")
    spacing = max(math.sqrt(valid.sum() / (n + len(fixed))), min_spacing, 0.5)
    grow = 0
    while valid.sum() < (n + len(fixed)) * spacing * spacing * 1.15 and grow < 12:
        grow += 1
        valid = box_blur((weights > min_weight).astype(np.float64), grow) > 1e-9
    soft = box_blur(weights, grow) if grow else weights
    prob = np.where(valid, np.maximum(soft, 0.02), 0.0).ravel()
    prob /= prob.sum()
    idx = rng.choice(prob.size, size=n, p=prob)
    pts = np.stack([idx % w, idx // w], axis=1).astype(np.float64) + rng.random((n, 2))
    gy, gx = np.gradient(box_blur(weights, 2 + grow))

    radius = spacing * 1.05
    for it in range(iterations):
        disp = repulsion(np.concatenate([pts, fixed]), radius)[:n] * 0.3
        xi = np.clip(pts[:, 0].astype(int), 0, w - 1)
        yi = np.clip(pts[:, 1].astype(int), 0, h - 1)
        g = np.stack([gx[yi, xi], gy[yi, xi]], axis=1)
        gl = np.linalg.norm(g, axis=1, keepdims=True)
        # A gentle pull toward the bright middle of strokes, fading out over the iterations.
        disp += 0.1 * spacing * (1 - it / iterations) * g / (gl + 1e-9) * (gl > 1e-6)
        step = np.linalg.norm(disp, axis=1, keepdims=True)
        disp *= np.minimum(1.0, spacing / (step + 1e-9))
        moved = pts + disp
        mx = np.clip(moved[:, 0].astype(int), 0, w - 1)
        my = np.clip(moved[:, 1].astype(int), 0, h - 1)
        ok = valid[my, mx]
        pts[ok] = moved[ok]
        # Points stuck outside the shape jump to a random bright pixel.
        stuck = ~valid[np.clip(pts[:, 1].astype(int), 0, h - 1), np.clip(pts[:, 0].astype(int), 0, w - 1)]
        if stuck.any():
            j = rng.choice(prob.size, size=int(stuck.sum()), p=prob)
            pts[stuck] = np.stack([j % w, j // w], axis=1) + rng.random((int(stuck.sum()), 2))
    return pts


# ---------------------------------------------------------------- depth (2D picture -> 3D shape)


def _shift_max(a, r=1):
    p = np.pad(a, r, mode="edge")
    out = a.copy()
    for dy in range(-r, r + 1):
        for dx in range(-r, r + 1):
            out = np.maximum(out, p[r + dy:r + dy + a.shape[0], r + dx:r + dx + a.shape[1]])
    return out


def silhouette(weights, min_weight=0.12, close=4, max_side=480, max_hole=0.004):
    """Solid outline of a line drawing: strokes closed together and small holes filled (a hole bigger than
    max_hole of the image, like the space inside a dragon's loop, stays open). Computed on a copy shrunk to
    max_side pixels; returns (mask, scale) where scale = small / original."""
    h, w = weights.shape
    scale = min(1.0, max_side / max(h, w))
    small = np.asarray(Image.fromarray((weights * 255).astype(np.uint8)).resize(
        (max(1, int(w * scale)), max(1, int(h * scale))), Image.BILINEAR)).astype(np.float64) / 255.0
    m = small > min_weight * 0.6
    m = box_blur(m.astype(np.float64), close) > 1e-9
    # Holes: background the outside can't reach. Fill each one that's small enough.
    im = Image.fromarray(np.pad(m, 1).astype(np.uint8) * 255).copy()  # floodfill ignores numpy-backed images
    ImageDraw.floodfill(im, (0, 0), 128)
    a = np.asarray(im).copy()
    limit = max_hole * m.size
    while True:
        ys, xs = np.nonzero(a == 0)
        if len(ys) == 0:
            break
        im = Image.fromarray(a).copy()
        ImageDraw.floodfill(im, (int(xs[0]), int(ys[0])), 64)
        b = np.asarray(im)
        hole = b == 64
        a[hole] = 255 if hole.sum() <= limit else 128
    filled = a[1:-1, 1:-1] == 255
    m = box_blur(filled.astype(np.float64), close) > 1 - 1e-9
    return m, scale


def body_depth(mask, decay=0.45):
    """Half-thickness of a rounded body with this outline, per pixel of `mask` (in mask pixels).

    Each point is treated as lying on a tube whose radius is the local width of the shape (a leg is thin, a torso
    thick): d = distance to the outline, R = local radius, thickness sqrt(d (2R - d)) is a circular cross-section.
    """
    d = np.zeros(mask.shape)
    cur = mask.copy()
    while cur.any():
        d[cur] += 1.0
        # Erode by one pixel; outside the image counts as outside the shape.
        p = np.pad(cur, 1)
        nxt = cur.copy()
        for dy in (-1, 0, 1):
            for dx in (-1, 0, 1):
                nxt &= p[1 + dy:1 + dy + cur.shape[0], 1 + dx:1 + dx + cur.shape[1]]
        cur = nxt
    r = d.copy()
    for _ in range(int(d.max() / decay) + 2):
        nr = np.where(mask, np.maximum(r, _shift_max(r) - decay), 0.0)
        if np.array_equal(nr, r):
            break
        r = nr
    return np.sqrt(np.maximum(d * (2 * r - d), 0.0))


def depth_at(depth, scale, pts):
    """Samples a body_depth map (computed at `scale`) at original-resolution points; result in original pixels."""
    h, w = depth.shape
    xi = np.clip((pts[:, 0] * scale).astype(int), 0, w - 1)
    yi = np.clip((pts[:, 1] * scale).astype(int), 0, h - 1)
    return depth[yi, xi] / scale


def two_sided(z, rng, front=0.5, rank=None):
    """Puts each point on the front or back surface of a body of half-thickness z.

    With `rank` (e.g. how bright the picture is under each point), the highest-ranked `front` share goes on the
    front surface, so the picture's lines stay crisp from the audience and the back is fill; otherwise sides
    are random with probability `front`.
    """
    if rank is None:
        sign = np.where(rng.random(len(z)) < front, 1.0, -1.0)
    else:
        order = np.argsort(-(np.asarray(rank, dtype=np.float64) + rng.random(len(z)) * 1e-6))
        sign = -np.ones(len(z))
        sign[order[:int(round(front * len(z)))]] = 1.0
    return z * sign


def weights_at(weights, pts):
    h, w = weights.shape
    return weights[np.clip(pts[:, 1].astype(int), 0, h - 1), np.clip(pts[:, 0].astype(int), 0, w - 1)]


def detect_dots(rgb, mask, blur=2.0, radius=5, threshold=0.3):
    """Finds individual drone lights in a sharp photo: local brightness peaks at least `radius` pixels apart.

    Returns m x 2 float array of (x, y) pixel coordinates.
    """
    v = np.asarray(Image.fromarray(rgb).filter(ImageFilter.GaussianBlur(blur))).astype(np.float64).max(axis=2) / 255.0
    # Tiny noise breaks ties on saturated (flat white) dots, so each dot has one peak.
    v += np.random.default_rng(0).random(v.shape) * 1e-4
    pad = np.pad(v, radius, constant_values=0.0)
    peak = np.zeros_like(v)
    for dy in range(-radius, radius + 1):
        for dx in range(-radius, radius + 1):
            if dx * dx + dy * dy <= radius * radius:
                peak = np.maximum(peak, pad[radius + dy:radius + dy + v.shape[0], radius + dx:radius + dx + v.shape[1]])
    ys, xs = np.nonzero((v >= peak) & (v > threshold) & mask)
    return np.stack([xs, ys], axis=1).astype(np.float64) + 0.5


def neighbor_pairs(pts, radius):
    """All pairs (i, j), i != j, of 2D/3D points closer than radius. Uses a grid of radius-sized cells."""
    cell = np.floor(pts / radius).astype(np.int64)
    cell -= cell.min(axis=0)
    dims = cell.max(axis=0) + 3
    cell += 1

    def key(c):
        k = c[:, 0]
        for a in range(1, c.shape[1]):
            k = k * dims[a] + c[:, a]
        return k

    keys = key(cell)
    order = np.argsort(keys, kind="stable")
    sorted_keys = keys[order]
    offsets = np.array(np.meshgrid(*[[-1, 0, 1]] * pts.shape[1], indexing="ij")).reshape(pts.shape[1], -1).T
    ii, jj = [], []
    for off in offsets:
        nk = key(cell + off)
        lo = np.searchsorted(sorted_keys, nk, side="left")
        hi = np.searchsorted(sorted_keys, nk, side="right")
        counts = hi - lo
        if counts.sum() == 0:
            continue
        i = np.repeat(np.arange(len(pts)), counts)
        start = np.repeat(lo, counts)
        within = np.arange(counts.sum()) - np.repeat(np.cumsum(counts) - counts, counts)
        j = order[start + within]
        ii.append(i)
        jj.append(j)
    i = np.concatenate(ii)
    j = np.concatenate(jj)
    d2 = ((pts[i] - pts[j]) ** 2).sum(axis=1)
    keep = (i != j) & (d2 < radius * radius)
    return i[keep], j[keep]


def repulsion(pts, radius):
    """Push on each point from its neighbors closer than radius, stronger the closer they are."""
    i, j = neighbor_pairs(pts, radius)
    v = pts[i] - pts[j]
    d = np.sqrt((v * v).sum(axis=1))
    d = np.maximum(d, 1e-6)
    push = ((radius - d) / d)[:, None] * v
    disp = np.zeros_like(pts)
    np.add.at(disp, i, push)
    return disp


def point_colors(rgb, weights, pts, radius=3, saturation=1.35, white_below=0.18):
    """LED color for each point: the brightness-weighted average color around it, at full LED brightness."""
    f = rgb.astype(np.float64) / 255.0
    v = np.maximum(weights, 1e-4)
    acc = box_blur(f * v[..., None], radius)
    norm = box_blur(v, radius)[..., None]
    avg = acc / np.maximum(norm, 1e-9)
    h, w = weights.shape
    xi = np.clip(pts[:, 0].astype(int), 0, w - 1)
    yi = np.clip(pts[:, 1].astype(int), 0, h - 1)
    c = avg[yi, xi]
    mx = c.max(axis=1, keepdims=True)
    mn = c.min(axis=1, keepdims=True)
    sat = (mx - mn) / np.maximum(mx, 1e-9)
    # Push channels away from the brightest one to undo the video's washed-out colors, then light the LED fully.
    boosted = mx - (mx - c) * saturation
    boosted = np.clip(boosted / np.maximum(mx, 1e-9), 0.0, 1.0)
    boosted[sat[:, 0] < white_below] = 1.0
    return rgb_ints(boosted)


def rgb_ints(c):
    c = np.clip(np.round(np.asarray(c, dtype=np.float64) * 255.0), 0, 255).astype(np.int64)
    return (c[:, 0] << 16) | (c[:, 1] << 8) | c[:, 2]


def hex_color(h):
    return int(h.lstrip("#"), 16)


def place(pts, box, center, height=None, width=None, flip_y=True):
    """Maps pixel points (x, y down) to world (x, y up, z=0): `box` (x0, y0, x1, y1) in pixels scaled to the
    given height or width in blocks, centered on `center` (x, y)."""
    x0, y0, x1, y1 = box
    k = height / (y1 - y0) if height is not None else width / (x1 - x0)
    cx, cy = (x0 + x1) / 2, (y0 + y1) / 2
    out = np.zeros((len(pts), 3))
    out[:, 0] = center[0] + (pts[:, 0] - cx) * k
    out[:, 1] = center[1] + ((cy - pts[:, 1]) if flip_y else (pts[:, 1] - cy)) * k
    return out


def bbox(weights, min_weight=0.12):
    ys, xs = np.nonzero(weights > min_weight)
    return xs.min(), ys.min(), xs.max() + 1, ys.max() + 1


# ---------------------------------------------------------------- assignment


def assign(src, dst, k=24, rounds=10):
    """Matches drones to spots: returns perm with drone i flying to dst[perm[i]].

    Minimizes the total squared distance (approximately): with that cost, straight paths flown at the same
    time don't cross. Greedy matching over each drone's k nearest spots, then pairwise swaps.
    """
    n = len(src)
    assert len(dst) == n
    k = min(k, n)
    cand = np.empty((n, k), dtype=np.int64)
    cand_cost = np.empty((n, k))
    for s in range(0, n, 512):
        d2 = ((src[s:s + 512, None, :] - dst[None, :, :]) ** 2).sum(axis=2)
        part = np.argpartition(d2, k - 1, axis=1)[:, :k]
        cand[s:s + 512] = part
        cand_cost[s:s + 512] = np.take_along_axis(d2, part, axis=1)
    order = np.argsort(cand_cost, axis=None)
    perm = np.full(n, -1, dtype=np.int64)
    taken = np.zeros(n, dtype=bool)
    rows, cols = np.unravel_index(order, cand_cost.shape)
    for i, j in zip(rows.tolist(), cols.tolist()):
        if perm[i] < 0:
            t = cand[i, j]
            if not taken[t]:
                perm[i] = t
                taken[t] = True
    left = np.nonzero(perm < 0)[0]
    if len(left):
        free = np.nonzero(~taken)[0]
        d2 = ((src[left, None, :] - dst[None, free, :]) ** 2).sum(axis=2)
        for _ in range(len(left)):
            a, b = np.unravel_index(np.argmin(d2), d2.shape)
            perm[left[a]] = free[b]
            d2[a, :] = np.inf
            d2[:, b] = np.inf

    # Pairwise swaps: drone i trades spots with the drone holding one of i's candidate spots when that lowers
    # the total. Each pass proposes one swap per drone, keeps the best non-overlapping ones and applies them.
    def cost(i, t):
        return ((src[i] - dst[t]) ** 2).sum(axis=-1)

    owner = np.empty(n, dtype=np.int64)
    everyone = np.arange(n)
    for _ in range(rounds):
        swaps = 0
        for col in range(k):
            owner[perm] = everyone
            t = cand[:, col]
            j = owner[t]
            ti = perm
            gain = cost(everyone, ti) + cost(j, t) - cost(everyone, t) - cost(j, ti)
            ok = (gain > 1e-9) & (j != everyone)
            if not ok.any():
                continue
            i_ok, j_ok, g_ok = everyone[ok], j[ok], gain[ok]
            order_ = np.argsort(-g_ok)
            used = np.zeros(n, dtype=bool)
            take = []
            for a in order_.tolist():
                x, y = i_ok[a], j_ok[a]
                if not used[x] and not used[y]:
                    used[x] = used[y] = True
                    take.append(a)
            take = np.array(take, dtype=np.int64)
            xs, ys = i_ok[take], j_ok[take]
            px, py = perm[xs].copy(), perm[ys].copy()
            perm[xs], perm[ys] = py, px
            swaps += len(take)
        if swaps == 0:
            break
    return perm


# ---------------------------------------------------------------- timeline


class Timeline:
    """Builds a show key by key. All drones exist from start to end; dark drones are simply off."""

    def __init__(self, positions, colors):
        self.pos = np.asarray(positions, dtype=np.float64).copy()
        self.col = np.asarray(colors, dtype=np.int64).copy()
        self.n = len(self.pos)
        self.times = [0.0]
        self.ease = []
        self.keys_pos = [self.pos.copy()]
        self.keys_col = [self.col.copy()]

    @property
    def now(self):
        return self.times[-1]

    def key(self, duration, positions=None, colors=None, ease=EASE_SMOOTH):
        """Adds a key `duration` seconds after the last one. Drones move/fade there along the segment."""
        if duration <= 0:
            raise ValueError("duration must be positive")
        if positions is not None:
            self.pos = np.asarray(positions, dtype=np.float64).copy()
        if colors is not None:
            self.col = np.asarray(colors, dtype=np.int64).copy()
        self.times.append(self.now + duration)
        self.ease.append(ease)
        self.keys_pos.append(self.pos.copy())
        self.keys_col.append(self.col.copy())

    def hold(self, duration):
        self.key(duration, ease=EASE_LINEAR)

    def fly_to(self, targets, colors, speed=7.0, min_time=6.0, max_time=20.0, duration=None):
        """Assigns drones to `targets` (n x 3, one per drone) and flies there. Returns the assignment, so
        callers can look up which drone got which spot."""
        perm = assign(self.pos, targets)
        dist = np.linalg.norm(targets[perm] - self.pos, axis=1).max()
        if duration is None:
            # Smoothstep peaks at 1.5x the average speed.
            duration = float(np.clip(dist * 1.5 / speed, min_time, max_time))
        self.key(duration, targets[perm], np.asarray(colors)[perm])
        return perm

    def spread_landings(self, spacing=2.0, low=0.75, shortest=2.0, speed=14.0, reach=110.0):
        """Gives every drone that comes down dark during the show a landing spot of its own: drones that flew one
        above or behind the other would land on the same one. They head for it on the way down, and back to where
        they're needed as they take off, only while they're dark. Returns how many landings were moved."""
        times = np.array(self.times)
        P = np.stack(self.keys_pos, axis=1)  # n x K x 3
        C = np.stack(self.keys_col, axis=1)
        dark = np.maximum(np.maximum(C >> 16 & 255, C >> 8 & 255), C & 255) <= 10
        last = len(times) - 1

        def runs(mask):
            edges = np.flatnonzero(np.diff(np.concatenate([[0], mask.astype(np.int8), [0]])))
            return zip(edges[::2].tolist(), (edges[1::2] - 1).tolist())

        stays, taken = [], []  # landings: drone, first and last key on the ground, first and last key it may move in
        for d in range(self.n):
            for d0, d1 in runs(dark[d]):
                rests = [(a, b) for a, b in runs(P[d, d0:d1 + 1, 1] < low) if times[d0 + b] - times[d0 + a] >= shortest]
                for i, (a, b) in enumerate(rests):
                    a, b = d0 + a, d0 + b
                    if a == 0:  # still where it took off from
                        taken.append((P[d, a, 0], P[d, a, 2], 0.0, times[b]))
                        continue
                    # Two landings in a row share the flight between them.
                    first = d0 if i == 0 else (d0 + rests[i - 1][1] + a + 1) // 2
                    final = d1 if i == len(rests) - 1 else (b + d0 + rests[i + 1][0]) // 2
                    first = max(first, int(np.searchsorted(times, times[a] - 5.0)))
                    if final < last:
                        final = min(final, int(np.searchsorted(times, times[b] + 3.0)))
                    stays.append((d, a, b, first, final))
        stays.sort(key=lambda s: times[s[1]])
        line = np.arange(-reach, reach + 0.1, spacing)
        spots = np.stack(np.meshgrid(line, line[line <= 100]), axis=-1).reshape(-1, 2)
        moved, i = 0, 0
        while i < len(stays):
            j = i
            while j < len(stays) and times[stays[j][1]] < times[stays[i][1]] + 1.0:
                j += 1
            batch, i = stays[i:j], j
            t0, t1 = min(times[s[3]] for s in batch), max(times[s[4]] for s in batch)
            busy = np.array([(x, z) for x, z, a, b in taken if a < t1 and b > t0]).reshape(-1, 2)
            free = np.ones(len(spots), dtype=bool)
            for k in range(0, len(busy), 256):
                free &= (((spots[:, None, :] - busy[None, k:k + 256, :]) ** 2).sum(axis=2) > (spacing * 0.8) ** 2).all(axis=1)
            open_ = spots[free]
            # Between where it comes down and where it's needed next.
            want = np.array([(P[d, a, [0, 2]] + P[d, b, [0, 2]]) / 2 for d, a, b, _, _ in batch])
            pick = np.full(len(batch), -1)
            cost = ((want[:, None, :] - open_[None, :, :]) ** 2).sum(axis=2).astype(np.float32)
            while (pick < 0).any():
                todo = np.flatnonzero(pick < 0)
                near = cost[todo].argmin(axis=1)
                order = np.argsort(cost[todo, near])
                _, firsts = np.unique(near[order], return_index=True)
                pick[todo[order[firsts]]] = near[order[firsts]]
                cost[:, near[order[firsts]]] = np.inf
            chosen = open_[pick]
            chosen = chosen[assign(np.column_stack([want, np.zeros(len(want))]), np.column_stack([chosen, np.zeros(len(want))]))]
            for (d, a, b, first, final), spot in zip(batch, chosen):
                there = np.linalg.norm(P[d, a, [0, 2]] - spot) * 1.5 / speed
                back = np.linalg.norm(P[d, b, [0, 2]] - spot) * 1.5 / speed
                begin, stop = times[first], times[final]
                down = max(times[a], begin + there)
                up = np.inf if final == last else min(times[b], stop - back)
                if down > up:  # in a hurry: no time to stay
                    share = max(there, 0.1) / max(there + back, 0.2)
                    down = up = begin + (stop - begin) * share
                    if stop - begin < 0.15 * (there + back):
                        taken.append((P[d, a, 0], P[d, a, 2], times[a], times[b]))
                        continue
                begin = max(begin, down - max(there, 1.5)) if down > begin else begin
                t = times[first:final + 1]
                w = np.clip((t - begin) / max(down - begin, 1e-6), 0, 1)
                if np.isfinite(up):
                    leave = min(stop, up + max(back, 1.5))
                    w = np.minimum(w, np.clip((leave - t) / max(leave - up, 1e-6), 0, 1))
                w = (w * w * (3 - 2 * w))[:, None]
                path = P[d, first:final + 1]
                hop = min(4.0, 0.2 * min(there, back) * speed / 1.5)
                new = path * (1 - w) + np.array([spot[0], 0.0, spot[1]]) * w
                new[:, 1] += (4 * w * (1 - w))[:, 0] * hop
                P[d, first:final + 1] = new
                taken.append((spot[0], spot[1], down, up))
                moved += 1
        for k in range(len(times)):
            self.keys_pos[k] = P[:, k].copy()
        return moved

    def write(self, path, name, credit, view_distance=None, music=None, center=None):
        times = [round(t, 3) for t in self.times]
        P = np.stack(self.keys_pos, axis=1)  # n x K x 3
        C = np.stack(self.keys_col, axis=1)  # n x K
        drones = []
        for d in range(self.n):
            drones.append({
                "name": str(d),
                "pos": [round(float(v), 2) for v in P[d].ravel()],
                "color": [int(v) for v in C[d]],
            })
        data = {"format": "dshow/2", "name": name, "credit": credit, "times": times, "ease": self.ease,
                "drones": drones}
        if view_distance:
            # How far from the show's center the audience should stand (blocks); /droneshow play uses it.
            data["view_distance"] = view_distance
        if music:
            # A music disc everyone hears from the moment the show is played ("otherside", "pigstep", ...).
            data["music"] = music
        if center is not None:
            # The [x, z] point to put straight ahead of the audience (default: the middle of all drone positions).
            data["center"] = [float(center[0]), float(center[1])]
        raw = json.dumps(data, separators=(",", ":")).encode("utf-8")
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        with gzip.open(path, "wb", compresslevel=9) as f:
            f.write(raw)
        return len(raw)


# ---------------------------------------------------------------- previews


def render_preview(pos, col, path, size=(1200, 760), bounds=(-160, 30, 160, 240), yaw=0.0):
    """One moment as glowing dots on black, seen from the audience (yaw 0) or from `yaw` degrees around to
    the right (90 = from the right side). Back-to-front order doesn't matter: lights add up."""
    w, h = size
    x0, y0, x1, y1 = bounds
    img = np.zeros((h, w, 3))
    lit = col > 0
    a = math.radians(yaw)
    x = pos[:, 0] * math.cos(a) - pos[:, 2] * math.sin(a)
    pos = np.stack([x, pos[:, 1], pos[:, 2]], axis=1)
    px = ((pos[lit, 0] - x0) / (x1 - x0) * (w - 1)).astype(int)
    py = ((y1 - pos[lit, 1]) / (y1 - y0) * (h - 1)).astype(int)
    c = np.stack([(col[lit] >> 16) & 255, (col[lit] >> 8) & 255, col[lit] & 255], axis=1) / 255.0
    ok = (px >= 0) & (px < w) & (py >= 0) & (py < h)
    np.add.at(img, (py[ok], px[ok]), c[ok])
    glow = box_blur(img, 1) * 3.0 + box_blur(img, 3) * 2.0 + img
    Image.fromarray((np.clip(glow, 0, 1) * 255).astype(np.uint8)).save(path)
