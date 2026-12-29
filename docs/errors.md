# Errors

What can fail while a player opens and plays an item, how your app finds out, and what it can do.

KitePlayer tells three kinds of news apart:

| News | Playback | Where it arrives |
| --- | --- | --- |
| An **error**, `PlaybackError` | Stopped. | A suspending call throws a `PlaybackException` that carries it. The status becomes `Failed`, `player.state.value.error` holds it, and `player.events` sends `PlayerEvent.Failed`. |
| A **warning**, `PlaybackWarning` | Goes on, with less than was asked. | `player.events` sends `PlayerEvent.Warning`. |
| A **refused command** | Goes on as before. | A suspending call throws. A call that returns at once reports `PlaybackWarning.CommandRefused` on `player.events`. |

## Catch a failed open

`open` returns when the item is open, and throws a `PlaybackException` when it cannot be opened:

```kotlin
try {
    player.open(MediaItem("https://example.com/movie.mkv"))
    player.play()
} catch (failure: PlaybackException) {
    problem = failure.message // or choose a text by the type of failure.error
}
```

In Compose, catch it inside the `LaunchedEffect`. An exception that leaves the effect ends the
composition, and with it most apps. Do not catch `Exception` in place of `PlaybackException`: that also
takes the `CancellationException` with which a coroutine ends when the screen goes away.

An item can also fail later, for example when the network drops in the middle of a film. No call is
waiting then, so watch the state as well:

```kotlin
player.state.map { it.error }.distinctUntilChanged().collect { error ->
    if (error != null) problem = error.message
}
```

From Java, `KitePlayerJava.create()` throws `PlaybackException`, which Java must catch, and
`openAsync` returns a future. A stage chained after it, such as `exceptionally`, gets a
`CompletionException` whose cause is the `PlaybackException`. `getError()` on that gives the error.

After a failure the player is not closed. Call `open` again on the same player, with the same item or
with another one.

## The errors

"Try again" says whether the same item can play later with nothing changed in the app.

