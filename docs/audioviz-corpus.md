# The held-out music corpus

The visualiser's onset and beat detectors are scored on music they were not tuned on (#681). This
page says what that music is, where it lives, how it is scored, and what the first scoring found.
The targets come from the [standard](audioviz-standard.md): beat F1 of 0.80 offline and 0.70 live
at 70 ms. They are a project judgement, not a cited result.

**Nobody tunes on these clips.** A threshold, a window or a weight changed until this corpus
scores better turns held-out music into development music, and its numbers then say nothing. A
change of method after this first scoring needs a new method version and a fresh corpus, as
[the onset method](audioviz-onset-method.md) says.

## What it holds

Nineteen clips of at most 30 seconds, from three public datasets, each under Creative Commons
Attribution 4.0 (#681). `scripts/audioviz-corpus.py build` reads
each licence from its primary source and stops if it is not CC BY 4.0, and it did not stop on
2026-12-11. GTZAN was refused: it holds excerpts of commercial recordings with no licence for this
use.

| Source | Clips | Truth | Role |
|---|---|---|---|
| [Slakh2100](https://doi.org/10.5281/zenodo.4599666), through BabySlakh, its official 20-song subset at 16 kHz ([Zenodo 4603870](https://doi.org/10.5281/zenodo.4603870)) | 6 | exact: the mixes were rendered from the MIDI | gates |
| [Groove MIDI Dataset](https://magenta.tensorflow.org/datasets/groove) v1.0.0 | 8 | exact onsets from the performance's MIDI; beats from the click the drummer played to | gates |
| [GuitarSet](https://doi.org/10.5281/zenodo.3371780), microphone recordings | 5 | annotated: beats from the session's click, notes from a hexaphonic pickup corrected by hand | reports only |

- **The pick.** A fixed seed (681) picks six BabySlakh songs, two Groove performances for each of
  four categories (from the dataset's own test split where it has two), and one GuitarSet
  accompaniment per style. Each clip is the first 30 seconds or less, mixed to mono, 16 bit PCM.
  BabySlakh rather than the full Slakh2100, because the full set is 104 GB and its subset is
  under the same licence.
- **Onsets.** All the notes of a clip, the stems or strings together, where an onset within 50 ms
  of the one before counts as that one: a strummed chord or one hit of a mix is one event. That
  rule was fixed before any scoring.
- **Beats.** pretty_midi's beats of the MIDI tempo map for Slakh and Groove, which count a dotted
  quarter in 6/8 and an eighth note in 5/8; the `beat_position` annotation for GuitarSet.
- **Each clip's notes file** (`name.notes.txt`) gives its source file, licence, credit, category,
  how its truth was made and the matching rule.
- **A caveat on Slakh.** Its MIDI comes from the Lakh MIDI Dataset, which matched user-made MIDI
  files to commercial songs. Slakh's own licence is CC BY 4.0. It
  covers the renderings, and the compositions themselves are someone else's (#681).

The standard's categories that no clip covers, reported as missing rather than filled with a
guess: tempo changes, half and double time ambiguity, rubato, ambient passages, silence, bass with
kick, vibrato and tremolo. None of the six BabySlakh songs picked changes tempo in its first 30
seconds.

## Where it lives

The annotations and notes are committed in `kiteplayer-audioviz/corpus/`, with the SHA-256 of the
audio archive in `corpus.sha256`. The audio is not in the repository: it is the archive
`audioviz-corpus-v1.tar.gz`, about 27 MB, a release asset of the release `audioviz-corpus-v1`.

```
scripts/audioviz-corpus.py fetch                 # download, check the SHA-256, unpack beside the annotations
./scripts/audioviz-tests.sh corpus               # score
scripts/audioviz-corpus.py build --sources DIR   # rebuild everything from the three datasets
```

The build is reproducible on one machine: two builds on 2026-12-11, with Ubuntu's ffmpeg 6.1.1,
wrote byte-identical archives. Another ffmpeg may write other bytes; a rebuilt archive whose
SHA-256 differs is a new corpus version, with its own release and pin. It needs
ffmpeg and the `pretty_midi` and `pyyaml` packages, downloads BabySlakh whole (883 MB), and reads
only the clips it needs out of the Groove and GuitarSet archives by HTTP range requests.

## How it is scored

`CorpusScoreTest` feeds each clip to the analyser live, one block at a time as the player does,
and matches what it reports against the truth one to one within 70 ms. A beat is counted where
the tracker's beat phase wraps while its tempo is usable, so the seconds before the tempo is
usable count as missed beats: warm-up is part of the score. A clip whose tempo never becomes
usable is a warm-up failure. Downbeats are not scored, because nothing infers a downbeat.

The gate: each source with exact truth, Slakh and Groove, must average no less beat F1 than its
last reading, which `audioviz-survey-baseline.txt` holds (#1255). The live target of 0.70 is
printed and fails nothing. GuitarSet reports only. The scores go to
`kiteplayer-audioviz/build/reports/audioviz-corpus/corpus-score.txt`. The weekly workflow
(`audioviz-survey.yml`, its corpus job) fetches and scores; the per-commit gate leaves the test
out, because the corpus is a download.

## First scoring, 2026-12-11

On the detectors of commit f65dbd94, on a Linux container. The gate is **not met**: Groove averages a
beat F1 of 0.34 and Slakh 0.24, against 0.70. Onsets do much better than beats.

### By source

| Source | Clips | Onset F1 | Beat F1 | Warm-up failures |
|---|---|---|---|---|
| groove (gates) | 8 | 0.89 | 0.34 | 2 |
| guitarset (reports only) | 5 | 0.74 | 0.1 | 4 |
| slakh (gates) | 6 | 0.74 | 0.24 | 2 |

### By category

| Category | Clips | Onset F1 | Beat F1 | Warm-up failures |
|---|---|---|---|---|
| drum stems, 3/4 and changing meter | 2 | 0.87 | 0.01 | 1 |
| drum stems, steady tempo | 2 | 0.95 | 0.76 | 0 |
| drum stems, swing | 2 | 0.83 | 0.01 | 1 |
| drum stems, syncopation | 2 | 0.92 | 0.56 | 0 |
| mixtures, steady tempo | 6 | 0.74 | 0.24 | 2 |
| real recording, steady tempo | 1 | 0.72 | 0.0 | 1 |
| real recording, steady tempo (singer-songwriter) | 1 | 0.83 | 0.0 | 1 |
| real recording, swing | 1 | 0.76 | 0.0 | 1 |
| real recording, syncopation (bossa nova) | 1 | 0.72 | 0.5 | 0 |
| real recording, syncopation (funk) | 1 | 0.64 | 0.0 | 1 |

### Each clip

| Clip | Source | Category | Onset P / R / F1 | Onset median, ms | Beat P / R / F1 | Beat median, ms | Tempo usable after |
|---|---|---|---|---|---|---|---|
| groove-drummer1-4-jazz-funk-116-beat-4-4 | groove | drum stems, swing | 0.99 / 0.7 / 0.82 | 9.89 | 0.5 / 0.01 / 0.03 | -15.62 | 4.97 s |
| groove-drummer3-11-rock-120-beat-4-4 | groove | drum stems, steady tempo | 0.98 / 0.89 / 0.93 | 9.59 | 0.5 / 0.83 / 0.62 | 36.77 | 3.97 s |
| groove-drummer5-8-latin-venezuelan-merengue-162-beat-5-8 | groove | drum stems, 3/4 and changing meter | 0.95 / 0.76 / 0.84 | 8.6 | 0.6 / 0.01 / 0.03 | 37.17 | 2.97 s |
| groove-drummer6-5-rock-60-beat-6-8 | groove | drum stems, 3/4 and changing meter | 1.0 / 0.8 / 0.89 | 6.2 | 0.0 / 0.0 / 0.0 | none | never (warm-up failure) |
| groove-drummer7-112-jazz-fusion-96-beat-4-4 | groove | drum stems, swing | 1.0 / 0.72 / 0.84 | 6.99 | 0.0 / 0.0 / 0.0 | none | never (warm-up failure) |
| groove-drummer7-6-hiphop-groove6-87-beat-4-4 | groove | drum stems, syncopation | 0.98 / 0.79 / 0.87 | 8.6 | 0.45 / 0.61 / 0.51 | -39.11 | 2.97 s |
| groove-drummer8-7-pop-groove7-138-beat-4-4 | groove | drum stems, steady tempo | 1.0 / 0.92 / 0.96 | 5.89 | 1.0 / 0.82 / 0.9 | 6.77 | 4.47 s |
| groove-drummer8-8-funk-96-beat-4-4 | groove | drum stems, syncopation | 1.0 / 0.94 / 0.97 | 10.39 | 0.49 / 0.83 / 0.62 | 16.78 | 4.47 s |
| guitarset-01-funk2-119-g-comp | guitarset | real recording, syncopation (funk) | 0.52 / 0.84 / 0.64 | -1.19 | 0.0 / 0.0 / 0.0 | none | never (warm-up failure) |
| guitarset-02-bn1-147-gb-comp | guitarset | real recording, syncopation (bossa nova) | 0.71 / 0.73 / 0.72 | -1.39 | 1.0 / 0.33 / 0.5 | 52.68 | 7.97 s |
| guitarset-03-jazz1-200-b-comp | guitarset | real recording, swing | 0.67 / 0.89 / 0.76 | 0.19 | 0.0 / 0.0 / 0.0 | none | never (warm-up failure) |
| guitarset-03-rock3-117-bb-comp | guitarset | real recording, steady tempo | 0.7 / 0.75 / 0.72 | 0.3 | 0.0 / 0.0 / 0.0 | none | never (warm-up failure) |
| guitarset-05-ss2-107-ab-comp | guitarset | real recording, steady tempo (singer-songwriter) | 0.9 / 0.76 / 0.83 | 7.3 | 0.0 / 0.0 / 0.0 | none | never (warm-up failure) |
| slakh-track00007 | slakh | mixtures, steady tempo | 1.0 / 0.87 / 0.93 | 12.3 | 0.52 / 0.4 / 0.45 | 25.19 | 8.48 s |
| slakh-track00010 | slakh | mixtures, steady tempo | 0.97 / 0.84 / 0.9 | 9.09 | 0.5 / 0.43 / 0.46 | 31.49 | 3.48 s |
| slakh-track00014 | slakh | mixtures, steady tempo | 0.91 / 0.27 / 0.41 | 17.49 | 1.0 / 0.19 / 0.32 | 24.0 | 6.48 s |
| slakh-track00015 | slakh | mixtures, steady tempo | 1.0 / 0.43 / 0.6 | 14.99 | 0.0 / 0.0 / 0.0 | none | never (warm-up failure) |
| slakh-track00016 | slakh | mixtures, steady tempo | 0.93 / 0.54 / 0.69 | 15.49 | 0.0 / 0.0 / 0.0 | none | never (warm-up failure) |
| slakh-track00020 | slakh | mixtures, steady tempo | 0.98 / 0.86 / 0.92 | 18.29 | 0.22 / 0.25 / 0.23 | 24.0 | 7.98 s |

### Beats against half and double the truth's tempo

For reading only: a tracker locked to another level of the meter reads as that, not as noise.

| Clip | Beat F1 at half the truth's tempo | at double |
|---|---|---|
| groove-drummer1-4-jazz-funk-116-beat-4-4 | 0.06 | 0.03 |
| groove-drummer3-11-rock-120-beat-4-4 | 0.38 | 0.9 |
| groove-drummer5-8-latin-venezuelan-merengue-162-beat-5-8 | 0.02 | 0.03 |
| groove-drummer6-5-rock-60-beat-6-8 | 0.0 | 0.0 |
| groove-drummer7-112-jazz-fusion-96-beat-4-4 | 0.0 | 0.0 |
| groove-drummer7-6-hiphop-groove6-87-beat-4-4 | 0.31 | 0.7 |
| groove-drummer8-7-pop-groove7-138-beat-4-4 | 0.61 | 0.58 |
| groove-drummer8-8-funk-96-beat-4-4 | 0.38 | 0.9 |
| guitarset-01-funk2-119-g-comp | 0.0 | 0.0 |
| guitarset-02-bn1-147-gb-comp | 0.4 | 0.28 |
| guitarset-03-jazz1-200-b-comp | 0.0 | 0.0 |
| guitarset-03-rock3-117-bb-comp | 0.0 | 0.0 |
| guitarset-05-ss2-107-ab-comp | 0.0 | 0.0 |
| slakh-track00007 | 0.28 | 0.55 |
| slakh-track00010 | 0.31 | 0.6 |
| slakh-track00014 | 0.27 | 0.17 |
| slakh-track00015 | 0.0 | 0.0 |
| slakh-track00016 | 0.0 | 0.0 |
| slakh-track00020 | 0.0 | 0.36 |

What this says, and no more:

- Onsets are found reliably on drums (F1 0.89 over Groove) and less so on mixtures and guitar
  (0.74). Found onsets come 6 to 18 ms after the truth on the MIDI sources, inside the window.
- The beat tracker often counts twice the tempo on straight drum grooves: against double the
  truth's tempo, two rock and funk grooves score 0.90.
- Swing, 5/8 and 6/8 drums, and most real guitar recordings, give almost no matching beats, and
  eight of the nineteen clips never reach a usable tempo in 30 seconds.
- The time to a usable tempo, where it comes, is 3 to 8.5 seconds.

## Second scoring: rhythm method 2, 2026-12-11

The beat tracker changed (#1031): the [rhythm document](audioviz-rhythm-api.md) describes rhythm
method 2, which was set on synthetic development grooves only. The corpus was then scored once, on
commit 5d84709a, on a Linux container, and nothing was changed after reading the result. The gate
is still **not met**: Groove averages a beat F1 of 0.44 and Slakh 0.34, against 0.70.

**This corpus is now spent for the tracker.** Two methods have been scored on it, and a third
tuned with these numbers in view would no longer be scored on unseen music. The next change of
the beat tracker needs a fresh corpus, `audioviz-corpus-v2`, with clips picked by a new seed,
before its score means anything.

### By source

| Source | Clips | Onset F1 | Beat F1 | Beat F1, first scoring | Warm-up failures |
|---|---|---|---|---|---|
| groove (gates) | 8 | 0.89 | 0.44 | 0.34 | 1 |
| guitarset (reports only) | 5 | 0.74 | 0.35 | 0.1 | 1 |
| slakh (gates) | 6 | 0.74 | 0.34 | 0.24 | 2 |

### By category

| Category | Clips | Onset F1 | Beat F1 | Warm-up failures |
|---|---|---|---|---|
| drum stems, 3/4 and changing meter | 2 | 0.87 | 0.15 | 1 |
| drum stems, steady tempo | 2 | 0.95 | 0.78 | 0 |
| drum stems, swing | 2 | 0.83 | 0.34 | 0 |
| drum stems, syncopation | 2 | 0.92 | 0.5 | 0 |
| mixtures, steady tempo | 6 | 0.74 | 0.34 | 2 |
| real recording, steady tempo | 1 | 0.72 | 0.0 | 0 |
| real recording, steady tempo (singer-songwriter) | 1 | 0.83 | 0.61 | 0 |
| real recording, swing | 1 | 0.76 | 0.0 | 1 |
| real recording, syncopation (bossa nova) | 1 | 0.72 | 0.74 | 0 |
| real recording, syncopation (funk) | 1 | 0.64 | 0.42 | 0 |

### Each clip

| Clip | Source | Onset P / R / F1 | Beat P / R / F1 | Beat F1, first scoring | Beat median, ms | Tempo usable after |
|---|---|---|---|---|---|---|
| groove-drummer1-4-jazz-funk-116-beat-4-4 | groove | 0.99 / 0.7 / 0.82 | 1.0 / 0.25 / 0.4 | 0.03 | 4.94 | 7.97 s |
| groove-drummer3-11-rock-120-beat-4-4 | groove | 0.98 / 0.89 / 0.93 | 0.78 / 0.52 / 0.62 | 0.62 | 40.05 | 7.97 s |
| groove-drummer5-8-latin-venezuelan-merengue-162-beat-5-8 | groove | 0.95 / 0.76 / 0.84 | 0.76 / 0.19 / 0.31 | 0.03 | -1.93 | 2.97 s |
| groove-drummer6-5-rock-60-beat-6-8 | groove | 1.0 / 0.8 / 0.89 | 0.0 / 0.0 / 0.0 | 0.0 | none | never (warm-up failure) |
| groove-drummer7-112-jazz-fusion-96-beat-4-4 | groove | 1.0 / 0.72 / 0.84 | 1.0 / 0.16 / 0.28 | 0.0 | 25.72 | 2.97 s |
| groove-drummer7-6-hiphop-groove6-87-beat-4-4 | groove | 0.98 / 0.79 / 0.87 | 0.48 / 0.29 / 0.36 | 0.51 | -15.62 | 17.47 s |
| groove-drummer8-7-pop-groove7-138-beat-4-4 | groove | 1.0 / 0.92 / 0.96 | 1.0 / 0.89 / 0.94 | 0.9 | 2.58 | 2.97 s |
| groove-drummer8-8-funk-96-beat-4-4 | groove | 1.0 / 0.94 / 0.97 | 0.5 / 0.89 / 0.64 | 0.62 | 11.35 | 2.97 s |
| guitarset-01-funk2-119-g-comp | guitarset | 0.52 / 0.84 / 0.64 | 0.75 / 0.3 / 0.42 | 0.0 | 6.11 | 3.47 s |
| guitarset-02-bn1-147-gb-comp | guitarset | 0.71 / 0.73 / 0.72 | 0.88 / 0.64 / 0.74 | 0.5 | 39.25 | 2.97 s |
| guitarset-03-jazz1-200-b-comp | guitarset | 0.67 / 0.89 / 0.76 | 0.0 / 0.0 / 0.0 | 0.0 | none | never (warm-up failure) |
| guitarset-03-rock3-117-bb-comp | guitarset | 0.7 / 0.75 / 0.72 | 0.0 / 0.0 / 0.0 | 0.0 | none | 19.97 s |
| guitarset-05-ss2-107-ab-comp | guitarset | 0.9 / 0.76 / 0.83 | 1.0 / 0.44 / 0.61 | 0.0 | 44.26 | 2.97 s |
| slakh-track00007 | slakh | 1.0 / 0.87 / 0.93 | 1.0 / 0.8 / 0.88 | 0.45 | 28.69 | 5.48 s |
| slakh-track00010 | slakh | 0.97 / 0.84 / 0.9 | 1.0 / 0.82 / 0.9 | 0.46 | 16.18 | 2.98 s |
| slakh-track00014 | slakh | 0.91 / 0.27 / 0.41 | 1.0 / 0.04 / 0.09 | 0.32 | 19.86 | 7.98 s |
| slakh-track00015 | slakh | 1.0 / 0.43 / 0.6 | 0.0 / 0.0 / 0.0 | 0.0 | none | never (warm-up failure) |
| slakh-track00016 | slakh | 0.93 / 0.54 / 0.69 | 0.0 / 0.0 / 0.0 | 0.0 | none | never (warm-up failure) |
| slakh-track00020 | slakh | 0.98 / 0.86 / 0.92 | 0.3 / 0.13 / 0.18 | 0.23 | -40.67 | 11.48 s |

### Beats against half and double the truth's tempo

| Clip | Beat F1 at half the truth's tempo | at double |
|---|---|---|
| groove-drummer1-4-jazz-funk-116-beat-4-4 | 0.35 | 0.22 |
| groove-drummer3-11-rock-120-beat-4-4 | 0.42 | 0.39 |
| groove-drummer5-8-latin-venezuelan-merengue-162-beat-5-8 | 0.37 | 0.22 |
| groove-drummer6-5-rock-60-beat-6-8 | 0.0 | 0.0 |
| groove-drummer7-112-jazz-fusion-96-beat-4-4 | 0.25 | 0.15 |
| groove-drummer7-6-hiphop-groove6-87-beat-4-4 | 0.28 | 0.45 |
| groove-drummer8-7-pop-groove7-138-beat-4-4 | 0.62 | 0.61 |
| groove-drummer8-8-funk-96-beat-4-4 | 0.38 | 0.93 |
| guitarset-01-funk2-119-g-comp | 0.29 | 0.33 |
| guitarset-02-bn1-147-gb-comp | 0.5 | 0.49 |
| guitarset-03-jazz1-200-b-comp | 0.0 | 0.0 |
| guitarset-03-rock3-117-bb-comp | 0.0 | 0.0 |
| guitarset-05-ss2-107-ab-comp | 0.47 | 0.36 |
| slakh-track00007 | 0.61 | 0.57 |
| slakh-track00010 | 0.61 | 0.58 |
| slakh-track00014 | 0.05 | 0.04 |
| slakh-track00015 | 0.0 | 0.0 |
| slakh-track00016 | 0.0 | 0.0 |
| slakh-track00020 | 0.0 | 0.23 |

What this says, and no more:

- Beat F1 rose on every source: Groove from 0.34 to 0.44, Slakh from 0.24 to 0.34, and GuitarSet
  from 0.10 to 0.35. It is still far under 0.70.
- Two Slakh mixes now score 0.88 and 0.90, from 0.45 and 0.46. The jazz-funk, jazz-fusion and
  5/8 drums, near zero before, score 0.28 to 0.40, with precision 0.76 to 1.0 and low recall: the
  beats found are mostly right, but few are found.
- The double tempo is not gone. The funk groove still scores 0.93 against double the truth's
  tempo, and the rock groove's beats now sit 40 ms late, at the edge of the window, with the
  same F1 as before.
- Warm-up failures fell from eight clips to four: the 6/8 drums, the jazz guitar and two Slakh
  mixes still never reach a usable tempo. The rock guitar reaches one only after 20 seconds and
  scores 0. The hip-hop groove got worse, from 0.51 to 0.36, with a usable tempo only after 17
  seconds, and so did two Slakh mixes, from 0.32 to 0.09 and from 0.23 to 0.18.
- The development grooves, synthetic and evenly mixed, reach 0.75 to 0.95. The gap to these
  numbers says the grooves do not yet stand for recorded drums and mixes, so the next round of
  work needs development music closer to real recordings, not more rules for synthetic ones.
