package io.github.yuroyami.kiteplayer.session

import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.view.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a play button does after Android stopped the application (#1332), and what a car reads (#1317). */
class MediaButtonResumeTest {

    @Test
    fun aPlayKeyStartsPlaybackOnceForEachPress() {
        for (key in listOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)) {
            assertTrue(keyStartsPlayback(key, KeyEvent.ACTION_DOWN, 0))
            assertFalse(keyStartsPlayback(key, KeyEvent.ACTION_UP, 0), "the release is the same press")
            assertFalse(keyStartsPlayback(key, KeyEvent.ACTION_DOWN, 1), "so is a held key")
        }
        for (key in listOf(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_STOP)) {
            assertFalse(keyStartsPlayback(key, KeyEvent.ACTION_DOWN, 0))
        }
    }

    @Test
    fun onlyAResumptionServiceIsStarted() {
        val loader = javaClass.classLoader
        assertTrue(isResumptionService(KitePlayerLibraryService::class.java.name, loader))
        assertFalse(isResumptionService(KitePlayerMediaService::class.java.name, loader))
        assertFalse(isResumptionService("com.example.Gone", loader))
    }

    @Test
    fun theServiceHasToDeclareTheMediaType() {
        assertTrue(playsMedia(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION))
        assertFalse(playsMedia(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION))
        assertFalse(playsMedia(0))
    }

    @Test
    fun theSecondLineOfTheDescriptionIsTheArtist() {
        val texts = metadataTexts(MediaSessionMetadata(title = "Song", artist = "Band", album = "Record", duration = null, hasVideo = false, mediaId = "song-7"))
        assertEquals("Song", texts[MediaMetadata.METADATA_KEY_DISPLAY_TITLE])
        assertEquals("Band", texts[MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE])
        assertEquals("Record", texts[MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION])
        assertEquals("Band", texts[MediaMetadata.METADATA_KEY_ARTIST])
        assertEquals("song-7", texts[MediaMetadata.METADATA_KEY_MEDIA_ID])
    }
}
