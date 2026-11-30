package com.droneshow.show;

import com.google.gson.stream.JsonReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reads VVIZ files, Verge Aero's visualization format, which several drone show programs export. Follows Verge's
 * description (docs.verge.aero, "VVIZ Format"): JSON with one performance per drone; positions are steps from the
 * drone's home ({@code dx, dy, dz} meters and {@code dt} seconds, or 1 / {@code defaultPositionRate}); the "Light"
 * payload's colors are held for {@code frames} frames (one if missing) of 1 / {@code defaultColorRate} seconds. Finale 3D,
 * Drotek and others write something else: a color, fading from the one before, comes {@code frames} after it. Then the
 * first color has no {@code frames}, which is how to tell. X is right, Y up and Z away from the audience. Pyro payloads,
 * headings and event tags aren't used.
 */
final class VvizImporter {
	private VvizImporter() {
	}

	private static final class Agent {
		double homeX, homeY, homeZ;
		/** Steps: x, y, z and time changes (NaN time: the file's default). */
		double[] steps = new double[0];
		int stepCount;
		/** Light actions: color and frames (NaN: not given, which counts as 1). */
		int[] colors = new int[0];
		double[] frames = new double[0];
		int colorCount;
		boolean light;

		void step(double dx, double dy, double dz, double dt) {
			if ((this.stepCount + 1) * 4 > this.steps.length) {
				this.steps = Arrays.copyOf(this.steps, Math.max(64, this.steps.length * 2));
			}
			int i = this.stepCount++ * 4;
			this.steps[i] = dx;
			this.steps[i + 1] = dy;
			this.steps[i + 2] = dz;
			this.steps[i + 3] = dt;
		}

		void color(int rgb, double frames) {
			if (this.colorCount == this.colors.length) {
				this.colors = Arrays.copyOf(this.colors, Math.max(16, this.colorCount * 2));
				this.frames = Arrays.copyOf(this.frames, Math.max(16, this.colorCount * 2));
			}
			this.colors[this.colorCount] = rgb;
			this.frames[this.colorCount++] = frames;
		}
	}

