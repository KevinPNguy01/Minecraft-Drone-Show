package com.droneshow.show;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.MalformedJsonException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Reads glTF 2.0 scenes (.glb, or .gltf with its data in other files or inside it), which nearly every 3D program
 * exports. All of the file's animations play together, as many exporters write one per object; where two animate the
 * same thing, the first one counts. glTF's axes and units are the show's: Y up, the front on +Z, meters.
 *
 * <p>A drone's color is its material's emission, or if it never glows, its base color; or its light's color. They may be
 * animated (KHR_animation_pointer). Textures, vertex colors, cameras, skins, morph targets and instances
 * (EXT_mesh_gpu_instancing) aren't used.
 *
 * <p>Nothing is unpacked: after checking that they're all there, animations are read from the file's own bytes while
 * sampling. So a small file can't claim to have more data than fits in memory.
 */
final class GltfImporter {
	private static final int GLB_MAGIC = 0x46546C67, GLB_JSON = 0x4E4F534A, GLB_BIN = 0x004E4942;
	/** glTF's numbers for types of numbers. */
	private static final int BYTE = 5120, UNSIGNED_BYTE = 5121, SHORT = 5122, UNSIGNED_SHORT = 5123, UNSIGNED_INT = 5125, FLOAT = 5126;
	/** Limits, so a broken or malicious file can't fill the memory or take forever. */
	private static final int MAX_JSON_DEPTH = 64;
	private static final long MAX_JSON_MEMORY = Math.min(1L << 30, Runtime.getRuntime().maxMemory() / 4);
	private static final long MAX_NUMBERS = 400_000_000L;
	private static final double MAX_WORK = 1e9;
	/** Farthest a drone can be from the scene's origin, in meters. */
	private static final double MAX_DISTANCE = 1e7;
	/** Parts of the JSON that aren't used, and can be big. */
	private static final Set<String> SKIPPED = Set.of("extras", "images", "textures", "skins", "min", "max");
	private static final double[] ZERO = {0, 0, 0}, ONE = {1, 1, 1}, NO_ROTATION = {0, 0, 0, 1};

	private final Map<String, byte[]> files;
	private final String main;
	private final JsonObject root;
	/** A .glb's own data. */
	private @Nullable ByteBuffer binary;
	private final JsonArray accessorDefs, viewDefs, bufferDefs, materialDefs, lightDefs, meshDefs;
	private final Accessor[] accessors;
	private final ByteBuffer[] buffers;
	private final Paint[] materials, lights;
	/** The color of everything without a material. */
	private final Paint plain = new Paint(ZERO, 1, ONE, false);
	private long jsonMemory, numbers;
	/** The animations' first and last time. */
	private double start = Double.POSITIVE_INFINITY, end = Double.NEGATIVE_INFINITY;

	static DroneShow load(String id, Map<String, byte[]> files, String main, ShowOptions options) throws IOException {
		GltfImporter file = new GltfImporter(files, main);
		List<Scene.Node> nodes = file.nodes();
		if (file.end() == 0 && options.include().isEmpty()) {
			throw new IOException("nothing in it is animated (when exporting it, turn on animations)");
		}
		return Scene.show(id, id, nodes, file.end(), options);
	}

	GltfImporter(Map<String, byte[]> files, String main) throws IOException {
		this.files = files;
		this.main = main;
		byte[] bytes = files.get(main);
		if (bytes == null) {
			throw new IOException(main + " is missing");
		}
		this.root = bytes.length >= 4 && little(bytes).getInt(0) == GLB_MAGIC ? this.readGlb(bytes) : this.readJson(bytes, 0, bytes.length);
		String version = string(object(this.root, "asset"), "version", "2.0");
		if (!version.startsWith("2.")) {
			throw new IOException("it's a glTF " + version + " file, but only glTF 2.0 can be played");
		}
		this.accessorDefs = array(this.root, "accessors");
		this.viewDefs = array(this.root, "bufferViews");
		this.bufferDefs = array(this.root, "buffers");
		this.materialDefs = array(this.root, "materials");
		this.lightDefs = array(extension(this.root, "KHR_lights_punctual"), "lights");
		this.meshDefs = array(this.root, "meshes");
		this.accessors = new Accessor[this.accessorDefs.size()];
		this.buffers = new ByteBuffer[this.bufferDefs.size()];
		this.materials = new Paint[this.materialDefs.size()];
		this.lights = new Paint[this.lightDefs.size()];
	}

	// ---- The file ----

	private static ByteBuffer little(byte[] bytes) {
		return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
	}

	private JsonObject readGlb(byte[] bytes) throws IOException {
		ByteBuffer glb = little(bytes);
		if (bytes.length < 20) {
			throw new IOException("the .glb file is incomplete (" + bytes.length + " bytes)");
		}
		if (glb.getInt(4) != 2) {
			throw new IOException("it's a glTF " + glb.getInt(4) + " file, but only glTF 2.0 can be played");
		}
		long length = Integer.toUnsignedLong(glb.getInt(8));
		if (length > bytes.length) {
			throw new IOException("the .glb file is incomplete (" + bytes.length + " of " + length + " bytes)");
		}
		JsonObject json = null;
		long at = 12;
		while (at + 8 <= length) {
			long size = Integer.toUnsignedLong(glb.getInt((int) at));
			int type = glb.getInt((int) at + 4);
			at += 8;
			if (at + size > length) {
				throw damaged("a part of it is longer than the file");
			}
			if (type == GLB_JSON && json == null) {
				json = this.readJson(bytes, (int) at, (int) size);
			} else if (type == GLB_BIN && this.binary == null) {
				this.binary = slice(glb, at, size);
			}
			at += size;
		}
		if (json == null) {
			throw damaged("it has no scene");
		}
		return json;
	}

