package com.droneshow.show;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.jspecify.annotations.Nullable;

/**
 * A .blend file's contents. It's a dump of Blender's memory: blocks with the addresses they had, and a description of
 * every structure's fields ("DNA"), so that any version's files can be read by name.
 */
final class BlendFile {
	private static final long MAX_UNPACKED_BYTES = 1L << 29;

	/** A field of a structure: where, what, and how many if it's an array. */
	private record Field(int at, String type, boolean pointer, int count) {
	}

	private record Struct(String name, int size, Map<String, Field> fields) {
	}

	/** Blocks of data belong to the object, mesh, action... before them, and only that refers to them. */
	private record Block(String code, int at, int length, int struct, int owner) {
	}

	private final ByteBuffer data;
	private final int pointerSize;
	private final int version;
	private final List<Block> blocks = new ArrayList<>();
	private final Map<Long, Block> ids = new HashMap<>();
	private final List<Map<Long, Block>> owned = new ArrayList<>();
	private final List<Struct> structs = new ArrayList<>();
	private final Map<String, Struct> structsByName = new HashMap<>();

	BlendFile(byte[] file) throws IOException {
		byte[] bytes = unpack(file);
		if (bytes.length < 17 || !text(bytes, 0, 7).equals("BLENDER")) {
			throw new IOException("it isn't a Blender file");
		}
		this.data = ByteBuffer.wrap(bytes);
		boolean large = bytes[7] != '_' && bytes[7] != '-';
		int at = 12;
		if (large) {
			// Since Blender 5.0: the header's size, and the format's version.
			if (!text(bytes, 7, 10).matches("\\d\\d-01v\\d\\d\\d\\d")) {
				throw new IOException("it's from a newer Blender than this mod knows");
			}
			at = Integer.parseInt(text(bytes, 7, 2));
			this.pointerSize = 8;
			this.version = Integer.parseInt(text(bytes, 13, 4));
			this.data.order(ByteOrder.LITTLE_ENDIAN);
		} else {
			this.pointerSize = bytes[7] == '-' ? 8 : 4;
			this.data.order(bytes[8] == 'V' ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN);
			this.version = Integer.parseInt(text(bytes, 9, 3));
		}
		Block dna = null;
		while (at + 4 <= bytes.length) {
			String code = text(bytes, at, 4);
			if (code.equals("ENDB")) {
				break;
			}
			int head = large ? 32 : 16 + this.pointerSize;
			if (bytes.length - at < head) {
				throw new IOException("the file is incomplete");
			}
			long old, length;
			int struct;
			if (large) {
				struct = this.data.getInt(at + 4);
				old = this.data.getLong(at + 8);
				length = this.data.getLong(at + 16);
			} else {
				length = this.data.getInt(at + 4);
				old = this.pointer(at + 8);
				struct = this.data.getInt(at + 8 + this.pointerSize);
			}
			if (length < 0 || length > bytes.length - at - head) {
				throw new IOException("the file is incomplete");
			}
			if (!code.equals("DATA") || this.owned.isEmpty()) {
				this.owned.add(new HashMap<>());
			}
			Block block = new Block(code.replace("\0", ""), at + head, (int) length, struct, this.owned.size() - 1);
			this.blocks.add(block);
			if (code.equals("DNA1")) {
				dna = block;
			} else if (code.equals("DATA")) {
				this.owned.getLast().putIfAbsent(old, block);
			} else {
				this.ids.putIfAbsent(old, block);
			}
			at += head + (int) length;
		}
		if (dna == null) {
			throw new IOException("the file is incomplete");
		}
		this.readStructs(dna);
	}

