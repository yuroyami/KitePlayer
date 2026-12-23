package io.github.yuroyami.kiteplayer.session

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.session.MediaSession
import android.os.Build
import android.view.KeyEvent
import io.github.yuroyami.kiteplayer.KiteLog

/**
 * Plays again what [KitePlayerResumption] saved when a headset's play button is pressed after Android
 * stopped the application (#1332).
 *
 * The application declares it beside its [KitePlayerResumptionService], and saves with
 * [KitePlayerResumption.save]:
 *
 * ```xml
 * <receiver
 *     android:name="io.github.yuroyami.kiteplayer.session.KitePlayerMediaButtonReceiver"
 *     android:exported="false">
 *     <intent-filter>
 *         <action android:name="android.intent.action.MEDIA_BUTTON" />
 *     </intent-filter>
 * </receiver>
 *
 * <service
 *     android:name=".PlaybackResumption"
 *     android:exported="true"
 *     android:foregroundServiceType="mediaPlayback">
 *     <intent-filter>
 *         <action android:name="android.media.browse.MediaBrowserService" />
 *     </intent-filter>
 * </service>
 * ```
 *
 * Every [KitePlayerMediaSession] then names it to Android, which sends it the button while no session
 * of the application lives. On a play key it starts the resumption service in the foreground, which
 * calls [KitePlayerResumptionService.onResume]. With nothing saved it does nothing, and so does any
 * other key. The service needs the same permissions as [KitePlayerMediaService].
 */
public class KitePlayerMediaButtonReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.takeIf { it.action == Intent.ACTION_MEDIA_BUTTON }?.keyEvent() ?: return
        if (!keyStartsPlayback(key.keyCode, key.action, key.repeatCount)) return
        // Android ends an application that starts for the foreground and shows no notification in
        // time, so nothing starts unless there is something to play.
        if (KitePlayerResumption.load(context) == null) return
        val service = resumptionServiceOf(context) ?: return
        val start = Intent(KitePlayerResumptionService.ACTION_RESUME).setComponent(service)
        try {
            context.startForegroundService(start)
        } catch (error: IllegalStateException) {
            if (!isForegroundRefusal(error)) throw error
            KiteLog.log(TAG, "Android refused to start the resumption service for a media button: ${error.message}")
        }
    }

    private fun Intent.keyEvent(): KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelableExtra(Intent.EXTRA_KEY_EVENT)
    }

    internal companion object {
        private const val TAG = "MediaButton"

        /** Names this receiver to [session], when the manifest of the application declares it. */
        fun nameTo(session: MediaSession, context: Context) {
            val receiver = ComponentName(context, KitePlayerMediaButtonReceiver::class.java)
            if (!declares(context, receiver)) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                session.setMediaButtonBroadcastReceiver(receiver)
            } else {
                val press = Intent(Intent.ACTION_MEDIA_BUTTON).setComponent(receiver)
                // Android writes the key into this intent, so it has to stay mutable. Below Android
                // 12 every pending intent is, unless it says otherwise.
                @Suppress("DEPRECATION")
                session.setMediaButtonReceiver(PendingIntent.getBroadcast(context, 0, press, PendingIntent.FLAG_UPDATE_CURRENT))
            }
        }

        private fun declares(context: Context, receiver: ComponentName): Boolean = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getReceiverInfo(receiver, PackageManager.ComponentInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getReceiverInfo(receiver, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

        /** The application's own [KitePlayerResumptionService], when it may enter the foreground for media. */
        private fun resumptionServiceOf(context: Context): ComponentName? {
            val browse = Intent("android.media.browse.MediaBrowserService").setPackage(context.packageName)
            val found = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.queryIntentServices(browse, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentServices(browse, 0)
            }
            val service = found.mapNotNull { it.serviceInfo }.firstOrNull { isResumptionService(it.name, context.classLoader) }
            if (service == null) {
                KiteLog.log(TAG, "a play button found no KitePlayerResumptionService in the manifest, so nothing plays")
                return null
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !playsMedia(service.foregroundServiceType)) {
                KiteLog.log(TAG, "${service.name} needs android:foregroundServiceType=\"mediaPlayback\" to play from a media button")
                return null
            }
            return ComponentName(service.packageName, service.name)
        }
    }
}

/** Whether a key pressed while no session lives starts playback: a play key, once for each press. */
internal fun keyStartsPlayback(keyCode: Int, action: Int, repeat: Int): Boolean =
    action == KeyEvent.ACTION_DOWN && repeat == 0 &&
        (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == KeyEvent.KEYCODE_HEADSETHOOK)

/** Whether [types], the foreground types a service declares, hold the one for media. */
internal fun playsMedia(types: Int): Boolean = types and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK != 0

/** Whether the class [name] is a [KitePlayerResumptionService], which the manifest does not say. */
internal fun isResumptionService(name: String, loader: ClassLoader?): Boolean =
    runCatching { KitePlayerResumptionService::class.java.isAssignableFrom(Class.forName(name, false, loader)) }.getOrDefault(false)
