package com.droneshow.client.render;

import com.droneshow.client.show.ClientShows;
import com.droneshow.show.DroneShow;
import com.droneshow.show.ShowTransform;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import java.util.IdentityHashMap;
import java.util.Map;
import net.fabricmc.fabric.api.client.rendering.v1.SubmitRenderPhase;
import net.fabricmc.fabric.api.client.rendering.v1.SubmitRenderPhases;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.feature.CustomFeatureRenderer;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

/**
 * Draws every drone of every show this client is watching, straight from the show data. No entities are involved,
 * so drones are visible however far away they are, and they move smoothly between ticks.
 */
public final class DroneShowRenderer {
	private static final float MODEL_SCALE = 0.8F;
	/** Beyond this distance a drone is just its light: the body would be a pixel or less. */
	private static final double MODEL_DISTANCE = 64.0;
	/** Width of the glow halo around a lit LED up close, in blocks. */
	private static final float GLOW_SIZE = 1.54F;
	/** Halo width per block of distance from the camera, so the halo keeps a steady size on screen. */
	private static final float GLOW_PER_BLOCK = 0.0495F;
	private static final float MAX_GLOW_SIZE = 13.2F;
	/** Halos grow at most this many times the show's typical drone spacing, so dense images stay crisp. */
	private static final float GLOW_PER_SPACING = 1.1F;
	private static final int UNLIT_LED = 0xFF2A2A2A;

	private static @Nullable DroneModel model;
	private static @Nullable ModelPart led;
	/** Per-show buffers. Model submissions are drawn later in the frame, so render states can't be shared within it. */
	private static final Map<ClientShows.ClientShow, Buffers> BUFFERS = new IdentityHashMap<>();

	private static final SeeThrough SEE_THROUGH = new SeeThrough();

	private DroneShowRenderer() {
	}

	public static void register() {
		DroneRenderTypes.init();
		LevelRenderEvents.COLLECT_SUBMITS.register(DroneShowRenderer::submit);
	}

	private static void submit(LevelRenderContext context) {
		BUFFERS.keySet().retainAll(ClientShows.active());
		if (ClientShows.active().isEmpty()) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc.level;
		if (level == null) {
			return;
		}
		if (model == null) {
			model = new DroneModel(mc.getEntityModels().bakeLayer(DroneModel.LAYER));
			led = mc.getEntityModels().bakeLayer(DroneModel.LED_LAYER);
		}
		CameraRenderState camera = context.levelState().cameraRenderState;
		Vec3 cam = camera.pos;
		Vector3f right = camera.orientation.transform(new Vector3f(1.0F, 0.0F, 0.0F));
		Vector3f up = camera.orientation.transform(new Vector3f(0.0F, 1.0F, 0.0F));
		float partialTick = context.levelState().worldPartialTicks;
		float age = level.getGameTime() + partialTick;
		PoseStack poseStack = context.poseStack();
		SubmitNodeCollector collector = context.submitNodeCollector();
		// Improved Transparency sorts out by itself what's in front of what.
		boolean inOrder = !context.gameRenderer().useImprovedTransparency();
		if (inOrder) {
			SEE_THROUGH.update(level, cam);
		}
		double[] pos = new double[3];
		BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();

		for (ClientShows.ClientShow active : ClientShows.active()) {
			DroneShow show = active.show();
			ShowTransform transform = active.transform();
			if (show == null || transform == null) {
				continue;
			}
			Buffers buffers = BUFFERS.computeIfAbsent(active, a -> new Buffers(show.droneCount()));
			double seconds = active.seconds(partialTick);
			int segment = show.segment(seconds);
			double fraction = show.fraction(segment, seconds);
			float yaw = transform.audienceYaw();
			float maxGlow = Math.clamp(show.spacing() * (float) transform.scale() * GLOW_PER_SPACING, GLOW_SIZE, MAX_GLOW_SIZE);
			// Halos are stored from both ends: those in front of water and such first, those behind it last.
			int glows = 0, behind = 0;
			for (int d = 0; d < show.droneCount(); d++) {
				transform.worldPosition(show, d, segment, fraction, pos);
				double dx = pos[0] - cam.x, dy = pos[1] - cam.y, dz = pos[2] - cam.z;
				double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
				int color = show.color(d, segment, fraction);
				boolean lit = DroneShow.isLit(color);

				if (distance < MODEL_DISTANCE) {
					DroneRenderState state = buffers.states[d];
					state.ageInTicks = age + d * 7;
					blockPos.set(pos[0], pos[1], pos[2]);
					int light = LightCoordsUtil.pack(level.getBrightness(LightLayer.BLOCK, blockPos), level.getBrightness(LightLayer.SKY, blockPos));
					poseStack.pushPose();
					poseStack.translate(dx, dy, dz);
					poseStack.rotate(Axis.YP.rotationDegrees(yaw));
					poseStack.scale(-MODEL_SCALE, -MODEL_SCALE, MODEL_SCALE);
					collector.submitModel(model, state, poseStack, DroneRenderTypes.DRONE_TEXTURE, light, OverlayTexture.NO_OVERLAY, 0);
					collector.submitModelPart(led, poseStack, DroneRenderTypes.LED,
						lit ? LightCoordsUtil.FULL_BRIGHT : light, OverlayTexture.NO_OVERLAY, null, lit ? 0xFF000000 | color : UNLIT_LED);
					poseStack.popPose();
				}
				if (lit) {
					int slot = inOrder && SEE_THROUGH.hides(level, dx, dy, dz, distance) ? show.droneCount() - ++behind : glows++;
					int g = slot * 3;
					buffers.glowPos[g] = (float) dx;
					buffers.glowPos[g + 1] = (float) dy - 0.06F;
					buffers.glowPos[g + 2] = (float) dz;
					buffers.glowSize[slot] = Math.clamp((float) distance * GLOW_PER_BLOCK, GLOW_SIZE, maxGlow);
					buffers.glowColor[slot] = color;
				}
			}
			// Minecraft draws water and such between the two: over a halo in front of it, it would dim the halo.
			submitGlows(collector, SubmitRenderPhases.TRANSLUCENT_CUSTOM_GEOMETRY, poseStack, buffers, show.droneCount() - behind, behind, right, up);
			submitGlows(collector, SubmitRenderPhases.AFTER_TERRAIN, poseStack, buffers, 0, glows, right, up);
		}
	}

