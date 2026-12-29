@file:OptIn(KitePlayerInternalApi::class, kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.EqualizerSettings
import io.github.yuroyami.kiteplayer.HwdecStatus
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackStats
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

/**
 * A panel of the default controls that stays open while the viewer changes something in it: the sound (#1744) and the
 * look and the timing of the subtitles (#1626).
 */
public enum class PlayerControlsPanel {
    Sound,
    Subtitles,

    /** What the player reads, decodes and drops, for [PlayerControlsOptions.showsStatistics]. */
    Statistics,
}

/** A part of [PlayerControlsPanel.Sound], for [PlayerControlsOptions.soundParts]. */
public enum class PlayerControlsSoundPart {
    /** Quiet parts louder and loud parts quieter, as [KitePlayer.setNightMode] does. */
    NightMode,

    /** The voices of a film in three steps, through [KitePlayer.setDialogueLevel]. */
    ClearSpeech,

    /** The sound against the picture in steps of 50 ms, through [KitePlayer.setAudioDelay]. */
    Delay,

    /** A few named curves and a slider for each band, through [KitePlayer.setEqualizer]. */
    Equalizer,
}

/** A part of [PlayerControlsPanel.Subtitles], for [PlayerControlsOptions.subtitleParts]. */
public enum class PlayerControlsSubtitlePart {
    /** The size of the text, with a line that shows it. */
    Size,

    /** How far up the picture the lines stand. */
    Place,

    /** A dark box behind the text. */
    Background,

    /** The lines against the film in steps of 50 ms, and a button to press when a voice starts. */
    Delay,

    /** A second track beside the first. */
    SecondTrack,
}

/** A curve of the equalizer that a viewer starts from. [gainsDb] has one gain for each of [EqualizerSettings.Bands]. */
public enum class PlayerControlsCurve(public val gainsDb: List<Float>) {
    Flat(List(10) { 0f }),
    MoreBass(listOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f)),
    ClearVoice(listOf(-4f, -3f, -2f, 0f, 1f, 3f, 4f, 3f, 0f, -2f)),
    MoreTreble(listOf(0f, 0f, 0f, 0f, 0f, 1f, 2f, 4f, 5f, 6f)),
}

/** A line of the panel of the statistics, whose name [PlayerControlsStrings.statistic] gives. */
public enum class PlayerControlsStatistic {
    /** The codec, the size, the frame rate and the bitrate of the picture. */
    Video,

    /** The codec, the rate, the channels and the bitrate of the sound. */
    Audio,

    /** Whether the hardware decodes the picture. */
    Decoder,

    /** The size of the view in pixels. */
    View,

    /** The pictures that did not show, of all that were decoded. */
    Dropped,

    /** How far the picture is from the sound. */
    Offset,

    /** How much media is read ahead. */
    Buffer,

    /** How fast the media arrives. */
    Network,
}

/** What a [PlayerControlsRow] is. */
public enum class PlayerControlsRowKind {
    /** On or off, as [PlayerControlsRow.isOn] says. */
    Switch,

    /** One of a few that exclude each other. */
    Choice,

    /** A value from step 0 to [PlayerControlsRow.lastStep]. */
    Slider,

    /** Does something when pressed. */
    Button,

    /** The name of the choices or the sliders under it. */
    Heading,

    /** A line of text in the look the subtitles have now. */
    Example,

    /** A name and a value that only show. */
    Text,

    /** A line over the last minute, from [PlayerControlsRow.points]. */
    Graph,
}

