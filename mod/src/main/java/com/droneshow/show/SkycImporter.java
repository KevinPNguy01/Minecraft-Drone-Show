package com.droneshow.show;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads Skybrush show files (.skyc), the format Skybrush Studio for Blender exports. A .skyc file is a zip with a
 * {@code show.json} whose drones point (by {@code $ref}) at a trajectory and a light program each:
 * <ul>
 * <li>a trajectory is a list of {@code [t, [x, y, z], [control points]]}: a Bézier curve from the previous point,
 * linear with no control points, quadratic with one, cubic with two. Skybrush is Z-up with the audience on -Y.</li>
 * <li>a light program is base64 bytecode (see libskybrush {@code src/lights/executor.cpp}): set, fade and sleep
 * commands with durations in 20 ms steps, and loops.</li>
 * </ul>
 * The show is sampled every 0.1 s and samples a straight line can reproduce are dropped, which turns it into an
 * ordinary {@link DroneShow} with blended colors.
 */
final class SkycImporter {
	private static final double SAMPLE_RATE = 10.0;
	/** Light program keys per drone before decoding gives up (runaway loops). */
	private static final int MAX_LIGHT_KEYS = 1 << 18;
	private static final long MAX_ALL_LIGHT_KEYS = 1 << 24;
	/** The same for commands, which needn't add keys. */
	private static final int MAX_COMMANDS = 1 << 21;

	private SkycImporter() {
	}

	static DroneShow load(String id, Map<String, byte[]> entries, ShowOptions options) throws IOException {
		JsonObject show = parse(entries, "show.json");
		String name = id;
		if (show.has("meta") && show.getAsJsonObject("meta").has("title")) {
			name = show.getAsJsonObject("meta").get("title").getAsString();
		}
		JsonArray drones = show.getAsJsonObject("swarm").getAsJsonArray("drones");
		if (drones.isEmpty()) {
			throw new IOException("show has no drones");
		}
		List<Trajectory> trajectories = new ArrayList<>();
		List<Lights> lights = new ArrayList<>();
		// Drones may share a file.
		Map<JsonElement, Trajectory> known = new HashMap<>();
		Map<JsonElement, Lights> knownLights = new HashMap<>();
		double end = 0;
		for (JsonElement element : drones) {
			JsonObject settings = element.getAsJsonObject().getAsJsonObject("settings");
			JsonElement where = settings.get("trajectory");
			Trajectory trajectory = known.get(where);
			if (trajectory == null) {
				trajectory = Trajectory.read(resolve(entries, where));
				known.put(where, trajectory);
			}
			trajectories.add(trajectory);
			end = Math.max(end, trajectory.end());
			lights.add(null);
		}
		double[] times = TrackSampler.uniform(drones.size(), end, SAMPLE_RATE);
		long budget = MAX_ALL_LIGHT_KEYS;
		for (int d = 0; d < drones.size(); d++) {
			JsonObject settings = drones.get(d).getAsJsonObject().getAsJsonObject("settings");
			JsonElement where = settings.get("lights");
			Lights read = where == null ? Lights.DARK : knownLights.get(where);
			if (read == null) {
				read = Lights.read(resolve(entries, where), end);
				knownLights.put(where, read);
				budget -= read.times.length;
				if (budget < 0) {
					throw new IOException("its light programs are too long");
				}
			}
			lights.set(d, read);
		}
		List<Track> tracks = new ArrayList<>();
		for (int d = 0; d < trajectories.size(); d++) {
			tracks.add(new Cursor(trajectories.get(d), lights.get(d)));
		}
		return TrackSampler.sample(id, name, tracks, times, options.scale());
	}

	private static JsonObject parse(Map<String, byte[]> entries, String path) throws IOException {
		byte[] data = entries.get(path);
		if (data == null) {
			throw new IOException("not a Skybrush show: " + path + " is missing");
		}
		return JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
	}

	/** Follows a {@code {"$ref": "./drones/x/trajectory.json#"}} into the zip, or returns an inline object. */
	private static JsonObject resolve(Map<String, byte[]> entries, JsonElement element) throws IOException {
		JsonObject object = element.getAsJsonObject();
		if (!object.has("$ref")) {
			return object;
		}
		String ref = object.get("$ref").getAsString();
		int hash = ref.indexOf('#');
		if (hash >= 0) {
			ref = ref.substring(0, hash);
		}
		if (ref.startsWith("./")) {
			ref = ref.substring(2);
		}
		return parse(entries, ref);
	}

