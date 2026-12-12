package com.newtube.mobile.voice;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import androidx.media3.common.Player;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.liskovsoft.smartyoutubetv2.tv.R;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Experimental voice-over: only decoded player audio is sent; never captions or microphone.
 * Supports continuous native audio-to-audio streaming (adapting to whispers, tone & emotion)
 * via Gemini Live / Grok Realtime, plus classic REST + Android TTS fallback.
 */
public final class VoiceTranslation {
    private static final String TAG = "VoiceTranslation";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long IDLE_PAUSE_DISCONNECT_MS = 25_000L;

    private static volatile Session current;
    private static volatile String lastStatus = "";
    private static volatile boolean lastStatusIsError;

    private VoiceTranslation() {}

    static Session session(Context owner) {
        Session session = current;
        return session != null && session.owner.getApplicationContext() == owner.getApplicationContext()
                && session.active && session.ready ? session : null;
    }

    public static String menuSummary() {
        Session session = current;
        if (session != null && session.active) {
            String tag = session.isLiveMode() ? "En vivo" : "Clásico";
            return (session.paused ? "En pausa · " : "Activa (" + tag + ") · ")
                    + session.config.provider + " (" + session.config.language + ")";
        }
        if (lastStatusIsError && !lastStatus.isEmpty()) {
            return "Error · tocar para ver";
        }
        return "Desactivada";
    }

    static void setStatus(String status, boolean isError) {
        lastStatus = status == null ? "" : status;
        lastStatusIsError = isError;
    }

    public static void stop() {
        Session session = current;
        if (session == null) return;
        current = null;
        session.active = false; // immediately blocks stale capture and network callbacks
        if (!lastStatusIsError) setStatus("Traducción detenida", false);
        Log.i(TAG, "stop()");
        MAIN.post(session::close);
    }

    public static void show(Activity owner, Player player) {
        if (player == null) return;
        VoiceConfig config = VoiceConfig.load(owner);
        Session activeSession = current;
        StringBuilder message = new StringBuilder();
        if (config.isLiveMode()) {
            message.append("Doblaje continuo en tiempo real con audio nativo: se adapta a susurros, tono y emoción durante todo el vídeo.\n\n");
        } else {
            message.append("Traducción por fragmentos usando la voz de Android.\n\n");
        }
        message.append("Modo: ").append(config.isLiveMode() ? "Voz en vivo expresiva" : "Clásico (voz Android)")
                .append("\nProveedor: ").append(config.provider)
                .append("\nModelo: ").append(config.activeModelDisplay())
                .append("\nIdioma: ").append(VoiceConfig.languageDisplayName(config.language));
        if (config.isLiveMode()) {
            message.append("\nVoz: ").append(config.activeVoice());
        }
        if (activeSession != null && activeSession.active) {
            message.append("\n\nEstado: ").append(activeSession.statusLine());
        } else if (!lastStatus.isEmpty()) {
            message.append("\n\n").append(lastStatusIsError ? "Último error: " : "Estado: ").append(lastStatus);
        }
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(owner, R.style.MobileAlertDialog)
                .setTitle(R.string.mobile_voice_translation)
                .setMessage(message.toString())
                .setNegativeButton(android.R.string.cancel, null);
        if (activeSession != null && activeSession.active) {
            builder.setPositiveButton("Detener", (dialog, which) -> stop())
                    .setNeutralButton("Ajustes", (dialog, which) -> showSettings(owner, player));
        } else if (!config.activeKey().isEmpty()) {
            builder.setPositiveButton("Activar ahora", (dialog, which) -> startSession(owner, player, config))
                    .setNeutralButton("Ajustes", (dialog, which) -> showSettings(owner, player));
        } else {
            builder.setPositiveButton("Configurar y activar", (dialog, which) -> showSettings(owner, player));
        }
        builder.show();
    }

    public static void showSettings(Activity owner) { showSettings(owner, null); }

    private static void startSession(Activity owner, Player player, VoiceConfig config) {
        if (!player.getPlayWhenReady()) {
            player.play();
        }
        stop();
        setStatus("Iniciando " + (config.isLiveMode() ? "voz en vivo " : "")
                + config.provider + " (" + config.activeModelDisplay() + ")…", false);
        Session session = new Session(owner, player, config.copy());
        current = session;
        session.start();
    }

    private static void showSettings(Activity owner, Player player) {
        VoiceConfig config = VoiceConfig.load(owner);
        LinearLayout form = new LinearLayout(owner);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * owner.getResources().getDisplayMetrics().density);
        form.setPadding(pad, pad / 2, pad, pad);

        TextView statusView = new TextView(owner);
        statusView.setPadding(0, 0, 0, pad / 2);
        updateStatusBanner(statusView,
                current != null && current.active ? current.statusLine() : lastStatus,
                current == null && lastStatusIsError);
        form.addView(statusView);

        TextView notice = new TextView(owner);
        notice.setText("Al activar, el audio del vídeo se envía al proveedor elegido y puede consumir saldo de tu API. "
                + "Las claves se guardan solo en esta app, fuera de las copias de seguridad.");
        notice.setPadding(0, 0, 0, pad / 2);
        form.addView(notice);

        // Mode selector
        form.addView(label(owner, "Modo de traducción"));
        Spinner modeSpinner = new Spinner(owner);
        modeSpinner.setContentDescription("Modo de traducción");
        modeSpinner.setAdapter(new ArrayAdapter<>(owner, android.R.layout.simple_spinner_dropdown_item,
                new String[] {
                        "Voz en vivo expresiva (susurros y tono real)",
                        "Clásico por fragmentos (voz Android)"
                }));
        modeSpinner.setSelection(config.isLiveMode() ? 0 : 1);
        form.addView(modeSpinner);