	static DroneShow load(String id, byte[] bytes, ShowOptions options) throws IOException {
		String name = id;
		double positionRate = 0, colorRate = 0;
		List<Agent> agents = new ArrayList<>();
		try (JsonReader json = new JsonReader(new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8))) {
			json.beginObject();
			while (json.hasNext()) {
				switch (json.nextName()) {
					case "performanceName" -> {
						String n = json.nextString();
						name = n.isBlank() ? id : n;
					}
					case "defaultPositionRate" -> positionRate = json.nextDouble();
					case "defaultColorRate" -> colorRate = json.nextDouble();
					case "performances" -> {
						json.beginArray();
						while (json.hasNext()) {
							agents.add(readAgent(json));
							if (agents.size() > ShowCodec.MAX_DRONES) {
								throw new IOException("it has too many drones");
							}
						}
						json.endArray();
					}
					default -> json.skipValue();
				}
			}
			json.endObject();
		}
		if (agents.isEmpty()) {
			throw new IOException("the VVIZ file has no drones (\"performances\")");
		}
		if (options.fps() > 0) {
			positionRate = colorRate = options.fps();
		}
		ShowOptions.Axes axes = options.axes() != null ? options.axes() : ShowOptions.Axes.Y_UP_Z_AWAY;
		boolean deltas = options.colorFrames().isEmpty() ? areDeltas(agents)
			: options.colorFrames().equals("delta");
		List<KeyTrack> tracks = new ArrayList<>();
		for (int d = 0; d < agents.size(); d++) {
			tracks.add(track(agents.get(d), d, positionRate, colorRate, axes, deltas));
			agents.set(d, null); // as big as the file itself
		}
		// Colors change on color frames, so sample on those when they're no finer than a game tick.
		double rate = Math.max(10, Math.min(20, colorRate > 0 ? colorRate : positionRate));
		double end = tracks.stream().mapToDouble(KeyTrack::end).max().orElse(0);
		return TrackSampler.sample(id, name, tracks, TrackSampler.uniform(tracks.size(), end, rate), options.scale());
	}

	/**
	 * Whether {@code frames} says when a color comes instead of how long it's held: then no drone's first color has any.
	 * If no color has, both mean the same.
	 */
	private static boolean areDeltas(List<Agent> agents) {
		boolean lengths = false;
		for (Agent agent : agents) {
			if (agent.light && agent.frames[0] > 0) {
				return false;
			}
			for (int i = 1; i < agent.colorCount; i++) {
				lengths |= agent.frames[i] > 1;
			}
		}
		return lengths;
	}

	private static Agent readAgent(JsonReader json) throws IOException {
		Agent agent = new Agent();
		json.beginObject();
		while (json.hasNext()) {
			switch (json.nextName()) {
				case "agentDescription" -> {
					json.beginObject();
					while (json.hasNext()) {
						switch (json.nextName()) {
							case "homeX" -> agent.homeX = json.nextDouble();
							case "homeY" -> agent.homeY = json.nextDouble();
							case "homeZ" -> agent.homeZ = json.nextDouble();
							case "agentTraversal" -> readSteps(json, agent);
							default -> json.skipValue();
						}
					}
					json.endObject();
				}
				case "payloadDescription" -> {
					json.beginArray();
					while (json.hasNext()) {
						readPayload(json, agent);
					}
					json.endArray();
				}
				default -> json.skipValue();
			}
		}
		json.endObject();
		return agent;
	}

	private static void readSteps(JsonReader json, Agent agent) throws IOException {
		json.beginArray();
		while (json.hasNext()) {
			double dx = 0, dy = 0, dz = 0, dt = Double.NaN;
			json.beginObject();
			while (json.hasNext()) {
				switch (json.nextName()) {
					case "dx" -> dx = json.nextDouble();
					case "dy" -> dy = json.nextDouble();
					case "dz" -> dz = json.nextDouble();
					case "dt" -> dt = json.nextDouble();
					default -> json.skipValue();
				}
			}
			json.endObject();
			agent.step(dx, dy, dz, dt);
		}
		json.endArray();
	}

	private static void readPayload(JsonReader json, Agent agent) throws IOException {
		String type = "";
		int before = agent.colorCount;
		json.beginObject();
		while (json.hasNext()) {
			switch (json.nextName()) {
				case "type" -> type = json.nextString();
				case "payloadActions" -> {
					json.beginArray();
					while (json.hasNext()) {
						double r = 0, g = 0, b = 0, w = 0, frames = Double.NaN;
						json.beginObject();
						while (json.hasNext()) {
							switch (json.nextName()) {
								case "r" -> r = json.nextDouble();
								case "g" -> g = json.nextDouble();
								case "b" -> b = json.nextDouble();
								case "w" -> w = json.nextDouble();
								case "frames" -> frames = json.nextDouble();
								default -> json.skipValue();
							}
						}
						json.endObject();
						agent.color(CsvImporter.rgb(r + w, g + w, b + w), frames);
					}
					json.endArray();
				}
				default -> json.skipValue();
			}
		}
		json.endObject();
		if (!type.equalsIgnoreCase("light") || agent.light) {
			agent.colorCount = before; // pyro and other payloads, or a second light
		} else {
			agent.light = agent.colorCount > 0;
		}
	}

	private static KeyTrack track(Agent agent, int index, double positionRate, double colorRate, ShowOptions.Axes axes, boolean deltas)
		throws IOException {
		double[] times = new double[agent.stepCount + 1];
		float[] xyz = new float[times.length * 3];
		double x = agent.homeX, y = agent.homeY, z = agent.homeZ, t = 0;
		axes.toShow(x, y, z, xyz, 0);
		int n = 1;
		for (int i = 0; i < agent.stepCount; i++) {
			double dt = agent.steps[i * 4 + 3];
			if (Double.isNaN(dt)) {
				if (!(positionRate > 0)) {
					throw new IOException("the VVIZ file has no defaultPositionRate, so its timing isn't known (set the \"fps\" option)");
				}
				dt = 1 / positionRate;
			}
			if (dt < 0) {
				throw new IOException("drone " + index + " goes back in time (a negative dt)");
			}
			t += dt;
			x += agent.steps[i * 4];
			y += agent.steps[i * 4 + 1];
			z += agent.steps[i * 4 + 2];
			if (dt == 0) {
				n--; // a correction at the same moment
			}
			times[n] = t;
			axes.toShow(x, y, z, xyz, n * 3);
			n++;
		}
		agent.steps = null;
		if (!agent.light) {
			return new KeyTrack(Arrays.copyOf(times, n), Arrays.copyOf(xyz, n * 3), new double[] {0}, new int[] {0xFFFFFF}, false);
		}
		if (!(colorRate > 0)) {
			throw new IOException("the VVIZ file has no defaultColorRate, so its light timing isn't known (set the \"fps\" option)");
		}
		// Held: each color starts when the previous one's frames are over. Deltas: each color is reached after its own frames.
		double[] colorTimes = new double[agent.colorCount];
		int[] colors = new int[agent.colorCount];
		double frame = 0;
		int c = 0;
		for (int i = 0; i < agent.colorCount; i++) {
			double frames = Double.isNaN(agent.frames[i]) ? 1 : Math.max(0, agent.frames[i]);
			if (deltas && i > 0) {
				frame += frames;
			}
			double at = frame / colorRate;
			if (c > 0 && at <= colorTimes[c - 1]) {
				c--; // no time passed: the later color counts
			}
			colorTimes[c] = at;
			colors[c++] = agent.colors[i];
			if (!deltas) {
				frame += frames;
			}
		}
		return new KeyTrack(Arrays.copyOf(times, n), Arrays.copyOf(xyz, n * 3), Arrays.copyOf(colorTimes, c), Arrays.copyOf(colors, c), deltas);
	}
}
