// Compiled only. A name that both modules had did not compile in a file like this (#1090).
import KitePlayer
import SwiftUI

enum OneImport {
    static func use(_ value: KitePlayer) {}
    static func use(_ value: KitePlayerCore) {}
    static func use(_ value: KitePlayerEvent) {}
    static func use(_ value: KitePlayerFailure) {}
    static func use(_ value: KitePlayerProgress) {}
    static func use(_ value: KitePlayerSeekMode) {}
    static func use(_ value: KitePlayerState) {}
    static func use(_ value: KitePlayerVideoView) {}
    static func use(_ value: PlayerError) {}
    static func use(_ value: PlayerStatus) {}
    static func use(_ value: PlayerWarning) {}
    static func use(_ value: PlayerProgress) {}
    static func use(_ value: PlayerSnapshot) {}
    static func use(_ value: TrackInfo) {}
    static func use(_ value: TrackKind) {}
    static func use(_ value: MediaItem) {}
    static func use(_ value: MediaItemBuilder) {}
    static func use(_ value: PlayerEvent) {}
    static func use(_ value: SubtitleSource) {}
}
