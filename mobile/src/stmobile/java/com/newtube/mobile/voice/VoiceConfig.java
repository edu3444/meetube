package com.newtube.mobile.voice;

import android.content.Context;
import org.json.JSONObject;
import java.io.File;
import java.nio.charset.StandardCharsets;

/** Private configuration excluded from Android backup. Never printed or bundled. */
public final class VoiceConfig {
    public String provider = "Gemini";
    public String language = "es";
    public String geminiKey = "", grokKey = "";
    public String geminiModel = "gemini-flash-latest", grokModel = "grok-4.7";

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
