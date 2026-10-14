package com.droneshow.client.render;

import net.minecraft.client.renderer.entity.state.EntityRenderState;

public class DroneRenderState extends EntityRenderState {
	/** LED color as 0xRRGGBB. */
	public int color;
	public boolean lit;
}
