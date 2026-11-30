package com.droneshow.show;

import com.google.gson.stream.MalformedJsonException;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Reads shows made by other software, from a file or from what's in a folder or zip. Only servers do: players' games get
 * the finished show (see {@link ShowCodec}).
 */
final class ShowImporter {
	/** Limits for unpacking, so a broken or malicious file can't fill the memory. */
	private static final long MAX_UNPACKED_BYTES = Math.min(1L << 30, Runtime.getRuntime().maxMemory() / 3);
	private static final int MAX_ENTRIES = 20_000;
	private static final String ALEMBIC_USD = "run /droneshow convert, which needs Blender, or export the show as FBX or glTF";
	private static final String NATIVE_3D = "export the show from this program as FBX or glTF";
	/** Formats the mod can't read, most of them because nobody outside their makers can, and what to use instead. */
	private static final Map<String, String> UNSUPPORTED = Map.ofEntries(
		Map.entry("path", "Drone Show Software's own format isn't public. Export the show as VVIZ"),
		Map.entry("path3", "Drone Show Software's own format isn't public. Export the show as VVIZ"),
		Map.entry("ddsf", "Depence's format isn't public. Export the show as VVIZ or CSV from the software that designed it"),
		Map.entry("dac", "this format isn't public. Export the show as .skyc, VVIZ or CSV"),
		Map.entry("evsky", "EVSKY's format isn't public. Export the show as .skyc, VVIZ or CSV"),
		Map.entry("skyb", "this is one drone's compiled flight. Use the show's .skyc file"),
		Map.entry("abc", ALEMBIC_USD), Map.entry("usd", ALEMBIC_USD), Map.entry("usda", ALEMBIC_USD), Map.entry("usdc", ALEMBIC_USD), Map.entry("usdz", ALEMBIC_USD),
		Map.entry("c4d", NATIVE_3D), Map.entry("max", NATIVE_3D), Map.entry("ma", NATIVE_3D), Map.entry("mb", NATIVE_3D));
	/** Files of 3D programs. */
	private static final Set<String> SCENES = Set.of("blend", "fbx", "glb", "gltf");

	/** What can be a show in a folder or zip, the most telling first. CSVs, text files and scenes come after these. */
	private static final List<String> WHOLE = List.of("dshow", "skyc", "vviz");
	/** Everything else in a folder or zip doesn't matter: videos, music, pictures... */
	private static final Set<String> RELEVANT = Set.of("dshow", "skyc", "vviz", "csv", "txt", "zip", "blend", "fbx", "glb", "gltf", "bin", "json");

	private ShowImporter() {
	}

	static boolean isZip(byte[] bytes) {
		return bytes.length >= 4 && bytes[0] == 'P' && bytes[1] == 'K' && bytes[2] == 3 && bytes[3] == 4;
	}

	/** Why files with this name can't be played, or null if they might be. */
	static String unsupported(String fileName) {
		return UNSUPPORTED.get(extension(fileName));
	}

	static String extension(String fileName) {
		String name = fileName.substring(fileName.lastIndexOf('/') + 1);
		int dot = name.lastIndexOf('.');
		return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
	}

	/** Files a player's computer adds to folders and zips, which aren't part of the show. */
	static boolean isJunk(String path) {
		String name = path.substring(path.lastIndexOf('/') + 1);
		return name.isEmpty() || path.startsWith(".") || path.contains("/.") || path.startsWith("__MACOSX/") || name.equalsIgnoreCase("Thumbs.db")
			|| name.equalsIgnoreCase("desktop.ini") || name.toLowerCase(Locale.ROOT).startsWith("readme");
	}

	static boolean isScene(String fileName) {
		return SCENES.contains(extension(fileName));
	}

	/** Whether a file in a folder or zip could be part of a show, or explain why there is none. */
	static boolean isRelevant(String path) {
		return !isJunk(path) && (RELEVANT.contains(extension(path)) || unsupported(path) != null);
	}

	/** Reads a show from the files it consists of, by their paths: all of a folder's or zip's, or just one. */
	static DroneShow load(String id, Map<String, byte[]> files, ShowOptions options) throws IOException {
		try {
			return options.apply(load(id, new TreeMap<>(files), options, 0));
		} catch (RuntimeException | MalformedJsonException | EOFException e) {
			throw damaged(e);
		}
	}

	/** A malformed file trips over something unexpected: a missing field, a text where a number should be... */
	private static IOException damaged(Exception e) {
		return new IOException("the file is damaged or isn't what its name says (" + (e.getMessage() == null ? "it ends too early" : e.getMessage()).lines().findFirst().orElse("") + ")", e);
	}

