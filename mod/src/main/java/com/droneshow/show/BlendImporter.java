package com.droneshow.show;

import com.droneshow.show.BlendFile.Ref;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Reads the drones of a .blend file: objects moved by keyframes, parents and the constraints drone shows use, and lit by
 * their material, object or light color. Whatever else could move a drone (drivers, physics, other constraints...) only
 * Blender itself can work out, so such a show isn't loaded instead of being shown wrong.
 */
final class BlendImporter {
	private static final int EMPTY = 0, MESH = 1, CURVE = 2, LIGHT = 10;
	private static final int HIDE_RENDER = 4;
	private static final int CURVE_MUTED = 1 << 4, CURVE_DISABLED = 1 << 10, GROUP_MUTED = 1 << 4;
	private static final int MODIFIER_DISABLED = 1, MODIFIER_MUTED = 1 << 3, TRACK_MUTED = 1 << 2;
	private static final int CONSTRAINT_DISABLED = 1 << 2, CONSTRAINT_OFF = 1 << 9;
	private static final int LIMIT_LOCATION = 6, COPY_LOCATION = 9, LIMIT_DISTANCE = 14, COPY_TRANSFORMS = 23;
	/** Constraints that only turn or resize: children notice, the object's own place stays. */
	private static final Set<Integer> TURNING = Set.of(0, 2, 3, 5, 7, 8, 10, 13, 15, 21, 24);
	private static final Map<Integer, String> CONSTRAINTS = Map.ofEntries(Map.entry(1, "Child Of"), Map.entry(4, "Follow Path"),
		Map.entry(11, "Python"), Map.entry(12, "Action"), Map.entry(16, "Floor"), Map.entry(18, "Clamp To"),
		Map.entry(19, "Transformation"), Map.entry(20, "Shrinkwrap"), Map.entry(25, "Pivot"), Map.entry(26, "Follow Track"),
		Map.entry(27, "Camera Solver"), Map.entry(28, "Object Solver"), Map.entry(29, "Transform Cache"), Map.entry(30, "Armature"),
		Map.entry(31, "Geometry Attribute"));
	private static final int MAX_DEPTH = 1000;
	private static final String[] SOURCES = {"viewport", "object", "emission", "base", "light"};

	/** The animated values of an object, material, light or node tree. */
	private static final class Animation {
		static final Animation NONE = new Animation();
		final Map<String, BlendCurve[]> curves = new HashMap<>();
		/** What only Blender can work out, by the value it changes; {@code ""} for everything. */
		final Map<String, String> problems = new HashMap<>();

		@Nullable
		BlendCurve curve(String path, int index) {
			BlendCurve[] all = this.curves.get(path);
			return all == null ? null : all[index];
		}

		@Nullable
		String problem(String... paths) {
			String all = this.problems.get("");
			for (int i = 0; all == null && i < paths.length; i++) {
				all = this.problems.get(paths[i]);
			}
			return all;
		}
	}

	/** A value that may be animated. */
	private static final class Value {
		final double[] base;
		final @Nullable BlendCurve[] curves;
		final boolean animated;

		Value(double[] base, Animation animation, String path) {
			this.base = base;
			this.curves = new BlendCurve[base.length];
			boolean any = false;
			for (int i = 0; i < base.length; i++) {
				this.curves[i] = animation.curve(path, i);
				any |= this.curves[i] != null;
			}
			this.animated = any;
		}

		double at(int i, double frame) {
			return this.curves[i] == null ? this.base[i] : this.curves[i].at(frame);
		}
	}

	private record Constraint(int type, Ref data, int flag, @Nullable Thing target, Value influence) {
	}

	/** An object. */
	private final class Thing {
		final Ref ref;
		final String name;
		final int type;
		final Animation animation;
		final int rotationMode;
		final Value location, deltaLocation, rotation, deltaRotation, scale, deltaScale;
		final double[] parentInverse = new double[12];
		final List<Constraint> constraints = new ArrayList<>();
		@Nullable
		Thing parent;
		/** Why only Blender knows where it is, and the same for its rotation and size, which its children need. */
		@Nullable
		String placeProblem, turnProblem;
		boolean still;
		/** Where it was at the frame asked for last: others that depend on it ask for the same. */
		private final double[] known = new double[12];
		private double knownFrame = Double.NaN;

