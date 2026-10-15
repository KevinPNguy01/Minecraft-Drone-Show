"""Recreation of the 7,598-drone show over Yanji, China (3 September 2024, 72nd anniversary of Yanbian Korean
Autonomous Prefecture, drones by DAMODA), which set the Guinness World Record for the largest aerial image formed
by drones (the tiger).

The original flight files were never published. This rebuilds the show from the official Guinness World Records
video: each formation is traced from frames of the video (drone density and colors), the order follows the video,
the tiger is held 37 seconds as in the record, and 7,598 drones fly every scene. Transitions, takeoff and landing
are generated.

Usage:
    python generator/yanbian_2024.py shows/source/yanbian/frames shows/converted/yanbian_2024.dshow [--preview DIR]

Frames: the video (facebook.com/GuinnessWorldRecords/videos/1051386159956502, 1280x720) shown at 2x and captured
as four 800x450 tiles per moment, named <scene>-<tx><ty>.jpg (tx, ty = 0 or 1 for left/right, top/bottom):
    fan 0:32, wall 0:40, tiger 1:06, dancer 1:16, dragon 1:45, dragon2 1:58, yanji 2:30
plus single 2x tiles family.jpg (2:20, top left) and mountains.jpg (2:25, top right).
The polygons below are in those stitched 1600x900 coordinates.
"""

import argparse
import math
import time
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

import dronegen as dg

N = 7598
FONT = "C:/Windows/Fonts/msyhbd.ttc"
# Formation plane: audience side of the takeoff field, images 40-230 blocks up. Drones stay at least
# MIN_SPACING apart, as in real shows, which is what makes 7,598-drone pictures this big.
FRAME_CENTER = (0.0, 135.0)
FRAME_W, FRAME_H = 300.0, 190.0
MIN_SPACING = 1.0
PARK_Z = -25.0
# Where /droneshow play puts the audience: close enough that the pictures fill the view, looking up.
VIEW_DISTANCE = 260.0

SCENES = {
    # name: polygons to keep, polygons to drop (stitched 1600x900 frame coordinates)
    "fan": ([[(200, 20), (1300, 20), (1300, 660), (975, 660), (975, 603), (600, 603), (600, 660), (200, 660)]],
            [[(0, 0), (95, 0), (95, 95), (0, 95)]]),
    "wall": ([[(340, 100), (1200, 100), (1200, 520), (1080, 520), (1000, 600), (990, 640), (800, 640), (700, 560),
               (520, 600), (520, 640), (340, 640)]],
             [[(703, 526), (988, 526), (988, 622), (703, 622)]]),
    "tiger": ([[(578, 150), (712, 138), (722, 230), (900, 308), (1000, 368), (1046, 388), (1046, 452), (962, 452),
                (962, 556), (1012, 580), (900, 580), (700, 545), (598, 470), (578, 390)]], []),
    "dancer": ([[(295, 40), (1200, 40), (1200, 690), (858, 690), (852, 628), (505, 628), (505, 700), (295, 700)]],
               [[(200, 540), (330, 540), (330, 760), (200, 760)]]),
    "dragon": ([[(380, 25), (1225, 25), (1225, 520), (1135, 545), (1000, 548), (925, 576), (700, 578), (380, 560)]],
               [[(948, 522), (1010, 528), (1110, 580), (1250, 650), (1250, 720), (940, 600)]]),
    "dragon2": ([[(440, 50), (1270, 50), (1270, 738), (440, 738)]], []),
}


# How each traced picture becomes a 3D shape. The video and photo only show the audience's view, so depth is built
# from the outline: "body" puts drones on the front and back surfaces of a rounded body (a tube as thick as it is
# wide, times `body`), "wave" also swings it forward and back along its length (a dragon's coils), "landscape"
# tilts the scene so its bottom comes toward the audience, "bowl" curves it like an opening flower, "flat_above"
# keeps everything above that pixel row (lettering) as flat extruded text.
# FRONT of the drones (those on the picture's brightest lines) go on the front surface, the rest on the back, so
# lines stay crisp from the audience instead of doubling up with the back surface seen in perspective.
SHAPES = {
    "fan": {"bowl": 45.0},
    "wall": {"body": 0.45, "flat_above": 318},
    "dancer": {"body": 0.7},
    "dragon": {"body": 0.8, "wave": (26.0, 230.0)},
    "dragon2": {"body": 0.75, "wave": (18.0, 170.0)},
}
FRONT = 0.7
TIGER_DEPTH = 1.1
ROCK_DEPTH = 1.0
TEXT_DEPTH = 1.5


