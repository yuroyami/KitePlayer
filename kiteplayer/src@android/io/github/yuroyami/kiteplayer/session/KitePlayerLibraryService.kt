@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.session

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlayerMemento
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Shows a [MediaLibrary] in Android Auto and Android Automotive, and plays what the driver picks
 * (#644).
 *
 * The app subclasses it, returns its library from [createLibrary] and its player from [player], and
 * declares the subclass in its `AndroidManifest.xml` in place of a [KitePlayerResumptionService],
 * exported, because the car connects to it. It is a resumption service too, so the media resume
 * card keeps working. `docs/media-library.md` has the manifest entries a car needs.
 *
 * - The service holds one media session for its whole life. Each [KitePlayerMediaSession] made while
 *   it runs borrows that session, and the newest one drives it.
 * - A pick or a search goes first to a [MediaRequest] handler the app registered. Without one, the
 *   library's [MediaLibrary.pick] plays on the player whose session the car controls.
 * - With no player yet, a pick calls [player] first. [player] must attach a media session and
 *   register its request handlers before it returns.
 * - Only callers that [acceptsClient] lets in may browse. Any other app gets no root.
 *
 * A subclass that overrides `onCreate` or `onDestroy` calls super.
 */
public abstract class KitePlayerLibraryService : KitePlayerResumptionService() {

    private val main = Handler(Looper.getMainLooper())
    private var scope: CoroutineScope? = null
    private var libraryBrowser: LibraryBrowser? = null

    /**
     * The library to show. Called once in `onCreate`, on the main thread. Android may create this
     * service many times in one process, so return the app's one library object, not a new one.
     */
    public abstract fun createLibrary(): MediaLibrary

    /**
     * The player a pick or a resume plays on, on the main thread. Called only when no media session
     * is attached, never merely because a car connected. Return the app's player, or a new one with
     * `attachMediaSession` called and its request handlers registered. The app closes it; this
     * service never does.
     */
    public abstract fun player(): KitePlayer

    /**
     * Whether [packageName], running as [uid], may browse the library. Called inside `onGetRoot`.
     *
     * By default: this app, the system, a caller Android trusts for media control, and the known
     * car, voice and watch apps by their signing certificate. Before Android 9 a caller trusted for
     * media control is one that holds the `MEDIA_CONTENT_CONTROL` permission.
     */
    public open fun acceptsClient(packageName: String, uid: Int): Boolean = defaultAcceptsClient(
        uid = uid,
        ownUid = Process.myUid(),
        sdk = Build.VERSION.SDK_INT,
        trusted = ::callerIsTrusted,
        holdsMediaControl = {
            packageManager.checkPermission(Manifest.permission.MEDIA_CONTENT_CONTROL, packageName) == PackageManager.PERMISSION_GRANTED
        },
        known = { KnownCallers.isKnown(packageManager, packageName) },
    )

    /**
     * The resume card or a car pressed play with nothing playing. By default this calls [player],
     * restores [memento] on it and plays. The session the player attaches takes over the one this
     * service holds.
     */
    override fun onResume(memento: PlayerMemento) {
        val player = player()
        resumeScope.launch {
            runCatching {
                player.restore(memento)
                player.play()
            }.onFailure { KiteLog.log(TAG, "the saved state did not play again: $it") }
        }
    }

    override fun onCreate() {
        val browser = LibraryBrowser(createLibrary())
        libraryBrowser = browser
        val own = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = own
        own.launch { browser.changes.collect { parentId -> main.post { notifyChildrenChanged(parentId) } } }
        super.onCreate()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope?.cancel()
        scope = null
        libraryBrowser?.close()
        libraryBrowser = null
    }

    override fun hostIdle(): HostIdle? = libraryBrowser?.let { LibraryIdle(it) }

    final override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot? {
        val recent = rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true
        return when (libraryRootAnswer(recent) { acceptsClient(clientPackageName, clientUid) }) {
            LibraryRootAnswer.Recent -> super.onGetRoot(clientPackageName, clientUid, rootHints)
            LibraryRootAnswer.Library -> BrowserRoot(MediaLibrary.ROOT_ID, null)
            LibraryRootAnswer.Refused -> {
                KiteLog.log(TAG, "$clientPackageName may not browse the library")
                null
            }
        }
    }

    final override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowser.MediaItem>>) {
        if (parentId == RECENT_ROOT) {
            super.onLoadChildren(parentId, result)
            return
        }
        val browser = libraryBrowser
        val own = scope
        if (browser == null || own == null) {
            result.sendResult(null)
            return
        }
        // The hints exist only on this call's own stack.
        val request = libraryRequestFor(parentId, libraryHints(browserRootHints))
        result.detach()
        own.launch {
            var items: MutableList<MediaBrowser.MediaItem>? = null
            // A detached result that is never sent leaves the car at "Loading" for ever (#1469).
            try {
                items = when (val load = browser.children(parentId, request)) {
                    is LibraryLoad.Loaded -> load.nodes.mapTo(mutableListOf(), ::libraryMediaItem)
                    is LibraryLoad.Failed -> null
                }
            } finally {
                val answer = items
                main.post { result.sendResult(answer) }
            }
        }
    }

    final override fun onLoadItem(itemId: String, result: Result<MediaBrowser.MediaItem>) {
        val browser = libraryBrowser
        val own = scope
        if (browser == null || own == null) {
            result.sendResult(null)
            return
        }
        result.detach()
        own.launch {
            var item: MediaBrowser.MediaItem? = null
            try {
                item = browser.item(itemId)?.let(::libraryMediaItem)
            } finally {
                val answer = item
                main.post { result.sendResult(answer) }
            }
        }
    }

    /** What the hosted session shows and answers while no player drives it. */
    private inner class LibraryIdle(override val browser: LibraryBrowser) : HostLibrary {
        override val callback: MediaSession.Callback = object : MediaSession.Callback() {
            override fun onPlay() = resume()

            override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
                if (mediaId == RESUME_ID) resume() else cold { it.onPlayFromMediaId(mediaId, extras) }
            }

            override fun onPlayFromSearch(query: String?, extras: Bundle?) = cold { it.onPlayFromSearch(query, extras) }
        }

        override fun savedMemento(): PlayerMemento? = KitePlayerResumption.load(this@KitePlayerLibraryService)?.memento

        override fun idleState(): PlaybackState {
            val playback = libraryIdlePlayback(saved = KitePlayerResumption.load(this@KitePlayerLibraryService) != null)
            return PlaybackState.Builder()
                .setActions(playback.actions)
                .setState(playback.state, playback.positionMillis, playback.speed)
                .build()
        }

        override fun idleMetadata(): MediaMetadata? {
            val saved = KitePlayerResumption.load(this@KitePlayerLibraryService) ?: return null
            return MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, saved.title)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, saved.title)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, saved.subtitle)
                .build()
        }

        /** A request with no player yet: make one, then hand the request to its session. */
        private fun cold(deliver: (MediaSession.Callback) -> Unit) {
            SessionHost.showConnecting()
            runCatching { player() }.onFailure { KiteLog.log(TAG, "player() failed: $it") }
            val driver = SessionHost.driverCallback()
            if (driver == null) {
                KiteLog.log(TAG, "player() attached no media session, so the request is dropped")
                SessionHost.refreshIdle()
                return
            }
            deliver(driver)
        }
    }

    private companion object {
        const val TAG = "MediaLibrary"

        /** Outlives the service, which Android may destroy right after a resume. */
        val resumeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}

/** What the library service answers a root request with. */
internal enum class LibraryRootAnswer {
    /** The resume card's root, exactly as a resumption service answers it. */
    Recent,

    /** The library's top level. */
    Library,

    /** No root. */
    Refused,
}

/** The resume card's hint wins. Otherwise the library goes only to a caller that [accepted] lets in. */
internal fun libraryRootAnswer(recentHint: Boolean, accepted: () -> Boolean): LibraryRootAnswer = when {
    recentHint -> LibraryRootAnswer.Recent
    accepted() -> LibraryRootAnswer.Library
    else -> LibraryRootAnswer.Refused
}

/**
 * The default caller set: this app, the system, a caller trusted for media control from Android 9
 * or holding `MEDIA_CONTENT_CONTROL` before it, and the known callers.
 */
internal fun defaultAcceptsClient(
    uid: Int,
    ownUid: Int,
    sdk: Int,
    trusted: () -> Boolean,
    holdsMediaControl: () -> Boolean,
    known: () -> Boolean,
): Boolean = when {
    uid == ownUid || uid == Process.SYSTEM_UID -> true
    sdk >= Build.VERSION_CODES.P && trusted() -> true
    sdk < Build.VERSION_CODES.P && holdsMediaControl() -> true
    else -> known()
}
