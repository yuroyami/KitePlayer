@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.session

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.internal.ViewerPresses
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Mirrors [player] into Android's media session and routes the buttons back.
 *
 * That session is what the lock screen, the headset buttons, the car and the media area of the
 * quick settings panel all read. Building one is what every application was writing by hand.
 *
 * Most apps get one from [KitePlayer.attachMediaSession], which also adds the media notification,
 * background handling and audio focus, and closes it all with the player. Built with this
 * constructor, the session is only the session, and the app closes it with the player.
 *
 * A button press that arrives after the player closed does nothing.
 *
 * Under a [KitePlayerLibraryService], the session borrows the one framework session that the
 * service keeps for the car, and gives it back when it closes. [tag] is then ignored. The newest
 * such session drives the controls; when it closes, the one before it drives again.
 *
 * @param skipInterval how far the skip back and skip forward buttons move, on the lock screen, the
 *        notification, a headset and a car. Positive.
 */
public class KitePlayerMediaSession(
    internal val player: KitePlayer,
    context: Context,
    tag: String = "KitePlayer",
    private val skipInterval: Duration = 15.seconds,
) : AutoCloseable {

    init {
        require(skipInterval.isPositive()) { "the skip interval must be positive, was $skipInterval" }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val artwork = MutableStateFlow<Bitmap?>(null)
    private val artworkLoader = MutableStateFlow<(suspend (PlayerSnapshot) -> Bitmap?)?>(null)

    /** The item's own cover, decoded off the main thread at the size the session draws (#425). */
    private val fileArtwork = MutableStateFlow<Bitmap?>(null)

    private val artworkSide = mediaArtworkSidePx(context)

    /**
     * The picture the session and the notification show: the application's own or its loader's,
     * else the item's own cover, held once per picture to the size they draw (#425).
     */
    private val shownArtwork: StateFlow<Bitmap?> =
        combine(artwork, fileArtwork) { own, file -> (own ?: file)?.let { fittedArtwork(it, artworkSide) } }
            .stateIn(scope, SharingStarted.Eagerly, null)
    private val customActions = MutableStateFlow<List<MediaNotificationAction>>(emptyList())
    private val mirror = MediaSessionMirror<Bitmap>(::pushMetadata, ::pushPlaybackState)
    private val callback = Callback()

    /** This session's hold on a framework session: its own, or the one a library service keeps. */
    private val lease: HostLease =
        SessionHost.lease(callback, { sessionActivity }) {
            MediaSession(context.applicationContext, tag).also { KitePlayerMediaButtonReceiver.nameTo(it, context.applicationContext) }
        }

    @Volatile
    private var customActionHandler: ((String) -> Unit)? = null

    /** The requests for specific media the application answers (#431). */
    private val requests = MediaRequestRouter<MediaRequest>()

    /** The kinds [requests] offers, so a change republishes the session's actions. */
    private val requestKinds = MutableStateFlow<Set<MediaRequestKind>>(emptySet())

    @Volatile
    private var mediaButtonHandler: ((KeyEvent) -> Boolean)? = null

    /** True from a car's pick until the picked item plays or fails (#644). */
    private val pickPending = MutableStateFlow(false)

    /** Counts picks, so only the newest one ends the pending state. */
    private val pickTicket = java.util.concurrent.atomic.AtomicLong()

    @Volatile
    private var pickJob: Job? = null

    /** Logs a search with words but no search handler only once. */
    private val loggedUnansweredSearch = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var sessionActivity: PendingIntent? = null

    /** The token a `Notification.MediaStyle` needs. */
    public val platformToken: MediaSession.Token get() = lease.session.sessionToken

    /** Always true here. Other platforms answer false when they have no session, so one check works everywhere. */
    public val isAvailable: Boolean = true

    /** The picture the session shows, for the media notification. */
    internal val artworkState: StateFlow<Bitmap?> get() = shownArtwork

    /** The activity set with [setSessionActivity], or null. */
    internal val sessionActivityIntent: PendingIntent? get() = sessionActivity

    /** The buttons set with [setCustomActions], which the media notification shows too. */
    internal val customActionsState: StateFlow<List<MediaNotificationAction>> get() = customActions

    /** The same door the system's controllers use, for the media notification's buttons. */
    internal val controls: MediaSession.Callback get() = callback

    /** True while a car's pick is under way, so the media notification stays in the foreground. */
    internal val pickPendingState: StateFlow<Boolean> get() = pickPending

    init {
        lease.write { session ->
            session.setCallback(callback, Handler(Looper.getMainLooper()))
            session.isActive = true
        }
        // The volume keys then change the volume that the track follows (#1808). A session that takes
        // the hosted one over says it again.
        scope.launch {
            combine(player.state.map { it.audioSettings.purpose }.distinctUntilChanged(), lease.epoch) { purpose, _ -> purpose }.collect { purpose ->
                lease.write { it.setPlaybackToLocal(AudioAttributes.Builder().setUsage(usageFor(purpose)).build()) }
            }
        }
        // One collector writes both halves in order, so artwork a caller sets cannot be overwritten
        // by a write that started before it.
        scope.launch {
            var publishedActions = customActions.value to requestKinds.value
            var publishedEpoch = lease.epoch.value
            var publishedPending = pickPending.value
            combine(
                player.state,
                player.progress,
                shownArtwork,
                customActions,
                requestKinds,
                lease.epoch,
                pickPending,
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                PushInput(
                    state = (values[0] as PlayerSnapshot).toMediaSessionState(values[1] as Progress),
                    image = values[2] as Bitmap?,
                    actions = (values[3] as List<MediaNotificationAction>) to (values[4] as Set<MediaRequestKind>),
                    epoch = values[5] as Int,
                    pickPending = values[6] as Boolean,
                )
            }.collect { (state, image, actions, epoch, pending) ->
                // This session took the hosted session over: write everything again.
                if (epoch != publishedEpoch) {
                    publishedEpoch = epoch
                    mirror.forget()
                }
                mirror.update(state, image)
                // The mirror pushes the playback half only when the transport changes, and the
                // custom actions and the offered requests are not part of it, so a change there
                // pushes on its own.
                if (actions != publishedActions || pending != publishedPending) {
                    publishedActions = actions
                    publishedPending = pending
                    pushPlaybackState(state)
                }
            }
        }
        scope.launch { loadArtwork() }
        scope.launch {
            player.coverArt.collectLatest { cover ->
                fileArtwork.value = cover?.let { runCatching { decodeCover(it.bytes, artworkSide) }.getOrNull() }
            }
        }
    }

    /**
     * The picture the session shows, over the item's own cover, which shows when this is null and
     * no loader gives one (#425). A loader set with [setArtworkLoader] replaces it when the media
     * item changes. A picture larger than the system draws it is scaled down once to that size.
     */
    public fun setArtwork(image: Bitmap?) {
        artwork.value = image
    }

    /**
     * Loads the picture for each media item, so the application does not have to watch the player.
     *
     * [loader] runs on a background thread when the item changes, and again when its tags arrive
     * after the item opens. A newer item cancels an older load, and the picture is cleared while the
     * new one loads. A loader that throws or returns null shows the item's own cover, when it has
     * one. A picture larger than the system draws it is scaled down once to that size. Null stops
     * loading and keeps the picture shown.
     */
    public fun setArtworkLoader(loader: (suspend (PlayerSnapshot) -> Bitmap?)?) {
        artworkLoader.value = loader
    }

    /**
     * The activity to open from the system media controls, usually the player screen.
     * The media notification sets its content intent here too.
     */
    public fun setSessionActivity(intent: PendingIntent?) {
        sessionActivity = intent
        lease.write { it.setSessionActivity(intent) }
    }

    /**
     * Buttons of the application's own, such as a like or a shuffle button, in the order given.
     *
     * The session publishes them to the system media controls, a watch and the car, and the media
     * notification shows them after previous, play or pause and next. A press in any of these
     * calls [onAction] on the main thread with the button's id.
     *
     * @throws IllegalArgumentException when two actions share an id.
     */
    public fun setCustomActions(actions: List<MediaNotificationAction>, onAction: (id: String) -> Unit) {
        require(actions.map { it.id }.distinct().size == actions.size) {
            "each custom action needs its own id"
        }
        customActionHandler = onAction
        customActions.value = actions.toList()
    }

    /**
     * The requests for specific media that the application answers (#431): a search, an item by its
     * id or by its address, and a prepare. The session offers the system exactly the actions of
     * [kinds], and hands each such request to [handler] on the main thread. The session opens and
     * plays nothing by itself, because only the application knows its catalogue. A null handler or an
     * empty set offers none, which is the default. A later call replaces this one.
     */
    public fun setMediaRequestHandler(kinds: Set<MediaRequestKind>, handler: ((MediaRequest) -> Unit)?) {
        requests.set(kinds, handler)
        requestKinds.value = requests.offered
    }

    /**
     * Sees each media key before the session does (#431), on the main thread. True means the
     * application handled the key, and the session does nothing more with it, for example an
     * audiobook that turns next into a 30 second skip. False, or no handler, leaves the session's own
     * handling: play-pause acts at once, and a headset's button keeps its double press.
     */
    public fun setMediaButtonHandler(handler: ((KeyEvent) -> Boolean)?) {
        mediaButtonHandler = handler
    }

    /**
     * A car picked [id] and the application registered no handler for it: the library's pick plays
     * on this session's player (#644). A newer pick cancels this one.
     */
    private fun libraryPick(id: String) {
        val library = SessionHost.library ?: return
        val ticket = pickTicket.incrementAndGet()
        pickPending.value = true
        pickJob?.cancel()
        pickJob = scope.launch {
            try {
                val outcome = LibraryBrowser.play(libraryPickTarget(player), library.browser.pick(id))
                when (outcome) {
                    LibraryPickOutcome.Started -> awaitPlayingOrFailed()
                    LibraryPickOutcome.Handled -> Unit
                    is LibraryPickOutcome.Refused -> KiteLog.log(LIBRARY_TAG, "the library refused $id: ${outcome.message}")
                    is LibraryPickOutcome.Failed -> Unit
                }
            } finally {
                if (pickTicket.get() == ticket) pickPending.value = false
            }
        }
    }

    /**
     * A car asked for a search and the application registered no search handler (#644). The
     * player plays what it has loaded, or the saved resume state, or nothing. A query with words is
     * treated as an empty one.
     */
    private fun librarySearch(query: String) {
        val library = SessionHost.library ?: return
        if (query.isNotBlank() && loggedUnansweredSearch.compareAndSet(false, true)) {
            KiteLog.log(LIBRARY_TAG, "a search arrived with no MediaRequest.Search handler, so it plays what it can")
        }
        if (player.state.value.media != null) {
            player.playFromRemote()
            return
        }
        val memento = library.savedMemento() ?: return
        scope.launch {
            val _ = runCatching {
                player.restore(memento)
                player.play()
            }
        }
    }

    private suspend fun awaitPlayingOrFailed() {
        val ended = withTimeoutOrNull(LibraryBrowser.DEADLINE) {
            player.state.first { it.status == PlaybackStatus.Playing || it.status == PlaybackStatus.Failed }
        }
        if (ended == null) KiteLog.log(LIBRARY_TAG, "the picked item did not start within ${LibraryBrowser.DEADLINE}")
    }

    private suspend fun loadArtwork() {
        var loadedItem: Any? = null
        combine(artworkLoader, player.state.distinctUntilChangedBy(::artworkKey)) { loader, snapshot ->
            loader to snapshot
        }.collectLatest { (loader, snapshot) ->
            if (loader == null) return@collectLatest
            val item = snapshot.media to snapshot.queueIndex
            if (item != loadedItem) {
                loadedItem = item
                artwork.value = null
            }
            if (snapshot.media == null) return@collectLatest
            val image = try {
                loader(snapshot)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            artwork.value = image
        }
    }

    private fun pushMetadata(metadata: MediaSessionMetadata, image: Bitmap?) = lease.write { session ->
        val builder = MediaMetadata.Builder()
        metadataTexts(metadata).forEach { (key, text) -> builder.putString(key, text) }
        metadata.trackNumber?.let { builder.putLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER, it.toLong()) }
        session.setMetadata(
            builder
                // Live media has no length, and -1 is how the platform spells that.
                .putLong(MediaMetadata.METADATA_KEY_DURATION, metadata.duration?.inWholeMilliseconds ?: -1L)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, image)
                .build(),
        )
    }

    private fun pushPlaybackState(state: MediaSessionState) {
        val playback = sessionPlaybackFor(
            state,
            customActions.value,
            requests.offered,
            library = SessionHost.library != null,
            pickPending = pickPending.value,
        )
        val builder = PlaybackState.Builder()
            .setActions(playback.actions)
            .setState(playback.state, playback.positionMillis, playback.speed)
        for (action in playback.customActions) {
            val custom = PlaybackState.CustomAction.Builder(action.id, action.label, action.icon).build()
            builder.addCustomAction(custom)
        }
        lease.write { it.setPlaybackState(builder.build()) }
    }

    /** The notification and handlers that [KitePlayer.attachMediaSession] gave this session. */
    internal val parts: SessionParts = SessionParts()

    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Closes what this session owns, newest first, then the session itself. Only the first call does anything. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            parts.closeAll()
        } finally {
            scope.cancel()
            // Releases a session of its own, or hands the hosted one to the borrower before it.
            lease.giveBack()
        }
    }

    /** Closes this session once [player] is asked to close. */
    internal fun closeWithPlayer() {
        scope.closeWithPlayer(player, ::close)
    }

    private inner class Callback : MediaSession.Callback() {
        private val presses = ViewerPresses(player)

        override fun onPlay() = player.playFromRemote()
        override fun onPause() = player.pauseFromRemote()
        override fun onStop() = player.pauseFromRemote()

        // The platform holds a play-pause key for the double tap timeout and reads a second one as
        // "next", a rule for a wired headset's one button. A remote, a keyboard or a speaker sends
        // the same key, so play-pause acts at once here, and only the headset's own key keeps the
        // double press (#437).
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            val event = mediaButtonIntent.keyEvent() ?: return super.onMediaButtonEvent(mediaButtonIntent)
            // A key that the platform or the application answers is a press too.
            player.reportViewerAct()
            return when (mediaKeyActionFor(event, event.keyCode, event.action, event.repeatCount, mediaButtonHandler)) {
                // The application handled it (#431).
                MediaKeyAction.Application -> true
                MediaKeyAction.Toggle -> {
                    // Buffering counts as playing: the listener asked for sound, so a toggle means stop.
                    if (player.state.value.status.isActive) player.pauseFromRemote() else player.playFromRemote()
                    true
                }
                MediaKeyAction.Consume -> true
                MediaKeyAction.Platform -> super.onMediaButtonEvent(mediaButtonIntent)
            }
        }

        // A refused seek throws, and an exception that leaves this scope ends the process.
        override fun onSeekTo(positionMillis: Long) {
            scope.launch { val _ = runCatching { presses.seek(positionMillis.milliseconds) } }
        }

        override fun onSkipToNext() {
            scope.launch { val _ = runCatching { presses.next() } }
        }

        override fun onSkipToPrevious() {
            scope.launch { val _ = runCatching { presses.previousOrRestart() } }
        }

        override fun onFastForward() = skipBy(skipInterval)
        override fun onRewind() = skipBy(-skipInterval)

        override fun onCustomAction(action: String, extras: Bundle?) {
            player.reportViewerAct()
            customActionHandler?.invoke(action)
        }

        override fun onPlayFromSearch(query: String?, extras: Bundle?) = search(query, play = true, extras)
        override fun onPrepareFromSearch(query: String?, extras: Bundle?) = search(query, play = false, extras)
        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) = byId(mediaId, play = true, extras)
        override fun onPrepareFromMediaId(mediaId: String?, extras: Bundle?) = byId(mediaId, play = false, extras)
        override fun onPlayFromUri(uri: Uri?, extras: Bundle?) = byAddress(uri, play = true, extras)
        override fun onPrepareFromUri(uri: Uri?, extras: Bundle?) = byAddress(uri, play = false, extras)

        override fun onPrepare() {
            requests.deliver(MediaRequestKind.Prepare) { MediaRequest.Prepare(Bundle.EMPTY) }
        }

        private fun search(query: String?, play: Boolean, extras: Bundle?) {
            val delivered = requests.deliver(MediaRequestKind.Search) {
                MediaRequest.Search(query.orEmpty(), play, extras ?: Bundle.EMPTY)
            }
            if (libraryAnswers(delivered, play, SessionHost.library != null)) librarySearch(query.orEmpty())
        }

        private fun byId(mediaId: String?, play: Boolean, extras: Bundle?) {
            val delivered = requests.deliver(MediaRequestKind.MediaId) {
                mediaId?.let { MediaRequest.MediaId(it, play, extras ?: Bundle.EMPTY) }
            }
            if (mediaId != null && libraryAnswers(delivered, play, SessionHost.library != null)) libraryPick(mediaId)
        }

        private fun byAddress(uri: Uri?, play: Boolean, extras: Bundle?) {
            requests.deliver(MediaRequestKind.Address) { uri?.let { MediaRequest.Address(it, play, extras ?: Bundle.EMPTY) } }
        }

        private fun skipBy(by: Duration) {
            val _ = runCatching { presses.requestSeekBy(by) }
        }
    }


    public companion object {
        /**
         * Creates the media session of [player], as the Kotlin extension `attachMediaSession` does,
         * for Java, which cannot call a function that takes a [Duration] (#1222). Each argument
         * after [context] may be left out, and [skipIntervalMillis] is the skip interval in
         * milliseconds.
         *
         * ```java
         * KitePlayerMediaSession session = KitePlayerMediaSession.attach(player, context, options);
         * ```
         *
         * @throws IllegalStateException when [notification] is given and the manifest does not
         *         declare [KitePlayerMediaService].
         */
        @JvmStatic
        @JvmOverloads
        public fun attach(
            player: KitePlayer,
            context: Context,
            notification: MediaNotificationOptions? = null,
            background: BackgroundPolicy? = BackgroundPolicy.ContinueAudio,
            interruptions: InterruptionPolicy? = InterruptionPolicy(),
            skipIntervalMillis: Long = 15_000,
        ): KitePlayerMediaSession =
            player.attachMediaSession(context, notification, background, interruptions, skipIntervalMillis.milliseconds)
    }
}

