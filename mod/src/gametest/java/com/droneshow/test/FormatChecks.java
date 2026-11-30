package com.droneshow.test;

import com.droneshow.DroneShowMod;
import com.droneshow.show.BlenderConverter;
import com.droneshow.show.DroneShow;
import com.droneshow.show.ShowCodec;
import com.droneshow.show.ShowLibrary;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Locale;
import java.util.function.IntFunction;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Writes one small show in every format the mod reads, loads each through the show library, and compares where every
 * drone is and what color it shows. The show is different in every direction, so a swapped or flipped axis fails.
 */
final class FormatChecks {
	private static final int DRONES = 12;
	private static final double SECONDS = 12, STEP = 0.25;
	private static final int ROWS = (int) (SECONDS / STEP) + 1;

	private final Path folder;
	private int checks;

	private FormatChecks(Path folder) {
		this.folder = folder;
	}

	/** Drone {@code d} at {@code t}: right, up and toward the audience, in meters. */
	private static double[] at(int d, double t) {
		double u = Math.min(1, t / 6);
		return new double[] {d * 3 + 7 * u, 30 * u + 2 * Math.sin(t) * u, (d % 4) * 2 + 11 * u * u};
	}

	/** Colors change only on whole seconds, so formats that hold colors and formats that fade agree between them. */
	private static int color(int d, double t) {
		int second = (int) Math.floor(t + 1e-6);
		return 0x010000 * ((second * 40 + d * 5) % 256) + 0x000100 * ((second * 90 + d * 20) % 256) + (200 - second * 10 - d);
	}

	private static String f(String format, Object... values) {
		return String.format(Locale.ROOT, format, values);
	}

	private interface Row {
		String write(int row, double t, double[] p, int r, int g, int b);
	}

	private static String table(int d, String header, Row row) {
		StringBuilder s = new StringBuilder(header);
		for (int i = 0; i < ROWS; i++) {
			double t = i * STEP;
			int c = color(d, t);
			s.append(row.write(i, t, at(d, t), c >> 16 & 0xFF, c >> 8 & 0xFF, c & 0xFF)).append('\n');
		}
		return s.toString();
	}

	/** Skybrush's row: time, then x right, y away from the audience, z up. */
	private static final Row SKYBRUSH = (i, t, p, r, g, b) -> f("%.0f,%.4f,%.4f,%.4f,%d,%d,%d", t * 1000, p[0], -p[2], p[1], r, g, b);

