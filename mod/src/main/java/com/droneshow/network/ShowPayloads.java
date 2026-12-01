package com.droneshow.network;

import com.droneshow.DroneShowMod;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * Server-to-client messages. The server sends a show's file once per player (cached by hash on the client),
 * then only small state messages; each client moves and draws the drones itself, so render distance doesn't matter.
 */
public final class ShowPayloads {
	/** Largest show the server will send (as {@code ShowCodec} writes it). */
	public static final int MAX_SHOW_BYTES = 192 * 1024 * 1024;

	private ShowPayloads() {
	}

	public static void register() {
		PayloadTypeRegistry.clientboundPlay().registerLarge(ShowData.TYPE, ShowData.CODEC, MAX_SHOW_BYTES + 1024);
		PayloadTypeRegistry.clientboundPlay().register(ShowState.TYPE, ShowState.CODEC);
		PayloadTypeRegistry.clientboundPlay().register(ShowStop.TYPE, ShowStop.CODEC);
		PayloadTypeRegistry.clientboundPlay().register(Buzz.TYPE, Buzz.CODEC);
	}

	/** A whole show, as {@code ShowCodec} writes it. */
	public record ShowData(String hash, byte[] bytes) implements CustomPacketPayload {
		public static final Type<ShowData> TYPE = new Type<>(DroneShowMod.id("show_data"));
		public static final StreamCodec<FriendlyByteBuf, ShowData> CODEC = CustomPacketPayload.codec(ShowData::write, ShowData::new);

		private ShowData(FriendlyByteBuf buf) {
			this(buf.readUtf(), buf.readByteArray(MAX_SHOW_BYTES));
		}

		private void write(FriendlyByteBuf buf) {
			buf.writeUtf(this.hash);
			buf.writeByteArray(this.bytes);
		}

		@Override
		public Type<ShowData> type() {
			return TYPE;
		}
	}

	/**
	 * Where a show is, which way it faces, and how far into it the server is.
	 * Sent when a show starts, seeks, pauses or resumes, and every few seconds to keep clients in step.
	 */
	public record ShowState(int id, String hash, double x, double y, double z, float facingX, float facingZ, float scale,
							float seconds, boolean paused, String music) implements CustomPacketPayload {
		public static final Type<ShowState> TYPE = new Type<>(DroneShowMod.id("show_state"));
		public static final StreamCodec<FriendlyByteBuf, ShowState> CODEC = CustomPacketPayload.codec(ShowState::write, ShowState::new);

		private ShowState(FriendlyByteBuf buf) {
			this(buf.readVarInt(), buf.readUtf(), buf.readDouble(), buf.readDouble(), buf.readDouble(),
				buf.readFloat(), buf.readFloat(), buf.readFloat(), buf.readFloat(), buf.readBoolean(), buf.readUtf());
		}

		private void write(FriendlyByteBuf buf) {
			buf.writeVarInt(this.id);
			buf.writeUtf(this.hash);
			buf.writeDouble(this.x);
			buf.writeDouble(this.y);
			buf.writeDouble(this.z);
			buf.writeFloat(this.facingX);
			buf.writeFloat(this.facingZ);
			buf.writeFloat(this.scale);
			buf.writeFloat(this.seconds);
			buf.writeBoolean(this.paused);
			buf.writeUtf(this.music);
		}

		@Override
		public Type<ShowState> type() {
			return TYPE;
		}
	}

	/** Removes show {@code id} from the client; {@link #ALL} removes every show. */
	public record ShowStop(int id) implements CustomPacketPayload {
		public static final int ALL = -1;
		public static final Type<ShowStop> TYPE = new Type<>(DroneShowMod.id("show_stop"));
		public static final StreamCodec<FriendlyByteBuf, ShowStop> CODEC = CustomPacketPayload.codec(ShowStop::write, ShowStop::new);

		private ShowStop(FriendlyByteBuf buf) {
			this(buf.readVarInt());
		}

		private void write(FriendlyByteBuf buf) {
			buf.writeVarInt(this.id);
		}

		@Override
		public Type<ShowStop> type() {
			return TYPE;
		}
	}

	/** The player set their buzzing volume (0 to 100), which their game keeps; {@link #TOGGLE} turns it off or back on. */
	public record Buzz(int volume) implements CustomPacketPayload {
		public static final int TOGGLE = -1;
		public static final Type<Buzz> TYPE = new Type<>(DroneShowMod.id("buzz"));
		public static final StreamCodec<FriendlyByteBuf, Buzz> CODEC = CustomPacketPayload.codec(Buzz::write, Buzz::new);

		private Buzz(FriendlyByteBuf buf) {
			this(buf.readVarInt());
		}

		private void write(FriendlyByteBuf buf) {
			buf.writeVarInt(this.volume);
		}

		@Override
		public Type<Buzz> type() {
			return TYPE;
		}
	}
}
