package io.github.yuroyami.kiteplayer.session

import android.app.PendingIntent
import kotlin.time.Duration.Companion.milliseconds

/**
 * Builds [MediaNotificationOptions] one setting at a time, for Java (#1222). A parameter of the type
 * [kotlin.time.Duration] hides the constructor from Java, so Java makes a builder, chains its calls and
 * ends with [build]. Each call has the name of the property it sets, and every call is optional:
 *
 * ```java
 * MediaNotificationOptions options = new MediaNotificationOptionsBuilder(R.drawable.ic_notification)
 *         .pausedForegroundTimeoutMillis(600_000)
 *         .build();
 * ```
 */
public class MediaNotificationOptionsBuilder(smallIcon: Int) {
    private var options = MediaNotificationOptions(smallIcon)

    /** See [MediaNotificationOptions.channelId]. */
    public fun channelId(channelId: String): MediaNotificationOptionsBuilder = set { it.copy(channelId = channelId) }

    /** See [MediaNotificationOptions.channelName]. */
    public fun channelName(channelName: CharSequence): MediaNotificationOptionsBuilder = set { it.copy(channelName = channelName) }

    /** See [MediaNotificationOptions.notificationId]. */
    public fun notificationId(notificationId: Int): MediaNotificationOptionsBuilder = set { it.copy(notificationId = notificationId) }

    /** See [MediaNotificationOptions.contentIntent]. */
    public fun contentIntent(contentIntent: PendingIntent?): MediaNotificationOptionsBuilder = set { it.copy(contentIntent = contentIntent) }

    /** [MediaNotificationOptions.pausedForegroundTimeout] in milliseconds. */
    public fun pausedForegroundTimeoutMillis(millis: Long): MediaNotificationOptionsBuilder =
        set { it.copy(pausedForegroundTimeout = millis.milliseconds) }

    /** See [MediaNotificationOptions.onForegroundRefused]. */
    public fun onForegroundRefused(listener: ForegroundRefusedListener?): MediaNotificationOptionsBuilder =
        set { it.copy(onForegroundRefused = listener?.let { told -> { reason: Throwable -> told.onForegroundRefused(reason) } }) }

    /** See [MediaNotificationOptions.wakeLocks]. */
    public fun wakeLocks(policy: WakeLockPolicy): MediaNotificationOptionsBuilder = set { it.copy(wakeLocks = policy) }

    /** See [MediaNotificationOptions.labels]. */
    public fun labels(labels: MediaNotificationLabels): MediaNotificationOptionsBuilder = set { it.copy(labels = labels) }

    /** See [MediaNotificationOptions.onDismissed]. */
    public fun onDismissed(listener: DismissedListener?): MediaNotificationOptionsBuilder =
        set { it.copy(onDismissed = listener?.let { told -> { reason: MediaNotificationDismissal -> told.onDismissed(reason) } }) }

    /**
     * The options with everything set so far.
     *
     * Each call before this one throws [IllegalArgumentException] for a value that
     * [MediaNotificationOptions] refuses, and so does the constructor for an icon of zero.
     */
    public fun build(): MediaNotificationOptions = options

    private inline fun set(change: (MediaNotificationOptions) -> MediaNotificationOptions): MediaNotificationOptionsBuilder = apply {
        options = change(options)
    }

    /** Told when Android refuses the foreground. A lambda in Java, with no `Unit` to return. */
    public fun interface ForegroundRefusedListener {
        /** See [MediaNotificationOptions.onForegroundRefused]. */
        public fun onForegroundRefused(reason: Throwable)
    }

    /** Told when the user puts the notification away. A lambda in Java, with no `Unit` to return. */
    public fun interface DismissedListener {
        /** See [MediaNotificationOptions.onDismissed]. */
        public fun onDismissed(reason: MediaNotificationDismissal)
    }
}
