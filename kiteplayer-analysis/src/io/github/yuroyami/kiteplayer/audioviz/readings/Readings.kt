/*
 * Makes the values that the analysis publishes, from the numbers in them.
 *
 * The constructors of those classes stay internal, so that a reading can gain a value without breaking
 * an application (#1325). The visualiser and its tests are in another module and draw readings that no
 * sound gave, so they make them here. Each function has the name and the values of its class.
 */
@file:JvmName("Readings")
@file:OptIn(ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.audioviz.readings

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.audioviz.AnalysisAvailability
import io.github.yuroyami.kiteplayer.audioviz.AnalysisWindow
import io.github.yuroyami.kiteplayer.audioviz.AudioDetection
import io.github.yuroyami.kiteplayer.audioviz.AudioDetections
import io.github.yuroyami.kiteplayer.audioviz.AudioEvent
import io.github.yuroyami.kiteplayer.audioviz.AudioEventDelivery
import io.github.yuroyami.kiteplayer.audioviz.AudioEventKind
import io.github.yuroyami.kiteplayer.audioviz.AudioEventSource
import io.github.yuroyami.kiteplayer.audioviz.DeliveredAudioEvent
import io.github.yuroyami.kiteplayer.audioviz.EnergyDriver
import io.github.yuroyami.kiteplayer.audioviz.EnergyDrivers
import io.github.yuroyami.kiteplayer.audioviz.KeyEstimate
import io.github.yuroyami.kiteplayer.audioviz.PowerSpectrum
import io.github.yuroyami.kiteplayer.audioviz.ProgrammeLoudness
import io.github.yuroyami.kiteplayer.audioviz.RhythmEstimate
import io.github.yuroyami.kiteplayer.audioviz.SpectralPower
import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.UpcomingAudioEvent
import io.github.yuroyami.kiteplayer.audioviz.WaveformMetadata
import io.github.yuroyami.kiteplayer.spi.ChannelLayout
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmName
import kotlin.native.HiddenFromObjC

/** A [SpectrumFrame] with these values. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun SpectrumFrame(
    ptsMicros: Long,
    bands: FloatArray,
    peaks: FloatArray,
    scope: FloatArray,
    level: Float,
    bass: Float,
    mid: Float,
    treble: Float,
    beat: Float,
    pulse: Float,
    kick: Float = 0f,
    snare: Float = 0f,
    hat: Float = 0f,
    onsetStrength: Float = 0f,
    novelty: Float = 0f,
    kickPulse: Float = kick,
    snarePulse: Float = snare,
    hatPulse: Float = hat,
    density: Float = 0f,
    mood: Float = 0f,
    loudLong: Float = 0f,
    trend: Float = 1f,
    drop: Boolean = false,
    dropPulse: Float = 0f,
    breakdown: Boolean = false,
    bpm: Float = 0f,
    beatConfidence: Float = 0f,
    beatPhase: Float = 0f,
    beatInSeconds: Float = -1f,
    chroma: FloatArray = FloatArray(12),
    keyHue: Float = 0f,
    keyConfidence: Float = 0f,
    centroid: Float = 0f,
    flatness: Float = 0f,
    width: Float = 0f,
    scopeLeft: FloatArray = scope,
    scopeRight: FloatArray = scope,
    generation: Generation = Generation.Initial,
    hasTimestamp: Boolean = true,
    analysisRevision: Long = 0L,
    availability: AnalysisAvailability = if (hasTimestamp) AnalysisAvailability.Ready else AnalysisAvailability.Unavailable,
    power: PowerSpectrum? = null,
    programme: ProgrammeLoudness? = null,
    drivers: EnergyDrivers? = null,
    held: Boolean = false,
    scopeMetadata: WaveformMetadata? = null,
    stereoScopeMetadata: WaveformMetadata? = null,
    detections: AudioDetections? = null,
    events: AudioEventDelivery? = null,
    rhythm: RhythmEstimate? = null,
    structure: AudioDetections? = null,
    key: KeyEstimate? = null,
    unfilled: Int = 0,
): SpectrumFrame = SpectrumFrame(
    ptsMicros, bands, peaks, scope, level, bass, mid, treble, beat, pulse, kick, snare, hat,
    onsetStrength, novelty, kickPulse, snarePulse, hatPulse, density, mood, loudLong, trend, drop,
    dropPulse, breakdown, bpm, beatConfidence, beatPhase, beatInSeconds, chroma, keyHue,
    keyConfidence, centroid, flatness, width, scopeLeft, scopeRight, generation, hasTimestamp,
    analysisRevision, availability, power, programme, drivers, held, scopeMetadata,
    stereoScopeMetadata, detections, events, rhythm, structure, key, unfilled,
)

/** A [AnalysisWindow] with these values. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun AnalysisWindow(
    startMicros: Long?,
    endMicros: Long?,
    referenceMicros: Long?,
    sampleRate: Int,
    sampleCount: Int,
): AnalysisWindow = AnalysisWindow(
    startMicros, endMicros, referenceMicros, sampleRate, sampleCount,
)

/** A [PowerSpectrum] with these values. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun PowerSpectrum(
    window: AnalysisWindow,
    generation: Generation,
    analysisRevision: Long,
    channelCount: Int,
    channelLayout: ChannelLayout,
    channelLayoutMask: Long?,
    totalMeanSquare: Float,
    bins: FloatArray,
    bands: FloatArray,
    edges: DoubleArray,
): PowerSpectrum = PowerSpectrum(
    window, generation, analysisRevision, channelCount, channelLayout, channelLayoutMask,
    totalMeanSquare, bins, bands, edges,
)

/** A [EnergyDriver] with these values. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun EnergyDriver(
    fast: Float,
    slow: Float,
    peak: Float,
): EnergyDriver = EnergyDriver(
    fast, slow, peak,
)

/** A [EnergyDrivers] with these values. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun EnergyDrivers(
    overall: EnergyDriver,
    bass: EnergyDriver,
    mid: EnergyDriver,
    treble: EnergyDriver,
    bands: Array<EnergyDriver>,
    referencePower: Double,
    powerGain: Double,
    gainLimited: Boolean,
    handingOver: Boolean,
    saturatedDrivers: Int,
): EnergyDrivers = EnergyDrivers(
    overall, bass, mid, treble, bands, referencePower, powerGain, gainLimited, handingOver,
    saturatedDrivers,
)

/** A [RhythmEstimate] with these values. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun RhythmEstimate(
    ptsMicros: Long,
    availableMicros: Long,
    validUntilMicros: Long,
    revision: Long,
    bpm: Float,
    tempoSupport: Float,
    beatSupport: Float,
    usable: Boolean,
    beatPhase: Float,
    alternativeBpm: Float,
    alternativeSupport: Float,
): RhythmEstimate = RhythmEstimate(
    ptsMicros, availableMicros, validUntilMicros, revision, bpm, tempoSupport, beatSupport, usable,
    beatPhase, alternativeBpm, alternativeSupport,
)

/** A [AudioDetection] with these values. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun AudioDetection(
    kind: AudioEventKind,
    ptsMicros: Long,
    availableMicros: Long,
    strength: Float,
    confidence: Float,
    surprise: Float,
): AudioDetection = AudioDetection(
    kind, ptsMicros, availableMicros, strength, confidence, surprise,
)

/** A [AudioDetections] with these values. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun AudioDetections(
    availableThroughMicros: Long,
    completeThroughMicros: Long,
    detections: Array<AudioDetection>,
    source: AudioEventSource = AudioEventSource.LiveTransient,
): AudioDetections = AudioDetections(
    availableThroughMicros, completeThroughMicros, detections, source,
)

/** A [AudioEvent] with these values. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun AudioEvent(
    generation: Generation,
    analysisRevision: Long,
    sequence: Long,
    detection: AudioDetection,
    source: AudioEventSource = AudioEventSource.LiveTransient,
): AudioEvent = AudioEvent(
    generation, analysisRevision, sequence, detection, source,
)

/** A [DeliveredAudioEvent] with these values. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun DeliveredAudioEvent(
    event: AudioEvent,
    lateByMicros: Long,
): DeliveredAudioEvent = DeliveredAudioEvent(
    event, lateByMicros,
)

/** A [UpcomingAudioEvent] with these values. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun UpcomingAudioEvent(
    event: AudioEvent,
    secondsUntil: Float,
): UpcomingAudioEvent = UpcomingAudioEvent(
    event, secondsUntil,
)

/** A [AudioEventDelivery] with these values. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun AudioEventDelivery(
    generation: Generation,
    analysisRevision: Long,
    completeThroughMicros: Long?,
    events: Array<DeliveredAudioEvent>,
    lateDiscards: Long = 0L,
    catchUpDiscards: Long = 0L,
    reset: Boolean = false,
    structureCompleteThroughMicros: Long? = null,
    duplicateDiscards: Long = 0L,
): AudioEventDelivery = AudioEventDelivery(
    generation, analysisRevision, completeThroughMicros, events, lateDiscards, catchUpDiscards,
    reset, structureCompleteThroughMicros, duplicateDiscards,
)

/** The edges in hertz of the [bandCount] bands that an analysis of [size] samples makes, one more than the bands. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun bandEdgesHz(size: Int, sampleRate: Int, bandCount: Int): DoubleArray =
    SpectralPower(size, sampleRate, bandCount).edgesHz.copyOf()