def shape_depth(w, pts, k, shape, rng, pos):
    """Depth (blocks, + toward the audience) for points `pts` (pixels) of picture weights `w`; `pos` is their
    flat world position, `k` blocks per pixel."""
    z = np.zeros(len(pts))
    if "body" in shape:
        m, s = dg.silhouette(w)
        z += dg.two_sided(dg.depth_at(dg.body_depth(m), s, pts) * k * shape["body"], rng,
                          front=FRONT, rank=dg.weights_at(w, pts))
    if "flat_above" in shape:
        text = pts[:, 1] < shape["flat_above"]
        z[text] = dg.two_sided(np.full(int(text.sum()), TEXT_DEPTH), rng)
    if "wave" in shape:
        amp, length = shape["wave"]
        z += amp * np.sin(2 * math.pi * pos[:, 0] / length)
    if "landscape" in shape:
        y0, y1 = pos[:, 1].min(), pos[:, 1].max()
        z += ((y0 + y1) / 2 - pos[:, 1]) / (y1 - y0) * shape["landscape"]
    if "bowl" in shape:
        cx, cy = pos[:, 0].mean(), pos[:, 1].mean()
        r2 = ((pos[:, 0] - cx) / (FRAME_W / 2)) ** 2 + ((pos[:, 1] - cy) / (FRAME_H / 2)) ** 2
        z += shape["bowl"] * (r2 - 0.5)
    return z


def blue_purple(r, g, b):
    return (b > r + 0.08) & (b > g + 0.05)


def cyan_or_blue(r, g, b):
    return b > r + 0.12


def not_street_light(r, g, b):
    # Street lights and windows are orange, yellow or white; the mountain panel is green, cyan and pale blue.
    return (b > r - 0.02) | (g > r + 0.12)


def load(path):
    return np.asarray(Image.open(path).convert("RGB"))


def stitch(frames, scene):
    im = Image.new("RGB", (1600, 900))
    for tx in (0, 1):
        for ty in (0, 1):
            im.paste(Image.open(frames / f"{scene}-{tx}{ty}.jpg").convert("RGB"), (tx * 800, ty * 450))
    return np.asarray(im)


def frame_scale(box, max_w=FRAME_W, max_h=FRAME_H):
    x0, y0, x1, y1 = box
    return min(max_w / (x1 - x0), max_h / (y1 - y0))


def fit_frame(pts_px, box, center=FRAME_CENTER):
    return dg.place(pts_px, box, center, width=(box[2] - box[0]) * frame_scale(box))


# The record image in Guinness World Records' 5280x3956 photo (image-of-a-tiger-standing-on-a-hill-formed-by-drones.jpg):
# tiger and cliff, above the hall's roof.
TIGER_PHOTO_BOX = (1680, 360, 3720, 2522)
TIGER_HEIGHT = 225.0


