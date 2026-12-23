package io.github.yuroyami.kiteplayer.sample.android

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.availability
import io.github.yuroyami.kiteplayer.isAvailable
import io.github.yuroyami.kiteplayer.audioviz.SongMapStore
import io.github.yuroyami.kiteplayer.sample.shared.SampleButton
import io.github.yuroyami.kiteplayer.sample.shared.SampleMedia
import io.github.yuroyami.kiteplayer.sample.shared.SONG_TYPES
import io.github.yuroyami.kiteplayer.sample.shared.SampleTrack
import io.github.yuroyami.kiteplayer.sample.shared.SampleScreen
import io.github.yuroyami.kiteplayer.session.MediaNotificationOptions
import io.github.yuroyami.kiteplayer.session.attachMediaSession
import java.io.File
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The app's front screen: the song built into the APK, drawn by the audio visualiser, or the
 * conformance clip as video when the song is missing. "Other samples" opens the launcher with the
 * presentation comparisons.
 *
 * Its media session shows the library's media notification, which keeps the song playing after the
 * app leaves the screen, and takes audio focus, so the song behaves like a music app's. The session
 * closes with the player.
 */
internal class VisualizerActivity : ComponentActivity() {
    private var player: KitePlayer? = null
    private val scope = MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refuseForceDark()
        // Keep the display awake while this sample is visible, including between tracks.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // A song the resume card started gives way to this screen's own player.
        ResumedPlayer.close()
        val player = if (KitePlayer.isAvailable) KitePlayer() else null
        this.player = player
        player?.attachMediaSession(this, MediaNotificationOptions(smallIcon = android.R.drawable.ic_media_play))
        // Each pause saves the song and its place for Android's media resume card.
        player?.let { p ->
            scope.launch {
                p.state.map { it.status }.distinctUntilChanged().filter { it == PlaybackStatus.Paused }
                    .collect { saveForResumeCard(this@VisualizerActivity, p) }
            }
        }
        // A scanned song map outlives the process here, so a song played before is mapped at once.
        val songMaps = SongMapStore.inDirectory(File(cacheDir, "songmaps").absolutePath)
        // Every song in the APK, copied out once each. The player opens a path, so they all have
        // to land in the app's own files; a song already there is left alone.
        val songs = assets.list("").orEmpty()
            .filter { name -> SONG_TYPES.any { name.endsWith(".$it", ignoreCase = true) } }
            .sorted()
        val media = if (songs.isEmpty()) {
            SampleMedia(listOf(SampleTrack(materialise(CLIP).absolutePath, "Test clip")), songMissing = true)
        } else {
            SampleMedia(songs.map { SampleTrack(materialise(it).absolutePath, it.substringBeforeLast('.')) },
                songMissing = false)
        }
        setContent {
            if (player == null) {
                BasicText(
                    "KitePlayer cannot run here: ${KitePlayer.availability}",
                    style = TextStyle(color = Color.White),
                )
            } else {
                SampleScreen(player, media, songMapStore = songMaps) {
                    SampleButton("Other samples") {
                        // The other samples play their own clip, so this one pauses first. Leaving
                        // any other way keeps the song going, which is what the lock screen is for.
                        player.pause()
                        startActivity(Intent(this@VisualizerActivity, SampleLauncherActivity::class.java))
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        try {
            super.onDestroy()
        } finally {
            scope.cancel()
            player?.let { saveForResumeCard(this, it) }
            // The media session closes itself with the player.
            player?.close()
        }
    }

    /** Copies an asset out once, because the player opens a path. */
    private fun materialise(asset: String): File {
        val out = File(filesDir, asset)
        if (!out.isFile || out.length() == 0L) {
            assets.open(asset).use { input -> out.outputStream().use { input.copyTo(it) } }
        }
        return out
    }

    private companion object {
        const val CLIP = "sync1080p30.mp4"
    }
}
