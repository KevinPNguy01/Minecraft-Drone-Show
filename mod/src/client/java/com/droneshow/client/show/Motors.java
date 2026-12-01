package com.droneshow.client.show;

import com.droneshow.show.DroneShow;
import com.droneshow.show.ShowTransform;

/** When a drone's motors run, for its sound and its propellers: always, except while it stands on the ground. */
public final class Motors {
	/** How far ahead to look for how fast a drone flies, so motors start just before takeoff. */
	public static final double AHEAD_SECONDS = 0.5;
	/** Slower than this, in blocks a second, is standing still: on the ground, that's with the motors off. */
	private static final double STILL = 0.2;
	/** How high above the show's lowest point still counts as the ground, which isn't always even. */
	private static final double GROUND = 2;

	private Motors() {
	}

	/** Below this height in the world, drones are on the ground. */
	public static double ground(ClientShows.ClientShow active, ShowTransform transform) {
		return active.groundY() + GROUND * transform.scale();
	}

	/** Whether the motors run of a drone that's at height {@code y} and flies at {@code speed} for the next while. */
	static boolean on(double y, double ground, double speed) {
		return y >= ground || speed >= STILL;
	}

	/** The same for drone {@code d}, which is at {@code now}, from where it will be at {@code later}. {@code next} is overwritten. */
	public static boolean on(DroneShow show, ShowTransform transform, int d, double[] now, double ground, int segment, double fraction, double[] next) {
		if (now[1] >= ground) {
			return true;
		}
		transform.worldPosition(show, d, segment, fraction, next);
		double x = next[0] - now[0], y = next[1] - now[1], z = next[2] - now[2];
		return on(now[1], ground, Math.sqrt(x * x + y * y + z * z) / AHEAD_SECONDS);
	}
}
