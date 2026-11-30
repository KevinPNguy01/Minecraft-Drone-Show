package com.droneshow.test;

import com.droneshow.DroneShowMod;
import com.droneshow.client.show.ClientShows;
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

	@Override
	public void runTest(ClientGameTestContext context) {
		copyShows();
		context.getInput().resizeWindow(1280, 720);
		try (TestSingleplayerContext sp = context.worldBuilder().create()) {
			var server = sp.getServer();
			sp.getConnection().waitForChunksRender();
			int renderDistance = context.computeOnClient(mc -> mc.options.getEffectiveRenderDistance());
			DroneShowMod.LOGGER.info("[test] client render distance {} chunks", renderDistance);
			server.runCommand("gamemode creative @a");
			server.runCommand("weather clear");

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
				int active = server.computeOnServer(s -> ShowPlayer.active().size());
				if (active != 1) {
					throw new AssertionError("show " + show + " did not start");
				}
				waitForShowData(context);
				if (show.equals("yanbian_2024")) {
					playbackButtons(context, server);
					gameMenu(context, server);
				}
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
		context.waitFor(mc -> ClientShows.active().size() == 1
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

	/** Copies ../shows/converted/*.dshow and *.skyc (repository) into this test client's droneshows folder. */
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
			for (Path f : files.filter(p -> p.toString().endsWith(".dshow") || p.toString().endsWith(".skyc")).toList()) {
				Files.copy(f, DroneShowMod.LIBRARY.folder().resolve(f.getFileName()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
