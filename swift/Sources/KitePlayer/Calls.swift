import Foundation
import KitePlayerKit

// The rest of the player's waiting calls. Each one is `async throws`, throws what `open` throws,
// and is cancelled with its Swift task.

extension KitePlayer {

    // MARK: Tracks

    /// Selects `track`, one of the tracks of the snapshot. Its kind comes with it.
    @discardableResult
    public func selectTrack(_ track: TrackInfo) async throws -> TrackChange {
        try await kotlinCall { done in KiteSwift.shared.selectTrack(player: self.kotlin, kind: track.kind, track: track.id, done: done) }
    }

    /// Turns the tracks of `kind` off, for example the subtitles.
    @discardableResult
    public func deselectTrack(_ kind: TrackKind) async throws -> TrackChange {
        try await kotlinCall { done in KiteSwift.shared.deselectTrack(player: self.kotlin, kind: kind, done: done) }
    }

    /// Shows `track` as a second line of subtitles.
    @discardableResult
    public func selectSecondarySubtitle(_ track: TrackInfo) async throws -> TrackChange {
        try await kotlinCall { done in KiteSwift.shared.selectSecondarySubtitle(player: self.kotlin, track: track.id, done: done) }
    }

    /// Takes the second line of subtitles away.
    @discardableResult
    public func deselectSecondarySubtitle() async throws -> TrackChange {
        try await kotlinCall { done in KiteSwift.shared.deselectSecondarySubtitle(player: self.kotlin, done: done) }
    }

    /// Shows one camera of `snapshot.tracks.angles`, by its index.
    public func selectAngle(_ index: Int) async throws {
        try await kotlinCall { done in
            KiteSwift.shared.selectAngle(player: self.kotlin, index: Int32(index), done: done)
        }
    }

    /// Picks one entry of `snapshot.tracks.variants`, or nil to let the player choose.
    public func selectVariant(_ index: Int?) async throws {
        try await kotlinCall { done in
            if let index { return KiteSwift.shared.selectVariant(player: self.kotlin, index: Int32(index), done: done) }
            return KiteSwift.shared.selectVariantAutomatically(player: self.kotlin, done: done)
        }
    }

    /// Picks a program of a stream that carries several, or nil to let the player choose.
    public func selectProgram(_ number: Int?) async throws {
        try await kotlinCall { done in
            if let number { return KiteSwift.shared.selectProgram(player: self.kotlin, number: Int32(number), done: done) }
            return KiteSwift.shared.selectProgramAutomatically(player: self.kotlin, done: done)
        }
    }

    /// Picks one of `snapshot.editions`.
    public func selectEdition(_ index: Int) async throws {
        try await kotlinCall { done in KiteSwift.shared.selectEdition(player: self.kotlin, index: Int32(index), done: done) }
    }

    // MARK: Sound

    /// Adds a sound file to the item that plays, for example another language, and returns the id of its track.
    @discardableResult
    public func addExternalAudio(_ source: AudioSource) async throws -> Int32 {
        let value: KotlinInt = try await kotlinCall { done in KiteSwift.shared.addExternalAudio(player: self.kotlin, source: source, done: done) }
        return value.int32Value
    }

    /// Moves the sound to the device with this id, one of those the player lists, or back to the system's choice with nil.
    public func setAudioOutputDevice(_ id: String?) async throws {
        try await kotlinCall { done in KiteSwift.shared.setAudioOutputDevice(player: self.kotlin, id: id, done: done) }
    }

    // MARK: Configuration

    /// Changes the configuration while the player lives. `change` sets fields on a builder that holds what is in use.
    /// It runs on the player's own thread, not on the main actor, so read what your screen holds before the call.
    public func reconfigure(_ change: @escaping @Sendable (PlayerConfigBuilder) -> Void) async throws {
        try await kotlinCall { done in KiteSwift.shared.reconfigure(player: self.kotlin, change: change, done: done) }
    }

    // MARK: Subtitles

