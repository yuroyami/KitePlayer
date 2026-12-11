# HLS interstitials

An HLS stream can ask the player to play another asset in the middle of the main content, usually
an advertisement: an HLS interstitial. This page is the contract for how KitePlayer plays them
(#1010).

Status: the player plays an interstitial that names one asset with `X-ASSET-URI`, with its
`X-RESUME-OFFSET`, the `SKIP` of its `X-RESTRICT` and a `CUE` of `ONCE`. `X-ASSET-LIST`,
`X-PLAYOUT-LIMIT`, the `JUMP` of `X-RESTRICT` and a `CUE` of `PRE` or `POST` are part of the
contract below and are not read yet: an interstitial with a `CUE` of `PRE` or `POST`, or with only
an `X-ASSET-LIST`, is reported as a date range and plays nothing, and a seek crosses any
interstitial as if it had no `JUMP`.

## What an interstitial is

An interstitial is an `EXT-X-DATERANGE` tag of a media playlist whose `CLASS` is
`com.apple.hls.interstitial`. The player reads it as an `HlsDateRange`, like any date range, and
lists it in `KitePlayer.timedEvents`. These attributes of the tag decide how it plays:

| Attribute | Meaning |
| --- | --- |
| `X-ASSET-URI` | The address of the one asset to play, relative to the item's address. |
| `X-ASSET-LIST` | The address of a JSON list of assets, `{"ASSETS": [{"URI": ..., "DURATION": ...}]}`, played in turn. |
| `X-RESUME-OFFSET` | Where the main content resumes, in seconds after the date range's start. |
| `X-PLAYOUT-LIMIT` | The most time, in seconds, that the assets play in all. |
| `X-RESTRICT` | `SKIP`: the assets cannot be skipped or sought out of. `JUMP`: a seek may not jump over the interstitial without playing it. |
| `CUE` | `PRE`: plays before the main content starts. `POST`: plays after it ends. `ONCE`: plays only the first time playback reaches it. |

A tag with neither `X-ASSET-URI` nor `X-ASSET-LIST` plays nothing and stays a plain date range.

## The shape

```kotlin
// PlayerConfig
val interstitials: Boolean = true

// KitePlayer
val interstitial: StateFlow<InterstitialPlayback?>
suspend fun skipInterstitial(): Boolean

class InterstitialPlayback(dateRange, assetUri, assetIndex, assetCount, duration, position, skippable)
enum class InterstitialEnd { Finished, Skipped, Sought, Failed, Stopped }

// PlayerEvent
data class InterstitialStarted(val playback: InterstitialPlayback) : PlayerEvent
data class InterstitialEnded(val playback: InterstitialPlayback, val reason: InterstitialEnd) : PlayerEvent
```

`PlayerConfig.interstitials` false plays the main content straight through, as before, and leaves
each interstitial a plain date range.

`InterstitialPlayback` is a plain class with `copy`, `equals` and `toString`, so it can gain a
property later without a binary break.

## How one plays

When playback reaches an interstitial's position while playing, `TimedEventReached` fires for its
date range as for any other, and then the first asset starts in place of the main content:

1. The main content stops at the date range's position. Nothing past it is heard or shown.
2. `PlayerEvent.InterstitialStarted` fires, and `KitePlayer.interstitial` holds the asset.
3. The asset plays from its start. Its sound follows the main content's last sample before the
   start in the same audio output, through the gapless queue's handoff, as the next queue item's
   sound would, and its first picture follows the main content's last picture before the start.
   The player opens the asset `QueueConfig.preloadNext` before the date range, as it preloads a
   next item. The device does not stop, and the status stays `Playing`.
4. At the asset's end, `PlayerEvent.InterstitialEnded` fires with `Finished`, and the next asset of
   the list plays the same way.
5. After the last asset, `KitePlayer.interstitial` goes back to null and the main content resumes,
   by the rule below. The player opens the main content again at the resume point
   `QueueConfig.preloadNext` before the asset ends, and its sound follows the asset's last sample
   in the same way.

The handoff is the one the gapless queue uses, so it needs what that one needs (see
[the gapless queue](gapless-queue.md)): `QueueConfig.gapless` on and `preloadNext` above zero, a
main content with a known length that can seek and has sound, and an asset that decodes to the
same sample rate and channel count. An interstitial that cannot follow this way, or whose asset is
not ready when the main content reaches the start, ends at once with `Failed`, and the main content
plays on past the start with nothing lost. A turn of the main content that starts less than a
second before an interstitial, which a seek can cause, plays on past it, as a turn of an A-B loop
does past B.

While an asset plays:

- `media`, `queueIndex` and the status stay those of the main content. The asset is not a queue
  item: `Opened` and `Ended` do not fire for it. The tracks are the asset's. A track selection,
  `selectVariant`, `selectProgram`, `selectEdition`, `stepFrame`, `setAbLoop` and `startRecording`
  are refused with an `IllegalStateException` until the main content resumes, because they would
  take the asset for the item. The main content resumes with the tracks it played.
- `position`, `duration` and `seekable` stay those of the main content, the position held at the
  date range.
  `InterstitialPlayback.position` gives how far the asset has played, and moves at
  `PlayerConfig.progressInterval`.
- Pause, resume, the volume and the speed apply to the asset.
- No chapter change, marker or timed event of the main content fires, and the asset's own timed
  events are not reported. The date range itself fires `TimedEventReached` as the asset starts.

## The resume rule

The main content resumes at the date range's position plus a resume offset:

- the `X-RESUME-OFFSET` of the tag, when it has one;
- otherwise the time the assets played, as the HLS specification asks, so that a live stream
  comes back where it would have been. A stream that wants its main content to wait for the
  assets, as a video on demand usually does, writes `X-RESUME-OFFSET=0`.

`X-PLAYOUT-LIMIT` ends the assets when they have played that long in all, with `Finished`.

The main content resumes through the gapless handoff when it is ready in time, as an A-B loop's
next pass starts at A. When it is not, and after a skip, a seek or a failure of the asset, the
player opens the main content afresh at the resume point: the status goes through `Opening`, and
`Opened` fires for the main content again. Nothing of the main content between the date range's
start and the resume point fires a marker or a timed event.

## The seek rule

- **A seek that crosses an interstitial** while the main content plays skips it, as a seek that
  lands past a timed event does not fire it. When the interstitial's `X-RESTRICT` names `JUMP`, the
  player plays it first instead: of the restricted interstitials that the seek crosses, the last
  one plays, and the main content then resumes at the seek's target, not by the resume rule.
- **A seek that lands on or past an interstitial's position** does not start it. Only playback
  that reaches its position starts it.
- **A seek while an asset plays** addresses the main content. It ends the asset with `Sought` and
  plays the main content from the target, the rest of the list skipped. When `X-RESTRICT` names
  `SKIP`, the seek is refused with an `IllegalStateException` instead and the asset plays on.
- **A seek back over an interstitial** plays it again the next time playback reaches it, as a
  timed event fires again on each pass. A `CUE` of `ONCE` plays only on the first pass of the
  item.

`skipInterstitial` ends the asset that plays with `Skipped`, unless `X-RESTRICT` names `SKIP`. The
next asset of the list then plays, or the main content resumes by the resume rule.

## The ends of the main content

- A `CUE` of `PRE` plays before the main content's first picture, whatever the date range's
  position, and the main content then starts where it would have.
- A `CUE` of `POST` plays when the main content reaches its end, and `Ended` fires for the main
  content once the last asset ends.
- `stop`, `open`, `openQueue`, `next` and `previous` end an asset that plays, with `Stopped`.
  `close` ends it with no event.

## Failure

An asset or an asset list that cannot be opened or played ends with `Failed`, and the next asset
of the list plays. After the last, the main content resumes by the resume rule, a failed asset
counting as played for as long as it played. An asset that fails while it plays also fires
`PlayerEvent.Failed` for its own error, before the main content opens again.
