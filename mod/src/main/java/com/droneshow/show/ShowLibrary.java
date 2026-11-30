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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/** The folder of show files (<game dir>/droneshows) and a cache of the shows loaded from it. */
public class ShowLibrary {
	/** Show file extensions, in the order they're looked up when two files share a name. */
	public static final List<String> EXTENSIONS = ShowImporter.PLAYABLE;
	/** Largest show file read, before it's compressed for players. */
	private static final long MAX_FILE_BYTES = 512L << 20;
	private final Path folder;
	private final Map<String, LoadedShow> cache = new ConcurrentHashMap<>();
	/** Counts cache clearings, so a show that was still loading then isn't kept. */
	private final AtomicInteger generation = new AtomicInteger();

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
					Put drone shows in this folder, then in game run:
					  /droneshow list
					  /droneshow play <name>
					It plays:
					  .skyc     Skybrush
					  .vviz     Verge Aero, and other software that exports VVIZ
					  .csv      all drones in one file, or a .zip or folder of one file per drone (Skybrush, PX4/MAVSDK,
					            clever-show, your own)
					  .txt      a .zip or folder of one file per drone (Vimdrones raw data)
					  .blend    Blender
					  .fbx, .glb, .gltf   exported from Cinema 4D, 3ds Max, Maya, Houdini, Unreal...
					  .dshow    this mod's own format
					Alembic and USD files, and Blender files with physics, rigs or drivers, need Blender installed and:
					  /droneshow convert <file>
					A file <name>.options.json next to a show can set its name, music, size, direction and more.
					The README of the Drone Show mod's repository has the details.
					""");
			}
		} catch (IOException e) {
			DroneShowMod.LOGGER.warn("Could not create show folder {}", this.folder, e);
		}
	}

	/** Show ids (file names without the extension), sorted. */
	public List<String> list() {
		try (Stream<Path> files = Files.list(this.folder)) {
			return files.map(ShowLibrary::idOf)
				.filter(id -> id != null)
				.distinct()
				.sorted()
				.toList();
		} catch (IOException e) {
			return List.of();
		}
	}

	/** The show if it's already loaded, else null. */
	public @Nullable LoadedShow loaded(String id) {
		return this.cache.get(id);
	}

	/** The loaded show with these bytes, else null: in single player, the player's game needn't read it again. */
	public @Nullable LoadedShow withHash(String hash) {
		return this.cache.values().stream().filter(s -> s.hash().equals(hash)).findFirst().orElse(null);
	}

	/** Loads a show, which can take several seconds for a big one: any thread may. */
	public LoadedShow get(String id) throws IOException {
		LoadedShow loaded = this.cache.get(id);
		if (loaded == null) {
			int before = this.generation.get();
			Path file = this.find(id);
			long start = System.nanoTime();
			Path optionsFile = this.folder.resolve(id + ShowOptions.SUFFIX);
			ShowOptions options = Files.isRegularFile(optionsFile) ? ShowOptions.parse(Files.readAllBytes(optionsFile)) : ShowOptions.NONE;
			DroneShow show = ShowImporter.load(id, this.files(id, file), options);
			ShowCodec.check(show);
			byte[] bytes = ShowCodec.write(show);
			if (bytes.length > ShowPayloads.MAX_SHOW_BYTES) {
				throw new IOException("it's larger than " + ShowPayloads.MAX_SHOW_BYTES / (1024 * 1024) + " MB, even compressed");
			}
			loaded = new LoadedShow(show, bytes, hash(bytes));
			DroneShowMod.LOGGER.info("Loaded show '{}': {} drones, {}s, in {} ms",
				show.name(), show.droneCount(), Math.round(show.durationSeconds()), (System.nanoTime() - start) / 1_000_000);
			if (this.generation.get() == before) {
				this.cache.put(id, loaded);
			}
		}
		return loaded;
	}

	/** The files a show consists of, by their paths. */
	private Map<String, byte[]> files(String id, Path file) throws IOException {
		if (Files.isDirectory(file)) {
			return readFolder(file);
		}
		String name = file.getFileName().toString();
		String extension = ShowImporter.extension(name);
		checkSize(Files.size(file));
		if (extension.equals("zip") || extension.equals("skyc")) {
			return ShowImporter.unzip(file);
		}
		Map<String, byte[]> files = new HashMap<>(Map.of(name, read(file)));
		if (extension.equals("gltf")) {
			// Its data may be in a file next to it.
			Path data = this.folder.resolve(id + ".bin");
			if (Files.isRegularFile(data)) {
				files.put(id + ".bin", read(data));
			}
		}
		return files;
	}

	private static byte[] read(Path file) throws IOException {
		checkSize(Files.size(file));
		return Files.readAllBytes(file);
	}

	/** A folder's files that can be part of a show. */
	private static List<Path> inside(Path folder) throws IOException {
		try (Stream<Path> paths = Files.walk(folder, 3)) {
			return paths.filter(Files::isRegularFile).filter(p -> ShowImporter.isRelevant(nameIn(folder, p))).toList();
		}
	}

	private static String nameIn(Path folder, Path file) {
		return folder.relativize(file).toString().replace('\\', '/');
	}

	private static Map<String, byte[]> readFolder(Path folder) throws IOException {
		Map<String, byte[]> files = new HashMap<>();
		long total = 0;
		for (Path p : inside(folder)) {
			total += Files.size(p);
			checkSize(total);
			files.put(nameIn(folder, p), Files.readAllBytes(p));
		}
		return files;
	}

	private static void checkSize(long bytes) throws IOException {
		if (bytes > MAX_FILE_BYTES) {
			throw new IOException("it's larger than " + MAX_FILE_BYTES / (1024 * 1024) + " MB");
		}
	}

	/** Files that look like shows but can't be played, each with the reason. */
	public List<String> unsupported() {
		List<String> shows = this.list(); // a converted file is one
		try (Stream<Path> files = Files.list(this.folder)) {
			return files.map(p -> p.getFileName().toString())
				.filter(name -> ShowImporter.unsupported(name) != null && !shows.contains(name.substring(0, name.lastIndexOf('.'))))
				.sorted()
				.map(name -> name + ": " + ShowImporter.unsupported(name))
				.toList();
		} catch (IOException e) {
			return List.of();
		}
	}

	/** A show's id: its file's name without the extension or its folder's name, or null for anything that isn't a show. */
	private static String idOf(Path file) {
		String fileName = file.getFileName().toString();
		if (Files.isDirectory(file)) {
			return ShowImporter.isJunk(fileName) ? null : fileName;
		}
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
		Path inside = this.folder.resolve(id).normalize();
		if (!inside.equals(this.folder.normalize()) && inside.startsWith(this.folder) && Files.isDirectory(inside)) {
			return inside;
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

	public void clearCache() {
		this.generation.incrementAndGet();
		this.cache.clear();
	}
}
