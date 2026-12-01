package com.droneshow.show;

import com.droneshow.command.Controls;
import com.droneshow.network.ShowPayloads;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.BossEvent;
import net.minecraft.world.phys.Vec3;

/**
 * Keeps time for the shows playing on the server and tells clients about them. Clients draw the drones themselves
 * (see the client's ClientShows), so this class only decides when a show is and who should see it: every player in
 * the show's dimension, however far away.
 */
public final class ShowPlayer {
	public static final int TICKS_PER_SECOND = 20;
	/**
	 * A show waits this long after it's played, its drones sitting on the ground as they are at the start. It gives
	 * everyone's client time to receive and read the show (a second or so for a big one) so nobody misses the start.
	 */
	public static final int START_DELAY_TICKS = 30;
	/** Drones stay on their final position this long before they disappear. */
	private static final int END_HOLD_TICKS = 3 * TICKS_PER_SECOND;
	/** How often the server re-sends every show's time so clients don't drift. */
	private static final int RESYNC_TICKS = 5 * TICKS_PER_SECOND;
	/** Ticks farther apart than this are from before and after a pause, or something slow. */
	private static final double LONG_GAP_SECONDS = 0.25;
	private static final List<ActiveShow> ACTIVE = new ArrayList<>();
	/** Show file hashes each online player has already received. */
	private static final Map<UUID, Set<String>> SENT_DATA = new HashMap<>();
	private static int nextId = 1;
	private static int stops;

	private ShowPlayer() {
	}

	/**
	 * Starts {@code show} with its ground center at {@code origin}. {@code facing} is the horizontal direction the audience looks in.
	 */
	public static ActiveShow start(LoadedShow show, ServerLevel level, Vec3 origin, Vec3 facing, double scale) {
		ActiveShow active = new ActiveShow(nextId++, show, level, origin, facing, scale);
		ACTIVE.add(active);
		active.updateAudience(true);
		return active;
	}

	public static List<ActiveShow> active() {
		return ACTIVE;
	}

	/** How many times shows were stopped: a show that was loading meanwhile doesn't start. */
	public static int stops() {
		return stops;
	}

	public static int stopAll() {
		stops++;
		int n = ACTIVE.size();
		ACTIVE.forEach(ActiveShow::stop);
		ACTIVE.clear();
		return n;
	}

	public static void tick() {
		Iterator<ActiveShow> it = ACTIVE.iterator();
		while (it.hasNext()) {
			ActiveShow active = it.next();
			if (!active.tick()) {
				active.stop();
				it.remove();
			}
		}
	}

	/** Forgets what a disconnected player had received. */
	public static void onDisconnect(ServerPlayer player) {
		SENT_DATA.remove(player.getUUID());
		for (ActiveShow show : ACTIVE) {
			show.audience.remove(player.getUUID());
			show.bar.removePlayer(player);
		}
	}

	/** Shows or hides the playback bar for players who just turned their controls on or off. */
	public static void updateControls() {
		ACTIVE.forEach(s -> s.updateAudience(false));
	}

	private static void send(ServerPlayer player, CustomPacketPayload payload) {
		if (ServerPlayNetworking.canSend(player, payload.type())) {
			ServerPlayNetworking.send(player, payload);
		}
	}

	public static final class ActiveShow {
		private final int id;
		private final LoadedShow loaded;
		private final ServerLevel level;
		private final Vec3 origin;
		private final Vec3 facing;
		private final double scale;
		/** Players currently being shown this show. */
		private final Set<UUID> audience = new HashSet<>();
		/** Show time, in seconds; negative while the show waits to start. */
		private double seconds = -START_DELAY_TICKS / (double) TICKS_PER_SECOND;
		/** Server ticks since the show was played, for scheduling resends. */
		private int ticks;
		private long lastTick = System.nanoTime();
		private boolean paused;
		/** The playback bar at the top of the screen, for those who have the controls on: name, time, duration and progress. */
		private final ServerBossEvent bar = new ServerBossEvent(UUID.randomUUID(), Component.empty(),
			BossEvent.BossBarColor.BLUE, BossEvent.BossBarOverlay.PROGRESS);
		private String barText = "";

		ActiveShow(int id, LoadedShow loaded, ServerLevel level, Vec3 origin, Vec3 facing, double scale) {
			this.id = id;
			this.loaded = loaded;
			this.level = level;
			this.origin = origin;
			this.facing = new Vec3(facing.x, 0, facing.z).normalize();
			this.scale = scale;
			this.updateBar();
		}

		public DroneShow show() {
			return this.loaded.show();
		}

		public float seconds() {
			return (float) this.seconds;
		}

		public boolean paused() {
			return this.paused;
		}

