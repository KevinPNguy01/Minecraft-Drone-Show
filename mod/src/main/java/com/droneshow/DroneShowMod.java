package com.droneshow;

import com.droneshow.command.DroneShowCommand;
import com.droneshow.entity.DroneEntity;
import com.droneshow.show.ShowLibrary;
import com.droneshow.show.ShowPlayer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DroneShowMod implements ModInitializer {
	public static final String MOD_ID = "droneshow";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static final ResourceKey<EntityType<?>> DRONE_KEY = ResourceKey.create(Registries.ENTITY_TYPE, id("drone"));
	public static final EntityType<DroneEntity> DRONE = Registry.register(
		BuiltInRegistries.ENTITY_TYPE,
		DRONE_KEY,
		EntityType.Builder.<DroneEntity>of(DroneEntity::new, MobCategory.MISC)
			.sized(0.6F, 0.3F)
			.noLootTable()
			.noSave()
			.fireImmune()
			// Shows are big: keep drones tracked far away and send a position update every tick.
			.clientTrackingRange(16)
			.updateInterval(1)
			.build(DRONE_KEY)
	);

	public static final ShowLibrary LIBRARY = new ShowLibrary(FabricLoader.getInstance().getGameDir().resolve("droneshows"));

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
	}

	@Override
	public void onInitialize() {
		LIBRARY.ensureFolder();
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> DroneShowCommand.register(dispatcher));
		ServerTickEvents.END_SERVER_TICK.register(server -> ShowPlayer.tick());
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> ShowPlayer.stopAll());
		LOGGER.info("Drone Show loaded; show folder: {}", LIBRARY.folder());
	}
}
