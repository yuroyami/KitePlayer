# Protected media

What the player can do with media that is encrypted, and how an app gives it the keys.

| Media | Without keys | With keys in `MediaItem.drm` |
| --- | --- | --- |
| An MP4 file under Common Encryption | Opens, and plays noise or fails in a decoder. | Plays. |
| An HLS, DASH or Smooth Streaming stream that names a protection system | `PlaybackError.DrmUnsupported` | `PlaybackError.DrmUnsupported` |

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
  app sets them again after a restore.
- The player in a Web Worker gets them in the message that opens the item. They stay in the browser.

## What does not work yet

- A key that changes inside a track (key rotation) does not work: each track plays with the first
  key that it names.
- Keys do not unlock HLS, DASH or Smooth Streaming. Such a stream is refused before anything plays.
- The player asks no license server for a key.
