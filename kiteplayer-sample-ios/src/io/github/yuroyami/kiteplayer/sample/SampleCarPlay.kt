package io.github.yuroyami.kiteplayer.sample

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.carplay.KitePlayerCarPlay
import io.github.yuroyami.kiteplayer.sample.shared.SONG_TYPES
import io.github.yuroyami.kiteplayer.sample.shared.SampleLibrary
import io.github.yuroyami.kiteplayer.sample.shared.SampleTrack
import io.github.yuroyami.kiteplayer.session.attachMediaSession
import platform.CarPlay.CPInterfaceController
import platform.Foundation.NSBundle

/**
 * The sample's songs in CarPlay (#1021). `CarSceneDelegate.swift` forwards the CarPlay scene here.
 * A pick plays on a player of its own, which shows on the lock screen and in Now Playing.
 */
public object SampleCarPlay {
    private var carPlayer: KitePlayer? = null

    private val car: KitePlayerCarPlay by lazy { KitePlayerCarPlay(SampleLibrary { bundledSongs() }, ::player) }

    /** The car connected. Main thread. */
    public fun connect(interfaceController: CPInterfaceController) {
        car.connect(interfaceController)
    }

    /** The car disconnected. Main thread. */
    public fun disconnect() {
        car.disconnect()
    }

    private fun player(): KitePlayer = carPlayer ?: KitePlayer().also { player ->
        player.attachMediaSession()
        carPlayer = player
    }

    /** The songs the build copied into the app: sample-song, then sample-song-2 up to sample-song-9. */
    private fun bundledSongs(): List<SampleTrack> {
        val bundle = NSBundle.mainBundle
        val names = listOf("sample-song") + (2..9).map { "sample-song-$it" }
        return names.mapNotNull { name ->
            SONG_TYPES.firstNotNullOfOrNull { bundle.pathForResource(name, ofType = it) }?.let { SampleTrack(it, name) }
        }
    }
}