/** One row of a [PlayerControlsPanel], which [PlayerControlsSnapshot.rows] lists. */
public class PlayerControlsRow(
    /** Stays the same while the values change. [PlayerControlsModel.pressRow] and [PlayerControlsModel.setRow] take it. */
    public val key: String,
    public val kind: PlayerControlsRowKind,
    public val label: String,
    /** The value in words, such as `+150 ms`, which a screen reader reads after [label]. Empty for a row without one. */
    public val value: String = "",
    /** Whether a switch or a choice is on. */
    public val isOn: Boolean = false,
    /** Where a slider stands. */
    public val step: Int = 0,
    /** The last step of a slider, and 0 for the other rows. */
    public val lastStep: Int = 0,
    /** The size of the text of an example, over the usual one. */
    public val textScale: Float = 1f,
    /** The box behind the text of an example, in ARGB, or 0 for none. */
    public val backgroundColor: Int = 0,
    /** The points of a graph from the oldest to now, one for each second, each from 0 to 1. */
    public val points: List<Float> = emptyList(),
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is PlayerControlsRow && key == other.key && kind == other.kind && label == other.label &&
            value == other.value && isOn == other.isOn && step == other.step && lastStep == other.lastStep &&
            textScale.compareTo(other.textScale) == 0 && backgroundColor == other.backgroundColor &&
            points == other.points

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + value.hashCode()
        result = 31 * result + isOn.hashCode()
        result = 31 * result + step.hashCode()
        result = 31 * result + lastStep.hashCode()
        result = 31 * result + textScale.hashCode()
        result = 31 * result + backgroundColor.hashCode()
        result = 31 * result + points.hashCode()
        return result
    }

    override fun toString(): String =
        "PlayerControlsRow(key=$key, kind=$kind, label=$label, value=$value, isOn=$isOn, step=$step, " +
            "lastStep=$lastStep, textScale=$textScale, backgroundColor=$backgroundColor, points=$points)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        key: String = this.key,
        kind: PlayerControlsRowKind = this.kind,
        label: String = this.label,
        value: String = this.value,
        isOn: Boolean = this.isOn,
        step: Int = this.step,
        lastStep: Int = this.lastStep,
        textScale: Float = this.textScale,
        backgroundColor: Int = this.backgroundColor,
        points: List<Float> = this.points,
    ): PlayerControlsRow = PlayerControlsRow(key, kind, label, value, isOn, step, lastStep, textScale, backgroundColor, points)
}

/** What a row of a panel changes in the player. */
@KitePlayerInternalApi
@HiddenFromObjC
public sealed interface PanelChange {
    public class NightMode(public val on: Boolean) : PanelChange
    public class DialogueLevel(public val db: Float) : PanelChange
    public class AudioDelay(public val value: Duration) : PanelChange
    public class Equalizer(public val value: EqualizerSettings) : PanelChange
    public class SubtitleScale(public val value: Float) : PanelChange
    public class SubtitlePosition(public val value: Float) : PanelChange
    public class SubtitleStyle(public val value: SubtitleStyleOverride?) : PanelChange
    public class SubtitleDelay(public val value: Duration) : PanelChange

    /** Starts the nearest subtitle line now. The player has to look for it. */
    public data object AlignSubtitle : PanelChange

    /** Shows [track] as the second subtitles, or none. The player answers it late. */
    public class SecondSubtitle(public val track: TrackId?) : PanelChange

    /** Copies the statistics as text. The view that shows them does it, and not the player. */
    public data object CopyText : PanelChange
}

