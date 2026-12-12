package com.newtube.mobile.voice;

import android.content.Context;
import androidx.media3.common.C;
import androidx.media3.common.audio.BaseAudioProcessor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Tap before audio effects. Captures decoded PCM for either continuous Live native-audio dubbing
 * or Classic chunk translation, and smoothly ducks original speech while dubbed audio plays.
 */
public final class VoiceProcessor extends BaseAudioProcessor {
    private static final float DUCK_GAIN = 0.12f;
    private static final float RAMP_STEP = 0.0015f; // smooth ~13ms fade at 48kHz, prevents clicks

    private final Context owner;
    private final boolean capture;
    private VoiceTranslation.Session last;
    private VoicePcm classicPcm;
    private VoiceStreamPcm livePcm;
    private float duckGain = 1.0f;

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
        // the active translation session so playback keeps translating for the whole video.
        if (classicPcm != null) classicPcm.reset();
        if (livePcm != null) livePcm.reset();
    }

    @Override protected void onReset() {
        if (classicPcm != null) classicPcm.reset();
        if (livePcm != null) livePcm.reset();
        classicPcm = null;
        livePcm = null;
        last = null;
        duckGain = 1.0f;
    }

    @Override protected void onQueueEndOfStream() {
        if (last != null && last.active && !last.buffering && !last.paused) {
            if (livePcm != null) livePcm.finish();
            if (classicPcm != null) classicPcm.finish();
        }
    }

    @Override public void queueInput(ByteBuffer input) {
        int inputPosition = input.position();
        int inputLimit = input.limit();
        int inputSize = input.remaining();
        if (inputSize == 0) return;

        VoiceTranslation.Session session = VoiceTranslation.session(owner);
        if (session != last) {
            last = session;
            classicPcm = null;
            livePcm = null;
            if (session != null) {
                boolean isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
                if (session.isLiveMode()) {
                    livePcm = new VoiceStreamPcm(inputAudioFormat.sampleRate,
                            inputAudioFormat.channelCount, isFloat, session.liveStreamListener());
                } else {
                    classicPcm = new VoicePcm(inputAudioFormat.sampleRate,
                            inputAudioFormat.channelCount, isFloat, session::offer);
                }
            }
        }
        if (session != null && !session.buffering && !session.paused) {
            if (livePcm != null) {
                session.captured = true;
                livePcm.accept(input);
            } else if (classicPcm != null) {
                session.captured = true;
                classicPcm.accept(input);
            }
        }

        float targetGain = (session != null && session.isSpeaking()) ? DUCK_GAIN : 1.0f;
        boolean needsDucking = targetGain < 0.999f || duckGain < 0.999f;

        ByteBuffer output = replaceOutputBuffer(inputSize).order(ByteOrder.LITTLE_ENDIAN);
        // BaseAudioProcessor may reuse the upstream buffer as its output buffer.
        // Handle that case in place: ByteBuffer.put(input) rejects self-copy.
        if (output == input) {
            input.limit(inputLimit);
            input.position(inputPosition);
            if (needsDucking) {
                input.order(ByteOrder.LITTLE_ENDIAN);
                if (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT) {
                    for (int i = inputPosition; i + 4 <= inputLimit; i += 4) {
                        duckGain = stepGain(duckGain, targetGain);
                        input.putFloat(i, input.getFloat(i) * duckGain);
                    }
                } else {
                    for (int i = inputPosition; i + 2 <= inputLimit; i += 2) {
                        duckGain = stepGain(duckGain, targetGain);
                        input.putShort(i, (short) (input.getShort(i) * duckGain));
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
        if (!needsDucking) {
            output.put(input);
        } else {
            input.order(ByteOrder.LITTLE_ENDIAN);
            if (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT) {
                while (input.remaining() >= 4) {
                    duckGain = stepGain(duckGain, targetGain);
                    output.putFloat(input.getFloat() * duckGain);
                }
            } else {
                while (input.remaining() >= 2) {
                    duckGain = stepGain(duckGain, targetGain);
                    output.putShort((short) (input.getShort() * duckGain));
                }
            }
            // Media3 normally supplies complete frames; consume any partial tail unchanged.
            output.put(input);
        }
        output.flip();
    }

    private static float stepGain(float current, float target) {
        if (current < target) return Math.min(target, current + RAMP_STEP);
        if (current > target) return Math.max(target, current - RAMP_STEP);
        return target;
    }
}
