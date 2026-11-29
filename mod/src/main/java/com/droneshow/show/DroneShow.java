package com.droneshow.show;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPInputStream;
import org.jspecify.annotations.Nullable;

/**
 * A baked drone show: every drone's position and LED color at a list of key times shared by all drones.
 * Positions are in blocks with Y up, relative to the show's ground origin. The audience stands on +Z looking toward -Z.
 * Loaded from a Skybrush .skyc file ({@link SkycImporter}) or a .dshow file (gzipped JSON):
 * <ul>
 * <li>{@code dshow/1} samples every drone at a fixed {@code rate} (converter/blend_to_dshow.py). Positions are
 * interpolated linearly, colors snap to the nearest sample.</li>
 * <li>{@code dshow/2} has explicit key {@code times} and an {@code ease} per segment between keys (0 linear,
 * 1 smoothstep), so a formation held for 30 s costs two keys (generator/). Positions and colors are both
 * interpolated with the segment's easing. Optional {@code view_distance}: how far from the show's center the
 * audience should stand, in blocks. Optional {@code music}: a music disc every viewer hears from the moment the show
 * is played, by its name ({@code otherside}) or its sound event ({@code minecraft:music_disc.otherside}).
 * Optional {@code center}: the [x, z] point (show coordinates) to put straight ahead of the audience; without it,
 * the middle of everywhere the drones go.</li>
 * </ul>
 */
