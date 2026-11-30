package com.droneshow.show;

import com.droneshow.DroneShowMod;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Converts shows that only Blender can work out (physics, rigs, drivers...) or read (Alembic, USD) with the Blender
 * installed on this computer, in the background. Scripts inside the file stay off.
 */
public final class BlenderConverter {
	/** What Blender is asked to convert: file name endings. */
	private static final List<String> EXTENSIONS = List.of(".blend", ".fbx", ".glb", ".gltf", ".abc", ".usd", ".usda", ".usdc", ".usdz");
	private static final String SCRIPT = "/droneshow/blend_to_dshow.py";
	private static final long MINUTES = 60;
	/** The Blender that's running, if one is. */
	@Nullable
	private static volatile Process running;
	private static volatile boolean stopping;

	private BlenderConverter() {
	}

	/** Stops Blender, if it's converting something. */
	public static void stop() {
		stopping = true;
		Process process = running;
		if (process != null) {
			process.destroyForcibly();
		}
	}

	/** Files in {@code folder} that could be converted, by name. */
	public static List<String> candidates(Path folder) {
		try (Stream<Path> files = Files.list(folder)) {
			return files.filter(Files::isRegularFile).map(p -> p.getFileName().toString())
				.filter(BlenderConverter::convertible).sorted().toList();
		} catch (IOException e) {
			return List.of();
		}
	}

	private static boolean convertible(String fileName) {
		return EXTENSIONS.contains("." + ShowImporter.extension(fileName));
	}

	/** Converts {@code folder/fileName} into a .dshow file next to it and returns the show's id. Takes minutes. */
	public static synchronized String convert(Path folder, String fileName) throws IOException {
		if (!candidates(folder).contains(fileName)) {
			throw new IOException("there is no file " + fileName + " in " + folder + " that Blender could convert");
		}
		String id = fileName.substring(0, fileName.lastIndexOf('.'));
		Path out = folder.resolve(id + ".dshow");
		if (Files.exists(out)) {
			throw new IOException(id + ".dshow already exists; delete it first to convert the file again");
		}
		stopping = false;
		Path options = folder.resolve(id + ShowOptions.SUFFIX);
		ShowOptions settings = Files.isRegularFile(options) ? ShowOptions.parse(Files.readAllBytes(options)) : ShowOptions.NONE;
		Path blender = find();
		Path work = Files.createTempDirectory("droneshow");
		try {
			Path script = work.resolve("blend_to_dshow.py"), made = work.resolve("show.dshow");
			try (InputStream in = BlenderConverter.class.getResourceAsStream(SCRIPT)) {
				if (in == null) {
					throw new IOException("the converter is missing from the mod");
				}
				Files.copy(in, script);
			}
			// Not on the command line, where Java and Blender would have to agree on quoting. The options' size, direction
			// and so on apply when the show is played.
			JsonObject parameters = new JsonObject();
			parameters.addProperty("name", id);
			if (!settings.include().isEmpty()) {
				parameters.addProperty("include", settings.include());
			}
			if (!settings.color().isEmpty()) {
				parameters.addProperty("color", settings.color());
			}
			Files.writeString(work.resolve("parameters.json"), parameters.toString());
			run(command(blender, folder.resolve(fileName).toAbsolutePath(), script, made), work, made);
			// Into the folder first, under a name that isn't a show: moving there from another disk takes a while.
			Path beside = Files.createTempFile(folder, id, ".part");
			try {
				Files.move(made, beside, StandardCopyOption.REPLACE_EXISTING);
				Files.move(beside, out); // fails if there is such a file by now
			} finally {
				Files.deleteIfExists(beside);
			}
			return id;
		} finally {
			running = null;
			try (Stream<Path> files = Files.list(work)) {
				for (Path file : files.toList()) {
					Files.deleteIfExists(file);
				}
				Files.deleteIfExists(work);
			} catch (IOException e) {
				DroneShowMod.LOGGER.warn("Could not clean up {}", work, e);
			}
		}
	}