/** Makes [change] in this player, for the ones that it takes at once. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun KitePlayer.make(change: PanelChange) {
    when (change) {
        is PanelChange.NightMode -> setNightMode(change.on)
        is PanelChange.DialogueLevel -> setDialogueLevel(change.db)
        is PanelChange.AudioDelay -> setAudioDelay(change.value)
        is PanelChange.Equalizer -> setEqualizer(change.value)
        is PanelChange.SubtitleScale -> setSubtitleScale(change.value)
        is PanelChange.SubtitlePosition -> setSubtitlePosition(change.value)
        is PanelChange.SubtitleStyle -> setSubtitleStyle(change.value)
        is PanelChange.SubtitleDelay -> setSubtitleDelay(change.value)
        PanelChange.AlignSubtitle, is PanelChange.SecondSubtitle, PanelChange.CopyText -> Unit
    }
}

/** Whether [panel] has a row to show for [player] with the parts that [options] asks for. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun offersPanel(panel: PlayerControlsPanel, player: PlayerSnapshot, options: PlayerControlsOptions): Boolean = when (panel) {
    PlayerControlsPanel.Sound -> soundParts(player, options).isNotEmpty()
    PlayerControlsPanel.Subtitles -> subtitleParts(player, options).isNotEmpty()
    PlayerControlsPanel.Statistics -> options.showsStatistics && player.media != null
}

/** The rows of [panel] for [player], with the parts that [options] asks for. Empty when it has nothing to offer. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun panelRows(
    panel: PlayerControlsPanel,
    player: PlayerSnapshot,
    options: PlayerControlsOptions,
    words: PlayerControlsStrings,
    reading: PanelReading? = null,
): List<PlayerControlsRow> {
    val rows = when (panel) {
        PlayerControlsPanel.Statistics -> return reading?.let { statisticRows(player, it, words) }.orEmpty()
        PlayerControlsPanel.Sound -> soundRows(player, soundParts(player, options), words)
        PlayerControlsPanel.Subtitles -> subtitleRows(player, subtitleParts(player, options), words)
    }
    return if (rows.isEmpty()) rows else rows + PlayerControlsRow(RESET, PlayerControlsRowKind.Button, words.resetSettings)
}

/** The parts of the sound that [player] can change now: a receiver that decodes the sound itself leaves only the delay. */
private fun soundParts(player: PlayerSnapshot, options: PlayerControlsOptions): List<PlayerControlsSoundPart> {
    val track = player.tracks.selected(TrackKind.Audio)?.let(player.tracks::find) ?: return emptyList()
    val output = player.audioOutput
    val decoded = output?.mode != AudioOutputMode.Passthrough
    return PlayerControlsSoundPart.entries.filter { part ->
        part in options.soundParts && when (part) {
            PlayerControlsSoundPart.NightMode, PlayerControlsSoundPart.Equalizer -> decoded
            // Only a sound with a centre channel has its voices apart, and only a device with no centre speaker mixes them in.
            PlayerControlsSoundPart.ClearSpeech -> decoded && (track.channels ?: 0) > 2 && (output == null || output.channels <= 2)
            PlayerControlsSoundPart.Delay -> player.videoSize != null
        }
    }
}

private fun subtitleParts(player: PlayerSnapshot, options: PlayerControlsOptions): List<PlayerControlsSubtitlePart> {
    if (player.tracks.selected(TrackKind.Subtitle) == null) return emptyList()
    return PlayerControlsSubtitlePart.entries.filter { part ->
        part in options.subtitleParts && (part != PlayerControlsSubtitlePart.SecondTrack || player.tracks.all.count { it.kind == TrackKind.Subtitle } > 1)
    }
}

private fun soundRows(player: PlayerSnapshot, parts: List<PlayerControlsSoundPart>, words: PlayerControlsStrings) = buildList {
    if (PlayerControlsSoundPart.NightMode in parts) add(PlayerControlsRow(NIGHT, PlayerControlsRowKind.Switch, words.nightMode, isOn = player.nightMode))
    if (PlayerControlsSoundPart.ClearSpeech in parts) {
        val step = (player.dialogueLevelDb / SPEECH_STEP_DB).roundToInt().coerceIn(0, SPEECH_STEPS)
        add(PlayerControlsRow(SPEECH, PlayerControlsRowKind.Slider, words.clearSpeech, words.speechLevel(step), step = step, lastStep = SPEECH_STEPS))
    }
    if (PlayerControlsSoundPart.Delay in parts) add(delayRow(SOUND_DELAY, words.soundDelay, player.audioDelay, SOUND_DELAY_STEPS, words))
    if (PlayerControlsSoundPart.Equalizer in parts) {
        add(PlayerControlsRow("eq", PlayerControlsRowKind.Heading, words.equalizer))
        for (curve in PlayerControlsCurve.entries) {
            add(PlayerControlsRow("$CURVE${curve.name}", PlayerControlsRowKind.Choice, words.equalizerCurve(curve), isOn = player.equalizer.gainsDb == curve.gainsDb))
        }
        EqualizerSettings.Bands.forEachIndexed { band, hertz ->
            val gain = player.equalizer.gainsDb[band]
            add(
                PlayerControlsRow(
                    "$BAND$band", PlayerControlsRowKind.Slider, words.equalizerBand(hertz), words.decibels(gain),
                    step = gain.roundToInt() + BAND_MOST_DB, lastStep = 2 * BAND_MOST_DB,
                ),
            )
        }
    }
}

