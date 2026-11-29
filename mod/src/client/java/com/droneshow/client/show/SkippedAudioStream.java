package com.droneshow.client.show;

import java.io.IOException;
import java.nio.ByteBuffer;
import javax.sound.sampled.AudioFormat;
import net.minecraft.client.sounds.AudioStream;
import org.jspecify.annotations.Nullable;

/**
 * A song started partway through: Minecraft can only play a song from its start, so this decodes and drops the
 * first {@code seconds} (on the loading thread, before the song reaches the sound engine) and plays the rest.
 */
public final class SkippedAudioStream implements AudioStream {
	private final AudioStream in;
	/** What's left of the chunk the skip ended in, played first. */
	private @Nullable ByteBuffer pending;

	public SkippedAudioStream(AudioStream in, double seconds) throws IOException {
		this.in = in;
		AudioFormat format = in.getFormat();
		int frame = Math.max(1, format.getChannels() * format.getSampleSizeInBits() / 8);
		long skip = (long) (seconds * format.getSampleRate()) * frame;
		while (skip > 0) {
			ByteBuffer chunk = in.read(1 << 16);
			if (!chunk.hasRemaining()) {
				return;  // the song is shorter than that
			}
			if (chunk.remaining() > skip) {
				chunk.position(chunk.position() + (int) skip);
				this.pending = chunk;
				return;
			}
			skip -= chunk.remaining();
		}
	}

	@Override
	public AudioFormat getFormat() {
		return this.in.getFormat();
	}

	@Override
	public ByteBuffer read(int expectedSize) throws IOException {
		if (this.pending != null) {
			ByteBuffer chunk = this.pending;
			this.pending = null;
			return chunk;
		}
		return this.in.read(expectedSize);
	}

	@Override
	public void close() throws IOException {
		this.in.close();
	}
}
