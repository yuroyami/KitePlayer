package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.InterstitialEnd
import io.github.yuroyami.kiteplayer.InterstitialPlayback
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerEvent
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration

/** Where the answers of ad servers come from, so a test can stand in for them. */
internal interface AdServer : AdReporter {
    /** The text at [uri]. Throws [AdServerSilent] when nothing came in time, and any other exception for a failure. */
    suspend fun read(uri: String, headers: Map<String, String>): String
}

/** An ad server that did not answer in time. */
internal class AdServerSilent(message: String) : Exception(message)

/** Asks the servers over HTTP. One client carries the cookies from an answer to the calls of its ads. */
internal class HttpAdServer(private val timeout: Duration) : AdServer, AutoCloseable {
    private val opened = lazy { itemClient() }

    override suspend fun read(uri: String, headers: Map<String, String>): String = ask(uri, headers) { response ->
        if (!response.status.isSuccess()) throw IllegalStateException("the server answered ${response.status}")
        val bytes = response.bodyAsChannel().readRemaining(MAX_ANSWER + 1L).readByteArray()
        check(bytes.size <= MAX_ANSWER) { "the answer is longer than $MAX_ANSWER bytes" }
        bytes.decodeToString()
    }

    override suspend fun report(call: AdCall) = ask(call.uri, emptyMap()) { }

    private suspend fun <T> ask(uri: String, headers: Map<String, String>, block: suspend (HttpResponse) -> T): T {
        // The answer is boxed, so that a null of the timeout is not one of the block.
        val answer = withTimeoutOrNull(timeout) {
            listOf(opened.value.prepareGet(uri) { for ((name, value) in headers) this.headers.append(name, value) }.execute { block(it) })
        }
        return (answer ?: throw AdServerSilent("the server did not answer within $timeout")).single()
    }

    override fun close() {
        if (opened.isInitialized()) opened.value.close()
    }

    private companion object {
        const val MAX_ANSWER = 4 * 1024 * 1024
    }
}

/** Makes the calls of ads through [reporter], with the placeholders of each address filled in. */
internal class AdCalls(private val reporter: AdReporter) {
    /** Makes the calls that [tracking] holds for [event], one after another. */
    suspend fun all(event: AdEvent, ad: Ad?, tracking: List<AdTracking>, playback: InterstitialPlayback? = null, error: Int? = null) {
        for (each in tracking) if (each.event == event) one(each, ad, playback, error)
    }

    suspend fun one(tracking: AdTracking, ad: Ad?, playback: InterstitialPlayback? = null, error: Int? = null) {
        try {
            reporter.report(AdCall(tracking.event, filledIn(tracking.uri, ad?.media?.uri, playback?.position, error), ad))
        } catch (failure: Exception) {
            // A call that fails stops nothing. A cancel of this call does.
            currentCoroutineContext().ensureActive()
        }
    }
}

/** [uri] with the placeholders of VAST that the player knows a value for. The others stay as they are. */
internal fun filledIn(uri: String, asset: String? = null, played: Duration? = null, error: Int? = null): String {
    if ('[' !in uri && "%5B" !in uri && "%5b" !in uri) return uri
    return PLACEHOLDER.replace(uri) { match ->
        val value = when (match.groupValues[1].uppercase()) {
            "CACHEBUSTING" -> Random.nextInt(10_000_000, 100_000_000).toString()
            "TIMESTAMP" -> Clock.System.now().toString()
            "ERRORCODE" -> error?.toString()
            "ASSETURI" -> asset
            "ADPLAYHEAD", "CONTENTPLAYHEAD", "MEDIAPLAYHEAD" -> played?.let(::vastTime)
            else -> null
        }
        value?.encodeURLParameter() ?: match.value
    }
}

private val PLACEHOLDER = Regex("(?:\\[|%5[Bb])([A-Za-z]+)(?:\\]|%5[Dd])")

/** [time] as VAST writes it, such as `00:01:05.250`. */
internal fun vastTime(time: Duration): String = time.toComponents { hours, minutes, seconds, nanos ->
    fun two(value: Number) = value.toString().padStart(2, '0')
    "${two(hours)}:${two(minutes)}:${two(seconds)}.${(nanos / 1_000_000).toString().padStart(3, '0')}"
}

/** Follows what the player does with the ads of [schedule], and has [calls] make the calls that each step wants. */
internal class AdTracker(private val schedule: AdSchedule, private val calls: AdCalls) {
    private sealed interface Step {
        class Event(val event: PlayerEvent) : Step
        class Playing(val playback: InterstitialPlayback?) : Step
        class State(val paused: Boolean, val muted: Boolean) : Step
    }

    private var now: AdBreak? = null
    private var ad: Ad? = null
    private var index = 0
    private var latest: InterstitialPlayback? = null
    private var shown = false
    private var paused = false
    private var muted = false