		/** For tests. */
		public boolean barShownTo(ServerPlayer player) {
			return this.bar.getPlayers().contains(player);
		}

		public void setPaused(boolean paused) {
			this.paused = paused;
			this.broadcastState();
			this.updateBar();
		}

		/** Jumps to {@code seconds} into the show. */
		public void seek(double seconds) {
			this.seconds = Math.clamp(seconds, 0, this.show().durationSeconds());
			this.broadcastState();
			this.updateBar();
		}

		/** Advances one tick; returns false when the show is over. */
		boolean tick() {
			// Show time follows the clock, like players' games do, however unevenly ticks come. A long gap counts as one
			// tick: the game was paused, which pauses the show too, or it was loading something, after which the server
			// runs the missed ticks back to back to catch up, and the show mustn't race ahead with them.
			long now = System.nanoTime();
			if (!this.paused) {
				double gap = (now - this.lastTick) / 1e9;
				this.seconds += gap > LONG_GAP_SECONDS ? 1.0 / TICKS_PER_SECOND : gap;
			}
			this.lastTick = now;
			this.ticks++;
			if (this.ticks % 10 == 0) {
				this.updateAudience(false);
			}
			if (this.ticks % RESYNC_TICKS == 0) {
				this.broadcastState();
			}
			this.updateBar();
			return this.seconds <= this.show().durationSeconds() + END_HOLD_TICKS / (double) TICKS_PER_SECOND;
		}

		/** Starts the show for players who arrived in this dimension and ends it for those who left. */
		void updateAudience(boolean force) {
			Set<UUID> present = new HashSet<>();
			for (ServerPlayer player : this.level.players()) {
				present.add(player.getUUID());
				if (force || !this.audience.contains(player.getUUID())) {
					Set<String> sent = SENT_DATA.computeIfAbsent(player.getUUID(), u -> new HashSet<>());
					if (sent.add(this.loaded.hash())) {
						send(player, new ShowPayloads.ShowData(this.loaded.hash(), this.loaded.bytes()));
					}
					send(player, this.state());
					this.audience.add(player.getUUID());
				}
				if (Controls.on(player)) {
					this.bar.addPlayer(player);
				} else {
					this.bar.removePlayer(player);
				}
			}
			for (Iterator<UUID> it = this.audience.iterator(); it.hasNext(); ) {
				UUID uuid = it.next();
				if (!present.contains(uuid)) {
					ServerPlayer player = this.level.getServer().getPlayerList().getPlayer(uuid);
					if (player != null) {
						send(player, new ShowPayloads.ShowStop(this.id));
						this.bar.removePlayer(player);
					}
					it.remove();
				}
			}
		}

		/** Shows the show's name, time / duration and progress; the bar turns yellow while paused. */
		private void updateBar() {
			float duration = this.show().durationSeconds();
			String time;
			if (this.seconds < 0) {
				time = "starting…";
			} else if (this.seconds >= duration) {
				time = clock(duration) + " / " + clock(duration) + "  ended";
			} else {
				time = clock(this.seconds) + " / " + clock(duration) + (this.paused ? "  ❚❚ paused" : "");
			}
			if (!time.equals(this.barText)) {
				this.barText = time;
				this.bar.setName(Component.literal(this.show().name()).withStyle(ChatFormatting.AQUA)
					.append(Component.literal("  " + time).withStyle(ChatFormatting.WHITE)));
			}
			this.bar.setColor(this.paused ? BossEvent.BossBarColor.YELLOW : BossEvent.BossBarColor.BLUE);
			this.bar.setProgress((float) Math.clamp(this.seconds / duration, 0.0, 1.0));
		}

		private static String clock(double seconds) {
			int s = (int) Math.floor(seconds);
			return String.format("%d:%02d", s / 60, s % 60);
		}

		private ShowPayloads.ShowState state() {
			return new ShowPayloads.ShowState(this.id, this.loaded.hash(), this.origin.x, this.origin.y, this.origin.z,
				(float) this.facing.x, (float) this.facing.z, (float) this.scale, this.seconds(), this.paused,
				this.show().musicSound());
		}

		private void broadcastState() {
			ShowPayloads.ShowState state = this.state();
			for (ServerPlayer player : this.level.players()) {
				if (this.audience.contains(player.getUUID())) {
					send(player, state);
				}
			}
		}

		void stop() {
			for (ServerPlayer player : this.level.getServer().getPlayerList().getPlayers()) {
				if (this.audience.contains(player.getUUID())) {
					send(player, new ShowPayloads.ShowStop(this.id));
				}
			}
			this.audience.clear();
			this.bar.removeAllPlayers();
		}
	}
}
