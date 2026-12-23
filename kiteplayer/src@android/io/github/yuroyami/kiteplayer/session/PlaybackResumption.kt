package io.github.yuroyami.kiteplayer.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.MediaDescription
import android.media.browse.MediaBrowser
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.service.media.MediaBrowserService
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.PlayerMemento

/**
 * The state that Android's media resume card plays again (#431).
 *
 * From Android 11 the media controls keep a card for a media application after a reboot or after
 * the application closed, when it declares a [KitePlayerResumptionService]. That service shows and
 * plays what was saved here last. The application decides when to save, for example at a pause and
 * when its player closes, and [clear] removes the card's item. It is kept in the application's own
 * private preferences, as the text of [PlayerMemento.asProperties].
 */
public object KitePlayerResumption {
    /**
     * Keeps [memento] for the resume card, which shows [title] and [subtitle]. Replaces what was saved.
     *
     * The text keeps every address whole and every request header's value, an `Authorization`
     * header or a signed address among them, in plain preferences that Android backs up unless the
     * application opts out (#915). An application whose items carry credentials keeps them out of
     * its backups, or saves items that need none.
     */
    public fun save(context: Context, memento: PlayerMemento, title: String, subtitle: String? = null) {
        val editor = preferences(context).edit().clear()
        resumptionEntries(memento, title, subtitle).forEach { (key, value) -> editor.putString(key, value) }
        editor.apply()
        SessionHost.refreshIdle()
    }

    /** Forgets what was saved, so the card offers nothing. */
    public fun clear(context: Context) {
        preferences(context).edit().clear().apply()
        SessionHost.refreshIdle()
    }

    /** What was saved, or null. Something saved that cannot be read back is cleared. */
    internal fun load(context: Context): SavedResumption? {
        val stored = preferences(context).all.mapNotNull { (key, value) -> (value as? String)?.let { key to it } }.toMap()
        if (stored.isEmpty()) return null
        return resumptionFrom(stored) ?: null.also { clear(context) }
    }

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private const val PREFERENCES = "io.github.yuroyami.kiteplayer.resumption"
}

/**
 * Plays again what [KitePlayerResumption] saved, from Android's media resume card (#431).
 *
 * The application subclasses it, builds its player in [onResume], and declares the subclass in its
 * `AndroidManifest.xml`, exported, because the system's media controls connect to it:
 *
 * ```xml
 * <service android:name=".PlaybackResumption" android:exported="true">
 *     <intent-filter>
 *         <action android:name="android.media.browse.MediaBrowserService" />
 *     </intent-filter>
 * </service>
 * ```
 *
 * It answers only the recent root that the resume card asks for, only when something was saved, and
 * only to the application itself or to a caller Android trusts for media control, which is the
 * system's media controls and holders of the media control permission. Any other application that
 * connects gets nothing. Its one item is the saved one. Pressing the card plays this service's own
 * session, which calls [onResume] and then gives the stage to the application's session.
 *
 * [KitePlayerMediaService] stays unexported; this is a separate opt-in. With a
 * [KitePlayerMediaButtonReceiver] in the manifest too, the play button of a headset plays the saved
 * state after Android stopped the application (#1332).
 */
public abstract class KitePlayerResumptionService : MediaBrowserService() {

    private var session: MediaSession? = null

    /** The idle behaviour this service gave the session host, when it holds the host. */
    private var hosted: HostIdle? = null

    /**
     * The idle behaviour of a service that holds the session host for its whole life. Null keeps
     * this service's own session, which closes after a resume.
     */
    internal open fun hostIdle(): HostIdle? = null

    /**
     * The resume card was pressed. On the main thread: build the player, `restore` [memento] on it,
     * attach its media session and play. This service's own session closes right after.
     */
    public abstract fun onResume(memento: PlayerMemento)