	private static byte[] unpack(byte[] file) throws IOException {
		if (Zstd.isZstd(file)) {
			return Zstd.decompress(file, MAX_UNPACKED_BYTES);
		}
		if (file.length > 2 && file[0] == 0x1F && file[1] == (byte) 0x8B) {
			try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(file))) {
				byte[] bytes = in.readNBytes((int) MAX_UNPACKED_BYTES + 1);
				if (bytes.length > MAX_UNPACKED_BYTES) {
					throw new IOException("it unpacks to too much data");
				}
				return bytes;
			}
		}
		return file;
	}

	private static String text(byte[] bytes, int at, int length) {
		return new String(bytes, at, length, StandardCharsets.ISO_8859_1);
	}

	private long pointer(int at) {
		return this.pointerSize == 8 ? this.data.getLong(at) : this.data.getInt(at) & 0xFFFFFFFFL;
	}

	/** The DNA block: field names, type names, type sizes, and the structures made of them. */
	private void readStructs(Block dna) throws IOException {
		int[] at = {dna.at + 8};
		String[] names = this.strings(at, dna);
		at[0] = align(at[0], dna) + 4;
		String[] types = this.strings(at, dna);
		at[0] = align(at[0], dna) + 4;
		int[] sizes = new int[types.length];
		for (int i = 0; i < sizes.length; i++, at[0] += 2) {
			sizes[i] = this.data.getShort(at[0]) & 0xFFFF;
		}
		at[0] = align(at[0], dna) + 4;
		int count = this.data.getInt(at[0]);
		at[0] += 4;
		for (int s = 0; s < count; s++) {
			int type = this.data.getShort(at[0]) & 0xFFFF, fields = this.data.getShort(at[0] + 2) & 0xFFFF;
			at[0] += 4;
			Map<String, Field> byName = new HashMap<>();
			int offset = 0;
			for (int f = 0; f < fields; f++, at[0] += 4) {
				int fieldType = this.data.getShort(at[0]) & 0xFFFF;
				String name = names[this.data.getShort(at[0] + 2) & 0xFFFF];
				boolean pointer = name.startsWith("*") || name.startsWith("(");
				String bare = name.replaceAll("[*()]", "");
				int n = 1;
				for (int b = bare.indexOf('['); b >= 0; b = bare.indexOf('[', b + 1)) {
					n = Math.multiplyExact(n, Integer.parseInt(bare.substring(b + 1, bare.indexOf(']', b))));
				}
				bare = bare.indexOf('[') >= 0 ? bare.substring(0, bare.indexOf('[')) : bare;
				byName.put(bare, new Field(offset, types[fieldType], pointer, n));
				offset = Math.addExact(offset, Math.multiplyExact(pointer ? this.pointerSize : sizes[fieldType], n));
			}
			Struct struct = new Struct(types[type], sizes[type], byName);
			this.structs.add(struct);
			this.structsByName.put(struct.name, struct);
		}
	}

	private String[] strings(int[] at, Block dna) throws IOException {
		int count = this.data.getInt(at[0]);
		if (count < 0 || count > dna.length) {
			throw new IOException("the file is damaged");
		}
		at[0] += 4;
		String[] out = new String[count];
		for (int i = 0; i < count; i++) {
			int end = at[0];
			while (this.data.get(end) != 0) {
				end++;
			}
			out[i] = text(this.data.array(), at[0], end - at[0]);
			at[0] = end + 1;
		}
		return out;
	}

	private static int align(int at, Block dna) {
		return dna.at + (at - dna.at + 3 & ~3);
	}

	/** The Blender that saved it, for example 279 or 502. */
	int version() {
		return this.version;
	}

	/** The first block with this code ({@code "GLOB"}), or null. */
	@Nullable
	Ref first(String code) {
		for (Block block : this.blocks) {
			if (block.code.equals(code)) {
				return this.ref(block);
			}
		}
		return null;
	}

	@Nullable
	private Struct struct(Block block) {
		return block.struct >= 0 && block.struct < this.structs.size() ? this.structs.get(block.struct) : null;
	}

	@Nullable
	private Ref ref(@Nullable Block block) {
		Struct type = block == null ? null : this.struct(block);
		return type == null ? null : new Ref(type, block.at, block);
	}

	@Nullable
	private Block find(long address, int owner) {
		if (address == 0) {
			return null;
		}
		Block block = this.owned.get(owner).get(address);
		return block != null ? block : this.ids.get(address);
	}

	/** A structure somewhere in the file. Fields its version doesn't have are 0, empty or null. */
	final class Ref {
		private final Struct struct;
		private final int at;
		private final Block block;

		private Ref(Struct struct, int at, Block block) {
			this.struct = struct;
			this.at = at;
			this.block = block;
		}

		String type() {
			return this.struct.name;
		}

		/** Where it is in the file: no two structures of a kind are at the same place. */
		int at() {
			return this.at;
		}

		boolean has(String name) {
			return this.struct.fields.containsKey(name);
		}

		int integer(String name) {
			return this.integer(name, 0);
		}

		int integer(String name, int index) {
			Field field = this.struct.fields.get(name);
			if (field == null || index >= field.count) {
				return 0;
			}
			int p = this.at + field.at;
			ByteBuffer data = BlendFile.this.data;
			return switch (field.type) {
				case "char", "int8_t" -> data.get(p + index);
				case "uchar", "uint8_t" -> data.get(p + index) & 0xFF;
				case "short" -> data.getShort(p + index * 2);
				case "ushort" -> data.getShort(p + index * 2) & 0xFFFF;
				default -> data.getInt(p + index * 4);
			};
		}

		float number(String name) {
			return this.number(name, 0);
		}

		float number(String name, int index) {
			Field field = this.struct.fields.get(name);
			return field == null || index >= field.count ? 0 : BlendFile.this.data.getFloat(this.at + field.at + index * 4);
		}

		double[] numbers(String name, int count) {
			double[] out = new double[count];
			for (int i = 0; i < count; i++) {
				out[i] = this.number(name, i);
			}
			return out;
		}

		/** Text stored in the structure itself. */
		String text(String name) {
			Field field = this.struct.fields.get(name);
			return field == null || field.pointer ? "" : this.text(this.at + field.at, field.count);
		}

		private String text(int from, int max) {
			int end = from;
			while (end < from + max && BlendFile.this.data.get(end) != 0) {
				end++;
			}
			return new String(BlendFile.this.data.array(), from, end - from, StandardCharsets.UTF_8);
		}

		/** Text the structure points to. */
		String textAt(String name) {
			Block target = this.target(name);
			return target == null ? "" : this.text(target.at, target.length);
		}

		/** An object's, mesh's, material's... name, without the two letters that say which of them it is. */
		String name() {
			Ref id = this.inner("id");
			String name = id == null ? "" : id.text("name");
			return name.length() > 2 ? name.substring(2) : "";
		}

		/** A structure inside this one. */
		@Nullable
		Ref inner(String name) {
			Field field = this.struct.fields.get(name);
			Struct type = field == null || field.pointer ? null : BlendFile.this.structsByName.get(field.type);
			return type == null ? null : new Ref(type, this.at + field.at, this.block);
		}

		@Nullable
		private Block target(String name) {
			Field field = this.struct.fields.get(name);
			return field == null || !field.pointer ? null
				: BlendFile.this.find(BlendFile.this.pointer(this.at + field.at), this.block.owner);
		}

		/** Whether a pointer is set, even to something that isn't in this file. */
		boolean points(String name) {
			Field field = this.struct.fields.get(name);
			return field != null && field.pointer && BlendFile.this.pointer(this.at + field.at) != 0;
		}

		/** What a pointer points to, or null. */
		@Nullable
		Ref ref(String name) {
			return BlendFile.this.ref(this.target(name));
		}

		/** What an array of pointers points to, null where that isn't in the file. */
		List<@Nullable Ref> refs(String name, int count) {
			Block array = this.target(name);
			int size = BlendFile.this.pointerSize;
			List<@Nullable Ref> out = new ArrayList<>();
			for (int i = 0; array != null && i < count && (i + 1L) * size <= array.length; i++) {
				out.add(BlendFile.this.ref(BlendFile.this.find(BlendFile.this.pointer(array.at + i * size), array.owner)));
			}
			return out;
		}

		/** The structures of a linked list. */
		List<Ref> list(String name) {
			List<Ref> out = new ArrayList<>();
			Ref list = this.inner(name);
			Ref next = list == null ? null : list.ref("first");
			while (next != null) {
				if (out.size() > BlendFile.this.blocks.size()) {
					throw new IllegalStateException("a list in it has no end");
				}
				out.add(next);
				next = next.ref("next");
			}
			return out;
		}

		/** From an array of {@code count} structures, some numbers of a field, as one array for each of them. */
		float[][] columns(String name, int count, String field, int... indices) {
			float[][] out = new float[indices.length][0];
			Block array = this.target(name);
			Struct type = array == null ? null : BlendFile.this.struct(array);
			Field f = type == null ? null : type.fields.get(field);
			if (f == null || count <= 0 || (long) count * type.size > array.length) {
				return out;
			}
			for (int k = 0; k < indices.length; k++) {
				out[k] = new float[count];
				for (int i = 0; i < count; i++) {
					out[k][i] = BlendFile.this.data.getFloat(array.at + i * type.size + f.at + indices[k] * 4);
				}
			}
			return out;
		}

		/** The same for a field that is one byte. */
		byte[] column(String name, int count, String field) {
			Block array = this.target(name);
			Struct type = array == null ? null : BlendFile.this.struct(array);
			Field f = type == null ? null : type.fields.get(field);
			if (f == null || count <= 0 || (long) count * type.size > array.length) {
				return new byte[0];
			}
			byte[] out = new byte[count];
			for (int i = 0; i < count; i++) {
				out[i] = BlendFile.this.data.get(array.at + i * type.size + f.at);
			}
			return out;
		}

		/** A byte of an array a pointer points to. */
		int byteAt(String name, int index) {
			Block array = this.target(name);
			return array == null || index >= array.length ? 0 : BlendFile.this.data.get(array.at + index);
		}
	}
}
