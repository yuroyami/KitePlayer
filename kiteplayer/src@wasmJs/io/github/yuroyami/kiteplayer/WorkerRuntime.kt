@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteffmpeg.AsyncMediaRuntime
import io.github.yuroyami.kiteffmpeg.KiteFFmpegWeb
import io.github.yuroyami.kiteffmpeg.WebAsyncCodecArtifacts
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegAsyncMediaBackend
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.internal.webWorkDispatcher
import io.github.yuroyami.kiteplayer.libass.KiteLibassWeb
import io.github.yuroyami.kiteplayer.mobile.WebCanvasRendererFactory
import io.github.yuroyami.kiteplayer.output.WebOutputBackend
import io.github.yuroyami.kiteplayer.output.workerOutputBackend
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.js.JsAny

/**
 * The worker's side of [KitePlayerWorker] (#100). The worker binary's `main` calls this and returns;
 * the worker then lives on the messages the page sends it.
 *
 * It answers the page's first message by loading the codec module and building the player, with
 * the canvas and the audio port that came beside that message. From then on it runs each call and
 * replies to it once, applies each control and reports a refused one as a warning, and it sends the
 * page the player's state, progress, statistics and events as they change.
 *
 * Network addresses are read through KiteFFmpeg's async codec module (#568): a read that waits for
 * the network suspends, so the worker keeps decoding and drawing meanwhile. A `blob` address, and
 * every address when no async module loads, is read with synchronous range requests, which a worker
 * may make and a page may not.
 */
public fun runKitePlayerWorker() {
    val runtime = WorkerRuntime(CoroutineScope(SupervisorJob() + webWorkDispatcher))
    workerOnMessage(runtime::receive)
    workerPost(WorkerMessage.Hello(WORKER_PROTOCOL).encode())
}

/** One player in one worker, built by the first message and driven by the rest. */
private class WorkerRuntime(private val scope: CoroutineScope) {

    private var player: KitePlayer? = null

    /** The async codec module's runtime, or null when the worker reads with synchronous requests. */
    private var asyncRuntime: AsyncMediaRuntime? = null
    private var renderer: VideoRenderer? = null
    private var closing = false

    fun receive(data: JsAny?) {
        val message = decodePageMessage(data) ?: return refuseUnreadable(data)
        when (message) {
            is PageMessage.Init -> scope.launch {
                runCatching { start(message, data?.let { jsField(it, "canvas") }, data?.let { jsField(it, "port") }) }
                    .onSuccess { post(WorkerMessage.Ready) }
                    .onFailure { post(WorkerMessage.InitFailed(it.message ?: it.toString())) }
            }
            is PageMessage.Call -> call(message.id, message.command)
            is PageMessage.Close -> close(message.id)
            is PageMessage.Cancel -> cancel(message.id)
            is PageMessage.Send -> send(message.control)
        }
    }

    /**
     * Answers a call or a control this worker could not read, as one from a page of another
     * release sends, instead of leaving the call waiting for ever (#905).
     */
    private fun refuseUnreadable(data: JsAny?) {
        val detail = "this worker file cannot read it: serve the kiteplayer-web-worker.mjs of the page's own release"
        unreadableCall(data)?.let { (id, member) ->
            post(WorkerMessage.Reply(id, Failure.State("${member ?: "the call"}: $detail")))
            return
        }
        unreadableControl(data)?.let { member ->
            post(WorkerMessage.Event(PlayerEvent.Warning(PlaybackWarning.CommandRefused(member, detail))))
        }
    }

    /** The page's audio output latency, as it last sent it (#901). */
    private var outputLatency: Double? = null

