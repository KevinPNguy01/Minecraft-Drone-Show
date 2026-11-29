package com.droneshow.mixin.client;

import com.droneshow.client.show.ShowMusic;
import com.droneshow.client.show.SkippedAudioStream;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.AudioStream;
import net.minecraft.client.sounds.SoundBufferLibrary;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Starts a show's music partway through when the show is: after a skip, or for someone who joins mid-show. */
@Mixin(SoundEngine.class)
abstract class SoundEngineMixin {
	@WrapOperation(method = "play", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/sounds/SoundBufferLibrary;getStream(Lnet/minecraft/resources/Identifier;Z)Ljava/util/concurrent/CompletableFuture;"))
	private CompletableFuture<AudioStream> droneshow$startPartway(SoundBufferLibrary library, Identifier location, boolean looping,
																   Operation<CompletableFuture<AudioStream>> original, SoundInstance instance) {
		CompletableFuture<AudioStream> stream = original.call(library, location, looping);
		if (instance instanceof ShowMusic music && music.startSeconds() > 0) {
			// Runs on the loading thread, like opening the song does.
			return stream.thenApply(s -> {
				try {
					return new SkippedAudioStream(s, music.startSeconds());
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
			});
		}
		return stream;
	}
}
