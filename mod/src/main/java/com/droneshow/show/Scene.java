package com.droneshow.show;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.jspecify.annotations.Nullable;

/**
 * An animated 3D scene, as the readers of 3D programs' files give it: picks the drones out of its objects and samples
 * their flight. A drone is an object that moves: the largest group of meshes with the same shape, or else of lights, or
 * else of empties. Unless the show's options name them.
 */
final class Scene {
	private static final double RATE = 20;
	/** How far an object has to get from where it starts to count as moving, in blocks. */
	private static final double MOVING = 0.5;

	enum Kind {
		MESH, LIGHT, EMPTY
	}

	/**
	 * An object. {@code shape} is the same for objects with the same shape (a vertex count). {@code track} makes a new
	 * track, in meters with Y up and the audience on +Z, whose times start at 0 when the animation starts. Each track
	 * is read at increasing times, and may remember where it got to. {@code problem} is why the file doesn't say where
	 * the object is, if it doesn't: "is moved by physics".
	 */
	record Node(String name, Kind kind, int shape, Supplier<Track> track, @Nullable String problem) {
		Node(String name, Kind kind, int shape, Supplier<Track> track) {
			this(name, kind, shape, track, null);
		}
	}

	private Scene() {
	}

	static DroneShow show(String id, String name, List<Node> nodes, double end, ShowOptions options) throws IOException {
		return sample(id, name, pick(nodes, end, options).stream().map(d -> d.track().get()).toList(), end, options);
	}

	static DroneShow sample(String id, String name, List<Track> tracks, double end, ShowOptions options) throws IOException {
		return TrackSampler.sample(id, name, tracks, TrackSampler.uniform(tracks.size(), end, RATE), options.scale());
	}

	/** The drones among the objects, by name. */
	static List<Node> pick(List<Node> nodes, double end, ShowOptions options) throws IOException {
		List<Node> drones = new ArrayList<>(find(nodes, end, options));
		drones.sort(Comparator.comparing(Node::name, ShowImporter::naturalOrder));
		for (Node drone : drones) {
			if (drone.problem() != null) {
				throw new IOException(BlendImporter.onlyBlender("\"" + drone.name() + "\" " + drone.problem()));
			}
		}
		return drones;
	}

	private static List<Node> find(List<Node> nodes, double end, ShowOptions options) throws IOException {
		String include = options.include();
		if (!include.isEmpty()) {
			Pattern pattern;
			try {
				pattern = Pattern.compile(include);
			} catch (PatternSyntaxException e) {
				throw new IOException("the option \"include\" isn't a valid pattern: " + e.getDescription(), e);
			}
			List<Node> named = nodes.stream().filter(n -> pattern.matcher(n.name()).find()).toList();
			if (named.isEmpty()) {
				throw new IOException("no object's name matches \"" + include + "\" (its \"include\" option)");
			}
			return named;
		}
		for (Kind kind : Kind.values()) {
			Map<Integer, List<Node>> groups = new HashMap<>();
			for (Node node : nodes) {
				if (node.kind() == kind && (node.problem() != null || moves(node.track().get(), end, MOVING / Math.max(1, options.scale())))) {
					groups.computeIfAbsent(kind == Kind.MESH ? node.shape() : 0, k -> new ArrayList<>()).add(node);
				}
			}
			if (!groups.isEmpty()) {
				return groups.values().stream().max(Comparator.comparingInt((List<Node> g) -> g.size())
					.thenComparing(g -> g.getFirst().shape(), Comparator.reverseOrder())).get();
			}
		}
		throw new IOException("nothing in it moves, so there are no drones (the \"include\" option picks them by name)");
	}

	private static boolean moves(Track track, double end, double far) {
		double[] start = new double[3], p = new double[3];
		track.position(0, start);
		for (int k = 1; k <= 16; k++) {
			track.position(end * k / 16, p);
			double dx = p[0] - start[0], dy = p[1] - start[1], dz = p[2] - start[2];
			if (dx * dx + dy * dy + dz * dz > far * far) {
				return true;
			}
		}
		return false;
	}
}