	/** Some of a show's halos in one draw: a soft colored halo and a smaller, whiter core per lit drone. */
	private static void submitGlows(SubmitNodeCollector collector, SubmitRenderPhase<SubmitNode> phase, PoseStack poseStack, Buffers buffers,
									int first, int count, Vector3f right, Vector3f up) {
		if (count == 0) {
			return;
		}
		float rx = right.x(), ry = right.y(), rz = right.z();
		float ux = up.x(), uy = up.y(), uz = up.z();
		collector.submitCustom(phase, new CustomFeatureRenderer.Submit(poseStack.last().copy(), DroneRenderTypes.GLOW, (pose, buffer) -> {
			for (int i = first; i < first + count; i++) {
				float x = buffers.glowPos[i * 3], y = buffers.glowPos[i * 3 + 1], z = buffers.glowPos[i * 3 + 2];
				int c = buffers.glowColor[i];
				int r = c >> 16 & 0xFF, g = c >> 8 & 0xFF, b = c & 0xFF;
				float half = buffers.glowSize[i] * 0.5F;
				quad(buffer, pose, x, y, z, rx * half, ry * half, rz * half, ux * half, uy * half, uz * half, r, g, b, 200);
				half *= 0.35F;
				// The core is whiter like a real LED's hot spot, but only as much as the LED is bright: a dim brown
				// must stay a dim brown, or dark colors (hair, shadows) wash out to the same beige as skin.
				float white = 0.5F * Math.max(r, Math.max(g, b)) / 255.0F;
				quad(buffer, pose, x, y, z, rx * half, ry * half, rz * half, ux * half, uy * half, uz * half,
					Math.round(r + (255 - r) * white), Math.round(g + (255 - g) * white), Math.round(b + (255 - b) * white), 255);
			}
		}));
	}

	private static void quad(VertexConsumer buffer, PoseStack.Pose pose, float x, float y, float z,
							 float rx, float ry, float rz, float ux, float uy, float uz, int r, int g, int b, int a) {
		buffer.addVertex(pose, x - rx - ux, y - ry - uy, z - rz - uz).setUv(0.0F, 1.0F).setColor(r, g, b, a);
		buffer.addVertex(pose, x + rx - ux, y + ry - uy, z + rz - uz).setUv(1.0F, 1.0F).setColor(r, g, b, a);
		buffer.addVertex(pose, x + rx + ux, y + ry + uy, z + rz + uz).setUv(1.0F, 0.0F).setColor(r, g, b, a);
		buffer.addVertex(pose, x - rx + ux, y - ry + uy, z - rz + uz).setUv(0.0F, 0.0F).setColor(r, g, b, a);
	}

	private static final class Buffers {
		final DroneRenderState[] states;
		final float[] glowPos;
		final float[] glowSize;
		final int[] glowColor;

		Buffers(int drones) {
			this.states = new DroneRenderState[drones];
			for (int i = 0; i < drones; i++) {
				this.states[i] = new DroneRenderState();
			}
			this.glowPos = new float[drones * 3];
			this.glowSize = new float[drones];
			this.glowColor = new int[drones];
		}
	}
}