        // Provider selector
        form.addView(label(owner, "Proveedor de traducción"));
        Spinner providerSpinner = new Spinner(owner);
        providerSpinner.setContentDescription("Proveedor de traducción");
        providerSpinner.setAdapter(new ArrayAdapter<>(owner, android.R.layout.simple_spinner_dropdown_item,
                new String[] {"Gemini", "Grok"}));
        providerSpinner.setSelection("Grok".equals(config.provider) ? 1 : 0);
        form.addView(providerSpinner);

        // Destination language selector + custom fallback
        form.addView(label(owner, "Idioma de destino"));
        List<String> langLabels = new ArrayList<>();
        for (String[] entry : VoiceConfig.LANGUAGES) {
            langLabels.add(entry[1] + " (" + entry[0] + ")");
        }
        langLabels.add(VoiceConfig.CUSTOM_OPTION);
        Spinner languageSpinner = new Spinner(owner);
        languageSpinner.setContentDescription("Idioma de destino");
        languageSpinner.setAdapter(new ArrayAdapter<>(owner, android.R.layout.simple_spinner_dropdown_item, langLabels));
        EditText customLanguage = fieldInput(owner, "Código de idioma (ej. es-ES, en-US, fr)", config.language, false);
        int presetLangIndex = VoiceConfig.languagePresetIndex(config.language);
        if (presetLangIndex >= 0) {
            languageSpinner.setSelection(presetLangIndex);
            customLanguage.setVisibility(View.GONE);
        } else {
            languageSpinner.setSelection(langLabels.size() - 1);
            customLanguage.setVisibility(View.VISIBLE);
        }
        form.addView(languageSpinner);
        form.addView(customLanguage);
        languageSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                customLanguage.setVisibility(pos == langLabels.size() - 1 ? View.VISIBLE : View.GONE);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        // --- Gemini Section ---
        LinearLayout geminiSection = new LinearLayout(owner);
        geminiSection.setOrientation(LinearLayout.VERTICAL);
        EditText geminiKey = field(geminiSection, "Clave API Gemini", config.geminiKey, true);

        // Gemini Live sub-section
        LinearLayout geminiLiveBox = new LinearLayout(owner);
        geminiLiveBox.setOrientation(LinearLayout.VERTICAL);
        geminiLiveBox.addView(label(owner, "Modelo Gemini en vivo (audio nativo)"));
        List<String> geminiLiveModelIds = buildModelIds(VoiceConfig.GEMINI_LIVE_MODELS, config.geminiLiveModel);
        List<String> geminiLiveModelLabels = buildModelLabels(geminiLiveModelIds);
        ArrayAdapter<String> geminiLiveAdapter = new ArrayAdapter<>(owner,
                android.R.layout.simple_spinner_dropdown_item, geminiLiveModelLabels);
        Spinner geminiLiveSpinner = new Spinner(owner);
        geminiLiveSpinner.setContentDescription("Modelo Gemini en vivo");
        geminiLiveSpinner.setAdapter(geminiLiveAdapter);
        EditText customGeminiLiveModel = fieldInput(owner, "Nombre del modelo Gemini en vivo",
                VoiceConfig.AUTO_MODEL.equals(config.geminiLiveModel) ? "" : config.geminiLiveModel, false);
        selectModelById(geminiLiveSpinner, geminiLiveModelIds, customGeminiLiveModel, config.geminiLiveModel);
        bindCustomToggle(geminiLiveSpinner, geminiLiveModelIds, customGeminiLiveModel);
        geminiLiveBox.addView(geminiLiveSpinner);
        geminiLiveBox.addView(customGeminiLiveModel);

        geminiLiveBox.addView(label(owner, "Voz expresiva Gemini"));
        Spinner geminiVoiceSpinner = new Spinner(owner);
        geminiVoiceSpinner.setContentDescription("Voz expresiva Gemini");
        geminiVoiceSpinner.setAdapter(new ArrayAdapter<>(owner,
                android.R.layout.simple_spinner_dropdown_item, voiceLabels(VoiceConfig.GEMINI_VOICES)));
        geminiVoiceSpinner.setSelection(VoiceConfig.voiceIndex(VoiceConfig.GEMINI_VOICES, config.geminiVoice));
        geminiLiveBox.addView(geminiVoiceSpinner);
        geminiSection.addView(geminiLiveBox);

        // Gemini Classic sub-section
        LinearLayout geminiClassicBox = new LinearLayout(owner);
        geminiClassicBox.setOrientation(LinearLayout.VERTICAL);
        geminiClassicBox.addView(label(owner, "Modelo Gemini (modo clásico)"));
        List<String> geminiClassicIds = buildModelIds(VoiceConfig.GEMINI_MODELS, config.geminiModel);
        List<String> geminiClassicLabels = buildModelLabels(geminiClassicIds);
        ArrayAdapter<String> geminiClassicAdapter = new ArrayAdapter<>(owner,
                android.R.layout.simple_spinner_dropdown_item, geminiClassicLabels);
        Spinner geminiClassicSpinner = new Spinner(owner);
        geminiClassicSpinner.setContentDescription("Modelo Gemini");
        geminiClassicSpinner.setAdapter(geminiClassicAdapter);
        EditText customGeminiClassicModel = fieldInput(owner, "Nombre del modelo Gemini", config.geminiModel, false);
        selectModelById(geminiClassicSpinner, geminiClassicIds, customGeminiClassicModel, config.geminiModel);
        bindCustomToggle(geminiClassicSpinner, geminiClassicIds, customGeminiClassicModel);
        geminiClassicBox.addView(geminiClassicSpinner);
        geminiClassicBox.addView(customGeminiClassicModel);
        geminiSection.addView(geminiClassicBox);

