package com.droneshow.test;

import com.droneshow.DroneShowMod;
import com.droneshow.client.render.DroneShowRenderer;
import com.droneshow.client.show.ClientShows;
import com.droneshow.client.show.DroneBuzz;
import com.droneshow.command.Controls;
import com.droneshow.show.DroneShow;
import com.droneshow.show.ShowPlayer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerConnection;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;

/**
 * Plays each converted show in a real client at night and screenshots it, plus close-ups of a drone.
 * The test client keeps its short 5-chunk render distance on purpose: drones are drawn by the client from the show
 * data, so they must be visible far beyond it.
 * Run with ./gradlew runClientGameTest; screenshots land in build/run/clientGameTest/screenshots.
 */
public class DroneShowClientGameTest implements FabricClientGameTest {
	/** Rainbow streams, sparkles, fan, Great Wall, tiger, dancer, dragon, red dragon, Yanji, banner. */
	private static final int[] YANBIAN_MOMENTS = {19, 37, 75, 115, 165, 212, 252, 290, 330, 375};
	/** Moments also photographed from 45 degrees and from the side: wall, tiger, dancer, both dragons, Yanji. */
	private static final int[] YANBIAN_3D_MOMENTS = {115, 165, 212, 252, 290, 330};
	/** 3D model test: the layer after takeoff, the dragon turning (front, a quarter turn, half, three quarters), the fox running. */
	private static final int[] MODEL_TEST_MOMENTS = {16, 30, 36, 40, 45, 52, 68, 70};
	private static final int[] MODEL_TEST_3D_MOMENTS = {30, 68};
	/** Shows to screenshot, from the DRONESHOW_TEST_ONLY environment variable (comma-separated); empty means all. */
	private static final java.util.Set<String> ONLY = java.util.Arrays.stream(
		java.util.Objects.requireNonNullElse(System.getenv("DRONESHOW_TEST_ONLY"), "").split(","))
		.filter(s -> !s.isBlank()).collect(java.util.stream.Collectors.toSet());
	/** Show id, distance (-1 = automatic), camera pitch (negative looks up), and the moments (seconds) to photograph. */
	private static final Object[][] SHOTS = {
		{"demo_shapes", -1, -25, new int[]{10, 20}},
		{"demo_galaxy", -1, -25, new int[]{16, 26}},
		{"demo_whale", -1, -25, new int[]{16, 30}},
		{"model_test", -1, -25, MODEL_TEST_MOMENTS},
		{"skybrush_demo", -1, -25, new int[]{25, 60, 100, 140}},
		{"ugcs_20_drones", -1, -25, new int[]{46, 58, 84}},
		{"ugcs_50_drones", -1, -25, new int[]{78, 109, 141}},
		{"christmas", -1, -25, new int[]{62, 188}},
		// About 10 chunks away: twice the test client's render distance.
		{"christmas", 160, -12, new int[]{188}},
		// 7,598 drones, at the show's own viewing distance (260 blocks).
		{"yanbian_2024", -1, -27, YANBIAN_MOMENTS},
	};

	private static void checkSame(DroneShow sent, DroneShow got) {
		double[] a = new double[3], b = new double[3];
		for (int d = 0; d < sent.droneCount(); d += 7) {
			double t = sent.durationSeconds() * 0.4;
			sent.position(d, t, a);
			got.position(d, t, b);
			if (sent == got || got.droneCount() != sent.droneCount() || Math.abs(a[0] - b[0]) + Math.abs(a[1] - b[1]) + Math.abs(a[2] - b[2]) > 0.01
				|| sent.color(d, t) != got.color(d, t)) {
				throw new AssertionError("a player got a different show");
			}
		}
	}

