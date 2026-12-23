package io.github.yuroyami.kiteplayer.sample.android

import android.app.Activity
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.media3.asMedia3Player
import java.io.File

/** The `PlayerView` of AndroidX Media3, unchanged, with a KitePlayer behind it. */
internal class Media3Activity : Activity() {
    private lateinit var player: Player

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        player = KitePlayer().asMedia3Player()
        val clip = File(filesDir, BUNDLED_CLIP)
        if (clip.length() == 0L) assets.open(BUNDLED_CLIP).use { asset -> clip.outputStream().use { val _ = asset.copyTo(it) } }
        setContentView(PlayerView(this).also { it.player = player })
        player.setMediaItem(MediaItem.fromUri(clip.path))
        player.prepare()
        player.play()
    }

    override fun onStop() {
        player.pause()
        super.onStop()
    }

    override fun onDestroy() {
        // This closes the KitePlayer too.
        player.release()
        super.onDestroy()
    }
}
