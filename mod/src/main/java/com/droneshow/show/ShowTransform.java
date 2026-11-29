package com.droneshow.show;

/**
 * Places a show in the world: its footprint centered on {@code origin}, scaled, and turned so the audience
 * looking along {@code facing} sees the show's front (show +X to their right, show +Z toward them).
 */
public final class ShowTransform {
	private final double originX, originY, originZ, scale;
	private final double rightX, rightZ, towardX, towardZ;
	private final double centerX, centerZ;
	private final double[] scratch = new double[3];

	public ShowTransform(DroneShow show, double originX, double originY, double originZ, double facingX, double facingZ, double scale) {
		double len = Math.sqrt(facingX * facingX + facingZ * facingZ);
		double fx = len > 1e-6 ? facingX / len : 0;
		double fz = len > 1e-6 ? facingZ / len : -1;
		this.originX = originX;
		this.originY = originY;
		this.originZ = originZ;
		this.scale = scale;
		this.rightX = -fz;
		this.rightZ = fx;
		this.towardX = -fx;
		this.towardZ = -fz;
		float[] c = show.center();
		if (c != null) {
			this.centerX = c[0];
			this.centerZ = c[1];
		} else {
			float[] b = show.bounds();
			this.centerX = (b[0] + b[3]) / 2.0;
			this.centerZ = (b[2] + b[5]) / 2.0;
		}
	}

	/** Writes drone {@code drone}'s world position at {@code seconds} into {@code out}. Not thread-safe. */
	public void worldPosition(DroneShow show, int drone, double seconds, double[] out) {
		int i = show.segment(seconds);
		this.worldPosition(show, drone, i, show.fraction(i, seconds), out);
	}

	/** Same, with the key segment and eased fraction already looked up (see {@link DroneShow#segment}). */
	public void worldPosition(DroneShow show, int drone, int segment, double fraction, double[] out) {
		show.position(drone, segment, fraction, this.scratch);
		double x = (this.scratch[0] - this.centerX) * this.scale;
		double y = this.scratch[1] * this.scale;
		double z = (this.scratch[2] - this.centerZ) * this.scale;
		out[0] = this.originX + x * this.rightX + z * this.towardX;
		out[1] = this.originY + y;
		out[2] = this.originZ + x * this.rightZ + z * this.towardZ;
	}

	public double scale() {
		return this.scale;
	}

	/** Yaw in degrees that turns a model's front (-Z) toward the audience. */
	public float audienceYaw() {
		return (float) Math.toDegrees(Math.atan2(-this.towardX, this.towardZ));
	}
}