def tiger_from_photo(path, rng):
    """The record tiger from the full-resolution photo: every drone light that can be told apart stays exactly where
    it was photographed; the rest of the 7,598 fill the bright clumps where lights overlap (head, paws)."""
    x0, y0, x1, y1 = TIGER_PHOTO_BOX
    rgb = np.asarray(Image.open(path).convert("RGB").crop(TIGER_PHOTO_BOX))
    mask = np.ones(rgb.shape[:2], dtype=bool)
    dots = dg.detect_dots(rgb, mask)
    if len(dots) > N:
        dots = dots[rng.choice(len(dots), N, replace=False)]
    w = dg.image_weights(rgb, mask, threshold=0.2)
    box = (0, 0, x1 - x0, y1 - y0)
    k = TIGER_HEIGHT / (y1 - y0)
    extra = dg.sample_points(w, N - len(dots), rng, min_spacing=MIN_SPACING / k, fixed=dots)
    pts = np.concatenate([dots, extra])
    col = dg.point_colors(rgb, w, pts, radius=7, saturation=1.6)
    center = (0.0, FRAME_CENTER[1] - FRAME_H / 2 + TIGER_HEIGHT / 2)
    pos = dg.place(pts, box, center, height=TIGER_HEIGHT)

    # 3D: the cliff (warm white lights) and the tiger (purple, cyan, white) are separate solid bodies.
    f = dg.box_blur(rgb.astype(np.float64) / 255.0, 4)
    warm = (f[..., 0] > f[..., 2] + 0.03) & (f.max(axis=2) > 0.12)
    rock_mask = dg.box_blur(warm.astype(np.float64), 6) > 0.05
    xi = np.clip(pts[:, 0].astype(int), 0, rgb.shape[1] - 1)
    yi = np.clip(pts[:, 1].astype(int), 0, rgb.shape[0] - 1)
    on_rock = rock_mask[yi, xi]
    rock_m, rs = dg.silhouette(np.where(rock_mask, w, 0.0), close=5, max_hole=0.05)
    tiger_m, ts = dg.silhouette(np.where(rock_mask, 0.0, w), close=4)
    z = np.where(on_rock,
                 dg.depth_at(dg.body_depth(rock_m), rs, pts) * k * ROCK_DEPTH,
                 dg.depth_at(dg.body_depth(tiger_m), ts, pts) * k * TIGER_DEPTH)
    pos[:, 2] = dg.two_sided(z, rng, front=FRONT, rank=dg.weights_at(w, pts))
    return pos, col, len(dots)


WALL_TEXT_ROW = 318


def wall_lettering(rgb, rng):
    """Redraws the Great Wall scene's top band, which the video shows too blurred to trace: a red heart outline
    around "CHINA" in a dotted ring with five yellow stars, 爱我中华 (爱我中 red, 华 yellow) and purple sparkles above,
    at the positions and colors of the video frame (0:40, stitched 1600x900 coordinates).

    Returns the frame with the band redrawn, and the lettering separately as (text, font, height px, center px,
    color): it is written as dot-matrix text (see traced_scene), since sampled text this small blurs together."""
    out = rgb.copy()
    out[:WALL_TEXT_ROW] = 0
    s = 2  # draw at 2x and shrink, for smooth strokes
    im = Image.new("RGB", (1600 * s, WALL_TEXT_ROW * s))
    d = ImageDraw.Draw(im)
    # Heart outline.
    t = np.linspace(0, 2 * math.pi, 400)
    hx = 16 * np.sin(t) ** 3
    hy = 13 * np.cos(t) - 5 * np.cos(2 * t) - 2 * np.cos(3 * t) - np.cos(4 * t)
    heart = [((615 + 4.6 * x) * s, (232 - 4.6 * y) * s) for x, y in zip(hx, hy)]
    d.line(heart + [heart[0]], fill=(255, 40, 60), width=5 * s)
    # Dotted ring around the word.
    for a in np.linspace(0, 2 * math.pi, 70, endpoint=False):
        x, y = 616 + 128 * math.cos(a), 255 + 40 * math.sin(a)
        d.ellipse([(x - 2.5) * s, (y - 2.5) * s, (x + 2.5) * s, (y + 2.5) * s], fill=(170, 190, 255))
    # Five yellow stars.
    for cx, cy, r in [(535, 207, 17), (662, 213, 16), (497, 272, 15), (620, 300, 17), (745, 262, 14)]:
        pts = []
        for i in range(10):
            a = -math.pi / 2 + i * math.pi / 5
            rr = r if i % 2 == 0 else r * 0.42
            pts.append(((cx + rr * math.cos(a)) * s, (cy + rr * math.sin(a)) * s))
        d.line(pts + [pts[0]], fill=(255, 220, 60), width=3 * s)
    # The heart's line passes behind CHINA; leave room for the letters.
    d.rectangle([512 * s, 234 * s, 658 * s, 276 * s], fill=(0, 0, 0))
    texts = [("CHINA", "C:/Windows/Fonts/ariblk.ttf", 38, (585, 255), 0x78E1FF)]
    for ch, x, col in [("爱", 790, 0xFF1E32), ("我", 882, 0xFF1E32), ("中", 974, 0xFF2850), ("华", 1066, 0xFFD746)]:
        texts.append((ch, FONT, 80, (x, 222), col))
    # Sparkles over the lettering.
    for _ in range(170):
        x, y = rng.uniform(600, 1010), rng.uniform(110, 175)
        c = [(150, 110, 255), (210, 190, 255), (120, 120, 255)][rng.integers(0, 3)]
        d.ellipse([(x - 2) * s, (y - 2) * s, (x + 2) * s, (y + 2) * s], fill=c)
    band = np.asarray(im.resize((1600, WALL_TEXT_ROW), Image.LANCZOS))
    out[:WALL_TEXT_ROW] = band
    return out, texts


