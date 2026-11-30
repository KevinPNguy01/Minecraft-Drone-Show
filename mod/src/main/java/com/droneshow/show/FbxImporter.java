package com.droneshow.show;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Reads animated scenes in Autodesk's FBX format, version 7, binary or text, as Blender, Maya, 3ds Max and Cinema 4D
 * write it. The objects' positions come from their own and their parents' translation, rotation and scaling curves, the
 * colors from the material (what it emits, or else its diffuse color) or the light.
 *
 * <p>A file can hold several takes (animation stacks), and Blender's, unless told otherwise, have one for each object
 * and each action, also actions of other objects. Then every object plays the take with its own action, see
 * {@link #chooseTakes}.
 *
 * <p>Not supported: additive layers and layers that aren't at full strength (the base layer plays alone), constraints,
 * repeating a curve outside of its keys, quaternion interpolation, tangent velocities, a light's intensity, the
 * spheric rotation order (read as XYZ), and drones made of one mesh's skin, morphs or instances.
 */
final class FbxImporter {
	private static final byte[] MAGIC = "Kaydara FBX Binary  \0\u001a\0".getBytes(StandardCharsets.ISO_8859_1);
	/** FBX's unit of time, in seconds. */
	private static final double TICK = 1 / 46186158000.0;
	/** Limits, so that a broken or malicious file can't fill the memory, the stack or the day. */
	private static final int MAX_DEPTH = 64;
	private static final int MAX_PARENTS = 256;
	private static final int MAX_LINKS = (int) Math.min(2_000_000, Runtime.getRuntime().maxMemory() / 1500);
	private static final double MAX_WORK = 1e9;
	private static final int MAX_NAME = 1000;
	private static final int MAX_VALUES = 16;
	private static final long MAX_KEPT = Math.min(512L << 20, Runtime.getRuntime().maxMemory() / 3);
	private static final long MAX_PARTS = Math.min(1L << 30, Runtime.getRuntime().maxMemory() / 3);
	private static final long MAX_UNPACKED = 2L << 30;
	/** The largest number that can still be meant, for values and positions. */
	private static final double MAX_NUMBER = 1e9;

	/** The parts of a file that are read. The rest is skipped. */
	private static final Set<String> SECTIONS = Set.of("GlobalSettings", "Documents", "Definitions", "Objects", "Connections");
	private static final Set<String> OBJECTS = Set.of("Model", "NodeAttribute", "Geometry", "Material", "AnimationStack", "AnimationLayer",
		"AnimationCurveNode", "AnimationCurve");
	private static final Set<String> CURVE_PARTS = Set.of("KeyTime", "KeyValueFloat", "KeyAttrFlags", "KeyAttrDataFloat", "KeyAttrRefCount");
	private static final String TRANSLATION = "Lcl Translation", ROTATION = "Lcl Rotation", SCALING = "Lcl Scaling";
	private static final String[] XYZ = {"d|X", "d|Y", "d|Z"};
	private static final double[] ZERO = {0, 0, 0}, ONE = {1, 1, 1};

	/** A part of the file: values (strings, longs, doubles and {@link Numbers}) and parts in it. */
	private static final class Node {
		final String name;
		Object[] values = {};
		List<Node> children = List.of();

		Node(String name) {
			this.name = name;
		}

		Node child(String name) {
			for (Node child : this.children) {
				if (child.name.equals(name)) {
					return child;
				}
			}
			return null;
		}

		String string(int i) {
			return i < this.values.length && this.values[i] instanceof String s ? s : "";
		}

		/** The whole number at {@code i}, or {@code or}. */
		long whole(int i, long or) {
			return i < this.values.length && this.values[i] instanceof Number n ? n.longValue() : or;
		}

		Numbers numbers(String name) {
			Node child = child(name);
			return child != null && child.values.length > 0 && child.values[0] instanceof Numbers n ? n : null;
		}

		/** The property called {@code name} in this object's Properties70, or null. */
		Node property(String name) {
			Node properties = child("Properties70");
			if (properties != null) {
				for (Node p : properties.children) {
					if (p.string(0).equals(name)) {
						return p;
					}
				}
			}
			return null;
		}
	}

	/** An array of numbers: where it is in a binary file, or the numbers from a text file. */
	private static final class Numbers {
		final int count;
		char type;
		int from;
		int length;
		boolean packed;
		double[] text;

		Numbers(int count) {
			this.count = count;
		}
	}

	/** An object's properties that one layer of a take animates: which curves, and the values where there is none. */
	private record Channels(Node[] curves, double[] values) {
		boolean animated() {
			return this.curves[0] != null || this.curves[1] != null || this.curves[2] != null;
		}
	}

	private record Stack(String name, Map<Long, Map<String, Channels>> targets) {
	}

	/** Splits a file into parts. */
	private abstract static class Reader {
		final byte[] bytes;
		final Map<String, String> names = new HashMap<>();
		/** About how much memory the parts take. */
		private long used;

		Reader(byte[] bytes) {
			this.bytes = bytes;
		}

		abstract Node read() throws IOException;

		/** Whether a part called {@code name} is needed. {@code path} are the parts it's in. */
		static boolean needed(Node[] path, int depth, String name) {
			if (depth == 1) {
				return SECTIONS.contains(name);
			}
			if (depth == 2) {
				return !path[1].name.equals("Objects") || OBJECTS.contains(name);
			}
			if (depth == 3 && path[1].name.equals("Objects")) {
				return switch (path[2].name) {
					case "Geometry" -> name.equals("Vertices");
					case "AnimationCurve" -> CURVE_PARTS.contains(name);
					default -> name.equals("Properties70");
				};
			}
			return true;
		}

		void use(long bytes) throws IOException {
			this.used += bytes;
			if (this.used > MAX_PARTS) {
				throw new IOException("the FBX file has more in it than fits into the memory");
			}
		}

		Node add(Node parent, String name) throws IOException {
			use(64);
			String known = this.names.putIfAbsent(name, name);
			Node node = new Node(known == null ? name : known);
			if (parent.children.isEmpty()) {
				parent.children = new ArrayList<>(2);
			}
			parent.children.add(node);
			return node;
		}
	}

	/** Reads binary files. */
	private static final class Binary extends Reader {
		private final ByteBuffer in;
		private final boolean wide;
		private final Node[] path = new Node[MAX_DEPTH + 1];

		Binary(byte[] bytes, boolean wide) {
			super(bytes);
			this.in = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
			this.wide = wide;
		}

		@Override
		Node read() throws IOException {
			Node root = new Node("");
			int at = MAGIC.length + 4;
			while (at >= 0) {
				at = part(root, at, this.bytes.length, 0);
			}
			return root;
		}

		/** Reads the part at {@code at} into {@code parent} and returns where it ends, -1 if it's the one that ends a list. */
		private int part(Node parent, int at, int limit, int depth) throws IOException {
			int head = this.wide ? 25 : 13;
			if (limit - at < head) {
				throw damaged("it's cut off");
			}
			long end = this.wide ? this.in.getLong(at) : this.in.getInt(at) & 0xFFFFFFFFL;
			long count = this.wide ? this.in.getLong(at + 8) : this.in.getInt(at + 4) & 0xFFFFFFFFL;
			long size = this.wide ? this.in.getLong(at + 16) : this.in.getInt(at + 8) & 0xFFFFFFFFL;
			int nameLength = this.bytes[at + head - 1] & 0xFF;
			if (end == 0) {
				return -1;
			}
			int from = at + head + nameLength;
			if (end < from || end > limit || size < 0 || size > end - from || count < 0 || count > size) {
				throw damaged("a part's size is wrong, or it's cut off");
			}
			if (depth >= MAX_DEPTH) {
				throw damaged("its parts are nested too deep");
			}
			String name = new String(this.bytes, at + head, nameLength, StandardCharsets.UTF_8);
			this.path[depth] = parent;
			if (!needed(this.path, depth + 1, name)) {
				return (int) end;
			}
			Node node = add(parent, name);
			int valuesEnd = from + (int) size;
			node.values = new Object[(int) Math.min(count, MAX_VALUES)];
			use(node.values.length * 28L);
			int p = from;
			for (int i = 0; i < node.values.length; i++) {
				p = value(node, i, p, valuesEnd);
			}
			int child = valuesEnd;
			while (child >= 0 && child < end) {
				child = part(node, child, (int) end, depth + 1);
			}
			return (int) end;
		}

		private int value(Node node, int i, int at, int limit) throws IOException {
			if (at >= limit) {
				throw damaged("a value is cut off");
			}
			char type = (char) this.bytes[at++];
			int size = switch (type) {
				case 'C', 'B', 'Z' -> 1;
				case 'Y' -> 2;
				case 'I', 'F', 'S', 'R' -> 4;
				case 'D', 'L' -> 8;
				case 'f', 'd', 'l', 'i', 'b', 'c' -> 12;
				default -> throw damaged("a value is of an unknown type");
			};
			if (limit - at < size) {
				throw damaged("a value is cut off");
			}
			node.values[i] = switch (type) {
				case 'C', 'B', 'Z' -> (long) this.bytes[at];
				case 'Y' -> (long) this.in.getShort(at);
				case 'I' -> (long) this.in.getInt(at);
				case 'L' -> this.in.getLong(at);
				case 'F' -> (double) this.in.getFloat(at);
				case 'D' -> this.in.getDouble(at);
				default -> null;
			};
			int end = at + size;
			if (type == 'S' || type == 'R') {
				int length = this.in.getInt(at);
				if (length < 0 || length > limit - end) {
					throw damaged("a text is cut off");
				}
				if (type == 'S') {
					use(length + 24L);
					node.values[i] = new String(this.bytes, end, length, StandardCharsets.UTF_8);
				}
				return end + length;
			}
			if (size == 12) {
				Numbers numbers = new Numbers(this.in.getInt(at));
				int encoding = this.in.getInt(at + 4);
				numbers.type = type;
				numbers.from = end;
				numbers.packed = encoding == 1;
				numbers.length = this.in.getInt(at + 8);
				if (numbers.count < 0 || numbers.length < 0 || numbers.length > limit - end || encoding != 0 && encoding != 1
					|| encoding == 0 && numbers.length != (long) numbers.count * bytesEach(type)) {
					throw damaged("an array's size is wrong");
				}
				node.values[i] = numbers;
				return end + numbers.length;
			}
			return end;
		}
	}

	/** Reads text files. */
	private static final class Text extends Reader {
		private final Node[] path = new Node[MAX_DEPTH + 1];
		private int at;

		Text(byte[] bytes) {
			super(bytes);
			this.at = bytes.length > 2 && bytes[0] == (byte) 0xEF && bytes[1] == (byte) 0xBB ? 3 : 0; // a byte order mark
		}

		@Override
		Node read() throws IOException {
			Node root = new Node("");
			parts(root, 0, true);
			return root;
		}

		/** The next byte that isn't a space or a comment, or -1. {@code lines}: whether line ends count as spaces. */
		private int peek(boolean lines) {
			while (this.at < this.bytes.length) {
				int c = this.bytes[this.at];
				if (c == ';') {
					while (this.at < this.bytes.length && this.bytes[this.at] != '\n') {
						this.at++;
					}
				} else if (c == ' ' || c == '\t' || c == '\r' || lines && c == '\n') {
					this.at++;
				} else {
					return c & 0xFF;
				}
			}
			return -1;
		}

		private static boolean ends(int c) {
			return c <= ' ' || c == ',' || c == '{' || c == '}' || c == ':' || c == ';' || c == '"';
		}

		private String word() {
			int from = this.at;
			while (this.at < this.bytes.length && !ends(this.bytes[this.at] & 0xFF)) {
				this.at++;
			}
			return new String(this.bytes, from, this.at - from, StandardCharsets.UTF_8);
		}

		private void parts(Node parent, int depth, boolean keep) throws IOException {
			if (depth >= MAX_DEPTH) {
				throw damaged("its parts are nested too deep");
			}
			this.path[depth] = parent;
			while (true) {
				int c = peek(true);
				if (c < 0 || c == '}') {
					if (c < 0 != (depth == 0)) {
						throw damaged(c < 0 ? "it's cut off" : "it has a bracket too many");
					}
					this.at++;
					return;
				}
				String name = word();
				if (name.isEmpty() || peek(false) != ':') {
					throw damaged("a part has no name");
				}
				this.at++;
				boolean kept = keep && needed(this.path, depth + 1, name);
				part(kept ? add(parent, name) : new Node(name), depth, kept);
			}
		}

		private void part(Node node, int depth, boolean keep) throws IOException {
			Object[] values = keep ? new Object[MAX_VALUES] : null;
			int count = 0;
			int array = -1;
			while (true) {
				int c = peek(false);
				if (c == '\n' || c == ',') {
					// A comma at the end of a line or the start of the next continues the values.
					c = peek(true);
					if (c != ',') {
						break;
					}
					this.at++;
					peek(true);
					continue;
				}
				if (c < 0 || c == '{' || c == '}') {
					break;
				}
				Object value;
				if (c == '"') {
					int from = ++this.at;
					while (this.at < this.bytes.length && this.bytes[this.at] != '"') {
						this.at++;
					}
					if (this.at >= this.bytes.length) {
						throw damaged("a text doesn't end");
					}
					if (keep) {
						use(this.at - from + 24L);
					}
					value = keep ? new String(this.bytes, from, this.at - from, StandardCharsets.UTF_8).replace("&quot;", "\"") : "";
					this.at++;
				} else {
					String word = word();
					if (word.isEmpty()) {
						throw damaged("a value is missing");
					}
					if (word.charAt(0) == '*') {
						try {
							array = Integer.parseInt(word.substring(1));
						} catch (NumberFormatException e) {
							throw damaged("an array's size is wrong");
						}
						break;
					}
					value = keep ? number(word) : "";
				}
				if (keep && count < MAX_VALUES) {
					values[count++] = value;
				}
			}
			if (keep) {
				node.values = Arrays.copyOf(values, count);
				use(count * 28L);
			}
			if (peek(array >= 0) == '{') {
				this.at++;
				if (array >= 0) {
					array(node, array, keep);
				} else {
					parts(node, depth + 1, keep);
				}
			} else if (array >= 0) {
				throw damaged("an array has no numbers");
			}
		}

		/** Reads an array's numbers, {@code a: 1,2,3} and the bracket after them. */
		private void array(Node node, int count, boolean keep) throws IOException {
			boolean store = keep && !node.name.equals("Vertices");
			double[] numbers = new double[store ? Math.clamp(count, 0, 64) : 0];
			int n = 0;
			if (peek(true) == 'a') {
				this.at++;
				if (peek(true) != ':') {
					throw damaged("an array has no numbers");
				}
				this.at++;
				for (int c = peek(true); c != '}'; c = peek(true)) {
					if (c == ',') {
						this.at++;
						continue;
					}
					String word = word();
					if (word.isEmpty()) {
						throw damaged("an array is cut off");
					}
					if (store && n < count) {
						if (n == numbers.length) {
							use(n * 8L);
							numbers = Arrays.copyOf(numbers, (int) Math.min(count, n * 2L));
						}
						numbers[n] = number(word) instanceof Number v ? v.doubleValue() : Double.NaN;
					}
					n++;
				}
			}
			if (peek(true) != '}' || n != count) {
				throw damaged("an array's size is wrong");
			}
			this.at++;
			if (keep) {
				Numbers array = new Numbers(count);
				array.text = numbers;
				node.values = new Object[] {array};
			}
		}

		private static Object number(String word) {
			char c = word.charAt(0);
			if (c >= '0' && c <= '9' || c == '-' || c == '+' || c == '.') {
				try {
					if (word.length() < 20 && word.indexOf('.') < 0 && word.indexOf('e') < 0 && word.indexOf('E') < 0) {
						return Long.parseLong(word);
					}
					return Double.parseDouble(word);
				} catch (NumberFormatException e) {
					return word;
				}
			}
			return word;
		}
	}

	/** A curve: keys, and how it goes from each to the next. Times are in seconds. */
	private static final class Curve {
		static final byte LINEAR = 0, HOLD = 1, HOLD_NEXT = 2, CUBIC = 3;
		double[] times;
		float[] values;
		/** Null if all linear. */
		byte[] modes;
		/** Null unless something is cubic. For each key: its slope to the right, the next key's to the left, and their weights. */
		float[] tangents;

		double start() {
			return this.times[0];
		}

		double end() {
			return this.times[this.times.length - 1];
		}

		/** The value at {@code t}, between keys {@code i} and {@code i + 1}. */
		double between(int i, double t) {
			double dt = this.times[i + 1] - this.times[i], f = (t - this.times[i]) / dt;
			double a = this.values[i], b = this.values[i + 1];
			switch (this.modes == null ? LINEAR : this.modes[i]) {
				case HOLD -> {
					return a;
				}
				case HOLD_NEXT -> {
					return b;
				}
				case CUBIC -> {
					double w1 = this.tangents[i * 4 + 2], w2 = this.tangents[i * 4 + 3];
					double p1 = a + this.tangents[i * 4] * w1 * dt, p2 = b - this.tangents[i * 4 + 1] * w2 * dt;
					double u = solve(w1, 1 - w2, f), v = 1 - u;
					return v * v * v * a + 3 * v * v * u * p1 + 3 * v * u * u * p2 + u * u * u * b;
				}
				default -> {
					return a + (b - a) * f;
				}
			}
		}

		/** Where on a Bézier curve from 0 to 1 with the handles {@code x1} and {@code x2} {@code x} is. */
		private static double solve(double x1, double x2, double x) {
			if (Math.abs(x1 - 1 / 3.0) < 1e-4 && Math.abs(x2 - 2 / 3.0) < 1e-4) {
				return x;
			}
			double lo = 0, hi = 1, u = x;
			for (int i = 0; i < 40; i++) {
				double v = 1 - u, off = 3 * v * v * u * x1 + 3 * v * u * u * x2 + u * u * u - x;
				if (Math.abs(off) < 1e-9) {
					break;
				}
				if (off < 0) {
					lo = u;
				} else {
					hi = u;
				}
				double next = u - off / (3 * v * v * x1 + 6 * v * u * (x2 - x1) + 3 * u * u * (1 - x2));
				u = next > lo && next < hi ? next : (lo + hi) / 2;
			}
			return u;
		}
	}

	/** A number that may change: a constant or a curve that's read at increasing times. */
	private static final class Value {
		private final Curve curve;
		private final double constant;
		private int at;

		Value(Curve curve, double constant) {
			this.curve = curve;
			this.constant = constant;
		}

		double at(double t) {
			Curve c = this.curve;
			if (c == null) {
				return this.constant;
			}
			if (this.at + 1 < c.times.length && c.times[this.at + 1] <= t) {
				this.at++;
			}
			if (t < c.times[this.at] || this.at + 1 < c.times.length && c.times[this.at + 1] <= t) {
				int found = Arrays.binarySearch(c.times, t);
				this.at = found >= 0 ? found : Math.max(0, -found - 2);
			}
			return t <= c.times[this.at] || this.at + 1 == c.times.length ? c.values[this.at] : c.between(this.at, t);
		}
	}

	/** Three numbers that may change, each with a curve or a constant. */
	private static final class Vector {
		final Curve[] curves = new Curve[3];
		final double[] constants;

		Vector(double[] constants) {
			this.constants = constants.clone();
		}

		boolean animated() {
			return this.curves[0] != null || this.curves[1] != null || this.curves[2] != null;
		}

		Value[] read() {
			Value[] out = new Value[3];
			for (int i = 0; i < 3; i++) {
				out[i] = new Value(this.curves[i], this.constants[i]);
			}
			return out;
		}

		static void at(Value[] values, double t, double[] out) {
			for (int i = 0; i < 3; i++) {
				out[i] = values[i].at(t);
			}
		}
	}

	/** An object's place relative to its parent: T * Roff * Rp * Rpre * R * Rpost^-1 * Rp^-1 * Soff * Sp * S * Sp^-1. */
	private static final class Local {
		Vector translation, rotation, scaling;
		/** Roff + Rp, Soff + Sp - Rp and -Sp. */
		final double[] before = new double[3], middle = new double[3], after = new double[3];
		double[] pre, post;
		int order;
		/** How this passes its parent's rotation and scaling on: 0 RrSs, 1 RSrs, 2 Rrs. */
		int inherit;
	}

	/** A local transform being played. */
	private static final class Link {
		final Local local;
		final Value[] translation, rotation, scaling;
		final boolean still;
		final double[] move = new double[3], angles = new double[3], scale = new double[3];
		/** Rpre * R * Rpost^-1. */
		final double[] turn = new double[9];
		private final double[] matrix = new double[9];
		private double time = Double.NaN;

		Link(Local local) {
			this.local = local;
			this.translation = local.translation.read();
			this.rotation = local.rotation.read();
			this.scaling = local.scaling.read();
			this.still = !local.translation.animated() && !local.rotation.animated() && !local.scaling.animated();
		}

		void play(double t) {
			if (t == this.time || this.still && !Double.isNaN(this.time)) {
				return;
			}
			Local l = this.local;
			boolean first = Double.isNaN(this.time);
			this.time = t;
			Vector.at(this.translation, t, this.move);
			Vector.at(this.scaling, t, this.scale);
			if (first || l.rotation.animated()) {
				Vector.at(this.rotation, t, this.angles);
				rotation(this.angles, l.order, this.matrix);
				if (l.pre != null) {
					multiply(l.pre, this.matrix, this.turn);
					System.arraycopy(this.turn, 0, this.matrix, 0, 9);
				}
				if (l.post != null) {
					multiply(this.matrix, l.post, this.turn);
				} else {
					System.arraycopy(this.matrix, 0, this.turn, 0, 9);
				}
			}
		}

		/** Brings the point {@code p} from this object's space into its parent's. */
		void apply(double[] p) {
			Local l = this.local;
			double x = (p[0] + l.after[0]) * this.scale[0] + l.middle[0];
			double y = (p[1] + l.after[1]) * this.scale[1] + l.middle[1];
			double z = (p[2] + l.after[2]) * this.scale[2] + l.middle[2];
			double[] m = this.turn;
			p[0] = m[0] * x + m[1] * y + m[2] * z + l.before[0] + this.move[0];
			p[1] = m[3] * x + m[4] * y + m[5] * z + l.before[1] + this.move[1];
			p[2] = m[6] * x + m[7] * y + m[8] * z + l.before[2] + this.move[2];
		}
	}

	/** Which way the file's axes point and how long its units are. */
	private record Space(int right, int up, int front, double rightSign, double upSign, double frontSign) {
	}

	/** A color that may change: RGB, and what it's multiplied by. */
	private record Light(Vector color, Curve factorCurve, double factor) {
	}

	/** What a {@link Scene.Node} plays. */
	private static final class Flight implements Track {
		/** The object and its parents, from the object up. */
		private final Link[] links;
		private final boolean plain;
		private final Space space;
		private final Value[] color;
		private final Value factor;
		private final double start;
		private final double[] p = new double[3];

		Flight(List<Local> locals, Space space, Light light, double start) {
			this.links = locals.stream().map(Link::new).toArray(Link[]::new);
			boolean plain = true;
			for (int i = 1; i + 1 < this.links.length; i++) {
				plain &= locals.get(i).inherit == 1;
			}
			this.plain = plain;
			this.space = space;
			this.color = light.color().read();
			this.factor = new Value(light.factorCurve(), light.factor());
			this.start = start;
		}

		@Override
		public void position(double seconds, double[] out) {
			double[] p = this.p;
			Arrays.fill(p, 0);
			for (Link link : this.links) {
				link.play(seconds + this.start);
				if (this.plain) {
					link.apply(p);
				}
			}
			if (!this.plain) {
				inherit(p);
			}
			Space s = this.space;
			out[0] = p[s.right] * s.rightSign;
			out[1] = p[s.up] * s.upSign;
			out[2] = p[s.front] * s.frontSign;
			for (int i = 0; i < 3; i++) {
				if (!(Math.abs(out[i]) <= MAX_NUMBER)) {
					throw new ArithmeticException("an object is too far away");
				}
			}
		}

		/**
		 * The position when some parent doesn't inherit its parent's rotation and scaling the usual way. Goes down from
		 * the root with the rotations alone, everything, and everything but the last object's own scaling.
		 */
		private void inherit(double[] p) {
			double[] turns = {1, 0, 0, 0, 1, 0, 0, 0, 1}, all = turns.clone(), unscaled = turns.clone();
			double[] t = new double[3], work = new double[9], parent = new double[9];
			for (int i = this.links.length - 1; i >= 0; i--) {
				Link link = this.links[i];
				Arrays.fill(p, 0);
				link.apply(p);
				double x = p[0], y = p[1], z = p[2];
				for (int r = 0; r < 3; r++) {
					t[r] += all[r * 3] * x + all[r * 3 + 1] * y + all[r * 3 + 2] * z;
				}
				if (link.local.inherit == 1) {
					multiply(turns, link.turn, work);
					System.arraycopy(work, 0, turns, 0, 9);
					multiply(all, link.turn, work);
					System.arraycopy(work, 0, unscaled, 0, 9);
				} else {
					// The parents' scaling alone, in the parent's space, goes after this object's rotation.
					transposeMultiply(turns, link.local.inherit == 2 ? unscaled : all, parent);
					multiply(turns, link.turn, work);
					System.arraycopy(work, 0, turns, 0, 9);
					multiply(turns, parent, unscaled);
				}
				for (int k = 0; k < 9; k++) {
					all[k] = unscaled[k] * link.scale[k % 3];
				}
			}
			System.arraycopy(t, 0, p, 0, 3);
		}

		@Override
		public int color(double seconds) {
			double t = seconds + this.start, f = this.factor.at(t);
			int rgb = 0;
			for (Value v : this.color) {
				double c = v.at(t) * f * 255;
				rgb = rgb << 8 | (c > 0 ? (int) Math.min(255, Math.round(c)) : 0);
			}
			return rgb;
		}
	}

	private final byte[] bytes;
	private final Node root;
	private final Map<Long, Node> objects = new LinkedHashMap<>();
	private final Map<Long, Long> parents = new HashMap<>();
	/** The first geometry, light (or camera) and material of each model. */
	private final Map<Long, Node> geometries = new HashMap<>(), attributes = new HashMap<>(), materials = new HashMap<>();
	private final Map<Node, Long> ids = new IdentityHashMap<>();
	private final List<Stack> stacks = new ArrayList<>();
	private final Map<String, Node> templates = new HashMap<>();
	/** The take that all objects play, or null if they have their own. */
	private Stack take;
	private Stack fallback;
	private final Map<Long, Stack> takes = new HashMap<>();
	/** The takes that animate each object. */
	private final Map<Long, List<Stack>> takesOf = new HashMap<>();
	private final Map<Node, Boolean> changing = new IdentityHashMap<>();
	private final Map<Node, Curve> curves = new IdentityHashMap<>();
	private final Map<Long, Local> locals = new HashMap<>();
	private final Map<Node, Light> lights = new IdentityHashMap<>();
	/** Key times that curves share. */
	private final Map<Integer, double[]> sharedTimes = new HashMap<>();
	private int links;
	private long unpacked;
	private long kept;
	private double start = Double.POSITIVE_INFINITY;
	private double end = Double.NEGATIVE_INFINITY;

	private FbxImporter(byte[] bytes, Node root) {
		this.bytes = bytes;
		this.root = root;
	}

	static DroneShow load(String id, byte[] bytes, ShowOptions options) throws IOException {
		FbxImporter fbx = new FbxImporter(bytes, read(bytes));
		fbx.connect();
		fbx.chooseTakes();
		List<Scene.Node> nodes = fbx.nodes();
		if (!(fbx.end >= fbx.start)) {
			throw new IOException("the FBX file has no animation of its objects (turn on animation, or baked animation, when exporting it)");
		}
		// Nested objects take as long as all of their parents.
		double samples = Math.min((fbx.end - fbx.start) * 20 * nodes.size(), 24e6);
		if (samples * fbx.links / nodes.size() > MAX_WORK) {
			throw new IOException("the FBX file's objects are nested so deep that playing it would take too long");
		}
		try {
			return Scene.show(id, id, nodes, fbx.end - fbx.start, options);
		} catch (ArithmeticException e) {
			throw new IOException("the FBX file is damaged: " + e.getMessage(), e);
		}
	}

	private static IOException damaged(String why) {
		return new IOException("the FBX file is damaged: " + why);
	}

	private static Node read(byte[] bytes) throws IOException {
		if (bytes.length >= MAGIC.length + 4 && Arrays.equals(bytes, 0, MAGIC.length, MAGIC, 0, MAGIC.length)) {
			long version = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(MAGIC.length) & 0xFFFFFFFFL;
			checkVersion(version);
			return new Binary(bytes, version >= 7500).read();
		}
		// Text: what it is stands near its start.
		String head = new String(bytes, 0, Math.min(bytes.length, 1 << 16), StandardCharsets.ISO_8859_1);
		int at = head.indexOf("FBXVersion:");
		if (at < 0 || head.indexOf('\0') >= 0) {
			throw new IOException("it isn't an FBX file");
		}
		int from = at + "FBXVersion:".length();
		while (from < head.length() && head.charAt(from) == ' ') {
			from++;
		}
		int to = from;
		while (to < head.length() && to < from + 9 && Character.isDigit(head.charAt(to))) {
			to++;
		}
		checkVersion(to == from ? 0 : Long.parseLong(head.substring(from, to)));
		return new Text(bytes).read();
	}

	private static void checkVersion(long version) throws IOException {
		if (version < 7000) {
			throw new IOException("it's an old kind of FBX file (version " + version / 1000.0 + "): export it as FBX 2013 or newer, or as glTF");
		}
		if (version >= 8000) {
			throw new IOException("it's a kind of FBX file that isn't known yet (version " + version / 1000.0 + ")");
		}
	}

	// What's in the file

	private void connect() throws IOException {
		Node definitions = this.root.child("Definitions");
		if (definitions != null) {
			for (Node type : definitions.children) {
				for (Node template : type.children) {
					// Lights, cameras and empties are all "NodeAttribute"; only the lights' template is of use.
					if (template.name.equals("PropertyTemplate")
						&& (!type.string(0).equals("NodeAttribute") || template.string(0).equals("FbxLight"))) {
						this.templates.putIfAbsent(type.string(0), template);
					}
				}
			}
		}
		Node list = this.root.child("Objects"), connections = this.root.child("Connections");
		if (list == null || connections == null) {
			throw new IOException("the FBX file has no objects in it, or is cut off");
		}
		for (Node object : list.children) {
			if (object.values.length > 0 && object.values[0] instanceof Number n && this.objects.putIfAbsent(n.longValue(), object) == null) {
				this.ids.put(object, n.longValue());
			}
		}
		Map<Long, Long> layerStacks = new HashMap<>();
		Map<Long, List<Long>> stackLayers = new LinkedHashMap<>();
		Map<Long, List<Long>> layerNodes = new HashMap<>();
		Map<Long, Channels> channels = new HashMap<>();
		Map<Long, List<Node>> uses = new HashMap<>();
		for (Map.Entry<Long, Node> object : this.objects.entrySet()) {
			if (object.getValue().name.equals("AnimationStack")) {
				stackLayers.put(object.getKey(), new ArrayList<>());
			}
		}
		for (Node c : connections.children) {
			long from = c.whole(1, 0), to = c.whole(2, 0);
			Node a = this.objects.get(from), b = this.objects.get(to);
			if (a == null || b == null || !c.name.equals("C")) {
				continue;
			}
			boolean toProperty = c.string(0).equals("OP");
			switch (a.name) {
				case "Model" -> {
					if (b.name.equals("Model") && !toProperty) {
						this.parents.putIfAbsent(from, to);
					}
				}
				case "Geometry" -> putIfModel(this.geometries, a.string(2).equals("Mesh"), to, b, a);
				case "NodeAttribute" -> putIfModel(this.attributes, true, to, b, a);
				case "Material" -> putIfModel(this.materials, true, to, b, a);
				case "AnimationLayer" -> {
					if (b.name.equals("AnimationStack") && layerStacks.putIfAbsent(from, to) == null) {
						stackLayers.get(to).add(from);
					}
				}
				case "AnimationCurveNode" -> {
					if (b.name.equals("AnimationLayer")) {
						layerNodes.computeIfAbsent(to, k -> new ArrayList<>()).add(from);
					} else if (toProperty) {
						uses.computeIfAbsent(from, k -> new ArrayList<>()).add(c);
					}
				}
				case "AnimationCurve" -> {
					if (b.name.equals("AnimationCurveNode")) {
						Channels into = channels.computeIfAbsent(to, k -> channels(b));
						int i = Math.max(0, Arrays.asList(XYZ).indexOf(c.string(3)));
						if (into.curves[i] == null && count(a) > 0) {
							into.curves[i] = a;
						}
					}
				}
				default -> {
				}
			}
		}
		for (Map.Entry<Long, List<Long>> entry : stackLayers.entrySet()) {
			Stack stack = new Stack(name(this.objects.get(entry.getKey())), new HashMap<>());
			for (int i = 0; i < entry.getValue().size(); i++) {
				Node layer = this.objects.get(entry.getValue().get(i));
				if (i > 0 && !replaces(layer)) {
					continue;
				}
				for (long node : layerNodes.getOrDefault(entry.getValue().get(i), List.of())) {
					Channels animated = channels.get(node);
					if (animated != null && animated.animated()) {
						for (Node use : uses.getOrDefault(node, List.of())) {
							Map<String, Channels> target = stack.targets.computeIfAbsent(use.whole(2, 0), k -> new HashMap<>());
							if (i > 0) {
								target.put(use.string(3), animated);
							} else {
								target.putIfAbsent(use.string(3), animated);
							}
						}
					}
				}
			}
			if (!stack.targets.isEmpty()) {
				this.stacks.add(stack);
				for (long target : stack.targets.keySet()) {
					this.takesOf.computeIfAbsent(target, k -> new ArrayList<>(1)).add(stack);
				}
			}
		}
	}

	private static void putIfModel(Map<Long, Node> map, boolean good, long id, Node model, Node node) {
		if (good && model.name.equals("Model")) {
			map.putIfAbsent(id, node);
		}
	}

	/** Whether a layer above the base layer simply replaces what's below it. */
	private static boolean replaces(Node layer) {
		Node mode = layer.property("BlendMode"), weight = layer.property("Weight"), mute = layer.property("Mute");
		return mode != null && mode.whole(4, 0) > 0 && (weight == null || weight.whole(4, 100) >= 100) && (mute == null || mute.whole(4, 0) == 0);
	}

	private static int count(Node curve) {
		Numbers times = curve.numbers("KeyTime"), values = curve.numbers("KeyValueFloat");
		return times == null || values == null ? 0 : Math.min(times.count, values.count);
	}

	private static Channels channels(Node curveNode) {
		double[] values = {Double.NaN, Double.NaN, Double.NaN};
		for (int i = 0; i < 3; i++) {
			Node p = curveNode.property(XYZ[i]);
			if (p != null && p.values.length > 4 && p.values[4] instanceof Number n) {
				values[i] = n.doubleValue();
			}
		}
		return new Channels(new Node[3], values);
	}

	/** An object's name: before a 0 byte in binary files, after two colons in text files. */
	private static String name(Node object) {
		String name = object.string(1);
		int zero = name.indexOf('\0');
		if (zero >= 0) {
			return name.substring(0, zero);
		}
		int colons = name.indexOf("::");
		return colons >= 0 ? name.substring(colons + 2) : name;
	}

	private Node property(Node object, String name) {
		Node p = object.property(name);
		Node template = this.templates.get(object.name);
		return p != null || template == null ? p : template.property(name);
	}

	private double[] vector(Node object, String name, double[] or) throws IOException {
		Node p = property(object, name);
		if (p == null || p.values.length < 7) {
			return or;
		}
		return new double[] {number(p, 4), number(p, 5), number(p, 6)};
	}

	private static double number(Node node, int i) throws IOException {
		if (!(i < node.values.length && node.values[i] instanceof Number n)) {
			throw damaged("\"" + node.string(0) + "\" isn't a number");
		}
		return finite(n.doubleValue());
	}

	private static double finite(double v) throws IOException {
		if (!(Math.abs(v) <= MAX_NUMBER)) {
			throw damaged("a number in it is too big, or isn't one");
		}
		return v;
	}

	private int whole(Node object, String name, int or) {
		Node p = property(object, name);
		return p == null ? or : (int) p.whole(4, or);
	}

	private Space space() throws IOException {
		Node settings = this.root.child("GlobalSettings");
		int[] axes = {1, 2, 0};
		double[] signs = {1, 1, 1};
		double unit = 1;
		if (settings != null) {
			String[] names = {"UpAxis", "FrontAxis", "CoordAxis"};
			for (int i = 0; i < 3; i++) {
				axes[i] = whole(settings, names[i], axes[i]);
				signs[i] = whole(settings, names[i] + "Sign", 1) < 0 ? -1 : 1;
			}
			Node p = property(settings, "UnitScaleFactor");
			unit = p == null ? 1 : number(p, 4);
		}
		if (Arrays.stream(axes).anyMatch(a -> a < 0 || a > 2) || axes[0] == axes[1] || axes[1] == axes[2] || axes[0] == axes[2]) {
			throw damaged("its axes don't make sense");
		}
		if (!(unit > 0)) {
			throw damaged("its unit of length is 0");
		}
		unit /= 100;
		return new Space(axes[2], axes[0], axes[1], signs[2] * unit, signs[0] * unit, signs[1] * unit);
	}

	// Takes

	/**
	 * Decides what plays. A file's only take, or the one of a whole scene as Blender's exporter calls it; or, when takes
	 * are for single objects, for each object its own; or else the take that's marked as active, or the first.
	 */
	private void chooseTakes() throws IOException {
		if (this.stacks.isEmpty()) {
			throw new IOException("the FBX file has no animation (turn on animation, or baked animation, when exporting it)");
		}
		if (this.stacks.size() == 1) {
			this.take = this.stacks.getFirst();
			return;
		}
		int most = this.stacks.stream().mapToInt(s -> s.targets.size()).max().orElse(0);
		for (Stack stack : this.stacks) {
			if ((stack.name.equals("Scene") || stack.name.endsWith("|Scene")) && stack.targets.size() == most) {
				this.take = stack;
				return;
			}
		}
		String active = activeTake();
		Stack current = this.stacks.stream().filter(s -> s.name.equals(active)).findFirst().orElse(null);
		ownTakes(current);
		if (current == null) {
			for (Stack stack : this.stacks) {
				if (current == null && moves(stack)) {
					current = stack;
				}
			}
		}
		this.fallback = current == null ? this.stacks.getFirst() : current;
		if (this.takes.isEmpty()) {
			this.take = this.fallback;
		}
	}

	private String activeTake() {
		Node documents = this.root.child("Documents");
		if (documents != null) {
			for (Node document : documents.children) {
				Node p = document.property("ActiveAnimStackName");
				if (p != null && !p.string(4).isEmpty()) {
					return p.string(4);
				}
			}
		}
		return "";
	}

	/**
	 * Finds the takes that are only for one object. Blender calls them "object|action", and lists for every object all
	 * the actions that it could play. An object's own is the one whose action is named after it; or else the one that
	 * has been where the object was when the file was exported. Blender's other way, a take for each strip in the
	 * nonlinear animation editor, has all the objects in each take, but only one of them moves.
	 */
	private void ownTakes(Stack current) throws IOException {
		Map<String, Long> models = new HashMap<>();
		for (Map.Entry<Long, Node> entry : this.objects.entrySet()) {
			if (entry.getValue().name.equals("Model")) {
				models.putIfAbsent(name(entry.getValue()), entry.getKey());
			}
		}
		Map<Long, List<Stack>> own = new LinkedHashMap<>();
		Map<String, String> owners = new HashMap<>();
		for (Stack stack : this.stacks) {
			if (stack.name.length() > MAX_NAME) {
				continue;
			}
			int bar = stack.name.indexOf('|');
			Long model = null;
			while (bar >= 0 && model == null) {
				model = models.get(stack.name.substring(0, bar));
				if (model != null && !stack.targets.containsKey(model)) {
					model = null;
				}
				bar = stack.name.indexOf('|', bar + 1);
			}
			if (model == null) {
				model = onlyMover(stack);
			}
			if (model != null) {
				own.computeIfAbsent(model, k -> new ArrayList<>()).add(stack);
			}
		}
		for (Map.Entry<Long, List<Stack>> entry : own.entrySet()) {
			Node model = this.objects.get(entry.getKey());
			String name = name(model);
			List<Stack> choices = entry.getValue();
			List<Stack> named = choices.stream().filter(s -> {
				String action = s.name.startsWith(name + "|") ? s.name.substring(name.length() + 1) : s.name.substring(s.name.lastIndexOf('|') + 1);
				return owners.computeIfAbsent(action, a -> owner(a, models.keySet())).equals(name);
			}).toList();
			if (!named.isEmpty()) {
				choices = named;
			} else if (choices.contains(current)) {
				choices = List.of(current);
			}
			if (choices.size() > 1) {
				choices = nearest(choices, model, entry.getKey());
			}
			// Blender's copy of "Drone" is "Drone.001", and of its action "DroneAction.001". Of takes that fit just as well,
			// one from the nonlinear animation editor is sure to be this object's. Directions that a take doesn't move in
			// fit anywhere, so one that moves in more of them fits better.
			String copy = name.replaceFirst("(\\.\\d{3,})?$", "Action$1");
			Stack best = null;
			int most = -1;
			for (Stack stack : choices) {
				Channels path = stack.targets.getOrDefault(entry.getKey(), Map.of()).get(TRANSLATION);
				int rank = path == null ? 0 : (int) Arrays.stream(path.curves).filter(c -> c != null).count();
				rank += (stack.name.startsWith(name + "|") ? 0 : 4) + (("|" + stack.name).endsWith("|" + copy) ? 8 : 0);
				if (rank > most) {
					most = rank;
					best = stack;
				}
			}
			this.takes.put(entry.getKey(), best);
		}
	}

	/** The object that an action is named after: the one with the longest name that it starts with, or "". */
	private static String owner(String action, Set<String> names) {
		for (int length = action.length(); length > 0; length--) {
			if ((length == action.length() || !Character.isDigit(action.charAt(length))) && names.contains(action.substring(0, length))) {
				return action.substring(0, length);
			}
		}
		return "";
	}

	/** The takes of {@code choices} that come nearest to where {@code model} is when nothing plays. */
	private List<Stack> nearest(List<Stack> choices, Node model, long id) throws IOException {
		double[] home = vector(model, TRANSLATION, ZERO), p = new double[3];
		double best = Double.POSITIVE_INFINITY;
		double[] distances = new double[choices.size()];
		for (int i = 0; i < distances.length; i++) {
			Channels channels = choices.get(i).targets.getOrDefault(id, Map.of()).get(TRANSLATION);
			Vector path = new Vector(home);
			if (channels != null) {
				for (int axis = 0; axis < 3; axis++) {
					path.curves[axis] = channels.curves[axis] == null ? null : unpack(channels.curves[axis]);
				}
			}
			double nearest = Double.POSITIVE_INFINITY;
			for (Curve times : path.curves) {
				if (times != null) {
					Value[] values = path.read();
					for (double t : times.times) {
						Vector.at(values, t, p);
						nearest = Math.min(nearest, Math.abs(p[0] - home[0]) + Math.abs(p[1] - home[1]) + Math.abs(p[2] - home[2]));
					}
				}
			}
			distances[i] = path.animated() ? nearest : 0;
			best = Math.min(best, distances[i]);
		}
		double enough = best + 1e-5 * (1 + Math.abs(home[0]) + Math.abs(home[1]) + Math.abs(home[2]));
		List<Stack> out = new ArrayList<>();
		for (int i = 0; i < distances.length; i++) {
			if (distances[i] <= enough) {
				out.add(choices.get(i));
			}
		}
		return out;
	}

	/** The one object that moves in a take, or null if there are several or none. */
	private Long onlyMover(Stack stack) throws IOException {
		Long only = null;
		for (Map.Entry<Long, Map<String, Channels>> target : stack.targets.entrySet()) {
			Node object = this.objects.get(target.getKey());
			if (object.name.equals("Model") && moves(target.getValue())) {
				if (only != null) {
					return null;
				}
				only = target.getKey();
			}
		}
		return only;
	}

	private boolean moves(Stack stack) throws IOException {
		for (Map<String, Channels> target : stack.targets.values()) {
			if (moves(target)) {
				return true;
			}
		}
		return false;
	}

	private boolean moves(Map<String, Channels> target) throws IOException {
		for (Channels channels : target.values()) {
			for (Node curve : channels.curves) {
				if (curve != null && changes(curve)) {
					return true;
				}
			}
		}
		return false;
	}

	private boolean changes(Node curve) throws IOException {
		Boolean known = this.changing.get(curve);
		if (known == null) {
			Floats values = new Floats(curve.numbers("KeyValueFloat"));
			double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY;
			for (int i = 0; i < values.count; i++) {
				min = Math.min(min, values.get(i));
				max = Math.max(max, values.get(i));
			}
			known = max - min > 1e-5 * (1 + Math.abs(max));
			this.changing.put(curve, known);
		}
		return known;
	}

	/** What animates the object {@code id}, by property. */
	private Map<String, Channels> animation(long id) throws IOException {
		if (this.take != null) {
			return this.take.targets.getOrDefault(id, Map.of());
		}
		// The object's own take, or the one of the object it's on (a skeleton's, for a bone).
		Long at = id;
		for (int depth = 0; at != null && depth < MAX_PARENTS; depth++) {
			Stack stack = this.takes.get(at);
			if (stack != null && stack.targets.containsKey(id)) {
				return stack.targets.get(id);
			}
			at = this.parents.get(at);
		}
		Map<String, Channels> usual = this.fallback.targets.get(id);
		if (usual == null || !moves(usual)) {
			for (Stack stack : this.takesOf.getOrDefault(id, List.of())) {
				Map<String, Channels> other = stack.targets.get(id);
				if (usual == null || moves(other)) {
					usual = other;
					if (moves(other)) {
						break;
					}
				}
			}
		}
		return usual == null ? Map.of() : usual;
	}

	// Objects

	private List<Scene.Node> nodes() throws IOException {
		Space space = space();
		List<Scene.Node> nodes = new ArrayList<>();
		for (Map.Entry<Long, Node> entry : this.objects.entrySet()) {
			Node model = entry.getValue();
			if (!model.name.equals("Model")) {
				continue;
			}
			Node geometry = this.geometries.get(entry.getKey()), attribute = this.attributes.get(entry.getKey());
			String type = attribute == null ? model.string(2) : attribute.string(2);
			if (type.startsWith("Camera")) {
				continue;
			}
			Scene.Kind kind = geometry != null ? Scene.Kind.MESH : type.equals("Light") ? Scene.Kind.LIGHT : Scene.Kind.EMPTY;
			Numbers vertices = geometry == null ? null : geometry.numbers("Vertices");
			List<Local> chain = chain(entry.getKey());
			Light light = kind == Scene.Kind.LIGHT ? light(attribute) : surface(this.materials.get(entry.getKey()));
			nodes.add(new Scene.Node(name(model), kind, vertices == null ? 0 : vertices.count / 3,
				() -> new Flight(chain, space, light, this.start)));
		}
		return nodes;
	}

	/** An object and its parents, from the object up. */
	private List<Local> chain(long id) throws IOException {
		List<Local> out = new ArrayList<>();
		Long at = id;
		for (int depth = 0; at != null; depth++) {
			if (depth > MAX_PARENTS) {
				throw damaged("its objects are nested too deep, or are each other's parents");
			}
			out.add(local(at));
			if (++this.links > MAX_LINKS) {
				throw damaged("too many of its objects are nested");
			}
			at = this.parents.get(at);
		}
		return out;
	}

	private Local local(long id) throws IOException {
		Local known = this.locals.get(id);
		if (known != null) {
			return known;
		}
		Node model = this.objects.get(id);
		Map<String, Channels> animation = animation(id);
		Local local = new Local();
		local.translation = animated(vector(model, TRANSLATION, ZERO), animation.get(TRANSLATION));
		local.rotation = animated(vector(model, ROTATION, ZERO), animation.get(ROTATION));
		local.scaling = animated(vector(model, SCALING, ONE), animation.get(SCALING));
		double[] rotationOffset = vector(model, "RotationOffset", ZERO), rotationPivot = vector(model, "RotationPivot", ZERO);
		double[] scalingOffset = vector(model, "ScalingOffset", ZERO), scalingPivot = vector(model, "ScalingPivot", ZERO);
		for (int i = 0; i < 3; i++) {
			local.before[i] = rotationOffset[i] + rotationPivot[i];
			local.middle[i] = scalingOffset[i] + scalingPivot[i] - rotationPivot[i];
			local.after[i] = -scalingPivot[i];
		}
		if (whole(model, "RotationActive", 0) != 0) {
			double[] pre = vector(model, "PreRotation", ZERO), post = vector(model, "PostRotation", ZERO);
			if (!Arrays.equals(pre, ZERO)) {
				rotation(pre, 0, local.pre = new double[9]);
			}
			if (!Arrays.equals(post, ZERO)) {
				double[] turn = new double[9];
				rotation(post, 0, turn);
				transposeMultiply(turn, new double[] {1, 0, 0, 0, 1, 0, 0, 0, 1}, local.post = new double[9]);
			}
			local.order = whole(model, "RotationOrder", 0);
		}
		local.inherit = whole(model, "InheritType", 0);
		this.locals.put(id, local);
		return local;
	}

	private Vector animated(double[] still, Channels channels) throws IOException {
		Vector vector = new Vector(still);
		if (channels != null) {
			for (int i = 0; i < 3; i++) {
				if (channels.curves[i] != null) {
					vector.curves[i] = curve(channels.curves[i]);
				} else if (this.take != null && !Double.isNaN(channels.values[i])) {
					// Blender's takes for single objects have another take's value here, the object itself has the right one.
					vector.constants[i] = finite(channels.values[i]);
				}
				simplify(vector, i);
			}
		}
		return vector;
	}

	/** Turns a curve that stays the same into a number. */
	private static void simplify(Vector vector, int i) {
		if (vector.curves[i] != null && vector.curves[i].times.length == 1) {
			vector.constants[i] = vector.curves[i].values[0];
			vector.curves[i] = null;
		}
	}

	private Light light(Node attribute) throws IOException {
		Light known = this.lights.get(attribute);
		if (known == null) {
			double[] color = attribute == null ? ONE : vector(attribute, "Color", ONE);
			known = new Light(attribute == null ? new Vector(color) : animated(color, animation(this.ids.get(attribute)).get("Color")), null, 1);
			this.lights.put(attribute, known);
		}
		return known;
	}

	/** A material's color: what it emits, if it emits anything, or else its diffuse color. An animated color goes first. */
	private Light surface(Node material) throws IOException {
		Light known = this.lights.get(material);
		if (known != null) {
			return known;
		}
		if (material == null) {
			known = new Light(new Vector(ONE), null, 1);
		} else {
			Map<String, Channels> animation = animation(this.ids.get(material));
			Channels glowColors = animation.get("EmissiveColor"), glowFactors = animation.get("EmissiveFactor");
			Vector glow = animated(vector(material, "EmissiveColor", ZERO), glowColors);
			Node factor = property(material, "EmissiveFactor");
			Vector factors = new Vector(new double[] {factor == null ? 1 : number(factor, 4), 0, 0});
			if (glowFactors != null) {
				factors = animated(factors.constants, glowFactors);
			}
			String name = animation.containsKey("Diffuse") || material.property("DiffuseColor") == null && material.property("Diffuse") != null
				? "Diffuse" : "DiffuseColor";
			Vector diffuse = animated(vector(material, name, ONE), animation.get(name));
			boolean glows = lit(factors, 1) && lit(glow, 3);
			boolean glowChanges = glows && (glow.animated() || factors.curves[0] != null);
			known = glows && (glowChanges || !diffuse.animated()) ? new Light(glow, factors.curves[0], factors.constants[0])
				: new Light(diffuse, null, 1);
		}
		this.lights.put(material, known);
		return known;
	}

	/** Whether any of the first {@code n} numbers is ever above 0. */
	private static boolean lit(Vector vector, int n) {
		for (int i = 0; i < n; i++) {
			if (vector.curves[i] == null) {
				if (vector.constants[i] > 0) {
					return true;
				}
			} else {
				for (float v : vector.curves[i].values) {
					if (v > 0) {
						return true;
					}
				}
			}
		}
		return false;
	}

	// Curves

	/** What a key's flags mean: how it goes to the next key, what kind of tangents it has, and whether they have weights. */
	private static final int HOLD = 2, CURVED = 8, NEXT = 0x100, AUTO = 0x100, TCB = 0x200, USER = 0x400, CLAMP = 0x1000,
		PROGRESSIVE = 0x4000, WEIGHT_RIGHT = 0x1000000, WEIGHT_NEXT_LEFT = 0x2000000;

	private static int bytesEach(char type) {
		return switch (type) {
			case 'f', 'i' -> 4;
			case 'd', 'l' -> 8;
			default -> 1;
		};
	}

	/** An array of numbers, unpacked. */
	private final class Floats {
		final int count;
		private final double[] text;
		private final ByteBuffer data;
		private final char type;

		Floats(Numbers numbers) throws IOException {
			this.count = numbers.count;
			this.text = numbers.text;
			this.type = numbers.type;
			this.data = this.text != null ? null : ByteBuffer.wrap(unpack(numbers)).order(ByteOrder.LITTLE_ENDIAN);
		}

		double get(int i) {
			if (this.text != null) {
				return this.text[i];
			}
			return switch (this.type) {
				case 'f' -> this.data.getFloat(i * 4);
				case 'd' -> this.data.getDouble(i * 8);
				case 'i' -> this.data.getInt(i * 4);
				case 'l' -> this.data.getLong(i * 8);
				default -> this.data.get(i);
			};
		}

		/** The 32 bits at {@code i}, which can be something else than a float although the array says so. */
		int bits(int i) {
			return this.type == 'f' && this.text == null ? this.data.getInt(i * 4) : (int) (long) get(i);
		}
	}

	private byte[] unpack(Numbers numbers) throws IOException {
		long size = (long) numbers.count * bytesEach(numbers.type);
		this.unpacked += size;
		// Nothing shrinks by more than 1032:1 in this compression, so this much memory is never asked for without a reason.
		if (size > MAX_KEPT || this.unpacked > MAX_UNPACKED || numbers.packed && size > numbers.length * 1032L) {
			throw new IOException("the FBX file is damaged, or has more animation than fits into the memory");
		}
		if (!numbers.packed) {
			return Arrays.copyOfRange(this.bytes, numbers.from, numbers.from + numbers.length);
		}
		byte[] out = new byte[(int) size];
		Inflater inflater = new Inflater();
		try {
			inflater.setInput(this.bytes, numbers.from, numbers.length);
			int n = 0;
			while (n < out.length) {
				int got = inflater.inflate(out, n, out.length - n);
				if (got == 0) {
					throw damaged("an array is shorter than it should be");
				}
				n += got;
			}
			if (!inflater.finished() && inflater.inflate(new byte[1]) > 0) {
				throw damaged("an array is longer than it should be");
			}
			return out;
		} catch (DataFormatException e) {
			throw new IOException("the FBX file is damaged: an array can't be unpacked", e);
		} finally {
			inflater.end();
		}
	}

	/** The curve in {@code node}, which is going to be played. */
	private Curve curve(Node node) throws IOException {
		Curve curve = this.curves.get(node);
		if (curve == null) {
			curve = unpack(node);
			this.start = Math.min(this.start, curve.start());
			this.end = Math.max(this.end, curve.end());
			boolean constant = true;
			for (int i = 0; i < curve.values.length && constant; i++) {
				constant = curve.values[i] == curve.values[0]
					&& (curve.tangents == null || curve.tangents[i * 4] == 0 && curve.tangents[i * 4 + 1] == 0);
			}
			if (constant) {
				curve.times = new double[] {curve.times[0]};
				curve.values = new float[] {curve.values[0]};
				curve.modes = null;
				curve.tangents = null;
			}
			double[] times = this.sharedTimes.putIfAbsent(Arrays.hashCode(curve.times), curve.times);
			if (times != null && Arrays.equals(times, curve.times)) {
				curve.times = times;
			} else {
				this.kept += curve.times.length * 8L;
			}
			this.kept += curve.times.length * (4L + (curve.modes == null ? 0 : 1) + (curve.tangents == null ? 0 : 16));
			if (this.kept > MAX_KEPT) {
				throw new IOException("the FBX file has more animation than fits into the memory (export it with fewer keys a second)");
			}
			this.curves.put(node, curve);
		}
		return curve;
	}

	private Curve unpack(Node node) throws IOException {
		Numbers timesIn = node.numbers("KeyTime"), valuesIn = node.numbers("KeyValueFloat");
		if (timesIn.count != valuesIn.count) {
			throw damaged("a curve has more times than values, or fewer");
		}
		Floats in = new Floats(timesIn);
		double[] times = new double[in.count];
		// Keys that go back in time, or stand still, don't count.
		int[] dropped = new int[0];
		for (int i = 0; i < times.length; i++) {
			double t = in.get(i);
			if (!(Math.abs(t) <= 1e19)) {
				throw damaged("a time in it is too big, or isn't one");
			}
			times[i] = t * TICK;
			if (i > 0 && !(times[i] > times[i - 1])) {
				times[i] = times[i - 1];
				dropped = new int[1];
			}
		}
		in = new Floats(valuesIn);
		float[] values = new float[times.length];
		for (int i = 0; i < values.length; i++) {
			values[i] = (float) finite(in.get(i));
		}
		int[] attributes = attributes(node, times.length);
		Curve curve = new Curve();
		curve.times = times;
		curve.values = values;
		if (dropped.length > 0) {
			int n = 0;
			for (int i = 0; i < times.length; i++) {
				if (i == 0 || times[i] > times[n - 1]) {
					times[n] = times[i];
					values[n] = values[i];
					if (attributes != null) {
						attributes[n] = attributes[i];
					}
					n++;
				}
			}
			curve.times = Arrays.copyOf(times, n);
			curve.values = Arrays.copyOf(values, n);
		}
		if (attributes != null) {
			interpolate(curve, node, attributes);
		}
		return curve;
	}

	/** Which set of attributes each key has, or null if all of them are linear. */
	private int[] attributes(Node node, int keys) throws IOException {
		Numbers flagsIn = node.numbers("KeyAttrFlags"), countsIn = node.numbers("KeyAttrRefCount");
		if (flagsIn == null || countsIn == null || flagsIn.count == 0) {
			return null;
		}
		Floats flags = new Floats(flagsIn);
		boolean linear = true;
		for (int i = 0; i < flags.count; i++) {
			linear &= ((int) flags.get(i) & (HOLD | CURVED)) == 0;
		}
		if (linear) {
			return null;
		}
		Floats counts = new Floats(countsIn);
		int[] out = new int[keys];
		int key = 0, sets = Math.min(flags.count, counts.count);
		for (int i = 0; i < sets; i++) {
			int until = (int) Math.min(keys, key + Math.max(0, (long) counts.get(i)));
			Arrays.fill(out, key, until, i);
			key = until;
		}
		Arrays.fill(out, key, keys, Math.max(0, sets - 1));
		return out;
	}

	private void interpolate(Curve curve, Node node, int[] attributes) throws IOException {
		Floats flagsIn = new Floats(node.numbers("KeyAttrFlags"));
		Numbers dataIn = node.numbers("KeyAttrDataFloat");
		Floats data = dataIn == null || dataIn.count < 4L * flagsIn.count ? null : new Floats(dataIn);
		int n = curve.times.length;
		curve.modes = new byte[n];
		boolean cubic = false;
		// Automatic tangents: some programs store the slopes they found, others leave them at 0.
		boolean slopes = false;
		for (int i = 0; i < n; i++) {
			int a = attributes[i], flags = (int) flagsIn.get(a);
			curve.modes[i] = (flags & HOLD) != 0 ? (flags & NEXT) != 0 ? Curve.HOLD_NEXT : Curve.HOLD
				: (flags & CURVED) != 0 && data != null ? Curve.CUBIC : Curve.LINEAR;
			if (curve.modes[i] == Curve.CUBIC) {
				cubic = true;
				slopes |= automatic(flags) && data.get(a * 4) != 0;
				slopes |= i + 1 < n && !tcb(flags) && automatic((int) flagsIn.get(attributes[i + 1])) && data.get(a * 4 + 1) != 0;
			}
		}
		if (!cubic) {
			return;
		}
		float[] t = curve.tangents = new float[n * 4];
		for (int i = 0; i < n; i++) {
			int a = attributes[i], flags = (int) flagsIn.get(a);
			t[i * 4 + 2] = t[i * 4 + 3] = 1 / 3F;
			if (curve.modes[i] == Curve.CUBIC) {
				int weights = data.bits(a * 4 + 2);
				if ((flags & WEIGHT_RIGHT) != 0) {
					t[i * 4 + 2] = Math.min(1, (weights & 0xFFFF) / 9999F);
				}
				if ((flags & WEIGHT_NEXT_LEFT) != 0) {
					t[i * 4 + 3] = Math.min(1, (weights >>> 16) / 9999F);
				}
			}
		}
		for (int i = 0; i < n; i++) {
			if (curve.modes[i] != Curve.CUBIC) {
				continue;
			}
			int a = attributes[i], flags = (int) flagsIn.get(a);
			t[i * 4] = tcb(flags) ? tcb(curve, i, true, data, a) : automatic(flags) && !slopes ? automatic(curve, i, flags)
				: (float) finite(data.get(a * 4));
			if (i + 1 < n) {
				// The next key says what kind of tangent it has to its left. A given slope is in this key's data, though.
				int b = attributes[i + 1], next = curve.modes[i + 1] == Curve.CUBIC ? (int) flagsIn.get(b) : flags & ~TCB;
				t[i * 4 + 1] = tcb(next) ? tcb(curve, i + 1, false, data, b) : automatic(next) && !slopes || tcb(flags)
					? automatic(curve, i + 1, next) : (float) finite(data.get(a * 4 + 1));
			}
		}
	}

	private static boolean tcb(int flags) {
		return (flags & TCB) != 0;
	}

	private static boolean automatic(int flags) {
		return (flags & (TCB | AUTO | USER)) == AUTO;
	}

	/** The slope that tension, continuity and bias give, to the right or left of key {@code i}. */
	private static float tcb(Curve c, int i, boolean right, Floats data, int a) throws IOException {
		double tension = finite(data.get(a * 4)), continuity = finite(data.get(a * 4 + 1)), bias = finite(data.get(a * 4 + 2));
		boolean first = i == 0, last = i == c.times.length - 1;
		double before = first ? 0 : (c.values[i] - c.values[i - 1]) / (c.times[i] - c.times[i - 1]);
		double after = last ? 0 : (c.values[i + 1] - c.values[i]) / (c.times[i + 1] - c.times[i]);
		double turn = right ? continuity : -continuity;
		return (float) ((1 - tension) * (first || last ? 1 : 0.5) * ((1 + bias) * (1 + turn) * before + (1 - bias) * (1 - turn) * after));
	}

	/** The slope at key {@code i} that an automatic tangent has. */
	private static float automatic(Curve c, int i, int flags) {
		boolean first = i == 0, last = i == c.times.length - 1, progressive = (flags & PROGRESSIVE) != 0;
		if (first && last || progressive && (first || last)) {
			return 0;
		}
		double v = c.values[i], before = first ? v : c.values[i - 1], after = last ? v : c.values[i + 1];
		double left = first ? 0 : c.times[i] - c.times[i - 1], right = last ? 0 : c.times[i + 1] - c.times[i];
		if ((flags & CLAMP) != 0 && (!first && Math.abs(v - before) < 1e-4 || !last && Math.abs(after - v) < 1e-4)) {
			return 0;
		}
		double slope = (after - before) / (left + right);
		if (progressive) {
			// Not so steep that the curve would go beyond the keys around it.
			double sign = Math.signum(slope);
			double most = Math.min(sign * (v - before) / (left * c.tangents[i * 4 - 1]), sign * (after - v) / (right * c.tangents[i * 4 + 2]));
			slope = sign * Math.max(0, Math.min(Math.abs(slope), Double.isNaN(most) ? 0 : most));
		}
		return (float) slope;
	}

	// Matrices, row by row

	/** The order the axes are turned in, first to last, for each RotationOrder. */
	private static final int[][] ORDERS = {{0, 1, 2}, {0, 2, 1}, {1, 2, 0}, {1, 0, 2}, {2, 0, 1}, {2, 1, 0}};

	private static void rotation(double[] degrees, int order, double[] out) {
		int[] axes = ORDERS[order >= 0 && order < ORDERS.length ? order : 0];
		Arrays.fill(out, 0);
		out[0] = out[4] = out[8] = 1;
		for (int axis : axes) {
			double angle = Math.toRadians(degrees[axis]);
			if (angle == 0) {
				continue;
			}
			double s = Math.sin(angle), c = Math.cos(angle);
			int a = (axis + 1) % 3 * 3, b = (axis + 2) % 3 * 3;
			for (int k = 0; k < 3; k++) {
				double x = out[a + k], y = out[b + k];
				out[a + k] = c * x - s * y;
				out[b + k] = s * x + c * y;
			}
		}
	}

	private static void multiply(double[] a, double[] b, double[] out) {
		for (int r = 0; r < 9; r += 3) {
			for (int c = 0; c < 3; c++) {
				out[r + c] = a[r] * b[c] + a[r + 1] * b[3 + c] + a[r + 2] * b[6 + c];
			}
		}
	}

	/** a^T * b. */
	private static void transposeMultiply(double[] a, double[] b, double[] out) {
		for (int r = 0; r < 3; r++) {
			for (int c = 0; c < 3; c++) {
				out[r * 3 + c] = a[r] * b[c] + a[3 + r] * b[3 + c] + a[6 + r] * b[6 + c];
			}
		}
	}
}
