# Minecraft Drone Show

A Fabric mod for Minecraft Java **26.3** that imports real drone light shows and plays them in your world. Every drone is a small blocky quadcopter with an LED that changes color and glows at night, flying the show's real choreography.

- `converter/blend_to_dshow.py` turns a Blender drone show (`.blend`) into a `.dshow` file.
- `mod/` is the Fabric mod that plays `.dshow` files.

## Install

1. Install [Fabric Loader](https://fabricmc.net/use/installer/) for Minecraft 26.3, and put [Fabric API](https://modrinth.com/mod/fabric-api) (`0.162.0+26.3` or newer) in your `mods` folder.
2. Put `droneshow-0.1.0.jar` (from `mod/build/libs/`) in the same `mods` folder.
3. Start the game once. It creates a `droneshows` folder next to `mods`. Put `.dshow` files in it.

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

## Build and test

Needs JDK 25.

```
cd mod
gradlew build                 # jar in build/libs
gradlew runClient             # dev client with the mod
gradlew runClientGameTest     # opens a real client, plays every show in ../shows/converted at night, saves screenshots
```

Test screenshots land in `mod/build/run/clientGameTest/screenshots`.

## Credits

Built with Fabric and Fabric API. Sample choreography by UgCS / DroneShowSoftware and baseMotion. Code, drone model and textures were written with Claude (AI).