	private JsonObject readJson(byte[] bytes, int offset, int length) throws IOException {
		try (JsonReader json = new JsonReader(new InputStreamReader(new ByteArrayInputStream(bytes, offset, length), StandardCharsets.UTF_8))) {
			if (this.readValue(json, new HashMap<>(), 0) instanceof JsonObject object) {
				return object;
			}
		} catch (MalformedJsonException | EOFException | IllegalStateException | NumberFormatException e) {
			throw new IOException(damaged(String.valueOf(e.getMessage()).lines().findFirst().orElse("")).getMessage(), e);
		}
		throw damaged("it isn't a JSON object");
	}

	/** Reads what's next, with the same text for keys that are the same. Keeps count of the memory it takes. */
	private JsonElement readValue(JsonReader json, Map<String, String> keys, int depth) throws IOException {
		if (depth > MAX_JSON_DEPTH) {
			throw new IOException("the glTF file is too deeply nested");
		}
		switch (json.peek()) {
			case BEGIN_OBJECT -> {
				this.takeMemory(128);
				JsonObject object = new JsonObject();
				json.beginObject();
				while (json.hasNext()) {
					String key = json.nextName();
					if (SKIPPED.contains(key)) {
						json.skipValue();
						continue;
					}
					String known = keys.putIfAbsent(key, key);
					this.takeMemory(known == null ? 160 + 2L * key.length() : 64);
					object.add(known == null ? key : known, this.readValue(json, keys, depth + 1));
				}
				json.endObject();
				return object;
			}
			case BEGIN_ARRAY -> {
				this.takeMemory(64);
				JsonArray array = new JsonArray();
				json.beginArray();
				while (json.hasNext()) {
					this.takeMemory(12);
					array.add(this.readValue(json, keys, depth + 1));
				}
				json.endArray();
				return array;
			}
			case NUMBER -> {
				this.takeMemory(40);
				return new JsonPrimitive(json.nextDouble());
			}
			case STRING -> {
				String text = json.nextString();
				this.takeMemory(80 + 2L * text.length());
				return new JsonPrimitive(text);
			}
			case BOOLEAN -> {
				this.takeMemory(16);
				return new JsonPrimitive(json.nextBoolean());
			}
			default -> {
				json.skipValue();
				return JsonNull.INSTANCE;
			}
		}
	}

	private void takeMemory(long bytes) throws IOException {
		this.jsonMemory += bytes;
		if (this.jsonMemory > MAX_JSON_MEMORY) {
			throw new IOException("the glTF file has too many objects for the game's memory");
		}
	}

	private static IOException damaged(String what) {
		return new IOException("the glTF file is damaged (" + what + ")");
	}

	private static @Nullable JsonObject object(@Nullable JsonObject in, String key) throws IOException {
		JsonElement v = in == null ? null : in.get(key);
		if (v == null || v.isJsonNull()) {
			return null;
		}
		if (v instanceof JsonObject object) {
			return object;
		}
		throw damaged("\"" + key + "\" isn't an object");
	}

	private static JsonArray array(@Nullable JsonObject in, String key) throws IOException {
		JsonElement v = in == null ? null : in.get(key);
		if (v == null || v.isJsonNull()) {
			return new JsonArray();
		}
		if (v instanceof JsonArray array) {
			return array;
		}
		throw damaged("\"" + key + "\" isn't a list");
	}

	private static JsonObject item(JsonArray list, int i, String what) throws IOException {
		if (i >= 0 && i < list.size() && list.get(i) instanceof JsonObject object) {
			return object;
		}
		throw damaged(what + " " + i + " doesn't exist");
	}

	private static String string(@Nullable JsonObject in, String key, String missing) {
		return in != null && in.get(key) instanceof JsonPrimitive p && p.isString() ? p.getAsString() : missing;
	}

	private static double number(@Nullable JsonObject in, String key, double missing) throws IOException {
		return in == null || !in.has(key) ? missing : number(in.get(key), key);
	}

	private static double number(JsonElement v, String what) throws IOException {
		if (v instanceof JsonPrimitive p && p.isNumber() && Double.isFinite(p.getAsDouble())) {
			return p.getAsDouble();
		}
		throw damaged("\"" + what + "\" isn't a number");
	}

	/** A count, offset or index: a whole number from 0, or {@code missing}. */
	private static int whole(JsonObject in, String key, int missing) throws IOException {
		return in.has(key) ? whole(in.get(key), key) : missing;
	}

	private static int whole(JsonElement v, String what) throws IOException {
		double n = number(v, what);
		if (n < 0 || n > Integer.MAX_VALUE || n != Math.rint(n)) {
			throw damaged("\"" + what + "\" is " + n);
		}
		return (int) n;
	}

	/** As many numbers as {@code missing} has. */
	private static double[] numbers(@Nullable JsonObject in, String key, double[] missing) throws IOException {
		if (in == null || !in.has(key)) {
			return missing;
		}
		JsonArray array = array(in, key);
		if (array.size() < missing.length) {
			throw damaged("\"" + key + "\" has too few numbers");
		}
		double[] out = new double[missing.length];
		for (int i = 0; i < out.length; i++) {
			out[i] = number(array.get(i), key);
		}
		return out;
	}

	private static @Nullable JsonObject extension(@Nullable JsonObject in, String name) throws IOException {
		return object(object(in, "extensions"), name);
	}

	// ---- Buffers and accessors ----

	private static ByteBuffer slice(ByteBuffer data, long offset, long length) throws IOException {
		if (offset + length > data.limit()) {
			throw damaged("or incomplete: it should have " + (offset + length) + " bytes of data, but has " + data.limit());
		}
		return data.slice((int) offset, (int) length).order(ByteOrder.LITTLE_ENDIAN);
	}

