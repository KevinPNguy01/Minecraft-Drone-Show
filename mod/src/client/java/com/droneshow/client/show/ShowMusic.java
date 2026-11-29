package com.droneshow.client.show;

import com.droneshow.mixin.client.SoundEngineAccessor;
import com.droneshow.mixin.client.SoundManagerAccessor;
import com.mojang.blaze3d.audio.Channel;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.ChannelAccess;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;

/**
 * A show's music disc, heard the same wherever the listener is (a jukebox would fade out long before a show 150 blocks
 * away). It plays on the Jukebox/Note Blocks volume slider, follows the show's pauses and jumps, and fades out when
 * the show stops instead of cutting off.
 */
public final class ShowMusic extends AbstractTickableSoundInstance {
	private final double startSeconds;
	private int fadeTicks;
	private int fade = -1;
	private boolean paused;

	/** The song {@code sound}, started {@code startSeconds} in (see SoundEngineMixin). */
	ShowMusic(Identifier sound, double startSeconds) {
		super(SoundEvent.createVariableRangeEvent(sound), SoundSource.RECORDS, SoundInstance.createUnseededRandom());
		this.relative = true;
		this.attenuation = SoundInstance.Attenuation.NONE;
		this.looping = false;
		this.startSeconds = Math.max(0, startSeconds);
	}

	public double startSeconds() {
		return this.startSeconds;
	}

	void fadeOut(int ticks) {
		if (this.fade < 0) {
			this.fadeTicks = Math.max(1, ticks);
			this.fade = this.fadeTicks;
		}
	}

	boolean paused() {
		return this.paused;
	}

	void setPaused(boolean paused) {
		if (paused != this.paused) {
			this.paused = paused;
			this.onChannel(paused ? Channel::pause : Channel::unpause);
		}
	}

	private void onChannel(java.util.function.Consumer<Channel> action) {
		var engine = ((SoundManagerAccessor) Minecraft.getInstance().getSoundManager()).droneshow$soundEngine();
		ChannelAccess.ChannelHandle handle = ((SoundEngineAccessor) engine).droneshow$instanceToChannel().get(this);
		if (handle != null) {
			handle.execute(action);
		}
	}

	@Override
	public void tick() {
		if (this.paused) {
			// Closing the game menu resumes every sound; a paused show keeps its music paused.
			this.onChannel(Channel::pause);
		}
		if (this.fade >= 0) {
			this.volume = this.fade / (float) this.fadeTicks;
			if (this.fade-- == 0) {
				this.stop();
			}
		}
	}
}
