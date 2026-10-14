package com.droneshow.client.show;

import com.droneshow.DroneShowMod;
import com.droneshow.network.ShowPayloads;
import com.droneshow.show.DroneShow;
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
import org.jspecify.annotations.Nullable;

/**
 * The shows this client is watching. The server sends each show file once and then its timing; the client advances
 * the clock every tick and interpolates between ticks when drawing, so motion is smooth at any frame rate.
 */
public final class ClientShows {
	/** Parsed show files by hash. Kept for the whole connection so replays don't resend them. */
	private static final Map<String, DroneShow> DATA = new ConcurrentHashMap<>();
	private static final Map<Integer, ClientShow> ACTIVE = new LinkedHashMap<>();

	private ClientShows() {
	}

	public static void register() {
		ClientPlayNetworking.registerGlobalReceiver(ShowPayloads.ShowData.TYPE, (payload, context) ->
			// Parsing a big show takes ~100 ms, so do it off the render thread.
			CompletableFuture.runAsync(() -> {
				try {
					DATA.put(payload.hash(), DroneShow.load(payload.hash(), payload.bytes()));
				} catch (IOException e) {
					DroneShowMod.LOGGER.error("Could not read show {} from server", payload.hash(), e);
				}
			}));
		ClientPlayNetworking.registerGlobalReceiver(ShowPayloads.ShowState.TYPE, (payload, context) -> {
			ClientShow show = ACTIVE.get(payload.id());
			if (show == null || !show.state.hash().equals(payload.hash())) {
				ACTIVE.put(payload.id(), new ClientShow(payload));
			} else {
				show.update(payload);
			}
		});
		ClientPlayNetworking.registerGlobalReceiver(ShowPayloads.ShowStop.TYPE, (payload, context) -> {
			if (payload.id() == ShowPayloads.ShowStop.ALL) {
				ACTIVE.clear();
			} else {
				ACTIVE.remove(payload.id());
			}
		});
		ClientTickEvents.END_CLIENT_TICK.register(client -> ACTIVE.values().forEach(ClientShow::tick));
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
			ACTIVE.clear();
			DATA.clear();
		});
	}

	public static Collection<ClientShow> active() {
		return ACTIVE.values();
	}

	public static final class ClientShow {
		private ShowPayloads.ShowState state;
		private double seconds;
		private @Nullable ShowTransform transform;

		ClientShow(ShowPayloads.ShowState state) {
			this.update(state);
		}

		void update(ShowPayloads.ShowState state) {
			this.state = state;
			this.seconds = state.seconds();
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
