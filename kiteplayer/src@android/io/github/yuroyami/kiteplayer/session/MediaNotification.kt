package io.github.yuroyami.kiteplayer.session

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayerPlatform
import io.github.yuroyami.kiteplayer.PauseReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** How the media notification looks and behaves. Only [smallIcon] has no default. */
public class MediaNotificationOptions(
    /** The application's monochrome notification icon, a drawable resource id. */
    public val smallIcon: Int,
    /** The channel the library creates when it attaches, with low importance, so it makes no sound. */
    public val channelId: String = "kiteplayer.playback",
    /** The channel's name in the system settings. Pass a translated one. */
    public val channelName: CharSequence = "Playback",
    /** Any id but zero, which Android refuses for a foreground service. */
    public val notificationId: Int = 1,
    /**
     * Opens the application from the notification and from the system media controls, and
     * becomes the session activity. Null uses the session activity already set, or else opens the
     * application the way its launcher icon does.
     */
    public val contentIntent: PendingIntent? = null,
    /**
     * How long a paused or finished player keeps the application in the foreground, so a press of
     * play from the lock screen or a headset can still start the sound. media3 uses ten minutes.
     * Zero leaves the foreground at the pause.
     */
    public val pausedForegroundTimeout: Duration = 10.minutes,
    /**
     * Called on the main thread when Android refuses the foreground, which it may do from
     * Android 12 when playback starts while the application is in the background. The
     * notification is still posted, but nothing then keeps the process alive.
     */
    public val onForegroundRefused: ((Throwable) -> Unit)? = null,
    /**
     * What stays awake while the player plays or buffers, so a stream keeps loading after the
     * screen turns off. See [WakeLockPolicy]. A lock needs the `WAKE_LOCK` permission in the
     * manifest, which [KitePlayerMediaService] shows. Without the permission the notification holds
     * nothing, as with [WakeLockPolicy.None], and says so once through `KiteLog`. media3 calls this
     * the wake mode.
     */
    public val wakeLocks: WakeLockPolicy = WakeLockPolicy.Network,
    /** What a screen reader says for each transport button. Pass translated ones. */
    public val labels: MediaNotificationLabels = MediaNotificationLabels(),
    /**
     * Called on the main thread when the user puts the notification away (#427): a swipe, or
     * removing the application from the recent apps screen while the player is not playing. The
     * library has already paused the player and removed the notification, as it does without a
     * callback; the reason tells a swipe from a press of pause, which also ends at Paused, so an
     * application that reads a swipe as "I am done" can close the player and free what it holds.
     * Removing the application while it plays leaves the sound going and calls nothing.
     */
    public val onDismissed: ((MediaNotificationDismissal) -> Unit)? = null,
) {
    init {
        require(smallIcon != 0) { "the notification needs a small icon" }
        require(channelId.isNotBlank()) { "the notification needs a channel id" }
        require(notificationId != 0) { "Android refuses notification id 0 for a foreground service" }
        require(!pausedForegroundTimeout.isNegative()) { "the paused foreground timeout cannot be negative" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaNotificationOptions) return false
        return smallIcon == other.smallIcon &&
            channelId == other.channelId &&
            channelName == other.channelName &&
            notificationId == other.notificationId &&
            contentIntent == other.contentIntent &&
            pausedForegroundTimeout == other.pausedForegroundTimeout &&
            onForegroundRefused == other.onForegroundRefused &&
            wakeLocks == other.wakeLocks &&
            labels == other.labels &&
            onDismissed == other.onDismissed
    }

    override fun hashCode(): Int {
        var result = smallIcon.hashCode()
        result = 31 * result + channelId.hashCode()
        result = 31 * result + channelName.hashCode()
        result = 31 * result + notificationId.hashCode()
        result = 31 * result + contentIntent.hashCode()
        result = 31 * result + pausedForegroundTimeout.hashCode()
        result = 31 * result + onForegroundRefused.hashCode()
        result = 31 * result + wakeLocks.hashCode()
        result = 31 * result + labels.hashCode()
        result = 31 * result + onDismissed.hashCode()
        return result
    }

    override fun toString(): String =
        "MediaNotificationOptions(smallIcon=$smallIcon, channelId=$channelId, " +
            "channelName=$channelName, notificationId=$notificationId, contentIntent=$contentIntent, " +
            "pausedForegroundTimeout=$pausedForegroundTimeout, " +
            "onForegroundRefused=$onForegroundRefused, wakeLocks=$wakeLocks, labels=$labels, " +
            "onDismissed=$onDismissed)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        smallIcon: Int = this.smallIcon,
        channelId: String = this.channelId,
        channelName: CharSequence = this.channelName,
        notificationId: Int = this.notificationId,
        contentIntent: PendingIntent? = this.contentIntent,
        pausedForegroundTimeout: Duration = this.pausedForegroundTimeout,
        onForegroundRefused: ((Throwable) -> Unit)? = this.onForegroundRefused,
        wakeLocks: WakeLockPolicy = this.wakeLocks,
        labels: MediaNotificationLabels = this.labels,
        onDismissed: ((MediaNotificationDismissal) -> Unit)? = this.onDismissed,
    ): MediaNotificationOptions = MediaNotificationOptions(
        smallIcon = smallIcon,
        channelId = channelId,
        channelName = channelName,
        notificationId = notificationId,
        contentIntent = contentIntent,
        pausedForegroundTimeout = pausedForegroundTimeout,
        onForegroundRefused = onForegroundRefused,
        wakeLocks = wakeLocks,
        labels = labels,
        onDismissed = onDismissed,
    )
}

