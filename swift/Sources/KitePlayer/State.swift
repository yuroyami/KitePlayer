import Foundation
import KitePlayerKit

/// What the player is doing, from Kotlin's `PlaybackStatus`.
public enum PlayerStatus: Sendable {
    case idle, opening, buffering, playing, paused, ended, failed

    public init(_ status: PlaybackStatus) {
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

/// One state of the player, with its times in seconds.
public struct KitePlayerState: @unchecked Sendable {
    public let status: PlayerStatus
    /// The length of the media in seconds, or nil while it is unknown or for a live stream.
    public let duration: TimeInterval?
    /// Why playback stopped, while the status is ``PlayerStatus/failed``.
    public let error: PlayerError?
    /// The two ends of the A-B loop in seconds, or nil for an end that is not set.
    public let loopStart: TimeInterval?
    public let loopEnd: TimeInterval?
    /// The round of a loop with rounds that plays, from 1, or nil.
    public let loopRound: Int?
    /// The tracks that play, or nil for none. `snapshot.tracks.audio` and `.subtitles` list them all.
    public let selectedVideo: TrackInfo?
    public let selectedAudio: TrackInfo?
    public let selectedSubtitle: TrackInfo?
    /// Everything else: the tracks, the chapters, the queue, the size of the picture. A Kotlin
    /// `Duration` in it is a raw number, which `TimeInterval(kotlinDuration:)` reads.
    public let snapshot: PlayerSnapshot

    public init(_ snapshot: PlayerSnapshot) {
        self.snapshot = snapshot
        status = PlayerStatus(snapshot.status)
        duration = KiteSwift.shared.secondsOrNull(value: snapshot.duration)?.doubleValue
        error = snapshot.error.map { PlayerError($0) }
        selectedVideo = snapshot.tracks.selectedTrack(kind: .video)
        selectedAudio = snapshot.tracks.selectedTrack(kind: .audio)
        selectedSubtitle = snapshot.tracks.selectedTrack(kind: .subtitle)
        loopStart = KiteSwift.shared.secondsOrNull(value: snapshot.abLoopA)?.doubleValue
        loopEnd = KiteSwift.shared.secondsOrNull(value: snapshot.abLoopB)?.doubleValue
        loopRound = snapshot.loopRound?.intValue
    }
}

/// Where playback is and what is loaded, with its times in seconds.
public struct KitePlayerProgress: Sendable, Equatable {
    public let position: TimeInterval
    /// How far ahead of ``position`` the player has read.
    public let bufferedAhead: TimeInterval
    /// The parts that the player holds in memory, for the bar of a seek control. Often empty.
    public let bufferedRanges: [ClosedRange<TimeInterval>]
    /// The part of a live stream that can be sought, or nil for media that has no such window.
    public let liveWindow: ClosedRange<TimeInterval>?
    /// When ``position`` was broadcast, for a stream that states it.
    public let timeOfDay: Date?
    /// How long playback still goes on before the sleep timer pauses it, or nil while none runs.
    public let sleepTimeLeft: TimeInterval?

    public init(_ progress: PlayerProgress) {
        position = TimeInterval(kotlinDuration: progress.position)
        bufferedAhead = TimeInterval(kotlinDuration: progress.bufferedAhead)
        let ends = KiteSwift.shared.bufferedRanges(progress: progress).map { $0.doubleValue }
        bufferedRanges = stride(from: 0, to: ends.count - 1, by: 2).map { ends[$0]...max(ends[$0], ends[$0 + 1]) }
        liveWindow = progress.liveWindow.map {
            let start = TimeInterval(kotlinDuration: $0.start)
            return start...max(start, TimeInterval(kotlinDuration: $0.edge))
        }
        timeOfDay = progress.timeOfDayMillis.map { Date(timeIntervalSince1970: $0.doubleValue / 1000) }
        sleepTimeLeft = KiteSwift.shared.secondsOrNull(value: progress.sleepTimeLeft)?.doubleValue
    }
}

/// How exact a seek is.
public enum KitePlayerSeekMode: Sendable {
    /// Lands on a keyframe near the target. Always fast, and up to a few seconds away.
    case keyframe
    /// Shows that keyframe at once, then goes on to the exact picture. The call returns after both.
    case keyframeThenRefine
    /// Shows only the exact picture.
    case precise

    var kotlin: SeekMode {
        switch self {
        case .keyframe: return .keyframe
        case .keyframeThenRefine: return .keyframethenrefine
        case .precise: return .precise
        }
    }
}

extension TimeInterval {
    /// The seconds of a Kotlin `Duration`, which Swift sees as a raw `Int64` in a format of Kotlin's own.
    public init(kotlinDuration: Int64) {
        self = KiteSwift.shared.seconds(duration: kotlinDuration)
    }
}

extension MediaItemBuilder {
    /// Where to start, in seconds.
    @discardableResult
    public func startPosition(seconds: TimeInterval) -> MediaItemBuilder {
        startPosition(position: KiteSwift.shared.duration(seconds: seconds))
    }

    /// How long a photo stays on the screen, in seconds. `stillForever()` keeps it until the viewer goes on.
    @discardableResult
    public func stillDuration(seconds: TimeInterval) -> MediaItemBuilder {
        stillDurationMillis(millis: Int64(seconds * 1000))
    }
}

extension BufferPolicyBuilder {
    /// How far behind the live edge to play, in seconds, or nil for the default.
    public var liveDelaySeconds: TimeInterval? {
        get { liveDelayMillis.map { $0.doubleValue / 1000 } }
        set { liveDelayMillis = newValue.map { KotlinLong(value: Int64($0 * 1000)) } }
    }
}