		Thing(Ref ref) {
			this.ref = ref;
			this.name = ref.name();
			this.type = ref.integer("type");
			this.animation = BlendImporter.this.animation(ref);
			this.rotationMode = ref.integer("rotmode");
			this.location = new Value(ref.numbers("loc", 3), this.animation, "location");
			this.deltaLocation = new Value(ref.numbers("dloc", 3), this.animation, "delta_location");
			switch (this.rotationMode) {
				case 0 -> {
					this.rotation = new Value(ref.numbers("quat", 4), this.animation, "rotation_quaternion");
					this.deltaRotation = new Value(ref.numbers("dquat", 4), this.animation, "delta_rotation_quaternion");
				}
				case -1 -> {
					this.rotation = new Value(axisAngle(ref, "rotAxis", "rotAngle"), this.animation, "rotation_axis_angle");
					this.deltaRotation = new Value(axisAngle(ref, "drotAxis", "drotAngle"), this.animation, "");
				}
				default -> {
					this.rotation = new Value(ref.numbers("rot", 3), this.animation, "rotation_euler");
					this.deltaRotation = new Value(ref.numbers("drot", 3), this.animation, "delta_rotation_euler");
				}
			}
			this.scale = new Value(ref.numbers("size", 3), this.animation, "scale");
			double[] dscale = ref.has("dscale") ? ref.numbers("dscale", 3) : new double[] {1, 1, 1};
			this.deltaScale = new Value(dscale, this.animation, "delta_scale");
			this.placeProblem = this.animation.problem("location", "delta_location");
			this.turnProblem = this.animation.problem("rotation_euler", "rotation_quaternion", "rotation_axis_angle", "scale",
				"delta_rotation_euler", "delta_rotation_quaternion", "delta_scale", "rotation_mode");
			if (ref.points("ipo") && !ref.points("adt")) {
				this.placeProblem = "was animated with a Blender older than 2.5";
			}
			Ref body = ref.ref("rigidbody_object");
			if (body != null && body.integer("type") == 0) {
				this.placeProblem = "is moved by physics";
			}
			// Blender keeps matrices by column; here they are three rows of four.
			for (int row = 0; row < 3; row++) {
				for (int column = 0; column < 4; column++) {
					this.parentInverse[row * 4 + column] = ref.number("parentinv", column * 4 + row);
				}
			}
		}

		/** Finds its parent and constraints, and what's still or a problem about them. */
		void link(int depth) throws IOException {
			Ref parentRef = this.ref.ref("parent");
			if (parentRef == null ? this.ref.points("parent") : !parentRef.type().equals("Object")) {
				this.placeProblem = "has a parent in another file";
			} else if (parentRef != null) {
				Ref shape = parentRef.ref("data");
				if ((this.ref.integer("partype") & 15) != 0) {
					this.placeProblem = "is parented to a bone, a vertex or a lattice";
				} else if (parentRef.integer("type") == CURVE && shape != null && (shape.integer("flag") & 8) != 0) {
					this.placeProblem = "follows a curve";
				}
				this.parent = BlendImporter.this.thing(parentRef, depth + 1);
				if (this.placeProblem == null) {
					this.placeProblem = this.parent.placeProblem != null ? this.parent.placeProblem : this.parent.turnProblem;
				}
				if (this.turnProblem == null) {
					this.turnProblem = this.parent.turnProblem;
				}
			}
			this.still = !this.location.animated && !this.deltaLocation.animated && !this.rotation.animated
				&& !this.deltaRotation.animated && !this.scale.animated && !this.deltaScale.animated
				&& (this.parent == null || this.parent.still);
			for (Ref constraint : this.ref.list("constraints")) {
				this.add(constraint, depth);
			}
		}

