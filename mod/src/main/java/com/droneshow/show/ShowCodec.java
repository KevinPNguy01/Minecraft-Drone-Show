package com.droneshow.show;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Shows as servers send them to players: the flight and the lights, whatever file they came from. Players' games read
 * nothing else from a server, so this checks everything it reads. Positions are whole millimeters, each stored as the
 * change from the key before.
 */
public final class ShowCodec {
	private static final int MAGIC = 0x44534831; // "DSH1"
	static final int MAX_DRONES = 100_000;
	private static final int MAX_KEYS = 4_000_000, MAX_TEXT = 1000;
	/** Most positions a show may have, all drones together: 16 bytes each. */
	private static final long MAX_SAMPLES = 64_000_000L;

	private ShowCodec() {
	}

	/** Says what's wrong with a show that can't be played: places and times that aren't numbers, or are far too big. */
	static void check(DroneShow show) throws IOException {
		int keys = show.keyCount();
		if (show.droneCount() == 0 || keys == 0) {
			throw new IOException("the show has no drones");
		}
		if (show.droneCount() > MAX_DRONES || keys > MAX_KEYS || (long) show.droneCount() * keys > MAX_SAMPLES) {
			throw new IOException("the show is too big: " + show.droneCount() + " drones with " + keys + " positions each");
		}
		float before = Float.NEGATIVE_INFINITY;
		for (float t : show.times()) {
			if (!(t > before) || !(t >= 0) || t > TrackSampler.MAX_SECONDS) {
				throw new IOException("the show's times aren't right (" + t + " s after " + before + " s)");
			}
			before = t;
		}
		for (int d = 0; d < show.droneCount(); d++) {
			for (float p : show.positions().get(d)) {
				if (!(Math.abs(p) <= DroneShow.MAX_DISTANCE)) {
					throw new IOException("drone " + (d + 1) + " is too far away (" + p + ")");
				}
			}
		}
		if (!(show.spacing() > 0) || !Float.isFinite(show.spacing()) || !(show.viewDistance() >= 0) || show.viewDistance() > DroneShow.MAX_DISTANCE) {
			throw new IOException("the show's size isn't right (spacing " + show.spacing() + ", view distance " + show.viewDistance() + ")");
		}
		if (show.center() != null && !(Math.abs(show.center()[0]) <= DroneShow.MAX_DISTANCE && Math.abs(show.center()[1]) <= DroneShow.MAX_DISTANCE)) {
			throw new IOException("the show's center isn't right");
		}
	}

	/** A show to send. It has to be one that {@link #check} accepts. */
	static byte[] write(DroneShow show) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(bytes, 1 << 16), 1 << 16))) {
			int keys = show.keyCount();
			out.writeInt(MAGIC);
			out.writeUTF(text(show.name()));
			out.writeUTF(text(show.credit()));
			out.writeUTF(text(show.music()));
			out.writeFloat(show.spacing());
			out.writeFloat(show.viewDistance());
			out.writeBoolean(show.center() != null);
			if (show.center() != null) {
				out.writeFloat(show.center()[0]);
				out.writeFloat(show.center()[1]);
			}
			out.writeBoolean(show.blendColors());
			out.writeInt(show.droneCount());
			out.writeInt(keys);
			for (float t : show.times()) {
				out.writeFloat(t);
			}
			out.write(show.ease());
			for (int d = 0; d < show.droneCount(); d++) {
				float[] p = show.positions().get(d);
				for (int axis = 0; axis < 3; axis++) {
					int last = 0;
					for (int k = 0; k < keys; k++) {
						int mm = (int) Math.round(p[k * 3 + axis] * 1000.0);
						number(out, mm - last);
						last = mm;
					}
				}
				int last = 0;
				for (int color : show.colors().get(d)) {
					number(out, (color & 0xFFFFFF) - last);
					last = color & 0xFFFFFF;
				}
			}
		}
		return bytes.toByteArray();
	}

	private static String text(String s) {
		return s.length() > MAX_TEXT ? s.substring(0, MAX_TEXT) : s;
	}

	/** Small numbers take one byte, bigger ones up to five. */
	private static void number(DataOutputStream out, int v) throws IOException {
		int n = v << 1 ^ v >> 31;
		while ((n & ~0x7F) != 0) {
			out.write(n & 0x7F | 0x80);
			n >>>= 7;
		}
		out.write(n);
	}

	private static int number(BufferedInputStream in) throws IOException {
		int n = 0;
		for (int shift = 0; shift < 35; shift += 7) {
			int b = in.read();
			if (b < 0) {
				throw new IOException("the show ends too early");
			}
			n |= (b & 0x7F) << shift;
			if ((b & 0x80) == 0) {
				return n >>> 1 ^ -(n & 1);
			}
		}
		throw new IOException("the show is damaged");
	}

	/** A show a server sent. */
	public static DroneShow read(String id, byte[] bytes) throws IOException {
		try (BufferedInputStream buffer = new BufferedInputStream(new GZIPInputStream(new ByteArrayInputStream(bytes), 1 << 16), 1 << 16)) {
			DataInputStream in = new DataInputStream(buffer);
			if (in.readInt() != MAGIC) {
				throw new IOException("the server has another version of the mod");
			}
			String name = in.readUTF(), credit = in.readUTF(), music = in.readUTF();
			float spacing = in.readFloat(), viewDistance = in.readFloat();
			float[] center = in.readBoolean() ? new float[] {in.readFloat(), in.readFloat()} : null;
			boolean blend = in.readBoolean();
			int drones = in.readInt(), keys = in.readInt();
			if (drones < 1 || drones > MAX_DRONES || keys < 1 || keys > MAX_KEYS || (long) drones * keys > MAX_SAMPLES) {
				throw new IOException("the show is damaged");
			}
			if ((long) drones * keys * 16 > Runtime.getRuntime().maxMemory() / 2) {
				throw new IOException("the game doesn't have enough memory for this show");
			}
			float[] times = new float[keys];
			for (int k = 0; k < keys; k++) {
				times[k] = in.readFloat();
			}
			byte[] ease = in.readNBytes(keys - 1);
			List<float[]> positions = new ArrayList<>();
			List<int[]> colors = new ArrayList<>();
			for (int d = 0; d < drones; d++) {
				float[] p = new float[keys * 3];
				for (int axis = 0; axis < 3; axis++) {
					int mm = 0;
					for (int k = 0; k < keys; k++) {
						mm += number(buffer);
						p[k * 3 + axis] = (float) (mm / 1000.0);
					}
				}
				int[] c = new int[keys];
				int color = 0;
				for (int k = 0; k < keys; k++) {
					color += number(buffer);
					c[k] = color & 0xFFFFFF;
				}
				positions.add(p);
				colors.add(c);
			}
			if (ease.length != keys - 1) {
				throw new IOException("the show is damaged");
			}
			DroneShow show = new DroneShow(id, name, credit, times, ease, blend, positions, colors, spacing, viewDistance, music, center);
			check(show);
			return show;
		}
	}
}
