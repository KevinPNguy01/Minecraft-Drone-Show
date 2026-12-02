This mod lets you import real drone light shows into Minecraft, and watch them in your world.

**Version:** Fabric 26.3 (requires Fabric API)

## Key Features

- Play real drone show files, no converting needed.
- Supports Skybrush, VVIZ, CSV, Blender, FBX, and glTF files.
- Thousands of drones at once, visible from any distance.
- Music discs that play in sync with the show.
- Drones buzz when they are close to you.
- Optional playback controls: a progress bar, and buttons in the chat to pause, skip, and restart.
- Works in multiplayer.

## Limitations

- Fireworks in show files are not supported.
- Some file formats are private and can't be read, such as Drone Show Software's PATH files. Export the show as VVIZ or CSV instead.
- Blender files that use physics, rigs, or drivers, as well as Alembic and USD files, need Blender to be installed.

## Playing a Show

Upon starting the game, a "droneshows" folder will be created within your Minecraft directory. Place the show files you want to use within this folder. Three short demo shows, "demo_shapes.dshow", "demo_galaxy.dshow", and "demo_whale.dshow", are available as a separate download, "DroneShow-demos.zip".

Once you load up your world, run the command `/droneshow play <show>` to play a show. The command will automatically list the shows within your folder.

The show will appear in front of you. They look best at night!

## Getting Shows

You can make your own shows for free with Skybrush Studio for Blender, and export them as .skyc files. Or simply animate some objects in Blender and place the .blend file in your folder.

## Commands

- `/droneshow list` - Lists the shows in your folder.
- `/droneshow play <show> [<distance>] [<scale>]` - Plays a show. If a distance is specified, plays it that many blocks away. If a scale is specified, scales the show by the given number.
- `/droneshow pause`, `/droneshow resume`, `/droneshow restart`, `/droneshow stop` - Controls the show.
- `/droneshow seek <seconds>` - Jumps to a point in the show.
- `/droneshow skip <seconds>` - Skips forward. Use a negative number to go back.
- `/droneshow controls` - Turns the playback controls on or off. They are off by default, and only you see them.
- `/droneshow buzz [<volume>]` - Turns the drone buzzing on or off. If a volume is specified (0 to 100), sets how loud it is.
- `/droneshow reload` - Use this after changing a show file.
- `/droneshow convert <file>` - Converts a file using Blender. The mod will tell you if this is needed.

## Show Options

To change something about a show, place a text file named `<show>.options.json` next to it. For example:

```
{"name": "My Show", "music": "otherside", "scale": 1.5, "rotate": 90}
```

## Multiplayer

The mod has to be installed on the server, and by every player who wants to see the show. On a server, you need to be an operator to use the commands, except for the buzz command.