		private void add(Ref constraint, int depth) throws IOException {
			String path = "constraints[\"" + constraint.text("name").replace("\\", "\\\\").replace("\"", "\\\"") + "\"].";
			int type = constraint.integer("type");
			boolean animated = this.animation.curves.keySet().stream().anyMatch(p -> p.startsWith(path) && !p.equals(path + "influence"))
				|| this.animation.problems.keySet().stream().anyMatch(p -> p.startsWith(path));
			Value influence = new Value(new double[] {constraint.number("enforce")}, this.animation, path + "influence");
			if (!animated && ((constraint.integer("flag") & (CONSTRAINT_DISABLED | CONSTRAINT_OFF)) != 0
				|| !influence.animated && influence.base[0] <= 0)) {
				return;
			}
			this.still = false;
			if (TURNING.contains(type)) {
				if (this.turnProblem == null && type != 0) {
					this.turnProblem = "is turned or resized by a constraint";
				}
				return;
			}
			Ref data = constraint.ref("data");
			boolean known = data != null && (type == LIMIT_LOCATION || type == COPY_LOCATION || type == LIMIT_DISTANCE || type == COPY_TRANSFORMS);
			if (!known) {
				this.blame("is moved by a " + CONSTRAINTS.getOrDefault(type, "new kind of") + " constraint");
				return;
			}
			if (animated) {
				this.blame("has a constraint with animated settings");
				return;
			}
			Thing target = null;
			if (type != LIMIT_LOCATION) {
				Ref targetRef = data.ref("tar");
				if (targetRef == null || !targetRef.type().equals("Object")) {
					if (data.points("tar")) {
						this.blame("follows an object in another file");
					}
					return;
				}
				if (!data.text("subtarget").isEmpty()) {
					this.blame("follows a bone or a part of a mesh");
					return;
				}
				if (type == LIMIT_DISTANCE && data.integer("mode") == 1 && BlendImporter.this.linking.contains(targetRef.at())) {
					// Drones that keep their distance from each other: somewhere the circle has to start, in Blender too.
					return;
				}
				target = BlendImporter.this.thing(targetRef, depth + 1);
				if (target.placeProblem != null) {
					this.blame("follows \"" + target.name + "\", which " + target.placeProblem);
				}
				if (type == COPY_TRANSFORMS && this.turnProblem == null) {
					this.turnProblem = target.turnProblem != null ? target.turnProblem : influence.animated || influence.base[0] < 1
						? "is turned or resized by a constraint" : null;
				}
			}
			if (constraint.integer("ownspace") != 0 || target != null && constraint.integer("tarspace") != 0) {
				this.blame("has a constraint that isn't in world space");
				return;
			}
			if (type == COPY_TRANSFORMS && data.integer("mix_mode") != 0) {
				this.blame("has a Copy Transforms constraint that mixes");
				return;
			}
			if (type == LIMIT_DISTANCE && (data.integer("flag") & 1) != 0 && data.number("soft") != 0) {
				this.blame("has a Limit Distance constraint that is soft");
				return;
			}
			this.constraints.add(new Constraint(type, data, data.integer("flag"), target, influence));
		}

		private void blame(String problem) {
			if (this.placeProblem == null) {
				this.placeProblem = problem;
			}
		}

		/** Its place, rotation and size in the world: three rows of four. */
		void world(double frame, double[] out) {
			if (this.knownFrame == frame || this.still && !Double.isNaN(this.knownFrame)) {
				System.arraycopy(this.known, 0, out, 0, 12);
				return;
			}
			double[] local = new double[12];
			this.local(frame, local);
			if (this.parent == null) {
				System.arraycopy(local, 0, out, 0, 12);
			} else {
				double[] above = new double[12], both = new double[12];
				this.parent.world(frame, above);
				multiply(above, this.parentInverse, both);
				multiply(both, local, out);
			}
			for (Constraint constraint : this.constraints) {
				this.apply(constraint, frame, out);
			}
			System.arraycopy(out, 0, this.known, 0, 12);
			this.knownFrame = frame;
		}

		private void local(double frame, double[] m) {
			double[] r = new double[9], d = new double[9];
			this.turn(this.rotation, frame, r);
			this.turn(this.deltaRotation, frame, d);
			for (int row = 0; row < 3; row++) {
				for (int c = 0; c < 3; c++) {
					double v = d[row * 3] * r[c] + d[row * 3 + 1] * r[3 + c] + d[row * 3 + 2] * r[6 + c];
					m[row * 4 + c] = v * this.scale.at(c, frame) * this.deltaScale.at(c, frame);
				}
				m[row * 4 + 3] = this.location.at(row, frame) + this.deltaLocation.at(row, frame);
			}
		}

		private void turn(Value value, double frame, double[] m) {
			if (this.rotationMode > 0) {
				euler(value.at(0, frame), value.at(1, frame), value.at(2, frame), this.rotationMode, m);
				return;
			}
			double w = value.at(0, frame), x = value.at(1, frame), y = value.at(2, frame), z = value.at(3, frame);
			if (this.rotationMode < 0) {
				double length = Math.sqrt(x * x + y * y + z * z), s = length == 0 ? 0 : Math.sin(w / 2) / length;
				w = length == 0 ? 1 : Math.cos(w / 2);
				x *= s;
				y *= s;
				z *= s;
			}
			quaternion(w, x, y, z, m);
		}