def traced_scene(frames, name, rng):
    rgb = stitch(frames, name)
    texts = []
    if name == "wall":
        rgb, texts = wall_lettering(rgb, rng)
    keep, drop = SCENES[name]
    mask = dg.polygon_mask((1600, 900), keep, drop)
    w = dg.image_weights(rgb, mask)
    box = dg.bbox(w)
    k = frame_scale(box)
    # Lettering as dot-matrix text: one drone per pixel of the text rendered at the drone spacing.
    text_pos, text_col = [], []
    for text, font, height, center, color in texts:
        g = dg.grid_text(text, font, rows=max(8, round(height * k / MIN_SPACING)), spacing=MIN_SPACING)
        g += fit_frame(np.array([center], dtype=np.float64), box)[0]
        g[:, 2] = dg.two_sided(np.full(len(g), TEXT_DEPTH), rng)
        text_pos.append(g)
        text_col.append(np.full(len(g), color))
    n_text = sum(len(g) for g in text_pos)
    pts = dg.sample_points(w, N - n_text, rng, min_spacing=MIN_SPACING / k)
    col = dg.point_colors(rgb, w, pts, radius=2)
    pos = fit_frame(pts, box)
    pos[:, 2] = shape_depth(w, pts, k, SHAPES[name], rng, pos)
    return np.concatenate([pos] + text_pos), np.concatenate([col] + text_col)


def component(rgb, polygon, color_filter, count, rng, center, height, threshold=0.16, shape=None, z=0.0):
    h, w_ = rgb.shape[:2]
    mask = dg.polygon_mask((w_, h), [polygon])
    w = dg.image_weights(rgb, mask, threshold=threshold, color_filter=color_filter)
    box = dg.bbox(w)
    k = height / (box[3] - box[1])
    pts = dg.sample_points(w, count, rng, min_spacing=MIN_SPACING / k)
    col = dg.point_colors(rgb, w, pts, radius=2)
    pos = dg.place(pts, box, center, height=height)
    pos[:, 2] = z + (shape_depth(w, pts, k, shape, rng, pos) if shape else dg.two_sided(np.full(count, TEXT_DEPTH), rng))
    return pos, col


