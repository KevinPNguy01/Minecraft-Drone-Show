package com.droneshow.show;

/**
 * One drone's flight and lights, read at increasing times. Positions are in blocks with Y up and the audience on +Z.
 */
interface Track {
	void position(double seconds, double[] out);

	int color(double seconds);

	/** {@code a} to {@code b}, {@code f} (0..1) of the way. */
	static int blend(int a, int b, double f) {
		int r = (int) Math.round((a >> 16 & 0xFF) + ((b >> 16 & 0xFF) - (a >> 16 & 0xFF)) * f);
		int g = (int) Math.round((a >> 8 & 0xFF) + ((b >> 8 & 0xFF) - (a >> 8 & 0xFF)) * f);
		int bl = (int) Math.round((a & 0xFF) + ((b & 0xFF) - (a & 0xFF)) * f);
		return r << 16 | g << 8 | bl;
	}
}
