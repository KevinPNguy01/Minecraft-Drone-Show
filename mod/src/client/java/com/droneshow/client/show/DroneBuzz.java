package com.droneshow.client.show;

import com.droneshow.DroneShowMod;
import com.droneshow.Settings;
import com.droneshow.show.DroneShow;
import com.droneshow.show.ShowTransform;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * The drones' buzzing. Thousands of drones share two sounds, one drone's and a swarm's: what the drones sound like
 * together decides how loud each is, where it comes from and how high it is. It plays on the Ambient/Environment
 * volume slider, times the player's own setting (/droneshow buzz).
 */
public final class DroneBuzz {
	private static final String FILE = "droneshow-buzz.json";
	/** Drones are listened to every this many ticks. */
	private static final int EVERY_TICKS = 2;
	/** How much of the way to its new value a sound goes each tick. */
	private static final double EASE = 0.2;
	/** A drone this close, in blocks, is heard half as much as one that's right here. */
	private static final double NEAR = 6;
	/** How far drones carry: the air swallows about two thirds of their buzzing every this many blocks. */
	private static final double CARRY = 30;
	/** Farther drones can't be heard at all. */
	private static final double MAX_DISTANCE = 320;
	/** Quieter than this is silence. */
	private static final double SILENCE = 0.01;
	/** How far ahead to look for how fast a drone flies, so motors start just before takeoff. */
	private static final double AHEAD_SECONDS = 0.5;
	/** Slower than this, in blocks a second, is standing still: on the ground, that's with the motors off. */
	private static final double STILL = 0.2;
	/** How high above the show's lowest point still counts as the ground, which isn't always even. */
	private static final double GROUND = 2;

	/** 0 to 100, and what it was before it was turned off. */
	private static int volume = 100, lastVolume = 100;
	private static @Nullable Loop drone, swarm;
	private static int ticks;
	// What the drones sound like, and what's played, which is on the way there.
	private static double targetLoudness, targetShare, targetPitch = 1;
	private static double loudness, share, pitch = 1;
	private static Vec3 targetDirection = new Vec3(0, 1, 0), direction = targetDirection;

	private record Saved(int volume, int lastVolume) {
	}

	private DroneBuzz() {
	}

	public static void load() {
		Saved saved = Settings.load(FILE, Saved.class);
		if (saved != null) {
			volume = Math.clamp(saved.volume, 0, 100);
			lastVolume = saved.lastVolume < 1 ? 100 : Math.min(saved.lastVolume, 100);
		}
	}

