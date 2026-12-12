package com.newtube.mobile.voice;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.SystemClock;
import android.util.Log;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Gapless streaming PCM16 player (default 24 kHz mono) for expressive native AI voice output.
 * Uses a bounded queue so long videos stay tightly synchronized without accumulating lag.
 */
final class VoiceAudioPlayer {
    private static final String TAG = "VoiceTranslation";
    private static final int DEFAULT_RATE = 24000;
    private static final int MAX_QUEUED_CHUNKS = 240; // ~10s ceiling at ~40ms chunks
    private static final long SPEAKING_TAIL_MS = 380L;

    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(MAX_QUEUED_CHUNKS);
    private final Object trackLock = new Object();
    private AudioTrack track;
    private int currentRate;
    private Thread writerThread;
    private volatile boolean closed;
    private volatile boolean paused;
    private volatile long lastAudioMs;
    private volatile boolean writing;

    VoiceAudioPlayer() {
        writerThread = new Thread(this::drainLoop, "voice-audio-player");
        writerThread.setDaemon(true);
        writerThread.start();
    }

    void enqueue(byte[] pcm, int sampleRate) {
        if (closed || pcm == null || pcm.length == 0) return;
        int rate = sampleRate >= 8000 && sampleRate <= 48000 ? sampleRate : DEFAULT_RATE;
        ensureTrack(rate);
        while (!queue.offer(pcm)) {
            queue.poll(); // drop oldest chunk to keep dubbing caught up
        }
        lastAudioMs = SystemClock.elapsedRealtime();
    }

    boolean isSpeaking() {
        if (closed || paused) return false;
        if (writing || !queue.isEmpty()) return true;
        long last = lastAudioMs;
        return last > 0 && (SystemClock.elapsedRealtime() - last) < SPEAKING_TAIL_MS;
    }

    void pause() {
        paused = true;
        synchronized (trackLock) {
            if (track != null && track.getState() == AudioTrack.STATE_INITIALIZED) {
                try { track.pause(); } catch (Throwable ignored) {}
            }
        }
    }

    void resume() {
        if (closed) return;
        paused = false;
        synchronized (trackLock) {
            if (track != null && track.getState() == AudioTrack.STATE_INITIALIZED) {
                try { track.play(); } catch (Throwable ignored) {}
            }
        }
    }

    void flush() {
        queue.clear();
        lastAudioMs = 0L;
        synchronized (trackLock) {
            if (track != null && track.getState() == AudioTrack.STATE_INITIALIZED) {
                try {
                    track.pause();
                    track.flush();
                    if (!paused) track.play();
                } catch (Throwable ignored) {}
            }
        }
    }

    void close() {
        closed = true;
        queue.clear();
        lastAudioMs = 0L;
        Thread t = writerThread;
        if (t != null) t.interrupt();
        synchronized (trackLock) {
            if (track != null) {
                try { track.pause(); } catch (Throwable ignored) {}
                try { track.flush(); } catch (Throwable ignored) {}
                try { track.release(); } catch (Throwable ignored) {}
                track = null;
            }
        }
    }

    private void ensureTrack(int sampleRate) {
        synchronized (trackLock) {
            if (closed) return;
            if (track != null && currentRate == sampleRate) return;
            if (track != null) {
                try { track.stop(); } catch (Throwable ignored) {}
                try { track.release(); } catch (Throwable ignored) {}
                track = null;
            }
            int minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf * 3, sampleRate * 2 / 4); // >= 250ms buffer
            AudioTrack built = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            if (built.getState() == AudioTrack.STATE_INITIALIZED) {
                track = built;
                currentRate = sampleRate;
                if (!paused) built.play();
                Log.i(TAG, "AudioTrack initialized: rate=" + sampleRate + " buf=" + bufSize);
            } else {
                built.release();
                Log.e(TAG, "AudioTrack failed to initialize for rate=" + sampleRate);
            }
        }
    }

    private void drainLoop() {
        while (!closed) {
            try {
                if (paused) {
                    Thread.sleep(50);
                    continue;
                }
                byte[] chunk = queue.poll(150, TimeUnit.MILLISECONDS);
                if (chunk == null || paused || closed) continue;
                AudioTrack activeTrack;
                synchronized (trackLock) {
                    activeTrack = track;
                    if (activeTrack != null && activeTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING && !paused) {
                        try { activeTrack.play(); } catch (Throwable ignored) {}
                    }
                }
                if (activeTrack == null) continue;
                writing = true;
                try {
                    int offset = 0;
                    while (offset < chunk.length && !closed && !paused) {
                        int written = activeTrack.write(chunk, offset, chunk.length - offset, AudioTrack.WRITE_BLOCKING);
                        if (written <= 0) break;
                        offset += written;
                        lastAudioMs = SystemClock.elapsedRealtime();
                    }
                } finally {
                    writing = false;
                }
            } catch (InterruptedException ignored) {
                if (closed) break;
            } catch (Throwable error) {
                Log.w(TAG, "AudioTrack drain error: " + error.getClass().getSimpleName());
            }
        }
    }
}