    /** The state that the ad's servers were told of. */
    private var toldPaused = false
    private var toldMuted = false
    private var offsets: List<AdTracking> = emptyList()

    suspend fun run(events: Flow<PlayerEvent>, playing: Flow<InterstitialPlayback?>, states: Flow<PlayerSnapshot>) = coroutineScope {
        // The calls take time, and no step may be lost meanwhile. Undispatched, so nothing after this call is missed.
        val steps = Channel<Step>(Channel.UNLIMITED)
        launch(start = CoroutineStart.UNDISPATCHED) {
            events.collect {
                if (it is PlayerEvent.InterstitialStarted || it is PlayerEvent.InterstitialProgressed || it is PlayerEvent.InterstitialEnded) steps.send(Step.Event(it))
            }
        }
        launch(start = CoroutineStart.UNDISPATCHED) { playing.collect { steps.send(Step.Playing(it)) } }
        launch(start = CoroutineStart.UNDISPATCHED) {
            states.collect { steps.send(Step.State(it.status == PlaybackStatus.Paused, it.muted || it.volume == 0f)) }
        }
        for (step in steps) take(step)
    }

    private suspend fun take(step: Step) {
        when (step) {
            is Step.State -> {
                paused = step.paused
                muted = step.muted
                tellState()
            }
            is Step.Playing -> step.playback?.let { if (isCurrent(it)) moved(it) }
            is Step.Event -> when (val event = step.event) {
                is PlayerEvent.InterstitialStarted -> started(event.playback)
                is PlayerEvent.InterstitialProgressed -> if (isCurrent(event.playback)) quarter(event.playback, event.percent)
                is PlayerEvent.InterstitialEnded -> if (isCurrent(event.playback)) ended(event.playback, event.reason)
                else -> Unit
            }
        }
    }

    /** Whether [playback] is of the ad that the last start named. The position comes over another flow, and can be of another. */
    private fun isCurrent(playback: InterstitialPlayback): Boolean =
        ad != null && playback.assetIndex == index && schedule.breakOf(playback) === now

    private suspend fun started(playback: InterstitialPlayback) {
        val next = schedule.breakOf(playback)
        if (next !== now) {
            leaveBreak()
            now = next
            if (next != null) calls.all(AdEvent.BreakStart, null, next.tracking, playback)
        }
        index = playback.assetIndex
        ad = next?.ads?.getOrNull(index)
        latest = playback
        shown = false
        offsets = ad?.tracking.orEmpty().filter { it.event == AdEvent.Progress && it.offset != null }.sortedBy { it.offset }
    }

    private suspend fun moved(playback: InterstitialPlayback) {
        latest = playback
        if (playback.position > Duration.ZERO) show(playback)
        while (shown) {
            val next = offsets.firstOrNull()?.takeIf { checkNotNull(it.offset) <= playback.position } ?: break
            offsets = offsets.drop(1)
            calls.one(next, ad, playback)
        }
    }

    /** The first part of the ad played, which is what counts as showing it. */
    private suspend fun show(playback: InterstitialPlayback) {
        if (shown) return
        shown = true
        toldPaused = false
        toldMuted = false
        for (event in listOf(AdEvent.Impression, AdEvent.CreativeView, AdEvent.Start)) tell(event, playback)
        tellState()
    }

    private suspend fun tellState() {
        val playback = latest ?: return
        if (!shown) return
        if (paused != toldPaused) {
            toldPaused = paused
            tell(if (paused) AdEvent.Pause else AdEvent.Resume, playback)
        }
        if (muted != toldMuted) {
            toldMuted = muted
            tell(if (muted) AdEvent.Mute else AdEvent.Unmute, playback)
        }
    }

    private suspend fun quarter(playback: InterstitialPlayback, percent: Int) {
        show(playback)
        moved(playback)
        val event = when (percent) {
            25 -> AdEvent.FirstQuartile
            50 -> AdEvent.Midpoint
            75 -> AdEvent.ThirdQuartile
            else -> AdEvent.Complete
        }
        tell(event, playback)
    }

    private suspend fun ended(playback: InterstitialPlayback, reason: InterstitialEnd) {
        moved(playback)
        when (reason) {
            InterstitialEnd.Skipped -> tell(AdEvent.Skip, playback)
            InterstitialEnd.Failed -> calls.all(AdEvent.Error, ad, ad?.tracking.orEmpty(), playback, VastError.CANNOT_PLAY)
            else -> Unit
        }
        ad = null
        latest = null
        shown = false
        val left = reason == InterstitialEnd.Sought || reason == InterstitialEnd.Stopped
        if (left || index == now?.ads?.lastIndex) leaveBreak()
    }

    private suspend fun leaveBreak() {
        val over = now ?: return
        now = null
        ad = null
        calls.all(AdEvent.BreakEnd, null, over.tracking)
    }

    private suspend fun tell(event: AdEvent, playback: InterstitialPlayback) = calls.all(event, ad, ad?.tracking.orEmpty(), playback)
}