		private void apply(Constraint constraint, double frame, double[] m) {
			double influence = Math.clamp(constraint.influence.at(0, frame), 0, 1);
			if (influence == 0) {
				return;
			}
			Ref data = constraint.data;
			double x = m[3], y = m[7], z = m[11];
			double[] t = new double[12];
			if (constraint.target != null) {
				constraint.target.world(frame, t);
			}
			switch (constraint.type) {
				case COPY_LOCATION -> {
					for (int axis = 0; axis < 3; axis++) {
						if ((constraint.flag & 1 << axis) != 0) {
							double offset = (constraint.flag & 128) != 0 ? m[axis * 4 + 3] : 0;
							m[axis * 4 + 3] = t[axis * 4 + 3] * ((constraint.flag & 16 << axis) != 0 ? -1 : 1) + offset;
						}
					}
				}
				case LIMIT_LOCATION -> {
					m[3] = limit(x, constraint.flag, 1, data.number("xmin"), data.number("xmax"));
					m[7] = limit(y, constraint.flag, 4, data.number("ymin"), data.number("ymax"));
					m[11] = limit(z, constraint.flag, 16, data.number("zmin"), data.number("zmax"));
				}
				case LIMIT_DISTANCE -> {
					double dx = x - t[3], dy = y - t[7], dz = z - t[11], distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
					double to = data.number("dist");
					int mode = data.integer("mode");
					if (distance > 0 && to > 0 && (mode == 0 ? distance > to : mode != 1 || distance < to)) {
						m[3] = t[3] + dx * to / distance;
						m[7] = t[7] + dy * to / distance;
						m[11] = t[11] + dz * to / distance;
					}
				}
				default -> System.arraycopy(t, 0, m, 0, 12);
			}
			m[3] = x + (m[3] - x) * influence;
			m[7] = y + (m[7] - y) * influence;
			m[11] = z + (m[11] - z) * influence;
		}
	}

	private static double limit(double v, int flag, int bit, double min, double max) {
		if ((flag & bit) != 0 && v < min) {
			return min;
		}
		return (flag & bit * 2) != 0 && v > max ? max : v;
	}

	/** A drone's light. */
	private interface Light {
		void at(double frame, double[] rgb);
	}

	private final BlendFile file;
	private final Map<Integer, Thing> things = new HashMap<>();
	private final Map<Integer, Animation> animations = new HashMap<>();
	private final Set<Integer> linking = new HashSet<>();
	private double start, length, fps, stretch;
	/** The problem with the color that was asked for last, if it has one. */
	@Nullable
	private String colorProblem;

	private BlendImporter(byte[] bytes) throws IOException {
		this.file = new BlendFile(bytes);
	}

	static DroneShow load(String id, byte[] bytes, ShowOptions options) throws IOException {
		return new BlendImporter(bytes).load(id, options);
	}

	private DroneShow load(String id, ShowOptions options) throws IOException {
		Ref global = this.file.first("GLOB");
		Ref scene = global == null ? null : global.ref("curscene");
		if (scene == null) {
			scene = this.file.first("SC");
		}
		Ref render = scene == null ? null : scene.inner("r");
		if (render == null) {
			throw new IOException("there is no scene in it");
		}
		this.fps = render.integer("frs_sec") / (double) render.number("frs_sec_base");
		this.start = render.integer("sfra");
		this.length = render.integer("efra") - this.start;
		this.stretch = render.has("framelen") && render.number("framelen") > 0 ? render.number("framelen") : 1;
		if (!(this.fps > 0) || Double.isInfinite(this.fps)) {
			throw new IOException("the scene has no frame rate");
		}
		if (this.length <= 0) {
			throw new IOException("the scene's animation has no length: set its first and last frame in Blender");
		}
		double end = this.length / this.fps;

		Map<Scene.Node, Thing> things = new IdentityHashMap<>();
		List<Scene.Node> nodes = new ArrayList<>();
		for (Ref object : objects(scene)) {
			int type = object.integer("type");
			if (type != MESH && type != LIGHT && type != EMPTY || (object.integer("restrictflag") & HIDE_RENDER) != 0) {
				continue;
			}
			Thing thing = this.thing(object, 0);
			Ref data = object.ref("data");
			int shape = type == MESH && data != null ? data.integer("totvert") : 0;
			Scene.Node node = new Scene.Node(thing.name, type == MESH ? Scene.Kind.MESH : type == LIGHT ? Scene.Kind.LIGHT : Scene.Kind.EMPTY,
				shape, () -> this.track(thing, null), thing.placeProblem);
			nodes.add(node);
			things.put(node, thing);
		}
		List<Scene.Node> drones = Scene.pick(nodes, end, options);
		List<Light> lights = this.lights(drones.stream().map(things::get).toList(), options.color());
		List<Track> tracks = new ArrayList<>(drones.size());
		for (int i = 0; i < drones.size(); i++) {
			tracks.add(this.track(things.get(drones.get(i)), lights.get(i)));
		}
		return Scene.sample(id, id, tracks, end, options);
	}