private fun subtitleRows(player: PlayerSnapshot, parts: List<PlayerControlsSubtitlePart>, words: PlayerControlsStrings) = buildList {
    val box = player.subtitleStyle?.backgroundColor ?: 0
    if (PlayerControlsSubtitlePart.Size in parts || PlayerControlsSubtitlePart.Background in parts) {
        add(PlayerControlsRow("example", PlayerControlsRowKind.Example, words.subtitleExample, textScale = player.subtitleScale, backgroundColor = box))
    }
    if (PlayerControlsSubtitlePart.Size in parts) {
        val step = ((player.subtitleScale - SIZE_LEAST) / SIZE_STEP).roundToInt().coerceIn(0, SIZE_STEPS)
        add(PlayerControlsRow(SIZE, PlayerControlsRowKind.Slider, words.subtitleSize, words.volumeLevel(player.subtitleScale), step = step, lastStep = SIZE_STEPS))
    }
    if (PlayerControlsSubtitlePart.Place in parts) {
        val up = 1f - player.subtitlePosition
        val step = (up / PLACE_STEP).roundToInt().coerceIn(0, PLACE_STEPS)
        add(PlayerControlsRow(PLACE, PlayerControlsRowKind.Slider, words.subtitlePlace, words.subtitleHeight(up), step = step, lastStep = PLACE_STEPS))
    }
    if (PlayerControlsSubtitlePart.Background in parts) {
        val opacity = (box ushr 24) / 255f
        val step = (opacity * BOX_STEPS).roundToInt()
        add(PlayerControlsRow(BOX, PlayerControlsRowKind.Slider, words.subtitleBackground, words.volumeLevel(opacity), step = step, lastStep = BOX_STEPS))
    }
    if (PlayerControlsSubtitlePart.Delay in parts) {
        add(delayRow(SUBTITLE_DELAY, words.subtitleDelay, player.subtitleDelay, SUBTITLE_DELAY_STEPS, words))
        add(PlayerControlsRow(ALIGN, PlayerControlsRowKind.Button, words.alignSubtitle))
    }
    if (PlayerControlsSubtitlePart.SecondTrack in parts) {
        val second = player.tracks.selectedSecondarySubtitle
        add(PlayerControlsRow("second", PlayerControlsRowKind.Heading, words.secondSubtitles))
        add(PlayerControlsRow(SECOND_OFF, PlayerControlsRowKind.Choice, words.subtitlesOff, isOn = second == null))
        val tracks = player.tracks.all.filter { it.kind == TrackKind.Subtitle }
        val names = distinctNames(tracks, words.trackName, trackDetails(words))
        tracks.forEachIndexed { index, track ->
            if (track.id != player.tracks.selected(TrackKind.Subtitle)) {
                add(PlayerControlsRow("$SECOND${track.id.value}", PlayerControlsRowKind.Choice, names[index], isOn = track.id == second))
            }
        }
    }
}