	private static List<String> command(Path blender, Path file, Path script, Path out) {
		boolean blend = ShowImporter.extension(file.toString().replace('\\', '/')).equals("blend");
		List<String> command = new ArrayList<>(List.of(blender.toString(), "-b", "--factory-startup", "--disable-autoexec"));
		if (blend) {
			command.add(file.toString());
		}
		command.addAll(List.of("--python-exit-code", "1", "--python", script.toString(), "--"));
		if (!blend) {
			command.add(file.toString());
		}
		command.add(out.toString());
		return command;
	}

	private static void run(List<String> command, Path work, Path made) throws IOException {
		DroneShowMod.LOGGER.info("Converting with {}", command.getFirst());
		Path log = work.resolve("log.txt");
		Process process = new ProcessBuilder(command).directory(work.toFile()).redirectErrorStream(true)
			.redirectOutput(log.toFile()).redirectInput(ProcessBuilder.Redirect.PIPE).start();
		running = process;
		if (stopping) {
			process.destroyForcibly();
		}
		try {
			process.getOutputStream().close();
			if (!process.waitFor(MINUTES, TimeUnit.MINUTES)) {
				throw new IOException("Blender took longer than " + MINUTES + " minutes");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("it was interrupted", e);
		} finally {
			// Not onExit(): its thread's stack is too small inside Minecraft.
			if (process.isAlive()) {
				process.destroyForcibly();
				try {
					process.waitFor(10, TimeUnit.SECONDS); // it still has files open
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		}
		if (stopping) {
			throw new IOException("it was stopped");
		}
		if (process.exitValue() != 0 || !Files.isRegularFile(made)) {
			throw new IOException(why(work, log));
		}
	}

	/** What the script says went wrong, or else Blender's last error. */
	private static String why(Path work, Path log) throws IOException {
		String output = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
		DroneShowMod.LOGGER.info("Blender said:\n{}", output.length() > 4000 ? output.substring(output.length() - 4000) : output);
		Path error = work.resolve("error.txt");
		String why = Files.isRegularFile(error) ? Files.readString(error).strip() : "";
		if (why.isEmpty()) {
			why = output.lines().map(String::strip).filter(l -> l.matches("(Error|\\w*Error|\\w*Exception): .+") && !l.contains("script failed"))
				.reduce((a, b) -> b).orElse("Blender couldn't read it (its output is in the game's log)");
		}
		return why;
	}

	/** Blender's program file: the newest installed, or what the DRONESHOW_BLENDER environment variable says. */
	private static Path find() throws IOException {
		String set = System.getenv("DRONESHOW_BLENDER");
		if (set != null && Files.isRegularFile(Path.of(set))) {
			return Path.of(set);
		}
		boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
		String path = System.getenv("PATH");
		for (String folder : path == null ? new String[0] : path.split(java.io.File.pathSeparator)) {
			// Only absolute folders: never a program from wherever the game happens to run.
			if (!folder.isBlank() && java.io.File.separatorChar == (windows ? '\\' : '/') && new java.io.File(folder).isAbsolute()) {
				Path program = new java.io.File(folder, windows ? "blender.exe" : "blender").toPath();
				if (Files.isRegularFile(program)) {
					return program;
				}
			}
		}
		String programs = System.getenv("ProgramFiles");
		Path installed = Path.of(programs == null ? "C:\\Program Files" : programs, "Blender Foundation");
		if (windows && Files.isDirectory(installed)) {
			try (Stream<Path> versions = Files.list(installed)) {
				Path newest = versions.map(v -> v.resolve("blender.exe")).filter(Files::isRegularFile)
					.max((a, b) -> ShowImporter.naturalOrder(a.toString(), b.toString())).orElse(null);
				if (newest != null) {
					return newest;
				}
			}
		}
		Path mac = Path.of("/Applications/Blender.app/Contents/MacOS/Blender");
		if (!windows && Files.isRegularFile(mac)) {
			return mac;
		}
		throw new IOException("Blender isn't installed here. Get it from blender.org, or set the DRONESHOW_BLENDER environment "
			+ "variable to its program file");
	}
}
