package io.github.yuroyami.kiteplayer

import android.content.Context
import android.content.pm.PackageManager
import io.github.yuroyami.kiteplayer.internal.AndroidApplicationContext

/**
 * Gives KitePlayer the application context, in place of the content providers in the manifest (#1224).
 *
 * Call it once, in `Application.onCreate`, before the first item opens. KitePlayer then plays the
 * address of a bundled Compose resource, such as `MediaItem(Res.getUri("files/intro.mp4"))`, and a
 * wait for the network hears when the network comes back. An app whose manifest declares one of the
 * library's providers needs no call. Only the application context of [context] is kept, so an
 * activity may pass itself.
 */
@OptIn(KitePlayerInternalApi::class)
public fun KitePlayer.Companion.install(context: Context) {
    AndroidApplicationContext.keep(context)
}

/**
 * Whether this device allows picture-in-picture at all: the package manager's feature flag.
 *
 * The user's per-app permission and the activity's manifest declaration are still the
 * application's to check, and the activity owns the transition. The context-free
 * `KitePlayer.supportsPictureInPicture` answers a different question on Android: whether a player
 * can be built here, which is the floor for having anything to put in the window.
 */
public fun KitePlayer.Companion.supportsPictureInPicture(context: Context): Boolean =
    context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

/** Whether this device allows picture-in-picture at all. See `KitePlayer.supportsPictureInPicture(context)`. */
@Deprecated(
    "Use KitePlayer.supportsPictureInPicture(context).",
    ReplaceWith("KitePlayer.supportsPictureInPicture(context)", "io.github.yuroyami.kiteplayer.supportsPictureInPicture"),
)
public fun KitePlayerPlatform.supportsPictureInPicture(context: Context): Boolean =
    KitePlayer.supportsPictureInPicture(context)
