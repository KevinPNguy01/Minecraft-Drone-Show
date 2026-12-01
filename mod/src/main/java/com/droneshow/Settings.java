package com.droneshow;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;
import org.jspecify.annotations.Nullable;

/** Small files in the config folder that remember settings. */
public final class Settings {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	private Settings() {
	}

	/** What's saved in {@code config/name}, or null if there is nothing that can be read. */
	public static <T> @Nullable T load(String name, Class<T> type) {
		Path file = file(name);
		try {
			return Files.isRegularFile(file) ? GSON.fromJson(Files.readString(file), type) : null;
		} catch (IOException | JsonParseException e) {
			DroneShowMod.LOGGER.warn("Could not read {}", file, e);
			return null;
		}
	}

	public static void save(String name, Object value) {
		Path file = file(name);
		try {
			Files.createDirectories(file.getParent());
			Files.writeString(file, GSON.toJson(value));
		} catch (IOException e) {
			DroneShowMod.LOGGER.warn("Could not save {}", file, e);
		}
	}

	private static Path file(String name) {
		return FabricLoader.getInstance().getConfigDir().resolve(name);
	}
}
