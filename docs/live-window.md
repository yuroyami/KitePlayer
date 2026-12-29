# Seeking back in a live stream

A live HLS playlist or a live DASH manifest lists a window of its recent segments, often from 30
seconds to several hours of them. The player lets a viewer go back to any moment of that window
and return to the live edge afterwards, as a sports app rewinds a match to show a goal again
(#677).

## What the player reports

`Progress.liveWindow` is the window, or null for media that has none. It is a `LiveWindow` with
two positions:

- `start`: the oldest moment the stream still lists.
- `edge`: the live edge, the end of the newest segment the stream lists.

Both are positions on the item's timeline, the same timeline as `Progress.position`. That timeline
counts from the window's start at the item's first open. A live stream therefore no longer opens
at position zero: with a 60 second window, the open starts about three segments from the edge, so
the position at the start is about 54 seconds. Each reload of the playlist or manifest moves both
ends forward, and the position stays inside the window. `startMillis` and `edgeMillis` give the
same values in milliseconds for Java.

While a window exists, `PlayerSnapshot.seekable` is true, so a seek bar can stay visible.

The ready-made controls, native and Compose, draw the window as the seek bar. A "Live" button beside it
tells how far behind the edge the position is, and takes the viewer back to the edge.

## Seeking inside the window

`seek` to a position inside the window opens the stream again at the segment that holds the
position, and decodes forward from there to the exact moment. A position before `start` goes to
`start`, and one at or past `edge` goes to the live edge, as `seekToLiveEdge` does. The seek runs through the player's normal seek
handling: it replaces any earlier seek, its caller gets one answer, and `PlayerEvent.SeekCompleted`
names where it landed. `requestSeek` works too, and merges the requests of a dragged seek bar into
one open.

The open of the stream again is what costs time: a playlist read and the first segment, about as
long as the first open of the stream took.

## Back to the live edge

`seekToLiveEdge` opens the stream again where a fresh open starts: where an HLS playlist asks to
start with `EXT-X-START`, or else three segments from the edge, which is FFmpeg's own choice. With
two second segments the position is then about six seconds behind the edge.
The position stays on the item's timeline, so it moves forward by the time playback spent behind
the edge. It throws `UnsupportedOperationException` when the item has no window.

## For a backend

A source reports its window as `PlayerMediaSource.liveWindow`, in the time its packets carry, and
keeps `seekable` false. It dates its packets on the stream's own clock, so that two opens of one
stream, started at different moments of it, give one moment the same time: the player keeps the
position across the open a seek makes on that promise.

The player opens the item again with `DemuxPolicy.liveStart` set to how far behind the live edge
the open should start. The source starts at the segment that holds that moment, or one segment
before it, and the player discards what comes before the target. `liveStart` is null at the
first open, and a caller may set it to open a live stream a given time behind its edge. A
`PlayerMemento` does not save it.

The FFmpeg backend reports a window for a sliding HLS playlist, one with no
`EXT-X-PLAYLIST-TYPE` and no `EXT-X-ENDLIST`, when the item's reader can open the playlist's
segments, and for a live DASH manifest through the HLS playlist it is rewritten as. An HLS open
starts behind the edge through FFmpeg's `live_start_index`, counted in the media playlist that
plays, and a DASH open the same way in its rewritten playlist.

FFmpeg's HLS reader dates a live stream's start at the start of the segments its playlist lists,
on the stream's own clock. The backend reads its window from the playlists FFmpeg reads, so the
two together give the time of the first segment FFmpeg opened, and the source keeps its packets'
own times rather than counting from the first one.

After `EXT-X-DISCONTINUITY` a stream may count on another clock. An open that starts there is moved onto
the clock of the item's first open: by the number of a segment that both opens list, or, when the encoder
started again and its numbers too, by the time that passed (#1935).

## Not covered

- A seek that stays inside one open of the stream. Every seek in the window opens the stream again.
- An `EVENT` playlist reports no window. It lists the show from its first segment, so it has a
  `duration`, which grows with the playlist and is an estimate until `EXT-X-ENDLIST`, and `seek`
  reaches every moment of it. The live edge is its end, `duration`, and playback starts three
  segments before it.
- A live stream whose codec changes along it, which plays in stream runs, reports no window.