	private ByteBuffer buffer(int i) throws IOException {
		String uri = string(item(this.bufferDefs, i, "buffer"), "uri", "");
		if (this.buffers[i] == null) {
			if (!uri.isEmpty()) {
				this.buffers[i] = little(this.resolve(uri));
			} else if (i == 0 && this.binary != null) {
				this.buffers[i] = this.binary;
			} else {
				throw damaged("buffer " + i + " has no data");
			}
		}
		return this.buffers[i];
	}

	private byte[] resolve(String uri) throws IOException {
		if (uri.regionMatches(true, 0, "data:", 0, 5)) {
			int comma = uri.indexOf(',');
			if (comma < 0) {
				throw damaged("a data URI has no data");
			}
			String data = uri.substring(comma + 1);
			if (!uri.substring(0, comma).toLowerCase(Locale.ROOT).endsWith(";base64")) {
				return unescape(data);
			}
			try {
				return Base64.getDecoder().decode(data.indexOf('%') < 0 ? data.getBytes(StandardCharsets.ISO_8859_1) : unescape(data));
			} catch (IllegalArgumentException e) {
				throw damaged("a data URI isn't base64: " + e.getMessage());
			}
		}
		String folder = this.main.substring(0, this.main.lastIndexOf('/') + 1);
		String wanted = join(folder, new String(unescape(uri), StandardCharsets.UTF_8));
		byte[] bytes = this.files.get(wanted);
		if (bytes == null) {
			bytes = this.files.get(join(folder, uri)); // not every exporter escapes names
		}
		for (Map.Entry<String, byte[]> file : this.files.entrySet()) {
			if (bytes == null && file.getKey().equalsIgnoreCase(wanted)) {
				bytes = file.getValue();
			}
		}
		if (bytes == null) {
			throw new IOException("its data file \"" + wanted + "\" is missing. Keep a .gltf and its other files together in one folder or zip, "
				+ "or export the scene as a .glb, which is a single file");
		}
		return bytes;
	}

	/** {@code path} in {@code folder}, without any "." and "..". */
	private static String join(String folder, String path) {
		Deque<String> parts = new ArrayDeque<>();
		for (String part : (folder + path.replace('\\', '/')).split("/")) {
			if (part.equals("..")) {
				parts.pollLast();
			} else if (!part.isEmpty() && !part.equals(".")) {
				parts.addLast(part);
			}
		}
		return String.join("/", parts);
	}

	/** Decodes a URI's %20s. */
	private static byte[] unescape(String s) {
		byte[] in = s.getBytes(StandardCharsets.UTF_8);
		ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
		for (int i = 0; i < in.length; i++) {
			int high = in[i] == '%' && i + 2 < in.length ? Character.digit(in[i + 1], 16) : -1;
			int low = high >= 0 ? Character.digit(in[i + 2], 16) : -1;
			if (low >= 0) {
				out.write(high << 4 | low);
				i += 2;
			} else {
				out.write(in[i]);
			}
		}
		return out.toByteArray();
	}

	/** A buffer view's bytes. */
	private ByteBuffer view(int i) throws IOException {
		JsonObject def = item(this.viewDefs, i, "buffer view");
		int buffer = whole(def, "buffer", -1);
		for (String compression : List.of("EXT_meshopt_compression", "KHR_meshopt_compression")) {
			if (extension(def, compression) == null) {
				continue;
			}
			// Such a view's own buffer may have an uncompressed copy of the data, or nothing.
			JsonObject bufferDef = item(this.bufferDefs, buffer, "buffer");
			boolean empty = extension(bufferDef, compression) != null || buffer != 0 || this.binary == null;
			if (empty && string(bufferDef, "uri", "").isEmpty()) {
				throw new IOException("its animations are compressed with meshopt, which can't be read. Export them without compression");
			}
		}
		return slice(this.buffer(buffer), whole(def, "byteOffset", 0), whole(def, "byteLength", 0));
	}

	/** Numbers in the file: {@code count} times 1 (SCALAR) to 4 (VEC4), some of which are somewhere else if it's sparse. */
	private static final class Accessor {
		final int count, size;
		private final int type, width, stride;
		private final boolean normalized;
		/** Null: all zeros. */
		private final @Nullable ByteBuffer data;
		/** The sparse ones: which they are, in order, and their values. */
		private @Nullable ByteBuffer changed, changes;
		private int changeCount, changedType;
		/** Whether the numbers were found to be in order, so they can be times. */
		boolean increasing;

		Accessor(int count, int size, int type, int stride, boolean normalized, @Nullable ByteBuffer data) {
			this.count = count;
			this.size = size;
			this.type = type;
			this.width = width(type);
			this.stride = stride;
			this.normalized = normalized;
			this.data = data;
		}

		/** How many bytes a number has. */
		static int width(int type) {
			return switch (type) {
				case BYTE, UNSIGNED_BYTE -> 1;
				case SHORT, UNSIGNED_SHORT -> 2;
				case UNSIGNED_INT, FLOAT -> 4;
				default -> 0;
			};
		}

		double get(int i, int c) {
			int low = 0, high = this.changeCount - 1;
			while (low <= high) {
				int middle = low + high >>> 1;
				long at = this.changedIndex(middle);
				if (at == i) {
					return this.value(this.changes, (middle * this.size + c) * this.width);
				}
				if (at < i) {
					low = middle + 1;
				} else {
					high = middle - 1;
				}
			}
			return this.data == null ? 0 : this.value(this.data, i * this.stride + c * this.width);
		}

		long changedIndex(int i) {
			return (long) read(this.changed, i * width(this.changedType), this.changedType);
		}

