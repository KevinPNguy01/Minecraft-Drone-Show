package com.droneshow.show;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Decompresses Zstandard data (RFC 8878), which Java has no reader for and which Blender saves its files with. All
 * frames are joined, skippable ones (Blender's seek table) are left out, and content checksums are checked.
 * Dictionaries aren't supported. The data may come from anywhere: whatever is wrong with it is an IOException.
 */
final class Zstd {
	private static final int MAGIC = 0xFD2FB528;
	/** The last hex digit can be anything. */
	private static final int SKIPPABLE_MAGIC = 0x184D2A50;
	/** The most a block may hold, before or after decompression. */
	private static final int MAX_BLOCK = 128 * 1024;
	/** The longest array Java can be trusted to make. */
	private static final int MAX_ARRAY = Integer.MAX_VALUE - 8;
	private static final int MAX_HUFFMAN_BITS = 11;
	/** How far fast copies may read and write past what they're asked to. */
	private static final int SLACK = 16;
	private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
	private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);

	/** What the codes of one part of the sequences stand for, and the table they have by default. */
	private static final class Codes {
		final int firstBase;
		/** Extra bits per code. A code's values start where those of the code before it end. */
		final int[] extraBits;
		final int maxLog;
		final Fse predefined;

		Codes(int firstBase, int[] extraBits, int maxLog, int predefinedLog, int... predefinedShares) {
			this.firstBase = firstBase;
			this.extraBits = extraBits;
			this.maxLog = maxLog;
			this.predefined = new Fse(predefinedLog);
			this.predefined.build(predefinedShares, predefinedShares.length, predefinedLog, this);
		}
	}

	private static final Codes LITERAL_LENGTHS = new Codes(0, new int[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
			1, 1, 1, 1, 2, 2, 3, 3, 4, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16}, 9, 6,
			4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1, 1, 1, -1, -1, -1, -1);
	private static final Codes OFFSETS = new Codes(1, new int[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
			16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31}, 8, 5,
			1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1);
	private static final Codes MATCH_LENGTHS = new Codes(3, new int[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
			0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14,
			15, 16}, 9, 6,
			1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
			1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1, -1, -1);

	/**
	 * A finite state entropy table. Per state, from the lowest bit: 4 bits for how many bits the next state takes,
	 * 5 for how many extra bits the value has, 11 for the first next state and, from bit 32, the first value.
	 */
	private static final class Fse {
		final long[] entries;
		int log;

		Fse(int maxLog) {
			this.entries = new long[1 << maxLog];
		}

		/** A table that always gives one code. */
		void single(int code, Codes codes) {
			long base = codes.firstBase;
			for (int c = 0; c < code; c++) {
				base += 1L << codes.extraBits[c];
			}
			this.log = 0;
			this.entries[0] = base << 32 | (long) codes.extraBits[code] << 4;
		}

		/**
		 * Fills the table from the symbols' shares of it, which have to add up to its size (-1 is a share below 1).
		 * Without codes, the values are the symbols.
		 */
		void build(int[] shares, int symbols, int log, Codes codes) {
			this.log = log;
			int size = 1 << log, mask = size - 1;
			byte[] symbolOf = new byte[size];
			int[] next = new int[symbols];
			int high = size;
			for (int s = 0; s < symbols; s++) {
				next[s] = Math.abs(shares[s]);
				if (shares[s] == -1) {
					symbolOf[--high] = (byte) s;
				}
			}
			int step = (size >> 1) + (size >> 3) + 3, at = 0;
			for (int s = 0; s < symbols; s++) {
				for (int i = 0; i < shares[s]; i++) {
					symbolOf[at] = (byte) s;
					do {
						at = at + step & mask;
					} while (at >= high);
				}
			}
			long[] bases = new long[symbols];
			long base = codes != null ? codes.firstBase : 0;
			for (int s = 0; s < symbols; s++) {
				bases[s] = base;
				base += codes != null ? 1L << codes.extraBits[s] : 1;
			}
			for (int state = 0; state < size; state++) {
				int s = symbolOf[state] & 255;
				int share = next[s]++;
				int bits = log - (31 - Integer.numberOfLeadingZeros(share));
				int extra = codes != null ? codes.extraBits[s] : 0;
				this.entries[state] = bases[s] << 32 | (long) ((share << bits) - size) << 9 | (long) extra << 4 | bits;
			}
		}
	}

	private final byte[] in;
	/** The next byte to read, and the end of what may be read now (the input or a part of it). */
	private int at, end;
	private byte[] out = new byte[0];
	private int outSize;
	/** The most output that the frames' headers allow, at most the limit. */
	private long outBound;
	private final long limit;

	// The current frame: where its output starts and what its header says.
	private int frameStart;
	/** -1: not given. */
	private long contentSize;
	private int maxBlock;
	private boolean checksum;
	/** The last offsets, which sequences can use again. */
	private int offset1, offset2, offset3;

	// Tables that a frame's blocks can take over from the blocks before; null: none yet.
	private Fse literalLengths, offsets, matchLengths;
	private final Fse ownLiteralLengths = new Fse(LITERAL_LENGTHS.maxLog), ownOffsets = new Fse(OFFSETS.maxLog),
			ownMatchLengths = new Fse(MATCH_LENGTHS.maxLog), weightTable = new Fse(6);
	private final int[] shares = new int[256];
	/** Per huffmanBits bits (0: no table yet): the symbol they start with and, above that, its number of bits. */
	private final short[] huffman = new short[1 << MAX_HUFFMAN_BITS];
	private int huffmanBits;

	// The current block's literals, in the input or in the buffer.
	private final byte[] literalBuffer = new byte[MAX_BLOCK + SLACK];
	private byte[] literals;
	private int literalAt, literalEnd;

	private Zstd(byte[] in, long limit) {
		this.in = in;
		this.end = in.length;
		this.limit = Math.max(0, Math.min(limit, MAX_ARRAY));
	}

	/** Whether the bytes start like Zstandard data. */
	static boolean isZstd(byte[] bytes) {
		if (bytes.length < 4) {
			return false;
		}
		int magic = (int) INT.get(bytes, 0);
		return magic == MAGIC || (magic & ~15) == SKIPPABLE_MAGIC;
	}

	/** Decompresses all frames. Throws if that gives more than {@code limit} bytes or if the data is broken. */
	static byte[] decompress(byte[] bytes, long limit) throws IOException {
		if (!isZstd(bytes)) {
			throw new IOException("not Zstandard data");
		}
		try {
			return new Zstd(bytes, limit).run();
		} catch (RuntimeException e) {
			throw new IOException("broken Zstandard data", e); // only a safety net: everything should be checked
		}
	}

	private byte[] run() throws IOException {
		this.outBound = this.scan();
		// As much as the headers say if that's in proportion to the input, else it grows as the data comes.
		this.out = new byte[(int) Math.min(this.outBound, 4L * this.in.length + MAX_BLOCK)];
		this.at = 0;
		while (this.nextFrame()) {
			this.readFrame();
		}
		return this.outSize == this.out.length ? this.out : Arrays.copyOf(this.out, this.outSize);
	}

	/** Goes through the frames without decompressing them and returns the most output they can have. */
	private long scan() throws IOException {
		long total = 0, declared = 0;
		while (this.nextFrame()) {
			long most = 0;
			int header;
			do {
				header = this.blockHeader();
				int type = header >> 1 & 3, size = header >>> 3;
				most += type == 2 ? this.maxBlock : size;
				this.skip(type == 1 ? 1 : size);
			} while ((header & 1) == 0);
			if (this.checksum) {
				this.skip(4);
			}
			if (this.contentSize >= 0) {
				if (this.contentSize > this.limit - declared) {
					throw this.tooLarge();
				}
				if (this.contentSize > most) {
					throw broken("a frame isn't as long as it says");
				}
				declared += this.contentSize;
				most = this.contentSize;
			}
			total += most;
		}
		return Math.min(total, this.limit);
	}

	/** Goes to the next frame that isn't skippable and reads its header; false at the end of the input. */
	private boolean nextFrame() throws IOException {
		while (this.at < this.end) {
			int magic = (int) this.number(4);
			if (magic == MAGIC) {
				this.frameHeader();
				return true;
			} else if ((magic & ~15) == SKIPPABLE_MAGIC) {
				this.skip(this.number(4));
			} else {
				throw broken("a frame starts wrong");
			}
		}
		return false;
	}

	private void frameHeader() throws IOException {
		int flags = this.octet();
		boolean singleSegment = (flags & 32) != 0;
		if ((flags & 8) != 0) {
			throw broken("a reserved frame flag is set");
		}
		long window = 0;
		if (!singleSegment) {
			int descriptor = this.octet();
			window = 1024L << (descriptor >> 3);
			window += (window >> 3) * (descriptor & 7);
		}
		int dictionaryBytes = (1 << (flags & 3)) >> 1;
		if (this.number(dictionaryBytes) != 0) {
			throw new IOException("Zstandard data that needs a dictionary isn't supported");
		}
		this.contentSize = switch (flags >> 6) {
			case 0 -> singleSegment ? this.octet() : -1;
			case 1 -> this.number(2) + 256;
			case 2 -> this.number(4);
			default -> this.number(8);
		};
		if (flags >> 6 == 3 && this.contentSize < 0) {
			throw this.tooLarge(); // the size is unsigned
		}
		this.maxBlock = (int) Math.min(singleSegment ? this.contentSize : window, MAX_BLOCK);
		this.checksum = (flags & 4) != 0;
	}

	private void readFrame() throws IOException {
		this.frameStart = this.outSize;
		this.offset1 = 1;
		this.offset2 = 4;
		this.offset3 = 8;
		this.literalLengths = this.offsets = this.matchLengths = null;
		this.huffmanBits = 0;
		int header;
		do {
			header = this.blockHeader();
			int size = header >>> 3;
			switch (header >> 1 & 3) {
				case 0 -> {
					this.need(size);
					this.grow(size);
					System.arraycopy(this.in, this.at, this.out, this.outSize, size);
					this.at += size;
					this.outSize += size;
				}
				case 1 -> {
					byte value = (byte) this.octet();
					this.grow(size);
					Arrays.fill(this.out, this.outSize, this.outSize + size, value);
					this.outSize += size;
				}
				default -> {
					this.need(size);
					this.end = this.at + size;
					this.readLiterals();
					this.readSequences();
					this.at = this.end;
					this.end = this.in.length;
				}
			}
		} while ((header & 1) == 0);
		if (this.contentSize >= 0 && this.outSize - this.frameStart != this.contentSize) {
			throw broken("a frame isn't as long as it says");
		}
		if (this.checksum && this.number(4) != (hash(this.out, this.frameStart, this.outSize) & 0xFFFFFFFFL)) {
			throw broken("a checksum doesn't match");
		}
	}

	/** Reads a block's header: a bit that marks the last one, two for the type (raw, one byte, compressed), the size. */
	private int blockHeader() throws IOException {
		int header = (int) this.number(3);
		if ((header >> 1 & 3) == 3) {
			throw broken("a block has a reserved type");
		}
		if (header >>> 3 > this.maxBlock) {
			throw broken("a block is too large");
		}
		return header;
	}

	/** Where the output has to end by: after so many more bytes, or before if the frame's size or the limit says so. */
	private int outEnd(int more) {
		long most = (long) this.outSize + more;
		if (this.contentSize >= 0) {
			most = Math.min(most, this.frameStart + this.contentSize);
		}
		return (int) Math.min(most, this.limit);
	}

	/** Makes room for so many more bytes of output, or throws if that's too many. */
	private void grow(int more) throws IOException {
		long size = (long) this.outSize + more;
		if (size > this.outEnd(more)) {
			throw this.tooMuch(size);
		}
		if (size > this.out.length) {
			this.out = Arrays.copyOf(this.out, (int) Math.min(Math.max(size, this.out.length * 2L), this.outBound));
		}
	}

	private IOException tooMuch(long size) {
		return size > this.limit ? this.tooLarge() : broken("a block or a frame has more data than it may");
	}

	private IOException tooLarge() {
		return new IOException("the Zstandard data decompresses to more than " + this.limit + " bytes");
	}

	private static IOException broken(String why) {
		return new IOException("broken Zstandard data: " + why);
	}

	// Reading forward.

	private void need(long bytes) throws IOException {
		if (bytes > this.end - this.at) {
			throw broken("it ends too early");
		}
	}

	private void skip(long bytes) throws IOException {
		this.need(bytes);
		this.at += (int) bytes;
	}

	private int octet() throws IOException {
		this.need(1);
		return this.in[this.at++] & 255;
	}

	/** A little-endian number of so many bytes. */
	private long number(int bytes) throws IOException {
		this.need(bytes);
		long n = 0;
		for (int i = 0; i < bytes; i++) {
			n |= (this.in[this.at++] & 255L) << i * 8;
		}
		return n;
	}

	// Reading backward, as Huffman and sequence streams are: the last byte's highest 1 bit only marks the end, and the
	// bits before it are read from the last one to the first. A position is the number of bits that are left. It becomes
	// negative when more bits are taken than there are; those are zeros.

	/** The first position in a stream that goes from one byte to (before) another. */
	private int streamBits(int from, int to) throws IOException {
		if (to <= from || this.in[to - 1] == 0) {
			throw broken("a bit stream has no end");
		}
		return (to - from) * 8 - 1 - (Integer.numberOfLeadingZeros(this.in[to - 1] & 255) - 24);
	}

	/** At least 57 bits from a position on, the first one highest. */
	private static long peek(byte[] in, int from, int position) {
		int bytes = position + 7 >> 3;
		if (bytes >= 8) {
			return (long) LONG.get(in, from + bytes - 8) << bytes * 8 - position;
		}
		long bits = 0;
		for (int i = 0; i < bytes; i++) {
			bits |= (in[from + i] & 255L) << 64 - (bytes - i) * 8;
		}
		return bits << bytes * 8 - position;
	}

	/** The highest so many bits (0 to 32). */
	private static int top(long bits, int count) {
		return (int) (bits >>> 1 >>> 63 - count);
	}

	// Literals.

	private void readLiterals() throws IOException {
		int first = this.octet();
		int type = first & 3, format = first >> 2 & 3;
		if (type < 2) {
			int size = switch (format) {
				case 1 -> first >> 4 | this.octet() << 4;
				case 3 -> first >> 4 | (int) this.number(2) << 4;
				default -> first >> 3;
			};
			this.checkLiterals(size);
			if (type == 0) {
				this.literals = this.in;
				this.literalAt = this.at;
				this.skip(size);
			} else {
				Arrays.fill(this.literalBuffer, 0, size, (byte) this.octet());
				this.literals = this.literalBuffer;
				this.literalAt = 0;
			}
			this.literalEnd = this.literalAt + size;
			return;
		}
		int sizeBits = format < 2 ? 10 : format == 2 ? 14 : 18;
		long header = first | this.number(format < 2 ? 2 : format + 1) << 8;
		int size = (int) (header >> 4) & (1 << sizeBits) - 1;
		int compressed = (int) (header >> 4 + sizeBits) & (1 << sizeBits) - 1;
		this.checkLiterals(size);
		this.need(compressed);
		int blockEnd = this.end;
		this.end = this.at + compressed;
		if (type == 2) {
			this.readHuffmanTable();
		} else if (this.huffmanBits == 0) {
			throw broken("a block has no Huffman table to use again");
		}
		if (format == 0) {
			this.readHuffman(this.at, this.streamBits(this.at, this.end), 0, size);
		} else {
			this.readHuffman4(size);
		}
		this.at = this.end;
		this.end = blockEnd;
		this.literals = this.literalBuffer;
		this.literalAt = 0;
		this.literalEnd = size;
	}

	private void checkLiterals(int size) throws IOException {
		if (size > this.maxBlock) {
			throw broken("a block has too many literals");
		}
	}

	/** Reads the symbols' weights (0: not used, else the more the shorter the code is) and makes the table of them. */
	private void readHuffmanTable() throws IOException {
		byte[] weights = new byte[256];
		int header = this.octet(), count;
		if (header < 128) {
			count = this.readWeights(weights, header);
		} else {
			count = header - 127;
			int start = this.at;
			this.skip((count + 1) / 2);
			for (int i = 0; i < count; i++) {
				weights[i] = (byte) (this.in[start + i / 2] >> ((i & 1) == 0 ? 4 : 0) & 15);
			}
		}
		int sum = 0, ones = 0;
		for (int i = 0; i < count; i++) {
			if (weights[i] > MAX_HUFFMAN_BITS) {
				throw broken("a Huffman code is too long");
			}
			sum += 1 << weights[i] >> 1;
			ones += weights[i] == 1 ? 1 : 0;
		}
		// The last symbol's weight isn't stored: it makes the sum a power of two. Two codes at least are the longest.
		int bits = 32 - Integer.numberOfLeadingZeros(sum);
		int left = (1 << bits) - sum;
		ones += left == 1 ? 1 : 0;
		if (sum == 0 || bits > MAX_HUFFMAN_BITS || Integer.bitCount(left) != 1 || ones < 2) {
			throw broken("a Huffman table doesn't add up");
		}
		weights[count++] = (byte) (32 - Integer.numberOfLeadingZeros(left));
		int code = 0;
		for (int weight = 1; weight <= bits; weight++) {
			int codes = 1 << weight - 1;
			for (int symbol = 0; symbol < count; symbol++) {
				if (weights[symbol] == weight) {
					Arrays.fill(this.huffman, code, code + codes, (short) (bits + 1 - weight << 8 | symbol));
					code += codes;
				}
			}
		}
		this.huffmanBits = bits;
	}

	/** Reads weights that are entropy coded in so many bytes, with two states in turn, and returns how many they are. */
	private int readWeights(byte[] weights, int bytes) throws IOException {
		this.need(bytes);
		int literalsEnd = this.end;
		this.end = this.at + bytes;
		Fse table = this.weightTable;
		this.readFse(table, 256, 6, null);
		int from = this.at, position = this.streamBits(from, this.end);
		this.at = this.end;
		this.end = literalsEnd;
		int state = top(peek(this.in, from, position), table.log);
		position -= table.log;
		int other = top(peek(this.in, from, position), table.log);
		position -= table.log;
		if (position < 0) {
			throw broken("a Huffman table ends too early");
		}
		int count = 0;
		while (count < 254) {
			long entry = table.entries[state];
			weights[count++] = (byte) Math.min(entry >>> 32, 127);
			int bits = (int) entry & 15;
			int next = ((int) entry >>> 9 & 0x7FF) + top(peek(this.in, from, position), bits);
			position -= bits;
			state = other;
			other = next;
			if (position < 0) {
				// There was no next state anymore, so the other one's weight is the last.
				weights[count++] = (byte) Math.min(table.entries[state] >>> 32, 127);
				return count;
			}
		}
		throw broken("a Huffman table has too many symbols");
	}

	/** Reads four streams, each with a quarter of the literals, side by side. */
	private void readHuffman4(int size) throws IOException {
		int size1 = (int) this.number(2), size2 = (int) this.number(2), size3 = (int) this.number(2);
		int from1 = this.at, from2 = from1 + size1, from3 = from2 + size2, from4 = from3 + size3;
		int quarter = (size + 3) / 4, lastQuarter = size - 3 * quarter;
		if (from4 >= this.end || size < 6) {
			throw broken("literals are too few for four streams");
		}
		int position1 = this.streamBits(from1, from2), position2 = this.streamBits(from2, from3);
		int position3 = this.streamBits(from3, from4), position4 = this.streamBits(from4, this.end);
		byte[] in = this.in, buffer = this.literalBuffer;
		short[] table = this.huffman;
		int shift = 64 - this.huffmanBits;
		int o = 0, o2 = quarter, o3 = 2 * quarter, o4 = 3 * quarter;
		// A peek's 57 bits are enough for five symbols.
		while (o + 5 <= lastQuarter && position1 >= 64 && position2 >= 64 && position3 >= 64 && position4 >= 64) {
			long bits1 = peek(in, from1, position1), bits2 = peek(in, from2, position2);
			long bits3 = peek(in, from3, position3), bits4 = peek(in, from4, position4);
			for (int i = 0; i < 5; i++, o++) {
				int entry1 = table[(int) (bits1 >>> shift)], entry2 = table[(int) (bits2 >>> shift)];
				int entry3 = table[(int) (bits3 >>> shift)], entry4 = table[(int) (bits4 >>> shift)];
				buffer[o] = (byte) entry1;
				buffer[o2 + o] = (byte) entry2;
				buffer[o3 + o] = (byte) entry3;
				buffer[o4 + o] = (byte) entry4;
				bits1 <<= entry1 >> 8;
				bits2 <<= entry2 >> 8;
				bits3 <<= entry3 >> 8;
				bits4 <<= entry4 >> 8;
				position1 -= entry1 >> 8;
				position2 -= entry2 >> 8;
				position3 -= entry3 >> 8;
				position4 -= entry4 >> 8;
			}
		}
		this.readHuffman(from1, position1, o, o2);
		this.readHuffman(from2, position2, o2 + o, o3);
		this.readHuffman(from3, position3, o3 + o, o4);
		this.readHuffman(from4, position4, o4 + o, size);
	}

	/** Reads symbols from a stream, which they have to use up, into a part of the literal buffer. */
	private void readHuffman(int from, int position, int o, int stop) throws IOException {
		byte[] in = this.in, buffer = this.literalBuffer;
		short[] table = this.huffman;
		int shift = 64 - this.huffmanBits;
		while (o < stop && position > 0) {
			long bits = peek(in, from, position);
			for (int i = Math.min(5, stop - o); i > 0; i--) {
				int entry = table[(int) (bits >>> shift)];
				buffer[o++] = (byte) entry;
				bits <<= entry >> 8;
				position -= entry >> 8;
			}
		}
		if (o != stop || position != 0) {
			throw broken("a Huffman stream doesn't fit its literals");
		}
	}

	// Sequences.

	/** Reads a table's description and fills the table. */
	private void readFse(Fse table, int maxSymbols, int maxLog, Codes codes) throws IOException {
		int start = this.at;
		int log = (this.octet() & 15) + 5;
		if (log > maxLog) {
			throw broken("an entropy table is too large");
		}
		int position = 4, symbols = 0, left = 1 << log;
		while (left > 0 && symbols < maxSymbols) {
			// Values up to left + 1 are possible. The lowest of them do with one bit less.
			int bits = 32 - Integer.numberOfLeadingZeros(left + 1);
			int value = this.forwardBits(start, position, bits);
			int half = (1 << bits - 1) - 1, shorter = (1 << bits) - 1 - (left + 1);
			if ((value & half) < shorter) {
				value &= half;
				position += bits - 1;
			} else {
				value -= value > half ? shorter : 0;
				position += bits;
			}
			int share = value - 1;
			this.shares[symbols++] = share;
			left -= Math.abs(share);
			if (share == 0) {
				int zeros;
				do {
					zeros = this.forwardBits(start, position, 2);
					position += 2;
					if (symbols + zeros > maxSymbols) {
						throw broken("an entropy table has too many symbols");
					}
					Arrays.fill(this.shares, symbols, symbols + zeros, 0);
					symbols += zeros;
				} while (zeros == 3);
			}
		}
		if (left != 0) {
			throw broken("an entropy table doesn't add up");
		}
		this.at = start;
		this.skip(position + 7 >> 3);
		table.build(this.shares, symbols, log, codes);
	}

	/** Up to 16 bits, the first one lowest; zeros after the end. */
	private int forwardBits(int start, int position, int count) {
		int bits = 0, from = start + (position >> 3);
		for (int i = Math.min(this.end, from + 3) - 1; i >= from; i--) {
			bits = bits << 8 | this.in[i] & 255;
		}
		return bits >> (position & 7) & (1 << count) - 1;
	}

	/** The table that a block's mode says: the default one, always one code, one that's in the block, or the previous. */
	private Fse readCodes(int mode, Codes codes, Fse own, Fse previous) throws IOException {
		switch (mode) {
			case 0 -> {
				return codes.predefined;
			}
			case 1 -> {
				int code = this.octet();
				if (code >= codes.extraBits.length) {
					throw broken("a sequence code is unknown");
				}
				own.single(code, codes);
				return own;
			}
			case 2 -> {
				this.readFse(own, codes.extraBits.length, codes.maxLog, codes);
				return own;
			}
			default -> {
				if (previous == null) {
					throw broken("a block has no entropy table to use again");
				}
				return previous;
			}
		}
	}

	/** Reads the block's sequences and writes what they and the literals that are left after them say. */
	private void readSequences() throws IOException {
		int count = this.octet();
		if (count == 255) {
			count = (int) this.number(2) + 0x7F00;
		} else if (count >= 128) {
			count = (count - 128 << 8) + this.octet();
		}
		int outEnd = this.outEnd(this.maxBlock);
		if (count > 0) {
			int modes = this.octet();
			if ((modes & 3) != 0) {
				throw broken("reserved sequence modes are set");
			}
			this.literalLengths = this.readCodes(modes >> 6, LITERAL_LENGTHS, this.ownLiteralLengths, this.literalLengths);
			this.offsets = this.readCodes(modes >> 4 & 3, OFFSETS, this.ownOffsets, this.offsets);
			this.matchLengths = this.readCodes(modes >> 2 & 3, MATCH_LENGTHS, this.ownMatchLengths, this.matchLengths);
			this.grow(outEnd - this.outSize);
			this.runSequences(count, this.streamBits(this.at, this.end), outEnd);
		} else if (this.at != this.end) {
			throw broken("a block has more data than it needs");
		}
		int rest = this.literalEnd - this.literalAt;
		if (rest > outEnd - this.outSize) {
			throw this.tooMuch((long) this.outSize + rest);
		}
		this.grow(rest);
		System.arraycopy(this.literals, this.literalAt, this.out, this.outSize, rest);
		this.outSize += rest;
	}

	/** Each sequence writes some literals, then copies some bytes from some way back. There's room for outEnd bytes. */
	private void runSequences(int count, int position, int outEnd) throws IOException {
		byte[] in = this.in, out = this.out, literals = this.literals;
		int from = this.at, o = this.outSize, frameStart = this.frameStart;
		int literalAt = this.literalAt, literalEnd = this.literalEnd;
		int fastOut = out.length - SLACK, fastLiterals = literals.length - SLACK;
		int offset1 = this.offset1, offset2 = this.offset2, offset3 = this.offset3;
		long[] literalTable = this.literalLengths.entries, offsetTable = this.offsets.entries, matchTable = this.matchLengths.entries;
		long bits = peek(in, from, position);
		int literalState = top(bits, this.literalLengths.log);
		bits <<= this.literalLengths.log;
		int offsetState = top(bits, this.offsets.log);
		bits <<= this.offsets.log;
		int matchState = top(bits, this.matchLengths.log);
		position -= this.literalLengths.log + this.offsets.log + this.matchLengths.log;

		while (count-- > 0) {
			long literalEntry = literalTable[literalState], offsetEntry = offsetTable[offsetState], matchEntry = matchTable[matchState];
			int literalBits = (int) literalEntry >> 4 & 31, offsetBits = (int) offsetEntry >> 4 & 31;
			int matchBits = (int) matchEntry >> 4 & 31;
			// A peek's 57 bits are enough for everything (the next states take up to 26) unless the values are large.
			boolean large = offsetBits + matchBits + literalBits > 57 - 26;
			bits = peek(in, from, position);
			long offsetValue = (offsetEntry >>> 32) + top(bits, offsetBits);
			bits <<= offsetBits;
			position -= offsetBits;
			if (large) {
				bits = peek(in, from, position);
			}
			int matchLength = (int) (matchEntry >>> 32) + top(bits, matchBits);
			bits <<= matchBits;
			int literalLength = (int) (literalEntry >>> 32) + top(bits, literalBits);
			bits <<= literalBits;
			position -= matchBits + literalBits;
			if (count > 0) {
				if (large) {
					bits = peek(in, from, position);
				}
				int take = (int) literalEntry & 15;
				literalState = ((int) literalEntry >>> 9 & 0x7FF) + top(bits, take);
				bits <<= take;
				position -= take;
				take = (int) matchEntry & 15;
				matchState = ((int) matchEntry >>> 9 & 0x7FF) + top(bits, take);
				bits <<= take;
				position -= take;
				take = (int) offsetEntry & 15;
				offsetState = ((int) offsetEntry >>> 9 & 0x7FF) + top(bits, take);
				position -= take;
			}
			if (position < 0) {
				throw broken("sequences end too early");
			}

			// 1 to 3 are the last offsets, counted from the second one if there are no literals.
			long offset;
			int repeat = offsetValue > 3 ? 4 : (int) offsetValue - (literalLength == 0 ? 0 : 1);
			if (repeat == 0) {
				offset = offset1;
			} else {
				offset = repeat == 1 ? offset2 : repeat == 2 ? offset3 : repeat == 3 ? offset1 - 1 : offsetValue - 3;
				if (repeat != 1) {
					offset3 = offset2;
				}
				offset2 = offset1;
				offset1 = (int) offset;
			}

			if (literalLength > literalEnd - literalAt) {
				throw broken("a sequence has too many literals");
			}
			if (literalLength + matchLength > outEnd - o) {
				throw this.tooMuch((long) o + literalLength + matchLength);
			}
			int matchAt = o + literalLength, next = matchAt + matchLength;
			if (offset <= 0 || offset > matchAt - frameStart) {
				throw broken("a sequence copies from before the start");
			}
			int distance = (int) offset;
			if (literalAt + literalLength <= fastLiterals && next <= fastOut) {
				copy16(literals, literalAt, out, o, literalLength);
				copyMatch(out, matchAt, distance, matchLength);
			} else {
				System.arraycopy(literals, literalAt, out, o, literalLength);
				for (int i = matchAt; i < next; i++) {
					out[i] = out[i - distance];
				}
			}
			literalAt += literalLength;
			o = next;
		}
		if (position != 0) {
			throw broken("a block has more data than it needs");
		}
		this.offset1 = offset1;
		this.offset2 = offset2;
		this.offset3 = offset3;
		this.literalAt = literalAt;
		this.outSize = o;
	}

	/** Copies 16 bytes at a time, at least once. */
	private static void copy16(byte[] source, int from, byte[] target, int to, int length) {
		int stop = to + length;
		do {
			long low = (long) LONG.get(source, from), high = (long) LONG.get(source, from + 8);
			LONG.set(target, to, low);
			LONG.set(target, to + 8, high);
			from += 16;
			to += 16;
		} while (to < stop);
	}

	/** Copies from so far back, repeating what it has just written if that's less than the length. */
	private static void copyMatch(byte[] out, int to, int distance, int length) {
		if (distance >= 16) {
			copy16(out, to - distance, out, to, length);
			return;
		}
		int stop = to + length;
		if (distance < 8) {
			for (int i = 0; i < 8; i++, to++) {
				out[to] = out[to - distance];
			}
			distance *= (7 + distance) / distance; // the first multiple from 8 on gives the same now
		}
		for (; to < stop; to += 8) {
			LONG.set(out, to, (long) LONG.get(out, to - distance));
		}
	}

	// The checksum, XXH64.

	private static final long PRIME1 = 0x9E3779B185EBCA87L, PRIME2 = 0xC2B2AE3D27D4EB4FL, PRIME3 = 0x165667B19E3779F9L,
			PRIME4 = 0x85EBCA77C2B2AE63L, PRIME5 = 0x27D4EB2F165667C5L;

	private static long hash(byte[] bytes, int from, int to) {
		long hash = PRIME5;
		int at = from;
		if (to - from >= 32) {
			long a = PRIME1 + PRIME2, b = PRIME2, c = 0, d = -PRIME1;
			for (; to - at >= 32; at += 32) {
				a = round(a, (long) LONG.get(bytes, at));
				b = round(b, (long) LONG.get(bytes, at + 8));
				c = round(c, (long) LONG.get(bytes, at + 16));
				d = round(d, (long) LONG.get(bytes, at + 24));
			}
			hash = Long.rotateLeft(a, 1) + Long.rotateLeft(b, 7) + Long.rotateLeft(c, 12) + Long.rotateLeft(d, 18);
			hash = (hash ^ round(0, a)) * PRIME1 + PRIME4;
			hash = (hash ^ round(0, b)) * PRIME1 + PRIME4;
			hash = (hash ^ round(0, c)) * PRIME1 + PRIME4;
			hash = (hash ^ round(0, d)) * PRIME1 + PRIME4;
		}
		hash += to - from;
		for (; to - at >= 8; at += 8) {
			hash = Long.rotateLeft(hash ^ round(0, (long) LONG.get(bytes, at)), 27) * PRIME1 + PRIME4;
		}
		if (to - at >= 4) {
			hash = Long.rotateLeft(hash ^ ((int) INT.get(bytes, at) & 0xFFFFFFFFL) * PRIME1, 23) * PRIME2 + PRIME3;
			at += 4;
		}
		for (; at < to; at++) {
			hash = Long.rotateLeft(hash ^ (bytes[at] & 255) * PRIME5, 11) * PRIME1;
		}
		hash = (hash ^ hash >>> 33) * PRIME2;
		hash = (hash ^ hash >>> 29) * PRIME3;
		return hash ^ hash >>> 32;
	}

	private static long round(long sum, long value) {
		return Long.rotateLeft(sum + value * PRIME2, 31) * PRIME1;
	}
}
