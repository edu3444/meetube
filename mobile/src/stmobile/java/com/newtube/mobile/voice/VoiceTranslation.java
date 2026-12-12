package com.newtube.mobile.voice;

import android.app.Activity;
import android.content.Context;
import android.media.AudioAttributes;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.InputType;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import androidx.media3.common.Player;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.liskovsoft.smartyoutubetv2.tv.R;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/** Experimental voice-over: only decoded player audio is sent; never captions or microphone. */
public final class VoiceTranslation {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Session current;
    private VoiceTranslation() {}

    static Session session(Context owner) {
        Session session = current;
        return session != null && session.owner.getApplicationContext() == owner.getApplicationContext()
                && session.active && session.ready ? session : null;
    }

    public static void stop() {
        Session session = current;
        if (session == null) return;
        current = null;
        session.active = false; // immediately blocks stale capture and network callbacks
        MAIN.post(session::close);
    }

    public static void show(Activity owner, Player player) {
        if (player == null) return;
        new MaterialAlertDialogBuilder(owner, R.style.MobileAlertDialog)
                .setTitle(R.string.mobile_voice_translation)
                .setMessage("Traducción del audio real, por fragmentos, con varios segundos de retraso. "
                        + "La voz la genera el teléfono; no imita al hablante original. "
                        + "Se detiene al pausar, saltar o salir del vídeo.")
                .setPositiveButton(current == null ? "Configurar y activar" : "Detener", (dialog, which) -> {
                    if (current != null) stop(); else showSettings(owner, player);
                })
                .setNeutralButton("Ajustes", (dialog, which) -> showSettings(owner, player))
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    public static void showSettings(Activity owner) { showSettings(owner, null); }

    private static void showSettings(Activity owner, Player player) {
        VoiceConfig config = VoiceConfig.load(owner);
        LinearLayout form = new LinearLayout(owner);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * owner.getResources().getDisplayMetrics().density);
        form.setPadding(pad, pad / 2, pad, pad);
        TextView notice = new TextView(owner);
        notice.setText("Al activar, el audio se envía al proveedor elegido y puede consumir saldo de tu API. "
                + "Las claves se guardan solo en esta app, fuera de las copias de seguridad. "
                + "Necesitas una voz de Android instalada para el idioma de destino.");
        form.addView(notice);
        Spinner provider = new Spinner(owner);
        provider.setContentDescription("Proveedor de traducción");
        provider.setAdapter(new ArrayAdapter<>(owner, android.R.layout.simple_spinner_dropdown_item,
                new String[] {"Gemini", "Grok"}));
        provider.setSelection("Grok".equals(config.provider) ? 1 : 0);
        form.addView(provider);
        EditText language = field(form, "Idioma de destino (es, en, fr…)", config.language, false);
        EditText geminiKey = field(form, "Clave API Gemini", config.geminiKey, true);
        EditText grokKey = field(form, "Clave API Grok / xAI", config.grokKey, true);
        EditText geminiModel = field(form, "Modelo Gemini", config.geminiModel, false);
        EditText grokModel = field(form, "Modelo Grok (traducción)", config.grokModel, false);
        ScrollView scroll = new ScrollView(owner);
        scroll.addView(form);
        androidx.appcompat.app.AlertDialog dialog = new MaterialAlertDialogBuilder(owner, R.style.MobileAlertDialog)
                .setTitle(R.string.mobile_voice_translation).setView(scroll)
                .setPositiveButton(player == null ? "Guardar" : "Activar traducción", null)
                .setNegativeButton(android.R.string.cancel, null).create();
        dialog.setOnShowListener(ignored -> {
            dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener(view -> {
                config.provider = provider.getSelectedItem().toString();
                config.language = language.getText().toString().trim();
                config.geminiKey = geminiKey.getText().toString().trim();
                config.grokKey = grokKey.getText().toString().trim();
                config.geminiModel = geminiModel.getText().toString().trim();
                config.grokModel = grokModel.getText().toString().trim();
                if (!config.language.matches("[a-zA-Z]{2,3}(-[a-zA-Z]{2})?")) {
                    language.setError("Usa un código como es o es-ES"); return;
                }
                if (player != null && ("Gemini".equals(config.provider) ? config.geminiKey : config.grokKey).isEmpty()) {
                    ("Gemini".equals(config.provider) ? geminiKey : grokKey).setError("Falta la clave API"); return;
                }
                if (!config.geminiModel.matches("[A-Za-z0-9._-]+") || !config.grokModel.matches("[A-Za-z0-9._-]+")) {
                    toast(owner, "Revisa los nombres de los modelos"); return;
                }
                try { config.save(owner); }
                catch (Exception error) { toast(owner, "No se pudieron guardar los ajustes"); return; }
                dialog.dismiss();
                if (player != null) {
                    if (!player.getPlayWhenReady()) { toast(owner, "Reproduce el vídeo antes de activar la voz"); return; }
                    stop();
                    Session session = new Session(owner, player, config);
                    current = session;
                    session.start();
                }
            });
        });
        dialog.show();
    }

