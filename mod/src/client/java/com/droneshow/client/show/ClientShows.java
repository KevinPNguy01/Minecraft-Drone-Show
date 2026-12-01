package com.droneshow.client.show;

import com.droneshow.DroneShowMod;
import com.droneshow.network.ShowPayloads;
import com.droneshow.show.DroneShow;
import com.droneshow.show.LoadedShow;
import com.droneshow.show.ShowCodec;
import com.droneshow.show.ShowPlayer;
import com.droneshow.show.ShowTransform;
import java.io.IOException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

/**
 * The shows this client is watching. The server sends each show file once and then its timing; the client advances
 * the clock every tick and interpolates between ticks when drawing, so motion is smooth at any frame rate.
 */
public final class ClientShows {
	/** Parsed show files by hash. Kept for the whole connection so replays don't resend them. */
	private static final Map<String, DroneShow> DATA = new ConcurrentHashMap<>();
	/** Whether a single-player game uses the show its server has read, instead of the one it's sent: tests turn it off. */
	public static volatile boolean sharing = true;
	/** Counts connections that ended, so what was still being read then is dropped. */
	private static int connections;
	private static final Map<Integer, ClientShow> ACTIVE = new LinkedHashMap<>();

	private ClientShows() {
	}

	public static void register() {
		ClientPlayNetworking.registerGlobalReceiver(ShowPayloads.ShowData.TYPE, (payload, context) -> {
			// In single player the server in this same game has already read the show.
			LoadedShow here = sharing && context.client().hasSingleplayerServer() ? DroneShowMod.LIBRARY.withHash(payload.hash()) : null;
			if (here != null) {
				DATA.put(payload.hash(), here.show());
				return;
			}
			// Reading a big show takes seconds, so do it off the render thread.
			int connection = connections;
			CompletableFuture.runAsync(() -> {
				try {
					DroneShow show = ShowCodec.read(payload.hash(), payload.bytes());
					context.client().execute(() -> {
						if (connection == connections) {
							DATA.put(payload.hash(), show);
						}
					});
				} catch (IOException | RuntimeException | OutOfMemoryError e) {
					DroneShowMod.LOGGER.error("Could not read show {} from server", payload.hash(), e);
				}
			});
		});
		ClientPlayNetworking.registerGlobalReceiver(ShowPayloads.ShowState.TYPE, (payload, context) -> {
			ClientShow show = ACTIVE.get(payload.id());
			if (show == null || !show.state.hash().equals(payload.hash())) {
				ClientShow old = ACTIVE.put(payload.id(), new ClientShow(payload));
				if (old != null) {
					old.stopMusic();
				}
			} else {
				show.update(payload);
			}
		});
		ClientPlayNetworking.registerGlobalReceiver(ShowPayloads.ShowStop.TYPE, (payload, context) -> {
			if (payload.id() == ShowPayloads.ShowStop.ALL) {
				ACTIVE.values().forEach(ClientShow::stopMusic);
				ACTIVE.clear();
			} else {
				ClientShow stopped = ACTIVE.remove(payload.id());
				if (stopped != null) {
					stopped.stopMusic();
				}
			}
		});
		ClientPlayNetworking.registerGlobalReceiver(ShowPayloads.Buzz.TYPE, (payload, context) -> DroneBuzz.setVolume(payload.volume()));
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			// The client keeps ticking while the game menu pauses a singleplayer world, but the server, which keeps
			// the show's time, doesn't. Showing ahead would make the drones jump back when the game resumes.
			if (!client.isPaused()) {
				ACTIVE.values().forEach(ClientShow::tick);
				DroneBuzz.tick(client);
			}
		});
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
			ACTIVE.values().forEach(ClientShow::stopMusic);
			ACTIVE.clear();
			DATA.clear();
			connections++;
		});
	}

	public static Collection<ClientShow> active() {
		return ACTIVE.values();
	}

	public static final class ClientShow {
		private ShowPayloads.ShowState state;
		private double seconds;
		private @Nullable ShowTransform transform;
		private @Nullable ShowMusic music;
		private double groundY = Double.NaN;
		private static final double SEEK_SECONDS = 2.0;
		private static final int STOP_FADE_TICKS = 40;
		private static final int SWAP_FADE_TICKS = 4;

		ClientShow(ShowPayloads.ShowState state) {
			this.update(state);
		}

		/**
		 * Starts the music where the show is: from the top when it's played (it starts with the 1.5 s wait), partway
		 * through after a skip or for someone who joins mid-show.
		 */
		private void startMusic() {
			ShowPayloads.ShowState state = this.state;
			Identifier sound = Identifier.tryParse(state.music());
			DroneShow show = this.show();
			if (this.music == null && !state.music().isEmpty() && sound != null && !state.paused()
				&& (show == null || this.seconds < show.durationSeconds())) {
				Minecraft mc = Minecraft.getInstance();
				mc.getMusicManager().stopPlaying();  // the disc takes over from the game's own music
				this.music = new ShowMusic(sound, this.seconds + ShowPlayer.START_DELAY_TICKS / (double) ShowPlayer.TICKS_PER_SECOND);
				DroneShowMod.LOGGER.info("Playing {} with show {}: {}", sound, state.id(), mc.getSoundManager().play(this.music));
			}
		}

		void update(ShowPayloads.ShowState state) {
			// Jumping in the show (seek, skip, restart) quickly fades the music out and starts it again at the new
			// moment. Small corrections from the server's regular time updates don't count. Pausing pauses the
			// music, and it carries on from there.
			boolean jumped = Math.abs(state.seconds() - this.seconds) > SEEK_SECONDS;
			if (jumped) {
				this.stopMusic(SWAP_FADE_TICKS);
			}
			this.state = state;
			this.seconds = state.seconds();
			if (this.music != null) {
				this.music.setPaused(state.paused());
			} else {
				this.startMusic();
			}
		}

		/** How far into the song the current music started, or -1 without music: for tests and debugging. */
		public double musicStartSeconds() {
			return this.music == null ? -1 : this.music.startSeconds();
		}

		/** "none", "playing", "paused" or "stopped": for tests and debugging. */
		public String musicState() {
			if (this.music == null) {
				return "none";
			}
			return this.music.isStopped() ? "stopped" : this.music.paused() ? "paused" : "playing";
		}

		void stopMusic() {
			this.stopMusic(STOP_FADE_TICKS);
		}

		private void stopMusic(int fadeTicks) {
			if (this.music != null) {
				this.music.fadeOut(fadeTicks);
				this.music = null;
			}
		}

		void tick() {
			// Keep time even while the data is still arriving, so the show starts in step with the server.
			if (!this.state.paused()) {
				DroneShow show = this.show();
				double end = show != null ? show.durationSeconds() : Double.MAX_VALUE;
				this.seconds = Math.min(this.seconds + 1.0 / ShowPlayer.TICKS_PER_SECOND, end);
			}
		}

		/** The show's data, or null while it is still arriving. */
		public @Nullable DroneShow show() {
			return DATA.get(this.state.hash());
		}

		/** Where the show is placed; null while the data is still arriving. */
		public @Nullable ShowTransform transform() {
			DroneShow show = this.show();
			if (this.transform == null && show != null) {
				ShowPayloads.ShowState s = this.state;
				this.transform = new ShowTransform(show, s.x(), s.y(), s.z(), s.facingX(), s.facingZ(), s.scale());
			}
			return this.transform;
		}

		boolean paused() {
			return this.state.paused();
		}

		/** How high the show's lowest point is in the world. Only once the data is here. */
		public double groundY() {
			DroneShow show = this.show();
			if (Double.isNaN(this.groundY) && show != null) {
				this.groundY = this.state.y() + show.bounds()[1] * this.state.scale();
			}
			return this.groundY;
		}

		/** Show time to draw at, {@code partialTick} (0..1) of the way to the next tick. */
		public double seconds(float partialTick) {
			DroneShow show = this.show();
			if (this.state.paused() || show == null) {
				return this.seconds;
			}
			return Math.min(this.seconds + partialTick / ShowPlayer.TICKS_PER_SECOND, show.durationSeconds());
		}
	}
}