    override fun onCreate() {
        super.onCreate()
        hostIdle()?.let { idle ->
            hosted = idle
            sessionToken = SessionHost.open(this, idle)
            return
        }
        val own = MediaSession(this, "KitePlayerResumption")
        own.setCallback(
            object : MediaSession.Callback() {
                override fun onPlay() = resume()

                override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
                    if (mediaId == RESUME_ID) resume()
                }
            },
            Handler(Looper.getMainLooper()),
        )
        own.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_FROM_MEDIA_ID)
                .setState(PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
                .build(),
        )
        sessionToken = own.sessionToken
        session = own
    }

    /**
     * A play button started this service for the foreground (#1332). It enters the foreground first,
     * with or without something to play, because Android ends the process otherwise, and stays there
     * until the notification of the application's own session has taken over.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_RESUME) return super.onStartCommand(intent, flags, startId)
        val main = Handler(Looper.getMainLooper())
        try {
            val type = foregroundServiceTypeFor(Build.VERSION.SDK_INT)
            val notification = resumingNotification()
            if (type != null) startForeground(RESUMING_NOTIFICATION, notification, type) else startForeground(RESUMING_NOTIFICATION, notification)
        } catch (error: IllegalStateException) {
            if (!isForegroundRefusal(error)) throw error
            KiteLog.log("MediaButton", "Android refused the foreground to the resumption service: ${error.message}")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val started = SystemClock.uptimeMillis()
        val settle = object : Runnable {
            override fun run() {
                if (!MediaServiceForeground.inForeground.value && SystemClock.uptimeMillis() - started < HANDOVER_MILLIS) {
                    main.postDelayed(this, HANDOVER_POLL_MILLIS)
                    return
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        try {
            resume()
        } finally {
            main.post(settle)
        }
        return START_NOT_STICKY
    }

    /** Shown between the press and the media notification of the application's session. */
    private fun resumingNotification(): Notification {
        val label = applicationInfo.loadLabel(packageManager)
        getSystemService(NotificationManager::class.java)
            ?.createNotificationChannel(NotificationChannel(RESUMING_CHANNEL, label, NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, RESUMING_CHANNEL)
            .setSmallIcon(applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.ic_media_play)
            .setContentTitle(KitePlayerResumption.load(this)?.title ?: label)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .build()
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot? {
        val recent = rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true
        val trusted = clientUid == Process.myUid() || callerIsTrusted()
        if (!answersRecentRoot(recent, trusted, saved = recent && trusted && KitePlayerResumption.load(this) != null)) return null
        return BrowserRoot(RECENT_ROOT, Bundle().apply { putBoolean(BrowserRoot.EXTRA_RECENT, true) })
    }

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowser.MediaItem>>) {
        val saved = if (parentId == RECENT_ROOT) KitePlayerResumption.load(this) else null
        val items = mutableListOf<MediaBrowser.MediaItem>()
        if (saved != null) {
            val description = MediaDescription.Builder()
                .setMediaId(RESUME_ID)
                .setTitle(saved.title)
                .setSubtitle(saved.subtitle)
                .build()
            items += MediaBrowser.MediaItem(description, MediaBrowser.MediaItem.FLAG_PLAYABLE)
        }
        result.sendResult(items)
    }

    override fun onDestroy() {
        hosted?.let(SessionHost::close)
        hosted = null
        releaseSession()
        super.onDestroy()
    }

    /** Plays the saved state through [onResume]. Does nothing when nothing is saved. */
    internal fun resume() {
        val saved = KitePlayerResumption.load(this) ?: return
        try {
            onResume(saved.memento)
        } finally {
            releaseSession()
        }
    }

    private fun releaseSession() {
        session?.let { own ->
            own.isActive = false
            own.release()
        }
        session = null
    }

    /** Whether the caller of this browser call is one Android trusts for media control. Only inside a browser call. */
    internal fun callerIsTrusted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val caller = currentBrowserInfo
        val manager = getSystemService(MediaSessionManager::class.java) ?: return false
        return runCatching { manager.isTrustedForMediaControl(caller) }.getOrDefault(false)
    }

    internal companion object {
        /** The start that [KitePlayerMediaButtonReceiver] sends. */
        const val ACTION_RESUME: String = "io.github.yuroyami.kiteplayer.session.RESUME"

        private const val RESUMING_CHANNEL = "io.github.yuroyami.kiteplayer.resuming"
        private const val RESUMING_NOTIFICATION = 0x4B50

        /** How long the application may take from the press to its own media notification. */
        private const val HANDOVER_MILLIS = 30_000L
        private const val HANDOVER_POLL_MILLIS = 250L
    }
}

/** The root the resume card asks for. */
internal const val RECENT_ROOT = "io.github.yuroyami.kiteplayer.recent"

/** The id of the resume card's one item. */
internal const val RESUME_ID = "io.github.yuroyami.kiteplayer.resume"

/** What [KitePlayerResumption] saved: the state and the card's words. */
internal class SavedResumption(val memento: PlayerMemento, val title: String, val subtitle: String?)

/** The flat strings [KitePlayerResumption] keeps for [memento], [title] and [subtitle]. */
internal fun resumptionEntries(memento: PlayerMemento, title: String, subtitle: String?): Map<String, String> = buildMap {
    put(TITLE, title)
    subtitle?.let { put(SUBTITLE, it) }
    memento.asProperties().forEach { (key, value) -> put(MEMENTO + key, value) }
}

/** What [entries] hold, or null when they hold nothing readable: no title, or a memento that does not read back. */
internal fun resumptionFrom(entries: Map<String, String>): SavedResumption? {
    val title = entries[TITLE] ?: return null
    val memento = runCatching {
        PlayerMemento.fromProperties(entries.filterKeys { it.startsWith(MEMENTO) }.mapKeys { (key, _) -> key.removePrefix(MEMENTO) })
    }.getOrNull() ?: return null
    return SavedResumption(memento, title, entries[SUBTITLE])
}

/** The resume card's root goes only to the recent hint, a trusted caller, and something saved. */
internal fun answersRecentRoot(recent: Boolean, trusted: Boolean, saved: Boolean): Boolean = recent && trusted && saved

private const val TITLE = "title"
private const val SUBTITLE = "subtitle"
private const val MEMENTO = "memento."
