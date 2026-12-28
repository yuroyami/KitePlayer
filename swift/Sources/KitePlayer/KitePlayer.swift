import Foundation
import KitePlayerKit

/// A media player for Swift, over the one Kotlin engine (#393).
///
/// The published properties follow the player's state on the main actor, so a SwiftUI view can read
/// them directly. Every call goes to the Kotlin player in ``kotlin``, which also holds the calls this
/// type does not wrap.
///
/// The player stops and frees everything when Swift frees it, for example with the screen that keeps it
/// in a `@StateObject`. Call ``close()`` to do that earlier, or to wait for it.
@MainActor
public final class KitePlayer: ObservableObject {

    /// The Kotlin player. Every call on it is safe from any thread, so it is not tied to the main actor.
    public nonisolated(unsafe) let kotlin: KitePlayerCore

    @Published public private(set) var status: PlayerStatus = .idle
    /// The position, in seconds.
    @Published public private(set) var position: TimeInterval = 0
    /// The length of the media in seconds, or nil while it is unknown or for a live stream.
    @Published public private(set) var duration: TimeInterval?
    /// Why playback stopped, while the status is ``PlayerStatus/failed``.
    @Published public private(set) var error: PlayerError?

    private var watches: [Task<Void, Never>] = []
    private let closesKotlinPlayer: Bool

    /// A player with the default configuration: FFmpeg, the Apple audio and video output, and the network.
    public convenience init() {
        self.init(kotlin: KiteSwift.shared.createPlayer())
    }

    /// A Swift face for a Kotlin player made elsewhere, for example with a custom configuration.
    ///
    /// - Parameter closesKotlinPlayer: true closes `kotlin` when Swift frees this object. Pass false for a
    ///   player that goes on after it, and close that one yourself. ``close()`` closes it in both cases.
    public init(kotlin: KitePlayerCore, closesKotlinPlayer: Bool = true) {
        self.kotlin = kotlin
        self.closesKotlinPlayer = closesKotlinPlayer
        let states = self.states
        let progress = self.progress
        watches.append(Task { [weak self] in
            for await state in states { self?.apply(state) }
        })
        watches.append(Task { [weak self] in
            for await value in progress { self?.position = value.position }
        })
    }

    deinit {
        watches.forEach { $0.cancel() }
        // It returns at once, on any thread, and a second close does nothing.
        if closesKotlinPlayer { kotlin.close() }
    }

    private func apply(_ state: KitePlayerState) {
        status = state.status
        duration = state.duration
        error = state.error
    }

    // MARK: Streams

    /// The player's state. A slow loop gets the newest state and misses the ones between.
    public nonisolated var states: AsyncStream<KitePlayerState> {
        kotlinStream(kotlin.state, .bufferingNewest(1)) { ($0 as? PlayerSnapshot).map { KitePlayerState($0) } }
    }

    /// The position and what is buffered, several times a second. A slow loop gets the newest value.
    public nonisolated var progress: AsyncStream<KitePlayerProgress> {
        kotlinStream(kotlin.progress, .bufferingNewest(1)) { ($0 as? PlayerProgress).map { KitePlayerProgress($0) } }
    }

    /// What the engine measures while it plays. A slow loop gets the newest value.
    public nonisolated var stats: AsyncStream<PlaybackStats> {
        kotlinStream(kotlin.stats, .bufferingNewest(1)) { $0 as? PlaybackStats }
    }

    /// The subtitle cues on screen now. A slow loop gets the newest ones.
    public nonisolated var subtitleCues: AsyncStream<[SubtitleCue]> {
        kotlinStream(kotlin.subtitleCues, .bufferingNewest(1)) { ($0 as? [Any])?.compactMap { $0 as? SubtitleCue } }
    }

    /// Things that happen once: opened, a seek landed, a warning, the end. A slow loop misses none.
    public nonisolated var events: AsyncStream<KitePlayerEvent> {
        kotlinStream(kotlin.losslessEvents, .unbounded) { ($0 as AnyObject?).map { KitePlayerEvent($0) } }
    }

    // MARK: Calls

    /// Opens a file or a stream and returns once its first frame is ready, paused.
    /// Cancelling the Swift task leaves the player idle.
    ///
    /// A file from a document picker stays readable for as long as the player reads it, so the app has
    /// no security scope to hold.
    public func open(_ url: URL) async throws {
        try await kotlinCall { done in
            if url.isFileURL { return KiteSwift.shared.openFile(player: self.kotlin, url: url, done: done) }
            return KiteSwift.shared.openUri(player: self.kotlin, uri: url.absoluteString, done: done)
        }
    }

