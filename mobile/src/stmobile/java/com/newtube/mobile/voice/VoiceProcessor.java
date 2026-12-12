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
        if (pcm != null) pcm.reset();
        pcm = null;
        if (last != null && last.active) last.fail("El audio ha cambiado; vuelve a activar la traducción.");
        last = null;
    }

    @Override protected void onReset() { onFlush(); }

    @Override protected void onQueueEndOfStream() {
        if (pcm != null && last != null && last.active) pcm.finish();
    }

    @Override public void queueInput(ByteBuffer input) {
        VoiceTranslation.Session session = VoiceTranslation.session(owner);
        if (session != last) {
            last = session;
            pcm = session == null ? null : new VoicePcm(inputAudioFormat.sampleRate,
                    inputAudioFormat.channelCount, inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT,
                    session::offer);
        }
        if (pcm != null) {
            session.captured = true;
            pcm.accept(input);
        }
        ByteBuffer output = replaceOutputBuffer(input.remaining()).order(ByteOrder.LITTLE_ENDIAN);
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
