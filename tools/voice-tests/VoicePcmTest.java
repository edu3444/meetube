package com.newtube.mobile.voice;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

public final class VoicePcmTest {
    public static void main(String[] args) {
        List<byte[]> chunks = new ArrayList<>();
        VoicePcm pcm = new VoicePcm(16000, 2, false, chunks::add);
        ByteBuffer input = ByteBuffer.allocate(16000 * 6 * 4).order(ByteOrder.LITTLE_ENDIAN);
        while (input.hasRemaining()) input.putShort((short) 1000).putShort((short) 3000);
        input.flip();
        pcm.accept(input);
        check(chunks.size() == 1, "one six-second chunk");
        byte[] wav = chunks.get(0);
        check(wav.length == 44 + 16000 * 6 * 2, "WAV size");
        ByteBuffer header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        check(header.getInt(24) == 16000, "sample rate");
        check(header.getShort(22) == 1, "mono");
        check(header.getShort(44) == 2000, "stereo averaged correctly");
        chunks.clear();
        pcm = new VoicePcm(48000, 1, true, chunks::add);
        input = ByteBuffer.allocate(48000 * 6 * 4).order(ByteOrder.LITTLE_ENDIAN);
        while (input.hasRemaining()) input.putFloat(.5f);
        input.flip(); pcm.accept(input);
        check(chunks.size() == 1, "48kHz resampled");
        check(ByteBuffer.wrap(chunks.get(0)).order(ByteOrder.LITTLE_ENDIAN).getShort(44) == 16384,
                "float converted to PCM16");
        chunks.clear();
        pcm = new VoicePcm(44100, 1, false, chunks::add);
        input = ByteBuffer.allocate(44100 * 6 * 2).order(ByteOrder.LITTLE_ENDIAN);
        while (input.hasRemaining()) input.putShort((short) 1000);
        input.flip(); pcm.accept(input);
        check(chunks.size() == 1, "44.1kHz resampled without drift");
        chunks.clear();
        pcm = new VoicePcm(16000, 1, false, chunks::add);
        pcm.accept(ByteBuffer.allocate(16000 * 6 * 2));
        check(chunks.isEmpty(), "silent chunk not uploaded");
        input = ByteBuffer.allocate(16000 * 3 * 2).order(ByteOrder.LITTLE_ENDIAN);
        while (input.hasRemaining()) input.putShort((short) 2000);
        input.flip(); pcm.accept(input.duplicate()); pcm.reset(); pcm.accept(input.duplicate());
        check(chunks.isEmpty(), "reset clears pre-seek audio");
        pcm.accept(input.duplicate());
        check(chunks.size() == 1, "capture resumes after reset");
        chunks.clear();
        pcm.accept(input.duplicate());
        pcm.finish();
        check(chunks.size() == 1 && chunks.get(0).length == 44 + 16000 * 3 * 2,
                "final partial segment is not lost");
        pcm.finish();
        check(chunks.size() == 1, "end-of-stream emits once");

        // Verify continuous VoiceStreamPcm captures whispers (amplitude 25) and paces turns.
        List<String> streamEvents = new ArrayList<>();
        VoiceStreamPcm stream = new VoiceStreamPcm(16000, 1, false, new VoiceStreamPcm.Listener() {
            @Override public void onTurnStart() { streamEvents.add("START"); }
            @Override public void onAudioFrame(byte[] pcm16k, int avgAbs) {
                check(pcm16k.length <= VoiceStreamPcm.FRAME_BYTES, "bounded 200ms frame");
                streamEvents.add("FRAME");
            }
            @Override public void onTurnEnd() { streamEvents.add("END"); }
        });
        stream.accept(ByteBuffer.allocate(16000 * 1 * 2));
        check(streamEvents.isEmpty(), "silence does not trigger stream turn");
        ByteBuffer whisper = ByteBuffer.allocate(16000 * 4 * 2).order(ByteOrder.LITTLE_ENDIAN);
        while (whisper.hasRemaining()) whisper.putShort((short) 25);
        whisper.flip();
        stream.accept(whisper);
        check(streamEvents.contains("START"), "whisper starts live turn");
        check(streamEvents.contains("END"), "continuous speech auto-closes window without stalling");

        System.out.println("VoicePcmTest: all checks passed");
    }
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
