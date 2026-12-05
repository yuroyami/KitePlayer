package io.github.yuroyami.kiteplayer.sample.android

import android.content.Context
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.sample.shared.SONG_TYPES
import io.github.yuroyami.kiteplayer.sample.shared.SampleLibrary
import io.github.yuroyami.kiteplayer.sample.shared.SampleTrack
import io.github.yuroyami.kiteplayer.session.KitePlayerLibraryService
import io.github.yuroyami.kiteplayer.session.KitePlayerResumption
import io.github.yuroyami.kiteplayer.session.MediaLibrary
import io.github.yuroyami.kiteplayer.session.MediaNotificationOptions
import io.github.yuroyami.kiteplayer.session.attachMediaSession
import java.io.File

/**
 * Shows the sample's songs in Android Auto and Android Automotive (#644), and plays the last song
 * again from Android's media resume card after the app was closed (#431).
 *
 * A pick or a resume with no screen open plays on a player of its own, under the library's media
 * notification, until the app opens again, which closes it.
 */
internal class SampleLibraryService : KitePlayerLibraryService() {
    override fun createLibrary(): MediaLibrary = SampleCar.library(applicationContext)

    override fun player(): KitePlayer {
        ResumedPlayer.close()
        val player = KitePlayer()
        ResumedPlayer.player = player
        player.attachMediaSession(applicationContext, MediaNotificationOptions(smallIcon = android.R.drawable.ic_media_play))
        return player
    }
}

/** The app's one library, because Android may create the service many times in one process. */
internal object SampleCar {
    @Volatile
    private var held: SampleLibrary? = null

    fun library(context: Context): SampleLibrary = held ?: synchronized(this) {
        held ?: SampleLibrary { songs(context.applicationContext) }.also { held = it }
    }

    /** Every song in the APK, copied out once each, because the player opens a path. */
    private fun songs(context: Context): List<SampleTrack> =
        context.assets.list("").orEmpty()
            .filter { name -> SONG_TYPES.any { name.endsWith(".$it", ignoreCase = true) } }
            .sorted()
            .map { name ->
                val out = File(context.filesDir, name)
                if (!out.isFile || out.length() == 0L) {
                    context.assets.open(name).use { input -> out.outputStream().use { input.copyTo(it) } }
                }
                SampleTrack(out.absolutePath, name.substringBeforeLast('.'))
            }
}

/** The player that a car's pick or the resume card started, kept here because no screen owns it. */
internal object ResumedPlayer {
    var player: KitePlayer? = null

    fun close() {
        player?.close()
        player = null
    }
}

/** Saves where [player] is for the resume card, named after the file it plays. */
internal fun saveForResumeCard(context: Context, player: KitePlayer) {
    val memento = player.memento()
    val item = memento.queue.getOrNull(memento.queueIndex) ?: return
    val title = item.uri.substringAfterLast('/').substringBeforeLast('.')
    KitePlayerResumption.save(context, memento, title, context.getString(R.string.app_name))
}