		private double value(ByteBuffer from, int at) {
			double v = read(from, at, this.type);
			if (!this.normalized) {
				return v;
			}
			return switch (this.type) {
				case BYTE -> Math.max(v / 127, -1);
				case UNSIGNED_BYTE -> v / 255;
				case SHORT -> Math.max(v / 32767, -1);
				case UNSIGNED_SHORT -> v / 65535;
				default -> v;
			};
		}

		private static double read(ByteBuffer from, int at, int type) {
			return switch (type) {
				case BYTE -> from.get(at);
				case UNSIGNED_BYTE -> from.get(at) & 0xFF;
				case SHORT -> from.getShort(at);
				case UNSIGNED_SHORT -> from.getShort(at) & 0xFFFF;
				case UNSIGNED_INT -> Integer.toUnsignedLong(from.getInt(at));
				default -> from.getFloat(at);
			};
		}

		/** Whether these are numbers, which floats don't have to be. */
		boolean finite(@Nullable ByteBuffer from, int items, int step) {
			for (int i = 0; from != null && this.type == FLOAT && i < items; i++) {
				for (int c = 0; c < this.size; c++) {
					if (!Float.isFinite(from.getFloat(i * step + c * 4))) {
						return false;
					}
				}
			}
			return true;
		}
	}

	/** Accessor {@code i}, after checking that all of it is in the file. */
	private Accessor accessor(int i) throws IOException {
		JsonObject def = item(this.accessorDefs, i, "accessor");
		if (this.accessors[i] == null) {
			this.accessors[i] = this.readAccessor(i, def);
		}
		return this.accessors[i];
	}

	private Accessor readAccessor(int i, JsonObject def) throws IOException {
		int count = whole(def, "count", 0), type = whole(def, "componentType", 0);
		int size = switch (string(def, "type", "")) {
			case "SCALAR" -> 1;
			case "VEC2" -> 2;
			case "VEC3" -> 3;
			case "VEC4" -> 4;
			default -> 0;
		};
		int bytes = size * Accessor.width(type), stride = bytes;
		if (count == 0 || bytes == 0) {
			throw damaged("accessor " + i + " has no numbers");
		}
		this.numbers += (long) count * size;
		if (this.numbers > MAX_NUMBERS) {
			throw new IOException("its animations have too much data");
		}
		ByteBuffer data = null;
		if (def.has("bufferView")) {
			int view = whole(def, "bufferView", -1);
			data = this.view(view);
			stride = whole(item(this.viewDefs, view, "buffer view"), "byteStride", 0);
			stride = stride == 0 ? bytes : stride;
			if (stride < bytes) {
				throw damaged("accessor " + i + "'s numbers overlap");
			}
			data = slice(data, whole(def, "byteOffset", 0), stride * (count - 1L) + bytes);
		}
		boolean normalized = def.get("normalized") instanceof JsonPrimitive p && p.isBoolean() && p.getAsBoolean();
		Accessor a = new Accessor(count, size, type, stride, normalized, data);
		JsonObject sparse = object(def, "sparse");
		if (sparse != null) {
			this.readSparse(a, i, sparse);
		}
		if (!a.finite(data, count, stride) || !a.finite(a.changes, a.changeCount, bytes)) {
			throw damaged("accessor " + i + " has numbers that aren't");
		}
		return a;
	}

	private void readSparse(Accessor a, int i, JsonObject sparse) throws IOException {
		int count = whole(sparse, "count", 0);
		JsonObject indices = object(sparse, "indices"), values = object(sparse, "values");
		int type = indices == null ? 0 : whole(indices, "componentType", 0);
		if (count > a.count || values == null || type != UNSIGNED_BYTE && type != UNSIGNED_SHORT && type != UNSIGNED_INT) {
			throw damaged("accessor " + i + "'s sparse data can't be read");
		}
		a.changed = slice(this.view(whole(indices, "bufferView", -1)), whole(indices, "byteOffset", 0), (long) count * Accessor.width(type));
		a.changes = slice(this.view(whole(values, "bufferView", -1)), whole(values, "byteOffset", 0), (long) count * a.size * a.width);
		a.changedType = type;
		a.changeCount = count;
		long before = -1;
		for (int k = 0; k < count; k++) {
			long at = a.changedIndex(k);
			if (at <= before || at >= a.count) {
				throw damaged("accessor " + i + "'s sparse data isn't in order");
			}
			before = at;
		}
	}

	// ---- Animations ----

	private enum Interpolation {
		LINEAR, STEP, CUBICSPLINE
	}

	/** Something animated: values at times. {@code rotation}: they're quaternions. */
	private record Channel(Accessor times, Accessor values, Interpolation interpolation, boolean rotation) {
		/** A number of key {@code i}'s value. In cubic splines, {@code part} 0 and 2 are the tangents before and after. */
		private double key(int i, int part, int c) {
			return this.interpolation == Interpolation.CUBICSPLINE ? this.values.get(i * 3 + part, c) : this.values.get(i, c);
		}

		private double time(int i) {
			return this.times.get(i, 0);
		}

		boolean everPositive() {
			for (int i = 0; i < this.times.count; i++) {
				for (int c = 0; c < this.values.size; c++) {
					if (this.key(i, 1, c) > 0) {
						return true;
					}
				}
			}
			return false;
		}

