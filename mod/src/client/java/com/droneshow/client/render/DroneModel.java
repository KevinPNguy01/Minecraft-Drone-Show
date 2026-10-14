package com.droneshow.client.render;

import com.droneshow.DroneShowMod;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.geom.ModelLayerLocation;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.geom.PartPose;
import net.minecraft.client.model.geom.builders.CubeListBuilder;
import net.minecraft.client.model.geom.builders.LayerDefinition;
import net.minecraft.client.model.geom.builders.MeshDefinition;
import net.minecraft.client.model.geom.builders.PartDefinition;
import net.minecraft.util.Mth;

/**
 * A small quadcopter in Minecraft's blocky style. Units are pixels (1/16 block) with Y pointing down;
 * the origin is the entity position, which is where the LED hangs.
 * The LED is a separate layer so the renderer can tint it and draw it full-bright.
 */
public class DroneModel extends EntityModel<DroneRenderState> {
	public static final ModelLayerLocation LAYER = new ModelLayerLocation(DroneShowMod.id("drone"), "main");
	public static final ModelLayerLocation LED_LAYER = new ModelLayerLocation(DroneShowMod.id("drone"), "led");
	private static final float ARM_REACH = 4.6F;
	private final ModelPart[] propellers = new ModelPart[4];

	public DroneModel(ModelPart root) {
		super(root);
		for (int i = 0; i < 4; i++) {
			this.propellers[i] = root.getChild("propeller_" + i);
		}
	}

	public static LayerDefinition createBodyLayer() {
		MeshDefinition mesh = new MeshDefinition();
		PartDefinition root = mesh.getRoot();
		root.addOrReplaceChild("body", CubeListBuilder.create().texOffs(0, 0).addBox(-3.0F, -2.0F, -3.0F, 6.0F, 2.0F, 6.0F), PartPose.ZERO);
		root.addOrReplaceChild("cap", CubeListBuilder.create().texOffs(0, 8).addBox(-2.0F, -3.0F, -2.0F, 4.0F, 1.0F, 4.0F), PartPose.ZERO);
		CubeListBuilder arm = CubeListBuilder.create().texOffs(0, 13).addBox(-0.5F, -0.5F, -6.5F, 1.0F, 1.0F, 13.0F);
		root.addOrReplaceChild("arm_0", arm, PartPose.offsetAndRotation(0.0F, -1.0F, 0.0F, 0.0F, Mth.PI / 4, 0.0F));
		root.addOrReplaceChild("arm_1", arm, PartPose.offsetAndRotation(0.0F, -1.0F, 0.0F, 0.0F, -Mth.PI / 4, 0.0F));
		CubeListBuilder motor = CubeListBuilder.create().texOffs(24, 0).addBox(-1.0F, -1.0F, -1.0F, 2.0F, 2.0F, 2.0F);
		CubeListBuilder propeller = CubeListBuilder.create().texOffs(16, 8).addBox(-3.5F, 0.0F, -0.5F, 7.0F, 0.0F, 1.0F);
		for (int i = 0; i < 4; i++) {
			float x = (i & 1) == 0 ? ARM_REACH : -ARM_REACH;
			float z = (i & 2) == 0 ? ARM_REACH : -ARM_REACH;
			root.addOrReplaceChild("motor_" + i, motor, PartPose.offset(x, -1.5F, z));
			root.addOrReplaceChild("propeller_" + i, propeller, PartPose.offset(x, -2.6F, z));
		}
		return LayerDefinition.create(mesh, 32, 32);
	}

	public static LayerDefinition createLedLayer() {
		MeshDefinition mesh = new MeshDefinition();
		mesh.getRoot().addOrReplaceChild("led", CubeListBuilder.create().texOffs(0, 0).addBox(-1.5F, 0.0F, -1.5F, 3.0F, 2.0F, 3.0F), PartPose.ZERO);
		return LayerDefinition.create(mesh, 16, 16);
	}

	@Override
	public void setupAnim(DroneRenderState state) {
		super.setupAnim(state);
		for (int i = 0; i < 4; i++) {
			// Diagonal rotors spin the same way, neighbours the opposite way, like a real quadcopter.
			float dir = (i == 0 || i == 3) ? 1.0F : -1.0F;
			this.propellers[i].yRot = dir * state.ageInTicks * 1.7F + i;
		}
	}
}