    private suspend fun start(init: PageMessage.Init, canvas: JsAny?, port: JsAny?) {
        check(player == null) { "this worker already has a player" }
        // Beside the codec module and without holding back Ready: an ASS track that opens before
        // libass lands is kept until it does, and drawn with the built-in styling if it never
        // does, after ten seconds or 64 MB of waiting data.
        init.libassUrl?.let { url -> scope.launch { val _ = runCatching { KiteLibassWeb.load(url) } } }
        // The blocking module stays loaded beside the async one: thumbnails, filters and a page's
        // own items still use it.
        KiteFFmpegWeb.load(init.codecUrl)
        val reads = loadAsyncRuntime(init)
        asyncRuntime = reads
        // With no port the page has no Web Audio, and the web output's own fallback is a silent
        // clock that keeps the picture moving.
        outputLatency = init.latencySeconds
        val output = port?.let {
            // Read on every ask, so a figure the page sends again reaches the clock (#901).
            workerOutputBackend(it, init.sampleRate, init.channels, { outputLatency }) { resume ->
                post(WorkerMessage.Audio(resume))
            }
        } ?: WebOutputBackend
        // The page's config, with the parts that hold code made here: the page refused a config
        // that set one (#902).
        val config = init.config
        val created = KitePlayer(
            config.copy(
                backends = Backends(
                    backend = reads?.let { KiteFFmpegAsyncMediaBackend(it) } ?: KiteFFmpegMediaBackend(),
                    output = output,
                ),
                network = config.network.copy(
                    ioResolver = if (reads != null) {
                        WorkerAsyncResolver(config.buffer.stallTimeout, config.network.retryOpenFor)
                    } else {
                        SyncHttpResolver(config.buffer.stallTimeout)
                    },
                ),
            ),
        )
        player = created
        if (canvas != null) {
            val made = WebCanvasRendererFactory(canvas).create()
            renderer = made
            created.attachRendererAndAwait(made)
        }
        scope.launch { created.state.collect { post(WorkerMessage.State(it)) } }
        scope.launch { created.progress.collect { post(WorkerMessage.Progressed(it)) } }
        scope.launch { created.stats.collect { post(WorkerMessage.Stats(it)) } }
        scope.launch { created.coverArt.collect { post(WorkerMessage.Cover(it)) } }
        scope.launch { created.events.collect { post(WorkerMessage.Event(it)) } }
    }

    /**
     * The async codec module that [init] names, or null when it names none or none loads. A module
     * that fails to load leaves the worker on synchronous requests, which play everything but a
     * live stream, so the failure is logged and not thrown.
     */
    private suspend fun loadAsyncRuntime(init: PageMessage.Init): AsyncMediaRuntime? {
        if (init.jspiUrl == null && init.asyncifyUrl == null) return null
        return try {
            KiteFFmpegWeb.loadAsyncRuntime(WebAsyncCodecArtifacts(init.jspiUrl, init.asyncifyUrl))
        } catch (failure: Exception) {
            println("KitePlayer worker: the async codec module did not load, so reads block the worker: ${failure.message}")
            null
        }
    }

    /** The calls running, by id, so the page can cancel one (#893). */
    private val calls = HashMap<Int, Job>()

    /**
     * The newest opens that finished, by id. The worker's reads block its one thread, so the page's
     * cancel of an open can arrive only after the open itself has finished; it then stops the
     * player, which leaves it Idle as a cancelled open does (#893).
     */
    private val finishedOpens = ArrayDeque<Int>()

    private fun cancel(id: Int) {
        calls.remove(id)?.let { running ->
            running.cancel()
            return
        }
        if (!finishedOpens.remove(id)) return
        val target = player ?: return
        if (closing) return
        scope.launch { val _ = runCatching { target.stop() } }
    }

    /** Runs [command] on the player and replies to [id] once, whatever happens. */
    private fun call(id: Int, command: Command) {
        val target = player
        if (target == null || closing) {
            post(WorkerMessage.Reply(id, Failure.State("the worker has no player to run ${command.member}")))
            return
        }
        val job = scope.launch {
            val outcome = runCatching { target.perform(command) }
            calls.remove(id)
            if (outcome.isSuccess && (command is Command.Open || command is Command.OpenQueue)) {
                finishedOpens.addLast(id)
                if (finishedOpens.size > FINISHED_OPENS_KEPT) finishedOpens.removeFirst()
            }
            post(WorkerMessage.Reply(id, outcome.exceptionOrNull()?.let(Failure::of), outcome.getOrNull()))
        }
        if (job.isActive) calls[id] = job
    }

    /**
     * Applies [control]. Nobody waits for it, so a refusal is posted as the warning the player
     * itself uses for a control it cannot honour, named by the member the page called.
     */
    private fun send(control: Control) {
        val target = player ?: return
        if (closing) return
        runCatching { target.perform(control) }.onFailure { refused ->
            val detail = refused.message ?: refused.toString()
            post(WorkerMessage.Event(PlayerEvent.Warning(PlaybackWarning.CommandRefused(control.member, detail))))
        }
    }

