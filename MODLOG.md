# MODLOG: Minecraft Drone Show

Goal: a Minecraft mod that imports real (free) drone light shows and plays them with blocky drone entities whose LEDs change color.

## Versions
- Minecraft Java 26.3 (unobfuscated; Mojang names), Fabric Loader 0.19.5, Fabric API 0.162.0+26.3, Loom 1.18.4, Gradle 9.7.1, JDK 25 (Microsoft build).
- Blender 5.2.2 LTS (installed at `C:\Program Files\Blender Foundation\Blender 5.2`) opens the Blender 2.79 sample files fine.
- Decompiled MC sources (for reading only, outside the repo): `~/mc-26.3-src` (unzipped from Loom's `genSources` output).

## Route
Fabric loader API (entity type, renderer, model layers, commands, server tick event). No mixins needed.

## Show sources
- UgCS / DroneShowSoftware `Animation_samples` (github.com/ugcs/ddc), CC BY-NC-ND 4.0. Downloaded to `shows/source/ugcs` (gitignored):
  `Animation_for_20_drones.blend`, `Animation_for_50_drones.blend`, `Christmas_animation_Base_Motion.blend`.
  Also available there: 20-drone new / short 3 min, 35 drones (52 MB), Running Man.
- Clever Show examples (github.com/CopterExpress/clever-show, GPL-3.0): `basic`, `figures` (.blend + .csv, single-drone demos) in `shows/source/clever-show`. Not converted yet.
- Skybrush example shows need a free account at skybrush.io (not done).

## What the .blend files contain
- 20 drones: `Sphere_N` meshes parented to `MAIN`, LINEAR keyframes on location; ONE shared material whose `diffuse_color` is keyframed (all drones same color). 25 fps, frames 1-2600.
- 50 drones: 49 meshes named `0`..`48`, BEZIER keyframes, one material per drone with keyframed `diffuse_color`. Extra empties + a FONT object. 24 fps, 1-6000.
- Christmas: 49 drone meshes + guide meshes (Circle, Plane, Sphere) + 100 empties; drones use Copy Location constraints with animated influence. 24 fps, 0-8000. Evaluate with `frame_set` (matrix_world), not raw F-curves.
- Blender 5 actions are layered: F-curves live in `action.layers[].strips[].channelbags[].fcurves`.

## Converter (`converter/blend_to_dshow.py`)
Samples matrix_world per drone at 20/s (subframes), colors by evaluating the material's `diffuse_color` F-curves. Blender Z-up -> MC Y-up: (x, y, z) -> (x, z, -y). Ground = lowest point. Output gz JSON (`dshow/1`).
Results: 20 drones 104 s (0.19 MB), 49 drones 250 s (1.4 MB), Christmas 49 drones 333 s (2.5 MB). Max speeds 3.5-5.4 m/s, min separation 0.84-1.9 m: realistic.

## Mod design (v2: client-side drones, no entities)
- v1 used one entity per drone moved by the server every tick. Entities only reach clients inside view distance (gotcha 3), so v2 draws drones on the client.
- Server `ShowPlayer` only keeps time and an audience (every player in the show's dimension). It sends `ShowData` (the whole .dshow file, once per player per hash; Fabric `registerLarge` splits it), `ShowState` (id, hash, origin, facing, scale, seconds, paused) on start/seek/pause/resume and every 5 s, and `ShowStop`.
- Client `ClientShows` parses data off-thread, advances each show 1/20 s per client tick, interpolates by `worldPartialTicks` when drawing.
- `ShowTransform` (common code) places a show: footprint centered on the origin, rotated to face the audience (show +X -> audience's right, show +Z -> toward them). Server and client share it.
- `DroneShowRenderer` hooks Fabric `LevelRenderEvents.COLLECT_SUBMITS`, draws relative to `levelState().cameraRenderState.pos` (as vanilla `submitEntities` does): drone model + tinted LED within 64 blocks, glow quads for every lit drone.
- Glow uses a custom pipeline `droneshow:pipeline/drone_glow`: vanilla `core/position_tex_color` shader (no fog), `BlendFunction.LIGHTNING` (additive), depth test without depth write. Entity render types apply render-distance fog and would fade far drones out.
- `/droneshow play` origin = player pos + facing * distance, y = MOTION_BLOCKING_NO_LEAVES heightmap. Default distance = max(30, 1.3 * height) + depth/2.
- Model: `DroneModel` (body, cap, 2 diagonal arms, 4 motors, 4 spinning zero-height propellers; 32x32 texture from `tools/make_textures.py`), separate LED layer tinted + full-bright, camera-facing glow quads with `RenderTypes.eyes` (translucent, no lightmap), halo size grows with distance (0.045 blocks per block, 1.4-9).

## 26.3 API facts used
- `EntityType.Builder.of(...).build(ResourceKey)`; `Identifier` (not ResourceLocation); `ValueInput/ValueOutput` save data; `hurtServer` abstract.
- Rendering: `EntityRenderer.submit(state, poseStack, SubmitNodeCollector, CameraRenderState)`, `extractRenderState`, `submitModel`, `submitModelPart(..., tintedColor)`, `submitCustomGeometry`; `LightCoordsUtil.FULL_BRIGHT`; `camera.orientation`.
- Fabric: `EntityRendererRegistry.register`, `ModelLayerRegistry.registerModelLayer`, `CommandRegistrationCallback`, `ServerTickEvents.END_SERVER_TICK`.
- Permission check: `Commands.hasPermission(Commands.LEVEL_GAMEMASTERS)`.

## Verification
`gradlew runClientGameTest` (Fabric client gametest API; virtual input, does not take the user's mouse): creates a world, close-ups day/night, then plays all 3 shows at night with `/droneshow seek`, logs server vs client drone counts, saves screenshots. Passing (v2): at the test client's render distance of 5 chunks, star, "FROM" and reindeer visible, including the reindeer placed 160 blocks away. Client show time matches the server's (seek 46 + 12 ticks -> 46.5-46.6 s).
- PoseStack in 26.3 uses `rotate(Quaternionf)`, not `mulPose`.

## Gotchas
1. A command `.requires()` predicate is also evaluated against a placeholder source with a NULL server (`ClientboundCommandsPacket` restriction check). Calling `source.getServer().x()` there throws and the player can't join the world ("Couldn't place player in world").
2. Commands run via the gametest server context use the console source: position at spawn, rotation (0, 0) -> facing south. Use `execute as @p at @p run ...` to act as the player.
3. Entities only reach a client if their chunk is within the player's view distance (`ChunkMap.TrackedEntity.updatePlayer` + `isChunkTracked`), regardless of `clientTrackingRange`. The test client starts at render distance 5 -> distant drones vanished. Fixed in v2 by drawing drones client-side; the camera far plane is max(4x render distance, cloud range), so it isn't a limit.
4. Changing `options.renderDistance()` in code needs `options.broadcastOptions()` before the server sees it. Raising it before `waitForChunksRender` makes that wait time out; raise it after the first load.
5. A Python helper named `inspect.py` in the cwd shadows the stdlib `inspect` module (matplotlib import fails).

## Big shows (v3: dshow/2, generator, 7,598-drone record recreation)
- `dshow/2`: shared key `times` + per-segment `ease` (0 linear, 1 smoothstep), positions and colors blended. 49 keys hold a 7.3-minute 7,598-drone show in 1.4 MB (9.3 MB JSON). `dshow/1` loads into the same model (times = i/rate, colors snap).
- Renderer: segment/fraction looked up once per show per frame; all halos of a show go in one `submitCustomGeometry` call (camera right/up vectors from `camera.orientation`), buffers reused per show. Halo size is capped at 1.0x the show's typical drone spacing (median nearest lit neighbor over 8 moments, computed at load) so dense pictures stay crisp; sparse shows keep the old 12-block cap.
- `generator/dronegen.py` (numpy + Pillow): image -> weights (brightness above sky, polygon masks, color filters), blue-noise sampling with a cell-grid repulsion, min spacing enforced by widening thin strokes, colors from brightness-weighted local average with a saturation boost, `assign` = greedy over k nearest + vectorized pairwise swaps (squared distance, so straight simultaneous paths don't cross), `Timeline` with `fly_to`/`key`/`hold`.
- `generator/yanbian_2024.py`: the Guinness record show (Yanji, 3 Sept 2024, DAMODA). No flight data exists publicly; formations are traced from the official GWR video (Facebook embed, 184 s, 1280x720) captured as 2x2 tiles at 2x zoom in the browser pane. Order follows the video: rainbow streams, sparkles, fan with text, Great Wall + CHINA heart + 爱我中华, tiger (record image, held 37 s, all 7,598 drones), long-sleeve dancer, dragon, red dragon, 延吉 ringed by four panels, red banner 庆祝延边朝鲜族自治州成立72周年 written character by character with a blue firework, sparkles, landing into 12-drone takeoff boxes. The azalea isn't in the video's cut, so it's missing.
- Frames live in `shows/source/yanbian/frames` (gitignored). Formations are about 300 x 190 blocks, 40-230 blocks up, drones about 1 block apart. Generation takes ~7 min (mostly assignment).

## Gotchas (big shows)
6. 7,598 drones on thin traced strokes at real image scale end up 0.3 blocks apart (stacked). Enforce a minimum spacing and let strokes widen; that also sets how big the pictures must be.
7. Halos sized for sparse shows (up to 12 blocks) turn a dense image into a white sheet with additive blending; cap them by drone spacing.
8. The camera far plane is max(4 x render distance, cloud range x 16) = 2048 blocks with default clouds, so a 330-block-away show is fine at any render distance unless the player lowers cloud range below ~25 chunks.

- Tiger from the GWR photo (5280x3956, `shows/source/yanbian/photo/tiger-photo.jpg`, crop 1680,360-3720,2522): `detect_dots` (Gaussian blur 2, peaks 5 px apart, brightness > 0.3) finds 4,810 individual drone lights at their photographed positions; `sample_points(fixed=...)` places the other 2,788 in the overlapping clumps. Colors come from a 7 px halo average because the dot centers are overexposed white. Tiger is 225 blocks tall.

- 3D formations (user asked for 3D shapes, not flat pictures). Depth is built from outlines: `silhouette` (strokes closed, holes under 0.4% of the image filled so the space inside a dragon's loop stays open), `body_depth` (distance to the outline d, local radius R spread inward from the ridge with decay 0.45, half-thickness sqrt(d(2R-d)) = circular cross-section), `two_sided` (front or back surface). Per scene in `SHAPES`: body factor, dragon coil wave, landscape tilt (wall), bowl (fan). Tiger: cliff (warm white lights) and tiger are separate bodies, depth 1.2 and 1.3. Yanji: skyline panel 55 blocks back, tree 55 forward, ring tipped into depth. Text extruded +-1.5.
- `view_distance` in dshow/2 (260 for Yanbian) overrides the automatic play distance, which came to ~410 blocks once the show had depth.
- Verified in game: the client gametest also shoots the wall, tiger, dancer, both dragons and Yanji from 45 degrees and from the side.

- Fixes after comparing in-game shots with the reference frames: 70% of each body's drones (the brightest, i.e. the picture's lines) sit on the front surface and 30% on the back, so lines don't double up in perspective; less depth (tiger 1.1, dragons 0.75-0.8, dancer 0.7). Great Wall: no landscape tilt (seen from below, a scene leaning back goes edge-on); its top band (heart, ring, stars, sparkles) is redrawn from the frame's layout and CHINA / 爱我中华 are dot-matrix text (`grid_text`: one drone per pixel of the text rendered at drone spacing). Yanji: tree panel lower and only 30 forward, skyline higher and 30 back, so neither covers 延吉 from the ground. Halos capped at 1.0x drone spacing (was 1.6x), which merged dense text into blocks.

## Gotchas (3D)
9. `ImageDraw.floodfill` silently does nothing on an image made by `Image.fromarray` from a numpy array; `.copy()` it first.
10. Iterative erosion with edge-padded blur never removes a shape that touches the image border (infinite loop); pad with "outside".
11. Text under ~40 drones tall can't be sampled like a picture: blue-noise points at 1-block spacing fill the gaps between strokes. Use dot-matrix text.
12. A formation tilted with its top away from the audience is foreshortened from the ground; tilt toward the audience or not at all.

## Formats (v4)
- `ShowImporter` takes a zip and finds what's in it: a .skyc or zipped CSVs already are one; `ShowLibrary.pack` zips everything else (a .vviz or .csv, a folder, any show with an options file). That zip is also what clients receive, so they need no options file. In single player the client takes the server's loaded show instead of reading it again.
- Every importer makes `Track`s; `TrackSampler` samples them at shared times and drops keys a straight line reproduces.
- Sources: VVIZ from docs.verge.aero (Finale 3D's description contradicts it on `frames`, hence the `color_frames` option; no real VVIZ file was available to test). Skybrush CSV from Skybrush's own reader and real exports. NED columns from alireza787b/mavsdk_drone_show, whose `px, py, pz` are Skybrush's `x, -y, -z`. Vimdrones raw data from docs.vimdrones.com. clever-show from its add-on's docs (10 frames/s); its sample CSVs match its sample .blend files.
- `/droneshow play` loads in the background; `stop` cancels it.
- `FormatChecks` (in the client gametest; `DRONESHOW_TEST_ONLY=formats` runs only it) writes one show in every format and compares positions and colors, and checks the error messages.

## Blender, FBX and glTF (v5)
- `BlendFile` (blocks and DNA, old and 5.0 headers), `BlendCurve` (F-curves) and `BlendImporter` read .blend files without Blender; `Zstd` unpacks what Blender 3.0+ compresses. Blender 5.2 is the reference: random scenes (every interpolation, rotation mode, parents, constraints) compared object by object at fractional frames, and the UgCS and clever-show samples.
- Never silently wrong: an object with anything the reader doesn't compute gets a `problem`, counts as moving, and the show is refused if it's a drone. UgCS's Christmas show is one (drones follow the vertices of a rigged mesh).
- `BlenderConverter` (`/droneshow convert`) runs an installed Blender with the converter script that's in the jar.
- 3D files are read only on the server, and sent as .dshow: they can be huge, and hold more than the flight. The readers aren't reachable from the network.
- VVIZ: Drotek's, knowaveragejoe's and fxkontrol's exporters all write `frames` as a delta, with none on the first color; Verge's page says held. Hence the detection.
- A real MAVSDK show saved as both Skybrush CSV and MAVSDK CSV (alireza787b/mavsdk_drone_show, noncommercial license, not in this repository) loads the same from both.

## Gotchas (formats)
13. Blender's FBX exporter saves every object's action as a take of every object, and the importer gives all objects the first take; glTF imports only start the first animation. `use_own_animations` sorts both out.
14. Skybrush .blend files keep drone colors in `object.color` (through an Object Info node), not in the material.

15. `Process.onExit()` overflows the stack of Java's process reaper thread inside Minecraft, and then never completes. Use `waitFor`.
16. Blender ignores a muted channel group in layered actions (4.4+), though older versions honor it.
17. Pointers in a .blend are only unique within the data-block they belong to, not in the whole file.
18. Capping a tick's time at 50 ms loses time with every uneven tick (33 ms + 67 ms counts as 83 ms), so a show falls behind its music and players get pulled back. Only long gaps are cut short.

## Next ideas
- A real VVIZ file to test with.
- An in-game file picker or drag and drop.

## Buzzing and playback controls
- `DroneBuzz`: two looping sounds for all drones (one drone, a swarm), mixed and panned every other tick from what each drone would sound like. Attenuation is off; distance is worked out from every drone. Measured volumes: 0.70 a block from a drone, 0.1-0.17 for an audience 150 blocks away, silent for Yanbian's (260 blocks). Silent when paused, or still and within 2 blocks of the show's lowest point.
- The sounds are made by `generator/drone_sounds.py`; every frequency fits the loop a whole number of times, and Minecraft cuts the .ogg to the exact sample, so there's no seam.
- The buzzing volume is kept by the player's game (`config/droneshow-buzz.json`). `/droneshow buzz` is a server command that sends it there, because a client command with the same root would hide the server's `/droneshow`.
- Playback controls (bar and buttons) are off until a player runs `/droneshow controls`; who has them on is in the server's `config/droneshow-controls.json` ("singleplayer" for the owner of a world, whose UUID changes in the dev client).

## Landings and halos
- `Timeline.spread_landings` (dronegen.py) gives every dark landing a spot of its own, 2 blocks apart, after the whole show is computed. It only moves drones while they're dark.
- Halos are 1.1x what they were, all limits included (1.54 blocks, 0.0495 per block, 1.1x the spacing, 13.2 blocks): tried in the dev client at 1.3 and 1.1.

## Halos and water
- Minecraft draws blended custom geometry before water, stained glass and such, so those dimmed the halos in front of them (peak 81 instead of 255 over a lake at night). Halos are now submitted to Fabric's `AFTER_TERRAIN` phase. Those blocks write depth, so halos behind them would vanish there: drones under water, or seen through such a block within 8 blocks of the camera (`SeeThrough`), stay in the earlier phase. Up to 0.6 ms a frame with 7,598 drones.
- With the Improved Transparency video setting the game crashed as soon as a drone lit up: every blended render type needs OIT pipelines there, and so a shader that includes `oit.glsl` (`shaders/core/drone_glow`).
- Not fixed: without Improved Transparency, clouds behind halos still dim them, because clouds are drawn after `AFTER_TERRAIN`.

## Propellers
- Propellers used to turn all the time. Now they follow the buzzing's rule for when motors run (`Motors`): still on the ground and in a paused show, from half a second before takeoff, with 0.6 s to speed up or slow down. They turn with the show's time. Drones first seen, or seen again after a skip, are at their speed right away.

## Fading drones
- Bodies used to vanish at 64 blocks, about 20 pixels wide at 4K. They now fade from 44 to 72 blocks with Minecraft's dissolve (`entityCutoutDissolve`, mask `fade.png`): no blending, so no trouble with water or Improved Transparency. Out to 96 blocks halved the frame rate.
- Bodies outside the view aren't drawn anymore (28 to 83 fps in the middle of 3,972 drones, 1080p).

## Demo shows
- `generator/demos.py` makes the three shows in the release (`shows/demos`) from math alone: shapes (100 drones, 33 s), galaxy (500, 41 s), whale (1,360, 51 s).

## Release 1.0.0
- `release/` holds what to upload: the jar, the example show, the PlanetMinecraft and YouTube texts (tracked), screenshots (not tracked).
- Servers send every show in `ShowCodec`'s format; players' games read nothing else from a server. An adversarial review found that the importers could be made to hang or eat memory, so they only run where the files are.
- The jar was tested in a production game (Loom's `ClientProductionRunTask` with the gametest jar): `docs/DEVELOPMENT.md` has the usual test commands.
- Tested on a dedicated server (in the same process as the client, as Fabric's client gametests do it).
- Not tested: real VVIZ files, FBX and glTF from programs other than Blender, shader packs, macOS and Linux, Blender files saved by versions other than 2.79, 2.82 and 5.2.