	/** Shows arrive over the network, players without permission can't run them, and leaving and coming back works. */
	private static void onDedicatedServer(ClientGameTestContext context) {
		try (TestDedicatedServerContext server = context.worldBuilder().createServer()) {
			for (String show : new String[] {"ugcs_50_drones", "yanbian_2024"}) {
				try (TestDedicatedServerConnection connection = server.connect()) {
					connection.waitForChunksDownload();
					if (show.equals("ugcs_50_drones")) {
						context.runOnClient(mc -> mc.player.connection.sendCommand("droneshow play " + show));
						context.waitTicks(40);
						if (!ShowPlayer.active().isEmpty() || DroneShowMod.LIBRARY.loaded(show) != null) {
							throw new AssertionError("a player without permission started a show");
						}
						context.runOnClient(mc -> mc.player.connection.sendCommand("droneshow controls"));
						context.runOnClient(mc -> mc.player.connection.sendCommand("droneshow buzz 40"));
						context.waitTicks(20);
						int volume = context.computeOnClient(mc -> DroneBuzz.volume());
						boolean controls = server.computeOnServer(s -> Controls.on(s.getPlayerList().getPlayers().getFirst()));
						DroneShowMod.LOGGER.info("[test] without permission: buzzing {}, controls {}", volume, controls);
						if (volume != 40 || controls) {
							throw new AssertionError("without permission, the buzzing can be set but the controls can't");
						}
						context.runOnClient(mc -> mc.player.connection.sendCommand("droneshow buzz 100"));
					}
					server.runCommand("execute as @p at @p run droneshow play " + show);
					context.waitFor(mc -> ClientShows.active().size() == 1 && ClientShows.active().iterator().next().show() != null, 1200);
					DroneShow here = DroneShowMod.LIBRARY.loaded(show).show();
					DroneShow there = context.computeOnClient(mc -> ClientShows.active().iterator().next().show());
					checkSame(here, there);
					context.waitTicks(60);
					double time = context.computeOnClient(mc -> ClientShows.active().iterator().next().seconds(0));
					DroneShowMod.LOGGER.info("[test] dedicated server: {} drones arrived as {} bytes, at {} s (server {} s)", there.droneCount(),
						DroneShowMod.LIBRARY.loaded(show).bytes().length, time, ShowPlayer.active().getFirst().seconds());
					if (Math.abs(time - ShowPlayer.active().getFirst().seconds()) > 0.5) {
						throw new AssertionError("a player on a server isn't in step with it");
					}
				}
				context.waitTicks(20);
				if (context.computeOnClient(mc -> !ClientShows.active().isEmpty())) {
					throw new AssertionError("a show is still there after leaving the server");
				}
				server.runCommand("droneshow stop");
			}
		}
	}

	private static void command(ClientGameTestContext context, String command) {
		context.runOnClient(mc -> mc.player.connection.sendCommand(command));
		context.waitTicks(6);
	}

