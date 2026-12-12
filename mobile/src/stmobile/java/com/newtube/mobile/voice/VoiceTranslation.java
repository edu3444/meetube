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

/** Experimental voice-over: only decoded player audio is sent; never captions or microphone. */
public final class VoiceTranslation {
    private static final String TAG = "VoiceTranslation";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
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
            return "Activa · " + session.config.provider + " (" + session.config.language + ")";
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
        message.append("Traduce el audio real del vídeo por fragmentos (con unos segundos de retraso) ")
                .append("usando la voz de Android.\n\n")
                .append("Proveedor: ").append(config.provider)
                .append("\nModelo: ").append(config.activeModel())
                .append("\nIdioma: ").append(VoiceConfig.languageDisplayName(config.language));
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
        setStatus("Iniciando " + config.provider + " (" + config.activeModel() + ")…", false);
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
        notice.setText("Al activar, el audio se envía al proveedor elegido y puede consumir saldo de tu API. "
                + "Las claves se guardan solo en esta app, fuera de las copias de seguridad.");
        notice.setPadding(0, 0, 0, pad / 2);
        form.addView(notice);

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
                boolean isCustom = pos == langLabels.size() - 1;
                customLanguage.setVisibility(isCustom ? View.VISIBLE : View.GONE);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        // Gemini section
        LinearLayout geminiSection = new LinearLayout(owner);
        geminiSection.setOrientation(LinearLayout.VERTICAL);
        EditText geminiKey = field(geminiSection, "Clave API Gemini", config.geminiKey, true);
        geminiSection.addView(label(owner, "Modelo Gemini"));
        List<String> geminiModels = buildModelOptions(VoiceConfig.GEMINI_MODELS, config.geminiModel);
        ArrayAdapter<String> geminiAdapter = new ArrayAdapter<>(owner,
                android.R.layout.simple_spinner_dropdown_item, geminiModels);
        Spinner geminiModelSpinner = new Spinner(owner);
        geminiModelSpinner.setContentDescription("Modelo Gemini");
        geminiModelSpinner.setAdapter(geminiAdapter);
        EditText customGeminiModel = fieldInput(owner, "Nombre del modelo Gemini", config.geminiModel, false);
        selectModelInSpinner(geminiModelSpinner, geminiModels, customGeminiModel, config.geminiModel);
        geminiSection.addView(geminiModelSpinner);
        geminiSection.addView(customGeminiModel);
        Button loadGeminiModelsBtn = new Button(owner);
        loadGeminiModelsBtn.setText("Cargar modelos de mi API Gemini");
        geminiSection.addView(loadGeminiModelsBtn);
        form.addView(geminiSection);

        // Grok section
        LinearLayout grokSection = new LinearLayout(owner);
        grokSection.setOrientation(LinearLayout.VERTICAL);
        EditText grokKey = field(grokSection, "Clave API Grok / xAI", config.grokKey, true);
        grokSection.addView(label(owner, "Modelo Grok (traducción)"));
        List<String> grokModels = buildModelOptions(VoiceConfig.GROK_MODELS, config.grokModel);
        ArrayAdapter<String> grokAdapter = new ArrayAdapter<>(owner,
                android.R.layout.simple_spinner_dropdown_item, grokModels);
        Spinner grokModelSpinner = new Spinner(owner);
        grokModelSpinner.setContentDescription("Modelo Grok");
        grokModelSpinner.setAdapter(grokAdapter);
        EditText customGrokModel = fieldInput(owner, "Nombre del modelo Grok", config.grokModel, false);
        selectModelInSpinner(grokModelSpinner, grokModels, customGrokModel, config.grokModel);
        grokSection.addView(grokModelSpinner);
        grokSection.addView(customGrokModel);
        Button loadGrokModelsBtn = new Button(owner);
        loadGrokModelsBtn.setText("Cargar modelos de mi API Grok");
        grokSection.addView(loadGrokModelsBtn);
        form.addView(grokSection);

