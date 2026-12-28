package io.github.yuroyami.kiteplayer.network.dash

/** [vtt] without the whole cues that the player writes beside the settings, which another reader skips (#1704). */
internal fun plainVtt(vtt: String): String = vtt.replace(Regex(" kitecue=\\S+"), "")
