import Foundation
import KitePlayer
import SwiftUI

// The Swift examples of docs/from-avplayer.md (#1547). `scripts/check-doc-examples.py` keeps them the same, and
// `swift test` compiles them.

// example: swift address
struct FilmScreen: View {
    @StateObject private var player = KitePlayer()

    var body: some View {
        KitePlayerVideoView(player: player)
            .task {
                do {
                    // Comes back once the first picture is there. There is no status to observe first.
                    try await player.open(URL(string: "https://example.com/film.m3u8")!)
                    try await player.seek(to: 600)
                    try player.play()
                } catch {
                    print(error.localizedDescription)
                }
            }
    }
}
// end

// example: swift queue
@MainActor
func playSeason(_ player: KitePlayer, _ addresses: [String], from index: Int) async throws {
    let items = try addresses.map { try MediaItemBuilder(uri: $0).id(text: $0).build() }
    try await player.stop()
    try await player.openQueue(items, startIndex: index)
    try player.play()
}
// end

// example: swift tracks
@MainActor
func chooseFrench(_ player: KitePlayer) async throws {
    for await state in player.states where state.status == .paused || state.status == .playing {
        if let french = state.snapshot.tracks.audio.first(where: { $0.isLanguage(tag: "fr") }) {
            _ = try await player.selectTrack(french)
        }
        break
    }
    _ = try await player.deselectTrack(.subtitle)
}
// end

// example: swift errors
@MainActor
func openOrTell(_ player: KitePlayer, _ url: URL, tell: (String) -> Void) async {
    do {
        try await player.open(url)
        try player.play()
    } catch let KitePlayerFailure.playback(error, message) {
        if case .drmUnsupported = error { tell("This film is protected") } else { tell(message) }
    } catch {
        tell(error.localizedDescription)
    }
}

/// What goes wrong after the open, and the end of the film.
@MainActor
func watch(_ player: KitePlayer, tell: @escaping (String) -> Void) async {
    for await state in player.states {
        if state.status == .failed { tell("The film stopped") }
        if state.status == .ended { tell("The end") }
    }
}
// end
