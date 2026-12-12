package com.newtube.mobile.voice;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Consumer;

/** Bounded mono PCM16/WAV collector. Consumes duplicates, never the player's buffer. */
public final class VoicePcm {
    private static final int RATE = 16000;
    private final int inputRate, channels;
    private final boolean floats;
    private final Consumer<byte[]> output;
    private final byte[] pcm = new byte[RATE * 6 * 2];
    private int size, phase;
    private long energy;

    public VoicePcm(int inputRate, int channels, boolean floats, Consumer<byte[]> output) {
        if (inputRate < RATE || channels < 1 || channels > 8) {
            throw new IllegalArgumentException("Unsupported PCM format");
        }
        this.inputRate = inputRate;
        this.channels = channels;
        this.floats = floats;
        this.output = output;
    }

    public void reset() { size = 0; phase = 0; energy = 0; }

    public void finish() {
        if (size > 0 && energy / (size / 2) > 14) output.accept(wav());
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
            pcm[size++] = (byte) sample;
            pcm[size++] = (byte) (sample >> 8);
            energy += Math.abs(sample);
            if (size == pcm.length) {
                // Low threshold so quiet whispers are still captured, while digital silence is skipped.
                if (energy / (size / 2) > 14) output.accept(wav());
                size = 0;
                energy = 0;
            }
        }
    }

    private byte[] wav() {
        ByteBuffer out = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN);
        out.put(new byte[] {'R','I','F','F'}).putInt(36 + size);
        out.put(new byte[] {'W','A','V','E','f','m','t',' '}).putInt(16);
        out.putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * 2);
        out.putShort((short) 2).putShort((short) 16);
        out.put(new byte[] {'d','a','t','a'}).putInt(size).put(pcm, 0, size);
        return out.array();
    }
}