private const val LIBRARY_TAG = "MediaLibrary"

/** One reading of everything the session publishes, for its one collector. */
private data class PushInput(
    val state: MediaSessionState,
    val image: Bitmap?,
    val actions: Pair<List<MediaNotificationAction>, Set<MediaRequestKind>>,
    val epoch: Int,
    val pickPending: Boolean,
)

/** What the session does with one media key event. */
internal enum class MediaKeyAction {
    /** The application's media button handler took it (#431). */
    Application,

    /** Plays or pauses, at once. */
    Toggle,

    /** Taken and ignored: the release or the auto-repeat of a key acted on when it went down. */
    Consume,

    /** Left to the platform's own handling. */
    Platform,
}

/**
 * The session's answer to a media key (#437). Play-pause acts the moment it goes down, whatever
 * sent it, and never waits for or reads a second press. The headset hook keeps the platform's
 * double press for next, because a one-button headset has no other way to skip. Every other key is
 * the platform's.
 */
internal fun mediaKeyAction(keyCode: Int, action: Int, repeatCount: Int): MediaKeyAction = when (keyCode) {
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
        if (action == KeyEvent.ACTION_DOWN && repeatCount == 0) MediaKeyAction.Toggle else MediaKeyAction.Consume
    else -> MediaKeyAction.Platform
}

