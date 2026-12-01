package com.droneshow.client.render;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Tells which drones are seen through something like water or stained glass. Minecraft draws such blocks in between
 * two groups of halos: what's behind them has to be drawn before them, and what's in front of them after.
 */
final class SeeThrough {
	/** Looked for this many blocks around the camera: windows and the water it's in, not a lake far away. */
	private static final int RADIUS = 8;
	private static final int SIZE = 2 * RADIUS + 1;
	private static final int REFRESH_TICKS = 5;
	private static final double STEP = 0.5;

	/** How high each block around the camera is filled, from 0 for blocks that aren't see-through. */
	private final float[] filled = new float[SIZE * SIZE * SIZE];
	private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
	private @Nullable ClientLevel level;
	private Vec3 camera = Vec3.ZERO;
	private int minX, minY, minZ;
	private long refreshed;
	private boolean any;

	void update(ClientLevel level, Vec3 camera) {
		this.camera = camera;
		int x = Mth.floor(camera.x) - RADIUS, y = Mth.floor(camera.y) - RADIUS, z = Mth.floor(camera.z) - RADIUS;
		long age = level.getGameTime() - this.refreshed;
		if (level == this.level && x == this.minX && y == this.minY && z == this.minZ && age >= 0 && age < REFRESH_TICKS) {
			return;
		}
		this.level = level;
		this.minX = x;
		this.minY = y;
		this.minZ = z;
		this.refreshed = level.getGameTime();
		this.any = false;
		BlockStateModelSet blocks = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
		int i = 0;
		for (int dy = 0; dy < SIZE; dy++) {
			for (int dz = 0; dz < SIZE; dz++) {
				for (int dx = 0; dx < SIZE; dx++) {
					this.pos.set(x + dx, y + dy, z + dz);
					BlockState state = level.getBlockState(this.pos);
					float height = 0;
					if (!state.isAir()) {
						height = blocks.get(state).hasMaterialFlag(BakedQuad.FLAG_TRANSLUCENT) ? 1 : fluidHeight(level, state.getFluidState());
					}
					this.filled[i++] = height;
					this.any |= height > 0;
				}
			}
		}
	}

	/** Whether the point this far from the camera is under water, or behind something see-through near the camera. */
	boolean hides(ClientLevel level, double dx, double dy, double dz, double distance) {
		double height = this.camera.y + dy;
		this.pos.set(Mth.floor(this.camera.x + dx), Mth.floor(height), Mth.floor(this.camera.z + dz));
		if (height < this.pos.getY() + fluidHeight(level, level.getFluidState(this.pos))) {
			return true;
		}
		if (!this.any) {
			return false;
		}
		double end = Math.min(distance, RADIUS) / distance, step = STEP / distance;
		for (double t = 0; t < end; t += step) {
			double x = this.camera.x + dx * t - this.minX, y = this.camera.y + dy * t - this.minY, z = this.camera.z + dz * t - this.minZ;
			float filled = this.filled[((int) y * SIZE + (int) z) * SIZE + (int) x];
			if (filled > 0 && y - (int) y < filled) {
				return true;
			}
		}
		return false;
	}

	/** How high the block {@link #pos} is filled with a see-through fluid. */
	private float fluidHeight(ClientLevel level, FluidState fluid) {
		if (fluid.isEmpty()) {
			return 0;
		}
		boolean translucent = Minecraft.getInstance().getModelManager().getFluidStateModelSet().get(fluid).layer() == ChunkSectionLayer.TRANSLUCENT;
		return translucent ? fluid.getHeight(level, this.pos) : 0;
	}
}
