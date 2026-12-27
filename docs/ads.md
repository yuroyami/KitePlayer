# Ads from an ad server

`KiteAds` in `kiteplayer-network` reads the answer of an ad server and gives the ads to a player (#1593). It reads
VAST 2, 3 and 4, which name the ads of one break, and VMAP 1, which names the breaks of a whole film.

```kotlin
val ads = KiteAds.load("https://ads.example/vmap?slot=film", AdOptions(filmLength = 90.minutes))
scope.launch(start = CoroutineStart.UNDISPATCHED) { ads.track(player) }
player.open(ads.addTo(MediaItem(film)))
player.play()
```

The ads are plain [interstitials](interstitials.md) of the item, so the skip button, the click and the seek rules are
the ones of that page. `ads.adOf(playback)` names the ad that plays. For an answer that the app already has, call
`KiteAds.read(xml)`.

## What is read

- **Breaks.** `start`, `end`, a time and a percentage. A percentage needs `AdOptions.filmLength`, and so does
  `repeatAfter`. A break at a number, such as `#2`, is left out. A VAST answer has no place, and plays at `AdOptions.at`,
  before the film by default. A break plays once, so a seek back does not bring it again.
- **Wrappers.** An answer that names another server is followed up to `AdOptions.maxWrappers`, 5 by default. The calls of
  each wrapper are added to those of the ad behind it.
- **Pods.** Ads with a `sequence` play in that order. An ad without one stands in for an ad of the pod that gives nothing,
  unless a wrapper says no with `fallbackOnNoAd`. With no pod, the first ad that works plays. An ad whose file breaks only
  once it plays has no stand-in: the next one plays.
- **The media file.** An HLS or DASH stream first, because it fits itself to the network. Else the tallest file up to
  `maxVideoHeight`, 1080 by default, and `maxBitrate`, or the smallest one when none is within them.
- **Skipping.** Each ad keeps its own `skipoffset`. An ad without one cannot be skipped or sought out of.

All answers are read before the film starts, those of the later breaks too. The addresses in an answer can run out, so
read them shortly before you open the film. `AdOptions.loadTimeout`, 15 seconds by default, ends a slow load, and the
ads that came by then play. One load asks at most 100 times. Only `http` and `https` addresses are taken from an answer.

`AdOptions.headers` go to the first server only, and a redirect to another server does not carry them. The requests do
not use the proxy of the player: give it as `AdOptions.proxy` too, or the ad servers see the viewer's own address.

The player plays one interstitial at each place. An ad at the place of one that the item has already does not play. A
player that is restored from a memento in a new process has the ads of the old load on its item, and `track` does not know them.
Take them off before you add new ones: `ads.addTo(item.copy(interstitials = emptyList()))`.

Overlays, companion pictures and ads that run code, which are VPAID and SIMID, do not play. VAST 1 is not read.

## What is called

`track` calls the addresses that the ads and their wrappers name:

| When | Calls |
| --- | --- |
| The first part of an ad played | `Impression`, `creativeView`, `start` |
| A quarter, half, three quarters and all of it played | `firstQuartile`, `midpoint`, `thirdQuartile`, `complete` |
| It reached the offset of a call | `progress` |
| The viewer skipped, paused or played on | `skip`, `pause`, `resume` |
| The sound went off or came back while the ad played | `mute`, `unmute` |
| It could not play | `Error` with code 405 |
| Around the ads of a VMAP break | `breakStart`, `breakEnd` |

Start it before the item opens, once for each schedule. The calls to one server go out in order, and a server that hangs
does not hold those of the others. A click comes from the app, which also opens the address:

```kotlin
val ad = player.interstitial.value ?: return
scope.launch { ads.reportClick(ad) }
openInBrowser(ad.link)
```

`AdOptions.reporter` makes the calls in place of the player, for an app that sends them its own way or asks the viewer
first. `AdReporter.None` makes none:

```kotlin
AdOptions(reporter = AdReporter { call -> myQueue.add(call.uri) })
```

## When something fails

`load` throws nothing for a server that fails. `AdSchedule.failures` says what went wrong, the `Error` addresses are
called with the same code, and the film plays with the ads that are left.

| Code | Meaning |
| --- | --- |
| 100, 101, 102 | The answer is no XML, is no VAST, or is a version that is not read |
| 201 | The ad does not play in place of the film |
| 300, 301, 302 | A wrapper names no server, its server gave nothing, or too many follow one another |
| 303 | The server has no ad |
| 403 | The ad has no media file that plays |
| 405 | The file could not be played |
