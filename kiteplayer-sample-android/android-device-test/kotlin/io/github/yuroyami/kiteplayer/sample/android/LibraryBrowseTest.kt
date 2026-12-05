package io.github.yuroyami.kiteplayer.sample.android

import android.content.ComponentName
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.yuroyami.kiteplayer.sample.shared.SampleLibrary
import io.github.yuroyami.kiteplayer.session.MediaLibrary
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Browses the sample's library service as a car does, then picks a song (#644). The app itself
 * connects, which the service always lets in, so no car is needed.
 */
@RunWith(AndroidJUnit4::class)
class LibraryBrowseTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val main = Handler(Looper.getMainLooper())
    private var browser: MediaBrowser? = null

    @After
    fun closeEverything() {
        instrumentation.runOnMainSync {
            browser?.disconnect()
            ResumedPlayer.close()
        }
    }

    @Test
    fun aCarBrowsesTheTreeAndAPickPlays() {
        val connected = AtomicReference<Boolean?>(null)
        instrumentation.runOnMainSync {
            browser = MediaBrowser(
                context,
                ComponentName(context, SampleLibraryService::class.java),
                object : MediaBrowser.ConnectionCallback() {
                    override fun onConnected() = connected.set(true)

                    override fun onConnectionFailed() = connected.set(false)
                },
                null,
            ).also { it.connect() }
        }
        check(await("the connection") { connected.get() }) { "the service refused the app itself" }
        val browser = checkNotNull(browser)
        check(browser.root == MediaLibrary.ROOT_ID) { "the root was ${browser.root}" }

        val top = children(browser, MediaLibrary.ROOT_ID)
        check(top.map { it.mediaId } == listOf(SampleLibrary.SONGS, SampleLibrary.COLLECTIONS)) { "the top level was ${top.map { it.mediaId }}" }
        check(top.all { it.isBrowsable }) { "the top level holds more than folders" }

        val songs = children(browser, SampleLibrary.SONGS)
        check(songs.isNotEmpty() && songs.all { it.isPlayable }) { "the songs folder was $songs" }

        val controller = MediaController(context, browser.sessionToken)
        instrumentation.runOnMainSync { controller.transportControls.playFromMediaId(songs.first().mediaId, null) }
        await("the picked song playing") { controller.playbackState?.state?.takeIf { it == PlaybackState.STATE_PLAYING } }
        check(controller.metadata?.description?.title?.toString() == songs.first().description.title?.toString()) {
            "the session shows ${controller.metadata?.description?.title}, not the picked song"
        }
    }

    private fun children(browser: MediaBrowser, parentId: String): List<MediaBrowser.MediaItem> {
        val loaded = AtomicReference<List<MediaBrowser.MediaItem>?>(null)
        val failed = AtomicBoolean(false)
        val callback = object : MediaBrowser.SubscriptionCallback() {
            override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowser.MediaItem>) = loaded.set(children.toList())

            override fun onError(parentId: String) = failed.set(true)
        }
        main.post { browser.subscribe(parentId, callback) }
        val result = await("the children of $parentId") {
            check(!failed.get()) { "the children of $parentId failed to load" }
            loaded.get()
        }
        main.post { browser.unsubscribe(parentId) }
        return result
    }

    private fun <T : Any> await(what: String, read: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS
        while (SystemClock.uptimeMillis() < deadline) {
            read()?.let { return it }
            SystemClock.sleep(POLL_MILLIS)
        }
        throw AssertionError("timed out waiting for $what")
    }

    private companion object {
        const val TIMEOUT_MILLIS = 20_000L
        const val POLL_MILLIS = 200L
    }
}