		/** The value at {@code time}. {@code cursors[at]} is where the previous time was found. */
		void sample(double time, int[] cursors, int at, double[] out) {
			if (this.interpolation == Interpolation.STEP) {
				time = nudge(time);
			}
			int i = this.find(time, cursors[at]);
			cursors[at] = i;
			int size = this.values.size;
			double from = this.time(i), length = i + 1 < this.times.count ? this.time(i + 1) - from : 0;
			if (this.interpolation == Interpolation.STEP || time <= from || length <= 0) {
				for (int c = 0; c < size; c++) {
					out[c] = this.key(i, 1, c);
				}
				return;
			}
			double f = (time - from) / length;
			switch (this.interpolation) {
				case CUBICSPLINE -> {
					double f2 = f * f, f3 = f2 * f;
					for (int c = 0; c < size; c++) {
						out[c] = (2 * f3 - 3 * f2 + 1) * this.key(i, 1, c) + length * (f3 - 2 * f2 + f) * this.key(i, 2, c)
							+ (3 * f2 - 2 * f3) * this.key(i + 1, 1, c) + length * (f3 - f2) * this.key(i + 1, 0, c);
					}
				}
				default -> {
					if (this.rotation) {
						this.slerp(i, f, out);
						return;
					}
					for (int c = 0; c < size; c++) {
						double a = this.key(i, 1, c);
						out[c] = a + (this.key(i + 1, 1, c) - a) * f;
					}
				}
			}
		}

		/** A moment after {@code time}: the file's times are rounded, which shouldn't delay a step by a whole sample. */
		static double nudge(double time) {
			return time + 2 * Math.ulp((float) time);
		}

		/** The last key at or before {@code t}, or the first one. */
		private int find(double t, int cursor) {
			int low = 0, high = this.times.count - 1;
			if (this.time(cursor) <= t) {
				for (low = cursor; low <= cursor + 1; low++) {
					if (low == high || this.time(low + 1) > t) {
						return low;
					}
				}
			}
			while (low < high) {
				int middle = low + high + 1 >>> 1;
				if (this.time(middle) <= t) {
					low = middle;
				} else {
					high = middle - 1;
				}
			}
			return low;
		}

		/** Turns evenly from key {@code i} to the next, the short way around. */
		private void slerp(int i, double f, double[] out) {
			double aa = 0, bb = 0, ab = 0;
			for (int c = 0; c < 4; c++) {
				double a = this.key(i, 1, c), b = this.key(i + 1, 1, c);
				aa += a * a;
				bb += b * b;
				ab += a * b;
			}
			double lengths = Math.sqrt(aa) * Math.sqrt(bb), cos = lengths > 0 ? Math.abs(ab) / lengths : 1;
			double wa = 1 - f, wb = f;
			if (cos < 0.999999) {
				double angle = Math.acos(cos), sin = Math.sin(angle);
				wa = Math.sin(wa * angle) / sin;
				wb = Math.sin(wb * angle) / sin;
			}
			wa = aa > 0 ? wa / Math.sqrt(aa) : 0;
			wb = bb > 0 ? wb / Math.sqrt(bb) : 0;
			for (int c = 0; c < 4; c++) {
				out[c] = this.key(i, 1, c) * wa + this.key(i + 1, 1, c) * (ab < 0 ? -wb : wb);
			}
		}
	}

	private void readAnimations(Element[] elements) throws IOException {
		JsonArray animations = array(this.root, "animations");
		for (int a = 0; a < animations.size(); a++) {
			JsonObject animation = item(animations, a, "animation");
			JsonArray samplers = array(animation, "samplers"), channels = array(animation, "channels");
			for (int c = 0; c < channels.size(); c++) {
				JsonObject channel = item(channels, c, "animation channel");
				JsonObject target = object(channel, "target");
				String path = string(target, "path", "");
				int sampler = whole(channel, "sampler", -1);
				if (path.equals("pointer")) {
					String pointer = string(extension(target, "KHR_animation_pointer"), "pointer", "");
					this.animate(elements, pointer.split("/", 8), samplers, sampler);
				} else if (target != null && target.has("node")) {
					this.animate(elements, new String[] {"", "nodes", String.valueOf(whole(target, "node", -1)), path}, samplers, sampler);
				}
			}
		}
	}

	/** Connects an animation to what it animates, if that's used and isn't animated already. {@code path} starts with a "". */
	private void animate(Element[] elements, String[] path, JsonArray samplers, int sampler) throws IOException {
		if (path.length == 4 && path[1].equals("nodes")) {
			Element e = elements[index(path[2], elements.length, "node")];
			if (e == null || !e.used) {
				return;
			}
			switch (path[3]) {
				case "translation" -> e.move = e.move != null ? e.move : this.channel(samplers, sampler, 3, false);
				case "rotation" -> e.turn = e.turn != null ? e.turn : this.channel(samplers, sampler, 4, true);
				case "scale" -> e.grow = e.grow != null ? e.grow : this.channel(samplers, sampler, 3, false);
				default -> {
				}
			}
		} else if (path.length >= 4 && path[1].equals("materials")) {
			Paint p = this.materials[index(path[2], this.materials.length, "material")];
			if (p == null) {
				return;
			}
			switch (String.join("/", List.of(path).subList(3, path.length))) {
				case "emissiveFactor" -> p.glow = p.glow != null ? p.glow : this.channel(samplers, sampler, 3, false);
				case "extensions/KHR_materials_emissive_strength/emissiveStrength" ->
					p.strength = p.strength != null ? p.strength : this.channel(samplers, sampler, 1, false);
				case "pbrMetallicRoughness/baseColorFactor" -> p.base = p.base != null ? p.base : this.channel(samplers, sampler, 4, false);
				default -> {
				}
			}
		} else if (path.length == 6 && path[1].equals("extensions") && path[2].equals("KHR_lights_punctual") && path[3].equals("lights")) {
			Paint p = this.lights[index(path[4], this.lights.length, "light")];
			if (p == null) {
				return;
			}
			switch (path[5]) {
				case "color" -> p.glow = p.glow != null ? p.glow : this.channel(samplers, sampler, 3, false);
				case "intensity" -> p.strength = p.strength != null ? p.strength : this.channel(samplers, sampler, 1, false);
				default -> {
				}
			}
		}
	}

