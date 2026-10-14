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

## Next ideas
- Import Skybrush `.skyc` directly and Skybrush/Blender CSV exports.
- Music sync (play a sound file with the show).