	/** Sets the volume (0 to 100), or turns the buzzing off or back on if it's negative. */
	static void setVolume(int value) {
		volume = value >= 0 ? Math.min(value, 100) : volume == 0 ? lastVolume : 0;
		if (volume > 0) {
			lastVolume = volume;
		}
		Settings.save(FILE, new Saved(volume, lastVolume));
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null) {
			mc.player.sendSystemMessage(Component.literal(volume == 0 ? "Drone buzzing is off." : "Drone buzzing is at " + volume + "%.")
				.withStyle(ChatFormatting.GRAY));
		}
	}

	public static int volume() {
		return volume;
	}

	/** What's played, for tests and debugging: loudness, the swarm's share of it, pitch, and how many sounds play. */
	public static double[] state() {
		return new double[] {loudness * volume / 100, share, pitch, (drone != null ? 1 : 0) + (swarm != null ? 1 : 0)};
	}

	static void tick(Minecraft mc) {
		ticks++;
		if (mc.level == null) {
			targetLoudness = loudness = 0;
		} else if (volume == 0 || ClientShows.active().isEmpty()) {
			targetLoudness = 0;
		} else if (ticks % EVERY_TICKS == 0) {
			listen(mc.gameRenderer.mainCamera().position());
		}
		loudness = Mth.lerp(EASE, loudness, targetLoudness);
		share = Mth.lerp(EASE, share, targetShare);
		pitch = Mth.lerp(EASE, pitch, targetPitch);
		direction = direction.lerp(targetDirection, EASE);
		double level = loudness * volume / 100;
		drone = play(mc, drone, "drone", level * Math.sqrt(1 - share));
		swarm = play(mc, swarm, "swarm", level * Math.sqrt(share));
	}

	/** Starts, adjusts or stops one of the sounds. */
	private static @Nullable Loop play(Minecraft mc, @Nullable Loop loop, String name, double level) {
		if (loop != null && (level < SILENCE || !mc.getSoundManager().isActive(loop))) {
			// Reloading resources, or leaving the world, stops every sound: if need be it's started again below.
			loop.end();
			loop = null;
		}
		if (loop == null) {
			if (level < SILENCE * 2 || ticks % 10 != 0) {
				return null;
			}
			loop = new Loop(name);
			loop.set(mc, level);
			return mc.getSoundManager().play(loop) == net.minecraft.client.sounds.SoundEngine.PlayResult.NOT_STARTED ? null : loop;
		}
		loop.set(mc, level);
		return loop;
	}

	/** Adds up what every drone sounds like from {@code ear}. */
	private static void listen(Vec3 ear) {
		double sum = 0, loudest = 0, pitches = 0, dx = 0, dy = 0, dz = 0;
		double[] now = new double[3], next = new double[3];
		for (ClientShows.ClientShow active : ClientShows.active()) {
			DroneShow show = active.show();
			ShowTransform transform = active.transform();
			if (show == null || transform == null || active.paused()) {
				continue;
			}
			double seconds = active.seconds(0), later = seconds + AHEAD_SECONDS;
			int i = show.segment(seconds), j = show.segment(later);
			double f = show.fraction(i, seconds), g = show.fraction(j, later);
			double ground = active.groundY() + GROUND * transform.scale();
			for (int d = 0; d < show.droneCount(); d++) {
				transform.worldPosition(show, d, i, f, now);
				double x = now[0] - ear.x, y = now[1] - ear.y, z = now[2] - ear.z;
				double squared = x * x + y * y + z * z;
				if (squared > MAX_DISTANCE * MAX_DISTANCE) {
					continue;
				}
				transform.worldPosition(show, d, j, g, next);
				double vx = (next[0] - now[0]) / AHEAD_SECONDS, vy = (next[1] - now[1]) / AHEAD_SECONDS, vz = (next[2] - now[2]) / AHEAD_SECONDS;
				double speed = Math.sqrt(vx * vx + vy * vy + vz * vz);
				if (speed < STILL && now[1] < ground) {
					continue;
				}
				double distance = Math.sqrt(squared);
				double heard = Math.exp(-distance / CARRY) / (1 + squared / (NEAR * NEAR));
				sum += heard;
				loudest = Math.max(loudest, heard);
				// Motors turn faster to climb and to fly fast, and slower to sink.
				pitches += heard * (1 + 0.12 * Math.tanh(vy / 4) + 0.1 * Math.tanh(speed / 10));
				double part = heard / Math.max(distance, 0.5);
				dx += x * part;
				dy += y * part;
				dz += z * part;
			}
		}
		if (sum < 1e-9) {
			targetLoudness = 0;
			return;
		}
		double strength = Math.sqrt(sum);
		targetLoudness = strength / (strength + 1);
		// How many drones as loud as the loudest there would be: one is heard by itself, a dozen are a swarm.
		targetShare = Math.clamp((sum / loudest - 1) / 11, 0, 1);
		targetPitch = pitches / sum;
		// Drones all around sound like drones overhead: the same in both ears.
		Vec3 mean = new Vec3(dx / sum, dy / sum, dz / sum);
		targetDirection = mean.add(0, Math.max(0, 1 - mean.length()), 0);
	}

	/** One of the two sounds, over and over. */
	private static final class Loop extends AbstractTickableSoundInstance {
		Loop(String name) {
			super(SoundEvent.createVariableRangeEvent(DroneShowMod.id(name)), SoundSource.AMBIENT, SoundInstance.createUnseededRandom());
			this.looping = true;
			this.attenuation = SoundInstance.Attenuation.NONE; // listen() works out how loud it is from here
		}

		void set(Minecraft mc, double level) {
			Vec3 ear = mc.gameRenderer.mainCamera().position();
			this.x = ear.x + direction.x;
			this.y = ear.y + direction.y;
			this.z = ear.z + direction.z;
			this.volume = (float) level;
			this.pitch = (float) DroneBuzz.pitch;
		}

		void end() {
			this.stop();
		}

		@Override
		public boolean canStartSilent() {
			return true;
		}

		@Override
		public void tick() {
		}
	}
}
