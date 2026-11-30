package com.droneshow.show;

import java.util.Arrays;

/** One animated number of a Blender file (an F-curve), worked out the way Blender does. */
final class BlendCurve {
	private static final int CONSTANT = 0, LINEAR = 1, BEZIER = 2, BACK = 3, BOUNCE = 4, CIRCULAR = 5, CUBIC = 6, ELASTIC = 7,
		EXPONENTIAL = 8, QUADRATIC = 9, QUARTIC = 10, QUINTIC = 11, SINE = 12;
	private static final int EASE_IN = 1, EASE_OUT = 2, EASE_IN_OUT = 3;
	private static final int DISCRETE = 1 << 12, WHOLE = 1 << 11;

	private final int flag;
	private final boolean constantBeyond;
	/** The keys' frames and values, and those of their handles before and after. */
	private final float[] x, y, x0, y0, x2, y2, back, amplitude, period;
	private final byte[] interpolation, easing;
	/** Baked curves have a value for every frame instead of keys. */
	private final boolean baked;

	BlendCurve(BlendFile.Ref curve) {
		this.flag = curve.integer("flag");
		this.constantBeyond = curve.integer("extend") == 0;
		int n = curve.integer("totvert");
		this.baked = !curve.points("bezt") && curve.points("fpt");
		float[][] v = this.baked ? curve.columns("fpt", n, "vec", 0, 1, 0, 1, 0, 1) : curve.columns("bezt", n, "vec", 3, 4, 0, 1, 6, 7);
		this.x = v[0];
		this.y = v[1];
		this.x0 = v[2];
		this.y0 = v[3];
		this.x2 = v[4];
		this.y2 = v[5];
		int keys = this.x.length;
		this.back = fit(curve.columns("bezt", n, "back", 0)[0], keys);
		this.amplitude = fit(curve.columns("bezt", n, "amplitude", 0)[0], keys);
		this.period = fit(curve.columns("bezt", n, "period", 0)[0], keys);
		this.interpolation = Arrays.copyOf(curve.column("bezt", n, "ipo"), keys);
		this.easing = Arrays.copyOf(curve.column("bezt", n, "easing"), keys);
	}

	private static float[] fit(float[] values, int n) {
		return values.length == n ? values : new float[n];
	}

	boolean isEmpty() {
		return this.x.length == 0;
	}

	double at(double frame) {
		double value = this.baked ? this.sample(frame) : this.evaluate(frame);
		return (this.flag & WHOLE) != 0 ? Math.floor(value + 0.5) : value;
	}

	private double sample(double frame) {
		int n = this.x.length;
		if (frame <= this.x[0]) {
			return this.y[0];
		}
		if (frame >= this.x[n - 1]) {
			return this.y[n - 1];
		}
		int i = Math.clamp((int) (frame - this.x[0]), 0, n - 2);
		double f = (frame - this.x[i]) / (this.x[i + 1] - this.x[i]);
		return this.y[i] + (this.y[i + 1] - this.y[i]) * f;
	}

	private double evaluate(double frame) {
		int n = this.x.length;
		if (frame <= this.x[0]) {
			return this.beyond(0, Math.min(1, n - 1), frame, this.x0[0], this.y0[0]);
		}
		if (frame >= this.x[n - 1]) {
			return this.beyond(n - 1, Math.max(0, n - 2), frame, this.x2[n - 1], this.y2[n - 1]);
		}
		int lo = 0, hi = n - 1;
		while (hi - lo > 1) {
			int mid = lo + hi >>> 1;
			if (this.x[mid] <= frame) {
				lo = mid;
			} else {
				hi = mid;
			}
		}
		// Blender counts frames this close to a key as the key's.
		if (frame - this.x[lo] < 1e-4) {
			return this.y[lo];
		}
		if (this.x[hi] - frame < 1e-4) {
			return this.y[hi];
		}
		return this.between(lo, frame);
	}

	private double beyond(int key, int neighbor, double frame, float handleX, float handleY) {
		if (this.constantBeyond || this.interpolation[key] == CONSTANT || (this.flag & DISCRETE) != 0) {
			return this.y[key];
		}
		double dx = this.x[key] - handleX, dy = this.y[key] - handleY;
		if (this.interpolation[key] == LINEAR) {
			dx = this.x[neighbor] - this.x[key];
			dy = this.y[neighbor] - this.y[key];
		}
		return dx == 0 ? this.y[key] : this.y[key] - (this.x[key] - frame) * (dy / dx);
	}