    /// Adds a subtitle file to the item that plays, and returns the id of its track.
    @discardableResult
    public func addExternalSubtitle(_ source: SubtitleSource) async throws -> Int32 {
        let value: KotlinInt = try await kotlinCall { done in KiteSwift.shared.addExternalSubtitle(player: self.kotlin, source: source, done: done) }
        return value.int32Value
    }

    /// Reads an added subtitle file again, with `encoding` when its own guess was wrong.
    public func reloadExternalSubtitle(_ track: TrackInfo, encoding: String? = nil) async throws {
        try await kotlinCall { done in KiteSwift.shared.reloadExternalSubtitle(player: self.kotlin, track: track.id, encoding: encoding, done: done) }
    }

    /// Adds a subtitle track whose lines the app gives while the film plays, such as live captions, and
    /// shows it unless `select` is false. `subtitleLine(_:from:to:voice:)` makes a line for it.
    public func addSubtitleTrack(title: String, language: String? = nil, select: Bool = true) async throws -> SubtitleLineTrack {
        try await kotlinCall { done in
            KiteSwift.shared.addSubtitleTrack(player: self.kotlin, title: title, language: language, select: select, done: done)
        }
    }

    /// Changes each subtitle line before it shows, such as for a translation. `filter` answers the lines to
    /// show, and none hides the line. It is asked some seconds early, and an answer that comes late takes
    /// the place of the line on the screen. Nil takes the filter away.
    public func setSubtitleLineFilter(_ filter: (@Sendable (TrackInfo, SubtitleCueText) async -> [SubtitleCueText])?) {
        guard let filter else {
            KiteSwift.shared.setSubtitleLineFilter(player: kotlin, filter: nil)
            return
        }
        KiteSwift.shared.setSubtitleLineFilter(player: kotlin) { @Sendable track, line, done in
            let asked = Handed((track: track, line: line, done: done))
            Task { _ = asked.value.done(await filter(asked.value.track, asked.value.line)) }
        }
    }

    /// A subtitle line that shows from `start` up to `end` of the item, in seconds.
    public nonisolated static func subtitleLine(_ text: String, from start: TimeInterval, to end: TimeInterval, voice: String? = nil) -> SubtitleCueText {
        KiteSwift.shared.subtitleLine(text: text, start: start, end: end, voice: voice)
    }

    /// The lines of the subtitle track `track` that the player knows of, and a new list as it reads more.
    /// It ends with the item, and throws for a track that has no such list, for example one of pictures.
    /// A slow loop gets the newest list.
    public nonisolated func subtitleLines(_ track: TrackInfo) -> AsyncThrowingStream<SubtitleLines, Error> {
        let player = kotlin
        return AsyncThrowingStream(bufferingPolicy: .bufferingNewest(1)) { continuation in
            let box = TaskBox()
            box.set(KiteSwift.shared.subtitleLines(player: player, track: track.id, onEach: { lines in
                // The list never changes once it is made, so another task may read it.
                nonisolated(unsafe) let ready = lines
                continuation.yield(ready)
            }, onEnd: { failure in
                if let failure { continuation.finish(throwing: swiftError(failure)) } else { continuation.finish() }
            }))
            continuation.onTermination = { _ in box.cancel() }
        }
    }

    /// Every line of the subtitle track `track`, read without playing. Cancel the task to stop the read.
    public func readSubtitleLines(_ track: TrackInfo) async throws -> SubtitleLines {
        try await kotlinCall { done in KiteSwift.shared.readSubtitleLines(player: self.kotlin, track: track.id, done: done) }
    }

    /// The subtitle track `track` as a file, in its own format when `format` is nil, and moved by `timing`.
    /// `media` is an item that need not be open; without one the track is of the open item.
    public func exportSubtitles(_ track: TrackInfo, of media: MediaItem? = nil, format: SubtitleFileFormat? = nil, timing: SubtitleTiming? = nil) async throws -> SubtitleFile {
        let timing = try timing ?? SubtitleTiming.companion.ofMillis(delayMillis: 0, stretch: 1)
        return try await kotlinCall { done in KiteSwift.shared.exportSubtitles(player: self.kotlin, media: media, track: track.id, format: format, timing: timing, done: done) }
    }