public record DroneShow(String id, String name, String credit, float[] times, byte[] ease, boolean blendColors,
						List<float[]> positions, List<int[]> colors, float spacing, float viewDistance, String music,
						float @Nullable [] center) {
	public static final byte EASE_LINEAR = 0;
	public static final byte EASE_SMOOTH = 1;
	/** LED colors whose brightest channel is at or below this count as off. */
	public static final int OFF_THRESHOLD = 10;

	public static boolean isLit(int color) {
		return Math.max(color >> 16 & 0xFF, Math.max(color >> 8 & 0xFF, color & 0xFF)) > OFF_THRESHOLD;
	}

	/** The sound event of the show's music disc, or "" for none: a bare disc name means Minecraft's disc. */
	public String musicSound() {
		String m = this.music.strip();
		if (m.isEmpty() || m.contains(":")) {
			return m;
		}
		return m.contains(".") ? "minecraft:" + m : "minecraft:music_disc." + m;
	}

	public int droneCount() {
		return this.positions.size();
	}

	public int keyCount() {
		return this.times.length;
	}

	public float durationSeconds() {
		return this.times[this.times.length - 1];
	}

	/** Index of the key at or before {@code seconds}, clamped so that a following key exists when there is one. */
	public int segment(double seconds) {
		int i = Arrays.binarySearch(this.times, (float) seconds);
		if (i < 0) {
			i = -i - 2;
		}
		return Math.clamp(i, 0, Math.max(0, this.times.length - 2));
	}

	/** How far (0..1, eased) {@code seconds} is through segment {@code i}. */
	public double fraction(int i, double seconds) {
		if (i + 1 >= this.times.length) {
			return 0.0;
		}
		double f = Math.clamp((seconds - this.times[i]) / (this.times[i + 1] - this.times[i]), 0.0, 1.0);
		return this.ease[i] == EASE_SMOOTH ? f * f * (3.0 - 2.0 * f) : f;
	}

	/** Writes drone {@code drone}'s position at {@code seconds} into {@code out}. */
	public void position(int drone, double seconds, double[] out) {
		int i = this.segment(seconds);
		this.position(drone, i, this.fraction(i, seconds), out);
	}

	/** Position in segment {@code i} at eased fraction {@code f}, for callers that place many drones at one time. */
	public void position(int drone, int i, double f, double[] out) {
		float[] p = this.positions.get(drone);
		int j = Math.min(i + 1, this.times.length - 1);
		for (int axis = 0; axis < 3; axis++) {
			out[axis] = p[i * 3 + axis] + (p[j * 3 + axis] - p[i * 3 + axis]) * f;
		}
	}

	public int color(int drone, double seconds) {
		int i = this.segment(seconds);
		return this.color(drone, i, this.fraction(i, seconds));
	}

	public int color(int drone, int i, double f) {
		int[] c = this.colors.get(drone);
		int j = Math.min(i + 1, this.times.length - 1);
		if (!this.blendColors) {
			return f < 0.5 ? c[i] : c[j];
		}
		int a = c[i], b = c[j];
		if (a == b) {
			return a;
		}
		int r = (int) Math.round((a >> 16 & 0xFF) + ((b >> 16 & 0xFF) - (a >> 16 & 0xFF)) * f);
		int g = (int) Math.round((a >> 8 & 0xFF) + ((b >> 8 & 0xFF) - (a >> 8 & 0xFF)) * f);
		int bl = (int) Math.round((a & 0xFF) + ((b & 0xFF) - (a & 0xFF)) * f);
		return r << 16 | g << 8 | bl;
	}

	/** Bounding box of every position in the show: {minX, minY, minZ, maxX, maxY, maxZ}. */
	public float[] bounds() {
		float[] b = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
		for (float[] p : this.positions) {
			for (int k = 0; k < p.length; k++) {
				b[k % 3] = Math.min(b[k % 3], p[k]);
				b[3 + k % 3] = Math.max(b[3 + k % 3], p[k]);
			}
		}
		return b;
	}

	public static DroneShow load(String id, Path file) throws IOException {
		return load(id, Files.readAllBytes(file));
	}

	/** Parses the bytes of a .dshow file, or of a Skybrush .skyc file (see {@link SkycImporter}). */
	public static DroneShow load(String id, byte[] bytes) throws IOException {
		if (SkycImporter.isSkyc(bytes)) {
			return SkycImporter.load(id, bytes);
		}
		try (InputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(bytes), 1 << 16);
			 Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8);
			 JsonReader json = new JsonReader(reader)) {
			String name = id;
			String credit = "";
			String format = null;
			int rate = 20;
			int samples = -1;
			float[] times = null;
			int[] ease = null;
			float viewDistance = 0;
			String music = "";
			float[] center = null;
			List<float[]> positions = new ArrayList<>();
			List<int[]> colors = new ArrayList<>();

			json.beginObject();
			while (json.hasNext()) {
				switch (json.nextName()) {
					case "format" -> format = json.nextString();
					case "name" -> name = json.nextString();
					case "credit" -> credit = json.nextString();
					case "rate" -> rate = json.nextInt();
					case "samples" -> samples = json.nextInt();
					case "times" -> times = readFloats(json);
					case "ease" -> ease = readInts(json);
					case "view_distance" -> viewDistance = (float) json.nextDouble();
					case "music" -> music = json.nextString();
					case "center" -> center = readFloats(json);
					case "drones" -> {
						json.beginArray();
						while (json.hasNext()) {
							readDrone(json, positions, colors);
						}
						json.endArray();
					}
					default -> json.skipValue();
				}
			}
			json.endObject();

			boolean v2;
			if (format != null && format.startsWith("dshow/1")) {
				v2 = false;
				if (samples < 1 || rate < 1) {
					throw new IOException("show has no samples");
				}
				times = new float[samples];
				for (int i = 0; i < samples; i++) {
					times[i] = i / (float) rate;
				}
			} else if (format != null && format.startsWith("dshow/2")) {
				v2 = true;
				if (times == null || times.length < 1) {
					throw new IOException("show has no key times");
				}
				for (int i = 1; i < times.length; i++) {
					if (!(times[i] > times[i - 1])) {
						throw new IOException("key times must increase (key " + i + ")");
					}
				}
			} else {
				throw new IOException("not a dshow/1 or dshow/2 file (format: " + format + ")");
			}
			int keys = times.length;
			byte[] easing = new byte[Math.max(0, keys - 1)];
			if (ease != null) {
				if (ease.length != easing.length) {
					throw new IOException("ease needs one entry per segment (" + easing.length + "), has " + ease.length);
				}
				for (int i = 0; i < ease.length; i++) {
					easing[i] = (byte) ease[i];
				}
			}
			if (positions.isEmpty()) {
				throw new IOException("show has no drones");
			}
			for (int d = 0; d < positions.size(); d++) {
				if (positions.get(d).length != keys * 3 || colors.get(d).length != keys) {
					throw new IOException("drone " + d + " has the wrong number of keys");
				}
			}
			return new DroneShow(id, name, credit, times, easing, v2, positions, colors, typicalSpacing(times.length, positions, colors),
				viewDistance, music, center != null && center.length == 2 ? center : null);
		}
	}

	/**
	 * Median distance from a lit drone to its nearest lit neighbor, over a few moments of the show. Dense shows
	 * (thousands of drones a block or two apart) need smaller glows than sparse ones or they blur into a sheet.
	 */
	static float typicalSpacing(int keys, List<float[]> positions, List<int[]> colors) {
		int drones = positions.size();
		if (drones < 2) {
			return 4.0F;
		}
		List<Float> medians = new ArrayList<>();
		int moments = Math.min(8, keys);
		for (int m = 0; m < moments; m++) {
			int k = (int) ((m + 0.5) * keys / moments);
			int lit = 0;
			float[] xyz = new float[drones * 3];
			for (int d = 0; d < drones; d++) {
				if (isLit(colors.get(d)[k])) {
					System.arraycopy(positions.get(d), k * 3, xyz, lit * 3, 3);
					lit++;
				}
			}
			if (lit < 2) {
				continue;
			}
			int queries = Math.min(lit, 400);
			float[] nearest = new float[queries];
			for (int q = 0; q < queries; q++) {
				int a = (int) ((long) q * lit / queries);
				float best = Float.MAX_VALUE;
				for (int b = 0; b < lit; b++) {
					if (b != a) {
						float dx = xyz[a * 3] - xyz[b * 3], dy = xyz[a * 3 + 1] - xyz[b * 3 + 1], dz = xyz[a * 3 + 2] - xyz[b * 3 + 2];
						best = Math.min(best, dx * dx + dy * dy + dz * dz);
					}
				}
				nearest[q] = (float) Math.sqrt(best);
			}
			Arrays.sort(nearest);
			medians.add(nearest[queries / 2]);
		}
		if (medians.isEmpty()) {
			return 4.0F;
		}
		medians.sort(null);
		return Math.max(0.3F, medians.get(medians.size() / 2));
	}

	private static void readDrone(JsonReader json, List<float[]> positions, List<int[]> colors) throws IOException {
		float[] pos = new float[0];
		int[] color = new int[0];
		json.beginObject();
		while (json.hasNext()) {
			switch (json.nextName()) {
				case "pos" -> pos = readFloats(json);
				case "color" -> color = readInts(json);
				default -> json.skipValue();
			}
		}
		json.endObject();
		positions.add(pos);
		colors.add(color);
	}

	private static float[] readFloats(JsonReader json) throws IOException {
		float[] values = new float[1024];
		int n = 0;
		json.beginArray();
		while (json.peek() != JsonToken.END_ARRAY) {
			if (n == values.length) {
				values = Arrays.copyOf(values, n * 2);
			}
			values[n++] = (float) json.nextDouble();
		}
		json.endArray();
		return Arrays.copyOf(values, n);
	}

	private static int[] readInts(JsonReader json) throws IOException {
		int[] values = new int[1024];
		int n = 0;
		json.beginArray();
		while (json.peek() != JsonToken.END_ARRAY) {
			if (n == values.length) {
				values = Arrays.copyOf(values, n * 2);
			}
			values[n++] = json.nextInt();
		}
		json.endArray();
		return Arrays.copyOf(values, n);
	}
}