    private suspend fun KitePlayer.perform(command: Command): Answer? {
        when (command) {
            is Command.Open -> open(command.item)
            is Command.OpenQueue -> openQueue(command.items, command.startIndex)
            is Command.Seek -> seek(command.to, command.mode)
            Command.Stop -> stop()
            Command.SeekToLiveEdge -> seekToLiveEdge()
            Command.Next -> next()
            Command.Previous -> previous()
            is Command.AddToQueue -> addToQueue(command.items, command.index)
            is Command.RemoveFromQueue -> removeFromQueue(command.index)
            is Command.MoveInQueue -> moveInQueue(command.from, command.to)
            is Command.SetQueueOrder -> setQueueOrder(command.order)
            Command.ClearQueue -> clearQueue()
            is Command.StepFrame -> stepFrame(command.direction)
            is Command.SeekToChapter -> seekToChapter(command.index)
            Command.NextChapter -> nextChapter()
            Command.PreviousChapter -> previousChapter()
            is Command.SelectTrack -> return Answer.Change(selectTrack(command.kind, command.track))
            is Command.SelectSecondarySubtitle -> return Answer.Change(selectSecondarySubtitle(command.track))
            is Command.SelectVariant -> selectVariant(command.index)
            is Command.SelectAngle -> selectAngle(command.index)
            is Command.SelectProgram -> selectProgram(command.number)
            is Command.SelectEdition -> selectEdition(command.index)
            is Command.AddExternalSubtitle -> return Answer.Track(addExternalSubtitle(command.source))
            is Command.AddExternalAudio -> return Answer.Track(addExternalAudio(command.source))
            is Command.ReloadExternalSubtitle -> reloadExternalSubtitle(command.track, command.encoding)
            Command.DiagnosticsDump -> return Answer.Text(diagnosticsDump())
            Command.SupportBundle -> return Answer.Text(supportBundle())
            Command.Summary -> return Answer.Summary(playbackSummary())
            Command.WarningHistory -> return Answer.Warnings(warningHistory())
            is Command.ReadPlaylist -> return Answer.Items(readPlaylist(command.uri, command.headers))
            is Command.SeekToSubtitleLine -> return Answer.Time(seekToSubtitleLine(command.offset))
            is Command.StepSubtitleDelay -> return Answer.Time(stepSubtitleDelay(command.offset))
            is Command.SetItemDetails -> setItemDetails(command.title, command.artist, command.album)
            is Command.SetItemChapters -> setItemChapters(command.chapters, command.keepsFileChapters)
            is Command.SetItemCover -> setItemCover(command.cover)
            Command.Memento -> {
                val memento = memento()
                return Answer.Memento(memento.asProperties(includeSecrets = true), memento.queue)
            }
            is Command.Restore -> restore(PlayerMemento.fromProperties(command.properties).copy(queue = command.items))
        }
        return null
    }