    /// Seeks to a line of the subtitles: 0 the one showing, 1 the next, -1 the one before. Returns the new position.
    @discardableResult
    public func seekToSubtitleLine(offset: Int = 0) async throws -> TimeInterval {
        let value: KotlinDouble = try await kotlinCall { done in KiteSwift.shared.seekToSubtitleLine(player: self.kotlin, offset: Int32(offset), done: done) }
        return value.doubleValue
    }

    /// Moves the subtitle delay so that the line `offset` away shows now. Returns the new delay.
    @discardableResult
    public func stepSubtitleDelay(offset: Int) async throws -> TimeInterval {
        let value: KotlinDouble = try await kotlinCall { done in KiteSwift.shared.stepSubtitleDelay(player: self.kotlin, offset: Int32(offset), done: done) }
        return value.doubleValue
    }

    // MARK: Chapters and live streams

    /// Seeks to the start of one of `snapshot.chapters`.
    public func seekToChapter(_ index: Int) async throws {
        try await kotlinCall { done in KiteSwift.shared.seekToChapter(player: self.kotlin, index: Int32(index), done: done) }
    }

    public func nextChapter() async throws {
        try await kotlinCall { done in KiteSwift.shared.nextChapter(player: self.kotlin, done: done) }
    }

    /// Goes to the start of the chapter, or to the one before when it has only just started.
    public func previousChapter() async throws {
        try await kotlinCall { done in KiteSwift.shared.previousChapter(player: self.kotlin, done: done) }
    }

    /// Seeks to the newest part of a live stream.
    public func seekToLiveEdge() async throws {
        try await kotlinCall { done in KiteSwift.shared.seekToLiveEdge(player: self.kotlin, done: done) }
    }

    /// Seeks to what was broadcast at `date`, in a stream that states its time of day.
    public func seek(toTimeOfDay date: Date) async throws {
        try await kotlinCall { done in KiteSwift.shared.seekToTimeOfDay(player: self.kotlin, epochMillis: Int64(date.timeIntervalSince1970 * 1000), done: done) }
    }

    /// Skips the advertisement that plays. False when none can be skipped now.
    @discardableResult
    public func skipInterstitial() async throws -> Bool {
        let value: KotlinBoolean = try await kotlinCall { done in KiteSwift.shared.skipInterstitial(player: self.kotlin, done: done) }
        return value.boolValue
    }

    // MARK: Queue

    /// Opens a list of items at `startIndex`.
    public func openQueue(_ items: [MediaItem], startIndex: Int = 0) async throws {
        try await kotlinCall { done in KiteSwift.shared.openQueue(player: self.kotlin, items: items, startIndex: Int32(startIndex), done: done) }
    }

    /// Opens a playlist file, such as M3U.
    public func openPlaylist(_ url: URL, startIndex: Int = 0, headers: [String: String] = [:]) async throws {
        try await kotlinCall { done in KiteSwift.shared.openPlaylist(player: self.kotlin, uri: Self.address(url), startIndex: Int32(startIndex), headers: headers, done: done) }
    }

    /// Reads a playlist file and opens nothing.
    public func readPlaylist(_ url: URL, headers: [String: String] = [:]) async throws -> [MediaItem] {
        try await kotlinCall { done in KiteSwift.shared.readPlaylist(player: self.kotlin, uri: Self.address(url), headers: headers, done: done) }
    }

    public func next() async throws {
        try await kotlinCall { done in KiteSwift.shared.next(player: self.kotlin, done: done) }
    }

    public func previous() async throws {
        try await kotlinCall { done in KiteSwift.shared.previous(player: self.kotlin, done: done) }
    }

    /// Starts the item again, or opens the one before within three seconds of its start.
    public func previousOrRestart() async throws {
        try await kotlinCall { done in KiteSwift.shared.previousOrRestart(player: self.kotlin, done: done) }
    }

    /// Adds items at `index`, or at the end for nil.
    public func addToQueue(_ items: [MediaItem], at index: Int? = nil) async throws {
        try await kotlinCall { done in
            if let index { return KiteSwift.shared.insertInQueue(player: self.kotlin, items: items, index: Int32(index), done: done) }
            return KiteSwift.shared.addToQueue(player: self.kotlin, items: items, done: done)
        }
    }