/** A delay as a slider of 50 ms steps around 0, which grows to hold a delay that the application set further out. */
private fun delayRow(key: String, label: String, delay: Duration, least: Int, words: PlayerControlsStrings): PlayerControlsRow {
    val steps = delay.toDouble(DurationUnit.MILLISECONDS) / DELAY_STEP_MS
    val most = maxOf(least, ceil(abs(steps)).toInt())
    return PlayerControlsRow(key, PlayerControlsRowKind.Slider, label, words.delay(delay), step = steps.roundToInt() + most, lastStep = 2 * most)
}

/** What the panel of the statistics shows beside the snapshot. [next] makes the one of a second later. */
@KitePlayerInternalApi
@HiddenFromObjC
public class PanelReading(
    public val stats: PlaybackStats,
    /** Seconds of media read ahead, from the oldest to now. */
    public val buffer: List<Float>,
    /** Bytes a second, from the oldest to now. */
    public val speed: List<Float>,
    /** The size of the view in pixels, or null for one that has none yet. */
    public val view: VideoSize?,
    /** Whether the view can copy text. */
    public val copies: Boolean,
) {
    public fun next(stats: PlaybackStats, progress: Progress, view: VideoSize?): PanelReading = PanelReading(
        stats, (buffer + seconds(progress.bufferedAhead)).takeLast(MINUTE), (speed + stats.ioBytesPerSecond.toFloat()).takeLast(MINUTE), view, copies,
    )

    public companion object {
        public fun first(stats: PlaybackStats, progress: Progress, view: VideoSize?, copies: Boolean): PanelReading =
            PanelReading(stats, emptyList(), emptyList(), view, copies).next(stats, progress, view)

        private fun seconds(value: Duration): Float = value.toDouble(DurationUnit.SECONDS).toFloat()
        private const val MINUTE = 61
    }
}

/** Codecs, sizes and numbers only: a title or an address would travel with the copied text. */
private fun statisticRows(player: PlayerSnapshot, reading: PanelReading, words: PlayerControlsStrings) = buildList {
    val stats = reading.stats
    fun add(what: PlayerControlsStatistic, value: String?) {
        if (value != null) add(PlayerControlsRow(what.name, PlayerControlsRowKind.Text, words.statistic(what), value))
    }
    fun graph(what: PlayerControlsStatistic, value: String, points: List<Float>, least: Float) {
        val top = maxOf(least, points.max())
        add(PlayerControlsRow(what.name, PlayerControlsRowKind.Graph, words.statistic(what), value, points = points.map { (it / top).coerceIn(0f, 1f) }))
    }
    fun selected(kind: TrackKind) = player.tracks.selected(kind)?.let(player.tracks::find)
    if (reading.copies) add(PlayerControlsRow(COPY, PlayerControlsRowKind.Button, words.copyText))
    val video = selected(TrackKind.Video)
    add(
        PlayerControlsStatistic.Video,
        video?.let { track ->
            val size = player.videoSize ?: track.videoSize
            listOfNotNull(
                track.codec, size?.let { "${it.width} x ${it.height}" }, track.frameRate?.let { "${oneDecimal(it)} fps" }, track.bitrate?.let(::bitText),
            ).joinToString(", ")
        },
    )
    add(
        PlayerControlsStatistic.Audio,
        selected(TrackKind.Audio)?.let { track ->
            listOfNotNull(
                track.codec, track.sampleRate?.let { "${oneDecimal(it / 1000.0)} kHz" }, track.channels?.let(words.channels), track.bitrate?.let(::bitText),
            ).joinToString(", ")
        },
    )
    if (video != null) {
        add(
            PlayerControlsStatistic.Decoder,
            when (val used = stats.hardwareDecode) {
                HwdecStatus.Software -> words.softwareDecoder
                is HwdecStatus.HardwareZeroCopy -> words.hardwareDecoder(used.kind.name)
                is HwdecStatus.HardwareWithDownload -> words.hardwareDecoder(used.kind.name)
            },
        )
        add(PlayerControlsStatistic.View, reading.view?.let { "${it.width} x ${it.height}" })
        val dropped = stats.droppedFramesLate + stats.droppedFramesDecode + stats.refusedFrames + (stats.lostFrames ?: 0)
        add(PlayerControlsStatistic.Dropped, "$dropped / ${stats.decodedVideoFrames}")
        add(PlayerControlsStatistic.Offset, words.delay(stats.avDrift))
    }
    graph(PlayerControlsStatistic.Buffer, "${oneDecimal(reading.buffer.last().toDouble())} s", reading.buffer, least = 10f)
    graph(PlayerControlsStatistic.Network, bitText(reading.speed.last().toLong() * 8), reading.speed, least = 1000f)
}

