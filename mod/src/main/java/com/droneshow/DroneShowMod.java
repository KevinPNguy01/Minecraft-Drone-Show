package com.droneshow;

import com.droneshow.command.DroneShowCommand;
import com.droneshow.network.ShowPayloads;
import com.droneshow.show.BlenderConverter;
import com.droneshow.show.ShowLibrary;
import com.droneshow.show.ShowPlayer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DroneShowMod implements ModInitializer {
	public static final String MOD_ID = "droneshow";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	public static final ShowLibrary LIBRARY = new ShowLibrary(FabricLoader.getInstance().getGameDir().resolve("droneshows"));

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
	}

	@Override
	public void onInitialize() {
		LIBRARY.ensureFolder();
		ShowPayloads.register();
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> DroneShowCommand.register(dispatcher));
		ServerTickEvents.END_SERVER_TICK.register(server -> ShowPlayer.tick());
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> ShowPlayer.onDisconnect(handler.getPlayer()));
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			ShowPlayer.stopAll();
			BlenderConverter.stop();
		});
		LOGGER.info("Drone Show loaded; show folder: {}", LIBRARY.folder());
	}
}