	private static int index(String text, int size, String what) throws IOException {
		try {
			int i = Integer.parseInt(text);
			if (i >= 0 && i < size) {
				return i;
			}
		} catch (NumberFormatException e) {
			// as bad as one that doesn't exist
		}
		throw damaged("it animates " + what + " " + text + ", which doesn't exist");
	}

	/** Animation sampler {@code i}, whose values have {@code size} numbers. */
	private Channel channel(JsonArray samplers, int i, int size, boolean rotation) throws IOException {
		JsonObject sampler = item(samplers, i, "animation sampler");
		String kind = string(sampler, "interpolation", "LINEAR");
		Interpolation interpolation = switch (kind) {
			case "LINEAR" -> Interpolation.LINEAR;
			case "STEP" -> Interpolation.STEP;
			case "CUBICSPLINE" -> Interpolation.CUBICSPLINE;
			default -> throw damaged("it has an animation of the unknown kind " + kind);
		};
		int input = whole(sampler, "input", -1), output = whole(sampler, "output", -1);
		Accessor times = this.accessor(input), values = this.accessor(output);
		if (times.size != 1 || times.data == null) {
			throw damaged("accessor " + input + " isn't a list of times");
		}
		for (int k = 1; !times.increasing && k < times.count; k++) {
			if (times.get(k, 0) < times.get(k - 1, 0)) {
				throw damaged("an animation goes back in time");
			}
		}
		times.increasing = true;
		if (values.size != size || values.count != times.count * (interpolation == Interpolation.CUBICSPLINE ? 3L : 1L)) {
			throw damaged("an animation has " + values.count + " values of " + values.size + " numbers for " + times.count + " times");
		}
		this.start = Math.min(this.start, times.get(0, 0));
		this.end = Math.max(this.end, times.get(times.count - 1, 0));
		return new Channel(times, values, interpolation, rotation);
	}

	/** How long the animations are, in seconds. Not 4.0000001, which would take another sample. */
	double end() {
		return this.end > this.start ? Math.rint((this.end - this.start) * 1e4) / 1e4 : 0;
	}

	// ---- Colors ----

	/** A material's color, which is its emission, or if it never glows, its base color; or a light's. */
	private static final class Paint {
		private final double[] glowColor, baseColor;
		private final double glowStrength;
		private final boolean light;
		/** Animations of the three. */
		private @Nullable Channel glow, strength, base;
		private int glows = -1;

		Paint(double[] glowColor, double glowStrength, double[] baseColor, boolean light) {
			this.glowColor = glowColor;
			this.glowStrength = glowStrength;
			this.baseColor = baseColor;
			this.light = light;
		}

		/** Whether it ever glows. */
		private boolean glows() {
			if (this.glows < 0) {
				double[] c = this.glowColor;
				boolean color = this.glow != null ? this.glow.everPositive() : c[0] > 0 || c[1] > 0 || c[2] > 0;
				boolean strong = this.strength != null ? this.strength.everPositive() : this.glowStrength > 0;
				this.glows = this.light || color && strong ? 1 : 0;
			}
			return this.glows > 0;
		}

		/** The color at {@code time}. {@code cursors[at]} and the next one are for its animations. */
		int color(double time, int[] cursors, int at, double[] scratch) {
			double k = 1;
			time = Channel.nudge(time); // lights that go off
			if (this.glows()) {
				k = this.glowStrength;
				if (this.strength != null) {
					this.strength.sample(time, cursors, at + 1, scratch);
					k = scratch[0];
				}
				// Below 1 it dims the color; above 1 it only makes it glow more. A light's only says if it's on.
				k = this.light ? k > 0 ? 1 : 0 : Math.clamp(k, 0.0, 1.0);
			}
			Channel channel = this.glows() ? this.glow : this.base;
			double[] rgb = this.glows() ? this.glowColor : this.baseColor;
			if (channel != null) {
				channel.sample(time, cursors, at, scratch);
				rgb = scratch;
			}
			return level(rgb[0] * k) << 16 | level(rgb[1] * k) << 8 | level(rgb[2] * k);
		}

		private static int level(double v) {
			return (int) Math.round(Math.clamp(v, 0.0, 1.0) * 255);
		}
	}

	private Paint material(int i) throws IOException {
		JsonObject def = item(this.materialDefs, i, "material");
		if (this.materials[i] == null) {
			this.materials[i] = new Paint(numbers(def, "emissiveFactor", ZERO),
				number(extension(def, "KHR_materials_emissive_strength"), "emissiveStrength", 1),
				numbers(object(def, "pbrMetallicRoughness"), "baseColorFactor", ONE), false);
		}
		return this.materials[i];
	}

	private Paint light(int i) throws IOException {
		JsonObject def = item(this.lightDefs, i, "light");
		if (this.lights[i] == null) {
			this.lights[i] = new Paint(numbers(def, "color", ONE), number(def, "intensity", 1), ONE, true);
		}
		return this.lights[i];
	}

	// ---- The scene ----

	/** A node of the scene. Transforms are 3x4 matrices, row by row, or null if they change nothing. */
	private static final class Element {
		private final @Nullable Element parent;
		private final double[] translation, rotation, scale;
		/** Set if the file gives a matrix, instead of the above. */
		private final double @Nullable [] matrix;
		private Scene.@Nullable Kind kind;
		private String name = "";
		private int shape;
		private @Nullable Paint paint;
		/** Whether it, or something inside it, may be a drone. */
		private boolean used;
		/** Animations of its translation, rotation and scale. */
		private @Nullable Channel move, turn, grow;
		/** The closest animated node it's inside of, how it's placed inside that, and how many of them there are. */
		private @Nullable Element base;
		private double @Nullable [] toBase;
		private int depth;