/**
 * [mediaKeyAction], after the application's own handler has seen [event] and declined it (#431).
 * Generic in the event, so a host test can decide without the platform's key event.
 */
internal fun <E> mediaKeyActionFor(
    event: E,
    keyCode: Int,
    action: Int,
    repeatCount: Int,
    application: ((E) -> Boolean)?,
): MediaKeyAction =
    if (application?.invoke(event) == true) MediaKeyAction.Application else mediaKeyAction(keyCode, action, repeatCount)

/** The key event a media button intent carries, or null. */
private fun Intent.keyEvent(): KeyEvent? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelableExtra(Intent.EXTRA_KEY_EVENT)
    }

/** A new item, or new tags on the same one, is what makes the artwork loader run again. */
private fun artworkKey(snapshot: PlayerSnapshot): Any =
    Triple(snapshot.media, snapshot.queueIndex, snapshot.metadata)

/**
 * Everything the platform's playback state carries, worked out without the platform so a host
 * test can read it. [customActions] keep their order, and each one's id is the action name the
 * platform hands back when it is pressed.
 */
internal data class SessionPlayback(
    val state: Int,
    val positionMillis: Long,
    val speed: Float,
    val actions: Long,
    val customActions: List<MediaNotificationAction>,
)

/**
 * [library] is true while a library service holds the session, which then also answers a play by
 * id and a search. [pickPending] is true from a car's pick until the picked item plays or fails,
 * and shows as connecting, so the state of the player that the pick stops does not show.
 */