	/** The scene's objects. */
	private static List<Ref> objects(Ref scene) {
		Map<Integer, Ref> out = new LinkedHashMap<>();
		for (Ref base : scene.list("base")) { // until Blender 2.79
			Ref object = base.ref("object");
			if (object != null) {
				out.put(object.at(), object);
			}
		}
		Set<Integer> seen = new HashSet<>();
		List<Ref> collections = new ArrayList<>();
		Ref master = scene.ref("master_collection");
		if (master != null) {
			collections.add(master);
		}
		while (!collections.isEmpty()) {
			Ref collection = collections.removeLast();
			if (!seen.add(collection.at())) {
				continue;
			}
			for (Ref entry : collection.list("gobject")) {
				Ref object = entry.ref("ob");
				if (object != null) {
					out.put(object.at(), object);
				}
			}
			for (Ref entry : collection.list("children")) {
				Ref child = entry.ref("collection");
				if (child != null) {
					collections.add(child);
				}
			}
		}
		out.values().removeIf(o -> !o.type().equals("Object"));
		return new ArrayList<>(out.values());
	}

	private Thing thing(Ref object, int depth) throws IOException {
		Thing thing = this.things.get(object.at());
		if (thing == null) {
			if (depth > MAX_DEPTH || !this.linking.add(object.at())) {
				throw new IOException("\"" + object.name() + "\" depends on itself, or on too many objects");
			}
			thing = new Thing(object);
			thing.link(depth);
			this.linking.remove(object.at());
			this.things.put(object.at(), thing);
		}
		return thing;
	}

	private Animation animation(Ref owner) {
		Animation known = this.animations.get(owner.at());
		if (known == null) {
			known = this.readAnimation(owner);
			this.animations.put(owner.at(), known);
		}
		return known;
	}

	private Animation readAnimation(Ref owner) {
		Ref data = owner.ref("adt");
		if (data == null) {
			return Animation.NONE;
		}
		Animation out = new Animation();
		for (Ref track : data.list("nla_tracks")) {
			if ((track.integer("flag") & TRACK_MUTED) == 0 && !track.list("strips").isEmpty()) {
				out.problems.put("", "is animated with the NLA editor");
			}
		}
		for (Ref driver : data.list("drivers")) {
			if ((driver.integer("flag") & (CURVE_MUTED | CURVE_DISABLED)) == 0) {
				out.problems.put(driver.textAt("rna_path"), "is moved by a driver");
			}
		}
		Ref action = data.ref("action");
		if (action == null || !action.type().equals("bAction")) {
			if (data.points("action")) {
				out.problems.put("", "has its animation in another file");
			}
			return out;
		}
		List<Ref> curves = action.list("curves");
		List<@Nullable Ref> layers = action.refs("layer_array", action.integer("layer_array_num"));
		if (!layers.isEmpty()) {
			// Since Blender 4.4, an action has slots for several objects' curves.
			curves = new ArrayList<>();
			if (layers.size() > 1) {
				out.problems.put("", "has an animation with several layers");
			}
			int slot = data.integer("slot_handle");
			List<@Nullable Ref> keyframes = action.refs("strip_keyframe_data_array", action.integer("strip_keyframe_data_array_num"));
			Ref layer = layers.getFirst();
			for (Ref strip : layer == null ? List.<Ref>of() : layer.refs("strip_array", layer.integer("strip_array_num"))) {
				Ref keys = strip == null || strip.integer("data_index") < 0 || strip.integer("data_index") >= keyframes.size() ? null
					: keyframes.get(strip.integer("data_index"));
				if (keys == null) {
					out.problems.put("", "has an animation of a kind this mod doesn't know");
					continue;
				}
				for (Ref bag : keys.refs("channelbag_array", keys.integer("channelbag_array_num"))) {
					if (bag != null && slot != 0 && bag.integer("slot_handle") == slot) {
						curves.addAll(bag.refs("fcurve_array", bag.integer("fcurve_array_num")));
					}
				}
			}
		}
		for (Ref curve : curves) {
			Ref group = curve == null ? null : curve.ref("grp");
			if (curve == null || (curve.integer("flag") & (CURVE_MUTED | CURVE_DISABLED)) != 0
				|| layers.isEmpty() && group != null && (group.integer("flag") & GROUP_MUTED) != 0) { // ignored since layers exist
				continue;
			}
			String path = curve.textAt("rna_path");
			int index = curve.integer("array_index");
			BlendCurve read = new BlendCurve(curve);
			for (Ref modifier : curve.list("modifiers")) {
				if ((modifier.integer("flag") & (MODIFIER_DISABLED | MODIFIER_MUTED)) == 0) {
					out.problems.put(path, "is animated with a curve modifier");
				}
			}
			if (!read.isEmpty() && index >= 0 && index < 4) {
				BlendCurve[] all = out.curves.computeIfAbsent(path, p -> new BlendCurve[4]);
				all[index] = read;
			}
		}
		return out;
	}

