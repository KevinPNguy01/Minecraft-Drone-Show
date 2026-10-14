package com.droneshow.test;

import com.droneshow.DroneShowMod;
import com.droneshow.entity.DroneEntity;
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
 * Plays each converted show in a real client at night and screenshots it, plus a daylight close-up of a drone.
 * Run with ./gradlew runClientGameTest; screenshots land in build/run/clientGameTest/screenshots.
 */
public class DroneShowClientGameTest implements FabricClientGameTest {
	/** Show id and the moments (seconds) to photograph. */
	private static final Object[][] SHOTS = {
		{"ugcs_20_drones", new int[]{46, 58, 84}},
		{"ugcs_50_drones", new int[]{78, 109, 141}},
		{"christmas", new int[]{62, 188}},
	};

	@Override
	public void runTest(ClientGameTestContext context) {
		copyShows();
		context.getInput().resizeWindow(1280, 720);
		try (TestSingleplayerContext sp = context.worldBuilder().create()) {
			var server = sp.getServer();
			sp.getConnection().waitForChunksRender();
			// The test client starts with a 5-chunk view distance, and drones only reach a client inside it.
			// Raise it to a typical 12 after the first load, then give the extra chunks time to arrive.
			context.runOnClient(mc -> {
				mc.options.renderDistance().set(12);
				mc.options.broadcastOptions();
			});
			context.waitTicks(100);
			server.runCommand("gamemode creative @a");
			server.runCommand("weather clear");

			// Close-up of the drone model in daylight, then lit at night mid-show.
			server.runCommand("time set noon");
			server.runCommand("tp @a 0 ~ 0 180 0");
			server.runCommand("execute as @p at @p run droneshow play ugcs_20_drones 6");
			context.waitTicks(10);
			lookAtADrone(server, 1.2, 0.4);
			context.waitTicks(15);
			context.takeScreenshot("closeup-day");
			server.runCommand("time set midnight");
			server.runCommand("droneshow seek 46");
			context.waitTicks(5);
			lookAtADrone(server, 2.5, 0.8);
			context.waitTicks(15);
			context.takeScreenshot("closeup-night-lit");
			server.runCommand("droneshow stop");

			// Full shows at night, played the way a player would: in front of them, looking slightly up.
			for (Object[] entry : SHOTS) {
				String show = (String) entry[0];
				server.runCommand("tp @a 0 ~ 0 180 -25");
				server.runCommand("execute as @p at @p run droneshow play " + show);
				int active = server.computeOnServer(s -> ShowPlayer.active().size());
				if (active != 1) {
					throw new AssertionError("show " + show + " did not start");
				}
				for (int t : (int[]) entry[1]) {
					server.runCommand("droneshow seek " + t);
					context.waitTicks(12);
					String where = server.computeOnServer(s -> {
						var drones = s.overworld().getEntities(DroneShowMod.DRONE, d -> true);
						var p = s.getPlayerList().getPlayers().getFirst();
						double minZ = drones.stream().mapToDouble(d -> d.getZ()).min().orElse(0), maxZ = drones.stream().mapToDouble(d -> d.getZ()).max().orElse(0);
						double minY = drones.stream().mapToDouble(d -> d.getY()).min().orElse(0), maxY = drones.stream().mapToDouble(d -> d.getY()).max().orElse(0);
						long lit = drones.stream().filter(d -> d.getColor() != 0).count();
						return String.format("server drones=%d lit=%d z=[%.0f,%.0f] y=[%.0f,%.0f] player=(%.0f,%.0f,%.0f yaw %.0f)",
							drones.size(), lit, minZ, maxZ, minY, maxY, p.getX(), p.getY(), p.getZ(), p.getYRot());
					});
					long clientDrones = context.computeOnClient(mc -> java.util.stream.StreamSupport
						.stream(mc.level.entitiesForRendering().spliterator(), false).filter(e -> e instanceof DroneEntity).count());
					DroneShowMod.LOGGER.info("[test] {} @{}s: {} client drones={}", show, t, where, clientDrones);
					context.takeScreenshot(show + "-" + t + "s");
				}
				server.runCommand("droneshow stop");
				context.waitTicks(5);
			}
		}
	}

	/** Puts the player just beside one of the drones, looking at it. */
	private static void lookAtADrone(TestServerContext server, double side, double above) {
		DroneEntity drone = server.computeOnServer(s -> {
			var drones = s.overworld().getEntities(DroneShowMod.DRONE, d -> true);
			return drones.isEmpty() ? null : drones.getFirst();
		});
		if (drone == null) {
			throw new AssertionError("no drones were spawned");
		}
		server.runCommand(String.format("tp @a %.2f %.2f %.2f", drone.getX() + side, drone.getY() + above, drone.getZ() + side));
		server.runCommand(String.format("execute as @p at @p run tp @s ~ ~ ~ facing %.2f %.2f %.2f", drone.getX(), drone.getY(), drone.getZ()));
	}

	/** Copies ../shows/converted/*.dshow (repository) into this test client's droneshows folder. */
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
			for (Path f : files.filter(p -> p.toString().endsWith(".dshow")).toList()) {
				Files.copy(f, DroneShowMod.LIBRARY.folder().resolve(f.getFileName()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
