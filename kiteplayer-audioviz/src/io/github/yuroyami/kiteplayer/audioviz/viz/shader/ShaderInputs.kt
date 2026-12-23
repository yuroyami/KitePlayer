package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Gestures
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.lift
import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame

/**
 * The readings every program gets. Strips are written once a frame, then handed to any number of
 * programs. With the [source] of the one program that reads them, only the strips it reads are
 * written: the history alone is 64 by 256 pixels, and uploading it for nobody cost that every frame (#1311).
 */
internal class ShaderInputs(private val seed: Float = 1f, source: String? = null) {
    private val readsBands = source.reads("band", "uBandsTex")
    private val readsScope = source.reads("scopeAt", "uScopeTex")
    private val readsHistory = source.reads("history", "uHistoryTex")
    private val data = ShaderData()
    private var writtenAt = Double.NaN
    private val clock = HistoryClock()

    /** How many history rows were written since the last reset, for tests. */
    internal val historyRowsWritten: Long get() = data.historyRowsWritten
    private var lastFrame: SpectrumFrame? = null
    private val cycles = Gestures()

    /** Rewrites the strips that the program reads. Safe to call twice in a frame. */
    fun update(state: VizRenderState) {
        if (state.instant == writtenAt && state.frame === lastFrame) return
        writtenAt = state.instant
        val frame = state.frame
        lastFrame = frame
        cycles.update(state)
        if (readsBands) data.writeBands(frame.bands)
        if (readsScope) data.writeScope(frame.scope, frame.waveformGain)
        data.writePalette(state.palette)
        if (readsHistory) data.writeHistory(frame.bands, clock.rows(state.stepSeconds))
    }

    /** Sets the shared uniform block and the strips on [program]. */
    fun publish(program: ShaderProgram, state: VizRenderState, width: Float, height: Float) {
        val frame = state.frame
        program.uniform("uResolution", width, height)
        program.uniform("uMusicTime", state.musicTime)

        program.uniform("uBass", state.bassMotion)
        program.uniform("uMid", state.body)
        program.uniform("uTreble", state.air)
        program.uniform("uEnergy", frame.level)
        program.uniform("uExposure", state.lift)

        program.uniform("uKick", frame.kickPulse)
        program.uniform("uHat", frame.hatPulse)

        program.uniform("uBpm", frame.bpm)
        program.uniform("uBeatPhase", if (frame.rhythm?.usable == true) frame.beatPhase else 0f)
        program.uniform("uBeatUsable", if (frame.rhythm?.usable == true) 1f else 0f)
        program.uniform("uCyclePhase", cycles.cyclePhase)
        program.uniform("uSlowCyclePhase", cycles.slowCyclePhase)
        program.uniform("uBeatIn", frame.beatInSeconds)

        program.uniform("uKeyHue", frame.keyHue * frame.keyConfidence)
        program.uniform("uSeed", seed)
        data.bindTo(program)
    }

    fun reset() {
        data.clearHistory()
        clock.reset()
        writtenAt = Double.NaN
        lastFrame = null
        cycles.reset()
    }
}

/** Whether this shader source calls [function] or samples [strip]. No source stands for any program. */
private fun String?.reads(function: String, strip: String): Boolean =
    this == null || Regex("\\b(?:$function\\s*\\(|$strip\\b)").containsMatchIn(this)
