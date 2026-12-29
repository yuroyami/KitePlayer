@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.CoverArt
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.VideoScale
import kotlin.coroutines.CoroutineContext
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * When a poster, the picture before the first picture of a film, shows (#1728).
 *
 * @property showsAtEnd whether it comes back at the end of the last item. Off by default, so the last picture stays.
 * @property staysForSound whether it stays while an item plays that has sound and no picture. On by default.
 * @property fade how long it takes to fade away once the first picture is there. Zero takes it away at once.
 */
public class PosterOptions(
    public val showsAtEnd: Boolean = false,
    public val staysForSound: Boolean = true,
    public val fade: Duration = 300.milliseconds,
) {
    init {
        require(fade >= Duration.ZERO && fade.isFinite()) { "the fade of a poster must be a finite time and not negative, was $fade" }
    }

    /** [fade] in milliseconds, for Java and Swift. */
    public val fadeMillis: Long get() = fade.inWholeMilliseconds

    override fun equals(other: Any?): Boolean =
        this === other || (other is PosterOptions && showsAtEnd == other.showsAtEnd && staysForSound == other.staysForSound && fade == other.fade)

    override fun hashCode(): Int = 31 * (31 * showsAtEnd.hashCode() + staysForSound.hashCode()) + fade.hashCode()

    override fun toString(): String = "PosterOptions(showsAtEnd=$showsAtEnd, staysForSound=$staysForSound, fade=$fade)"

    /** These options with the named ones replaced. */
    public fun copy(showsAtEnd: Boolean = this.showsAtEnd, staysForSound: Boolean = this.staysForSound, fade: Duration = this.fade): PosterOptions =
        PosterOptions(showsAtEnd, staysForSound, fade)

    public companion object {
        /** What a view uses when the app sets nothing. */
        public val Default: PosterOptions = PosterOptions()

        /** The options with the fade in milliseconds, for Java and Swift. */
        @kotlin.jvm.JvmStatic
        public fun ofMillis(showsAtEnd: Boolean, staysForSound: Boolean, fadeMillis: Long): PosterOptions =
            PosterOptions(showsAtEnd, staysForSound, fadeMillis.milliseconds)
    }
}

/** Whether a poster belongs over a player in the state [snapshot], whose item showed a picture when [pictureShown]. */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public fun posterBelongs(snapshot: PlayerSnapshot, pictureShown: Boolean, options: PosterOptions): Boolean = when {
    pictureShown -> options.showsAtEnd && snapshot.status == PlaybackStatus.Ended
    options.staysForSound -> true
    // A film that opens has no picture size yet, so only an item that is open and has none counts as sound.
    else -> snapshot.videoSize != null || snapshot.status in NOT_OPEN
}

private val NOT_OPEN = setOf(PlaybackStatus.Idle, PlaybackStatus.Opening, PlaybackStatus.Failed)

/**
 * [posterBelongs] as it changes. An item that follows without a gap gets a moment for its first picture, so its poster does
 * not flash up between two films.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public fun posterShows(state: StateFlow<PlayerSnapshot>, pictureShown: StateFlow<Boolean>, options: PosterOptions): Flow<Boolean> = channelFlow {
    var last: Boolean? = null
    combine(state, pictureShown) { snapshot, shown ->
        posterBelongs(snapshot, shown, options) to (snapshot.status == PlaybackStatus.Playing && snapshot.videoSize != null)
    }.distinctUntilChanged().collectLatest { (belongs, plays) ->
        if (belongs && plays && last == false) delay(JOIN_PATIENCE)
        last = belongs
        send(belongs)
    }
}.distinctUntilChanged()

private val JOIN_PATIENCE = 250.milliseconds

/** What a native view draws of its poster: [picture] at [scale], or nothing once [shown] is false or there is no picture. */
internal class PosterLook<P : Any>(val picture: P?, val scale: VideoScale, shown: Boolean) {
    val shown: Boolean = shown && picture != null
}

/**
 * The poster of one native view: which picture, and when. [draw] gets each change on the thread of [main], and does the fade.
 * [decode] turns the bytes of an item's own cover into the toolkit's picture, off that thread.
 */
internal class PosterDriver<P : Any>(
    private val main: CoroutineContext,
    private val decode: (ByteArray) -> P?,
    private val draw: (PosterLook<P>) -> Unit,
) {
    var picture: P? = null
        set(value) {
            if (field === value) return
            field = value
            restart()
        }

    var usesCover: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            restart()
        }

    var options: PosterOptions = PosterOptions.Default
        set(value) {
            if (field == value) return
            field = value
            restart()
        }

    private class Source(val state: StateFlow<PlayerSnapshot>, val pictureShown: StateFlow<Boolean>, val cover: StateFlow<CoverArt?>)

    private var source: Source? = null
    private var watch: Job? = null

    fun follow(state: StateFlow<PlayerSnapshot>, pictureShown: StateFlow<Boolean>, cover: StateFlow<CoverArt?>) {
        source = Source(state, pictureShown, cover)
        restart()
    }

    /** No player: the poster of the app shows, as it does before the open. */
    fun unfollow() {
        source = null
        restart()
    }

    fun close() {
        watch?.cancel()
        watch = null
    }

    private fun restart() {
        watch?.cancel()
        watch = null
        val own = picture
        val from = source
        if (from == null || (own == null && !usesCover)) {
            draw(PosterLook(own, VideoScale.Fit, own != null))
            return
        }
        val rules = options
        // Drawn now, so the poster stands in the same frame as the view and not in the next one.
        draw(PosterLook(own, from.state.value.videoScale, posterBelongs(from.state.value, from.pictureShown.value, rules)))
        watch = CoroutineScope(main).launch {
            coroutineScope {
                val shows = posterShows(from.state, from.pictureShown, rules)
                combine(shows, from.state.map { it.videoScale }.distinctUntilChanged(), pictures(own, from)) { shown, scale, drawn ->
                    PosterLook(drawn, scale, shown)
                }.collect { draw(it) }
            }
        }
    }

    private fun pictures(own: P?, from: Source): Flow<P?> = channelFlow {
        if (own != null) {
            send(own)
            return@channelFlow
        }
        from.cover.collectLatest { cover -> send(cover?.let { withContext(Dispatchers.Default) { decode(it.bytes) } }) }
    }
}