/** What the application is told of [decision], or null when the user put nothing away (#427). */
internal fun dismissalOf(decision: MediaNotificationDecision): MediaNotificationDismissal? = when (decision.dismissedBy) {
    MediaNotificationEvent.Dismissed -> MediaNotificationDismissal.Swiped
    MediaNotificationEvent.TaskRemoved -> MediaNotificationDismissal.TaskRemoved
    else -> null
}

/** How the user put the media notification away. See [MediaNotificationOptions.onDismissed]. */
public enum class MediaNotificationDismissal {
    /** The notification was swiped away. */
    Swiped,

    /** The application was removed from the recent apps screen while the player was not playing. */
    TaskRemoved,
}

/** The names of the notification's transport buttons, which a screen reader says. English by default. */
public class MediaNotificationLabels(
    public val previous: CharSequence = "Previous",
    public val play: CharSequence = "Play",
    public val pause: CharSequence = "Pause",
    public val next: CharSequence = "Next",
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaNotificationLabels) return false
        return previous == other.previous &&
            play == other.play &&
            pause == other.pause &&
            next == other.next
    }

    override fun hashCode(): Int {
        var result = previous.hashCode()
        result = 31 * result + play.hashCode()
        result = 31 * result + pause.hashCode()
        result = 31 * result + next.hashCode()
        return result
    }

    override fun toString(): String =
        "MediaNotificationLabels(previous=$previous, play=$play, pause=$pause, next=$next)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        previous: CharSequence = this.previous,
        play: CharSequence = this.play,
        pause: CharSequence = this.pause,
        next: CharSequence = this.next,
    ): MediaNotificationLabels = MediaNotificationLabels(
        previous = previous,
        play = play,
        pause = pause,
        next = next,
    )
}

/**
 * What the media notification keeps awake while the player plays or buffers.
 *
 * Once the screen is off, Android may put the processor to sleep and Wi-Fi into power saving. Sound
 * that is already playing keeps the processor awake, but a stream that is waiting for data does
 * not, and after `BufferPolicy.stallTimeout` without data the session ends. The locks are held only
 * while the player plays or buffers, never while it is paused.
 */
public enum class WakeLockPolicy {
    /** Holds nothing. */
    None,

    /** Keeps the processor awake. Enough for media on the device. */
    Local,

    /**
     * Keeps the processor awake, and Wi-Fi at full power up to Android 13. For media streamed over the
     * network. From Android 14 no application can keep Wi-Fi at full power with the screen off, so this
     * is the same as [Local] there, and a larger `PlayerConfig.buffer` carries a stream over the pauses
     * of a sleeping Wi-Fi (#1190).
     */
    Network,
}

