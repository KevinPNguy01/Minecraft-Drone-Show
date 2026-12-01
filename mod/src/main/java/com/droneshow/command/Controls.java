package com.droneshow.command;

import com.droneshow.Settings;
import java.util.Set;
import java.util.TreeSet;
import net.minecraft.server.level.ServerPlayer;
import org.jspecify.annotations.Nullable;

/**
 * Who sees the playback controls: the bar at the top of the screen, and the buttons in chat when a show is played.
 * Nobody does until they turn them on. It's remembered on the server, or in single player for all worlds.
 */
public final class Controls {
	private static final String FILE = "droneshow-controls.json";
	/** Whose world it is in single player, whatever their name is. */
	private static final String OWNER = "singleplayer";
	private static @Nullable Set<String> on;

	private Controls() {
	}

	public static boolean on(ServerPlayer player) {
		// Someone who isn't allowed to use the command anymore couldn't turn them off.
		return DroneShowCommand.allowed(player.createCommandSourceStack()) && set().contains(key(player));
	}

	/** Turns them on or off for {@code player}; returns whether they're on now. */
	static boolean toggle(ServerPlayer player) {
		Set<String> set = set();
		boolean now = !set.remove(key(player));
		if (now) {
			set.add(key(player));
		}
		Settings.save(FILE, set);
		return now;
	}

	private static String key(ServerPlayer player) {
		return player.level().getServer().isSingleplayerOwner(player.nameAndId()) ? OWNER : player.getStringUUID();
	}

	private static Set<String> set() {
		if (on == null) {
			on = new TreeSet<>();
			String[] saved = Settings.load(FILE, String[].class);
			for (String who : saved == null ? new String[0] : saved) {
				if (who != null) {
					on.add(who);
				}
			}
		}
		return on;
	}
}