    private static EditText field(LinearLayout form, String label, String value, boolean secret) {
        TextView title = new TextView(form.getContext()); title.setText(label); form.addView(title);
        EditText input = new EditText(form.getContext());
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS : 0));
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            input.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        }
        input.setText(value); input.setContentDescription(label);
        form.addView(input);
        return input;
    }

    private static void toast(Context owner, String text) { Toast.makeText(owner, text, Toast.LENGTH_LONG).show(); }

    static final class Session implements Player.Listener {
        final Activity owner;
        final Player player;
        final VoiceConfig config;
        final VoiceProvider provider;
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        final AtomicInteger pending = new AtomicInteger(), utterances = new AtomicInteger();
        volatile boolean active = true, ready, speaking;
        TextToSpeech tts;
        boolean closed, ended;
        int sequence;
        Session(Activity owner, Player player, VoiceConfig config) {
            this.owner = owner; this.player = player; this.config = config;
            provider = new VoiceProvider(config);
        }

        void start() {
            player.addListener(this);
            tts = new TextToSpeech(owner.getApplicationContext(), status -> MAIN.post(() -> {
                if (!active) return;
                if (status != TextToSpeech.SUCCESS) { fail("No se pudo iniciar la voz de Android"); return; }
                int language = tts.setLanguage(Locale.forLanguageTag(config.language));
                if (language < 0) { fail("Instala una voz de Android para " + config.language); return; }
                tts.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) { speaking = active; }
                    @Override public void onDone(String id) {
                        speaking = false; utterances.decrementAndGet(); MAIN.post(Session.this::finishIfDone);
                    }
                    @Override public void onError(String id) { fail("Error al reproducir la voz traducida"); }
                });
                ready = true;
                toast(owner, "Traducción activada: " + config.provider + ". Preparando el primer fragmento…");
                MAIN.postDelayed(captureWatchdog, 15000);
            }));
        }

        volatile boolean captured;
        private final Runnable captureWatchdog = () -> {
            if (active && !captured) fail("No se pudo capturar el audio. Desactiva la salida directa/bit-perfect y prueba de nuevo.");
        };

        void offer(byte[] wav) {
            if (!active || !ready) return;
            captured = true;
            if (pending.incrementAndGet() > 2) {
                pending.decrementAndGet();
                fail("La API tarda demasiado; se ha detenido la traducción para evitar acumular retraso."); return;
            }
            try {
                worker.execute(() -> {
                    if (!active) { pending.decrementAndGet(); return; }
                    try {
                        queueDelivery(provider.translate(wav));
                    } catch (Exception error) {
                        pending.decrementAndGet();
                        if (active) fail(error instanceof java.io.IOException ? error.getMessage()
                                : "La API no devolvió una traducción válida");
                    }
                });
            } catch (RejectedExecutionException ignored) { pending.decrementAndGet(); }
        }

        // Keep the work counted until the main thread has actually enqueued speech. Otherwise
        // an end-of-video event can close the session while its final delivery is still queued.
        void queueDelivery(String text) {
            MAIN.post(() -> {
                try { speak(text); }
                finally { pending.decrementAndGet(); finishIfDone(); }
            });
        }

        private void speak(String text) {
            if (!active || !ready || (!player.isPlaying() && !ended) || text.isEmpty()) return;
            if (text.length() > TextToSpeech.getMaxSpeechInputLength()) { fail("Traducción demasiado larga para la voz"); return; }
            if (utterances.incrementAndGet() > 2) {
                utterances.decrementAndGet(); fail("La voz no alcanza al vídeo; traducción detenida."); return;
            }
            if (tts.speak(text, TextToSpeech.QUEUE_ADD, null, "voice-" + (++sequence)) == TextToSpeech.ERROR) {
                fail("No se pudo leer la traducción");
            }
        }

        void fail(String message) {
            if (!active) return;
            active = false;
            MAIN.post(() -> {
                if (current == this) current = null;
                close();
                toast(owner, message == null ? "Traducción detenida" : message);
            });
        }

        void close() {
            if (closed) return;
            closed = true;
            active = false; ready = false; speaking = false;
            MAIN.removeCallbacks(captureWatchdog);
            player.removeListener(this);
            provider.close(); worker.shutdownNow();
            if (tts != null) { tts.stop(); tts.shutdown(); tts = null; }
        }

        @Override public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            if (!playWhenReady) stop();
        }
        @Override public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_BUFFERING) {
                fail("El vídeo está cargando; traducción detenida. Vuelve a activarla al continuar.");
                return;
            }
            if (state == Player.STATE_IDLE) stop();
            if (state == Player.STATE_ENDED) { ended = true; finishIfDone(); }
        }
        private void finishIfDone() {
            if (current == this && ended && pending.get() == 0 && utterances.get() == 0) stop();
        }
        @Override public void onPositionDiscontinuity(Player.PositionInfo before, Player.PositionInfo after, int reason) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) stop();
        }
    }
}
