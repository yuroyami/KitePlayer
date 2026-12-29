# Subtitles

This page describes the subtitle formats that KitePlayer reads, how the player chooses a track, and
how it styles the text. [Subtitle placement](subtitle-placement.md) describes where the text lands
on each renderer, and [TTML regions](subtitle-regions.md) describes how TTML text flows.

## Formats

- SubRip, WebVTT and SubStation Alpha, from the container or from an external file. External files
  load at open or in the middle of playback. The open waits only for the files on the device
  and for those that decide the choice of a track. It lists the others at once and reads them while
  the media plays (#1386). A text file can have up to 16 MB, and a file of pictures up to 128 MB
  (#1094).
- An external file can also be TTML or DFXP, LRC lyrics, EBU STL from a broadcaster, or the captions that a tool saved from YouTube (`srv1`, `srv2`,
  `srv3` and `json3`), which the Kotlin parsers read, or any
  of SAMI, MicroDVD, SubViewer and SBV, MPL2, JACOsub, VPlayer, PJS, RealText, Spruce STL,
  Scenarist SCC, VobSub and Blu-ray `.sup`, which FFmpeg's own readers read. The FFmpeg backend
  supplies both, so a player built on another backend reads only what that backend offers. VobSub is
  two files, an index (`.idx`) and its pictures (`.sub`). Both are
  side by side under one name, on disk, on a server, on a network share or behind an `ioResolver` of your own.
  Give the address of either one, and the player reads the other. A `content://` address has no name to
  change, so a pair does not load from there, and the warning says what is missing.
- libass draws ASS and SSA tracks as authored: moving signs, animated transforms, karaoke fills,
  clips and vector drawings. A moving sign renders again on every video frame.
- Blu-ray (PGS), DVB, DVD and XSUB image subtitles from the container, placed on the picture that
  they were authored for.
- DVB teletext subtitles from a broadcast recording or an IPTV stream, read in Kotlin with no native
  library. Each subtitle page that the channel lists is a track of its own, with its language and
  its hearing-impaired mark. A page shows its colors, its boxed backgrounds and its double height
  lines in the top or bottom half of the picture. The letters follow the page's national character
  set: Latin, Cyrillic, Greek or Hebrew.
- The closed captions that broadcast H.264, HEVC and MPEG-2 carry inside the picture (with no
  subtitle stream of their own) become a track, CC1, from the first picture that carries any. Each
  screen shows as it is sent. Like a television, the player shows them when the viewer's
  preferences or the viewer ask, not by default. A hardware decoder whose pictures carry no
  captions, as Android's MediaCodec on `KitePlayerView`, the Compose views and a live stream's
  route, still gives CC1 for H.264 and HEVC: the player reads the captions from the SEI of the
  packets it holds, and hands each picture those up to its time (#611). MPEG-2 decodes through
  FFmpeg and gives them with its pictures.
- CC2, CC3 and CC4 are tracks of their own beside CC1, each from the first picture that carries a
  control code of its channel (#892). US broadcasts often carry Spanish on CC3. Each track shows
  only its own channel. When the stream names no language, only CC1 takes the picture's.
- The CEA-708 caption services in the same bytes become tracks of their own, Service 1, Service 2
  and so on, one for each service that carries data, read in Kotlin on every platform (#678). A
  broadcast often has its second language only there. Each visible window shows at the place its
  anchor sets, with its pen's colors, background, italics, underline, size and edge, and a window
  written while hidden shows when the stream displays it. Text printed other than left to right,
  the font style, flashing, borders and the justification of a window's lines are not read: the
  lines follow the horizontal part of the window's anchor. A picture whose bytes carry CEA-708 and
  no CEA-608 makes no CC1. When the stream names no language, only Service 1 takes the picture's.
- The languages of the captions inside the picture come from the caption service descriptor of an
  MPEG-TS file or stream, the `CLOSED-CAPTIONS` renditions of an HLS main playlist, or the
  `Accessibility` elements of a DASH manifest, so the menu and the viewer's preferred languages know
  each one (#1643). A name in the playlist follows the title, as in `CC3 Español`. The track's
  metadata holds `caption_easy_reader` or `caption_wide` when the stream marks it so. A stream that FFmpeg opens
  by itself, such as `udp` or `rtp`, still names none. Other backends say the same with
  `PlayerMediaSource.captionServices`.
- Synced lyrics: an `.lrc` file, or LRC lines in a song's own tags (an ID3 `USLT` frame, a Vorbis
  or Matroska `LYRICS`, an MP4 `©lyr`), become a track that shows line by line through
  `subtitleCues`. The player selects that track when no other track is selected. The track from the
  tags has the codec `tag/lrc` and the English title "Lyrics", so a menu can tell it by the codec and
  give it a name in the viewer's language. Lyrics without
  times are `PlayerSnapshot.lyrics`, for the application to show.
- Words that light up as they are sung (#1639): the word times of enhanced LRC, WebVTT (`<00:01.500>`), ASS (`\k`, `\K`,
  `\kf`, `\ko`, `\kt`) and TTML lyrics. Each part of a line says when it is sung in `StyledSpan.wordOffsetMicros`, counted
  from the start of its line, so an application that draws the lyrics itself has them too. Every built-in renderer
  draws a word in `CueStyle.unsungColor` until then. ASS names that colour as the secondary colour of the style, WebVTT with
  `::cue(:future)` and `::cue(:past)`, and lyrics in LRC and TTML get a darker shade of their own. A WebVTT file that names no
  such colour looks as before. A syllable changes whole, at its start: only the libass module fills it from the left.

## Files beside the film

An app plays `Film.mkv` alone unless it asks for the files beside it. `MediaItem.withFilesBeside()` of `kiteplayer-io`
looks for them, and as an item resolver it does so for each item as it opens:

```kotlin
val player = KitePlayer {
    itemResolver = MediaItemResolver { item -> item.withFilesBeside() }
}
```

It adds `Film.srt` and `Film.en.forced.srt`, sound files such as `Film.commentary.ac3`, and a cover such as `Film.jpg`
or `cover.png`. A `Subs` or `Subtitles` folder counts too. It is off until you ask, because an app that already lists
these files would get each one twice. On Android and iOS an app often sees only the file that the viewer picked, and
then there is nothing to find. Folders on SMB and NFS are not looked at.

## Files from a subtitle site

Subtitle sites match a film by a hash of its size and its first and last 64 KiB, because file names lie. `player.fingerprint()` gives
both for the open item, through the item's own reader, and `fingerprint(item)` for one that is not open (#1633). It is null for a
stream, for a file smaller than 128 KiB and for a download that is not finished.

`player.findSubtitles(provider)` asks a `SubtitleProvider` of your app with the hash, the title, the season, the episode and the
languages. The library ships no provider, because each site wants an account of the app. This one asks OpenSubtitles. `getJson` and
`postJson` stand for your own HTTP and JSON code, which sends the headers `Api-Key` and `User-Agent` with each request, and for a
signed in user `Authorization: Bearer` with the token:

```kotlin
val site = "https://api.opensubtitles.com/api/v1"

val openSubtitles = SubtitleProvider { query ->
    // The site wants small letters and the parameters in the order of the alphabet.
    val asked = buildList {
        query.episode?.let { add("episode_number=$it") }
        if (query.languages.isNotEmpty()) add("languages=" + query.languages.map { it.lowercase() }.sorted().joinToString(","))
        query.fingerprint?.let { add("moviehash=${it.hash}") }
        query.title?.let { add("query=" + it.lowercase().encodeURLParameter()) }
        query.season?.let { add("season_number=$it") }
    }
    getJson("$site/subtitles?" + asked.joinToString("&")).data.map { it.attributes }.map { found ->
        val file = found.files.first()
        val source = SubtitleSource(
            uri = "opensubtitles:${file.file_id}.srt",
            title = found.release,
            language = found.language,
            // Asked only when the viewer picks this file, because the site counts downloads.
            io = {
                val link = postJson("$site/download", """{"file_id":${file.file_id},"sub_format":"srt"}""").link
                MediaIo.ofBytes(getBytes(link)).open()
            },
        )
        SubtitleChoice(source, matchesFile = found.moviehash_match)
    }
}

val choices = player.findSubtitles(openSubtitles, languages = listOf("en", "de"))
player.addExternalSubtitle(choices.first().source)
```

Show the choices in a menu, with those first that have `matchesFile`: their times fit this very file. The addresses of a site stay out of
your logs when `uri` is a name, as here.

## Choosing a track

- An external file that you add without a language takes one from its name, as `Film.en.srt`,
  `Film.eng.forced.srt` and `Film.pt-BR.sdh.srt` say it. A `forced`, `sdh`, `cc` or `hi` in the
  name marks the track. At open, the player prefers a file in a preferred language over a container
  track in a later one.
- A subtitle that the player chose by itself follows the audio. Switching an anime to the English
  dub shows the English signs track made for it, and switching back shows every line again. A
  track that the viewer chose stays. `SubtitleConfig.withMatchingAudio` (mpv's
  `subs-with-matching-audio`) keeps only forced tracks, or none, under audio in a preferred subtitle
  language.
- A disc's forced captions (the signs and foreign dialogue that a Blu-ray or DVD track marks forced
  among its pictures) can draw on their own. `setForcedPicturesOnly` (mpv's
  `sub-forced-events-only`) draws only those of the chosen track. `SubtitleConfig.forcedPicturesWhenOff`
  draws those of the track in the audio's language while no subtitle is chosen.
- `PlayerConfig.subtitles.secondaryLanguages` shows a second track in another language at each
  open. That track shows at the top, or directly above or below the first with
  `secondaryPlacement`.

## The lines as a list

`player.readSubtitleLines(track)` gives every line of a track with its start, its end, its text and its
styles, for a transcript, a search or a study screen (#1636). It reads a track inside the film through
an open of its own and plays nothing. That is a read of the whole file, so over a network it costs the
download. `player.subtitleLines(track)` is a flow of what the player knows so far:

```kotlin
val track = player.state.value.tracks.selectedSubtitle ?: return
player.subtitleLines(track).collect { list ->
    transcript.show(list.lines)                          // SubtitleCue.Text: startMicros, endMicros, spans
    val now = list.indexAt(player.position(), player.state.value.subtitleTiming)
    transcript.scrollTo(now)                             // -1 before the first line
}
```

- An external file gives all its lines at once. A track inside the film gives the lines that the player
  read while the track was selected, and `isComplete` is false until the whole track was read.
- `search("text")` gives the lines that hold a text, with their times. Upper and lower case are the same.
- Times are times of the item, as `position()` gives them, without the subtitle delay and stretch.
- A live stream has no end to read to, and the captions inside a picture cannot be read ahead, so for
  those the flow grows and `readSubtitleLines` refuses. A track of pictures has no text, and both refuse.

## Saving a track as a file

`player.exportSubtitles(track)` gives a subtitle track as a file, to translate it or to take it to another device
(#1635). The app writes the bytes where it wants them:

```kotlin
val file = player.exportSubtitles(track, SubtitleFileFormat.SubRip, player.state.value.subtitleTiming)
save("film.en.${file.format.extension}", file.bytes)
file.fonts.forEach { save(it.name, it.data) }            // the fonts of an ASS track
```

- With no format the track keeps its own. ASS keeps every style, and the pictures of a Blu-ray come as `.sup`. The rest is
  SubRip or WebVTT.
- `SubRip`, `WebVtt` and `Ass` can be made of any text track. An ASS track in another format keeps its text, its
  bold, italic and coloured parts and its corner.
- The timing writes the viewer's delay and stretch into the times. Without it the times are those of the film.
- `player.exportSubtitles(item, track)` does the same for an item that is not open, with a track that `inspect(item)` lists.
- Pictures cannot become text, and those of DVDs and of television cannot be written. The limits of `readSubtitleLines`
  hold here too.

## Subtitles made for another version of the film

A film runs at 23.976 pictures a second on most discs and streams, and at 25 on much of television. Subtitles made for the
one drift away from the other, by two and a half minutes an hour. `setSubtitleStretch` multiplies the times of the lines
(#1762), and `setSubtitleDelay` then moves them all:

```kotlin
player.setSubtitleStretch(SubtitleRates.From25To23976.stretch)   // made for 25, the film plays at 23.976
```

With unknown rates, two lines are enough. Let the viewer mark when a line near the start is spoken and when one near the
end is:

```kotlin
val timing = SubtitleTiming.fromTwoLines(firstLine, firstHeard, lastLine, lastHeard)
player.setSubtitleStretch(timing.stretch)
player.setSubtitleDelay(timing.delay)
```

- The times of the lines come from `subtitleLines`. The two moments are positions of the player.
- A stretch counts from the start of the file. For an item with a clip, add the start of the clip to all four times.
- `SubtitleSource(uri, timing = timing)` fits one file for good, wherever it shows. What the setters say comes on top.
- `setSecondarySubtitleStretch` is the same for the second track. The delay moves both.
- A memento keeps all of it. Both stay for the next item, as the delay always did.
- Text, ASS and picture subtitles all follow. The length of a line is multiplied as well.
- A file beside the film is read whole. Of a track inside the film, the player has only the lines near the place it reads,
  so with a stretch, lines far into the film can be missing for a while after a jump, and below 1 they can stay away.

## Lines of your own

`player.addSubtitleTrack(title, language)` adds a track that your app writes while the film plays, for a
speech recogniser, a translator or live captions (#1637):

```kotlin
val captions = player.addSubtitleTrack("Live captions", language = "en")
val line = captions.add(SubtitleCue.Text("Hello", start = 12.seconds, end = 14.seconds, voice = "Anna"))
captions.change(line, SubtitleCue.Text("Hello there", start = 12.seconds, end = 14.seconds))
captions.remove(line)
```

- Each call works from any thread and at any time. A line that is on the screen changes there, on a
  paused player too.
- The track is in the list of tracks. The delay, the style, the second subtitle line and
  `subtitleLines` work for it as for a file.
- Times are times of the item. A line that ends at `SubtitleCue.OPEN_END` shows until the next one starts.
  Lines whose time has passed show after a seek back.
- `SubtitleCue.Text(spans = ...)` takes a list of styled parts, and `layout` places the line. `voice` is who speaks, which
  the player does not draw. The lines of ASS and WebVTT files have it too.
- The track stays with its item in the queue. A memento leaves it out.

## Change lines before they show

`player.setSubtitleLineFilter` gives each line of text subtitles to a function of your app some seconds before
it shows, for a translation or to hide words (#1638):

```kotlin
player.setSubtitleLineFilter { track, line ->
    listOf(line, line.withText(translate(line.plainText)))
}
```

- The answer is the lines to show: one, several, or none.
- The call can take its time. A line whose answer is late shows as it is, and the answer replaces it on the
  screen when it arrives. After 30 seconds, or when the call fails, the line stays as it is.
- Each line is asked about once while its item is in the player, so a seek back costs nothing.
- `mapText` and `withText` change the words and keep the look and the place. For an ASS line the override
  tags are not in the text, and the player puts them back around the new words, for libass too.
- An ASS line that its author placed at a point has one place. A second line for it lies on the first, so
  write both into one line with a line break between them.
- A line that you give another `layout` leaves libass and is drawn by the built-in rasterizer.
- `player.subtitleCues` has the changed lines. `subtitleLines` has the lines of the file.

## Text and style

- `SubtitleConfig.hearingImpairedNotes` hides the notes of subtitles made for deaf and
  hard-of-hearing viewers: `[DOOR SLAMS]`, a `(laughs)` that opens a line, `JOHN:` and `♪` music
  lines, and with `HideStrict` every parenthesis. The setting does not change ASS scripts.
- WebVTT keeps its colors: the standard's color classes such as `<c.yellow>` and `<c.bg_blue>`,
  and the `::cue` rules of its `STYLE` blocks for color, background, bold, italic, underline, font
  and relative size, by class, voice and cue identifier. The player drops a property that it
  cannot show, such as `text-shadow`, and keeps the rest of the rule. It ignores a whole rule whose
  selector it cannot read. A `SubtitleStyleOverride` still wins over the file's colors.
- A WebVTT cue stands where its `line:`, `position:`, `size:` and `align:` settings say. A line number
  counts rows of text from the top, or from the bottom when it is negative, and `align:start` is the
  right side of Arabic and Hebrew text. The player does not draw vertical text.
- A WebVTT `REGION` block names a box of rows, and the cues with its name in `region:` stand in it, the newest at
  the bottom. With `scroll:up` a new line pushes the others up in 0.4 seconds. A viewer who asked the system for
  less motion sees them jump, and `SubtitleConfig.reduceMotion` decides it by hand. The rows grow with the
  viewer's text size. A cue with a `line:`, a `size:` or a `vertical:` of its own leaves its region, and
  `position:` has no effect in one.
- The player matches an ASS script's colors to the video through its `YCbCr Matrix` header, which
  keeps a sign that was colored to blend into the picture blending in. A script with no header
  counts as BT.601 at studio range. `None` keeps the script's colors, and so do HDR and RGB video.
  The built-in styling does the same, and `SubtitleConfig.assColorMatching = false` keeps every
  color as authored.
- `SubtitleConfig.fonts` adds your own fonts for every text track, and a
  `SubtitleStyleOverride(fontFamily = "Brand")` names one by the family in its file (#1382). A browser
  reads them in the background, so its first cue can come in another font.
- Fonts attached to a Matroska file load for its ASS tracks.
  Apple and Windows find system fonts through CoreText and DirectWrite, while Android and Linux load
  a limited set of system font files.
- `setSubtitleSafeArea` keeps the built-in text out of a display cutout, rounded corners or a
  control bar.
- The caption look the viewer set for every app, under Accessibility on Android and Apple, reaches
  the player through `player.followSystemCaptionStyle(context)` on Android and
  `player.followSystemCaptionStyle()` on Apple: the text and background colours, the edge, the
  typeface on Android, and the text size as the subtitle scale, applied now and at every change
  until the handle closes. `systemSubtitleStyle` and `systemSubtitleScale` read them once for an
  app that applies them itself. On Android the style is null while the viewer has captions off.
  Nothing follows the settings unless the app asks, and a typeset ASS track keeps its own look
  (#679). They stand under the app's own `setSubtitleStyle` and `setSubtitleScale`, and are never
  saved with them (#1303). On Apple the viewer can let the video override a setting, and such a
  setting shows only where the subtitle names nothing itself (#1216).
- The same settings say whether the viewer wants captions, and in which languages.
  `systemCaptionsWanted(context)` on Android and `systemCaptionsWanted()` on Apple read that, and
  `SubtitleConfig().withSystemCaptions(...)` chooses the tracks of each open by it: always, only under
  sound in another language, or not at all. That too is off until the app asks (#1333).

## libass

- `SubtitleConfig.typesetting = false` keeps the built-in Kotlin styling instead of libass.
  `PlayerSnapshot.subtitleTypesetter` says which engine draws.
- A `SubtitleStyleOverride` changes the dialogue of a typeset ASS track and leaves the signs that the
  script places itself. libass changes a whole group at once: with one color set, the other colors
  come from the default style of the script. Scale and position apply too. Only the primary track is typeset. A secondary track uses the built-in styling at the top of the
  picture.
- On the web, libass is a separate module (see the [web setup](setup.md#web)). A browser
  has no system font, so supply fonts as attachments or through `SubtitleConfig.fonts`.
- The web decodes image subtitles (PGS, DVB, DVD and XSUB) and the CEA-608 captions (CC1 to CC4) too.
  The browser tests decode a PGS track and a CEA-608 track. DVB, DVD and XSUB have a decoder in the web
  module and no browser test.
- On the web, the browser's own text engine and fonts draw SubRip, WebVTT, TTML and the built-in
  ASS styling, on the page and in the worker player. See
  [the web section of TTML regions](subtitle-regions.md#the-web).
