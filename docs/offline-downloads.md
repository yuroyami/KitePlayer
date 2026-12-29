# Offline downloads

`KiteDownloads` in `kiteplayer-network` downloads one rendition of a finished HLS or DASH
presentation, or a plain media file such as an MP4 or an MP3, so it can play later with no network
(#680).

```kotlin
// Once for the whole app, such as in the Application class.
// noBackupFilesDir, because Android backs up filesDir and stops at 25 MB for the whole app.
val downloads = fileDownloadStore("${context.noBackupFilesDir}/downloads") ?: return // null on the web
val lesson = MediaItem("https://school.example/lessons/week-2.m3u8")

KiteDownloads.download(lesson, DownloadSelection(maxVideoHeight = 720, audioLanguages = listOf("en")), downloads)
    .collect { progress -> showProgress(progress.resourcesDone, progress.resourcesTotal) }

val player = KitePlayer {
    network { downloadStore = downloads; offline = true }
}
player.open(lesson)
```

## What it does

- It reads the playlist or the manifest and keeps one video rendition: the highest bandwidth
  within `maxVideoHeight` and `maxBitrate`, or the lowest when none is within them.
- It reads the manifest as playback does, so an offline player asks for no file that is missing.
- It keeps the audio renditions in `audioLanguages`, or the default one when the list is empty
  or nothing matches, and the subtitle renditions in `subtitleLanguages`, or the default one if
  there is one. Languages match as in playback, so `fr`, `fra` and `fre` are one, and `pt-BR` takes
  `pt` when there is nothing closer.
- It keeps the forced subtitles in the language of each stored sound, which translate signs and
  foreign speech.
- The first `DownloadProgress` names the languages that come, in `audioLanguages` and
  `subtitleLanguages`, and those that the stream does not have, in `missingAudioLanguages` and
  `missingSubtitleLanguages`. An app can stop there and ask the viewer.
- It stores the playlist or manifest cut down to that rendition, so a player can only choose what
  is stored, and then every media playlist, initialization segment, key and media segment it
  names, each whole.
- It fetches four resources at a time.
- It emits a `DownloadProgress` once the playlists are read, after each resource, and after every
  few megabytes of a large file.
- An item that is no playlist and no manifest is one resource, stored whole as it is. Its size is in
  the same `DownloadProgress`, and a `DownloadSelection` does not apply to it, but for
  `DownloadPicture.Never`.
- A web page is refused, and so is any other document that is not media. A page in place of a
  segment, a key or a playlist, such as the login page of a hotel network, fails the download.
- An address that holds something else than one finished stream or file is refused with
  `PlaybackError.DownloadRefused`. Its `reason` is `LiveStream`, `ListOfItems`, `SmoothStreaming` or `PictureInside`. For a
  list, load it with `player.readPlaylist` and download each item.
- A segment that the server does not have, with an answer of 404 or 410, leaves a gap.
  `DownloadProgress.resourcesMissing` counts them, and offline playback skips them with a warning, as it
  does online. The next call asks for them once more. More than one in twenty, or the last three of a
  track, fail the download, and so does a missing key or initialization. So does any other request that
  fails.

- It follows the variables of an HLS playlist, `EXT-X-DEFINE`, to the segments that playback would
  ask for.

- It takes the highest quality within the limits whatever its codec is, unless
  `DownloadSelection.playsCodec` refuses it. Give it `::playsCodec` of `kiteplayer-ffmpeg`, the rule
  of the default player, so the stored quality is one that this device decodes.
- With `DownloadSelection(decodesInHardware = ::decodesInHardware)` it takes the biggest picture that the device decodes in
  hardware, in the newest codec it has a chip for, as the player does (#1695). That function is in `kiteplayer-ffmpeg` too. Your own
  one can answer false for a codec that you do not want. A `KiteDownloadManager` takes it once for all its downloads.
- It takes the small pictures of the seek bar, those of the stream and those of `MediaItem.thumbnails` (#1527). Of
  several sizes the smallest comes, or the tallest within `DownloadSelection.maxThumbnailHeight`. With
  `thumbnails = false` none does. Pictures that the server does not have are counted in `resourcesMissing`. A
  download of an older version gets its pictures the next time that it is collected.
- With `DownloadSelection(picture = DownloadPicture.OnlyIfNeeded)` it takes the sound alone, for a talk or a
  concert that is only listened to. HLS gives its sound renditions or its variant without a picture, and DASH
  its sets with sound. Offline the item then plays as sound, with no picture track to choose. A stream whose
  sound is only inside its picture comes with the smallest picture, and a film in one file comes whole.
  `DownloadProgress.pictureLeftOut` says from the first progress on which of the two it is. With
  `DownloadPicture.Never` such a stream or film is refused with `PictureInside`. A later download with the
  picture fetches only the picture.
- A stream protected by digital rights management is refused before its first segment.

## Pause, resume and remove

Cancelling the collection pauses the download. Collecting again, even in a new process with a
new store over the same directory, resumes it: a resource that is stored is not fetched again, and
a large file goes on after its last stored part of about 4 MB. A file that changed on the server, by
its tag, its date or its size, starts again, and so does one whose server gives no ranges.

Collecting with another `DownloadSelection` changes the download. It reads the playlist from the
server again and fetches what the new choice adds, such as a second language. The renditions of the
old choice stay until the new ones are whole, and are removed then.

`KiteDownloads.status` reads how far a download came with no request, and `KiteDownloads.remove`
takes it out of the store. A file that two downloads share stays until the last of them is
removed. `KiteDownloads.items` lists the addresses of the items that a store holds.

## The list of downloaded films

The store keeps the details of each item, so a screen of downloads needs no network and no list of its own (#1725).

```kotlin
val film = MediaItem(
    uri = "https://films.example/4711.m3u8",
    title = "The Lighthouse",
    cover = CoverSource("https://films.example/4711.jpg"),
    externalSubtitles = listOf(SubtitleSource("https://films.example/4711-en.srt", language = "en")),
    extras = mapOf("shelf" to "documentaries"),
)
KiteDownloads.download(film, store = downloads).collect { }

// Later, with no network, off the main thread.
for (each in KiteDownloads.downloaded(downloads)) show(each.item.title, each.item.cover, each.duration, each.progress)
player.open(KiteDownloads.downloaded(downloads).first().item)
```

- The title, the artist, the album, the cover, the chapters, the id and the extras come back as they were given. So does
  the place to start, the clip and the rules for the viewer.
- The cover, the list of chapters, the file with the seek bar pictures, the subtitle files, the sound files and the linked files are downloaded with the film. Each has to be one
  file, and no playlist. `DownloadSelection(itemFiles = false)` leaves them out. One that the server does not have is
  counted in `resourcesMissing`, and the film is stored without it. A picture that the list of chapters names is not downloaded.
- A login, a header, the open options, the keys and the other addresses of the item are never stored. A file that the
  app reads with a reader of its own is not stored either.
- `duration` comes from the playlist or the manifest. It is null for a plain file.
- A call that names only the address, to go on with a download, leaves the details as they are.
- A download that an older version made has its address and nothing else. Downloading it again with the details adds them.

## Many downloads

`KiteDownloadManager` works through a list, a few at a time, and keeps the list in the store, so it is there
after a restart (#1526).

```kotlin
// Once for the whole app, off the main thread.
val manager = KiteDownloadManager(downloads, DownloadRules(maxAtOnce = 2, unmeteredOnly = true)) { request ->
    // The headers are not kept, so they are asked for before each try.
    MediaItem(request.uri, headers = mapOf("Authorization" to "Bearer ${session.token()}"))
}
appScope.launch { manager.run() }

for (episode in season) manager.add(DownloadRequest(episode.id, episode.address, data = episode.title))
manager.move(tonight.id, 0) // this one first
manager.pauseAll()

manager.downloads.collect { list -> for (entry in list) show(entry.request.data, entry.status, entry.timeLeft) }
```

- Nothing is downloaded before `run`, and cancelling it stops everything where it is. `runUntilDone` returns once
  each download is finished, paused or failed, for a worker that has to end. While `run` works already, it only
  waits for that.
- The list runs from the top. A download that is moved above one that runs takes its turn, and the other goes on
  later from where it stopped.
- `pause`, `resume` and `remove` take an id, and `pauseAll`, `resumeAll` and `removeAll` take the whole list.
- The manager holds an id and an address once. `add` with a known id takes the new selection, and the same request
  again changes nothing.

| `DownloadStatus` | What it means |
| --- | --- |
| `Queued` | It waits for its turn, or for `run`. |
| `Running` | It is being downloaded. `bytesPerSecond` and `timeLeft` are told after a second or so. |
| `Waiting(hold)` | A rule holds it back: no network, a metered network, no charger, or too little space. It goes on by itself. |
| `Retrying(error, attempt)` | It failed for a reason that may pass. |
| `Paused` | The app paused it. |
| `Failed(error)` | It is not tried again before `resume`, `add` or the next start of the app. |
| `Finished` | All of it is stored. |

A lost network, a silent server or a busy one is tried again after 5 seconds, then 10, 20 and so on up to
10 minutes, or after the time that the server asks for. `DownloadRules.maxRetries` such failures with no progress
between them end in `Failed`. A network that comes back ends the wait. A missing file or a refused login fails at once.

`DownloadRules` says when it may download:

- `unmeteredOnly` and `chargingOnly` for Wi-Fi and the charger. What the platform does not tell holds nothing
  back. The library knows the network on Android and Apple platforms, and the charger on Android. For the rest, give the
  manager a `DownloadDevice`, such as one that reads `UIDevice.batteryState` on an iPhone.
- `keepFreeBytes` is the space that stays free, 200 MB unless you say otherwise. A download whose rest does not fit
  waits, and a smaller one behind it goes on.
  A stream states more than it takes, so the first one in the list starts all the same, and is held once ten of its
  files show that the rest does not fit.
- `removeWatchedAfter` removes a download that long after `setWatched`. It is off by default.

A manager does not keep an app alive. On Android, call `runUntilDone` in a WorkManager worker, with a foreground
service for long downloads. On Apple platforms, call it in a background processing task.

## Space and failures

`DownloadProgress.bytesExpected` says about how much the whole download takes, from the first
progress on. A stream states a bandwidth, which is often higher than the real one, and a plain file
has its size. Compare it with the free space, and stop the collection when it does not fit.

A download that fails throws a `PlaybackException`. Its error is `PlaybackError.StoreFailed` when
the storage failed, as on a full disk, and `PlaybackError.SourceUnavailable` when the server did. A
worker tries again after the second one only.

## Downloads beside a film that plays

A download uses what the network gives, and waits while a player of the same app needs it. That needs no code:

- A player that fills its buffer reads as fast as the network allows. The downloads then stop reading, and go on when the
  buffer is full or the player closes. A film that needs all of a slow network holds them back until it ends.
- The speed that a player measures for its choice of quality stays that of the network.
- A radio station, and a live stream that waits for its next part, hold nothing back.
- `KiteDownloads.givesWay = false` turns this off.
- `KiteDownloads.maxBitsPerSecond = 2_000_000` limits all downloads together. There is no limit by default.

Players that read through a `MediaIo` of your own or through FFmpeg's own network code are not seen.

## The login and the address

A download is known by the address of its item. The headers and the login do not count, so an item
that was downloaded with one token plays offline with a new one, or with none.

- An address with a signature or a token in its query changes with it. Give the store an address rule that leaves the
  signature out, such as `fileDownloadStore(directory, addressRule = StoredAddressRule.withoutQueryParts("token"))`. The
  film then plays offline with any signature, and a download that stopped goes on with the new one.
  [segment-cache.md](segment-cache.md#signed-addresses) says what a rule has to look out for. Without a rule, keep the
  address that you downloaded, and open that one offline.
- Two accounts in one app take two stores, each with a `namespace` of its own. Without it, one
  account can play and remove what the other downloaded.

## The store

`fileDownloadStore` never evicts, unlike the playback cache of [segment-cache.md](segment-cache.md).
Give it a directory that the system does not clear and that no backup reads:

- **Android.** Use `context.noBackupFilesDir`. Auto Backup copies `filesDir` to the cloud, and an app
  with more than 25 MB there gets no backup at all, so one film would cost the user their settings.
- **Apple platforms.** Use a folder in Application Support, and set `isExcludedFromBackup` on its URL
  once the store has made it, because the app can download the files again:

```swift
var folder = URL(fileURLWithPath: directory)
var values = URLResourceValues()
values.isExcludedFromBackup = true
try folder.setResourceValues(values)
```

A player can use both at once: set
`NetworkConfig.segmentStore` to the cache and `NetworkConfig.downloadStore` to the downloads.

## Offline playback

With `NetworkConfig.downloadStore` set, the automatic transport answers every resource that was
downloaded from the store, with no request. With `NetworkConfig.offline` on, it makes no request at
all: an item, or any part of it, that is not stored fails with `PlaybackError.NotDownloaded`, whose
addresses are cut to their file names when printed.

## One store for the app

Open the store in one place and share it between the players and the download worker. A second
`fileDownloadStore` in the same process also works: it shares the open files, and the directory is
free when the last store is closed.

Another process cannot use the directory at the same time. `openFileStore` answers a type that says
why there is no store, where `fileDownloadStore` answers null. An Android worker can use it so:

```kotlin
val store = when (val opening = openFileStore(directory)) {
    is FileStoreOpening.Opened -> opening.store
    is FileStoreOpening.InUse -> return Result.retry()
    is FileStoreOpening.Failed -> return Result.failure(workDataOf("reason" to opening.cause.message))
    is FileStoreOpening.NoFiles -> return Result.failure()
}
```

Opening the store, `KiteDownloads.status` and `KiteDownloads.remove` read files, so call them off
the main thread. The collection of a download reads and writes its files off the thread that
collects.

## Through a proxy

Give a download the proxy that the player has, and every request goes through it, with its login:

```kotlin
val proxy = NetworkProxy("http://proxy.example.com:3128", username = "ana", password = "...")
KiteDownloads.download(lesson, store = downloads, proxy = proxy).collect { showProgress(it) }
```

`KiteDownloadManager` takes a `proxy` for all of its downloads. Nothing goes past the proxy. Apple platforms cannot send a
proxy login, so there a download with one fails with `ConfigurationInvalid` before any request. A browser
applies its own proxy settings and ignores this one, as it does for playback. See
[streaming.md](streaming.md#through-a-proxy).

## With your own network code

An app that must read through its own client gives its resolver to the download and to the player (#1529):

```kotlin
KiteDownloads.download(lesson, store = downloads, reader = companyResolver).collect { showProgress(it) }

val player = KitePlayer(PlayerConfig(network = NetworkConfig(ioResolver = companyResolver, downloadStore = downloads)))
```

- The store answers first. Your reader gets only what is not stored, and an item that is not downloaded goes to it as before.
- With `offline = true` a downloaded item plays from the store alone. Every other item still goes to your resolver.
- The first reader that your resolver gives opens the addresses inside a playlist or a manifest through `MediaIo.openRelated`,
  as it does online. An address that it refuses goes to the resolver again.
- `KiteDownloadManager` takes the same `reader`.
- Leave `downloadStore` out when your resolver reads a store of its own.

## Scheduling

The download runs while its collection runs, so the app decides when. On Android, collect in a
WorkManager `CoroutineWorker` with a network constraint, such as unmetered for a large download.
When the system stops the worker, the collection is cancelled, and the next run resumes. On Apple
platforms, collect in a task the app keeps running, such as a background processing task, and
collect again when it is given time.

## Limits

- The web has no durable file store, so `fileDownloadStore` answers null there.
- Smooth Streaming plays, and it is not downloaded.