	private double between(int k, double frame) {
		double duration = this.x[k + 1] - this.x[k];
		int type = this.interpolation[k];
		if (type == CONSTANT || (this.flag & DISCRETE) != 0 || duration <= 0) {
			return this.y[k];
		}
		double begin = this.y[k], change = (double) this.y[k + 1] - this.y[k], t = (frame - this.x[k]) / duration;
		if (type == LINEAR) {
			return begin + change * t;
		}
		if (type == BEZIER) {
			return this.bezier(k, frame);
		}
		int ease = this.easing[k];
		if (ease == 0) {
			ease = type == BACK || type == BOUNCE || type == ELASTIC ? EASE_OUT : EASE_IN;
		}
		if (type == ELASTIC) {
			return begin + this.elastic(k, ease, t, duration, change);
		}
		double s = type == BACK && ease == EASE_IN_OUT ? this.back[k] * 1.525 : this.back[k];
		double f = switch (ease) {
			case EASE_OUT -> 1 - in(type, 1 - t, s);
			case EASE_IN_OUT -> t < 0.5 ? in(type, 2 * t, s) / 2 : 1 - in(type, 2 - 2 * t, s) / 2;
			default -> in(type, t, s);
		};
		return begin + change * f;
	}

	/** How far along a curve that eases in is at {@code t}, both 0 to 1. */
	private static double in(int type, double t, double s) {
		return switch (type) {
			case BACK -> t * t * ((s + 1) * t - s);
			case BOUNCE -> 1 - bounce(1 - t);
			case CIRCULAR -> 1 - Math.sqrt(Math.max(0, 1 - t * t));
			case CUBIC -> t * t * t;
			case EXPONENTIAL -> t == 0 ? 0 : (Math.pow(2, 10 * (t - 1)) - 1 / 1024.0) / (1 - 1 / 1024.0);
			case QUADRATIC -> t * t;
			case QUARTIC -> t * t * t * t;
			case QUINTIC -> t * t * t * t * t;
			case SINE -> 1 - Math.cos(t * Math.PI / 2);
			default -> t;
		};
	}

	private static double bounce(double t) {
		if (t < 1 / 2.75) {
			return 7.5625 * t * t;
		}
		double u = t - (t < 2 / 2.75 ? 1.5 : t < 2.5 / 2.75 ? 2.25 : 2.625) / 2.75;
		return 7.5625 * u * u + (t < 2 / 2.75 ? 0.75 : t < 2.5 / 2.75 ? 0.9375 : 0.984375);
	}

	/** How much of {@code change} an elastic curve has added at {@code t}. */
	private double elastic(int k, int ease, double t, double duration, double change) {
		double p = this.period[k];
		if (p == 0) {
			p = ease == EASE_IN_OUT ? duration * 0.45 : duration * 0.3;
		}
		double amplitude = this.amplitude[k], s, fade = 1;
		// The swing is either as wide as the change, fading to the asked amplitude near the end, or wider.
		double u = ease == EASE_IN_OUT ? 2 * t - 1 : ease == EASE_IN ? t - 1 : -t;
		if (amplitude < Math.abs(change)) {
			s = p / 4;
			fade = fade(u, change, duration, amplitude, s);
			amplitude = change;
		} else {
			s = amplitude == 0 ? p / 4 : p / (2 * Math.PI) * Math.asin(change / amplitude);
		}
		u = u > 0 ? -u : u;
		double wave = fade * amplitude * Math.pow(2, 10 * u) * Math.sin((u * duration - s) * (2 * Math.PI) / p);
		return switch (ease) {
			case EASE_IN -> -wave;
			case EASE_IN_OUT -> t < 0.5 ? -wave / 2 : wave / 2 + change;
			default -> wave + change;
		};
	}

	private static double fade(double time, double change, double duration, double amplitude, double s) {
		if (change == 0) {
			return 1;
		}
		double f = amplitude / Math.abs(change), reach = Math.abs(s), l = Math.abs(time * duration) / reach;
		return l < 1 ? f * l + (1 - l) : f;
	}

	private double bezier(int k, double frame) {
		double ax = this.x[k], ay = this.y[k], bx = this.x2[k], by = this.y2[k];
		double cx = this.x0[k + 1], cy = this.y0[k + 1], dx = this.x[k + 1], dy = this.y[k + 1];
		// Handles longer than the time between the keys are shortened, so the curve doesn't go back in time.
		double length = dx - ax, first = Math.abs(ax - bx), second = Math.abs(dx - cx);
		if (first > length) {
			by = ay + (by - ay) * length / first;
			bx = ax + (bx - ax) * length / first;
		}
		if (second > length) {
			cy = dy + (cy - dy) * length / second;
			cx = dx + (cx - dx) * length / second;
		}
		double lo = 0, hi = 1, t = (frame - ax) / length;
		for (int i = 0; i < 60; i++) {
			double e = cubic(ax, bx, cx, dx, t) - frame;
			if (Math.abs(e) < 1e-9) {
				break;
			}
			if (e > 0) {
				hi = t;
			} else {
				lo = t;
			}
			double slope = 3 * ((1 - t) * (1 - t) * (bx - ax) + 2 * t * (1 - t) * (cx - bx) + t * t * (dx - cx));
			double next = t - e / slope;
			t = next > lo && next < hi ? next : (lo + hi) / 2;
		}
		return cubic(ay, by, cy, dy, t);
	}

	private static double cubic(double a, double b, double c, double d, double t) {
		double u = 1 - t;
		return u * u * u * a + 3 * u * u * t * b + 3 * u * t * t * c + t * t * t * d;
	}
}
