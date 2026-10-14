package com.droneshow.client.render;

import com.droneshow.DroneShowMod;
import com.droneshow.entity.DroneEntity;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;

public class DroneRenderer extends EntityRenderer<DroneEntity, DroneRenderState> {
	private static final Identifier TEXTURE = DroneShowMod.id("textures/entity/drone/drone.png");
	private static final RenderType LED_RENDER_TYPE = RenderTypes.entityCutout(DroneShowMod.id("textures/entity/drone/led.png"));
	private static final RenderType GLOW_RENDER_TYPE = RenderTypes.eyes(DroneShowMod.id("textures/entity/drone/glow.png"));
	private static final float MODEL_SCALE = 0.8F;
	/** Width of the glow halo around a lit LED up close, in blocks. */
	private static final float GLOW_SIZE = 1.4F;
	/** Halo width per block of distance from the camera, so the halo keeps a steady size on screen. */
	private static final float GLOW_PER_BLOCK = 0.045F;
	private static final float MAX_GLOW_SIZE = 9.0F;
	/** LED colors whose brightest channel is at or below this count as off. */
	private static final int OFF_THRESHOLD = 10;
	private static final int UNLIT_LED = 0xFF2A2A2A;
	private final DroneModel model;
	private final ModelPart led;

	public DroneRenderer(EntityRendererProvider.Context context) {
		super(context);
		this.shadowRadius = 0.0F;
		this.model = new DroneModel(context.bakeLayer(DroneModel.LAYER));
		this.led = context.bakeLayer(DroneModel.LED_LAYER);
	}

	@Override
	public void submit(DroneRenderState state, PoseStack poseStack, SubmitNodeCollector collector, CameraRenderState camera) {
		poseStack.pushPose();
		poseStack.scale(-MODEL_SCALE, -MODEL_SCALE, MODEL_SCALE);
		collector.submitModel(this.model, state, poseStack, TEXTURE, state.lightCoords, OverlayTexture.NO_OVERLAY, state.outlineColor);
		collector.submitModelPart(this.led, poseStack, LED_RENDER_TYPE,
			state.lit ? LightCoordsUtil.FULL_BRIGHT : state.lightCoords, OverlayTexture.NO_OVERLAY, null,
			state.lit ? 0xFF000000 | state.color : UNLIT_LED);
		poseStack.popPose();

		if (state.lit) {
			// Grow the halo with distance so far-away drones still read as bright points, like a real show at night.
			float distance = (float) Math.sqrt(state.distanceToCameraSq);
			float size = Math.clamp(distance * GLOW_PER_BLOCK, GLOW_SIZE, MAX_GLOW_SIZE);
			int r = state.color >> 16 & 0xFF;
			int g = state.color >> 8 & 0xFF;
			int b = state.color & 0xFF;
			poseStack.pushPose();
			poseStack.translate(0.0F, -0.06F, 0.0F);
			poseStack.rotate(camera.orientation);
			submitGlow(collector, poseStack, size, r, g, b);
			// A smaller, whiter core makes the LED look hot instead of flat.
			submitGlow(collector, poseStack, size * 0.35F, (r + 255) / 2, (g + 255) / 2, (b + 255) / 2);
			poseStack.popPose();
		}
		super.submit(state, poseStack, collector, camera);
	}

	private static void submitGlow(SubmitNodeCollector collector, PoseStack poseStack, float size, int r, int g, int b) {
		poseStack.pushPose();
		poseStack.scale(size, size, size);
		collector.submitCustomGeometry(poseStack, GLOW_RENDER_TYPE, (pose, buffer) -> {
			glowVertex(buffer, pose, -0.5F, -0.5F, r, g, b, 0.0F, 1.0F);
			glowVertex(buffer, pose, 0.5F, -0.5F, r, g, b, 1.0F, 1.0F);
			glowVertex(buffer, pose, 0.5F, 0.5F, r, g, b, 1.0F, 0.0F);
			glowVertex(buffer, pose, -0.5F, 0.5F, r, g, b, 0.0F, 0.0F);
		});
		poseStack.popPose();
	}

	private static void glowVertex(VertexConsumer buffer, PoseStack.Pose pose, float x, float y, int r, int g, int b, float u, float v) {
		buffer.addVertex(pose, x, y, 0.0F)
			.setColor(r, g, b, 255)
			.setUv(u, v)
			.setOverlay(OverlayTexture.NO_OVERLAY)
			.setLight(LightCoordsUtil.FULL_BRIGHT)
			.setNormal(pose, 0.0F, 1.0F, 0.0F);
	}

	@Override
	public DroneRenderState createRenderState() {
		return new DroneRenderState();
	}

	@Override
	public void extractRenderState(DroneEntity entity, DroneRenderState state, float partialTicks) {
		super.extractRenderState(entity, state, partialTicks);
		int color = entity.getColor();
		state.color = color;
		state.lit = Math.max(color >> 16 & 0xFF, Math.max(color >> 8 & 0xFF, color & 0xFF)) > OFF_THRESHOLD;
	}
}
