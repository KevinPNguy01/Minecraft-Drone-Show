# Development

- `mod/` is the Fabric mod.
- `converter/blend_to_dshow.py` converts Blender, FBX, glTF, Alembic, and USD files with Blender. The mod runs it for `/droneshow convert`, but you can also run it yourself.
- `generator/` makes shows with Python.

## Building

Needs JDK 25.

```
cd mod
gradlew build                 # jar in build/libs
gradlew runClient             # starts the game with the mod
gradlew runClientGameTest     # tests everything in a real game, and takes screenshots of the shows in ../shows/converted
```

Environment variables for `runClientGameTest`:

- `DRONESHOW_TEST_ONLY=formats` only tests the file formats, `DRONESHOW_TEST_ONLY=buzz` adds the buzzing and the playback controls, `DRONESHOW_TEST_ONLY=transparency` the halos in front of and behind water and glass, `DRONESHOW_TEST_ONLY=playback` the playback buttons, music and game menu, `DRONESHOW_TEST_ONLY=demo_whale,...` only takes screenshots of some shows.
- `DRONESHOW_TEST_CONVERT=1` also tests `/droneshow convert` (needs Blender).
- `DRONESHOW_TEST_SERVER=1` also tests a dedicated server (setting it means that you accept the [Minecraft EULA](https://aka.ms/MinecraftEULA)).

## Converting with Blender yourself

```
blender -b --factory-startup --disable-autoexec show.blend --python converter/blend_to_dshow.py -- show.dshow
blender -b --factory-startup --python converter/blend_to_dshow.py -- show.abc show.dshow
```

## Drone sounds

`generator/drone_sounds.py` makes the two buzzing sounds (one drone, and a swarm) from scratch. It needs numpy and ffmpeg.

```
python generator/drone_sounds.py mod/src/main/resources/assets/droneshow/sounds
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