        Button loadGeminiModelsBtn = new Button(owner);
        loadGeminiModelsBtn.setText("Cargar modelos de mi API Gemini");
        geminiSection.addView(loadGeminiModelsBtn);
        form.addView(geminiSection);

        // --- Grok Section ---
        LinearLayout grokSection = new LinearLayout(owner);
        grokSection.setOrientation(LinearLayout.VERTICAL);
        EditText grokKey = field(grokSection, "Clave API Grok / xAI", config.grokKey, true);

        // Grok Live sub-section
        LinearLayout grokLiveBox = new LinearLayout(owner);
        grokLiveBox.setOrientation(LinearLayout.VERTICAL);
        grokLiveBox.addView(label(owner, "Modelo Grok en vivo (audio nativo)"));
        List<String> grokLiveModelIds = buildModelIds(VoiceConfig.GROK_LIVE_MODELS, config.grokLiveModel);
        List<String> grokLiveModelLabels = buildModelLabels(grokLiveModelIds);
        ArrayAdapter<String> grokLiveAdapter = new ArrayAdapter<>(owner,
                android.R.layout.simple_spinner_dropdown_item, grokLiveModelLabels);
        Spinner grokLiveSpinner = new Spinner(owner);
        grokLiveSpinner.setContentDescription("Modelo Grok en vivo");
        grokLiveSpinner.setAdapter(grokLiveAdapter);
        EditText customGrokLiveModel = fieldInput(owner, "Nombre del modelo Grok en vivo", config.grokLiveModel, false);
        selectModelById(grokLiveSpinner, grokLiveModelIds, customGrokLiveModel, config.grokLiveModel);
        bindCustomToggle(grokLiveSpinner, grokLiveModelIds, customGrokLiveModel);
        grokLiveBox.addView(grokLiveSpinner);
        grokLiveBox.addView(customGrokLiveModel);

        grokLiveBox.addView(label(owner, "Voz expresiva Grok"));
        Spinner grokVoiceSpinner = new Spinner(owner);
        grokVoiceSpinner.setContentDescription("Voz expresiva Grok");
        grokVoiceSpinner.setAdapter(new ArrayAdapter<>(owner,
                android.R.layout.simple_spinner_dropdown_item, voiceLabels(VoiceConfig.GROK_VOICES)));
        grokVoiceSpinner.setSelection(VoiceConfig.voiceIndex(VoiceConfig.GROK_VOICES, config.grokVoice));
        grokLiveBox.addView(grokVoiceSpinner);
        grokSection.addView(grokLiveBox);

        // Grok Classic sub-section
        LinearLayout grokClassicBox = new LinearLayout(owner);
        grokClassicBox.setOrientation(LinearLayout.VERTICAL);
        grokClassicBox.addView(label(owner, "Modelo Grok (modo clásico)"));
        List<String> grokClassicIds = buildModelIds(VoiceConfig.GROK_MODELS, config.grokModel);
        List<String> grokClassicLabels = buildModelLabels(grokClassicIds);
        ArrayAdapter<String> grokClassicAdapter = new ArrayAdapter<>(owner,
                android.R.layout.simple_spinner_dropdown_item, grokClassicLabels);
        Spinner grokClassicSpinner = new Spinner(owner);
        grokClassicSpinner.setContentDescription("Modelo Grok");
        grokClassicSpinner.setAdapter(grokClassicAdapter);
        EditText customGrokClassicModel = fieldInput(owner, "Nombre del modelo Grok", config.grokModel, false);
        selectModelById(grokClassicSpinner, grokClassicIds, customGrokClassicModel, config.grokModel);
        bindCustomToggle(grokClassicSpinner, grokClassicIds, customGrokClassicModel);
        grokClassicBox.addView(grokClassicSpinner);
        grokClassicBox.addView(customGrokClassicModel);
        grokSection.addView(grokClassicBox);

        Button loadGrokModelsBtn = new Button(owner);
        loadGrokModelsBtn.setText("Cargar modelos de mi API Grok");
        grokSection.addView(loadGrokModelsBtn);
        form.addView(grokSection);

