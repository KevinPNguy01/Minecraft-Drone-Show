package com.droneshow.client.render;

import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.util.Mth;

public class DroneRenderState extends EntityRenderState {
	/** Full speed, in radians a second. */
	private static final float SPEED = 34;
	private static final double SPIN_UP_SECONDS = 0.6;
	private static final double MAX_GAP = 0.5;

	/** LED color as 0xRRGGBB. */
	public int color;
	public boolean lit;
	/** How far the propellers have turned, in radians. */
	public float propellerAngle;
	/** How fast they turn, from 0 (stopped) to 1, and the show time that was at. */
	private float propellerSpeed;
	private double seconds = Double.NaN;

	/** Turns the propellers up to this moment of the show. They speed up and slow down as the motors go on and off. */
	void turnPropellers(double seconds, boolean motorsOn) {
		double passed = seconds - this.seconds;
		if (!(Math.abs(passed) <= MAX_GAP)) {
			// First seen, or seen again after a while or a skip.
			this.propellerSpeed = motorsOn ? 1 : 0;
		} else if (passed > 0) {
			float change = (float) (passed / SPIN_UP_SECONDS);
			float before = this.propellerSpeed;
			this.propellerSpeed = Math.clamp(before + (motorsOn ? change : -change), 0.0F, 1.0F);
			this.propellerAngle = (this.propellerAngle + (float) passed * SPEED * (before + this.propellerSpeed) / 2) % Mth.TWO_PI;
		} else {
			return; // paused, or put back a little to stay in step with the server
		}
		this.seconds = seconds;
	}

	public float propellerSpeed() {
		return this.propellerSpeed;
	}
}
