# Cancellation and bounded waits

This page says how a cancellation reaches a read, where each limit lives, what each limit covers, and
how the player waits out a lost network (#30, #96, #461).

The rule is simple. Every wait for media bytes has a limit. A stop, a close or a cancelled `open()`
call reaches every read that KitePlayer performs itself.

## Terms

- **The actor** is the one coroutine in `PlaybackCore` that owns all session state.
- **The demux lane** is the serial lane that opens the container and reads packets. It runs one task
  at a time over the shared IO pool, so it is not one fixed thread.
- **A reader** is a `MediaIo`: the item's own `io`, or one that a resolver supplied, such as the
  HTTP reader of `kiteplayer-network`.
- **The blocking bridge** is `BlockingMediaIo` in `kiteplayer-ffmpeg`. It hands a reader to FFmpeg,
  which calls it synchronously on the demux lane.
- **The URL fallback** is the road for an item that has no reader: FFmpeg opens the URI with its
  own protocols.

## How a cancellation reaches an open

FFmpeg's interrupt belongs to the source that an open returns. While the open runs, that source
does not exist, so there is nothing to call. Two changes solve this for every open that reads
through a reader.

1. The engine runs the reader factory and the backend open as jobs on a lane of their own. The actor keeps reading its
   mailbox while it waits. A stop or a close cancels the job. A cancelled `open()` call does the
   same, because cancelling that call queues a stop.
2. The blocking bridge is the handle. It exists before FFmpeg's open does. Every read and every seek
   of the bridge runs as a child of one job that the bridge owns. `BlockingMediaIo.interrupt()`
   cancels that job. The read in flight then resumes with a cancellation, the bridge reports an
   I/O error to FFmpeg, and every later read fails at once.
3. The backend links the two. When the open's coroutine is cancelled, the bridge is interrupted,
   FFmpeg fails the open, and the backend throws a `CancellationException`, not a media error.
4. After the open, `PlayerMediaSource.interrupt()` interrupts the bridge as well as FFmpeg's own
   flag. KiteFFmpeg reads that flag before each call into the bridge, never while the bridge waits,
   so the flag alone cannot end a read that waits inside a reader.

After it cancels an open, the engine waits up to two seconds for the open to end. The lane and the
reader belong to the open until it returns, and a close under a read is the hazard in the last section.
An open that has not returned by then is left behind, and what it made is closed once it does. The open that a stop preempted answers its caller with the same
`IllegalStateException` that a preempted open gives today.

What this promises, and what it does not:

- An open that reads through a reader ends as soon as the reader's read resumes with the
  cancellation. The readers that wait for bytes, the HTTP reader and `PipedMediaIo`, suspend and
  resume at once. `MediaIo` now asks every reader to suspend cancellably. A reader that blocks its
  thread, such as `MediaIo.ofStream` over an `InputStream` that stops answering, cannot be reached.
- An open through the URL fallback is stopped through KiteFFmpeg's `OpenInterrupt`, which the
  player creates before the open. A stop or a cancelled open raises it, and FFmpeg sees it inside
  its network protocols and during stream discovery. A wait anywhere else inside FFmpeg finishes
  before the stop is seen, and the URL fallback's read timeout limits that wait.
- FFmpeg's HLS demuxer does not copy the interrupt callback to two kinds of child context, those
  of sample-AES segments and of subtitle renditions. Only a patch in KiteFFmpeg can fix that, and
  yuroyami/KiteFFmpeg#275 records it.
- On the web, an open through an async codec module waits for bytes without blocking its thread, in
  the page (#906) and in the worker (#568), and a stop reaches it. Without such a module, the page
  refuses a reader that suspends, so an open there never waits, and the worker makes synchronous
  requests, during which no command reaches it.

## Where the stall timeout lives

`BufferPolicy.stallTimeout` is the stall timeout. The default is 30 seconds, and
`Duration.INFINITE` turns it off.

The engine owns the stall timeout, not the reader. Only the engine sees every source: FFmpeg's own
protocols, a reader, and a test's scripted source. And only the engine can end a session.

- The count runs while a source call waits: a packet read on the demux lane, the item's `io` factory
  or a configured `ioResolver`, a backend open that reads through a reader, or a read of an external
  subtitle file.
- Progress starts the count again. Progress is a packet from the source, or bytes from the reader.
  So a slow source that still delivers is never a stall.
- At the limit, the engine interrupts the source, ends the session and fails with
  `PlaybackError.SourceStalled`. The error names the source and how long it waited.
- An external subtitle file whose reader stalls is skipped with `SubtitleSourceUnreadable`, like
  any other unreadable subtitle file.
- A source whose `interrupt()` returns false cannot be stopped. The engine keeps waiting, as it does
  for a container seek on such a source.
- An open whose reader blocks its thread cannot be stopped either. Two seconds after the player gives up on
  it, by the limit, a stop or a close, the open is left behind on its own thread with the warning
  `ResourcesNotReleased`, and the player goes on. What it opened is closed once the reader returns. A close
  while such a thread is still blocked ends with `RuntimeCompromised`.
- A paused player whose buffers are full reads nothing, so it never stalls.
- For media that the URL fallback reads, the engine sees progress for each packet, not for each
  byte.

## Network shares

The `smb` and `nfs` readers keep one connection for the whole file and share one set of rules
(#1244, #1472):

- A connect waits, and an answer may stay silent, for 10 seconds, or for `stallTimeout` when that is
  shorter. Each byte that arrives starts the count again, so a slow link is never a failure.
- A connection that is lost is opened again at the same position, first after half a second and
  then with growing waits, up to 4 seconds. Each try is reported as `SourceReconnecting`.
- The tries go on for `stallTimeout` and one silence limit after the last byte, so the engine's own
  limit ends the item first, with `SourceStalled`.
- A refusal of the server, such as a file that is gone, ends the read at once.
- A cancelled read keeps the connection. The next read first takes the answer that the server still
  sends to the cancelled one. The first read after a seek asks for 64 KiB only, so little is lost.

A connect tries each address of the host in turn. While none answers, the next one starts after a
quarter of a second, and the first that answers is used (#1475). A cancelled open returns at once,
also while the system still looks up the name of the host.

## Network waits

`kiteplayer-network` takes an `HttpReaderPolicy` in `KtorMediaIo.open` and in
`KtorMediaIoResolver`. The automatic provider makes its own from `BufferPolicy.stallTimeout`: each
wait is at most 10 seconds and at most that time, and `reconnectFor` lasts one wait longer than it, so
the player's stall timeout ends a session whose server stays silent (#863). To change them, install a
`KtorMediaIoResolver` with your own policy as `NetworkConfig.ioResolver`.

| Field | Default | What it limits |
|---|---|---|
| `connectTimeout` | 10 s | The connection and the response headers of one request. A seek makes a new request, so this limits a seek too. |
| `readTimeout` | 10 s | The wait for the next bytes of a response that has started. |
| `maxReconnects` | 5 | The reconnects that one read may make before it fails. It has no effect when `reconnectFor` is set. |
| `reconnectFor` | 0 s | How long one read may go without a new byte and still reconnect. |
| `retryOpenFor` | the rule for a read | How long the open of an item goes on while the server answers that it is busy. |
| `initialBackoff` | 0.5 s | The wait before the first reconnect. Each later wait is twice as long. |
| `maxBackoff` | 4 s | The longest wait between two reconnects. |

The reader enforces these limits itself, with coroutine timeouts. So they work the same with every
Ktor engine, and with a client that the application supplies.

## A server that is busy at the open

A server that restarts or has too many visitors answers with 408, 429 or a 5xx status, or drops the
connection before it answers. The open of an item or a subtitle file then tries again (#1801). It waits
half a second first, then longer each time, and at least as long as `Retry-After` asks.

`NetworkConfig.retryOpenFor` says for how long. The default is 15 seconds, and `Duration.ZERO` fails at
the first such answer. When the next try would come after that time, the item fails with the last
answer. `close`, `stop` and a cancel of the `open` call end the wait at once. A subtitle file is fetched
beside the item and does not hold up its open.

An unknown host, a closed port, a certificate that is not trusted, and an answer of 400, 401, 403, 404,
410, 501 or 505 fail at once. Once a server has answered that it is busy, a closed port is taken for a part of
its restart and is tried again too. A browser does not say why a request failed, so a dropped connection
fails at once there. A `KtorMediaIoResolver` of your own takes the time from its `HttpReaderPolicy`.

## Recovery from a dropped connection

1. A failed read, a read timeout or a response that ends before the declared size makes the HTTP
   reader reconnect.
2. The reconnect is a `Range` request at the byte that the reader had reached. When the first
   response had a strong entity tag, the request carries it in `If-Range`.
3. The reader checks that the answer starts at that byte and comes from the same file. A different
   entity tag or a different total size means that the file changed, and so does a whole-file
   answer to a request that carried `If-Range`.
4. Before each reconnect, the reader reports `PlaybackWarning.SourceReconnecting` through
   `MediaIo.setWarningSink`. The engine installs its warning reporter on every reader.
5. The count of reconnects belongs to one read, so a connection that drops now and then never
   uses it up.
6. A reader fails as before when it cannot resume: the server does not support ranges and bytes
   were already read, the server refuses the request or answers from a different byte, the file
   changed, or the reconnects are used up.

The stall timeout limits all of this. When no bytes arrive for that long, the engine ends the
session. Adaptive bitrate is not part of this scope.

### A signed address that expires

A server that answers 401 or 403 after the item opened refused an address that may have expired,
as a CDN's signed address does (#453). The item's reader keeps the newest such refusal, its own or
that of a reader it opened for a segment or a key, until `MediaIo.takeRefusal` hands it over. The
Ktor reader and the worker player's reader both keep it (#546).

- During playback, the engine opens the item again through the same rebuild a live rejoin runs,
  which resolves it again through its resolver or its `io` factory, goes back to the position it
  reached, and warns `PlaybackWarning.AddressRenewed` with the address's file and the status.
- A seek whose reads were refused renews the same way, and the seek runs again in the reopened
  item, so it lands where it was going (#546).
- A refusal less than 2 seconds of playback after a renewal is not renewed again: the resolver
  handed out the refused address once more, and the read fails as before.

An app that looks its addresses up with `PlayerConfig.itemResolver` can say how long each one works
(#1573). When the player was paused for longer, `play()` opens the item again with a new address before a
request can be refused. The lookup itself gets the stall timeout, 30 seconds by default, and a stop or a
close cancels it. One that takes longer fails the open with `SourceStalled`.

## Waiting for the network to come back

A drop shorter than the limits above is absorbed: the reader reconnects and the stall timeout
waits. A longer one, a train in a tunnel or a phone between Wi-Fi and mobile data, fails the item,
and it stays failed until the user presses play again. `NetworkConfig.recovery` makes the player
wait for the network instead and open the item again. It is null by default, and null changes
nothing.

```kotlin
public class NetworkRecovery(
    val maxWait: Duration = 5.minutes,  // from the failure on; Duration.INFINITE never gives up
    val status: NetworkStatus? = null,  // null takes the installed network module's
)

public fun interface NetworkStatus {
    // Calls onChange with whether the device has a network now, and at every change after,
    // from any thread, until the handle closes.
    public fun watch(onChange: (online: Boolean) -> Unit): AutoCloseable
}
```

**What starts a wait.** An item that had opened fails while it plays, buffers or is paused, with
`SourceStalled`, or with `SourceUnavailable` from a read of its source, and its address has a
network scheme: http, https, rtsp, rtsps, rtmp, rtmps, udp, rtp, srt or tcp. An item with a reader
of its own counts by its address too. Nothing else starts one:

- An open that fails before the item opened fails as before. Nothing was playing, and the caller of
  the open has the error.
- A local file, a decoder failure and every other error fail as before.
- The end of a stream is an end, not a failure, and the item ends.
- A server's refusal of an expired address goes to the renewal above (#453) first. A refusal that
  the renewal could not cure starts a wait like any other failed read.

**While it waits.** The item is closed as a failure closes it, so nothing reads and no device is
open, but the player does not fail.

- `PlayerSnapshot.reconnecting` is true. `status` is `Buffering` for a player that was playing and
  `Paused` for one that was paused. `media`, `duration`, the queue and the position stay as they
  were. `PlaybackWarning.Reconnecting` names the error that started the wait, once for each wait.
- `play` and `pause` set what the player does once the item is back, as they do while it buffers.
- A seek moves where the item opens again, for an item that could seek, and returns at once. For one
  that could not, it is refused as when nothing is open.
- `stop`, `open`, `openQueue`, `next`, `previous` and `close` end the wait, as they end any item.
  A track, variant or programme selection is refused as when nothing is open.

**When it tries.** One second after the failure, then 2, 4 and 8 seconds after the attempt before,
and every 10 seconds from then on. The attempt is itself the probe: without a network an open fails
within a moment. When the network status reports a network again after reporting none, the next
attempt starts at once. The status only brings an attempt forward and never holds one back, so a
status that is wrong costs an attempt every 10 seconds and nothing more. A live stream that drops
while the network stays up, a camera that restarts or a server that ends the session, is tried on
the same timer.

Each attempt opens the item as the rejoin above does. It resolves the item again through its
resolver or reader factory, keeps the tracks that were chosen, and goes back to the position it
reached for an item that could seek, or opens at the live edge for one that could not.

**How it ends.**

- The item opens. `reconnecting` turns false, and playback goes on as after any buffering, to
  `Playing` for a player that was playing.
- An attempt fails as a failure above starts a wait: the wait goes on.
- An attempt fails otherwise, for example because the address now answers with something that is
  not media: the player fails with that error.
- `maxWait` passes: the player fails with the error that started the wait, `PlayerEvent.Failed`
  and all, as it would have failed at once without recovery.

**Where the network status comes from.** `MediaIoResolverProvider.networkStatus()` returns a
`NetworkStatus`, null by default, and the player watches the first one an installed provider gives,
only while it waits. `NetworkRecovery.status` takes the place of that, for a test or an application
with its own. The network module gives one for each platform:

- Android: a `ConnectivityManager` callback on the default network. The module keeps the
  application context through a provider, as `kiteplayer-io` does (#457). The app declares that
  provider and the `ACCESS_NETWORK_STATE` permission, which Android grants at install. An app
  without either gets the timer alone.
- JVM: a look at the network interfaces every 2 seconds while the player waits. A network is an
  interface that is up, is not the loopback, and has an address.
- Web: the `online` and `offline` events of the page or the worker.
- Apple: the system's path monitor (`nw_path_monitor`). A network is a path that is satisfied, or
  one the system can bring up when a connection asks for it, such as a VPN on demand.

A worker player on the web (#100) takes its `NetworkRecovery` from the `PlayerConfig` in `WorkerOptions`
(#902), but not a `status` of its own, which is code and cannot cross. It carries `reconnecting` and
the warning to the page, as it carries every field and warning.

**Tests.** In the core, with a scripted source and a fake status: a read that fails during
playback waits, says so, and opens again at its position when the status reports the network
back; with recovery off it fails at once; a live item comes back at the live edge; the wait gives
up with the original error at `maxWait`; a local file fails at once; an attempt that fails for
another reason fails; a seek during the wait moves where the item opens; `stop` ends the wait; and
without a status the timer tries. In the network module, against a local server that goes silent
for longer than the stall timeout, the item fails, waits, and opens again at its position once the
server answers. Each platform's status has a test where its platform can run one.

## What each limit covers

| Wait | Limit | Result |
|---|---|---|
| A backend open that reads through a reader | A stop, a close or a cancelled `open()`: at once. No progress for the stall timeout. | The open is cancelled. A stall fails with `SourceStalled`. |
| A backend open over http or tcp through the URL fallback | FFmpeg's 5 s connect limit, and the stall timeout on each read | FFmpeg fails the open. |
| A packet read during playback | No progress for the stall timeout | `SourceStalled` |
| A read of an external subtitle file | No bytes for the stall timeout | The file is skipped with a warning. |
| A container seek | A stop or a close: at once. A newer seek: at once, when the source can read again after a cut. 10 s otherwise, and a 2 s grace. | A newer seek takes over. At 10 s, a source that can read again refuses the seek and playback goes on from where it was, and any other one fails the session with `SourceUnavailable`. |
| The first fill after an open | 10 s | Unchanged. `StartupIncomplete` |
| One HTTP request: connection and headers | `connectTimeout` | A reconnect during a read. A failure at open. |
| One HTTP response: the next bytes | `readTimeout` | A reconnect |
| A close | 10 s | Unchanged. `RuntimeCompromised` |

## The URL fallback

An item takes the URL fallback when it has no reader and no resolver answers for its URI. FFmpeg
then opens the URI with the protocols of the build: file, fd, pipe, data, http, tcp, udp, rtp and
rtmp, with the rtsp and sdp demuxers over them.

- Every http and tcp read waits at most `BufferPolicy.stallTimeout`. The backend sets FFmpeg's `rw_timeout` option,
  in microseconds, unless the item sets `rw_timeout` in `MediaItem.openOptions`. FFmpeg limits the
  connection itself to 5 seconds.
- The URL fallback has no https, because the build has no TLS. It does not reconnect, and it
  reports no warning. A stop during the open reaches FFmpeg's protocols through `OpenInterrupt`.
- The HTTP reader of `kiteplayer-network` is the recommended road for http and https. Every
  standard entry point includes it, so the URL fallback carries http only when that module is
  absent or `NetworkConfig.autoResolve` is false.

## The blocking bridge, and the hazard it carries

The hazard belongs to `BlockingMediaIo` on the JVM, Android and native targets, which blocks the demux lane's
thread in `runBlocking` for each read. The web version does not block at all.

The reasoning, which must stay true: blocking there is safe only because nothing that closes the
reader runs on the demux lane while a read can be in flight. The engine closes a session's source
from the actor or from the release lane, after the demux worker has ended. It closes an abandoned
open only after that open's job has ended. The cancellation above keeps both true, because the
engine waits for a cancelled open to end before anything closes the reader. Check this reasoning
again before you change the bridge, the open or the teardown.

## Tests

- `kiteplayer-core`: virtual-time tests with a scripted source for a stall during playback, a
  stalled open, a stalled subtitle file, a slow source that is not a stall, a stop that preempts
  an open whose reader hangs, and a reader's warning reaching the player.
- `kiteplayer-ffmpeg`: on the JVM with real FFmpeg, a cancelled open whose reader hangs while
  FFmpeg discovers the streams ends with a `CancellationException`, and `interrupt()` ends a
  packet read that waits for bytes. The URL fallback's options are checked for each scheme.
- `kiteplayer-network`: against a local server, the connect and read timeouts, a resumed read after
  a stalled response and after a dropped connection, and a server that refuses a range.
