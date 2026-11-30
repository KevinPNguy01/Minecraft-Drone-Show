package com.droneshow.show;

/**
 * A track given as samples: straight lines between positions, and colors that either fade from one to the next or hold
 * until the next. Positions and colors have their own times, each increasing.
 */
final class KeyTrack implements Track {
	private final double[] times;
	private final float[] xyz;
	private final double[] colorTimes;
	private final int[] colors;
	private final boolean fade;
	private int at;
	private int colorAt;

	KeyTrack(double[] times, float[] xyz, double[] colorTimes, int[] colors, boolean fade) {
		this.times = times;
		this.xyz = xyz;
		this.colorTimes = colorTimes;
		this.colors = colors;
		this.fade = fade;
	}

	double[] times() {
		return this.times;
	}

	double end() {
		return Math.max(this.times[this.times.length - 1], this.colorTimes[this.colorTimes.length - 1]);
	}

	@Override
	public void position(double t, double[] out) {
		while (this.at + 1 < this.times.length && this.times[this.at + 1] <= t) {
			this.at++;
		}
		int i = this.at, j = Math.min(i + 1, this.times.length - 1);
		double f = j == i || t <= this.times[i] ? 0 : (t - this.times[i]) / (this.times[j] - this.times[i]);
		for (int axis = 0; axis < 3; axis++) {
			out[axis] = this.xyz[i * 3 + axis] + (this.xyz[j * 3 + axis] - this.xyz[i * 3 + axis]) * f;
		}
	}

	@Override
	public int color(double t) {
		while (this.colorAt + 1 < this.colorTimes.length && this.colorTimes[this.colorAt + 1] <= t) {
			this.colorAt++;
		}
		int i = this.colorAt;
		if (!this.fade || i + 1 >= this.colorTimes.length || t <= this.colorTimes[i]) {
			return this.colors[i];
		}
		double f = (t - this.colorTimes[i]) / (this.colorTimes[i + 1] - this.colorTimes[i]);
		return Track.blend(this.colors[i], this.colors[i + 1], f);
	}
}
