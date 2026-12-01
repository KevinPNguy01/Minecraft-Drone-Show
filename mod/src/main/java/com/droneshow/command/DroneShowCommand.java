package com.droneshow.command;

import com.droneshow.DroneShowMod;
import com.droneshow.network.ShowPayloads;
import com.droneshow.show.BlenderConverter;
import com.droneshow.show.DroneShow;
import com.droneshow.show.LoadedShow;
import com.droneshow.show.ShowPlayer;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/**
 * /droneshow list | play <show> [distance] [scale] | seek <seconds> | skip <seconds> | restart | stop | pause | resume
 * | controls | buzz [volume] | reload | convert <file>
 */
public final class DroneShowCommand {
	/** Shows being read from their files. */
	private static final Set<String> LOADING = ConcurrentHashMap.newKeySet();
	/** In {@link #LOADING} while Blender converts something: not a name a file can have. */
	private static final String CONVERTING = "/convert";

	private DroneShowCommand() {
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("droneshow")
			// How loud the buzzing is, is everyone's own business.
			.then(Commands.literal("buzz")
				.executes(ctx -> buzz(ctx, ShowPayloads.Buzz.TOGGLE))
				.then(Commands.argument("volume", IntegerArgumentType.integer(0, 100))
					.executes(ctx -> buzz(ctx, IntegerArgumentType.getInteger(ctx, "volume")))))
			.then(literal("list").executes(DroneShowCommand::list))
			.then(literal("play")
				.then(Commands.argument("show", StringArgumentType.string())
					.suggests((ctx, builder) -> SharedSuggestionProvider.suggest(
						DroneShowMod.LIBRARY.list().stream().map(DroneShowCommand::quoteIfNeeded), builder))
					.executes(ctx -> play(ctx, -1, 1))
					.then(Commands.argument("distance", DoubleArgumentType.doubleArg(0, 1000))
						.executes(ctx -> play(ctx, DoubleArgumentType.getDouble(ctx, "distance"), 1))
						.then(Commands.argument("scale", DoubleArgumentType.doubleArg(0.05, 20))
							.executes(ctx -> play(ctx, DoubleArgumentType.getDouble(ctx, "distance"), DoubleArgumentType.getDouble(ctx, "scale")))))))
			.then(literal("stop").executes(ctx -> {
				int n = ShowPlayer.stopAll();
				ctx.getSource().sendSuccess(() -> Component.literal(n == 0 ? "No show is playing." : "Stopped " + n + " show(s)."), false);
				return n;
			}))
			.then(literal("seek")
				.then(Commands.argument("seconds", DoubleArgumentType.doubleArg(0))
					.executes(ctx -> {
						double seconds = DoubleArgumentType.getDouble(ctx, "seconds");
						var shows = ShowPlayer.active();
						shows.forEach(s -> s.seek(seconds));
						ctx.getSource().sendSuccess(() -> Component.literal(shows.isEmpty() ? "No show is playing." : String.format("Jumped to %.0fs.", seconds)), false);
						return shows.size();
					})))
			.then(literal("skip")
				.then(Commands.argument("seconds", DoubleArgumentType.doubleArg())
					.executes(ctx -> {
						double by = DoubleArgumentType.getDouble(ctx, "seconds");
						var shows = ShowPlayer.active();
						shows.forEach(s -> s.seek(Math.max(0, s.seconds()) + by));
						ctx.getSource().sendSuccess(() -> Component.literal(shows.isEmpty() ? "No show is playing."
							: String.format("Skipped %s%.0fs.", by >= 0 ? "+" : "", by)), false);
						return shows.size();
					})))
			.then(literal("restart").executes(ctx -> {
				var shows = ShowPlayer.active();
				shows.forEach(s -> {
					s.seek(0);
					s.setPaused(false);
				});
				ctx.getSource().sendSuccess(() -> Component.literal(shows.isEmpty() ? "No show is playing." : "Restarted."), false);
				return shows.size();
			}))
			.then(literal("controls").executes(DroneShowCommand::toggleControls))
			.then(literal("pause").executes(ctx -> setPaused(ctx, true)))
			.then(literal("resume").executes(ctx -> setPaused(ctx, false)))
			.then(Commands.literal("convert")
				// It starts a program on the server's computer, so on servers that's for those who run it.
				.requires(source -> isOwner(source) || Commands.hasPermission(Commands.LEVEL_OWNERS).test(source))
				.then(Commands.argument("file", StringArgumentType.string())
					.suggests((ctx, builder) -> SharedSuggestionProvider.suggest(
						BlenderConverter.candidates(DroneShowMod.LIBRARY.folder()).stream().map(DroneShowCommand::quoteIfNeeded), builder))
					.executes(DroneShowCommand::convert)))
			.then(literal("reload").executes(ctx -> {
				DroneShowMod.LIBRARY.clearCache();
				ctx.getSource().sendSuccess(() -> Component.literal("Show files will be re-read on next play."), false);
				return 1;
			})));
	}

	/** A part of the command for those who are allowed to run shows. */
	private static LiteralArgumentBuilder<CommandSourceStack> literal(String name) {
		return Commands.literal(name).requires(DroneShowCommand::allowed);
	}

	/**
	 * Anyone can run shows in their own single-player world; servers need operator permission. (Minecraft also asks
	 * this for a placeholder source with no server.)
	 */
	static boolean allowed(CommandSourceStack source) {
		return isOwner(source) || Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(source);
	}

	/** Whether this is the player whose single-player world it is, also when it's open to LAN. */
	public static boolean isOwner(CommandSourceStack source) {
		return source.getServer() != null && source.getPlayer() != null
			&& source.getServer().isSingleplayerOwner(source.getPlayer().nameAndId());
	}

	/** Error messages can quote the file, and chat can only take so much. */
	private static Component failure(String text) {
		return Component.literal(text.length() > 500 ? text.substring(0, 500) + "..." : text);
	}

	private static String quoteIfNeeded(String id) {
		return StringArgumentType.escapeIfRequired(id);
	}

	private static int list(CommandContext<CommandSourceStack> ctx) {
		var shows = DroneShowMod.LIBRARY.list();
		CommandSourceStack source = ctx.getSource();
		for (String problem : DroneShowMod.LIBRARY.unsupported()) {
			source.sendSuccess(() -> Component.literal("Can't play " + problem + ".").withStyle(ChatFormatting.YELLOW), false);
		}
		if (shows.isEmpty()) {
			source.sendSuccess(() -> Component.literal("No shows found. Put .skyc, .vviz, .csv, .zip, .blend, .fbx, .glb or .dshow files in " + DroneShowMod.LIBRARY.folder()), false);
			return 0;
		}
		source.sendSuccess(() -> Component.literal(shows.size() + " show(s) in " + DroneShowMod.LIBRARY.folder() + ":").withStyle(ChatFormatting.GOLD), false);
		for (String id : shows) {
			source.sendSuccess(() -> Component.literal(" - " + id), false);
		}
		return shows.size();
	}

	/** Converts a show with the Blender on this computer, which takes a while. */
	private static int convert(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		String file = StringArgumentType.getString(ctx, "file");
		if (!LOADING.add(CONVERTING)) {
			source.sendFailure(Component.literal("A file is already being converted."));
			return 0;
		}
		source.sendSuccess(() -> Component.literal("Converting " + file + " with Blender. This can take a few minutes...").withStyle(ChatFormatting.GRAY), false);
		MinecraftServer server = source.getServer();
		Thread.ofPlatform().daemon().name("Drone show converter").start(() -> {
			Component message;
			boolean done = false;
			try {
				String id = BlenderConverter.convert(DroneShowMod.LIBRARY.folder(), file);
				message = Component.literal("Converted. Play it with /droneshow play " + quoteIfNeeded(id));
				done = true;
			} catch (IOException | RuntimeException e) {
				DroneShowMod.LOGGER.warn("Could not convert {}", file, e);
				message = failure("Could not convert " + file + ": " + (e instanceof IOException ? e.getMessage() : e.toString()));
			} finally {
				LOADING.remove(CONVERTING);
			}
			boolean success = done;
			Component text = message;
			server.execute(() -> {
				DroneShowMod.LIBRARY.clearCache();
				if (success) {
					source.sendSuccess(() -> text, false);
				} else {
					source.sendFailure(text);
				}
			});
		});
		return 1;
	}

	private static int play(CommandContext<CommandSourceStack> ctx, double distance, double scale) {
		CommandSourceStack source = ctx.getSource();
		String id = StringArgumentType.getString(ctx, "show");
		LoadedShow ready = DroneShowMod.LIBRARY.loaded(id);
		if (ready != null) {
			return start(source, ready, distance, scale);
		}
		// Reading a big show takes seconds, so the game goes on meanwhile. Stopping cancels it.
		if (!LOADING.add(id)) {
			source.sendFailure(Component.literal("'" + id + "' is still loading."));
			return 0;
		}
		int stops = ShowPlayer.stops();
		source.sendSuccess(() -> Component.literal("Loading " + id + "...").withStyle(ChatFormatting.GRAY), false);
		MinecraftServer server = source.getServer();
		CompletableFuture.supplyAsync(() -> {
			try {
				return DroneShowMod.LIBRARY.get(id);
			} catch (IOException e) {
				throw new CompletionException(e);
			} finally {
				LOADING.remove(id);
			}
		}).whenCompleteAsync((loaded, error) -> {
			if (error != null) {
				Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
				String why = cause instanceof IOException ? cause.getMessage()
					: cause instanceof OutOfMemoryError ? "the game doesn't have enough memory for it" : cause.toString();
				if (!(cause instanceof IOException)) {
					DroneShowMod.LOGGER.error("Could not load show {}", id, cause);
				}
				source.sendFailure(failure("Could not load show '" + id + "': " + why));
			} else if (server.isRunning() && ShowPlayer.stops() == stops) {
				try {
					start(source, loaded, distance, scale);
				} catch (RuntimeException e) {
					DroneShowMod.LOGGER.error("Could not start show {}", id, e);
					source.sendFailure(failure("Could not start show '" + id + "': " + e));
				}
			}
		}, server);
		return 1;
	}

	private static int start(CommandSourceStack source, LoadedShow loaded, double distance, double scale) {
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
		ServerPlayer player = source.getPlayer();
		if (player != null && Controls.on(player)) {
			source.sendSuccess(PlaybackButtons::line, false);
		}
		return show.droneCount();
	}

	private static int toggleControls(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
		boolean on = Controls.toggle(ctx.getSource().getPlayerOrException());
		ShowPlayer.updateControls();
		ctx.getSource().sendSuccess(() -> Component.literal(on ? "Playback controls are on." : "Playback controls are off.")
			.withStyle(ChatFormatting.GRAY), false);
		if (on && !ShowPlayer.active().isEmpty()) {
			ctx.getSource().sendSuccess(PlaybackButtons::line, false);
		}
		return 1;
	}

	/** Sets the player's buzzing volume. Their game keeps it and says so. */
	private static int buzz(CommandContext<CommandSourceStack> ctx, int volume) throws CommandSyntaxException {
		ServerPlayer player = ctx.getSource().getPlayerOrException();
		if (!ServerPlayNetworking.canSend(player, ShowPayloads.Buzz.TYPE)) {
			ctx.getSource().sendFailure(Component.literal("You need to have the mod installed to hear the drones."));
			return 0;
		}
		ServerPlayNetworking.send(player, new ShowPayloads.Buzz(volume));
		return 1;
	}

	private static int setPaused(CommandContext<CommandSourceStack> ctx, boolean paused) {
		var shows = ShowPlayer.active();
		shows.forEach(s -> s.setPaused(paused));
		ctx.getSource().sendSuccess(() -> Component.literal(shows.isEmpty() ? "No show is playing." : (paused ? "Paused." : "Resumed.")), false);
		return shows.size();
	}
}
