package com.droneshow.show;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Turns every drone's {@link Track} into an ordinary {@link DroneShow}: all drones are sampled at the same times, and
 * samples that a straight line can reproduce for every drone are dropped.
 */
final class TrackSampler {
	/** Samples tested at once when dropping keys; a kept key is placed at least this often. */
	private static final int WINDOW = 64;
	private static final float POSITION_TOLERANCE = 0.05F;
	private static final int COLOR_TOLERANCE = 6;
	/** Most drone samples a show may have (16 bytes each); bigger shows are sampled less often. */
	private static final long MAX_SAMPLES = 24_000_000L;
	/** Longest show that makes sense, in seconds: guards against files whose times are in the wrong unit. */
	static final double MAX_SECONDS = 6 * 3600;

	private TrackSampler() {
	}

	/** Times from 0 to {@code end}, {@code rate} a second (fewer if the show would get too big for memory). */
	static double[] uniform(int drones, double end, double rate) throws IOException {
		checkLength(end);
		while (drones * (end * rate + 2) > MAX_SAMPLES) {
			rate /= 2;
			if (rate < 0.5) {
				throw new IOException("it's too big: " + drones + " drones for " + Math.round(end / 60) + " minutes");
			}
		}
		int samples = Math.max(2, (int) Math.ceil(end * rate) + 1);
		double[] times = new double[samples];
		for (int s = 0; s < samples; s++) {
			times[s] = s / rate;
		}
		return times;
	}

	/** {@code times} without some of them, if the show would otherwise get too big for memory. */
	static double[] thin(int drones, double[] times) throws IOException {
		checkLength(times[times.length - 1]);
		int every = (int) Math.ceil((double) drones * times.length / MAX_SAMPLES);
		if (every <= 1) {
			return times;
		}
		int n = (times.length - 1) / every + 1;
		boolean last = (n - 1) * every != times.length - 1;
		double[] out = new double[last ? n + 1 : n];
		for (int i = 0; i < n; i++) {
			out[i] = times[i * every];
		}
		if (last) {
			out[n] = times[times.length - 1];
		}
		return out;
	}

	private static void checkLength(double end) throws IOException {
		if (!(end >= 0) || end > MAX_SECONDS) {
			throw new IOException(String.format("the show would be %.0f hours long; its times are probably in another unit "
				+ "(see the \"time_unit\" option)", end / 3600));
		}
	}

	/** {@code scale} is how much bigger the show will be made: then what's dropped has to fit that much better. */
	static DroneShow sample(String id, String name, List<? extends Track> tracks, double[] at, double scale) {
		int drones = tracks.size();
		float tolerance = (float) (POSITION_TOLERANCE / Math.max(1, scale));
		int samples = at.length;
		List<Integer> kept = new ArrayList<>();
		// Window of samples: [sample][drone] positions (x, y, z) and colors.
		float[][] winPos = new float[WINDOW + 1][drones * 3];
		int[][] winColor = new int[WINDOW + 1][drones];
		List<float[]> keptPos = new ArrayList<>();
		List<int[]> keptColor = new ArrayList<>();
		float[] times = new float[samples];
		int start = 0;
		times[0] = (float) at[0];
		sampleInto(tracks, at[0], winPos[0], winColor[0]);
		kept.add(0);
		keptPos.add(winPos[0].clone());
		keptColor.add(winColor[0].clone());
		while (start < samples - 1) {
			int last = Math.min(samples - 1, start + WINDOW);
			for (int s = start + 1; s <= last; s++) {
				times[s] = (float) at[s];
				sampleInto(tracks, at[s], winPos[s - start], winColor[s - start]);
			}
			// Greedily extend a straight segment from the anchor while every skipped sample stays within tolerance.
			int anchor = 0;
			int n = last - start;
			while (anchor < n) {
				int reach = anchor + 1;
				while (reach + 1 <= n && fits(winPos, winColor, times, start, anchor, reach + 1, tolerance)) {
					reach++;
				}
				kept.add(start + reach);
				keptPos.add(winPos[reach].clone());
				keptColor.add(winColor[reach].clone());
				anchor = reach;
			}
			// The window's last sample becomes the next window's anchor.
			System.arraycopy(winPos[n], 0, winPos[0], 0, drones * 3);
			System.arraycopy(winColor[n], 0, winColor[0], 0, drones);
			start = last;
		}

		int keys = kept.size();
		float[] keyTimes = new float[keys];
		for (int k = 0; k < keys; k++) {
			keyTimes[k] = times[kept.get(k)];
		}
		float floor = Float.MAX_VALUE;
		for (float[] p : keptPos) {
			for (int d = 0; d < drones; d++) {
				floor = Math.min(floor, p[d * 3 + 1]);
			}
		}
		List<float[]> positions = new ArrayList<>(drones);
		List<int[]> colors = new ArrayList<>(drones);
		for (int d = 0; d < drones; d++) {
			float[] pos = new float[keys * 3];
			int[] color = new int[keys];
			for (int k = 0; k < keys; k++) {
				float[] p = keptPos.get(k);
				pos[k * 3] = p[d * 3];
				pos[k * 3 + 1] = p[d * 3 + 1] - floor;
				pos[k * 3 + 2] = p[d * 3 + 2];
				color[k] = keptColor.get(k)[d];
			}
			positions.add(pos);
			colors.add(color);
		}
		return new DroneShow(id, name, "", keyTimes, new byte[Math.max(0, keys - 1)], true, positions, colors,
			DroneShow.typicalSpacing(keys, positions, colors), 0, "", null);
	}

	/** Whether a straight segment from window sample {@code a} to {@code b} reproduces every sample between them. */
	private static boolean fits(float[][] pos, int[][] color, float[] times, int start, int a, int b, float tolerance) {
		float ta = times[start + a], tb = times[start + b];
		float[] pa = pos[a], pb = pos[b];
		int[] ca = color[a], cb = color[b];
		for (int s = a + 1; s < b; s++) {
			float f = (times[start + s] - ta) / (tb - ta);
			float[] ps = pos[s];
			for (int i = 0; i < ps.length; i++) {
				if (Math.abs(pa[i] + (pb[i] - pa[i]) * f - ps[i]) > tolerance) {
					return false;
				}
			}
			int[] cs = color[s];
			for (int d = 0; d < cs.length; d++) {
				if (ca[d] == cb[d] && cs[d] == ca[d]) {
					continue;
				}
				for (int shift = 0; shift <= 16; shift += 8) {
					float lo = ca[d] >> shift & 0xFF, hi = cb[d] >> shift & 0xFF;
					if (Math.abs(lo + (hi - lo) * f - (cs[d] >> shift & 0xFF)) > COLOR_TOLERANCE) {
						return false;
					}
				}
			}
		}
		return true;
	}

	private static void sampleInto(List<? extends Track> tracks, double t, float[] pos, int[] color) {
		double[] p = new double[3];
		for (int d = 0; d < tracks.size(); d++) {
			Track track = tracks.get(d);
			track.position(t, p);
			if (!(Math.abs(p[0]) + Math.abs(p[1]) + Math.abs(p[2]) <= DroneShow.MAX_DISTANCE)) {
				throw new IllegalStateException("drone " + (d + 1) + " is too far away");
			}
			pos[d * 3] = (float) p[0];
			pos[d * 3 + 1] = (float) p[1];
			pos[d * 3 + 2] = (float) p[2];
			color[d] = track.color(t);
		}
	}
}
