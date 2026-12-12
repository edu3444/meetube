package com.newtube.mobile.voice;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Continuous 16 kHz mono PCM16 streamer with whisper-sensitive phrase pacing.
 * Emits 200 ms frames and clean activity boundaries so continuous video speech
 * (including soft whispers and non-stop narration) streams smoothly to Live APIs.
 */
public final class VoiceStreamPcm {
    public static final int RATE = 16000;
    public static final int FRAME_MS = 200;
    public static final int FRAME_SAMPLES = RATE * FRAME_MS / 1000; // 3200 samples
    public static final int FRAME_BYTES = FRAME_SAMPLES * 2;        // 6400 bytes

    // Very low threshold so soft whispers and ASMR speech are never dropped as silence.
    private static final int SPEECH_THRESHOLD = 14;
    private static final int MIN_TURN_FRAMES = 7;   // 1.4 s before closing on micro-pause
    private static final int PAUSE_FRAMES = 2;      // 0.4 s low energy ends a phrase cleanly
    private static final int MAX_TURN_FRAMES = 18;  // 3.6 s max continuous window so fast talkers stay live

    public interface Listener {
        void onTurnStart();
        void onAudioFrame(byte[] pcm16k, int avgAbs);
        void onTurnEnd();
    }

    private final int inputRate, channels;
    private final boolean floats;
    private final Listener listener;
    private final byte[] frame = new byte[FRAME_BYTES];
    private byte[] preroll;
    private int prerollAvg;
    private int size, phase;
    private long energy;

    private boolean inTurn;
    private int turnFrames;
    private int quietFrames;

    public VoiceStreamPcm(int inputRate, int channels, boolean floats, Listener listener) {
        if (inputRate < RATE || channels < 1 || channels > 8 || listener == null) {
            throw new IllegalArgumentException("Unsupported PCM format");
        }
        this.inputRate = inputRate;
        this.channels = channels;
        this.floats = floats;
        this.listener = listener;
    }

    public void reset() {
        size = 0;
        phase = 0;
        energy = 0;
        preroll = null;
        prerollAvg = 0;
        inTurn = false;
        turnFrames = 0;
        quietFrames = 0;
    }

    public void finish() {
        if (size > 0) {
            int samples = size / 2;
            int avg = samples > 0 ? (int) (energy / samples) : 0;
            if (inTurn || avg >= SPEECH_THRESHOLD) {
                byte[] tail = new byte[size];
                System.arraycopy(frame, 0, tail, 0, size);
                if (!inTurn) {
                    inTurn = true;
                    listener.onTurnStart();
                    if (preroll != null) {
                        listener.onAudioFrame(preroll, prerollAvg);
                        preroll = null;
                    }
                }
                listener.onAudioFrame(tail, avg);
            }
        }
        if (inTurn) {
            inTurn = false;
            listener.onTurnEnd();
        }
        reset();
    }

    public void accept(ByteBuffer source) {
        ByteBuffer data = source.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int frameBytes = channels * (floats ? 4 : 2);
        while (data.remaining() >= frameBytes) {
            double sum = 0;
            for (int c = 0; c < channels; c++) {
                double sample = floats ? data.getFloat() * 32768.0 : data.getShort();
                sum += Double.isFinite(sample) ? sample : 0;
            }
            phase += RATE;
            if (phase < inputRate) continue;
            phase -= inputRate;
            int sample = (int) Math.max(-32768, Math.min(32767, Math.round(sum / channels)));
            frame[size++] = (byte) sample;
            frame[size++] = (byte) (sample >> 8);
            energy += Math.abs(sample);
            if (size == FRAME_BYTES) {
                int avg = (int) (energy / FRAME_SAMPLES);
                byte[] copy = new byte[FRAME_BYTES];
                System.arraycopy(frame, 0, copy, 0, FRAME_BYTES);
                size = 0;
                energy = 0;
                handleFrame(copy, avg);
            }
        }
    }

    private void handleFrame(byte[] pcm, int avg) {
        boolean audible = avg >= SPEECH_THRESHOLD;
        if (!inTurn) {
            if (!audible) {
                // Keep 200 ms preroll so the soft onset of a whisper is never clipped.
                preroll = pcm;
                prerollAvg = avg;
                return;
            }
            inTurn = true;
            turnFrames = 0;
            quietFrames = 0;
            listener.onTurnStart();
            if (preroll != null) {
                listener.onAudioFrame(preroll, prerollAvg);
                preroll = null;
            }
        }
        listener.onAudioFrame(pcm, avg);
        turnFrames++;
        if (audible) {
            quietFrames = 0;
        } else {
            quietFrames++;
        }
        boolean naturalPause = turnFrames >= MIN_TURN_FRAMES && quietFrames >= PAUSE_FRAMES;
        boolean windowFull = turnFrames >= MAX_TURN_FRAMES;
        if (naturalPause || windowFull) {
            inTurn = false;
            turnFrames = 0;
            quietFrames = 0;
            listener.onTurnEnd();
        }
    }
}