private fun bitText(bits: Long): String = if (bits >= 1_000_000) "${oneDecimal(bits / 1e6)} Mbit/s" else "${bits / 1000} kbit/s"

private fun oneDecimal(value: Double): String {
    val tenths = (value * 10).roundToLong()
    return if (tenths % 10 == 0L) "${tenths / 10}" else "${tenths / 10}.${abs(tenths % 10)}"
}

/** [rows] as text for a support person, one line each. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun panelText(rows: List<PlayerControlsRow>): String =
    rows.filter { it.kind == PlayerControlsRowKind.Text || it.kind == PlayerControlsRowKind.Graph }.joinToString("\n") { "${it.label}: ${it.value}" }

/** What a press on [row] of [panel] changes, or nothing for a row that takes no press. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun pressChanges(panel: PlayerControlsPanel, row: PlayerControlsRow, player: PlayerSnapshot, options: PlayerControlsOptions): List<PanelChange> = when {
    row.key == RESET -> when (panel) {
        PlayerControlsPanel.Sound -> soundParts(player, options).map { part ->
            when (part) {
                PlayerControlsSoundPart.NightMode -> PanelChange.NightMode(false)
                PlayerControlsSoundPart.ClearSpeech -> PanelChange.DialogueLevel(0f)
                PlayerControlsSoundPart.Delay -> PanelChange.AudioDelay(Duration.ZERO)
                PlayerControlsSoundPart.Equalizer -> PanelChange.Equalizer(roomFor(player.equalizer, EqualizerSettings.Flat.gainsDb))
            }
        }
        PlayerControlsPanel.Subtitles -> subtitleParts(player, options).map { part ->
            when (part) {
                PlayerControlsSubtitlePart.Size -> PanelChange.SubtitleScale(1f)
                PlayerControlsSubtitlePart.Place -> PanelChange.SubtitlePosition(1f)
                PlayerControlsSubtitlePart.Background -> PanelChange.SubtitleStyle(boxed(player.subtitleStyle, 0))
                PlayerControlsSubtitlePart.Delay -> PanelChange.SubtitleDelay(Duration.ZERO)
                PlayerControlsSubtitlePart.SecondTrack -> PanelChange.SecondSubtitle(null)
            }
        }
        PlayerControlsPanel.Statistics -> emptyList()
    }
    row.key == NIGHT -> listOf(PanelChange.NightMode(!row.isOn))
    row.key == COPY -> listOf(PanelChange.CopyText)
    row.key == ALIGN -> listOf(PanelChange.AlignSubtitle)
    row.key == SECOND_OFF -> listOf(PanelChange.SecondSubtitle(null))
    row.key.startsWith(SECOND) ->
        player.tracks.all.filter { it.kind == TrackKind.Subtitle && "$SECOND${it.id.value}" == row.key }.map { PanelChange.SecondSubtitle(it.id) }
    row.key.startsWith(CURVE) ->
        PlayerControlsCurve.entries.filter { "$CURVE${it.name}" == row.key }.map { PanelChange.Equalizer(roomFor(player.equalizer, it.gainsDb)) }
    else -> emptyList()
}

/** What a move of the slider [row] to [step] changes. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun slideChanges(row: PlayerControlsRow, step: Int, player: PlayerSnapshot): List<PanelChange> {
    if (row.kind != PlayerControlsRowKind.Slider) return emptyList()
    val to = step.coerceIn(0, row.lastStep)
    if (to == row.step) return emptyList()
    val change = when (row.key) {
        SPEECH -> PanelChange.DialogueLevel(to * SPEECH_STEP_DB)
        SOUND_DELAY -> PanelChange.AudioDelay(((to - row.lastStep / 2) * DELAY_STEP_MS).milliseconds)
        SUBTITLE_DELAY -> PanelChange.SubtitleDelay(((to - row.lastStep / 2) * DELAY_STEP_MS).milliseconds)
        // Whole steps of a hundredth, so that 1 is the size of the author and not 1.0000001.
        SIZE -> PanelChange.SubtitleScale(((SIZE_LEAST + to * SIZE_STEP) * 100).roundToInt() / 100f)
        PLACE -> PanelChange.SubtitlePosition((100 - (to * PLACE_STEP * 100).roundToInt()) / 100f)
        BOX -> PanelChange.SubtitleStyle(boxed(player.subtitleStyle, to))
        else -> {
            val band = row.key.removePrefix(BAND).toIntOrNull() ?: return emptyList()
            PanelChange.Equalizer(roomFor(player.equalizer, player.equalizer.gainsDb.mapIndexed { index, gain -> if (index == band) (to - BAND_MOST_DB).toFloat() else gain }))
        }
    }
    return listOf(change)
}

/**
 * [now] with the bands at [gainsDb] and the whole sound turned down by the highest of them, so a boost never passes full
 * scale. The filters of a headphone profile stay, and so does the level that the profile takes off (#1672).
 */
