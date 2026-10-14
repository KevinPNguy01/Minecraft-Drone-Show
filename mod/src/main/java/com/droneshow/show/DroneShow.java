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
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * A baked drone show: every drone's position and LED color sampled at a fixed rate.
 * Positions are in blocks with Y up, relative to the show's ground origin. The audience stands on +Z looking toward -Z.
 * Loaded from a .dshow file (gzipped JSON, see converter/blend_to_dshow.py).
 */
public record DroneShow(String id, String name, String credit, int rate, int samples, List<float[]> positions, List<int[]> colors) {

	public int droneCount() {
		return this.positions.size();
	}

	public float durationSeconds() {
		return (this.samples - 1) / (float) this.rate;
	}

	/** Writes drone {@code drone}'s position at {@code seconds} (linearly interpolated) into {@code out}. */
	public void position(int drone, double seconds, double[] out) {
		double t = Math.clamp(seconds * this.rate, 0.0, this.samples - 1);
		int i = (int) Math.floor(t);
		int j = Math.min(i + 1, this.samples - 1);
		double f = t - i;
		float[] p = this.positions.get(drone);
		for (int axis = 0; axis < 3; axis++) {
			out[axis] = p[i * 3 + axis] + (p[j * 3 + axis] - p[i * 3 + axis]) * f;
		}
	}

	public int color(int drone, double seconds) {
		int i = (int) Math.clamp(Math.round(seconds * this.rate), 0, this.samples - 1);
		return this.colors.get(drone)[i];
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

	/** Parses the bytes of a .dshow file. */
	public static DroneShow load(String id, byte[] bytes) throws IOException {
		try (InputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(bytes), 1 << 16);
			 Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8);
			 JsonReader json = new JsonReader(reader)) {
			String name = id;
			String credit = "";
			String format = null;
			int rate = 20;
			int samples = -1;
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

			if (format == null || !format.startsWith("dshow/1")) {
				throw new IOException("not a dshow/1 file (format: " + format + ")");
			}
			if (samples < 1 || rate < 1 || positions.isEmpty()) {
				throw new IOException("show has no drones or samples");
			}
			for (int d = 0; d < positions.size(); d++) {
				if (positions.get(d).length != samples * 3 || colors.get(d).length != samples) {
					throw new IOException("drone " + d + " has the wrong number of samples");
				}
			}
			return new DroneShow(id, name, credit, rate, samples, positions, colors);
		}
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
				values = java.util.Arrays.copyOf(values, n * 2);
			}
			values[n++] = (float) json.nextDouble();
		}
		json.endArray();
		return java.util.Arrays.copyOf(values, n);
	}

	private static int[] readInts(JsonReader json) throws IOException {
		int[] values = new int[1024];
		int n = 0;
		json.beginArray();
		while (json.peek() != JsonToken.END_ARRAY) {
			if (n == values.length) {
				values = java.util.Arrays.copyOf(values, n * 2);
			}
			values[n++] = json.nextInt();
		}
		json.endArray();
		return java.util.Arrays.copyOf(values, n);
	}
}