	/** One drone's flight path: Bézier segments ending at each point's time. */
	private record Trajectory(double[] times, double[][] points, double[][][] controls) {
		static Trajectory read(JsonObject json) throws IOException {
			JsonArray points = json.getAsJsonArray("points");
			if (points == null || points.isEmpty()) {
				throw new IOException("drone has an empty trajectory");
			}
			int n = points.size();
			double[] times = new double[n];
			double[][] xyz = new double[n][];
			double[][][] controls = new double[n][][];
			for (int i = 0; i < n; i++) {
				JsonArray point = points.get(i).getAsJsonArray();
				times[i] = point.get(0).getAsDouble();
				xyz[i] = vector(point.get(1).getAsJsonArray());
				JsonArray c = point.size() > 2 ? point.get(2).getAsJsonArray() : new JsonArray();
				controls[i] = new double[c.size()][];
				for (int k = 0; k < c.size(); k++) {
					controls[i][k] = vector(c.get(k).getAsJsonArray());
				}
			}
			return new Trajectory(times, xyz, controls);
		}

		double end() {
			return this.times[this.times.length - 1];
		}

		/** Position at {@code t} on segment {@code i} (from point i - 1 to point i). */
		void evaluate(int i, double t, double[] out) {
			double[] a = this.points[i - 1], b = this.points[i];
			double span = this.times[i] - this.times[i - 1];
			double u = span > 0 ? Math.clamp((t - this.times[i - 1]) / span, 0.0, 1.0) : 1.0;
			double[][] c = this.controls[i];
			double v = 1 - u;
			for (int axis = 0; axis < 3; axis++) {
				out[axis] = switch (c.length) {
					case 0 -> v * a[axis] + u * b[axis];
					case 1 -> v * v * a[axis] + 2 * v * u * c[0][axis] + u * u * b[axis];
					default -> v * v * v * a[axis] + 3 * v * v * u * c[0][axis] + 3 * v * u * u * c[1][axis] + u * u * u * b[axis];
				};
			}
		}

		private static double[] vector(JsonArray array) {
			return new double[] {array.get(0).getAsDouble(), array.get(1).getAsDouble(), array.get(2).getAsDouble()};
		}
	}

	/**
	 * One drone's LED colors as keys with straight fades between them; an instant change is two keys at the same
	 * time. Runs the light program bytecode the way libskybrush's executor does.
	 */
	private record Lights(float[] times, int[] colors) {
		static final Lights DARK = new Lights(new float[] {0}, new int[] {0});

		private static final int END = 0, NOP = 1, SLEEP = 2, WAIT_UNTIL = 3, SET_COLOR = 4, SET_GRAY = 5, SET_BLACK = 6,
			SET_WHITE = 7, FADE_TO_COLOR = 8, FADE_TO_GRAY = 9, FADE_TO_BLACK = 10, FADE_TO_WHITE = 11, LOOP_BEGIN = 12, LOOP_END = 13;
		private static final double STEP = 0.02;

		static Lights read(JsonObject json, double showEnd) throws IOException {
			byte[] code = Base64.getDecoder().decode(json.get("data").getAsString());
			Builder keys = new Builder();
			int pc = 0;
			double t = 0;
			int current = 0;
			keys.add(0, 0);
			// Loop stack: start address, iterations left (-1 forever), time the iteration began.
			int[] loopStart = new int[16], loopLeft = new int[16];
			double[] loopTime = new double[16];
			int depth = 0;
			int commands = 0;
			while (pc < code.length && commands++ < MAX_COMMANDS && keys.size() < MAX_LIGHT_KEYS && t <= showEnd + 1) {
				int command = code[pc++] & 0xFF;
				int[] next = {pc};
				boolean stop = false;
				switch (command) {
					case END -> stop = true;
					case NOP -> {
					}
					case SLEEP -> {
						t += varint(code, next) * STEP;
						keys.add(t, current);
					}
					case WAIT_UNTIL -> {
						double until = varint(code, next) * STEP;
						if (until > t) {
							t = until;
							keys.add(t, current);
						}
					}
					case SET_COLOR, SET_GRAY, SET_BLACK, SET_WHITE -> {
						int color = switch (command) {
							case SET_COLOR -> rgb(code, next);
							case SET_GRAY -> gray(code[next[0]++] & 0xFF);
							case SET_WHITE -> 0xFFFFFF;
							default -> 0;
						};
						current = color;
						keys.add(t, current);
						t += varint(code, next) * STEP;
						keys.add(t, current);
					}
					case FADE_TO_COLOR, FADE_TO_GRAY, FADE_TO_BLACK, FADE_TO_WHITE -> {
						int color = switch (command) {
							case FADE_TO_COLOR -> rgb(code, next);
							case FADE_TO_GRAY -> gray(code[next[0]++] & 0xFF);
							case FADE_TO_WHITE -> 0xFFFFFF;
							default -> 0;
						};
						keys.add(t, current);
						t += varint(code, next) * STEP;
						current = color;
						keys.add(t, current);
					}
					case LOOP_BEGIN -> {
						int iterations = code[next[0]++] & 0xFF;
						if (depth == loopStart.length) {
							throw new IOException("light program loops are nested too deep");
						}
						loopStart[depth] = next[0];
						loopLeft[depth] = iterations == 0 ? -1 : iterations;
						loopTime[depth] = t;
						depth++;
					}
					case LOOP_END -> {
						if (depth == 0) {
							break;
						}
						int top = depth - 1;
						boolean again;
						if (t <= loopTime[top]) {
							again = false; // an iteration that takes no time would repeat the same instant forever
						} else if (loopLeft[top] < 0) {
							again = true;
						} else {
							again = --loopLeft[top] > 0;
						}
						if (again) {
							next[0] = loopStart[top];
							loopTime[top] = t;
						} else {
							depth--;
						}
					}
					default -> stop = true; // unknown command: Skybrush stops here too
				}
				pc = stop ? code.length : next[0];
			}
			return keys.build();
		}