private fun roomFor(now: EqualizerSettings, gainsDb: List<Float>): EqualizerSettings {
    fun room(gains: List<Float>) = gains.max().coerceAtLeast(0f)
    val profile = if (now.filters.isEmpty()) 0f else now.preampDb + room(now.gainsDb)
    return EqualizerSettings(gainsDb, (profile - room(gainsDb)).coerceIn(-40f, 12f), now.filters)
}

/** [style] with a box of [step] behind the text, in its own colour or black, and null when nothing is left of it. */
private fun boxed(style: SubtitleStyleOverride?, step: Int): SubtitleStyleOverride? {
    val before = style ?: SubtitleStyleOverride()
    val alpha = (255f * step / BOX_STEPS).roundToInt()
    val color = if (step == 0) null else (alpha shl 24) or ((before.backgroundColor ?: 0) and 0xFFFFFF)
    return before.copy(backgroundColor = color).takeIf { it != SubtitleStyleOverride() }
}

private const val RESET = "reset"
private const val NIGHT = "night"
private const val SPEECH = "speech"
private const val SOUND_DELAY = "sound delay"
private const val CURVE = "curve "
private const val BAND = "band "
private const val SIZE = "size"
private const val PLACE = "place"
private const val BOX = "background"
private const val SUBTITLE_DELAY = "subtitle delay"
private const val ALIGN = "align"
private const val COPY = "copy"
private const val SECOND = "second "
private const val SECOND_OFF = "second off"

private const val SPEECH_STEP_DB = 3f
private const val SPEECH_STEPS = 3
private const val DELAY_STEP_MS = 50

/** Two seconds either way. */
private const val SOUND_DELAY_STEPS = 40

/** Ten seconds either way. */
private const val SUBTITLE_DELAY_STEPS = 200
private const val BAND_MOST_DB = 12
private const val SIZE_LEAST = 0.5f
private const val SIZE_STEP = 0.1f
private const val SIZE_STEPS = 15
private const val PLACE_STEP = 0.05f

/** Half of the picture. */
private const val PLACE_STEPS = 10
private const val BOX_STEPS = 4