	private Track track(Thing thing, @Nullable Light light) {
		boolean simple = thing.parent == null && thing.constraints.isEmpty();
		return new Track() {
			private final double[] m = new double[12], rgb = new double[3];

			@Override
			public void position(double seconds, double[] out) {
				double frame = BlendImporter.this.frame(seconds);
				if (simple) {
					for (int i = 0; i < 3; i++) {
						this.m[i * 4 + 3] = thing.location.at(i, frame) + thing.deltaLocation.at(i, frame);
					}
				} else {
					thing.world(frame, this.m);
				}
				out[0] = this.m[3];
				out[1] = this.m[11];
				out[2] = -this.m[7];
			}

			@Override
			public int color(double seconds) {
				if (light == null) {
					return 0xFFFFFF;
				}
				light.at(BlendImporter.this.frame(seconds), this.rgb);
				return channel(this.rgb[0]) << 16 | channel(this.rgb[1]) << 8 | channel(this.rgb[2]);
			}
		};
	}

	private static int channel(double v) {
		return (int) Math.clamp(Math.rint(v * 255), 0, 255);
	}

	private double frame(double seconds) {
		return (this.start + seconds * this.fps) * this.stretch;
	}

	/**
	 * The drones' lights. Shows keep them in different places, so without a choice they come from the first place that
	 * changes during the show, or else the first that isn't just white or gray.
	 */
	private List<Light> lights(List<Thing> drones, String choice) throws IOException {
		Light white = (frame, rgb) -> Arrays.fill(rgb, 1);
		Map<String, List<Light>> found = new LinkedHashMap<>();
		Map<String, String> problems = new HashMap<>();
		for (String source : SOURCES) {
			if (!choice.isEmpty() && !choice.equals(source)) {
				continue;
			}
			List<Light> lights = new ArrayList<>(drones.size());
			boolean any = false;
			for (Thing drone : drones) {
				this.colorProblem = null;
				Light light = this.light(drone, source);
				any |= light != null;
				lights.add(light == null ? white : light);
				if (this.colorProblem != null) {
					problems.putIfAbsent(source, "the light of \"" + drone.name + "\" " + this.colorProblem.replace("is moved", "is set"));
				}
			}
			if (any) {
				found.put(source, lights);
			}
		}
		String picked = choice.equals("white") ? "" : choice.isEmpty() ? this.changing(found, problems) : choice;
		if (picked.isEmpty()) {
			return drones.stream().map(d -> white).toList();
		}
		if (!found.containsKey(picked)) {
			throw new IOException("the drones have no " + picked + " color (its \"color\" option)");
		}
		if (problems.containsKey(picked)) {
			throw new IOException(onlyBlender(problems.get(picked)));
		}
		return found.get(picked);
	}

	private String changing(Map<String, List<Light>> found, Map<String, String> problems) {
		double[] rgb = new double[3];
		Map<String, double[]> first = new LinkedHashMap<>();
		for (Map.Entry<String, List<Light>> entry : found.entrySet()) {
			if (problems.containsKey(entry.getKey())) {
				return entry.getKey();
			}
			double[] looks = new double[entry.getValue().size() * 3];
			for (int k = 0; k <= 60; k++) {
				double frame = (this.start + this.length * k / 60) * this.stretch;
				for (int d = 0; d < looks.length; d += 3) {
					entry.getValue().get(d / 3).at(frame, rgb);
					for (int i = 0; i < 3; i++) {
						if (k == 0) {
							looks[d + i] = rgb[i];
						} else if (Math.abs(looks[d + i] - rgb[i]) > 0.001) {
							return entry.getKey();
						}
					}
				}
			}
			first.put(entry.getKey(), looks);
		}
		for (Map.Entry<String, double[]> entry : first.entrySet()) {
			double[] looks = entry.getValue();
			double max = Math.max(looks[0], Math.max(looks[1], looks[2])), min = Math.min(looks[0], Math.min(looks[1], looks[2]));
			boolean colorful = max - min > 0.02;
			for (int i = 3; i < looks.length && !colorful; i++) {
				colorful = Math.abs(looks[i] - looks[i % 3]) > 0.001;
			}
			if (colorful) {
				return entry.getKey();
			}
		}
		return "";
	}

