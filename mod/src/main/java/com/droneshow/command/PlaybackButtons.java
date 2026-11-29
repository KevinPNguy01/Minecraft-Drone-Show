package com.droneshow.command;

import com.droneshow.DroneShowMod;
import java.util.Optional;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

/**
 * The clickable playback buttons shown in chat. A button sends a click to the server, which runs the matching
 * /droneshow command as the player who clicked: the same permission check as typing it (anyone in single player,
 * operators on a server), but no confirmation prompt.
 */
public final class PlaybackButtons {
	private record Button(String label, String action, String command, String tip) {
	}

	private static final Button[] BUTTONS = {
		new Button("⏮ Restart", "restart", "restart", "Play from the beginning"),
		new Button("« 10s", "back", "skip -10", "Back 10 seconds"),
		new Button("❚❚ Pause", "pause", "pause", "Pause"),
		new Button("▶ Play", "resume", "resume", "Carry on"),
		new Button("10s »", "forward", "skip 10", "Forward 10 seconds"),
		new Button("■ Stop", "stop", "stop", "Stop the show"),
	};

	private PlaybackButtons() {
	}

	/** A line of the buttons. */
	public static Component line() {
		MutableComponent line = Component.literal("Controls: ").withStyle(ChatFormatting.GRAY);
		for (Button b : BUTTONS) {
			line.append(Component.literal("[" + b.label() + "]").withStyle(style -> style
				.withColor(ChatFormatting.AQUA)
				.withClickEvent(new ClickEvent.Custom(DroneShowMod.id("playback/" + b.action()), Optional.empty()))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal(b.tip() + " (/droneshow " + b.command() + ")")))));
			line.append(" ");
		}
		return line;
	}

	/** Handles a click from {@code player}; clicks that aren't ours are ignored. */
	public static void clicked(ServerPlayer player, Identifier id) {
		if (!id.getNamespace().equals(DroneShowMod.MOD_ID) || !id.getPath().startsWith("playback/")) {
			return;
		}
		String action = id.getPath().substring("playback/".length());
		for (Button b : BUTTONS) {
			if (b.action().equals(action)) {
				player.level().getServer().getCommands().performPrefixedCommand(player.createCommandSourceStack(),
					"droneshow " + b.command());
				return;
			}
		}
	}
}
