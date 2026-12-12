package com.newtube.mobile.voice;

import android.content.Context;
import org.json.JSONObject;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Private configuration excluded from Android backup. Never printed or bundled. */
public final class VoiceConfig {
    public static final String CUSTOM_OPTION = "Otro (personalizado)…";

    /** {bcp47Code, spanishDisplayLabel, englishPromptName} */
    public static final String[][] LANGUAGES = new String[][] {
            {"es-ES", "Español (España)", "Spanish (Spain)"},
            {"es-MX", "Español (Latinoamérica)", "Spanish (Latin America)"},
            {"en-US", "Inglés (EE. UU.)", "English"},
            {"en-GB", "Inglés (Reino Unido)", "English (UK)"},
            {"fr-FR", "Francés", "French"},
            {"de-DE", "Alemán", "German"},
            {"it-IT", "Italiano", "Italian"},
            {"pt-BR", "Portugués (Brasil)", "Portuguese (Brazil)"},
            {"pt-PT", "Portugués (Portugal)", "Portuguese (Portugal)"},
            {"ro-RO", "Rumano", "Romanian"},
            {"ca-ES", "Catalán", "Catalan"},
            {"ja-JP", "Japonés", "Japanese"},
            {"ko-KR", "Coreano", "Korean"},
            {"zh-CN", "Chino mandarín", "Chinese (Mandarin)"},
            {"ru-RU", "Ruso", "Russian"},
            {"ar-SA", "Árabe", "Arabic"},
            {"hi-IN", "Hindi", "Hindi"}
    };

    public static final String[] GEMINI_MODELS = new String[] {
            "gemini-flash-latest",
            "gemini-flash-lite-latest",
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-2.5-pro",
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash"
    };

    public static final String[] GROK_MODELS = new String[] {
            "grok-4.20-non-reasoning",
            "grok-4.20-0309-non-reasoning",
            "grok-4.20-reasoning",
            "grok-4-fast-non-reasoning",
            "grok-4",
            "grok-3-mini"
    };

    public String provider = "Gemini";
    public String language = "es-ES";
    public String geminiKey = "", grokKey = "";
    public String geminiModel = "gemini-flash-latest", grokModel = "grok-4.20-non-reasoning";

    public String activeKey() {
        return "Gemini".equals(provider) ? geminiKey : grokKey;
    }

    public String activeModel() {
        return "Gemini".equals(provider) ? geminiModel : grokModel;
    }

    public VoiceConfig copy() {
        VoiceConfig clone = new VoiceConfig();
        clone.provider = provider;
        clone.language = language;
        clone.geminiKey = geminiKey;
        clone.grokKey = grokKey;
        clone.geminiModel = geminiModel;
        clone.grokModel = grokModel;
        return clone;
    }

    public static int languagePresetIndex(String code) {
        if (code == null || code.trim().isEmpty()) return 0;
        String normalized = code.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < LANGUAGES.length; i++) {
            if (LANGUAGES[i][0].toLowerCase(Locale.ROOT).equals(normalized)) return i;
        }
        // Match bare two-letter tags (e.g. "es" -> "es-ES", "en" -> "en-US") to their primary preset.
        if (!normalized.contains("-")) {
            for (int i = 0; i < LANGUAGES.length; i++) {
                if (LANGUAGES[i][0].toLowerCase(Locale.ROOT).startsWith(normalized + "-")) return i;
            }
        }
        return -1;
    }

    public static String languageDisplayName(String code) {
        int index = languagePresetIndex(code);
        if (index >= 0) return LANGUAGES[index][1] + " (" + LANGUAGES[index][0] + ")";
        return code == null ? "" : code;
    }

    public static String languagePromptName(String code) {
        int index = languagePresetIndex(code);
        if (index >= 0) return LANGUAGES[index][2] + " (" + LANGUAGES[index][0] + ")";
        return code == null || code.trim().isEmpty() ? "Spanish (es-ES)" : code.trim();
    }

    private static File file(Context context) {
        return new File(context.getNoBackupFilesDir(), "voice-translation.json");
    }

    public static VoiceConfig load(Context context) {
        VoiceConfig config = new VoiceConfig();
        try {
            if (!file(context).isFile()) return config;
            byte[] data;
            try (java.io.FileInputStream input = new java.io.FileInputStream(file(context));
                 java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (output.size() + count > 32768) throw new java.io.IOException("Settings too large");
                    output.write(buffer, 0, count);
                }
                data = output.toByteArray();
            }
            JSONObject json = new JSONObject(new String(data, StandardCharsets.UTF_8));
            config.provider = json.optString("provider", config.provider);
            config.language = json.optString("language", config.language);
            config.geminiKey = json.optString("geminiKey", "");
            config.grokKey = json.optString("grokKey", "");
            config.geminiModel = json.optString("geminiModel", config.geminiModel);
            config.grokModel = json.optString("grokModel", config.grokModel);
            if ("grok-4.7".equals(config.grokModel)) {
                config.grokModel = "grok-4.20-non-reasoning";
            }
        } catch (Exception ignored) { /* corrupted settings: ask for keys again */ }
        return config;
    }

    public void save(Context context) throws Exception {
        JSONObject json = new JSONObject().put("provider", provider).put("language", language)
                .put("geminiKey", geminiKey).put("grokKey", grokKey)
                .put("geminiModel", geminiModel).put("grokModel", grokModel);
        android.util.AtomicFile atomic = new android.util.AtomicFile(file(context));
        java.io.FileOutputStream out = atomic.startWrite();
        try {
            out.write(json.toString().getBytes(StandardCharsets.UTF_8));
            atomic.finishWrite(out);
        } catch (Exception error) {
            atomic.failWrite(out);
            throw error;
        }
    }
}