/**
 * A button of the application's own, in the media notification and in the system media controls.
 * Give them to [KitePlayerMediaSession.setCustomActions]. The notification shows five buttons at most.
 */
public class MediaNotificationAction(
    /** What a press hands back to the handler given to [KitePlayerMediaSession.setCustomActions]. */
    public val id: String,
    /** What a screen reader says for the button. */
    public val label: CharSequence,
    /** A drawable resource id. */
    public val icon: Int,
) {
    init {
        require(id.isNotEmpty()) { "a custom action needs an id" }
        require(label.isNotEmpty()) { "a custom action needs a label" }
        require(icon != 0) { "a custom action needs an icon" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaNotificationAction) return false
        return id == other.id &&
            label == other.label &&
            icon == other.icon
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + icon.hashCode()
        return result
    }

    override fun toString(): String =
        "MediaNotificationAction(id=$id, label=$label, icon=$icon)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        id: String = this.id,
        label: CharSequence = this.label,
        icon: Int = this.icon,
    ): MediaNotificationAction = MediaNotificationAction(
        id = id,
        label = label,
        icon = icon,
    )
}

/**
 * Shows [session] as a media notification and keeps playback going after the application leaves
 * the screen.
 *
 * The notification appears when playback starts. It carries the title, the artist, previous, play
 * or pause and next, and the buttons given to [KitePlayerMediaSession.setCustomActions], the same
 * ones the system media controls show. While the player plays or buffers,
 * [KitePlayerMediaService] holds the application in the foreground, so Android does not stop the
 * process. After a pause or at the end of the media it stays there for
 * [MediaNotificationOptions.pausedForegroundTimeout], then leaves the foreground, and the
 * notification can be swiped away. A swipe stops the service and leaves the player paused.
 * Removing the application from the recent apps screen does the same unless the player is
 * playing. Idle and a failure remove the notification.
 *
 * The application declares the service and its permissions in its manifest;
 * [KitePlayerMediaService] shows how. Android 13 and later do not need the notification
 * permission for a media session's notification. One notification shows at a time: attaching
 * again closes the one before. Close it before the session.
 *
 * A manifest without `android.permission.WAKE_LOCK` does not stop the attach. The notification
 * then holds no wake lock, whatever [MediaNotificationOptions.wakeLocks] asks, and `KiteLog`
 * receives one line that says so.
 *
 * @throws IllegalStateException when the application's manifest does not declare
 *         [KitePlayerMediaService].
 */
@Deprecated("Use KitePlayer.attachMediaSession with notification options, which owns the notification and closes with the player.")
public fun KitePlayerPlatform.attachMediaNotification(
    session: KitePlayerMediaSession,
    context: Context,
    options: MediaNotificationOptions,
): AutoCloseable = mediaNotification(session, context, options)

/** The media notification, as `KitePlayer.attachMediaSession` owns it. See `attachMediaNotification`. */
internal fun mediaNotification(
    session: KitePlayerMediaSession,
    context: Context,
    options: MediaNotificationOptions,
): AutoCloseable {
    val application = context.applicationContext
    check(declaresMediaService(application)) {
        "the manifest does not declare io.github.yuroyami.kiteplayer.session.KitePlayerMediaService; " +
            "the class documentation has the declaration"
    }
    if (options.wakeLocks == WakeLockPolicy.None || grants(application, Manifest.permission.WAKE_LOCK)) {
        return MediaNotificationHandle(session, application, options)
    }
    // A throw here broke every app that upgraded without editing its manifest (#205).
    KiteLog.log(
        "MediaNotification",
        "the manifest does not declare android.permission.WAKE_LOCK, so the notification holds no wake lock; " +
            "declare it for MediaNotificationOptions.wakeLocks = ${options.wakeLocks}",
    )
    return MediaNotificationHandle(session, application, options.copy(wakeLocks = WakeLockPolicy.None))
}

private fun grants(context: Context, permission: String): Boolean =
    context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

