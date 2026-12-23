package io.github.yuroyami.kiteplayer.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import io.github.yuroyami.kiteplayer.KitePlayer;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * The Android media session, written in Java (#1222). The Android classes on a host are stubs that
 * run nothing, so this builds the options and compiles the calls that attach the session.
 */
public class MediaSessionJavaTest {

    private interface Attach {
        KitePlayerMediaSession to(KitePlayer player, Context context, MediaNotificationOptions options);
    }

    @Test
    public void javaBuildsTheOptions() {
        List<Object> told = new ArrayList<>();
        MediaNotificationOptions options = new MediaNotificationOptionsBuilder(7)
                .channelId("music")
                .channelName("Music")
                .notificationId(3)
                .pausedForegroundTimeoutMillis(600_000)
                .wakeLocks(WakeLockPolicy.Local)
                .onDismissed(told::add)
                .onForegroundRefused(told::add)
                .build();
        assertEquals(7, options.getSmallIcon());
        assertEquals("music", options.getChannelId());
        assertEquals("Music", options.getChannelName());
        assertEquals(3, options.getNotificationId());
        assertEquals(WakeLockPolicy.Local, options.getWakeLocks());
        assertTrue(options.toString(), options.toString().contains("10m"));
        options.getOnDismissed().invoke(MediaNotificationDismissal.Swiped);
        assertEquals(MediaNotificationDismissal.Swiped, told.get(0));
    }

    @Test
    public void aRefusedValueNamesItselfAtOnce() {
        assertThrows(IllegalArgumentException.class, () -> new MediaNotificationOptionsBuilder(0));
        assertThrows(IllegalArgumentException.class, () -> new MediaNotificationOptionsBuilder(7).notificationId(0));
    }

    @Test
    public void javaCanWriteEachAttach() {
        Attach simple = (player, context, options) -> KitePlayerMediaSession.attach(player, context);
        Attach withNotification = KitePlayerMediaSession::attach;
        Attach whole = (player, context, options) -> KitePlayerMediaSession.attach(
                player, context, options, BackgroundPolicy.ContinueAudio, new InterruptionPolicy(), 30_000);
        assertNotNull(simple);
        assertNotNull(withNotification);
        assertNotNull(whole);
    }
}
