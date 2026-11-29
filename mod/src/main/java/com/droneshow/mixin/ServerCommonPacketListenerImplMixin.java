package com.droneshow.mixin;

import com.droneshow.command.PlaybackButtons;
import net.minecraft.network.protocol.common.ServerboundCustomClickActionPacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Lets the playback buttons in chat work without the "this command requires elevated permissions" prompt: they send
 * a click (which Minecraft passes to the server without asking) instead of running a command from chat.
 */
@Mixin(ServerCommonPacketListenerImpl.class)
abstract class ServerCommonPacketListenerImplMixin {
	@Inject(method = "handleCustomClickAction", at = @At("TAIL"))
	private void droneshow$playbackButton(ServerboundCustomClickActionPacket packet, CallbackInfo ci) {
		// By the tail the packet is being handled on the server thread.
		if ((Object) this instanceof ServerGamePacketListenerImpl game) {
			PlaybackButtons.clicked(game.player, packet.id());
		}
	}
}