		private static int rgb(byte[] code, int[] at) {
			int r = code[at[0]++] & 0xFF, g = code[at[0]++] & 0xFF, b = code[at[0]++] & 0xFF;
			return r << 16 | g << 8 | b;
		}

		private static int gray(int v) {
			return v << 16 | v << 8 | v;
		}

		private static long varint(byte[] code, int[] at) throws IOException {
			long result = 0;
			int shift = 0;
			int b;
			do {
				if (at[0] >= code.length) {
					throw new IOException("light program ends inside a number");
				}
				b = code[at[0]++] & 0xFF;
				if (shift < 35) {
					result |= (long) (b & 0x7F) << shift;
				}
				shift += 7;
			} while ((b & 0x80) != 0);
			return result;
		}

		private static final class Builder {
			private float[] times = new float[64];
			private int[] colors = new int[64];
			private int n;

			void add(double t, int color) {
				if (n > 0 && this.times[n - 1] == (float) t && this.colors[n - 1] == color) {
					return;
				}
				if (n == this.times.length) {
					this.times = Arrays.copyOf(this.times, n * 2);
					this.colors = Arrays.copyOf(this.colors, n * 2);
				}
				this.times[n] = (float) t;
				this.colors[n] = color;
				n++;
			}

			int size() {
				return n;
			}

			Lights build() {
				return new Lights(Arrays.copyOf(this.times, n), Arrays.copyOf(this.colors, n));
			}
		}
	}

	/** Reads a drone's position and color at increasing times, remembering where it got to. */
	private static final class Cursor implements Track {
		private final Trajectory trajectory;
		private final Lights lights;
		private int segment = 1;
		private int light;

		Cursor(Trajectory trajectory, Lights lights) {
			this.trajectory = trajectory;
			this.lights = lights;
		}

		@Override
		public void position(double t, double[] out) {
			this.skybrushPosition(t, out);
			// Skybrush (x, y, z) with Z up and the audience on -Y; shows here are Y up with the audience on +Z.
			double y = out[1];
			out[1] = out[2];
			out[2] = -y;
		}

		private void skybrushPosition(double t, double[] out) {
			double[] times = this.trajectory.times();
			int n = times.length;
			if (n == 1 || t <= times[0]) {
				System.arraycopy(this.trajectory.points()[0], 0, out, 0, 3);
				return;
			}
			if (t >= times[n - 1]) {
				System.arraycopy(this.trajectory.points()[n - 1], 0, out, 0, 3);
				return;
			}
			while (this.segment < n - 1 && times[this.segment] < t) {
				this.segment++;
			}
			this.trajectory.evaluate(this.segment, t, out);
		}

		@Override
		public int color(double t) {
			float[] times = this.lights.times();
			int[] colors = this.lights.colors();
			// Last key at or before t (the later of two keys at the same time, which is the new color).
			while (this.light + 1 < times.length && times[this.light + 1] <= t) {
				this.light++;
			}
			int i = this.light;
			if (i + 1 >= times.length || t < times[i]) {
				return colors[i];
			}
			double f = (t - times[i]) / (times[i + 1] - times[i]);
			return Track.blend(colors[i], colors[i + 1], f);
		}
	}
}
