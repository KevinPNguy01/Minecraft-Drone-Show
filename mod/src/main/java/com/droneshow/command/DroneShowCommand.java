package com.droneshow.command;

import com.droneshow.DroneShowMod;
import com.droneshow.show.DroneShow;
import com.droneshow.show.LoadedShow;
import com.droneshow.show.ShowPlayer;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import java.io.IOException;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/**
 * /droneshow list | play <show> [distance] [scale] | seek <seconds> | skip <seconds> | restart | stop | pause | resume
 * | controls | reload
 */
public final class DroneShowCommand {
	private DroneShowCommand() {
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("droneshow")
			// Anyone can run shows in their own single-player world; servers need operator permission.
			// (Minecraft also tests this against a placeholder source with no server, hence the null check.)
			.requires(source -> (source.getServer() != null && source.getServer().isSingleplayer())
				|| Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(source))
			.then(Commands.literal("list").executes(DroneShowCommand::list))
			.then(Commands.literal("play")
				.then(Commands.argument("show", StringArgumentType.string())
					.suggests((ctx, builder) -> SharedSuggestionProvider.suggest(
						DroneShowMod.LIBRARY.list().stream().map(DroneShowCommand::quoteIfNeeded), builder))
					.executes(ctx -> play(ctx, -1, 1))
					.then(Commands.argument("distance", DoubleArgumentType.doubleArg(0, 1000))
						.executes(ctx -> play(ctx, DoubleArgumentType.getDouble(ctx, "distance"), 1))
						.then(Commands.argument("scale", DoubleArgumentType.doubleArg(0.05, 20))
							.executes(ctx -> play(ctx, DoubleArgumentType.getDouble(ctx, "distance"), DoubleArgumentType.getDouble(ctx, "scale")))))))
			.then(Commands.literal("stop").executes(ctx -> {
				int n = ShowPlayer.stopAll();
				ctx.getSource().sendSuccess(() -> Component.literal(n == 0 ? "No show is playing." : "Stopped " + n + " show(s)."), false);
				return n;
			}))
			.then(Commands.literal("seek")
				.then(Commands.argument("seconds", DoubleArgumentType.doubleArg(0))
					.executes(ctx -> {
						double seconds = DoubleArgumentType.getDouble(ctx, "seconds");
						var shows = ShowPlayer.active();
						shows.forEach(s -> s.seek(seconds));
						ctx.getSource().sendSuccess(() -> Component.literal(shows.isEmpty() ? "No show is playing." : String.format("Jumped to %.0fs.", seconds)), false);
						return shows.size();
					})))
			.then(Commands.literal("skip")
				.then(Commands.argument("seconds", DoubleArgumentType.doubleArg())
					.executes(ctx -> {
						double by = DoubleArgumentType.getDouble(ctx, "seconds");
						var shows = ShowPlayer.active();
						shows.forEach(s -> s.seek(Math.max(0, s.seconds()) + by));
						ctx.getSource().sendSuccess(() -> Component.literal(shows.isEmpty() ? "No show is playing."
							: String.format("Skipped %s%.0fs.", by >= 0 ? "+" : "", by)), false);
						return shows.size();
					})))
			.then(Commands.literal("restart").executes(ctx -> {
				var shows = ShowPlayer.active();
				shows.forEach(s -> {
					s.seek(0);
					s.setPaused(false);
				});
				ctx.getSource().sendSuccess(() -> Component.literal(shows.isEmpty() ? "No show is playing." : "Restarted."), false);
				return shows.size();
			}))
			.then(Commands.literal("controls").executes(ctx -> {
				ctx.getSource().sendSuccess(DroneShowCommand::controls, false);
				return 1;
			}))
			.then(Commands.literal("pause").executes(ctx -> setPaused(ctx, true)))
			.then(Commands.literal("resume").executes(ctx -> setPaused(ctx, false)))
			.then(Commands.literal("reload").executes(ctx -> {
				DroneShowMod.LIBRARY.clearCache();
				ctx.getSource().sendSuccess(() -> Component.literal("Show files will be re-read on next play."), false);
				return 1;
			})));
	}

	private static String quoteIfNeeded(String id) {
		return StringArgumentType.escapeIfRequired(id);
	}

	private static int list(CommandContext<CommandSourceStack> ctx) {
		var shows = DroneShowMod.LIBRARY.list();
		CommandSourceStack source = ctx.getSource();
		if (shows.isEmpty()) {
			source.sendSuccess(() -> Component.literal("No shows found. Put .dshow or .skyc files in " + DroneShowMod.LIBRARY.folder()), false);
			return 0;
		}
		source.sendSuccess(() -> Component.literal(shows.size() + " show(s) in " + DroneShowMod.LIBRARY.folder() + ":").withStyle(ChatFormatting.GOLD), false);
		for (String id : shows) {
			source.sendSuccess(() -> Component.literal(" - " + id), false);
		}
		return shows.size();
	}

	private static int play(CommandContext<CommandSourceStack> ctx, double distance, double scale) {
		CommandSourceStack source = ctx.getSource();
		String id = StringArgumentType.getString(ctx, "show");
		LoadedShow loaded;
		try {
			loaded = DroneShowMod.LIBRARY.get(id);
		} catch (IOException e) {
			source.sendFailure(Component.literal("Could not load show '" + id + "': " + e.getMessage()));
			return 0;
		}
		DroneShow show = loaded.show();

		float[] b = show.bounds();
		if (distance < 0 && show.viewDistance() > 0) {
			// The show's own recommendation.
			distance = show.viewDistance() * scale;
		} else if (distance < 0) {
			// Far enough back that the whole show fits on screen from the ground.
			double height = (b[4] - b[1]) * scale;
			double depth = (b[5] - b[2]) * scale;
			distance = Math.max(30, height * 1.3) + depth / 2;
		}

		Vec2 rot = source.getRotation();
		float yaw = rot.y * Mth.DEG_TO_RAD;
		Vec3 facing = new Vec3(-Mth.sin(yaw), 0, Mth.cos(yaw));
		Vec3 eye = source.getPosition();
		ServerLevel level = source.getLevel();
		double x = eye.x + facing.x * distance;
		double z = eye.z + facing.z * distance;
		int ground = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, Mth.floor(x), Mth.floor(z));
		double y = ground > level.getMinY() ? ground : eye.y;

		ShowPlayer.start(loaded, level, new Vec3(x, y, z), facing, scale);
		double dist = distance;
		source.sendSuccess(() -> Component.literal("Playing ").append(Component.literal(show.name()).withStyle(ChatFormatting.AQUA))
			.append(String.format(" - %d drones, %d:%02d, %.0f blocks ahead", show.droneCount(),
				(int) show.durationSeconds() / 60, (int) show.durationSeconds() % 60, dist)), true);
		if (!show.credit().isEmpty()) {
			source.sendSuccess(() -> Component.literal("Show by " + show.credit()).withStyle(ChatFormatting.GRAY), false);
		}
		source.sendSuccess(DroneShowCommand::controls, false);
		return show.droneCount();
	}

	/** A line of clickable playback buttons (or /droneshow controls to get it again). */
	private static Component controls() {
		MutableComponent line = Component.literal("Controls: ").withStyle(ChatFormatting.GRAY);
		String[][] buttons = {
			{"⏮ Restart", "restart", "Play from the beginning"},
			{"« 10s", "skip -10", "Back 10 seconds"},
			{"❚❚ Pause", "pause", "Pause"},
			{"▶ Play", "resume", "Carry on"},
			{"10s »", "skip 10", "Forward 10 seconds"},
			{"■ Stop", "stop", "Stop the show"},
		};
		for (String[] b : buttons) {
			line.append(Component.literal("[" + b[0] + "]").withStyle(style -> style
				.withColor(ChatFormatting.AQUA)
				.withClickEvent(new ClickEvent.RunCommand("/droneshow " + b[1]))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal(b[2] + " (/droneshow " + b[1] + ")")))));
			line.append(" ");
		}
		return line;
	}

	private static int setPaused(CommandContext<CommandSourceStack> ctx, boolean paused) {
		var shows = ShowPlayer.active();
		shows.forEach(s -> s.setPaused(paused));
		ctx.getSource().sendSuccess(() -> Component.literal(shows.isEmpty() ? "No show is playing." : (paused ? "Paused." : "Resumed.")), false);
		return shows.size();
	}
}
