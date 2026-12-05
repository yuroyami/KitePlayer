package io.github.yuroyami.kiteplayer.session

import android.media.session.PlaybackState
import io.github.yuroyami.kiteplayer.PlaybackStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What a session shows and answers while a library service holds it (#644). */
class LibrarySessionTest {

    private val playing = MediaSessionState(
        phase = MediaSessionPhase.Playing,
        position = 5.seconds,
        duration = 60.seconds,
        speed = 1.0,
        canSeek = true,
        hasVideo = false,
        title = "A Holiday",
        artist = null,
        album = null,
        hasNext = false,
        hasPrevious = false,
    )

    private val pickActions = PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PLAY_FROM_SEARCH

    @Test
    fun aSessionUnderALibraryOffersPickAndSearch() {
        val actions = sessionPlaybackFor(playing, emptyList(), library = true).actions
        assertEquals(pickActions, actions and pickActions)
        assertEquals(actionsFor(playing), actions and pickActions.inv())
    }

    @Test
    fun aSessionWithoutALibraryOffersNeither() {
        assertEquals(0L, sessionPlaybackFor(playing, emptyList()).actions and pickActions)
    }

    @Test
    fun aPendingPickShowsConnectingAndStandsStill() {
        val pending = sessionPlaybackFor(playing, emptyList(), library = true, pickPending = true)
        assertEquals(PlaybackState.STATE_CONNECTING, pending.state)
        assertEquals(0f, pending.speed)
        val done = sessionPlaybackFor(playing, emptyList(), library = true, pickPending = false)
        assertEquals(PlaybackState.STATE_PLAYING, done.state)
        assertEquals(1f, done.speed)
    }

    @Test
    fun onlyAnUnansweredPlayGoesToTheLibrary() {
        assertTrue(libraryAnswers(delivered = false, play = true, libraryHosted = true))
        assertFalse(libraryAnswers(delivered = true, play = true, libraryHosted = true), "the app's own handler wins")
        assertFalse(libraryAnswers(delivered = false, play = false, libraryHosted = true), "a prepare is not answered")
        assertFalse(libraryAnswers(delivered = false, play = true, libraryHosted = false), "no library, no pick")
    }

    @Test
    fun anIdleSessionWithASavedItemIsPaused() {
        val idle = libraryIdlePlayback(saved = true)
        assertEquals(PlaybackState.STATE_PAUSED, idle.state)
        assertEquals(PlaybackState.ACTION_PLAY or pickActions, idle.actions)
    }

    @Test
    fun anIdleSessionWithNothingSavedIsNone() {
        val idle = libraryIdlePlayback(saved = false)
        assertEquals(PlaybackState.STATE_NONE, idle.state)
        assertEquals(PlaybackState.ACTION_PLAY or pickActions, idle.actions)
    }

    @Test
    fun theNotificationShowsBufferingWhilePicking() {
        val paused = MediaNotificationContent(PlaybackStatus.Paused, "A Holiday", null, hasPrevious = false, hasNext = false, artwork = null)
        assertEquals(PlaybackStatus.Buffering, paused.whilePicking(true).status)
        assertTrue(paused.whilePicking(true).status.isActive, "a pick keeps the service in the foreground")
        assertEquals(paused, paused.whilePicking(false))
    }
}
