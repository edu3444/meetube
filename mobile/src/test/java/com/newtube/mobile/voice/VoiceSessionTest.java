package com.newtube.mobile.voice;

import android.app.Activity;
import androidx.media3.common.Player;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.LooperMode;
import java.lang.reflect.Proxy;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@LooperMode(LooperMode.Mode.PAUSED)
public class VoiceSessionTest {
    @After public void cleanup() {
        VoiceTranslation.stop();
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
    }

    @Test public void endOfVideoWaitsForDeliveryAlreadyQueuedOnMainThread() throws Exception {
        VoiceTranslation.Session session = session(VoiceConfig.MODE_CLASSIC);
        session.pending.set(1);
        session.queueDelivery("");
        session.onPlaybackStateChanged(Player.STATE_ENDED);
        assertTrue("queued delivery is still pending", session.active);
        assertEquals(1, session.pending.get());
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(0, session.pending.get());
        assertFalse("session drains only after delivery", session.active);
    }

    @Test public void bufferingPausesCaptureWithoutKillingSessionAndResumesOnReady() throws Exception {
        VoiceTranslation.Session session = session(VoiceConfig.MODE_LIVE);
        session.onPlaybackStateChanged(Player.STATE_BUFFERING);
        assertTrue(session.active);
        assertTrue(session.buffering);
        assertFalse(session.closed);
        session.onPlaybackStateChanged(Player.STATE_READY);
        assertTrue(session.active);
        assertFalse(session.buffering);
    }

    @Test public void pauseSuspendsCaptureAndResumesAutomaticallyOnPlay() throws Exception {
        VoiceTranslation.Session session = session(VoiceConfig.MODE_LIVE);
        session.ready = true;
        session.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST);
        assertTrue("session stays alive across pause for whole-video dubbing", session.active);
        assertTrue(session.paused);
        session.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST);
        assertTrue(session.active);
        assertFalse(session.paused);
    }

    @Test public void seekAdvancesEpochToDropStaleAudioWithoutStoppingSession() throws Exception {
        VoiceTranslation.Session session = session(VoiceConfig.MODE_LIVE);
        int before = session.epoch.get();
        session.onPositionDiscontinuity(null, null, Player.DISCONTINUITY_REASON_SEEK);
        assertTrue(session.active);
        assertEquals(before + 1, session.epoch.get());
    }

    @Test public void autoTransitionStopsSessionForNextVideo() throws Exception {
        VoiceTranslation.Session session = session(VoiceConfig.MODE_LIVE);
        session.onPositionDiscontinuity(null, null, Player.DISCONTINUITY_REASON_AUTO_TRANSITION);
        assertFalse(session.active);
    }

    private static VoiceTranslation.Session session(String mode) throws Exception {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> {
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == int.class) return 0;
                    if (method.getReturnType() == long.class) return 0L;
                    if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                    return null;
                });
        VoiceConfig config = new VoiceConfig();
        config.mode = mode;
        VoiceTranslation.Session session = new VoiceTranslation.Session(activity, player, config);
        java.lang.reflect.Field current = VoiceTranslation.class.getDeclaredField("current");
        current.setAccessible(true); current.set(null, session);
        return session;
    }
}
