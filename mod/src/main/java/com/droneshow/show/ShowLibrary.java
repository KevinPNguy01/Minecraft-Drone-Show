package com.droneshow.show;

import com.droneshow.DroneShowMod;
import com.droneshow.network.ShowPayloads;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/** The folder of show files (<game dir>/droneshows) and a cache of the shows loaded from it. */
public class ShowLibrary {
	/** Show file extensions, in the order they're looked up when two files share a name. */
	public static final List<String> EXTENSIONS = List.of(".dshow", ".skyc");
	private final Path folder;
	private final Map<String, LoadedShow> cache = new HashMap<>();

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
					Put drone show files (.dshow, or Skybrush .skyc) in this folder, then in game run:
					  /droneshow list
					  /droneshow play <name>
					Skybrush Studio for Blender exports .skyc files. Make .dshow files from other Blender drone shows with
					converter/blend_to_dshow.py from the Drone Show mod repository.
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
				.map(ShowLibrary::idOf)
				.filter(id -> id != null)
				.distinct()
				.sorted()
				.toList();
		} catch (IOException e) {
			return List.of();
		}
	}

	public synchronized LoadedShow get(String id) throws IOException {
		LoadedShow loaded = this.cache.get(id);
		if (loaded == null) {
			Path file = this.find(id);
			long start = System.nanoTime();
			byte[] bytes = Files.readAllBytes(file);
			if (bytes.length > ShowPayloads.MAX_SHOW_BYTES) {
				throw new IOException("show file is larger than " + ShowPayloads.MAX_SHOW_BYTES / (1024 * 1024) + " MB");
			}
			DroneShow show = DroneShow.load(id, bytes);
			loaded = new LoadedShow(show, bytes, hash(bytes));
			DroneShowMod.LOGGER.info("Loaded show '{}': {} drones, {}s, in {} ms",
				show.name(), show.droneCount(), Math.round(show.durationSeconds()), (System.nanoTime() - start) / 1_000_000);
			this.cache.put(id, loaded);
		}
		return loaded;
	}

	/** A show file's id: its name without the extension, or null for files that aren't shows. */
	private static String idOf(String fileName) {
		String lower = fileName.toLowerCase(Locale.ROOT);
		for (String extension : EXTENSIONS) {
			if (lower.endsWith(extension)) {
				return fileName.substring(0, fileName.length() - extension.length());
			}
		}
		return null;
	}

	private Path find(String id) throws IOException {
		for (String extension : EXTENSIONS) {
			Path file = this.folder.resolve(id + extension).normalize();
			if (file.startsWith(this.folder) && Files.isRegularFile(file)) {
				return file;
			}
		}
		throw new IOException("no show named '" + id + "' in " + this.folder);
	}

	private static String hash(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes), 0, 12);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	public synchronized void clearCache() {
		this.cache.clear();
	}
}
