<p align="center"><img src="release/logo.png" alt="Logo" width="200"></p>
<h1 align="center">
	Drone Show
</h1>

This mod lets you import real drone light shows into Minecraft, and watch them in your world.

**Version:** Fabric 26.3

![Drone Show thumbnail](release/images/thumbnail.jpg)

## Key Features

- Play real drone show files, no converting needed.
- Supports Skybrush, VVIZ, CSV, Blender, FBX, and glTF files.
- Thousands of drones at once, visible from any distance.
- Music discs that play in sync with the show.
- Drones buzz when they are close to you.
- Optional playback controls: a progress bar, and buttons in the chat to pause, skip, and restart.
- Works in multiplayer. Everyone sees the same show at the same time.

## Installation

1. Install [Fabric Loader](https://fabricmc.net/use/installer/) for Minecraft 26.3.
2. Download [Fabric API](https://modrinth.com/mod/fabric-api) and put it in your "mods" folder.
3. Download this mod and put it in your "mods" folder.

For multiplayer, the mod has to be installed on the server, and by every player who wants to see the show.

## How to Use

1. Upon starting the game, a "droneshows" folder will be created within your Minecraft directory. Place your show files in this folder.
2. Once you load up your world, run the command "/droneshow play <show>". The command will automatically list the shows in your folder.

The show will appear in front of you, facing you. They look best at night!

## Commands

| Command | |
|---|---|
| `/droneshow list` | Lists the shows in your folder. |
| `/droneshow play <show>` | Plays a show. |
| `/droneshow play <show> <distance> <scale>` | Plays a show the given number of blocks away, at the given size. A scale of 0.5 is half the size. |
| `/droneshow pause` / `resume` / `restart` / `stop` | Controls the show. |
| `/droneshow seek <seconds>` | Jumps to a point in the show. |
| `/droneshow skip <seconds>` | Skips forward. Use a negative number to go back. |
| `/droneshow controls` | Turns the playback controls on or off. They are off by default, and only you see them. |
| `/droneshow buzz` | Turns the drone buzzing on or off. |
| `/droneshow buzz <volume>` | Sets how loud the buzzing is, from 0 to 100. |
| `/droneshow reload` | Use this after you change a show file. |
| `/droneshow convert <file>` | Converts a file using Blender. Only needed for some files, see below. |

These work without cheats in singleplayer. On a server you need to be an operator, except for `buzz`, which anyone can use and only changes what you hear.

## Supported Files

| File | Where it comes from |
|---|---|
| `.skyc` | Skybrush |
| `.vviz` | Verge Aero, Finale 3D, and others |
| `.csv` | One file with every drone, or a `.zip`/folder with one file per drone (Skybrush, MAVSDK, clever-show, or your own) |
| `.txt` | A `.zip`/folder with one file per drone (Vimdrones) |
| `.blend` | Blender |
| `.fbx`, `.glb`, `.gltf` | Exported from Cinema 4D, 3ds Max, Maya, Houdini, Unreal, and others |
| `.dshow` | This mod's own format |

You can also change the name, size, direction, or music of a show by placing a text file next to it. Everything about file formats and options is explained [here](docs/FORMATS.md).

## Where to Get Shows

- Make your own for free with [Skybrush Studio for Blender](https://skybrush.io/modules/studio/), and export it as `.skyc`.
- Animate objects in Blender, and place the `.blend` file in your folder.
- [UgCS has sample shows](https://github.com/ugcs/ddc/tree/master/Animation_samples) you can download for personal use (CC BY-NC-ND 4.0, by UgCS / DroneShowSoftware and baseMotion).

## Limitations

- Fireworks in show files are not supported.
- Music inside of show files is not supported. Use a music disc instead.
- Some file formats are private, and can't be read: Drone Show Software (PATH), Depence, DAC, EVSKY, and Drotek. Export the show as VVIZ or CSV instead.
- Blender files that use physics, rigs, drivers, or paths need Blender to be installed. The mod will tell you when this is the case. Run "/droneshow convert <file>" and it will do the rest.
- Alembic (`.abc`) and USD files also need Blender to be installed.
- Not tested with shader packs or other rendering mods.

## License

The code is available under the [MIT License](LICENSE). Shows belong to whoever made them, so check their license before sharing them or using them in videos.

This mod is not affiliated with Mojang, or any of the software mentioned here.

For building the mod, or generating your own shows with Python, see [Development](docs/DEVELOPMENT.md).
