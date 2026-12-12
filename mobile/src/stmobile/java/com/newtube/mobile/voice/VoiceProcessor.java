package com.newtube.mobile.voice;

import android.content.Context;
import androidx.media3.common.C;
import androidx.media3.common.audio.BaseAudioProcessor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Tap before effects. Original sound is ducked only while translated speech is audible. */
public final class VoiceProcessor extends BaseAudioProcessor {
    private final Context owner;
    private final boolean capture;
    private VoiceTranslation.Session last;
    private VoicePcm pcm;

    public VoiceProcessor(Context owner, boolean capture) { this.owner = owner; this.capture = capture; }

    @Override protected AudioFormat onConfigure(AudioFormat format) {
        if (!capture || format.sampleRate < 16000 || format.channelCount < 1 || format.channelCount > 8
                || (format.encoding != C.ENCODING_PCM_16BIT && format.encoding != C.ENCODING_PCM_FLOAT)) {
            return AudioFormat.NOT_SET;
        }
        return format;
    }

    @Override protected void onFlush() {
        // Media3 flushes on routine seek/speed/adaptive events: discard partial PCM without killing
        // the active translation session so playback keeps translating seamlessly.
        if (pcm != null) pcm.reset();
    }

    @Override protected void onReset() {
        if (pcm != null) pcm.reset();
        pcm = null;
        last = null;
    }

    @Override protected void onQueueEndOfStream() {
        if (pcm != null && last != null && last.active && !last.buffering) pcm.finish();
    }

    @Override public void queueInput(ByteBuffer input) {
        int inputPosition = input.position();
        int inputLimit = input.limit();
        int inputSize = input.remaining();
        if (inputSize == 0) return;
        VoiceTranslation.Session session = VoiceTranslation.session(owner);
        if (session != last) {
            last = session;
            pcm = session == null ? null : new VoicePcm(inputAudioFormat.sampleRate,
                    inputAudioFormat.channelCount, inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT,
                    session::offer);
        }
        if (pcm != null && session != null && !session.buffering) {
            session.captured = true;
            pcm.accept(input);
        }
        ByteBuffer output = replaceOutputBuffer(inputSize).order(ByteOrder.LITTLE_ENDIAN);
        // BaseAudioProcessor may reuse the upstream buffer as its output buffer.
        // Handle that case in place: ByteBuffer.put(input) rejects self-copy.
        if (output == input) {
            input.limit(inputLimit);
            input.position(inputPosition);
            if (session != null && session.speaking) {
                input.order(ByteOrder.LITTLE_ENDIAN);
                if (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT) {
                    for (int i = inputPosition; i + 4 <= inputLimit; i += 4) {
                        input.putFloat(i, input.getFloat(i) * .15f);
                    }
                } else {
                    for (int i = inputPosition; i + 2 <= inputLimit; i += 2) {
                        input.putShort(i, (short) (input.getShort(i) * .15f));
                    }
                }
            }
            // The input can start at a non-zero position. Compact the valid region to offset 0
            // so the downstream sink receives exactly input.remaining() bytes, as required by
            // AudioProcessor, instead of a prefix of stale data.
            input.position(inputPosition);
            input.compact();
            output.flip();
            return;
        }
        if (session == null || !session.speaking) {
            output.put(input);
        } else {
            input.order(ByteOrder.LITTLE_ENDIAN);
            if (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT) {
                while (input.remaining() >= 4) output.putFloat(input.getFloat() * .15f);
            } else {
                while (input.remaining() >= 2) output.putShort((short) (input.getShort() * .15f));
            }
            // Media3 normally supplies complete frames; consume any partial tail unchanged.
            output.put(input);
        }
        output.flip();
    }
}