    public func removeFromQueue(at index: Int) async throws {
        try await kotlinCall { done in KiteSwift.shared.removeFromQueue(player: self.kotlin, index: Int32(index), done: done) }
    }

    public func moveInQueue(from: Int, to: Int) async throws {
        try await kotlinCall { done in KiteSwift.shared.moveInQueue(player: self.kotlin, from: Int32(from), to: Int32(to), done: done) }
    }

    /// Plays the queue in an order of your own: the positions of its items, each one once. Shuffle goes on with it.
    public func setQueueOrder(_ order: [Int]) async throws {
        let positions = order.map { KotlinInt(int: Int32($0)) }
        try await kotlinCall { done in KiteSwift.shared.setQueueOrder(player: self.kotlin, order: positions, done: done) }
    }

    /// Removes every item but the one that plays.
    public func clearQueue() async throws {
        try await kotlinCall { done in KiteSwift.shared.clearQueue(player: self.kotlin, done: done) }
    }

    /// Names the item that plays, for the lock screen.
    public func setItemDetails(title: String?, artist: String? = nil, album: String? = nil) async throws {
        try await kotlinCall { done in KiteSwift.shared.setItemDetails(player: self.kotlin, title: title, artist: artist, album: album, done: done) }
    }

    /// Gives the item that plays a list of chapters, or goes back to the file's own with an empty one.
    /// `Chapter.companion.ofMillis` makes a chapter, and `Chapters.shared.parse` reads a list.
    public func setItemChapters(_ chapters: [Chapter], keepsFileChapters: Bool = false) async throws {
        try await kotlinCall { done in
            KiteSwift.shared.setItemChapters(player: self.kotlin, chapters: chapters, keepsFileChapters: keepsFileChapters, done: done)
        }
    }

    /// Changes the picture of the item that plays, or goes back to the file's own with nil.
    public func setItemCover(_ cover: CoverSource?) async throws {
        try await kotlinCall { done in KiteSwift.shared.setItemCover(player: self.kotlin, cover: cover, done: done) }
    }

    /// Goes back to what `kotlin.memento()` noted, for example after the app was ended.
    public func restore(_ memento: PlayerMemento) async throws {
        try await kotlinCall { done in KiteSwift.shared.restore(player: self.kotlin, memento: memento, done: done) }
    }

    // MARK: Pictures and recording

    /// Shows the next frame of a paused player, or the one before.
    public func stepFrame(_ direction: StepDirection = .forward) async throws {
        try await kotlinCall { done in KiteSwift.shared.stepFrame(player: self.kotlin, direction: direction, done: done) }
    }

    /// Which picture is on the screen: its time, its number and its timecode.
    public func framePosition() async throws -> FramePosition {
        try await kotlinCall { done in KiteSwift.shared.framePosition(player: self.kotlin, done: done) }
    }

    /// Goes to the picture with this number, counted from 0.
    public func seekToFrame(_ number: Int64) async throws {
        try await kotlinCall { done in KiteSwift.shared.seekToFrame(player: self.kotlin, number: number, done: done) }
    }

    /// Goes to the picture with this timecode, such as `01:00:12:08`.
    public func seekToTimecode(_ timecode: String) async throws {
        try await kotlinCall { done in KiteSwift.shared.seekToTimecode(player: self.kotlin, timecode: timecode, done: done) }
    }

    /// The picture on screen, at its own size.
    public func captureFrame(withSubtitles: Bool = false) async throws -> CapturedFrame {
        try await kotlinCall { done in KiteSwift.shared.captureFrame(player: self.kotlin, withSubtitles: withSubtitles, done: done) }
    }

    /// The picture as the screen shows it, at a size of your own: the view into a 360 degree video, the zoom and the picture controls.
    public func captureView(width: Int, height: Int, withSubtitles: Bool = false) async throws -> CapturedFrame {
        try await kotlinCall { done in
            KiteSwift.shared.captureView(player: self.kotlin, width: Int32(width), height: Int32(height), withSubtitles: withSubtitles, done: done)
        }
    }

