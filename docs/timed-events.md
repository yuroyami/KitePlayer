# Timed events: ad breaks and other moments a stream announces

Streams announce ad breaks, programme boundaries and other moments in their playlists, their
manifests and inside the media. KitePlayer reads these announcements and reports them as timed
events (#702), so an application can count an ad view, hide its seek bar during a break or swap
a slate in.

The player reports each announcement as the stream wrote it. It does not decide what one means:
a cue-out tag, a splice or a date range of some class means what the stream's author agreed with
the application.

## The shape

```kotlin
public sealed interface TimedEvent {
    val position: Duration      // on the item's timeline, as position() counts it
    val duration: Duration?     // null when the stream states no length
    val positionMillis: Long    // for Java
}

class HlsDateRange(position, id, className, startDateMillis, duration, plannedDuration, endOnNext, attributes)
class DashEvent(position, duration, schemeIdUri, value, id, messageData, inband)
class Scte35Splice(position, duration, commandType, section)
class PeriodStart(position, id, start, duration)
class TimedMetadata(position, duration, id3) // texts: Map<String, String>

// KitePlayer
val timedEvents: StateFlow<List<TimedEvent>>

// PlayerEvent
data class TimedEventReached(val event: TimedEvent) : PlayerEvent

// PlayerPacket, for a media source of your own
val newTimedEvents: List<TimedEvent>? get() = null
```

The five kinds are plain classes with `copy`, `equals` and `toString`, so each can gain a property
later without a binary break. New kinds may join `TimedEvent`, so a `when` over it needs an `else`
branch.

- **`HlsDateRange`** is an `EXT-X-DATERANGE` tag of an HLS media playlist: its `ID`, its `CLASS`,
  its `START-DATE` in milliseconds since 1970, its length from `DURATION` or `END-DATE`, its
  `PLANNED-DURATION`, its `END-ON-NEXT`, and every attribute as the tag wrote it, the `X-`
  attributes and the hexadecimal `SCTE35-CMD`, `SCTE35-OUT` and `SCTE35-IN` included.
- **`DashEvent`** is an `Event` of an `EventStream` in a DASH manifest, or an `emsg` box in a
  segment (`inband` is true then): its scheme, its value, its id, its length and its message as
  bytes.
- **`Scte35Splice`** is a SCTE-35 section of an MPEG transport stream: its `splice_command_type`
  and the whole section as bytes. Its position is the splice time the section states, or where the
  section arrived for an immediate splice, and its length is the `break_duration` of a
  `splice_insert` that states one.
- **`PeriodStart`** is the start of a Period of a DASH presentation that plays its Periods as one
  item: the Period's id, where it starts in the presentation and how long it lasts.
- **`TimedMetadata`** is an ID3 tag inside the media, with which a radio station names the song and
  a sports or advertisement service marks a moment (#1416). `texts` has the text frames, such as
  `TIT2` and `TXXX:` with its description, and `id3` is the whole tag for any other frame.

## When they fire

`timedEvents` lists every event of the open item that the player knows of, by position. It is
empty when nothing is open. The events of a playlist or a manifest arrive when the player reads
it; an event inside the media arrives when the player reads that part of the stream, usually
seconds before playback reaches it. A live stream keeps its newest `KitePlayer.MAX_TIMED_EVENTS`.

`PlayerEvent.TimedEventReached` follows the rules of `MarkerReached`:

- It fires when the published position moves from before the event's `position` to at or past it
  while playing, within a frame of that moment.
- It fires once per pass. A seek back behind an event, or a loop, fires it again on the next pass.
- A seek that lands past an event does not fire it.

The player keeps one event for each identity, the one it read last, so a live playlist that lists
a date range on every reload announces it once per pass. The identity is the `ID` of a date range;
the scheme, value and id of a DASH event; the position of a Period start; and the position and
bytes of a splice or an ID3 tag.

A live playlist may state the end of a break later, in a second `EXT-X-DATERANGE` tag with the
same `ID` that carries only what is new, such as `DURATION` or `SCTE35-IN`. All tags with one `ID`
are one date range (#1201). When more of it is read, the player replaces its event with one that has
every attribute read so far, so `duration` can change from null to a length. The event does not
announce itself again for that. `timedEvents` holds the newest one.

## Where each kind comes from

| Kind | Read from |
| --- | --- |
| `HlsDateRange` | Every media playlist FFmpeg reads, placed by the `EXT-X-PROGRAM-DATE-TIME` of the segment it falls in, or past the last dated segment by as much as the dates say. A playlist with no date places none. |
| `DashEvent` from the manifest | Each `Event` of each Period's `EventStream`, placed from its Period's start less the stream's `presentationTimeOffset`, its message from `messageData` or the element's text, decoded when its `contentEncoding` is `base64`. |
| `PeriodStart` | The start of each Period of a presentation of more than one Period, as the player joins them into one item. The first Period's start is announced too, at position zero. A presentation of one Period has none. |
| `DashEvent` from `emsg` | Each `emsg` box at the top level of a media segment, of a scheme that some `InbandEventStream` of the manifest declares, with `inband` true. A version 0 box is placed from the segment's start; a version 1 box from the segment's first `tfdt`, read in the timescale of the track that the initialization states. A box of another scheme is left out. |
| `Scte35Splice` | Each section of a SCTE-35 stream of an MPEG transport stream, one of type 0x86 in a programme that carries the `CUEI` registration, which the player reads without showing it as a track. A `splice_null`, the heartbeat an encoder sends between splices, is left out. The length is the `break_duration` of a `splice_insert` that states one. |
| `TimedMetadata` | Each ID3 stream of an MPEG transport stream, one of type 0x15 whose descriptor names the `ID3 ` format, of the programme that plays. In a fragmented MP4 segment of an HLS stream, each `emsg` box of the scheme `https://aomedia.org/emsg/ID3`, or of Apple's older `https://developer.apple.com/streaming/emsg-id3`, placed from the first `tfdt` of its segment. A DASH stream's box is a `DashEvent`, as the row above says. An encrypted segment and the tag at the start of a packed audio segment, one that is a bare AAC or MP3 file, are not read. |

## What the player does not do

- It does not interpret a break's start and end. `EXT-X-CUE-OUT` and `EXT-X-CUE-IN` are vendor
  tags with no single meaning.
- An HLS interstitial, a date range of the class `com.apple.hls.interstitial`, is reported as an
  `HlsDateRange` like any other. Playing its asset is described in
  [HLS interstitials](interstitials.md).
