package com.droneshow.client.show;

import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;

/**
 * A show's music disc, heard the same wherever the listener is (a jukebox would fade out long before a show 150 blocks
 * away). It plays on the Jukebox/Note Blocks volume slider and fades out when the show stops instead of cutting off.
 */
final class ShowMusic extends AbstractTickableSoundInstance {
	private static final int FADE_TICKS = 40;
	private int fade = -1;

	ShowMusic(Identifier sound) {
		super(SoundEvent.createVariableRangeEvent(sound), SoundSource.RECORDS, SoundInstance.createUnseededRandom());
		this.relative = true;
		this.attenuation = SoundInstance.Attenuation.NONE;
		this.looping = false;
	}

	void fadeOut() {
		if (this.fade < 0) {
			this.fade = FADE_TICKS;
		}
	}

	@Override
	public void tick() {
		if (this.fade >= 0) {
			this.volume = this.fade / (float) FADE_TICKS;
			if (this.fade-- == 0) {
				this.stop();
			}
		}
	}
}
