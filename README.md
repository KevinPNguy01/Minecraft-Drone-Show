# Minecraft Drone Show

A Fabric mod for Minecraft Java **26.3** that imports real drone light shows and plays them in your world. Every drone is a small blocky quadcopter with an LED that changes color and glows at night, flying the show's real choreography.

- `converter/blend_to_dshow.py` turns a Blender drone show (`.blend`) into a `.dshow` file.
- `mod/` is the Fabric mod that plays `.dshow` files.

## Install

1. Install [Fabric Loader](https://fabricmc.net/use/installer/) for Minecraft 26.3, and put [Fabric API](https://modrinth.com/mod/fabric-api) (`0.162.0+26.3` or newer) in your `mods` folder.
2. Put `droneshow-0.1.0.jar` (from `mod/build/libs/`) in the same `mods` folder.
3. Start the game once. It creates a `droneshows` folder next to `mods`. Put `.dshow` or Skybrush `.skyc` files in it.

## Play a show

At night, in any world:

```
/droneshow list                         shows in the droneshows folder
/droneshow play <show> [distance] [scale]
/droneshow seek <seconds>               jump to a moment
/droneshow pause | resume | stop
/droneshow reload                       re-read changed show files
```

The show appears in front of you, turned to face you, standing on the ground there. With no distance it picks one that fits the whole show on screen. `scale` 0.5 makes it half size.

Your game draws the drones itself from the show data, so shows are visible at any render distance, and everyone in the same dimension sees them in sync. On a server, players need the mod installed to see shows. In single-player the commands work without cheats; on a server they need operator permission.

## Get shows

[Skybrush Studio for Blender](https://skybrush.io/modules/studio/) (free) exports `.skyc` files, which the mod plays directly: drop them in the `droneshows` folder. Trajectories (Bézier curves) and light programs are read as Skybrush defines them, sampled every 0.1 s. The free Skybrush server plans transitions and exports for up to 64 drones; bigger shows need a Skybrush license or come from other designers.


Shows used in testing come from [UgCS / DroneShowSoftware's sample animations](https://github.com/ugcs/ddc/tree/master/Animation_samples) (20, 35 and 50 drones, a Christmas show and more), licensed **CC BY-NC-ND 4.0**: free for personal, non-commercial use with credit, and not to be shared modified. This repository doesn't include them; download the `.blend` files from there.

Convert one with Blender (4.4 or newer; scripts inside the file stay disabled):

```
blender -b --factory-startup --disable-autoexec Animation_for_50_drones.blend --python converter/blend_to_dshow.py -- ugcs_50_drones.dshow --name "UgCS 50 Drones" --credit "UgCS (github.com/ugcs/ddc), CC BY-NC-ND 4.0"
```

The converter finds the drones on its own: the largest group of same-shaped meshes that move during the animation. If it picks wrong, pass `--include "REGEX"` to name them. Each drone's color comes from its material's animated viewport color (`diffuse_color`), which is how UgCS and most Blender drone show templates store LED colors.

### .dshow format

Gzipped JSON, one sample per drone every 1/`rate` seconds:

```json
{"format": "dshow/1", "name": "...", "credit": "...", "rate": 20, "samples": 5000,
 "drones": [{"name": "0", "pos": [x0, y0, z0, x1, y1, z1, ...], "color": [16777215, ...]}]}
```

Positions are in blocks (meters), Y up, with the lowest point of the show at y = 0. The audience stands on +Z looking toward -Z. Colors are `0xRRGGBB`; black means the LED is off.

`dshow/2` stores key moments instead of a fixed rate, so big shows stay small (a formation held for 30 seconds costs two keys). `times` lists the key times in seconds, `ease` has one entry per gap between keys (`0` linear, `1` smoothstep), and each drone has one position and one color per key. Positions and colors blend between keys. An optional `view_distance` (blocks) tells `/droneshow play` how far away to put the show when no distance is given. An optional `music` names a music disc (`"otherside"`, `"pigstep"`, or a sound event like `"minecraft:music_disc.cat"`) that everyone watching hears from the moment the show is played, on the Jukebox/Note Blocks volume. It follows the show: it pauses and carries on with it, jumps with it when you skip, seek or restart, starts at the right moment for someone who joins mid-show, and fades out when the show stops. An optional `center` (`[x, z]`) is the point put straight ahead of the audience; without it, a show is centered on everywhere its drones go, which is off-center if, say, a character walks in from far away.

While a show plays, a bar at the top of the screen shows its name, time, duration and progress (yellow while paused), and clickable buttons in chat restart it, jump 10 seconds back or forward, pause, resume or stop it. The buttons run the matching command as whoever clicks, quietly (so the buttons stay where they are in chat) and without Minecraft's "elevated permissions" prompt (anyone can use them in single player; on a server, operators). `/droneshow controls` shows the buttons again; `/droneshow skip <seconds>` (negative goes back) and `/droneshow restart` do the same from the command line.

Every show waits 1.5 seconds after `/droneshow play` with its drones sitting on the ground, so every player's game has time to receive it before it starts.

```json
{"format": "dshow/2", "name": "...", "credit": "...", "times": [0, 3, 7.5], "ease": [0, 1],
 "drones": [{"name": "0", "pos": [x0, y0, z0, x1, y1, z1, x2, y2, z2], "color": [0, 16711680, 16711680]}]}
```

## Generate shows

`generator/dronegen.py` builds `dshow/2` shows from pictures and text. It turns an image into evenly spaced drones that follow the image's brightness and colors, matches drones to their next spots so flight paths stay short and don't cross, and writes the keys. It needs Python with numpy and Pillow.

`generator/yanbian_2024.py` recreates the [7,598-drone world record show](https://www.guinnessworldrecords.com/news/commercial/2024/9/7598-drones-set-new-world-record-with-stunning-aerial-display) over Yanji, China (3 September 2024, DAMODA). Its flight files were never published, so the formations are traced from frames of the Guinness World Records video, in the video's order, with all 7,598 drones and the record tiger held for 37 seconds. Takeoff from 12-drone boxes, transitions, sparkles, the banner text and landing are generated. Every formation is a 3D shape, not a flat picture: the sources only show the audience's view, so depth comes from each outline. Drones sit on the front and back of a rounded body as thick as the shape is wide (the tiger's torso, legs and tail; the dancer's skirt; the dragons' bodies), the dragons also coil forward and back, the opening fan curves like a flower, the Yanji panels stand on a 3D ring, and text is extruded. The tiger comes from Guinness World Records' full-resolution photo when it's at `shows/source/yanbian/photo/tiger-photo.jpg`: every drone light that can be told apart in it (about 4,800) keeps its photographed position, and the rest fill the spots where lights overlap. The frames and photo aren't in this repository; the script's docstring says which ones it expects.

```
python generator/yanbian_2024.py shows/source/yanbian/frames shows/converted/yanbian_2024.dshow --preview shows/source/yanbian/preview
```

### Shows from 3D models

`generator/mesh_points.py` runs in Blender and spreads drones evenly over a 3D model's surface, the way show designers make formations, so a formation is 3D from every side. Each drone keeps its spot on the surface through the model's animation (a skeleton's run cycle, for example), and takes its color from the model's texture.

```
blender -b --factory-startup --python generator/mesh_points.py -- Fox.glb work/fox_1500.npz --count 1500 --action Run
blender -b --factory-startup --python generator/mesh_points.py -- dragon_vrip_res2.ply work/dragon_1500.npz --count 1500
python generator/model_show.py work shows/converted/model_test.dshow
```

`generator/model_show.py` is a 110-second test show: takeoff, the [Stanford Dragon](https://graphics.stanford.edu/data/3Dscanrep/) turning a full circle under a traveling light wave, then the animated [Fox](https://github.com/KhronosGroup/glTF-Sample-Assets/tree/main/Models/Fox) from Khronos' glTF samples running, and landing.

## Build and test

Needs JDK 25.

```
cd mod
gradlew build                 # jar in build/libs
gradlew runClient             # dev client with the mod
gradlew runClientGameTest     # opens a real client, plays every show in ../shows/converted at night, saves screenshots
                              # (set DRONESHOW_TEST_ONLY=model_test,... to photograph only some shows)
```

Test screenshots land in `mod/build/run/clientGameTest/screenshots`.

## Credits

Built with Fabric and Fabric API. Sample choreography by UgCS / DroneShowSoftware and baseMotion. Code, drone model and textures were written with Claude (AI).