	private static DroneShow load(String id, Map<String, byte[]> files, ShowOptions options, int depth) throws IOException {
		if (files.containsKey("show.json")) {
			return SkycImporter.load(id, files, options);
		}
		files.keySet().removeIf(path -> !isRelevant(path));
		for (String extension : WHOLE) {
			List<String> found = withExtension(files, extension);
			if (!found.isEmpty()) {
				byte[] bytes = files.get(only(found));
				return switch (extension) {
					case "dshow" -> DroneShow.loadDshow(id, bytes);
					case "vviz" -> VvizImporter.load(id, bytes, options);
					default -> load(id, unzip(bytes, MAX_UNPACKED_BYTES), options, depth + 1);
				};
			}
		}
		for (String extension : List.of("csv", "scene", "txt", "zip")) {
			List<String> found = withExtension(files, extension);
			if (found.isEmpty()) {
				continue;
			}
			switch (extension) {
				case "scene" -> {
					return loadScene(id, files, only(found), options);
				}
				case "zip" -> {
					byte[] bytes = files.get(only(found));
					if (depth > 1 || !isZip(bytes)) {
						throw new IOException(found.getFirst() + " isn't a show");
					}
					return load(id, unzip(bytes, MAX_UNPACKED_BYTES), options, depth + 1);
				}
				default -> {
					Map<String, byte[]> tables = new TreeMap<>(ShowImporter::naturalOrder);
					found.forEach(path -> tables.put(path, files.remove(path)));
					return CsvImporter.load(id, tables, options);
				}
			}
		}
		for (String name : files.keySet()) {
			if (unsupported(name) != null) {
				throw new IOException(unsupported(name));
			}
		}
		throw new IOException("it has no show in it (a .skyc, .vviz, .dshow, .blend, .fbx or .glb file, or CSV files)");
	}

	private static List<String> withExtension(Map<String, byte[]> files, String extension) {
		return files.keySet().stream().filter(path -> extension.equals("scene") ? isScene(path) : extension(path).equals(extension)).toList();
	}

	private static String only(List<String> found) throws IOException {
		if (found.size() > 1) {
			throw new IOException("it has several shows in it: " + String.join(", ", found.subList(0, Math.min(5, found.size()))));
		}
		return found.getFirst();
	}

	private static DroneShow loadScene(String id, Map<String, byte[]> files, String main, ShowOptions options) throws IOException {
		return switch (extension(main)) {
			case "blend" -> BlendImporter.load(id, files.get(main), options);
			case "fbx" -> FbxImporter.load(id, files.get(main), options);
			default -> GltfImporter.load(id, files, main, options);
		};
	}

	/** The relevant files of a zip on disk. */
	static Map<String, byte[]> unzip(Path file) throws IOException {
		Map<String, byte[]> entries = new TreeMap<>();
		long limit = MAX_UNPACKED_BYTES;
		try (ZipFile zip = new ZipFile(file.toFile())) {
			for (ZipEntry entry : zip.stream().toList()) {
				String name = entry.getName().replace('\\', '/');
				if (entry.isDirectory() || !isRelevant(name)) {
					continue;
				}
				try (InputStream in = zip.getInputStream(entry)) {
					byte[] data = in.readNBytes((int) Math.min(limit + 1, Integer.MAX_VALUE - 16));
					limit -= data.length;
					if (limit < 0 || entries.size() >= MAX_ENTRIES) {
						throw new IOException("it unpacks to too much data");
					}
					entries.put(name, data);
				}
			}
		} catch (ZipException e) {
			throw new IOException("the zip file is damaged: " + e.getMessage(), e);
		}
		return entries;
	}

	static Map<String, byte[]> unzip(byte[] bytes, long limit) throws IOException {
		Map<String, byte[]> entries = new TreeMap<>();
		try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
			ZipEntry entry;
			while ((entry = zip.getNextEntry()) != null) {
				if (entry.isDirectory()) {
					continue;
				}
				byte[] data = zip.readNBytes((int) Math.min(limit + 1, Integer.MAX_VALUE - 16));
				limit -= data.length;
				if (limit < 0 || entries.size() >= MAX_ENTRIES) {
					throw new IOException("it unpacks to too much data");
				}
				entries.put(entry.getName().replace('\\', '/'), data);
			}
		} catch (ZipException e) {
			throw new IOException("the zip file is damaged: " + e.getMessage(), e);
		}
		return entries;
	}

	/** Orders names the way people count: "Drone 2" before "Drone 10". */
	static int naturalOrder(String a, String b) {
		int i = 0, j = 0;
		while (i < a.length() && j < b.length()) {
			if (isDigit(a.charAt(i)) && isDigit(b.charAt(j))) {
				int si = i, sj = j;
				while (i < a.length() && isDigit(a.charAt(i))) {
					i++;
				}
				while (j < b.length() && isDigit(b.charAt(j))) {
					j++;
				}
				String x = a.substring(si, i).replaceFirst("^0+(?=.)", ""), y = b.substring(sj, j).replaceFirst("^0+(?=.)", "");
				int c = x.length() != y.length() ? Integer.compare(x.length(), y.length()) : x.compareTo(y);
				if (c != 0) {
					return c;
				}
			} else {
				int c = Character.compare(Character.toLowerCase(a.charAt(i)), Character.toLowerCase(b.charAt(j)));
				if (c != 0) {
					return c;
				}
				i++;
				j++;
			}
		}
		int c = Integer.compare(a.length() - i, b.length() - j);
		return c != 0 ? c : a.compareTo(b);
	}

	private static boolean isDigit(char c) {
		return c >= '0' && c <= '9';
	}

	/** Names of formats the mod can play, for messages. */
	static final List<String> PLAYABLE = List.of(".dshow", ".skyc", ".vviz", ".csv", ".zip", ".blend", ".fbx", ".glb", ".gltf");
}
