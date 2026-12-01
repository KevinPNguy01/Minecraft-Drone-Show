package com.droneshow.client.render;

import com.droneshow.DroneShowMod;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.resources.Identifier;

/** Render types for show drones. */
public final class DroneRenderTypes {
	public static final Identifier DRONE_TEXTURE = DroneShowMod.id("textures/entity/drone/drone.png");
	private static final Identifier LED_TEXTURE = DroneShowMod.id("textures/entity/drone/led.png");
	public static final RenderType LED = RenderTypes.entityCutout(LED_TEXTURE);
	/**
	 * For drones far away. They lose one pixel after another, the lower the color's alpha, instead of being blended:
	 * that needs no sorting, and works in front of and behind water.
	 */
	private static final Identifier FADE_MASK = DroneShowMod.id("textures/entity/drone/fade.png");
	public static final RenderType FADING_DRONE = RenderTypes.entityCutoutDissolve(DRONE_TEXTURE, FADE_MASK);
	public static final RenderType FADING_LED = RenderTypes.entityCutoutDissolve(LED_TEXTURE, FADE_MASK);

	/**
	 * LED glow: additive, unlit and, unlike entity render types, free of distance fog, so drones far beyond the
	 * render distance still shine. Depth-tested (terrain hides it) but doesn't write depth.
	 */
	private static final RenderPipeline GLOW_PIPELINE = RenderPipelines.register(
		RenderPipeline.builder(glow().buildSnippet(), RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(DroneShowMod.id("pipeline/drone_glow"))
			.withBindGroupLayout(BindGroupLayouts.PROJECTION)
			.withColorTargetState(new ColorTargetState(BlendFunction.LIGHTNING))
			.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
			.build()
	);
	/** The same for the Improved Transparency video setting, which needs a pipeline for each of its stages. */
	private static final OitPipelineSet GLOW_OIT = RenderPipelines.register(
		OitPipelineSet.builder("droneshow_glow", glow().withShaderDefine("OIT_ADDITIVE")).build()
	);
	public static final RenderType GLOW = RenderType.create("droneshow_glow",
		RenderSetup.builder(GLOW_PIPELINE).withTexture("Sampler0", DroneShowMod.id("textures/entity/drone/glow.png"))
			.setOitPipelines(GLOW_OIT).sortOnUpload().createRenderSetup());

	private DroneRenderTypes() {
	}

	private static RenderPipeline.Builder glow() {
		return RenderPipeline.builder()
			.withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
			.withBindGroupLayout(BindGroupLayouts.SAMPLER0)
			.withVertexShader(DroneShowMod.id("core/drone_glow"))
			.withFragmentShader(DroneShowMod.id("core/drone_glow"))
			.withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR)
			.withPrimitiveTopology(PrimitiveTopology.QUADS);
	}

	/** Forces the pipelines to register during client start-up, before shaders are compiled. */
	public static void init() {
	}
}