private fun declaresMediaService(context: Context): Boolean {
    val component = ComponentName(context, KitePlayerMediaService::class.java)
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getServiceInfo(component, PackageManager.ComponentInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getServiceInfo(component, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}

/**
 * One attached media notification.
 *
 * It reads the player and the session's picture, decides with [MediaNotificationMachine], and acts
 * on the main thread, where the service's callbacks arrive too, so nothing here needs a lock.
 */
internal class MediaNotificationHandle(
    private val session: KitePlayerMediaSession,
    private val context: Context,
    private val options: MediaNotificationOptions,
) : AutoCloseable {

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val machine = MediaNotificationMachine(options.pausedForegroundTimeout)
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val timer = Runnable { decide(MediaNotificationEvent.TimerFired) }
    private val launchApp: PendingIntent? by lazy { MediaNotificationIntents.launchApp(context) }
    private val wakeLocks = PlaybackWakeLocks.forPolicy(context, options.wakeLocks)

    // Main thread only, from here down.
    private var mode = MediaNotificationMode.Hidden
    private var content: MediaNotificationContent? = null

    /** The running service is in the foreground because this handle put it there. */
    private var inForeground = false

    /** A start for the foreground was sent, and the service has not received it yet. */
    private var startInFlight = false

    /** Android refused the foreground, and is asked again only when playback starts again. */
    private var refused = false
    private var closed = false

    init {
        manager.createNotificationChannel(
            NotificationChannel(options.channelId, options.channelName, NotificationManager.IMPORTANCE_LOW).apply {
                if (playbackChannelHidesBadge(Build.VERSION.SDK_INT)) setShowBadge(false)
            },
        )
        options.contentIntent?.let(session::setSessionActivity)
        onMain { if (!closed) MediaNotificationRegistry.attach(this) }
        scope.launch {
            combine(
                session.player.state,
                session.artworkState,
                session.customActionsState,
                session.pickPendingState,
            ) { snapshot, artwork, actions, pending ->
                snapshot.toMediaNotificationContent(artwork, actions).whilePicking(pending)
            }.distinctUntilChanged().collect { next -> main.post { onContent(next) } }
        }
    }

    /** What a start for the foreground shows: the newest notification, or null before anything was read. */
    fun notificationForStart(): Notification? = content?.let { build(it, ongoing = true) }

    /** The service received [intent]: the start this handle sent, or a press in the notification. */
    fun onServiceStarted(intent: Intent?, refusal: IllegalStateException?) {
        if (closed) return
        if (intent?.action == MediaNotificationIntents.ACTION_FOREGROUND) {
            startInFlight = false
            if (refusal == null) inForeground = true else onRefused(refusal)
        }
        val controls = session.controls
        when (MediaNotificationCommand.forAction(intent?.action)) {
            MediaNotificationCommand.Previous -> controls.onSkipToPrevious()
            MediaNotificationCommand.Play -> controls.onPlay()
            MediaNotificationCommand.Pause -> controls.onPause()
            MediaNotificationCommand.Next -> controls.onSkipToNext()
            MediaNotificationCommand.Custom -> {
                val id = intent?.getStringExtra(MediaNotificationIntents.EXTRA_CUSTOM_ID)
                if (id != null) controls.onCustomAction(id, null)
            }
            MediaNotificationCommand.Dismiss -> return decide(MediaNotificationEvent.Dismissed)
            null -> Unit
        }
        // A press can start the service when it was not running; this settles it either way.
        render()
    }

    fun onTaskRemoved() {
        if (!closed) decide(MediaNotificationEvent.TaskRemoved)
    }

    /** Android stopped the service, which it does to a background service after a while. */
    fun onServiceGone() {
        inForeground = false
        startInFlight = false
    }

    override fun close() {
        scope.cancel()
        onMain {
            if (closed) return@onMain
            decide(MediaNotificationEvent.Closed)
            closed = true
            wakeLocks.release()
            main.removeCallbacks(timer)
            MediaNotificationRegistry.detach(this)
        }
    }

    private fun onContent(next: MediaNotificationContent) {
        if (closed) return
        val previous = content
        content = next
        wakeLocks.onActive(next.playing || next.waitsToGoOn)
        // Playback starting again is a new chance for a foreground that Android refused.
        if (next.playing && previous?.playing != true) refused = false
        when (previous?.status) {
            next.status -> render()
            else -> decide(MediaNotificationEvent.StatusChanged(next.status))
        }
    }

    private fun decide(event: MediaNotificationEvent) {
        // A closed handle must not touch the service, which may belong to a newer handle by now.
        if (closed) return
        val decision = machine.on(event)
        mode = decision.mode
        main.removeCallbacks(timer)
        decision.checkAfter?.let { main.postDelayed(timer, it.inWholeMillisecondsRoundedUp()) }
        // The player may already be closed when an application closes it before this handle.
        if (decision.pause) { val _ = runCatching { session.player.pause(PauseReason.Remote) } }
        render()
        // Last, so an application that closes the player from here finds the notification gone.
        dismissalOf(decision)?.let { reason -> options.onDismissed?.invoke(reason) }
    }

    private fun render() {
        val content = content
        when {
            mode == MediaNotificationMode.Hidden -> hide()
            content == null -> Unit
            mode == MediaNotificationMode.Foreground -> showInForeground(content)
            else -> showDismissable(content)
        }
    }

    private fun hide() {
        val service = MediaNotificationRegistry.service
        // A service started for the foreground must get there before it may stop, or Android ends
        // the process. When that start lands it asks again, and is stopped then.
        if (service != null && !startInFlight) MediaNotificationRegistry.stop(service)
        inForeground = false
        manager.cancel(options.notificationId)
    }

    private fun showInForeground(content: MediaNotificationContent) {
        val service = MediaNotificationRegistry.service
        when {
            // The start shows the newest notification when it lands.
            startInFlight -> Unit
            // Posting under the same id replaces it and keeps it the service's.
            inForeground && service != null ->
                manager.notify(options.notificationId, build(content, ongoing = true))
            refused -> manager.notify(options.notificationId, build(content, ongoing = false))
            service != null -> askForForeground {
                service.enterForeground(options.notificationId, build(content, ongoing = true))
                inForeground = true
            }
            else -> askForForeground {
                val start = MediaNotificationIntents.foregroundStart(context, options)
                startInFlight = context.startForegroundService(start) != null
                if (!startInFlight) manager.notify(options.notificationId, build(content, ongoing = false))
            }
        }
    }

    private fun showDismissable(content: MediaNotificationContent) {
        // Posted before leaving the foreground, so the notification is never missing in between.
        manager.notify(options.notificationId, build(content, ongoing = false))
        val service = MediaNotificationRegistry.service
        if (inForeground && service != null) service.leaveForeground(removeNotification = false)
        inForeground = false
    }

    private inline fun askForForeground(start: () -> Unit) {
        try {
            start()
        } catch (error: IllegalStateException) {
            if (!isForegroundRefusal(error)) throw error
            onRefused(error)
        }
    }

    private fun onRefused(error: IllegalStateException) {
        refused = true
        startInFlight = false
        inForeground = false
        content?.let { manager.notify(options.notificationId, build(it, ongoing = false)) }
        options.onForegroundRefused?.invoke(error)
    }

    private fun build(content: MediaNotificationContent, ongoing: Boolean): Notification =
        buildMediaNotification(
            context,
            options,
            content,
            session.platformToken,
            options.contentIntent ?: session.sessionActivityIntent ?: launchApp,
            ongoing,
        )

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }
}

/**
 * Whether the playback channel asks for no dot on the launcher icon. Android 8.0 and 8.1 put one there
 * for every channel that does not ask, so a playing item looked like a message waiting; from Android 9
 * the system leaves a media notification's dot off by itself (#426). A channel the application created
 * first under the same id keeps its own choice, because Android does not change it on a second creation.
 */
internal fun playbackChannelHidesBadge(sdk: Int): Boolean = sdk < Build.VERSION_CODES.P

/** Rounded up, so the timer never fires before the machine's own clock says the wait is over. */
private fun Duration.inWholeMillisecondsRoundedUp(): Long = (inWholeMicroseconds + 999) / 1000