        Runnable syncVisibility = () -> {
            boolean isLive = modeSpinner.getSelectedItemPosition() == 0;
            boolean isGemini = "Gemini".equals(providerSpinner.getSelectedItem());
            geminiSection.setVisibility(isGemini ? View.VISIBLE : View.GONE);
            grokSection.setVisibility(isGemini ? View.GONE : View.VISIBLE);
            geminiLiveBox.setVisibility(isLive ? View.VISIBLE : View.GONE);
            geminiClassicBox.setVisibility(isLive ? View.GONE : View.VISIBLE);
            grokLiveBox.setVisibility(isLive ? View.VISIBLE : View.GONE);
            grokClassicBox.setVisibility(isLive ? View.GONE : View.VISIBLE);
        };
        syncVisibility.run();
        AdapterView.OnItemSelectedListener visibilityListener = new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                syncVisibility.run();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        };
        modeSpinner.setOnItemSelectedListener(visibilityListener);
        providerSpinner.setOnItemSelectedListener(visibilityListener);

        Button testButton = new Button(owner);
        testButton.setText("Probar API y voz");
        form.addView(testButton);

        ScrollView scroll = new ScrollView(owner);
        scroll.addView(form);

        ExecutorService dialogExecutor = Executors.newSingleThreadExecutor();
        AtomicReference<VoiceProvider> activeHelperProvider = new AtomicReference<>();
        AtomicReference<TextToSpeech> activeTestTts = new AtomicReference<>();
        AtomicBoolean dialogOpen = new AtomicBoolean(true);

        androidx.appcompat.app.AlertDialog dialog = new MaterialAlertDialogBuilder(owner, R.style.MobileAlertDialog)
                .setTitle(R.string.mobile_voice_translation).setView(scroll)
                .setPositiveButton(player == null ? "Guardar" : "Guardar y activar", null)
                .setNegativeButton(android.R.string.cancel, null).create();

        dialog.setOnDismissListener(ignored -> {
            dialogOpen.set(false);
            VoiceProvider p = activeHelperProvider.getAndSet(null);
            if (p != null) p.close();
            TextToSpeech t = activeTestTts.getAndSet(null);
            if (t != null) { t.stop(); t.shutdown(); }
            dialogExecutor.shutdownNow();
        });

        java.util.function.Supplier<VoiceConfig> readForm = () -> {
            VoiceConfig next = new VoiceConfig();
            next.mode = modeSpinner.getSelectedItemPosition() == 0 ? VoiceConfig.MODE_LIVE : VoiceConfig.MODE_CLASSIC;
            next.provider = providerSpinner.getSelectedItem().toString();
            int langPos = languageSpinner.getSelectedItemPosition();
            if (langPos >= 0 && langPos < VoiceConfig.LANGUAGES.length) {
                next.language = VoiceConfig.LANGUAGES[langPos][0];
            } else {
                next.language = customLanguage.getText().toString().trim();
            }
            next.geminiKey = geminiKey.getText().toString().trim();
            next.grokKey = grokKey.getText().toString().trim();
            next.geminiLiveModel = readSelectedModelId(geminiLiveSpinner, geminiLiveModelIds, customGeminiLiveModel);
            next.grokLiveModel = readSelectedModelId(grokLiveSpinner, grokLiveModelIds, customGrokLiveModel);
            next.geminiModel = readSelectedModelId(geminiClassicSpinner, geminiClassicIds, customGeminiClassicModel);
            next.grokModel = readSelectedModelId(grokClassicSpinner, grokClassicIds, customGrokClassicModel);
            int gVoice = Math.max(0, Math.min(VoiceConfig.GEMINI_VOICES.length - 1, geminiVoiceSpinner.getSelectedItemPosition()));
            int xVoice = Math.max(0, Math.min(VoiceConfig.GROK_VOICES.length - 1, grokVoiceSpinner.getSelectedItemPosition()));
            next.geminiVoice = VoiceConfig.GEMINI_VOICES[gVoice][0];
            next.grokVoice = VoiceConfig.GROK_VOICES[xVoice][0];
            return next;
        };

        View.OnClickListener loadModelsListener = button -> {
            boolean forGemini = button == loadGeminiModelsBtn;
            VoiceConfig currentForm = readForm.get();
            currentForm.provider = forGemini ? "Gemini" : "Grok";
            boolean liveMode = currentForm.isLiveMode();
            String key = forGemini ? currentForm.geminiKey : currentForm.grokKey;
            if (key.isEmpty()) {
                (forGemini ? geminiKey : grokKey).setError("Introduce tu clave API primero");
                return;
            }
            updateStatusBanner(statusView, "Cargando modelos " + (liveMode ? "en vivo " : "")
                    + "desde " + currentForm.provider + "…", false);
            button.setEnabled(false);
            dialogExecutor.execute(() -> {
                VoiceProvider helper = new VoiceProvider(currentForm);
                VoiceProvider prev = activeHelperProvider.getAndSet(helper);
                if (prev != null) prev.close();
                try {
                    List<String> fetched = liveMode ? helper.listLiveModels() : helper.listModels();
                    MAIN.post(() -> {
                        if (!dialogOpen.get()) return;
                        button.setEnabled(true);
                        if (fetched.isEmpty()) {
                            updateStatusBanner(statusView,
                                    "No se encontraron modelos " + (liveMode ? "de audio en vivo " : "compatibles ")
                                            + "en " + currentForm.provider + ". Prueba el otro modo.", true);
                            return;
                        }
                        List<String> targetIds;
                        List<String> targetLabels;
                        ArrayAdapter<String> targetAdapter;
                        Spinner targetSpinner;
                        EditText targetCustom;
                        String preferred;
                        if (forGemini && liveMode) {
                            targetIds = geminiLiveModelIds; targetLabels = geminiLiveModelLabels;
                            targetAdapter = geminiLiveAdapter; targetSpinner = geminiLiveSpinner;
                            targetCustom = customGeminiLiveModel; preferred = currentForm.geminiLiveModel;
                        } else if (forGemini) {
                            targetIds = geminiClassicIds; targetLabels = geminiClassicLabels;
                            targetAdapter = geminiClassicAdapter; targetSpinner = geminiClassicSpinner;
                            targetCustom = customGeminiClassicModel; preferred = currentForm.geminiModel;
                        } else if (liveMode) {
                            targetIds = grokLiveModelIds; targetLabels = grokLiveModelLabels;
                            targetAdapter = grokLiveAdapter; targetSpinner = grokLiveSpinner;
                            targetCustom = customGrokLiveModel; preferred = currentForm.grokLiveModel;
                        } else {
                            targetIds = grokClassicIds; targetLabels = grokClassicLabels;
                            targetAdapter = grokClassicAdapter; targetSpinner = grokClassicSpinner;
                            targetCustom = customGrokClassicModel; preferred = currentForm.grokModel;
                        }
                        targetIds.clear();
                        if (forGemini && liveMode) targetIds.add(VoiceConfig.AUTO_MODEL);
                        targetIds.addAll(fetched);
                        targetIds.add(VoiceConfig.CUSTOM_OPTION);
                        targetLabels.clear();
                        targetLabels.addAll(buildModelLabels(targetIds));
                        targetAdapter.notifyDataSetChanged();
                        int match = targetIds.indexOf(preferred);
                        if (match >= 0 && match < targetIds.size() - 1) {
                            targetSpinner.setSelection(match);
                        } else {
                            targetSpinner.setSelection(forGemini && liveMode && fetched.size() > 0 ? 1 : 0);
                        }
                        targetCustom.setVisibility(View.GONE);
                        updateStatusBanner(statusView, "✓ " + fetched.size() + " modelos "
                                + (liveMode ? "en vivo " : "") + "cargados desde " + currentForm.provider + ".", false);
                    });
                } catch (Exception error) {
                    MAIN.post(() -> {
                        if (!dialogOpen.get()) return;
                        button.setEnabled(true);
                        updateStatusBanner(statusView, "✗ " + safeErrorMessage(error, "No se pudieron cargar los modelos"), true);
                    });
                } finally {
                    if (activeHelperProvider.compareAndSet(helper, null)) helper.close();
                }
            });
        };
        loadGeminiModelsBtn.setOnClickListener(loadModelsListener);
        loadGrokModelsBtn.setOnClickListener(loadModelsListener);

        testButton.setOnClickListener(v -> {
            VoiceConfig candidate = readForm.get();
            if (!candidate.language.matches("[a-zA-Z]{2,3}(-[a-zA-Z]{2})?")) {
                updateStatusBanner(statusView, "✗ Idioma no válido (usa un código como es-ES o en-US)", true);
                return;
            }
            if (candidate.activeKey().isEmpty()) {
                ("Gemini".equals(candidate.provider) ? geminiKey : grokKey).setError("Falta la clave API");
                return;
            }
            String activeModel = candidate.activeModel();
            if (!VoiceConfig.AUTO_MODEL.equals(activeModel) && !activeModel.matches("[A-Za-z0-9._-]+")) {
                updateStatusBanner(statusView, "✗ Revisa el nombre del modelo", true);
                return;
            }
            updateStatusBanner(statusView, "Probando " + candidate.provider
                    + (candidate.isLiveMode() ? " en vivo" : "") + " (" + candidate.activeModelDisplay() + ")…", false);
            testButton.setEnabled(false);
            dialogExecutor.execute(() -> {
                if (candidate.isLiveMode()) {
                    try {
                        String resolved = VoiceLiveClient.testLiveConnection(candidate);
                        MAIN.post(() -> {
                            if (!dialogOpen.get()) return;
                            testButton.setEnabled(true);
                            updateStatusBanner(statusView, "✓ Voz en vivo lista: " + candidate.provider
                                    + " (" + resolved + " · voz " + candidate.activeVoice() + ").", false);
                        });
                    } catch (Exception error) {
                        MAIN.post(() -> {
                            if (!dialogOpen.get()) return;
                            testButton.setEnabled(true);
                            updateStatusBanner(statusView, "✗ " + safeErrorMessage(error, "No se pudo conectar en vivo"), true);
                        });
                    }
                    return;
                }
                VoiceProvider helper = new VoiceProvider(candidate);
                VoiceProvider prev = activeHelperProvider.getAndSet(helper);
                if (prev != null) prev.close();
                try {
                    helper.testConnection();
                    MAIN.post(() -> {
                        if (!dialogOpen.get()) return;
                        checkTtsAvailability(owner, candidate.language, activeTestTts, (ok, ttsMessage) -> {
                            if (!dialogOpen.get()) return;
                            testButton.setEnabled(true);
                            if (ok) {
                                updateStatusBanner(statusView, "✓ Conexión OK con " + candidate.provider + " ("
                                        + candidate.activeModel() + ") · " + ttsMessage, false);
                            } else {
                                updateStatusBanner(statusView, "✓ API OK, pero falta voz: " + ttsMessage, true);
                            }
                        });
                    });
                } catch (Exception error) {
                    MAIN.post(() -> {
                        if (!dialogOpen.get()) return;
                        testButton.setEnabled(true);
                        updateStatusBanner(statusView, "✗ " + safeErrorMessage(error, "Error al conectar con la API"), true);
                    });
                } finally {
                    if (activeHelperProvider.compareAndSet(helper, null)) helper.close();
                }
            });
        });

        dialog.setOnShowListener(ignored -> {
            dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener(view -> {
                VoiceConfig next = readForm.get();
                if (!next.language.matches("[a-zA-Z]{2,3}(-[a-zA-Z]{2})?")) {
                    customLanguage.setVisibility(View.VISIBLE);
                    customLanguage.setError("Usa un código como es-ES o en-US");
                    return;
                }
                if (player != null && next.activeKey().isEmpty()) {
                    ("Gemini".equals(next.provider) ? geminiKey : grokKey).setError("Falta la clave API");
                    return;
                }
                if (!validModel(next.geminiLiveModel, true) || !validModel(next.grokLiveModel, false)
                        || !validModel(next.geminiModel, false) || !validModel(next.grokModel, false)) {
                    toast(owner, "Revisa los nombres de los modelos");
                    return;
                }
                try { next.save(owner); }
                catch (Exception error) { toast(owner, "No se pudieron guardar los ajustes"); return; }
                dialog.dismiss();
                if (player != null) {
                    startSession(owner, player, next);
                } else {
                    toast(owner, "Ajustes de traducción guardados");
                }
            });
        });
        dialog.show();
    }

    private static boolean validModel(String value, boolean allowAuto) {
        if (value == null || value.isEmpty()) return false;
        if (allowAuto && VoiceConfig.AUTO_MODEL.equals(value)) return true;
        return value.matches("[A-Za-z0-9._-]+");
    }

    private interface TtsCheckCallback {
        void onResult(boolean ok, String message);
    }

    private static void checkTtsAvailability(Context context, String langTag,
            AtomicReference<TextToSpeech> holder, TtsCheckCallback callback) {
        TextToSpeech prev = holder.getAndSet(null);
        if (prev != null) { prev.stop(); prev.shutdown(); }
        final TextToSpeech[] ref = new TextToSpeech[1];
        ref[0] = new TextToSpeech(context.getApplicationContext(), status -> MAIN.post(() -> {
            TextToSpeech tts = ref[0];
            try {
                if (status != TextToSpeech.SUCCESS) {
                    callback.onResult(false, "No se pudo iniciar el motor de voz de Android");
                    return;
                }
                String resolved = applyTtsLanguage(tts, langTag);
                if (resolved == null) {
                    callback.onResult(false, "Instala una voz de Android para " + langTag);
                } else {
                    callback.onResult(true, "Voz Android (" + resolved + ") lista");
                }
            } finally {
                if (holder.compareAndSet(tts, null) && tts != null) { tts.stop(); tts.shutdown(); }
            }
        }));
        holder.set(ref[0]);
    }

    static String applyTtsLanguage(TextToSpeech tts, String langTag) {
        if (tts == null || langTag == null || langTag.trim().isEmpty()) return null;
        String clean = langTag.trim();
        if (tts.setLanguage(Locale.forLanguageTag(clean)) >= 0) return clean;
        int dash = clean.indexOf('-');
        if (dash > 0) {
            String base = clean.substring(0, dash);
            if (tts.setLanguage(Locale.forLanguageTag(base)) >= 0) return base;
        }
        return null;
    }

    private static List<String> buildModelIds(String[] presets, String currentValue) {
        List<String> list = new ArrayList<>(Arrays.asList(presets));
        if (currentValue != null && !currentValue.trim().isEmpty() && !list.contains(currentValue.trim())) {
            int insertAt = list.contains(VoiceConfig.AUTO_MODEL) ? 1 : 0;
            list.add(insertAt, currentValue.trim());
        }
        list.add(VoiceConfig.CUSTOM_OPTION);
        return list;
    }

    private static List<String> buildModelLabels(List<String> ids) {
        List<String> labels = new ArrayList<>(ids.size());
        for (String id : ids) {
            labels.add(VoiceConfig.AUTO_MODEL.equals(id) ? VoiceConfig.AUTO_MODEL_LABEL : id);
        }
        return labels;
    }

    private static List<String> voiceLabels(String[][] voices) {
        List<String> labels = new ArrayList<>(voices.length);
        for (String[] entry : voices) labels.add(entry[1]);
        return labels;
    }

    private static void selectModelById(Spinner spinner, List<String> ids, EditText customField, String value) {
        int idx = value == null ? -1 : ids.indexOf(value.trim());
        if (idx >= 0 && idx < ids.size() - 1) {
            spinner.setSelection(idx);
            customField.setVisibility(View.GONE);
        } else {
            spinner.setSelection(ids.size() - 1);
            customField.setVisibility(View.VISIBLE);
        }
    }

    private static void bindCustomToggle(Spinner spinner, List<String> ids, EditText customField) {
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                customField.setVisibility(pos == ids.size() - 1 ? View.VISIBLE : View.GONE);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private static String readSelectedModelId(Spinner spinner, List<String> ids, EditText customField) {
        int pos = spinner.getSelectedItemPosition();
        if (pos >= 0 && pos < ids.size() - 1) {
            return ids.get(pos).trim();
        }
        return customField.getText().toString().trim();
    }

    private static void updateStatusBanner(TextView view, String text, boolean isError) {
        if (text == null || text.isEmpty()) {
            view.setVisibility(View.GONE);
            return;
        }
        view.setVisibility(View.VISIBLE);
        view.setText(text);
        view.setTextColor(isError ? Color.parseColor("#FF6B6B") : Color.parseColor("#4CAF50"));
    }

    private static TextView label(Context context, String text) {
        TextView title = new TextView(context);
        title.setText(text);
        int top = Math.round(8 * context.getResources().getDisplayMetrics().density);
        title.setPadding(0, top, 0, 0);
        return title;
    }

    private static EditText field(LinearLayout form, String labelText, String value, boolean secret) {
        form.addView(label(form.getContext(), labelText));
        EditText input = fieldInput(form.getContext(), labelText, value, secret);
        form.addView(input);
        return input;
    }

    private static EditText fieldInput(Context context, String hintAndDesc, String value, boolean secret) {
        EditText input = new EditText(context);
        input.setSingleLine(true);
        input.setHint(hintAndDesc);
        input.setInputType(InputType.TYPE_CLASS_TEXT | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS : 0));
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        }
        input.setText(value);
        input.setContentDescription(hintAndDesc);
        return input;
    }

    private static String safeErrorMessage(Exception error, String fallback) {
        if (error instanceof java.io.IOException && error.getMessage() != null && !error.getMessage().isEmpty()) {
            return error.getMessage();
        }
        return fallback;
    }

    private static void toast(Context owner, String text) {
        if (owner == null || text == null) return;
        Toast.makeText(owner.getApplicationContext(), text, Toast.LENGTH_LONG).show();
    }

    static final class Session implements Player.Listener {
        final Activity owner;
        final Player player;
        final VoiceConfig config;
        final VoiceProvider provider;
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        final AtomicInteger pending = new AtomicInteger(), utterances = new AtomicInteger();
        final AtomicInteger translatedChunks = new AtomicInteger(), consecutiveErrors = new AtomicInteger();
        final AtomicInteger epoch = new AtomicInteger();
        volatile boolean active = true, ready, speaking, buffering, paused, captured;
        volatile String activeLiveModel = "";
        TextToSpeech tts;
        VoiceAudioPlayer audioPlayer;
        VoiceLiveClient liveClient;
        boolean closed, ended;
        int sequence;

        private final Runnable idlePauseDisconnect = () -> {
            if (active && paused && liveClient != null) {
                Log.i(TAG, "Idle pause >25s: disconnecting Live WebSocket to save API usage");
                liveClient.pauseAndDisconnectIdle();
            }
        };

        Session(Activity owner, Player player, VoiceConfig config) {
            this.owner = owner; this.player = player; this.config = config;
            provider = new VoiceProvider(config);
        }

        boolean isLiveMode() { return config.isLiveMode(); }

        boolean isSpeaking() {
            if (!active || paused || buffering) return false;
            if (isLiveMode()) return audioPlayer != null && audioPlayer.isSpeaking();
            return speaking;
        }

        VoiceStreamPcm.Listener liveStreamListener() {
            return new VoiceStreamPcm.Listener() {
                @Override public void onTurnStart() {
                    if (liveClient != null && active && !paused && !buffering) liveClient.onTurnStart();
                }
                @Override public void onAudioFrame(byte[] pcm16k, int avgAbs) {
                    if (liveClient != null && active && !paused && !buffering) liveClient.onAudioFrame(pcm16k);
                }
                @Override public void onTurnEnd() {
                    if (liveClient != null && active && !paused && !buffering) liveClient.onTurnEnd();
                }
            };
        }

        String statusLine() {
            if (paused) return "En pausa (se reanuda automáticamente al reproducir)";
            if (buffering) return "Esperando carga del vídeo…";
            String modelName = isLiveMode() && !activeLiveModel.isEmpty() ? activeLiveModel : config.activeModelDisplay();
            int count = translatedChunks.get();
            String prefix = isLiveMode() ? "En vivo · " : "Activa · ";
            if (count > 0) {
                return prefix + config.provider + " (" + modelName + " → " + config.language
                        + ") · " + count + (count == 1 ? " intervención traducida" : " intervenciones traducidas");
            }
            return prefix + config.provider + " (" + modelName + " → " + config.language + ") · escuchando…";
        }

        void start() {
            Log.i(TAG, "Session start: mode=" + config.mode + " provider=" + config.provider
                    + " model=" + config.activeModel() + " lang=" + config.language);
            player.addListener(this);
            if (isLiveMode()) {
                startLive();
            } else {
                startClassic();
            }
        }

        private void startLive() {
            audioPlayer = new VoiceAudioPlayer();
            liveClient = new VoiceLiveClient(config, new VoiceLiveClient.Callback() {
                @Override public void onConnected(String resolvedModel) {
                    if (!active) return;
                    boolean firstConnect = !ready;
                    activeLiveModel = resolvedModel;
                    ready = true;
                    setStatus(statusLine(), false);
                    if (firstConnect) {
                        MAIN.post(() -> {
                            if (!active) return;
                            toast(owner, "Voz en vivo activada: " + config.provider + " (" + resolvedModel
                                    + " → " + config.language + ")");
                            MAIN.postDelayed(captureWatchdog, 15000);
                        });
                    }
                }

                @Override public void onAudioOutput(byte[] pcm, int sampleRate) {
                    if (!active || paused || buffering) return;
                    VoiceAudioPlayer p = audioPlayer;
                    if (p != null) p.enqueue(pcm, sampleRate);
                }

                @Override public void onTurnCompleted() {
                    if (!active) return;
                    translatedChunks.incrementAndGet();
                    setStatus(statusLine(), false);
                }

                @Override public void onReconnecting(String reason) {
                    if (!active) return;
                    setStatus(reason, false);
                }

                @Override public void onFatalError(String message) {
                    fail(message);
                }
            });
            liveClient.start();
        }

        private void startClassic() {
            tts = new TextToSpeech(owner.getApplicationContext(), status -> MAIN.post(() -> {
                if (!active) return;
                if (status != TextToSpeech.SUCCESS) {
                    Log.w(TAG, "TTS init failed: status=" + status);
                    fail("No se pudo iniciar la voz de Android");
                    return;
                }
                String resolvedLang = applyTtsLanguage(tts, config.language);
                if (resolvedLang == null) {
                    Log.w(TAG, "TTS language unavailable: " + config.language);
                    fail("Instala una voz de Android para " + config.language);
                    return;
                }
                tts.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                tts.setSpeechRate(1.06f);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) { speaking = active; }
                    @Override public void onDone(String id) {
                        int remaining = Math.max(0, utterances.decrementAndGet());
                        if (remaining == 0) speaking = false;
                        MAIN.post(Session.this::finishIfDone);
                    }
                    @Override public void onError(String id) {
                        Log.w(TAG, "TTS utterance error: id=" + id);
                        int remaining = Math.max(0, utterances.decrementAndGet());
                        if (remaining == 0) speaking = false;
                        if (consecutiveErrors.incrementAndGet() >= 3) {
                            fail("Error al reproducir la voz traducida");
                        } else {
                            MAIN.post(Session.this::finishIfDone);
                        }
                    }
                });
                ready = true;
                setStatus(statusLine(), false);
                Log.i(TAG, "TTS ready: lang=" + resolvedLang);
                toast(owner, "Traducción activada: " + config.provider + " (" + config.activeModel()
                        + " → " + config.language + ")");
                MAIN.postDelayed(captureWatchdog, 15000);
            }));
        }

        private final Runnable captureWatchdog = () -> {
            if (active && !paused && !captured) {
                Log.w(TAG, "Capture watchdog triggered: no PCM frames received in 15s");
                fail("No se pudo capturar el audio. Desactiva la salida directa/bit-perfect y prueba de nuevo.");
            }
        };

        void offer(byte[] wav) {
            if (!active || !ready || buffering || paused) return;
            captured = true;
            if (pending.get() >= 2) {
                Log.i(TAG, "Skipping chunk while API backlog is full (pending=" + pending.get() + ")");
                return;
            }
            pending.incrementAndGet();
            final int chunkEpoch = epoch.get();
            try {
                worker.execute(() -> {
                    if (!active || epoch.get() != chunkEpoch) { pending.decrementAndGet(); return; }
                    try {
                        String translated = provider.translate(wav);
                        if (!active || epoch.get() != chunkEpoch) { pending.decrementAndGet(); return; }
                        consecutiveErrors.set(0);
                        if (!translated.isEmpty()) {
                            translatedChunks.incrementAndGet();
                            setStatus(statusLine(), false);
                        }
                        queueDelivery(translated, chunkEpoch);
                    } catch (Exception error) {
                        pending.decrementAndGet();
                        if (!active || epoch.get() != chunkEpoch) return;
                        boolean fatal = error instanceof VoiceProvider.HttpException
                                && ((VoiceProvider.HttpException) error).isFatalConfigError();
                        int errors = consecutiveErrors.incrementAndGet();
                        Log.w(TAG, "Translation error (fatal=" + fatal + ", count=" + errors + "): "
                                + safeErrorMessage(error, error.getClass().getSimpleName()));
                        if (fatal || errors >= 2) {
                            fail(safeErrorMessage(error, "La API no devolvió una traducción válida"));
                        }
                    }
                });
            } catch (RejectedExecutionException ignored) { pending.decrementAndGet(); }
        }

        void queueDelivery(String text) { queueDelivery(text, epoch.get()); }

        void queueDelivery(String text, int chunkEpoch) {
            MAIN.post(() -> {
                try {
                    if (epoch.get() == chunkEpoch) speak(text);
                } finally {
                    pending.decrementAndGet();
                    finishIfDone();
                }
            });
        }

        private void speak(String text) {
            if (!active || !ready || buffering || paused || (!player.isPlaying() && !ended)
                    || text == null || text.isEmpty() || tts == null) return;
            if (text.length() > TextToSpeech.getMaxSpeechInputLength()) {
                text = text.substring(0, TextToSpeech.getMaxSpeechInputLength());
            }
            Bundle params = new Bundle();
            params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC);
            int mode;
            if (utterances.get() >= 2) {
                mode = TextToSpeech.QUEUE_FLUSH;
                utterances.set(1);
            } else {
                mode = TextToSpeech.QUEUE_ADD;
                utterances.incrementAndGet();
            }
            if (tts.speak(text, mode, params, "voice-" + (++sequence)) == TextToSpeech.ERROR) {
                utterances.set(0);
                speaking = false;
                fail("No se pudo leer la traducción");
            }
        }

        private void clearSpokenBacklog() {
            speaking = false;
            utterances.set(0);
            if (tts != null) tts.stop();
            if (audioPlayer != null) audioPlayer.flush();
        }

        void fail(String message) {
            if (!active) return;
            active = false;
            String text = message == null ? "Traducción detenida" : message;
            setStatus(text, true);
            Log.e(TAG, "Session failed: " + text);
            MAIN.post(() -> {
                if (current == this) current = null;
                toast(owner, text);
                close();
            });
        }

        void close() {
            if (closed) return;
            closed = true;
            active = false; ready = false; speaking = false; buffering = false; paused = false;
            MAIN.removeCallbacks(captureWatchdog);
            MAIN.removeCallbacks(idlePauseDisconnect);
            player.removeListener(this);
            provider.close();
            worker.shutdownNow();
            if (liveClient != null) { liveClient.close(); liveClient = null; }
            if (audioPlayer != null) { audioPlayer.close(); audioPlayer = null; }
            if (tts != null) { tts.stop(); tts.shutdown(); tts = null; }
        }

        @Override public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            if (!playWhenReady) {
                paused = true;
                setStatus(statusLine(), false);
                if (audioPlayer != null) audioPlayer.pause();
                if (tts != null) { speaking = false; utterances.set(0); tts.stop(); }
                MAIN.removeCallbacks(idlePauseDisconnect);
                MAIN.postDelayed(idlePauseDisconnect, IDLE_PAUSE_DISCONNECT_MS);
            } else if (paused) {
                paused = false;
                MAIN.removeCallbacks(idlePauseDisconnect);
                setStatus(statusLine(), false);
                if (audioPlayer != null) audioPlayer.resume();
                if (liveClient != null) liveClient.resumeIfNeeded();
            }
        }

        @Override public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_BUFFERING) {
                buffering = true;
                setStatus(statusLine(), false);
                if (audioPlayer != null) audioPlayer.pause();
                if (tts != null) { speaking = false; utterances.set(0); tts.stop(); }
                return;
            }
            if (state == Player.STATE_READY) {
                if (buffering) {
                    buffering = false;
                    setStatus(statusLine(), false);
                    if (!paused && audioPlayer != null) audioPlayer.resume();
                }
                return;
            }
            if (state == Player.STATE_IDLE) stop();
            if (state == Player.STATE_ENDED) { ended = true; finishIfDone(); }
        }

        private void finishIfDone() {
            if (current != this || !ended) return;
            if (isLiveMode()) {
                // Wait briefly for remaining dubbed audio to finish playing before stopping.
                if (audioPlayer == null || !audioPlayer.isSpeaking()) stop();
                else MAIN.postDelayed(this::finishIfDone, 400);
            } else if (pending.get() == 0 && utterances.get() == 0) {
                stop();
            }
        }

        @Override public void onPositionDiscontinuity(Player.PositionInfo before, Player.PositionInfo after, int reason) {
            if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                stop();
            } else if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                epoch.incrementAndGet();
                provider.cancelCurrent();
                if (liveClient != null) liveClient.onSeek();
                clearSpokenBacklog();
            }
        }
    }
}
