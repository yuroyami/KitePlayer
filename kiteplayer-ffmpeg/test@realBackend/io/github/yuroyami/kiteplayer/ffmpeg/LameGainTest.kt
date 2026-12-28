package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.runBlocking
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals

/** The gain that LAME writes into the first frame of an MP3 reaches the player, with no tag in the file (#1285). */
class LameGainTest {

    @Test
    fun theGainInTheHeaderOfLameIsRead() = runBlocking {
        openSource(MediaItem("memory://lame.mp3", io = MediaIo.ofBytes(LAME_MP3))).use { source ->
            val stated = source.streams.single().replayGain
            assertEquals(-4.4f, stated?.trackGainDb, "$stated")
        }
    }

    private companion object {
        /** A short sound from LAME, whose header states a track gain and no peak. */
        val LAME_MP3 = Base64.decode(
            "//tAwAAAAAAAAAAAAAAAAAAAAAAASW5mbwAAAA8AAAAFAAACwABoaGhoaGhoaGhoaGhoaGhoaGhojo6Ojo6Ojo6Ojo6Ojo6Ojo6Ojo60tLS0tLS0tLS0" +
            "tLS0tLS0tLS0tNra2tra2tra2tra2tra2tra2tra//////////////////////////8AAAAATGF2ZiBsYW1lAAAAAAAALiwAAAAAJAMGAAAAAAAAAsA9" +
            "ZPvOAAAAAAD/+xDEAAAEdBNVVJCAMKYJrzcaIAIAAa05QAABWTo9UFAIBgkB8HwfB8oCAIBhEHwf1Ag7E4f4g3AEk/bAYDgcDgAAAAAAKIkqmRRkCOkC" +
            "SBaj94UB8BMb8CKUL6gaEvwkDSoKABgwAP/7EsQCg8VYHSAd4AAomwPjQa9oTMwJALxABIYA4Hhn7vamYwOWYcQRJgwAfmBCBgYFIExgXgPFmrSVh5gg" +
            "hmT5xLRhfiimq9Sian4ophhAzHPemfSmaPGbjmJCuJTgm76qMNDjDh0x0//7EMQDg8UEHxgN+yJArYRigb9sSIM+gzCvG+NQzhw06xtDCeBtNcwCBm6o" +
            "dX5rBsmloc/X9CRBiYiZscG7xpiXDtHBX1wb/A7hiahPnCMhniMZmfmZPBiwsweMU+Af+r6KMKETDxwx//sSxAMDxQAfGA37IkC0BCQCvAAFo7M9hjCm" +
            "HJNNvms0uBvzCXBwNJEBBG8mdvhrhM1ng3+v6HZEIApgPgLmAsC4YMQbRpRMKmgSPeYgIVZg+gXmAqCCYHIGJgagYg0AGL28FI0BIgEC//sQxAKABPw7" +
            "SBmjgACQhaDDnmAAGC8LCjIInhXB8mWsMWMlNv3IilnHB2N5vJkAREWZhUFfljwswAOAFQxjtE1PET4BaLyT4TYyn6dQ1W6kiAQkJA1Bo99Z3iJMQU1F" +
            "My4xMDCqqqo=",
        )
    }
}
