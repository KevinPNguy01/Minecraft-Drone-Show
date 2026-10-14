package com.droneshow.client;

import com.droneshow.DroneShowMod;
import com.droneshow.client.render.DroneModel;
import com.droneshow.client.render.DroneRenderer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.ModelLayerRegistry;

public class DroneShowClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		ModelLayerRegistry.registerModelLayer(DroneModel.LAYER, DroneModel::createBodyLayer);
		ModelLayerRegistry.registerModelLayer(DroneModel.LED_LAYER, DroneModel::createLedLayer);
		EntityRendererRegistry.register(DroneShowMod.DRONE, DroneRenderer::new);
	}
}
