package com.newtube.mobile.voice;

import android.util.Base64;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * Continuous bidirectional audio-to-audio WebSocket client for expressive live dubbing:
 * - Gemini Live API (BidiGenerateContent, v1alpha affective dialog + v1beta fallbacks,
 *   sliding-window context compression, session resumption & seamless goAway reconnect)
 * - xAI Grok Voice Realtime API (wss://api.x.ai/v1/realtime, PCM 16kHz in / 24kHz out)
 *
 * All socket operations execute off the UI thread and safely ignore callbacks after close().
 */
final class VoiceLiveClient {
    private static final String TAG = "VoiceTranslation";
    private static final String GEMINI_WS_V1ALPHA =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent";
    private static final String GEMINI_WS_V1BETA =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";
    private static final String GROK_WS = "wss://api.x.ai/v1/realtime";

    private static final int MAX_PENDING_FRAMES = 18; // ~3.6 s preroll during reconnect
    private static final int MAX_RECONNECTS = 6;

    interface Callback {
        void onConnected(String resolvedModel);
        void onAudioOutput(byte[] pcm, int sampleRate);
        void onTurnCompleted();
        void onReconnecting(String reason);
        void onFatalError(String message);
    }

    private static final ExecutorService CLEANUP = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "voice-ws-cleanup");
        t.setDaemon(true);
        return t;
    });

    private final VoiceConfig config;
    private final Callback callback;
    private final OkHttpClient client;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voice-ws-worker");
        t.setDaemon(true);
        return t;
    });

    private final Deque<String> pendingMessages = new ArrayDeque<>();
    private WebSocket socket;
    private volatile boolean closed;
    private volatile boolean paused;
    private volatile boolean setupReady;
    private volatile String resolvedModel = "";
    private String resumptionHandle = "";
    private int geminiTier; // 0 = v1alpha+affective, 1 = v1beta+full, 2 = v1beta+minimal
    private boolean triedAutoFallback;
    private int reconnectAttempts;
    private int connectionGen;
    private boolean grokResponseInFlight;
    private boolean grokPendingCommit;
    private boolean grokHasBufferedAudio;

    VoiceLiveClient(VoiceConfig config, Callback callback) {
        this.config = config.copy();
        this.callback = callback;
        this.client = new OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket stays open indefinitely
                .pingInterval(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build();
    }

    private void post(Runnable task) {
        if (closed || executor.isShutdown()) return;
        try {
            executor.execute(task);
        } catch (RejectedExecutionException ignored) {
            // Safe when close() raced with an OkHttp WebSocket callback or audio frame.
        }
    }

    void start() {
        post(() -> connectInternal(false));
    }

    void pauseAndDisconnectIdle() {
        paused = true;
        post(() -> {
            pendingMessages.clear();
            grokHasBufferedAudio = false;
            grokPendingCommit = false;
            grokResponseInFlight = false;
            closeSocketQuietly(1000, "paused");
        });
    }

    void resumeIfNeeded() {
        paused = false;
        post(() -> {
            if (!closed && socket == null) {
                reconnectAttempts = 0;
                connectInternal(false);
            }
        });
    }

    void onSeek() {
        post(() -> {
            pendingMessages.clear();
            grokHasBufferedAudio = false;
            grokPendingCommit = false;
            if (!"Gemini".equals(config.provider) && socket != null && setupReady) {
                sendRaw("{\"type\":\"input_audio_buffer.clear\"}");
                if (grokResponseInFlight) {
                    sendRaw("{\"type\":\"response.cancel\"}");
                    grokResponseInFlight = false;
                }
            }
        });
    }

    void onTurnStart() {
        if (closed || paused) return;
        post(() -> {
            if (closed || paused) return;
            if ("Gemini".equals(config.provider)) {
                if (geminiTier < 2) {
                    enqueueOrSend("{\"realtimeInput\":{\"activityStart\":{}}}");
                }
            }
        });
    }

    void onAudioFrame(byte[] pcm16k) {
        if (closed || paused || pcm16k == null || pcm16k.length == 0) return;
        post(() -> {
            if (closed || paused) return;
            try {
                String b64 = Base64.encodeToString(pcm16k, Base64.NO_WRAP);
                if ("Gemini".equals(config.provider)) {
                    JSONObject msg = new JSONObject().put("realtimeInput",
                            new JSONObject().put("audio", new JSONObject()
                                    .put("mimeType", "audio/pcm;rate=16000")
                                    .put("data", b64)));
                    enqueueOrSend(msg.toString());
                } else {
                    JSONObject msg = new JSONObject()
                            .put("type", "input_audio_buffer.append")
                            .put("audio", b64);
                    grokHasBufferedAudio = true;
                    enqueueOrSend(msg.toString());
                }
            } catch (Exception ignored) {}
        });
    }

    void onTurnEnd() {
        if (closed || paused) return;
        post(() -> {
            if (closed || paused) return;
            if ("Gemini".equals(config.provider)) {
                if (geminiTier < 2) {
                    enqueueOrSend("{\"realtimeInput\":{\"activityEnd\":{}}}");
                }
            } else {
                if (!grokHasBufferedAudio) return;
                if (grokResponseInFlight) {
                    grokPendingCommit = true;
                } else {
                    commitGrokTurn();
                }
            }
        });
    }

    void close() {
        closed = true;
        executor.shutdownNow();
        final WebSocket ws;
        synchronized (this) {
            ws = socket;
            socket = null;
            setupReady = false;
        }
        CLEANUP.execute(() -> {
            try { if (ws != null) ws.close(1000, "stopped"); } catch (Throwable ignored) {}
            try { client.connectionPool().evictAll(); } catch (Throwable ignored) {}
            try { client.dispatcher().executorService().shutdown(); } catch (Throwable ignored) {}
        });
    }

    private void commitGrokTurn() {
        if (socket == null || !setupReady || !grokHasBufferedAudio) return;
        grokHasBufferedAudio = false;
        grokPendingCommit = false;
        grokResponseInFlight = true;
        sendRaw("{\"type\":\"input_audio_buffer.commit\"}");
        sendRaw("{\"type\":\"response.create\"}");
    }

    private void enqueueOrSend(String json) {
        if (socket != null && setupReady) {
            sendRaw(json);
            return;
        }
        while (pendingMessages.size() >= MAX_PENDING_FRAMES) {
            pendingMessages.pollFirst();
        }
        pendingMessages.addLast(json);
    }

    private void flushPending() {
        while (!pendingMessages.isEmpty() && socket != null && setupReady) {
            String next = pendingMessages.pollFirst();
            if (next != null) sendRaw(next);
        }
    }

    private void sendRaw(String json) {
        WebSocket ws = socket;
        if (ws != null) ws.send(json);
    }

    private void closeSocketQuietly(int code, String reason) {
        final WebSocket ws;
        synchronized (this) {
            ws = socket;
            socket = null;
            setupReady = false;
        }
        if (ws != null) {
            CLEANUP.execute(() -> {
                try { ws.close(code, reason); } catch (Throwable ignored) {}
            });
        }
    }

    private void connectInternal(boolean isReconnect) {
        if (closed || paused) return;
        closeSocketQuietly(1000, "reconnect");
        final int gen = ++connectionGen;
        setupReady = false;
        grokResponseInFlight = false;
        grokPendingCommit = false;
        grokHasBufferedAudio = false;

        try {
            if ("Gemini".equals(config.provider)) {
                if (resolvedModel.isEmpty()) {
                    if (VoiceConfig.AUTO_MODEL.equals(config.geminiLiveModel) || config.geminiLiveModel.trim().isEmpty()) {
                        VoiceProvider discovery = new VoiceProvider(config);
                        try {
                            resolvedModel = discovery.resolveBestGeminiLiveModel();
                        } finally {
                            discovery.close();
                        }
                    } else {
                        resolvedModel = config.geminiLiveModel.trim();
                    }
                }
                if (!resolvedModel.matches("[A-Za-z0-9._-]+")) {
                    callback.onFatalError("Modelo Gemini en vivo no válido: " + resolvedModel);
                    return;
                }
                String url = (geminiTier == 0) ? GEMINI_WS_V1ALPHA : GEMINI_WS_V1BETA;
                Log.i(TAG, "Connecting Gemini Live: model=" + resolvedModel + " tier=" + geminiTier
                        + " reconnect=" + isReconnect);
                Request request = new Request.Builder()
                        .url(url)
                        .header("x-goog-api-key", config.geminiKey)
                        .build();
                WebSocket ws = client.newWebSocket(request, new Listener(gen));
                synchronized (this) { socket = ws; }
            } else {
                resolvedModel = config.grokLiveModel.trim().isEmpty()
                        ? "grok-voice-latest" : config.grokLiveModel.trim();
                if (!resolvedModel.matches("[A-Za-z0-9._-]+")) {
                    callback.onFatalError("Modelo Grok en vivo no válido: " + resolvedModel);
                    return;
                }
                Log.i(TAG, "Connecting Grok Realtime: model=" + resolvedModel + " reconnect=" + isReconnect);
                Request request = new Request.Builder()
                        .url(GROK_WS + "?model=" + resolvedModel)
                        .header("Authorization", "Bearer " + config.grokKey)
                        .build();
                WebSocket ws = client.newWebSocket(request, new Listener(gen));
                synchronized (this) { socket = ws; }
            }
        } catch (Exception error) {
            if (!closed) {
                String msg = (error instanceof IOException && error.getMessage() != null)
                        ? error.getMessage()
                        : "No se pudo conectar al modo voz en vivo";
                callback.onFatalError(msg);
            }
        }
    }

    private JSONObject buildGeminiSetupJson() throws Exception {
        JSONObject genConfig = new JSONObject()
                .put("responseModalities", new JSONArray().put("AUDIO"))
                .put("speechConfig", new JSONObject().put("voiceConfig",
                        new JSONObject().put("prebuiltVoiceConfig",
                                new JSONObject().put("voiceName", config.geminiVoice))));
        JSONObject setup = new JSONObject()
                .put("model", "models/" + resolvedModel)
                .put("generationConfig", genConfig)
                .put("systemInstruction", new JSONObject().put("parts",
                        new JSONArray().put(new JSONObject()
                                .put("text", VoiceConfig.expressiveDubbingInstruction(config.language)))))
                .put("contextWindowCompression", new JSONObject().put("slidingWindow", new JSONObject()));
        if (geminiTier == 0) {
            setup.put("enableAffectiveDialog", true);
        }
        if (geminiTier < 2) {
            setup.put("realtimeInputConfig", new JSONObject()
                    .put("automaticActivityDetection", new JSONObject().put("disabled", true))
                    .put("activityHandling", "NO_INTERRUPTION"));
            JSONObject resumption = new JSONObject();
            if (!resumptionHandle.isEmpty()) resumption.put("handle", resumptionHandle);
            setup.put("sessionResumption", resumption);
        }
        return new JSONObject().put("setup", setup);
    }

    private JSONObject buildGrokSessionUpdateJson() throws Exception {
        JSONObject audio = new JSONObject()
                .put("input", new JSONObject().put("format", new JSONObject()
                        .put("type", "audio/pcm").put("rate", 16000)))
                .put("output", new JSONObject().put("format", new JSONObject()
                        .put("type", "audio/pcm").put("rate", 24000)));
        JSONObject session = new JSONObject()
                .put("voice", config.grokVoice)
                .put("instructions", VoiceConfig.expressiveDubbingInstruction(config.language))
                .put("turn_detection", JSONObject.NULL)
                .put("audio", audio);
        return new JSONObject().put("type", "session.update").put("session", session);
    }

    private final class Listener extends WebSocketListener {
        private final int gen;
        Listener(int gen) { this.gen = gen; }

        @Override public void onOpen(WebSocket ws, Response response) {
            post(() -> {
                if (closed || gen != connectionGen) return;
                try {
                    if ("Gemini".equals(config.provider)) {
                        ws.send(buildGeminiSetupJson().toString());
                    } else {
                        ws.send(buildGrokSessionUpdateJson().toString());
                    }
                } catch (Exception error) {
                    callback.onFatalError("Error al configurar la sesión de voz en vivo");
                }
            });
        }

        @Override public void onMessage(WebSocket ws, String text) {
            post(() -> handleTextMessage(gen, text));
        }

        @Override public void onMessage(WebSocket ws, ByteString bytes) {
            // Gemini BidiGenerateContent commonly delivers JSON server messages in binary UTF-8 frames!
            final String text = bytes.utf8();
            post(() -> handleTextMessage(gen, text));
        }

        @Override public void onClosing(WebSocket ws, int code, String reason) {
            ws.close(code >= 1000 && code < 5000 ? code : 1000, null);
        }

        @Override public void onClosed(WebSocket ws, int code, String reason) {
            post(() -> handleDisconnect(gen, code, reason, null));
        }

        @Override public void onFailure(WebSocket ws, Throwable t, Response response) {
            final int httpCode = response != null ? response.code() : 0;
            final String note = t != null ? t.getClass().getSimpleName() : "";
            post(() -> handleDisconnect(gen, httpCode, note, t));
        }
    }

    private void handleTextMessage(int gen, String text) {
        if (closed || gen != connectionGen || text == null || text.isEmpty()) return;
        try {
            JSONObject msg = new JSONObject(text);
            if ("Gemini".equals(config.provider)) {
                handleGeminiMessage(msg);
            } else {
                handleGrokMessage(msg);
            }
        } catch (Exception error) {
            Log.w(TAG, "WS message parse error: " + error.getClass().getSimpleName());
        }
    }

    private void handleGeminiMessage(JSONObject msg) {
        if (msg.has("setupComplete")) {
            setupReady = true;
            reconnectAttempts = 0;
            Log.i(TAG, "Gemini Live setupComplete (model=" + resolvedModel + ", tier=" + geminiTier + ")");
            callback.onConnected(resolvedModel);
            flushPending();
            return;
        }
        JSONObject resumption = msg.optJSONObject("sessionResumptionUpdate");
        if (resumption != null) {
            String handle = resumption.optString("newHandle", "").trim();
            if (!handle.isEmpty() && resumption.optBoolean("resumable", true)) {
                resumptionHandle = handle;
            }
        }
        if (msg.has("goAway")) {
            Log.i(TAG, "Gemini Live goAway received: scheduling seamless reconnect");
            callback.onReconnecting("Renovando conexión de voz en vivo…");
            connectInternal(true);
            return;
        }
        JSONObject serverContent = msg.optJSONObject("serverContent");
        if (serverContent != null) {
            JSONObject modelTurn = serverContent.optJSONObject("modelTurn");
            if (modelTurn != null) {
                JSONArray parts = modelTurn.optJSONArray("parts");
                if (parts != null) {
                    for (int i = 0; i < parts.length(); i++) {
                        JSONObject part = parts.optJSONObject(i);
                        if (part == null) continue;
                        JSONObject inline = part.optJSONObject("inlineData");
                        if (inline == null) continue;
                        String mime = inline.optString("mimeType", "").toLowerCase(Locale.ROOT);
                        if (!mime.startsWith("audio/pcm") && !mime.startsWith("audio/l16")) continue;
                        String data = inline.optString("data", "");
                        if (data.isEmpty()) continue;
                        byte[] pcm = Base64.decode(data, Base64.DEFAULT);
                        int rate = parseSampleRate(mime, 24000);
                        reconnectAttempts = 0;
                        callback.onAudioOutput(pcm, rate);
                    }
                }
            }
            if (serverContent.optBoolean("turnComplete")) {
                callback.onTurnCompleted();
            }
        }
    }

    private void handleGrokMessage(JSONObject msg) {
        String type = msg.optString("type", "");
        if ("session.updated".equals(type)) {
            if (!setupReady) {
                setupReady = true;
                reconnectAttempts = 0;
                Log.i(TAG, "Grok Realtime ready: " + type + " (model=" + resolvedModel + ")");
                callback.onConnected(resolvedModel);
                flushPending();
            }
            return;
        }
        if ("session.created".equals(type)) {
            return;
        }
        if ("response.output_audio.delta".equals(type) || "response.audio.delta".equals(type)) {
            String delta = msg.optString("delta", "");
            if (!delta.isEmpty()) {
                byte[] pcm = Base64.decode(delta, Base64.DEFAULT);
                reconnectAttempts = 0;
                callback.onAudioOutput(pcm, 24000);
            }
            return;
        }
        if ("response.done".equals(type)) {
            grokResponseInFlight = false;
            callback.onTurnCompleted();
            if (grokPendingCommit) {
                commitGrokTurn();
            }
            return;
        }
        if ("error".equals(type)) {
            JSONObject err = msg.optJSONObject("error");
            String errCode = err != null ? err.optString("code", err.optString("type", "")).trim() : "";
            Log.e(TAG, "Grok Realtime error event: code=" + errCode);
            if ("invalid_api_key".equalsIgnoreCase(errCode) || "authentication_error".equalsIgnoreCase(errCode)
                    || "model_not_found".equalsIgnoreCase(errCode) || "insufficient_quota".equalsIgnoreCase(errCode)) {
                callback.onFatalError("API Grok Realtime (" + errCode + "). Revisa tu clave, saldo o modelo.");
            } else {
                grokResponseInFlight = false;
            }
        }
    }

    private void handleDisconnect(int gen, int code, String reason, Throwable failure) {
        if (closed || paused || gen != connectionGen) return;
        synchronized (this) { socket = null; }
        boolean wasReady = setupReady;
        setupReady = false;
        String safeReason = sanitizeCloseReason(reason);
        Log.e(TAG, "WS disconnected: provider=" + config.provider + " model=" + resolvedModel
                + " tier=" + geminiTier + " code=" + code + " wasReady=" + wasReady
                + (safeReason.isEmpty() ? "" : " reason=" + safeReason));

        if (code == 401 || code == 403) {
            callback.onFatalError("API " + config.provider + " (HTTP " + code
                    + "): clave API inválida o sin permisos para voz en vivo.");
            return;
        }
        if (code == 429) {
            callback.onFatalError("API " + config.provider + " (HTTP 429): límite de cuota o saldo agotado.");
            return;
        }
        if (code == 404) {
            callback.onFatalError("API " + config.provider + " (HTTP 404): modelo '" + resolvedModel
                    + "' no encontrado para voz en vivo. Pulsa 'Cargar modelos' en ajustes.");
            return;
        }

        // Before setupComplete on Gemini: step down tier (v1alpha affective -> v1beta -> minimal)
        // and if a custom model fails 1008, try auto-discovering the account's live model once.
        if ("Gemini".equals(config.provider) && !wasReady) {
            if ((code == 1007 || code == 1008) && geminiTier < 2) {
                geminiTier++;
                Log.i(TAG, "Gemini Live stepping down to tier " + geminiTier);
                connectInternal(true);
                return;
            }
            if (code == 1008 && !triedAutoFallback) {
                triedAutoFallback = true;
                try {
                    VoiceProvider discovery = new VoiceProvider(config);
                    String autoModel;
                    try {
                        autoModel = discovery.resolveBestGeminiLiveModel();
                    } finally {
                        discovery.close();
                    }
                    if (!autoModel.equals(resolvedModel)) {
                        resolvedModel = autoModel;
                        geminiTier = 0;
                        connectInternal(true);
                        return;
                    }
                } catch (Exception ignored) {}
            }
            if (code == 1008) {
                callback.onFatalError("Modelo Gemini '" + resolvedModel
                        + "' no admite audio en vivo o falta permiso (WS 1008"
                        + (safeReason.isEmpty() ? "" : ": " + safeReason)
                        + "). Prueba 'Automático' o el modo Clásico.");
                return;
            }
            if (code == 1007) {
                callback.onFatalError("Modelo Gemini '" + resolvedModel
                        + "' rechazó la configuración de audio en vivo (WS 1007"
                        + (safeReason.isEmpty() ? "" : ": " + safeReason)
                        + "). Prueba otro modelo o el modo Clásico.");
                return;
            }
        }

        if (reconnectAttempts >= MAX_RECONNECTS) {
            callback.onFatalError("Se perdió la conexión de voz en vivo con " + config.provider
                    + (code > 0 ? " (" + code + ")" : "") + ". Vuelve a activarla.");
            return;
        }
        reconnectAttempts++;
        long delayMs = Math.min(3500L, 500L * reconnectAttempts);
        callback.onReconnecting("Reconectando voz en vivo (" + reconnectAttempts + "/" + MAX_RECONNECTS + ")…");
        CLEANUP.execute(() -> {
            try { Thread.sleep(delayMs); } catch (InterruptedException ignored) { return; }
            if (!closed && !paused) {
                post(() -> connectInternal(true));
            }
        });
    }

    private static String sanitizeCloseReason(String raw) {
        if (raw == null) return "";
        String cleaned = raw.replaceAll("[^A-Za-z0-9 .,:/_()_-]", "").trim();
        if (cleaned.length() > 110) cleaned = cleaned.substring(0, 110);
        return cleaned;
    }

    static int parseSampleRate(String mimeType, int fallback) {
        if (mimeType == null) return fallback;
        int idx = mimeType.toLowerCase(Locale.ROOT).indexOf("rate=");
        if (idx < 0) return fallback;
        int start = idx + 5;
        int end = start;
        while (end < mimeType.length() && Character.isDigit(mimeType.charAt(end))) end++;
        if (end == start) return fallback;
        try {
            int rate = Integer.parseInt(mimeType.substring(start, end));
            return rate >= 8000 && rate <= 48000 ? rate : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /** Verifies live WebSocket handshake + model availability and returns the resolved model name. */
    static String testLiveConnection(VoiceConfig config) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> okModel = new AtomicReference<>();
        AtomicReference<String> errMsg = new AtomicReference<>();
        VoiceLiveClient probe = new VoiceLiveClient(config, new Callback() {
            @Override public void onConnected(String model) {
                okModel.set(model);
                latch.countDown();
            }
            @Override public void onAudioOutput(byte[] pcm, int sampleRate) {}
            @Override public void onTurnCompleted() {}
            @Override public void onReconnecting(String reason) {}
            @Override public void onFatalError(String message) {
                errMsg.set(message);
                latch.countDown();
            }
        });
        try {
            probe.start();
            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw new IOException("Tiempo de espera agotado al conectar con " + config.provider + " en vivo.");
            }
            if (errMsg.get() != null) throw new IOException(errMsg.get());
            return okModel.get() != null ? okModel.get() : config.activeModel();
        } finally {
            probe.close();
        }
    }
}
