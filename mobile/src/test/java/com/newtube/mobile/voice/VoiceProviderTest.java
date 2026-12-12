package com.newtube.mobile.voice;

import android.app.Application;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.MediaType;
import okio.Buffer;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class VoiceProviderTest {
    @Test public void geminiUploadsAudioAndReadsOnlyNonThoughtText() throws Exception {
        VoiceConfig config = new VoiceConfig(); config.geminiKey = "test-key";
        List<Request> requests = new ArrayList<>();
        VoiceProvider provider = new VoiceProvider(config, client(requests,
                "{\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"private reasoning\"},{\"text\":\"Hola\"}]}}]}"));
        assertEquals("Hola", provider.translate(new byte[] {1, 2, 3}));
        Request request = requests.get(0);
        assertEquals("test-key", request.header("x-goog-api-key"));
        Buffer body = new Buffer(); request.body().writeTo(body);
        JSONObject audio = new JSONObject(body.readUtf8()).getJSONArray("contents").getJSONObject(0)
                .getJSONArray("parts").getJSONObject(1).getJSONObject("inlineData");
        assertEquals("audio/wav", audio.getString("mimeType"));
        assertEquals("AQID", audio.getString("data"));
        provider.close();
    }

    @Test public void grokTranscribesAudioThenTranslatesText() throws Exception {
        VoiceConfig config = new VoiceConfig(); config.provider = "Grok"; config.grokKey = "test-key";
        List<Request> requests = new ArrayList<>();
        VoiceProvider provider = new VoiceProvider(config, client(requests, "{\"text\":\"Hello\"}",
                "{\"choices\":[{\"message\":{\"content\":\"Hola\"}}]}"));
        assertEquals("Hola", provider.translate(new byte[] {1, 2, 3}));
        assertEquals("/v1/stt", requests.get(0).url().encodedPath());
        assertEquals("Bearer test-key", requests.get(0).header("Authorization"));
        assertEquals("/v1/chat/completions", requests.get(1).url().encodedPath());
        Buffer body = new Buffer(); requests.get(1).body().writeTo(body);
        assertEquals("Hello", new JSONObject(body.readUtf8()).getJSONArray("messages")
                .getJSONObject(1).getString("content"));
        provider.close();
    }

    @Test public void listModelsFiltersGeminiAndGrokResponses() throws Exception {
        VoiceConfig gemini = new VoiceConfig(); gemini.provider = "Gemini"; gemini.geminiKey = "k";
        List<Request> geminiReqs = new ArrayList<>();
        VoiceProvider gp = new VoiceProvider(gemini, client(geminiReqs,
                "{\"models\":[{\"name\":\"models/gemini-2.5-flash\",\"supportedGenerationMethods\":[\"generateContent\"]},"
                        + "{\"name\":\"models/text-embedding-004\",\"supportedGenerationMethods\":[\"embedContent\"]},"
                        + "{\"name\":\"models/gemini-3.8-flash\",\"supportedGenerationMethods\":[\"generateContent\"]}]}"));
        List<String> geminiModels = gp.listModels();
        assertEquals(2, geminiModels.size());
        assertTrue(geminiModels.contains("gemini-2.5-flash"));
        assertTrue(geminiModels.contains("gemini-3.8-flash"));
        gp.close();

        VoiceConfig grok = new VoiceConfig(); grok.provider = "Grok"; grok.grokKey = "k";
        List<Request> grokReqs = new ArrayList<>();
        VoiceProvider xp = new VoiceProvider(grok, client(grokReqs,
                "{\"data\":[{\"id\":\"grok-4.20-non-reasoning\"},{\"id\":\"grok-2-image\"},{\"id\":\"grok-4\"}]}"));
        List<String> grokModels = xp.listModels();
        assertEquals(2, grokModels.size());
        assertEquals("grok-4.20-non-reasoning", grokModels.get(0));
        assertTrue(grokModels.contains("grok-4"));
        xp.close();
    }

    @Test public void testConnectionUsesTextOnlyEndpoint() throws Exception {
        VoiceConfig config = new VoiceConfig(); config.geminiKey = "test-key";
        List<Request> requests = new ArrayList<>();
        VoiceProvider provider = new VoiceProvider(config, client(requests,
                "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"OK\"}]}}]}"));
        provider.testConnection();
        assertEquals(1, requests.size());
        assertTrue(requests.get(0).url().encodedPath().contains(":generateContent"));
        provider.close();
    }

    @Test public void closedSessionNeverSendsAnotherRequest() throws Exception {
        List<Request> requests = new ArrayList<>();
        VoiceProvider provider = new VoiceProvider(new VoiceConfig(), client(requests, "{}"));
        provider.close();
        try { provider.translate(new byte[] {1}); fail("must reject cancelled work"); }
        catch (IOException expected) { assertTrue(requests.isEmpty()); }
    }

    @Test public void httpErrorDoesNotExposeServerBodyAndIsNotRetried() throws Exception {
        List<Request> requests = new ArrayList<>();
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            requests.add(chain.request());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(401).message("Unauthorized")
                    .body(ResponseBody.create(MediaType.parse("application/json"), "secret-server-data")).build();
        }).build();
        VoiceProvider provider = new VoiceProvider(new VoiceConfig(), client);
        try { provider.translate(new byte[] {1}); fail("must reject 401"); }
        catch (IOException expected) {
            assertTrue(expected.getMessage().contains("401"));
            assertFalse(expected.getMessage().contains("secret-server-data"));
            assertEquals(1, requests.size());
        } finally { provider.close(); }
    }

    @Test public void httpErrorExposesStructuredCodeWithoutLeakingRawMessage() throws Exception {
        List<Request> requests = new ArrayList<>();
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            requests.add(chain.request());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(400).message("Bad Request")
                    .body(ResponseBody.create(MediaType.parse("application/json"),
                            "{\"error\":{\"status\":\"INVALID_ARGUMENT\",\"message\":\"secret-user-info\","
                                    + "\"details\":[{\"reason\":\"API_KEY_INVALID\"}]}}")).build();
        }).build();
        VoiceProvider provider = new VoiceProvider(new VoiceConfig(), client);
        try { provider.translate(new byte[] {1}); fail("must reject 400"); }
        catch (IOException expected) {
            assertTrue(expected.getMessage().contains("API_KEY_INVALID"));
            assertFalse(expected.getMessage().contains("secret-user-info"));
            assertEquals(1, requests.size());
        } finally { provider.close(); }
    }

    @Test public void configPersistsInPrivateNoBackupDirectoryAndResolvesLanguages() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        VoiceConfig config = new VoiceConfig(); config.grokKey = "local-test-key";
        config.language = "fr-FR"; config.save(app);
        assertTrue(new java.io.File(app.getNoBackupFilesDir(), "voice-translation.json").isFile());
        VoiceConfig read = VoiceConfig.load(app);
        assertEquals("local-test-key", read.grokKey);
        assertEquals("fr-FR", read.language);
        assertEquals(0, VoiceConfig.languagePresetIndex("es"));
        assertTrue(VoiceConfig.languagePromptName("es").contains("Spanish"));
        assertEquals(-1, VoiceConfig.languagePresetIndex("nl-NL"));
    }

    private static OkHttpClient client(List<Request> requests, String... responses) {
        return new OkHttpClient.Builder().addInterceptor(chain -> {
            int index = requests.size(); requests.add(chain.request());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body(ResponseBody.create(MediaType.parse("application/json"), responses[index])).build();
        }).build();
    }
}