internal fun sessionPlaybackFor(
    state: MediaSessionState,
    customActions: List<MediaNotificationAction>,
    requests: Set<MediaRequestKind> = emptySet(),
    library: Boolean = false,
    pickPending: Boolean = false,
): SessionPlayback = SessionPlayback(
    state = if (pickPending) PlaybackState.STATE_CONNECTING else platformStateFor(state.phase),
    positionMillis = state.position.inWholeMilliseconds,
    // The platform walks the position on at this rate, so anything but playing must report zero or
    // the lock screen's position moves while nothing plays.
    speed = if (state.playing && !pickPending) state.speed.toFloat() else 0f,
    actions = actionsFor(state) or requestActionsFor(requests) or (if (library) LIBRARY_ACTIONS else 0L),
    customActions = customActions,
)

/** What a session under a library service answers on top of the application's own requests. */
internal const val LIBRARY_ACTIONS: Long = PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PLAY_FROM_SEARCH

/**
 * The buttons a session should offer for a given state.
 *
 * Advertised from what the player can actually do right now, so a greyed-out next button means
 * there really is nothing next rather than the session having forgotten to say.
 */
internal fun actionsFor(state: MediaSessionState): Long {
    var actions = PlaybackState.ACTION_PLAY or
        PlaybackState.ACTION_PAUSE or
        PlaybackState.ACTION_PLAY_PAUSE or
        PlaybackState.ACTION_STOP
    if (state.canSeek) {
        actions = actions or PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_REWIND
    }
    if (state.canSkipForward) actions = actions or PlaybackState.ACTION_FAST_FORWARD
    if (state.hasNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
    // Previous also starts the item again, so it is there whenever the item can seek (#424).
    if (state.offersPrevious) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
    return actions
}

/** The platform's own word for each phase. Stopped rather than none, so the card stays up. */
internal fun platformStateFor(phase: MediaSessionPhase): Int = when (phase) {
    MediaSessionPhase.Playing -> PlaybackState.STATE_PLAYING
    MediaSessionPhase.Paused -> PlaybackState.STATE_PAUSED
    MediaSessionPhase.Buffering -> PlaybackState.STATE_BUFFERING
    MediaSessionPhase.Stopped -> PlaybackState.STATE_STOPPED
}

/**
 * Creates the media session for this player, with what an app needs for the lock screen and for
 * background playback, and returns it.
 *
 * - The lock screen, headset buttons, car and quick settings controls follow the player.
 * - [notification] adds the media notification, which keeps the app in the foreground while it
 *   plays. It needs the manifest entries that [KitePlayerMediaService] lists. Null adds none.
 * - [background] says what happens when the app leaves the screen. Null leaves that alone. A
 *   session attached while no activity is on screen, as from [KitePlayerResumptionService], counts
 *   that as the app having left: [BackgroundPolicy.ContinueAudio] parks the video at once, and
 *   [BackgroundPolicy.PauseAll] leaves a player that plays already playing and pauses from the next
 *   time the app leaves (#690).
 * - [interruptions] takes audio focus, so a call or another app pauses or ducks the player, and it
 *   pauses when the headphones come out. Null turns that off.
 *
 * The session owns all of it and closes it in the right order. It also closes itself when the
 * player closes, so most apps never close it by hand.
 *
 * ```kotlin
 * val player = KitePlayer()
 * player.attachMediaSession(context, MediaNotificationOptions(smallIcon = R.drawable.ic_notification))
 * ```
 *
 * @throws IllegalStateException when [notification] is given and the manifest does not declare
 *         [KitePlayerMediaService].
 */
public fun KitePlayer.attachMediaSession(
    context: Context,
    notification: MediaNotificationOptions? = null,
    background: BackgroundPolicy? = BackgroundPolicy.ContinueAudio,
    interruptions: InterruptionPolicy? = InterruptionPolicy(),
    skipInterval: Duration = 15.seconds,
): KitePlayerMediaSession {
    val session = KitePlayerMediaSession(this, context, skipInterval = skipInterval)
    try {
        interruptions?.let { session.parts.add(interruptionHandling(this, context, it)) }
        background?.let { session.parts.add(backgroundHandling(this, context, it)) }
        notification?.let { session.parts.add(mediaNotification(session, context, it)) }
    } catch (failure: Throwable) {
        session.close()
        throw failure
    }
    session.closeWithPlayer()
    return session
}

/**
 * The words of [metadata] under Android's keys. A car or a watch reads `MediaMetadata.getDescription`,
 * which takes the display keys alone once a display title is there, so the artist and the album are
 * under those too (#1317).
 */
internal fun metadataTexts(metadata: MediaSessionMetadata): Map<String, String?> = mapOf(
    MediaMetadata.METADATA_KEY_TITLE to metadata.title,
    MediaMetadata.METADATA_KEY_ARTIST to metadata.artist,
    MediaMetadata.METADATA_KEY_ALBUM to metadata.album,
    MediaMetadata.METADATA_KEY_DISPLAY_TITLE to metadata.title,
    MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE to metadata.artist,
    MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION to metadata.album,
    // What a car compares with the ids of its browse list to mark the row that plays (#1559).
    MediaMetadata.METADATA_KEY_MEDIA_ID to metadata.mediaId,
)
