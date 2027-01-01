# Interstitials

The player can play another asset in the middle of the main content, usually an advertisement. An
HLS stream asks for it with an HLS interstitial (#1010), and an application asks for it with
`MediaItem.interstitials`, for any media (#1296). This page is the contract for how KitePlayer
plays both.

Status: the player plays everything below. The limits that remain are listed under
[What the player does not do](#what-the-player-does-not-do).

## An interstitial of the application

```kotlin
MediaItem(
    uri = film,
    interstitials = listOf(
        Interstitial(at = 20.minutes, assets = listOf(MediaItem(ad)), skippable = false, once = true),
    ),
)
```

| Property | Meaning | In an HLS playlist |
| --- | --- | --- |
| `at` | Where the main content stops, in the item's time. Zero or less plays the assets before the main content, wherever that starts. A position at or past the end, or `Duration.INFINITE`, plays them after it. | The date range's position, `CUE` of `PRE` or `POST` |
| `assets` | What plays, in turn. Each `MediaItem` keeps its own headers, reader and options. | `X-ASSET-URI`, `X-ASSET-LIST` |
| `skippable` | False refuses `skipInterstitial` and a seek out of the assets, plays them no faster than normal, and makes a seek over them play them first. | `X-RESTRICT` of `SKIP` and `JUMP` |
| `once` | True plays them only the first time playback reaches them after an open. | `CUE` of `ONCE` |
| `resumeOffset` | Where the main content resumes, counted from `at`. Zero, the default, resumes where it stopped. Null resumes as far on as the assets played. | `X-RESUME-OFFSET` |
| `playoutLimit` | The most time the assets play in all. | `X-PLAYOUT-LIMIT` |
| `skipAfter` | How much of each asset plays before it can be skipped or sought out of. Above zero, the assets play no faster than normal and a seek over them plays them first. | None |
| `assetSkipAfter` | As `skipAfter`, for each asset by its own. `Duration.INFINITE` is for an asset that can never be skipped, and a seek is refused until the last such asset has played. An asset past the end of the list goes by `skipAfter`. | None |
| `links` | The address that a click on the picture of each asset opens. The player opens nothing itself. | None |

An item plays one interstitial before it, one after it and one at each position, so an application
gives a break of three advertisements three assets. The interstitials of an asset do not play.
`InterstitialPlayback.interstitial` names the interstitial that asked for the asset, and
`dateRange` is null then. No timed event exists for it, so `TimedEventReached` does not fire. In all
else, the rest of this page holds for it as for an interstitial of a playlist. The address and the
requests of an asset stay as the application wrote them, without the query parameters below.

`KiteAds` makes such interstitials from the answer of an ad server: see [ads from an ad server](ads.md).

A saved state (`PlayerMemento`) keeps the interstitials of each item, and not which of them played.

## Counting how far an ad played

`PlayerEvent.InterstitialProgressed` fires when 25, 50, 75 and 100 percent of an asset have played, each once
and in this order, before its `InterstitialEnded`:

```kotlin
player.events.collect { event ->
    when (event) {
        is PlayerEvent.InterstitialStarted -> report(event.playback, "start")
        is PlayerEvent.InterstitialProgressed -> report(event.playback, "${event.percent} percent")
        is PlayerEvent.InterstitialEnded -> if (event.reason == InterstitialEnd.Skipped) report(event.playback, "skip")
        else -> Unit
    }
}
```

Only what played counts. A stall and a pause add nothing, a speed changes only when the event comes, and an asset
that is skipped, fails or is cut by its playout limit fires those it reached. An asset whose length is not known
fires all four at its end.

## A skip button and a click

`InterstitialPlayback.skippable` says whether a skip works now, and `skippableFrom` from which `position` of the asset
it does, or null for never. A button can count down with the two. `InterstitialPlayback.link` is the address that a
click on the picture opens, from `Interstitial.links`:

```kotlin
val ad = player.interstitial.collectAsState().value ?: return
val from = ad.skippableFrom
when {
    ad.skippable -> Button(onClick = { scope.launch { player.skipInterstitial() } }) { Text("Skip") }
    from != null -> Text("Skip in ${(from - ad.position).inWholeSeconds + 1}")
}
```

## What an HLS interstitial is

An HLS interstitial is an `EXT-X-DATERANGE` tag of a media playlist whose `CLASS` is
`com.apple.hls.interstitial`. The player reads it as an `HlsDateRange`, like any date range, and
lists it in `KitePlayer.timedEvents`. These attributes of the tag decide how it plays:

| Attribute | Meaning |
| --- | --- |
| `X-ASSET-URI` | The address of the one asset to play, relative to the media playlist that holds the tag. |
| `X-ASSET-LIST` | The address of a JSON list of assets, relative to that playlist too, `{"ASSETS": [{"URI": ..., "DURATION": ...}]}`, played in turn. |
| `X-RESUME-OFFSET` | Where the main content resumes, in seconds after the date range's start. |
| `X-PLAYOUT-LIMIT` | The most time, in seconds, that the assets play in all. |
| `X-RESTRICT` | `SKIP`: the assets cannot be skipped or sought out of. `JUMP`: a seek may not jump over the interstitial without playing it. |
| `CUE` | `PRE`: plays before the main content starts. `POST`: plays after it ends. `ONCE`: plays only the first time playback reaches it. |

A tag with neither `X-ASSET-URI` nor `X-ASSET-LIST` plays nothing and stays a plain date range.

## The shape

```kotlin
// PlayerConfig
val interstitials: Boolean = true
val interstitialWait: Duration = 5.seconds

// KitePlayer
val interstitial: StateFlow<InterstitialPlayback?>
suspend fun skipInterstitial(): Boolean

class InterstitialPlayback(dateRange, assetUri, assetIndex, assetCount, duration, position, skippable, interstitial,
    skippableFrom, link)
enum class InterstitialEnd { Finished, Skipped, Sought, Failed, Stopped }

// PlayerEvent
data class InterstitialStarted(val playback: InterstitialPlayback) : PlayerEvent
data class InterstitialProgressed(val playback: InterstitialPlayback, val percent: Int) : PlayerEvent
data class InterstitialEnded(val playback: InterstitialPlayback, val reason: InterstitialEnd) : PlayerEvent
```

`PlayerConfig.interstitials` false plays the main content straight through, plays no interstitial of
the application either, and leaves each one of a playlist a plain date range.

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
   the list plays the same way, its sound following the asset's last sample.
5. After the last asset, `KitePlayer.interstitial` goes back to null and the main content resumes,
   by the rule below. The player opens the main content again at the resume point
   `QueueConfig.preloadNext` before the asset ends, and its sound follows the asset's last sample
   in the same way.

The player reads an `X-ASSET-LIST` through the same readers as an external subtitle file, and
resolves each asset's `URI` against the list's address. An asset that a playlist or a list names gets
`MediaItem.headers` only when it is on the item's own server (the same scheme, host and port). An ad
server that needs a header of its own gets it from your `MediaIoResolver`.

An asset or a list plays from an `http` or `https` address, or from the same kind of address as the
item itself. So a stream on a server cannot name a file of the device. The player reads the first 100
assets of a list.

The player reads the list ahead (#1471): a pre-roll's as soon as the item is open, and any other's ten
seconds before playback reaches it. A list that was read is used for a minute, because the addresses
in it can expire. The server has five seconds to answer. Playback that reaches the interstitial before the answer waits there, with the status
`Buffering`, and every command applies during that wait. After five seconds the interstitial ends
with `Failed` and the main content plays on.

Two query parameters tell the servers of the assets about the playback, as the HLS specification
asks (#1481). `_HLS_primary_id` goes on the request for a list and on the address of each asset. It
is the same for each request of one open of the item and new for the next open.
`_HLS_start_offset=0` goes on the request for a list, because the player always plays an
interstitial from its start. A resolver of the application sees these parameters in the address it
is given, so it must not compare the whole address. An address that already names one of them keeps
its own value.

The handoff is the one the gapless queue uses, so it needs what that one needs (see
[the gapless queue](gapless-queue.md)): `QueueConfig.gapless` on and `preloadNext` above zero, a
main content with a known length that can seek and has sound, and an asset that decodes to the
same sample rate and channel count, which the gapless queue calls one ring.

When the handoff cannot carry an interstitial, a new open plays it instead: the main content's
session closes where playback reached the date range's start, the asset opens in its place, and the
status goes through `Opening` to `Playing`. The main content's last moments before the start can
then play on for as long as the open takes, up to a few tenths of a second, and the audio device
opens again. That happens for:

- a turn of the main content that starts less than a second before the start, which a seek can
  cause, too near for the asset to open in time;
- an asset whose sound does not fit the ring, or that was still opening when the main content ran
  out of sound before the start;
- a main content with no sound, an unknown length, or no seeking, which no pass follows;
- a pre-roll, a post-roll, and a seek over an interstitial whose `X-RESTRICT` names `JUMP`;
- an asset of a list after one that could not hand off to it.

An asset that cannot be opened at all ends with `Failed`, and what follows it plays.

While an asset plays:

- `media`, `queueIndex` and the status stay those of the main content. The asset is not a queue
  item: `Opened` and `Ended` do not fire for it. The tracks are the asset's. A track selection,
  `selectVariant`, `selectAngle`, `selectProgram`, `selectEdition`, `stepFrame`, `setAbLoop` and `startRecording`
  are refused with an `IllegalStateException` until the main content resumes, because they would
  take the asset for the item. The main content resumes with the tracks it played.
- `position`, `duration` and `seekable` stay those of the main content, the position held at the
  date range. A live stream with a window stays seekable (#1481).
  `InterstitialPlayback.position` gives how far the asset has played, and moves at
  `PlayerConfig.progressInterval`.
- Pause, resume, the volume and the speed apply to the asset. An asset whose `X-RESTRICT` names
  `SKIP` plays no faster than normal: a higher speed waits for the main content (#1481).
- No chapter change, marker or timed event of the main content fires, and the asset's own timed
  events are not reported. The date range itself fires `TimedEventReached` as the asset starts.

## The resume rule

The main content resumes at the date range's position plus a resume offset:

- the `X-RESUME-OFFSET` of the tag, when it has one;
- otherwise the time the assets played, as the HLS specification asks, so that a live stream
  comes back where it would have been. A stream that wants its main content to wait for the
  assets, as a video on demand usually does, writes `X-RESUME-OFFSET=0`.

`X-PLAYOUT-LIMIT` ends the assets when they have played that long in all, with `Finished`: the
asset's sound stops at the limit and what follows takes over there, as at an A-B loop's B. The time
the assets played, for the resume rule, is then the limit.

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
- **`seekToLiveEdge` while an asset plays** ends the asset by the same rule, and the main content
  plays on from the live edge.
- **A seek back over an interstitial** plays it again the next time playback reaches it, as a
  timed event fires again on each pass. A `CUE` of `ONCE` plays only on the first pass of the
  item.

`skipInterstitial` ends the asset that plays with `Skipped`, unless `X-RESTRICT` names `SKIP`. The
next asset of the list then plays, or the main content resumes by the resume rule.

## The ends of the main content

- A `CUE` of `PRE` plays when playback first starts, before the main content's first sample,
  whatever the date range's position, and the main content then starts where it would have. The
  open shows the main content's first picture while paused, as any open does, before play starts
  the pre-roll. A pre-roll plays once for each open of the item.
- A `CUE` of `POST` plays when the main content reaches its end, and `Ended` fires for the main
  content once the last asset ends. The main content opens again just before its end for that,
  so `Opened` fires for it again first. The next queue item waits for the post-roll and opens
  after it, and a seek back lets the post-roll play again at the next end. An item that repeats,
  under `LoopMode.One`, `LoopMode.All` with one item, or an A-B loop, plays no post-roll.
- `stop`, `open`, `openQueue`, `next` and `previous` end an asset that plays, with `Stopped`.
  `close` ends it with no event.

## An empty list

An asset list with no asset, `{"ASSETS": []}`, says that there is nothing to play for this viewer.
That is no failure: no event fires for the interstitial, and its `X-RESUME-OFFSET`, when it has one,
still moves the main content on to the date range's position plus that offset (#1481).

## Failure

An asset that comes too slowly fails too (#1877). `PlayerConfig.interstitialWait`, five seconds, is how long an
asset may take to its first picture or sound, counted from its place in the main content, and how long
all waits in the middle of it may take together. `Duration.INFINITE` turns both limits off. The status is
`Buffering` during such a wait. The reader's own reconnects and `BufferPolicy.stallTimeout` stay as they are
for the main content.

An asset or an asset list that cannot be opened or played ends with `Failed`, and the next asset
of the list plays. After the last, the main content resumes by the resume rule, a failed asset
counting as played for as long as it played. When the network keeps the main content
from opening again, the player waits for it as after a failed read, with `PlayerSnapshot.reconnecting`, for
`NetworkRecovery.maxWait`, or without a recovery for `BufferPolicy.stallTimeout` and ten seconds more. An asset that fails while it plays also fires
`PlayerEvent.Failed` for its own error, before the main content opens again.

## What the player does not do

- An interstitial that a new open plays, as listed above, is not seamless: its sound can start a
  few tenths of a second after the date range's start, and the device opens again around it.
- An asset's own timed events and chapters are not reported, and its subtitles show only while it
  plays.
- A main content that cannot seek resumes by a new open from wherever its source starts, the edge
  of a live stream, because an open cannot move it to the resume point.