	@Nullable
	private Light light(Thing drone, String source) {
		switch (source) {
			case "object" -> {
				return this.value(new Value(drone.ref.numbers("col", 3), drone.animation, "color"), drone.animation.problem("color"));
			}
			case "light" -> {
				Ref data = drone.type == LIGHT ? drone.ref.ref("data") : null;
				if (data == null) {
					return null;
				}
				Animation animation = this.animation(data);
				String energy = data.has("energy_new") ? "energy_new" : "energy";
				Value power = new Value(new double[] {data.number(energy)}, animation, "energy");
				Light color = this.value(new Value(new double[] {data.number("r"), data.number("g"), data.number("b")}, animation, "color"),
					animation.problem("color", "energy"));
				return (frame, rgb) -> {
					color.at(frame, rgb);
					if (power.at(0, frame) <= 0) {
						Arrays.fill(rgb, 0);
					}
				};
			}
			default -> {
				Ref material = material(drone.ref);
				if (material == null) {
					return null;
				}
				if (source.equals("viewport")) {
					Animation animation = this.animation(material);
					return this.value(new Value(new double[] {material.number("r"), material.number("g"), material.number("b")},
						animation, "diffuse_color"), animation.problem("diffuse_color"));
				}
				Ref tree = material.ref("nodetree");
				return tree == null ? null : this.nodeLight(drone, tree, source.equals("emission"));
			}
		}
	}

	private Light value(Value value, @Nullable String problem) {
		if (problem != null) {
			this.colorProblem = problem;
		}
		return (frame, rgb) -> {
			for (int i = 0; i < 3; i++) {
				rgb[i] = value.at(i, frame);
			}
		};
	}

	/** The object's first material, which belongs to it or to its shape. */
	@Nullable
	private static Ref material(Ref object) {
		Ref data = object.ref("data");
		int slots = object.integer("totcol");
		List<@Nullable Ref> own = object.refs("mat", slots);
		List<@Nullable Ref> shapes = data == null ? List.of() : data.refs("mat", data.integer("totcol"));
		for (int i = 0; i < slots; i++) {
			List<@Nullable Ref> from = object.byteAt("matbits", i) != 0 ? own : shapes;
			Ref material = i < from.size() ? from.get(i) : null;
			if (material != null && material.type().equals("Material")) {
				return material;
			}
		}
		return null;
	}

	/** The color a material's emission, with its strength, or base color has. */
	@Nullable
	private Light nodeLight(Thing drone, Ref tree, boolean emission) {
		Ref node = null, input = null, power = null;
		for (Ref n : tree.list("nodes")) {
			String type = n.text("idname");
			if (emission && type.equals("ShaderNodeEmission")) {
				node = n;
				input = socket(n, "inputs", "Color");
				power = socket(n, "inputs", "Strength");
				break;
			}
			if (type.equals("ShaderNodeBsdfPrincipled")) {
				Ref found = emission ? socket(n, "inputs", "Emission Color") : socket(n, "inputs", "Base Color");
				node = n;
				input = emission && found == null ? socket(n, "inputs", "Emission") : found;
				power = emission ? socket(n, "inputs", "Emission Strength") : null;
			} else if (!emission && type.equals("ShaderNodeBsdfDiffuse")) {
				node = n;
				input = socket(n, "inputs", "Color");
			}
		}
		if (input == null) {
			return null;
		}
		Ref strength = power;
		String list = "inputs";
		Ref from = null;
		for (Ref link : tree.list("links")) {
			Ref to = link.ref("tosock");
			if (to != null && to.at() == input.at()) {
				from = link.ref("fromnode");
			}
			if (to != null && strength != null && to.at() == strength.at()) {
				strength = null;
			}
		}
		if (from != null) {
			if (from.text("idname").equals("ShaderNodeObjectInfo")) {
				return this.light(drone, "object");
			}
			if (!from.text("idname").equals("ShaderNodeRGB")) {
				return null;
			}
			node = from;
			list = "outputs";
			input = socket(from, list, "Color");
			if (input == null) {
				return null;
			}
		}
		Animation animation = this.animation(tree);
		Value color = this.socketValue(tree, animation, node, list, input);
		Value times = strength == null ? null : this.socketValue(tree, animation, power == null ? node : this.owner(tree, strength), "inputs", strength);
		if (color == null || color.base.length < 3) {
			return null;
		}
		return (frame, rgb) -> {
			// A strength below 1 dims the light; above 1 only makes it glow more in renders.
			double k = times == null ? 1 : Math.clamp(times.at(0, frame), 0, 1);
			for (int i = 0; i < 3; i++) {
				rgb[i] = color.at(i, frame) * k;
			}
		};
	}