		Element(@Nullable Element parent, JsonObject def) throws IOException {
			this.parent = parent;
			if (def.has("matrix")) {
				double[] m = numbers(def, "matrix", new double[16]); // column by column
				this.matrix = new double[] {m[0], m[4], m[8], m[12], m[1], m[5], m[9], m[13], m[2], m[6], m[10], m[14]};
				this.translation = new double[] {m[12], m[13], m[14]};
				this.scale = new double[3];
				this.rotation = decompose(this.matrix, this.scale);
			} else {
				this.matrix = null;
				this.translation = numbers(def, "translation", ZERO);
				this.rotation = numbers(def, "rotation", NO_ROTATION);
				this.scale = numbers(def, "scale", ONE);
			}
		}

		private boolean animated() {
			return this.move != null || this.turn != null || this.grow != null;
		}

		/** Finds its {@link #base}. Its parent has to have found its own. */
		void place() {
			if (this.parent != null && this.parent.animated()) {
				this.base = this.parent;
				this.depth = this.parent.depth + 1;
			} else if (this.parent != null) {
				this.base = this.parent.base;
				this.depth = this.parent.depth;
				this.toBase = multiply(this.parent.toBase, this.parent.local());
			}
		}

		private double @Nullable [] local() {
			if (this.matrix != null) {
				return this.matrix;
			}
			if (this.translation == ZERO && this.rotation == NO_ROTATION && this.scale == ONE) {
				return null;
			}
			double[] m = new double[12], axis = new double[3];
			for (int c = 0; c < 3; c++) {
				axis[0] = axis[1] = axis[2] = 0;
				axis[c] = this.scale[c];
				rotate(this.rotation, axis);
				for (int r = 0; r < 3; r++) {
					m[r * 4 + c] = axis[r];
				}
			}
			for (int r = 0; r < 3; r++) {
				m[r * 4 + 3] = this.translation[r];
			}
			return m;
		}
	}

	private static double @Nullable [] multiply(double @Nullable [] a, double @Nullable [] b) {
		if (a == null || b == null) {
			return a == null ? b : a;
		}
		double[] m = new double[12];
		for (int r = 0; r < 12; r += 4) {
			for (int c = 0; c < 4; c++) {
				m[r + c] = a[r] * b[c] + a[r + 1] * b[4 + c] + a[r + 2] * b[8 + c] + (c == 3 ? a[r + 3] : 0);
			}
		}
		return m;
	}

	private static void apply(double @Nullable [] m, double[] p) {
		if (m != null) {
			double x = p[0], y = p[1], z = p[2];
			p[0] = m[0] * x + m[1] * y + m[2] * z + m[3];
			p[1] = m[4] * x + m[5] * y + m[6] * z + m[7];
			p[2] = m[8] * x + m[9] * y + m[10] * z + m[11];
		}
	}

