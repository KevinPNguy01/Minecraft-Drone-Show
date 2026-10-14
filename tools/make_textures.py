"""Paints the drone's pixel-art textures into the mod's assets folder.

    python tools/make_textures.py

The UV layout follows DroneModel: a box of size (w, h, d) at texOffs (u, v) uses the strip
u..u+2(w+d), v..v+d+h (top and bottom faces in the first d rows, the four sides below them).
"""
import math
import os
import random

from PIL import Image

OUT = os.path.join(os.path.dirname(__file__), "..", "mod", "src", "main", "resources", "assets", "droneshow", "textures", "entity", "drone")
rng = random.Random(7)


def shade(rgb, amount):
    return tuple(max(0, min(255, c + amount)) for c in rgb) + (255,)


def fill_box(img, u, v, w, h, d, top, side, bottom=None, noise=6):
    """Paint every face of a model box, with light Minecraft-style pixel noise."""
    bottom = bottom or shade(side, -18)[:3]
    faces = [
        ((u + d, v, w, d), top),                 # top
        ((u + d + w, v, w, d), bottom),          # bottom
        ((u, v + d, d, h), side),                # left
        ((u + d, v + d, w, h), shade(side, 10)[:3]),   # front
        ((u + d + w, v + d, d, h), side),        # right
        ((u + 2 * d + w, v + d, w, h), shade(side, -10)[:3]),  # back
    ]
    for (x0, y0, fw, fh), color in faces:
        for x in range(x0, x0 + fw):
            for y in range(y0, y0 + fh):
                img.putpixel((x, y), shade(color, rng.randint(-noise, noise)))


def drone_texture():
    img = Image.new("RGBA", (32, 32), (0, 0, 0, 0))
    charcoal, graphite = (46, 48, 54), (62, 65, 72)
    fill_box(img, 0, 0, 6, 2, 6, top=graphite, side=charcoal)          # body
    # status lights and a vent on the body's top face
    img.putpixel((7, 1), (40, 220, 90, 255))
    img.putpixel((10, 1), (230, 60, 50, 255))
    for x in range(8, 10):
        for y in range(3, 5):
            img.putpixel((x, y), (30, 31, 35, 255))
    fill_box(img, 0, 8, 4, 1, 4, top=(88, 92, 102), side=(70, 73, 80))   # cap
    fill_box(img, 0, 13, 1, 1, 13, top=(105, 108, 116), side=(84, 87, 95), noise=4)  # arms
    fill_box(img, 24, 0, 2, 2, 2, top=(150, 154, 162), side=(36, 37, 42))  # motors
    # propellers: a zero-height box, only the top/bottom faces (7x1) show
    for x in range(16, 32):
        img.putpixel((x, 8), (205, 210, 218, 230) if x not in (20, 27) else (170, 175, 185, 230))
    return img


def led_texture():
    img = Image.new("RGBA", (16, 16), (0, 0, 0, 0))
    # White so the renderer's tint becomes the LED color; brighter center pixels read as a lens.
    fill_box(img, 0, 0, 3, 2, 3, top=(235, 235, 235), side=(225, 225, 225), bottom=(255, 255, 255), noise=3)
    img.putpixel((4, 1), (255, 255, 255, 255))
    return img


def glow_texture(size=32):
    img = Image.new("RGBA", (size, size))
    c = (size - 1) / 2
    for x in range(size):
        for y in range(size):
            r = math.hypot(x - c, y - c) / (size / 2)
            a = max(0.0, 1.0 - r) ** 2.2
            core = max(0.0, 1.0 - r * 3.5)
            img.putpixel((x, y), (255, 255, 255, int(255 * min(1.0, a * 0.85 + core))))
    return img


os.makedirs(OUT, exist_ok=True)
drone_texture().save(os.path.join(OUT, "drone.png"))
led_texture().save(os.path.join(OUT, "led.png"))
glow_texture().save(os.path.join(OUT, "glow.png"))
print("wrote", os.path.abspath(OUT))
