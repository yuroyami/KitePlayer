# Rhythm evidence and motion

The live tracker estimates periodicity and a pulse phase. It does not estimate meter, downbeats
or phrase boundaries. Those remain unknown until a separately qualified estimator supplies them.
Counting four or sixteen pulses must not create musical boundary evidence.

`RhythmEstimate` publishes the media reference time and availability time of the estimate,
primary and competing half/double-time pulse rates, separate tempo and phase support, and whether
the phase is currently usable. Support values are algorithm scores, not calibrated probabilities.
The phase belongs to its stated media reference, independent of the shorter spectral window.

The live baseline keeps six seconds of causal activation history, searches 40 through 240 BPM,
and re-estimates every 500 ms after enough evidence exists. Normalised autocorrelation identifies
periodicity. Alignment coverage distinguishes a pulse period from multiples that explain only
some attacks; a weak log-tempo preference near 120 BPM only breaks close ties. The alternate
octave remains visible when the unweighted evidence supports it. These are project choices,
not a reproduction or accuracy claim for [Ellis (2007)](https://www.ee.columbia.edu/~dpwe/pubs/Ellis07-beattrack.pdf).

### Rhythm method 2 (#1031)

The first method counted twice the tempo on straight grooves and rarely accepted a swung or odd
meter on held-out music. Method 2 changes four things, each set on the development grooves of
`BeatTrackingTest` and never on the held-out corpus:

- **The activation is an accent, not a surprise.** The tracker reads the mean log growth of the
  whole spectrum plus that of the low, body and high regions, each region counted once. The old
  activation was the whole spectrum's growth divided by its own past, which one hat after a short
  quiet already fills, so a hat read as strong as a kick under a hat.
- **The beat is chosen among metrical levels.** The autocorrelation finds the strongest pulse,
  often the hats' eighth notes. When the groove also plays between pulses, its fastest regular
  pulse is taken. Folded over two or three of those pulses, a beat stands out because the kick
  and the snare land on one of them: a pulse faster than 140 BPM groups in twos when the other
  half carries under 0.6 to 0.9 of the accent (the limit rising from 150 to 200 BPM), and a
  pulse from 170 BPM groups in threes under 0.6. A pulse slower than 75 BPM whose halfway point
  carries as much accent as its start is two beats. Equal clicks never group, so clean fast and
  slow pulse evidence still reads as itself.
- **The level held keeps a margin.** A rate already held weighs 1.3 times in the periodicity
  choice, and a grouping limit moves 0.1 in its favour, so a reading near a limit does not flip
  between two levels and drop the lock at each flip.
- **Phase support counts the beat's subdivisions.** Activation on two, three or four even parts
  of the beat, with the beat the strongest of them, supports the phase as the beat alone does,
  after what chance would put there is taken away. A swung ride, sixteenth hats or the eighths of
  6/8 no longer read as weak phase evidence.

On the development grooves, 30 seconds each, scored live at 70 ms, method 2 reaches beat F1 0.75
to 0.95: straight rock, funk with sixteenth hats, swing, a shuffle, 6/8 and 5/8. Method 1 counted
the rock and funk at twice the tempo, the 6/8 on its eighths, and accepted the swing only after
17 seconds. A 6/8 groove whose eighths run slower than 170 BPM still reads on its eighths.

A usable phase needs support at least 0.6 for one second. Support below 0.4 for one second exits
the lock; intermediate scores retain the current state. Missing attacks expire evidence after
two estimated pulse periods, with a one-second minimum. A major rate disagreement immediately
drops the lock before acquiring the new estimate. Reset clears all evidence and phase state.
Warmup, silence, unsupported history and expired evidence produce no predicted beat countdown.

Continuous visual cycles may keep moving at a level-driven pace while the phase is unavailable.
Acquisition and loss must slew continuous motion; an oscillator wrap is not a downbeat, a phrase,
or permission to change scenes. Timestamped detected attacks remain available independently of
the rhythm estimate.

The `MusicClock` frame overload follows only `rhythm.usable`, blends between the accepted rate
and free motion over two seconds, and gently corrects the nearest pulse within its local cycle.
The cycle origin is artistic. The old scalar overload is deprecated and remains available for
author-supplied cycles; built-in drawing calls use the frame overload.

Scene changes consume independently supported `SectionBoundary`, `Drop` or `Breakdown` events.
An `EnergyRise` event and the legacy scalar flags do not establish these classifications.
The common consumer gate requires support at least 0.6, a matching generation and analysis
revision, and a new event identity. It consumes duplicates without acting again. If several
boundaries arrive in one display interval it makes one scene decision, preferring a drop, then
a breakdown, then a generic boundary. This coalesces scene decisions, not event delivery.

The director's `minimumHoldSeconds` is a cooldown, not a timer that schedules a new scene.
With no accepted boundary it holds the scene and reports an unknown next-change time. Manual
selection remains immediate. A seek or track change does not cut a change already under way; it
finishes over its planned duration, and boundaries delivered meanwhile are consumed rather than
queued. The event vocabulary and consumer gate do not themselves recognise sections. The live
detector that publishes them, with its development evidence and its limits, is described in the
[structure and key contract](audioviz-structure-api.md).

The `VizDirector` constructor no longer takes `leastPhrases`, `mostPhrases` or
`secondsWithoutTempo`. Those parameters scheduled changes by counted phrases or elapsed time,
which this contract forbids. `minimumHoldSeconds` replaces them as a cooldown. This is a declared
authoring API migration: source and binary callers of the old constructor must update.

### When the music offers no boundary at all

The rule above leaves the director with nothing to do on music the detector finds no section in,
and that is common. Measured over the five sample songs, one offered no supported boundary in four
minutes and the rest offered between two and six. A viewer watching that first song sees one
drawing for the whole track and reasonably concludes the director is broken.

`VizDirector.maximumHoldSeconds` is how an application buys out of the rule, for itself, in the
open. It is zero by default, so the contract above is what every caller gets until it asks for
something else. Set it and a drawing held that long with no boundary changes on the next beat; with
no usable tempo there is no beat to wait for, so the wait alone is enough. A boundary is still
preferred whenever one arrives, and the cooldown still applies. The sample app sets 30 seconds.

This is elapsed time authorising a change, which the contract forbids by default and still forbids
unless the application says otherwise. It is written down here rather than hidden in a default so
that a picture nobody asked to shuffle never shuffles.

`Gestures.section` and `sections` describe accepted structural edges. Its `cyclePhase`,
`slowCyclePhase`, `cycles`, `slowCycles` and `cycleSeconds` describe artistic animation cycles.
The old bar/phrase edges, counts and phases are deprecated and report unknown rather than
manufacturing meter. Built-in drawings change recipe on `Gestures.turn`. A turn is an accepted
section boundary, or the eighth visual cycle since the last turn while sound plays. A drawing's big
moment fires on `Gestures.surge`. A surge is an accepted drop, or a strong energy rise after six
quiet seconds, at most once a minute. Only section, drop and breakdown are structural. Their ongoing
animation uses the visual cycles. Camera cuts and drop gestures use the same boundary gate as the
director.

Built-in shader programs read `uCyclePhase` and `uSlowCyclePhase` for artistic motion. The
legacy `uBarPhase` and `uPhrasePhase` uniforms remain zero because no corresponding musical
structure is known. `uBeatUsable` explicitly distinguishes an accepted pulse phase from the
diagnostic tempo. The feedback warp runner publishes the same input block as every other shader
program, including these beat and cycle uniforms and the shared waveform gain.

Qualification must separate injected activation tests, generated audio integration, held-out
music recognition, and physical sound/display timing. None substitutes for another. The
declared range and lock thresholds must be included in held-out results, including acquisition,
expiry, reacquisition, octave ambiguity and failure to infer meter.

## Development evidence on 2026-09-19

The full normal JVM suite passed 256 tests and the iOS simulator suite passed 222 tests after
the rhythm and structural-consumer changes. These are software test results. Structural tests
inject accepted events independently of generated audio; they do not establish section detection.

On the 100 Hz injected activation fixtures, estimated pulse rates after 18 seconds were:

| Input pulse rate | Estimated rate |
| ---: | ---: |
| 44 BPM | 44.007 BPM |
| 52 BPM | 52.009 BPM |
| 80 BPM | 80.046 BPM |
| 128 BPM | 127.958 BPM |
| 176 BPM | 176.047 BPM |
| 224 BPM | 223.810 BPM |

The generated 128 BPM audio click fixture acquired a usable phase at 2.979 seconds, ended at
127.828 BPM, and had a median absolute phase error of 15.387 ms in its measured steady interval.
The generated 130 BPM drum loop settled at 130.157 BPM. The pad and pink-noise fixtures did not
publish a usable beat confidence. These are development cases, not a held-out beat F1 result,
an octave-ambiguity benchmark, or physical sound/display alignment.

Mutation checks failed when confidence timers or evidence expiry were weakened, slow/fast rates
were folded into the old range, unknown meter was converted into a phase, conflicting evidence
was blended, or motion ignored the usable-state flag. Structural-consumer checks separately
failed for weakened confidence/identity/reset gates, incorrect boundary priority, timer-driven
scene changes, unsupported preset/camera changes, and frozen shader cycles. Each mutation was
restored before the successful full runs.