def yanji_scene(frames, rng):
    """延吉 in the middle, ringed by four panels: 幸福延吉 (a family in hanbok), the city skyline,
    绿美延吉 (mountains and a wind turbine), 智慧延吉 (a circuit tree), joined by a dotted ring. As in the real show the
    panels stand around a ring in 3D: family left, mountains right, skyline at the back (raised), tree at the front
    (lowered), so from the ground neither covers the text."""
    big = stitch(frames, "yanji")
    family = load(frames / "family.jpg")
    mountains = load(frames / "mountains.jpg")
    ring_n = 420
    relief = {"body": 0.3}
    parts = [
        # image, polygon, filter, share, center, height, 3D shape (None = extruded text), depth
        (big, [(570, 288), (765, 288), (765, 430), (570, 430)], blue_purple, 0.17, (-21, 112), 34, None, 0),  # 延
        (big, [(772, 262), (910, 262), (910, 420), (772, 420)], blue_purple, 0.13, (21, 112), 35, None, 0),  # 吉
        (big, [(578, 48), (872, 48), (872, 197), (578, 197)], None, 0.17, (0, 168), 30, relief, -30),  # skyline
        (family, [(262, 108), (522, 108), (522, 442), (262, 442)], None, 0.21, (-80, 105), 66, relief, 0),
        (mountains, [(160, 178), (470, 178), (470, 238), (412, 238), (402, 340), (395, 378), (160, 378)],
         not_street_light, 0.15, (80, 108), 42, relief, 0),
        (big, [(432, 492), (705, 492), (705, 708), (432, 708)], cyan_or_blue, 0.17, (0, 50), 36, relief, 30),  # tree
    ]
    total = N - ring_n
    counts = [int(round(p[3] * total)) for p in parts]
    counts[-1] += total - sum(counts)
    pos, col = [], []
    # Layout drawn for a 220 x 140 frame centered at y=110; scaled to the frame in use.
    s = FRAME_H / 140.0
    for (img, poly, filt, _, center, height, shape, z), count in zip(parts, counts):
        center = (center[0] * s, FRAME_CENTER[1] + (center[1] - 110) * s)
        p, c = component(img, poly, filt, count, rng, center, height * s, shape=shape, z=z * s)
        pos.append(p)
        col.append(c)
    a = np.linspace(0, 2 * math.pi, ring_n, endpoint=False)
    ring = np.zeros((ring_n, 3))
    # A ring through the four panels, tipped toward the audience so it reads as an ellipse from the front.
    ring[:, 0] = 112 * s * np.cos(a)
    ring[:, 1] = FRAME_CENTER[1] - 66 * s * np.sin(a)
    ring[:, 2] = 30 * s * np.sin(a)
    pos.append(ring)
    col.append(np.full(ring_n, 0xE8E8F0))
    return np.concatenate(pos), np.concatenate(col)


def banner_scene(rng):
    """庆祝延边朝鲜族自治州成立72周年, written stroke by stroke in red under a blue drone firework.
    Returns positions, final colors, per-drone reveal order (0..1, -1 = firework), firework info."""
    w, boxes = dg.text_weights(["庆祝延边朝鲜族自治州", "成立72周年"], FONT, 120)
    text_n, fw_n = 3600, 600
    box = dg.bbox(w, 0.3)
    width = 280.0
    pts = dg.sample_points(w, text_n, rng, min_weight=0.3, min_spacing=MIN_SPACING * (box[2] - box[0]) / width)
    pos = dg.place(pts, box, (-10, FRAME_CENTER[1] + 4), width=width)
    pos[:, 2] = dg.two_sided(np.full(text_n, TEXT_DEPTH), rng)
    col = np.full(text_n, 0xFF2A2A)
    # Reveal order: by character, in reading order.
    order = np.zeros(text_n)
    for i, (_, x0, y0, x1, y1) in enumerate(boxes):
        inside = (pts[:, 0] >= x0 - 2) & (pts[:, 0] <= x1 + 2) & (pts[:, 1] >= y0 - 2) & (pts[:, 1] <= y1 + 2)
        order[inside] = i / len(boxes)
    # Firework: a sphere of drones that bursts out from its center.
    v = rng.normal(size=(fw_n, 3))
    v /= np.linalg.norm(v, axis=1, keepdims=True)
    fw_center = np.array([85.0, FRAME_CENTER[1] + 68.0, 0.0])
    fw_end = fw_center + v * 22.0 * (0.85 + 0.15 * rng.random((fw_n, 1)))
    fw_start = fw_center + v * 1.5
    return pos, col, order, fw_start, fw_end


