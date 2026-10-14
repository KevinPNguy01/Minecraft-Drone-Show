package com.droneshow.client.render;

import com.droneshow.client.show.ClientShows;
import com.droneshow.show.DroneShow;
import com.droneshow.show.ShowTransform;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import java.util.IdentityHashMap;
import java.util.Map;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;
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
	private static final float GLOW_SIZE = 1.4F;
	/** Halo width per block of distance from the camera, so the halo keeps a steady size on screen. */
	private static final float GLOW_PER_BLOCK = 0.045F;
	private static final float MAX_GLOW_SIZE = 12.0F;
	/** LED colors whose brightest channel is at or below this count as off. */
	private static final int OFF_THRESHOLD = 10;
	private static final int UNLIT_LED = 0xFF2A2A2A;

	private static @Nullable DroneModel model;
	private static @Nullable ModelPart led;
	/** One render state per drone: model submissions are drawn later, so states can't be shared within a frame. */
	private static final Map<ClientShows.ClientShow, DroneRenderState[]> STATES = new IdentityHashMap<>();

	private DroneShowRenderer() {
	}

	public static void register() {
		DroneRenderTypes.init();
		LevelRenderEvents.COLLECT_SUBMITS.register(DroneShowRenderer::submit);
	}

	private static void submit(LevelRenderContext context) {
		STATES.keySet().retainAll(ClientShows.active());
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
		float partialTick = context.levelState().worldPartialTicks;
		float age = level.getGameTime() + partialTick;
		PoseStack poseStack = context.poseStack();
		SubmitNodeCollector collector = context.submitNodeCollector();
		double[] pos = new double[3];
		BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();

		for (ClientShows.ClientShow active : ClientShows.active()) {
			DroneShow show = active.show();
			ShowTransform transform = active.transform();
			if (show == null || transform == null) {
				continue;
			}
			DroneRenderState[] states = STATES.computeIfAbsent(active, a -> newStates(show.droneCount()));
			double seconds = active.seconds(partialTick);
			float yaw = transform.audienceYaw();
			for (int d = 0; d < show.droneCount(); d++) {
				transform.worldPosition(show, d, seconds, pos);
				double dx = pos[0] - cam.x, dy = pos[1] - cam.y, dz = pos[2] - cam.z;
				double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
				int color = show.color(d, seconds);
				boolean lit = Math.max(color >> 16 & 0xFF, Math.max(color >> 8 & 0xFF, color & 0xFF)) > OFF_THRESHOLD;

				poseStack.pushPose();
				poseStack.translate(dx, dy, dz);
				if (distance < MODEL_DISTANCE) {
					DroneRenderState state = states[d];
					state.ageInTicks = age + d * 7;
					blockPos.set(pos[0], pos[1], pos[2]);
					int light = LightCoordsUtil.pack(level.getBrightness(LightLayer.BLOCK, blockPos), level.getBrightness(LightLayer.SKY, blockPos));
					poseStack.pushPose();
					poseStack.rotate(Axis.YP.rotationDegrees(yaw));
					poseStack.scale(-MODEL_SCALE, -MODEL_SCALE, MODEL_SCALE);
					collector.submitModel(model, state, poseStack, DroneRenderTypes.DRONE_TEXTURE, light, OverlayTexture.NO_OVERLAY, 0);
					collector.submitModelPart(led, poseStack, DroneRenderTypes.LED,
						lit ? LightCoordsUtil.FULL_BRIGHT : light, OverlayTexture.NO_OVERLAY, null, lit ? 0xFF000000 | color : UNLIT_LED);
					poseStack.popPose();
				}
				if (lit) {
					float size = Math.clamp((float) distance * GLOW_PER_BLOCK, GLOW_SIZE, MAX_GLOW_SIZE);
					int r = color >> 16 & 0xFF, g = color >> 8 & 0xFF, b = color & 0xFF;
					poseStack.translate(0.0F, -0.06F, 0.0F);
					poseStack.rotate(camera.orientation);
					submitGlow(collector, poseStack, size, r, g, b, 200);
					// A smaller, whiter core makes the LED look hot instead of flat.
					submitGlow(collector, poseStack, size * 0.35F, (r + 255) / 2, (g + 255) / 2, (b + 255) / 2, 255);
				}
				poseStack.popPose();
			}
		}
	}

	private static DroneRenderState[] newStates(int n) {
		DroneRenderState[] states = new DroneRenderState[n];
		for (int i = 0; i < n; i++) {
			states[i] = new DroneRenderState();
		}
		return states;
	}

	private static void submitGlow(SubmitNodeCollector collector, PoseStack poseStack, float size, int r, int g, int b, int a) {
		poseStack.pushPose();
		poseStack.scale(size, size, size);
		collector.submitCustomGeometry(poseStack, DroneRenderTypes.GLOW, (pose, buffer) -> {
			glowVertex(buffer, pose, -0.5F, -0.5F, r, g, b, a, 0.0F, 1.0F);
			glowVertex(buffer, pose, 0.5F, -0.5F, r, g, b, a, 1.0F, 1.0F);
			glowVertex(buffer, pose, 0.5F, 0.5F, r, g, b, a, 1.0F, 0.0F);
			glowVertex(buffer, pose, -0.5F, 0.5F, r, g, b, a, 0.0F, 0.0F);
		});
		poseStack.popPose();
	}

	private static void glowVertex(VertexConsumer buffer, PoseStack.Pose pose, float x, float y, int r, int g, int b, int a, float u, float v) {
		buffer.addVertex(pose, x, y, 0.0F).setUv(u, v).setColor(r, g, b, a);
	}
}
