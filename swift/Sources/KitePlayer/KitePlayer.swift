import Foundation
import KitePlayerKit

/// What the player is doing, from Kotlin's `PlaybackStatus`.
public enum PlayerStatus: Sendable {
    case idle, opening, buffering, playing, paused, ended, failed

    init(_ status: PlaybackStatus) {
        switch status {
        case .opening: self = .opening
        case .buffering: self = .buffering
        case .playing: self = .playing
        case .paused: self = .paused
        case .ended: self = .ended
        case .failed: self = .failed
        default: self = .idle
        }
    }
}

/// A media player for Swift, over the one Kotlin engine (#393).
///
/// The published properties follow the player's state on the main actor, so a SwiftUI view can read
/// them directly. Every call goes to the Kotlin player in ``kotlin``, which also holds the calls this
/// type does not wrap.
@MainActor
public final class KitePlayer: ObservableObject {

    /// The Kotlin player. Every call on it is safe from any thread, so it is not tied to the main actor.
    public nonisolated(unsafe) let kotlin: KitePlayerKit.KitePlayer

    @Published public private(set) var status: PlayerStatus = .idle
    /// The position, in seconds.
    @Published public private(set) var position: TimeInterval = 0
    /// The length of the media in seconds, or nil while it is unknown or for a live stream.
    @Published public private(set) var duration: TimeInterval?
    /// Why playback stopped, while the status is ``PlayerStatus/failed``.
    @Published public private(set) var error: PlayerError?

    private var watches: [Task<Void, Never>] = []

    /// A player with the default configuration: FFmpeg, the Apple audio and video output, and the network.
    public convenience init() {
        self.init(kotlin: KiteSwift.shared.createPlayer())
    }

    /// A Swift face for a Kotlin player made elsewhere, for example with a custom configuration.
    public init(kotlin: KitePlayerKit.KitePlayer) {
        self.kotlin = kotlin
        let states = self.states
        let progress = self.progress
        watches.append(Task { [weak self] in
            for await snapshot in states { self?.apply(snapshot) }
        })
        watches.append(Task { [weak self] in
            for await value in progress { self?.position = TimeInterval(kotlinDuration: value.position) }
        })
    }

    private func apply(_ snapshot: PlayerSnapshot) {
        status = PlayerStatus(snapshot.status)
        duration = KiteSwift.shared.secondsOrNull(value: snapshot.duration)?.doubleValue
        error = snapshot.error.map { PlayerError($0) }
    }

    // MARK: Streams

    /// Every state the player passes through, newest first on subscription.
    public nonisolated var states: AsyncStream<PlayerSnapshot> { kotlinStream(kotlin.state) { $0 as? PlayerSnapshot } }
    /// The position and what is buffered, several times a second.
    public nonisolated var progress: AsyncStream<KitePlayerKit.Progress> { kotlinStream(kotlin.progress) { $0 as? KitePlayerKit.Progress } }
    /// What the engine measures while it plays.
    public nonisolated var stats: AsyncStream<PlaybackStats> { kotlinStream(kotlin.stats) { $0 as? PlaybackStats } }
    /// The subtitle cues on screen now.
    public nonisolated var subtitleCues: AsyncStream<[SubtitleCue]> {
        kotlinStream(kotlin.subtitleCues) { ($0 as? [Any])?.compactMap { $0 as? SubtitleCue } }
    }
    /// Things that happen once: opened, a seek landed, a warning, the end.
    public nonisolated var events: AsyncStream<PlayerEvent> {
        kotlinStream(kotlin.events) { ($0 as AnyObject?).map { PlayerEvent($0) } }
    }

    // MARK: Calls

    /// Opens a file or a stream and returns once its first frame is ready, paused.
    /// Cancelling the Swift task leaves the player idle.
    public func open(_ url: URL) async throws {
        let uri = url.isFileURL ? url.path : url.absoluteString
        try await kotlinCall { done in KiteSwift.shared.openUri(player: self.kotlin, uri: uri, done: done) }
    }

    /// Opens a media item, with its headers, subtitles or start position.
    public func open(_ item: MediaItem) async throws {
        try await kotlinCall { done in KiteSwift.shared.open(player: self.kotlin, media: item, done: done) }
    }

    /// Seeks and returns once the picture at `seconds` is ready. A keyframe seek is faster and less exact.
    public func seek(to seconds: TimeInterval, precise: Bool = true) async throws {
        try await kotlinCall { done in
            KiteSwift.shared.seek(player: self.kotlin, seconds: seconds, precise: precise, done: done)
        }
    }

    /// Stops and returns the player to idle.
    public func stop() async throws {
        try await kotlinCall { done in KiteSwift.shared.stop(player: self.kotlin, done: done) }
    }

    /// Selects a track of `kind`, or none for nil. `track` is a `TrackId` from the snapshot's tracks.
    @discardableResult
    public func selectTrack(_ kind: TrackKind, _ track: Any?) async throws -> TrackChange {
        try await kotlinCall { done in
            KiteSwift.shared.selectTrack(player: self.kotlin, kind: kind, track: track, done: done)
        }
    }

    /// Closes the player and waits until its resources are free. The player cannot be used after.
    public func close() async throws {
        watches.forEach { $0.cancel() }
        try await kotlinCall { done in KiteSwift.shared.closeAndAwait(player: self.kotlin, done: done) }
    }

    public func play() throws { try kotlin.play() }

    public func pause() throws { try kotlin.pause() }

    /// The speed, from 0.25 to 4.
    public func setSpeed(_ value: Double) throws { try kotlin.setSpeed(value: value) }

    /// The volume, from 0 to 1.
    public func setVolume(_ value: Float) throws { try kotlin.setVolume(value: value) }
}
