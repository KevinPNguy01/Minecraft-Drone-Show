# Show files

Place show files in the "droneshows" folder, and play them by their name. A folder or `.zip` counts as one show.

## Options

To change something about a show, place a text file named `<show>.options.json` next to it. For example, for `castle.skyc`, create `castle.options.json`:

```json
{
  "name": "My Castle Show",
  "music": "otherside",
  "scale": 1.5
}
```

All of the options:

| Option | What it does |
|---|---|
| `name` | Name of the show. |
| `credit` | Who made it. Shown in the chat when it's played. |
| `music` | Music disc to play, such as `otherside` or `pigstep`. Any other sound also works, such as `minecraft:music_disc.cat`. |
| `view_distance` | How many blocks away the show is played. |
| `scale` | Size of the show. 1 means one block per meter. |
| `rotate` | Rotates the show by this many degrees (counterclockwise from above). |
| `fps` | Frames per second, for files that count frames. The default is 24, or 10 for clever-show. |
| `time_unit` | `s` or `ms`, if a CSV file doesn't say. |
| `axes` | Which way x, y, and z point in a CSV or VVIZ file: `z_up`, `y_up` (z towards the audience), `y_up_z_away`, or `ned` (north, east, down). |
| `include` | Names of the objects that are drones in a 3D file, as a regular expression. For example, `^Drone`. |
| `color` | Where the colors are in a Blender file: `viewport`, `object`, `emission`, `base`, `light`, or `white`. |
| `color_frames` | `hold` or `delta`, if the colors of a VVIZ file are out of sync. |

## CSV

The first row names the columns. They can be in any order:

- `time` or `frame`
- `x`, `y`, `z` in meters. Z is up, and the audience is towards -Y (same as Blender).
- `r`, `g`, `b` (optional), from 0 to 255 or 0 to 1. A `color` column with `#RRGGBB` also works.
- `drone` (optional), if the file has more than one drone.

```
time,drone,x,y,z,r,g,b
0,1,0,0,0,255,0,0
0,2,3,0,0,255,0,0
5,1,0,0,20,0,0,255
5,2,3,0,20,0,0,255
```

Units in the name are understood, such as `Time [ms]` or `x [cm]`. Files from Skybrush, Vimdrones, and clever-show work without a first row. Commas, semicolons, tabs, and spaces all work. MAVSDK / PX4 files (`px`, `py`, `pz`) that count height downwards are detected.

## VVIZ

Positions and light colors are used. Pyro and headings are not.

Verge Aero and Finale 3D use the `frames` of a color differently. The mod detects which one it is. If the colors still look out of sync with the movement, set `color_frames` to the other one.

## Blender

Place the `.blend` file in your folder. Blender doesn't need to be installed, and files from Blender 2.5 to 5.2 should work.

The mod finds the drones by itself: the largest group of meshes with the same shape that move. If there are none, it uses lights, and then empties. If it picks the wrong objects, use the `include` option.

Colors come from whichever of these changes during the show: the viewport color of the material, the color of the object, the emission or base color of the material, or the color of the light.

The mod understands keyframes, parents, and the Copy Location, Copy Transforms, Limit Distance, and Limit Location constraints. Anything else that moves a drone (physics, rigs, drivers, paths, NLA, curve modifiers, other constraints) can only be calculated by Blender. Instead of playing the show wrong, the mod will tell you. You can then either:

- Run `/droneshow convert <file>`, if Blender is installed. This creates a `.dshow` file. Scripts inside of the Blender file are not run.
- Bake the animation in Blender (Object > Animation > Bake Action).

If Blender can't be found, set the environment variable `DRONESHOW_BLENDER` to the path of `blender.exe`. On a server, converting requires operator level 4.

## FBX and glTF

These usually contain the movement, but not the color changes. If your show has colors, use the Blender file or CSV instead.

When exporting FBX from Blender, turn off "NLA Strips" and "All Actions". When exporting glTF, use the "Scene" animation mode.

## Skybrush

Export your show as `.skyc`. Light effects in a Skybrush `.blend` file only exist while Skybrush is running, so always use the `.skyc`.

## .dshow

Gzipped JSON, one sample per drone every 1/`rate` seconds:

```json
{"format": "dshow/1", "name": "...", "credit": "...", "rate": 20, "samples": 5000,
 "drones": [{"name": "0", "pos": [x0, y0, z0, x1, y1, z1, ...], "color": [16777215, ...]}]}
```

Positions are in blocks (meters), Y up, with the lowest point of the show at y = 0. The audience stands on +Z looking toward -Z. Colors are `0xRRGGBB`; black means the LED is off.

`dshow/2` stores key moments instead of a fixed rate, so big shows stay small (a formation held for 30 seconds costs two keys). `times` lists the key times in seconds, `ease` has one entry per gap between keys (`0` linear, `1` smoothstep), and each drone has one position and one color per key. Positions and colors blend between keys. An optional `view_distance` (blocks) tells `/droneshow play` how far away to put the show when no distance is given. An optional `music` names a music disc (`"otherside"`, `"pigstep"`, or a sound event like `"minecraft:music_disc.cat"`) that everyone watching hears from the moment the show is played, on the Jukebox/Note Blocks volume. It follows the show: it pauses and carries on with it, jumps with it when you skip, seek or restart, starts at the right moment for someone who joins mid-show, and fades out when the show stops. An optional `center` (`[x, z]`) is the point put straight ahead of the audience; without it, a show is centered on everywhere its drones go, which is off-center if, say, a character walks in from far away.

```json
{"format": "dshow/2", "name": "...", "credit": "...", "times": [0, 3, 7.5], "ease": [0, 1],
 "drones": [{"name": "0", "pos": [x0, y0, z0, x1, y1, z1, x2, y2, z2], "color": [0, 16711680, 16711680]}]}
```