| `PlaybackError` | What happened | What to show | Try again |
| --- | --- | --- | --- |
| `SourceUnavailable` | The address could not be reached. `reason` says why, and [the next section](#why-a-source-could-not-be-reached) lists the reasons. | Words that fit the reason. | As the reason says. |
| `SourceStalled` | The source stopped sending for longer than `BufferPolicy.stallTimeout`. | The connection is too slow or was lost. Offer a button to try again. | Yes. |
| `SchemeUnsupported` | This build cannot open the scheme of the address, such as `rtsp://` in a browser. `scheme` names it. | This kind of link does not play here. | No. |
| `SourceNotSeekable` | A healthy MP4 or MOV file has its index at the end, and its source cannot seek: a pipe, a stream, or a server without byte ranges. | This file cannot be played from here. | No. Write the file with its index first, or give the player a source that can seek. |
| `NotMedia` | The bytes arrived and are not media. `contentType` is set when a web page came in place of the file, which is often the page where a hotel network asks for a login. | This is not a video or a sound file. | No, unless the server sent the wrong thing. |
| `NoPlayableStream` | The file is media and holds no track that this build can play. `streams` lists what it holds. | This format does not play here. | No. |
| `DrmUnsupported` | A stream is protected in a way that the player does not play, with keys or without. `system` names the protection when the stream says it. A stream that starts clear fails with it only after its clear part. | Protected films do not play here, or hand the item to a platform player. | No. |
| `DrmKeyMissing` | The media is protected, and `MediaItem.drm` holds no key for it. `keyId` names the missing key when it is known. | This film cannot be unlocked here. | Yes, after the app sets the key. |
| `DownloadRefused` | `KiteDownloads` was given an address that it does not take. `reason` says what it holds: a live stream, a list of items, an item of several files or Smooth Streaming. | This cannot be saved for later. | No. For a list, download each of its items. |
| `StoreFailed` | A download could not be kept, as when the disk is full. | There is no room to save this. | Yes, after making room. |
| `NotDownloaded` | The player is offline and a part of the item is not in the download store. | Download the film first, or go online. | Yes, after the download or with the network on. |
| `DecoderFailed` | A decoder opened and then failed. `codec` names it. | The film could not be played further. | Sometimes. Opening again builds a new decoder. |
| `AudioDeviceUnavailable` | The audio device that the player was bound to is gone or cannot be opened. | The chosen speaker is not available. Offer the other devices. | Yes, with another device or with none chosen. |
| `RendererIncompatible` | The new renderer cannot show the frames of the running decoder. The old renderer stays. | Nothing. This is for the developer. | No, not with this renderer. |
| `ConfigurationInvalid` | The player or the item is set up in a way that cannot work. `detail` says how. | Nothing useful for a viewer. Fix the app. | No. |
| `RuntimeCompromised` | A shutdown did not finish in its time, so threads or devices may still be held. | Ask the viewer to restart the app when playback does not come back. | Not in this process. |
| `Internal` | The player met a state that it does not know. | The film could not be played. Please [report it](https://github.com/yuroyami/KitePlayer/issues). | Perhaps. |

The ready-made controls say these words by themselves, in Compose and in the native views, and show a
button to try again where that can help. `PlayerControlsStrings.failed` replaces the words.

`message` and `toString()` cut every address to its file name, so a signed address does not reach a
log. The fields of the error, such as `uri`, hold the whole address.

## Why a source could not be reached

`PlaybackError.SourceUnavailable.reason` is a `SourceFailureReason`, the same on every platform:

| Reason | What happened | What to show | Try again |
| --- | --- | --- | --- |
| `NotFound` | There is no such file. The server answered 404 or 410, or the file on the device or the share is missing. | This film is gone. | No. |
| `NotAllowed` | The server answered 401, 402, 403, 407 or 451, or a share refused the login. | Please sign in again, or for 402, 403 and 451, you are not allowed to play this. | After a new login or a new address. |
| `ServerBusy` | The server answered 408, 429 or 5xx, but not 501 or 505. | The service is busy. | Yes. `retryAfter` holds the wait when the server names one. |
| `NoNetwork` | The device has no network. | You are offline. | Yes, once the network is back. |
| `UnknownHost` | No server has the name in the address. | The service cannot be found. | Rarely. |
| `NoAnswer` | The port is closed, the server is silent, the connection broke, or no secure connection could be made. | The service does not answer. | Yes. |
| `CertificateNotTrusted` | The device does not trust the certificate of the server. A wrong clock on the device does this too. | No secure connection to the service. | No. |
| `NoFileAccess` | The file is there and the app may not read it. | The app may not read this file. | After the app asked for the permission. |
| `PageNotAllowed` | Web only. The server works and does not allow this page to read from it (CORS). Change the server: [the headers for a file, HLS and DASH](web-page-rules.md). | This cannot play on this page. | No. |
| `InsecureAddress` | Web only. The address is `http` and the page is `https`, so the browser sends nothing. Use an `https` address. | This cannot play on this page. | No. |
| `Other` | Anything else, and every failure that the platform hides. | The film cannot be reached. | Perhaps. |

```kotlin
val error = player.state.value.error
if (error is PlaybackError.SourceUnavailable) {
    problem = when (error.reason) {
        SourceFailureReason.NotFound -> "This film is gone."
        SourceFailureReason.NotAllowed -> "Please sign in again."
        SourceFailureReason.NoNetwork -> "You are offline."
        else -> "The film cannot be reached."
    }
}
```

`httpStatus` is the answer of the server, or null when there was none. Java reads the wait as
`getRetryAfterMillis()`.

- A browser hides why a request failed, so a lost connection there is `Other`, or `NoNetwork` when the
  browser says that it is offline. The HTTP answers have their reasons there too.
- On Android the player sees that there is no network only with the permission
  [`ACCESS_NETWORK_STATE`](streaming.md). Without it, a device with no network reports `UnknownHost`.
- A reader of your own takes part when its exceptions implement `SourceFailure`. The player looks for one
  among the causes of a failure too.

[Protected media](protected-media.md) says what plays with keys and what does not.

With `NetworkConfig.recovery` set, the player tries again by itself when the network comes back, and
sends `PlaybackWarning.Reconnecting` for each wait. `PlaybackWarning.AddressFailed` names an address of an item that failed before the next one of `MediaItem.mirrors` played. [Network streams](streaming.md) explains it.

## Warnings

A warning never needs a reaction. It says which part of what you asked for is missing, such as
hardware decoding, a subtitle file or a render quality setting. `fields` gives a warning as names and
values for a log: `warning` is the name of the type, and the other entries are what it carries.

## Refused commands

A command can be impossible at that moment while the item plays on: a seek in a live stream with no
window, or a speed change on a source that cannot be paced. The call that waits for its answer throws.
A call that returns at once, such as `setSpeed` or `attachRenderer`, reports
`PlaybackWarning.CommandRefused` with the name of the call.