	/** The playback controls are off until a player turns them on, and that's remembered. */
	private static void controls(ClientGameTestContext context, TestServerContext server) {
		checkControls(context, server, false, "at first");
		context.takeScreenshot("controls-off");
		command(context, "droneshow controls");
		checkControls(context, server, true, "turned on");
		context.takeScreenshot("controls-on");
		Path file = net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("droneshow-controls.json");
		try {
			if (!Files.readString(file).contains("\"singleplayer\"")) {
				throw new AssertionError("the playback controls aren't saved");
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		command(context, "droneshow stop");
		command(context, "droneshow play ugcs_20_drones 6");
		waitForShowData(context);
		checkControls(context, server, true, "in the next show");
		context.takeScreenshot("controls-next-show");
		command(context, "droneshow controls");
		checkControls(context, server, false, "turned off");
	}

	private static void checkControls(ClientGameTestContext context, TestServerContext server, boolean on, String when) {
		context.waitTicks(12);
		boolean bar = server.computeOnServer(s -> ShowPlayer.active().getFirst().barShownTo(s.getPlayerList().getPlayers().getFirst()));
		boolean set = server.computeOnServer(s -> Controls.on(s.getPlayerList().getPlayers().getFirst()));
		if (bar != on || set != on) {
			throw new AssertionError("playback controls " + when + ": bar " + bar + ", setting " + set);
		}
	}

	/** Moves the player so far from the first drone, waits, and says what's heard there. */
	private static double[] hear(ClientGameTestContext context, TestServerContext server, String what, double away) {
		if (away >= 0) {
			lookAtADrone(context, server, away, 0.5);
		}
		context.waitTicks(40);
		double[] heard = context.computeOnClient(mc -> DroneBuzz.state());
		DroneShowMod.LOGGER.info("[test] buzzing, {}: volume {}, swarm {}, pitch {}, {} sound(s)", what,
			String.format("%.3f", heard[0]), String.format("%.2f", heard[1]), String.format("%.3f", heard[2]), (int) heard[3]);
		return heard;
	}

	private static void check(boolean right, String what) {
		if (!right) {
			throw new AssertionError(what);
		}
	}

	/** What drones sound like on the ground, up close, far away, in a pause, and with the volume turned down. */
	private static void buzzing(ClientGameTestContext context, TestServerContext server) {
		command(context, "droneshow buzz 100");
		server.runCommand("gamemode spectator @a");
		server.runCommand("droneshow stop");
		server.runCommand("tp @a 0 ~ 0 180 0");
		server.runCommand("execute as @p at @p run droneshow play ugcs_20_drones 6");
		waitForShowData(context);
		server.runCommand("droneshow seek 0");
		server.runCommand("droneshow pause");
		check(hear(context, server, "paused on the ground", 1)[3] == 0, "a show that's paused buzzes");
		server.runCommand("droneshow seek 46");
		check(hear(context, server, "paused in the air", 1)[3] == 0, "a show that's paused in the air buzzes");
		server.runCommand("droneshow resume");
		double[] close = hear(context, server, "20 drones, 1 block from one", 1);
		check(close[0] > 0.3 && close[3] > 0, "drones up close are too quiet");
		server.runCommand("droneshow seek 46");
		double[] near = hear(context, server, "20 drones, 20 blocks away", 14);
		server.runCommand("droneshow seek 46");
		double[] far = hear(context, server, "20 drones, 70 blocks away", 50);
		server.runCommand("droneshow seek 46");
		double[] gone = hear(context, server, "20 drones, 200 blocks away", 140);
		check(near[0] < close[0] && far[0] < near[0] && far[0] > 0.02 && gone[0] < 0.01 && gone[3] == 0, "it doesn't fade with distance");
		server.runCommand("droneshow seek 46");
		command(context, "droneshow buzz 50");
		double half = hear(context, server, "at 50%", 1)[0];
		check(Math.abs(half - close[0] / 2) < 0.1, "it isn't half as loud at 50%");
		command(context, "droneshow buzz");
		check(hear(context, server, "turned off", -1)[3] == 0, "it can't be turned off");
		context.takeScreenshot("buzz-messages");
		command(context, "droneshow buzz");
		server.runCommand("droneshow seek 46");
		check(Math.abs(hear(context, server, "turned back on", 1)[0] - half) < 0.1, "turning it back on doesn't bring back its volume");
		command(context, "droneshow buzz 100");
		// Reloading resources stops every sound.
		java.util.concurrent.CompletableFuture<Void> reload = context.computeOnClient(mc -> mc.reloadResourcePacks());
		context.waitFor(mc -> reload.isDone() && mc.gui.overlay() == null, 1200);
		server.runCommand("droneshow seek 46");
		check(hear(context, server, "after reloading resources", 1)[3] > 0, "it doesn't come back after reloading resources");
		server.runCommand("droneshow stop");
		server.runCommand("tp @a 0 -60 0 180 0");
		server.runCommand("execute as @p at @p run droneshow play ugcs_50_drones 6");
		context.waitFor(mc -> ShowPlayer.active().size() == 1, 1200);
		waitForShowData(context);
		server.runCommand("droneshow seek 10000");
		check(hear(context, server, "landed at the end", 1)[3] == 0, "drones that landed buzz");
		server.runCommand("droneshow stop");
		check(hear(context, server, "stopped", -1)[3] == 0, "a stopped show buzzes");
		// What the audience hears, from the show's own distance.
		for (String show : new String[] {"demo_whale", "yanbian_2024", "ugcs_50_drones"}) {
			if (DroneShowMod.LIBRARY.list().contains(show)) {
				server.runCommand("tp @a 0 -60 0 180 -25");
				server.runCommand("execute as @p at @p run droneshow play " + show);
				context.waitFor(mc -> ShowPlayer.active().size() == 1, 1200);
				waitForShowData(context);
				check(hear(context, server, show + " before takeoff", -1)[0] < 0.6, show + " is too loud");
				for (int t : new int[] {3, 8, 20, 40, 100, 135}) {
					server.runCommand("droneshow seek " + t);
					hear(context, server, show + " from the audience at " + t + " s", -1);
				}
				server.runCommand("droneshow stop");
				context.waitTicks(5);
			}
		}
		server.runCommand("gamemode creative @a");
	}

	@Override
	public void runTest(ClientGameTestContext context) {
		FormatChecks.run();
		if (ONLY.equals(java.util.Set.of("formats"))) {
			return;
		}
		copyShows();
		// A dedicated server needs Minecraft's EULA accepted, which is for whoever runs the test to decide.
		if (System.getenv("DRONESHOW_TEST_SERVER") != null) {
			onDedicatedServer(context);
		}
		context.getInput().resizeWindow(1280, 720);
		try (TestSingleplayerContext sp = context.worldBuilder().create()) {
			var server = sp.getServer();
			sp.getConnection().waitForChunksRender();
			int renderDistance = context.computeOnClient(mc -> mc.options.getEffectiveRenderDistance());
			DroneShowMod.LOGGER.info("[test] client render distance {} chunks", renderDistance);
			server.runCommand("gamemode creative @a");
			server.runCommand("weather clear");

			// The biggest show, through the same packets and decoder as on a server.
			ClientShows.sharing = false;
			server.runCommand("execute as @p at @p run droneshow play yanbian_2024");
			context.waitFor(mc -> ClientShows.active().size() == 1 && ClientShows.active().iterator().next().show() != null, 1200);
			DroneShow sent = DroneShowMod.LIBRARY.loaded("yanbian_2024").show();
			DroneShow got = context.computeOnClient(mc -> ClientShows.active().iterator().next().show());
			checkSame(sent, got);
			DroneShowMod.LOGGER.info("[test] network: {} drones arrived as {} bytes", got.droneCount(), DroneShowMod.LIBRARY.loaded("yanbian_2024").bytes().length);
			server.runCommand("droneshow stop");
			ClientShows.sharing = true;

			if (ONLY.isEmpty() || ONLY.contains("buzz")) {
				server.runCommand("time set midnight");
				server.runCommand("tp @a 0 ~ 0 180 0");
				command(context, "droneshow play ugcs_20_drones 30");
				waitForShowData(context);
				controls(context, server);
				buzzing(context, server);
				propellers(context, server);
			}

			if (ONLY.isEmpty() || ONLY.contains("playback")) {
				playback(context, server);
			}

			if (ONLY.isEmpty() || ONLY.contains("transparency")) {
				transparency(context, server);
			}

			// Close-up of the drone model in daylight, then lit at night mid-show.
			server.runCommand("time set noon");
			server.runCommand("tp @a 0 ~ 0 180 0");
			server.runCommand("execute as @p at @p run droneshow play ugcs_20_drones 6");
			waitForShowData(context);
			lookAtADrone(context, server, 1.2, 0.4);
			context.waitTicks(15);
			context.takeScreenshot("closeup-day");
			server.runCommand("time set midnight");
			server.runCommand("droneshow seek 46");
			context.waitTicks(5);
			lookAtADrone(context, server, 2.5, 0.8);
			context.waitTicks(15);
			context.takeScreenshot("closeup-night-lit");
			server.runCommand("droneshow stop");

			// Full shows at night, played the way a player would: in front of them, looking slightly up.
			for (Object[] entry : SHOTS) {
				String show = (String) entry[0];
				int distance = (int) entry[1];
				if (!ONLY.isEmpty() && !ONLY.contains(show)) {
					continue;
				}
				if (!DroneShowMod.LIBRARY.list().contains(show)) {
					DroneShowMod.LOGGER.warn("[test] {} not in shows/converted, skipping", show);
					continue;
				}
				server.runCommand("tp @a 0 ~ 0 180 " + entry[2]);
				server.runCommand("execute as @p at @p run droneshow play " + show + (distance > 0 ? " " + distance : ""));
				context.waitFor(mc -> ShowPlayer.active().size() == 1, 1200); // it loads while the game goes on
				waitForShowData(context);
				for (int t : (int[]) entry[3]) {
					server.runCommand("droneshow seek " + t);
					context.waitTicks(12);
					String where = context.computeOnClient(mc -> {
						var c = ClientShows.active().iterator().next();
						double[] min = {1e9, 1e9, 1e9}, max = {-1e9, -1e9, -1e9}, p = new double[3];
						for (int d = 0; d < c.show().droneCount(); d++) {
							c.transform().worldPosition(c.show(), d, c.seconds(0), p);
							for (int k = 0; k < 3; k++) {
								min[k] = Math.min(min[k], p[k]);
								max[k] = Math.max(max[k], p[k]);
							}
						}
						return String.format("client: %d drones at t=%.1fs z=[%.0f,%.0f] y=[%.0f,%.0f]",
							c.show().droneCount(), c.seconds(0), min[2], max[2], min[1], max[1]);
					});
					DroneShowMod.LOGGER.info("[test] {} @{}s: {}", show, t, where);
					context.takeScreenshot(show + (distance > 0 ? "-far" + distance : "") + "-" + t + "s");
					if (show.equals("yanbian_2024") && contains(YANBIAN_3D_MOMENTS, t)
						|| show.equals("model_test") && contains(MODEL_TEST_3D_MOMENTS, t)) {
						orbitShots(context, server, show + "-" + t + "s", (int) entry[2]);
					}
				}
				server.runCommand("droneshow stop");
				context.waitTicks(5);
			}
		}
	}

	/** Stopping a show that loads, and pausing and skipping one with music. */
	private static void playback(ClientGameTestContext context, TestServerContext server) {
		Path options = DroneShowMod.LIBRARY.folder().resolve("yanbian_2024.options.json");
		try {
			Files.writeString(options, "{\"music\": \"otherside\"}");
			server.runCommand("droneshow reload");
			server.runCommand("execute as @p at @p run droneshow play yanbian_2024");
			server.runCommand("droneshow stop");
			context.waitFor(mc -> DroneShowMod.LIBRARY.loaded("yanbian_2024") != null, 1200);
			context.waitTicks(20);
			if (!server.computeOnServer(s -> ShowPlayer.active().isEmpty())) {
				throw new AssertionError("a stopped show started when it had loaded");
			}
			server.runCommand("droneshow reload");
			server.runCommand("execute as @p at @p run droneshow play yanbian_2024");
			context.waitFor(mc -> ShowPlayer.active().size() == 1, 1200);
			waitForShowData(context);
			playbackButtons(context, server);
			gameMenu(context, server);
			server.runCommand("droneshow stop");
			Files.delete(options);
			server.runCommand("droneshow reload");
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Halos in front of, behind and inside see-through things, with both kinds of transparency. */
	private static void transparency(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("time set midnight");
		server.runCommand("gamemode spectator @a");
		server.runCommand("tp @a 0 -60 0 180 0");
		context.waitTicks(60);
		// A lake three blocks deep behind the show, seen from above.
		for (int x = -60; x < 60; x += 40) {
			server.runCommand(String.format("fill %d -63 -40 %d -61 60 water", x, x + 39));
		}
		for (int x : new int[] {-60, 0, 59}) {
			check(server.computeOnServer(s -> s.overworld().getBlockState(new net.minecraft.core.BlockPos(x, -61, 0)).is(net.minecraft.world.level.block.Blocks.WATER)),
				"there's no lake to test with");
		}
		for (String mode : new String[] {"classic", "improved"}) {
			context.runOnClient(mc -> mc.options.improvedTransparency().set(mode.equals("improved")));
			context.waitTicks(40);
			server.runCommand("tp @a 0 -60 20 180 0");
			server.runCommand("execute as @p at @p run droneshow play ugcs_20_drones 20");
			waitForShowData(context);
			server.runCommand("droneshow seek 46");
			server.runCommand("droneshow pause");
			shot(context, server, "0 25 20 180 65", "transparency-" + mode + "-lake");
			shot(context, server, "0 -62.5 20 180 -50", "transparency-" + mode + "-underwater");
			server.runCommand("fill -5 -55 17 5 -45 17 blue_stained_glass");
			shot(context, server, "0 -52 20 180 -10", "transparency-" + mode + "-glass");
			server.runCommand("fill -5 -55 17 5 -45 17 air");
			server.runCommand("droneshow stop");
		}
		context.runOnClient(mc -> mc.options.improvedTransparency().set(false));
		server.runCommand("gamemode creative @a");
		server.runCommand("tp @a 0 -60 0 180 0");
		context.waitTicks(20);
	}

	private static void shot(ClientGameTestContext context, TestServerContext server, String where, String name) {
		server.runCommand("tp @a " + where);
		context.waitTicks(40);
		context.takeScreenshot(name);
	}

	/** Propellers stand still on the ground and in a paused show, speed up before takeoff and slow down after landing. */
	private static void propellers(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("tp @a 0 -60 0 180 0");
		if (!DroneShowMod.LIBRARY.list().contains("model_test")) {
			return;
		}
		server.runCommand("gamemode spectator @a");
		server.runCommand("execute as @p at @p run droneshow play model_test 60"); // it stands still for a while first
		context.waitFor(mc -> ShowPlayer.active().size() == 1, 1200);
		waitForShowData(context);
		server.runCommand("droneshow pause");
		server.runCommand("droneshow seek 0");
		context.waitTicks(10);
		lookAtADrone(context, server, 3, 1);
		context.waitTicks(20);
		float[] a = propeller(context), b;
		context.waitTicks(10);
		b = propeller(context);
		check(a[0] == 0 && a[1] == b[1], "propellers turn before takeoff");
		server.runCommand("droneshow resume");
		double last = 0, partly = 0, up = 0;
		for (int i = 0; i < 400 && up == 0; i++) {
			context.waitTick();
			float[] p = propeller(context);
			check(p[0] >= last, "propellers slow down during takeoff");
			last = p[0];
			partly += p[0] > 0.05 && p[0] < 0.95 ? 1 : 0;
			up = p[0] == 1 ? p[2] : 0;
		}
		DroneShowMod.LOGGER.info("[test] propellers: at full speed {} s into the show, {} ticks in between", up, partly);
		check(up > 0 && partly >= 5, "propellers don't speed up gradually");
		a = propeller(context);
		context.waitTicks(3);
		b = propeller(context);
		check(a[1] != b[1], "propellers don't turn in flight");
		server.runCommand("droneshow pause");
		context.waitTicks(20);
		a = propeller(context);
		context.waitTicks(10);
		b = propeller(context);
		check(a[1] == b[1], "propellers turn in a paused show");
		// To just before it lands, and on.
		double end = context.computeOnClient(mc -> {
			var c = ClientShows.active().iterator().next();
			double[] now = new double[3], then = new double[3];
			c.transform().worldPosition(c.show(), 0, c.show().durationSeconds(), then);
			for (double t = c.show().durationSeconds(); t > 0; t -= 0.1) {
				c.transform().worldPosition(c.show(), 0, t, now);
				if (now[1] > then[1] + 0.5) {
					return t;
				}
			}
			return 0.0;
		});
		server.runCommand("droneshow resume");
		server.runCommand("droneshow seek " + (end - 3));
		context.waitTicks(8);
		lookAtADrone(context, server, 5, 1);
		context.waitTicks(8);
		a = propeller(context);
		check(a[0] == 1, "propellers don't turn while landing");
		partly = 0;
		for (int i = 0; i < 300 && propeller(context)[0] > 0; i++) {
			context.waitTick();
			float p = propeller(context)[0];
			partly += p > 0.05 && p < 0.95 ? 1 : 0;
		}
		b = propeller(context);
		DroneShowMod.LOGGER.info("[test] propellers: half a block up at {} s, still at {} s of {}, {} ticks in between", end, b[2],
			context.computeOnClient(mc -> ClientShows.active().iterator().next().show().durationSeconds()), partly);
		check(b[0] == 0 && partly >= 5, "propellers don't slow down after landing");
		server.runCommand("droneshow stop");
		server.runCommand("gamemode creative @a");
		context.waitTicks(5);
	}

	/** Drone 0's propellers: how fast they turn, how far they have turned, and the show's time. */
	private static float[] propeller(ClientGameTestContext context) {
		return context.computeOnClient(mc -> {
			var c = ClientShows.active().iterator().next();
			float[] p = DroneShowRenderer.propellers(c)[0];
			return new float[] {p[0], p[1], (float) c.seconds(0)};
		});
	}

	private static boolean contains(int[] values, int value) {
		for (int v : values) {
			if (v == value) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Photographs the formation from 45 degrees and from the side, at the same distance as the audience, to check
	 * that it's a 3D shape and not a flat picture. Then puts the player back.
	 */
	private static void orbitShots(ClientGameTestContext context, TestServerContext server, String name, int pitch) {
		double[] view = context.computeOnClient(mc -> {
			var c = ClientShows.active().iterator().next();
			double[] sum = new double[3], p = new double[3];
			int lit = 0;
			for (int d = 0; d < c.show().droneCount(); d++) {
				if (DroneShow.isLit(c.show().color(d, c.seconds(0)))) {
					c.transform().worldPosition(c.show(), d, c.seconds(0), p);
					sum[0] += p[0];
					sum[1] += p[1];
					sum[2] += p[2];
					lit++;
				}
			}
			return new double[]{sum[0] / lit, sum[1] / lit, sum[2] / lit, mc.player.getX(), mc.player.getY(), mc.player.getZ()};
		});
		double cx = view[0], cy = view[1], cz = view[2];
		double ox = view[3] - cx, oz = view[5] - cz;
		for (int angle : new int[]{45, 90}) {
			double a = Math.toRadians(angle);
			double x = cx + ox * Math.cos(a) - oz * Math.sin(a);
			double z = cz + ox * Math.sin(a) + oz * Math.cos(a);
			server.runCommand(String.format("tp @a %.2f %.2f %.2f facing %.2f %.2f %.2f", x, view[4], z, cx, cy, cz));
			context.waitTicks(10);
			context.takeScreenshot(name + "-" + angle + "deg");
		}
		server.runCommand(String.format("tp @a %.2f %.2f %.2f 180 %d", view[3], view[4], view[5], pitch));
		context.waitTicks(2);
	}

	/** The chat buttons pause and resume the show without a confirmation prompt, and the music pauses with it. */
	private static void playbackButtons(ClientGameTestContext context, TestServerContext server) {
		String before = context.computeOnClient(mc -> ClientShows.active().iterator().next().musicState());
		clickButton(context, "pause");
		boolean paused = server.computeOnServer(s -> ShowPlayer.active().getFirst().paused());
		String during = context.computeOnClient(mc -> ClientShows.active().iterator().next().musicState());
		boolean prompt = context.computeOnClient(mc -> mc.gui.screen() != null);
		clickButton(context, "resume");
		boolean resumed = !server.computeOnServer(s -> ShowPlayer.active().getFirst().paused());
		String after = context.computeOnClient(mc -> ClientShows.active().iterator().next().musicState());
		double showBefore = server.computeOnServer(s -> (double) ShowPlayer.active().getFirst().seconds());
		clickButton(context, "forward");
		double showAfter = server.computeOnServer(s -> (double) ShowPlayer.active().getFirst().seconds());
		String skipped = context.computeOnClient(mc -> ClientShows.active().iterator().next().musicState());
		double songAt = context.computeOnClient(mc -> ClientShows.active().iterator().next().musicStartSeconds());
		DroneShowMod.LOGGER.info("[test] buttons: music {} -> paused {} ({}), prompt {} -> resumed {} ({}) -> skipped {} -> {} s "
			+ "(music {} from {} s)", before, paused, during, prompt, resumed, after, showBefore, showAfter, skipped, songAt);
		if (!paused || !resumed || prompt || !before.equals("playing") || !during.equals("paused") || !after.equals("playing")) {
			throw new AssertionError("playback buttons didn't pause and resume the show and its music");
		}
		if (showAfter - showBefore < 4.5 || !skipped.equals("playing") || Math.abs(songAt - (showAfter + 1.5)) > 0.5) {
			throw new AssertionError("skipping didn't carry the music along");
		}
	}

	/** Opening the game menu in singleplayer freezes the show, and closing it carries on from the same moment. */
	private static void gameMenu(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("droneshow seek 60");
		context.waitTicks(20);
		context.setScreen(() -> new net.minecraft.client.gui.screens.PauseScreen(true));
		context.waitTicks(5);
		boolean paused = context.computeOnClient(mc -> mc.isPaused());
		double before = context.computeOnClient(mc -> ClientShows.active().iterator().next().seconds(0));
		double serverBefore = ShowPlayer.active().getFirst().seconds();
		context.waitTicks(100);
		double after = context.computeOnClient(mc -> ClientShows.active().iterator().next().seconds(0));
		double serverAfter = ShowPlayer.active().getFirst().seconds();
		context.setScreen(() -> null);
		context.waitTicks(2);
		// Whether it jumps when the server's next time update arrives, at most five seconds later.
		double last = context.computeOnClient(mc -> ClientShows.active().iterator().next().seconds(0)), back = 0;
		for (int i = 0; i < 110; i++) {
			context.waitTick();
			double now = context.computeOnClient(mc -> ClientShows.active().iterator().next().seconds(0));
			back = Math.max(back, last - now);
			last = now;
		}
		DroneShowMod.LOGGER.info("[test] game menu: paused {}, client {} -> {}, server {} -> {}, then at {}, furthest back {}",
			paused, before, after, serverBefore, serverAfter, last, back);
		if (!paused || after != before || back > 0.5 || last - after < 4) {
			throw new AssertionError("the game menu didn't pause and resume the show cleanly");
		}
	}

	private static void clickButton(ClientGameTestContext context, String action) {
		context.runOnClient(mc -> mc.getConnection().send(new net.minecraft.network.protocol.common.ServerboundCustomClickActionPacket(
			DroneShowMod.id("playback/" + action), java.util.Optional.empty())));
		context.waitTicks(5);
	}

	private static void waitForShowData(ClientGameTestContext context) {
		// Big shows (thousands of drones) take a few seconds to arrive and parse; until the new show's state
		// arrives (it queues behind the file), the client may still list the previous show.
		context.waitFor(mc -> ShowPlayer.active().size() == 1 && ClientShows.active().size() == 1
			&& ClientShows.active().stream().allMatch(c -> c.show() != null && c.transform() != null
			&& c.show().durationSeconds() == ShowPlayer.active().getFirst().show().durationSeconds()
			&& c.show().droneCount() == ShowPlayer.active().getFirst().show().droneCount()), 1200);
	}

	/** Puts the player just beside one of the drones (as the client sees it), looking at it. */
	private static void lookAtADrone(ClientGameTestContext context, TestServerContext server, double side, double above) {
		double[] p = context.computeOnClient(mc -> {
			var show = ClientShows.active().iterator().next();
			double[] pos = new double[3];
			show.transform().worldPosition(show.show(), 0, show.seconds(0), pos);
			return pos;
		});
		server.runCommand(String.format("tp @a %.2f %.2f %.2f", p[0] + side, p[1] + above, p[2] + side));
		server.runCommand(String.format("execute as @p at @p run tp @s ~ ~ ~ facing %.2f %.2f %.2f", p[0], p[1], p[2]));
	}

	/** Copies the shows in ../shows/converted (repository) into this test client's droneshows folder. */
	private static void copyShows() {
		Path dir = Path.of("").toAbsolutePath();
		while (dir != null && !Files.isDirectory(dir.resolve("shows/converted"))) {
			dir = dir.getParent();
		}
		if (dir == null) {
			throw new AssertionError("could not find shows/converted above " + Path.of("").toAbsolutePath());
		}
		try (Stream<Path> files = Files.list(dir.resolve("shows/converted"))) {
			Files.createDirectories(DroneShowMod.LIBRARY.folder());
			for (Path f : files.filter(p -> p.toString().matches(".*\\.(dshow|skyc|vviz|csv|zip|blend|fbx|glb|gltf|options\\.json)")).toList()) {
				Files.copy(f, DroneShowMod.LIBRARY.folder().resolve(f.getFileName()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