	/** The node a socket belongs to. */
	private Ref owner(Ref tree, Ref socket) {
		for (Ref node : tree.list("nodes")) {
			for (Ref input : node.list("inputs")) {
				if (input.at() == socket.at()) {
					return node;
				}
			}
		}
		return tree;
	}

	@Nullable
	private static Ref socket(Ref node, String list, String name) {
		for (Ref socket : node.list(list)) {
			if (socket.text("name").equals(name)) {
				return socket;
			}
		}
		return null;
	}

	@Nullable
	private Value socketValue(Ref tree, Animation animation, Ref node, String list, Ref socket) {
		Ref data = socket.ref("default_value");
		if (data == null) {
			return null;
		}
		int index = 0;
		for (Ref s : node.list(list)) {
			if (s.at() == socket.at()) {
				break;
			}
			index++;
		}
		String name = node.text("name").replace("\\", "\\\\").replace("\"", "\\\"");
		String path = "nodes[\"" + name + "\"]." + list + "[" + index + "].default_value";
		if (animation.problem(path) != null) {
			this.colorProblem = animation.problem(path);
		}
		return new Value(data.type().equals("bNodeSocketValueFloat") ? data.numbers("value", 1) : data.numbers("value", 3), animation, path);
	}

	/** {@code problem} as an error, with what the player can do about it. */
	static String onlyBlender(String problem) {
		return problem + ". Only Blender can work that out: run /droneshow convert, which needs Blender installed, "
			+ "or bake the animation to keyframes (Object > Animation > Bake Action)";
	}

	private static double[] axisAngle(Ref ref, String axis, String angle) {
		return new double[] {ref.number(angle), ref.number(axis, 0), ref.number(axis, 1), ref.number(axis, 2)};
	}

	/** {@code a * b}, both three rows of four. */
	private static void multiply(double[] a, double[] b, double[] out) {
		for (int row = 0; row < 12; row += 4) {
			for (int c = 0; c < 4; c++) {
				out[row + c] = a[row] * b[c] + a[row + 1] * b[4 + c] + a[row + 2] * b[8 + c] + (c == 3 ? a[row + 3] : 0);
			}
		}
	}

	private static void quaternion(double w, double x, double y, double z, double[] m) {
		double n = w * w + x * x + y * y + z * z;
		double s = n == 0 ? 0 : 2 / n;
		m[0] = 1 - s * (y * y + z * z);
		m[1] = s * (x * y - w * z);
		m[2] = s * (x * z + w * y);
		m[3] = s * (x * y + w * z);
		m[4] = 1 - s * (x * x + z * z);
		m[5] = s * (y * z - w * x);
		m[6] = s * (x * z - w * y);
		m[7] = s * (y * z + w * x);
		m[8] = 1 - s * (x * x + y * y);
	}

	/** Turns around the axes one after another, in Blender's order number {@code order} (1 is X, Y, Z). */
	private static void euler(double x, double y, double z, int order, double[] m) {
		int[] axes = switch (order) {
			case 2 -> new int[] {0, 2, 1};
			case 3 -> new int[] {1, 0, 2};
			case 4 -> new int[] {1, 2, 0};
			case 5 -> new int[] {2, 0, 1};
			case 6 -> new int[] {2, 1, 0};
			default -> new int[] {0, 1, 2};
		};
		double[] angles = {x, y, z};
		Arrays.fill(m, 0);
		m[0] = m[4] = m[8] = 1;
		for (int axis : axes) {
			double c = Math.cos(angles[axis]), s = Math.sin(angles[axis]);
			int a = (axis + 1) % 3, b = (axis + 2) % 3;
			for (int column = 0; column < 3; column++) {
				double u = m[a * 3 + column], v = m[b * 3 + column];
				m[a * 3 + column] = u * c - v * s;
				m[b * 3 + column] = u * s + v * c;
			}
		}
	}
}
