package com.droneshow.show;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What a show's file doesn't say, from an optional {@code <show>.options.json} next to it:
 * <ul>
 * <li>{@code name}, {@code credit}, {@code music}, {@code view_distance}: as in a .dshow file.</li>
 * <li>{@code scale} (blocks per meter) and {@code rotate} (degrees, counterclockwise seen from above).</li>
 * <li>{@code fps}: frames per second, for files that count frames.</li>
 * <li>{@code time_unit}: {@code "s"} or {@code "ms"}, for CSV time columns that don't say.</li>
 * <li>{@code axes}: which way a CSV's or VVIZ's x, y and z point (see {@link Axes}).</li>
 * <li>{@code color_frames}: {@code "hold"} or {@code "delta"}, what {@code frames} means in a VVIZ file, if the mod can't tell.</li>
 * <li>{@code include}: a regular expression for the names of the objects that are drones, in 3D programs' files.</li>
 * <li>{@code color}: where a Blender file's drones have their color: {@code "viewport"}, {@code "object"},
 * {@code "emission"}, {@code "base"}, {@code "light"} or {@code "white"}.</li>
 * </ul>
 */
record ShowOptions(String name, String credit, String music, double viewDistance, double scale, double rotate, double fps,
				   String timeUnit, Axes axes, String colorFrames, String include, String color) {
	static final ShowOptions NONE = new ShowOptions("", "", "", 0, 1, 0, 0, "", null, "", "", "");
	/** The file's name ending, next to the show. */
	static final String SUFFIX = ".options.json";

	/** Which way a file's x, y and z point. */
	enum Axes {
		/** Z up, the audience on -Y: Blender, Skybrush, most drone software. */
		Z_UP,
		/** Y up, Z toward the audience. */
		Y_UP,
		/** Y up, Z away from the audience: VVIZ, Unity. */
		Y_UP_Z_AWAY,
		/** North, east, down, as PX4 and MAVSDK use; the audience is to the east. */
		NED;

		void toShow(double x, double y, double z, float[] out, int at) {
			switch (this) {
				case Z_UP -> set(out, at, x, z, -y);
				case Y_UP -> set(out, at, x, y, z);
				case Y_UP_Z_AWAY -> set(out, at, x, y, -z);
				case NED -> set(out, at, x, -z, y);
			}
		}

		private static void set(float[] out, int at, double x, double y, double z) {
			out[at] = (float) x;
			out[at + 1] = (float) y;
			out[at + 2] = (float) z;
		}
	}

	static ShowOptions parse(byte[] json) throws IOException {
		JsonObject object;
		try {
			object = JsonParser.parseString(new String(json, StandardCharsets.UTF_8)).getAsJsonObject();
			String name = "", credit = "", music = "", timeUnit = "", include = "", color = "", colorFrames = "";
			double viewDistance = 0, scale = 1, rotate = 0, fps = 0;
			Axes axes = null;
			for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
				JsonElement v = entry.getValue();
				switch (entry.getKey()) {
					case "name" -> name = v.getAsString();
					case "credit" -> credit = v.getAsString();
					case "music" -> music = v.getAsString();
					case "view_distance" -> viewDistance = positive(entry);
					case "scale" -> scale = positive(entry);
					case "rotate" -> {
						rotate = v.getAsDouble();
						if (!Double.isFinite(rotate)) {
							throw new IOException("the option \"rotate\" has to be a number");
						}
					}
					case "fps" -> fps = positive(entry);
					case "time_unit" -> timeUnit = oneOf(entry, "s", "ms");
					case "axes" -> axes = Axes.valueOf(oneOf(entry, "z_up", "y_up", "y_up_z_away", "ned").toUpperCase(Locale.ROOT));
					case "color_frames" -> colorFrames = oneOf(entry, "hold", "delta");
					case "include" -> include = v.getAsString();
					case "color" -> color = oneOf(entry, "viewport", "object", "emission", "base", "light", "white");
					default -> throw new IOException("unknown option \"" + entry.getKey() + "\" in its options file (options: name, credit, "
						+ "music, view_distance, scale, rotate, fps, time_unit, axes, color_frames, include, color)");
				}
			}
			return new ShowOptions(name, credit, music, viewDistance, scale, rotate, fps, timeUnit, axes, colorFrames, include, color);
		} catch (RuntimeException e) {
			throw new IOException("its options file isn't valid: " + e.getMessage(), e);
		}
	}

	private static double positive(Map.Entry<String, JsonElement> entry) throws IOException {
		double v = entry.getValue().getAsDouble();
		if (!(v > 0) || v > 1e6) {
			throw new IOException("the option \"" + entry.getKey() + "\" has to be a number above 0 and up to a million");
		}
		return v;
	}

	private static String oneOf(Map.Entry<String, JsonElement> entry, String... choices) throws IOException {
		String v = entry.getValue().getAsString();
		if (!List.of(choices).contains(v)) {
			throw new IOException("the option \"" + entry.getKey() + "\" has to be one of " + String.join(", ", choices));
		}
		return v;
	}

	/** {@code show} with these options' name, credit, music, distance, size and direction. */
	DroneShow apply(DroneShow show) {
		List<float[]> positions = show.positions();
		float[] center = show.center();
		double c = Math.cos(Math.toRadians(this.rotate)) * this.scale, s = Math.sin(Math.toRadians(this.rotate)) * this.scale;
		if (this.scale != 1 || this.rotate != 0) {
			positions = new ArrayList<>(positions.size());
			for (float[] p : show.positions()) {
				float[] q = new float[p.length];
				for (int i = 0; i < p.length; i += 3) {
					q[i] = (float) (p[i] * c + p[i + 2] * s);
					q[i + 1] = (float) (p[i + 1] * this.scale);
					q[i + 2] = (float) (-p[i] * s + p[i + 2] * c);
				}
				positions.add(q);
			}
			if (center != null) {
				center = new float[] {(float) (center[0] * c + center[1] * s), (float) (-center[0] * s + center[1] * c)};
			}
		}
		return new DroneShow(show.id(), this.name.isEmpty() ? show.name() : this.name,
			this.credit.isEmpty() ? show.credit() : this.credit, show.times(), show.ease(), show.blendColors(), positions, show.colors(),
			(float) (show.spacing() * this.scale), (float) (this.viewDistance > 0 ? this.viewDistance : show.viewDistance() * this.scale),
			this.music.isEmpty() ? show.music() : this.music, center);
	}
}
