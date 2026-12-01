package com.droneshow.client;

import com.droneshow.client.render.DroneModel;
import com.droneshow.client.render.DroneShowRenderer;
import com.droneshow.client.show.ClientShows;
import com.droneshow.client.show.DroneBuzz;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.rendering.v1.ModelLayerRegistry;

public class DroneShowClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		ModelLayerRegistry.registerModelLayer(DroneModel.LAYER, DroneModel::createBodyLayer);
		ModelLayerRegistry.registerModelLayer(DroneModel.LED_LAYER, DroneModel::createLedLayer);
		DroneBuzz.load();
		ClientShows.register();
		DroneShowRenderer.register();
	}
}
