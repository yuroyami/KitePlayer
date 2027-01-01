# Protected media

What the player can do with media that is encrypted, and how an app gives it the keys.

| Media | Without keys | With keys in `MediaItem.drm` |
| --- | --- | --- |
| An MP4 file under Common Encryption | Opens, and plays noise or fails in a decoder. | Plays. |
| An HLS stream with fragmented MP4 segments under Common Encryption | `PlaybackError.DrmUnsupported` | Plays. |
| An HLS stream with MPEG-TS or WebM segments that names a protection system | `PlaybackError.DrmUnsupported` | `PlaybackError.DrmUnsupported` |
| A DASH stream with fragmented MP4 segments under Common Encryption | `PlaybackError.DrmUnsupported` | Plays. |
| A DASH stream with WebM segments, or a Smooth Streaming stream, that names a protection system | `PlaybackError.DrmUnsupported` | `PlaybackError.DrmUnsupported` |

A stream whose first part is clear plays that part before it fails, as
[A stream that starts clear](#a-stream-that-starts-clear) says.

The player asks no license server. Widevine, FairPlay and PlayReady give their keys to the system's
own decoder and never to an app, so media that only they can unlock does not play here.

An HLS stream whose segments are encrypted whole with AES-128 is not in this table. Its playlist
names where the key is, and the player reads it and plays the stream with nothing set.

## Play an MP4 file with its keys

Common Encryption (ISO/IEC 23001-7) is the usual way to encrypt an MP4 file. The file stays an MP4,
and only the samples of its tracks are encrypted. For each track it holds the id of the key, not the
key. An app that has the keys sets them on the item, by key id:

```kotlin
player.open(
    MediaItem(
        uri = "https://example.com/film.mp4",
        drm = DrmConfig(keys = mapOf("9eb4050d-e44b-4802-932e-27d75083e266" to filmKey)),
    ),
)
```

- A key id and a key are 16 bytes each, written as 32 hexadecimal digits. An id may have the dashes
  of a UUID. `DrmConfig` refuses anything else with `IllegalArgumentException`.
- The four schemes work: `cenc`, `cens`, `cbc1` and `cbcs`. So do plain and fragmented files.
- Each track can have a key of its own, so give every key that the file needs. A key that no track
  needs does no harm, and a file that is not protected plays as it does without keys.
- The keys work for a path, for an address and for `MediaItem.io`.
- They belong to the item's own file. A file in `MediaItem.externalAudio` gets none of them.

From Java, and in the builder, the call is `drm`:

```java
new MediaItemBuilder(uri).drm(new DrmConfig(Map.of(keyId, key))).build();
```

## Play an HLS or a DASH stream with its keys

The item takes the keys in the same way:

```kotlin
player.open(
    MediaItem(
        uri = "https://example.com/film/master.m3u8",
        drm = DrmConfig(keys = mapOf(sdKeyId to sdKey, hdKeyId to hdKey, soundKeyId to soundKey)),
    ),
)
```

- The segments must be fragmented MP4. An HLS playlist names their `EXT-X-MAP`. The four schemes work.
- Each quality and each sound can have a key of its own. The quality then still changes in place, with
  no new open.
- A quality whose key is not among the keys is not offered, so `state.variants` leaves it out. The
  same goes for a sound. When nothing is left that can play, the item fails with `DrmKeyMissing`.
- A playlist may name several protection systems for the same segments, such as Widevine, PlayReady
  and FairPlay. The player needs none of them, because the app gives the keys.
- Clear parts between protected ones play, such as an ad inside a film, and so do protected parts
  inside a clear stream.
- In DASH, each Period can have keys of its own.
- A live stream plays too. The app gives every key that the stream will need at the open.
- For DASH the player must open the address itself. An item that `Dash.mediaItemFor` built plays only
  what is clear, because that call reads the manifest before the item has keys.

The player finds the key ids in `KEYID` of the `EXT-X-KEY` lines in HLS and in `cenc:default_KID` in
DASH, or else in the initialization of each quality. To know which qualities an HLS stream can
offer, it reads the playlist of every quality at the open when the stream names a protection system.

## A stream that starts clear

Some services leave the first minute of a protected film clear, so that it starts at once. The
player plays that part, with keys or without, for HLS and for DASH:

- `PlayerSnapshot.protectedFrom` says from the open on where the protected part starts, so an app can
  offer its subscription in time. `duration` is the length of the clear part.
- The picture and the sound of the clear part play to their end. The item then fails, with
  `DrmUnsupported` when it has no keys and with `DrmKeyMissing` when they do not fit.
- A seek inside the clear part works as in any stream.
- A main playlist with clear and protected qualities offers the clear ones. When no quality is clear
  to its end, it offers those that start clear.

```kotlin
player.state.map { it.protectedFrom }.distinctUntilChanged().collect { from ->
    if (from != null) showSubscriptionOffer(before = from)
}
```

The clear part must have a list of its own: HLS segments before the first protected `EXT-X-KEY`, or a
DASH Period before the protected one. A live stream ends where its protected part starts, and
`protectedFrom` stays null there, because the player meets that part only when it is listed.

## When a key is missing

When `MediaItem.drm` has keys and the file needs another one, the item fails with
`PlaybackError.DrmKeyMissing`. Its `keyId` names the key, as 32 lower-case digits, when the player
knows it. The error can come from `open`, or a moment later with the first packets, so watch
`player.state` as well. [Errors](errors.md) shows both.

An item with no keys at all cannot fail this way, because the player is not told that such a file is
protected. A key that is wrong for a right id is not noticed either: the file then plays noise, or a
decoder fails.

## Where the keys go

The keys are secrets, and the player treats them so:

- No log line, trace, error, warning or support bundle holds a key. `MediaItem.toString()` says only
  that `drm` is set.
- `PlayerMemento.asProperties()` writes the keys, as it writes the request headers, because the item
  cannot play again without them. `asProperties(includeSecrets = false)` leaves both out, and the
  open options with them, and the app sets them again after a restore.
- The player in a Web Worker gets them in the message that opens the item. They stay in the browser.

## What does not work yet

- A key that changes inside a track (key rotation) does not work: each track plays with the first
  key that it names.
- Keys do not unlock Smooth Streaming, nor MPEG-TS or WebM segments. Such a stream is refused before
  anything plays.
- A stream that names its protection only in the initialization of a quality offers that quality, and
  a change to it does not happen when its key is missing.
- A DASH Period whose first segments alone are clear is refused, because the manifest does not say
  where the clear part ends.
- A stream with content steering or with `EXT-X-DEFINE`, and without keys, is refused when its main
  playlist names a protection system, even with a clear quality in it.
- A protected stream cannot be downloaded, with keys or without.
- The player asks no license server for a key.