    /// Opens a media item, with its headers, subtitles or start position. `MediaItemBuilder` makes one.
    public func open(_ item: MediaItem) async throws {
        try await kotlinCall { done in KiteSwift.shared.open(player: self.kotlin, media: item, done: done) }
    }

    /// Seeks and returns once the picture that `mode` asks for is ready.
    public func seek(to seconds: TimeInterval, mode: KitePlayerSeekMode = .precise) async throws {
        try await kotlinCall { done in
            KiteSwift.shared.seek(player: self.kotlin, seconds: seconds, mode: mode.kotlin, done: done)
        }
    }

    /// Stops and returns the player to idle.
    public func stop() async throws {
        try await kotlinCall { done in KiteSwift.shared.stop(player: self.kotlin, done: done) }
    }

    /// Closes the player and waits until its resources are free. The player cannot be used after.
    public func close() async throws {
        defer {
            // The last state, which the watches might not have brought here yet.
            if let last = kotlin.state.value as? PlayerSnapshot { apply(KitePlayerState(last)) }
            if let last = kotlin.progress.value as? PlayerProgress { position = KitePlayerProgress(last).position }
            watches.forEach { $0.cancel() }
            watches = []
        }
        try await kotlinCall { done in KiteSwift.shared.closeAndAwait(player: self.kotlin, done: done) }
    }

    public func play() throws { try kotlinThrows { try kotlin.play() } }

    public func pause() throws { try kotlinThrows { try kotlin.pause() } }

    /// The speed, from 0.25 to 4.
    public func setSpeed(_ value: Double) throws { try kotlinThrows { try kotlin.setSpeed(value: value) } }

    /// The volume, from 0 to 1.
    public func setVolume(_ value: Float) throws { try kotlinThrows { try kotlin.setVolume(value: value) } }

    /// Moves the volume to `value` evenly over `seconds`, as for music that gives way to a voice.
    public func setVolume(_ value: Float, over seconds: TimeInterval) throws {
        try kotlinThrows { try KiteSwift.shared.setVolume(player: kotlin, value: value, seconds: seconds) }
    }

    /// Says how far the viewer has seen the item at `index` of the queue, or the open one for nil, in seconds. A jump of
    /// the viewer goes no further in an item whose rules say so.
    public func setFurthestPosition(_ seconds: TimeInterval, ofItem index: Int? = nil) throws {
        try kotlinThrows {
            try KiteSwift.shared.setFurthestPosition(
                player: kotlin, position: seconds, index: index.map { KotlinInt(int: Int32(clamping: $0)) }
            )
        }
    }

    /// Plays from `start` to `end` again and again, in seconds. Nil for both ends it.
    public func setLoop(from start: TimeInterval?, to end: TimeInterval? = nil) throws {
        try kotlinThrows {
            try KiteSwift.shared.setAbLoop(
                player: kotlin, a: start.map { KotlinDouble(value: $0) }, b: end.map { KotlinDouble(value: $0) }
            )
        }
    }

    /// Plays from `start` to `end` `rounds` times, or without an end for nil. `pause` is a silent moment between
    /// two rounds, in seconds. `speedStep` is added to the speed for each next round, until `endSpeed`. After the
    /// last round playback goes on, or pauses at `end`. ``KitePlayerState/loopRound`` says which round plays.
    public func setLoop(
        from start: TimeInterval, to end: TimeInterval?, rounds: Int?, pause: TimeInterval = 0,
        speedStep: Double = 0, endSpeed: Double? = nil, pausesAfterLast: Bool = false
    ) throws {
        try kotlinThrows {
            try KiteSwift.shared.setAbLoop(
                player: kotlin, a: start, b: end.map { KotlinDouble(value: $0) },
                count: rounds.map { KotlinInt(int: Int32(clamping: $0)) }, pause: pause, speedStep: speedStep,
                endSpeed: endSpeed.map { KotlinDouble(value: $0) }, pausesAfterLast: pausesAfterLast
            )
        }
    }

    /// The model for controls that the app draws itself: what to show, and what each button does. It ends
    /// with the player.
    public func makeControlsModel() -> PlayerControlsModel { KiteSwift.shared.controlsModel(player: kotlin) }
}