    private fun KitePlayer.perform(control: Control) {
        when (control) {
            Control.Play -> play()
            is Control.Pause -> pause(control.reason)
            is Control.SetViewport -> renderer?.setViewport(control.width, control.height, control.scale)
            is Control.SetOutputLatency -> outputLatency = control.seconds
            is Control.RequestSeek -> requestSeek(control.to, control.mode)
            is Control.SetSpeed -> setSpeed(control.value)
            is Control.SetPreservePitch -> setPreservePitch(control.value)
            is Control.SetKeyframeChoice -> setKeyframeChoice(control.choice)
            is Control.SetVolume -> setVolume(control.value, control.over)
            is Control.SetDuckLevel -> setDuckLevel(control.level)
            is Control.SetBalance -> setBalance(control.value)
            is Control.SetStereoMode -> setStereoMode(control.mode)
            is Control.SetNightMode -> setNightMode(control.on)
            is Control.SetDialogueLevel -> setDialogueLevel(control.db)
            is Control.SetReplayGain -> setReplayGain(control.mode, control.preampDb, control.fallbackDb)
            is Control.SetBinauralDownmix -> setBinauralDownmix(control.enabled)
            is Control.SetLoudnessTarget -> setLoudnessTarget(control.lufs)
            is Control.SetVocalRemoval -> setVocalRemoval(control.strength)
            is Control.SetCrossfeed -> setCrossfeed(control.strength, control.onlyOnHeadphones)
            is Control.SetAudioPurpose -> setAudioPurpose(control.purpose)
            is Control.SetOutputMode -> setOutputMode(control.mode, control.passthrough)
            is Control.SetPitch -> setPitch(control.semitones)
            is Control.SetKeptTracks -> setKeptTracks(control.tracks)
            Control.ReportViewerAct -> reportViewerAct()
            is Control.SetPauseAtItemEnd -> setPauseAtItemEnd(control.on)
            is Control.SetSkipSilence -> setSkipSilence(control.on)
            is Control.SetMuted -> setMuted(control.value)
            is Control.SetVideoEnabled -> setVideoEnabled(control.enabled)
            is Control.SetLoop -> control.rounds?.let { setLoop(control.mode, it) } ?: setLoop(control.mode)
            is Control.SetShuffle -> setShuffle(control.enabled, control.seed)
            is Control.SetAbLoop -> {
                val a = control.a
                val rounds = control.rounds
                if (a != null && rounds != null) setAbLoop(a, control.b, rounds) else setAbLoop(a, control.b)
            }
            is Control.SetVideoScale -> setVideoScale(control.mode)
            is Control.SetVideoAdjustments -> setVideoAdjustments(control.value)
            is Control.SetRenderQuality -> setRenderQuality(control.value)
            is Control.SetVideoTransform -> setVideoTransform(control.value)
            is Control.SetCutsBlackBars -> setCutsBlackBars(control.on)
            is Control.SetPictureCrop -> setPictureCrop(control.value)
            is Control.SetSphericalView -> setSphericalView(control.value)
            is Control.SetStereo3dMode -> setStereo3dMode(control.mode)
            is Control.SetHdrPolicy -> setHdrPolicy(control.value)
            is Control.SetVariantLimits -> setVariantLimits(control.maxBitrate, control.maxVideoHeight)
            is Control.SetFlashGuard -> setFlashGuard(control.value)
            is Control.SetSubtitleDelay -> setSubtitleDelay(control.value)
            is Control.SetSubtitleStretch ->
                if (control.secondary) setSecondarySubtitleStretch(control.value) else setSubtitleStretch(control.value)
            is Control.SetSubtitleScale -> setSubtitleScale(control.value)
            is Control.SetSubtitleStyle -> setSubtitleStyle(control.value)
            is Control.SetSubtitlePosition -> setSubtitlePosition(control.value)
            is Control.SetForcedPicturesOnly -> setForcedPicturesOnly(control.value)
            is Control.SetSubtitleSafeArea -> setSubtitleSafeArea(control.value)
            is Control.SetAudioDelay -> setAudioDelay(control.value)
            is Control.SetAudioDelays -> setAudioDelays(control.delays)
            is Control.SetSleepTimer -> setSleepTimer(control.timer, control.fade)
            is Control.SetEqualizer -> setEqualizer(control.settings)
            is Control.SetFurthestPosition -> setFurthestPosition(control.position, control.queueIndex)
            is Control.SetMarkers -> setMarkers(control.markers)
        }
    }

    /** Closes the player, replies, and ends the worker. A second close is answered at once. */
    private fun close(id: Int) {
        if (closing) {
            post(WorkerMessage.Reply(id))
            return
        }
        closing = true
        scope.launch {
            val outcome = runCatching { player?.closeAndAwait() }
            renderer?.close()
            val _ = runCatching { asyncRuntime?.close() }
            asyncRuntime = null
            post(WorkerMessage.Reply(id, outcome.exceptionOrNull()?.let(Failure::of)))
            scope.cancel()
            workerClose()
        }
    }

    private fun post(message: WorkerMessage) = workerPost(message.encode())
}

/** How many finished opens [WorkerRuntime] remembers for a cancel that arrives after them. */
private const val FINISHED_OPENS_KEPT = 8

@JsFun("(receive) => { self.onmessage = (e) => receive(e.data); }")
private external fun workerOnMessage(receive: (JsAny?) -> Unit)

@JsFun("(message) => { self.postMessage(message); }")
private external fun workerPost(message: JsAny)

@JsFun("() => { self.close(); }")
private external fun workerClose()
