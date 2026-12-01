"""Makes the mod's two drone sounds, from nothing but math: one drone, and a swarm of them.

    python generator/drone_sounds.py mod/src/main/resources/assets/droneshow/sounds

Needs numpy and ffmpeg. Both sounds loop without a seam: every frequency in them fits the loop a whole number of times.
"""
import subprocess
import sys
from pathlib import Path

import numpy as np

RATE = 44100
rng = np.random.default_rng(2024)


def wobble(t, seconds, depth):
    """A slow random drift that repeats after ``seconds``: motors are never quite steady."""
    return sum(depth / k * np.sin(2 * np.pi * (k * t / seconds + rng.random())) for k in range(1, 6))


def noise(samples, shape):
    """Noise that repeats, its spectrum following shape(frequency)."""
    f = np.fft.rfftfreq(samples, 1 / RATE)
    out = np.fft.irfft(shape(f) * np.exp(2j * np.pi * rng.random(len(f))), samples)
    return out / np.std(out)


def rotor(t, seconds, hz, dull):
    """A rotor passing by ``hz`` times a second: a buzz of many overtones. A farther one is duller."""
    hz = max(1, round(hz * seconds)) / seconds
    angle = 2 * np.pi * (hz * t + rng.random()) + hz * wobble(t, seconds, 0.0035 * seconds)
    out = np.zeros_like(t)
    for n in range(1, int(7000 / hz)):
        f = n * hz
        # Louder around 1 kHz, where frames and propellers ring.
        level = n ** -0.95 * np.exp(-f / dull) * (1 + 1.6 * np.exp(-((f - 1050) / 500) ** 2) + np.exp(-((f - 2600) / 700) ** 2))
        out += level * np.sin(n * angle + 2 * np.pi * rng.random())
    # The two blades of a propeller aren't quite alike.
    return out + 0.18 * np.sin(angle * round(hz * seconds / 2) / (hz * seconds))


def drone(seconds):
    n = int(RATE * seconds)
    t = np.arange(n) / RATE
    out = sum(rotor(t, seconds, hz, 4000) for hz in (203, 209, 214.5, 222))
    air = noise(n, lambda f: 1 / (1 + (350 / np.maximum(f, 1)) ** 4) / (1 + (f / 3000) ** 2))
    return out / np.std(out) + 0.22 * air


def swarm(seconds, drones):
    n = int(RATE * seconds)
    t = np.arange(n) / RATE
    out = np.zeros(n)
    for _ in range(drones):
        level = rng.uniform(0.3, 1)
        one = rotor(t, seconds, rng.normal(212, 15), rng.uniform(1000, 3000))
        out += level * (1 + wobble(t, seconds, 0.12)) * one / np.std(one)
    air = noise(n, lambda f: 1 / (1 + (250 / np.maximum(f, 1)) ** 4) / (1 + (f / 1800) ** 2))
    return out / np.std(out) + 0.3 * air


def save(path, x, level):
    # Rounds off the few highest peaks, then sets the loudness.
    x = np.tanh(x / np.std(x) / 3)
    x *= level / np.std(x)
    print(f"{path.name}: {len(x) / RATE:.1f} s, peak {np.abs(x).max():.2f}, "
          f"seam {abs(x[0] - x[-1]) / np.abs(np.diff(x)).max():.2f} of the biggest step")
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "f32le", "-ar", str(RATE), "-ac", "1", "-i", "-",
                    "-c:a", "libvorbis", "-q:a", "4", "-map_metadata", "-1", "-bitexact", str(path)],
                   input=x.astype("<f4").tobytes(), check=True)


folder = Path(sys.argv[1])
folder.mkdir(parents=True, exist_ok=True)
save(folder / "drone.ogg", drone(4), 0.15)
save(folder / "swarm.ogg", swarm(8, 60), 0.15)