        Runnable syncProviderSections = () -> {
            boolean isGemini = "Gemini".equals(providerSpinner.getSelectedItem());
            geminiSection.setVisibility(isGemini ? View.VISIBLE : View.GONE);
            grokSection.setVisibility(isGemini ? View.GONE : View.VISIBLE);
        };
        syncProviderSections.run();
        providerSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                syncProviderSections.run();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        bindCustomModelToggle(geminiModelSpinner, geminiModels, customGeminiModel);
        bindCustomModelToggle(grokModelSpinner, grokModels, customGrokModel);

        // Diagnostic test button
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

        // Helper to read current form values into a VoiceConfig
        java.util.function.Supplier<VoiceConfig> readForm = () -> {
            VoiceConfig next = new VoiceConfig();
            next.provider = providerSpinner.getSelectedItem().toString();
            int langPos = languageSpinner.getSelectedItemPosition();
            if (langPos >= 0 && langPos < VoiceConfig.LANGUAGES.length) {
                next.language = VoiceConfig.LANGUAGES[langPos][0];
            } else {
                next.language = customLanguage.getText().toString().trim();
            }
            next.geminiKey = geminiKey.getText().toString().trim();
            next.grokKey = grokKey.getText().toString().trim();
            next.geminiModel = readSelectedModel(geminiModelSpinner, geminiModels, customGeminiModel);
            next.grokModel = readSelectedModel(grokModelSpinner, grokModels, customGrokModel);
            return next;
        };

