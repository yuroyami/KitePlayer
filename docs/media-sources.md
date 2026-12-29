# Opening media

A `MediaItem` tells the player what to open. This page describes the sources beyond a plain
address: local files, bytes, a file that the user picked, a file that is still growing, and audio
that plays beside the media.

## Paths and addresses

A file path or a URL needs nothing more. `MediaItem("/sdcard/movie.mkv")` goes straight to FFmpeg's
own file reader, which is the fastest way to read a local file.

The address of a Compose Multiplatform resource works the same way on Android, iOS and the desktop
JVM. `MediaItem(Res.getUri("files/intro.mp4"))` plays the bundled file, from the app's assets on
Android and from the app's jar on the desktop. On Android, the player reads the assets through the
application context, which a small content provider of `kiteplayer-io` keeps from the moment the
app starts (as Compose's own resources do). Your app declares that provider in its manifest, as the
[module contract](module-contract.md) shows, or calls `KitePlayer.install(context)` once in
`Application.onCreate`. Without either, the open fails and the error names both.

Network addresses are the subject of [Network streams](streaming.md).

## Other sources

For anything else, use a door. A door is a function that turns what you have into a
`MediaIoFactory` for the item's `io` field. Each open of the item gets a new reader from the
factory, because a track switch, a loop or a recovery opens the item again.

| You have | Door | Where |
| --- | --- | --- |
| A `ByteArray` | `MediaIo.ofBytes(bytes)` | Everywhere |
| Bytes that your code pushes, from a socket or a decryptor | `PipedMediaIo`, a new one in each open | Everywhere |
| A `File` or a `Path` | `MediaIo.ofFile(file)`, `MediaIo.ofPath(path)` | JVM, Android |
| A `FileChannel` that you keep open | `MediaIo.ofChannel(channel)` | JVM, Android |
| An `InputStream` | `MediaIo.ofStream { openStream() }` | JVM, Android |
| A `content://` URI, such as one from the file picker | `MediaIo.ofUri(contentResolver, uri)` | Android |
| A file in the app's `assets` | `MediaIo.ofAsset(assets, "clip.mp4")` | Android |
| A Compose resource's `Res.getUri` address, when you set a resolver of your own | `MediaIo.ofResourceUri(context, uri)`, `MediaIo.ofResourceUri(uri)` | Android, JVM |
| A path that every read must pass through Kotlin | `MediaIo.ofPath("/path/to/clip.mp4")` | Apple, Linux |
| A file URL, such as one from the document picker | `MediaIo.ofUrl(url)` | Apple |

```kotlin
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.from
import io.github.yuroyami.kiteplayer.io.ofUri

val io = MediaIo.ofUri(contentResolver, uri)
player.open(MediaItem.from(io, label = "picked.mkv"))
```

- The label names the item in logs. It also helps FFmpeg guess the format.
- A stream and a pipe read forward only, so the player cannot seek in them.
- Many MP4 and MOV files from phones and cameras have their index after the pictures. Such a file needs a
  source that can seek, and fails with `PlaybackError.SourceNotSeekable` without one. To play it from a
  pipe, write it with its index first: `ffmpeg -i in.mp4 -c copy -movflags +faststart out.mp4`.
- `MediaIo.ofBytes` does not copy the array. Keep the array unchanged while playback can read it.
- `MediaIo.ofBytes` and `PipedMediaIo` are in `kiteplayer-core`. The other doors are in
  `kiteplayer-io`, which comes with `kiteplayer`.
- Each `MediaIo.of...` door is an extension function that needs its own import: `ofBytes` from
  `io.github.yuroyami.kiteplayer`, and the others from `io.github.yuroyami.kiteplayer.io`.

### A stream in a folder

An HLS or DASH stream that an app or a converter wrote to disk opens by the path of its playlist or
manifest, by its `file://` address or through `MediaIo.ofPath` (#1901). It has the same qualities, languages
and errors as behind a web server.

- The name decides: `.m3u8`, `.mpd`, or `Manifest` in an `.ism` folder. For another name, set `formatHint` to
  `hls` or `dash`.
- The playlist reads the files of its own folder and of the folders in it. Any other address fails with
  `PlaybackError.SourceUnavailable`, also behind a link in the folder.
- `MediaIo.ofPath(path, folder)` allows every file in `folder`, for a playlist that names files beside its own folder.
- An HLS playlist on disk that names addresses on a server needs `openOptions` with a `protocol_whitelist`, such as
  `file,http,https,tcp,tls,crypto`. FFmpeg then reads the stream by itself.
- With `NetworkConfig.autoResolve` off, or with an `ioResolver`, a path stays with FFmpeg, which gives an HLS
  stream without its list of qualities and opens no DASH. FFmpeg does not keep to the folder, so a playlist
  from someone else can then read any file that the app can. A Kotlin/Native program for Windows or Android has no
  file reader here, and the same is true for them.

### Files on a network share

An `smb://` address plays through the optional `kiteplayer-smb` module, on Android, iPhone, iPad,
the Mac and the desktop JVM (#704). It reads one file from a Windows share, a NAS or Samba, with
seeking, and needs no native library. Add the module and it registers itself, as
`kiteplayer-network` does:

```kotlin
player.open(MediaItem("smb://nas.local/media/films/film.mkv"))                  // as a guest
player.open(MediaItem("smb://anna:secret@nas.local/media/films/film.mkv"))      // with a password
player.open(MediaItem("smb://HOME;anna:secret@nas.local:4450/media/film.mkv"))  // with a domain and a port
```

The address is `smb://[[domain;]user[:password]@]host[:port]/share/path[?minversion=v]`. A
character that is special in an address, such as `@`, `:` or `/` in a password, is written with
percent escapes. The port is 445 unless the address names one.

- **Sign-in:** NTLMv2 with the user name and password, or as a guest when the address names no
  user. Kerberos is not offered, so a server that accepts nothing else refuses the sign-in.
- **Versions:** SMB 2.1, 3.0, 3.0.2 and 3.1.1, the highest the server takes. SMB 1 is refused.
  `minversion` sets the lowest version the reader offers and accepts: `2.1` (the default), `3.0`,
  `3.0.2` or `3.1.1`. A server with no version that high fails the open, and the error says so.
- **Signing:** a sign-in with a password requires signing. The reader signs every request and checks
  the signature of every reply, the final sign-in reply included. A reply that is not signed, or
  whose signature is wrong, fails the open or the read. A sign-in with a password that the server
  turns into a guest session fails too, because a guest session has no key to sign with. To play as
  a guest, leave the user out of the address.
- **Version check:** on SMB 3.0 and 3.0.2 the reader asks the server, in a signed request, to
  confirm the version that it chose. On SMB 3.1.1 the keys come from a hash of the negotiation, so a
  changed negotiation fails the signature check of the sign-in. Either way, a host on the network
  that lowers the version fails the open. SMB 2.1 has no such check, so set `minversion=3.0` or
  higher when the server has SMB 3.
- **Encryption:** when the server or the share requires encryption, the reader encrypts with
  AES-128-GCM on Android and the JVM and AES-128-CCM everywhere. Once the session encrypts, a reply
  that is not encrypted fails the read. Apple's system crypto has no GCM, so a server that takes only
  GCM is refused there, and the error says so.
- **Guests:** a guest session has no key, so the reader can check none of its replies. Play as a
  guest only on a network that you trust.
- **Errors:** a failed open is `PlaybackError.SourceUnavailable`, whose detail says why in words,
  such as "the server refused the user name or password", "the server has no share of that name"
  or "the share has no file at that path". The address in the error has no user name and no
  password, and the password is never logged.
- **DFS:** the reader does not follow a DFS link. A file behind one lies on another server, and the
  open says so. Use the address of that server (#1323).
- **Lost connection:** the reader connects again and reads on at the same place. See
  [cancellation and bounded waits](cancellation-and-bounded-waits.md#network-shares) (#1244).
- **Escapes:** write a special character of a path or a password as `%XX`. An escaped `/` or `\`
  inside a name is refused, because no file on a share can have one (#1477).
- **Proxy:** with `NetworkConfig.proxy` set, an `smb` item fails with `ConfigurationInvalid` and
  makes no connection, because SMB would go past the proxy.
- Without the module, an `smb` address fails with `PlaybackError.SchemeUnsupported`, whose reason
  names `kiteplayer-smb`. The web, Linux, Windows and Android Native targets have no
  `kiteplayer-smb`.

An `nfs://` address plays through the optional `kiteplayer-nfs` module, on the same platforms
(#1011). It reads one file from an NFS version 3 export, with seeking, and needs no native
library. It registers itself too:

```kotlin
player.open(MediaItem("nfs://nas.local/volume1/media/film.mkv"))
player.open(MediaItem("nfs://nas.local/volume1/media/film.mkv?uid=1000&gid=100"))
player.open(MediaItem("nfs://10.0.0.2:2049/srv/media/film.mkv?mountport=20048"))
```

The address is `nfs://host[:port]/export/path/file`, and the path holds the export and the file
together. The reader asks the server which exports it has and takes the longest one the path starts
with.

- **The export must have the `insecure` option.** A Linux server takes requests by default only
  from ports under 1024, and a phone app cannot use one. Add `insecure` to the export's line in
  `/etc/exports`, as in `/srv/media 192.168.1.0/24(ro,insecure)`, or tick the equivalent box on a
  NAS. Without it the open fails with `SourceUnavailable`, and its detail names the option.
- **Sign-in:** none. NFS version 3 trusts the user and group numbers that each request claims
  (`AUTH_SYS`). They are 65534, the usual "nobody", unless the address sets `uid` and `gid`; set
  them to an account that may read the file when the file is not readable by everyone. Kerberos is
  not offered.
- **Ports:** without a port, the reader asks the server's port mapper on port 111. The address's
  port names the NFS service, and `mountport` the mount service, for a server whose port mapper
  cannot be reached.
- **Errors:** a failed open is `PlaybackError.SourceUnavailable`, with the reason in words, such as
  "the export has no file at that path".
- **Symbolic links:** followed, up to 40 in one path, when they stay in the export. A link that leads
  out of it fails the open, and the error says so (#1263).
- **Slow storage:** a server that answers "try again later", as one does while it brings a file back
  from tape or a sleeping disk, is asked again each second for as long as
  `BufferPolicy.stallTimeout` (#1263).
- **Lost connection:** as for `smb`. A server that started again and no longer knows the open file
  has it looked up once more.
- **Proxy:** with `NetworkConfig.proxy` set, an `nfs` item fails with `ConfigurationInvalid` and
  makes no connection.
- Without the module, an `nfs` address fails with `PlaybackError.SchemeUnsupported`, whose reason
  names `kiteplayer-nfs`. The web, Linux, Windows and Android Native targets have no
  `kiteplayer-nfs`.

The platform can also hand the player a file on a share through a door above:

- **Android:** a document provider that serves the share, such as the one a file manager app
  offers, appears in the system file picker. The `content://` URI it returns plays through
  `MediaIo.ofUri`, with seeking.
- **iPhone, iPad and Mac:** the Files app and the Finder connect to an SMB server ("Connect to
  Server"). A file picked from it with the document picker plays through `MediaIo.ofUrl`.
- **Desktop:** a share that the operating system has mounted is an ordinary path for
  `MediaIo.ofFile` or `MediaIo.ofPath`, or for the item's own address.

## An address that is looked up when the item opens

Many services give an address that works for a few minutes. A queue of 50 videos then cannot hold 50
addresses, because most would be dead before their turn. Put the page or the id of each video in the queue,
and look the address up when its turn comes:

```kotlin
val player = KitePlayer {
    itemResolver = MediaItemResolver { item ->
        val video = service.lookUp(item.uri)
        item.copy(uri = video.address, headers = video.headers, title = video.title)
    }
}
player.openQueue(listOf(MediaItem("video:41"), MediaItem("video:42")))
```

- The player asks once for each open: the first one, the next item that opens ahead of its turn, and an item
  that opens again after a lost network, a refused address or a change of settings.
- The queue and `PlayerSnapshot.media` keep your item, with its id, its place, its clip and its start
  position. The looked up address never shows there, nor in a memento. A title, an artist, an album, a cover,
  chapters or thumbnails in the answer fill in what your item has none of.
- `item.copy(...)` keeps everything you do not change. An answer made from an address alone,
  `MediaItem(address)`, takes the rest from your item too, except the headers and the open options, which
  belong to an address.
- The lookup can take a few seconds. When it throws, the item failed to open, and
  `QueueConfig.onItemFailure` says whether the queue stops or goes on.
- `player.inspect` and `player.scanAudio` ask it as well. The assets of an interstitial do not.

Tell the player how long an address works, and a long pause does no harm: `play()` gets a new address before
the old one is refused.

```kotlin
itemResolver = object : MediaItemResolver {
    override suspend fun resolve(item: MediaItem) = item.copy(uri = service.addressOf(item.uri))
    override fun validFor(resolved: MediaItem) = 5.minutes
}
```

Without `validFor`, a server that answers 401 or 403 is what makes the player ask again. A resolver is code, so
the player in a web worker cannot take one.

## A second address for the same film

`MediaItem.mirrors` lists other addresses of the same film: a second server, or another format.

```kotlin
player.open(
    MediaItem(
        uri = "https://one.example/film.av1.mp4",
        headers = mapOf("Authorization" to loginOfOne),
        mirrors = listOf(
            MediaMirror("https://two.example/film.av1.mp4", headers = mapOf("Authorization" to loginOfTwo)),
            MediaMirror("https://one.example/film.h264.mp4"),
        ),
    ),
)
```

- When an address does not open, the next one does, and the viewer sees no error. The item fails only after the last one.
- When the connection breaks in the middle and does not come back, the next address goes on at the same position, with the
  tracks of the same language. The list goes round, so a film can go back to a server that works again.
- An address whose picture or sound no decoder of the device takes is passed over. Put the best format first. The last
  address plays with what it has, for example the sound alone.
- Nothing of one address goes to another: each one has its own headers, `formatHint`, `openOptions` and reader.
- With a `PlayerConfig.itemResolver`, the resolver is asked for each address as its turn comes.
- `PlayerSnapshot.mirrorInUse` says which one plays, and `PlaybackWarning.AddressFailed` names each one that failed.
- The next item of a queue opens ahead from its first address only. When that fails, it opens in its turn, without the gapless
  start.

## The picture of an item

A station, a podcast or a film can come with no cover picture. `MediaItem.cover` gives it one, and it
shows where the file's own cover does: in `player.coverArt`, on the lock screen, in the notification
and in the media controls of a desktop or a browser.

```kotlin
MediaItem(station, cover = CoverSource("https://example.com/station.png"))
MediaItem(episode, cover = CoverSource.ofBytes { covers.read(episodeId) })

// The next song of a radio, with no new open.
player.setItemCover(CoverSource(songPictureUrl))
```

- The app's picture wins over the file's own. `CoverSource(address, preferFile = true)` shows it only
  when the file has none.
- The picture loads after the item has opened, so a slow server never holds up the film. The file's own
  shows until it is there.
- The request carries the item's headers when the picture is on the same server as the item. An item with
  a reader of its own is asked for the address first, through `MediaIo.openRelated`.
- A picture that cannot be read changes nothing on screen, and the player sends the warning
  `CoverUnreadable`.

## The chapters of a podcast

Name the chapter file of the feed, and the player shows its chapters with their titles, links and pictures:

```kotlin
player.open(MediaItem(episodeUrl, chaptersUri = chaptersUrl))

// The picture for the screen, and the cover while the chapter has none.
combine(player.chapterPicture, player.coverArt) { chapter, cover -> chapter ?: cover }

// The pictures of a list of chapters.
for (chapter in player.state.value.chapters) show(chapter.title, chapter.link, player.chapterPictureAt(chapter.start))
```

- An MP3 file can hold the pictures and the links itself. The player finds them with no `chaptersUri`, and opens the file a second
  time to read the tag at its start.
- The order is `MediaItem.chapters`, then the list at `chaptersUri`, then the chapters of the file. `keepsFileChapters = true` shows
  those of the file beside the others.
- A chapter that the list hides (`"toc": false`) stays out of `chapters` and still changes the picture.
- A list or a picture that cannot be read costs a `ChaptersUnreadable` warning, and the episode plays.

## A folder as a queue

`MediaFolder` of `kiteplayer-io` lists the films and songs of a folder in the order that a person expects, so episode 2
comes before episode 10, in every alphabet:

```kotlin
player.openQueue(MediaFolder("/films/Show").items())
```

Or open the one that the viewer picked, and let the others join it while it plays. Those before it go in front:

```kotlin
player.open(MediaItem("/films/Show/Episode 3.mkv"))
player.play()
player.addFolderToQueue()
```

The film starts first, so a folder with ten thousand files does not hold it up. Beside a film only films join, and
beside a song only songs.

Hidden files, subtitles and samples such as `film-sample.mkv` are left out. `MediaFolderOptions` lets samples in, takes
only films or only songs, and goes into the folders inside with `subfolders = true`.

On Android an app sees a folder that the viewer allowed with `ACTION_OPEN_DOCUMENT_TREE`:

```kotlin
val folder = MediaFolder(context.contentResolver, treeUri)
player.openQueue(folder.items())
```

A folder of a network share is one too, with the optional modules that play from it (#1566):

```kotlin
val films = SmbFolder("smb://anna:secret@nas.local/media/films")   // kiteplayer-smb
val shows = NfsFolder("nfs://nas.local/volume1/media/shows")       // kiteplayer-nfs
player.openQueue(films.items())
```

To let the viewer look around a server, read `entries()`. Each entry has its name, its size, when it last changed, and
either an address that plays or the `folder` behind it. An address with no share gives the shares of the server, and
one with no path the exports of an NFS server:

```kotlin
val shares = SmbFolder("smb://anna:secret@nas.local").entries()
val inside = shares.first().folder?.entries()
```

- `parts()` gives a long folder in parts as they arrive. Stop collecting and the reading stops.
- The login and the rules of the connection are those of a file that plays. An entry's address holds the login, so show
  its `name` on the screen and not its `uri`.
- A folder that cannot be read fails with a `PlaybackException`, whose error says why in words.
- Hidden shares, whose names end in `$`, are left out. So is a file whose name holds a `\`, which no address can name.
- `NetworkConfig.proxy` belongs to a player, and these calls have none: they connect straight to the server.

For a folder somewhere else, implement `MediaFolder` and answer its names and addresses. A browser shows a page no
folder.

## Photos

A queue can mix films and photos. A photo stays for five seconds, and then the queue goes on.
`PlayerConfig.stillDuration` changes that for every photo, and `MediaItem.stillDuration` for one:

```kotlin
player.openQueue(
    listOf(
        MediaItem("beach.jpg"),
        MediaItem("map.png", stillDuration = 20.seconds),
        MediaItem("film.mp4"),
        // This one stays until the viewer goes on.
        MediaItem("menu.png", stillDuration = Duration.INFINITE),
    ),
)
```

- The time is the length of the item. The position moves through it, a pause holds it, and a seek moves
  in it. A photo that stays has no length, as a live stream has none.
- It counts real time, whatever the speed.
- The next item follows as a cut. A crossfade joins sound to sound, and a photo has none.
- A song with a cover picture is not a photo and keeps its own length. So does a photo with a sound file in
  `externalAudio`.

## Chapters of your own

Podcasts publish their chapters in a small file beside the sound, and video sites write them in the
description. `MediaItem.chapters` gives such a list to an item, and `setItemChapters` gives it to the
item that plays, for a list that arrives late. `Chapters.parse` reads the common forms:

- the podcast chapters file, `application/json+chapters`
- a WebVTT file whose cues are the chapters
- lines that begin with a time, such as `02:15 The bridge`

```kotlin
val chapters = Chapters.parse(text, base = chaptersAddress)
if (chapters != null) player.setItemChapters(chapters)

// An intro to skip, beside the chapters of the file.
MediaItem(
    episode,
    chapters = listOf(Chapter(start = 12.seconds, end = 55.seconds, skipType = ChapterSkipType.OpeningCredits)),
    keepsFileChapters = true,
)
```

- Your list takes the place of the file's own. `keepsFileChapters = true` shows both, in the order of
  their times.
- The order of the list does not matter. A chapter with no end lasts until the next one starts, and the
  last one lasts until the end of the item.
- The times count from the start of the item, which for an item with a `clip` is the start of the clip.
- `chapterAt`, `nextChapter`, `previousChapter` and `PlayerEvent.ChapterChanged` follow the list. A
  browser's media session and Apple's now playing card are told of it.
- `imageUri` and `link` are for your own screens. The player does not load them.
- `inspect` still reports the chapters in the file.

## Files that are still growing

A file that is still being written, such as a recording in progress or a download that plays as it
arrives, plays to its current end and on as it grows when the item says so:
`MediaItem(path, growth = FileGrowth())`. The player waits at the end for more, and ends the item
once the file has not grown for `FileGrowth.endsAfter` (two seconds by default). Its length grows
with the file, and a seek reaches any part already written. A plain path needs `kiteplayer-io` for
this, while an item with its own `io` needs nothing more.

A recording on a server or a NAS works the same way at an `http`, `https`, `smb` or `nfs` address.
Over HTTP the player asks for more about once a second while it waits. A server that serves no byte
ranges cannot be asked, so the item then ends where the file ended at the open, and the player says
so with `PlaybackWarning.GrowthUnavailable`. A reader of your own that keeps the size of the open
overrides `MediaIo.followGrowth` to look again.

## Files of several recordings

TV recorders, cameras and stream savers can write one recording after the other into one file, and the clock starts again at each.
The player finds the joins of such a file on the device and plays it as one: the length is the sum of the parts, the position
goes on over a join, and a seek, a clip, a chapter or a marker reaches every part. This works for MPEG transport and program streams,
FLAC and Ogg with Vorbis or Opus. MP3 and AAC files have no clock and always played so.

A file of up to 8 MB is read through for this when it opens. Of a larger one the player reads about 2 MB at 32 places, and looks
closer where the times do not fit. A part much shorter than a thirtieth of a large file can be missed. A gap of more than 10
seconds in the clock is a join too. These play as before, with the length and the seeks of their first part: a file read through a
reader of your own, a file on a server, and a transport stream with several programs. The pictures of a file of several recordings
have no numbers: `framePosition().number` is null and `seekToFrame` fails.

## One film in several files

A film on two discs, a recording that a camera cut into pieces and the films of a disc folder are several files that belong together.
`MediaItem.ofParts` makes one item of them:

```kotlin
player.open(
    MediaItem.ofParts(
        listOf(
            MediaPart("/films/film-cd1.avi", title = "Disc 1"),
            MediaPart("/films/film-cd2.avi", title = "Disc 2", clip = MediaClip(start = 12.seconds)),
        ),
        title = "The film",
    ),
)
```

- The position, the length, the seeks, the chapters, the seek bar pictures, the subtitle lines and an item's own `clip` run over all of the files.
- Each file can have another container, codec or size. The decoder changes at the join, and a track goes on with the track of its language.
- A `clip` of a part plays only that stretch of the file. A `title` makes the part one chapter. Without a title, the chapters inside the file show.
- The tags and the cover are those of the first file. The headers of the item go only to files on the server of `MediaItem.uri`.
- The open reads the start of every file, so ten files on a slow server take ten times as long to open. A file that is missing fails the open
  with an error that names it, and so does a file before the last that does not state its length, such as a live stream.
- `MediaItem.mirrors` are not tried, the pictures cannot be counted, and such an item cannot be recorded or downloaded. Download each file as an item of its own.

## Editions and linked files

A Matroska file can carry several editions of its chapters, such as a theatrical and an extended
cut of a film. The player lists them in `state.value.editions`, and `state.value.edition` names the
one that plays: the one the file marks as the default, unless the item asks for another with
`DemuxPolicy(edition = index)`. `selectEdition(index)` plays another while the media is open. The
new edition starts at the same moment of the file when it plays that moment too, so a switch between
two cuts keeps the scene, and starts from its beginning otherwise. The player keeps playing or stays
paused.

An ordered edition is a timeline: it plays its chapters in order, each one a range of time, and
skips everything else. The player plays it that way:

- The position, the length, the chapters, seeks, the start position, the A-B loop, the markers
  and the seek bar pictures all count along the timeline. The chapters are the edition's, at their
  places on it, and a hidden chapter plays without being listed.
- The parts join with no gap in the sound, and no part starts or ends the item.
- The times of the frames and the sound, such as those an audio tap or a captured frame carry, stay
  the times of the file that plays them, so two parts can repeat a time. Use the position to tell
  two moments of the timeline apart.

A chapter of an ordered edition can play a range of another file, which it names by that file's
segment UID rather than by its name. Releases of a season often keep one opening and one ending
file and link them from every episode. The player looks for those files in this order:

1. the files in `MediaItem.linkedFiles`;
2. for a local file with no `io`, the Matroska files beside it (`.mkv`, `.mka`, `.mks` and
   `.mk3d`), in the order of their names, at most 256 of them.

```kotlin
import io.github.yuroyami.kiteplayer.LinkedFile
import io.github.yuroyami.kiteplayer.mediaItem

val episode = mediaItem("https://cdn.example.com/s1/e03.mkv") {
    linkedFile(LinkedFile("https://cdn.example.com/s1/opening.mkv"))
    linkedFile(LinkedFile("https://cdn.example.com/s1/ending.mkv"))
}
```

- An application needs `linkedFiles` only when the player cannot list the folder: for an address,
  a content URI, a file read through `io`, and anything on the web, which has no folders.
- The player opens each candidate once to read its segment UID. The item's headers go to a linked
  address only when it has the scheme, host and port of the item's own address. Give a file its
  own `io` to read it any other way.
- A part whose file is not found is left out, the timeline closes up around it, and the warning
  `EditionPartLeftOut` names its segment once. When no part can play, the file plays plainly.
- The item's tracks, tags and editions stay those of the main file. While a part of another file
  plays, each selected track plays that file's track of the same kind and language, then title,
  then place. A track choice made then names the main file's track, as always.
- A chapter can play another file's whole edition. The player follows such links four deep, and
  leaves out a link that leads back to a file already on the way.
- An external subtitle file is timed by the file that plays, so it lines up with the parts of the
  main file and not with those of another file.

An edition plays plainly, as FFmpeg plays it, when the item has a `clip`, when the file is still
growing, when the source cannot seek, and when the item asks with
`DemuxPolicy(orderedEditions = false)`, which suits a release whose links point at the wrong files.

## Several settings on one item

Build the item in a block. An empty block gives the same item as `MediaItem(uri)`.

```kotlin
import io.github.yuroyami.kiteplayer.CorruptPackets
import io.github.yuroyami.kiteplayer.ProbeDepth
import io.github.yuroyami.kiteplayer.mediaItem

val item = mediaItem("https://cdn.example.com/live/channel.ts") {
    header("Authorization", "Bearer $token")
    probe(ProbeDepth.Fast)
    corruptPackets(CorruptPackets.Drop)
    lowLatency()
}
```

`probe`, `corruptPackets`, `lowLatency` and the other demux settings say how the container opens,
and they fill the item's `demux` field. Raw FFmpeg options still go in `openOptions`, but an option
that a typed field also sets refuses the open with a typed error. `MediaItem` also carries
`startPosition`, `externalSubtitles`, `externalAudio`, `linkedFiles`, and `formatHint` when a
container needs naming.

## Filters for the picture and the sound

FFmpeg can filter every decoded picture and every decoded sound buffer of an item. Build the chain
with KiteFFmpeg's builders:

```kotlin
import io.github.yuroyami.kiteffmpeg.dsl.audioFilters
import io.github.yuroyami.kiteffmpeg.dsl.videoFilters
import io.github.yuroyami.kiteplayer.ffmpeg.withAudioFilter
import io.github.yuroyami.kiteplayer.ffmpeg.withVideoFilter

val smaller = item.withVideoFilter(videoFilters { scale(1280, 720) })
val quieter = item.withAudioFilter(audioFilters { volume(0.5) })
```

A filter for the picture works on pictures in memory, so it turns hardware decoding off for the item,
with a warning. The chain stays the same while the item plays. For a filter that the builders do not
have, write `raw("hflip")` in the block. The web build has no filters, and an item with one fails to
open there with a typed error.

## Audio beside the media

An item can play audio files or streams beside its media, such as a dub or a commentary. Each one
is an external audio input.

```kotlin
import io.github.yuroyami.kiteplayer.AudioSource
import io.github.yuroyami.kiteplayer.mediaItem

val french = AudioSource(
    "https://cdn.example.com/film.fr.m4a",
    title = "French",
    language = "fr",
)
val item = mediaItem("https://cdn.example.com/film.mp4") {
    externalAudio(french)
}
```

- The player lists the audio tracks of each input in `tracks.audio`, after the media's own tracks.
- `selectTrack(TrackKind.Audio, id)` plays one. The player reads only the input that plays.
- At open, the player chooses the media's own sound first. When the media has no sound, the player
  chooses the first input.
- A seek moves the media and the input together. An input that is shorter than the media goes
  silent at its end.
- When an input does not open, the player leaves it out and sends the warning
  `AudioSourceUnreadable`. The item still plays.
