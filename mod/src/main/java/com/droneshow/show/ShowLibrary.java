package com.droneshow.show;

import com.droneshow.DroneShowMod;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/** The folder of .dshow files (<game dir>/droneshows) and a cache of the shows loaded from it. */
public class ShowLibrary {
	public static final String EXTENSION = ".dshow";
	private final Path folder;
	private final Map<String, DroneShow> cache = new HashMap<>();

	public ShowLibrary(Path folder) {
		this.folder = folder;
	}

	public Path folder() {
		return this.folder;
	}

	public void ensureFolder() {
		try {
			Files.createDirectories(this.folder);
			Path readme = this.folder.resolve("README.txt");
			if (!Files.exists(readme)) {
				Files.writeString(readme, """
					Put drone show files (.dshow) in this folder, then in game run:
					  /droneshow list
					  /droneshow play <name>
					Make .dshow files from Blender drone shows with converter/blend_to_dshow.py from the Drone Show mod repository.
					""");
			}
		} catch (IOException e) {
			DroneShowMod.LOGGER.warn("Could not create show folder {}", this.folder, e);
		}
	}

	/** Show ids (file names without the extension), sorted. */
	public List<String> list() {
		try (Stream<Path> files = Files.list(this.folder)) {
			return files.map(p -> p.getFileName().toString())
				.filter(n -> n.toLowerCase(Locale.ROOT).endsWith(EXTENSION))
				.map(n -> n.substring(0, n.length() - EXTENSION.length()))
				.sorted()
				.toList();
		} catch (IOException e) {
			return List.of();
		}
	}

	public synchronized DroneShow get(String id) throws IOException {
		DroneShow show = this.cache.get(id);
		if (show == null) {
			Path file = this.folder.resolve(id + EXTENSION).normalize();
			if (!file.startsWith(this.folder) || !Files.isRegularFile(file)) {
				throw new IOException("no show named '" + id + "' in " + this.folder);
			}
			long start = System.nanoTime();
			show = DroneShow.load(id, file);
			DroneShowMod.LOGGER.info("Loaded show '{}': {} drones, {}s, in {} ms",
				show.name(), show.droneCount(), Math.round(show.durationSeconds()), (System.nanoTime() - start) / 1_000_000);
			this.cache.put(id, show);
		}
		return show;
	}

	public synchronized void clearCache() {
		this.cache.clear();
	}
}