	/** Turns {@code p} by the quaternion {@code q} (x, y, z, w), which may have any length. */
	private static void rotate(double[] q, double[] p) {
		double length = q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3];
		if (length == 0) {
			return;
		}
		double k = 2 / length;
		double x = q[1] * p[2] - q[2] * p[1] + q[3] * p[0], y = q[2] * p[0] - q[0] * p[2] + q[3] * p[1], z = q[0] * p[1] - q[1] * p[0] + q[3] * p[2];
		p[0] += k * (q[1] * z - q[2] * y);
		p[1] += k * (q[2] * x - q[0] * z);
		p[2] += k * (q[0] * y - q[1] * x);
	}

	/** The rotation (a quaternion of any length) in a 3x4 matrix, whose scale goes into {@code scale}. */
	private static double[] decompose(double[] m, double[] scale) {
		for (int c = 0; c < 3; c++) {
			scale[c] = Math.sqrt(m[c] * m[c] + m[4 + c] * m[4 + c] + m[8 + c] * m[8 + c]);
		}
		double determinant = m[0] * (m[5] * m[10] - m[6] * m[9]) - m[1] * (m[4] * m[10] - m[6] * m[8]) + m[2] * (m[4] * m[9] - m[5] * m[8]);
		if (determinant == 0) {
			return NO_ROTATION;
		}
		if (determinant < 0) {
			scale[0] = -scale[0];
		}
		double xx = m[0] / scale[0], yy = m[5] / scale[1], zz = m[10] / scale[2], xy = m[1] / scale[1], yx = m[4] / scale[0];
		double xz = m[2] / scale[2], zx = m[8] / scale[0], yz = m[6] / scale[2], zy = m[9] / scale[1];
		if (xx + yy + zz > 0) {
			return new double[] {zy - yz, xz - zx, yx - xy, 1 + xx + yy + zz};
		} else if (xx >= yy && xx >= zz) {
			return new double[] {1 + xx - yy - zz, yx + xy, xz + zx, zy - yz};
		} else if (yy >= zz) {
			return new double[] {yx + xy, 1 - xx + yy - zz, zy + yz, xz - zx};
		}
		return new double[] {xz + zx, zy + yz, 1 - xx - yy + zz, yx - xy};
	}

	/** The scene's objects. */
	List<Scene.Node> nodes() throws IOException {
		Element[] elements = new Element[array(this.root, "nodes").size()];
		List<Element> found = this.walk(elements);
		this.readAnimations(elements);
		double work = 0;
		for (Element e : found) {
			e.place();
		}
		List<Scene.Node> nodes = new ArrayList<>();
		for (Element e : elements) {
			if (e != null && e.kind != null) {
				work += e.depth + 2;
				nodes.add(new Scene.Node(e.name, e.kind, e.shape, () -> new Flight(e, this.end > this.start ? this.start : 0)));
			}
		}
		// Scene looks at each object a few times, and TrackSampler up to 20 times a second.
		if (work * (200 + Math.clamp(this.end() * 20, 0.0, 24e6 / Math.max(1, nodes.size()))) > MAX_WORK) {
			throw new IOException("the scene is too complicated: its objects are inside too many other moving objects");
		}
		return nodes;
	}

	/** The scene's nodes, parents first. Also puts them in {@code elements} by their number. */
	private List<Element> walk(Element[] elements) throws IOException {
		JsonArray defs = array(this.root, "nodes");
		int[] vertices = new int[this.meshDefs.size()];
		List<Element> found = new ArrayList<>();
		Deque<int[]> open = new ArrayDeque<>(); // nodes and their parents
		for (int node : this.roots(defs)) {
			open.add(new int[] {node, -1});
		}
		while (!open.isEmpty()) {
			int[] next = open.removeLast();
			JsonObject def = item(defs, next[0], "node");
			if (elements[next[0]] != null) {
				throw damaged("node " + next[0] + " is inside two others, or itself");
			}
			Element e = elements[next[0]] = new Element(next[1] < 0 ? null : elements[next[1]], def);
			found.add(e);
			e.name = string(def, "name", "node " + next[0]);
			this.identify(e, def, vertices);
			for (Element u = e; e.kind != null && u != null && !u.used; u = u.parent) {
				u.used = true;
			}
			for (JsonElement child : array(def, "children")) {
				open.add(new int[] {whole(child, "children"), next[0]});
			}
		}
		return found;
	}

	/** What the default scene consists of, or all scenes, or if there are none, every node that isn't inside another. */
	private Set<Integer> roots(JsonArray defs) throws IOException {
		Set<Integer> roots = new LinkedHashSet<>();
		JsonArray scenes = array(this.root, "scenes");
		if (scenes.isEmpty()) {
			boolean[] inside = new boolean[defs.size()];
			for (int i = 0; i < inside.length; i++) {
				for (JsonElement child : array(item(defs, i, "node"), "children")) {
					int c = whole(child, "children");
					item(defs, c, "node");
					inside[c] = true;
				}
			}
			for (int i = 0; i < inside.length; i++) {
				if (!inside[i]) {
					roots.add(i);
				}
			}
			return roots;
		}
		int one = whole(this.root, "scene", -1);
		for (int s = Math.max(0, one); s < (one < 0 ? scenes.size() : one + 1L); s++) {
			for (JsonElement node : array(item(scenes, s, "scene"), "nodes")) {
				roots.add(whole(node, "nodes"));
			}
		}
		return roots;
	}

	/** Finds out what {@code e} is. Cameras aren't anything. {@code vertices}: of each mesh, plus 1, or 0 if not counted yet. */
	private void identify(Element e, JsonObject def, int[] vertices) throws IOException {
		JsonObject light = extension(def, "KHR_lights_punctual");
		if (def.has("mesh")) {
			int i = whole(def, "mesh", -1);
			JsonArray primitives = array(item(this.meshDefs, i, "mesh"), "primitives");
			if (vertices[i] == 0) {
				long count = 0;
				for (int p = 0; p < primitives.size(); p++) {
					JsonObject attributes = object(item(primitives, p, "mesh part"), "attributes");
					if (attributes != null && attributes.has("POSITION")) {
						count += whole(item(this.accessorDefs, whole(attributes, "POSITION", -1), "accessor"), "count", 0);
					}
				}
				vertices[i] = (int) Math.min(count + 1, Integer.MAX_VALUE);
			}
			int material = primitives.isEmpty() ? -1 : whole(item(primitives, 0, "mesh part"), "material", -1);
			e.kind = Scene.Kind.MESH;
			e.shape = vertices[i] - 1;
			e.paint = material < 0 ? this.plain : this.material(material);
		} else if (light != null) {
			e.kind = Scene.Kind.LIGHT;
			e.paint = this.light(whole(light, "light", -1));
		} else if (!def.has("camera")) {
			e.kind = Scene.Kind.EMPTY;
			e.paint = this.plain;
		}
	}

	/** An object's flight through the scene. */
	private static final class Flight implements Track {
		private final Element element;
		private final double start;
		/** Where its animations are: three for itself and for each animated node it's inside of, and two for its color. */
		private final int[] cursors;
		private final double[] scratch = new double[4];

		Flight(Element element, double start) {
			this.element = element;
			this.start = start;
			this.cursors = new int[(element.depth + 1) * 3 + 2];
		}

		@Override
		public void position(double seconds, double[] out) {
			double time = this.start + seconds;
			this.read(this.element.move, this.element.translation, time, 0);
			System.arraycopy(this.scratch, 0, out, 0, 3);
			apply(this.element.toBase, out);
			int at = 3;
			for (Element e = this.element.base; e != null; e = e.base) {
				this.read(e.grow, e.scale, time, at);
				for (int axis = 0; axis < 3; axis++) {
					out[axis] *= this.scratch[axis];
				}
				this.read(e.turn, e.rotation, time, at + 1);
				rotate(this.scratch, out);
				this.read(e.move, e.translation, time, at + 2);
				for (int axis = 0; axis < 3; axis++) {
					out[axis] += this.scratch[axis];
				}
				apply(e.toBase, out);
				at += 3;
			}
			for (int axis = 0; axis < 3; axis++) {
				if (!(Math.abs(out[axis]) < MAX_DISTANCE)) {
					throw new IllegalStateException("\"" + this.element.name + "\" is too far away");
				}
			}
		}

		private void read(@Nullable Channel channel, double[] still, double time, int cursor) {
			if (channel != null) {
				channel.sample(time, this.cursors, cursor, this.scratch);
			} else {
				System.arraycopy(still, 0, this.scratch, 0, still.length);
			}
		}

		@Override
		public int color(double seconds) {
			return this.element.paint.color(this.start + seconds, this.cursors, this.cursors.length - 2, this.scratch);
		}
	}
}