def takeoff_pads():
    """Take-off boxes of 12 drones (3 x 4), as at the real show, laid out behind the formation plane."""
    pts = []
    box_cols = 33
    b = 0
    while len(pts) < N:
        bx, bz = b % box_cols, b // box_cols
        for i in range(12):
            if len(pts) == N:
                break
            x = (bx - (box_cols - 1) / 2) * 3.2 + (i % 3 - 1) * 0.8
            z = -12.0 - bz * 2.6 - (i // 3) * 0.6
            pts.append((x, 0.0, z))
        b += 1
    return np.array(pts)


def rainbow(t):
    """Magenta -> violet -> blue -> cyan -> yellow -> orange -> red, t in 0..1 (the opening's colors)."""
    stops = [(0.0, (1.0, 0.15, 0.85)), (0.2, (0.55, 0.25, 1.0)), (0.38, (0.15, 0.35, 1.0)),
             (0.55, (0.1, 0.85, 1.0)), (0.72, (0.95, 0.95, 0.15)), (0.86, (1.0, 0.55, 0.1)), (1.0, (1.0, 0.12, 0.12))]
    t = np.clip(t, 0, 1)
    out = np.zeros((len(t), 3))
    for (a, ca), (b, cb) in zip(stops, stops[1:]):
        m = (t >= a) & (t <= b)
        f = ((t[m] - a) / (b - a))[:, None]
        out[m] = np.array(ca) * (1 - f) + np.array(cb) * f
    return dg.rgb_ints(out)


def sparkle_cloud(rng):
    p = np.zeros((N, 3))
    p[:, 0] = rng.uniform(-FRAME_W / 2, FRAME_W / 2, N)
    p[:, 1] = rng.uniform(FRAME_CENTER[1] - FRAME_H / 2, FRAME_CENTER[1] + FRAME_H / 2, N)
    p[:, 2] = rng.uniform(-30, 25, N)
    return p


def sparkle_colors(rng):
    palette = np.array([0xFFFFFF, 0xC8B4FF, 0x9C6BFF, 0x7A5CFF, 0, 0])
    return palette[rng.integers(0, len(palette), N)]


def parking(count, rng):
    """Dark drones wait behind the image, spread over its area."""
    cols = int(math.ceil(math.sqrt(count * FRAME_W / FRAME_H)))
    rows = int(math.ceil(count / cols))
    xs = np.linspace(-FRAME_W / 2, FRAME_W / 2, cols)
    ys = np.linspace(FRAME_CENTER[1] - FRAME_H / 2, FRAME_CENTER[1] + FRAME_H / 2, rows)
    g = np.array([(x, y, PARK_Z) for y in ys for x in xs])[:count]
    return g


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("frames", type=Path)
    ap.add_argument("out", type=Path)
    ap.add_argument("--preview", type=Path)
    ap.add_argument("--tiger-photo", type=Path,
                    help="full-resolution Guinness tiger photo (default: <frames>/../photo/tiger-photo.jpg if present)")
    ap.add_argument("--seed", type=int, default=72)
    args = ap.parse_args()
    rng = np.random.default_rng(args.seed)
    t0 = time.time()

    def log(msg):
        print(f"[{time.time() - t0:6.1f}s] {msg}", flush=True)

    formations = {}
    photo = args.tiger_photo or args.frames.parent / "photo" / "tiger-photo.jpg"
    for name in ["fan", "wall", "tiger", "dancer", "dragon", "dragon2"]:
        if name == "tiger" and photo.exists():
            pos, col, detected = tiger_from_photo(photo, rng)
            formations[name] = (pos, col)
            log(f"tiger from the photo: {detected} drones detected, {N - detected} filled in")
            continue
        formations[name] = traced_scene(args.frames, name, rng)
        log(f"traced {name}")
    formations["yanji"] = yanji_scene(args.frames, rng)
    log("traced yanji")
    b_pos, b_col, b_order, fw_start, fw_end = banner_scene(rng)
    log("banner")

    pads = takeoff_pads()
    tl = dg.Timeline(pads, np.zeros(N, dtype=np.int64))
    previews = {}

    def snap(label):
        previews[label] = (tl.pos.copy(), tl.col.copy())

    # Takeoff: drones light up on the field and rise in rainbow streams that fan out (video 0:16).
    tl.hold(3.0)
    span = (pads[:, 0] - pads[:, 0].min()) / np.ptp(pads[:, 0])
    rows = (pads[:, 2].max() - pads[:, 2]) / np.ptp(pads[:, 2])
    colors = rainbow(span)
    lift = pads.copy()
    lift[:, 1] = 4.0
    tl.key(4.0, lift, colors)
    # Seven colored streams, each a narrow column leaning out from the middle as it climbs.
    bands = 7
    band = np.minimum((span * bands).astype(int), bands - 1)
    across = span * bands - band
    streams = np.zeros_like(pads)
    height = 40.0 + rows * 160.0
    base_x = (band - (bands - 1) / 2) * 22.0
    streams[:, 0] = base_x * (1.0 + height / 120.0) + (across - 0.5) * 14.0
    streams[:, 1] = height
    streams[:, 2] = (rows - 0.5) * -10.0 + (across - 0.5) * 3.0
    colors = rainbow((band + 0.5) / bands)
    tl.key(12.0, streams, colors)
    snap("1-rainbow-streams")

    # Sparkle cloud (video 0:24).
    tl.fly_to(sparkle_cloud(rng), sparkle_colors(rng), min_time=7.0)
    for _ in range(8):
        tl.key(0.6, colors=sparkle_colors(rng), ease=dg.EASE_LINEAR)
    snap("2-sparkles")

    holds = [("fan", 20.0), ("wall", 20.0), ("tiger", 37.0), ("dancer", 20.0), ("dragon", 20.0),
             ("dragon2", 15.0), ("yanji", 25.0)]
    for i, (name, hold) in enumerate(holds):
        pos, col = formations[name]
        tl.fly_to(pos, col, min_time=8.0)
        log(f"assigned {name} ({tl.times[-1] - tl.times[-2]:.1f}s flight), formed at {tl.now:.1f}s")
        tl.hold(hold)
        snap(f"{i + 3}-{name}")

    # Banner: drones take their places dark, then the text is written in reading order while a firework bursts.
    text_n, fw_n = len(b_pos), len(fw_start)
    park_n = N - text_n - fw_n
    targets = np.concatenate([b_pos, fw_start, parking(park_n, rng)])
    target_col = np.concatenate([np.zeros(text_n, dtype=np.int64), np.full(fw_n, 0xFFFFFF), np.zeros(park_n, dtype=np.int64)])
    perm = tl.fly_to(targets, target_col, min_time=9.0)
    owner = np.empty(N, dtype=np.int64)
    owner[perm] = np.arange(N)
    text_drones = owner[:text_n]
    fw_drones = owner[text_n:text_n + fw_n]
    steps = 8
    for s in range(1, steps + 1):
        c = tl.col.copy()
        c[text_drones[b_order <= s / steps + 1e-9]] = 0xFF2A2A
        p = None
        if s == 2:
            p = tl.pos.copy()
            p[fw_drones] = fw_end
            c[fw_drones] = 0x2A7BFF
        if s == 4:
            p = tl.pos.copy()
            p[fw_drones, 1] -= 4.0
            c[fw_drones] = 0
        tl.key(0.9, p, c, ease=dg.EASE_SMOOTH if p is not None else dg.EASE_LINEAR)
    tl.hold(12.0)
    snap("10-banner")

    # Finale sparkles, then everyone lands back in their boxes.
    tl.fly_to(sparkle_cloud(rng), sparkle_colors(rng), min_time=8.0)
    for _ in range(8):
        tl.key(0.6, colors=sparkle_colors(rng), ease=dg.EASE_LINEAR)
    snap("11-finale")
    above = pads.copy()
    above[:, 1] = 20.0
    tl.fly_to(above, np.full(N, 0x9C9CFF), min_time=12.0, max_time=20.0)
    tl.key(8.0, pads, np.zeros(N, dtype=np.int64))
    tl.hold(3.0)

    size = tl.write(args.out, "Yanbian 7,598 Drones (2024 world record)",
                    "DAMODA, Yanji, 3 Sept 2024 (recreated from Guinness World Records' video and photo)",
                    view_distance=VIEW_DISTANCE)
    log(f"wrote {args.out}: {N} drones, {len(tl.times)} keys, {tl.now:.0f}s, {size / 1e6:.1f} MB json, "
        f"{args.out.stat().st_size / 1e6:.1f} MB file")

    if args.preview:
        args.preview.mkdir(parents=True, exist_ok=True)
        for label, (p, c) in previews.items():
            dg.render_preview(p, c, args.preview / f"{label}.png")
        log(f"previews in {args.preview}")


if __name__ == "__main__":
    main()