	static void run() {
		try {
			Path folder = Files.createTempDirectory("droneshow-formats");
			try {
				FormatChecks checks = new FormatChecks(folder);
				checks.all();
				DroneShowMod.LOGGER.info("[test] formats: {} checks passed", checks.checks);
			} finally {
				try (Stream<Path> files = Files.walk(folder)) {
					for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
						Files.delete(p);
					}
				}
			}
		} catch (IOException e) {
			throw new AssertionError("format checks failed: " + e.getMessage(), e);
		}
	}

	private void all() throws IOException {
		String skybrush = "Time [msec],x [m],y [m],z [m],Red,Green,Blue\n";
		this.zip("skybrush.zip", d -> "Drone " + (d + 1) + ".csv", d -> table(d, skybrush, SKYBRUSH));
		this.same("skybrush");
		this.zip("skybrush_old.zip", d -> "show/drone_" + (d + 1) + ".csv", d -> table(d, "Time_msec,x_m,y_m,z_m,Red,Green,Blue\r\n", SKYBRUSH));
		this.same("skybrush_old");
		this.zip("no_header.zip", d -> d + ".csv", d -> table(d, "", SKYBRUSH));
		this.same("no_header");
		this.files("folder", d -> "Drone " + (d + 1) + ".csv", d -> table(d, skybrush, SKYBRUSH));
		this.write("folder/readme.txt", "not part of the show");
		this.same("folder");

		// PX4 / MAVSDK drone show: north, east, down, with extra columns.
		this.files("mavsdk", d -> "Drone " + (d + 1) + ".csv", d -> table(d, "idx,t,px,py,pz,vx,vy,vz,ax,ay,az,yaw,mode,ledr,ledg,ledb\n",
			(i, t, p, r, g, b) -> f("%d,%.2f,%.4f,%.4f,%.4f,0,0,0,0,0,0,0,70,%d,%d,%d", i, t, p[0], p[2], -p[1], r, g, b)));
		this.same("mavsdk");

		// Vimdrones raw data at the 4 frames a second it recommends; clever-show, given the same rate.
		this.files("vimdrones", d -> (d + 1) + ".txt", d -> table(d, "", (i, t, p, r, g, b) -> f("%d %.4f %.4f %.4f %d %d %d", i + 1, p[0], -p[2], p[1], r, g, b)));
		this.write("vimdrones.options.json", "{\"fps\": 4, \"name\": \"From Vimdrones\", \"music\": \"cat\", \"view_distance\": 77}");
		DroneShow vimdrones = this.same("vimdrones");
		this.check(vimdrones.name().equals("From Vimdrones") && vimdrones.musicSound().equals("minecraft:music_disc.cat")
			&& vimdrones.viewDistance() == 77, "vimdrones: options");
		this.files("clever", d -> "copter" + (d + 1) + ".csv", d -> table(d, "copter" + (d + 1) + "\n",
			(i, t, p, r, g, b) -> f("%d,%.4f,%.4f,%.4f,0.1571,%d,%d,%d", i + 1, p[0], -p[2], p[1], r, g, b)));
		this.write("clever.options.json", "{\"fps\": 4}");
		this.same("clever");
		Files.delete(this.folder.resolve("clever.options.json"));
		float tenFps = this.library().getShow("clever").durationSeconds();
		this.check(Math.abs(tenFps - (ROWS - 1) / 10.0) < 0.01, "clever-show plays at 10 frames a second, not " + tenFps);

		// All drones in one file: columns in another order, semicolons with decimal commas, a byte order mark, quotes.
		StringBuilder one = new StringBuilder("﻿\"Drone ID\";\"Color\";\"Z (m)\";\"X (m)\";\"Y (m)\";\"Time (s)\"\r\n");
		for (int i = 0; i < ROWS; i++) {
			for (int d = 0; d < DRONES; d++) {
				double[] p = at(d, i * STEP);
				one.append(f("\"%d\";#%06X;%.4f;%.4f;%.4f;%.2f", d + 1, color(d, i * STEP), p[1], p[0], -p[2], i * STEP).replace('.', ',')).append("\r\n");
			}
		}
		this.write("one_file.csv", one.toString());
		this.same("one_file");
		// Colors from 0 to 1, tabs, frames, Y up.
		StringBuilder tabs = new StringBuilder("frame\tname\tx\ty\tz\tr\tg\tb\n");
		for (int d = 0; d < DRONES; d++) {
			for (int i = 0; i < ROWS; i++) {
				double[] p = at(d, i * STEP);
				int c = color(d, i * STEP);
				tabs.append(f("%d\tdrone-%d\t%.4f\t%.4f\t%.4f\t%.5f\t%.5f\t%.5f\n", i, d, p[0], p[1], p[2], (c >> 16 & 0xFF) / 255.0,
					(c >> 8 & 0xFF) / 255.0, (c & 0xFF) / 255.0));
			}
		}
		this.write("tabs.csv", tabs.toString());
		this.write("tabs.options.json", "{\"fps\": 4, \"axes\": \"y_up\"}");
		this.same("tabs");

		this.variants();

		// Positions scaled and turned: facing 90 degrees, what was toward the audience is now to the right.
		this.write("turned.csv", tabs.toString());
		this.write("turned.options.json", "{\"fps\": 4, \"axes\": \"y_up\", \"scale\": 0.5, \"rotate\": 90}");
		DroneShow turned = this.library().getShow("turned");
		double[] p = new double[3], q = at(3, 5);
		turned.position(3, 5, p);
		this.check(near(p[0], q[2] / 2) && near(p[1], q[1] / 2) && near(p[2], -q[0] / 2), "turned: " + p[0] + ", " + p[1] + ", " + p[2]);

		for (int kind = 0; kind < 4; kind++) {
			boolean rates = kind % 2 == 1, deltas = kind >= 2;
			String name = "vviz" + (rates ? "_rates" : "") + (deltas ? "_deltas" : "");
			this.write(name + ".vviz", vviz(rates, deltas));
			this.check(this.same(name).name().equals("VVIZ test"), name + ": name");
		}
		// The options file travels with shows that are zips themselves.
		Files.copy(this.folder.resolve("skybrush.zip"), this.folder.resolve("renamed.zip"));
		this.write("renamed.options.json", "{\"name\": \"Renamed\", \"credit\": \"me\"}");
		DroneShow renamed = this.same("renamed");
		this.check(renamed.name().equals("Renamed") && renamed.credit().equals("me"), "renamed: options");

		// The show as Blender saved and exported it (make_3d_samples.py). Exports don't have the color changes.
		for (String file : new String[] {"blender.blend", "fbx.fbx", "gltf.glb", "gltf_parts.gltf", "gltf_parts.bin"}) {
			try (InputStream in = FormatChecks.class.getResourceAsStream("/formats/" + file)) {
				Files.copy(in, this.folder.resolve(file));
			}
		}
		this.same("blender");
		this.same("fbx", false);
		this.same("gltf", false);
		this.same("gltf_parts", false);
		Files.createDirectories(this.folder.resolve("scene_folder/data"));
		Files.copy(this.folder.resolve("blender.blend"), this.folder.resolve("scene_folder/data/a.blend"));
		this.same("scene_folder");
		this.write("few.options.json", "{\"include\": \"Drone [13]$\", \"color\": \"white\", \"scale\": 2, \"name\": \"Few\"}");
		Files.copy(this.folder.resolve("blender.blend"), this.folder.resolve("few.blend"));
		DroneShow few = this.library().getShow("few");
		few.position(1, 5, p);
		q = at(2, 5);
		this.check(few.droneCount() == 2 && few.name().equals("Few") && few.color(0, 5) == 0xFFFFFF && near(p[0], q[0] * 2), "few: options");
		this.write("nobody.options.json", "{\"include\": \"Copter\"}");
		Files.copy(this.folder.resolve("blender.blend"), this.folder.resolve("nobody.blend"));
		this.failsToLoad("nobody", "Copter");
		byte[] blend = Files.readAllBytes(this.folder.resolve("blender.blend"));
		for (String extension : new String[] {"blend", "fbx", "glb", "gltf"}) {
			this.fails("not_3d_" + extension + "." + extension, "hello");
			Files.write(this.folder.resolve("half_" + extension + "." + extension), java.util.Arrays.copyOf(blend, blend.length / 2));
			this.failsToLoad("half_" + extension);
		}

		// With DRONESHOW_TEST_CONVERT set, the same through an installed Blender (and that variable's files, if it names any).
		if (System.getenv("DRONESHOW_TEST_CONVERT") != null) {
			this.convert("blender.blend", "converted", true);
			this.convert("gltf.glb", "converted_glb", false);
			this.failsToConvert("blender.abc", "there is no file");
			this.write("broken.abc", "hello");
			this.failsToConvert("broken.abc", "");
			this.write("taken.dshow", "?");
			this.write("taken.blend", "?");
			this.failsToConvert("taken.blend", "already exists");
			this.check(this.library().unsupported().stream().noneMatch(s -> s.startsWith("converted")), "converted files are shows");
			for (String extra : System.getenv("DRONESHOW_TEST_CONVERT").split(";")) {
				if (!extra.isBlank()) {
					Path file = Path.of(extra);
					Files.copy(file, this.folder.resolve("extra_" + file.getFileName()));
					String id = BlenderConverter.convert(this.folder, "extra_" + file.getFileName());
					DroneShow show = this.library().getShow(id);
					DroneShowMod.LOGGER.info("[test] formats: converted {}: {} drones, {} s", extra, show.droneCount(), show.durationSeconds());
				}
			}
		}

		this.write("show.path3", "?");
		this.check(this.library().unsupported().stream().filter(s -> s.startsWith("show.path3")).count() == 1, "unsupported files are listed");
		this.check(!this.library().list().contains("show"), "unsupported files aren't shows");
		this.fails("bad_number.csv", "time,x,y,z\n0,1,2,3\n1,1,oops,3\n", "line 3", "oops");
		this.fails("bad_columns.csv", "time,x,y\n0,1,2\n", "column for z");
		this.fails("short_row.csv", "time,x,y,z,r,g,b\n0,1,2,3,0,0,0\n\n1,1,2\n", "line 4", "expected 7");
		this.fails("backwards.csv", "time,x,y,z\n5,1,2,3\n1,1,2,3\n", "back in time");
		this.fails("empty.csv", "", "no rows");
		this.fails("not_json.vviz", "hello", "damaged");
		this.fails("no_drones.vviz", "{\"version\": \"1.0\"}", "no drones");
		this.fails("minutes.csv", "time [s],x,y,z\n0,1,2,3\n600000,1,2,3\n", "time_unit");
		this.write("bad_options.csv", "time,x,y,z\n0,1,2,3\n");
		this.write("bad_options.options.json", "{\"speed\": 2}");
		this.fails("bad_options.csv", "time,x,y,z\n0,1,2,3\n", "unknown option");
		Files.write(this.folder.resolve("cut_off.zip"), java.util.Arrays.copyOf(Files.readAllBytes(this.folder.resolve("skybrush.zip")), 500));
		this.failsToLoad("cut_off", "");
		this.zipOf("nothing.zip", "notes.doc", "hello");
		this.failsToLoad("nothing", "no show in it");
		this.zipOf("dss.zip", "1.path", "hello");
		this.failsToLoad("dss", "VVIZ");
	}

	/** All drones in one table, sorted by time, its rows made from a row's number, its drone, time, position and color. */
	private String byTime(String header, Row row, boolean number) {
		StringBuilder s = new StringBuilder(header);
		int n = 0;
		for (int i = 0; i < ROWS; i++) {
			for (int d = 0; d < DRONES; d++, n++) {
				int c = color(d, i * STEP);
				String line = row.write(number ? n : d, i * STEP, at(d, i * STEP), c >> 16 & 0xFF, c >> 8 & 0xFF, c & 0xFF);
				s.append(line.replace("DRONE", "" + d)).append('\n');
			}
		}
		return s.toString();
	}

	/** What other programs' tables look like. */
	private void variants() throws IOException {
		// Times since 1970, in seconds and milliseconds; a drone column under other names, and others that look like one.
		this.write("epoch.csv", this.byTime("timestamp,vehicle_id,x,y,z,r,g,b\n",
			(d, t, p, r, g, b) -> f("%.3f,%d,%.4f,%.4f,%.4f,%d,%d,%d", 1764450000 + t, d, p[0], -p[2], p[1], r, g, b), false));
		this.same("epoch");
		this.write("epoch_ms.csv", this.byTime("timestamp_ms,object,x,y,z,r,g,b\n",
			(d, t, p, r, g, b) -> f("%.0f,%d,%.4f,%.4f,%.4f,%d,%d,%d", 1764450000000.0 + t * 1000, d, p[0], -p[2], p[1], r, g, b), false));
		this.same("epoch_ms");
		this.write("row_id.csv", this.byTime("id,time,drone,x,y,z,r,g,b,name\n",
			(n, t, p, r, g, b) -> f("%d,%.3f,DRONE,%.4f,%.4f,%.4f,%d,%d,%d,My show", n, t, p[0], -p[2], p[1], r, g, b), true));
		this.same("row_id");
		this.write("name.csv", this.byTime("index,time,name,x,y,z,r,g,b\n",
			(n, t, p, r, g, b) -> f("%d,%.3f,\"Drone, DRONE\",%.4f,%.4f,%.4f,%d,%d,%d", n, t, p[0], -p[2], p[1], r, g, b), true));
		this.same("name");
		this.files("row_numbers", d -> "Drone " + (d + 1) + ".csv", d -> table(d, "id,time,x,y,z,r,g,b,n,d\n",
			(i, t, p, r, g, b) -> f("%d,%.3f,%.4f,%.4f,%.4f,%d,%d,%d,%d,7.5", i, t, p[0], -p[2], p[1], r, g, b, i)));
		this.write("row_numbers/drones.csv", "drone,home,battery\n1,A,90\n");
		this.same("row_numbers");
		this.fails("no_drone.csv", this.byTime("time,x,y,z\n", (d, t, p, r, g, b) -> f("%.3f,%.4f,%.4f,%.4f", t, p[0], -p[2], p[1]), false), "\"drone\"");
		this.fails("wide.csv", "time,x,y,z,x.1,y.1,z.1\n0,1,2,3,4,5,6\n1,1,2,3,4,5,6\n", "several columns");
		// No header: seconds with a fraction. A header behind a #, as NumPy writes it. Whole milliseconds that don't say so.
		Row seconds = (i, t, p, r, g, b) -> f("%.2f,%.4f,%.4f,%.4f,%d,%d,%d", t, p[0], -p[2], p[1], r, g, b);
		this.files("bare_seconds", d -> d + ".csv", d -> table(d, "", seconds));
		this.same("bare_seconds");
		this.files("numpy", d -> d + ".txt", d -> table(d, "# a comment, with commas\n# t y x z r g b\n",
			(i, t, p, r, g, b) -> f("%.6e %.6e %.6e %.6e %d %d %d", t, -p[2], p[0], p[1], r, g, b)));
		this.same("numpy");
		this.files("unsaid_ms", d -> d + ".csv", d -> table(d, "time,x,y,z,r,g,b\n", SKYBRUSH));
		this.same("unsaid_ms");
		this.files("time_frame", d -> d + ".csv", d -> table(d, "Time [frame];x [cm];y [cm];z [cm];r;g;b\r\n",
			(i, t, p, r, g, b) -> f("%d;%.3f;%.3f;%.3f;%d;%d;%d;;", i, p[0] * 100, -p[2] * 100, p[1] * 100, r, g, b).replace('.', ',')));
		this.write("time_frame.options.json", "{\"fps\": 4}");
		this.same("time_frame");
		// Tabs and decimal commas, with lines of nothing at the end; another alphabet; old Mac line ends.
		this.files("european", d -> d + ".csv", d -> table(d, "t\tx\ty\tz\tr\tg\tb\n", (i, t, p, r, g, b) -> SKYBRUSH.write(i, t / 1000, p, r, g, b)
			.replace(",", "\t").replaceFirst("^\\S+", f("%.2f", t)).replace('.', ',')) + "\t\t\t\t\t\t\n");
		this.same("european");
		for (int d = 0; d < DRONES; d++) {
			Path file = this.folder.resolve("utf16/" + d + ".csv");
			Files.createDirectories(file.getParent());
			Files.writeString(file, "\uFEFF" + table(d, "time [s],x,y,z,r,g,b\n", seconds).replace('\n', '\r'), StandardCharsets.UTF_16BE);
		}
		this.same("utf16");
		this.fails("german.csv", "t,x,y,z\n0,1,5,2,0,3,0\n1,1,5,2,0,3,0\n", "expected 4");
		// Colors from 0 to 1 with one that's brighter, and white light.
		this.files("hdr", d -> d + ".csv", d -> table(d, "time [s],x,y,z,r,g,b,w\n",
			(i, t, p, r, g, b) -> f("%.2f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,0", t, p[0], -p[2], p[1], r / 255.0, g / 255.0, i == 1 ? 1.2 : b / 255.0)));
		this.same("hdr");
		// A PX4-style file that counts height upward, with a drone that stays on the ground and shakes.
		StringBuilder up = new StringBuilder("t,px,py,pz\n");
		for (int i = 0; i < ROWS; i++) {
			up.append(f("%.2f,%d,0,%.3f\n", i * STEP, i, i % 2 * -0.02 + 0.01 + i * 0.5));
		}
		this.write("upward.csv", up.toString());
		this.check(this.library().getShow("upward").bounds()[4] > 20, "px, py, pz counting upward");
		// What doesn't belong to the show, and what comes before what.
		this.zip("skyc_like.zip", d -> "Drone " + (d + 1) + ".csv", d -> table(d, "Time [msec],x [m],y [m],z [m],Red,Green,Blue\n", SKYBRUSH));
		this.files("mixed", d -> "Drone " + (d + 1) + ".csv", d -> table(d, "Time [msec],x [m],y [m],z [m],Red,Green,Blue\n", SKYBRUSH));
		this.write("mixed/source.blend", "not even one");
		this.write("mixed/.git/x/y.csv", "t,x,y,z\n0,1,2,3\n");
		this.write("mixed/old backup.zip", "?");
		this.write("mixed/music.wav", "?");
		this.same("mixed");
		this.write("zip_in_folder/readme.txt", "?");
		Files.copy(this.folder.resolve("skyc_like.zip"), this.folder.resolve("zip_in_folder/show.zip"));
		this.write("zip_in_folder.options.json", "{\"name\": \"Inside\"}");
		this.check(this.same("zip_in_folder").name().equals("Inside"), "zip_in_folder: name");
		// Numbers a show can't have.
		this.fails("far.csv", "time,x,y,z\n0,1,2,3\n1,1e30,2,3\n", "too far");
		this.fails("far.vviz", vviz(false, false).replaceFirst("\"dx\": [^,]+", "\"dx\": 1e300"), "too far");
		this.write("spin.options.json", "{\"rotate\": 1e999}");
		this.fails("spin.csv", "time,x,y,z\n0,1,2,3\n1,1,2,3\n", "rotate");
		this.fails("names.csv", "time,x," + "(".repeat(60_000) + "\n0,1,2\n", "column for");
		byte[] sent = new ShowLibrary(this.folder).get("epoch").bytes();
		for (int n = 0; n < sent.length; n += 97) {
			byte[] half = java.util.Arrays.copyOf(sent, n), bent = sent.clone();
			bent[n] ^= 0x55;
			this.checks++;
			try {
				ShowCodec.read("half", half);
				throw new AssertionError("format check failed: a show cut off after " + n + " bytes was read");
			} catch (IOException e) {
				// as it should
			}
			try {
				ShowCodec.read("bent", bent);
			} catch (IOException e) {
				// never anything else
			}
		}
	}

	/**
	 * The show as VVIZ: steps from home, with a time each or at the default rate; colors held, as Verge Aero describes it,
	 * or each some time after the one before, as Finale 3D does; and a pyro payload.
	 */
	private static String vviz(boolean rates, boolean deltas) {
		StringBuilder s = new StringBuilder("{\"version\": \"1.0\", \"performanceName\": \"VVIZ test\", \"coordinateFrame\": \"ogl\", ")
			.append(rates ? "\"defaultPositionRate\": 4.0, " : "").append("\"defaultColorRate\": 16.0, \"timeOffsetSecs\": 0.0, \"performances\": [");
		for (int d = 0; d < DRONES; d++) {
			double[] last = at(d, 0);
			s.append(d > 0 ? "," : "").append(f("{\"id\": %d, \"agentDescription\": {\"homeX\": %.6f, \"homeY\": %.6f, \"homeZ\": %.6f, "
				+ "\"homeH\": 180, \"airframe\": \"Test\", \"agentTraversal\": [", d, last[0], last[1], -last[2]));
			for (int i = 1; i < ROWS; i++) {
				double[] p = at(d, i * STEP);
				s.append(i > 1 ? "," : "").append(f("{\"dx\": %.6f, \"dy\": %.6f, \"dz\": %.6f, \"dh\": 0.0%s}", p[0] - last[0], p[1] - last[1],
					-(p[2] - last[2]), rates ? "" : f(", \"dt\": %.4f", STEP)));
				last = p;
			}
			s.append("]}, \"payloadDescription\": [{\"type\": \"Pyro\", \"eventTime\": 3.5, \"vdl\": \"red comet\"}, "
				+ "{\"type\": \"Light\", \"colorType\": \"RGBW\", \"payloadActions\": [");
			for (int second = 0; second <= SECONDS; second++) {
				int c = color(d, second);
				// One second is 16 frames.
				s.append(second > 0 ? "," : "");
				String rgb = f("{\"r\": %d, \"g\": %d, \"b\": %d", c >> 16 & 0xFF, c >> 8 & 0xFF, c & 0xFF);
				if (deltas) { // to the color within a frame, which it stays for the other 15
					s.append(rgb).append("},").append(rgb).append(", \"frames\": 15}");
				} else {
					s.append(rgb).append(", \"frames\": 16}");
				}
			}
			s.append("]}]}");
		}
		return s.append("]}").toString();
	}

	private static boolean near(double a, double b) {
		return Math.abs(a - b) < 0.1;
	}

	private void check(boolean ok, String what) {
		this.checks++;
		if (!ok) {
			throw new AssertionError("format check failed: " + what);
		}
	}

	/** A library that has nothing loaded yet. */
	private Loader library() {
		return new Loader(new ShowLibrary(this.folder));
	}

	private record Loader(ShowLibrary library) {
		DroneShow getShow(String id) throws IOException {
			var loaded = this.library.get(id);
			// Players' games read the packed bytes themselves: they have to get the same show.
			DroneShow sent = ShowCodec.read("sent", loaded.bytes());
			if (sent.keyCount() != loaded.show().keyCount() || sent.droneCount() != loaded.show().droneCount()
				|| !java.util.Arrays.equals(sent.colors().getLast(), loaded.show().colors().getLast())
				|| !near(sent.bounds()[0], loaded.show().bounds()[0]) || !near(sent.bounds()[4], loaded.show().bounds()[4])) {
				throw new AssertionError(id + ": players would get a different show");
			}
			return loaded.show();
		}

		java.util.List<String> list() {
			return this.library.list();
		}

		java.util.List<String> unsupported() {
			return this.library.unsupported();
		}
	}

	private DroneShow same(String id) throws IOException {
		return this.same(id, true);
	}

	private DroneShow same(String id, boolean colors) throws IOException {
		this.check(this.library().list().contains(id), id + " is listed");
		DroneShow show = this.library().getShow(id);
		this.check(show.droneCount() == DRONES, id + ": " + show.droneCount() + " drones");
		this.check(Math.abs(show.durationSeconds() - SECONDS) < 1.1, id + ": " + show.durationSeconds() + " s");
		double[] p = new double[3];
		for (int d = 0; d < DRONES; d++) {
			for (double t = STEP; t < SECONDS; t += STEP) {
				show.position(d, t, p);
				double[] q = at(d, t);
				this.check(near(p[0], q[0]) && near(p[1], q[1]) && near(p[2], q[2]), f("%s: drone %d at %.2f s is at %.2f %.2f %.2f, not %.2f %.2f %.2f",
					id, d, t, p[0], p[1], p[2], q[0], q[1], q[2]));
				// In the middle of a second, away from the changes.
				if (colors && Math.abs(t - Math.floor(t) - 0.5) < 0.01) {
					int a = show.color(d, t), b = color(d, t);
					for (int shift = 0; shift <= 16; shift += 8) {
						this.check(Math.abs((a >> shift & 0xFF) - (b >> shift & 0xFF)) <= 6, f("%s: drone %d at %.2f s is #%06X, not #%06X", id, d, t, a, b));
					}
				}
			}
		}
		return show;
	}

	private void convert(String file, String id, boolean colors) throws IOException {
		String name = id + file.substring(file.lastIndexOf('.'));
		Files.copy(this.folder.resolve(file), this.folder.resolve(name));
		this.check(BlenderConverter.convert(this.folder, name).equals(id), name + " converted");
		this.same(id, colors);
	}

	private void failsToConvert(String file, String mention) {
		try {
			BlenderConverter.convert(this.folder, file);
		} catch (IOException e) {
			this.check(String.valueOf(e.getMessage()).contains(mention), file + ": " + e.getMessage());
			DroneShowMod.LOGGER.info("[test] formats: converting {} -> {}", file, e.getMessage());
			return;
		}
		throw new AssertionError("format check failed: " + file + " should not convert");
	}

	private void fails(String file, String text, String... mentions) throws IOException {
		this.write(file, text);
		this.failsToLoad(file.substring(0, file.lastIndexOf('.')), mentions);
	}

	private void failsToLoad(String id, String... mentions) {
		try {
			this.library().getShow(id);
		} catch (IOException e) {
			for (String mention : mentions) {
				this.check(String.valueOf(e.getMessage()).contains(mention), id + " should mention \"" + mention + "\": " + e.getMessage());
			}
			DroneShowMod.LOGGER.info("[test] formats: {} -> {}", id, e.getMessage());
			return;
		}
		throw new AssertionError("format check failed: " + id + " should not load");
	}

	private void write(String file, String text) throws IOException {
		Path path = this.folder.resolve(file);
		Files.createDirectories(path.getParent());
		Files.writeString(path, text);
	}

	private void files(String dir, IntFunction<String> name, IntFunction<String> text) throws IOException {
		for (int d = 0; d < DRONES; d++) {
			this.write(dir + "/" + name.apply(d), text.apply(d));
		}
	}

	private void zip(String file, IntFunction<String> name, IntFunction<String> text) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			for (int d = 0; d < DRONES; d++) {
				zip.putNextEntry(new ZipEntry(name.apply(d)));
				zip.write(text.apply(d).getBytes(StandardCharsets.UTF_8));
				zip.closeEntry();
			}
		}
		Files.write(this.folder.resolve(file), out.toByteArray());
	}

	private void zipOf(String file, String name, String text) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.putNextEntry(new ZipEntry(name));
			zip.write(text.getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}
		Files.write(this.folder.resolve(file), out.toByteArray());
	}
}