    /// The picture of the chapter that plays at a moment, or nil when it has none.
    public func chapterPicture(at seconds: TimeInterval) async throws -> CoverArt? {
        try await kotlinCallOrNil { done in KiteSwift.shared.chapterPictureAt(player: self.kotlin, seconds: seconds, done: done) }
    }

    /// The seek bar picture for a moment, or nil when the item has none.
    public func thumbnail(at seconds: TimeInterval) async throws -> StreamThumbnail? {
        try await kotlinCallOrNil { done in KiteSwift.shared.thumbnailAt(player: self.kotlin, seconds: seconds, done: done) }
    }

    /// Records `item` with a reader of its own, so nothing the viewer does ends it, and nothing has to play. It runs
    /// from `start` to `end`, or from now until the stream ends or `stop(_:)`. A new file, `news-2.mkv` after `news.mkv`,
    /// begins after `partSeconds` or `partBytes`. The app has to be running all that time.
    public func recordStream(
        _ item: MediaItem, to path: String, from start: Date? = nil, until end: Date? = nil,
        partSeconds: TimeInterval? = nil, partBytes: Int64? = nil
    ) throws -> StreamRecording {
        try kotlinThrows {
            try KiteSwift.shared.recordStream(
                player: self.kotlin, media: item, path: path,
                start: start.map { KotlinDouble(value: $0.timeIntervalSince1970) },
                end: end.map { KotlinDouble(value: $0.timeIntervalSince1970) },
                partSeconds: partSeconds.map { KotlinDouble(value: $0) }, partBytes: partBytes.map { KotlinLong(value: $0) }
            )
        }
    }

    /// Ends `recording` and returns once its last file is whole.
    @discardableResult
    public func stop(_ recording: StreamRecording) async throws -> StreamRecordingState {
        try await kotlinCall { done in KiteSwift.shared.stopStream(recording: recording, done: done) }
    }

    /// Writes what plays to a file at `path`, with no new encoding, until ``stopRecording()``.
    public func startRecording(to path: String) async throws {
        try await kotlinCall { done in KiteSwift.shared.startRecording(player: self.kotlin, path: path, done: done) }
    }

    public func stopRecording() async throws {
        try await kotlinCall { done in KiteSwift.shared.stopRecording(player: self.kotlin, done: done) }
    }

    /// Reads what a file or a stream holds, with no playback. `cover` also reads its picture. `exactDuration` finds the
    /// length of a file that does not state it, which can read the whole file.
    public func inspect(_ item: MediaItem, cover: Bool = false, exactDuration: Bool = false) async throws -> MediaInspection {
        try await kotlinCall { done in KiteSwift.shared.inspect(player: self.kotlin, media: item, cover: cover, exactDuration: exactDuration, done: done) }
    }

    /// The hash and the size by which subtitle sites know a film, of the open item or of `item`. Nil for a stream.
    public func fingerprint(_ item: MediaItem? = nil) async throws -> MediaFingerprint? {
        try await kotlinCallOrNil { done in KiteSwift.shared.fingerprint(player: self.kotlin, media: item, done: done) }
    }

    /// Asks `provider` for subtitle files that fit the open item. Give the chosen one to `addExternalSubtitle(choice.source)`.
    public func findSubtitles(_ provider: any SubtitleProvider, languages: [String] = [], season: Int32? = nil, episode: Int32? = nil) async throws -> [SubtitleChoice] {
        try await kotlinCall { done in
            KiteSwift.shared.findSubtitles(player: self.kotlin, provider: provider, languages: languages, season: season ?? -1, episode: episode ?? -1, done: done)
        }
    }

    /// Reads all of an item and says how loud it is, for `MediaItem.loudness`. Nil when it is silent.
    public func measureLoudness(_ item: MediaItem) async throws -> MeasuredLoudness? {
        try await kotlinCallOrNil { done in KiteSwift.shared.measureLoudness(player: self.kotlin, media: item, done: done) }
    }

    /// What the player opens for `url`: the path of a file, or the whole address.
    nonisolated static func address(_ url: URL) -> String { url.isFileURL ? url.path : url.absoluteString }
}