        View.OnClickListener loadModelsListener = button -> {
            boolean forGemini = button == loadGeminiModelsBtn;
            VoiceConfig currentForm = readForm.get();
            currentForm.provider = forGemini ? "Gemini" : "Grok";
            String key = forGemini ? currentForm.geminiKey : currentForm.grokKey;
            if (key.isEmpty()) {
                (forGemini ? geminiKey : grokKey).setError("Introduce tu clave API primero");
                return;
            }
            updateStatusBanner(statusView, "Cargando modelos desde " + currentForm.provider + "…", false);
            button.setEnabled(false);
            dialogExecutor.execute(() -> {
                VoiceProvider helper = new VoiceProvider(currentForm);
                VoiceProvider prev = activeHelperProvider.getAndSet(helper);
                if (prev != null) prev.close();
                try {
                    List<String> fetched = helper.listModels();
                    MAIN.post(() -> {
                        if (!dialogOpen.get()) return;
                        button.setEnabled(true);
                        if (fetched.isEmpty()) {
                            updateStatusBanner(statusView, "No se encontraron modelos compatibles en " + currentForm.provider, true);
                            return;
                        }
                        List<String> targetList = forGemini ? geminiModels : grokModels;
                        ArrayAdapter<String> targetAdapter = forGemini ? geminiAdapter : grokAdapter;
                        Spinner targetSpinner = forGemini ? geminiModelSpinner : grokModelSpinner;
                        EditText targetCustom = forGemini ? customGeminiModel : customGrokModel;
                        String preferred = forGemini ? currentForm.geminiModel : currentForm.grokModel;
                        targetList.clear();
                        targetList.addAll(fetched);
                        targetList.add(VoiceConfig.CUSTOM_OPTION);
                        targetAdapter.notifyDataSetChanged();
                        int match = fetched.indexOf(preferred);
                        targetSpinner.setSelection(match >= 0 ? match : 0);
                        targetCustom.setVisibility(View.GONE);
                        updateStatusBanner(statusView, "✓ " + fetched.size() + " modelos cargados desde "
                                + currentForm.provider + ". Elige el que quieras.", false);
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
            if (!candidate.activeModel().matches("[A-Za-z0-9._-]+")) {
                updateStatusBanner(statusView, "✗ Revisa el nombre del modelo", true);
                return;
            }
            updateStatusBanner(statusView, "Probando " + candidate.provider + " (" + candidate.activeModel()
                    + ") y voz (" + candidate.language + ")…", false);
            testButton.setEnabled(false);
            dialogExecutor.execute(() -> {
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
                if (!next.geminiModel.matches("[A-Za-z0-9._-]+") || !next.grokModel.matches("[A-Za-z0-9._-]+")) {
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

    private static List<String> buildModelOptions(String[] presets, String currentValue) {
        List<String> list = new ArrayList<>(Arrays.asList(presets));
        if (currentValue != null && !currentValue.trim().isEmpty() && !list.contains(currentValue.trim())) {
            list.add(0, currentValue.trim());
        }
        list.add(VoiceConfig.CUSTOM_OPTION);
        return list;
    }

    private static void selectModelInSpinner(Spinner spinner, List<String> items, EditText customField, String value) {
        int idx = value == null ? -1 : items.indexOf(value.trim());
        if (idx >= 0 && idx < items.size() - 1) {
            spinner.setSelection(idx);
            customField.setVisibility(View.GONE);
        } else {
            spinner.setSelection(items.size() - 1);
            customField.setVisibility(View.VISIBLE);
        }
    }

    private static void bindCustomModelToggle(Spinner spinner, List<String> items, EditText customField) {
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                boolean isCustom = pos == items.size() - 1;
                customField.setVisibility(isCustom ? View.VISIBLE : View.GONE);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private static String readSelectedModel(Spinner spinner, List<String> items, EditText customField) {
        int pos = spinner.getSelectedItemPosition();
        if (pos >= 0 && pos < items.size() - 1) {
            return items.get(pos).trim();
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
        volatile boolean active = true, ready, speaking, buffering;
        TextToSpeech tts;
        boolean closed, ended;
        int sequence;

        Session(Activity owner, Player player, VoiceConfig config) {
            this.owner = owner; this.player = player; this.config = config;
            provider = new VoiceProvider(config);
        }

        String statusLine() {
            if (buffering) return "Esperando carga del vídeo…";
            int count = translatedChunks.get();
            if (count > 0) {
                return "Activa · " + config.provider + " (" + config.activeModel() + " → " + config.language
                        + ") · " + count + (count == 1 ? " fragmento traducido" : " fragmentos traducidos");
            }
            return "Activa · " + config.provider + " (" + config.activeModel() + " → " + config.language
                    + ") · escuchando audio…";
        }

        void start() {
            Log.i(TAG, "Session start: provider=" + config.provider + " model=" + config.activeModel()
                    + " lang=" + config.language);
            player.addListener(this);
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

        volatile boolean captured;
        private final Runnable captureWatchdog = () -> {
            if (active && !captured) {
                Log.w(TAG, "Capture watchdog triggered: no PCM frames received in 15s");
                fail("No se pudo capturar el audio. Desactiva la salida directa/bit-perfect y prueba de nuevo.");
            }
        };

        void offer(byte[] wav) {
            if (!active || !ready || buffering) return;
            captured = true;
            if (pending.get() >= 2) {
                // Bound lag instead of killing translation when a chunk takes longer than 6s.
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
                        Log.i(TAG, "Chunk translated: nonEmpty=" + !translated.isEmpty()
                                + " total=" + translatedChunks.get());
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

        // Keep the work counted until the main thread has actually enqueued speech. Otherwise
        // an end-of-video event can close the session while its final delivery is still queued.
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
            if (!active || !ready || buffering || (!player.isPlaying() && !ended) || text == null || text.isEmpty()) return;
            if (text.length() > TextToSpeech.getMaxSpeechInputLength()) {
                text = text.substring(0, TextToSpeech.getMaxSpeechInputLength());
            }
            Bundle params = new Bundle();
            params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC);
            int mode;
            if (utterances.get() >= 2) {
                // Flush stale backlog and catch up with the newest translation instead of stopping.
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
            active = false; ready = false; speaking = false; buffering = false;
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
                buffering = true;
                setStatus(statusLine(), false);
                clearSpokenBacklog();
                return;
            }
            if (state == Player.STATE_READY) {
                if (buffering) {
                    buffering = false;
                    setStatus(statusLine(), false);
                }
                return;
            }
            if (state == Player.STATE_IDLE) stop();
            if (state == Player.STATE_ENDED) { ended = true; finishIfDone(); }
        }

        private void finishIfDone() {
            if (current == this && ended && pending.get() == 0 && utterances.get() == 0) stop();
        }

        @Override public void onPositionDiscontinuity(Player.PositionInfo before, Player.PositionInfo after, int reason) {
            if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                stop();
            } else if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                epoch.incrementAndGet();
                provider.cancelCurrent();
                clearSpokenBacklog();
            }
        }
    }
}
