package com.droneshow.show;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Reads shows saved as tables, one file per drone or all drones in one file with a drone column. With a header row,
 * columns are found by name in any order: a time ({@code Time [msec]}, {@code t}) or frame, {@code x y z}, colors
 * ({@code Red Green Blue}, {@code ledr ledg ledb}, or one {@code #RRGGBB} column), and optionally a drone. Without one,
 * the layouts other software writes are recognized by their shape:
 * <ul>
 * <li>Skybrush: {@code time (ms), x, y, z[, r, g, b]}</li>
 * <li>Vimdrones raw data: {@code frame x y z r g b}, at the Blender scene's rate (24 a second unless set)</li>
 * <li>clever-show: the animation's name on the first line, then {@code frame, x, y, z, yaw, r, g, b}, 10 a second</li>
 * </ul>
 * Commas, semicolons, tabs and spaces all work as separators. Positions are meters with Z up and the audience on -Y,
 * except that PX4-style {@code px py pz} files that count height downward are read as north, east, down.
 */
final class CsvImporter {
	private static final double DEFAULT_FPS = 24, CLEVER_SHOW_FPS = 10;
	/** Faster than drones fly, in meters a second: tells whether a column of whole numbers is seconds or milliseconds. */
	private static final double TOO_FAST = 40;
	/** Time steps shorter than this are never milliseconds. */
	private static final double SHORTEST_MS = 10;

	private CsvImporter() {
	}

	private enum Clock {
		SECONDS(1), MILLISECONDS(1e-3), MICROSECONDS(1e-6), MINUTES(60), FRAMES(0),
		/** A time without a unit, and the first column of a file without a header: its values have to tell. */
		UNSAID(0), FIRST_COLUMN(0);

		final double seconds;

		Clock(double seconds) {
			this.seconds = seconds;
		}
	}

	/** Which column is which (-1: none), and {@code meters} in the positions' unit. */
	private record Layout(Clock clock, int columns, int time, int drone, int x, int y, int z, int r, int g, int b, int w, int hex,
						  double meters, boolean px, boolean ned) {
		int width() {
			int width = 0;
			for (int column : new int[] {this.time, this.drone, this.x, this.y, this.z, this.r, this.g, this.b, this.w, this.hex}) {
				width = Math.max(width, column + 1);
			}
			return width;
		}

		boolean colors() {
			return this.r >= 0 || this.hex >= 0;
		}
	}

	/** One drone's rows. */
	private static final class Rows {
		final String name;
		final Layout layout;
		double[] times = new double[16];
		float[] values = new float[6 * 16]; // x, y, z, r, g, b
		int count;

		Rows(String name, Layout layout) {
			this.name = name;
			this.layout = layout;
		}

		void add(double t, double x, double y, double z, double r, double g, double b) {
			if (this.count == this.times.length) {
				this.times = Arrays.copyOf(this.times, this.count * 2);
				this.values = Arrays.copyOf(this.values, this.count * 12);
			}
			this.times[this.count] = t;
			float[] v = this.values;
			int i = this.count++ * 6;
			v[i] = (float) x;
			v[i + 1] = (float) y;
			v[i + 2] = (float) z;
			v[i + 3] = (float) r;
			v[i + 4] = (float) g;
			v[i + 5] = (float) b;
		}
	}

	/** What the values of a show's time columns look like, for those whose unit has to be guessed. */
	private static final class Times {
		boolean whole = true, points;
		double step = Double.MAX_VALUE, speed;

		void look(List<Rows> drones, Clock clock) {
			for (Rows rows : drones) {
				if (rows.layout.clock != clock) {
					continue;
				}
				for (int i = 0; i < rows.count; i++) {
					this.whole &= rows.times[i] == Math.rint(rows.times[i]);
					double dt = i == 0 ? 0 : rows.times[i] - rows.times[i - 1];
					if (dt > 0) {
						this.step = Math.min(this.step, dt);
						int a = i * 6 - 6, b = i * 6;
						float[] v = rows.values;
						double distance = Math.hypot(Math.hypot(v[b] - v[a], v[b + 1] - v[a + 1]), v[b + 2] - v[a + 2]);
						this.speed = Math.max(this.speed, distance / dt);
					}
				}
			}
		}

		/** Whether these are milliseconds rather than seconds: no drone would be too fast then. */
		boolean milliseconds() {
			return this.whole && this.step >= SHORTEST_MS && this.step < Double.MAX_VALUE && this.speed * 1000 <= TOO_FAST;
		}
	}

	static DroneShow load(String id, Map<String, byte[]> files, ShowOptions options) throws IOException {
		List<Rows> drones = new ArrayList<>();
		IOException notATable = null;
		boolean points = false;
		for (String file : List.copyOf(files.keySet())) {
			Reader reader = new Reader(file, files.remove(file), options);
			try {
				drones.addAll(reader.read());
				points |= reader.points;
			} catch (NotATable e) {
				notATable = e; // a list of drones or the like, next to the drones' files
			}
		}
		if (drones.isEmpty()) {
			throw notATable != null ? notATable : new IOException("the files have no rows of positions");
		}
		Map<Clock, Double> seconds = seconds(drones, options, points);
		double start = Double.MAX_VALUE, brightest = 0, lowest = 0, highest = 0;
		boolean fractions = false;
		for (Rows rows : drones) {
			double unit = seconds.get(rows.layout.clock);
			for (int i = 0; i < rows.count; i++) {
				rows.times[i] *= unit;
				start = Math.min(start, rows.times[i]);
				if (rows.layout.colors()) {
					for (int c = 3; c < 6; c++) {
						float v = rows.values[i * 6 + c];
						brightest = Math.max(brightest, v);
						fractions |= v != Math.rint(v);
					}
				}
				if (rows.layout.px) {
					lowest = Math.min(lowest, rows.values[i * 6 + 2]);
					highest = Math.max(highest, rows.values[i * 6 + 2]);
				}
			}
		}
		// Colors from 0 to 1, or a bit more if the light is meant to bloom.
		double colorScale = brightest <= 1 || fractions && brightest <= 4 ? 255 : 1;
		boolean down = -lowest > highest;
		List<KeyTrack> tracks = new ArrayList<>();
		boolean together = true;
		double spacing = 0;
		for (int d = 0; d < drones.size(); d++) {
			Rows rows = drones.get(d);
			ShowOptions.Axes axes = options.axes() != null ? options.axes()
				: rows.layout.ned || down && rows.layout.px ? ShowOptions.Axes.NED : ShowOptions.Axes.Z_UP;
			KeyTrack track = track(rows, start, rows.layout.colors() ? colorScale : 1, axes);
			tracks.add(track);
			together &= Arrays.equals(track.times(), tracks.getFirst().times());
			if (track.times().length > 1) {
				spacing = Math.max(spacing, (track.times().length - 1) / track.end());
			}
			drones.set(d, null); // as big as the file itself
		}
		// Usually every drone has a row for the same moments, and those are the show's keys.
		double[] times = together ? TrackSampler.thin(tracks.size(), tracks.getFirst().times()) : TrackSampler.uniform(tracks.size(),
			tracks.stream().mapToDouble(KeyTrack::end).max().orElse(0), Math.max(10, Math.min(20, spacing)));
		return TrackSampler.sample(id, id, tracks, times, options.scale());
	}

	/** How many seconds one of each clock's units is, the same for all the files. */
	private static Map<Clock, Double> seconds(List<Rows> drones, ShowOptions options, boolean points) {
		Map<Clock, Double> out = new HashMap<>();
		for (Clock clock : Clock.values()) {
			out.put(clock, clock.seconds);
		}
		boolean cleverShow = drones.stream().anyMatch(d -> d.layout.clock == Clock.FIRST_COLUMN && d.layout.columns == 8);
		double frame = 1 / (options.fps() > 0 ? options.fps() : cleverShow ? CLEVER_SHOW_FPS : DEFAULT_FPS);
		Double given = options.timeUnit().equals("ms") ? Double.valueOf(1e-3) : options.timeUnit().equals("s") ? Double.valueOf(1) : null;
		Times unsaid = new Times(), first = new Times();
		unsaid.look(drones, Clock.UNSAID);
		first.look(drones, Clock.FIRST_COLUMN);
		out.put(Clock.FRAMES, frame);
		out.put(Clock.UNSAID, unsaid.milliseconds() ? 1e-3 : 1);
		double guess = !first.whole ? 1 : points ? first.milliseconds() ? 1e-3 : 1
			: first.step < SHORTEST_MS || cleverShow ? frame : 1e-3;
		out.put(Clock.FIRST_COLUMN, options.fps() > 0 ? frame : guess);
		if (given != null) {
			for (Clock clock : Clock.values()) {
				if (clock != Clock.FRAMES) {
					out.put(clock, given);
				}
			}
		}
		return out;
	}

	private static KeyTrack track(Rows rows, double start, double colorScale, ShowOptions.Axes axes) throws IOException {
		double[] times = new double[rows.count];
		float[] xyz = new float[rows.count * 3];
		int[] colors = new int[rows.count];
		int n = 0, jumps = 0;
		double meters = rows.layout.meters;
		float[] v = rows.values;
		for (int row = 0; row < rows.count; row++) {
			int i = row * 6;
			double t = rows.times[row] - start;
			if (n > 0 && t <= times[n - 1]) {
				if (t < times[n - 1]) {
					throw new IOException(String.format(Locale.ROOT, "%s goes back in time after %.3f s", rows.name, times[n - 1]));
				}
				n--; // two rows for the same moment: the later one counts
				if (Math.abs(v[i] - v[i - 6]) + Math.abs(v[i + 1] - v[i - 5]) + Math.abs(v[i + 2] - v[i - 4]) > 0.05 / meters
					&& ++jumps > Math.max(2, rows.count / 20)) {
					throw new IOException(rows.name + " is in several places at the same time. If the file has several drones, name the "
						+ "column that says which is which \"drone\"");
				}
			}
			times[n] = t;
			axes.toShow(v[i] * meters, v[i + 1] * meters, v[i + 2] * meters, xyz, n * 3);
			colors[n] = rgb(v[i + 3] * colorScale, v[i + 4] * colorScale, v[i + 5] * colorScale);
			n++;
		}
		times = Arrays.copyOf(times, n);
		return new KeyTrack(times, Arrays.copyOf(xyz, n * 3), times, Arrays.copyOf(colors, n), true);
	}

	static int rgb(double r, double g, double b) {
		return channel(r) << 16 | channel(g) << 8 | channel(b);
	}

	private static int channel(double v) {
		return (int) Math.round(Math.clamp(v, 0.0, 255.0));
	}

	private static final class NotATable extends IOException {
		NotATable(String message) {
			super(message);
		}
	}

	/** A column's name and unit: {@code Time [msec]} and {@code pos_x_m} have both. */
	private record Column(String name, String unit) {
		private static final Set<String> UNITS = Set.of("ms", "msec", "millis", "milliseconds", "us", "usec", "s", "sec", "secs", "seconds",
			"min", "minutes", "m", "meters", "metres", "meter", "cm", "mm", "ft", "feet", "frame", "frames");

		static Column of(String cell) {
			String text = cell.length() > 64 ? cell.substring(0, 64) : cell;
			text = text.toLowerCase(Locale.ROOT).replace('µ', 'u');
			String unit = "";
			int open = Math.max(text.indexOf('['), text.indexOf('('));
			if (open > 0) {
				int close = Math.max(text.indexOf(']', open), text.indexOf(')', open));
				unit = text.substring(open + 1, close < 0 ? text.length() : close).strip();
				text = text.substring(0, open);
			}
			List<String> words = new ArrayList<>();
			for (String word : text.split("[^a-z0-9]+")) {
				if (!word.isEmpty()) {
					words.add(word);
				}
			}
			if (Set.of("x", "y", "z").contains(unit)) { // position[x]
				words.add(unit);
				unit = "";
			} else if (unit.isEmpty() && words.size() > 1 && UNITS.contains(words.getLast())) {
				unit = words.removeLast();
			}
			return new Column(String.join("", words), unit);
		}

		@Nullable
		Clock clock() {
			return switch (this.unit) {
				case "ms", "msec", "millis", "milliseconds", "msecs", "millisecond" -> Clock.MILLISECONDS;
				case "us", "usec", "microseconds" -> Clock.MICROSECONDS;
				case "s", "sec", "secs", "seconds", "second" -> Clock.SECONDS;
				case "min", "minutes" -> Clock.MINUTES;
				case "frame", "frames" -> Clock.FRAMES;
				default -> null;
			};
		}

		double meters() {
			return switch (this.unit) {
				case "cm", "centimeters" -> 0.01;
				case "mm", "millimeters" -> 0.001;
				case "ft", "feet" -> 0.3048;
				default -> 1;
			};
		}
	}

	/** Reads one file. */
	private static final class Reader {
		private static final Set<String> DRONE = Set.of("drone", "droneid", "dronename", "dronenumber", "droneno", "droneindex", "droneidx",
			"dronenum", "uav", "uavid", "uavname", "agent", "agentid", "agentname", "vehicle", "vehicleid", "vehiclename", "copter", "copterid",
			"coptername", "quad", "quadid", "robot", "robotid", "object", "objectid", "objectname", "objname", "obj", "actor", "actorname");
		/** Columns that may say which drone a row is for, if nothing else does. */
		private static final Set<String> MAYBE_DRONE = Set.of("id", "name", "index", "idx", "number", "no", "nr", "ptnum", "point", "label");
		private final String file;
		private final Lines lines;
		private final ShowOptions options;
		/** Whether times are written with a decimal point, even if they're whole. */
		boolean points;

		Reader(String file, byte[] bytes, ShowOptions options) {
			this.file = file;
			this.lines = new Lines(bytes);
			this.options = options;
		}

		List<Rows> read() throws IOException {
			// The first line may be a header or (clever-show) the animation's name.
			String[] cells = this.lines.next();
			Layout layout = null;
			if (cells != null && !isNumber(cells[0]) || cells != null && cells.length > 1 && !isNumber(cells[1])) {
				String title = this.lines.text();
				layout = recognized(cells) >= 2 ? this.header(cells) : null;
				String[] second = this.lines.next();
				if (second == null) {
					return List.of();
				}
				if (layout == null && isNumber(second[0]) && this.lines.split(title).length == second.length) {
					this.header(cells); // says which columns it couldn't find
				}
				if (layout == null && !isNumber(second[0])) {
					layout = this.header(second); // a title line, then the header
					second = this.lines.next();
				}
				cells = second;
			}
			if (cells == null) {
				return List.of();
			}
			if (layout == null) {
				layout = this.shape(cells.length);
			}
			Map<String, Rows> drones = new HashMap<>();
			for (; cells != null; cells = this.lines.next()) {
				this.row(layout, cells, drones);
			}
			List<Rows> out = new ArrayList<>(drones.values());
			out.sort((a, b) -> ShowImporter.naturalOrder(a.name, b.name));
			return out;
		}

		private void row(Layout layout, String[] cells, Map<String, Rows> drones) throws IOException {
			if (cells.length < layout.width() || cells.length > layout.columns) {
				throw new IOException(this.file + ", line " + this.lines.number + ": expected " + layout.columns + " columns, found " + cells.length);
			}
			String key = layout.drone < 0 ? "" : cells[layout.drone];
			Rows rows = drones.get(key);
			if (rows == null) {
				rows = new Rows(layout.drone < 0 ? this.file : this.file + " drone " + key, layout);
				drones.put(key, rows);
				if (drones.size() > ShowCodec.MAX_DRONES) {
					throw new IOException(this.file + " has too many drones");
				}
			}
			double r = 255, g = 255, b = 255;
			if (layout.hex >= 0) {
				int color = this.hex(cells[layout.hex]);
				r = color >> 16 & 0xFF;
				g = color >> 8 & 0xFF;
				b = color & 0xFF;
			} else if (layout.r >= 0) {
				double white = layout.w < 0 ? 0 : this.number(cells, layout.w);
				r = this.number(cells, layout.r) + white;
				g = this.number(cells, layout.g) + white;
				b = this.number(cells, layout.b) + white;
			}
			this.points |= cells[layout.time].indexOf('.') >= 0;
			rows.add(this.number(cells, layout.time), this.number(cells, layout.x), this.number(cells, layout.y), this.number(cells, layout.z), r, g, b);
		}

		/** The layout of a file with no header, from how many columns it has. */
		private Layout shape(int columns) throws IOException {
			return switch (columns) {
				case 4 -> new Layout(Clock.FIRST_COLUMN, 4, 0, -1, 1, 2, 3, -1, -1, -1, -1, -1, 1, false, false);
				case 7 -> new Layout(Clock.FIRST_COLUMN, 7, 0, -1, 1, 2, 3, 4, 5, 6, -1, -1, 1, false, false);
				case 8 -> new Layout(Clock.FIRST_COLUMN, 8, 0, -1, 1, 2, 3, 5, 6, 7, -1, -1, 1, false, false);
				default -> throw new IOException(this.file + " has " + columns + " columns and no header, so it isn't clear what they are. "
					+ "Add a header row (time,x,y,z,r,g,b)");
			};
		}

		/** What a column is: {@code t}ime, {@code f}rame, {@code x}, {@code r}ed, {@code D}rone, {@code I} for maybe a drone... */
		private static char role(String name) {
			if (DRONE.contains(name)) {
				return 'D';
			}
			if (MAYBE_DRONE.contains(name)) {
				return 'I';
			}
			return switch (name) {
				case "time", "t", "timestamp", "times", "timesec", "timemsec", "timems", "seconds", "secs", "sec", "msec", "ms", "milliseconds",
					"epoch", "elapsed" -> 't';
				case "frame", "frames", "frameid", "framenumber", "framenum", "frameno", "frameindex" -> 'f';
				case "x", "posx", "positionx", "xpos", "xposition", "locx", "locationx", "coordx", "xcoord", "translatex" -> 'x';
				case "y", "posy", "positiony", "ypos", "yposition", "locy", "locationy", "coordy", "ycoord", "translatey" -> 'y';
				case "z", "posz", "positionz", "zpos", "zposition", "locz", "locationz", "coordz", "zcoord", "translatez" -> 'z';
				case "px" -> 'X';
				case "py" -> 'Y';
				case "pz" -> 'Z';
				case "north", "n" -> 'n';
				case "east", "e" -> 'e';
				case "down", "d" -> 'd';
				case "r", "red", "ledr", "colorr", "rgbr", "colourr" -> 'r';
				case "g", "green", "ledg", "colorg", "rgbg", "colourg" -> 'g';
				case "b", "blue", "ledb", "colorb", "rgbb", "colourb" -> 'b';
				case "w", "white", "ledw", "colorw", "rgbw" -> 'w';
				case "hex", "color", "colour", "rgb", "colorhex", "hexcolor" -> 'h';
				default -> 0;
			};
		}

		/** How many of time, x, y and z a line names. */
		private static int recognized(String[] cells) {
			Set<Character> found = new HashSet<>();
			for (String cell : cells) {
				char role = role(Column.of(cell).name);
				if ("tfxyzXYZ".indexOf(role) >= 0 && role != 0) {
					found.add(role);
				}
			}
			return found.size();
		}

		private Layout header(String[] names) throws IOException {
			Map<Character, Integer> at = new HashMap<>();
			Column[] columns = new Column[names.length];
			List<Integer> maybe = new ArrayList<>();
			for (int i = 0; i < names.length; i++) {
				columns[i] = Column.of(names[i]);
				char role = role(columns[i].name);
				if (role == 'I') {
					maybe.add(i);
				} else if (role != 0 && at.putIfAbsent(role, i) != null && "xyzXYZ".indexOf(role) >= 0
					|| columns[i].name.matches("p?[xyz]\\d+")) {
					throw new IOException(this.file + " has several columns for " + columns[i].name.replaceAll("\\d", "")
						+ ". Save one file per drone, or one row per drone with a \"drone\" column");
				}
			}
			boolean px = !at.containsKey('x') && at.containsKey('X');
			boolean ned = !px && !at.containsKey('x') && at.containsKey('n') && at.containsKey('e') && at.containsKey('d');
			String xyz = px ? "XYZ" : ned ? "ned" : "xyz";
			int time = at.getOrDefault('t', at.getOrDefault('f', -1));
			int[] p = new int[3];
			List<String> missing = new ArrayList<>();
			if (time < 0) {
				missing.add("time");
			}
			for (int i = 0; i < 3; i++) {
				p[i] = at.getOrDefault(xyz.charAt(i), -1);
				if (p[i] < 0) {
					missing.add(String.valueOf("xyz".charAt(i)));
				}
			}
			if (!missing.isEmpty()) {
				String all = String.join(", ", names);
				String message = this.file + ": couldn't find a column for " + String.join(", ", missing) + " (its columns: "
					+ (all.length() > 200 ? all.substring(0, 200) + "..." : all) + ")";
				throw missing.containsAll(List.of("x", "y", "z")) ? new NotATable(message) : new IOException(message);
			}
			Clock clock = at.containsKey('t') ? columns[time].clock() : Clock.FRAMES;
			if (clock == null) {
				String name = columns[time].name;
				clock = name.endsWith("msec") || name.endsWith("ms") || name.startsWith("milli") ? Clock.MILLISECONDS
					: name.endsWith("sec") || name.endsWith("secs") || name.equals("seconds") ? Clock.SECONDS : Clock.UNSAID;
			}
			int r = at.getOrDefault('r', -1), g = at.getOrDefault('g', -1), b = at.getOrDefault('b', -1), hex = at.getOrDefault('h', -1);
			// A lone "b" or "g" can be anything; two of the three colors are a mistake.
			boolean colors = r >= 0 && g >= 0 && b >= 0;
			if (!colors && hex < 0 && (r >= 0 ? 1 : 0) + (g >= 0 ? 1 : 0) + (b >= 0 ? 1 : 0) == 2) {
				throw new IOException(this.file + " has only two of the colors red, green and blue");
			}
			int drone = at.getOrDefault('D', -1);
			if (drone < 0 && !maybe.isEmpty()) {
				drone = this.whichDrone(time, maybe);
			}
			return new Layout(clock, names.length, time, drone, p[0], p[1], p[2], colors ? r : -1, colors ? g : -1, colors ? b : -1,
				colors ? at.getOrDefault('w', -1) : -1, colors ? -1 : hex, columns[p[0]].meters(), px, ned);
		}

		/** Of the columns that may say which drone a row is for, the one that does: the first that splits rows of the same time. */
		private int whichDrone(int time, List<Integer> maybe) throws IOException {
			int at = this.lines.at, number = this.lines.number;
			Set<String> times = new HashSet<>();
			Map<Integer, Set<String>> values = new HashMap<>();
			boolean repeats = false;
			int rows = 0;
			for (String[] cells = this.lines.next(); cells != null; cells = this.lines.next(), rows++) {
				if (time < cells.length) {
					repeats |= !times.add(cells[time]);
				}
				for (int column : maybe) {
					if (column < cells.length) {
						values.computeIfAbsent(column, c -> new HashSet<>()).add(cells[column]);
					}
				}
			}
			this.lines.at = at;
			this.lines.number = number;
			for (int column : maybe) {
				int distinct = values.getOrDefault(column, Set.of()).size();
				if (repeats && distinct > 1 && distinct < rows) {
					return column;
				}
			}
			return -1;
		}

		private int hex(String cell) throws IOException {
			String digits = cell.startsWith("#") ? cell.substring(1) : cell.startsWith("0x") ? cell.substring(2) : cell;
			try {
				if (digits.length() != 6) {
					throw new NumberFormatException();
				}
				return Integer.parseInt(digits, 16);
			} catch (NumberFormatException e) {
				throw new IOException(this.file + ", line " + this.lines.number + ": \"" + brief(cell) + "\" isn't a #RRGGBB color", e);
			}
		}

		private double number(String[] cells, int column) throws IOException {
			try {
				String cell = cells[column];
				// Unless commas separate the cells, they're decimal points.
				double v = Double.parseDouble(this.lines.separator == ',' ? cell : cell.replace(',', '.'));
				if (Double.isNaN(v) || Math.abs(v) > Float.MAX_VALUE) {
					throw new NumberFormatException();
				}
				return v;
			} catch (NumberFormatException e) {
				throw new IOException(this.file + ", line " + this.lines.number + ": \"" + brief(cells[column]) + "\" isn't a number", e);
			}
		}
	}

	private static String brief(String cell) {
		return cell.length() > 40 ? cell.substring(0, 40) + "..." : cell;
	}

	private static boolean isNumber(String cell) {
		try {
			Double.parseDouble(cell.replace(',', '.'));
			return true;
		} catch (NumberFormatException e) {
			return false;
		}
	}

	/** A table's lines, split into cells. */
	private static final class Lines {
		private final String text;
		private final char end;
		private int at;
		/** The line the last row returned is on. */
		private int number;
		private String line = "";
		private char separator;
		private boolean started;

		Lines(byte[] bytes) {
			Charset charset = StandardCharsets.UTF_8;
			if (bytes.length >= 2 && ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE || (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF)) {
				charset = StandardCharsets.UTF_16;
			}
			String s = new String(bytes, charset);
			this.text = s.startsWith("﻿") ? s.substring(1) : s;
			this.end = this.text.indexOf('\n') < 0 && this.text.indexOf('\r') >= 0 ? '\r' : '\n';
		}

		/** The line {@link #next} returned last. */
		String text() {
			return this.line;
		}

		/** The next line with anything on it (comments don't count), or null at the end. */
		String @Nullable [] next() {
			while (this.at < this.text.length()) {
				int to = this.text.indexOf(this.end, this.at);
				if (to < 0) {
					to = this.text.length();
				}
				String found = this.text.substring(this.at, to);
				this.at = to + 1;
				this.number++;
				// Leading tabs are empty cells, but files aligned with spaces start with some.
				String bare = found.strip();
				if (bare.isEmpty() || bare.startsWith("//")) {
					continue;
				}
				if (!this.started && bare.matches("(?i)\"?sep=.\"?")) {
					continue; // Excel's way to say what separates the cells
				}
				if (bare.startsWith("#")) {
					String[] names = this.split(bare.substring(1).strip());
					if (this.started || Reader.recognized(names) < 2) {
						if (!this.started) {
							this.separator = 0;
						}
						continue;
					}
					bare = bare.substring(1).strip(); // a header, as NumPy writes them
				}
				String[] cells = this.split(bare);
				if (Arrays.stream(cells).allMatch(String::isEmpty)) {
					continue;
				}
				this.started = true;
				this.line = bare;
				return cells;
			}
			return null;
		}

		private String[] split(String line) {
			// A title line may have no separator, or spaces where the rest has commas: look again until one is certain.
			if (this.separator == 0 || this.separator == ' ') {
				this.separator = line.indexOf(';') >= 0 ? ';' : line.indexOf('\t') >= 0 ? '\t' : line.indexOf(',') >= 0 ? ',' : ' ';
			}
			List<String> cells = new ArrayList<>();
			StringBuilder cell = new StringBuilder();
			boolean quoted = false;
			for (int i = 0; i < line.length(); i++) {
				char c = line.charAt(i);
				if (c == '"') {
					if (quoted && i + 1 < line.length() && line.charAt(i + 1) == '"') {
						cell.append('"');
						i++;
					} else {
						quoted = !quoted;
					}
				} else if (!quoted && (this.separator == ' ' ? c == ' ' || c == '\t' : c == this.separator)) {
					if (this.separator != ' ' || !cell.isEmpty()) {
						cells.add(cell.toString().strip());
						cell.setLength(0);
					}
				} else {
					cell.append(c);
				}
			}
			cells.add(cell.toString().strip());
			while (cells.size() > 1 && cells.getLast().isEmpty()) {
				cells.removeLast(); // a separator at the end of every line
			}
			return cells.toArray(String[]::new);
		}
	}
}
