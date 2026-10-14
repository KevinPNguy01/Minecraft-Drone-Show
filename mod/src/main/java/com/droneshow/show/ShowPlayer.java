package com.droneshow.show;

import com.droneshow.DroneShowMod;
import com.droneshow.entity.DroneEntity;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * Plays shows on the server: spawns one {@link DroneEntity} per drone, then moves each drone and sets its LED color every tick.
 * Every show is placed at an origin and turned to face its audience.
 */
public final class ShowPlayer {
	private static final int TICKS_PER_SECOND = 20;
	/** Drones stay on their final position this long before they disappear. */
	private static final int END_HOLD_TICKS = 3 * TICKS_PER_SECOND;
	private static final List<ActiveShow> ACTIVE = new ArrayList<>();

	private ShowPlayer() {
	}

	/**
	 * Starts {@code show} with its ground center at {@code origin}. {@code facing} is the horizontal direction the audience looks in.
	 */
	public static ActiveShow start(DroneShow show, ServerLevel level, Vec3 origin, Vec3 facing, double scale) {
		ActiveShow active = new ActiveShow(show, level, origin, facing, scale);
		active.spawn();
		ACTIVE.add(active);
		return active;
	}

	public static List<ActiveShow> active() {
		return ACTIVE;
	}

	public static int stopAll() {
		int n = ACTIVE.size();
		ACTIVE.forEach(ActiveShow::remove);
		ACTIVE.clear();
		return n;
	}

	public static void tick() {
		Iterator<ActiveShow> it = ACTIVE.iterator();
		while (it.hasNext()) {
			ActiveShow active = it.next();
			if (!active.tick()) {
				active.remove();
				it.remove();
			}
		}
	}

	public static final class ActiveShow {
		private final DroneShow show;
		private final ServerLevel level;
		private final Vec3 origin;
		private final double scale;
		// Unit vectors: show +X goes to the audience's right, show +Z comes toward the audience.
		private final double rightX, rightZ, towardX, towardZ;
		// Offsets that center the show's footprint on the origin.
		private final double centerX, centerZ;
		private final List<DroneEntity> drones = new ArrayList<>();
		private final double[] scratch = new double[3];
		private int ticks;
		private boolean paused;

		ActiveShow(DroneShow show, ServerLevel level, Vec3 origin, Vec3 facing, double scale) {
			this.show = show;
			this.level = level;
			this.origin = origin;
			this.scale = scale;
			Vec3 forward = new Vec3(facing.x, 0, facing.z).normalize();
			this.rightX = -forward.z;
			this.rightZ = forward.x;
			this.towardX = -forward.x;
			this.towardZ = -forward.z;
			float[] b = show.bounds();
			this.centerX = (b[0] + b[3]) / 2.0;
			this.centerZ = (b[2] + b[5]) / 2.0;
		}

		public DroneShow show() {
			return this.show;
		}

		public float seconds() {
			return this.ticks / (float) TICKS_PER_SECOND;
		}

		public boolean paused() {
			return this.paused;
		}

		public void setPaused(boolean paused) {
			this.paused = paused;
		}

		/** Jumps to {@code seconds} into the show. */
		public void seek(double seconds) {
			this.ticks = (int) Math.round(Math.clamp(seconds, 0, this.show.durationSeconds()) * TICKS_PER_SECOND) - 1;
			boolean wasPaused = this.paused;
			this.paused = false;
			this.tick();
			this.paused = wasPaused;
		}

		void spawn() {
			for (int d = 0; d < this.show.droneCount(); d++) {
				DroneEntity drone = new DroneEntity(DroneShowMod.DRONE, this.level);
				Vec3 pos = this.worldPosition(d, 0);
				drone.setPos(pos.x, pos.y, pos.z);
				drone.setColor(this.show.color(d, 0));
				this.level.addFreshEntity(drone);
				this.drones.add(drone);
			}
		}

		/** Advances one tick; returns false when the show is over. */
		boolean tick() {
			if (this.paused) {
				return true;
			}
			this.ticks++;
			double seconds = this.ticks / (double) TICKS_PER_SECOND;
			for (int d = 0; d < this.drones.size(); d++) {
				DroneEntity drone = this.drones.get(d);
				if (drone.isRemoved()) {
					continue;
				}
				Vec3 pos = this.worldPosition(d, seconds);
				drone.setPos(pos.x, pos.y, pos.z);
				drone.setColor(this.show.color(d, seconds));
			}
			return this.ticks <= this.show.durationSeconds() * TICKS_PER_SECOND + END_HOLD_TICKS;
		}

		private Vec3 worldPosition(int drone, double seconds) {
			this.show.position(drone, seconds, this.scratch);
			double x = (this.scratch[0] - this.centerX) * this.scale;
			double y = this.scratch[1] * this.scale;
			double z = (this.scratch[2] - this.centerZ) * this.scale;
			return new Vec3(
				this.origin.x + x * this.rightX + z * this.towardX,
				this.origin.y + y,
				this.origin.z + x * this.rightZ + z * this.towardZ
			);
		}

		void remove() {
			for (DroneEntity drone : this.drones) {
				drone.remove(Entity.RemovalReason.DISCARDED);
			}
			this.drones.clear();
		}
	}
}
